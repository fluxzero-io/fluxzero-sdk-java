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
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.ModelAncestorResolver;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static io.fluxzero.sdk.tracking.IndexUtils.maxIndexFromMillis;
import static io.fluxzero.sdk.tracking.IndexUtils.millisFromIndex;

/**
 * Internal state of one model commit attempt, from its loaded begin-state through ordered changes and completion.
 * Instances used only as a handler read context leave the evaluation and completion portions empty.
 */
public final class CommitAttempt {
    private static final ThreadLocal<CommitAttempt> graphInvocation = new ThreadLocal<>();
    private volatile CommitAttempt activeGraphInvocation;
    private List<GraphReadProof> graphCaptures;
    private ModelAncestorResolver.AncestorReads ancestorReads;
    private Map<String, String> aliasResolutions = Map.of();
    private Map<String, String> aliasSelections = Map.of();
    private CommitAttempt graphReadOwner;
    private ModelReducer.SubstepResolver readResolver;
    /** What the {@code @Apply} methods that run for this attempt read, also when a joined scan reads for them. */
    volatile ApplyReads activeApplyReads;
    private ModelRepository replayRepository;
    private ModelReadBoundary replayBoundary;
    private ModelEventMembership replayMembership;
    private LongSupplier replayStorageFence;
    private Map<String, Class<?>> graphReadTypes;
    private Map<String, Entity<?>> graphReadEntities = Collections.emptyMap();
    private Map<String, Entity<?>> graphOverlayEntities;
    /** Index of the last change of any Model that was read. */
    private long newestRead = -1L;
    private Set<String> graphApplyReads;
    private Set<ModelRelationshipRead> graphRelationships;
    private Set<ModelRelationshipRead> graphApplyRelationships;
    private Set<String> graphAliases;
    private Set<String> graphApplyAliases;
    private Set<String> graphAliasHeads;
    private Set<String> graphApplyAliasHeads;
    private long graphReadGeneration;
    private DeferredBoundary deferredBoundary;
    private int preparationRetries;
    private boolean durableReadsOnly;
    private Collection<String> failedPreparationReads;
    /** The Models that rules read so far, and those of which the lookup failed. */
    private final Set<String> ruleReads = new LinkedHashSet<>();

    /** Retains only ordering evidence when evaluation rejects provisional state before producing an outcome. */
    void retainFailedPreparationReads(Collection<String> resolvedReads) {
        Set<String> reads = new LinkedHashSet<>(resolvedReads);
        reads.addAll(ruleReads);
        if (graphReadTypes != null) { reads.addAll(graphReadTypes.keySet()); }
        if (graphAliasHeads != null) { reads.addAll(graphAliasHeads); }
        failedPreparationReads = List.copyOf(reads);
    }

    /** Retains what was read to find the Models of an evaluation that is refused before all of them were found. */
    void failedLookup(Collection<String> modelIds) { ruleReads.addAll(modelIds); }

    /** What this attempt used, to order it among others of the same batch. Storage checks the same reads for conflicts. */
    Map<ModelBatchScope.Resource, ModelBatchScope.Access> accesses() {
        Map<ModelBatchScope.Resource, ModelBatchScope.Access> result = new LinkedHashMap<>();
        // It is not known yet what an evaluation that failed will change once it is repeated.
        (failedPreparationReads == null ? readModelIds(ModelConflictPolicy.RETRY) : failedPreparationReads).forEach(id -> access(
                result, id, failedPreparationReads == null ? ModelBatchScope.Access.READ : ModelBatchScope.Access.CHANGE));
        readRelationships(ModelConflictPolicy.RETRY).forEach(read -> result.putIfAbsent(
                new ModelBatchScope.Resource(read.modelId(), read.direction() == ModelRelationshipRead.Direction.CHILDREN),
                ModelBatchScope.Access.READ));
        readAliasIds(ModelConflictPolicy.RETRY).forEach(alias -> access(result, alias, ModelBatchScope.Access.READ));
        identityReads().forEach(read -> access(result, read.alias(), ModelBatchScope.Access.READ));
        for (Change change : failedPreparationReads == null ? changes : List.<Change>of()) {
            access(result, change.modelId(), ModelBatchScope.Access.CHANGE);
            // Storage also deletes the children that it has at that moment.
            if (change.after() == null) {
                result.putIfAbsent(new ModelBatchScope.Resource(change.modelId(), true), ModelBatchScope.Access.READ);
            }
            change.changedAliases().forEach(alias -> access(result, alias, ModelBatchScope.Access.CHANGE));
            change.changedParents().forEach(parentId -> result.merge(
                    new ModelBatchScope.Resource(parentId, true), ModelBatchScope.Access.CHANGE_CHILDREN,
                    (other, childrenChange) -> other == childrenChange ? other : ModelBatchScope.Access.CHANGE));
        }
        return result;
    }

    private static void access(Map<ModelBatchScope.Resource, ModelBatchScope.Access> accesses, String id,
                               ModelBatchScope.Access access) {
        accesses.merge(new ModelBatchScope.Resource(id, false), access, (first, next) ->
                first == ModelBatchScope.Access.CHANGE ? first : next);
    }

    /** Internal single-Model loading provenance; copies share the same one-time verification. */
    public CommitAttempt withDeferredBoundary(LongSupplier verification) {
        deferredBoundary = new DeferredBoundary(readStateIndex, verification);
        return this;
    }

    /**
     * Internal: the single Model was read as absent from the store of its own type only, so a rejection that follows
     * from its absence is verified against the namespace before it is reported.
     */
    public CommitAttempt verifyAbsenceOnRejection() {
        if (deferredBoundary != null) { deferredBoundary.unverifiedAbsence = true; }
        return this;
    }

    /** Verifies an absence that was read from one type's store only; {@code null} when it holds or none was assumed. */
    ReadBoundaryConflict verifyRejectedAbsence() {
        if (deferredBoundary == null || !deferredBoundary.unverifiedAbsence || deferredBoundary.verification == null) {
            return null;
        }
        try {
            deferredBoundary.verify();
            return null;
        } catch (ReadBoundaryConflict conflict) {
            return conflict;
        } catch (RuntimeException unavailable) {
            // The rejection itself stands when the namespace cannot be read.
            return null;
        }
    }

    CommitAttempt shareBoundary(CommitAttempt source) {
        deferredBoundary = source == null ? null : source.deferredBoundary;
        return this;
    }

    /** Establishes the namespace snapshot before exposing any additional transactional dependency. */
    public void ensureReadBoundary() {
        if (cascadeParent != null) { cascadeParent.ensureReadBoundary(); }
        if (deferredBoundary != null) { deferredBoundary.verify(); }
    }

    void checkReadBoundary() {
        if (deferredBoundary != null && deferredBoundary.failure != null) { throw deferredBoundary.failure; }
    }

    ReadBoundaryConflict readBoundaryConflict() {
        return deferredBoundary != null && deferredBoundary.failure instanceof ReadBoundaryConflict conflict
                ? conflict : null;
    }

    void finishReadBoundary() {
        checkReadBoundary();
        if (deferredBoundary != null) { deferredBoundary.verification = null; }
    }

    int preparationRetries() { return preparationRetries; }
    void preparationRetries(int count) { preparationRetries = count; }

    /** Internal signal: nothing was stored, and the evaluation on this thread has to be repeated. */
    private abstract static class RepeatSignal extends RuntimeException {
        /** An evaluation that sends something can also get the signal of another commit, from the handler of that. */
        private final transient CommitAttempt evaluation = activeEvaluation();

        RepeatSignal(String message, boolean stackTrace) { super(message, null, stackTrace, stackTrace); }
    }

    private static CommitAttempt activeEvaluation() {
        CommitAttempt context = graphInvocation.get();
        return context == null ? null : context.graphReadOwner;
    }

    /** Internal signal: no commit was submitted, but a Model used during evaluation has changed. */
    public static final class ReadBoundaryConflict extends RepeatSignal {
        private final ModelCommitConflict conflict;

        public ReadBoundaryConflict(String modelId, long stateIndex) {
            super("Model identity '%s' changed before its transaction snapshot was established".formatted(modelId), true);
            conflict = new ModelCommitConflict(modelId, stateIndex, -1L);
        }

        ModelCommitConflict conflict() { return conflict; }
    }

    private static final class DeferredBoundary {
        private long stateIndex;
        private LongSupplier verification;
        private RuntimeException failure;
        private boolean unverifiedAbsence;

        private DeferredBoundary(long stateIndex, LongSupplier verification) {
            this.stateIndex = stateIndex;
            this.verification = verification;
        }

        private synchronized void verify() {
            if (failure != null) { throw failure; }
            if (verification != null) {
                try {
                    stateIndex = verification.getAsLong();
                    verification = null;
                } catch (RuntimeException e) {
                    failure = e;
                    throw e;
                }
            }
        }
    }

    void resetGraphReads() {
        startStaging();
        identityReads = null;
        deferredBoundary = null;
        nestedCheckFailed = false;
        readMoved = false;
        failedPreparationReads = null;
        ruleReads.clear();
        cascadeRootIds = Set.of();
        deadlineUpdates = List.of();
        deadlineReevaluation = null;
        protectedAssertions = false;
        cascadeInvocations = null;
        currentAssertions = null;
        afterAssertions = null;
        readScopeAssertions = null;
        graphReadGeneration++;
        graphReadTypes = null;
        graphReadEntities = Collections.emptyMap();
        newestRead = -1L;
        graphApplyReads = null;
        graphRelationships = null;
        graphApplyRelationships = null;
        graphAliases = graphApplyAliases = graphAliasHeads = graphApplyAliasHeads = null;
    }

    void readResolver(ModelReducer.SubstepResolver resolver) {
        readResolver = resolver;
    }

    /** Internal guard before a public asynchronous mutation leaves its originating thread. */
    public static void requireNoAtomicCallback(ModelRepository repository) {
        if (!ownsNestedUpdates(repository)) { requireOutsideChange(); }
        CommitAttempt context = currentReadContext(repository);
        if (context != null && context.readsDurableStateOnly()) {
            throw new IllegalStateException("Atomic Graph callbacks must stage changes, not start nested commits");
        }
    }

    /** Returns this repository's active mutation read context, never an event-replay or escaped async context. */
    public static CommitAttempt currentReadContext(ModelRepository repository) {
        CommitAttempt context = graphInvocation.get();
        if (Entity.isLoading() || context == null || context.graphReadOwner == null
            || context.graphReadOwner.readResolver == null) { return null; }
        ModelRepository owner = context.graphReadOwner.readResolver.repository();
        return owner == repository || owner instanceof DefaultModelRepository standard
                                     && standard.sharesReadContext(repository) ? context : null;
    }

    /** Binds replay reads to their original input without joining live mutation/conflict tracking. */
    public CommitAttempt withReplayReads(ModelRepository repository, ModelReadBoundary boundary,
                                         ModelEventMembership membership, LongSupplier storageFence) {
        replayRepository = repository;
        replayBoundary = boundary;
        replayMembership = membership;
        replayStorageFence = storageFence;
        return this;
    }

    /** The stored event currently being applied, independent of its published message metadata. */
    public ModelEventMembership replayMembership() {
        return replayMembership;
    }

    /** Lazily supplies the durable erasure fence of the reconstruction that is applying this event. */
    public LongSupplier replayStorageFence() {
        return replayStorageFence;
    }

    /** Returns this repository's active replay input; never borrows another application's or namespace's context. */
    public static CommitAttempt currentReplayContext(ModelRepository repository) {
        CommitAttempt context = graphInvocation.get();
        if (!Entity.isLoading() || context == null || context.replayRepository == null) { return null; }
        ModelRepository owner = context.replayRepository;
        return owner == repository || owner instanceof DefaultModelRepository standard
                                     && standard.sharesReadContext(repository) ? context : null;
    }

    /** Input boundary for lazy Graph values and relationships, including earlier stored commit substeps. */
    public ModelReadBoundary graphReadBoundary() {
        return replayBoundary == null ? ModelReadBoundary.state(readStateIndex(), !readsDurableStateOnly())
                : replayBoundary;
    }

    void durableReadsOnly() { durableReadsOnly = true; }

    /** Whether this independent operation excludes uncommitted message-batch overlays. */
    public boolean readsDurableStateOnly() {
        return durableReadsOnly || graphReadOwner != null && graphReadOwner.durableReadsOnly;
    }

    boolean mutationContext() { return graphReadOwner != null && !Entity.isLoading(); }

    ModelReducer.SubstepResolver readResolver() {
        return graphReadOwner == null ? readResolver : graphReadOwner.readResolver;
    }

    void joinReads(CommitAttempt parent) {
        insideCheck = true;
        selectionOwner = parent.selectionOwner;
        readCollector = parent.readCollector;
        // Applies that a nested check runs only inform that check. They are apply reads of the active mutation only
        // when the check itself was started by one of its applies.
        checkReadsOnly = parent.readCollector == null || parent.checkReadsOnly;
        bindGraphReads(parent.graphReadOwner);
        targets().forEach(target -> recordGraphValue(this, target.modelId(), target.modelType()));
        recordAncestorReads(readCollector != null);
    }

    /** Attaches the same attempt provenance to a repository-created Graph without changing its snapshot. */
    public <T> Graph<T> trackGraph(Graph<T> graph, ModelRepository repository) {
        return graphReadOwner == null ? graph : Graphs.withReadContext(graph,
                new GraphReadContext(graphReadOwner, graphReadOwner.graphReadGeneration, repository, readStateIndex()));
    }

    record GraphReadContext(CommitAttempt owner, long generation, ModelRepository repository, long boundary) {
    }

    static <T> Graph<T> historicalGraph(Graph<T> graph) {
        return graph == null || !(graph instanceof GraphView<?> view)
               || view.context().readContext() == null ? graph : Graphs.withReadContext(graph, null);
    }

    private List<ModelAliasSelection> identitySelections = List.of();
    private List<io.fluxzero.common.api.modeling.ModelAliasObservation> identityObservations = List.of();
    private Map<String, io.fluxzero.common.api.modeling.ModelAliasObservation> identityReads;
    private Set<String> aliasCreations;

    CommitAttempt withIdentitySelections(List<ModelAliasSelection> selections,
                                        List<io.fluxzero.common.api.modeling.ModelAliasObservation> observations) {
        identitySelections = List.copyOf(selections);
        identityObservations = List.copyOf(observations);
        return this;
    }

    /** Alias mapping observations retained independently of assertion-only dependencies. */
    public List<io.fluxzero.common.api.modeling.ModelAliasObservation> identityReads() {
        return identityReads == null ? List.of() : List.copyOf(identityReads.values());
    }

    /** Starts the replay bindings of alias lookups. Other bindings start with a class name followed by a colon. */
    private static final String ALIAS_LOOKUP = "$alias:";
    /** The context that retains the alias selections of the update being applied; derived contexts share it. */
    private CommitAttempt selectionOwner = this;
    /** Selected Model id by {@link #aliasLookupKey lookup key}; null if replay resolves the lookup as usual. */
    private Map<String, String> lookupSelections;
    /** The Models that the ids in the payload selected for an apply. */
    private Map<String, String> injectedSelections;
    private Map<String, String> replayedSelections;
    /** Whether an apply or assertion started this context to check another update. */
    private boolean insideCheck;

    /** Binds the alias selections retained with a stored event to the context that rebuilds a Model from it. */
    public CommitAttempt withAliasSelections(Map<String, String> retainedSelections) {
        replayedSelections = retainedSelections;
        return this;
    }

    /** Reads the alias selections retained with a stored event; empty if it has none. */
    public static Map<String, String> retainedAliasSelections(DeserializingMessage event) {
        String bindings = event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
        return bindings == null || !bindings.contains("\"" + ALIAS_LOOKUP) ? Map.of()
                : JsonUtils.fromJson(bindings, factory ->
                        factory.constructMapType(LinkedHashMap.class, String.class, String.class));
    }

    /** The alias selections of the replayed event; empty if it has none. */
    public Map<String, String> replayedAliasSelections() {
        return selectionOwner.replayedSelections == null ? Map.of() : selectionOwner.replayedSelections;
    }

    /**
     * The id of the Model that was injected for {@code modelId} when the event was applied, or null if the event did
     * not retain it. It equals {@code modelId} if no Model was selected through an alias.
     */
    public static String injectedSelection(Map<String, String> retainedSelections, String modelId) {
        if (retainedSelections.isEmpty()) { return null; }
        String key = injectedAliasKey(modelId);
        return retainedSelections.containsKey(key) ? selectedOwner(retainedSelections.get(key), modelId) : null;
    }

    /** Differs from every {@link #aliasLookupKey lookup key}, so a lookup never decides which Model is injected. */
    private static String injectedAliasKey(String modelId) {
        return ALIAS_LOOKUP + "param:" + ConsistentHashing.computeSegment(modelId, 1 << 16);
    }

    /**
     * Records which Models the ids in the payload select for an apply: the id of the Model, or an empty id if the
     * payload id may be an alias but selected nothing. Replay does not run the checks inside an apply.
     */
    private void recordInjectedSelections() {
        List<MutationPlan.ResolvedModel> targets = resolution.models();
        if (insideCheck || aliasSelections.isEmpty() && targets.size() == 1 && targets.getFirst().access().writes()) {
            return;
        }
        synchronized (selectionOwner) {
            if (selectionOwner.injectedSelections == null) { selectionOwner.injectedSelections = new HashMap<>(); }
            Map<String, String> selections = selectionOwner.injectedSelections;
            aliasSelections.forEach((alias, id) -> {
                if (!alias.equals(id)) { recordInjectedSelection(selections, alias, id); }
            });
            for (MutationPlan.ResolvedModel target : targets) {
                String id = target.modelId();
                Entity<?> entity = entities.get(id);
                boolean absent = !target.access().writes() && (entity == null || entity.isEmpty())
                                 && (EntityMetadata.of(target.modelType()).hasAliases()
                                     || Modifier.isAbstract(target.modelType().getModifiers()));
                recordInjectedSelection(selections, id, absent ? "" : id);
            }
        }
    }

    /** A later phase may find a Model that was still absent. Selections that contradict each other are not retained. */
    private static void recordInjectedSelection(Map<String, String> selections, String payloadId, String selected) {
        selections.merge(payloadId, selected, (first, next) ->
                first.isEmpty() || first.equals(next) ? next : payloadId);
    }

    /**
     * Replay bindings of the injected Models. A Model that was selected by its own id needs none, but other payload ids
     * with the same key must not decide for it either.
     */
    private static Map<String, String> injectedBindings(Map<String, String> selections) {
        Map<String, String> result = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        selections.forEach((payloadId, selected) -> {
            String key = injectedAliasKey(payloadId);
            String previous = result.putIfAbsent(key, selected);
            if (selected.equals(payloadId) || previous != null && !previous.equals(selected)) { ambiguous.add(key); }
        });
        result.keySet().removeAll(ambiguous);
        return result;
    }

    /** Shares the alias selections with a context that was loaded while an apply ran. */
    public CommitAttempt withAliasSelections(CommitAttempt source) {
        selectionOwner = source.selectionOwner;
        return this;
    }

    /**
     * The id of the Model that a lookup selected when the replayed update was applied, or null to resolve it as usual.
     * It equals {@code primary} if the lookup did not select a Model through an alias.
     */
    String replayedSelection(Object requested, String primary, Class<?> type) {
        Map<String, String> selections = selectionOwner.replayedSelections;
        if (selections == null || !Entity.isLoading()) { return null; }
        String key = aliasLookupKey(requested.toString(), primary, type);
        return selections.containsKey(key) ? selectedOwner(selections.get(key), primary) : null;
    }

    /** An empty owner, which is read as null, means that the lookup did not select a Model through an alias. */
    private static String selectedOwner(String retained, String primary) {
        return retained == null || retained.isEmpty() ? primary : retained;
    }

    /**
     * Identifies a lookup among the few of one update. The looked-up value may be protected, so an event only gets this
     * 16-bit hash, which many values share. Lookups with the same key but different results are not retained.
     */
    static String aliasLookupKey(String requested, String primary, Class<?> type) {
        return ALIAS_LOOKUP + ConsistentHashing.computeSegment(
                type.getSimpleName() + ":" + primary + ":" + requested, 1 << 16);
    }

    private void recordAliasSelection(String key, String owner) {
        if (!collectsApplyReads()) { return; }
        synchronized (selectionOwner) {
            if (selectionOwner.lookupSelections == null) { selectionOwner.lookupSelections = new HashMap<>(); }
            Map<String, String> selections = selectionOwner.lookupSelections;
            if (selections.containsKey(key) && !Objects.equals(owner, selections.get(key))) { owner = null; }
            selections.put(key, owner);
        }
    }

    Map<String, String> aliasReplayBindings() {
        if (identitySelections.isEmpty() && selectionOwner.lookupSelections == null
            && selectionOwner.injectedSelections == null) { return Map.of(); }
        Map<String, String> result = new LinkedHashMap<>();
        for (var selection : identitySelections) {
            for (var selector : selection.target().values()) {
                result.put(selection.target().modelType().getName() + ":" + selector.property().property().name(),
                           selection.owner() == null ? "" : selection.owner());
            }
        }
        synchronized (selectionOwner) {
            if (selectionOwner.lookupSelections != null) {
                selectionOwner.lookupSelections.forEach((key, owner) -> {
                    if (owner != null) { result.put(key, owner); }
                });
            }
            if (selectionOwner.injectedSelections != null) {
                result.putAll(injectedBindings(selectionOwner.injectedSelections));
            }
        }
        return Map.copyOf(result);
    }

    boolean aliasCreation(Class<?> type, Object value, String id) {
        if (identitySelections.isEmpty()) { return false; }
        List<ModelAliasSelection> candidates = identitySelections.stream()
                .filter(selection -> selection.writable() && selection.owner() == null && selection.accepts(type)).toList();
        if (candidates.isEmpty()) { return false; }
        candidates.forEach(selection -> selection.validate(value));
        Map<String, Entity<?>> visible = graphEntities();
        CommitAttempt loaded = readResolver().resolveValidation(id, type, readStateIndex(), visible).withEntities(visible);
        Entity<?> before = loaded.entity(id);
        if (before != null && before.isPresent()) {
            throw new IllegalStateException("Alias creation returned existing primary model '" + id + "'");
        }
        loaded.joinReads(this);
        CommitAttempt owner = graphReadOwner;
        owner.writableReadEntities().put(id, before);
        if (aliasCreations == null) { aliasCreations = new LinkedHashSet<>(); }
        aliasCreations.add(id);
        return true;
    }

    boolean isAliasCreationTarget(String id) { return aliasCreations != null && aliasCreations.contains(id); }

    void validateAliasResults(List<Change> changes) {
        for (ModelAliasSelection selection : identitySelections) {
            if (!selection.writable() || !selection.requireResultMatch()) { continue; }
            List<Change> selected = changes.stream().filter(change -> selection.accepts(change.modelType())
                    && (selection.owner() == null || selection.owner().equals(change.modelId()))).toList();
            if (selected.size() != 1) {
                throw new IllegalStateException("Alias selection requires exactly one matching Apply result for "
                        + selection.target().modelType().getName());
            }
            selection.validate(selected.getFirst().after());
        }
    }

    CommitAttempt graphReadOwner() { return graphReadOwner; }

    void bindGraphReads(CommitAttempt owner) {
        graphReadOwner = owner;
        entities.values().forEach(owner::noteRead);
        for (var observation : identityObservations) {
            if (owner.identityReads == null) { owner.identityReads = new LinkedHashMap<>(); }
            var previous = owner.identityReads.putIfAbsent(observation.alias(), observation);
            if (previous != null && !previous.equals(observation)) {
                throw new ReadBoundaryConflict(observation.alias(), readStateIndex());
            }
        }
        if (deferredBoundary != null) { owner.deferredBoundary = deferredBoundary; }
        recordAncestorReads(false);
    }

    /** Retains identity-only proof used to resolve indirect injected Models at this context's pinned boundary. */
    public CommitAttempt withAncestorReads(ModelAncestorResolver.AncestorReads reads) {
        if (reads != null && reads.stateIndex() != readStateIndex) {
            throw new IllegalArgumentException("Ancestor proof must use the loaded context's pinned boundary");
        }
        ancestorReads = reads;
        return this;
    }

    /** Returns the proof accompanying this context's ancestor selection, or {@code null} for direct targets. */
    public ModelAncestorResolver.AncestorReads ancestorReads() {
        return ancestorReads;
    }

    /** Retains the lookup names that resolved injected read-only targets, including unresolved aliases. */
    public CommitAttempt withAliasResolutions(Map<String, String> aliases) {
        aliasResolutions = Map.copyOf(aliases);
        aliasSelections = aliasResolutions;
        return this;
    }

    /** Internal loading provenance, separate from the canonically keyed loaded Models. */
    public Map<String, String> aliasResolutions() { return aliasResolutions; }

    GraphReadProof injectedAliasReadProof(String modelId) {
        if (graphReadOwner == null || aliasResolutions.isEmpty()) { return null; }
        GraphReadProof proof = null;
        for (var entry : aliasResolutions.entrySet()) {
            if (aliasSelections.get(entry.getKey()).equals(modelId)) {
                if (proof == null) { proof = new GraphReadProof(graphReadOwner); }
                proof.aliases.add(new AliasRead(entry.getKey(), entry.getValue()));
                if (!entry.getValue().equals(modelId)) { proof.aliases.add(new AliasRead(entry.getKey(), modelId)); }
            }
        }
        return proof;
    }

    void recordAncestorReads(boolean apply) {
        if (ancestorReads == null || graphReadOwner == null) {
            return;
        }
        Set<String> previous = readCollector;
        if (apply && readCollector == null) {
            throw new IllegalStateException("Apply ancestor reads require an active apply collector");
        }
        if (!apply) {
            readCollector = null;
        }
        try {
            // A Model that only links the ancestry is not read as a value: changing it without deleting or
            // re-parenting it leaves the selection intact, and both of those move its relationship read below.
            Set<String> links = new java.util.HashSet<>(ancestorReads.parentCollections());
            targets().forEach(target -> links.remove(target.modelId()));
            ancestorReads.modelTypes().forEach((id, type) -> {
                if (!links.contains(id)) {
                    recordGraphValue(this, id, type);
                }
            });
            recordMissing(this, ancestorReads);
            ancestorReads.parentCollections().forEach(id -> recordGraphRelationship(this,
                    new ModelRelationshipRead(id, ModelRelationshipRead.Direction.PARENTS, null)));
        } finally {
            readCollector = previous;
        }
    }

    /**
     * Whether a Model or aggregate is being changed, checked or rebuilt on this thread. What that code does to another
     * Graph or Model is part of the result that it returns, and never a commit of its own.
     */
    static boolean insideEvaluation() {
        return graphInvocation.get() != null || Entity.isLoading() || Entity.isApplying()
               || ImmutableRoot.isReplayingModel() || DefaultEntityHelper.isEvaluating();
    }

    /** The evaluation, if any, in which the function of a changed Graph runs. */
    private static final ThreadLocal<Optional<CommitAttempt>> changeEvaluation = new ThreadLocal<>();

    /**
     * Guards the function of a changed Graph. The function can run again on a later state, so it can only read: it cannot
     * start updates itself. It gets the message that was handled when the Graph was changed as the current message.
     */
    static <T> UnaryOperator<T> change(UnaryOperator<T> function) {
        DeserializingMessage message = DeserializingMessage.getCurrent();
        return value -> {
            Optional<CommitAttempt> previous = changeEvaluation.get();
            changeEvaluation.set(Optional.ofNullable(graphInvocation.get()));
            try {
                return DeserializingMessage.withCurrent(message, () -> function.apply(value));
            } finally {
                if (previous == null) { changeEvaluation.remove(); } else { changeEvaluation.set(previous); }
            }
        };
    }

    /** Refuses a commit by the function of a changed Graph. A check that the function starts can still compute updates. */
    static void requireOutsideChange() {
        Optional<CommitAttempt> evaluation = changeEvaluation.get();
        if (evaluation != null && evaluation.orElse(null) == graphInvocation.get()) {
            throw new IllegalStateException(
                    "The function of Graph.update can run more than once, so it cannot store other changes. Make those before "
                    + "or after the update, or let an @InterceptApply method return the updates that belong together.");
        }
    }

    static <R> R withGraphReads(CommitAttempt context, Supplier<R> action) {
        CommitAttempt previous = graphInvocation.get();
        CommitAttempt owner = context.graphReadOwner;
        if (owner == null && previous == null && context.replayRepository == null) {
            return action.get();
        }
        CommitAttempt previousInvocation = owner == null ? null : owner.activeGraphInvocation;
        if (owner != null) {
            owner.activeGraphInvocation = context;
        }
        graphInvocation.set(context);
        try {
            return action.get();
        } finally {
            if (owner != null) {
                owner.activeGraphInvocation = previousInvocation;
            }
            if (previous == null) {
                graphInvocation.remove();
            } else {
                graphInvocation.set(previous);
            }
        }
    }

    static void graphValueRead(GraphView<?> graph) {
        CommitAttempt context = graphReadContext(graph);
        if (context == null) {
            ApplyReads.noteOther();
            return;
        }
        if (graph.node().data().type() == null) {
            throw graph.node().data().unknownType();
        }
        replayGraphReads(graph, graph.context().readProof());
        String modelId = graph.node().data().id();
        graphAliasRead(graph);
        recordGraphValue(context, modelId, graph.node().data().type());
        // Keep the already loaded revision, not just its identity. A dynamic @Apply result may
        // promote this read to a write; treating it as a new model loses its expected sequence.
        // A value that was only changed in memory is not a revision either.
        Entity<?> loaded = graph.node().data().entityResolved ? graph.state().loaded(graph.node().data()) : null;
        if (loaded != null) {
            CommitAttempt owner = context.graphReadOwner;
            synchronized (owner) {
                owner.writableReadEntities().put(modelId, loaded);
                owner.noteRead(loaded);
            }
        }
    }

    /**
     * Retains the revision that an {@code @Apply} changes through a Graph, as reading its value would. Elsewhere the
     * staged change itself carries that revision, and an extra read could reject a conflict that may be accepted.
     */
    static void graphChangeRead(GraphView<?> graph) {
        CommitAttempt context = graphReadContext(graph);
        if (context != null && context.readCollector != null) {
            graphValueRead(graph);
        }
    }

    Entity<?> graphReadEntity(String modelId) {
        CommitAttempt owner = graphReadOwner == null ? this : graphReadOwner;
        synchronized (owner) {
            return owner.graphReadEntities.get(modelId);
        }
    }

    /**
     * Whether a Model that was read or changed here was changed at or after this index. If so, the message with this index
     * may have been handled before.
     */
    public boolean changedSince(long index) { return newestRead >= index; }

    /** Without the index of its last event, as for a snapshot or document, the time of the last commit of a Model counts. */
    private synchronized void noteRead(Entity<?> entity) {
        if (entity instanceof ModelRoot<?> model) {
            newestRead = Math.max(newestRead, model.lastEventIndex() != null ? model.lastEventIndex()
                    : maxIndexFromMillis(millisFromIndex(model.stateIndex())));
        }
    }

    private Map<String, Entity<?>> writableReadEntities() {
        if (graphReadEntities.isEmpty()) { graphReadEntities = new LinkedHashMap<>(); }
        return graphReadEntities;
    }

    /** The revisions that Models had before this evaluation first changed them. */
    private Map<String, Entity<?>> origins = Map.of();
    private Map<String, Entity<?>> staged = Map.of();

    /**
     * The Models that later parts of this evaluation see instead of the stored ones: those of an enclosing evaluation or
     * a checked Graph, and the latest revision of each Model that was changed since, which leads to all that it replaced.
     */
    Map<String, Entity<?>> staged() { return staged; }

    void startStaging() {
        staged = new LinkedHashMap<>();
        origins = new LinkedHashMap<>();
        steps = List.of();
        changes = List.of();
    }

    /** Original revision of a Model that this evaluation changed. */
    public Entity<?> origin(String modelId) { return origins.get(modelId); }

    /** What this evaluation sees before the first of its changes. */
    Map<String, Entity<?>> initialState() {
        Map<String, Entity<?>> result = new LinkedHashMap<>(staged);
        // Without an origin, a Model was deleted along with its parent and never read.
        changes.forEach(change -> result.remove(change.modelId()));
        result.putAll(origins);
        return result;
    }

    /**
     * Makes these changes of the Models in {@code context} visible to later parts of this evaluation. A merged change
     * replaces the previous one of the same Model.
     */
    void stage(CommitAttempt context, List<Change> changes, boolean merged) {
        for (Change change : changes) {
            Entity<?> before = context.visible(change.modelId());
            if (merged && before instanceof ImmutableModelRoot<?> root && root.replaced() != null) { before = root.replaced(); }
            if (before == null) { before = initial(change, null); }
            origins.putIfAbsent(change.modelId(), before);
            staged.put(change.modelId(), revised(before, change));
        }
    }

    /** Makes the deletion of Models along with their parents visible, with the revision for a Model that was not read. */
    void stageDeletions(List<Change> deletions, Function<Change, Entity<?>> unread) {
        for (Change change : deletions) {
            Entity<?> before = staged.getOrDefault(change.modelId(), graphReadEntity(change.modelId()));
            if (before != null) { origins.putIfAbsent(change.modelId(), before); }
            staged.put(change.modelId(), before == null ? unread.apply(change) : revised(before, change));
        }
    }

    /** The loaded or staged revision that this context holds of a Model, or the one that was read through a Graph. */
    Entity<?> visible(String modelId) {
        Entity<?> result = entities.get(modelId);
        if (result == null && graphOverlayEntities != null) { result = graphOverlayEntities.get(modelId); }
        return result == null ? graphReadEntity(modelId) : result;
    }

    /** Whether a Graph read this Model, or what this evaluation sees of it is not the stored value. */
    boolean known(String modelId) {
        return graphReadEntity(modelId) != null || !entities.containsKey(modelId) && visible(modelId) != null;
    }

    /** The revision to which a change leads. A change without event and state would not make one as a commit either. */
    static Entity<?> revised(Entity<?> before, Change change) {
        if (before == null) { return initial(change, change.after()); }
        return !change.revises() ? before : withValue(
                before, change.after() == null ? change.modelType() : change.after().getClass(), change.after(), before);
    }

    /** The Models that this evaluation changed. */
    Map<String, Entity<?>> changedEntities() {
        Map<String, Entity<?>> result = new LinkedHashMap<>();
        changes.stream().filter(change -> change.updateState() && !change.deadlineOnly())
                .forEach(change -> result.put(change.modelId(), staged.get(change.modelId())));
        return result;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Entity<?> initial(Change change, Object value) {
        Class type = value == null ? change.modelType() : value.getClass();
        return ImmutableModelRoot.initial(change.modelId(), type, EntityMetadata.of(type).entityIdName(), value);
    }

    private volatile NestedUpdates nestedUpdates;

    /** Runs a part of this evaluation in which updates that an apply starts are treated as given. */
    <R> R withNestedUpdates(NestedUpdates updates, Supplier<R> evaluation) {
        CommitAttempt owner = graphReadOwner == null ? this : graphReadOwner;
        NestedUpdates previous = owner.nestedUpdates;
        owner.nestedUpdates = updates;
        try {
            return evaluation.get();
        } finally {
            owner.nestedUpdates = previous;
        }
    }

    /**
     * What happens to an explicit update that this thread starts; null when it is a separate commit. Only those of an
     * {@code @Apply} method belong to the evaluation that runs it. A rule or interceptor may store something of its own
     * and refuse the update after that.
     */
    static NestedUpdates nestedUpdates(ModelRepository repository) {
        CommitAttempt context = currentReadContext(repository);
        if (context == null) { return null; }
        NestedUpdates updates = context.graphReadOwner.nestedUpdates;
        return updates == null || updates.purpose() != NestedUpdates.Purpose.REPLAY && !Graph.isApplying()
                ? null : updates;
    }

    /**
     * Must be called before the current thread stores or sends anything by itself, because an evaluation that is
     * repeated would do that again. If the thread is evaluating an update, this stops that evaluation unless its state
     * is the current one and all earlier commits of its segment had ended when it started. It is then repeated.
     */
    public static void beforeEffect() {
        CommitAttempt context = graphInvocation.get();
        if (context != null && context.graphReadOwner != null && context.graphReadOwner.readResolver != null) {
            ModelBatchScope.beforeEffect();
            context.graphReadOwner.readResolver.confirmState();
        }
    }

    /**
     * Whether an explicit update on this thread belongs to an active evaluation, so that it may not continue as a
     * separate commit on another thread.
     */
    public static boolean ownsNestedUpdates(ModelRepository repository) {
        return nestedUpdates(repository) != null;
    }

    /**
     * Explicit updates that {@code @Apply} methods start while an update is evaluated. They become later substeps of
     * that same evaluation: they are committed or refused together with it, and a retry starts them again.
     */
    static final class NestedUpdates {
        enum Purpose {
            COMMIT,
            /** Nothing is stored: the updates are checked with the update that starts them. */
            CHECK,
            /** The updates were accepted before and are applied on their own, so nothing is done with them here. */
            REPLAY
        }

        private final Purpose purpose;
        private final boolean open;
        private List<DeserializingMessage> added;
        private Throwable refusal;

        NestedUpdates(Purpose purpose, boolean open) {
            this.purpose = purpose;
            this.open = open;
        }

        Purpose purpose() { return purpose; }

        /** Returns false if the evaluation of substeps has ended. */
        synchronized boolean add(DeserializingMessage update) {
            if (!open) { return false; }
            if (added == null) { added = new ArrayList<>(); }
            added.add(update);
            return true;
        }

        /**
         * Refuses the whole evaluation, also when the method that started the update ignores the failure. Returns false
         * if the evaluation of substeps has ended.
         */
        synchronized boolean refuse(Throwable failure) {
            if (!open) { return false; }
            if (refusal == null) { refusal = failure; }
            return true;
        }

        synchronized boolean isEmpty() { return added == null && refusal == null; }

        @lombok.SneakyThrows
        synchronized List<DeserializingMessage> take() {
            if (refusal != null) { throw refusal; }
            List<DeserializingMessage> result = added == null ? List.of() : added;
            added = null;
            return result;
        }
    }

    /**
     * Must be called if a local handler failed and the caller would only log that. If the handler could not store
     * something because the evaluation that it is a part of has to be repeated, nothing failed: this then stops that
     * evaluation.
     */
    @lombok.SneakyThrows
    public static void stopIfRepeated(Throwable failure) {
        Throwable signal = repeatSignal(failure);
        if (signal != null) { throw signal; }
    }

    /** Whether this only tells that the current evaluation is repeated, possibly wrapped by what it passed through. */
    public static boolean isRepeated(Throwable failure) { return repeatSignal(failure) != null; }

    private static Throwable repeatSignal(Throwable failure) {
        CommitAttempt evaluation = activeEvaluation();
        if (evaluation == null) { return null; }
        // The limit guards against causes that refer to each other.
        for (int depth = 0; failure != null && depth < 20; depth++, failure = failure.getCause()) {
            if (failure instanceof RepeatSignal signal && signal.evaluation == evaluation) { return failure; }
        }
        return null;
    }

    /** Internal signal: the evaluation may have missed a commit, so it is repeated on the current state. */
    static final class StaleState extends RepeatSignal {
        StaleState() { super("Something was committed after the state on which an update is evaluated", false); }
    }

    /** A changed Graph was loaded at another revision of its Model than the one on which the commit is based. */
    static final class StaleGraph extends IllegalStateException {
        StaleGraph(String message) { super(message); }
    }

    private NestedCheck nestedCheck;

    NestedCheck nestedCheck() { return nestedCheck; }

    /** Marks this attempt as a check inside an active mutation; restore it once the check has finished. */
    NestedCheck nestedCheck(CommitAttempt parent) { return nestedCheck = new NestedCheck(parent.graphReadOwner); }

    /**
     * Keeps what a nested check stages for itself out of the active mutation. A Graph read in the check returns the
     * staged value; the mutation must keep the loaded revision instead, or it would take a preview for stored state.
     */
    static final class NestedCheck {
        private final CommitAttempt owner;
        private final Map<String, Entity<?>> known;
        /** The loaded revisions of the staged Models; the value is null when there is none. */
        private final Map<String, Entity<?>> origins = new LinkedHashMap<>();
        private final Set<String> unread = new LinkedHashSet<>();

        private NestedCheck(CommitAttempt owner) {
            this.owner = owner;
            synchronized (owner) {
                known = new LinkedHashMap<>(owner.graphReadEntities);
            }
        }

        /** Notes the changes before later parts of the check can read them. */
        void stage(CommitAttempt context, List<Change> changes) {
            synchronized (owner) {
                for (Change change : changes) {
                    String id = change.modelId();
                    if (origins.containsKey(id)) { continue; }
                    Entity<?> read = owner.graphReadEntities.get(id);
                    Entity<?> loaded = context.entities.get(id);
                    origins.put(id, loaded == null ? read : loaded);
                    if (read == null) { unread.add(id); }
                }
            }
        }

        /** Notes the Models whose values exist only in the checked Graph, so that nothing keeps those values. */
        void overlay(Set<String> modelIds) {
            synchronized (owner) {
                for (String id : modelIds) {
                    origins.putIfAbsent(id, null);
                    if (!known.containsKey(id)) { unread.add(id); }
                }
            }
        }

        void restore() {
            synchronized (owner) {
                if (owner.graphReadEntities.isEmpty()) { return; }
                origins.forEach((id, origin) -> {
                    Entity<?> current = owner.graphReadEntities.get(id);
                    boolean read = current != null && current != (unread.contains(id) ? origin : known.get(id));
                    Entity<?> retained = read && origin != null ? origin : known.get(id);
                    if (retained == null) { owner.graphReadEntities.remove(id); }
                    else { owner.graphReadEntities.put(id, retained); }
                });
            }
        }
    }

    private static void recordGraphValue(CommitAttempt context, String id, Class<?> type) {
        CommitAttempt owner = context.graphReadOwner;
        ApplyReads.noteModel(owner, id);
        synchronized (owner) {
            if (owner.graphReadTypes == null) {
                owner.graphReadTypes = new LinkedHashMap<>();
                owner.graphApplyReads = new LinkedHashSet<>();
            }
            owner.graphReadTypes.putIfAbsent(id, type);
            if (context.collectsApplyReads()) {
                owner.graphApplyReads.add(id);
            }
            if (owner.graphCaptures != null) {
                for (GraphReadProof capture : owner.graphCaptures) {
                    capture.values.putIfAbsent(id, type);
                }
            }
        }
    }

    static void graphRelationshipRead(GraphView<?> graph,
                                     ModelRelationshipRead.Direction direction, String path) {
        CommitAttempt context = graphReadContext(graph);
        if (context == null) {
            ApplyReads.noteOther();
            return;
        }
        replayGraphReads(graph, graph.context().readProof());
        graphAliasRead(graph);
        recordGraphRelationship(context, new ModelRelationshipRead(graph.id().toString(), direction, path));
    }

    static void graphAliasRead(GraphView<?> graph) {
        replayGraphReads(graph, graph.context().readProof());
        if (!graph.state().hasAliasReads()) { return; }
        CommitAttempt context = graphReadContext(graph);
        if (context != null) {
            graph.state().readSelection(context::recordAliasSelection);
            graph.state().readAliases((alias, owner) -> recordGraphAlias(context, alias, owner));
        }
    }

    static GraphReadProof aliasReadProof(GraphView<?> graph) {
        GraphReadProof retained = graph.context().readProof();
        if (!graph.state().hasAliasReads() && retained == null) { return null; }
        CommitAttempt context = graphReadContext(graph);
        if (context == null) { return null; }
        if (!graph.state().hasAliasReads()) { return retained; }
        GraphReadProof proof = new GraphReadProof(context.graphReadOwner);
        graph.state().readSelection((key, owner) -> {
            proof.selections.put(key, owner);
            context.recordAliasSelection(key, owner);
        });
        graph.state().readAliases((alias, owner) -> {
            proof.aliases.add(new AliasRead(alias, owner));
            recordGraphAlias(context, alias, owner);
        });
        return mergeGraphReads(retained, proof);
    }

    static GraphReadProof mergeGraphReads(GraphReadProof first, GraphReadProof second) {
        if (first == null || first == second) { return second; }
        if (second == null) { return first; }
        if (first.owner != second.owner || first.generation != second.generation) {
            throw new IllegalStateException("Cannot combine Graph reads from different commit attempts");
        }
        GraphReadProof result = new GraphReadProof(first.owner);
        result.values.putAll(first.values);
        result.values.putAll(second.values);
        result.relationships.addAll(first.relationships);
        result.relationships.addAll(second.relationships);
        result.missing.addAll(first.missing);
        result.missing.addAll(second.missing);
        result.aliases.addAll(first.aliases);
        result.aliases.addAll(second.aliases);
        result.selections.putAll(first.selections);
        result.selections.putAll(second.selections);
        return result;
    }

    private static void recordGraphAlias(CommitAttempt context, String alias, String resolvedId) {
        CommitAttempt owner = context.graphReadOwner;
        ApplyReads.noteOther(owner);
        synchronized (owner) {
            owner.startAliasReads();
            owner.graphAliases.add(alias);
            owner.graphAliasHeads.add(alias);
            owner.graphAliasHeads.add(resolvedId);
            if (context.collectsApplyReads()) {
                owner.graphApplyAliases.add(alias);
                owner.graphApplyAliasHeads.add(alias);
                owner.graphApplyAliasHeads.add(resolvedId);
            }
            if (owner.graphCaptures != null) {
                for (GraphReadProof capture : owner.graphCaptures) {
                    capture.aliases.add(new AliasRead(alias, resolvedId));
                }
            }
        }
    }

    private void startAliasReads() {
        if (graphAliases != null) { return; }
        graphAliases = new LinkedHashSet<>();
        graphApplyAliases = new LinkedHashSet<>();
        graphAliasHeads = new LinkedHashSet<>();
        graphApplyAliasHeads = new LinkedHashSet<>();
    }

    /** Notes that a Model was looked for and did not exist, so that creating it makes a difference. */
    static void graphMissingRead(GraphView<?> graph, String modelId) {
        CommitAttempt context = graphReadContext(graph);
        if (context != null) { recordMissing(context, modelId); }
    }

    private static void recordMissing(CommitAttempt context, String modelId) {
        CommitAttempt owner = context.graphReadOwner;
        ApplyReads.noteOther(owner);
        synchronized (owner) {
            owner.startAliasReads();
            owner.graphAliasHeads.add(modelId);
            if (context.collectsApplyReads()) { owner.graphApplyAliasHeads.add(modelId); }
            if (owner.graphCaptures != null) {
                owner.graphCaptures.forEach(capture -> capture.missing.add(modelId));
            }
        }
    }

    private static void recordMissing(CommitAttempt context, ModelAncestorResolver.AncestorReads reads) {
        reads.parentCollections().stream().filter(id -> !reads.modelTypes().containsKey(id))
                .forEach(id -> recordMissing(context, id));
    }

    private static void recordGraphRelationship(CommitAttempt context, ModelRelationshipRead read) {
        CommitAttempt owner = context.graphReadOwner;
        ApplyReads.noteOther(owner);
        synchronized (owner) {
            if (owner.graphRelationships == null) {
                owner.graphRelationships = new LinkedHashSet<>();
                owner.graphApplyRelationships = new LinkedHashSet<>();
            }
            owner.graphRelationships.add(read);
            if (context.collectsApplyReads()) {
                owner.graphApplyRelationships.add(read);
            }
            if (owner.graphCaptures != null) {
                for (GraphReadProof capture : owner.graphCaptures) {
                    capture.relationships.add(read);
                }
            }
        }
    }

    static boolean tracksGraph(GraphView<?> graph) {
        return graphReadContext(graph) != null;
    }

    static void graphAncestorsRead(GraphView<?> graph, ModelAncestorResolver.AncestorReads reads) {
        CommitAttempt context = graphReadContext(graph);
        if (context != null) {
            if (reads.stateIndex() != graph.stateIndex()) {
                throw new IllegalStateException("Ancestor traversal changed the pinned Graph boundary");
            }
            reads.modelTypes().forEach((id, type) -> recordGraphValue(context, id, type));
            recordMissing(context, reads);
            reads.parentCollections().forEach(id -> recordGraphRelationship(context,
                    new ModelRelationshipRead(id, ModelRelationshipRead.Direction.PARENTS, null)));
        }
    }

    /** Carries reads through cached transformations without running user mappers or predicates a second time. */
    static final class GraphReadProof {
        private final CommitAttempt owner;
        private final long generation;
        private final Map<String, Class<?>> values = new LinkedHashMap<>();
        private final Set<ModelRelationshipRead> relationships = new LinkedHashSet<>();
        private final Set<AliasRead> aliases = new LinkedHashSet<>();
        private final Set<String> missing = new LinkedHashSet<>();
        private final Map<String, String> selections = new LinkedHashMap<>();

        private GraphReadProof(CommitAttempt owner) {
            this.owner = owner;
            generation = owner.graphReadGeneration;
        }
    }

    private record AliasRead(String alias, String owner) {}

    static <T> T captureGraphReads(GraphView<?> graph, Supplier<T> action, Consumer<GraphReadProof> result) {
        CommitAttempt context = graphReadContext(graph);
        if (context == null) {
            return action.get();
        }
        GraphReadProof proof = new GraphReadProof(context.graphReadOwner);
        synchronized (proof.owner) {
            if (proof.owner.graphCaptures == null) {
                proof.owner.graphCaptures = new ArrayList<>();
            }
            proof.owner.graphCaptures.add(proof);
        }
        try {
            T value = action.get();
            result.accept(proof);
            return value;
        } finally {
            synchronized (proof.owner) {
                proof.owner.graphCaptures.remove(proof);
            }
        }
    }

    static void replayGraphReads(GraphView<?> graph, GraphReadProof proof) {
        if (proof == null) {
            return;
        }
        CommitAttempt context = graphReadContext(graph);
        if (context != null && proof.owner == context.graphReadOwner
            && proof.generation == context.graphReadOwner.graphReadGeneration) {
            synchronized (proof.owner) {
                proof.values.forEach((id, type) -> recordGraphValue(context, id, type));
                proof.relationships.forEach(read -> recordGraphRelationship(context, read));
                proof.missing.forEach(id -> recordMissing(context, id));
                proof.selections.forEach(context::recordAliasSelection);
                proof.aliases.forEach(read -> recordGraphAlias(context, read.alias(), read.owner()));
            }
        }
    }

    private static CommitAttempt graphReadContext(GraphView<?> graph) {
        GraphReadContext provenance = graph.context().readContext();
        if (provenance == null) {
            return null;
        }
        CommitAttempt context = graphInvocation.get();
        if (context != null && context.graphReadOwner == null) {
            return null;
        }
        if (context == null) {
            // Joined parallel scans still belong to the synchronous invocation that owns this injected Graph.
            // Work escaping that invocation cannot silently attach reads to a completed evaluation.
            context = provenance.owner().activeGraphInvocation;
        }
        if (context == null) {
            return null;
        }
        if (provenance.owner() != context.graphReadOwner
            || provenance.generation() != context.graphReadOwner.graphReadGeneration
            || provenance.repository() != graph.state().repository()
            || graph.state().boundary().before()
            || graph.state().boundary().commitId() != null || graph.state().boundary().eventIndex() != null
            || provenance.boundary() != graph.stateIndex()) {
            return null;
        }
        return context;
    }

    /** Returns the relationship dependencies relevant to the policy; ACCEPT excludes assertion-only reads. */
    public List<ModelRelationshipRead> readRelationships(ModelConflictPolicy policy) {
        Set<ModelRelationshipRead> reads =
                ModelConflictPolicy.resolve(policy) == ModelConflictPolicy.ACCEPT
                        ? graphApplyRelationships : graphRelationships;
        return reads == null ? List.of() : List.copyOf(reads);
    }

    /** Returns consumed alias lookups, excluding assertion-only lookups for ACCEPT. */
    public List<String> readAliasIds(ModelConflictPolicy policy) {
        Set<String> reads = ModelConflictPolicy.resolve(policy) == ModelConflictPolicy.ACCEPT
                ? graphApplyAliases : graphAliases;
        return reads == null ? List.of() : List.copyOf(reads);
    }

    private static final MutationPlan.Resolution EMPTY_RESOLUTION =
            new MutationPlan.Resolution(List.of(), List.of());

    private long readStateIndex = -1L;
    private MutationPlan.Resolution resolution = EMPTY_RESOLUTION;
    private Map<String, Entity<?>> entities = Map.of();

    private List<String> readModelIds = List.of();
    private List<String> applyReadModelIds = List.of();
    private Set<String> readCollector;
    private boolean checkReadsOnly;
    private Map<String, Class<?>> readModelTypes = Map.of();
    private List<Step> steps = List.of();
    private List<Change> changes = List.of();
    private Set<String> cascadeRootIds = Set.of();
    private volatile CompletableFuture<Object> completion;
    private boolean submitted;
    private List<io.fluxzero.common.api.modeling.ModelDeadlineUpdate> deadlineUpdates = List.of();
    public List<io.fluxzero.common.api.modeling.ModelDeadlineUpdate> deadlineUpdates() { return deadlineUpdates; }
    public boolean managesDeadlines() { return !deadlineUpdates.isEmpty(); }
    void deadlines(List<io.fluxzero.common.api.modeling.ModelDeadlineUpdate> updates) {
        deadlineUpdates = List.copyOf(updates);
    }

    private java.util.function.LongConsumer deadlineReevaluation;

    void deadlineReevaluation(java.util.function.LongConsumer action) { deadlineReevaluation = action; }

    void reevaluateDeadlines(long cutoff) {
        if (deadlineReevaluation == null || deadlineUpdates.stream().noneMatch(update ->
                update.schedule() != null && update.previousDeadline() != null && update.previousDeadline() <= cutoff)) {
            throw new IllegalStateException("Runtime requested deadline reevaluation without an expired replacement");
        }
        deadlineReevaluation.accept(cutoff);
    }

    void deadlineSteps(List<Step> value) {
        evaluated(readStateIndex(), readModelIds, applyReadModelIds, readModelTypes, value);
    }

    CommitAttempt deadlineContext(Map<String, Entity<?>> values) {
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex();
        result.entities = values;
        if (!localValues.isEmpty()) {
            Map<String, Entity<?>> visible = new LinkedHashMap<>(localValues);
            visible.putAll(values);
            result.graphOverlayEntities = visible;
        }
        result.graphReadOwner = this;
        result.readCollector = new LinkedHashSet<>();
        return result;
    }

    /** Creates an SDK validation context that records ordinary Graph reads against this commit attempt. */
    CommitAttempt validationContext() {
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex();
        if (!localValues.isEmpty()) {
            result.localValues = localValues;
            result.graphOverlayEntities = localValues;
        }
        result.graphReadOwner = this;
        result.readCollector = new LinkedHashSet<>();
        return result;
    }

    void finishDeadlineReads() {
        evaluated(readStateIndex(), readModelIds, applyReadModelIds, readModelTypes, steps);
    }

    /** Merges SDK-provided validation reads into the ordinary commit read sets. */
    void finishValidationReads(Collection<String> applyReads) {
        LinkedHashSet<String> combined = new LinkedHashSet<>(applyReadModelIds);
        combined.addAll(applyReads);
        evaluated(readStateIndex(), readModelIds, combined, readModelTypes, steps);
    }


    CommitAttempt() {
    }

    static CommitAttempt fromSteps(
            long readStateIndex,
            Collection<String> readModelIds,
            Map<String, Class<?>> readModelTypes,
            List<Step> steps) {
        CommitAttempt result = new CommitAttempt();
        result.evaluated(
                readStateIndex, readModelIds, readModelTypes,
                steps);
        return result;
    }

    static CommitAttempt fromChanges(
            long readStateIndex,
            Collection<String> readModelIds,
            Map<String, Class<?>> readModelTypes,
            DeserializingMessage message,
            List<Change> changes) {
        return fromSteps(
                readStateIndex, readModelIds, readModelTypes,
                List.of(new Step(message, changes)));
    }

    /** Creates a loaded begin-state for one resolved target set. */
    public static CommitAttempt create(
            long readStateIndex,
            MutationPlan.Resolution resolution,
            Map<String, ? extends Entity<?>> loadedModels) {
        Objects.requireNonNull(resolution, "resolution");
        Objects.requireNonNull(loadedModels, "loadedModels");
        if (resolution.models().size() == 1 && loadedModels.size() == 1) {
            MutationPlan.ResolvedModel target = resolution.models().getFirst();
            Entity<?> entity = loadedModels.get(target.modelId());
            if (entity == null) {
                throw missing(target, readStateIndex);
            }
            validateLoadedEntity(target, entity);
            CommitAttempt result = new CommitAttempt();
            result.readStateIndex = readStateIndex;
            result.resolution = resolution;
            result.entities = Map.of(target.modelId(), entity);
            return result;
        }
        LinkedHashMap<String, Entity<?>> entities =
                new LinkedHashMap<>(resolution.models().size());
        Map<String, Entity<?>> remaining = new LinkedHashMap<>(loadedModels);
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            Entity<?> entity = remaining.remove(target.modelId());
            if (entity == null) {
                throw missing(target, readStateIndex);
            }
            validateLoadedEntity(target, entity);
            entities.put(target.modelId(), entity);
        }
        if (!remaining.isEmpty()) {
            throw new IllegalArgumentException(
                    "Commit load returned unrelated model IDs %s; only resolved commit targets may enter the context"
                            .formatted(remaining.keySet()));
        }
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex;
        result.resolution = resolution;
        result.entities = immutable(entities);
        return result;
    }

    private static IllegalArgumentException missing(
            MutationPlan.ResolvedModel target, long readStateIndex) {
        return new IllegalArgumentException(
                "Missing loaded model '%s' of type %s at state index %d"
                        .formatted(target.modelId(), target.modelType().getName(), readStateIndex));
    }

    /** Creates the allocation-minimal begin-state used by a direct single-model strategy. */
    public static CommitAttempt createSingle(
            long readStateIndex,
            String modelId,
            Class<?> modelType,
            MutationPlan.Access access,
            List<String> sourceProperties,
            Entity<?> entity) {
        MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                modelId, modelType, access, sourceProperties);
        validateLoadedEntity(target, entity);
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex;
        result.resolution = new MutationPlan.Resolution(List.of(target), List.of());
        result.entities = Map.of(modelId, entity);
        return result;
    }

    private static void validateLoadedEntity(
            MutationPlan.ResolvedModel target, Entity<?> entity) {
        Object loadedId = entity.id();
        if (loadedId == null || !target.modelId().equals(loadedId.toString())) {
            throw new IllegalArgumentException(
                    "Loaded model for '%s' reports ID '%s'".formatted(target.modelId(), loadedId));
        }
        Class<?> loadedType = entity.type();
        // An earlier change in the same commit can have created this Model as a subtype.
        boolean missingSupertype = loadedType != null && entity.isEmpty() && loadedType.isAssignableFrom(target.modelType());
        if (loadedType == null || !missingSupertype && !target.modelType().isAssignableFrom(loadedType)) {
            throw new IncompatibleLoadedType(
                    "Loaded model '%s' has incompatible type %s; expected %s"
                            .formatted(target.modelId(),
                                       loadedType == null ? "null" : loadedType.getName(),
                                       target.modelType().getName()));
        }
    }

    /** Internal signal: a loaded Model does not have the type that an evaluation targets. */
    public static final class IncompatibleLoadedType extends IllegalArgumentException {
        private IncompatibleLoadedType(String message) { super(message); }
    }

    /**
     * Returns the attempt's read state index, using the deferred boundary when one is attached.
     */
    public long readStateIndex() {
        return deferredBoundary == null ? readStateIndex : deferredBoundary.stateIndex;
    }

    /**
     * Returns an immutable list of resolved Model identifiers in resolution order.
     */
    public List<String> modelIds() {
        ArrayList<String> result = new ArrayList<>(resolution.models().size());
        resolution.models().forEach(target -> result.add(target.modelId()));
        return List.copyOf(result);
    }

    /**
     * Returns the Models resolved as targets for this attempt.
     */
    public List<MutationPlan.ResolvedModel> targets() {
        return resolution.models();
    }

    /**
     * Returns the resolved target with the supplied Model identifier, or null if absent.
     */
    public MutationPlan.ResolvedModel target(String modelId) {
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            if (target.modelId().equals(modelId)) {
                return target;
            }
        }
        return null;
    }

    /** Returns the type of the Model that is stored for this target, or the type of the target if there is none. */
    Class<?> storedType(MutationPlan.ResolvedModel target) {
        Entity<?> entity = Modifier.isFinal(target.modelType().getModifiers()) ? null : entities.get(target.modelId());
        Object value = entity == null ? null : entity.get();
        return target.modelType().isInstance(value) ? value.getClass() : target.modelType();
    }

    /**
     * Returns the loaded entity for the Model identifier, or null if absent, and records the identifier when read
     * collection is active.
     */
    public Entity<?> entity(String modelId) {
        if (readCollector != null && modelId != null) {
            readCollector.add(modelId);
        }
        return entities.get(modelId);
    }

    /** Resolves a read binding without weakening the exact identity contract of entity(String). */
    Entity<?> resolveRead(String modelId) {
        return aliasSelections.isEmpty() ? entity(modelId)
                : recordRead(entities.get(aliasSelections.getOrDefault(modelId, modelId)));
    }

    /**
     * Returns the loaded entity map and records all its identifiers when read collection is active.
     */
    public Map<String, Entity<?>> entities() {
        if (readCollector != null) {
            readCollector.addAll(entities.keySet());
        }
        return entities;
    }

    /** Loaded and staged values visible to Graph reads at this attempt's boundary. */
    public Map<String, Entity<?>> graphEntities() {
        Map<String, Entity<?>> direct = entities();
        return graphOverlayEntities == null ? direct : graphOverlayEntities;
    }

    /**
     * Attaches this attempt to the non-null message's context and returns that message.
     */
    public DeserializingMessage attachTo(DeserializingMessage message) {
        return Objects.requireNonNull(message, "message").putContext(CommitAttempt.class, this);
    }

    Entity<?> resolve(Class<?> modelType, String sourceProperty) {
        String entityIdProperty = Objects.requireNonNull(
                EntityMetadata.of(modelType).entityIdName(),
                () -> modelType.getName() + " has no @EntityId");
        if (sourceProperty == null) {
            for (MutationPlan.ResolvedModel target : resolution.models()) {
                if (target.sourceProperties().contains(MutationPlan.GRAPH_TARGET)
                    && EntityMetadata.compatibleTypes(modelType, target.modelType())) {
                    return recordRead(entities.get(target.modelId()));
                }
            }
        }
        Entity<?> candidate = null;
        Entity<?> secondCandidate = null;
        Entity<?> exact = null;
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            Class<?> targetType = target.modelType();
            if (!EntityMetadata.compatibleTypes(modelType, targetType)) {
                continue;
            }
            boolean propertyMatch = target.sourceProperties().contains(
                    sourceProperty == null ? entityIdProperty : sourceProperty);
            if (propertyMatch) {
                if (exact != null) {
                    throw ambiguous(modelType, sourceProperty == null ? entityIdProperty : sourceProperty,
                                    List.of(exact.id().toString(), target.modelId()));
                }
                exact = entities.get(target.modelId());
            }
            if (candidate == null) {
                candidate = entities.get(target.modelId());
            } else if (secondCandidate == null) {
                secondCandidate = entities.get(target.modelId());
            }
        }
        if (exact != null || sourceProperty != null) {
            return recordRead(exact);
        }
        if (secondCandidate != null) {
            throw ambiguous(modelType, null, resolution.models().stream()
                    .filter(target -> EntityMetadata.compatibleTypes(
                            modelType, target.modelType()))
                    .map(MutationPlan.ResolvedModel::modelId).toList());
        }
        return recordRead(candidate);
    }

    private Entity<?> recordRead(Entity<?> entity) {
        ApplyReads.noteModel(entity);
        if (readCollector != null && entity != null) {
            readCollector.add(entity.id().toString());
        }
        if (graphReadOwner != null && entity != null && !aliasResolutions.isEmpty()) {
            aliasResolutions.forEach((alias, owner) -> {
                if (aliasSelections.get(alias).equals(entity.id().toString())) {
                    recordGraphAlias(this, alias, owner);
                    if (!owner.equals(entity.id().toString())) { recordGraphAlias(this, alias, entity.id().toString()); }
                }
            });
        }
        return entity;
    }

    Set<String> collectReads(Set<String> collector) {
        Set<String> previous = readCollector;
        readCollector = collector;
        if (collectsApplyReads() && mutationContext()) { recordInjectedSelections(); }
        return previous;
    }

    private boolean collectsApplyReads() { return readCollector != null && !checkReadsOnly; }

    MutationPlan.DirectReferences references(EntityMetadata.ModelParameter parameter) {
        return resolution.references().get(parameter);
    }

    boolean mayWrite(String modelId, Class<?> modelType, EntityMetadata.HandlerMethod handler) {
        MutationPlan.ResolvedModel target = target(modelId);
        if (target == null) {
            return false;
        }
        if (target.access().writes()) {
            return true;
        }
        if (handler == null || resolution.deferredWrites().isEmpty()) {
            return false;
        }
        for (MutationPlan.DeferredWriteTarget deferred : resolution.deferredWrites()) {
            if (deferred.modelType().isAssignableFrom(modelType) && deferred.candidateModelIds().contains(modelId)
                && deferred.permits(handler)) {
                return true;
            }
        }
        return false;
    }

    /** This context while an update is applied, with the values that its first methods gave to Models. */
    @SuppressWarnings("rawtypes")
    CommitAttempt withValues(Map<String, Object> values) {
        LinkedHashMap<String, Entity<?>> revisions = new LinkedHashMap<>();
        values.forEach((id, value) -> {
            Entity<?> current = visible(id);
            Class type = value == null ? current == null ? null : current.type() : value.getClass();
            if (type == null) { return; }
            revisions.put(id, withValue(current != null ? current : ImmutableModelRoot.initial(
                    id, type, EntityMetadata.of(type).entityIdName(), null), type, value, null));
        });
        return withEntities(revisions);
    }

    /** This context with the values that earlier messages of a batch gave to Models. */
    CommitAttempt withPending(Map<String, Entity<?>> values) {
        LinkedHashMap<String, Entity<?>> revisions = new LinkedHashMap<>();
        values.forEach((id, pending) -> {
            Entity<?> current = visible(id);
            revisions.put(id, current == null ? pending : withValue(
                    current, pending.type(), pending.get(), null, RelationshipChange.of(pending)));
        });
        return withEntities(revisions);
    }

    /** This context with other revisions of these Models. */
    CommitAttempt withEntities(Map<String, Entity<?>> values) {
        if (values.isEmpty()) {
            return this;
        }
        LinkedHashMap<String, Entity<?>> updated = new LinkedHashMap<>(entities);
        LinkedHashMap<String, Entity<?>> graphUpdated = graphOverlayEntities == null
                ? null : new LinkedHashMap<>(graphOverlayEntities);
        for (Map.Entry<String, Entity<?>> entry : values.entrySet()) {
            if (updated.replace(entry.getKey(), entry.getValue()) == null) {
                if (graphUpdated == null) { graphUpdated = new LinkedHashMap<>(); }
                graphUpdated.put(entry.getKey(), entry.getValue());
            }
        }
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex;
        result.resolution = resolution;
        result.entities = immutable(updated);
        result.localValues = localValues;
        result.deferredBoundary = deferredBoundary;
        result.cachedBoundary = cachedBoundary;
        result.incompleteHistory = incompleteHistory;
        result.replayRepository = replayRepository;
        result.replayBoundary = replayBoundary;
        result.replayMembership = replayMembership;
        result.replayStorageFence = replayStorageFence;
        result.graphReadOwner = graphReadOwner;
        result.readCollector = readCollector;
        result.checkReadsOnly = checkReadsOnly;
        result.selectionOwner = selectionOwner;
        result.insideCheck = insideCheck;
        if (graphUpdated != null) {
            graphUpdated.putAll(updated);
            result.graphOverlayEntities = immutable(graphUpdated);
        }
        result.ancestorReads = ancestorReads;
        result.aliasResolutions = aliasResolutions;
        result.aliasSelections = aliasSelections;
        result.identitySelections = identitySelections;
        result.identityObservations = identityObservations;
        // The first values are those of all steps before. Later ones are from this step, which a rebuild repeats.
        result.changedModels = changedModels.isEmpty() ? values.keySet() : changedModels;
        result.overlayAliasSelections(values);
        return result;
    }

    /** Models that an earlier part of the same evaluation changed. */
    private Set<String> changedModels = Set.of();

    /** Whether the value of this Model is that of a change that is not stored yet, so its revision is not final. */
    boolean pendingRevision(String modelId) {
        Entity<?> entity = entities.get(modelId);
        return changedModels.contains(modelId)
               || entity instanceof ModelRoot<?> root && root.isPresent() && root.stateIndex() < 0L;
    }

    private Map<String, Entity<?>> localValues = Map.of();

    /**
     * The Models whose value exists only in the Graph that is checked, or in a Graph whose check encloses this one.
     * For this evaluation they are the stored state: they are not changes of the checked update.
     */
    Map<String, Entity<?>> localValues() { return localValues; }

    void localValues(Map<String, Entity<?>> values, CommitAttempt parent) {
        if (values.isEmpty() && (parent == null || parent.localValues.isEmpty())) { return; }
        Map<String, Entity<?>> result = new LinkedHashMap<>();
        if (parent != null) {
            Map<String, Entity<?>> enclosing = parent.graphEntities();
            parent.localValues.forEach((id, entity) -> result.put(id, enclosing.getOrDefault(id, entity)));
        }
        result.putAll(values);
        localValues = Collections.unmodifiableMap(result);
    }

    /** Lets this evaluation read a context that was loaded for it. */
    CommitAttempt withStaged(CommitAttempt loaded, Map<String, Entity<?>> values) {
        CommitAttempt result = loaded.withEntities(values);
        result.localValues = localValues;
        return result;
    }

    /** Keep durable lookup proof while rebinding reads to aliases changed by earlier local substeps. */
    private void overlayAliasSelections(Map<String, Entity<?>> values) {
        if (aliasResolutions.isEmpty()) { return; }
        LinkedHashMap<String, Entity<?>> available = new LinkedHashMap<>(graphEntities());
        Map<String, MutationPlan.ResolvedModel> targets = new LinkedHashMap<>();
        resolution.models().forEach(target -> targets.put(target.modelId(), target));
        Map<String, String> selections = new LinkedHashMap<>(aliasSelections);
        for (var binding : aliasResolutions.entrySet()) {
            String alias = binding.getKey();
            String selectedId = selections.get(alias);
            Entity<?> exact = entities.get(alias);
            if (alias.equals(binding.getValue()) && exact != null && exact.sequenceNumber() >= 0L) { continue; }
            MutationPlan.ResolvedModel target = targets.get(selectedId);
            if (target == null) { continue; }
            Entity<?> selected = null;
            for (var staged : values.entrySet()) {
                Object value = staged.getValue().get();
                if (value != null && target.modelType().isInstance(value)
                    && (staged.getKey().equals(alias) || declaresAlias(value, alias))) {
                    selected = available.get(staged.getKey());
                    if (staged.getKey().equals(alias)) { break; }
                }
            }
            if (selected == null && values.containsKey(binding.getValue())
                && !declaresAlias(values.get(binding.getValue()).get(), alias)) {
                selected = ImmutableModelRoot.initial(
                        alias, target.modelType(), EntityMetadata.of(target.modelType()).entityIdName(), null);
            }
            if (selected == null) { continue; }
            String nextId = selected.id().toString();
            available.put(nextId, selected);
            selections.put(alias, nextId);
            if (!nextId.equals(selectedId)) { moveAlias(alias, target, nextId, targets, selections); }
        }
        LinkedHashMap<String, Entity<?>> selectedEntities = new LinkedHashMap<>();
        targets.keySet().forEach(id -> selectedEntities.put(id, available.get(id)));
        resolution = resolution.withResolvedModels(List.copyOf(targets.values()));
        entities = immutable(selectedEntities);
        graphOverlayEntities = immutable(available);
        aliasSelections = Map.copyOf(selections);
    }

    /** Lets an alias select another Model than this target, which can also be written or requested in another way. */
    private void moveAlias(String alias, MutationPlan.ResolvedModel target, String nextId,
                           Map<String, MutationPlan.ResolvedModel> targets, Map<String, String> selections) {
        List<String> moved = resolution.references().entrySet().stream()
                .filter(reference -> alias.equals(reference.getValue().modelId())
                                     || reference.getValue().modelIds().contains(alias))
                .map(reference -> reference.getKey().associationProperty() == null
                        ? EntityMetadata.of(reference.getKey().modelType()).entityIdName()
                        : reference.getKey().associationProperty()).toList();
        if (moved.isEmpty()) { moved = target.sourceProperties(); }
        String id = target.modelId();
        if (target.access().writes() || selections.containsValue(id) || !id.equals(alias) && resolution.references()
                .values().stream().anyMatch(ids -> id.equals(ids.modelId()) || ids.modelIds().contains(id))) {
            targets.put(id, new MutationPlan.ResolvedModel(id, target.modelType(), target.access(), target.sourceProperties()
                    .stream().filter(Predicate.not(moved::contains)).toList()));
        } else {
            targets.remove(id);
        }
        MutationPlan.merge(targets, new MutationPlan.ResolvedModel(
                nextId, target.modelType(), MutationPlan.Access.READ_ONLY, moved));
    }

    private static boolean declaresAlias(Object value, String alias) {
        if (value == null) { return false; }
        List<String> aliases = EntityMetadata.of(value.getClass()).aliases(value);
        return aliases != null && aliases.contains(alias);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Entity<?> withValue(Entity<?> current, Class modelType, Object value, Entity<?> replaced) {
        return withValue(current, modelType, value, replaced, RelationshipChange.of(current).then(current.get(), value));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Entity<?> withValue(Entity<?> current, Class modelType, Object value, Entity<?> replaced,
                                       RelationshipChange relationships) {
        if (current instanceof ImmutableModelRoot<?>) {
            // The stored position stays that of the loaded revision, which is what the commit expects.
            var result = ((ImmutableModelRoot<Object>) current).toBuilder().value(value)
                    .relationshipChange(relationships);
            return (replaced == null ? result : result.previous((Entity<Object>) replaced)).type(modelType).build();
        }
        return current instanceof ImmutableEntity<?> immutable
                ? immutable.toBuilder().type(modelType).value(value).build()
                : ImmutableEntity.builder().id(current.id()).type(modelType).value(value)
                        .idProperty(EntityMetadata.of(modelType).entityIdName()).build();
    }

    void evaluated(
            long stateIndex,
            Collection<String> readIds,
            Map<String, Class<?>> readTypes,
            List<Step> steps) {
        evaluated(stateIndex, readIds, readIds, readTypes, steps);
    }

    void evaluated(
            long stateIndex,
            Collection<String> readIds,
            Collection<String> applyReadIds,
            Map<String, Class<?>> readTypes,
            List<Step> steps) {
        readStateIndex = stateIndex;
        readModelIds = List.copyOf(readIds);
        applyReadModelIds = readIds == applyReadIds ? readModelIds : List.copyOf(applyReadIds);
        readModelTypes = Map.copyOf(readTypes);
        if (graphReadTypes != null) {
            LinkedHashSet<String> combinedReads = new LinkedHashSet<>(readModelIds);
            combinedReads.addAll(graphReadTypes.keySet());
            readModelIds = List.copyOf(combinedReads);
            LinkedHashSet<String> combinedApplyReads = new LinkedHashSet<>(applyReadModelIds);
            combinedApplyReads.addAll(graphApplyReads);
            applyReadModelIds = List.copyOf(combinedApplyReads);
            LinkedHashMap<String, Class<?>> combinedTypes = new LinkedHashMap<>(readModelTypes);
            graphReadTypes.forEach(combinedTypes::putIfAbsent);
            readModelTypes = Map.copyOf(combinedTypes);
        }
        this.steps = List.copyOf(steps);
        ArrayList<Change> ordered = new ArrayList<>();
        for (Step step : this.steps) {
            ordered.addAll(step.changes());
        }
        changes = List.copyOf(ordered);
    }

    void cascadeRoots(Set<String> modelIds) {
        cascadeRootIds = Set.copyOf(modelIds);
    }

    /**
     * Returns the Model identifiers retained as read dependencies for this attempt.
     */
    public List<String> readModelIds() {
        return readModelIds;
    }

    /** Reads needed to preserve this policy's evaluation: ACCEPT only reapplies its original steps. */
    public List<String> readModelIds(ModelConflictPolicy policy) {
        boolean apply = ModelConflictPolicy.resolve(policy) == ModelConflictPolicy.ACCEPT;
        List<String> reads = apply ? applyReadModelIds : readModelIds;
        Set<String> aliasHeads = apply ? graphApplyAliasHeads : graphAliasHeads;
        if ((aliasHeads == null || aliasHeads.isEmpty()) && identityReads == null) { return reads; }
        Set<String> combined = new LinkedHashSet<>(reads);
        if (aliasHeads != null) { combined.addAll(aliasHeads); }
        if (identityReads != null) {
            identityReads.values().stream().map(io.fluxzero.common.api.modeling.ModelAliasObservation::expectedOwner)
                    .filter(Objects::nonNull).forEach(combined::add);
        }
        return List.copyOf(combined);
    }

    /** Whether the evaluation depends on anything besides the given Models. */
    boolean readsOtherThan(Set<String> modelIds) {
        // A search without a result is a read too, although it adds no Model.
        return !modelIds.containsAll(readModelIds) || graphRelationships != null || graphAliases != null;
    }

    Map<String, Class<?>> readModelTypes() {
        return readModelTypes;
    }

    /**
     * Returns the ordered message/change steps retained by this attempt.
     */
    public List<Step> steps() {
        return steps;
    }

    /**
     * Returns the Model changes retained by this attempt.
     */
    public List<Change> transitions() {
        return changes;
    }

    /**
     * Returns the Model identifiers that initiate cascaded deletion in this attempt.
     */
    public Set<String> cascadeRootIds() {
        return cascadeRootIds;
    }

    private boolean protectedAssertions;
    private Map<Integer, Set<ModelReducer.CascadeInvocation>> cascadeInvocations;
    private List<ModelReducer.DeferredAssertion> currentAssertions;

    void retainCurrentAssertion(ModelReducer.DeferredAssertion check) {
        if (currentAssertions == null) { currentAssertions = new ArrayList<>(); }
        currentAssertions.add(check);
    }

    List<ModelReducer.DeferredAssertion> currentAssertions() {
        return currentAssertions == null ? List.of() : currentAssertions;
    }

    private List<ModelReducer.DeferredAssertion> afterAssertions;

    void retainAfterAssertion(ModelReducer.DeferredAssertion check) {
        if (afterAssertions == null) { afterAssertions = new ArrayList<>(); }
        afterAssertions.add(check);
    }

    List<ModelReducer.DeferredAssertion> afterAssertions() {
        return afterAssertions == null ? List.of() : afterAssertions;
    }

    private List<ModelReducer.ReadScopeAssertion> readScopeAssertions;

    void retainReadScopeAssertion(ModelReducer.ReadScopeAssertion check) {
        if (readScopeAssertions == null) { readScopeAssertions = new ArrayList<>(); }
        readScopeAssertions.add(check);
    }

    List<ModelReducer.ReadScopeAssertion> readScopeAssertions() {
        return readScopeAssertions == null ? List.of() : readScopeAssertions;
    }

    /** Drops everything a validation-only evaluation staged, keeping the reads that order it after pending commits. */
    void discardChanges(Map<String, Class<?>> additionalReads) {
        Map<String, Class<?>> types = new LinkedHashMap<>(readModelTypes);
        additionalReads.forEach(types::putIfAbsent);
        Set<String> reads = new LinkedHashSet<>(readModelIds);
        reads.addAll(additionalReads.keySet());
        evaluated(readStateIndex(), reads, List.of(), types, List.of());
        cascadeRootIds = Set.of();
        deadlineUpdates = List.of();
        deadlineReevaluation = null;
    }

    boolean markCascadeInvocation(int step, String id, java.lang.reflect.Executable method) {
        if (cascadeInvocations == null) { cascadeInvocations = new java.util.HashMap<>(); }
        return cascadeInvocations.computeIfAbsent(step, ignored -> new java.util.HashSet<>())
                .add(new ModelReducer.CascadeInvocation(id, method));
    }

    private CommitAttempt cascadeParent;
    void cascadeParent(CommitAttempt parent) { cascadeParent = parent; }

    private Supplier<? extends RuntimeException> incompleteHistory;

    /**
     * Notes that a Model of this context cannot be read at its earlier states. An event-sourced change that needs
     * those to be rebuilt fails, because an instance on an older version repeats its {@code @Apply} methods.
     */
    public CommitAttempt incompleteHistory(Supplier<? extends RuntimeException> failure) {
        incompleteHistory = failure;
        return this;
    }

    Supplier<? extends RuntimeException> incompleteHistory() { return incompleteHistory; }

    void requireCompleteHistory(Change change) {
        if (incompleteHistory != null && change.configuration().eventSourced()) { throw incompleteHistory.get(); }
    }

    private boolean cachedBoundary;

    /** Internal loading provenance: the read boundary was proven by the cache, not observed at the storage. */
    public CommitAttempt atCachedBoundary() {
        cachedBoundary = true;
        return this;
    }

    /** Whether commits that completed before this context was loaded can be missing at its read boundary. */
    public boolean cachedBoundary() { return cachedBoundary; }

    /** Whether this evaluation establishes its boundary at the storage before it reads a further Model. */
    boolean defersBoundary() { return deferredBoundary != null; }

    /**
     * Returns the current state index when the initial state is all that was read and has changed at the storage, or
     * {@code null} when it has not, when its boundary was already established or when the storage cannot tell.
     */
    Long changedInitialState() {
        if (deferredBoundary == null || deferredBoundary.verification == null || deferredBoundary.failure != null) {
            return null;
        }
        try {
            deferredBoundary.verify();
            return null;
        } catch (ReadBoundaryConflict conflict) {
            return conflict.conflict().getCurrentStateIndex();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean nestedCheckFailed;

    /** Notes on the active mutation that a nested check failed, also if the application handles that failure. */
    void failNestedCheck() { graphReadOwner.nestedCheckFailed = true; }

    boolean nestedCheckFailed() { return nestedCheckFailed; }

    private boolean readMoved;

    /**
     * Notes on the active mutation, if any, that a Model was committed after its read boundary and can no longer be
     * read there. Application code can hide the failure of that read, for example behind an error of its own.
     */
    public static void noteMovedRead() {
        CommitAttempt context = graphInvocation.get();
        if (context != null) { (context.graphReadOwner == null ? context : context.graphReadOwner).readMoved = true; }
    }

    boolean readMoved() { return readMoved; }

    /** The Models read through a Graph or the repository, besides those that the loader resolved. */
    synchronized Set<String> graphReadIds() {
        return graphReadTypes == null ? Set.of() : Set.copyOf(graphReadTypes.keySet());
    }

    /** An absent Model is recorded as an alias read too, although nothing else can own the ID of a type without them. */
    private boolean identifiesOnlyItself(String alias) {
        Class<?> type = graphReadTypes == null ? null : graphReadTypes.get(alias);
        return type != null && java.lang.reflect.Modifier.isFinal(type.getModifiers())
               && !EntityMetadata.of(type).hasAliases();
    }

    /**
     * Whether this evaluation selected Models by alias or relationship, other than by the ancestry of its initial
     * context. A commit can change such a selection without changing a Model that was read.
     */
    synchronized boolean selectedModelsBeyond(CommitAttempt initial) {
        if (graphAliases != null && !graphAliases.stream().allMatch(this::identifiesOnlyItself)) { return true; }
        if (graphRelationships == null || graphRelationships.isEmpty()) { return false; }
        Set<String> ancestry = initial == null || initial.ancestorReads == null ? Set.of()
                : initial.ancestorReads.parentCollections();
        return graphRelationships.stream().anyMatch(read -> read.path() != null
                || read.direction() != ModelRelationshipRead.Direction.PARENTS || !ancestry.contains(read.modelId()));
    }

    void protectAssertionReads() {
        protectedAssertions = true;
        if (cascadeParent != null) {
            cascadeParent.graphReadOwner.protectAssertionReads();
        }
    }

    void bindCascadeReads(CommitAttempt loaded) {
        loaded.targets().forEach(target -> ruleReads.add(target.modelId()));
        if (cascadeParent == null) { loaded.bindGraphReads(this); }
        else { loaded.joinReads(cascadeParent); }
    }

    ModelConflictPolicy conflictPolicy(ModelConflictPolicy configured) {
        ModelConflictPolicy result = resolveConflictPolicy(configured);
        return protectedAssertions && result == ModelConflictPolicy.ACCEPT ? ModelConflictPolicy.FAIL : result;
    }

    /** Whether every Model that the given attempt creates is still created by this reevaluation of that attempt. */
    boolean createsSameModelsAs(CommitAttempt previous) {
        Set<String> created = created();
        return created.containsAll(previous.created());
    }

    private Set<String> created() {
        return changes.stream().filter(change -> !change.existedBefore() && change.beforeSequenceNumber() < 0L)
                .map(Change::modelId).collect(java.util.stream.Collectors.toSet());
    }

    private ModelConflictPolicy resolveConflictPolicy(ModelConflictPolicy configured) {
        ModelConflictPolicy application = ModelConflictPolicy.resolve(configured);
        if (changes.size() == 1 && readModelTypes.size() == 1
            && readModelTypes.containsKey(changes.getFirst().modelId())) {
            return transitionPolicy(changes.getFirst(), application);
        }
        ModelConflictPolicy result = ModelConflictPolicy.ACCEPT;
        Set<String> written = new HashSet<>();
        for (Change change : changes) {
            written.add(change.modelId());
            result = strictest(result, transitionPolicy(change, application));
        }
        for (Map.Entry<String, Class<?>> entry : readModelTypes.entrySet()) {
            if (!written.contains(entry.getKey())) {
                result = strictest(result, inherit(modelPolicy(entry.getValue()), application));
            }
        }
        return result;
    }

    CompletableFuture<Object> completion() {
        CompletableFuture<Object> result = completion;
        if (result == null) {
            synchronized (this) {
                result = completion;
                if (result == null) {
                    completion = result = new CompletableFuture<>();
                }
            }
        }
        return result;
    }

    /** Returns this exact commit completion through its public no-value contract. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    CompletableFuture<Void> completionResult() {
        return (CompletableFuture) completion();
    }

    CompletableFuture<Object> submit(Supplier<CompletableFuture<Object>> execution) {
        synchronized (this) {
            if (submitted) {
                throw new IllegalStateException("Model commit attempt was awaited twice");
            }
            submitted = true;
        }
        var running = Objects.requireNonNull(execution.get(), "execution");
        running.whenComplete((value, failure) -> {
            if (failure == null) {
                completion().complete(value);
            } else {
                fail(failure);
            }
        });
        return running;
    }

    void fail(Throwable failure) {
        completion().completeExceptionally(failure);
    }

    private static IllegalStateException ambiguous(
            Class<?> modelType, String sourceProperty, List<String> modelIds) {
        return new IllegalStateException(
                "Commit context contains multiple %s models%s: %s. Qualify the handler parameter with "
                        .formatted(modelType.getName(),
                                   sourceProperty == null ? "" : " for payload property '" + sourceProperty + "'",
                                   modelIds)
                + "@Association(\"payloadProperty\").");
    }

    private static ModelConflictPolicy transitionPolicy(
            Change change, ModelConflictPolicy application) {
        return inherit(change.conflictPolicy(), application);
    }

    private static ModelConflictPolicy modelPolicy(Class<?> type) {
        return EntityMetadata.of(type).rootConfiguration()
                .filter(configuration -> configuration.kind() == EntityMetadata.RootKind.MODEL)
                .map(EntityMetadata.RootConfiguration::conflictPolicy)
                .orElse(ModelConflictPolicy.DEFAULT);
    }

    private static ModelConflictPolicy inherit(
            ModelConflictPolicy declared, ModelConflictPolicy application) {
        return declared == null || declared == ModelConflictPolicy.DEFAULT ? application : declared;
    }

    private static ModelConflictPolicy strictest(
            ModelConflictPolicy left, ModelConflictPolicy right) {
        return rank(right) > rank(left) ? right : left;
    }

    private static int rank(ModelConflictPolicy policy) {
        return switch (ModelConflictPolicy.resolve(policy)) {
            case FAIL -> 3;
            case RETRY -> 2;
            case ACCEPT, DEFAULT -> 1;
        };
    }

    private static <K, V> Map<K, V> immutable(LinkedHashMap<K, V> values) {
        if (values.isEmpty()) {
            return Map.of();
        }
        if (values.size() == 1) {
            Map.Entry<K, V> entry = values.entrySet().iterator().next();
            return Collections.singletonMap(entry.getKey(), entry.getValue());
        }
        return Collections.unmodifiableMap(values);
    }

    /**
     * One ordered mutation journal entry.
     * @param cascadeCause index of the effective update causing an automatic deletion, or -1 for an ordinary update;
     *                     used only for local validation, never serialized
     */
    public record Step(
            DeserializingMessage message,
            List<Change> changes,
            int cascadeCause,
            Map<String, String> aliasBindings) {
        public Step(DeserializingMessage message, List<Change> changes, int cascadeCause) {
            this(message, changes, cascadeCause, Map.of());
        }
        /** An ordinary effective update, with no automatic-deletion cause. */
        public Step(DeserializingMessage message, List<Change> changes) {
            this(message, changes, -1);
        }

        public Step {
            changes = List.copyOf(changes);
            aliasBindings = Map.copyOf(aliasBindings);
            if (!changes.isEmpty()) {
                boolean direct = changes.getFirst().directMutation();
                if (changes.stream().anyMatch(change -> change.directMutation() != direct)) {
                    throw new IllegalArgumentException(
                            "Direct mutations must occupy their own model commit step");
                }
            }
        }

        /**
         * Returns whether this non-empty step starts with a direct mutation change.
         */
        public boolean directMutation() {
            return !changes.isEmpty() && changes.getFirst().directMutation();
        }
    }

}
