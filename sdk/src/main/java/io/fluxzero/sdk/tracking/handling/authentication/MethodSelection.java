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

import io.fluxzero.common.handling.HandlerInspector.MethodHandlerMatcher;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.CompositeLocalPlan;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.MethodAlternatives;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.Authorization;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.declaresAuthorization;

/** Compiled access rules for one ordered set of structural peers, shared between invocations. */
@Slf4j
final class MethodSelection {
    final List<MethodHandlerMatcher<DeserializingMessage>> methods;
    private final Access[] access;
    final boolean hasAlternatives;

    /** Whether the declarations warrant checking for a tie, before building any route index. */
    static boolean mayHaveAlternatives(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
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

    static final Comparator<MethodHandlerMatcher<?>> preference =
            Comparator.comparing((MethodHandlerMatcher<?> m) -> !declaresAuthorization(m.getExecutable()))
                    .thenComparing(m -> m.getExecutable().getName())
                    .thenComparing(m -> m.getExecutable().toString());

    private enum Access { OWN, INHERITED, OPEN }

    MethodSelection(List<MethodHandlerMatcher<DeserializingMessage>> methods) {
        this.methods = methods;
        this.access = new Access[methods.size()];
        boolean alternatives = false;
        for (int i = 0; i < access.length; i++) {
            var method = methods.get(i);
            access[i] = declaresAuthorization(method.getExecutable()) ? Access.OWN
                    : ValidationUtils.requiresAuthorization(method.getTargetClass(), method.getExecutable())
                    ? Access.INHERITED : Access.OPEN;
            alternatives |= access[i] == Access.OWN || access[i] != access[0];
        }
        hasAlternatives = alternatives;
    }

    void warnLargeGroup() {
        log.warn("Selecting among {} handler methods on {}. Consider one handler with a role check.",
                 methods.size(), methods.getFirst().getTargetClass().getName());
    }

    HandlerInvoker choose(MethodAuthorization request, MethodAlternatives matches) {
        HandlerInvoker refused = null;
        Authorization refusal = null;
        int i = 0;
        for (; i < access.length && access[i] == Access.OWN; i++) {
            var candidate = matches.match(i);
            if (candidate == null) {
                continue;
            }
            var outcome = request.check(candidate);
            if (request.failure() != null && matches.hasActiveAnswer() && candidate.isPassive()) {
                return matches.answer();
            }
            if (outcome == Authorization.ALLOWED || request.failure() != null) {
                return request.pick(methods.get(i), candidate);
            }
            if (refused == null || candidate == matches.answer()
                || matches.hasActiveAnswer() && refused.isPassive() && !candidate.isPassive()) {
                refused = candidate;
                refusal = outcome;
            }
        }
        return fallback(request, matches, i, refused, refusal);
    }

    // Only the first applicable method of each shared fallback policy matters.
    private HandlerInvoker fallback(MethodAuthorization request, MethodAlternatives matches, int start,
                                    HandlerInvoker refused, Authorization refusal) {
        int first = -1;
        HandlerInvoker pending = null;
        for (int i = start; i < access.length; i++) {
            if (first >= 0 && access[i] == access[first]
                || matches.hasActiveAnswer() && methods.get(i).isPassive()) {
                continue;
            }
            var candidate = matches.match(i);
            if (candidate == null) {
                continue;
            }
            if (first < 0) {
                first = i;
                if (refused == null && matches.answer() != null) {
                    // With no own restriction left, keep ordinary order unless a second policy applies.
                    pending = candidate;
                    continue;
                }
            }
            if (pending != null) {
                var outcome = request.check(pending);
                return outcome == Authorization.ALLOWED || request.failure() != null
                        ? request.pick(methods.get(first), pending) : request.pick(methods.get(i), candidate);
            }
            var outcome = request.check(candidate);
            if (outcome == Authorization.ALLOWED || request.failure() != null) {
                return request.pick(methods.get(i), candidate);
            }
            if (refused == null || candidate == matches.answer() || matches.hasActiveAnswer() && refused.isPassive()) {
                refused = candidate;
                refusal = outcome;
            } else if (access[i] == Access.INHERITED && matches.answer() != null
                       && !declaresAuthorization(matches.answer().getMethod())) {
                refused = matches.answer();
                refusal = outcome;
            }
        }
        return refused == null ? matches.ordinary() : request.refuse(refused, refusal);
    }

    /** Prepares an ordered set of local restrictions ending in an unconditional fallback. */
    HandlerMethodPreparation<DeserializingMessage> prepare(
            MethodHandlerMatcher<DeserializingMessage> original,
            LocalExecution input, List<HandlerMethodApplicability<DeserializingMessage>> candidates) {
        Object payload = input.getPayload();
        if (access[0] != Access.OWN || payload == null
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
        for (int i = 0; i < access.length; i++) {
            var method = methods.get(i);
            var prepared = available.get(method.getExecutable());
            // A stored sender ID may differ from the resolved user's ID.
            if (prepared == null || prepared.isPassive() || access[i] == Access.INHERITED
                || method.getParameterResolvers().stream().anyMatch(SenderIdParameterResolver.class::isInstance)
                || !original.hasSamePreparedSpecificity(method, input)) {
                break;
            }
            ordered.add(prepared);
            if (access[i] == Access.OPEN) {
                return HandlerMethodPreparation.prepared(new CompositeLocalPlan(ordered));
            }
        }
        return HandlerMethodPreparation.unsupported();
    }
}
