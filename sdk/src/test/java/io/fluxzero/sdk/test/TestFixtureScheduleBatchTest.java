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

package io.fluxzero.sdk.test;

import io.fluxzero.common.TestTask;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.MappingBatchInterceptor;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static io.fluxzero.common.MessageType.SCHEDULE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestFixtureScheduleBatchTest {
    private static final String CONSUMER = "schedules";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    // A future bound avoids a position lookup at startup. The first lookup then signals suspension.
    private static final long LIMIT = IndexUtils.indexFromTimestamp(Instant.parse("2999-01-01T00:00:00Z"));

    @Test
    void emptyBatchAtUpperBoundDoesNotKeepFixtureWaitingForReset() throws Exception {
        assertIdleWhileSuspended(List.of(), List.of(), LIMIT);
    }

    @Test
    void boundedBatchCompletesAfterProcessingOnlyMessagesBelowUpperBound() throws Exception {
        assertIdleWhileSuspended(List.of(message(LIMIT - 1), message(LIMIT)), List.of(LIMIT - 1), LIMIT - 1);
    }

    private static void assertIdleWhileSuspended(List<SerializedMessage> messages, List<Long> expectedIndices,
                                                 long checkpoint) throws Exception {
        var fixture = TestFixture.createAsync();
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var config = ConsumerConfiguration.builder().name(CONSUMER).threads(1).maxIndexExclusive(LIMIT)
                .batchInterceptor(interceptor::intercept).build();
        var client = trackingClient();
        var suspended = new CountDownLatch(1);
        when(client.readAndWait(anyString(), isNull(), same(config))).thenReturn(batch(messages, LIMIT));
        when(client.getPosition(CONSUMER)).thenAnswer(invocation -> {
            suspended.countDown();
            return new Position(checkpoint);
        });

        var handled = new CopyOnWriteArrayList<Long>();
        var registration = DefaultTracker.start(input -> input.forEach(m -> handled.add(m.getIndex())), config, client);
        boolean idle;
        try {
            assertTrue(suspended.await(TIMEOUT.toSeconds(), SECONDS), "Tracker did not reach the position reset loop");
            verify(client).storePosition(eq(CONSUMER), any(), eq(checkpoint));
            assertEquals(expectedIndices, handled);
            idle = fixture.checkConsumers();
        } finally {
            registration.cancel();
        }
        assertTrue(fixture.checkConsumers(), "Cancellation should release the batch");
        assertTrue(idle, "A suspended tracker has no handler work left");
    }

    @Test
    void waitsForBothOverlappingBatchesOnTheSameTracker() throws Exception {
        var fixture = TestFixture.createAsync();
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var tracker = scheduleTracker();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var first = interceptor.intercept(batch -> {
            entered.countDown();
            release.join();
        }, tracker);
        var second = interceptor.intercept(batch -> {}, tracker);

        try (var execution = new TestTask(() -> first.accept(emptyBatch()), () -> release.complete(null))) {
            assertTrue(entered.await(2, SECONDS));
            second.accept(emptyBatch());
            assertFalse(fixture.checkConsumers());
            release.complete(null);
            execution.awaitCompletion(Duration.ofSeconds(2));
        }
        assertTrue(fixture.checkConsumers());
    }

    @Test
    void failingBatchPropagatesFailureAndReleasesRunningTracker() {
        var fixture = TestFixture.createAsync();
        var failure = new IllegalStateException("batch failure");
        var consumer = new TestFixture.GivenWhenThenInterceptor(fixture).intercept(batch -> {
            throw failure;
        }, scheduleTracker());

        assertSame(failure, assertThrows(IllegalStateException.class, () -> consumer.accept(emptyBatch())));
        assertTrue(fixture.checkConsumers());
    }

    @Test
    void shuttingDownOneTrackerKeepsItsRunningSiblingPending() throws Exception {
        var fixture = TestFixture.createAsync();
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var config = ConsumerConfiguration.builder().name(CONSUMER).threads(2).build();
        var active = new Tracker("active", SCHEDULE, null, config, null);
        var idle = new Tracker("idle", SCHEDULE, null, config, null);
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var first = interceptor.intercept(input -> {
            entered.countDown();
            release.join();
        }, active);
        var second = interceptor.intercept(input -> {}, idle);
        var empty = emptyBatch();
        boolean readyAfterShutdown;

        try (var execution = new TestTask(() -> first.accept(empty), () -> release.complete(null))) {
            assertTrue(entered.await(TIMEOUT.toSeconds(), SECONDS));
            second.accept(empty);
            assertFalse(fixture.checkConsumers());
            interceptor.shutdown(idle);
            readyAfterShutdown = fixture.checkConsumers();
            release.complete(null);
            execution.awaitCompletion(TIMEOUT);
            assertTrue(fixture.checkConsumers());
        } finally {
            interceptor.shutdown(active);
        }
        assertFalse(readyAfterShutdown, "The other tracker was still processing its batch");
    }

    @Test
    void cancellingTrackerGroupKeepsRunningHandlerPendingWhileIdleWorkerStops() throws Exception {
        var fixture = TestFixture.createAsync();
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var polling = new CountDownLatch(1);
        var processing = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var lifecycle = new BatchInterceptor() {
            private String idleId;

            @Override
            public Consumer<MessageBatch> intercept(Consumer<MessageBatch> consumer, Tracker tracker) {
                // Cancellation awaits workers in registration order. Let the first worker finish first.
                if (idleId == null) {
                    idleId = tracker.getTrackerId();
                }
                return interceptor.intercept(consumer, tracker);
            }

            @Override
            public void shutdown(Tracker tracker) {
                interceptor.shutdown(tracker);
                if (idleId.equals(tracker.getTrackerId())) {
                    stopped.countDown();
                }
            }
        };
        var config = ConsumerConfiguration.builder().name(CONSUMER).threads(2).batchInterceptor(lifecycle).build();
        var client = trackingClient();
        when(client.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            if (lifecycle.idleId.equals(invocation.getArgument(0))) {
                polling.countDown();
                release.get();
                return null;
            }
            return batch(List.of(message(1)), 1L);
        });

        var registration = DefaultTracker.start(messages -> {
            processing.countDown();
            release.join();
        }, config, client);
        boolean readyDuringCancellation;
        try {
            assertTrue(polling.await(TIMEOUT.toSeconds(), SECONDS));
            assertTrue(processing.await(TIMEOUT.toSeconds(), SECONDS));
            assertFalse(fixture.checkConsumers());
            try (var cancellation = new TestTask(registration::cancel, () -> release.complete(null))) {
                assertTrue(stopped.await(TIMEOUT.toSeconds(), SECONDS), "Idle worker did not shut down");
                readyDuringCancellation = fixture.checkConsumers();
                release.complete(null);
                cancellation.awaitCompletion(TIMEOUT);
            }
        } finally {
            release.complete(null);
            registration.cancel();
        }
        assertTrue(fixture.checkConsumers());
        assertFalse(readyDuringCancellation, "Cancellation was still draining the running handler");
    }

    @Test
    void successfulScheduleBatchChecksReadinessOnceAfterCompletion() {
        var fixture = new TestFixture(DefaultFluxzero.builder(), fc -> List.of(), LocalClient.newInstance(), false) {
            int checks;
            boolean ready;

            @Override
            protected boolean checkConsumers() {
                checks++;
                ready = super.checkConsumers();
                return ready;
            }
        };
        var tracker = scheduleTracker();
        var consumer = new TestFixture.GivenWhenThenInterceptor(fixture).intercept(input -> {}, tracker);

        fixture.checks = 0;
        consumer.accept(emptyBatch());
        assertEquals(1, fixture.checks);
        assertTrue(fixture.ready, "The check should observe the completed batch");

        fixture.checks = 0;
        consumer.accept(batch(List.of(message(1)), 1L));
        assertEquals(1, fixture.checks);
        assertTrue(fixture.ready, "The check should observe the completed non-empty batch");
    }

    @Test
    void stoppingTheLastWorkerFromInsideItsBatchWaitsForThatBatch() {
        var fixture = TestFixture.createAsync();
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var tracker = scheduleTracker();
        var consumer = interceptor.intercept(input -> {
            interceptor.shutdown(tracker);
            assertFalse(fixture.checkConsumers());
        }, tracker);

        consumer.accept(emptyBatch());
        assertTrue(fixture.checkConsumers());
    }

    @Test
    void failedAttemptRemainsPendingForTheSurvivingWorker() {
        var fixture = new TestFixture(DefaultFluxzero.builder(), fc -> List.of(), LocalClient.newInstance(), false) {
            @Override
            protected SerializedSchedule getSchedule(String scheduleId) {
                return new SerializedSchedule(scheduleId, 0L, message(1), false);
            }
        };
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var config = ConsumerConfiguration.builder().name(CONSUMER).namespace("other").threads(2).build();
        var first = new Tracker("first", SCHEDULE, null, config, null);
        var second = new Tracker("second", SCHEDULE, null, config, null);
        var failure = new IllegalStateException("failed attempt");
        var failing = interceptor.intercept(input -> {
            throw failure;
        }, first);
        var retry = interceptor.intercept(input -> {}, second);
        var attempt = new Schedule("value", Metadata.empty(), "attempt-1", Instant.EPOCH, "retry", Instant.EPOCH);
        var batch = batch(List.of(message(1)), 1L);
        interceptor.monitorDispatch(attempt, SCHEDULE, null, "other", false);
        assertFalse(fixture.checkConsumers());

        assertSame(failure, assertThrows(IllegalStateException.class, () -> failing.accept(batch)));
        assertFalse(fixture.checkConsumers(), "Failure must not acknowledge the message");
        interceptor.shutdown(first);
        assertFalse(fixture.checkConsumers(), "The other worker can still retry the message");
        retry.accept(batch);
        assertTrue(fixture.checkConsumers());
        interceptor.shutdown(second);
    }

    @Test
    void partialBatchFailureKeepsTheFailedSchedulePendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(new BatchProcessingException(2L), true, false);
    }

    @Test
    void mappedBatchFailureKeepsTheFailedSchedulePendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(new BatchProcessingException(2L), true, true);
    }

    @Test
    void failureAtFirstMessageKeepsWholeBatchPendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(new BatchProcessingException(1L), false, false);
    }

    @Test
    void failureWithoutIndexKeepsWholeBatchPendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(new BatchProcessingException((Long) null), false, false);
    }

    @Test
    void swallowedConsumerFailureKeepsWholeBatchPendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(new IllegalStateException("consumer failed"), false, false);
    }

    @Test
    void skippedBatchDuringCancellationKeepsWholeBatchPendingUntilRetry() throws Exception {
        assertFailedSchedulesPendingUntilRetry(null, false, false);
    }

    private static void assertFailedSchedulesPendingUntilRetry(RuntimeException failure, boolean prefixCompleted,
                                                              boolean mapBatch) throws Exception {
        var scheduleChecks = new CopyOnWriteArrayList<String>();
        var fixture = new TestFixture(DefaultFluxzero.builder(), fc -> List.of(), LocalClient.newInstance(), false) {
            @Override
            protected SerializedSchedule getSchedule(String scheduleId) {
                scheduleChecks.add(scheduleId);
                return new SerializedSchedule(scheduleId, 0L, message(scheduleId.equals("prefix") ? 1 : 2), false);
            }
        };
        var interceptor = new TestFixture.GivenWhenThenInterceptor(fixture);
        var stopped = new CountDownLatch(1);
        var retried = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var lifecycle = new BatchInterceptor() {
            @Override
            public Consumer<MessageBatch> intercept(Consumer<MessageBatch> consumer, Tracker tracker) {
                var process = interceptor.intercept(consumer, tracker);
                return batch -> {
                    int attempt = attempts.incrementAndGet();
                    if (attempt == 1 && failure == null) {
                        DefaultTracker.currentTracker().orElseThrow().cancel();
                    }
                    process.accept(batch);
                    if (attempt == 2) {
                        retried.countDown();
                    }
                };
            }

            @Override
            public void shutdown(Tracker tracker) {
                interceptor.shutdown(tracker);
                stopped.countDown();
            }
        };
        var builder = ConsumerConfiguration.builder().name(CONSUMER).namespace("other").threads(2);
        if (mapBatch) {
            MappingBatchInterceptor mapper = (batch, tracker) -> batch.withMessages(new ArrayList<>(batch.getMessages()));
            builder.batchInterceptor(mapper);
        }
        var config = builder.batchInterceptor(lifecycle).build();
        var client = trackingClient();
        var batches = new LinkedBlockingQueue<MessageBatch>();
        when(client.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> batches.take());

        var registration = DefaultTracker.start(messages -> {
            if (attempts.get() == 1) {
                if (failure == null) {
                    throw new AssertionError("A cancelled batch should not enter its consumer");
                }
                throw failure;
            }
        }, config, client);
        try {
            var first = new Schedule("first", Metadata.empty(), "attempt-1", Instant.EPOCH, "prefix", Instant.EPOCH);
            var attempt = new Schedule("value", Metadata.empty(), "attempt-2", Instant.EPOCH, "retry", Instant.EPOCH);
            interceptor.monitorDispatch(first, SCHEDULE, null, "other", false);
            interceptor.monitorDispatch(attempt, SCHEDULE, null, "other", false);
            assertFalse(fixture.checkConsumers());

            batches.add(batch(List.of(message(1), message(2)), 2L));
            assertTrue(stopped.await(TIMEOUT.toSeconds(), SECONDS), "The failed worker did not stop");
            if (prefixCompleted) {
                verify(client).storePosition(eq(CONSUMER), any(), eq(1L));
            } else {
                verify(client, never()).storePosition(eq(CONSUMER), any(), eq(1L));
            }
            verify(client, never()).storePosition(eq(CONSUMER), any(), eq(2L));
            scheduleChecks.clear();
            boolean readyBeforeRetry = fixture.checkConsumers();
            assertEquals(List.of(prefixCompleted ? "retry" : "prefix"), scheduleChecks,
                         "Readiness should start at the first unprocessed schedule");

            batches.add(batch(prefixCompleted ? List.of(message(2)) : List.of(message(1), message(2)), 2L));
            assertTrue(retried.await(TIMEOUT.toSeconds(), SECONDS), "The surviving worker did not retry");
            verify(client).storePosition(eq(CONSUMER), any(), eq(2L));
            assertTrue(fixture.checkConsumers());
            assertFalse(readyBeforeRetry, "The failed schedule was still pending before the retry");
        } finally {
            registration.cancel();
        }
    }

    private static Tracker scheduleTracker() {
        var config = ConsumerConfiguration.builder().name(CONSUMER).build();
        return new Tracker("worker", SCHEDULE, null, config, null);
    }

    private static MessageBatch emptyBatch() {
        return batch(List.of(), null);
    }

    private static TrackingClient trackingClient() {
        var client = mock(TrackingClient.class);
        when(client.getMessageType()).thenReturn(SCHEDULE);
        when(client.storePosition(eq(CONSUMER), any(), anyLong())).thenReturn(CompletableFuture.completedFuture(null));
        when(client.disconnectTracker(eq(CONSUMER), anyString(), eq(false), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        return client;
    }

    private static MessageBatch batch(List<SerializedMessage> messages, Long lastIndex) {
        return new MessageBatch(new int[]{0, 128}, messages, lastIndex, Position.newPosition(), true);
    }

    private static SerializedMessage message(long index) {
        var message = new SerializedMessage(new Data<>(new byte[]{1}, String.class.getName(), 0, "text/plain"),
                                            Metadata.empty(), "attempt-" + index, 1L);
        message.setIndex(index);
        message.setSegment(0);
        return message;
    }
}
