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
import io.fluxzero.common.api.tracking.ConsumerFilter;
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
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.ShutdownCoordinator;
import io.fluxzero.sdk.persisting.search.DocumentMessageReader;
import io.fluxzero.sdk.publishing.DefaultResultGateway;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.registry.ConsumerBlueprint;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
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
    private static final LocalDate PER_PACKAGE_DEFAULTS_VERSION = LocalDate.of(2026, 7, 27);
    private static final CompletionStage<Void> completedReport = CompletableFuture.completedFuture(null);
    private static final Consumer<CompletionStage<Void>> ignorePublication = publication -> {};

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
    private final Map<ConsumerConfiguration, ConsumerBlueprint> consumerBlueprints = new LinkedHashMap<>();
    private final AtomicLong blueprintRevisions = new AtomicLong();
    private final Map<ConsumerConfiguration, Map<String, TopicTracker>> startedTopics = new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, DocumentMessageReader> documentReaders = new ConcurrentHashMap<>();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile Thread closingThread;
    private final Set<ChunkedDeserializingMessage> incompleteMessages = ConcurrentHashMap.newKeySet();
    private final ScopedValue<UnawaitedReport> composingResult = ScopedValue.newInstance();
    private final Set<CompletableFuture<?>> outstandingRequests = ConcurrentHashMap.newKeySet();
    private final ExecutorService messageHandlerExecutor = newWorkerPool("tracking-message-handler", 8);
    private final ThreadLocal<SegmentedBatchHandlerQueue> batchHandlerQueue = new ThreadLocal<>();
    private final AtomicReference<Registration> shutdownFunction = new AtomicReference<>(Registration.noOp());
    private ShutdownCoordinator shutdownCoordinator;
    private Consumer<CompletionStage<Void>> publicationObserver = ignorePublication;

    /** Installs application-owned draining before handler registration. */
    public void withShutdownCoordinator(ShutdownCoordinator shutdown) {
        this.shutdownCoordinator = shutdown;
        this.publicationObserver = shutdown == null ? ignorePublication
                : publication -> AsyncCompletionScope.observeFuture(publication.toCompletableFuture());
    }

    /** SDK lifecycle ownership, also used when a Fluxzero decorator starts a tracker directly. */
    public ShutdownCoordinator shutdownCoordinator() {
        return shutdownCoordinator;
    }

    /** Releases incomplete input without closing handlers or transports required by accepted complete messages. */
    public void failIncompleteBodies() {
        List<ChunkedDeserializingMessage> abandoned = List.copyOf(incompleteMessages);
        incompleteMessages.removeAll(abandoned);
        abandoned.forEach(this::failIncompleteMessageDuringDrain);
    }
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
        Supplier<Registration> registration = () -> register(fluxzero, handlers, (configuration, prepared) ->
                registerConsumerHandlers(configuration, prepared.stream().map(PreparedHandler::handler).toList(),
                                         fluxzero), true);
        return shutdownCoordinator == null ? registration.get() : shutdownCoordinator.register(registration);
    }

    /** A prepared handler and its effective tracking target after expansion, preserving instance-specific assignment. */
    public record PreparedHandler(Object target, Handler<DeserializingMessage> handler) {}

    /**
     * Describes effective consumers using the ordinary tracking preparation without starting trackers, initializing
     * schedules, or opening document readers. The observer owns its returned registration; this instance also
     * cancels it on shutdown. Intended for synchronous test infrastructure validating consumer admission.
     */
    public Registration observeConsumers(Fluxzero fluxzero, List<?> handlers,
                                         BiFunction<ConsumerConfiguration, List<PreparedHandler>, Registration> observer) {
        Supplier<Registration> registration = () -> register(fluxzero, handlers, observer, false);
        return shutdownCoordinator == null ? registration.get() : shutdownCoordinator.register(registration);
    }

    @Synchronized
    private Registration register(Fluxzero fluxzero, List<?> handlers,
                                  BiFunction<ConsumerConfiguration, List<PreparedHandler>, Registration> activation,
                                  boolean initialize) {
        if (closing.get() || shutdownCoordinator != null && !shutdownCoordinator.registrationAllowed()) {
            throw new IllegalStateException("Tracking is closed");
        }
        return fluxzero.apply(fc -> {
            List<?> trackingTargets = expandTrackingTargets(handlers);
            if (handlerFactory instanceof DefaultHandlerFactory defaultHandlerFactory) {
                defaultHandlerFactory.setRegisteredHandlerTypePredicate(registeredHandlerTypes::containsKey);
            }
            Set<Class<?>> handlerTypes = trackingTargets.stream().map(handler -> handler instanceof Handler<?> h
                            ? h.getTargetClass() : ReflectionUtils.asClass(handler))
                    .filter(Objects::nonNull).collect(toSet());
            handlerTypes.forEach(type -> registeredHandlerTypes.merge(type, 1, Integer::sum));
            try {
                return startHandlers(fc, trackingTargets, handlerTypes, activation, initialize);
            } catch (RuntimeException | Error e) {
                unregisterHandlerTypes(handlerTypes);
                throw e;
            }
        });
    }

    private List<?> expandTrackingTargets(List<?> handlers) {
        List<Object> result = new ArrayList<>();
        Set<Class<?>> classTargets = new HashSet<>();
        for (Object handler : handlers) {
            for (Object target : handlerFactory.trackingTargets(handler, handlerFilter)) {
                if (!(target instanceof Class<?> type) || classTargets.add(type)) {
                    result.add(target);
                }
            }
        }
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private Registration startHandlers(Fluxzero fluxzero, List<?> handlers, Set<Class<?>> handlerTypes,
                                       BiFunction<ConsumerConfiguration, List<PreparedHandler>, Registration> activation,
                                       boolean initialize) {
        Map<ConsumerConfiguration, List<Object>> assignedHandlers = assignHandlersToConsumers(fluxzero, handlers);
        assignedHandlers = enableDocumentTombstones(assignedHandlers);
        Map<ConsumerConfiguration, List<Object>> effectiveHandlers = new LinkedHashMap<>();
        assignedHandlers.forEach((configuration, targets) -> effectiveHandlers.merge(
                configuration.resolveTrackingDefaults(fluxzero.propertySource()), targets,
                (left, right) -> Stream.concat(left.stream(), right.stream()).toList()));
        assignedHandlers = effectiveHandlers;
        Registration documentReads = Registration.noOp();
        try {
            if (initialize && messageType == MessageType.DOCUMENT && handlerFactory instanceof DefaultHandlerFactory) {
                for (var entry : assignedHandlers.entrySet()) {
                    var reader = documentReaders.computeIfAbsent(entry.getKey(), ignored -> new DocumentMessageReader(
                            () -> fluxzero.client().forNamespace(entry.getKey().getNamespace()).getSearchClient()));
                    for (Object target : entry.getValue()) {
                        documentReads = documentReads.merge(reader.register(target, handlerFilter,
                                fluxzero.modelRepository().forNamespace(entry.getKey().getNamespace())));
                    }
                }
            }
            Registration registration = startPreparedHandlers(
                    fluxzero, handlerTypes, assignedHandlers, activation, initialize).merge(documentReads);
            shutdownFunction.updateAndGet(r -> r.merge(registration));
            return registration;
        } catch (RuntimeException | Error e) {
            documentReads.cancel();
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private Registration startPreparedHandlers(Fluxzero fluxzero, Set<Class<?>> handlerTypes,
                                                Map<ConsumerConfiguration, List<Object>> assignedHandlers,
                                                BiFunction<ConsumerConfiguration, List<PreparedHandler>, Registration> activation,
                                                boolean initialize) {
        if (initialize) {
            assignedHandlers.forEach((configuration, targets) ->
                    targets.forEach(target -> handlerInitializer.accept(target, configuration)));
        }
        Map<Object, List<ConsumerConfiguration>> consumersByHandler = new IdentityHashMap<>();
        assignedHandlers.forEach((config, matches) ->
                matches.forEach(target -> consumersByHandler.computeIfAbsent(target, t -> new ArrayList<>())
                        .add(config)));
        Map<ConsumerConfiguration, List<PreparedHandler>> consumers =
                assignedHandlers.entrySet().stream().flatMap(e -> {
                    List<PreparedHandler> converted = e.getValue().stream().flatMap(target -> {
                        HandlerDecorator decorator =
                                conditionalExclusivityDecorator(e.getKey(), consumersByHandler.get(target));
                        if (target instanceof Handler<?> handler) {
                            return Stream.of(new PreparedHandler(target, decorator.wrap((Handler<DeserializingMessage>) handler)));
                        }
                        return handlerFactory.createHandler(target, handlerFilter,
                                                            e.getKey().getHandlerInterceptors())
                                .map(decorator::wrap).map(handler -> new PreparedHandler(target, handler)).stream();
                    }).collect(toList());
                    return converted.isEmpty() ? Stream.empty() :
                            Stream.of(new SimpleEntry<>(e.getKey(), converted));
                }).collect(toMap(Entry::getKey, Entry::getValue));

        Registration handlerRegistration;
        if (shutdownCoordinator == null) {
            handlerRegistration = consumers.entrySet().stream()
                    .map(e -> activation.apply(e.getKey(), e.getValue()))
                    .reduce(Registration::merge).orElse(Registration.noOp());
        } else {
            List<Registration> registrations = new ArrayList<>();
            try {
                for (var entry : consumers.entrySet()) {
                    registrations.add(activation.apply(entry.getKey(), entry.getValue()));
                }
                handlerRegistration = registrations.stream().reduce(Registration::merge).orElse(Registration.noOp());
            } catch (RuntimeException | Error failure) {
                for (Registration registration : registrations.reversed()) {
                    try { registration.cancel(); } catch (Throwable cleanupFailure) {
                        if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
                    }
                }
                throw failure;
            }
        }
        Registration registration = registrationWithHandlerTypes(handlerRegistration, handlerTypes);
        return registration;
    }

    private Map<ConsumerConfiguration, List<Object>> enableDocumentTombstones(
            Map<ConsumerConfiguration, List<Object>> assignedHandlers) {
        if (messageType != MessageType.DOCUMENT) {
            return assignedHandlers;
        }
        LinkedHashMap<ConsumerConfiguration, List<Object>> result = new LinkedHashMap<>();
        assignedHandlers.forEach((configuration, targets) -> {
            boolean includeTombstones = configuration.isIncludeDocumentTombstones()
                    || targets.stream()
                    .map(target -> target instanceof Handler<?> handler
                            ? handler.getTargetClass() : ReflectionUtils.asClass(target))
                    .filter(Objects::nonNull)
                    .flatMap(type -> ReflectionUtils.getAnnotatedMethods(type, HandleDocument.class).stream())
                    .anyMatch(method -> ReflectionUtils
                            .<HandleDocument>getMethodAnnotation(method, HandleDocument.class)
                            .map(annotation -> io.fluxzero.sdk.tracking.handling.DocumentHandlerTopics
                                    .graphType(annotation, method) != Void.class).orElse(false));
            ConsumerConfiguration effective = includeTombstones
                    ? configuration.toBuilder().includeDocumentTombstones(true).build()
                    : configuration;
            result.merge(effective, targets, (left, right) ->
                    Stream.concat(left.stream(), right.stream()).distinct().toList());
        });
        return result;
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
        if (shutdownCoordinator != null && startedHandlers.keySet().stream().anyMatch(existing ->
                existing.getName().equals(configuration.getName())
                && java.util.Objects.equals(existing.getNamespace(), configuration.getNamespace())
                && existing.shutdownContinuation() != configuration.shutdownContinuation())) {
            throw new IllegalArgumentException("A consumer cannot mix shutdown intake and continuation roles");
        }
        var addedHandlers = List.copyOf(handlers);
        List<Handler<DeserializingMessage>> activeHandlers =
                startedHandlers.computeIfAbsent(configuration, ignored -> new CopyOnWriteArrayList<>());
        activeHandlers.addAll(addedHandlers);
        ConsumerConfiguration trackingConfiguration = configuration;
        if (Boolean.TRUE.equals(configuration.getConsumerFiltering())) {
            var blueprint = consumerBlueprints.get(configuration);
            if (blueprint == null) {
                var interceptors = BatchInterceptor.join(
                        BatchInterceptor.effectiveInterceptors(configuration, messageType, fluxzero));
                blueprint = new ConsumerBlueprint(serializer,
                        () -> ConsumerFilter.union(
                                activeHandlers.stream().map(Handler::getConsumerFilter).toList()),
                        blueprintRevisions::incrementAndGet, interceptors::describeConsumerFilter);
                consumerBlueprints.put(configuration, blueprint);
            } else {
                blueprint.refresh();
            }
            trackingConfiguration = configuration.toBuilder().consumerBlueprint(blueprint).build();
        }
        List<String> retainedTopics;
        try {
            retainedTopics = retainTrackingTopics(trackingConfiguration, activeHandlers, addedHandlers, fluxzero);
        } catch (RuntimeException | Error failure) {
            if (shutdownCoordinator != null) {
                unregisterConsumerHandlers(configuration, addedHandlers, List.of());
            }
            throw failure;
        }
        AtomicBoolean cancelled = new AtomicBoolean();
        return () -> {
            if (cancelled.compareAndSet(false, true)) {
                unregisterConsumerHandlers(configuration, addedHandlers, retainedTopics);
            }
        };
    }

    @Synchronized
    private void unregisterConsumerHandlers(ConsumerConfiguration configuration,
                                            List<Handler<DeserializingMessage>> handlers,
                                            List<String> topics) {
        releaseTrackingTopics(configuration, topics);
        Optional.ofNullable(startedHandlers.get(configuration)).ifPresent(activeHandlers -> {
            // A detached consumer can still be finishing an accepted batch after bounded cancellation returns.
            // Remove registry ownership without mutating the list captured by that processing stack.
            if (closing.get() || activeHandlers.stream().allMatch(handlers::contains)) {
                startedHandlers.remove(configuration);
                var blueprint = consumerBlueprints.remove(configuration);
                if (blueprint != null) {
                    blueprint.close();
                }
            } else {
                activeHandlers.removeAll(handlers);
                var blueprint = consumerBlueprints.get(configuration);
                if (blueprint != null) {
                    blueprint.refresh();
                }
            }
        });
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
        UnconfiguredHandlerConsumerMode mode = unconfiguredHandlerConsumerMode(fluxzero.propertySource());
        if (mode == UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER) {
            return assignHandlersToConsumers(
                    handlers, Stream.concat(explicitConfigurations.stream(), defaultConfigurations.stream()));
        }
        List<Object> fallbackHandlers = fallbackHandlers(handlers, explicitConfigurations);
        return assignHandlersToConsumers(
                handlers, Stream.concat(explicitConfigurations.stream(),
                                        defaultConsumerConfigurations(fluxzero, fallbackHandlers, mode)));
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
        var result = normalizeConfigurations(configurations, handlers).stream().map(config -> {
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

    private static UnconfiguredHandlerConsumerMode unconfiguredHandlerConsumerMode(PropertySource propertySource) {
        String configuredMode = propertySource.get(
                ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY);
        if (configuredMode != null) {
            return parseUnconfiguredHandlerConsumerMode(configuredMode);
        }
        if (defaultsVersionAtLeast(propertySource, PER_PACKAGE_DEFAULTS_VERSION)) {
            return UnconfiguredHandlerConsumerMode.PER_PACKAGE;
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
        if (ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.PER_PACKAGE;
        }
        if (ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Invalid unconfigured handler consumer mode",
                "Property `%s` must be `%s`, `%s` or `%s`, but found `%s`.".formatted(
                        ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                        ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE,
                        ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE,
                        ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE, mode),
                "Set a supported mode, or remove the property to derive the default from `%s`.".formatted(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY),
                null, mode));
    }

    private static boolean defaultsVersionUsesPerHandlerConsumers(PropertySource propertySource) {
        return defaultsVersionAtLeast(propertySource, PER_HANDLER_DEFAULTS_VERSION);
    }

    private static boolean defaultsVersionAtLeast(
            PropertySource propertySource, LocalDate version) {
        try {
            return ApplicationProperties.defaultsVersionAtLeast(propertySource, version);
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
        PER_PACKAGE,
        PER_HANDLER
    }

    private List<Object> fallbackHandlers(List<?> handlers, Collection<ConsumerConfiguration> configurations) {
        var fallbackHandlers = new ArrayList<Object>(handlers);
        normalizeConfigurations(configurations.stream(), handlers).forEach(config -> {
            var matches = fallbackHandlers.stream().filter(h -> config.getHandlerFilter().test(h)).toList();
            if (config.exclusive() && !config.conditionallyExclusive()) {
                fallbackHandlers.removeAll(matches);
            }
        });
        return fallbackHandlers;
    }

    private List<ConsumerConfiguration> normalizeConfigurations(Stream<ConsumerConfiguration> configurations,
                                                               List<?> handlers) {
        return configurations
                .sorted(Comparator.comparing(ConsumerConfiguration::exclusive))
                .map(ConsumerConfiguration::ordered)
                .map(ConsumerConfiguration::substituteProperties)
                .collect(toMap(ConsumerConfiguration::getName, Function.identity(),
                               (a, b) -> mergeConfigurations(a, b, handlers), LinkedHashMap::new))
                .values().stream().toList();
    }

    private static ConsumerConfiguration mergeConfigurations(ConsumerConfiguration a, ConsumerConfiguration b,
                                                            List<?> handlers) {
        if (a.equals(b)) {
            return a.toBuilder().handlerFilter(a.getHandlerFilter().or(b.getHandlerFilter())).build();
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Consumer name is configured more than once",
                ("Fluxzero found multiple different consumer configurations named `%s`. "
                 + "Handler types in this registration: %s.").formatted(a.getName(), handlers.stream()
                        .map(ReflectionUtils::asClass).map(Class::getName).distinct().toList()),
                "Use unique consumer names, or make the repeated @Consumer configurations identical so "
                + "Fluxzero can merge their handler filters.",
                null, a.getName()));
    }

    private Stream<ConsumerConfiguration> defaultConsumerConfigurations(
            Fluxzero fluxzero,
            List<Object> handlers,
            UnconfiguredHandlerConsumerMode mode) {
        if (handlers.isEmpty() || defaultConfigurations.isEmpty()) {
            return Stream.empty();
        }
        ConsumerConfiguration template = defaultConfigurations.getFirst();
        if (mode == UnconfiguredHandlerConsumerMode.PER_PACKAGE) {
            return defaultPackageConsumerConfigurations(
                    fluxzero.client().name(), template, handlers);
        }
        List<Class<?>> handlerTypes = handlers.stream().map(ReflectionUtils::asClass).distinct().toList();
        Map<String, Integer> simpleNameCounts = new HashMap<>();
        handlerTypes.stream().map(DefaultTracking::consumerSimpleName)
                .forEach(name -> simpleNameCounts.merge(name, 1, Integer::sum));
        return handlerTypes.stream().map(handlerType -> defaultConsumerConfiguration(
                fluxzero.client().name(), template, handlerType,
                simpleNameCounts.get(consumerSimpleName(handlerType)) > 1));
    }

    private static Stream<ConsumerConfiguration> defaultPackageConsumerConfigurations(
            String applicationName,
            ConsumerConfiguration template,
            List<Object> handlers) {
        return handlers.stream()
                .map(ReflectionUtils::asClass)
                .filter(Objects::nonNull)
                .map(Class::getPackageName)
                .distinct()
                .map(packageName -> {
                    Predicate<Object> handlerFilter = handler -> {
                        Class<?> handlerType = ReflectionUtils.asClass(handler);
                        return handlerType != null
                               && handlerType.getPackageName().equals(packageName);
                    };
                    String packageKey = packageName.isBlank()
                            ? "default" : packageName.replace('.', '_');
                    return template.toBuilder()
                            .name(defaultApplicationConsumerName(
                                    applicationName, "package_" + packageKey))
                            .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                            .build();
                });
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
        return defaultApplicationConsumerName(applicationName, sanitizedHandlerName);
    }

    private static String defaultApplicationConsumerName(
            String applicationName, String consumerName) {
        return applicationName == null || applicationName.isBlank()
                ? consumerName
                : "%s_%s".formatted(applicationName, consumerName);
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
            public ConsumerFilter getConsumerFilter() {
                return handler.getConsumerFilter();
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
            if (shutdownCoordinator != null) {
                releaseTrackingTopics(configuration, retainedTopics);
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
        for (String topic : topics) {
            TopicTracker tracker = activeTopics.get(topic);
            if (tracker != null && tracker.release()) {
                activeTopics.remove(topic);
            }
        }
        if (activeTopics.isEmpty()) {
            startedTopics.remove(configuration);
        }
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
        Consumer<List<SerializedMessage>> consumer = createConsumer(configuration, handlers);
        // Preserve protected factory overrides while identifying SDK-owned handler completion at the start boundary.
        if (!(consumer instanceof DefaultTracker.HandlerConsumer)) {
            consumer = (DefaultTracker.HandlerConsumer) consumer::accept;
        }
        return topic == null
                ? DefaultTracker.start(consumer, messageType, configuration, fluxzero)
                : DefaultTracker.start(consumer, messageType, topic, configuration, fluxzero);
    }

    private static class TopicTracker {
        private final Registration registration;
        private int references;
        private volatile boolean stopped;

        private TopicTracker(Registration registration) {
            this.registration = registration;
        }

        void retain() {
            references++;
        }

        boolean release() {
            references--;
            if (references > 0) {
                return false;
            }
            stop();
            return true;
        }

        void stop() {
            if (!stopped) {
                registration.cancel();
                stopped = true;
            }
        }
    }

    protected Consumer<List<SerializedMessage>> createConsumer(ConsumerConfiguration config,
                                                               List<Handler<DeserializingMessage>> handlers) {
        Map<String, ChunkedDeserializingMessage> activeChunkedMessages = new ConcurrentHashMap<>();
        return (DefaultTracker.HandlerConsumer) serializedMessages -> {
            String topic = Tracker.current().orElseThrow().getTopic();
            TrackingClient trackingClient = Fluxzero.get().client().forNamespace(config.getNamespace())
                    .getTrackingClient(messageType, topic);
            try {
                handleBatch(readConsumerMessages(serializedMessages, topic, trackingClient, activeChunkedMessages,
                                                 config), handlers, config, true);
            } catch (BatchProcessingException e) {
                throw e;
            } catch (Throwable e) {
                config.getErrorHandler().handleError(
                        e, format("Failed to handle batch of consumer %s", config.getName()),
                        () -> handleBatch(readConsumerMessages(serializedMessages, topic, trackingClient,
                                                              activeChunkedMessages, config), handlers, config, false));
            }
        };
    }

    private List<DeserializingMessage> readConsumerMessages(
            List<SerializedMessage> messages, String topic, TrackingClient trackingClient,
            Map<String, ChunkedDeserializingMessage> activeChunks, ConsumerConfiguration config) {
        DocumentMessageReader reader = messageType == MessageType.DOCUMENT
                ? documentReaders.computeIfAbsent(config, ignored -> new DocumentMessageReader()) : null;
        return reader != null
                ? deserializeMessageList(messages, topic, trackingClient, activeChunks, config.getMaxFetchSize(), reader)
                : deserializeMessageList(messages, topic, trackingClient, activeChunks, config.getMaxFetchSize());
    }

    void handleBatch(Iterable<DeserializingMessage> messages, List<Handler<DeserializingMessage>> handlers,
                     ConsumerConfiguration config, boolean reportResult) {
        runInOutgoingWriteCompletionScope(config, () -> doHandleBatch(messages, handlers, config, reportResult));
    }

    private static void runInOutgoingWriteCompletionScope(ConsumerConfiguration config, Runnable task) {
        if (config.awaitOutgoingWrites()) {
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
                    if (completion != completedReport) {
                        if (resultCompletions == null) {
                            publicationObserver.accept(completion);
                        } else {
                            resultCompletions.add(completion.toCompletableFuture());
                        }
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
        return deserializeMessageList(serializedMessages, topic, trackingClient, activeChunkedMessages,
                                      recoveryMaxFetchSize, null);
    }

    private List<DeserializingMessage> deserializeMessageList(
            List<SerializedMessage> serializedMessages, String topic, TrackingClient trackingClient,
            Map<String, ChunkedDeserializingMessage> activeChunkedMessages, int recoveryMaxFetchSize,
            DocumentMessageReader documentReader) {
        boolean hasChunkedMessages = false;
        for (SerializedMessage message : serializedMessages) {
            if (message.chunked()) {
                hasChunkedMessages = true;
                break;
            }
        }
        if (!hasChunkedMessages) {
            return deserializeNonChunkedMessages(serializedMessages, topic, documentReader);
        }
        List<DeserializingMessage> result = new ArrayList<>(serializedMessages.size());
        List<SerializedMessage> pendingNonChunkedMessages = new ArrayList<>();
        Map<String, List<SerializedMessage>> pendingContinuations = new HashMap<>();
        for (SerializedMessage message : serializedMessages) {
            if (!message.chunked()) {
                pendingNonChunkedMessages.add(message);
                continue;
            }
            flushNonChunkedMessages(pendingNonChunkedMessages, topic, result, documentReader);
            if (!message.firstChunk()) {
                String key = chunkKey(topic, message);
                ChunkedDeserializingMessage chunkedMessage = activeChunkedMessages.get(key);
                if (chunkedMessage == null && !closing.get()) {
                    // Shutdown must not reconstruct a stream that it just failed and removed from the active map.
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
        flushNonChunkedMessages(pendingNonChunkedMessages, topic, result, documentReader);
        pendingContinuations.values().stream().flatMap(Collection::stream).forEach(this::logSkippedContinuation);
        // Register only after reconstructing the entire batch: a final chunk in this batch must still be consumed.
        result.stream().filter(ChunkedDeserializingMessage.class::isInstance)
                .map(ChunkedDeserializingMessage.class::cast).forEach(this::registerIncompleteMessage);
        return result;
    }

    private List<DeserializingMessage> deserializeNonChunkedMessages(List<SerializedMessage> serializedMessages,
                                                                     String topic, DocumentMessageReader reader) {
        return reader == null ? serializer.deserializeMessages(serializedMessages.stream(), messageType, topic).toList()
                : reader.read(serializedMessages, topic, serializer).toList();
    }

    private void flushNonChunkedMessages(List<SerializedMessage> messages, String topic,
                                         List<DeserializingMessage> result, DocumentMessageReader reader) {
        if (!messages.isEmpty()) {
            result.addAll(deserializeNonChunkedMessages(messages, topic, reader));
            messages.clear();
        }
    }

    private void registerIncompleteMessage(ChunkedDeserializingMessage message) {
        if (!message.completion().isDone()) {
            incompleteMessages.add(message);
            message.completion().whenComplete((ignored, error) -> incompleteMessages.remove(message));
            // Pair add/check with close's flag/snapshot so a concurrently arriving body cannot escape cleanup.
            if ((closing.get() || shutdownCoordinator != null && !shutdownCoordinator.isActive())
                && incompleteMessages.remove(message)) {
                if (shutdownCoordinator != null) {
                    failIncompleteMessageDuringDrain(message);
                } else {
                    failIncompleteMessage(message);
                }
            }
        }
    }

    private static void failIncompleteMessage(ChunkedDeserializingMessage message) {
        message.fail(new IllegalStateException("Tracking closed before the final payload chunk was received"));
    }

    private void failIncompleteMessageDuringDrain(ChunkedDeserializingMessage message) {
        synchronized (message) {
            if (!message.completion().isDone()) {
                shutdownCoordinator.recordFailure(new IllegalStateException("Incomplete input during drain"));
                failIncompleteMessage(message);
            }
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
            && message.containsMetadata(DataProtectionInterceptor.METADATA_KEY)) {
            message.putContext(ConsumerConfiguration.class, config);
        }
        List<CompletableFuture<Void>> resultCompletions = null;
        for (int i = 0; i < handlers.size(); i++) {
            CompletionStage<Void> completion = tryHandle(message, handlers.get(i), config, reportResult);
            if (completion != completedReport) {
                if (resultCompletions == null) {
                    resultCompletions = new ArrayList<>();
                }
                resultCompletions.add(completion.toCompletableFuture());
            }
        }
        if (resultCompletions == null) {
            return completedReport;
        }
        return CompletableFuture.allOf(resultCompletions.toArray(CompletableFuture[]::new));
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
                        observePublication(reportResult(e, method, message, config));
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
                    observePublication(reportResult(e, h, message, config));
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

    private void observePublication(CompletionStage<Void> publication) {
        if (publication != completedReport) {
            publicationObserver.accept(publication);
        }
    }

    private CompletionStage<Void> awaitResultIfConfigured(Object result, ConsumerConfiguration config) {
        if (shutdownCoordinator != null && result instanceof CompletionStage<?> stage) {
            AsyncCompletionScope.observeFuture(SegmentedBatchHandlerQueue.handlingCompletion(stage));
        }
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
            Registration preparation = h.prepareAsyncInvocation();
            if (preparation == null) {
                return handleAsync(
                        message, () -> doHandle(message, h, handler, config),
                        h.requiresBatchSegmentOrder(), config);
            }
            try {
                return handleAsync(
                        message, () -> {
                            try {
                                return doHandle(message, h, handler, config);
                            } finally {
                                preparation.cancel();
                            }
                        },
                        h.requiresBatchSegmentOrder(), config);
            } catch (RuntimeException | Error failure) {
                preparation.cancel();
                throw failure;
            }
        }
        return doHandle(message, h, handler, config);
    }

    @SuppressWarnings("unchecked")
    protected Object handle(DeserializingMessage message, HandlerMethod<? super DeserializingMessage> h,
                            Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
        if (shouldHandleOnWorker(message, config)) {
            return handleAsync(
                    message, () -> doHandle(message, h, handler, config), true, config);
        }
        return doHandle(message, h, handler, config);
    }

    private boolean shouldHandleOnWorker(DeserializingMessage message, ConsumerConfiguration config) {
        return message instanceof ChunkedDeserializingMessage || config.getHandlingMode() == ASYNC;
    }

    private <T> CompletableFuture<T> handleAsync(
            DeserializingMessage message, Supplier<T> task, boolean retainSegmentOrder, ConsumerConfiguration config) {
        Supplier<T> contextAwareTask = message.captureContext().wrap(task);
        SegmentedBatchHandlerQueue queue = batchHandlerQueue.get();
        CompletableFuture<T> invocation = queue == null || !retainSegmentOrder
                ? supplyAsync(contextAwareTask, messageHandlerExecutor)
                : queue.submit(contextAwareTask, messageHandlerExecutor);
        // Reserve the invocation before the batch scope drains: the worker can register publications after dispatch.
        // Do not flatten a returned CompletionStage; awaiting application results remains a separate consumer option.
        // An incomplete streaming body needs subsequent batches to arrive before its handler can finish.
        boolean needsLaterBatch = needsMoreChunks(message)
                                  || (queue != null && retainSegmentOrder && queue.needsLaterBatch());
        return config.awaitOutgoingWrites() && !needsLaterBatch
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
        var observation = new Invocation.ResultObservation(message);
        Callable<Object> retry = () -> observation.retry(h, h::invoke);
        try {
            Object result;
            try {
                result = Invocation.performInvocation(h, () -> observation.invoke(h::invoke));
            } catch (Throwable e) {
                return observation.complete(processError(e, message, h, handler, config, retry));
            }
            if (result instanceof CompletionStage<?>) {
                var context = message.captureContext();
                result = observation.observesDeferredResult()
                        ? ((CompletionStage<Object>) result).exceptionallyAsync(
                                context.wrap(e -> processError(e, message, h, handler, config, retry)),
                                messageHandlerExecutor)
                        : ((CompletionStage<Object>) result).exceptionally(
                                context.wrap(e -> processError(e, message, h, handler, config)));
            }
            return observation.complete(result);
        } catch (Throwable e) {
            observation.fail(e);
            throw e;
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
        CompletionStage<Void> completion = reportDrainResult(result, h, message, config);
        if (completion == completedReport) {
            return completedReport;
        }
        publicationObserver.accept(completion);
        // An asynchronous report owns its publication even when the batch has already advanced.
        return config.awaitAsyncResults() || !(result instanceof CompletionStage<?>) && currentReport(message) != null
                ? completion : completedReport;
    }

    private final class UnawaitedReport {
        final DeserializingMessage message;
        private final HandlerDescriptor handler;
        private final String consumer;
        private Registration worker;
        private boolean stopped;

        UnawaitedReport(DeserializingMessage message, HandlerDescriptor handler) {
            this.message = message;
            this.handler = handler;
            worker = currentTracker().orElse(null);
            consumer = worker == null ? null : Tracker.current().map(Tracker::getName).orElse(null);
        }

        void stop() {
            Registration target;
            synchronized (this) {
                if (stopped) { return; }
                stopped = true;
                target = worker;
                worker = null;
            }
            try {
                if (target == null) {
                    closeOnFailure();
                } else {
                    log.error("Consumer {} stops this tracker: an asynchronous result of handler {} for message at index {} "
                              + "failed and was not handled.", consumer, handler.getMethod(), message.getIndex());
                    target.cancel();
                }
            } catch (Throwable failure) {
                if (shutdownCoordinator != null) { shutdownCoordinator.recordFailure(failure); }
                log.error("Failed to stop the tracker for message at index {}", message.getIndex(), failure);
            }
        }
    }

    private UnawaitedReport currentReport(DeserializingMessage message) {
        UnawaitedReport report = composingResult.isBound() ? composingResult.get() : null;
        return report != null && report.message == message ? report : null;
    }

    private UnawaitedReport unawaitedReport(ConsumerConfiguration config, HandlerDescriptor handler,
                                           DeserializingMessage message) {
        if (config.awaitAsyncResults()) {
            return null;
        }
        UnawaitedReport owner = currentReport(message);
        return owner == null ? new UnawaitedReport(message, handler) : owner;
    }

    private CompletionStage<Void> reportDrainResult(Object result, HandlerDescriptor h, DeserializingMessage message,
                                                 ConsumerConfiguration config) {
        if (result instanceof CompletionStage<?> s) {
            CompletableFuture<?> resultFuture = s.toCompletableFuture();
            // Legacy close waits on the input future. An already completed standard future needs no registration.
            CompletableFuture<?> pendingInput = resultFuture.getClass() == CompletableFuture.class && resultFuture.isDone()
                    ? null : resultFuture;
            // Reuse the callback's existing completion slot. Awaiting still uses a future; lifecycle-only work
            // retains the current activity directly. A completed standard future runs inline on the accepted stack.
            AsyncCompletionScope.Completion completion = config.awaitAsyncResults()
                    || shutdownCoordinator != null && s.getClass() != CompletableFuture.class
                    ? new ResultCompletion() : shutdownCoordinator != null && pendingInput != null
                    ? AsyncCompletionScope.reserveCompletion() : null;
            UnawaitedReport owner = unawaitedReport(config, h, message);
            if (pendingInput != null) { outstandingRequests.add(pendingInput); }
            var context = message.captureContext();
            whenCompleteOnce(s, pendingInput, context.wrap((r, e) -> {
                CompletionStage<Void> publication;
                try {
                    Object response = e == null ? r : e;
                    // Nested stages can resolve on another thread. They retain the original worker.
                    publication = owner == null || currentReport(message) == owner
                            ? reportResult(response, h, message, config)
                            : ScopedValue.where(composingResult, owner)
                                    .call(() -> reportResult(response, h, message, config));
                } catch (Throwable failure) {
                    publication = CompletableFuture.failedFuture(failure);
                }
                if (e != null && owner != null) {
                    // Stop reading as soon as the handler failure is known, even if its reply is still publishing.
                    owner.stop();
                }
                if (publication == completedReport && pendingInput == null && completion == null && e == null) {
                    return; // No reply, pending input, completion reservation or failure to settle.
                }
                if (publication == completedReport && e == null && s.getClass() == CompletableFuture.class) {
                    // The standard input stage captures callback exceptions. Restore the captured context before
                    // settling its bookkeeping, without creating another stage for the SDK's no-reply marker.
                    context.run(() -> finishAsyncResult(pendingInput, completion, owner, h, message, e, null));
                    return;
                }
                // A protected override can supply a publication without going through the base observer.
                var retained = shutdownCoordinator != null && completion == null
                        && !(publication.getClass() == CompletableFuture.class && publication.toCompletableFuture().isDone())
                        ? AsyncCompletionScope.reserveCompletion() : completion;
                whenCompleteOnce(publication, null, context.wrap((ignored, failure) ->
                        finishAsyncResult(pendingInput, retained, owner, h, message, e, failure)));
            }));
            return completion instanceof ResultCompletion future ? future : completedReport;
        } else {
            CompletableFuture<Void> postHandlerCompletion = Invocation.resultPublicationBarrier(message);
            if (postHandlerCompletion.isDone()) {
                try {
                    postHandlerCompletion.join();
                    return sendResult(result, h, message, config);
                } catch (Throwable e) {
                    if (shutdownCoordinator != null) { shutdownCoordinator.recordFailure(e); }
                    return sendResult(unwrapException(e), h, message, config);
                }
            }
            AsyncCompletionScope.Completion completion = config.awaitAsyncResults() ? new ResultCompletion()
                    : shutdownCoordinator == null ? null : AsyncCompletionScope.reserveCompletion();
            UnawaitedReport owner = unawaitedReport(config, h, message);
            Object response = result;
            var context = message.captureContext();
            postHandlerCompletion.whenComplete(context.wrap((ignored, error) -> {
                if (error != null && shutdownCoordinator != null) { shutdownCoordinator.recordFailure(error); }
                try {
                    CompletionStage<Void> publication = sendResult(
                            error == null ? response : unwrapException(error), h, message, config);
                    whenCompleteOnce(publication, null, (published, failure) ->
                            finishResultPublication(completion, owner, failure));
                } catch (Throwable t) {
                    finishResultPublication(completion, owner, t);
                }
            }));
            return completion instanceof ResultCompletion future ? future : completedReport;
        }
    }

    private void finishAsyncResult(
            CompletableFuture<?> pendingInput, AsyncCompletionScope.Completion completion,
            UnawaitedReport owner, HandlerDescriptor handler, DeserializingMessage message,
            Throwable resultFailure, Throwable publicationFailure) {
        try {
            Throwable failure = resultFailure == null ? publicationFailure : resultFailure;
            if (resultFailure != null && owner == null) {
                failure = unhandledResultFailure(handler, message, resultFailure);
            }
            finishResultPublication(completion, resultFailure == null ? owner : null, failure);
        } finally {
            if (pendingInput != null) { outstandingRequests.remove(pendingInput); }
        }
    }

    private void finishResultPublication(AsyncCompletionScope.Completion completion, UnawaitedReport owner,
                                         Throwable failure) {
        if (completion != null) {
            completion.complete(failure);
        } else if (failure != null && shutdownCoordinator != null) {
            AsyncCompletionScope.observeFuture(CompletableFuture.failedFuture(failure));
        }
        if (failure != null && owner != null) {
            owner.stop();
        }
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

    private <T> void whenCompleteOnce(CompletionStage<T> stage, CompletableFuture<?> pendingInput,
                                      BiConsumer<T, Throwable> finish) {
        if (stage.getClass() == CompletableFuture.class) {
            stage.whenComplete(finish);
        } else {
            // A custom stage can install or invoke its callback before throwing from registration.
            var finished = new AtomicBoolean();
            BiConsumer<T, Throwable> once = (value, failure) -> {
                if (finished.compareAndSet(false, true)) { finish.accept(value, failure); }
            };
            try { stage.whenComplete(once); }
            catch (Throwable failure) {
                // A failed subscription cannot be awaited by legacy close, including a reentrant worker stop.
                if (pendingInput != null) { outstandingRequests.remove(pendingInput); }
                once.accept(null, failure);
            }
        }
    }

    private static final class ResultCompletion extends CompletableFuture<Void>
            implements AsyncCompletionScope.Completion {
        @Override
        public void complete(Throwable failure) {
            if (failure == null) { super.complete(null); }
            else { completeExceptionally(failure); }
        }
    }

    private CompletionStage<Void> sendResult(Object result, HandlerDescriptor h, DeserializingMessage message,
                                             ConsumerConfiguration config) {
        if (!shouldSendResponse(h, message, result, config)) {
            return completedReport;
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
            if (resultGateway instanceof DefaultResultGateway defaultResultGateway) {
                if (!config.awaitAsyncResults() && shutdownCoordinator == null) {
                    defaultResultGateway.respondBatchedAndForget(
                            result, request.getSource(), request.getRequestId(),
                            (failure, retry) -> handleResultPublicationFailure(
                                    failure, retry, message, h, config));
                    return completedReport;
                }
                return defaultResultGateway.respondBatched(
                        result, request.getSource(), request.getRequestId(),
                        (failure, retry) -> handleResultPublicationFailure(
                                failure, retry, message, h, config));
            }
            return resultGateway.respond(result, request.getSource(), request.getRequestId());
        } catch (Throwable e) {
            Object response = result;
            Object retryResult = config.getErrorHandler().handleError(
                e, format("Failed to send result of a %s from handler %s", message, h.getMethod()),
                    () -> {
                        if (resultGateway instanceof DefaultResultGateway defaultResultGateway) {
                            return defaultResultGateway.respondBatched(
                                    response, request.getSource(), request.getRequestId());
                        }
                        return resultGateway.respond(response, request.getSource(), request.getRequestId());
                    });
            return retryResult instanceof CompletionStage<?> stage
                    ? stage.thenApply(ignored -> null) : completedReport;
        }
    }

    private CompletionStage<Void> handleResultPublicationFailure(
            Throwable failure, Supplier<CompletableFuture<Void>> retry,
            DeserializingMessage message, HandlerDescriptor handler, ConsumerConfiguration config) {
        try {
            Object retryResult = config.getErrorHandler().handleError(
                    unwrapException(failure),
                    format("Failed to send result of a %s from handler %s", message, handler.getMethod()),
                    retry::get);
            return retryResult instanceof CompletionStage<?> stage
                    ? stage.thenApply(ignored -> null) : completedReport;
        } catch (Throwable e) {
            return CompletableFuture.failedFuture(e);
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

    protected void stopTracker(DeserializingMessage message, Handler<DeserializingMessage> handler, Throwable e) {
        throw e instanceof BatchProcessingException
                ? new BatchProcessingException(format("Handler %s failed to handle a %s", handler, message),
                                               e.getCause(), ((BatchProcessingException) e).getMessageIndex())
                : new BatchProcessingException(message.getIndex());
    }

    /**
     * Shuts down all started trackers and waits briefly for asynchronous results (e.g. command responses) to complete.
     * Incomplete chunked payloads fail before trackers are joined, releasing handlers waiting for missing input.
     * Fully received payloads and ordinary asynchronous results retain their normal completion grace period.
     */
    @Override
    public void close() {
        if (closing.compareAndSet(false, true)) {
            doClose();
        } else if (Thread.currentThread() != closingThread) {
            closed.join();
        }
    }

    private void closeOnFailure() {
        if (shutdownCoordinator != null && !shutdownCoordinator.isActive()) {
            return;
        }
        // A tracker/error callback must not wait for another closer that may itself be joining that tracker.
        if (closing.compareAndSet(false, true)) {
            doClose();
        }
    }

    private void doClose() {
        closingThread = Thread.currentThread();
        try {
            Registration shutdown = takeShutdownRegistration();
            List<ChunkedDeserializingMessage> abandoned = List.copyOf(incompleteMessages);
            incompleteMessages.removeAll(abandoned);
            // Release incomplete bodies before joining trackers: awaitAsyncResults consumers may be waiting on them.
            abandoned.forEach(DefaultTracking::failIncompleteMessage);
            shutdown.merge(() -> waitForResults(Duration.ofSeconds(2), outstandingRequests))
                    .merge(messageHandlerExecutor::shutdown)
                    .cancel();
            closed.complete(null);
        } catch (RuntimeException | Error e) {
            closed.completeExceptionally(e);
            throw e;
        } finally {
            closingThread = null;
        }
    }

    @Synchronized
    private Registration takeShutdownRegistration() {
        Registration registrations = shutdownFunction.getAndSet(Registration.noOp());
        // A shared topic must stop before any of its handler registrations are detached.
        var topics = startedTopics.values().stream().flatMap(active -> active.values().stream()).toList();
        return ((Registration) () -> topics.forEach(TopicTracker::stop)).merge(registrations);
    }
}
