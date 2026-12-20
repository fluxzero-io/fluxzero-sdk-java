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

import io.fluxzero.common.handling.Handler;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.scheduling.SchedulingInterceptor;
import io.fluxzero.sdk.tracking.handling.authentication.AuthenticatingInterceptor;
import io.fluxzero.sdk.tracking.handling.authentication.MethodSelection;
import io.fluxzero.sdk.tracking.handling.contentfiltering.ContentFilterInterceptor;
import io.fluxzero.sdk.tracking.handling.errorreporting.ErrorReportingInterceptor;
import io.fluxzero.sdk.tracking.handling.validation.ValidatingInterceptor;
import io.fluxzero.sdk.tracking.metrics.HandlerMonitor;
import lombok.AllArgsConstructor;

/**
 * Functional interface for decorating {@link Handler} instances that process {@link DeserializingMessage} objects.
 * <p>
 * A {@code HandlerDecorator} is used to wrap a handler with additional behavior. This provides a flexible mechanism for
 * implementing cross-cutting concerns such as authorization, metrics, context propagation, or logging.
 * </p>
 *
 * <p>
 * Unlike {@link HandlerInterceptor}, which focuses on message-level interception, a {@code HandlerDecorator} wraps the
 * entire handler object and can be applied at a higher level—for example, before handler resolution occurs.
 * </p>
 *
 * <h2>Composition</h2>
 * <p>
 * Decorators can be chained using {@link #andThen(HandlerDecorator)}, allowing multiple layers of behavior to be
 * composed in a defined order.
 * </p>
 *
 * <h2>Example:</h2>
 * <pre>{@code
 * public class MetricsDecorator implements HandlerDecorator {
 *     @Override
 *     public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
 *         return new Handler.DelegatingHandler<>(handler) {
 *             @Override
 *             public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
 *                 return handler.getInvoker(message).map(match -> new HandlerInvoker.DelegatingHandlerInvoker(match) {
 *                     @Override
 *                     public Object invoke(BiFunction<Object, Object, Object> combiner) {
 *                         long start = System.nanoTime();
 *                         try {
 *                             return delegate.invoke(combiner);
 *                         } finally {
 *                             metrics.recordLatency(System.nanoTime() - start);
 *                         }
 *                     }
 *                 });
 *             }
 *         };
 *     }
 * }
 * }</pre>
 *
 * @see HandlerInterceptor
 */
@FunctionalInterface
public interface HandlerDecorator {

    /**
     * A no-op decorator that returns the original handler unmodified.
     */
    HandlerDecorator noOp = h -> h;

    /**
     * Wraps the given handler with additional behavior.
     *
     * @param handler the original handler to be wrapped
     * @return a decorated handler
     */
    Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler);

    /**
     * Chains this decorator with another, producing a composite decorator.
     * <p>
     * The {@code next} decorator is applied first, followed by this decorator.
     *
     * @param next the decorator to apply before this one
     * @return a combined {@code HandlerDecorator}
     */
    default HandlerDecorator andThen(HandlerDecorator next) {
        return new MergedDecorator(this, next);
    }

    /**
     * A composite decorator that merges two decorators into one. The {@code second} is applied first, then
     * {@code first}.
     */
    @AllArgsConstructor
    class MergedDecorator implements HandlerDecorator {
        private final HandlerDecorator first, second;

        // Only traverse compositions built by andThen. User decorators own their wrapping semantics.
        static <T extends HandlerDecorator> T find(HandlerDecorator decorator, Class<T> type) {
            if (decorator != null && decorator.getClass() == MergedDecorator.class) {
                MergedDecorator pair = (MergedDecorator) decorator;
                T result = find(pair.first, type);
                return result == null ? find(pair.second, type) : result;
            }
            return decorator != null && decorator.getClass() == type ? type.cast(decorator) : null;
        }

        // Unknown decorators can replace a message or resume on a different worker on either side
        // of authentication. Only the exact built-in implementations keep the original sender in place.
        static boolean needsSenderBinding(HandlerDecorator decorator) {
            var type = decorator.getClass();
            if (type == MergedDecorator.class) {
                var pair = (MergedDecorator) decorator;
                return needsSenderBinding(pair.first) || needsSenderBinding(pair.second);
            }
            return decorator != noOp && type != AuthenticatingInterceptor.class && type != HandlerMonitor.class
                   && type != RequestGraphResponseInterceptor.class && type != DataProtectionInterceptor.class
                   && type != ContentFilterInterceptor.class && type != ValidatingInterceptor.class
                   && type != SchedulingInterceptor.class && type != ErrorReportingInterceptor.class;
        }

        // Bind the policy at the existing authentication boundary without rebuilding the decorator chain.
        static Handler<DeserializingMessage> wrap(HandlerDecorator decorator, Handler<DeserializingMessage> handler,
                                                   AuthenticatingInterceptor authentication, MethodSelection selection) {
            if (decorator.getClass() == MergedDecorator.class) {
                MergedDecorator pair = (MergedDecorator) decorator;
                var inner = wrap(pair.second, handler, authentication, selection);
                if (find(pair.second, AuthenticatingInterceptor.class) == authentication) {
                    if (needsSenderBinding(pair.first)) {
                        selection.deferAuthorization();
                    }
                    return pair.first.wrap(inner);
                }
                return wrap(pair.first, inner, authentication, selection);
            }
            if (decorator == authentication) {
                return authentication.wrap(handler, selection);
            }
            return decorator == noOp || decorator instanceof HandlerInterceptor
                    ? decorator.wrap(handler) : selection.decorate(decorator, handler);
        }

        @Override
        public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
            return first.wrap(second.wrap(handler));
        }
    }
}
