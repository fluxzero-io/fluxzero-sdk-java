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

package io.fluxzero.proxy;

import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpServer;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MemoizingSupplier;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.web.HttpVersion;
import io.fluxzero.sdk.web.RedirectPolicy;
import io.fluxzero.sdk.web.RetryPolicy;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.reflection.ReflectionUtils.readProperty;
import static io.fluxzero.sdk.web.HttpRequestMethod.GET;
import static io.fluxzero.sdk.web.HttpRequestMethod.POST;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@Slf4j
class ForwardProxyConsumerTest {
    private static final String CONSUMER_NAME = "forward-proxy-consumer-test";
    public static final Metadata requestSettingsMetadata = Metadata.of("settings", WebRequestSettings.builder()
            .consumer(CONSUMER_NAME)
            .build());
    private final TestFixture testFixture = TestFixture.createAsync().spy();
    private int port;

    private HttpContext serverContext;
    private Registration registration;

    @BeforeEach
    @SneakyThrows
    void setUp() {
        registration = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, IndexUtils.indexForCurrentTime(), true, true)
                .start();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        serverContext = server.createContext("/");
        port = server.getAddress().getPort();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        server.start();
        log.info(" Server started on port {}", port);
        registration = registration.merge(() -> {
            server.stop(0);
            executor.shutdownNow();
        });
    }

    @AfterEach
    void tearDown() {
        registration.cancel();
    }

    @Test
    void getRequest() {
        serverContext.setHandler(exchange -> {
            try (OutputStream outputStream = exchange.getResponseBody()) {
                String response = "test";
                exchange.sendResponseHeaders(200, response.length());
                outputStream.write(response.getBytes());
                outputStream.flush();
            }
        });
        testFixture.whenWebRequest(WebRequest.builder().url("http://127.0.0.1:" + port)
                        .metadata(requestSettingsMetadata)
                        .method(GET).build())
                .<WebResponse>expectResult(r -> r.getStatus() == 200
                                                       && "test".equals(new String(r.<byte[]>getPayload())));
    }

    @Test
    void handlerMetricsPublished() {
        serverContext.setHandler(exchange -> {
            try (OutputStream outputStream = exchange.getResponseBody()) {
                String response = "test";
                exchange.sendResponseHeaders(200, response.length());
                outputStream.write(response.getBytes());
                outputStream.flush();
            }
        });
        testFixture
                .whenWebRequest(WebRequest.builder().url("http://127.0.0.1:" + port).method(GET)
                        .metadata(requestSettingsMetadata).build())
                .expectThat(fc -> verify(fc.client().getGatewayClient(MessageType.METRICS), atLeastOnce())
                        .append(any(), any(SerializedMessage.class)));
    }

    @Test
    void handlerMetricTypeDoesNotContainTheDestination() {
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, 0L, false, false,
                mock(HttpClient.class), new AtomicBoolean());
        SerializedMessage request = WebRequest.post(
                        "https://provider.example/api/v1/deliveries/account-123?recipient=user@example.invalid")
                .body("secret".getBytes()).build().serialize(ForwardProxyConsumer.serializer);

        assertEquals("POST", consumer.formatType(request));
    }

    @Test
    void getRequestZipped() {
        serverContext.setHandler(exchange -> {
            try (OutputStream outputStream = exchange.getResponseBody()) {
                exchange.getResponseHeaders().add("Content-Encoding", "gzip");
                byte[] compressed = CompressionAlgorithm.GZIP.compress("test".getBytes());
                exchange.sendResponseHeaders(200, compressed.length);
                outputStream.write(compressed);
                outputStream.flush();
            }
        });
        testFixture
                .whenWebRequest(WebRequest.builder().url("http://127.0.0.1:" + port).method(GET)
                        .metadata(requestSettingsMetadata).build())
                .expectWebResult(r -> r.getStatus() == 200 && "test".equals(new String(r.<byte[]>getPayload())));
    }

    @ParameterizedTest
    @MethodSource("gzipBodies")
    void gatewayDecodesForwardedGzipExactlyOnce(String contentType, byte[] body) {
        byte[] encoded = CompressionAlgorithm.GZIP.compress(body);
        serverContext.setHandler(exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.getResponseHeaders().set("Retry-After", "30");
                exchange.sendResponseHeaders(503, encoded.length);
                exchange.getResponseBody().write(encoded);
            }
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.get("http://127.0.0.1:" + port).build(), proxySettings(RedirectPolicy.NEVER));

        assertEquals(503, response.getStatus());
        assertEquals("30", response.getHeader("Retry-After"));
        assertEquals(contentType, response.getContentType());
        assertNull(response.getHeader("Content-Encoding"));
        assertEquals(String.valueOf(body.length), response.getHeader("Content-Length"));
        assertArrayEquals(body, response.getPayload());

        var forwarded = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(testFixture.getFluxzero().client().getGatewayClient(MessageType.WEBRESPONSE))
                .append(eq(STORED), forwarded.capture());
        SerializedMessage wire = forwarded.getValue();
        var headers = WebResponse.getHeaders(wire.getMetadata());
        assertEquals(List.of("gzip"), headers.get("Content-Encoding"));
        assertEquals(List.of(String.valueOf(encoded.length)), headers.get("Content-Length"));
        assertTrue(wire.getMetadata().containsKey("$correlationId"));
        assertEquals("application/octet-stream", wire.getData().getFormat());
        assertArrayEquals(encoded, wire.getData().getValue());
    }

    private static Stream<Arguments> gzipBodies() {
        return Stream.of(Arguments.of("application/json", "1".getBytes(UTF_8)),
                         Arguments.of("application/json; charset=utf-8", "1".getBytes(UTF_8)),
                         Arguments.of("application/gzip", CompressionAlgorithm.GZIP.compress("file".getBytes(UTF_8))));
    }

    @Test
    void postRequest() {
        serverContext.setHandler(exchange -> exchange.sendResponseHeaders(204, -1));
        testFixture
                .whenWebRequest(WebRequest.builder().url("http://127.0.0.1:" + port).method(POST)
                        .metadata(requestSettingsMetadata).payload("test").build())
                .<WebResponse>expectResult(r -> r.getStatus() == 204 && r.<byte[]>getPayload().length == 0)
                .expectWebResponse(r -> r.getStatus() == 204 && r.getMetadata().containsKey("$correlationId"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bufferedBodies")
    void bufferedBodyRetainsLengthThroughProxy(String description, Object payload, byte[] expectedBody,
                                               String contentType) throws Exception {
        LinkedBlockingQueue<ReceivedRequest> received = new LinkedBlockingQueue<>();
        serverContext.setHandler(exchange -> {
            try (exchange) {
                received.add(new ReceivedRequest(exchange.getRequestBody().readAllBytes(),
                                                 exchange.getRequestHeaders(), exchange.getProtocol(),
                                                 exchange.getRequestMethod()));
                exchange.sendResponseHeaders(204, -1);
            }
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.post("http://127.0.0.1:" + port).body(payload)
                        .header("Content-Type", contentType).build(),
                proxySettings(RedirectPolicy.NEVER).toBuilder().httpVersion(HttpVersion.HTTP_1_1).build());

        assertEquals(204, response.getStatus());
        assertReceivedBody(received.poll(5, TimeUnit.SECONDS), expectedBody, contentType);
    }

    private static Stream<Arguments> bufferedBodies() {
        return Stream.of(
                Arguments.of("JSON", Map.of("hello", "wéreld"),
                             "{\"hello\":\"wéreld\"}".getBytes(UTF_8), "application/json"),
                Arguments.of("binary", binaryBody(), binaryBody(), "application/octet-stream"),
                Arguments.of("empty bytes", new byte[0], new byte[0], "application/octet-stream"),
                Arguments.of("empty text", "", new byte[0], "text/plain"),
                Arguments.of("no body", null, new byte[0], "application/octet-stream"));
    }

    @ParameterizedTest
    @CsvSource({"SAME_ORIGIN, 307", "SAME_ORIGIN, 308", "ALLOW, 307", "ALLOW, 308"})
    void bufferedBodyIsReplayableAcrossRedirectAndRetry(RedirectPolicy policy, int redirectStatus) throws Exception {
        LinkedBlockingQueue<ReceivedRequest> received = new LinkedBlockingQueue<>();
        AtomicInteger targetCalls = new AtomicInteger();
        serverContext.setHandler(exchange -> {
            try (exchange) {
                received.add(new ReceivedRequest(exchange.getRequestBody().readAllBytes(),
                                                 exchange.getRequestHeaders(), exchange.getProtocol(),
                                                 exchange.getRequestMethod()));
                if ("/start".equals(exchange.getRequestURI().getPath())) {
                    exchange.getResponseHeaders().set("Location", "/target");
                    exchange.sendResponseHeaders(redirectStatus, -1);
                } else {
                    exchange.sendResponseHeaders(targetCalls.incrementAndGet() == 1 ? 503 : 200, -1);
                }
            }
        });
        byte[] body = binaryBody();
        WebRequestSettings settings = proxySettings(policy).toBuilder().httpVersion(HttpVersion.HTTP_1_1)
                .maxRetries(1).retryDelay(Duration.ZERO).retryableStatusCodes(Set.of(503)).build();

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.post("http://127.0.0.1:" + port + "/start")
                        .header("Content-Type", "application/octet-stream").body(body).build(), settings);

        assertEquals(200, response.getStatus());
        assertEquals(2, targetCalls.get());
        assertEquals(4, received.size());
        for (int i = 0; i < 4; i++) {
            assertReceivedBody(received.poll(5, TimeUnit.SECONDS), body, "application/octet-stream");
        }
    }

    @ParameterizedTest
    @CsvSource(value = {"null", "java.lang.Void"}, nullValues = "null")
    void absentBodyTypeStillSuppressesStoredBytes(String type) {
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, 0L, false, false,
                mock(HttpClient.class), new AtomicBoolean());
        SerializedMessage request = new SerializedMessage(
                new Data<>(new byte[]{1, 2, 3}, type, 0), Metadata.empty(), "no-body", 0L);
        assertEquals(0, consumer.getBodyPublisher(request).contentLength());
    }

    private static byte[] binaryBody() {
        byte[] result = new byte[65_537];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) i;
        }
        return result;
    }

    private static void assertReceivedBody(ReceivedRequest request, byte[] expectedBody, String contentType) {
        assertNotNull(request);
        assertEquals("HTTP/1.1", request.protocol());
        assertEquals("POST", request.method());
        assertArrayEquals(expectedBody, request.body());
        assertEquals(List.of(Integer.toString(expectedBody.length)), request.headers().get("Content-Length"));
        assertNull(request.headers().get("Transfer-Encoding"));
        assertEquals(List.of(contentType), request.headers().get("Content-Type"));
    }

    private record ReceivedRequest(byte[] body, Map<String, List<String>> headers, String protocol, String method) {
    }

    @Test
    void sameOriginRedirectIsFollowedByProxy() {
        AtomicReference<byte[]> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedAuthorization = new AtomicReference<>();
        serverContext.setHandler(exchange -> {
            if ("/start".equals(exchange.getRequestURI().getPath())) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
                return;
            }
            receivedBody.set(exchange.getRequestBody().readAllBytes());
            receivedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.post("http://127.0.0.1:" + port + "/start")
                        .header("Authorization", "Bearer same-origin")
                        .body("redirect body").build(),
                proxySettings(RedirectPolicy.SAME_ORIGIN));

        assertEquals(201, response.getStatus());
        assertTrue(receivedBody.get().length > 0);
        assertEquals("Bearer same-origin", receivedAuthorization.get());
    }

    @Test
    void neverDoesNotFollowSameOriginRedirectInProxy() {
        AtomicInteger targetCalls = new AtomicInteger();
        serverContext.setHandler(exchange -> {
            if ("/start".equals(exchange.getRequestURI().getPath())) {
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            } else {
                targetCalls.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.get("http://127.0.0.1:" + port + "/start").build(),
                proxySettings(RedirectPolicy.NEVER));

        assertEquals(302, response.getStatus());
        assertEquals(0, targetCalls.get());
    }

    @Test
    void redirectPolicySurvivesProxyMessageSerialization() {
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, 0L, false, false,
                mock(HttpClient.class), new AtomicBoolean());
        WebRequestSettings settings = WebRequestSettings.builder().consumer(CONSUMER_NAME)
                .redirectPolicy(RedirectPolicy.NEVER).build();

        assertEquals(RedirectPolicy.NEVER,
                     consumer.getSettings(serializedRequest("redirect-policy", settings)).getRedirectPolicy());
    }

    @ParameterizedTest
    @CsvSource({"NEVER, 307", "NEVER, 308", "SAME_ORIGIN, 307", "SAME_ORIGIN, 308"})
    void restrictedProxyPoliciesDoNotLeakBodyOrAuthorization(
            RedirectPolicy policy, int status) throws IOException {
        HttpServer target = startAdditionalServer();
        AtomicInteger targetCalls = new AtomicInteger();
        AtomicReference<byte[]> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedAuthorization = new AtomicReference<>();
        target.createContext("/", exchange -> {
            targetCalls.incrementAndGet();
            receivedBody.set(exchange.getRequestBody().readAllBytes());
            receivedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        serverContext.setHandler(exchange -> {
            exchange.getResponseHeaders().set(
                    "Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/target");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.post("http://127.0.0.1:" + port + "/start")
                        .header("Authorization", "Bearer must-not-leak")
                        .body("private body").build(),
                proxySettings(policy));

        assertEquals(status, response.getStatus());
        assertEquals(0, targetCalls.get());
        assertNull(receivedBody.get());
        assertNull(receivedAuthorization.get());
    }

    @ParameterizedTest
    @CsvSource({"DEFAULT", "ALLOW"})
    void compatibilityProxyPolicyFollowsCrossOriginRedirect(RedirectPolicy policy) throws IOException {
        HttpServer target = startAdditionalServer();
        AtomicInteger targetCalls = new AtomicInteger();
        target.createContext("/", exchange -> {
            targetCalls.incrementAndGet();
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        serverContext.setHandler(exchange -> {
            exchange.getResponseHeaders().set(
                    "Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.get("http://127.0.0.1:" + port + "/start").build(), proxySettings(policy));

        assertEquals(202, response.getStatus());
        assertEquals(1, targetCalls.get());
    }

    @Test
    void sameOriginProxyRedirectChainIsBoundedAtFive() {
        AtomicInteger calls = new AtomicInteger();
        serverContext.setHandler(exchange -> {
            calls.incrementAndGet();
            int current = Integer.parseInt(exchange.getRequestURI().getPath().substring("/chain/".length()));
            if (current < 6) {
                exchange.getResponseHeaders().set("Location", "/chain/" + (current + 1));
                exchange.sendResponseHeaders(302, -1);
            } else {
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.get("http://127.0.0.1:" + port + "/chain/0").build(),
                proxySettings(RedirectPolicy.SAME_ORIGIN));

        assertEquals(302, response.getStatus());
        assertEquals(6, calls.get());
    }

    @Test
    void proxyRetryRestartsTheOriginalSameOriginRedirectAttempt() {
        AtomicInteger startCalls = new AtomicInteger();
        AtomicInteger targetCalls = new AtomicInteger();
        serverContext.setHandler(exchange -> {
            if ("/start".equals(exchange.getRequestURI().getPath())) {
                startCalls.incrementAndGet();
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(307, -1);
            } else {
                int targetCall = targetCalls.incrementAndGet();
                exchange.sendResponseHeaders(targetCall == 1 ? 503 : 200, -1);
            }
            exchange.close();
        });
        WebRequestSettings settings = proxySettings(RedirectPolicy.SAME_ORIGIN).toBuilder()
                .maxRetries(1).retryDelay(Duration.ZERO).retryableStatusCodes(Set.of(503)).build();

        WebResponse response = testFixture.getFluxzero().webRequestGateway().sendAndWait(
                WebRequest.post("http://127.0.0.1:" + port + "/start").body("retry body").build(), settings);

        assertEquals(200, response.getStatus());
        assertEquals(2, startCalls.get());
        assertEquals(2, targetCalls.get());
    }

    @Test
    void drainsForwardedResponseOnShutdownWithoutBlockingHandler() throws Exception {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        CompletableFuture<Void> stored = new CompletableFuture<>();
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class))).thenReturn(stored);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false);
        SerializedMessage request = new SerializedMessage(
                new Data<>(new byte[0], Object.class.getName(), 0), Metadata.empty(), "request", 0L);
        request.setRequestId(42);
        request.setSource("requester");

        consumer.sendResponse(WebResponse.builder().status(200).build(), request);
        CompletableFuture<Void> drain = CompletableFuture.runAsync(consumer::awaitPendingResponses);

        assertFalse(drain.isDone(), "Shutdown should await runtime storage without blocking normal response handling");
        stored.complete(null);
        drain.get(1, TimeUnit.SECONDS);
        ArgumentCaptor<SerializedMessage> response = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(responseGateway).append(eq(STORED), response.capture());
        assertEquals(42, response.getValue().getRequestId());
        assertEquals("requester", response.getValue().getTarget());
    }

    @Test
    void forcedShutdownLeavesRequestsThatHaveNotStartedForRedelivery() {
        AtomicBoolean forceStopping = new AtomicBoolean(true);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, 0L, false, false,
                mock(HttpClient.class), forceStopping);
        SerializedMessage request = new SerializedMessage(
                new Data<>(new byte[0], Object.class.getName(), 0), Metadata.empty(), "request", 0L);
        request.setIndex(42L);

        BatchProcessingException error = assertThrows(
                BatchProcessingException.class, () -> consumer.accept(List.of(request)));

        assertEquals(42L, error.getMessageIndex());
    }

    @Test
    void retriesTransportFailuresWithinRequestTimeout() throws Exception {
        verifyTransportRetries(false);
    }

    @Test
    void reportsOneHandlingMetricAcrossTransportRetries() throws Exception {
        verifyTransportRetries(true);
    }

    private void verifyTransportRetries(boolean reportMetrics) throws Exception {
        Client client = mock(Client.class);
        GatewayClient metrics = mock(GatewayClient.class);
        when(client.getGatewayClient(MessageType.METRICS)).thenReturn(metrics);
        GatewayClient responseGateway = mock(GatewayClient.class);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> httpResponse = mock(HttpResponse.class);
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(httpResponse.statusCode()).thenReturn(200);
        when(httpResponse.body()).thenReturn("ok".getBytes());
        when(httpResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("first")))
                .thenReturn(CompletableFuture.failedFuture(new IOException("second")))
                .thenReturn(CompletableFuture.completedFuture(httpResponse));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, reportMetrics, httpClient, new AtomicBoolean());
        WebRequestSettings settings = WebRequestSettings.builder().consumer(CONSUMER_NAME)
                .timeout(Duration.ofSeconds(5)).maxRetries(2).retryDelay(Duration.ZERO).build();
        WebRequest request = WebRequest.get("https://example.com").metadata(
                Metadata.of("settings", settings)).build();
        SerializedMessage serializedRequest = request.serialize(ForwardProxyConsumer.serializer);
        serializedRequest.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        serializedRequest.setRequestId(42);
        serializedRequest.setSource("requester");
        WebRequestSettings deserializedSettings = consumer.getSettings(serializedRequest);

        consumer.handle(serializedRequest, URI.create(request.getPath()), deserializedSettings);

        assertEquals(2, deserializedSettings.getMaxRetries());
        verify(httpClient, times(3)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        verify(responseGateway).append(eq(STORED), any(SerializedMessage.class));
        if (reportMetrics) {
            var reported = ArgumentCaptor.forClass(SerializedMessage.class);
            verify(metrics).append(eq(Guarantee.NONE), reported.capture());
            assertTrue(reported.getValue().getData().getType().endsWith("HandleMessageEvent"));
        } else {
            verifyNoInteractions(metrics);
        }
    }

    @ParameterizedTest
    @CsvSource({"429, 10", "503, 'Fri, 06 Nov 2099 08:49:37 GMT'"})
    void returnsRetryAfterToCallerWithoutRepeatingHttpRequest(int status, String value) {
        var attempts = new AtomicInteger();
        byte[] body = "busy".getBytes(UTF_8);
        serverContext.setHandler(exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Retry-After", value);
                exchange.getResponseHeaders().set("X-Reason", "backoff");
                exchange.sendResponseHeaders(attempts.incrementAndGet() == 1 ? status : 200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var settings = proxySettings(RedirectPolicy.NEVER).toBuilder().maxRetries(1)
                .retryableStatusCodes(Set.of(status)).retryDelay(Duration.ZERO).build();
        // FixtureWebRequestGateway simulates retries itself. Exercise the proxy with the actual retry budget.
        var request = WebRequest.get("http://127.0.0.1:" + port).metadata(Metadata.of("settings", settings))
                .build().serialize(ForwardProxyConsumer.serializer);
        request.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        request.setRequestId(42);
        request.setSource("requester");
        var client = mockForwardingClient();
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false);
        consumer.accept(List.of(request));
        consumer.awaitActiveRequests();

        assertEquals(1, attempts.get());
        var forwarded = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(client.getGatewayClient(MessageType.WEBRESPONSE)).append(eq(STORED), forwarded.capture());
        var response = forwarded.getValue();
        assertEquals(status, WebResponse.getStatusCode(response.getMetadata()));
        var headers = WebResponse.getHeaders(response.getMetadata());
        assertEquals(List.of(value), headers.get("Retry-After"));
        assertEquals(List.of("backoff"), headers.get("X-Reason"));
        assertArrayEquals(body, response.getData().getValue());
    }

    @ParameterizedTest
    @MethodSource("retryAfterValues")
    void onlyUnusableRetryAfterAllowsLocalRetry(List<String> values, boolean expectRetry) {
        var client = mockForwardingClient();
        var http = mock(HttpClient.class);
        var busy = httpResponse(503, "busy");
        when(busy.headers()).thenReturn(HttpHeaders.of(Map.of("retry-after", values), (name, value) -> true));
        var ok = httpResponse(200, "ok");
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(busy), CompletableFuture.completedFuture(ok));
        var delays = new ArrayList<Duration>();
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, http,
                                                new AtomicBoolean(), 1, delay -> {
            delays.add(delay);
            return CompletableFuture.completedFuture(null);
        });
        var settings = WebRequestSettings.builder().consumer(CONSUMER_NAME).maxRetries(1)
                .retryDelay(Duration.ofSeconds(1)).build();
        var request = serializedRequest("retry-after", settings);
        consumer.handle(request, URI.create(WebRequest.getUrl(request.getMetadata())), settings);

        assertEquals(expectRetry ? List.of(settings.getRetryDelay()) : List.of(), delays);
        verify(http, times(expectRetry ? 2 : 1)).sendAsync(any(), any(HttpResponse.BodyHandler.class));
        verify(client.getGatewayClient(MessageType.WEBRESPONSE)).append(eq(STORED), any(SerializedMessage.class));
    }

    private static Stream<Arguments> retryAfterValues() {
        return Stream.of(Arguments.of(List.of("0"), false),
                         Arguments.of(List.of("2"), false),
                         Arguments.of(List.of("9223372036854775808"), false),
                         Arguments.of(List.of("Sun, 06 Nov 1994 08:49:37 GMT"), false),
                         Arguments.of(List.of("-1"), true),
                         Arguments.of(List.of("3, 5"), true),
                         Arguments.of(List.of("3", "3"), true));
    }

    @Test
    void retriesConfiguredResponseStatusWithinRequestTimeout() throws Exception {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> retryResponse = mock(HttpResponse.class);
        HttpResponse<byte[]> successResponse = mock(HttpResponse.class);
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(retryResponse.statusCode()).thenReturn(429);
        when(retryResponse.body()).thenReturn("retry".getBytes());
        when(retryResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(successResponse.statusCode()).thenReturn(200);
        when(successResponse.body()).thenReturn("ok".getBytes());
        when(successResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(retryResponse),
                            CompletableFuture.completedFuture(successResponse));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean());
        WebRequestSettings settings = WebRequestSettings.builder().consumer(CONSUMER_NAME)
                .timeout(Duration.ofSeconds(5)).maxRetries(1).retryDelay(Duration.ofMillis(1))
                .retryableStatusCodes(Set.of(429)).build();
        WebRequest request = WebRequest.get("https://example.com").metadata(
                Metadata.of("settings", settings)).build();
        SerializedMessage serializedRequest = request.serialize(ForwardProxyConsumer.serializer);
        serializedRequest.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        serializedRequest.setRequestId(42);
        serializedRequest.setSource("requester");
        WebRequestSettings deserializedSettings = consumer.getSettings(serializedRequest);

        consumer.handle(serializedRequest, URI.create(request.getPath()), deserializedSettings);

        assertEquals(Set.of(429), deserializedSettings.getRetryableStatusCodes());
        assertEquals(Duration.ofMillis(1), deserializedSettings.getRetryDelay());
        verify(httpClient, times(2)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        verify(responseGateway).append(eq(STORED), any(SerializedMessage.class));
    }

    @Test
    void expiredRequestIsNotSentAfterTimeoutResponse() {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        HttpClient httpClient = mock(HttpClient.class);
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean());
        SerializedMessage request = new SerializedMessage(
                new Data<>(new byte[0], Object.class.getName(), 0), Metadata.empty(), "request", 0L);
        request.setIndex(0L);
        request.setRequestId(42);
        request.setSource("requester");

        consumer.handle(request, URI.create("https://example.com"),
                        WebRequestSettings.builder().timeout(Duration.ofMillis(1)).build());

        verify(responseGateway).append(eq(STORED), any(SerializedMessage.class));
        verifyNoInteractions(httpClient);
    }

    @Test
    void boundsConcurrentRequestsAndResumesWhenCapacityBecomesAvailable() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<HttpResponse<byte[]>> first = new CompletableFuture<>();
        CompletableFuture<HttpResponse<byte[]>> second = new CompletableFuture<>();
        CompletableFuture<HttpResponse<byte[]>> third = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(first, second, third);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(), 2);

        SerializedMessage firstRequest = serializedRequest("one", CONSUMER_NAME);
        SerializedMessage secondRequest = serializedRequest("two", CONSUMER_NAME);
        SerializedMessage thirdRequest = serializedRequest("three", CONSUMER_NAME);
        // This test exercises HTTP capacity, independently of per-segment serialization.
        firstRequest.setSegment(1);
        secondRequest.setSegment(2);
        thirdRequest.setSegment(3);
        CompletableFuture<Void> batch = runAsync(() -> consumer.accept(
                List.of(firstRequest, secondRequest, thirdRequest)));

        verify(httpClient, timeout(1_000).times(2))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertFalse(batch.isDone());
        first.complete(response);
        verify(httpClient, timeout(1_000).times(3))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        second.complete(response);
        third.complete(response);
        batch.get(1, TimeUnit.SECONDS);
    }

    @Test
    void serializesExactSegmentAcrossBatchesWithoutBlockingOtherSegments() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        var started = new LinkedBlockingQueue<String>();
        List<CompletableFuture<HttpResponse<byte[]>>> attempts = List.of(
                new CompletableFuture<>(), new CompletableFuture<>(), new CompletableFuture<>());
        AtomicInteger attempt = new AtomicInteger();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            started.add(invocation.<HttpRequest>getArgument(0).uri().getPath());
            return attempts.get(attempt.getAndIncrement());
        });
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                2, 8, Duration.ZERO);
        SerializedMessage first = serializedRequest("first", CONSUMER_NAME);
        first.setSegment(17);
        SerializedMessage sameSegment = serializedRequest("same-segment", CONSUMER_NAME);
        sameSegment.setSegment(17);
        SerializedMessage otherSegment = serializedRequest("other-segment", CONSUMER_NAME);
        otherSegment.setSegment(23);

        consumer.accept(List.of(first));
        consumer.accept(List.of(sameSegment, otherSegment));

        verify(httpClient, timeout(1_000).times(2))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        // Mockito records an invocation before its answer publishes the observed request.
        assertEquals("/first", started.poll(1, TimeUnit.SECONDS));
        assertEquals("/other-segment", started.poll(1, TimeUnit.SECONDS));
        assertNull(started.poll());
        attempts.get(1).complete(response);
        verify(httpClient, times(2)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        attempts.getFirst().complete(response);
        verify(httpClient, timeout(1_000).times(3))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertEquals("/same-segment", started.poll(1, TimeUnit.SECONDS));
        assertNull(started.poll());
        attempts.get(2).complete(response);
        consumer.awaitActiveRequests();
        verify(httpClient, times(3)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertNull(started.poll());
    }

    @Test
    void directScheduledRequestPublishesFullTrackerContext() {
        Client client = mockForwardingClient();
        GatewayClient responseGateway = client.getGatewayClient(MessageType.WEBRESPONSE);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        Tracker tracker = tracker("direct-consumer", "direct-tracker");
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 4, Duration.ZERO);

        SerializedMessage request = serializedRequest("direct", CONSUMER_NAME);
        request.setMetadata(request.getMetadata().withTrace("origin", "direct"));
        withTracker(tracker, () -> consumer.accept(List.of(request)));

        ArgumentCaptor<SerializedMessage> forwarded = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(responseGateway).append(eq(STORED), forwarded.capture());
        assertForwardCorrelation(forwarded.getValue(), request, "direct-consumer", "direct-tracker", "direct");
        assertTrue(Tracker.current().isEmpty());
    }

    @Test
    void sameSegmentRequestRetainsTrackerContextWhenStartedFromCompletionThread() throws Exception {
        Client client = mockForwardingClient();
        GatewayClient responseGateway = client.getGatewayClient(MessageType.WEBRESPONSE);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<HttpResponse<byte[]>> firstAttempt = new CompletableFuture<>();
        Tracker tracker = tracker("serial-consumer", "serial-tracker");
        AtomicInteger attempt = new AtomicInteger();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            return attempt.getAndIncrement() == 0
                    ? firstAttempt : CompletableFuture.completedFuture(response);
        });
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 4, Duration.ZERO);
        SerializedMessage first = serializedRequest("serial-first", CONSUMER_NAME);
        first.setSegment(17);
        first.setMetadata(first.getMetadata().withTrace("origin", "serial-first"));
        SerializedMessage second = serializedRequest("serial-second", CONSUMER_NAME);
        second.setSegment(17);
        second.setMetadata(second.getMetadata().withTrace("origin", "serial-second"));

        withTracker(tracker, () -> consumer.accept(List.of(first, second)));
        firstAttempt.complete(response);
        consumer.awaitActiveRequests();

        ArgumentCaptor<SerializedMessage> forwarded = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(responseGateway, times(2)).append(eq(STORED), forwarded.capture());
        assertForwardCorrelation(
                forwarded.getAllValues().get(0), first, "serial-consumer", "serial-tracker", "serial-first");
        assertForwardCorrelation(
                forwarded.getAllValues().get(1), second, "serial-consumer", "serial-tracker", "serial-second");
    }

    @Test
    void delayedRequestContextDoesNotReplaceCompletionThreadOrIndependentRequestContext() throws Exception {
        Client client = mockForwardingClient();
        GatewayClient responseGateway = client.getGatewayClient(MessageType.WEBRESPONSE);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<HttpResponse<byte[]>> firstAttempt = new CompletableFuture<>();
        Tracker firstTracker = tracker("first-consumer", "first-tracker");
        Tracker secondTracker = tracker("second-consumer", "second-tracker");
        Tracker completionTracker = tracker("completion-consumer", "completion-tracker");
        AtomicInteger attempt = new AtomicInteger();
        AtomicReference<Tracker> delayedExecutionContext = new AtomicReference<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            if (attempt.getAndIncrement() == 0) {
                return firstAttempt;
            }
            delayedExecutionContext.set(Tracker.current().orElse(null));
            return CompletableFuture.completedFuture(response);
        });
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 4, Duration.ZERO);
        SerializedMessage first = serializedRequest("isolated-first", CONSUMER_NAME);
        first.setSegment(1);
        first.setMetadata(first.getMetadata().withTrace("origin", "isolated-first"));
        SerializedMessage second = serializedRequest("isolated-second", CONSUMER_NAME);
        second.setSegment(2);
        second.setMetadata(second.getMetadata().withTrace("origin", "isolated-second"));

        withTracker(firstTracker, () -> consumer.accept(List.of(first)));
        withTracker(secondTracker, () -> consumer.accept(List.of(second)));
        withTracker(completionTracker, () -> {
            firstAttempt.complete(response);
            assertEquals(completionTracker, Tracker.current().orElseThrow());
        });
        consumer.awaitActiveRequests();

        assertEquals(completionTracker, delayedExecutionContext.get());
        ArgumentCaptor<SerializedMessage> forwarded = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(responseGateway, times(2)).append(eq(STORED), forwarded.capture());
        assertForwardCorrelation(
                forwarded.getAllValues().get(0), first, "first-consumer", "first-tracker", "isolated-first");
        assertForwardCorrelation(
                forwarded.getAllValues().get(1), second, "second-consumer", "second-tracker", "isolated-second");
        assertTrue(Tracker.current().isEmpty());
    }

    @Test
    void softBatchCompletionKeepsLateRequestInGlobalCapacity() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<HttpResponse<byte[]>> slow = new CompletableFuture<>();
        CompletableFuture<HttpResponse<byte[]>> next = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(slow, next);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 4, Duration.ZERO);
        SerializedMessage first = serializedRequest("slow", CONSUMER_NAME);
        first.setSegment(1);
        SerializedMessage second = serializedRequest("next", CONSUMER_NAME);
        second.setSegment(2);

        consumer.accept(List.of(first));
        CompletableFuture<Void> nextBatch = runAsync(() -> consumer.accept(List.of(second)));

        verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        nextBatch.get(1, TimeUnit.SECONDS);
        verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        slow.complete(response);
        verify(httpClient, timeout(1_000).times(2))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        next.complete(response);
        consumer.awaitActiveRequests();
    }

    @Test
    void outstandingLimitAppliesBackpressureAcrossBatches() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> firstAttempt = new CompletableFuture<>();
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(firstAttempt, CompletableFuture.completedFuture(response),
                            CompletableFuture.completedFuture(response));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 2, Duration.ZERO);
        SerializedMessage first = serializedRequest("first", CONSUMER_NAME);
        first.setSegment(1);
        SerializedMessage queued = serializedRequest("queued", CONSUMER_NAME);
        queued.setSegment(1);
        SerializedMessage blocked = serializedRequest("blocked", CONSUMER_NAME);
        blocked.setSegment(2);

        consumer.accept(List.of(first, queued));
        CompletableFuture<Void> blockedBatch = runAsync(() -> consumer.accept(List.of(blocked)));

        verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertFalse(blockedBatch.isDone(), "The outstanding limit should stop the tracker from checkpointing");
        firstAttempt.complete(response);
        blockedBatch.get(1, TimeUnit.SECONDS);
        consumer.awaitActiveRequests();
        verify(httpClient, times(3)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void malformedRequestResponseRemainsInsideOutstandingBound() throws Exception {
        Client client = mockForwardingClient();
        GatewayClient responseGateway = client.getGatewayClient(MessageType.WEBRESPONSE);
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<Void> storedError = new CompletableFuture<>();
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class)))
                .thenReturn(storedError, CompletableFuture.completedFuture(null));
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 1, Duration.ZERO);
        SerializedMessage malformed = serializedRequest("malformed", CONSUMER_NAME);
        malformed.setMetadata(Metadata.of("settings", WebRequestSettings.builder()
                .consumer(CONSUMER_NAME).timeout(Duration.ofSeconds(5)).build()));
        SerializedMessage next = serializedRequest("next", CONSUMER_NAME);

        consumer.accept(List.of(malformed));
        CompletableFuture<Void> nextBatch = runAsync(() -> consumer.accept(List.of(next)));

        assertFalse(nextBatch.isDone());
        verifyNoInteractions(httpClient);
        storedError.complete(null);
        nextBatch.get(1, TimeUnit.SECONDS);
        verify(httpClient).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        consumer.awaitActiveRequests();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void forcedStopPreventsSubmissionWhileBuildingAttempt(int pausedAttempt) throws Exception {
        Client client = mockForwardingClient();
        HttpClient http = mock(HttpClient.class);
        var busy = httpResponse(503, "busy");
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(busy));
        var building = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var attempts = new AtomicInteger();
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, http,
                                                new AtomicBoolean(), 1, ignored -> CompletableFuture.completedFuture(null)) {
            @Override
            protected HttpRequest asHttpRequest(SerializedMessage request, URI uri, WebRequestSettings settings) {
                if (attempts.incrementAndGet() == pausedAttempt) {
                    building.complete(null);
                    resume.orTimeout(5, TimeUnit.SECONDS).join();
                }
                return super.asHttpRequest(request, uri, settings);
            }
        };
        var settings = WebRequestSettings.builder().consumer(CONSUMER_NAME).maxRetries(1)
                .redirectPolicy(RedirectPolicy.NEVER).build();
        var request = serializedRequest("retry", settings);
        request.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        var waiting = new CompletableFuture<Void>();
        var requests = client.getGatewayClient(MessageType.WEBREQUEST);
        when(requests.append(eq(STORED), any(SerializedMessage[].class))).thenAnswer(call -> {
            waiting.complete(null);
            return CompletableFuture.completedFuture(null);
        });
        // An already elapsed timer runs the whole retry inline, including any late sendAsync.
        var resumed = runAsync(() -> consumer.accept(List.of(request)));
        try {
            building.get(5, TimeUnit.SECONDS);
            consumer.forceActiveRequests();
            waiting.get(5, TimeUnit.SECONDS);
        } finally {
            resume.complete(null);
        }
        resumed.get(5, TimeUnit.SECONDS);
        consumer.awaitActiveRequests();
        verify(http, times(pausedAttempt - 1)).sendAsync(any(), any(HttpResponse.BodyHandler.class));
        MemoizingSupplier<?> lazyClient = readProperty("httpClients.nonRedirecting", consumer)
                .map(MemoizingSupplier.class::cast).orElseThrow();
        assertEquals(pausedAttempt > 1, lazyClient.isCached());
        verify(requests).append(eq(STORED), any(SerializedMessage[].class));
        verifyNoInteractions(client.getGatewayClient(MessageType.WEBRESPONSE));
    }

    @Test
    void forcedStopReturnsWhileHandoffSubmissionIsBlocked() throws Exception {
        var client = mockForwardingClient();
        var http = mock(HttpClient.class);
        var active = new CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(active);
        var requests = client.getGatewayClient(MessageType.WEBREQUEST);
        var submitting = new CompletableFuture<Thread>();
        var release = new CompletableFuture<Void>();
        var stored = new CompletableFuture<Void>();
        when(requests.append(eq(STORED), any(SerializedMessage[].class))).thenAnswer(call -> {
            submitting.complete(Thread.currentThread());
            release.get(5, TimeUnit.SECONDS);
            return stored;
        });
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, http,
                                                new AtomicBoolean(), 1, 4, Duration.ZERO);
        consumer.accept(List.of(serializedRequest("blocked", CONSUMER_NAME)));
        var caller = new CompletableFuture<Thread>();
        var forced = runAsync(() -> {
            caller.complete(Thread.currentThread());
            consumer.forceActiveRequests();
        });
        try {
            assertNotSame(caller.get(5, TimeUnit.SECONDS), submitting.get(5, TimeUnit.SECONDS));
            forced.get(5, TimeUnit.SECONDS);
            assertTrue(active.isCancelled());
            consumer.forceActiveRequests();
        } finally {
            release.complete(null);
            stored.complete(null);
        }
        consumer.awaitActiveRequests();
        consumer.awaitPendingResponses();
        verify(requests).append(eq(STORED), any(SerializedMessage[].class));
        verifyNoInteractions(client.getGatewayClient(MessageType.WEBRESPONSE));
    }

    @Test
    void blockedHttpSubmissionDoesNotDelayHandoffOfOtherSegments() throws Exception {
        var client = mockForwardingClient();
        var http = mock(HttpClient.class);
        var active = new CompletableFuture<HttpResponse<byte[]>>();
        var blocked = new CompletableFuture<HttpResponse<byte[]>>();
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(active).thenAnswer(call -> {
            entered.complete(null);
            release.get(10, TimeUnit.SECONDS);
            return blocked;
        });
        var requests = client.getGatewayClient(MessageType.WEBREQUEST);
        var batches = new LinkedBlockingQueue<List<String>>();
        when(requests.append(eq(STORED), any(SerializedMessage[].class))).thenAnswer(call -> {
            var batch = (SerializedMessage[]) call.getRawArguments()[1];
            batches.add(Stream.of(batch).map(SerializedMessage::getMessageId).toList());
            return CompletableFuture.completedFuture(null);
        });
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, http,
                                                new AtomicBoolean(), 2, 8, Duration.ZERO);
        var independent = serializedRequest("independent", CONSUMER_NAME);
        independent.setSegment(1);
        var first = serializedRequest("first", CONSUMER_NAME);
        first.setSegment(2);
        var next = serializedRequest("next", CONSUMER_NAME);
        next.setSegment(2);
        next.setIndex(first.getIndex() + 1);
        consumer.accept(List.of(independent));
        var submitting = runAsync(() -> consumer.accept(List.of(first)));
        try {
            entered.get(5, TimeUnit.SECONDS);
            consumer.accept(List.of(next));
            consumer.forceActiveRequests();
            assertEquals(List.of(independent.getMessageId()), batches.poll(5, TimeUnit.SECONDS));
            assertTrue(active.isCancelled());
        } finally {
            release.complete(null);
        }
        submitting.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(first.getMessageId(), next.getMessageId()), batches.poll(5, TimeUnit.SECONDS));
        consumer.awaitActiveRequests();
        assertTrue(blocked.isCancelled());
        verify(http, times(2)).sendAsync(any(), any(HttpResponse.BodyHandler.class));
        verify(requests, times(2)).append(eq(STORED), any(SerializedMessage[].class));
    }

    @Test
    void hardStopRequeuesUnfinishedRequestsInOriginalSegmentOrder() throws Exception {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        GatewayClient requestGateway = mock(GatewayClient.class);
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> activeAttempt = new CompletableFuture<>();
        CompletableFuture<Void> handoff = new CompletableFuture<>();
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(client.getGatewayClient(MessageType.WEBREQUEST)).thenReturn(requestGateway);
        var submitted = new CompletableFuture<Void>();
        when(requestGateway.append(eq(STORED), any(SerializedMessage[].class))).thenAnswer(call -> {
            submitted.complete(null);
            return handoff;
        });
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(activeAttempt);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                2, 8, Duration.ZERO);
        SerializedMessage first = serializedRequest("first", CONSUMER_NAME);
        first.setSegment(41);
        SerializedMessage second = serializedRequest("second", CONSUMER_NAME);
        second.setSegment(41);
        second.setIndex(first.getIndex() + 1);

        consumer.accept(List.of(first, second));
        consumer.forceActiveRequests();
        submitted.get(5, TimeUnit.SECONDS);

        ArgumentCaptor<SerializedMessage[]> requeued = ArgumentCaptor.forClass(SerializedMessage[].class);
        verify(requestGateway).append(eq(STORED), requeued.capture());
        assertEquals(List.of(first.getMessageId(), second.getMessageId()),
                     List.of(requeued.getValue()[0].getMessageId(), requeued.getValue()[1].getMessageId()));
        for (SerializedMessage request : requeued.getValue()) {
            assertEquals(41, request.getSegment());
            assertEquals(null, request.getIndex());
            assertEquals("requester", request.getSource());
        }
        assertTrue(activeAttempt.isCancelled());
        verifyNoInteractions(responseGateway);
        handoff.complete(null);
        consumer.awaitActiveRequests();
        verify(httpClient).shutdownNow();
    }

    @Test
    void hardStopDoesNotRequeueARequestWhoseResponseIsBeingStored() throws Exception {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        GatewayClient requestGateway = mock(GatewayClient.class);
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<Void> storedResponse = new CompletableFuture<>();
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(client.getGatewayClient(MessageType.WEBREQUEST)).thenReturn(requestGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class))).thenReturn(storedResponse);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 4, Duration.ZERO);

        consumer.accept(List.of(serializedRequest("publishing", CONSUMER_NAME)));
        verify(responseGateway).append(eq(STORED), any(SerializedMessage.class));
        consumer.forceActiveRequests();

        verifyNoInteractions(requestGateway);
        assertFalse(storedResponse.isCancelled());
        storedResponse.complete(null);
        consumer.awaitActiveRequests();
    }

    @Test
    void hardStopRejectsCapacityBlockedAdmissionForTrackerRedelivery() throws Exception {
        Client client = mockForwardingClient();
        GatewayClient requestGateway = client.getGatewayClient(MessageType.WEBREQUEST);
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> activeAttempt = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(activeAttempt);
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(),
                1, 1, Duration.ZERO);
        SerializedMessage admitted = serializedRequest("admitted", CONSUMER_NAME);
        admitted.setSegment(7);
        SerializedMessage capacityBlocked = serializedRequest("capacity-blocked", CONSUMER_NAME);
        capacityBlocked.setSegment(8);

        consumer.accept(List.of(admitted));
        CompletableFuture<Void> blockedBatch = runAsync(() -> consumer.accept(List.of(capacityBlocked)));
        assertFalse(blockedBatch.isDone());
        consumer.forceActiveRequests();

        CompletionException error = assertThrows(CompletionException.class, blockedBatch::join);
        assertTrue(error.getCause() instanceof BatchProcessingException);
        consumer.awaitActiveRequests();
        ArgumentCaptor<SerializedMessage[]> requeued = ArgumentCaptor.forClass(SerializedMessage[].class);
        verify(requestGateway).append(eq(STORED), requeued.capture());
        assertEquals(List.of(admitted.getMessageId()),
                     List.of(requeued.getValue()[0].getMessageId()));
        consumer.awaitActiveRequests();
    }

    @Test
    void consumersHaveIndependentConcurrentRequestCapacity() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<HttpResponse<byte[]>> first = new CompletableFuture<>();
        CompletableFuture<HttpResponse<byte[]>> second = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(first, second);
        ForwardProxyConsumer firstConsumer = new ForwardProxyConsumer(
                client, "first-consumer", 0L, false, false, httpClient, new AtomicBoolean(), 1);
        ForwardProxyConsumer secondConsumer = new ForwardProxyConsumer(
                client, "second-consumer", 0L, false, false, httpClient, new AtomicBoolean(), 1);

        CompletableFuture<Void> firstBatch = runAsync(
                () -> firstConsumer.accept(List.of(serializedRequest("one", "first-consumer"))));
        CompletableFuture<Void> secondBatch = runAsync(
                () -> secondConsumer.accept(List.of(serializedRequest("two", "second-consumer"))));

        verify(httpClient, timeout(1_000).times(2))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertFalse(firstBatch.isDone());
        assertFalse(secondBatch.isDone());
        first.complete(response);
        second.complete(response);
        CompletableFuture.allOf(firstBatch, secondBatch).get(1, TimeUnit.SECONDS);
    }

    @Test
    void retryDelayRetainsLogicalRequestCapacityUntilNextAttempt() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> response = httpResponse(200, "ok");
        CompletableFuture<Void> retryDelay = new CompletableFuture<>();
        CompletableFuture<Duration> observedDelay = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("retry")))
                .thenReturn(CompletableFuture.completedFuture(response))
                .thenReturn(CompletableFuture.completedFuture(response));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(), 1, delay -> {
            observedDelay.complete(delay);
            return retryDelay;
        });
        WebRequestSettings retrySettings = WebRequestSettings.builder().consumer(CONSUMER_NAME)
                .timeout(Duration.ofSeconds(5)).maxRetries(1).retryDelay(Duration.ofMillis(250)).build();

        CompletableFuture<Void> batch = runAsync(() -> consumer.accept(List.of(
                serializedRequest("retrying", retrySettings), serializedRequest("waiting", CONSUMER_NAME))));

        assertEquals(Duration.ofMillis(250), observedDelay.get(1, TimeUnit.SECONDS));
        verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertFalse(batch.isDone());
        retryDelay.complete(null);
        verify(httpClient, timeout(1_000).times(3))
                .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        batch.get(1, TimeUnit.SECONDS);
    }

    @Test
    void forcedStopCancelsPendingRetryDelayAndDoesNotStartAnotherAttempt() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<Boolean> retryDelayCancelled = new CompletableFuture<>();
        CompletableFuture<Void> retryDelay = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                retryDelayCancelled.complete(cancelled);
                return cancelled;
            }
        };
        CompletableFuture<Duration> observedDelay = new CompletableFuture<>();
        CompletableFuture<Void> allowRetryDelayRegistration = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("retry")));
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                client, CONSUMER_NAME, 0L, true, false, httpClient, new AtomicBoolean(), 1, delay -> {
            observedDelay.complete(delay);
            allowRetryDelayRegistration.join();
            return retryDelay;
        });
        WebRequestSettings settings = WebRequestSettings.builder().consumer(CONSUMER_NAME)
                .timeout(Duration.ofSeconds(5)).maxRetries(1).retryDelay(Duration.ofSeconds(1)).build();
        CompletableFuture<Void> batch = runAsync(
                () -> consumer.accept(List.of(serializedRequest("retrying", settings))));
        assertEquals(Duration.ofSeconds(1), observedDelay.get(1, TimeUnit.SECONDS));

        consumer.forceActiveRequests();

        allowRetryDelayRegistration.complete(null);
        batch.get(5, TimeUnit.SECONDS);
        assertTrue(retryDelayCancelled.get(5, TimeUnit.SECONDS));
        assertTrue(retryDelay.isCancelled());
        verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        verify(httpClient).shutdownNow();
    }

    @Test
    void trackerUsesOneDefaultSizedBatchIndependentlyOfHttpCapacity() {
        ForwardProxyConsumer consumer = new ForwardProxyConsumer(
                testFixture.getFluxzero().client(), CONSUMER_NAME, 0L, false, false,
                mock(HttpClient.class), new AtomicBoolean(), 3);

        ConsumerConfiguration configuration = consumer.consumerConfiguration();

        assertEquals(1, configuration.getThreads());
        assertEquals(1024, configuration.getMaxFetchSize());
    }

    @Test
    @ResourceLock(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY)
    @ResourceLock(ForwardProxyConsumer.MAX_OUTSTANDING_REQUESTS_PROPERTY)
    @ResourceLock(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY)
    void validatesConfiguredForwardRequestCapacityAndBatchGrace() {
        String previousConcurrent = System.getProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY);
        String previousOutstanding = System.getProperty(ForwardProxyConsumer.MAX_OUTSTANDING_REQUESTS_PROPERTY);
        String previousGrace = System.getProperty(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY);
        try {
            System.clearProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY);
            System.clearProperty(ForwardProxyConsumer.MAX_OUTSTANDING_REQUESTS_PROPERTY);
            System.clearProperty(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY);
            assertEquals(ForwardProxyConsumer.DEFAULT_MAX_CONCURRENT_REQUESTS,
                         ForwardProxyConsumer.configuredMaxConcurrentRequests());
            assertEquals(ForwardProxyConsumer.DEFAULT_MAX_OUTSTANDING_REQUESTS,
                         ForwardProxyConsumer.configuredMaxOutstandingRequests());
            assertEquals(ForwardProxyConsumer.DEFAULT_BATCH_COMPLETION_GRACE,
                         ForwardProxyConsumer.configuredBatchCompletionGrace());
            System.setProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY, "7");
            System.setProperty(ForwardProxyConsumer.MAX_OUTSTANDING_REQUESTS_PROPERTY, "9");
            System.setProperty(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY, "11");
            assertEquals(7, ForwardProxyConsumer.configuredMaxConcurrentRequests());
            assertEquals(9, ForwardProxyConsumer.configuredMaxOutstandingRequests());
            assertEquals(Duration.ofMillis(11), ForwardProxyConsumer.configuredBatchCompletionGrace());
            System.setProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY, "0");
            IllegalArgumentException error = assertThrows(
                    IllegalArgumentException.class, ForwardProxyConsumer::configuredMaxConcurrentRequests);
            assertTrue(error.getMessage().contains("must be >= 1"));

            System.setProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY, "10");
            error = assertThrows(IllegalArgumentException.class,
                                 ForwardProxyConsumer::configuredMaxOutstandingRequests);
            assertTrue(error.getMessage().contains(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY));

            System.setProperty(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY, "-1");
            error = assertThrows(IllegalArgumentException.class,
                                 ForwardProxyConsumer::configuredBatchCompletionGrace);
            assertTrue(error.getMessage().contains("must be >= 0"));
        } finally {
            restoreProperty(ForwardProxyConsumer.MAX_CONCURRENT_REQUESTS_PROPERTY, previousConcurrent);
            restoreProperty(ForwardProxyConsumer.MAX_OUTSTANDING_REQUESTS_PROPERTY, previousOutstanding);
            restoreProperty(ForwardProxyConsumer.BATCH_COMPLETION_GRACE_MILLIS_PROPERTY, previousGrace);
        }
    }

    @Test
    void originLimitAllowsOtherOriginAndUsesRemainingDeadlineAfterQueueing() throws Exception {
        Client client = mockForwardingClient();
        HttpClient httpClient = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> firstAttempt = new CompletableFuture<>();
        var ok = httpResponse(200, "ok");
        List<HttpRequest> started = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            started.add(request);
            return request.uri().getPath().equals("/first") ? firstAttempt : CompletableFuture.completedFuture(ok);
        });
        var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, httpClient,
                new AtomicBoolean(), 3, 10, Duration.ZERO, 1);
        var first = serializedRequest("first", CONSUMER_NAME);
        first.setSegment(1);
        var queued = serializedRequest("queued", CONSUMER_NAME);
        queued.setSegment(2);
        queued.setIndex(IndexUtils.indexFromTimestamp(Instant.now().minusSeconds(2)));
        var other = WebRequest.get("https://other.example/healthy")
                .metadata(requestSettingsMetadata).build().serialize(ForwardProxyConsumer.serializer);
        other.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        other.setSegment(3);
        other.setRequestId(3);
        other.setSource("requester");
        consumer.accept(List.of(first, queued, other));
        assertEquals(List.of("/first", "/healthy"), started.stream().map(r -> r.uri().getPath()).toList());
        firstAttempt.complete(ok);
        consumer.awaitActiveRequests();
        assertEquals(List.of("/first", "/healthy", "/queued"), started.stream().map(r -> r.uri().getPath()).toList());
        assertTrue(started.get(2).timeout().orElseThrow().compareTo(Duration.ofSeconds(3)) <= 0);
    }

    @Test
    void proxyAlsoEnforcesSafePostPolicyWhenProducerDidNotResolveIt() {
        for (boolean withKey : List.of(false, true)) {
            Client client = mockForwardingClient();
            HttpClient httpClient = mock(HttpClient.class);
            var busy = httpResponse(503, "busy");
            var ok = httpResponse(200, "ok");
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(busy), CompletableFuture.completedFuture(ok));
            var consumer = new ForwardProxyConsumer(client, CONSUMER_NAME, 0L, true, false, httpClient,
                    new AtomicBoolean());
            var settings = WebRequestSettings.builder().consumer(CONSUMER_NAME).maxRetries(1)
                    .retryPolicy(RetryPolicy.SAFE).retryDelay(Duration.ZERO).build();
            var builder = WebRequest.post("https://example.com/write").body("stable-payload".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .metadata(Metadata.of("settings", settings));
            if (withKey) { builder.header("Idempotency-Key", "stable-key"); }
            var request = builder.build().serialize(ForwardProxyConsumer.serializer);
            request.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
            request.setRequestId(1);
            request.setSource("requester");
            consumer.handle(request, URI.create("https://example.com/write"), settings);
            verify(httpClient, times(withKey ? 2 : 1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        }
    }

    private static Client mockForwardingClient() {
        Client client = mock(Client.class);
        GatewayClient responseGateway = mock(GatewayClient.class);
        GatewayClient requestGateway = mock(GatewayClient.class);
        when(client.id()).thenReturn("client");
        when(client.name()).thenReturn("proxy");
        when(client.getGatewayClient(MessageType.WEBRESPONSE)).thenReturn(responseGateway);
        when(client.getGatewayClient(MessageType.WEBREQUEST)).thenReturn(requestGateway);
        when(responseGateway.append(eq(STORED), any(SerializedMessage.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(requestGateway.append(eq(STORED), any(SerializedMessage[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        return client;
    }

    private static Tracker tracker(String consumer, String trackerId) {
        return new Tracker(trackerId, MessageType.WEBREQUEST, null,
                           ConsumerConfiguration.builder().name(consumer).build(), null);
    }

    private static void assertForwardCorrelation(SerializedMessage response, SerializedMessage request,
                                                 String consumer, String tracker, String traceOrigin) {
        Metadata metadata = response.getMetadata();
        assertEquals("client", metadata.get("$clientId"));
        assertEquals("proxy", metadata.get("$clientName"));
        assertEquals(consumer, metadata.get("$consumer"));
        assertEquals(tracker, metadata.get("$tracker"));
        assertEquals(request.getIndex().toString(), metadata.get("$correlationId"));
        assertEquals(request.getIndex().toString(), metadata.get("$traceId"));
        assertEquals(request.getData().getType(), metadata.get("$trigger"));
        assertEquals(MessageType.WEBREQUEST.name(), metadata.get("$triggerType"));
        assertEquals(traceOrigin, metadata.get("$trace.origin"));
    }

    private static void withTracker(Tracker tracker, Runnable task) {
        Tracker previous = Tracker.current.get();
        Tracker.current.set(tracker);
        try {
            task.run();
        } finally {
            if (previous == null) {
                Tracker.current.remove();
            } else {
                Tracker.current.set(previous);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<byte[]> httpResponse(int status, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body.getBytes());
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        return response;
    }

    private static SerializedMessage serializedRequest(String id, String consumer) {
        return serializedRequest(id, WebRequestSettings.builder().consumer(consumer)
                .timeout(Duration.ofSeconds(5)).build());
    }

    private static SerializedMessage serializedRequest(String id, WebRequestSettings settings) {
        SerializedMessage request = WebRequest.get("https://example.com/" + id)
                .metadata(Metadata.of("settings", settings)).build().serialize(ForwardProxyConsumer.serializer);
        // Proxy deadlines use wall time. The fixture clock can predate the first request by the entire setup time.
        request.setIndex(IndexUtils.indexFromTimestamp(Instant.now()));
        request.setRequestId(id.hashCode());
        request.setSource("requester");
        return request;
    }

    private WebRequestSettings proxySettings(RedirectPolicy redirectPolicy) {
        return WebRequestSettings.builder()
                .consumer(CONSUMER_NAME).timeout(Duration.ofSeconds(5))
                .redirectPolicy(redirectPolicy).build();
    }

    private HttpServer startAdditionalServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        registration = registration.merge(() -> server.stop(0));
        return server;
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    private static CompletableFuture<Void> runAsync(Runnable task) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                task.run();
                result.complete(null);
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }
}
