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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.Namespaced;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.metrics.CompleteMessageEvent;
import io.fluxzero.sdk.tracking.metrics.ConsumerMetricsSummary;
import io.fluxzero.sdk.tracking.metrics.HandleMessageEvent;
import io.fluxzero.sdk.tracking.metrics.ProcessBatchEvent;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.MessageType.METRICS;

/**
 * Aggregates existing metrics-consumer observations locally. All other publications retain delegate semantics.
 * Snapshots are cumulative, bounded by consumer cardinality, and published on a timer rather than on receipt.
 * Explicit delivery guarantees are never acknowledged as though a local observation had been stored remotely.
 */
@Slf4j
public class AggregatingMetricsGateway extends AbstractNamespaced<MetricsGateway>
        implements MetricsGateway, AutoCloseable {
    public static final String ENABLED_PROPERTY = "fluxzero.metrics.consumerMonitoring.enabled";
    public static final String INTERVAL_PROPERTY = "fluxzero.metrics.consumerMonitoring.interval";
    public static final String STDOUT_PROPERTY = "fluxzero.metrics.consumerMonitoring.logToStdout";
    /** Bounds retained consumer/topic/namespace combinations per application. */
    static final int MAX_CONSUMERS = 256;

    @Delegate(excludes = {Publishing.class, Namespaced.class})
    private final MetricsGateway delegate;
    private final String namespace;
    private final State state;

    public AggregatingMetricsGateway(MetricsGateway delegate, Duration interval, boolean logToStdout, Clock clock) {
        this(delegate, null, new State(interval, logToStdout, clock));
    }

    private AggregatingMetricsGateway(MetricsGateway delegate, String namespace, State state) {
        this.delegate = delegate;
        this.namespace = namespace;
        this.state = state;
    }

    /** Resolves and validates the interval using the application's property source. */
    public static Duration interval(PropertySource properties) {
        String configured = properties.get(INTERVAL_PROPERTY);
        Duration interval = configured == null ? Duration.ofMinutes(1) : Duration.parse(configured);
        if (interval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException(INTERVAL_PROPERTY + " must be at least PT1S");
        }
        interval.toMillis(); // Reject values which cannot be represented by the scheduler.
        return interval;
    }

    @Override
    public CompletableFuture<Void> publish(Object payload, Metadata metadata, Guarantee guarantee) {
        if (guarantee == Guarantee.NONE && isConsumerObservation(payload)) {
            state.observe(payload, effectiveNamespace());
            return CompletableFuture.completedFuture(null);
        }
        return delegate.publish(payload, metadata, guarantee);
    }

    private static boolean isConsumerObservation(Object payload) {
        return switch (payload) {
            case ProcessBatchEvent e -> e.getMessageType() == METRICS;
            case HandleMessageEvent e -> e.getMessageType() == METRICS;
            case CompleteMessageEvent e -> e.getMessageType() == METRICS;
            case null, default -> false;
        };
    }

    private String effectiveNamespace() {
        if (namespace != null) {
            return namespace;
        }
        DeserializingMessage message = DeserializingMessage.getCurrent();
        return message == null ? Tracker.current().map(t -> t.getConfiguration().getNamespace()).orElse(null)
                : ClientUtils.getConsumerNamespace(message);
    }

    @Override
    protected MetricsGateway createForNamespace(String namespace) {
        return new AggregatingMetricsGateway(delegate.forNamespace(namespace), namespace, state);
    }

    /** Starts one periodic collector for this application, including all namespaced views. */
    public void start(Fluxzero fluxzero) {
        if (state.started.compareAndSet(false, true)) {
            fluxzero.beforeShutdown(this::close);
            schedule(fluxzero);
        }
    }

    private void schedule(Fluxzero fluxzero) {
        synchronized (state) {
            if (!state.closed) {
                state.scheduled = fluxzero.taskScheduler().schedule(state.interval, () -> {
                    try {
                        publishSnapshot(fluxzero);
                    } catch (Exception e) {
                        log.warn("Failed to collect metrics-consumer summary", e);
                    } finally {
                        schedule(fluxzero);
                    }
                });
            }
        }
    }

    // Package-visible for deterministic tests; publication work never runs on a consumer or timer thread.
    void publishSnapshot(Fluxzero fluxzero) {
        List<ConsumerMetricsSummary> snapshots = state.snapshots();
        if (state.logToStdout) {
            snapshots.forEach(s -> System.out.println(JsonUtils.asJson(s)));
        }
        synchronized (state) {
            if (state.closed || snapshots.isEmpty() || !state.publishing.compareAndSet(false, true)) {
                return;
            }
            state.worker.execute(() -> fluxzero.execute(fz -> {
                try {
                    List<CompletableFuture<Void>> publications = new ArrayList<>();
                    for (ConsumerMetricsSummary snapshot : snapshots) {
                        try {
                            MetricsGateway target = snapshot.namespace() == null ? delegate
                                    : delegate.forNamespace(snapshot.namespace());
                            publications.add(target.publish(snapshot, Metadata.empty(), Guarantee.SENT));
                        } catch (Exception e) {
                            publications.add(CompletableFuture.failedFuture(e));
                        }
                    }
                    CompletableFuture.allOf(publications.toArray(CompletableFuture[]::new))
                            .whenComplete((ignored, error) -> {
                                if (error != null) {
                                    log.warn("Failed to publish metrics-consumer summary", error);
                                }
                                state.publishing.set(false);
                            });
                } catch (Exception e) {
                    state.publishing.set(false);
                    log.warn("Failed to publish metrics-consumer summary", e);
                }
            }));
        }
    }

    @Override
    public void close() {
        synchronized (state) {
            if (!state.closed) {
                state.closed = true;
                state.scheduled.cancel();
                state.worker.shutdownNow();
                state.consumers.clear();
            }
        }
    }

    private interface Publishing {
        void publish(Object payload);
        void publish(Object payload, Metadata metadata);
        CompletableFuture<Void> publish(Object payload, Metadata metadata, Guarantee guarantee);
    }

    private record Key(String namespace, String consumer, String topic) { }

    private static class State {
        final Duration interval;
        final boolean logToStdout;
        final Clock clock;
        final Instant startedAt;
        final Map<Key, Measurements> consumers = new LinkedHashMap<>();
        final AtomicBoolean started = new AtomicBoolean(), publishing = new AtomicBoolean();
        final ExecutorService worker = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("metrics-consumer-summary").factory());
        Registration scheduled = () -> { };
        boolean closed;
        long droppedObservations;

        State(Duration interval, boolean logToStdout, Clock clock) {
            if (interval.compareTo(Duration.ofSeconds(1)) < 0) {
                throw new IllegalArgumentException("Summary interval must be at least one second");
            }
            this.interval = interval;
            this.logToStdout = logToStdout;
            this.clock = clock;
            startedAt = clock.instant();
        }

        synchronized boolean observe(Object payload, String namespace) {
            Key key;
            switch (payload) {
                case ProcessBatchEvent e when e.getMessageType() == METRICS ->
                        key = new Key(namespace, e.getConsumer(), e.getTopic());
                case HandleMessageEvent e when e.getMessageType() == METRICS ->
                        key = new Key(namespace, e.getConsumer(), e.getTopic());
                case CompleteMessageEvent e when e.getMessageType() == METRICS ->
                        key = new Key(namespace, e.getConsumer(), e.getTopic());
                default -> { return false; }
            }
            if (closed) {
                return true;
            }
            Measurements m = consumers.get(key);
            if (m == null) {
                if (consumers.size() >= MAX_CONSUMERS) {
                    droppedObservations++;
                    return true;
                }
                consumers.put(key, m = new Measurements());
            }
            m.lastObservation = clock.instant();
            switch (payload) {
                case ProcessBatchEvent e -> {
                    m.batches++; m.messages += e.getBatchSize();
                    m.batchNanos += e.getNanosecondDuration();
                    m.maxBatchNanos = Math.max(m.maxBatchNanos, e.getNanosecondDuration());
                }
                case HandleMessageEvent e -> {
                    m.handled++; m.handlerNanos += e.getNanosecondDuration();
                    m.maxHandlerNanos = Math.max(m.maxHandlerNanos, e.getNanosecondDuration());
                    if (e.isExceptionalResult()) m.handlerFailures++;
                    if (!e.isCompleted()) m.asyncStarted++;
                }
                case CompleteMessageEvent e -> {
                    m.asyncCompleted++; m.asyncNanos += e.getNanosecondDuration();
                    m.maxAsyncNanos = Math.max(m.maxAsyncNanos, e.getNanosecondDuration());
                    if (e.isExceptionalResult()) m.asyncFailures++;
                }
                default -> throw new IllegalStateException("Unrecognized observation");
            }
            return true;
        }

        synchronized List<ConsumerMetricsSummary> snapshots() {
            Instant now = clock.instant();
            return consumers.entrySet().stream().map(entry -> {
                Key k = entry.getKey(); Measurements m = entry.getValue();
                return new ConsumerMetricsSummary(k.namespace, k.consumer, k.topic, startedAt, now,
                        m.lastObservation, m.batches, m.messages, m.batchNanos, m.maxBatchNanos,
                        m.handled, m.handlerFailures, m.handlerNanos, m.maxHandlerNanos,
                        m.asyncStarted, m.asyncCompleted, m.asyncFailures, m.asyncNanos, m.maxAsyncNanos,
                        droppedObservations);
            }).toList();
        }
    }

    private static class Measurements {
        Instant lastObservation;
        long batches, messages, batchNanos, maxBatchNanos;
        long handled, handlerFailures, handlerNanos, maxHandlerNanos;
        long asyncStarted, asyncCompleted, asyncFailures, asyncNanos, maxAsyncNanos;
    }
}
