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
    private Map<Executable, Group> choices = Map.of();
    private final BiPredicate<DeserializingMessage, HandlerInvoker> expired;
    private boolean warned;

    /** Builds a policy with the same expiration check as the registered handler. */
    public MethodSelection(BiPredicate<DeserializingMessage, HandlerInvoker> expired) {
        this.expired = expired;
    }

    /** Whether any matcher of this registration has alternatives. */
    public boolean active() {
        return current != null;
    }

    boolean hasAlternatives(Executable method) {
        return choices.containsKey(method);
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
               || method.getExecutable().isAnnotationPresent(NoUserRequired.class)
                  && ValidationUtils.requiresAuthorization(method.getTargetClass());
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
            Object declaration = routes == null ? matcher.getMethodAnnotation() : routes.get(m);
            Object type = routes != null ? null : Arrays.asList(m.getParameterTypes());
            var key = new Key(m.getDeclaringClass(), Modifier.isPublic(m.getModifiers()),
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
            if (current == null) {
                current = ScopedValue.newInstance();
            }
            if (!warned && candidates.size() >= 10) {
                warned = true;
                log.warn("Selecting among {} handler methods on {}. Consider one handler with a role check.",
                         candidates.size(), candidates.getFirst().getTargetClass().getName());
            }
            for (var method : candidates) {
                result.put(method.getExecutable(), new Group(method, candidates, routes != null));
            }
        }
        if (routes == null) {
            choices = result;
        }
        return result;
    }

    /** A single tie in an existing matcher. No additional handler or interceptor chain is created. */
    public final class Group {
        private final MethodHandlerMatcher<DeserializingMessage> original;
        private final List<MethodHandlerMatcher<DeserializingMessage>> methods;
        private final boolean http;

        private Group(MethodHandlerMatcher<DeserializingMessage> original,
                      List<MethodHandlerMatcher<DeserializingMessage>> methods, boolean http) {
            this.original = original;
            this.methods = methods;
            this.http = http;
        }

        /** Keeps the ordinary winner when no equally specific method admits the sender. */
        public HandlerInvoker select(Object target, DeserializingMessage message, HandlerInvoker winner) {
            // The planner only needs the structural winner. The authentication boundary rejects
            // reusable plans for methods in a group.
            if (winner == null || !current.isBound()) {
                return winner;
            }
            Request request = current.get();
            if (request.selected != null) {
                // A replacement may change parameter values, never the chosen method.
                for (var method : methods) {
                    if (method == request.selected) {
                        return method == original ? winner : method.getInvokerOrNull(target, message);
                    }
                }
                return winner;
            }
            HandlerInvoker refused = null;
            for (var method : methods) {
                var candidate = method == original ? winner : method.getInvokerOrNull(target, message);
                if (candidate == null || expired.test(message, candidate)
                    || (!http && method != original && !original.hasSameSpecificity(method, message))) {
                    continue;
                }
                Authorization outcome;
                try {
                    outcome = ValidationUtils.authorization(method.getTargetClass(), method.getExecutable(), request.user());
                } catch (Throwable failure) {
                    request.failure = failure;
                    return candidate;
                }
                if (outcome == Authorization.ALLOWED) {
                    request.refusal = null;
                    request.selected = method;
                    return candidate;
                }
                if (method == original || refused == null) {
                    refused = candidate;
                    request.refusal = outcome;
                }
            }
            // If all candidates expired, the ordinary expiry decorator records the drop.
            return refused == null ? winner : refused;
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

    Request request(DeserializingMessage message, Supplier<User> user) {
        // Only a continuation for this exact replacement may reuse an earlier decision.
        // A nested dispatch from a resolver or a role provider starts a new request.
        if (current.isBound() && current.get().replacement == message) {
            Request request = current.get();
            request.replacement = null;
            return request;
        }
        return new Request(user);
    }

    final class Request {
        private MethodHandlerMatcher<DeserializingMessage> selected;
        private Object replacement;
        private Supplier<User> resolve;
        private User user;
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

        boolean decided(HandlerInvoker invoker) {
            return failure != null || refusal != null || selected != null
                    && selected.getTargetClass() == invoker.getTargetClass()
                    && selected.getExecutable().equals(invoker.getMethod());
        }

        boolean enforce() {
            if (failure != null) {
                throw rethrow(failure);
            }
            return refusal == null || refusal.enforce();
        }

        HandlerInvoker bind(HandlerInvoker invoker) {
            return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                @Override
                public HandlerInvoker rebind(Object replacement, Supplier<HandlerInvoker> matcher) {
                    Request copy = new Request(Request.this::user);
                    copy.replacement = replacement;
                    copy.selected = selected;
                    HandlerInvoker rebound = copy.select(matcher);
                    if (rebound != null && (rebound.getTargetClass() != getTargetClass()
                                            || !Objects.equals(rebound.getMethod(), getMethod()))) {
                        throw new UnsupportedOperationException("Replacing a message cannot change the authorized method");
                    }
                    return rebound;
                }

                @Override
                public Object invoke(BiFunction<Object, Object, Object> combiner) {
                    return delegate.invoke(combiner);
                }
            };
        }
    }
}
