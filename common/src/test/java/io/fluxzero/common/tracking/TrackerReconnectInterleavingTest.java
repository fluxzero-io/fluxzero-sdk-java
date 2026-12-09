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
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static io.fluxzero.common.api.tracking.Position.newPosition;
import static io.fluxzero.common.api.tracking.SegmentRange.MAX_SEGMENT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Walks through every order in which a reconnecting tracker's new read, the cleanup of its old session and the old
 * session's own read can take their steps, and checks after each order that the new session is served and nothing of
 * the old session is left behind.
 * <p>
 * Each actor runs on its own thread and only advances when the test lets it, one step at a time, so every order is
 * executed exactly once and the result does not depend on timing.
 */
@Timeout(60)
class TrackerReconnectInterleavingTest {
    private static final String OLD_SESSION = "old-session", NEW_SESSION = "new-session";
    private static final int MAX_ORDERS = 50_000;

    /** The old session's read is waiting for messages when the client reconnects. */
    @Test
    void reconnectWhileOldReadIsWaiting() {
        int orders = explore(scenario -> {
            scenario.oldRead = scenario.strategy.getBatch(tracker(OLD_SESSION));
            scenario.actor("new read", scenario::readOnNewSession);
            scenario.actor("cleanup", scenario::cleanUpOldSession);
        });
        assertTrue(orders > 1, "Expected several orders, got " + orders);
    }

    /** The old session received a batch and is processing it when the client reconnects. */
    @Test
    void reconnectWhileOldSessionIsProcessing() {
        int orders = explore(scenario -> {
            scenario.strategy.nextBatch = List.of(message(1));
            scenario.oldRead = scenario.strategy.getBatch(tracker(OLD_SESSION));
            assertTrue(scenario.oldRead.isDone());
            scenario.actor("new read", scenario::readOnNewSession);
            scenario.actor("cleanup", scenario::cleanUpOldSession);
        });
        assertTrue(orders > 1, "Expected several orders, got " + orders);
    }

    /** As above, and the deadline of the old session's long poll expires at any point in between. */
    @Test
    void reconnectWhileOldReadIsWaitingAndItsDeadlineExpires() {
        int orders = explore(scenario -> {
            scenario.oldRead = scenario.strategy.getBatch(tracker(OLD_SESSION));
            ThrowingRunnable oldDeadline = scenario.scheduler.deadlines.getFirst();
            scenario.actor("old deadline", () -> {
                try {
                    oldDeadline.run();
                } catch (Throwable e) {
                    throw new IllegalStateException(e);
                }
            });
            scenario.actor("new read", scenario::readOnNewSession);
            scenario.actor("cleanup", scenario::cleanUpOldSession);
        });
        assertTrue(orders > 1, "Expected several orders, got " + orders);
    }

    /** The old session's read is still underway, so it takes its own steps between those of the other two. */
    @Test
    void reconnectWhileOldReadIsUnderway() {
        int orders = explore(scenario -> {
            scenario.actor("old read", scenario::readOnOldSession);
            scenario.actor("new read", scenario::readOnNewSession);
            scenario.actor("cleanup", scenario::cleanUpOldSession);
        });
        assertTrue(orders > 1, "Expected several orders, got " + orders);
    }

    /** Another instance of the consumer is waiting as well, so cleanup and claims also wake a peer. */
    @Test
    void reconnectWhileAnotherTrackerIsWaiting() {
        int orders = explore(scenario -> {
            scenario.oldRead = scenario.strategy.getBatch(tracker(OLD_SESSION));
            scenario.strategy.getBatch(new WebSocketTracker(new Read(
                    MessageType.EVENT, "consumer", "peer", 1024, 60_000L, null, false, false, false, false, null,
                    null), MessageType.EVENT, "peer-client", "peer-session"));
            scenario.peers = 1;
            scenario.actor("new read", scenario::readOnNewSession);
            scenario.actor("cleanup", scenario::cleanUpOldSession);
        });
        assertTrue(orders > 1, "Expected several orders, got " + orders);
    }

    /**
     * Runs the scenario once for every order of steps. Orders are enumerated depth first: a run follows the given
     * choices and then always lets the first unfinished actor go, recording how many actors it could have picked.
     */
    private static int explore(java.util.function.Consumer<Scenario> setup) {
        int orders = 0;
        int[] choices = new int[0];
        while (choices != null) {
            Scenario scenario = new Scenario();
            List<Integer> options;
            try {
                setup.accept(scenario);
                options = scenario.run(choices);
                scenario.verify();
            } catch (Throwable e) {
                throw new AssertionError("Failed for the order " + scenario.order + ": " + e.getMessage(), e);
            } finally {
                scenario.strategy.close();
            }
            orders++;
            if (orders > MAX_ORDERS) {
                fail("More than " + MAX_ORDERS + " orders: the scenario takes too many steps to walk through");
            }
            choices = next(choices, options);
        }
        return orders;
    }

    private static int[] next(int[] choices, List<Integer> options) {
        int[] taken = Arrays.copyOf(choices, options.size());
        for (int depth = taken.length - 1; depth >= 0; depth--) {
            if (taken[depth] + 1 < options.get(depth)) {
                int[] result = Arrays.copyOf(taken, depth + 1);
                result[depth]++;
                return result;
            }
        }
        return null;
    }

    private static Tracker tracker(String sessionId) {
        return new WebSocketTracker(new Read(MessageType.EVENT, "consumer", "tracker", 1024, 60_000L,
                                             null, false, false, false, false, null, null),
                                    MessageType.EVENT, "client", sessionId);
    }

    private static SerializedMessage message(int segment) {
        SerializedMessage result = TestUtils.createMessage();
        result.setIndex((System.currentTimeMillis() << 16) + segment);
        result.setSegment(segment);
        result.setMessageId("message-" + segment + "-" + System.nanoTime());
        return result;
    }

    private static class Scenario {
        private final List<Actor> actors = new ArrayList<>();
        private final List<String> order = new ArrayList<>();
        private final InlineScheduler scheduler = new InlineScheduler();
        private final SteppedStrategy strategy = new SteppedStrategy(this, scheduler);
        private volatile CompletableFuture<MessageBatch> oldRead, newRead;
        private volatile boolean oldSessionClosed;
        private int peers;

        void actor(String name, Runnable body) {
            actors.add(new Actor(name, body));
        }

        void readOnNewSession() {
            newRead = strategy.getBatch(tracker(NEW_SESSION));
        }

        /**
         * A read as the Runtime's consumer endpoint performs it: only admitted while the session is open, and when
         * the session turns out to have closed while the read registered, the session is cleaned up once more.
         */
        void readOnOldSession() {
            if (oldSessionClosed) {
                return;
            }
            oldRead = strategy.getBatch(tracker(OLD_SESSION));
            step();
            if (oldSessionClosed) {
                disconnectOldSession();
            }
        }

        /** The endpoint closes a session by first refusing new requests and then removing its trackers. */
        void cleanUpOldSession() {
            oldSessionClosed = true;
            disconnectOldSession();
        }

        private void disconnectOldSession() {
            strategy.disconnectTrackers(tracker -> {
                // A disconnect tests the latest request of every tracker, and then the cluster members that have
                // none. Stop before each tracker, except in the cluster pass: the cluster map is locked there, so
                // the other actors could not take a step.
                boolean clusterPass = StackWalker.getInstance().walk(frames -> frames.anyMatch(
                        f -> f.getClassName().equals(TrackerCluster.class.getName())));
                if (!clusterPass) {
                    step();
                }
                return tracker instanceof WebSocketTracker socket && OLD_SESSION.equals(socket.getSessionId());
            }, false);
        }

        /** Lets the calling actor stop here until the test picks it again. */
        void step() {
            Actor actor = Actor.current.get();
            if (actor != null) {
                actor.parked.release();
                actor.go.acquireUninterruptibly();
            }
        }

        List<Integer> run(int[] choices) throws Exception {
            actors.forEach(Actor::start);
            List<Integer> options = new ArrayList<>();
            for (int depth = 0; ; depth++) {
                List<Actor> unfinished = actors.stream().filter(a -> !a.finished).toList();
                if (unfinished.isEmpty()) {
                    break;
                }
                Actor actor = unfinished.get(depth < choices.length ? choices[depth] : 0);
                options.add(unfinished.size());
                order.add(actor.name);
                actor.go.release();
                if (!actor.parked.tryAcquire(10, TimeUnit.SECONDS)) {
                    fail("Actor '" + actor.name + "' did not reach its next step");
                }
                if (actor.failure.get() != null) {
                    throw new AssertionError("Actor '" + actor.name + "' failed", actor.failure.get());
                }
            }
            return options;
        }

        void verify() throws Exception {
            assertFalse(newRead.isCancelled(), "The read on the new session was cancelled");
            if (newRead.isDone() && !newRead.isCancelled() && newRead.getNow(null).getSegment()[1] == 0) {
                // A read of the old session that was admitted late took over. The new session is told so with
                // a final empty batch, on which a client simply reads again.
                assertTrue(newRead.getNow(null).isEmpty());
                newRead = strategy.getBatch(tracker(NEW_SESSION));
            }
            assertFalse(newRead.isDone(), "The read on the new session was answered before anything was published");
            // one message for every segment, so whichever range the new session owns has something to deliver
            List<SerializedMessage> published = new ArrayList<>();
            for (int segment = 0; segment < MAX_SEGMENT; segment++) {
                published.add(message(segment));
            }
            strategy.published = published;
            strategy.onUpdate(published);
            assertTrue(newRead.isDone(), "The new session was not served after a publication");
            MessageBatch delivered = newRead.get(0, TimeUnit.SECONDS);
            int[] segment = delivered.getSegment();
            if (peers == 0) {
                assertArrayEquals(new int[]{0, MAX_SEGMENT}, segment, "The new session does not own every segment");
            }
            assertTrue(segment[0] < segment[1], "The new session owns no segment");
            assertEquals(segment[1] - segment[0], delivered.getSize(),
                         "The new session was not served the messages of its own segments");

            if (oldRead != null) {
                assertTrue(oldRead.isDone(), "The read on the old session was left open");
            }
            assertEquals(List.of(NEW_SESSION), sessionsIn("latestRequests", "owner"),
                         "The tracker's latest request does not belong to the new session");
            assertEquals(List.of(), sessionsIn("waitingTrackers", "tracker").stream().filter(OLD_SESSION::equals)
                    .toList(), "A waiter of the old session was left behind");
        }

        private List<String> sessionsIn(String mapField, String trackerField) {
            List<String> result = new ArrayList<>();
            for (Object value : ((Map<?, ?>) read(strategy, mapField)).values()) {
                if (read(value, trackerField) instanceof WebSocketTracker socket
                    && "tracker".equals(socket.getTrackerId())) {
                    result.add(socket.getSessionId());
                }
            }
            return result;
        }
    }

    private static Object read(Object target, String fieldName) {
        try {
            for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (NoSuchFieldException ignored) {
                }
            }
            throw new IllegalStateException("No field " + fieldName + " on " + target.getClass());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static class Actor {
        private static final ThreadLocal<Actor> current = new ThreadLocal<>();
        private final String name;
        private final Runnable body;
        private final Semaphore go = new Semaphore(0), parked = new Semaphore(0);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private volatile boolean finished;

        Actor(String name, Runnable body) {
            this.name = name;
            this.body = body;
        }

        void start() {
            Thread.ofVirtual().start(() -> {
                current.set(this);
                go.acquireUninterruptibly();
                try {
                    body.run();
                } catch (Throwable e) {
                    failure.set(e);
                } finally {
                    finished = true;
                    parked.release();
                }
            });
        }
    }

    /** A strategy whose reads stop before each of their steps until the scenario lets them continue. */
    private static class SteppedStrategy extends DefaultTrackingStrategy {
        private final Scenario scenario;
        private volatile List<SerializedMessage> nextBatch = List.of();
        private volatile List<SerializedMessage> published;

        SteppedStrategy(Scenario scenario, InlineScheduler scheduler) {
            super(source(), positionStore(), scheduler);
            this.scenario = scenario;
        }

        @Override
        protected int[] claimSegmentRange(Tracker tracker, TrackerRequest<?> request) {
            scenario.step();
            return super.claimSegmentRange(tracker, request);
        }

        @Override
        protected void waitForUpdate(Tracker tracker, MessageBatch emptyBatch, Runnable followUp,
                                     TrackerRequest<?> request) {
            scenario.step();
            super.waitForUpdate(tracker, emptyBatch, followUp, request);
        }

        @Override
        protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                              Predicate<? super SerializedMessage> filter) {
            if (published != null) {
                return MessageStoreBatch.scan(published, published.size(), maxBytes, filter);
            }
            List<SerializedMessage> result = nextBatch;
            nextBatch = List.of();
            return MessageStoreBatch.scan(result, batchSize, maxBytes, filter);
        }

        @Override
        protected void purgeCeasedTrackers(Duration delay) {
        }

        // Stateless, so every order can share them: creating mocks for each order would dominate the run time.
        private static final MessageStore SOURCE = mock(MessageStore.class, withSettings().stubOnly());
        private static final PositionStore POSITIONS = mock(PositionStore.class, withSettings().stubOnly());

        static {
            when(SOURCE.registerMonitor(any())).thenReturn(() -> {
            });
            when(POSITIONS.position(anyString())).thenReturn(newPosition());
            when(POSITIONS.storePosition(anyString(), any(), anyLong()))
                    .thenReturn(CompletableFuture.completedFuture(null));
        }

        private static MessageStore source() {
            return SOURCE;
        }

        private static PositionStore positionStore() {
            return POSITIONS;
        }

        @Override
        public void close() {
            // the shared source must stay usable for the next order
        }
    }

    /** Runs submitted work on the calling thread and only fires deadlines on request: nothing runs in the background. */
    private static class InlineScheduler implements TaskScheduler {
        private final List<ThrowingRunnable> deadlines = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void submit(ThrowingRunnable task) {
            try {
                task.run();
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Registration schedule(long deadline, ThrowingRunnable task) {
            deadlines.add(task);
            return () -> deadlines.remove(task);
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
        }
    }
}
