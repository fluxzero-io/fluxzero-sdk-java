/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;

import static io.fluxzero.common.ObjectUtils.forceThrow;

/**
 * Exposes asynchronous results of typed requests as CompletableFutures and unwraps their optional values.
 * Runs before content filtering so that filters see the same value as for an ordinary synchronous handler.
 */
public final class RequestResultInterceptor implements HandlerInterceptor {
    @Override
    public Function<DeserializingMessage, Object> interceptHandling(
            Function<DeserializingMessage, Object> function, HandlerInvoker invoker) {
        return prepare(invoker).interceptHandling(function, invoker);
    }

    @Override
    public boolean supportsPreparation() {
        return true;
    }

    @Override
    public PreparedHandlerInterceptor prepare(HandlerDescriptor handler) {
        var adapter = adapter(handler);
        if (adapter == null) {
            return PreparedHandlerInterceptor.noOp;
        }
        return (message, descriptor, combiner, next) -> {
            Object result = next.apply(message, descriptor, combiner);
            return Request.class.isAssignableFrom(message.getPayloadClass()) ? adapter.adapt(result) : result;
        };
    }

    @Override
    public PreparedHandlerInputInterceptor prepareInput(HandlerDescriptor handler) {
        var adapter = adapter(handler);
        if (adapter == null) {
            return PreparedHandlerInputInterceptor.noOp;
        }
        return (input, descriptor, next) -> {
            Object result = next.apply(input, descriptor);
            return input.getPayload() instanceof Request<?> ? adapter.adapt(result) : result;
        };
    }

    private static Adapter adapter(HandlerDescriptor handler) {
        if (handler.isPassive() || !(handler.getMethod() instanceof Method method)) {
            return null;
        }
        Type result = futureResult(method);
        if (result == null) {
            return null;
        }
        if (result instanceof ParameterizedType pt && pt.getRawType() == Optional.class) {
            return Adapter.OPTIONAL;
        }
        return CompletableFuture.class.isAssignableFrom(method.getReturnType()) ? null : Adapter.ASYNC;
    }

    static Type futureResult(Method method) {
        Class<?> raw = method.getReturnType();
        Type type = method.getGenericReturnType();
        if (!(type instanceof TypeVariable<?>) && !Future.class.isAssignableFrom(raw)
            && !CompletionStage.class.isAssignableFrom(raw)) {
            return null;
        }
        if (type instanceof ParameterizedType pt && (raw == CompletableFuture.class || raw == Future.class
                                                    || raw == CompletionStage.class)) {
            Type result = pt.getActualTypeArguments()[0];
            if (!(result instanceof TypeVariable<?>)) {
                return result;
            }
        }
        return ReflectionUtils.getTypeMetadata(method.getDeclaringClass())
                .specializedMetadata(FutureResults.class, ignored -> new FutureResults())
                .types.computeIfAbsent(method, m -> Optional.ofNullable(FutureResults.resolve(m.getGenericReturnType())))
                .orElse(null);
    }

    private static final class FutureResults {
        private final ConcurrentHashMap<Method, Optional<Type>> types = new ConcurrentHashMap<>();

        private static Type resolve(Type type) {
            if (type instanceof TypeVariable<?> variable) {
                for (Type bound : variable.getBounds()) {
                    Type result = resolve(bound);
                    if (result != null) {
                        return result;
                    }
                }
                return null;
            }
            Class<?> raw = ReflectionUtils.rawClass(type);
            if (!Future.class.isAssignableFrom(raw) && !CompletionStage.class.isAssignableFrom(raw)) {
                return null;
            }
            Type wrapper = ReflectionUtils.getGenericType(type, Future.class.isAssignableFrom(raw)
                    ? Future.class : CompletionStage.class);
            return wrapper instanceof ParameterizedType pt ? pt.getActualTypeArguments()[0] : Object.class;
        }
    }

    private enum Adapter {
        ASYNC, OPTIONAL;

        Object adapt(Object result) {
            if (result instanceof CompletionStage<?> stage) {
                var future = stage.toCompletableFuture();
                return this == OPTIONAL ? future.thenApply(this::unwrap) : future;
            }
            if (result instanceof Future<?> future) {
                // A plain Future has no callback API. Never block the handler or a common-pool worker.
                return CompletableFuture.supplyAsync(() -> unwrap(await(future)),
                        future.isDone() ? Runnable::run : Thread::startVirtualThread);
            }
            return result;
        }

        private Object unwrap(Object value) {
            return this == OPTIONAL && value instanceof Optional<?> optional ? optional.orElse(null) : value;
        }
    }

    private static Object await(Future<?> future) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            return forceThrow(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return forceThrow(e);
        }
    }
}
