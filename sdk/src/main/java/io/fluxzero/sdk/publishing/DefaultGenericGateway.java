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

package io.fluxzero.sdk.publishing;

import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.jfr.FluxzeroJfr;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.UnknownSerializedTypeException;
import io.fluxzero.sdk.common.serialization.UnknownTypeStrategy;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.LocalHandlerResult;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import io.fluxzero.sdk.tracking.handling.TriggerParameterResolver;
import io.fluxzero.sdk.web.WebResponse;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.GenericTypeResolver.parameterize;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotationAs;
import static io.fluxzero.common.reflection.ReflectionUtils.getPackageAnnotations;
import static io.fluxzero.common.reflection.ReflectionUtils.getTypeMetadata;
import static io.fluxzero.sdk.common.ClientUtils.isApplicationNamespace;
import static io.fluxzero.sdk.common.ClientUtils.setConsumerNamespace;
import static io.fluxzero.sdk.common.ClientUtils.waitForResults;
import static java.lang.Thread.currentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.stream.Stream.ofNullable;

@Slf4j
public class DefaultGenericGateway extends AbstractNamespaced<GenericGateway> implements GenericGateway {
    private static final int PARALLEL_SERIALIZATION_THRESHOLD = Math.max(
            2, Integer.getInteger("fluxzero.parallelSerializationThreshold", 256));
    private static final int SERIALIZATION_CHUNK_SIZE = Math.max(
            PARALLEL_SERIALIZATION_THRESHOLD,
            Integer.getInteger("fluxzero.serializationChunkSize", 8_192));
    @Getter(AccessLevel.PRIVATE)
    private final Client client;
    private final GatewayClient gatewayClient;
    private final RequestHandler requestHandler;
    private final Serializer serializer;
    private final DispatchInterceptor dispatchInterceptor;
    private final MessageType messageType;
    private final String topic;
    private final String namespace;
    private final boolean applicationNamespace;
    @Delegate
    private final HandlerRegistry localHandlerRegistry;
    private final ResponseMapper responseMapper;
    private final ClassValue<PreparedDispatchEntry> preparedLocalDispatch = new ClassValue<>() {
        @Override
        protected PreparedDispatchEntry computeValue(Class<?> payloadClass) {
            return new PreparedDispatchEntry(payloadClass, dispatchInterceptor.prepareLocalDispatch(
                    new LocalDispatchDescriptor(payloadClass, messageType, topic)), isLocalOnly(payloadClass));
        }
    };
    private volatile PreparedDispatchEntry lastPreparedDispatch;

    private Guarantee defaultGuarantee = Guarantee.STORED;
    private Guarantee requestGuarantee = Guarantee.STORED;

    private Supplier<Duration> shutdownTimeout = () -> Duration.ofSeconds(2);

    private final Map<String, CompletableFuture<?>> callbacks = new ConcurrentHashMap<>();

    public DefaultGenericGateway(Client client, GatewayClient gatewayClient, RequestHandler requestHandler,
                                 Serializer serializer, DispatchInterceptor dispatchInterceptor,
                                 MessageType messageType, String topic, HandlerRegistry localHandlerRegistry,
                                 ResponseMapper responseMapper) {
        this.client = client;
        this.gatewayClient = gatewayClient;
        this.requestHandler = requestHandler;
        this.serializer = serializer;
        this.dispatchInterceptor = dispatchInterceptor;
        this.messageType = messageType;
        this.topic = topic;
        this.namespace = client.namespace();
        this.applicationNamespace = isApplicationNamespace(client);
        this.localHandlerRegistry = localHandlerRegistry;
        this.responseMapper = responseMapper;
    }

    @Override
    protected GenericGateway createForNamespace(String namespace) {
        Client clientForNamespace = client.forNamespace(namespace);
        RequestHandler requestHandlerForNamespace = requestHandler.forNamespace(namespace);
        return client == clientForNamespace ? this
                : new DefaultGenericGateway(clientForNamespace, clientForNamespace.getGatewayClient(messageType, topic),
                                            requestHandlerForNamespace, serializer, dispatchInterceptor,
                                            messageType, topic, localHandlerRegistry, responseMapper)
                        .withDefaultGuarantee(defaultGuarantee)
                        .withRequestGuarantee(requestGuarantee)
                        .withShutdownTimeout(shutdownTimeout);
    }

    @Override
    @SneakyThrows
    public CompletableFuture<Void> sendAndForget(Guarantee guarantee, Message... messages) {
        return sendAndForget(guarantee, UnaryOperator.identity(), messages);
    }

    @Override
    public CompletableFuture<Void> sendAndForget(Guarantee guarantee, UnaryOperator<SerializedMessage> interceptor,
                                                 Message... messages) {
        guarantee = guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
        if (messages.length >= PARALLEL_SERIALIZATION_THRESHOLD) {
            return sendAndForgetParallel(guarantee, interceptor, messages);
        }
        return dispatchSequentially(guarantee, interceptor, messages);
    }

    private CompletableFuture<Void> dispatchSequentially(Guarantee guarantee, UnaryOperator<SerializedMessage> interceptor,
                                                          Message... messages) {
        List<SerializedMessage> serializedMessages = new ArrayList<>();
        for (Message message : messages) {
            Message original = message;
            boolean originalLocalOnly = isLocalOnly(original.getPayloadClass());
            message = interceptDispatch(original);
            if (message == null) {
                continue;
            }
            DeserializingMessage localMessage = null;
            boolean published = false;
            try {
                boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
                monitorDispatch(message, false, localOnly);
                localMessage = localOnly ? localMessage(message)
                        : canSkipLocalHandling(message) ? null : localMessage(message, interceptor);
                Optional<CompletableFuture<Object>> localResult = localMessage == null ? Optional.empty()
                        : localOnly ? localHandlerRegistry.handle(localMessage, false)
                                : localHandlerRegistry.handle(localMessage);
                if (localResult.isEmpty()) {
                    if (localOnly) {
                        if (messageType.isRequest()) {
                            return CompletableFuture.failedFuture(
                                    new LocalOnlyDispatchException(message.getPayloadClass(), messageType));
                        }
                        continue;
                    }
                    SerializedMessage serializedMessage = dispatchInterceptor.modifySerializedMessage(
                            message.serialize(serializer), message, messageType, topic);
                    if (serializedMessage == null) {
                        continue;
                    }
                    serializedMessages.add(serializedMessage);
                    published = true;
                } else if (localResult.get().isCompletedExceptionally()) {
                    try {
                        localResult.get().getNow(null);
                    } catch (CompletionException e) {
                        log.error("Handler failed to handle a {}",
                                  message.getPayloadClass().getSimpleName(), e.getCause());
                    }
                }
            } finally {
                completeLocalDispatch(message, localMessage, published);
            }
        }
        if (!serializedMessages.isEmpty()) {
            try {
                SerializedMessage[] finalMessages = serializedMessages.stream().flatMap(
                        m -> ofNullable(updateRoute(interceptor.apply(m)))).toArray(SerializedMessage[]::new);
                if (finalMessages.length > 0) {
                    return AsyncCompletionScope.register(gatewayClient.append(guarantee, finalMessages));
                }
            } catch (Exception e) {
                throw new GatewayException(FluxzeroErrors.messageDispatchFailed(
                        messageType, topic, messages.length, e), e);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> sendAndForgetParallel(
            Guarantee guarantee, UnaryOperator<SerializedMessage> interceptor, Message[] messages) {
        if (messages.length > SERIALIZATION_CHUNK_SIZE) {
            List<CompletableFuture<Void>> chunks = new ArrayList<>(
                    Math.ceilDiv(messages.length, SERIALIZATION_CHUNK_SIZE));
            for (int offset = 0; offset < messages.length; offset += SERIALIZATION_CHUNK_SIZE) {
                chunks.add(sendAndForgetParallel(
                        guarantee, interceptor,
                        messages, offset,
                        Math.min(messages.length, offset + SERIALIZATION_CHUNK_SIZE)));
            }
            return CompletableFuture.allOf(chunks.toArray(CompletableFuture[]::new));
        }
        return sendAndForgetParallel(guarantee, interceptor, messages, 0, messages.length);
    }

    private CompletableFuture<Void> sendAndForgetParallel(
            Guarantee guarantee, UnaryOperator<SerializedMessage> interceptor,
            Message[] messages, int from, int until) {
        List<Message> externalMessages = new ArrayList<>(until - from);
        java.util.BitSet externalPublished = new java.util.BitSet();
        try {
            for (int index = from; index < until; index++) {
                Message candidate = messages[index];
                boolean originalLocalOnly = isLocalOnly(candidate.getPayloadClass());
                Message message = interceptDispatch(candidate);
                if (message == null) {
                    continue;
                }
                boolean external = false;
                DeserializingMessage localMessage = null;
                try {
                    boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
                    monitorDispatch(message, false, localOnly);
                    localMessage = localOnly ? localMessage(message)
                            : canSkipLocalHandling(message) ? null : localMessage(message, interceptor);
                    Optional<CompletableFuture<Object>> localResult = localMessage == null ? Optional.empty()
                            : localOnly ? localHandlerRegistry.handle(localMessage, false)
                                    : localHandlerRegistry.handle(localMessage);
                    if (localResult.isEmpty()) {
                        if (localOnly) {
                            if (messageType.isRequest()) {
                                return CompletableFuture.failedFuture(
                                        new LocalOnlyDispatchException(message.getPayloadClass(), messageType));
                            }
                        } else {
                            externalMessages.add(message);
                            external = true;
                        }
                    } else if (localResult.get().isCompletedExceptionally()) {
                        try {
                            localResult.get().getNow(null);
                        } catch (CompletionException e) {
                            log.error("Handler failed to handle a {}", message.getPayloadClass().getSimpleName(), e.getCause());
                        }
                    }
                } finally {
                    if (!external) {
                        completeLocalDispatch(message, localMessage, false);
                    }
                }
            }
            FluxzeroJfr.Batch serializationEvent = FluxzeroJfr.startBatch(
                    "sdk.command-gateway", "serialize", messageType.name(),
                    externalMessages.size(), 0L, 0L, 0L);
            List<SerializedMessage> serializedMessages;
            try {
                serializedMessages = serializeMessages(externalMessages);
                FluxzeroJfr.finish(serializationEvent, null);
            } catch (RuntimeException | Error failure) {
                FluxzeroJfr.finish(serializationEvent, failure);
                throw failure;
            }
            SerializedMessage[] finalMessages = new SerializedMessage[serializedMessages.size()];
            int resultSize = 0;
            for (int i = 0; i < serializedMessages.size(); i++) {
                Message message = externalMessages.get(i);
                SerializedMessage serialized = dispatchInterceptor.modifySerializedMessage(
                        serializedMessages.get(i), message, messageType, topic);
                if (serialized != null) {
                    serialized = interceptor.apply(serialized);
                    if (serialized != null) {
                        finalMessages[resultSize++] = updateRoute(serialized);
                        externalPublished.set(i);
                    }
                }
            }
            if (resultSize == 0) {
                return CompletableFuture.completedFuture(null);
            }
            return AsyncCompletionScope.register(gatewayClient.append(
                    guarantee, resultSize == finalMessages.length
                            ? finalMessages : java.util.Arrays.copyOf(finalMessages, resultSize)));
        } finally {
            // External candidates retain protected values until serialization and externalization have completed.
            completeExternalDispatches(externalMessages, externalPublished);
        }
    }

    @Override
    public List<CompletableFuture<Message>> sendForMessages(Message... messages) {
        return sendMessages(requestGuarantee, messages);
    }

    @Override
    public List<CompletableFuture<Message>> sendForMessages(Guarantee guarantee, Message... messages) {
        return guarantee == Guarantee.DEFAULT ? sendForMessages(messages)
                : sendMessages(resolveRequestGuarantee(guarantee), messages);
    }

    private List<CompletableFuture<Message>> sendMessages(Guarantee guarantee, Message... messages) {
        if (messages.length >= PARALLEL_SERIALIZATION_THRESHOLD) {
            if (messages.length > SERIALIZATION_CHUNK_SIZE) {
                List<CompletableFuture<Message>> results = new ArrayList<>(messages.length);
                for (int offset = 0; offset < messages.length; offset += SERIALIZATION_CHUNK_SIZE) {
                    Message[] chunk = java.util.Arrays.copyOfRange(
                            messages, offset,
                            Math.min(messages.length, offset + SERIALIZATION_CHUNK_SIZE));
                    results.addAll(completeRequests(guarantee, prepareRequests(chunk)));
                }
                return results;
            }
            return completeRequests(guarantee, prepareRequests(messages));
        }
        List<PendingRequest> requests = new ArrayList<>(messages.length);
        for (Message message : messages) {
            requests.add(prepareRequest(message, requestTimeout(message).orElse(null)));
        }
        return completeRequests(guarantee, requests);
    }

    private List<PendingRequest> prepareRequests(Message[] messages) {
        PendingRequest[] requests = new PendingRequest[messages.length];
        List<Message> externalMessages = new ArrayList<>(messages.length);
        int[] externalIndices = new int[messages.length];
        java.util.BitSet externalPublished = new java.util.BitSet();
        Duration[] externalTimeouts = new Duration[messages.length];
        int externalSize = 0;
        try {
            for (int i = 0; i < messages.length; i++) {
                Message original = messages[i];
                boolean originalLocalOnly = isLocalOnly(original.getPayloadClass());
                Duration timeout = requestTimeout(original).orElse(null);
                Message message = interceptDispatch(original);
                if (message == null) {
                    requests[i] = PendingRequest.completed(emptyReturnMessage());
                    continue;
                }
                boolean external = false;
                DeserializingMessage localMessage = null;
                try {
                    boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
                    monitorDispatch(message, true, localOnly);
                    localMessage = localCandidate(message, localOnly);
                    LocalHandlerResult localResult = handleLocally(localMessage, localOnly);
                    if (localResult.isHandled()) {
                        requests[i] = prepareLocalRequest(message, localResult.asFuture(), timeout);
                    } else {
                        if (localOnly) {
                            requests[i] = prepareMissingLocalHandler(message);
                        } else {
                            externalIndices[externalSize++] = i;
                            externalTimeouts[i] = timeout;
                            externalMessages.add(message);
                            external = true;
                        }
                    }
                } finally {
                    if (!external) {
                        completeLocalDispatch(message, localMessage, false);
                    }
                }
            }
            FluxzeroJfr.Batch serializationEvent = FluxzeroJfr.startBatch(
                    "sdk.command-gateway", "serialize", messageType.name(),
                    externalMessages.size(), 0L, 0L, 0L);
            List<SerializedMessage> serializedMessages;
            try {
                serializedMessages = serializeMessages(externalMessages);
                FluxzeroJfr.finish(serializationEvent, null);
            } catch (RuntimeException | Error failure) {
                FluxzeroJfr.finish(serializationEvent, failure);
                throw failure;
            }
            for (int i = 0; i < externalSize; i++) {
                int requestIndex = externalIndices[i];
                Message message = externalMessages.get(i);
                SerializedMessage serializedMessage = dispatchInterceptor.modifySerializedMessage(
                        serializedMessages.get(i), message, messageType, topic);
                if (serializedMessage == null) {
                    requests[requestIndex] = PendingRequest.completed(emptyReturnMessage());
                } else {
                    requests[requestIndex] = PendingRequest.external(
                            updateRoute(serializedMessage), externalTimeouts[requestIndex], responseType(message));
                    externalPublished.set(i);
                }
            }
            return java.util.Arrays.asList(requests);
        } finally {
            completeExternalDispatches(externalMessages, externalPublished);
        }
    }

    private List<SerializedMessage> serializeMessages(List<Message> messages) {
        if (messages.size() < PARALLEL_SERIALIZATION_THRESHOLD) {
            return messages.stream().map(message -> message.serialize(serializer)).toList();
        }
        SerializedMessage[] result = new SerializedMessage[messages.size()];
        int workers = Math.min(
                Runtime.getRuntime().availableProcessors(),
                Math.ceilDiv(messages.size(),
                             PARALLEL_SERIALIZATION_THRESHOLD));
        int chunkSize = Math.ceilDiv(messages.size(), workers);
        CompletableFuture<?>[] tasks = new CompletableFuture<?>[workers];
        ThreadLocalContext.Snapshot context = ThreadLocalContext.capture();
        for (int worker = 0; worker < workers; worker++) {
            int from = worker * chunkSize;
            int until = Math.min(
                    messages.size(), from + chunkSize);
            tasks[worker] = CompletableFuture.runAsync(() -> context.run(() -> {
                for (int index = from; index < until; index++) {
                    result[index] = messages.get(index)
                            .serialize(serializer);
                }
            }), io.fluxzero.common.ObjectUtils.cpuExecutor());
        }
        CompletableFuture.allOf(tasks).join();
        return java.util.Arrays.asList(result);
    }

    @Override
    @SneakyThrows
    @SuppressWarnings("unchecked")
    public <R> R sendAndWait(Object input) {
        if (input instanceof HasMessage hasMessage) {
            return sendAndWait(hasMessage.toMessage());
        }
        Class<?> payloadClass = input == null ? Void.class : input.getClass();
        PreparedDispatchEntry cachedDispatch = lastPreparedDispatch;
        boolean lastDispatch = cachedDispatch != null && cachedDispatch.payloadClass() == payloadClass;
        PreparedDispatchEntry preparedDispatch = lastDispatch
                ? cachedDispatch : preparedLocalDispatch.get(payloadClass);
        PreparedLocalDispatch dispatch = preparedDispatch.dispatch();
        if (!preparedDispatch.localOnly() && dispatch != null && applicationNamespace) {
            if (!lastDispatch) {
                lastPreparedDispatch = preparedDispatch;
            }
            LocalExecution result = LocalExecution.handle(
                    input, messageType, topic, serializer, dispatch, localHandlerRegistry);
            if (result != null) {
                try {
                    if (result.isCompletedSuccessfully()) {
                        return (R) responseMapper.mapPayload(result.getResult());
                    }
                    Message resultMessage = result.getResultMessage();
                    Duration timeout = sendAndWaitTimeout(resultMessage);
                    CompletableFuture<R> future = prepareLocalRequest(
                            resultMessage, result.getResultFuture(), timeout).result().thenApply(Message::getPayload);
                    return waitForResult(future, resultMessage, timeout);
                } finally {
                    result.releaseResult();
                }
            }
        }
        return sendAndWait(new Message(input));
    }

    private record PreparedDispatchEntry(Class<?> payloadClass, PreparedLocalDispatch dispatch, boolean localOnly) {
    }

    @Override
    @SneakyThrows
    public <R> R sendAndWait(Message message) {
        return sendAndWaitMessage(requestGuarantee, message);
    }

    @Override
    public <R> R sendAndWait(Object payload, Metadata metadata, Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? sendAndWait(payload, metadata)
                : sendAndWaitMessage(resolveRequestGuarantee(guarantee), new Message(payload, metadata));
    }

    @SneakyThrows
    private <R> R sendAndWaitMessage(Guarantee guarantee, Message message) {
        Duration timeout = sendAndWaitTimeout(message);
        Message original = message;
        boolean originalLocalOnly = isLocalOnly(original.getPayloadClass());
        message = interceptDispatch(original);
        if (message == null) {
            return null;
        }
        PendingRequest request = null;
        DeserializingMessage localMessage = null;
        try {
            boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
            monitorDispatch(message, true, localOnly);
            localMessage = localCandidate(message, localOnly);
            LocalHandlerResult localResult = handleLocally(localMessage, localOnly);
            if (localResult.isCompletedSuccessfully()) {
                return (R) responseMapper.mapPayload(localResult.getValue());
            }
            request = localResult.isHandled()
                    ? prepareLocalRequest(message, localResult.asFuture(), timeout)
                    : localOnly ? prepareMissingLocalHandler(message) : prepareExternalRequest(message, timeout);
        } finally {
            completeLocalDispatch(message, localMessage, request != null && request.isExternal());
        }
        CompletableFuture<R> future = (request.isExternal() ? sendRequest(guarantee, request) : request.result())
                .thenApply(Message::getPayload);
        return waitForResult(future, message, timeout);
    }

    private <R> R waitForResult(CompletableFuture<R> future, Message message, Duration timeout) throws Throwable {
        try {
            return future.get();
        } catch (InterruptedException e) {
            currentThread().interrupt();
            throw new GatewayException(FluxzeroErrors.threadInterrupted(
                    "the response", message.getMessageId(), message.getPayloadClass().getName()), e);
        } catch (ExecutionException e) {
            Throwable cause = unwrap(e.getCause());
            if (cause instanceof java.util.concurrent.TimeoutException) {
                throw new TimeoutException(FluxzeroErrors.requestTimedOut(
                        "request", message.getPayloadClass().getName(), message.getMessageId(), null,
                        MessageType.RESULT.name(), timeout));
            }
            throw cause;
        }
    }

    @Override
    public CompletableFuture<Message> sendForMessage(Message message, Duration timeout) {
        return sendSingle(requestGuarantee, message, timeout == null ? requestTimeout(message).orElse(null) : timeout);
    }

    @Override
    public CompletableFuture<Message> sendForMessage(Message message, Duration timeout, Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? sendForMessage(message, timeout)
                : sendSingle(resolveRequestGuarantee(guarantee), message,
                             timeout == null ? requestTimeout(message).orElse(null) : timeout);
    }

    private CompletableFuture<Message> sendSingle(Guarantee guarantee, Message message, Duration timeout) {
        PendingRequest request = prepareRequest(message, timeout);
        return request.isExternal() ? sendRequest(guarantee, request) : request.result();
    }

    private PendingRequest prepareRequest(Message message, Duration timeout) {
        Message original = message;
        boolean originalLocalOnly = isLocalOnly(original.getPayloadClass());
        message = interceptDispatch(original);
        if (message == null) {
            return PendingRequest.completed(emptyReturnMessage());
        }
        PendingRequest request = null;
        DeserializingMessage localMessage = null;
        try {
            boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
            monitorDispatch(message, true, localOnly);
            localMessage = localCandidate(message, localOnly);
            LocalHandlerResult localResult = handleLocally(localMessage, localOnly);
            request = localResult.isHandled() ? prepareLocalRequest(message, localResult.asFuture(), timeout)
                    : localOnly ? prepareMissingLocalHandler(message) : prepareExternalRequest(message, timeout);
            return request;
        } finally {
            completeLocalDispatch(message, localMessage, request != null && request.isExternal());
        }
    }

    private PendingRequest prepareLocalRequest(Message message, CompletableFuture<Object> localResult,
                                               Duration timeout) {
        CompletableFuture<Message> result = localResult.thenApply(responseMapper::map);
        if (timeout != null && !timeout.isNegative()) {
            result.orTimeout(timeout.toMillis(), MILLISECONDS);
        }
        return PendingRequest.completed(trackCallback(message.getMessageId(), result));
    }

    private boolean canSkipLocalHandling(Message message) {
        return localHandlerRegistry.canSkipLocalHandling(messageType, message.getPayloadClass());
    }

    /** Resolves the local-only policy of a payload type, including inherited package defaults. */
    public static boolean isLocalOnly(Class<?> payloadClass) {
        // Cache positive and negative scope decisions, never handler or interceptor state.
        return getTypeMetadata(payloadClass).specializedMetadata(LocalOnlyMetadata.class, LocalOnlyMetadata::resolve)
                .localOnly();
    }

    private record LocalOnlyMetadata(boolean localOnly) {
        private static LocalOnlyMetadata resolve(Class<?> payloadClass) {
            Optional<LocalOnly> typeAnnotation = getAnnotationAs(payloadClass, LocalOnly.class, LocalOnly.class);
            if (typeAnnotation.isPresent()) {
                return new LocalOnlyMetadata(typeAnnotation.get().value());
            }
            return new LocalOnlyMetadata(getPackageAnnotations(payloadClass.getPackage()).stream()
                    .filter(annotation -> annotation.annotationType() == LocalOnly.class
                                          || annotation.annotationType().isAnnotationPresent(LocalOnly.class))
                    .map(annotation -> getAnnotationAs(annotation, LocalOnly.class, LocalOnly.class))
                    .flatMap(Optional::stream)
                    .findFirst().map(LocalOnly::value).orElse(false));
        }
    }

    private void monitorDispatch(Message message, boolean request, boolean localOnly) {
        if (localOnly) {
            dispatchInterceptor.monitorLocalOnlyDispatch(message, messageType, topic, namespace, request);
        } else {
            dispatchInterceptor.monitorDispatch(message, messageType, topic, namespace, request);
        }
    }

    /*
        Returns the message to offer to local handlers, or null when local handling can be skipped.
     */
    private DeserializingMessage localCandidate(Message message, boolean localOnly) {
        return !localOnly && canSkipLocalHandling(message) ? null : localMessage(message);
    }

    private LocalHandlerResult handleLocally(DeserializingMessage localMessage, boolean localOnly) {
        if (localMessage == null) {
            return LocalHandlerResult.notHandled();
        }
        return localOnly ? localHandlerRegistry.handleResult(localMessage, false)
                : localHandlerRegistry.handleResult(localMessage);
    }

    /*
        Reports the outcome of a local dispatch candidate once it is final. A local handler that logs the message
        publishes it as well; when it defers that decision, for example until an asynchronous authorization check,
        the outcome is reported after the decision.
     */
    private void completeLocalDispatch(Message message, DeserializingMessage localMessage, boolean published) {
        CompletableFuture<Boolean> localPublication = localMessage == null
                ? null : LocalHandlerRegistry.getLocalPublication(localMessage);
        if (localPublication == null || published) {
            dispatchInterceptor.completeLocalDispatch(message, published);
        } else if (localPublication.isDone()) {
            dispatchInterceptor.completeLocalDispatch(message, localPublication.getNow(false));
        } else {
            localPublication.whenComplete((locallyPublished, ignored) -> dispatchInterceptor.completeLocalDispatch(
                    message, Boolean.TRUE.equals(locallyPublished)));
        }
    }

    private void completeExternalDispatches(List<Message> externalMessages, java.util.BitSet published) {
        for (int i = 0; i < externalMessages.size(); i++) {
            dispatchInterceptor.completeLocalDispatch(externalMessages.get(i), published.get(i));
        }
    }

    private PendingRequest prepareMissingLocalHandler(Message message) {
        return messageType.isRequest()
                ? PendingRequest.completed(CompletableFuture.failedFuture(
                        new LocalOnlyDispatchException(message.getPayloadClass(), messageType)))
                : PendingRequest.completed(emptyReturnMessage());
    }

    private DeserializingMessage localMessage(Message message, UnaryOperator<SerializedMessage> interceptor) {
        var local = localMessage(message);
        // A logging local handler can append directly, bypassing the gateway's final interceptor.
        return interceptor instanceof AutomaticMetrics metrics ? local.putContext(AutomaticMetrics.class, metrics) : local;
    }

    private DeserializingMessage localMessage(Message message) {
        return TriggerParameterResolver.rememberLocalTrigger(setConsumerNamespace(
                new DeserializingMessage(message, messageType, topic, serializer),
                applicationNamespace ? null : namespace));
    }

    private SerializedMessage updateRoute(SerializedMessage message) {
        return messageType == MessageType.WEBREQUEST
                ? io.fluxzero.sdk.web.WebRequestRoute.update(message) : message;
    }

    private PendingRequest prepareExternalRequest(Message message, Duration timeout) {
        SerializedMessage serializedMessage = dispatchInterceptor.modifySerializedMessage(
                message.serialize(serializer), message, messageType, topic);
        return serializedMessage == null ? PendingRequest.completed(emptyReturnMessage())
                : PendingRequest.external(updateRoute(serializedMessage), timeout, responseType(message));
    }

    // Keep only the declared type while the response is pending, not the request payload.
    private ParameterizedType responseType(Message message) {
        // A custom serializer may implement its own single-message decoding.
        if (messageType == MessageType.WEBREQUEST || serializer.getClass() != JacksonSerializer.class
            || !(message.getPayload() instanceof Request<?> request)) {
            return null;
        }
        try {
            if (!(request.responseType() instanceof ParameterizedType type)
                || !(type.getRawType() instanceof Class<?> raw) || Modifier.isAbstract(raw.getModifiers())
                || raw.getModule() == Object.class.getModule()
                || !getTypeMetadata(raw).specializedMetadata(ResponseParameters.class, ResponseParameters::inspect)
                        .unbounded()) {
                return null;
            }
            // Wildcards can erase a tighter bound on the DTO. Interfaces may have no reader of their own.
            Type[] arguments = type.getActualTypeArguments();
            for (Type argument : arguments) {
                if (!(argument instanceof Class<?> c) || Modifier.isAbstract(c.getModifiers())) {
                    return null;
                }
            }
            // An application-provided Type can capture the request. Only cache a detached type in Jackson.
            return parameterize(raw, arguments);
        } catch (Exception | LinkageError e) {
            // An optional hint (including an application override) must not prevent dispatch.
            log.debug("Could not resolve the response type for {}", request.getClass(), e);
            return null;
        }
    }

    private record ResponseParameters(boolean unbounded) {
        static ResponseParameters inspect(Class<?> type) {
            // A bound can provide its own creator. Only fill in parameters that erase to Object.
            return new ResponseParameters(Arrays.stream(type.getTypeParameters())
                    .allMatch(p -> p.getBounds().length == 1 && p.getBounds()[0] == Object.class));
        }
    }

    private Message interceptDispatch(Message message) {
        return localHandlerRegistry.supportsDeferredExternalization()
                ? dispatchInterceptor.interceptLocalDispatch(message, messageType, topic, namespace)
                : dispatchInterceptor.interceptDispatch(message, messageType, topic, namespace);
    }

    private List<CompletableFuture<Message>> completeRequests(Guarantee guarantee, List<PendingRequest> requests) {
        List<PendingRequest> externalRequests = new ArrayList<>();
        boolean allExternal = true;
        for (PendingRequest request : requests) {
            if (request.isExternal()) {
                externalRequests.add(request);
            } else {
                allExternal = false;
            }
        }
        List<CompletableFuture<Message>> sentRequests = sendRequests(guarantee, externalRequests);
        List<CompletableFuture<Message>> results;
        if (allExternal) {
            results = sentRequests;
        } else {
            results = new ArrayList<>(requests.size());
            int externalIndex = 0;
            for (PendingRequest request : requests) {
                results.add(request.isExternal() ? sentRequests.get(externalIndex++) : request.result());
            }
        }
        return results;
    }

    private CompletableFuture<Message> sendRequest(Guarantee guarantee, PendingRequest request) {
        SerializedMessage message = request.serializedMessage();
        CompletableFuture<SerializedMessage> result = sendRequest(guarantee, message, request.timeout());
        return mapResponse(message, result, request.responseType());
    }

    private CompletableFuture<Message> mapResponse(SerializedMessage request, CompletableFuture<SerializedMessage> result,
                                                    ParameterizedType responseType) {
        return trackCallback(request.getMessageId(), result.thenApply(m -> deserializeResponse(m, responseType)));
    }

    private CompletableFuture<SerializedMessage> sendRequest(Guarantee guarantee, SerializedMessage message, Duration timeout) {
        var publication = new CompletableFuture<Void>();
        CompletableFuture<SerializedMessage> result = timeout == null
                ? requestHandler.sendRequest(message, m -> appendRequest(guarantee, publication, m))
                : requestHandler.sendRequest(message, m -> appendRequest(guarantee, publication, m), timeout);
        publication.whenComplete((ignored, error) -> {
            if (error != null) {
                result.completeExceptionally(unwrap(error));
            }
        });
        // Release the bridge's response reference when the request finishes, without canceling the transport append.
        result.whenComplete((ignored, error) -> publication.complete(null));
        return result;
    }

    private void appendRequest(Guarantee guarantee, CompletableFuture<Void> publication, SerializedMessage... messages) {
        try {
            gatewayClient.append(guarantee, messages).whenComplete((ignored, error) -> {
                if (error == null) {
                    publication.complete(null);
                } else {
                    publication.completeExceptionally(unwrap(error));
                }
            });
        } catch (Exception error) {
            publication.completeExceptionally(error);
        }
    }

    private List<CompletableFuture<Message>> sendRequests(Guarantee guarantee, List<PendingRequest> requests) {
        if (requests.isEmpty()) {
            return List.of();
        }
        List<SerializedMessage> serializedMessages = new ArrayList<>(requests.size());
        Duration firstTimeout = requests.getFirst().timeout();
        boolean sameTimeout = true;
        for (int i = 0; i < requests.size(); i++) {
            PendingRequest request = requests.get(i);
            serializedMessages.add(request.serializedMessage());
            if (i > 0 && !Objects.equals(firstTimeout, request.timeout())) {
                sameTimeout = false;
            }
        }
        List<CompletableFuture<SerializedMessage>> results;
        if (sameTimeout) {
            var publication = new CompletableFuture<Void>();
            results = firstTimeout == null ? requestHandler.sendRequests(
                    serializedMessages, m -> appendRequest(guarantee, publication, m.toArray(SerializedMessage[]::new)))
                    : requestHandler.sendRequests(
                            serializedMessages, m -> appendRequest(guarantee, publication, m.toArray(SerializedMessage[]::new)),
                            firstTimeout);
            publication.whenComplete((ignored, error) -> {
                if (error != null) {
                    results.forEach(result -> result.completeExceptionally(unwrap(error)));
                }
            });
            CompletableFuture<?> completion = results.size() == 1 ? results.getFirst()
                    : CompletableFuture.allOf(results.toArray(CompletableFuture[]::new));
            completion.whenComplete((ignored, error) -> publication.complete(null));
        } else {
            results = new ArrayList<>(requests.size());
            for (PendingRequest request : requests) {
                results.add(sendRequest(guarantee, request.serializedMessage(), request.timeout()));
            }
        }
        List<CompletableFuture<Message>> mappedResults = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            SerializedMessage request = serializedMessages.get(i);
            mappedResults.add(mapResponse(request, results.get(i), requests.get(i).responseType()));
        }
        return mappedResults;
    }

    private Guarantee resolveRequestGuarantee(Guarantee guarantee) {
        return switch (Objects.requireNonNull(guarantee, "guarantee")) {
            case DEFAULT -> requestGuarantee;
            case NONE, SENT, STORED -> guarantee;
        };
    }

    private Optional<Duration> requestTimeout(Message message) {
        String timeoutMillis = message.getMetadata().get(RequestHandler.REQUEST_TIMEOUT_METADATA_KEY);
        if (timeoutMillis != null) {
            return Optional.of(Duration.ofMillis(Long.parseLong(timeoutMillis)));
        }
        return annotatedTimeout(message);
    }

    private Duration sendAndWaitTimeout(Message message) {
        return requestTimeout(message).orElse(Duration.ofMinutes(1));
    }

    private Optional<Duration> annotatedTimeout(Message message) {
        Timeout timeout = message.getPayloadClass().getAnnotation(Timeout.class);
        return timeout == null ? Optional.empty()
                : Optional.of(Duration.ofNanos(timeout.timeUnit().toNanos(timeout.value())));
    }

    private Throwable unwrap(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private Message deserializeResponse(SerializedMessage m, ParameterizedType responseType) {
        Object result;
        try {
            byte[] decodedBody = null;
            if (messageType == MessageType.WEBREQUEST) {
                var headers = WebResponse.getHeaders(m.getMetadata());
                if (List.of("gzip").equals(headers.get("Content-Encoding"))) {
                    var data = m.getData();
                    byte[] encoded = data.getValue();
                    // HEAD/304 may retain representation headers without carrying a body.
                    byte[] decoded = encoded.length == 0 ? encoded : CompressionAlgorithm.GZIP.decompress(encoded);
                    decodedBody = decoded;
                    if (decoded != encoded) {
                        // Decode before type resolution/upcasting; do not decode the body twice.
                        headers.remove("Content-Encoding");
                        if (headers.containsKey("Content-Length")) {
                            headers.put("Content-Length", List.of(String.valueOf(decoded.length)));
                        }
                        m = m.withData(new Data<>(decoded, data.getType(), data.getRevision(), data.getFormat()))
                                .withMetadata(m.getMetadata().with(WebResponse.headersKey, headers));
                    }
                }
            }
            // Streamed HTTP responses carry raw body bytes, not a serialized Java payload.
            // This also accepts chunks from older producers, which omit the serialized type and format.
            try {
                result = messageType == MessageType.WEBREQUEST && m.chunked()
                        ? m.getData().getValue() : deserializePayload(m, responseType);
            } catch (UnknownSerializedTypeException e) {
                if (messageType != MessageType.WEBREQUEST || m.chunked() || m.getData().getType() != null
                    || e.getSerializedType() != null) {
                    throw e;
                }
                // HEAD and other bodyless HTTP responses can retain a JSON content type without a Java type.
                // Give custom serializers/casters their usual opportunity before accepting this empty body.
                byte[] body = decodedBody == null ? m.getData().getValue() : decodedBody;
                if (body.length != 0) {
                    throw e;
                }
                result = body;
            }
        } catch (Exception e) {
            log.error("Failed to deserialize result with id {}", m.getMessageId(), e);
            return failedResponse(e);
        }
        if (result instanceof Throwable failure) {
            return failedResponse(failure);
        }
        Message message = new Message(result, m.getMetadata());
        if (messageType == MessageType.WEBREQUEST) {
            message = new WebResponse(message);
        }
        return message;
    }

    private Object deserializePayload(SerializedMessage message, ParameterizedType responseType) {
        // A generic DTO often carries just its raw class name. Never replace a concrete subtype,
        // an existing parameterization or an error with the type expected by the caller.
        if (responseType == null || !responseType.getRawType().getTypeName().equals(message.getData().getType())
            || !Data.JSON_FORMAT.equals(message.getData().getFormat())) {
            return serializer.deserialize(message);
        }
        var values = serializer.deserialize(Stream.of(message), UnknownTypeStrategy.FAIL).toList();
        if (values.size() != 1) {
            throw new DeserializationException("Expected one response after upcasting, got " + values.size());
        }
        var value = values.getFirst();
        if (message.getData().getType().equals(value.getType())) {
            try {
                return value.getPayloadAs(responseType);
            } catch (DeserializationException e) {
                // A concrete argument can still lack a contextual reader (e.g. a map key).
                // Reuse the upcast value and keep malformed input errors visible.
                if (!(e.getCause() instanceof InvalidDefinitionException)) {
                    throw e;
                }
            }
        }
        return value.getPayload();
    }

    private static Message failedResponse(Throwable failure) {
        // Preserve CompletableFuture's relay wrapping, including cancellation and JDK-specific
        // handling of a Throwable whose toString() fails. Successful responses need no extra future.
        return CompletableFuture.<Message>failedFuture(failure).copy().join();
    }

    private CompletableFuture<Message> trackCallback(String messageId, CompletableFuture<Message> future) {
        callbacks.put(messageId, future);
        return future.whenComplete((message, failure) -> callbacks.remove(messageId));
    }

    @Override
    public CompletableFuture<Void> setRetentionTime(Duration duration, Guarantee guarantee) {
        return AsyncCompletionScope.register(gatewayClient.setRetentionTime(
                duration, guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee));
    }

    @Override
    public CompletableFuture<Void> truncate(Guarantee guarantee) {
        return AsyncCompletionScope.register(gatewayClient.truncate(
                guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee));
    }

    protected CompletableFuture<Message> emptyReturnMessage() {
        CompletableFuture<Message> c = CompletableFuture.completedFuture(Message.asMessage(null));
        if (messageType == MessageType.WEBREQUEST) {
            c = c.thenApply(WebResponse::new);
        }
        return c;
    }

    private record PendingRequest(CompletableFuture<Message> result, SerializedMessage serializedMessage,
                                  Duration timeout, ParameterizedType responseType) {
        static PendingRequest completed(CompletableFuture<Message> result) {
            return new PendingRequest(result, null, null, null);
        }

        static PendingRequest external(SerializedMessage serializedMessage, Duration timeout,
                                       ParameterizedType responseType) {
            return new PendingRequest(null, serializedMessage, timeout, responseType);
        }

        boolean isExternal() {
            return serializedMessage != null;
        }
    }

    /**
     * Configures remote request/reply delivery before first use. Direct construction defaults to {@code STORED};
     * the standard builder resolves {@code fluxzero.publishing.defaultGuarantee} from its own property source,
     * independently of the defaults version. Namespace gateways inherit this value.
     * Business response completion does not await storage.
     *
     * @param guarantee concrete publication guarantee; {@code DEFAULT} is not allowed
     * @return this gateway
     */
    public DefaultGenericGateway withRequestGuarantee(Guarantee guarantee) {
        if (Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The request delivery guarantee must be concrete");
        }
        requestGuarantee = guarantee;
        return this;
    }

    /**
     * Configures the concrete application delivery default before first use. Namespace gateways inherit this value.
     * The standard builder resolves {@code fluxzero.publishing.defaultGuarantee} from its own property source.
     * This applies to both fire-and-forget and request/reply publication, including an explicit NONE.
     *
     * @param guarantee concrete delivery guarantee; {@code DEFAULT} is not allowed
     * @return this gateway
     */
    public DefaultGenericGateway withDefaultGuarantee(Guarantee guarantee) {
        if (Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        requestGuarantee = guarantee;
        return this;
    }

    /**
     * Sets the response grace period supplier before first use; namespace-specific gateways inherit it when created.
     * This is a programmatic alternative to {@link DefaultRequestHandler#SHUTDOWN_TIMEOUT_PROPERTY}.
     *
     * @param timeout supplies a non-negative response grace period when closing; zero skips waiting for outstanding responses
     * @return this gateway
     */
    public DefaultGenericGateway withShutdownTimeout(Supplier<Duration> timeout) {
        Duration initial = Objects.requireNonNull(timeout.get(), "Request shutdown timeout");
        if (initial.isNegative()) {
            throw new IllegalArgumentException("Request shutdown timeout must not be negative");
        }
        this.shutdownTimeout = timeout;
        return this;
    }

    @Override
    public void close() {
        Duration gracePeriod;
        try {
            gracePeriod = Objects.requireNonNull(shutdownTimeout.get(), "Request shutdown timeout");
            if (gracePeriod.isNegative()) {
                throw new IllegalArgumentException("Request shutdown timeout must not be negative");
            }
        } catch (RuntimeException e) {
            log.error("Cannot resolve request shutdown grace period; closing without waiting for responses", e);
            gracePeriod = Duration.ZERO;
        }
        if (!gracePeriod.isZero()) {
            waitForResults(gracePeriod, callbacks.values());
        }
        super.close();
    }
}
