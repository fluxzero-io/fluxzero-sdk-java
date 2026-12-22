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
 *
 */

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.FlowRegulator;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.Tracker;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.lang.Thread.currentThread;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultTrackerTest {

    @Test
    void releasesCompletedBatchBeforeFlowControlAndFetchButPreservesCapturedWork() throws Exception {
        TrackingClient client = trackingClient();
        when(client.getMessageType()).thenReturn(MessageType.EVENT);
        SerializedMessage message = mock(SerializedMessage.class);
        when(message.getIndex()).thenReturn(1L);
        MessageBatch batch = new MessageBatch(new int[]{0, 64}, List.of(message), 1L, Position.newPosition(), true);
        AtomicReference<Tracker> flow = new AtomicReference<>();
        AtomicReference<Tracker> handler = new AtomicReference<>();
        AtomicReference<Tracker> afterProcessing = new AtomicReference<>();
        AtomicReference<ThreadLocalContext.Snapshot> captured = new AtomicReference<>();
        CompletableFuture<Tracker> fetching = new CompletableFuture<>();
        CountDownLatch release = new CountDownLatch(1);
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").threads(1)
                .flowRegulator(() -> {
                    flow.set(Tracker.current.get());
                    return Optional.empty();
                }).batchInterceptor((next, tracker) -> input -> {
                    next.accept(input);
                    afterProcessing.set(Tracker.current.get());
                    captured.set(ThreadLocalContext.capture());
                }).build();
        when(client.storePosition(eq("consumer"), any(), eq(1L))).thenReturn(CompletableFuture.completedFuture(null));
        when(client.readAndWait(anyString(), any(), same(config))).thenReturn(batch).thenAnswer(invocation -> {
            Tracker idle = Tracker.current.get();
            // Reinstall the same value without an intervening capture. A stale cached snapshot would be reused.
            Tracker.current.set(handler.get());
            boolean stale = ThreadLocalContext.capture() == captured.get();
            Tracker.current.set(idle);
            ThreadLocalContext.discardStaleSnapshot();
            if (stale) {
                fetching.completeExceptionally(new AssertionError("Worker retained its batch snapshot"));
            } else {
                fetching.complete(idle);
            }
            release.await();
            return null;
        });
        Registration registration = DefaultTracker.start(messages -> handler.set(Tracker.current.get()), config, client);
        try {
            Tracker idle = fetching.get(2, TimeUnit.SECONDS);
            assertSame(handler.get(), afterProcessing.get());
            assertSame(batch, handler.get().getMessageBatch());
            assertSame(idle, flow.get());
            assertEquals(handler.get().getTrackerId(), idle.getTrackerId());
            assertNull(idle.getMessageBatch());
            captured.get().run(() -> assertSame(handler.get(), Tracker.current.get()));
            verify(client).storePosition(eq("consumer"), any(), eq(1L));
        } finally {
            registration.cancel();
            release.countDown();
        }
    }

    @Test
    void pauseFetchContinuesWhenPauseDurationHasAlreadyElapsed() throws Exception {
        TrackingClient trackingClient = trackingClient();
        AtomicInteger pauseChecks = new AtomicInteger();
        FlowRegulator flowRegulator = () -> {
            if (pauseChecks.incrementAndGet() == 1) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    currentThread().interrupt();
                }
                return Optional.of(Duration.ofMillis(1));
            }
            return Optional.empty();
        };
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .flowRegulator(flowRegulator)
                .build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);

        assertDoesNotThrow(defaultTracker::pauseFetchIfNeeded);

        assertEquals(2, pauseChecks.get());
    }

    @Test
    void doesNotFetchStoredPositionWhenNoMaxIndexIsConfigured() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);

        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            fetching.countDown();
            releaseFetch.await();
            return null;
        });

        Thread trackerThread = new Thread(defaultTracker, "test-tracker");
        trackerThread.start();

        try {
            assertTrue(fetching.await(1, TimeUnit.SECONDS));
            verify(trackingClient, never()).getPosition("consumer");
        } finally {
            defaultTracker.cancel();
            releaseFetch.countDown();
            trackerThread.join(TimeUnit.SECONDS.toMillis(1));
            assertFalse(trackerThread.isAlive());
        }
    }

    @Test
    void doesNotFetchStoredPositionWhenMaxIndexIsStillInTheFuture() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .maxIndexExclusive(IndexUtils.indexFromTimestamp(Instant.parse("2999-01-01T00:00:00Z")))
                .build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);

        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            fetching.countDown();
            releaseFetch.await();
            return null;
        });

        Thread trackerThread = new Thread(defaultTracker, "test-tracker");
        trackerThread.start();

        try {
            assertTrue(fetching.await(1, TimeUnit.SECONDS));
            verify(trackingClient, never()).getPosition("consumer");
        } finally {
            defaultTracker.cancel();
            releaseFetch.countDown();
            trackerThread.join(TimeUnit.SECONDS.toMillis(1));
            assertFalse(trackerThread.isAlive());
        }
    }

    @Test
    void stopsBeforeFirstReadWhenStoredPositionAlreadyReachedMaxIndex() {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .threads(1)
                .minIndex(IndexUtils.indexFromTimestamp(Instant.parse("2020-01-01T00:00:00Z")))
                .maxIndexExclusive(IndexUtils.indexFromTimestamp(Instant.parse("2021-01-01T00:00:00Z")))
                .build();
        long storedIndex = config.getMaxIndexExclusive();

        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.getPosition("consumer")).thenReturn(new Position(storedIndex));
        when(trackingClient.disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT))).thenReturn(
                CompletableFuture.completedFuture(null));

        Registration registration = DefaultTracker.start(messages -> {
        }, config, trackingClient);
        try {
            verify(trackingClient, timeout(1000).atLeastOnce()).getPosition("consumer");
            verify(trackingClient, timeout(1000)).disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT));
            verify(trackingClient, never()).readAndWait(anyString(), any(), same(config));
        } finally {
            registration.cancel();
        }
    }

    @Test
    void startsFromStoredPositionWhenMaxIndexIsInThePastButNotReachedYet() {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .threads(1)
                .minIndex(IndexUtils.indexFromTimestamp(Instant.parse("2020-01-01T00:00:00Z")))
                .maxIndexExclusive(IndexUtils.indexFromTimestamp(Instant.parse("2021-01-01T00:00:00Z")))
                .build();
        long storedIndex = config.getMaxIndexExclusive() - 1;
        long firstReadIndex = config.getMinIndex() - 1;

        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.getPosition("consumer")).thenReturn(new Position(storedIndex));
        when(trackingClient.readAndWait(anyString(), eq(firstReadIndex), same(config))).thenReturn(
                new MessageBatch(new int[]{0, 128}, List.of(), config.getMaxIndexExclusive(),
                                 Position.newPosition(), true));
        when(trackingClient.storePosition(eq("consumer"), any(), eq(config.getMaxIndexExclusive()))).thenReturn(
                CompletableFuture.completedFuture(null));
        when(trackingClient.disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT))).thenReturn(
                CompletableFuture.completedFuture(null));

        Registration registration = DefaultTracker.start(messages -> {
        }, config, trackingClient);
        try {
            verify(trackingClient, timeout(1000).atLeastOnce()).getPosition("consumer");
            verify(trackingClient, timeout(1000).atLeastOnce()).readAndWait(anyString(), eq(firstReadIndex),
                                                                            same(config));
        } finally {
            registration.cancel();
        }
    }

    @Test
    void suspendsOnlyAfterInterceptorsFinishTheBatchThatReachedTheLimit() throws Exception {
        var client = trackingClient();
        long limit = IndexUtils.indexFromTimestamp(Instant.parse("2999-01-01T00:00:00Z"));
        var atLimit = new MessageBatch(new int[]{0, 128}, List.of(), limit, Position.newPosition(), true);
        var input = new MessageBatch(atLimit.getSegment(), List.of(), limit - 1, Position.newPosition(), true);
        var finished = new AtomicBoolean();
        var config = ConsumerConfiguration.builder().name("consumer").threads(1).maxIndexExclusive(limit)
                .batchInterceptor((next, tracker) -> batch -> {
                    if (batch == input) {
                        // Only the mapped batch reaches the processor.
                        next.accept(atLimit);
                        finished.set(Tracker.current.get().getMessageBatch() == input);
                    }
                }).build();
        var finishedAtReset = new CompletableFuture<Boolean>();
        var resumedAt = new CompletableFuture<Long>();
        var release = new CountDownLatch(1);
        when(client.getMessageType()).thenReturn(MessageType.EVENT);
        when(client.readAndWait(anyString(), any(), same(config))).thenReturn(atLimit, input).thenAnswer(call -> {
            resumedAt.complete(call.getArgument(1));
            release.await();
            return null;
        });
        when(client.storePosition(eq("consumer"), any(), eq(limit))).thenReturn(CompletableFuture.completedFuture(null));
        when(client.getPosition("consumer")).thenAnswer(call -> {
            finishedAtReset.complete(finished.get());
            return new Position(limit - 2);
        });

        var registration = DefaultTracker.start(messages -> {}, config, client);
        try {
            assertTrue(finishedAtReset.get(5, TimeUnit.SECONDS));
            assertEquals(limit - 2, resumedAt.get(5, TimeUnit.SECONDS));
            verify(client).getPosition("consumer");
            verify(client).storePosition(eq("consumer"), any(), eq(limit));
        } finally {
            registration.cancel();
            release.countDown();
        }
    }

    @Test
    void resetPositionRevivesTrackerAfterMaxIndexWasReached() {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .threads(1)
                .minIndex(IndexUtils.indexFromTimestamp(Instant.parse("2020-01-01T00:00:00Z")))
                .maxIndexExclusive(IndexUtils.indexFromTimestamp(Instant.parse("2021-01-01T00:00:00Z")))
                .build();
        long firstReadIndex = config.getMinIndex() - 1;
        long resetIndex = config.getMaxIndexExclusive() - 2;

        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.getPosition("consumer")).thenReturn(
                new Position(config.getMaxIndexExclusive() - 1),
                new Position(resetIndex));
        when(trackingClient.readAndWait(anyString(), eq(firstReadIndex), same(config))).thenReturn(
                new MessageBatch(new int[]{0, 128}, List.of(), config.getMaxIndexExclusive(),
                                 Position.newPosition(), true));
        when(trackingClient.readAndWait(anyString(), eq(resetIndex), same(config))).thenReturn(
                new MessageBatch(new int[]{0, 128}, List.of(), resetIndex, Position.newPosition(), true));
        when(trackingClient.storePosition(eq("consumer"), any(), eq(config.getMaxIndexExclusive()))).thenReturn(
                CompletableFuture.completedFuture(null));
        when(trackingClient.storePosition(eq("consumer"), any(), eq(resetIndex))).thenReturn(
                CompletableFuture.completedFuture(null));
        when(trackingClient.disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT))).thenReturn(
                CompletableFuture.completedFuture(null));

        Registration registration = DefaultTracker.start(messages -> {
        }, config, trackingClient);
        try {
            verify(trackingClient, timeout(1000).atLeastOnce()).readAndWait(anyString(), eq(firstReadIndex),
                                                                            same(config));
            verify(trackingClient, timeout(1000)).disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT));
            verify(trackingClient, timeout(1000).atLeastOnce()).readAndWait(anyString(), eq(resetIndex), same(config));
        } finally {
            registration.cancel();
        }
    }

    @Test
    void keepsMinIndexInclusiveWhenCatchingUpFromStoredPosition() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .minIndex(10L)
                .build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        SerializedMessage oldMessage = mock(SerializedMessage.class);
        when(oldMessage.getIndex()).thenReturn(5L);
        when(trackingClient.storePosition(eq("consumer"), any(), anyLong())).thenReturn(
                CompletableFuture.completedFuture(null));
        setRunning(defaultTracker, true);

        defaultTracker.process(new MessageBatch(
                new int[]{0, 128}, List.of(oldMessage), 5L, Position.newPosition(), false));

        verify(trackingClient).storePosition(eq("consumer"), any(), eq(9L));
    }

    @Test
    void failedPositionCannotReleaseProtectedInputsAndOnlyAcknowledgedPrefixIsReleased() throws Exception {
        TrackingClient client = trackingClient();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        var context = new Tracker("trackerId", MessageType.COMMAND, null, config, null);
        var worker = createTracker(client, config, context);
        setRunning(worker, true);
        var first = new CompletableFuture<Void>();
        var next = new CompletableFuture<Void>();
        context.afterPositionStored(42L, () -> org.junit.jupiter.api.Assertions.fail("Stale batch attempt"));
        context.discardPositionActions();
        context.afterPositionStored(42L, () -> first.complete(null));
        context.afterPositionStored(43L, () -> next.complete(null));
        when(client.storePosition(eq("consumer"), any(), eq(42L))).thenReturn(
                new InterruptingFuture(), CompletableFuture.completedFuture(null));
        Method method = DefaultTracker.class.getDeclaredMethod("storePosition", Long.class, int[].class);
        method.setAccessible(true);
        Tracker previous = Tracker.current.get();
        Tracker.current.set(context);
        try {
            org.junit.jupiter.api.Assertions.assertThrows(InvocationTargetException.class,
                    () -> method.invoke(worker, 42L, new int[]{0, 128}));
            assertTrue(Thread.interrupted());
            assertFalse(first.isDone());
            method.invoke(worker, 42L, new int[]{0, 128});
            assertTrue(first.isDone());
            assertFalse(next.isDone());
        } finally {
            Thread.interrupted();
            if (previous == null) { Tracker.current.remove(); } else { Tracker.current.set(previous); }
        }
    }

    @Test
    void storePositionPreservesInterruptAndDoesNotRetryInterruptedWait() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        setRunning(defaultTracker, true);

        when(trackingClient.storePosition(eq("consumer"), any(), eq(42L))).thenReturn(new InterruptingFuture());

        Method method = DefaultTracker.class.getDeclaredMethod("storePosition", Long.class, int[].class);
        method.setAccessible(true);

        try {
            InvocationTargetException error = org.junit.jupiter.api.Assertions.assertThrows(
                    InvocationTargetException.class, () -> method.invoke(defaultTracker, 42L, new int[]{0, 128}));

            assertInstanceOf(io.fluxzero.sdk.tracking.TrackingException.class, error.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
            verify(trackingClient, times(1)).storePosition(eq("consumer"), any(), eq(42L));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void storePositionStopsQuietlyWhenInterruptedAfterShutdown() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        setRunning(defaultTracker, false);

        when(trackingClient.storePosition(eq("consumer"), any(), eq(42L))).thenReturn(new InterruptingFuture());

        Method method = DefaultTracker.class.getDeclaredMethod("storePosition", Long.class, int[].class);
        method.setAccessible(true);

        try {
            method.invoke(defaultTracker, 42L, new int[]{0, 128});

            assertTrue(Thread.currentThread().isInterrupted());
            verify(trackingClient, times(1)).storePosition(eq("consumer"), any(), eq(42L));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void clientControlledStorePositionUsesSentGuaranteeAndDoesNotWaitOrRetry() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .clientControlledIndex(true)
                .build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        CompletableFuture<Void> firstStorePosition = new CompletableFuture<>();
        setRunning(defaultTracker, true);

        when(trackingClient.storePosition(eq("consumer"), any(), anyLong(), eq(Guarantee.SENT))).thenReturn(
                firstStorePosition).thenThrow(new IllegalStateException("direct failure"));

        Method method = DefaultTracker.class.getDeclaredMethod("storePosition", Long.class, int[].class);
        method.setAccessible(true);

        assertDoesNotThrow(() -> method.invoke(defaultTracker, 41L, new int[]{0, 128}));
        assertDoesNotThrow(() -> method.invoke(defaultTracker, 42L, new int[]{0, 128}));
        assertDoesNotThrow(() -> firstStorePosition.completeExceptionally(new IllegalStateException("async failure")));

        verify(trackingClient, times(1)).storePosition(eq("consumer"), any(), eq(41L), eq(Guarantee.SENT));
        verify(trackingClient, times(1)).storePosition(eq("consumer"), any(), eq(42L), eq(Guarantee.SENT));
        verify(trackingClient, times(2)).storePosition(eq("consumer"), any(), anyLong(), eq(Guarantee.SENT));
        verify(trackingClient, never()).storePosition(eq("consumer"), any(), anyLong());
    }

    @Test
    void shutdownInterruptWhileFetchingStopsTrackerWithoutUncaughtException() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        when(trackingClient.disconnectTracker(anyString(), anyString(), eq(false), eq(Guarantee.STORED)))
                .thenAnswer(invocation -> {
                    assertFalse(currentThread().isInterrupted(), "Fetch interruption must not cancel cleanup delivery");
                    return CompletableFuture.completedFuture(null);
                });

        when(trackingClient.getPosition("consumer")).thenReturn(new Position(-1L));
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            fetching.countDown();
            releaseFetch.await();
            return null;
        });

        Thread trackerThread = new Thread(defaultTracker, "test-tracker");
        trackerThread.setUncaughtExceptionHandler((thread, error) -> uncaught.set(error));
        trackerThread.start();

        try {
            assertTrue(fetching.await(1, TimeUnit.SECONDS));
            defaultTracker.cancel();
            assertFalse(trackerThread.isAlive(), "Cancellation should await the interrupted fetch thread");
            assertNull(uncaught.get());
            verify(trackingClient).disconnectTracker("consumer", "trackerId", false, Guarantee.STORED);
        } finally {
            releaseFetch.countDown();
            defaultTracker.cancel();
            trackerThread.interrupt();
            assertTrue(trackerThread.join(Duration.ofSeconds(1)));
        }
    }

    @Test
    void clientClosureWhileFetchingStopsCancelledTrackerWithoutUncaughtException() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        Tracker tracker = new Tracker("trackerId", MessageType.EVENT, null, config, null);
        DefaultTracker defaultTracker = createTracker(trackingClient, config, tracker);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicReference<Throwable> uncaught = new AtomicReference<>();

        when(trackingClient.getPosition("consumer")).thenReturn(new Position(-1L));
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            fetching.countDown();
            try {
                releaseFetch.await();
                return null;
            } catch (InterruptedException ignored) {
                throw new ExecutionException(
                        new IllegalStateException("Cannot provide session. This client has closed"));
            }
        });

        Thread trackerThread = new Thread(defaultTracker, "test-tracker");
        trackerThread.setUncaughtExceptionHandler((thread, error) -> uncaught.set(error));
        trackerThread.start();

        try {
            assertTrue(fetching.await(1, TimeUnit.SECONDS));
            defaultTracker.cancel();
            assertFalse(trackerThread.isAlive(), "Cancellation should await the failed fetch thread");
            assertNull(uncaught.get());
        } finally {
            releaseFetch.countDown();
            defaultTracker.cancel();
            trackerThread.interrupt();
            assertTrue(trackerThread.join(Duration.ofSeconds(1)));
        }
    }

    @Test
    void aRegistrationWithoutWorkersIsNotRunning() {
        var config = ConsumerConfiguration.builder().name("empty").threads(0).build();
        var group = assertInstanceOf(DefaultTracker.TrackerRegistration.class,
                                     DefaultTracker.start(messages -> {}, config, trackingClient()));
        assertFalse(group.isRunning());
        group.cancel();
        assertFalse(group.isRunning());
    }

    @Test
    void cancellationBoundsBlockedFetchesAndProcessingWithOneDeadline() throws Exception {
        TrackingClient trackingClient = trackingClient();
        io.fluxzero.sdk.tracking.BatchInterceptor interceptor = mock(io.fluxzero.sdk.tracking.BatchInterceptor.class);
        when(interceptor.intercept(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").threads(3)
                .batchInterceptor(interceptor).build();
        CountDownLatch fetching = new CountDownLatch(2);
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch releaseWork = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger activeFetches = new AtomicInteger();
        AtomicBoolean interruptedProcessing = new AtomicBoolean();
        List<Thread> workers = new java.util.concurrent.CopyOnWriteArrayList<>();
        SerializedMessage message = mock(SerializedMessage.class);
        when(message.getIndex()).thenReturn(1L);
        when(trackingClient.storePosition(eq("consumer"), any(), eq(1L)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            workers.add(currentThread());
            if (reads.getAndIncrement() == 0) {
                return new MessageBatch(new int[]{0, 64}, List.of(message), 1L, Position.newPosition(), true);
            }
            activeFetches.incrementAndGet();
            fetching.countDown();
            try {
                while (releaseWork.getCount() > 0L) {
                    try {
                        releaseWork.await();
                    } catch (InterruptedException ignored) {
                        // Deliberately emulate a custom client that ignores cancellation.
                    }
                }
                return null;
            } finally {
                activeFetches.decrementAndGet();
            }
        });

        Registration registration = DefaultTracker.start(messages -> {
            processing.countDown();
            try {
                releaseWork.await();
            } catch (InterruptedException e) {
                interruptedProcessing.set(true);
                currentThread().interrupt();
            }
        }, config, trackingClient);
        try {
            assertTrue(fetching.await(1, TimeUnit.SECONDS));
            assertTrue(processing.await(1, TimeUnit.SECONDS));
            var group = assertInstanceOf(DefaultTracker.TrackerRegistration.class, registration);
            assertTrue(group.isRunning());
            try (var cancellation = new io.fluxzero.common.TestTask(registration::cancel, releaseWork::countDown)) {
                cancellation.awaitCompletion(Duration.ofMillis(1_800));
                assertFalse(group.isRunning());
                assertEquals(2, activeFetches.get(), "Both fetches must still be blocked");
                verify(interceptor, never()).shutdown(any());
                assertFalse(interruptedProcessing.get(), "Cancellation must not interrupt an active handler");
                verify(trackingClient, never()).storePosition(eq("consumer"), any(), eq(1L));
                verify(trackingClient, never()).disconnectTerminatedTracker(anyString(), anyString(), any());
            }
        } finally {
            releaseWork.countDown();
            registration.cancel();
            for (Thread worker : workers) {
                assertTrue(worker.join(Duration.ofSeconds(1)), "Released tracker must terminate");
            }
        }
        assertEquals(0, activeFetches.get());
        verify(trackingClient).storePosition(eq("consumer"), any(), eq(1L));
        verify(trackingClient, times(3)).disconnectTerminatedTracker(anyString(), anyString(), any());
        verify(interceptor, times(3)).shutdown(any());
    }

    @Test
    void requestsCancellationOfAllParallelTrackersBeforeAwaitingCurrentBatch() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder()
                .name("consumer")
                .threads(2)
                .build();
        AtomicInteger reads = new AtomicInteger();
        AtomicReference<String> processingTrackerId = new AtomicReference<>();
        CountDownLatch processingFirstBatch = new CountDownLatch(1);
        CountDownLatch releaseFirstBatch = new CountDownLatch(1);
        CountDownLatch secondTrackerFetching = new CountDownLatch(1);
        CountDownLatch secondTrackerInterrupted = new CountDownLatch(1);
        CountDownLatch releaseSecondFetch = new CountDownLatch(1);
        SerializedMessage message = mock(SerializedMessage.class);
        when(message.getIndex()).thenReturn(1L);
        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            if (reads.getAndIncrement() == 0) {
                processingTrackerId.set(invocation.getArgument(0));
                return new MessageBatch(new int[]{0, 64}, List.of(message), 1L, Position.newPosition(), true);
            }
            secondTrackerFetching.countDown();
            try {
                releaseSecondFetch.await();
                return null;
            } catch (InterruptedException e) {
                secondTrackerInterrupted.countDown();
                throw e;
            }
        });
        when(trackingClient.storePosition(eq("consumer"), any(), eq(1L))).thenReturn(
                CompletableFuture.completedFuture(null));

        Registration registration = DefaultTracker.start(messages -> {
            processingFirstBatch.countDown();
            try {
                releaseFirstBatch.await();
            } catch (InterruptedException e) {
                currentThread().interrupt();
            }
        }, config, trackingClient);

        try {
            assertTrue(processingFirstBatch.await(1, TimeUnit.SECONDS));
            assertTrue(secondTrackerFetching.await(1, TimeUnit.SECONDS));
            try (var cancellation = new io.fluxzero.common.TestTask(registration::cancel, () -> {
                releaseFirstBatch.countDown();
                releaseSecondFetch.countDown();
            })) {
                assertTrue(secondTrackerInterrupted.await(1, TimeUnit.SECONDS),
                       "The idle tracker should stop fetching while another tracker finishes its batch");
                cancellation.awaitBlockedIn(DefaultTracker.class, "awaitCancellation", Duration.ofSeconds(1));
                verify(trackingClient, never()).storePosition(eq("consumer"), any(), eq(1L));
                releaseFirstBatch.countDown();
                cancellation.awaitCompletion(Duration.ofSeconds(1));
                var order = org.mockito.Mockito.inOrder(trackingClient);
                order.verify(trackingClient).storePosition(eq("consumer"), any(), eq(1L));
                order.verify(trackingClient).disconnectTracker(
                        eq("consumer"), eq(processingTrackerId.get()), eq(false), eq(Guarantee.STORED));
                verify(trackingClient, times(2)).disconnectTracker(
                        eq("consumer"), anyString(), eq(false), eq(Guarantee.STORED));
            }
        } finally {
            releaseFirstBatch.countDown();
            releaseSecondFetch.countDown();
            registration.cancel();
        }
    }

    @Test
    void currentTrackerRegistrationStopsOnlyThatTrackerAndKeepsItsBatchPosition() throws Exception {
        assertTrue(DefaultTracker.currentTracker().isEmpty(), "No tracker runs on the test thread");
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").threads(2).build();
        AtomicInteger reads = new AtomicInteger();
        AtomicReference<String> stoppedTrackerId = new AtomicReference<>();
        AtomicInteger readsByStoppedTracker = new AtomicInteger();
        CountDownLatch otherTrackerFetching = new CountDownLatch(1);
        CountDownLatch otherTrackerInterrupted = new CountDownLatch(1);
        CountDownLatch releaseOtherFetch = new CountDownLatch(1);
        CountDownLatch stoppedTrackerDisconnected = new CountDownLatch(1);
        SerializedMessage message = mock(SerializedMessage.class);
        when(message.getIndex()).thenReturn(1L);
        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            if (reads.getAndIncrement() == 0) {
                stoppedTrackerId.set(invocation.getArgument(0));
                return new MessageBatch(new int[]{0, 64}, List.of(message), 1L, Position.newPosition(), true);
            }
            if (invocation.getArgument(0).equals(stoppedTrackerId.get())) {
                readsByStoppedTracker.incrementAndGet();
            }
            otherTrackerFetching.countDown();
            try {
                releaseOtherFetch.await();
                return null;
            } catch (InterruptedException e) {
                otherTrackerInterrupted.countDown();
                throw e;
            }
        });
        when(trackingClient.storePosition(eq("consumer"), any(), eq(1L))).thenReturn(
                CompletableFuture.completedFuture(null));
        org.mockito.Mockito.doAnswer(invocation -> {
            if (invocation.getArgument(1).equals(stoppedTrackerId.get())) {
                stoppedTrackerDisconnected.countDown();
            }
            return CompletableFuture.completedFuture(null);
        }).when(trackingClient).disconnectTracker(anyString(), anyString(), eq(false), any());

        Registration registration = DefaultTracker.start(
                messages -> DefaultTracker.currentTracker().orElseThrow().cancel(), config, trackingClient);
        try {
            assertTrue(otherTrackerFetching.await(1, TimeUnit.SECONDS));
            assertTrue(stoppedTrackerDisconnected.await(1, TimeUnit.SECONDS));
            var order = org.mockito.Mockito.inOrder(trackingClient);
            order.verify(trackingClient).storePosition(eq("consumer"), any(), eq(1L));
            order.verify(trackingClient).disconnectTracker(
                    eq("consumer"), eq(stoppedTrackerId.get()), eq(false), eq(Guarantee.STORED));
            assertEquals(0, readsByStoppedTracker.get(), "A stopped tracker fetches no further batch");
            assertEquals(1, otherTrackerInterrupted.getCount(), "The other tracker keeps fetching");
            verify(trackingClient, times(1)).disconnectTracker(anyString(), anyString(), eq(false), any());
        } finally {
            releaseOtherFetch.countDown();
            registration.cancel();
        }
    }

    @Test
    void delayedDeliveryDoesNotBlockIndependentTrackerPosition() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").threads(2).build();
        AtomicInteger reads = new AtomicInteger();
        CompletableFuture<Void> delivery = new CompletableFuture<>();
        CountDownLatch slowPublished = new CountDownLatch(1);
        CountDownLatch independentCommitted = new CountDownLatch(1);
        CountDownLatch slowCommitted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenAnswer(invocation -> {
            int read = reads.getAndIncrement();
            if (read < 2) {
                SerializedMessage message = mock(SerializedMessage.class);
                when(message.getIndex()).thenReturn(read + 1L);
                return new MessageBatch(new int[]{read * 64, (read + 1) * 64}, List.of(message), read + 1L,
                                        Position.newPosition(), true);
            }
            releaseFetch.await();
            return null;
        });
        when(trackingClient.storePosition(eq("consumer"), any(), anyLong())).thenAnswer(invocation -> {
            if ((long) invocation.getArgument(2) == 1L) {
                slowCommitted.countDown();
            } else {
                independentCommitted.countDown();
            }
            return CompletableFuture.completedFuture(null);
        });
        Registration registration = DefaultTracker.start(messages -> AsyncCompletionScope.runAndAwaitBeforeCommit(() -> {
            if (messages.getFirst().getIndex() == 1L) {
                AsyncCompletionScope.register(delivery);
                slowPublished.countDown();
            }
        }), config, trackingClient);
        try {
            assertTrue(slowPublished.await(1, TimeUnit.SECONDS));
            assertTrue(independentCommitted.await(1, TimeUnit.SECONDS));
            assertEquals(1L, slowCommitted.getCount());
            verify(trackingClient, never()).storePosition(eq("consumer"), any(), eq(1L));
            delivery.complete(null);
            assertTrue(slowCommitted.await(1, TimeUnit.SECONDS));
        } finally {
            delivery.complete(null);
            releaseFetch.countDown();
            registration.cancel();
        }
    }

    @Test
    void failedDeliveryAndBatchAbortDoNotCommitSuccessfulPrefix() throws Exception {
        TrackingClient trackingClient = trackingClient();
        ConsumerConfiguration config = ConsumerConfiguration.builder().name("consumer").build();
        SerializedMessage first = mock(SerializedMessage.class);
        SerializedMessage second = mock(SerializedMessage.class);
        when(first.getIndex()).thenReturn(1L);
        when(second.getIndex()).thenReturn(2L);
        when(trackingClient.getMessageType()).thenReturn(MessageType.EVENT);
        when(trackingClient.readAndWait(anyString(), any(), same(config))).thenReturn(
                new MessageBatch(new int[]{0, 128}, List.of(first, second), 2L, Position.newPosition(), true));
        Registration registration = DefaultTracker.start(messages -> AsyncCompletionScope.runAndAwaitBeforeCommit(() -> {
            AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalStateException("append failed")));
            throw new BatchProcessingException(2L);
        }), config, trackingClient);
        try {
            verify(trackingClient, timeout(1000)).disconnectTracker(eq("consumer"), anyString(), eq(false), eq(io.fluxzero.common.Guarantee.DEFAULT));
            verify(trackingClient, never()).storePosition(anyString(), any(), anyLong());
        } finally {
            registration.cancel();
        }
    }

    private static TrackingClient trackingClient() {
        var result = mock(TrackingClient.class);
        org.mockito.Mockito.doCallRealMethod().when(result)
                .disconnectTerminatedTracker(anyString(), anyString(), any());
        return result;
    }

    @SuppressWarnings("unchecked")
    private static DefaultTracker createTracker(TrackingClient trackingClient, ConsumerConfiguration config,
                                                Tracker tracker) throws Exception {
        Constructor<DefaultTracker> constructor = DefaultTracker.class.getDeclaredConstructor(
                java.util.function.Consumer.class, ConsumerConfiguration.class, Tracker.class, TrackingClient.class, io.fluxzero.common.Guarantee.class);
        constructor.setAccessible(true);
        return constructor.newInstance((java.util.function.Consumer<List<io.fluxzero.common.api.SerializedMessage>>) m -> {
        }, config, tracker, trackingClient, io.fluxzero.common.Guarantee.DEFAULT);
    }

    private static void setRunning(DefaultTracker tracker, boolean value) throws Exception {
        Field field = DefaultTracker.class.getDeclaredField("running");
        field.setAccessible(true);
        ((AtomicBoolean) field.get(tracker)).set(value);
    }

    private static class InterruptingFuture extends CompletableFuture<Void> {
        @Override
        public Void get() throws InterruptedException {
            throw new InterruptedException("stop");
        }
    }
}
