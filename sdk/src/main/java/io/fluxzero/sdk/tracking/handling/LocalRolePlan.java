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

import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.Authorization;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Delegate;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * An ordered choice of prepared methods within one local registration. The methods share the same
 * target and local dispatch policy. Each owns its descriptor and its prepared interceptor chain.
 * @hidden
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class LocalRolePlan implements HandlerMethodPlan<DeserializingMessage> {
    private final List<HandlerMethodPlan<DeserializingMessage>> methods;
    private final List<Function<User, Authorization>> checks;
    private final UserProvider userProvider;

    /** The last method must be an unconditional fallback. Every method shares the same local dispatch policy. */
    public LocalRolePlan(List<HandlerMethodPlan<DeserializingMessage>> methods) {
        this(List.copyOf(methods), null, null);
    }

    @Delegate(types = HandlerDescriptor.class)
    private HandlerDescriptor descriptor() {
        return methods.getFirst();
    }

    /** Binds the authentication boundary without resolving or retaining a user. */
    public LocalRolePlan authorize(UserProvider userProvider) {
        var checks = methods.subList(0, methods.size() - 1).stream()
                .map(m -> ValidationUtils.prepareAuthorization(m.getTargetClass(), m.getMethod())).toList();
        return new LocalRolePlan(methods, checks, userProvider);
    }

    LocalRolePlan map(UnaryOperator<HandlerMethodPlan<DeserializingMessage>> wrap) {
        var result = new ArrayList<HandlerMethodPlan<DeserializingMessage>>(methods.size());
        for (var method : methods) {
            var prepared = wrap.apply(method);
            // An outer interceptor must also see a failed sender or role lookup. The regular
            // invocation path retains its failure descriptor and continuation in that case.
            if (prepared == null || userProvider != null && prepared != method) {
                return null;
            }
            result.add(prepared);
        }
        return new LocalRolePlan(result, checks, userProvider);
    }

    boolean requiresLogging(Predicate<HandlerDescriptor> logs) {
        return methods.stream().anyMatch(logs);
    }

    @Override
    public boolean isApplicable(HandlerInput<DeserializingMessage> input) {
        if (userProvider == null || !(input instanceof LocalExecution) || input.getMessageIfAvailable() != null) {
            return false;
        }
        // Never retry ordinary matching after a role lookup.
        for (int i = 0; i < methods.size(); i++) {
            if (!methods.get(i).isApplicable(input)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Object invoke(HandlerInput<DeserializingMessage> input) {
        // Prepared dispatch already resolved the user for this invocation.
        User user = ((LocalExecution) input).getUser(userProvider);
        for (int i = 0; i < checks.size(); i++) {
            if (checks.get(i).apply(user) == Authorization.ALLOWED) {
                return methods.get(i).invoke(input);
            }
        }
        return methods.getLast().invoke(input);
    }
}
