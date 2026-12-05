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
 */

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import lombok.SneakyThrows;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static io.fluxzero.common.ObjectUtils.limitByCumulativeWeight;

/**
 * Low-level client interface for tracking and consuming messages from a message log.
 * <p>
 * A {@code TrackingClient} is responsible for retrieving message batches, claiming processing segments, and managing
 * tracking positions for a named consumer. Implementations typically include:
 * <ul>
 *   <li>An in-memory version for testing scenarios</li>
 *   <li>A WebSocket-backed implementation for connecting to the Fluxzero Runtime</li>
 * </ul>
 *
 * <p>Each message type (e.g., command, event, query) is backed by its own {@code TrackingClient} instance,
 * allowing independent consumption streams and tracking state.
 *
 * @see io.fluxzero.sdk.configuration.client.Client
 * @see io.fluxzero.sdk.tracking.Tracker
 */
public interface TrackingClient extends AutoCloseable {

    /**
     * Whether an established peer can filter consumer deliveries. Custom clients conservatively default to false;
     * websocket implementations may establish their first connection to discover this capability.
     */
    default boolean supportsConsumerFiltering() {
        return false;
    }


    /**
     * Reads the next available {@link MessageBatch} for the given tracker and blocks until messages are available.
     * <p>
     * This is a convenience method that synchronously waits for {@link #read} to complete.
     *
     * @param trackerId     the unique identifier of the tracker requesting messages
     * @param lastIndex     the last successfully processed index
     * @param configuration the consumer configuration that determines segment, filters, and batch settings
     * @return the next available message batch (may be empty if disconnected)
     */
    @SneakyThrows
    default MessageBatch readAndWait(String trackerId, Long lastIndex,
                                     ConsumerConfiguration configuration) {
        return read(trackerId, lastIndex, configuration).get();
    }

    /**
     * Asynchronously reads the next available {@link MessageBatch} for a given tracker.
     *
     * @param trackerId             the unique ID for the tracker thread requesting messages
     * @param lastIndex             the last index successfully handled by this tracker
     * @param trackingConfiguration the full configuration for the consumer
     * @return a {@link CompletableFuture} that completes with the next batch of messages
     */
    CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex,
                                         ConsumerConfiguration trackingConfiguration);

    /**
     * Fetches messages starting from the given index up to the provided max size.
     * <p>
     * This method bypasses consumer configurations and is primarily used for diagnostics or reprocessing.
     *
     * @param minIndex the starting index (inclusive)
     * @param maxSize  the maximum number of messages to retrieve
     * @return a list of serialized messages starting at the given index
     */
    List<SerializedMessage> readFromIndex(long minIndex, int maxSize);

    /**
     * Fetches messages directly from the message log while limiting both message count and complete serialized bytes.
     * <p>
     * If the first available message is larger than {@code maxBytes}, it is still returned so consumers can make
     * progress. A {@code maxBytes} value of {@code 0} disables the byte limit.
     *
     * @param minIndex the starting index (inclusive)
     * @param maxSize  the maximum number of messages to retrieve
     * @param maxBytes the maximum number of complete serialized message bytes to retrieve
     * @return a list of serialized messages starting at the given index
     */
    default List<SerializedMessage> readFromIndex(long minIndex, int maxSize, long maxBytes) {
        return limitByCumulativeWeight(readFromIndex(minIndex, maxSize), maxBytes, SerializedMessage::getBytes);
    }

    /**
     * Fetches messages in the range {@code [minIndexInclusive, maxIndexExclusive)} up to the provided max size.
     * <p>
     * Implementations may override this to perform a bounded server-side range read. The default implementation keeps
     * the wire protocol backward compatible by using {@link #readFromIndex(long, int)} and filtering locally.
     *
     * @param minIndexInclusive the starting index (inclusive)
     * @param maxIndexExclusive the maximum index (exclusive)
     * @param maxSize           the maximum number of messages to retrieve
     * @return a list of serialized messages in the requested range
     */
    default List<SerializedMessage> readRange(long minIndexInclusive, long maxIndexExclusive, int maxSize) {
        return readFromIndex(minIndexInclusive, maxSize).stream()
                .filter(message -> message.getIndex() != null && message.getIndex() < maxIndexExclusive)
                .toList();
    }

    /**
     * Fetches messages in the range {@code [minIndexInclusive, maxIndexExclusive)} while limiting both message count
     * and complete serialized message bytes.
     *
     * @param minIndexInclusive the starting index (inclusive)
     * @param maxIndexExclusive the maximum index (exclusive)
     * @param maxSize           the maximum number of messages to retrieve
     * @param maxBytes          the maximum number of complete serialized message bytes to retrieve
     * @return a list of serialized messages in the requested range
     */
    default List<SerializedMessage> readRange(long minIndexInclusive, long maxIndexExclusive, int maxSize,
                                              long maxBytes) {
        return limitByCumulativeWeight(readRange(minIndexInclusive, maxIndexExclusive, maxSize), maxBytes,
                                       SerializedMessage::getBytes);
    }

    /**
     * Claims a processing segment for the given tracker.
     * <p>
     * Segments are used to partition the message log among multiple tracker threads for parallel processing.
     *
     * @param trackerId the unique identifier of the tracker attempting to claim a segment
     * @param lastIndex the tracker's last successfully processed index
     * @param config    the full consumer configuration
     * @return a {@link CompletableFuture} resolving to the result of the claim
     */
    CompletableFuture<ClaimSegmentResult> claimSegment(String trackerId, Long lastIndex,
                                                       ConsumerConfiguration config);

    /**
     * Stores the last successfully processed position for a consumer.
     * <p>
     * Default implementation uses {@link Guarantee#STORED} as the delivery guarantee.
     *
     * @param consumer  the name of the consumer
     * @param segment   the segment the tracker is processing
     * @param lastIndex the index up to which messages have been handled
     * @return a future indicating completion
     */
    default CompletableFuture<Void> storePosition(String consumer, int[] segment, long lastIndex) {
        return storePosition(consumer, segment, lastIndex, Guarantee.STORED);
    }

    /**
     * Stores the last successfully processed position for a consumer with a specific delivery guarantee.
     *
     * @param consumer  the name of the consumer
     * @param segment   the segment the tracker is processing
     * @param lastIndex the last message index processed
     * @param guarantee delivery guarantee (e.g., STORED, SENT)
     * @return a future indicating completion
     */
    CompletableFuture<Void> storePosition(String consumer, int[] segment, long lastIndex, Guarantee guarantee);

    /**
     * Resets the consumer's tracking position to a given index.
     * <p>
     * This is often used for replay, diagnostics, or recovery scenarios. Uses {@link Guarantee#STORED} by default.
     *
     * @param consumer  the name of the consumer
     * @param lastIndex the new index to start from
     * @return a future indicating completion
     */
    default CompletableFuture<Void> resetPosition(String consumer, long lastIndex) {
        return resetPosition(consumer, lastIndex, Guarantee.STORED);
    }

    /**
     * Resets the consumer's tracking position to a given index with a specific delivery guarantee.
     *
     * @param consumer  the name of the consumer
     * @param lastIndex the new index to start from
     * @param guarantee the delivery guarantee
     * @return a future indicating completion
     */
    CompletableFuture<Void> resetPosition(String consumer, long lastIndex, Guarantee guarantee);

    /**
     * Returns the current committed tracking position for the given consumer.
     *
     * @param consumer the name of the consumer
     * @return the last known committed position
     */
    Position getPosition(String consumer);

    /**
     * Disconnects the specified tracker from its segment and optionally sends an empty final batch.
     * <p>
     * Default implementation uses {@link Guarantee#DEFAULT}.
     *
     * @param consumer            the name of the consumer group
     * @param trackerId           the ID of the tracker thread being disconnected
     * @param sendFinalEmptyBatch whether to send an empty batch to flush tracking state
     * @return a future indicating disconnection
     */
    default CompletableFuture<Void> disconnectTracker(String consumer, String trackerId, boolean sendFinalEmptyBatch) {
        return disconnectTracker(consumer, trackerId, sendFinalEmptyBatch, Guarantee.DEFAULT);
    }

    /**
     * Disconnects the specified tracker from its segment with the specified delivery guarantee.
     *
     * @param consumer            the name of the consumer group
     * @param trackerId           the ID of the tracker thread being disconnected
     * @param sendFinalEmptyBatch whether to send a final empty batch to commit state
     * @param guarantee           the delivery guarantee to use
     * @return a future indicating disconnection
     */
    CompletableFuture<Void> disconnectTracker(String consumer, String trackerId, boolean sendFinalEmptyBatch, Guarantee guarantee);

    /**
     * Releases a finished or definitively abandoned local tracker, including asynchronous reads still completing.
     * The caller must stop starting new read cycles with this identity. On forced abandonment it must also fence
     * future automatic checkpoints. A read already admitted before that fence can still register: repeat terminal
     * release at actual worker exit after an early force-release. Completion confirms release, not termination of
     * user code or external I/O; abandoned effects can overlap redelivery.
     * Wrappers that can initiate follow-up reads should override this method to release after those reads as well.
     * This does not change the semantics of a temporary {@link #disconnectTracker}.
     */
    default CompletableFuture<Void> disconnectTerminatedTracker(String consumer, String trackerId, Guarantee guarantee) {
        return disconnectTracker(consumer, trackerId, false, guarantee);
    }

    /**
     * Returns the {@link MessageType} (e.g., COMMAND, EVENT, QUERY) associated with this tracking client.
     *
     * @return the message type
     */
    MessageType getMessageType();

    /**
     * Returns the topic associated with this tracking client.
     * <p>
     * This is applicable only when {@link #getMessageType()} is {@link MessageType#DOCUMENT} or
     * {@link MessageType#CUSTOM}, where messages are organized into named topics beyond the standard type-based
     * categorization.
     *
     * <p>For other {@link MessageType}s (e.g., {@code COMMAND}, {@code EVENT}), the concept of a topic is implicit
     * and not required for tracking.
     *
     * @return the topic name, or {@code null} if not applicable for the message type
     */
    String getTopic();

    /**
     * Closes any open resources associated with this client.
     * <p>
     * Once closed, the client should no longer be used to fetch or commit tracking state.
     */
    @Override
    void close();
}
