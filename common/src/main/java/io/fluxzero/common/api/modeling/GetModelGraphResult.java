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
import io.fluxzero.common.api.AbstractRequestResult;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.util.List;

/**
 * Temporal graph edges and one model-event page observed at the same pinned state boundary.
 */
@Value
public class GetModelGraphResult extends AbstractRequestResult {
    long requestId;
    List<ModelGraphEdge> edges;

    GetModelEventsResult events;

    /**
     * The {@link GetModelGraph#sinceStateIndex requested start} of the relationship period that {@link #edges}
     * cover through the state boundary, or {@code null} when they are the relationships at the boundary only.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    Long sinceStateIndex;
    long timestamp = System.currentTimeMillis();

    /** Creates the result of a traversal at one state boundary. */
    public GetModelGraphResult(
            long requestId,
            List<ModelGraphEdge> edges,
            GetModelEventsResult events) {
        this(requestId, edges, events, null);
    }

    @ConstructorProperties({"requestId", "edges", "events", "sinceStateIndex"})
    public GetModelGraphResult(
            long requestId,
            List<ModelGraphEdge> edges,
            GetModelEventsResult events,
            Long sinceStateIndex) {
        this.requestId = requestId;
        this.edges = edges;
        this.events = events;
        this.sinceStateIndex = sinceStateIndex;
    }

    /** Replaces the page, for example with its expanded form, and keeps everything else, including the measured times. */
    public GetModelGraphResult withEvents(GetModelEventsResult events) {
        GetModelGraphResult result = new GetModelGraphResult(requestId, edges, events, sinceStateIndex);
        result.setRequestReceivedTimestamp(getRequestReceivedTimestamp());
        result.setResponseQueuedTimestamp(getResponseQueuedTimestamp());
        result.setResponseSendStartTimestamp(getResponseSendStartTimestamp());
        return result;
    }

    @Override
    public Metric toMetric() {
        return new Metric(edges.size(), events.toMetric(), timestamp);
    }

    @Value
    public static class Metric {
        int edgeCount;
        GetModelEventsResult.Metric events;
        long timestamp;
    }
}
