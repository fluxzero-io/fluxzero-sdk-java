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

package io.fluxzero.common.tracking;

import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.jfr.FluxzeroJfr;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.fluxzero.common.ConsistentHashing.computeSegment;
import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.common.api.tracking.Position.newPosition;
import static io.fluxzero.common.api.tracking.SegmentRange.MAX_SEGMENT;
import static java.lang.System.currentTimeMillis;
import static java.util.Collections.emptyList;
import static java.util.Optional.ofNullable;

/**
 * Streaming strategy that allows multiple clients to concurrently consume a message stream. Messages are routed to
 * clients based on the value of their segment. Each connected client handles a distinct range of segments.
 * <p>
 * Message segments are determined by the clients that publish the messages (usually based on the consistent hash of
 * some routing key, like the value of a user id).
 * <p>
 * If a client joins or leaves the cluster the segment range mapped to each client is recalculated so messages may get
 * routed differently than before.
 * <p>
 * Clients can safely join or leave the cluster at any time. The strategy guarantees that a message is not consumed by
 * more than one client.
 */
@Slf4j
public class DefaultTrackingStrategy implements TrackingStrategy {

    /** Default look-back applied when a consumer has no stored or client-controlled position. */
    public static final Duration DEFAULT_INITIAL_POSITION_LAG = Duration.ofSeconds(1);

    private final MessageStore source;
    private final PositionStore positionStore;
    private final TaskScheduler scheduler;
    private final int segments;
    private final String traceMessageType;
    private final String traceComponent;
    private final long initialPositionLagMillis;
    private final ConcurrentHashMap<Tracker, WaitingTracker> waitingTrackers = new ConcurrentHashMap<>();
    /**
     * The latest request of every tracker, kept after it completes for as long as the tracker is connected. A
     * tracker is equal to itself across connections and its requests may arrive on any of them, so this is what
     * tells which connection a tracker currently belongs to, and whether work that is underway for a tracker is
     * still the tracker's latest. The cluster and the waiting trackers of a tracker only change while holding its
     * entry here, and only on behalf of that latest request.
     */
    private final ConcurrentHashMap<Tracker, TrackerRequest<?>> latestRequests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TrackerCluster> clusters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<FilterScope, FilterState> consumerFilters = new ConcurrentHashMap<>();
    private final AtomicBoolean updateNotificationPending = new AtomicBoolean();
    private final AtomicBoolean updateNotificationRunning = new AtomicBoolean();
    private final AtomicLong updateNotificationVersion = new AtomicLong();
    private final AtomicLong updateNotificationPendingSinceNanos = new AtomicLong();
    private final Registration sourceRegistration;

    private volatile boolean stopped;
    private final ReentrantReadWriteLock handoverLock = new ReentrantReadWriteLock(true);
    private volatile boolean frozenForHandover;

    /**
     * Freezes ownership before an elected Runtime relinquishes its lease. Concurrent admitted reads finish
     * registering before the snapshot; later reads remain retryable. Socket cleanup cannot erase frozen claims.
     * The caller must persist this snapshot before making the successor available.
     */
    public List<TrackerClaim> freezeForHandover() {
        return freezeForHandover(Duration.ofSeconds(5));
    }

    /**
     * Freezes ownership, allowing at most {@code timeout} for an admitted storage scan to release its lock.
     * Failure leaves the caller responsible for retaining leadership or treating shutdown as a failed handover.
     */
    public List<TrackerClaim> freezeForHandover(Duration timeout) {
        try {
            if (!handoverLock.writeLock().tryLock(timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("Timed out waiting for admitted tracking reads to finish");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while freezing tracking ownership", e);
        }
        try {
            frozenForHandover = true;
            // Pending long polls are Runtime requests, not batches running in a client. Cancel them without
            // disconnecting the active owners whose reservations the successor still needs.
            closeOpenRequests(t -> true, false);
            return clusters.values().stream().flatMap(c -> c.activeClaims().stream()).toList();
        } finally {
            handoverLock.writeLock().unlock();
        }
    }

    /** Restores exact active ranges before any successor read is admitted. */
    public void restoreClaims(List<TrackerClaim> claims) {
        handoverLock.writeLock().lock();
        try {
            if (frozenForHandover || !clusters.isEmpty()) {
                throw new IllegalStateException("Reservations must be restored before tracking starts");
            }
            var restored = claims.stream().collect(java.util.stream.Collectors.groupingBy(TrackerClaim::consumer))
                    .entrySet().stream().collect(java.util.stream.Collectors.toMap(
                            java.util.Map.Entry::getKey, entry -> TrackerCluster.restore(segments, entry.getValue())));
            clusters.putAll(restored);
        } finally {
            handoverLock.writeLock().unlock();
        }
    }

    public DefaultTrackingStrategy(MessageStore source, PositionStore positionStore) {
        this(source, positionStore, DEFAULT_INITIAL_POSITION_LAG);
    }

    /**
     * Creates a tracking strategy with a configurable look-back for consumers without a stored position.
     *
     * @param source                 source message log
     * @param positionStore          consumer position store
     * @param initialPositionLag     duration subtracted from the current time for a new consumer
     */
    public DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, Duration initialPositionLag) {
        this(source, positionStore, new InMemoryTaskScheduler(
                "tracking-scheduler-%s".formatted(source),
                newWorkerPool("tracking-worker-%s".formatted(source), 8)), MAX_SEGMENT, initialPositionLag, null);
    }

    /**
     * Creates a strategy whose JFR batch metrics identify the logical message log.
     *
     * @param traceMessageType logical message type used only while batch recording is enabled
     */
    public DefaultTrackingStrategy(
            MessageStore source, PositionStore positionStore, String traceMessageType) {
        this(source, positionStore, new InMemoryTaskScheduler(
                "tracking-scheduler-%s".formatted(source),
                newWorkerPool("tracking-worker-%s".formatted(source), 8)),
             MAX_SEGMENT, DEFAULT_INITIAL_POSITION_LAG, traceMessageType);
    }

    public DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, TaskScheduler scheduler) {
        this(source, positionStore, scheduler, DEFAULT_INITIAL_POSITION_LAG);
    }

    protected DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, TaskScheduler scheduler,
                                      Duration initialPositionLag) {
        this(source, positionStore, scheduler, MAX_SEGMENT, initialPositionLag, null);
    }

    protected DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, TaskScheduler scheduler,
                                      int segments) {
        this(source, positionStore, scheduler, segments, DEFAULT_INITIAL_POSITION_LAG, null);
    }

    protected DefaultTrackingStrategy(
            MessageStore source, PositionStore positionStore, TaskScheduler scheduler,
            int segments, String traceMessageType) {
        this(source, positionStore, scheduler, segments, DEFAULT_INITIAL_POSITION_LAG, traceMessageType);
    }

    protected DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, TaskScheduler scheduler,
                                      int segments, Duration initialPositionLag) {
        this(source, positionStore, scheduler, segments, initialPositionLag, null);
    }

    private DefaultTrackingStrategy(MessageStore source, PositionStore positionStore, TaskScheduler scheduler,
                                    int segments, Duration initialPositionLag, String traceMessageType) {
        this.source = source;
        this.positionStore = positionStore;
        this.scheduler = scheduler;
        this.segments = segments;
        if (initialPositionLag == null || initialPositionLag.isNegative()) {
            throw new IllegalArgumentException("initialPositionLag must be non-negative");
        }
        this.initialPositionLagMillis = initialPositionLag.toMillis();
        this.traceMessageType = traceMessageType;
        this.traceComponent = "COMMAND".equals(traceMessageType)
                ? "runtime.tracking-strategy.COMMAND"
                : "RESULT".equals(traceMessageType)
                        ? "runtime.tracking-strategy.RESULT" : null;
        sourceRegistration = source.registerMonitor(this::onUpdate);
        purgeCeasedTrackers(Duration.ofSeconds(2));
    }

    @Override
    public CompletableFuture<MessageBatch> getBatch(Tracker tracker) {
        FilterScope scope = tracker instanceof WebSocketTracker socket && socket.getConsumerFilter() != null
                ? FilterScope.of(socket) : null;
        FilterState filter = null;
        if (scope != null) {
            WebSocketTracker socket = (WebSocketTracker) tracker;
            boolean updateOnly = socket.getMaxSize() == 0;
            filter = consumerFilters.compute(scope, (key, state) -> {
                FilterState result = state == null ? new FilterState() : state;
                result.update(socket.getConsumerFilter());
                if (updateOnly) {
                    // A refresh can overtake the first read on another connection. Retain its high-water mark
                    // until that read claims ownership, with bounded retention if the consumer never starts.
                    result.retainUntil = currentTimeMillis() + Duration.ofHours(1).toMillis();
                } else {
                    result.admissions++;
                }
                return result;
            });
            if (updateOnly) {
                return CompletableFuture.completedFuture(finalEmptyBatch());
            }
            tracker = socket.withConsumerFilterPredicate(filter);
        }
        try {
            if (tracker instanceof WebSocketTracker socket && socket.getConsumerFilter() != null
                && socket.getConsumerFilter().referenceOnly() && !filter.knows(socket.getConsumerFilter())) {
                return CompletableFuture.completedFuture(MessageBatch.requireConsumerFilter());
            }
            TrackerRequest<MessageBatch> request = openRequest(tracker, Function.identity());
            getBatch(tracker, request);
            return request.future();
        } finally {
            if (scope != null) {
                consumerFilters.computeIfPresent(scope, (key, state) -> {
                    state.admissions--;
                    return state.admissions == 0 && state.retainUntil <= currentTimeMillis()
                           && !hasFilterScope(key) ? null : state;
                });
            }
        }
    }

    protected void getBatch(Tracker tracker, TrackerRequest<MessageBatch> request) {
        handoverLock.readLock().lock();
        try {
            if (frozenForHandover) {
                cancelRequest(tracker, request);
                return;
            }
            if (request.isDone()) {
                return;
            }
            int[] newSegment = claimSegmentRange(tracker, request);
            if (newSegment == null || request.isDone()) {
                // A later request of this tracker or a disconnect took over, and answers this request.
                return;
            }
            try {
                if (newSegment[0] == newSegment[1]) {
                    waitForMessages(tracker, new MessageBatch(newSegment, emptyList(), null, newPosition(), true),
                                    request);
                    return;
                }
                int batchSize = adjustMaxSize(tracker, tracker.getMaxSize());

                long updateVersion = updateNotificationVersion.get();
                MessageStoreBatch batch;
                Position position;
                do {
                    position = position(tracker, newSegment);
                    batch = scanBatch(newSegment, position, batchSize, tracker.getMaxBytes(),
                                      filterPredicate(newSegment, position, tracker),
                                      tracker.includeDocumentTombstones());

                    if (batch.scannedSize() > 0 && batch.messages().isEmpty()) {
                        long batchIndex = batch.lastScannedIndex();

                        if (batchIndex < indexFromMillis(System.currentTimeMillis() - tracker.maxScanLookBack())) {
                            //if the index is old, send back an empty batch.
                            // Prevents rushing through potentially billions of messages
                            MessageBatch emptyBatch =
                                    new MessageBatch(newSegment, batch.messages(), batchIndex, position, false);
                            completeRequest(tracker, request, emptyBatch);
                            return;
                        } else {
                            //update stored position and tracker, otherwise client may stay endlessly waiting
                            positionStore.storePosition(tracker.getConsumerName(), newSegment, batchIndex);
                            tracker = tracker.withLastTrackerIndex(batchIndex);
                        }
                    }
                } while (batch.scannedSize() > 0 && batch.messages().isEmpty() && !tracker.hasMissedDeadline());

                if (batch.messages().isEmpty()) {
                    MessageBatch messageBatch =
                            new MessageBatch(newSegment, batch.messages(), batch.lastScannedIndex(), position, true);
                    /*
                     * A new consumer starts shortly before the current wall clock. Pin that boundary while this
                     * long-poll request waits. Recomputing it after every update would make the boundary move forward and
                     * could skip messages that arrived during a long or high-volume first publication.
                     */
                    Tracker waitingTracker = tracker.getLastTrackerIndex() == null
                            ? position.lowestIndexForSegment(newSegment)
                                    .map(tracker::withLastTrackerIndex)
                                    .orElse(tracker)
                            : tracker;
                    waitForMessages(waitingTracker, messageBatch, request);
                    if (updateVersion < updateNotificationVersion.get()) {
                        var task = waitingTrackers.get(waitingTracker);
                        if (task != null && task.tracker == waitingTracker && task.request == request) {
                            task.run();
                        }
                    }
                } else {
                    MessageBatch messageBatch = new MessageBatch(
                            newSegment, batch.messages(),
                            batch.byteLimited() ? getLastIndex(batch.messages()) : batch.lastScannedIndex(), position,
                            !batch.byteLimited() && batch.scannedSize() < batchSize);
                    completeRequest(tracker, request, messageBatch);
                }
            } catch (Throwable e) {
                log.error("Failed to get a batch for tracker {}", tracker, e);
                waitForMessages(tracker, new MessageBatch(newSegment, emptyList(), null, newPosition(), false),
                                request);
            }

        } finally {
            handoverLock.readLock().unlock();
        }
    }

    @Override
    public CompletableFuture<ClaimResult> claimSegment(Tracker tracker) {
        TrackerRequest<ClaimResult> request = openRequest(
                tracker, batch -> new ClaimResult(batch.getPosition(), batch.getSegment()));
        claimSegment(tracker, request);
        return request.future();
    }

    protected void claimSegment(Tracker tracker, TrackerRequest<ClaimResult> request) {
        handoverLock.readLock().lock();
        try {
            if (frozenForHandover) {
                cancelRequest(tracker, request);
                return;
            }
            if (request.isDone()) {
                return;
            }
            int[] newSegment = claimSegmentRange(tracker, request);
            if (newSegment == null || request.isDone()) {
                // A later request of this tracker or a disconnect took over, and answers this request.
                return;
            }
            if (newSegment[0] == newSegment[1]) {
                waitForUpdate(tracker, new MessageBatch(newSegment, emptyList(), null, newPosition(), true),
                              () -> claimSegment(tracker, request), request);
            } else {
                completeRequest(tracker, request, new MessageBatch(newSegment, emptyList(), null,
                                                                   position(tracker, newSegment), true));
            }

        } finally {
            handoverLock.readLock().unlock();
        }
    }

    protected List<SerializedMessage> getBatch(int[] segment, Position position, int batchSize) {
        return source.getBatch(position.lowestIndexForSegment(segment).orElse(null), batchSize);
    }

    protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                          Predicate<? super SerializedMessage> filter) {
        return scanBatchFromSource(segment, position, batchSize, maxBytes, filter, false);
    }

    protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                          Predicate<? super SerializedMessage> filter,
                                          boolean includeDocumentTombstones) {
        if (!includeDocumentTombstones) {
            return scanBatch(segment, position, batchSize, maxBytes, filter);
        }
        return scanBatchFromSource(segment, position, batchSize, maxBytes, filter, true);
    }

    private MessageStoreBatch scanBatchFromSource(
            int[] segment, Position position, int batchSize, long maxBytes,
            Predicate<? super SerializedMessage> filter, boolean includeDocumentTombstones) {
        FluxzeroJfr.Batch event = startTrackingBatch("message-scan", 0);
        if (event == null) {
            return includeDocumentTombstones
                    ? source.scanBatch(position.lowestIndexForSegment(segment).orElse(null), batchSize, false,
                                       maxBytes, filter, true)
                    : source.scanBatch(position.lowestIndexForSegment(segment).orElse(null), batchSize, false,
                                       maxBytes, filter);
        }
        long started = System.nanoTime();
        try {
            MessageStoreBatch result = includeDocumentTombstones
                    ? source.scanBatch(
                            position.lowestIndexForSegment(segment).orElse(null), batchSize, false,
                            maxBytes, filter, true)
                    : source.scanBatch(
                            position.lowestIndexForSegment(segment).orElse(null), batchSize, false,
                            maxBytes, filter);
            event.itemCount = result.scannedSize();
            event.outputItemCount = result.messages().size();
            event.storageNanos = System.nanoTime() - started;
            FluxzeroJfr.finish(event, null);
            return result;
        } catch (RuntimeException | Error failure) {
            event.storageNanos = System.nanoTime() - started;
            FluxzeroJfr.finish(event, failure);
            throw failure;
        }
    }

    protected void waitForMessages(Tracker tracker, MessageBatch emptyBatch) {
        waitForMessages(tracker, emptyBatch, currentOrOpenRequest(tracker));
    }

    protected void waitForMessages(Tracker tracker, MessageBatch emptyBatch, TrackerRequest<MessageBatch> request) {
        waitForUpdate(tracker, emptyBatch, () -> getBatch(tracker, request), request);
    }

    protected void waitForUpdate(Tracker tracker, MessageBatch emptyBatch, Runnable followUp) {
        waitForUpdate(tracker, emptyBatch, followUp, currentOrOpenRequest(tracker));
    }

    protected void waitForUpdate(Tracker tracker, MessageBatch emptyBatch, Runnable followUp,
                                 TrackerRequest<?> request) {
        if (request.isDone()) {
            return;
        }
        if (tracker.hasMissedDeadline()) {
            completeRequest(tracker, request, emptyBatch);
            return;
        }
        AtomicBoolean deadlineExpired = new AtomicBoolean();
        Registration scheduleToken = scheduler.schedule(tracker.getDeadline(), () -> {
            deadlineExpired.set(true);
            expireWaitingRequest(tracker, request, emptyBatch);
        });
        WaitingTracker waiting = new WaitingTracker(tracker, request, scheduleToken, followUp,
                                                     updateNotificationVersion.get());
        var previousCluster = new AtomicReference<TrackerCluster>();
        var trackerCluster = new AtomicReference<TrackerCluster>();
        var existing = new AtomicReference<WaitingTracker>();
        boolean registered = whileLatest(tracker, request, () -> {
            TrackerCluster cluster = clusters.computeIfPresent(tracker.getConsumerName(), (p, c) -> {
                previousCluster.set(c);
                return c.contains(tracker) ? c.withWaitingTracker(tracker) : c;
            });
            if (cluster != null && cluster.contains(tracker)) {
                trackerCluster.set(cluster);
                existing.set(waitingTrackers.put(tracker, waiting));
            }
        });
        if (!registered) {
            // A later request of this tracker or a disconnect took over, and answers this request.
            scheduleToken.cancel();
            return;
        }
        if (trackerCluster.get() == null) {
            // this tracker has already been removed from the cluster
            scheduleToken.cancel();
            cancelRequest(tracker, request);
            return;
        }
        if (existing.get() != null) {
            log.warn("Tracker replaced another waiting tracker. This should normally not happen. New tracker: {}",
                     tracker);
            existing.get().scheduleToken.cancel();
            completeRequest(existing.get().tracker, existing.get().request, emptyBatch);
        }
        // A scheduler may run the deadline before schedule() returns or before the waiter is published.
        if (deadlineExpired.get()) {
            expireWaitingRequest(tracker, request, emptyBatch);
        }
        // A rebalance may have notified this tracker before its waiter was published. Recheck its assignment
        // after publication so already available work does not depend on another message or the poll deadline.
        TrackerCluster currentCluster = clusters.get(tracker.getConsumerName());
        if (currentCluster != null && currentCluster.contains(tracker)
            && !Objects.deepEquals(emptyBatch.getSegment(), currentCluster.getSegment(tracker))) {
            waiting.run();
        }
        // Releasing an active reservation can assign work to peers that already published their waiters.
        // Notify outside the cluster mutation, and only for changed assignments: waking every empty reader here
        // would recursively re-enter the same scan/wait path even when the cluster is stable.
        wakeReassignedPeers(tracker, previousCluster.get(), trackerCluster.get());
    }

    protected Position position(Tracker tracker, int[] segment) {
        if (tracker.clientControlledIndex()) {
            return new Position(segment, ofNullable(tracker.getLastTrackerIndex())
                    .orElseGet(() -> initialPositionIndex()));
        }
        Position position = positionStore.position(tracker.getConsumerName());
        if (position.isNew(segment)) {
            return new Position(segment, ofNullable(tracker.getLastTrackerIndex())
                    .orElseGet(() -> initialPositionIndex()));
        }
        if (tracker.singleTracker()) {
            return ofNullable(tracker.getLastTrackerIndex()).map(
                    lastIndex -> new Position(segment, lastIndex).merge(position)).orElse(position);
        } else {
            return position;
        }
    }

    private long initialPositionIndex() {
        return indexFromMillis(currentTimeMillis() - initialPositionLagMillis);
    }

    protected List<SerializedMessage> filter(List<SerializedMessage> messages, int[] segmentRange,
                                             Position position, Tracker tracker) {
        List<SerializedMessage> result = null;
        Predicate<SerializedMessage> predicate = filterPredicate(segmentRange, position, tracker);
        for (int i = 0; i < messages.size(); i++) {
            SerializedMessage message = messages.get(i);
            if (predicate.test(message)) {
                if (result == null) {
                    result = new ArrayList<>(messages.size() - i);
                }
                result.add(message);
            }
        }
        return result == null ? emptyList() : result;
    }

    protected Predicate<SerializedMessage> filterPredicate(int[] segmentRange, Position position, Tracker tracker) {
        return message -> {
            SerializedMessage segmentedMessage = ensureMessageSegment(message);
            return tracker.canHandle(segmentedMessage, segmentRange)
                   && (tracker.ignoreSegment() || position.isNewMessage(segmentedMessage));
        };
    }

    protected SerializedMessage ensureMessageSegment(SerializedMessage message) {
        message.setSegment(message.getSegment() == null ? computeSegment(
                message.getMessageId(), segments) : message.getSegment() % segments);
        return message;
    }

    protected int adjustMaxSize(Tracker tracker, int maxSize) {
        return ofNullable(clusters.get(tracker.getConsumerName()))
                .map(cluster -> cluster.getTrackers().size() * maxSize).orElse(maxSize);
    }

    /**
     * Claims a segment range on behalf of the given request.
     *
     * @return the claimed range, or {@code null} if the request is no longer the tracker's latest: the tracker
     * sent a later request, possibly on another connection, or was disconnected
     */
    protected int[] claimSegmentRange(Tracker tracker, TrackerRequest<?> request) {
        var previousCluster = new AtomicReference<TrackerCluster>();
        var claimed = new AtomicReference<TrackerCluster>();
        if (!whileLatest(tracker, request, () -> claimed.set(
                clusters.compute(tracker.getConsumerName(), (p, c) -> {
                    previousCluster.set(c);
                    return ofNullable(c).orElseGet(() -> new TrackerCluster(segments)).withActiveTracker(tracker);
                })))) {
            return null;
        }
        // A peer can join between the caller's entry and this claim. Compare the actual atomic transition,
        // then wake reassigned peers outside compute so their follow-up reads can safely claim their ranges.
        wakeReassignedPeers(tracker, previousCluster.get(), claimed.get());
        return claimed.get().getSegment(tracker);
    }

    /**
     * Runs the update while holding the tracker's entry, if the request is still the tracker's latest. Updates must
     * only change the strategy's own maps: completing requests and waking other trackers happens afterwards.
     */
    private boolean whileLatest(Tracker tracker, TrackerRequest<?> request, Runnable update) {
        var latest = new AtomicBoolean();
        latestRequests.computeIfPresent(tracker, (t, current) -> {
            if (current == request) {
                update.run();
                latest.set(true);
            }
            return current;
        });
        return latest.get();
    }

    private void wakeReassignedPeers(Tracker tracker, TrackerCluster previous, TrackerCluster current) {
        if (!stopped && previous != null) {
            for (Tracker peer : current.getTrackers()) {
                if (!peer.equals(tracker) && !current.hasSameAssignment(peer, previous)) {
                    WaitingTracker peerWaiter = waitingTrackers.get(peer);
                    if (peerWaiter != null) {
                        peerWaiter.run();
                    }
                }
            }
        }
    }

    protected void onUpdate(List<SerializedMessage> messages) {
        if (stopped) {
            return;
        }
        updateNotificationVersion.incrementAndGet();
        if (!updateNotificationPending.getAndSet(true) && FluxzeroJfr.batchEnabled()) {
            updateNotificationPendingSinceNanos.compareAndSet(0L, System.nanoTime());
        }
        if (updateNotificationRunning.compareAndSet(false, true)) {
            scheduler.submit(this::drainUpdateNotifications);
        }
    }

    protected void onClusterUpdate(TrackerCluster cluster) {
        if (!stopped) {
            List<WaitingTracker> trackers = cluster.getTrackers().stream().map(waitingTrackers::get)
                    .filter(Objects::nonNull).toList();
            trackers.forEach(WaitingTracker::run);
        }
    }

    @Override
    public Set<Tracker> disconnectTrackers(Predicate<Tracker> predicate, boolean sendFinalEmptyBatch) {
        return disconnectTrackersInternal(predicate, sendFinalEmptyBatch);
    }

    /**
     * Removes socket-owned trackers during connection cleanup. A frozen handover retains their claims;
     * explicit client disconnects must use {@link #disconnectTrackers(Predicate, boolean)} and remain retryable.
     */
    public Set<Tracker> disconnectTrackersOnClose(Predicate<Tracker> predicate) {
        handoverLock.readLock().lock();
        try {
            return frozenForHandover ? Set.of() : disconnectTrackers(predicate, false);
        } finally {
            handoverLock.readLock().unlock();
        }
    }

    private Set<Tracker> disconnectTrackersInternal(Predicate<Tracker> predicate, boolean sendFinalEmptyBatch) {
        handoverLock.readLock().lock();
        try {
            if (frozenForHandover) {
                throw new java.util.concurrent.CancellationException("Tracking ownership is being transferred");
            }
            Set<Tracker> removed = new HashSet<>();
            MessageBatch finalBatch = finalEmptyBatch();
            Set<TrackerCluster> updatedClusters = new HashSet<>();
            latestRequests.forEach((tracker, seen) -> {
                TrackerRequest<?> request = seen;
                // The tracker may send a new request in the meantime, which is then tested in turn.
                while (request != null && predicate.test(request.owner)) {
                    Tracker owner = request.owner;
                    var waiter = new AtomicReference<WaitingTracker>();
                    var closed = new AtomicReference<TrackerRequest<?>>();
                    request = latestRequests.compute(tracker, (t, latest) -> {
                        if (latest == null || latest.owner != owner) {
                            return latest;
                        }
                        waiter.set(waitingTrackers.remove(t));
                        clusters.computeIfPresent(t.getConsumerName(), (name, cluster) -> {
                            TrackerCluster updated = cluster.withoutTracker(t);
                            if (updated != cluster && !updated.isEmpty()) {
                                updatedClusters.removeIf(c -> c == cluster);
                                updatedClusters.add(updated);
                            }
                            return updated.isEmpty() ? null : updated;
                        });
                        removed.add(owner);
                        closed.set(latest);
                        return null;
                    });
                    if (waiter.get() != null) {
                        waiter.get().scheduleToken.cancel();
                    }
                    if (closed.get() != null) {
                        // Answer at once: nothing else will, now that the tracker has no latest request.
                        try {
                            if (sendFinalEmptyBatch) {
                                closed.get().complete(finalBatch);
                            } else {
                                closed.get().cancel();
                            }
                        } catch (Exception e) {
                            log.error("Failed to close disconnecting tracker request: {}", owner, e);
                        }
                    }
                }
            });
            // Claims without a request, such as those restored after a handover, are only known to their cluster.
            clusters.replaceAll((key, cluster) -> {
                var updatedCluster = cluster.purgeTrackers(t -> !latestRequests.containsKey(t) && predicate.test(t));
                if (!Objects.equals(updatedCluster, cluster) && !updatedCluster.isEmpty()) {
                    updatedClusters.add(updatedCluster);
                }
                var removedTrackers = new HashSet<>(cluster.getTrackers());
                removedTrackers.removeAll(updatedCluster.getTrackers());
                removed.addAll(removedTrackers);
                return updatedCluster;
            });
            clusters.values().removeIf(TrackerCluster::isEmpty);
            for (Tracker tracker : removed) {
                if (tracker instanceof WebSocketTracker socket && socket.getConsumerFilter() != null) {
                    consumerFilters.computeIfPresent(FilterScope.of(socket), (key, state) ->
                            state.admissions == 0 && !hasFilterScope(key) ? null : state);
                }
            }
            updatedClusters.forEach(this::onClusterUpdate);
            return removed;

        } finally {
            handoverLock.readLock().unlock();
        }
    }

    protected void purgeCeasedTrackers(Duration delay) {
        scheduler.schedule(currentTimeMillis() + delay.toMillis(), () -> {
            handoverLock.readLock().lock();
            try {
                if (frozenForHandover) {
                    return;
                }
                Set<Tracker> purged = new HashSet<>();
                clusters.replaceAll((key, cluster) -> {
                    TrackerCluster after = cluster.purgeTrackers(
                            t -> t.getPurgeDelay() != null && cluster.getProcessingDuration(t)
                                    .filter(d -> d.toMillis() > t.getPurgeDelay()).isPresent());
                    if (after != cluster) {
                        Set<Tracker> removed = new HashSet<>(cluster.getTrackers());
                        removed.removeAll(after.getTrackers());
                        if (!removed.isEmpty()) {
                            log.warn("Purged trackers from consumer {} because they have ceased processing: {}", key,
                                     removed);
                            purged.addAll(removed);
                            return after;
                        }
                    }
                    return cluster;
                });
                // A purged tracker that comes back starts over with a new request.
                purged.forEach(tracker -> latestRequests.computeIfPresent(
                        tracker, (t, latest) -> latest.isDone() ? null : latest));
                consumerFilters.keySet().forEach(scope -> consumerFilters.computeIfPresent(scope, (key, state) ->
                        state.admissions == 0 && state.retainUntil <= currentTimeMillis() && !hasFilterScope(key)
                                ? null : state));
                purgeCeasedTrackers(delay);
            } finally {
                handoverLock.readLock().unlock();
            }
        });
    }

    private Long getLastIndex(List<SerializedMessage> messages) {
        return messages.isEmpty() ? null : messages.getLast().getIndex();
    }

    private void drainUpdateNotifications() {
        try {
            while (!stopped) {
                updateNotificationPending.set(false);
                long pendingSinceNanos = updateNotificationPendingSinceNanos.getAndSet(0L);
                long notificationReadyNanos = FluxzeroJfr.batchEnabled() ? System.nanoTime() : 0L;
                FluxzeroJfr.Batch event = startTrackingBatch("notification-drain", 0);
                Throwable failure = null;
                try {
                    long currentUpdateNotificationVersion = updateNotificationVersion.get();
                    List<WaitingTracker> trackers = new ArrayList<>(waitingTrackers.values());
                    if (event != null) {
                        event.itemCount = trackers.size();
                        event.queueDepth = trackers.size();
                        event.queueWaitNanos = pendingSinceNanos == 0L
                                ? 0L : Math.max(0L, notificationReadyNanos - pendingSinceNanos);
                    }
                    int resolved = 0;
                    for (WaitingTracker tracker : trackers) {
                        if (tracker.runIfBehind(currentUpdateNotificationVersion, notificationReadyNanos)) {
                            resolved++;
                        }
                    }
                    if (event != null) {
                        event.outputItemCount = resolved;
                        event.callbackNanos = System.nanoTime() - notificationReadyNanos;
                    }

                    if (!updateNotificationPending.get()) {
                        updateNotificationRunning.set(false);
                        if (!updateNotificationPending.get()
                            || !updateNotificationRunning.compareAndSet(false, true)) {
                            return;
                        }
                    }
                } catch (Throwable e) {
                    failure = e;
                    throw e;
                } finally {
                    FluxzeroJfr.finish(event, failure);
                }
            }
        } catch (Throwable e) {
            updateNotificationRunning.set(false);
            throw e;
        }
    }

    private void expireWaitingRequest(Tracker tracker, TrackerRequest<?> request, MessageBatch emptyBatch) {
        handoverLock.readLock().lock();
        try {
            if (frozenForHandover) {
                return;
            }
            WaitingTracker waiting = waitingTrackers.get(tracker);
            // A delayed callback from an earlier request must never remove its replacement.
            if (waiting != null && waiting.tracker == tracker && waiting.request == request
                && waitingTrackers.remove(tracker, waiting) && !request.isDone()) {
                whileLatest(tracker, request, () -> clusters.compute(
                        tracker.getConsumerName(), (p, cluster) -> cluster != null && cluster.contains(tracker)
                                ? cluster.withActiveTracker(tracker) : cluster));
                completeRequest(tracker, request, emptyBatch);
            }

        } finally {
            handoverLock.readLock().unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private TrackerRequest<MessageBatch> currentOrOpenRequest(Tracker tracker) {
        TrackerRequest<?> request = latestRequests.get(tracker);
        return request == null || request.isDone()
                ? openRequest(tracker, Function.identity()) : (TrackerRequest<MessageBatch>) request;
    }

    /**
     * Makes a new request the tracker's latest. From here on nothing can change the cluster or the waiting trackers
     * on behalf of the tracker's earlier request, whichever connection that arrived on.
     */
    private <T> TrackerRequest<T> openRequest(Tracker tracker, Function<MessageBatch, T> mapper) {
        TrackerRequest<T> result = new TrackerRequest<>(mapper);
        result.owner = tracker;
        var previous = new AtomicReference<TrackerRequest<?>>();
        var previousWaiter = new AtomicReference<WaitingTracker>();
        latestRequests.compute(tracker, (t, latest) -> {
            previous.set(latest);
            previousWaiter.set(waitingTrackers.remove(t));
            return result;
        });
        if (previousWaiter.get() != null) {
            previousWaiter.get().scheduleToken.cancel();
        }
        if (previous.get() != null && !previous.get().isDone()) {
            previous.get().markReplaced();
            previous.get().complete(finalEmptyBatch());
        }
        return result;
    }

    private boolean completeRequest(Tracker tracker, TrackerRequest<?> result, MessageBatch batch) {
        boolean completed = result.complete(batch);
        settle(tracker, result);
        return completed;
    }

    /**
     * Keeps a finished request as the tracker's latest without holding on to its result: the tracker stays known,
     * with the connection it last used, while the delivered messages can be reclaimed.
     */
    private void settle(Tracker tracker, TrackerRequest<?> request) {
        latestRequests.computeIfPresent(tracker, (t, latest) -> latest == request ? request.settled() : latest);
    }

    private FluxzeroJfr.Batch startTrackingBatch(String operation, int itemCount) {
        return traceComponent == null ? null : FluxzeroJfr.startBatch(
                traceComponent, operation, traceMessageType, itemCount, 0L,
                waitingTrackers.size(), 0L);
    }

    private void cancelRequest(Tracker tracker, TrackerRequest<?> result) {
        result.cancel();
        settle(tracker, result);
    }

    private void closeOpenRequests(Predicate<Tracker> predicate, boolean sendFinalEmptyBatch) {
        MessageBatch finalBatch = finalEmptyBatch();
        latestRequests.forEach((tracker, result) -> {
            if (!result.isDone() && predicate.test(result.owner)) {
                try {
                    if (sendFinalEmptyBatch) {
                        completeRequest(tracker, result, finalBatch);
                    } else {
                        cancelRequest(tracker, result);
                    }
                } catch (Exception e) {
                    log.error("Failed to close disconnecting tracker request: {}", tracker, e);
                }
            }
        });
    }

    private static MessageBatch finalEmptyBatch() {
        return new MessageBatch(new int[]{0, 0}, emptyList(), null, newPosition(), true);
    }

    private static long indexFromMillis(long millisSinceEpoch) {
        return millisSinceEpoch << 16;
    }

    @Override
    public void close() {
        stopped = true;
        scheduler.shutdown();
        sourceRegistration.cancel();
        source.close();
    }

    private boolean hasFilterScope(FilterScope scope) {
        TrackerCluster cluster = clusters.get(scope.consumer());
        return cluster != null && cluster.getTrackers().stream().anyMatch(tracker ->
                tracker instanceof WebSocketTracker socket && scope.equals(FilterScope.of(socket)));
    }

    private record FilterScope(String consumer, String client, String session) {
        static FilterScope of(WebSocketTracker tracker) {
            String subscription = tracker.getConsumerFilter() == null ? null : tracker.getConsumerFilter().subscriptionId();
            return new FilterScope(tracker.getConsumerName(), tracker.getClientId(),
                                   subscription == null ? tracker.getSessionId() : "subscription:" + subscription);
        }
    }

    private static final class FilterState implements Predicate<SerializedMessage> {
        private long revision = Long.MIN_VALUE;
        private volatile long knownRevision = Long.MIN_VALUE;
        private int admissions;
        private long retainUntil;
        private volatile Predicate<SerializedMessage> predicate = message -> true;

        void update(ConsumerFilter filter) {
            if (filter.revision() > revision || filter.revision() == revision && knownRevision < revision) {
                // Widen an obsolete snapshot until its replacement arrives; never scan with a missing reference.
                predicate = filter.compile();
                revision = filter.revision();
                if (!filter.referenceOnly()) {
                    knownRevision = revision;
                }
            }
        }

        boolean knows(ConsumerFilter filter) {
            return knownRevision >= filter.revision();
        }

        @Override
        public boolean test(SerializedMessage message) {
            // Read the current projection per message, including inside an already-running storage scan.
            return predicate.test(message);
        }
    }

    protected static class TrackerRequest<T> {
        private final CompletableFuture<T> result;
        private final Function<MessageBatch, T> mapper;
        private volatile boolean replaced;
        /** The tracker as it sent this request, which tells on which connection the request arrived. */
        private volatile Tracker owner;

        protected TrackerRequest(Function<MessageBatch, T> mapper) {
            this(mapper, new CompletableFuture<>());
        }

        private TrackerRequest(Function<MessageBatch, T> mapper, CompletableFuture<T> result) {
            this.mapper = mapper;
            this.result = result;
        }

        protected CompletableFuture<T> future() {
            return result;
        }

        protected boolean isDone() {
            return result.isDone();
        }

        protected boolean isReplaced() {
            return replaced;
        }

        private void markReplaced() {
            replaced = true;
        }

        private boolean complete(MessageBatch batch) {
            return result.complete(mapper.apply(batch));
        }

        private void cancel() {
            result.cancel(false);
        }

        /** A finished request of the same tracker that no longer refers to this request's result. */
        private TrackerRequest<T> settled() {
            TrackerRequest<T> settled = new TrackerRequest<>(mapper, CompletableFuture.completedFuture(null));
            settled.owner = owner;
            settled.replaced = replaced;
            return settled;
        }
    }

    @AllArgsConstructor
    protected class WaitingTracker implements Runnable {
        private final Tracker tracker;
        private final TrackerRequest<?> request;
        private final Registration scheduleToken;
        private final Runnable followUp;
        private final long waitingFromUpdateNotificationVersion;

        @Override
        public void run() {
            run(0L);
        }

        private boolean run(long notificationReadyNanos) {
            FluxzeroJfr.Batch event = notificationReadyNanos == 0L
                    ? null : startTrackingBatch("notification-tracker-resolution", 1);
            long started = event == null ? 0L : System.nanoTime();
            if (event != null) {
                event.queueWaitNanos = Math.max(0L, started - notificationReadyNanos);
            }
            Throwable failure = null;
            try {
                scheduleToken.cancel();
                if (waitingTrackers.remove(tracker, this) && !request.isDone()) {
                    long followUpStarted = event == null ? 0L : System.nanoTime();
                    if (event != null) {
                        event.preparationNanos = followUpStarted - started;
                        event.outputItemCount = 1;
                    }
                    followUp.run();
                    if (event != null) {
                        event.storageNanos = System.nanoTime() - followUpStarted;
                    }
                    return true;
                }
            } catch (Throwable e) {
                failure = e;
                log.error("Failed to execute tracker fetch / follow up", e);
            } finally {
                FluxzeroJfr.finish(event, failure);
            }
            return false;
        }

        boolean runIfBehind(long currentUpdateNotificationVersion, long notificationReadyNanos) {
            if (waitingFromUpdateNotificationVersion < currentUpdateNotificationVersion) {
                return run(notificationReadyNanos);
            }
            return false;
        }
    }
}
