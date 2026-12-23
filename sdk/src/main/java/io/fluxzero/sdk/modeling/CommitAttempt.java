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
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.ModelAncestorResolver;
import io.fluxzero.sdk.persisting.repository.ModelIdResolution;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;

import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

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
    private volatile DefaultModelRepository.CurrentReadScope currentReadScope;
    private ModelReducer.SubstepResolver readResolver;
    private ModelRepository replayRepository;
    private ModelReadBoundary replayBoundary;
    private ModelEventMembership replayMembership;
    private LongSupplier replayStorageFence;
    private Map<String, Class<?>> graphReadTypes;
    private Map<String, Entity<?>> graphReadEntities;
    private Set<String> provisionalReads = Set.of();

    /** Internal provenance: these inputs contain local changes and cannot seed durable read reuse. */
    public CommitAttempt withProvisionalReads(Collection<String> ids) {
        if (ids.isEmpty()) { return this; }
        if (provisionalReads.isEmpty()) {
            provisionalReads = ids.size() == 1 ? Set.of(ids.iterator().next()) : Set.copyOf(ids);
        }
        else if (!provisionalReads.containsAll(ids)) {
            Set<String> combined = new LinkedHashSet<>(provisionalReads);
            combined.addAll(ids);
            provisionalReads = Set.copyOf(combined);
        }
        return this;
    }

    /** Whether this Model input contains a staged action or message-batch value. */
    public boolean isProvisionalRead(String id) { return provisionalReads.contains(id); }

    /** Whether this current attempt accepts independently observed local inputs. */
    public boolean reusesCurrentFacts() { return readFacts != null && !readFacts.coherent; }
    private Map<String, Entity<?>> graphOverlayEntities;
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

    ReadFacts readFacts;
    java.util.function.LongFunction<CompletableFuture<CommitAttempt>> coherentRetry;

    static final class ReadFacts {
        final Map<String, Long> models = new ConcurrentHashMap<>();
        final Map<ModelRelationshipRead, Long> relationships = new ConcurrentHashMap<>();
        final Map<String, Long> revisions = new ConcurrentHashMap<>();
        final Map<String, AliasRead> aliases = new ConcurrentHashMap<>();
        volatile boolean inconsistentAliases;
        volatile boolean coherent;
        volatile Set<GraphState> graphs;
        volatile RuntimeException boundaryFailure;
    }

    /** Internal per-fact provenance of a current context, separate from historical replay boundaries. */
    public CommitAttempt withReadFacts(Map<String, Long> indices) {
        readFacts = new ReadFacts();
        readFacts.models.putAll(indices);
        entities.forEach((id, entity) -> {
            if (entity instanceof ModelRoot<?> root) { readFacts.revisions.put(id, root.stateIndex()); }
        });
        return this;
    }

    /** Verifies a rejected speculative action without executing its assertions a second time when unchanged. */
    boolean readFactsChanged(io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient client) {
        if (readFacts.inconsistentAliases) { return true; }
        var ids = List.copyOf(readFacts.models.keySet());
        var current = client.getModelEvents(new io.fluxzero.common.api.modeling.GetModelEvents(
                ids.stream().map(id -> new io.fluxzero.common.api.modeling.ModelEventStreamRequest(id, -1L, 0)).toList(),
                ModelReadBoundary.current(), 0));
        if (current.getStreams().size() != ids.size()) { throw new EventSourcingException("Incomplete Model read validation"); }
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            var head = current.getStreams().get(i).getHead();
            AliasRead alias = readFacts.aliases.get(id);
            if (alias != null) {
                if (!Objects.equals(alias.owner(), head == null || head.isDeleted() ? null : head.getModelId())) { return true; }
            } else if (head == null ? readFacts.revisions.getOrDefault(id, 0L) >= 0L
                    : !id.equals(head.getModelId()) || head.getStateIndex() > readFacts.models.get(id)) {
                return true;
            }
        }
        // A historical membership query cannot prove an unchanged read after erasure: both the original
        // and current histories may now be empty. Reevaluate relationship-dependent rejections coherently.
        return !readFacts.relationships.isEmpty();
    }

    /** Adds a successful standalone assertion to the next commit's validation set, never to its replay actions. */
    void retainAssertion(CommitAttempt assertion) {
        LinkedHashSet<String> ids = new LinkedHashSet<>(readModelIds);
        ids.addAll(assertion.readModelIds(ModelConflictPolicy.RETRY));
        readModelIds = List.copyOf(ids);
        Map<String, Class<?>> types = new LinkedHashMap<>(readModelTypes);
        types.putAll(assertion.readModelTypes);
        readModelTypes = Map.copyOf(types);
        if (graphRelationships == null) { graphRelationships = new LinkedHashSet<>(); }
        graphRelationships.addAll(assertion.readRelationships(ModelConflictPolicy.RETRY));
        if (graphAliases == null) { graphAliases = new LinkedHashSet<>(); }
        graphAliases.addAll(assertion.readAliasIds(ModelConflictPolicy.RETRY));
        if (identityReads == null) { identityReads = new LinkedHashMap<>(); }
        assertion.identityReads().forEach(read -> identityReads.putIfAbsent(read.alias(), read));
        protectAssertionReads();
        if (readFacts == null) {
            readFacts = new ReadFacts();
            readFacts.coherent = true;
            readModelIds.forEach(id -> readFacts.models.put(id, readStateIndex()));
        }
        boolean coherent = readFacts.coherent;
        for (String id : assertion.readModelIds(ModelConflictPolicy.RETRY)) {
            long index = assertion.readFacts == null ? assertion.readStateIndex()
                    : assertion.readFacts.models.getOrDefault(id, assertion.readStateIndex());
            readFacts.models.merge(id, index, Math::min);
            if (coherent && index != readStateIndex()) { readFacts.boundaryFailure = new CoherentReadRequired(); }
        }
        for (ModelRelationshipRead read : assertion.readRelationships(ModelConflictPolicy.RETRY)) {
            long index = assertion.readFacts == null ? assertion.readStateIndex()
                    : assertion.readFacts.relationships.getOrDefault(read, assertion.readStateIndex());
            readFacts.relationships.merge(read, index, Math::min);
            if (coherent && index != readStateIndex()) { readFacts.boundaryFailure = new CoherentReadRequired(); }
        }
        if (assertion.readFacts != null) {
            assertion.readFacts.revisions.forEach((id, revision) -> readFacts.revisions.merge(id, revision, Math::max));
            assertion.readFacts.aliases.forEach((id, alias) -> {
                AliasRead previous = readFacts.aliases.putIfAbsent(id, alias);
                if (previous != null && !previous.equals(alias)) { readFacts.inconsistentAliases = true; }
            });
        }
        checkReadBoundary();
    }

    /** Conservative compatibility index; per-fact peers use each attached observation instead. */
    public long commitReadStateIndex() {
        if (readFacts == null) { return readStateIndex(); }
        return Math.min(readStateIndex(), Math.min(
                readFacts.models.values().stream().mapToLong(Long::longValue).min().orElse(readStateIndex()),
                readFacts.relationships.values().stream().mapToLong(Long::longValue).min().orElse(readStateIndex())));
    }

    /** Internal protocol assembly. Older peers and coherent retries never attach these optional fields. */
    public void attachReadFacts(io.fluxzero.common.api.modeling.CommitModels commit) {
        if (readFacts == null || readFacts.coherent) { return; }
        checkReadBoundary();
        List<Long> models = commit.getReadModelIds().stream()
                .map(id -> readFacts.models.getOrDefault(id, readStateIndex())).toList();
        List<Long> relationships = commit.getReadRelationships().stream()
                .map(read -> readFacts.relationships.getOrDefault(read, readStateIndex())).toList();
        if (models.stream().allMatch(index -> index == commit.getReadStateIndex())
            && relationships.stream().allMatch(index -> index == commit.getReadStateIndex())) { return; }
        commit.setReadModelStateIndices(models);
        commit.setReadRelationshipStateIndices(relationships);
    }

    void requireCoherentBoundary() {
        if (readFacts != null && !readFacts.coherent) {
            if (readFacts.boundaryFailure == null) { readFacts.boundaryFailure = new CoherentReadRequired(); }
            throw readFacts.boundaryFailure;
        }
        ensureReadBoundary();
    }

    void requireCascadeBoundary() {
        if (readFacts != null && !readFacts.coherent && !readFacts.inconsistentAliases
            && readFacts.models.values().stream().allMatch(index -> index == readStateIndex())
            && readFacts.relationships.values().stream().allMatch(index -> index == readStateIndex())) {
            List<GraphState> live;
            Set<GraphState> graphs = readFacts.graphs;
            if (graphs == null) { live = List.of(); }
            else { synchronized (graphs) { live = List.copyOf(graphs); } }
            if (live.stream().allMatch(graph -> graph.canFreezeBoundary(readStateIndex()))) {
                // Weak registration retains only views still held by user code. Pin those views too, preserving
                // document races after the begin snapshot without retaining every temporary Graph of an action.
                live.forEach(graph -> graph.freezeBoundary(readStateIndex()));
                readFacts.coherent = true;
            }
        }
        requireCoherentBoundary();
    }

    static final class CoherentReadRequired extends RuntimeException {
        CoherentReadRequired() { super("This operation observes a coherent Model namespace boundary"); }
    }

    static void graphBoundaryRead(GraphView<?> graph) {
        CommitAttempt context = graphReadContext(graph);
        if (context != null) { context.requireCoherentBoundary(); }
    }

    /** Retains only ordering evidence when evaluation rejects provisional state before producing an outcome. */
    void retainFailedPreparationReads(Collection<String> resolvedReads) {
        Set<String> reads = new LinkedHashSet<>(resolvedReads);
        if (graphReadTypes != null) { reads.addAll(graphReadTypes.keySet()); }
        failedPreparationReads = List.copyOf(reads);
    }

    Collection<String> orderingModelIds() {
        return failedPreparationReads == null ? readModelIds : failedPreparationReads;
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
        if (readFacts != null && readFacts.boundaryFailure != null) { throw readFacts.boundaryFailure; }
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

    /** Internal signal: no commit was submitted, but a Model used during evaluation has changed. */
    public static final class ReadBoundaryConflict extends RuntimeException {
        private final ModelCommitConflict conflict;

        public ReadBoundaryConflict(String modelId, long stateIndex) {
            super("Model identity '%s' changed before its transaction snapshot was established".formatted(modelId));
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
        readFacts = null;
        deadlineOrigins = null;
        identityReads = null;
        deferredBoundary = null;
        cachedCheckRefused = false;
        failedPreparationReads = null;
        protectedAssertions = false;
        cascadeInvocations = null;
        currentAssertions = null;
        afterAssertions = null;
        readScopeAssertions = null;
        graphReadGeneration++;
        currentReadScope = null;
        graphReadTypes = null;
        graphReadEntities = null;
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
        return readFacts != null && !readFacts.coherent ? ModelReadBoundary.current()
                : replayBoundary == null ? ModelReadBoundary.state(readStateIndex(), !readsDurableStateOnly())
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
        lookupSource = parent.lookupSource;
        lookupOverlayValues = parent.lookupOverlayValues;
        lookupOverlayProofs = parent.lookupOverlayProofs;
        lookupRelationshipProofs = parent.lookupRelationshipProofs;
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
        if (readFacts != null && graph instanceof GraphView<?> view) {
            synchronized (readFacts) {
                if (readFacts.graphs == null) {
                    readFacts.graphs = Collections.synchronizedSet(Collections.newSetFromMap(new java.util.WeakHashMap<>()));
                }
                view.state().retainFactGraphs(readFacts.graphs);
            }
        }
        if (graphReadOwner != null && graph instanceof GraphView<?> view) {
            view.state().retainReplayOverlays(lookupOverlays(), lookupRelationships());
            CommitAttempt owner = graphReadOwner;
            if (repository instanceof DefaultModelRepository standard) {
                DefaultModelRepository.CurrentReadScope scope = owner.currentReadScope;
                if (scope == null) {
                    synchronized (owner) {
                        scope = owner.currentReadScope;
                        if (scope == null) {
                            scope = standard.captureCurrentReadScope(owner.graphReadGeneration, generation -> {
                                CommitAttempt active = owner.activeGraphInvocation;
                                return active != null && owner.graphReadGeneration == generation ? active : null;
                            });
                            owner.currentReadScope = scope;
                        }
                    }
                }
                view.state().retainCurrentReadScope(scope);
            }
        }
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

    private CommitAttempt lookupSource = this;
    private Map<String, String> lookupBindings;
    private Map<String, String> replayLookupBindings = Map.of();
    private static final String LOOKUP_PREFIX = "$lookup:v1:";
    private static final String LOOKUP_OVERLAY_PREFIX = "$lookup-overlay:v1:";
    private Map<String, ModelReducer.AppliedValue> lookupOverlayValues = Map.of();
    private Map<String, ReplayOverlay> lookupOverlayProofs;
    private Map<ModelRelationshipRead, List<RelationshipOverlay>> lookupRelationshipProofs;
    record RelationshipOverlay(ReplayOverlay producer, String path, boolean deletedParent) {}

    record ReplayOverlay(String modelId, Class<?> modelType, String producer, boolean elementApplied) {}

    private Map<String, ReplayOverlay> lookupOverlays() {
        if (lookupOverlayValues.isEmpty()) { return Map.of(); }
        if (lookupOverlayProofs == null) {
            Map<String, ReplayOverlay> result = new LinkedHashMap<>();
            lookupOverlayValues.forEach((id, value) -> result.put(id, new ReplayOverlay(id, value.modelType(),
                    value.payloadProducer() == null ? "" : lookupMethodSignature(value.payloadProducer().method().executable()),
                    value.elementApplied())));
            lookupOverlayProofs = Map.copyOf(result);
        }
        return lookupOverlayProofs;
    }

    private Map<ModelRelationshipRead, List<RelationshipOverlay>> lookupRelationships() {
        if (lookupOverlayValues.isEmpty()) { return Map.of(); }
        if (lookupRelationshipProofs == null) {
            Map<ModelRelationshipRead, List<RelationshipOverlay>> result = new LinkedHashMap<>();
            lookupOverlayValues.forEach((id, value) -> {
                var before = new LinkedHashSet<io.fluxzero.common.api.modeling.ModelGraphEdge>();
                var after = new LinkedHashSet<io.fluxzero.common.api.modeling.ModelGraphEdge>();
                if (value.origin() != null) {
                    Graphs.addParentEdges(id, value.origin().type(), value.origin().get(), before);
                }
                Graphs.addParentEdges(id, value.modelType(), value.value(), after);
                var delta = new LinkedHashSet<>(before);
                delta.removeAll(after);
                after.removeAll(before);
                delta.addAll(after);
                ReplayOverlay producer = lookupOverlays().get(id);
                delta.forEach(edge -> {
                    var proof = new RelationshipOverlay(producer, edge.getPath(), false);
                    result.computeIfAbsent(new ModelRelationshipRead(edge.getParentId(),
                            ModelRelationshipRead.Direction.CHILDREN, null), ignored -> new ArrayList<>()).add(proof);
                    result.computeIfAbsent(new ModelRelationshipRead(id,
                            ModelRelationshipRead.Direction.PARENTS, null), ignored -> new ArrayList<>()).add(proof);
                });
                if (value.value() == null) {
                    result.computeIfAbsent(new ModelRelationshipRead(id, ModelRelationshipRead.Direction.CHILDREN, null),
                            ignored -> new ArrayList<>()).add(new RelationshipOverlay(producer, null, true));
                }
            });
            result.replaceAll((read, proofs) -> List.copyOf(proofs));
            lookupRelationshipProofs = Map.copyOf(result);
        }
        return lookupRelationshipProofs;
    }

    Executable lookupMethod;
    Object lookupReceiver;
    String lookupScope;
    enum LookupPhase { PAYLOAD, MODEL, ELEMENT, MEMBER }
    LookupPhase lookupPhase = LookupPhase.PAYLOAD;
    Set<String> replayElements;

    static CommitAttempt lookupInvocation() { return graphInvocation.get(); }

    private record LookupMethods(Map<Executable, String> signatures) {}

    static String lookupMethodSignature(Executable method) {
        return ReflectionUtils.getTypeMetadata(method.getDeclaringClass())
                .specializedMetadata(LookupMethods.class,
                        ignored -> new LookupMethods(new ConcurrentHashMap<>()))
                .signatures().computeIfAbsent(method, Executable::toGenericString);
    }

    private static String lookupSuffix(Object requested, String primary, Class<?> type,
                                       ModelIdResolution resolution) {
        return resolution.name() + ":" + type.getName() + ":" + primary.length() + ":" + primary + requested;
    }

    String lookupKey(Object requested, String primary, Class<?> type,
                     ModelIdResolution resolution) {
        return lookupScope() + lookupSuffix(requested, primary, type, resolution);
    }

    String lookupScope() {
        if (lookupScope != null) { return lookupScope; }
        String scope = lookupMethod == null ? "" : lookupMethodSignature(lookupMethod);
        Object receiver = lookupReceiver;
        if (receiver instanceof Entity<?> entity) {
            Entity<?> root = entity.root();
            String rootId = root.id().toString();
            receiver = root == entity ? "r:" + rootId : "m:" + rootId.length() + ":" + rootId + entity.id();
        } else if (receiver != null) {
            receiver = "r:" + receiver;
        }
        if (receiver != null) { scope += ":" + receiver; }
        return lookupScope = LOOKUP_PREFIX + scope.length() + ":" + scope;
    }

    String replayLookup(Object requested, String primary, Class<?> type,
                        ModelIdResolution resolution) {
        if (replayLookupBindings.isEmpty()) { return null; }
        String selected = replayLookupBindings.get(lookupKey(requested, primary, type, resolution));
        if (selected != null) { return selected; }
        // A harmless handler rename need not invalidate an unambiguous original lookup. Never guess when
        // different Apply invocations observed different owners of the same lookup within this substep.
        String suffix = lookupSuffix(requested, primary, type, resolution);
        for (var entry : replayLookupBindings.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(LOOKUP_PREFIX)) { continue; }
            int separator = key.indexOf(':', LOOKUP_PREFIX.length());
            if (separator < 0) { continue; }
            int length = Integer.parseInt(key.substring(LOOKUP_PREFIX.length(), separator));
            if (length < 0 || length > key.length() - separator - 1
                || !key.substring(separator + 1 + length).equals(suffix)) { continue; }
            if (selected != null && !selected.equals(entry.getValue())) {
                throw new EventSourcingException(
                        "Stored Model lookup became ambiguous after its Apply handler changed: " + requested);
            }
            selected = entry.getValue();
        }
        return selected;
    }

    /** Retains the persisted dynamic lookup identities of the event being reconstructed. */
    public CommitAttempt withReplayLookupBindings(DeserializingMessage event, String targetId) {
        ReplayLookups lookups = replayLookups(event);
        replayLookupBindings = lookups.bindings();
        ReplayOverlays overlays = lookups.overlays().get(targetId);
        replayElements = overlays == null || overlays.producers().isEmpty() ? null : overlays.elements();
        return this;
    }

    private record ReplayLookups(Map<String, String> bindings, Map<String, ReplayOverlays> overlays) {
        private static final ReplayLookups EMPTY = new ReplayLookups(Map.of(), Map.of());
    }

    private static ReplayLookups replayLookups(DeserializingMessage event) {
        String encoded = event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
        if (encoded == null) { return ReplayLookups.EMPTY; }
        return event.computeContextIfAbsent(ReplayLookups.class, ignored -> new ReplayLookups(
                JsonUtils.fromJson(encoded,
                        factory -> factory.constructMapType(Map.class, String.class, String.class)), new ConcurrentHashMap<>()));
    }

    /** Whether an event may require an earlier phase of its own payload during reconstruction. */
    public static boolean hasReplayLookupOverlays(String encoded) {
        return encoded != null && encoded.contains(LOOKUP_OVERLAY_PREFIX);
    }

    record ReplayOverlays(Set<String> producers, Set<String> elements, boolean elementTarget) {}

    /** Required earlier-phase producers for this target and its consumed member/element dependencies. */
    static ReplayOverlays replayLookupOverlays(DeserializingMessage event, String targetId,
                                               Set<String> unboundReaders) {
        ReplayLookups lookups = replayLookups(event);
        return lookups.overlays().computeIfAbsent(targetId,
                ignored -> selectReplayOverlays(lookups.bindings(), targetId, unboundReaders));
    }

    private static ReplayOverlays selectReplayOverlays(Map<String, String> bindings, String targetId,
                                                       Set<String> unboundReaders) {
        Set<String> result = new LinkedHashSet<>(), elements = new LinkedHashSet<>(), readers = new LinkedHashSet<>();
        readers.add(targetId);
        List<String> pending = new ArrayList<>(readers);
        boolean elementTarget = false;
        for (int i = 0; i < pending.size(); i++) {
            String reader = pending.get(i);
            boolean ownTarget = reader.equals(targetId);
            for (var entry : bindings.entrySet()) {
                String key = entry.getKey(), overlay = entry.getValue();
                if (!key.startsWith(LOOKUP_OVERLAY_PREFIX)) { continue; }
                int phaseEnd = overlay.indexOf('\n');
                String phase = overlay.substring(0, phaseEnd);
                if (!ownTarget && !phase.equals(LookupPhase.MEMBER.name()) && !phase.equals(LookupPhase.ELEMENT.name())) {
                    continue; // Other Models' final Model phase is not part of this target's input.
                }
                if (!ownTarget && phase.equals(LookupPhase.ELEMENT.name()) && !elements.contains(reader)) {
                    continue; // The reader may have consumed this Model before its element phase ran.
                }
                String lookup = key.substring(LOOKUP_OVERLAY_PREFIX.length());
                int separator = lookup.indexOf(':', LOOKUP_PREFIX.length());
                int length = Integer.parseInt(lookup.substring(LOOKUP_PREFIX.length(), separator));
                String scope = lookup.substring(separator + 1, separator + 1 + length);
                int receiverSeparator = scope.indexOf(':');
                boolean selected;
                if (receiverSeparator < 0) {
                    selected = ownTarget && unboundReaders.contains(scope);
                } else {
                    String receiver = scope.substring(receiverSeparator + 1);
                    selected = receiver.equals("r:" + reader)
                            || receiver.startsWith("m:" + reader.length() + ":" + reader);
                }
                if (selected) {
                    int sourcePhase = overlay.lastIndexOf('\n');
                    result.add(overlay.substring(phaseEnd + 1, sourcePhase));
                    String dependency = bindings.get(lookup);
                    if (dependency != null) {
                        boolean elementAdded = Boolean.parseBoolean(overlay.substring(sourcePhase + 1))
                                && elements.add(dependency);
                        if (readers.add(dependency) || elementAdded) { pending.add(dependency); }
                    }
                    if (ownTarget && phase.equals(LookupPhase.ELEMENT.name())) {
                        elementTarget = true;
                        elements.add(targetId);
                    }
                }
            }
        }
        return new ReplayOverlays(Set.copyOf(result), Set.copyOf(elements), elementTarget);
    }

    /** Carries an event's lookup identities into its lazily loaded dependency context. */
    public CommitAttempt withReplayLookupBindings(CommitAttempt source) {
        replayLookupBindings = source.replayLookupBindings;
        replayElements = source.replayElements;
        return this;
    }

    Map<String, String> aliasReplayBindings() {
        Map<String, String> captured = lookupSource.lookupBindings;
        if (identitySelections.isEmpty() && captured == null) { return Map.of(); }
        Map<String, String> result = captured == null ? new LinkedHashMap<>() : new LinkedHashMap<>(captured);
        for (var selection : identitySelections) {
            for (var selector : selection.target().values()) {
                result.put(selection.target().modelType().getName() + ":" + selector.property().property().name(),
                           selection.owner() == null ? "" : selection.owner());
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
        Map<String, Object> visible = new LinkedHashMap<>();
        graphEntities().forEach((key, entity) -> visible.put(key, entity.get()));
        CommitAttempt loaded = readResolver().resolveValidation(id, type, readStateIndex(), visible);
        Entity<?> before = loaded.entity(id);
        if (before != null && before.isPresent()) {
            throw new IllegalStateException("Alias creation returned existing primary model '" + id + "'");
        }
        loaded.joinReads(this);
        CommitAttempt owner = graphReadOwner;
        if (owner.graphReadEntities == null) { owner.graphReadEntities = new LinkedHashMap<>(); }
        owner.graphReadEntities.put(id, before);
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

    void bindGraphReads(CommitAttempt owner) {
        graphReadOwner = owner;
        if (readFacts != null) { owner.readFacts = readFacts; }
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
            ancestorReads.parentCollections().forEach(id -> recordGraphRelationship(this,
                    new ModelRelationshipRead(id, ModelRelationshipRead.Direction.PARENTS, null)));
        } finally {
            readCollector = previous;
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

    private static <K> void observeEarliest(Map<K, Long> observations, K key, long index) {
        Long previous = observations.get(key);
        if (previous == null || index < previous) { observations.merge(key, index, Math::min); }
    }

    private static <K> void observeLatest(Map<K, Long> observations, K key, long index) {
        Long previous = observations.get(key);
        if (previous == null || index > previous) { observations.merge(key, index, Math::max); }
    }

    static void graphValueRead(GraphView<?> graph) {
        CommitAttempt context = graphReadContext(graph);
        if (context == null) {
            return;
        }
        if (graph.node().data().type() == null) {
            throw graph.node().data().unknownType();
        }
        replayGraphReads(context, graph.context().readProof());
        String modelId = graph.node().data().id();
        boolean materialized = graph.node().data().entityResolved;
        if (context.readFacts != null && (graph.valueFacts != context.readFacts
                || !graph.materializedFact && materialized)) {
            observeEarliest(context.readFacts.models, modelId, graph.state().resolvedStateIndex());
            if (materialized && graph.node().data().entity() instanceof ModelRoot<?> root) {
                observeLatest(context.readFacts.revisions, modelId, root.stateIndex());
            }
            graph.materializedFact = materialized;
            graph.valueFacts = context.readFacts;
        }
        graphAliasRead(graph, context);
        recordOverlay(context, graph.state().replayOverlay(modelId));
        recordGraphValue(context, modelId, graph.node().data().type());
        // Keep the already loaded revision, not just its identity. A dynamic @Apply result may
        // promote this read to a write; treating it as a new model loses its expected sequence.
        if (graph.node().data().entityResolved) {
            CommitAttempt owner = context.graphReadOwner;
            synchronized (owner) {
                if (owner.graphReadEntities == null) {
                    owner.graphReadEntities = new LinkedHashMap<>();
                }
                owner.graphReadEntities.put(graph.node().data().id(), graph.node().data().entity());
            }
        }
    }

    Entity<?> graphReadEntity(String modelId) {
        CommitAttempt owner = graphReadOwner == null ? this : graphReadOwner;
        synchronized (owner) {
            return owner.graphReadEntities == null ? null : owner.graphReadEntities.get(modelId);
        }
    }

    private Map<String, Entity<?>> deadlineOrigins;

    void retainDeadlineOrigins(List<Change> changes) {
        if (graphReadOwner == null) { return; }
        for (Change change : changes) {
            Entity<?> origin = entities.get(change.modelId());
            if (!change.metadata().deadlines().isEmpty() || !io.fluxzero.sdk.scheduling.DeadlineMetadata.get(origin).isEmpty()) {
                if (origin != null) {
                    if (graphReadOwner.deadlineOrigins == null) {
                        graphReadOwner.deadlineOrigins = new LinkedHashMap<>();
                    }
                    graphReadOwner.deadlineOrigins.putIfAbsent(change.modelId(), origin);
                }
            }
        }
    }

    /** Original loaded revision retained before deadline evaluation stages changes for this attempt. */
    public Entity<?> deadlineOrigin(String modelId) {
        return deadlineOrigins == null ? null : deadlineOrigins.get(modelId);
    }

    /** Retains precommit stamps and deletion identities for graph reads in later substeps. */
    void retainWriteOrigins(List<Change> changes) {
        if (graphReadOwner == null || changes.isEmpty()) {
            return;
        }
        synchronized (graphReadOwner) {
            for (Change change : changes) {
                Entity<?> origin = entities.get(change.modelId());
                if (origin != null) {
                    if (graphReadOwner.graphReadEntities == null) {
                        graphReadOwner.graphReadEntities = new LinkedHashMap<>();
                    }
                    graphReadOwner.graphReadEntities.putIfAbsent(change.modelId(), origin);
                }
            }
        }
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
            if (owner == null) {
                known = Map.of();
            } else {
                synchronized (owner) {
                    known = owner.graphReadEntities == null ? Map.of() : new LinkedHashMap<>(owner.graphReadEntities);
                }
            }
        }

        /** Notes the changes before later parts of the check can read them. */
        void stage(CommitAttempt context, List<Change> changes) {
            if (owner == null) { return; }
            synchronized (owner) {
                for (Change change : changes) {
                    String id = change.modelId();
                    if (origins.containsKey(id)) { continue; }
                    Entity<?> read = owner.graphReadEntities == null ? null : owner.graphReadEntities.get(id);
                    Entity<?> loaded = context.entities.get(id);
                    origins.put(id, loaded == null ? read : loaded);
                    if (read == null) { unread.add(id); }
                }
            }
        }

        void restore() {
            if (owner == null) { return; }
            synchronized (owner) {
                if (owner.graphReadEntities == null) { return; }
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
        graphRelationshipRead(graph, direction, path, null, null);
    }

    static void graphRelationshipRead(GraphView<?> graph, ModelRelationshipRead.Direction direction, String path,
                                      Class<?> selectedType, String selectedName) {
        graphRelationshipRead(graph, direction, path, selectedType, selectedName, path);
    }

    static void graphRelationshipRead(GraphView<?> graph, ModelRelationshipRead.Direction direction, String path,
                                      Class<?> selectedType, String selectedName, String viewPath) {
        CommitAttempt context = graphReadContext(graph);
        if (context == null) {
            return;
        }
        replayGraphReads(context, graph.context().readProof());
        graphAliasRead(graph, context);
        ModelRelationshipRead read = new ModelRelationshipRead(graph.id().toString(), direction, path);
        if (context.readCollector != null || context.graphReadOwner.graphCaptures != null
                && !context.graphReadOwner.graphCaptures.isEmpty()) {
            graph.state().relationshipOverlays(read, selectedType, selectedName, graph.context(), graph.node(), viewPath)
                    .forEach(overlay -> recordOverlay(context, overlay));
        }
        if (context.readFacts != null) {
            observeEarliest(context.readFacts.relationships, read, graph.state().resolvedStateIndex());
        }
        recordGraphRelationship(context, read);
    }

    static void graphAliasRead(GraphView<?> graph) {
        GraphReadProof proof = graph.context().readProof();
        if (proof == null && !graph.state().hasAliasReads()) { return; }
        CommitAttempt context = graphReadContext(graph);
        replayGraphReads(context, proof);
        graphAliasRead(graph, context);
    }

    private static void graphAliasRead(GraphView<?> graph, CommitAttempt context) {
        if (context == null || !graph.state().hasAliasReads()) { return; }
        recordLookup(context, graph.state());
        boolean observeFact = context.readFacts != null && graph.aliasFacts != context.readFacts;
        graph.state().readAliases((alias, owner) -> {
            if (observeFact) {
                long boundary = graph.state().resolvedStateIndex();
                observeEarliest(context.readFacts.models, alias, boundary);
                if (owner != null) { observeEarliest(context.readFacts.models, owner, boundary); }
            }
            recordGraphAlias(context, alias, owner, observeFact);
        });
        if (observeFact) { graph.aliasFacts = context.readFacts; }
    }

    private static void recordLookup(CommitAttempt context, GraphState state) {
        if (context.readCollector == null) { return; }
        state.readLookup(context, (key, owner) -> recordLookup(context, key, owner, state.replayOverlay(owner)));
    }

    private static void recordLookup(CommitAttempt context, String key, String owner, ReplayOverlay overlay) {
        CommitAttempt source = context.lookupSource;
        synchronized (source) {
            if (source.lookupBindings == null) { source.lookupBindings = new LinkedHashMap<>(); }
            String previous = source.lookupBindings.putIfAbsent(key, owner);
            if (previous != null) {
                if (!previous.equals(owner)) { throw new ReadBoundaryConflict(owner, context.readStateIndex()); }
                return;
            }
            if (overlay != null) {
                source.lookupBindings.put(LOOKUP_OVERLAY_PREFIX + key,
                        context.lookupPhase.name() + "\n" + overlay.modelType().getName() + "\n" + overlay.producer()
                        + "\n" + overlay.elementApplied());
            }
        }
    }

    private static void recordOverlay(CommitAttempt context, ReplayOverlay overlay) {
        if (overlay == null) { return; }
        if (context.readCollector != null && context.lookupMethod != null) {
            recordLookup(context, context.lookupKey(overlay.modelId(), overlay.modelId(), overlay.modelType(),
                    ModelIdResolution.EXACT), overlay.modelId(), overlay);
        }
        synchronized (context.graphReadOwner) {
            if (context.graphReadOwner.graphCaptures != null) {
                context.graphReadOwner.graphCaptures.forEach(proof -> proof.overlays.add(overlay));
            }
        }
    }

    static GraphReadProof aliasReadProof(GraphView<?> graph) {
        GraphReadProof retained = graph.context().readProof();
        if (!graph.state().hasAliasReads() && retained == null) { return null; }
        CommitAttempt context = graphReadContext(graph);
        if (context == null) { return null; }
        if (!graph.state().hasAliasReads()) { return retained; }
        recordLookup(context, graph.state());
        GraphReadProof proof = new GraphReadProof(context.graphReadOwner);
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
        result.aliases.addAll(first.aliases);
        result.aliases.addAll(second.aliases);
        result.overlays.addAll(first.overlays);
        result.overlays.addAll(second.overlays);
        return result;
    }

    private static void recordGraphAlias(CommitAttempt context, String alias, String resolvedId) {
        recordGraphAlias(context, alias, resolvedId, true);
    }

    private static void recordGraphAlias(CommitAttempt context, String alias, String resolvedId, boolean observeFact) {
        CommitAttempt owner = context.graphReadOwner;
        synchronized (owner) {
            if (observeFact && context.readFacts != null) {
                String selected = alias.equals(resolvedId) ? null : resolvedId;
                AliasRead previous = context.readFacts.aliases.get(alias);
                if (previous == null) {
                    previous = context.readFacts.aliases.putIfAbsent(alias, new AliasRead(alias, selected));
                }
                if (previous != null && !Objects.equals(previous.owner(), selected)) {
                    context.readFacts.inconsistentAliases = true;
                }
            }
            if (owner.graphAliases == null) {
                owner.graphAliases = new LinkedHashSet<>();
                owner.graphApplyAliases = new LinkedHashSet<>();
                owner.graphAliasHeads = new LinkedHashSet<>();
                owner.graphApplyAliasHeads = new LinkedHashSet<>();
            }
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

    private static void recordGraphRelationship(CommitAttempt context, ModelRelationshipRead read) {
        CommitAttempt owner = context.graphReadOwner;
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
        private final Set<ReplayOverlay> overlays = new LinkedHashSet<>();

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
        if (proof != null) { replayGraphReads(graphReadContext(graph), proof); }
    }

    private static void replayGraphReads(CommitAttempt context, GraphReadProof proof) {
        if (proof != null && context != null && proof.owner == context.graphReadOwner
            && proof.generation == context.graphReadOwner.graphReadGeneration) {
            synchronized (proof.owner) {
                proof.values.forEach((id, type) -> recordGraphValue(context, id, type));
                proof.relationships.forEach(read -> recordGraphRelationship(context, read));
                proof.aliases.forEach(read -> recordGraphAlias(context, read.alias(), read.owner()));
                proof.overlays.forEach(overlay -> recordOverlay(context, overlay));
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
            || provenance.repository() != graph.state().repository()) {
            return null;
        }
        ModelReadBoundary boundary = graph.state().boundary();
        if (boundary.before() || boundary.commitId() != null || boundary.eventIndex() != null
            || context.readFacts == null && provenance.boundary() != graph.state().resolvedStateIndex()) {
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
        result.graphReadOwner = this;
        result.readCollector = new LinkedHashSet<>();
        return result;
    }

    /** Creates an SDK validation context that records ordinary Graph reads against this commit attempt. */
    CommitAttempt validationContext() {
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex();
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
        if (loadedType == null || !target.modelType().isAssignableFrom(loadedType)) {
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
        if (entity != null && lookupMethod != null && graphReadOwner != null && !lookupOverlayValues.isEmpty()) {
            recordOverlay(this, lookupOverlays().get(entity.id().toString()));
        }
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

    CommitAttempt withLookupOverlay(Map<String, ModelReducer.AppliedValue> values) {
        lookupOverlayValues = values;
        lookupOverlayProofs = null;
        lookupRelationshipProofs = null;
        return this;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    CommitAttempt withValues(Map<String, Object> values) {
        if (values.isEmpty()) {
            return this;
        }
        LinkedHashMap<String, Entity<?>> updated = new LinkedHashMap<>(entities);
        LinkedHashMap<String, Entity<?>> graphUpdated = graphOverlayEntities == null
                ? null : new LinkedHashMap<>(graphOverlayEntities);
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String modelId = entry.getKey();
            Object value = entry.getValue();
            Entity<?> current = updated.get(modelId);
            MutationPlan.ResolvedModel target = target(modelId);
            if (current == null || target == null) {
                current = graphReadEntity(modelId);
                if (current == null && value == null) {
                    continue;
                }
                Class modelType = value == null ? current.type() : value.getClass();
                if (current == null) {
                    current = ImmutableModelRoot.initial(modelId, modelType,
                            EntityMetadata.of(modelType).entityIdName(), null);
                }
                if (graphUpdated == null) { graphUpdated = new LinkedHashMap<>(); }
                graphUpdated.put(modelId, withValue(current, modelType, value));
                continue;
            }
            Class modelType = value == null ? target.modelType() : value.getClass();
            updated.put(modelId, withValue(current, modelType, value));
        }
        CommitAttempt result = new CommitAttempt();
        result.readStateIndex = readStateIndex;
        result.resolution = resolution;
        result.entities = immutable(updated);
        result.provisionalReads = provisionalReads;
        result.withProvisionalReads(values.keySet());
        result.deferredBoundary = deferredBoundary;
        result.readFacts = readFacts;
        result.replayRepository = replayRepository;
        result.replayBoundary = replayBoundary;
        result.replayMembership = replayMembership;
        result.replayLookupBindings = replayLookupBindings;
        result.replayElements = replayElements;
        result.lookupSource = lookupSource;
        result.lookupOverlayValues = lookupOverlayValues;
        result.lookupOverlayProofs = lookupOverlayProofs;
        result.lookupRelationshipProofs = lookupRelationshipProofs;

        result.lookupMethod = lookupMethod;
        result.lookupReceiver = lookupReceiver;
        result.lookupScope = lookupScope;
        result.lookupPhase = lookupPhase;
        result.replayStorageFence = replayStorageFence;
        result.graphReadOwner = graphReadOwner;
        result.readCollector = readCollector;
        result.checkReadsOnly = checkReadsOnly;
        if (graphUpdated != null) {
            graphUpdated.putAll(updated);
            result.graphOverlayEntities = immutable(graphUpdated);
        }
        result.ancestorReads = ancestorReads;
        result.aliasResolutions = aliasResolutions;
        result.aliasSelections = aliasSelections;
        result.identitySelections = identitySelections;
        result.identityObservations = identityObservations;
        result.overlayAliasSelections(values);
        return result;
    }

    /** Keep durable lookup proof while rebinding reads to aliases changed by earlier local substeps. */
    private void overlayAliasSelections(Map<String, Object> values) {
        if (aliasResolutions.isEmpty()) { return; }
        LinkedHashMap<String, Entity<?>> available = new LinkedHashMap<>(graphEntities());
        List<MutationPlan.ResolvedModel> targets = new ArrayList<>(resolution.models());
        Map<String, String> selections = new LinkedHashMap<>(aliasSelections);
        for (var binding : aliasResolutions.entrySet()) {
            String alias = binding.getKey();
            String selectedId = aliasSelections.get(alias);
            Entity<?> exact = entities.get(alias);
            if (alias.equals(binding.getValue()) && exact != null && exact.sequenceNumber() >= 0L) { continue; }
            for (int i = 0; i < targets.size(); i++) {
                MutationPlan.ResolvedModel target = resolution.models().get(i);
                if (!target.modelId().equals(selectedId) || target.access().writes()) { continue; }
                Entity<?> selected = null;
                EntityMetadata metadata = EntityMetadata.of(target.modelType());
                for (var staged : values.entrySet()) {
                    if (staged.getValue() != null && target.modelType().isInstance(staged.getValue())
                        && (staged.getKey().equals(alias) || declaresAlias(staged.getValue(), alias))) {
                        selected = available.get(staged.getKey());
                        if (staged.getKey().equals(alias)) { break; }
                    }
                }
                if (selected == null && values.containsKey(binding.getValue())) {
                    Object ownerValue = values.get(binding.getValue());
                    if (!declaresAlias(ownerValue, alias)) {
                        selected = ImmutableModelRoot.initial(alias, target.modelType(), metadata.entityIdName(), null);
                    }
                }
                if (selected != null) {
                    String nextId = selected.id().toString();
                    available.put(nextId, selected);
                    selections.put(alias, nextId);
                    targets.set(i, new MutationPlan.ResolvedModel(nextId, target.modelType(), target.access(),
                                                                 target.sourceProperties()));
                }
            }
        }
        LinkedHashMap<String, Entity<?>> selectedEntities = new LinkedHashMap<>();
        targets.forEach(target -> selectedEntities.put(target.modelId(), available.get(target.modelId())));
        resolution = resolution.withResolvedModels(targets);
        entities = immutable(selectedEntities);
        graphOverlayEntities = immutable(available);
        aliasSelections = Map.copyOf(selections);
    }

    private static boolean declaresAlias(Object value, String alias) {
        if (value == null) { return false; }
        List<String> aliases = EntityMetadata.of(value.getClass()).aliases(value);
        return aliases != null && aliases.contains(alias);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Entity<?> withValue(Entity<?> current, Class modelType, Object value) {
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

    boolean markCascadeInvocation(int step, String id, Executable method) {
        if (cascadeInvocations == null) { cascadeInvocations = new java.util.HashMap<>(); }
        return cascadeInvocations.computeIfAbsent(step, ignored -> new java.util.HashSet<>())
                .add(new ModelReducer.CascadeInvocation(id, method));
    }

    private CommitAttempt cascadeParent;
    void cascadeParent(CommitAttempt parent) { cascadeParent = parent; }

    /** The Models that the active mutation of a nested check has read or staged; empty for any other attempt. */
    Map<String, Entity<?>> enclosingEntities() {
        return cascadeParent == null ? Map.of() : cascadeParent.graphEntities();
    }

    private boolean cachedCheckRefused;

    /** Notes on the active mutation that a nested check refused on state whose boundary came from the cache. */
    void refuseCachedCheck() { (graphReadOwner == null ? this : graphReadOwner).cachedCheckRefused = true; }

    /** Whether a nested check may have refused only because it could not see a commit that already completed. */
    boolean cachedCheckRefused() { return cachedCheckRefused; }

    void protectAssertionReads() {
        protectedAssertions = true;
        if (cascadeParent != null) {
            (cascadeParent.graphReadOwner == null ? cascadeParent : cascadeParent.graphReadOwner).protectAssertionReads();
        }
    }

    void bindCascadeReads(CommitAttempt loaded) {
        if (cascadeParent == null) { loaded.bindGraphReads(this); }
        else { loaded.joinReads(cascadeParent); }
    }

    ModelConflictPolicy conflictPolicy(ModelConflictPolicy configured) {
        ModelConflictPolicy result = resolveConflictPolicy(configured);
        return protectedAssertions && result == ModelConflictPolicy.ACCEPT ? ModelConflictPolicy.FAIL : result;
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
        boolean creation = !change.existedBefore() && change.beforeSequenceNumber() < 0L;
        ModelConflictPolicy result = inherit(change.conflictPolicy(), application);
        return creation && result == ModelConflictPolicy.ACCEPT ? ModelConflictPolicy.FAIL : result;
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
