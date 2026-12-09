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

import java.beans.ConstructorProperties;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves one bounded independent-model relationship graph and optionally includes the first page of every selected
 * model stream.
 * <p>
 * The graph, heads, memberships, and payloads are all observed at one namespace-wide state boundary. Direction and
 * roots are query options of this one capability. When {@link #composableOnly} is set, descendant relationships
 * without an explicit graph path are not traversed.
 */
@Value
public class GetModelGraph extends Request {

    /**
     * Exact root model IDs.
     */
    List<String> modelIds;

    /** Current, state, commit or event selector shared by every Model read. */
    ModelReadBoundary boundary;

    /**
     * Maximum number of child-edge levels below the root, or {@code -1} to follow every reachable level.
     */
    int maxDepth;

    /**
     * Maximum number of distinct model nodes, including the root, or {@code -1} for no caller-imposed limit.
     */
    int maxModels;

    /**
     * Maximum first-page membership count per selected model. Zero returns heads and edges only.
     */
    int maxEventsPerModel;

    /**
     * Maximum total bytes of deduplicated event payloads. Zero disables the byte limit.
     */
    long maxBytes;

    /** Relationship direction followed from the supplied roots. */
    TraversalDirection direction;

    /**
     * Whether traversal is limited to relationships with an explicit graph-composition path.
     */
    boolean composableOnly;

    /** Request materialized document versions alongside the selected graph heads. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    @lombok.With
    boolean includeDocumentVersions;

    /** Stored model types eligible for document versions. An empty set allows every type on an explicit request. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Set<String> documentVersionTypes;

    /**
     * Optional start of a relationship period for an ancestor traversal. When set, the traversal follows, and the
     * result contains, every relationship that was valid at any state from this index through the boundary, each
     * with its own validity interval, so the ancestors at every state in that period can be derived from one
     * response. A store that supports this repeats the value in {@link GetModelGraphResult#sinceStateIndex};
     * a store that does not ignores it and returns the relationships at the boundary only.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @lombok.With
    Long sinceStateIndex;

    public GetModelGraph(
            List<String> modelIds,
            ModelReadBoundary boundary,
            int maxDepth,
            int maxModels,
            int maxEventsPerModel,
            long maxBytes,
            TraversalDirection direction,
            boolean composableOnly) {
        this(modelIds, boundary, maxDepth, maxModels, maxEventsPerModel, maxBytes, direction, composableOnly, false);
    }

    public GetModelGraph(
            List<String> modelIds, ModelReadBoundary boundary, int maxDepth, int maxModels,
            int maxEventsPerModel, long maxBytes, TraversalDirection direction, boolean composableOnly,
            boolean includeDocumentVersions) {
        this(modelIds, boundary, maxDepth, maxModels, maxEventsPerModel, maxBytes, direction, composableOnly,
             includeDocumentVersions, Set.of(), null);
    }

    @ConstructorProperties({
            "modelIds", "boundary", "maxDepth", "maxModels", "maxEventsPerModel", "maxBytes",
            "direction", "composableOnly", "includeDocumentVersions", "documentVersionTypes", "sinceStateIndex"})
    public GetModelGraph(
            List<String> modelIds,
            ModelReadBoundary boundary,
            int maxDepth,
            int maxModels,
            int maxEventsPerModel,
            long maxBytes,
            TraversalDirection direction,
            boolean composableOnly, boolean includeDocumentVersions, Set<String> documentVersionTypes,
            Long sinceStateIndex) {
        this.sinceStateIndex = sinceStateIndex;
        this.includeDocumentVersions = includeDocumentVersions;
        this.documentVersionTypes = documentVersionTypes == null ? Set.of() : Set.copyOf(documentVersionTypes);
        this.modelIds = modelIds == null ? null : List.copyOf(modelIds);
        ModelReadBoundary selectedBoundary = Objects.requireNonNull(boundary, "boundary");
        ModelReadBoundary requestBoundary = selectedBoundary.forRequest();
        this.boundary = selectedBoundary.before()
                ? requestBoundary.asBefore() : requestBoundary;
        this.maxDepth = maxDepth;
        this.maxModels = maxModels;
        this.maxEventsPerModel = maxEventsPerModel;
        this.maxBytes = maxBytes;
        this.direction = Objects.requireNonNull(direction, "direction");
        this.composableOnly = composableOnly;
    }

    /** Requests versions only for the listed stored model types. An empty set disables version lookup. */
    public GetModelGraph withDocumentVersionTypes(Set<String> types) {
        boolean include = !types.isEmpty();
        if (includeDocumentVersions == include && documentVersionTypes.equals(types)) { return this; }
        return new GetModelGraph(modelIds, boundary, maxDepth, maxModels, maxEventsPerModel, maxBytes, direction,
                                 composableOnly, include, types, sinceStateIndex);
    }

    /** Creates the ordinary single-root descendant query used by public Graph loads. */
    public GetModelGraph(
            String rootId,
            ModelReadBoundary boundary,
            int maxDepth,
            int maxModels,
            int maxEventsPerModel,
            long maxBytes,
            boolean composableOnly) {
        this(List.of(rootId), boundary, maxDepth, maxModels,
             maxEventsPerModel, maxBytes, TraversalDirection.DESCENDANTS, composableOnly);
    }

    /** Creates a multi-root ancestor query, preserving inclusive or before-boundary relationship selection. */
    public static GetModelGraph ancestors(
            List<String> modelIds,
            ModelReadBoundary boundary,
            int maxDepth,
            int maxModels,
            int maxEventsPerModel,
            long maxBytes) {
        return new GetModelGraph(
                modelIds, Objects.requireNonNull(boundary, "boundary"), maxDepth, maxModels,
                maxEventsPerModel, maxBytes, TraversalDirection.ANCESTORS, false);
    }

    @Override
    public Metric toMetric() {
        return new Metric(
                modelIds == null ? 0 : modelIds.size(), ModelMetricSample.of(modelIds), boundary, maxDepth,
                maxModels, maxEventsPerModel, maxBytes, direction, composableOnly, sinceStateIndex);
    }

    public enum TraversalDirection { DESCENDANTS, ANCESTORS }

    /** Payload-free measurements of one Model Graph read. */
    @Value
    public static class Metric implements ModelIdentifierMetric {
        /** Number of requested root Models. */
        int rootCount;
        /** Requested root Model identifiers, at most {@link ModelMetricSample#MAX_VALUES}. */
        @With(AccessLevel.PRIVATE)
        List<String> modelIds;
        ModelReadBoundary boundary;
        int maxDepth;
        int maxModels;
        int maxEventsPerModel;
        long maxBytes;
        TraversalDirection direction;
        boolean composableOnly;
        /** Start of the requested relationship period, or null for a read at one boundary. */
        Long sinceStateIndex;

        @Override
        public Metric withoutModelIdentifiers() {
            return withModelIds(null);
        }
    }
}
