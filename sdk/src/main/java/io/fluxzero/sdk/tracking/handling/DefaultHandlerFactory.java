/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.DefaultHandler;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.HandlerMethod;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.modeling.GraphChangeHandlerDecorator;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.modeling.Member;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.authentication.AuthenticatingInterceptor;
import io.fluxzero.sdk.tracking.handling.authentication.HandlerAuthorization;
import io.fluxzero.sdk.web.ApiReferenceEndpoint;
import io.fluxzero.sdk.web.DefaultWebRequestContext;
import io.fluxzero.sdk.web.HandleWeb;
import io.fluxzero.sdk.web.HandleWebResponse;
import io.fluxzero.sdk.web.OpenApiDocumentEndpoint;
import io.fluxzero.sdk.web.SocketEndpoint;
import io.fluxzero.sdk.web.SocketEndpointHandler;
import io.fluxzero.sdk.web.StaticFileHandler;
import io.fluxzero.sdk.web.WebHandlerMatcher;
import io.fluxzero.sdk.web.WebsocketHandlerDecorator;
import lombok.NonNull;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.fluxzero.common.handling.HandlerInspector.hasHandlerMethods;
import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;
import static io.fluxzero.sdk.common.ClientUtils.memoize;

/**
 * Default implementation of the {@link HandlerFactory} for creating message handlers based on reflection.
 * <p>
 * This factory supports a wide range of handler types including:
 * <ul>
 *     <li>Simple class-based handlers (e.g., annotated with {@code @HandleCommand}, {@code @HandleQuery}, etc.)</li>
 *     <li>{@link Stateful} handlers — persisted and associated via {@link Association}</li>
 *     <li>{@link SocketEndpoint} handlers — WebSocket-based interaction handlers</li>
 *     <li>{@link TrackSelf} annotated classes — handlers for self-tracking message types</li>
 * </ul>
 *
 * <h2>Customization</h2>
 * The factory is configured with the following pluggable components:
 * <ul>
 *     <li>A {@link MessageType} indicating the type of messages it supports (e.g., COMMAND, QUERY)</li>
 *     <li>A {@link HandlerDecorator} used to wrap all created handlers with additional behavior</li>
 *     <li>A list of {@link ParameterResolver}s to inject method parameters during handler invocation</li>
 *     <li>A {@link MessageFilter} that determines whether a message is applicable to a handler method</li>
 *     <li>A {@link HandlerRepository} supplier for managing persisted state in {@code @Stateful} handlers</li>
 *     <li>A {@link RepositoryProvider} for shared caching of handler state (e.g., in {@code SocketEndpointHandler})</li>
 * </ul>
 *
 * <h2>Handler Resolution Process</h2>
 * The factory inspects the provided target object (or class) and applies the following logic:
 * <ol>
 *     <li>If the target is annotated with {@link Stateful}, a {@link StatefulHandler} is created</li>
 *     <li>If the target is annotated with {@link SocketEndpoint}, a {@link SocketEndpointHandler} is created</li>
 *     <li>If the target is annotated with {@link TrackSelf}, a handler is created with a filter ensuring messages are routed to matching payload types</li>
 *     <li>Otherwise, a default handler is created using {@link DefaultHandler}</li>
 * </ol>
 *
 * <h2>Decorator Chaining</h2>
 * Any additional {@link HandlerInterceptor}s passed at creation are composed with the default decorator
 * and applied to the resulting handler.
 *
 * <h2>Search-Specific Filtering</h2>
 * For {@link MessageType#DOCUMENT} and {@link MessageType#CUSTOM}, additional filters like
 * {@link HandleDocumentFilter} and {@link HandleCustomFilter} are applied automatically.
 *
 * <p>
 * This class is the main entry point for reflective handler generation in Fluxzero. It is used by both local
 * and tracking-based handler registries to resolve method targets dynamically.
 *
 * @see HandlerFactory
 * @see HandlerConfiguration
 * @see HandlerInspector
 * @see StatefulHandler
 * @see SocketEndpointHandler
 * @see DefaultHandler
 */
public class DefaultHandlerFactory implements HandlerFactory {

    private final MessageType messageType;
    private final HandlerDecorator defaultDecorator;
    private final List<ParameterResolver<? super DeserializingMessage>> parameterResolvers;
    private final List<ParameterResolver<? super DeserializingMessage>> authenticatedResolvers;
    private final MessageFilter<? super DeserializingMessage> messageFilter;
    private final Class<? extends Annotation> handlerAnnotation;
    private final MethodInvocationValidator<? super DeserializingMessage> methodInvocationValidator;
    private final Function<Class<?>, HandlerRepository> handlerRepositorySupplier;
    private final RepositoryProvider repositoryProvider;
    private final boolean trackingMetricsEnabled;
    private final Serializer serializer;
    private volatile Predicate<Class<?>> registeredHandlerType = ignored -> false;
    private HandlerFactory fallbackFactory;
    private Supplier<? extends Collection<Class<?>>> modelGraphTypes = List::of;

    private final Set<StaticFileHandler> staticFileHandlers = ConcurrentHashMap.newKeySet();
    private final Set<OpenApiDocumentEndpoint> openApiDocumentEndpoints = ConcurrentHashMap.newKeySet();
    private final Set<ApiReferenceEndpoint> apiReferenceEndpoints = ConcurrentHashMap.newKeySet();
    private final Object webRouteRegistry;
    private final List<HandlerDecorator> decorators;
    private final AuthenticatingInterceptor authentication;

    public DefaultHandlerFactory(MessageType messageType, HandlerDecorator defaultDecorator,
                                 List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                 MethodInvocationValidator<? super DeserializingMessage> methodInvocationValidator,
                                 Function<Class<?>, HandlerRepository> handlerRepositorySupplier,
                                 RepositoryProvider repositoryProvider,
                                 boolean trackingMetricsEnabled,
                                 Serializer serializer) {
        this.messageType = messageType;
        this.defaultDecorator = defaultDecorator;
        this.decorators = defaultDecorator == null
                ? List.of() : HandlerDecorator.MergedDecorator.components(defaultDecorator);
        this.authentication = decorators.stream().filter(d -> d.getClass() == AuthenticatingInterceptor.class)
                .map(AuthenticatingInterceptor.class::cast).findFirst().orElse(null);
        this.webRouteRegistry = defaultDecorator instanceof WebsocketHandlerDecorator sockets
                ? WebHandlerMatcher.createRouteRegistry(sockets) : WebHandlerMatcher.createRouteRegistry();
        this.parameterResolvers = parameterResolvers;
        this.methodInvocationValidator = methodInvocationValidator;
        this.handlerRepositorySupplier = handlerRepositorySupplier;
        this.repositoryProvider = repositoryProvider;
        this.trackingMetricsEnabled = trackingMetricsEnabled;
        this.serializer = serializer;
        this.handlerAnnotation = getHandlerAnnotation(messageType);
        this.authenticatedResolvers = authentication == null ? parameterResolvers
                : authentication.bindSender(parameterResolvers, handlerAnnotation);
        var filter = computeMessageFilter();
        this.messageFilter = messageType == MessageType.SCHEDULE ? OWN_PERIODIC_PAYLOAD.and(filter) : filter;
    }

    /*
        A schedule handler method without a parameter handles the @Periodic payload class that declares it. It is not
        a handler of every schedule, as it would be in a class that is not a schedule payload itself.
     */
    private static final MessageFilter<DeserializingMessage> OWN_PERIODIC_PAYLOAD = new MessageFilter<>() {
        @Override
        public boolean test(DeserializingMessage message, Executable executable,
                            Class<? extends Annotation> handlerAnnotation, Class<?> targetClass) {
            return !declaresOwnPeriodicPayload(executable, targetClass)
                   || targetClass.isAssignableFrom(message.getPayloadClass());
        }

        @Override
        public MessageFilter<? super DeserializingMessage> prepare(Executable executable,
                                                                   Class<? extends Annotation> handlerAnnotation,
                                                                   Class<?> targetClass) {
            return declaresOwnPeriodicPayload(executable, targetClass)
                    ? (message, e, a, t) -> targetClass.isAssignableFrom(message.getPayloadClass())
                    : MessageFilter.allowAll();
        }
    };

    private static boolean declaresOwnPeriodicPayload(Executable executable, Class<?> targetClass) {
        return targetClass != null && executable.getParameterCount() == 0
               && ReflectionUtils.getTypeAnnotation(targetClass, Periodic.class) != null;
    }

    @Override
    public Optional<Handler<DeserializingMessage>> createHandler(Object target, HandlerFilter handlerFilter,
                                                                 List<HandlerInterceptor> extraInterceptors) {
        Class<?> targetClass = asClass(target);
        HandlerDecorator handlerDecorator =
                ObjectUtils.concat(extraInterceptors.stream(), Stream.of(defaultDecorator))
                        .reduce(HandlerDecorator::andThen).orElseThrow();
        Optional<Handler<DeserializingMessage>> result = Optional.of(configuration(handlerFilter))
                .filter(config -> isHandler(targetClass, config))
                .map(config -> createHandler(target, config, handlerDecorator));
        return result.isPresent() || fallbackFactory == null
                ? result
                : fallbackFactory.createHandler(
                        target, handlerFilter, extraInterceptors);
    }

    private HandlerConfiguration<DeserializingMessage> configuration(HandlerFilter handlerFilter) {
        return HandlerConfiguration.<DeserializingMessage>builder().methodAnnotation(handlerAnnotation)
                        .handlerFilter(handlerFilter).messageFilter(handlerFilter instanceof LocalDispatchFilter split
                                ? split.restrict(messageFilter) : handlerFilter instanceof TrackedHandlerFilter tracked
                                ? tracked.restrict(messageFilter) : messageFilter)
                        .methodInvocationValidator(methodInvocationValidator)
                        .requiresResolvedInput(authentication == null ? (type, method) -> false
                                : AuthenticatingInterceptor::requiresResolvedInput)
                        // Inspected for every message type, so that an invalid Model parameter fails the registration.
                        .describeParameterRoles(method -> GraphChangeHandlerDecorator.describesParameters(method)
                                && (messageType == MessageType.EVENT || messageType == MessageType.NOTIFICATION))
                        .build();
    }

    /**
     * Returns whether the handler of the given target comes from the fallback factory, because the target has no
     * handler methods of its own for this message type. Such a handler, like the automatic handler of a command with
     * an {@code @Apply} method, gives way to another handler of the same message.
     */
    public boolean usesFallback(Object target, HandlerFilter handlerFilter) {
        return fallbackFactory != null && !isHandler(asClass(target), configuration(handlerFilter));
    }

    /**
     * Prepares the command types reserved by this registration, without resolving arguments, loading stateful
     * instances, or invoking handler decorators. A registered {@link Stateful} handler reserves its declared
     * commands even when its repository contains no matching instance. Passive methods do not reserve commands;
     * the ordinary method preference order still applies when a passive and active declaration overlap.
     * <p>
     * Returns {@code null} for a non-command factory, or when a custom factory or an opaque parameter resolver
     * prevents structural selection.
     * Callers must retain their ordinary handler-selection path in that case. Custom resolvers can provide a
     * structural boundary through {@link ParameterResolver#mayApply(java.lang.reflect.Parameter, Annotation, Class)};
     * an explicit {@link HandleCommand#allowedClasses()} restriction also supplies a command-type boundary.
     * Runtime authorization, expiry and segment checks are deliberately not ownership checks.
     *
     * @param target registered target or target class
     * @param handlerFilter the registration's method filter
     * @return a prepared ownership predicate, or {@code null} for non-command or opaque custom selection
     */
    public Predicate<DeserializingMessage> prepareCommandOwnership(Object target, HandlerFilter handlerFilter) {
        if (getClass() != DefaultHandlerFactory.class || target instanceof Handler<?>) {
            return null;
        }
        if (messageType != MessageType.COMMAND) {
            return null;
        }
        MessageFilter<? super DeserializingMessage> filter = new PayloadFilter();
        filter = handlerFilter instanceof LocalDispatchFilter local ? local.restrict(filter)
                : handlerFilter instanceof TrackedHandlerFilter tracked ? tracked.restrict(filter) : filter;
        var config = HandlerConfiguration.<DeserializingMessage>builder().methodAnnotation(handlerAnnotation)
                .handlerFilter(handlerFilter).messageFilter(filter)
                .requiresResolvedInput(authentication == null ? (type, method) -> false
                        : AuthenticatingInterceptor::requiresResolvedInput).build();
        var result = CommandOwnership.prepare(target, config, parameterResolvers);
        Class<?> type = asClass(target);
        if (result != null && ifClass(target) != null
            && ReflectionUtils.getTypeAnnotation(type, Stateful.class) == null
            && (ReflectionUtils.getTypeAnnotation(type, TrackSelf.class) != null
                || type.getPackage() != null
                   && ReflectionUtils.getPackageAnnotation(type.getPackage(), TrackSelf.class).isPresent())) {
            return message -> type.isAssignableFrom(message.getPayloadClass())
                              && !hasMoreSpecificTrackSelfHandlerType(type, message.getPayloadClass())
                              && result.test(message);
        }
        return result;
    }

    private Handler<DeserializingMessage> createHandler(Object target, HandlerConfiguration<DeserializingMessage> config,
                                                        HandlerDecorator decorator) {
        Class<?> type = asClass(target);
        var expiry = messageType.isRequest()
                ? new ExpiredRequestDecorator(trackingMetricsEnabled, handlerAnnotation) : null;
        HandlerAuthorization selection = null;
        if (authentication != null && getClass() == DefaultHandlerFactory.class
            && ReflectionUtils.getTypeAnnotation(type, SocketEndpoint.class) == null) {
            boolean stateful = ReflectionUtils.getTypeAnnotation(type, Stateful.class) != null;
            selection = authentication.registration(stateful, ifClass(target) != null,
                    (message, invoker) -> expiry != null && expiry.isExpiredForHandler(message, invoker));
        }
        var handler = selection == null ? buildHandler(target, config) : buildHandler(target, config, selection);
        if (handler == null) {
            return null;
        }
        var original = expiry == null ? handler : expiry.wrap(handler);
        // Graph subscriptions need the structural match before any decorator participates.
        var decorated = selection == null ? decorator.wrap(original) : authentication.wrap(
                decorator == defaultDecorator ? decorators : HandlerDecorator.MergedDecorator.components(decorator),
                original, selection);
        return GraphChangeHandlerDecorator.wrapGraphChanges(decorated, messageType, original);
    }

    @Override
    public List<?> trackingTargets(Object target, HandlerFilter handlerFilter) {
        if (fallbackFactory == null) {
            return List.of(target);
        }
        return Stream.concat(
                        Stream.of(target),
                        fallbackFactory.trackingTargets(target, handlerFilter).stream())
                .distinct()
                .toList();
    }

    /**
     * Adds a fallback for handler vocabularies that are intentionally outside the standard {@code @Handle...}
     * annotations.
     * <p>
     * The regular handler path always wins. This method is intended for framework composition during configuration,
     * before the factory is shared with tracking.
     */
    public DefaultHandlerFactory withFallback(HandlerFactory fallbackFactory) {
        this.fallbackFactory = Objects.requireNonNull(fallbackFactory);
        return this;
    }

    /**
     * Supplies the independently registered model types used to document composed model-graph web responses.
     */
    public DefaultHandlerFactory withModelGraphTypes(
            Supplier<? extends Collection<Class<?>>> modelGraphTypes) {
        this.modelGraphTypes = Objects.requireNonNull(modelGraphTypes);
        return this;
    }

    /**
     * Configures how this factory determines whether a handler type is currently registered.
     *
     * <p>This is used to prefer a concrete self-tracking specialization over a registered base type without
     * suppressing explicitly registered base handlers when the specialization itself is absent.</p>
     *
     * @param registeredHandlerType predicate that returns {@code true} for active handler types
     */
    public void setRegisteredHandlerTypePredicate(Predicate<Class<?>> registeredHandlerType) {
        this.registeredHandlerType = registeredHandlerType;
    }

    protected boolean isHandler(Class<?> targetClass,
                                HandlerConfiguration<?> handlerConfiguration) {
        if (hasHandlerMethods(targetClass, handlerConfiguration)) {
            return true;
        }
        if (ReflectionUtils.getTypeAnnotation(targetClass, Stateful.class) != null
            && hasMemberHandlerMethods(targetClass, handlerConfiguration, new HashSet<>())) {
            return true;
        }
        return messageType == MessageType.WEBREQUEST && StaticFileHandler.isHandler(targetClass);
    }

    protected boolean hasMemberHandlerMethods(Class<?> targetClass, HandlerConfiguration<?> handlerConfiguration,
                                              Set<Class<?>> visitedTypes) {
        if (targetClass == null || Object.class.equals(targetClass) || !visitedTypes.add(targetClass)) {
            return false;
        }
        for (AccessibleObject location : ReflectionUtils.getAnnotatedProperties(targetClass, Member.class)) {
            Class<?> memberType = ReflectionUtils.getCollectionElementType(location)
                    .orElse(ReflectionUtils.getPropertyType(location));
            if (hasHandlerMethods(memberType, handlerConfiguration)
                || hasMemberHandlerMethods(memberType, handlerConfiguration, new HashSet<>(visitedTypes))) {
                return true;
            }
        }
        return false;
    }

    protected Handler<DeserializingMessage> buildHandler(@NonNull Object target,
                                                         HandlerConfiguration<DeserializingMessage> config) {
        return buildHandler(target, config, null);
    }

    private Handler<DeserializingMessage> buildHandler(Object target, HandlerConfiguration<DeserializingMessage> config,
                                                       HandlerAuthorization selection) {
        if (ifClass(target) instanceof Class<?> targetClass) {
            {
                Stateful handler = ReflectionUtils.getTypeAnnotation(targetClass, Stateful.class);
                if (handler != null) {
                    var statefulConfig = config;
                    var statefulHandler = new StatefulHandler(targetClass, selection == null
                                               ? createHandlerMatcher(targetClass, config)
                                               : matcher(targetClass, config, parameterResolvers, selection),
                                               handlerRepositorySupplier.apply(targetClass),
                                               parameterResolvers,
                                               e -> statefulConfig.getAnnotation(e).orElse(null),
                                               (memberType, resolvers) -> matcher(
                                                       memberType, statefulConfig, resolvers, selection),
                                               serializer, selection);
                    // Stateful web handling keeps its existing broad selection: body types are not wire types.
                    if (getClass() != DefaultHandlerFactory.class || messageType == MessageType.WEBREQUEST) {
                        return statefulHandler;
                    }
                    var filter = memoize(() -> statefulHandler.describeConsumerFilter(
                            (type, resolvers) -> describePayloads(type, statefulConfig, resolvers)));
                    return new Handler.DelegatingHandler<>(statefulHandler) {
                        @Override
                        public ConsumerFilter getConsumerFilter() {
                            return filter.get();
                        }

                        @Override
                        public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                            return delegate.getInvoker(message);
                        }
                    };
                }
            }

            {
                SocketEndpoint handler = ReflectionUtils.getTypeAnnotation(targetClass, SocketEndpoint.class);
                if (handler != null) {
                    var socketConfig = config;
                    return withStaticFiles(new SocketEndpointHandler(
                            targetClass, createHandlerMatcher(targetClass, socketConfig),
                            createHandlerMatcher(SocketEndpointHandler.SocketEndpointWrapper.class, socketConfig),
                            repositoryProvider, parameterResolvers,
                            e -> socketConfig.getAnnotation(e).orElse(null)), targetClass, socketConfig);
                }
            }

            {
                var trackSelf
                        = Optional.ofNullable(ReflectionUtils.getTypeAnnotation(targetClass, TrackSelf.class))
                        .or(() -> Optional.ofNullable(targetClass.getPackage())
                                .flatMap(p -> ReflectionUtils.getPackageAnnotation(p, TrackSelf.class)));
                if (trackSelf.isPresent()) {
                    MessageFilter<DeserializingMessage> selfFilter =
                            (message, method, handlerAnnotation, t) -> targetClass.isAssignableFrom(
                                    message.getPayloadClass()) && !hasMoreSpecificTrackSelfHandlerType(
                                    targetClass, message.getPayloadClass());
                    config = config.toBuilder().messageFilter(selfFilter.and(config.messageFilter())).build();
                    Function<DeserializingMessage, ?> supplier =
                            message -> targetClass.isAssignableFrom(message.getPayloadClass()) ? message.getPayload() : null;
                    return getClass() == DefaultHandlerFactory.class
                            ? createDefaultHandler(targetClass, supplier, config, targetClass, selection)
                            : createDefaultHandler(targetClass, supplier, config);
                }
            }

            return selection == null ? createDefaultHandler(targetClass, createTargetSupplier(targetClass), config)
                    : createDefaultHandler(targetClass, createTargetSupplier(targetClass), config, null, selection);
        }
        return selection == null ? createDefaultHandler(target, m -> target, config)
                : createDefaultHandler(target, m -> target, config, null, selection);
    }

    private boolean hasMoreSpecificTrackSelfHandlerType(Class<?> handlerType, Class<?> payloadType) {
        if (!payloadType.equals(handlerType) && registeredHandlerType.test(payloadType)) {
            return true;
        }
        for (Class<?> type = payloadType; type != null; type = type.getSuperclass()) {
            if (!type.equals(handlerType) && handlerType.isAssignableFrom(type)
                && registeredHandlerType.test(type) && isTrackSelfHandlerSpecialization(type)) {
                return true;
            }
        }
        return ReflectionUtils.getAllInterfaces(payloadType).stream()
                .filter(type -> !type.equals(handlerType) && handlerType.isAssignableFrom(type))
                .filter(registeredHandlerType)
                .anyMatch(this::isTrackSelfHandlerSpecialization);
    }

    private boolean isTrackSelfHandlerSpecialization(Class<?> type) {
        return type.getDeclaredAnnotation(TrackSelf.class) != null
               || type.getDeclaredAnnotation(Consumer.class) != null
               || Stream.concat(Stream.of(type.getDeclaredMethods()), Stream.of(type.getDeclaredConstructors()))
                       .flatMap(executable -> ReflectionUtils.getAnnotations(executable).stream())
                       .anyMatch(annotation -> annotation.annotationType().isAnnotationPresent(HandleMessage.class));
    }

    protected Function<DeserializingMessage, ?> createTargetSupplier(Class<?> targetClass) {
        if (ReflectionUtils.getDefaultConstructor(targetClass).isEmpty()) {
            // Null makes instance methods ineligible for non-self payloads without trying to instantiate the class.
            return m -> targetClass.isAssignableFrom(m.getPayloadClass()) ? m.getPayload() : null;
        }
        Supplier<Object> instanceSupplier = memoize(() -> ReflectionUtils.asInstance(targetClass));
        return m -> targetClass.isAssignableFrom(m.getPayloadClass()) ? m.getPayload() : instanceSupplier.get();
    }

    protected Handler<DeserializingMessage> createDefaultHandler(
            Object target, Function<DeserializingMessage, ?> targetSupplier,
            HandlerConfiguration<DeserializingMessage> config) {
        return createDefaultHandler(target, targetSupplier, config, null, null);
    }

    private Handler<DeserializingMessage> createDefaultHandler(
            Object target, Function<DeserializingMessage, ?> targetSupplier,
            HandlerConfiguration<DeserializingMessage> config, Class<?> selfPayloadType, HandlerAuthorization selection) {
        Class<?> targetClass = asClass(target);
        HandlerMatcher<Object, DeserializingMessage> matcher = selection == null ? createHandlerMatcher(target, config)
                : matcher(target, config, parameterResolvers, selection);
        List<ConsumerFilter> helperFilters = messageType == MessageType.WEBREQUEST ? new ArrayList<>() : List.of();
        java.util.function.Supplier<ConsumerFilter> consumerFilter = () -> {
            if (getClass() != DefaultHandlerFactory.class) {
                return null;
            }
            ConsumerFilter filter = matcher.getClass() == WebHandlerMatcher.class
                    ? ((WebHandlerMatcher) matcher).getConsumerFilter()
                    : selfPayloadType == null ? describePayloads(targetClass, config)
                    : describeSelfPayload(selfPayloadType);
            return helperFilters.isEmpty() ? filter
                    : ConsumerFilter.union(Stream.concat(Stream.of(filter), helperFilters.stream()).toList());
        };
        Handler<DeserializingMessage> handler = (target instanceof Class<?>
                ? DefaultHandler.forPayloadTarget(targetClass, targetSupplier, matcher)
                : DefaultHandler.forTarget(targetClass, target, matcher)).withConsumerFilter(consumerFilter);
        if (messageType == MessageType.WEBREQUEST) {
            for (OpenApiDocumentEndpoint endpoint : OpenApiDocumentEndpoint.forHandler(
                    targetClass, target, modelGraphTypes)) {
                if (openApiDocumentEndpoints.add(endpoint)) {
                    endpoint.validateResources();
                    handler = handler.or(createDefaultHandler(endpoint, m -> endpoint, config));
                } else {
                    describeSharedWebHelper(endpoint, config, helperFilters);
                }
            }
            for (ApiReferenceEndpoint endpoint : ApiReferenceEndpoint.forHandler(targetClass)) {
                if (apiReferenceEndpoints.add(endpoint)) {
                    handler = handler.or(createDefaultHandler(endpoint, m -> endpoint, config));
                } else {
                    describeSharedWebHelper(endpoint, config, helperFilters);
                }
            }
        }
        return withStaticFiles(handler, targetClass, config, helperFilters);
    }

    private Handler<DeserializingMessage> withStaticFiles(
            Handler<DeserializingMessage> handler, Class<?> targetClass,
            HandlerConfiguration<DeserializingMessage> config) {
        List<ConsumerFilter> helperFilters = new ArrayList<>();
        Handler<DeserializingMessage> result = withStaticFiles(handler, targetClass, config, helperFilters);
        if (helperFilters.isEmpty()) {
            return result;
        }
        // Socket endpoints do not have the DefaultHandler's filter supplier. Preserve their invocation path.
        var filter = memoize(() -> ConsumerFilter.union(
                Stream.concat(Stream.of(result.getConsumerFilter()), helperFilters.stream()).toList()));
        return new Handler.DelegatingHandler<>(result) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                return filter.get();
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return delegate.getInvoker(message);
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return delegate.getInvokerOrNull(message);
            }

            @Override
            public HandlerMethod<DeserializingMessage> getHandlerMethodOrNull(DeserializingMessage message) {
                return delegate.getHandlerMethodOrNull(message);
            }

            @Override
            public HandlerMethodPlan<DeserializingMessage> getHandlerMethodPlanOrNull(DeserializingMessage message) {
                return delegate.getHandlerMethodPlanOrNull(message);
            }

            @Override
            public HandlerMethodPlanner<DeserializingMessage> getHandlerMethodPlanner() {
                return delegate.getHandlerMethodPlanner();
            }
        };
    }

    private Handler<DeserializingMessage> withStaticFiles(
            Handler<DeserializingMessage> handler, Class<?> targetClass,
            HandlerConfiguration<DeserializingMessage> config, List<ConsumerFilter> helperFilters) {
        if (messageType == MessageType.WEBREQUEST) {
            for (StaticFileHandler h : StaticFileHandler.forTargetClass(targetClass)) {
                if (staticFileHandlers.add(h)) {
                    var messageFilter = config.messageFilter().and((m, e, a, t)-> {
                        if (m instanceof DeserializingMessage dm) {
                            var context = DefaultWebRequestContext.getWebRequestContext(dm);
                            return context != null && !context.matchesAny(h.getIgnorePaths());
                        }
                        return true;
                    });
                    var staticHandlerConfig = config.toBuilder().messageFilter(messageFilter).build();
                    handler = handler.or(createDefaultHandler(h, m -> h, staticHandlerConfig));
                } else {
                    describeSharedWebHelper(h, config, helperFilters);
                }
            }
        }
        return handler;
    }

    private void describeSharedWebHelper(Object helper, HandlerConfiguration<DeserializingMessage> config,
                                         List<ConsumerFilter> filters) {
        if (getClass() == DefaultHandlerFactory.class) {
            // Local registration and grouped consumer preparation can assign a shared helper to different targets.
            // Keep its declared routes eligible without changing the single invocation owner or its route registry.
            filters.add(WebHandlerMatcher.create(helper, parameterResolvers, config).getConsumerFilter());
        }
    }

    private ConsumerFilter describePayloads(Class<?> targetClass, HandlerConfiguration<DeserializingMessage> config) {
        return describePayloads(targetClass, config, parameterResolvers);
    }

    private ConsumerFilter describePayloads(Class<?> targetClass, HandlerConfiguration<DeserializingMessage> config,
                                           List<ParameterResolver<? super DeserializingMessage>> parameterResolvers) {
        List<ConsumerFilter.PayloadType> inputs = new ArrayList<>();
        for (var executable : Stream.concat(ReflectionUtils.getAllMethods(targetClass).stream(),
                                            Stream.of(targetClass.getDeclaredConstructors()))
                .filter(method -> config.methodMatches(targetClass, method)).toList()) {
            var annotation = config.getAnnotation(executable).orElse(null);
            var allowed = ReflectionUtils.getAnnotationAs(executable, handlerAnnotation, PayloadFilter.HandleAnnotation.class)
                    .map(PayloadFilter.HandleAnnotation::getAllowedClasses).orElse(List.of());
            List<Class<?>> required = null;
            if (!allowed.isEmpty() && allowed.stream().allMatch(DefaultHandlerFactory::isClosedPayloadType)) {
                required = allowed;
            } else {
                for (var parameter : executable.getParameters()) {
                    if (!isClosedPayloadType(parameter.getType())) {
                        continue;
                    }
                    var resolvers = parameterResolvers.stream()
                            .filter(io.fluxzero.common.ObjectUtils.silentTest(resolver -> resolver.mayApply(executable, targetClass)))
                            .filter(resolver -> resolver.mayApply(parameter, annotation, targetClass)).toList();
                    if (resolvers.stream().anyMatch(resolver -> resolver.getClass() == PayloadParameterResolver.class)
                        && resolvers.stream().allMatch(resolver -> resolver.getClass() == PayloadParameterResolver.class)) {
                        required = List.of(parameter.getType());
                        break;
                    }
                }
            }
            if (required == null) {
                return null;
            }
            for (Class<?> type : required) {
                inputs.add(new ConsumerFilter.PayloadType(type.getName(), null));
                inputs.add(new ConsumerFilter.PayloadType(type.getName() + "<", null, true));
            }
        }
        return ConsumerFilter.select(null, 0L, ConsumerFilter.VERSION, null, inputs.stream().distinct().toList(), null, List.of());
    }

    private static boolean isClosedPayloadType(Class<?> type) {
        // Arrays are covariant; sealed reflection may omit unloadable permitted subclasses. Neither proves closure.
        return !type.isArray() && Modifier.isFinal(type.getModifiers());
    }

    private static ConsumerFilter describeSelfPayload(Class<?> type) {
        if (!isClosedPayloadType(type)) {
            return null;
        }
        return ConsumerFilter.select(null, 0L, ConsumerFilter.VERSION, null,
                                     List.of(new ConsumerFilter.PayloadType(type.getName(), null),
                                             new ConsumerFilter.PayloadType(type.getName() + "<", null, true)),
                                     null, List.of());
    }

    protected Class<? extends Annotation> getHandlerAnnotation(MessageType messageType) {
        return switch (messageType) {
            case COMMAND -> HandleCommand.class;
            case EVENT -> HandleEvent.class;
            case NOTIFICATION -> HandleNotification.class;
            case QUERY -> HandleQuery.class;
            case RESULT -> HandleResult.class;
            case ERROR -> HandleError.class;
            case SCHEDULE -> HandleSchedule.class;
            case METRICS -> HandleMetrics.class;
            case WEBREQUEST -> HandleWeb.class;
            case WEBRESPONSE -> HandleWebResponse.class;
            case DOCUMENT -> HandleDocument.class;
            case CUSTOM -> HandleCustom.class;
        };
    }

    private HandlerMatcher<Object, DeserializingMessage> matcher(
            Object target, HandlerConfiguration<DeserializingMessage> config,
            List<ParameterResolver<? super DeserializingMessage>> resolvers, HandlerAuthorization selection) {
        if (selection == null) {
            return createHandlerMatcher(target, config, resolvers);
        }
        // Only these matchers participate in the sender binding. Association lookup, socket
        // endpoints and custom factories keep the original message-based resolvers.
        resolvers = resolvers == parameterResolvers ? authenticatedResolvers
                : authentication.bindSender(resolvers, handlerAnnotation);
        if (messageType == MessageType.WEBREQUEST) {
            return WebHandlerMatcher.create(target, resolvers, config, webRouteRegistry, selection);
        }
        Class<?> type = asClass(target);
        var methods = HandlerInspector.inspectMethods(type, resolvers, config);
        var groups = selection.groups(methods, null);
        if (groups.isEmpty()) {
            return new HandlerInspector.ObjectHandlerMatcher<>(methods, config.invokeMultipleMethods());
        }
        boolean dynamic = methods.stream().anyMatch(m -> groups.containsKey(m.getExecutable())
                && (m.isDescribeParameterRoles() || !m.getMessageFilter().isAlwaysTrue()
                    || !m.isOnlyPreparedParameterResolvers()));
        return new HandlerInspector.ObjectHandlerMatcher<>(methods, false) {
            @Override
            protected HandlerMethodPreparation<DeserializingMessage> prepareWinner(
                    HandlerInput<DeserializingMessage> input,
                    List<HandlerMethodApplicability<DeserializingMessage>> candidates, int selected) {
                var winner = candidates.get(selected).preparation();
                var group = groups.get(winner.plan().getMethod());
                return group != null && input instanceof LocalExecution execution && !(target instanceof Class<?>)
                       && messageType == MessageType.QUERY ? group.prepare(execution, candidates) : winner;
            }

            @Override
            public HandlerInvoker getInvokerOrNull(Object instance, DeserializingMessage message) {
                var visited = dynamic ? new IdentityHashMap<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker>(2)
                        : null;
                var winner = super.getInvokerOrNull(instance, message, visited);
                var group = winner == null ? null : groups.get(winner.getMethod());
                return group == null ? winner : group.select(instance, message, winner, visited);
            }
        };
    }

    protected HandlerMatcher<Object, DeserializingMessage> createHandlerMatcher(
            Object target, HandlerConfiguration<DeserializingMessage> config) {
        return createHandlerMatcher(target, config, parameterResolvers);
    }

    @SuppressWarnings("SwitchStatementWithTooFewBranches")
    protected HandlerMatcher<Object, DeserializingMessage> createHandlerMatcher(
            Object target, HandlerConfiguration<DeserializingMessage> config,
            List<ParameterResolver<? super DeserializingMessage>> parameterResolvers) {
        return switch (messageType) {
            case WEBREQUEST -> WebHandlerMatcher.create(target, parameterResolvers, config, webRouteRegistry);
            default -> HandlerInspector.inspect(ReflectionUtils.asClass(target), parameterResolvers, config);
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    protected MessageFilter<? super DeserializingMessage> computeMessageFilter() {
        var defaultFilter = new PayloadFilter().and(new SegmentFilter());
        MessageFilter result = switch (messageType) {
            case CUSTOM -> defaultFilter.and((MessageFilter) new HandleCustomFilter());
            case DOCUMENT -> defaultFilter.and((MessageFilter) new HandleDocumentFilter());
            default -> defaultFilter;
        };
        return parameterResolvers.stream().flatMap(r -> r instanceof MessageFilter<?>
                        ? Stream.of((MessageFilter<HasMessage>) r) : Stream.empty())
                .reduce(MessageFilter::and).map(f -> f.and(result)).orElse(result);
    }

}
