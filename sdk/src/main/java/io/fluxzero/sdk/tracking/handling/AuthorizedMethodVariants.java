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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.authentication.AuthenticatingInterceptor;
import io.fluxzero.sdk.web.HttpRequestMethod;
import io.fluxzero.sdk.web.SocketEndpoint;
import io.fluxzero.sdk.web.WebPattern;
import io.fluxzero.sdk.web.WebUtils;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.declaresAuthorization;

/**
 * Lets the sender of a message decide between handler methods that only inspection order tells apart.
 * <p>
 * A class may declare several methods that match a message equally well and differ in who may call them, such as a
 * method for administrators next to a method for everyone else. Which of those is selected depends on the order in
 * which the JVM lists the methods of the class, which is unspecified. The methods of such a {@linkplain #groups
 * group} are alternatives for each other.
 * <p>
 * For a class with alternatives the handler factory creates, next to the handler of the class, a <em>variant</em>
 * per alternative: an ordinary handler of the class that does not have the other alternatives. A variant selects,
 * authorizes and invokes like any handler. What it does for a message is what the handler of the class does when the
 * JVM happens to list that alternative first.
 * <p>
 * This class only chooses which of those handlers gets a message. The sender is asked once, here, and nothing
 * inside the chosen handler depends on the answer: the handler authorizes the method that it selects as always, and
 * an interceptor that hands on another message selects again within that handler, which does not have the other
 * alternatives. The choice is therefore a preference only. It cannot make a method run that its handler would not
 * have run.
 */
final class AuthorizedMethodVariants implements Handler<DeserializingMessage> {

    /**
     * Returns the groups of alternatives among the handler methods of the class, each ordered by method name. Empty
     * if the class has no methods between which the sender of a message decides.
     * <p>
     * Alternatives are methods between which nothing but the unspecified order of the JVM decides. They are declared
     * in the same class, with the same visibility for reflection and in the same way: with the same parameter types
     * and an equal handler annotation, or for a web request with the same routes. They are all handled where the
     * message is sent or all tracked. At least one of them declares itself who may call it.
     * <p>
     * A class is created once if it keeps state per handler, as a stateful handler or a socket endpoint does. Such
     * classes have no alternatives.
     */
    static List<List<Method>> groups(Object target, HandlerConfiguration<?> config, MessageType messageType) {
        Class<?> targetClass = ReflectionUtils.asClass(target);
        boolean web = messageType == MessageType.WEBREQUEST;
        if (ReflectionUtils.getTypeAnnotation(targetClass, Stateful.class) != null
            || ReflectionUtils.getTypeAnnotation(targetClass, SocketEndpoint.class) != null
            || web && (ReflectionUtils.getTypeAnnotation(targetClass, TrackSelf.class) != null
                       || targetClass.getPackage() != null && ReflectionUtils.getPackageAnnotation(
                    targetClass.getPackage(), TrackSelf.class).isPresent())) {
            return List.of();
        }
        Map<Object, List<Method>> candidates = new LinkedHashMap<>();
        for (Method method : ReflectionUtils.getAllMethods(targetClass)) {
            if (method.isBridge() || method.isSynthetic() || !config.methodMatches(targetClass, method)) {
                continue;
            }
            Object declaration;
            if (web) {
                List<WebPattern> routes = WebUtils.getWebPatterns(targetClass, target, method);
                if (routes.stream().anyMatch(route -> HttpRequestMethod.isWebsocket(route.getMethod()))) {
                    return List.of();
                }
                declaration = routes.stream().map(route -> Arrays.asList(
                        route.getMethod(), route.getOrigin(), route.getPath())).toList();
            } else {
                declaration = List.of(Modifier.isStatic(method.getModifiers()),
                                      Arrays.asList(method.getParameterTypes()), config.getAnnotation(method));
            }
            // Reflection lists the public methods of a class before its other methods
            candidates.computeIfAbsent(List.of(
                    method.getDeclaringClass(), Modifier.isPublic(method.getModifiers()),
                    ClientUtils.getLocalHandlerAnnotation(targetClass, method), declaration),
                                       k -> new ArrayList<>()).add(method);
        }
        return candidates.values().stream()
                .filter(group -> group.size() > 1 && group.stream().anyMatch(m -> declaresAuthorization(m))
                                 && group.stream().map(Method::getName).distinct().count() == group.size())
                .map(group -> group.stream().sorted(Comparator.comparing(Method::getName)).toList())
                .toList();
    }

    /**
     * Returns a filter that, of every group, only lets through the alternative at the given index. Methods outside
     * the groups pass, as do the methods of a group without an alternative at that index.
     */
    static HandlerFilter only(List<List<Method>> groups, int index) {
        Map<Executable, Boolean> passes = new HashMap<>();
        for (List<Method> group : groups) {
            for (int i = 0; i < group.size(); i++) {
                passes.put(group.get(i), i == index || index >= group.size());
            }
        }
        return (type, method) -> passes.getOrDefault(method, true);
    }

    private final Handler<DeserializingMessage> handler;
    private final Handler<DeserializingMessage> selector;
    private final List<Handler<DeserializingMessage>> variants;
    private final List<Handler<DeserializingMessage>> variantSelectors;
    private final Map<Executable, List<Method>> alternatives = new HashMap<>();
    private final Map<Executable, Boolean> restricted = new HashMap<>();
    private final AuthenticatingInterceptor authorization;
    private final ExpiredRequestDecorator expiry;

    /**
     * @param handler          the complete handler of the class
     * @param selector         tells which method the handler selects, without its decorators
     * @param groups           the groups of alternatives of the class
     * @param variants         for every index in a group the complete handler that, of every group, only has the
     *                         alternative at that index
     * @param variantSelectors for every variant the handler that tells which method it selects
     * @param authorization    tells which of the alternatives the sender of a message may call
     * @param expiry           tells whether the handler drops a message because it has expired, {@code null} if it
     *                         never does
     */
    AuthorizedMethodVariants(Handler<DeserializingMessage> handler, Handler<DeserializingMessage> selector,
                             List<List<Method>> groups, List<Handler<DeserializingMessage>> variants,
                             List<Handler<DeserializingMessage>> variantSelectors,
                             AuthenticatingInterceptor authorization, ExpiredRequestDecorator expiry) {
        this.handler = handler;
        this.selector = selector;
        this.variants = List.copyOf(variants);
        this.variantSelectors = List.copyOf(variantSelectors);
        this.authorization = authorization;
        this.expiry = expiry;
        groups.forEach(group -> group.forEach(method -> {
            alternatives.put(method, group);
            restricted.put(method, declaresAuthorization(method));
        }));
    }

    @Override
    public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
        return handlerFor(message).getInvoker(message);
    }

    @Override
    public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
        return handlerFor(message).getInvokerOrNull(message);
    }

    private Handler<DeserializingMessage> handlerFor(DeserializingMessage message) {
        try {
            HandlerInvoker selected = selector.getInvokerOrNull(message);
            List<Method> group = selected == null ? null : alternatives.get(selected.getMethod());
            if (group == null || expiry != null && expiry.isExpiredForHandler(message, selected)) {
                return handler;
            }
            // First a method that declares who may call it, if the sender may call it
            List<Executable> methods = new ArrayList<>(group.size());
            List<Handler<DeserializingMessage>> handlers = new ArrayList<>(group.size());
            Handler<DeserializingMessage> unrestricted = null;
            for (int i = 0; i < group.size(); i++) {
                Method method = group.get(i);
                Handler<DeserializingMessage> candidate;
                if (method.equals(selected.getMethod())) {
                    candidate = handler;
                } else {
                    // An alternative counts if it handles the message when the selected method is not there
                    HandlerInvoker alternative = variantSelectors.get(i).getInvokerOrNull(message);
                    if (alternative == null || !method.equals(alternative.getMethod())) {
                        continue;
                    }
                    candidate = variants.get(i);
                }
                if (restricted.get(method)) {
                    methods.add(method);
                    handlers.add(candidate);
                } else if (unrestricted == null) {
                    unrestricted = candidate;
                }
            }
            int authorized = methods.isEmpty() || methods.size() == 1 && unrestricted == null ? -1
                    : authorization.firstAuthorized(message, selected.getTargetClass(), methods);
            // Then a method without such a declaration, and otherwise what the handler selects itself
            return authorized >= 0 ? handlers.get(authorized) : unrestricted != null ? unrestricted : handler;
        } catch (Throwable e) {
            // Whatever keeps a method from being selected is reported by the handler itself
            return handler;
        }
    }

    /*
     * A prepared method is invoked without asking this handler, so it is only passed on if it has no alternatives
     */
    @Override
    public HandlerMethodPlanner<DeserializingMessage> getHandlerMethodPlanner() {
        HandlerMethodPlanner<DeserializingMessage> planner = handler.getHandlerMethodPlanner();
        if (planner == null) {
            return null;
        }
        return new HandlerMethodPlanner<>() {
            @Override
            public Object getCacheKey(DeserializingMessage message) {
                return planner.getCacheKey(message);
            }

            @Override
            public Object getCacheKey(HandlerInput<DeserializingMessage> input) {
                return planner.getCacheKey(input);
            }

            @Override
            public HandlerMethodPreparation<DeserializingMessage> prepare(DeserializingMessage message) {
                return withoutAlternatives(planner.prepare(message));
            }

            @Override
            public HandlerMethodPreparation<DeserializingMessage> prepare(HandlerInput<DeserializingMessage> input) {
                return withoutAlternatives(planner.prepare(input));
            }

            @Override
            public HandlerMethodApplicability<DeserializingMessage> prepareApplicability(
                    HandlerInput<DeserializingMessage> input) {
                HandlerMethodApplicability<DeserializingMessage> source = planner.prepareApplicability(input);
                if (!source.isCacheable()) {
                    return HandlerMethodApplicability.unsupported();
                }
                HandlerMethodPreparation<DeserializingMessage> preparation =
                        withoutAlternatives(source.preparation());
                return preparation.isUnsupported() ? HandlerMethodApplicability.unsupported()
                        : source.withPreparation(preparation);
            }

            @Override
            public boolean isPayloadClassKey(HandlerInput<DeserializingMessage> input) {
                return planner.isPayloadClassKey(input);
            }

            @Override
            public boolean isNoMatchPayloadClassKey(HandlerInput<DeserializingMessage> input) {
                return planner.isNoMatchPayloadClassKey(input);
            }
        };
    }

    private HandlerMethodPreparation<DeserializingMessage> withoutAlternatives(
            HandlerMethodPreparation<DeserializingMessage> preparation) {
        return preparation.isPrepared() && alternatives.containsKey(preparation.plan().getMethod())
                ? HandlerMethodPreparation.unsupported() : preparation;
    }

    @Override
    public Class<?> getTargetClass() {
        return handler.getTargetClass();
    }

    @Override
    public ConsumerFilter getConsumerFilter() {
        return handler.getConsumerFilter();
    }

    @Override
    public String toString() {
        return handler.toString();
    }
}
