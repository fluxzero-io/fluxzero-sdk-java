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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * An inner decorator can ask its delegate for the invoker again, even on another thread.
 * Only this view carries the continuation. The shared input and registration never retain a sender.
 */
final class DecoratorMessage extends DeserializingMessage {
    final Handler<DeserializingMessage> owner;
    private final DeserializingMessage input;
    private final MethodAuthorization request;
    private Optional<HandlerInvoker> continuation;

    DecoratorMessage(DeserializingMessage input, Handler<DeserializingMessage> owner, MethodAuthorization request) {
        super(input);
        this.owner = owner;
        this.input = input;
        this.request = request;
    }

    synchronized Optional<HandlerInvoker> lookup() {
        if (continuation != null) {
            return continuation;
        }
        var match = request.select(() -> owner.getInvoker(input));
        continuation = match.map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
            @Override
            public Object invoke(BiFunction<Object, Object, Object> combiner) {
                return request.invokeAsSender(delegate, combiner);
            }
        });
        return match;
    }

    // Copy the live input, including its current context and any restored payload, without the continuation.
    @Override
    public DeserializingMessage withMetadata(Metadata metadata) {
        return input.withMetadata(metadata);
    }

    @Override
    public DeserializingMessage withPayload(Object payload) {
        return input.withPayload(payload);
    }

    @Override
    public DeserializingMessage withRestoredPayload(Object payload) {
        return input.withRestoredPayload(payload);
    }

    @Override
    public DeserializingMessage withMessage(Message message) {
        return input.withMessage(message);
    }

    @Override
    public DeserializingMessage withData(Data<byte[]> data) {
        return input.withData(data);
    }

    // Context is lazily initialized and copy-on-write. Keep authentication and decorators on the same input.
    @Override
    public <T> Optional<T> getContext(Class<T> key) {
        return input.getContext(key);
    }

    @Override
    public <T> T computeContextIfAbsent(Class<T> key, Function<DeserializingMessage, ? extends T> provider) {
        return input.computeContextIfAbsent(key, ignored -> provider.apply(this));
    }

    @Override
    public <T> DecoratorMessage putContext(Class<T> key, T value) {
        input.putContext(key, value);
        return this;
    }

    @Override
    public DecoratorMessage withoutContext(Class<?> key) {
        input.withoutContext(key);
        return this;
    }
}
