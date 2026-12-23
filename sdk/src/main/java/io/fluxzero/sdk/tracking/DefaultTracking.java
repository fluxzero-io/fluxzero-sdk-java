/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMethod;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.exception.FunctionalException;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.persisting.search.DocumentMessageReader;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.web.WebRequest;
import lombok.Synchronized;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.LocalDate;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.common.ObjectUtils.unwrapException;
import static io.fluxzero.sdk.common.ClientUtils.getLocalHandlerAnnotation;
import static io.fluxzero.sdk.common.ClientUtils.waitForResults;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.ASYNC;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.DEFAULT;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.SYNC;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_HANDSHAKE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static java.lang.String.format;
import static java.util.concurrent.CompletableFuture.supplyAsync;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

/**
 * Default implementation of the {@link Tracking} interface that coordinates message tracking for a specific
 * {@link MessageType}.
 * <p>
 * This class is responsible for:
 * <ul>
 *   <li>Assigning handler objects to appropriate {@link ConsumerConfiguration}s based on declared filters</li>
 *   <li>Creating and managing {@link Tracker} instances for those consumers and their associated topics</li>
 *   <li>Ensuring messages are deserialized, dispatched, and (if applicable) responded to with proper error handling</li>
 *   <li>Invoking handlers using the provided {@link HandlerFactory} and {@link HandlerInvoker}</li>
 *   <li>Integrating with {@link ResultGateway} to send back command/query/web responses when needed</li>
 * </ul>
 *
 * <p>
 * Supports per-consumer batch interceptors and general batch processing logic, including:
 * <ul>
 *   <li>Functional and technical exception management with retry hooks</li>
 *   <li>Tracking exclusivity to prevent handlers from being assigned to multiple consumers simultaneously</li>
 *   <li>Internal shutdown coordination and pending message flushes via {@link #close()}</li>
 * </ul>
 *
 * <h2>Typical Usage</h2>
 * This class is used internally when starting a {@link Fluxzero#registerHandlers(List)} invocation
 * for a given {@link MessageType}, and typically shouldn't be used directly by application developers.
 *
 * @see Tracking
 * @see ConsumerConfiguration
 * @see Tracker
 * @see ResultGateway
 */
@Slf4j
public class DefaultTracking implements Tracking {
    private static final LocalDate PER_HANDLER_DEFAULTS_VERSION = LocalDate.of(2026, 5, 20);
    private static final CompletionStage<Void> completedReport = CompletableFuture.completedFuture(null);

    private final HandlerFilter handlerFilter = (t, m) -> getLocalHandlerAnnotation(t, m)
            .map(LocalHandler::allowExternalMessages).orElse(true);
    private final MessageType messageType;
    private final ResultGateway resultGateway;
    private final List<ConsumerConfiguration> customConfigurations;
    private final List<ConsumerConfiguration> defaultConfigurations;
    private final Serializer serializer;
    private final HandlerFactory handlerFactory;
    private final BiConsumer<Object, ConsumerConfiguration> handlerInitializer;

    private final Map<ConsumerConfiguration, List<Handler<DeserializingMessage>>> startedHandlers =
            new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, List<HandlerGroup>> startedHandlerGroups = new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, Map<String, TopicTracker>> startedTopics = new LinkedHashMap<>();
    /** Whether all consumers are being stopped. Only used while holding the lock of the synchronized methods. */
    private boolean closing;
    private final Set<CompletableFuture<?>> outstandingRequests = ConcurrentHashMap.newKeySet();
    private final ExecutorService messageHandlerExecutor = newWorkerPool("tracking-message-handler", 8);
    private final ThreadLocal<SegmentedBatchHandlerQueue> batchHandlerQueue = new ThreadLocal<>();
    private final AtomicReference<Registration> shutdownFunction = new AtomicReference<>(Registration.noOp());
    private final ConcurrentHashMap<Class<?>, Integer> registeredHandlerTypes = new ConcurrentHashMap<>();

    public DefaultTracking(MessageType messageType, ResultGateway resultGateway,
                           List<ConsumerConfiguration> customConfigurations,
                           List<ConsumerConfiguration> defaultConfigurations, Serializer serializer,
                           HandlerFactory handlerFactory) {
        this(messageType, resultGateway, customConfigurations, defaultConfigurations, serializer, handlerFactory,
             (handler, configuration) -> {
             });
    }

    public DefaultTracking(MessageType messageType, ResultGateway resultGateway,
                           List<ConsumerConfiguration> customConfigurations,
                           List<ConsumerConfiguration> defaultConfigurations, Serializer serializer,
                           HandlerFactory handlerFactory,
                           BiConsumer<Object, ConsumerConfiguration> handlerInitializer) {
        this.messageType = messageType;
        this.resultGateway = resultGateway;
        this.customConfigurations = customConfigurations;
        this.defaultConfigurations = defaultConfigurations;
        this.serializer = serializer;
        this.handlerFactory = handlerFactory;
        this.handlerInitializer = handlerInitializer;
    }

    /**
     * Starts tracking by assigning the given handlers to configured consumers and creating topic-specific or shared
     * trackers.
     * <p>
     * Throws a {@link TrackingException} if handlers can't be matched to consumers.
     *
     * @param fluxzero the owning {@link Fluxzero} instance
     * @param handlers      the handler instances to assign and activate
     * @return a {@link Registration} that can be used to stop all created trackers
     * @throws TrackingException if no consumer is found for a handler
     */
    @SuppressWarnings("unchecked")
    @Override
    @Synchronized
    public Registration start(Fluxzero fluxzero, List<?> handlers) {
        return fluxzero.apply(fc -> {
            if (handlerFactory instanceof DefaultHandlerFactory defaultHandlerFactory) {
                defaultHandlerFactory.setRegisteredHandlerTypePredicate(registeredHandlerTypes::containsKey);
            }
            Set<Class<?>> handlerTypes = handlers.stream().map(handler -> handler instanceof Handler<?> h
                            ? h.getTargetClass() : ReflectionUtils.asClass(handler))
                    .filter(Objects::nonNull).collect(toSet());
            handlerTypes.forEach(type -> registeredHandlerTypes.merge(type, 1, Integer::sum));
            try {
                return startHandlers(fc, handlers, handlerTypes);
            } catch (RuntimeException | Error e) {
                unregisterHandlerTypes(handlerTypes);
                throw e;
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Registration startHandlers(Fluxzero fluxzero, List<?> handlers, Set<Class<?>> handlerTypes) {
        Map<ConsumerConfiguration, List<Object>> assignedHandlers = assignHandlersToConsumers(fluxzero, handlers);
        assignedHandlers.forEach((configuration, targets) ->
                targets.forEach(target -> handlerInitializer.accept(target, configuration)));
        Map<Object, List<ConsumerConfiguration>> consumersByHandler = new IdentityHashMap<>();
        assignedHandlers.forEach((config, matches) ->
                matches.forEach(target -> consumersByHandler.computeIfAbsent(target, t -> new ArrayList<>())
                        .add(config)));
        Map<ConsumerConfiguration, List<Handler<DeserializingMessage>>> consumers =
                assignedHandlers.entrySet().stream().flatMap(e -> {
                    List<Handler<DeserializingMessage>> converted = e.getValue().stream().flatMap(target -> {
                        HandlerDecorator decorator =
                                conditionalExclusivityDecorator(e.getKey(), consumersByHandler.get(target));
                        if (target instanceof Handler<?> handler) {
                            return Stream.of(decorator.wrap((Handler<DeserializingMessage>) handler));
                        }
                        return handlerFactory.createHandler(target, handlerFilter,
                                                            e.getKey().getHandlerInterceptors())
                                .map(decorator::wrap).stream();
                    }).collect(toList());
                    return converted.isEmpty() ? Stream.empty() :
                            Stream.of(new SimpleEntry<>(e.getKey(), converted));
                }).collect(toMap(Entry::getKey, Entry::getValue));

        List<Registration> activated = new ArrayList<>(consumers.size());
        try {
            for (var entry : consumers.entrySet()) {
                activated.add(registerConsumerHandlers(entry.getKey(), entry.getValue(), fluxzero));
            }
            Registration registration = registrationWithHandlerTypes(() -> cancelRegistrations(activated), handlerTypes);
            shutdownFunction.updateAndGet(previous -> () -> cancelRegistrations(List.of(previous, registration)));
            return registration;
        } catch (RuntimeException | Error failure) {
            try {
                cancelRegistrations(activated.reversed());
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }

    private static void cancelRegistrations(List<Registration> registrations) {
        Throwable failure = null;
        for (Registration registration : registrations) {
            try {
                registration.cancel();
            } catch (RuntimeException | Error e) {
                if (failure == null) { failure = e; }
                else if (failure != e) { failure.addSuppressed(e); }
            }
        }
        if (failure instanceof RuntimeException e) { throw e; }
        if (failure instanceof Error e) { throw e; }
    }

    private Registration registrationWithHandlerTypes(Registration handlerRegistration, Set<Class<?>> handlerTypes) {
        AtomicBoolean cancelled = new AtomicBoolean();
        return () -> {
            if (cancelled.compareAndSet(false, true)) {
                try {
                    handlerRegistration.cancel();
                } finally {
                    unregisterHandlerTypes(handlerTypes);
                }
            }
        };
    }

    private void unregisterHandlerTypes(Set<Class<?>> handlerTypes) {
        handlerTypes.forEach(type -> registeredHandlerTypes.computeIfPresent(
                type, (ignored, count) -> count == 1 ? null : count - 1));
    }

    private Registration registerConsumerHandlers(ConsumerConfiguration configuration,
                                                  List<Handler<DeserializingMessage>> handlers, Fluxzero fluxzero) {
        var addedHandlers = List.copyOf(handlers);
        HandlerGroup group = new HandlerGroup(addedHandlers);
        List<Handler<DeserializingMessage>> activeHandlers =
                startedHandlers.computeIfAbsent(configuration, ignored -> new ActiveHandlers());
        activeHandlers.addAll(addedHandlers);
        startedHandlerGroups.computeIfAbsent(configuration, ignored -> new ArrayList<>()).add(group);
        List<String> retainedTopics;
        try {
            retainedTopics = retainTrackingTopics(configuration, activeHandlers, addedHandlers, fluxzero);
        } catch (RuntimeException | Error failure) {
            try {
                unregisterConsumerHandlers(configuration, group, List.of());
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        AtomicBoolean cancelled = new AtomicBoolean();
        return () -> {
            if (cancelled.compareAndSet(false, true)) {
                unregisterConsumerHandlers(configuration, group, retainedTopics);
            }
        };
    }

    @Synchronized
    private void unregisterConsumerHandlers(ConsumerConfiguration configuration,
                                            HandlerGroup group,
                                            List<String> topics) {
        List<Registration> cleanup = new ArrayList<>();
        if (closing) {
            // Other registrations may share these trackers. Stop them all before any registration gives up its handlers.
            Optional.ofNullable(startedTopics.get(configuration)).ifPresent(
                    trackers -> trackers.values().forEach(tracker -> cleanup.add(() -> tracker.stop(false))));
        }
        cleanup.add(() -> releaseTrackingTopics(configuration, topics));
        cleanup.add(() -> removeHandlerGroup(configuration, group));
        cancelRegistrations(cleanup);
    }

    private void removeHandlerGroup(ConsumerConfiguration configuration, HandlerGroup removed) {
        List<HandlerGroup> groups = startedHandlerGroups.get(configuration);
        if (groups == null) {
            return;
        }
        int offset = 0;
        for (int i = 0; i < groups.size(); i++) {
            HandlerGroup group = groups.get(i);
            if (group == removed) {
                boolean stopped = closing || isLastRegistration(configuration);
                // A stopped tracker may still be processing a batch with this list. Leave its handlers in place then.
                if (!stopped) {
                    // A handler object may occur in multiple groups. Remove this group's exact occurrence range.
                    startedHandlers.get(configuration).subList(offset, offset + group.handlers.size()).clear();
                }
                groups.remove(i);
                if (groups.isEmpty()) {
                    startedHandlerGroups.remove(configuration);
                    startedHandlers.remove(configuration);
                }
                return;
            }
            offset += group.handlers.size();
        }
    }

    /** True if the consumer has no active trackers and only one registration left, whose handlers then stay in place. */
    private boolean isLastRegistration(ConsumerConfiguration configuration) {
        List<HandlerGroup> groups = startedHandlerGroups.get(configuration);
        return !startedTopics.containsKey(configuration) && groups != null && groups.size() == 1;
    }

    /** Identity-owned registration slice; handler objects stay unchanged in the dispatch list. */
    private static final class HandlerGroup {
        private final List<Handler<DeserializingMessage>> handlers;

        private HandlerGroup(List<Handler<DeserializingMessage>> handlers) {
            this.handlers = handlers;
        }
    }

    /**
     * Matches the given handlers to known {@link ConsumerConfiguration}s using handler filters and exclusivity rules.
     * <p>
     * Throws a {@link TrackingException} if:
     * <ul>
     *   <li>No consumer is found for a handler</li>
     *   <li>Conflicting consumers have been defined for the same handler</li>
     * </ul>
     */
    private Map<ConsumerConfiguration, List<Object>> assignHandlersToConsumers(Fluxzero fluxzero, List<?> handlers) {
        List<ConsumerConfiguration> explicitConfigurations = explicitConfigurations(handlers).toList();
        if (useSharedDefaultAppConsumerForUnconfiguredHandlers(fluxzero)) {
            return assignHandlersToConsumers(
                    handlers, Stream.concat(explicitConfigurations.stream(), defaultConfigurations.stream()));
        }
        List<Object> fallbackHandlers = fallbackHandlers(handlers, explicitConfigurations);
        return assignHandlersToConsumers(
                handlers, Stream.concat(explicitConfigurations.stream(),
                                        defaultConsumerConfigurations(fluxzero, fallbackHandlers)));
    }

    private Stream<ConsumerConfiguration> explicitConfigurations(List<?> handlers) {
        return Stream.concat(
                ConsumerConfiguration.configurations(handlers.stream().map(ReflectionUtils::asClass).collect(toList())),
                customConfigurations.stream()).map(this::resolveDefaultHandlingMode);
    }

    private ConsumerConfiguration resolveDefaultHandlingMode(ConsumerConfiguration configuration) {
        if (configuration.getHandlingMode() != DEFAULT) {
            return configuration;
        }
        ConsumerHandlingMode fallbackMode = defaultConfigurations.stream().findFirst()
                .map(ConsumerConfiguration::getHandlingMode)
                .filter(mode -> mode != DEFAULT)
                .orElse(SYNC);
        return configuration.toBuilder().handlingMode(fallbackMode).build();
    }

    private Map<ConsumerConfiguration, List<Object>> assignHandlersToConsumers(
            List<?> handlers, Stream<ConsumerConfiguration> configurations) {
        var unassignedHandlers = new ArrayList<Object>(handlers);
        var result = normalizeConfigurations(configurations).stream().map(config -> {
            var matches =
                    unassignedHandlers.stream().filter(h -> config.getHandlerFilter().test(h)).toList();
            if (config.exclusive() && !config.conditionallyExclusive()) {
                unassignedHandlers.removeAll(matches);
            }
            return Map.entry(config, matches);
        }).collect(toMap(Entry::getKey, Entry::getValue));
        unassignedHandlers.removeAll(
                result.values().stream().flatMap(Collection::stream).distinct().toList());
        unassignedHandlers.forEach(h -> {
            throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                    "No consumer configuration found for handler",
                    "Fluxzero could not match handler `%s` to any configured consumer.".formatted(h),
                    "Annotate the handler, class, or package with @Consumer, or add a ConsumerConfiguration whose "
                    + "handlerFilter matches this handler.",
                    h, null));
        });
        return result;
    }

    private static boolean useSharedDefaultAppConsumerForUnconfiguredHandlers(Fluxzero fluxzero) {
        return unconfiguredHandlerConsumerMode(fluxzero.propertySource())
               == UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
    }

    private static UnconfiguredHandlerConsumerMode unconfiguredHandlerConsumerMode(PropertySource propertySource) {
        String configuredMode = propertySource.get(
                ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY);
        if (configuredMode != null) {
            return parseUnconfiguredHandlerConsumerMode(configuredMode);
        }
        return defaultsVersionUsesPerHandlerConsumers(propertySource)
                ? UnconfiguredHandlerConsumerMode.PER_HANDLER
                : UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
    }

    private static UnconfiguredHandlerConsumerMode parseUnconfiguredHandlerConsumerMode(String mode) {
        String normalized = mode.trim();
        if (ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.PER_HANDLER;
        }
        if (ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Invalid unconfigured handler consumer mode",
                "Property `%s` must be `%s` or `%s`, but found `%s`.".formatted(
                        ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                        ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE,
                        ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE, mode),
                "Set a supported mode, or remove the property to derive the default from `%s`.".formatted(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY),
                null, mode));
    }

    private static boolean defaultsVersionUsesPerHandlerConsumers(PropertySource propertySource) {
        try {
            return ApplicationProperties.defaultsVersionAtLeast(propertySource, PER_HANDLER_DEFAULTS_VERSION);
        } catch (IllegalArgumentException e) {
            throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                    "Invalid Fluxzero defaults version",
                    e.getMessage(),
                    "Set a date like `2026.05.20`, or remove the property to use compatibility defaults.",
                    null, propertySource.get(ApplicationProperties.DEFAULTS_VERSION_PROPERTY)), e);
        }
    }

    private enum UnconfiguredHandlerConsumerMode {
        DEFAULT_APP_CONSUMER,
        PER_HANDLER
    }

    private List<Object> fallbackHandlers(List<?> handlers, Collection<ConsumerConfiguration> configurations) {
        var fallbackHandlers = new ArrayList<Object>(handlers);
        normalizeConfigurations(configurations.stream()).forEach(config -> {
            var matches = fallbackHandlers.stream().filter(h -> config.getHandlerFilter().test(h)).toList();
            if (config.exclusive() && !config.conditionallyExclusive()) {
                fallbackHandlers.removeAll(matches);
            }
        });
        return fallbackHandlers;
    }

    private List<ConsumerConfiguration> normalizeConfigurations(Stream<ConsumerConfiguration> configurations) {
        return configurations
                .sorted(Comparator.comparing(ConsumerConfiguration::exclusive))
                .map(ConsumerConfiguration::ordered)
                .map(ConsumerConfiguration::substituteProperties)
                .collect(toMap(ConsumerConfiguration::getName, Function.identity(),
                               DefaultTracking::mergeConfigurations, LinkedHashMap::new))
                .values().stream().toList();
    }

    private static ConsumerConfiguration mergeConfigurations(ConsumerConfiguration a, ConsumerConfiguration b) {
        if (a.equals(b)) {
            return a.toBuilder().handlerFilter(a.getHandlerFilter().or(b.getHandlerFilter())).build();
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Consumer name is configured more than once",
                "Fluxzero found multiple different consumer configurations named `%s`.".formatted(
                        a.getName()),
                "Use unique consumer names, or make the repeated @Consumer configurations identical so "
                + "Fluxzero can merge their handler filters.",
                null, a.getName()));
    }

    private Stream<ConsumerConfiguration> defaultConsumerConfigurations(Fluxzero fluxzero, List<Object> handlers) {
        if (handlers.isEmpty() || defaultConfigurations.isEmpty()) {
            return Stream.empty();
        }
        ConsumerConfiguration template = defaultConfigurations.getFirst();
        List<Class<?>> handlerTypes = handlers.stream().map(ReflectionUtils::asClass).distinct().toList();
        Map<String, Integer> simpleNameCounts = new HashMap<>();
        handlerTypes.stream().map(DefaultTracking::consumerSimpleName)
                .forEach(name -> simpleNameCounts.merge(name, 1, Integer::sum));
        return handlerTypes.stream().map(handlerType -> defaultConsumerConfiguration(
                fluxzero.client().name(), template, handlerType,
                simpleNameCounts.get(consumerSimpleName(handlerType)) > 1));
    }

    private static ConsumerConfiguration defaultConsumerConfiguration(
            String applicationName, ConsumerConfiguration template, Class<?> handlerType, boolean includePackageName) {
        Predicate<Object> handlerFilter = h -> ReflectionUtils.asClass(h).equals(handlerType);
        return template.toBuilder()
                .name(defaultConsumerName(applicationName, handlerType, includePackageName))
                .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                .build();
    }

    private static String defaultConsumerName(String applicationName, Class<?> handlerType,
                                              boolean includePackageName) {
        String handlerName = includePackageName ? handlerType.getName() : consumerSimpleName(handlerType);
        String sanitizedHandlerName = handlerName.replace('.', '_').replace('$', '_');
        return applicationName == null || applicationName.isBlank() ? sanitizedHandlerName
                : "%s_%s".formatted(applicationName, sanitizedHandlerName);
    }

    private static String consumerSimpleName(Class<?> handlerType) {
        String simpleName = handlerType.getSimpleName();
        return simpleName == null || simpleName.isBlank() ? handlerType.getName() : simpleName;
    }

    private HandlerDecorator conditionalExclusivityDecorator(ConsumerConfiguration currentConfig,
                                                             List<ConsumerConfiguration> handlerConsumers) {
        if (handlerConsumers == null || handlerConsumers.stream().noneMatch(ConsumerConfiguration::conditionallyExclusive)) {
            return HandlerDecorator.noOp;
        }
        return handler -> new Handler<>() {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                var index = message.getIndex();
                ConsumerConfiguration selected = null;
                int highestPriority = Integer.MIN_VALUE;
                for (ConsumerConfiguration config : handlerConsumers) {
                    int priority = config.exclusivityPriority(index);
                    if (priority > highestPriority) {
                        highestPriority = priority;
                        selected = config;
                    }
                }
                return Objects.equals(selected, currentConfig) ? handler.getInvokerOrNull(message) : null;
            }

            @Override
            public Class<?> getTargetClass() {
                return handler.getTargetClass();
            }
        };
    }

    protected List<String> retainTrackingTopics(ConsumerConfiguration configuration,
                                                List<Handler<DeserializingMessage>> activeHandlers,
                                                List<Handler<DeserializingMessage>> addedHandlers,
                                                Fluxzero fluxzero) {
        Set<String> topics = trackingTopics(addedHandlers);
        Map<String, TopicTracker> activeTopics =
                startedTopics.computeIfAbsent(configuration, ignored -> new LinkedHashMap<>());
        List<String> retainedTopics = new ArrayList<>();
        try {
            for (String topic : topics) {
                activeTopics.computeIfAbsent(topic,
                        t -> new TopicTracker(startTracking(configuration, activeHandlers, t, fluxzero))).retain();
                retainedTopics.add(topic);
            }
        } catch (RuntimeException | Error failure) {
            try {
                releaseTrackingTopics(configuration, retainedTopics.reversed());
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        return retainedTopics;
    }

    private void releaseTrackingTopics(ConsumerConfiguration configuration, List<String> topics) {
        Map<String, TopicTracker> activeTopics = startedTopics.get(configuration);
        if (activeTopics == null) {
            return;
        }
        List<TopicTracker> released = new ArrayList<>();
        for (String topic : topics) {
            TopicTracker tracker = activeTopics.get(topic);
            if (tracker != null && tracker.release()) {
                activeTopics.remove(topic);
                released.add(tracker);
            }
        }
        if (activeTopics.isEmpty()) {
            startedTopics.remove(configuration);
        }
        boolean handlersKept = !closing && isLastRegistration(configuration);
        cancelRegistrations(released.stream().<Registration>map(tracker -> () -> tracker.stop(handlersKept)).toList());
    }

    protected Set<String> trackingTopics(List<Handler<DeserializingMessage>> handlers) {
        var topics = ClientUtils.getTopics(messageType, handlers.stream().<Class<?>>map(Handler::getTargetClass)
                .filter(Objects::nonNull).toList());
        if (!topics.isEmpty()) {
            return new HashSet<>(topics);
        }
        return switch (messageType) {
            case DOCUMENT, CUSTOM -> Set.of();
            default -> new HashSet<>(Collections.singleton(null));
        };
    }

    protected Registration startTracking(ConsumerConfiguration configuration,
                                         List<Handler<DeserializingMessage>> handlers, String topic,
                                         Fluxzero fluxzero) {
        return topic == null
                ? DefaultTracker.start(createConsumer(configuration, handlers), messageType, configuration, fluxzero)
                : DefaultTracker.start(createConsumer(configuration, handlers), messageType, topic, configuration,
                                       fluxzero);
    }

    private static class TopicTracker {
        private final Registration registration;
        private int references;
        private boolean stopped;

        private TopicTracker(Registration registration) {
            this.registration = registration;
        }

        void retain() {
            references++;
        }

        boolean release() {
            references--;
            return references <= 0;
        }

        void stop(boolean handlersKept) {
            if (!stopped) {
                stopped = true;
                if (handlersKept && registration instanceof DefaultTracker.TrackerRegistration trackers) {
                    trackers.cancelKeepingHandlers();
                } else {
                    registration.cancel();
                }
            }
        }
    }

    protected Consumer<List<SerializedMessage>> createConsumer(ConsumerConfiguration config,
                                                               List<Handler<DeserializingMessage>> handlers) {
        Map<String, ChunkedDeserializingMessage> activeChunkedMessages = new ConcurrentHashMap<>();
        return new HandlerBatchConsumer(handlers, serializedMessages -> {
            String topic = Tracker.current().orElseThrow().getTopic();
            TrackingClient trackingClient = Fluxzero.get().client().forNamespace(config.getNamespace())
                    .getTrackingClient(messageType, topic);
            try {
                handleBatch(deserializeMessageList(
                        serializedMessages, topic, trackingClient, activeChunkedMessages, config.getMaxFetchSize()),
                            handlers, config, true);
            } catch (BatchProcessingException e) {
                throw e;
            } catch (Throwable e) {
                config.getErrorHandler().handleError(
                        e, format("Failed to handle batch of consumer %s", config.getName()),
                        () -> handleBatch(deserializeMessageList(
                                serializedMessages, topic, trackingClient, activeChunkedMessages,
                                config.getMaxFetchSize()), handlers, config, false));
            }
        });
    }

    private record HandlerBatchConsumer(List<Handler<DeserializingMessage>> handlers,
                                        Consumer<List<SerializedMessage>> delegate)
            implements DefaultTracker.HandlerConsumer {
        @Override
        public void accept(List<SerializedMessage> messages) {
            delegate.accept(messages);
        }

        @Override
        public long handlerRemovals() {
            return handlers instanceof ActiveHandlers activeHandlers ? activeHandlers.removals() : 0L;
        }
    }

    void handleBatch(Iterable<DeserializingMessage> messages, List<Handler<DeserializingMessage>> handlers,
                     ConsumerConfiguration config, boolean reportResult) {
        runInSendAndForgetCompletionScope(config, () -> doHandleBatch(messages, handlers, config, reportResult));
    }

    private static void runInSendAndForgetCompletionScope(ConsumerConfiguration config, Runnable task) {
        if (config.awaitSendAndForgetFutures()) {
            AsyncCompletionScope.runAndAwaitBeforeCommit(task);
        } else {
            task.run();
        }
    }

    private void doHandleBatch(Iterable<DeserializingMessage> messages, List<Handler<DeserializingMessage>> handlers,
                               ConsumerConfiguration config, boolean reportResult) {
        List<CompletableFuture<Void>> resultCompletions = config.awaitAsyncResults()
                ? new ArrayList<>() : null;
        SegmentedBatchHandlerQueue previousQueue = batchHandlerQueue.get();
        SegmentedBatchHandlerQueue currentQueue = config.getHandlingMode() == ASYNC
                ? new SegmentedBatchHandlerQueue() : null;
        boolean queueChanged = currentQueue != previousQueue;
        if (queueChanged) {
            if (currentQueue == null) {
                batchHandlerQueue.remove();
            } else {
                batchHandlerQueue.set(currentQueue);
            }
        }
        try {
            DeserializingMessage.forEachInBatch(messages, m -> {
                if (currentQueue != null) {
                    currentQueue.beginMessage(m.getSerializedObject().getSegment(), needsMoreChunks(m));
                }
                try {
                    CompletionStage<Void> completion = tryHandle(m, handlers, config, reportResult);
                    if (resultCompletions != null && completion != completedReport) {
                        resultCompletions.add(completion.toCompletableFuture());
                    }
                } finally {
                    if (currentQueue != null) {
                        currentQueue.endMessage();
                    }
                }
            });
        } finally {
            if (queueChanged) {
                if (previousQueue == null) {
                    batchHandlerQueue.remove();
                } else {
                    batchHandlerQueue.set(previousQueue);
                }
            }
        }
        awaitAsyncResultCompletions(resultCompletions);
    }

    private static void awaitAsyncResultCompletions(List<CompletableFuture<Void>> resultCompletions) {
        if (resultCompletions == null || resultCompletions.isEmpty()) {
            return;
        }
        try {
            CompletableFuture.allOf(resultCompletions.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException e) {
            // The first failed message in batch order decides, as it does for a synchronous handler failure.
            for (CompletableFuture<Void> completion : resultCompletions) {
                Throwable failure = completion.handle((ignored, error) -> error).join();
                if (failure != null) {
                    if (unwrapException(failure) instanceof BatchProcessingException batchFailure) {
                        throw batchFailure;
                    }
                    throw failure instanceof CompletionException completionFailure
                            ? completionFailure : new CompletionException(failure);
                }
            }
            throw e;
        }
    }

    protected List<DeserializingMessage> deserializeMessageList(
            List<SerializedMessage> serializedMessages, String topic, TrackingClient trackingClient,
            Map<String, ChunkedDeserializingMessage> activeChunkedMessages, int recoveryMaxFetchSize) {
        boolean hasChunkedMessages = false;
        for (SerializedMessage message : serializedMessages) {
            if (message.chunked()) {
                hasChunkedMessages = true;
                break;
            }
        }
        if (!hasChunkedMessages) {
            return deserializeNonChunkedMessages(serializedMessages, topic);
        }
        List<DeserializingMessage> result = new ArrayList<>(serializedMessages.size());
        List<SerializedMessage> pendingNonChunkedMessages = new ArrayList<>();
        Map<String, List<SerializedMessage>> pendingContinuations = new HashMap<>();
        for (SerializedMessage message : serializedMessages) {
            if (!message.chunked()) {
                pendingNonChunkedMessages.add(message);
                continue;
            }
            flushNonChunkedMessages(pendingNonChunkedMessages, topic, result);
            if (!message.firstChunk()) {
                String key = chunkKey(topic, message);
                ChunkedDeserializingMessage chunkedMessage = activeChunkedMessages.get(key);
                if (chunkedMessage == null) {
                    chunkedMessage = recoverChunkedMessage(topic, trackingClient, message, recoveryMaxFetchSize)
                            .orElse(null);
                    if (chunkedMessage != null) {
                        result.add(chunkedMessage);
                        trackActiveChunkedMessage(activeChunkedMessages, key, chunkedMessage);
                    }
                }
                if (chunkedMessage == null) {
                    pendingContinuations.computeIfAbsent(message.getMessageId(), ignored -> new ArrayList<>())
                            .add(message);
                } else {
                    chunkedMessage.appendObservedContinuation(message);
                }
                continue;
            }
            ChunkedDeserializingMessage chunkedMessage =
                    new ChunkedDeserializingMessage(message, messageType, topic, serializer);
            String chunkKey = chunkKey(topic, message);
            List<SerializedMessage> observedContinuations = pendingContinuations.remove(message.getMessageId());
            if (observedContinuations != null) {
                observedContinuations.forEach(chunkedMessage::appendObservedContinuation);
            }
            trackActiveChunkedMessage(activeChunkedMessages, chunkKey, chunkedMessage);
            result.add(chunkedMessage);
        }
        flushNonChunkedMessages(pendingNonChunkedMessages, topic, result);
        pendingContinuations.values().stream().flatMap(Collection::stream).forEach(this::logSkippedContinuation);
        return result;
    }

    private List<DeserializingMessage> deserializeNonChunkedMessages(List<SerializedMessage> serializedMessages,
                                                                     String topic) {
        return messageType == MessageType.DOCUMENT
                ? new DocumentMessageReader().read(serializedMessages, topic, serializer).toList()
                : serializer.deserializeMessages(serializedMessages.stream(), messageType, topic).toList();
    }

    private void flushNonChunkedMessages(List<SerializedMessage> messages, String topic,
                                         List<DeserializingMessage> result) {
        if (!messages.isEmpty()) {
            result.addAll(deserializeNonChunkedMessages(messages, topic));
            messages.clear();
        }
    }

    private String chunkKey(String topic, SerializedMessage message) {
        return messageType + ":" + topic + ":" + message.getMessageId();
    }

    private void trackActiveChunkedMessage(Map<String, ChunkedDeserializingMessage> activeChunkedMessages,
                                           String chunkKey, ChunkedDeserializingMessage chunkedMessage) {
        if (!chunkedMessage.completion().isDone()) {
            activeChunkedMessages.put(chunkKey, chunkedMessage);
            chunkedMessage.completion().whenComplete(
                    (ignored, error) -> activeChunkedMessages.remove(chunkKey, chunkedMessage));
        }
    }

    private Optional<ChunkedDeserializingMessage> recoverChunkedMessage(String topic, TrackingClient trackingClient,
                                                                       SerializedMessage continuation,
                                                                       int maxFetchSize) {
        if (continuation.getIndex() == null || continuation.getTimestamp() == null) {
            return Optional.empty();
        }
        long minIndex = Math.min(continuation.getIndex(),
                                 Math.max(0L, IndexUtils.indexFromMillis(continuation.getTimestamp())));
        Optional<ChunkedDeserializingMessage> result = ChunkedDeserializingMessage.recoverFromContinuation(
                continuation, messageType, topic, serializer, minIndex, maxFetchSize, trackingClient::readRange);
        result.ifPresent(message -> log.debug(
                "Recovered chunked {} message {} from index range [{}, {}) after observing continuation at index {}",
                messageType, continuation.getMessageId(), minIndex, continuation.getIndex(),
                continuation.getIndex()));
        return result;
    }

    private void logSkippedContinuation(SerializedMessage message) {
        log.warn("Skipping chunked {} message {} at index {} because the first chunk was not observed "
                 + "(firstChunk={}, finalChunk={}, chunkIndex={})",
                 messageType, message.getMessageId(), message.getIndex(),
                 message.firstChunk(), message.lastChunk(), message.getMetadata().get(HasMetadata.CHUNK_INDEX));
    }

    private CompletionStage<Void> tryHandle(DeserializingMessage message, List<Handler<DeserializingMessage>> handlers,
                                            ConsumerConfiguration config, boolean reportResult) {
        if (config.getOnMissingProtectedData() != MissingProtectedDataPolicy.DEFAULT
            && message.getMetadata().containsKey(DataProtectionInterceptor.METADATA_KEY)) {
            message.putContext(ConsumerConfiguration.class, config);
        }
        List<CompletableFuture<Void>> resultCompletions = null;
        if (handlers instanceof ActiveHandlers activeHandlers) {
            ActiveHandlers.Entry[] entries = activeHandlers.entries();
            int i = 0;
            while (i < entries.length) {
                ActiveHandlers.Entry entry = entries[i];
                resultCompletions = addCompletion(
                        resultCompletions, tryHandle(message, entry.handler(), config, reportResult));
                ActiveHandlers.Entry[] current = activeHandlers.entries();
                // Registrations may change while a handler runs. Continue with the handler that follows this one.
                i = current == entries ? i + 1 : ActiveHandlers.indexAfter(current, entry, i);
                entries = current;
            }
        } else {
            for (int i = 0; i < handlers.size(); i++) {
                resultCompletions = addCompletion(
                        resultCompletions, tryHandle(message, handlers.get(i), config, reportResult));
            }
        }
        if (resultCompletions == null) {
            return completedReport;
        }
        return CompletableFuture.allOf(resultCompletions.toArray(CompletableFuture[]::new));
    }

    private static List<CompletableFuture<Void>> addCompletion(List<CompletableFuture<Void>> completions,
                                                               CompletionStage<Void> completion) {
        if (completion == completedReport) {
            return completions;
        }
        List<CompletableFuture<Void>> result = completions == null ? new ArrayList<>() : completions;
        result.add(completion.toCompletableFuture());
        return result;
    }

    protected CompletionStage<Void> tryHandle(DeserializingMessage message, Handler<DeserializingMessage> handler,
                                              ConsumerConfiguration config, boolean reportResult) {
        HandlerMethod<? super DeserializingMessage> method = getHandlerMethodOrNull(message, handler, config);
        if (method != null) {
            Object result;
            try {
                result = handle(message, method, handler, config);
            } catch (Throwable e) {
                try {
                    if (reportResult) {
                        reportResult(e, method, message, config);
                    }
                } finally {
                    stopTracker(message, handler, e);
                }
                return completedReport;
            }
            try {
                if (reportResult) {
                    return reportResult(result, method, message, config);
                }
            } catch (Throwable e) {
                stopTracker(message, handler, e);
            }
            return awaitResultIfConfigured(result, config);
        }
        Optional<HandlerInvoker> optionalInvoker = getInvoker(message, handler, config);
        if (optionalInvoker.isEmpty()) {
            return completedReport;
        }
        HandlerInvoker h = optionalInvoker.get();
        Object result;
        try {
            result = handle(message, h, handler, config);
        } catch (Throwable e) {
            try {
                if (reportResult) {
                    reportResult(e, h, message, config);
                }
            } finally {
                stopTracker(message, handler, e);
            }
            return completedReport;
        }
        try {
            if (reportResult) {
                return reportResult(result, h, message, config);
            }
        } catch (Throwable e) {
            stopTracker(message, handler, e);
        }
        return awaitResultIfConfigured(result, config);
    }

    private CompletionStage<Void> awaitResultIfConfigured(Object result, ConsumerConfiguration config) {
        if (!config.awaitAsyncResults() || !(result instanceof CompletionStage<?> stage)) {
            return completedReport;
        }
        return stage.thenApply(ignored -> null);
    }

    @SuppressWarnings("unchecked")
    protected HandlerMethod<? super DeserializingMessage> getHandlerMethodOrNull(
            DeserializingMessage message, Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
        try {
            return handler.getHandlerMethodOrNull(message);
        } catch (Throwable e) {
            try {
                Object retryResult = config.getErrorHandler().handleError(
                        e, format("Failed to check if handler %s is able to handle %s", handler, message),
                        () -> handler.getHandlerMethodOrNull(message));
                return retryResult instanceof HandlerMethod<?> ? (HandlerMethod<? super DeserializingMessage>) retryResult
                        : null;
            } catch (Throwable e2) {
                stopTracker(message, handler, e2);
                return null;
            }
        }
    }

    @SuppressWarnings("unchecked")
    protected Optional<HandlerInvoker> getInvoker(DeserializingMessage message, Handler<DeserializingMessage> handler,
                                                  ConsumerConfiguration config) {
        try {
            return Optional.ofNullable(handler.getInvokerOrNull(message));
        } catch (Throwable e) {
            try {
                Object retryResult = config.getErrorHandler().handleError(
                        e, format("Failed to check if handler %s is able to handle %s", handler, message),
                        () -> Optional.ofNullable(handler.getInvokerOrNull(message)));
                return retryResult instanceof Optional<?> ? (Optional<HandlerInvoker>) retryResult : Optional.empty();
            } catch (Throwable e2) {
                stopTracker(message, handler, e2);
                return Optional.empty();
            }
        }
    }

    @SuppressWarnings("unchecked")
    protected Object handle(DeserializingMessage message, HandlerInvoker h, Handler<DeserializingMessage> handler,
                            ConsumerConfiguration config) {
        if (shouldHandleOnWorker(message, config)) {
            return handleAsync(message, () -> doHandle(message, h, handler, config), config);
        }
        return doHandle(message, h, handler, config);
    }

    @SuppressWarnings("unchecked")
    protected Object handle(DeserializingMessage message, HandlerMethod<? super DeserializingMessage> h,
                            Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
        if (shouldHandleOnWorker(message, config)) {
            return handleAsync(message, () -> doHandle(message, h, handler, config), config);
        }
        return doHandle(message, h, handler, config);
    }

    private boolean shouldHandleOnWorker(DeserializingMessage message, ConsumerConfiguration config) {
        return message instanceof ChunkedDeserializingMessage || config.getHandlingMode() == ASYNC;
    }

    private <T> CompletableFuture<T> handleAsync(
            DeserializingMessage message, Supplier<T> task, ConsumerConfiguration config) {
        Supplier<T> contextAwareTask = message.captureContext().wrap(task);
        SegmentedBatchHandlerQueue queue = batchHandlerQueue.get();
        CompletableFuture<T> invocation = queue == null
                ? supplyAsync(contextAwareTask, messageHandlerExecutor)
                : queue.submit(contextAwareTask, messageHandlerExecutor);
        // Reserve the invocation before the batch scope drains: the worker can register publications after dispatch.
        // Do not flatten a returned CompletionStage; awaiting application results remains a separate consumer option.
        // An incomplete streaming body needs subsequent batches to arrive before its handler can finish.
        boolean needsLaterBatch = needsMoreChunks(message)
                                  || (queue != null && queue.needsLaterBatch());
        return config.awaitSendAndForgetFutures() && !needsLaterBatch
                ? AsyncCompletionScope.register(invocation) : invocation;
    }

    private static boolean needsMoreChunks(DeserializingMessage message) {
        return message instanceof ChunkedDeserializingMessage chunked && !chunked.completion().isDone();
    }

    private static class SegmentedBatchHandlerQueue {
        private static final CompletableFuture<Void> completedHandling = CompletableFuture.completedFuture(null);

        private final Map<Integer, CompletableFuture<?>> segmentTails = new HashMap<>();
        private Integer currentSegment;
        private CompletableFuture<?> currentStart;
        private CompletableFuture<?> currentCompletion;
        private List<CompletableFuture<?>> additionalCompletions;
        private Set<Integer> streamingSegments;
        private boolean needsLaterBatch;

        void beginMessage(Integer segment, boolean incompleteBody) {
            currentSegment = segment;
            currentStart = segment == null ? null : segmentTails.getOrDefault(segment, completedHandling);
            needsLaterBatch = incompleteBody || (streamingSegments != null && streamingSegments.contains(segment)
                                                && !currentStart.isDone());
            currentCompletion = null;
            additionalCompletions = null;
        }

        boolean needsLaterBatch() {
            return needsLaterBatch;
        }

        <T> CompletableFuture<T> submit(Supplier<T> task, ExecutorService executor) {
            if (currentSegment == null) {
                return supplyAsync(task, executor);
            }
            CompletableFuture<T> result = currentStart.handleAsync((ignored, error) -> task.get(), executor);
            registerCompletion(handlingCompletion(result));
            return result;
        }

        void endMessage() {
            if (currentSegment != null) {
                segmentTails.put(currentSegment, combinedCompletion());
                if (needsLaterBatch) {
                    if (streamingSegments == null) {
                        streamingSegments = new HashSet<>();
                    }
                    streamingSegments.add(currentSegment);
                } else if (streamingSegments != null) {
                    streamingSegments.remove(currentSegment);
                }
            }
            currentSegment = null;
            currentStart = null;
            currentCompletion = null;
            additionalCompletions = null;
        }

        private void registerCompletion(CompletableFuture<?> completion) {
            if (currentCompletion == null) {
                currentCompletion = completion;
            } else {
                if (additionalCompletions == null) {
                    additionalCompletions = new ArrayList<>();
                }
                additionalCompletions.add(completion);
            }
        }

        private CompletableFuture<?> combinedCompletion() {
            if (currentCompletion == null) {
                return completedHandling;
            }
            if (additionalCompletions == null) {
                return currentCompletion;
            }
            CompletableFuture<?>[] completions = new CompletableFuture<?>[additionalCompletions.size() + 1];
            completions[0] = currentCompletion;
            for (int i = 0; i < additionalCompletions.size(); i++) {
                completions[i + 1] = additionalCompletions.get(i);
            }
            return CompletableFuture.allOf(completions);
        }

        private static CompletableFuture<Void> handlingCompletion(CompletionStage<?> invocation) {
            return invocation.thenCompose(result -> {
                if (result instanceof CompletionStage<?> stage) {
                    return handlingCompletion(stage);
                }
                return completedHandling;
            }).toCompletableFuture();
        }
    }

    @SuppressWarnings("unchecked")
    protected Object doHandle(DeserializingMessage message, HandlerInvoker h, Handler<DeserializingMessage> handler,
                              ConsumerConfiguration config) {
        try {
            Object result = Invocation.performInvocation(h, h::invoke);
            if (result instanceof CompletionStage<?>) {
                var context = message.captureContext();
                return ((CompletionStage<Object>) result).exceptionally(
                        context.wrap(e -> processError(e, message, h, handler, config)));
            }
            return result;
        } catch (Throwable e) {
            return processError(e, message, h, handler, config, h::invoke);
        }
    }

    @SuppressWarnings("unchecked")
    protected Object doHandle(DeserializingMessage message, HandlerMethod<? super DeserializingMessage> h,
                              Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
        try {
            Object result = Invocation.performInvocation(h, message);
            if (result instanceof CompletionStage<?>) {
                var context = message.captureContext();
                return ((CompletionStage<Object>) result).exceptionally(context.wrap(
                        e -> processError(e, message, h, handler, config, () -> h.invoke(message))));
            }
            return result;
        } catch (Throwable e) {
            return processError(e, message, h, handler, config, () -> h.invoke(message));
        }
    }

    protected Object processError(Throwable e, DeserializingMessage message, HandlerInvoker h,
                                  Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
        return processError(e, message, h, handler, config, h::invoke);
    }

    protected Object processError(Throwable e, DeserializingMessage message, HandlerDescriptor h,
                                  Handler<DeserializingMessage> handler, ConsumerConfiguration config,
                                  Callable<Object> retry) {
        return config.getErrorHandler().handleError(
                unwrapException(e), format("Handler %s failed to handle a %s", handler, message),
                () -> Invocation.performInvocation(h, retry));
    }

    protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor h, DeserializingMessage message,
                                                 ConsumerConfiguration config) {
        if (result instanceof CompletionStage<?> s) {
            CompletableFuture<Void> completion = config.awaitAsyncResults() ? new CompletableFuture<>() : null;
            Registration unawaitedFailure = completion == null ? unawaitedFailureStop(h, message) : null;
            CompletableFuture<?> resultFuture = s.toCompletableFuture();
            outstandingRequests.add(resultFuture);
            var context = message.captureContext();
            s.whenComplete(context.wrap((r, e) -> {
                try {
                    reportResult(Optional.<Object>ofNullable(e).orElse(r), h, message, config)
                            .toCompletableFuture().join();
                    if (completion != null) {
                        if (e == null) {
                            completion.complete(null);
                        } else {
                            // The error handler already declined this failure: stop here like stopTracker does.
                            completion.completeExceptionally(unhandledResultFailure(h, message, e));
                        }
                    }
                } catch (Throwable t) {
                    if (completion != null) {
                        completion.completeExceptionally(e == null ? t : unhandledResultFailure(h, message, e));
                    } else {
                        unawaitedFailure.cancel();
                    }
                } finally {
                    outstandingRequests.remove(resultFuture);
                    if (e != null && completion == null) {
                        // Nothing awaits this result. An awaited failure stops its tracker through the batch instead.
                        unawaitedFailure.cancel();
                    }
                }
            }));
            return completion == null ? completedReport : completion;
        } else {
            CompletableFuture<Void> postHandlerCompletion = Invocation.resultPublicationBarrier(message);
            if (postHandlerCompletion.isDone()) {
                try {
                    postHandlerCompletion.join();
                    sendResult(result, h, message, config);
                } catch (Throwable e) {
                    sendResult(unwrapException(e), h, message, config);
                }
                return completedReport;
            }
            CompletableFuture<Void> completion = config.awaitAsyncResults() ? new CompletableFuture<>() : null;
            Registration unawaitedFailure = completion == null ? unawaitedFailureStop(h, message) : null;
            Object response = result;
            var context = message.captureContext();
            postHandlerCompletion.whenComplete(context.wrap((ignored, error) -> {
                try {
                    sendResult(error == null ? response : unwrapException(error), h, message, config);
                    if (completion != null) {
                        completion.complete(null);
                    }
                } catch (Throwable t) {
                    if (completion != null) {
                        completion.completeExceptionally(t);
                    } else {
                        unawaitedFailure.cancel();
                    }
                }
            }));
            return completion == null ? completedReport : completion;
        }
    }

    private void sendResult(Object result, HandlerDescriptor h, DeserializingMessage message,
                            ConsumerConfiguration config) {
        if (!shouldSendResponse(h, message, result, config)) {
            return;
        }
        if (result instanceof Throwable) {
            result = unwrapException((Throwable) result);
            if (!(result instanceof FunctionalException)
                && !(message.getMessageType() == MessageType.WEBREQUEST && result instanceof DeserializationException)) {
                result = new TechnicalException(FluxzeroErrors.handlerInvocationFailed(
                        h.getMethod().toString(), message.toString(), (Throwable) result), (Throwable) result);
            }
        }
        SerializedMessage request = message.getSerializedObject();
        ResultGateway resultGateway = this.resultGateway.forNamespace(config.getNamespace());
        try {
            resultGateway.respond(result, request.getSource(), request.getRequestId());
        } catch (Throwable e) {
            Object response = result;
            config.getErrorHandler().handleError(
                    e, format("Failed to send result of a %s from handler %s", message, h.getMethod()),
                    () -> resultGateway.respond(response, request.getSource(), request.getRequestId()));
        }
    }

    protected boolean shouldSendResponse(HandlerDescriptor invoker, DeserializingMessage request,
                                         Object result, ConsumerConfiguration config) {
        if (!request.getMessageType().isRequest() || config.passive() || invoker.isPassive()
            || invoker instanceof HandlerInvoker handlerInvoker && handlerInvoker.wasSkipped()) {
            return false;
        }
        if (request.getMessageType() == MessageType.WEBREQUEST) {
            switch (WebRequest.getMethod(request.getMetadata())) {
                case WS_HANDSHAKE, WS_OPEN, WS_MESSAGE -> {
                    return true;
                }
            }
        }
        return request.getSerializedObject().getRequestId() != null;
    }

    /**
     * Captures how to stop after a failure that no batch awaits: only the tracker that handles the current message.
     * Outside a tracker thread there is no tracker to stop, so tracking as a whole is closed.
     */
    private Registration unawaitedFailureStop(HandlerDescriptor h, DeserializingMessage message) {
        Optional<Registration> tracker = currentTracker();
        if (tracker.isEmpty()) {
            return this::close;
        }
        String consumer = Tracker.current().map(Tracker::getName).orElse(null);
        AtomicBoolean stopped = new AtomicBoolean();
        return () -> {
            if (stopped.compareAndSet(false, true)) {
                log.error("Consumer {} stops this tracker: an asynchronous result of handler {} for message at index "
                          + "{} failed and was not handled.", consumer, h.getMethod(), message.getIndex());
                tracker.get().cancel();
            }
        };
    }

    /** Returns the registration that stops only the tracker running on the calling thread, if any. */
    protected Optional<Registration> currentTracker() {
        return DefaultTracker.currentTracker();
    }

    private static BatchProcessingException unhandledResultFailure(
            HandlerDescriptor h, DeserializingMessage message, Throwable resultFailure) {
        Throwable cause = unwrapException(resultFailure);
        return cause instanceof BatchProcessingException batchFailure ? batchFailure
                : new BatchProcessingException(
                        format("Handler %s failed to handle a %s", h.getMethod(), message), cause, message.getIndex());
    }

    protected void stopTracker(DeserializingMessage message, Handler<DeserializingMessage> handler, Throwable e) {
        throw e instanceof BatchProcessingException
                ? new BatchProcessingException(format("Handler %s failed to handle a %s", handler, message),
                                               e.getCause(), ((BatchProcessingException) e).getMessageIndex())
                : new BatchProcessingException(message.getIndex());
    }

    /**
     * Shuts down all started trackers and waits briefly for asynchronous results (e.g. command responses) to complete.
     */
    @Override
    @Synchronized
    public void close() {
        if (closing) {
            return; // Called back while this thread is already closing.
        }
        closing = true;
        try {
            cancelRegistrations(List.of(shutdownFunction.getAndSet(Registration.noOp()),
                    () -> waitForResults(Duration.ofSeconds(2), outstandingRequests), messageHandlerExecutor::shutdown));
        } finally {
            closing = false;
        }
    }
}
