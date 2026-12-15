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

import java.time.Instant;

/**
 * Cumulative observations of one METRICS consumer in one SDK application instance.
 * Counts and duration sums cover {@code startedAt} through {@code timestamp}; subtract successive snapshots for rates.
 * Batch messages count the delivered batch, not successful handler invocations or persisted checkpoints.
 * Handler observations and asynchronous completions are separate populations and must not be added as message counts.
 * No payloads, incoming metadata, or unbounded handler/tracker labels are retained.
 * {@code droppedObservations} is application-wide: observations excluded by the bounded consumer cardinality limit.
 * Absence of new observations is not proof of a stalled consumer; empty reads and in-flight work emit no observations.
 */
public record ConsumerMetricsSummary(
        String namespace, String consumer, String topic, Instant startedAt, Instant timestamp, Instant lastObservation,
        long batches, long batchMessages, long batchDurationNanos, long maxBatchDurationNanos,
        long handlerInvocations, long handlerFailures, long handlerDurationNanos, long maxHandlerDurationNanos,
        long asyncStarted, long asyncCompleted, long asyncFailures, long asyncDurationNanos, long maxAsyncDurationNanos,
        long droppedObservations) { }
