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
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.api.tracking.SegmentRange;
import io.fluxzero.common.tracking.MessageStoreBatch;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import lombok.Getter;
import lombok.SneakyThrows;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.fluxzero.common.ConsistentHashing.computeSegment;
import static io.fluxzero.sdk.common.ClientUtils.waitForResults;
import static java.time.Instant.now;
import static java.util.Optional.ofNullable;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

/**
 * A {@link TrackingClient} implementation that wraps another client (typically a {@link WebsocketTrackingClient})
 * and caches recent messages in memory to reduce redundant round trips to the Fluxzero Runtime.
 * <p>
 * This client is particularly useful in environments where multiple consumers or trackers are processing the
 * same stream of messages. Rather than each tracker reading from the backend individually, a shared in-memory cache
 * serves recent messages directly when possible.
 *
 * <h2>Behavior</h2>
 * <ul>
 *   <li>Internally starts a special tracker that continuously appends new messages to a bounded in-memory cache.</li>
 *   <li>Trackers that read from this client are first served from the local cache when possible.</li>
 *   <li>Falls back to the delegate {@link TrackingClient} for uncached or missed messages.</li>
 *   <li>Returns available matches immediately. Only an empty scan with a covered cursor can wait locally.</li>
 *   <li>Cache size is limited via {@code maxCacheSize}; old messages are evicted in insertion order.</li>
 * </ul>
 *
 * <h2>Use Cases</h2>
 * <ul>
 *   <li>Optimizing performance when many trackers are polling the same stream concurrently</li>
 *   <li>Reducing network latency and load on the Fluxzero Runtime for high-volume message types</li>
 *   <li>Minimizing end-to-end processing delay in horizontally scaled applications</li>
 * </ul>
 *
 * <h2>Tracking Mechanics</h2>
 * <ul>
 *   <li>Uses a background tracker configured with {@code ignoreSegment = true} and {@code clientControlledIndex = true}
 *       to stream all new messages into the cache.</li>
 *   <li>A cached {@code lastIndex} allows a segment claim. Each local scan checks that the cache still covers
 *       the starting position of the claimed segment range.</li>
 *   <li>If reassignment or eviction puts that position outside the cache, an ordinary delegate read obtains
 *       the current assignment and the missing messages.</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 * <ul>
 *   <li>The cache is backed by a {@link ConcurrentSkipListMap} for safe concurrent access.</li>
 *   <li>Eviction is synchronized to prevent race conditions.</li>
 * </ul>
 *
 * @see TrackingClient
 * @see WebsocketTrackingClient
 * @see Fluxzero
 */
public class CachingTrackingClient implements TrackingClient {
    @Getter
    private final TrackingClient delegate;
    private final int maxCacheSize;

    // A MiB is one full read for sizing purposes. Small long polls count only for the bytes they request.
    private static final long READ_UNIT = 1L << 20;
    private final AtomicLong pendingReadWeight = new AtomicLong();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile Registration registration;
    private volatile boolean closed;

    private final ConcurrentSkipListMap<Long, SerializedMessage> cache = new ConcurrentSkipListMap<>();
    private final Object cacheMonitor = new Object();
    private final Map<CompletableFuture<?>, PendingRead> pendingReads = new ConcurrentHashMap<>();

    private final Set<CompletableFuture<Void>> pendingDisconnects = ConcurrentHashMap.newKeySet();

    private final class PendingRead {
        private final String consumer;
        private final String trackerId;
        private volatile boolean terminated;
        private volatile boolean waiting;
        private volatile CompletableFuture<MessageBatch> cachedWait;

        private PendingRead(String consumer, String trackerId) {
            this.consumer = consumer;
            this.trackerId = trackerId;
        }

        private CompletableFuture<MessageBatch> trackCachedWait(CompletableFuture<MessageBatch> wait) {
            cachedWait = wait;
            if (terminated) {
                wait.cancel(true);
            }
            return wait;
        }

        private void checkActive() throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            if (closed || terminated) {
                throw new CancellationException();
            }
        }

        private void terminate() {
            terminated = true;
            if (waiting) {
                synchronized (cacheMonitor) {
                    cacheMonitor.notifyAll();
                }
            }
            var wait = cachedWait;
            if (wait != null) {
                wait.cancel(true);
            }
        }
    }

    public CachingTrackingClient(WebsocketTrackingClient delegate) {
        this(delegate, 1024);
    }

    public CachingTrackingClient(TrackingClient delegate, int maxCacheSize) {
        this.delegate = delegate;
        this.maxCacheSize = maxCacheSize;
    }

    /**
     * The blocking caller already owns a thread. Once the remote claim settles, use it for the local
     * scan and any wait. Preserve the asynchronous extension points of subclasses.
     */
    @Override
    @SneakyThrows
    public MessageBatch readAndWait(String trackerId, Long lastIndex, ConsumerConfiguration config) {
        if (getClass() != CachingTrackingClient.class || lastIndex == null || config.clientControlledIndex()
            || config.getConsumerBlueprint() != null || !config.getMaxWaitDuration().isPositive()
            || !canReadFromCache(lastIndex)) {
            return TrackingClient.super.readAndWait(trackerId, lastIndex, config);
        }
        config.effectiveMaxFetchBytes();
        Instant deadline = now().plus(config.getMaxWaitDuration());
        var pending = new PendingRead(config.getName(), trackerId);
        var settled = new CompletableFuture<Void>();
        pendingReads.put(settled, pending);
        CompletableFuture<?> remote = null;
        try {
            var claiming = delegate.claimSegment(trackerId, lastIndex, config);
            remote = claiming;
            ClaimSegmentResult claim = awaitRemote(claiming);
            pending.checkActive();
            Long minIndex = claim.getPosition().lowestIndexForSegment(claim.getSegment()).orElse(null);
            if (minIndex != null) {
                MessageBatch batch = doWaitForCachedBatch(config, minIndex, claim, deadline, pending);
                pending.checkActive();
                if (!lostCursor(batch, minIndex)) {
                    return batch;
                }
                config = withRemainingWait(config, deadline);
            }
            // A claim can move the cursor outside the window. Eviction can also overtake a local wait.
            pending.checkActive();
            var fallback = readRemotely(trackerId, lastIndex, config);
            remote = fallback;
            return awaitRemote(fallback);
        } catch (RuntimeException | Error failure) {
            // Match read(...).get(): only failures after claim submission pass through thenCompose.
            if (remote == null) {
                throw failure;
            }
            throw new ExecutionException(failure instanceof CompletionException && failure.getCause() != null
                                                 ? failure.getCause() : failure);
        } finally {
            // An interrupted tracker must not release ownership ahead of a late claim or fallback read.
            if (remote != null && !remote.isDone()) {
                remote.whenComplete((ignored, failure) -> finishRead(settled));
            } else {
                finishRead(settled);
            }
        }
    }

    private static <T> T awaitRemote(CompletableFuture<T> request) throws InterruptedException, ExecutionException {
        try {
            return request.get();
        } catch (CancellationException cancelled) {
            // get() creates a new cancellation on recent JDKs. Propagate the original, as thenCompose does.
            throw new ExecutionException(request.handle((value, error) -> error).join());
        }
    }

    private void finishRead(CompletableFuture<Void> settled) {
        pendingReads.remove(settled);
        settled.complete(null);
    }

    @Override
    public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
        if (config.getConsumerBlueprint() != null && delegate.supportsConsumerFiltering()) {
            return delegate.read(trackerId, lastIndex, config);
        }

        var pending = new PendingRead(config.getName(), trackerId);
        var result = readBatch(trackerId, lastIndex, config, pending);
        if (!result.isDone()) {
            pendingReads.put(result, pending);
            if (closed) {
                pending.terminate();
            }
            result.whenComplete((ignored, failure) -> {
                pendingReads.remove(result);
                pending.terminate();
            });
        }
        return result;
    }

    private CompletableFuture<MessageBatch> readBatch(String trackerId, Long lastIndex, ConsumerConfiguration config,
                                                       PendingRead pending) {
        if (started.compareAndSet(false, true)) {
            ConsumerConfiguration cacheFillerConfig = ConsumerConfiguration.builder()
                    .ignoreSegment(true)
                    .clientControlledIndex(true)
                    // Allow two requested pages plus their starting cursor when growing the filler.
                    // A Runtime can multiply the scan count by the number of trackers sharing its name.
                    .maxFetchSize(Math.clamp((maxCacheSize - 1L) / 2, 1_024, 16_384))
                    .minIndex(IndexUtils.indexForCurrentTime())
                    .name(CachingTrackingClient.class.getSimpleName()).build();
            registration = Fluxzero.getOptionally()
                    .map(fc -> DefaultTracker.start(this::cacheNewMessages, delegate.getMessageType(),
                                                    delegate.getTopic(), cacheFillerConfig, fc))
                    .orElseGet(() -> DefaultTracker.start(this::cacheNewMessages, cacheFillerConfig, delegate));
            if (closed) {
                registration.cancel();
            }
        }
        if (config.clientControlledIndex()) {
            return delegate.read(trackerId, lastIndex, config);
        }
        if (lastIndex == null || !canReadFromCache(lastIndex)) {
            return readRemotely(trackerId, lastIndex, config);
        }
        // Resolve lazy application-local defaults before handing the read to another thread.
        config.effectiveMaxFetchBytes();
        Instant deadline = now().plus(config.getMaxWaitDuration());
        boolean immediate = !config.getMaxWaitDuration().isPositive();
        return delegate.claimSegment(trackerId, lastIndex, config).thenCompose(claim -> {
            if (pending.terminated || closed) {
                return CompletableFuture.failedFuture(new CancellationException());
            }
            int[] segment = claim.getSegment();
            Long minIndex = claim.getPosition().lowestIndexForSegment(segment).orElse(null);
            if (minIndex == null) {
                if (immediate && segment[0] == segment[1]) {
                    return CompletableFuture.completedFuture(
                            new MessageBatch(segment, List.of(), null, claim.getPosition(), true));
                }
                return readRemotely(trackerId, lastIndex, config);
            }
            var local = immediate
                    ? CompletableFuture.completedFuture(getMessageBatch(config, minIndex, claim))
                    : pending.trackCachedWait(waitForCachedBatch(config, minIndex, claim, deadline));
            return local.thenCompose(batch -> {
                if (!lostCursor(batch, minIndex)) {
                    return CompletableFuture.completedFuture(batch);
                }
                // A new segment can start earlier, or eviction can overtake a pending claim or local wait.
                if (pending.terminated || closed) {
                    return CompletableFuture.failedFuture(new CancellationException());
                }
                return readRemotely(trackerId, lastIndex, immediate ? config : withRemainingWait(config, deadline));
            });
        });
    }

    private CompletableFuture<MessageBatch> readRemotely(String trackerId, Long lastIndex, ConsumerConfiguration config) {
        // At startup every tracker can miss at once. Size new responses conservatively while other reads
        // are outstanding. Earlier requests cannot be resized, and decoding also needs space.
        long requested = config.effectiveMaxFetchBytes();
        if (requested == 0) {
            return delegate.read(trackerId, lastIndex, config);
        }
        long weight = Math.min(requested, READ_UNIT);
        long concurrent = 1 + pendingReadWeight.getAndAdd(weight) / READ_UNIT;
        try {
            if (concurrent > 1) {
                long share = Math.max(1L, Runtime.getRuntime().maxMemory() / 16 / concurrent);
                if (requested > share) {
                    config = config.toBuilder().maxFetchBytes(share).build();
                }
            }
            var result = delegate.read(trackerId, lastIndex, config);
            result.whenComplete((batch, failure) -> pendingReadWeight.addAndGet(-weight));
            return result;
        } catch (Throwable failure) {
            pendingReadWeight.addAndGet(-weight);
            throw failure;
        }
    }

    private ConsumerConfiguration withRemainingWait(ConsumerConfiguration config, Instant deadline) {
        Duration remaining = Duration.between(now(), deadline);
        return config.toBuilder().maxFetchBytes(config.effectiveMaxFetchBytes())
                .maxScanLookBack(ofNullable(config.getMaxScanLookBack()).orElse(config.getMaxWaitDuration().toMillis()))
                .maxWaitDuration(remaining.isNegative() ? Duration.ZERO : remaining).build();
    }

    private boolean canReadFromCache(long lastIndex) {
        synchronized (cacheMonitor) {
            return cache.containsKey(lastIndex);
        }
    }

    /**
     * Waits for locally cached messages. Canceling the returned future interrupts this wait's worker;
     * remote segment acquisition is completed separately before terminal ownership release.
     */
    protected CompletableFuture<MessageBatch> waitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                                                 ClaimSegmentResult claim, Instant deadline) {
        CompletableFuture<MessageBatch> result = new CompletableFuture<>();
        Thread worker = Thread.startVirtualThread(() -> {
            try {
                result.complete(doWaitForCachedBatch(config, minIndex, claim, deadline));
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                worker.interrupt();
            }
        });
        return result;
    }

    protected MessageBatch doWaitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                                ClaimSegmentResult claim, Instant deadline)
            throws InterruptedException {
        return doWaitForCachedBatch(config, minIndex, claim, deadline, null);
    }

    private MessageBatch doWaitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                              ClaimSegmentResult claim, Instant deadline, PendingRead pending)
            throws InterruptedException {
        while (true) {
            if (pending != null) {
                pending.checkActive();
            }
            MessageBatch batch = getMessageBatch(config, minIndex, claim);
            if (!batch.isEmpty() || lostCursor(batch, minIndex)
                    || Duration.between(now(), deadline).toMillis() <= 0L) {
                return batch;
            }
            synchronized (cacheMonitor) {
                // Check again under the update lock so an append between the first scan and wait cannot be lost.
                batch = getMessageBatch(config, minIndex, claim);
                long remaining = Duration.between(now(), deadline).toMillis();
                if (!batch.isEmpty() || lostCursor(batch, minIndex) || remaining <= 0L) {
                    return batch;
                }
                if (pending == null) {
                    cacheMonitor.wait(remaining);
                } else {
                    pending.waiting = true;
                    try {
                        pending.checkActive();
                        cacheMonitor.wait(remaining);
                    } finally {
                        pending.waiting = false;
                    }
                }
            }
        }
    }

    private boolean lostCursor(MessageBatch batch, long minIndex) {
        // A filtered scan can be empty but still have advanced the cursor.
        return batch.getLastIndex() == null && !batch.isCaughtUp() && batch.isEmpty() && !canReadFromCache(minIndex);
    }

    /** A missing cursor yields an empty batch with no progress and caughtUp=false, requiring a delegate read. */
    protected MessageBatch getMessageBatch(ConsumerConfiguration config, long minIndex, ClaimSegmentResult claim) {
        synchronized (cacheMonitor) {
            if (!cache.containsKey(minIndex)) {
                return new MessageBatch(claim.getSegment(), List.of(), null, claim.getPosition(), false);
            }
            MessageStoreBatch batch = MessageStoreBatch.scan(
                    cache.tailMap(minIndex, false).values(), config.getMaxFetchSize(), config.effectiveMaxFetchBytes(),
                    filterPredicate(claim.getSegment(), claim.getPosition(), config));
            Long lastIndex = batch.byteLimited() ? getLastIndex(batch.messages()) : batch.lastScannedIndex();
            return new MessageBatch(claim.getSegment(), batch.messages(), lastIndex, claim.getPosition(),
                                    !batch.byteLimited() && batch.scannedSize() < config.getMaxFetchSize());
        }
    }

    private static Long getLastIndex(List<SerializedMessage> messages) {
        return messages.isEmpty() ? null : messages.getLast().getIndex();
    }


    protected List<SerializedMessage> filterMessages(List<SerializedMessage> messages, int[] segmentRange,
                                                     Position position, ConsumerConfiguration config) {
        if (messages.isEmpty()) {
            return messages;
        }
        return messages.stream().filter(filterPredicate(segmentRange, position, config)).collect(toList());
    }

    protected Predicate<SerializedMessage> filterPredicate(int[] segmentRange, Position position,
                                                           ConsumerConfiguration config) {
        Predicate<SerializedMessage> predicate
                = m -> (config.getTypeFilter() == null || m.getType() == null
                || m.getType().matches(config.getTypeFilter())) && position.isNewMessage(m);
        if (!config.ignoreSegment()) {
            predicate = predicate.and(m -> segmentRange[1] != 0 && m.getSegment() >= segmentRange[0]
                    && m.getSegment() < segmentRange[1]);
        }
        return predicate;
    }

    protected void cacheNewMessages(List<SerializedMessage> messages) {
        if (!messages.isEmpty()) {
            Map<Long, SerializedMessage> messageMap = messages.stream().peek(m -> m.setSegment(
                            m.getSegment() == null ? computeSegment(m.getMessageId(), SegmentRange.MAX_SEGMENT) :
                                    m.getSegment() % SegmentRange.MAX_SEGMENT))
                    .collect(toMap(SerializedMessage::getIndex, Function.identity()));
            synchronized (cacheMonitor) {
                cache.putAll(messageMap);
                removeOldMessages();
                cacheMonitor.notifyAll();
            }
        }
    }

    protected synchronized void removeOldMessages() {
        int removeCount = cache.size() - maxCacheSize;
        for (int i = 0; i < removeCount; i++) {
            cache.pollFirstEntry();
        }
    }

    @Override
    public boolean supportsConsumerFiltering() {
        return delegate.supportsConsumerFiltering();
    }

    @Override
    public List<SerializedMessage> readFromIndex(long minIndex, int maxSize) {
        return delegate.readFromIndex(minIndex, maxSize);
    }

    @Override
    public List<SerializedMessage> readFromIndex(long minIndex, int maxSize, long maxBytes) {
        return delegate.readFromIndex(minIndex, maxSize, maxBytes);
    }

    @Override
    public List<SerializedMessage> readRange(long minIndexInclusive, long maxIndexExclusive, int maxSize) {
        return delegate.readRange(minIndexInclusive, maxIndexExclusive, maxSize);
    }

    @Override
    public List<SerializedMessage> readRange(long minIndexInclusive, long maxIndexExclusive, int maxSize,
                                             long maxBytes) {
        return delegate.readRange(minIndexInclusive, maxIndexExclusive, maxSize, maxBytes);
    }

    @Override
    public CompletableFuture<ClaimSegmentResult> claimSegment(String trackerId, Long lastIndex,
                                                              ConsumerConfiguration config) {
        return delegate.claimSegment(trackerId, lastIndex, config);
    }

    @Override
    public CompletableFuture<Void> storePosition(String consumer, int[] segment, long lastIndex, Guarantee guarantee) {
        return delegate.storePosition(consumer, segment, lastIndex, guarantee);
    }

    @Override
    public CompletableFuture<Void> resetPosition(String consumer, long lastIndex, Guarantee guarantee) {
        return delegate.resetPosition(consumer, lastIndex, guarantee);
    }

    @Override
    public Position getPosition(String consumer) {
        return delegate.getPosition(consumer);
    }


    @Override
    public CompletableFuture<Void> disconnectTracker(String consumer, String trackerId, boolean sendFinalEmptyBatch, Guarantee guarantee) {
        return delegate.disconnectTracker(consumer, trackerId, sendFinalEmptyBatch, guarantee);
    }

    @Override
    public CompletableFuture<Void> disconnectTerminatedTracker(String consumer, String trackerId, Guarantee guarantee) {
        var reads = pendingReads.entrySet().stream()
                .filter(entry -> Objects.equals(consumer, entry.getValue().consumer)
                                 && Objects.equals(trackerId, entry.getValue().trackerId)).toList();
        var pending = reads.stream().map(Map.Entry::getKey).toArray(CompletableFuture[]::new);
        // Only local waits are cancellable: remote claims and fallback reads must settle before releasing ownership.
        reads.forEach(entry -> entry.getValue().terminate());
        var first = delegate.disconnectTerminatedTracker(consumer, trackerId, guarantee);
        var result = pending.length == 0 ? first : CompletableFuture.allOf(pending)
                .handle((ignored, failure) -> null).thenCompose(ignored ->
                delegate.disconnectTerminatedTracker(consumer, trackerId, Guarantee.STORED));
        if (!result.isDone()) {
            pendingDisconnects.add(result);
            result.whenComplete((ignored, failure) -> pendingDisconnects.remove(result));
        }
        return result;
    }

    @Override
    public MessageType getMessageType() {
        return delegate.getMessageType();
    }

    @Override
    public String getTopic() {
        return delegate.getTopic();
    }

    boolean canAwaitTrackerShutdown() {
        return switch (delegate) {
            case WebsocketTrackingClient websocket -> websocket.canAwaitTrackerShutdown();
            case CachingTrackingClient caching -> caching.canAwaitTrackerShutdown();
            default -> true;
        };
    }

    @Override
    public void close() {
        closed = true;
        ofNullable(registration).ifPresent(Registration::cancel);
        pendingReads.values().forEach(PendingRead::terminate);
        try {
            if (canAwaitTrackerShutdown()) {
                waitForResults(Duration.ofSeconds(2), List.copyOf(pendingDisconnects));
            }
        } finally {
            try {
                delegate.close();
            } finally {
                pendingReads.clear();
                pendingDisconnects.clear();
            }
        }
    }
}
