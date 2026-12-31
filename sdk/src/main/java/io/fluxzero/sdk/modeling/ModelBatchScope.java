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
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.client.ModelCommitBatchingClient;
import io.fluxzero.sdk.tracking.BatchProcessingException;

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
import java.util.concurrent.atomic.AtomicBoolean;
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
    /** The commit that is being stored, also for local handlers of its events. It does not end before they do. */
    private static final ThreadLocal<CommitCoordination> currentlyStored = ThreadLocalContext.create();

    private final ConcurrentHashMap<ModelKey, ConcurrentLinkedDeque<PendingValue>> values =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Batch> batches = new ConcurrentHashMap<>();
    /** When each Model was last changed by a commit of this batch. */
    private final ConcurrentHashMap<String, Long> changed = new ConcurrentHashMap<>();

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
        return with(currentDependency, dependency, action);
    }

    /**
     * Stores this commit. What handles its events locally meanwhile only sees and follows the commits before it: the
     * later ones can be waiting for this commit, and this commit waits for those handlers.
     */
    static <T> T store(CommitCoordination entry, Supplier<T> action) {
        return currentlyStored.get() == null ? with(currentlyStored, entry, action) : action.get();
    }

    private static <T> T with(ThreadLocal<CommitCoordination> holder, CommitCoordination entry, Supplier<T> action) {
        CommitCoordination previous = holder.get();
        try {
            if (entry == null) { holder.remove(); } else { holder.set(entry); }
            return action.get();
        } finally {
            if (previous == null) { holder.remove(); } else { holder.set(previous); }
        }
    }

    /** Evaluates this commit, of which all reads can miss what an earlier commit stores from now on. */
    static <T> T evaluate(CommitCoordination entry, Supplier<T> evaluation) {
        entry.start();
        return withDependency(entry, evaluation);
    }

    /**
     * Tells which Models and aliases the current evaluation read when it could not find all the Models that it needs.
     * Later commits of the batch that change one of them have to follow it.
     */
    public static void failedLookup(Collection<String> modelIds) {
        CommitCoordination entry = currentDependency.get();
        if (entry != null) { entry.attempt.failedLookup(modelIds); }
    }

    /** Applies the changes of this commit to a later state, which nothing repeats. */
    static <T> T reapply(CommitCoordination entry, Supplier<T> evaluation) {
        entry.start();
        entry.hasEffects = true;
        return withDependency(entry, evaluation);
    }

    /**
     * Evaluates this commit for the first time. If a rule wants to store or send something itself before all earlier
     * commits of the segment had ended, this waits for those and evaluates it again, on the same thread and while its
     * message is still being handled. What the rule does is then in order, also for handlers of later messages.
     */
    static <T> T evaluateFirst(CommitCoordination entry, Function<Boolean, T> evaluation) {
        for (boolean repeated = false; ; repeated = true) {
            boolean again = repeated;
            try {
                T result = evaluate(entry, () -> evaluation.apply(again));
                if (entry.storedBeforeEffect.isEmpty()) { return result; }
            } catch (Throwable failure) {
                // A rule can have caught or wrapped the signal itself.
                if (entry.storedBeforeEffect.isEmpty()) { throw failure; }
            }
            entry.storedBeforeEffect.forEach(CommitCoordination::awaitEnd);
        }
    }

    /**
     * Must be called before a rule stores or sends anything itself, which cannot be undone and is not known to the other
     * commits. Stops the current evaluation if an earlier commit of its segment had not ended when it started, to repeat
     * it after that.
     */
    static void beforeEffect() {
        CommitCoordination entry = currentDependency.get();
        if (entry != null) { entry.beforeEffect(); }
    }

    /** Tells that the current evaluation starts again, and reads everything as it is by now. */
    static void restartEvaluation() {
        CommitCoordination entry = currentDependency.get();
        if (entry != null) { entry.start(); }
    }

    /** Starts to read a state for a later evaluation in this batch, and returns the moment at which it did. */
    static long startReading() {
        DeserializingMessage.computeForMessageBatchIfAbsent(RESOURCE_KEY, ignored -> new ModelBatchScope());
        return moment();
    }

    /** Tells that the current evaluation uses a state that was read from this moment on. */
    static void readsSince(long moment) {
        CommitCoordination entry = currentDependency.get();
        if (entry != null) { entry.started = Math.min(entry.started, moment); }
    }

    /** Returns what to call once the changes of this evaluation are stored, or can be. */
    static Runnable changes(CommitAttempt evaluation) {
        ModelBatchScope scope = current();
        return scope == null ? () -> {} : () -> {
            long moment = CommitCoordination.sequence.getAndIncrement();
            evaluation.transitions().forEach(change -> scope.changed.put(change.modelId(), moment));
        };
    }

    /** Whether a commit of this batch has changed one of these Models since this moment. */
    static boolean changedSince(Collection<String> modelIds, long moment) {
        ModelBatchScope scope = current();
        return scope != null && modelIds.stream().anyMatch(id -> scope.changed.getOrDefault(id, -1L) >= moment);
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
        if (currentlyStored.get() != null) { return CommitCoordination.direct(); }
        // One that is made during the evaluation of another commit has the place of that one.
        boolean direct = policy == null || !coordinates(policy);
        if (DeserializingMessage.getCurrent() == null || direct && currentDependency.get() != null) {
            return CommitCoordination.direct();
        }
        ModelBatchScope scope = DeserializingMessage.computeForMessageBatchIfAbsent(
                RESOURCE_KEY, ignored -> new ModelBatchScope());
        if (scope == null) {
            return CommitCoordination.direct();
        }
        Batch batch = scope.batches.computeIfAbsent(key, ignored -> new Batch(lifecycle));
        // Even if it finishes with its handler, it is ordered among the others.
        if (direct) { return batch.direct(namespace(message)); }
        // Only these wait for the end of the batch. Unlike a handler, they are registered by the thread that notices it.
        if (batch.tracked.compareAndSet(false, true)) { DeserializingMessage.whenBatchCompletes(batch::close); }
        return batch.register(policy, namespace(message));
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
        return overlayCurrent(namespace, requestedId, requestedType, durable, null, moment());
    }

    /**
     * The current moment, to take before a stored value is read. A commit that ends during that read can be missing in
     * the value, so that its own value still has to be shown.
     */
    public static long moment() { return CommitCoordination.sequence.get(); }

    /** Overlays only values produced by this repository family that were pending when the read of the durable value began. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <T> Entity<T> overlayCurrent(String namespace, String requestedId, Class<T> requestedType,
                                               Entity<T> durable, Object repositoryOwner, long readStarted) {
        ModelBatchScope scope = current();
        PendingValue lookup = scope == null ? null
                : scope.lookup(namespace, requestedId, false, repositoryOwner, readStarted);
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
        return overlayCurrent(namespace, durable, null, moment());
    }

    /**
     * Overlays only values produced by this repository family that were pending when the read of the durable values
     * began, at the durable boundary.
     */
    public static CommitAttempt overlayCurrent(String namespace, CommitAttempt durable, Object repositoryOwner,
                                               long readStarted) {
        return durable.withPending(currentValues(namespace, durable.modelIds(), repositoryOwner, readStarted));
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

        /** Returns the captured values of the given Models, and of those that can be an ancestor in this resolution. */
        public Map<String, Entity<?>> values(MutationPlan.Resolution resolution) {
            LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
            values.forEach((id, value) -> {
                if (resolution.models().stream().anyMatch(target -> target.modelId().equals(id))
                    || resolution.ancestorDependencies().stream().anyMatch(
                            dependency -> EntityMetadata.compatibleTypes(dependency.modelType(), value.type()))) {
                    result.put(id, value);
                }
            });
            return result;
        }

        /**
         * Reads relationships that are composed with the captured values, and records the pending writes that made a
         * difference for them. If the read fails, any of these can be the cause.
         */
        public <T> T read(Supplier<T> read, Function<T, ? extends Collection<String>> changed) {
            T result;
            try {
                result = read.get();
            } catch (RuntimeException | Error e) {
                pending.keySet().forEach(this::dependOn);
                throw e;
            }
            changed.apply(result).forEach(this::dependOn);
            return result;
        }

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
        scope.awaitUndecided(effectiveNamespace, position);
        List<Map.Entry<ModelKey, PendingValue>> visible = new ArrayList<>();
        scope.values.forEach((key, candidates) -> {
            PendingValue candidate = key.repositoryOwner() == repositoryOwner && key.namespace().equals(effectiveNamespace)
                    ? visible(candidates, key.modelId(), position, true) : null;
            if (candidate != null && !isStoredFor(candidate, moment()) && !awaitStored(candidate)) {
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
        PendingValue value = scope == null ? null : scope.lookup(namespace, modelId, true, repositoryOwner, moment());
        return value == null ? null : stagedEntity(value);
    }

    static Map<String, Entity<?>> currentValues(
            String namespace,
            Collection<String> modelIds) {
        return currentValues(namespace, modelIds, null);
    }

    /** Returns the pending values of these Models, and records the writes that produced them. */
    public static Map<String, Entity<?>> currentValues(String namespace, Collection<String> modelIds, Object repositoryOwner) {
        return currentValues(namespace, modelIds, repositoryOwner, moment());
    }

    private static Map<String, Entity<?>> currentValues(
            String namespace, Collection<String> modelIds, Object repositoryOwner, long readStarted) {
        ModelBatchScope scope = current();
        if (scope == null) {
            return Map.of();
        }
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        modelIds.forEach(modelId -> {
            PendingValue value = scope.lookup(namespace, modelId, true, repositoryOwner, readStarted);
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
                withDependency(producer, () -> lookup(namespace, alias, false, repositoryOwner, moment()));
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

    private PendingValue lookup(String namespace, String id, boolean exactOnly, Object repositoryOwner, long readStarted) {
        int position = DeserializingMessage.getMessageBatchIndex();
        if (position < 0) {
            return null;
        }
        awaitUndecided(normalize(namespace), position);
        ConcurrentLinkedDeque<PendingValue> candidates = values.get(
                new ModelKey(repositoryOwner, normalize(namespace), id));
        PendingValue candidate = visible(candidates, id, position, true);
        if (candidate == null && !exactOnly) {
            candidate = visible(candidates, id, position, false);
        }
        if (candidate == null || isStoredFor(candidate, readStarted) || awaitStored(candidate)) {
            return null;
        }
        dependOn(candidate);
        return candidate;
    }

    /** Whether a stored value that is read from this moment on, or by the current evaluation, contains this change. */
    private static boolean isStoredFor(PendingValue candidate, long readStarted) {
        CommitCoordination consumer = currentDependency.get();
        return status(candidate) == Status.SUCCESS && candidate.producer().ended
                < (consumer == null ? readStarted : Math.min(readStarted, consumer.started));
    }

    /**
     * Waits until this change is stored or refused, unless a commit is being evaluated. An evaluation continues with
     * the change and is repeated if that turns out differently. An ordinary handler is not, so it only sees what is
     * stored. Returns whether it waited.
     */
    private static boolean awaitStored(PendingValue candidate) {
        if (currentDependency.get() != null || candidate.producer() == null) { return false; }
        candidate.producer().awaitEnd();
        return true;
    }

    /**
     * Lets an ordinary handler wait for the earlier commits of which the outcome can still change. Such a commit can
     * turn out to change what the handler reads, for example if it was refused because of a change that is not stored.
     */
    private void awaitUndecided(String namespace, int position) {
        if (currentDependency.get() != null) { return; }
        CommitCoordination stored = currentlyStored.get();
        int segment = currentSegment();
        batches.values().forEach(batch -> batch.undecided(segment).stream()
                .filter(commit -> commit.position <= position && commit.namespace.equals(namespace)
                                  && (stored == null || commit.precedes(stored)))
                .forEach(CommitCoordination::awaitEnd));
    }

    /** Lets an ordinary handler wait for an earlier change of this Model or alias, before it reads what is stored. */
    public static void awaitStored(String namespace, String requestedId, Object repositoryOwner) {
        ModelBatchScope scope = currentDependency.get() == null ? current() : null;
        if (scope != null) { scope.lookup(namespace, requestedId, false, repositoryOwner, moment()); }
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
        CommitCoordination stored = currentlyStored.get();
        int segment = currentSegment();
        PendingValue result = null;
        for (PendingValue candidate : candidates) {
            if (candidate.position() > position
                || exactOnly && !candidate.modelId().equals(requestedId)
                || candidate.segment() != segment
                || status(candidate) == Status.FAILURE
                || stored != null && candidate.producer() != null && !candidate.producer().precedes(stored)
                || consumer != null && (consumer == candidate.producer() || consumer.precedes(candidate.producer()))) {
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
        CommitCoordination consumer = currentDependency.get();
        if (consumer != null && consumer != producer.producer()) {
            // A model mutation is reevaluated after its predecessors settle. Its tentative
            // read orders that reevaluation; it must not inherit another command's rejection.
            consumer.ordersAfter(producer.producer());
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
    static final class CommitCoordination implements Registration {
        private static final CompletableFuture<Void> COMPLETED = CompletableFuture.completedFuture(null);
        private static final AtomicLong sequence = new AtomicLong();
        // The place in the order of evaluated commits. A commit only ever waits for those before it.
        private volatile long number = Long.MAX_VALUE;
        // When the last evaluation started and the commit ended, on the same scale.
        private volatile long started;
        private volatile long ended = Long.MAX_VALUE;
        private final CommitAttempt attempt;
        final CompletableFuture<Void> initialized;
        private final CompletableFuture<Void> release;
        final ModelCommitPolicy policy;
        private final Runnable flushBatch;
        private final Batch batch;
        private String namespace;
        // Set by the owning pipeline before publishing staged values; independent of the ambient application.
        Object repositoryOwner;
        // The commit of which a rule or interceptor started this one separately.
        private final CommitCoordination startedBy = currentDependency.get();
        private volatile boolean claimed;
        private volatile boolean cancelled;
        private volatile boolean progressRequested;
        volatile CompletableFuture<Void> handledCompletion;
        // Of the tracked message, also if an interceptor passed on a changed copy or if it sent the message handled here.
        private final Long messageIndex;
        private final int segment;
        private final int position;
        private Map<Resource, Access> accesses = Map.of();
        // Completes once it is certain what this commit reads and changes.
        private final CompletableFuture<Void> decided = new CompletableFuture<>();
        // The last earlier commit of the segment for which that was not certain yet.
        private volatile CommitCoordination undecided;
        // Commits that have to end before this one starts, although it does not use what they change.
        private volatile List<CommitCoordination> storedFirst = List.of();
        // Whether the outcome can differ from that of the first evaluation, on which later ones are based.
        private volatile boolean revised;
        private volatile ConcurrentHashMap<CommitCoordination, Dependency> dependencies;
        private volatile AtomicInteger dependencyVersion;
        // Commits that have to end before a rule stores or sends something itself, for which this evaluation stopped.
        private volatile List<CommitCoordination> storedBeforeEffect = List.of();
        // Whether a rule stored or sent something itself during this evaluation.
        private volatile boolean hasEffects;
        // Whether a rule did that after later commits may have been evaluated without it.
        private volatile boolean hasLateEffects;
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
            segment = batch == null ? -1 : currentSegment();
            position = batch == null ? -1 : DeserializingMessage.getMessageBatchIndex();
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

        /**
         * Whether this commit was evaluated before the other one, which may therefore wait for this one. When this is
         * evaluated again, it can then not wait for the other. That includes what a rule commits separately meanwhile.
         */
        private boolean precedes(CommitCoordination other) {
            return other != null && place() < other.number;
        }

        /** The place in the order of this commit or else of the one of which a rule started it. */
        private long place() {
            return number == Long.MAX_VALUE && startedBy != null ? startedBy.place() : number;
        }

        /** Whether a rule of the other commit has to wait for this one before it stores or sends something itself. */
        private boolean endsBefore(CommitCoordination other) {
            return number != Long.MAX_VALUE && ended >= other.started && place() < other.place() && !endedWithin(other);
        }

        boolean batched() {
            return policy != null;
        }

        CompletableFuture<Void> commitCurrent() {
            requestProgress(List.of(this));
            return attempt.completionResult();
        }

        /** Waits until the changes are stored or refused. */
        private void awaitEnd() {
            commitCurrent();
            attempt.completion().handle((value, failure) -> null).join();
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

        /** Gives this commit its place after those that were evaluated before, before others can see its values. */
        void order(Map<Resource, Access> accesses) {
            claimed = true;
            if (batch != null) {
                batch.order(this, accesses);
            } else {
                long place = place();
                number = place == Long.MAX_VALUE ? sequence.getAndIncrement() : place;
            }
        }

        void initialize() {
            initialized.complete(null);
        }

        /** Waits for an earlier commit, unless it had already ended when the evaluation of this one started. */
        private void follow(CommitCoordination predecessor) {
            if (predecessor.ended >= started) { ordersAfter(predecessor); }
        }

        /**
         * Follows the earlier commits that replaced a document while this evaluation read it. The evaluation can fail on
         * that before it notices what it depends on.
         */
        void followReplacementOf(String modelId) {
            // Without the document, it is not known what this commit changes.
            if (batch != null && batch.followChanges(this, new Resource(modelId, false))) { revised = true; }
        }

        /** Whether to evaluate again after this failure. A document that a predecessor replaced is not lost for good. */
        boolean canReevaluate(Throwable failure) {
            return !storedBeforeEffect.isEmpty() || ModelBatchScope.canReevaluate(failure)
                   || hasDependencies() && unwrapException(failure) instanceof ModelCommitConflictException conflict
                      && conflict.getReadConflict() != null
                      && dependencies.keySet().stream().anyMatch(producer -> producer.accesses.get(
                              new Resource(conflict.getReadConflict().modelId(), false)) == Access.CHANGE);
        }

        /** Starts an evaluation. */
        private void start() {
            started = moment();
            // What ended before is seen by the first evaluation as stored, also if an earlier attempt used it before that.
            if (number == Long.MAX_VALUE && hasDependencies()) {
                dependencies.keySet().removeIf(earlier -> earlier.ended < started);
            }
            storedBeforeEffect = List.of();
            hasEffects = false;
        }

        private void beforeEffect() {
            // After the first effect, stopping would only repeat it.
            if (hasEffects) { return; }
            storedBeforeEffect = batch == null ? List.of() : batch.earlier(this);
            boolean ordered = number != Long.MAX_VALUE;
            if (!storedBeforeEffect.isEmpty()) {
                if (ordered) { storedBeforeEffect.forEach(this::ordersAfter); }
                throw new CommitAttempt.StaleState();
            }
            hasEffects = true;
            if (ordered) {
                hasLateEffects = revised = true;
                if (batch != null) { batch.revise(this, accesses); }
            }
        }

        /** Whether the outcome of this evaluation can still change, because an earlier one of the segment can or did. */
        boolean provisional() { return hasDependencies() || batch != null && batch.missesChanges(this); }

        /**
         * Completes when it is certain what the earlier commits of this segment change, and those that this one has to
         * follow have ended.
         */
        private CompletableFuture<Void> predecessorsComplete() {
            CommitCoordination previous = undecided;
            CompletableFuture<Void> earlier = previous == null ? COMPLETED : previous.decided.thenRun(() -> {
                undecided = null;
                batch.followRevised(this);
            });
            return earlier.thenCompose(ignored -> {
                if (hasDependencies()) { detachTransport(); }
                return CompletableFuture.allOf(dependenciesComplete(), completionOf(storedFirst));
            }).thenRun(() -> {
                revised |= hasDependencies() && dependencies.keySet().stream().anyMatch(
                        producer -> producer.revised || producer.attempt.completion().isCompletedExceptionally());
                if (!revised) { decided.complete(null); }
            });
        }

        private static CompletableFuture<Void> completionOf(Collection<CommitCoordination> commits) {
            return CompletableFuture.allOf(commits.stream()
                    .map(commit -> commit.attempt.completion().handle((value, failure) -> null))
                    .toArray(CompletableFuture[]::new));
        }

        private boolean waits() { return hasDependencies() || undecided != null || !storedFirst.isEmpty(); }

        /** Tells what this commit used when it was evaluated again after its predecessors. */
        void reevaluated(Map<Resource, Access> accesses) {
            if (revised && batch != null) { batch.revise(this, accesses); }
            decided.complete(null);
        }

        /** Lets this commit follow an earlier one, unless that is stored already as a part of evaluating this one. */
        void ordersAfter(CommitCoordination producer) {
            if (producer.endedWithin(this)) { return; }
            dependencies().computeIfAbsent(producer, ignored -> {
                dependencyVersion.incrementAndGet();
                return Dependency.PENDING;
            });
        }

        private boolean endedWithin(CommitCoordination other) {
            CommitCoordination owner = startedBy;
            while (owner != null && owner != other) { owner = owner.startedBy; }
            return owner != null && ended != Long.MAX_VALUE;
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
            return completionOf(awaited);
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
            while (!pending.isEmpty()) {
                CommitCoordination entry = pending.removeLast();
                if (!visited.add(entry) || entry.attempt.completion().isDone()) {
                    continue;
                }
                entry.progressRequested = true;
                if (entry.claimed && !entry.release.isDone()) {
                    preparedForRelease.add(entry);
                }
                selected.add(entry);
                List<CommitCoordination> dependencies = entry.newDependenciesForProgress();
                if (dependencies != null) {
                    pending.addAll(dependencies);
                }
                CommitCoordination undecided = entry.undecided;
                if (undecided != null) { pending.add(undecided); }
                pending.addAll(entry.storedFirst);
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
            if (progressRequested || !batched() && waits()) {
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
            ended = sequence.getAndIncrement();
            decided.complete(null);
            attempt.completion().complete(null);
        }

        private CompletableFuture<Object> execute(Function<Boolean, CompletableFuture<Object>> action) {
            if (waits()) {
                if (batched() && !policy.commitAfterBatch() && transport != null) {
                    flushTransport();
                }
                detachTransport();
            }
            return release.thenCompose(ignored -> {
                if (waits()) { detachTransport(); }
                return predecessorsComplete().thenCompose(unused ->
                        unlessAborted(() -> Objects.requireNonNull(
                                action.apply(hasDependencies()), "Model commit attempt returned null")));
            }).whenComplete((value, failure) -> {
                ended = sequence.getAndIncrement();
                decided.complete(null);
                settleTransport();
            });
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
            Throwable failure = batched() ? batch.abortFailure : null;
            if (failure != null) {
                // A retry by the error handler can no longer succeed, so do not wait for it.
                if (handledCompletion != null) { handledCompletion.completeExceptionally(stopAtMessage(failure)); }
                throw new java.util.concurrent.CompletionException(failure);
            }
            return action.get();
        }

        void fail(Throwable failure) {
            try {
                ended = sequence.getAndIncrement();
                decided.complete(null);
                initialized.completeExceptionally(failure);
                release.completeExceptionally(failure);
                settleTransport();
            } finally {
                attempt.fail(failure);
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
        /** Whether this is closed when the message batch completes. */
        private final AtomicBoolean tracked = new AtomicBoolean();
        private final List<CommitCoordination> entries = new ArrayList<>();
        private final Map<ResourceKey, Accesses> lastAccesses = new HashMap<>();
        private final List<CommitCoordination> unordered = new ArrayList<>();
        /** All commits that have a place in the order, by segment. */
        private final Map<Integer, List<CommitCoordination>> ordered = new HashMap<>();
        /** The last commit of each segment of which the outcome is not certain, as it is based on pending changes. */
        private final Map<Integer, CommitCoordination> lastUndecided = new HashMap<>();
        /** Commits that turned out to use something else than later ones of their segment could know. */
        private final Map<Integer, List<CommitCoordination>> revised = new HashMap<>();
        private boolean sequential;
        private ModelCommitBatchingClient.ModelCommitBatch readyTransport;
        private boolean transportSettled;
        private boolean closed;
        private volatile Throwable abortFailure;

        private Batch(BatchLifecycle lifecycle) {
            this.lifecycle = lifecycle;
        }

        private synchronized CommitCoordination register(ModelCommitPolicy policy, String namespace) {
            CommitCoordination entry = CommitCoordination.batched(
                    policy, closed || !policy.commitAfterBatch(),
                    () -> settleTransport(null), this);
            entry.namespace = normalize(namespace);
            if (closed) { return entry; }
            if (!policy.commitAfterBatch()) {
                if (readyTransport == null) {
                    readyTransport = lifecycle.readyBatch().get();
                }
                entry.transport(readyTransport, entries.size());
            }
            entries.add(entry);
            return entry;
        }

        private CommitCoordination direct(String namespace) {
            CommitCoordination entry = new CommitCoordination(
                    new CommitAttempt(), null, CommitCoordination.COMPLETED, CommitCoordination.COMPLETED, null, this);
            entry.namespace = normalize(namespace);
            return entry;
        }

        /**
         * Lets a commit follow the earlier ones that changed what it read or changed, or that read what it changes.
         * Its result is then the same as if every message was stored before the next one was handled.
         */
        private synchronized void order(CommitCoordination entry, Map<Resource, Access> accesses) {
            entry.number = CommitCoordination.sequence.getAndIncrement();
            // One that finishes with its handler can be handled at the same time as those of other segments. It only
            // follows the ones that are stored later than their handler finishes.
            accesses.forEach((resource, access) -> {
                follow(entry, access, new ResourceKey(entry.namespace, resource, null), entry.batched());
                follow(entry, access, new ResourceKey(entry.namespace, resource, entry.segment), !entry.batched());
            });
            if (entry.batched() && entry.policy.commitAfterBatch()) {
                sequential |= !entry.policy.async();
                if (sequential) {
                    entry.storedFirst = List.copyOf(unordered);
                    unordered.clear();
                }
            }
            unordered.add(entry);
            ordered.computeIfAbsent(entry.segment, ignored -> new ArrayList<>()).add(entry);
            entry.accesses = accesses;
            entry.undecided = lastUndecided(entry);
            if (entry.undecided == null) { followRevised(entry); }
            if (entry.undecided != null || entry.hasDependencies()) {
                lastUndecided.put(entry.segment, entry);
            } else {
                entry.decided.complete(null);
            }
        }

        private void follow(CommitCoordination entry, Access access, ResourceKey key, boolean recorded) {
            Accesses last = lastAccesses.get(key);
            boolean first = last == null || access == Access.CHANGE || access != last.access();
            List<CommitCoordination> previous = last == null ? List.of() : first ? last.commits() : last.previous();
            previous.forEach(entry::follow);
            if (recorded) {
                if (first) { lastAccesses.put(key, last = new Accesses(access, new ArrayList<>(), previous)); }
                last.commits().add(entry);
            }
        }

        private synchronized boolean followChanges(CommitCoordination entry, Resource resource) {
            List<CommitCoordination> changes = ordered.values().stream().flatMap(List::stream).filter(
                    earlier -> earlier.precedes(entry) && earlier.namespace.equals(entry.namespace)
                               && earlier.accesses.get(resource) == Access.CHANGE).toList();
            changes.forEach(entry::follow);
            return !changes.isEmpty();
        }

        /** The earlier commits of the segment that had not ended when the evaluation of this one started. */
        private synchronized List<CommitCoordination> earlier(CommitCoordination entry) {
            return ordered.getOrDefault(entry.segment, List.of()).stream()
                    .filter(earlier -> earlier.endsBefore(entry)).toList();
        }

        /** The commits of this segment that have not ended, and of which later ones may not know what they change. */
        private synchronized List<CommitCoordination> undecided(int segment) {
            List<CommitCoordination> result = new ArrayList<>(revised.getOrDefault(segment, List.of()));
            CommitCoordination last = lastUndecided.get(segment);
            while (last != null && !last.decided.isDone()) {
                result.add(last);
                last = last.undecided;
            }
            result.removeIf(commit -> commit.attempt.completion().isDone());
            return result;
        }

        private synchronized CommitCoordination lastUndecided(CommitCoordination entry) {
            CommitCoordination last = lastUndecided.get(entry.segment);
            return last == null || last.decided.isDone() ? null : last;
        }

        private synchronized boolean missesChanges(CommitCoordination entry) {
            return lastUndecided(entry) != null || revised.getOrDefault(entry.segment, List.of()).stream()
                    .anyMatch(earlier -> earlier.precedes(entry) && earlier.ended >= entry.started && !earlier.endedWithin(entry));
        }

        private synchronized void revise(CommitCoordination entry, Map<Resource, Access> accesses) {
            entry.accesses = accesses;
            List<CommitCoordination> commits = revised.computeIfAbsent(entry.segment, ignored -> new ArrayList<>());
            if (!commits.contains(entry)) { commits.add(entry); }
        }

        /**
         * Follows the earlier commits that turned out to change what this one used, or of which a rule may have. If a
         * rule of this one had an effect, that was after the others, unless a handler started them together.
         */
        private synchronized void followRevised(CommitCoordination entry) {
            for (CommitCoordination earlier : revised.getOrDefault(entry.segment, List.of())) {
                if (!earlier.precedes(entry)) { continue; }
                if (earlier.hasLateEffects && !entry.hasEffects || earlier.accesses.entrySet().stream().anyMatch(access -> {
                    Access own = entry.accesses.get(access.getKey());
                    return own != null && (own == Access.CHANGE || own != access.getValue());
                })) { entry.follow(earlier); }
            }
        }

        /** The segment is only given for commits that finish with their handler. */
        private record ResourceKey(String namespace, Resource resource, Integer segment) {}

        /** The last commits with the same kind of access, which follow those before them but not each other. */
        private record Accesses(Access access, List<CommitCoordination> commits, List<CommitCoordination> previous) {}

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
                        .whenComplete((ignored, initializationFailure) -> release(deferred));
            }
            // Each on its own, so that tracking sees every message that failed.
            snapshot.forEach(entry -> AsyncCompletionScope.register(entry.batchCompletion()));
        }

        private void release(List<CommitCoordination> deferred) {
            prepareRelease(deferred).forEach(CommitCoordination::release);
        }

        private synchronized List<CommitCoordination> prepareRelease(List<CommitCoordination> candidates) {
            // A command that was rejected before its preparation completed has no transport slot.
            List<CommitCoordination> deferred = candidates.stream()
                    .filter(entry -> !entry.cancelled && !entry.progressRequested
                                     && !entry.initialized.isCompletedExceptionally()).toList();
            if (deferred.isEmpty()) {
                return List.of();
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

    /** How commits that use the same resource depend on each other: only changes also follow others of their kind. */
    enum Access { READ, CHANGE, CHANGE_CHILDREN }

    /** A Model by its ID or alias, or the collection of its children. */
    record Resource(String modelId, boolean children) {}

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
