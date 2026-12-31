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

package io.fluxzero.sdk.common.serialization;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.modeling.ApplyReads;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.web.ReceivedJsonBody;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.Synchronized;
import lombok.Value;
import lombok.experimental.NonFinal;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Type;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Wrapper for a {@link Message} that supports lazy deserialization, context caching, type adaptation, and batch-level
 * execution utilities.
 * <p>
 * {@code DeserializingMessage} combines a {@link SerializedMessage} with deserialization and routing logic while
 * maintaining the original message context (type, topic, metadata, and payload).
 * </p>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li>Supports on-demand deserialization of a {@link Message}</li>
 *   <li>Provides thread-local access to the message that is currently being handled</li>
 *   <li>Allows attaching resources to the current message or message batch/li>
 * </ul>
 *
 * @see Message
 * @see SerializedMessage
 * @see Serializer
 */
@Value
@Slf4j
@AllArgsConstructor(access = AccessLevel.NONE)
@NonFinal
public class DeserializingMessage implements HasMessage {
    /**
     * Metadata key with the position of a message among the results of a stored message that an upcaster split, for a
     * result that is sent as a message of its own, like that of a scheduled command. It keeps the message ID of its
     * source, as that also determines its segment.
     *
     * @hidden
     */
    public static final String SPLIT_PART_METADATA_KEY = "$splitPart";

    private static final int INITIAL_CONTEXT_CAPACITY = 2;
    /**
     * The formatter used to produce a human-readable representation of this message, primarily for logging or
     * debugging. By default, this uses {@link MessageFormatter#DEFAULT}.
     *
     * <p>
     * In advanced scenarios, users may replace this field with a custom {@link MessageFormatter} implementation to
     * modify how deserializing messages are rendered (e.g., to include metadata or correlation IDs).
     */
    public static MessageFormatter messageFormatter = MessageFormatter.DEFAULT;

    private static final ThreadLocal<Set<Consumer<Throwable>>> batchCompletionHandlers = new ThreadLocal<>();
    private static final ThreadLocal<Map<Object, Object>> batchResources = new ThreadLocal<>();
    private static final ThreadLocal<DeserializingMessage> messageBatchMessage =
            ThreadLocalContext.create();

    /**
     * Thread-local holder for the message currently being handled.
     * <p>
     * The {@code current} field is automatically set when a {@link DeserializingMessage} is being processed
     * (e.g., inside a handler or during interceptor execution). This allows other components to access
     * metadata about the active message (such as message ID, index, or payload) without needing to pass it explicitly.
     *
     * <p>Typical use cases include:
     * <ul>
     *   <li>Determining the source or context of a command, event, or query</li>
     *   <li>Extracting routing or correlation metadata</li>
     *   <li>Constructing exceptions or results that are scoped to the current message</li>
     * </ul>
     *
     * <p>Code that temporarily replaces this value must restore the value obtained directly from this holder. The
     * public {@link #getCurrent()} method can return a logical payload-first fallback that was never stored here.</p>
     */
    private static final ThreadLocal<DeserializingMessage> current = ThreadLocalContext.create();

    @Getter(AccessLevel.NONE)
    DeserializingObject<byte[], SerializedMessage> delegate;
    MessageType messageType;
    String topic;

    @Getter(AccessLevel.NONE)
    @NonFinal
    Message message;

    @Getter(AccessLevel.NONE)
    @NonFinal
    transient MessageBatchResources activeMessageBatchResources;

    @Getter(AccessLevel.NONE)
    @NonFinal
    transient int activeMessageBatchIndex = -1;

    @Getter(AccessLevel.NONE)
    transient Serializer serializer;

    @Getter(AccessLevel.NONE)
    @NonFinal
    SerializedMessage serializedMessage;

    @Getter(value = AccessLevel.NONE)
    @NonFinal
    transient Map<Class<?>, Object> context;

    @Getter(AccessLevel.NONE)
    @NonFinal
    transient TransportContext transportContext;

    private record TransportContext(Integer segment, Long index, String source, String target, Integer requestId) {
        private TransportContext(SerializedMessage message, Long fallbackIndex) {
            this(message.getSegment(), message.getIndex() == null ? fallbackIndex : message.getIndex(),
                 message.getSource(), message.getTarget(), message.getRequestId());
        }

        private void applyTo(SerializedMessage message) {
            message.setSegment(segment);
            message.setIndex(index);
            message.setSource(source);
            message.setTarget(target);
            message.setRequestId(requestId);
        }
    }

    public DeserializingMessage(SerializedMessage message, Function<Type, Object> payload,
                                MessageType messageType, String topic, Serializer serializer) {
        this(new DeserializingObject<>(message, payload), messageType, topic, serializer);
    }

    public DeserializingMessage(DeserializingObject<byte[], SerializedMessage> delegate, MessageType messageType,
                                String topic, Serializer serializer) {
        this.delegate = delegate;
        this.messageType = messageType;
        this.topic = topic;
        this.serializer = serializer;
    }

    public DeserializingMessage(@NonNull Message message, MessageType messageType, Serializer serializer) {
        this(message, messageType, null, serializer);
    }

    public DeserializingMessage(@NonNull Message message, MessageType messageType, String topic,
                                Serializer serializer) {
        this.messageType = messageType;
        this.topic = topic;
        this.message = message;
        this.serializer = serializer;
        this.delegate = null;
    }

    protected DeserializingMessage(@NonNull DeserializingMessage input) {
        this.messageType = input.messageType;
        this.topic = input.topic;
        this.message = input.message;
        this.serializer = input.serializer;
        this.delegate = input.delegate;
        this.serializedMessage = input.serializedMessage;
        this.context = input.context;
        this.transportContext = input.transportContext;
    }

    /*
        Message level
     */

    /**
     * Runs the task with this message installed as the current message, restoring the enclosing context afterward.
     */
    public void run(Consumer<DeserializingMessage> task) {
        apply(m -> {
            task.accept(m);
            return null;
        });
    }

    /**
     * Runs an action with this message as the current message, restoring the previous context afterward.
     * Nested actions share the enclosing batch: a nested failure propagates to its caller without completing that
     * batch. The outermost action completes batch callbacks with its final outcome.
     *
     * @param action the action to run
     * @param <T> the result type
     * @return the action result
     */
    public <T> T apply(Function<DeserializingMessage, T> action) {
        DeserializingMessage previous = current.get();
        boolean ownsBatch = previous == null && LocalExecution.currentMessage() == null;
        try {
            current.set(this);
            T result = action.apply(this);
            current.set(previous);
            if (ownsBatch) {
                completeBatch(null);
            }
            return result;
        } catch (Throwable e) {
            current.set(previous);
            if (ownsBatch) {
                completeBatch(e);
            }
            throw e;
        }
    }

    /**
     * Run independent SDK work on this thread without inheriting or completing the caller's batch.
     * @hidden
     */
    public static <T> T withoutRequest(Supplier<T> task) {
        // Batch state and payload-first invocations deliberately do not participate in captured snapshots.
        var handlers = batchCompletionHandlers.get();
        var resources = batchResources.get();
        batchCompletionHandlers.remove();
        batchResources.remove();
        try {
            return LocalExecution.withoutCurrent(() -> ThreadLocalContext.Snapshot.empty().supply(task));
        } finally {
            batchCompletionHandlers.set(handlers);
            batchResources.set(resources);
        }
    }

    /**
     * Runs a deferred local invocation in its own batch. A captured message context does not own
     * the completing thread's batch resources or its pending callbacks.
     * @hidden
     */
    public void runInNewBatch(Runnable action) {
        var previous = current.get();
        var handlers = batchCompletionHandlers.get();
        var resources = batchResources.get();
        batchCompletionHandlers.remove();
        batchResources.remove();
        try {
            current.set(this);
            try {
                action.run();
            } catch (Throwable failure) {
                current.remove();
                completeBatch(failure);
                throw failure;
            }
            current.remove();
            completeBatch(null);
        } finally {
            current.set(previous);
            batchCompletionHandlers.set(handlers);
            batchResources.set(resources);
        }
    }

    /**
     * Captures the complete request context with this message bound as the current message.
     * <p>
     * This also works for framework paths that prepare an asynchronous callback outside a surrounding
     * {@link #apply(Function)} call. The context that was active before capturing is restored immediately.
     */
    public ThreadLocalContext.Snapshot captureContext() {
        DeserializingMessage previous = current.get();
        current.set(this);
        try {
            return ThreadLocalContext.capture();
        } finally {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        }
    }

    /**
     * Returns the lazily materialized logical message (payload, metadata, ID and timestamp).
     * Transport fields such as source, target, request ID and index are not part of that logical message.
     * <p>
     * Treat the serialized input as read-only after handing it to this wrapper: later mutations do not update an
     * already materialized logical message. Use {@link #withMessage(Message)} with an immutable Message replacement,
     * or deserialize a deliberately edited serialized envelope again before dispatching it.
     */
    @Override
    public Message toMessage() {
        if (message == null) {
            message = asMessage();
        }
        return message;
    }

    private Message asMessage() {
        Message m = new Message(getPayload(), getMetadata(), getMessageId(), getTimestamp());
        Long index = getIndex();
        return switch (messageType) {
            case SCHEDULE -> new Schedule(
                    m.getPayload(), m.getMetadata(), m.getMessageId(), m.getTimestamp(),
                    m.getMetadata().get(Schedule.scheduleIdMetadataKey),
                    index == null ? ApplyReads.now() : IndexUtils.timestampFromIndex(index));
            case WEBREQUEST -> new WebRequest(
                    m, delegate instanceof RestoredPayload ? null : ReceivedJsonBody.of(delegate.getSerializedObject()));
            case WEBRESPONSE -> new WebResponse(m);
            default -> m;
        };
    }

    @Override
    public Metadata getMetadata() {
        if (delegate != null) {
            return delegate.getSerializedObject().getMetadata();
        }
        return message == null ? null : message.getMetadata();
    }

    /**
     * Checks one metadata key without forcing an opaque serialized message to materialize its metadata wrapper.
     */
    public boolean containsMetadata(String key) {
        if (delegate != null) {
            return delegate.getSerializedObject()
                    .metadataContainsKey(key);
        }
        return message != null
               && message.getMetadata() != null
               && message.getMetadata().containsKey(key);
    }

    /**
     * Reads one metadata value without forcing an opaque serialized message to materialize its metadata wrapper.
     */
    public String getMetadataValue(String key) {
        if (delegate != null) {
            return delegate.getSerializedObject()
                    .getMetadataValue(key);
        }
        return message == null || message.getMetadata() == null
                ? null : message.getMetadata().get(key);
    }

    /**
     * Returns a message with replacement metadata while preserving the handling context, payload representation,
     * message type, and topic.
     */
    public DeserializingMessage withMetadata(Metadata metadata) {
        if (delegate != null) {
            var updated = delegate.getSerializedObject().withMetadata(metadata);
            var view = delegate instanceof RestoredPayload restored
                    ? new RestoredPayload(updated, restored.message)
                    : delegate instanceof AbstractSerializer.UntypedPayload<?> payload
                    ? new AbstractSerializer.UntypedPayload<>(updated, delegate.getObjectFunction(), payload.format)
                    : new DeserializingObject<>(updated, delegate.getObjectFunction());
            return withSameContext(new DeserializingMessage(view, messageType, topic, serializer));
        }
        DeserializingMessage result = withSameContext(new DeserializingMessage(
                message.withMetadata(metadata), messageType, topic, serializer));
        result.transportContext = transportContext;
        return result;
    }

    /**
     * Returns a message with a replacement payload, preserving metadata, message ID, timestamp, message type,
     * topic, handling context, and received transport fields (segment, index, source, target, and request ID).
     * The replacement is serialized lazily using its own payload type and revision.
     * Use {@link #withMessage(Message)} for a new logical envelope without inherited transport fields.
     */
    public DeserializingMessage withPayload(Object payload) {
        DeserializingMessage result = withSameContext(new DeserializingMessage(
                toMessage().withPayload(payload), messageType, topic, serializer));
        SerializedMessage source = delegate == null ? serializedMessage : delegate.getSerializedObject();
        result.transportContext = transportContext != null ? transportContext
                : source == null ? null : new TransportContext(source, getIndex());
        return result;
    }

    /**
     * Exposes a restored, same-type payload to handling code while retaining this message's serialized envelope.
     *
     * <p>This is intended for values restored from private storage, not for changing the event. Metadata-only
     * copies retain the original data, revision and index. A subsequent {@link #withPayload(Object)} or
     * {@link #withMessage(Message)} is a real replacement and uses ordinary serialization again.</p>
     *
     * @param payload the restored logical payload
     * @return a view with the restored payload and the unchanged serialized source
     */
    public DeserializingMessage withRestoredPayload(Object payload) {
        return new RestoredPayloadMessage(this, getSerializedObject(), toMessage().withPayload(payload));
    }

    /** The serialized source can differ from this payload, so a request body must never be read from that source. */
    private static final class RestoredPayload extends DeserializingObject<byte[], SerializedMessage> {
        private final Message message;

        private RestoredPayload(SerializedMessage serialized, Message message) {
            super(serialized, type -> type == Object.class ? message.getPayload() : message.getPayloadAs(type));
            this.message = message;
        }

        @Override
        public Class<?> getPayloadClass() {
            return message.getPayloadClass();
        }
    }

    private static final class RestoredPayloadMessage extends DeserializingMessage {
        private RestoredPayloadMessage(DeserializingMessage source, SerializedMessage serialized, Message message) {
            super(new RestoredPayload(serialized, message), source.messageType, source.topic, source.serializer);
            DeserializingMessage view = this;
            view.message = message;
            view.context = source.context;
        }

        @Override
        public DeserializingMessage withMetadata(Metadata metadata) {
            return new RestoredPayloadMessage(this, getSerializedObject().withMetadata(metadata),
                                              toMessage().withMetadata(metadata));
        }
    }

    /**
     * Replaces the complete logical message while retaining this wrapper's type, topic, serializer, and context.
     * Transport fields from the original message are not inherited.
     *
     * <p>Unlike {@link #withPayload(Object)}, this method deliberately retains the supplied message identity. It is
     * used when one handled message expands into several independently publishable model updates.</p>
     */
    public DeserializingMessage withMessage(Message message) {
        return withSameContext(new DeserializingMessage(message, messageType, topic, serializer));
    }

    @Override
    public String getMessageId() {
        if (delegate != null) {
            return delegate.getSerializedObject().getMessageId();
        }
        return message == null ? null : message.getMessageId();
    }

    /** The zero-based position of a message among the results of one stored message that an upcaster split. */
    private record SplitPart(int number) {
    }

    /** Whether this tracked command is one of several results of the same stored command after upcasting. */
    public boolean isSplitCommand() {
        return messageType == MessageType.COMMAND
               && (getContext(SplitPart.class).isPresent() || containsMetadata(SPLIT_PART_METADATA_KEY));
    }

    /**
     * Records the zero-based position of this message among the results of the stored message that an upcaster split.
     *
     * @hidden
     */
    public void setSplitPart(int number) {
        putContext(SplitPart.class, new SplitPart(number));
    }

    /**
     * Takes over the position of the given message if this is the same message, for example a copy that a handler made.
     *
     * @hidden
     */
    public void copySplitPart(DeserializingMessage source) {
        if (source != null && Objects.equals(getMessageId(), source.getMessageId())) {
            source.getContext(SplitPart.class).ifPresent(part -> putContext(SplitPart.class, part));
        }
    }

    /**
     * Returns an ID that this message does not share with the other results of the same stored message. An upcaster
     * that splits a message leaves its message ID on every result. The first result keeps that ID here, and so does a
     * message that was not split. The outcome is the same whenever the stored message is delivered again.
     *
     * @hidden
     */
    public String getPartId() {
        String sentPart = getMetadataValue(SPLIT_PART_METADATA_KEY);
        int part = getContext(SplitPart.class).map(SplitPart::number).orElse(0);
        if (part > 0) {
            // A result that was sent as a message of its own may be split again when it is read
            return getMessageId() + "$split-" + (sentPart == null ? "" : sentPart + ".") + part;
        }
        return sentPart == null || sentPart.equals("0") ? getMessageId() : getMessageId() + "$split-" + sentPart;
    }

    /**
     * Returns the stored message index, or a schedule deadline converted to an index for a locally constructed
     * schedule; other local messages return null.
     */
    public Long getIndex() {
        if (transportContext != null) {
            return transportContext.index();
        }
        if (delegate != null) {
            return delegate.getSerializedObject().getIndex();
        }
        return message instanceof Schedule schedule ? IndexUtils.indexFromTimestamp(schedule.getDeadline()) : null;
    }

    @Override
    public Instant getTimestamp() {
        if (delegate != null) {
            Long timestamp = delegate.getSerializedObject().getTimestamp();
            return timestamp == null ? null : Instant.ofEpochMilli(timestamp);
        }
        return message == null ? null : message.getTimestamp();
    }

    /**
     * Returns whether the message already has a deserialized representation.
     */
    public boolean isDeserialized() {
        return delegate == null || delegate.isDeserialized();
    }

    @Override
    public <V> V getPayload() {
        if (delegate != null) {
            return delegate.getPayload();
        }
        return message == null ? null : message.getPayload();
    }

    @Override
    public <R> R getPayloadAs(Type type) {
        if (delegate != null) {
            return messageType == MessageType.WEBREQUEST && !(delegate instanceof RestoredPayload)
                    ? ReceivedJsonBody.getPayloadAs(delegate, type) : delegate.getPayloadAs(type);
        }
        return message == null ? null : message.getPayloadAs(type);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public Class<?> getPayloadClass() {
        if (delegate != null) {
            Class<?> payloadClass = delegate.getPayloadClass();
            if (payloadClass != null) {
                return payloadClass;
            }
        }
        return message == null ? Void.class : message.getPayloadClass();
    }

    /**
     * Returns the serialized type name, or the payload class name for a locally constructed message; returns null
     * if no message is available.
     */
    public String getType() {
        if (delegate != null) {
            return delegate.getType();
        }
        return message == null ? null : message.getPayloadClass().getName();
    }

    /** Returns the fallback decoder format of an untyped payload, or {@code null} if none is known. */
    protected static String fallbackFormat(DeserializingMessage message) {
        return message.delegate instanceof AbstractSerializer.UntypedPayload<?> payload ? payload.format : null;
    }

    /**
     * Returns an already available serialized envelope without serializing a local message or consuming its payload.
     * This is useful for checking wire syntax before typed binding. An empty result means no serialized envelope
     * has been supplied or materialized; callers can still inspect the local payload directly.
     */
    public Optional<SerializedMessage> getSerializedObjectIfPresent() {
        return Optional.ofNullable(delegate == null ? serializedMessage : delegate.getSerializedObject());
    }

    /**
     * Returns the serialized message using this instance's serializer, serializing a local message when necessary.
     */
    public SerializedMessage getSerializedObject() {
        return getSerializedObject(serializer);
    }

    /**
     * Returns the existing serialized representation or lazily creates one using the supplied fallback serializer.
     * The fallback is only used for programmatically created messages that were not constructed with a serializer.
     */
    public SerializedMessage getSerializedObject(Serializer fallbackSerializer) {
        if (delegate != null) {
            return delegate.getSerializedObject();
        }
        if (serializedMessage == null) {
            SerializedMessage result = message.serialize(
                    serializer == null
                            ? Objects.requireNonNull(fallbackSerializer, "serializer")
                            : serializer);
            if (transportContext != null) {
                transportContext.applyTo(result);
            }
            serializedMessage = result;
        }
        return serializedMessage;
    }

    /**
     * Replaces the serialized payload data and recreates a deserializing message with the same handling context.
     */
    public DeserializingMessage withData(Data<byte[]> data) {
        var serializedMessage = getSerializedObject().withData(data);
        return withSameContext(serializer.deserializeMessage(serializedMessage, messageType));
    }

    DeserializingMessage withSameContext(DeserializingMessage result) {
        result.context = context;
        return result;
    }

    /**
     * Returns a message-scoped context value, computing and storing it when it is absent.
     *
     * @param contextKey the type key for the context value
     * @param provider   the provider used to compute the value when absent
     * @return the existing or computed context value
     */
    @SuppressWarnings("unchecked")
    @Synchronized
    public <T> T computeContextIfAbsent(Class<T> contextKey, Function<DeserializingMessage, ? extends T> provider) {
        if (context == null) {
            context = new ConcurrentHashMap<>(INITIAL_CONTEXT_CAPACITY);
        }
        return (T) context.computeIfAbsent(contextKey, k -> provider.apply(this));
    }

    /**
     * Returns a message-scoped context value.
     *
     * @param contextKey the type key for the context value
     * @return the context value, or {@link Optional#empty()} when absent
     */
    @SuppressWarnings("unchecked")
    @Synchronized
    public <T> Optional<T> getContext(Class<T> contextKey) {
        return Optional.ofNullable(context).map(c -> (T) c.get(contextKey));
    }

    /**
     * Stores a message-scoped context value.
     *
     * @param contextKey the type key for the context value
     * @param value      the context value to store
     * @return this message
     */
    @Synchronized
    public <T> DeserializingMessage putContext(Class<T> contextKey, T value) {
        if (context == null) {
            context = new ConcurrentHashMap<>(INITIAL_CONTEXT_CAPACITY);
        }
        context.put(contextKey, value);
        return this;
    }

    /**
     * Returns this message after removing one framework context value using copy-on-write semantics. Other messages
     * derived from the same source retain their context.
     */
    @Synchronized
    public DeserializingMessage withoutContext(Class<?> contextKey) {
        if (context != null && context.containsKey(contextKey)) {
            context = new ConcurrentHashMap<>(context);
            context.remove(contextKey);
        }
        return this;
    }

    /**
     * Returns the current {@link DeserializingMessage} being processed in this thread, or {@code null} if none is set.
     *
     * <p>This method provides direct (nullable) access to the thread-local message context. Prefer {@link #getOptionally()}
     * when you want to safely handle absence of context.
     *
     * <p>Note: This method should typically be called only inside handler code or interceptors
     * where a {@code DeserializingMessage} is known to be active.
     *
     * @return the current message or {@code null} if no message is being processed
     * @see #getOptionally()
     */
    public static DeserializingMessage getCurrent() {
        DeserializingMessage result = current.get();
        return result == null ? LocalExecution.currentMessage() : result;
    }

    /**
     * Runs an infrastructure lookup with the supplied thread-local message and restores the prior message.
     * This does not start or complete message handling or batch lifecycle callbacks.
     */
    public static <T> T withCurrent(DeserializingMessage message, Supplier<T> lookup) {
        DeserializingMessage previous = current.get();
        try {
            current.set(message);
            return lookup.get();
        } finally {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        }
    }

    /**
     * Returns whether this thread already has a regular deserializing-message context.
     *
     * <p>This method does not count a payload-first local execution that can be exposed through
     * {@link #getCurrent()}. It is intended for infrastructure that must avoid nesting a regular message context.</p>
     *
     * @return {@code true} if a regular message context is bound to the current thread
     */
    public static boolean hasThreadLocalContext() {
        return current.get() != null;
    }

    /**
     * Returns the current {@link DeserializingMessage} being processed in this thread, if available.
     *
     * <p>This method is safe to call in any thread and will return {@link Optional#empty()} if no message is currently being handled.
     * It is particularly useful for utility classes or exception handlers that want to conditionally access message metadata.
     *
     * <h4>Example</h4>
     * <pre>{@code
     * Optional<DeserializingMessage> message = DeserializingMessage.getOptionally();
     * message.map(DeserializingMessage::getPayloadType)
     *        .ifPresent(type -> log.debug("Handling message of type {}", type));
     * }</pre>
     *
     * @return an {@link Optional} containing the current message or empty if none is set
     * @see #getCurrent()
     */
    public static Optional<DeserializingMessage> getOptionally() {
        return Optional.ofNullable(getCurrent());
    }

    @Override
    public String toString() {
        return messageFormatter.apply(this);
    }
    
    
    /*
        Batch level
     */

    /**
     * Wraps a batch stream for sequential handling with each message installed as the current message. Fully
     * consuming the stream completes batch callbacks when there is no enclosing message scope; nested handling
     * leaves completion to that scope. Short-circuiting or closing the returned stream does not complete the
     * batch, and callers remain responsible for closing the input stream's resources.
     */
    public static Stream<DeserializingMessage> handleBatch(Stream<DeserializingMessage> batch) {
        return StreamSupport.stream(new MessageSpliterator(batch.spliterator()), false);
    }

    /**
     * Processes messages while exposing each message through {@link #getCurrent()} and completing batch-scoped
     * callbacks after the last message. This is the lower-allocation counterpart to {@link #handleBatch(Stream)} for
     * callers that already have an iterable batch. Nested calls leave completion to the enclosing message scope,
     * including when an action fails.
     */
    @SneakyThrows
    public static void forEachInBatch(Iterable<DeserializingMessage> batch,
                                      Consumer<? super DeserializingMessage> action) {
        if (batch instanceof List<?> messages) {
            @SuppressWarnings("unchecked")
            List<DeserializingMessage> typedMessages = (List<DeserializingMessage>) messages;
            forEachListInBatch(typedMessages, action);
            return;
        }
        DeserializingMessage previous = current.get();
        DeserializingMessage previousBatchMessage =
                messageBatchMessage.get();
        boolean ownsBatch = previousBatchMessage == null;
        MessageBatchResources sharedResources = ownsBatch
                ? new MessageBatchResources(
                        batch instanceof Collection<?> collection
                                ? collection.size() : -1)
                : previousBatchMessage.activeMessageBatchResources;
        int messageIndex = 0;
        boolean ownsCompletion = previous == null && LocalExecution.currentMessage() == null;
        try {
            for (DeserializingMessage message : batch) {
                try {
                    if (ownsBatch) {
                        activateMessageBatch(
                                message, sharedResources,
                                messageIndex++);
                    }
                    current.set(message);
                    action.accept(message);
                } finally {
                    current.set(previous);
                    restoreMessageBatchMessage(
                            previousBatchMessage, ownsBatch);
                }
            }
        } catch (Throwable e) {
            if (ownsCompletion) {
                completeBatch(e);
            }
            throw e;
        }
        if (ownsCompletion) {
            completeBatch(null);
        }
    }

    @SneakyThrows
    private static void forEachListInBatch(List<DeserializingMessage> messages,
                                           Consumer<? super DeserializingMessage> action) {
        DeserializingMessage previous = current.get();
        DeserializingMessage previousBatchMessage =
                messageBatchMessage.get();
        boolean ownsBatch = previousBatchMessage == null;
        MessageBatchResources sharedResources = ownsBatch
                ? new MessageBatchResources(messages.size())
                : previousBatchMessage.activeMessageBatchResources;
        boolean ownsCompletion = previous == null && LocalExecution.currentMessage() == null;
        try {
            for (int i = 0; i < messages.size(); i++) {
                DeserializingMessage message = messages.get(i);
                // A split upcast yields consecutive messages for the same transport index. Establish
                // this before the first part can be handed to an asynchronous handler.
                if (i + 1 < messages.size()) {
                    Long index = message.getIndex();
                    DeserializingMessage next = messages.get(i + 1);
                    if (index != null && index.equals(next.getIndex())) {
                        SplitPart part = message.computeContextIfAbsent(SplitPart.class, ignored -> new SplitPart(0));
                        next.setSplitPart(part.number() + 1);
                    }
                }
                if (ownsBatch) {
                    activateMessageBatch(
                            message, sharedResources, i);
                }
                current.set(message);
                action.accept(message);
            }
        } catch (Throwable e) {
            current.set(previous);
            restoreMessageBatchMessage(
                    previousBatchMessage, ownsBatch);
            if (ownsCompletion) {
                completeBatch(e);
            }
            throw e;
        }
        current.set(previous);
        restoreMessageBatchMessage(
                previousBatchMessage, ownsBatch);
        if (ownsCompletion) {
            completeBatch(null);
        }
    }

    /**
     * Registers a callback for the enclosing batch's completion, or invokes it immediately outside message handling.
     * A caught failure in nested message handling does not complete the enclosing batch or become its failure.
     *
     * @param executable callback receiving the error that escapes the owning scope, or {@code null} on success
     */
    @SneakyThrows
    public static void whenBatchCompletes(ThrowingConsumer<Throwable> executable) {
        if (getCurrent() == null) {
            executable.accept(null);
        } else {
            LocalExecution.markBatchContextUsed();
            if (batchCompletionHandlers.get() == null) {
                batchCompletionHandlers.set(new LinkedHashSet<>());
            }
            batchCompletionHandlers.get().add(ObjectUtils.asConsumer(executable));
        }
    }

    /**
     * Computes a resource in the current thread's handling-batch resource map using the key and prior value; a
     * null result removes the mapping.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <K, V> V computeForBatch(K key, BiFunction<? super K, ? super V, ? extends V> function) {
        return (V) getBatchResources().compute(key, (BiFunction) function);
    }

    /**
     * Returns the current thread's handling-batch resource or computes and stores it when absent. Unlike
     * message-batch resources, this map is not shared with asynchronous workers through captured request context.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <K, V> V computeForBatchIfAbsent(K key, Function<? super K, ? extends V> function) {
        return (V) getBatchResources().computeIfAbsent(key, (Function) function);
    }

    /**
     * Returns one resource shared by the complete current message batch, creating it when necessary.
     *
     * <p>Unlike {@link #computeForBatchIfAbsent(Object, Function)}, this resource participates in captured request
     * context and is therefore visible to asynchronous handler workers. The mapping function and returned value must
     * consequently be safe for concurrent use. Outside message-batch handling this method returns {@code null}.</p>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <K, V> V computeForMessageBatchIfAbsent(
            K key,
            Function<? super K, ? extends V> function) {
        DeserializingMessage batchMessage =
                messageBatchMessage.get();
        return batchMessage == null
                ? null
                : (V) batchMessage.activeMessageBatchResources
                        .values()
                        .computeIfAbsent(key, (Function) function);
    }

    /**
     * Returns a previously created asynchronous message-batch resource, or {@code null} outside that batch.
     */
    @SuppressWarnings("unchecked")
    public static <V> V getMessageBatchResource(Object key) {
        DeserializingMessage batchMessage =
                messageBatchMessage.get();
        return batchMessage == null
                ? null
                : (V) batchMessage.activeMessageBatchResources
                        .values().get(key);
    }

    /**
     * Returns the message at the current position of the tracking batch, or {@code null} outside a batch. While that
     * message is handled, this is also the result for messages that are handled locally as a consequence.
     */
    public static DeserializingMessage getMessageBatchMessage() {
        return messageBatchMessage.get();
    }

    /**
     * Returns the zero-based position of the current message in its tracking batch, or {@code -1} outside a batch.
     */
    public static int getMessageBatchIndex() {
        DeserializingMessage batchMessage =
                messageBatchMessage.get();
        return batchMessage == null
                ? -1 : batchMessage.activeMessageBatchIndex;
    }

    /**
     * Returns the routing segment of the current message-batch position, or {@code -1} outside a message batch.
     */
    public static int getMessageBatchSegment() {
        DeserializingMessage batchMessage =
                messageBatchMessage.get();
        return batchMessage == null
                ? -1 : segmentOf(batchMessage);
    }

    /**
     * Returns the known message count of the current batch, or {@code -1} when its source did not expose a size.
     */
    public static int getMessageBatchSize() {
        DeserializingMessage batchMessage =
                messageBatchMessage.get();
        return batchMessage == null
                ? -1
                : batchMessage.activeMessageBatchResources.size();
    }

    /**
     * Returns a resource from the current thread's handling-batch resource map, or null if absent.
     */
    @SuppressWarnings("unchecked")
    public static <V> V getBatchResource(Object key) {
        return (V) getBatchResources().get(key);
    }

    /**
     * Returns a resource from the current thread's handling-batch resource map, or the supplied default if the key
     * is absent.
     */
    @SuppressWarnings("unchecked")
    public static <V> V getBatchResourceOrDefault(Object key, V defaultValue) {
        return (V) getBatchResources().getOrDefault(key, defaultValue);
    }

    private static Map<Object, Object> getBatchResources() {
        LocalExecution.markBatchContextUsed();
        if (batchResources.get() == null) {
            batchResources.set(new HashMap<>());
        }
        return batchResources.get();
    }

    protected static class MessageSpliterator extends Spliterators.AbstractSpliterator<DeserializingMessage> {
        private final Spliterator<DeserializingMessage> upStream;
        private final MessageBatchResources sharedResources;
        private int messageIndex;

        public MessageSpliterator(Spliterator<DeserializingMessage> upStream) {
            super(upStream.estimateSize(), upStream.characteristics());
            this.upStream = upStream;
            DeserializingMessage activeMessage =
                    messageBatchMessage.get();
            this.sharedResources = activeMessage == null
                    ? new MessageBatchResources(
                            expectedSize(upStream.estimateSize()))
                    : activeMessage.activeMessageBatchResources;
        }

        @Override
        public boolean tryAdvance(Consumer<? super DeserializingMessage> action) {
            boolean hadNext;
            try {
                hadNext = upStream.tryAdvance(d -> {
                    DeserializingMessage previous = current.get();
                    DeserializingMessage previousBatchMessage =
                            messageBatchMessage.get();
                    boolean ownsBatch = previousBatchMessage == null;
                    try {
                        if (ownsBatch) {
                            activateMessageBatch(
                                    d, sharedResources,
                                    messageIndex++);
                        }
                        current.set(d);
                        action.accept(d);
                    } finally {
                        current.set(previous);
                        restoreMessageBatchMessage(
                                previousBatchMessage, ownsBatch);
                    }
                });
            } catch (Throwable e) {
                if (getCurrent() == null) {
                    onBatchCompletion(e);
                }
                throw e;
            }
            if (!hadNext && getCurrent() == null) {
                completeBatch(null);
            }
            return hadNext;
        }

        protected void onBatchCompletion(Throwable error) {
            completeBatch(error);
        }

    }

    private static void completeBatch(Throwable error) {
        Set<Consumer<Throwable>> handlers = batchCompletionHandlers.get();
        Map<Object, Object> resources = batchResources.get();
        if (handlers == null && resources == null) {
            return;
        }
        try {
            if (handlers != null) {
                batchCompletionHandlers.remove();
                AsyncCompletionScope.runAndAwait(() -> handlers.forEach(h -> h.accept(error)));
            }
        } finally {
            batchResources.remove();
            batchCompletionHandlers.remove();
        }
    }

    /**
     * Runs and clears batch-completion callbacks and resources after a payload-first local invocation.
     *
     * <p>This method is intended for Fluxzero handling infrastructure. Applications normally register callbacks with
     * {@link #whenBatchCompletes(ThrowingConsumer)} instead of completing a batch directly.</p>
     *
     * @param error the error that ended handling, or {@code null} after successful handling
     */
    public static void completeLocalBatch(Throwable error) {
        completeBatch(error);
    }

    private static void activateMessageBatch(
            DeserializingMessage message,
            MessageBatchResources resources,
            int index) {
        message.activeMessageBatchResources = resources;
        message.activeMessageBatchIndex = index;
        messageBatchMessage.set(message);
    }

    private static void restoreMessageBatchMessage(
            DeserializingMessage previous,
            boolean owned) {
        if (!owned) {
            return;
        }
        if (previous == null) {
            messageBatchMessage.remove();
        } else {
            messageBatchMessage.set(previous);
        }
    }

    private record MessageBatchResources(
            ConcurrentHashMap<Object, Object> values,
            int size) {
        private MessageBatchResources(int size) {
            this(new ConcurrentHashMap<>(), size);
        }
    }

    private static int expectedSize(long estimate) {
        return estimate < 0L || estimate > Integer.MAX_VALUE
                ? -1 : (int) estimate;
    }

    private static int segmentOf(
            DeserializingMessage message) {
        Integer segment = message.getSerializedObject()
                .getSegment();
        return segment == null ? -1 : segment;
    }
}
