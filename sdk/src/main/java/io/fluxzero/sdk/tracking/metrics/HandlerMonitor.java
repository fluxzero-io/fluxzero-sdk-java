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

package io.fluxzero.sdk.tracking.metrics;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.web.WebRequest;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.fluxzero.sdk.common.ClientUtils.getLocalHandlerAnnotation;
import static io.fluxzero.sdk.common.ClientUtils.isLocalSelfHandler;
import static io.fluxzero.sdk.common.ClientUtils.isSelfTracking;
import static io.fluxzero.sdk.publishing.internal.AutomaticMetrics.forMonitor;
import static io.fluxzero.sdk.web.WebUtils.getWebPatterns;
import static java.time.temporal.ChronoUnit.NANOS;

@Slf4j
public class HandlerMonitor implements HandlerInterceptor {
    @Override
    public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> function,
                                                                    HandlerInvoker invoker) {
        PreparedHandlerInterceptor prepared = prepare(invoker);
        return prepared.interceptHandling(function, invoker);
    }

    @Override
    public PreparedHandlerInterceptor prepare(HandlerDescriptor handler) {
        Optional<LocalHandler> localHandler = getLocalHandlerAnnotation(handler.getTargetClass(), handler.getMethod());
        if (localHandler.filter(lh -> !lh.logMetrics()).isPresent()) {
            return PreparedHandlerInterceptor.noOp;
        }
        boolean alwaysLog = localHandler.map(LocalHandler::logMetrics).orElse(false);
        boolean selfTracking = handler.getTargetClass() != null
                               && isSelfTracking(handler.getTargetClass(), handler.getMethod());
        boolean defaultMonitor = getClass() == HandlerMonitor.class;
        return new PreparedHandlerInterceptor() {
            @Override
            public Object interceptHandling(DeserializingMessage message, HandlerDescriptor descriptor,
                                            BiFunction<Object, Object, Object> combiner,
                                            PreparedHandlerFunction next) {
                if (!alwaysLog && !selfTracking
                    && Objects.equals(descriptor.getTargetClass(), message.getPayloadClass())) {
                    return next.apply(message, descriptor, combiner);
                }
                // The global application can change while a local handler runs.
                Fluxzero owner = Fluxzero.getOptionally().orElse(null);
                // Subclasses may still use the protected metrics hook without an application.
                if (owner == null && defaultMonitor) {
                    return next.apply(message, descriptor, combiner);
                }
                Instant start = Instant.now();
                try {
                    Object result = next.apply(message, descriptor, combiner);
                    if (!(descriptor instanceof HandlerInvoker invoker) || !invoker.wasSkipped()) {
                        publishPreparedMetrics(owner, descriptor, message, false, start, result);
                    }
                    return result;
                } catch (Throwable e) {
                    publishPreparedMetrics(owner, descriptor, message, true, start, e);
                    throw e;
                }
            }

            @Override
            public boolean supportsHandlerMethod() {
                return defaultMonitor;
            }
        };
    }

    @Override
    public PreparedHandlerInputInterceptor prepareInput(HandlerDescriptor handler) {
        return getLocalHandlerAnnotation(handler.getTargetClass(), handler.getMethod())
                .filter(localHandler -> !localHandler.logMetrics())
                .map(ignored -> PreparedHandlerInputInterceptor.noOp).orElse(null);
    }

    @Override
    public PreparedHandlerInputInterceptor prepareInput(
            HandlerDescriptor handler, HandlerInput<DeserializingMessage> input) {
        Optional<LocalHandler> localHandler = getLocalHandlerAnnotation(
                handler.getTargetClass(), handler.getMethod());
        if (localHandler.isPresent()) {
            return localHandler.get().logMetrics() ? null : PreparedHandlerInputInterceptor.noOp;
        }
        Object payload = input.getPayload();
        boolean selfTracking = handler.getTargetClass() != null
                               && isSelfTracking(handler.getTargetClass(), handler.getMethod());
        return !selfTracking && payload != null && handler.getTargetClass() == payload.getClass()
                ? PreparedHandlerInputInterceptor.noOp : null;
    }

    @Override
    public boolean supportsPreparation() {
        return true;
    }

    private void publishPreparedMetrics(Fluxzero owner, HandlerDescriptor handler, DeserializingMessage message,
                                        boolean exceptionalResult, Instant start, Object result) {
        Fluxzero current = Fluxzero.instance.get();
        if (owner == null || owner == current) {
            publishBoundMetrics(owner, handler, message, exceptionalResult, start, result);
        } else if (owner.getClass() == DefaultFluxzero.class) {
            // Bind only the monitor and its completion snapshot, without allocating a task per local call.
            try {
                Fluxzero.instance.set(owner);
                publishBoundMetrics(owner, handler, message, exceptionalResult, start, result);
            } finally {
                Fluxzero.instance.set(current);
            }
        } else {
            // Custom implementations may isolate more than the application binding.
            try {
                owner.execute(fc -> publishBoundMetrics(fc, handler, message, exceptionalResult, start, result));
            } catch (Exception e) {
                log.error("Failed to publish handler metrics", e);
            }
        }
    }

    private void publishBoundMetrics(Fluxzero owner, HandlerDescriptor handler, DeserializingMessage message,
                                     boolean exceptionalResult, Instant start, Object result) {
        if (getClass() != HandlerMonitor.class && handler instanceof HandlerInvoker invoker) {
            publishMetrics(invoker, message, exceptionalResult, start, result);
        } else {
            publishMetrics(owner, handler, message, exceptionalResult, start, result);
        }
    }

    protected void publishMetrics(HandlerInvoker invoker, DeserializingMessage message,
                                  boolean exceptionalResult, Instant start, Object result) {
        publishMetrics(Fluxzero.getOptionally().orElse(null), invoker, message, exceptionalResult, start, result);
    }

    private void publishMetrics(Fluxzero owner, HandlerDescriptor handler, DeserializingMessage message,
                                boolean exceptionalResult, Instant start, Object result) {
        try {
            if (owner == null) {
                return;
            }
            String consumer = Tracker.current().map(Tracker::getName).orElseGet(() -> "local-" + message.getMessageType());
            boolean completed = !(result instanceof CompletableFuture<?>) || ((CompletableFuture<?>) result).isDone();
            forMonitor(owner).publish(new HandleMessageEvent(
                    consumer, handler.getTargetClass().getSimpleName(),
                    message.getIndex(), message.getMessageType(), message.getTopic(),
                    formatType(message, handler), exceptionalResult, start.until(Instant.now(), NANOS), completed));
            if (!completed) {
                Map<String, String> correlationData = Fluxzero.currentCorrelationData();
                var context = message.captureContext();
                ((CompletionStage<?>) result).whenComplete(context.wrap((r, e) -> forMonitor(owner).publish(
                        new CompleteMessageEvent(
                                consumer, handler.getTargetClass().getSimpleName(),
                                message.getIndex(), message.getMessageType(), message.getTopic(),
                                formatType(message, handler), e != null, start.until(Instant.now(), NANOS)),
                        Metadata.of(correlationData))));
            }
        } catch (Exception e) {
            log.error("Failed to publish handler metrics", e);
        }
    }

    private String formatType(DeserializingMessage message, HandlerDescriptor handler) {
        return handler instanceof HandlerInvoker invoker
                ? formatType(message, invoker) : formatHandlerType(message, handler);
    }

    protected String formatType(DeserializingMessage message, HandlerInvoker invoker) {
        return formatHandlerType(message, invoker);
    }

    private String formatHandlerType(DeserializingMessage message, HandlerDescriptor handler) {
        if (message.getMessageType() == MessageType.WEBREQUEST) {
            try {
                var webPatterns = getWebPatterns(handler.getTargetClass(), null, handler.getMethod());
                String uriPattern = webPatterns.size() == 1
                        ? webPatterns.getFirst().getUri() : WebRequest.getPathForLogging(message.getMetadata());
                return "%s %s".formatted(WebRequest.getMethod(message.getMetadata()), uriPattern);
            } catch (Exception ignored) {}
        }
        return message.getType();
    }

    protected boolean metricsDisabled(HandlerInvoker invoker) {
        return getLocalHandlerAnnotation(invoker).map(lh -> !lh.logMetrics()).orElse(false);
    }

    protected boolean logMetrics(HandlerInvoker invoker, HasMessage message) {
        return getLocalHandlerAnnotation(invoker).map(LocalHandler::logMetrics)
                .orElseGet(() -> !isLocalSelfHandler(invoker, message));
    }

}
