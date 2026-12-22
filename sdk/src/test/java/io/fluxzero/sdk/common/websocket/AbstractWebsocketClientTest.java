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

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.Backlog;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.RetryConfiguration;
import io.fluxzero.common.RetryStatus;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.VoidResult;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.publishing.Append;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.api.tracking.Read;
import io.fluxzero.common.api.tracking.ReadResult;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.SdkVersion;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.modeling.ModelApplyPublicationGuard;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.handling.Invocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.serialization.compression.CompressionAlgorithm.GZIP;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AbstractWebsocketClientTest {
    @Test
    void nativeEnvelopeCodecCacheFollowsEachSelectedPeerIncludingReplacementSessions() throws Exception {
        var config = WebSocketClient.ClientConfig.builder().name("route-capability").namespace("test")
                .runtimeBaseUrl("ws://localhost").build();
        for (boolean firstModern : List.of(false, true)) {
            try (var client = new TestClient(mock(WebsocketConnector.class), config) {
                @Override protected List<? extends io.fluxzero.common.websocket.WebSocketPayloadCodec> payloadCodecs() {
                    return List.of(io.fluxzero.common.api.tracking.TrackingWebSocketCodec.INSTANCE);
                }
            }) {
                var message = new SerializedMessage(new io.fluxzero.common.api.Data<>(new byte[0], null, 0),
                        Metadata.empty(), "route", 0L);
                message.setRoute("GET /path");
                var request = new Append(io.fluxzero.common.MessageType.WEBREQUEST, List.of(message), io.fluxzero.common.Guarantee.STORED);
                for (boolean modern : List.of(firstModern, !firstModern, firstModern)) {
                    var session = mockSession("client_route-" + java.util.UUID.randomUUID());
                    session.getUserProperties().put(AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY,
                                                   WebSocketTransportFormat.BINARY);
                    when(session.getHandshakeResponseHeaders()).thenReturn(modern
                            ? Map.of(WebSocketCapabilities.MESSAGE_ENVELOPE_VERSION_HEADER, List.of("2")) : Map.of());
                    var codec = client.transportCodec(session);
                    byte[] bytes = codec.encode(request);
                    assertEquals(modern, io.fluxzero.common.api.tracking.TrackingWireCodec.tryDecode(bytes) != null);
                    assertEquals(request, codec.decode(bytes));
                }
            }
        }
    }

    @Test
    void eventConsumerAdvancesWhileTheMetricsSessionReconnects() throws Exception {
        var original = mockSession("client_original");
        var replacement = mockSession("client_replacement");
        when(original.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        when(replacement.sendBinaryAsync(any(), anyInt())).thenReturn(CompletableFuture.completedFuture(null));

        var worker = new AtomicReference<Thread>();
        var progressed = new CompletableFuture<Boolean>();
        var reconnect = new CountDownLatch(1);
        var transport = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("metrics").build());
        var metrics = new WebsocketGatewayClient("ws://localhost", transport, MessageType.METRICS, null) {
            @Override
            protected WebsocketSession connectToServer(WebsocketConnector connector, URI uri,
                                                       WebsocketSession previous) throws InterruptedException {
                if (previous == null) {
                    return original;
                }
                // A worker waiting here cannot take the next batch before the connection returns.
                if (Thread.currentThread() == worker.get()) {
                    progressed.complete(false);
                }
                assertTrue(reconnect.await(5, TimeUnit.SECONDS));
                return replacement;
            }
        };
        var client = new LocalClient(Duration.ofMinutes(2)) {
            @Override
            protected GatewayClient createGatewayClient(MessageType type, String topic) {
                return type == MessageType.METRICS ? metrics : super.createGatewayClient(type, topic);
            }
        };
        try (metrics; var app = DefaultFluxzero.builder().disableAutomaticTracking().disableApplicationLifecycleMetrics()
                .disableKeepalive().disableShutdownHook().build(client)) {
            assertEquals(List.of(original), metrics.sessionsForCapabilities());
            when(original.isOpen()).thenReturn(false);
            var config = ConsumerConfiguration.builder().name("events").threads(1).maxFetchSize(1).build();
            var first = new Message("first").serialize(app.serializer());
            var second = new Message("second").serialize(app.serializer());
            var secondIndex = new CompletableFuture<Long>();
            var tracker = DefaultTracker.start(batch -> {
                worker.set(Thread.currentThread());
                if (batch.getFirst().getMessageId().equals(second.getMessageId())) {
                    progressed.complete(true);
                    secondIndex.complete(batch.getFirst().getIndex());
                }
            }, MessageType.EVENT, config, app);
            boolean advancedBeforeReconnect;
            long index;
            try {
                client.getGatewayClient(MessageType.EVENT).append(Guarantee.STORED, first, second)
                        .get(5, TimeUnit.SECONDS);
                advancedBeforeReconnect = progressed.get(2, TimeUnit.SECONDS);
                reconnect.countDown();
                index = secondIndex.get(5, TimeUnit.SECONDS);
            } finally {
                reconnect.countDown();
                tracker.cancel();
            }
            assertEquals(index, client.getTrackingClient(MessageType.EVENT).getPosition(config.getName())
                    .getIndex(0).orElseThrow());
            assertTrue(advancedBeforeReconnect, "EVENT worker waited for the METRICS connection");
        } finally {
            transport.shutDown();
        }
    }

    @Test
    void concurrentReplayCannotChangeTheWireRequestOfAnAlreadySelectedSession() throws Exception {
        var legacy = mockSession("client_legacy");
        var current = mockSession("client_current");
        var selected = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var connections = new AtomicInteger();
        var legacyLookups = new AtomicInteger();
        var delivered = new java.util.concurrent.LinkedBlockingQueue<Read>();
        for (var peer : List.of(legacy, current)) {
            when(peer.isOpen()).thenReturn(true);
            peer.getUserProperties().put(AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY,
                                         CompressionAlgorithm.NONE);
            peer.getUserProperties().put(AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY,
                                         WebSocketTransportFormat.JSON);
            when(peer.sendBinaryAsync(any(), anyInt())).thenAnswer(call -> {
                ByteBuffer buffer = call.getArgument(0);
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                Read wire = (Read) WebSocketTransportCodecs.json(AbstractWebsocketClient.defaultObjectMapper).decode(bytes);
                if (peer == legacy) {
                    assertNull(wire.getConsumerFilter());
                    assertEquals(60_000L, wire.getMaxTimeout());
                } else {
                    org.junit.jupiter.api.Assertions.assertNotNull(wire.getConsumerFilter());
                    assertEquals(900_000L, wire.getMaxTimeout());
                }
                delivered.add(wire);
                return CompletableFuture.completedFuture(null);
            });
        }
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost")
                .name("replay").disableMetrics(true).build();
        try (var client = new TestClient(mock(WebsocketConnector.class), config, 2) {
            @Override
            protected WebsocketSession connectToServer(WebsocketConnector connector, URI uri, WebsocketSession previous) {
                return connections.getAndIncrement() == 0 ? legacy : current;
            }
            @Override
            protected Request adaptRequestForSession(Request request, WebsocketSession peer) {
                return peer == legacy ? ((Read) request).forLegacyPeer() : request;
            }
            @Override
            protected String getNegotiatedSessionId(WebsocketSession peer) {
                if (peer == legacy && legacyLookups.incrementAndGet() == 2) {
                    selected.countDown();
                    try {
                        if (!resume.await(2, TimeUnit.SECONDS)) throw new AssertionError("send was not resumed");
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return peer == legacy ? "legacy" : "current";
            }
            @Override
            protected Duration retryOutstandingRequestsDelay() { return Duration.ZERO; }
        }; var executor = Executors.newSingleThreadExecutor()) {
            try {
                var read = new Read(MessageType.EVENT, "consumer", "tracker", 10, 900_000L,
                                    null, false, false, false, true, -20L, null);
                read.setConsumerFilter(ConsumerFilter.unrestricted());
                read.setMaxScanLookBack(60_000L);
                var initial = executor.submit(() -> client.<ReadResult>send(read));
                assertTrue(selected.await(2, TimeUnit.SECONDS));
                client.retryOutstandingRequests("legacy");
                assertTrue(delivered.poll(2, TimeUnit.SECONDS).getConsumerFilter() != null);
                resume.countDown();
                initial.get(2, TimeUnit.SECONDS);
                assertNull(delivered.poll(2, TimeUnit.SECONDS).getConsumerFilter());
            } finally { resume.countDown(); }
        }
    }

    @Test
    void closeDrainsIssuedCommandsWithinOneBudget() throws Exception {
        var client = org.mockito.Mockito.spy(new TestClient(mock(WebsocketConnector.class),
                WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("test").build()));
        var result = new CompletableFuture<RequestResult>();
        org.mockito.Mockito.doReturn(List.of(result)).when(client).pendingResponses(any());
        try (var closing = new io.fluxzero.common.TestTask(client::close, () -> result.complete(null))) {
            closing.awaitBlockedIn(io.fluxzero.sdk.common.ClientUtils.class, "waitForResults", Duration.ofSeconds(1));
            result.complete(null);
            closing.awaitCompletion(Duration.ofSeconds(1));
        } finally {
            result.complete(null);
            client.close();
        }
    }


    @Test
    void appliesCompactAndCustomCorrelationDataWithExistingSemantics() {
        Metadata base = Metadata.of("keep", "base", "remove", "old");

        assertEquals(Metadata.of("keep", "compact", "remove", "old"),
                     AbstractWebsocketClient.applyCorrelationData(
                             base, Metadata.of("keep", "compact")));

        Map<String, String> custom = new HashMap<>();
        custom.put("keep", "custom");
        custom.put("remove", null);
        assertEquals(Metadata.of("keep", "custom"),
                     AbstractWebsocketClient.applyCorrelationData(base, custom));
        assertEquals(base, AbstractWebsocketClient.applyCorrelationData(base, null));
    }

    @Test
    void storageMetricsKeepTheActiveRequestTraceDuringReplay() {
        var serializer = new JacksonSerializer();
        var request = new DeserializingMessage(
                new Message("load", Metadata.of("$traceId", "active-trace")), MessageType.QUERY, serializer);
        var stored = new DeserializingMessage(
                new Message("stored", Metadata.of("$traceId", "stored-trace")), MessageType.EVENT, serializer);
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("trace-test").build();
        try (var client = new TestClient(mock(WebsocketConnector.class), config)) {
            request.run(message -> Invocation.performInvocation(() -> {
                String invocation = Invocation.getCurrent().getId();
                ImmutableRoot.replay(0, List.of(stored).iterator(), (offset, event) -> event.apply(ignored -> {
                    assertEquals("stored-trace", DeserializingMessage.getCurrent().getMetadata().get("$traceId"));
                    Metadata metrics = (Metadata) client.captureCorrelationData();
                    assertEquals("active-trace", metrics.get("$traceId"));
                    assertEquals(message.getMessageId(), metrics.get("$correlationId"));
                    assertEquals(invocation, metrics.get("$invocation"));
                    return offset + 1;
                }), (offset, event, failure) -> new IllegalStateException(failure));
                assertEquals("active-trace", ((Metadata) client.captureCorrelationData()).get("$traceId"));
                return null;
            }));
            ImmutableRoot.replay(0, List.of(stored).iterator(), (offset, event) -> event.apply(ignored -> {
                assertNull(((Metadata) client.captureCorrelationData()).get("$traceId"));
                return offset + 1;
            }), (offset, event, failure) -> new IllegalStateException(failure));
            stored.run(ignored ->
                    assertEquals("stored-trace", ((Metadata) client.captureCorrelationData()).get("$traceId")));
        }
    }

    @Test
    void replayMetricsUseTheCustomProviderWithTheRequestContext() {
        var serializer = new JacksonSerializer();
        var request = new DeserializingMessage(
                new Message("load", Metadata.of("$traceId", "active-trace")), MessageType.QUERY, serializer);
        var stored = new DeserializingMessage(
                new Message("stored", Metadata.of("$traceId", "stored-trace")), MessageType.EVENT, serializer);
        CorrelationDataProvider custom = new CorrelationDataProvider() {
            @Override
            public Map<String, String> getCorrelationData() {
                return Map.of("custom", DeserializingMessage.getCurrent().getMetadata().get("$traceId"));
            }
        };
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("custom-trace").build();
        try (var client = new TestClient(mock(WebsocketConnector.class), config);
             var fluxzero = DefaultFluxzero.builder().disableShutdownHook().disableKeepalive()
                     .replaceCorrelationDataProvider(ignored -> custom).build(LocalClient.newInstance())) {
            fluxzero.execute(ignored -> request.run(message -> ImmutableRoot.replay(0, List.of(stored).iterator(),
                    (offset, event) -> event.apply(current -> {
                        assertEquals(Map.of("custom", "active-trace"), client.captureCorrelationData());
                        assertEquals("stored-trace", DeserializingMessage.getCurrent().getMetadata().get("$traceId"));
                        return offset + 1;
                    }), (offset, event, failure) -> new IllegalStateException(failure))));
        }
    }

    @Test
    void callingTheMetricHookDirectlyDoesNotAuthorizeAPublicationDuringApply(TestInfo test) {
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://127.0.0.1").name("direct").build();
        var request = new TrackModelUpdates(20L, 1, 0L);
        var metadata = Metadata.of("sessionId", "custom", "requestId", request.getRequestId());
        var method = test.getTestMethod().orElseThrow();
        try (var client = new TestClient(mock(WebsocketConnector.class), config)) {
            TestFixture.create().whenExecuting(ignored -> ModelApplyPublicationGuard.run(method, () -> {
                client.tryPublishMetrics(request, metadata);
                return null;
            })).expectSuccessfulResult().expectNoMetrics()
                    .andThen().whenExecuting(ignored -> client.tryPublishMetrics(request, metadata))
                    .expectMetrics(new Message(request.toMetric(), metadata));
        }
    }

    @Test
    void publishingAReplayMetricDoesNotOverwriteItsActiveTrace() {
        var serializer = new JacksonSerializer();
        var request = new DeserializingMessage(
                new Message("load", Metadata.of("$traceId", "active-trace")), MessageType.QUERY, serializer);
        var stored = new DeserializingMessage(
                new Message("stored", Metadata.of("$traceId", "stored-trace")), MessageType.EVENT, serializer);
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("trace-dispatch").build();
        var trackerRequest = new TrackModelUpdates(20L, 1, 0L);
        try (var client = new TestClient(mock(WebsocketConnector.class), config)) {
            TestFixture.create().whenExecuting(ignored -> request.run(message -> ImmutableRoot.replay(
                    0, List.of(stored).iterator(), (offset, event) -> event.apply(current -> {
                        Metadata metrics = (Metadata) client.captureCorrelationData();
                        client.tryPublishMetrics(trackerRequest, metrics);
                        return offset + 1;
                    }), (offset, event, failure) -> new IllegalStateException(failure))))
                    .expectSuccessfulResult().expectMetrics(
                            new Message(trackerRequest.toMetric(), Metadata.of("$traceId", "active-trace")));
        }
    }

    @Test
    void singleResultIsHandledOutsideTheWebsocketCallback() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ResultCallbackObservingClient client =
                new ResultCallbackObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.<String, Object>of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456",
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE,
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON)));
        AtomicReference<String> callerThread = new AtomicReference<>();

        try {
            callerThread.set(Thread.currentThread().getName());
            client.onMessage(
                    WebSocketTransportCodecs.json(AbstractWebsocketClient.defaultObjectMapper)
                            .encode(new VoidResult(42L)),
                    session);

            assertTrue(client.resultHandled.await(1, TimeUnit.SECONDS));
            assertNotEquals(callerThread.get(), client.resultThread.get());
        } finally {
            client.close();
        }
    }

    @Test
    void malformedSdkRuntimeMessageFailsItsRetainedIngressCompletion() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.ZSTD);
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);

        try {
            CompletableFuture<Void> completion = client.dispatchRuntimeMessage(
                    () -> client.handleMessage(CompressionAlgorithm.ZSTD.compress(new byte[]{'x'}), session, null))
                    .toCompletableFuture();

            assertTrue(completion.isCompletedExceptionally(),
                       "Malformed SDK ingress must not release retained capacity as a successful message");
        } finally {
            client.close();
        }
    }

    @Test
    void nestedRuntimeDispatchRestoresOuterCompletionContext() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        AtomicInteger handledResults = new AtomicInteger();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig) {
            @Override
            protected void handleResult(RequestResult result, String batchId, String sessionId,
                                        WebsocketResultDiagnostics.ResultTiming timing) {
                handledResults.incrementAndGet();
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE);
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);
        byte[] result = io.fluxzero.common.websocket.WebSocketTransportCodecs.json(
                        AbstractWebsocketClient.defaultObjectMapper)
                .encode(new VoidResult(1L));

        try {
            CompletableFuture<Void> outerCompletion = client.dispatchRuntimeMessage(() -> {
                client.dispatchRuntimeMessage(() -> client.handleMessage(result, session, null))
                        .toCompletableFuture().join();
                client.handleMessage(result, session, null);
            }).toCompletableFuture();

            outerCompletion.get(1, TimeUnit.SECONDS);
            assertEquals(2, handledResults.get());
        } finally {
            client.close();
        }
    }

    @Test
    void runtimeResultDispatchWaitsForRequestOwnedGroupCompletion() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        CompletableFuture<Void> preparation = new CompletableFuture<>();
        CountDownLatch preparationStarted = new CountDownLatch(1);
        AtomicInteger handledResults = new AtomicInteger();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig) {
            @Override
            protected CompletableFuture<Void> prepareResults(
                    List<RequestResult> results,
                    List<Object> requestContexts) {
                preparationStarted.countDown();
                return preparation;
            }

            @Override
            protected void handleResult(RequestResult result, String batchId, String sessionId,
                                        WebsocketResultDiagnostics.ResultTiming timing) {
                handledResults.incrementAndGet();
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE);
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);
        byte[] batch = WebSocketTransportCodecs.json(AbstractWebsocketClient.defaultObjectMapper)
                .encode(new ResultBatch(List.of(new VoidResult(1L), new VoidResult(2L))));

        try {
            CompletableFuture<Void> completion = client.dispatchRuntimeMessage(
                    () -> client.handleMessage(batch, session, null)).toCompletableFuture();

            assertTrue(preparationStarted.await(1, TimeUnit.SECONDS));
            assertEquals(0, handledResults.get());
            assertFalse(completion.isDone());

            preparation.complete(null);
            completion.get(1, TimeUnit.SECONDS);
            assertEquals(2, handledResults.get());
        } finally {
            client.close();
        }
    }

    @Test
    void singleAndBatchedResponsesUseTheSameDedicatedCompletionPath() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        CountDownLatch resultsHandled = new CountDownLatch(2);
        AtomicReference<Thread> runtimeDataThread = new AtomicReference<>();
        Map<Long, Thread> handlingThreads = new ConcurrentHashMap<>();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig) {
            @Override
            protected void handleResult(RequestResult result, String batchId, String sessionId,
                                        WebsocketResultDiagnostics.ResultTiming timing) {
                handlingThreads.put(result.getRequestId(), Thread.currentThread());
                resultsHandled.countDown();
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE);
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);
        byte[] single = io.fluxzero.common.websocket.WebSocketTransportCodecs.json(
                        AbstractWebsocketClient.defaultObjectMapper)
                .encode(new VoidResult(1L));
        byte[] batch = io.fluxzero.common.websocket.WebSocketTransportCodecs.json(
                        AbstractWebsocketClient.defaultObjectMapper)
                .encode(new ResultBatch(List.of(new VoidResult(2L))));
        ExecutorService runtimeDataExecutor = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("test-runtime-data").factory());

        try {
            runtimeDataExecutor.submit(() -> {
                runtimeDataThread.set(Thread.currentThread());
                client.handleMessage(single, session, null);
            }).get(1, TimeUnit.SECONDS);
            runtimeDataExecutor.submit(() -> client.handleMessage(batch, session, null)).get(1, TimeUnit.SECONDS);

            assertTrue(resultsHandled.await(1, TimeUnit.SECONDS));
            assertNotEquals(runtimeDataThread.get(), handlingThreads.get(1L));
            assertNotEquals(runtimeDataThread.get(), handlingThreads.get(2L));
        } finally {
            runtimeDataExecutor.shutdownNow();
            client.close();
        }
    }

    @Test
    void isolatedRuntimeWorkerNeverRunsCustomerResultCompletionInline() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        Map<Long, Thread> handlingThreads = new ConcurrentHashMap<>();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig) {
            @Override
            protected void handleResult(RequestResult result, String batchId, String sessionId,
                                        WebsocketResultDiagnostics.ResultTiming timing) {
                handlingThreads.put(result.getRequestId(), Thread.currentThread());
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE);
        session.getUserProperties().put(
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON);
        byte[] single = io.fluxzero.common.websocket.WebSocketTransportCodecs.json(
                        AbstractWebsocketClient.defaultObjectMapper)
                .encode(new VoidResult(1L));
        byte[] batch = io.fluxzero.common.websocket.WebSocketTransportCodecs.json(
                        AbstractWebsocketClient.defaultObjectMapper)
                .encode(new ResultBatch(List.of(new VoidResult(2L))));
        ExecutorService runtimeDataExecutor = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("test-runtime-data").factory());

        try {
            Thread runtimeDataThread = runtimeDataExecutor.submit(() -> {
                client.dispatchRuntimeMessage(() -> client.handleMessage(single, session, null))
                        .toCompletableFuture().join();
                client.dispatchRuntimeMessage(() -> client.handleMessage(batch, session, null))
                        .toCompletableFuture().join();
                return Thread.currentThread();
            }).get(1, TimeUnit.SECONDS);

            assertNotEquals(runtimeDataThread, handlingThreads.get(1L));
            assertNotEquals(runtimeDataThread, handlingThreads.get(2L));
        } finally {
            runtimeDataExecutor.shutdownNow();
            client.close();
        }
    }

    @Test
    void transportMetricsAreOptIn() {
        assertFalse(AbstractWebsocketClient.transportMetricsEnabled(new SimplePropertySource(Map.of())));
        assertFalse(AbstractWebsocketClient.transportMetricsEnabled(new SimplePropertySource(Map.of(
                AbstractWebsocketClient.TRANSPORT_METRICS_ENABLED_PROPERTY, "false"))));
        assertTrue(AbstractWebsocketClient.transportMetricsEnabled(new SimplePropertySource(Map.of(
                AbstractWebsocketClient.TRANSPORT_METRICS_ENABLED_PROPERTY, "true"))));
    }

    @Test
    void transportMetricsAreDisabledByDefault() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(clientConfig, true);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.handleError(session, JdkWebSocketSession.RuntimeDataDispatchException.overflow(
                    runtimeDataState(2, 4_096L, 2, 0)));

            assertNull(client.transportMetric.get());
        } finally {
            client.close();
        }
    }

    @Test
    void connectionSetupAlwaysMarksSdkRuntimeDataDispatch() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();

        AbstractWebsocketClient.ConnectionSetup defaults =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);
        AbstractWebsocketClient.ConnectionSetup metricsEnabled =
                AbstractWebsocketClient.createConnectionSetup(clientConfig, null, true);
        AbstractWebsocketClient.ConnectionSetup stallCloseEnabled =
                AbstractWebsocketClient.createConnectionSetup(
                        clientConfig.toBuilder().runtimeIngressStallCloseTimeout(Duration.ofSeconds(30)).build());

        assertEquals(true, defaults.options().userProperties().get(
                JdkWebSocketSession.SDK_RUNTIME_DATA_DISPATCH_USER_PROPERTY));
        assertEquals(true, metricsEnabled.options().userProperties().get(
                JdkWebSocketSession.SDK_TRANSPORT_METRICS_ENABLED_USER_PROPERTY));
        assertFalse(defaults.options().userProperties().containsKey(
                JdkWebSocketSession.SDK_TRANSPORT_METRICS_ENABLED_USER_PROPERTY));
        assertFalse(defaults.options().userProperties().containsKey(
                JdkWebSocketSession.SDK_RUNTIME_INGRESS_PROGRESS_ENABLED_USER_PROPERTY));
        assertEquals(true, metricsEnabled.options().userProperties().get(
                JdkWebSocketSession.SDK_RUNTIME_INGRESS_PROGRESS_ENABLED_USER_PROPERTY));
        assertEquals(true, stallCloseEnabled.options().userProperties().get(
                JdkWebSocketSession.SDK_RUNTIME_INGRESS_PROGRESS_ENABLED_USER_PROPERTY));
    }

    @Test
    void connectionSetupPropagatesEffectiveRuntimeWebSocketCapacity() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .maxConcurrentRuntimeWebSocketMessages(2)
                .maxRetainedRuntimeWebSocketMessages(11)
                .maxRetainedRuntimeWebSocketBytes(8L * 1024 * 1024)
                .build();

        Map<String, Object> userProperties = AbstractWebsocketClient.createConnectionSetup(clientConfig)
                .options().userProperties();

        assertEquals(2, userProperties.get(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_CONCURRENCY_USER_PROPERTY));
        assertEquals(11, userProperties.get(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_RETAINED_MESSAGES_USER_PROPERTY));
        assertEquals(8L * 1024 * 1024,
                     userProperties.get(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_RETAINED_BYTES_USER_PROPERTY));
    }

    @Test
    void supportedCompressionAlgorithmsDefaultToConfiguredCompressionFirst() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(Stream.concat(
                        Stream.of(GZIP), EnumSet.complementOf(EnumSet.of(GZIP)).stream()).toList())
                .build();

        assertEquals(GZIP, clientConfig.getSupportedCompressionAlgorithms().getFirst());
        assertEquals(Set.of(CompressionAlgorithm.values()),
                     Set.copyOf(clientConfig.getSupportedCompressionAlgorithms()));
    }

    @Test
    void supportedCompressionAlgorithmsDefaultToZstdOnly() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();

        assertEquals(List.of(CompressionAlgorithm.ZSTD),
                     clientConfig.getSupportedCompressionAlgorithms());
    }

    @Test
    void supportedTransportFormatsDefaultToCborWithJsonFallback() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();

        assertEquals(List.of(WebSocketTransportFormat.BINARY, WebSocketTransportFormat.CBOR,
                             WebSocketTransportFormat.JSON),
                     clientConfig.getSupportedTransportFormats());
        assertEquals(Duration.ofSeconds(30), clientConfig.getWebSocketSendTimeout());
    }

    @Test
    void serviceUrlRetainsLegacyHintWhenLz4IsExplicitlySupported() {
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("test-client")
                .supportedCompressionAlgorithms(List.of(CompressionAlgorithm.ZSTD, CompressionAlgorithm.LZ4)).build();
        assertEquals(CompressionAlgorithm.LZ4, ServiceUrlBuilder.legacyCompressionHint(config));
        assertTrue(ServiceUrlBuilder.gatewayUrl(MessageType.EVENT, null, config).contains("compression=LZ4"));
    }

    @Test
    void serviceUrlUsesZstdForDefaultConfig() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();

        assertTrue(ServiceUrlBuilder.gatewayUrl(MessageType.EVENT, null, clientConfig).contains("compression=ZSTD"));
    }

    @Test
    void connectionOptionsPublishSupportedCompressionAlgorithmsHeader() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(Stream.concat(
                        Stream.of(GZIP), EnumSet.complementOf(EnumSet.of(GZIP)).stream()).toList())
                .build();

        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);
        Map<String, List<String>> headers = connectionSetup.options().headers();

        assertEquals(List.of("ZSTD,LZ4,NONE"), headers.get(WebSocketCapabilities.SUPPORTED_DOCUMENT_COMPRESSION_HEADER));
        assertEquals(clientConfig.getSupportedCompressionAlgorithms(),
                     WebSocketCapabilities.getSupportedCompressionAlgorithms(headers));
        assertEquals(clientConfig.getSupportedTransportFormats(),
                     WebSocketCapabilities.getSupportedTransportFormats(headers));
        assertEquals(connectionSetup.configurator().getClientSessionId(),
                     WebSocketCapabilities.getClientSessionId(headers).orElseThrow());
        assertEquals(SdkVersion.version().orElseThrow(),
                     WebSocketCapabilities.getClientSdkVersion(headers).orElseThrow());
        assertEquals(12, connectionSetup.configurator().getClientSessionId().length());
    }

    @Test
    void connectionOptionsCanSuppressCapabilityHeaders() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(List.of())
                .build();

        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);
        Map<String, List<String>> headers = connectionSetup.options().headers();

        assertEquals(List.of(), WebSocketCapabilities.getSupportedCompressionAlgorithms(headers));
        assertEquals(connectionSetup.configurator().getClientSessionId(),
                     WebSocketCapabilities.getClientSessionId(headers).orElseThrow());
    }

    @Test
    void replacementConnectionIdentifiesThePreviousNegotiatedSession() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();

        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig, "old-client_old-runtime");

        assertEquals("old-client_old-runtime", WebSocketCapabilities.getReplacedSessionId(
                connectionSetup.options().headers()).orElseThrow());
    }

    @Test
    void connectionOptionsPublishConfiguredJdkConnectionTimeout() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .connectionTimeout(Duration.ofMillis(1500))
                .build();

        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);

        assertEquals(Duration.ofMillis(1500), connectionSetup.options().connectTimeout());
    }

    @Test
    void advertisesSupportedMembershipVersionsAutomaticallyOnEveryConnection() {
        var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("client").build();
        for (int reconnect = 0; reconnect < 2; reconnect++) {
            var setup = AbstractWebsocketClient.createConnectionSetup(config);
            assertEquals(List.of("8,7"), setup.options().headers()
                    .get(WebSocketCapabilities.SUPPORTED_MODEL_MEMBERSHIP_VERSIONS_HEADER));
            assertEquals(List.of("true"), setup.options().headers()
                    .get(WebSocketCapabilities.SUPPORTS_MIXED_MODEL_EVENT_BLOCKS_HEADER));
            // Older runtimes do not acknowledge this optional capability; the connection still uses its old codecs.
            setup.configurator().afterResponse(Map.of());
            assertNull(setup.configurator().getSelectedTransportFormat());
        }
    }

    @Test
    void connectionOptionsCaptureNegotiatedHandshakeResponse() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(Stream.concat(
                        Stream.of(GZIP), EnumSet.complementOf(EnumSet.of(GZIP)).stream()).toList())
                .build();
        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);
        Map<String, List<String>> responseHeaders = Map.of(
                WebSocketCapabilities.RUNTIME_SESSION_ID_HEADER, List.of("srv123456789"),
                WebSocketCapabilities.RUNTIME_VERSION_HEADER, List.of("1.2.3"),
                WebSocketCapabilities.SELECTED_COMPRESSION_ALGORITHM_HEADER, List.of("ZSTD"),
                WebSocketCapabilities.SELECTED_TRANSPORT_FORMAT_HEADER, List.of("CBOR"));

        connectionSetup.configurator().afterResponse(responseHeaders);

        assertEquals("srv123456789", connectionSetup.configurator().getRuntimeSessionId());
        assertEquals("1.2.3", connectionSetup.configurator().getRuntimeVersion());
        assertEquals(CompressionAlgorithm.ZSTD, connectionSetup.configurator().getSelectedCompressionAlgorithm());
        assertEquals(WebSocketTransportFormat.CBOR,
                     connectionSetup.configurator().getSelectedTransportFormat());
    }

    @Test
    void connectionOptionsLeaveNegotiatedValuesEmptyForLegacyRuntime() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(Stream.concat(
                        Stream.of(GZIP), EnumSet.complementOf(EnumSet.of(GZIP)).stream()).toList())
                .build();
        AbstractWebsocketClient.ConnectionSetup connectionSetup =
                AbstractWebsocketClient.createConnectionSetup(clientConfig);

        connectionSetup.configurator().afterResponse(Map.of());

        assertNull(connectionSetup.configurator().getRuntimeSessionId());
        assertNull(connectionSetup.configurator().getRuntimeVersion());
        assertNull(connectionSetup.configurator().getSelectedCompressionAlgorithm());
        assertNull(connectionSetup.configurator().getSelectedTransportFormat());
    }

    @ParameterizedTest
    @EnumSource(CompressionAlgorithm.class)
    void onOpenUsesConfiguredCompressionWhenRuntimeDoesNotSelectCompression(CompressionAlgorithm compression) {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .supportedCompressionAlgorithms(List.of(compression))
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        Map<String, Object> userProperties = new HashMap<>();
        userProperties.put(AbstractWebsocketClient.CLIENT_HANDSHAKE_CONFIGURATOR_USER_PROPERTY,
                           AbstractWebsocketClient.createConnectionSetup(clientConfig).configurator());
        when(session.getUserProperties()).thenReturn(userProperties);
        when(session.getHandshakeResponseHeaders()).thenReturn(Map.of());
        String url = ServiceUrlBuilder.trackingUrl(MessageType.EVENT, null, clientConfig);
        assertTrue(url.contains("compression=" + compression));
        when(session.getRequestURI()).thenReturn(URI.create(url));

        try {
            client.onOpen(session);

            assertEquals(compression,
                         userProperties.get(AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY));
            assertEquals(WebSocketTransportFormat.JSON,
                         userProperties.get(AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY));
        } finally {
            client.close();
        }
    }

    @Test
    void sendBatchIgnoresClosedChannelDuringShutdown() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.isOpen()).thenReturn(true);
        doThrow(new ClosedChannelException()).when(session).sendBinary(any());
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.<String, Object>of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456",
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE)));

        client.close();

        Method sendBatch = AbstractWebsocketClient.class.getDeclaredMethod("sendBatch", List.class,
                                                                           WebsocketSession.class);
        sendBatch.setAccessible(true);

        List<Request> requests = List.of(new Append(MessageType.EVENT, List.<SerializedMessage>of(), Guarantee.NONE));
        assertDoesNotThrow(() -> sendBatch.invoke(client, requests, session));
    }

    @Test
    void sendBatchClosesSessionWhenTransportSendFails() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.sendBinaryAsync(any(), anyInt()))
                .thenReturn(CompletableFuture.failedFuture(new IOException("No buffer space available")));
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456",
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE)));

        try {
            Method sendBatch = AbstractWebsocketClient.class.getDeclaredMethod("sendBatch", List.class,
                                                                               WebsocketSession.class);
            sendBatch.setAccessible(true);

            List<Request> requests = List.of(new Append(MessageType.EVENT, List.<SerializedMessage>of(), Guarantee.NONE));
            assertDoesNotThrow(() -> sendBatch.invoke(client, requests, session));

            verify(session).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void sendBatchClosesSessionWhenTransportSendTimesOut() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .webSocketSendTimeout(Duration.ofMillis(10))
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.sendBinaryAsync(any(), anyInt())).thenReturn(new CompletableFuture<>());
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456",
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE)));

        try {
            Method sendBatch = AbstractWebsocketClient.class.getDeclaredMethod("sendBatch", List.class,
                                                                               WebsocketSession.class);
            sendBatch.setAccessible(true);

            List<Request> requests = List.of(new Append(MessageType.EVENT, List.<SerializedMessage>of(), Guarantee.NONE));
            assertTimeout(Duration.ofSeconds(2), () -> assertDoesNotThrow(() -> sendBatch.invoke(client, requests, session)));

            verify(session).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void abortStartsOrderlyCloseAndDoesNotAbortAfterPeerAcknowledgement() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        CloseObservingClient client = new CloseObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        CompletableFuture<Void> closeHandshake = new CompletableFuture<>() {
            @Override public CompletableFuture<Void> orTimeout(long timeout, TimeUnit unit) {
                assertEquals(client.getCloseHandshakeTimeout().toMillis(), unit.toMillis(timeout));
                return this; // The test explicitly attempts the late timeout below.
            }
        };
        when(session.closeAsync(any())).thenReturn(closeHandshake);

        try {
            client.abortForTest(session, "Ping failed");

            verify(session).closeAsync(any());
            verify(session, never()).abort(any());
            closeHandshake.complete(null);
            assertFalse(closeHandshake.completeExceptionally(new java.util.concurrent.TimeoutException()));
            verify(session, never()).abort(any());
        } finally {
            client.close();
        }
    }

    @Test
    void abortFallsBackToTransportAbortWhenPeerDoesNotAcknowledgeClose() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        CloseObservingClient client = new CloseObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.closeAsync(any())).thenReturn(new CompletableFuture<>());

        try {
            client.abortForTest(session, "Ping failed");

            verify(session).closeAsync(any());
            verify(session, timeout(1000)).abort(any());
        } finally {
            client.close();
        }
    }

    @Test
    void metricsPublishingIsIgnoredAfterClientClose() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);

        client.close();

        assertDoesNotThrow(() -> client.publishTestMetric(
                new Append(MessageType.EVENT, List.<SerializedMessage>of(), Guarantee.NONE)));
    }

    @Test
    void metricsPublishingIsIgnoredWhenMetricsClientIsClosed() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);

        try {
            websocketClient(client).getGatewayClient(MessageType.METRICS).close();

            assertDoesNotThrow(() -> client.publishTestMetric(
                    new Append(MessageType.EVENT, List.<SerializedMessage>of(), Guarantee.NONE)));
        } finally {
            client.close();
        }
    }

    @Test
    void clientResultTimingMetadataIncludesClientTimestamps() {
        Metadata metadata = AbstractWebsocketClient.clientResultTimingMetadata(
                new WebsocketResultDiagnostics.ResultTiming(
                        1_000L, 1_005L, 1_008L, 1_010L, 1_012L, 2L, 1_015L, 3L, 1_020L, 1_030L));

        assertEquals("1000", metadata.get("clientFrameReceivedTimestamp"));
        assertEquals("1005", metadata.get("clientFrameDispatchQueuedTimestamp"));
        assertEquals("1008", metadata.get("clientFrameDispatchStartedTimestamp"));
        assertEquals("1010", metadata.get("clientRuntimeDispatchQueuedTimestamp"));
        assertEquals("1012", metadata.get("clientRuntimeDispatchStartedTimestamp"));
        assertEquals("2", metadata.get("clientRuntimeQueueDuration"));
        assertEquals("1015", metadata.get("clientDecodedTimestamp"));
        assertEquals("3", metadata.get("clientDecodeDuration"));
        assertEquals("1020", metadata.get("clientCallbackQueuedTimestamp"));
        assertEquals("1030", metadata.get("clientCallbackStartedTimestamp"));
    }

    @Test
    void clientResultTimingMetadataIsEmptyWithoutTiming() {
        assertTrue(AbstractWebsocketClient.clientResultTimingMetadata(null).getEntries().isEmpty());
    }

    @Test
    void resultDiagnosticsDefaultsToRuntimeTimingMetadata() {
        WebsocketResultDiagnostics diagnostics = WebsocketResultDiagnostics.from(name -> null);
        VoidResult result = new VoidResult(42L);
        result.setRequestReceivedTimestamp(2_000L);

        Metadata metadata = diagnostics.metadata(result, WebsocketResultDiagnostics.ResultTiming.none());

        assertEquals(WebsocketResultDiagnostics.DEFAULT, diagnostics);
        assertFalse(diagnostics.captureReceiveTiming());
        assertEquals("2000", metadata.get("requestReceivedTimestamp"));
        assertFalse(metadata.containsKey("clientDecodedTimestamp"));
    }

    @Test
    void legacyTimingPropertyEnablesHeavyDiagnostics() {
        WebsocketResultDiagnostics diagnostics = WebsocketResultDiagnostics.from(
                name -> WebsocketResultDiagnostics.LEGACY_TIMING_ENABLED_PROPERTY.equals(name) ? "true" : null);

        assertEquals(WebsocketResultDiagnostics.HEAVY, diagnostics);
        assertTrue(diagnostics.captureReceiveTiming());
    }

    @Test
    void explicitDiagnosticsModeOverridesLegacyTimingProperty() {
        WebsocketResultDiagnostics diagnostics = WebsocketResultDiagnostics.from(name -> switch (name) {
            case WebsocketResultDiagnostics.MODE_PROPERTY -> "none";
            case WebsocketResultDiagnostics.LEGACY_TIMING_ENABLED_PROPERTY -> "true";
            default -> null;
        });

        assertEquals(WebsocketResultDiagnostics.NONE, diagnostics);
        assertFalse(diagnostics.captureReceiveTiming());
    }

    @Test
    void heavyDiagnosticsIncludeRuntimeAndClientTimingMetadata() {
        VoidResult result = new VoidResult(42L);
        result.setRequestReceivedTimestamp(2_000L);
        result.setResponseQueuedTimestamp(2_260L);
        result.setResponseSendStartTimestamp(2_275L);
        WebsocketResultDiagnostics.FrameTiming frameTiming = WebsocketResultDiagnostics.HEAVY.frameTiming(
                new WebsocketEndpoint.ReceiveTiming(1_000L, 1_005L, 1_008L),
                new SdkRuntimeWebsocketEndpoint.RuntimeDispatchTiming(1_009L, 1_011L, 2L));
        WebsocketResultDiagnostics.ResultTiming resultTiming = WebsocketResultDiagnostics.HEAVY.resultTiming(
                frameTiming, 1_015L, 4L, 1_020L, 1_030L);

        Metadata metadata = WebsocketResultDiagnostics.HEAVY.metadata(result, resultTiming);

        assertEquals("2260", metadata.get("responseQueuedTimestamp"));
        assertEquals("2275", metadata.get("responseSendStartTimestamp"));
        assertEquals("1000", metadata.get("clientFrameReceivedTimestamp"));
        assertEquals("1009", metadata.get("clientRuntimeDispatchQueuedTimestamp"));
        assertEquals("1011", metadata.get("clientRuntimeDispatchStartedTimestamp"));
        assertEquals("2", metadata.get("clientRuntimeQueueDuration"));
        assertEquals("1015", metadata.get("clientDecodedTimestamp"));
        assertEquals("4", metadata.get("clientDecodeDuration"));
        assertEquals("1030", metadata.get("clientCallbackStartedTimestamp"));
    }

    @Test
    void responseTimingMetadataIncludesRuntimeDeliveryTimestamps() {
        VoidResult result = new VoidResult(42L);
        result.setRequestReceivedTimestamp(2_000L);
        result.setResponseQueuedTimestamp(2_260L);
        result.setResponseSendStartTimestamp(2_275L);

        Metadata metadata = AbstractWebsocketClient.responseTimingMetadata(result);

        assertEquals("2260", metadata.get("responseQueuedTimestamp"));
        assertEquals("2275", metadata.get("responseSendStartTimestamp"));
    }

    @Test
    void serverDurationIsZeroForReplayedResponseThatPredatesRetriedRequest() {
        RequestResult result = new RequestTimingResult(42L, 1_000L, 2_000L);
        Metadata metadata = AbstractWebsocketClient.responseTimingMetadata(result);

        assertEquals(0L, AbstractWebsocketClient.serverMsDuration(result));
        assertTrue(AbstractWebsocketClient.isReplayedResponse(result));
        assertEquals("0", metadata.get("serverMsDuration"));
        assertEquals("true", metadata.get(AbstractWebsocketClient.REPLAYED_RESPONSE_METADATA_KEY));
    }

    @Test
    void serverDurationIsCalculatedFromServerRequestAndResponseTimestamps() {
        RequestResult result = new RequestTimingResult(42L, 2_250L, 2_000L);
        Metadata metadata = AbstractWebsocketClient.responseTimingMetadata(result);

        assertEquals(250L, AbstractWebsocketClient.serverMsDuration(result));
        assertFalse(AbstractWebsocketClient.isReplayedResponse(result));
        assertEquals("250", metadata.get("serverMsDuration"));
        assertFalse(metadata.containsKey(AbstractWebsocketClient.REPLAYED_RESPONSE_METADATA_KEY));
    }

    @Test
    void pingTimeoutRunsOnDedicatedWorkerInsteadOfSchedulerThread() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .pingTimeout(Duration.ZERO)
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, 2);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);
        AtomicReference<String> closeThread = new AtomicReference<>();
        when(session.closeAsync(any())).thenAnswer(invocation -> {
            closeThread.set(Thread.currentThread().getName());
            return CompletableFuture.completedFuture(null);
        });

        try {
            client.sendPing(session);

            verify(session, org.mockito.Mockito.timeout(1_000)).closeAsync(any());
            assertFalse(closeThread.get().contains("pingScheduler"));
        } finally {
            client.close();
        }
    }

    @Test
    void pongCancelsTimeoutAndSchedulesNextPing() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .pingDelay(Duration.ofMillis(10))
                .pingTimeout(Duration.ofMillis(40))
                .build();
        var scheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, scheduler);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456")));
        when(session.getRequestURI()).thenReturn(URI.create("ws://localhost"));
        when(session.isOpen()).thenReturn(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            client.onPong(ByteBuffer.allocate(0), session);
            return null;
        }).when(session).sendPing(any());

        try {
            client.onOpen(session);

            for (int i = 0; i < 3; i++) {
                assertEquals(1, scheduler.pendingTaskCount(), "Only the next ping may remain, not the old deadline");
                assertEquals(scheduler.clock().millis() + clientConfig.getPingDelay().toMillis(), scheduler.nextDeadline());
                scheduler.advance(clientConfig.getPingDelay());
                scheduler.dequeue().run();
            }
            assertEquals(1, scheduler.pendingTaskCount());
            verify(session, org.mockito.Mockito.times(3)).sendPing(any());
            verify(session, never()).closeAsync(any());
            verify(session, never()).abort(any());
        } finally {
            client.close();
        }
    }

    void connectionRetryConfigurationLogsInitialAndPeriodicFailures() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        LoggingObservingClient client = new LoggingObservingClient(mock(WebsocketConnector.class), clientConfig);

        RetryConfiguration configuration = client.retryConfiguration(URI.create("ws://localhost"), Duration.ofSeconds(1));

        configuration.getExceptionLogger().accept(retryStatus(configuration, 0));
        configuration.getExceptionLogger().accept(retryStatus(configuration, 1));
        configuration.getExceptionLogger().accept(retryStatus(configuration, 9));
        configuration.getExceptionLogger().accept(retryStatus(configuration, 10));
        configuration.getExceptionLogger().accept(retryStatus(configuration, 20));

        assertEquals(List.of(0, 10, 20), client.loggedFailureRetryCounts());
        client.close();
    }

    @Test
    void connectionRetryBackoffIsVersionedAndExplicitlyOverridable() {
        assertAll(
                () -> assertFalse(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of()))),
                () -> assertFalse(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of("fluxzero.defaults.version", "2026.09.08")))),
                () -> assertTrue(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of("fluxzero.defaults.version", "2026.09.09")))),
                () -> assertTrue(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of("fluxzero.defaults.version", "2027.01.01")))),
                () -> assertTrue(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of(
                                "fluxzero.defaults.version", "invalid",
                                AbstractWebsocketClient.RECONNECT_BACKOFF_ENABLED_PROPERTY, "true")))),
                () -> assertFalse(AbstractWebsocketClient.reconnectBackoffEnabled(
                        new SimplePropertySource(Map.of(
                                "fluxzero.defaults.version", "2027.01.01",
                                AbstractWebsocketClient.RECONNECT_BACKOFF_ENABLED_PROPERTY, "false")))),
                () -> assertThrows(IllegalArgumentException.class,
                                   () -> AbstractWebsocketClient.reconnectBackoffEnabled(
                                           new SimplePropertySource(Map.of(
                                                   "fluxzero.defaults.version", "invalid")))));
    }

    @Test
    void connectionRetryBackoffGrowsWithEqualJitterAndRemainsCappedDuringLongOutage() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        LoggingObservingClient client = new LoggingObservingClient(
                mock(WebsocketConnector.class), clientConfig,
                new SimplePropertySource(Map.of(
                        AbstractWebsocketClient.RECONNECT_BACKOFF_ENABLED_PROPERTY, "true")), 0.5);

        try {
            RetryConfiguration configuration = client.retryConfiguration(
                    URI.create("ws://localhost"), Duration.ofSeconds(1));

            assertAll(
                    () -> assertEquals(Duration.ofMillis(750),
                                       configuration.resolveDelay(retryStatus(configuration, 0))),
                    () -> assertEquals(Duration.ofMillis(1_500),
                                       configuration.resolveDelay(retryStatus(configuration, 1))),
                    () -> assertEquals(Duration.ofSeconds(3),
                                       configuration.resolveDelay(retryStatus(configuration, 2))),
                    () -> assertEquals(Duration.ofSeconds(12),
                                       configuration.resolveDelay(retryStatus(configuration, 4))),
                    () -> assertEquals(Duration.ofSeconds(12),
                                       configuration.resolveDelay(retryStatus(configuration, 5))),
                    () -> assertEquals(Duration.ofSeconds(12),
                                       configuration.resolveDelay(retryStatus(configuration, 1_000))),
                    () -> assertTrue(configuration.getErrorTest().test(new IOException("unreachable"))));

            client.close();
            assertFalse(configuration.getErrorTest().test(new IOException("cancelled")));
        } finally {
            client.close();
        }
    }

    @Test
    void connectionRetryCompatibilityModeKeepsFixedDelay() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        LoggingObservingClient client = new LoggingObservingClient(
                mock(WebsocketConnector.class), clientConfig,
                new SimplePropertySource(Map.of()), 0.5);

        try {
            RetryConfiguration configuration = client.retryConfiguration(
                    URI.create("ws://localhost"), Duration.ofSeconds(1));

            assertAll(
                    () -> assertEquals(Duration.ofSeconds(1),
                                       configuration.resolveDelay(retryStatus(configuration, 0))),
                    () -> assertEquals(Duration.ofSeconds(1),
                                       configuration.resolveDelay(retryStatus(configuration, 1_000))));
        } finally {
            client.close();
        }
    }

    @Test
    void connectionRetryBackoffResetsAndSpreadsClientsAfterRecovery() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        List<Double> jitterFractions = List.of(0.0, 0.2, 0.4, 0.6, 0.8);
        List<Duration> firstRetryDelays = jitterFractions.stream().map(jitter -> {
            LoggingObservingClient client = new LoggingObservingClient(
                    mock(WebsocketConnector.class), clientConfig,
                    new SimplePropertySource(Map.of(
                            AbstractWebsocketClient.RECONNECT_BACKOFF_ENABLED_PROPERTY, "true")), jitter);
            try {
                RetryConfiguration configuration = client.retryConfiguration(
                        URI.create("ws://localhost"), Duration.ofSeconds(1));
                Duration firstCycle = configuration.resolveDelay(retryStatus(configuration, 0));
                Duration recoveredCycle = configuration.resolveDelay(retryStatus(configuration, 0));
                assertEquals(firstCycle, recoveredCycle);
                return firstCycle;
            } finally {
                client.close();
            }
        }).toList();

        assertEquals(jitterFractions.size(), Set.copyOf(firstRetryDelays).size());
        assertTrue(firstRetryDelays.stream().allMatch(
                delay -> delay.compareTo(Duration.ofMillis(500)) >= 0
                         && delay.compareTo(Duration.ofSeconds(1)) < 0));
    }

    @Test
    void connectionRetryConfigurationLogsReconnectSuccessWithRetryCount() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        LoggingObservingClient client = new LoggingObservingClient(mock(WebsocketConnector.class), clientConfig);

        RetryConfiguration configuration = client.retryConfiguration(URI.create("ws://localhost"), Duration.ofSeconds(1));
        configuration.getSuccessLogger().accept(RetryStatus.builder()
                                                   .retryConfiguration(configuration)
                                                   .task("connect")
                                                   .numberOfTimesRetried(3)
                                                   .build());

        assertEquals(List.of(3), client.loggedSuccessRetryCounts());
        client.close();
    }

    @Test
    void connectAttemptUsesOuterFailsafeTimeout() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .connectionTimeout(Duration.ofMillis(20))
                .build();
        BlockingWebsocketConnector container = new BlockingWebsocketConnector();

        try (TimeoutObservingClient client = new TimeoutObservingClient(container, clientConfig,
                                                                        Duration.ofMillis(10))) {
            // Active-task interruption is covered at the timebox owner with a deterministic task-start barrier.
            assertTimeout(Duration.ofSeconds(2), () -> assertThrows(TimeoutException.class, client::connectOnce));
        }
    }

    @Test
    void onCloseRetriesOutstandingRequestsAsynchronouslyWhenBacklogExists() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        RetryObservingClient client = new RetryObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        @SuppressWarnings("unchecked")
        Backlog<Request> backlog = mock(Backlog.class);
        sessionBacklogs(client).put("client123_runtime456", backlog);

        ExecutorService callerExecutor = Executors.newSingleThreadExecutor();
        AtomicReference<String> onCloseThread = new AtomicReference<>();
        try {
            Future<?> onCloseFuture = callerExecutor.submit(() -> {
                onCloseThread.set(Thread.currentThread().getName());
                client.onClose(session, new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "boom"));
            });

            assertTrue(client.retryStarted.await(1, TimeUnit.SECONDS));
            // The retry is held until this test releases it, so a close callback that returns did not wait for it.
            // The retry may start before the calling thread has returned, so wait for the return itself.
            onCloseFuture.get(1, TimeUnit.SECONDS);
            assertFalse(client.retryFinished.get());
            assertEquals("client123_runtime456", client.retrySessionId.get());
            assertNotEquals(onCloseThread.get(), client.retryThread.get());
            verify(backlog).shutDown();
        } finally {
            client.allowRetryToFinish.countDown();
            callerExecutor.shutdownNow();
            client.close();
        }
    }

    @Test
    void onCloseSkipsOutstandingRequestRetryWhenNoBacklogExists() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        RetryObservingClient client = new RetryObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onClose(session, new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "boom"));

            assertEquals(0, client.retrySchedules.get());
        } finally {
            client.allowRetryToFinish.countDown();
            client.close();
        }
    }

    @Test
    void onCloseSkipsOutstandingRequestRetryWhenClientIsClosed() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        RetryObservingClient client = new RetryObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        @SuppressWarnings("unchecked")
        Backlog<Request> backlog = mock(Backlog.class);
        sessionBacklogs(client).put("client123_runtime456", backlog);
        client.close();

        client.onClose(session, new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "boom"));

        assertEquals(0, client.retrySchedules.get());
        verify(backlog).shutDown();
    }

    @Test
    void onCloseAbortsOpenSessionsWhileClientIsOpen() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mock(WebsocketSession.class);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, "client123",
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, "runtime456")));
        when(session.getRequestURI()).thenReturn(URI.create("ws://localhost"));
        when(session.isOpen()).thenReturn(true);

        try {
            client.handleClose(session, new WebsocketCloseReason(WebsocketCloseReason.GOING_AWAY, "shutdown"));
            client.handleClose(session, new WebsocketCloseReason(WebsocketCloseReason.NORMAL_CLOSURE, "done"));
            client.handleClose(session, new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "abort"));

            verify(session, times(3)).abort(any());
            client.close();
            client.handleClose(session, new WebsocketCloseReason(WebsocketCloseReason.GOING_AWAY, "shutdown"));

            verify(session, times(3)).abort(any());
        } finally {
            client.close();
        }
    }

    @Test
    void pongCancelsDeadlineBeforeResultExecutorCallbackRuns() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        CallbackObservingClient client = new CallbackObservingClient(
                mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);
            ThrowingRunnable staleTimeout = taskScheduler.dequeue();
            client.onPong(ByteBuffer.allocate(0), session);
            assertTrue(client.pongHandled.await(1, TimeUnit.SECONDS));
            staleTimeout.run();

            verify(session, never()).closeAsync(any());
            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "Receiving a pong should replace its deadline before result callbacks can finish");
        } finally {
            client.allowPongToFinish.countDown();
            client.close();
        }
    }

    @Test
    void pongDoesNotScheduleAnotherPingForClosedSession() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true, false);

        try {
            client.sendPing(session);
            client.onPong(ByteBuffer.allocate(0), session);

            assertEquals(0, taskScheduler.pendingTaskCount());
        } finally {
            client.close();
        }
    }

    @Test
    void pingIsNotSentWhenSessionClosesBeforeDeadlineRegistration() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true, false);

        try {
            assertDoesNotThrow(() -> client.sendPing(session));

            verify(session, never()).sendPing(any());
            assertEquals(0, taskScheduler.pendingTaskCount());
        } finally {
            client.close();
        }
    }

    @Test
    void stalePingTimeoutDoesNotAbortSessionAfterPongWasHandled() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        PongSchedulingClient client = new PongSchedulingClient(
                mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);
            ThrowingRunnable staleTimeout = taskScheduler.dequeue();

            client.onPong(ByteBuffer.allocate(0), session);
            assertTrue(client.pongHandled.await(1, TimeUnit.SECONDS));
            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "Pong handling should schedule the next ping before the stale timeout runs");
            staleTimeout.run();

            verify(session, never()).closeAsync(any());
            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "A stale timeout must not remove the next ping registration");
        } finally {
            client.close();
        }
    }

    @Test
    void activePingTimeoutStillAbortsSession() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);
            ThrowingRunnable activeTimeout = taskScheduler.dequeue();

            activeTimeout.run();

            verify(session).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void localRuntimeBackpressureFencesAnAlreadyQueuedPingTimeoutAndResumesPings() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);
            ThrowingRunnable staleTimeout = taskScheduler.dequeue();

            client.onRuntimeIngressBackpressure(
                    session, true,
                    runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES));
            staleTimeout.run();

            verify(session, never()).closeAsync(any());
            verify(session, times(1)).sendPing(any());
            assertEquals(0, taskScheduler.pendingTaskCount());

            client.onRuntimeIngressBackpressure(
                    session, false,
                    runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES - 1));

            assertEquals(1, taskScheduler.pendingTaskCount());
        } finally {
            client.close();
        }
    }

    @Test
    void repeatedCapacityPausesKeepOneDelayedPingAndPublishPressureOncePerSession() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        AtomicInteger publishedMetrics = new AtomicInteger();
        CountDownLatch firstMetric = new CountDownLatch(1);
        CountDownLatch secondMetric = new CountDownLatch(2);
        CountDownLatch finishMetric = new CountDownLatch(1);
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                publishedMetrics.incrementAndGet();
                firstMetric.countDown();
                secondMetric.countDown();
                try {
                    assertTrue(finishMetric.await(1, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.schedulePing(session);
            assertEquals(1, taskScheduler.pendingTaskCount());

            client.onRuntimeIngressBackpressure(
                    session, true,
                    runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES));
            assertTrue(firstMetric.await(1, TimeUnit.SECONDS));
            assertEquals(2, taskScheduler.pendingTaskCount(),
                         "The metric publication has its own timeout alongside the unchanged heartbeat");
            finishMetric.countDown();
            assertTrue(taskScheduler.awaitPendingTaskCount(1, Duration.ofSeconds(1)),
                       "Completing metric publication must remove only its timeout");

            for (int i = 0; i < 100; i++) {
                client.onRuntimeIngressBackpressure(
                        session, true,
                        runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES));
                client.onRuntimeIngressBackpressure(
                        session, false,
                        runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES - 1));
            }

            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "Capacity transitions must not cancel and recreate an unsent heartbeat");
            assertTrue(firstMetric.await(1, TimeUnit.SECONDS));
            assertFalse(secondMetric.await(50, TimeUnit.MILLISECONDS));
            assertEquals(1, publishedMetrics.get(),
                         "Normal sustained capacity pressure is diagnosed once per physical session");
        } finally {
            finishMetric.countDown();
            client.close();
        }
    }

    @Test
    void retainedRuntimeIngressStallsOnceAndRecoversOnFunctionalCompletion() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        CountDownLatch metricsPublished = new CountDownLatch(2);
        List<WebsocketTransportMetric.Event> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                events.add(metric.event());
                metricsPublished.countDown();
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 2, 1L);
            assertEquals(1, taskScheduler.pendingTaskCount());

            taskScheduler.advance(clientConfig.getPingTimeout());
            taskScheduler.dequeue().run();
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 1, 2L);

            assertTrue(metricsPublished.await(1, TimeUnit.SECONDS));
            assertEquals(List.of(WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED,
                                 WebsocketTransportMetric.Event.RUNTIME_INGRESS_RECOVERED), events);
            assertTrue(taskScheduler.awaitPendingTaskCount(1, Duration.ofSeconds(1)),
                       "Remaining retained work should start a fresh progress deadline");
            verify(session, never()).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void controlledShutdownSuppressesQueuedStallsAndLateProgressWithoutClosingTransport() throws Exception {
        WebSocketClient application = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("test-client").build());
        WebSocketClient namespace = (WebSocketClient) application.forNamespace("secondary");
        ManuallyTriggeredTaskScheduler scheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                namespace, true, transportMetricsProperties(), scheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        try {
            client.onRuntimeIngressProgress(session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 1L);
            var queuedStall = scheduler.dequeue();
            application.prepareShutdown();
            assertTrue(namespace.isShuttingDown());
            assertTrue(((WebSocketClient) application.forNamespace("late")).isShuttingDown());
            scheduler.advance(application.getClientConfig().getPingTimeout());
            queuedStall.run();
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 1, 2L);
            client.onRuntimeIngressProgress(mockSession("late_session"),
                    RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 1L);
            for (var event : List.of(WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED,
                                     WebsocketTransportMetric.Event.RUNTIME_INGRESS_RECOVERED)) {
                client.emitTransportMetricAsync(event, session, runtimeDataState(1, 1L, 0, 1)).join();
            }
            assertEquals(0, scheduler.pendingTaskCount());
            assertNull(client.transportMetric.get());
            verify(session, never()).closeAsync(any());
            // Other transport diagnostics remain available while shutdown callbacks drain.
            client.emitTransportMetricAsync(WebsocketTransportMetric.Event.PING_TIMEOUT,
                                            session, runtimeDataState(0, 0L, 0, 0)).join();
            assertEquals(WebsocketTransportMetric.Event.PING_TIMEOUT, client.transportMetric.get().event());
        } finally {
            client.close();
        }
    }

    @Test
    void controlledShutdownSuppressesPreviouslyScheduledStallCloseAndRecovery() throws Exception {
        WebSocketClient application = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("test-client")
                .runtimeIngressStallCloseTimeout(Duration.ofSeconds(30)).build());
        ManuallyTriggeredTaskScheduler scheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                application, true, transportMetricsProperties(), scheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);
        try {
            client.onRuntimeIngressProgress(session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 1L);
            scheduler.advance(application.getClientConfig().getPingTimeout());
            scheduler.dequeue().run();
            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            assertTrue(scheduler.awaitPendingTaskCount(1, Duration.ofSeconds(1)));
            var queuedClose = scheduler.dequeue();
            application.prepareShutdown();
            scheduler.advance(Duration.ofSeconds(30));
            queuedClose.run();
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 0, 2L);
            assertEquals(0, scheduler.pendingTaskCount());
            assertEquals(WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED, client.transportMetric.get().event());
            verify(session, never()).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void idleRuntimeIngressNeverSchedulesOrEmitsStall() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 0, 1L);

            assertEquals(0, taskScheduler.pendingTaskCount());
            assertNull(client.transportMetric.get());
        } finally {
            client.close();
        }
    }

    @Test
    void olderParallelCompletionCannotRestartStallMonitoringAfterIngressDrained() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 2, 1L);
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 0, 3L);
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 1, 2L);

            assertEquals(0, taskScheduler.pendingTaskCount(),
                         "A stale completion snapshot must not re-arm a drained ingress watchdog");
        } finally {
            client.close();
        }
    }

    @Test
    void newIngressBurstGetsFreshStallDeadlineAfterPreviousBurstDrained() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .pingTimeout(Duration.ofSeconds(10))
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 1L);
            taskScheduler.advance(Duration.ofSeconds(4));
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 0, 2L);
            taskScheduler.advance(Duration.ofSeconds(4));
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 3L);

            assertEquals(18_000L, taskScheduler.nextDeadline());
        } finally {
            client.close();
        }
    }

    @Test
    void functionalProgressExtendsStallDeadlineFromLatestCompletionWithoutPerMessageRescheduling() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .pingTimeout(Duration.ofSeconds(10))
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 2, 1L);
            taskScheduler.advance(Duration.ofSeconds(4));
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED, 1, 2L);

            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "A completion should update the rolling watchdog instead of replacing its task");
            taskScheduler.advance(Duration.ofSeconds(6));
            taskScheduler.dequeue().run();

            assertNull(client.transportMetric.get());
            assertEquals(1, taskScheduler.pendingTaskCount(),
                         "The original deadline should retain one watchdog task");
            assertEquals(14_000L, taskScheduler.nextDeadline(),
                         "The next deadline should be one ping timeout after the latest completion");

            taskScheduler.advance(Duration.ofSeconds(4));
            taskScheduler.dequeue().run();

            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            assertEquals(WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED,
                         client.transportMetric.get().event());
        } finally {
            client.close();
        }
    }

    @Test
    void explicitlyConfiguredStallCloseTimeoutClosesOnlyAfterStall() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .runtimeIngressStallCloseTimeout(Duration.ofSeconds(30))
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TestClient client = new TestClient(mock(WebsocketConnector.class), clientConfig, taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.onRuntimeIngressProgress(
                    session, RuntimeIngressController.Progress.RETAINED_WORK_STARTED, 1, 1L);

            taskScheduler.advance(clientConfig.getPingTimeout());
            taskScheduler.dequeue().run();
            verify(session, never()).closeAsync(any());
            assertEquals(1, taskScheduler.pendingTaskCount());

            taskScheduler.advance(clientConfig.getRuntimeIngressStallCloseTimeout());
            taskScheduler.dequeue().run();

            verify(session).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void runtimeIngressOverflowPublishesSparseTransportMetric() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .maxConcurrentRuntimeWebSocketMessages(2)
                .maxRetainedRuntimeWebSocketMessages(11)
                .maxRetainedRuntimeWebSocketBytes(8L * 1024 * 1024)
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), new ManuallyTriggeredTaskScheduler());
        WebsocketSession session = mockSession("client123_runtime456");
        session.getUserProperties().put(AbstractWebsocketClient.RUNTIME_VERSION_USER_PROPERTY, "9.8.7");
        JdkWebSocketSession.RuntimeDataDispatchException overflow =
                JdkWebSocketSession.RuntimeDataDispatchException.overflow(
                        runtimeDataState(2, 4_096L, 2, 0, 2, 11, 8L * 1024 * 1024));

        try {
            client.handleError(session, overflow);

            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            WebsocketTransportMetric metric = client.transportMetric.get();
            assertEquals(WebsocketTransportMetric.Event.RUNTIME_INGRESS_OVERFLOW, metric.event());
            assertEquals(2, metric.retainedMessages());
            assertEquals(4_096L, metric.retainedBytes());
            assertEquals(2, metric.inFlightMessages());
            assertEquals(4_096L, metric.inFlightBytes());
            assertEquals(2, metric.activeMessages());
            assertEquals(4_096L, metric.activeBytes());
            assertEquals(0, metric.admittedMessages());
            assertEquals(0L, metric.admittedBytes());
            assertEquals(0, metric.pendingMessages());
            assertEquals(0L, metric.pendingBytes());
            assertEquals(clientConfig.getMaxConcurrentRuntimeWebSocketMessages(), metric.maxConcurrency());
            assertEquals(clientConfig.getMaxRetainedRuntimeWebSocketMessages(), metric.maxRetainedMessages());
            assertEquals(clientConfig.getMaxRetainedRuntimeWebSocketBytes(), metric.maxRetainedBytes());
            assertEquals(0L, metric.deferredFrameBytes());
            assertFalse(metric.ingressBackpressured());
            assertEquals(0, metric.completionWorkGroups());
            assertEquals(0, metric.pendingCompletionAdmissions());
            assertEquals(0, metric.activeResultCompletions());
            assertEquals(0, metric.pendingResultCompletions());
            assertEquals(clientConfig.getMaxConcurrentRuntimeResultCompletions(),
                         metric.maxCompletionConcurrency());
            assertEquals(0L, metric.stallCloseTimeoutMillis());
            assertEquals(Runtime.version().feature(), metric.javaFeatureVersion());
            assertEquals("custom-connector", metric.workerMode());
            assertEquals("sdk-default-virtual-thread-per-task",
                         metric.completionWorkerMode());
            assertEquals("9.8.7", metric.runtimeVersion());
        } finally {
            client.close();
        }
    }

    @Test
    void runtimeIngressBackpressureMetricIncludesEffectiveCompletionAndStallLimits() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .maxConcurrentRuntimeResultCompletions(5)
                .runtimeIngressStallCloseTimeout(Duration.ofSeconds(30))
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), new ManuallyTriggeredTaskScheduler());
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.onRuntimeIngressBackpressure(
                    session, true,
                    runtimeIngressState(JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES));

            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            WebsocketTransportMetric metric = client.transportMetric.get();
            assertEquals(WebsocketTransportMetric.Event.RUNTIME_INGRESS_BACKPRESSURED, metric.event());
            assertTrue(metric.ingressBackpressured());
            assertEquals(5, metric.maxCompletionConcurrency());
            assertEquals(Duration.ofSeconds(30).toMillis(), metric.stallCloseTimeoutMillis());
        } finally {
            client.close();
        }
    }

    @Test
    void runtimeExecutorRejectionPublishesSparseTransportMetric() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), new ManuallyTriggeredTaskScheduler());
        WebsocketSession session = mockSession("client123_runtime456");
        JdkWebSocketSession.RuntimeDataDispatchException rejection =
                JdkWebSocketSession.RuntimeDataDispatchException.executorRejected(
                        runtimeDataState(1, 1_024L, 0, 1),
                        new IllegalStateException("executor unavailable"));

        try {
            client.handleError(session, rejection);

            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            WebsocketTransportMetric metric = client.transportMetric.get();
            assertEquals(WebsocketTransportMetric.Event.RUNTIME_EXECUTOR_REJECTED, metric.event());
            assertEquals(1, metric.retainedMessages());
            assertEquals(1_024L, metric.retainedBytes());
            assertEquals(0, metric.inFlightMessages());
            assertEquals(0L, metric.inFlightBytes());
            assertEquals(0, metric.activeMessages());
            assertEquals(0L, metric.activeBytes());
            assertEquals(1, metric.pendingMessages());
            assertEquals(1_024L, metric.pendingBytes());
        } finally {
            client.close();
        }
    }

    @Test
    void transportMetricsAreSuppressedForMetricsWebsocket() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("metrics-client")
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, false, transportMetricsProperties(), new ManuallyTriggeredTaskScheduler());
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.handleError(session, JdkWebSocketSession.RuntimeDataDispatchException.overflow(
                    runtimeDataState(2, 4_096L, 2, 0)));

            assertNull(client.transportMetric.get());
        } finally {
            client.close();
        }
    }

    @Test
    void pingTimeoutPublishesSparseTransportMetricAfterStartingSessionClose() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler);
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);
            taskScheduler.dequeue().run();

            assertTrue(client.transportMetricPublished.await(1, TimeUnit.SECONDS));
            assertEquals(WebsocketTransportMetric.Event.PING_TIMEOUT,
                         client.transportMetric.get().event());
            verify(session).closeAsync(any());
        } finally {
            client.close();
        }
    }

    @Test
    void transportMetricsAreSuppressedWhenMetricsAreDisabled() {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .disableMetrics(true)
                .build();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), new ManuallyTriggeredTaskScheduler());
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.handleError(session, JdkWebSocketSession.RuntimeDataDispatchException.overflow(
                    runtimeDataState(2, 4_096L, 2, 0)));

            assertNull(client.transportMetric.get());
        } finally {
            client.close();
        }
    }

    @Test
    void transportMetricFailureDoesNotPreventPingTimeoutClose() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        CountDownLatch metricPublicationAttempted = new CountDownLatch(1);
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                metricPublicationAttempted.countDown();
                throw new IllegalStateException("metrics unavailable");
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);

        try {
            client.sendPing(session);

            assertDoesNotThrow(() -> taskScheduler.dequeue().run());
            verify(session).closeAsync(any());
            assertTrue(metricPublicationAttempted.await(1, TimeUnit.SECONDS));
        } finally {
            client.close();
        }
    }

    @Test
    void transportMetricPublicationCannotDelayPingTimeoutClose() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        CountDownLatch metricStarted = new CountDownLatch(1);
        CountDownLatch releaseMetric = new CountDownLatch(1);
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                metricStarted.countDown();
                try {
                    releaseMetric.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        when(session.isOpen()).thenReturn(true);
        ExecutorService timeoutExecutor = Executors.newSingleThreadExecutor();

        try {
            client.sendPing(session);
            Future<?> timeout = timeoutExecutor.submit(() -> {
                try {
                    taskScheduler.dequeue().run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            assertTrue(metricStarted.await(1, TimeUnit.SECONDS));
            verify(session, org.mockito.Mockito.timeout(250)).closeAsync(any());
            releaseMetric.countDown();
            timeout.get(1, TimeUnit.SECONDS);
        } finally {
            releaseMetric.countDown();
            timeoutExecutor.shutdownNow();
            client.close();
        }
    }

    @Test
    void transportMetricPublicationIsSingleFlightTimeboxedAndIndependentFromResultHandling() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        AtomicInteger publicationAttempts = new AtomicInteger();
        CountDownLatch metricStarted = new CountDownLatch(1);
        CountDownLatch metricInterrupted = new CountDownLatch(1);
        CountDownLatch releaseMetric = new CountDownLatch(1);
        CountDownLatch metricStopped = new CountDownLatch(1);
        CountDownLatch pongHandled = new CountDownLatch(1);
        AtomicBoolean metricWorkerIsDaemon = new AtomicBoolean();
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                publicationAttempts.incrementAndGet();
                metricWorkerIsDaemon.set(Thread.currentThread().isDaemon());
                metricStarted.countDown();
                try {
                    while (true) {
                        try {
                            releaseMetric.await();
                            break;
                        } catch (InterruptedException e) {
                            metricInterrupted.countDown();
                            // Deliberately model a non-cooperative publisher until explicitly released.
                        }
                    }
                } finally {
                    metricStopped.countDown();
                }
            }

            @Override
            protected void handlePong(WebsocketSession session) {
                pongHandled.countDown();
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");

        try {
            client.emitTransportMetricAsync(
                    WebsocketTransportMetric.Event.PING_TIMEOUT, session, runtimeDataState(0, 0L, 0, 0));
            assertTrue(metricStarted.await(1, TimeUnit.SECONDS));
            assertTrue(metricWorkerIsDaemon.get());

            for (int i = 0; i < 1_000; i++) {
                client.emitTransportMetricAsync(
                        WebsocketTransportMetric.Event.RUNTIME_INGRESS_OVERFLOW, session,
                        runtimeDataState(1, 1L, 0, 1));
            }
            assertEquals(1, publicationAttempts.get());

            client.onPong(ByteBuffer.allocate(0), session);
            assertTrue(pongHandled.await(1, TimeUnit.SECONDS));

            assertEquals(1, taskScheduler.pendingTaskCount());
            taskScheduler.advance(client.transportMetricPublicationTimeout());
            taskScheduler.dequeue().run();
            assertTrue(metricInterrupted.await(1, TimeUnit.SECONDS));

            for (int i = 0; i < 1_000; i++) {
                client.emitTransportMetricAsync(
                        WebsocketTransportMetric.Event.RUNTIME_EXECUTOR_REJECTED, session,
                        runtimeDataState(1, 1L, 0, 1));
            }
            assertEquals(1, publicationAttempts.get());
            assertTimeout(Duration.ofMillis(500), () -> client.close());
        } finally {
            releaseMetric.countDown();
            assertTrue(metricStopped.await(1, TimeUnit.SECONDS));
            client.close();
        }
    }

    @Test
    void transportMetricPublicationResumesAfterTimedOutWorkerStops() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        ManuallyTriggeredTaskScheduler taskScheduler = new ManuallyTriggeredTaskScheduler();
        AtomicInteger publicationAttempts = new AtomicInteger();
        CountDownLatch firstMetricStarted = new CountDownLatch(1);
        CountDownLatch firstMetricStopped = new CountDownLatch(1);
        CountDownLatch secondMetricPublished = new CountDownLatch(1);
        TransportMetricObservingClient client = new TransportMetricObservingClient(
                clientConfig, true, transportMetricsProperties(), taskScheduler) {
            @Override
            void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
                if (publicationAttempts.incrementAndGet() == 1) {
                    firstMetricStarted.countDown();
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        firstMetricStopped.countDown();
                    }
                } else {
                    secondMetricPublished.countDown();
                }
            }
        };
        WebsocketSession session = mockSession("client123_runtime456");
        ExecutorService observer = Executors.newSingleThreadExecutor();

        try {
            client.emitTransportMetricAsync(
                    WebsocketTransportMetric.Event.PING_TIMEOUT, session, runtimeDataState(0, 0L, 0, 0));
            assertTrue(firstMetricStarted.await(1, TimeUnit.SECONDS));

            taskScheduler.advance(client.transportMetricPublicationTimeout());
            taskScheduler.dequeue().run();
            assertTrue(firstMetricStopped.await(1, TimeUnit.SECONDS));
            observer.submit(() -> {
                while (client.transportMetricPublicationInFlight()) {
                    Thread.onSpinWait();
                }
            }).get(1, TimeUnit.SECONDS);

            client.emitTransportMetricAsync(
                    WebsocketTransportMetric.Event.RUNTIME_INGRESS_RECOVERED, session,
                    runtimeDataState(0, 0L, 0, 0));
            assertTrue(secondMetricPublished.await(1, TimeUnit.SECONDS));
            assertEquals(2, publicationAttempts.get());
        } finally {
            observer.shutdownNow();
            client.close();
        }
    }

    @Test
    void onPongIsHandledAsynchronously() throws Exception {
        WebSocketClient.ClientConfig clientConfig = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost")
                .name("test-client")
                .build();
        CallbackObservingClient client = new CallbackObservingClient(mock(WebsocketConnector.class), clientConfig);
        WebsocketSession session = mockSession("client123_runtime456");
        ExecutorService callerExecutor = Executors.newSingleThreadExecutor();
        AtomicReference<String> callerThread = new AtomicReference<>();

        try {
            Future<?> onPongFuture = callerExecutor.submit(() -> {
                callerThread.set(Thread.currentThread().getName());
                client.onPong(ByteBuffer.allocate(0), session);
            });

            assertTrue(client.pongHandled.await(1, TimeUnit.SECONDS));
            onPongFuture.get(1, TimeUnit.SECONDS);
            assertNotEquals(callerThread.get(), client.pongThread.get());
        } finally {
            client.allowPongToFinish.countDown();
            callerExecutor.shutdownNow();
            client.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Backlog<Request>> sessionBacklogs(AbstractWebsocketClient client) throws Exception {
        Field field = AbstractWebsocketClient.class.getDeclaredField("sessionBacklogs");
        field.setAccessible(true);
        return (Map<String, Backlog<Request>>) field.get(client);
    }

    private static WebsocketSession mockSession(String sessionId) {
        WebsocketSession session = mock(WebsocketSession.class);
        String[] parts = sessionId.split("_", 2);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.CLIENT_SESSION_ID_USER_PROPERTY, parts[0],
                AbstractWebsocketClient.RUNTIME_SESSION_ID_USER_PROPERTY, parts[1])));
        when(session.getRequestURI()).thenReturn(URI.create("ws://localhost"));
        when(session.isOpen()).thenReturn(false);
        return session;
    }

    private static RetryStatus retryStatus(RetryConfiguration configuration, int retryCount) {
        return RetryStatus.builder()
                .retryConfiguration(configuration)
                .task("connect")
                .exception(new IllegalStateException("boom-" + retryCount))
                .numberOfTimesRetried(retryCount)
                .build();
    }

    private static SimplePropertySource transportMetricsProperties() {
        return new SimplePropertySource(Map.of(
                AbstractWebsocketClient.TRANSPORT_METRICS_ENABLED_PROPERTY, "true"));
    }

    private static JdkWebSocketSession.RuntimeDataState runtimeDataState(
            int retainedMessages, long retainedBytes, int inFlightMessages, int pendingMessages) {
        return runtimeDataState(retainedMessages, retainedBytes, inFlightMessages, pendingMessages,
                                JdkWebSocketSession.DEFAULT_MAX_CONCURRENT_RUNTIME_MESSAGES,
                                JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES,
                                JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_BYTES);
    }

    private static JdkWebSocketSession.RuntimeDataState runtimeDataState(
            int retainedMessages, long retainedBytes, int inFlightMessages, int pendingMessages,
            int maxConcurrency, int maxRetainedMessages, long maxRetainedBytes) {
        return new JdkWebSocketSession.RuntimeDataState(
                retainedMessages, retainedBytes, inFlightMessages,
                inFlightMessages == 0 ? 0L : retainedBytes,
                inFlightMessages, inFlightMessages == 0 ? 0L : retainedBytes,
                0, 0L,
                pendingMessages, pendingMessages == 0 ? 0L : retainedBytes,
                maxConcurrency, maxRetainedMessages, maxRetainedBytes, 0L, 0L);
    }

    private static RuntimeIngressController.State runtimeIngressState(int retainedMessages) {
        return new RuntimeIngressController.State(
                retainedMessages, retainedMessages, retainedMessages, retainedMessages,
                retainedMessages, retainedMessages, 0, 0L, 0, 0L,
                JdkWebSocketSession.DEFAULT_MAX_CONCURRENT_RUNTIME_MESSAGES,
                JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_MESSAGES,
                JdkWebSocketSession.DEFAULT_MAX_RETAINED_RUNTIME_BYTES);
    }

    private static WebSocketClient websocketClient(AbstractWebsocketClient client) throws Exception {
        Field field = AbstractWebsocketClient.class.getDeclaredField("client");
        field.setAccessible(true);
        return (WebSocketClient) field.get(client);
    }

    private static class TestClient extends AbstractWebsocketClient {
        TestClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            this(container, clientConfig, 1);
        }

        TestClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig, int numberOfSessions) {
            super(container, URI.create("ws://localhost"), WebSocketClient.newInstance(clientConfig),
                  true, Duration.ofSeconds(1), defaultObjectMapper, numberOfSessions);
        }

        TestClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                   TaskScheduler pingScheduler) {
            super(container, URI.create("ws://localhost"), WebSocketClient.newInstance(clientConfig),
                  true, Duration.ofSeconds(1), defaultObjectMapper, 1,
                  new SimplePropertySource(Map.of()), (client, numberOfSessions) -> pingScheduler);
        }

        TestClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                   SimplePropertySource propertySource) {
            super(container, URI.create("ws://localhost"), WebSocketClient.newInstance(clientConfig),
                  true, Duration.ofSeconds(1), defaultObjectMapper, 1, propertySource,
                  (client, numberOfSessions) -> new ManuallyTriggeredTaskScheduler());
        }

        void publishTestMetric(Append append) {
            tryPublishMetrics(append, Metadata.empty());
        }

        @Override
        void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
            // Transport metric publication is tested independently by TransportMetricObservingClient.
        }
    }

    private static class CloseObservingClient extends TestClient {
        CloseObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        void abortForTest(WebsocketSession session, String reason) {
            abort(session, reason);
        }

        @Override
        protected Duration getCloseHandshakeTimeout() {
            return Duration.ofMillis(100);
        }
    }

    private record RequestTimingResult(long requestId, long timestamp,
                                       long requestReceivedTimestamp) implements RequestResult {
        @Override
        public long getRequestId() {
            return requestId;
        }

        @Override
        public long getTimestamp() {
            return timestamp;
        }

        @Override
        public long getRequestReceivedTimestamp() {
            return requestReceivedTimestamp;
        }
    }

    private static class RetryObservingClient extends TestClient {
        private final CountDownLatch retryStarted = new CountDownLatch(1);
        private final CountDownLatch allowRetryToFinish = new CountDownLatch(1);
        private final AtomicReference<String> retryThread = new AtomicReference<>();
        private final AtomicReference<String> retrySessionId = new AtomicReference<>();
        private final AtomicInteger retrySchedules = new AtomicInteger();
        private final AtomicBoolean retryFinished = new AtomicBoolean();
        private final ExecutorService retryExecutor = Executors.newSingleThreadExecutor(new NamedThreadFactory());

        RetryObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        @Override
        protected void retryOutstandingRequestsAsync(String sessionId) {
            retrySchedules.incrementAndGet();
            retryExecutor.execute(() -> retryOutstandingRequests(sessionId));
        }

        @Override
        protected void retryOutstandingRequests(String sessionId) {
            retryThread.set(Thread.currentThread().getName());
            retrySessionId.set(sessionId);
            retryStarted.countDown();
            try {
                allowRetryToFinish.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                retryFinished.set(true);
            }
        }

        @Override
        public void close() {
            retryExecutor.shutdownNow();
            super.close();
        }
    }

    private static class CallbackObservingClient extends TestClient {
        private final CountDownLatch pongHandled = new CountDownLatch(1);
        private final CountDownLatch allowPongToFinish = new CountDownLatch(1);
        private final AtomicReference<String> pongThread = new AtomicReference<>();

        CallbackObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        CallbackObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                                TaskScheduler pingScheduler) {
            super(container, clientConfig, pingScheduler);
        }

        @Override
        protected void handlePong(WebsocketSession session) {
            pongThread.set(Thread.currentThread().getName());
            pongHandled.countDown();
            try {
                allowPongToFinish.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static class ResultCallbackObservingClient extends TestClient {
        private final CountDownLatch resultHandled = new CountDownLatch(1);
        private final AtomicReference<String> resultThread = new AtomicReference<>();

        ResultCallbackObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        @Override
        protected void handleResult(RequestResult result, String batchId, String sessionId,
                                    WebsocketResultDiagnostics.ResultTiming clientResultTiming) {
            resultThread.set(Thread.currentThread().getName());
            resultHandled.countDown();
        }
    }

    private static class PongSchedulingClient extends TestClient {
        private final CountDownLatch pongHandled = new CountDownLatch(1);

        PongSchedulingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        PongSchedulingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                             TaskScheduler pingScheduler) {
            super(container, clientConfig, pingScheduler);
        }

        @Override
        protected void handlePong(WebsocketSession session) {
            try {
                super.handlePong(session);
            } finally {
                pongHandled.countDown();
            }
        }
    }

    private static class TransportMetricObservingClient extends AbstractWebsocketClient {
        private final AtomicReference<WebsocketTransportMetric> transportMetric = new AtomicReference<>();
        private final CountDownLatch transportMetricPublished = new CountDownLatch(1);

        TransportMetricObservingClient(WebSocketClient.ClientConfig clientConfig, boolean allowMetrics) {
            this(clientConfig, allowMetrics, new SimplePropertySource(Map.of()),
                 new ManuallyTriggeredTaskScheduler());
        }

        TransportMetricObservingClient(WebSocketClient.ClientConfig clientConfig, boolean allowMetrics,
                                       SimplePropertySource propertySource, TaskScheduler pingScheduler) {
            this(WebSocketClient.newInstance(clientConfig), allowMetrics, propertySource, pingScheduler);
        }

        TransportMetricObservingClient(WebSocketClient application, boolean allowMetrics,
                                       SimplePropertySource propertySource, TaskScheduler pingScheduler) {
            super(mock(WebsocketConnector.class), URI.create("ws://localhost"), application,
                  allowMetrics, Duration.ofSeconds(1), defaultObjectMapper, 1, propertySource,
                  (client, numberOfSessions) -> pingScheduler);
        }

        @Override
        void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
            transportMetric.set(metric);
            transportMetricPublished.countDown();
        }
    }

    private static class ManuallyTriggeredTaskScheduler implements TaskScheduler {
        private final ArrayDeque<ScheduledTask> scheduledTasks = new ArrayDeque<>();
        private Instant currentInstant = Instant.EPOCH;

        @Override
        public synchronized Registration schedule(long deadline, ThrowingRunnable task) {
            ScheduledTask scheduledTask = new ScheduledTask(deadline, task);
            scheduledTasks.add(scheduledTask);
            notifyAll();
            return () -> {
                synchronized (ManuallyTriggeredTaskScheduler.this) {
                    scheduledTasks.remove(scheduledTask);
                    ManuallyTriggeredTaskScheduler.this.notifyAll();
                }
            };
        }

        synchronized ThrowingRunnable dequeue() {
            ThrowingRunnable result = scheduledTasks.remove().task();
            notifyAll();
            return result;
        }

        synchronized int pendingTaskCount() {
            return scheduledTasks.size();
        }

        synchronized boolean awaitPendingTaskCount(int expected, Duration timeout) throws InterruptedException {
            long remainingNanos = timeout.toNanos();
            long deadline = System.nanoTime() + remainingNanos;
            while (scheduledTasks.size() != expected && remainingNanos > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, remainingNanos);
                remainingNanos = deadline - System.nanoTime();
            }
            return scheduledTasks.size() == expected;
        }

        synchronized long nextDeadline() {
            return scheduledTasks.getFirst().deadline();
        }

        synchronized void advance(Duration duration) {
            currentInstant = currentInstant.plus(duration);
        }

        @Override
        public synchronized Clock clock() {
            return Clock.fixed(currentInstant, ZoneOffset.UTC);
        }

        @Override
        public void executeExpiredTasks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public synchronized void shutdown() {
            scheduledTasks.clear();
            notifyAll();
        }

        private record ScheduledTask(long deadline, ThrowingRunnable task) {
        }
    }

    private static class LoggingObservingClient extends TestClient {
        private final List<RetryStatus> loggedFailures = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<RetryStatus> loggedSuccesses = new java.util.concurrent.CopyOnWriteArrayList<>();
        private double reconnectJitter = 0.5;

        LoggingObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig) {
            super(container, clientConfig);
        }

        LoggingObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                               SimplePropertySource propertySource, double reconnectJitter) {
            super(container, clientConfig, propertySource);
            this.reconnectJitter = reconnectJitter;
        }

        RetryConfiguration retryConfiguration(URI endpointUri, Duration reconnectDelay) {
            return createConnectionRetryConfiguration(endpointUri, reconnectDelay);
        }

        @Override
        protected void logConnectionRetryStatus(URI endpointUri, RetryStatus status) {
            int retryCount = status.getNumberOfTimesRetried();
            if (retryCount == 0 || retryCount > 0 && retryCount % CONNECTION_RETRY_LOG_INTERVAL == 0) {
                loggedFailures.add(status);
            }
        }

        @Override
        protected void logSuccessfulReconnect(URI endpointUri, RetryStatus status) {
            loggedSuccesses.add(status);
        }

        @Override
        protected double nextReconnectJitter() {
            return reconnectJitter;
        }

        List<Integer> loggedFailureRetryCounts() {
            return loggedFailures.stream().map(RetryStatus::getNumberOfTimesRetried).collect(Collectors.toList());
        }

        List<Integer> loggedSuccessRetryCounts() {
            return loggedSuccesses.stream().map(RetryStatus::getNumberOfTimesRetried).collect(Collectors.toList());
        }
    }

    private static class NamedThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable r) {
            return new Thread(r, "test-reconnect-thread");
        }
    }

    private static class TimeoutObservingClient extends TestClient {
        private final Duration connectionTimeoutFailsafeGrace;
        private final WebsocketConnector container;

        TimeoutObservingClient(WebsocketConnector container, WebSocketClient.ClientConfig clientConfig,
                               Duration connectionTimeoutFailsafeGrace) {
            super(container, clientConfig);
            this.container = container;
            this.connectionTimeoutFailsafeGrace = connectionTimeoutFailsafeGrace;
        }

        WebsocketSession connectOnce() throws Exception {
            return connectToServer(container, URI.create("ws://localhost"));
        }

        @Override
        protected Duration getConnectionTimeoutFailsafeGrace() {
            return connectionTimeoutFailsafeGrace;
        }
    }

    private static class BlockingWebsocketConnector implements WebsocketConnector {
        @Override
        public WebsocketSession connect(WebsocketEndpoint endpoint, WebsocketConnectionOptions options, URI uri)
                throws IOException {
            try {
                Thread.sleep(Duration.ofSeconds(30).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while connecting", e);
            }
            throw new IOException("Connection unexpectedly completed");
        }
    }
}
