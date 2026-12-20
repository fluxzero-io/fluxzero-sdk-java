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
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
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
import java.util.stream.Stream;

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
    private final boolean broad;
    private final boolean stateful;
    private boolean restricted;
    private boolean warned;

    /** Builds a policy with the same expiration check as the registered handler. */
    public MethodSelection(BiPredicate<DeserializingMessage, HandlerInvoker> expired, boolean broad, boolean stateful) {
        this.expired = expired;
        this.broad = broad;
        this.stateful = stateful;
    }

    /** Whether to compare HTTP methods per matched route. */
    public boolean broad() {
        return broad;
    }

    /** Whether this registration needs per-request authorization during matching. */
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

    private record Key(Class<?> owner, boolean visible, boolean isStatic, Object local, Object routing,
                       int priority, Object type, Object declaration) {}

    /** Registers effective policies even for members with a single method or route. */
    public void registerPolicies(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        if (stateful && !restricted) {
            restricted = methods.stream().anyMatch(
                    m -> ValidationUtils.requiresAuthorization(m.getTargetClass(), m.getExecutable()));
        }
    }

    /** A single root without alternatives already has an authorization boundary of its own. */
    public void includeMembers() {
        if (restricted && current == null) {
            current = ScopedValue.newInstance();
        }
    }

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
            if (broad) {
                declaration = declaration instanceof HandleCustom custom ? custom.value() : null;
            }
            Object type = broad || routes != null ? null : Arrays.asList(m.getParameterTypes());
            var key = new Key(broad ? null : m.getDeclaringClass(), !broad && Modifier.isPublic(m.getModifiers()),
                              matcher.isStaticMethod(), ClientUtils.getLocalHandlerAnnotation(matcher.getTargetClass(), m),
                              stateful ? ReflectionUtils.getMethodAnnotation(m, RoutingKey.class) : null,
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
                if (!mayHaveAlternatives(candidates)) {
                    continue;
                }
            }
            candidates.sort(Comparator.comparing((MethodHandlerMatcher<?> m) -> !declaresAuthorization(m.getExecutable()))
                                    .thenComparing(m -> m.getExecutable().getName())
                                    .thenComparing(m -> m.getExecutable().toString()));
            var alternatives = broad && routes == null ? HandlerInspector.potentialAlternatives(candidates) : null;
            for (var method : candidates) {
                var peers = alternatives == null ? candidates : alternatives.get(method.getExecutable());
                if (peers == null || !mayHaveAlternatives(peers)) {
                    continue;
                }
                result.put(method.getExecutable(), new Group(method, peers, routes != null));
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
        if (!stateful && routes == null) {
            choices = result;
        }
        return result;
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
            this.methods = methods;
            this.http = http;
            this.originalHasPolicy = hasPolicy(original);
        }

        /** All potential route matches, for association discovery without a sender lookup. */
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return methods.stream().flatMap(m -> m.matchingMethods(message));
        }

        /** Keeps the ordinary winner when no equally specific method admits the sender. */
        public HandlerInvoker select(Object target, DeserializingMessage message, HandlerInvoker winner) {
            // The planner only needs the structural winner. The authentication boundary rejects
            // reusable plans for methods in a group.
            if (!current.isBound()) {
                return winner;
            }
            if (!stateful) {
                return choose(target, message, winner);
            }
            if (winner != null) {
                return new Pending(winner, this, target);
            }
            // The first HTTP route can be inapplicable because of a method filter.
            for (var method : methods) {
                if (method != original) {
                    var match = method.getInvokerOrNull(target, message);
                    if (match != null) {
                        return new Pending(match, new Group(method, methods, http), target);
                    }
                }
            }
            return null;
        }

        private boolean hasPublicOverride(Object target, DeserializingMessage message) {
            if (ValidationUtils.requiresAuthorization(original.getTargetClass())) {
                for (var method : methods) {
                    if (method.getExecutable().isAnnotationPresent(NoUserRequired.class)) {
                        var candidate = method.getInvokerOrNull(target, message);
                        if (candidate != null && !expired.test(message, candidate)
                            && (http || original.hasSameSpecificity(method, message))) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private HandlerInvoker choose(Object target, DeserializingMessage message, HandlerInvoker winner) {
            Request request = current.get();
            if (request.failure != null || request.refusal != null) {
                return winner;
            }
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
            Authorization refusal = null;
            boolean applicablePolicy = winner == null || originalHasPolicy || expired.test(message, winner);
            for (var method : methods) {
                var candidate = method == original ? winner : method.getInvokerOrNull(target, message);
                if (candidate == null || expired.test(message, candidate)
                    || (!http && method != original && !original.hasSameSpecificity(method, message))) {
                    continue;
                }
                // Restricted methods precede fallbacks. If filters excluded all restrictions,
                // preserve the ordinary choice, including the preference for extra parameters.
                if (!applicablePolicy) {
                    if (!hasPolicy(method) && !hasPublicOverride(target, message)) {
                        return winner;
                    }
                    applicablePolicy = true;
                }
                Authorization outcome;
                try {
                    outcome = request.check(candidate);
                } catch (Throwable failure) {
                    if (request.invoking) {
                        throw failure;
                    }
                    request.failure = failure;
                    return candidate;
                }
                if (outcome == Authorization.ALLOWED) {
                    if (!stateful) {
                        request.selected = method;
                    }
                    return candidate;
                }
                if (method == original || refused == null) {
                    refused = candidate;
                    refusal = outcome;
                }
            }
            if (!stateful) {
                request.refusal = refusal;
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

    Request currentRequest() {
        return current.get();
    }

    Request request(DeserializingMessage message, Supplier<User> user) {
        // Only a continuation for this exact replacement may reuse an earlier decision.
        // A nested dispatch from a resolver or a role provider starts a new request.
        if (current.isBound() && current.get().replacement == message) {
            Request request = current.get();
            request.replacement = null;
            return request;
        }
        return new Request(user, message);
    }

    // Repository lookup and tracker ownership must precede any sender or role lookup.
    private static final class Pending extends HandlerInvoker.DelegatingHandlerInvoker {
        private final Group group;
        private final Object target;

        private Pending(HandlerInvoker delegate, Group group, Object target) {
            super(delegate);
            this.group = group;
            this.target = target;
        }

        HandlerInvoker choose(DeserializingMessage message) {
            return group.choose(target, message, delegate);
        }

        @Override
        public Object invoke(BiFunction<Object, Object, Object> combiner) {
            throw new IllegalStateException("Stateful invocation requires authorization after routing");
        }
    }

    /**
     * Checks each associated invocation after routing, including singleton methods. Known refusals
     * stop the composite before any effects. Members discovered later are checked before invocation.
     */
    public HandlerInvoker resolve(DeserializingMessage message, HandlerInvoker matched) {
        var invoker = matched instanceof Pending pending ? pending.choose(message) : matched;
        if (invoker == null || expired.test(message, invoker)) {
            return null;
        }
        Request request = current.get();
        if (request.failure != null || request.refusal != null) {
            return invoker; // Keep a descriptor so the outer authorization boundary can report the failure.
        }
        if (request.invoking) {
            return request.check(invoker).enforce() ? invoker : null;
        }
        try {
            Authorization outcome = request.check(invoker);
            if (outcome != Authorization.ALLOWED) {
                request.refusal = outcome;
            }
        } catch (Throwable failure) {
            request.failure = failure;
        }
        return invoker;
    }

    private record Policy(Class<?> target, Executable method) {}

    final class Request {
        private final Map<Policy, Authorization> policies = stateful ? new HashMap<>() : null;
        private boolean invoking;
        private MethodHandlerMatcher<DeserializingMessage> selected;
        private final DeserializingMessage original;
        private Object replacement;
        private Supplier<User> resolve;
        private User user;
        private Authorization refusal;
        private Throwable failure;

        Request(Supplier<User> resolve, DeserializingMessage original) {
            this.resolve = resolve;
            this.original = original;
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

        Authorization check(HandlerInvoker invoker) {
            var target = invoker.getTargetClass();
            var method = invoker.getMethod();
            if (!stateful) {
                return ValidationUtils.authorization(target, method, user());
            }
            // Member discovery is repeated after the parent runs. Never repeat a successful or
            // negative role lookup for the same declaration within this operation.
            return policies.computeIfAbsent(new Policy(target, method),
                    ignored -> ValidationUtils.authorization(target, method, user()));
        }

        boolean decided(HandlerInvoker invoker) {
            if (failure != null || refusal != null) {
                return true;
            }
            if (stateful) {
                return policies.get(new Policy(invoker.getTargetClass(), invoker.getMethod())) == Authorization.ALLOWED;
            }
            return selected != null && selected.getTargetClass() == invoker.getTargetClass()
                   && selected.getExecutable().equals(invoker.getMethod());
        }

        boolean enforce() {
            if (failure != null) {
                throw rethrow(failure);
            }
            return refusal == null || refusal.enforce();
        }

        private boolean protectedType(Class<?> type) {
            return type != null && ValidationUtils.requiresAuthorization(type);
        }

        HandlerInvoker bind(HandlerInvoker invoker) {
            return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                @Override
                public HandlerInvoker rebind(Object replacement, Supplier<HandlerInvoker> matcher) {
                    Class<?> payloadType = original.getPayloadClass();
                    if (replacement instanceof DeserializingMessage message && payloadType != message.getPayloadClass()
                        && (protectedType(payloadType) || protectedType(message.getPayloadClass()))) {
                        throw new UnsupportedOperationException("Replacing a message cannot change its protected payload type");
                    }
                    Request copy = new Request(Request.this::user, original);
                    copy.replacement = replacement;
                    copy.selected = selected;
                    if (stateful) {
                        copy.policies.putAll(policies);
                    }
                    HandlerInvoker rebound = copy.select(matcher);
                    if (!copy.enforce()) {
                        return null;
                    }
                    if (rebound != null && (rebound.getTargetClass() != getTargetClass()
                                            || !Objects.equals(rebound.getMethod(), getMethod()))) {
                        throw new UnsupportedOperationException("Replacing a message cannot change the authorized method");
                    }
                    return rebound;
                }

                @Override
                public Object invoke(BiFunction<Object, Object, Object> combiner) {
                    if (!stateful) {
                        return delegate.invoke(combiner);
                    }
                    invoking = true;
                    return select(() -> delegate.invoke(combiner));
                }
            };
        }
    }
}
