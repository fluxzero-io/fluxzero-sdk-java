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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.fluxzero.common.Backlog;
import io.fluxzero.common.Guarantee;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.Registration;
import io.fluxzero.common.RetryConfiguration;
import io.fluxzero.common.RetryStatus;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.TimingUtils;
import io.fluxzero.common.api.Command;
import io.fluxzero.common.api.ErrorResult;
import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.RequestBatch;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.common.websocket.WebSocketTransportCodec;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.SdkVersion;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient.ClientConfig;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.event.Level;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static com.fasterxml.jackson.databind.DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE;
import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static io.fluxzero.common.Guarantee.NONE;
import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.MessageType.METRICS;
import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.common.TimingUtils.retryOnFailure;
import static io.fluxzero.sdk.Fluxzero.currentCorrelationData;
import static io.fluxzero.sdk.Fluxzero.publishMetrics;
import static io.fluxzero.sdk.common.ClientUtils.ignoreMarker;
import static io.fluxzero.sdk.common.Message.asMessage;
import static io.fluxzero.sdk.publishing.AdhocDispatchInterceptor.getAdhocInterceptor;
import static java.lang.System.currentTimeMillis;
import static java.lang.Thread.currentThread;
import static java.lang.Thread.sleep;
import static java.util.Optional.ofNullable;

/**
 * Abstract base class for all WebSocket-based clients in the Fluxzero Java client.
 * <p>
 * This class provides robust connection management, message dispatching, result handling, batching, metrics publishing,
 * and ping-based health checking. It underpins core components such as {@code WebsocketGatewayClient}, providing the
 * shared infrastructure needed for durable, resilient WebSocket communication with the Fluxzero Runtime.
 *
 * <h2>Core Responsibilities</h2>
 * <ul>
 *   <li>Establishing and maintaining WebSocket connections with automatic reconnection support</li>
 *   <li>Managing message sending and batching via {@link Request} and {@link RequestBatch}</li>
 *   <li>Receiving and processing incoming {@link RequestResult} and {@link ResultBatch} messages</li>
 *   <li>Supporting command guarantees (e.g., SENT, STORED) with retries and backpressure handling</li>
 *   <li>Sending periodic ping frames to detect connection drops</li>
 *   <li>Integrating with the Fluxzero metrics infrastructure for custom performance telemetry</li>
 * </ul>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li><b>Session Pooling:</b> Maintains multiple concurrent sessions to handle high-throughput scenarios</li>
 *   <li><b>Request Backlogs:</b> Each session has a backlog to buffer and batch outgoing requests</li>
 *   <li><b>Ping Scheduling:</b> Scheduled tasks detect broken sessions using WebSocket pings</li>
 *   <li><b>Auto Retry:</b> Failed requests are retried if the session is closed unexpectedly; reconnect attempts can
 *   use versioned capped backoff with jitter</li>
 *   <li><b>Async Result Handling:</b> Responses are handled on a separate thread pool to avoid blocking I/O</li>
 *   <li><b>Metrics Publishing:</b> Optional emission of message-related metrics based on configuration</li>
 * </ul>
 *
 * @see WebsocketGatewayClient
 * @see Command
 * @see WebSocketRequest
 * @see SessionPool
 * @see Request
 * @see RequestResult
 * @see ResultBatch
 */
@Slf4j(topic = "io.fluxzero.sdk.websocket")
public abstract class AbstractWebsocketClient implements WebsocketEndpoint, AutoCloseable {
    private static final CompletionStage<Void> COMPLETED_RUNTIME_MESSAGE = CompletableFuture.completedFuture(null);
    private static final RuntimeIngressController.MessageDispatch COMPLETED_RUNTIME_DISPATCH =
            RuntimeIngressController.MessageDispatch.admitted(COMPLETED_RUNTIME_MESSAGE);
    static final String TRANSPORT_METRICS_ENABLED_PROPERTY =
            "fluxzero.websocket.transportMetrics.enabled";
    static final String RECONNECT_BACKOFF_ENABLED_PROPERTY =
            "fluxzero.websocket.reconnectBackoff.enabled";
    static final LocalDate RECONNECT_BACKOFF_DEFAULTS_VERSION = LocalDate.of(2026, 9, 9);
    private static final Duration CLOSE_HANDSHAKE_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration MAX_RECONNECT_DELAY = Duration.ofSeconds(16);
    private static final Duration TRANSPORT_METRIC_PUBLICATION_TIMEOUT = Duration.ofSeconds(1);
    protected static final Duration CONNECTION_TIMEOUT_FAILSAFE_GRACE = Duration.ofSeconds(5);
    protected static final int CONNECTION_RETRY_LOG_INTERVAL = 10;
    protected static final String CLIENT_HANDSHAKE_CONFIGURATOR_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".clientHandshakeConfigurator";
    protected static final String CLIENT_SESSION_ID_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".clientSessionId";
    protected static final String RUNTIME_SESSION_ID_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".runtimeSessionId";
    protected static final String NEGOTIATED_SESSION_ID_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".negotiatedSessionId";
    protected static final String RUNTIME_VERSION_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".runtimeVersion";
    protected static final String SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".selectedCompressionAlgorithm";
    protected static final String SELECTED_TRANSPORT_FORMAT_USER_PROPERTY =
            AbstractWebsocketClient.class.getName() + ".selectedTransportFormat";
    static final String REPLAYED_RESPONSE_METADATA_KEY = WebsocketResultDiagnostics.REPLAYED_RESPONSE_METADATA_KEY;
    static final String RESULT_DIAGNOSTICS_PROPERTY = WebsocketResultDiagnostics.MODE_PROPERTY;
    static final String RESULT_TIMING_METRICS_ENABLED_PROPERTY =
            WebsocketResultDiagnostics.LEGACY_TIMING_ENABLED_PROPERTY;

    public static WebsocketConnector defaultWebsocketConnector = new JdkWebsocketConnector();
    public static ObjectMapper defaultObjectMapper = JsonMapper.builder().disable(FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            .findAndAddModules().disable(WRITE_DATES_AS_TIMESTAMPS).build();

    /**
     * Returns the shared {@code io.fluxzero.sdk.websocket} logger. Concrete client, message type and
     * topic context are included in log arguments rather than the logger name.
     */
    public Logger log() {
        return log;
    }

    /** Context rendered as an argument, keeping the log template independent of the concrete client. */
    protected String logContext() {
        return getClass().getSimpleName();
    }

    /** Logs with this client's context while preserving placeholders and a trailing exception. */
    protected void log(Level level, String template, Object... arguments) {
        log(level, (Marker) null, template, arguments);
    }

    /** Logs with the original marker, including markers that suppress console error publication. */
    protected void log(Level level, Marker marker, String template, Object... arguments) {
        // Let the backend decide using the complete marker, template and arguments. An enabled check
        // here would hide those values from filters that accept events below the configured level.
        Object[] contextualArguments = new Object[arguments.length + 1];
        contextualArguments[0] = logContext();
        System.arraycopy(arguments, 0, contextualArguments, 1, arguments.length);
        String contextualTemplate = "[{}] " + template;
        switch (level) {
            case TRACE -> log.trace(marker, contextualTemplate, contextualArguments);
            case DEBUG -> log.debug(marker, contextualTemplate, contextualArguments);
            case INFO -> log.info(marker, contextualTemplate, contextualArguments);
            case WARN -> log.warn(marker, contextualTemplate, contextualArguments);
            case ERROR -> log.error(marker, contextualTemplate, contextualArguments);
        }
    }

    private final SessionPool sessionPool;
    private final WebSocketClient client;
    private final ClientConfig clientConfig;
    private final ObjectMapper objectMapper;
    private final Map<Long, WebSocketRequest> requests = new ConcurrentHashMap<>();
    private final Map<String, Backlog<Request>> sessionBacklogs = new ConcurrentHashMap<>();
    private final Map<WebSocketTransportFormat, WebSocketTransportCodec> transportCodecs = new ConcurrentHashMap<>();
    private final TaskScheduler pingScheduler;
    private final Map<String, PingRegistration> pingDeadlines = new ConcurrentHashMap<>();
    private final Set<String> runtimeIngressBackpressured = ConcurrentHashMap.newKeySet();
    private final Set<String> runtimeIngressBackpressureReported = ConcurrentHashMap.newKeySet();
    private final Map<String, RuntimeIngressLiveness> runtimeIngressLiveness = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutorService resultExecutor;
    private final RuntimeResultDispatcher runtimeResultDispatcher;
    private final ExecutorService reconnectExecutor;
    private final ExecutorService transportMetricExecutor;
    private final AtomicBoolean transportMetricPublicationInFlight = new AtomicBoolean();
    private final AtomicReference<Thread> transportMetricPublicationThread = new AtomicReference<>();
    private final Semaphore inFlightWebSocketBytes;
    private final boolean allowMetrics;
    private final boolean transportMetricsEnabled;
    private final boolean reconnectBackoffEnabled;
    private final boolean monitorRuntimeIngressProgress;
    private final WebsocketResultDiagnostics resultDiagnostics;
    private final SdkRuntimeWebsocketEndpoint sdkRuntimeEndpoint = new SdkRuntimeWebsocketEndpoint(this);
    private final ThreadLocal<RuntimeMessageDispatchCapture> runtimeMessageDispatch = new ThreadLocal<>();

    @Getter(value = AccessLevel.PROTECTED, lazy = true)
    private final Serializer fallbackSerializer = new JacksonSerializer();

    /**
     * Creates a WebSocket client using the given endpoint URI, client implementation, and a flag to allow metrics. Uses
     * a default WebSocket container, default object mapper, and a single WebSocket session.
     *
     * @param endpointUri  the URI of the WebSocket endpoint to connect to
     * @param client       the client implementation that provides configuration and gateway access
     * @param allowMetrics whether metrics should be published for each request
     */
    public AbstractWebsocketClient(URI endpointUri, WebSocketClient client, boolean allowMetrics) {
        this(endpointUri, client, allowMetrics, 1);
    }

    /**
     * Creates a WebSocket client with multiple parallel sessions using default settings. This constructor allows you to
     * specify the number of WebSocket sessions to use, which is useful for increasing throughput and isolating message
     * streams.
     *
     * @param endpointUri      the URI of the WebSocket endpoint to connect to
     * @param client           the client implementation that provides configuration and gateway access
     * @param allowMetrics     whether metrics should be published for each request
     * @param numberOfSessions the number of WebSocket sessions to maintain concurrently
     */
    public AbstractWebsocketClient(URI endpointUri, WebSocketClient client, boolean allowMetrics,
                                   int numberOfSessions) {
        this(defaultWebsocketConnector, endpointUri, client, allowMetrics, Duration.ofSeconds(1),
             defaultObjectMapper, numberOfSessions);
    }

    /**
     * Constructs a WebSocket client with fine-grained control over connection setup. This constructor allows you to
     * specify a custom container, reconnect delay, object mapper, and session count. It is primarily used for advanced
     * configuration or test scenarios.
     *
     * @param connector        the WebSocket connector to use for establishing connections
     * @param endpointUri      the WebSocket server endpoint
     * @param client           the client providing config and access to the Fluxzero Runtime
     * @param allowMetrics     flag to enable or disable automatic metrics publishing
     * @param reconnectDelay   the fixed compatibility delay and initial ceiling for versioned reconnect backoff
     * @param objectMapper     the Jackson object mapper for (de)serializing requests and responses
     * @param numberOfSessions the number of WebSocket sessions to establish in parallel
     */
    public AbstractWebsocketClient(WebsocketConnector connector, URI endpointUri, WebSocketClient client,
                                   boolean allowMetrics, Duration reconnectDelay, ObjectMapper objectMapper,
                                   int numberOfSessions) {
        this(connector, endpointUri, client, allowMetrics, reconnectDelay, objectMapper, numberOfSessions,
             DefaultPropertySource.getInstance(), AbstractWebsocketClient::createPingScheduler);
    }

    AbstractWebsocketClient(WebsocketConnector connector, URI endpointUri, WebSocketClient client,
                            boolean allowMetrics, Duration reconnectDelay, ObjectMapper objectMapper,
                            int numberOfSessions, PropertySource propertySource,
                            PingSchedulerFactory pingSchedulerFactory) {
        this.client = client;
        this.clientConfig = client.getClientConfig();
        this.objectMapper = objectMapper;
        this.allowMetrics = allowMetrics;
        this.resultDiagnostics = WebsocketResultDiagnostics.from(propertySource);
        this.transportMetricsEnabled = allowMetrics && !clientConfig.isDisableMetrics()
                                       && transportMetricsEnabled(propertySource);
        this.reconnectBackoffEnabled = reconnectBackoffEnabled(propertySource);
        this.monitorRuntimeIngressProgress = transportMetricsEnabled
                                             || !clientConfig.getRuntimeIngressStallCloseTimeout().isZero();
        this.inFlightWebSocketBytes = new Semaphore(Math.max(1, clientConfig.getMaxInFlightWebSocketBytes()));
        this.pingScheduler = pingSchedulerFactory.create(this, numberOfSessions);
        this.resultExecutor = newWorkerPool(
                this + "-onMessage", clientConfig.getMaxConcurrentRuntimeResultCompletions());
        this.runtimeResultDispatcher = new RuntimeResultDispatcher(
                resultExecutor, clientConfig.getMaxConcurrentRuntimeResultCompletions());
        this.reconnectExecutor = newWorkerPool(this + "-reconnect", Math.max(1, numberOfSessions));
        this.transportMetricExecutor = transportMetricsEnabled ? newTransportMetricExecutor(this) : null;
        this.sessionPool = new SessionPool(numberOfSessions, previousSession -> retryOnFailure(
                () -> connectToServer(connector, endpointUri, previousSession),
                createConnectionRetryConfiguration(endpointUri, reconnectDelay)));
    }

    private static TaskScheduler createPingScheduler(AbstractWebsocketClient client, int numberOfSessions) {
        return new InMemoryTaskScheduler(client + "-pingScheduler",
                                         ObjectUtils.newWorkerPool(client + "-ping",
                                                                   Math.max(1, numberOfSessions)));
    }

    private static ExecutorService newTransportMetricExecutor(AbstractWebsocketClient client) {
        String threadName = client + "-transportMetric";
        return ObjectUtils.supportsVirtualThreadWorkers()
                ? Executors.newThreadPerTaskExecutor(ObjectUtils.newVirtualThreadFactory(threadName))
                : Executors.newSingleThreadExecutor(
                        Thread.ofPlatform().daemon(true).name(threadName, 0L).factory());
    }

    protected RetryConfiguration createConnectionRetryConfiguration(URI endpointUri, Duration reconnectDelay) {
        var builder = RetryConfiguration.builder()
                .delay(reconnectDelay)
                .errorTest(e -> {
                    if (e instanceof Error) {
                        log(Level.ERROR, "Error while connecting to endpoint {}", endpointUri, e);
                    }
                    return !closed.get();
                })
                .successLogger(status -> logSuccessfulReconnect(endpointUri, status))
                .exceptionLogger(status -> logConnectionRetryStatus(endpointUri, status));
        if (reconnectBackoffEnabled) {
            Function<RetryStatus, Duration> backoff = RetryConfiguration.exponentialBackoff(
                    reconnectDelay, reconnectDelay.compareTo(MAX_RECONNECT_DELAY) < 0
                            ? MAX_RECONNECT_DELAY : reconnectDelay);
            builder.delayFunction(status -> equalJitter(backoff.apply(status), nextReconnectJitter()));
        }
        return builder.build();
    }

    /**
     * Supplies the random fraction used to spread reconnect attempts within the current equal-jitter window.
     */
    protected double nextReconnectJitter() {
        return ThreadLocalRandom.current().nextDouble();
    }

    static Duration equalJitter(Duration upperBound, double jitterFraction) {
        if (jitterFraction < 0 || jitterFraction >= 1) {
            throw new IllegalArgumentException("Reconnect jitter fraction must be at least 0 and less than 1");
        }
        Duration lowerBound = upperBound.dividedBy(2);
        long jitterNanos = (long) (upperBound.minus(lowerBound).toNanos() * jitterFraction);
        return lowerBound.plusNanos(jitterNanos);
    }

    protected void logSuccessfulReconnect(URI endpointUri, RetryStatus status) {
        log(Level.INFO, "Successfully reconnected to endpoint {} after {} {}",
                   endpointUri, status.getNumberOfTimesRetried(),
                   status.getNumberOfTimesRetried() == 1 ? "retry" : "retries");
    }

    protected void logConnectionRetryStatus(URI endpointUri, RetryStatus status) {
        int retryCount = status.getNumberOfTimesRetried();
        if (retryCount == 0) {
            log(Level.WARN, "Failed to connect to {}. Reason: {}. Retrying {}",
                endpointUri, status.getException().getMessage(), reconnectBackoffEnabled
                        ? "with capped exponential backoff and jitter..."
                        : "every " + status.getRetryConfiguration().getDelay().toMillis() + " ms...");
        } else if (retryCount > 0 && retryCount % CONNECTION_RETRY_LOG_INTERVAL == 0) {
            log(Level.WARN, "Still trying to connect to endpoint {} after {} retries. Last error: {}.",
                       endpointUri, retryCount, status.getException().getMessage());
        }
    }

    protected WebsocketSession connectToServer(WebsocketConnector connector, URI endpointUri) throws Exception {
        return connectToServer(connector, endpointUri, null);
    }

    protected WebsocketSession connectToServer(WebsocketConnector connector, URI endpointUri,
                                               WebsocketSession previousSession) throws Exception {
        String replacedSessionId = null;
        if (previousSession != null) {
            try {
                replacedSessionId = getNegotiatedSessionId(previousSession);
            } catch (RuntimeException e) {
                log(Level.DEBUG, "Could not determine the replaced websocket session id", e);
            }
        }
        ConnectionSetup connectionSetup = createConnectionSetup(
                clientConfig, replacedSessionId, transportMetricsEnabled);
        return TimingUtils.callAndWait(
                () -> connector.connect(sdkRuntimeEndpoint, connectionSetup.options(), endpointUri),
                clientConfig.getConnectionTimeout().plus(getConnectionTimeoutFailsafeGrace()));
    }

    protected Duration getConnectionTimeoutFailsafeGrace() {
        return CONNECTION_TIMEOUT_FAILSAFE_GRACE;
    }

    @Override
    public void onOpen(WebsocketSession session) {
        Optional.ofNullable(session.getUserProperties().get(CLIENT_HANDSHAKE_CONFIGURATOR_USER_PROPERTY))
                .filter(ClientHandshakeConfigurator.class::isInstance)
                .map(ClientHandshakeConfigurator.class::cast)
                .ifPresent(configurator -> {
                    configurator.afterResponse(session.getHandshakeResponseHeaders());
                    session.getUserProperties().put(CLIENT_SESSION_ID_USER_PROPERTY,
                                                    configurator.getClientSessionId());
                    session.getUserProperties().put(RUNTIME_SESSION_ID_USER_PROPERTY,
                                                    ofNullable(configurator.getRuntimeSessionId()).orElse("?"));
                    session.getUserProperties().put(NEGOTIATED_SESSION_ID_USER_PROPERTY,
                                                    negotiatedSessionId(
                                                            configurator.getClientSessionId(),
                                                            ofNullable(configurator.getRuntimeSessionId()).orElse("?")));
                    ofNullable(configurator.getRuntimeVersion()).ifPresent(
                            runtimeVersion -> session.getUserProperties().put(RUNTIME_VERSION_USER_PROPERTY,
                                                                              runtimeVersion));
                    session.getUserProperties().put(
                            SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY,
                            ofNullable(configurator.getSelectedCompressionAlgorithm())
                                    .orElseGet(() -> ServiceUrlBuilder.legacyCompressionHint(clientConfig)));
                    session.getUserProperties().put(
                            SELECTED_TRANSPORT_FORMAT_USER_PROPERTY,
                            ofNullable(configurator.getSelectedTransportFormat())
                                    .orElse(WebSocketTransportFormat.JSON));
                });
        log(Level.INFO, "Session {} is connected to endpoint {} (runtime version: {}, transport: {}, compression: {})",
                   getNegotiatedSessionId(session), session.getRequestURI(),
                   getRuntimeVersion(session).orElse("unknown"), getTransportFormat(session),
                   getCompressionAlgorithm(session));
        schedulePing(session);
    }

    protected <R extends RequestResult> CompletableFuture<R> send(Request request) {
        CompletableFuture<R> result = sendRequest(request);
        return request instanceof Command ? AsyncCompletionScope.register(result) : result;
    }

    private <R extends RequestResult> CompletableFuture<R> sendRequest(Request request) {
        if (request instanceof Command command && command.getGuarantee() == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("Guarantee.DEFAULT must be resolved before constructing a transport command");
        }
        return new WebSocketRequest(request, currentCorrelationData(),
                                    getAdhocInterceptor(METRICS).orElse(null),
                                    Fluxzero.getOptionally().orElse(null)).send();
    }

    @SuppressWarnings("unchecked")
    @SneakyThrows
    protected <R extends RequestResult> R sendAndWait(Request request) {
        return (R) send(request).get();
    }

    /** Resolves DEFAULT from this client's immutable configuration before constructing a transport command. */
    protected Guarantee resolveGuarantee(Guarantee guarantee) {
        return resolveGuarantee(guarantee, Guarantee.NONE);
    }

    /** Resolves DEFAULT while retaining a stronger legacy operation default unless explicitly overridden. */
    protected Guarantee resolveGuarantee(Guarantee guarantee, Guarantee compatibilityDefault) {
        return guarantee == Guarantee.DEFAULT ? clientConfig.getDefaultGuarantee(compatibilityDefault) : guarantee;
    }

    protected CompletableFuture<Void> sendCommand(Command command) {
        return AsyncCompletionScope.register(switch (command.getGuarantee()) {
            case NONE -> {
                sendAndForget(command);
                yield CompletableFuture.completedFuture(null);
            }
            case SENT -> sendAndForget(command);
            case DEFAULT -> throw new IllegalArgumentException(
                    "Guarantee.DEFAULT must be resolved before constructing a transport command");
            default -> sendRequest(command).thenApply(r -> null);
        });
    }

    @SneakyThrows
    private CompletableFuture<Void> sendAndForget(Command object) {
        return send(object, Fluxzero.currentCorrelationData(), sessionPool.get(object.routingKey()));
    }

    @SneakyThrows
    private CompletableFuture<Void> send(Request request, Map<String, String> correlationData,
                                         WebsocketSession session) {
        String sessionId = getNegotiatedSessionId(session);
        try {
            return sessionBacklogs.computeIfAbsent(
                    sessionId, id -> Backlog.forOrderedAsyncConsumer(
                            batch -> sendBatchAsync(batch, session))).add(request);
        } finally {
            tryPublishMetrics(request, metricsMetadata().with(correlationData)
                    .with("sessionId", sessionId).with("requestId", request.getRequestId()));
        }
    }

    @SneakyThrows
    private void sendBatch(List<Request> requests, WebsocketSession session) {
        sendBatchAsync(requests, session).join();
    }

    private CompletableFuture<Void> sendBatchAsync(List<Request> requests, WebsocketSession session) {
        JsonType object = requests.size() == 1 ? requests.getFirst() : new RequestBatch<>(requests);
        try {
            byte[] bytes = getCompressionAlgorithm(session).compress(transportCodec(session).encode(object));
            if (session.isOpen()) {
                return sendEncodedBatch(session, object, bytes);
            } else if (!closed.get()) {
                abort(session, "Channel closed ahead of sending");
            }
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                currentThread().interrupt();
            }
            return handleSendFailure(object, session, e);
        }
    }

    private CompletableFuture<Void> sendEncodedBatch(WebsocketSession session, JsonType object, byte[] bytes)
            throws InterruptedException {
        int permits = acquireInFlightWebSocketBytes(bytes.length);
        CompletableFuture<Void> sendFuture;
        try {
            sendFuture = session.sendBinaryAsync(ByteBuffer.wrap(bytes), clientConfig.getMaxWebSocketFragmentBytes());
            if (sendFuture == null) {
                session.sendBinary(ByteBuffer.wrap(bytes));
                sendFuture = CompletableFuture.completedFuture(null);
            }
            sendFuture = withSendTimeout(sendFuture);
        } catch (Throwable e) {
            inFlightWebSocketBytes.release(permits);
            return handleTransportSendFailure(object, session, e);
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        sendFuture.whenComplete((ignored, error) -> {
            inFlightWebSocketBytes.release(permits);
            if (error == null) {
                result.complete(null);
                return;
            }
            handleTransportSendFailure(object, session, unwrapCompletionException(error))
                    .whenComplete((v, failure) -> {
                        if (failure == null) {
                            result.complete(null);
                        } else {
                            result.completeExceptionally(failure);
                        }
                    });
        });
        return result;
    }

    private CompletableFuture<Void> withSendTimeout(CompletableFuture<Void> sendFuture) {
        Duration timeout = clientConfig.getWebSocketSendTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return sendFuture;
        }
        return sendFuture.orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    private int acquireInFlightWebSocketBytes(int byteCount) throws InterruptedException {
        int permits = Math.max(1, Math.min(byteCount, clientConfig.getMaxInFlightWebSocketBytes()));
        inFlightWebSocketBytes.acquire(permits);
        return permits;
    }

    private CompletableFuture<Void> handleSendFailure(JsonType object, WebsocketSession session, Throwable error) {
        Throwable e = unwrapCompletionException(error);
        boolean closedChannel = isClosedChannel(e);
        if (closed.get() && closedChannel) {
            return CompletableFuture.completedFuture(null);
        }
        log(Level.ERROR, ignoreMarker, "Failed to send request {} (session {})",
                    object, getNegotiatedSessionId(session), e);
        if (closedChannel) {
            abort(session, "Channel closed while sending");
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.failedFuture(e);
    }

    private CompletableFuture<Void> handleTransportSendFailure(JsonType object, WebsocketSession session,
                                                               Throwable error) {
        Throwable e = unwrapCompletionException(error);
        boolean transportSendFailure = isTransportSendFailure(e);
        if (closed.get() && transportSendFailure) {
            return CompletableFuture.completedFuture(null);
        }
        log(Level.ERROR, ignoreMarker, "Failed to send request {} (session {})",
                    object, getNegotiatedSessionId(session), e);
        if (transportSendFailure) {
            abort(session, "Websocket send failed: " + sendFailureReason(e));
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.failedFuture(e);
    }

    private boolean isClosedChannel(Throwable e) {
        return e instanceof ClosedChannelException
               || ofNullable(e.getMessage()).map(m -> m.contains("Channel is closed")).orElse(false);
    }

    private boolean isTransportSendFailure(Throwable e) {
        return isClosedChannel(e)
               || e instanceof IOException
               || e instanceof TimeoutException
               || ofNullable(e.getMessage()).map(m -> m.contains("No buffer space available")
                       || m.contains("Broken pipe")
                       || m.contains("Connection reset")).orElse(false);
    }

    private String sendFailureReason(Throwable e) {
        return ofNullable(e.getMessage()).filter(m -> !m.isBlank()).orElse(e.getClass().getSimpleName());
    }

    private Throwable unwrapCompletionException(Throwable e) {
        return e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
    }

    @Override
    public void onMessage(byte[] bytes, WebsocketSession session) {
        handleMessage(bytes, session, null);
    }

    @Override
    public void onMessage(byte[] bytes, WebsocketSession session, ReceiveTiming receiveTiming) {
        handleMessage(bytes, session, receiveTiming);
    }

    @Override
    public boolean captureReceiveTiming() {
        return resultDiagnostics.captureReceiveTiming();
    }

    protected void handleMessage(byte[] bytes, WebsocketSession session, ReceiveTiming receiveTiming) {
        WebsocketResultDiagnostics.FrameTiming frameTiming =
                resultDiagnostics.frameTiming(
                        receiveTiming, resultDiagnostics.captureReceiveTiming()
                                ? sdkRuntimeEndpoint.currentDispatchTiming() : null);
        long decodeStartedNanos = resultDiagnostics.monotonicTimestamp();
        JsonType value;
        try {
            value = transportCodec(session).decode(getCompressionAlgorithm(session).decompress(bytes));
        } catch (Exception e) {
            log(Level.ERROR, "Could not parse input. Expected a {} websocket message.",
                        getTransportFormat(session), e);
            RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
            if (dispatchCapture != null && dispatchCapture.active) {
                dispatchCapture.dispatch = RuntimeIngressController.MessageDispatch.failed(e);
            }
            return;
        }
        long decodedTimestamp = resultDiagnostics.timestamp();
        long decodeDuration = decodeStartedNanos == 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(
                Math.max(0L, resultDiagnostics.monotonicTimestamp() - decodeStartedNanos));
        String sessionId = getNegotiatedSessionId(session);
        RuntimeIngressController.MessageDispatch submission;
        if (value instanceof ResultBatch batch) {
            String batchId = Fluxzero.generateId();
            long callbackQueuedTimestamp = resultDiagnostics.timestamp();
            List<RequestResult> results = batch.getResults();
            if (results.size() == 1) {
                RequestResult result = results.getFirst();
                submission = submitRuntimeResult(sessionId, () -> handleResult(
                        result, batchId, sessionId,
                        resultDiagnostics.resultTiming(
                                frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp,
                                resultDiagnostics.timestamp())));
            } else {
                submission = runtimeResultDispatcher.submitStaged(sessionId, results, result -> handleResult(
                        result, batchId, sessionId,
                        resultDiagnostics.resultTiming(
                                frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp,
                                resultDiagnostics.timestamp())));
            }
        } else {
            submission = submitRuntimeResult(
                    sessionId, resultCallback((RequestResult) value, null, sessionId,
                                               frameTiming, decodedTimestamp, decodeDuration));
        }
        RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
        if (dispatchCapture != null && dispatchCapture.active) {
            dispatchCapture.dispatch = submission;
        }
    }

    private RuntimeIngressController.MessageDispatch submitRuntimeResult(
            String sessionId, Runnable resultCallback) {
        return runtimeResultDispatcher.submitStaged(sessionId, resultCallback);
    }

    private Runnable resultCallback(RequestResult result, String batchId, String sessionId,
                                    WebsocketResultDiagnostics.FrameTiming frameTiming,
                                    long decodedTimestamp, long decodeDuration) {
        long callbackQueuedTimestamp = resultDiagnostics.timestamp();
        return () -> handleResult(
                result, batchId, sessionId,
                resultDiagnostics.resultTiming(
                        frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp,
                        resultDiagnostics.timestamp()));
    }

    CompletionStage<Void> dispatchRuntimeMessage(Runnable messageCallback) {
        return dispatchStagedRuntimeMessage(messageCallback).completion();
    }

    RuntimeIngressController.MessageDispatch dispatchStagedRuntimeMessage(Runnable messageCallback) {
        RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
        if (dispatchCapture == null) {
            dispatchCapture = new RuntimeMessageDispatchCapture();
            runtimeMessageDispatch.set(dispatchCapture);
        }
        boolean previousActive = dispatchCapture.active;
        RuntimeIngressController.MessageDispatch previousDispatch = dispatchCapture.dispatch;
        dispatchCapture.active = true;
        dispatchCapture.dispatch = COMPLETED_RUNTIME_DISPATCH;
        try {
            messageCallback.run();
            return dispatchCapture.dispatch;
        } finally {
            dispatchCapture.active = previousActive;
            dispatchCapture.dispatch = previousDispatch;
        }
    }

    RuntimeIngressController.MessageDispatch dispatchStagedRuntimeMessage(
            byte[] bytes, WebsocketSession session, ReceiveTiming receiveTiming) {
        RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
        if (dispatchCapture == null) {
            dispatchCapture = new RuntimeMessageDispatchCapture();
            runtimeMessageDispatch.set(dispatchCapture);
        }
        boolean previousActive = dispatchCapture.active;
        RuntimeIngressController.MessageDispatch previousDispatch = dispatchCapture.dispatch;
        dispatchCapture.active = true;
        dispatchCapture.dispatch = COMPLETED_RUNTIME_DISPATCH;
        try {
            onMessage(bytes, session, receiveTiming);
            return dispatchCapture.dispatch;
        } finally {
            dispatchCapture.active = previousActive;
            dispatchCapture.dispatch = previousDispatch;
        }
    }

    void onRuntimeIngressBackpressure(WebsocketSession session, boolean backpressured,
                                      RuntimeIngressController.State state) {
        String sessionId = getNegotiatedSessionId(session);
        if (backpressured) {
            if (runtimeIngressBackpressured.add(sessionId)) {
                pingDeadlines.computeIfPresent(sessionId, (key, current) -> {
                    if (!current.isAwaitingPong()) {
                        return current;
                    }
                    current.cancel();
                    return null;
                });
                if (shouldEmitTransportMetrics() && state != null
                    && runtimeIngressBackpressureReported.add(sessionId)) {
                    emitTransportMetricAsync(
                            WebsocketTransportMetric.Event.RUNTIME_INGRESS_BACKPRESSURED, session,
                            transportMetricState(session, JdkWebSocketSession.runtimeDataState(state)));
                }
            }
        } else if (runtimeIngressBackpressured.remove(sessionId)) {
            pingDeadlines.computeIfAbsent(sessionId, ignored -> newScheduledPing(session));
        }
    }

    void onRuntimeIngressProgress(
            WebsocketSession session, RuntimeIngressController.Progress progress, int retainedMessages,
            long sequence) {
        if (!monitorRuntimeIngressProgress || !runtimeIngressMonitoringActive()) {
            return;
        }
        String sessionId = getNegotiatedSessionId(session);
        RuntimeIngressLiveness current = runtimeIngressLiveness.get(sessionId);
        if (current == null) {
            if (retainedMessages == 0) {
                return;
            }
            RuntimeIngressLiveness candidate = new RuntimeIngressLiveness();
            RuntimeIngressLiveness existing = runtimeIngressLiveness.putIfAbsent(sessionId, candidate);
            current = existing == null ? candidate : existing;
        }
        CompletableFuture<Void> stalledMetricPublication = null;
        boolean recovered;
        synchronized (current) {
            if (!runtimeIngressMonitoringActive() || sequence <= current.progressSequence) {
                return;
            }
            current.progressSequence = sequence;
            boolean newBurst = current.retainedMessages == 0 && retainedMessages > 0;
            current.retainedMessages = retainedMessages;
            if (newBurst || progress == RuntimeIngressController.Progress.FUNCTIONAL_MESSAGE_COMPLETED) {
                current.progressDeadline = nextRuntimeIngressProgressDeadline();
            }
            recovered = current.stalled;
            if (recovered) {
                stalledMetricPublication = current.stallMetricPublication;
            }
            if (retainedMessages == 0) {
                current.cancel();
                current.stalled = false;
            } else if (current.stallDeadline == null || recovered) {
                current.cancel();
                current.registrationId = Fluxzero.generateId();
                current.stalled = false;
                if (current.progressDeadline == 0L) {
                    current.progressDeadline = nextRuntimeIngressProgressDeadline();
                }
                current.stallDeadline = scheduleRuntimeIngressStallDeadline(
                        session, sessionId, current.registrationId, current.progressDeadline);
                current.stallMetricPublication = CompletableFuture.completedFuture(null);
            }
        }
        if (recovered) {
            JdkWebSocketSession.RuntimeDataState recoveredState = transportMetricState(session, null);
            stalledMetricPublication.whenComplete((ignored, failure) -> emitTransportMetricAsync(
                    WebsocketTransportMetric.Event.RUNTIME_INGRESS_RECOVERED, session, recoveredState));
        }
    }

    private boolean runtimeIngressMonitoringActive() {
        return !closed.get() && !client.isShuttingDown();
    }

    private boolean suppressIngressMetric(WebsocketTransportMetric.Event event) {
        return (event == WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED
                || event == WebsocketTransportMetric.Event.RUNTIME_INGRESS_RECOVERED)
               && !runtimeIngressMonitoringActive();
    }

    private Registration scheduleRuntimeIngressStallDeadline(
            WebsocketSession session, String sessionId, String registrationId, long deadline) {
        return pingScheduler.schedule(
                deadline,
                () -> handleRuntimeIngressStall(session, sessionId, registrationId));
    }

    private long nextRuntimeIngressProgressDeadline() {
        return Math.addExact(pingScheduler.clock().millis(), clientConfig.getPingTimeout().toMillis());
    }

    private void handleRuntimeIngressStall(WebsocketSession session, String sessionId, String registrationId) {
        RuntimeIngressLiveness current = runtimeIngressLiveness.get(sessionId);
        if (current == null) {
            return;
        }
        JdkWebSocketSession.RuntimeDataState metricState;
        CompletableFuture<Void> metricPublicationGate;
        synchronized (current) {
            if (!runtimeIngressMonitoringActive() || !registrationId.equals(current.registrationId)) {
                return;
            }
            if (current.retainedMessages == 0) {
                current.cancel();
                return;
            }
            if (current.progressDeadline > pingScheduler.clock().millis()) {
                current.stallDeadline = scheduleRuntimeIngressStallDeadline(
                        session, sessionId, registrationId, current.progressDeadline);
                return;
            }
            current.stallDeadline = null;
            current.closeDeadline = clientConfig.getRuntimeIngressStallCloseTimeout().isZero()
                    ? null : pingScheduler.schedule(
                    clientConfig.getRuntimeIngressStallCloseTimeout(),
                    () -> handleRuntimeIngressStallClose(session, sessionId, registrationId));
            current.stalled = true;
            current.stallMetricPublication = new CompletableFuture<>();
            metricPublicationGate = current.stallMetricPublication;
            metricState = transportMetricState(session, null);
        }
        CompletableFuture<Void> publication = emitTransportMetricAsync(
                WebsocketTransportMetric.Event.RUNTIME_INGRESS_STALLED, session, metricState);
        publication.whenComplete((ignored, failure) -> metricPublicationGate.complete(null));
    }

    private void handleRuntimeIngressStallClose(
            WebsocketSession session, String sessionId, String registrationId) {
        RuntimeIngressLiveness current = runtimeIngressLiveness.get(sessionId);
        if (current == null) {
            return;
        }
        boolean close;
        synchronized (current) {
            if (runtimeIngressMonitoringActive() && current.stalled && registrationId.equals(current.registrationId)
                && current.retainedMessages > 0) {
                current.cancel();
                close = true;
            } else {
                close = false;
            }
        }
        if (close && runtimeIngressLiveness.remove(sessionId, current) && runtimeIngressMonitoringActive()) {
            abort(session, "Runtime ingress made no functional progress");
        }
    }

    protected void handleResult(RequestResult result, String batchId, String sessionId) {
        handleResult(result, batchId, sessionId, WebsocketResultDiagnostics.ResultTiming.none());
    }

    protected void handleResult(RequestResult result, String batchId, String sessionId,
                                WebsocketResultDiagnostics.ResultTiming clientResultTiming) {
        try {
            WebSocketRequest webSocketRequest = requests.remove(result.getRequestId());
            if (webSocketRequest == null) {
                log(Level.WARN, "Could not find outstanding read request for id {}", result.getRequestId());
            } else {
                try {
                    Metadata metadata = metricsMetadata()
                            .with("requestId", webSocketRequest.request.getRequestId(),
                                  "msDuration", currentTimeMillis() - webSocketRequest.sendTimestamp)
                            .with("requestSentTimestamp", webSocketRequest.sendTimestamp)
                            .with("resultType", result.getClass().getSimpleName(),
                                  "requestType", webSocketRequest.request.getClass().getSimpleName())
                            .with(resultDiagnostics.metadata(result, clientResultTiming))
                            .with(webSocketRequest.correlationData)
                            .with("batchId", batchId)
                            .with("sessionId", sessionId)
                            .with("request", webSocketRequest.request.toMetric());
                    Fluxzero.getOptionally().or(() -> ofNullable(webSocketRequest.fluxzero))
                            .ifPresent(fc -> fc.execute(f -> ofNullable(webSocketRequest.adhocMetricsInterceptor)
                                    .ifPresentOrElse(
                                            i -> AdhocDispatchInterceptor.runWithAdhocInterceptor(
                                                    () -> tryPublishMetrics(result, metadata), i,
                                                    METRICS),
                                            () -> tryPublishMetrics(result, metadata))));
                } finally {
                    if (result instanceof ErrorResult e) {
                        webSocketRequest.result.completeExceptionally(new ServiceException(e.getMessage()));
                    } else {
                        webSocketRequest.result.complete(result);
                    }
                }
            }
        } catch (Throwable e) {
            log(Level.ERROR, "Failed to handle result {}", result, e);
        }
    }

    static Metadata responseTimingMetadata(RequestResult result) {
        return WebsocketResultDiagnostics.baseMetadata(result);
    }

    static Metadata clientResultTimingMetadata(WebsocketResultDiagnostics.ResultTiming timing) {
        return WebsocketResultDiagnostics.clientTimingMetadata(timing);
    }

    static Long serverMsDuration(RequestResult result) {
        return WebsocketResultDiagnostics.serverMsDuration(result);
    }

    static boolean isReplayedResponse(RequestResult result) {
        return WebsocketResultDiagnostics.isReplayedResponse(result);
    }

    protected PingRegistration schedulePing(WebsocketSession session) {
        return pingDeadlines.compute(getNegotiatedSessionId(session), (k, v) -> {
            if (v != null) {
                v.cancel();
            }
            return newScheduledPing(session);
        });
    }

    private PingRegistration newScheduledPing(WebsocketSession session) {
        return !closed.get() && session.isOpen()
               && !runtimeIngressBackpressured.contains(getNegotiatedSessionId(session)) ? new PingRegistration(
                pingScheduler.schedule(clientConfig.getPingDelay(), () -> sendPing(session))) : null;
    }

    @SneakyThrows
    protected void sendPing(WebsocketSession session) {
        String sessionId = getNegotiatedSessionId(session);
        if (!closed.get() && session.isOpen()) {
            var registration = pingDeadlines.compute(sessionId, (k, v) -> {
                if (v != null) {
                    v.cancel();
                }
                if (closed.get() || !session.isOpen()
                    || runtimeIngressBackpressured.contains(sessionId)) {
                    return null;
                }
                String pingId = Fluxzero.generateId();
                return new PingRegistration(pingId, pingScheduler.schedule(
                        clientConfig.getPingTimeout(), () -> handlePingTimeout(session, sessionId, pingId)), true);
            });
            if (registration != null) {
                try {
                    session.sendPing(ByteBuffer.wrap(registration.getId().getBytes()));
                } catch (Exception e) {
                    log(Level.WARN, "Failed to send ping message", e);
                }
            }
        }
    }

    private void handlePingTimeout(WebsocketSession session, String sessionId, String pingId) {
        PingRegistration current = pingDeadlines.get(sessionId);
        if (current != null && current.getId().equals(pingId) && pingDeadlines.remove(sessionId, current)) {
            JdkWebSocketSession.RuntimeDataState metricState = shouldEmitTransportMetrics()
                    ? transportMetricState(session, null) : null;
            log(Level.WARN, "Failed to get a ping response in time for session {}. Resetting connection", sessionId);
            abort(session, "Ping failed");
            emitTransportMetricAsync(WebsocketTransportMetric.Event.PING_TIMEOUT, session, metricState);
        }
    }

    public void onPong(ByteBuffer message, WebsocketSession session) {
        acknowledgePong(session);
        executeResultCallback("pong", () -> handlePong(session));
    }

    private void acknowledgePong(WebsocketSession session) {
        pingDeadlines.compute(getNegotiatedSessionId(session), (key, current) -> {
            if (current == null) {
                return null;
            }
            current.cancel();
            return newScheduledPing(session);
        });
    }

    /**
     * Invoked asynchronously after the pong deadline has been acknowledged on the protocol callback path.
     * Subclasses may override this method for observation but should not perform liveness bookkeeping themselves.
     */
    protected void handlePong(WebsocketSession session) {
    }

    @Value
    protected static class PingRegistration implements Registration {
        String id;
        @Delegate
        Registration delegate;
        boolean awaitingPong;

        public PingRegistration(Registration delegate) {
            this(Fluxzero.generateId(), delegate, false);
        }

        PingRegistration(String id, Registration delegate, boolean awaitingPong) {
            this.id = id;
            this.delegate = delegate;
            this.awaitingPong = awaitingPong;
        }
    }

    private static final class RuntimeIngressLiveness {
        private String registrationId;
        private Registration stallDeadline;
        private Registration closeDeadline;
        private boolean stalled;
        private CompletableFuture<Void> stallMetricPublication = CompletableFuture.completedFuture(null);
        private long progressDeadline;
        private long progressSequence;
        private int retainedMessages;

        synchronized void cancel() {
            registrationId = null;
            if (stallDeadline != null) {
                stallDeadline.cancel();
                stallDeadline = null;
            }
            if (closeDeadline != null) {
                closeDeadline.cancel();
                closeDeadline = null;
            }
        }
    }

    @SneakyThrows
    protected void abort(WebsocketSession session, String reason) {
        WebsocketCloseReason closeReason = new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, reason);
        log(Level.WARN, "Closing session {} due to {}", getNegotiatedSessionId(session), reason);
        CompletableFuture<Void> closeFuture;
        try {
            closeFuture = session.closeAsync(closeReason);
        } catch (Throwable e) {
            log(Level.WARN, "Failed to start an orderly close for session {}. Aborting transport.",
                       getNegotiatedSessionId(session), e);
            session.abort(closeReason);
            return;
        }
        if (closeFuture == null) {
            session.abort(closeReason);
            return;
        }
        closeFuture.orTimeout(getCloseHandshakeTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        log(Level.WARN, "Orderly close did not complete for session {}. Aborting transport.",
                                   getNegotiatedSessionId(session), error);
                        session.abort(closeReason);
                    }
                });
    }

    protected Duration getCloseHandshakeTimeout() {
        return CLOSE_HANDSHAKE_TIMEOUT;
    }

    @Override
    public void onClose(WebsocketSession session, WebsocketCloseReason closeReason) {
        executeResultCallback("close", () -> handleClose(session, closeReason));
    }

    /**
     * Keeps the slot selected by a routing key connected and reports initial availability and subsequent changes.
     * A null key covers all round-robin slots. Notifications are asynchronous and ordered per registration.
     * Cancel to stop observing and release idle reconnect demand. Existing sessions remain owned by the pool.
     */
    public ConnectionMonitor maintainConnections(String routingKey, Consumer<Boolean> listener) {
        return sessionPool.maintain(routingKey, listener);
    }

    protected void handleClose(WebsocketSession session, WebsocketCloseReason closeReason) {
        if (!closed.get() && session.isOpen()) {
            session.abort(closeReason);
        }
        sessionPool.disconnected(session);
        if (closeReason.code() > WebsocketCloseReason.GOING_AWAY) {
            log(Level.WARN, "Connection to endpoint {} closed with reason {} (session: {})", session.getRequestURI(),
                       closeReason, getNegotiatedSessionId(session));
        }
        String sessionId = getNegotiatedSessionId(session);
        Backlog<Request> backlog = sessionBacklogs.remove(sessionId);
        ofNullable(backlog).ifPresent(Backlog::shutDown);
        ofNullable(pingDeadlines.remove(sessionId)).ifPresent(PingRegistration::cancel);
        runtimeIngressBackpressured.remove(sessionId);
        runtimeIngressBackpressureReported.remove(sessionId);
        ofNullable(runtimeIngressLiveness.remove(sessionId)).ifPresent(RuntimeIngressLiveness::cancel);
        if (backlog != null && !closed.get()) {
            retryOutstandingRequestsAsync(sessionId);
        }
    }

    protected void retryOutstandingRequestsAsync(String sessionId) {
        reconnectExecutor.execute(() -> retryOutstandingRequests(sessionId));
    }

    protected void retryOutstandingRequests(String sessionId) {
        if (!closed.get() && !requests.isEmpty()) {
            try {
                long retryDelayMillis = retryOutstandingRequestsDelay().toMillis();
                if (retryDelayMillis > 0) {
                    sleep(retryDelayMillis);
                }
            } catch (InterruptedException e) {
                currentThread().interrupt();
                throw new IllegalStateException("Thread interrupted while retrying outstanding requests (session: %s)"
                                                        .formatted(sessionId), e);
            }
            synchronized (sessionId.intern()) {
                requests.values().stream().filter(r -> sessionId.equals(r.sessionId)).toList().forEach(
                        r -> {
                            log(Level.INFO, "Retrying request {} using a new session (old session {})",
                                       r.request.getRequestId(), r.sessionId);
                            r.send();
                        });
            }
        }
    }

    /**
     * Delay before outstanding requests from a closed session are resent on a replacement session.
     */
    protected Duration retryOutstandingRequestsDelay() {
        return Duration.ofSeconds(1);
    }

    @Override
    public void onError(WebsocketSession session, Throwable e) {
        executeResultCallback("error", () -> handleError(session, e));
    }

    protected void handleError(WebsocketSession session, Throwable e) {
        if (e instanceof JdkWebSocketSession.RuntimeDataDispatchException dispatchException) {
            JdkWebSocketSession.RuntimeDataState state = dispatchException.state();
            emitTransportMetric(
                    dispatchException.reason() == JdkWebSocketSession.RuntimeDataDispatchException.Reason.OVERFLOW
                            ? WebsocketTransportMetric.Event.RUNTIME_INGRESS_OVERFLOW
                            : WebsocketTransportMetric.Event.RUNTIME_EXECUTOR_REJECTED,
                    session, state);
        }
        log(Level.ERROR, "Client side error for web socket session {}, connected to endpoint {}",
                    getNegotiatedSessionId(session), session.getRequestURI(), e);
    }

    private void executeResultCallback(String callbackType, Runnable task) {
        try {
            resultExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            if (closed.get()) {
                log(Level.INFO, "Ignoring websocket {} callback because the client is already closed", callbackType);
                return;
            }
            throw e;
        }
    }

    @Override
    public void close() {
        close(false);
    }

    @Override
    public String toString() {
        return getClass().getSimpleName();
    }

    /** Whether orderly shutdown may wait for callbacks without waiting on the calling result worker itself. */
    protected boolean canAwaitShutdownResults() {
        return !runtimeResultDispatcher.isDispatchThread();
    }

    protected void close(boolean clearOutstandingRequests) {
        if (closed.compareAndSet(false, true)) {
            synchronized (closed) {
                if (clearOutstandingRequests) {
                    requests.clear();
                }
                pingScheduler.shutdown();
                if (!clearOutstandingRequests && canAwaitShutdownResults()) {
                    // Flush commands already issued by shutdown callbacks (including metrics), never long polls.
                    io.fluxzero.sdk.common.ClientUtils.waitForResults(Duration.ofSeconds(1),
                            pendingResponses(Command.class::isInstance));
                }
                sessionPool.close();
                sessionBacklogs.values().forEach(Backlog::shutDown);
                sessionBacklogs.clear();
                runtimeResultDispatcher.close(Duration.ofSeconds(1));
                shutdownTransportMetricExecutor();
                shutdownExecutor(resultExecutor, "websocket result executor");
                shutdownExecutor(reconnectExecutor, "websocket reconnect executor");
                pingDeadlines.clear();
                runtimeIngressBackpressured.clear();
                runtimeIngressBackpressureReported.clear();
                runtimeIngressLiveness.values().forEach(RuntimeIngressLiveness::cancel);
                runtimeIngressLiveness.clear();
                if (!requests.isEmpty()) {
                    log(Level.WARN, "Closed websocket session to endpoint with {} outstanding requests", requests.size());
                }
            }
        }
    }

    private void shutdownExecutor(ExecutorService executor, String name) {
        executor.shutdown();
        if (executor == resultExecutor && runtimeResultDispatcher.isDispatchThread()) {
            return;
        }
        try {
            if (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
                log(Level.INFO, "Timed out while waiting for {} to terminate", name);
            }
        } catch (InterruptedException e) {
            currentThread().interrupt();
            log(Level.INFO, "Interrupted while waiting for {} to terminate", name);
        }
    }

    private void shutdownTransportMetricExecutor() {
        if (transportMetricExecutor != null) {
            transportMetricExecutor.shutdownNow();
        }
    }

    protected void tryPublishMetrics(JsonType message, Metadata metadata) {
        if (!allowMetrics || clientConfig.isDisableMetrics() || closed.get()) {
            return;
        }
        try {
            Object metric = message.toMetric();
            if (metric != null) {
                Fluxzero.getOptionally().ifPresentOrElse(
                        f -> publishMetrics(metric, metadata),
                        () -> client.getGatewayClient(METRICS).append(
                                STORED, asMessage(metric).addMetadata(metadata).serialize(getFallbackSerializer())));
            }
        } catch (SessionPool.ClientClosedException ignored) {
        } catch (GatewayException e) {
            if (!closed.get() && !(e.getCause() instanceof SessionPool.ClientClosedException)) {
                log(Level.WARN, "Failed to publish websocket metric", e);
            }
        } catch (Exception e) {
            if (!closed.get()) {
                log(Level.WARN, "Failed to publish websocket metric", e);
            }
        }
    }

    private void emitTransportMetric(WebsocketTransportMetric.Event event, WebsocketSession session,
                                     JdkWebSocketSession.RuntimeDataState knownState) {
        if (!shouldEmitTransportMetrics()) {
            return;
        }
        emitTransportMetricAsync(event, session, transportMetricState(session, knownState));
    }

    private void emitTransportMetricSnapshot(WebsocketTransportMetric.Event event, WebsocketSession session,
                                             JdkWebSocketSession.RuntimeDataState state) {
        if (!shouldEmitTransportMetrics() || suppressIngressMetric(event)) {
            return;
        }
        try {
            RuntimeResultDispatcher.State completionState = runtimeResultDispatcher.state();
            WebsocketTransportMetric metric = new WebsocketTransportMetric(
                    event, getClass().getSimpleName(), getRuntimeVersion(session).orElse(null),
                    Runtime.version().feature(), transportWorkerMode(session),
                    "sdk-default-" + JdkWebsocketConnector.defaultWorkerMode(),
                    state.retainedMessages(), state.retainedBytes(), state.inFlightMessages(),
                    state.inFlightBytes(), state.activeMessages(), state.activeBytes(),
                    state.admittedMessages(), state.admittedBytes(), state.pendingMessages(), state.pendingBytes(),
                    state.maxConcurrency(),
                    state.maxRetainedMessages(), state.maxRetainedBytes(),
                    state.deferredFrameBytes(),
                    runtimeIngressBackpressured.contains(getNegotiatedSessionId(session)),
                    completionState.workGroups(), completionState.pendingAdmissions(),
                    completionState.activeResults(), completionState.pendingResults(), completionState.maxConcurrency(),
                    clientConfig.getRuntimeIngressStallCloseTimeout().toMillis(),
                    state.lastInboundAgeMillis());
            publishTransportMetric(metric, metricsMetadata().with(
                    "transportFormat", getTransportFormat(session),
                    "compression", getCompressionAlgorithm(session)));
        } catch (Exception e) {
            if (!closed.get()) {
                log(Level.WARN, "Failed to emit websocket transport metric", e);
            }
        }
    }

    CompletableFuture<Void> emitTransportMetricAsync(
            WebsocketTransportMetric.Event event, WebsocketSession session,
            JdkWebSocketSession.RuntimeDataState state) {
        if (state == null || !shouldEmitTransportMetrics() || suppressIngressMetric(event)) {
            return CompletableFuture.completedFuture(null);
        }
        if (!transportMetricPublicationInFlight.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> publication = new CompletableFuture<>();
        try {
            pingScheduler.orTimeout(publication, transportMetricPublicationTimeout());
            publication.whenComplete((ignored, failure) -> {
                if (failure instanceof TimeoutException) {
                    Thread publicationThread = transportMetricPublicationThread.get();
                    if (publicationThread != null) {
                        publicationThread.interrupt();
                    }
                }
            });
            transportMetricExecutor.execute(() -> publishTransportMetricSnapshot(event, session, state, publication));
        } catch (RejectedExecutionException e) {
            transportMetricPublicationInFlight.set(false);
            publication.completeExceptionally(e);
            if (!closed.get()) {
                log(Level.WARN, "Failed to schedule websocket transport metric publication", e);
            }
        }
        return publication;
    }

    private void publishTransportMetricSnapshot(
            WebsocketTransportMetric.Event event, WebsocketSession session,
            JdkWebSocketSession.RuntimeDataState state, CompletableFuture<Void> publication) {
        Thread current = currentThread();
        transportMetricPublicationThread.set(current);
        Throwable failure = null;
        try {
            if (!publication.isDone()) {
                emitTransportMetricSnapshot(event, session, state);
            }
        } catch (Throwable e) {
            failure = e;
        } finally {
            transportMetricPublicationThread.compareAndSet(current, null);
            transportMetricPublicationInFlight.set(false);
        }
        if (failure == null) {
            publication.complete(null);
        } else {
            publication.completeExceptionally(failure);
        }
    }

    protected Duration transportMetricPublicationTimeout() {
        return TRANSPORT_METRIC_PUBLICATION_TIMEOUT;
    }

    boolean transportMetricPublicationInFlight() {
        return transportMetricPublicationInFlight.get();
    }

    private JdkWebSocketSession.RuntimeDataState transportMetricState(
            WebsocketSession session, JdkWebSocketSession.RuntimeDataState knownState) {
        JdkWebSocketSession.RuntimeDataState observedState = session instanceof JdkWebSocketSession jdkSession
                ? jdkSession.runtimeDataState() : JdkWebSocketSession.RuntimeDataState.empty();
        return knownState == null ? observedState
                : knownState.withLastInboundAgeMillis(observedState.lastInboundAgeMillis());
    }

    private String transportWorkerMode(WebsocketSession session) {
        return session instanceof JdkWebSocketSession jdkSession
                ? jdkSession.runtimeDataWorkerMode() : "custom-connector";
    }

    private boolean shouldEmitTransportMetrics() {
        return transportMetricsEnabled && allowMetrics && !clientConfig.isDisableMetrics() && !closed.get();
    }

    void publishTransportMetric(WebsocketTransportMetric metric, Metadata metadata) {
        try {
            Fluxzero.getOptionally().ifPresentOrElse(
                    f -> publishMetrics(metric, metadata),
                    () -> client.getGatewayClient(METRICS).append(
                            NONE, asMessage(metric).addMetadata(metadata).serialize(getFallbackSerializer())));
        } catch (SessionPool.ClientClosedException ignored) {
        } catch (GatewayException e) {
            if (!closed.get() && !(e.getCause() instanceof SessionPool.ClientClosedException)) {
                log(Level.WARN, "Failed to publish websocket transport metric", e);
            }
        } catch (Exception e) {
            if (!closed.get()) {
                log(Level.WARN, "Failed to publish websocket transport metric", e);
            }
        }
    }

    protected Metadata metricsMetadata() {
        return Metadata.empty();
    }

    /** Snapshots pending responses for lifecycle cleanup without changing their delivery or retry behavior. */
    protected List<CompletableFuture<RequestResult>> pendingResponses(java.util.function.Predicate<Request> filter) {
        return requests.values().stream().filter(request -> filter.test(request.request))
                .map(request -> request.result).toList();
    }

    @RequiredArgsConstructor
    protected class WebSocketRequest {
        private final Request request;
        private final CompletableFuture<RequestResult> result = new CompletableFuture<>();
        private final Map<String, String> correlationData;
        private final DispatchInterceptor adhocMetricsInterceptor;
        private final Fluxzero fluxzero;
        private volatile String sessionId;
        private volatile long sendTimestamp;

        @SuppressWarnings("unchecked")
        protected <T extends RequestResult> CompletableFuture<T> send() {
            WebsocketSession session;
            try {
                session = request instanceof Command c ? sessionPool.get(c.routingKey()) : sessionPool.get();
            } catch (SessionPool.ClientClosedException e) {
                result.completeExceptionally(e);
                return (CompletableFuture<T>) result;
            } catch (Exception e) {
                if (!closed.get()) {
                    log(Level.ERROR, "Failed to get websocket session to send request {}", request, e);
                }
                result.completeExceptionally(e);
                return (CompletableFuture<T>) result;
            }
            this.sessionId = getNegotiatedSessionId(session);
            requests.put(request.getRequestId(), this);

            try {
                sendTimestamp = System.currentTimeMillis();
                AbstractWebsocketClient.this.send(request, correlationData, session);
            } catch (Exception e) {
                requests.remove(request.getRequestId());
                result.completeExceptionally(e);
            }
            return (CompletableFuture<T>) result;
        }
    }

    protected static ConnectionSetup createConnectionSetup(ClientConfig clientConfig) {
        return createConnectionSetup(clientConfig, null);
    }

    protected static ConnectionSetup createConnectionSetup(ClientConfig clientConfig, String replacedSessionId) {
        PropertySource propertySource = DefaultPropertySource.getInstance();
        return createConnectionSetup(clientConfig, replacedSessionId,
                                     !clientConfig.isDisableMetrics() && transportMetricsEnabled(propertySource));
    }

    static ConnectionSetup createConnectionSetup(ClientConfig clientConfig, String replacedSessionId,
                                                  boolean transportMetricsEnabled) {
        ClientHandshakeConfigurator configurator = new ClientHandshakeConfigurator(
                WebSocketCapabilities.newShortSessionId(), clientConfig, replacedSessionId);
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        configurator.beforeRequest(headers);
        Map<String, Object> userProperties = new java.util.LinkedHashMap<>();
        userProperties.put(CLIENT_HANDSHAKE_CONFIGURATOR_USER_PROPERTY, configurator);
        userProperties.put(JdkWebSocketSession.SDK_RUNTIME_DATA_DISPATCH_USER_PROPERTY, true);
        userProperties.put(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_CONCURRENCY_USER_PROPERTY,
                           clientConfig.getMaxConcurrentRuntimeWebSocketMessages());
        userProperties.put(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_RETAINED_MESSAGES_USER_PROPERTY,
                           clientConfig.getMaxRetainedRuntimeWebSocketMessages());
        userProperties.put(JdkWebSocketSession.SDK_RUNTIME_DATA_MAX_RETAINED_BYTES_USER_PROPERTY,
                           clientConfig.getMaxRetainedRuntimeWebSocketBytes());
        if (transportMetricsEnabled || !clientConfig.getRuntimeIngressStallCloseTimeout().isZero()) {
            userProperties.put(JdkWebSocketSession.SDK_RUNTIME_INGRESS_PROGRESS_ENABLED_USER_PROPERTY, true);
        }
        if (transportMetricsEnabled) {
            userProperties.put(JdkWebSocketSession.SDK_TRANSPORT_METRICS_ENABLED_USER_PROPERTY, true);
        }
        return new ConnectionSetup(new WebsocketConnectionOptions(
                headers, userProperties, clientConfig.getConnectionTimeout(), List.of()), configurator);
    }

    static boolean transportMetricsEnabled(PropertySource propertySource) {
        return propertySource.getBoolean(TRANSPORT_METRICS_ENABLED_PROPERTY);
    }

    static boolean reconnectBackoffEnabled(PropertySource propertySource) {
        String configured = propertySource.get(RECONNECT_BACKOFF_ENABLED_PROPERTY);
        return configured == null
                ? ApplicationProperties.defaultsVersionAtLeast(propertySource, RECONNECT_BACKOFF_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    protected String getNegotiatedSessionId(WebsocketSession session) {
        Object cached = session.getUserProperties().get(NEGOTIATED_SESSION_ID_USER_PROPERTY);
        if (cached instanceof String sessionId) {
            return sessionId;
        }
        String sessionId = negotiatedSessionId(
                ofNullable(session.getUserProperties().get(CLIENT_SESSION_ID_USER_PROPERTY))
                        .map(Object::toString).orElseThrow(),
                ofNullable(session.getUserProperties().get(RUNTIME_SESSION_ID_USER_PROPERTY))
                        .map(Object::toString).orElseThrow());
        session.getUserProperties().put(NEGOTIATED_SESSION_ID_USER_PROPERTY, sessionId);
        return sessionId;
    }

    private static String negotiatedSessionId(String clientSessionId, String runtimeSessionId) {
        return clientSessionId + "_" + runtimeSessionId;
    }

    protected CompressionAlgorithm getCompressionAlgorithm(WebsocketSession session) {
        return (CompressionAlgorithm) session.getUserProperties().get(SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY);
    }

    protected WebSocketTransportFormat getTransportFormat(WebsocketSession session) {
        Object configured = session.getUserProperties().get(SELECTED_TRANSPORT_FORMAT_USER_PROPERTY);
        return configured instanceof WebSocketTransportFormat format ? format : WebSocketTransportFormat.JSON;
    }

    protected WebSocketTransportCodec transportCodec(WebsocketSession session) {
        WebSocketTransportFormat format = getTransportFormat(session);
        WebSocketTransportCodec cached = transportCodecs.get(format);
        if (cached != null) {
            return cached;
        }
        WebSocketTransportCodec created = WebSocketTransportCodecs.forFormat(format, objectMapper);
        WebSocketTransportCodec raced = transportCodecs.putIfAbsent(format, created);
        return raced == null ? created : raced;
    }

    protected Optional<String> getRuntimeVersion(WebsocketSession session) {
        return ofNullable(session.getUserProperties().get(RUNTIME_VERSION_USER_PROPERTY))
                .map(Object::toString)
                .filter(version -> !version.isBlank());
    }

    protected record ConnectionSetup(WebsocketConnectionOptions options, ClientHandshakeConfigurator configurator) {
    }

    private static final class RuntimeMessageDispatchCapture {
        private boolean active;
        private RuntimeIngressController.MessageDispatch dispatch;
    }

    @FunctionalInterface
    interface PingSchedulerFactory {
        TaskScheduler create(AbstractWebsocketClient client, int numberOfSessions);
    }

    @RequiredArgsConstructor
    protected static class ClientHandshakeConfigurator {
        @Getter
        private final String clientSessionId;
        private final ClientConfig clientConfig;
        private final String replacedSessionId;
        @Getter
        private volatile String runtimeSessionId;
        @Getter
        private volatile String runtimeVersion;
        @Getter
        private volatile CompressionAlgorithm selectedCompressionAlgorithm;
        @Getter
        private volatile WebSocketTransportFormat selectedTransportFormat;

        public void beforeRequest(Map<String, List<String>> headers) {
            headers.put(WebSocketCapabilities.CLIENT_SESSION_ID_HEADER, new ArrayList<>(List.of(clientSessionId)));
            if (replacedSessionId != null && !replacedSessionId.isBlank()) {
                headers.put(WebSocketCapabilities.REPLACES_SESSION_ID_HEADER,
                            new ArrayList<>(List.of(replacedSessionId)));
            }
            SdkVersion.version().ifPresent(sdkVersion ->
                                                   headers.put(WebSocketCapabilities.CLIENT_SDK_VERSION_HEADER,
                                                               new ArrayList<>(List.of(sdkVersion))));
            WebSocketCapabilities.asHeaders(clientConfig.getSupportedCompressionAlgorithms()).forEach(
                    (name, values) -> headers.put(name, new ArrayList<>(values)));
            WebSocketCapabilities.asTransportHeaders(clientConfig.getSupportedTransportFormats()).forEach(
                    (name, values) -> headers.put(name, new ArrayList<>(values)));
        }

        public void afterResponse(Map<String, List<String>> headers) {
            runtimeSessionId = WebSocketCapabilities.getRuntimeSessionId(headers).orElse(null);
            runtimeVersion = WebSocketCapabilities.getRuntimeVersion(headers).orElse(null);
            selectedCompressionAlgorithm =
                    WebSocketCapabilities.getSelectedCompressionAlgorithm(headers).orElse(null);
            selectedTransportFormat = WebSocketCapabilities.getSelectedTransportFormat(headers).orElse(null);
        }
    }

}
