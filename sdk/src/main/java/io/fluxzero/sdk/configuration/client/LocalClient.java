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

package io.fluxzero.sdk.configuration.client;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.LocalEventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.InMemoryKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.search.client.CollectionMessageStore;
import io.fluxzero.sdk.persisting.search.client.InMemorySearchStore;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.scheduling.client.LocalSchedulingClient;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.client.LocalTrackingClient;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NonNull;
import lombok.experimental.Accessors;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static io.fluxzero.common.tracking.DefaultTrackingStrategy.DEFAULT_INITIAL_POSITION_LAG;

/**
 * An in-memory {@link Client} implementation used for local development, testing, or isolated environments where no
 * connection to the Fluxzero Runtime is required.
 * <p>
 * This client simulates all major subsystems — including event storage, scheduling, key-value access, and document
 * search — using in-memory data structures with optional message expiration. It is ideal for use cases such as:
 * <ul>
 *   <li>Unit testing message handlers</li>
 *   <li>Running local development instances without Fluxzero Runtime dependencies</li>
 *   <li>Offline simulations and demos</li>
 * </ul>
 *
 * <h2>Configuration</h2>
 * The default expiration time for messages and scheduled tasks is 2 minutes, but a custom duration can be specified:
 * <pre>{@code
 * LocalClient client = LocalClient.newInstance(Duration.ofMinutes(5));
 * }</pre>
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Simulates gateway clients for all {@link MessageType}s</li>
 *   <li>Provides in-memory implementations of event store, scheduling, key-value, and search clients</li>
 *   <li>Uses the {@code FLUXZERO_TASK_ID} environment property or the JVM process name as its local-only ID</li>
 *   <li>Reads {@code FLUXZERO_APPLICATION_NAME} and {@code FLUXZERO_APPLICATION_ID} from environment or system properties</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * Typical usage involves passing this client into the {@code FluxzeroBuilder}:
 * <pre>{@code
 * Fluxzero fluxzero = DefaultFluxzero.builder().build(LocalClient.newInstance());
 * }</pre>
 */
public class LocalClient extends AbstractClient {

    @Getter
    private final Duration messageExpiration;
    @Getter
    private final Duration initialPositionLag;
    private final LocalEventStoreClient eventStore;
    private final LocalSchedulingClient scheduleStore;
    private Clock clock;
    @Getter @Accessors(fluent = true)
    private final String namespace;
    @Getter(AccessLevel.PRIVATE)
    private final LocalClient applicationClient;

    @Getter(lazy = true)
    @Accessors(fluent = true)
    private final String id = Optional.ofNullable(firstProperty(
            "fluxzero.task.id", "FLUXZERO_TASK_ID", "flux.task.id", "FLUX_TASK_ID"))
            .orElseGet(() -> ManagementFactory.getRuntimeMXBean().getName());

    /**
     * Creates an in-memory client using {@code fluxzero.log.retention} (environment: {@code FLUXZERO_LOG_RETENTION}), defaulting to
     * two minutes of message retention.
     */
    public static LocalClient newInstance() {
        return new LocalClient(ApplicationProperties.mapProperty("fluxzero.log.retention", Duration::parse,
                () -> Duration.ofMinutes(2), "FLUXZERO_LOG_RETENTION"));
    }

    /**
     * Creates an in-memory client with the supplied message-retention duration.
     */
    public static LocalClient newInstance(Duration messageExpiration) {
        return new LocalClient(messageExpiration);
    }

    /**
     * Creates a local client with configurable message retention and initial look-back for new consumers.
     *
     * @param messageExpiration  retention duration for local messages
     * @param initialPositionLag duration subtracted from the current time for consumers without a stored position
     * @return a new local client
     */
    public static LocalClient newInstance(Duration messageExpiration, Duration initialPositionLag) {
        return new LocalClient(messageExpiration, initialPositionLag);
    }

    protected LocalClient(Duration messageExpiration) {
        this(messageExpiration, DEFAULT_INITIAL_POSITION_LAG);
    }

    protected LocalClient(Duration messageExpiration, Duration initialPositionLag) {
        this(messageExpiration, initialPositionLag, "public", null, null);
    }

    protected LocalClient(Duration messageExpiration, String namespace, LocalClient applicationClient, Clock clock) {
        this(messageExpiration, DEFAULT_INITIAL_POSITION_LAG, namespace, applicationClient, clock);
    }

    protected LocalClient(Duration messageExpiration, Duration initialPositionLag, String namespace,
                          LocalClient applicationClient, Clock clock) {
        this.messageExpiration = messageExpiration;
        this.initialPositionLag = initialPositionLag;
        this.eventStore = new LocalEventStoreClient(messageExpiration, initialPositionLag, this::getKeyValueClient);
        this.scheduleStore = clock == null ? new LocalSchedulingClient(messageExpiration, initialPositionLag)
                : new LocalSchedulingClient(messageExpiration, clock, initialPositionLag);
        this.clock = clock;
        this.namespace = namespace;
        this.applicationClient = applicationClient;
        this.scheduleStore.getMessageStore().configureParents(eventStore.getMessageStore(), metric ->
                getGatewayClient(MessageType.METRICS).append(Guarantee.NONE,
                        new io.fluxzero.common.api.SerializedMessage(
                                new io.fluxzero.common.api.Data<>(
                                        io.fluxzero.common.serialization.JsonUtils.asBytes(metric),
                                        metric.getClass().getName(), 0),
                                io.fluxzero.common.api.Metadata.empty(), java.util.UUID.randomUUID().toString(),
                                this.clock == null ? System.currentTimeMillis() : this.clock.millis())));
    }

    /**
     * Links the local scheduling store to the Fluxzero clock.
     * <p>
     * This is called by the Fluxzero builder so local schedules and test-time shifts observe the same time source as the
     * rest of the SDK.
     */
    public void setClock(@NonNull Clock clock) {
        if (applicationClient != null && applicationClient.clock != clock) {
            applicationClient.setClock(clock);
        }
        this.clock = clock;
        scheduleStore.setClock(clock);
    }

    @Override
    public CompletableFuture<List<String>> getNamespaces() {
        if (applicationClient != null) {
            return applicationClient.getNamespaces();
        }
        return CompletableFuture.completedFuture(
                knownNamespaces());
    }

    @Override
    public String name() {
        return Optional.ofNullable(firstProperty(
                "fluxzero.application.name", "FLUXZERO_APPLICATION_NAME",
                "flux.application.name", "FLUX_APPLICATION_NAME")).orElse("inMemory");
    }

    @Override
    public String applicationId() {
        return firstProperty("fluxzero.application.id", "FLUXZERO_APPLICATION_ID",
                             "flux.application.id", "FLUX_APPLICATION_ID");
    }

    private static String firstProperty(String... names) {
        var source = DefaultPropertySource.getInstance();
        for (String name : names) {
            String value = source.get(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    @Override
    protected GatewayClient createGatewayClient(MessageType messageType, String topic) {
        return switch (messageType) {
            case NOTIFICATION, EVENT -> eventStore;
            case SCHEDULE -> scheduleStore;
            case DOCUMENT -> new LocalTrackingClient(new CollectionMessageStore((InMemorySearchStore) getSearchClient(),
                                                                                topic), MessageType.DOCUMENT, topic,
                                                     initialPositionLag);
            default -> new LocalTrackingClient(messageType, topic, messageExpiration, initialPositionLag);
        };
    }

    @Override
    protected TrackingClient createTrackingClient(MessageType messageType, String topic) {
        if (messageType == MessageType.NOTIFICATION) {
            return new LocalTrackingClient(eventStore.getMessageStore(), MessageType.NOTIFICATION, null,
                                           initialPositionLag);
        }
        TrackingClient result = (TrackingClient) getGatewayClient(messageType, topic);
        if (messageType == MessageType.DOCUMENT && result instanceof LocalTrackingClient local) {
            // Subscribe before the consumer thread starts: unobserved document stores intentionally keep no update log.
            local.getTrackingStrategy();
        }
        return result;
    }

    @Override
    protected EventStoreClient createEventStoreClient() {
        // Independent model commits own their direct search materialization locally.
        getSearchClient();
        return (EventStoreClient) getTrackingClient(MessageType.EVENT);
    }

    @Override
    protected SchedulingClient createSchedulingClient() {
        return (SchedulingClient) getTrackingClient(MessageType.SCHEDULE);
    }

    @Override
    protected KeyValueClient createKeyValueClient() {
        // An override may wrap the returned store in a delegating client.
        InMemoryKeyValueStore values = new InMemoryKeyValueStore();
        eventStore.getMessageStore().configureProtectedValues(values);
        return values;
    }

    @Override
    KeyValueClient initializeKeyValueClient() {
        // Bind the store returned by the extension point, including custom in-memory implementations.
        KeyValueClient client = createKeyValueClient();
        if (client instanceof InMemoryKeyValueStore values) {
            eventStore.getMessageStore().configureProtectedValues(values);
        }
        return client;
    }

    @Override
    protected InMemorySearchStore createSearchClient() {
        InMemorySearchStore result =
                new InMemorySearchStore(
                        messageExpiration,
                        eventStore.getMessageStore()
                                ::resolveRelatedModels,
                        eventStore.getMessageStore()
                                ::resolveCurrentGraph,
                        eventStore.getMessageStore()
                                ::resolveModelDocumentCollections);
        eventStore.getMessageStore()
                .setModelCommitMaterializer(
                        result::prepareModelCommit);
        eventStore.getMessageStore().setDocumentVersionReader(result::attestDocumentVersion);
        eventStore.getMessageStore().setModelErasureMaterializer(result::eraseModels);
        eventStore.getMessageStore().setModelSnapshotReader(result, request -> {
            try (var hits = result.search(request, 1)) { return hits.findFirst().map(hit -> hit.getValue()).orElse(null); }
        });
        eventStore.getMessageStore().setModelReindexer(result, result::prepareModelReindex);
        eventStore.getMessageStore()
                .setModelGraphProjectionMaterializer(
                        new io.fluxzero.sdk.persisting.eventsourcing.client.InMemoryEventStore.ModelGraphProjectionMaterializer() {
                            @Override
                            public Runnable materialize(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration configuration,
                                                        java.util.Set<String> roots, long boundary, boolean rebuild) {
                                return result.prepareModelGraphProjection(configuration, roots, boundary, rebuild);
                            }

                            @Override
                            public Runnable materializeSchema(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration configuration,
                                                              java.util.Set<String> roots, long boundary) {
                                return result.prepareModelGraphSchemaProjection(configuration, roots, boundary);
                            }
                        });
        result.setModelNodeSchemaInvalidation(eventStore.getMessageStore()::invalidateModelGraphSchema);
        return result;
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
        return registerNamespaceClient(new LocalClient(getMessageExpiration(), getInitialPositionLag(), namespace,
                                                       this, clock));
    }
}
