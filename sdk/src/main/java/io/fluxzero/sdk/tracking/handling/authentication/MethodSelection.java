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
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.LocalRolePlan;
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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.declaresAuthorization;

/**
 * An internal selection policy for one handler registration. Structural candidates are shared. The sender,
 * decisions and failures live only for one call through the authenticating interceptor.
 *
 * @hidden
 */
@Slf4j
public final class MethodSelection {
    private ScopedValue<MethodAuthorization> current;
    private Map<Executable, Group> choices = Map.of();
    private final BiPredicate<DeserializingMessage, HandlerInvoker> expired;
    private final boolean broad;
    private final boolean stateful;
    private boolean restricted;
    private boolean silentMethods;
    private boolean deferred;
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

    /** Carries the original sender across interceptor continuations, including registrations without a tie. */
    public void requireSenderBinding() {
        if (current == null) {
            current = ScopedValue.newInstance();
        }
    }

    /** An outer decorator may defer the call after selection. Check access again at authentication. */
    public void deferAuthorization() {
        deferred = true;
    }

    boolean hasSilentMethods() {
        return silentMethods;
    }

    boolean hasAlternatives(Executable method) {
        return choices.containsKey(method);
    }

    /** Whether the declarations warrant checking for a tie, before building any route index. */
    public static boolean mayHaveAlternatives(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        if (methods.size() < 2) {
            return false;
        }
        boolean open = false, inherited = false;
        for (var method : methods) {
            if (declaresAuthorization(method.getExecutable())) {
                return true;
            }
            if (method.getExecutable().isAnnotationPresent(NoUserRequired.class)) {
                open = true;
            } else {
                inherited = true;
            }
        }
        return open && inherited && ValidationUtils.requiresAuthorization(methods.getFirst().getTargetClass());
    }

    private static final Comparator<MethodHandlerMatcher<?>> preference =
            Comparator.comparing((MethodHandlerMatcher<?> m) -> !declaresAuthorization(m.getExecutable()))
                    .thenComparing(m -> m.getExecutable().getName())
                    .thenComparing(m -> m.getExecutable().toString());

    private enum Access { OWN, INHERITED, OPEN }

    // One ordered plan per set of peers, shared by every possible structural winner.
    private record Plan(List<MethodHandlerMatcher<DeserializingMessage>> methods, Access[] access,
                        boolean hasAlternatives) {
        static Plan compile(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
            boolean alternatives = false;
            var access = new Access[methods.size()];
            for (int i = 0; i < access.length; i++) {
                var method = methods.get(i);
                if (declaresAuthorization(method.getExecutable())) {
                    access[i] = Access.OWN;
                } else {
                    access[i] = ValidationUtils.requiresAuthorization(method.getTargetClass(), method.getExecutable())
                            ? Access.INHERITED : Access.OPEN;
                }
                alternatives |= access[i] == Access.OWN || access[i] != access[0];
            }
            return new Plan(methods, access, alternatives);
        }
    }

    private record Key(Class<?> owner, boolean visible, boolean isStatic, Object local, Object routing,
                       int priority, Object type, Object declaration) {}

    /** Registers effective policies even for members with a single method or route. */
    public void registerPolicies(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        for (var method : methods) {
            if (ValidationUtils.canIgnoreSilently(method.getTargetClass(), method.getExecutable())) {
                silentMethods = true;
                break;
            }
        }
        // An interceptor can resume on another thread, even for a single method with a User parameter.
        if (current == null && injectsUser(methods)) {
            requireSenderBinding();
        }
        if (stateful && !restricted) {
            restricted = methods.stream().anyMatch(
                    m -> ValidationUtils.requiresAuthorization(m.getTargetClass(), m.getExecutable()));
        }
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

    /** A single root without alternatives already has an authorization boundary of its own. */
    public void includeMembers() {
        if (restricted) {
            requireSenderBinding();
        }
    }

    /**
     * Groups the already compiled matches. For HTTP the caller supplies the methods for a single route,
     * together with the full route declarations used by compatibility mode.
     */
    public Map<Executable, Group> groups(List<MethodHandlerMatcher<DeserializingMessage>> methods,
                                          Map<Executable, ?> routes) {
        if (stateful && !broad || !mayHaveAlternatives(methods)) {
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
            // The common one-parameter declaration already has its type on the matcher.
            Object type = broad || routes != null ? null : switch (matcher.getParameterCount()) {
                case 0 -> List.of();
                case 1 -> matcher.getParameters()[0].getType();
                default -> Arrays.asList(m.getParameterTypes());
            };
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
            removeOverridden(candidates);
            if (candidates.size() < 2) {
                continue;
            }
            candidates.sort(preference);
            if (broad && routes == null) {
                var alternatives = HandlerInspector.potentialAlternatives(candidates);
                var plans = new IdentityHashMap<List<MethodHandlerMatcher<DeserializingMessage>>, Plan>(2);
                for (var method : candidates) {
                    var peers = alternatives.get(method.getExecutable());
                    if (peers != null) {
                        register(result, method, plans.computeIfAbsent(peers, Plan::compile), false);
                    }
                }
            } else {
                var plan = Plan.compile(candidates);
                for (var method : candidates) {
                    register(result, method, plan, routes != null);
                }
            }
        }
        if (!stateful && routes == null) {
            choices = result;
        }
        return result;
    }

    private void register(Map<Executable, Group> result, MethodHandlerMatcher<DeserializingMessage> method,
                          Plan plan, boolean http) {
        if (!plan.hasAlternatives()) {
            return;
        }
        result.put(method.getExecutable(), new Group(method, plan, http));
        requireSenderBinding();
        if (!warned && plan.methods.size() >= 10) {
            warned = true;
            log.warn("Selecting among {} handler methods on {}. Consider one handler with a role check.",
                     plan.methods.size(), method.getTargetClass().getName());
        }
    }

    // Reflection still dispatches to an override. A superclass declaration must never authorize it.
    private static void removeOverridden(List<MethodHandlerMatcher<DeserializingMessage>> candidates) {
        for (var candidate : candidates) {
            if (candidate.getExecutable().getDeclaringClass() != candidate.getTargetClass()) {
                var names = candidates.stream().map(m -> m.getExecutable().getName()).collect(Collectors.toSet());
                var overridden = ReflectionUtils.getAllMethods(candidate.getTargetClass()).stream()
                        .filter(m -> names.contains(m.getName()))
                        .flatMap(m -> ReflectionUtils.getMethodOverrideHierarchy(m).skip(1)).collect(Collectors.toSet());
                candidates.removeIf(m -> overridden.contains(m.getExecutable()));
                return;
            }
        }
    }

    /** A single tie in an existing matcher. No additional handler or interceptor chain is created. */
    public final class Group {
        private final MethodHandlerMatcher<DeserializingMessage> original;
        private final Plan plan;
        private final boolean http;
        private final Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited;

        private Group(MethodHandlerMatcher<DeserializingMessage> original, Plan plan, boolean http) {
            this(original, plan, http, null);
        }

        private Group(MethodHandlerMatcher<DeserializingMessage> original, Plan plan, boolean http,
                      Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited) {
            this.visited = visited;
            this.original = original;
            this.plan = plan;
            this.http = http;
        }

        /** Reuses the actual bindings already evaluated for this message and target only. */
        public Group withMatches(Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> matches) {
            return matches == null || matches.isEmpty() ? this : new Group(original, plan, http, matches);
        }

        /** Prepares an ordered set of local restrictions ending in an unconditional fallback. */
        public HandlerMethodPreparation<DeserializingMessage> prepare(
                LocalExecution input, List<HandlerMethodApplicability<DeserializingMessage>> candidates) {
            Object payload = input.getPayload();
            if (stateful || http || plan.access[0] != Access.OWN || payload == null
                || ValidationUtils.requiresAuthorization(payload.getClass())) {
                return HandlerMethodPreparation.unsupported();
            }
            var available = new HashMap<Executable, HandlerMethodPlan<DeserializingMessage>>();
            for (var candidate : candidates) {
                if (candidate.preparation().isPrepared()) {
                    var method = candidate.preparation().plan();
                    available.put(method.getMethod(), method);
                }
            }
            // Only a complete prefix ending in an open method can never need the ordinary refusal path.
            var ordered = new ArrayList<HandlerMethodPlan<DeserializingMessage>>();
            for (int i = 0; i < plan.access.length; i++) {
                var method = plan.methods.get(i);
                var prepared = available.get(method.getExecutable());
                // A stored sender ID may differ from the resolved user's ID.
                if (prepared == null || prepared.isPassive() || plan.access[i] == Access.INHERITED
                    || method.getParameterResolvers().stream().anyMatch(SenderIdParameterResolver.class::isInstance)
                    || !original.hasSamePreparedSpecificity(method, input)) {
                    break;
                }
                ordered.add(prepared);
                if (plan.access[i] == Access.OPEN) {
                    return HandlerMethodPreparation.prepared(new LocalRolePlan(ordered));
                }
            }
            return HandlerMethodPreparation.unsupported();
        }

        /** All potential route matches, for association discovery without a sender lookup. */
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return plan.methods.stream().flatMap(m -> m.matchingMethods(message));
        }

        /** Keeps the ordinary winner when no equally specific method admits the sender. */
        public HandlerInvoker select(Object target, DeserializingMessage message, HandlerInvoker winner) {
            // Preparation starts with the structural winner. A sender choice belongs to the invocation.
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
            for (var method : plan.methods) {
                if (method != original) {
                    var match = method.getInvokerOrNull(target, message);
                    if (match != null) {
                        return new Pending(match, new Group(method, plan, http), target);
                    }
                }
            }
            return null;
        }

        private HandlerInvoker choose(Object target, DeserializingMessage message, HandlerInvoker winner) {
            var request = current.get();
            if (request.denied()) {
                return winner;
            }
            var selected = request.selected();
            if (selected != null) {
                // A replacement may change parameter values, never the chosen method.
                return selected != original && plan.methods.contains(selected)
                        ? selected.getInvokerOrNull(target, message) : winner;
            }
            boolean requestMessage = message.getMessageType().isRequest();
            boolean winnerAvailable = winner != null && !expired.test(message, winner);
            // The structural winner can be passive, for example because it takes extra context.
            // Find an active peer before accepting a passive fallback or mapping a lookup failure.
            HandlerInvoker answer = winnerAvailable ? winner : null;
            int firstActive = -1;
            if (requestMessage && (answer == null || answer.isPassive())) {
                for (int i = 0; i < plan.methods.size(); i++) {
                    var method = plan.methods.get(i);
                    if (method == original || method.isPassive()) {
                        continue;
                    }
                    var match = peer(method, target, message, winner);
                    if (match != null) {
                        firstActive = i;
                        answer = match;
                        break;
                    }
                }
            }
            boolean active = requestMessage && answer != null && !answer.isPassive();
            HandlerInvoker refused = null;
            Authorization refusal = null;
            int firstFallback = -1;
            HandlerInvoker pending = null;
            for (int i = 0; i < plan.access.length; i++) {
                Access access = plan.access[i];
                // All inherited fallbacks share one policy. All public overrides admit the sender.
                if (firstFallback >= 0 && access == plan.access[firstFallback]) {
                    continue;
                }
                var method = plan.methods.get(i);
                // A passive fallback cannot answer a request or report an active method's denial.
                if (active && method.isPassive() && access != Access.OWN) {
                    continue;
                }
                HandlerInvoker candidate;
                if (method == original) {
                    candidate = winnerAvailable ? winner : null;
                } else if (requestMessage && !method.isPassive() && (!active || firstActive >= i)) {
                    candidate = firstActive == i ? answer : null;
                } else {
                    candidate = peer(method, target, message, winner);
                }
                if (candidate == null) {
                    continue;
                }
                if (access != Access.OWN && firstFallback < 0) {
                    firstFallback = i;
                    // If filters excluded all restrictions, only a difference between the remaining
                    // policies can justify changing the ordinary order.
                    if (refused == null && answer != null) {
                        pending = candidate;
                        continue;
                    }
                }
                if (pending != null) {
                    // The first fallback can only lose to a public override.
                    var outcome = request.check(pending);
                    if (outcome == Authorization.ALLOWED || request.failure() != null) {
                        return request.pick(plan.methods.get(firstFallback), pending);
                    }
                    return request.pick(method, candidate);
                }
                Authorization outcome = request.check(candidate);
                if (request.failure() != null && active && candidate.isPassive()) {
                    return answer;
                }
                if (outcome == Authorization.ALLOWED || request.failure() != null) {
                    return request.pick(method, candidate);
                }
                if (active && candidate.isPassive() && refused != null) {
                    continue;
                }
                if (refused == null || candidate == answer || (active && refused.isPassive())) {
                    refused = candidate;
                    refusal = outcome;
                } else if (access == Access.INHERITED && answer != null && !declaresAuthorization(answer.getMethod())) {
                    refused = answer;
                    refusal = outcome;
                }
            }
            return refused == null ? (answer == null ? winner : answer) : request.refuse(refused, refusal);
        }

        private HandlerInvoker peer(MethodHandlerMatcher<DeserializingMessage> method, Object target,
                                    DeserializingMessage message, HandlerInvoker winner) {
            var match = visited != null && visited.containsKey(method)
                    ? visited.get(method) : method.getInvokerOrNull(target, message);
            if (match == null || expired.test(message, match)) {
                return null;
            }
            return http || original.hasSameSpecificity(method, message, winner, match) ? match : null;
        }
    }

    /**
     * Attaches the original decision to the innermost invoker. An interceptor can call its continuation
     * on another thread, with a message that shares no context with the original.
     */
    public Handler<DeserializingMessage> bind(Handler<DeserializingMessage> handler) {
        return withLookup(handler, message -> current.isBound()
                ? handler.getInvoker(message).map(current.get()::bind) : Optional.empty());
    }

    /** Keeps repeated lookups by a plain decorator local to one invocation. */
    public Handler<DeserializingMessage> decorate(HandlerDecorator decorator, Handler<DeserializingMessage> handler) {
        var delegate = withLookup(handler, message ->
                message instanceof DecoratorMessage view && view.owner == handler
                        ? view.lookup() : handler.getInvoker(message));
        var wrapped = decorator.wrap(delegate);
        return wrapped == delegate ? handler : withLookup(wrapped, message ->
                wrapped.getInvoker(new DecoratorMessage(message, handler, current.get())));
    }

    private static Handler<DeserializingMessage> withLookup(
            Handler<DeserializingMessage> handler, Function<DeserializingMessage, Optional<HandlerInvoker>> lookup) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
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
        return current.get();
    }

    MethodAuthorization request(DeserializingMessage message, Supplier<User> user) {
        // Only a continuation for this exact replacement may reuse an earlier decision.
        // A nested dispatch from a resolver or a role provider starts a new request.
        if (current.isBound()) {
            var resumed = current.get().resume(message, user);
            if (resumed != null) {
                return resumed;
            }
        }
        return new MethodAuthorization(current, stateful, user, message, deferred);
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
        return current.get().authorizeMember(invoker);
    }
}
