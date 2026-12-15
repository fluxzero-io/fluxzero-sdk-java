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

import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.Tracker;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.Consumer;

import static io.fluxzero.sdk.publishing.internal.AutomaticMetrics.forMonitor;

@Slf4j
public class TrackerMonitor implements BatchInterceptor {
    @Override
    public Consumer<MessageBatch> intercept(Consumer<MessageBatch> consumer, Tracker tracker) {
        return batch -> {
            if (batch.isEmpty()) {
                consumer.accept(batch);
                return;
            }
            Instant start = Instant.now();
            consumer.accept(batch);
            long nsDuration = start.until(Instant.now(), ChronoUnit.NANOS);
            Fluxzero.getOptionally().ifPresent(fc -> forMonitor(fc).publish(new ProcessBatchEvent(
                    tracker.getName(), tracker.getTrackerId(), tracker.getMessageType(), tracker.getTopic(),
                    batch.getSegment(), batch.getLastIndex(), batch.getSize(), nsDuration)));
        };
    }

    @Override
    public io.fluxzero.common.api.tracking.ConsumerFilter describeConsumerFilter(
            io.fluxzero.common.api.tracking.ConsumerFilter downstream) {
        return getClass() == TrackerMonitor.class ? downstream
                : io.fluxzero.common.api.tracking.ConsumerFilter.unrestricted();
    }
}
