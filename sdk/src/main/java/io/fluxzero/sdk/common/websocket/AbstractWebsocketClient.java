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
import io.fluxzero.common.api.RetryAwareRequest;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.modeling.ModelIdentifierMetric;
import io.fluxzero.common.api.tracking.Read;
import io.fluxzero.common.api.tracking.ReadResult;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.jfr.FluxzeroJfr;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.common.websocket.WebSocketPayloadCodec;
import io.fluxzero.common.websocket.WebSocketTransportCodec;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.SdkVersion;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient.ClientConfig;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.publishing.correlation.DefaultCorrelationDataProvider;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    /**
     * Whether metrics of Model requests name the Models by identifier. Defaults to {@code true}; set it to
     * {@code false} (environment variable {@code FLUXZERO_METRICS_MODEL_IDENTIFIERS_ENABLED}) for an application whose
     * metrics log must not keep the identifier of a Model, for example after that Model is erased. Counts and Model
     * types remain. The property applies to metrics that implement {@link ModelIdentifierMetric}, including the Model
     * requests that are published whole as their own metric.
     */
    public static final String MODEL_IDENTIFIER_METRICS_ENABLED_PROPERTY =
            "fluxzero.metrics.modelIdentifiers.enabled";
    static final String RECONNECT_BACKOFF_ENABLED_PROPERTY =
            "fluxzero.websocket.reconnectBackoff.enabled";
    static final LocalDate RECONNECT_BACKOFF_DEFAULTS_VERSION = LocalDate.of(2026, 9, 9);
    private final Guarantee defaultGuarantee;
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
    private static final int GENERAL_WEBSOCKET_REQUEST_BATCH_SIZE = 1_024;
    private static final int WEBSOCKET_REQUEST_BATCH_SIZE =
            Math.max(1, Integer.getInteger("fluxzero.webSocketRequestBatchSize", 16_384));
    private static final Duration WEBSOCKET_REQUEST_COLLECTION_DELAY =
            Duration.ofNanos(
                    Math.max(
                            0L,
                            Long.getLong(
                                    "fluxzero.webSocketRequestCollectionDelayNanos",
                                    0L)));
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
    private final SessionPool.ConnectionAttempt connectOnce;
    private final WebSocketClient client;
    private final ClientConfig clientConfig;
    private final ObjectMapper objectMapper;
    private final Map<Long, WebSocketRequest> requests = new ConcurrentHashMap<>();
    private final ThreadLocal<ResultHandlingContext> resultHandlingContext = new ThreadLocal<>();
    private final Map<String, Backlog<Request>> sessionBacklogs = new ConcurrentHashMap<>();
    private final Map<TransportCodecKey, WebSocketTransportCodec> transportCodecs = new ConcurrentHashMap<>();
    private final TaskScheduler pingScheduler;
    private final Map<String, PingRegistration> pingDeadlines = new ConcurrentHashMap<>();
    private final Set<String> runtimeIngressBackpressured = ConcurrentHashMap.newKeySet();
    private final Set<String> runtimeIngressBackpressureReported = ConcurrentHashMap.newKeySet();
    private final Map<String, RuntimeIngressLiveness> runtimeIngressLiveness = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile AutomaticMetrics.Shutdown closedBy;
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
    private final boolean modelIdentifierMetricsEnabled;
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
        this.defaultGuarantee = client.getClientConfig().getDefaultGuarantee();
        this.client = client;
        this.clientConfig = client.getClientConfig();
        this.objectMapper = objectMapper;
        this.allowMetrics = allowMetrics;
        this.resultDiagnostics = WebsocketResultDiagnostics.from(propertySource);
        this.transportMetricsEnabled = allowMetrics && !clientConfig.isDisableMetrics()
                                       && transportMetricsEnabled(propertySource);
        this.reconnectBackoffEnabled = reconnectBackoffEnabled(propertySource);
        this.modelIdentifierMetricsEnabled = modelIdentifierMetricsEnabled(propertySource);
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
        this.connectOnce = previous -> connectToServer(connector, endpointUri, previous);
        this.sessionPool = new SessionPool(numberOfSessions, previousSession -> retryOnFailure(
                () -> connectOnce.open(previousSession),
                createConnectionRetryConfiguration(endpointUri, reconnectDelay)));
    }

    static TaskScheduler createPingScheduler(AbstractWebsocketClient client, int numberOfSessions) {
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
                clientConfig, replacedSessionId, transportMetricsEnabled, supportsMixedTrackingResults());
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

    /** Existing open peers, establishing one connection only when capability discovery has no peer yet. */
    protected List<WebsocketSession> sessionsForCapabilities() {
        var sessions = sessionPool.activeSessions();
        return sessions.isEmpty() ? List.of(sessionPool.get(0)) : sessions;
    }

    /** Adapts an outgoing request to the selected peer on every attempt, including reconnect replay. */
    protected Request adaptRequestForSession(Request request, WebsocketSession session) {
        return request;
    }

    /** Returns a local response for a peer-specific no-op, or null when the request must be sent. */
    protected RequestResult localResponseForSession(Request request, WebsocketSession session) {
        return null;
    }

    protected <R extends RequestResult> CompletableFuture<R> send(Request request) {
        return send(request, null);
    }

    /** Sends a request with context retained locally until its result is decoded. */
    protected <R extends RequestResult> CompletableFuture<R> send(
            Request request, Object resultContext) {
        CompletableFuture<R> result = sendRequest(request, resultContext);
        return request instanceof Command
                || request instanceof io.fluxzero.common.api.modeling.RegisterModelGraphProjection
                ? AsyncCompletionScope.register(result) : result;
    }

    private <R extends RequestResult> CompletableFuture<R> sendRequest(Request request, Object resultContext) {
        return sendRequest(request, resultContext, null);
    }

    /**
     * Select an established extra peer without waiting for a handshake. Keep its tracker claim alive until
     * the supplied batch completion, independently of any outstanding wire requests.
     */
    protected final Function<CompletableFuture<Void>, WebsocketSession> additionalReadSessions(
            int count, TaskScheduler idleScheduler) {
        TaskScheduler scheduler = idleScheduler == null ? pingScheduler : idleScheduler;
        var select = sessionPool.additionalSessions(count, connectOnce, scheduler, session ->
                closeWithTimeout(session, new WebsocketCloseReason(WebsocketCloseReason.NORMAL_CLOSURE,
                                                                  "Idle replay session")));
        return completion -> {
            WebsocketSession session = select.get();
            return session != null && SessionPool.retainUntil(session, completion) ? session : null;
        };
    }

    /** Prefer this established peer for the first read attempt. A disconnect uses normal request recovery. */
    protected final CompletableFuture<ReadResult> sendReadOnSession(Read read, WebsocketSession peer) {
        return peer == null ? send(read) : sendRequest(read, null, peer);
    }

    /** Sends one independently correlated request to each established peer, awaiting every acknowledgement. */
    protected <R extends RequestResult> CompletableFuture<List<R>> sendToAllSessions(
            java.util.function.Supplier<? extends Request> requestFactory) {
        List<CompletableFuture<R>> responses = sessionPool.activeSessions().stream()
                .map(session -> this.<R>sendRequest(requestFactory.get(), null, session)).toList();
        return CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> responses.stream().map(CompletableFuture::join).toList());
    }

    private <R extends RequestResult> CompletableFuture<R> sendRequest(
            Request request, Object resultContext, WebsocketSession initialSession) {
        requireConcreteGuarantee(request);
        boolean captureMetrics = metricsEnabled();
        CompletableFuture<R> result = new WebSocketRequest(
                request,
                captureMetrics
                        ? captureCorrelationData()
                        : null,
                captureMetrics
                        ? getAdhocInterceptor(METRICS)
                                .orElse(null)
                        : null,
                captureMetrics
                        ? Fluxzero.getOptionally()
                                .orElse(null)
                        : null,
                resultContext, initialSession)
                .send();
        return result;
    }

    /** Captures a request without releasing it to the websocket queue yet. */
    protected <R extends RequestResult> PreparedRequest<R> prepareRequest(
            Request request) {
        return prepareRequest(request, null);
    }

    /** Captures a request and result context without releasing it to the websocket queue yet. */
    protected <R extends RequestResult> PreparedRequest<R> prepareRequest(
            Request request, Object resultContext) {
        requireConcreteGuarantee(request);
        boolean captureMetrics = metricsEnabled();
        return new PreparedRequest<>(new WebSocketRequest(
                request,
                captureMetrics ? captureCorrelationData() : null,
                captureMetrics ? getAdhocInterceptor(METRICS).orElse(null) : null,
                captureMetrics ? Fluxzero.getOptionally().orElse(null) : null,
                resultContext, null));
    }

    /** Releases prepared requests per selected session in one queue operation. */
    protected void sendPreparedRequests(
            List<? extends PreparedRequest<?>> preparedRequests) {
        Map<WebsocketSession, List<QueuedRequest>> bySession = new LinkedHashMap<>();
        for (PreparedRequest<?> prepared : preparedRequests) {
            WebSocketRequest request = prepared.delegate;
            SendAttempt attempt = request.prepareSend();
            if (attempt != null) {
                bySession.computeIfAbsent(attempt.session(), ignored -> new ArrayList<>())
                        .add(new QueuedRequest(request, attempt.request()));
            }
        }
        bySession.forEach((session, batch) -> {
            try {
                String sessionId = getNegotiatedSessionId(session);
                requestBacklog(sessionId, session).addAllUntracked(
                        batch.stream().map(QueuedRequest::wireRequest).toList());
                batch.forEach(request -> publishRequestMetrics(
                        request.wireRequest(), request.owner().correlationData, sessionId));
            } catch (Throwable failure) {
                batch.forEach(request -> request.owner().failSend(failure));
            }
        });
    }

    private record SendAttempt(WebsocketSession session, Request request) {}
    private record QueuedRequest(WebSocketRequest owner, Request wireRequest) {}

    @SuppressWarnings("unchecked")
    @SneakyThrows
    protected <R extends RequestResult> R sendAndWait(Request request) {
        return (R) send(request).get();
    }

    /** Resolves standalone client defaults once configured at client construction. */
    protected Guarantee resolveGuarantee(Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
    }

    private static void requireConcreteGuarantee(Request request) {
        if (request instanceof Command command && command.getGuarantee() == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("Guarantee.DEFAULT must be resolved before constructing a transport command");
        }
    }

    private WebsocketSession sessionFor(Command command) {
        String routingKey = command.routingKey();
        try {
            return sessionPool.get(routingKey);
        } catch (SessionPool.ClientClosedException failure) {
            if (closedBy != null) {
                closedBy.checkAppend(command);
            }
            throw failure;
        }
    }

    protected CompletableFuture<Void> sendCommand(Command command) {
        return AsyncCompletionScope.register(switch (command.getGuarantee()) {
            case NONE -> {
                sendUntracked(command, captureCorrelationData(), sessionFor(command));
                yield CompletableFuture.completedFuture(null);
            }
            case SENT -> sendAndForget(command);
            case DEFAULT -> throw new IllegalArgumentException(
                    "Guarantee.DEFAULT must be resolved before constructing a transport command");
            default -> sendRequest(command, null).thenApply(r -> null);
        });
    }

    @SneakyThrows
    private CompletableFuture<Void> sendAndForget(Command object) {
        return send(object, captureCorrelationData(), sessionFor(object));
    }

    @SneakyThrows
    private CompletableFuture<Void> send(Request request, Object correlationData,
                                         WebsocketSession session) {
        String sessionId = getNegotiatedSessionId(session);
        try {
            return requestBacklog(sessionId, session).add(request);
        } finally {
            publishRequestMetrics(request, correlationData, sessionId);
        }
    }

    private void sendUntracked(
            Request request, Object correlationData, WebsocketSession session) {
        String sessionId = getNegotiatedSessionId(session);
        requestBacklog(sessionId, session).addUntracked(request);
        publishRequestMetrics(request, correlationData, sessionId);
    }

    private Backlog<Request> requestBacklog(String sessionId, WebsocketSession session) {
        return sessionBacklogs.computeIfAbsent(
                sessionId,
                id -> Backlog.forAsyncConsumer(
                        batch -> sendBatchAsync(batch, session),
                        WEBSOCKET_REQUEST_BATCH_SIZE,
                        ignored -> 1L,
                        Long.MAX_VALUE,
                        1,
                        WEBSOCKET_REQUEST_COLLECTION_DELAY));
    }

    private void publishRequestMetrics(
            Request request, Object correlationData, String sessionId) {
        if (metricsEnabled()) {
            WebsocketMetricDispatch.publish(this, request, applyCorrelationData(metricsMetadata(), correlationData)
                    .with("sessionId", sessionId).with("requestId", request.getRequestId()));
        }
    }

    Object captureCorrelationData() {
        CorrelationDataProvider provider = Fluxzero.getOptionally().map(Fluxzero::correlationDataProvider)
                .orElse(DefaultCorrelationDataProvider.INSTANCE);
        DeserializingMessage current = DeserializingMessage.getCurrent();
        DeserializingMessage trigger = ImmutableRoot.storageRequestTrigger(current);
        if (provider == DefaultCorrelationDataProvider.INSTANCE) {
            return DefaultCorrelationDataProvider.INSTANCE.getCorrelationMetadata(trigger);
        }
        return trigger == current ? provider.getCorrelationData()
                : DeserializingMessage.withCurrent(trigger, provider::getCorrelationData);
    }

    @SuppressWarnings("unchecked")
    static Metadata applyCorrelationData(Metadata metadata, Object correlationData) {
        if (correlationData instanceof Metadata correlationMetadata) {
            return metadata.with(correlationMetadata);
        }
        if (correlationData instanceof Map<?, ?> correlationMap) {
            return metadata.with((Map<String, String>) correlationMap);
        }
        return metadata;
    }

    @SneakyThrows
    private void sendBatch(List<Request> requests, WebsocketSession session) {
        sendBatchAsync(requests, session).join();
    }

    private CompletableFuture<Void> sendBatchAsync(List<Request> requests, WebsocketSession session) {
        int maxBatchSize = Math.max(1, maxRequestBatchSize(requests));
        if (requests.size() > maxBatchSize) {
            CompletableFuture<Void> result = CompletableFuture.completedFuture(null);
            for (int offset = 0; offset < requests.size(); offset += maxBatchSize) {
                List<Request> chunk =
                        requests.subList(
                                offset,
                                Math.min(
                                        requests.size(),
                                        offset + maxBatchSize));
                result = result.thenCompose(ignored -> sendBatchChunkAsync(chunk, session));
            }
            return result;
        }
        return sendBatchChunkAsync(requests, session);
    }

    private CompletableFuture<Void> sendBatchChunkAsync(
            List<Request> requests, WebsocketSession session) {
        FluxzeroJfr.Batch batchEvent = startRequestBatchEvent(requests);
        JsonType object = requests.size() == 1 ? requests.getFirst() : new RequestBatch<>(requests);
        try {
            byte[] bytes = getCompressionAlgorithm(session).compress(transportCodec(session).encode(object));
            if (batchEvent != null) {
                batchEvent.bytes = bytes.length;
            }
            if (session.isOpen()) {
                CompletableFuture<Void> result = sendEncodedBatch(session, object, bytes);
                FluxzeroJfr.finish(batchEvent, null);
                return result;
            } else if (!closed.get()) {
                abort(session, "Channel closed ahead of sending");
            }
            FluxzeroJfr.finish(batchEvent, null);
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) {
            FluxzeroJfr.finish(batchEvent, e);
            if (e instanceof InterruptedException) {
                currentThread().interrupt();
            }
            return handleSendFailure(object, session, e);
        }
    }

    /** Returns the maximum transport chunk for the supplied requests. */
    protected int maxRequestBatchSize(List<Request> requests) {
        return GENERAL_WEBSOCKET_REQUEST_BATCH_SIZE;
    }

    /** Starts an optional request-batch event owned by the concrete protocol client. */
    protected FluxzeroJfr.Batch startRequestBatchEvent(List<Request> requests) {
        return null;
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
        FluxzeroJfr.Batch decodeEvent = FluxzeroJfr.startBatch(
                "sdk.websocket", "decode-result", "RESULT", 0, bytes.length, 0L, 0L);
        long decodeStarted = decodeEvent == null ? 0L : System.nanoTime();
        try {
            byte[] decompressed = getCompressionAlgorithm(session).decompress(bytes);
            value = transportCodec(session).decode(decompressed);
        } catch (Exception e) {
            FluxzeroJfr.finish(decodeEvent, e);
            log(Level.ERROR, "Could not parse input. Expected a {} websocket message.",
                        getTransportFormat(session), e);
            RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
            if (dispatchCapture != null && dispatchCapture.active) {
                dispatchCapture.dispatch = RuntimeIngressController.MessageDispatch.failed(e);
            }
            return;
        }
        List<RequestResult> decodedResults = value instanceof ResultBatch batch
                ? batch.getResults() : List.of((RequestResult) value);
        if (decodeEvent != null) {
            decodeEvent.messageType = jfrResultType(decodedResults);
            decodeEvent.itemCount = decodedResults.size();
            decodeEvent.outputItemCount = decodedResults.size();
            decodeEvent.preparationNanos = System.nanoTime() - decodeStarted;
        }
        FluxzeroJfr.finish(decodeEvent, null);
        long decodedTimestamp = resultDiagnostics.timestamp();
        long decodeDuration = decodeStartedNanos == 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(
                Math.max(0L, resultDiagnostics.monotonicTimestamp() - decodeStartedNanos));
        String sessionId = getNegotiatedSessionId(session);
        List<RequestResult> results = restoreResultContext(decodedResults);
        WebSocketRequest[] receivedRequests = receiveResultContext(results);
        CompletableFuture<Void> preparation = prepareResultGroup(
                results, receivedRequests);
        String batchId = value instanceof ResultBatch ? Fluxzero.generateId() : null;
        long callbackQueuedTimestamp = resultDiagnostics.timestamp();
        RuntimeIngressController.MessageDispatch submission;
        if (results.size() == 1) {
            submission = submitRuntimeResult(sessionId, () -> handlePreparedResult(
                    results.getFirst(), receivedRequests[0], preparation, batchId, sessionId,
                    frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp));
        } else {
            submission = runtimeResultDispatcher.submitStagedIndexed(
                    sessionId, results, (index, result) -> handlePreparedResult(
                            result, receivedRequests[index], preparation, batchId, sessionId,
                            frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp));
        }
        submission.completion().whenComplete((ignored, failure) -> {
            if (failure != null) {
                failReceivedRequests(receivedRequests, 0, receivedRequests.length, failure);
            }
        });
        RuntimeMessageDispatchCapture dispatchCapture = runtimeMessageDispatch.get();
        if (dispatchCapture != null && dispatchCapture.active) {
            dispatchCapture.dispatch = submission;
        }
    }

    private RuntimeIngressController.MessageDispatch submitRuntimeResult(
            String sessionId, Runnable resultCallback) {
        return runtimeResultDispatcher.submitStaged(sessionId, resultCallback);
    }

    private void handlePreparedResult(
            RequestResult result, WebSocketRequest request, CompletableFuture<Void> preparation,
            String batchId, String sessionId, WebsocketResultDiagnostics.FrameTiming frameTiming,
            long decodedTimestamp, long decodeDuration, long callbackQueuedTimestamp) {
        FluxzeroJfr.Batch callbackEvent = FluxzeroJfr.startBatch(
                "sdk.websocket", "result-callback", "RESULT", 1, 0L, 0L, 0L);
        long callbackStarted = callbackEvent == null ? 0L : System.nanoTime();
        ResultHandlingContext context = resultHandlingContext.get();
        if (context == null) {
            context = new ResultHandlingContext();
            resultHandlingContext.set(context);
        }
        context.result = result;
        context.request = request;
        Throwable failure = null;
        try {
            preparation.join();
            handleResult(
                    result, batchId, sessionId,
                    resultDiagnostics.resultTiming(
                            frameTiming, decodedTimestamp, decodeDuration, callbackQueuedTimestamp,
                            resultDiagnostics.timestamp()));
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            context.result = null;
            context.request = null;
            if (callbackEvent != null) {
                callbackEvent.callbackNanos = System.nanoTime() - callbackStarted;
            }
            FluxzeroJfr.finish(callbackEvent, failure);
        }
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

    /** Classifies decoded results for optional protocol-specific JFR diagnostics. */
    protected String jfrResultType(List<RequestResult> results) {
        return "RESULT";
    }

    private CompletableFuture<Void> prepareResultGroup(
            List<RequestResult> results,
            WebSocketRequest[] requests) {
        List<Object> contexts = new ArrayList<>(requests.length);
        for (WebSocketRequest request : requests) {
            contexts.add(request == null ? null : request.resultContext);
        }
        try {
            return Objects.requireNonNull(
                    prepareResults(results, contexts),
                    "Result preparation returned null");
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Allows a specialized client to complete request-owned work for a decoded result group before individual request
     * futures are released.
     */
    protected CompletableFuture<Void> prepareResults(
            List<RequestResult> results,
            List<Object> requestContexts) {
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Restores request-owned context that a specialized compact response deliberately omits from the wire.
     */
    protected List<RequestResult> restoreResultContext(
            List<RequestResult> results) {
        return results;
    }

    /**
     * Restores context from the request that belongs to a decoded result before grouped result preparation starts.
     */
    protected void restoreResultContext(
            RequestResult result, Request request) {
    }

    /** Returns the still-outstanding request for a decoded response, or {@code null} when it is no longer pending. */
    protected Request outstandingRequest(long requestId) {
        WebSocketRequest request = requests.get(requestId);
        return request == null ? null : request.request;
    }

    protected void handleResult(RequestResult result, String batchId, String sessionId) {
        handleResult(result, batchId, sessionId, WebsocketResultDiagnostics.ResultTiming.none());
    }

    protected void handleResult(RequestResult result, String batchId, String sessionId,
                                WebsocketResultDiagnostics.ResultTiming clientResultTiming) {
        try {
            ResultHandlingContext context = resultHandlingContext.get();
            WebSocketRequest webSocketRequest = context != null
                    && context.result == result
                    ? context.request
                    : requests.remove(result.getRequestId());
            if (webSocketRequest == null) {
                log(Level.WARN, "Could not find outstanding read request for id {}", result.getRequestId());
            } else {
                try {
                    if (metricsEnabled()) {
                        publishResultMetrics(
                                result, batchId, sessionId, clientResultTiming, webSocketRequest);
                    }
                } finally {
                    if (result instanceof ErrorResult e) {
                        webSocketRequest.result.completeExceptionally(
                                new ServiceException(e.getMessage(), e.getModelHistoryUnavailable()));
                    } else {
                        webSocketRequest.result.complete(result);
                    }
                }
            }
        } catch (Throwable e) {
            log(Level.ERROR, "Failed to handle result {}", result, e);
        }
    }

    private WebSocketRequest[] receiveResultContext(
            List<RequestResult> results) {
        WebSocketRequest[] result = new WebSocketRequest[results.size()];
        for (int index = 0; index < results.size(); index++) {
            result[index] = receiveResultContext(
                    results.get(index));
        }
        return result;
    }

    private WebSocketRequest receiveResultContext(
            RequestResult result) {
        WebSocketRequest request = requests.remove(
                result.getRequestId());
        restoreResultContext(
                result,
                request == null ? null : request.request);
        return request;
    }

    private void failReceivedRequests(
            WebSocketRequest[] receivedRequests,
            int start, int end, Throwable failure) {
        for (int index = start; index < end; index++) {
            failReceivedRequest(
                    receivedRequests[index], failure);
        }
    }

    private void failReceivedRequest(
            WebSocketRequest request,
            Throwable failure) {
        if (request != null) {
            request.result.completeExceptionally(
                    failure instanceof java.util.concurrent.CompletionException
                    && failure.getCause() != null
                            ? failure.getCause() : failure);
        }
    }

    private final class ResultHandlingContext {
        private RequestResult result;
        private WebSocketRequest request;
    }

    private void publishResultMetrics(
            RequestResult result,
            String batchId,
            String sessionId,
            WebsocketResultDiagnostics.ResultTiming clientResultTiming,
            WebSocketRequest webSocketRequest) {
        Metadata baseMetadata = metricsMetadata()
                .with("requestId", webSocketRequest.request.getRequestId(),
                      "msDuration", currentTimeMillis() - webSocketRequest.sendTimestamp)
                .with("requestSentTimestamp", webSocketRequest.sendTimestamp)
                .with("resultType", result.getClass().getSimpleName(),
                      "requestType", webSocketRequest.request.getClass().getSimpleName())
                .with(resultDiagnostics.metadata(result, clientResultTiming));
        Metadata metadata = applyCorrelationData(baseMetadata, webSocketRequest.correlationData)
                .with("batchId", batchId)
                .with("sessionId", sessionId)
                .with("request", metricOf(webSocketRequest.request));
        Fluxzero.getOptionally().or(() -> ofNullable(webSocketRequest.fluxzero))
                .ifPresent(fc -> fc.execute(f -> ofNullable(webSocketRequest.adhocMetricsInterceptor)
                        .ifPresentOrElse(
                                i -> AdhocDispatchInterceptor.runWithAdhocInterceptor(
                                        () -> tryPublishMetrics(result, metadata), i,
                                        METRICS),
                                () -> tryPublishMetrics(result, metadata))));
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

    /**
     * Acknowledges the session's pong and dispatches the configured pong handling through the result-callback
     * execution path.
     */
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
        closeWithTimeout(session, closeReason);
    }

    private void closeWithTimeout(WebsocketSession session, WebsocketCloseReason closeReason) {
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
        Backlog<Request> backlog;
        synchronized (sessionBacklogs) {
            backlog = sessionBacklogs.remove(sessionId);
        }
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
                closedBy = AutomaticMetrics.Shutdown.current();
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

    private static void publishCorrelatedMetric(Object metric, Metadata metadata) {
        DeserializingMessage current = DeserializingMessage.getCurrent();
        DeserializingMessage trigger = ImmutableRoot.storageRequestTrigger(current);
        if (trigger == current) {
            publishMetrics(metric, metadata);
        } else {
            // Metric dispatch also adds correlation metadata, so it must see the same trigger as capture.
            DeserializingMessage.withCurrent(trigger, () -> {
                publishMetrics(metric, metadata);
                return null;
            });
        }
    }

    private Object metricOf(JsonType message) {
        Object metric = message.toMetric();
        return !modelIdentifierMetricsEnabled && metric instanceof ModelIdentifierMetric named
                ? named.withoutModelIdentifiers() : metric;
    }

    protected void tryPublishMetrics(JsonType message, Metadata metadata) {
        if (!metricsEnabled()) {
            return;
        }
        try {
            Object metric = metricOf(message);
            if (metric != null) {
                WebsocketMetricDispatch.prepare(message, metadata, metric);
                Fluxzero.getOptionally().ifPresentOrElse(
                        f -> publishCorrelatedMetric(metric, metadata),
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

    private boolean metricsEnabled() {
        return allowMetrics && !clientConfig.isDisableMetrics() && !closed.get();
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
        private final Object correlationData;
        private final DispatchInterceptor adhocMetricsInterceptor;
        private final Fluxzero fluxzero;
        private final Object resultContext;
        private final WebsocketSession initialSession;
        private final AtomicBoolean sent = new AtomicBoolean();
        private volatile String sessionId;
        private volatile long sendTimestamp;

        @SuppressWarnings("unchecked")
        protected <T extends RequestResult> CompletableFuture<T> send() {
            SendAttempt attempt = prepareSend();
            if (attempt == null) {
                return (CompletableFuture<T>) result;
            }
            try {
                if (initialSession == null) {
                    AbstractWebsocketClient.this.sendUntracked(attempt.request(), correlationData, attempt.session());
                } else if (!enqueueSelected(attempt)) {
                    // The peer disappeared before admission. Re-adapt once on an ordinary session.
                    SendAttempt fallback = prepareSend();
                    if (fallback != null && !enqueueSelected(fallback)) {
                        failSend(new IllegalStateException("Websocket closed before read admission"));
                    }
                }
            } catch (Exception e) {
                failSend(e);
            }
            return (CompletableFuture<T>) result;
        }

        private boolean enqueueSelected(SendAttempt attempt) {
            // Pair registration and queue admission with handleClose. Never open a connection under this lock.
            synchronized (sessionBacklogs) {
                if (closed.get() || !attempt.session().isOpen()
                    || !SessionPool.retainUntil(attempt.session(), result)) {
                    return false;
                }
                register(attempt.session());
                requestBacklog(sessionId, attempt.session()).addUntracked(attempt.request());
            }
            publishRequestMetrics(attempt.request(), correlationData, sessionId);
            return true;
        }

        private SendAttempt prepareSend() {
            boolean previouslySent = sent.getAndSet(true);
            if (previouslySent && request instanceof RetryAwareRequest retryAware) {
                retryAware.markPossibleDuplicate();
            }
            WebsocketSession session;
            try {
                session = !previouslySent && initialSession != null && initialSession.isOpen() ? initialSession
                        : request instanceof Command c ? sessionPool.get(c.routingKey()) : sessionPool.get();
            } catch (SessionPool.ClientClosedException e) {
                result.completeExceptionally(e);
                return null;
            } catch (Exception e) {
                if (!closed.get()) {
                    log(Level.ERROR, "Failed to get websocket session to send request {}", request, e);
                }
                result.completeExceptionally(e);
                return null;
            }
            Request sessionRequest;
            try {
                RequestResult local = localResponseForSession(request, session);
                if (local != null) {
                    requests.remove(request.getRequestId(), this);
                    result.complete(local);
                    return null;
                }
                sessionRequest = adaptRequestForSession(request, session);
            } catch (Throwable failure) {
                failSend(failure);
                return null;
            }
            if (initialSession == null) {
                register(session);
            }
            return new SendAttempt(session, sessionRequest);
        }

        private void register(WebsocketSession session) {
            this.sessionId = getNegotiatedSessionId(session);
            requests.put(request.getRequestId(), this);
            sendTimestamp = System.currentTimeMillis();
        }

        private void failSend(Throwable failure) {
            requests.remove(request.getRequestId(), this);
            result.completeExceptionally(failure);
        }
    }

    protected final class PreparedRequest<R extends RequestResult> {
        private final WebSocketRequest delegate;

        private PreparedRequest(WebSocketRequest delegate) {
            this.delegate = delegate;
        }

        /**
         * Returns the prepared request's result future.
         */
        @SuppressWarnings("unchecked")
        public CompletableFuture<R> result() {
            return (CompletableFuture<R>) delegate.result;
        }

        /**
         * Marks the prepared request's send as failed with the supplied cause.
         */
        public void fail(Throwable failure) {
            delegate.failSend(failure);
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
        return createConnectionSetup(clientConfig, replacedSessionId, transportMetricsEnabled, false);
    }

    /** Whether the client accepts mixed tracking result batches on this connection. */
    protected boolean supportsMixedTrackingResults() {
        return false;
    }

    private static ConnectionSetup createConnectionSetup(ClientConfig clientConfig, String replacedSessionId,
                                                          boolean transportMetricsEnabled, boolean mixedResults) {
        ClientHandshakeConfigurator configurator = new ClientHandshakeConfigurator(
                WebSocketCapabilities.newShortSessionId(), clientConfig, replacedSessionId);
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        configurator.beforeRequest(headers);
        if (mixedResults) {
            headers.put(WebSocketCapabilities.MIXED_TRACKING_RESULTS_HEADER, List.of("1"));
        }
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

    static boolean modelIdentifierMetricsEnabled(PropertySource propertySource) {
        String configured = propertySource.get(MODEL_IDENTIFIER_METRICS_ENABLED_PROPERTY);
        return configured == null || configured.isBlank() || Boolean.parseBoolean(configured.trim());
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

    private record TransportCodecKey(WebSocketTransportFormat format, boolean routedEnvelopes) {}

    protected WebSocketTransportCodec transportCodec(WebsocketSession session) {
        boolean routed = (boolean) session.getUserProperties().computeIfAbsent(
                "fluxzero.routedEnvelopes", ignored -> WebSocketCapabilities.supportsRoutedEnvelopes(session.getHandshakeResponseHeaders()));
        var key = new TransportCodecKey(getTransportFormat(session), routed);
        return transportCodecs.computeIfAbsent(key, value -> WebSocketTransportCodecs.forFormat(
                value.format(), objectMapper, payloadCodecs(), value.routedEnvelopes()));
    }

    /** Returns compact payload codecs owned by this concrete protocol client. */
    protected List<? extends WebSocketPayloadCodec> payloadCodecs() {
        return List.of();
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

        /**
         * Adds session identity, replacement identity, SDK version, and supported transport and Model capabilities
         * to the outgoing handshake headers.
         */
        public void beforeRequest(Map<String, List<String>> headers) {
            headers.put(WebSocketCapabilities.CLIENT_SESSION_ID_HEADER, new ArrayList<>(List.of(clientSessionId)));
            if (replacedSessionId != null && !replacedSessionId.isBlank()) {
                headers.put(WebSocketCapabilities.REPLACES_SESSION_ID_HEADER,
                            new ArrayList<>(List.of(replacedSessionId)));
            }
            SdkVersion.version().ifPresent(sdkVersion ->
                                                   headers.put(WebSocketCapabilities.CLIENT_SDK_VERSION_HEADER,
                                                               new ArrayList<>(List.of(sdkVersion))));
            headers.put(WebSocketCapabilities.SUPPORTED_DOCUMENT_COMPRESSION_HEADER, new ArrayList<>(List.of("ZSTD,LZ4,NONE")));
            WebSocketCapabilities.asHeaders(clientConfig.getSupportedCompressionAlgorithms()).forEach(
                    (name, values) -> headers.put(name, new ArrayList<>(values)));
            headers.put(WebSocketCapabilities.MESSAGE_ENVELOPE_VERSION_HEADER, new ArrayList<>(List.of("2")));
            headers.put(WebSocketCapabilities.SUPPORTS_MIXED_MODEL_EVENT_BLOCKS_HEADER,
                        new ArrayList<>(List.of("true")));
            headers.put(WebSocketCapabilities.SUPPORTED_MODEL_MEMBERSHIP_VERSIONS_HEADER,
                        new ArrayList<>(List.of("8,7")));
            WebSocketCapabilities.asTransportHeaders(clientConfig.getSupportedTransportFormats()).forEach(
                    (name, values) -> headers.put(name, new ArrayList<>(values)));
        }

        /**
         * Records the Runtime session identity, version, and negotiated compression and transport format from the
         * response headers; missing selections remain null.
         */
        public void afterResponse(Map<String, List<String>> headers) {
            runtimeSessionId = WebSocketCapabilities.getRuntimeSessionId(headers).orElse(null);
            runtimeVersion = WebSocketCapabilities.getRuntimeVersion(headers).orElse(null);
            selectedCompressionAlgorithm =
                    WebSocketCapabilities.getSelectedCompressionAlgorithm(headers).orElse(null);
            selectedTransportFormat = WebSocketCapabilities.getSelectedTransportFormat(headers).orElse(null);
        }
    }

}
