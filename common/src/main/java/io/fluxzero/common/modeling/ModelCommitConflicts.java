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

package io.fluxzero.common.modeling;

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * Owns generic model-commit conflict detection and conflict-policy outcomes. Stores supply their current heads,
 * optional relationship positions and the identities whose operation depends on a current relationship closure;
 * storage-specific loading remains the store's responsibility.
 */
public final class ModelCommitConflicts {

    /**
     * Detects stale read-state and expected-sequence conflicts in stable request order. A read Model that carries its
     * own state index is compared with that index instead of the commit's read boundary.
     *
     * <p>No collection is allocated when the commit has no conflicts, and each model occurs at most once.</p>
     */
    public static <H> List<ModelCommitConflict> detect(
            CommitModels commit,
            Map<String, ? extends H> heads,
            ToLongFunction<? super H> sequenceNumber,
            ToLongFunction<? super H> stateIndex,
            Map<String, Long> relationStateIndices) {
        return detect(
                commit, heads, sequenceNumber, stateIndex,
                relationStateIndices, List.of());
    }

    /**
     * Detects ordinary model conflicts plus relationship-only changes for identities whose evaluated operation
     * depended on their relationship closure, such as cascade-deletion roots.
     */
    public static <H> List<ModelCommitConflict> detect(
            CommitModels commit,
            Map<String, ? extends H> heads,
            ToLongFunction<? super H> sequenceNumber,
            ToLongFunction<? super H> stateIndex,
            Map<String, Long> relationStateIndices,
            Iterable<String> relationshipSensitiveModelIds) {
        List<ModelCommitConflict> conflicts = null;
        for (int modelIndex = 0; modelIndex < commit.getReadModelIds().size(); modelIndex++) {
            String modelId = commit.getReadModelIds().get(modelIndex);
            H head = heads.get(modelId);
            long currentStateIndex = head == null ? -1L : stateIndex.applyAsLong(head);
            if (currentStateIndex > commit.readModelStateIndex(modelIndex)
                && !contains(conflicts, modelId)) {
                if (conflicts == null) {
                    conflicts = new ArrayList<>();
                }
                conflicts.add(new ModelCommitConflict(
                        modelId, currentStateIndex,
                        relationStateIndices.getOrDefault(modelId, -1L)));
            }
        }
        for (int stepIndex = 0; stepIndex < commit.getSubsteps().size(); stepIndex++) {
            ModelCommitStep substep = commit.getSubsteps().get(stepIndex);
            for (int targetIndex = 0; targetIndex < substep.getTargets().size(); targetIndex++) {
                ModelCommitTarget target = substep.getTargets().get(targetIndex);
                Long expectedSequence = target.getExpectedSequenceNumber();
                if (expectedSequence == null || contains(conflicts, target.getModelId())) {
                    continue;
                }
                H head = heads.get(target.getModelId());
                long currentSequence = head == null ? -1L : sequenceNumber.applyAsLong(head);
                if (expectedSequence != currentSequence) {
                    if (conflicts == null) {
                        conflicts = new ArrayList<>();
                    }
                    conflicts.add(new ModelCommitConflict(
                            target.getModelId(),
                            head == null ? -1L : stateIndex.applyAsLong(head),
                            relationStateIndices.getOrDefault(target.getModelId(), -1L)));
                }
            }
        }
        for (String modelId : relationshipSensitiveModelIds) {
            long currentRelationStateIndex =
                    relationStateIndices.getOrDefault(modelId, -1L);
            if (currentRelationStateIndex <= commit.readModelStateIndex(modelId)
                || contains(conflicts, modelId)) {
                continue;
            }
            if (conflicts == null) {
                conflicts = new ArrayList<>();
            }
            H head = heads.get(modelId);
            conflicts.add(new ModelCommitConflict(
                    modelId,
                    head == null ? -1L : stateIndex.applyAsLong(head),
                    currentRelationStateIndex));
        }
        return conflicts == null ? List.of() : List.copyOf(conflicts);
    }

    /**
     * Maps detected conflicts to the outcome required by the commit's resolved conflict policy.
     *
     * @return {@code null} when there are no conflicts
     */
    public static CommitModelsResult result(
            CommitModels commit,
            List<ModelCommitConflict> conflicts,
            long rebaseBoundary) {
        if (conflicts.isEmpty()) {
            return null;
        }
        ModelConflictPolicy policy = ModelConflictPolicy.resolve(commit.getConflictPolicy());
        if (policy == ModelConflictPolicy.ACCEPT) {
            return CommitModelsResult.rebase(
                    commit.getRequestId(), commit.getCommitId(), conflicts, rebaseBoundary);
        }
        return CommitModelsResult.conflict(
                commit.getRequestId(), commit.getCommitId(), conflicts,
                policy == ModelConflictPolicy.RETRY);
    }

    private static boolean contains(
            List<ModelCommitConflict> conflicts,
            String modelId) {
        if (conflicts != null) {
            for (ModelCommitConflict conflict : conflicts) {
                if (conflict.getModelId().equals(modelId)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Adds conflicts for physically erased read identities without rejecting fresh reads of their absence. */
    public static List<ModelCommitConflict> detectErasedReads(
            CommitModels commit, List<ModelCommitConflict> existing, ToLongFunction<String> erasedPositions) {
        Map<String, ModelCommitConflict> conflicts = null;
        for (int modelIndex = 0; modelIndex < commit.getReadModelIds().size(); modelIndex++) {
            String modelId = commit.getReadModelIds().get(modelIndex);
            long position = erasedPositions.applyAsLong(modelId);
            if (position > commit.readModelStateIndex(modelIndex)) {
                if (conflicts == null) {
                    conflicts = new LinkedHashMap<>();
                    for (ModelCommitConflict conflict : existing) {
                        conflicts.put(conflict.getModelId(), conflict);
                    }
                }
                conflicts.merge(modelId, new ModelCommitConflict(modelId, position, -1L),
                        (left, right) -> new ModelCommitConflict(modelId,
                                Math.max(left.getCurrentStateIndex(), right.getCurrentStateIndex()),
                                left.getCurrentRelationStateIndex()));
            }
        }
        return conflicts == null ? existing : List.copyOf(conflicts.values());
    }

    /** Adds alias conflicts without mixing resolved owners into the canonical head-assignment map. */
    public static List<ModelCommitConflict> detectAliases(
            CommitModels commit, List<ModelCommitConflict> existing, ToLongFunction<String> positions) {
        List<ModelCommitConflict> conflicts = null;
        for (String alias : commit.getReadAliasIds()) {
            long position = positions.applyAsLong(alias);
            if (position > commit.readModelStateIndex(alias) && !contains(existing, alias)) {
                if (conflicts == null) { conflicts = new ArrayList<>(existing); }
                conflicts.add(new ModelCommitConflict(alias, position, -1L));
            }
        }
        return conflicts == null ? existing : List.copyOf(conflicts);
    }

    /**
     * Checks explicit alias-owner observations independently of equal primary IDs. A mismatch invalidates target
     * selection and must never be accepted by merely rebasing the old target. Callers must reject or reevaluate
     * the complete command, including its assertions. Canonical owner heads remain ordinary read dependencies.
     */
    public static List<ModelCommitConflict> detectAliasOwners(
            CommitModels commit, java.util.function.Function<String, String> owners, long currentBoundary) {
        if (commit.getAliasObservations().isEmpty()) { return List.of(); }
        List<ModelCommitConflict> conflicts = new ArrayList<>();
        for (var observation : commit.getAliasObservations()) {
            if (!java.util.Objects.equals(observation.expectedOwner(), owners.apply(observation.alias()))) {
                conflicts.add(new ModelCommitConflict(observation.alias(), currentBoundary, -1L));
            }
        }
        return List.copyOf(conflicts);
    }

    /** Adds membership conflicts using relationship positions read under the same atomic boundary as the write. */
    public static List<ModelCommitConflict> detectRelationships(
            CommitModels commit, List<ModelCommitConflict> existing,
            ToLongFunction<ModelRelationshipRead> positions) {
        Map<String, ModelCommitConflict> conflicts = null;
        for (int readIndex = 0; readIndex < commit.getReadRelationships().size(); readIndex++) {
            ModelRelationshipRead read = commit.getReadRelationships().get(readIndex);
            long position = positions.applyAsLong(read);
            if (position > commit.readRelationshipStateIndex(readIndex)) {
                if (conflicts == null) {
                    conflicts = new LinkedHashMap<>();
                    for (ModelCommitConflict conflict : existing) {
                        conflicts.put(conflict.getModelId(), conflict);
                    }
                }
                conflicts.merge(read.modelId(), new ModelCommitConflict(read.modelId(), -1L, position),
                        (left, right) -> new ModelCommitConflict(left.getModelId(), left.getCurrentStateIndex(),
                                Math.max(left.getCurrentRelationStateIndex(), right.getCurrentRelationStateIndex())));
            }
        }
        return conflicts == null ? existing : List.copyOf(conflicts.values());
    }

    private ModelCommitConflicts() {
    }
}
