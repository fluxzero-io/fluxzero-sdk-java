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

import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.authentication.MethodSelection;

import java.lang.reflect.Executable;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/** Only the structural winner can be cached. Association discovery still sees every matching method. */
record RoleAwareMatcher(HandlerMatcher<Object, DeserializingMessage> ordinary,
                        Map<Executable, MethodSelection.Group> groups)
        implements HandlerMatcher<Object, DeserializingMessage> {
    @Override
    public boolean canHandle(DeserializingMessage message) {
        return ordinary.canHandle(message);
    }

    @Override
    public Stream<Executable> matchingMethods(DeserializingMessage message) {
        return ordinary.matchingMethods(message);
    }

    @Override
    public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
        return Optional.ofNullable(getInvokerOrNull(target, message));
    }

    @Override
    public HandlerInvoker getInvokerOrNull(Object target, DeserializingMessage message) {
        var winner = ordinary.getInvokerOrNull(target, message);
        var group = winner == null ? null : groups.get(winner.getMethod());
        return group == null ? winner : group.select(target, message, winner);
    }

    @Override
    public HandlerMethodPlanner<DeserializingMessage> bindHandlerMethodPlanner(Object target) {
        return guard(ordinary.bindHandlerMethodPlanner(target));
    }

    @Override
    public HandlerMethodPlanner<DeserializingMessage> bindPayloadHandlerMethodPlanner() {
        return guard(ordinary.bindPayloadHandlerMethodPlanner());
    }

    private HandlerMethodPlanner<DeserializingMessage> guard(HandlerMethodPlanner<DeserializingMessage> planner) {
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
        return preparation.isPrepared() && groups.containsKey(preparation.plan().getMethod())
                ? HandlerMethodPreparation.unsupported() : preparation;
    }
}
