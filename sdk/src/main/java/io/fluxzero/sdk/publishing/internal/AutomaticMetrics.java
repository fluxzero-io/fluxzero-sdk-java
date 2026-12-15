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

package io.fluxzero.sdk.publishing.internal;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.DefaultGenericGateway;
import io.fluxzero.sdk.publishing.DefaultMetricsGateway;
import io.fluxzero.sdk.publishing.GenericGateway;
import io.fluxzero.sdk.publishing.MetricsGateway;

import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

/**
 * SDK monitors share the application's dispatch chain and local handlers. They stop before
 * the client closes, even if a cache listener or a handler still holds the application context.
 * @hidden
 */
public final class AutomaticMetrics extends DefaultMetricsGateway implements UnaryOperator<SerializedMessage> {
    private final ApplicationGateway application;
    private final boolean defaultDispatch;
    private volatile boolean stopped;

    public AutomaticMetrics(GenericGateway delegate) {
        super(delegate);
        application = new ApplicationGateway(delegate, this);
        // Custom gateways may implement the ordinary publish overload differently.
        defaultDispatch = delegate.getClass() == DefaultGenericGateway.class;
    }

    private static class ApplicationGateway extends DefaultMetricsGateway {
        private final AutomaticMetrics monitor;

        ApplicationGateway(GenericGateway delegate, AutomaticMetrics monitor) {
            super(delegate);
            this.monitor = monitor;
        }
    }

    public MetricsGateway applicationGateway() {
        return application;
    }

    public static MetricsGateway forMonitor(Fluxzero fluxzero) {
        MetricsGateway gateway = fluxzero.metricsGateway();
        // Only the application gateway owns the dispatch chain. Keep decorators in control while active.
        return gateway instanceof ApplicationGateway app
                && (app.monitor.application == gateway || app.monitor.stopped)
                ? app.monitor : gateway;
    }

    public static boolean allowsLocalAppend(DeserializingMessage message, Fluxzero fluxzero) {
        if (message.getMessageType() != MessageType.METRICS) {
            return true;
        }
        var origin = message.getContext(AutomaticMetrics.class).orElse(null);
        if (origin == null) {
            return true;
        }
        // A cache listener can run in another application's context. Either one may have stopped.
        return !origin.stopped && !(fluxzero.metricsGateway() instanceof ApplicationGateway target && target.monitor.stopped);
    }

    public void stop() {
        stopped = true;
    }

    @Override
    public CompletableFuture<Void> publish(Object payload, Metadata metadata, Guarantee guarantee) {
        if (stopped) {
            return CompletableFuture.completedFuture(null);
        }
        return defaultDispatch ? sendAndForget(guarantee, this, new Message(payload, metadata))
                : super.publish(payload, metadata, guarantee);
    }

    @Override
    public SerializedMessage apply(SerializedMessage message) {
        // The dispatch interceptors may have stopped the application.
        return stopped ? null : message;
    }
}
