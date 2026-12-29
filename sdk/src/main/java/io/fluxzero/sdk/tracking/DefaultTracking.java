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
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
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
import io.fluxzero.sdk.tracking.handling.TrackedHandlerFilter;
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
    /**
     * Total time, in milliseconds, that tracking of a message type gets to finish when the application shuts down.
     * Configure {@code fluxzero.shutdown.trackingTimeoutMillis} (environment variable
     * {@code FLUXZERO_SHUTDOWN_TRACKING_TIMEOUT_MILLIS}).
     * <p>
     * At shutdown all consumers stop fetching at once and share this one budget: batches that are already processing
     * may finish and store their position, and the remaining time is available for outstanding asynchronous results.
     * Zero does not wait. Tracking of the different message types closes concurrently, so the value is in practice the
     * time the application waits for its consumers.
     * <p>
     * The application default is {@code 10000}. Whether all consumers finished in time is logged when tracking
     * stops. Cancelling a single handler registration while the application keeps running always waits at most one
     * second. Resolved by the application builder.
     */
    public static final String SHUTDOWN_TIMEOUT_PROPERTY = "fluxzero.shutdown.trackingTimeoutMillis";

    private static final LocalDate PER_HANDLER_DEFAULTS_VERSION = LocalDate.of(2026, 5, 20);
    private static final LocalDate PER_PACKAGE_DEFAULTS_VERSION = LocalDate.of(2026, 7, 27);
    private static final CompletionStage<Void> completedReport = CompletableFuture.completedFuture(null);

    private final HandlerFilter handlerFilter;
    private final MessageType messageType;
    private final ResultGateway resultGateway;
    private final List<ConsumerConfiguration> customConfigurations;
    private final List<ConsumerConfiguration> defaultConfigurations;
    private final Serializer serializer;
    private final HandlerFactory handlerFactory;
    private final BiConsumer<Object, ConsumerConfiguration> handlerInitializer;
    private final Duration shutdownTimeout;

    private final Map<ConsumerConfiguration, List<Handler<DeserializingMessage>>> startedHandlers =
            new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, ConsumerBlueprint> consumerBlueprints = new LinkedHashMap<>();
    private final AtomicLong blueprintRevisions = new AtomicLong();
    private final Map<ConsumerConfiguration, List<HandlerGroup>> startedHandlerGroups = new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, Map<String, TopicTracker>> startedTopics = new LinkedHashMap<>();
    private final Map<ConsumerConfiguration, DocumentMessageReader> documentReaders = new ConcurrentHashMap<>();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile Thread closingThread;
    private final Set<ChunkedDeserializingMessage> incompleteMessages = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<?>> outstandingRequests = ConcurrentHashMap.newKeySet();
    private final ExecutorService messageHandlerExecutor = newWorkerPool("tracking-message-handler", 8);
    private final ThreadLocal<SegmentedBatchHandlerQueue> batchHandlerQueue = new ThreadLocal<>();
    private final AtomicReference<Registration> shutdownFunction = new AtomicReference<>(Registration.noOp());
    private final List<CommandOwnerRegistration> commandOwners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Class<?>, Integer> registeredHandlerTypes = new ConcurrentHashMap<>();
    private volatile Function<Class<?>, String> unconfiguredConsumerPrefix;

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
        this(messageType, resultGateway, customConfigurations, defaultConfigurations, serializer, handlerFactory,
             handlerInitializer, null);
    }

    /**
     * Creates tracking with an optional shutdown timeout.
     *
     * @param shutdownTimeout total time {@link #close()} gives batches that are already processing and outstanding
     *                        asynchronous results to finish; {@code null} keeps the fixed waits. See
     *                        {@link #SHUTDOWN_TIMEOUT_PROPERTY}.
     */
    public DefaultTracking(MessageType messageType, ResultGateway resultGateway,
                           List<ConsumerConfiguration> customConfigurations,
                           List<ConsumerConfiguration> defaultConfigurations, Serializer serializer,
                           HandlerFactory handlerFactory,
                           BiConsumer<Object, ConsumerConfiguration> handlerInitializer, Duration shutdownTimeout) {
        if (shutdownTimeout != null && shutdownTimeout.isNegative()) {
            throw new IllegalArgumentException("Shutdown timeout must not be negative");
        }
        this.shutdownTimeout = shutdownTimeout;
        this.messageType = messageType;
        this.handlerFilter = new TrackedHandlerFilter(messageType);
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
        return register(fluxzero, handlers, (configuration, prepared) ->
                registerConsumerHandlers(configuration, prepared.stream().map(PreparedHandler::handler).toList(),
                                         fluxzero), true);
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
        return register(fluxzero, handlers, observer, false);
    }

    @Synchronized
    private Registration register(Fluxzero fluxzero, List<?> handlers,
                                  BiFunction<ConsumerConfiguration, List<PreparedHandler>, Registration> activation,
                                  boolean initialize) {
        if (closing.get()) {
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
            List<Registration> registrations = List.of(startPreparedHandlers(
                    fluxzero, handlerTypes, assignedHandlers, activation, initialize), documentReads);
            Registration registration = () -> cancelRegistrations(registrations);
            shutdownFunction.updateAndGet(previous -> () -> cancelRegistrations(List.of(previous, registration)));
            return registration;
        } catch (RuntimeException | Error e) {
            try {
                documentReads.cancel();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != e) { e.addSuppressed(cleanup); }
            }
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
        List<CommandOwner> owners = new ArrayList<>();
        Map<ConsumerConfiguration, List<PreparedHandler>> consumers =
                assignedHandlers.entrySet().stream().flatMap(e -> {
                    String namespace = messageType == MessageType.COMMAND
                            ? ClientUtils.resolveNamespace(fluxzero.client(), e.getKey().getNamespace()) : null;
                    List<PreparedHandler> converted = e.getValue().stream().flatMap(target -> {
                        HandlerDecorator decorator =
                                conditionalExclusivityDecorator(e.getKey(), consumersByHandler.get(target));
                        if (target instanceof Handler<?> handler) {
                            var prepared = decorator.wrap((Handler<DeserializingMessage>) handler);
                            if (messageType == MessageType.COMMAND) {
                                owners.add(new CommandOwner(e.getKey(), prepared, namespace, null));
                            }
                            return Stream.of(new PreparedHandler(target, prepared));
                        }
                        boolean fallback = messageType == MessageType.COMMAND
                                && handlerFactory instanceof DefaultHandlerFactory factory
                                && factory.usesFallback(target, handlerFilter);
                        return handlerFactory.createHandler(target, handlerFilter,
                                                            e.getKey().getHandlerInterceptors())
                                .map(handler -> fallback ? yieldingToOwners(handler, namespace) : handler)
                                .map(decorator::wrap).map(handler -> {
                                    if (!fallback && messageType == MessageType.COMMAND) {
                                        owners.add(new CommandOwner(e.getKey(), handler, namespace,
                                                handlerFactory instanceof DefaultHandlerFactory factory
                                                        ? factory.prepareCommandOwnership(target, handlerFilter) : null));
                                    }
                                    return new PreparedHandler(target, handler);
                                }).stream();
                    }).collect(toList());
                    return converted.isEmpty() ? Stream.empty() :
                            Stream.of(new SimpleEntry<>(e.getKey(), converted));
                }).collect(toMap(Entry::getKey, Entry::getValue));
        CommandOwnerRegistration ownerRegistration = new CommandOwnerRegistration(List.copyOf(owners));
        if (!owners.isEmpty()) {
            commandOwners.add(ownerRegistration);
        }
        List<Registration> activated = new ArrayList<>(consumers.size());
        try {
            for (var entry : consumers.entrySet()) {
                activated.add(activation.apply(entry.getKey(), entry.getValue()));
            }
            Registration registration = registrationWithHandlerTypes(() -> cancelRegistrations(activated), handlerTypes);
            if (owners.isEmpty()) {
                return registration;
            }
            AtomicBoolean cancelled = new AtomicBoolean();
            return () -> {
                if (cancelled.compareAndSet(false, true)) {
                    try {
                        registration.cancel();
                    } finally {
                        commandOwners.remove(ownerRegistration);
                    }
                }
            };
        } catch (RuntimeException | Error e) {
            try {
                cancelRegistrations(activated.reversed());
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != e) {
                    e.addSuppressed(cleanup);
                }
            } finally {
                commandOwners.remove(ownerRegistration);
            }
            throw e;
        }
    }

    private static void cancelRegistrations(List<Registration> registrations) {
        Throwable failure = null;
        for (Registration registration : registrations) {
            try {
                registration.cancel();
            } catch (RuntimeException | Error e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure instanceof RuntimeException e) { throw e; }
        if (failure instanceof Error e) { throw e; }
    }

    /** Identity-scoped group: duplicate registrations of the same Handler keep independent lifecycles. */
    private static final class CommandOwnerRegistration {
        private final List<CommandOwner> owners;

        private CommandOwnerRegistration(List<CommandOwner> owners) {
            this.owners = owners;
        }
    }

    /**
     * Prepares a declaration-only ownership check for local automatic commands in the selected namespace.
     * Namespace selection happens once; registrations and cancellations remain visible to the returned predicate.
     * Opaque custom handlers retain ordinary invocation-based selection instead of gaining structural ownership.
     */
    public Predicate<DeserializingMessage> prepareCommandOwnership(
            io.fluxzero.sdk.configuration.client.Client client, String namespace) {
        String resolved = ClientUtils.resolveNamespace(client, namespace);
        return message -> {
            for (CommandOwnerRegistration registration : commandOwners) {
                for (CommandOwner owner : registration.owners) {
                    if (owner.declaration != null && owner.handles(message, resolved)) {
                        return true;
                    }
                }
            }
            return false;
        };
    }

    /**
     * A command handler that a class declares itself, in the consumer it runs in. The automatic handler of a command
     * with an {@code @Apply} method gives way to it.
     */
    private record CommandOwner(ConsumerConfiguration consumer, Handler<DeserializingMessage> handler,
                                String namespace, Predicate<DeserializingMessage> declaration) {
        boolean handles(DeserializingMessage message, String automaticNamespace) {
            if (consumer.passive() || !Objects.equals(namespace, automaticNamespace)) {
                return false;
            }
            try {
                if (declaration != null) {
                    return declaration.test(message);
                }
                HandlerMethod<DeserializingMessage> method = handler.getHandlerMethodOrNull(message);
                if (method != null) {
                    return !method.isPassive();
                }
                HandlerInvoker invoker = handler.getInvokerOrNull(message);
                return invoker != null && !invoker.isPassive();
            } catch (Throwable e) {
                // The handler fails on this command when it is delivered to it. That is its outcome.
                return true;
            }
        }
    }

    /**
     * Lets a fallback command handler skip a command that another, non-passive handler of this application handles, as
     * local handling does. Without owners the handler is used as is.
     */
    private Handler<DeserializingMessage> yieldingToOwners(Handler<DeserializingMessage> handler,
                                                           String namespace) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                HandlerInvoker invoker = delegate.getInvokerOrNull(message);
                return invoker == null || !isOwned(message) ? invoker : null;
            }

            @Override
            public HandlerMethod<DeserializingMessage> getHandlerMethodOrNull(DeserializingMessage message) {
                HandlerMethod<DeserializingMessage> method = delegate.getHandlerMethodOrNull(message);
                return method != null && isOwned(message) ? null : method;
            }

            @Override
            public ConsumerFilter getConsumerFilter() {
                return delegate.getConsumerFilter();
            }

            private boolean isOwned(DeserializingMessage message) {
                for (CommandOwnerRegistration registration : commandOwners) {
                    for (CommandOwner owner : registration.owners) {
                        if (owner.handles(message, namespace)) {
                            return true;
                        }
                    }
                }
                return false;
            }
        };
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
        var addedHandlers = List.copyOf(handlers);
        HandlerGroup group = new HandlerGroup(addedHandlers);
        List<Handler<DeserializingMessage>> activeHandlers =
                startedHandlers.computeIfAbsent(configuration, ignored -> new ActiveHandlers());
        activeHandlers.addAll(addedHandlers);
        startedHandlerGroups.computeIfAbsent(configuration, ignored -> new ArrayList<>()).add(group);
        List<String> retainedTopics;
        try {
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
            retainedTopics = retainTrackingTopics(trackingConfiguration, activeHandlers, addedHandlers, fluxzero);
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
        if (closing.get()) {
            // Stop every topic even if one callback fails, then release ownership and handler/filter state.
            cancelRegistrations(List.of(() -> Optional.ofNullable(startedTopics.get(configuration))
                            .ifPresent(trackers -> cancelRegistrations(trackers.values().stream()
                                    .<Registration>map(tracker -> () -> tracker.stop(false)).toList())),
                    () -> releaseTrackingTopics(configuration, topics),
                    () -> removeConsumerHandlers(configuration, group)));
        } else {
            cancelRegistrations(List.of(() -> releaseTrackingTopics(configuration, topics),
                    () -> removeConsumerHandlers(configuration, group)));
        }
    }

    private void removeConsumerHandlers(ConsumerConfiguration configuration, HandlerGroup removed) {
        List<HandlerGroup> groups = startedHandlerGroups.get(configuration);
        if (groups == null) {
            return;
        }
        int offset = 0;
        for (int i = 0; i < groups.size(); i++) {
            HandlerGroup group = groups.get(i);
            if (group == removed) {
                List<Handler<DeserializingMessage>> activeHandlers = startedHandlers.get(configuration);
                boolean detached = closing.get() || isLastRegistration(configuration);
                // Stopped callbacks may still be using this list. Drop ownership without removing their handlers.
                if (!detached) {
                    activeHandlers.subList(offset, offset + group.handlers.size()).clear();
                }
                groups.remove(i);
                if (detached || activeHandlers.isEmpty()) {
                    startedHandlerGroups.remove(configuration);
                    startedHandlers.remove(configuration);
                    var blueprint = consumerBlueprints.remove(configuration);
                    if (blueprint != null) {
                        blueprint.close();
                    }
                } else {
                    var blueprint = consumerBlueprints.get(configuration);
                    if (blueprint != null) {
                        blueprint.refresh();
                    }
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
        UnconfiguredHandlerConsumerMode mode = unconfiguredHandlerConsumerMode(fluxzero.propertySource());
        if (mode == UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER) {
            return assignHandlersToConsumers(
                    handlers, Stream.concat(explicitConfigurations.stream(),
                                            sharedDefaultConsumerConfigurations(handlers)));
        }
        List<Object> fallbackHandlers = fallbackHandlers(handlers, explicitConfigurations);
        return assignHandlersToConsumers(
                handlers, Stream.concat(explicitConfigurations.stream(),
                                        defaultConsumerConfigurations(fluxzero, fallbackHandlers, mode)));
    }

    /**
     * Sets a prefix for the name of the default consumer of a handler type that has no consumer configuration of its
     * own. Handler types with different prefixes never share a default consumer. The function returns an empty string
     * for a handler type that keeps its ordinary default consumer.
     * <p>
     * This exists for test harnesses, which use it to keep handlers that only exist in a test apart from the handlers
     * of the application. It applies to handlers that are registered afterwards. Explicit consumer configurations are
     * not affected.
     *
     * @param prefix the prefix per handler type, or {@code null} to remove it
     */
    public void setUnconfiguredConsumerPrefix(Function<Class<?>, String> prefix) {
        this.unconfiguredConsumerPrefix = prefix;
    }

    private String unconfiguredConsumerPrefix(Object handler) {
        Function<Class<?>, String> prefix = unconfiguredConsumerPrefix;
        Class<?> handlerType = prefix == null ? null : ReflectionUtils.asClass(handler);
        String result = handlerType == null ? null : prefix.apply(handlerType);
        return result == null ? "" : result;
    }

    private Stream<ConsumerConfiguration> sharedDefaultConsumerConfigurations(List<?> handlers) {
        if (unconfiguredConsumerPrefix == null) {
            return defaultConfigurations.stream();
        }
        List<String> prefixes = handlers.stream().map(this::unconfiguredConsumerPrefix)
                .filter(prefix -> !prefix.isEmpty()).distinct().toList();
        if (prefixes.isEmpty()) {
            return defaultConfigurations.stream();
        }
        return defaultConfigurations.stream().flatMap(configuration -> Stream.concat(
                Stream.of(configuration.toBuilder().handlerFilter(configuration.getHandlerFilter().and(
                        handler -> unconfiguredConsumerPrefix(handler).isEmpty())).build()),
                prefixes.stream().map(prefix -> configuration.toBuilder()
                        .name(prefix + configuration.getName())
                        .handlerFilter(configuration.getHandlerFilter().and(
                                handler -> unconfiguredConsumerPrefix(handler).equals(prefix)))
                        .build())));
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
                simpleNameCounts.get(consumerSimpleName(handlerType)) > 1,
                unconfiguredConsumerPrefix(handlerType)));
    }

    private Stream<ConsumerConfiguration> defaultPackageConsumerConfigurations(
            String applicationName,
            ConsumerConfiguration template,
            List<Object> handlers) {
        record PackageConsumer(String prefix, String packageName) {
        }
        return handlers.stream()
                .filter(handler -> ReflectionUtils.asClass(handler) != null)
                .map(handler -> new PackageConsumer(unconfiguredConsumerPrefix(handler),
                                                    ReflectionUtils.asClass(handler).getPackageName()))
                .distinct()
                .map(consumer -> {
                    Predicate<Object> handlerFilter = handler -> {
                        Class<?> handlerType = ReflectionUtils.asClass(handler);
                        return handlerType != null
                               && handlerType.getPackageName().equals(consumer.packageName())
                               && unconfiguredConsumerPrefix(handler).equals(consumer.prefix());
                    };
                    String packageKey = consumer.packageName().isBlank()
                            ? "default" : consumer.packageName().replace('.', '_');
                    return template.toBuilder()
                            .name(defaultApplicationConsumerName(
                                    applicationName, consumer.prefix() + "package_" + packageKey))
                            .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                            .build();
                });
    }

    private static ConsumerConfiguration defaultConsumerConfiguration(
            String applicationName, ConsumerConfiguration template, Class<?> handlerType, boolean includePackageName,
            String prefix) {
        Predicate<Object> handlerFilter = h -> ReflectionUtils.asClass(h).equals(handlerType);
        return template.toBuilder()
                .name(defaultConsumerName(applicationName, handlerType, includePackageName, prefix))
                .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                .build();
    }

    private static String defaultConsumerName(String applicationName, Class<?> handlerType,
                                              boolean includePackageName, String prefix) {
        String handlerName = includePackageName ? handlerType.getName() : consumerSimpleName(handlerType);
        String sanitizedHandlerName = handlerName.replace('.', '_').replace('$', '_');
        return defaultApplicationConsumerName(applicationName, prefix + sanitizedHandlerName);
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
        boolean handlersKept = !closing.get() && isLastRegistration(configuration);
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
            if (references > 0) {
                return false;
            }
            return true;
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
                handleBatch(readConsumerMessages(serializedMessages, topic, trackingClient, activeChunkedMessages,
                                                 config), handlers, config, true);
            } catch (BatchProcessingException e) {
                throw e;
            } catch (Throwable e) {
                config.getErrorHandler().handleError(
                        e, format("Failed to handle batch of consumer %s", config.getName()),
                        () -> {
                            Tracker current = Tracker.current.get();
                            if (current != null) { current.discardPositionActions(); }
                            handleBatch(readConsumerMessages(serializedMessages, topic, trackingClient,
                                                             activeChunkedMessages, config), handlers, config, false);
                        });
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
            if (closing.get() && incompleteMessages.remove(message)) {
                failIncompleteMessage(message);
            }
        }
    }

    private static void failIncompleteMessage(ChunkedDeserializingMessage message) {
        message.fail(new IllegalStateException("Tracking closed before the final payload chunk was received"));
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
            // A preparation can take part in the completion of this batch, which cannot wait for the rest of the message.
            Registration preparation = needsMoreChunks(message) ? null : h.prepareAsyncInvocation();
            Supplier<Object> task = () -> doHandle(message, h, handler, config);
            if (preparation == null) {
                return handleAsync(message, handler, task, h.requiresBatchSegmentOrder(), null, config);
            }
            try {
                return handleAsync(
                        message, handler, () -> {
                            try {
                                return task.get();
                            } finally {
                                preparation.cancel();
                            }
                        },
                        h.requiresBatchSegmentOrder(),
                        preparation instanceof HandlerInvoker.PreparedInvocation prepared ? prepared : null,
                        config);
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
                    message, handler, () -> doHandle(message, h, handler, config), true, null, config);
        }
        return doHandle(message, h, handler, config);
    }

    private boolean shouldHandleOnWorker(DeserializingMessage message, ConsumerConfiguration config) {
        return message instanceof ChunkedDeserializingMessage || config.getHandlingMode() == ASYNC;
    }

    private <T> CompletableFuture<T> handleAsync(
            DeserializingMessage message, Handler<DeserializingMessage> handler, Supplier<T> task,
            boolean retainSegmentOrder, HandlerInvoker.PreparedInvocation prepared, ConsumerConfiguration config) {
        Supplier<T> contextAwareTask = message.captureContext().wrap(task);
        SegmentedBatchHandlerQueue queue = batchHandlerQueue.get();
        CompletableFuture<T> invocation = queue == null || !retainSegmentOrder
                ? supplyAsync(contextAwareTask, messageHandlerExecutor)
                : queue.submit(contextAwareTask, messageHandlerExecutor, config.awaitOutgoingWrites(), prepared,
                               prepared == null ? null : message.captureContext().wrap(prepared::loadAhead));
        // Reserve the invocation before the batch scope drains: the worker can register publications after dispatch.
        // Do not flatten a returned CompletionStage; awaiting application results remains a separate consumer option.
        // An incomplete streaming body needs subsequent batches to arrive before its handler can finish.
        boolean needsLaterBatch = needsMoreChunks(message)
                                  || queue != null && retainSegmentOrder && prepared == null && queue.needsLaterBatch();
        if (config.awaitOutgoingWrites() && !needsLaterBatch) {
            // The error handler already declined a failure of the handler: stop at this message, without asking it again.
            AsyncCompletionScope.register(invocation.exceptionally(failure -> {
                throw unhandledFailure(handler, message, failure);
            }));
        }
        return invocation;
    }

    private static boolean needsMoreChunks(DeserializingMessage message) {
        return message instanceof ChunkedDeserializingMessage chunked && !chunked.completion().isDone();
    }

    /** Orders the asynchronous handlers of a batch by the segment of their message. */
    private static class SegmentedBatchHandlerQueue {
        private static final CompletableFuture<Void> completedHandling = CompletableFuture.completedFuture(null);
        private static final CompletableFuture<Boolean> noOpenResult = CompletableFuture.completedFuture(false);
        private static final Tail emptyTail = new Tail(completedHandling, noOpenResult);

        private final Map<Integer, Tail> segmentTails = new HashMap<>();
        private Integer currentSegment;
        private Tail currentStart;
        private Tail currentTail;
        private Set<Integer> streamingSegments;
        private boolean needsLaterBatch;

        /**
         * What the next message of a segment waits for.
         *
         * @param completed completes with the results of earlier handlers
         * @param returned  completes when earlier handlers have returned, without those that need a later batch, and
         *                  tells whether the result of one of them was not complete by then
         */
        private record Tail(CompletableFuture<?> completed, CompletableFuture<Boolean> returned) {
            Tail with(CompletableFuture<?> completion, CompletableFuture<Boolean> invocation) {
                return new Tail(completed.isDone() ? completion : CompletableFuture.allOf(completed, completion),
                                returned == noOpenResult ? invocation
                                        : returned.thenCombine(invocation, (first, second) -> first || second));
            }
        }

        void beginMessage(Integer segment, boolean incompleteBody) {
            currentSegment = segment;
            currentStart = currentTail = segment == null ? null : segmentTails.getOrDefault(segment, emptyTail);
            needsLaterBatch = incompleteBody || (streamingSegments != null && streamingSegments.contains(segment)
                                                && !currentStart.completed().isDone());
        }

        boolean needsLaterBatch() {
            return needsLaterBatch;
        }

        /**
         * Submits a handler of the current message.
         *
         * @param awaitsWrites whether the batch waits for the results of its handlers. If not, a result can depend on a
         *                     later batch, so that a prepared handler does not wait for a handler that waits for it.
         * @param prepared  tells when later messages can be handled. If given, this handler does not wait for the
         *                  results of earlier handlers either. Otherwise both wait for the result of the handler.
         * @param loadAhead what to do while a prepared handler has to wait
         */
        <T> CompletableFuture<T> submit(Supplier<T> task, ExecutorService executor, boolean awaitsWrites,
                                        HandlerInvoker.PreparedInvocation prepared, Runnable loadAhead) {
            if (currentSegment == null) {
                return supplyAsync(task, executor);
            }
            if (prepared == null) {
                CompletableFuture<T> result = currentStart.completed().handleAsync((ignored, error) -> task.get(), executor);
                CompletableFuture<Boolean> returned = needsLaterBatch ? noOpenResult
                        : awaitsWrites || currentStart.returned() == noOpenResult ? openResult(result)
                        : currentStart.returned().thenCompose(open -> open ? CompletableFuture.completedFuture(true) : openResult(result));
                currentTail = currentTail.with(handlingCompletion(result), returned);
                return result;
            }
            CompletableFuture<?> turn = currentStart.returned();
            if (!turn.isDone()) { turn = CompletableFuture.allOf(turn, CompletableFuture.runAsync(loadAhead, executor)); }
            CompletableFuture<?> visible = prepared.visible().toCompletableFuture();
            currentTail = currentTail.with(visible, visible.handle((ignored, error) -> false));
            return turn.handleAsync((ignored, error) -> task.get(), executor);
        }

        void endMessage() {
            if (currentSegment != null) {
                segmentTails.put(currentSegment, currentTail);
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
            currentTail = null;
        }

        private static CompletableFuture<Boolean> openResult(CompletableFuture<?> invocation) {
            return invocation.handle((result, error) -> result instanceof CompletionStage<?>
                                                        && !(result instanceof CompletableFuture<?> f && f.isDone()));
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
                result = observation.observesDeferredResult() || observation.observesCleanup()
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
        return reportResult(result, h, message, config, null);
    }

    /** Reports a result, possibly on another thread than that of the tracker, which is then stopped by {@code stop}. */
    private CompletionStage<Void> reportResult(Object result, HandlerDescriptor h, DeserializingMessage message,
                                               ConsumerConfiguration config, Registration stop) {
        if (result instanceof CompletionStage<?> s) {
            CompletableFuture<Void> completion = config.awaitAsyncResults() ? new CompletableFuture<>() : null;
            Registration unawaitedFailure = completion != null ? null : stop != null ? stop : unawaitedFailureStop(h, message);
            CompletableFuture<?> resultFuture = s.toCompletableFuture();
            outstandingRequests.add(resultFuture);
            var context = message.captureContext();
            s.whenComplete(context.wrap((r, e) -> {
                CompletionStage<Void> publication;
                try {
                    publication = reportResult(
                            Optional.<Object>ofNullable(e).orElse(r),
                            h, message, config, unawaitedFailure);
                } catch (Throwable t) {
                    finishAsyncResult(
                            resultFuture, completion, unawaitedFailure, h, message, e, t);
                    return;
                }
                publication.whenComplete(
                        context.wrap((ignored, failure) ->
                                             finishAsyncResult(
                                                     resultFuture,
                                                     completion,
                                                     unawaitedFailure,
                                                     h,
                                                     message,
                                                     e,
                                                     failure)));
            }));
            return completion == null ? completedReport : completion;
        } else {
            CompletableFuture<Void> postHandlerCompletion = Invocation.resultPublicationBarrier(message);
            if (postHandlerCompletion.isDone()) {
                boolean barrierRecorded = false;
                try {
                    postHandlerCompletion.join();
                    barrierRecorded = true;
                    CompletionStage<Void> publication = sendResult(result, h, message, config);
                    return resultPublicationCompletion(publication, config);
                } catch (Throwable e) {
                    if (!barrierRecorded) {
                    }
                    CompletionStage<Void> publication =
                            sendResult(unwrapException(e), h, message, config);
                    return resultPublicationCompletion(publication, config);
                }
            }
            CompletableFuture<Void> completion = config.awaitAsyncResults() ? new CompletableFuture<>() : null;
            Registration unawaitedFailure = completion != null ? null : stop != null ? stop : unawaitedFailureStop(h, message);
            Object response = result;
            var context = message.captureContext();
            postHandlerCompletion.whenComplete(context.wrap((ignored, error) -> {
                try {
                    CompletionStage<Void> publication = sendResult(
                            error == null ? response : unwrapException(error), h, message, config);
                    if (completion != null) {
                        publication.whenComplete((published, publicationError) -> {
                            if (publicationError == null) {
                                completion.complete(null);
                            } else {
                                completion.completeExceptionally(unwrapException(publicationError));
                            }
                        });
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

    private static CompletionStage<Void> resultPublicationCompletion(
            CompletionStage<Void> publication, ConsumerConfiguration config) {
        return config.awaitAsyncResults() ? publication : completedReport;
    }

    private void finishAsyncResult(
            CompletableFuture<?> resultFuture,
            CompletableFuture<Void> completion,
            Registration unawaitedFailure,
            HandlerDescriptor h,
            DeserializingMessage message,
            Throwable resultFailure,
            Throwable publicationFailure) {
        try {
            if (resultFailure == null && publicationFailure == null) {
                if (completion != null) {
                    completion.complete(null);
                }
            } else if (completion != null) {
                // The error handler already declined a handler failure: stop at this message like stopTracker does.
                completion.completeExceptionally(resultFailure == null ? publicationFailure
                                                         : unhandledFailure(h.getMethod(), message, resultFailure));
            } else {
                // Nothing awaits this result. An awaited failure stops its tracker through the batch instead.
                unawaitedFailure.cancel();
            }
        } finally {
            outstandingRequests.remove(resultFuture);
        }
    }

    /**
     * Captures how to stop after a failure that no batch awaits: only the tracker that handles the current message.
     * Outside a tracker thread there is no tracker to stop, so tracking as a whole is closed.
     */
    private Registration unawaitedFailureStop(HandlerDescriptor h, DeserializingMessage message) {
        Optional<Registration> tracker = currentTracker();
        if (tracker.isEmpty()) {
            return this::closeOnFailure;
        }
        String consumer = Tracker.current().map(Tracker::getName).orElse(null);
        return () -> {
            log.error("Consumer {} stops this tracker: an asynchronous result of handler {} for message at index {} "
                      + "failed and was not handled.", consumer, h.getMethod(), message.getIndex());
            tracker.get().cancel();
        };
    }

    /** Returns the registration that stops only the tracker running on the calling thread, if any. */
    protected Optional<Registration> currentTracker() {
        return DefaultTracker.currentTracker();
    }

    private static BatchProcessingException unhandledFailure(Object handler, DeserializingMessage message, Throwable failure) {
        Throwable cause = unwrapException(failure);
        return cause instanceof BatchProcessingException batchFailure ? batchFailure
                : new BatchProcessingException(
                        format("Handler %s failed to handle a %s", handler, message), cause, message.getIndex());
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
                if (!config.awaitAsyncResults()) {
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
            if (shutdownTimeout == null) {
                cancelRegistrations(List.of(shutdown,
                        () -> waitForResults(Duration.ofSeconds(2), outstandingRequests), messageHandlerExecutor::shutdown));
            } else {
                // One budget for all consumers of this message type: nobody fetches more work while others finish.
                long start = System.nanoTime();
                long deadline = start + Math.min(shutdownTimeout.toNanos(), Long.MAX_VALUE / 2);
                Map<String, List<DefaultTracker.TrackerRegistration>> consumers = stopFetching();
                DefaultTracker.cancelBefore(deadline, () -> cancelRegistrations(List.of(shutdown,
                        () -> waitForResults(Duration.ofNanos(Math.max(0L, deadline - System.nanoTime())),
                                             outstandingRequests), messageHandlerExecutor::shutdown)));
                logShutdownOutcome(consumers, Duration.ofNanos(System.nanoTime() - start));
            }
            closed.complete(null);
        } catch (RuntimeException | Error e) {
            closed.completeExceptionally(e);
            throw e;
        } finally {
            closingThread = null;
        }
    }

    /** Asks every consumer to fetch no further batch and returns their tracker registrations by consumer name. */
    @Synchronized
    private Map<String, List<DefaultTracker.TrackerRegistration>> stopFetching() {
        Map<String, List<DefaultTracker.TrackerRegistration>> consumers = new LinkedHashMap<>();
        startedTopics.forEach((configuration, topics) -> topics.values().forEach(topic -> {
            if (topic.registration instanceof DefaultTracker.TrackerRegistration trackers) {
                trackers.stopFetching();
                consumers.computeIfAbsent(configuration.getName(), name -> new ArrayList<>()).add(trackers);
            }
        }));
        return consumers;
    }

    private void logShutdownOutcome(Map<String, List<DefaultTracker.TrackerRegistration>> consumers,
                                    Duration elapsed) {
        if (consumers.isEmpty()) {
            return;
        }
        List<String> unfinished = consumers.entrySet().stream()
                .filter(e -> !e.getValue().stream().allMatch(DefaultTracker.TrackerRegistration::hasStopped))
                .map(Map.Entry::getKey).toList();
        if (!unfinished.isEmpty()) {
            log.warn("Stopped {} tracking after {} ms, but {} of {} consumers were still handling a batch when the "
                     + "shutdown timeout of {} ms ended: {}. These batches continue while the application closes. "
                     + "Configure {} to allow more time.", messageType, elapsed.toMillis(), unfinished.size(),
                     consumers.size(), shutdownTimeout.toMillis(), unfinished, SHUTDOWN_TIMEOUT_PROPERTY);
        } else if (elapsed.compareTo(Duration.ofSeconds(1)) >= 0) {
            log.info("Stopped {} tracking: {} consumers finished their running batches in {} ms", messageType,
                     consumers.size(), elapsed.toMillis());
        } else {
            log.debug("Stopped {} tracking: {} consumers finished in {} ms", messageType, consumers.size(),
                      elapsed.toMillis());
        }
    }

    @Synchronized
    private Registration takeShutdownRegistration() {
        return shutdownFunction.getAndSet(Registration.noOp());
    }
}
