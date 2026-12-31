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
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Command;
import io.fluxzero.common.api.RetryAwareRequest;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.With;
import lombok.experimental.NonFinal;

import java.beans.ConstructorProperties;
import java.beans.Transient;
import java.util.List;

/**
 * Atomically commits the ordered state transitions produced by one model commit.
 * <p>
 * The request carries one persisted read boundary and the exact model IDs read while evaluating the commit. Each
 * {@link ModelCommitStep} contains its original event once, regardless of the number of targeted model streams.
 * Target transitions may also carry pre-serialized direct current-document mutations and snapshot candidates. The
 * runtime assigns their state-index fence, verifies snapshot boundaries, and completes them as part of the commit
 * workflow.
 */
@EqualsAndHashCode(callSuper = true)
@Value
@NonFinal
public class CommitModels extends Command implements RetryAwareRequest, Cloneable {

    /**
     * Durable idempotency key shared by every substep in this commit.
     */
    String commitId;

    /**
     * Namespace-wide persisted state boundary at which commit evaluation began.
     */
    long readStateIndex;

    /**
     * Exact, deduplicated model ID strings read while evaluating the commit.
     */
    List<String> readModelIds;

    /**
     * Original events/state transitions in evaluation order.
     */
    @NonFinal
    List<ModelCommitStep> substeps;

    /**
     * Protected value keys in event order, one list per substep when present. Empty on ordinary commits.
     * Each key belongs to the commit namespace and is linked to every target of that step.
     */
    @NonFinal
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    List<List<String>> protectedValueKeys = List.of();

    /** Sets the protected references of this commit before submission. */
    public void setProtectedValueKeys(List<List<String>> keys) {
        if (keys == null || keys.isEmpty()
            || substeps != null && keys.size() == substeps.size() && keys.stream().allMatch(List::isEmpty)) {
            protectedValueKeys = List.of();
        } else {
            protectedValueKeys = keys.stream().map(List::copyOf).toList();
        }
    }

    /**
     * Behavior when one of the commit-scoped model heads advanced after {@link #readStateIndex}.
     * A missing value is interpreted as {@link ModelConflictPolicy#ACCEPT}.
     */
    ModelConflictPolicy conflictPolicy;

    /**
     * Completion guarantee requested by the SDK.
     */
    Guarantee guarantee;

    /**
     * State index at which each entry of {@link #readModelIds} was observed to be current, parallel to that list.
     * Empty when every read was observed at {@link #readStateIndex}. A store that understands these values checks
     * each read Model against its own index; {@link #readStateIndex} is then never newer than any of them, so a
     * store that ignores this field rejects at least what a store that honors it rejects.
     */
    @NonFinal
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    List<Long> readModelStateIndices = List.of();

    /**
     * State index at which each entry of {@link #getReadRelationships()} was observed, parallel to that list. Empty
     * when every relationship read was observed at {@link #readStateIndex}.
     */
    @NonFinal
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    List<Long> readRelationshipStateIndices = List.of();

    /**
     * Whether this commit id may already have been stored. {@code false} is a proof supplied by the SDK for the first
     * transport attempt of a freshly handled source message; {@code true} requests a durable duplicate lookup.
     */
    @NonFinal
    volatile boolean possibleDuplicate;

    /**
     * Whether this commit replays an existing published event. Legacy migration wire types stage their documents;
     * {@link CommitModelsWithLiveMigrationDocuments} retains migration semantics with ordinary document storage.
     */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    boolean migration;

    public CommitModels(
            String commitId,
            long readStateIndex,
            List<String> readModelIds,
            List<ModelCommitStep> substeps,
            ModelConflictPolicy conflictPolicy,
            Guarantee guarantee,
            boolean possibleDuplicate) {
        this(commitId, readStateIndex, readModelIds, substeps, conflictPolicy,
             guarantee, possibleDuplicate, false);
    }

    @ConstructorProperties({
            "commitId", "readStateIndex", "readModelIds", "substeps",
            "conflictPolicy", "guarantee", "possibleDuplicate", "migration"})
    public CommitModels(
            String commitId,
            long readStateIndex,
            List<String> readModelIds,
            List<ModelCommitStep> substeps,
            ModelConflictPolicy conflictPolicy,
            Guarantee guarantee,
            boolean possibleDuplicate,
            boolean migration) {
        this.commitId = commitId;
        this.readStateIndex = readStateIndex;
        this.readModelIds = readModelIds;
        this.substeps = substeps;
        this.conflictPolicy = conflictPolicy;
        this.guarantee = guarantee;
        this.possibleDuplicate = possibleDuplicate;
        this.migration = migration;
    }

    CommitModels(
            long requestId,
            String commitId,
            long readStateIndex,
            List<String> readModelIds,
            List<ModelCommitStep> substeps,
            ModelConflictPolicy conflictPolicy,
            Guarantee guarantee,
            boolean possibleDuplicate,
            boolean migration) {
        super(requestId);
        this.commitId = commitId;
        this.readStateIndex = readStateIndex;
        this.readModelIds = readModelIds;
        this.substeps = substeps;
        this.conflictPolicy = conflictPolicy;
        this.guarantee = guarantee;
        this.possibleDuplicate = possibleDuplicate;
        this.migration = migration;
    }

    /** Whether materialization must preserve the legacy staging contract for this wire request. */
    /** Sets the state index at which each read Model was observed; see {@link #readModelStateIndices}. */
    public void setReadModelStateIndices(List<Long> stateIndices) {
        readModelStateIndices = stateIndices == null ? List.of() : List.copyOf(stateIndices);
    }

    /** Sets the state index of each relationship read; see {@link #readRelationshipStateIndices}. */
    public void setReadRelationshipStateIndices(List<Long> stateIndices) {
        readRelationshipStateIndices = stateIndices == null ? List.of() : List.copyOf(stateIndices);
    }

    /** Preserves read boundaries and explicit protected references on derived requests. */
    protected final void copyReadStateIndices(CommitModels source) {
        protectedValueKeys = source.protectedValueKeys;
        readModelStateIndices = source.readModelStateIndices;
        if (getReadRelationships().equals(source.getReadRelationships())) {
            readRelationshipStateIndices = source.readRelationshipStateIndices;
        }
    }

    /** Whether any target carries the state that its event gave the Model. */
    public boolean hasOutcomes() {
        for (ModelCommitStep substep : substeps) {
            for (ModelCommitTarget target : substep.getTargets()) {
                if (target.getOutcome() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns this commit for a store that does not support outcomes, as the same kind of request with the same request
     * ID. The store then keeps the events alone, as it does for older clients.
     */
    @SneakyThrows
    public CommitModels withoutOutcomes() {
        if (!hasOutcomes()) {
            return this;
        }
        CommitModels result = (CommitModels) clone();
        result.substeps = substeps.stream().map(substep -> substep.toBuilder().targets(
                substep.getTargets().stream().map(target -> target.getOutcome() == null ? target
                        : target.toBuilder().outcome(null).build()).toList()).build()).toList();
        return result;
    }

    /** State index at which the read Model at this position of {@link #readModelIds} was observed. */
    public long readModelStateIndex(int position) {
        return readModelStateIndices.isEmpty() ? readStateIndex : readModelStateIndices.get(position);
    }

    /**
     * State index at which this Model was observed: its own index when it is a read Model with one, otherwise
     * {@link #readStateIndex}.
     */
    public long readModelStateIndex(String modelId) {
        if (readModelStateIndices.isEmpty()) {
            return readStateIndex;
        }
        int position = readModelIds.indexOf(modelId);
        return position < 0 ? readStateIndex : readModelStateIndices.get(position);
    }

    /** State index at which the relationship read at this position of {@link #getReadRelationships()} was observed. */
    public long readRelationshipStateIndex(int position) {
        return readRelationshipStateIndices.isEmpty() ? readStateIndex : readRelationshipStateIndices.get(position);
    }

    /** The newest state index any read of this commit was observed at. */
    @Transient
    @com.fasterxml.jackson.annotation.JsonIgnore
    public long getNewestReadStateIndex() {
        long result = readStateIndex;
        for (long stateIndex : readModelStateIndices) {
            result = Math.max(result, stateIndex);
        }
        for (long stateIndex : readRelationshipStateIndices) {
            result = Math.max(result, stateIndex);
        }
        return result;
    }

    /** Whether any read of this commit carries its own state index. */
    public boolean hasReadStateIndices() {
        return !readModelStateIndices.isEmpty() || !readRelationshipStateIndices.isEmpty();
    }

    public boolean stagesMigrationDocuments() {
        return migration;
    }

    @Override
    public void markPossibleDuplicate() {
        possibleDuplicate = true;
    }

    /** Relationship selections read by the evaluation; ordinary commits carry no such dependencies. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<ModelRelationshipRead> getReadRelationships() {
        return List.of();
    }

    /** Alias lookup keys consumed by this evaluation, independently of exact Model-head reads. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getReadAliasIds() {
        return List.of();
    }

    /** Replaces scheduler effects while retaining explicit identity observations and all existing commit facets. */
    public CommitModels withDeadlineUpdates(List<ModelDeadlineUpdate> updates) {
        CommitModels result = new CommitModelsWithDeadlines(this, updates);
        if (this instanceof CommitModelsWithLiveMigrationDocuments) {
            return new CommitModelsWithLiveMigrationDocuments(result);
        }
        return getAliasObservations().isEmpty() ? result
                : new CommitModelsWithIdentityReads(result, getAliasObservations());
    }

    /** Scheduler effects included atomically with this commit. Empty on ordinary commits. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<ModelDeadlineUpdate> getDeadlineUpdates() {
        return List.of();
    }

    /** Explicit alias-owner observations; null owners record absence independently of primary IDs. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<ModelAliasObservation> getAliasObservations() {
        return List.of();
    }

    /** Whether a proposed replacement's original deadline has elapsed at commit acceptance. */
    public boolean hasExpiredReplacement(long cutoff) {
        return getDeadlineUpdates().stream().anyMatch(update -> update.schedule() != null
                && update.previousDeadline() != null && update.previousDeadline() <= cutoff);
    }

    /**
     * Routes retries of the same commit consistently without choosing one target model as its owner.
     */
    @Override
    public String routingKey() {
        return commitId;
    }

    /**
     * Returns the complete serialized event-message bytes carried once by this commit.
     */
    @Transient
    public long getBytes() {
        long result = 0L;
        for (ModelCommitStep substep : substeps) {
            long bytes = substep.getBytes();
            result = bytes > Long.MAX_VALUE - result ? Long.MAX_VALUE : result + bytes;
        }
        for (ModelDeadlineUpdate update : getDeadlineUpdates()) {
            if (update.schedule() != null) {
                long bytes = update.schedule().getMessage().getBytes();
                result = bytes > Long.MAX_VALUE - result ? Long.MAX_VALUE : result + bytes;
            }
        }
        return result;
    }

    /** Returns the sole target when this commit has one substep with one target, otherwise {@code null}. */
    @Transient
    public ModelCommitTarget singleTarget() {
        if (substeps == null || substeps.size() != 1) {
            return null;
        }
        List<ModelCommitTarget> targets = substeps.getFirst() == null
                ? null : substeps.getFirst().getTargets();
        return targets != null && targets.size() == 1 ? targets.getFirst() : null;
    }

    /**
     * Returns a payload-free representation for operational metrics.
     */
    @Override
    public Metric toMetric() {
        int targetCount = 0;
        int storedTargetCount = 0;
        int relationCount = 0;
        int directDocumentCount = 0;
        int snapshotCount = 0;
        int outcomeCount = 0;
        int publishedEventCount = 0;
        long eventBytes = 0L;
        long directDocumentBytes = 0L;
        long snapshotBytes = 0L;
        long outcomeBytes = 0L;
        ModelMetricSample targetModelIds = new ModelMetricSample();
        ModelMetricSample targetModelTypes = new ModelMetricSample();
        for (ModelCommitStep substep : substeps) {
            targetCount += substep.getTargets().size();
            storedTargetCount += substep.getStoredTargetCount();
            relationCount += substep.getRelationCount();
            publishedEventCount += substep.isPublishEvent() ? 1 : 0;
            eventBytes = addSaturated(
                    eventBytes, substep.getBytes());
            for (ModelCommitTarget target :
                    substep.getTargets()) {
                targetModelIds.add(target.getModelId());
                targetModelTypes.add(target.getModelType());
                if (target.getDocument() != null) {
                    directDocumentCount++;
                    directDocumentBytes = addSaturated(
                            directDocumentBytes,
                            target.getDocument()
                                    .getBytes());
                }
                if (target.getDocumentProjection() != null) {
                    directDocumentCount++;
                    directDocumentBytes = addSaturated(directDocumentBytes, target.getDocumentProjection().getBytes());
                }
                if (target.getSnapshot() != null) {
                    snapshotCount++;
                    snapshotBytes = addSaturated(
                            snapshotBytes,
                            target.getSnapshot()
                                    .getBytes());
                }
                if (target.getOutcome() != null) {
                    outcomeCount++;
                    outcomeBytes = addSaturated(outcomeBytes, target.getOutcome().getBytes());
                }
            }
        }
        return new Metric(
                readModelIds.size(), ModelMetricSample.of(readModelIds), substeps.size(), targetCount,
                targetModelIds.count(), targetModelIds.values(), targetModelTypes.values(), storedTargetCount,
                relationCount, directDocumentCount,
                snapshotCount, outcomeCount, publishedEventCount,
                eventBytes, directDocumentBytes,
                snapshotBytes, outcomeBytes,
                ModelConflictPolicy.resolve(conflictPolicy));
    }

    private static long addSaturated(
            long left, long right) {
        return right > Long.MAX_VALUE - left
                ? Long.MAX_VALUE : left + right;
    }

    /**
     * Payload-free model commit metrics.
     */
    @Value
    public static class Metric implements ModelIdentifierMetric {
        /** Number of Models whose state the commit read. */
        int readModelCount;
        /** Read Model identifiers, at most {@link ModelMetricSample#MAX_VALUES}. */
        @With(AccessLevel.PRIVATE)
        List<String> readModelIds;
        int substepCount;
        /** Number of targets over all substeps; a Model changed by several substeps is counted once per substep. */
        int targetCount;
        /** Number of distinct Models the commit changes. */
        int targetModelCount;
        /** Changed Model identifiers, at most {@link ModelMetricSample#MAX_VALUES}. */
        @With(AccessLevel.PRIVATE)
        List<String> targetModelIds;
        /** Distinct types of the changed Models, at most {@link ModelMetricSample#MAX_VALUES}. */
        List<String> targetModelTypes;
        int storedTargetCount;
        int relationCount;
        int directDocumentCount;
        int snapshotCount;
        /** Number of targets that keep the resulting state with their event. */
        int outcomeCount;
        int publishedEventCount;
        long eventBytes;
        long directDocumentBytes;
        long snapshotBytes;
        long outcomeBytes;
        ModelConflictPolicy conflictPolicy;

        @Override
        public Metric withoutModelIdentifiers() {
            return withReadModelIds(null).withTargetModelIds(null);
        }
    }
}
