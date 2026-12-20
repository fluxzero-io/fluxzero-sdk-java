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

import io.fluxzero.common.Registration;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.VirtualThreads;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.websocket.server.ServerWebSocketContainer;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.common.ObjectUtils.supportsVirtualThreadWorkers;
import static io.fluxzero.proxy.ProxyServerConfig.getConfiguredPort;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getBooleanProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getFirstAvailableProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getIntegerProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getLongProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getProperty;

@Slf4j
public class ProxyServer implements Registration {

    static final String READINESS_ENDPOINT_PROPERTY = "PROXY_READINESS_ENDPOINT";
    static final String DRAIN_DELAY_MILLIS_PROPERTY = "FLUXZERO_PROXY_DRAIN_DELAY_MILLIS";
    static final String SHUTDOWN_TIMEOUT_MILLIS_PROPERTY = "FLUXZERO_PROXY_SHUTDOWN_TIMEOUT_MILLIS";

    static final String DEFAULT_READINESS_ENDPOINT = "/proxy/ready";
    static final long DEFAULT_DRAIN_DELAY_MILLIS = 0L;
    static final long DEFAULT_SHUTDOWN_TIMEOUT_MILLIS = 60_000L;

    /**
     * Default maximum request body size: 256 MiB
     */
    public static final long DEFAULT_MAX_REQUEST_BODY_SIZE = 1L << 28;

    /**
     * Default maximum multipart request body size: 1 GiB
     */
    public static final long DEFAULT_MAX_MULTIPART_REQUEST_BODY_SIZE = 1L << 30;

    /**
     * Default maximum request and response header size: 1 MiB
     */
    public static final int DEFAULT_MAX_HEADER_SIZE = 1 << 20;

    /**
     * Default initial response header buffer capacity: 8 KiB
     */
    public static final int DEFAULT_RESPONSE_HEADER_BUFFER_SIZE = 8 << 10;

    /**
     * Default connector idle timeout: 60 seconds
     */
    public static final long DEFAULT_IDLE_TIMEOUT_MILLIS = 60_000L;

    /**
     * Default Jetty maximum platform thread count.
     */
    public static final int DEFAULT_MAX_THREADS = 200;

    /**
     * Default Jetty minimum platform thread count.
     */
    public static final int DEFAULT_MIN_THREADS = 8;

    /**
     * Default maximum in-flight web requests accepted by the proxy. A value of {@code 0} disables this guardrail.
     */
    public static final int DEFAULT_MAX_IN_FLIGHT_WEB_REQUESTS = 0;

    /**
     * Default maximum queued outgoing websocket sends per session.
     */
    public static final int DEFAULT_MAX_PENDING_WEBSOCKET_SENDS = 1024;

    /**
     * Default websocket idle timeout: 120 seconds
     */
    public static final long DEFAULT_WEBSOCKET_IDLE_TIMEOUT_MILLIS = 120_000L;

    /**
     * Default delay between proxy websocket keep-alive pings: 55 seconds
     */
    public static final long DEFAULT_WEBSOCKET_PING_DELAY_MILLIS = 55_000L;

    /**
     * Default time allowed for receiving a proxy websocket keep-alive pong: 10 seconds
     */
    public static final long DEFAULT_WEBSOCKET_PING_TIMEOUT_MILLIS = 10_000L;

    static final String MAX_REQUEST_BODY_SIZE_PROPERTY = "FLUXZERO_PROXY_MAX_REQUEST_BODY_SIZE";
    static final String MAX_MULTIPART_REQUEST_BODY_SIZE_PROPERTY = "FLUXZERO_PROXY_MAX_MULTIPART_REQUEST_BODY_SIZE";
    /**
     * Initial response header buffer capacity in bytes. The environment variable is
     * {@code FLUXZERO_PROXY_RESPONSE_HEADER_BUFFER_SIZE}. The default is 8 KiB. This controls
     * header buffering, not response body size or the maximum accepted header size. Larger headers use Jetty's
     * overflow path up to the separately configured maximum.
     */
    public static final String RESPONSE_HEADER_BUFFER_SIZE_PROPERTY = "fluxzero.proxy.responseHeaderBufferSize";

    /**
     * Whether Jetty uses direct buffers for HTTP output. The environment variable is
     * {@code FLUXZERO_PROXY_USE_OUTPUT_DIRECT_BYTE_BUFFERS}. Disable this to account output buffers on the Java heap.
     * The default is {@code true}.
     */
    public static final String USE_OUTPUT_DIRECT_BYTE_BUFFERS_PROPERTY =
            "fluxzero.proxy.useOutputDirectByteBuffers";

    /**
     * Maximum HTTP/2 response-header list size in bytes. The environment variable is
     * {@code FLUXZERO_PROXY_HTTP2_MAX_RESPONSE_HEADER_SIZE}. The default is 16 KiB, independently of
     * {@code fluxzero.defaults.version}. An explicit positive value overrides this default.
     * The shared response maximum and the peer's advertised maximum still cap this value.
     * HTTP/1 headers and incoming requests are unaffected.
     */
    public static final String HTTP2_MAX_RESPONSE_HEADER_SIZE_PROPERTY = "fluxzero.proxy.http2MaxResponseHeaderSize";

    private static final int DEFAULT_HTTP2_MAX_RESPONSE_HEADER_SIZE = 16 << 10;

    static final String MAX_HEADER_SIZE_PROPERTY = "FLUXZERO_PROXY_MAX_HEADER_SIZE";
    static final String IDLE_TIMEOUT_MILLIS_PROPERTY = "FLUXZERO_PROXY_IDLE_TIMEOUT_MILLIS";
    static final String MAX_THREADS_PROPERTY = "FLUXZERO_PROXY_MAX_THREADS";
    static final String MIN_THREADS_PROPERTY = "FLUXZERO_PROXY_MIN_THREADS";
    static final String USE_VIRTUAL_THREADS_PROPERTY = "FLUXZERO_PROXY_USE_VIRTUAL_THREADS";
    static final String MAX_IN_FLIGHT_WEB_REQUESTS_PROPERTY = "FLUXZERO_PROXY_MAX_IN_FLIGHT_WEB_REQUESTS";
    static final String MAX_PENDING_WEBSOCKET_SENDS_PROPERTY = "FLUXZERO_PROXY_MAX_PENDING_WEBSOCKET_SENDS";
    static final String WEBSOCKET_IDLE_TIMEOUT_MILLIS_PROPERTY = "FLUXZERO_PROXY_WEBSOCKET_IDLE_TIMEOUT_MILLIS";
    static final String WEBSOCKET_PING_DELAY_MILLIS_PROPERTY = "FLUXZERO_PROXY_WEBSOCKET_PING_DELAY_MILLIS";
    static final String WEBSOCKET_PING_TIMEOUT_MILLIS_PROPERTY = "FLUXZERO_PROXY_WEBSOCKET_PING_TIMEOUT_MILLIS";
    static final String COMPRESSION_ALGORITHMS_PROPERTY = "FLUXZERO_PROXY_COMPRESSION_ALGORITHMS";

    private static final long UNLIMITED_WEBSOCKET_SIZE = 0L;
    private static final long IMMEDIATE_STOP_TIMEOUT_MILLIS = 0L;
    private static final long GRACEFUL_STOP_TIMEOUT_MILLIS = 5000L;
    private static final byte[] HEALTH_PAYLOAD = "Healthy".getBytes(StandardCharsets.UTF_8);
    private static final String HEALTH_PAYLOAD_LENGTH = String.valueOf(HEALTH_PAYLOAD.length);
    private static final byte[] READY_PAYLOAD = "Ready".getBytes(StandardCharsets.UTF_8);
    private static final String READY_PAYLOAD_LENGTH = String.valueOf(READY_PAYLOAD.length);
    private static final byte[] NOT_READY_PAYLOAD = "Not ready".getBytes(StandardCharsets.UTF_8);
    private static final String NOT_READY_PAYLOAD_LENGTH = String.valueOf(NOT_READY_PAYLOAD.length);

    /**
     * Standalone process entry point.
     *
     * <p>Do not call this method to embed the proxy in another application. Use {@link #start()} instead so the caller
     * owns the proxy lifecycle and shutdown order.</p>
     */
    public static void main(final String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> log.error("Uncaught error", e));
        ProxyServerConfig config = ProxyServerConfig.fromProperties();
        Duration grace = DirectionalReadiness.configuredGrace(ApplicationProperties::getProperty);
        Client client = createClient(config);

        Fluxzero fluxzero = DefaultFluxzero.builder()
                .disableAutomaticTracking()
                .makeApplicationInstance(true)
                .build(client);

        ForwardProxyConsumer.Lifecycle forwardProxy = ForwardProxyConsumer.startManaged(client);
        ProxyServer proxyServer;
        ProxyRequestHandler handler = null;
        try {
            handler = new ProxyRequestHandler(client);
            proxyServer = startHttpProxyOnly(
                    getConfiguredPort(), handler, forwardProxy, forwardProxy::force,
                    Registration.noOp(), true, LifecycleState.STARTING,
                    config.healthEndpoint(), "0.0.0.0", client, forwardProxy, grace);
            proxyServer.probeRuntimeReadiness(client);
        } catch (RuntimeException | Error e) {
            rollbackStartup(forwardProxy, handler, () -> fluxzero.close(true), e);
            throw e;
        }
        logStarted(proxyServer);

        fluxzero.beforeShutdown(() -> {
            log.info("Stopping Fluxzero proxy server");
            proxyServer.cancel();
        });
    }

    /**
     * Starts an embedded proxy server using the configured port and runtime base URL.
     *
     * <p>The port is resolved from {@code FLUXZERO_PROXY_PORT}, {@code PROXY_PORT}, or {@code 8080}, in that order. The
     * Fluxzero runtime URL is resolved from {@code FLUXZERO_BASE_URL}, {@code FLUX_BASE_URL}, or {@code FLUX_URL}, in
     * that order. The returned server owns the created Fluxzero client and forward proxy consumer; callers should stop
     * all embedded proxy resources by calling {@link #cancel()}.</p>
     *
     * <p>This method does not register a JVM shutdown hook, create a Fluxzero keepalive thread, or set a global
     * Fluxzero application instance. Use {@link #main(String[])} for standalone process startup.</p>
     *
     * @return a ProxyServer instance representing the started proxy server and owned embedded resources
     */
    public static ProxyServer start() {
        return start(ProxyServerConfig.fromProperties(), "0.0.0.0",
                     DirectionalReadiness.configuredGrace(ApplicationProperties::getProperty));
    }

    /**
     * Starts an embedded proxy server with explicit configuration.
     *
     * <p>The returned server owns the created Fluxzero client and forward proxy consumer; callers should stop all
     * embedded proxy resources by calling {@link #cancel()}.</p>
     *
     * @param config proxy server configuration
     * @return a ProxyServer instance representing the started proxy server and owned embedded resources
     */
    public static ProxyServer start(ProxyServerConfig config) {
        return start(config, "0.0.0.0");
    }

    /**
     * Starts an embedded proxy on an explicit interface, with the port and backend settings from {@code config}.
     * Use {@code "127.0.0.1"} for isolated loopback tests; other overloads retain their all-interface binding.
     * The returned proxy owns its client and forward consumer and must be stopped with {@link #cancel()}.
     *
     * @param config proxy configuration
     * @param host interface address to bind
     * @return the started proxy
     */
    public static ProxyServer start(ProxyServerConfig config, String host) {
        return start(config, host, null);
    }

    /**
     * Starts an embedded proxy with local ingress and egress readiness probes for its configured namespace.
     *
     * @param config proxy configuration
     * @param host interface address to bind
     * @param grace continuous disconnect tolerance, or null to disable the directional probes
     * @return the started proxy
     */
    public static ProxyServer start(ProxyServerConfig config, String host, Duration grace) {
        if (grace != null) {
            DirectionalReadiness.validateGrace(grace);
        }
        return start(config, host, createClient(config), grace);
    }

    static ProxyServer start(ProxyServerConfig config, String host, Client client, Duration grace) {
        ForwardProxyConsumer.Lifecycle forwardProxyConsumer = null;
        ProxyRequestHandler handler = null;
        try {
            forwardProxyConsumer = ForwardProxyConsumer.startManaged(client);
            handler = new ProxyRequestHandler(client);
            ProxyServer proxyServer = startHttpProxyOnly(
                    config.port(), handler, forwardProxyConsumer,
                    forwardProxyConsumer::force, idempotent(client::shutDown), config.gracefulShutdown(),
                    LifecycleState.STARTING, config.healthEndpoint(), host, client, forwardProxyConsumer,
                    grace);
            proxyServer.probeRuntimeReadiness(client);
            logStarted(proxyServer);
            return proxyServer;
        } catch (RuntimeException | Error e) {
            rollbackStartup(forwardProxyConsumer, handler, client::shutDown, e);
            throw e;
        }
    }

    private static void rollbackStartup(ForwardProxyConsumer.Lifecycle forwarder, ProxyRequestHandler handler,
                                        Runnable closeClient, Throwable failure) {
        // The handler and forwarder share the request gateway. Keep it open for the bounded handoff.
        try {
            if (forwarder != null) {
                forwarder.force();
                awaitForcedShutdown(stopBackend(forwarder));
            }
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
        try {
            if (handler != null) {
                handler.close(false);
            }
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
        try {
            closeClient.run();
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    /**
     * Starts a loopback-only HTTP surface for in-process tests with their own forwarding lifecycle.
     * Binding the exact client address prevents wildcard/specific-address port sharing on macOS.
     */
    static ProxyServer startHttpProxyOnly(int port, ProxyRequestHandler proxyHandler) {
        return startHttpProxyOnly(port, proxyHandler, Registration.noOp(), () -> {}, Registration.noOp(),
                                  false, LifecycleState.READY,
                                  getProperty("proxy.health.endpoint", ProxyServerConfig.DEFAULT_HEALTH_ENDPOINT,
                                          "PROXY_HEALTH_ENDPOINT"),
                                  "127.0.0.1", null, null, null);
    }

    private static void logStarted(ProxyServer proxyServer) {
        ProxyVersion.version().ifPresentOrElse(
                version -> log.info("Fluxzero proxy server (version {}) running on port {}",
                                    version, proxyServer.getPort()),
                () -> log.info("Fluxzero proxy server running on port {}", proxyServer.getPort()));
    }

    private static ProxyServer startHttpProxyOnly(int port, ProxyRequestHandler proxyHandler,
                                                 Registration shutdownRegistration, Runnable forceShutdown,
                                                 Registration ownedClientShutdown, boolean gracefulShutdown,
                                                 LifecycleState initialState, String healthEndpoint, String host,
                                                 Client client, ForwardProxyConsumer.Lifecycle forwarder, Duration readinessGrace) {
        return startHttpProxyOnly(new Server(createThreadPool()), port, proxyHandler, shutdownRegistration,
                                  forceShutdown, ownedClientShutdown, gracefulShutdown, initialState, healthEndpoint, host,
                                  client, forwarder, readinessGrace);
    }

    /** Uses a caller-owned Jetty pool for isolated allocation tests and benchmarks. */
    static ProxyServer startHttpProxyOnly(Server server, ProxyRequestHandler handler, boolean ready) {
        return startHttpProxyOnly(server, 0, handler, Registration.noOp(), () -> {}, Registration.noOp(), false,
                                  ready ? LifecycleState.READY : LifecycleState.STARTING,
                                  ProxyServerConfig.DEFAULT_HEALTH_ENDPOINT, "127.0.0.1", null, null, null);
    }

    private static ProxyServer startHttpProxyOnly(Server server, int port, ProxyRequestHandler proxyHandler,
                                                 Registration shutdownRegistration, Runnable forceShutdown,
                                                 Registration ownedClientShutdown, boolean gracefulShutdown,
                                                 LifecycleState initialState, String healthEndpoint, String host,
                                                 Client client, ForwardProxyConsumer.Lifecycle forwarder, Duration readinessGrace) {
        server.setStopAtShutdown(false);
        // Standalone proxy shutdown remains graceful; tests use the HTTP-only helper with immediate Jetty stop.
        server.setStopTimeout(gracefulShutdown ? GRACEFUL_STOP_TIMEOUT_MILLIS : IMMEDIATE_STOP_TIMEOUT_MILLIS);

        HttpConfiguration httpConfiguration = new HttpConfiguration();
        httpConfiguration.setSendServerVersion(false);
        httpConfiguration.setSendXPoweredBy(false);
        int maxHeaderSize = getIntegerProperty("fluxzero.proxy.max-header-size", DEFAULT_MAX_HEADER_SIZE,
                MAX_HEADER_SIZE_PROPERTY);
        httpConfiguration.setRequestHeaderSize(maxHeaderSize);
        Integer initialHeaderSize = getIntegerProperty(RESPONSE_HEADER_BUFFER_SIZE_PROPERTY);
        configureResponseHeaders(httpConfiguration, maxHeaderSize, initialHeaderSize);
        httpConfiguration.setUseOutputDirectByteBuffers(
                getBooleanProperty(USE_OUTPUT_DIRECT_BYTE_BUFFERS_PROPERTY, true));
        ServerConnector connector = new ServerConnector(
                server,
                new HttpConnectionFactory(httpConfiguration),
                new HTTP2CServerConnectionFactory(http2Configuration(httpConfiguration, ApplicationProperties::getProperty)));
        connector.setHost(host);
        connector.setPort(port);
        connector.setIdleTimeout(getLongProperty("fluxzero.proxy.idle-timeout-millis", DEFAULT_IDLE_TIMEOUT_MILLIS,
                IDLE_TIMEOUT_MILLIS_PROPERTY));
        server.addConnector(connector);

        proxyHandler.setMaxRequestBodySize(getLongProperty("fluxzero.proxy.max-request-body-size",
                DEFAULT_MAX_REQUEST_BODY_SIZE, MAX_REQUEST_BODY_SIZE_PROPERTY));
        proxyHandler.setMaxMultipartRequestBodySize(getLongProperty("fluxzero.proxy.max-multipart-request-body-size",
                DEFAULT_MAX_MULTIPART_REQUEST_BODY_SIZE, MAX_MULTIPART_REQUEST_BODY_SIZE_PROPERTY));
        proxyHandler.setMaxInFlightWebRequests(getConfiguredMaxInFlightWebRequests());
        proxyHandler.setMaxPendingWebsocketSends(getConfiguredMaxPendingWebsocketSends());

        String readinessEndpoint = getProperty("proxy.readiness.endpoint", DEFAULT_READINESS_ENDPOINT,
                READINESS_ENDPOINT_PROPERTY);
        if (healthEndpoint.equals(readinessEndpoint)) {
            throw new IllegalArgumentException("Proxy health and readiness endpoints must be different");
        }
        Duration drainDelay = configuredDrainDelay();
        Duration shutdownTimeout = configuredShutdownTimeout();
        AtomicReference<LifecycleState> lifecycleState = new AtomicReference<>(initialState);
        Handler handler = createHandler(server, proxyHandler, healthEndpoint, readinessEndpoint, lifecycleState);
        DirectionalReadiness directional = readinessGrace == null ? null
                : new DirectionalReadiness(readinessGrace.toNanos(), System::nanoTime);
        Registration observed = Registration.noOp();
        try {
            if (directional != null) {
                if (DirectionalReadiness.usesPath(healthEndpoint) || DirectionalReadiness.usesPath(readinessEndpoint)) {
                    throw new IllegalArgumentException("Directional readiness paths must differ from health and readiness paths");
                }
                if (!(client instanceof WebSocketClient transport)) {
                    throw new IllegalArgumentException("Directional readiness requires a WebSocketClient");
                }
                proxyHandler.startResponseTracking();
                observed = directional.observe(transport);
                handler = directional.handler(handler, () -> {
                    var state = lifecycleState.get();
                    return state == LifecycleState.STARTING || state == LifecycleState.READY;
                }, proxyHandler::isTrackingResponses, forwarder::isRunning);
            }
            server.setHandler(handler);
            server.start();
        } catch (Exception | Error e) {
            observed.cancel();
            try {
                server.stop();
            } catch (Exception stopError) {
                e.addSuppressed(stopError);
            }
            if (e instanceof Error error) { throw error; }
            throw new IllegalStateException("Failed to start Fluxzero proxy server", e);
        }
        Registration shutdown = directional == null ? shutdownRegistration : observed.merge(shutdownRegistration);
        return new ProxyServer(proxyHandler, server, connector.getLocalPort(), shutdown, forceShutdown,
                               ownedClientShutdown, gracefulShutdown, lifecycleState,
                               drainDelay, shutdownTimeout);
    }

    static void configureResponseHeaders(HttpConfiguration configuration, int maxHeaderSize, Integer initialSize) {
        // First establish the legacy effective maximum: Jetty retains its own 16 KiB maximum
        // when setResponseHeaderSize receives a smaller value. Do not tighten that contract.
        configuration.setResponseHeaderSize(maxHeaderSize);
        int configuredInitialSize = initialSize == null
                ? Math.min(DEFAULT_RESPONSE_HEADER_BUFFER_SIZE, configuration.getMaxResponseHeaderSize())
                : initialSize;
        if (configuredInitialSize < 1 || configuredInitialSize > configuration.getMaxResponseHeaderSize()) {
            throw new IllegalArgumentException(RESPONSE_HEADER_BUFFER_SIZE_PROPERTY
                                               + " must be between 1 and "
                                               + configuration.getMaxResponseHeaderSize());
        }
        configuration.setResponseHeaderSize(configuredInitialSize);
        if (configuredInitialSize < configuration.getMaxResponseHeaderSize()) {
            configuration.addCustomizer(new HeaderBufferConnectionCloseCustomizer());
        }
    }

    static HttpConfiguration http2Configuration(HttpConfiguration http1, PropertySource properties) {
        HttpConfiguration http2 = new HttpConfiguration(http1);
        int maximum = properties.getInteger(HTTP2_MAX_RESPONSE_HEADER_SIZE_PROPERTY,
                                            DEFAULT_HTTP2_MAX_RESPONSE_HEADER_SIZE);
        if (maximum <= 0) {
            throw new IllegalArgumentException(HTTP2_MAX_RESPONSE_HEADER_SIZE_PROPERTY + " must be positive");
        }
        // Jetty allocates the HPACK output buffer against this ceiling, including after peer SETTINGS updates.
        http2.setMaxResponseHeaderSize(Math.min(maximum, http1.getMaxResponseHeaderSize()));
        return http2;
    }

    private static QueuedThreadPool createThreadPool() {
        int maxThreads = getIntegerProperty("fluxzero.proxy.max-threads", DEFAULT_MAX_THREADS, MAX_THREADS_PROPERTY);
        int minThreads = getIntegerProperty("fluxzero.proxy.min-threads", DEFAULT_MIN_THREADS, MIN_THREADS_PROPERTY);
        if (maxThreads < 1) {
            throw new IllegalArgumentException(MAX_THREADS_PROPERTY + " must be >= 1");
        }
        if (minThreads < 1) {
            throw new IllegalArgumentException(MIN_THREADS_PROPERTY + " must be >= 1");
        }
        if (minThreads > maxThreads) {
            throw new IllegalArgumentException(MIN_THREADS_PROPERTY + " must be <= " + MAX_THREADS_PROPERTY);
        }

        QueuedThreadPool threadPool = new QueuedThreadPool(maxThreads, minThreads);
        threadPool.setName("fluxzero-proxy");
        if (getBooleanProperty("fluxzero.proxy.use-virtual-threads", false, USE_VIRTUAL_THREADS_PROPERTY)) {
            if (supportsVirtualThreadWorkers()) {
                threadPool.setVirtualThreadsExecutor(VirtualThreads.getDefaultVirtualThreadsExecutor());
            } else {
                log.warn("{} is enabled but virtual-thread workers are only supported on Java 25+",
                         USE_VIRTUAL_THREADS_PROPERTY);
            }
        }
        return threadPool;
    }

    private static int getConfiguredMaxInFlightWebRequests() {
        int maxInFlight = getIntegerProperty("fluxzero.proxy.max-in-flight-web-requests",
                DEFAULT_MAX_IN_FLIGHT_WEB_REQUESTS, MAX_IN_FLIGHT_WEB_REQUESTS_PROPERTY);
        if (maxInFlight < 0) {
            throw new IllegalArgumentException(MAX_IN_FLIGHT_WEB_REQUESTS_PROPERTY + " must be >= 0");
        }
        return maxInFlight;
    }

    private static int getConfiguredMaxPendingWebsocketSends() {
        int maxPendingSends = getIntegerProperty("fluxzero.proxy.max-pending-websocket-sends",
                DEFAULT_MAX_PENDING_WEBSOCKET_SENDS, MAX_PENDING_WEBSOCKET_SENDS_PROPERTY);
        if (maxPendingSends < 1) {
            throw new IllegalArgumentException(MAX_PENDING_WEBSOCKET_SENDS_PROPERTY + " must be >= 1");
        }
        return maxPendingSends;
    }

    static Duration getConfiguredWebsocketIdleTimeout() {
        long timeoutMillis = getLongProperty("fluxzero.proxy.websocket-idle-timeout-millis",
                DEFAULT_WEBSOCKET_IDLE_TIMEOUT_MILLIS, WEBSOCKET_IDLE_TIMEOUT_MILLIS_PROPERTY);
        if (timeoutMillis < 1) {
            throw new IllegalArgumentException(WEBSOCKET_IDLE_TIMEOUT_MILLIS_PROPERTY + " must be >= 1");
        }
        return Duration.ofMillis(timeoutMillis);
    }

    static Duration getConfiguredWebsocketPingDelay() {
        long delayMillis = getLongProperty("fluxzero.proxy.websocket-ping-delay-millis",
                DEFAULT_WEBSOCKET_PING_DELAY_MILLIS, WEBSOCKET_PING_DELAY_MILLIS_PROPERTY);
        if (delayMillis < 0) {
            throw new IllegalArgumentException(WEBSOCKET_PING_DELAY_MILLIS_PROPERTY + " must be >= 0");
        }
        return Duration.ofMillis(delayMillis);
    }

    static Duration getConfiguredWebsocketPingTimeout() {
        long timeoutMillis = getLongProperty("fluxzero.proxy.websocket-ping-timeout-millis",
                DEFAULT_WEBSOCKET_PING_TIMEOUT_MILLIS, WEBSOCKET_PING_TIMEOUT_MILLIS_PROPERTY);
        if (timeoutMillis < 1) {
            throw new IllegalArgumentException(WEBSOCKET_PING_TIMEOUT_MILLIS_PROPERTY + " must be >= 1");
        }
        return Duration.ofMillis(timeoutMillis);
    }

    private static Handler createHandler(Server server, ProxyRequestHandler proxyHandler, String healthEndpoint,
                                         String readinessEndpoint,
                                         AtomicReference<LifecycleState> lifecycleState) {
        ContextHandler context = new ContextHandler("/");
        WebSocketUpgradeHandler webSocketHandler = WebSocketUpgradeHandler.from(server, context, container -> {
            configureContainer(container);
            proxyHandler.setWebsocketContainer(container);
        });
        webSocketHandler.setHandler(new Handler.Abstract() {
            @Override
            public boolean handle(Request request, Response response,
                                  Callback callback) throws Exception {
                return proxyHandler.handle(request, response, callback);
            }
        });
        context.setHandler(new Handler.Wrapper(webSocketHandler) {
            @Override
            public boolean handle(Request request, Response response,
                                  Callback callback) throws Exception {
                if (healthEndpoint.equals(Request.getPathInContext(request))) {
                    writeStatus(response, callback, HttpStatus.OK_200, HEALTH_PAYLOAD, HEALTH_PAYLOAD_LENGTH);
                    return true;
                }
                if (readinessEndpoint.equals(Request.getPathInContext(request))) {
                    boolean ready = lifecycleState.get() == LifecycleState.READY;
                    writeReadiness(response, callback, ready);
                    return true;
                }
                return super.handle(request, response, callback);
            }
        });
        return context;
    }

    static void writeReadiness(Response response, Callback callback, boolean ready) {
        writeStatus(response, callback, ready ? HttpStatus.OK_200 : HttpStatus.SERVICE_UNAVAILABLE_503,
                    ready ? READY_PAYLOAD : NOT_READY_PAYLOAD, ready ? READY_PAYLOAD_LENGTH : NOT_READY_PAYLOAD_LENGTH);
    }

    private static void writeStatus(Response response, Callback callback, int status,
                                    byte[] payload, String payloadLength) {
        response.setStatus(status);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain");
        response.getHeaders().put(HttpHeader.CONTENT_LENGTH, payloadLength);
        response.write(true, ByteBuffer.wrap(payload), callback);
    }

    private static void configureContainer(ServerWebSocketContainer container) {
        container.setIdleTimeout(getConfiguredWebsocketIdleTimeout());
        container.setMaxBinaryMessageSize(UNLIMITED_WEBSOCKET_SIZE);
        container.setMaxTextMessageSize(UNLIMITED_WEBSOCKET_SIZE);
        container.setMaxFrameSize(UNLIMITED_WEBSOCKET_SIZE);
    }

    private static Client createClient(ProxyServerConfig config) {
        WebSocketClient.ClientConfig.ClientConfigBuilder builder = WebSocketClient.ClientConfig.builder()
                .name(config.applicationName())
                .runtimeBaseUrl(config.runtimeBaseUrl())
                .disableMetrics(!config.metricsEnabled())
                .namespace(config.namespace());
        Optional.ofNullable(config.supportedCompressionAlgorithms()).ifPresent(builder::supportedCompressionAlgorithms);
        return WebSocketClient.newInstance(builder.build());
    }

    static Optional<List<CompressionAlgorithm>> getConfiguredCompressionAlgorithms() {
        String algorithms = getProperty("fluxzero.proxy.compression-algorithms", null, COMPRESSION_ALGORITHMS_PROPERTY);
        if (algorithms == null || algorithms.isBlank()) {
            return Optional.empty();
        }
        List<CompressionAlgorithm> parsedAlgorithms = Arrays.stream(algorithms.split(","))
                .map(String::strip)
                .filter(value -> !value.isBlank())
                .map(CompressionAlgorithm::valueOf)
                .distinct()
                .toList();
        if (parsedAlgorithms.isEmpty()) {
            throw new IllegalArgumentException(COMPRESSION_ALGORITHMS_PROPERTY + " must not be empty when configured");
        }
        return Optional.of(parsedAlgorithms);
    }

    private static Duration configuredDrainDelay() {
        long millis = getLongProperty("fluxzero.proxy.drain-delay-millis", DEFAULT_DRAIN_DELAY_MILLIS,
                DRAIN_DELAY_MILLIS_PROPERTY);
        if (millis < 0L) {
            throw new IllegalArgumentException(DRAIN_DELAY_MILLIS_PROPERTY + " must be >= 0");
        }
        return Duration.ofMillis(millis);
    }

    private static Duration configuredShutdownTimeout() {
        long millis = getLongProperty("fluxzero.proxy.shutdown-timeout-millis", DEFAULT_SHUTDOWN_TIMEOUT_MILLIS,
                SHUTDOWN_TIMEOUT_MILLIS_PROPERTY);
        if (millis < 1L) {
            throw new IllegalArgumentException(SHUTDOWN_TIMEOUT_MILLIS_PROPERTY + " must be >= 1");
        }
        return Duration.ofMillis(millis);
    }

    private static Registration idempotent(Runnable task) {
        AtomicBoolean invoked = new AtomicBoolean();
        return () -> {
            if (invoked.compareAndSet(false, true)) {
                task.run();
            }
        };
    }

    private final ProxyRequestHandler proxyHandler;
    private final Server server;
    @Getter
    private final int port;
    private final Registration shutdownRegistration;
    private final Runnable forceShutdown;
    private final Registration ownedClientShutdown;
    private final boolean gracefulShutdown;
    private final AtomicReference<LifecycleState> lifecycleState;
    private final Duration drainDelay;
    private final Duration shutdownTimeout;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Thread readinessThread;

    protected ProxyServer(ProxyRequestHandler proxyHandler, Server server, int port,
                          Registration shutdownRegistration, Runnable forceShutdown,
                          Registration ownedClientShutdown, boolean gracefulShutdown,
                          AtomicReference<LifecycleState> lifecycleState,
                          Duration drainDelay, Duration shutdownTimeout) {
        this.proxyHandler = proxyHandler;
        this.server = server;
        this.port = port;
        this.shutdownRegistration = shutdownRegistration;
        this.forceShutdown = forceShutdown;
        this.ownedClientShutdown = ownedClientShutdown;
        this.gracefulShutdown = gracefulShutdown;
        this.lifecycleState = lifecycleState;
        this.drainDelay = drainDelay;
        this.shutdownTimeout = shutdownTimeout;
    }

    long getIdleTimeoutMillis() {
        return server.getConnectors().length == 0 ? -1L : connectorIdleTimeout();
    }

    long getWebsocketIdleTimeoutMillis() {
        return proxyHandler.getWebsocketIdleTimeoutMillis();
    }

    int getMaxThreads() {
        return ((QueuedThreadPool) server.getThreadPool()).getMaxThreads();
    }

    int getMinThreads() {
        return ((QueuedThreadPool) server.getThreadPool()).getMinThreads();
    }

    boolean isUsingVirtualThreads() {
        return VirtualThreads.isUseVirtualThreads(server.getThreadPool());
    }

    /**
     * Returns whether the proxy has reached runtime readiness and is not draining.
     */
    public boolean isReady() {
        return lifecycleState.get() == LifecycleState.READY;
    }

    private long connectorIdleTimeout() {
        return ((ServerConnector) server.getConnectors()[0]).getIdleTimeout();
    }

    @Override
    public void cancel() {
        if (cancelled.compareAndSet(false, true)) {
            lifecycleState.set(LifecycleState.DRAINING);
            Thread thread = readinessThread;
            if (thread != null) {
                thread.interrupt();
            }
            long deadline = System.nanoTime() + shutdownTimeout.toNanos();
            CompletableFuture<Void> backendShutdown = stopBackend(shutdownRegistration);
            try {
                awaitDrainDelay(deadline);
                server.setStopTimeout(gracefulShutdown
                                              ? Math.min(GRACEFUL_STOP_TIMEOUT_MILLIS, remainingMillis(deadline))
                                              : IMMEDIATE_STOP_TIMEOUT_MILLIS);
                server.stop();
            } catch (Exception e) {
                log.warn("Failed to stop Fluxzero proxy server", e);
            } finally {
                try {
                    awaitBackendShutdown(backendShutdown, deadline);
                } finally {
                    try {
                        proxyHandler.close(gracefulShutdown);
                    } catch (RuntimeException e) {
                        log.warn("Failed to close Fluxzero proxy request handling", e);
                    } finally {
                        try {
                            ownedClientShutdown.cancel();
                        } finally {
                            lifecycleState.set(LifecycleState.STOPPED);
                        }
                    }
                }
            }
        }
    }

    private void probeRuntimeReadiness(Client client) {
        readinessThread = Thread.ofVirtual().name("fluxzero-proxy-readiness").start(() -> {
            while (lifecycleState.get() == LifecycleState.STARTING) {
                try {
                    client.getTrackingClient(io.fluxzero.common.MessageType.WEBREQUEST)
                            .getPosition(ForwardProxyConsumer.defaultSettings.getConsumer());
                    lifecycleState.compareAndSet(LifecycleState.STARTING, LifecycleState.READY);
                    return;
                } catch (Throwable e) {
                    if (lifecycleState.get() != LifecycleState.STARTING || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
    }

    private void awaitDrainDelay(long deadline) {
        long delayNanos = Math.min(drainDelay.toNanos(), Math.max(0L, deadline - System.nanoTime()));
        if (delayNanos <= 0L) {
            return;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(delayNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static CompletableFuture<Void> stopBackend(Registration registration) {
        return CompletableFuture.runAsync(registration::cancel,
                task -> Thread.ofVirtual().name("fluxzero-proxy-backend-shutdown").start(task));
    }

    private void awaitBackendShutdown(CompletableFuture<Void> backendShutdown, long deadline) {
        try {
            backendShutdown.get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            return;
        } catch (TimeoutException e) {
            log.warn("Graceful proxy shutdown timed out after {}. Forcing remaining outbound requests to stop",
                     shutdownTimeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.warn("Proxy backend failed during shutdown", e.getCause());
            return;
        }
        forceShutdown.run();
        awaitForcedShutdown(backendShutdown);
    }

    // Give the handoff the same bounded opportunity to finish on interrupt and on startup rollback.
    // The limit must also hold if the shared CompletableFuture timer is busy running another callback.
    static void awaitForcedShutdown(CompletableFuture<Void> backendShutdown) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        boolean interrupted = Thread.interrupted();
        try {
            for (;;) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new TimeoutException();
                }
                try {
                    backendShutdown.get(remaining, TimeUnit.NANOSECONDS);
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } catch (ExecutionException | TimeoutException | CancellationException e) {
            log.warn("Proxy backend did not stop after forced shutdown", e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private long remainingMillis(long deadline) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    private enum LifecycleState {
        STARTING, READY, DRAINING, STOPPED
    }
}
