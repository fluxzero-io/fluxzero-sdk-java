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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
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
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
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
        } catch (RuntimeException | Error e) {
            current.set(previous);
            if (ownsBatch) {
                completeBatch(e);
            }
            throw e;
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
                    index == null ? Fluxzero.currentTime() : IndexUtils.timestampFromIndex(index));
            case WEBREQUEST -> new WebRequest(m, ReceivedJsonBody.of(delegate.getSerializedObject()));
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

    public DeserializingMessage withMetadata(Metadata metadata) {
        if (delegate != null) {
            return withSameContext(new DeserializingMessage(
                    delegate.getSerializedObject().withMetadata(metadata),
                    delegate.getObjectFunction(),
                    messageType,
                    topic,
                    serializer));
        }
        DeserializingMessage result = withSameContext(new DeserializingMessage(
                message.withMetadata(metadata), messageType, topic, serializer));
        result.transportContext = transportContext;
        return result;
    }

    /**
     * Replaces the payload while preserving identity, metadata, handling context, message type, topic, and
     * transport segment, index, source, target, and request ID. Serialization stays lazy and uses the new
     * payload's type and revision.
     */
    public DeserializingMessage withPayload(Object payload) {
        DeserializingMessage result = withSameContext(new DeserializingMessage(
                toMessage().withPayload(payload), messageType, topic, serializer));
        SerializedMessage source = delegate == null ? serializedMessage : delegate.getSerializedObject();
        result.transportContext = transportContext != null ? transportContext
                : source == null ? null : new TransportContext(source, getIndex());
        return result;
    }

    @Override
    public String getMessageId() {
        if (delegate != null) {
            return delegate.getSerializedObject().getMessageId();
        }
        return message == null ? null : message.getMessageId();
    }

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
            return messageType == MessageType.WEBREQUEST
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

    public String getType() {
        if (delegate != null) {
            return delegate.getType();
        }
        return message == null ? null : message.getPayloadClass().getName();
    }

    /** Returns the existing wire message without triggering serialization of a local payload. */
    public Optional<SerializedMessage> getSerializedObjectIfPresent() {
        return Optional.ofNullable(delegate == null ? serializedMessage : delegate.getSerializedObject());
    }

    public SerializedMessage getSerializedObject() {
        if (delegate != null) {
            return delegate.getSerializedObject();
        }
        if (serializedMessage == null) {
            SerializedMessage result = message.serialize(serializer);
            if (transportContext != null) {
                transportContext.applyTo(result);
            }
            serializedMessage = result;
        }
        return serializedMessage;
    }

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
            context = new ConcurrentHashMap<>();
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
            context = new ConcurrentHashMap<>();
        }
        context.put(contextKey, value);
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
        boolean ownsBatch = previous == null && LocalExecution.currentMessage() == null;
        try {
            for (DeserializingMessage message : batch) {
                try {
                    current.set(message);
                    action.accept(message);
                } finally {
                    current.set(previous);
                }
            }
        } catch (Throwable e) {
            if (ownsBatch) {
                completeBatch(e);
            }
            throw e;
        }
        if (ownsBatch) {
            completeBatch(null);
        }
    }

    @SneakyThrows
    private static void forEachListInBatch(List<DeserializingMessage> messages,
                                           Consumer<? super DeserializingMessage> action) {
        DeserializingMessage previous = current.get();
        boolean ownsBatch = previous == null && LocalExecution.currentMessage() == null;
        try {
            for (int i = 0; i < messages.size(); i++) {
                DeserializingMessage message = messages.get(i);
                current.set(message);
                action.accept(message);
            }
        } catch (Throwable e) {
            current.set(previous);
            if (ownsBatch) {
                completeBatch(e);
            }
            throw e;
        }
        current.set(previous);
        if (ownsBatch) {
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

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <K, V> V computeForBatch(K key, BiFunction<? super K, ? super V, ? extends V> function) {
        return (V) getBatchResources().compute(key, (BiFunction) function);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <K, V> V computeForBatchIfAbsent(K key, Function<? super K, ? extends V> function) {
        return (V) getBatchResources().computeIfAbsent(key, (Function) function);
    }

    @SuppressWarnings("unchecked")
    public static <V> V getBatchResource(Object key) {
        return (V) getBatchResources().get(key);
    }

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

        public MessageSpliterator(Spliterator<DeserializingMessage> upStream) {
            super(upStream.estimateSize(), upStream.characteristics());
            this.upStream = upStream;
        }

        @Override
        public boolean tryAdvance(Consumer<? super DeserializingMessage> action) {
            boolean hadNext;
            try {
                hadNext = upStream.tryAdvance(d -> {
                    DeserializingMessage previous = current.get();
                    try {
                        current.set(d);
                        action.accept(d);
                    } finally {
                        current.set(previous);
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
}
