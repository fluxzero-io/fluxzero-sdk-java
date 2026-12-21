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
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Delegate;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;

/**
 * Prepared local methods sharing a target and dispatch policy. Each retains its own descriptor and
 * interceptor chain. The selector is installed by the decorator responsible for the choice.
 * @hidden
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class CompositeLocalPlan implements HandlerMethodPlan<DeserializingMessage> {
    private final List<HandlerMethodPlan<DeserializingMessage>> methods;
    private final ToIntFunction<LocalExecution> selector;

    /** Keeps immutable alternatives until the owning decorator binds the selector. */
    public CompositeLocalPlan(List<HandlerMethodPlan<DeserializingMessage>> methods) {
        this(List.copyOf(methods), null);
    }

    @Delegate(types = HandlerDescriptor.class)
    private HandlerDescriptor descriptor() {
        return methods.getFirst();
    }

    /** Plans in selection order, for compiling the per-call selector. */
    public List<HandlerMethodPlan<DeserializingMessage>> methods() {
        return methods;
    }

    /** Binds a per-call choice without keeping the input. */
    public CompositeLocalPlan selectWith(ToIntFunction<LocalExecution> selector) {
        return new CompositeLocalPlan(methods, selector);
    }

    CompositeLocalPlan map(UnaryOperator<HandlerMethodPlan<DeserializingMessage>> wrap) {
        var result = new ArrayList<HandlerMethodPlan<DeserializingMessage>>(methods.size());
        for (var method : methods) {
            var prepared = wrap.apply(method);
            // Wrapping the branches after binding would hide a failed selection from the outer interceptor.
            if (prepared == null || selector != null && prepared != method) {
                return null;
            }
            result.add(prepared);
        }
        return new CompositeLocalPlan(List.copyOf(result), selector);
    }

    boolean anyMatch(Predicate<HandlerDescriptor> condition) {
        return methods.stream().anyMatch(condition);
    }

    @Override
    public boolean isApplicable(HandlerInput<DeserializingMessage> input) {
        if (selector == null || !(input instanceof LocalExecution) || input.getMessageIfAvailable() != null) {
            return false;
        }
        // Never retry ordinary matching after selection.
        for (int i = 0; i < methods.size(); i++) {
            if (!methods.get(i).isApplicable(input)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Object invoke(HandlerInput<DeserializingMessage> input) {
        return methods.get(selector.applyAsInt((LocalExecution) input)).invoke(input);
    }
}
