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

import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ModelBatchScope;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Optional repository capability for metadata-only Graph navigation. Queries return complete direct collections for
 * the supplied identities at a shared boundary. A repository may additionally return complete ancestor collections
 * when its protocol reads an ancestor closure; descendants are loaded one frontier at a time. Returned value
 * suppliers must preserve that boundary and never skip replay errors.
 * The {@code historical} mode denotes an explicitly historical read, not merely a pinned current boundary: pinning
 * must not replace a Model's current document authority with event replay.
 * Repositories without this capability retain their existing fully loaded Graph navigation.
 */
public interface ModelGraphResolver {
    /** Application default for current DOCUMENT-only fallback in historical Graph views. */
    default boolean documentFallbackEnabled() { return false; }

    /**
     * Recovers only an unavailable historical document value. Implementations must preserve historical absence,
     * resolve the exact canonical identity, and rethrow unrelated failures. The default preserves strict behavior.
     */
    default Object historicalDocumentFallback(String modelId, Class<?> modelType, ModelReadBoundary boundary,
                                              RuntimeException failure) {
        throw failure;
    }

    /**
     * Checks whether a pending undecorated alias may supply a missing prefixed root at this boundary.
     * An unrelated durable primary identity must retain precedence over the pending alias. Custom resolvers
     * keep their existing overlay behavior by default; metadata-aware implementations can reject such collisions.
     * Called only when a pending alias candidate exists, not on ordinary reads.
     */
    default boolean allowsAliasFallback(String requestedId, Class<?> modelType, ModelReadBoundary boundary) {
        return true;
    }

    /**
     * Captures this repository's message-batch overlay once for a new navigation view. Another application's pending
     * writes must never enter this snapshot, even when its batch is active on the calling thread.
     */
    ModelBatchScope.Snapshot graphStagedValues(ModelReadBoundary boundary);

    /**
     * Resolves already bound handler references together without applying ID affixes again. Unlike exact canonical
     * reads, these references may still be aliases. An empty map preserves existing eager parameter injection.
     */
    default Map<String, Identity> resolveBoundGraphIdentities(Map<String, Class<?>> modelTypes) { return Map.of(); }

    /** Loads deliberately current state with its namespace boundary, ignoring any active handler boundary. */
    Value loadCurrentGraphValue(Object modelId, Class<?> modelType);

    /** Strictly materializes a full graph at the selected boundary without consulting later batch state. */
    Graph<?> loadGraphProjection(String rootId, Class<?> rootType, ModelReadBoundary boundary, boolean historical);

    /**
     * Materializes relationships while retaining a root value whose identity or absence was already resolved.
     * A resolver opting into metadata-only identity resolution must implement this operation for absent roots;
     * silently resolving the supplied identity again could bind it to a different model.
     */
    default Graph<?> loadGraphProjection(String rootId, Class<?> rootType, ModelReadBoundary boundary,
                                        boolean historical, Entity<?> resolvedRoot) {
        throw new UnsupportedOperationException("Graph resolver must retain the resolved root identity: " + rootId);
    }

    /** Loads a source value and retains the coherent boundary that ordinary single-value APIs do not expose. */
    Value loadGraphValue(Object modelId, boolean exact, Class<?> modelType,
                         ModelReadBoundary boundary);

    /** Loads at a pinned boundary without confusing transaction-current document authority with historical replay. */
    default Value loadGraphValue(Object modelId, boolean exact, Class<?> modelType,
                                 ModelReadBoundary boundary, boolean historical) {
        if (historical != boundary.historical()) {
            throw new UnsupportedOperationException("Repository does not support pinned current Graph values");
        }
        return loadGraphValue(modelId, exact, modelType, boundary);
    }

    /**
     * Resolves an identity without requiring its value. The returned supplier must retain the resolved identity,
     * absence and boundary even if the alias changes later. Returning {@code null} (the default) retains a custom
     * repository's existing value-based identity lookup, without opting into metadata-only identity resolution.
     */
    default Identity resolveGraphIdentity(Object modelId, Class<?> modelType, ModelReadBoundary boundary) {
        return null;
    }

    /** Resolves an exact persisted key without applying functional-ID affixes a second time. */
    default Identity resolveGraphIdentity(Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary boundary) {
        return exact ? null : resolveGraphIdentity(modelId, modelType, boundary);
    }

    /** Resolves metadata at a pinned boundary with an explicit current versus historical value contract. */
    default Identity resolveGraphIdentity(Object modelId, boolean exact, Class<?> modelType,
                                          ModelReadBoundary boundary, boolean historical) {
        if (historical != boundary.historical()) {
            throw new UnsupportedOperationException("Repository does not support pinned current Graph identities");
        }
        return resolveGraphIdentity(modelId, exact, modelType, boundary);
    }

    /** Optional metadata-first current root; the default retains the existing current-value route. */
    default Identity resolveCurrentGraphIdentity(Object modelId, Class<?> modelType) {
        return null;
    }

    /**
     * Resolves a deliberately current root, optionally using an exact repository key without functional-ID affixes
     * or alias fallback. Must ignore the active handler boundary and pin a fresh storage boundary. Event-sourced
     * roots need no value reconstruction; a DOCUMENT-only root may capture its current value with the head before
     * exposing the identity, since later replacement cannot be reconstructed. The returned identity and supplier
     * must never advance independently. Returning {@code null} declares this optional capability unsupported.
     */
    default Identity resolveCurrentGraphIdentity(Object modelId, boolean exact, Class<?> modelType) {
        return exact ? null : resolveCurrentGraphIdentity(modelId, modelType);
    }

    /**
     * Resolves a current root against the caller's captured batch overlay. Implementations that capture a durable
     * document may omit that body read when the overlay wins. The default preserves custom resolver behavior.
     */
    default Identity resolveCurrentGraphIdentity(Object modelId, boolean exact, Class<?> modelType,
                                                 ModelBatchScope.Snapshot snapshot) {
        return exact ? resolveCurrentGraphIdentity(modelId, true, modelType)
                : resolveCurrentGraphIdentity(modelId, modelType);
    }

    /** Resolves a root with independent normalization and alias policy. */
    default Identity resolveGraphIdentity(Object id, ModelIdResolution resolution, Class<?> type, ModelReadBoundary boundary) {
        if (resolution == ModelIdResolution.LITERAL) { throw literalLookupUnsupported(); }
        return resolveGraphIdentity(id, resolution.exact(), type, boundary);
    }

    /** Resolves a root at a pinned boundary with independent normalization and alias policy. */
    default Identity resolveGraphIdentity(Object id, ModelIdResolution resolution, Class<?> type,
                                          ModelReadBoundary boundary, boolean historical) {
        if (resolution == ModelIdResolution.LITERAL) { throw literalLookupUnsupported(); }
        return resolveGraphIdentity(id, resolution.exact(), type, boundary, historical);
    }

    /** Loads a source value with independent normalization and alias policy. */
    default Value loadGraphValue(Object id, ModelIdResolution resolution, Class<?> type, ModelReadBoundary boundary) {
        if (resolution == ModelIdResolution.LITERAL) { throw literalLookupUnsupported(); }
        return loadGraphValue(id, resolution.exact(), type, boundary);
    }

    /** Loads a source value at a pinned boundary with independent normalization and alias policy. */
    default Value loadGraphValue(Object id, ModelIdResolution resolution, Class<?> type,
                                 ModelReadBoundary boundary, boolean historical) {
        if (resolution == ModelIdResolution.LITERAL) { throw literalLookupUnsupported(); }
        return loadGraphValue(id, resolution.exact(), type, boundary, historical);
    }

    /** Resolves a deliberately current root with independent normalization and alias policy. */
    default Identity resolveCurrentGraphIdentity(Object id, ModelIdResolution resolution, Class<?> type,
                                                 ModelBatchScope.Snapshot snapshot) {
        if (resolution == ModelIdResolution.LITERAL) { throw literalLookupUnsupported(); }
        return resolveCurrentGraphIdentity(id, resolution.exact(), type, snapshot);
    }

    /**
     * Returns the deliberately current Graph of one Model for the message being handled. A resolver may hand out the
     * Graph it resolved earlier during the same message instead of invoking {@code loader} again, as long as it knows
     * of no newer Model change. The default always loads.
     */
    default <T> Graph<T> currentGraphInMessage(Object id, Class<T> type, boolean applyAffixes,
                                               Supplier<Graph<T>> loader) {
        return loader.get();
    }

    /** Loads deliberately current state with optional ID conversion and affixes. */
    default Value loadCurrentGraphValue(Object id, Class<?> type, boolean applyAffixes) {
        if (!applyAffixes) { throw literalLookupUnsupported(); }
        return loadCurrentGraphValue(id, type);
    }

    private static UnsupportedOperationException literalLookupUnsupported() {
        return new UnsupportedOperationException("Graph resolver does not support literal identifiers with alias resolution");
    }

    /** Optional untyped root discovery; an implementation supplies its resolved class through {@link HeadValue}. */
    default Identity resolveUntypedGraphIdentity(Object modelId) {
        return null;
    }

    /**
     * Optional head evidence carried by a lazy entity supplier, without allocating a separate metadata wrapper per
     * node. Reading the head never reconstructs the value. Custom resolvers may continue returning ordinary suppliers
     * when revision evidence is unavailable.
     */
    interface HeadValue extends Supplier<Entity<?>> {
        /** Returns the locally resolved class, Object for an absent untyped root, or null for an unknown child. */
        Class<?> type();

        /** Returns the pinned revision without value reconstruction, or null for proven absence. */
        ModelHeadState head();

        /**
         * Reads the same pinned value through its original parent and relationship path. These are navigation hints
         * for bounded read-ahead only: they must not alter the value or its boundary. A null parent means no child
         * placement is known and the existing read-ahead policy applies; a null path with a parent denotes a
         * pathless relationship. Custom suppliers retain their ordinary read behavior by default.
         */
        default Entity<?> get(String parentId, String path) { return get(); }
    }

    /** One resolved identity and lazy value at a shared boundary; absent identities must not be resolved again. */
    record Identity(String modelId, boolean present, ModelReadBoundary boundary, boolean historical,
                    Supplier<Entity<?>> entity) {
        /** Whether head metadata establishes this identity, including a canonical deletion tombstone. */
        public boolean hasIdentity() { return present || entity instanceof HeadValue value && value.head() != null; }
    }

    /** A pinned revision and its value; reading revision evidence does not reconstruct event history. */
    record Revision(ModelHeadState head, Supplier<Entity<?>> entity) {}

    /** Reconstructs explicitly requested values together; unrelated metadata nodes must remain unloaded. */
    Map<String, Entity<?>> loadGraphValues(Map<String, Class<?>> modelTypes, ModelReadBoundary boundary,
                                          Map<String, Entity<?>> staged, boolean historical);

    /** A source value together with the exact relationship boundary established while reading it. */
    record Value(Entity<?> entity, ModelReadBoundary boundary, boolean historical) {
    }

    /**
     * Reads direct relationships and heads without loading values. The supplied staged snapshot takes precedence
     * over durable relationships and must also be used by returned value suppliers. No implicit later batch reads.
     */
    Relations loadGraphRelations(List<String> modelIds, ModelRelationshipRead.Direction direction,
                                ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical);

    /** One head with optional local class knowledge and a lazy, exact-boundary authoritative value. */
    record ModelNode(String id, String modelName, Class<?> knownType, Supplier<Entity<?>> entity) {
    }

    /**
     * Coherent metadata for the requested direct relationship collections, including empty ones.
     *
     * @param changed the staged Models that made a difference for these relationships
     * @param absentParents the relationships with a parent that does not exist, which are not among the edges
     */
    record Relations(ModelReadBoundary boundary, Map<String, ModelNode> models, List<ModelGraphEdge> edges,
                     Set<String> completeCollections, boolean historical, Set<String> changed,
                     List<ModelGraphEdge> absentParents) {
        public Relations {
            absentParents = List.copyOf(absentParents);
            models = Map.copyOf(models);
            edges = List.copyOf(edges);
            completeCollections = Set.copyOf(completeCollections);
            changed = Set.copyOf(changed);
        }
    }
}
