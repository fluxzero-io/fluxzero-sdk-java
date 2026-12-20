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

import io.fluxzero.common.handling.HandlerDescriptor;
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
import java.util.function.Function;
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
    private final boolean deferred;
    private Object replacement;
    private MethodAuthorization previous;
    private Function<DeserializingMessage, User> resolve;
    private User user;
    private Authorization refusal;
    private Throwable failure;

    MethodAuthorization(ScopedValue<MethodAuthorization> scope, boolean stateful,
                        Function<DeserializingMessage, User> resolve, DeserializingMessage original, boolean deferred) {
        this.scope = scope;
        this.policies = stateful ? new HashMap<>() : null;
        this.resolve = resolve;
        this.original = original;
        this.deferred = deferred;
    }

    MethodAuthorization resume(DeserializingMessage message, Function<DeserializingMessage, User> sender) {
        if (message != replacement) {
            return null;
        }
        replacement = null;
        // Only a replacement above authentication reaches this boundary. A different sender must
        // independently qualify for the same method. Do not equate principals by id or name.
        // Even the same User instance can lose roles between selection and invocation.
        var result = new MethodAuthorization(scope, policies != null, sender, message, deferred);
        result.previous = this;
        result.selected = selected;
        // Rematching a copy must not replace an admitted member with an open alternative.
        // Recheck the admitted set for both senders at the authentication boundary.
        if (policies != null) {
            result.policies.putAll(policies);
        }
        return result;
    }

    boolean resumedMembers() {
        return previous != null && policies != null && !policies.isEmpty();
    }

    boolean recheckMembers() {
        return deferred && policies != null && !policies.isEmpty();
    }

    boolean recheckMethods(HandlerDescriptor invoker) {
        return recheckMembers() || deferred && invoker.getMethod() != null
                && ValidationUtils.requiresAuthorization(invoker.getTargetClass(), invoker.getMethod());
    }

    boolean authorizeMethods(HandlerDescriptor invoker) {
        for (var earlier = previous; earlier != null; earlier = earlier.previous) {
            if (earlier.user() != user() && !authorizeMethods(invoker, earlier.user())) {
                return false;
            }
        }
        return authorizeMethods(invoker, user());
    }

    boolean authorizeMethods(HandlerDescriptor invoker, User sender) {
        // A stateful invoker exposes only the first descriptor. Recheck all admitted members
        // before any root effects, without reconsidering alternatives we already rejected.
        if (policies != null) {
            for (var entry : policies.entrySet()) {
                var policy = entry.getKey();
                if (entry.getValue() == Authorization.ALLOWED
                    && !ValidationUtils.assertAuthorized(policy.target(), policy.method(), sender)) {
                    return false;
                }
            }
            if (decided(invoker)) {
                return true;
            }
        }
        return invoker.getMethod() == null
               || ValidationUtils.assertAuthorized(invoker.getTargetClass(), invoker.getMethod(), sender);
    }

    boolean authorizePayload(Class<?> type) {
        if (previous != null) {
            if (!previous.authorizePayload(type)) {
                return false;
            }
            if (previous.user() == user()) {
                return true; // Just checked this instance, including any revocation.
            }
        }
        return ValidationUtils.assertAuthorized(type, user());
    }

    User user() {
        if (resolve != null) {
            user = resolve.apply(original);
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
        if (previous != null) {
            var original = previous.evaluate(invoker);
            if (original != Authorization.ALLOWED) {
                return original;
            }
        }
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

    boolean decided(HandlerDescriptor invoker) {
        if (denied()) {
            return true;
        }
        if (policies != null) {
            return policies.get(new Policy(invoker.getTargetClass(), invoker.getMethod())) == Authorization.ALLOWED;
        }
        return previous == null && selected != null && selected.getTargetClass() == invoker.getTargetClass()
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
                var message = replacement instanceof DeserializingMessage m ? m : original;
                Class<?> payloadType = original.getPayloadClass();
                boolean changedType = payloadType != message.getPayloadClass();
                if (changedType && (protectedType(payloadType) || protectedType(message.getPayloadClass()))) {
                    throw new UnsupportedOperationException("Replacing a message cannot change its protected payload type");
                }
                var copy = new MethodAuthorization(scope, policies != null,
                                                   ignored -> MethodAuthorization.this.user(), message, deferred);
                copy.replacement = replacement;
                copy.previous = previous;
                copy.selected = changedType ? null : selected;
                if (policies != null) {
                    copy.policies.putAll(policies);
                }
                HandlerInvoker rebound = copy.select(matcher);
                if (!copy.enforce()) {
                    return null;
                }
                if (rebound == null) {
                    return null;
                }
                // A continuation below authentication has no further method check.
                boolean sameMethod = Objects.equals(rebound.getMethod(), getMethod());
                boolean publicDestination = changedType && policies == null && rebound.getMethod() != null
                        && !ValidationUtils.requiresAuthorization(rebound.getTargetClass(), rebound.getMethod());
                if (rebound.getTargetClass() != getTargetClass() || !(sameMethod || publicDestination)) {
                    throw new UnsupportedOperationException("Replacing a message cannot change the authorized method");
                }
                return rebound;
            }

            @Override
            public Object invoke(BiFunction<Object, Object, Object> combiner) {
                if (policies == null) {
                    return invokeAsSender(delegate, combiner);
                }
                invoking = true;
                return select(() -> invokeAsSender(delegate, combiner));
            }
        };
    }

    // An interceptor can call its continuation from a worker with a different active user.
    Object invokeAsSender(HandlerInvoker invoker, BiFunction<Object, Object, Object> combiner) {
        User prior = User.getCurrent();
        User sender = user();
        if (prior == sender) {
            return invoker.invoke(combiner);
        }
        try {
            User.current.set(sender);
            return invoker.invoke(combiner);
        } finally {
            User.current.set(prior);
        }
    }
}
