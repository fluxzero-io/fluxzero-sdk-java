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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.UnknownSerializedTypeException;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.LocalHandlerResult;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import io.fluxzero.sdk.web.WebResponse;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.UnaryOperator;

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

    private Guarantee defaultGuarantee = Guarantee.NONE;
    private Guarantee requestGuarantee = Guarantee.SENT;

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
                        .withRequestGuarantee(requestGuarantee);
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
        List<SerializedMessage> serializedMessages = new ArrayList<>();
        for (Message message : messages) {
            Message original = message;
            boolean originalLocalOnly = isLocalOnly(original.getPayloadClass());
            message = interceptDispatch(original);
            if (message == null) {
                continue;
            }
            try {
                boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
                monitorDispatch(message, false, localOnly);
                Optional<CompletableFuture<Object>> localResult = localHandlerRegistry.handle(
                        localMessage(message, interceptor), !localOnly);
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
                } else if (localResult.get().isCompletedExceptionally()) {
                    try {
                        localResult.get().getNow(null);
                    } catch (CompletionException e) {
                        log.error("Handler failed to handle a {}",
                                  message.getPayloadClass().getSimpleName(), e.getCause());
                    }
                }
            } finally {
                dispatchInterceptor.completeLocalDispatch(message);
            }
        }
        if (!serializedMessages.isEmpty()) {
            try {
                SerializedMessage[] finalMessages = serializedMessages.stream().flatMap(
                        m -> ofNullable(interceptor.apply(m))).toArray(SerializedMessage[]::new);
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
        List<PendingRequest> requests = new ArrayList<>(messages.length);
        for (Message message : messages) {
            requests.add(prepareRequest(message, requestTimeout(message).orElse(null)));
        }
        return completeRequests(guarantee, requests);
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
        PendingRequest request;
        try {
            boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
            monitorDispatch(message, true, localOnly);
            LocalHandlerResult localResult = handleLocally(message, localOnly);
            if (localResult.isCompletedSuccessfully()) {
                return (R) responseMapper.mapPayload(localResult.getValue());
            }
            request = localResult.isHandled()
                    ? prepareLocalRequest(message, localResult.asFuture(), timeout)
                    : localOnly ? prepareMissingLocalHandler(message) : prepareExternalRequest(message, timeout);
        } finally {
            dispatchInterceptor.completeLocalDispatch(message);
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
        try {
            boolean localOnly = originalLocalOnly || isLocalOnly(message.getPayloadClass());
            monitorDispatch(message, true, localOnly);
            LocalHandlerResult localResult = handleLocally(message, localOnly);
            if (localResult.isHandled()) {
                return prepareLocalRequest(message, localResult.asFuture(), timeout);
            }
            return localOnly ? prepareMissingLocalHandler(message) : prepareExternalRequest(message, timeout);
        } finally {
            dispatchInterceptor.completeLocalDispatch(message);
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

    private static boolean isLocalOnly(Class<?> payloadClass) {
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

    private LocalHandlerResult handleLocally(Message message, boolean localOnly) {
        DeserializingMessage localMessage = localMessage(message);
        return localOnly ? localHandlerRegistry.handleResult(localMessage, false)
                : localHandlerRegistry.handleResult(localMessage);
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
        return setConsumerNamespace(
                new DeserializingMessage(message, messageType, topic, serializer),
                applicationNamespace ? null : namespace);
    }

    private PendingRequest prepareExternalRequest(Message message, Duration timeout) {
        SerializedMessage serializedMessage = dispatchInterceptor.modifySerializedMessage(
                message.serialize(serializer), message, messageType, topic);
        return serializedMessage == null ? PendingRequest.completed(emptyReturnMessage())
                : PendingRequest.external(serializedMessage, timeout);
    }

    private Message interceptDispatch(Message message) {
        return localHandlerRegistry.supportsDeferredExternalization()
                ? dispatchInterceptor.interceptLocalDispatch(message, messageType, topic, namespace)
                : dispatchInterceptor.interceptDispatch(message, messageType, topic, namespace);
    }

    private List<CompletableFuture<Message>> completeRequests(Guarantee guarantee, List<PendingRequest> requests) {
        List<PendingRequest> externalRequests = new ArrayList<>();
        for (PendingRequest request : requests) {
            if (request.isExternal()) {
                externalRequests.add(request);
            }
        }
        Map<SerializedMessage, CompletableFuture<Message>> externalResults = new IdentityHashMap<>();
        List<CompletableFuture<Message>> sentRequests = sendRequests(guarantee, externalRequests);
        for (int i = 0; i < externalRequests.size(); i++) {
            externalResults.put(externalRequests.get(i).serializedMessage(), sentRequests.get(i));
        }
        List<CompletableFuture<Message>> results = new ArrayList<>(requests.size());
        for (PendingRequest request : requests) {
            results.add(request.isExternal() ? externalResults.get(request.serializedMessage()) : request.result());
        }
        return results;
    }

    private CompletableFuture<Message> sendRequest(Guarantee guarantee, PendingRequest request) {
        SerializedMessage message = request.serializedMessage();
        CompletableFuture<SerializedMessage> result = sendRequest(guarantee, message, request.timeout());
        return trackCallback(message.getMessageId(), result.thenCompose(this::deserializeResponse));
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
        Map<SerializedMessage, Duration> requestTimeouts = new IdentityHashMap<>();
        List<SerializedMessage> serializedMessages = new ArrayList<>(requests.size());
        for (PendingRequest request : requests) {
            serializedMessages.add(request.serializedMessage());
            requestTimeouts.put(request.serializedMessage(), request.timeout());
        }
        List<CompletableFuture<SerializedMessage>> results = sendRequests(guarantee, serializedMessages, requestTimeouts);
        List<CompletableFuture<Message>> mappedResults = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            SerializedMessage request = serializedMessages.get(i);
            mappedResults.add(trackCallback(
                    request.getMessageId(), results.get(i).thenCompose(this::deserializeResponse)));
        }
        return mappedResults;
    }

    private List<CompletableFuture<SerializedMessage>> sendRequests(Guarantee guarantee, List<SerializedMessage> requests,
                                                                    Map<SerializedMessage, Duration> timeouts) {
        Duration firstTimeout = timeouts.get(requests.getFirst());
        boolean sameTimeout = requests.stream().allMatch(r -> Objects.equals(firstTimeout, timeouts.get(r)));
        if (sameTimeout) {
            var publication = new CompletableFuture<Void>();
            var results = firstTimeout == null ? requestHandler.sendRequests(
                    requests, m -> appendRequest(guarantee, publication, m.toArray(SerializedMessage[]::new)))
                    : requestHandler.sendRequests(
                            requests, m -> appendRequest(guarantee, publication, m.toArray(SerializedMessage[]::new)),
                            firstTimeout);
            publication.whenComplete((ignored, error) -> {
                if (error != null) {
                    results.forEach(result -> result.completeExceptionally(unwrap(error)));
                }
            });
            CompletableFuture<?> completion = results.size() == 1 ? results.getFirst()
                    : CompletableFuture.allOf(results.toArray(CompletableFuture[]::new));
            completion.whenComplete((ignored, error) -> publication.complete(null));
            return results;
        }
        return requests.stream().map(request -> sendRequest(guarantee, request, timeouts.get(request))).toList();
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

    private CompletableFuture<Message> deserializeResponse(SerializedMessage m) {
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
                        ? m.getData().getValue() : serializer.deserialize(m);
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
            return CompletableFuture.failedFuture(e);
        }
        if (result instanceof Throwable) {
            return CompletableFuture.failedFuture((Throwable) result);
        }
        Message message = new Message(result, m.getMetadata());
        if (messageType == MessageType.WEBREQUEST) {
            message = new WebResponse(message);
        }
        return CompletableFuture.completedFuture(message);
    }

    private CompletableFuture<Message> trackCallback(String messageId, CompletableFuture<Message> future) {
        callbacks.put(messageId, future);
        return future.whenComplete((m, e) -> callbacks.remove(messageId));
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
                                  Duration timeout) {
        static PendingRequest completed(CompletableFuture<Message> result) {
            return new PendingRequest(result, null, null);
        }

        static PendingRequest external(SerializedMessage serializedMessage, Duration timeout) {
            return new PendingRequest(null, serializedMessage, timeout);
        }

        boolean isExternal() {
            return serializedMessage != null;
        }
    }

    /**
     * Configures remote request/reply delivery before first use. Direct construction defaults to {@code SENT};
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

    @Override
    public void close() {
        waitForResults(Duration.ofSeconds(2), callbacks.values());
        super.close();
    }
}
