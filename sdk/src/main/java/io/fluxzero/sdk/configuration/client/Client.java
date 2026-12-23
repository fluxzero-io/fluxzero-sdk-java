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
import io.fluxzero.common.Registration;
import io.fluxzero.sdk.common.Namespaced;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.client.TrackingClient;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Defines the low-level client contract used by {@link FluxzeroBuilder} to construct a
 * {@link io.fluxzero.sdk.Fluxzero} instance.
 * <p>
 * Application developers must provide an implementation of this interface to the
 * {@link FluxzeroBuilder#build(Client)} method. This allows for flexible configuration, enabling either an
 * in-memory setup (useful for testing and local development) or a connected (WebSocket-based) client that integrates
 * with the Fluxzero Runtime.
 *
 * <h2>Client Implementations</h2>
 * Common implementations include:
 * <ul>
 *   <li>{@link LocalClient} — for local, standalone use</li>
 *   <li>{@link WebSocketClient} — connects to the Fluxzero Runtime using WebSockets</li>
 * </ul>
 *
 * <h2>Responsibilities</h2>
 * A {@code Client} implementation is responsible for:
 * <ul>
 *   <li>Providing access to gateway and tracking subsystems via {@link GatewayClient} and {@link TrackingClient}</li>
 *   <li>Managing subsystems for event storage, scheduling, key-value access, and search</li>
 *   <li>Handling client shutdown via {@link #shutDown()} and shutdown hooks</li>
 *   <li>Optionally monitoring dispatches via {@link #monitorDispatch(ClientDispatchMonitor, MessageType...)}</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * Client client = LocalClient.newInstance();
 * Fluxzero fluxzero = FluxzeroBuilder.newInstance().build(client);
 * }</pre>
 */
public interface Client extends Namespaced<Client> {

    /**
     * Returns the name of this client as defined in its configuration.
     */
    String name();

    /**
     * Returns the unique identifier of this client instance. This id may be randomly generated.
     */
    String id();

    /**
     * Returns the application ID under which this client instance is registered.
     */
    String applicationId();

    /**
     * Returns the namespace associated with this client instance. An unspecified value denotes the Runtime default
     * {@code public}. To resolve a namespace selection, including inheritance from the application client, use
     * {@link io.fluxzero.sdk.common.ClientUtils#resolveNamespace(Client, String)}.
     */
    String namespace();

    /**
     * Returns a sorted, duplicate-free snapshot of namespaces in this client's storage environment.
     * The Runtime includes persisted namespaces without active clients. Local clients include namespaces created
     * within the same root client; independent local clients remain isolated. Discovery does not create namespaces.
     * This Runtime-wide operation requires a server and deployment route supporting namespace discovery.
     * Custom clients that do not implement discovery fail explicitly instead of returning a partial list.
     */
    default CompletableFuture<List<String>> getNamespaces() {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("Namespace discovery is not supported by this client"));
    }


    /**
     * Returns a {@link GatewayClient} for the given message type using the default topic (typically {@code null}).
     * <p>
     * For {@link MessageType#DOCUMENT} or {@link MessageType#CUSTOM}, this method is not supported and will throw an
     * {@link UnsupportedOperationException}, as these require a topic.
     *
     * @param messageType the type of message gateway
     * @return the associated {@link GatewayClient}
     * @throws UnsupportedOperationException if the message type requires a topic
     */
    default GatewayClient getGatewayClient(MessageType messageType) {
        switch (messageType) {
            case DOCUMENT, CUSTOM -> throw new UnsupportedOperationException("Topic is required");
        }
        return getGatewayClient(messageType, null);
    }

    /**
     * Returns a {@link GatewayClient} for the given message type and topic.
     *
     * @param messageType the type of message (e.g. COMMAND, EVENT, etc.)
     * @param topic       the topic to publish messages to (may be {@code null} for default)
     */
    GatewayClient getGatewayClient(MessageType messageType, String topic);

    /**
     * Registers a {@link ClientDispatchMonitor} to receive hooks and diagnostics when messages of the given
     * {@link MessageType}s are dispatched from this client.
     *
     * @param monitor      the dispatch monitor to register
     * @param messageTypes the message types to monitor
     * @return a {@link Registration} handle to remove the monitor
     */
    Registration monitorDispatch(ClientDispatchMonitor monitor, MessageType... messageTypes);

    /**
     * Returns a {@link TrackingClient} for the given message type using the default topic.
     * <p>
     * For {@link MessageType#DOCUMENT} or {@link MessageType#CUSTOM}, this method is not supported and will throw an
     * {@link UnsupportedOperationException}.
     *
     * @param messageType the type of message to track
     * @return the associated {@link TrackingClient}
     * @throws UnsupportedOperationException if the message type requires a topic
     */
    default TrackingClient getTrackingClient(MessageType messageType) {
        switch (messageType) {
            case DOCUMENT, CUSTOM -> throw new UnsupportedOperationException("Topic is required");
        }
        return getTrackingClient(messageType, null);
    }

    /**
     * Returns a {@link TrackingClient} for the given message type and topic.
     *
     * @param messageType the type of message to track (e.g. COMMAND, EVENT, QUERY)
     * @param topic       the topic to track messages from (may be {@code null} for default)
     */
    TrackingClient getTrackingClient(MessageType messageType, String topic);

    /**
     * Returns the {@link EventStoreClient} associated with this client for querying event logs.
     */
    EventStoreClient getEventStoreClient();

    /**
     * Returns the {@link SchedulingClient} used to interact with the Fluxzero scheduling subsystem.
     */
    SchedulingClient getSchedulingClient();

    /**
     * Returns the {@link KeyValueClient} for key-value store interactions.
     * <p>
     * This is mostly deprecated and maintained for backward compatibility.
     */
    KeyValueClient getKeyValueClient();

    /**
     * Returns the {@link SearchClient} that provides access to document and search APIs.
     */
    SearchClient getSearchClient();

    /**
     * Shuts down this client instance, releasing any underlying resources.
     * <p>
     * This includes closing websocket sessions, stopping tracking, and executing registered shutdown hooks.
     */
    void shutDown();

    /**
     * Announces controlled shutdown before application callbacks and consumers drain. Implementations may stop
     * liveness monitoring, but must keep transport and other resources available until {@link #shutDown()}.
     * Repeated calls must be harmless. The default implementation does nothing.
     */
    default void prepareShutdown() {
    }

    /**
     * Registers a shutdown hook that will be called before this client shuts down.
     *
     * @param task the action to invoke before shutdown
     * @return a {@link Registration} to remove the task
     */
    Registration beforeShutdown(Runnable task);

    /**
     * Returns the underlying {@code Client} implementation. This is a convenience method to allow clients to explicitly
     * unwrap proxies or decorators.
     *
     * @return the concrete {@code Client} instance (often {@code this} itself)
     */
    default Client unwrap() {
        return this;
    }
}
