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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.TestUtils;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.api.tracking.Read;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static io.fluxzero.common.api.tracking.Position.newPosition;
import static io.fluxzero.common.api.tracking.SegmentRange.MAX_SEGMENT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Reproduces trackers that keep owning segments, or stop being served, after their websocket session has closed.
 */
class DisconnectedTrackerRaceTest {

    /**
     * A waiting tracker is woken by a new message. Its follow-up read has already left the waiting set when the
     * session closes, so the disconnect finds nothing to cancel, and the follow-up then claims a segment again.
     */
    @Test
    void wakeUpThatOverlapsDisconnectDoesNotReturnTrackerToCluster() throws Exception {
        TestScheduler scheduler = new TestScheduler();
        CountDownLatch followUpClaimStarted = new CountDownLatch(1);
        CountDownLatch releaseFollowUpClaim = new CountDownLatch(1);
        try (RaceStrategy subject = new RaceStrategy(scheduler)
                .blockClaim("stale", 2, followUpClaimStarted, releaseFollowUpClaim)) {
            Tracker stale = tracker("consumer", "stale", "session-1");
            subject.getBatch(stale);

            subject.onUpdate(List.of(message(1L)));
            assertTrue(followUpClaimStarted.await(5, TimeUnit.SECONDS));

            subject.disconnectTrackers(t -> "session-1".equals(((WebSocketTracker) t).getSessionId()), false);

            releaseFollowUpClaim.countDown();
            scheduler.awaitIdle();
            scheduler.runScheduledTasks();

            ClaimResult replacement = subject.claimSegment(
                    tracker("consumer", "replacement", "session-2")).get(5, TimeUnit.SECONDS);
            assertArrayEquals(new int[]{0, MAX_SEGMENT}, replacement.getSegment());
        }
    }

    /**
     * A client reconnects and resends its pending read on the new session before the runtime notices that the old
     * session is gone. Closing the old session must not cancel the read that is waiting on the new session.
     */
    @Test
    void closingPreviousSessionKeepsReadOfReconnectedTrackerWaiting() throws Exception {
        TestScheduler scheduler = new TestScheduler();
        try (RaceStrategy subject = new RaceStrategy(scheduler)) {
            subject.getBatch(tracker("consumer", "tracker", "session-1"));
            CompletableFuture<MessageBatch> readOnNewSession =
                    subject.getBatch(tracker("consumer", "tracker", "session-2"));

            subject.disconnectTrackers(t -> "session-1".equals(((WebSocketTracker) t).getSessionId()), false);

            SerializedMessage published = message(System.currentTimeMillis() << 16);
            subject.nextBatch = List.of(published);
            subject.onUpdate(List.of(published));
            scheduler.awaitIdle();

            assertEquals(1, readOnNewSession.get(5, TimeUnit.SECONDS).getSize());
        }
    }

    /**
     * The same reconnect, but the old session closes while the resent read is still scanning for messages: it has
     * claimed its segment and has not started waiting yet.
     */
    @Test
    void closingPreviousSessionKeepsReadOfReconnectedTrackerThatIsStillScanning() throws Exception {
        TestScheduler scheduler = new TestScheduler();
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        try (RaceStrategy subject = new RaceStrategy(scheduler)) {
            subject.getBatch(tracker("consumer", "tracker", "session-1"));
            subject.blockScan(2, scanStarted, releaseScan);
            CompletableFuture<CompletableFuture<MessageBatch>> resend = CompletableFuture.supplyAsync(
                    () -> subject.getBatch(tracker("consumer", "tracker", "session-2")));
            assertTrue(scanStarted.await(5, TimeUnit.SECONDS));

            subject.disconnectTrackers(t -> "session-1".equals(((WebSocketTracker) t).getSessionId()), false);

            releaseScan.countDown();
            CompletableFuture<MessageBatch> readOnNewSession = resend.get(5, TimeUnit.SECONDS);

            SerializedMessage published = message(System.currentTimeMillis() << 16);
            subject.nextBatch = List.of(published);
            subject.onUpdate(List.of(published));
            scheduler.awaitIdle();

            assertEquals(1, readOnNewSession.get(5, TimeUnit.SECONDS).getSize());
        }
    }

    /**
     * A message is delivered to a waiting tracker while its session is being closed: the disconnect has already
     * selected the tracker when its read completes. The tracker must still leave the cluster.
     */
    @Test
    void readThatCompletesDuringDisconnectDoesNotKeepTrackerInCluster() throws Exception {
        TestScheduler scheduler = new TestScheduler();
        try (RaceStrategy subject = new RaceStrategy(scheduler)) {
            CompletableFuture<MessageBatch> read = subject.getBatch(tracker("consumer", "tracker", "session-1"));
            AtomicInteger selections = new AtomicInteger();

            subject.disconnectTrackers(t -> {
                boolean selected = "session-1".equals(((WebSocketTracker) t).getSessionId());
                if (selected && selections.getAndIncrement() == 0) {
                    SerializedMessage published = message(System.currentTimeMillis() << 16);
                    subject.nextBatch = List.of(published);
                    subject.onUpdate(List.of(published));
                    try {
                        scheduler.awaitIdle();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    assertTrue(read.isDone());
                }
                return selected;
            }, false);

            assertEquals(1, read.get(5, TimeUnit.SECONDS).getSize());
            ClaimResult replacement = subject.claimSegment(
                    tracker("consumer", "replacement", "session-2")).get(5, TimeUnit.SECONDS);
            assertArrayEquals(new int[]{0, MAX_SEGMENT}, replacement.getSegment());
        }
    }

    /**
     * Two trackers are disconnected with a final empty batch while their reads are underway. The read of the tracker
     * that is removed first carries on before the disconnect has reached the second tracker. It must still be
     * answered with the final batch, as nothing answers a cancelled read.
     */
    @Test
    void readUnderwayDuringDisconnectIsAnsweredWithFinalBatch() throws Exception {
        TestScheduler scheduler = new TestScheduler();
        Map<String, CountDownLatch> claimStarted = Map.of("a", new CountDownLatch(1), "b", new CountDownLatch(1));
        Map<String, CountDownLatch> releaseClaim = Map.of("a", new CountDownLatch(1), "b", new CountDownLatch(1));
        try (DefaultTrackingStrategy subject = new DefaultTrackingStrategy(source(), positionStore(), scheduler) {
            @Override
            protected int[] claimSegmentRange(Tracker tracker, TrackerRequest<?> request) {
                claimStarted.get(tracker.getTrackerId()).countDown();
                try {
                    assertTrue(releaseClaim.get(tracker.getTrackerId()).await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return super.claimSegmentRange(tracker, request);
            }

            @Override
            protected void purgeCeasedTrackers(Duration delay) {
            }
        }) {
            Map<String, CompletableFuture<CompletableFuture<MessageBatch>>> reads = new HashMap<>();
            for (String id : List.of("a", "b")) {
                reads.put(id, CompletableFuture.supplyAsync(
                        () -> subject.getBatch(tracker("consumer", id, "session-1"))));
                assertTrue(claimStarted.get(id).await(5, TimeUnit.SECONDS));
            }
            List<String> tested = new ArrayList<>();

            subject.disconnectTrackers(t -> {
                if (!tested.isEmpty()) {
                    // the tracker that was tested before this one has been removed: let its read carry on
                    String removed = tested.getLast();
                    releaseClaim.get(removed).countDown();
                    try {
                        reads.get(removed).get(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
                tested.add(t.getTrackerId());
                return true;
            }, true);
            releaseClaim.values().forEach(CountDownLatch::countDown);

            assertEquals(2, tested.size());
            for (String id : List.of("a", "b")) {
                MessageBatch answer = reads.get(id).get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
                assertEquals(0, answer.getSize());
                assertArrayEquals(new int[]{0, 0}, answer.getSegment());
            }
        }
    }

    private static Tracker tracker(String consumer, String trackerId, String sessionId) {
        return new WebSocketTracker(new Read(MessageType.EVENT, consumer, trackerId, 1024, 60_000,
                                             null, false, false, false, false, null, null),
                                    MessageType.EVENT, "client", sessionId);
    }

    private static PositionStore positionStore() {
        PositionStore positionStore = mock(PositionStore.class);
        when(positionStore.position(anyString())).thenReturn(newPosition());
        when(positionStore.storePosition(anyString(), any(), anyLong()))
                .thenReturn(CompletableFuture.completedFuture(null));
        return positionStore;
    }

    private static MessageStore source() {
        MessageStore source = mock(MessageStore.class);
        when(source.registerMonitor(any())).thenReturn(() -> {
        });
        return source;
    }

    private static SerializedMessage message(long index) {
        SerializedMessage result = TestUtils.createMessage();
        result.setIndex(index);
        result.setSegment(1);
        result.setMessageId("message-" + index);
        return result;
    }

    private static class RaceStrategy extends DefaultTrackingStrategy {
        private final AtomicInteger blockedTrackerClaims = new AtomicInteger();
        private volatile List<SerializedMessage> nextBatch = List.of();
        private String blockedTrackerId;
        private int blockedClaim;
        private CountDownLatch blockedClaimStarted;
        private CountDownLatch releaseBlockedClaim;
        private final AtomicInteger scans = new AtomicInteger();
        private volatile int blockedScan = -1;
        private volatile CountDownLatch blockedScanStarted;
        private volatile CountDownLatch releaseBlockedScan;

        void blockScan(int scan, CountDownLatch started, CountDownLatch release) {
            blockedScanStarted = started;
            releaseBlockedScan = release;
            blockedScan = scan;
        }

        RaceStrategy(TaskScheduler scheduler) {
            super(source(), positionStore(), scheduler);
        }

        RaceStrategy blockClaim(String trackerId, int claim, CountDownLatch started, CountDownLatch release) {
            blockedTrackerId = trackerId;
            blockedClaim = claim;
            blockedClaimStarted = started;
            releaseBlockedClaim = release;
            return this;
        }

        @Override
        protected int[] claimSegmentRange(Tracker tracker, TrackerRequest<?> request) {
            if (tracker.getTrackerId().equals(blockedTrackerId)
                && blockedTrackerClaims.incrementAndGet() == blockedClaim) {
                blockedClaimStarted.countDown();
                try {
                    assertTrue(releaseBlockedClaim.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            return super.claimSegmentRange(tracker, request);
        }

        @Override
        protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                              Predicate<? super SerializedMessage> filter) {
            if (scans.incrementAndGet() == blockedScan) {
                blockedScanStarted.countDown();
                try {
                    assertTrue(releaseBlockedScan.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            List<SerializedMessage> result = nextBatch;
            nextBatch = List.of();
            return MessageStoreBatch.scan(result, batchSize, maxBytes, filter);
        }

        @Override
        protected void purgeCeasedTrackers(Duration delay) {
        }
    }

    private static class TestScheduler implements TaskScheduler {
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Queue<ThrowingRunnable> scheduledTasks = new ConcurrentLinkedQueue<>();

        @Override
        public void submit(ThrowingRunnable task) {
            executor.submit(() -> run(task));
        }

        @Override
        public Registration schedule(long deadline, ThrowingRunnable task) {
            scheduledTasks.add(task);
            return () -> scheduledTasks.remove(task);
        }

        @Override
        public Clock clock() {
            return Clock.systemUTC();
        }

        @Override
        public void executeExpiredTasks() {
        }

        @Override
        public void shutdown() {
            executor.shutdownNow();
        }

        void runScheduledTasks() {
            for (ThrowingRunnable task = scheduledTasks.poll(); task != null; task = scheduledTasks.poll()) {
                run(task);
            }
        }

        void awaitIdle() throws Exception {
            CompletableFuture<Void> idle = new CompletableFuture<>();
            executor.submit(() -> idle.complete(null));
            idle.get(5, TimeUnit.SECONDS);
        }

        private static void run(ThrowingRunnable task) {
            try {
                task.run();
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        }
    }
}
