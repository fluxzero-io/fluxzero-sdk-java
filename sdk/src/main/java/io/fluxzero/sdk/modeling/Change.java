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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import lombok.AccessLevel;
import lombok.Builder;

import java.lang.reflect.Executable;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static io.fluxzero.common.ObjectUtils.memoize;

/**
 * One immutable model mutation outcome consumed by commit preparation, with an optional lazy cascade before-value.
 *
 * <p>This type is public only so the repository package can consume the canonical internal value directly; it is not
 * a supported application extension point.</p>
 */
@Builder(toBuilder = true, access = AccessLevel.PRIVATE)
public record Change(
        String modelId, Class<?> modelType,
        long beforeSequenceNumber,
        Object before, Object after, Executable handler,
        UnaryOperator<Entity<?>> directReplay, boolean cascadedDeletion,
        EntityMetadata metadata,
        ModelConflictPolicy conflictPolicy,
        AncestorValidation ancestorValidation,
        GraphProjectionCompletion graphProjectionCompletion,
        boolean active, boolean storeEvent, boolean publishEvent,
        boolean updateState, boolean deadlineOnly, java.util.Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines,
        boolean storeOutcome) {

    public Change {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(modelType, "modelType");
        Objects.requireNonNull(metadata, "metadata");
    }

    /** Returns the previous value, resolving a cascade's pinned value only on use. */
    @Override
    public Object before() {
        return before instanceof LazyBefore lazy ? lazy.value().get() : before;
    }

    /** Presence at this logical substep, independent of value materialization. */
    public boolean existedBefore() {
        return before instanceof LazyBefore lazy ? lazy.present() : before != null;
    }

    /** Previous concrete type without requiring a lazy cascade value. */
    public Class<?> beforeType() {
        return before instanceof LazyBefore || before == null ? modelType : before.getClass();
    }

    /** Alias release is a value consumer only for Models that declare aliases. */
    public List<String> beforeAliases() {
        EntityMetadata concrete = EntityMetadata.of(beforeType());
        return concrete.hasAliases() ? concrete.aliases(before()) : List.of();
    }

    /** The parents that get or lose this Model as a child. A deletion by a parent is not resolved for it. */
    Set<String> changedParents() {
        Object known = before instanceof LazyBefore ? null : before;
        if (EntityMetadata.sameParents(known, after)) { return Set.of(); }
        Set<String> result = new HashSet<>();
        for (Object value : Arrays.asList(known, after)) {
            if (value != null) {
                EntityMetadata.of(value.getClass()).parentRelationships(modelId, value)
                        .forEach(parent -> result.add(parent.parentId()));
            }
        }
        return result;
    }

    /** The aliases that this Model gets or releases. */
    Set<String> changedAliases() {
        Set<String> result = new HashSet<>(beforeAliases());
        EntityMetadata concrete = after == null ? null : EntityMetadata.of(after.getClass());
        if (concrete != null && concrete.hasAliases()) {
            for (String alias : concrete.aliases(after)) {
                if (!result.remove(alias)) { result.add(alias); }
            }
        }
        return result;
    }

    static Change cascaded(String id, Class<?> type, long sequence, boolean present,
                           Supplier<?> value) {
        return applied(id, type, sequence,
                new LazyBefore(present, memoize(value)), null, null, null, true);
    }

    private record LazyBefore(boolean present, Supplier<?> value) {}

    static Change applied(
            String modelId, Class<?> modelType,
            long beforeSequenceNumber,
            Object before, Object after, Executable handler,
            UnaryOperator<Entity<?>> directReplay, boolean cascadedDeletion) {
        return applied(
                modelId, modelType, beforeSequenceNumber,
                before, after, handler, directReplay, cascadedDeletion,
                MutationPlan.EffectOverrides.of(handler));
    }

    static Change applied(
            String modelId, Class<?> modelType,
            long beforeSequenceNumber,
            Object before, Object after, Executable handler,
            UnaryOperator<Entity<?>> directReplay, boolean cascadedDeletion,
            MutationPlan.EffectOverrides overrides) {
        return resolved(
                modelId, modelType,
                beforeSequenceNumber,
                before, after, handler, directReplay, cascadedDeletion, overrides);
    }

    GraphMutation forRebase() {
        if (directReplay == null) {
            throw new IllegalStateException("Only a direct Graph mutation has a replay operation");
        }
        return new GraphMutation(modelId, modelType, null, null, false, null, directReplay);
    }

    static Change resolve(GraphMutation mutation, Entity<?> target, Object resolvedAfter) {
        Objects.requireNonNull(target, "target");
        Object value = resolvedAfter == null ? target.get() : resolvedAfter;
        return resolved(
                mutation.modelId(), Graphs.modelType(mutation.modelType(), value),
                target instanceof ModelRoot<?> root ? root.sequenceNumber() : -1L,
                target.get(), resolvedAfter, null, mutation.replay(), false,
                MutationPlan.EffectOverrides.of(null));
    }

    Change then(Change addition) {
        if (!directMutation() || !addition.directMutation()) {
            throw new IllegalStateException("Only direct Graph changes can be combined");
        }
        if (!modelType.isAssignableFrom(addition.modelType)) {
            throw new IllegalStateException(
                    "Graph changes target repository id '%s' as both %s and %s"
                            .formatted(addition.modelId, modelType.getName(),
                                       addition.modelType.getName()));
        }
        UnaryOperator<Entity<?>> combined = current ->
                addition.directReplay.apply(directReplay.apply(current));
        return applied(modelId, addition.modelType,
                       beforeSequenceNumber,
                       before, addition.after, addition.handler,
                       combined, addition.cascadedDeletion);
    }

    /** Whether this makes a new revision of its Model. An event that is only published does not. */
    boolean revises() { return storeEvent || updateState; }

    /**
     * Returns a copy with the supplied event-storage, publication, and state-update effects, preserving the
     * remaining transition information.
     */
    public Change withEffects(
            boolean storeEvent, boolean publishEvent,
            boolean updateState) {
        return toBuilder().storeEvent(storeEvent).publishEvent(publishEvent).updateState(updateState).build();
    }

    /** Attaches the complete SDK-computed metadata for this exact revision. */
    public Change withDeadlines(java.util.Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> value) {
        return toBuilder().deadlines(value == null ? null : java.util.Map.copyOf(value)).build();
    }

    /** Marks a revision whose sole purpose is retaining computed deadline metadata. */
    Change asDeadlineUpdate() {
        return toBuilder().conflictPolicy(configuration().conflictPolicy()).deadlineOnly(true).build();
    }

    /** Stores the resulting value with the event, because a rebuild cannot be trusted to repeat this change. */
    Change withStoredOutcome() {
        return toBuilder().storeOutcome(true).build();
    }

    /** Whether this change originated from a direct graph mutation rather than a model handler. */
    public boolean directMutation() {
        return directReplay != null;
    }

    /** A checked replacement always writes a revision, even if its value compares equal. */
    Change checkedReplacement() {
        return toBuilder().cascadedDeletion(false).conflictPolicy(ModelConflictPolicy.FAIL).active(true)
                .storeEvent(configuration().eventSourced()).publishEvent(false).updateState(true).build();
    }

    /**
     * Rejects an active event-sourced state change that does not store its reconstructing event, throwing {@link
     * IllegalStateException}.
     */
    public void validate() {
        if (active && configuration().eventSourced() && updateState && !storeEvent) {
            throw new IllegalStateException(
                    "Event-sourced model %s cannot change through %s without storing its reconstructing event. "
                            .formatted(modelType.getName(), handler == null
                                    ? "a direct graph change" : handler.toGenericString())
                    + "Use STORE_ONLY or STORE_AND_PUBLISH, make the model document-loaded, or publish a no-op event.");
        }
    }

    private static Change resolved(
            String modelId, Class<?> declaredType,
            long beforeSequenceNumber,
            Object before, Object after, Executable handler,
            UnaryOperator<Entity<?>> directReplay, boolean cascadedDeletion,
            MutationPlan.EffectOverrides overrides) {
        Class<?> effectiveType = EntityMetadata.of(declaredType).isModel()
                ? declaredType : after != null ? after.getClass()
                        : before != null ? before.getClass() : declaredType;
        EntityMetadata metadata = EntityMetadata.of(effectiveType);
        EntityMetadata.TransitionSettings settings =
                metadata.rootConfiguration().orElseThrow(() -> new IllegalStateException(
                                effectiveType.getName() + " is not an independent model"))
                        .transitionSettings(
                        overrides.publication(), overrides.strategy(),
                        overrides.conflict());
        EntityMetadata.TransitionDecision decision = settings.decide(
                cascadedDeletion || settings.forceModified() || ModelValue.changed(before, after),
                cascadedDeletion, true);
        return new Change(
                modelId, declaredType,
                beforeSequenceNumber,
                before, after, handler, directReplay, cascadedDeletion,
                metadata, settings.conflict(), overrides.ancestorValidation(),
                overrides.graphProjectionCompletion(),
                decision.active(), decision.storeEvent(),
                decision.publishEvent(), decision.updateState(), false, null, false);
    }

    /**
     * Returns the root configuration from this change's entity metadata; fails if the metadata has no root
     * configuration.
     */
    public EntityMetadata.RootConfiguration configuration() {
        return metadata.rootConfiguration().orElseThrow();
    }
}
