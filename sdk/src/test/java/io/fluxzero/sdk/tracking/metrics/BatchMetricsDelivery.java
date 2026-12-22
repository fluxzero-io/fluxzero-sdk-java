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

package io.fluxzero.sdk.tracking.metrics;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.client.LocalTrackingClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.METRICS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchMetricsDelivery {
    enum Failure { DIRECT, FAILED_FUTURE, DELAYED }

    static void verifyRecovery(Failure failure, RuntimeException unavailable) throws Exception {
        var client = new FailingMetricsClient(failure, unavailable);
        try (var app = DefaultFluxzero.builder().disableAutomaticTracking().disableApplicationLifecycleMetrics()
                .disableKeepalive().disableShutdownHook().build(client)) {
            var indices = new ArrayList<Long>();
            var config = ConsumerConfiguration.builder().name("batch-metrics").maxFetchSize(1).threads(1).build();
            var tracker = DefaultTracker.start(messages -> {
                Thread.currentThread().setUncaughtExceptionHandler((thread, error) ->
                        client.recovered.completeExceptionally(error));
                indices.add(messages.getFirst().getIndex());
            }, EVENT, config, app);
            try {
                app.execute(fc -> {
                    Fluxzero.publishEvent("first");
                    Fluxzero.publishEvent("second");
                    Fluxzero.publishEvent("third");
                });
                client.recovered.get(5, TimeUnit.SECONDS);
                // The worker must reach the third batch before either delayed failure becomes visible.
                client.pending.completeExceptionally(unavailable);
            } finally {
                tracker.cancel();
            }
            assertEquals(3, indices.size());
            assertTrue(indices.getFirst() < indices.get(1) && indices.get(1) < indices.getLast());
            assertEquals(indices.getLast(), client.getTrackingClient(EVENT).getPosition(config.getName())
                    .getIndex(0).orElseThrow());
        }
    }

    private static class FailingMetricsClient extends LocalClient {
        private final Failure failure;
        private final RuntimeException unavailable;
        private final CompletableFuture<Void> pending = new CompletableFuture<>();
        private final CompletableFuture<Void> recovered = new CompletableFuture<>();

        FailingMetricsClient(Failure failure, RuntimeException unavailable) {
            super(Duration.ofMinutes(2));
            this.failure = failure;
            this.unavailable = unavailable;
        }

        @Override
        protected GatewayClient createGatewayClient(MessageType type, String topic) {
            if (type != METRICS) {
                return super.createGatewayClient(type, topic);
            }
            return new LocalTrackingClient(type, topic, Duration.ofMinutes(2)) {
                private int attempts;

                @Override
                public CompletableFuture<Void> append(Guarantee guarantee, SerializedMessage... messages) {
                    if (++attempts <= 2) {
                        return switch (failure) {
                            case DIRECT -> throw unavailable;
                            case FAILED_FUTURE -> CompletableFuture.failedFuture(unavailable);
                            case DELAYED -> pending;
                        };
                    }
                    var result = super.append(guarantee, messages);
                    recovered.complete(null);
                    return result;
                }
            };
        }
    }
}
