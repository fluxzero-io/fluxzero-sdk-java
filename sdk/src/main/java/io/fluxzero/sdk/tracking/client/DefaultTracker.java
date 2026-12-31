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
import io.fluxzero.common.jfr.FluxzeroJfr;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Read;
import io.fluxzero.common.api.tracking.SegmentRange;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.MetricsGateway;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.FlowRegulator;
import io.fluxzero.sdk.tracking.FluxzeroInterceptor;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.TrackingException;
import io.fluxzero.sdk.tracking.metrics.PauseTrackerEvent;
import jakarta.annotation.Nullable;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.IntStream;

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
 * Batch interceptors can manage resources such as a database transaction around the message consumer.
 * When a batch reaches the exclusive upper index, the interceptors finish before the tracker waits for a position
 * reset. An exception escaping the interceptor chain stops the tracker.
 */
@Slf4j
public class DefaultTracker implements Runnable, Registration {
    static final Duration TRACKER_THREAD_STOP_TIMEOUT = Duration.ofSeconds(1);
    /** Deadline shared by the cancellations that the current thread performs inside {@link #cancelBefore}. */
    private static final ThreadLocal<Long> sharedStopDeadline = new ThreadLocal<>();


    private static final ThreadGroup threadGroup = new ThreadGroup("DefaultTracker");
    private static final int[] FULL_SEGMENT = new int[]{0, SegmentRange.MAX_SEGMENT};
    private static final Duration suspendedPollDelay = Duration.ofSeconds(10);

    private final Consumer<List<SerializedMessage>> consumer;
    private final Tracker tracker;
    private final Consumer<MessageBatch> processor;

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
    /** Set when the consumer is stopped as a whole, unlike a stop of only this tracker. */
    private volatile boolean consumerCancelled;
    private final AtomicBoolean cancellationCompleted = new AtomicBoolean();
    private final AtomicBoolean disconnectRequested = new AtomicBoolean();
    private final CompletableFuture<Void> termination = new CompletableFuture<>();
    private boolean suspendAfterBatch;
    private volatile Long lastProcessedIndex;
    // Tracker-thread only. Never retain the batch or infer a completed store from lastProcessedIndex.
    private final boolean isolateReplay;
    private Long replayIndex;
    private boolean fetchingReplay;
    private CompletableFuture<Void> replayCompletion;
    private boolean lastStoredBatchCaughtUp;

    private volatile boolean processing;
    /** The batch that is being processed, only set until its processing stack has unwound. */
    private volatile MessageBatch activeBatch;
    // Accessed only on the tracker thread while the batch interceptor stack is active.
    private boolean incompleteBatch;
    private Long processedPrefix;
    private volatile long handlerRemovalsBeforeBatch;
    /** Set when a configured shutdown budget ran out for this tracker; later cancellations then no longer wait. */
    private volatile boolean stopBudgetExhausted;
    private volatile boolean exiting;

    private static final ThreadLocal<DefaultTracker> currentWorker = new ThreadLocal<>();

    /**
     * Returns a registration for the tracker that runs on the calling thread, or empty outside a tracker thread.
     * <p>
     * Cancelling it stops only that tracker: it fetches no further batch, a batch that is already processing
     * finishes and keeps its position, and the caller does not wait for the tracker thread. Other trackers,
     * including other threads of the same consumer, keep running. The registration may be cancelled from any thread.
     */
    public static Optional<Registration> currentTracker() {
        DefaultTracker worker = currentWorker.get();
        return worker == null ? Optional.empty() : Optional.of(worker::stopWithoutWaiting);
    }

    /**
     * Returns the logically completed part of a batch for an interceptor running on the tracker thread.
     * Null means processing stopped without completing any input. This describes handling, not a durable
     * position acknowledgement. Interceptors running outside the matching tracker batch receive their original batch.
     */
    public static MessageBatch completedBatch(Tracker tracker, MessageBatch batch) {
        DefaultTracker worker = currentWorker.get();
        if (worker == null || worker.tracker != tracker || worker.activeBatch == null || !worker.incompleteBatch) {
            return batch;
        }
        Long prefix = worker.processedPrefix;
        if (prefix == null) {
            return null;
        }
        return new MessageBatch(batch.getSegment(), batch.getMessages().stream()
                .filter(m -> m.getIndex() != null && m.getIndex() <= prefix).toList(),
                                prefix, batch.getPosition(), false);
    }

    private void stopWithoutWaiting() {
        requestCancellation();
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
        return start(consumer, messageType, topic, trackerConfig, fluxzero.client(),
                     ApplicationProperties.getDefaultDeliveryGuarantee(fluxzero.propertySource()));
    }

    /**
     * Starts one or more trackers. Messages will be passed to the given consumer. Once the consumer is done the
     * position of the tracker is automatically updated.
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
        List<DefaultTracker> trackers = IntStream.range(0, config.getThreads())
                .mapToObj(i -> new DefaultTracker(consumer, config, new Tracker(
                        config.getTrackerIdFactory().apply(client), messageType, topic, config, null),
                                                  client.forNamespace(config.getNamespace())
                                                          .getTrackingClient(messageType, topic), disconnectGuarantee)).toList();
        for (int i = 0; i < trackers.size(); i++) {
            new Thread(threadGroup, trackers.get(i),
                       format("%s%s-%d", config.getName(),
                              config.getName().contains(messageType.name()) ? "" : "-" + messageType, i)).start();
        }
        Registration registration = new WorkerGroup(trackers);
        client.beforeShutdown(registration::cancel);
        return registration;
    }

    /**
     * Starts one or more trackers that consume messages using the provided trackingClient and process them using the
     * provided consumer. Each tracker operates in its own thread, and their positions are managed automatically upon
     * processing the messages.
     */
    public static Registration start(Consumer<List<SerializedMessage>> consumer, ConsumerConfiguration config,
                                     TrackingClient trackingClient) {
        List<DefaultTracker> trackers = IntStream.range(0, config.getThreads())
                .mapToObj(i -> new DefaultTracker(consumer, config, new Tracker(
                        UUID.randomUUID().toString(), trackingClient.getMessageType(), trackingClient.getTopic(),
                        config, null), trackingClient, Guarantee.DEFAULT)).toList();
        for (int i = 0; i < trackers.size(); i++) {
            new Thread(threadGroup, trackers.get(i),
                       format("%s%s-%d", config.getName(),
                              config.getName().contains(trackingClient.getMessageType().name()) ? "" :
                                      "-" + trackingClient.getMessageType(), i)).start();
        }
        return new WorkerGroup(trackers);
    }

    /**
     * Runs the given cancellations with one shared deadline. Every tracker registration that the current thread
     * cancels inside {@code cancellations} waits until that deadline for a batch that is already processing, instead
     * of each getting its own one-second wait. Used when an application shuts down with a configured tracking
     * shutdown timeout.
     *
     * @param deadlineNanos the deadline as a {@link System#nanoTime()} value
     * @param cancellations cancels one or more tracker registrations on the calling thread
     */
    public static void cancelBefore(long deadlineNanos, Runnable cancellations) {
        Long previous = sharedStopDeadline.get();
        sharedStopDeadline.set(deadlineNanos);
        try {
            cancellations.run();
        } finally {
            if (previous == null) {
                sharedStopDeadline.remove();
            } else {
                sharedStopDeadline.set(previous);
            }
        }
    }

    private static long threadStopDeadline() {
        Long shared = sharedStopDeadline.get();
        return shared != null ? shared : System.nanoTime() + TRACKER_THREAD_STOP_TIMEOUT.toNanos();
    }

    /** Internal marker for batch callbacks whose handler registrations may be released during cancellation. */
    @FunctionalInterface
    public interface HandlerConsumer extends Consumer<List<SerializedMessage>> {
        /**
         * Returns how often handlers were removed while this consumer could be using them. A batch during which this
         * number changes was not necessarily handled by all handlers.
         */
        default long handlerRemovals() {
            return 0L;
        }
    }

    /** A tracker registration with a local lifecycle query that performs no Runtime I/O. */
    public interface TrackerRegistration extends Registration {
        /** True while all registered tracker workers are running and have not been asked to stop. */
        boolean isRunning();

        /**
         * Cancels like {@link #cancel()}, while the caller keeps the handlers available until active batches finish.
         * A batch from which this is called then still stores its position, unless other handlers were removed during
         * that batch. The batch cannot finish before cancellation returns, so it would otherwise be delivered again
         * after every restart.
         */
        default void cancelKeepingHandlers() {
            cancel();
        }

        /**
         * Asks the trackers to fetch no further batch, without waiting for them. A batch that is already processing
         * continues; {@link #cancel()} still waits for it and releases the trackers.
         */
        default void stopFetching() {
        }

        /** True when none of the tracker threads is running anymore. A local query without Runtime I/O. */
        default boolean hasStopped() {
            return !isRunning();
        }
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
            cancel(false);
        }

        @Override
        public void cancelKeepingHandlers() {
            cancel(true);
        }

        private void cancel(boolean handlersKept) {
            // Stop every tracker from fetching another batch before awaiting any batch that is already processing.
            stopFetching();
            long threadStopDeadline = threadStopDeadline();
            trackers.forEach(tracker -> tracker.awaitCancellation(threadStopDeadline, handlersKept));
        }

        @Override
        public void stopFetching() {
            trackers.forEach(tracker -> {
                tracker.consumerCancelled = true;
                tracker.requestCancellation();
            });
        }

        @Override
        public boolean hasStopped() {
            for (var tracker : trackers) {
                Thread trackerThread = tracker.thread.get();
                if (trackerThread != null && trackerThread.isAlive()) {
                    return false;
                }
            }
            return true;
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
        this.isolateReplay = autoStorePosition && !config.clientControlledIndex()
                             && trackingClient instanceof WebsocketTrackingClient ws && ws.hasReplaySessions();
        this.flowRegulator = config.getFlowRegulator();
        this.metricsGateway = Fluxzero.getOptionally().map(AutomaticMetrics::forMonitor).orElse(null);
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
                return;
            }
            Tracker.current.set(tracker);
            currentWorker.set(this);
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
                    // Let batch interceptors finish before waiting (possibly indefinitely) for a position reset.
                    if (suspendAfterBatch) {
                        suspendAfterBatch = false;
                        suspendUntilReset(lastProcessedIndex);
                        continue;
                    }
                    pauseFetchIfNeeded();
                    if (running.get()) {
                        if (replayIndex == null) {
                            processFetchedBatch(fetch(lastProcessedIndex));
                        } else {
                            processReplay();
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

    static CompletableFuture<Void> replayCompletion(WebsocketTrackingClient client, Read read) {
        DefaultTracker worker = currentWorker.get();
        if (worker == null || !worker.fetchingReplay || worker.trackingClient != client
            || !worker.replayIndex.equals(read.getLastIndex()) || read.getMaxSize() <= 0
            || read.isClientControlledIndex() || !worker.tracker.getTrackerId().equals(read.getTrackerId())
            || !worker.tracker.getName().equals(read.getConsumer())) {
            return null;
        }
        if (worker.replayCompletion == null) {
            worker.replayCompletion = new CompletableFuture<>();
        }
        return worker.replayCompletion;
    }

    private void processReplay() {
        try {
            MessageBatch batch;
            fetchingReplay = true;
            try {
                batch = fetch(lastProcessedIndex);
            } finally {
                fetchingReplay = false;
                replayIndex = null;
            }
            processFetchedBatch(batch);
        } finally {
            // Closing the peer can release a segment on the server. Keep it through the handler,
            // interceptor unwind and synchronous position acknowledgement, even for an empty batch.
            releaseReplaySession();
        }
    }

    private void releaseReplaySession() {
        if (replayCompletion != null) {
            replayCompletion.complete(null);
            replayCompletion = null;
        }
    }

    private void processFetchedBatch(MessageBatch batch) {
        if (batch == null) {
            return;
        }
        handlerRemovalsBeforeBatch = handlerRemovals();
        activeBatch = batch;
        Tracker.current.set(tracker.withMessageBatch(batch));
        try {
            processor.accept(batch);
        } finally {
            // Keep the original batch through interceptor unwind, but not during flow control or the next long poll.
            activeBatch = null;
            incompleteBatch = false;
            processedPrefix = null;
            Tracker.current.set(tracker);
            ThreadLocalContext.discardStaleSnapshot();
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
        replayIndex = null;
        lastStoredBatchCaughtUp = false;
        try {
            processing = false;
            trackingClient.disconnectTracker(tracker.getName(), tracker.getTrackerId(), false, disconnectGuarantee);
            releaseReplaySession();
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
                    Thread.sleep(suspendedPollDelay.toMillis());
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
                        releaseReplaySession();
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
                incompleteBatch = true;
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
                suspendAfterBatch = true;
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
                diagnosticFailure = e;
                log.error(
                        "Consumer {} failed to handle batch of {} messages at index {} and did not handle exception. "
                        + "Consumer will be updated to the last processed index and then stopped.",
                        tracker.getName(), messages.size(), e.getMessageIndex());
                incompleteBatch = true;
                processedPrefix = messages.stream().map(SerializedMessage::getIndex)
                        .filter(i -> e.getMessageIndex() != null && i != null && i < e.getMessageIndex())
                        .max(naturalOrder()).orElse(null);
                storePosition(processedPrefix, messageBatch.getSegment());
                cancelAndDisconnect();
                return;
            } catch (Exception e) {
                diagnosticFailure = e;
                incompleteBatch = true;
                processedPrefix = null;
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
            if (autoStorePosition && !missedByRemovedHandler()) {
                Tracker current = Tracker.current.get();
                if (current != null && current.requiresPositionAcknowledgement()) {
                    if (storePositionSynchronously(index, segment)) {
                        current.positionStored(index);
                    }
                } else if (tracker.getConfiguration().clientControlledIndex()) {
                    storeClientControlledPosition(index, segment);
                } else {
                    storePositionSynchronously(index, segment);
                }
            }
        }
    }

    /**
     * True if the consumer stops while a handler was removed during this batch. That handler did not receive the rest
     * of the batch, and no later batch follows for the remaining handlers, so the batch must stay eligible for replay.
     * While the consumer keeps running, a removed handler deliberately misses the rest of the batch.
     */
    private boolean missedByRemovedHandler() {
        return consumerCancelled && handlerRemovals() != handlerRemovalsBeforeBatch;
    }

    private boolean storePositionSynchronously(Long index, int[] segment) {
        boolean stored = Boolean.TRUE.equals(retryOnFailure(
                () -> {
                    try {
                        trackingClient.storePosition(tracker.getName(), segment, index).get();
                        return true;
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
                }, retryDelay, e2 -> running.get()));
        if (stored && isolateReplay) {
            Tracker current = Tracker.current.get();
            MessageBatch batch = current == null ? null : current.getMessageBatch();
            boolean confirmed = batch != null && !batch.isConsumerFilterRequired()
                                && index.equals(batch.getLastIndex()) && segment != null && segment.length == 2
                                && segment[0] < segment[1] && Arrays.equals(segment, batch.getSegment());
            // A live tracker can fill a single page during a burst. Give it one ordinary read to drain it
            // before joining busy replays. A tracker starting with a backlog can switch immediately.
            replayIndex = confirmed && !batch.isCaughtUp() && !lastStoredBatchCaughtUp ? index : null;
            lastStoredBatchCaughtUp = confirmed && batch.isCaughtUp();
        }
        return stored;
    }

    private void storeClientControlledPosition(Long index, int[] segment) {
        try {
            trackingClient.storePosition(tracker.getName(), segment, index, Guarantee.SENT)
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            logFailedClientControlledStorePosition(index, segment, error);
                        }
                    });
        } catch (Exception e) {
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
                trackingClient.disconnectTerminatedTracker(tracker.getName(), tracker.getTrackerId(), guarantee);
            } catch (Exception e) {
                disconnectRequested.set(false);
                log.warn("Failed to release tracker {}, consumer {}", tracker.getTrackerId(), tracker.getName(), e);
            } finally {
                if (interrupted) {
                    currentThread().interrupt();
                }
            }
        }
    }

    @SuppressWarnings("BusyWait")
    @Override
    public void cancel() {
        requestCancellation();
        awaitCancellation(threadStopDeadline(), false);
    }

    private void requestCancellation() {
        if (cancellationRequested.compareAndSet(false, true)) {
            running.set(false);
            Thread trackerThread = thread.get();
            if (!currentThread().equals(trackerThread) && !processing) {
                // Interrupt message fetching. A batch that is already processing remains uninterrupted and can finish.
                try {
                    ofNullable(trackerThread).ifPresent(Thread::interrupt);
                } catch (Throwable e) {
                    log.warn("Not allowed to cancel tracker {}", tracker.getName(), e);
                }
            }
        }
    }

    private void awaitCancellation(long threadStopDeadline, boolean handlersKept) {
        Thread trackerThread = thread.get();
        if (stopBudgetExhausted) {
            // The application's shutdown budget is spent: the client closing afterwards must not wait once more.
            return;
        }
        try {
            if (trackerThread != null && !currentThread().equals(trackerThread)) {
                long remainingNanos = threadStopDeadline - System.nanoTime();
                if (remainingNanos > 0L) {
                    trackerThread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                }
                if (trackerThread.isAlive()) {
                    log.warn("Tracker thread {} did not stop in time after cancellation. Continuing shutdown so "
                             + "the client can release its resources", trackerThread.getName());
                    stopBudgetExhausted = sharedStopDeadline.get() != null;
                }
            }
        } catch (InterruptedException e) {
            currentThread().interrupt();
        } finally {
            if (trackerThread != null && trackerThread.isAlive()) {
                if (processing && consumer instanceof HandlerConsumer
                    && !(handlersKept && isCalledFromActiveBatch(trackerThread))) {
                    // Handler resources may now be released. Keep the uncertain batch eligible for replay.
                    autoStorePosition = false;
                }
                termination.thenRun(this::completeCancellation);
            } else {
                completeCancellation();
            }
        }
    }

    private boolean isCalledFromActiveBatch(Thread trackerThread) {
        if (currentThread().equals(trackerThread)) {
            return true;
        }
        // Handlers may run on a worker thread that carries the context of the batch.
        Tracker current = Tracker.current.get();
        MessageBatch batch = activeBatch;
        return current != null && batch != null && current.getMessageBatch() == batch;
    }

    private long handlerRemovals() {
        return consumer instanceof HandlerConsumer handlers ? handlers.handlerRemovals() : 0L;
    }

    private void completeCancellation() {
        if (cancellationCompleted.compareAndSet(false, true)) {
            //signal batch interceptors that this tracker goes away
            tracker.getConfiguration().getBatchInterceptors().forEach(i -> {
                try {
                    i.shutdown(tracker);
                } catch (Exception e) {
                    log.warn("Failed to stop batch interceptor {}", i, e);
                }
            });
        }
    }

}
