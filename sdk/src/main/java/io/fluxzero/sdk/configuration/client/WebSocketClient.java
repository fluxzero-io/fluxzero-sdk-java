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

package io.fluxzero.sdk.configuration.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.common.websocket.AbstractWebsocketClient;
import io.fluxzero.sdk.common.websocket.ConnectionMonitor;
import io.fluxzero.sdk.common.websocket.WebsocketSession;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.WebSocketEventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.keyvalue.client.WebsocketKeyValueClient;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.persisting.search.client.WebSocketSearchClient;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.scheduling.client.WebsocketSchedulingClient;
import io.fluxzero.sdk.tracking.client.CachingTrackingClient;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.client.WebsocketTrackingClient;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Builder.Default;
import lombok.Getter;
import lombok.NonNull;
import lombok.Value;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.fluxzero.common.serialization.compression.CompressionAlgorithm.ZSTD;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.BINARY;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.CBOR;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.JSON;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.eventSourcingUrl;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.gatewayUrl;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.keyValueUrl;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.schedulingUrl;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.searchUrl;
import static io.fluxzero.sdk.common.websocket.ServiceUrlBuilder.trackingUrl;
import static io.fluxzero.sdk.configuration.ApplicationProperties.createClientId;
import static io.fluxzero.sdk.configuration.ApplicationProperties.defaultsVersionAtLeast;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getFirstAvailableProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getIntegerProperty;
import static java.util.stream.Collectors.toMap;

/**
 * A {@link Client} implementation that connects to the Fluxzero Runtime using WebSocket connections.
 * <p>
 * This client enables full integration with the Fluxzero Runtime by delegating all gateway, tracking, and subsystem
 * communication to remote endpoints defined by the {@link ClientConfig}. It is typically used in production and testing
 * environments where communication with the Fluxzero Runtime is required.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * WebSocketClient client = WebSocketClient.newInstance(
 *     WebSocketClient.ClientConfig.builder()
 *         .runtimeBaseUrl("wss://my.fluxzero.host")
 *         .name("my-service")
 *         .build());
 * Fluxzero fluxzero = Fluxzero.builder().build(client);
 * }</pre>
 *
 * @see io.fluxzero.sdk.configuration.DefaultFluxzero#builder()
 * @see Client
 * @see LocalClient for an in-memory alternative
 */
public class WebSocketClient extends AbstractClient {

    @Getter
    private final ClientConfig clientConfig;

    @Getter(AccessLevel.PRIVATE)
    private final WebSocketClient applicationClient;

    protected WebSocketClient(ClientConfig clientConfig, WebSocketClient applicationClient) {
        this.clientConfig = Objects.requireNonNull(clientConfig, "clientConfig");
        this.clientConfig.validateRuntimeWebSocketCapacity();
        this.applicationClient = applicationClient;
    }

    /**
     * Creates a WebSocket client using the supplied connection configuration.
     */
    public static WebSocketClient newInstance(ClientConfig clientConfig) {
        return new WebSocketClient(clientConfig, null);
    }

    private final AtomicBoolean shutdownStarted = new AtomicBoolean();

    @Override
    public void prepareShutdown() {
        synchronized (shutdownStarted) {
            shutdownStarted.set(true);
        }
    }

    /** Whether this client or its owning application has started controlled shutdown. */
    public boolean isShuttingDown() {
        return shutdownStarted.get() || applicationClient != null && applicationClient.isShuttingDown();
    }

    private final Object namespaceClientLock = new Object();
    private WebsocketNamespaceClient namespaceClient;
    private boolean namespaceDiscoveryClosed;

    @Override
    public CompletableFuture<List<String>> getNamespaces() {
        if (applicationClient != null) {
            return applicationClient.getNamespaces();
        }
        WebsocketNamespaceClient discovery;
        synchronized (namespaceClientLock) {
            if (namespaceDiscoveryClosed) {
                return CompletableFuture.failedFuture(new IllegalStateException("Client is shut down"));
            }
            if (namespaceClient == null) {
                namespaceClient = new WebsocketNamespaceClient(this);
            }
            discovery = namespaceClient;
        }
        return discovery.getNamespaces();
    }

    @Override
    public void shutDown() {
        io.fluxzero.common.ObjectUtils.tryRun(this::prepareShutdown);
        WebsocketNamespaceClient discovery;
        synchronized (namespaceClientLock) {
            namespaceDiscoveryClosed = true;
            discovery = namespaceClient;
        }
        try {
            if (discovery != null) {
                discovery.close();
            }
        } finally {
            super.shutDown();
        }
    }

    @Override
    public String name() {
        return clientConfig.getName();
    }

    @Override
    public String id() {
        return clientConfig.getId();
    }

    @Override
    public String applicationId() {
        return clientConfig.getApplicationId();
    }

    @Override
    public String namespace() {
        return clientConfig.getNamespace();
    }

    @Override
    protected Client createForNamespace(String namespace) {
        if (Objects.equals(namespace(), namespace)) {
            return this;
        }
        var applicationClient = getApplicationClient();
        if (applicationClient != null) {
            return namespace == null ? applicationClient : applicationClient.forNamespace(namespace);
        }
        if (namespace == null) {
            return this;
        }
        return registerNamespaceClient(
                new WebSocketClient(getClientConfig().toBuilder().namespace(namespace).build(), this));
    }

    /**
     * Keeps the append route for this client, message type and optional topic connected even when idle.
     * Supply a topic for CUSTOM and DOCUMENT and null for other message types.
     * The listener receives an initial snapshot and ordered changes on a worker without inherited thread locals.
     * Registrations share the same pool slots.
     * The callback should return promptly. While a listener is busy, a burst of pending transitions can be
     * coalesced to the latest state. Cancelling discards pending callbacks and releases the observation.
     * An invocation already in progress may finish. Application requests keep their own delivery and timeout contracts.
     */
    public ConnectionMonitor monitorPublishing(MessageType type, String topic, Consumer<Boolean> listener) {
        synchronized (shutdownStarted) {
            Objects.requireNonNull(listener, "listener");
            requireActiveTransport();
            return transport(getGatewayClient(type, topic)).maintainConnections(type.name(), listener);
        }
    }

    /**
     * Keeps all slots used by round-robin tracking reads connected and reports true when all are available.
     * Includes cached tracking clients. Optional replay sessions are excluded.
     * Topic selection, callback delivery and cancellation follow {@link #monitorPublishing}.
     */
    public ConnectionMonitor monitorTracking(MessageType type, String topic, Consumer<Boolean> listener) {
        synchronized (shutdownStarted) {
            Objects.requireNonNull(listener, "listener");
            requireActiveTransport();
            validateTopic(type, topic);
            TrackingClient tracking = getTrackingClient(type, topic);
            while (tracking instanceof CachingTrackingClient cache) { tracking = cache.getDelegate(); }
            return transport(tracking).maintainConnections(null, listener);
        }
    }

    private void requireActiveTransport() {
        if (isShuttingDown()) { throw new IllegalStateException("WebSocket client is shutting down"); }
    }

    private static AbstractWebsocketClient transport(Object client) {
        if (client instanceof AbstractWebsocketClient transport) { return transport; }
        throw new UnsupportedOperationException("Availability requires a WebSocket transport");
    }

    @Override
    protected GatewayClient createGatewayClient(MessageType messageType, String topic) {
        return new WebsocketGatewayClient(gatewayUrl(messageType, topic, clientConfig), this, messageType, topic);
    }

    @Override
    protected TrackingClient createTrackingClient(MessageType messageType, String topic) {
        TrackingClientConfig trackingConfig = clientConfig.getTrackingConfigs().get(messageType);
        WebsocketTrackingClient wsClient =
                new WebsocketTrackingClient(trackingUrl(messageType, topic, clientConfig), this, messageType, topic);
        return trackingConfig.getCacheSize() > 0
                ? new CachingTrackingClient(wsClient, trackingConfig.getCacheSize()) : wsClient;
    }

    @Override
    protected EventStoreClient createEventStoreClient() {
        return new WebSocketEventStoreClient(eventSourcingUrl(clientConfig), this);
    }

    @Override
    protected SchedulingClient createSchedulingClient() {
        return new WebsocketSchedulingClient(schedulingUrl(clientConfig), this);
    }

    @Override
    protected KeyValueClient createKeyValueClient() {
        return new WebsocketKeyValueClient(keyValueUrl(clientConfig), this);
    }

    @Override
    protected SearchClient createSearchClient() {
        return new WebSocketSearchClient(searchUrl(clientConfig), this);
    }

    /**
     * Configuration class for creating a {@link WebSocketClient}.
     * <p>
     * This configuration defines identifiers, service URLs, compression settings, and session allocations for various
     * message types. It is immutable and can be modified fluently via its {@code #toBuilder()} method.
     */
    @Value
    @Builder(toBuilder = true)
    public static class ClientConfig {
        /**
         * Concrete DEFAULT guarantee for direct client calls. Application gateways pass their own resolved policy.
         * Configured by {@code fluxzero.publishing.defaultGuarantee} ({@code FLUXZERO_PUBLISHING_DEFAULT_GUARANTEE}).
         */
        @Default
        Guarantee defaultGuarantee = ApplicationProperties.getDefaultDeliveryGuarantee(DefaultPropertySource.getInstance());

        static final int DEFAULT_MAX_IN_FLIGHT_WEBSOCKET_BYTES = 16 * 1024 * 1024;
        static final String MAX_IN_FLIGHT_WEBSOCKET_BYTES_PROPERTY = "FLUXZERO_MAX_IN_FLIGHT_WEBSOCKET_BYTES";
        static final int DEFAULT_MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES = 3;
        static final int DEFAULT_MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS = 8;
        static final int DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES = 128;
        static final long DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES = 64L * 1024 * 1024;
        static final long DEFAULT_AGGREGATE_HISTORY_MAX_FETCH_BYTES = 100L * 1024 * 1024;
        static final String AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY =
                "fluxzero.eventsourcing.maxFetchBytes";
        static final String EVENT_REPLAY_SESSIONS_PROPERTY = "fluxzero.tracking.event.replaySessions";
        static final LocalDate AGGREGATE_HISTORY_MAX_FETCH_BYTES_DEFAULTS_VERSION = LocalDate.of(2026, 9, 10);
        static final String MAX_CONCURRENT_RUNTIME_MESSAGES_PROPERTY =
                "fluxzero.runtime.ingress.maxConcurrency";
        static final String MAX_RETAINED_RUNTIME_MESSAGES_PROPERTY =
                "fluxzero.runtime.ingress.maxRetainedMessages";
        static final String MAX_RETAINED_RUNTIME_BYTES_PROPERTY =
                "fluxzero.runtime.ingress.maxRetainedBytes";
        static final String MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS_PROPERTY =
                "fluxzero.runtime.ingress.maxCompletionConcurrency";
        static final String RUNTIME_INGRESS_STALL_CLOSE_TIMEOUT_PROPERTY =
                "fluxzero.runtime.ingress.stallCloseTimeout";
        static final String MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_ALIAS =
                "fluxzero.websocket.runtime.maxConcurrency";
        static final String MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_ALIAS =
                "fluxzero.websocket.runtime.maxRetainedMessages";
        static final String MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_ALIAS =
                "fluxzero.websocket.runtime.maxRetainedBytes";
        static final String MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY =
                "FLUXZERO_WEBSOCKET_RUNTIME_MAX_CONCURRENCY";
        static final String MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY =
                "FLUXZERO_WEBSOCKET_RUNTIME_MAX_RETAINED_MESSAGES";
        static final String MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_PROPERTY =
                "FLUXZERO_WEBSOCKET_RUNTIME_MAX_RETAINED_BYTES";

        /**
         * Creates a configuration whose property-backed defaults are resolved from the supplied application-local
         * source. The source must contain the required Runtime base URL and application name. Use {@code toBuilder()}
         * to apply programmatic overrides to the result.
         */
        public static ClientConfig fromProperties(PropertySource propertySource) {
            Objects.requireNonNull(propertySource, "propertySource");
            PropertySource source = propertySource instanceof DecryptingPropertySource
                    ? propertySource : new DecryptingPropertySource(propertySource);
            return builder()
                    .defaultGuarantee(ApplicationProperties.getDefaultDeliveryGuarantee(source))
                    .runtimeBaseUrl(Objects.requireNonNull(
                            firstProperty(source, "fluxzero.base-url", "FLUXZERO_BASE_URL", "flux.base-url",
                                    "FLUX_BASE_URL"),
                            "Property FLUXZERO_BASE_URL is required"))
                    .name(Objects.requireNonNull(
                            firstProperty(source, "fluxzero.application.name", "FLUXZERO_APPLICATION_NAME",
                                    "flux.application.name", "FLUX_APPLICATION_NAME"),
                            "Property FLUXZERO_APPLICATION_NAME is required"))
                    .applicationId(firstProperty(source, "fluxzero.application.id", "FLUXZERO_APPLICATION_ID",
                            "flux.application.id", "FLUX_APPLICATION_ID"))
                    .id(createClientId(source))
                    .maxInFlightWebSocketBytes(firstIntegerProperty(
                            source, DEFAULT_MAX_IN_FLIGHT_WEBSOCKET_BYTES, "fluxzero.max-in-flight-websocket-bytes",
                                    MAX_IN_FLIGHT_WEBSOCKET_BYTES_PROPERTY))
                    .maxConcurrentRuntimeWebSocketMessages(firstIntegerProperty(
                            source, DEFAULT_MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES,
                            MAX_CONCURRENT_RUNTIME_MESSAGES_PROPERTY, MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_ALIAS,
                            MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY))
                    .maxRetainedRuntimeWebSocketMessages(firstIntegerProperty(
                            source, DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES,
                            MAX_RETAINED_RUNTIME_MESSAGES_PROPERTY, MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_ALIAS,
                            MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY))
                    .maxRetainedRuntimeWebSocketBytes(firstLongProperty(
                            source, DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES,
                            MAX_RETAINED_RUNTIME_BYTES_PROPERTY, MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_ALIAS,
                            MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_PROPERTY))
                    .maxConcurrentRuntimeResultCompletions(firstIntegerProperty(
                            source, DEFAULT_MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS,
                            MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS_PROPERTY))
                    .runtimeIngressStallCloseTimeout(firstDurationProperty(
                            source, Duration.ZERO, RUNTIME_INGRESS_STALL_CLOSE_TIMEOUT_PROPERTY))
                    .trackingConfigs(defaultTrackingSessions(source))
                    .aggregateHistoryMaxFetchBytes(defaultAggregateHistoryMaxFetchBytes(source))
                    .namespace(firstProperty(source, "fluxzero.namespace", "FLUXZERO_NAMESPACE", "fluxzero.project.id",
                            "FLUXZERO_PROJECT_ID", "flux.project.id", "FLUX_PROJECT_ID"))
                    .build();
        }

        /**
         * The base URL for all Fluxzero Runtime services, typically starting with {@code wss://}. Defaults to {@code fluxzero.base-url}
         * ({@code FLUXZERO_BASE_URL}); legacy {@code FLUX_BASE_URL} remains supported.
         */
        @Default
        @NonNull
        String runtimeBaseUrl = getFirstAvailableProperty("fluxzero.base-url", "FLUXZERO_BASE_URL", "flux.base-url",
                "FLUX_BASE_URL");

        /**
         * The name of the application. Defaults to {@code fluxzero.application.name} ({@code FLUXZERO_APPLICATION_NAME}).
         */
        @Default
        @NonNull
        String name = getFirstAvailableProperty("fluxzero.application.name", "FLUXZERO_APPLICATION_NAME",
                "flux.application.name", "FLUX_APPLICATION_NAME");

        /**
         * The application identifier. May be {@code null} if not explicitly configured. Defaults to property
         * {@code fluxzero.application.id} ({@code FLUXZERO_APPLICATION_ID}).
         */
        @Default
        String applicationId = getFirstAvailableProperty("fluxzero.application.id", "FLUXZERO_APPLICATION_ID",
                "flux.application.id", "FLUX_APPLICATION_ID");

        /**
         * A unique ID for this client instance. Defaults to {@code fluxzero.client.id} ({@code FLUXZERO_CLIENT_ID}) when configured. Otherwise a
         * random UUID is generated, prefixed with {@code FLUXZERO_TASK_ID} when that task identity is available.
         * Namespace-specific clients and reconnecting websocket sessions retain the same ID.
         */
        @NonNull
        @Default
        String id = createClientId();

        /**
         * Ordered list of compression algorithms the client supports for websocket communication, with the preferred
         * algorithm first. Defaults to ZSTD and requires a ZSTD-capable Runtime. Should not be empty.
         */
        @Default
        List<CompressionAlgorithm> supportedCompressionAlgorithms = List.of(ZSTD);

        /**
         * Ordered list of websocket transport formats the client supports, with the preferred format first.
         * <p>
         * {@link WebSocketTransportFormat#CBOR} keeps {@code byte[]} payloads as native binary values.
         * {@link WebSocketTransportFormat#JSON} remains the compatibility fallback for older runtimes.
         */
        @Default
        List<WebSocketTransportFormat> supportedTransportFormats = List.of(BINARY, CBOR, JSON);

        /**
         * Maximum number of encoded websocket bytes that may be in-flight per client before senders apply backpressure.
         * Configured by {@code fluxzero.max-in-flight-websocket-bytes} ({@code FLUXZERO_MAX_IN_FLIGHT_WEBSOCKET_BYTES});
         * defaults to 16 MiB when unset.
         */
        @Default
        int maxInFlightWebSocketBytes = getIntegerProperty("fluxzero.max-in-flight-websocket-bytes",
                DEFAULT_MAX_IN_FLIGHT_WEBSOCKET_BYTES, MAX_IN_FLIGHT_WEBSOCKET_BYTES_PROPERTY);

        /**
         * Maximum number of complete SDK runtime messages decoded or waiting for bounded result-dispatcher admission
         * concurrently per WebSocket session.
         * Defaults to {@code fluxzero.runtime.ingress.maxConcurrency}, its legacy WebSocket aliases, or {@code 3}
         * when unset. This limit does not serialize result completions; configure
         * {@link #maxConcurrentRuntimeResultCompletions} separately for that.
         */
        @Default
        int maxConcurrentRuntimeWebSocketMessages = firstIntegerProperty(
                DEFAULT_MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES, MAX_CONCURRENT_RUNTIME_MESSAGES_PROPERTY,
                MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_ALIAS,
                MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY);

        /**
         * Maximum number of SDK runtime messages retained per WebSocket session across fragment assembly, compressed
         * pending work, decode/admission and admitted functional processing. Defaults to
         * {@code fluxzero.runtime.ingress.maxRetainedMessages}, its legacy WebSocket aliases, or {@code 128} when
         * unset.
         */
        @Default
        int maxRetainedRuntimeWebSocketMessages = firstIntegerProperty(
                DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES, MAX_RETAINED_RUNTIME_MESSAGES_PROPERTY,
                MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_ALIAS,
                MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY);

        /**
         * Maximum compressed wire bytes retained by the SDK runtime-data dispatcher per WebSocket session. A single
         * larger message may proceed while it is the only retained message. Defaults to
         * {@code fluxzero.runtime.ingress.maxRetainedBytes}, its legacy WebSocket aliases, or 64 MiB when unset.
         */
        @Default
        long maxRetainedRuntimeWebSocketBytes = firstLongProperty(
                DEFAULT_MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES, MAX_RETAINED_RUNTIME_BYTES_PROPERTY,
                MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_ALIAS,
                MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_PROPERTY);

        /**
         * Maximum number of runtime request results whose SDK completion logic and synchronous customer future
         * continuations may run concurrently per client. Large result batches are submitted incrementally and share
         * this bound with individual responses. Each admitted completion runs on its own virtual thread. Defaults to
         * {@code fluxzero.runtime.ingress.maxCompletionConcurrency}, or {@code 8} when unset.
         */
        @Default
        int maxConcurrentRuntimeResultCompletions = firstIntegerProperty(
                DEFAULT_MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS,
                MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS_PROPERTY);

        /**
         * Optional duration without functional runtime-ingress completion after which a locally stalled session is
         * closed. {@link Duration#ZERO} (the default) disables stall-triggered close; local backpressure itself never
         * closes a healthy session. The property value uses ISO-8601 duration syntax, for example {@code PT30S}.
         */
        @Default
        Duration runtimeIngressStallCloseTimeout = firstDurationProperty(
                Duration.ZERO, RUNTIME_INGRESS_STALL_CLOSE_TIMEOUT_PROPERTY);

        /**
         * Maximum payload bytes per physical WebSocket binary frame. Larger logical Fluxzero messages are sent with
         * native WebSocket continuation frames while preserving per-session ordering.
         */
        @Default
        int maxWebSocketFragmentBytes = WebsocketSession.DEFAULT_MAX_BINARY_FRAGMENT_BYTES;

        /**
         * Maximum time a websocket send operation may remain incomplete before the session is considered broken.
         * A non-positive value disables send timeouts.
         */
        @Default
        Duration webSocketSendTimeout = Duration.ofSeconds(30);

        /**
         * Returns the most preferred compression algorithm supported by the client.
         */
        @NonNull
        public CompressionAlgorithm getPreferredCompressionAlgorithm() {
            return supportedCompressionAlgorithms.getFirst();
        }

        /**
         * Number of WebSocket sessions allocated for the event sourcing subsystem. Defaults to {@code 2}.
         */
        @Default
        int eventSourcingSessions = 2;

        /**
         * Maximum cumulative serialized event-payload bytes requested per aggregate-history page. {@code 0} disables
         * the byte limit. Compatibility defaults leave this disabled; {@code fluxzero.defaults.version >= 2026.09.10}
         * defaults it to 100 MiB. Configure {@code fluxzero.eventsourcing.maxFetchBytes} or this builder field to
         * override either default explicitly.
         */
        @Default
        long aggregateHistoryMaxFetchBytes = defaultAggregateHistoryMaxFetchBytes();

        /**
         * Number of WebSocket sessions allocated for the key-value store subsystem. Defaults to {@code 2}.
         */
        @Default
        int keyValueSessions = 2;

        /**
         * Number of WebSocket sessions allocated for the search subsystem. Defaults to {@code 2}.
         */
        @Default
        int searchSessions = 2;

        /**
         * Map defining how many WebSocket gateway sessions to allocate per {@link MessageType}. Defaults to
         * {@link #defaultGatewaySessions()}.
         */
        @Default
        Map<MessageType, Integer> gatewaySessions = defaultGatewaySessions();

        /**
         * Configuration map for tracking clients per {@link MessageType}. By default EVENT allows one
         * additional connection for catch-up reads regardless of the defaults version. Other types allow none.
         * Override the EVENT count with
         * {@code fluxzero.tracking.event.replaySessions} ({@code FLUXZERO_TRACKING_EVENT_REPLAY_SESSIONS})
         * or replace the per-type configuration with {@link #withTrackingConfig}.
         */
        @Default
        Map<MessageType, TrackingClientConfig> trackingConfigs = defaultTrackingSessions(ApplicationProperties::getProperty);

        /**
         * How long to wait for a ping response before timing out. Defaults to {@code 15 seconds}.
         */
        @Default
        Duration pingTimeout = Duration.ofSeconds(15);

        /**
         * The delay between automatic ping messages. Defaults to {@code 10 seconds}.
         */
        @Default
        Duration pingDelay = Duration.ofSeconds(10);

        /**
         * How long a websocket connection attempt may take before it times out. Defaults to {@code 10 seconds}.
         */
        @Default
        Duration connectionTimeout = Duration.ofSeconds(10);

        /**
         * Whether to disable sending metrics from this client.
         */
        boolean disableMetrics;

        /**
         * Optional project identifier. If set, it will be included in all communication with the Runtime.
         * <p>
         * Defaults to {@code fluxzero.namespace} ({@code FLUXZERO_NAMESPACE}), then the legacy
         * {@code FLUXZERO_PROJECT_ID} and {@code FLUX_PROJECT_ID} names, in that order.
         */
        @Default
        String namespace = getFirstAvailableProperty("fluxzero.namespace", "FLUXZERO_NAMESPACE", "fluxzero.project.id",
                "FLUXZERO_PROJECT_ID", "flux.project.id", "FLUX_PROJECT_ID");

        /**
         * Optional type filter that restricts the types of messages tracked by this client.
         */
        String typeFilter;

        /**
         * Returns a new {@code ClientConfig} with a modified gateway session count for the specified message type.
         */
        public ClientConfig withGatewaySessions(MessageType messageType, int count) {
            HashMap<MessageType, Integer> config = new HashMap<>(gatewaySessions);
            config.put(messageType, count);
            return toBuilder().gatewaySessions(config).build();
        }

        /**
         * Returns a new {@code ClientConfig} with a modified tracking config for the specified message type.
         */
        public ClientConfig withTrackingConfig(MessageType messageType, TrackingClientConfig trackingConfig) {
            HashMap<MessageType, TrackingClientConfig> config = new HashMap<>(trackingConfigs);
            config.put(messageType, trackingConfig);
            return toBuilder().trackingConfigs(config).build();
        }

        private void validateRuntimeWebSocketCapacity() {
            if (defaultGuarantee == null || defaultGuarantee == Guarantee.DEFAULT) {
                throw new IllegalArgumentException("The default delivery guarantee must be concrete");
            }
            if (trackingConfigs != null && trackingConfigs.values().stream().filter(Objects::nonNull)
                    .anyMatch(c -> c.replaySessions < 0 || c.replaySessions > 2)) {
                throw new IllegalArgumentException("replaySessions must be 0, 1 or 2");
            }
            if (maxConcurrentRuntimeWebSocketMessages < 1) {
                throw new IllegalArgumentException("maxConcurrentRuntimeWebSocketMessages must be at least 1");
            }
            if (maxRetainedRuntimeWebSocketMessages < maxConcurrentRuntimeWebSocketMessages) {
                throw new IllegalArgumentException(
                        "maxRetainedRuntimeWebSocketMessages must be at least maxConcurrentRuntimeWebSocketMessages");
            }
            if (maxRetainedRuntimeWebSocketBytes < 1) {
                throw new IllegalArgumentException("maxRetainedRuntimeWebSocketBytes must be positive");
            }
            if (maxConcurrentRuntimeResultCompletions < 1) {
                throw new IllegalArgumentException("maxConcurrentRuntimeResultCompletions must be at least 1");
            }
            if (runtimeIngressStallCloseTimeout == null || runtimeIngressStallCloseTimeout.isNegative()) {
                throw new IllegalArgumentException("runtimeIngressStallCloseTimeout must not be negative");
            }
            if (aggregateHistoryMaxFetchBytes < 0) {
                throw new IllegalArgumentException("aggregateHistoryMaxFetchBytes must not be negative");
            }
        }

        private static long defaultAggregateHistoryMaxFetchBytes() {
            return defaultAggregateHistoryMaxFetchBytes(
                    new DecryptingPropertySource(DefaultPropertySource.getInstance()));
        }

        private static long defaultAggregateHistoryMaxFetchBytes(PropertySource propertySource) {
            String configured = firstProperty(propertySource, AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY);
            return configured != null ? Long.parseLong(configured.trim())
                    : defaultsVersionAtLeast(propertySource, AGGREGATE_HISTORY_MAX_FETCH_BYTES_DEFAULTS_VERSION)
                            ? DEFAULT_AGGREGATE_HISTORY_MAX_FETCH_BYTES : 0L;
        }

        private static String firstProperty(PropertySource propertySource, String... names) {
            return Arrays.stream(names).map(propertySource::get)
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }

        private static int firstIntegerProperty(int defaultValue, String... names) {
            String value = getFirstAvailableProperty(names);
            return value == null ? defaultValue : Integer.parseInt(value.trim());
        }

        private static int firstIntegerProperty(PropertySource propertySource, int defaultValue, String... names) {
            String value = firstProperty(propertySource, names);
            return value == null ? defaultValue : Integer.parseInt(value.trim());
        }

        private static long firstLongProperty(long defaultValue, String... names) {
            String value = getFirstAvailableProperty(names);
            return value == null ? defaultValue : Long.parseLong(value.trim());
        }

        private static long firstLongProperty(PropertySource propertySource, long defaultValue, String... names) {
            String value = firstProperty(propertySource, names);
            return value == null ? defaultValue : Long.parseLong(value.trim());
        }

        private static Duration firstDurationProperty(Duration defaultValue, String... names) {
            String value = getFirstAvailableProperty(names);
            return value == null ? defaultValue : Duration.parse(value.trim());
        }

        private static Duration firstDurationProperty(
                PropertySource propertySource, Duration defaultValue, String... names) {
            String value = firstProperty(propertySource, names);
            return value == null ? defaultValue : Duration.parse(value.trim());
        }

        private static Map<MessageType, Integer> defaultGatewaySessions() {
            return Arrays.stream(MessageType.values()).collect(toMap(Function.identity(), t -> 1));
        }

        private static Map<MessageType, TrackingClientConfig> defaultTrackingSessions(PropertySource source) {
            int count = firstIntegerProperty(source, 1, EVENT_REPLAY_SESSIONS_PROPERTY,
                                             "FLUXZERO_TRACKING_EVENT_REPLAY_SESSIONS");
            if (count < 0 || count > 2) {
                throw new IllegalArgumentException(EVENT_REPLAY_SESSIONS_PROPERTY + " must be 0, 1 or 2");
            }
            return Arrays.stream(MessageType.values()).collect(toMap(Function.identity(), type ->
                    TrackingClientConfig.builder().replaySessions(type == MessageType.EVENT ? count : 0).build()));
        }
    }

    /**
     * Configuration for a tracking client assigned to a specific {@link MessageType}.
     * <p>
     * This configuration determines how many WebSocket tracking sessions to use, and whether a local message cache
     * should be enabled for more efficient retrieval.
     */
    @Value
    @Builder(toBuilder = true)
    public static class TrackingClientConfig {

        /**
         * Number of parallel tracking sessions to open for the associated message type. Each session can be used to
         * track a different consumer or topic in parallel. Defaults to 1.
         */
        @Default
        int sessions = 1;

        /**
         * Additional WebSocket connections for automatic trackers reading a backlog. A standalone tracking
         * builder starts at zero (disabled). See {@link ClientConfig#getTrackingConfigs()} for EVENT defaults.
         * One or two extra sessions are shared by all eligible trackers of this type and topic.
         * Each closes after five idle minutes. Active reads, filter updates and batch processing keep it open.
         * Connections open on demand after a stored batch signals more work. While a connection is unavailable,
         * reads continue on ordinary sessions. Commands always use the original session count for routing.
         * Local caching, manual position storage and client-controlled cursors use ordinary sessions.
         */
        int replaySessions;

        /**
         * The size of the local message cache, used to improve tracking efficiency when multiple trackers are active on
         * the same message type and topic.
         * <p>
         * When {@code cacheSize > 0}, a single central tracker will be responsible for reading the latest messages from
         * the Fluxzero Runtime for a given topic. These messages are cached locally and can be reused by other
         * trackers, significantly reducing round-trips and load on the Fluxzero Runtime.
         * The shared tracker sizes its requests from this capacity and inherits the application fetch byte limit.
         * Concurrent cache misses may request smaller remote batches to reduce heap pressure. A byte limit of
         * zero still disables byte limiting. The cache capacity bounds message count, not total heap usage.
         * <p>
         * If set to 0, each tracker reads directly from the Fluxzero Runtime independently.
         * <p>
         * This setting is especially useful when many handlers are listening to the same topic concurrently.
         */
        @Default
        int cacheSize = 0;
    }
}
