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

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.SegmentRange;
import io.fluxzero.common.jfr.FluxzeroJfr;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownCoordinator;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.MetricsGateway;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.DefaultTracking;
import io.fluxzero.sdk.tracking.FlowRegulator;
import io.fluxzero.sdk.tracking.FluxzeroInterceptor;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.TrackingException;
import io.fluxzero.sdk.tracking.metrics.PauseTrackerEvent;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import static io.fluxzero.common.TimingUtils.retryOnFailure;
import static io.fluxzero.sdk.tracking.BatchInterceptor.join;
import static java.lang.String.format;
import static java.lang.Thread.currentThread;
import static java.util.Comparator.naturalOrder;
import static java.util.Optional.ofNullable;
import static java.util.stream.Collectors.toList;

/**
 * A tracker keeps reading messages until it is stopped (generally only when the application is shut down).
 * <p>
 * A tracker is always running in a single thread. To balance the processing load over multiple threads create multiple
 * trackers with the same name but different tracker id.
 * <p>
 * Trackers with different names will receive the same messages. Trackers with the same name will not. (Fluxzero
 * will load balance between trackers with the same name).
 * <p>
 * Tracking stops if the provided message consumer throws an exception while handling messages (i.e. the tracker will
 * need to be manually restarted in that case). However, if the tracker encounters an exception while fetching messages
 * it will retry fetching indefinitely until this succeeds.
 * <p>
 * Trackers can choose a desired maximum batch size for consuming. By default this batch size will be the same as the
 * batch size the tracker uses to fetch messages from Fluxzero. Each time the consumer has finished consuming a
 * batch the tracker will update its position with Fluxzero.
 * <p>
 * Trackers can be configured to use batch interceptors. A batch interceptor manages the invocation of the message
 * consumer. It is therefore typically used to manage a database transaction around the invocation of the consumer. Note
 * that if the interceptor gives rise to an exception the tracker will be stopped.
 */
@Slf4j
public class DefaultTracker implements Runnable, Registration {
    static final Duration TRACKER_THREAD_STOP_TIMEOUT = Duration.ofSeconds(1);


    /** Internal marker for batch callbacks whose handler processing and automatic checkpoint are owned by the SDK. */
    @FunctionalInterface
    public interface HandlerConsumer extends Consumer<List<SerializedMessage>> {}

    private static final ThreadGroup threadGroup = new ThreadGroup("DefaultTracker");
    private static final int[] FULL_SEGMENT = new int[]{0, SegmentRange.MAX_SEGMENT};
    private static final Duration suspendedPollDelay = Duration.ofSeconds(10);

    private final Consumer<List<SerializedMessage>> consumer;
    private final Tracker tracker;
    private Consumer<MessageBatch> processor;
    private ShutdownCoordinator.TrackerHandle shutdownHandle;
    private CompletableFuture<Void> shutdownDisconnect;

    private final TrackingClient trackingClient;

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private final Duration retryDelay;
    private final Long minIndex;
    private final Long maxIndexExclusive;
    private volatile boolean autoStorePosition;
    private final Guarantee disconnectGuarantee;
    private final FlowRegulator flowRegulator;
    private final MetricsGateway metricsGateway;
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final AtomicBoolean cancellationCompleted = new AtomicBoolean();
    private final AtomicBoolean disconnectRequested = new AtomicBoolean();
    private final CompletableFuture<Void> termination = new CompletableFuture<>();
    private volatile Long lastProcessedIndex;
    private volatile boolean processing;
    private volatile boolean exiting;

    private static final ThreadLocal<Registration> currentWorker = new ThreadLocal<>();

    /**
     * Returns a registration for the tracker that runs on the calling thread, or empty outside a tracker thread.
     * <p>
     * Cancelling it stops only that tracker: it fetches no further batch, a batch that is already processing
     * finishes and keeps its position, and the caller does not wait for the tracker thread. Other trackers,
     * including other threads of the same consumer, keep running. The registration may be cancelled from any thread.
     */
    public static Optional<Registration> currentTracker() {
        return Optional.ofNullable(currentWorker.get());
    }

    private void stopWithoutWaiting() {
        requestNonBlockingCancellation();
        // Batch interceptors learn that this tracker left only after its processing stack has unwound.
        termination.thenRun(this::completeCancellation);
    }

    /**
     * Starts one or more trackers. Messages will be passed to the given consumer. Once the consumer is done the
     * position of the tracker is automatically updated.
     * <p>
     * {@link FluxzeroInterceptor} will be added to the list of batch interceptors in the given configuration. This
     * ensures that a thread local {@link Fluxzero} instance will always be available during tracking.
     * <p>
     * Each tracker started is using a single thread. To track in parallel configure the number of trackers using
     * {@link ConsumerConfiguration}.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType,
                                     ConsumerConfiguration config, Fluxzero fluxzero) {
        return start(consumer, messageType, null, config, fluxzero);
    }

    /**
     * Starts one or more trackers. Messages will be passed to the given consumer. Once the consumer is done the
     * position of the tracker is automatically updated.
     * With an application shutdown budget, this Fluxzero-owned overload also retains its batches and registered
     * asynchronous work for drain. A custom consumer must register its asynchronous completion; returning from its
     * void callback does not identify detached work or change its ordinary position policy.
     * <p>
     * {@link FluxzeroInterceptor} will be added to the list of batch interceptors in the given configuration. This
     * ensures that a thread local {@link Fluxzero} instance will always be available during tracking.
     * <p>
     * Each tracker started is using a single thread. To track in parallel configure the number of trackers using
     * {@link ConsumerConfiguration}.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType, String topic,
                                     ConsumerConfiguration config, Fluxzero fluxzero) {
        ConsumerConfiguration trackerConfig = withFluxzeroBatchInterceptors(
                config.resolveTrackingDefaults(fluxzero.propertySource()), messageType, fluxzero);
        fluxzero.execute(fc -> trackerConfig.effectiveMaxFetchBytes());
        ShutdownCoordinator shutdown = shutdownCoordinator(fluxzero, messageType);
        Guarantee guarantee = ApplicationProperties.getDefaultDeliveryGuarantee(fluxzero.propertySource());
        return shutdown == null ? start(consumer, messageType, topic, trackerConfig, fluxzero.client(), guarantee)
                : shutdown.register(() -> start(consumer, messageType, topic, trackerConfig,
                                                fluxzero.client(), guarantee, shutdown));
    }

    /**
     * Starts one or more trackers. Messages will be passed to the given consumer. Once the consumer is done the
     * position of the tracker is automatically updated.
     * This client-only overload does not enroll the tracker in an application's bounded shutdown. Use a
     * Fluxzero-owned overload when that application should own intake, drain and disconnect completion.
     * <p>
     * Each tracker started is using a single thread. To track in parallel configure the number of trackers using
     * {@link ConsumerConfiguration}.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType,
                                     ConsumerConfiguration config, Client client) {
        return start(consumer, messageType, null, config, client);
    }

    /**
     * Starts one or more trackers. Messages will be passed to the given consumer. Once the consumer is done the
     * position of the tracker is automatically updated.
     * This client-only overload leaves application shutdown ownership with the caller.
     * <p>
     * Each tracker started is using a single thread. To track in parallel configure the number of trackers using
     * {@link ConsumerConfiguration}.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType,
                                     @Nullable String topic, ConsumerConfiguration config, Client client) {
        return start(consumer, messageType, topic, config, client, Guarantee.DEFAULT);
    }

    private static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType,
                                      String topic, ConsumerConfiguration config, Client client,
                                      Guarantee disconnectGuarantee) {
        return start(consumer, messageType, topic, config, client, disconnectGuarantee, null);
    }

    private static Registration start(Consumer<List<SerializedMessage>> consumer, MessageType messageType,
                                      String topic, ConsumerConfiguration config, Client client,
                                      Guarantee disconnectGuarantee,
                                      ShutdownCoordinator shutdown) {
        return startWorkers(config, messageType, () -> new DefaultTracker(consumer, config, new Tracker(
                config.getTrackerIdFactory().apply(client), messageType, topic, config, null),
                client.forNamespace(config.getNamespace()).getTrackingClient(messageType, topic),
                disconnectGuarantee), client, shutdown);
    }

    private static Registration startWorkers(ConsumerConfiguration config, MessageType messageType,
                                             Supplier<DefaultTracker> factory, Client lifecycleClient,
                                             ShutdownCoordinator shutdown) {
        List<DefaultTracker> trackers = new ArrayList<>();
        List<Thread> workers = new ArrayList<>();
        try {
            for (int i = 0; i < config.getThreads(); i++) {
                DefaultTracker tracker = factory.get();
                trackers.add(tracker);
                tracker.withShutdown(shutdown);
            }
            for (int i = 0; i < trackers.size(); i++) {
                Thread worker = new Thread(threadGroup, trackers.get(i), format("%s%s-%d", config.getName(),
                        config.getName().contains(messageType.name()) ? "" : "-" + messageType, i));
                worker.start();
                workers.add(worker);
            }
            Registration registration = new WorkerGroup(trackers);
            if (lifecycleClient != null) {
                lifecycleClient.beforeShutdown(registration::cancel);
            }
            return registration;
        } catch (RuntimeException | Error failure) {
            trackers.forEach(DefaultTracker::requestCancellation);
            for (int i = 0; i < trackers.size(); i++) {
                DefaultTracker tracker = trackers.get(i);
                if (i < workers.size()) {
                    // A started worker must unwind before its interceptors can be destroyed. No registration will
                    // be returned to finish this failed startup, so attach cleanup directly to its termination.
                    tracker.termination.thenRun(tracker::completeCancellation);
                } else {
                    try {
                        tracker.completeCancellation(true);
                    } catch (Throwable cleanupFailure) {
                        if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
                    } finally {
                        tracker.termination.complete(null);
                        if (tracker.shutdownHandle != null) { tracker.shutdownHandle.terminated(null); }
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * Starts one or more trackers that consume messages using the provided trackingClient and process them using the
     * provided consumer. Each tracker operates in its own thread, and their positions are managed automatically upon
     * processing the messages.
     * The caller owns cancellation and application lifecycle; no application shutdown coordinator is inferred.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config,
                                     TrackingClient trackingClient) {
        return start(consumer, config, trackingClient, null, Guarantee.DEFAULT, null);
    }

    /**
     * Starts application-owned trackers on an explicitly supplied transport. The application's property source,
     * batch interceptors and tracker identity factory apply. With a shutdown budget, accepted batches, observed
     * asynchronous work and final disconnect participate in that application's drain. Without a budget, application
     * client shutdown still cancels these trackers. The supplied transport itself remains owned by its caller.
     * <p>
     * The transport's message type and topic are authoritative; its namespace must already match the configuration.
     * A void callback completes when it returns. Use {@link #startAsync(Function, ConsumerConfiguration,
     * TrackingClient, Fluxzero)} when a stage represents the complete batch callback.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config,
                                     TrackingClient trackingClient, Fluxzero fluxzero) {
        MessageType type = trackingClient.getMessageType();
        ConsumerConfiguration trackerConfig = withFluxzeroBatchInterceptors(
                config.resolveTrackingDefaults(fluxzero.propertySource()), type, fluxzero);
        fluxzero.execute(fc -> trackerConfig.effectiveMaxFetchBytes());
        ShutdownCoordinator shutdown = shutdownCoordinator(fluxzero, type);
        Guarantee guarantee = ApplicationProperties.getDefaultDeliveryGuarantee(fluxzero.propertySource());
        Supplier<Registration> start = () -> start(consumer, trackerConfig, trackingClient, fluxzero.client(),
                                                   guarantee, shutdown);
        return shutdown == null ? start.get() : shutdown.register(start);
    }

    /**
     * Starts application-owned asynchronous batch processing for the given message type.
     * See {@link #startAsync(Function, MessageType, String, ConsumerConfiguration, Fluxzero)}.
     */
    public static Registration startAsync(
            Function<List<SerializedMessage>, ? extends CompletionStage<?>> consumer, MessageType messageType,
            ConsumerConfiguration config, Fluxzero fluxzero) {
        return startAsync(consumer, messageType, null, config, fluxzero);
    }

    /**
     * Starts application-owned trackers whose callback returns the completion of the whole batch. The returned stage
     * is awaited before position storage and the next batch, independently of
     * {@code awaitAsyncResults}. A failed stage stops the tracker without committing that
     * batch's position. This applies with or without an application shutdown budget. A configured budget additionally
     * retains accepted work through application drain. Existing manual position and batch-interceptor policies apply.
     * <p>
     * The callback must return a non-null stage representing all of its processing. Compose asynchronous side effects
     * into that stage; detached work cannot be inferred. Moving work to another thread still requires explicit
     * message-context propagation. Waiting is interruptible; cancellation does not imply that external work stopped.
     */
    public static Registration startAsync(
            Function<List<SerializedMessage>, ? extends CompletionStage<?>> consumer, MessageType messageType,
            @Nullable String topic, ConsumerConfiguration config, Fluxzero fluxzero) {
        return start(awaitCompletion(consumer), messageType, topic, config, fluxzero);
    }

    /**
     * Starts asynchronous batch processing on an explicitly supplied transport with an application lifecycle owner.
     * Transport ownership follows {@link #start(Consumer, ConsumerConfiguration, TrackingClient, Fluxzero)}; stage and
     * position semantics follow {@link #startAsync(Function, MessageType, String, ConsumerConfiguration, Fluxzero)}.
     */
    public static Registration startAsync(
            Function<List<SerializedMessage>, ? extends CompletionStage<?>> consumer, ConsumerConfiguration config,
            TrackingClient trackingClient, Fluxzero fluxzero) {
        return start(awaitCompletion(consumer), config, trackingClient, fluxzero);
    }

    private static Consumer<List<SerializedMessage>> awaitCompletion(
            Function<List<SerializedMessage>, ? extends CompletionStage<?>> consumer) {
        return (HandlerConsumer) batch -> AsyncCompletionScope.await(() -> consumer.apply(batch).toCompletableFuture());
    }

    private static ShutdownCoordinator shutdownCoordinator(Fluxzero fluxzero, MessageType messageType) {
        return fluxzero instanceof DefaultFluxzero defaultFluxzero ? defaultFluxzero.shutdownCoordinator()
                : fluxzero.tracking(messageType) instanceof DefaultTracking tracking
                        ? tracking.shutdownCoordinator() : null;
    }

    // A cache filler belongs to its transport, not to business intake. Retain application context/interceptors
    // while using the actual delegate; an ambient application need not own that delegate or its namespace.
    static Registration startInfrastructure(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config,
                                            TrackingClient trackingClient, Fluxzero context) {
        ConsumerConfiguration trackerConfig = withFluxzeroBatchInterceptors(
                config.resolveTrackingDefaults(context.propertySource()), trackingClient.getMessageType(), context);
        context.execute(fc -> trackerConfig.effectiveMaxFetchBytes());
        return start(consumer, trackerConfig, trackingClient, null,
                     ApplicationProperties.getDefaultDeliveryGuarantee(context.propertySource()), null);
    }

    private static Registration start(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config,
                                      TrackingClient trackingClient, Client lifecycleClient,
                                      Guarantee disconnectGuarantee, ShutdownCoordinator shutdown) {
        MessageType type = trackingClient.getMessageType();
        return startWorkers(config, type, () -> new DefaultTracker(consumer, config, new Tracker(
                lifecycleClient == null ? UUID.randomUUID().toString()
                        : config.getTrackerIdFactory().apply(lifecycleClient),
                type, trackingClient.getTopic(), config, null), trackingClient, disconnectGuarantee),
                lifecycleClient, shutdown);
    }

    /** A tracker registration with a local lifecycle query that performs no Runtime I/O. */
    public interface TrackerRegistration extends Registration {
        /** True while all registered tracker workers are running and have not been asked to stop. */
        boolean isRunning();
    }

    private record WorkerGroup(List<DefaultTracker> trackers) implements TrackerRegistration {
        @Override
        public boolean isRunning() {
            for (var tracker : trackers) {
                if (!tracker.running.get() || tracker.cancellationRequested.get()
                    || tracker.exiting || tracker.thread.get() == null) {
                    return false;
                }
            }
            return !trackers.isEmpty();
        }

        @Override
        public void cancel() {
            // Stop every tracker from fetching another batch before awaiting any batch that is already processing.
            trackers.forEach(DefaultTracker::requestCancellation);
            long threadStopDeadline = System.nanoTime() + TRACKER_THREAD_STOP_TIMEOUT.toNanos();
            trackers.forEach(tracker -> tracker.awaitCancellation(threadStopDeadline));
        }
    }

    private DefaultTracker(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config, Tracker tracker,
                           TrackingClient trackingClient, Guarantee disconnectGuarantee) {
        this.disconnectGuarantee = disconnectGuarantee;
        this.consumer = consumer;
        this.tracker = tracker;
        Consumer<MessageBatch> processor = join(config.getBatchInterceptors()).intercept(this::process, tracker);
        DispatchInterceptor consumerDispatchInterceptor = config.getDispatchInterceptors().stream()
                .reduce(DispatchInterceptor::andThen).orElse(null);
        this.processor = consumerDispatchInterceptor == null ? processor :
                batch -> AdhocDispatchInterceptor.runWithAdhocInterceptor(() -> processor.accept(batch),
                                                                          consumerDispatchInterceptor);
        this.trackingClient = trackingClient;
        this.retryDelay = Duration.ofSeconds(1);
        this.minIndex = config.getMinIndex();
        this.maxIndexExclusive = config.getMaxIndexExclusive();
        this.lastProcessedIndex = ofNullable(config.getMinIndex()).map(i -> i - 1).orElse(null);
        this.autoStorePosition = !config.storePositionManually();
        this.flowRegulator = config.getFlowRegulator();
        this.metricsGateway = Fluxzero.getOptionally().map(Fluxzero::metricsGateway).orElse(null);
    }

    private DefaultTracker withShutdown(ShutdownCoordinator shutdown) {
        if (shutdown != null) {
            shutdownDisconnect = new CompletableFuture<>();
            shutdownHandle = shutdown.registerTracker(tracker.getConfiguration().shutdownContinuation(),
                                                     this::requestNonBlockingCancellation, () -> forceAbandon(shutdown));
            Consumer<MessageBatch> original = processor;
            processor = batch -> shutdownHandle.handleBatch(() -> original.accept(batch));
        }
        return this;
    }

    private void forceAbandon(ShutdownCoordinator shutdown) {
        autoStorePosition = false;
        requestNonBlockingCancellation();
        // Do not wait for application code or hold the coordinator lock while calling a custom transport. Keep the
        // ordinary final release separate: a read admitted before this fence may register after the early release.
        Thread.ofVirtual().name("fluxzero-tracker-force-release").start(() -> {
            try {
                trackingClient.disconnectTerminatedTracker(tracker.getName(), tracker.getTrackerId(), Guarantee.STORED)
                        .whenComplete((ignored, failure) -> {
                            if (failure != null) { recordForceReleaseFailure(shutdown, failure); }
                        });
            } catch (Throwable failure) {
                recordForceReleaseFailure(shutdown, failure);
            }
        });
    }

    private void recordForceReleaseFailure(ShutdownCoordinator shutdown, Throwable failure) {
        shutdown.recordFailure(failure);
        log.warn("Failed to force release tracker {}, consumer {}", tracker.getTrackerId(), tracker.getName(), failure);
    }

    private static ConsumerConfiguration withFluxzeroBatchInterceptors(ConsumerConfiguration config,
                                                                       MessageType messageType,
                                                                       Fluxzero fluxzero) {
        ConsumerConfiguration orderedConfig = config.ordered();
        return orderedConfig.toBuilder().clearBatchInterceptors()
                .batchInterceptors(BatchInterceptor.effectiveInterceptors(orderedConfig, messageType, fluxzero)).build();
    }

    @Override
    @SneakyThrows
    public void run() {
        if (running.compareAndSet(false, true)) {
            if (cancellationRequested.get()) {
                running.set(false);
                try {
                    completeCancellation(true);
                } finally {
                    termination.complete(null);
                    if (shutdownHandle != null) { shutdownHandle.terminated(null); }
                }
                return;
            }
            Tracker.current.set(tracker);
            currentWorker.set(this::stopWithoutWaiting);
            thread.set(currentThread());
            try {
                if (maxIndexExclusive != null && IndexUtils.timestampFromIndex(maxIndexExclusive).isBefore(
                        Fluxzero.currentTime())) {
                    Long storedLowestIndex = currentStoredLowestIndex();
                    if (isMaxIndexReached(storedLowestIndex)) {
                        suspendUntilReset(storedLowestIndex);
                    }
                }
                while (running.get()) {
                    pauseFetchIfNeeded();
                    if (running.get()) {
                        MessageBatch batch = fetch(lastProcessedIndex);
                        if (batch != null) {
                            Tracker.current.set(tracker.withMessageBatch(batch));
                            processor.accept(batch);
                        }
                    }
                }
            } catch (Throwable e) {
                if (!running.get() && causedByInterruption(e)) {
                    currentThread().interrupt();
                    return;
                }
                throw e;
            } finally {
                exiting = true;
                if (shutdownHandle != null) {
                    thread.set(null);
                    currentWorker.remove();
                    Tracker.current.remove();
                    shutdownHandle.workFinished().whenComplete((ignored, workFailure) -> {
                        disconnect(Guarantee.STORED);
                        shutdownDisconnect.whenComplete((released, releaseFailure) -> {
                            try {
                                completeCancellation(true);
                            } finally {
                                termination.complete(null);
                                shutdownHandle.terminated(releaseFailure);
                            }
                        });
                    });
                } else {
                    // A canceled consumer may leave the rest of its client connected. Release its reservation only
                    // after the entire processing/interceptor stack has unwound, using reconnect-safe delivery.
                    try {
                        disconnect(Guarantee.STORED);
                    } finally {
                        thread.set(null);
                        currentWorker.remove();
                        Tracker.current.remove();
                        termination.complete(null);
                    }
                }
            }
        }
    }

    private boolean causedByInterruption(Throwable e) {
        while (e != null) {
            if (e instanceof InterruptedException) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }

    protected Long currentStoredLowestIndex() {
        try {
            return trackingClient.getPosition(tracker.getName()).lowestIndexForSegment(FULL_SEGMENT).orElse(null);
        } catch (Exception e) {
            log.warn("Failed to fetch current position for tracker {}, consumer {}.",
                     tracker.getTrackerId(), tracker.getName(), e);
            return null;
        }
    }

    @SuppressWarnings("BusyWait")
    protected void suspendUntilReset(Long suspendedIndex) {
        try {
            processing = false;
            if (shutdownHandle != null && shutdownHandle.awaitStopOrDrain(Duration.ZERO)) {
                requestCancellation();
                return;
            }
            trackingClient.disconnectTracker(tracker.getName(), tracker.getTrackerId(), false, disconnectGuarantee);
            while (running.get()) {
                Long storedLowestIndex = currentStoredLowestIndex();
                Long minLastProcessedIndex = ofNullable(minIndex).map(i -> i - 1).orElse(null);
                if (storedLowestIndex == null || (!isMaxIndexReached(storedLowestIndex)
                                                  && !storedLowestIndex.equals(suspendedIndex))) {
                    if (storedLowestIndex == null || minLastProcessedIndex == null) {
                        lastProcessedIndex = storedLowestIndex == null ? minLastProcessedIndex : storedLowestIndex;
                    } else {
                        lastProcessedIndex = Math.max(minLastProcessedIndex, storedLowestIndex);
                    }
                    return;
                }
                try {
                    if (shutdownHandle == null) {
                        Thread.sleep(suspendedPollDelay.toMillis());
                    } else if (shutdownHandle.awaitStopOrDrain(suspendedPollDelay)) {
                        requestCancellation();
                        return;
                    }
                } catch (InterruptedException e) {
                    currentThread().interrupt();
                    return;
                }
            }
        } catch (Exception e) {
            throw new TrackingException(FluxzeroErrors.trackingRuntimeFailed(
                    "suspending tracker after reaching max index", tracker, null, suspendedIndex, e), e);
        }
    }

    protected void pauseFetchIfNeeded() {
        try {
            AtomicBoolean notified = new AtomicBoolean();
            Duration duration;
            do {
                long start = System.currentTimeMillis();
                duration = flowRegulator.pauseDuration().orElse(null);
                if (duration != null) {
                    if (notified.compareAndSet(false, true)) {
                        ofNullable(metricsGateway).ifPresent(g -> g.publish(new PauseTrackerEvent(
                                tracker.getName(), tracker.getTrackerId()), Metadata.of(
                                "messageType", trackingClient.getMessageType())));
                    }
                    long millisToSleep = duration.toMillis() - System.currentTimeMillis() + start;
                    if (millisToSleep > 0L) {
                        Thread.sleep(millisToSleep);
                    }
                }
            } while (duration != null);
        } catch (InterruptedException e) {
            currentThread().interrupt();
        }
    }

    protected MessageBatch fetch(Long lastIndex) {
        return retryOnFailure(
                () -> {
                    try {
                        return trackingClient.readAndWait(tracker.getTrackerId(), lastIndex, tracker.getConfiguration());
                    } catch (Throwable e) {
                        if (!running.get()) {
                            if (causedByInterruption(e)) {
                                currentThread().interrupt();
                            }
                            return null;
                        }
                        throw e;
                    }
                },
                retryDelay, e -> {
                    if (e instanceof Error) {
                        log.error("Error while fetching messages for tracker {}, consumer {}", tracker.getTrackerId(),
                                  tracker.getName(), e);
                    }
                    return running.get();
                }
        );
    }

    protected void process(MessageBatch batch) {
        Long lastIndex = batch.getLastIndex();
        try {
            processing = true;
            if (!running.get()) {
                return;
            }
            if (batch.getMessages().isEmpty()) {
                storePosition(batch.getLastIndex(), batch.getSegment());
                return;
            }
            batch = filterBatchIfNeeded(batch);
            if (batch.getMessages().isEmpty()) {
                storePosition(batch.getLastIndex(), batch.getSegment());
                return;
            }
            doProcess(consumer, batch);
        } finally {
            processing = false;
            if (isMaxIndexReached(lastIndex)) {
                suspendUntilReset(lastProcessedIndex);
            }
        }
    }

    private boolean isMaxIndexReached(Long lastIndex) {
        return maxIndexExclusive != null && lastIndex != null && maxIndexExclusive <= lastIndex;
    }

    private MessageBatch filterBatchIfNeeded(MessageBatch batch) {
        if (shouldFilterBatch(batch)) {
            var filter = messageIndexFilter();
            // Stored positions are exclusive cursors. Stop immediately before an inclusive lower bound so the
            // message at minIndex remains eligible after an older batch has been filtered out.
            var newLastIndex = isMaxIndexReached(batch.getLastIndex()) ? maxIndexExclusive - 1 :
                    minIndex == null ? batch.getLastIndex() : Math.max(minIndex - 1L, batch.getLastIndex());
            batch = new MessageBatch(batch.getSegment(),
                                     batch.getMessages().stream().filter(filter).collect(toList()),
                                     newLastIndex, batch.getPosition(), batch.isCaughtUp());
        }
        return batch;
    }

    private boolean shouldFilterBatch(MessageBatch batch) {
        return isMaxIndexReached(batch.getLastIndex()) || (minIndex != null && !batch.getMessages().isEmpty()
                                                           && minIndex > batch.getMessages().getFirst().getIndex());
    }

    private Predicate<SerializedMessage> messageIndexFilter() {
        Predicate<SerializedMessage> filter = i -> true;
        if (maxIndexExclusive != null) {
            filter = filter.and(i -> i.getIndex() < maxIndexExclusive);
        }
        if (minIndex != null) {
            filter = filter.and(i -> i.getIndex() >= minIndex);
        }
        return filter;
    }


    private void doProcess(Consumer<List<SerializedMessage>> consumer, MessageBatch messageBatch) {
        List<SerializedMessage> messages = messageBatch.getMessages();
        FluxzeroJfr.Batch event = trackingBatchEvent(messages);
        long handlingStarted = event == null ? 0L : System.nanoTime();
        Throwable diagnosticFailure = null;
        try {
            try {
                consumer.accept(messages);
            } catch (BatchProcessingException e) {
                if (shutdownHandle != null) {
                    shutdownHandle.failed(e);
                }
                diagnosticFailure = e;
                log.error(
                        "Consumer {} failed to handle batch of {} messages at index {} and did not handle exception. "
                        + "Consumer will be updated to the last processed index and then stopped.",
                        tracker.getName(), messages.size(), e.getMessageIndex());
                storePosition(messages.stream().map(SerializedMessage::getIndex)
                                      .filter(i -> e.getMessageIndex() != null && i != null
                                                   && i < e.getMessageIndex())
                                      .max(naturalOrder()).orElse(null), messageBatch.getSegment());
                cancelAndDisconnect();
                return;
            } catch (Exception e) {
                if (shutdownHandle != null) {
                    shutdownHandle.failed(e);
                }
                diagnosticFailure = e;
                log.error("Consumer {} failed to handle batch of {} messages and did not handle exception. "
                          + "Tracker will be stopped.", tracker.getName(), messages.size(), e);
                cancelAndDisconnect();
                return;
            }
            long handled = event == null ? 0L : System.nanoTime();
            if (event != null) {
                event.callbackNanos = handled - handlingStarted;
            }
            storePosition(messageBatch.getLastIndex(), messageBatch.getSegment());
            if (event != null) {
                event.storageNanos = System.nanoTime() - handled;
            }
        } catch (RuntimeException | Error failure) {
            diagnosticFailure = failure;
            throw failure;
        } finally {
            FluxzeroJfr.finish(event, diagnosticFailure);
        }
    }

    private FluxzeroJfr.Batch trackingBatchEvent(List<SerializedMessage> messages) {
        if (!FluxzeroJfr.batchEnabled()) {
            return null;
        }
        long bytes = 0L;
        for (SerializedMessage message : messages) {
            bytes += message.getBytes();
        }
        return FluxzeroJfr.startBatch(
                "sdk.tracker", "handle", trackingClient.getMessageType().name(),
                messages.size(), bytes, 0L, 0L);
    }

    private void storePosition(Long index, int[] segment) {
        if (index != null) {
            lastProcessedIndex = index;
            if (autoStorePosition) {
                if (tracker.getConfiguration().clientControlledIndex()) {
                    storeClientControlledPosition(index, segment);
                } else {
                    storePositionSynchronously(index, segment);
                }
            }
        }
    }

    private void storePositionSynchronously(Long index, int[] segment) {
        retryOnFailure(
                () -> {
                    // A forced handoff can revoke this checkpoint while a previous attempt is backing off.
                    if (!autoStorePosition) { return null; }
                    try {
                        trackingClient.storePosition(tracker.getName(), segment, index).get();
                        return null;
                    } catch (InterruptedException e) {
                        currentThread().interrupt();
                        if (!running.get()) {
                            return null;
                        }
                        throw new TrackingException(FluxzeroErrors.trackingRuntimeFailed(
                                "storing tracker position", tracker, segment, index, e), e);
                    } catch (Exception e) {
                        throw new TrackingException(FluxzeroErrors.trackingRuntimeFailed(
                                "storing tracker position", tracker, segment, index, e), e);
                    }
                }, retryDelay, e2 -> running.get());
    }

    private void storeClientControlledPosition(Long index, int[] segment) {
        try {
            CompletableFuture<Void> stored = trackingClient.storePosition(tracker.getName(), segment, index,
                                                                          Guarantee.SENT);
            if (shutdownHandle != null) {
                AsyncCompletionScope.observeFuture(stored);
            }
            stored.whenComplete((ignored, error) -> {
                        if (error != null) {
                            logFailedClientControlledStorePosition(index, segment, error);
                        }
                    });
        } catch (Throwable e) {
            if (shutdownHandle != null) {
                shutdownHandle.failed(e);
            } else if (e instanceof Error error) {
                throw error;
            }
            logFailedClientControlledStorePosition(index, segment, e);
        }
    }

    private void logFailedClientControlledStorePosition(Long index, int[] segment, Throwable error) {
        TrackingException trackingException = new TrackingException(FluxzeroErrors.trackingRuntimeFailed(
                "storing tracker position", tracker, segment, index, error), error);
        log.warn("Failed to store client-controlled position for consumer {}, tracker {}.",
                 tracker.getName(), tracker.getTrackerId(), trackingException);
    }

    protected void cancelAndDisconnect() {
        if (shutdownHandle != null) {
            // The owned STORED acknowledgement belongs to run-finally, after the full processing stack exits.
            processing = false;
            requestCancellation();
            return;
        }
        try {
            processing = false;
            cancel();
        } finally {
            disconnect(disconnectGuarantee);
        }
    }

    private void disconnect(Guarantee guarantee) {
        if (disconnectRequested.compareAndSet(false, true)) {
            boolean interrupted = Thread.interrupted();
            try {
                CompletableFuture<Void> release = trackingClient.disconnectTerminatedTracker(
                        tracker.getName(), tracker.getTrackerId(), guarantee);
                if (shutdownDisconnect != null) {
                    release.whenComplete((ignored, error) -> {
                        if (error == null) {
                            shutdownDisconnect.complete(null);
                        } else {
                            shutdownDisconnect.completeExceptionally(error);
                        }
                    });
                }
            } catch (Throwable e) {
                if (shutdownDisconnect != null) {
                    shutdownDisconnect.completeExceptionally(e);
                } else if (e instanceof Error error) {
                    throw error;
                }
                disconnectRequested.set(false);
                log.warn("Failed to release tracker {}, consumer {}", tracker.getTrackerId(), tracker.getName(), e);
            } finally {
                if (interrupted) {
                    currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Requests cancellation and waits up to the existing tracker stop bound. SDK handler processing or an async
     * callback that outlives that wait may finish, but cannot subsequently store an automatic checkpoint. This also
     * applies to interruption and self-cancellation; cleanup follows actual termination. A store already initiated
     * may finish. Manual stores and an earlier checkpoint permitted by consumer wait settings are not undone.
     */
    @SuppressWarnings("BusyWait")
    @Override
    public void cancel() {
        requestCancellation();
        awaitCancellation(System.nanoTime() + TRACKER_THREAD_STOP_TIMEOUT.toNanos());
    }

    private void requestCancellation() {
        if (stopFetching()) {
            interruptFetching();
        }
    }

    private void requestNonBlockingCancellation() {
        if (stopFetching() && thread.get() != currentThread()) {
            // Thread.interrupt() can synchronously close a transport's interruptible channel.
            // Keep tracker-stop callers, the application deadline and forced disconnect independent of it.
            Thread.ofVirtual().name("fluxzero-tracker-interrupt").start(this::interruptFetching);
        }
    }

    private boolean stopFetching() {
        boolean first = cancellationRequested.compareAndSet(false, true);
        // Fence reads even if another caller set the request flag and has not yet cleared running.
        running.set(false);
        return first;
    }

    private void interruptFetching() {
        Thread trackerThread = thread.get();
        if (!currentThread().equals(trackerThread) && !processing) {
            // Interrupt fetching without interrupting the protected processing section.
            try {
                ofNullable(trackerThread).ifPresent(Thread::interrupt);
            } catch (Throwable e) {
                log.warn("Not allowed to cancel tracker {}", tracker.getName(), e);
            }
        }
    }

    @SuppressWarnings("BusyWait")
    private void awaitCancellation(long threadStopDeadline) {
        Thread trackerThread = thread.get();
        if (!cancellationRequested.get()) { return; }
        if (currentThread().equals(trackerThread)) {
            abandonUnfinishedProcessing();
            termination.thenRun(this::completeCancellation);
            return;
        }
        if (trackerThread != null) {
            try {
                long remainingNanos = threadStopDeadline - System.nanoTime();
                if (remainingNanos > 0L) {
                    trackerThread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                }
                if (trackerThread.isAlive()) {
                    log.warn("Tracker thread {} did not stop within {} after cancellation. Continuing shutdown so "
                             + "the client can release its resources", trackerThread.getName(),
                             TRACKER_THREAD_STOP_TIMEOUT);
                    abandonUnfinishedProcessing();
                    // Keep interceptor resources alive until the processing stack has actually unwound.
                    termination.thenRun(this::completeCancellation);
                    return;
                }
            } catch (InterruptedException e) {
                abandonUnfinishedProcessing();
                termination.thenRun(this::completeCancellation);
                currentThread().interrupt();
                return;
            }
        }
        completeCancellation();
    }

    private void abandonUnfinishedProcessing() {
        if (consumer instanceof HandlerConsumer) {
            // A late callback may finish, but cannot acknowledge work after its owner has stopped waiting for it.
            autoStorePosition = false;
        }
    }

    private void completeCancellation() {
        completeCancellation(false);
    }

    private void completeCancellation(boolean terminal) {
        if (!terminal && shutdownHandle != null && shutdownHandle.isDraining()) {
            return;
        }
        if (shutdownHandle == null) {
            runCancellation();
        } else {
            shutdownHandle.runCleanup(this::runCancellation);
        }
    }

    private void runCancellation() {
        if (cancellationCompleted.compareAndSet(false, true)) {
            //signal batch interceptors that this tracker goes away
            tracker.getConfiguration().getBatchInterceptors().forEach(i -> {
                try {
                    i.shutdown(tracker);
                } catch (Throwable e) {
                    if (shutdownHandle != null) {
                        shutdownHandle.failed(e);
                    } else if (e instanceof Error error) {
                        throw error;
                    }
                    log.warn("Failed to stop batch interceptor {}", i, e);
                }
            });
        }
    }

}
