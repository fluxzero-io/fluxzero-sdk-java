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
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.MethodAlternatives;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

import java.lang.reflect.Executable;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Registration owned by the authenticating interceptor. Matchers supply structural peers and
 * finish a routed match through this object. Mutable decisions belong to a single invocation.
 * @hidden
 */
public final class HandlerAuthorization implements MethodAlternatives.Registration {
    private final ScopedValue<MethodAuthorization> current = ScopedValue.newInstance();
    private boolean active;
    private Map<Executable, Group> choices = Map.of();
    private final BiPredicate<DeserializingMessage, HandlerInvoker> expired;
    private final Function<DeserializingMessage, User> resolve;
    private final boolean broad;
    private final boolean stateful;
    private boolean restricted;
    private boolean grouped;
    private boolean silentMethods;
    private boolean deferred;
    private boolean warned;

    /** Builds a policy with the same expiration check as the registered handler. */
    HandlerAuthorization(Function<DeserializingMessage, User> resolve,
                         BiPredicate<DeserializingMessage, HandlerInvoker> expired, boolean broad, boolean stateful) {
        this.resolve = resolve;
        this.expired = expired;
        this.broad = broad;
        this.stateful = stateful;
    }

    @Override
    public boolean broad() {
        return broad;
    }

    /** Whether this registration needs per-request authorization during matching. */
    boolean active() {
        return active;
    }

    /** Carries the original sender across interceptor continuations, including registrations without a tie. */
    void requireSenderBinding() {
        active = true;
    }

    /** An outer decorator may defer the call after selection. Check access again at authentication. */
    void deferAuthorization() {
        deferred = true;
    }

    boolean hasSilentMethods() {
        return silentMethods;
    }

    boolean hasAlternatives(Executable method) {
        return choices.containsKey(method);
    }

    @Override
    public boolean register(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        for (var method : methods) {
            if (ValidationUtils.canIgnoreSilently(method.getTargetClass(), method.getExecutable())) {
                silentMethods = true;
                break;
            }
        }
        // An interceptor can resume on another thread, even for a single method with a User parameter.
        if (!active && injectsUser(methods)) {
            requireSenderBinding();
        }
        if (stateful && !restricted) {
            restricted = methods.stream().anyMatch(
                    m -> ValidationUtils.requiresAuthorization(m.getTargetClass(), m.getExecutable()));
        }
        return (!stateful || broad) && MethodSelection.mayHaveAlternatives(methods);
    }

    private static boolean injectsUser(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        for (var method : methods) {
            for (var resolver : method.getParameterResolvers()) {
                if (resolver.getClass() == UserParameterResolver.class) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public BiFunction<DeserializingMessage, HandlerInvoker, HandlerInvoker> afterRouting(boolean hasMembers) {
        // A single root without alternatives already has an authorization boundary of its own.
        if (hasMembers && restricted) {
            requireSenderBinding();
        }
        return grouped || hasMembers && active() ? this::resolve : null;
    }

    @Override
    public Map<Executable, Group> groups(List<MethodHandlerMatcher<DeserializingMessage>> methods,
                                         Map<Executable, ?> routes) {
        if (routes == null && !register(methods)) {
            return Map.of();
        }
        var peers = MethodAlternatives.group(methods, routes, broad, stateful,
                                             MethodSelection.preference, MethodSelection::mayHaveAlternatives);
        if (peers.isEmpty()) {
            return Map.of();
        }
        var plans = new IdentityHashMap<List<MethodHandlerMatcher<DeserializingMessage>>, MethodSelection>(2);
        Map<Executable, Group> result = new HashMap<>();
        for (var method : methods) {
            var candidates = peers.get(method.getExecutable());
            if (candidates == null) {
                continue;
            }
            var plan = plans.computeIfAbsent(candidates, MethodSelection::new);
            if (plan.hasAlternatives) {
                grouped = true;
                result.put(method.getExecutable(), new Group(method, plan, routes != null));
                requireSenderBinding();
                if (!warned && plan.methods.size() >= 10) {
                    warned = true;
                    plan.warnLargeGroup();
                }
            }
        }
        if (!stateful && routes == null) {
            choices = result;
        }
        return result;
    }

    /** One potential structural winner with its shared, precompiled access rules. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public final class Group implements HandlerMatcher<Object, DeserializingMessage> {
        private final MethodHandlerMatcher<DeserializingMessage> original;
        private final MethodSelection plan;
        private final boolean http;

        /** Prepares eligible local methods without looking up a user. */
        public HandlerMethodPreparation<DeserializingMessage> prepare(
                LocalExecution input, List<HandlerMethodApplicability<DeserializingMessage>> candidates) {
            return stateful || http ? HandlerMethodPreparation.unsupported() : plan.prepare(original, input, candidates);
        }

        @Override
        public boolean canHandle(DeserializingMessage message) {
            return matchingMethods(message).findAny().isPresent();
        }

        @Override
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return plan.methods.stream().flatMap(m -> m.matchingMethods(message));
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
            return Optional.ofNullable(select(target, message, original.getInvokerOrNull(target, message), null));
        }

        /** Keeps the ordinary match during structural inspection and defers stateful choice until routing. */
        public HandlerInvoker select(Object target, DeserializingMessage message, HandlerInvoker winner,
                                     Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited) {
            if (!current.isBound()) {
                return winner;
            }
            if (!stateful) {
                return choose(target, message, winner, visited);
            }
            if (winner != null) {
                return new Pending(winner, this, target, visited);
            }
            // An HTTP route can match even when a method filter excludes its first declaration.
            for (var method : plan.methods) {
                if (method != original) {
                    var match = method.getInvokerOrNull(target, message);
                    if (match != null) {
                        return new Pending(match, new Group(method, plan, http), target, visited);
                    }
                }
            }
            return null;
        }

        private HandlerInvoker choose(Object target, DeserializingMessage message, HandlerInvoker winner,
                                      Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited) {
            var request = current.get();
            if (request.denied()) {
                return winner;
            }
            var selected = request.selected();
            if (selected != null) {
                return selected != original && plan.methods.contains(selected)
                        ? selected.getInvokerOrNull(target, message) : winner;
            }
            return plan.choose(request, new MethodAlternatives(target, message, original, winner, plan.methods,
                                                               http, expired, visited));
        }
    }

    /**
     * Attaches the original decision to the innermost invoker. An interceptor can call its continuation
     * on another thread, with a message that shares no context with the original.
     */
    Handler<DeserializingMessage> bind(Handler<DeserializingMessage> handler) {
        return withLookup(handler, message -> {
            var match = current.isBound() ? handler.getInvokerOrNull(message) : null;
            return match == null ? null : current.get().bind(match);
        });
    }

    /** Keeps repeated lookups by a plain decorator local to one invocation. */
    Handler<DeserializingMessage> decorate(HandlerDecorator decorator, Handler<DeserializingMessage> handler) {
        var delegate = withLookup(handler, message ->
                message instanceof DecoratorMessage view && view.owner == handler
                        ? view.lookup().orElse(null) : handler.getInvokerOrNull(message));
        var wrapped = decorator.wrap(delegate);
        return wrapped == delegate ? handler : withLookup(wrapped, message ->
                wrapped.getInvokerOrNull(new DecoratorMessage(message, handler, current.get())));
    }

    private static Handler<DeserializingMessage> withLookup(
            Handler<DeserializingMessage> handler, Function<DeserializingMessage, HandlerInvoker> lookup) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                return lookup.apply(message);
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

    MethodAuthorization currentRequest() {
        return current.isBound() ? current.get() : null;
    }

    MethodAuthorization request(DeserializingMessage message) {
        boolean mayDefer = deferred || LocalHandlerRegistry.mayDefer(message);
        if (!active && !mayDefer) {
            return null;
        }
        // Only a continuation for this exact replacement may reuse an earlier decision.
        // A nested dispatch from a resolver or a role provider starts a new request.
        if (current.isBound()) {
            var resumed = current.get().resume(message, resolve);
            if (resumed != null) {
                return resumed;
            }
        }
        return new MethodAuthorization(current, stateful, resolve, message, mayDefer);
    }

    // Repository lookup and tracker ownership must precede any sender or role lookup.
    private static final class Pending extends HandlerInvoker.DelegatingHandlerInvoker {
        private final Group group;
        private final Object target;
        private final Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited;

        private Pending(HandlerInvoker delegate, Group group, Object target,
                        Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited) {
            super(delegate);
            this.group = group;
            this.target = target;
            this.visited = visited;
        }

        HandlerInvoker choose(DeserializingMessage message) {
            return group.choose(target, message, delegate, visited);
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
    private HandlerInvoker resolve(DeserializingMessage message, HandlerInvoker matched) {
        if (!current.isBound()) {
            return matched; // Structural inspection, for example when discovering Graph subscriptions.
        }
        var invoker = matched instanceof Pending pending ? pending.choose(message) : matched;
        if (invoker == null || expired.test(message, invoker)) {
            return null;
        }
        return current.get().authorizeMember(invoker);
    }
}
