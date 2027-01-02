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

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.core.JsonToken;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.FunctionalException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.authentication.RefreshableUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static java.util.Optional.ofNullable;

/**
 * Default implementation of a {@link SocketSession} for managing Fluxzero WebSocket sessions.
 * <p>
 * This class handles bidirectional communication over a WebSocket session, including:
 * <ul>
 *     <li>Sending regular messages, pings, and close instructions using various {@link Guarantee} levels</li>
 *     <li>Sending and awaiting responses to {@link Request} objects via {@link SocketRequest}/{@link SocketResponse}</li>
 *     <li>Tracking and completing pending requests with timeout handling</li>
 *     <li>Dispatching and serializing socket messages using the configured {@link ResultGateway} and {@link TaskScheduler}</li>
 *     <li>Supporting graceful closure of sessions and safe completion of outstanding requests</li>
 * </ul>
 * Internally, this class uses a {@link ConcurrentHashMap} to track open request-response pairs and leverages
 * {@link HandlerInvoker} delegation to wrap handler execution and return results as {@link SocketResponse}s.
 * <p>
 * On receiving an incoming {@link SocketRequest}, it attempts to resolve and invoke the appropriate handler.
 * On receiving a {@link SocketResponse}, it attempts to match and complete the original request.
 * <p>
 * Sessions are identified by a unique session ID and can include custom headers. Delivery guarantees are honored
 * according to the underlying {@link ResultGateway} implementation.
 */
@RequiredArgsConstructor
@Slf4j
public class DefaultSocketSession implements SocketSession {
    @Getter
    @Accessors(fluent = true)
    private final String sessionId;
    @Getter(AccessLevel.PACKAGE)
    private final String namespace;
    private final String target;
    @Getter
    private final String url;
    @Getter
    private final Map<String, List<String>> headers;
    @Getter(AccessLevel.PACKAGE)
    private final RefreshableUser sessionUser;

    private final ResultGateway webResponseGateway;
    private final TaskScheduler taskScheduler;

    private final BiConsumer<DefaultSocketSession, Integer> abortCallback;

    private final AtomicBoolean closed = new AtomicBoolean();

    private final Map<Long, PendingRequest<?>> pendingRequests = new ConcurrentHashMap<>();

    /** The index of the message for which this session was created, or null if that message was not tracked. */
    @Setter(AccessLevel.PACKAGE)
    private volatile Long openIndex;

    /** The index of the message that closed this session, or -1 if it is open or was closed without a tracked message. */
    private final AtomicLong closeIndex = new AtomicLong(-1);

    private final AtomicBoolean expired = new AtomicBoolean();

    /** Whether this session was only created to close its connection, or to handle the close. */
    @Getter(AccessLevel.PACKAGE)
    @Setter(AccessLevel.PACKAGE)
    private volatile boolean temporary;

    /** Returns true the first time, so the removal of this session is only scheduled once. */
    boolean expire() {
        return expired.compareAndSet(false, true);
    }

    /**
     * Returns the user currently associated with this socket session.
     *
     * @return the current session user, or {@code null} if the session has no authenticated user
     */
    public User getUser() {
        return sessionUser.user();
    }

    @Override
    public CompletableFuture<Void> sendMessage(Object value, Guarantee guarantee) {
        return sendMessage(Message.asMessage(value).addMetadata("function", "message"), guarantee);
    }

    CompletableFuture<Void> sendMessage(Message message, Guarantee guarantee) {
        return webResponseGateway.respond(message.getPayload(), message.getMetadata().with("sessionId", sessionId),
                                          target, null, guarantee);
    }

    @Override
    public <R> CompletionStage<R> sendRequest(Request<R> request, Duration timeout) {
        SocketRequest socketRequest = SocketRequest.valueOf(request);
        CompletableFuture<R> response = taskScheduler.orTimeout(new CompletableFuture<R>()
                                                                        .whenComplete((r, e) -> pendingRequests.remove(
                                                                                socketRequest.getRequestId())),
                                                                timeout);
        pendingRequests.put(socketRequest.getRequestId(), new PendingRequest<>(request, response));
        if (isOpen()) {
            try {
                sendMessage(socketRequest);
            } catch (Throwable e) {
                log.error("Failed to send socket request {} of type {}",
                          socketRequest.getRequestId(), request == null ? null : request.getClass().getName(), e);
                response.completeExceptionally(e);
            }
        } else {
            response.completeExceptionally(
                    new IllegalStateException("Websocket session %s is no longer open".formatted(sessionId)));
        }
        return response;
    }

    /** A frame and the request in it, if any. Every socket handler sees each frame, so it is only parsed once. */
    private record ParsedFrame(Data<byte[]> data, SocketRequest request, Data<byte[]> payload) {
        static ParsedFrame of(DeserializingMessage message) {
            var data = message.getSerializedObject().getData();
            return message.getContext(ParsedFrame.class).filter(frame -> frame.data() == data).orElseGet(() -> {
                ParsedFrame result = parse(data);
                message.putContext(ParsedFrame.class, result);
                return result;
            });
        }

        private static ParsedFrame parse(Data<byte[]> data) {
            try {
                SocketRequest request = JsonUtils.fromJson(data.getValue(), SocketRequest.class);
                if (request != null && request.isValid()) {
                    return new ParsedFrame(data, request, new Data<>(JsonUtils.asBytes(request.getRequest()), null, 0));
                }
            } catch (Throwable ignored) {
            }
            return new ParsedFrame(data, null, null);
        }
    }

    static final class RequestMessage extends DeserializingMessage {
        final byte[] frame;
        final String format;

        RequestMessage(DeserializingMessage payload, byte[] frame, String format) {
            super(payload);
            this.frame = frame;
            this.format = format;
        }

        @Override
        public DeserializingMessage withMetadata(Metadata metadata) {
            return new RequestMessage(super.withMetadata(metadata), frame, format);
        }

        static boolean usesJsonDecoder(DeserializingMessage message) {
            return WebUtils.isJsonContentType(fallbackFormat(message));
        }
    }

    /**
     * Prepares an invoker for a valid socket request, wrapping synchronous or asynchronous results and failures in
     * correlated socket responses. Functional exception messages are preserved; other failures receive
     * {@code Request failed} while the original cause is logged with the request ID for diagnosis.
     * Returns empty for invalid requests or when no handler matches.
     */
    public static Optional<HandlerInvoker> tryHandleRequest(DeserializingMessage message,
                                                            Handler<DeserializingMessage> handler) {
        ParsedFrame frame = ParsedFrame.of(message);
        SocketRequest request = frame.request();
        if (request == null) {
            return Optional.empty();
        }
        // Another handler may have cached a request context for this frame, which has the envelope as its body.
        var payload = message.withData(frame.payload()).withoutContext(DefaultWebRequestContext.class);
        return new RequestMessage(payload, frame.data().getValue(), frame.data().getFormat())
                .apply(m -> handler.getInvoker(m)
                        .map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
                            @Override
                            public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                                return getSocketResponse();
                            }

                            @NotNull
                            private Object getSocketResponse() {
                                // Unlike the message type, the context survives interceptors that replace the payload.
                                m.putContext(SocketRequest.class, request);
                                try {
                                    Object result = delegate.invoke();
                                    if (result instanceof CompletableFuture<?> future) {
                                        return future.thenApply(r -> SocketResponse.success(
                                                        request.getRequestId(), JsonUtils.valueToTree(r)))
                                                .exceptionally(e -> errorResponse(request.getRequestId(), e));
                                    }
                                    return SocketResponse.success(request.getRequestId(),
                                                                  JsonUtils.valueToTree(result));
                                } catch (Throwable e) {
                                    return errorResponse(request.getRequestId(), e);
                                }
                            }
                        }));
    }

    private static SocketResponse errorResponse(long requestId, Throwable error) {
        Throwable cause = ofNullable(ObjectUtils.unwrapException(error)).orElse(error);
        if (cause instanceof FunctionalException) {
            return SocketResponse.error(requestId, ofNullable(cause.getMessage()).orElse("Request failed"));
        }
        // These failures are converted to results before the outer error-reporting interceptor sees them.
        log.error("Socket request {} failed", requestId, cause);
        return SocketResponse.error(requestId, "Request failed");
    }

    /**
     * Prepares an invoker that completes the pending request correlated with a valid socket response. Returns
     * empty for invalid responses; response errors and deserialization failures complete the pending future
     * exceptionally.
     */
    public Optional<HandlerInvoker> tryCompleteRequest(DeserializingMessage message) {
        return tryCompleteRequest(message, false);
    }

    Optional<HandlerInvoker> tryCompletePendingRequest(DeserializingMessage message) {
        if (pendingRequests.isEmpty()) {
            return Optional.empty();
        }
        // An oversized frame may still be a reply. Inspect only the envelope before asking the
        // configured decoder for a result. A request takes precedence even if it also has a result.
        var data = message.getSerializedObject().getData();
        if (SocketResponse.class.getName().equals(data.getType()) && !WebUtils.isJsonContentType(data.getFormat())
            && !"unknown".equals(data.getFormat())) {
            return tryCompleteRequest(message, true);
        }
        var view = data.byteArrayView();
        try (var parser = view == null ? JsonUtils.reader.createParser(data.getValue())
                : JsonUtils.reader.createParser(view.array(), view.offset(), view.length())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            boolean correlated = false, response = false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                var token = parser.nextToken();
                switch (name) {
                    case "request" -> { return Optional.empty(); }
                    case "requestId" -> {
                        if (correlated || token != JsonToken.VALUE_NUMBER_INT
                            || !pendingRequests.containsKey(parser.getLongValue())) {
                            return Optional.empty();
                        }
                        correlated = true;
                    }
                    case "result", "error" -> response = true;
                }
                parser.skipChildren();
            }
            if (!correlated || !response || parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                return Optional.empty();
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return tryCompleteRequest(message, true);
    }

    private Optional<HandlerInvoker> tryCompleteRequest(DeserializingMessage message, boolean pendingOnly) {
        SocketResponse response;
        try {
            response = message.getPayloadAs(SocketResponse.class);
        } catch (Throwable ignored) {
            return Optional.empty();
        }
        if (response == null || !response.isValid()
            || pendingOnly && !pendingRequests.containsKey(response.getRequestId())) {
            return Optional.empty();
        }
        return Optional.of(
                HandlerInvoker.run(() -> ofNullable(pendingRequests.remove(response.getRequestId()))
                        .ifPresentOrElse(
                                f -> {
                                    if (response.getError() != null) {
                                        f.completeExceptionally(new IllegalStateException(response.getError()));
                                        return;
                                    }
                                    try {
                                        Object result = response.deserialize(f.getRequest().responseType());
                                        f.completeSafely(result);
                                    } catch (Throwable e) {
                                        log.error("Error deserializing response for {}", response.getRequestId(), e);
                                        f.completeExceptionally(e);
                                    }
                                },
                                () -> log.warn("No outstanding socket request for response {}", response.getRequestId()))));
    }

    @Override
    public CompletableFuture<Void> sendPing(Object value, Guarantee guarantee) {
        return sendMessage(Message.asMessage(value).addMetadata("function", "ping"), guarantee);
    }

    @Override
    public CompletableFuture<Void> close(int code, Guarantee guarantee) {
        // Mark the session closed before sending, so a shutdown in the meantime does not close it again.
        boolean firstClose = closed.compareAndSet(false, true);
        try {
            if (code < 1000 || code > 4999) {
                throw new IllegalArgumentException("Invalid code: " + code);
            }
            return sendMessage(Message.asMessage(String.valueOf(code)).addMetadata("function", "close"), guarantee);
        } finally {
            if (firstClose) {
                failPendingRequests();
                abortCallback.accept(this, code);
            }
        }
    }

    /** Handles a message that closes this session. */
    void onClose(DeserializingMessage message) {
        ofNullable(message.getIndex()).ifPresent(closeIndex::set);
        onClose();
    }

    /**
     * Returns whether this session was closed before the given message. A consumer that runs behind can still get the
     * message that opened this session after another consumer handled its close, or while the application closes it.
     */
    boolean isClosedBefore(DeserializingMessage message) {
        if (isOpen()) {
            return false;
        }
        Long index = message.getIndex();
        return index == null || closeIndex.get() >= 0 && index > closeIndex.get()
               // a connection is only opened once
               || openIndex != null && index > openIndex
                  && WS_OPEN.equals(WebRequest.getMethod(message.getMetadata()));
    }

    /**
     * Marks the session closed and fails pending requests. Returns true only for the first close transition.
     */
    public boolean onClose() {
        if (closed.compareAndSet(false, true)) {
            failPendingRequests();
            return true;
        }
        return false;
    }

    private void failPendingRequests() {
        pendingRequests.values()
                .forEach(f -> f.completeExceptionally(
                        new IllegalStateException("Websocket session %s has closed".formatted(sessionId))));
    }

    @Override
    public boolean isOpen() {
        return !closed.get();
    }

    @Value
    static class PendingRequest<R> {
        Request<R> request;
        CompletableFuture<R> callback;

        public void completeExceptionally(Throwable failure) {
            callback.completeExceptionally(failure);
        }

        @SuppressWarnings("unchecked")
        public void completeSafely(Object result) {
            callback.complete((R) result);
        }
    }
}
