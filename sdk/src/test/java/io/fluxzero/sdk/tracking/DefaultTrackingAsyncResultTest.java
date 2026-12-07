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
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.ShutdownCoordinator;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DefaultResultGateway;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultTrackingAsyncResultTest {

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void unhandledAsyncFailureRemainsExceptionalAfterResultPublication(boolean passive) {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var publication = new CompletableFuture<Void>();
        when(gateway.respond(any(), eq("benchmark-app"), eq(7))).thenReturn(publication);
        var tracking = tracking(gateway, serializer);
        var result = new CompletableFuture<String>();
        var failure = new IllegalStateException("unhandled");
        try {
            DeserializingMessage message = message(serializer);
            message.getSerializedObject().setIndex(42L);
            var completion = tracking.report(result, descriptor(), message,
                    ConsumerConfiguration.builder().name("web").passive(passive).awaitAsyncResults(true).build())
                    .toCompletableFuture();
            result.completeExceptionally(failure);
            if (!passive) assertFalse(completion.isDone(), "Required result publication remains part of completion");
            publication.complete(null);
            BatchProcessingException stopped = assertInstanceOf(
                    BatchProcessingException.class, io.fluxzero.common.ObjectUtils.unwrapException(
                            assertThrows(java.util.concurrent.CompletionException.class, completion::join)));
            assertEquals(42L, stopped.getMessageIndex());
            assertSame(failure, stopped.getCause());
            if (passive) verify(gateway, never()).respond(any(), any(), any());
            else verify(gateway).respond(any(), eq("benchmark-app"), eq(7));
        } finally { publication.complete(null); tracking.close(); }
    }

    @Test
    void unawaitedAsyncFailureStopsOnlyTheTrackerThatHandledTheMessage() {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        when(gateway.respond(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        var tracking = tracking(gateway, serializer);
        var trackerStops = new AtomicInteger();
        tracking.boundTracker = trackerStops::incrementAndGet;
        var result = new CompletableFuture<String>();
        var later = new CompletableFuture<String>();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").build();
        try {
            tracking.report(result, descriptor(), message(serializer), config);
            // The registration is captured while the message is handled, not when its result fails.
            tracking.boundTracker = () -> { throw new AssertionError("A later tracker must not be stopped"); };
            result.completeExceptionally(new IllegalStateException("unhandled"));
            assertEquals(1, trackerStops.get());
            // Tracking itself stays open: a result that completes afterwards is still published.
            tracking.boundTracker = null;
            tracking.report(later, descriptor(), message(serializer), config);
            later.complete("ok");
            verify(gateway).respond(eq("ok"), eq("benchmark-app"), eq(7));
        } finally {
            tracking.boundTracker = null;
            tracking.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void nestedUnawaitedFailureStopsOriginalTracker(boolean budget, boolean publicationFails) {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var publication = new CompletableFuture<Void>();
        when(gateway.respond(any(), any(), any())).thenReturn(publication);
        var tracking = tracking(gateway, serializer);
        if (budget) {
            tracking.withShutdownCoordinator(new ShutdownCoordinator(Duration.ofSeconds(10)));
        }
        var originalStops = new AtomicInteger();
        var otherStops = new AtomicInteger();
        var invocation = new CompletableFuture<Object>();
        var result = new CompletableFuture<String>();
        try {
            tracking.boundTracker = originalStops::incrementAndGet;
            var batchResult = tracking.report(invocation, descriptor(), message(serializer),
                                              ConsumerConfiguration.builder().name("web").build());
            assertTrue(batchResult.toCompletableFuture().isDone());
            tracking.boundTracker = otherStops::incrementAndGet;
            invocation.complete(result);
            if (publicationFails) {
                result.complete("ok");
                publication.completeExceptionally(new IllegalStateException("publication failed"));
            } else {
                result.completeExceptionally(new IllegalStateException("handler failed"));
                assertEquals(1, originalStops.get(), "An open error reply must not keep the tracker fetching");
                publication.complete(null);
            }
            assertEquals(1, originalStops.get());
            assertEquals(0, otherStops.get());
        } finally {
            publication.complete(null);
            tracking.close();
        }
    }

    @Test
    void completedNestedFailureKeepsOriginalWorkerAndWaitsForItsErrorReply() throws Exception {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var reply = new CompletableFuture<Void>();
        when(gateway.respond(any(), any(), any())).thenReturn(reply);
        var shutdown = new ShutdownCoordinator(Duration.ofSeconds(10));
        try (var tracking = tracking(gateway, serializer)) {
            tracking.withShutdownCoordinator(shutdown);
            shutdown.configure(tracking::close, () -> {}, () -> {});
            var stops = new AtomicInteger();
            tracking.boundTracker = stops::incrementAndGet;
            var invocation = new CompletableFuture<Object>();
            shutdown.handleLocal(() -> tracking.report(invocation, descriptor(), message(serializer),
                    ConsumerConfiguration.builder().name("web").build()), ignored -> null);
            var stopping = shutdown.shutdown().toCompletableFuture();
            tracking.boundTracker = () -> { throw new AssertionError("Unexpected tracker stop"); };
            invocation.complete(CompletableFuture.failedFuture(new IllegalStateException("handler failed")));
            try {
                assertEquals(1, stops.get());
                verify(gateway).respond(any(), eq("benchmark-app"), eq(7));
                assertFalse(stopping.isDone());
            } finally {
                reply.complete(null);
            }
            assertEquals(ShutdownOutcome.Result.FAILED, stopping.get(5, TimeUnit.SECONDS).result());
            assertEquals(0, shutdown.status().pendingActivities());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedDeferredErrorReplyRetainsCompletionAndStopsWorkerOnce(boolean stopThrows) throws Exception {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var reply = new CompletableFuture<Void>();
        when(gateway.respond(any(), any(), any())).thenReturn(reply);
        var shutdown = new ShutdownCoordinator(Duration.ofSeconds(10));
        var tracking = tracking(gateway, serializer);
        tracking.withShutdownCoordinator(shutdown);
        shutdown.configure(tracking::close, () -> {}, () -> {});
        var stops = new AtomicInteger();
        tracking.boundTracker = () -> {
            stops.incrementAndGet();
            if (stopThrows) { throw new IllegalStateException("stop failed"); }
        };
        var result = new CompletableFuture<String>();
        var beforeReply = new CompletableFuture<Void>();
        var message = message(serializer);
        Invocation.awaitBeforeResultPublication(message, beforeReply);
        try {
            shutdown.handleLocal(() -> tracking.report(result, descriptor(), message,
                    ConsumerConfiguration.builder().name("web").build()), ignored -> null);
            var stopping = shutdown.shutdown().toCompletableFuture();
            result.completeExceptionally(new IllegalStateException("handler failed"));
            assertEquals(1, stops.get());
            beforeReply.complete(null);
            assertFalse(stopping.isDone());
            reply.completeExceptionally(new IllegalStateException("reply failed"));
            assertEquals(ShutdownOutcome.Result.FAILED, stopping.get(5, TimeUnit.SECONDS).result());
            assertEquals(0, shutdown.status().pendingActivities());
            assertEquals(1, stops.get());
        } finally {
            beforeReply.complete(null);
            reply.complete(null);
            tracking.close();
        }
    }

    @Test
    @Timeout(10)
    void unhandledAsyncFailureStopsBatchAtFirstFailedMessage() throws Exception {
        assertFirstFailedMessage(false);
    }

    @Test
    @Timeout(10)
    void boundedTrackingStopsItsAwaitedBatchAtFirstFailedMessage() throws Exception {
        assertFirstFailedMessage(true);
    }

    private void assertFirstFailedMessage(boolean budget) throws Exception {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        when(gateway.respond(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        var tracking = tracking(gateway, serializer);
        if (budget) {
            tracking.withShutdownCoordinator(new ShutdownCoordinator(Duration.ofSeconds(10)));
        }
        DeserializingMessage first = message(serializer, "first", null);
        DeserializingMessage second = message(serializer, "second", null);
        DeserializingMessage third = message(serializer, "third", null);
        first.getSerializedObject().setIndex(10L);
        second.getSerializedObject().setIndex(11L);
        third.getSerializedObject().setIndex(12L);
        var stop = new IllegalStateException("stop tracking");
        var errorCount = new AtomicInteger();
        HandlerInvoker invoker = mock(HandlerInvoker.class);
        when(invoker.isPassive()).thenReturn(false);
        when(invoker.getMethod()).thenReturn(DefaultTrackingAsyncResultTest.class.getDeclaredMethod("descriptor"));
        when(invoker.invoke()).thenReturn(
                CompletableFuture.completedFuture("ok"),
                CompletableFuture.failedFuture(new IllegalStateException("second failed")),
                CompletableFuture.failedFuture(new IllegalStateException("third failed")));
        Handler<DeserializingMessage> handler = mock(Handler.class);
        when(handler.getInvokerOrNull(any())).thenReturn(invoker);
        when(handler.getInvoker(any())).thenReturn(Optional.of(invoker));
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(true)
                .errorHandler((error, description, retry) -> {
                    errorCount.incrementAndGet();
                    throw stop;
                }).build();
        try {
            BatchProcessingException stopped = assertThrows(BatchProcessingException.class,
                    () -> tracking.handleBatch(List.of(first, second, third), List.of(handler), config, true));
            assertEquals(11L, stopped.getMessageIndex());
            assertSame(stop, stopped.getCause());
            assertEquals(2, errorCount.get(), "Each failed handler is offered to the error handler exactly once");
        } finally {
            tracking.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @Timeout(10)
    void deferredFailurePublishesErrorHandlerRecoveryOnce(boolean asynchronousRecovery, boolean awaitResults)
            throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        CompletableFuture<Object> published = new CompletableFuture<>();
        when(gateway.respond(any(), eq("benchmark-app"), eq(7))).thenAnswer(invocation -> {
            published.complete(invocation.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });
        TestTracking tracking = tracking(gateway, serializer);
        CompletableFuture<Object> deferred = new CompletableFuture<>();
        CompletableFuture<Object> recovery = new CompletableFuture<>();
        CountDownLatch observed = new CountDownLatch(1);
        CountDownLatch errorHandled = new CountDownLatch(1);
        AtomicInteger errorCount = new AtomicInteger();
        AtomicReference<CompletableFuture<Void>> owned = new AtomicReference<>();
        IllegalStateException failure = new IllegalStateException("commit rejected");
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(awaitResults)
                .errorHandler((error, description, retry) -> {
                    assertSame(failure, error);
                    errorCount.incrementAndGet();
                    errorHandled.countDown();
                    return asynchronousRecovery ? recovery : "recovered";
                }).build();
        CompletableFuture<Void> batch = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(message(serializer)), List.of(handler(() -> {
                    owned.set(Invocation.observeDeferredResult(deferred, () -> { }));
                    DeserializingMessage.whenBatchCompletes(ignored -> AsyncCompletionScope.register(owned.get()));
                    observed.countDown();
                })), config, true));
        try {
            assertTrue(observed.await(1, TimeUnit.SECONDS));
            deferred.completeExceptionally(failure);
            assertTrue(errorHandled.await(1, TimeUnit.SECONDS));
            if (asynchronousRecovery) {
                assertFalse(owned.get().isDone());
                assertFalse(batch.isDone());
                assertFalse(published.isDone());
                recovery.complete("recovered");
            }
            batch.get(2, TimeUnit.SECONDS);
            assertEquals("recovered", published.get(2, TimeUnit.SECONDS));
            assertEquals(1, errorCount.get());
        } finally {
            deferred.complete(null);
            recovery.complete("recovered");
            tracking.close();
        }
    }

    @Test
    @Timeout(10)
    void throwingErrorHandlerKeepsDeferredBatchFailureExceptional() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        TestTracking tracking = tracking(gateway, serializer);
        CompletableFuture<Object> deferred = new CompletableFuture<>();
        CountDownLatch observed = new CountDownLatch(1);
        AtomicInteger errorCount = new AtomicInteger();
        IllegalStateException stop = new IllegalStateException("stop tracking");
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(true)
                .errorHandler((error, description, retry) -> {
                    errorCount.incrementAndGet();
                    throw stop;
                }).build();
        CompletableFuture<Void> batch = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(message(serializer)), List.of(handler(() -> {
                    CompletableFuture<Void> owned = Invocation.observeDeferredResult(deferred, () -> { });
                    DeserializingMessage.whenBatchCompletes(ignored -> AsyncCompletionScope.register(owned));
                    observed.countDown();
                })), config, false));
        try {
            assertTrue(observed.await(1, TimeUnit.SECONDS));
            deferred.completeExceptionally(new IllegalStateException("commit failed"));
            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> batch.get(2, TimeUnit.SECONDS));
            assertSame(stop, io.fluxzero.common.ObjectUtils.unwrapException(failure));
            assertEquals(1, errorCount.get());
        } finally {
            deferred.complete(null);
            tracking.close();
        }
    }

    @Test
    @Timeout(10)
    void deferredRetryRequestsProgressAndRetainsOneBatchOwner() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        when(gateway.respond(any(), eq("benchmark-app"), eq(7)))
                .thenReturn(CompletableFuture.completedFuture(null));
        TestTracking tracking = tracking(gateway, serializer);
        CompletableFuture<Object> first = new CompletableFuture<>();
        CompletableFuture<Object> retried = new CompletableFuture<>();
        CountDownLatch observed = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicBoolean progressRequested = new AtomicBoolean();
        AtomicReference<CompletableFuture<Void>> owner = new AtomicReference<>();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(true)
                .errorHandler((error, description, retry) -> {
                    errors.incrementAndGet();
                    try {
                        return retry.call();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).build();
        Handler<DeserializingMessage> handler = handler(() -> {
            boolean initial = attempts.incrementAndGet() == 1;
            CompletableFuture<Void> owned = Invocation.observeDeferredResult(initial ? first : retried, () -> {
                progressRequested.set(true);
                retried.complete("retried");
            });
            if (initial) {
                owner.set(owned);
                DeserializingMessage.whenBatchCompletes(ignored -> AsyncCompletionScope.register(owned));
                observed.countDown();
            } else {
                assertSame(owner.get(), owned);
            }
        });
        CompletableFuture<Void> batch = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(message(serializer)), List.of(handler), config, true));
        try {
            assertTrue(observed.await(1, TimeUnit.SECONDS));
            first.completeExceptionally(new IllegalStateException("retry this commit"));
            batch.get(2, TimeUnit.SECONDS);
            assertTrue(progressRequested.get());
            assertEquals(2, attempts.get());
            assertEquals(1, errors.get());
            verify(gateway).respond("retried", "benchmark-app", 7);
        } finally {
            first.complete(null);
            retried.complete(null);
            tracking.close();
        }
    }

    @Test
    @Timeout(10)
    void asynchronousRecoveryCanAcquireItsFirstDeferredResultOwner() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        when(gateway.respond(any(), eq("benchmark-app"), eq(7)))
                .thenReturn(CompletableFuture.completedFuture(null));
        TestTracking tracking = tracking(gateway, serializer);
        CompletableFuture<Object> recovery = new CompletableFuture<>();
        CompletableFuture<Object> deferred = new CompletableFuture<>();
        AtomicReference<Runnable> resumeRecovery = new AtomicReference<>();
        AtomicReference<CompletableFuture<Void>> owner = new AtomicReference<>();
        CountDownLatch recoveryStarted = new CountDownLatch(1);
        CountDownLatch initialInvocationReturned = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(true)
                .errorHandler((error, description, retry) -> {
                    resumeRecovery.set(DeserializingMessage.getCurrent().captureContext().wrap(() -> {
                        try {
                            recovery.complete(retry.call());
                        } catch (Throwable failure) {
                            recovery.completeExceptionally(failure);
                        }
                    }));
                    recoveryStarted.countDown();
                    return recovery;
                }).build();
        Handler<DeserializingMessage> handler = handler(() -> {
            if (attempts.incrementAndGet() == 1) {
                DeserializingMessage.whenBatchCompletes(ignored -> initialInvocationReturned.countDown());
                throw new IllegalStateException("fail before starting a commit");
            }
            owner.set(Invocation.observeDeferredResult(deferred, () -> deferred.complete("recovered")));
        });
        CompletableFuture<Void> batch = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(message(serializer)), List.of(handler), config, true));
        try {
            assertTrue(recoveryStarted.await(1, TimeUnit.SECONDS));
            assertTrue(initialInvocationReturned.await(1, TimeUnit.SECONDS));
            assertFalse(batch.isDone());
            resumeRecovery.get().run();
            batch.get(2, TimeUnit.SECONDS);
            owner.get().get(2, TimeUnit.SECONDS);
            assertEquals(2, attempts.get());
            verify(gateway).respond("recovered", "benchmark-app", 7);
        } finally {
            deferred.complete(null);
            recovery.complete(null);
            tracking.close();
        }
    }

    @Test
    @Timeout(10)
    void nestedDeferredWorkPreservesOuterResultAndItsOwnBatchFailure() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        CompletableFuture<Object> published = new CompletableFuture<>();
        when(gateway.respond(any(), eq("benchmark-app"), eq(7))).thenAnswer(invocation -> {
            published.complete(invocation.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });
        TestTracking tracking = tracking(gateway, serializer);
        DeserializingMessage outer = message(serializer);
        DeserializingMessage nested = message(serializer, "nested", null);
        CompletableFuture<Object> deferred = new CompletableFuture<>();
        AtomicInteger errors = new AtomicInteger();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(true)
                .errorHandler((error, description, retry) -> {
                    errors.incrementAndGet();
                    return error;
                }).build();
        Handler<DeserializingMessage> handler = handlerInvoker(HandlerInvoker.call(() -> {
            nested.apply(current -> Invocation.performInvocation(() -> {
                assertNull(Invocation.observeDeferredResult(deferred, () -> { }));
                return null;
            }));
            DeserializingMessage.whenBatchCompletes(ignored -> AsyncCompletionScope.register(deferred));
            return "outer result";
        }));
        CompletableFuture<Void> batch = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(outer), List.of(handler), config, true));
        try {
            assertEquals("outer result", published.get(2, TimeUnit.SECONDS));
            assertFalse(batch.isDone());
            IllegalStateException nestedFailure = new IllegalStateException("nested commit failed");
            deferred.completeExceptionally(nestedFailure);
            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> batch.get(2, TimeUnit.SECONDS));
            assertSame(nestedFailure, io.fluxzero.common.ObjectUtils.unwrapException(failure));
            assertEquals(0, errors.get());
        } finally {
            deferred.complete(null);
            tracking.close();
        }
    }

    private static CompletableFuture<Void> runIsolatedBatch(Runnable task) {
        // A JUnit ForkJoin worker must not steal this task while waiting for an intermediate result: batch
        // completion deliberately blocks until the test supplies a commit or recovery outcome.
        return CompletableFuture.runAsync(task, command -> Thread.ofVirtual().start(command));
    }

    @Test
    void defaultResultGatewaySkipsPublicationCompletionWhenResultsAreNotAwaited() {
        JacksonSerializer serializer = new JacksonSerializer();
        DefaultResultGateway resultGateway = mock(DefaultResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);

        CompletionStage<Void> completion = tracking.report(
                "ok", descriptor(), message(serializer), ConsumerConfiguration.builder().name("web").build());

        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway).respondBatchedAndForget(
                eq("ok"), eq("benchmark-app"), eq(7),
                any(DefaultResultGateway.ResultPreparationErrorHandler.class));
        verify(resultGateway, never()).respondBatched(
                eq("ok"), eq("benchmark-app"), eq(7),
                any(DefaultResultGateway.ResultPreparationErrorHandler.class));
        tracking.close();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void onlyRealPublicationsReachTheShutdownObserver(boolean drainEnabled, boolean awaitResults) {
        var serializer = new JacksonSerializer();
        var resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        var failure = new IllegalStateException("publication failed");
        var delivered = CompletableFuture.<Void>completedFuture(null);
        var publication = CompletableFuture.<Void>failedFuture(failure);
        when(resultGateway.respond("ok", "benchmark-app", 7)).thenReturn(delivered).thenReturn(publication);
        try (var tracking = tracking(resultGateway, serializer)) {
            if (drainEnabled) {
                tracking.withShutdownCoordinator(new ShutdownCoordinator(Duration.ofSeconds(10)));
            }
            var config = ConsumerConfiguration.builder().name("web").awaitAsyncResults(awaitResults).build();
            var observed = new ArrayList<CompletableFuture<?>>();
            var event = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
            var completion = AsyncCompletionScope.observe(observed::add, () -> {
                tracking.report(null, descriptor(), event, config);
                tracking.report("ok", descriptor(), message(serializer), config);
                return tracking.report("ok", descriptor(), message(serializer), config);
            });
            assertEquals(drainEnabled ? List.of(delivered, publication) : List.of(), observed);
            if (awaitResults) {
                assertSame(publication, completion);
                assertSame(failure, assertThrows(CompletionException.class, publication::join).getCause());
            } else {
                assertNull(completion.toCompletableFuture().join());
            }
        }
    }

    @Test
    void defaultResultGatewayPublicationCompletionIsPreservedWhenResultsAreAwaited() {
        JacksonSerializer serializer = new JacksonSerializer();
        DefaultResultGateway resultGateway = mock(DefaultResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        CompletableFuture<Void> publication = new CompletableFuture<>();
        when(resultGateway.respondBatched(
                eq("ok"), eq("benchmark-app"), eq(7),
                any(DefaultResultGateway.ResultPreparationErrorHandler.class))).thenReturn(publication);
        TestTracking tracking = tracking(resultGateway, serializer);

        CompletionStage<Void> completion = tracking.report(
                "ok", descriptor(), message(serializer),
                ConsumerConfiguration.builder().name("web").awaitAsyncResults(true).build());

        assertFalse(completion.toCompletableFuture().isDone());
        publication.complete(null);
        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway, never()).respondBatchedAndForget(
                eq("ok"), eq("benchmark-app"), eq(7),
                any(DefaultResultGateway.ResultPreparationErrorHandler.class));
        tracking.close();
    }

    @Test
    void asyncResultsAreNotAwaitedByDefault() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();

        CompletionStage<Void> completion = tracking.report(
                handlerResult, descriptor(), message(serializer), ConsumerConfiguration.builder().name("web").build());

        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);

        handlerResult.complete("ok");

        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
    }

    @Test
    void closeWaitsForOutstandingAsyncResults() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();
        tracking.report(
                handlerResult, descriptor(), message(serializer), ConsumerConfiguration.builder().name("web").build());

        try (var close = new TestTask(tracking::close, () -> handlerResult.complete("ok"))) {
            close.awaitBlockedIn(ClientUtils.class, "waitForResults", Duration.ofSeconds(1));
            handlerResult.complete("ok");
            close.awaitCompletion(Duration.ofSeconds(1));
        }
        verify(resultGateway).respond("ok", "benchmark-app", 7);
    }

    @Test
    void concurrentExternalCloseStillWaitsForOutstandingResults() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();
        tracking.report(handlerResult, descriptor(), message(serializer),
                ConsumerConfiguration.builder().name("web").build());
        try (var first = new TestTask(tracking::close, () -> handlerResult.complete("ok"))) {
            first.awaitBlockedIn(ClientUtils.class, "waitForResults", Duration.ofSeconds(5));
            try (var second = new TestTask(tracking::close, () -> handlerResult.complete("ok"))) {
                second.awaitBlockedIn(DefaultTracking.class, "close", Duration.ofSeconds(5));
                handlerResult.complete("ok");
                first.awaitCompletion(Duration.ofSeconds(5));
                second.awaitCompletion(Duration.ofSeconds(5));
            }
        }
        verify(resultGateway).respond("ok", "benchmark-app", 7);
    }

    @Test
    void failureCallbackDoesNotJoinExternalShutdownWaitingForAnotherResult() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        when(resultGateway.respond(any(), eq("benchmark-app"), eq(7)))
                .thenReturn(CompletableFuture.completedFuture(null));
        TestTracking tracking = tracking(resultGateway, serializer);
        CountDownLatch releaseShutdownWait = new CountDownLatch(1);
        CompletableFuture<String> failing = new CompletableFuture<>();
        CompletableFuture<String> pending = new CompletableFuture<>() {
            @Override public String get(long timeout, TimeUnit unit)
                    throws InterruptedException, java.util.concurrent.ExecutionException,
                           java.util.concurrent.TimeoutException {
                // Gate entry to the normal wait so a broken callback cannot pass merely when the grace expires.
                releaseShutdownWait.await();
                return super.get(timeout, unit);
            }
        };
        var config = ConsumerConfiguration.builder().name("web").build();
        tracking.report(failing, descriptor(), message(serializer), config);
        tracking.report(pending, descriptor(), message(serializer), config);
        try (var closer = new TestTask(tracking::close, () -> {
            failing.completeExceptionally(new IllegalStateException("test cleanup"));
            pending.complete("ok");
            releaseShutdownWait.countDown();
        })) {
            closer.awaitBlockedIn(ClientUtils.class, "waitForResults", Duration.ofSeconds(5));
            try (var callback = new TestTask(
                    () -> failing.completeExceptionally(new IllegalStateException("handler failed")),
                    () -> {
                        pending.complete("ok");
                        releaseShutdownWait.countDown();
                    })) {
                callback.awaitCompletion(Duration.ofSeconds(5));
                assertEquals(1L, releaseShutdownWait.getCount());
            }
            closer.awaitCompletion(Duration.ofSeconds(5));
        }
        verify(resultGateway).respond("ok", "benchmark-app", 7);
    }

    @Test
    void asyncResultsCanBeAwaitedBeforeBatchCompletion() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(MessageType.EVENT, resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();

        CompletionStage<Void> completion = tracking.report(
                handlerResult,
                descriptor(),
                message(serializer),
                ConsumerConfiguration.builder().name("web").awaitAsyncResults(true).build());

        assertFalse(completion.toCompletableFuture().isDone());
        handlerResult.complete("ok");
        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
    }

    @Test
    void batchCompletionWaitsForAsyncResultsWhenConfigured() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();

        try (var batchCompletion = new TestTask(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(handlerResult)),
                ConsumerConfiguration.builder().name("web").awaitAsyncResults(true).build(),
                true), () -> handlerResult.complete("ok"))) {
            batchCompletion.awaitBlockedIn(DefaultTracking.class, "awaitAsyncResultCompletions", Duration.ofSeconds(1));
            verify(resultGateway, never()).respond("ok", "benchmark-app", 7);
            handlerResult.complete("ok");
            batchCompletion.awaitCompletion(Duration.ofSeconds(1));
        } finally {
            tracking.close();
        }
        verify(resultGateway).respond("ok", "benchmark-app", 7);
    }

    @Test
    void batchCompletionDoesNotWaitForAsyncResultsByDefault() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<String> handlerResult = new CompletableFuture<>();

        tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(handlerResult)),
                ConsumerConfiguration.builder().name("web").build(),
                true);

        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);

        handlerResult.complete("ok");

        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
    }

    @Test
    void asyncHandlingModeOffloadsSynchronousHandlerAndPropagatesContext() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        ConsumerConfiguration config = asyncConfig(true);
        Fluxzero fluxzero = mockFluxzero(config, MessageType.WEBREQUEST);
        Thread trackerThread = Thread.currentThread();
        AtomicReference<Thread> handlerThread = new AtomicReference<>();
        AtomicReference<Boolean> trackerVisible = new AtomicReference<>();
        AtomicReference<Boolean> fluxzeroVisible = new AtomicReference<>();
        AtomicReference<Boolean> messageVisible = new AtomicReference<>();

        try {
            fluxzero.execute(fc -> {
                Tracker.current.set(new Tracker("tracker-id", MessageType.WEBREQUEST, null, config, null));
                try {
                    tracking.handleBatch(
                            List.of(message(serializer)),
                            List.of(handler(() -> {
                                handlerThread.set(Thread.currentThread());
                                trackerVisible.set(Tracker.current().map(Tracker::getTrackerId)
                                                           .filter("tracker-id"::equals).isPresent());
                                fluxzeroVisible.set(Fluxzero.getOptionally().orElse(null) == fluxzero);
                                messageVisible.set(DeserializingMessage.getOptionally().isPresent());
                            })),
                            config,
                            true);
                } finally {
                    Tracker.current.remove();
                }
            });
        } finally {
            tracking.close();
        }

        assertNotEquals(trackerThread, handlerThread.get());
        assertTrue(trackerVisible.get());
        assertTrue(fluxzeroVisible.get());
        assertTrue(messageVisible.get());
    }

    @Test
    void asyncHandlingModeDoesNotWaitWhenCompletionPoliciesAreDisabled() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseHandler = new CompletableFuture<>();
        CountDownLatch handlerStarted = new CountDownLatch(1);

        try {
            tracking.handleBatch(
                    List.of(message(serializer)),
                    List.of(handler(() -> {
                        handlerStarted.countDown();
                        releaseHandler.join();
                    })),
                    ConsumerConfiguration.builder()
                            .name("web")
                            .handlingMode(ConsumerHandlingMode.ASYNC)
                            .awaitOutgoingWrites(false)
                            .build(),
                    true);

            assertTrue(handlerStarted.await(1, TimeUnit.SECONDS));
            assertFalse(releaseHandler.isDone());
        } finally {
            releaseHandler.complete(null);
            tracking.close();
        }
    }

    @Test
    void asyncHandlingModeWaitsWhenAwaitAsyncResultsIsEnabled() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseHandler = new CompletableFuture<>();
        CountDownLatch handlerStarted = new CountDownLatch(1);

        try (var batchCompletion = new TestTask(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> {
                    handlerStarted.countDown();
                    releaseHandler.join();
                })),
                asyncConfig(true),
                true), () -> releaseHandler.complete(null))) {
            assertTrue(handlerStarted.await(1, TimeUnit.SECONDS));
            batchCompletion.awaitBlockedIn(DefaultTracking.class, "awaitAsyncResultCompletions", Duration.ofSeconds(1));

            releaseHandler.complete(null);

            batchCompletion.awaitCompletion(Duration.ofSeconds(1));
        } finally {
            releaseHandler.complete(null);
            tracking.close();
        }
    }

    @Test
    @Timeout(5)
    void asyncInvokerRegistersBatchLifecycleBeforeWorkerHandoff() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> batchClosed = new CompletableFuture<>();
        AtomicBoolean preparationCleaned = new AtomicBoolean();
        AtomicReference<Thread> preparationThread = new AtomicReference<>();
        AtomicReference<Thread> invocationThread = new AtomicReference<>();
        Thread dispatcherThread = Thread.currentThread();
        HandlerInvoker invoker = new HandlerInvoker.DelegatingHandlerInvoker(HandlerInvoker.noOp()) {
            @Override
            public Registration prepareAsyncInvocation() {
                preparationThread.set(Thread.currentThread());
                DeserializingMessage.whenBatchCompletes(error -> {
                    if (error == null) {
                        batchClosed.complete(null);
                    } else {
                        batchClosed.completeExceptionally(error);
                    }
                });
                return () -> preparationCleaned.set(true);
            }

            @Override
            public Object invoke(java.util.function.BiFunction<Object, Object, Object> resultCombiner) {
                invocationThread.set(Thread.currentThread());
                return batchClosed.join();
            }
        };

        try {
            tracking.handleBatch(
                    List.of(message(serializer)),
                    List.of(handlerInvoker(invoker)),
                    asyncConfig(true),
                    false);
        } finally {
            tracking.close();
        }

        assertTrue(batchClosed.isDone());
        assertTrue(preparationCleaned.get());
        assertEquals(dispatcherThread, preparationThread.get());
        assertNotEquals(dispatcherThread, invocationThread.get());
    }

    @Test
    @Timeout(5)
    void preparedAsyncInvokerDoesNotImplyResultPublicationWaiting() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> invocationStarted = new CompletableFuture<>();
        CompletableFuture<Void> publication = new CompletableFuture<>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        HandlerInvoker invoker = new HandlerInvoker.DelegatingHandlerInvoker(HandlerInvoker.noOp()) {
            @Override
            public Registration prepareAsyncInvocation() {
                return Registration.noOp();
            }

            @Override
            public Object invoke(java.util.function.BiFunction<Object, Object, Object> resultCombiner) {
                Invocation.awaitBeforeResultPublication(publication);
                invocationStarted.complete(null);
                return null;
            }
        };

        try {
            CompletableFuture<Void> processing = CompletableFuture.runAsync(() -> tracking.handleBatch(
                    List.of(message(serializer)), List.of(handlerInvoker(invoker)), asyncConfig(true), false), executor);

            invocationStarted.get(1, TimeUnit.SECONDS);
            processing.get(1, TimeUnit.SECONDS);
            assertFalse(publication.isDone());
        } finally {
            publication.complete(null);
            executor.shutdownNow();
            tracking.close();
        }
    }

    @Test
    void failedAsyncWorkerHandoffCancelsPreparedLifecycle() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        AtomicBoolean cancelled = new AtomicBoolean();
        HandlerInvoker invoker = new HandlerInvoker.DelegatingHandlerInvoker(HandlerInvoker.noOp()) {
            @Override
            public Registration prepareAsyncInvocation() {
                return () -> cancelled.set(true);
            }

            @Override
            public Object invoke(java.util.function.BiFunction<Object, Object, Object> resultCombiner) {
                return delegate.invoke(resultCombiner);
            }
        };
        tracking.close();

        assertThrows(RuntimeException.class, () -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handlerInvoker(invoker)),
                asyncConfig(true),
                false));

        assertTrue(cancelled.get());
    }

    @Test
    void asyncHandlingQueuesMessagesWithTheSameSegment() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseFirst = new CompletableFuture<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        List<String> order = new CopyOnWriteArrayList<>();

        try {
            tracking.handleBatch(
                    List.of(message(serializer, "first", 42), message(serializer, "second", 42)),
                    List.of(handler(message -> {
                        order.add(message.getMessageId() + "-start");
                        if (message.getMessageId().equals("first")) {
                            firstStarted.countDown();
                            releaseFirst.join();
                            order.add("first-end");
                        } else {
                            secondStarted.countDown();
                        }
                    })),
                    asyncConfig(false).toBuilder().awaitOutgoingWrites(false).build(),
                    true);

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS));
            assertFalse(secondStarted.await(100, TimeUnit.MILLISECONDS));

            releaseFirst.complete(null);

            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
            assertEquals(List.of("first-start", "first-end", "second-start"), order);
        } finally {
            releaseFirst.complete(null);
            tracking.close();
        }
    }

    @Test
    void asyncHandlingLetsDifferentOrMissingSegmentsRunInParallel() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseFirst = new CompletableFuture<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch otherMessagesStarted = new CountDownLatch(2);

        try {
            tracking.handleBatch(
                    List.of(message(serializer, "first", 42),
                            message(serializer, "different-segment", 43),
                            message(serializer, "no-segment", null)),
                    List.of(handler(message -> {
                        if (message.getMessageId().equals("first")) {
                            firstStarted.countDown();
                            releaseFirst.join();
                        } else {
                            otherMessagesStarted.countDown();
                        }
                    })),
                    asyncConfig(false).toBuilder().awaitOutgoingWrites(false).build(),
                    true);

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS));
            assertTrue(otherMessagesStarted.await(1, TimeUnit.SECONDS));
        } finally {
            releaseFirst.complete(null);
            tracking.close();
        }
    }

    @Test
    void asyncHandlingKeepsHandlersForOneMessageParallel() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseFirst = new CompletableFuture<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);

        try {
            tracking.handleBatch(
                    List.of(message(serializer, "message", 42)),
                    List.of(handler(message -> {
                                firstStarted.countDown();
                                releaseFirst.join();
                            }),
                            handler(message -> secondStarted.countDown())),
                    asyncConfig(false).toBuilder().awaitOutgoingWrites(false).build(),
                    true);

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS));
            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
        } finally {
            releaseFirst.complete(null);
            tracking.close();
        }
    }

    @Test
    void sameSegmentWaitsForAsynchronousHandlerResult() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> firstResult = new CompletableFuture<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);

        Handler<DeserializingMessage> handler = new Handler<>() {
            @Override
            public Class<?> getTargetClass() {
                return DefaultTrackingAsyncResultTest.class;
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.of(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return HandlerInvoker.call(() -> {
                    if (message.getMessageId().equals("first")) {
                        firstStarted.countDown();
                        return firstResult;
                    }
                    secondStarted.countDown();
                    return null;
                });
            }
        };

        try {
            tracking.handleBatch(
                    List.of(message(serializer, "first", 42), message(serializer, "second", 42)),
                    List.of(handler), asyncConfig(false).toBuilder().awaitOutgoingWrites(false).build(), true);

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS));
            assertFalse(secondStarted.await(100, TimeUnit.MILLISECONDS));

            firstResult.complete(null);

            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
        } finally {
            firstResult.complete(null);
            tracking.close();
        }
    }

    @Test
    void handlerOwnedOrderingBypassesCoarseBatchSegments() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> firstResult = new CompletableFuture<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);

        Handler<DeserializingMessage> handler = new Handler<>() {
            @Override
            public Class<?> getTargetClass() {
                return DefaultTrackingAsyncResultTest.class;
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.of(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return new HandlerInvoker.DelegatingHandlerInvoker(
                        HandlerInvoker.call(() -> {
                            if (message.getMessageId().equals("first")) {
                                firstStarted.countDown();
                                return firstResult;
                            }
                            secondStarted.countDown();
                            return null;
                        })) {
                    @Override
                    public boolean requiresBatchSegmentOrder() {
                        return false;
                    }

                    @Override
                    public Object invoke(
                            java.util.function.BiFunction<Object, Object, Object> resultCombiner) {
                        return delegate.invoke(resultCombiner);
                    }
                };
            }
        };

        try {
            tracking.handleBatch(
                    List.of(message(serializer, "first", 42), message(serializer, "second", 42)),
                    List.of(handler), asyncConfig(false).toBuilder().awaitOutgoingWrites(false).build(), true);

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS));
            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
            assertFalse(firstResult.isDone());
        } finally {
            firstResult.complete(null);
            tracking.close();
        }
    }

    @Test
    void asyncHandlingModePropagatesAdhocDispatchInterceptors() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        AtomicReference<Boolean> adhocInterceptorVisible = new AtomicReference<>();
        DispatchInterceptor interceptor = DispatchInterceptor.noOp;

        try {
            AdhocDispatchInterceptor.runWithAdhocInterceptor(
                    () -> tracking.handleBatch(
                            List.of(message(serializer)),
                            List.of(handler(() -> adhocInterceptorVisible.set(
                                    AdhocDispatchInterceptor.getAdhocInterceptor(MessageType.EVENT).isPresent()))),
                            asyncConfig(true),
                            true),
                    interceptor,
                    MessageType.EVENT);
        } finally {
            tracking.close();
        }

        assertTrue(adhocInterceptorVisible.get());
    }

    @Test
    void awaitedAsyncHandlingModeWaitsForSendAndForgetFutures() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> sendCompletion = new CompletableFuture<>();
        CountDownLatch handlerRan = new CountDownLatch(1);

        try (var batchCompletion = new TestTask(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> {
                    AsyncCompletionScope.register(sendCompletion);
                    handlerRan.countDown();
                })),
                asyncConfig(true),
                true), () -> sendCompletion.complete(null))) {
            assertTrue(handlerRan.await(1, TimeUnit.SECONDS));
            batchCompletion.awaitBlockedIn(AsyncCompletionScope.class, "await", Duration.ofSeconds(1));

            sendCompletion.complete(null);

            batchCompletion.awaitCompletion(Duration.ofSeconds(1));
        } finally {
            sendCompletion.complete(null);
            tracking.close();
        }
    }

    @Test
    void asyncInvocationWaitsForLatePublicationWithoutAwaitingReturnedResult() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> releaseInvocation = new CompletableFuture<>();
        CompletableFuture<Void> publication = new CompletableFuture<>();
        CompletableFuture<String> result = new CompletableFuture<>();
        CountDownLatch invocationStarted = new CountDownLatch(1);
        CountDownLatch published = new CountDownLatch(1);
        Handler<DeserializingMessage> handler = handlerInvoker(HandlerInvoker.call(() -> {
            invocationStarted.countDown();
            releaseInvocation.join();
            AsyncCompletionScope.register(publication);
            published.countDown();
            return result;
        }));

        try (var batch = new TestTask(() -> tracking.handleBatch(
                List.of(message(serializer)), List.of(handler), asyncConfig(false), true), () -> {
            releaseInvocation.complete(null);
            publication.complete(null);
            result.complete("done");
        })) {
            assertTrue(invocationStarted.await(1, TimeUnit.SECONDS));
            batch.awaitBlockedIn(AsyncCompletionScope.class, "await", Duration.ofSeconds(1));
            releaseInvocation.complete(null);
            assertTrue(published.await(1, TimeUnit.SECONDS));
            batch.awaitBlockedIn(AsyncCompletionScope.class, "await", Duration.ofSeconds(1));
            publication.complete(null);
            batch.awaitCompletion(Duration.ofSeconds(1));
            assertFalse(result.isDone(), "The returned request result is still explicitly unawaited");
        } finally {
            result.complete("done");
            tracking.close();
        }
    }

    @Test
    void incompleteStreamAndSameSegmentFollowerAllowLaterBatchToArrive() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        TestTracking tracking = tracking(MessageType.EVENT, resultGateway, serializer);
        SerializedMessage firstChunk = new SerializedMessage(new Data<>(new byte[0], byte[].class.getName(), 0, null),
                Metadata.of(HasMetadata.FIRST_CHUNK, "true", HasMetadata.FINAL_CHUNK, "false",
                            HasMetadata.CHUNK_INDEX, "0"), "stream", System.currentTimeMillis());
        firstChunk.setSegment(42);
        ChunkedDeserializingMessage streaming =
                new ChunkedDeserializingMessage(firstChunk, MessageType.EVENT, null, serializer);
        CountDownLatch streamStarted = new CountDownLatch(1);
        CountDownLatch followerStarted = new CountDownLatch(1);
        try (var batch = new TestTask(() -> tracking.handleBatch(
                List.of(streaming, message(serializer, "follower", 42)),
                List.of(handler(message -> {
                    if (message == streaming) {
                        streamStarted.countDown();
                        streaming.completion().join();
                    } else {
                        followerStarted.countDown();
                    }
                })), asyncConfig(false), false), () -> streaming.fail(new IllegalStateException("test cleanup")))) {
            assertTrue(streamStarted.await(1, TimeUnit.SECONDS));
            batch.awaitCompletion(Duration.ofSeconds(1));
            assertFalse(streaming.completion().isDone());
            assertEquals(1L, followerStarted.getCount());
            SerializedMessage finalChunk = new SerializedMessage(firstChunk.getData(),
                    Metadata.of(HasMetadata.FIRST_CHUNK, "false", HasMetadata.FINAL_CHUNK, "true",
                                HasMetadata.CHUNK_INDEX, "1"), firstChunk.getMessageId(), firstChunk.getTimestamp());
            streaming.appendObservedContinuation(finalChunk);
            assertTrue(followerStarted.await(1, TimeUnit.SECONDS));
        } finally {
            streaming.fail(new IllegalStateException("test cleanup"));
            tracking.close();
        }
    }

    @Test
    void deliveryFailurePreventsPartialBatchCommitAfterHandlerAbort() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        TestTracking tracking = tracking(resultGateway, serializer);
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("events")
                .errorHandler((error, description, retry) -> { throw new BatchProcessingException(2L); })
                .build();
        try {
            CompletionException failure = assertThrows(CompletionException.class, () -> tracking.handleBatch(
                    List.of(message(serializer, "first", 1), message(serializer, "second", 1)),
                    List.of(handler(message -> {
                        if (message.getMessageId().equals("first")) {
                            AsyncCompletionScope.register(CompletableFuture.failedFuture(
                                    new IllegalStateException("append failed")));
                        } else {
                            throw new BatchProcessingException(2L);
                        }
                    })), config, false));
            assertInstanceOf(BatchProcessingException.class, failure.getSuppressed()[0]);
            assertInstanceOf(IllegalStateException.class, failure.getCause().getCause());
        } finally {
            tracking.close();
        }
    }

    @Test
    void batchCompletionWaitsForSendAndForgetFuturesByDefault() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> sendCompletion = new CompletableFuture<>();

        try (var batchCompletion = new TestTask(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> AsyncCompletionScope.register(sendCompletion))),
                ConsumerConfiguration.builder().name("web").build(),
                false), () -> sendCompletion.complete(null))) {
            batchCompletion.awaitBlockedIn(AsyncCompletionScope.class, "await", Duration.ofSeconds(1));
            sendCompletion.complete(null);
            batchCompletion.awaitCompletion(Duration.ofSeconds(1));
        } finally {
            tracking.close();
        }
    }

    @Test
    void batchCompletionDoesNotWaitForSendAndForgetFuturesWhenDisabled() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> sendCompletion = new CompletableFuture<>();

        CompletableFuture<Void> batchCompletion = runIsolatedBatch(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> AsyncCompletionScope.register(sendCompletion))),
                ConsumerConfiguration.builder()
                        .name("web")
                        .awaitOutgoingWrites(false)
                        .build(),
                false));

        assertDoesNotThrow(() -> batchCompletion.get(1, TimeUnit.SECONDS));
        assertFalse(sendCompletion.isDone());
        tracking.close();
    }

    @Test
    void batchCompletionFailsWhenSendAndForgetFutureFails() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);

        CompletionException error = assertThrows(CompletionException.class, () -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> AsyncCompletionScope.register(
                        CompletableFuture.failedFuture(new IllegalStateException("append failed"))))),
                ConsumerConfiguration.builder().name("web").build(),
                false));

        assertInstanceOf(IllegalStateException.class, error.getCause());
        tracking.close();
    }

    @Test
    void trackingConsumerLetsErrorHandlerHandleSendAndForgetFutureFailures() throws Exception {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(MessageType.EVENT, resultGateway, serializer);
        AtomicReference<Throwable> handledError = new AtomicReference<>();
        CountDownLatch handlerRan = new CountDownLatch(1);
        CompletableFuture<Void> sendCompletion = new CompletableFuture<>();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("web")
                .errorHandler((error, message, retry) -> {
                    handledError.set(error);
                    return error;
                })
                .build();
        java.util.function.Consumer<List<SerializedMessage>> consumer = tracking.consumer(
                config,
                List.of(handler(() -> {
                    AsyncCompletionScope.register(sendCompletion);
                    handlerRan.countDown();
                })));
        Fluxzero fluxzero = mockFluxzero(config, MessageType.EVENT);

        try {
            CompletableFuture<Void> processing = runIsolatedBatch(() -> {
                Tracker.current.set(new Tracker("tracker-id", MessageType.EVENT, null, config, null));
                try {
                    fluxzero.execute(fc -> consumer.accept(List.of(new Message("event").serialize(serializer))));
                } finally {
                    Tracker.current.remove();
                }
            });

            assertTrue(handlerRan.await(1, TimeUnit.SECONDS));
            sendCompletion.completeExceptionally(new IllegalStateException("append failed"));

            assertDoesNotThrow(() -> processing.get(1, TimeUnit.SECONDS));
        } finally {
            tracking.close();
        }

        assertInstanceOf(CompletionException.class, handledError.get());
        assertInstanceOf(IllegalStateException.class, handledError.get().getCause());
    }

    @Test
    void resultIsDelayedUntilPostHandlerCompletionSucceeds() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        DeserializingMessage message = message(serializer);
        CompletableFuture<Void> postHandlerCompletion = new CompletableFuture<>();
        Invocation.awaitBeforeResultPublication(message, postHandlerCompletion);

        CompletionStage<Void> completion = tracking.report(
                "ok", descriptor(), message, ConsumerConfiguration.builder().name("web").build());

        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);

        postHandlerCompletion.complete(null);

        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
    }

    @Test
    void awaitedResultWaitsForPostHandlerCompletion() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        DeserializingMessage message = message(serializer);
        CompletableFuture<Void> postHandlerCompletion = new CompletableFuture<>();
        Invocation.awaitBeforeResultPublication(message, postHandlerCompletion);

        CompletionStage<Void> completion = tracking.report(
                "ok", descriptor(), message,
                ConsumerConfiguration.builder().name("web").awaitAsyncResults(true).build());

        assertFalse(completion.toCompletableFuture().isDone());
        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);

        postHandlerCompletion.complete(null);

        assertTrue(completion.toCompletableFuture().isDone());
        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
    }

    @Test
    void postHandlerCompletionFailurePublishesFailureResult() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        DeserializingMessage message = message(serializer);
        CompletableFuture<Void> postHandlerCompletion = new CompletableFuture<>();
        Invocation.awaitBeforeResultPublication(message, postHandlerCompletion);

        tracking.report("ok", descriptor(), message, ConsumerConfiguration.builder().name("web").build());

        postHandlerCompletion.completeExceptionally(new IllegalStateException("commit failed"));

        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);
        ArgumentCaptor<Object> response = ArgumentCaptor.forClass(Object.class);
        verify(resultGateway).respond(response.capture(), eq("benchmark-app"), eq(7));
        assertInstanceOf(TechnicalException.class, response.getValue());
        tracking.close();
    }


    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void foreignHandlerResultRegistrationSettlesAfterItsSingleReply(boolean awaitResults, boolean callbackFirst)
            throws Exception {
        var registrationFailure = new IllegalArgumentException("callback registration failed");
        var staleInputWaits = new AtomicInteger();
        var input = new CompletableFuture<String>() {
            @Override
            public CompletableFuture<String> whenComplete(
                    java.util.function.BiConsumer<? super String, ? super Throwable> callback) {
                super.whenComplete(callback);
                if (callbackFirst) { complete("ok"); }
                throw registrationFailure;
            }

            @Override
            public String get(long timeout, TimeUnit unit) {
                staleInputWaits.incrementAndGet();
                throw new AssertionError("Close waited on an input whose outcome was already selected");
            }
        };
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var reply = new CompletableFuture<Void>();
        when(gateway.respond(any(), any(), any())).thenReturn(reply);
        var serializer = new JacksonSerializer();
        var shutdown = new ShutdownCoordinator(Duration.ofSeconds(10));
        try (var tracking = tracking(gateway, serializer)) {
            tracking.withShutdownCoordinator(shutdown);
            shutdown.configure(tracking::close, () -> {}, () -> {});
            var stops = new AtomicInteger();
            tracking.boundTracker = () -> {
                stops.incrementAndGet();
                tracking.close();
            };
            var message = message(serializer);
            message.getSerializedObject().setIndex(42L);
            try {
                var reported = shutdown.handleLocal(() -> tracking.report(input, descriptor(), message,
                        ConsumerConfiguration.builder().name("web").awaitAsyncResults(awaitResults).build()),
                        ignored -> null).toCompletableFuture();
                var stopping = shutdown.shutdown().toCompletableFuture();
                assertEquals(!awaitResults && !callbackFirst ? 1 : 0, stops.get());
                assertFalse(stopping.isDone());
                assertEquals(!awaitResults, reported.isDone());
                reply.complete(null);
                if (awaitResults && !callbackFirst) {
                    var stopped = assertInstanceOf(BatchProcessingException.class,
                            assertThrows(CompletionException.class, reported::join).getCause());
                    assertEquals(42L, stopped.getMessageIndex());
                    assertSame(registrationFailure, stopped.getCause());
                } else {
                    reported.join();
                }
                assertEquals(callbackFirst ? ShutdownOutcome.Result.COMPLETED : ShutdownOutcome.Result.FAILED,
                             stopping.get(5, TimeUnit.SECONDS).result());
                input.complete("late");
                var published = ArgumentCaptor.forClass(Object.class);
                verify(gateway).respond(published.capture(), eq("benchmark-app"), eq(7));
                if (callbackFirst) { assertEquals("ok", published.getValue()); }
                else {
                    var error = assertInstanceOf(TechnicalException.class, published.getValue());
                    assertSame(registrationFailure, error.getCause());
                }
                assertEquals(!awaitResults && !callbackFirst ? 1 : 0, stops.get());
                assertEquals(0, staleInputWaits.get());
                assertEquals(0, shutdown.status().pendingActivities());
            } finally {
                reply.complete(null);
                input.complete("late");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void foreignPublicationRegistrationFailureSettlesExactlyOnce(boolean completedInput, boolean invokesFirst)
            throws Exception {
        var serializer = new JacksonSerializer();
        var publication = new CompletableFuture<Void>() {
            @Override
            public CompletableFuture<Void> whenComplete(java.util.function.BiConsumer<? super Void, ? super Throwable> action) {
                if (invokesFirst) { action.accept(null, null); }
                throw new IllegalArgumentException("callback registration failed");
            }
            @Override
            public CompletableFuture<Void> toCompletableFuture() { throw new UnsupportedOperationException(); }
        };
        var tracking = new TestTracking(MessageType.WEBREQUEST, mock(ResultGateway.class), serializer) {
            @Override
            protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor handler,
                                                         DeserializingMessage message, ConsumerConfiguration config) {
                return result instanceof CompletionStage<?> ? super.reportResult(result, handler, message, config)
                        : publication;
            }
        };
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        shutdown.configure(tracking::close, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var anchor = new CompletableFuture<Void>();
        var result = new CompletableFuture<String>();
        if (completedInput) { result.complete("ok"); }
        try {
            shutdown.handleLocal(() -> {
                AsyncCompletionScope.register(anchor);
                tracking.handleBatch(List.of(message(serializer)), List.of(handler(result)),
                                     ConsumerConfiguration.builder().name("custom").awaitAsyncResults(false).build(), true);
                return null;
            }, ignored -> null);
            var stopping = shutdown.shutdown().toCompletableFuture();
            result.complete("ok");
            anchor.complete(null);
            assertEquals(invokesFirst ? io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED
                                       : io.fluxzero.sdk.configuration.ShutdownOutcome.Result.FAILED,
                         stopping.get(5, TimeUnit.SECONDS).result());
            assertEquals(0, shutdown.status().pendingActivities());
        } finally {
            anchor.complete(null);
            result.complete("ok");
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void nestedCustomPublicationRetainsAcceptedWork(boolean completedInput, boolean fails) throws Exception {
        var serializer = new JacksonSerializer();
        var publication = new CompletableFuture<Void>();
        var tracking = new TestTracking(MessageType.WEBREQUEST, mock(ResultGateway.class), serializer) {
            @Override
            protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor handler,
                                                         DeserializingMessage message, ConsumerConfiguration config) {
                return result instanceof CompletionStage<?> ? super.reportResult(result, handler, message, config)
                        : publication;
            }
        };
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        shutdown.configure(tracking::close, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var result = new CompletableFuture<String>();
        if (completedInput) { result.complete("ok"); }
        try {
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message(serializer)), List.of(handler(result)),
                                     ConsumerConfiguration.builder().name("custom").awaitAsyncResults(false).build(), true);
                return null;
            }, ignored -> null);
            var stopping = shutdown.shutdown().toCompletableFuture();
            result.complete("ok");
            assertFalse(stopping.isDone());
            if (fails) { publication.completeExceptionally(new IllegalStateException("publication")); }
            else { publication.complete(null); }
            assertEquals(fails ? io.fluxzero.sdk.configuration.ShutdownOutcome.Result.FAILED
                                 : io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED,
                         stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            result.complete("ok");
            publication.complete(null);
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pendingEventResultWithoutReplySettlesItsAcceptedWork(boolean budget) throws Exception {
        assertPendingEventResultSettles(budget, false);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void awaitedEventResultWithoutReplySettlesItsAcceptedWork(boolean budget) throws Exception {
        assertPendingEventResultSettles(budget, true);
    }

    private void assertPendingEventResultSettles(boolean budget, boolean awaitAsyncResults) throws Exception {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        var tracking = tracking(MessageType.EVENT, gateway, serializer);
        var shutdown = new ShutdownCoordinator(Duration.ofSeconds(10));
        var cleanups = new AtomicInteger();
        shutdown.configure(() -> { cleanups.incrementAndGet(); tracking.close(); }, () -> {}, () -> {});
        if (budget) { tracking.withShutdownCoordinator(shutdown); }
        var pending = new CompletableFuture<String>();
        var event = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
        var config = ConsumerConfiguration.builder().name("event").awaitAsyncResults(awaitAsyncResults).build();
        try {
            CompletionStage<Void> reported = budget
                    ? shutdown.handleLocal(() -> tracking.report(pending, descriptor(), event, config), ignored -> null)
                    : tracking.report(pending, descriptor(), event, config);
            assertEquals(!awaitAsyncResults, reported.toCompletableFuture().isDone());
            var stopping = budget ? shutdown.shutdown().toCompletableFuture() : null;
            if (budget) {
                assertEquals(1, shutdown.status().pendingActivities());
                assertFalse(stopping.isDone());
                assertEquals(0, cleanups.get());
            }
            assertTrue(pending.complete("done"));
            assertFalse(pending.complete("duplicate"));
            assertNull(reported.toCompletableFuture().get(5, TimeUnit.SECONDS));
            if (budget) {
                assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
                assertEquals(0, shutdown.status().pendingActivities());
                assertEquals(1, cleanups.get());
            }
            org.mockito.Mockito.verifyNoInteractions(gateway);
        } finally {
            pending.complete("done");
            if (budget) { shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS); }
            else { tracking.close(); }
        }
    }

    @Test
    void failingEventSettlementDoesNotAlterTheOriginalFailure() {
        var serializer = new JacksonSerializer();
        var tracking = tracking(MessageType.EVENT, mock(ResultGateway.class), serializer);
        var pending = new CompletableFuture<String>();
        var handler = descriptor();
        var originalFailure = new IllegalArgumentException("handler failed");
        var descriptorFailure = new IllegalStateException("descriptor failed");
        when(handler.getMethod()).thenThrow(descriptorFailure);
        var event = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
        try {
            tracking.report(pending, handler, event,
                    ConsumerConfiguration.builder().name("event").awaitAsyncResults(true).build());
            assertTrue(pending.completeExceptionally(originalFailure));
            assertSame(originalFailure, assertThrows(CompletionException.class, pending::join).getCause());
            assertEquals(0, originalFailure.getSuppressed().length);
        } finally {
            pending.completeExceptionally(originalFailure);
            tracking.close();
        }
    }

    @Test
    void eventResultSettlementRestoresCapturedContextAfterReportingOverride() {
        var serializer = new JacksonSerializer();
        var context = ThreadLocalContext.<String>create();
        var settledContext = new AtomicReference<String>();
        var settledFailure = new AtomicReference<Throwable>();
        var reservations = new AtomicInteger();
        var settlements = new AtomicInteger();
        var observations = new AtomicInteger();
        var observer = new AsyncCompletionScope.CompletionObserver() {
            @Override
            public void accept(CompletableFuture<?> future) {
                observations.incrementAndGet();
            }

            @Override
            public AsyncCompletionScope.Completion reserveCompletion() {
                reservations.incrementAndGet();
                return failure -> {
                    settledContext.set(context.get());
                    settledFailure.set(failure);
                    settlements.incrementAndGet();
                };
            }
        };
        var tracking = new TestTracking(MessageType.EVENT, mock(ResultGateway.class), serializer) {
            @Override
            protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor handler,
                                                         DeserializingMessage message, ConsumerConfiguration config) {
                var publication = super.reportResult(result, handler, message, config);
                if (!(result instanceof CompletionStage<?>)) { context.set("reporting override"); }
                return publication;
            }
        };
        tracking.withShutdownCoordinator(new ShutdownCoordinator(Duration.ofSeconds(10)));
        var pending = new CompletableFuture<String>();
        var event = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
        try {
            context.set("accepted work");
            AsyncCompletionScope.observe(observer, () -> tracking.report(pending, descriptor(), event,
                    ConsumerConfiguration.builder().name("event").awaitAsyncResults(false).build()));
            assertEquals(1, reservations.get());
            assertEquals(0, settlements.get());
            context.set("completion caller");
            pending.complete("done");
            assertEquals(1, settlements.get());
            assertEquals("accepted work", settledContext.get());
            assertNull(settledFailure.get());
            assertEquals("completion caller", context.get());
            assertEquals(0, observations.get());
        } finally {
            pending.complete("done");
            context.remove();
            tracking.close();
        }
    }

    @Test
    void drainRetainsANestedEventResultAfterItsBatchHasReturned() throws Exception {
        var serializer = new JacksonSerializer();
        var tracking = tracking(MessageType.EVENT, mock(ResultGateway.class), serializer);
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        shutdown.configure(tracking::close, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var pending = new CompletableFuture<String>();
        var invoker = mock(HandlerInvoker.class);
        when(invoker.invoke()).thenReturn(CompletableFuture.completedFuture(pending));
        var message = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
        try {
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message), List.of(handlerInvoker(invoker)),
                                     ConsumerConfiguration.builder().name("event").awaitAsyncResults(false).build(), false);
                return null;
            }, ignored -> null);
            assertEquals(1, shutdown.status().pendingActivities(), "The nested result still belongs to accepted work");
            var stopping = shutdown.shutdown().toCompletableFuture();
            pending.complete("done");
            assertEquals(io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED,
                         stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            pending.complete("done");
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void asyncEventBodyCanReturnAndNextBatchProgressWhileDrainRetainsItsResult(boolean awaitWrites) throws Exception {
        var serializer = new JacksonSerializer();
        var tracking = tracking(MessageType.EVENT, mock(ResultGateway.class), serializer);
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        var dependencyClosed = new AtomicBoolean();
        shutdown.configure(() -> { dependencyClosed.set(true); tracking.close(); }, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var pending = new CompletableFuture<String>();
        var followerEntered = new CountDownLatch(1);
        var config = ConsumerConfiguration.builder().name("event").handlingMode(ConsumerHandlingMode.ASYNC)
                .awaitAsyncResults(false).awaitOutgoingWrites(awaitWrites).build();
        var message = new DeserializingMessage(new Message("event"), MessageType.EVENT, serializer);
        try {
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message), List.of(handler(pending)), config, false);
                return null;
            }, ignored -> null);
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message), List.of(handler(followerEntered::countDown)), config, false);
                return null;
            }, ignored -> null);
            assertTrue(followerEntered.await(5, TimeUnit.SECONDS), "Normal batch progress must remain independent");
            var stopping = shutdown.shutdown().toCompletableFuture();
            assertFalse(stopping.isDone());
            assertFalse(dependencyClosed.get());
            pending.complete("done");
            assertEquals(io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED,
                         stopping.get(5, TimeUnit.SECONDS).result());
            assertTrue(dependencyClosed.get());
        } finally {
            pending.complete("done");
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }


    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void customPublicationCompletionIsObservedWithoutBlockingNormalBatches(boolean fails) throws Exception {
        var serializer = new JacksonSerializer();
        var publication = new CompletableFuture<Void>();
        var reports = new AtomicInteger();
        var tracking = new TestTracking(MessageType.WEBREQUEST, mock(ResultGateway.class), serializer) {
            @Override
            protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor handler,
                                                         DeserializingMessage message, ConsumerConfiguration config) {
                return reports.getAndIncrement() == 0 ? publication : CompletableFuture.completedFuture(null);
            }
        };
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        shutdown.configure(tracking::close, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var config = ConsumerConfiguration.builder().name("custom").awaitAsyncResults(false).build();
        var follower = new AtomicBoolean();
        try {
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message(serializer)), List.of(handler(() -> {})), config, true);
                return null;
            }, ignored -> null);
            assertEquals(1, shutdown.status().pendingActivities(), "The custom publication is still pending");
            shutdown.handleLocal(() -> {
                tracking.handleBatch(List.of(message(serializer)), List.of(handler(() -> follower.set(true))), config, true);
                return null;
            }, ignored -> null);
            assertTrue(follower.get());
            var stopping = shutdown.shutdown().toCompletableFuture();
            if (fails) { publication.completeExceptionally(new IllegalArgumentException("publication")); }
            else { publication.complete(null); }
            var result = stopping.get(5, TimeUnit.SECONDS);
            assertEquals(fails ? io.fluxzero.sdk.configuration.ShutdownOutcome.Result.FAILED
                                 : io.fluxzero.sdk.configuration.ShutdownOutcome.Result.COMPLETED, result.result());
            if (fails) { assertEquals(List.of(IllegalArgumentException.class.getName()), result.failureTypes()); }
        } finally {
            publication.complete(null);
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }


    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void customErrorPublicationRetainsItsBatchAfterSynchronousHandlerFailure(
            boolean directMethod, boolean awaitResults) throws Exception {
        var serializer = new JacksonSerializer();
        var publication = new CompletableFuture<Void>();
        var frame = mock(io.fluxzero.common.handling.HandlerMethod.class);
        var tracking = new TestTracking(MessageType.WEBREQUEST, mock(ResultGateway.class), serializer) {
            @Override
            protected io.fluxzero.common.handling.HandlerMethod<? super DeserializingMessage> getHandlerMethodOrNull(
                    DeserializingMessage message, Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
                return directMethod ? frame : null;
            }
            @Override
            protected Object handle(DeserializingMessage message, HandlerInvoker method,
                                    Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
                throw new IllegalStateException("handler infrastructure failed");
            }
            @Override
            protected Object handle(DeserializingMessage message,
                                    io.fluxzero.common.handling.HandlerMethod<? super DeserializingMessage> method,
                                    Handler<DeserializingMessage> handler, ConsumerConfiguration config) {
                throw new IllegalStateException("handler infrastructure failed");
            }
            @Override
            protected CompletionStage<Void> reportResult(Object result, HandlerDescriptor handler,
                                                         DeserializingMessage message, ConsumerConfiguration config) {
                return publication;
            }
        };
        var shutdown = new io.fluxzero.sdk.configuration.ShutdownCoordinator(Duration.ofSeconds(10));
        var closed = new AtomicBoolean();
        shutdown.configure(() -> { closed.set(true); tracking.close(); }, () -> {}, () -> {});
        tracking.withShutdownCoordinator(shutdown);
        var tracker = shutdown.registerTracker(false, () -> {});
        var config = ConsumerConfiguration.builder().name("custom").awaitAsyncResults(awaitResults).build();
        try {
            assertThrows(BatchProcessingException.class, () -> tracker.handleBatch(() -> tracking.handleBatch(
                    List.of(message(serializer)), List.of(handler(() -> {})), config, true)));
            assertEquals(1, shutdown.status().pendingActivities(), "The error response still belongs to this batch");
            var stopping = shutdown.shutdown().toCompletableFuture();
            tracker.workFinished().whenComplete((ignored, error) -> tracker.terminated(error));
            assertFalse(stopping.isDone());
            assertFalse(closed.get());
            publication.complete(null);
            assertEquals(io.fluxzero.sdk.configuration.ShutdownOutcome.Result.FAILED,
                         stopping.get(5, TimeUnit.SECONDS).result());
            assertTrue(closed.get());
        } finally {
            publication.complete(null);
            tracker.terminated(null);
            shutdown.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static TestTracking tracking(ResultGateway resultGateway, JacksonSerializer serializer) {
        return tracking(MessageType.WEBREQUEST, resultGateway, serializer);
    }

    private static TestTracking tracking(MessageType messageType, ResultGateway resultGateway,
                                         JacksonSerializer serializer) {
        return new TestTracking(messageType, resultGateway, serializer);
    }

    private static HandlerDescriptor descriptor() {
        HandlerDescriptor descriptor = mock(HandlerDescriptor.class);
        when(descriptor.isPassive()).thenReturn(false);
        try {
            when(descriptor.getMethod()).thenReturn(DefaultTrackingAsyncResultTest.class.getDeclaredMethod(
                    "descriptor"));
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
        return descriptor;
    }

    private static DeserializingMessage message(JacksonSerializer serializer) {
        return message(serializer, "message-1", null);
    }

    private static DeserializingMessage message(JacksonSerializer serializer, String messageId, Integer segment) {
        SerializedMessage message = new SerializedMessage(
                serializer.serialize("request"),
                Metadata.of(WebRequest.methodKey, "POST", WebRequest.urlKey, "/benchmark"),
                messageId,
                System.currentTimeMillis());
        message.setSegment(segment);
        message.setSource("benchmark-app");
        message.setRequestId(7);
        return new DeserializingMessage(message, type -> "request", MessageType.WEBREQUEST, null, serializer);
    }

    private static Handler<DeserializingMessage> handler(CompletableFuture<String> result) {
        HandlerInvoker invoker = mock(HandlerInvoker.class);
        when(invoker.invoke()).thenReturn(result);
        when(invoker.isPassive()).thenReturn(false);
        Handler<DeserializingMessage> handler = mock(Handler.class);
        when(handler.getInvokerOrNull(org.mockito.ArgumentMatchers.any())).thenReturn(invoker);
        when(handler.getInvoker(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of(invoker));
        return handler;
    }

    private static Handler<DeserializingMessage> handler(Runnable task) {
        return handlerInvoker(HandlerInvoker.run(task::run));
    }

    private static Handler<DeserializingMessage> handlerInvoker(HandlerInvoker invoker) {
        return new Handler<>() {
            @Override
            public Class<?> getTargetClass() {
                return DefaultTrackingAsyncResultTest.class;
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.of(invoker);
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return invoker;
            }
        };
    }

    private static Handler<DeserializingMessage> handler(java.util.function.Consumer<DeserializingMessage> task) {
        return new Handler<>() {
            @Override
            public Class<?> getTargetClass() {
                return DefaultTrackingAsyncResultTest.class;
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.of(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return HandlerInvoker.run(() -> task.accept(message));
            }
        };
    }

    private static ConsumerConfiguration asyncConfig(boolean awaitAsyncResults) {
        return ConsumerConfiguration.builder()
                .name("web")
                .handlingMode(ConsumerHandlingMode.ASYNC)
                .awaitAsyncResults(awaitAsyncResults)
                .build();
    }

    private static Fluxzero mockFluxzero(ConsumerConfiguration config, MessageType messageType) {
        Fluxzero fluxzero = mock(Fluxzero.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Client client = mock(Client.class);
        TrackingClient trackingClient = mock(TrackingClient.class);
        when(fluxzero.client()).thenReturn(client);
        when(client.forNamespace(config.getNamespace())).thenReturn(client);
        when(client.getTrackingClient(messageType, null)).thenReturn(trackingClient);
        when(trackingClient.getMessageType()).thenReturn(messageType);
        return fluxzero;
    }

    private static class TestTracking extends DefaultTracking {

        TestTracking(MessageType messageType, ResultGateway resultGateway, JacksonSerializer serializer) {
            super(messageType, resultGateway, List.of(), List.of(), serializer, mock(HandlerFactory.class));
        }

        volatile io.fluxzero.common.Registration boundTracker;

        @Override
        protected Optional<io.fluxzero.common.Registration> currentTracker() {
            return Optional.ofNullable(boundTracker);
        }

        CompletionStage<Void> report(Object result, HandlerDescriptor descriptor, DeserializingMessage message,
                                     ConsumerConfiguration config) {
            return reportResult(result, descriptor, message, config);
        }

        java.util.function.Consumer<List<SerializedMessage>> consumer(
                ConsumerConfiguration config, List<Handler<DeserializingMessage>> handlers) {
            return createConsumer(config, handlers);
        }
    }
}
