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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import lombok.Value;
import lombok.Getter;
import lombok.experimental.NonFinal;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.fluxzero.common.ConsistentHashing.fallsInRange;


/**
 * Represents the client-side tracking context during message consumption in Fluxzero.
 * <p>
 * This {@code Tracker} is used locally in a Fluxzero application to provide filtering and stateful context when
 * consuming message batches. It is automatically set as a thread-local variable for the duration of batch processing,
 * allowing handlers and other logic to access it via {@link #current()}.
 *
 * @see #current()
 * @see MessageBatch
 * @see Position
 */
@Value
public class Tracker {
    /**
     * Thread-local variable that holds the current tracker instance. This is automatically set by the Fluxzero Java SDK.
     */
    public static final ThreadLocal<Tracker> current = ThreadLocalContext.create();

    /**
     * Returns the current tracker instance, if any.
     */
    public static Optional<Tracker> current() {
        return Optional.ofNullable(current.get());
    }

    /**
     * An identifier for the current tracker instance.
     */
    String trackerId;

    /**
     * The type of messages being consumed (e.g., {@code EVENT}, {@code COMMAND}).
     */
    MessageType messageType;

    /**
     * The topic being tracked if {@code messageType} is {@link MessageType#CUSTOM} or {@link MessageType#DOCUMENT}.
     * Otherwise, {@code null}.
     */
    String topic;

    /**
     * Configuration settings such as the consumer name.
     */
    ConsumerConfiguration configuration;

    /**
     * The original fetched batch, including segment and position metadata, throughout batch processing and
     * interceptor cleanup. This is null on the worker between batches, including during flow control and fetch.
     */
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    MessageBatch messageBatch;

    @NonFinal
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private volatile List<PositionAction> positionActions;

    /** Constructs a tracker context. Post-commit actions belong to this particular batch only. */
    public Tracker(String trackerId, MessageType messageType, String topic, ConsumerConfiguration configuration,
                   MessageBatch messageBatch) {
        this.trackerId = trackerId;
        this.messageType = messageType;
        this.topic = topic;
        this.configuration = configuration;
        this.messageBatch = messageBatch;
    }

    /** Opens a fresh batch context without copying pending position actions. */
    public Tracker withMessageBatch(MessageBatch batch) {
        return messageBatch == batch ? this : new Tracker(trackerId, messageType, topic, configuration, batch);
    }

    /**
     * Finds the original transport envelope before upcasting. Returns null when this batch has no matching
     * index and message ID. The input ordinal can differ after a split upcast or client-side filtering.
     */
    public SerializedMessage originalMessage(long index, String messageId) {
        if (messageBatch == null) { return null; }
        var messages = messageBatch.getMessages();
        int ordinal = DeserializingMessage.getMessageBatchIndex();
        int low = 0, high = messages.size() - 1;
        int middle = ordinal >= 0 && ordinal <= high ? ordinal : (low + high) >>> 1;
        while (low <= high) {
            SerializedMessage source = messages.get(middle);
            if (source.getIndex() == null) { break; }
            int order = Long.compare(source.getIndex(), index);
            if (order < 0) { low = middle + 1; }
            else if (order > 0) { high = middle - 1; }
            else { return Objects.equals(source.getMessageId(), messageId) ? source : null; }
            middle = (low + high) >>> 1;
        }
        return null;
    }

    /** Registers work for a tracked input only after its position is durably acknowledged. */
    public synchronized void afterPositionStored(long index, Runnable action) {
        if (positionActions == null) { positionActions = new ArrayList<>(); }
        positionActions.add(new PositionAction(index, action));
    }

    /** Discards callbacks from a failed batch before the error handler repeats its inputs. */
    public void discardPositionActions() {
        if (positionActions != null) {
            synchronized (this) { positionActions = null; }
        }
    }

    /** Whether the batch needs a durable position acknowledgement. */
    public boolean requiresPositionAcknowledgement() {
        return positionActions != null;
    }

    /** Completes work within the acknowledged prefix of the current batch. */
    public void positionStored(long index) {
        if (positionActions == null) { return; }
        List<PositionAction> pending;
        synchronized (this) {
            pending = positionActions;
            positionActions = null;
        }
        if (pending != null) {
            for (PositionAction action : pending) {
                if (action.index <= index) { action.task.run(); }
            }
        }
    }

    private record PositionAction(long index, Runnable task) {}

    /**
     * Returns the name of the consumer associated with this tracker.
     */
    public String getName() {
        return configuration.getName();
    }

    /**
     * When the consumer is configured with {@code ignoreSegment=true}, segment filtering is performed client-side. This
     * method uses the current {@link MessageBatch} to determine whether a given message should be processed by the
     * current tracker, based on:
     * <ul>
     *     <li>The segment range of the batch</li>
     *     <li>The index of the message relative to the current {@link Position}</li>
     * </ul>
     *
     * @param message The message to check
     * @param routingKey The routing key to base the check on
     */
    public boolean canHandle(DeserializingMessage message, String routingKey) {
        if (messageBatch == null || messageBatch.getPosition() == null) {
            return true;
        }
        int segment = ConsistentHashing.computeSegment(routingKey);
        return fallsInRange(segment, messageBatch.getSegment())
               && messageBatch.getPosition().isNewIndex(segment, message.getIndex());
    }
}
