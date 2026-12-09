/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.common.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.api.tracking.Read;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

import static io.fluxzero.common.api.tracking.Position.newPosition;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Measures what {@link DefaultTrackingStrategy} itself costs per read, without storage or network: a read that is
 * answered at once, a read that waits and is woken by a new message, reads of one tracker that rotate over several
 * sessions, concurrent consumers, and closing one session among many connected trackers.
 * <p>
 * Run {@code main} directly. It only uses API that exists before and after changes to the strategy's bookkeeping, so
 * the same file compares two builds.
 */
public class TrackingStrategyBenchmark {

    private static final int WARMUP = 300_000;
    private static final int MEASURE = 1_500_000;
    private static final int ROUNDS = 5;

    private static volatile Object blackhole;

    public static void main(String[] args) throws Exception {
        answeredAtOnce("read answered at once, 1 tracker", 1, 1);
        answeredAtOnce("read answered at once, 8 trackers", 8, 1);
        answeredAtOnce("read answered at once, 8 trackers, 4 sessions", 8, 4);
        waitsAndWakes("read waits and is woken, 1 tracker", 1);
        waitsAndWakes("read waits and is woken, 8 trackers", 8);
        concurrentConsumers("read answered at once, 8 threads, 8 consumers", 8);
        closeOneSession("close 1 of 100 sessions, 2000 trackers", 100, 20);
    }

    private static void answeredAtOnce(String name, int trackers, int sessions) {
        try (BenchmarkStrategy strategy = new BenchmarkStrategy()) {
            strategy.deliver = true;
            benchmark(name, i -> blackhole = strategy.getBatch(
                    tracker("consumer", i % trackers, (i / trackers) % sessions)));
        }
    }

    private static void waitsAndWakes(String name, int trackers) {
        try (BenchmarkStrategy strategy = new BenchmarkStrategy()) {
            List<SerializedMessage> update = List.of(message());
            // A tracker that joins only receives segments once its peers have read again.
            strategy.deliver = true;
            for (int i = 0; i < 2 * trackers; i++) {
                strategy.getBatch(tracker("consumer", i % trackers, 0));
            }
            benchmark(name, i -> {
                strategy.deliver = false;
                CompletableFuture<MessageBatch> read = strategy.getBatch(tracker("consumer", i % trackers, 0));
                strategy.deliver = true;
                strategy.onUpdate(update);
                if (!read.isDone()) {
                    throw new IllegalStateException("Read was not woken");
                }
                blackhole = read;
            });
        }
    }

    private static void concurrentConsumers(String name, int threads) throws Exception {
        try (BenchmarkStrategy strategy = new BenchmarkStrategy()) {
            strategy.deliver = true;
            double best = Double.MAX_VALUE;
            for (int round = 0; round <= ROUNDS; round++) {
                CountDownLatch start = new CountDownLatch(1);
                Thread[] workers = new Thread[threads];
                for (int t = 0; t < threads; t++) {
                    String consumer = "consumer-" + t;
                    workers[t] = new Thread(() -> {
                        try {
                            start.await();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                        for (int i = 0; i < MEASURE / 2; i++) {
                            blackhole = strategy.getBatch(tracker(consumer, 0, 0));
                        }
                    });
                    workers[t].start();
                }
                long started = System.nanoTime();
                start.countDown();
                for (Thread worker : workers) {
                    worker.join();
                }
                if (round > 0) {
                    best = Math.min(best, (double) (System.nanoTime() - started) / (MEASURE / 2));
                }
            }
            print(name, best);
        }
    }

    private static void closeOneSession(String name, int sessions, int trackersPerSession) {
        try (BenchmarkStrategy strategy = new BenchmarkStrategy()) {
            strategy.deliver = true;
            for (int s = 0; s < sessions; s++) {
                for (int t = 0; t < trackersPerSession; t++) {
                    strategy.getBatch(tracker("consumer-" + t, s, s));
                }
            }
            double best = Double.MAX_VALUE;
            int closes = 300;
            for (int round = 0; round <= ROUNDS; round++) {
                long started = System.nanoTime();
                for (int i = 0; i < closes; i++) {
                    int s = i % sessions;
                    String sessionId = "session-" + s;
                    blackhole = strategy.disconnectTrackers(
                            t -> sessionId.equals(((WebSocketTracker) t).getSessionId()), false);
                    for (int t = 0; t < trackersPerSession; t++) {
                        strategy.getBatch(tracker("consumer-" + t, s, s));
                    }
                }
                if (round > 0) {
                    best = Math.min(best, (double) (System.nanoTime() - started) / closes);
                }
            }
            print(name + " (incl. reconnect)", best);
        }
    }

    private static void benchmark(String name, IntConsumer operation) {
        for (int i = 0; i < WARMUP; i++) {
            operation.accept(i);
        }
        double best = Double.MAX_VALUE;
        for (int round = 0; round < ROUNDS; round++) {
            long started = System.nanoTime();
            for (int i = 0; i < MEASURE; i++) {
                operation.accept(i);
            }
            best = Math.min(best, (double) (System.nanoTime() - started) / MEASURE);
        }
        print(name, best);
    }

    private static void print(String name, double nanosPerOperation) {
        System.out.printf("%-62s %10.1f ns/op%n", name, nanosPerOperation);
    }

    private static Tracker tracker(String consumer, int tracker, int session) {
        return new WebSocketTracker(new Read(MessageType.EVENT, consumer, "tracker-" + tracker, 1024, 60_000,
                                             null, false, false, false, false, null, null),
                                    MessageType.EVENT, "client", "session-" + session);
    }

    private static SerializedMessage message() {
        SerializedMessage result = new SerializedMessage(
                new io.fluxzero.common.api.Data<>(new byte[0], "type", 0, null),
                io.fluxzero.common.api.Metadata.empty(), "message", System.currentTimeMillis());
        result.setIndex(System.currentTimeMillis() << 16);
        result.setSegment(1);
        return result;
    }

    private static class BenchmarkStrategy extends DefaultTrackingStrategy {
        private static final List<SerializedMessage> BATCH = List.of(message());
        private volatile boolean deliver;

        BenchmarkStrategy() {
            super(source(), new NoPositions(), new InlineScheduler());
        }

        @Override
        protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                              Predicate<? super SerializedMessage> filter) {
            return MessageStoreBatch.scan(deliver ? BATCH : List.of(), batchSize, maxBytes, message -> true);
        }

        @Override
        protected void purgeCeasedTrackers(Duration delay) {
        }

        @Override
        public void close() {
        }

        private static MessageStore source() {
            MessageStore source = mock(MessageStore.class);
            when(source.registerMonitor(any())).thenReturn(() -> {
            });
            return source;
        }
    }

    private static class NoPositions implements PositionStore {
        private static final Position NEW = newPosition();

        @Override
        public CompletableFuture<Void> storePosition(String consumer, int[] segment, long lastIndex) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> resetPosition(String consumer, long lastIndex) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Position position(String consumer) {
            return NEW;
        }

        @Override
        public void truncate() {
        }

        @Override
        public void close() {
        }
    }

    /** Runs submitted work inline, and never fires deadlines. */
    private static class InlineScheduler implements TaskScheduler {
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
            return Registration.noOp();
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
