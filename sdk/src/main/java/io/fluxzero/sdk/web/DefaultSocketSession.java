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
import lombok.AllArgsConstructor;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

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
@AllArgsConstructor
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
    public Optional<HandlerInvoker> tryHandleRequest(DeserializingMessage message,
                                                     Handler<DeserializingMessage> handler) {
        SocketRequest request;
        byte[] frame;
        String format;
        try {
            var data = message.getSerializedObject().getData();
            frame = data.getValue();
            format = data.getFormat();
            request = JsonUtils.fromJson(frame, SocketRequest.class);
        } catch (Throwable ignored) {
            return Optional.empty();
        }
        if (request == null || !request.isValid()) {
            return Optional.empty();
        }
        var payload = message.withData(new Data<>(JsonUtils.asBytes(request.getRequest()), null, 0));
        return new RequestMessage(payload, frame, format)
                .apply(m -> handler.getInvoker(m)
                        .map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
                            @Override
                            public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                                return getSocketResponse();
                            }

                            @NotNull
                            private Object getSocketResponse() {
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

    private SocketResponse errorResponse(long requestId, Throwable error) {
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
        SocketResponse response;
        try {
            response = message.getPayloadAs(SocketResponse.class);
        } catch (Throwable ignored) {
            return Optional.empty();
        }
        if (response == null || !response.isValid()) {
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
        try {
            if (code < 1000 || code > 4999) {
                throw new IllegalArgumentException("Invalid code: " + code);
            }
            return sendMessage(Message.asMessage(String.valueOf(code)).addMetadata("function", "close"), guarantee);
        } finally {
            if (onClose()) {
                abortCallback.accept(this, code);
            }
        }
    }

    /**
     * Marks the session closed and fails pending requests. Returns true only for the first close transition.
     */
    public boolean onClose() {
        if (closed.compareAndSet(false, true)) {
            pendingRequests.values()
                    .forEach(f -> f.completeExceptionally(
                            new IllegalStateException("Websocket session %s has closed".formatted(sessionId))));
            return true;
        }
        return false;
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
