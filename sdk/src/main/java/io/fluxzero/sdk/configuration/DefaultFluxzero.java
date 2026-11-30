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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.caching.NoOpCache;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.DefaultMemoization;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.Memoization;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.IdentityProvider;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.DefaultEntityHelper;
import io.fluxzero.sdk.modeling.DefaultHandlerRepository;
import io.fluxzero.sdk.modeling.EntityParameterResolver;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.modeling.ModelCommitHandlerRegistry;
import io.fluxzero.sdk.modeling.ModelConflictResolver;
import io.fluxzero.sdk.persisting.caching.CacheEvictionsLogger;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.persisting.caching.SelectiveCache;
import io.fluxzero.sdk.persisting.eventsourcing.DefaultEventStore;
import io.fluxzero.sdk.persisting.eventsourcing.DefaultSnapshotStore;
import io.fluxzero.sdk.persisting.eventsourcing.EventStore;
import io.fluxzero.sdk.persisting.eventsourcing.SnapshotStore;
import io.fluxzero.sdk.persisting.keyvalue.DefaultKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.KeyValueStore;
import io.fluxzero.sdk.persisting.repository.AggregateRepository;
import io.fluxzero.sdk.persisting.repository.CachingAggregateRepository;
import io.fluxzero.sdk.persisting.repository.DefaultAggregateRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.search.DefaultDocumentStore;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.persisting.search.MaterializedGraphParameterResolver;
import io.fluxzero.sdk.persisting.search.client.InMemorySearchStore;
import io.fluxzero.sdk.persisting.search.client.LocalDocumentHandlerRegistry;
import io.fluxzero.sdk.publishing.*;
import io.fluxzero.sdk.publishing.correlation.ApplicationVersionCorrelationDataProvider;
import io.fluxzero.sdk.publishing.correlation.CorrelatingInterceptor;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.publishing.correlation.DefaultCorrelationDataProvider;
import io.fluxzero.sdk.publishing.correlation.TaskIdCorrelationDataProvider;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.publishing.routing.MessageRoutingInterceptor;
import io.fluxzero.sdk.scheduling.DefaultMessageScheduler;
import io.fluxzero.sdk.scheduling.MessageScheduler;
import io.fluxzero.sdk.scheduling.ScheduledCommandHandler;
import io.fluxzero.sdk.scheduling.SchedulingInterceptor;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.DefaultTracking;
import io.fluxzero.sdk.tracking.Tracking;
import io.fluxzero.sdk.tracking.TrackingException;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.DefaultRepositoryProvider;
import io.fluxzero.sdk.tracking.handling.DefaultResponseMapper;
import io.fluxzero.sdk.tracking.handling.DocumentHandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.tracking.handling.JsonPayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.MessageParameterResolver;
import io.fluxzero.sdk.tracking.handling.MetadataParameterResolver;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.RepositoryProvider;
import io.fluxzero.sdk.tracking.handling.RequestGraphResponseInterceptor;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import io.fluxzero.sdk.tracking.handling.ShutdownHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.TimestampParameterResolver;
import io.fluxzero.sdk.tracking.handling.TriggerParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.AuthenticatingInterceptor;
import io.fluxzero.sdk.tracking.handling.authentication.UserParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.tracking.handling.contentfiltering.ContentFilterInterceptor;
import io.fluxzero.sdk.tracking.handling.errorreporting.ErrorReportingInterceptor;
import io.fluxzero.sdk.tracking.handling.validation.DefaultValidator;
import io.fluxzero.sdk.tracking.handling.validation.ValidatingInterceptor;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.Validator;
import io.fluxzero.sdk.tracking.metrics.HandlerMonitor;
import io.fluxzero.sdk.tracking.metrics.TrackerMonitor;
import io.fluxzero.sdk.tracking.metrics.host.HostMetricsCollector;
import io.fluxzero.sdk.tracking.metrics.host.HostMetricsConfiguration;
import io.fluxzero.sdk.web.DefaultWebRequestGateway;
import io.fluxzero.sdk.web.DefaultWebResponseMapper;
import io.fluxzero.sdk.web.ForwardingWebConsumer;
import io.fluxzero.sdk.web.LocalServerConfig;
import io.fluxzero.sdk.web.WebParamParameterResolver;
import io.fluxzero.sdk.web.WebPayloadParameterResolver;
import io.fluxzero.sdk.web.WebResponseCompressingInterceptor;
import io.fluxzero.sdk.web.WebResponseGateway;
import io.fluxzero.sdk.web.WebResponseMapper;
import io.fluxzero.sdk.web.WebsocketHandlerDecorator;
import io.fluxzero.sdk.web.WebsocketResponseInterceptor;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.CUSTOM;
import static io.fluxzero.common.MessageType.DOCUMENT;
import static io.fluxzero.common.MessageType.ERROR;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.METRICS;
import static io.fluxzero.common.MessageType.NOTIFICATION;
import static io.fluxzero.common.MessageType.QUERY;
import static io.fluxzero.common.MessageType.RESULT;
import static io.fluxzero.common.MessageType.SCHEDULE;
import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.common.MessageType.WEBRESPONSE;
import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.ASYNC;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.DEFAULT;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.SYNC;
import static java.lang.Runtime.getRuntime;
import static java.lang.String.format;
import static java.util.Arrays.stream;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

@Slf4j
@AllArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
@Accessors(fluent = true)
public class DefaultFluxzero implements Fluxzero {

    private final Map<MessageType, ? extends Tracking> trackingSupplier;
    private final Function<String, ? extends GenericGateway> customGatewaySupplier;
    private final CommandGateway commandGateway;
    private final QueryGateway queryGateway;
    private final EventGateway eventGateway;
    private final ResultGateway resultGateway;
    private final ErrorGateway errorGateway;
    private final MetricsGateway metricsGateway;
    private final WebRequestGateway webRequestGateway;
    private final AggregateRepository aggregateRepository;
    private final SnapshotStore snapshotStore;
    private final EventStore eventStore;
    private final KeyValueStore keyValueStore;
    private final DocumentStore documentStore;
    private final MessageScheduler messageScheduler;
    private final UserProvider userProvider;
    private final Cache cache;
    private final Serializer serializer;
    private final CorrelationDataProvider correlationDataProvider;
    private final IdentityProvider identityProvider;
    private final PropertySource propertySource;
    private final DelegatingClock clock;
    private final TaskScheduler taskScheduler;
    private final FluxzeroConfiguration configuration;
    private final Client client;
    private final ThrowingRunnable shutdownHandler;

    private final AtomicBoolean closed = new AtomicBoolean();
    @Getter(AccessLevel.NONE)
    private final AtomicReference<ShutdownCoordinator> shutdownCoordinator = new AtomicReference<>();
    @Getter(AccessLevel.NONE)
    private final AtomicReference<Boolean> shutdownSilently = new AtomicReference<>();
    @Getter(AccessLevel.NONE)
    private final AtomicBoolean cleanupCompleted = new AtomicBoolean();
    @Getter(AccessLevel.NONE)
    private final AtomicReference<Runnable> localHandlerPreparation = new AtomicReference<>(() -> {});
    @Getter(AccessLevel.NONE)
    private final AtomicReference<Runnable> localHandlerTeardown = new AtomicReference<>(() -> {});
    @Getter(AccessLevel.NONE)
    private final AtomicBoolean localHandlersRetired = new AtomicBoolean();
    private final AtomicReference<ModelCommitHandlerRegistry> modelCommitExecutor =
            new AtomicReference<>();
    private final Collection<Runnable> cleanupTasks = new CopyOnWriteArrayList<>();
    @Getter(lazy = true)
    private final ModelRepository modelRepository =
            Objects.requireNonNull(
                            modelCommitExecutor.get(),
                            "Model commit repository is not initialized")
                    .repository();
    @Getter(lazy = true)
    private final Memoization memoization = new DefaultMemoization(clock());

    /**
     * Creates a new builder with the SDK's default component configuration.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public GenericGateway customGateway(String topic) {
        return customGatewaySupplier.apply(topic);
    }

    @Override
    public Tracking tracking(MessageType messageType) {
        return Optional.ofNullable(trackingSupplier.get(messageType)).orElseThrow(
                () -> new TrackingException(FluxzeroErrors.trackingNotSupported(messageType)));
    }

    @Override
    public void withClock(@NonNull Clock clock) {
        this.clock.setDelegate(clock);
    }

    /**
     * Returns the clock currently configured for this Fluxzero instance.
     */
    public Clock clock() {
        return clock;
    }

    @Override
    public CompletableFuture<Void> executeModelCommit(Message update) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return Fluxzero.super.executeModelCommit(update);
        }
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? executor.assertAndApply(update)
                : shutdown.handleLocal(() -> executor.assertAndApply(update), result -> result);
    }

    @Override
    public CompletableFuture<Void> executeModelCommit(
            Message update, String modelId, Class<?> modelType) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return Fluxzero.super.executeModelCommit(update, modelId, modelType);
        }
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? executor.assertAndApply(update, modelId, modelType)
                : shutdown.handleLocal(() -> executor.assertAndApply(update, modelId, modelType), result -> result);
    }

    @Override
    public CompletableFuture<Void> executeModelCommits(List<Message> updates) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return Fluxzero.super.executeModelCommits(updates);
        }
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? executor.assertAndApplyAll(updates)
                : shutdown.handleLocal(() -> executor.assertAndApplyAll(updates), result -> result);
    }

    @Override
    public CompletableFuture<Void> executeStoredModelEvent(Message event) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return Fluxzero.super.executeStoredModelEvent(event);
        }
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? executor.applyStoredEvent(event)
                : shutdown.handleLocal(() -> executor.applyStoredEvent(event), result -> result);
    }

    CompletableFuture<Void> migratePublishedEvent(
            DeserializingMessage event) {
        if (event == null || event.getMessageType() != EVENT || event.getIndex() == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Published-event Model migration requires an indexed EVENT message"));
        }
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException(
                    "Published-event Model migration is not initialized"));
        }
        return executor.migratePublishedEvent(event.toMessage(), event.getIndex());
    }

    Registration registerMigrationTypes(
            Collection<Class<?>> modelTypes) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            throw new UnsupportedOperationException(
                    "Published-event Model migration is not initialized");
        }
        return executor.registerMigrationTypes(modelTypes);
    }

    @Override
    public CompletableFuture<Void> executeModelAssertions(Message update) {
        ModelCommitHandlerRegistry executor = modelCommitExecutor.get();
        if (executor == null) {
            return Fluxzero.super.executeModelAssertions(update);
        }
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? executor.assertLegal(update)
                : shutdown.handleLocal(() -> executor.assertLegal(update), result -> result);
    }

    @Override
    public Registration beforeShutdown(Runnable task) {
        cleanupTasks.add(task);
        return () -> cleanupTasks.remove(task);
    }

    @Override
    public Registration registerHandlers(List<?> handlers) {
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        if (shutdown == null) {
            return Fluxzero.super.registerHandlers(handlers);
        }
        return shutdown.register(() -> apply(fc -> {
            List<Registration> local = new ArrayList<>();
            List<Registration> tracking = new ArrayList<>();
            try {
                for (Object handler : handlers) {
                    local.add(commandGateway.registerHandler(handler));
                    local.add(queryGateway.registerHandler(handler));
                    local.add(eventGateway.registerHandler(handler));
                    local.add(eventStore.registerHandler(handler));
                    local.add(errorGateway.registerHandler(handler));
                    local.add(webRequestGateway.registerHandler(handler));
                    for (String topic : ClientUtils.getTopics(CUSTOM, handler)) {
                        local.add(customGateway(topic).registerHandler(handler));
                    }
                }
                if (messageScheduler instanceof HasLocalHandlers registry) {
                    for (Object handler : handlers) {
                        local.add(registry.registerHandler(handler));
                    }
                }
                for (MessageType type : MessageType.values()) {
                    tracking.add(tracking(type).start(this, handlers));
                }
                return Stream.concat(tracking.stream(), local.stream()).reduce(Registration::merge)
                        .orElseGet(Registration::noOp);
            } catch (RuntimeException | Error failure) {
                List<Registration> created = new ArrayList<>(local);
                created.addAll(tracking);
                for (Registration registration : created.reversed()) {
                    try {
                        registration.cancel();
                    } catch (Throwable cleanupFailure) {
                        if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
                    }
                }
                throw failure;
            }
        }));
    }

    @Override
    public void close(boolean silently) {
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        if (shutdown != null) {
            shutdownSilently.compareAndSet(null, silently);
            var completion = shutdown.shutdown();
            if (!shutdown.isHandling()) {
                completion.toCompletableFuture().join();
            }
            return;
        }
        closeResources(silently);
    }

    /** SDK infrastructure access to this application's explicitly configured shutdown coordinator. */
    public ShutdownCoordinator shutdownCoordinator() {
        return shutdownCoordinator.get();
    }

    @Override
    public CompletionStage<ShutdownOutcome> shutdown() {
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        if (shutdown == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Configure " + FluxzeroBuilder.SHUTDOWN_TIMEOUT_PROPERTY + " before building the application"));
        }
        shutdownSilently.compareAndSet(null, false);
        return shutdown.shutdown();
    }

    @Override
    public ShutdownStatus shutdownStatus() {
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        return shutdown == null ? new ShutdownStatus(!closed.get() && !localHandlersRetired.get()
                ? ShutdownStatus.Phase.ACTIVE
                : cleanupCompleted.get() ? ShutdownStatus.Phase.CLOSED : ShutdownStatus.Phase.CLOSING, 0, 0)
                : shutdown.status();
    }

    /**
     * Drains accepted work before a framework destroys dependent beans, retaining the original total deadline.
     * An external lifecycle owner should await this preparation, destroy its context, then call {@link #close()}.
     * Unlike {@link #shutdown()}, preparation retains resources until final close or budget exhaustion.
     *
     * @return preparation completion; inspect {@link #shutdown()} for the final outcome, including budget exhaustion
     */
    public CompletionStage<Void> prepareShutdown() {
        ShutdownCoordinator shutdown = shutdownCoordinator.get();
        if (shutdown == null) {
            throw new IllegalStateException("Bounded application shutdown is not configured");
        }
        if (shutdown.isHandling()) {
            shutdown.abort(new IllegalStateException(
                    "Cannot synchronously close the Spring context from accepted work; close it through its "
                    + "lifecycle owner outside the accepted request context"));
        }
        return shutdown.prepare();
    }

    /**
     * Framework infrastructure: stops the supplied handler registration with its existing waits, then retires local
     * handler selection before dependent beans are destroyed. This does not add an application drain or stop timeout.
     * Only the lifecycle owner should invoke this operation; ordinary deregistration should cancel its handle directly.
     * All three phases are attempted even if a previous phase throws. The original first failure is propagated
     * unchanged, with later failures suppressed unless suppression was disabled by that failure's implementation.
     *
     * @param registration the owner's complete handler registration, including its tracking stop
     */
    public void prepareHandlerTeardown(Registration registration) {
        runTeardownSteps(localHandlerPreparation.get()::run, registration::cancel, this::retireLocalHandlers);
    }

    private void retireLocalHandlers() {
        localHandlersRetired.set(true);
        localHandlerTeardown.get().run();
    }

    private void closeResources(boolean silently) {
        if (closed.compareAndSet(false, true)) {
            if (!silently) {
                log.info("Initiating controlled shutdown");
            }
            try {
                if (shutdownCoordinator.get() == null) {
                    runTeardownSteps(localHandlerPreparation.get()::run, () -> {
                        ObjectUtils.tryRun(client::prepareShutdown);
                        cleanupTasks.forEach(ObjectUtils::tryRun);
                        taskScheduler.shutdown();
                        shutdownHandler.run();
                    }, this::retireLocalHandlers);
                } else {
                    runShutdownTask(client::prepareShutdown);
                    cleanupTasks.forEach(task -> runShutdownTask(task::run));
                    runShutdownTask(taskScheduler::shutdown);
                    runShutdownTask(shutdownHandler);
                }
            } catch (Exception e) {
                if (shutdownCoordinator.get() != null) {
                    shutdownCoordinator.get().recordFailure(e);
                }
                log.error("Encountered an error during shutdown", e);
            } finally {
                if (Fluxzero.applicationInstance.get() == this) {
                    Fluxzero.applicationInstance.set(null);
                }
                cleanupCompleted.set(true);
            }
            if (!silently) {
                log.info("Completed shutdown");
            }
        }
    }

    private static void visitLocalHandlers(List<HasLocalHandlers> registries, Consumer<HasLocalHandlers> action) {
        runTeardownSteps(registries.stream().map(registry -> (ThrowingRunnable) () -> action.accept(registry))
                                 .toArray(ThrowingRunnable[]::new));
    }

    @SneakyThrows
    private static void runTeardownSteps(ThrowingRunnable... steps) {
        Throwable failure = null;
        for (ThrowingRunnable step : steps) {
            try {
                step.run();
            } catch (Throwable e) {
                if (failure == null) { failure = e; }
                else if (failure != e) { failure.addSuppressed(e); }
            }
        }
        if (failure != null) { throw failure; }
    }

    private void runShutdownTask(ThrowingRunnable task) {
        try {
            task.run();
        } catch (Throwable failure) {
            shutdownCoordinator.get().recordFailure(failure);
        }
    }

    @Getter
    @Accessors(fluent = true)
    public static class Builder implements FluxzeroBuilder {
        private static final String MAX_PUBLICATION_DEPTH_PROPERTY = "fluxzero.maxPublicationDepth";
        private static final int RELATIONSHIPS_CACHE_MAX_SIZE = 100_000;
        private static final LocalDate WEBREQUEST_ASYNC_HANDLING_DEFAULTS_VERSION = LocalDate.of(2026, 6, 20);
        private static final LocalDate MODEL_ROUTING_DEFAULTS_VERSION = LocalDate.of(2026, 9, 10);

        private Serializer serializer = new JacksonSerializer();
        private Serializer snapshotSerializer = serializer;
        private CorrelationDataProvider correlationDataProvider = DefaultCorrelationDataProvider.INSTANCE;
        private DocumentSerializer documentSerializer = (JacksonSerializer) serializer;
        private final Map<String, String> typeAliases = new LinkedHashMap<>();
        private final Map<String, String> packageAliases = new LinkedHashMap<>();

        private final Map<MessageType, ConsumerConfiguration> defaultConsumerConfigurations =
                stream(MessageType.values()).collect(toMap(identity(), this::getDefaultConsumerConfiguration));
        private final Map<MessageType, List<ConsumerConfiguration>> customConsumerConfigurations =
                stream(MessageType.values()).collect(toMap(identity(), messageType -> new ArrayList<>()));
        private Map<MessageType, ConsumerConfiguration> resolvedDefaultConsumerConfigurations;
        private Map<MessageType, List<ConsumerConfiguration>> resolvedCustomConsumerConfigurations;
        private final List<ParameterResolver<? super DeserializingMessage>> registeredParameterResolvers =
                new ArrayList<>();
        private List<ParameterResolver<? super DeserializingMessage>> parameterResolvers = List.of();
        private final Map<MessageType, List<DispatchInterceptor>> registeredDispatchInterceptors = new HashMap<>();
        private final Map<MessageType, List<HandlerDecorator>> registeredHandlerDecorators = new HashMap<>();
        private final Map<MessageType, List<BatchInterceptor>> registeredBatchInterceptors = new HashMap<>();
        private final Map<MessageType, List<DispatchInterceptor>> dispatchInterceptors =
                stream(MessageType.values()).collect(toMap(identity(), messageType -> List.of()));
        private final Map<MessageType, List<HandlerDecorator>> handlerDecorators =
                stream(MessageType.values()).collect(toMap(identity(), messageType -> List.of()));
        private final Map<MessageType, List<BatchInterceptor>> batchInterceptors =
                stream(MessageType.values()).collect(toMap(identity(), messageType -> List.of()));
        private final DelegatingClock clock = new DelegatingClock();
        private Validator validator = ValidationUtils.defaultValidator.getClass() == DefaultValidator.class
                ? new DefaultValidator(clock) : ValidationUtils.defaultValidator;
        private final SchedulingInterceptor schedulingInterceptor = new SchedulingInterceptor();
        private DispatchInterceptor messageRoutingInterceptor;
        private TaskScheduler taskScheduler;
        private ForwardingWebConsumer forwardingWebConsumer;
        private Cache cache;
        private boolean cacheConfigured;
        private Cache modelCache;
        private boolean modelCacheConfigured;
        private Cache relationshipsCache;
        private DocumentStore runtimeDocumentStore;
        private ModelCommitHandlerRegistry modelCommitHandlerRegistry;
        private static final String MODEL_CONFLICT_POLICY_PROPERTY =
                "fluxzero.model.conflictPolicy";
        private static final String MODEL_CONFLICT_MAX_RETRIES_PROPERTY =
                "fluxzero.model.maxConflictRetries";
        private static final String AUTOMATIC_MODEL_HANDLING_PROPERTY =
                "fluxzero.model.automaticHandling";
        private static final String GRAPH_PROJECTION_COMPLETION_PROPERTY =
                "fluxzero.model.graphProjectionCompletion";
        private static final int DEFAULT_MODEL_CONFLICT_RETRIES =
                3;

        private ModelConflictPolicy modelConflictPolicy;
        private ModelConflictResolver modelConflictResolver =
                ModelConflictResolver.retryIfAllowed();
        private Integer maxModelConflictRetries;
        private AutomaticModelHandling automaticModelHandling;
        private GraphProjectionCompletion graphProjectionCompletion;
        private ResponseMapper defaultResponseMapper = new DefaultResponseMapper();
        private WebResponseMapper webResponseMapper = new DefaultWebResponseMapper();
        private boolean disableErrorReporting;
        private boolean disableMessageCorrelation;
        private boolean disablePayloadValidation;
        private boolean disableWebParameterValidation;
        private boolean disableDataProtection;
        private MissingProtectedDataPolicy onMissingProtectedData = MissingProtectedDataPolicy.DEFAULT;
        private boolean disableAutomaticAggregateCaching;
        private boolean disableAutomaticModelCaching;
        private boolean disableScheduledCommandHandler;
        private boolean disableShutdownHook;
        private Duration shutdownTimeout;
        private boolean disableTrackingMetrics;
        private boolean disableCacheEvictionMetrics;
        private boolean disableApplicationLifecycleMetrics;
        private boolean disableWebResponseCompression;
        private boolean disableAdhocDispatchInterceptor;
        private Integer maxPublicationDepth;
        private boolean makeApplicationInstance;
        private boolean disableKeepalive;
        private UserProvider userProvider = UserProvider.defaultUserProvider;
        private IdentityProvider identityProvider = IdentityProvider.defaultIdentityProvider;
        private PropertySource propertySource = DefaultPropertySource.getInstance();
        private ConsumerHandlingMode defaultConsumerHandlingMode = DEFAULT;
        private HostMetricsConfiguration hostMetricsConfiguration;

        @Override
        public Builder replaceSerializer(@NonNull Serializer serializer) {
            if (snapshotSerializer == this.serializer) {
                snapshotSerializer = serializer;
            }
            if (documentSerializer == this.serializer && serializer instanceof DocumentSerializer) {
                documentSerializer = (DocumentSerializer) serializer;
            }
            this.serializer = serializer;
            return this;
        }

        @Override
        public Builder addTypeAlias(@NonNull String oldType, @NonNull String newType) {
            typeAliases.put(oldType, newType);
            return this;
        }

        @Override
        public Builder addPackageAlias(@NonNull String oldPackage, @NonNull String newPackage) {
            packageAliases.put(oldPackage, newPackage);
            return this;
        }

        @Override
        public FluxzeroBuilder replaceCorrelationDataProvider(
                @NonNull UnaryOperator<CorrelationDataProvider> replaceFunction) {
            correlationDataProvider = replaceFunction.apply(correlationDataProvider);
            return this;
        }

        @Override
        public CorrelationDataProvider correlationDataProvider() {
            return TaskIdCorrelationDataProvider.decorate(
                    ApplicationVersionCorrelationDataProvider.decorate(correlationDataProvider, propertySource),
                    propertySource);
        }

        @Override
        public Builder replaceSnapshotSerializer(@NonNull Serializer serializer) {
            this.snapshotSerializer = serializer;
            return this;
        }

        @Override
        public FluxzeroBuilder replaceDocumentSerializer(@NonNull DocumentSerializer documentSerializer) {
            this.documentSerializer = documentSerializer;
            return this;
        }

        @Override
        public FluxzeroBuilder registerUserProvider(UserProvider userProvider) {
            this.userProvider = userProvider;
            return this;
        }

        /**
         * Replaces the validator used by payload validation, web parameter validation, and {@code ValidationUtils}
         * convenience methods executed in this Fluxzero instance's context.
         *
         * @param replaceFunction function that receives the current validator and returns the replacement
         * @return this builder
         */
        @Override
        public FluxzeroBuilder replaceValidator(@NonNull UnaryOperator<Validator> replaceFunction) {
            this.validator = Objects.requireNonNull(replaceFunction.apply(validator));
            return this;
        }

        @Override
        public FluxzeroBuilder replacePropertySource(UnaryOperator<PropertySource> replacer) {
            propertySource = replacer.apply(propertySource);
            resetResolvedConsumerConfigurations();
            return this;
        }

        @Override
        public Builder configureDefaultConsumer(@NonNull MessageType messageType,
                                                @NonNull UnaryOperator<ConsumerConfiguration> updateFunction) {
            ConsumerConfiguration defaultConfiguration = defaultConsumerConfigurations.get(messageType);
            ConsumerConfiguration updatedConfiguration = updateFunction.apply(defaultConfiguration);
            defaultConsumerConfigurations.put(messageType, updatedConfiguration);
            resetResolvedConsumerConfigurations();
            return this;
        }

        @Override
        public FluxzeroBuilder configureDefaultConsumerHandlingMode(@NonNull ConsumerHandlingMode handlingMode) {
            return configureDefaultConsumerHandlingMode(handlingMode, new MessageType[0]);
        }

        @Override
        public FluxzeroBuilder configureDefaultConsumerHandlingMode(
                @NonNull ConsumerHandlingMode handlingMode, MessageType... messageTypes) {
            if (messageTypes == null || messageTypes.length == 0) {
                this.defaultConsumerHandlingMode = handlingMode;
            } else {
                for (MessageType messageType : messageTypes) {
                    Objects.requireNonNull(messageType, "messageType");
                    configureDefaultConsumer(messageType, c -> c.toBuilder().handlingMode(handlingMode).build());
                }
            }
            resetResolvedConsumerConfigurations();
            return this;
        }

        @Override
        public Map<MessageType, ConsumerConfiguration> defaultConsumerConfigurations() {
            return resolvedDefaultConsumerConfigurations == null
                    ? defaultConsumerConfigurations
                    : resolvedDefaultConsumerConfigurations;
        }

        @Override
        public Map<MessageType, List<ConsumerConfiguration>> customConsumerConfigurations() {
            return resolvedCustomConsumerConfigurations == null
                    ? customConsumerConfigurations
                    : resolvedCustomConsumerConfigurations;
        }

        @Override
        public Builder addConsumerConfiguration(@NonNull ConsumerConfiguration configuration,
                                                MessageType... messageTypes) {
            if (messageTypes.length == 0) {
                messageTypes = MessageType.values();
            }
            for (MessageType messageType : messageTypes) {
                List<ConsumerConfiguration> configurations = customConsumerConfigurations.get(messageType);
                if (configurations.stream().map(ConsumerConfiguration::getName)
                        .anyMatch(n -> Objects.equals(n, configuration.getName()))) {
                    throw new IllegalArgumentException(
                            format("Consumer name %s is already in use", configuration.getName()));
                }
                configurations.add(configuration);
            }
            resetResolvedConsumerConfigurations();
            return this;
        }

        private void resetResolvedConsumerConfigurations() {
            resolvedDefaultConsumerConfigurations = null;
            resolvedCustomConsumerConfigurations = null;
        }

        @Override
        public FluxzeroBuilder addBatchInterceptor(BatchInterceptor interceptor, MessageType... forTypes) {
            Arrays.stream(forTypes.length == 0 ? MessageType.values() : forTypes)
                    .forEach(type -> registeredBatchInterceptors.computeIfAbsent(type, t -> new ArrayList<>())
                            .add(interceptor));
            return this;
        }

        @Override
        public Builder addDispatchInterceptor(@NonNull DispatchInterceptor interceptor, MessageType... forTypes) {
            Arrays.stream(forTypes.length == 0 ? MessageType.values() : forTypes)
                    .forEach(type -> registeredDispatchInterceptors.computeIfAbsent(type, t -> new ArrayList<>())
                            .add(interceptor));
            return this;
        }

        @Override
        public Builder addHandlerDecorator(@NonNull HandlerDecorator interceptor, MessageType... forTypes) {
            Arrays.stream(forTypes.length == 0 ? MessageType.values() : forTypes)
                    .forEach(type -> registeredHandlerDecorators.computeIfAbsent(type, t -> new ArrayList<>())
                            .add(interceptor));
            return this;
        }

        private static boolean hasHighPriorityOrder(Object interceptor) {
            return ClientUtils.orderOf(interceptor) < 0;
        }

        private static List<BatchInterceptor> mergeBatchInterceptors(List<BatchInterceptor> customInterceptors,
                                                                     List<BatchInterceptor> internalInterceptors) {
            List<BatchInterceptor> result = new ArrayList<>();
            result.addAll(highPriorityInterceptors(customInterceptors));
            result.addAll(internalInterceptors);
            result.addAll(regularPriorityInterceptors(customInterceptors));
            return List.copyOf(result);
        }

        private static <T> List<T> orderedInterceptors(List<T> interceptors) {
            List<T> result = new ArrayList<>();
            result.addAll(highPriorityInterceptors(interceptors));
            result.addAll(regularPriorityInterceptors(interceptors));
            return List.copyOf(result);
        }

        private static <T> List<T> highPriorityInterceptors(List<T> interceptors) {
            return interceptors.stream().filter(Builder::hasHighPriorityOrder)
                    .sorted(Comparator.comparingInt(ClientUtils::orderOf)).toList();
        }

        private static <T> List<T> regularPriorityInterceptors(List<T> interceptors) {
            return interceptors.stream().filter(interceptor -> !hasHighPriorityOrder(interceptor))
                    .sorted(Comparator.comparingInt(ClientUtils::orderOf)).toList();
        }

        @Override
        public Builder replaceMessageRoutingInterceptor(@NonNull DispatchInterceptor messageRoutingInterceptor) {
            this.messageRoutingInterceptor = messageRoutingInterceptor;
            return this;
        }

        @Override
        public FluxzeroBuilder replaceCache(@NonNull Cache cache) {
            this.cache = cache;
            this.cacheConfigured = true;
            return this;
        }

        @Override
        public FluxzeroBuilder forwardWebRequestsToLocalServer(LocalServerConfig localServerConfig,
                                                               UnaryOperator<ConsumerConfiguration> consumerConfigurator) {
            forwardingWebConsumer =
                    new ForwardingWebConsumer(localServerConfig,
                                              consumerConfigurator.apply(getDefaultConsumerConfiguration(WEBREQUEST)));
            return this;
        }

        @Override
        public FluxzeroBuilder replaceDefaultResponseMapper(ResponseMapper defaultResponseMapper) {
            this.defaultResponseMapper = defaultResponseMapper;
            return this;
        }

        @Override
        public FluxzeroBuilder replaceWebResponseMapper(WebResponseMapper webResponseMapper) {
            this.webResponseMapper = webResponseMapper;
            return this;
        }

        @Override
        public FluxzeroBuilder replaceTaskScheduler(Function<Clock, TaskScheduler> function) {
            this.taskScheduler = function.apply(clock);
            return this;
        }

        /**
         * Returns the configured scheduler, creating the default only when requested or used by a build.
         * Merely configuring a builder or installing a replacement must not start an unused polling thread.
         */
        @Override
        public TaskScheduler taskScheduler() {
            if (taskScheduler == null) {
                taskScheduler = new InMemoryTaskScheduler(
                        "FluxzeroTaskScheduler", clock, newWorkerPool("FluxzeroTaskScheduler-worker", 8));
            }
            return taskScheduler;
        }

        @Override
        public FluxzeroBuilder withAggregateCache(Class<?> aggregateType, Cache cache) {
            this.cache = new SelectiveCache(cache, SelectiveCache.aggregateSelector(aggregateType), initialCache());
            this.cacheConfigured = true;
            return this;
        }

        @Override
        public FluxzeroBuilder withModelCache(@NonNull Cache cache) {
            this.modelCache = cache;
            this.modelCacheConfigured = true;
            this.disableAutomaticModelCaching = false;
            return this;
        }

        @Override
        public FluxzeroBuilder replaceRelationshipsCache(UnaryOperator<Cache> replaceFunction) {
            relationshipsCache = replaceFunction.apply(initialRelationshipsCache());
            return this;
        }

        @Override
        public FluxzeroBuilder configureModelConflictHandling(
                @NonNull ModelConflictPolicy policy,
                @NonNull ModelConflictResolver resolver,
                int maxRetries) {
            if (maxRetries < 0) {
                throw new IllegalArgumentException(
                        "Maximum model conflict retries must not be negative");
            }
            modelConflictPolicy = policy;
            modelConflictResolver = resolver;
            maxModelConflictRetries = maxRetries;
            return this;
        }

        @Override
        public FluxzeroBuilder configureAutomaticModelHandling(
                @NonNull AutomaticModelHandling handling) {
            automaticModelHandling = handling;
            return this;
        }

        @Override
        public FluxzeroBuilder configureGraphProjectionCompletion(
                @NonNull GraphProjectionCompletion completion) {
            graphProjectionCompletion = completion;
            return this;
        }

        @Override
        public Cache cache() {
            return initialCache();
        }

        @Override
        public Cache relationshipsCache() {
            return initialRelationshipsCache();
        }

        @Override
        public FluxzeroBuilder replaceIdentityProvider(UnaryOperator<IdentityProvider> replaceFunction) {
            identityProvider = replaceFunction.apply(identityProvider);
            return this;
        }

        @Override
        public Builder addParameterResolver(
                @NonNull ParameterResolver<? super DeserializingMessage> parameterResolver) {
            registeredParameterResolvers.add(parameterResolver);
            return this;
        }

        @Override
        public FluxzeroBuilder disableErrorReporting() {
            disableErrorReporting = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableShutdownHook() {
            disableShutdownHook = true;
            return this;
        }

        @Override
        public Builder shutdownTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "Shutdown timeout");
            if (timeout.isNegative()) {
                throw new IllegalArgumentException("Shutdown timeout must not be negative");
            }
            timeout.toNanos(); // Reject overflow before allocating application resources.
            this.shutdownTimeout = timeout;
            return this;
        }

        @Override
        public Builder disableMessageCorrelation() {
            disableMessageCorrelation = true;
            return this;
        }

        @Override
        public Builder disablePayloadValidation() {
            disablePayloadValidation = true;
            return this;
        }

        @Override
        public Builder disableWebParameterValidation() {
            disableWebParameterValidation = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableDataProtection() {
            disableDataProtection = true;
            return this;
        }

        @Override
        public FluxzeroBuilder onMissingProtectedData(@NonNull MissingProtectedDataPolicy policy) {
            onMissingProtectedData = policy;
            return this;
        }

        @Override
        public FluxzeroBuilder disableAutomaticAggregateCaching() {
            disableAutomaticAggregateCaching = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableAutomaticModelCaching() {
            disableAutomaticModelCaching = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableAutomaticTracking() {
            return disableAutomaticAggregateCaching()
                    .disableAutomaticModelCaching()
                    .disableScheduledCommandHandler();
        }

        @Override
        public FluxzeroBuilder disableScheduledCommandHandler() {
            disableScheduledCommandHandler = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableTrackingMetrics() {
            disableTrackingMetrics = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableCacheEvictionMetrics() {
            disableCacheEvictionMetrics = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableApplicationLifecycleMetrics() {
            disableApplicationLifecycleMetrics = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableWebResponseCompression() {
            disableWebResponseCompression = true;
            return this;
        }

        @Override
        public FluxzeroBuilder disableAdhocDispatchInterceptor() {
            disableAdhocDispatchInterceptor = true;
            return this;
        }

        @Override
        public FluxzeroBuilder setMaxPublicationDepth(int maxDepth) {
            maxPublicationDepth = maxDepth;
            return this;
        }

        @Override
        public int maxPublicationDepth() {
            return maxPublicationDepth == null
                    ? propertySource.getInteger(
                            MAX_PUBLICATION_DEPTH_PROPERTY, RecursivePublicationGuard.DEFAULT_MAX_DEPTH)
                    : maxPublicationDepth;
        }

        @Override
        public FluxzeroBuilder makeApplicationInstance(boolean makeApplicationInstance) {
            this.makeApplicationInstance = makeApplicationInstance;
            return this;
        }

        @Override
        public FluxzeroBuilder disableKeepalive() {
            this.disableKeepalive = true;
            return this;
        }

        @Override
        public FluxzeroBuilder enableHostMetrics(HostMetricsConfiguration configuration) {
            this.hostMetricsConfiguration = configuration;
            return this;
        }

        @Override
        public Fluxzero build(@NonNull Client client) {
            Duration configuredShutdownTimeout = shutdownTimeout;
            if (configuredShutdownTimeout == null) {
                String configured = propertySource.get(FluxzeroBuilder.SHUTDOWN_TIMEOUT_PROPERTY);
                if (configured != null) {
                    configuredShutdownTimeout = Duration.parse(configured.trim());
                }
            }
            ShutdownCoordinator shutdown = configuredShutdownTimeout == null ? null
                    : new ShutdownCoordinator(configuredShutdownTimeout);
            var deliveryGuarantee = ApplicationProperties.getDefaultDeliveryGuarantee(propertySource);
            PropertySource shutdownProperties = propertySource;
            requestShutdownTimeout(shutdownProperties); // Validate before allocating application resources.
            configureTypeAliases();
            List<ThrowingRunnable> startupResources = shutdown == null ? null : new ArrayList<>();
            AtomicReference<DefaultFluxzero> application = new AtomicReference<>();
            AtomicBoolean clientClosed = new AtomicBoolean();
            Runnable closeClient = () -> {
                if (clientClosed.compareAndSet(false, true)) { client.shutDown(); }
            };
            try {
                return buildApplication(client, shutdown, deliveryGuarantee, shutdownProperties,
                                        startupResources, application, closeClient);
            } catch (RuntimeException | Error failure) {
                if (shutdown != null) {
                    if (application.get() == null) {
                        shutdown.configure(() -> {
                            for (ThrowingRunnable resource : startupResources.reversed()) {
                                try {
                                    resource.run();
                                } catch (Throwable cleanupFailure) {
                                    shutdown.recordFailure(cleanupFailure);
                                }
                            }
                        }, closeClient, () -> {});
                    }
                    shutdown.prepare();
                    shutdown.recordFailure(failure);
                    shutdown.shutdown().toCompletableFuture().join();
                }
                throw failure;
            }
        }

        private Fluxzero buildApplication(Client client, ShutdownCoordinator shutdown, Guarantee deliveryGuarantee,
                                          PropertySource shutdownProperties, List<ThrowingRunnable> startupResources,
                                          AtomicReference<DefaultFluxzero> application, Runnable closeClient) {
            ownStartupResource(startupResources, closeClient::run);
            TaskScheduler taskScheduler = taskScheduler();
            ownStartupResource(startupResources, taskScheduler::shutdown);
            if (client.unwrap() instanceof LocalClient localClient) {
                localClient.setClock(clock);
            }
            Cache configuredCache = resolveCache();
            Cache cache = configuredCache.isEmpty() ? configuredCache : configuredCache.rebuild();
            ownStartupResource(startupResources, cache::close);
            Cache configuredModelCache =
                    disableAutomaticModelCaching
                            ? NoOpCache.INSTANCE
                            : modelCacheConfigured
                                    ? modelCache
                                    : configuredCache;
            Cache modelCache =
                    configuredModelCache.isEmpty()
                            ? configuredModelCache
                            : configuredModelCache
                                    == configuredCache
                                    ? cache
                                    : configuredModelCache.rebuild();
            if (modelCache != cache) {
                ownStartupResource(startupResources, modelCache::close);
            }
            Cache configuredRelationshipsCache = initialRelationshipsCache();
            Cache relationshipsCache = configuredRelationshipsCache.isEmpty()
                    ? configuredRelationshipsCache : configuredRelationshipsCache.rebuild();
            ownStartupResource(startupResources, relationshipsCache::close);
            Map<MessageType, DispatchInterceptor> dispatchChains =
                    Arrays.stream(MessageType.values()).collect(toMap(identity(), m -> DispatchInterceptor.noOp));
            Map<MessageType, HandlerDecorator> handlerChains =
                    Arrays.stream(MessageType.values()).collect(toMap(identity(), m -> HandlerDecorator.noOp));
            ConsumerHandlingMode appDefaultHandlingMode = resolvedAppDefaultConsumerHandlingMode();
            Map<MessageType, ConsumerConfiguration> resolvedDefaultConsumerTemplates =
                    this.defaultConsumerConfigurations.entrySet().stream().collect(toMap(
                            Entry::getKey,
                            e -> resolveDefaultConsumerHandlingMode(e.getKey(), e.getValue(),
                                                                    appDefaultHandlingMode)));
            Map<MessageType, List<ConsumerConfiguration>> customConsumerConfigurations =
                    this.customConsumerConfigurations.entrySet().stream().collect(toMap(
                            Entry::getKey,
                            e -> new ArrayList<>(e.getValue().stream()
                                                         .map(config -> resolveConsumerHandlingMode(
                                                                 config,
                                                                 resolvedDefaultConsumerTemplates.get(e.getKey())
                                                                         .getHandlingMode()))
                                                         .toList())));
            Map<MessageType, List<ConsumerConfiguration>> defaultConsumerConfigurations =
                    resolvedDefaultConsumerTemplates.entrySet().stream().collect(toMap(
                            Entry::getKey,
                            e -> List.of(e.getValue().toBuilder()
                                                  .name(String.format("%s_%s", client.name(), e.getValue().getName()))
                                                  .build())));
            resolvedDefaultConsumerConfigurations = Map.copyOf(resolvedDefaultConsumerTemplates);
            resolvedCustomConsumerConfigurations = customConsumerConfigurations.entrySet().stream().collect(toMap(
                    Entry::getKey, e -> List.copyOf(e.getValue())));
            Map<MessageType, List<BatchInterceptor>> internalBatchInterceptors = new HashMap<>();

            KeyValueStore keyValueStore = new DefaultKeyValueStore(client, serializer).withDefaultGuarantee(deliveryGuarantee);

            //enable message routing
            boolean automaticModelRouting = configuredAutomaticModelRouting();
            AtomicReference<ModelCommitHandlerRegistry> routingModels = new AtomicReference<>();
            DispatchInterceptor routingInterceptor = messageRoutingInterceptor == null
                    ? new MessageRoutingInterceptor(automaticModelRouting ? message -> {
                        ModelCommitHandlerRegistry registry = routingModels.get();
                        return registry == null ? null : registry.routingTarget(message);
                    } : null) : messageRoutingInterceptor;
            Arrays.stream(MessageType.values()).forEach(
                    type -> dispatchChains.computeIfPresent(type,
                                                                  (t, i) -> i.andThen(routingInterceptor)));

            //enable authentication
            if (userProvider != null) {
                AuthenticatingInterceptor interceptor = new AuthenticatingInterceptor(userProvider);
                Stream.of(CUSTOM, COMMAND, QUERY, SCHEDULE, WEBREQUEST).forEach(type -> {
                    dispatchChains.computeIfPresent(type, (t, i) -> i.andThen(interceptor));
                    handlerChains.computeIfPresent(type, (t, i) -> i.andThen(interceptor));
                });
            }

            UnaryOperator<DeserializingMessage> modelReplayRestoration = UnaryOperator.identity();
            UnaryOperator<DeserializingMessage> scheduleParentRestoration = ignored -> {
                throw new IllegalStateException("Protected schedule parent restoration is not configured");
            };
            //enable data protection
            if (!disableDataProtection) {
                DataProtectionInterceptor interceptor = new DataProtectionInterceptor(
                        keyValueStore, serializer, onMissingProtectedData(), !disableTrackingMetrics);
                modelReplayRestoration = interceptor::restoreForReplay;
                scheduleParentRestoration = interceptor::restoreScheduleParents;
                Stream.of(CUSTOM, COMMAND, EVENT, QUERY, RESULT, SCHEDULE).forEach(type -> {
                    dispatchChains.computeIfPresent(type, (t, i) -> i.andThen(interceptor));
                    handlerChains.computeIfPresent(type, (t, i) -> i.andThen(interceptor));
                });
            }

            //enable content filtering
            {
                ContentFilterInterceptor interceptor = new ContentFilterInterceptor(serializer);
                EnumSet.allOf(MessageType.class).stream().filter(MessageType::isRequest).forEach(
                        type -> handlerChains.computeIfPresent(type, (t, i) -> i.andThen(interceptor)));
            }

            // Convert typed Graph handler results only after graph-aware content filtering.
            {
                RequestGraphResponseInterceptor interceptor = new RequestGraphResponseInterceptor(serializer);
                EnumSet.allOf(MessageType.class).stream().filter(MessageType::isRequest).forEach(
                        type -> handlerChains.computeIfPresent(type, (t, i) -> interceptor.andThen(i)));
            }

            //enable message correlation
            if (!disableMessageCorrelation) {
                CorrelatingInterceptor correlatingInterceptor = new CorrelatingInterceptor();
                Arrays.stream(MessageType.values()).forEach(
                        type -> dispatchChains.compute(type, (t, i) -> correlatingInterceptor.andThen(i)));
            }

            //enable request validation before handling
            if (!disablePayloadValidation) {
                ValidatingInterceptor interceptor = new ValidatingInterceptor(validator);
                Stream.of(CUSTOM, COMMAND, QUERY).forEach(type -> handlerChains.computeIfPresent(
                        type, (t, i) -> i.andThen(interceptor)));
                handlerChains.computeIfPresent(WEBREQUEST,
                                               (t, i) -> i.andThen(new ValidatingInterceptor(validator, false)));
            }

            //enable scheduling interceptor
            dispatchChains.computeIfPresent(SCHEDULE, (t, i) -> i.andThen(schedulingInterceptor));
            handlerChains.computeIfPresent(SCHEDULE, (t, i) -> i.andThen(schedulingInterceptor));

            //collect metrics about consumers and handlers
            if (!disableTrackingMetrics) {
                BatchInterceptor batchInterceptor = new TrackerMonitor();
                HandlerMonitor handlerMonitor = new HandlerMonitor();
                EnumSet.complementOf(EnumSet.of(METRICS)).forEach(type -> {
                    internalBatchInterceptors.computeIfAbsent(type, t -> new ArrayList<>()).add(batchInterceptor);
                    handlerChains.compute(type, (t, i) -> handlerMonitor.andThen(i));
                });
            }

            //add customer interceptors
            Arrays.stream(MessageType.values()).forEach(messageType -> {
                List<DispatchInterceptor> orderedDispatchInterceptors = orderedInterceptors(Stream.concat(
                        registeredDispatchInterceptors.getOrDefault(messageType, List.of()).stream(),
                        DispatchInterceptor.defaultInterceptors.stream()).collect(toList()));
                this.dispatchInterceptors.put(messageType, orderedDispatchInterceptors);
                regularPriorityInterceptors(orderedDispatchInterceptors).forEach(
                        interceptor -> dispatchChains.computeIfPresent(messageType,
                                                                             (t, i) -> i.andThen(interceptor)));
                highPriorityInterceptors(orderedDispatchInterceptors).forEach(
                        interceptor -> dispatchChains.computeIfPresent(messageType,
                                                                             (t, i) -> interceptor.andThen(i)));

                List<HandlerDecorator> orderedHandlerDecorators = orderedInterceptors(Stream.concat(
                        registeredHandlerDecorators.getOrDefault(messageType, List.of()).stream(),
                        HandlerInterceptor.defaultInterceptors.stream().map(i -> (HandlerDecorator) i))
                        .collect(toList()));
                this.handlerDecorators.put(messageType, orderedHandlerDecorators);
                regularPriorityInterceptors(orderedHandlerDecorators).forEach(
                        interceptor -> handlerChains.computeIfPresent(messageType,
                                                                          (t, i) -> i.andThen(interceptor)));
                highPriorityInterceptors(orderedHandlerDecorators).forEach(
                        interceptor -> handlerChains.computeIfPresent(messageType,
                                                                          (t, i) -> interceptor.andThen(i)));

                this.batchInterceptors.put(messageType, mergeBatchInterceptors(
                        Stream.concat(registeredBatchInterceptors.getOrDefault(messageType, List.of()).stream(),
                                      BatchInterceptor.defaultInterceptors.stream()).collect(toList()),
                        internalBatchInterceptors.getOrDefault(messageType, List.of())));
            });

            //add websocket dispatch interceptor
            dispatchChains.computeIfPresent(WEBRESPONSE, (t, i) -> new WebsocketResponseInterceptor().andThen(i));

            //add document handler decorator
            AtomicReference<DocumentStore> documentStore = new AtomicReference<>();
            Supplier<DocumentStore> documentStoreSupplier = documentStore::get;
            handlerChains.computeIfPresent(
                    DOCUMENT, (t, i) -> new DocumentHandlerDecorator(
                            documentStoreSupplier,
                            migration -> client.getSearchClient().rewriteModelGraphDocument(
                                    migration.replacement(), migration.expectedManifest(), Guarantee.STORED),
                            message -> client.forNamespace(ClientUtils.getConsumerNamespace(message)).getSearchClient())
                            .andThen(i));

            if (!disableWebResponseCompression) {
                dispatchChains.computeIfPresent(
                        WEBRESPONSE, (t, i) -> new WebResponseCompressingInterceptor().andThen(i));
            }

            if (!disableAdhocDispatchInterceptor) {
                AdhocDispatchInterceptor adhocInterceptor = new AdhocDispatchInterceptor();
                EnumSet.allOf(MessageType.class).forEach(
                        messageType -> dispatchChains.computeIfPresent(messageType,
                                                                             (t, i) -> adhocInterceptor.andThen(i)));
            }

            DispatchInterceptor deferredCommandDispatchInterceptor = dispatchChains.get(COMMAND);
            int resolvedMaxPublicationDepth = maxPublicationDepth();
            if (resolvedMaxPublicationDepth >= 0) {
                RecursivePublicationGuard recursivePublicationGuard =
                        new RecursivePublicationGuard(resolvedMaxPublicationDepth);
                deferredCommandDispatchInterceptor = deferredCommandDispatchInterceptor.andThen(
                        (message, messageType, topic) -> message.addMetadata(
                                RecursivePublicationGuard.PUBLICATION_DEPTH_METADATA_KEY, "0"));
                Stream.of(COMMAND, EVENT, QUERY, WEBREQUEST, CUSTOM).forEach(
                        messageType -> dispatchChains.computeIfPresent(
                                messageType, (t, i) -> i.andThen(recursivePublicationGuard)));
                dispatchChains.computeIfPresent(SCHEDULE, (t, i) -> i.andThen(recursivePublicationGuard));
            }

            /*
                Create components
             */

            AtomicReference<ModelRepository> graphRepository =
                    new AtomicReference<>();

            ResultGateway webResponseGateway = new WebResponseGateway(
                    client, serializer, dispatchChains.get(WEBRESPONSE), webResponseMapper)
                    .withDefaultGuarantee(deliveryGuarantee);

            //add websocket request handler decorator
            var websocketHandlerDecorator =
                    new WebsocketHandlerDecorator(webResponseGateway, serializer, taskScheduler);
            handlerChains.computeIfPresent(WEBREQUEST, (t, i) -> websocketHandlerDecorator.lifecycleDecorator()
                    .andThen(i).andThen(websocketHandlerDecorator.handshakeDecorator()));

            List<ParameterResolver<? super DeserializingMessage>> parameterResolvers =
                    new ArrayList<>(registeredParameterResolvers);
            if (userProvider != null) {
                parameterResolvers.add(new UserParameterResolver(userProvider));
            }
            parameterResolvers.addAll(List.of(new TriggerParameterResolver(client, serializer),
                                              new MessageParameterResolver(),
                                              new MetadataParameterResolver(),
                                              websocketHandlerDecorator,
                                              new WebParamParameterResolver(),
                                              new TimestampParameterResolver(),
                                              new WebPayloadParameterResolver(
                                                      !disablePayloadValidation, userProvider != null),
                                              new MaterializedGraphParameterResolver(
                                                      documentSerializer,
                                                      graphRepository::get,
                                                      () -> modelCommitHandlerRegistry == null
                                                              ? List.of()
                                                              : modelCommitHandlerRegistry.knownModelTypes()),
                                              new PayloadParameterResolver(),
                                              new JsonPayloadParameterResolver(),
                                              new EntityParameterResolver()));
            final List<ParameterResolver<? super DeserializingMessage>> runtimeParameterResolvers =
                    this.parameterResolvers = List.copyOf(parameterResolvers);

            var repositorySupplier = new DefaultRepositoryProvider();
            var handlerRepositorySupplier = DefaultHandlerRepository.handlerRepositorySupplier(documentStoreSupplier,
                                                                                               documentSerializer);

            List<HasLocalHandlers> localRegistries = new CopyOnWriteArrayList<>();
            AtomicBoolean preparingLocalHandlers = new AtomicBoolean();
            AtomicBoolean retiringLocalHandlers = new AtomicBoolean();
            Consumer<HasLocalHandlers> registerLocalRegistry = registry -> {
                localRegistries.add(registry);
                if (preparingLocalHandlers.get()) {
                    registry.prepareLocalHandlerTeardown();
                }
                if (retiringLocalHandlers.get()) {
                    registry.retireLocalHandlers();
                }
            };
            UnaryOperator<HandlerRegistry> configureLocalLifecycle = registry -> {
                registerLocalRegistry.accept(registry);
                return shutdown == null ? registry : new ShutdownHandlerRegistry(registry, shutdown);
            };
            documentStore.set(new DefaultDocumentStore(
                    client, documentSerializer,
                    client.getSearchClient() instanceof InMemorySearchStore
                            ? new LocalDocumentHandlerRegistry(client, configureLocalLifecycle.apply(localHandlerRegistry(
                            DOCUMENT, handlerChains, runtimeParameterResolvers, dispatchChains,
                            handlerRepositorySupplier,
                            repositorySupplier)), dispatchChains.get(DOCUMENT), serializer)
                            : HandlerRegistry.noOp(),
                    propertySource.get(ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY))
                    .withDefaultGuarantee(deliveryGuarantee));
            runtimeDocumentStore = documentStore.get();

            //event sourcing
            boolean assertCurrentDefault = ApplicationProperties.assertCurrent(propertySource);
            var entityMatcher = new DefaultEntityHelper(runtimeParameterResolvers, disablePayloadValidation,
                                                       assertCurrentDefault);
            EventStore eventStore = new DefaultEventStore(client, serializer, dispatchChains.get(EVENT),
                                                          configureLocalLifecycle.apply(localHandlerRegistry(EVENT, handlerChains,
                                                                               runtimeParameterResolvers,
                                                                               dispatchChains,
                                                                               handlerRepositorySupplier,
                                                                               repositorySupplier)));
            var snapshotStore = new DefaultSnapshotStore(documentStore.get(), snapshotSerializer, eventStore);

            AggregateRepository aggregateRepository = new DefaultAggregateRepository(
                    client, eventStore, snapshotStore, cache,
                    relationshipsCache, documentStore.get(),
                    serializer, dispatchChains.get(EVENT), entityMatcher);

            if (!disableAutomaticAggregateCaching) {
                aggregateRepository = new CachingAggregateRepository(
                        aggregateRepository, client, cache, relationshipsCache, this.serializer);
            }

            DefaultModelRepository commandModelRepository =
                    new DefaultModelRepository(
                            client, runtimeDocumentStore, serializer,
                            new DefaultEntityHelper(
                                    runtimeParameterResolvers, disablePayloadValidation, assertCurrentDefault),
                            snapshotSerializer, modelCache,
                            runtimeParameterResolvers,
                            propertySource.get(ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY), assertCurrentDefault,
                            ApplicationProperties.modelAliasTargets(propertySource));
            commandModelRepository.configureReplayRestoration(modelReplayRestoration);
            commandModelRepository.configureGraphStrict(ApplicationProperties.graphStrict(propertySource));
            graphRepository.set(commandModelRepository);
            modelCommitHandlerRegistry = new ModelCommitHandlerRegistry(
                    commandModelRepository, client.getEventStoreClient(),
                    serializer, snapshotSerializer,
                    documentSerializer,
                    dispatchChains.get(COMMAND), dispatchChains.get(EVENT), client.id(),
                    runtimeParameterResolvers, handlerChains.get(COMMAND),
                    configuredModelConflictPolicy(),
                    modelConflictResolver,
                    configuredMaxModelConflictRetries(),
                    configuredAutomaticModelHandling(),
                    configuredGraphProjectionCompletion());
            ownStartupResource(startupResources, modelCommitHandlerRegistry::close);
            commandModelRepository.configureModelTypes(
                    modelCommitHandlerRegistry::knownModelTypes);
            commandModelRepository.configureAutomaticModelRouting(automaticModelRouting);
            commandModelRepository.configureGraphProjectionCompletion(configuredGraphProjectionCompletion());
            routingModels.set(modelCommitHandlerRegistry);
            if (runtimeDocumentStore instanceof DefaultDocumentStore defaultDocumentStore) {
                defaultDocumentStore.withCollectionValues(ApplicationProperties.collectionValues(propertySource));
                defaultDocumentStore.configureModelGraphSupport(
                        commandModelRepository,
                        modelCommitHandlerRegistry::knownModelTypes);
            }

            //create gateways
            UnaryOperator<GenericGateway> configureDelivery = gateway -> {
                registerLocalRegistry.accept(gateway);
                if (gateway instanceof DefaultGenericGateway defaultGateway) {
                    defaultGateway.withDefaultGuarantee(deliveryGuarantee);
                    return shutdown == null ? defaultGateway : defaultGateway.withShutdownCoordinator(shutdown);
                } else if (shutdown != null) {
                    throw new IllegalStateException("Custom gateways must support bounded application shutdown");
                }
                return gateway;
            };
            RequestHandler defaultRequestHandler = new DefaultRequestHandler(client, RESULT)
                    .withShutdownTimeout(() -> requestShutdownTimeout(shutdownProperties));
            ownStartupResource(startupResources, defaultRequestHandler::close);

            //enable error reporter as the outermost handler interceptor
            ErrorGateway errorGateway =
                    new DefaultErrorGateway(configureDelivery.apply(createRequestGateway(
                            client, ERROR, null, defaultRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, defaultResponseMapper)));
            if (!disableErrorReporting) {
                ErrorReportingInterceptor interceptor = new ErrorReportingInterceptor(errorGateway);
                Arrays.stream(MessageType.values())
                        .forEach(type -> handlerChains.compute(type, (t, i) -> interceptor.andThen(i)));
            }

            ResultGateway resultGateway = new DefaultResultGateway(
                    client, serializer, dispatchChains.get(RESULT),
                    defaultResponseMapper).withDefaultGuarantee(deliveryGuarantee);

            CommandGateway commandGateway =
                    new DefaultCommandGateway(configureDelivery.apply(createRequestGateway(
                            client, COMMAND, null, defaultRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, defaultResponseMapper)));
            QueryGateway queryGateway =
                    new DefaultQueryGateway(configureDelivery.apply(createRequestGateway(
                            client, QUERY, null, defaultRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, defaultResponseMapper)));
            EventGateway eventGateway =
                    new DefaultEventGateway(configureDelivery.apply(createRequestGateway(
                            client, EVENT, null, defaultRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, defaultResponseMapper)));

            MetricsGateway metricsGateway =
                    new DefaultMetricsGateway(configureDelivery.apply(createRequestGateway(
                            client, METRICS, null, defaultRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, defaultResponseMapper)));

            RequestHandler webRequestHandler = new DefaultRequestHandler(client, WEBRESPONSE)
                    .withShutdownTimeout(() -> requestShutdownTimeout(shutdownProperties));
            ownStartupResource(startupResources, webRequestHandler::close);
            DefaultWebRequestGateway defaultWebRequestGateway =
                    new DefaultWebRequestGateway(configureDelivery.apply(createRequestGateway(
                            client, WEBREQUEST, null, webRequestHandler,
                            dispatchChains, handlerChains,
                            runtimeParameterResolvers, handlerRepositorySupplier,
                            repositorySupplier, webResponseMapper)), serializer,
                                                 propertySource,
                                                 clientMetricsEnabled(client) ? metricsGateway : null);
            WebRequestGateway webRequestGateway = shutdown == null ? defaultWebRequestGateway
                    : defaultWebRequestGateway.withShutdownCoordinator(shutdown);
            Function<String, GenericGateway> customGateways = memoize(topic -> configureDelivery.apply(createRequestGateway(
                    client, CUSTOM, topic, defaultRequestHandler, dispatchChains, handlerChains,
                    runtimeParameterResolvers, handlerRepositorySupplier, repositorySupplier, defaultResponseMapper)));


            //tracking
            Map<MessageType, Tracking> trackingMap = stream(MessageType.values())
                    .collect(toMap(identity(), m -> {
                        DefaultHandlerFactory handlerFactory =
                                new DefaultHandlerFactory(
                                        m, handlerChains.get(
                                                m == NOTIFICATION ? EVENT : m),
                                        runtimeParameterResolvers,
                                        methodInvocationValidator(m),
                                        handlerRepositorySupplier,
                                        repositorySupplier,
                                        !disableTrackingMetrics,
                                        this.serializer);
                        if (m == COMMAND) {
                            handlerFactory.withFallback(
                                    modelCommitHandlerRegistry);
                        }
                        if (m == WEBREQUEST) {
                            handlerFactory.withModelGraphTypes(
                                    modelCommitHandlerRegistry::knownModelTypes);
                        }
                        return new DefaultTracking(
                                m,
                                m == WEBREQUEST
                                        ? webResponseGateway : resultGateway,
                                customConsumerConfigurations.get(m),
                                defaultConsumerConfigurations.get(m),
                                this.serializer, handlerFactory,
                                m == SCHEDULE
                                        ? (target, configuration) ->
                                                schedulingInterceptor
                                                        .initializePeriodicSchedules(
                                                                target,
                                                                configuration
                                                                        .getNamespace())
                                        : (target, configuration) -> {
                                        });
                    }));

            //misc
            MessageScheduler messageScheduler = new DefaultMessageScheduler(client,
                                                                            serializer,
                                                                            dispatchChains.get(SCHEDULE),
                                                                            deferredCommandDispatchInterceptor,
                                                                            scheduleParentRestoration,
                                                                            taskScheduler,
                                                                            configureLocalLifecycle.apply(localHandlerRegistry(SCHEDULE,
                                                                                                 handlerChains,
                                                                                                 runtimeParameterResolvers,
                                                                                                 dispatchChains,
                                                                                                 handlerRepositorySupplier,
                                                                                                 repositorySupplier)))
                    .withDefaultGuarantee(deliveryGuarantee)
                    .withShutdownCoordinator(shutdown);

            if (!disableCacheEvictionMetrics) {
                new CacheEvictionsLogger(metricsGateway).register(cache);
                if (modelCache != cache && modelCache != NoOpCache.INSTANCE) {
                    new CacheEvictionsLogger(metricsGateway).register(modelCache);
                }
            }

            ThrowingRunnable shutdownHandler = () -> {
                if (shutdown != null) {
                    closeShutdownResources(shutdown, trackingMap.values().stream()
                            .map(t -> (ThrowingRunnable) t::close).toList());
                    closeShutdownResources(shutdown, List.of(modelCommitHandlerRegistry::close));
                    closeShutdownResources(shutdown, List.of(commandGateway::close, queryGateway::close,
                                                            webRequestGateway::close));
                    List<ThrowingRunnable> resources = new ArrayList<>();
                    if (forwardingWebConsumer != null) {
                        resources.add(forwardingWebConsumer::close);
                    }
                    resources.add(defaultRequestHandler::close);
                    resources.add(webRequestHandler::close);
                    if (resultGateway instanceof AutoCloseable closeable) {
                        resources.add(closeable::close);
                    }
                    resources.add(cache::close);
                    if (modelCache != cache) {
                        resources.add(modelCache::close);
                    }
                    resources.add(relationshipsCache::close);
                    closeShutdownResources(shutdown, resources);
                    closeShutdownResources(shutdown, List.of(closeClient::run));
                    return;
                }
                try (var shutdownPool = newWorkerPool("fluxzero-shutdown-pool", 8)) {
                    runTeardownSteps(() -> {
                        Optional.ofNullable(forwardingWebConsumer).ifPresent(ForwardingWebConsumer::close);
                        shutdownPool.invokeAll(
                                trackingMap.values().stream()
                                        .map(t -> (Callable<?>) () -> {
                                            t.close();
                                            return null;
                                        }).collect(toList()));
                        modelCommitHandlerRegistry.close();
                        shutdownPool.invokeAll(
                                Stream.<Runnable>of(commandGateway::close, queryGateway::close, webRequestGateway::close)
                                        .map(t -> (Callable<?>) () -> {
                                            t.run();
                                            return null;
                                        }).collect(toList()));
                        defaultRequestHandler.close();
                        webRequestHandler.close();
                    }, () -> {
                        retiringLocalHandlers.set(true);
                        visitLocalHandlers(localRegistries, HasLocalHandlers::retireLocalHandlers);
                    }, () -> {
                        if (resultGateway instanceof AutoCloseable closeable) {
                            closeable.close();
                        }
                        cache.close();
                        if (modelCache != cache) {
                            modelCache.close();
                        }
                        relationshipsCache.close();
                        client.shutDown();
                    });
                }
            };

            //and finally...
            CorrelationDataProvider resolvedCorrelationDataProvider = correlationDataProvider();
            Fluxzero fluxzero =
                    doBuild(trackingMap, customGateways, commandGateway, queryGateway, eventGateway,
                            resultGateway, errorGateway, metricsGateway, webRequestGateway,
                            aggregateRepository, snapshotStore,
                            eventStore, keyValueStore, documentStore.get(), messageScheduler, userProvider,
                            cache, serializer, resolvedCorrelationDataProvider, identityProvider,
                            propertySource instanceof DecryptingPropertySource dps
                                    ? dps : new DecryptingPropertySource(propertySource),
                            clock, taskScheduler, client, shutdownHandler);

            commandModelRepository.configureOwningApplication(fluxzero);
            if (fluxzero instanceof DefaultFluxzero defaultFluxzero) {
                defaultFluxzero.modelCommitExecutor.set(modelCommitHandlerRegistry);
                defaultFluxzero.shutdownCoordinator.set(shutdown);
                defaultFluxzero.localHandlerPreparation.set(() -> {
                    preparingLocalHandlers.set(true);
                    visitLocalHandlers(localRegistries, HasLocalHandlers::prepareLocalHandlerTeardown);
                });
                defaultFluxzero.localHandlerTeardown.set(() -> {
                    retiringLocalHandlers.set(true);
                    visitLocalHandlers(localRegistries, HasLocalHandlers::retireLocalHandlers);
                });
                if (shutdown != null) {
                    shutdown.configure(() -> defaultFluxzero.closeResources(
                            Boolean.TRUE.equals(defaultFluxzero.shutdownSilently.get())), closeClient,
                                       () -> trackingMap.values().forEach(t -> {
                                           if (t instanceof DefaultTracking tracking) {
                                               tracking.failIncompleteBodies();
                                           }
                                       }));
                    application.set(defaultFluxzero);
                    trackingMap.values().forEach(t -> {
                        if (t instanceof DefaultTracking tracking) {
                            tracking.withShutdownCoordinator(shutdown);
                        } else {
                            throw new IllegalStateException("Custom tracking must support bounded application shutdown");
                        }
                    });
                }
            } else if (shutdown != null) {
                throw new IllegalStateException("Custom Fluxzero must support bounded application shutdown");
            }

            if (makeApplicationInstance) {
                Fluxzero.applicationInstance.set(fluxzero);
            }

            Optional.ofNullable(forwardingWebConsumer).ifPresent(c -> c.start(fluxzero));

            if (!disableScheduledCommandHandler) {
                fluxzero.registerHandlers(new ScheduledCommandHandler());
            }

            //start host metrics collection if enabled
            if (hostMetricsConfiguration != null) {
                new HostMetricsCollector(hostMetricsConfiguration, fluxzero).start();
            }

            //perform a controlled shutdown when the vm exits
            if (!disableShutdownHook) {
                getRuntime().addShutdownHook(Thread.ofPlatform().name("fluxzero-shutdown").unstarted(fluxzero::close));
            }

            if (!disableKeepalive) {
                var thread = Thread.ofPlatform().daemon(false).name("fluxzero-keepalive")
                        .start(() -> {
                            try {
                                Thread.sleep(Long.MAX_VALUE);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
                fluxzero.beforeShutdown(thread::interrupt);
            }

            if (!disableApplicationLifecycleMetrics && clientMetricsEnabled(client)) {
                ApplicationLifecycleMetrics lifecycleMetrics =
                        new ApplicationLifecycleMetrics(metricsGateway, client, clock);
                fluxzero.beforeShutdown(lifecycleMetrics::stop);
                lifecycleMetrics.start();
            }

            return fluxzero;
        }

        private static void closeShutdownResources(ShutdownCoordinator shutdown, List<ThrowingRunnable> resources)
                throws InterruptedException {
            try (var pool = newWorkerPool("fluxzero-shutdown-pool", 8)) {
                pool.invokeAll(resources.stream().map(task -> (Callable<Void>) () -> {
                    try {
                        shutdown.runCleanup(() -> {
                            try { task.run(); } catch (Throwable failure) { shutdown.recordFailure(failure); }
                        });
                    } catch (Throwable failure) {
                        shutdown.recordFailure(failure);
                    }
                    return null;
                }).toList());
            }
        }

        private static void ownStartupResource(List<ThrowingRunnable> resources, ThrowingRunnable cleanup) {
            if (resources != null) {
                resources.add(cleanup);
            }
        }

        private void configureTypeAliases() {
            ConfiguredTypeAliases propertyAliases = ConfiguredTypeAliases.parse(
                    propertySource.get(FluxzeroBuilder.TYPE_ALIASES_PROPERTY));
            Map<String, String> resolvedTypeAliases = new LinkedHashMap<>(propertyAliases.typeAliases());
            resolvedTypeAliases.putAll(typeAliases);
            Map<String, String> resolvedPackageAliases = new LinkedHashMap<>(propertyAliases.packageAliases());
            resolvedPackageAliases.putAll(packageAliases);

            configureTypeAliases(serializer, resolvedTypeAliases, resolvedPackageAliases);
            if (snapshotSerializer != serializer) {
                configureTypeAliases(snapshotSerializer, resolvedTypeAliases, resolvedPackageAliases);
            }
            if (documentSerializer instanceof Serializer documentDataSerializer
                && documentDataSerializer != serializer && documentDataSerializer != snapshotSerializer) {
                configureTypeAliases(documentDataSerializer, resolvedTypeAliases, resolvedPackageAliases);
            }
        }

        private static void configureTypeAliases(Serializer serializer, Map<String, String> typeAliases,
                                                 Map<String, String> packageAliases) {
            typeAliases.forEach(serializer::registerTypeAlias);
            packageAliases.forEach(serializer::registerPackageAlias);
        }

        private record ConfiguredTypeAliases(Map<String, String> typeAliases, Map<String, String> packageAliases) {
            static ConfiguredTypeAliases parse(String value) {
                if (value == null || value.isBlank()) {
                    return new ConfiguredTypeAliases(Map.of(), Map.of());
                }
                Map<String, String> typeAliases = new LinkedHashMap<>();
                Map<String, String> packageAliases = new LinkedHashMap<>();
                for (String entry : splitEntries(value)) {
                    if (entry.isBlank()) {
                        continue;
                    }
                    int separator = entry.indexOf('=');
                    if (separator <= 0 || separator != entry.lastIndexOf('=') || separator == entry.length() - 1) {
                        throw invalidTypeAlias(entry);
                    }
                    String source = entry.substring(0, separator).strip();
                    String target = entry.substring(separator + 1).strip();
                    boolean sourcePackage = source.endsWith(".*");
                    boolean targetPackage = target.endsWith(".*");
                    if (sourcePackage != targetPackage || source.indexOf('*') != (sourcePackage ? source.length() - 1 : -1)
                        || target.indexOf('*') != (targetPackage ? target.length() - 1 : -1)) {
                        throw invalidTypeAlias(entry);
                    }
                    if (sourcePackage) {
                        putAlias(packageAliases, source.substring(0, source.length() - 2),
                                 target.substring(0, target.length() - 2), entry);
                    } else {
                        putAlias(typeAliases, source, target, entry);
                    }
                }
                return new ConfiguredTypeAliases(typeAliases, packageAliases);
            }

            private static List<String> splitEntries(String value) {
                List<String> result = new ArrayList<>();
                int start = 0;
                int genericDepth = 0;
                for (int i = 0; i < value.length(); i++) {
                    char current = value.charAt(i);
                    if (current == '<') {
                        genericDepth++;
                    } else if (current == '>') {
                        genericDepth--;
                    } else if (genericDepth == 0 && (current == ',' || current == ';' || current == '\n')) {
                        result.add(value.substring(start, i));
                        start = i + 1;
                    }
                }
                result.add(value.substring(start));
                return result;
            }

            private static void putAlias(Map<String, String> aliases, String source, String target, String entry) {
                if (source.isBlank() || target.isBlank()) {
                    throw invalidTypeAlias(entry);
                }
                String previous = aliases.putIfAbsent(source, target);
                if (previous != null && !previous.equals(target)) {
                    throw new IllegalArgumentException("Conflicting aliases for " + source + " in property "
                                                       + FluxzeroBuilder.TYPE_ALIASES_PROPERTY);
                }
            }

            private static IllegalArgumentException invalidTypeAlias(String entry) {
                return new IllegalArgumentException(
                        "Invalid alias '" + entry.strip() + "' in property " + FluxzeroBuilder.TYPE_ALIASES_PROPERTY
                        + ". Expected old.Type=new.Type or old.package.*=new.package.*");
            }
        }

        static boolean clientMetricsEnabled(Client client) {
            return !(client.unwrap() instanceof WebSocketClient webSocketClient)
                   || !webSocketClient.getClientConfig().isDisableMetrics();
        }

        private Cache resolveCache() {
            if (cacheConfigured) {
                return cache;
            }
            return initialCache();
        }

        private Cache initialCache() {
            if (cache == null) {
                cache = new DefaultCache(propertySource);
            }
            return cache;
        }

        private Cache initialRelationshipsCache() {
            if (relationshipsCache == null) {
                relationshipsCache = new DefaultCache(propertySource, RELATIONSHIPS_CACHE_MAX_SIZE);
            }
            return relationshipsCache;
        }

        protected Fluxzero doBuild(Map<MessageType, ? extends Tracking> trackingSupplier,
                                   Function<String, ? extends GenericGateway> customGatewaySupplier,
                                   CommandGateway commandGateway, QueryGateway queryGateway,
                                   EventGateway eventGateway, ResultGateway resultGateway,
                                   ErrorGateway errorGateway, MetricsGateway metricsGateway,
                                   WebRequestGateway webRequestGateway,
                                   AggregateRepository aggregateRepository, SnapshotStore snapshotStore,
                                   EventStore eventStore, KeyValueStore keyValueStore, DocumentStore documentStore,
                                   MessageScheduler messageScheduler, UserProvider userProvider, Cache cache,
                                   Serializer serializer, CorrelationDataProvider correlationDataProvider,
                                   IdentityProvider identityProvider, PropertySource propertySource,
                                   DelegatingClock clock, TaskScheduler taskScheduler,
                                   Client client, ThrowingRunnable shutdownHandler) {
            return new DefaultFluxzero(trackingSupplier, customGatewaySupplier,
                                       commandGateway, queryGateway, eventGateway,
                                       resultGateway,
                                       errorGateway, metricsGateway, webRequestGateway,
                                       aggregateRepository, snapshotStore, eventStore,
                                       keyValueStore, documentStore,
                                       messageScheduler, userProvider, cache, serializer,
                                       correlationDataProvider,
                                       identityProvider, propertySource,
                                       clock, taskScheduler, this, client, shutdownHandler);
        }

        protected ConsumerConfiguration getDefaultConsumerConfiguration(MessageType messageType) {
            return ConsumerConfiguration.builder()
                    .name(messageType.name())
                    .ignoreSegment(messageType == NOTIFICATION)
                    .clientControlledIndex(messageType == NOTIFICATION)
                    .build();
        }

        ModelConflictPolicy configuredModelConflictPolicy() {
            if (modelConflictPolicy != null
                && modelConflictPolicy
                   != ModelConflictPolicy.DEFAULT) {
                return modelConflictPolicy;
            }
            String configured =
                    propertySource.get(
                            MODEL_CONFLICT_POLICY_PROPERTY);
            if (configured == null
                || configured.isBlank()) {
                return ModelConflictPolicy.RETRY;
            }
            return ModelConflictPolicy.resolve(
                    ModelConflictPolicy.valueOf(
                            configured.trim()
                                    .toUpperCase(
                                            java.util.Locale.ROOT)));
        }

        boolean configuredAutomaticModelRouting() {
            String configured = propertySource.get("fluxzero.model.automaticRouting");
            return configured == null
                    ? ApplicationProperties.defaultsVersionAtLeast(propertySource, MODEL_ROUTING_DEFAULTS_VERSION)
                    : Boolean.parseBoolean(configured.trim());
        }

        int configuredMaxModelConflictRetries() {
            if (maxModelConflictRetries != null) {
                return maxModelConflictRetries;
            }
            String configured =
                    propertySource.get(
                            MODEL_CONFLICT_MAX_RETRIES_PROPERTY);
            if (configured == null
                || configured.isBlank()) {
                return DEFAULT_MODEL_CONFLICT_RETRIES;
            }
            int result =
                    Integer.parseInt(
                            configured.trim());
            if (result < 0) {
                throw new IllegalArgumentException(
                        MODEL_CONFLICT_MAX_RETRIES_PROPERTY
                        + " must not be negative");
            }
            return result;
        }

        AutomaticModelHandling configuredAutomaticModelHandling() {
            if (automaticModelHandling != null
                && automaticModelHandling
                   != AutomaticModelHandling.DEFAULT) {
                return automaticModelHandling;
            }
            String configured =
                    propertySource.get(
                            AUTOMATIC_MODEL_HANDLING_PROPERTY);
            if (configured == null
                || configured.isBlank()) {
                return AutomaticModelHandling.ENABLED;
            }
            AutomaticModelHandling result =
                    AutomaticModelHandling.valueOf(
                            configured.trim()
                                    .toUpperCase(
                                            java.util.Locale.ROOT));
            return result == AutomaticModelHandling.DEFAULT
                    ? AutomaticModelHandling.ENABLED
                    : result;
        }

        GraphProjectionCompletion configuredGraphProjectionCompletion() {
            if (graphProjectionCompletion != null
                && graphProjectionCompletion
                   != GraphProjectionCompletion.DEFAULT) {
                return graphProjectionCompletion;
            }
            String configured =
                    propertySource.get(
                            GRAPH_PROJECTION_COMPLETION_PROPERTY);
            if (configured == null
                || configured.isBlank()) {
                return GraphProjectionCompletion.ASYNC;
            }
            GraphProjectionCompletion result =
                    GraphProjectionCompletion.valueOf(
                            configured.trim()
                                    .toUpperCase(
                                            java.util.Locale.ROOT));
            return result == GraphProjectionCompletion.DEFAULT
                    ? GraphProjectionCompletion.ASYNC
                    : result;
        }

        private ConsumerHandlingMode resolvedAppDefaultConsumerHandlingMode() {
            if (defaultConsumerHandlingMode != DEFAULT) {
                return defaultConsumerHandlingMode;
            }
            String configuredMode = propertySource.get(ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY);
            return configuredMode == null || configuredMode.isBlank()
                    ? DEFAULT
                    : ConsumerHandlingMode.parse(configuredMode);
        }

        @Override
        public MissingProtectedDataPolicy onMissingProtectedData() {
            if (onMissingProtectedData != MissingProtectedDataPolicy.DEFAULT) {
                return onMissingProtectedData;
            }
            String configuredPolicy = propertySource.get(MissingProtectedDataPolicy.PROPERTY);
            if (configuredPolicy == null || configuredPolicy.isBlank()) {
                return MissingProtectedDataPolicy.HANDLE;
            }
            MissingProtectedDataPolicy result = MissingProtectedDataPolicy.parse(configuredPolicy);
            return result == MissingProtectedDataPolicy.DEFAULT ? MissingProtectedDataPolicy.HANDLE : result;
        }

        private ConsumerConfiguration resolveDefaultConsumerHandlingMode(
                MessageType messageType, ConsumerConfiguration configuration, ConsumerHandlingMode appDefaultMode) {
            ConsumerHandlingMode messageTypeDefaultMode = configuredDefaultConsumerHandlingMode(messageType);
            ConsumerHandlingMode fallbackMode = messageTypeDefaultMode != DEFAULT ? messageTypeDefaultMode
                    : appDefaultMode != DEFAULT ? appDefaultMode
                    : sdkDefaultConsumerHandlingMode(messageType);
            return resolveConsumerHandlingMode(configuration, fallbackMode);
        }

        private ConsumerHandlingMode configuredDefaultConsumerHandlingMode(MessageType messageType) {
            String configuredMode = propertySource.get(ConsumerConfiguration.defaultHandlingModeProperty(messageType));
            if (configuredMode == null || configuredMode.isBlank()) {
                configuredMode = propertySource.get(
                        ConsumerConfiguration.DEFAULT_HANDLING_MODE_BY_MESSAGE_TYPE_PROPERTY_PREFIX
                        + messageType.name());
            }
            return configuredMode == null || configuredMode.isBlank()
                    ? DEFAULT
                    : ConsumerHandlingMode.parse(configuredMode);
        }

        private ConsumerHandlingMode sdkDefaultConsumerHandlingMode(MessageType messageType) {
            if (messageType == WEBREQUEST && ApplicationProperties.defaultsVersionAtLeast(
                    propertySource, WEBREQUEST_ASYNC_HANDLING_DEFAULTS_VERSION)) {
                return ASYNC;
            }
            return SYNC;
        }

        private static ConsumerConfiguration resolveConsumerHandlingMode(
                ConsumerConfiguration configuration, ConsumerHandlingMode fallbackMode) {
            return configuration.getHandlingMode() == DEFAULT
                    ? configuration.toBuilder().handlingMode(fallbackMode).build()
                    : configuration;
        }

        private static Duration requestShutdownTimeout(PropertySource propertySource) {
            int millis = propertySource.getInteger(DefaultRequestHandler.SHUTDOWN_TIMEOUT_PROPERTY, 2000);
            if (millis < 0) {
                throw new IllegalArgumentException(DefaultRequestHandler.SHUTDOWN_TIMEOUT_PROPERTY
                                                   + " must not be negative");
            }
            return Duration.ofMillis(millis);
        }

        protected GenericGateway createRequestGateway(Client client, MessageType messageType,
                                                      String topic, RequestHandler requestHandler,
                                                      Map<MessageType, DispatchInterceptor> dispatchInterceptors,
                                                      Map<MessageType, HandlerDecorator> handlerDecorators,
                                                      List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                                      Function<Class<?>, HandlerRepository> handlerRepositorySupplier,
                                                      RepositoryProvider repositoryProvider,
                                                      ResponseMapper responseMapper) {
            HandlerRegistry localHandlers = localHandlerRegistry(
                    messageType, handlerDecorators, parameterResolvers, dispatchInterceptors,
                    handlerRepositorySupplier, repositoryProvider);
            if (messageType == COMMAND && topic == null) {
                localHandlers = localHandlers.orThen(
                        Objects.requireNonNull(modelCommitHandlerRegistry));
            }
            PropertySource shutdownProperties = propertySource;
            return new DefaultGenericGateway(client, client.getGatewayClient(messageType, topic), requestHandler,
                                             this.serializer, dispatchInterceptors.get(messageType), messageType,
                                             topic, localHandlers, responseMapper)
                    .withShutdownTimeout(requestHandler instanceof DefaultRequestHandler handler
                                                 ? handler::getShutdownTimeout
                                                 : () -> requestShutdownTimeout(shutdownProperties));
        }

        protected HandlerRegistry localHandlerRegistry(MessageType messageType,
                                                       Map<MessageType, HandlerDecorator> handlerDecorators,
                                                       List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                                       Map<MessageType, DispatchInterceptor> dispatchInterceptors,
                                                       Function<Class<?>, HandlerRepository> handlerRepositorySupplier,
                                                       RepositoryProvider repositoryProvider) {
            DefaultHandlerFactory handlerFactory = new DefaultHandlerFactory(
                    messageType, handlerDecorators.get(messageType), parameterResolvers,
                    methodInvocationValidator(messageType),
                    handlerRepositorySupplier, repositoryProvider,
                    !disableTrackingMetrics, this.serializer);
            if (messageType == WEBREQUEST) {
                handlerFactory.withModelGraphTypes(
                        modelCommitHandlerRegistry::knownModelTypes);
            }
            var result = new LocalHandlerRegistry(handlerFactory, dispatchInterceptors.get(messageType));
            if (messageType == EVENT) {
                return result.andThen(new LocalHandlerRegistry(new DefaultHandlerFactory(
                        NOTIFICATION, handlerDecorators.get(EVENT), parameterResolvers,
                        methodInvocationValidator(NOTIFICATION),
                        handlerRepositorySupplier, repositoryProvider,
                        !disableTrackingMetrics, this.serializer), dispatchInterceptors.get(EVENT)));
            }
            return result;
        }

        protected MethodInvocationValidator<? super DeserializingMessage> methodInvocationValidator(
                MessageType messageType) {
            if (messageType == WEBREQUEST && !disableWebParameterValidation) {
                return (message, target, executable, arguments) ->
                        validator.assertValidParameters(target, executable, arguments);
            }
            return MethodInvocationValidator.noOp();
        }
    }

}
