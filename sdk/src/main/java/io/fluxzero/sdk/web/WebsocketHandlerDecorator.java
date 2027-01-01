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

package io.fluxzero.sdk.web;

import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.Handler.DelegatingHandler;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.authentication.RefreshableUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.common.reflection.ReflectionUtils.getAllMethods;
import static io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace;
import static io.fluxzero.sdk.common.ClientUtils.setConsumerNamespace;
import static io.fluxzero.sdk.web.DefaultWebRequestContext.getWebRequestContext;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_HANDSHAKE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_PONG;
import static io.fluxzero.sdk.web.HttpRequestMethod.isWebsocket;
import static io.fluxzero.sdk.web.WebRequest.requireSocketSessionId;
import static java.util.Arrays.asList;
import static java.util.Arrays.stream;
import static java.util.Optional.empty;
import static java.util.Optional.ofNullable;
import static java.util.stream.Stream.concat;

/**
 * Decorator that adds WebSocket session support to handler classes and enables parameter injection for
 * {@link SocketSession}.
 * <p>
 * This decorator supports {@code @HandleWeb}-annotated methods that interact over WebSocket connections, and
 * transparently manages the lifecycle of {@link SocketSession} instances. It implements both {@link HandlerDecorator}
 * and {@link ParameterResolver} to provide the following capabilities:
 *
 * <ul>
 *   <li>
 *     Automatically upgrades incoming {@code WS_HANDSHAKE} requests to WebSocket sessions <b>if</b> the handler
 *     includes methods annotated with {@link io.fluxzero.sdk.web.HandleSocketOpen} or similar,
 *     but does not explicitly handle the handshake itself. This ensures that endpoints which declare websocket handlers
 *     still result in a successful connection upgrade even without a dedicated handshake method.
 *   </li>
 *   <li>
 *     Delegates {@code WS_MESSAGE} requests to the associated {@link SocketSession} for message dispatch and response.
 *   </li>
 *   <li>
 *     Performs cleanup on {@code WS_CLOSE} requests, closing the session and invoking any associated
 *     {@link io.fluxzero.sdk.web.HandleSocketClose} handlers.
 *   </li>
 *   <li>
 *     Resolves {@link SocketSession} method parameters in applicable WebSocket handler methods.
 *   </li>
 * </ul>
 * <p>
 * This decorator also tracks open WebSocket sessions and ensures that message dispatch is session-aware. It works
 * transparently with the Fluxzero client’s message routing and tracking infrastructure.
 */
@RequiredArgsConstructor
@Slf4j
public class WebsocketHandlerDecorator implements HandlerDecorator, ParameterResolver<HasMessage> {
    private final ResultGateway webResponseGateway;
    private final Serializer serializer;
    private final TaskScheduler taskScheduler;

    /**
     * How long a closed session stays available to handlers that still have to handle the close, e.g. because their
     * consumer runs behind.
     */
    private static final Duration closedSessionRetention = Duration.ofMinutes(1);

    private final Set<String> websocketPaths = new CopyOnWriteArraySet<>();
    private final Map<SessionKey, DefaultSocketSession> openSessions = new ConcurrentHashMap<>();
    private final Set<Handler<DeserializingMessage>> websocketHandlers = new CopyOnWriteArraySet<>();
    private final Set<Class<?>> registeredRoutes = ConcurrentHashMap.newKeySet();
    private final Map<WebPattern, Integer> frameLimits = new LinkedHashMap<>();
    private volatile WebRouteMatcher<Integer> messageRoutes = new WebRouteMatcher<>();
    private volatile boolean limited;
    /** The socket methods of each class, including those of instances that have their own path. */
    private final Map<Class<?>, WebRouteMatcher<SocketPattern>> socketRoutes = new ConcurrentHashMap<>();
    private final Set<WebPattern> sessionPatterns = new LinkedHashSet<>();
    /** The paths of endpoints and of methods that use the session, regardless of the kind of frame, or null if there are none. */
    private volatile WebRouteMatcher<WebPattern> sessionRoutes;

    /**
     * Resolves a {@link SocketSession} parameter from the current {@link HasMessage} context.
     * <p>
     * The session is tracked per session ID and reused for subsequent requests over the same connection. If no session
     * exists for the current message's session ID, a new one is created.
     *
     * @param p                the method parameter being resolved
     * @param methodAnnotation the handler method's annotation (e.g. {@code @HandleWeb})
     * @return a function that resolves the {@link SocketSession} from the message
     */
    @Override
    public Function<HasMessage, Object> resolve(Parameter p, Annotation methodAnnotation) {
        return this::getOrCreateSocketSession;
    }

    protected DefaultSocketSession getOrCreateSocketSession(HasMessage m) {
        String namespace = m instanceof DeserializingMessage dm ? getConsumerNamespace(dm) : null;
        SessionKey key = new SessionKey(namespace, requireSocketSessionId(m.getMetadata()));
        return openSessions.computeIfAbsent(key, ignored -> {
            String target = m instanceof DeserializingMessage dm ? dm.getSerializedObject().getSource() : null;
            var session = new DefaultSocketSession(key.sessionId(), namespace, target,
                                                   WebRequest.getUrl(m.getMetadata()),
                                                   WebRequest.getHeaders(m.getMetadata()),
                                                   new RefreshableUser(User.getCurrent()),
                                                   webResponseGateway.forNamespace(namespace), taskScheduler,
                                                   this::onAbort);
            session.setOpenIndex(m instanceof DeserializingMessage dm ? dm.getIndex() : null);
            session.setTemporary(WS_CLOSE.equals(WebRequest.getMethod(m.getMetadata())));
            return session;
        });
    }

    /**
     * Determines whether this resolver supports injecting a {@link SocketSession} for the given method parameter.
     * <p>
     * The parameter must be assignable from {@link SocketSession}, and the method must be annotated with
     * {@link HandleWeb} (or a compatible meta-annotation).
     *
     * @param parameter        the parameter being resolved
     * @param methodAnnotation the annotation present on the handler method
     * @param value            the current message
     * @return {@code true} if the parameter should be resolved by this resolver
     */
    @Override
    public boolean matches(Parameter parameter, Annotation methodAnnotation, HasMessage value) {
        return SocketSession.class.isAssignableFrom(parameter.getType())
               && ReflectionUtils.isOrHas(methodAnnotation, HandleWeb.class);
    }

    @Override
    public boolean mayApply(Executable method, Class<?> targetClass) {
        if (!ReflectionUtils.isMethodAnnotationPresent(method, HandleWeb.class)) {
            return false;
        }
        for (Parameter parameter : method.getParameters()) {
            if (SocketSession.class.isAssignableFrom(parameter.getType())) {
                return true;
            }
        }
        return false;
    }

    protected void onAbort(DefaultSocketSession session, int code) {
        WebRequest abortRequest = WebRequest.builder()
                .headers(session.getHeaders()).url(session.getUrl())
                .method(WS_CLOSE).payload(String.valueOf(code)).build()
                .addMetadata("sessionId", session.sessionId());
        var message = setConsumerNamespace(new DeserializingMessage(abortRequest, WEBREQUEST, serializer),
                                           session.getNamespace());
        message.run(m -> {
            for (Handler<DeserializingMessage> handler : websocketHandlers) {
                try {
                    handler.getInvoker(message).ifPresent(HandlerInvoker::invoke);
                } catch (Throwable t) {
                    log.error("Failed to invoke @HandleClose method websocket handler: {}",
                              handler.getTargetClass(), t);
                }
            }
            closeSession(message);
        });
    }

    /**
     * Wraps a websocket-compatible handler with websocket-specific functionality.
     * <p>
     * If the target handler supports websocket patterns (e.g., {@code WS_HANDSHAKE} or {@code WS_MESSAGE}), it is
     * wrapped with logic to support automatic handshake negotiation, websocket message dispatch, and session cleanup on
     * close.
     *
     * @param handler the original handler
     * @return the wrapped handler with websocket support if applicable
     */
    @Override
    public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
        return lifecycleDecorator().andThen(handshakeDecorator()).wrap(handler);
    }

    /**
     * Returns a decorator that enables handshakes for discovered socket routes and leaves handlers without socket
     * routes unchanged.
     */
    public HandlerDecorator handshakeDecorator() {
        return handler -> {
            var socketPatterns = socketPatterns(handler);
            return socketPatterns.isEmpty() ? handler : enableHandshake(handler, socketPatterns);
        };
    }

    /**
     * Returns a decorator that applies socket session users, request handling, error closure, and close cleanup,
     * and registers decorated socket handlers for lifecycle management.
     */
    public HandlerDecorator lifecycleDecorator() {
        return handler -> {
            var patterns = socketPatterns(handler);
            if (patterns.isEmpty()) {
                return handler;
            }
            if (!registeredRoutes.contains(handler.getTargetClass())) {
                var config = HandlerConfiguration.builder().methodAnnotation(HandleWeb.class).build();
                registerFrameRoutes(handler.getTargetClass(), patterns.stream()
                        .filter(p -> config.methodMatches(p.executable().getDeclaringClass(), p.executable())).toList());
            }
            handler = useSessionUser(handler);
            handler = handleRequest(handler);
            handler = closeOnError(handler);
            websocketHandlers.add(handler);
            return cleanUpOnClose(handler);
        };
    }

    protected List<SocketPattern> socketPatterns(Handler<DeserializingMessage> handler) {
        Class<?> type = handler.getTargetClass();
        return concat(getAllMethods(type).stream(), stream(type.getDeclaredConstructors()))
                .flatMap(m -> WebUtils.getWebPatterns(type, null, m).stream()
                        .filter(p -> isWebsocket(p.getMethod()))
                        .map(p -> new SocketPattern(m, p))).toList();
    }

    private ConsumerFilter consumerFilter(Handler<DeserializingMessage> handler,
                                          List<ConsumerFilter.RoutePattern> additionalRoutes) {
        // Extensions may change matching or session semantics without describing those inputs.
        if (getClass() != WebsocketHandlerDecorator.class) {
            return null;
        }
        ConsumerFilter delegate = handler.getConsumerFilter();
        return additionalRoutes.isEmpty() ? delegate : ConsumerFilter.union(asList(delegate,
                ConsumerFilter.select(null, 0L, ConsumerFilter.VERSION, null, null, additionalRoutes, List.of())));
    }

    protected Handler<DeserializingMessage> enableHandshake(Handler<DeserializingMessage> handler,
                                                            List<SocketPattern> socketPatterns) {
        WebRouteMatcher<Object> handshakeRoutes = new WebRouteMatcher<>();
        socketPatterns.stream().map(SocketPattern::pattern)
                .filter(pattern -> !WS_HANDSHAKE.equals(pattern.getMethod()))
                .map(WebPattern::getPath).distinct().forEach(path -> handshakeRoutes.add(
                        new WebPattern(path, WS_HANDSHAKE, false, false), null));
        // Local and tracked handler factories share this decorator. A previous factory may own the actual
        // handshake, while synchronous consumer admission still needs to describe that locally handled input.
        // Automatic handshake matching inspects only the raw path, independently of the origin.
        var handshakeFilters = handshakeRoutes.consumerRoutes().stream()
                .map(route -> WebRequestRoute.patternForAnyOrigin(WS_HANDSHAKE, route.valueRegex())).toList();
        socketPatterns.stream().map(SocketPattern::pattern).filter(p -> WS_HANDSHAKE.equals(p.getMethod()))
                .map(WebPattern::getPath).distinct().forEach(websocketPaths::add);
        var pathsRequiringHandshake = socketPatterns.stream().map(SocketPattern::pattern).map(WebPattern::getPath)
                .distinct()
                .filter(websocketPaths::add).toList();
        if (!pathsRequiringHandshake.isEmpty()) {
            WebRouteMatcher<Executable> openHandlers = new WebRouteMatcher<>();
            WebRouteMatcher<Executable> messageHandlers = new WebRouteMatcher<>();
            WebRouteMatcher<Executable> pongHandlers = new WebRouteMatcher<>();
            WebRouteMatcher<Executable> closeHandlers = new WebRouteMatcher<>();
            socketPatterns.stream()
                    .filter(p -> pathsRequiringHandshake.contains(p.pattern().getPath()))
                    .forEach(p -> {
                        if (WS_OPEN.equals(p.pattern().getMethod())) {
                            openHandlers.add(p.pattern(), p.executable());
                        }
                        if (WS_MESSAGE.equals(p.pattern().getMethod())) {
                            messageHandlers.add(p.pattern(), p.executable());
                        }
                        if (WS_PONG.equals(p.pattern().getMethod())) {
                            pongHandlers.add(p.pattern(), p.executable());
                        }
                        if (WS_CLOSE.equals(p.pattern().getMethod())) {
                            closeHandlers.add(p.pattern(), p.executable());
                        }
                    });
            Class<?> targetClass = handler.getTargetClass();
            handler = new DelegatingHandler<DeserializingMessage>(handler) {
                @Override
                public ConsumerFilter getConsumerFilter() {
                    return consumerFilter(delegate, handshakeFilters);
                }

                @Override
                public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                    return delegate.getInvoker(message)
                            .or(() -> matches(message) ? autoHandshakeInvoker(message) : empty());
                }

                Optional<HandlerInvoker> autoHandshakeInvoker(DeserializingMessage message) {
                    DefaultWebRequestContext context = getWebRequestContext(message);
                    WebHandlerMatcher.putWebRequestDescription(message, context);
                    HandlerInvoker invoker = openHandlers
                            .match(WS_OPEN, context.getOrigin(), context.getRequestPath())
                            .map(WebRouteMatcher.Match::value)
                            .or(() -> messageHandlers.match(WS_MESSAGE, context.getOrigin(), context.getRequestPath())
                                    .map(WebRouteMatcher.Match::value))
                            .or(() -> pongHandlers.match(WS_PONG, context.getOrigin(), context.getRequestPath())
                                    .map(WebRouteMatcher.Match::value))
                            .or(() -> closeHandlers.match(WS_CLOSE, context.getOrigin(), context.getRequestPath())
                                    .map(WebRouteMatcher.Match::value))
                            .map(method -> HandlerInvoker.noOp(targetClass, method))
                            .orElseGet(HandlerInvoker::noOp);
                    return Optional.of(invoker);
                }

                boolean matches(DeserializingMessage message) {
                    return message.getMessageType() == WEBREQUEST
                           && WS_HANDSHAKE.equals(WebRequest.getMethod(message.getMetadata()))
                           && getWebRequestContext(message).matchesAny(pathsRequiringHandshake);
                }
            };
        } else if (!handshakeFilters.isEmpty()) {
            handler = new DelegatingHandler<DeserializingMessage>(handler) {
                @Override
                public ConsumerFilter getConsumerFilter() {
                    return consumerFilter(delegate, handshakeFilters);
                }

                @Override
                public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                    return delegate.getInvoker(message);
                }
            };
        }
        return handler;
    }

    protected Handler<DeserializingMessage> useSessionUser(Handler<DeserializingMessage> handler) {
        return new DelegatingHandler<DeserializingMessage>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                return consumerFilter(delegate, List.of());
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                if (message.getMessageType() != WEBREQUEST
                    || !isEstablishedWebsocketFrame(WebRequest.getMethod(message.getMetadata()))) {
                    return delegate.getInvoker(withSessionUser(message));
                }
                // Check this first, as the connection can be opened during the selection.
                boolean opened = ofNullable(WebRequest.getSocketSessionId(message.getMetadata()))
                        .map(id -> openSessions.get(sessionKey(message))).filter(DefaultSocketSession::isOpen)
                        .isPresent();
                // Other handlers of this message can add the user of the session while this one is being selected.
                var user = withSessionUser(message).getContext(RefreshableUser.class);
                var selected = delegate.getInvoker(message);
                Handler<DeserializingMessage> handler = delegate;
                // The user of the connection may be allowed to use a method that is refused before the opening.
                return selected.or(() -> opened ? Optional.empty() : refusedBeforeOpening(message))
                        .map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
                            private volatile Optional<HandlerInvoker> current = selected;

                            @Override
                            public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                                if (!withSessionUser(message).getContext(RefreshableUser.class).equals(user)) {
                                    // The connection was opened after this handler was selected, e.g. by the previous
                                    // message in the same batch. Select again, as the user of the session matters.
                                    current = message.apply(handler::getInvoker);
                                }
                                return current.map(h -> h.invoke(resultCombiner)).orElse(null);
                            }

                            @Override
                            public boolean isPassive() {
                                return current.orElse(delegate).isPassive();
                            }

                            @Override
                            public boolean wasSkipped() {
                                return current.map(HandlerInvoker::wasSkipped).orElse(true);
                            }
                        });
            }

            Optional<HandlerInvoker> refusedBeforeOpening(DeserializingMessage message) {
                // Only tracked messages are selected before earlier messages have been handled.
                if (message.getIndex() == null || !usesSession(message)) {
                    return Optional.empty();
                }
                // If the method stays refused, the invocation counts as skipped. Interceptors of the consumer do see it.
                return ofNullable(socketRoutes.get(getTargetClass()))
                        .flatMap(routes -> route(routes, WebRequest.getMethod(message.getMetadata()), message))
                        .map(route -> HandlerInvoker.noOp(getTargetClass(), route.executable()));
            }
        };
    }

    protected DeserializingMessage withSessionUser(DeserializingMessage message) {
        String method = WebRequest.getMethod(message.getMetadata());
        if (message.getMessageType() == WEBREQUEST
            && (WS_OPEN.equals(method) || WS_MESSAGE.equals(method) || WS_PONG.equals(method))) {
            // A closed session stays available for a while. This message belongs to a new connection with the same ID.
            ofNullable(WebRequest.getSocketSessionId(message.getMetadata())).ifPresent(
                    sessionId -> openSessions.computeIfPresent(
                            new SessionKey(getConsumerNamespace(message), sessionId),
                            (key, session) -> session.isClosedBefore(message) ? null : session));
        }
        if (message.getMessageType() != WEBREQUEST || !isEstablishedWebsocketFrame(method)) {
            return message;
        }
        return ofNullable(WebRequest.getSocketSessionId(message.getMetadata()))
                .flatMap(sessionId -> ofNullable(
                        openSessions.get(new SessionKey(getConsumerNamespace(message), sessionId))))
                .map(session -> message.putContext(RefreshableUser.class, session.getSessionUser()))
                .orElse(message);
    }

    private boolean isEstablishedWebsocketFrame(String method) {
        return switch (method) {
            case WS_MESSAGE, WS_PONG, WS_CLOSE -> true;
            case null, default -> false;
        };
    }

    void registerFrameRoutes(Class<?> type, WebRouteMatcher<WebHandlerMatcher.WebMethodMatcher> routes) {
        if (type == SocketEndpointHandler.SocketEndpointWrapper.class) {
            return; // matches every path, so it does not tell which connections belong to this application
        }
        registeredRoutes.add(type);
        registerFrameRoutes(type, routes.values().filter(route -> isWebsocket(route.pattern().getMethod()))
                .map(route -> new SocketPattern(route.matcher().getExecutable(), route.pattern())).toList());
    }

    // Sessions are shared. Every controller can see a frame before its endpoint is selected.
    private synchronized void registerFrameRoutes(Class<?> type, List<SocketPattern> patterns) {
        for (var route : patterns) {
            if (WS_MESSAGE.equals(route.pattern().getMethod())) {
                int limit = WebBodyPolicy.of(route.executable()).maxBytes();
                frameLimits.put(route.pattern(), limit);
                limited |= limit >= 0;
            }
        }
        // Include unlimited routes so a more specific route can override a limited wildcard.
        var routes = new WebRouteMatcher<Integer>();
        frameLimits.forEach(routes::add);
        messageRoutes = routes;
        socketRoutes.compute(type, (t, known) -> {
            var result = new WebRouteMatcher<SocketPattern>();
            concat(known == null ? Stream.empty() : known.values(), patterns.stream()).distinct()
                    .forEach(p -> result.add(p.pattern(), p));
            return result;
        });
        boolean endpoint = ReflectionUtils.getTypeAnnotation(type, SocketEndpoint.class) != null;
        if (sessionPatterns.addAll(patterns.stream().filter(p -> endpoint || mayApply(p.executable(), type))
                                           .map(p -> new WebPattern(p.pattern().getUri(), WS_MESSAGE)).toList())) {
            var sessions = new WebRouteMatcher<WebPattern>();
            sessionPatterns.forEach(p -> sessions.add(p, p));
            sessionRoutes = sessions;
        }
    }

    /** Returns whether a handler for this connection uses its session, so the session exists or will be created. */
    private boolean usesSession(DeserializingMessage message) {
        return sessionRoutes != null && route(sessionRoutes, WS_MESSAGE, message).isPresent();
    }

    private static <T> Optional<T> route(WebRouteMatcher<T> routes, String method, DeserializingMessage message) {
        // A cached request context here would retain the envelope as the body of the inner request.
        URI uri = URI.create(message.getMetadata().containsKey(WebRequest.urlKey)
                                     ? WebRequest.getUrl(message.getMetadata()) : "");
        String origin = WebRequestRoute.origin(uri);
        return routes.match(method, origin.isEmpty() ? null : origin, uri.getRawPath())
                .map(WebRouteMatcher.Match::value);
    }

    protected Handler<DeserializingMessage> handleRequest(Handler<DeserializingMessage> handler) {
        return new DelegatingHandler<DeserializingMessage>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                // Responses complete pending requests by session/request id, even when their path differs.
                return consumerFilter(delegate, List.of(WebRequestRoute.anyRoute(WS_MESSAGE)));
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                if (!matches(message)) {
                    return delegate.getInvoker(message);
                }
                var session = ofNullable(openSessions.get(sessionKey(message)));
                // This is a request limit. A reply to an outstanding call belongs to the session.
                if (limited && route(messageRoutes, WS_MESSAGE, message).filter(l -> l >= 0 && WebBodyPolicy.tooLarge(
                        message.getSerializedObject().getData(), l)).isPresent()) {
                    return session.flatMap(s -> s.tryCompletePendingRequest(message))
                            .or(() -> delegate.getInvoker(message));
                }
                // Without sessions, messages are handled as they are. This also skips frames of other applications.
                if (session.isEmpty() && !usesSession(message)) {
                    return delegate.getInvoker(message);
                }
                // The first request can arrive before any handler used the session.
                return DefaultSocketSession.tryHandleRequest(message, delegate)
                        .or(() -> session.flatMap(s -> s.tryCompleteRequest(message)))
                        .or(() -> delegate.getInvoker(message));
            }

            boolean matches(DeserializingMessage message) {
                return message.getMessageType() == WEBREQUEST
                       && WS_MESSAGE.equals(WebRequest.getMethod(message.getMetadata()));
            }
        };
    }

    protected Handler<DeserializingMessage> closeOnError(Handler<DeserializingMessage> handler) {
        return new DelegatingHandler<DeserializingMessage>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                return consumerFilter(delegate, List.of());
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                if (!matches(message)) {
                    return delegate.getInvoker(message);
                }
                return delegate.getInvoker(message)
                        .map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
                            @Override
                            public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                                try {
                                    return delegate.invoke(resultCombiner);
                                } catch (Throwable e) {
                                    try {
                                        boolean exists = openSessions.containsKey(sessionKey(message));
                                        var session = getOrCreateSocketSession(message);
                                        if (!exists) {
                                            session.setTemporary(true);
                                        }
                                        session.close();
                                    } catch (Throwable t) {
                                        e.addSuppressed(t);
                                    }
                                    throw e;
                                }
                            }
                        });
            }

            boolean matches(DeserializingMessage message) {
                if (message.getMessageType() == WEBREQUEST) {
                    switch (WebRequest.getMethod(message.getMetadata())) {
                        case WS_OPEN, WS_MESSAGE -> {
                            return true;
                        }
                    }
                }
                return false;
            }
        };
    }

    protected Handler<DeserializingMessage> cleanUpOnClose(Handler<DeserializingMessage> handler) {
        return new DelegatingHandler<DeserializingMessage>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                // Cleanup is correlated by session id, not by the current route table.
                return consumerFilter(delegate, List.of(WebRequestRoute.anyRoute(WS_CLOSE)));
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                var invoker = delegate.getInvoker(message);
                if (message.getMessageType() != WEBREQUEST
                    || !WS_CLOSE.equals(WebRequest.getMethod(message.getMetadata()))) {
                    return invoker;
                }
                var result = invoker.orElseGet(HandlerInvoker::noOp);
                if (message.getIndex() == null && (invoker.isEmpty() || !hasCloseMethod(delegate, message))) {
                    result = result.andFinally(HandlerInvoker.run(() -> handOver(message)));
                }
                return Optional.of(result.andFinally(HandlerInvoker.run(() -> closeSession(message))));
            }

            /*
                Locally only the first active handler is invoked. If that handler has no method for the close, the first
                one that does gets it. A message with an index is tracked, and reaches every handler.
             */
            void handOver(DeserializingMessage message) {
                for (Handler<DeserializingMessage> handler : websocketHandlers) {
                    var invoker = handler == delegate ? Optional.<HandlerInvoker>empty()
                            : handler.getInvoker(message).filter(i -> !i.isPassive());
                    if (invoker.isPresent()) {
                        invoker.get().invoke();
                        if (hasCloseMethod(handler, message)) {
                            return;
                        }
                    }
                }
            }

            // An endpoint without such a method still has to clean up its instance.
            boolean hasCloseMethod(Handler<DeserializingMessage> handler, DeserializingMessage message) {
                return ofNullable(socketRoutes.get(handler.getTargetClass()))
                        .flatMap(routes -> route(routes, WS_CLOSE, message)).isPresent();
            }
        };
    }

    private void closeSession(DeserializingMessage message) {
        SessionKey key = sessionKey(message);
        ofNullable(openSessions.get(key)).ifPresent(session -> {
            try {
                session.onClose(message);
            } finally {
                if (session.isTemporary()) {
                    // It does not know the user of the connection. Others need a session of their own.
                    openSessions.remove(key, session);
                } else if (session.expire()) {
                    // Other handlers may still have to handle the close. They need this session and its user.
                    taskScheduler.schedule(closedSessionRetention, () -> openSessions.remove(key, session));
                }
            }
        });
    }

    protected record SocketPattern(Executable executable, WebPattern pattern) {
    }

    private SessionKey sessionKey(DeserializingMessage message) {
        return new SessionKey(getConsumerNamespace(message), requireSocketSessionId(message.getMetadata()));
    }

    private record SessionKey(String namespace, String sessionId) {
    }

}
