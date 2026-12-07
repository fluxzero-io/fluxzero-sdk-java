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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.RetryConfiguration;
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
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.spi.AbstractInterruptibleChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OwnedTrackerShutdownTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blockedTransportInterruptCannotHoldShutdownOrForcedRelease(boolean continuation) throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO, null)) {
            var channel = new BlockingRead(scenario.tracking);
            var released = new CompletableFuture<Void>();
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                    .thenAnswer(invocation -> { released.complete(null); return CompletableFuture.completedFuture(null); });
            var config = scenario.config.toBuilder().shutdownContinuation(continuation).build();
            var registration = DefaultTracker.start(messages -> fail("No batch was returned"), config,
                                                    scenario.tracking, scenario.app);
            try {
                channel.worker.get(5, TimeUnit.SECONDS);
                var outcome = CompletableFuture.supplyAsync(scenario.app::shutdown).thenCompose(stage -> stage);
                channel.closing.get(5, TimeUnit.SECONDS);
                assertEquals(ShutdownOutcome.Result.TIMED_OUT, outcome.get(5, TimeUnit.SECONDS).result());
                released.get(5, TimeUnit.SECONDS);
                verify(scenario.tracking, never()).close();
            } finally {
                channel.resume.complete(null);
                registration.cancel();
                channel.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capturedTrackerStopReturnsWhileItsTransportInterruptIsBlocked(boolean bounded) throws Exception {
        try (var scenario = new Scenario(bounded, false)) {
            var channel = new BlockingRead(scenario.tracking);
            var registration = DefaultTracker.start(messages -> fail("No batch was returned"), scenario.config,
                                                    scenario.tracking, scenario.app);
            try {
                var worker = channel.worker.get(5, TimeUnit.SECONDS);
                var stopped = CompletableFuture.runAsync(worker::cancel);
                channel.closing.get(5, TimeUnit.SECONDS);
                stopped.get(5, TimeUnit.SECONDS);
                verify(scenario.tracking, never()).disconnectTerminatedTracker(anyString(), anyString(), any());
            } finally {
                channel.resume.complete(null);
                registration.cancel();
                channel.close();
            }
        }
    }

    private static final class BlockingRead extends AbstractInterruptibleChannel {
        private final CompletableFuture<Registration> worker = new CompletableFuture<>();
        private final CompletableFuture<Void> closing = new CompletableFuture<>();
        private final CompletableFuture<Void> resume = new CompletableFuture<>();

        BlockingRead(TrackingClient tracking) {
            doAnswer(invocation -> { read(); return null; }).when(tracking).readAndWait(anyString(), any(), any());
        }

        private void read() throws IOException {
            begin();
            try {
                worker.complete(DefaultTracker.currentTracker().orElseThrow());
                resume.join();
            } finally {
                end(false);
            }
        }

        @Override
        protected void implCloseChannel() {
            // NIO runs this transport callback on the thread that interrupts the reader.
            closing.complete(null);
            resume.join();
        }
    }

    @org.junit.jupiter.api.Test
    void forcedReleasePreventsAnAlreadyScheduledCheckpointRetry() throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO)) {
            var attempts = new AtomicInteger();
            var worker = new AtomicReference<Thread>();
            when(scenario.tracking.storePosition(anyString(), any(), anyLong())).thenAnswer(invocation -> {
                worker.set(Thread.currentThread());
                return attempts.incrementAndGet() == 1
                        ? CompletableFuture.failedFuture(new IllegalStateException("store failed"))
                        : CompletableFuture.completedFuture(null);
            });
            var firstRelease = new CountDownLatch(1);
            var finalRelease = new CountDownLatch(1);
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                    .thenAnswer(invocation -> {
                        if (firstRelease.getCount() > 0) { firstRelease.countDown(); }
                        else { finalRelease.countDown(); }
                        return CompletableFuture.completedFuture(null);
                    });
            // The retry notification is issued after the decision to retry and before the next transport call.
            var retrySelected = new CountDownLatch(1);
            var resumeRetry = new CompletableFuture<Void>();
            var appender = new AppenderBase<ILoggingEvent>() {
                @Override
                protected void append(ILoggingEvent event) {
                    if (Thread.currentThread() == worker.get() && event.getThrowableProxy() != null) {
                        retrySelected.countDown();
                        resumeRetry.join();
                    }
                }
            };
            var logger = (Logger) LoggerFactory.getLogger(RetryConfiguration.class);
            appender.start();
            logger.addAppender(appender);
            try {
                var registration = DefaultTracker.start(messages -> {}, scenario.config, scenario.tracking, scenario.app);
                try {
                    assertTrue(retrySelected.await(5, TimeUnit.SECONDS));
                    assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                                 scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
                    assertTrue(firstRelease.await(5, TimeUnit.SECONDS));
                    resumeRetry.complete(null);
                    assertTrue(finalRelease.await(5, TimeUnit.SECONDS));
                    assertEquals(1, attempts.get());
                } finally {
                    resumeRetry.complete(null);
                    registration.cancel();
                }
            } finally {
                logger.detachAppender(appender);
                appender.stop();
            }
        }
    }

    @org.junit.jupiter.api.Test
    void forcedTimeoutReleasesExternalOwnershipBeforePendingProcessingFinishes() throws Exception {
        verifyForcedRelease(false);
    }

    @org.junit.jupiter.api.Test
    void failedForcedCallbackPreservesStoredFinalAckWithNonePublishing() throws Exception {
        verifyForcedRelease(true);
    }

    private void verifyForcedRelease(boolean failedCallback) throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO, failedCallback ? Guarantee.NONE : null)) {
            if (failedCallback) {
                assertEquals(Guarantee.NONE, io.fluxzero.sdk.configuration.ApplicationProperties
                        .getDefaultDeliveryGuarantee(scenario.app.propertySource()));
            }
            var entered = new CountDownLatch(1);
            var processing = new CompletableFuture<Void>();
            var forceStarted = new CountDownLatch(1);
            var finalStarted = new CountDownLatch(1);
            var cleaned = new CountDownLatch(1);
            var forceAck = new CompletableFuture<Void>();
            var finalAck = new CompletableFuture<Void>();
            var releases = new AtomicInteger();
            var config = scenario.config.toBuilder().batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                public java.util.function.Consumer<MessageBatch> intercept(java.util.function.Consumer<MessageBatch> next,
                                                                           io.fluxzero.sdk.tracking.Tracker tracker) {
                    return next;
                }
                public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) { cleaned.countDown(); }
            }).build();
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                    .thenAnswer(inv -> {
                        if (releases.incrementAndGet() == 1) { forceStarted.countDown(); return forceAck; }
                        finalStarted.countDown();
                        return finalAck;
                    });
            var registration = DefaultTracker.startAsync(messages -> {
                entered.countDown();
                return processing;
            }, config, scenario.tracking, scenario.app);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                             scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
                assertTrue(forceStarted.await(5, TimeUnit.SECONDS));
                assertFalse(processing.isDone());
                assertEquals(1L, cleaned.getCount());
                verify(scenario.tracking, never()).close();
                forceAck.complete(null);
                if (failedCallback) { processing.completeExceptionally(new IllegalStateException("abandoned callback")); }
                else { processing.complete(null); }
                assertTrue(finalStarted.await(5, TimeUnit.SECONDS));
                assertEquals(1, scenario.app.shutdownStatus().pendingTrackers(), "Final release is still pending");
                verify(scenario.tracking, never()).disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.NONE));
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong(), any());
                finalAck.complete(null);
                assertTrue(cleaned.await(5, TimeUnit.SECONDS));
            } finally {
                processing.complete(null); forceAck.complete(null); finalAck.complete(null);
                registration.cancel();
            }
        }
    }

    @org.junit.jupiter.api.Test
    void finalReleaseSettlesAReadAdmittedAfterForcedRelease() throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO)) {
            var enteredRead = new CountDownLatch(1);
            var lateRead = new CompletableFuture<Void>();
            var firstRelease = new CountDownLatch(1);
            var finalRelease = new CountDownLatch(1);
            var finalAck = new CompletableFuture<Void>();
            var cleanup = new CountDownLatch(1);
            var calls = new AtomicInteger();
            var handled = new AtomicInteger();
            var admittedReads = new AtomicInteger();
            when(scenario.tracking.readAndWait(anyString(), any(), any())).thenAnswer(inv -> {
                enteredRead.countDown();
                lateRead.join(); // Model read registration already admitted before cancellation, immune to interruption.
                admittedReads.incrementAndGet();
                var message = mock(SerializedMessage.class);
                when(message.getIndex()).thenReturn(42L);
                return new MessageBatch(new int[]{0, 128}, List.of(message), 42L, Position.newPosition(), true);
            });
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                    .thenAnswer(inv -> {
                        if (calls.incrementAndGet() == 1) {
                            firstRelease.countDown(); return CompletableFuture.completedFuture(null);
                        }
                        finalRelease.countDown(); return finalAck;
                    });
            var config = scenario.config.toBuilder().batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                public java.util.function.Consumer<MessageBatch> intercept(java.util.function.Consumer<MessageBatch> next,
                                                                           io.fluxzero.sdk.tracking.Tracker tracker) {
                    return next;
                }
                public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) { cleanup.countDown(); }
            }).build();
            var registration = DefaultTracker.start(messages -> handled.incrementAndGet(), config,
                                                     scenario.tracking, scenario.app);
            try {
                assertTrue(enteredRead.await(5, TimeUnit.SECONDS));
                assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                             scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
                assertTrue(firstRelease.await(5, TimeUnit.SECONDS));
                assertEquals(1L, cleanup.getCount());
                lateRead.complete(null);
                assertTrue(finalRelease.await(5, TimeUnit.SECONDS));
                assertEquals(1, admittedReads.get());
                assertEquals(0, handled.get(), "The late read must not become new business processing");
                assertEquals(1, scenario.app.shutdownStatus().pendingTrackers());
                verify(scenario.tracking, never()).storePosition(anyString(), any(), anyLong());
                verify(scenario.tracking, never()).close();
                finalAck.complete(null);
                assertTrue(cleanup.await(5, TimeUnit.SECONDS));
            } finally { lateRead.complete(null); finalAck.complete(null); registration.cancel(); }
        }
    }

    @org.junit.jupiter.api.Test
    void forcedTimeoutFencesLateAutomaticPositionOnAnExternalTransport() throws Exception {
        try (var scenario = new Scenario(true, false, Duration.ZERO)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var disconnected = new CountDownLatch(1);
            var batchExited = new CountDownLatch(1);
            var config = scenario.config.toBuilder().batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                public java.util.function.Consumer<MessageBatch> intercept(java.util.function.Consumer<MessageBatch> next,
                                                                           io.fluxzero.sdk.tracking.Tracker tracker) {
                    return batch -> { try { next.accept(batch); } finally { batchExited.countDown(); } };
                }
            }).build();
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), any())).thenAnswer(inv -> {
                if (batchExited.getCount() == 0) { disconnected.countDown(); }
                return CompletableFuture.completedFuture(null);
            });
            var registration = DefaultTracker.startAsync(messages -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return CompletableFuture.completedFuture(null);
            }, config, scenario.tracking, scenario.app);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                             scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
                verify(scenario.tracking, never()).close();
                release.countDown();
                assertTrue(batchExited.await(5, TimeUnit.SECONDS));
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
    void forcedConstructionReleasesAnEnrolledTrackerWithoutStartingReads() throws Exception {
        try (var scenario = new Scenario(true, false)) {
            var identities = new AtomicInteger();
            var released = new CompletableFuture<Void>();
            when(scenario.tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                    .thenAnswer(inv -> { released.complete(null); return CompletableFuture.completedFuture(null); });
            var config = scenario.config.toBuilder().threads(2).trackerIdFactory(client -> {
                int id = identities.incrementAndGet();
                if (id == 2) {
                    ((DefaultFluxzero) scenario.app).shutdownCoordinator().abort(new IllegalStateException("startup stop"));
                }
                return "constructed-" + id;
            }).build();
            assertThrows(IllegalStateException.class, () -> DefaultTracker.start(
                    messages -> fail("No worker should start after construction was abandoned"),
                    config, scenario.tracking, scenario.app));
            released.get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.FAILED,
                         scenario.app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
            verify(scenario.tracking, never()).readAndWait(anyString(), any(), any());
            verify(scenario.tracking, never()).close();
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
            this(bounded, topic, budget, null);
        }

        Scenario(boolean bounded, boolean topic, Duration budget, Guarantee deliveryGuarantee) {
            var builder = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                    .disableKeepalive().disableScheduledCommandHandler().disableApplicationLifecycleMetrics()
                    .disableCacheEvictionMetrics().disableTrackingMetrics();
            if (bounded) { builder.shutdownTimeout(budget); }
            if (deliveryGuarantee != null) {
                builder.replacePropertySource(existing -> key ->
                        io.fluxzero.sdk.configuration.ApplicationProperties.DEFAULT_DELIVERY_GUARANTEE_PROPERTY.equals(key)
                                ? deliveryGuarantee.name() : existing.get(key));
            }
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
