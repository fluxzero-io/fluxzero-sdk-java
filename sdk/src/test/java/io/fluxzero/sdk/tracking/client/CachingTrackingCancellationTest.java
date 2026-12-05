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
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.ShutdownStatus;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.registry.ConsumerBlueprint;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CachingTrackingCancellationTest {
    @Test
    void legacyBlueprintConsumersKeepTheSharedCacheAndSwitchWhenSupportChanges() throws Exception {
        var delegate = delegate();
        var supported = new AtomicBoolean();
        when(delegate.supportsConsumerFiltering()).thenAnswer(ignored -> supported.get());
        var filler = mock(Registration.class);
        try (var blueprint = new ConsumerBlueprint(new JacksonSerializer(), ConsumerFilter::unrestricted,
                                                    new AtomicLong()::incrementAndGet);
             var client = new CachingTrackingClient(delegate, 128);
             var trackers = mockStatic(DefaultTracker.class)) {
            trackers.when(() -> DefaultTracker.start(any(), any(ConsumerConfiguration.class), same(delegate)))
                    .thenReturn(filler);
            var first = ConsumerConfiguration.builder().name("first").consumerBlueprint(blueprint)
                    .maxFetchSize(1).maxWaitDuration(Duration.ZERO).build();
            var second = first.toBuilder().name("second").build();
            for (var config : List.of(first, second)) {
                when(delegate.claimSegment("tracker", 10L, config))
                        .thenReturn(CompletableFuture.completedFuture(claim(10)));
                when(delegate.read("tracker", 10L, config)).thenReturn(CompletableFuture.completedFuture(
                        new MessageBatch(new int[]{0, 128}, List.of(), null, Position.newPosition(), true)));
            }
            client.cacheNewMessages(List.of(message(10), message(11)));
            assertEquals(11L, client.read("tracker", 10L, first).join().getMessages().getFirst().getIndex());
            assertEquals(11L, client.read("tracker", 10L, second).join().getMessages().getFirst().getIndex());
            verify(delegate, never()).read(anyString(), any(), any());
            supported.set(true);
            client.read("tracker", 10L, first).join();
            verify(filler, never()).cancel();
            client.read("tracker", 10L, second).join();
            verify(filler, never()).cancel();
            // Prefetch remains continuous across the upgrade, retaining the interval needed after a downgrade.
            client.cacheNewMessages(List.of(message(12)));
            verify(delegate).read("tracker", 10L, first);
            verify(delegate).read("tracker", 10L, second);
            supported.set(false);
            client.cacheNewMessages(List.of(message(13)));
            var resumed = first.toBuilder().maxFetchSize(3).build();
            when(delegate.claimSegment("tracker", 10L, resumed))
                    .thenReturn(CompletableFuture.completedFuture(claim(10)));
            assertEquals(List.of(11L, 12L, 13L), client.read("tracker", 10L, resumed).join().getMessages().stream()
                    .map(SerializedMessage::getIndex).toList());
            trackers.verify(() -> DefaultTracker.start(any(), any(ConsumerConfiguration.class), same(delegate)), times(1));
        }
        verify(filler).cancel();
    }

    @Test
    void terminalReleaseStopsAnIdleLocalCacheWait() throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").maxFetchSize(1).build();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(CompletableFuture.completedFuture(claim(10)));
        try (var client = new ObservingClient(delegate)) {
            client.cacheNewMessages(List.of(message(10)));
            var reading = client.read("tracker", 10L, config);
            Thread waiter = client.waiters.poll(2, TimeUnit.SECONDS);
            assertNotNull(waiter);
            try {
                client.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED)
                        .get(1, TimeUnit.SECONDS);
                assertTrue(reading.isDone());
                assertTrue(waiter.join(Duration.ofSeconds(1)), "The abandoned local cache worker must stop");
            } finally {
                waiter.interrupt();
                waiter.join(Duration.ofSeconds(2));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void terminalReleaseWaitsForLateClaimWithoutStartingAnotherWaitOrFallback(boolean cachedPosition) throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        var claim = new CompletableFuture<ClaimSegmentResult>();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(claim);
        try (var client = new ObservingClient(delegate)) {
            client.cacheNewMessages(List.of(message(10)));
            var reading = client.read("tracker", 10L, config);
            var cancellation = client.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            assertFalse(cancellation.isDone());
            assertFalse(claim.isCancelled(), "Remote acquisition must finish before final release");
            verify(delegate).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            claim.complete(cachedPosition ? claim(10)
                    : new ClaimSegmentResult(1, Position.newPosition(), new int[]{0, 128}));
            cancellation.get(1, TimeUnit.SECONDS);
            assertTrue(reading.isCompletedExceptionally());
            assertTrue(client.waiters.isEmpty());
            verify(delegate, never()).read(anyString(), any(), any());
            verify(delegate, times(2)).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            // Completed reads are no longer retained as pending acquisitions.
            client.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED).get(1, TimeUnit.SECONDS);
            verify(delegate, times(3)).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
        }
    }

    @Test
    void cancellationDoesNotAffectOtherTrackersOrLaterReads() throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").maxFetchSize(1).build();
        when(delegate.claimSegment(anyString(), eq(10L), eq(config)))
                .thenAnswer(ignored -> CompletableFuture.completedFuture(claim(10)));
        try (var client = new ObservingClient(delegate)) {
            client.cacheNewMessages(List.of(message(10)));
            var abandoned = client.read("abandoned", 10L, config);
            Thread abandonedWaiter = client.waiters.poll(2, TimeUnit.SECONDS);
            assertNotNull(abandonedWaiter);
            var active = client.read("active", 10L, config);
            Thread activeWaiter = client.waiters.poll(2, TimeUnit.SECONDS);
            assertNotNull(activeWaiter);
            client.disconnectTerminatedTracker("consumer", "abandoned", Guarantee.STORED).get(1, TimeUnit.SECONDS);
            assertTrue(abandoned.isCompletedExceptionally());
            assertFalse(active.isDone());
            var next = message(11);
            client.cacheNewMessages(List.of(next));
            assertEquals(List.of(next), active.get(1, TimeUnit.SECONDS).getMessages());
            assertEquals(List.of(next), client.read("abandoned", 10L, config)
                    .get(1, TimeUnit.SECONDS).getMessages());
            assertTrue(abandonedWaiter.join(Duration.ofSeconds(1)));
            assertTrue(activeWaiter.join(Duration.ofSeconds(1)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingClientOrCancelingReadStopsItsLocalWorker(boolean closeClient) throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(CompletableFuture.completedFuture(claim(10)));
        try (var client = new ObservingClient(delegate)) {
            client.cacheNewMessages(List.of(message(10)));
            var reading = client.read("tracker", 10L, config);
            Thread worker = client.waiters.poll(2, TimeUnit.SECONDS);
            assertNotNull(worker);
            try {
                if (closeClient) {
                    client.close();
                } else {
                    reading.cancel(true);
                }
                assertTrue(reading.isCompletedExceptionally());
                assertTrue(worker.join(Duration.ofSeconds(1)));
            } finally {
                worker.interrupt();
            }
        }
    }

    @Test
    void terminalCancellationDuringProtectedWaitHookCancelsItsReturnedWait() throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        var claim = new CompletableFuture<ClaimSegmentResult>();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(claim);
        var hookEntered = new CountDownLatch(1);
        var returnWait = new CountDownLatch(1);
        var localWait = new CompletableFuture<MessageBatch>();
        try (var client = new CachingTrackingClient(delegate, 10) {
            @Override
            protected CompletableFuture<MessageBatch> waitForCachedBatch(
                    ConsumerConfiguration config, long minIndex, ClaimSegmentResult claim, Instant deadline) {
                hookEntered.countDown();
                try {
                    assertTrue(returnWait.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return localWait;
            }
        }) {
            client.cacheNewMessages(List.of(message(10)));
            var reading = client.read("tracker", 10L, config);
            try (var completing = new io.fluxzero.common.TestTask(() -> claim.complete(claim(10)),
                                                                 returnWait::countDown)) {
                assertTrue(hookEntered.await(2, TimeUnit.SECONDS));
                var cancellation = client.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
                assertFalse(cancellation.isDone());
                returnWait.countDown();
                completing.awaitCompletion(Duration.ofSeconds(2));
                cancellation.get(1, TimeUnit.SECONDS);
                assertTrue(localWait.isCancelled());
                assertTrue(reading.isCompletedExceptionally());
                verify(delegate, times(2)).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            }
        }
    }

    @Test
    void closeDuringLocalWaitPublicationStillStopsTheWorker() throws Exception {
        var delegate = delegate();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(CompletableFuture.completedFuture(claim(10)));
        var publishWait = new CountDownLatch(1);
        try (var client = new ObservingClient(delegate) {
            @Override
            protected CompletableFuture<MessageBatch> waitForCachedBatch(
                    ConsumerConfiguration config, long minIndex, ClaimSegmentResult claim, Instant deadline) {
                var result = super.waitForCachedBatch(config, minIndex, claim, deadline);
                try {
                    assertTrue(publishWait.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return result;
            }
        }) {
            client.cacheNewMessages(List.of(message(10)));
            var result = new AtomicReference<CompletableFuture<MessageBatch>>();
            try (var reading = new io.fluxzero.common.TestTask(
                    () -> result.set(client.read("tracker", 10L, config)), publishWait::countDown)) {
                Thread worker = client.waiters.poll(2, TimeUnit.SECONDS);
                assertNotNull(worker);
                try {
                    client.close();
                    publishWait.countDown();
                    reading.awaitCompletion(Duration.ofSeconds(2));
                    assertTrue(result.get().isCompletedExceptionally());
                    assertTrue(worker.join(Duration.ofSeconds(1)));
                } finally {
                    worker.interrupt();
                }
            }
        }
    }

    @Test
    void closeCancelsCacheFillerRegistrationPublishedAfterShutdown() throws Exception {
        var delegate = delegate();
        var enteringStart = new CountDownLatch(1);
        var finishStart = new CountDownLatch(1);
        var registration = mock(Registration.class);
        var config = ConsumerConfiguration.builder().name("consumer").build();
        when(delegate.read("tracker", null, config)).thenReturn(CompletableFuture.completedFuture(
                new MessageBatch(new int[]{0, 128}, List.of(), null, Position.newPosition(), true)));
        try (var client = new CachingTrackingClient(delegate, 10);
             var reading = new io.fluxzero.common.TestTask(() -> {
                 try (var trackers = mockStatic(DefaultTracker.class)) {
                     trackers.when(() -> DefaultTracker.start(any(), any(ConsumerConfiguration.class), same(delegate)))
                             .thenAnswer(ignored -> {
                                 enteringStart.countDown();
                                 assertTrue(finishStart.await(2, TimeUnit.SECONDS));
                                 return registration;
                             });
                     client.read("tracker", null, config);
                 }
             }, finishStart::countDown)) {
            assertTrue(enteringStart.await(2, TimeUnit.SECONDS));
            client.close();
            verify(registration, never()).cancel();
            finishStart.countDown();
            reading.awaitCompletion(Duration.ofSeconds(2));
            verify(registration).cancel();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cacheFillerRemainsAvailableForContinuationsIncludingLazyStartDuringDrain(boolean lazy) throws Exception {
        var delegate = delegate();
        var client = spy(LocalClient.newInstance(null));
        var app = DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .build(client);
        app.withClock(Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        long seed = app.apply(fc -> IndexUtils.indexForCurrentTime()) + 1;
        var root = new CompletableFuture<String>();
        app.registerHandlers(new Object() {
            @LocalHandler @HandleCommand CompletableFuture<String> handle(String ignored) { return root; }
        });
        var reads = new LinkedBlockingQueue<CompletableFuture<MessageBatch>>();
        when(delegate.read(anyString(), any(), any())).thenAnswer(invocation -> {
            var result = new CompletableFuture<MessageBatch>();
            reads.add(result);
            return result;
        });
        doAnswer(invocation -> delegate.read(invocation.getArgument(0), invocation.getArgument(1),
                                               invocation.getArgument(2)).get())
                .when(delegate).readAndWait(anyString(), any(), any());
        when(delegate.claimSegment(anyString(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(claim(seed)));
        when(delegate.storePosition(anyString(), any(), anyLong(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        var fetchEntered = new CountDownLatch(1);
        var allowCacheRead = new CountDownLatch(lazy ? 1 : 0);
        var cache = spy(new ObservingClient(delegate));
        doAnswer(invocation -> {
            var config = (ConsumerConfiguration) invocation.getArgument(2);
            if (config.getName().equals("continuation")) {
                fetchEntered.countDown();
                assertTrue(allowCacheRead.await(5, TimeUnit.SECONDS));
            }
            return app.apply(fc -> {
                try {
                    return cache.read(invocation.getArgument(0), invocation.getArgument(1), config).get();
                } catch (Exception e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            });
        }).when(cache).readAndWait(anyString(), any(), any());
        doReturn(client).when(client).forNamespace(any());
        doReturn(cache).when(client).getTrackingClient(MessageType.EVENT, null);
        cache.cacheNewMessages(List.of(message(seed)));
        app.beforeShutdown(cache::close);
        var response = app.commandGateway().send("accepted");
        Registration registration = Registration.noOp();
        try {
            registration = DefaultTracker.start(messages -> root.complete("continued"), MessageType.EVENT,
                    ConsumerConfiguration.builder().name("continuation").minIndex(seed + 1).maxFetchSize(1)
                            .shutdownContinuation(true).build(), app);
            assertTrue(fetchEntered.await(5, TimeUnit.SECONDS));
            CompletableFuture<MessageBatch> read = lazy ? null : reads.poll(5, TimeUnit.SECONDS);
            if (!lazy) {
                assertNotNull(read);
                assertNotNull(cache.waiters.poll(5, TimeUnit.SECONDS));
            }
            var stopping = app.shutdown().toCompletableFuture();
            assertEquals(ShutdownStatus.Phase.DRAINING, app.shutdownStatus().phase());
            if (lazy) {
                assertTrue(reads.isEmpty());
                allowCacheRead.countDown();
                read = reads.poll(5, TimeUnit.SECONDS);
                assertNotNull(read, "Transport infrastructure must be allowed to start during drain");
            }
            read.complete(new MessageBatch(new int[]{0, 128}, List.of(message(seed + 1)), seed + 1,
                                           new Position(new int[]{0, 128}, seed), true));
            assertEquals("continued", response.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
            verify(delegate, never()).read(anyString(), any(), argThat(c -> c.getName().equals("continuation")));
        } finally {
            allowCacheRead.countDown();
            root.complete("cleanup");
            reads.forEach(future -> future.cancel(true));
            registration.cancel();
            cache.close();
            app.close(true);
        }
    }

    private static TrackingClient delegate() {
        var delegate = mock(TrackingClient.class);
        when(delegate.getMessageType()).thenReturn(MessageType.EVENT);
        when(delegate.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> new CompletableFuture<>().get());
        when(delegate.disconnectTerminatedTracker(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        return delegate;
    }

    private static ClaimSegmentResult claim(long index) {
        return new ClaimSegmentResult(1, new Position(new int[]{0, 128}, index), new int[]{0, 128});
    }

    private static SerializedMessage message(long index) {
        var result = mock(SerializedMessage.class);
        when(result.getIndex()).thenReturn(index);
        when(result.getSegment()).thenReturn(0);
        return result;
    }

    private static class ObservingClient extends CachingTrackingClient {
        final LinkedBlockingQueue<Thread> waiters = new LinkedBlockingQueue<>();
        ObservingClient(TrackingClient delegate) { super(delegate, 10); }
        @Override
        protected MessageBatch doWaitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                                    ClaimSegmentResult claim, Instant deadline) throws InterruptedException {
            waiters.add(Thread.currentThread());
            return super.doWaitForCachedBatch(config, minIndex, claim, deadline);
        }
    }

    @Test
    void terminalReleaseWaitsForAnAlreadyStartedFallbackRead() throws Exception {
        var delegate = mock(TrackingClient.class);
        when(delegate.getMessageType()).thenReturn(MessageType.EVENT);
        when(delegate.readAndWait(anyString(), any(), any())).thenAnswer(invocation -> new CompletableFuture<>().get());
        var claim = new CompletableFuture<ClaimSegmentResult>();
        var fallback = new CompletableFuture<MessageBatch>();
        var config = ConsumerConfiguration.builder().name("consumer").build();
        when(delegate.claimSegment("tracker", 10L, config)).thenReturn(claim);
        when(delegate.read("tracker", 10L, config)).thenReturn(fallback);
        when(delegate.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED))
                .thenReturn(CompletableFuture.completedFuture(null));
        try (var client = new CachingTrackingClient(delegate, 10)) {
            var cached = mock(SerializedMessage.class);
            when(cached.getIndex()).thenReturn(10L);
            when(cached.getSegment()).thenReturn(0);
            client.cacheNewMessages(List.of(cached));
            var reading = client.read("tracker", 10L, config);
            claim.complete(new ClaimSegmentResult(1, Position.newPosition(), new int[]{0, 128}));
            verify(delegate).read("tracker", 10L, config);
            var cancellation = client.disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            verify(delegate).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
            assertFalse(cancellation.isDone());
            assertFalse(fallback.isCancelled());
            var empty = new MessageBatch(new int[]{0, 128}, List.of(), null, Position.newPosition(), true);
            try (var closing = new io.fluxzero.common.TestTask(client::close, () -> fallback.complete(empty))) {
                closing.awaitBlockedIn(io.fluxzero.sdk.common.ClientUtils.class, "waitForResults", java.time.Duration.ofSeconds(1));
                verify(delegate, never()).close();
                fallback.complete(empty);
                closing.awaitCompletion(java.time.Duration.ofSeconds(2));
                verify(delegate).close();
            }
            assertTrue(reading.isDone());
            assertTrue(cancellation.isDone());
            verify(delegate, times(2)).disconnectTerminatedTracker("consumer", "tracker", Guarantee.STORED);
        }
    }
}
