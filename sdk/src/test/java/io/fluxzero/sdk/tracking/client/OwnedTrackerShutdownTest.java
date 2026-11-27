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
 */

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OwnedTrackerShutdownTest {
    @org.junit.jupiter.api.Test
    void forcedTimeoutFencesLateAutomaticPositionOnAnExternalTransport() throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var disconnected = new CountDownLatch(1);
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), any())).thenAnswer(inv -> {
                disconnected.countDown();
                return CompletableFuture.completedFuture(null);
            });
            var registration = DefaultTracker.startAsync(messages -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return CompletableFuture.completedFuture(null);
            }, scenario.config, scenario.tracking, scenario.app);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                             scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
                verify(scenario.tracking, never()).close();
                release.countDown();
                assertTrue(disconnected.await(5, TimeUnit.SECONDS));
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong(), any());
            } finally {
                release.countDown();
                registration.cancel();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selfCancellationDefersCleanupAndDoesNotAcknowledgeTheAbandonedBatch(boolean bounded) throws Exception {
        try (var scenario = new Scenario(bounded, false)) {
            var ready = new CountDownLatch(1);
            var exited = new CountDownLatch(1);
            var disconnected = new CountDownLatch(1);
            var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
            var prematureCleanup = new java.util.concurrent.atomic.AtomicBoolean();
            var registrationRef = new java.util.concurrent.atomic.AtomicReference<Registration>();
            var config = scenario.config.toBuilder().batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                public java.util.function.Consumer<MessageBatch> intercept(java.util.function.Consumer<MessageBatch> next,
                                                                           io.fluxzero.sdk.tracking.Tracker tracker) {
                    return batch -> { try { next.accept(batch); } finally { exited.countDown(); } };
                }
                public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) { cleaned.set(true); }
            }).build();
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), any())).thenAnswer(inv -> {
                disconnected.countDown();
                return CompletableFuture.completedFuture(null);
            });
            Registration registration = DefaultTracker.startAsync(messages -> {
                try { assertTrue(ready.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                registrationRef.get().cancel();
                prematureCleanup.set(cleaned.get());
                return CompletableFuture.completedFuture(null);
            }, config, scenario.tracking, scenario.app);
            registrationRef.set(registration);
            ready.countDown();
            try {
                assertTrue(exited.await(5, TimeUnit.SECONDS));
                assertFalse(prematureCleanup.get(), "Self-cancel must retain resources until processing exits");
                assertTrue(disconnected.await(5, TimeUnit.SECONDS));
                registration.cancel();
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong(), any());
            } finally { ready.countDown(); registration.cancel(); }
        }
    }

    @ParameterizedTest
    @CsvSource({"type,false", "type,true", "topic,false", "topic,true", "transport,false", "transport,true"})
    void asyncCallbackCompletesBeforePositionAndOwnedDrain(String route, boolean bounded) throws Exception {
        try (var scenario = new Scenario(bounded, route.equals("topic"))) {
            var completion = new CompletableFuture<Void>();
            var entered = new CountDownLatch(1);
            java.util.function.Function<List<SerializedMessage>, CompletableFuture<Void>> callback = messages -> {
                assertSame(scenario.app, Fluxzero.get());
                assertEquals(42L, messages.getFirst().getIndex());
                entered.countDown();
                return completion;
            };
            var registration = switch (route) {
                case "type" -> DefaultTracker.startAsync(callback, MessageType.EVENT, scenario.config, scenario.app);
                case "topic" -> DefaultTracker.startAsync(callback, MessageType.CUSTOM, "owned-topic",
                                                          scenario.config, scenario.app);
                default -> DefaultTracker.startAsync(callback, scenario.config, scenario.tracking, scenario.app);
            };
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
                var stopping = bounded ? scenario.app.shutdown().toCompletableFuture() : null;
                if (bounded) { assertFalse(stopping.isDone()); }
                completion.complete(null);
                assertTrue(scenario.stored.await(5, TimeUnit.SECONDS));
                if (bounded) {
                    assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
                    verify(scenario.tracking).disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED));
                }
            } finally {
                completion.complete(null);
                registration.cancel();
            }
            verify(scenario.tracking, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "null"})
    void asyncFailureDoesNotCommitPositionAndReportsFailedShutdown(String failure) throws Exception {
        try (var scenario = new Scenario(true, false)) {
            var completion = new CompletableFuture<Void>();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Registration registration = DefaultTracker.startAsync(messages -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return failure.equals("null") ? null : completion;
            }, scenario.config, scenario.tracking, scenario.app);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var stopping = scenario.app.shutdown().toCompletableFuture();
                release.countDown();
                completion.completeExceptionally(new IllegalArgumentException("processing failed"));
                assertEquals(ShutdownOutcome.Result.FAILED, stopping.get(5, TimeUnit.SECONDS).result());
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
            } finally {
                release.countDown();
                completion.complete(null);
                registration.cancel();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitOwnerCancelsCustomTransportWithoutClosingIt(boolean bounded) throws Exception {
        try (var scenario = new Scenario(bounded, false)) {
            var fetching = new CountDownLatch(1);
            doAnswer(invocation -> {
                fetching.countDown();
                new CountDownLatch(1).await();
                return null;
            }).when(scenario.tracking).readAndWait(anyString(), any(), any());
            var registration = DefaultTracker.start(messages -> {}, scenario.config, scenario.tracking, scenario.app);
            try {
                assertTrue(fetching.await(5, TimeUnit.SECONDS));
                scenario.app.close();
                assertFalse(((DefaultTracker.TrackerRegistration) registration).isRunning());
                if (bounded) {
                    assertThrows(IllegalStateException.class, () -> DefaultTracker.start(
                            messages -> {}, scenario.config, scenario.tracking, scenario.app));
                }
                verify(scenario.tracking, never()).close();
            } finally {
                registration.cancel();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStartReleasesAlreadyConstructedInterceptorsWithoutARegistration(boolean bounded) {
        try (var scenario = new Scenario(bounded, false)) {
            var identities = new AtomicInteger();
            var acquired = new AtomicInteger();
            var released = new AtomicInteger();
            var failure = new IllegalStateException("second tracker identity");
            var configuration = scenario.config.toBuilder().threads(2).trackerIdFactory(client -> {
                if (identities.incrementAndGet() == 2) { throw failure; }
                return "first";
            }).batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                @Override
                public java.util.function.Consumer<MessageBatch> intercept(
                        java.util.function.Consumer<MessageBatch> consumer, io.fluxzero.sdk.tracking.Tracker tracker) {
                    acquired.incrementAndGet();
                    return consumer;
                }
                @Override
                public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) { released.incrementAndGet(); }
            }).build();
            assertSame(failure, assertThrows(IllegalStateException.class, () -> DefaultTracker.start(
                    messages -> {}, configuration, scenario.tracking, scenario.app)));
            assertEquals(1, acquired.get());
            assertEquals(1, released.get());
            assertEquals(0, scenario.app.shutdownStatus().pendingTrackers());
        }
    }

    @org.junit.jupiter.api.Test
    void closingDuringTrackerConstructionAlsoRollsBackBeforeOwnershipEnrollment() {
        try (var scenario = new Scenario(true, false)) {
            var released = new AtomicInteger();
            var config = scenario.config.toBuilder().batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                @Override
                public java.util.function.Consumer<MessageBatch> intercept(
                        java.util.function.Consumer<MessageBatch> consumer, io.fluxzero.sdk.tracking.Tracker tracker) {
                    ((DefaultFluxzero) scenario.app).shutdownCoordinator().abort(new IllegalStateException("owner stop"));
                    return consumer;
                }
                @Override
                public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) { released.incrementAndGet(); }
            }).build();
            assertThrows(IllegalStateException.class, () -> DefaultTracker.start(
                    messages -> {}, config, scenario.tracking, scenario.app));
            assertEquals(1, released.get());
            assertEquals(0, scenario.app.shutdownStatus().pendingTrackers());
        }
    }

    private static class Scenario implements AutoCloseable {
        final TrackingClient tracking = mock(TrackingClient.class);
        final LocalClient client = spy(LocalClient.newInstance(null));
        final Fluxzero app;
        final ConsumerConfiguration config = ConsumerConfiguration.builder().name("owned")
                .awaitAsyncResults(false).awaitOutgoingWrites(false).build();
        final CountDownLatch stored = new CountDownLatch(1);

        Scenario(boolean bounded, boolean topic) {
            this(bounded, topic, Duration.ofSeconds(10));
        }

        Scenario(boolean bounded, boolean topic, Duration budget) {
            var builder = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                    .disableKeepalive().disableScheduledCommandHandler().disableApplicationLifecycleMetrics()
                    .disableCacheEvictionMetrics().disableTrackingMetrics();
            if (bounded) { builder.shutdownTimeout(budget); }
            app = builder.build(client);
            var type = topic ? MessageType.CUSTOM : MessageType.EVENT;
            when(tracking.getMessageType()).thenReturn(type);
            when(tracking.getTopic()).thenReturn(topic ? "owned-topic" : null);
            doReturn(client).when(client).forNamespace(any());
            doReturn(tracking).when(client).getTrackingClient(type, topic ? "owned-topic" : null);
            var reads = new AtomicInteger();
            when(tracking.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> {
                if (reads.getAndIncrement() == 0) {
                    var message = mock(SerializedMessage.class);
                    when(message.getIndex()).thenReturn(42L);
                    return new MessageBatch(new int[]{0, 128}, List.of(message), 42L, Position.newPosition(), true);
                }
                new CountDownLatch(1).await();
                return null;
            });
            when(tracking.storePosition(anyString(), any(), anyLong())).thenAnswer(invocation -> {
                stored.countDown();
                return CompletableFuture.completedFuture(null);
            });
            when(tracking.disconnectTerminatedTracker(anyString(), anyString(), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
        }

        @Override
        public void close() { app.close(true); }
    }
}
