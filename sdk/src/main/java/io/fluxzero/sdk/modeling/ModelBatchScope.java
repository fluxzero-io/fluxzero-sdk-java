/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.client.ModelCommitBatchingClient;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.handling.Invocation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.unwrapException;

/**
 * One message-batch-local model scope for read-your-writes, exact dependencies and commit release.
 * Pending values stay visible only within their repository family, namespace, routing segment and message position. Reading one registers its
 * producing entry as a predecessor; successful or failed entries immediately yield to authoritative storage.
 */
public final class ModelBatchScope {
    private static final Object RESOURCE_KEY = ModelBatchScope.class;
    private static final String APPLICATION_NAMESPACE = "\u0000";
    private static final ThreadLocal<CommitCoordination> currentDependency =
            ThreadLocalContext.create();

    private final ConcurrentHashMap<ModelKey, ConcurrentLinkedDeque<PendingValue>> values =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Batch> batches = new ConcurrentHashMap<>();

    private ModelBatchScope() {
    }

    static void stage(
            String namespace,
            CommitAttempt evaluation,
            CommitCoordination producer) {
        stage(namespace, evaluation, producer, producer == null ? null : producer.repositoryOwner);
    }

    static void stageOwned(Object repositoryOwner, String namespace, CommitAttempt evaluation) {
        stage(namespace, evaluation, null, repositoryOwner);
    }

    private static void stage(String namespace, CommitAttempt evaluation, CommitCoordination producer,
                              Object repositoryOwner) {
        int position = DeserializingMessage.getMessageBatchIndex();
        if (position < 0 || evaluation.transitions().isEmpty()) {
            return;
        }
        ModelBatchScope scope = DeserializingMessage.computeForMessageBatchIfAbsent(
                RESOURCE_KEY, ignored -> new ModelBatchScope());
        if (scope == null) {
            return;
        }
        if (producer != null) {
            evaluation.steps().forEach(step ->
                    step.message().putContext(CommitCoordination.class, producer));
        }
        Map<String, Change> first = new HashMap<>();
        Map<String, Change> last = new LinkedHashMap<>();
        evaluation.transitions().forEach(transition -> {
            first.putIfAbsent(transition.modelId(), transition);
            last.put(transition.modelId(), transition);
        });
        int segment = currentSegment();
        String effectiveNamespace = normalize(namespace);
        last.forEach((modelId, transition) -> {
            Change initial = first.get(modelId);
            Object value = transition.after();
            Class<?> type = value != null ? value.getClass() : initial.beforeType();
            scope.stageModel(
                    repositoryOwner, producer,
                    effectiveNamespace, modelId, type, initial.existedBefore(), initial.beforeAliases(), value,
                    initial.beforeSequenceNumber(), position, segment, evaluation.transitions());
        });
    }

    static void stage(
            String namespace,
            CommitAttempt evaluation) {
        stage(namespace, evaluation, null);
    }

    static void stage(String namespace, CommitCoordination producer) {
        stage(namespace, producer.attempt(), producer);
    }

    static <T> T withDependency(CommitCoordination dependency, Supplier<T> action) {
        CommitCoordination previous = currentDependency.get();
        try {
            if (dependency == null) {
                currentDependency.remove();
            } else {
                currentDependency.set(dependency);
            }
            return action.get();
        } finally {
            if (previous == null) {
                currentDependency.remove();
            } else {
                currentDependency.set(previous);
            }
        }
    }

    static boolean canReevaluate(Throwable failure) {
        Throwable cause = unwrapException(failure);
        return !(cause instanceof Error || cause instanceof java.util.concurrent.CancellationException
                 || cause instanceof InterruptedException
                 || cause instanceof ModelCommitConflictException conflict && conflict.getReadConflict() != null);
    }

    /** Whether commits with this policy are ordered by what they read and write, instead of finishing with their handler. */
    static boolean coordinates(ModelCommitPolicy policy) {
        return policy.commitAfterBatch() || policy.awaitAfterBatch();
    }

    static CommitCoordination register(
            Object key, DeserializingMessage message,
            ModelCommitPolicy policy, BatchLifecycle lifecycle) {
        return register(key, message, policy, lifecycle, false);
    }

    static CommitCoordination registerAsync(
            Object key, DeserializingMessage message,
            ModelCommitPolicy policy, BatchLifecycle lifecycle) {
        return register(key, message, policy, lifecycle, true);
    }

    private static CommitCoordination register(
            Object key, DeserializingMessage message,
            ModelCommitPolicy policy, BatchLifecycle lifecycle, boolean asynchronous) {
        if (policy == null || DeserializingMessage.getCurrent() == null || !coordinates(policy)) {
            return CommitCoordination.direct();
        }
        ModelBatchScope scope = DeserializingMessage.computeForMessageBatchIfAbsent(
                RESOURCE_KEY, ignored -> new ModelBatchScope());
        if (scope == null) {
            return CommitCoordination.direct();
        }
        Batch batch = scope.batches.computeIfAbsent(key, ignored -> {
            Batch created = new Batch(lifecycle);
            DeserializingMessage.whenBatchCompletes(created::close);
            return created;
        });
        return batch.register(policy, namespace(message), asynchronous);
    }

    static String namespace(DeserializingMessage message) {
        DeserializingMessage current = DeserializingMessage.getCurrent();
        return io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace(current == null ? message : current);
    }

    /**
     * Releases the pending Model commit attached to the current message and returns its existing completion. A context
     * without pending changes completes immediately and never opens transport.
     * Required predecessor commits are released and their pending transport is flushed before awaiting durability.
     */
    public static CompletableFuture<Void> commitCurrent() {
        DeserializingMessage message = DeserializingMessage.getCurrent();
        CommitCoordination current = message == null ? null
                : message.getContext(CommitCoordination.class).orElse(null);
        return current == null ? CommitCoordination.COMPLETED : current.commitCurrent();
    }

    /** Overlays a durable direct load with the newest pending model or alias visible to the current message. */
    public static <T> Entity<T> overlayCurrent(
            String namespace,
            String requestedId,
            Class<T> requestedType,
            Entity<T> durable) {
        return overlayCurrent(namespace, requestedId, requestedType, durable, null);
    }

    /** Overlays only pending values produced by this repository family. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <T> Entity<T> overlayCurrent(String namespace, String requestedId, Class<T> requestedType,
                                               Entity<T> durable, Object repositoryOwner) {
        ModelBatchScope scope = current();
        PendingValue lookup = scope == null ? null : scope.lookup(namespace, requestedId, false, repositoryOwner);
        if (lookup == null
            || !lookup.modelId().equals(requestedId) && durable.isPresent()
               && requestedId.equals(String.valueOf(durable.id()))) {
            return durable;
        }
        Object stagedValue = lookup.value();
        Class<?> actualType = stagedValue != null ? stagedValue.getClass()
                : durable.isPresent() ? durable.type() : lookup.type();
        if (!Object.class.equals(requestedType)
            && !requestedType.isAssignableFrom(actualType)) {
            return durable;
        }
        String id = lookup.removed() ? requestedId : lookup.modelId();
        Entity<T> result = durable instanceof ImmutableEntity<?> immutable
                ? (Entity<T>) immutable.toBuilder()
                        .id(id).type((Class) actualType)
                        .idProperty(EntityMetadata.of(actualType).entityIdName())
                        .value(lookup.removed() ? null : stagedValue).build()
                : (Entity<T>) ImmutableModelRoot.initial(
                        id, (Class) actualType, EntityMetadata.of(actualType).entityIdName(),
                        lookup.removed() ? null : stagedValue);
        return result instanceof ImmutableModelRoot<T> root ? root.withRelationshipChange(
                lookup.removed() ? RelationshipChange.NONE : lookup.relationships()) : result;
    }

    /** Overlays pending exact values without changing the durable context's pinned state boundary. */
    public static CommitAttempt overlayCurrent(
            String namespace,
            CommitAttempt durable) {
        return overlayCurrent(namespace, durable, null);
    }

    /** Overlays only pending values produced by this repository family at the durable boundary. */
    public static CommitAttempt overlayCurrent(String namespace, CommitAttempt durable, Object repositoryOwner) {
        return durable.withPending(currentValues(namespace, durable.modelIds(), repositoryOwner));
    }

    /** Returns pending exact values visible to the current message, in message order. */
    public static Map<String, Entity<?>> currentValues(String namespace) {
        return currentValues(namespace, (Object) null);
    }

    /** Returns pending values from this repository family only. */
    public static Map<String, Entity<?>> currentValues(String namespace, Object repositoryOwner) {
        List<Map.Entry<ModelKey, PendingValue>> entries = visiblePendingValues(namespace, repositoryOwner);
        if (entries.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        entries.forEach(entry -> {
            PendingValue candidate = entry.getValue();
            dependOn(candidate);
            result.put(entry.getKey().modelId(), stagedEntity(candidate));
        });
        return result.isEmpty() ? Map.of() : Collections.unmodifiableMap(result);
    }

    /** Captures pending state without making uninspected Models commit dependencies. */
    public static Snapshot snapshot(String namespace) {
        return snapshot(namespace, null);
    }

    /** Captures pending state belonging to the supplied repository-family identity. */
    public static Snapshot snapshot(String namespace, Object repositoryOwner) {
        List<Map.Entry<ModelKey, PendingValue>> entries = visiblePendingValues(namespace, repositoryOwner);
        if (entries.isEmpty()) {
            return Snapshot.EMPTY;
        }
        LinkedHashMap<String, PendingValue> pending = new LinkedHashMap<>();
        entries.forEach(entry -> pending.put(entry.getKey().modelId(), entry.getValue()));
        return new Snapshot(pending);
    }

    /** Frozen batch overlay. Dependencies are acquired only when the snapshot is inspected. */
    public static final class Snapshot {
        public static final Snapshot EMPTY = new Snapshot(Map.of());
        private final Map<String, PendingValue> pending;
        private final Map<String, Entity<?>> values;

        private Snapshot(Map<String, PendingValue> pending) {
            this.pending = Collections.unmodifiableMap(new LinkedHashMap<>(pending));
            LinkedHashMap<String, Entity<?>> values = new LinkedHashMap<>();
            pending.forEach((id, value) -> values.put(id, stagedEntity(value)));
            this.values = Collections.unmodifiableMap(values);
        }

        private Snapshot(Snapshot source, Map<String, Entity<?>> overrides) {
            pending = source.pending;
            LinkedHashMap<String, Entity<?>> combined = new LinkedHashMap<>(source.values);
            combined.putAll(overrides);
            values = Collections.unmodifiableMap(combined);
        }

        /** Adds an active attempt's immutable values while preserving dependencies on earlier batch writes. */
        public Snapshot withValues(Map<String, Entity<?>> overrides) {
            return overrides.isEmpty() ? this : new Snapshot(this, overrides);
        }

        private void dependOn(String id) {
            PendingValue value = pending.get(id);
            if (value != null) { ModelBatchScope.dependOn(value); }
        }

        /** Returns captured exact values without registering reads. */
        public Map<String, Entity<?>> values() { return values; }

        /** Records the pending writes inspected while composing relationship metadata. */
        public void readRelationships() { pending.values().forEach(ModelBatchScope::dependOn); }

        /** Resolves one exact identity or alias against the snapshot, preserving exact-ID precedence. */
        public Entity<?> overlay(String requestedId, Class<?> type, Entity<?> durable) {
            Entity<?> exact = values.get(requestedId);
            if (exact != null && type.isAssignableFrom(exact.type())) {
                dependOn(requestedId);
                return exact;
            }
            Entity<?> overlay = overlayIdentity(requestedId, type, String.valueOf(durable.id()),
                                                 exact == null && (durable.isPresent() || durable.sequenceNumber() >= 0L));
            return overlay == null ? durable : overlay;
        }

        /** Returns a pending exact identity override with its dependency, without inspecting aliases. */
        public Entity<?> overlayExactIdentity(String modelId, Class<?> type) {
            Entity<?> match = values.get(modelId);
            if (match != null && type.isAssignableFrom(match.type())) {
                dependOn(modelId);
                return match;
            }
            return null;
        }

        /**
         * Returns a pending identity override, or null to retain the durable identity. Presence comes from the head,
         * not a fabricated empty value, so an existing exact ID still takes precedence over pending aliases.
         */
        public Entity<?> overlayIdentity(String requestedId, Class<?> type, String durableId, boolean durablePresent) {
            Entity<?> match = values.get(requestedId);
            if (match == null && durablePresent && requestedId.equals(durableId)) {
                return null;
            }
            if (match == null) {
                for (Entity<?> candidate : values.values()) {
                    if (type.isAssignableFrom(candidate.type()) && aliases(candidate.get(), candidate.type()).contains(requestedId)) {
                        match = candidate;
                    }
                }
            }
            if (match != null && type.isAssignableFrom(match.type())) {
                dependOn(match.id().toString());
                return match;
            }
            Entity<?> owner = values.get(durableId);
            if (owner != null && !requestedId.equals(owner.id().toString()) && type.isAssignableFrom(owner.type())) {
                dependOn(durableId);
                return ImmutableModelRoot.initial(requestedId, type, EntityMetadata.of(type).entityIdName(), null);
            }
            return null;
        }
    }

    private static List<Map.Entry<ModelKey, PendingValue>> visiblePendingValues(String namespace, Object repositoryOwner) {
        ModelBatchScope scope = current();
        int position = DeserializingMessage.getMessageBatchIndex();
        if (scope == null || position < 0) {
            return List.of();
        }
        String effectiveNamespace = normalize(namespace);
        List<Map.Entry<ModelKey, PendingValue>> visible = new ArrayList<>();
        scope.values.forEach((key, candidates) -> {
            PendingValue candidate = key.repositoryOwner() == repositoryOwner && key.namespace().equals(effectiveNamespace)
                    ? visible(candidates, key.modelId(), position, true) : null;
            if (candidate != null && status(candidate) == Status.PENDING) {
                visible.add(Map.entry(key, candidate));
            }
        });
        visible.sort(Comparator
                .comparingInt((Map.Entry<ModelKey, PendingValue> entry) ->
                        entry.getValue().position())
                .thenComparing(entry -> entry.getKey().modelId()));
        return visible;
    }

    /** Returns one pending exact value; aliases are deliberately not resolved. */
    public static Entity<?> currentValue(String namespace, String modelId) {
        return currentValue(namespace, modelId, null);
    }

    /** Returns an exact pending value from this repository family only. */
    public static Entity<?> currentValue(String namespace, String modelId, Object repositoryOwner) {
        ModelBatchScope scope = current();
        PendingValue value = scope == null ? null : scope.lookup(namespace, modelId, true, repositoryOwner);
        return value == null ? null : stagedEntity(value);
    }

    /** Returns the pending values needed to reconstruct one resolved context, including ancestor dependencies. */
    public static Map<String, Entity<?>> currentValues(
            String namespace,
            MutationPlan.Resolution resolution) {
        return currentValues(namespace, resolution, null);
    }

    /** Resolves the pending context and ancestor dependencies within this repository family only. */
    public static Map<String, Entity<?>> currentValues(String namespace, MutationPlan.Resolution resolution,
                                                   Object repositoryOwner) {
        ModelBatchScope scope = current();
        if (scope == null) {
            return Map.of();
        }
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        int position = DeserializingMessage.getMessageBatchIndex();
        String effectiveNamespace = normalize(namespace);
        if (resolution.hasAncestorDependencies()) {
            scope.values.forEach((key, candidates) -> {
                PendingValue candidate = key.repositoryOwner() == repositoryOwner && key.namespace().equals(effectiveNamespace)
                        ? visible(candidates, key.modelId(), position, true) : null;
                if (candidate != null && status(candidate) != Status.FAILURE
                    && resolution.ancestorDependencies().stream().anyMatch(dependency ->
                            EntityMetadata.compatibleTypes(
                                    dependency.modelType(), candidate.type()))) {
                    dependOn(candidate);
                    result.put(key.modelId(), stagedEntity(candidate));
                }
            });
        }
        List<String> pending = new ArrayList<>();
        resolution.models().forEach(target -> pending.add(target.modelId()));
        for (int index = 0; index < pending.size(); index++) {
            PendingValue value = scope.lookup(namespace, pending.get(index), true, repositoryOwner);
            String modelId = pending.get(index);
            if (value == null || result.containsKey(modelId)) {
                continue;
            }
            Object stagedValue = value.value();
            result.put(modelId, stagedEntity(value));
            if (stagedValue != null) {
                EntityMetadata.validate(stagedValue.getClass())
                        .parentRelationships(modelId, stagedValue)
                        .forEach(relationship -> pending.add(relationship.parentId()));
            }
        }
        return immutable(result);
    }

    static Map<String, Entity<?>> currentValues(
            String namespace,
            Collection<String> modelIds) {
        return currentValues(namespace, modelIds, null);
    }

    static Map<String, Entity<?>> currentValues(String namespace, Collection<String> modelIds, Object repositoryOwner) {
        ModelBatchScope scope = current();
        if (scope == null) {
            return Map.of();
        }
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        modelIds.forEach(modelId -> {
            PendingValue value = scope.lookup(namespace, modelId, true, repositoryOwner);
            if (value != null) {
                result.put(modelId, stagedEntity(value));
            }
        });
        return immutable(result);
    }

    private void stageModel(
            Object repositoryOwner, CommitCoordination producer,
            String namespace,
            String modelId,
            Class<?> modelType,
            boolean before,
            List<String> previousAliases,
            Object after,
            long sequenceNumber,
            int position,
            int segment,
            List<Change> changes) {
        ConcurrentLinkedDeque<PendingValue> exact = candidates(repositoryOwner, namespace, modelId);
        Set<String> beforeAliases = previousAliases == null ? Set.of() : Set.copyOf(previousAliases);
        Set<String> afterAliases = aliases(after, modelType);
        PendingValue replaced = replaced(exact, modelId, position, segment);
        RelationshipChange relationships = replaced == null ? RelationshipChange.NONE : replaced.relationships();
        for (Change change : changes) {
            if (change.modelId().equals(modelId)) { relationships = relationships.then(change); }
        }
        PendingValue value = new PendingValue(
                producer, modelId, modelType, after,
                replaced == null ? before : replaced.existedBefore(), relationships.committed(), sequenceNumber,
                position, segment, false);
        exact.addFirst(value);
        beforeAliases.stream().filter(alias -> !alias.equals(modelId) && !afterAliases.contains(alias))
                .forEach(alias -> candidates(repositoryOwner, namespace, alias).addFirst(value.removedAlias()));
        afterAliases.stream().filter(alias -> !alias.equals(modelId)).forEach(alias -> {
            if (producer != null && !beforeAliases.contains(alias)) {
                // Storage refuses this alias until an earlier update in the batch has released it.
                withDependency(producer, () -> lookup(namespace, alias, false, repositoryOwner));
            }
            candidates(repositoryOwner, namespace, alias).addFirst(value);
        });
    }

    private ConcurrentLinkedDeque<PendingValue> candidates(
            Object repositoryOwner, String namespace,
            String modelId) {
        return values.computeIfAbsent(
                new ModelKey(repositoryOwner, namespace, modelId),
                ignored -> new ConcurrentLinkedDeque<>());
    }

    private PendingValue lookup(String namespace, String id, boolean exactOnly, Object repositoryOwner) {
        int position = DeserializingMessage.getMessageBatchIndex();
        if (position < 0) {
            return null;
        }
        ConcurrentLinkedDeque<PendingValue> candidates = values.get(
                new ModelKey(repositoryOwner, normalize(namespace), id));
        PendingValue candidate = visible(candidates, id, position, true);
        if (candidate == null && !exactOnly) {
            candidate = visible(candidates, id, position, false);
        }
        if (candidate == null || status(candidate) == Status.SUCCESS) {
            return null;
        }
        dependOn(candidate);
        return candidate;
    }

    private static PendingValue visible(
            Collection<PendingValue> candidates,
            String requestedId,
            int position,
            boolean exactOnly) {
        if (candidates == null) {
            return null;
        }
        CommitCoordination consumer = currentDependency.get();
        int segment = currentSegment();
        PendingValue result = null;
        for (PendingValue candidate : candidates) {
            if (candidate.position() > position
                || exactOnly && !candidate.modelId().equals(requestedId)
                || candidate.segment() != segment
                || status(candidate) == Status.FAILURE
                || consumer != null && (consumer == candidate.producer()
                                        || candidate.position() == position && consumer.precedes(candidate.producer()))) {
                continue;
            }
            if (result == null || candidate.position() > result.position()) {
                result = candidate;
            }
        }
        return result;
    }

    private static void dependOn(PendingValue producer) {
        if (producer == null || producer.producer() == null) {
            return;
        }
        CommitCoordination owner = producer.producer();
        CommitCoordination consumer = currentDependency.get();
        if (consumer != null) {
            if (consumer != owner) {
                // A model mutation is reevaluated after its predecessors settle. Its tentative
                // read orders that reevaluation; it must not inherit another command's rejection.
                consumer.ordersAfter(owner);
            }
        } else if (DeserializingMessage.getCurrent() != null) {
            Invocation.awaitBeforeResultPublication(
                    DeserializingMessage.getCurrent(), owner.attempt().completion());
        }
    }

    private static Status status(PendingValue candidate) {
        if (candidate.producer() == null) {
            return Status.PENDING;
        }
        CompletableFuture<?> completion = candidate.producer().attempt().completion();
        if (!completion.isDone()) {
            return Status.PENDING;
        }
        return completion.isCompletedExceptionally() || completion.isCancelled()
                ? Status.FAILURE : Status.SUCCESS;
    }

    /** The value of an earlier message that is not stored yet and that a new value replaces, or null. */
    private static PendingValue replaced(
            Collection<PendingValue> candidates,
            String modelId,
            int position,
            int segment) {
        PendingValue previous = visible(candidates, modelId, position, true);
        return previous != null && previous.segment() == segment
               && status(previous) == Status.PENDING ? previous : null;
    }

    private static Set<String> aliases(Object value, Class<?> type) {
        if (value == null || Object.class.equals(type)) {
            return Set.of();
        }
        List<String> aliases = EntityMetadata.validate(type).aliases(value);
        return aliases == null || aliases.isEmpty() ? Set.of() : Set.copyOf(aliases);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Entity<?> stagedEntity(
            PendingValue value) {
        Class<?> type = value.type();
        return ImmutableModelRoot.staged(
                value.modelId(), (Class<Object>) type,
                EntityMetadata.validate(type).entityId().orElseThrow().name(), value.value(),
                value.existedBefore() ? Math.max(0L, value.sequenceNumber()) : -1L)
                .withRelationshipChange(value.relationships());
    }

    static boolean existedBefore(Entity<?> entity) {
        return entity instanceof PersistedRoot<?> root && root.sequenceNumber() >= 0L;
    }

    private static Map<String, Entity<?>> immutable(LinkedHashMap<String, Entity<?>> values) {
        return values.isEmpty() ? Map.of() : Collections.unmodifiableMap(values);
    }

    private static ModelBatchScope current() {
        return DeserializingMessage.getMessageBatchResource(RESOURCE_KEY);
    }

    private static String normalize(String namespace) {
        return namespace == null ? APPLICATION_NAMESPACE : namespace;
    }

    private static int currentSegment() {
        if (DeserializingMessage.getMessageBatchIndex() >= 0) {
            return DeserializingMessage.getMessageBatchSegment();
        }
        DeserializingMessage message = DeserializingMessage.getCurrent();
        Integer segment = message == null ? null : message.getSerializedObject().getSegment();
        return segment == null ? -1 : segment;
    }

    record BatchLifecycle(
            Supplier<ModelCommitBatchingClient.ModelCommitBatch> readyBatch,
            Function<Integer, ModelCommitBatchingClient.ModelCommitBatch> batch) {
    }

    /** Batch-owned coordination for one commit; mutation data and attempt status stay in {@link CommitAttempt}. */
    static final class CommitCoordination implements HandlerInvoker.PreparedInvocation {
        private static final CompletableFuture<Void> COMPLETED = CompletableFuture.completedFuture(null);
        private static final AtomicLong sequence = new AtomicLong();
        private final long number = sequence.getAndIncrement();
        private final CommitAttempt attempt;
        final CompletableFuture<Void> initialized;
        private final CompletableFuture<Void> release;
        final ModelCommitPolicy policy;
        private final Runnable flushBatch;
        private final Batch batch;
        private CompletableFuture<Void> ordered = COMPLETED;
        private String namespace;
        // Set by the owning pipeline before publishing staged values; independent of the ambient application.
        Object repositoryOwner;
        private volatile boolean claimed;
        private volatile boolean cancelled;
        private volatile boolean progressRequested;
        volatile CompletableFuture<Void> handledCompletion;
        // Of the tracked message, also if an interceptor passed on a changed copy or if it sent the message handled here.
        private final Long messageIndex;
        private volatile ConcurrentHashMap<CommitCoordination, Dependency> dependencies;
        private volatile AtomicInteger dependencyVersion;
        volatile Set<String> modelIds;
        volatile ModelCommitBatchingClient.ModelCommitBatch transport;
        volatile int slot = -1;

        private CommitCoordination(CommitAttempt attempt, ModelCommitPolicy policy,
                      CompletableFuture<Void> initialized,
                      CompletableFuture<Void> release, Runnable flushBatch,
                      Batch batch) {
            this.attempt = Objects.requireNonNull(attempt, "attempt");
            this.policy = policy;
            this.initialized = initialized;
            this.release = release;
            this.flushBatch = flushBatch;
            this.batch = batch;
            messageIndex = batch == null ? null : DeserializingMessage.getMessageBatchMessage().getIndex();
        }

        static CommitCoordination direct() {
            return direct(new CommitAttempt());
        }

        static CommitCoordination direct(CommitAttempt attempt) {
            return new CommitCoordination(attempt, null, COMPLETED, COMPLETED, null, null);
        }

        static CommitCoordination batched(
                ModelCommitPolicy policy,
                boolean released,
                Runnable flushBatch,
                Batch batch) {
            return new CommitCoordination(new CommitAttempt(), Objects.requireNonNull(policy),
                             new CompletableFuture<>(),
                             released ? COMPLETED : new CompletableFuture<>(),
                             Objects.requireNonNull(flushBatch),
                             Objects.requireNonNull(batch));
        }

        CommitAttempt attempt() {
            return attempt;
        }

        @Override
        public CompletableFuture<Void> visible() {
            return initialized;
        }

        /**
         * Whether this commit started before the other one. If the same message started both, the other may wait for
         * this one. When this is evaluated again, it can then not wait for the other.
         */
        private boolean precedes(CommitCoordination other) {
            return other != null && number < other.number;
        }

        boolean batched() {
            return policy != null;
        }

        CompletableFuture<Void> commitCurrent() {
            requestProgress(List.of(this));
            return attempt.completionResult();
        }

        private CompletableFuture<?> batchCompletion() {
            // Async invocation can start after batch close. Ownership is installed before execution, so inspect it
            // only after the raw attempt settles. Always await durability, even if handling failed independently.
            return attempt.completion().handle((value, failure) -> {
                if (failure != null && batch.abortFailure != null
                    && (handledCompletion == null || unwrapException(failure) == unwrapException(batch.abortFailure))) {
                    return CompletableFuture.<Void>failedFuture(stopAtMessage(failure));
                }
                return handledCompletion == null ? attempt.completionResult() : handledCompletion;
            }).thenCompose(Function.identity());
        }

        /** The changes of this message were not stored, and no error handler accepted that: tracking has to continue at it. */
        private Throwable stopAtMessage(Throwable abortFailure) {
            String message = "The batch stopped before the changes of message %s were stored".formatted(messageIndex);
            return messageIndex == null ? new IllegalStateException(message, unwrapException(abortFailure))
                    : new BatchProcessingException(message, unwrapException(abortFailure), messageIndex);
        }

        void initialize(Collection<String> ids) {
            modelIds = batched() ? Set.copyOf(ids) : null;
            initialized.complete(null);
            if (batch != null) {
                batch.orderInitialized();
            }
        }

        void ordersAfter(CommitCoordination producer) {
            dependencies().computeIfAbsent(producer, ignored -> {
                dependencyVersion.incrementAndGet();
                return Dependency.PENDING;
            });
        }

        private ConcurrentHashMap<CommitCoordination, Dependency> dependencies() {
            ConcurrentHashMap<CommitCoordination, Dependency> current = dependencies;
            if (current == null) {
                synchronized (this) {
                    if ((current = dependencies) == null) {
                        dependencyVersion = new AtomicInteger();
                        dependencies = current = new ConcurrentHashMap<>();
                    }
                }
            }
            return current;
        }

        boolean hasDependencies() {
            return dependencies != null && !dependencies.isEmpty();
        }

        int dependencyCount() {
            return dependencies == null ? 0 : dependencies.size();
        }

        CompletableFuture<Void> dependenciesComplete() {
            if (!hasDependencies()) {
                return COMPLETED;
            }
            Collection<CommitCoordination> awaited = dependencies.keySet();
            if (!batched() || progressRequested) {
                while (true) {
                    List<CommitCoordination> snapshot = List.copyOf(awaited);
                    List<CommitCoordination> pending = claimDependenciesForProgress(snapshot);
                    if (pending != null) {
                        requestProgress(pending);
                    }
                    // Flush callbacks can discover additional producers. Claim precisely the set
                    // whose futures will be awaited, and repeat if that callback grew the set.
                    if (snapshot.size() == dependencyCount()) {
                        awaited = snapshot;
                        break;
                    }
                }
            }
            return CompletableFuture.allOf(awaited.stream()
                    .map(producer -> producer.attempt.completion().handle((value, failure) -> null))
                    .toArray(CompletableFuture[]::new));
        }

        private List<CommitCoordination> newDependenciesForProgress() {
            ConcurrentHashMap<CommitCoordination, Dependency> current = dependencies;
            return current == null ? null : claimDependenciesForProgress(current.keySet());
        }

        private List<CommitCoordination> claimDependenciesForProgress(Iterable<CommitCoordination> candidates) {
            List<CommitCoordination> pending = null;
            for (CommitCoordination producer : candidates) {
                while (true) {
                    Dependency dependency = dependencies.get(producer);
                    if (dependency == null || dependency.claimed) {
                        break;
                    }
                    if (dependencies.replace(producer, dependency,
                                             Dependency.CLAIMED)) {
                        if (pending == null) {
                            pending = new ArrayList<>();
                        }
                        pending.add(producer);
                        break;
                    }
                }
            }
            return pending;
        }

        private static void requestProgress(Collection<CommitCoordination> roots) {
            ArrayDeque<CommitCoordination> pending = new ArrayDeque<>(roots);
            Set<CommitCoordination> visited = new HashSet<>();
            Set<CommitCoordination> preparedForRelease = new HashSet<>();
            List<CommitCoordination> selected = new ArrayList<>();
            Map<Batch, Batch.Ordering> ordering = new HashMap<>();
            while (!pending.isEmpty()) {
                CommitCoordination entry = pending.removeLast();
                if (!visited.add(entry) || entry.attempt.completion().isDone()) {
                    continue;
                }
                if (entry.batch == null) {
                    entry.progressRequested = true;
                } else if (entry.batch.prepareProgress(entry, ordering)) {
                    preparedForRelease.add(entry);
                }
                selected.add(entry);
                List<CommitCoordination> dependencies = entry.newDependenciesForProgress();
                if (dependencies != null) {
                    pending.addAll(dependencies);
                }
            }
            // Prepare the entire closure before completing futures: callbacks may immediately ask
            // for the same dependencies again. Actual durability, including failure, still orders actions.
            try {
                for (int index = selected.size() - 1; index >= 0; index--) {
                    CommitCoordination entry = selected.get(index);
                    if (preparedForRelease.contains(entry)) {
                        entry.release();
                    }
                    entry.flushTransport();
                }
            } catch (RuntimeException | Error failure) {
                for (CommitCoordination entry : selected) {
                    try {
                        entry.fail(failure);
                    } catch (Throwable cleanupFailure) {
                        if (cleanupFailure != failure) {
                            failure.addSuppressed(cleanupFailure);
                        }
                    }
                }
                throw failure;
            }
        }

        CompletableFuture<Object> submit(Function<Boolean, CompletableFuture<Object>> action) {
            claimed = true;
            if (progressRequested) {
                requestProgress(List.of(this));
            }
            return attempt.submit(() -> execute(action));
        }

        @Override
        public void cancel() {
            synchronized (this) {
                if (claimed) {
                    return;
                }
                claimed = true;
                cancelled = true;
            }
            initialized.complete(null);
            release.complete(null);
            settleTransport();
            attempt.completion().complete(null);
            ordered.complete(null);
            if (batch != null) {
                batch.orderInitialized();
            }
        }

        private CompletableFuture<Object> execute(Function<Boolean, CompletableFuture<Object>> action) {
            return ordered == COMPLETED ? executeOrdered(action)
                    : ordered.thenCompose(ignored -> executeOrdered(action));
        }

        private CompletableFuture<Object> executeOrdered(Function<Boolean, CompletableFuture<Object>> action) {
            if (hasDependencies()) {
                if (batched() && !policy.commitAfterBatch() && transport != null) {
                    flushTransport();
                }
                detachTransport();
            }
            return release.thenCompose(ignored -> {
                boolean dependent = hasDependencies();
                if (dependent) {
                    detachTransport();
                }
                return dependenciesComplete().thenCompose(unused ->
                        unlessAborted(() -> Objects.requireNonNull(
                                action.apply(dependent), "Model commit attempt returned null")));
            }).whenComplete((value, failure) -> settleTransport());
        }

        <T> CompletableFuture<T> afterDependencies(Supplier<T> action, boolean asynchronous) {
            int version = dependencyVersion();
            CompletableFuture<T> result = asynchronous
                    ? dependenciesComplete().thenCompose(ignored ->
                            CompletableFuture.supplyAsync(() -> unlessAborted(action), ModelPipeline.ASYNC_EXECUTOR))
                    : dependenciesComplete().thenApply(ignored -> unlessAborted(action));
            return result.handle((value, failure) -> {
                if (dependencyVersion() != version && canReevaluate(failure)) {
                    return afterDependencies(action, asynchronous);
                }
                return failure == null ? CompletableFuture.completedFuture(value)
                        : CompletableFuture.<T>failedFuture(failure);
            }).thenCompose(Function.identity());
        }

        private int dependencyVersion() {
            AtomicInteger current = dependencyVersion;
            return current == null ? 0 : current.get();
        }

        private <T> T unlessAborted(Supplier<T> action) {
            Throwable failure = batch == null ? null : batch.abortFailure;
            if (failure != null) {
                // A retry by the error handler can no longer succeed, so do not wait for it.
                if (handledCompletion != null) { handledCompletion.completeExceptionally(stopAtMessage(failure)); }
                throw new java.util.concurrent.CompletionException(failure);
            }
            return action.get();
        }

        void fail(Throwable failure) {
            try {
                initialized.completeExceptionally(failure);
                release.completeExceptionally(failure);
                settleTransport();
            } finally {
                attempt.fail(failure);
                ordered.completeExceptionally(failure);
                if (batch != null) {
                    batch.orderInitialized();
                }
            }
        }

        void release() {
            release.complete(null);
        }

        void transport(ModelCommitBatchingClient.ModelCommitBatch batch, int batchSlot) {
            transport = batch;
            slot = batchSlot;
        }

        synchronized void detachTransport() {
            settleTransport();
            transport = null;
            slot = -1;
        }

        void flushTransport() {
            if (flushBatch != null) {
                flushBatch.run();
            }
        }

        private void settleTransport() {
            if (transport != null) {
                transport.skip(slot);
            }
        }

        private enum Dependency {
            PENDING(false), CLAIMED(true);

            final boolean claimed;

            Dependency(boolean claimed) {
                this.claimed = claimed;
            }
        }
    }

    private static final class Batch {
        private final BatchLifecycle lifecycle;
        private final List<CommitCoordination> entries = new ArrayList<>();
        private Map<ReadKey, CommitCoordination> initializedTails;
        private int nextInitialized;
        private volatile boolean orderingEnabled;
        private ModelCommitBatchingClient.ModelCommitBatch readyTransport;
        private boolean transportSettled;
        private boolean closed;
        private volatile Throwable abortFailure;

        private Batch(BatchLifecycle lifecycle) {
            this.lifecycle = lifecycle;
        }

        private synchronized CommitCoordination register(ModelCommitPolicy policy, String namespace, boolean asynchronous) {
            if (closed) {
                return CommitCoordination.batched(
                        policy, true, () -> settleTransport(null), this);
            }
            CommitCoordination entry = CommitCoordination.batched(
                    policy, !policy.commitAfterBatch(),
                    () -> settleTransport(null), this);
            entry.namespace = normalize(namespace);
            if (!policy.commitAfterBatch()) {
                if (asynchronous) {
                    if (!orderingEnabled) {
                        initializedTails = new HashMap<>();
                    }
                    orderingEnabled = true;
                    entry.ordered = new CompletableFuture<>();
                }
                if (readyTransport == null) {
                    readyTransport = lifecycle.readyBatch().get();
                }
                entry.transport(readyTransport, entries.size());
            }
            entries.add(entry);
            return entry;
        }

        private void orderInitialized() {
            if (!orderingEnabled) {
                return;
            }
            List<CommitCoordination> ready = new ArrayList<>();
            synchronized (this) {
                // Workers discover readsets concurrently. Publish their dependencies in message order before any
                // ready commit can start; observing pending values alone misses not-yet-staged predecessors.
                while (nextInitialized < entries.size()) {
                    CommitCoordination entry = entries.get(nextInitialized);
                    if (!entry.initialized.isDone()) {
                        break;
                    }
                    nextInitialized++;
                    if (!entry.cancelled && !entry.initialized.isCompletedExceptionally() && entry.modelIds != null) {
                        entry.modelIds.forEach(id -> {
                            CommitCoordination predecessor = initializedTails.put(new ReadKey(entry.namespace, id), entry);
                            if (predecessor != null && entry.ordered != CommitCoordination.COMPLETED) {
                                entry.ordersAfter(predecessor);
                            }
                        });
                    }
                    ready.add(entry);
                }
            }
            // Completing a gate may immediately run application code. Never do so under the batch monitor.
            ready.forEach(entry -> entry.ordered.complete(null));
        }

        private record ReadKey(String namespace, String modelId) {}

        private synchronized boolean prepareProgress(CommitCoordination entry, Map<Batch, Ordering> plans) {
            entry.progressRequested = true;
            // An already running producer only needs its existing prerequisites and transport flush.
            // Retrospective ordering cannot change its completion and could start unrelated deferred work.
            if (entry.release.isDone() || !entry.claimed) {
                return false;
            }
            Ordering ordering = plans.computeIfAbsent(this, ignored -> new Ordering());
            if (ordering.unclaimed.contains(entry)) {
                // A concurrent initializer claimed this entry after the earlier prefix snapshot.
                // Its ordering can now use the actual initialized scope.
                ordering = new Ordering();
                plans.put(this, ordering);
            }
            while (!ordering.dependencies.containsKey(entry) && ordering.next < entries.size()) {
                CommitCoordination candidate = entries.get(ordering.next++);
                ordering.add(candidate);
            }
            ordering.dependencies.getOrDefault(entry, Set.of()).forEach(entry::ordersAfter);
            Ordering.Prefix unscoped = ordering.unscopedDependencies.get(entry);
            if (unscoped != null) {
                for (int index = 0; index < unscoped.size(); index++) {
                    entry.ordersAfter(unscoped.entries().get(index));
                }
            }
            return true;
        }

        /** Plans each required prefix once per progress request; unselected entries keep their original dependencies. */
        private static final class Ordering {
            private int next;
            private boolean sequential;
            private final Set<CommitCoordination> frontier = new HashSet<>();
            private List<CommitCoordination> unscoped = new ArrayList<>();
            private final Map<String, Set<CommitCoordination>> tails = new HashMap<>();
            private final Map<CommitCoordination, Set<CommitCoordination>> dependencies = new HashMap<>();
            private final Map<CommitCoordination, Prefix> unscopedDependencies = new HashMap<>();
            private final Set<CommitCoordination> unclaimed = new HashSet<>();

            private void add(CommitCoordination entry) {
                if (entry.cancelled || entry.initialized.isCompletedExceptionally()) {
                    dependencies.put(entry, Set.of());
                    return;
                }
                sequential |= !entry.policy.async();
                boolean deferred = !entry.release.isDone();
                boolean claimed = entry.claimed;
                // Cancellation can complete an unclaimed entry without awaiting its predecessors.
                // Such an entry cannot replace those predecessors in another commit's ordering.
                boolean joinsPredecessors = deferred && claimed;
                Set<CommitCoordination> predecessors = joinsPredecessors ? new HashSet<>() : Set.of();
                dependencies.put(entry, predecessors);
                if (!claimed) {
                    unclaimed.add(entry);
                }
                if (joinsPredecessors) {
                    if (sequential || entry.modelIds == null) {
                        predecessors.addAll(frontier);
                        frontier.clear();
                        tails.clear();
                        unscoped = new ArrayList<>();
                        unscoped.add(entry);
                    } else {
                        if (!unscoped.isEmpty()) {
                            // Share the append-only prefix; copying it into every independent planned
                            // entry would be quadratic while many earlier scopes are still unknown.
                            unscopedDependencies.put(entry, new Prefix(unscoped, unscoped.size()));
                        }
                        entry.modelIds.forEach(id -> {
                            Set<CommitCoordination> tail = tails.get(id);
                            if (tail != null) {
                                predecessors.addAll(tail);
                            }
                        });
                    }
                } else if (entry.modelIds == null) {
                    unscoped.add(entry);
                }
                if (claimed && entry.dependencies != null) {
                    frontier.removeAll(entry.dependencies.keySet());
                }
                if (joinsPredecessors) {
                    frontier.removeAll(predecessors);
                }
                frontier.add(entry);
                if (!sequential && entry.modelIds != null) {
                    entry.modelIds.forEach(id -> {
                        Set<CommitCoordination> tail = tails.computeIfAbsent(id, ignored -> new HashSet<>());
                        if (joinsPredecessors) {
                            tail.clear();
                        } else if (claimed && entry.dependencies != null) {
                            tail.removeAll(entry.dependencies.keySet());
                        }
                        tail.add(entry);
                    });
                }
            }

            private record Prefix(List<CommitCoordination> entries, int size) {
            }
        }

        private void close(Throwable failure) {
            List<CommitCoordination> snapshot;
            synchronized (this) {
                closed = true;
                // Publish the owning abort before a producer failure can wake order-only followers.
                abortFailure = failure;
                snapshot = List.copyOf(entries);
            }
            if (failure != null) {
                settleTransport(failure);
                snapshot.forEach(entry -> entry.fail(failure));
                if (failure instanceof BatchProcessingException) {
                    // Tracking continues at the first message of which the changes were not stored.
                    snapshot.forEach(entry -> AsyncCompletionScope.register(entry.batchCompletion()));
                }
                return;
            }
            settleTransport(null);
            if (snapshot.isEmpty()) {
                return;
            }
            List<CommitCoordination> deferred = snapshot.stream()
                    .filter(entry -> entry.policy.commitAfterBatch()).toList();
            if (!deferred.isEmpty()) {
                CompletableFuture.allOf(deferred.stream()
                                .map(entry -> entry.initialized)
                                .toArray(CompletableFuture[]::new))
                        // Failed preparation belongs to that command, not its independent peers.
                        // Release waits for every initializer to settle; real dependencies still await
                        // the producer's own completion and therefore retain its failure.
                        .whenComplete((ignored, initializationFailure) -> release(snapshot, deferred));
            }
            // Each on its own, so that tracking sees every message that failed.
            snapshot.forEach(entry -> AsyncCompletionScope.register(entry.batchCompletion()));
        }

        private void release(List<CommitCoordination> all, List<CommitCoordination> deferred) {
            prepareRelease(all, deferred).forEach(CommitCoordination::release);
        }

        private synchronized List<CommitCoordination> prepareRelease(
                List<CommitCoordination> all,
                List<CommitCoordination> deferred) {
            for (CommitCoordination entry : all) {
                if (entry.cancelled || entry.initialized.isCompletedExceptionally()) {
                    // A command rejected before preparation completed creates no ordering tail or
                    // transport slot. Existing completion dependencies are intentionally retained.
                    all = all.stream().filter(candidate -> !candidate.cancelled
                            && !candidate.initialized.isCompletedExceptionally()).toList();
                    deferred = deferred.stream().filter(candidate -> !candidate.cancelled
                            && !candidate.initialized.isCompletedExceptionally()).toList();
                    break;
                }
            }
            if (deferred.isEmpty()) {
                return List.of();
            }
            deferred = deferred.stream()
                    .filter(entry -> !entry.progressRequested)
                    .toList();
            if (deferred.isEmpty()) {
                return List.of();
            }
            boolean sequential = all.stream().anyMatch(entry -> !entry.policy.async());
            Map<String, CommitCoordination> tails = new HashMap<>();
            CommitCoordination previous = null;
            for (CommitCoordination entry : all) {
                // Async ready entries already have namespace-aware ordering edges. Only legacy/deferred
                // entries need the additional release ordering below.
                boolean addDependencies = entry.ordered == CommitCoordination.COMPLETED;
                if (addDependencies && sequential && previous != null) {
                    entry.ordersAfter(previous);
                }
                previous = entry;
                if (entry.modelIds != null) {
                    entry.modelIds.forEach(modelId -> {
                        CommitCoordination predecessor = tails.put(modelId, entry);
                        if (addDependencies && predecessor != null) {
                            entry.ordersAfter(predecessor);
                        }
                    });
                }
            }
            ModelCommitBatchingClient.ModelCommitBatch transport = deferred.stream()
                    .allMatch(entry -> entry.policy.async())
                    ? lifecycle.batch().apply(deferred.size()) : null;
            for (int index = 0; index < deferred.size(); index++) {
                deferred.get(index).transport(transport, index);
            }
            return deferred;
        }

        private void settleTransport(Throwable failure) {
            ModelCommitBatchingClient.ModelCommitBatch transport;
            synchronized (this) {
                if (transportSettled || readyTransport == null) {
                    return;
                }
                transportSettled = true;
                transport = readyTransport;
            }
            if (failure == null) {
                transport.flush();
            } else {
                transport.fail(failure);
            }
        }
    }

    private enum Status { PENDING, SUCCESS, FAILURE }

    private record PendingValue(
            CommitCoordination producer,
            String modelId,
            Class<?> type,
            Object value,
            boolean existedBefore,
            RelationshipChange relationships,
            long sequenceNumber,
            int position,
            int segment,
            boolean removed) {

        private PendingValue removedAlias() {
            return new PendingValue(producer, modelId, type, null, existedBefore, relationships,
                                    sequenceNumber, position, segment, true);
        }
    }

    private record ModelKey(Object repositoryOwner, String namespace, String modelId) {
        private ModelKey {
            Objects.requireNonNull(namespace, "namespace");
            Objects.requireNonNull(modelId, "modelId");
        }
    }

}
