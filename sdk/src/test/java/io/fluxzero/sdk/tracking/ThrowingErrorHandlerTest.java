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

import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.MockException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import lombok.Getter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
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