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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.HandlerAssociations;
import io.fluxzero.sdk.tracking.handling.MutableHandler;
import io.fluxzero.sdk.tracking.handling.RepositoryProvider;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.lang.reflect.Executable;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.fluxzero.common.reflection.ReflectionUtils.getTypeAnnotation;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_PONG;
import static java.util.Optional.ofNullable;
import static java.util.stream.Stream.concat;

/**
 * A specialized {@link Handler} that manages lifecycle events and message dispatching for WebSocket endpoints annotated
 * with {@link SocketEndpoint}.
 * <p>
 * This handler supports:
 * <ul>
 *     <li>Instantiating and caching per-session WebSocket handler instances</li>
 *     <li>Delegating to the correct handler method (e.g., {@code @HandleSocketOpen}, {@code @HandleSocketMessage},
 *     {@code @HandleSocketPong}, {@code @HandleSocketClose})</li>
 *     <li>Managing handler lifecycle via {@link SocketEndpointWrapper}, including automatic cleanup and ping-based
 *     connection health checks</li>
 * </ul>
 * <p>
 * When a {@link DeserializingMessage} is received, the handler checks whether it represents a WebSocket request.
 * If so, it resolves or initializes a {@link SocketEndpointWrapper} associated with the given session ID and delegates
 * message handling to the appropriate method. For non-WebSocket messages, the handler behaves like a typical
 * {@link Handler} by invoking any matching method on the target class or on cached wrappers.
 * <p>
 * This class is primarily intended for internal use by the Fluxzero dispatcher infrastructure.
 *
 * @see SocketEndpoint
 * @see SocketSession
 * @see Handler
 * @see HandlerInvoker
 */
@Getter
@AllArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
@Slf4j
public class SocketEndpointHandler implements Handler<DeserializingMessage> {
    Class<?> targetClass;
    HandlerMatcher<Object, DeserializingMessage> targetMatcher, wrapperMatcher;
    Map<Object, SocketEndpointWrapper> repository;
    HandlerAssociations associations;
    /** Whether this handler closes its open connections on shutdown, which is arranged when the first one opens. */
    @Getter(AccessLevel.NONE)
    AtomicBoolean closesOnShutdown = new AtomicBoolean();
    @Getter(AccessLevel.NONE)
    AtomicBoolean shuttingDown = new AtomicBoolean();

    @Getter(lazy = true)
    SocketEndpoint socketEndpoint = getTypeAnnotation(targetClass, SocketEndpoint.class);

    public SocketEndpointHandler(Class<?> targetClass,
                                 HandlerMatcher<Object, DeserializingMessage> targetMatcher,
                                 HandlerMatcher<Object, DeserializingMessage> wrapperMatcher,
                                 RepositoryProvider repositoryProvider) {
        this(targetClass, targetMatcher, wrapperMatcher, repositoryProvider, List.of(), e -> null);
    }

    public SocketEndpointHandler(Class<?> targetClass,
                                 HandlerMatcher<Object, DeserializingMessage> targetMatcher,
                                 HandlerMatcher<Object, DeserializingMessage> wrapperMatcher,
                                 RepositoryProvider repositoryProvider,
                                 List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                 Function<Executable, ? extends java.lang.annotation.Annotation> methodAnnotationProvider) {
        this.targetClass = targetClass;
        this.targetMatcher = targetMatcher;
        this.wrapperMatcher = wrapperMatcher;
        this.repository = repositoryProvider.getRepository(ClassSessions.class)
                .computeIfAbsent(targetClass, type -> new ClassSessions());
        this.associations = new HandlerAssociations(targetClass, parameterResolvers, methodAnnotationProvider);
    }

    @Override
    public ConsumerFilter getConsumerFilter() {
        if (getClass() != SocketEndpointHandler.class || targetMatcher.getClass() != WebHandlerMatcher.class
            || wrapperMatcher.getClass() != WebHandlerMatcher.class) {
            return null;
        }
        // Existing sessions use the wrapper's lifecycle routes even when no target method matches their URL.
        return ConsumerFilter.union(List.of(((WebHandlerMatcher) targetMatcher).getConsumerFilter(),
                                            ((WebHandlerMatcher) wrapperMatcher).getConsumerFilter()));
    }

    @Override
    public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
        if (message.getMessageType() == MessageType.WEBREQUEST) {
            switch (WebRequest.getMethod(message.getMetadata())) {
                case WS_OPEN, WS_MESSAGE, WS_PONG, WS_CLOSE -> {
                    String sessionId = WebRequest.getSocketSessionId(message.getMetadata());
                    if (sessionId == null) {
                        log.warn("No sessionId found in message {}", message.getMessageId());
                        return Optional.empty();
                    }
                    return ofNullable(repository.computeIfAbsent(sessionId, sId -> {
                        if (!targetMatcher.canHandle(message)) {
                            return null;
                        }
                        closeOnShutdown();
                        return new SocketEndpointWrapper(
                                getSocketEndpoint(), new MutableHandler<>(targetClass, targetMatcher, false, null),
                                () -> repository.remove(sId), shuttingDown);
                    }))
                            .flatMap(wrapper -> {
                                Optional<HandlerInvoker> wrapperInvoker = wrapperMatcher.getInvoker(wrapper, message);
                                return wrapperInvoker.map(w -> {
                                    var targetInvoker = wrapper.targetHandler.getInvoker(message);
                                    if (targetInvoker.isEmpty()) {
                                        return w;
                                    }
                                    var t = targetInvoker.get();
                                    return new HandlerInvoker.DelegatingHandlerInvoker(t) {
                                        @Override
                                        public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                                            return w.invoke(resultCombiner);
                                        }
                                    };
                                });
                            });
                }
            }
        }
        if (!targetMatcher.canHandle(message)) {
            return Optional.empty();
        }
        var messageAssociations = associations.associations(message, targetMatcher.matchingMethods(message));
        var wrapperInvokers = repository.values().stream()
                // There is no instance yet while a connection opens, or if another handler handled the matching frame.
                .filter(wrapper -> wrapper.unwrap() != null)
                .filter(wrapper -> messageAssociations.isEmpty()
                                   || associations.matchesTarget(wrapper.unwrap(), messageAssociations))
                .flatMap(wrapper -> targetMatcher.getInvoker(wrapper.unwrap(), message).stream());
        return HandlerInvoker.join(concat(targetMatcher.getInvoker(null, message).stream(), wrapperInvokers).toList());
    }

    private void closeOnShutdown() {
        // One task for all connections, so a closed connection leaves nothing behind.
        Fluxzero.getOptionally().filter(fc -> closesOnShutdown.compareAndSet(false, true)).ifPresent(
                fc -> fc.beforeShutdown(() -> {
                    shuttingDown.set(true);
                    repository.values().forEach(wrapper -> ObjectUtils.tryRun(wrapper::shutDown));
                }));
    }

    @Override
    public String toString() {
        return "SocketEndpointHandler[%s]".formatted(targetClass);
    }

    /**
     * The open sessions of one endpoint class by session ID. Handlers of the same class share them across message types.
     */
    private static class ClassSessions extends ConcurrentHashMap<Object, SocketEndpointWrapper> {
    }

    /**
     * A stateful wrapper around a WebSocket endpoint instance, managing per-session behavior and message handling.
     * <p>
     * This class is created per WebSocket session and holds:
     * <ul>
     *     <li>A lazily instantiated target handler</li>
     *     <li>Connection health tracking (ping/pong logic)</li>
     *     <li>Automatic session cleanup via {@link Registration} hooks</li>
     *     <li>Delegation to matching methods for open, message, pong, and close events</li>
     * </ul>
     * <p>
     * When the first {@code @HandleSocketOpen} or {@code @HandleSocketMessage} message arrives for a session,
     * the target handler is initialized and stored. Subsequent WebSocket lifecycle messages (e.g. {@code @HandleSocketPong},
     * {@code @HandleSocketClose}) are routed to the correct methods on the same instance.
     * <p>
     * Ping scheduling and timeout behavior is based on the {@link SocketEndpoint#aliveCheck()} configuration.
     *
     * @see HandleSocketOpen
     * @see HandleSocketMessage
     * @see HandleSocketPong
     * @see HandleSocketClose
     * @see SocketEndpoint
     */
    @Path("*")
    @RequiredArgsConstructor
    public static class SocketEndpointWrapper {
        private final SocketEndpoint annotation;
        private final MutableHandler<DeserializingMessage> targetHandler;
        private final Registration closeCallback;
        private final AtomicBoolean shuttingDown;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean closedByShutdown = new AtomicBoolean();

        private volatile SocketSession session;
        /** Whether the connection was already closed when this endpoint got its first message. */
        private volatile boolean closedBefore;
        private volatile Registration pingDeadline;

        @Getter(lazy = true)
        private final Duration pingDelay = annotation.aliveCheck().value() ?
                Duration.of(annotation.aliveCheck().pingDelay(),
                            annotation.aliveCheck().timeUnit().toChronoUnit()) : null;
        @Getter(lazy = true)
        private final Duration pingTimeout = annotation.aliveCheck().value() ?
                Duration.of(annotation.aliveCheck().pingTimeout(),
                            annotation.aliveCheck().timeUnit().toChronoUnit()) : null;

        @HandleSocketOpen
        @HandleSocketMessage
        protected Object onOpenOrMessage(SocketSession session, DeserializingMessage message) {
            boolean opening = this.session == null;
            if (opening) {
                this.session = session;
                closedBefore = !session.isOpen();
                closed.set(false);
                targetHandler.onDelete(() -> abort(1000));
                trySchedulePing();
            }
            // A failed request is answered with an error. The connection stays usable, as with a failed future.
            boolean closeOnError = message.getContext(SocketRequest.class).isEmpty();
            try {
                Optional<HandlerInvoker> invoker = targetHandler.getInvoker(message);
                if (invoker.isEmpty() && targetHandler.isEmpty()) {
                    try {
                        targetHandler.instantiateTarget();
                    } catch (Throwable e) {
                        log.error(
                                "SocketEndpoint of type {} is missing a factory handler method or default constructor.",
                                targetHandler.getTargetClass());
                        closeOnError = true;
                        throw e;
                    }
                    invoker = targetHandler.instantiateTarget().getInvoker(message);
                }
                return invoker.map(HandlerInvoker::invoke).orElse(null);
            } catch (Throwable t) {
                if (closeOnError) {
                    abort(1006);
                }
                throw t;
            } finally {
                if (opening && shuttingDown.get()) {
                    // The shutdown may have skipped this connection, as its first message was still to be handled.
                    ObjectUtils.tryRun(this::shutDown);
                }
            }
        }

        @HandleSocketPong
        protected void onPong(DeserializingMessage message) {
            try {
                targetHandler.getInvoker(message).ifPresent(HandlerInvoker::invoke);
            } finally {
                ofNullable(pingDeadline).ifPresent(Registration::cancel);
                trySchedulePing();
            }
        }

        protected void trySchedulePing() {
            ofNullable(getPingDelay()).ifPresent(delay -> {
                if (session != null && isOpen()) {
                    var taskScheduler = Fluxzero.get().taskScheduler();
                    pingDeadline = taskScheduler.schedule(delay, () -> sendPing(getPingTimeout(), taskScheduler));
                }
            });
        }

        protected void sendPing(Duration pingTimeout, TaskScheduler taskScheduler) {
            if (isOpen()) {
                pingDeadline = taskScheduler.schedule(pingTimeout, () -> {
                    log.warn("Failed to get a ping response in time for session {}. Closing connection.",
                             session.sessionId());
                    abort(1002);
                    if (closedBefore) {
                        // The close may already have been handled before this endpoint existed.
                        release();
                    }
                });
                try {
                    session.sendPing(getClass().getSimpleName());
                } catch (Exception e) {
                    log.warn("Failed to send ping message", e);
                }
            }
        }

        @HandleSocketClose
        protected void onClose(DeserializingMessage message) {
            ofNullable(pingDeadline).ifPresent(Registration::cancel);
            try {
                targetHandler.getInvoker(message).ifPresent(HandlerInvoker::invoke);
            } finally {
                release();
            }
        }

        private void release() {
            if (closed.compareAndSet(false, true)) {
                closeCallback.cancel();
            }
        }

        private void shutDown() {
            // There is no session before the first message. It is already closed if another thread is closing it.
            if (session != null && session.isOpen() && closedByShutdown.compareAndSet(false, true)) {
                abort(1001);
            }
        }

        protected void abort(int closeCode) {
            if (isOpen()) {
                session.close(closeCode);
            }
        }

        protected boolean isOpen() {
            return !closed.get();
        }

        protected Object unwrap() {
            return targetHandler.getTarget();
        }
    }
}
