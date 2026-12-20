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

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.Authorization;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.rethrow;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.declaresAuthorization;

/**
 * An internal selection policy for one handler registration. Structural candidates are shared. The sender,
 * decisions and failures live only for one call through the authenticating interceptor.
 */
@Slf4j
public final class MethodSelection {
    private ScopedValue<Request> current;
    private final boolean broad;
    private final BiPredicate<DeserializingMessage, HandlerInvoker> expired;
    private boolean warned;

    /** Builds a policy with the same expiration check as the registered handler. */
    public MethodSelection(boolean broad, BiPredicate<DeserializingMessage, HandlerInvoker> expired) {
        this.broad = broad;
        this.expired = expired;
    }

    /** Whether any matcher of this registration has alternatives. */
    public boolean active() {
        return current != null;
    }

    /** Whether methods may differ in their declarations or additional context parameters. */
    public boolean broad() {
        return broad;
    }

    /** Whether the declarations warrant checking for a tie, before building any route index. */
    public static boolean mayHaveAlternatives(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        if (methods.size() > 1) {
            for (var method : methods) {
                if (hasPolicy(method)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasPolicy(MethodHandlerMatcher<?> method) {
        return declaresAuthorization(method.getExecutable())
               || method.getExecutable().isAnnotationPresent(NoUserRequired.class);
    }

    private record Key(Class<?> owner, boolean visible, boolean isStatic, Object local,
                       int priority, Object type, Object declaration) {}

    /**
     * Groups the already compiled matches. For HTTP the caller supplies the methods for a single route,
     * together with the full route declarations used by compatibility mode.
     */
    public Map<Executable, Group> groups(List<MethodHandlerMatcher<DeserializingMessage>> methods,
                                          Map<Executable, ?> routes) {
        if (!mayHaveAlternatives(methods)) {
            return Map.of();
        }
        Map<Key, List<MethodHandlerMatcher<DeserializingMessage>>> grouped = new HashMap<>();
        for (var matcher : methods) {
            if (!(matcher.getExecutable() instanceof Method m) || m.isBridge() || m.isSynthetic()) {
                continue;
            }
            Object declaration = broad ? null : routes == null ? matcher.getMethodAnnotation() : routes.get(m);
            Object type = routes != null || broad ? null : Arrays.asList(m.getParameterTypes());
            var key = new Key(broad ? null : m.getDeclaringClass(), !broad && Modifier.isPublic(m.getModifiers()),
                              matcher.isStaticMethod(), ClientUtils.getLocalHandlerAnnotation(matcher.getTargetClass(), m),
                              matcher.getPriority(), type, declaration);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(matcher);
        }
        Map<Executable, Group> result = new HashMap<>();
        for (var candidates : grouped.values()) {
            if (!mayHaveAlternatives(candidates)) {
                continue;
            }
            // Calling a superclass method reflectively still dispatches to its override. Its annotations
            // cannot authorize that override, even when covariant returns leave both methods in the list.
            if (candidates.stream().anyMatch(m -> m.getExecutable().getDeclaringClass() != m.getTargetClass())) {
                var overridden = ReflectionUtils.getAllMethods(candidates.getFirst().getTargetClass()).stream()
                        .filter(m -> candidates.stream().anyMatch(c -> c.getExecutable().getName().equals(m.getName())))
                        .flatMap(m -> ReflectionUtils.getMethodOverrideHierarchy(m).skip(1)).toList();
                candidates.removeIf(m -> overridden.contains(m.getExecutable()));
                if (candidates.size() < 2) {
                    continue;
                }
            }
            candidates.sort(Comparator.comparing((MethodHandlerMatcher<?> m) -> !declaresAuthorization(m.getExecutable()))
                                    .thenComparing(m -> m.getExecutable().getName())
                                    .thenComparing(m -> m.getExecutable().toString()));
            for (var method : candidates) {
                var peers = broad && routes == null
                        ? candidates.stream().filter(m -> couldShareInput(method, m)).toList() : candidates;
                if (!mayHaveAlternatives(peers)) {
                    continue;
                }
                result.put(method.getExecutable(), new Group(method,
                        peers.size() == candidates.size() ? candidates : peers, routes != null));
                if (current == null) {
                    current = ScopedValue.newInstance();
                }
                if (!warned && peers.size() >= 10) {
                    warned = true;
                    log.warn("Selecting among {} handler methods on {}. Consider one handler with a role check.",
                             peers.size(), method.getTargetClass().getName());
                }
            }
        }
        return result;
    }

    private static boolean couldShareInput(MethodHandlerMatcher<?> a, MethodHandlerMatcher<?> b) {
        if (a.getClassForSpecificity() == b.getClassForSpecificity()) {
            return true;
        }
        // An allowed class can narrow Object to the input of another method, even if a leading
        // context parameter hides that input in its static ordering hint.
        for (var right : b.getParameters()) {
            if (a.getClassForSpecificity() == right.getType()) {
                return true;
            }
        }
        for (var left : a.getParameters()) {
            if (b.getClassForSpecificity() == left.getType()) {
                return true;
            }
            for (var right : b.getParameters()) {
                if (left.getType() == right.getType()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A single tie in an existing matcher. No additional handler or interceptor chain is created. */
    public final class Group {
        private final MethodHandlerMatcher<DeserializingMessage> original;
        private final List<MethodHandlerMatcher<DeserializingMessage>> methods;
        private final boolean http;
        private final boolean originalHasPolicy;

        private Group(MethodHandlerMatcher<DeserializingMessage> original,
                      List<MethodHandlerMatcher<DeserializingMessage>> methods, boolean http) {
            this.original = original;
            this.originalHasPolicy = hasPolicy(original);
            this.methods = methods;
            this.http = http;
        }

        /** Keeps the ordinary winner when no equally specific method admits the sender. */
        public HandlerInvoker select(Object target, DeserializingMessage message, HandlerInvoker winner) {
            if (winner == null || expired.test(message, winner)) {
                return winner;
            }
            Request request = current.get();
            if (request.failure != null || request.refusal != null) {
                return winner;
            }
            // Static hints only rule out impossible ties. A shared context parameter alone must never
            // reorder unrelated methods. Check which policies really apply before consulting the user.
            HandlerInvoker[] matches = new HandlerInvoker[methods.size()];
            boolean policy = originalHasPolicy;
            for (int i = 0; i < methods.size(); i++) {
                var method = methods.get(i);
                HandlerInvoker candidate = method == original ? winner : method.getInvokerOrNull(target, message);
                if (candidate != null && (http || method == original || original.hasSameSpecificity(method, message))) {
                    matches[i] = candidate;
                    policy = policy || hasPolicy(method);
                }
            }
            if (!policy) {
                return winner;
            }
            Authorization refused = null;
            for (int i = 0; i < methods.size(); i++) {
                if (matches[i] == null) {
                    continue;
                }
                var method = methods.get(i);
                Authorization outcome;
                try {
                    outcome = request.check(method);
                } catch (Throwable failure) {
                    if (request.invoking) {
                        throw failure;
                    }
                    request.failure = failure;
                    return winner;
                }
                if (outcome == Authorization.ALLOWED) {
                    return matches[i];
                }
                if (method == original) {
                    refused = outcome;
                }
            }
            if (request.invoking) {
                refused.enforce();
                return null;
            }
            request.refusal = refused;
            return winner;
        }
    }

    /**
     * Attaches the original decision to the innermost invoker. An interceptor can call its continuation
     * on another thread, with a message that shares no context with the original.
     */
    public Handler<DeserializingMessage> bind(Handler<DeserializingMessage> handler) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return delegate.getInvoker(message).map(current.get()::bind);
            }

            @Override
            public HandlerMethodPlanner<DeserializingMessage> getHandlerMethodPlanner() {
                return delegate.getHandlerMethodPlanner();
            }

            @Override
            public ConsumerFilter getConsumerFilter() {
                return delegate.getConsumerFilter();
            }
        };
    }

    Request request(Supplier<User> user) {
        return new Request(user);
    }

    final class Request {
        private Check checks;
        private Supplier<User> resolve;
        private User user;
        private boolean invoking;
        private Authorization refusal;
        private Throwable failure;

        Request(Supplier<User> resolve) {
            this.resolve = resolve;
        }

        User user() {
            if (resolve != null) {
                user = resolve.get();
                resolve = null;
            }
            return user;
        }

        <T> T select(Supplier<T> action) {
            return ScopedValue.where(current, this).call(action::get);
        }

        // Re-evaluate applicability on a restored body or another member. Keep each policy result
        // with this request, including denials. Most requests only consult one or two policies.
        private record Check(MethodHandlerMatcher<DeserializingMessage> method, Authorization result, Check previous) {}

        synchronized Authorization check(MethodHandlerMatcher<DeserializingMessage> method) {
            for (Check check = checks; check != null; check = check.previous) {
                if (check.method == method) {
                    return check.result;
                }
            }
            var result = ValidationUtils.authorization(method.getTargetClass(), method.getExecutable(), user());
            checks = new Check(method, result, checks);
            return result;
        }

        void finishSelection() {
            invoking = true;
        }

        boolean decided() {
            return checks != null || failure != null;
        }

        boolean enforce() {
            if (failure != null) {
                throw rethrow(failure);
            }
            return refusal == null || refusal.enforce();
        }

        boolean authorized(HandlerInvoker invoker) {
            for (Check check = checks; check != null; check = check.previous) {
                if (check.result == Authorization.ALLOWED && check.method.getTargetClass() == invoker.getTargetClass()
                    && check.method.getExecutable().equals(invoker.getMethod())) {
                    return true;
                }
            }
            return false;
        }

        HandlerInvoker bind(HandlerInvoker invoker) {
            return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                @Override
                public HandlerInvoker rebind(Supplier<HandlerInvoker> matcher) {
                    HandlerInvoker rebound = select(matcher);
                    if (rebound != null && (rebound.getTargetClass() != getTargetClass()
                                            || !Objects.equals(rebound.getMethod(), getMethod()))) {
                        throw new UnsupportedOperationException("Replacing a message cannot change the authorized method");
                    }
                    return rebound;
                }

                @Override
                public Object invoke(BiFunction<Object, Object, Object> combiner) {
                    return select(() -> delegate.invoke(combiner));
                }
            };
        }
    }
}
