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
import lombok.AccessLevel;
import lombok.Value;
import lombok.With;

import java.beans.ConstructorProperties;
import java.beans.Transient;
import java.util.List;

/**
 * Result of an accepted, rebase-requested, deadline-reevaluation-requested, or conflict-rejected
 * {@link CommitModels}.
 * <p>
 * Accepted results are durable and include completion of direct document and snapshot materialization. A duplicate
 * accepted {@code commitId} returns the same logical result with the new request ID used for response correlation.
 * Rebase, deadline reevaluation and conflict results are not retained under the idempotency key.
 */
@Value
public class CommitModelsResult extends AbstractRequestResult {

    /**
     * Request ID used to correlate this response.
     */
    long requestId;

    /**
     * Durable commit idempotency key.
     */
    String commitId;

    /**
     * Durable updates in request substep order.
     */
    List<ModelUpdate> updates;

    /**
     * Current positions for model identities involved in a rejected commit. Empty for an accepted commit.
     */
    List<ModelCommitConflict> conflicts;

    /**
     * Whether the runtime permits an SDK retry. For strict conflict results
     * this means the scoped relationships were unchanged; a default-policy
     * apply-only rebase is always retryable at
     * {@link #rebaseStateIndex}. Deadline-only reevaluation is also retryable, at the original Model read boundary.
     */
    boolean retryAllowed;

    /**
     * Whether an accepted response represents an already committed commit ID rather than a new commit.
     */
    boolean duplicate;

    /**
     * New pinned boundary requested for an internal apply-only rebase, or {@code null} when no rebase is required.
     */
    Long rebaseStateIndex;

    /**
     * Timestamp at which this result object was created.
     */
    long timestamp = System.currentTimeMillis();

    /**
     * Runtime cutoff in epoch milliseconds when deadline effects must be recalculated at the same Model read
     * boundary. Nothing was committed. This is independent of the application's conflict policy and retry budget.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    Long deadlineReevaluationTime;

    /**
     * Creates a model commit result, normalizing omitted compatibility fields to empty collections.
     */
    @ConstructorProperties({
            "requestId", "commitId", "updates", "conflicts", "retryAllowed",
            "duplicate", "rebaseStateIndex", "deadlineReevaluationTime"})
    public CommitModelsResult(
            long requestId,
            String commitId,
            List<ModelUpdate> updates,
            List<ModelCommitConflict> conflicts,
            boolean retryAllowed,
            boolean duplicate,
            Long rebaseStateIndex,
            Long deadlineReevaluationTime) {
        this.requestId = requestId;
        this.commitId = commitId;
        this.updates = updates == null ? List.of() : List.copyOf(updates);
        this.conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        this.retryAllowed = retryAllowed;
        this.duplicate = duplicate;
        this.rebaseStateIndex = rebaseStateIndex;
        this.deadlineReevaluationTime = deadlineReevaluationTime;
    }

    /**
     * Creates an accepted commit result.
     */
    public static CommitModelsResult accepted(
            long requestId, String commitId, List<ModelUpdate> updates) {
        return new CommitModelsResult(
                requestId, commitId, updates, List.of(), false,
                false, null, null);
    }

    /** Creates the common one-substep, one-target accepted result. */
    public static CommitModelsResult acceptedSingleTarget(
            long requestId,
            String commitId,
            long stateIndex,
            Long eventIndex,
            String modelId,
            long sequenceNumber,
            boolean historyComplete) {
        return accepted(
                requestId,
                commitId,
                List.of(new ModelUpdate(
                        ModelUpdateKind.COMMIT,
                        commitId,
                        0,
                        stateIndex,
                        eventIndex,
                        List.of(new ModelCommitTargetResult(
                                modelId, sequenceNumber, historyComplete)))));
    }

    /**
     * Creates a rejected conflict result. Rejected results are not retained under the commit idempotency key.
     */
    public static CommitModelsResult conflict(
            long requestId,
            String commitId,
            List<ModelCommitConflict> conflicts,
            boolean retryAllowed) {
        return new CommitModelsResult(
                requestId, commitId, List.of(), conflicts, retryAllowed,
                false, null, null);
    }

    /** Rejects only the time-sensitive deadline plan; no idempotency receipt is retained. */
    public static CommitModelsResult reevaluateDeadlines(long requestId, String commitId, long cutoff) {
        return new CommitModelsResult(requestId, commitId, List.of(), List.of(), true, false, null, cutoff);
    }

    /**
     * Returns whether the runtime committed the commit.
     */
    @Transient
    public boolean isAccepted() {
        return conflicts.isEmpty() && !isRebaseRequired() && deadlineReevaluationTime == null;
    }

    /**
     * Returns whether the runtime requests an internal apply-only rebase without rejecting the original event.
     */
    @Transient
    public boolean isRebaseRequired() {
        return rebaseStateIndex != null;
    }

    /**
     * Copies this logical result with another transport request ID.
     */
    public CommitModelsResult forRequest(long requestId) {
        return new CommitModelsResult(
                requestId, commitId, updates, conflicts, retryAllowed,
                duplicate, rebaseStateIndex, deadlineReevaluationTime);
    }

    /**
     * Copies this accepted result for an idempotent duplicate request.
     */
    public CommitModelsResult asDuplicateForRequest(long requestId) {
        return new CommitModelsResult(
                requestId, commitId, updates, conflicts, retryAllowed,
                true, rebaseStateIndex, deadlineReevaluationTime);
    }

    /** Returns whether this result contains exactly one committed target position. */
    @Transient
    public boolean hasSingleTargetResult() {
        return updates.size() == 1
                && updates.getFirst().getTargets().size() == 1;
    }

    /**
     * Requests an internal apply-only rebase at the supplied current boundary.
     */
    public static CommitModelsResult rebase(
            long requestId,
            String commitId,
            List<ModelCommitConflict> changedModels,
            long rebaseStateIndex) {
        return new CommitModelsResult(
                requestId, commitId, List.of(), changedModels, true,
                false, rebaseStateIndex, null);
    }

    /**
     * Returns a payload-free metric representation.
     */
    @Override
    public Metric toMetric() {
        int targetCount = 0;
        for (ModelUpdate update : updates) {
            targetCount += update.getTargets().size();
        }
        ModelMetricSample conflictModelIds = new ModelMetricSample();
        for (ModelCommitConflict conflict : conflicts) {
            conflictModelIds.add(conflict.getModelId());
        }
        return new Metric(
                updates.size(), targetCount, conflicts.size(), conflictModelIds.values(), retryAllowed,
                duplicate, isRebaseRequired(), timestamp);
    }

    /**
     * Payload-free commit-result metrics.
     */
    @Value
    public static class Metric implements ModelIdentifierMetric {
        int substepCount;
        int targetCount;
        int conflictCount;
        /** Identifiers of the Models whose read state was stale, at most {@link ModelMetricSample#MAX_VALUES}. */
        @With(AccessLevel.PRIVATE)
        List<String> conflictModelIds;
        boolean retryAllowed;
        boolean duplicate;
        boolean rebaseRequired;
        long timestamp;

        @Override
        public Metric withoutModelIdentifiers() {
            return withConflictModelIds(null);
        }
    }

}
