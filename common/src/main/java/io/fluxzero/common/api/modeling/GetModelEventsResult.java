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

import io.fluxzero.common.api.AbstractRequestResult;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.util.List;
import java.util.Objects;

/**
 * Model heads and stream memberships observed at one pinned {@link #stateIndex}.
 * <p>
 * Event payloads are deduplicated by state index. Memberships reference that identity so loading several target
 * streams affected by the same original event does not multiply event-message bytes on the wire.
 */
@Value
public class GetModelEventsResult extends AbstractRequestResult {

    long requestId;
    long stateIndex;
    /**
     * Whether the requested boundary was resolved exactly. This is {@code false} only when an event boundary that
     * explicitly permits fallback had no Model mapping and therefore resolved to current state.
     */
    boolean exactBoundary;
    List<ModelEventPayload> payloads;
    List<ModelEventStream> streams;
    /**
     * Model state index for every selected message in {@link #payloadBlocks}.
     */
    long[] payloadStateIndices;
    /**
     * Persisted global-event blocks transported without Runtime-side message decoding or re-encoding.
     */
    List<ModelEventPayloadBlock> payloadBlocks;
    /**
     * Selected global event indices in {@link #payloadBlocks}, aligned with {@link #payloadStateIndices}.
     */
    long[] payloadEventIndices;
    /**
     * Packed independent-model memberships. Version 7 represents substep zero; negotiated version 8 carries logical
     * memberships with exact substeps. The SDK expands only entries selected by this response's payloads and the
     * original stream requests. Version 8 must only be sent to peers that explicitly advertise support.
     */
    List<ModelEventDataBlock> membershipBlocks;
    long timestamp = System.currentTimeMillis();

    public GetModelEventsResult(
            long requestId,
            long stateIndex,
            List<ModelEventPayload> payloads,
            List<ModelEventStream> streams) {
        this(requestId, stateIndex, true, payloads, streams);
    }

    public GetModelEventsResult(
            long requestId,
            long stateIndex,
            boolean exactBoundary,
            List<ModelEventPayload> payloads,
            List<ModelEventStream> streams) {
        this(
                requestId, stateIndex, exactBoundary, payloads, streams,
                new long[0], List.of(), new long[0], List.of());
    }

    @ConstructorProperties({
            "requestId", "stateIndex", "exactBoundary", "payloads", "streams",
            "payloadStateIndices", "payloadBlocks", "payloadEventIndices", "membershipBlocks"})
    public GetModelEventsResult(
            long requestId,
            long stateIndex,
            boolean exactBoundary,
            List<ModelEventPayload> payloads,
            List<ModelEventStream> streams,
            long[] payloadStateIndices,
            List<ModelEventPayloadBlock> payloadBlocks,
            long[] payloadEventIndices,
            List<ModelEventDataBlock> membershipBlocks) {
        Objects.requireNonNull(payloadStateIndices, "payloadStateIndices");
        Objects.requireNonNull(payloadEventIndices, "payloadEventIndices");
        if (payloadStateIndices.length != payloadEventIndices.length) {
            throw new IllegalArgumentException(
                    "Payload state and event index mappings must have equal length");
        }
        Objects.requireNonNull(payloadBlocks, "payloadBlocks");
        if (payloadBlocks.isEmpty() != (payloadStateIndices.length == 0)) {
            throw new IllegalArgumentException(
                    "Payload blocks and their selected index mappings must be present together");
        }
        this.requestId = requestId;
        this.stateIndex = stateIndex;
        this.exactBoundary = exactBoundary;
        this.payloads = Objects.requireNonNull(payloads, "payloads");
        this.streams = Objects.requireNonNull(streams, "streams");
        this.payloadStateIndices = payloadStateIndices;
        this.payloadBlocks = payloadBlocks;
        this.payloadEventIndices = payloadEventIndices;
        this.membershipBlocks = Objects.requireNonNull(membershipBlocks, "membershipBlocks");
    }

    /** Attach current materialization evidence only to the same canonical revision selected by this read. */
    public GetModelEventsResult withDocumentVersions(java.util.Map<String, ModelHeadState> materialized) {
        if (materialized.isEmpty()) { return this; }
        var attested = streams.stream().map(stream -> {
            var selected = stream.getHead();
            var actual = selected == null ? null : materialized.get(selected.getModelId());
            return actual != null && actual.getDocumentVersion() != null && actual.equals(selected)
                    ? new ModelEventStream(stream.getModelId(), actual, stream.getMemberships()) : stream;
        }).toList();
        return copy(exactBoundary, attested);
    }

    /** Whether any returned membership carries the state that its event gave the Model. */
    public boolean hasOutcomes() {
        for (ModelEventStream stream : streams) {
            for (ModelEventMembership membership : stream.getMemberships()) {
                if (membership.getOutcome() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns this result for a client that does not support outcomes and applies the stored events instead. */
    public GetModelEventsResult withoutOutcomes() {
        return hasOutcomes() ? copy(exactBoundary, streams.stream().map(stream -> new ModelEventStream(
                stream.getModelId(), stream.getHead(), stream.getMemberships().stream()
                .map(membership -> membership.getOutcome() == null ? membership : new ModelEventMembership(
                        membership.getSequenceNumber(), membership.getStateIndex(), membership.getReadStateIndex(),
                        membership.getCommitId(), membership.getSubstep(), null)).toList())).toList()) : this;
    }

    /** Returns this result with explicit evidence whether the original selector resolved exactly. */
    public GetModelEventsResult withExactBoundary(boolean exactBoundary) {
        if (this.exactBoundary == exactBoundary) {
            return this;
        }
        return copy(exactBoundary, streams);
    }

    private GetModelEventsResult copy(boolean exactBoundary, List<ModelEventStream> streams) {
        GetModelEventsResult result = new GetModelEventsResult(
                requestId, stateIndex, exactBoundary, payloads, streams,
                payloadStateIndices, payloadBlocks, payloadEventIndices, membershipBlocks);
        result.setRequestReceivedTimestamp(getRequestReceivedTimestamp());
        result.setResponseQueuedTimestamp(getResponseQueuedTimestamp());
        result.setResponseSendStartTimestamp(getResponseSendStartTimestamp());
        return result;
    }

    @Override
    public Metric toMetric() {
        int membershipCount = 0;
        long bytes = 0L;
        ModelMetricSample modelTypes = new ModelMetricSample();
        for (ModelEventStream stream : streams) {
            membershipCount += stream.getMemberships().size();
            for (ModelEventMembership membership : stream.getMemberships()) {
                if (membership.getOutcome() != null) {
                    long outcomeBytes = membership.getOutcome().getBytes();
                    bytes = outcomeBytes > Long.MAX_VALUE - bytes ? Long.MAX_VALUE : bytes + outcomeBytes;
                }
            }
            if (stream.getHead() != null) {
                modelTypes.add(stream.getHead().getModelType());
            }
        }
        for (ModelEventPayload payload : payloads) {
            long eventBytes = payload.getEvent().getBytes();
            bytes = eventBytes > Long.MAX_VALUE - bytes ? Long.MAX_VALUE : bytes + eventBytes;
        }
        for (ModelEventPayloadBlock block : payloadBlocks) {
            bytes = block.getData().length > Long.MAX_VALUE - bytes
                    ? Long.MAX_VALUE : bytes + block.getData().length;
        }
        for (ModelEventDataBlock block : membershipBlocks) {
            bytes = block.length() > Long.MAX_VALUE - bytes
                    ? Long.MAX_VALUE : bytes + block.length();
        }
        return new Metric(
                streams.size(), modelTypes.count(), modelTypes.values(),
                payloads.size() + payloadStateIndices.length,
                membershipCount, bytes, stateIndex, timestamp);
    }

    /** Payload-free measurements of one Model event read result. */
    @Value
    public static class Metric {
        /** Number of returned Model streams. */
        int streamCount;
        /** Number of distinct Model types among the returned heads. */
        int modelTypeCount;
        /** Distinct Model types among the returned heads, at most {@link ModelMetricSample#MAX_VALUES}. */
        List<String> modelTypes;
        int payloadCount;
        int membershipCount;
        long bytes;
        long stateIndex;
        long timestamp;
    }
}
