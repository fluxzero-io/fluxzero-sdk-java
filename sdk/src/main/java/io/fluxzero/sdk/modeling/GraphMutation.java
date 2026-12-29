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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.api.modeling.CommitModelsResult;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * One direct Graph mutation waiting to be resolved against a commit-scoped Model value. The parts are the successive
 * changes from which it was made, or empty if there is one.
 */
record GraphMutation(
        String modelId,
        Class<?> modelType,
        Long expectedStateIndex,
        Long readStateIndex,
        boolean initiallyAbsent,
        Object preview,
        UnaryOperator<Entity<?>> replay,
        List<GraphMutation> parts) {

    GraphMutation(String modelId, Class<?> modelType, Long expectedStateIndex, Long readStateIndex,
                  boolean initiallyAbsent, Object preview, UnaryOperator<Entity<?>> replay) {
        this(modelId, modelType, expectedStateIndex, readStateIndex, initiallyAbsent, preview, replay, List.of());
    }

    GraphMutation {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(modelType, "modelType");
        Objects.requireNonNull(replay, "replay");
    }

    GraphMutation then(GraphMutation addition) {
        if (!modelType.equals(addition.modelType)) {
            throw new IllegalStateException(
                    "Graph mutations target repository id '%s' as both %s and %s"
                            .formatted(addition.modelId, modelType.getName(),
                                       addition.modelType.getName()));
        }
        return new GraphMutation(
                modelId, modelType, expectedStateIndex, readStateIndex, initiallyAbsent, addition.preview,
                current -> addition.replay.apply(replay.apply(current)),
                Stream.concat(changes(), addition.changes()).toList());
    }

    private Stream<GraphMutation> changes() { return parts.isEmpty() ? Stream.of(this) : parts.stream(); }

    /**
     * Returns what is left of this change without the parts that were already made, and adds those parts to them. Graphs
     * that were derived from the same changed Graph have its changes in common.
     */
    Stream<GraphMutation> remaining(Set<GraphMutation> made) {
        List<GraphMutation> remaining = changes().filter(made::add).toList();
        return remaining.size() == Math.max(1, parts.size()) ? Stream.of(this)
                : remaining.stream().reduce(GraphMutation::then).stream();
    }

    /** This change as one that creates the Model, which is refused when the Model exists by then. */
    GraphMutation creating() {
        return new GraphMutation(modelId, modelType, expectedStateIndex, readStateIndex, true, preview, current -> {
            if (current.isPresent()) { throw ModelErrors.ALREADY_EXISTS_EXCEPTION; }
            return replay.apply(current);
        });
    }

    /** This change with a known result, which holds as long as the Model has the value from which it was computed. */
    GraphMutation withResult(Object before, Object after) {
        return new GraphMutation(modelId, modelType, expectedStateIndex, readStateIndex, initiallyAbsent, preview,
                                 current -> !ModelValue.changed(before, current.get())
                                         ? current.update(ignored -> result(after)) : replay.apply(current));
    }

    @SuppressWarnings("unchecked")
    private static <T> T result(Object value) { return (T) value; }

    /** Reevaluate the original intent at the retry boundary without losing its absence precondition. */
    GraphMutation forRetry(CommitModelsResult conflict) {
        return new GraphMutation(modelId, modelType, null, null, initiallyAbsent, null, current -> {
            if (initiallyAbsent && current.isPresent()) {
                throw new ModelCommitConflictException(conflict);
            }
            return replay.apply(current);
        });
    }
}
