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

import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelGraphProjectionStatus;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelDeletionPlan;
import io.fluxzero.common.api.modeling.ModelDeletionResult;
import io.fluxzero.sdk.common.Namespaced;
import io.fluxzero.sdk.modeling.Alias;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelState;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.MutationPlan;
import jakarta.validation.constraints.NotNull;
import lombok.NonNull;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Repository for loading independently stored {@link Model models}.
 * <p>
 * Model identity combines the repository representation of its {@code @EntityId} value with any explicit
 * {@link io.fluxzero.sdk.modeling.EntityId#prefix() prefix} and
 * {@link io.fluxzero.sdk.modeling.EntityId#postfix() postfix}. Loads first match that primary identity and then, when
 * no such model exists, a current value declared with {@link Alias @Alias}.
 */
public interface ModelRepository extends Namespaced<ModelRepository> {

    /**
     * Returns this repository scoped to the requested namespace.
     * <p>
     * Custom repositories that are not namespace-aware retain their behavior by returning the same instance.
     */
    @Override
    default ModelRepository forNamespace(String namespace) {
        return this;
    }

    /**
     * Reindexes the current durable state of exactly one Model. Custom repositories must implement the guarded
     * capability explicitly. See {@link Graph#reindex()} for cutoff and completion semantics.
     */
    default void reindex(@NonNull String modelId, @NonNull Class<?> modelType) {
        throw new UnsupportedOperationException("Model reindex is not supported by this repository");
    }

    /**
     * Returns an explicit bounded dev/CI catalog inspector for this repository's namespace. Custom repositories
     * may expose their own inspector; the default declines rather than inspecting a different store or namespace.
     */
    default ModelDiagnostics diagnostics() {
        throw new UnsupportedOperationException("Model contract diagnostics are not supported by this repository");
    }

    /**
     * Loads a model using the type carried by a typed identifier.
     */
    default <T> Entity<T> load(@NonNull Id<T> modelId) {
        return load((Object) modelId, modelId.getType());
    }

    /**
     * Loads a model by ID, inferring its requested type when the ID is typed.
     * <p>
     * An untyped ID requests {@link Object}. Its concrete type is resolved from the durable model head. If no model
     * exists, an empty {@link Entity} of type {@link Object} is returned.
     */
    @SuppressWarnings("unchecked")
    default <T> Entity<T> load(@NotNull Object modelId) {
        return (Entity<T>) (modelId instanceof Id<?> id
                ? load((Object) id, (Class<Object>) id.getType())
                : load(modelId.toString(), Object.class));
    }

    /** Loads a possibly typed ID with optional affixes; untyped IDs remain literal in either mode. */
    @SuppressWarnings("unchecked")
    default <T> Entity<T> load(@NonNull Object modelId, boolean applyAffixes) {
        if (applyAffixes) { return load(modelId); }
        return modelId instanceof Id<?> id ? (Entity<T>) load(id, false) : load(modelId);
    }

    /**
     * Loads a model using the string representation of the supplied ID, resolving a current model alias when no primary
     * model has that identity.
     * An undecorated fallback ignores primary Models of unrelated types (for example the parent of an absent
     * companion). Genuine aliases and compatible primary identities remain valid; explicit wrong-type reads fail.
     */
    default <T> Entity<T> load(@NonNull Object modelId, @NonNull Class<T> modelType) {
        String functionalId = modelId.toString();
        EntityMetadata metadata = EntityMetadata.of(modelType);
        String primaryId = metadata.entityId().isEmpty()
                ? functionalId : metadata.repositoryId(modelId);
        Entity<T> result = load(primaryId, modelType);
        if (result.isPresent() || primaryId.equals(functionalId) || !metadata.hasAliases()) {
            return result;
        }
        Entity<?> candidate = load(functionalId, Object.class);
        if (!candidate.isPresent() || functionalId.equals(String.valueOf(candidate.id()))
                                   && !modelType.isAssignableFrom(candidate.type())) {
            return result;
        }
        Entity<T> alias = load(functionalId, modelType);
        return alias.isPresent() ? alias : result;
    }

    /**
     * Loads by functional ID when {@code applyAffixes} is true, or by the supplied string representation when false.
     * False skips typed-ID conversion and EntityId affixes (including parent scope); supply the full key or alias.
     * Both modes retain primary-ID precedence and alias resolution. Existing overloads keep their own defaults.
     */
    default <T> Entity<T> load(@NonNull Object modelId, @NonNull Class<T> modelType, boolean applyAffixes) {
        return applyAffixes ? load(modelId, modelType) : load(modelId.toString(), modelType);
    }

    /** Loads a typed ID with optional model affixes; false uses its existing string representation unchanged. */
    default <T> Entity<T> load(@NonNull Id<T> modelId, boolean applyAffixes) {
        return applyAffixes ? load(modelId) : load(modelId, modelId.getType(), false);
    }

    /**
     * Loads the latest model state without inheriting an event or notification handler's historical read boundary.
     * <p>
     * Use this when deliberately inspecting current intent, for example after a synchronous nested Model write or
     * when reconciling schedules triggered by an older event. Ordinary event-bound reads should use
     * {@link #load(Object, Class)} so they remain coherent with the message being handled.
     */
    default <T> Entity<T> loadCurrent(@NonNull Object modelId, @NonNull Class<T> modelType) {
        String functionalId = modelId.toString();
        EntityMetadata metadata = EntityMetadata.of(modelType);
        String primaryId = metadata.entityId().isEmpty()
                ? functionalId : metadata.repositoryId(modelId);
        Entity<T> result = loadCurrent(primaryId, modelType);
        if (result.isPresent() || primaryId.equals(functionalId) || !metadata.hasAliases()) {
            return result;
        }
        Entity<?> candidate = loadCurrent(functionalId, Object.class);
        if (!candidate.isPresent() || functionalId.equals(String.valueOf(candidate.id()))
                                   && !modelType.isAssignableFrom(candidate.type())) {
            return result;
        }
        Entity<T> alias = loadCurrent(functionalId, modelType);
        return alias.isPresent() ? alias : result;
    }

    /** Current counterpart of {@link #load(Object, Class, boolean)}, retaining aliases in either mode. */
    default <T> Entity<T> loadCurrent(@NonNull Object modelId, @NonNull Class<T> modelType, boolean applyAffixes) {
        return applyAffixes ? loadCurrent(modelId, modelType) : loadCurrent(modelId.toString(), modelType);
    }

    /**
     * Loads the latest model state by literal primary key or alias, without adding affixes. Custom repositories without contextual historical
     * reads retain their normal behavior by delegating to {@link #load(String, Class)}.
     */
    default <T> Entity<T> loadCurrent(@NonNull String modelId, @NonNull Class<T> modelType) {
        return load(modelId, modelType);
    }

    /**
     * Reads a current document-backed Model value without replaying historical events.
     * The returned state is read-only, independently current (not handler-historical), and not an implicit commit
     * dependency. A missing/deleted Model has no value; a live Model with an unavailable, stale or unversioned
     * document fails explicitly. No automatic replay, event skipping or ordinary Model-cache update takes place.
     * The Runtime must attest a body/head proof captured with trusted Model materialization/adoption; older
     * unproven documents require a new eligible trusted write and are never retroactively certified by a read.
     * Custom repositories must implement the verified document capability; the default never emulates it by replay.
     * This overload uses the exact persisted identity, not an alias.
     */
    default <T> ModelState<T> loadCurrentState(@NonNull String modelId, @NonNull Class<T> modelType) {
        throw new UnsupportedOperationException("Verified document-backed Model reads are not supported by this repository");
    }

    /** Reads a current document-backed Model using its typed identity, including its prefix/postfix. */
    default <T> ModelState<T> loadCurrentState(@NonNull Id<T> modelId) {
        return loadCurrentState(EntityMetadata.validate(modelId.getType()).repositoryId(modelId), modelId.getType());
    }

    /**
     * Loads a parent-scoped model by its functional child ID and explicit parent type.
     * <p>
     * Ordinary model types ignore the parent and retain their normal identity. A parent-scoped model uses the same
     * collision-safe persisted identity as automatic apply handling.
     */
    default <T> Entity<T> load(
            @NonNull Object parentId, @NonNull Class<?> parentType,
            @NonNull Object modelId, @NonNull Class<T> modelType) {
        String primaryId = EntityMetadata.of(modelType)
                .repositoryId(modelId, parentId, parentType);
        return load(primaryId, modelType);
    }

    /**
     * Loads a model by primary ID or current alias and expected type. A primary model ID always takes precedence over
     * an alias with the same value.
     * <p>
     * For an event-sourced interface or abstract {@code @Model} contract, reconstruction resolves the compatible
     * concrete stored Model type at the read boundary. Its persistence and snapshot configuration apply, and the
     * returned entity exposes that concrete type. An incompatible stored type fails before replay.
     *
     * @param modelId   persisted model key or current alias; never decorated with model type metadata
     * @param modelType expected model type, or {@link Object} when it should be resolved from storage
     */
    <T> Entity<T> load(@NonNull String modelId, @NonNull Class<T> modelType);

    /**
     * Loads several models at one coherent state boundary, preserving input order.
     *
     * <p>Repositories without coherent multi-model reconstruction reject this capability instead of emulating it with
     * independent reads at different boundaries.</p>
     */
    default <T> List<Entity<T>> loadAll(
            @NonNull List<?> modelIds,
            @NonNull Class<T> modelType) {
        throw new UnsupportedOperationException(
                "Coherent multi-model reconstruction is not supported by this repository");
    }

    /**
     * Loads models at one coherent boundary with optional ID conversion and affixes, retaining alias resolution.
     * False uses each supplied string representation unchanged. Custom repositories must support literal batch reads
     * explicitly; the default never substitutes independent reads at different boundaries.
     */
    default <T> List<Entity<T>> loadAll(@NonNull List<?> modelIds, @NonNull Class<T> modelType, boolean applyAffixes) {
        if (applyAffixes) { return loadAll(modelIds, modelType); }
        throw new UnsupportedOperationException("Literal coherent multi-model reconstruction is not supported by this repository");
    }

    /**
     * Loads all model parameters for one selected message handler at one repository boundary.
     * <p>
     * Event and notification handlers carrying model-commit metadata must be reconstructed at that exact commit
     * boundary. Other handlers use one current load context. Implementations should batch direct targets and ancestor
     * traversal rather than loading each parameter independently.
     * Resolved ancestors must preserve their planned {@link MutationPlan.AncestorDependency#access() access}:
     * reading a parent does not authorize a write, while a planned parent write must not be silently downgraded to
     * read-only. Implementations unable to preserve the requested access and boundary must reject that capability.
     */
    default CommitAttempt loadContext(
            @NonNull MutationPlan.Resolution
                    resolution) {
        throw new UnsupportedOperationException(
                "Coherent model handler parameter loading is not supported by this repository");
    }

    /**
     * Creates a bounded, non-mutating plan for an explicit model hard deletion.
     * <p>
     * A descendant cascade must be planned and confirmed before execution. The returned published-event count makes
     * clear that globally published events are outside the model-stream erasure boundary.
     * Descendants include retained deleted-parent lineage after nested logical cascades, but not earlier ordinary
     * detachments or moves. The selection is independent of
     * {@link io.fluxzero.sdk.modeling.Parent#deleteOnParentDeletion()}: a child that survives logical deletion of its
     * parent is still part of a descendant plan, and the plan's {@code externallySharedModelCount}
     * counts selected descendants that also have a parent outside the selection. Inspect the plan before confirming it: upgrading cannot reconstruct missing lineage
     * markers written by older store implementations.
     */
    default ModelDeletionPlan planDeletion(
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        throw new UnsupportedOperationException(
                "Independent model deletion planning is not supported by this repository");
    }

    /**
     * Plans deletion with an explicit choice overriding {@code fluxzero.protectedData.dropOnModelDeletion}.
     * False unlinks the selected Models but leaves values in storage, unreachable via those Models.
     * True deletes a value only when its last Model reference disappears. Confirmation uses the planned choice.
     */
    default ModelDeletionPlan planDeletion(@NonNull Object modelId, @NonNull ModelDeletionCascade cascade,
                                           boolean dropProtectedData) {
        throw new UnsupportedOperationException("Explicit protected value policy is not supported");
    }

    /** Deletes one Model with an explicit value policy. Descendants require a confirmed plan. */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull Object modelId, @NonNull ModelDeletionCascade cascade, boolean dropProtectedData) {
        return deleteModel(java.util.UUID.randomUUID().toString(), modelId, cascade, dropProtectedData);
    }

    /** Executes or resumes one deletion. Retries must use the same value policy. */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId, @NonNull Object modelId, @NonNull ModelDeletionCascade cascade,
            boolean dropProtectedData) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Explicit protected value policy is not supported"));
    }

    /**
     * Hard-deletes exactly one model.
     * <p>
     * Passing {@link ModelDeletionCascade#DESCENDANTS} without a confirmed plan is rejected. Use
     * {@link #deleteModel(ModelDeletionPlan)} for descendant cascades.
     */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Independent model hard deletion is not supported by this repository"));
    }

    /**
     * Executes or resumes an exact-model hard deletion using an explicit durable idempotency key.
     * Descendant deletion still requires a confirmed plan.
     */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId,
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Independent model hard deletion is not supported by this repository"));
    }

    /**
     * Executes a previously confirmed hard-deletion plan with a new durable idempotency key.
     */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull ModelDeletionPlan plan) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Independent model hard deletion is not supported by this repository"));
    }

    /**
     * Executes or resumes a confirmed plan using an explicit durable idempotency key.
     */
    default CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId,
            @NonNull ModelDeletionPlan plan) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Independent model hard deletion is not supported by this repository"));
    }

    /**
     * Verifies and adopts every legacy staged direct Model migration known to this application.
     * Current published-event replay writes directly to the configured collections and needs no adoption.
     * Materialized Graph projections declared by the application are rebuilt after every staged document has been
     * adopted. The accepted normalized source remains isolated from later staging until the first ordinary Model write,
     * so another legacy boundary can be re-adopted without exposing unverified state. Repeating the operation is also a
     * safe way to resume projection rebuilds after a failure.
     *
     * @return the number of staged Model documents adopted by this invocation
     * @see io.fluxzero.sdk.configuration.PublishedEventModelMigration
     */
    default CompletableFuture<Integer> adoptModelMigrations() {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Model migration adoption is not supported by this repository"));
    }

    /**
     * Coordinates legacy-event Model and Graph reads with a published-event migration consumer.
     *
     * <p>A mapped event remains a single ordinary Model read. Only when an event boundary had to fall back to current
     * state does the repository wait for the durable migration-consumer position and retry the exact same read. If the
     * consumer has processed the event but no mapping becomes visible, the read fails instead of exposing stale or
     * future state.</p>
     *
     * @param migrationName stable consumer name used by {@link
     *                      io.fluxzero.sdk.configuration.PublishedEventModelMigration}
     * @return this repository
     */
    default ModelRepository followPublishedEventMigration(
            @NonNull String migrationName) {
        return followPublishedEventMigration(
                migrationName, Duration.ofSeconds(30));
    }

    /**
     * Coordinates legacy-event reads with a migration consumer using a bounded wait before normal handler retry takes
     * over.
     *
     * @param migrationName stable durable migration-consumer name
     * @param maxWait maximum time one read waits for the migration consumer to reach its event
     * @return this repository
     */
    default ModelRepository followPublishedEventMigration(
            @NonNull String migrationName,
            @NonNull Duration maxWait) {
        throw new UnsupportedOperationException(
                "Published-event migration coordination is not supported by this repository");
    }

    /**
     * Registers the graph projection declared by the supplied model type.
     *
     * @param modelType model carrying an enabled graph projection
     * @param rebuild whether all current roots should be scanned even if the definition is unchanged
     */
    default CompletableFuture<ModelGraphProjectionStatus>
            registerGraphProjection(
                    @NonNull Class<?> modelType,
                    boolean rebuild) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Materialized model graph projections are not supported by this repository"));
    }

    /**
     * Registers a changed graph definition and rebuilds all current roots.
     */
    default CompletableFuture<ModelGraphProjectionStatus>
            registerGraphProjection(
                    @NonNull Class<?> modelType) {
        return registerGraphProjection(
                modelType, true);
    }

    /**
     * Returns current graph-projection freshness for the supplied model type.
     */
    default ModelGraphProjectionStatus
            graphProjectionStatus(
                    @NonNull Class<?> modelType) {
        throw new UnsupportedOperationException(
                "Materialized model graph projections are not supported by this repository");
    }

    /**
     * Reconstructs a model and every related descendant at one state boundary. Pathless relationships participate in
     * typed traversal but remain absent from serialized graph documents.
     * Changes by earlier messages in the same ordered tracking segment are included: a handler waits for them. Use
     * {@link #loadGraphAt(Id, long)} when an exact durable historical boundary is required.
     */
    default <T> Graph<T> loadGraph(@NonNull Id<T> rootId) {
        return loadGraph(
                EntityMetadata.of(rootId.getType()).repositoryId(rootId),
                rootId.getType(), Graph.Options.DEFAULT);
    }

    /**
     * Reconstructs a model graph at an inclusive historical model-state boundary.
     */
    default <T> Graph<T> loadGraphAt(
            @NonNull Id<T> rootId,
            long stateIndex) {
        return loadGraphAt(
                rootId, stateIndex,
                Graph.Options.DEFAULT);
    }

    /**
     * Reconstructs a model graph at an inclusive historical model-state boundary with optional caller-imposed limits.
     */
    default <T> Graph<T> loadGraphAt(
            @NonNull Id<T> rootId,
            long stateIndex,
            @NonNull Graph.Options options) {
        return loadGraphAt(
                EntityMetadata.of(rootId.getType()).repositoryId(rootId), rootId.getType(),
                stateIndex, options);
    }

    /**
     * Reconstructs a model graph using exact persisted identity, root type, and optional caller-imposed limits.
     * Changes by earlier messages in the same ordered tracking segment are included: a handler waits for them.
     */
    default <T> Graph<T> loadGraph(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            @NonNull Graph.Options options) {
        return loadGraph(
                rootId, rootType,
                ModelReadBoundary.current(), options);
    }

    /**
     * Reconstructs one model graph at the supplied current, state, commit, event, or before boundary.
     */
    default <T> Graph<T> loadGraph(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            @NonNull ModelReadBoundary boundary,
            @NonNull Graph.Options options) {
        throw new UnsupportedOperationException(
                "Independent model graph reconstruction is not supported by this repository");
    }

    /**
     * Reconstructs a model graph using exact persisted identity, root type, an inclusive historical boundary, and
     * optional caller-imposed limits.
     */
    default <T> Graph<T> loadGraphAt(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            long stateIndex,
            @NonNull Graph.Options options) {
        return loadGraph(
                rootId, rootType,
                ModelReadBoundary.state(stateIndex, false), options);
    }

    /**
     * Reconstructs the model graph that was current immediately before an opaque state boundary.
     */
    default <T> Graph<T> loadGraphBefore(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            long stateIndex,
            @NonNull Graph.Options options) {
        return loadGraph(
                rootId, rootType,
                ModelReadBoundary.state(stateIndex, false).asBefore(), options);
    }

}
