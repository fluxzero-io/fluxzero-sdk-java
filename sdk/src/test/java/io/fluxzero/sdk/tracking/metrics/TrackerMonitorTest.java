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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TrackerMonitorTest {
    @Test
    void propagatesBatchProcessingFailures() {
        var app = TestFixture.create().getFluxzero();
        var batch = new MessageBatch(new int[]{0, 1}, List.of(new Message("event").serialize(app.serializer())),
                                     1L, null, true);
        var config = ConsumerConfiguration.builder().name("test").build();
        var tracker = new Tracker("id", MessageType.EVENT, null, config, batch);
        var failure = new IllegalStateException("Consumer failed");
        var monitored = new TrackerMonitor().intercept(ignored -> {
            throw failure;
        }, tracker);
        app.execute(fc -> assertSame(failure, assertThrows(IllegalStateException.class, () -> monitored.accept(batch))));
    }

    @Test
    void trackerMetricsPublished() {
        @Consumer(name = "custom-consumer")
        class Handler {
            @HandleEvent
            void handle(String ignored) {
            }
        }
        TestFixture.createAsync(new Handler()).whenEvent("test")
                .<ProcessBatchEvent>expectMetric(
                        e -> e.getConsumer().equals("custom-consumer") && e.getBatchSize() == 1)
                .expectMetrics(HandleMessageEvent.class);
    }

    @Test
    void blockHandlerMetrics() {
        @Consumer(name = "MetricsBlocked-consumer", handlerInterceptors = DisableMetrics.class)
        class Handler {
            @HandleEvent
            void handle(String ignored) {
            }
        }
        TestFixture.createAsync(new Handler()).whenEvent("test").expectNoMetricsLike(HandleMessageEvent.class);
    }

    @Test
    void blockBatchMetrics() {
        @Consumer(name = "MetricsBlocked-consumer", batchInterceptors = DisableMetrics.class)
        class Handler {
            @HandleEvent
            void handle(String ignored) {
            }
        }
        TestFixture.createAsync(new Handler()).whenEvent("test")
                .expectNoMetricsLike(HandleMessageEvent.class)
                .expectNoMetricsLike(ProcessBatchEvent.class);
    }

    @Test
    void blockDispatchMetrics() {
        @Consumer(name = "MetricsBlocked-consumer", dispatchInterceptors = DisableMetrics.class)
        class Handler {
            @HandleEvent
            void handle(String ignored) {
            }
        }
        TestFixture.createAsync(new Handler()).whenEvent("test")
                .expectNoMetricsLike(HandleMessageEvent.class)
                .expectNoMetricsLike(ProcessBatchEvent.class);
    }

}
