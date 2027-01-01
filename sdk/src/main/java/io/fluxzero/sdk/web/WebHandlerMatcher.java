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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.MessageDescription;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.MessageParameterResolver;
import io.fluxzero.sdk.tracking.handling.MethodAlternatives;
import io.fluxzero.sdk.tracking.handling.Trigger;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import io.fluxzero.sdk.tracking.handling.authentication.User;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static io.fluxzero.common.reflection.ReflectionUtils.getAllMethods;
import static io.fluxzero.sdk.web.HttpRequestMethod.ANY;
import static io.fluxzero.sdk.web.HttpRequestMethod.GET;
import static io.fluxzero.sdk.web.HttpRequestMethod.HEAD;
import static io.fluxzero.sdk.web.HttpRequestMethod.OPTIONS;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_HANDSHAKE;
import static io.fluxzero.sdk.web.HttpRequestMethod.isWebsocket;
import static io.fluxzero.sdk.web.DefaultWebRequestContext.getWebRequestContext;
import static java.util.Arrays.stream;
import static java.util.stream.Stream.concat;

/**
 * Specialized {@link HandlerMatcher} that routes {@link DeserializingMessage}s of type {@link MessageType#WEBREQUEST}
 * to matching handler methods based on annotated URI patterns, HTTP methods, and optional origins.
 * <p>
 * This matcher is created internally by the {@link HandlerFactory} when registering a handler class that contains
 * methods annotated for web request handling (e.g., {@code @HandleWeb}).
 *
 * <h2>Routing Logic</h2>
 * The matcher builds an internal route table that maps:
 * <ul>
 *   <li>HTTP method (e.g., GET, POST)</li>
 *   <li>Normalized path (optionally prefixed by {@code @Path} at class or package level)</li>
 *   <li>Optional request origin (e.g., scheme and host) when specified in the handler method</li>
 * </ul>
 * During matching, the {@link DefaultWebRequestContext} is used to extract the URI path, method, and origin
 * from the incoming request metadata.
 *
 * <h2>WebPattern Matching</h2>
 * Each handler method may be associated with one or more {@link WebPattern}s, derived from {@link WebParameters}
 * annotations. These patterns define the matchable paths and methods.
 * <p>
 * If multiple routes match the same request, the most specific route is selected. Literal path parts outrank path
 * parameters, constrained path parameters outrank unconstrained parameters, and wildcard or catch-all routes are treated
 * as fallbacks. For example, {@code /a/b/c} wins over {@code /a/{value}/c}, which wins over {@code /a/*&#47;c}.
 *
 * <h2>Support for @Path Annotations</h2>
 * This matcher also respects {@code @Path} annotations on the method, declaring class, or package level,
 * combining those with the {@code WebPattern#getPath()} when routing requests.
 *
 * <h2>Fallback to ANY Method</h2>
 * If no handler matches the exact request method, but any handlers exist that declare {@code HttpRequestMethod.ANY},
 * these are checked as a fallback.
 *
 * <h2>Automatic HTTP Helpers</h2>
 * {@code HEAD} can fall back to a matching {@code GET} route, and {@code OPTIONS} can be generated from matching
 * routes. A factory-scoped route registry ensures explicit {@code HEAD}, {@code OPTIONS}, or {@code ANY} handlers
 * registered in another handler class win over generated helpers.
 *
 * @see HandlerMatcher
 * @see WebPattern
 * @see WebRequest
 * @see WebUtils#getWebPatterns
 */
public class WebHandlerMatcher implements HandlerMatcher<Object, DeserializingMessage> {
    private final WebRouteMatcher<WebMethodMatcher> routes = new WebRouteMatcher<>();
    private final WebRouteRegistry routeRegistry;
    private final boolean hasAnyHandlers;

    /**
     * Creates a web handler matcher using the supplied handler, parameter resolvers, and handling configuration.
     */
    public static WebHandlerMatcher create(
            Object handler, List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
            HandlerConfiguration<DeserializingMessage> config) {
        return create(handler, ReflectionUtils.asClass(handler), parameterResolvers, config);
    }

    /**
     * Creates an opaque route registry that can be shared by matchers to coordinate route selection.
     */
    public static Object createRouteRegistry() {
        return new WebRouteRegistry();
    }

    /**
     * Creates a registry for a standalone WebSocket decorator that may not be a parameter resolver.
     * The decorator uses the matched routes to enforce frame limits before decoding socket envelopes.
     */
    public static Object createRouteRegistry(WebsocketHandlerDecorator sockets) {
        return new WebRouteRegistry(sockets);
    }

    protected static WebHandlerMatcher create(Object handler, Class<?> type,
                                              List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                              HandlerConfiguration<DeserializingMessage> config) {
        return create(handler, type, parameterResolvers, config, new WebRouteRegistry());
    }

    /**
     * Creates a matcher using a shared route registry. The registry must come from {@link #createRouteRegistry()};
     * other values cause {@link IllegalArgumentException}.
     */
    public static WebHandlerMatcher create(
            Object handler, List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
            HandlerConfiguration<DeserializingMessage> config, Object routeRegistry) {
        return create(handler, parameterResolvers, config, routeRegistry, null);
    }

    protected static WebHandlerMatcher create(Object handler, Class<?> type,
                                              List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                              HandlerConfiguration<DeserializingMessage> config,
                                              WebRouteRegistry routeRegistry) {
        return create(handler, type, parameterResolvers, config, routeRegistry, null);
    }

    /**
     * Registers the routes once and compiles any alternative matchers against that same route table.
     * @hidden
     */
    public static WebHandlerMatcher create(
            Object handler, List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
            HandlerConfiguration<DeserializingMessage> config, Object routeRegistry, MethodAlternatives.Registration selection) {
        if (!(routeRegistry instanceof WebRouteRegistry registry)) {
            throw new IllegalArgumentException("Route registry must be created by WebHandlerMatcher.createRouteRegistry()");
        }
        return create(handler, asClass(handler), parameterResolvers, config, registry, selection);
    }

    private static WebHandlerMatcher create(Object handler, Class<?> type,
                                             List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                             HandlerConfiguration<DeserializingMessage> config,
                                             WebRouteRegistry routeRegistry, MethodAlternatives.Registration selection) {
        var matchers = concat(getAllMethods(type).stream(), stream(type.getDeclaredConstructors()))
                .filter(m -> config.methodMatches(type, m))
                .map(m -> {
                    var policy = WebBodyPolicy.forHandler(m);
                    return policy.requiresInput() ? new BodyMethodMatcher(m, type, parameterResolvers, config, policy)
                            : new MethodHandlerMatcher<>(m, type, parameterResolvers, config);
                }).toList();
        if (selection != null && !selection.register(matchers)) {
            selection = null;
        }
        var result = new WebHandlerMatcher(handler, matchers, routeRegistry, selection);
        if (routeRegistry.sockets != null) {
            routeRegistry.sockets.registerFrameRoutes(type, result.routes);
        } else {
            for (var resolver : parameterResolvers) {
                if (resolver instanceof WebsocketHandlerDecorator sockets) {
                    sockets.registerFrameRoutes(type, result.routes);
                }
            }
        }
        return result;
    }

    private static final class BodyMethodMatcher extends MethodHandlerMatcher<DeserializingMessage> {
        private final Set<Parameter> bodyCandidates = new HashSet<>();
        private final Parameter request;
        private final WebBodyPolicy formPolicy;

        BodyMethodMatcher(Executable method, Class<?> type,
                          List<ParameterResolver<? super DeserializingMessage>> resolvers,
                          HandlerConfiguration<DeserializingMessage> config, WebBodyPolicy policy) {
            super(method, type, withLimit(method, resolvers, policy),
                  config.toBuilder().describeParameterRoles(ignored -> true).build());
            Parameter request = null;
            int required = 0;
            boolean hasForm = false;
            for (int i = 0; i < getParameterCount(); i++) {
                Parameter p = getParameters()[i];
                var source = ReflectionUtils.getAnnotationAs(p, WebParam.class, Map.class)
                        .map(options -> options.get("type")).orElse(null);
                if (source == WebParameterSource.BODY
                    || source == WebParameterSource.FORM && policy.binding() == BodyBinding.EXACT) {
                    throw new IllegalArgumentException("Cannot combine a body policy with named body fields on " + method);
                }
                hasForm |= source == WebParameterSource.FORM;
                if (source != null || isInjected(p)) {
                    continue;
                }
                if (p.getType() == WebRequest.class && policy.binding() != BodyBinding.EXACT
                    && parameterResolversFor(i).anyMatch(LimitedRequest.class::isInstance)) {
                    request = p;
                    continue;
                }
                int body = parameterResolversFor(i)
                        .filter(r -> r.getClass() != WebParamParameterResolver.class
                                     && r.getClass() != WebsocketHandlerDecorator.class
                                     && r.mayApply(p, getMethodAnnotation(), type))
                        .map(Object::getClass).toList().indexOf(WebPayloadParameterResolver.class);
                if (body == 0) {
                    required++;
                }
                if (body >= 0 && (policy.binding() != BodyBinding.EXACT
                                  || !WebPayloadParameterResolver.isRaw(p.getType()))) {
                    bodyCandidates.add(p);
                }
            }
            this.request = request;
            this.formPolicy = hasForm ? policy : null;
            if ((bodyCandidates.isEmpty() && request == null && !hasForm) || required > 1) {
                throw new IllegalArgumentException("A body policy requires one whole body parameter on " + method);
            }
        }

        private static List<ParameterResolver<? super DeserializingMessage>> withLimit(
                Executable method, List<ParameterResolver<? super DeserializingMessage>> resolvers, WebBodyPolicy policy) {
            if (policy.maxBytes() < 0 || stream(method.getParameterTypes()).noneMatch(t -> t == WebRequest.class)) {
                return resolvers;
            }
            for (int i = 0; i < resolvers.size(); i++) {
                if (resolvers.get(i).getClass() == MessageParameterResolver.class) {
                    var result = new ArrayList<>(resolvers);
                    result.add(i, new LimitedRequest(policy));
                    return result;
                }
            }
            return resolvers;
        }

        private record LimitedRequest(WebBodyPolicy policy) implements ParameterResolver<DeserializingMessage> {
            @Override
            public Function<DeserializingMessage, Object> prepare(Parameter p, Annotation annotation) {
                return p.getType() == WebRequest.class ? policy::checkedRequest : null;
            }

            @Override
            public Function<DeserializingMessage, Object> resolve(Parameter p, Annotation annotation) {
                return prepare(p, annotation);
            }

            @Override
            public boolean mayApply(Parameter p, Annotation annotation, Class<?> type) {
                return p.getType() == WebRequest.class;
            }
        }

        private static boolean isInjected(Parameter p) {
            return SocketSession.class.isAssignableFrom(p.getType()) || WebRequestContext.class.isAssignableFrom(p.getType())
                   || User.class.isAssignableFrom(p.getType()) || WebUtils.isAutowired(p)
                   || ReflectionUtils.isAnnotationPresent(p, SenderId.class)
                   || ReflectionUtils.isAnnotationPresent(p, Trigger.class);
        }

        @Override
        protected boolean isContextParameter(ParameterResolver<? super DeserializingMessage> resolver, Parameter p) {
            return resolver.getClass() != WebPayloadParameterResolver.class
                   && !(resolver instanceof LimitedRequest && p.equals(request));
        }

        @Override
        public HandlerInvoker getInvokerOrNull(Object target, DeserializingMessage message) {
            var invoker = super.getInvokerOrNull(target, message);
            if (invoker == null) {
                return null;
            }
            var context = invoker.getContextParameters();
            boolean checkedRequest = request != null && !context.contains(request);
            int bodies = getParameterCount() - context.size() - (checkedRequest ? 1 : 0);
            if ((bodies == 0 && (checkedRequest || formPolicy != null))
                || (bodies == 1 && !context.containsAll(bodyCandidates))) {
                if (formPolicy == null) {
                    return invoker;
                }
                return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                    @Override
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        getWebRequestContext(message).checkFormBodySize(message, formPolicy);
                        return invoker.invoke(combiner);
                    }
                };
            }
            return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                @Override
                public Object invoke(BiFunction<Object, Object, Object> combiner) {
                    throw new DeserializationException("A body policy requires one whole body parameter");
                }
            };
        }
    }

    protected WebHandlerMatcher(Object handler,
                                List<MethodHandlerMatcher<DeserializingMessage>> methodHandlerMatchers,
                                WebRouteRegistry routeRegistry) {
        this(handler, methodHandlerMatchers, routeRegistry, null);
    }

    private WebHandlerMatcher(Object handler, List<MethodHandlerMatcher<DeserializingMessage>> methodHandlerMatchers,
                              WebRouteRegistry routeRegistry, MethodAlternatives.Registration selection) {
        this.routeRegistry = routeRegistry;
        boolean hasAnyHandlers = false;
        List<WebPattern> registeredPatterns = new ArrayList<>();
        for (MethodHandlerMatcher<DeserializingMessage> m : methodHandlerMatchers) {
            var declaration = WebUtils.resolveWebPatterns(asClass(handler), handler, m.getExecutable());
            registeredPatterns.addAll(declaration.patterns());
            for (WebPattern pattern : declaration.patterns()) {
                if (ANY.equals(pattern.getMethod())) {
                    hasAnyHandlers = true;
                }
                routes.add(pattern, new WebMethodMatcher(m, pattern, declaration));
            }
        }
        if (selection != null
            && (selection.broad() || registeredPatterns.stream().noneMatch(p -> isWebsocket(p.getMethod())))) {
            groupRoutes(selection);
        }
        routeRegistry.register(this, registeredPatterns);
        this.hasAnyHandlers = hasAnyHandlers;
    }

    private record Route(String method, String origin, String path) {}
    private record Declaration(Route route, boolean passive, WebBodyPolicy body) {}

    private void groupRoutes(MethodAlternatives.Registration selection) {
        Map<Executable, Set<Declaration>> declarations = new HashMap<>();
        Map<Route, List<WebMethodMatcher>> byRoute = new HashMap<>();
        routes.values().distinct().forEach(m -> {
            WebPattern p = m.pattern;
            if (!isWebsocket(p.getMethod())) {
                Route route = new Route(p.getMethod(), p.getOrigin(), p.getPath());
                if (!selection.broad()) {
                    var method = m.matcher.getExecutable();
                    declarations.computeIfAbsent(method, ignored -> new HashSet<>())
                            .add(new Declaration(route, m.matcher.isPassive(), WebBodyPolicy.forHandler(method)));
                }
                byRoute.computeIfAbsent(route, ignored -> new ArrayList<>()).add(m);
            }
        });
        byRoute.forEach((route, entries) -> {
            if (entries.size() < 2) {
                return;
            }
            var methods = entries.stream().map(WebMethodMatcher::matcher).distinct().toList();
            var groups = selection.groups(methods, declarations);
            var head = GET.equals(route.method()) && entries.stream().anyMatch(e -> !e.pattern.isAutoHead())
                    ? selection.groups(entries.stream().filter(e -> e.pattern.isAutoHead())
                                               .map(WebMethodMatcher::matcher).distinct().toList(), declarations)
                    : groups;
            entries.forEach(e -> {
                e.group = groups.get(e.matcher.getExecutable());
                e.headGroup = head.get(e.matcher.getExecutable());
            });
        });
    }

    /** Conservative union of the actual compiled routes, including automatic HTTP methods. */
    public io.fluxzero.common.api.tracking.ConsumerFilter getConsumerFilter() {
        return io.fluxzero.common.api.tracking.ConsumerFilter.select(null, 0L, io.fluxzero.common.api.tracking.ConsumerFilter.VERSION, null, null,
                                                                routes.consumerRoutes(), List.of());
    }

    @Override
    public boolean canHandle(DeserializingMessage message) {
        return methodMatcher(message).map(m -> m.canHandle(message)).orElse(false);
    }

    @Override
    public Stream<Executable> matchingMethods(DeserializingMessage message) {
        return methodMatcher(message).stream().flatMap(m -> m.matchingMethods(message));
    }

    @Override
    public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
        return methodMatcher(message).flatMap(m -> m.getInvoker(target, message));
    }

    protected Optional<WebRouteHandler> methodMatcher(DeserializingMessage message) {
        if (message.getMessageType() != MessageType.WEBREQUEST) {
            return Optional.empty();
        }
        DefaultWebRequestContext context = getWebRequestContext(message);
        putWebRequestDescription(message, context);
        Optional<WebRouteMatcher.Match<WebMethodMatcher>> match =
                routes.match(context.getMethod(), context.getOrigin(), context.getRequestPath());
        if (match.isEmpty() && HEAD.equals(context.getMethod())) {
            match = routeRegistry.automaticHeadOwner(context.getOrigin(), context.getRequestPath())
                    .filter(entry -> entry.owner() == this)
                    .flatMap(entry -> routes.match(GET, context.getOrigin(), context.getRequestPath(),
                                                   WebPattern::isAutoHead));
        }
        if (match.isEmpty() && hasAnyHandlers) {
            match = routes.match(ANY, context.getOrigin(), context.getRequestPath());
        }
        Optional<WebRouteHandler> handler = match
                .filter(m -> Objects.equals(context.getOrigin(), m.pattern().getOrigin()))
                .map(m -> {
                    context.setPathMap(m.pathParameters());
                    context.matchedPatterns = m.value().declaration;
                    return m.value();
                });
        if (handler.isPresent()) {
            return handler;
        }
        if (OPTIONS.equals(context.getMethod())) {
            return automaticOptionsMatcher(context);
        }
        return Optional.empty();
    }

    static void putWebRequestDescription(DeserializingMessage message, DefaultWebRequestContext context) {
        message.putContext(MessageDescription.class, new MessageDescription(
                describeWebRequest(context, WebRequest.getPathForLogging(message.getMetadata()))));
    }

    static String describeWebRequest(DefaultWebRequestContext context, String safeRequestPath) {
        String method = context.getMethod();
        if (WS_HANDSHAKE.equals(method)) {
            return "websocket handshake " + safeRequestPath;
        }
        if (isWebsocket(method)) {
            return "websocket request %s %s".formatted(method, safeRequestPath);
        }
        return "web request %s %s".formatted(method, safeRequestPath);
    }

    private Optional<WebRouteHandler> automaticOptionsMatcher(DefaultWebRequestContext context) {
        return routeRegistry.automaticOptions(context.getOrigin(), context.getRequestPath())
                .filter(options -> options.owner() == this)
                .map(options -> new AutomaticOptionsMatcher(options.allowedMethods()));
    }

    private interface WebRouteHandler {
        boolean canHandle(DeserializingMessage message);

        Stream<Executable> matchingMethods(DeserializingMessage message);

        Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message);
    }

    @lombok.RequiredArgsConstructor
    @lombok.Getter
    @lombok.experimental.Accessors(fluent = true)
    static final class WebMethodMatcher implements WebRouteHandler {
        private final MethodHandlerMatcher<DeserializingMessage> matcher;
        private final WebPattern pattern;
        private final WebUtils.HandlerPatterns declaration;
        private HandlerMatcher<Object, DeserializingMessage> group, headGroup;

        private HandlerMatcher<Object, DeserializingMessage> matcherFor(DeserializingMessage message) {
            if (group == null) {
                return matcher;
            }
            // ANY also matches WebSocket traffic. Only HTTP requests participate in route grouping.
            var method = getWebRequestContext(message).getMethod();
            if (isWebsocket(method)) {
                return matcher;
            }
            return HEAD.equals(method) ? (headGroup == null ? matcher : headGroup) : group;
        }

        @Override
        public boolean canHandle(DeserializingMessage message) {
            return matcherFor(message).canHandle(message);
        }

        @Override
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return matcherFor(message).matchingMethods(message);
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
            return matcherFor(message).getInvoker(target, message);
        }
    }

    record AutomaticOptionsMatcher(List<String> allowedMethods) implements WebRouteHandler {
        @Override
        public boolean canHandle(DeserializingMessage message) {
            return true;
        }

        @Override
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return Stream.empty();
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
            String allow = String.join(", ", allowedMethods);
            return Optional.of(HandlerInvoker.call(
                    () -> WebResponse.builder().status(204).header("Allow", allow).build()));
        }
    }

}
