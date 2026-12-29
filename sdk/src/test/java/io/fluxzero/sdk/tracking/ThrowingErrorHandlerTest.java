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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.MockException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import lombok.Getter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ThrowingErrorHandlerTest {

    @io.fluxzero.sdk.modeling.Aggregate
    record EventRoot() {}

    private final ThrowingEventHandler eventHandler = new ThrowingEventHandler();
    private final TestFixture testFixture = TestFixture.createAsync(
            DefaultFluxzero.builder().disableAutomaticAggregateCaching()
                    .configureDefaultConsumer(MessageType.EVENT, c -> c.toBuilder()
                    .errorHandler(new ThrowingErrorHandler()).build()), eventHandler).spy();

    @Test
    void testTrackingStoppedDuringFirstEvent() {
        testFixture.whenEventsAreApplied("testAggregate", EventRoot.class, "error")
                .expectThat(fc -> verify(fc.client().getTrackingClient(MessageType.EVENT), never())
                        .storePosition(any(), any(), anyLong()));
    }

    @Test
    void testTrackingStoppedDuringSecondEvent() {
        testFixture.whenEventsAreApplied("testAggregate", EventRoot.class, 1, "error")
                .expectThat(fc -> {
                    TrackingClient trackingClient = fc.client().getTrackingClient(MessageType.EVENT);
                    verify(trackingClient).storePosition(any(), any(), eq((long) eventHandler.getFirstIndex()));
                    verify(trackingClient, never()).storePosition(any(), any(), eq((long) eventHandler.getSecondIndex()));
                });
    }

    @Test
    void asyncFailureStopsTrackingAtFailedEventAndConsultsErrorHandlerOnce() {
        AsyncThrowingEventHandler asyncHandler = new AsyncThrowingEventHandler();
        AtomicInteger errorCount = new AtomicInteger();
        ErrorHandler countingHandler = new ThrowingErrorHandler() {
            @Override
            public Object handleError(Throwable error, String errorMessage, Callable<?> retryFunction) {
                errorCount.incrementAndGet();
                return super.handleError(error, errorMessage, retryFunction);
            }
        };
        TestFixture.createAsync(
                        DefaultFluxzero.builder().disableAutomaticAggregateCaching()
                                .configureDefaultConsumer(MessageType.EVENT, c -> c.toBuilder()
                                        .awaitAsyncResults(true).errorHandler(countingHandler).build()), asyncHandler)
                .spy()
                .whenEventsAreApplied("testAggregate", EventRoot.class, 1, "error")
                .expectThat(fc -> {
                    TrackingClient trackingClient = fc.client().getTrackingClient(MessageType.EVENT);
                    verify(trackingClient).storePosition(any(), any(), eq((long) asyncHandler.getFirstIndex()));
                    verify(trackingClient, never()).storePosition(any(), any(), eq((long) asyncHandler.getSecondIndex()));
                    assertEquals(1, errorCount.get());
                });
    }

    /** Automatic commands commit at the end of their batch, so they can fail after later commands were handled. */
    @ParameterizedTest(name = "awaitAsyncResults={0}, last command fails={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void failedModelCommitStopsTrackingAtItsCommandAndConsultsErrorHandlerOnce(
            boolean awaitAsyncResults, boolean lastFails) {
        Count.indices.clear();
        Queue<String> errors = new ConcurrentLinkedQueue<>();
        ErrorHandler countingHandler = (error, errorMessage, retryFunction) -> {
            errors.add(errorMessage);
            throw new IllegalStateException(error);
        };
        Object handler = new Object() {
            @HandleCommand
            void handle(FinishBatch command) {
                if (lastFails) { throw new MockException(); }
            }
        };
        TestFixture.createAsync(DefaultFluxzero.builder().addConsumerConfiguration(
                        ConsumerConfiguration.builder().name("commands").awaitAsyncResults(awaitAsyncResults)
                                .errorHandler(countingHandler).build(), MessageType.COMMAND), Counter.class, handler)
                .spy()
                .whenExecuting(fc -> fc.commandGateway().sendAndForget(Guarantee.STORED,
                        new Count("good", false), new Count("bad", true), new Count("later", false),
                        new FinishBatch()).join())
                .expectThat(fc -> {
                    TrackingClient trackingClient = fc.client().getTrackingClient(MessageType.COMMAND);
                    verify(trackingClient).storePosition(any(), any(), eq((long) Count.indices.get("good")));
                    verify(trackingClient, times(1)).storePosition(any(), any(), anyLong());
                    assertEquals(lastFails ? 2 : 1, errors.stream().filter(e -> e.startsWith("Handler")).count());
                    assertEquals(lastFails ? 2 : 1, errors.size(), "the batch itself is not reported as well");
                    assertEquals(new Counter("good"), Fluxzero.loadModel("good", Counter.class).get());
                });
    }

    /** A handler can fail on another thread than that of its tracker. That has the same result, and does not take longer. */
    @ParameterizedTest(name = "Model commit={0}, awaitAsyncResults={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void failureOnAWorkerThreadStopsOnlyItsOwnConsumerAndConsultsErrorHandlerOnce(
            boolean modelCommit, boolean awaitAsyncResults) {
        Count.indices.clear();
        Queue<String> errors = new ConcurrentLinkedQueue<>();
        Queue<String> healthy = new ConcurrentLinkedQueue<>();
        Object failingHandler = new Object() {
            @HandleCommand
            void handle(FinishBatch command) { throw new MockException(); }
        };
        Object healthyHandler = new Object() {
            @HandleCommand
            void handle(Relay command) { healthy.add(command.count().counterId()); }
        };
        TestFixture.createAsync(DefaultFluxzero.builder()
                        .addConsumerConfiguration(ConsumerConfiguration.builder().name("healthy")
                                .handlerFilter(handler -> handler == healthyHandler).build(), MessageType.COMMAND)
                        .addConsumerConfiguration(ConsumerConfiguration.builder().name("failing")
                                .handlingMode(ConsumerHandlingMode.ASYNC).awaitAsyncResults(awaitAsyncResults)
                                .errorHandler((error, errorMessage, retryFunction) -> {
                                    errors.add(errorMessage);
                                    throw new IllegalStateException(error);
                                }).build(), MessageType.COMMAND), Counter.class, failingHandler, healthyHandler)
                .spy()
                .whenExecuting(fc -> {
                    fc.commandGateway().sendAndForget(
                            Guarantee.STORED, modelCommit ? new Count("bad", true) : new FinishBatch()).join();
                    verify(fc.client().getTrackingClient(MessageType.COMMAND), timeout(1000))
                            .disconnectTracker(eq("failing"), any(), anyBoolean(), any());
                    fc.commandGateway().sendAndForget(
                            Guarantee.STORED, new Relay(new Count("next", false))).join();
                })
                .expectThat(fc -> {
                    assertEquals(List.of("next"), List.copyOf(healthy));
                    assertEquals(1, errors.size(), errors.toString());
                    verify(fc.client().getTrackingClient(MessageType.COMMAND), never())
                            .storePosition(eq("failing"), any(), anyLong());
                });
    }

    @Test
    void errorHandlerDecidesWhereTrackingContinuesAfterAFailedModelCommit() {
        Count.indices.clear();
        ErrorHandler restartingHandler = (error, errorMessage, retryFunction) -> {
            throw new BatchProcessingException("again from the start", error, Count.indices.get("good"));
        };
        TestFixture.createAsync(DefaultFluxzero.builder().addConsumerConfiguration(
                        ConsumerConfiguration.builder().name("commands").errorHandler(restartingHandler).build(),
                        MessageType.COMMAND), Counter.class).spy()
                .whenExecuting(fc -> fc.commandGateway().sendAndForget(
                        Guarantee.STORED, new Count("good", false), new Count("bad", true)).join())
                .expectThat(fc -> {
                    TrackingClient trackingClient = fc.client().getTrackingClient(MessageType.COMMAND);
                    verify(trackingClient, timeout(5000)).disconnectTracker(any(), any(), anyBoolean(), any());
                    verify(trackingClient, never()).storePosition(any(), any(), anyLong());
                });
    }

    /**
     * The commands before the failure are not stored either, so they are handled again. A retry of them cannot succeed
     * any more, and it does not matter if an interceptor passes on a copy of the message or if the command is sent
     * and handled locally while an event is handled.
     */
    @ParameterizedTest
    @CsvSource({"COMMAND,false", "COMMAND,true", "EVENT,false"})
    void commandsOfAnAbortedBatchAreNotSkipped(MessageType type, boolean intercepted) {
        AtomicBoolean finished = new AtomicBoolean();
        ErrorHandler retryingHandler = (error, errorMessage, retryFunction) -> {
            while (!(error instanceof MockException) && !finished.get()) {
                try { return retryFunction.call(); } catch (Exception ignored) { Thread.onSpinWait(); }
            }
            throw new IllegalStateException(error);
        };
        Object handler = new Object() {
            @HandleCommand @HandleEvent void handle(FinishBatch message) { throw new MockException(); }
            @HandleEvent void handle(Relay event) { Fluxzero.sendAndForgetCommand(event); }
            @LocalHandler @HandleCommand void handleLocally(Relay command) { Fluxzero.sendAndForgetCommand(command.count()); }
        };
        FluxzeroBuilder builder = DefaultFluxzero.builder().addConsumerConfiguration(
                ConsumerConfiguration.builder().name("messages").errorHandler(retryingHandler).build(), type);
        if (intercepted) {
            builder.addHandlerInterceptor((next, invoker) -> message -> next.apply(
                    message.withMetadata(message.getMetadata().with("copied", "true"))), MessageType.COMMAND);
        }
        TestFixture.createAsync(builder, Counter.class, handler)
                .withProperty("fluxzero.model.commitPolicy", "SYNC_AFTER_BATCH").spy()
                .whenExecuting(fc -> {
                    Count first = new Count("first", false), second = new Count("second", false);
                    if (type == MessageType.COMMAND) {
                        fc.commandGateway().sendAndForget(Guarantee.STORED, first, second, new FinishBatch()).join();
                    } else {
                        fc.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
                        fc.eventGateway().publish(
                                Guarantee.STORED, new Relay(first), new Relay(second), new FinishBatch()).join();
                    }
                })
                .expectThat(fc -> {
                    TrackingClient trackingClient = fc.client().getTrackingClient(type);
                    try {
                        verify(trackingClient, timeout(5000)).disconnectTracker(any(), any(), anyBoolean(), any());
                        verify(trackingClient, never()).storePosition(any(), any(), anyLong());
                        assertNull(Fluxzero.loadModel("first", Counter.class).get());
                    } finally {
                        finished.set(true);
                    }
                });
    }

    @Model
    record Counter(@EntityId String counterId) {}

    record Count(String counterId, boolean fails) {
        private static final Map<String, Long> indices = new ConcurrentHashMap<>();

        @Apply Counter apply(DeserializingMessage message) {
            indices.putIfAbsent(counterId, message.getIndex());
            if (fails) { throw new MockException(); }
            return new Counter(counterId);
        }
    }

    record Relay(Count count) {}

    record FinishBatch() {}

    @Test
    void unawaitedAsyncFailureStopsOnlyItsOwnConsumer() {
        FailingAsyncHandler failing = new FailingAsyncHandler();
        HealthyHandler healthy = new HealthyHandler();
        TestFixture.createAsync(failing, healthy)
                .givenEvents("error")
                .whenEvent("next")
                .expectThat(fc -> {
                    assertEquals(List.of("error", "next"), healthy.handled);
                    assertEquals(List.of("error"), failing.handled);
                });
    }

    @Consumer(name = "failing", errorHandler = ThrowingErrorHandler.class)
    private static class FailingAsyncHandler {
        private final List<String> handled = new CopyOnWriteArrayList<>();

        @HandleEvent
        private CompletableFuture<Void> handle(String event) {
            handled.add(event);
            return "error".equals(event) ? CompletableFuture.failedFuture(new MockException())
                    : CompletableFuture.completedFuture(null);
        }
    }

    @Consumer(name = "healthy")
    private static class HealthyHandler {
        private final List<String> handled = new CopyOnWriteArrayList<>();

        @HandleEvent
        private void handle(String event) {
            handled.add(event);
        }
    }

    @Getter
    private static class AsyncThrowingEventHandler {
        private volatile Long firstIndex, secondIndex;

        @HandleEvent
        private void handle(Integer event, DeserializingMessage message) {
            firstIndex = message.getIndex();
        }

        @HandleEvent
        private CompletableFuture<Void> handle(String event, DeserializingMessage message) {
            secondIndex = message.getIndex();
            return CompletableFuture.failedFuture(new MockException());
        }
    }

    @Getter
    private static class ThrowingEventHandler {
        private volatile Long firstIndex, secondIndex;

        @HandleEvent
        private void handle(Integer event, DeserializingMessage message) {
            firstIndex = message.getIndex();
        }

        @HandleEvent
        private void handle(String event, DeserializingMessage message) {
            secondIndex = message.getIndex();
            throw new MockException();
        }
    }

}