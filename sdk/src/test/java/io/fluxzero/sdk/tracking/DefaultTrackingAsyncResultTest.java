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
import io.fluxzero.sdk.common.TestTask;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultTrackingAsyncResultTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void unhandledAsyncFailureRemainsExceptionalAfterResultPublication(boolean passive) {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        var publication = CompletableFuture.<Void>completedFuture(null);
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

    @Test
    void unhandledAsyncFailureStopsBatchAtFirstFailedMessage() throws Exception {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace(null)).thenReturn(gateway);
        when(gateway.respond(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        var tracking = tracking(gateway, serializer);
        DeserializingMessage first = message(serializer, "first", null);
        DeserializingMessage second = message(serializer, "second", null);
        DeserializingMessage third = message(serializer, "third", null);
        first.getSerializedObject().setIndex(10L);
        second.getSerializedObject().setIndex(11L);
        third.getSerializedObject().setIndex(12L);
        var stop = new IllegalStateException("stop tracking");
        var errorCount = new java.util.concurrent.atomic.AtomicInteger();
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

        CompletableFuture<Void> close = CompletableFuture.runAsync(tracking::close);
        TimeUnit.MILLISECONDS.sleep(50L);
        assertFalse(close.isDone());

        handlerResult.complete("ok");

        assertDoesNotThrow(() -> close.get(1, TimeUnit.SECONDS));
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

        CompletableFuture<Void> batchCompletion = CompletableFuture.runAsync(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(handlerResult)),
                ConsumerConfiguration.builder().name("web").awaitAsyncResults(true).build(),
                true));

        TimeUnit.MILLISECONDS.sleep(50L);
        assertFalse(batchCompletion.isDone());
        verify(resultGateway, never()).respond("ok", "benchmark-app", 7);

        handlerResult.complete("ok");

        assertDoesNotThrow(() -> batchCompletion.get(1, TimeUnit.SECONDS));
        verify(resultGateway).respond("ok", "benchmark-app", 7);
        tracking.close();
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
                            .awaitSendAndForgetFutures(false)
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

        CompletableFuture<Void> batchCompletion = CompletableFuture.runAsync(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> {
                    handlerStarted.countDown();
                    releaseHandler.join();
                })),
                asyncConfig(true),
                true));

        try {
            assertTrue(handlerStarted.await(1, TimeUnit.SECONDS));
            TimeUnit.MILLISECONDS.sleep(50L);
            assertFalse(batchCompletion.isDone());

            releaseHandler.complete(null);

            assertDoesNotThrow(() -> batchCompletion.get(1, TimeUnit.SECONDS));
        } finally {
            releaseHandler.complete(null);
            tracking.close();
        }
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
                    asyncConfig(false).toBuilder().awaitSendAndForgetFutures(false).build(),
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
                    asyncConfig(false).toBuilder().awaitSendAndForgetFutures(false).build(),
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
                    asyncConfig(false).toBuilder().awaitSendAndForgetFutures(false).build(),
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
                    List.of(handler), asyncConfig(false).toBuilder().awaitSendAndForgetFutures(false).build(), true);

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

        CompletableFuture<Void> batchCompletion = CompletableFuture.runAsync(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> {
                    AsyncCompletionScope.register(sendCompletion);
                    handlerRan.countDown();
                })),
                asyncConfig(true),
                true));

        try {
            assertTrue(handlerRan.await(1, TimeUnit.SECONDS));
            TimeUnit.MILLISECONDS.sleep(50L);
            assertFalse(batchCompletion.isDone());

            sendCompletion.complete(null);

            assertDoesNotThrow(() -> batchCompletion.get(1, TimeUnit.SECONDS));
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

        CompletableFuture<Void> batchCompletion = CompletableFuture.runAsync(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> AsyncCompletionScope.register(sendCompletion))),
                ConsumerConfiguration.builder().name("web").build(),
                false));

        TimeUnit.MILLISECONDS.sleep(50L);
        assertFalse(batchCompletion.isDone());

        sendCompletion.complete(null);

        assertDoesNotThrow(() -> batchCompletion.get(1, TimeUnit.SECONDS));
        tracking.close();
    }

    @Test
    void batchCompletionDoesNotWaitForSendAndForgetFuturesWhenDisabled() {
        JacksonSerializer serializer = new JacksonSerializer();
        ResultGateway resultGateway = mock(ResultGateway.class);
        when(resultGateway.forNamespace(null)).thenReturn(resultGateway);
        TestTracking tracking = tracking(resultGateway, serializer);
        CompletableFuture<Void> sendCompletion = new CompletableFuture<>();

        CompletableFuture<Void> batchCompletion = CompletableFuture.runAsync(() -> tracking.handleBatch(
                List.of(message(serializer)),
                List.of(handler(() -> AsyncCompletionScope.register(sendCompletion))),
                ConsumerConfiguration.builder()
                        .name("web")
                        .awaitSendAndForgetFutures(false)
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
            CompletableFuture<Void> processing = CompletableFuture.runAsync(() -> {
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
