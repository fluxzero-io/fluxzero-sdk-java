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

import com.sun.net.httpserver.HttpServer;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.publishing.TimeoutException;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import io.fluxzero.testserver.TestServer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.common.serialization.compression.CompressionAlgorithm.NONE;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.gatewayUrl;
import static io.fluxzero.sdk.web.HttpRequestMethod.GET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class ProxyServerLifecycleTest {
    private static final Duration FORWARDED_HEALTH_ATTEMPT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration FORWARDED_HEALTH_MAX_WAIT = Duration.ofSeconds(25);
    private static final Duration FORWARDED_HEALTH_RETRY_DELAY = Duration.ofMillis(100);
    private static final Duration LOCAL_HEALTH_MAX_WAIT = Duration.ofSeconds(5);

    @Test
    void interruptedStopPreservesTheInterruptAndWaitsForHandoff() throws Exception {
        var waiting = new CompletableFuture<Void>();
        var handoff = new CompletableFuture<Void>() {
            @Override
            public Void get(long timeout, TimeUnit unit)
                    throws InterruptedException, java.util.concurrent.ExecutionException,
                           java.util.concurrent.TimeoutException {
                waiting.complete(null);
                return super.get(timeout, unit);
            }
        };
        var stopped = new CompletableFuture<Boolean>();
        Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();
            ProxyServer.awaitForcedShutdown(handoff);
            stopped.complete(Thread.currentThread().isInterrupted());
        });
        try {
            waiting.get(5, TimeUnit.SECONDS);
            assertFalse(stopped.isDone());
        } finally {
            handoff.complete(null);
        }
        assertTrue(stopped.get(5, TimeUnit.SECONDS));
    }

    @Test
    @Timeout(20)
    void explicitConfigStartsEmbeddedProxyWithoutConnectionProperties() throws Exception {
        Server runtime = null;
        ProxyServer proxyServer = null;
        String previousFluxzeroBaseUrl = System.getProperty("FLUXZERO_BASE_URL");
        String previousFluxBaseUrl = System.getProperty("FLUX_BASE_URL");
        String previousFluxUrl = System.getProperty("FLUX_URL");
        try {
            runtime = startLocalRuntime();
            String runtimeUrl = "ws://127.0.0.1:" + localPort(runtime);
            System.clearProperty("FLUXZERO_BASE_URL");
            System.clearProperty("FLUX_BASE_URL");
            System.clearProperty("FLUX_URL");

            proxyServer = ProxyServer.start(ProxyServerConfig.forRuntime(runtimeUrl).withMetricsEnabled(false), "127.0.0.1");

            assertTrue(proxyServer.getPort() > 0);
            try (ServerSocket other = new ServerSocket()) {
                other.setReuseAddress(true);
                int listeningPort = proxyServer.getPort();
                assertThrows(java.net.BindException.class,
                             () -> other.bind(new InetSocketAddress("127.0.0.1", listeningPort)));
            }
            assertLocalHealth("http://127.0.0.1:" + proxyServer.getPort()
                              + ProxyServerConfig.DEFAULT_HEALTH_ENDPOINT);
            assertEventuallyReady(proxyServer,
                                  "http://127.0.0.1:" + proxyServer.getPort()
                                  + ProxyServer.DEFAULT_READINESS_ENDPOINT);
        } finally {
            if (proxyServer != null) {
                proxyServer.cancel();
            }
            if (runtime != null) {
                runtime.stop();
            }
            restoreProperty("FLUXZERO_BASE_URL", previousFluxzeroBaseUrl);
            restoreProperty("FLUX_BASE_URL", previousFluxBaseUrl);
            restoreProperty("FLUX_URL", previousFluxUrl);
        }
    }

    @Test
    @Timeout(20)
    void failedDirectionalStartupHandsOffBeforeClosingSharedGateway() throws Exception {
        var received = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var stored = new CompletableFuture<String>();
        var target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange -> {
            received.complete(null);
            release.join();
            exchange.close();
        });
        Server runtime = null;
        try (var occupied = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
            target.start();
            runtime = TestServer.startServer(new InetSocketAddress("127.0.0.1", 0));
            String url = "ws://127.0.0.1:" + localPort(runtime);
            var request = WebRequest.get("http://127.0.0.1:" + target.getAddress().getPort()).build();
            var config = WebSocketClient.ClientConfig.builder().runtimeBaseUrl(url).name("startup-rollback")
                    .supportedCompressionAlgorithms(List.of(NONE)).disableMetrics(true).build();
            var sender = WebSocketClient.newInstance(config.toBuilder().name("sender").build());
            var client = new WebSocketClient(config, null) {
                @Override
                protected GatewayClient createGatewayClient(MessageType type, String topic) {
                    if (type != MessageType.WEBREQUEST) {
                        return super.createGatewayClient(type, topic);
                    }
                    // The handler obtains this shared gateway after tracking starts but before Jetty binds.
                    var message = request.serialize(ForwardProxyConsumer.serializer);
                    message.setSource(sender.id());
                    message.setRequestId(1);
                    sender.getGatewayClient(type).append(Guarantee.STORED, message).orTimeout(5, TimeUnit.SECONDS).join();
                    received.orTimeout(5, TimeUnit.SECONDS).join();
                    var gateway = new WebsocketGatewayClient(gatewayUrl(type, topic, config), this, type, topic) {
                        @Override
                        public CompletableFuture<Void> append(Guarantee guarantee, SerializedMessage... messages) {
                            var receipt = super.append(guarantee, messages);
                            if (guarantee == Guarantee.STORED) {
                                return receipt.thenRun(() -> stored.complete(messages[0].getMessageId()));
                            }
                            return receipt;
                        }
                    };
                    // The sender has its own connection. Establish the proxy's actual append route before
                    // Jetty fails, so cancelling readiness cannot interrupt its first handshake during rollback.
                    var connected = new CompletableFuture<Void>();
                    var observation = gateway.maintainConnections(type.name(), available -> {
                        if (available) {
                            connected.complete(null);
                        }
                    });
                    try {
                        connected.orTimeout(5, TimeUnit.SECONDS).join();
                        return gateway;
                    } catch (RuntimeException | Error failure) {
                        gateway.close();
                        throw failure;
                    } finally {
                        observation.cancel();
                    }
                }
            };
            var proxy = ProxyServerConfig.forRuntime(url).withPort(occupied.getLocalPort());
            try {
                assertThrows(IllegalStateException.class,
                             () -> ProxyServer.start(proxy, "127.0.0.1", client, Duration.ZERO));
                assertEquals(request.getMessageId(), stored.getNow(null));
            } finally {
                release.complete(null);
                sender.shutDown();
            }
        } finally {
            target.stop(0);
            if (runtime != null) {
                runtime.stop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void failedHttpStartupStopsTheAlreadyStartedConsumers(boolean directional) throws Exception {
        Server runtime = null;
        var unexpectedlyStarted = new java.util.concurrent.atomic.AtomicReference<ProxyServer>();
        String previousFluxzeroProxyPort = System.getProperty("FLUXZERO_PROXY_PORT");
        String previousFluxzeroBaseUrl = System.getProperty("FLUXZERO_BASE_URL");
        String previousProxyMetricsEnabled = System.getProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY);
        String previousProxyCompressionAlgorithms = System.getProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY);
        String previousDrainDelay = System.getProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY);
        String previousShutdownTimeout = System.getProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY);
        try (ServerSocket occupiedPort = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
            runtime = startLocalRuntime();
            configureProxy("ws://127.0.0.1:" + localPort(runtime), 0L, 1_000L);
            System.setProperty("FLUXZERO_PROXY_PORT", Integer.toString(occupiedPort.getLocalPort()));

            var config = ProxyServerConfig.fromProperties();
            Set<Thread> threadsBeforeStartup = Thread.getAllStackTraces().keySet();
            assertThrows(IllegalStateException.class, () -> unexpectedlyStarted.set(ProxyServer.start(
                    config, "127.0.0.1", directional ? Duration.ZERO : null)));
            assertStartedThreadsStopped(threadsBeforeStartup,
                                        config.applicationName() + "_$proxy-request-handler-WEBRESPONSE-");
            assertStartedThreadsStopped(threadsBeforeStartup, "forward-proxy-WEBREQUEST-");
        } finally {
            if (unexpectedlyStarted.get() != null) {
                unexpectedlyStarted.get().cancel();
            }
            if (runtime != null) {
                runtime.stop();
            }
            restoreProperty("FLUXZERO_PROXY_PORT", previousFluxzeroProxyPort);
            restoreProperty("FLUXZERO_BASE_URL", previousFluxzeroBaseUrl);
            restoreProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, previousProxyMetricsEnabled);
            restoreProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, previousProxyCompressionAlgorithms);
            restoreProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, previousDrainDelay);
            restoreProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, previousShutdownTimeout);
        }
    }

    @Test
    @Timeout(45)
    void startsHttpAndForwardProxyUsingConfiguredProperties() throws Exception {
        Server testServer = null;
        ProxyServer proxyServer = null;
        Fluxzero requester = null;
        ServerSocket occupiedProxyPort = null;
        String previousFluxzeroProxyPort = System.getProperty("FLUXZERO_PROXY_PORT");
        String previousProxyPort = System.getProperty("PROXY_PORT");
        String previousFluxzeroBaseUrl = System.getProperty("FLUXZERO_BASE_URL");
        String previousFluxBaseUrl = System.getProperty("FLUX_BASE_URL");
        String previousFluxUrl = System.getProperty("FLUX_URL");
        String previousProxyMetricsEnabled = System.getProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY);
        String previousProxyCompressionAlgorithms = System.getProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY);
        String previousDrainDelay = System.getProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY);
        String previousShutdownTimeout = System.getProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY);
        try {
            testServer = startLocalRuntime();
            String runtimeUrl = "ws://127.0.0.1:" + localPort(testServer);
            occupiedProxyPort = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));

            System.setProperty("FLUXZERO_PROXY_PORT", "0");
            System.setProperty("PROXY_PORT", String.valueOf(occupiedProxyPort.getLocalPort()));
            System.setProperty("FLUXZERO_BASE_URL", runtimeUrl);
            System.setProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, "false");
            System.setProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, NONE.name());
            System.setProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, "1000");
            System.setProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, "5000");
            System.clearProperty("FLUX_BASE_URL");
            System.clearProperty("FLUX_URL");

            proxyServer = startLocalProxy();

            assertTrue(proxyServer.getPort() > 0);
            assertNotEquals(occupiedProxyPort.getLocalPort(), proxyServer.getPort());

            String healthUrl = "http://127.0.0.1:" + proxyServer.getPort() + "/proxy/health";
            String readinessUrl = "http://127.0.0.1:" + proxyServer.getPort() + ProxyServer.DEFAULT_READINESS_ENDPOINT;
            assertLocalHealth(healthUrl);
            assertEventuallyReady(proxyServer, readinessUrl);

            WebSocketClient.ClientConfig requesterConfig = WebSocketClient.ClientConfig.builder()
                    .name("proxy-lifecycle-test")
                    .runtimeBaseUrl(runtimeUrl)
                    .supportedCompressionAlgorithms(List.of(NONE))
                    .disableMetrics(true)
                    .build();
            requester = DefaultFluxzero.builder()
                    .disableAutomaticTracking()
                    .disableTrackingMetrics()
                    .disableShutdownHook()
                    .disableKeepalive()
                    .build(WebSocketClient.newInstance(requesterConfig));
            requester.registerHandlers(new Object() {
                @HandleGet("/during-drain")
                String duringDrain() {
                    return "accepted-during-drain";
                }
            });
            WebResponse response = sendForwardedHealthRequest(requester, healthUrl);
            assertEquals(200, response.getStatus());
            assertEquals("Healthy", new String(response.<byte[]>getPayload(), StandardCharsets.UTF_8));
            assertEventuallyStatus("http://127.0.0.1:" + proxyServer.getPort() + "/during-drain",
                                   200, "accepted-during-drain");

            CompletableFuture<Void> shutdown = CompletableFuture.runAsync(proxyServer::cancel);
            assertEventuallyStatus(readinessUrl, 503, "Not ready");
            assertFalse(shutdown.isDone(), "Proxy should remain available while the load balancer observes readiness");
            assertLocalHealth(healthUrl);
            assertEventuallyStatus("http://127.0.0.1:" + proxyServer.getPort() + "/during-drain",
                                   200, "accepted-during-drain");
            shutdown.get(5, TimeUnit.SECONDS);
            proxyServer.cancel();
        } finally {
            if (requester != null) {
                requester.close(true);
            }
            if (proxyServer != null) {
                proxyServer.cancel();
            }
            if (occupiedProxyPort != null) {
                occupiedProxyPort.close();
            }
            if (testServer != null) {
                testServer.stop();
            }
            restoreProperty("FLUXZERO_PROXY_PORT", previousFluxzeroProxyPort);
            restoreProperty("PROXY_PORT", previousProxyPort);
            restoreProperty("FLUXZERO_BASE_URL", previousFluxzeroBaseUrl);
            restoreProperty("FLUX_BASE_URL", previousFluxBaseUrl);
            restoreProperty("FLUX_URL", previousFluxUrl);
            restoreProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, previousProxyMetricsEnabled);
            restoreProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, previousProxyCompressionAlgorithms);
            restoreProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, previousDrainDelay);
            restoreProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, previousShutdownTimeout);
        }
    }

    @Test
    @Timeout(20)
    void shutdownLetsCurrentForwardBatchComplete() throws Exception {
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        ExecutorService targetExecutor = Executors.newCachedThreadPool();
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.setExecutor(targetExecutor);
        target.createContext("/", exchange -> {
            requestReceived.countDown();
            try {
                releaseResponse.await();
                byte[] response = "completed".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        target.start();

        Server runtime = null;
        ProxyServer proxyServer = null;
        Fluxzero requester = null;
        String previousFluxzeroProxyPort = System.getProperty("FLUXZERO_PROXY_PORT");
        String previousFluxzeroBaseUrl = System.getProperty("FLUXZERO_BASE_URL");
        String previousProxyMetricsEnabled = System.getProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY);
        String previousProxyCompressionAlgorithms = System.getProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY);
        String previousDrainDelay = System.getProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY);
        String previousShutdownTimeout = System.getProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY);
        try {
            runtime = startLocalRuntime();
            String runtimeUrl = "ws://127.0.0.1:" + localPort(runtime);
            configureProxy(runtimeUrl, 0L, 5_000L);
            proxyServer = startLocalProxy();
            assertEventuallyReady(proxyServer,
                                  "http://127.0.0.1:" + proxyServer.getPort() + ProxyServer.DEFAULT_READINESS_ENDPOINT);
            requester = newRequester(runtimeUrl);

            CompletableFuture<WebResponse> response = requester.webRequestGateway().send(
                    WebRequest.builder().url("http://127.0.0.1:" + target.getAddress().getPort()).method(GET).build(),
                    WebRequestSettings.builder().timeout(Duration.ofSeconds(5)).build());
            assertTrue(requestReceived.await(2, TimeUnit.SECONDS));
            CompletableFuture<Void> shutdown = CompletableFuture.runAsync(proxyServer::cancel);

            assertEventuallyDraining(proxyServer);
            assertFalse(shutdown.isDone(), "Shutdown returned before the active forward request completed");

            releaseResponse.countDown();
            CompletableFuture<Integer> responseStatus = response.thenApply(WebResponse::getStatus);
            CompletableFuture.allOf(responseStatus, shutdown).get(6, TimeUnit.SECONDS);
            assertEquals(200, responseStatus.join());
        } finally {
            releaseResponse.countDown();
            if (requester != null) {
                requester.close(true);
            }
            if (proxyServer != null) {
                proxyServer.cancel();
            }
            if (runtime != null) {
                runtime.stop();
            }
            target.stop(0);
            targetExecutor.shutdownNow();
            restoreProperty("FLUXZERO_PROXY_PORT", previousFluxzeroProxyPort);
            restoreProperty("FLUXZERO_BASE_URL", previousFluxzeroBaseUrl);
            restoreProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, previousProxyMetricsEnabled);
            restoreProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, previousProxyCompressionAlgorithms);
            restoreProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, previousDrainDelay);
            restoreProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, previousShutdownTimeout);
        }
    }

    @Test
    @Timeout(20)
    void shutdownRequeuesPermanentlyBlockedForwardRequestAfterDeadline() throws Exception {
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch neverReleaseDuringShutdown = new CountDownLatch(1);
        ExecutorService targetExecutor = Executors.newCachedThreadPool();
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.setExecutor(targetExecutor);
        target.createContext("/", exchange -> {
            requestReceived.countDown();
            try {
                neverReleaseDuringShutdown.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] response = "retried".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        target.start();

        Server runtime = null;
        ProxyServer proxyServer = null;
        ProxyServer restartedProxy = null;
        Fluxzero requester = null;
        String previousFluxzeroProxyPort = System.getProperty("FLUXZERO_PROXY_PORT");
        String previousFluxzeroBaseUrl = System.getProperty("FLUXZERO_BASE_URL");
        String previousProxyMetricsEnabled = System.getProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY);
        String previousProxyCompressionAlgorithms = System.getProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY);
        String previousDrainDelay = System.getProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY);
        String previousShutdownTimeout = System.getProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY);
        try {
            runtime = startLocalRuntime();
            String runtimeUrl = "ws://127.0.0.1:" + localPort(runtime);
            configureProxy(runtimeUrl, 0L, 200L);
            proxyServer = startLocalProxy();
            assertEventuallyReady(proxyServer,
                                  "http://127.0.0.1:" + proxyServer.getPort() + ProxyServer.DEFAULT_READINESS_ENDPOINT);
            requester = newRequester(runtimeUrl);

            CompletableFuture<WebResponse> response = requester.webRequestGateway().send(
                    WebRequest.builder().url("http://127.0.0.1:" + target.getAddress().getPort()).method(GET).build(),
                    WebRequestSettings.builder().timeout(Duration.ofSeconds(10)).build());
            assertTrue(requestReceived.await(2, TimeUnit.SECONDS));
            long start = System.nanoTime();

            proxyServer.cancel();

            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
                       "Forced proxy shutdown exceeded its hard-stop allowance");
            assertFalse(response.isDone(), "Hard stop should hand off the request instead of publishing a local 502");
            neverReleaseDuringShutdown.countDown();
            restartedProxy = startLocalProxy();
            assertEventuallyReady(restartedProxy,
                                  "http://127.0.0.1:" + restartedProxy.getPort()
                                  + ProxyServer.DEFAULT_READINESS_ENDPOINT);
            assertEquals(200, response.get(5, TimeUnit.SECONDS).getStatus());
        } finally {
            neverReleaseDuringShutdown.countDown();
            if (requester != null) {
                requester.close(true);
            }
            if (proxyServer != null) {
                proxyServer.cancel();
            }
            if (restartedProxy != null) {
                restartedProxy.cancel();
            }
            if (runtime != null) {
                runtime.stop();
            }
            target.stop(0);
            targetExecutor.shutdownNow();
            restoreProperty("FLUXZERO_PROXY_PORT", previousFluxzeroProxyPort);
            restoreProperty("FLUXZERO_BASE_URL", previousFluxzeroBaseUrl);
            restoreProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, previousProxyMetricsEnabled);
            restoreProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, previousProxyCompressionAlgorithms);
            restoreProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, previousDrainDelay);
            restoreProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, previousShutdownTimeout);
        }
    }

    private static void configureProxy(String runtimeUrl, long drainDelayMillis, long shutdownTimeoutMillis) {
        System.setProperty("FLUXZERO_PROXY_PORT", "0");
        System.setProperty("FLUXZERO_BASE_URL", runtimeUrl);
        System.setProperty(ForwardProxyConsumer.METRICS_ENABLED_PROPERTY, "false");
        System.setProperty(ProxyServer.COMPRESSION_ALGORITHMS_PROPERTY, NONE.name());
        System.setProperty(ProxyServer.DRAIN_DELAY_MILLIS_PROPERTY, Long.toString(drainDelayMillis));
        System.setProperty(ProxyServer.SHUTDOWN_TIMEOUT_MILLIS_PROPERTY, Long.toString(shutdownTimeoutMillis));
    }

    private static Fluxzero newRequester(String runtimeUrl) {
        WebSocketClient.ClientConfig requesterConfig = WebSocketClient.ClientConfig.builder()
                .name("proxy-lifecycle-test")
                .runtimeBaseUrl(runtimeUrl)
                .supportedCompressionAlgorithms(List.of(NONE))
                .disableMetrics(true)
                .build();
        return DefaultFluxzero.builder()
                .disableAutomaticTracking()
                .disableTrackingMetrics()
                .disableShutdownHook()
                .disableKeepalive()
                .build(WebSocketClient.newInstance(requesterConfig));
    }

    private static void assertEventuallyReady(ProxyServer proxyServer, String readinessUrl) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!proxyServer.isReady() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(proxyServer.isReady(), "Proxy did not become ready after connecting to the tracking endpoint");
        assertEventuallyStatus(readinessUrl, 200, "Ready");
    }

    private static Server startLocalRuntime() {
        return TestServer.startServer(new InetSocketAddress("127.0.0.1", 0));
    }

    private static ProxyServer startLocalProxy() {
        return ProxyServer.start(ProxyServerConfig.fromProperties(), "127.0.0.1");
    }

    private static void assertEventuallyDraining(ProxyServer proxyServer) {
        long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        while (proxyServer.isReady() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertFalse(proxyServer.isReady(), "Proxy did not enter draining state");
    }

    private static void assertEventuallyStatus(String url, int status, String body) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpClient httpClient = HttpClient.newBuilder().build();
                try {
                    var response = httpClient.send(
                            HttpRequest.newBuilder(URI.create(url)).GET().build(), BodyHandlers.ofString());
                    assertEquals(status, response.statusCode(), () ->
                            "Unexpected response for %s: headers=%s, body=%s".formatted(
                                    response.uri(), response.headers().map(), response.body()));
                    assertEquals(body, response.body());
                    return;
                } finally {
                    httpClient.shutdownNow();
                }
            } catch (AssertionError e) {
                lastError = e;
            }
            Thread.sleep(10L);
        }
        throw lastError == null ? new AssertionError("No response from " + url) : lastError;
    }

    private static void assertLocalHealth(String healthUrl) throws Exception {
        HttpClient httpClient = HttpClient.newBuilder().build();
        try {
            long deadline = System.nanoTime() + LOCAL_HEALTH_MAX_WAIT.toNanos();
            while (true) {
                try {
                    var response = httpClient.send(
                            HttpRequest.newBuilder(URI.create(healthUrl)).GET().build(), BodyHandlers.ofString());
                    assertEquals(200, response.statusCode());
                    assertEquals("Healthy", response.body());
                    return;
                } catch (IOException e) {
                    if (System.nanoTime() >= deadline) {
                        throw e;
                    }
                    Thread.sleep(FORWARDED_HEALTH_RETRY_DELAY.toMillis());
                }
            }
        } finally {
            httpClient.shutdownNow();
        }
    }

    private static WebResponse sendForwardedHealthRequest(Fluxzero requester, String healthUrl)
            throws InterruptedException {
        long deadline = System.nanoTime() + FORWARDED_HEALTH_MAX_WAIT.toNanos();
        while (true) {
            try {
                return requester.webRequestGateway().sendAndWait(WebRequest.builder()
                                                                 .url(healthUrl)
                                                                 .method(GET)
                                                                 .build(),
                                                         WebRequestSettings.builder()
                                                                 .timeout(FORWARDED_HEALTH_ATTEMPT_TIMEOUT)
                                                                 .build());
            } catch (TimeoutException e) {
                if (System.nanoTime() >= deadline) {
                    throw e;
                }
                Thread.sleep(FORWARDED_HEALTH_RETRY_DELAY.toMillis());
            }
        }
    }

    private static int localPort(Server server) {
        return ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    /**
     * Requires the consumer threads that this startup attempt created to terminate. Threads that already existed are
     * not this attempt's to stop, so the evidence does not depend on what else runs in the JVM. The join timeout only
     * bounds a hang.
     */
    private static void assertStartedThreadsStopped(Set<Thread> threadsBeforeStartup, String namePrefix)
            throws InterruptedException {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!threadsBeforeStartup.contains(thread) && thread.getName().startsWith(namePrefix)) {
                assertTrue(thread.join(Duration.ofSeconds(10)), () -> "Thread " + thread.getName() + " did not stop");
            }
        }
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
