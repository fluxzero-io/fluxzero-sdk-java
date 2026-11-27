/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TestTask;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultTrackingShutdownTest {

    @io.fluxzero.sdk.modeling.Aggregate
    record EventRoot() {}

    @Test
    void interruptedCancelRetainsTheAcceptedBatchAndLeavesItsPositionForReplay() throws Exception {
        var handler = new SlowEventHandler();
        var cleaned = new CountDownLatch(1);
        var batchExited = new CountDownLatch(1);
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().configureDefaultConsumer(MessageType.EVENT,
                c -> c.toBuilder().name("cancel-safety").threads(1)
                        .batchInterceptor(StallingBatchInterceptor.builder().desiredBatchSize(2)
                                .maximumStallingDuration(Duration.ofSeconds(5))
                                .retryFrequency(Duration.ofMillis(10)).build())
                        .batchInterceptor(new BatchInterceptor() {
                            public java.util.function.Consumer<io.fluxzero.common.api.tracking.MessageBatch> intercept(
                                    java.util.function.Consumer<io.fluxzero.common.api.tracking.MessageBatch> consumer,
                                    Tracker tracker) {
                                return batch -> {
                                    try { consumer.accept(batch); }
                                    finally { if (!batch.getMessages().isEmpty()) { batchExited.countDown(); } }
                                };
                            }
                            public void shutdown(Tracker tracker) { cleaned.countDown(); }
                        }).build()));
        var app = fixture.getFluxzero();
        var registration = app.registerHandlers(handler);
        try {
            app.eventGateway().publish(io.fluxzero.common.Guarantee.STORED, 1, 2).join();
            handler.awaitFirstEventStarted();
            try {
                Thread.currentThread().interrupt();
                registration.cancel();
                assertTrue(Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
            assertEquals(1L, cleaned.getCount(), "Processing still owns its interceptor resources");
            handler.releaseFirstEvent();
            assertTrue(batchExited.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(1, 2), handler.handledEvents);
            assertTrue(cleaned.await(5, TimeUnit.SECONDS));
            assertEquals(io.fluxzero.common.api.tracking.Position.newPosition(),
                         app.client().getTrackingClient(MessageType.EVENT).getPosition("cancel-safety"));
            var replay = new SlowEventHandler();
            replay.releaseFirstEvent();
            var replayRegistration = app.registerHandlers(replay);
            try {
                assertTrue(replay.completed.await(5, TimeUnit.SECONDS));
                assertEquals(List.of(1, 2), replay.handledEvents);
            } finally { replayRegistration.cancel(); }
        } finally {
            handler.releaseFirstEvent();
            registration.cancel();
            app.close(true);
        }
    }

    @Test
    void unregisteringHandlersDoesNotSkipRemainingMessagesInCurrentBatch() throws Exception {
        SlowEventHandler handler = new SlowEventHandler();
        TestFixture testFixture = TestFixture.createAsync(
                        DefaultFluxzero.builder().configureDefaultConsumer(
                                MessageType.EVENT,
                                c -> c.toBuilder().batchInterceptor(
                                        StallingBatchInterceptor.builder()
                                                .desiredBatchSize(2)
                                                .maximumStallingDuration(Duration.ofSeconds(5))
                                                .retryFrequency(Duration.ofMillis(10))
                                                .build()).build()))
                .consumerTimeout(Duration.ofSeconds(2))
                .suppressPendingConsumerWarning();
        Registration registration = testFixture.getFluxzero().registerHandlers(handler);

        try (var processBatch = new TestTask(() ->
                testFixture.whenEventsAreApplied("aggregate", EventRoot.class, 1, 2).expectNoErrors(),
                handler::releaseFirstEvent)) {
            handler.awaitFirstEventStarted();
            try (var unregister = new TestTask(registration::cancel, handler::releaseFirstEvent)) {
                unregister.awaitBlockedIn(DefaultTracker.class, "awaitCancellation", Duration.ofSeconds(1));
                handler.releaseFirstEvent();
                unregister.awaitCompletion(Duration.ofSeconds(2));
            }
            processBatch.awaitCompletion(Duration.ofSeconds(2));

            assertEquals(List.of(1, 2), handler.handledEvents);
        } finally {
            handler.releaseFirstEvent();
            registration.cancel();
            testFixture.getFluxzero().close(true);
        }
    }

    @Test
    void acceptedConsumerObservationFinishesBeforeDependencyCleanup() throws Exception {
        var app = DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .build(io.fluxzero.sdk.configuration.client.LocalClient.newInstance(null));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
        app.beforeShutdown(() -> cleaned.set(true));
        try (var observation = new TestTask(() -> ((DefaultTracking) app.tracking(MessageType.EVENT)).observeConsumers(
                app, List.of(new SlowEventHandler()), (config, prepared) -> {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    return () -> cancelled.set(true);
                }), release::countDown)) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            assertEquals(io.fluxzero.sdk.configuration.ShutdownStatus.Phase.DRAINING, app.shutdownStatus().phase());
            org.junit.jupiter.api.Assertions.assertFalse(cleaned.get());
            release.countDown();
            observation.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED,
                         stopping.get(5, TimeUnit.SECONDS).result());
            assertTrue(cancelled.get());
            assertTrue(cleaned.get());
        } finally {
            release.countDown();
            app.close(true);
        }
    }

    private static class SlowEventHandler {
        private final CountDownLatch firstEventStarted = new CountDownLatch(1);
        private final CountDownLatch releaseFirstEvent = new CountDownLatch(1);
        private final List<Integer> handledEvents = new CopyOnWriteArrayList<>();
        private final CountDownLatch completed = new CountDownLatch(2);

        private void awaitFirstEventStarted() throws InterruptedException {
            assertTrue(firstEventStarted.await(1, TimeUnit.SECONDS));
        }

        private void releaseFirstEvent() {
            releaseFirstEvent.countDown();
        }

        @HandleEvent
        void handle(Integer event) throws InterruptedException {
            handledEvents.add(event);
            if (event == 1) {
                firstEventStarted.countDown();
                assertTrue(releaseFirstEvent.await(5, TimeUnit.SECONDS));
            }
            completed.countDown();
        }
    }
}
