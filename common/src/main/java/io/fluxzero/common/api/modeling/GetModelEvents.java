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

package io.fluxzero.common.api.modeling;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.api.Request;
import lombok.AccessLevel;
import lombok.Value;
import lombok.With;
import lombok.experimental.NonFinal;

import java.beans.ConstructorProperties;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Batch-loads independent model stream memberships at one namespace-wide state boundary.
 * <p>
 * A current {@link #boundary} pins the committed boundary atomically with the model-head read. State, commit and event
 * selectors perform the corresponding as-of load. A stream request with
 * {@code maxSize == 0} requests only its head. Retained historical head metadata can be read even when the
 * corresponding event history is incomplete; requesting event membership still requires that history.
 * Older Runtimes may reject these historical head-only reads; this does not prevent existing current reads or writes.
 * {@link #maxBytes} bounds the total deduplicated complete event messages selected by the runtime. The oldest single
 * event message is always allowed through to guarantee progress, even when it exceeds that bound.
 */
@Value
@NonFinal
public class GetModelEvents extends Request {

    /**
     * Requested model streams in deterministic response order.
     */
    List<ModelEventStreamRequest> requests;

    /** Current, state, commit or event selector shared by every Model read. */
    ModelReadBoundary boundary;

    /**
     * Maximum total bytes of unique complete serialized event messages. Zero disables the byte limit.
     * <p>
     * Outcomes of the selected events count as well; other membership and head metadata does not. A response may exceed
     * this value by one event message when the oldest selected event is larger than the limit.
     */
    long maxBytes;

    /** Optional type filter for streams which requested a materialized document version. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Set<String> documentVersionTypes;

    public GetModelEvents(
            List<ModelEventStreamRequest> requests,
            ModelReadBoundary boundary,
            long maxBytes) {
        this(requests, boundary, maxBytes, Set.of());
    }

    @ConstructorProperties({"requests", "boundary", "maxBytes", "documentVersionTypes"})
    public GetModelEvents(List<ModelEventStreamRequest> requests, ModelReadBoundary boundary, long maxBytes,
                          Set<String> documentVersionTypes) {
        this.documentVersionTypes = documentVersionTypes == null ? Set.of() : Set.copyOf(documentVersionTypes);
        this.requests = requests;
        this.boundary = Objects.requireNonNull(boundary, "boundary").forRequest();
        this.maxBytes = maxBytes;
    }

    GetModelEvents(
            long requestId,
            List<ModelEventStreamRequest> requests,
            ModelReadBoundary boundary,
            long maxBytes) {
        super(requestId);
        this.documentVersionTypes = Set.of();
        this.requests = requests;
        this.boundary = Objects.requireNonNull(boundary, "boundary").forRequest();
        this.maxBytes = maxBytes;
    }

    /** Whether the type qualifies for an individual stream's requested document version. */
    public boolean includesDocumentVersionFor(String modelType) {
        return documentVersionTypes.isEmpty() || documentVersionTypes.contains(modelType);
    }

    @Override
    public Metric toMetric() {
        int headOnlyCount = 0;
        long maximumEventCount = 0L;
        ModelMetricSample modelIds = new ModelMetricSample();
        for (ModelEventStreamRequest request : requests) {
            if (modelIds.count() < ModelMetricSample.MAX_VALUES) {
                modelIds.add(request.getModelId());
            }
            if (request.getMaxSize() == 0) {
                headOnlyCount++;
            } else {
                maximumEventCount += request.getMaxSize();
            }
        }
        return new Metric(
                requests.size(), modelIds.values(), headOnlyCount, maximumEventCount,
                boundary, maxBytes);
    }

    /** Payload-free measurements of one Model event read. */
    @Value
    public static class Metric implements ModelIdentifierMetric {
        /** Number of requested Model streams. */
        int streamCount;
        /** Requested Model identifiers, at most {@link ModelMetricSample#MAX_VALUES}. */
        @With(AccessLevel.PRIVATE)
        List<String> modelIds;
        int headOnlyCount;
        long maximumEventCount;
        ModelReadBoundary boundary;
        long maxBytes;

        @Override
        public Metric withoutModelIdentifiers() {
            return withModelIds(null);
        }
    }
}
