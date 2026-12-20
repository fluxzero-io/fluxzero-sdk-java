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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.routing.RoutingKey;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Equally ranked methods within one registration. Probes are lazy and local to a single target
 * and message. A request may need an active response even when its ordinary winner is passive.
 * @hidden
 */
public final class MethodAlternatives {
    /**
     * Compiles alternatives from the methods in a single registration.
     * @hidden
     */
    public interface Registration {
        /** Registers all declarations and indicates whether grouping is needed. */
        boolean register(List<MethodHandlerMatcher<DeserializingMessage>> methods);

        /** Whether matching can cross different declarations. */
        boolean broad();

        /** After member discovery, supplies a final match step for routed targets, or null if unnecessary. */
        BiFunction<DeserializingMessage, HandlerInvoker, HandlerInvoker> afterRouting(boolean hasMembers);

        /** Builds a matcher for each declaration having alternatives within a group. */
        Map<Executable, ? extends HandlerMatcher<Object, DeserializingMessage>> groups(
                List<MethodHandlerMatcher<DeserializingMessage>> methods, Map<Executable, ?> declarations);
    }

    private record Key(Class<?> owner, boolean visible, boolean isStatic, Object local, Object routing,
                       int priority, Object type, Object declaration) {}

    /**
     * Indexes compatible declarations once. HTTP supplies its route declarations. Other messages
     * use actual parameter bindings to narrow the index further when a message arrives.
     */
    public static Map<Executable, List<MethodHandlerMatcher<DeserializingMessage>>> group(
            List<MethodHandlerMatcher<DeserializingMessage>> methods, Map<Executable, ?> routes,
            boolean broad, boolean stateful, Comparator<MethodHandlerMatcher<?>> preference,
            Predicate<List<MethodHandlerMatcher<DeserializingMessage>>> needed) {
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
        Map<Executable, List<MethodHandlerMatcher<DeserializingMessage>>> result = new HashMap<>();
        for (var candidates : grouped.values()) {
            if (!needed.test(candidates)) {
                continue;
            }
            removeOverridden(candidates);
            if (candidates.size() < 2) {
                continue;
            }
            candidates.sort(preference);
            if (broad && routes == null) {
                result.putAll(HandlerInspector.potentialAlternatives(candidates));
            } else {
                for (var method : candidates) {
                    result.put(method.getExecutable(), candidates);
                }
            }
        }
        return result;
    }

    // Reflection still dispatches to an override. A superclass declaration cannot stand in for it.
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

    private final List<MethodHandlerMatcher<DeserializingMessage>> methods;
    private final Object target;
    private final DeserializingMessage message;
    private final MethodHandlerMatcher<DeserializingMessage> original;
    private final HandlerInvoker winner;
    private final boolean available;
    private final boolean http;
    private final BiPredicate<DeserializingMessage, HandlerInvoker> expired;
    private final Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited;
    private final HandlerInvoker answer;
    private final int firstActive;

    /** Retains earlier hits and misses so a dynamic parameter or filter is evaluated only once. */
    public MethodAlternatives(Object target, DeserializingMessage message,
                              MethodHandlerMatcher<DeserializingMessage> original, HandlerInvoker winner,
                              List<MethodHandlerMatcher<DeserializingMessage>> methods, boolean http,
                              BiPredicate<DeserializingMessage, HandlerInvoker> expired,
                              Map<HandlerMatcher<Object, DeserializingMessage>, HandlerInvoker> visited) {
        this.methods = methods;
        this.target = target;
        this.message = message;
        this.original = original;
        this.winner = winner;
        this.http = http;
        this.expired = expired;
        this.visited = visited;
        available = winner != null && !expired.test(message, winner);
        HandlerInvoker responder = available ? winner : null;
        int index = -1;
        if (message.getMessageType().isRequest() && (responder == null || responder.isPassive())) {
            for (int i = 0; i < methods.size(); i++) {
                var method = methods.get(i);
                if (method != original && !method.isPassive()) {
                    var match = peer(method);
                    if (match != null) {
                        index = i;
                        responder = match;
                        break;
                    }
                }
            }
        }
        answer = responder;
        firstActive = index;
    }

    /** The ordinary available match, preferring a responder for requests. */
    public HandlerInvoker answer() {
        return answer;
    }

    /** Whether the matched request has a non-passive method for a response or failure. */
    public boolean hasActiveAnswer() {
        return message.getMessageType().isRequest() && answer != null && !answer.isPassive();
    }

    /** Preserves the ordinary winner when all candidates expired, including its expiry handling. */
    public HandlerInvoker ordinary() {
        return answer == null ? winner : answer;
    }

    /** Returns the applicable method at this position or null when it cannot compete. */
    public HandlerInvoker match(int index) {
        var method = methods.get(index);
        if (method == original) {
            return available ? winner : null;
        }
        if (message.getMessageType().isRequest() && !method.isPassive()
            && (!hasActiveAnswer() || firstActive >= index)) {
            return firstActive == index ? answer : null;
        }
        return peer(method);
    }

    private HandlerInvoker peer(MethodHandlerMatcher<DeserializingMessage> method) {
        var match = visited != null && visited.containsKey(method)
                ? visited.get(method) : method.getInvokerOrNull(target, message);
        if (match == null || expired.test(message, match)) {
            return null;
        }
        return http || original.hasSameSpecificity(method, message, winner, match) ? match : null;
    }
}
