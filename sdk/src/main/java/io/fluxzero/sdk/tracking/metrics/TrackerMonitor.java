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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.Tracker;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static io.fluxzero.sdk.common.ClientUtils.ignoreMarker;
import static io.fluxzero.sdk.publishing.internal.AutomaticMetrics.forMonitor;

@Slf4j(topic = "io.fluxzero.diagnostics.metrics")
public class TrackerMonitor implements BatchInterceptor {
    private static final long WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - WARNING_INTERVAL_NANOS);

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
            Fluxzero.getOptionally().ifPresent(fc -> publish(fc, new ProcessBatchEvent(
                    tracker.getName(), tracker.getTrackerId(), tracker.getMessageType(), tracker.getTopic(),
                    batch.getSegment(), batch.getLastIndex(), batch.getSize(), nsDuration)));
        };
    }

    private void publish(Fluxzero fluxzero, ProcessBatchEvent event) {
        try {
            var gateway = forMonitor(fluxzero);
            if (!(gateway instanceof AutomaticMetrics)) {
                // A custom gateway may override the single-argument overload.
                gateway.publish(event);
                return;
            }
            var publication = gateway.publish(event, Metadata.empty(), Guarantee.NONE);
            if (!publication.isDone() || publication.isCompletedExceptionally()) {
                // A pending append must not retain the batch or its tracker.
                String consumer = event.getConsumer();
                publication.exceptionally(failure -> {
                    reportFailure(consumer, failure);
                    return null;
                });
            }
        } catch (Exception e) {
            reportFailure(event.getConsumer(), e);
        }
    }

    private void reportFailure(String consumer, Throwable failure) {
        long previous = lastWarning.get();
        long now = System.nanoTime();
        if (now - previous >= WARNING_INTERVAL_NANOS && lastWarning.compareAndSet(previous, now)) {
            log.warn(ignoreMarker, "Failed to publish batch metrics for consumer {}. Tracking continues", consumer, failure);
        }
    }

    @Override
    public ConsumerFilter describeConsumerFilter(ConsumerFilter downstream) {
        return getClass() == TrackerMonitor.class ? downstream : ConsumerFilter.unrestricted();
    }
}
