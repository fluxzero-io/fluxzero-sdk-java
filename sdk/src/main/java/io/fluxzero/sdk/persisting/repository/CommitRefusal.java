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

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelRelationshipCycleValidator;
import io.fluxzero.common.modeling.ModelCommitAssignment;
import io.fluxzero.common.modeling.ModelCommitConflicts;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static io.fluxzero.common.ObjectUtils.unwrapException;
import static java.util.stream.Collectors.toMap;

/**
 * Finds out why storage refused a commit, for the rules that only storage can enforce: an alias identifies one Model,
 * and a Model is not its own ancestor. The Runtime reports these as a technical failure without details. The state is
 * only read again after such a failure, so an accepted commit costs nothing extra.
 */
final class CommitRefusal {
    private CommitRefusal() {}

    /** Whether the failure can come from one of these rules. */
    static boolean canExplain(Throwable failure) {
        Throwable cause = unwrapException(failure);
        return cause instanceof ModelCommitAssignment.AliasCollisionException
               || cause instanceof ModelRelationshipCycleValidator.CycleException
               || cause instanceof ServiceException service && service.getModelHistoryUnavailable() == null;
    }

    /**
     * Returns the error for the sender of the update, or null if the commit does not break one of these rules.
     *
     * @param types the types of the Models that the commit changes, by ID
     */
    @Nullable
    static IllegalCommandException explain(CommitModels commit, Map<String, Class<?>> types, ModelReplayCursor cursor) {
        ModelCommitAssignment.Description description;
        try {
            description = ModelCommitAssignment.describe(commit);
        } catch (ModelCommitAssignment.AliasCollisionException e) {
            Class<?> type = types.get(e.getExistingModelId());
            return ModelErrors.aliasUsedByOtherModel(e.getAlias(), type == null ? null : type.getSimpleName());
        }
        ModelCommitAssignment.Aliases aliases = description.aliases();
        if (!aliases.owners().isEmpty()) {
            Map<String, ModelHeadState> heads = cursor.loadHeads(
                    List.copyOf(aliases.owners().keySet()), ModelReadBoundary.current()).heads();
            for (String alias : aliases.owners().keySet()) {
                ModelHeadState head = heads.get(alias);
                if (head != null && !head.isDeleted() && !head.getModelId().equals(alias)
                    && !aliases.replacements().containsKey(head.getModelId())) {
                    return ModelErrors.aliasUsedByOtherModel(alias, head.getModelType());
                }
            }
        }
        try {
            // The first read returns all ancestors. Deleting a parent only removes relationships.
            Map<String, Set<String>> parents = new HashMap<>();
            ModelCommitAssignment.validateRelationships(List.of(description), ids -> {
                List<String> missing = ids.stream().filter(id -> !parents.containsKey(id)).toList();
                if (!missing.isEmpty()) {
                    missing.forEach(id -> parents.put(id, new LinkedHashSet<>()));
                    cursor.ancestorEdges(missing).forEach(edge -> {
                        parents.computeIfAbsent(edge.getChildId(), id -> new LinkedHashSet<>()).add(edge.getParentId());
                        parents.computeIfAbsent(edge.getParentId(), id -> new LinkedHashSet<>());
                    });
                }
                return ids.stream().collect(toMap(id -> id, parents::get));
            }, ids -> Set.of());
        } catch (ModelRelationshipCycleValidator.CycleException e) {
            return ModelErrors.ownAncestor(e.getModelIds().stream().map(types::get)
                                                   .filter(Objects::nonNull).findFirst().orElse(null));
        }
        return null;
    }

    /** Returns the conflict if a Model that the commit read has changed since, or null if it read the current state. */
    @Nullable
    static CommitModelsResult conflict(CommitModels commit, ModelReplayCursor cursor) {
        Set<String> modelIds = new LinkedHashSet<>(commit.getReadModelIds());
        commit.getSubsteps().forEach(step -> step.getTargets().forEach(target -> modelIds.add(target.getModelId())));
        ModelReplayCursor.LoadResult current = cursor.loadHeads(List.copyOf(modelIds), ModelReadBoundary.current());
        // An ID can also be the alias of another Model.
        Map<String, ModelHeadState> heads = new HashMap<>(current.heads());
        heads.entrySet().removeIf(head -> !head.getKey().equals(head.getValue().getModelId()));
        return ModelCommitConflicts.result(commit, ModelCommitConflicts.detect(
                commit, heads, ModelHeadState::getSequenceNumber, ModelHeadState::getStateIndex, Map.of()),
                current.stateIndex());
    }
}
