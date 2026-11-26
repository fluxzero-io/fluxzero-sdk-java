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
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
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

class TrackerShutdownTest {
    @ParameterizedTest
    @ValueSource(strings = {"position-synchronous", "position-asynchronous", "disconnect-synchronous",
            "disconnect-asynchronous", "interceptor"})
    void extensionFailuresAreFailedCompletionRatherThanAHiddenTimeout(String mode) throws Exception {
        TrackingClient tracking = mock(TrackingClient.class);
        LocalClient client = spy(LocalClient.newInstance(null));
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)), client);
        Fluxzero app = fixture.getFluxzero();
        doReturn(client).when(client).forNamespace(any());
        doReturn(tracking).when(client).getTrackingClient(MessageType.EVENT, null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var config = ConsumerConfiguration.builder().name("shutdown-failure").threads(1).clientControlledIndex(true)
                .batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                    @Override
                    public java.util.function.Consumer<MessageBatch> intercept(
                            java.util.function.Consumer<MessageBatch> consumer, io.fluxzero.sdk.tracking.Tracker tracker) {
                        return consumer;
                    }

                    @Override
                    public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) {
                        app.close();
                        if (mode.equals("interceptor")) { throw new AssertionError("interceptor cleanup"); }
                    }
                }).build();
        when(tracking.getMessageType()).thenReturn(MessageType.EVENT);
        when(tracking.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> {
            if (reads.getAndIncrement() == 0) {
                var message = mock(SerializedMessage.class);
                when(message.getIndex()).thenReturn(42L);
                return new MessageBatch(new int[]{0, 128}, List.of(message), 42L, Position.newPosition(), true);
            }
            new CountDownLatch(1).await();
            return null;
        });
        when(tracking.storePosition(anyString(), any(), anyLong(), eq(Guarantee.SENT))).thenAnswer(invocation -> {
            if (mode.equals("position-synchronous")) { throw new IllegalStateException("position failed"); }
            return mode.equals("position-asynchronous")
                    ? CompletableFuture.failedFuture(new IllegalStateException("position failed"))
                    : CompletableFuture.completedFuture(null);
        });
        when(tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                .thenAnswer(invocation -> {
                    if (mode.equals("disconnect-synchronous")) { throw new AssertionError("disconnect failed"); }
                    return mode.equals("disconnect-asynchronous")
                            ? CompletableFuture.failedFuture(new IllegalStateException("disconnect failed"))
                            : CompletableFuture.completedFuture(null);
                });
        int baselineTrackers = app.shutdownStatus().pendingTrackers();
        var registration = DefaultTracker.start(messages -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
        }, MessageType.EVENT, config, app);
        try {
            assertEquals(baselineTrackers + 1, app.shutdownStatus().pendingTrackers());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            release.countDown();
            var outcome = stopping.get(5, TimeUnit.SECONDS);
            verify(tracking).storePosition(eq("shutdown-failure"), any(), eq(42L), eq(Guarantee.SENT));
            verify(tracking).disconnectTerminatedTracker(eq("shutdown-failure"), anyString(), eq(Guarantee.STORED));
            assertEquals(ShutdownOutcome.Result.FAILED, outcome.result());
            assertEquals(0, app.shutdownStatus().pendingTrackers());
            assertTrue(outcome.failureTypes().contains(mode.equals("disconnect-synchronous") || mode.equals("interceptor")
                    ? AssertionError.class.getName() : IllegalStateException.class.getName()));
        } finally {
            release.countDown();
            registration.cancel();
            app.close(true);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"automatic", "manual", "client"})
    void shutdownPreservesPositionPolicyAndAwaitsActualDisconnect(String mode) throws Exception {
        TrackingClient tracking = mock(TrackingClient.class);
        LocalClient client = spy(LocalClient.newInstance(null));
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)), client);
        doReturn(client).when(client).forNamespace(any());
        doReturn(tracking).when(client).getTrackingClient(MessageType.EVENT, null);
        Fluxzero app = fixture.getFluxzero();
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var disconnectRequested = new CountDownLatch(1);
        var disconnect = new CompletableFuture<Void>();
        var reads = new AtomicInteger();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("shutdown-position").threads(1)
                .storePositionManually(mode.equals("manual")).clientControlledIndex(mode.equals("client")).build();
        when(tracking.getMessageType()).thenReturn(MessageType.EVENT);
        when(tracking.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> {
            if (reads.getAndIncrement() == 0) {
                var message = mock(SerializedMessage.class);
                when(message.getIndex()).thenReturn(42L);
                return new MessageBatch(new int[]{0, 128}, List.of(message), 42L, Position.newPosition(), true);
            }
            new CountDownLatch(1).await();
            return null;
        });
        when(tracking.storePosition(anyString(), any(), anyLong())).thenReturn(CompletableFuture.completedFuture(null));
        when(tracking.storePosition(anyString(), any(), anyLong(), eq(Guarantee.SENT)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                .thenAnswer(invocation -> { disconnectRequested.countDown(); return disconnect; });
        int baselineTrackers = app.shutdownStatus().pendingTrackers();
        var registration = DefaultTracker.start(messages -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
        }, MessageType.EVENT, config, app);
        try {
            assertEquals(baselineTrackers + 1, app.shutdownStatus().pendingTrackers());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            verify(tracking, never()).storePosition(anyString(), any(), anyLong());
            verify(tracking, never()).storePosition(anyString(), any(), anyLong(), any());
            release.countDown();
            assertTrue(disconnectRequested.await(5, TimeUnit.SECONDS));
            assertEquals(io.fluxzero.sdk.configuration.ShutdownStatus.Phase.DRAINING, app.shutdownStatus().phase());
            assertTrue(app.shutdownStatus().pendingTrackers() > 0);
            assertFalse(stopping.isDone(), "Requesting a disconnect is not its acknowledgement");
            switch (mode) {
                case "automatic" -> verify(tracking).storePosition(eq("shutdown-position"), any(), eq(42L));
                case "manual" -> {
                    verify(tracking, never()).storePosition(anyString(), any(), anyLong());
                    verify(tracking, never()).storePosition(anyString(), any(), anyLong(), any());
                }
                case "client" -> {
                    verify(tracking).storePosition(eq("shutdown-position"), any(), eq(42L), eq(Guarantee.SENT));
                    verify(tracking, never()).storePosition(anyString(), any(), anyLong());
                }
            }
            disconnect.complete(null);
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            release.countDown();
            disconnect.complete(null);
            registration.cancel();
            app.close(true);
        }
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "true,true"})
    void batchFailureOrMaxIndexDoesNotReleasePendingAcceptedWork(boolean maxIndex, boolean continuation) throws Exception {
        TrackingClient tracking = mock(TrackingClient.class);
        LocalClient client = spy(LocalClient.newInstance(null));
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)), client);
        Fluxzero app = fixture.getFluxzero();
        doReturn(client).when(client).forNamespace(any());
        doReturn(tracking).when(client).getTrackingClient(MessageType.EVENT, null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var batchDone = new CountDownLatch(1);
        var pending = new CompletableFuture<Void>();
        var interceptorClosed = new java.util.concurrent.atomic.AtomicBoolean();
        var reads = new AtomicInteger();
        var builder = ConsumerConfiguration.builder().name("shutdown-pending").threads(1)
                .shutdownContinuation(continuation)
                .batchInterceptor(new io.fluxzero.sdk.tracking.BatchInterceptor() {
                    @Override
                    public java.util.function.Consumer<MessageBatch> intercept(
                            java.util.function.Consumer<MessageBatch> consumer, io.fluxzero.sdk.tracking.Tracker tracker) {
                        return batch -> {
                            try { consumer.accept(batch); } finally { batchDone.countDown(); }
                        };
                    }
                    @Override public void shutdown(io.fluxzero.sdk.tracking.Tracker tracker) {
                        interceptorClosed.set(true);
                    }
                });
        if (maxIndex) { builder.maxIndexExclusive(42L); }
        when(tracking.getMessageType()).thenReturn(MessageType.EVENT);
        when(tracking.getPosition(anyString())).thenReturn(Position.newPosition(), new Position(41L));
        when(tracking.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> {
            if (reads.getAndIncrement() == 0) {
                var message = mock(SerializedMessage.class);
                when(message.getIndex()).thenReturn(41L);
                return new MessageBatch(new int[]{0, 128}, List.of(message), 42L, Position.newPosition(), true);
            }
            new CountDownLatch(1).await();
            return null;
        });
        when(tracking.storePosition(anyString(), any(), anyLong())).thenReturn(CompletableFuture.completedFuture(null));
        when(tracking.disconnectTerminatedTracker(anyString(), anyString(), eq(Guarantee.STORED)))
                .thenReturn(CompletableFuture.completedFuture(null));
        var registration = DefaultTracker.start(messages -> {
            io.fluxzero.sdk.common.AsyncCompletionScope.register(pending);
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
            if (!maxIndex) { throw new IllegalStateException("batch failed"); }
        }, MessageType.EVENT, builder.build(), app);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            release.countDown();
            assertTrue(batchDone.await(5, TimeUnit.SECONDS));
            assertEquals(io.fluxzero.sdk.configuration.ShutdownStatus.Phase.DRAINING, app.shutdownStatus().phase());
            assertFalse(stopping.isDone());
            assertFalse(interceptorClosed.get());
            verify(tracking, never()).disconnectTracker(anyString(), anyString(), anyBoolean(), any());
            verify(tracking, never()).disconnectTerminatedTracker(anyString(), anyString(), any());
            pending.complete(null);
            assertEquals(maxIndex ? ShutdownOutcome.Result.COMPLETED : ShutdownOutcome.Result.FAILED,
                         stopping.get(5, TimeUnit.SECONDS).result());
            assertTrue(interceptorClosed.get());
            verify(tracking).disconnectTerminatedTracker(eq("shutdown-pending"), anyString(), eq(Guarantee.STORED));
        } finally {
            release.countDown();
            pending.complete(null);
            registration.cancel();
            app.close(true);
        }
    }

}
