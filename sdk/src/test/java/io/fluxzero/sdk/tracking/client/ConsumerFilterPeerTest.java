/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.DirectExecutorService;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.Command;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.VoidResult;
import io.fluxzero.common.api.tracking.DisconnectTracker;
import io.fluxzero.common.api.tracking.StorePosition;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.RequestBatch;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.api.tracking.Read;
import io.fluxzero.common.api.tracking.ReadResult;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.common.websocket.WebsocketCloseReason;
import io.fluxzero.sdk.common.websocket.WebsocketConnector;
import io.fluxzero.sdk.common.websocket.WebsocketSession;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.registry.ConsumerBlueprint;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.common.MessageType.EVENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ConsumerFilterPeerTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualAndClientControlledPositionsStayOnOrdinarySessions(boolean manual) throws Exception {
        var owner = owner(1, 1);
        try (var client = new PeerClient(owner, List.of(true, true))) {
            var ordinary = client.peers.getFirst();
            var config = ConsumerConfiguration.builder().name("nonblocking").threads(1)
                    .storePositionManually(manual).clientControlledIndex(!manual).build();
            var worker = DefaultTracker.start(messages -> DefaultTracker.currentTracker().orElseThrow().cancel(),
                                              config, client);
            try {
                ordinary.acknowledge(ordinary.nextRead(), progress(10, false));
                Read second = ordinary.nextRead();
                assertEquals(10L, second.getLastIndex());
                var message = new SerializedMessage(new Data<>(new byte[0], "Hit", 0, Data.JSON_FORMAT),
                                                    Metadata.empty(), "last", System.currentTimeMillis());
                message.setIndex(11L);
                ordinary.acknowledge(second, new MessageBatch(new int[]{0, 128}, List.of(message), 11L,
                                                              Position.newPosition(), false));
                if (!manual) {
                    for (int i = 0; i < 2; i++) {
                        var store = assertInstanceOf(StorePosition.class, ordinary.commands.poll(2, TimeUnit.SECONDS));
                        assertEquals(Guarantee.SENT, store.getGuarantee());
                        assertEquals(10L + i, store.getLastIndex());
                    }
                }
                var disconnect = ordinary.commands.poll(2, TimeUnit.SECONDS);
                assertInstanceOf(DisconnectTracker.class, disconnect);
                ordinary.confirm(disconnect);
                assertEquals(1, client.connections.get());
                assertTrue(client.peers.getLast().reads.isEmpty());
            } finally {
                worker.cancel();
            }
        } finally { owner.shutDown(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closedPreferredPeerFallsBackOnceWithSameRequestAndCursor(boolean beforeAdmission) throws Exception {
        var owner = owner(1, 1);
        try (var client = new PeerClient(owner, List.of(true, true))) {
            var ordinary = client.peers.getFirst();
            var replay = client.peers.getLast();
            var read = new Read(EVENT, "consumer", "tracker", 10, 60_000L, null, false, false, false, false, 77L, null);
            var pending = client.sendOnExtraPeer(read, beforeAdmission);
            if (!beforeAdmission) {
                assertEquals(read.getRequestId(), replay.nextRead().getRequestId());
                assertTrue(ordinary.reads.isEmpty());
                client.closePeer(replay);
            }
            Read recovered = ordinary.nextRead();
            assertEquals(read.getRequestId(), recovered.getRequestId());
            assertEquals(77L, recovered.getLastIndex());
            assertEquals("tracker", recovered.getTrackerId());
            ordinary.acknowledge(recovered, progress(78, true));
            assertEquals(78L, pending.get(2, TimeUnit.SECONDS).getMessageBatch().getLastIndex());
            assertTrue(replay.reads.isEmpty());
            assertTrue(ordinary.reads.isEmpty());
        } finally { owner.shutDown(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replayFollowsStoredProgressAndRefreshesTheOwningPeer(boolean supportsFiltering) throws Exception {
        var owner = owner(1, 1);
        var type = new AtomicReference<>("Before");
        try (var client = new PeerClient(owner, List.of(true, supportsFiltering));
             var blueprint = blueprint(type);
             var executor = Executors.newSingleThreadExecutor()) {
            var config = ConsumerConfiguration.builder().name("consumer").threads(1).consumerBlueprint(blueprint).build();
            var ordinary = client.peers.getFirst();
            var replay = client.peers.getLast();
            var worker = DefaultTracker.start(messages -> DefaultTracker.currentTracker().orElseThrow().cancel(),
                                              config, client);
            try {
                Read first = ordinary.nextRead();
                client.delayConnection = true;
                ordinary.acknowledge(first, progress(10, false));
                StorePosition store = ordinary.nextStore(10);
                assertEquals(1, client.connections.get());
                assertTrue(ordinary.reads.isEmpty());
                ordinary.confirm(store);
                assertTrue(client.connecting.await(2, TimeUnit.SECONDS));
                // No wait for the extra handshake, including inside the blueprint ordering boundary.
                Read fallback = ordinary.nextRead();
                assertEquals(10L, fallback.getLastIndex());
                client.resume.countDown();
                client.awaitPeers(2);
                ordinary.acknowledge(fallback, progress(20, false));
                ordinary.confirm(ordinary.nextStore(20));
                Read request = replay.nextRead();
                assertEquals(20L, request.getLastIndex());
                assertEquals(first.getTrackerId(), request.getTrackerId());
                if (supportsFiltering) {
                    assertTrue(request.getConsumerFilter().referenceOnly());
                    Read recovery = replay.nextRead();
                    assertFalse(recovery.getConsumerFilter().referenceOnly());
                    assertEquals(0, recovery.getMaxTimeout());
                    assertEquals(request.getTrackerId(), recovery.getTrackerId());
                    assertEquals(request.getLastIndex(), recovery.getLastIndex());
                    // The peer answers recovery with an empty caught-up batch.
                    Read resumed = ordinary.nextRead();
                    ordinary.acknowledge(resumed, progress(30, false));
                    ordinary.confirm(ordinary.nextStore(30));
                    request = replay.nextRead();
                    assertEquals(30L, request.getLastIndex());
                    type.set("After");
                    var refresh = executor.submit(blueprint::refresh);
                    Read a = ordinary.updates.poll(2, TimeUnit.SECONDS);
                    Read b = replay.updates.poll(2, TimeUnit.SECONDS);
                    assertNotNull(a);
                    assertNotNull(b);
                    ordinary.acknowledge(a, empty());
                    assertFalse(refresh.isDone());
                    replay.acknowledge(b, empty());
                    refresh.get(2, TimeUnit.SECONDS);
                } else {
                    assertNull(request.getConsumerFilter());
                    assertEquals(60_000L, request.getMaxTimeout());
                }
                replay.acknowledge(request, progress(40, true));
                ordinary.confirm(ordinary.nextStore(40));
                // One full page after live delivery may just be a burst. Drain it on the ordinary route.
                Read burst = ordinary.nextRead();
                assertEquals(40L, burst.getLastIndex());
                ordinary.acknowledge(burst, progress(50, false));
                ordinary.confirm(ordinary.nextStore(50));
                Read probe = ordinary.nextRead();
                assertEquals(50L, probe.getLastIndex());
                ordinary.acknowledge(probe, progress(60, true));
                ordinary.confirm(ordinary.nextStore(60));

                // Continuing backlog after that probe must still enter isolation.
                ordinary.acknowledge(ordinary.nextRead(), progress(70, false));
                ordinary.confirm(ordinary.nextStore(70));
                ordinary.acknowledge(ordinary.nextRead(), progress(80, false));
                ordinary.confirm(ordinary.nextStore(80));
                Read last = replay.nextRead();
                assertEquals(80L, last.getLastIndex());
                var message = new SerializedMessage(new Data<>(new byte[0], type.get(), 0, Data.JSON_FORMAT),
                                                    Metadata.empty(), "last", System.currentTimeMillis());
                message.setIndex(81L);
                replay.acknowledge(last, new MessageBatch(new int[]{0, 128}, List.of(message), 81L,
                                                          Position.newPosition(), true));
                ordinary.confirm(ordinary.nextStore(81));
                var disconnect = ordinary.commands.poll(2, TimeUnit.SECONDS);
                assertInstanceOf(DisconnectTracker.class, disconnect);
                ordinary.confirm(disconnect);
                assertTrue(replay.commands.isEmpty());
                assertEquals(2, client.connections.get());
            } finally {
                client.resume.countDown();
                worker.cancel();
            }
        } finally { owner.shutDown(); }
    }

    @Test
    void disconnectedReplayRecoversOnOrdinarySessionAndTheOtherSlotStillExpires() throws Exception {
        var clock = new DelegatingClock();
        clock.setDelegate(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var scheduler = new InMemoryTaskScheduler("replay", clock, DirectExecutorService.newInstance(), false);
        var owner = owner(1, 2);
        try (var client = new PeerClient(owner, List.of(true, true, true), scheduler)) {
            var ordinary = client.peers.getFirst();
            var failed = client.peers.get(1);
            var remaining = client.peers.getLast();
            when(remaining.session.closeAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
            var config = ConsumerConfiguration.builder().name("recover").threads(1).build();
            var worker = DefaultTracker.start(messages -> DefaultTracker.currentTracker().orElseThrow().cancel(),
                                              config, client);
            try {
                for (int i = 1; i <= 3; i++) {
                    var read = ordinary.nextRead();
                    client.awaitPeers(i);
                    ordinary.acknowledge(read, progress(i, false));
                    ordinary.confirm(ordinary.nextStore(i));
                }
                Read interrupted = failed.nextRead();
                client.closePeer(failed);
                Read retry = ordinary.nextRead();
                assertEquals(interrupted.getRequestId(), retry.getRequestId());
                assertEquals(3L, retry.getLastIndex());
                ordinary.acknowledge(retry, progress(4, false));
                ordinary.confirm(ordinary.nextStore(4));
                Read resumed = remaining.nextRead();
                assertEquals(4L, resumed.getLastIndex());
                assertEquals(interrupted.getTrackerId(), resumed.getTrackerId());
                client.completeReplay(resumed, progress(5, true));
                ordinary.confirm(ordinary.nextStore(5));
                Read live = ordinary.nextRead();
                assertEquals(5L, live.getLastIndex());
                clock.setDelegate(Clock.fixed(Instant.ofEpochSecond(301), ZoneOffset.UTC));
                verify(failed.session, never()).closeAsync(any());
                verify(remaining.session).closeAsync(any());
                verify(ordinary.session, never()).closeAsync(any());
                var message = new SerializedMessage(new Data<>(new byte[0], "Hit", 0, Data.JSON_FORMAT),
                                                    Metadata.empty(), "done", 0L);
                message.setIndex(6L);
                ordinary.acknowledge(live, new MessageBatch(new int[]{0, 128}, List.of(message), 6L,
                                                            Position.newPosition(), true));
                ordinary.confirm(ordinary.nextStore(6));
                ordinary.confirm(assertInstanceOf(DisconnectTracker.class, ordinary.commands.poll(2, TimeUnit.SECONDS)));
            } finally {
                worker.cancel();
            }
        } finally {
            scheduler.shutdown();
            owner.shutDown();
        }
    }

    @Test
    void idleCloseWaitsForHandlerAndStoredPositionBeforeReleasingItsSegment() throws Exception {
        var clock = new DelegatingClock();
        clock.setDelegate(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var scheduler = new InMemoryTaskScheduler("replay", clock, DirectExecutorService.newInstance(), false);
        var owner = owner(1, 1);
        var handling = new CountDownLatch(1);
        var resume = new CompletableFuture<Void>();
        try (var client = new PeerClient(owner, List.of(true, true), scheduler)) {
            var ordinary = client.peers.getFirst();
            var replay = client.peers.getLast();
            when(replay.session.closeAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
            var config = ConsumerConfiguration.builder().name("slow").threads(1).build();
            var worker = DefaultTracker.start(messages -> {
                if (resume.isDone()) {
                    DefaultTracker.currentTracker().orElseThrow().cancel();
                } else {
                    handling.countDown();
                    resume.join();
                }
            }, config, client);
            try {
                ordinary.acknowledge(ordinary.nextRead(), progress(10, false));
                ordinary.confirm(ordinary.nextStore(10));
                Read fallback = ordinary.nextRead();
                client.awaitPeers(2);
                ordinary.acknowledge(fallback, progress(20, false));
                ordinary.confirm(ordinary.nextStore(20));
                var message = new SerializedMessage(new Data<>(new byte[0], "Hit", 0, Data.JSON_FORMAT),
                                                    Metadata.empty(), "slow", 0L);
                message.setIndex(21L);
                // Complete all wire callbacks before advancing time. Only the handler should keep the peer alive.
                client.completeReplay(replay.nextRead(), new MessageBatch(new int[]{0, 128}, List.of(message), 21L,
                                                                         Position.newPosition(), true));
                assertTrue(handling.await(2, TimeUnit.SECONDS));
                clock.setDelegate(Clock.fixed(Instant.ofEpochSecond(301), ZoneOffset.UTC));
                verify(replay.session, never()).closeAsync(any());
                resume.complete(null);
                var store = ordinary.nextStore(21);
                clock.setDelegate(Clock.fixed(Instant.ofEpochSecond(602), ZoneOffset.UTC));
                verify(replay.session, never()).closeAsync(any());
                ordinary.confirm(store);
                Read live = ordinary.nextRead();
                assertEquals(21L, live.getLastIndex());
                clock.setDelegate(Clock.fixed(Instant.ofEpochSecond(901), ZoneOffset.UTC));
                verify(replay.session, never()).closeAsync(any());
                clock.setDelegate(Clock.fixed(Instant.ofEpochSecond(902), ZoneOffset.UTC));
                verify(replay.session).closeAsync(any());
                assertEquals(2, client.connections.get());
                verify(ordinary.session, never()).closeAsync(any());
                message.setIndex(22L);
                ordinary.acknowledge(live, new MessageBatch(new int[]{0, 128}, List.of(message), 22L,
                                                            Position.newPosition(), true));
                ordinary.confirm(ordinary.nextStore(22));
                var disconnect = ordinary.commands.poll(2, TimeUnit.SECONDS);
                ordinary.confirm(assertInstanceOf(DisconnectTracker.class, disconnect));
            } finally {
                resume.complete(null);
                worker.cancel();
            }
        } finally {
            scheduler.shutdown();
            owner.shutDown();
        }
    }

    private static MessageBatch progress(long index, boolean caughtUp) {
        return new MessageBatch(new int[]{0, 128}, List.of(), index, Position.newPosition(), caughtUp);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registrationRefreshesEveryOwningCacheIncludingMixedVersionPeers(boolean secondSupports) throws Exception {
        var owner = owner(2);
        var type = new AtomicReference<>("Before");
        try (var client = new PeerClient(owner, List.of(true, secondSupports));
             var blueprint = blueprint(type);
             var executor = Executors.newSingleThreadExecutor()) {
            var config = ConsumerConfiguration.builder().name("consumer").consumerBlueprint(blueprint).build();
            var first = client.read("first", -20L, config);
            assertNotNull(client.peers.getFirst().reads.poll(2, TimeUnit.SECONDS),
                          () -> first.isCompletedExceptionally() ? first.handle((v, e) -> e).join().toString() : "no read reached the peer");
            client.read("second", 50L, config);
            assertNotNull(client.peers.getLast().reads.poll(2, TimeUnit.SECONDS));
            var supporting = client.peers.getFirst();
            type.set("After");
            var registration = executor.submit(blueprint::refresh);
            Read update = supporting.updates.poll(2, TimeUnit.SECONDS);
            assertNotNull(update);
            if (secondSupports) {
                Read other = client.peers.getLast().updates.poll(2, TimeUnit.SECONDS);
                assertNotNull(other);
                assertNotEquals(update.getRequestId(), other.getRequestId());
                client.peers.getLast().acknowledge(other, empty());
            }
            assertFalse(registration.isDone());
            supporting.acknowledge(update, empty());
            registration.get(2, TimeUnit.SECONDS);
            var message = new SerializedMessage(new Data<>(new byte[0], "After", 0, Data.JSON_FORMAT),
                                                Metadata.empty(), "after", System.currentTimeMillis());
            assertTrue(supporting.filter.get().compile().test(message));
            supporting.acknowledge(supporting.pending.getFirst(),
                    new MessageBatch(new int[]{0, 128}, List.of(message), 1L, Position.newPosition(), false));
            assertEquals("After", first.get(2, TimeUnit.SECONDS).getMessages().getFirst().getType());
            assertEquals(900_000L, supporting.pending.getFirst().getMaxTimeout());
            assertEquals(60_000L, supporting.pending.getFirst().getMaxScanLookBack());
            if (!secondSupports) {
                assertTrue(client.peers.getLast().updates.isEmpty());
                Read legacy = client.peers.getLast().pending.getFirst();
                assertNull(legacy.getConsumerFilter());
                assertEquals(60_000L, legacy.getMaxTimeout());
                assertEquals(50L, legacy.getLastIndex());
            }
        } finally { owner.shutDown(); }
    }

    @Test
    void recoveryConnectingAfterRegistrationUsesTheLatestSnapshot() throws Exception {
        var owner = owner(1);
        var type = new AtomicReference<>("Before");
        try (var client = new PeerClient(owner, List.of(true, true)); var blueprint = blueprint(type)) {
            var config = ConsumerConfiguration.builder().name("consumer").consumerBlueprint(blueprint).build();
            var first = client.read("tracker", -20L, config);
            var original = client.peers.getFirst();
            assertNotNull(original.reads.poll(2, TimeUnit.SECONDS),
                          () -> first.isCompletedExceptionally() ? first.handle((v, e) -> e).join().toString() : "no read reached the peer");
            original.filter.set(null);
            original.closeOnMiss = true;
            client.delayConnection = true;
            var recovering = client.read("tracker", 50L, config);
            assertTrue(client.connecting.await(2, TimeUnit.SECONDS));
            type.set("After");
            blueprint.refresh(); // No active session yet; its later admission must use this snapshot.
            client.resume.countDown();
            recovering.get(2, TimeUnit.SECONDS);
            var replacement = client.peers.getLast();
            Read admitted = replacement.reads.poll(2, TimeUnit.SECONDS);
            assertNotNull(admitted);
            assertEquals(50L, admitted.getLastIndex());
            assertEquals(blueprint.getFilter().revision(), admitted.getConsumerFilter().revision());
            assertEquals("After", admitted.getConsumerFilter().payloadTypes().getFirst().name());
        } finally { owner.shutDown(); }
    }

    private static ConsumerBlueprint blueprint(AtomicReference<String> type) {
        return new ConsumerBlueprint(new JacksonSerializer(), () -> ConsumerFilter.select(null, 0, ConsumerFilter.VERSION, Data.JSON_FORMAT,
                List.of(new ConsumerFilter.PayloadType(type.get(), null)), null, List.of()),
                new AtomicLong()::incrementAndGet);
    }

    private static WebSocketClient owner(int sessions) {
        return owner(sessions, 0);
    }

    private static WebSocketClient owner(int sessions, int replaySessions) {
        return WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder().name("peers")
                .runtimeBaseUrl("ws://localhost:1").disableMetrics(true).build()
                .withTrackingConfig(EVENT, WebSocketClient.TrackingClientConfig.builder().sessions(sessions)
                        .replaySessions(replaySessions).build()));
    }

    private static MessageBatch empty() {
        return new MessageBatch(new int[]{0, 128}, List.of(), null, Position.newPosition(), true);
    }

    private static final class PeerClient extends WebsocketTrackingClient {
        final List<Peer> peers;
        final AtomicInteger connections = new AtomicInteger();
        final CountDownLatch connecting = new CountDownLatch(1), resume = new CountDownLatch(1);
        volatile boolean delayConnection;

        PeerClient(WebSocketClient owner, List<Boolean> support) {
            this(owner, support, null);
        }

        PeerClient(WebSocketClient owner, List<Boolean> support, TaskScheduler scheduler) {
            super(URI.create("ws://localhost:1/tracking"), owner, EVENT, null, false, scheduler);
            peers = support.stream().map(supported -> new Peer(this, supported)).toList();
        }

        @Override
        protected WebsocketSession connectToServer(WebsocketConnector connector, URI uri, WebsocketSession previous)
                throws Exception {
            int next = connections.getAndIncrement();
            if (delayConnection) {
                connecting.countDown();
                if (!resume.await(2, TimeUnit.SECONDS)) throw new AssertionError("connection was not resumed");
            }
            Peer peer = peers.get(next);
            peer.session.getUserProperties().put(NEGOTIATED_SESSION_ID_USER_PROPERTY, "peer-" + next);
            peer.session.getUserProperties().put(SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE);
            peer.session.getUserProperties().put(SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);
            return peer.session;
        }

        private boolean closeDuringAdaptation;

        CompletableFuture<ReadResult> sendOnExtraPeer(Read read, boolean closeDuringAdaptation) throws Exception {
            this.closeDuringAdaptation = closeDuringAdaptation;
            sessionsForCapabilities();
            WebsocketSession extra = connectToServer(null, null, null);
            return sendReadOnSession(read, extra);
        }

        @Override
        protected Request adaptRequestForSession(Request request, WebsocketSession session) {
            var adapted = super.adaptRequestForSession(request, session);
            if (closeDuringAdaptation && session == peers.getLast().session) {
                closePeer(peers.getLast());
            }
            return adapted;
        }

        void completeReplay(Read read, MessageBatch batch) {
            handleResult(new ReadResult(read.getRequestId(), batch), null, "peer-" + (peers.size() - 1));
        }

        void closePeer(Peer peer) {
            peer.open.set(false);
            handleClose(peer.session, new WebsocketCloseReason(WebsocketCloseReason.GOING_AWAY, "peer closed"));
        }

        @Override
        protected java.time.Duration retryOutstandingRequestsDelay() {
            return java.time.Duration.ZERO;
        }

        void awaitPeers(int count) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (sessionsForCapabilities().size() < count && System.nanoTime() < deadline) Thread.yield();
            assertEquals(count, sessionsForCapabilities().size());
        }

        @Override
        public void close() {
            resume.countDown();
            super.close();
        }
    }

    private static final class Peer {
        final WebsocketSession session = mock(WebsocketSession.class);
        final AtomicBoolean open = new AtomicBoolean(true);
        final AtomicReference<ConsumerFilter> filter = new AtomicReference<>();
        final LinkedBlockingQueue<Read> reads = new LinkedBlockingQueue<>(), updates = new LinkedBlockingQueue<>();
        final List<Read> pending = new CopyOnWriteArrayList<>();
        final PeerClient client;
        final LinkedBlockingQueue<Command> commands = new LinkedBlockingQueue<>();
        volatile boolean closeOnMiss;

        Peer(PeerClient client, boolean supported) {
            this.client = client;
            when(session.isOpen()).thenAnswer(ignored -> open.get());
            when(session.getUserProperties()).thenReturn(new ConcurrentHashMap<>());
            when(session.getRequestURI()).thenReturn(URI.create("ws://localhost:1/tracking"));
            when(session.getHandshakeResponseHeaders()).thenReturn(supported
                    ? Map.of(WebSocketCapabilities.CONSUMER_FILTER_VERSIONS_HEADER, List.of("2")) : Map.of());
            try {
                doAnswer(call -> {
                    ByteBuffer buffer = call.getArgument(0);
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    var object = WebSocketTransportCodecs.json(defaultObjectMapper()).decode(bytes);
                    for (var request : object instanceof RequestBatch<?> batch ? batch.getRequests() : List.of(object)) {
                        if (request instanceof Command command) commands.add(command);
                        else accept((Read) request);
                    }
                    return null;
                }).when(session).sendBinary(any());
                when(session.sendBinaryAsync(any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(call -> {
                    session.sendBinary(call.getArgument(0));
                    return CompletableFuture.completedFuture(null);
                });
                doAnswer(ignored -> { open.set(false); return null; }).when(session).close();
            } catch (Exception e) { throw new AssertionError(e); }
        }

        private static com.fasterxml.jackson.databind.ObjectMapper defaultObjectMapper() {
            return io.fluxzero.sdk.common.websocket.AbstractWebsocketClient.defaultObjectMapper;
        }

        Read nextRead() throws Exception {
            Read read = reads.poll(2, TimeUnit.SECONDS);
            assertNotNull(read);
            return read;
        }

        StorePosition nextStore(long index) throws Exception {
            var store = assertInstanceOf(StorePosition.class, commands.poll(2, TimeUnit.SECONDS));
            assertEquals(Guarantee.STORED, store.getGuarantee());
            assertEquals(index, store.getLastIndex());
            assertArrayEquals(new int[]{0,128}, store.getSegment());
            return store;
        }

        void confirm(Command command) throws Exception {
            client.onMessage(WebSocketTransportCodecs.json(defaultObjectMapper()).encode(
                    new VoidResult(command.getRequestId())), session);
        }

        void accept(Read read) throws Exception {
            var description = read.getConsumerFilter();
            if (description != null && description.referenceOnly() && filter.get() == null) {
                if (closeOnMiss) open.set(false);
                acknowledge(read, MessageBatch.requireConsumerFilter());
            } else {
                if (description != null && !description.referenceOnly()) filter.set(description);
                if (description != null && read.getMaxSize() == 0) {
                    updates.add(read); // Test controls the activation acknowledgement.
                } else {
                    if (read.getMaxTimeout() == 0) acknowledge(read, empty()); else pending.add(read);
                }
            }
            // Observing a read must also observe its cache/pending updates before the test clears that cache.
            if (read.getMaxSize() > 0) reads.add(read);
        }

        void acknowledge(Read read, MessageBatch batch) throws Exception {
            client.onMessage(WebSocketTransportCodecs.json(defaultObjectMapper()).encode(
                    new ReadResult(read.getRequestId(), batch)), session);
        }
    }
}
