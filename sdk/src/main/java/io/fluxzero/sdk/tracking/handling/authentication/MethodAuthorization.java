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
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.Authorization;

import java.lang.reflect.Executable;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.rethrow;

/** The sender, authorization decisions and continuation of one call through the authentication interceptor. */
final class MethodAuthorization {
    private record Policy(Class<?> target, Executable method) {}

    private final ScopedValue<MethodAuthorization> scope;
    private final Map<Policy, Authorization> policies;
    private boolean invoking;
    private MethodHandlerMatcher<DeserializingMessage> selected;
    private final DeserializingMessage original;
    private Object replacement;
    private Supplier<User> resolve;
    private User user;
    private Authorization refusal;
    private Throwable failure;

    MethodAuthorization(ScopedValue<MethodAuthorization> scope, boolean stateful,
                        Supplier<User> resolve, DeserializingMessage original) {
        this.scope = scope;
        this.policies = stateful ? new HashMap<>() : null;
        this.resolve = resolve;
        this.original = original;
    }

    boolean resume(DeserializingMessage message) {
        if (message != replacement) {
            return false;
        }
        replacement = null;
        return true;
    }

    User user() {
        if (resolve != null) {
            user = resolve.get();
            resolve = null;
        }
        return user;
    }

    <T> T select(Supplier<T> action) {
        return ScopedValue.where(scope, this).call(action::get);
    }

    MethodHandlerMatcher<DeserializingMessage> selected() {
        return selected;
    }

    HandlerInvoker pick(MethodHandlerMatcher<DeserializingMessage> method, HandlerInvoker candidate) {
        if (policies == null) {
            selected = method;
        }
        return candidate;
    }

    boolean denied() {
        return failure != null || refusal != null;
    }

    Throwable failure() {
        return failure;
    }

    HandlerInvoker refuse(HandlerInvoker invoker, Authorization outcome) {
        if (invoking) {
            return outcome.enforce() ? invoker : null;
        }
        refusal = outcome;
        return invoker;
    }

    HandlerInvoker authorizeMember(HandlerInvoker invoker) {
        if (denied()) {
            return invoker;
        }
        Authorization outcome = check(invoker);
        return outcome == Authorization.ALLOWED || failure != null ? invoker : refuse(invoker, outcome);
    }

    // Preserve the descriptor for failure mapping at the authentication boundary. A member
    // discovered during invocation is already inside that boundary and must fail immediately.
    Authorization check(HandlerInvoker invoker) {
        try {
            return evaluate(invoker);
        } catch (Throwable failure) {
            if (invoking) {
                throw failure;
            }
            this.failure = failure;
            return null;
        }
    }

    private Authorization evaluate(HandlerInvoker invoker) {
        var target = invoker.getTargetClass();
        var method = invoker.getMethod();
        if (policies == null) {
            return ValidationUtils.authorization(target, method, user());
        }
        // Member discovery is repeated after the parent runs. Never repeat a successful or
        // negative role lookup for the same declaration within this operation.
        return policies.computeIfAbsent(new Policy(target, method),
                ignored -> ValidationUtils.authorization(target, method, user()));
    }

    boolean decided(HandlerInvoker invoker) {
        if (denied()) {
            return true;
        }
        if (policies != null) {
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
                var copy = new MethodAuthorization(scope, policies != null, MethodAuthorization.this::user, original);
                copy.replacement = replacement;
                copy.selected = selected;
                if (policies != null) {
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
                if (policies == null) {
                    return delegate.invoke(combiner);
                }
                invoking = true;
                return select(() -> delegate.invoke(combiner));
            }
        };
    }
}
