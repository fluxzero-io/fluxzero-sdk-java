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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.modeling.ModelRelationshipTraversal;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.repository.ModelAncestorResolver;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelIdResolution;
import io.fluxzero.sdk.persisting.repository.ModelTypeResolver;
import jakarta.annotation.Nullable;
import lombok.AccessLevel;
import lombok.Builder;

import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Construction boundary for the single indexed {@link Graph} implementation.
 * <p>
 * Applications normally obtain graphs through injection or {@link ModelRepository#loadGraph(Id)}.
 */
public final class Graphs {
    private Graphs() {
    }

    /** Creates a lazy one-model graph without loading relationships. */
    public static <T> Graph<T> lazy(Entity<T> entity, long stateIndex, ModelRepository repository) {
        return GraphState.entity(entity, stateIndex, repository, Map.of(entity.id().toString(), entity),
                                 false, false, ModelReadBoundary.current(), Map.of()).root();
    }

    /** Internal result view retaining a known revision without consulting a subsequent current cache entry. */
    public static <T> Graph<T> pinnedRevision(Entity<T> entity, long stateIndex, ModelRepository repository) {
        return GraphState.entity(entity, stateIndex, repository, Map.of(entity.id().toString(), entity),
                                 false, true, ModelReadBoundary.state(stateIndex, false), Map.of())
                .valueHistory(false).root();
    }

    /** Creates a detached graph whose model and relationship state remain lazy. */
    public static <T> Graph<T> lazy(Object modelId, Class<T> modelType, ModelRepository repository) {
        return lazy(modelId, modelType, repository, true);
    }

    /** Creates a lazy alias-aware graph with optional ID conversion and affixes. */
    public static <T> Graph<T> lazy(Object modelId, Class<T> modelType, ModelRepository repository, boolean applyAffixes) {
        EntityMetadata.validate(modelType);
        ModelIdResolution resolution = applyAffixes ? ModelIdResolution.FUNCTIONAL : ModelIdResolution.LITERAL;
        String primary = resolution.primaryId(modelId, modelType);
        Graph<T> mutation = inMutation(modelId, primary, resolution, modelType, repository);
        if (mutation != null) { return mutation; }
        return GraphState.identity(modelId, primary, resolution, modelType, repository).root();
    }

    /** Creates a graph whose root deliberately resolves to the latest state instead of a handler boundary. */
    public static <T> Graph<T> lazyCurrent(Object modelId, Class<T> modelType, ModelRepository repository) {
        return lazyCurrent(modelId, modelType, repository, true);
    }

    /** Creates a deliberately current alias-aware graph with optional ID conversion and affixes. */
    public static <T> Graph<T> lazyCurrent(Object modelId, Class<T> modelType, ModelRepository repository, boolean applyAffixes) {
        EntityMetadata.validate(modelType);
        ModelIdResolution resolution = applyAffixes ? ModelIdResolution.FUNCTIONAL : ModelIdResolution.LITERAL;
        Graph<T> mutation = inMutation(modelId, resolution.primaryId(modelId, modelType),
                                       resolution, modelType, repository);
        if (mutation != null) { return mutation; }
        if (repository instanceof ModelGraphResolver resolver) {
            ModelBatchScope.Snapshot snapshot = resolver.graphStagedValues(ModelReadBoundary.current());
            // Pending values of the message batch are overlaid per call, so only an unstaged Graph can be shared.
            return snapshot.values().isEmpty()
                    ? resolver.currentGraphInMessage(modelId, modelType, applyAffixes, () -> resolveCurrent(
                            modelId, modelType, repository, resolver, applyAffixes, resolution, snapshot))
                    : resolveCurrent(modelId, modelType, repository, resolver, applyAffixes, resolution, snapshot);
        }
        return ofLoaded(applyAffixes ? repository.loadCurrent(modelId, modelType)
                                : repository.loadCurrent(modelId.toString(), modelType), repository);
    }

    private static <T> Graph<T> resolveCurrent(Object modelId, Class<T> modelType, ModelRepository repository,
                                               ModelGraphResolver resolver, boolean applyAffixes,
                                               ModelIdResolution resolution, ModelBatchScope.Snapshot snapshot) {
        {
            ModelGraphResolver.Identity identity = applyAffixes
                    ? resolver.resolveCurrentGraphIdentity(modelId, false, modelType, snapshot)
                    : resolver.resolveCurrentGraphIdentity(modelId, resolution, modelType, snapshot);
            if (identity != null) {
                return resolvedRoot(modelId, modelType, repository, snapshot, identity, resolution);
            }
            ModelGraphResolver.Value loaded = applyAffixes ? resolver.loadCurrentGraphValue(modelId, modelType)
                    : resolver.loadCurrentGraphValue(modelId, modelType, false);
            String primary = resolution.primaryId(modelId, modelType);
            Entity<?> overlaid = snapshot.overlay(primary, modelType, loaded.entity());
            if (overlaid.isEmpty() && !primary.equals(modelId.toString())) {
                Entity<?> alias = snapshot.overlay(modelId.toString(), modelType, loaded.entity());
                if (alias.isPresent() && allowsAliasFallback(repository, modelId.toString(), modelType, loaded.boundary())) {
                    overlaid = alias;
                }
            }
            @SuppressWarnings("unchecked") Entity<T> entity = (Entity<T>) overlaid;
            return GraphState.entity(entity, loaded.boundary().stateIndex(), repository,
                    Map.of(entity.id().toString(), entity), false, true, loaded.boundary(), Map.of())
                    .valueHistory(loaded.historical()).batchSnapshot(snapshot).root();
        }
    }

    /** Discovers an untyped root from its head while leaving its authoritative value lazy. */
    public static Graph<?> lazy(Object modelId, ModelRepository repository) {
        return lazy(modelId, repository, true);
    }

    /** Discovers the root at call time while optionally bypassing typed-ID conversion and affixes. */
    public static Graph<?> lazy(Object modelId, ModelRepository repository, boolean applyAffixes) {
        ModelIdResolution resolution = applyAffixes ? ModelIdResolution.FUNCTIONAL : ModelIdResolution.LITERAL;
        Class<?> requestedType = modelId instanceof Id<?> id ? id.getType() : Object.class;
        CommitAttempt context = readContext(repository);
        if (context != null) {
            context.ensureReadBoundary();
            if (!(repository instanceof ModelGraphResolver resolver)) {
                throw new UnsupportedOperationException("Transactional Graph reads require a ModelGraphResolver");
            }
            ModelReadBoundary boundary = context.graphReadBoundary();
            String original = context.replayedSelection(
                    modelId, resolution.primaryId(modelId, requestedType), requestedType);
            if (original != null) {
                modelId = original;
                resolution = ModelIdResolution.EXACT;
            }
            ModelGraphResolver.Identity identity = resolution.resolveIdentity(resolver, modelId, requestedType, boundary, false);
            if (identity == null) {
                throw new UnsupportedOperationException("Transactional untyped Graph reads require identity metadata");
            }
            Map<String, Entity<?>> models = context.graphEntities();
            ModelBatchScope.Snapshot snapshot = resolver.graphStagedValues(boundary).withValues(models);
            String primary = resolution.primaryId(modelId, requestedType);
            Entity<?> overlay = original != null ? snapshot.overlayExactIdentity(primary, requestedType)
                    : snapshot.overlayIdentity(primary, requestedType, identity.modelId(), identity.hasIdentity());
            if ((overlay == null ? !identity.present() : overlay.isEmpty()) && !primary.equals(modelId.toString())) {
                Entity<?> alias = snapshot.overlayIdentity(modelId.toString(), requestedType,
                                                           identity.modelId(), identity.hasIdentity());
                if (alias != null && alias.isPresent()
                    && allowsAliasFallback(repository, modelId.toString(), requestedType, identity.boundary())) {
                    overlay = alias;
                }
            }
            Class<?> type = identity.entity() instanceof ModelGraphResolver.HeadValue head ? head.type() : requestedType;
            GraphState state = overlay == null
                    ? GraphState.identity(identity.modelId(), identity.modelId(), true, type, repository, boundary, models)
                            .retainIdentity(identity)
                    : GraphState.entity(overlay, context.readStateIndex(), repository, models, false, true, boundary, Map.of());
            state.trackLookup(modelId, primary, requestedType);
            return context.trackGraph(state.valueHistory(false).batchSnapshot(snapshot).root(), repository);
        }
        if (repository instanceof ModelGraphResolver resolver) {
            ModelBatchScope.Snapshot snapshot = resolver.graphStagedValues(ModelReadBoundary.current());
            Class<?> expected = modelId instanceof Id<?> id ? id.getType() : Object.class;
            ModelGraphResolver.Identity identity = expected == Object.class
                    ? resolver.resolveUntypedGraphIdentity(modelId)
                    : applyAffixes ? resolver.resolveGraphIdentity(modelId, expected, ModelReadBoundary.current())
                    : resolver.resolveGraphIdentity(modelId, resolution, expected, ModelReadBoundary.current());
            if (identity != null && (expected != Object.class
                                     || identity.entity() instanceof ModelGraphResolver.HeadValue)) {
                return resolvedRoot(modelId, expected, repository, snapshot, identity, resolution);
            }
        }
        return ofLoaded(applyAffixes ? repository.load(modelId) : repository.load(modelId, false), repository);
    }

    private static <T> Graph<T> resolvedRoot(Object requested, Class<T> expected, ModelRepository repository,
                                            ModelBatchScope.Snapshot snapshot, ModelGraphResolver.Identity identity) {
        return resolvedRoot(requested, expected, repository, snapshot, identity, false);
    }

    private static <T> Graph<T> resolvedRoot(Object requested, Class<T> expected, ModelRepository repository,
                                            ModelBatchScope.Snapshot snapshot, ModelGraphResolver.Identity identity,
                                            boolean exact) {
        return resolvedRoot(requested, expected, repository, snapshot, identity, ModelIdResolution.ofExact(exact));
    }

    private static <T> Graph<T> resolvedRoot(Object requested, Class<T> expected, ModelRepository repository,
                                            ModelBatchScope.Snapshot snapshot, ModelGraphResolver.Identity identity,
                                            ModelIdResolution resolution) {
        Entity<?> overlay = currentRootOverlay(requested, resolution, expected, repository, snapshot, identity);
        if (overlay != null) {
            return GraphState.entity(overlay, identity.boundary().stateIndex(), repository,
                    Map.of(overlay.id().toString(), overlay), false, true, identity.boundary(), Map.of())
                    .valueHistory(identity.historical()).batchSnapshot(snapshot).root();
        }
        Class<?> type = identity.entity() instanceof ModelGraphResolver.HeadValue value ? value.type() : expected;
        return GraphState.identity(identity.modelId(), identity.modelId(), true, type, repository)
                .retainIdentity(identity).valueHistory(identity.historical()).batchSnapshot(snapshot).root();
    }

    /** Selects the captured batch value that supersedes a root identity, without reading its durable body. */
    public static Entity<?> currentRootOverlay(Object requested, boolean exact, Class<?> expected,
                                               ModelRepository repository, ModelBatchScope.Snapshot snapshot,
                                               ModelGraphResolver.Identity identity) {
        return currentRootOverlay(requested, ModelIdResolution.ofExact(exact), expected, repository, snapshot, identity);
    }

    /** Selects a captured batch value using independent normalization and alias policy. */
    public static Entity<?> currentRootOverlay(Object requested, ModelIdResolution resolution, Class<?> expected,
                                               ModelRepository repository, ModelBatchScope.Snapshot snapshot,
                                               ModelGraphResolver.Identity identity) {
        boolean exact = resolution.exact();
        String primary = resolution.primaryId(requested, expected);
        Entity<?> overlay = exact ? snapshot.overlayExactIdentity(primary, expected)
                : snapshot.overlayIdentity(primary, expected, identity.modelId(), identity.hasIdentity());
        if ((overlay == null ? !identity.present() : overlay.isEmpty()) && !primary.equals(requested.toString())) {
            Entity<?> alias = snapshot.overlayIdentity(requested.toString(), expected, identity.modelId(), identity.hasIdentity());
            if (alias != null && alias.isPresent()
                && allowsAliasFallback(repository, requested.toString(), expected, identity.boundary())) {
                overlay = alias;
            }
        }
        return overlay;
    }

    static boolean allowsAliasFallback(ModelRepository repository, String requested, Class<?> type,
                                       ModelReadBoundary boundary) {
        return !(repository instanceof ModelGraphResolver resolver)
               || resolver.allowsAliasFallback(requested, type, boundary);
    }

    /** Creates a detached graph for an exact persisted identity. */
    public static <T> Graph<T> lazyRepositoryId(
            String repositoryId, Class<T> modelType, ModelRepository repository) {
        Graph<T> mutation = inMutation(repositoryId, repositoryId, true, modelType, repository);
        if (mutation != null) { return mutation; }
        return GraphState.identity(repositoryId, repositoryId, true, modelType, repository).root();
    }

    /**
     * Creates a Graph of a Model after a commit that the caller waited for. It is lazy, and shows that commit also in the
     * handler of an event, where other loads show the state right after that event. An evaluation or rebuild that makes
     * the change sees its own state instead.
     */
    public static <T> Graph<T> committed(String repositoryId, Class<T> modelType, ModelRepository repository) {
        Graph<T> mutation = inMutation(repositoryId, repositoryId, true, modelType, repository);
        if (mutation != null) { return mutation; }
        return repository instanceof DefaultModelRepository standard && standard.readsHandledState()
                ? GraphState.current(repositoryId, modelType, repository).root()
                : lazyRepositoryId(repositoryId, modelType, repository);
    }

    static <T> Graph<T> current(String repositoryId, Class<T> modelType, ModelRepository repository) {
        Graph<T> mutation = inMutation(repositoryId, repositoryId, true, modelType, repository);
        if (mutation != null) { return mutation; }
        if (repository instanceof ModelGraphResolver resolver && EntityMetadata.of(modelType).isModel()) {
            ModelBatchScope.Snapshot snapshot = resolver.graphStagedValues(ModelReadBoundary.current());
            ModelGraphResolver.Identity identity = resolver.resolveCurrentGraphIdentity(repositoryId, true, modelType, snapshot);
            if (identity != null) {
                return resolvedRoot(repositoryId, modelType, repository, snapshot, identity, true);
            }
        }
        throw new UnsupportedOperationException("Graph.current() requires repository support for exact current Model reads");
    }

    /** Creates a detached graph for a parent-scoped model. */
    public static <T> Graph<T> lazy(
            Object parentId, Class<?> parentType, Object modelId, Class<T> modelType, ModelRepository repository) {
        String repositoryId = EntityMetadata.validate(modelType).repositoryId(modelId, parentId, parentType);
        Graph<T> mutation = inMutation(modelId, repositoryId, true, modelType, repository);
        if (mutation != null) { return mutation; }
        return GraphState.identity(modelId, repositoryId, true, modelType, repository).root();
    }

    /** Loads a Model as {@link ModelRepository#load(Object, Class)} does, reading its relationships only on demand. */
    public static <T> Graph<T> loadModel(Object id, Class<T> type, ModelRepository repository, boolean applyAffixes) {
        if (repository instanceof DefaultModelRepository standard) {
            return standard.loadModelGraph(id, type, applyAffixes);
        }
        return ofLoaded(applyAffixes ? repository.load(id, type) : repository.load(id, type, false), repository);
    }

    /** Loads a Model by its typed ID, reading its relationships only on demand. */
    public static <T> Graph<T> loadModel(Id<T> id, ModelRepository repository, boolean applyAffixes) {
        return repository instanceof DefaultModelRepository standard
                ? standard.loadModelGraph(id, id.getType(), applyAffixes)
                : ofLoaded(applyAffixes ? repository.load(id) : repository.load(id, false), repository);
    }

    /** Loads a Model whose type follows from storage, unless the ID is typed. */
    public static <T> Graph<T> loadModel(Object id, ModelRepository repository, boolean applyAffixes) {
        if (repository instanceof DefaultModelRepository standard) {
            return cast(id instanceof Id<?> typed ? standard.loadModelGraph(id, typed.getType(), applyAffixes)
                                : standard.loadModelGraph(id, Object.class, false));
        }
        return ofLoaded(applyAffixes ? repository.load(id) : repository.load(id, false), repository);
    }

    /** Loads a parent-scoped Model, reading its relationships only on demand. */
    public static <T> Graph<T> loadModel(Object parentId, Class<?> parentType, Object id, Class<T> type,
                                         ModelRepository repository) {
        return repository instanceof DefaultModelRepository standard
                ? standard.loadModelGraph(EntityMetadata.validate(type).repositoryId(id, parentId, parentType), type, false)
                : ofLoaded(repository.load(parentId, parentType, id, type), repository);
    }

    /** Loads several Models as {@link ModelRepository#loadAll} does, reading relationships only on demand. */
    public static <T> List<Graph<T>> loadModels(List<?> ids, Class<T> type, ModelRepository repository,
                                                boolean applyAffixes) {
        if (repository instanceof DefaultModelRepository standard) {
            return standard.loadModelGraphs(ids, type, applyAffixes);
        }
        return (applyAffixes ? repository.loadAll(ids, type) : repository.loadAll(ids, type, false)).stream().map(entity -> ofLoaded(entity, repository)).toList();
    }

    private static <T> Graph<T> ofLoaded(Entity<T> entity, ModelRepository repository) {
        return lazy(entity, entity instanceof ModelRoot<?> root ? root.stateIndex() : -1L, repository);
    }

    /**
     * Creates a Graph of a value that was already read at the given boundary, which then also selects its relationships.
     */
    public static <T> Graph<T> loadedAt(ModelReadBoundary boundary, Entity<T> entity, ModelRepository repository) {
        return GraphState.loaded(entity, boundary.stateIndex(), repository)
                .loadedAt(new ModelGraphResolver.Value(entity, boundary, boundary.historical())).root();
    }

    /**
     * Creates a Graph of a current value that was already read. Its relationships are read when needed: from the
     * current state as long as the value still is the current one, and else from the last state in which it was known
     * to be. So a value never appears next to relationships that arose after it was replaced.
     *
     * @param stateIndex the last state in which this was the value, or a negative number if that is not known
     * @param ownState   the last state that this application itself stored before it read the value, which it has to
     *                   see also if it does not know yet whether another application replaced the value before that
     * @param pending    the updates of the message batch that are not stored yet, if these changed the value
     */
    public static <T> Graph<T> loaded(Entity<T> entity, long stateIndex, long ownState,
                                      @Nullable ModelBatchScope.Snapshot pending, ModelRepository repository) {
        // The revision of a document can be newer than the state to which the application has followed all updates.
        long known = Math.max(stateIndex, entity instanceof ModelRoot<?> root ? root.stateIndex() : -1L);
        GraphState result = GraphState.loaded(entity, known, repository);
        return (pending == null ? result.loadedCurrent(ownState) : result.batchSnapshot(pending)).root();
    }

    /** Resolves an ordinary Model read within the same input and staged state as a manual Graph read. */
    public static <T> Entity<T> loadModelInScope(Object id, Class<T> type, ModelRepository repository,
                                                 ModelIdResolution resolution) {
        Graph<T> graph = loadModelGraphInScope(id, type, repository, resolution);
        return graph == null ? null : loadedEntity(graph, repository);
    }

    /** Resolves a Graph whose value was read within the same input and staged state as a manual Graph read. */
    public static <T> Graph<T> loadModelGraphInScope(Object id, Class<T> type, ModelRepository repository,
                                                     ModelIdResolution resolution) {
        if (readContext(repository) == null) { return null; }
        Graph<T> graph = Object.class.equals(type)
                ? cast(lazy(id, repository, resolution == ModelIdResolution.FUNCTIONAL))
                : inMutation(id, resolution.primaryId(id, type), resolution, type, repository);
        GraphView<?> view = (GraphView<?>) graph;
        view.node().data().entity(view.node());
        CommitAttempt.graphValueRead(view);
        return graph;
    }

    private static <T> Entity<T> loadedEntity(Graph<T> graph, ModelRepository repository) {
        GraphView<?> view = (GraphView<?>) graph;
        return castEntity(usable(view.node().data().entity(view.node()), repository));
    }

    /** A value that another part of the active operation staged has to get the means to apply updates. */
    static <T> Entity<T> usable(Entity<T> entity, ModelRepository repository) {
        return repository instanceof DefaultModelRepository standard ? standard.usable(entity) : entity;
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> castEntity(Entity<?> entity) {
        return (Entity<T>) entity;
    }

    /** Loads ordinary Model collections at the attempt's input while preserving batched storage reads. */
    public static <T> List<Entity<T>> loadModelsInScope(List<String> ids, Class<T> type, ModelRepository repository) {
        List<Graph<T>> graphs = loadModelGraphsInScope(ids, type, repository);
        return graphs == null ? null : graphs.stream().map(graph -> loadedEntity(graph, repository)).toList();
    }

    /** Loads Graphs of Model collections at the attempt's input while preserving batched storage reads. */
    public static <T> List<Graph<T>> loadModelGraphsInScope(List<String> ids, Class<T> type, ModelRepository repository) {
        CommitAttempt context = readContext(repository);
        if (context == null) { return null; }
        EntityMetadata metadata = EntityMetadata.validate(type);
        if (ids.size() == 1 || metadata.hasAliases()
            || Modifier.isAbstract(type.getModifiers()) && metadata.rootConfiguration().orElseThrow().eventSourced()) {
            return ids.stream().map(id -> loadModelGraphInScope(id, type, repository, ModelIdResolution.LITERAL)).toList();
        }
        if (!(repository instanceof ModelGraphResolver resolver)) {
            throw new UnsupportedOperationException("Transactional Model reads require a ModelGraphResolver");
        }
        context.ensureReadBoundary();
        var boundary = context.graphReadBoundary();
        var snapshot = resolver.graphStagedValues(boundary).withValues(context.graphEntities());
        Map<String, Entity<?>> staged = new LinkedHashMap<>();
        Map<String, Class<?>> requested = new LinkedHashMap<>();
        for (String id : ids) {
            requested.put(id, type);
            Entity<?> overlay = snapshot.overlayExactIdentity(id, type);
            if (overlay != null) { staged.put(id, overlay); }
        }
        Map<String, Entity<?>> values = resolver.loadGraphValues(requested, boundary, staged, false);
        return ids.stream().map(id -> {
            Graph<T> graph = lazy(Graphs.<T>castEntity(values.get(id)), context, repository);
            CommitAttempt.graphValueRead((GraphView<?>) graph);
            return graph;
        }).toList();
    }

    static CommitAttempt readContext(ModelRepository repository) {
        CommitAttempt mutation = CommitAttempt.currentReadContext(repository);
        return mutation == null ? CommitAttempt.currentReplayContext(repository) : mutation;
    }

    private static <T> Graph<T> inMutation(Object requestedId, String repositoryId, boolean exact,
                                          Class<T> type, ModelRepository repository) {
        return inMutation(requestedId, repositoryId, ModelIdResolution.ofExact(exact), type, repository);
    }

    private static <T> Graph<T> inMutation(Object requestedId, String repositoryId, ModelIdResolution resolution,
                                          Class<T> type, ModelRepository repository) {
        CommitAttempt context = readContext(repository);
        if (context == null) { return null; }
        context.ensureReadBoundary();
        if (!(repository instanceof ModelGraphResolver)) {
            throw new UnsupportedOperationException("Transactional Graph reads require a ModelGraphResolver");
        }
        Map<String, Entity<?>> models = context.graphEntities();
        String original = resolution.exact() ? null : context.replayedSelection(requestedId, repositoryId, type);
        if (original != null) {
            requestedId = repositoryId = original;
            resolution = ModelIdResolution.EXACT;
        }
        boolean exact = resolution.exact();
        Entity<?> loaded = models.get(repositoryId);
        ModelReadBoundary boundary = context.graphReadBoundary();
        GraphState state = loaded != null && type.isAssignableFrom(loaded.type())
                ? GraphState.entity(loaded, context.readStateIndex(), repository, models, false, true, boundary, Map.of())
                : GraphState.identity(requestedId, repositoryId, resolution, type, repository, boundary, models);
        if (!exact && (loaded == null || loaded.isEmpty() || EntityMetadata.of(type).hasAliases())) {
            state.trackLookup(requestedId, repositoryId, type);
        }
        return context.trackGraph(state.valueHistory(false).batchSnapshot(
                ((ModelGraphResolver) repository).graphStagedValues(boundary).withValues(models)).root(), repository);
    }

    /** Creates the Graph of a handler parameter, which for a current read is the same as that of a loaded Model. */
    static <T> Graph<T> lazy(Entity<T> entity, CommitAttempt context, ModelRepository repository) {
        context.ensureReadBoundary();
        ModelReadBoundary boundary =
                context.mutationContext() || CommitAttempt.currentReplayContext(repository) != null
                        ? context.graphReadBoundary() : handlerBoundary(context.readStateIndex());
        if (boundary == null && repository instanceof DefaultModelRepository standard) {
            return standard.loadedGraph(entity, context.readStateIndex());
        }
        GraphState state = GraphState.entity(
                entity, context.readStateIndex(), repository, context.graphEntities(), false, true,
                boundary == null ? ModelReadBoundary.state(context.readStateIndex(), true) : boundary, Map.of());
        if (context.mutationContext()) { state.valueHistory(false); }
        return withReadProof(context.trackGraph(state.root(), repository),
                             context.injectedAliasReadProof(entity.id().toString()));
    }

    /** Keeps complete-change views lazy at their exact boundary, including unknown descendants. */
    static <T> Graph<T> changedGraph(String id, Class<T> type, long stateIndex, ModelRepository repository) {
        return changedGraph(id, type, stateIndex, repository, null);
    }

    static <T> Graph<T> changedGraph(String id, Class<T> type, long stateIndex, ModelRepository repository,
                                     ModelGraphResolver.ModelNode node) {
        if (!(repository instanceof ModelGraphResolver resolver)) {
            return repository.loadGraphAt(id, type, stateIndex, Graph.Options.DEFAULT);
        }
        ModelReadBoundary boundary = ModelReadBoundary.state(stateIndex, false);
        var head = changedGraphHead(id, type, stateIndex, node);
        ModelGraphResolver.Identity identity = head == null ? resolver.resolveGraphIdentity(id, true, type, boundary)
                : new ModelGraphResolver.Identity(id, !head.isDeleted(), boundary, true,
                        new ModelGraphResolver.HeadValue() {
                            @Override public Class<?> type() { return type; }
                            @Override public ModelHeadState head() { return head; }
                            @Override public Entity<?> get() {
                                Entity<?> entity = node.entity().get();
                                if (!(entity instanceof ModelRoot<?> root) || !id.equals(root.id().toString())
                                    || root.sequenceNumber() != head.getSequenceNumber()
                                    || root.stateIndex() != head.getStateIndex()) {
                                    throw new EventSourcingException(
                                            "Resolved Graph revision is no longer available for '%s' at state %d"
                                                    .formatted(id, head.getStateIndex()));
                                }
                                return entity;
                            }
                        });
        if (identity != null) {
            return GraphState.identity(id, id, true, type, repository).retainIdentity(identity)
                    .valueHistory(identity.historical()).root();
        }
        ModelGraphResolver.Value value = resolver.loadGraphValue(id, true, type, boundary);
        return GraphState.entity(value.entity(), value.boundary().stateIndex(), repository,
                Map.of(id, value.entity()), true, true, value.boundary(), Map.of())
                .valueHistory(value.historical()).root();
    }

    static ModelHeadState changedGraphHead(String id, Class<?> type, long stateIndex,
                                           ModelGraphResolver.ModelNode node) {
        if (node == null || !type.equals(node.knownType())
            || !(node.entity() instanceof ModelGraphResolver.HeadValue value) || !type.equals(value.type())) {
            return null;
        }
        ModelHeadState head = value.head();
        return head != null && id.equals(head.getModelId()) && head.getStateIndex() <= stateIndex ? head : null;
    }

    /** The boundary of the event that is handled or replayed, or null if the current state is read. */
    @Nullable
    private static ModelReadBoundary handlerBoundary(long stateIndex) {
        DeserializingMessage message = DeserializingMessage.getCurrent();
        if (Entity.isLoading()) {
            // Replay injects the pre-apply context. Its event envelope identifies the later
            // committed state and must not replace that context's already resolved boundary.
            ModelReadBoundary event = message == null ? null : ModelEventMetadata.readBoundary(message.getMetadata());
            if (event != null && event.substep() > 0) {
                return ModelReadBoundary.commit(event.commitId(), event.substep() - 1);
            }
            return ModelReadBoundary.state(stateIndex, false);
        }
        if (message != null && (message.getMessageType() == MessageType.EVENT
                                || message.getMessageType() == MessageType.NOTIFICATION)) {
            ModelReadBoundary boundary = ModelEventMetadata.readBoundary(
                    message.getMetadata(), message.getMessageType(), message.getIndex());
            if (boundary != null) {
                return boundary.resolved(stateIndex);
            }
        }
        return null;
    }

    /** Creates a complete graph from one coherent repository reconstruction. */
    public static <T> Graph<T> compose(
            String rootId, long stateIndex, Map<String, Entity<?>> models, List<ModelGraphEdge> edges,
            ModelRepository repository, boolean historical) {
        return compose(
                rootId, stateIndex, models, edges, repository, historical,
                ModelReadBoundary.state(stateIndex, false));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Entity<?> overlayStaged(Entity<?> durable, Entity<?> staged) {
        // Use the already captured, repository-owned values; do not consult an ambient batch a second time.
        if (!(durable instanceof ImmutableEntity<?> immutable)) { return staged; }
        ImmutableEntity<?> result = immutable.toBuilder().id(staged.id()).type((Class) staged.type())
                .idProperty(EntityMetadata.of(staged.type()).entityIdName()).value(staged.get()).build();
        return result instanceof ImmutableModelRoot root && staged instanceof ImmutableModelRoot<?> change
               && change.replaced() != null ? root.withPrevious(change.replaced()) : result;
    }

    /** Creates a complete graph while retaining its exact repository boundary for lazy relationship loads. */
    public static <T> Graph<T> compose(
            String rootId, long stateIndex, Map<String, Entity<?>> models, List<ModelGraphEdge> edges,
            ModelRepository repository, boolean historical, ModelReadBoundary boundary) {
        return GraphState.composed(
                rootId, stateIndex, models, edges, repository, historical,
                boundary, Map.of()).root();
    }

    /** Builds one indexed state with visible message-batch values applied before graph selection. */
    public static <T> Graph<T> compose(
            String rootId, long stateIndex, Map<String, Entity<?>> durableModels, List<ModelGraphEdge> durableEdges,
            ModelRepository repository, boolean historical, ModelReadBoundary boundary,
            String namespace, Class<T> rootType, Graph.Options options,
            Map<String, Entity<?>> staged,
            Function<Entity<?>, Graph<?>> supplementalLoader) {
        if (staged.isEmpty()) {
            return compose(
                    rootId, stateIndex, durableModels, durableEdges,
                    repository, historical, boundary);
        }
        Entity<?> stagedRoot = staged.get(rootId);
        if (stagedRoot != null && stagedRoot.get() == null) {
            Entity<?> durableRoot = durableModels.get(rootId);
            if (durableRoot == null) {
                durableRoot = ImmutableModelRoot.initial(
                        rootId, (Class) stagedRoot.type(),
                        EntityMetadata.validate(stagedRoot.type()).entityId().orElseThrow().name(), null);
            }
            Entity<?> deleted = overlayStaged(durableRoot, stagedRoot);
            return GraphState.composed(
                    rootId, stateIndex, Map.of(rootId, deleted), List.of(),
                    repository, historical, boundary, Map.of()).composedChanges(Set.of(rootId)).root();
        }
        LinkedHashMap<String, Entity<?>> models = new LinkedHashMap<>(durableModels);
        LinkedHashSet<ModelGraphEdge> edges = new LinkedHashSet<>(relationships(durableEdges, staged));
        List<ModelGraphEdge> stored = new ArrayList<>(durableEdges);

        LinkedHashSet<String> selected = selectedIds(rootId, edges, options);
        for (String modelId : selected) {
            Entity<?> candidate = staged.get(modelId);
            if (candidate == null || models.containsKey(modelId)
                || !ModelBatchScope.existedBefore(candidate)) {
                continue;
            }
            GraphView<?> supplemental = adapt(supplementalLoader.apply(candidate));
            models.putAll(supplemental.state().knownModels);
            edges.addAll(relationships(supplemental.state().edges, staged));
            stored.addAll(supplemental.state().edges);
        }

        LinkedHashSet<String> finalSelection = selectedIds(rootId, edges, options);
        LinkedHashMap<String, Entity<?>> selectedModels = new LinkedHashMap<>();
        for (String modelId : finalSelection) {
            Entity<?> candidate = staged.get(modelId);
            Entity<?> entity = models.get(modelId);
            if (candidate != null) {
                if (entity == null) {
                    entity = ImmutableModelRoot.initial(
                            modelId, (Class) candidate.type(),
                            EntityMetadata.validate(candidate.type()).entityId().orElseThrow().name(), null);
                }
                entity = overlayStaged(entity, candidate);
            }
            if (entity == null) {
                throw new IllegalArgumentException(
                        "Message-batch model graph contains an unloaded node " + modelId);
            }
            selectedModels.put(modelId, entity);
        }
        Class<?> effectiveRootType = stagedRoot == null ? rootType : stagedRoot.type();
        if (!rootType.isAssignableFrom(effectiveRootType)) {
            throw new IllegalArgumentException(
                    "Message-batch graph root '%s' has staged type %s instead of %s"
                            .formatted(rootId, effectiveRootType.getName(), rootType.getName()));
        }
        List<ModelGraphEdge> selectedEdges = edges.stream()
                .filter(edge -> finalSelection.contains(edge.getParentId())
                                && finalSelection.contains(edge.getChildId()))
                .toList();
        return GraphState.composed(
                rootId, stateIndex, selectedModels, selectedEdges,
                repository, historical, boundary, Map.of()).composedChanges(changed(stored, staged, finalSelection)).root();
    }

    static LinkedHashSet<String> selectedIds(
            String rootId, Collection<ModelGraphEdge> edges, Graph.Options options) {
        LinkedHashMap<String, List<ModelGraphEdge>> children = new LinkedHashMap<>();
        edges.forEach(edge -> children.computeIfAbsent(
                edge.getParentId(), ignored -> new ArrayList<>()).add(edge));
        return new LinkedHashSet<>(ModelRelationshipTraversal.traverse(
                List.of(rootId),
                new ModelRelationshipTraversal.Policy(
                        options.maxDepth(), options.maxModels(), false, false,
                        "Model graph exceeds maxModels " + options.maxModels(), null),
                frontier -> frontier.stream()
                        .flatMap(parent -> children.getOrDefault(parent, List.of()).stream())
                        .toList(),
                ModelGraphEdge::getChildId,
                null).modelIds());
    }

    /**
     * The stored relationships with those that changes in memory ended and started. The parents of a Model that was not
     * changed, or that kept its parents, are those that are stored: its value can still name a parent that was deleted.
     */
    public static List<ModelGraphEdge> relationships(
            Collection<ModelGraphEdge> stored, Map<String, ? extends Entity<?>> known) {
        List<ModelGraphEdge> result = new ArrayList<>(stored.size());
        for (ModelGraphEdge edge : stored) {
            if (!RelationshipChange.of(known.get(edge.getChildId())).parents()
                && !RelationshipChange.of(known.get(edge.getParentId())).endsChildren()) {
                result.add(edge);
            }
        }
        known.forEach((id, entity) -> {
            if (entity.isPresent() && replacesParents(entity)) {
                EntityMetadata.validate(entity.type()).parentRelationships(id, entity.get()).stream()
                        .filter(parent -> !RelationshipChange.deleted(known.get(parent.parentId())))
                        .map(parent -> parent.asGraphEdge(id)).forEach(result::add);
            }
        });
        return result;
    }

    /**
     * The Models of which a change in memory made a difference for a result with the selected Models: one of these was
     * changed, or the change of another one started, ended or prevented a relationship with it.
     */
    public static Set<String> changed(
            Collection<ModelGraphEdge> stored, Map<String, ? extends Entity<?>> known, Set<String> selected) {
        if (known.isEmpty()) { return Set.of(); }
        Set<String> result = new HashSet<>();
        selected.stream().filter(known::containsKey).forEach(result::add);
        stored.forEach(edge -> addChanged(edge.getChildId(), edge.getParentId(), known, selected, result));
        known.forEach((id, entity) -> {
            if (entity.isPresent() && replacesParents(entity)) {
                EntityMetadata.validate(entity.type()).parentRelationships(id, entity.get())
                        .forEach(parent -> addChanged(id, parent.parentId(), known, selected, result));
            }
        });
        return result;
    }

    private static void addChanged(String child, String parent, Map<String, ?> known, Set<String> selected,
                                   Set<String> result) {
        if (selected.contains(child) || selected.contains(parent)) {
            if (known.containsKey(child)) { result.add(child); }
            if (known.containsKey(parent)) { result.add(parent); }
        }
    }

    /** The staged Models that made a difference for a Graph that was composed with them. */
    public static Set<String> changed(Graph<?> graph) { return adapt(graph).state().composedChanges; }

    /** Whether the value of this Model tells its parents, instead of the stored relationships. */
    public static boolean replacesParents(Entity<?> entity) { return RelationshipChange.of(entity).parents(); }

    /** Whether this Model has the stored relationships, those with its children included. */
    public static boolean keepsRelationships(Entity<?> entity) {
        return RelationshipChange.of(entity).equals(RelationshipChange.NONE);
    }

    /** One reachable parent identity in deterministic traversal order. */
    public record AncestorPlacement(
            String id, int depth, List<ModelGraphEdge> incoming) {
    }

    /** Indexes parent edges once and returns every ancestor reachable from the supplied model roots. */
    public static List<AncestorPlacement> ancestors(
            Collection<String> roots, List<ModelGraphEdge> edges,
            int maxDepth, int maxModels) {
        return GraphState.ancestors(roots, edges, maxDepth, maxModels);
    }

    /** Description of one placement in a materialized graph manifest. */
    public record MaterializedNode(
            String id, Class<?> type, int parent, String relationshipPath, Supplier<?> value,
            Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines) {
        public MaterializedNode {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(value, "value");
            deadlines = deadlines == null ? Map.of() : Map.copyOf(deadlines);
            if (parent < -1) {
                throw new IllegalArgumentException("Materialized graph parent must be at least -1");
            }
        }
    }

    /** Creates the same indexed graph view for a materialized search document. */
    public static <T> Graph<T> materialized(
            List<MaterializedNode> nodes, Class<T> rootType, long stateIndex, Long previousStateIndex,
            ModelRepository repository, Map<Class<?>, List<String>> declaredPaths,
            Map<String, String> pathOverrides) {
        Graph<T> result = GraphState.materialized(
                nodes, rootType, stateIndex, previousStateIndex, repository, declaredPaths).root();
        return pathOverrides.isEmpty() ? result : remapPaths(result, pathOverrides);
    }

    /** Marks a live indexed view as having no retained previous Graph snapshot, including its descendants. */
    public static <T> Graph<T> withoutHistory(Graph<T> graph) {
        return withPrevious(graph, null);
    }

    static boolean isApplyResult(Graph<?> graph) {
        return graph instanceof GraphView<?> view && view.state().isApplyResult();
    }

    /** The Models by ID that operations on this Graph changed in memory, without storing them. */
    static Map<String, Entity<?>> localValues(Graph<?> graph) {
        return graph instanceof GraphView<?> view ? view.state().changes().values() : Map.of();
    }

    /** The type of the Model that a Graph changes. The Graph itself can have a supertype of it. */
    public static Class<?> modelType(Graph<?> graph) {
        GraphView<?> view = graph instanceof StagedGraph<?> staged ? staged.view()
                : graph instanceof GraphView<?> loaded ? loaded : null;
        Class<?> type = view == null ? graph.type() : view.node().data().type();
        if (view == null || type == null || !Modifier.isAbstract(type.getModifiers())) { return type; }
        Entity<?> entity = view.node().data().entity(view.node());
        return entity == null ? type : modelType(type, entity.get());
    }

    static Class<?> modelType(Class<?> declared, Object value) {
        return value != null && Modifier.isAbstract(declared.getModifiers()) && EntityMetadata.of(value.getClass()).isModel()
                ? value.getClass() : declared;
    }

    static Message message(Object update, Metadata metadata) {
        Message message = ModelCommitHandlerRegistry.modelMessage(update);
        return message.withMetadata(message.getMetadata().with(metadata));
    }

    /**
     * Refuses to write a Graph of another namespace: its changes would end up in that of the application. Also refuses
     * a Graph whose changes are staged: a separate commit would not include these.
     */
    public static void requireOwnNamespace(Graph<?> graph) {
        requireNotStaged(graph);
        if (graph instanceof GraphView<?> view && view.state().repository() instanceof DefaultModelRepository repository
            && Fluxzero.getOptionally().map(Fluxzero::modelRepository).orElse(null)
                    instanceof DefaultModelRepository own && !repository.sharesReadContext(own)) {
            throw new UnsupportedOperationException(
                    "%s '%s' was loaded from another namespace than the one in which this application stores its Models"
                            .formatted(graph.type().getSimpleName(), graph.id()));
        }
    }

    static void requireNotStaged(Object value) {
        if (value instanceof StagedGraph<?>) {
            throw new IllegalStateException(
                    "This Graph collects its changes since stageChanges(). Change it with its own methods, and store all "
                    + "of its changes with commit().");
        }
    }

    static List<GraphMutation> stagedChanges(Graph<?> graph) {
        requireNotStaged(graph);
        if (!(graph instanceof GraphView<?> view) || view.state().stagedChanges().isEmpty()) { return List.of(); }
        requireOwnNamespace(graph);
        return List.copyOf(view.state().stagedChanges().values());
    }

    /** Returns a lazy view whose values are transformed independently on first access. */
    public static <T> Graph<T> mapValues(Graph<T> graph, Function<? super Graph<?>, ?> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        GraphView<T> source = adapt(graph);
        return source.context().mapValues(mapper).view(source.node());
    }

    /** Returns an immutable graph view with remapped direct relationship paths. */
    public static <T> Graph<T> remapPaths(Graph<T> graph, Map<String, String> pathOverrides) {
        Objects.requireNonNull(pathOverrides, "pathOverrides");
        if (pathOverrides.isEmpty()) {
            return graph;
        }
        Map<String, String> overrides = Map.copyOf(pathOverrides);
        GraphView<T> source = adapt(graph);
        return source.context().remapPaths(
                path -> path == null ? null : overrides.getOrDefault(path, path), overrides).view(source.node());
    }

    /** Returns a view of an earlier state, whose changes are not stored by themselves. */
    public static <T> Graph<T> past(Graph<T> graph) {
        // Only a view that could store its changes needs the mark.
        return graph instanceof GraphView<T> view && !view.context().past()
               && view.state().repository() instanceof DefaultModelRepository
                ? view.context().asPast().view(view.node()) : graph;
    }

    /** Applies a view-local historical document fallback policy. */
    static <T> Graph<T> withDocumentFallback(Graph<T> graph, boolean enabled) {
        if (!enabled && !(graph instanceof GraphView<?>)) { return graph; }
        GraphView<T> source = adapt(graph);
        return source.context().withDocumentFallback(enabled).view(source.node());
    }

    /** Returns an immutable graph view carrying response-wide typed context. */
    public static <T> Graph<T> withContext(Graph<T> graph, Collection<?> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) {
            return graph;
        }
        GraphView<T> source = adapt(graph);
        return source.context().withContext(values).view(source.node());
    }

    static <T> Graph<T> withReadContext(Graph<T> graph, CommitAttempt.GraphReadContext reads) {
        if (!(graph instanceof GraphView<?>)) {
            if (reads != null) {
                throw new UnsupportedOperationException("Transactional Graph navigation requires SDK Graph views; "
                        + "custom ModelRepository implementations can construct them with Graphs.compose");
            }
            return graph;
        }
        GraphView<T> source = adapt(graph);
        return source.context().withReadContext(reads).view(source.node());
    }

    static <T> Graph<T> withReadProof(Graph<T> graph, CommitAttempt.GraphReadProof proof) {
        if (proof == null) { return graph; }
        GraphView<T> source = adapt(graph);
        return source.context().withReadProof(proof).view(source.node());
    }

    /** Returns a graph view containing matching branches and the ancestors required to reach them. */
    public static <T> Graph<T> filterBranches(Graph<T> graph, Predicate<? super Graph<?>> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        GraphView<T> source = adapt(graph);
        if (!source.state().complete()) {
            return filterBranches(cast(source.expanded()), predicate);
        }
        Set<GraphState.Node> retained = identitySet();
        Set<GraphState.Node> inside = identitySet();
        CommitAttempt.GraphReadProof[] proof = new CommitAttempt.GraphReadProof[1];
        CommitAttempt.captureGraphReads(source, () -> {
            source.stream().map(Graphs::asView).forEach(view -> {
                boolean matches = view.isPresent() && predicate.test(view);
                boolean inBranch = matches || view.node().parent() != null && inside.contains(view.node().parent());
                if (inBranch) {
                    inside.add(view.node());
                    retained.add(view.node());
                }
                if (matches) {
                    for (GraphState.Node parent = view.node().parent(); parent != null; parent = parent.parent()) {
                        retained.add(parent);
                    }
                }
            });
            return null;
        }, reads -> proof[0] = reads);
        return source.context().retain(retained, predicate, proof[0]).view(source.node());
    }

    /** Returns a lazy immutable view containing only selected serialized relationship paths. */
    public static <T> Graph<T> selectPaths(Graph<T> graph, Collection<String> paths) {
        Objects.requireNonNull(paths, "paths");
        if (paths.isEmpty()) {
            return graph;
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String path : paths) {
            String value = Objects.requireNonNull(path, "Graph path").trim();
            if (value.isEmpty() || !value.equals(path) || value.startsWith("/") || value.endsWith("/")
                || value.contains("//")) {
                throw new IllegalArgumentException(
                        "Graph paths must be non-empty relative slash-separated paths: " + path);
            }
            normalized.add(value);
        }
        GraphView<T> source = adapt(graph);
        if (!source.state().complete() && !source.state().metadataNavigation()) {
            return selectPaths(cast(source.expanded()), normalized);
        }
        return source.context().select(source.node(), Set.copyOf(normalized)).view(source.node());
    }

    /** Returns a graph-change view with an explicitly pinned preceding graph. */
    static <T> Graph<T> withPrevious(Graph<T> current, Graph<T> previous) {
        GraphView<T> source = adapt(current);
        return source.context().withPrevious(previous).view(source.node());
    }

    @SuppressWarnings("unchecked")
    static <T> GraphView<T> adapt(Graph<T> graph) {
        Objects.requireNonNull(graph, "graph");
        if (graph instanceof StagedGraph<T> staged) { return staged.view(); }
        return graph instanceof GraphView<?> view
                ? (GraphView<T>) view : GraphState.external(graph).rootView();
    }

    private static GraphView<?> asView(Graph<?> graph) {
        return (GraphView<?>) graph;
    }

    private static <T> Set<T> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    @SuppressWarnings("unchecked")
    static <T> Graph<T> cast(Graph<?> graph) {
        return (Graph<T>) graph;
    }

    /** Whether a Model of this type only keeps its current value. */
    public static boolean documentOnly(Class<?> type) {
        return type != null && EntityMetadata.of(type).rootConfiguration()
                .map(configuration -> !configuration.eventSourced()).orElse(false);
    }

    static boolean matchesType(Graph<?> graph, Class<?> requested) {
        Class<?> known = graph instanceof GraphView<?> view ? view.node().data().type() : graph.type();
        return known != null && requested.isAssignableFrom(known);
    }

    static <T> List<T> modelValues(List<Graph<T>> graphs) {
        if (graphs.size() > 1) {
            Map<GraphState, List<GraphState.NodeData>> batches = new IdentityHashMap<>();
            for (Graph<T> graph : graphs) {
                if (graph instanceof GraphView<T> view && view.state().metadataNavigation()
                    && !view.context().mappedValues() && !view.node().data().entityResolved
                    && !view.context().mayFallback(view.node())) {
                    batches.computeIfAbsent(view.state(), ignored -> new ArrayList<>()).add(view.node().data());
                }
            }
            batches.forEach((state, nodes) -> state.navigation().loadValues(nodes));
        }
        return graphs.stream().map(Graph::get).filter(Objects::nonNull).toList();
    }

    static List<Graph<?>> selectDescendants(Graph<?> graph, String path, String name, boolean knownOnly) {
        return descendants(graph, path, candidate -> (name == null || name.equals(candidate.modelName()))
                && (!knownOnly || candidate.knownType().isPresent()));
    }

    static List<Graph<?>> descendants(Graph<?> graph, String path, Predicate<Graph<?>> matches) {
        String selectedPath = GraphView.normalizePath(path);
        List<Graph<?>> result = new ArrayList<>();
        List<GraphView.PathGraph> frontier = List.of(new GraphView.PathGraph(graph, ""));
        while (!frontier.isEmpty()) {
            Map<GraphState, List<GraphState.Node>> batches = new IdentityHashMap<>();
            frontier.forEach(candidate -> {
                if (candidate.graph() instanceof GraphView<?> view && view.state().metadataNavigation()
                    && view.context().mayReadChildren(view.node())) {
                    batches.computeIfAbsent(view.state(), ignored -> new ArrayList<>()).add(view.node());
                }
            });
            batches.forEach(GraphState::prepareChildren);
            List<GraphView.PathGraph> next = new ArrayList<>();
            for (GraphView.PathGraph parent : frontier) {
                List<Graph<?>> children = parent.graph() instanceof GraphView<?> view
                        ? view.scopedChildren(null, null, false, true) : parent.graph().children();
                for (Graph<?> child : children) {
                    String childPath = child.relationshipPath();
                    String absolute = parent.path() == null || childPath == null ? null
                            : parent.path().isEmpty() ? childPath : parent.path() + '/' + childPath;
                    if ((selectedPath == null || Objects.equals(selectedPath, absolute)) && matches.test(child)) {
                        result.add(child);
                    }
                    if (selectedPath == null || absolute != null && selectedPath.startsWith(absolute + '/')) {
                        next.add(new GraphView.PathGraph(child, absolute));
                    }
                }
            }
            frontier = next;
        }
        return List.copyOf(result);
    }

    /** Traverses a union of roots once, batching each frontier and preserving shared navigation state. */
    static List<Graph<?>> related(List<Graph<?>> roots, boolean includeParents) {
        Map<String, Graph<?>> found = new LinkedHashMap<>();
        roots.forEach(root -> found.putIfAbsent(root.id().toString(), root));
        List<Graph<?>> frontier = List.copyOf(found.values());
        while (!frontier.isEmpty()) {
            Map<GraphState, List<GraphState.Node>> batches = new IdentityHashMap<>();
            for (Graph<?> graph : frontier) {
                if (graph instanceof GraphView<?> view && view.state().metadataNavigation()) {
                    batches.computeIfAbsent(view.state(), ignored -> new ArrayList<>()).add(view.node());
                }
            }
            batches.forEach((state, nodes) -> {
                state.prepareChildren(nodes);
                if (includeParents) { state.prepareParents(nodes); }
            });
            List<Graph<?>> next = new ArrayList<>();
            for (Graph<?> graph : frontier) {
                List<Graph<?>> adjacent = new ArrayList<>(graph instanceof GraphView<?> view
                        ? view.scopedChildren(null, null, false, true) : graph.children());
                if (includeParents) { adjacent.addAll(graph.parents()); }
                for (Graph<?> candidate : adjacent) {
                    if (found.putIfAbsent(candidate.id().toString(), candidate) == null) { next.add(candidate); }
                }
            }
            frontier = next;
        }
        return List.copyOf(found.values());
    }

    /** Identity lookup traverses metadata; ordinary stream/serialization retains its full-value contract. */
    static Stream<Graph<?>> lookupStream(Graph<?> graph) {
        if (!(graph instanceof GraphView<?> view) || !view.state().metadataNavigation()) {
            return graph.stream();
        }
        class Level {
            final List<Graph<?>> graphs;
            final Iterator<Graph<?>> iterator;
            boolean prepared;

            Level(List<Graph<?>> graphs) {
                this.graphs = graphs;
                iterator = graphs.iterator();
            }

            void prepare() {
                if (!prepared) {
                    Map<GraphState, List<GraphState.Node>> batches = new IdentityHashMap<>();
                    for (Graph<?> candidate : graphs) {
                        GraphView<?> child = (GraphView<?>) candidate;
                        if (child.context().mayReadChildren(child.node())) {
                            batches.computeIfAbsent(child.state(), ignored -> new ArrayList<>()).add(child.node());
                        }
                    }
                    batches.forEach(GraphState::prepareChildren);
                    prepared = true;
                }
            }
        }
        var iterator = new Iterator<Graph<?>>() {
            final Deque<Level> remaining = new ArrayDeque<>();
            Graph<?> next = graph;
            Graph<?> expand;

            public boolean hasNext() {
                if (next != null) {
                    return true;
                }
                if (expand != null) {
                    if (!remaining.isEmpty()) {
                        remaining.peekLast().prepare();
                    }
                    remaining.addLast(new Level(((GraphView<?>) expand).scopedChildren(null, null, false, true)));
                    expand = null;
                }
                while (!remaining.isEmpty()) {
                    if (remaining.peekLast().iterator.hasNext()) {
                        next = remaining.peekLast().iterator.next();
                        return true;
                    }
                    remaining.removeLast();
                }
                return false;
            }

            public Graph<?> next() {
                if (!hasNext()) {
                    throw new java.util.NoSuchElementException();
                }
                Graph<?> result = next;
                next = null;
                expand = result;
                return result;
            }
        };
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(
                iterator, Spliterator.ORDERED | Spliterator.NONNULL), false);
    }
}

/** One immutable placement/index state shared by every graph source and view. */
final class GraphState {
    final long stateIndex;
    final ModelRepository repository;
    private final boolean complete;
    final boolean historical;
    private final boolean exactBoundary;
    private final ModelReadBoundary boundary;
    private boolean historicalValues;
    // An eager apply has no replayable mutation, even when a later view or update derives from it.
    private boolean applyResult;
    /** The Models that update, delete and apply changed in this view only; without a value for a deleted Model. */
    private ChangeSet.State changes = ChangeSet.State.EMPTY;
    private ModelBatchScope.Snapshot initialSnapshot;
    /** The staged Models that made a difference when this state was composed. */
    Set<String> composedChanges = Set.of();
    /** Whether the root value was current when it was read, while the state of the relationships is still open. */
    private boolean loadedCurrent;
    private long ownStateWhenLoaded = -1L;
    final Map<String, Entity<?>> knownModels;
    final List<ModelGraphEdge> edges;
    private Map<String, GraphMutation> stagedChanges;
    private final Map<String, List<Node>> byId;
    private final Map<String, Node> detachedById;
    private final Map<Class<?>, List<String>> declaredPaths;
    private final Node root;
    private final Identity identity;
    private final NodeResolver nodeResolver;
    private final Map<String, Graph<?>> expansions = new ConcurrentHashMap<>();
    private final ViewContext canonical;
    private volatile Navigation navigation;
    private volatile GraphState related;
    private volatile ModelGraphResolver.Value sourceRead;
    private volatile ModelGraphResolver.Identity identityRead;
    private AliasLookup aliasLookup;

    /** Keep the requested lookup separate from the canonical identity, also in normalized untyped views. */
    GraphState trackLookup(Object requested, String primary, Class<?> type) {
        aliasLookup = new AliasLookup(this, requested.toString(), primary, type);
        return this;
    }

    /**
     * Reports the key of a consumed lookup that considered aliases, with the Model that an alias selected or empty if
     * nothing was found. The owner is null if the primary id was present, because that id always wins over an alias.
     */
    void readSelection(BiConsumer<String, String> consumer) {
        if (aliasLookup == null) { return; }
        GraphState source = aliasLookup.source();
        NodeData data = source.root.data();
        if (source.identityRead == null && source.sourceRead == null && !data.entityResolved) { return; }
        boolean aliased = !data.id().equals(aliasLookup.primary());
        if (aliased || data.type() == null || data.type() == Object.class
            || EntityMetadata.of(data.type()).hasAliases()) {
            boolean present = source.identityRead != null ? source.identityRead.present()
                    : source.sourceRead != null ? source.sourceRead.entity().isPresent() : data.entity().isPresent();
            consumer.accept(CommitAttempt.aliasLookupKey(aliasLookup.requested(), aliasLookup.primary(), aliasLookup.type()),
                            aliased ? data.id() : present ? null : "");
        }
    }

    void readAliases(BiConsumer<String, String> consumer) {
        if (aliasLookup != null) { aliasLookup.read(consumer); }
    }

    boolean hasAliasReads() { return aliasLookup != null; }

    private record AliasLookup(GraphState source, String requested, String primary, Class<?> type) {
        void read(BiConsumer<String, String> consumer) {
            NodeData data = source.root.data();
            ModelGraphResolver.Identity identity = source.identityRead;
            ModelGraphResolver.Value value = source.sourceRead;
            // Merely constructing a typed Graph (or reading an ID which does not resolve aliases) is not a read.
            if (identity == null && value == null && !data.entityResolved) { return; }
            String resolved = data.id();
            String durable = identity != null ? identity.modelId()
                    : value != null ? value.entity().id().toString() : resolved;
            boolean present = identity != null ? identity.present()
                    : value != null ? value.entity().isPresent() : data.entity().isPresent();
            if (present && primary.equals(durable)) { return; }
            consumer.accept(primary, durable);
            if (!resolved.equals(durable)) { consumer.accept(primary, resolved); }
            if (!primary.equals(requested) && EntityMetadata.of(type).hasAliases()) {
                consumer.accept(requested, durable);
                if (!resolved.equals(durable)) { consumer.accept(requested, resolved); }
            }
        }
    }

    private GraphState(
            long stateIndex, ModelRepository repository, boolean complete, boolean historical, boolean exactBoundary,
            ModelReadBoundary boundary, Map<String, Entity<?>> knownModels, List<ModelGraphEdge> edges,
            Map<String, GraphMutation> stagedChanges, List<Node> placements,
            Map<Class<?>, List<String>> declaredPaths, Node root, Identity identity) {
        this.stateIndex = stateIndex;
        this.repository = repository;
        this.complete = complete;
        this.historical = historical;
        this.exactBoundary = exactBoundary;
        this.boundary = boundary;
        this.historicalValues = boundary.historical();
        this.knownModels = Map.copyOf(knownModels);
        this.edges = List.copyOf(edges);
        this.stagedChanges = stagedChanges.isEmpty() ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(stagedChanges));
        this.declaredPaths = Map.copyOf(declaredPaths);
        this.root = root;
        this.identity = identity;
        this.nodeResolver = new NodeResolver(this);
        if (placements.size() == 1) {
            // A Graph of one loaded Model, which most callers only ask for its value.
            Node node = placements.getFirst();
            node.data().bind(nodeResolver);
            this.byId = Collections.singletonMap(node.data().indexId(), List.of(node));
            this.detachedById = node.detached() ? Collections.singletonMap(node.data().indexId(), node) : Map.of();
        } else {
            Set<NodeData> bound = Collections.newSetFromMap(new IdentityHashMap<>());
            placements.stream().map(Node::data).filter(bound::add).forEach(data -> data.bind(nodeResolver));
            LinkedHashMap<String, List<Node>> indexed = new LinkedHashMap<>();
            LinkedHashMap<String, Node> detached = new LinkedHashMap<>();
            placements.forEach(node -> {
                indexed.computeIfAbsent(node.data().indexId(), ignored -> new ArrayList<>()).add(node);
                if (node.detached()) {
                    detached.putIfAbsent(node.data().indexId(), node);
                }
            });
            indexed.replaceAll((ignored, nodes) -> List.copyOf(nodes));
            this.byId = Collections.unmodifiableMap(indexed);
            this.detachedById = Collections.unmodifiableMap(detached);
        }
        this.canonical = ViewContext.canonical(this);
    }

    static <T> GraphState entity(
            Entity<T> root, long stateIndex, ModelRepository repository, Map<String, Entity<?>> models,
            boolean historical, boolean exactBoundary, ModelReadBoundary boundary,
            Map<String, GraphMutation> changes) {
        if (models.isEmpty()) {
            Node node = new Node(NodeData.entity(root), null, null, true);
            return indexed(stateIndex, repository, false, historical, exactBoundary, boundary, models, List.of(), changes,
                           List.of(node), Map.of(), node,
                           new Identity(root.id(), root.id().toString(), true, root.type(), false));
        }
        LinkedHashMap<String, NodeData> data = entityData(models);
        String rootId = root.id().toString();
        // The given root can differ from the Model as it was read, which has another type if it does not exist.
        if (models.get(rootId) != root) { data.put(rootId, NodeData.entity(root)); }
        Node rootNode = new Node(data.get(root.id().toString()), null, null, true);
        List<Node> placements = new ArrayList<>();
        placements.add(rootNode);
        data.forEach((modelId, value) -> {
            if (!modelId.equals(root.id().toString())) {
                placements.add(new Node(value, null, null, true));
            }
        });
        return indexed(stateIndex, repository, false, historical, exactBoundary, boundary, models, List.of(), changes,
                       placements, Map.of(), rootNode,
                       new Identity(root.id(), root.id().toString(), true, root.type(), false));
    }

    static GraphState loaded(Entity<?> root, long stateIndex, ModelRepository repository) {
        return entity(root, stateIndex, repository, Map.of(), false, false, ModelReadBoundary.current(), Map.of());
    }

    /** Construction-only: relationships belong to the boundary at which the value was read. */
    GraphState loadedAt(ModelGraphResolver.Value value) {
        this.sourceRead = value;
        return valueHistory(value.historical());
    }

    /** Construction-only: relationships may be newer than the value as long as the value did not change. */
    GraphState loadedCurrent(long ownState) {
        this.loadedCurrent = true;
        this.ownStateWhenLoaded = ownState;
        return this;
    }

    /** Construction-only override: pinning a current read does not turn document authority into historical replay. */
    GraphState valueHistory(boolean historicalValues) {
        this.historicalValues = historicalValues;
        return this;
    }

    /** Construction-only snapshot handoff for deliberately current reads. */
    GraphState composedChanges(Set<String> changes) {
        this.composedChanges = changes;
        return this;
    }

    GraphState batchSnapshot(ModelBatchScope.Snapshot snapshot) {
        this.initialSnapshot = snapshot;
        return this;
    }

    static GraphState identity(
            Object requestedId, String repositoryId, boolean exact, Class<?> modelType, ModelRepository repository) {
        return identity(requestedId, repositoryId, exact, modelType, repository, ModelReadBoundary.current(), Map.of());
    }

    static GraphState identity(Object requestedId, String repositoryId, boolean exact, Class<?> modelType,
                                ModelRepository repository, ModelReadBoundary boundary, Map<String, Entity<?>> models) {
        return identity(requestedId, repositoryId, ModelIdResolution.ofExact(exact), modelType, repository, boundary, models);
    }

    static GraphState identity(Object requestedId, String repositoryId, ModelIdResolution resolution, Class<?> modelType,
                                ModelRepository repository) {
        return identity(requestedId, repositoryId, resolution, modelType, repository, ModelReadBoundary.current(), Map.of());
    }

    /** The current state by exact ID, also while an event is handled. */
    static GraphState current(String repositoryId, Class<?> modelType, ModelRepository repository) {
        return identity(repositoryId, repositoryId, ModelIdResolution.EXACT, modelType, repository,
                        ModelReadBoundary.current(), Map.of(), true);
    }

    static GraphState identity(Object requestedId, String repositoryId, ModelIdResolution resolution, Class<?> modelType,
                                ModelRepository repository, ModelReadBoundary boundary, Map<String, Entity<?>> models) {
        return identity(requestedId, repositoryId, resolution, modelType, repository, boundary, models,
                        boundary.historical());
    }

    private static GraphState identity(
            Object requestedId, String repositoryId, ModelIdResolution resolution, Class<?> modelType,
            ModelRepository repository, ModelReadBoundary boundary, Map<String, Entity<?>> models,
            boolean exactBoundary) {
        Identity identity = new Identity(requestedId, repositoryId, resolution.exact(), modelType, true);
        NodeData data = NodeData.identity(
                repositoryId, modelType, requestedId, resolution,
                !resolution.exact() && EntityMetadata.of(modelType).hasAliases());
        Node root = new Node(data, null, null, true);
        return indexed(boundary.stateIndex() == null ? -1L : boundary.stateIndex(), repository, false, false,
                       exactBoundary, boundary, models, List.of(), Map.of(),
                       List.of(root), Map.of(), root, identity);
    }

    static GraphState composed(
            String rootId, long stateIndex, Map<String, Entity<?>> models, List<ModelGraphEdge> edges,
            ModelRepository repository, boolean historical, ModelReadBoundary boundary,
            Map<String, GraphMutation> changes) {
        LinkedHashMap<String, NodeData> data = entityData(models);
        LinkedHashMap<String, List<ModelGraphEdge>> byParent = new LinkedHashMap<>();
        edges.forEach(edge -> byParent.computeIfAbsent(edge.getParentId(), ignored -> new ArrayList<>()).add(edge));
        List<Node> placements = new ArrayList<>();
        Node root = build(rootId, null, null, data, byParent, new LinkedHashSet<>(), placements);
        addDetached(data, placements);
        return indexed(stateIndex, repository, true, historical, true, boundary, models, edges,
                       changes, placements, Map.of(), root, null).valueHistory(historical);
    }

    static GraphState materialized(
            List<Graphs.MaterializedNode> specifications, Class<?> rootType, long stateIndex, Long previousStateIndex,
            ModelRepository repository, Map<Class<?>, List<String>> declaredPaths) {
        if (specifications.isEmpty() || specifications.getFirst().parent() != -1) {
            throw new IllegalArgumentException("Materialized graph must start with one root placement");
        }
        List<Node> placements = new ArrayList<>(specifications.size());
        for (int index = 0; index < specifications.size(); index++) {
            Graphs.MaterializedNode specification = specifications.get(index);
            if (specification.parent() >= index) {
                throw new IllegalArgumentException(
                        "Invalid parent placement %d for model graph node %s"
                                .formatted(specification.parent(), specification.id()));
            }
            NodeData data = NodeData.materialized(
                    specification.id(), specification.type(), specification.value(), specification.deadlines());
            Node parent = specification.parent() < 0 ? null : placements.get(specification.parent());
            Node node = new Node(data, parent, specification.relationshipPath(), false);
            if (parent != null) {
                parent.add(node);
            }
            placements.add(node);
        }
        placements.forEach(Node::freeze);
        Node root = placements.getFirst();
        if (!rootType.isAssignableFrom(root.data().type())) {
            throw new IllegalArgumentException(
                    "Materialized graph contains root type %s instead of %s"
                            .formatted(root.data().type().getName(), rootType.getName()));
        }
        GraphState state = indexed(stateIndex, repository, true, true, true, ModelReadBoundary.state(stateIndex, false), Map.of(),
                                   List.of(), Map.of(), placements, declaredPaths, root, null);
        state.root.data().previousStateIndex = previousStateIndex;
        return state;
    }

    static GraphState external(Graph<?> graph) {
        List<Graph<?>> graphs = graph.stream().toList();
        IdentityHashMap<Graph<?>, Node> nodes = new IdentityHashMap<>();
        List<Node> placements = new ArrayList<>(graphs.size());
        for (Graph<?> source : graphs) {
            Node parent = source == graph ? null : source.parent().map(nodes::get).orElse(null);
            Node node = new Node(NodeData.external(source), parent, source.relationshipPath(), false);
            if (parent != null) {
                parent.add(node);
            }
            nodes.put(source, node);
            placements.add(node);
        }
        placements.forEach(Node::freeze);
        return indexed(graph.stateIndex(), null, true, true, true, ModelReadBoundary.state(graph.stateIndex(), false), Map.of(),
                       List.of(), Map.of(), placements, Map.of(), placements.getFirst(), null);
    }

    private static GraphState indexed(
            long stateIndex, ModelRepository repository, boolean complete, boolean historical, boolean exactBoundary,
            ModelReadBoundary boundary, Map<String, Entity<?>> models, List<ModelGraphEdge> edges,
            Map<String, GraphMutation> changes, List<Node> placements,
            Map<Class<?>, List<String>> declaredPaths, Node root, Identity identity) {
        return new GraphState(stateIndex, repository, complete, historical, exactBoundary, boundary, models, edges,
                              changes, placements, declaredPaths, root, identity);
    }

    private static LinkedHashMap<String, NodeData> entityData(Map<String, Entity<?>> models) {
        LinkedHashMap<String, NodeData> result = new LinkedHashMap<>();
        models.forEach((id, entity) -> result.put(id, NodeData.entity(entity)));
        return result;
    }

    private static void addDetached(Map<String, NodeData> data, List<Node> placements) {
        data.values().forEach(value -> placements.add(new Node(value, null, null, true)));
    }

    private static Node build(
            String modelId, Node parent, String path, Map<String, NodeData> data,
            Map<String, List<ModelGraphEdge>> byParent, Set<String> visiting, List<Node> placements) {
        NodeData nodeData = data.get(modelId);
        if (nodeData == null) {
            throw new IllegalArgumentException("Graph contains edge to unloaded model " + modelId);
        }
        if (!visiting.add(modelId)) {
            throw new IllegalArgumentException("Graph contains a cycle through " + modelId);
        }
        Node result = new Node(nodeData, parent, path, false);
        placements.add(result);
        for (ModelGraphEdge edge : byParent.getOrDefault(modelId, List.of())) {
            result.add(build(edge.getChildId(), result, edge.getPath(), data, byParent, visiting, placements));
        }
        visiting.remove(modelId);
        result.freeze();
        return result;
    }

    static List<Graphs.AncestorPlacement> ancestors(
            Collection<String> roots, List<ModelGraphEdge> edges,
            int maxDepth, int maxModels) {
        LinkedHashMap<String, List<ModelGraphEdge>> parents = new LinkedHashMap<>();
        edges.forEach(edge -> parents.computeIfAbsent(
                edge.getChildId(), ignored -> new ArrayList<>()).add(edge));
        Set<String> rootIds = new LinkedHashSet<>(roots);
        LinkedHashMap<String, Integer> depths = new LinkedHashMap<>();
        LinkedHashMap<String, List<ModelGraphEdge>> incoming = new LinkedHashMap<>();
        ModelRelationshipTraversal.Result traversal;
        try {
            traversal = ModelRelationshipTraversal.traverse(
                    rootIds,
                    new ModelRelationshipTraversal.Policy(
                            maxDepth, maxModels, true, false,
                            "Model ancestor graph exceeds maxModels " + maxModels,
                            "Model ancestor graph exceeds maximum depth " + maxDepth),
                    frontier -> frontier.stream()
                            .flatMap(child -> parents.getOrDefault(child, List.of()).stream())
                            .toList(),
                    ModelGraphEdge::getParentId,
                    Function.identity(),
                    ignored -> List.of(),
                    (depth, models) -> models.forEach(model -> depths.put(model, depth)));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        List<String> cycle = ModelRelationshipTraversal.cycle(
                rootIds,
                child -> parents.getOrDefault(child, List.of()).stream()
                        .map(ModelGraphEdge::getParentId).toList());
        if (!cycle.isEmpty()) {
            throw new EventSourcingException(
                    "Model ancestor graph contains a cycle through " + cycle.getFirst());
        }
        traversal.edges().forEach(edge -> incoming.computeIfAbsent(
                edge.getParentId(), ignored -> new ArrayList<>()).add(edge));
        return traversal.modelIds().stream()
                .filter(modelId -> !rootIds.contains(modelId))
                .map(modelId -> new Graphs.AncestorPlacement(
                        modelId, depths.get(modelId),
                        List.copyOf(incoming.getOrDefault(modelId, List.of()))))
                .toList();
    }

    @SuppressWarnings("unchecked")
    <T> Graph<T> root() {
        return (Graph<T>) canonical.view(root);
    }

    @SuppressWarnings("unchecked")
    <T> GraphView<T> rootView() {
        return (GraphView<T>) canonical.view(root);
    }

    Graph<?> expand(Node node) {
        if (complete) {
            return canonical.view(node);
        }
        return expansions.computeIfAbsent(node.data().id(), ignored -> {
            NodeData data = node.data();
            data.entity(node);
            if (metadataNavigation()) {
                navigation();
            }
            return navigation == null ? load(data)
                    : navigation.stagedSnapshot.read(() -> load(data), Graphs::changed);
        });
    }

    private Graph<?> load(NodeData data) {
        Graph<?> loaded = loadProjection(data.id(), data.type());
        Map<String, Entity<?>> overlay = navigation == null ? knownModels : navigation.staged;
        if (!(loaded instanceof GraphView<?> graph) || !graph.state().complete()
            || overlay.isEmpty() && (identityRead == null || identityRead.present())) {
            return loaded;
        }
        if (RelationshipChange.deleted(overlay.get(data.id()))) {
            return navigated(GraphState.composed(data.id(), stateIndex(), Map.of(data.id(), overlay.get(data.id())),
                                                List.of(), repository, historical, boundary(), Map.of()))
                             .composedChanges(Set.of(data.id())).root();
        }
        List<ModelGraphEdge> stored = new ArrayList<>(graph.state().edges);
        LinkedHashMap<String, Entity<?>> models = new LinkedHashMap<>(graph.state().knownModels);
        LinkedHashSet<ModelGraphEdge> mergedEdges = new LinkedHashSet<>(
                Graphs.relationships(graph.state().edges, overlay));
        for (String id : Graphs.selectedIds(data.id(), mergedEdges, Graph.Options.DEFAULT)) {
            Entity<?> staged = overlay.get(id);
            if (staged != null && !models.containsKey(id) && ModelBatchScope.existedBefore(staged)) {
                GraphView<?> supplemental = Graphs.adapt(loadProjection(id, staged.type()));
                models.putAll(supplemental.state().knownModels);
                mergedEdges.addAll(Graphs.relationships(supplemental.state().edges, overlay));
                stored.addAll(supplemental.state().edges);
            }
        }
        models.putAll(overlay);
        return graph.context().decorate(navigated(GraphState.composed(
                data.id(), Math.max(stateIndex(), graph.state().stateIndex()), models, List.copyOf(mergedEdges),
                repository, historical, boundary(), Map.of())).composedChanges(Graphs.changed(
                        stored, overlay, Graphs.selectedIds(data.id(), mergedEdges, Graph.Options.DEFAULT))).root());
    }

    private Graph<?> loadProjection(String id, Class<?> type) {
        if (navigation == null) {
            return repository.loadGraph(id, type, boundary(), Graph.Options.DEFAULT);
        }
        return identityRead != null && !identityRead.present() && identityRead.modelId().equals(id)
                ? navigation.resolver.loadGraphProjection(id, type, boundary(), navigation.historicalValues,
                                                         root.data().entity())
                : navigation.resolver.loadGraphProjection(id, type, boundary(), navigation.historicalValues);
    }

    GraphState retainIdentity(ModelGraphResolver.Identity identity) {
        if (identity != null && identity.modelId().equals(root.data().id)) {
            this.identityRead = identity;
        }
        return this;
    }

    /** The parents that were found to be missing when the direct parents of this Model were read. */
    Set<String> absentParents(Node node) {
        Navigation current = related == null ? navigation : related.navigation();
        if (current == null) { return Set.of(); }
        synchronized (current) { return current.absentParents.getOrDefault(node.data().id(), Set.of()); }
    }

    List<Graph<?>> directParents(Node node, ViewContext context) {
        if (metadataNavigation()) {
            return navigation().parents(node, context);
        }
        Object value = node.data().value(node);
        if (value == null) {
            return List.of();
        }
        if (repository instanceof ModelGraphResolver && !node.data().hasDurableProjection()) {
            return relatedParents(node, value, context);
        }
        LinkedHashMap<String, Graph<?>> result = new LinkedHashMap<>();
        for (EntityMetadata.ParentRelationship relationship :
                EntityMetadata.of(node.data().type()).parentRelationships(node.data().id(), value)) {
            Class<?> parentType = relationship.parentType();
            if (parentType == null) {
                continue;
            }
            String repositoryId = relationship.parentId();
            Node internal = byId.getOrDefault(repositoryId, List.of()).stream()
                    .filter(candidate -> !candidate.detached() && parentType.isAssignableFrom(candidate.data().type()))
                    .findFirst().orElse(changes.values().isEmpty() ? detachedById.get(repositoryId) : null);
            if (internal != null && parentType.isAssignableFrom(internal.data().type())) {
                result.putIfAbsent(repositoryId, context.view(internal));
                continue;
            }
            if (node.data().hasDurableProjection()) {
                Graph<?> durable = node.data().durable();
                if (durable != null) {
                    durable.parents().stream()
                            .filter(parent -> parentType.isAssignableFrom(parent.type()))
                            .filter(parent -> repositoryId.equals(parent.id().toString()))
                            .map(context::decorate)
                            .forEach(parent -> result.putIfAbsent(repositoryId, parent));
                }
                continue;
            }
            if (repository == null) {
                continue;
            }
            Entity<?> changed = changes.values().get(repositoryId);
            Graph<?> parent = changed != null
                    ? navigated(GraphState.entity(changed, stateIndex(), repository, changes.values(), historical,
                                                  exactBoundary, boundary(), Map.of())).root()
                    : !changes.values().isEmpty()
                    ? navigated(GraphState.identity(repositoryId, repositoryId, true, parentType, repository,
                                                    boundary(), changes.values())).root()
                    : historical || exactBoundary
                    ? repository.loadGraph(
                            repositoryId, parentType, boundary, Graph.Options.DEFAULT)
                    : Graphs.lazy(repository.load(repositoryId, parentType), stateIndex, repository);
            if (parent.isPresent()) {
                result.putIfAbsent(repositoryId, context.decorate(parent));
            }
        }
        return List.copyOf(result.values());
    }

    /**
     * Only the relationships tell the parents: a value also names a parent that was deleted and created again. Those of
     * a Model that is placed below all parents that it names are known. The others are read for many Models at once.
     */
    private List<Graph<?>> relatedParents(Node node, Object value, ViewContext context) {
        if (namedParents(node, value).isEmpty()) { return List.of(); }
        Map<String, Node> placements = missingPlacements(node, value).isEmpty() ? placements(node) : null;
        if (placements != null) {
            return namedParents(node, value).stream().<Graph<?>>map(id -> context.view(placements.get(id))).toList();
        }
        GraphState related = related(node);
        if (!related.navigation().knowsParents(node.data().id())) {
            // Not more than one request, also for a large Graph.
            related.navigation().prepare(Stream.concat(Stream.of(node), byId.values().stream().map(List::getFirst)
                    .filter(other -> !other.detached() && !related.navigation().knowsParents(other.data().id()))
                    .filter(other -> {
                        Entity<?> known = other.data().resolvedEntity();
                        return known != null && !missingPlacements(other, known.get()).isEmpty();
                    })).map(other -> other.data().id()).distinct().limit(Navigation.MAX_REQUEST_SIZE).toList(),
                    ModelRelationshipRead.Direction.PARENTS);
        }
        return related.directParents(node, ((GraphView<?>) related.root()).context()).stream().<Graph<?>>map(parent -> {
            String id = parent.id().toString();
            Node known = byId.getOrDefault(id, List.of()).stream().filter(other -> !other.detached()).findFirst()
                    .orElse(changes.values().isEmpty() ? detachedById.get(id) : null);
            return known == null ? context.decorate(parent) : context.view(known);
        }).toList();
    }

    private static Set<String> namedParents(Node node, Object value) {
        return EntityMetadata.of(node.data().type()).parentRelationships(node.data().id(), value).stream()
                .map(EntityMetadata.ParentRelationship::parentId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Set<String> missingPlacements(Node node, Object value) {
        Set<String> result = namedParents(node, value);
        result.removeAll(placements(node).keySet());
        return result;
    }

    private Map<String, Node> placements(Node node) {
        Map<String, Node> result = new LinkedHashMap<>();
        byId.getOrDefault(node.data().id(), List.of()).stream().map(Node::parent)
                .filter(parent -> parent != null && !parent.detached())
                .forEach(parent -> result.putIfAbsent(parent.data().id(), parent));
        return result;
    }

    /** The Graph through which the relationships of the Models in this Graph are read, at the same boundary. */
    private GraphState related(Node node) {
        GraphState result = related;
        if (result == null) {
            synchronized (this) {
                result = related;
                if (result == null) {
                    result = navigated(GraphState.entity(node.data().entity(node), stateIndex(), repository,
                                                         knownModels, historical, true, boundary(), Map.of()));
                    // A Graph that was read completely keeps its state, also if a document was replaced since.
                    if (complete && Graphs.readContext(repository) == null) { result.valueHistory(true); }
                    related = result;
                }
            }
        }
        return result;
    }

    <T> Graph<T> replace(Entity<T> entity, Entity<T> previous, UnaryOperator<Entity<?>> replay) {
        LinkedHashMap<String, Entity<?>> updated = new LinkedHashMap<>(navigation == null ? knownModels : navigation.staged);
        String modelId = entity.id().toString();
        updated.put(modelId, entity);
        LinkedHashMap<String, GraphMutation> changes = new LinkedHashMap<>(stagedChanges);
        long graphStateIndex = stateIndex();
        Long readStateIndex = graphStateIndex >= 0L ? graphStateIndex : null;
        // A missing Model has head -1 even when its Graph was read from a non-empty namespace.
        // Keep that absence proof distinct from the snapshot used to resolve the commit.
        Long expectedStateIndex = entity instanceof ModelRoot<?> root ? root.stateIndex() : readStateIndex;
        GraphMutation addition = new GraphMutation(
                modelId, entity.type(), expectedStateIndex, readStateIndex, previous.isEmpty(), entity.get(), replay);
        if (entity instanceof ImmutableModelRoot<T> root && ModelValue.changed(previous.get(), entity.get())) {
            // Successive changes are stored as one.
            updated.put(modelId, entity = root.withPrevious(
                    changes.containsKey(modelId) && previous instanceof ImmutableModelRoot<T> changed
                    && changed.replaced() != null ? changed.replaced() : previous).changedFrom(previous));
        }
        changes.merge(modelId, addition, GraphMutation::then);
        return inheritSnapshot(GraphState.entity(entity, stateIndex(), repository, updated, historical,
                                                 exactBoundary || navigation != null, boundary(), changes))
                .withLocalValue(entity).root();
    }

    <T> Graph<T> replaceUnstaged(Entity<T> entity, boolean fromApply) {
        LinkedHashMap<String, Entity<?>> updated = new LinkedHashMap<>(navigation == null ? knownModels : navigation.staged);
        updated.put(entity.id().toString(), entity);
        GraphState result = inheritSnapshot(GraphState.entity(entity, stateIndex(), repository, updated, historical,
                                                              exactBoundary || navigation != null, boundary(), Map.of()));
        if (fromApply) { result.withLocalValue(entity).applyResult = true; }
        return result.root();
    }

    /**
     * This Model as root, and those around it, with the values that staged changes gave to Models. Shows the state at
     * which these changes were evaluated if that is later than the one shown so far. A Graph that was not read yet is
     * not bound to that state: its changes can be evaluated on the cache, which may not know the latest children yet.
     */
    Graph<?> withChanges(NodeData data, ChangeSet.State changes, boolean applied) {
        long known = stateIndex(), evaluated = changes.boundary() == null ? -1L : changes.boundary();
        boolean later = known >= 0L && evaluated > known;
        ModelReadBoundary shown = later ? ModelReadBoundary.state(changes.boundary(), true) : boundary();
        Map<String, Entity<?>> models = later ? new LinkedHashMap<>()
                : new LinkedHashMap<>(navigation == null ? knownModels : navigation.staged);
        models.putAll(changes.values());
        Entity<?> entity = models.getOrDefault(data.id(), later ? null : data.resolvedEntity());
        GraphState result = inheritSnapshot(entity == null
                ? GraphState.identity(data.id(), data.id(), true, data.type(), repository, shown, models)
                : GraphState.entity(entity, Math.max(known, evaluated), repository, models, historical,
                                    later || exactBoundary || navigation != null, shown, Map.of()));
        result.changes = changes;
        result.applyResult |= applied;
        return result.root();
    }

    private GraphState withLocalValue(Entity<?> entity) {
        changes = changes.with(Map.of(entity.id().toString(), entity));
        return this;
    }

    /** The revision behind a value of this view: the value itself, unless it was only changed in memory. */
    Entity<?> loaded(NodeData data) {
        return changes.values().containsKey(data.id()) ? ChangeSet.firstRevision(data.entity()) : data.entity();
    }

    ChangeSet.State changes() { return changes; }

    /**
     * Another Model that is reached from this one. Its Graph still stores the changes that were made before, except in an
     * {@code @Apply}: that only stores Models of its own type, and events of which it left the others out must stay readable.
     */
    private GraphState navigated(GraphState derived) {
        derived.stagedChanges = Graph.isApplying() ? Map.of() : stagedChanges;
        return inheritSnapshot(derived);
    }

    private GraphState inheritSnapshot(GraphState derived) {
        derived.applyResult = applyResult;
        derived.changes = changes;
        return derived.valueHistory(navigation == null ? historicalValues : navigation.historicalValues)
                .retainIdentity(identityRead)
                .batchSnapshot(navigation == null ? initialSnapshot : navigation.stagedSnapshot);
    }

    long stateIndex() {
        Long resolved = boundary().stateIndex();
        return resolved == null ? stateIndex : resolved;
    }

    /**
     * Returns the state index of a view, resolving it first for a root that was loaded lazily by ID inside an event
     * or notification handler. Such a root is bound to the state its message produced, but its index is only known
     * once that boundary has been resolved against storage, which otherwise happens on the first read.
     */
    long resolvedStateIndex() {
        long current = stateIndex();
        if (current >= 0L || !boundToHandlerMessage()) {
            return current;
        }
        NodeData source = root.data();
        synchronized (source) {
            sourceIdentity(source);
        }
        return stateIndex();
    }

    private boolean boundToHandlerMessage() {
        if (!(root.data().resolution instanceof NodeData.LazyIdentity) || !metadataNavigation() || historicalValues
            || boundary.stateIndex() != null || Entity.isLoading()
            || CommitAttempt.currentReadContext(repository) != null) {
            return false;
        }
        DeserializingMessage message = DeserializingMessage.getCurrent();
        return message != null
               && (message.getMessageType() == MessageType.EVENT || message.getMessageType() == MessageType.NOTIFICATION)
               && ModelEventMetadata.readBoundary(message.getMetadata(), message.getMessageType(), message.getIndex())
                  != null;
    }

    boolean complete() {
        return complete;
    }

    boolean historical() {
        return historical;
    }

    boolean exactBoundary() {
        return exactBoundary;
    }

    ModelRepository repository() {
        return repository;
    }

    ModelReadBoundary boundary() {
        Navigation current = navigation;
        ModelGraphResolver.Value source = sourceRead;
        ModelGraphResolver.Identity identity = identityRead;
        return current != null ? current.boundary : source != null ? source.boundary()
                : identity != null ? identity.boundary() : boundary;
    }

    /** Called with the source node locked; no path holding the navigation lock may resolve an ID. */
    synchronized ModelGraphResolver.Identity sourceIdentity(NodeData node) {
        if (identityRead == null) {
            ModelGraphResolver resolver = (ModelGraphResolver) repository;
            if (navigation != null) {
                synchronized (navigation) {
                    identityRead = resolveSourceIdentity(node, navigation.stagedSnapshot, navigation.boundary);
                    if (identityRead != null) {
                        navigation.boundary = identityRead.boundary();
                        navigation.historicalValues = identityRead.historical();
                        navigation.rememberSourceIdentity(node, identityRead);
                    }
                }
            } else {
                if (initialSnapshot == null) {
                    initialSnapshot = resolver.graphStagedValues(boundary);
                }
                identityRead = resolveSourceIdentity(node, initialSnapshot, boundary);
            }
            if (identityRead != null) {
                historicalValues = identityRead.historical();
            }
        }
        return identityRead;
    }

    private ModelGraphResolver.Identity resolveSourceIdentity(
            NodeData node, ModelBatchScope.Snapshot snapshot, ModelReadBoundary selected) {
        NodeData.LazyIdentity identity = (NodeData.LazyIdentity) node.resolution;
        ModelGraphResolver resolver = (ModelGraphResolver) repository;
        ModelGraphResolver.Identity loaded = exactBoundary && !historicalValues
                ? identity.resolution().resolveIdentity(resolver, identity.exact() ? node.id : identity.requestedId(),
                        node.type(), selected, false)
                : identity.resolution().resolveIdentity(resolver, identity.exact() ? node.id : identity.requestedId(),
                        node.type(), selected);
        if (loaded == null) {
            return null;
        }
        Entity<?> overlay = identity.exact() ? snapshot.overlayExactIdentity(node.id, node.type())
                : snapshot.overlayIdentity(node.id, node.type(), loaded.modelId(), loaded.hasIdentity());
        boolean present = overlay == null ? loaded.present() : overlay.isPresent();
        if (!identity.exact() && !present && !node.id.equals(identity.requestedId().toString())) {
            Entity<?> alias = snapshot.overlayIdentity(identity.requestedId().toString(), node.type(),
                                                       loaded.modelId(), loaded.hasIdentity());
            if (alias != null && alias.isPresent()
                && Graphs.allowsAliasFallback(repository, identity.requestedId().toString(), node.type(), loaded.boundary())) {
                overlay = alias;
            }
        }
        Entity<?> value = overlay;
        return value == null ? loaded : new ModelGraphResolver.Identity(
                value.id().toString(), value.isPresent(), loaded.boundary(), loaded.historical(), () -> value);
    }

    /** Value-only access retains its snapshot without allocating the relationship indexes. */
    synchronized Entity<?> sourceValue(NodeData node) {
        if (identityRead != null) {
            return identityRead.entity().get();
        }
        if (exactBoundary && !historicalValues && node.resolution instanceof NodeData.LazyIdentity identity
            && identity.exact()) {
            // An exact current view must not redirect an absent ID through a durable or staged alias.
            ModelGraphResolver.Identity resolved = sourceIdentity(node);
            if (resolved != null) { return resolved.entity().get(); }
        }
        if (navigation != null) {
            return navigation.sourceValue(node);
        }
        ModelGraphResolver resolver = (ModelGraphResolver) repository;
        if (initialSnapshot == null) {
            initialSnapshot = resolver.graphStagedValues(boundary);
        }
        NodeData.LazyIdentity identity = (NodeData.LazyIdentity) node.resolution;
        ModelGraphResolver.Value loaded = exactBoundary && !historicalValues
                ? identity.resolution().loadValue(resolver, identity.exact() ? node.id : identity.requestedId(),
                                          node.type(), boundary, false)
                : identity.resolution().loadValue(resolver, identity.exact() ? node.id : identity.requestedId(),
                                          node.type(), boundary);
        Entity<?> entity = overlaySource(initialSnapshot, node, identity, loaded.entity(), loaded.boundary());
        sourceRead = loaded;
        historicalValues = loaded.historical();
        return entity;
    }

    private Entity<?> overlaySource(ModelBatchScope.Snapshot snapshot, NodeData node,
                                    NodeData.LazyIdentity identity, Entity<?> durable, ModelReadBoundary readBoundary) {
        Entity<?> overlay = identity.exact() ? snapshot.overlayExactIdentity(node.id, node.type()) : null;
        Entity<?> entity = identity.exact() ? (overlay == null ? durable : overlay)
                : snapshot.overlay(node.id, node.type(), durable);
        if (!identity.exact() && entity.isEmpty() && !node.id.equals(identity.requestedId().toString())) {
            Entity<?> alias = snapshot.overlay(identity.requestedId().toString(), node.type(), durable);
            if (alias.isPresent() && Graphs.allowsAliasFallback(
                    repository, identity.requestedId().toString(), node.type(), readBoundary)) {
                entity = alias;
            }
        }
        return knownModels.getOrDefault(entity.id().toString(), entity);
    }

    boolean metadataNavigation() {
        return !complete && repository instanceof ModelGraphResolver;
    }

    Navigation navigation() {
        Navigation result = navigation;
        if (result == null) {
            synchronized (this) {
                result = navigation;
                if (result == null) {
                    navigation = result = new Navigation((ModelGraphResolver) repository);
                }
            }
        }
        return result;
    }

    void prepareChildren(List<Node> nodes) {
        if (metadataNavigation()) {
            navigation().prepare(nodes.stream().map(node -> node.data().id()).toList(),
                                 ModelRelationshipRead.Direction.CHILDREN);
        }
    }

    void prepareParents(List<Node> nodes) {
        if (metadataNavigation()) {
            navigation().prepare(nodes.stream().map(node -> node.data().id()).toList(),
                                 ModelRelationshipRead.Direction.PARENTS);
        }
    }

    void registerKnownType(String name, Class<?> type) {
        Navigation current = navigation;
        if (current != null) {
            current.registerKnownType(name, type);
        }
    }

    List<Node> metadataChildren(Node node) {
        return metadataNavigation() ? navigation().children(node) : node.children();
    }

    /** Metadata caches belong to this immutable graph boundary, not to the application-wide Model cache. */
    final class Navigation {
        private static final int MAX_REQUEST_SIZE = 128;
        private final ModelGraphResolver resolver;
        private final ModelBatchScope.Snapshot stagedSnapshot;
        private boolean historicalValues;
        private final Map<String, Entity<?>> staged;
        private volatile ModelReadBoundary boundary;
        /** Whether this message batch changed the root after it was read, so its current state is of no use. */
        private final boolean replacedInBatch;
        private final Map<String, ModelGraphResolver.ModelNode> models = new LinkedHashMap<>();
        private final Map<String, NodeData> data = new LinkedHashMap<>();
        private final Map<String, List<ModelGraphEdge>> childEdges = new LinkedHashMap<>();
        private final Map<String, List<ModelGraphEdge>> parentEdges = new LinkedHashMap<>();
        private final Map<String, Set<String>> absentParents = new LinkedHashMap<>();
        private final Map<Node, List<Node>> children = new IdentityHashMap<>();

        private Navigation(ModelGraphResolver resolver) {
            this.resolver = resolver;
            this.boundary = GraphState.this.boundary();
            this.historicalValues = GraphState.this.historicalValues;
            ModelBatchScope.Snapshot snapshot = initialSnapshot == null ? resolver.graphStagedValues(boundary) : initialSnapshot;
            this.replacedInBatch = loadedCurrent && stateIndex >= 0L && snapshot.values().containsKey(root.data().id());
            if (replacedInBatch) { snapshot = ModelBatchScope.Snapshot.EMPTY; }
            this.stagedSnapshot = snapshot;
            LinkedHashMap<String, Entity<?>> overlay = new LinkedHashMap<>(stagedSnapshot.values());
            overlay.putAll(knownModels);
            this.staged = Map.copyOf(overlay);
            byId.forEach((id, nodes) -> data.put(id, nodes.getFirst().data()));
            if (repository instanceof ModelTypeResolver types) {
                data.values().stream().map(NodeData::type).filter(Objects::nonNull).distinct().forEach(types::modelName);
            }
            if (identityRead != null) {
                rememberSourceIdentity(root.data(), identityRead);
            }
        }

        private void rememberSourceIdentity(NodeData node, ModelGraphResolver.Identity identity) {
            data.put(identity.modelId(), node);
        }

        synchronized void prepare(List<String> ids, ModelRelationshipRead.Direction direction) {
            Map<String, List<ModelGraphEdge>> index = direction == ModelRelationshipRead.Direction.CHILDREN
                    ? childEdges : parentEdges;
            List<String> missing = ids.stream().distinct().filter(id -> !index.containsKey(id)).toList();
            for (int offset = 0; offset < missing.size(); offset += MAX_REQUEST_SIZE) {
                List<String> batch = missing.subList(offset, Math.min(offset + MAX_REQUEST_SIZE, missing.size()));
                ModelGraphResolver.Relations relations = stagedSnapshot.read(() ->
                        loadedCurrent && boundary.stateIndex() == null ? relationsOfLoaded(batch, direction)
                        : resolver.loadGraphRelations(batch, direction, boundary, staged, historicalValues),
                        ModelGraphResolver.Relations::changed);
                if (boundary.stateIndex() != null && !boundary.stateIndex().equals(relations.boundary().stateIndex())) {
                    throw new IllegalStateException("Graph metadata changed its pinned boundary");
                }
                boundary = relations.boundary();
                historicalValues = relations.historical();
                relations.models().forEach((id, model) -> {
                    NodeData existing = data.get(id);
                    if (existing != null && !(existing.resolution instanceof NodeData.Metadata)) {
                        boolean compatible = model.knownType() == null
                                ? existing.modelName().equals(model.modelName())
                                : existing.type().isAssignableFrom(model.knownType());
                        if (!compatible) {
                            throw new IllegalStateException("Graph Model '%s' has stored logical type '%s', not %s"
                                                                    .formatted(id, model.modelName(), existing.type().getName()));
                        }
                        if (model.knownType() != null) {
                            existing.type = model.knownType();
                        }
                    }
                    models.putIfAbsent(id, model);
                    data.computeIfAbsent(id, ignored -> {
                        NodeData value = NodeData.metadata(model);
                        value.bind(nodeResolver);
                        return value;
                    });
                });
                Set<String> newlyLoaded = new HashSet<>(relations.completeCollections());
                newlyLoaded.removeAll(index.keySet());
                newlyLoaded.forEach(id -> index.put(id, new ArrayList<>()));
                relations.absentParents().forEach(edge -> absentParents.computeIfAbsent(
                        edge.getChildId(), ignored -> new LinkedHashSet<>()).add(edge.getParentId()));
                for (ModelGraphEdge edge : relations.edges()) {
                    String id = direction == ModelRelationshipRead.Direction.CHILDREN ? edge.getParentId() : edge.getChildId();
                    if (newlyLoaded.contains(id)) {
                        index.get(id).add(edge);
                    }
                }
            }
        }

        /** Reads the first relationships of a value that was read before: from the last state that has this value. */
        private ModelGraphResolver.Relations relationsOfLoaded(List<String> ids, ModelRelationshipRead.Direction direction) {
            ModelGraphResolver.Relations relations = replacedInBatch ? null
                    : resolver.loadGraphRelations(ids, direction, boundary, staged, historicalValues);
            if (relations != null && !replacedSinceLoaded(relations)) { return relations; }
            long known = relations == null ? stateIndex : lastStateOfRoot(relations);
            if (ownStateWhenLoaded > known) {
                boundary = ModelReadBoundary.at(ownStateWhenLoaded);
                relations = resolver.loadGraphRelations(ids, direction, boundary, staged, historicalValues);
                if (!replacedSinceLoaded(relations)) { return relations; }
            }
            boundary = ModelReadBoundary.at(known);
            relations = resolver.loadGraphRelations(ids, direction, boundary, staged, historicalValues);
            // A missing Model can have changed several times since it was created.
            while (stateIndex < 0L && replacedSinceLoaded(relations)) {
                boundary = ModelReadBoundary.at(lastStateOfRoot(relations));
                relations = resolver.loadGraphRelations(ids, direction, boundary, staged, historicalValues);
            }
            return relations;
        }

        /** The head of the root in the first relationships that are read; empty if there is no such Model. */
        private Optional<ModelHeadState> rootHead(ModelGraphResolver.Relations relations) {
            return Optional.ofNullable(relations.models().get(root.data().id()))
                    .map(model -> model.entity() instanceof ModelGraphResolver.HeadValue value ? value.head() : null)
                    .filter(head -> !head.isDeleted());
        }

        private boolean replacedSinceLoaded(ModelGraphResolver.Relations relations) {
            Entity<?> value = root.data().entity();
            if (staged.containsKey(root.data().id()) || !(value instanceof ModelRoot<?> loaded)) {
                return false;
            }
            Optional<ModelHeadState> head = rootHead(relations);
            return loaded.isEmpty() ? head.isPresent() : loaded.stateIndex() >= 0L
                    && head.filter(current -> current.getStateIndex() == loaded.stateIndex()).isEmpty();
        }

        private long lastStateOfRoot(ModelGraphResolver.Relations relations) {
            // Only of a missing document it is not known when it was read. It was missing until it was created.
            return stateIndex >= 0L ? stateIndex : rootHead(relations).orElseThrow().getStateIndex() - 1L;
        }

        List<Node> children(Node parent) {
            String parentId = parent.data().id();
            Set<String> ancestors = new HashSet<>();
            for (Node ancestor = parent; ancestor != null; ancestor = ancestor.parent()) {
                ancestors.add(ancestor.data().id());
            }
            synchronized (this) {
                prepare(List.of(parentId), ModelRelationshipRead.Direction.CHILDREN);
                return children.computeIfAbsent(parent, ignored -> childEdges.get(parentId).stream().map(edge -> {
                    if (ancestors.contains(edge.getChildId())) {
                        throw new IllegalStateException("Graph contains a cycle through " + edge.getChildId());
                    }
                    NodeData childData = Objects.requireNonNull(data.get(edge.getChildId()), "Graph child metadata");
                    Node child = new Node(childData, parent, edge.getPath(), false);
                    child.freeze();
                    return child;
                }).toList());
            }
        }

        List<Graph<?>> parents(Node child, ViewContext context) {
            String childId = child.data().id();
            synchronized (this) {
                prepare(List.of(childId), ModelRelationshipRead.Direction.PARENTS);
                return parentEdges.get(childId).stream().<Graph<?>>map(edge -> {
                    NodeData parentData = Objects.requireNonNull(data.get(edge.getParentId()), "Graph parent metadata");
                    Node parent = new Node(parentData, null, null, true);
                    parent.freeze();
                    return (Graph<?>) context.view(parent);
                }).toList();
            }
        }

        synchronized boolean knowsParents(String id) { return parentEdges.containsKey(id); }

        synchronized ModelGraphResolver.ModelNode model(String id) {
            return models.get(id);
        }

        synchronized Entity<?> sourceValue(NodeData node) {
            NodeData.LazyIdentity identity = (NodeData.LazyIdentity) node.resolution;
            ModelGraphResolver.Value loaded = identity.resolution().loadValue(resolver,
                    identity.exact() ? node.id : identity.requestedId(), node.type(), boundary);
            if (boundary.stateIndex() != null && !boundary.stateIndex().equals(loaded.boundary().stateIndex())) {
                throw new IllegalStateException("Graph source value changed its pinned boundary");
            }
            boundary = loaded.boundary();
            historicalValues = loaded.historical();
            return overlaySource(stagedSnapshot, node, identity, loaded.entity(), loaded.boundary());
        }

        void loadValues(List<NodeData> nodes) {
            LinkedHashMap<String, Class<?>> types = new LinkedHashMap<>();
            nodes.forEach(node -> types.put(node.id(), node.type()));
            Map<String, Entity<?>> loaded = resolver.loadGraphValues(types, boundary, staged, historicalValues);
            nodes.forEach(node -> {
                synchronized (node) {
                    if (!node.entityResolved) {
                        node.entity = Objects.requireNonNull(loaded.get(node.id()), "Loaded Graph value");
                        node.entityResolved = true;
                    }
                }
            });
        }

        synchronized void registerKnownType(String name, Class<?> type) {
            data.values().stream().filter(node -> node.type() == null && name.equals(node.modelName()))
                    .forEach(node -> node.type = type);
        }
    }

    Node rootNode() {
        return root;
    }

    Identity identity() {
        return identity;
    }

    boolean isApplyResult() {
        return applyResult;
    }

    Map<String, GraphMutation> stagedChanges() {
        return stagedChanges;
    }

    List<String> declaredPaths(Class<?> type) {
        return declaredPaths.getOrDefault(type, List.of());
    }

    record Identity(Object requestedId, String repositoryId, boolean exact, Class<?> type, boolean detachedLookup) {
    }

    static final class Node {
        private final NodeData data;
        private final Node parent;
        private final String path;
        private final boolean detached;
        private List<Node> children = new ArrayList<>();

        private Node(NodeData data, Node parent, String path, boolean detached) {
            this.data = data;
            this.parent = parent;
            this.path = path;
            this.detached = detached;
        }

        private void add(Node child) {
            children.add(child);
        }

        private void freeze() {
            children = List.copyOf(children);
        }

        NodeData data() {
            return data;
        }

        Node parent() {
            return parent;
        }

        String path() {
            return path;
        }

        boolean detached() {
            return detached;
        }

        List<Node> children() {
            return children;
        }
    }

    static final class NodeData {
        private final String id;
        private volatile Class<?> type;
        private final Resolution resolution;
        private final boolean resolveId;
        private NodeResolver resolver;
        volatile boolean entityResolved;
        private Entity<?> entity;
        private volatile boolean valueResolved;
        private Object value;
        private volatile Graph<?> durable;
        private Long previousStateIndex;

        private NodeData(
                String id, Class<?> type, Resolution resolution, boolean resolveId) {
            this.id = id;
            this.type = type;
            this.resolution = resolution;
            this.resolveId = resolveId;
        }

        static NodeData entity(Entity<?> entity) {
            NodeData result = new NodeData(
                    entity.id().toString(), entity.type(), new Loaded(entity), false);
            result.entity = entity;
            result.entityResolved = true;
            return result;
        }

        static NodeData identity(
                String id, Class<?> type, Object requestedId, ModelIdResolution resolution, boolean resolveId) {
            return new NodeData(id, type, new LazyIdentity(requestedId, resolution), resolveId);
        }

        static NodeData materialized(
                String id, Class<?> type, Supplier<?> value, Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines) {
            return new NodeData(id, type, new Materialized(value, deadlines), false);
        }

        /** Whether the value comes from a stored projection of the Graph, as in a search result. */
        boolean materialized() { return resolution instanceof Materialized; }

        Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> materializedDeadlines() {
            return resolution instanceof Materialized materialized ? materialized.deadlines() : null;
        }

        static NodeData external(Graph<?> graph) {
            return new NodeData(graph.id().toString(), graph.type(), new External(graph), false);
        }

        static NodeData metadata(ModelGraphResolver.ModelNode node) {
            return new NodeData(node.id(), node.knownType(), new Metadata(node), false);
        }

        String modelName() {
            if (resolution instanceof Metadata metadata) {
                return metadata.node().modelName();
            }
            return resolver.repository instanceof ModelTypeResolver types ? types.modelName(type) : ModelNames.name(type);
        }

        IllegalStateException unknownType() {
            return new IllegalStateException(
                    "Graph Model '%s' of logical type '%s' is unknown in this application; register its shared Model "
                    .formatted(id, modelName()) + "contract to access its type, value, history or updates");
        }

        void bind(NodeResolver resolver) {
            if (this.resolver != null && this.resolver != resolver) {
                throw new IllegalStateException("Graph node belongs to multiple states");
            }
            this.resolver = resolver;
        }

        String id() {
            return id(false);
        }

        String id(boolean metadataOnly) {
            if (resolveId && !entityResolved) {
                synchronized (this) {
                    if (!entityResolved) {
                        if (resolver.state.metadataNavigation()) {
                            ModelGraphResolver.Identity identity = resolver.state.sourceIdentity(this);
                            if (identity != null) {
                                return identity.modelId();
                            }
                        }
                        if (metadataOnly) {
                            throw new UnsupportedOperationException(
                                    "Graph.current() requires metadata-only source identity resolution");
                        }
                        entity();
                    }
                }
            }
            Entity<?> resolved = entityResolved ? entity : null;
            return resolved != null && resolved.id() != null ? resolved.id().toString() : id;
        }

        String indexId() {
            return id;
        }

        Class<?> type() {
            return type;
        }

        Entity<?> entity() {
            return resolver.entity(this);
        }

        Entity<?> entity(Node placement) {
            return resolver.entity(this, placement);
        }

        /** Returns the value if this node already holds it, without reading it. */
        synchronized Entity<?> resolvedEntity() {
            return entityResolved ? entity : null;
        }

        /** Returns optional pinned head evidence without adding metadata-only state to ordinary value nodes. */
        synchronized ModelGraphResolver.HeadValue headValue() {
            if (type == null || entityResolved || hasDurableProjection()) {
                return null;
            }
            Supplier<Entity<?>> supplier = resolution instanceof Metadata metadata ? metadata.node().entity() : null;
            if (supplier == null && this == resolver.state.root.data() && resolver.state.identityRead != null) {
                supplier = resolver.state.identityRead.entity();
            }
            if (supplier == null && resolver.state.metadataNavigation()) {
                ModelGraphResolver.ModelNode metadata = resolver.state.navigation == null ? null
                        : resolver.state.navigation.model(id());
                if (metadata != null) {
                    supplier = metadata.entity();
                } else {
                    ModelGraphResolver.Identity identity = resolver.state.sourceIdentity(this);
                    supplier = identity == null ? null : identity.entity();
                }
            }
            return supplier instanceof ModelGraphResolver.HeadValue value ? value : null;
        }

        Object value() {
            return resolver.value(this, null);
        }

        Object value(Node placement) {
            return resolver.value(this, placement);
        }

        Graph<?> durable() {
            return resolver.durable(this);
        }

        boolean hasDurableProjection() {
            return resolution instanceof Materialized || resolution instanceof External;
        }

        Long previousStateIndex() {
            return previousStateIndex;
        }

        private interface Resolution {
        }

        private record Loaded(Entity<?> entity) implements Resolution {
        }

        private record LazyIdentity(Object requestedId, ModelIdResolution resolution) implements Resolution {
            boolean exact() { return resolution.exact(); }
        }

        private record Materialized(Supplier<?> value, Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines) implements Resolution {
        }

        private record External(Graph<?> graph) implements Resolution {
        }

        private record Metadata(ModelGraphResolver.ModelNode node) implements Resolution {
        }
    }

    /** One lazy resolution lifecycle shared by every typed node view on this state. */
    private static final class NodeResolver {
        private final ModelRepository repository;
        private final long stateIndex;
        private final GraphState state;

        private NodeResolver(GraphState state) {
            this.state = state;
            this.repository = state.repository;
            this.stateIndex = state.stateIndex;
        }

        private Entity<?> entity(NodeData node) {
            return entity(node, null);
        }

        private Entity<?> entity(NodeData node, Node placement) {
            if (node.type == null) {
                throw node.unknownType();
            }
            if (node.resolution instanceof NodeData.Materialized
                || node.resolution instanceof NodeData.External) {
                return null;
            }
            if (!node.entityResolved) {
                synchronized (node) {
                    if (!node.entityResolved) {
                        if (node.resolution instanceof NodeData.Metadata metadata) {
                            node.entity = Objects.requireNonNull(resolve(metadata.node().entity(), placement), "Resolved graph entity");
                        } else if (node == state.root.data() && (state.identityRead != null
                                || state.exactBoundary && !state.historicalValues
                                   && node.resolution instanceof NodeData.LazyIdentity identity && identity.exact())) {
                            node.entity = state.sourceValue(node);
                        } else if (state.navigation != null && state.navigation.boundary.stateIndex() != null) {
                            ModelGraphResolver.ModelNode metadata = state.navigation.model(node.id);
                            node.entity = metadata != null ? resolve(metadata.entity(), placement)
                                    : Graphs.adapt(repository.loadGraph(node.id, node.type, state.navigation.boundary,
                                                                     new Graph.Options(0, 1))).node().data().entity();
                        } else {
                            NodeData.LazyIdentity identity = (NodeData.LazyIdentity) node.resolution;
                            node.entity = state.metadataNavigation() ? state.sourceValue(node) : Objects.requireNonNull(
                                identity.resolution() == ModelIdResolution.FUNCTIONAL
                                        ? repository.load(identity.requestedId(), node.type)
                                        : repository.load(identity.exact() ? node.id : identity.requestedId().toString(), node.type),
                                "Resolved graph entity");
                        }
                        node.entityResolved = true;
                    }
                }
            }
            return node.entity;
        }

        private Entity<?> resolve(Supplier<Entity<?>> supplier, Node placement) {
            return supplier instanceof ModelGraphResolver.HeadValue value && placement != null
                    && placement.parent() != null
                    ? value.get(placement.parent().data().id(), placement.path()) : supplier.get();
        }

        private Object value(NodeData node, Node placement) {
            Entity<?> entity = entity(node, placement);
            if (entity != null) {
                return entity.get();
            }
            if (!node.valueResolved) {
                synchronized (node) {
                    if (!node.valueResolved) {
                        node.value = node.resolution instanceof NodeData.External external
                                ? external.graph().get()
                                : ((NodeData.Materialized) node.resolution).value().get();
                        node.valueResolved = true;
                    }
                }
            }
            return node.value;
        }

        private Graph<?> durable(NodeData node) {
            Graph<?> result = node.durable;
            if (result == null) {
                if (node.resolution instanceof NodeData.Loaded
                    || node.resolution instanceof NodeData.LazyIdentity
                    || repository == null && !(node.resolution instanceof NodeData.External)) {
                    throw new IllegalStateException("Graph history and updates require a model repository");
                }
                synchronized (node) {
                    result = node.durable;
                    if (result == null) {
                        if (node.resolution instanceof NodeData.External external) {
                            result = external.graph();
                        } else {
                            result = stateIndex >= 0L
                                    ? repository.loadGraphAt(
                                            node.id, node.type, stateIndex, Graph.Options.DEFAULT)
                                    : repository.loadGraph(
                                            node.id, node.type, Graph.Options.DEFAULT);
                        }
                        node.durable = result;
                    }
                }
            }
            return result;
        }
    }

    @Builder(toBuilder = true, access = AccessLevel.PRIVATE)
    static final class ViewContext {
        private static final Function<String, String> IDENTITY_PATH = Function.identity();
        private final GraphState state;
        private final BiFunction<Node, ViewContext, Object> value;
        private final Function<String, String> path;
        private final List<?> values;
        private final ViewContext contextFallback;
        private final Set<Node> retained;
        private final PathSelection selection;
        private final boolean hideEmpty;
        // A complete-change boundary can explicitly have no previous graph (creation).
        private final boolean previousSpecified;
        private final Graph<?> previousRoot;
        private final BiFunction<Graph<?>, CommitAttempt.GraphReadContext, Graph<?>> decorator;
        private final boolean mappedValues;
        private final boolean documentFallback;
        /** Whether this shows an earlier state on request. A change of it is not stored by itself. */
        private final boolean past;
        private final CommitAttempt.GraphReadProof readProof;
        private final CommitAttempt.GraphReadContext readContext;
        private final Map<Node, GraphView<?>> views = new IdentityHashMap<>();

        static ViewContext canonical(GraphState state) {
            return builder().state(state).value((node, options) -> options.readValue(node)).path(IDENTITY_PATH)
                    .values(List.of()).decorator((graph, reads) -> graph)
                    .documentFallback(
                            state.repository instanceof ModelGraphResolver resolver && resolver.documentFallbackEnabled()
                            && !Entity.isLoading() && CommitAttempt.currentReadContext(state.repository) == null)
                    .build();
        }

        ViewContext withDocumentFallback(boolean enabled) {
            return enabled == documentFallback ? this : toBuilder().documentFallback(enabled).build();
        }

        boolean documentFallbackEnabled() { return documentFallback; }

        ViewContext asPast() {
            return past ? this : toBuilder().past(true)
                    .decorator((graph, reads) -> Graphs.past(Graphs.cast(decorator.apply(graph, reads)))).build();
        }

        boolean past() { return past; }

        boolean mayFallback(Node node) {
            return documentFallback && state.historicalValues && Graphs.documentOnly(node.data().type())
                   && !Entity.isLoading() && CommitAttempt.currentReadContext(state.repository) == null;
        }

        Object readValue(Node node) {
            if (documentFallback && node == state.root && node.data().resolution instanceof NodeData.LazyIdentity
                && state.metadataNavigation() && Graphs.documentOnly(node.data().type())) {
                DeserializingMessage message = DeserializingMessage.getCurrent();
                if (state.historicalValues || message != null
                    && (message.getMessageType() == MessageType.EVENT || message.getMessageType() == MessageType.NOTIFICATION)
                    && ModelEventMetadata.readBoundary(message.getMetadata(), message.getMessageType(), message.getIndex()) != null) {
                    // Historical value-first reads retain their handler boundary even when the document is gone.
                    // Ordinary current reads keep their existing coherent retry path; loaded roots need no discovery.
                    state.sourceIdentity(node.data());
                }
            }
            try {
                return node.data().value(node);
            } catch (RuntimeException failure) {
                if (!documentFallback || !state.historicalValues || node.data().type() == null || Entity.isLoading()
                    || CommitAttempt.currentReadContext(state.repository) != null
                    || !(state.repository instanceof ModelGraphResolver resolver)) {
                    throw failure;
                }
                return resolver.historicalDocumentFallback(node.data().id(), node.data().type(), state.boundary(), failure);
            }
        }

        CommitAttempt.GraphReadProof readProof() {
            return readProof;
        }

        CommitAttempt.GraphReadContext readContext() {
            return readContext;
        }

        ViewContext withReadContext(CommitAttempt.GraphReadContext reads) {
            if (reads == readContext) {
                return this;
            }
            return toBuilder().readContext(reads).decorator((graph, actualReads) -> Graphs.withReadContext(
                    Graphs.cast(decorator.apply(graph, actualReads)), actualReads)).build();
        }

        ViewContext withReadProof(CommitAttempt.GraphReadProof proof) {
            return toBuilder().readProof(CommitAttempt.mergeGraphReads(readProof, proof))
                    .decorator((graph, reads) -> Graphs.withReadProof(Graphs.cast(decorator.apply(graph, reads)), proof))
                    .build();
        }

        boolean mappedValues() {
            return mappedValues;
        }

        String readPath(String requested) {
            // A view may merge/remap persisted paths. All paths is a safe bounded dependency when inversion is unknown.
            return pathRemapped() ? null : requested;
        }

        private boolean pathRemapped() {
            return path != IDENTITY_PATH;
        }

        synchronized <T> GraphView<T> view(Node node) {
            @SuppressWarnings("unchecked") GraphView<T> result = (GraphView<T>) views.computeIfAbsent(
                    node, ignored -> new GraphView<>(state, node, this));
            return result;
        }

        Object value(Node node) {
            return value.apply(node, this);
        }

        String path(Node node) {
            return path.apply(node.path());
        }

        boolean visible(Node node) {
            return retained == null || retained.contains(node);
        }

        List<Node> children(Node node) {
            return filterChildren(node.children());
        }

        List<Node> metadataChildren(Node node) {
            if (!mayReadChildren(node)) {
                return List.of();
            }
            if (selection == null && retained == null && !state.complete) {
                return state.metadataChildren(node);
            }
            return filterChildren(state.metadataChildren(node));
        }

        boolean mayReadChildren(Node node) {
            return selection == null || selection.ancestors.containsKey(node) || !selection.paths(node).isEmpty();
        }

        private List<Node> filterChildren(List<Node> children) {
            if (selection == null) {
                return children.stream().filter(this::visible).toList();
            }
            return children.stream().filter(this::visible)
                    .filter(selection::includes).toList();
        }

        List<String> childPaths(Node node) {
            LinkedHashSet<String> result = new LinkedHashSet<>();
            if (node.data().type() != null) {
                state.declaredPaths(node.data().type()).stream()
                        .filter(raw -> selection == null || selection.includesPath(node, raw))
                        .map(path).forEach(result::add);
            }
            metadataChildren(node).stream().map(this::path).filter(value -> value != null && !value.isBlank()).forEach(result::add);
            return List.copyOf(result);
        }

        <C> Optional<C> context(Class<C> type) {
            List<C> matches = values.stream().filter(Objects::nonNull).filter(type::isInstance).map(type::cast).toList();
            if (matches.size() > 1) {
                throw new IllegalStateException(
                        "Graph context contains multiple values assignable to %s".formatted(type.getName()));
            }
            return matches.stream().findFirst().or(() -> contextFallback == null
                    ? Optional.empty() : contextFallback.context(type));
        }

        Graph<?> decorate(Graph<?> graph) {
            return Graphs.withDocumentFallback(Graphs.cast(decorator.apply(graph, readContext)), documentFallback);
        }

        Graph<?> decorateExpanded(Graph<?> graph, Node node) {
            Graph<?> result = decorate(graph);
            // Keep the source boundary, but defer locating a descendant's previous placement until previous() is read.
            return previousSpecified(node) ? Graphs.withPrevious(Graphs.cast(result), Graphs.cast(previousRoot)) : result;
        }

        Graph<?> decorateHistorical(Graph<?> graph) {
            return Graphs.past(Graphs.withDocumentFallback(Graphs.cast(decorator.apply(graph, null)), documentFallback));
        }

        ViewContext mapValues(Function<? super Graph<?>, ?> mapper) {
            return toBuilder().mappedValues(true)
                    .value((node, options) -> mapper.apply(withReadContext(options.readContext)
                            .withDocumentFallback(options.documentFallback).view(node)))
                    .decorator((graph, reads) -> Graphs.mapValues(Graphs.cast(decorator.apply(graph, reads)), mapper))
                    .build();
        }

        ViewContext remapPaths(UnaryOperator<String> mapper, Map<String, String> overrides) {
            return toBuilder().path(raw -> mapper.apply(path.apply(raw)))
                    .decorator((graph, reads) -> Graphs.remapPaths(Graphs.cast(decorator.apply(graph, reads)), overrides))
                    .build();
        }

        ViewContext withContext(Collection<?> added) {
            List<?> stable = List.copyOf(added);
            return toBuilder().values(stable).contextFallback(this)
                    .decorator((graph, reads) -> Graphs.withContext(Graphs.cast(decorator.apply(graph, reads)), stable))
                    .build();
        }

        ViewContext retain(Set<Node> retained, Predicate<? super Graph<?>> predicate, CommitAttempt.GraphReadProof proof) {
            return toBuilder().retained(retained).hideEmpty(true)
                    .value((node, reads) -> retained.contains(node) ? value.apply(node, reads) : null)
                    .readProof(CommitAttempt.mergeGraphReads(readProof, proof))
                    .decorator((graph, reads) -> Graphs.filterBranches(
                            Graphs.cast(decorator.apply(graph, reads)), predicate)).build();
        }

        ViewContext select(Node root, Set<String> selected) {
            return toBuilder().selection(new PathSelection(root, selected, path, selection))
                    .decorator((graph, reads) -> Graphs.selectPaths(Graphs.cast(decorator.apply(graph, reads)), selected))
                    .build();
        }

        /** Placement-local selection, computed without loading relationships or values. */
        private static final class PathSelection {
            private final Map<Node, Set<String>> paths = new IdentityHashMap<>();
            private final Map<Node, Node> ancestors;
            private final Function<String, String> path;
            private final PathSelection previous;

            private PathSelection(Node root, Set<String> selected, Function<String, String> path, PathSelection previous) {
                paths.put(root, selected);
                this.path = path;
                this.previous = previous;
                ancestors = root.parent() == null ? Map.of() : new IdentityHashMap<>();
                for (Node child = root; child.parent() != null; child = child.parent()) {
                    ancestors.put(child.parent(), child);
                    String childPath = path.apply(child.path());
                    paths.put(child.parent(), childPath == null ? Set.of() : Set.of(childPath));
                }
            }

            synchronized Set<String> paths(Node node) {
                Set<String> result = paths.get(node);
                if (result == null) {
                    result = node.parent() == null ? Set.of() : below(paths(node.parent()), path.apply(node.path()));
                    paths.put(node, result);
                }
                return result;
            }

            boolean includes(Node node) {
                Node ancestorChild = ancestors.get(node.parent());
                return (ancestorChild != null ? ancestorChild == node
                        : node.parent() != null && includesPath(node.parent(), node.path()))
                        && (previous == null || previous.includes(node));
            }

            boolean includesPath(Node parent, String rawPath) {
                return ViewContext.includes(paths(parent), path.apply(rawPath))
                        && (previous == null || previous.includesPath(parent, rawPath));
            }
        }

        ViewContext withPrevious(Graph<?> previous) {
            return toBuilder().previousSpecified(true).previousRoot(previous)
                    .decorator(past ? (graph, reads) -> Graphs.past(graph) : (graph, reads) -> graph).build();
        }

        boolean previousSpecified(Node node) {
            if (!previousSpecified) {
                return false;
            }
            // Placements reached through an external ancestor retain their own model history.
            while (node.parent() != null) {
                node = node.parent();
            }
            return node == state.root;
        }

        Graph<?> previous(Node node) {
            if (previousRoot == null) {
                return null;
            }
            return Objects.equals(node.data().id(), Objects.toString(previousRoot.id(), null)) ? previousRoot
                    : Graphs.lookupStream(previousRoot)
                            .filter(candidate -> Objects.equals(node.data().id(), Objects.toString(candidate.id(), null)))
                            .findFirst().orElse(null);
        }

        boolean selected() {
            return selection != null;
        }

        boolean hideEmpty() {
            return hideEmpty;
        }

        private static boolean includes(Set<String> selected, String path) {
            if (path == null) {
                return false;
            }
            String prefix = path + "/";
            return selected.stream().anyMatch(candidate -> candidate.equals(path) || candidate.startsWith(prefix));
        }

        private static Set<String> below(Set<String> selected, String path) {
            LinkedHashSet<String> result = new LinkedHashSet<>();
            String prefix = path + "/";
            selected.stream().filter(candidate -> candidate.startsWith(prefix))
                    .map(candidate -> candidate.substring(prefix.length())).forEach(result::add);
            return Set.copyOf(result);
        }
    }
}

/** The only concrete Graph implementation: a typed placement plus immutable view options on one state. */
final class GraphView<T> implements Graph<T> {
    private final GraphState state;
    private final GraphState.Node node;
    private final GraphState.ViewContext context;
    private volatile List<Graph<?>> directParents;
    private CommitAttempt.GraphReadProof valueReadProof;
    private volatile boolean valueResolved;
    private boolean previousResolved;
    private Graph<T> previousView;
    private T value;

    GraphView(GraphState state, GraphState.Node node, GraphState.ViewContext context) {
        this.state = state;
        this.node = node;
        this.context = context;
    }

    GraphState state() {
        return state;
    }

    GraphState.Node node() {
        return node;
    }

    GraphState.ViewContext context() {
        return context;
    }

    Graph<?> expanded() {
        Graph<?> result = context.decorateExpanded(state.expand(node), node);
        return Graphs.withReadProof(result, CommitAttempt.aliasReadProof(this));
    }

    @Override
    public boolean isStrict() {
        return !context.documentFallbackEnabled();
    }

    @Override
    @SuppressWarnings("unchecked")
    public T get() {
        if (context.documentFallbackEnabled()
            && (Entity.isLoading() || CommitAttempt.currentReadContext(state.repository()) != null)) {
            // An escaped view may already cache a current fallback. Re-enter the strict view during a mutation.
            return context.withDocumentFallback(false).<T>view(node).get();
        }
        if (node.data().type() == null) {
            throw node.data().unknownType();
        }
        if (!valueResolved) {
            synchronized (this) {
                if (!valueResolved) {
                    value = (T) (context.mappedValues()
                            ? CommitAttempt.captureGraphReads(this, () -> context.value(node), proof -> valueReadProof = proof)
                            : context.value(node));
                    valueResolved = true;
                }
            }
        }
        CommitAttempt.graphValueRead(this);
        CommitAttempt.replayGraphReads(this, valueReadProof);
        return value;
    }

    @Override
    public Object id() {
        Object id = node.data().id();
        CommitAttempt.graphAliasRead(this);
        return id;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Class<T> type() {
        if (node.data().type() == null) {
            throw node.data().unknownType();
        }
        CommitAttempt.graphValueRead(this);
        return (Class<T>) node.data().type();
    }

    @Override
    public String modelName() {
        CommitAttempt.graphAliasRead(this);
        return node.data().modelName();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<Class<T>> knownType() {
        CommitAttempt.graphAliasRead(this);
        return Optional.ofNullable((Class<T>) node.data().type());
    }

    @Override
    public Collection<?> aliases() {
        Entity<?> entity = node.data().entity(node);
        Object value = node.data().value(node);
        CommitAttempt.graphValueRead(this);
        return entity != null ? entity.aliases()
                : value == null ? List.of() : EntityMetadata.of(type()).aliases(value);
    }

    boolean aliasesKnownAbsent() {
        // Custom resolvers and supplied Entity wrappers may expose aliases without declaring @Alias properties.
        return state.metadataNavigation() && state.repository().getClass() == DefaultModelRepository.class
                && !node.data().entityResolved && !node.data().hasDurableProjection()
                && node.data().type() != null && !EntityMetadata.of(node.data().type()).hasAliases();
    }

    @Override
    public <C> Optional<C> context(Class<C> contextType) {
        return context.context(Objects.requireNonNull(contextType, "contextType"));
    }

    @Override
    public String relationshipPath() {
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.PARENTS, null);
        return context.path(node);
    }

    @Override
    public long stateIndex() {
        ApplyReads.noteRevision();
        return state.resolvedStateIndex();
    }

    @Override
    public long revisionStateIndex() {
        ApplyReads.noteRevision();
        CommitAttempt.graphValueRead(this);
        ModelGraphResolver.HeadValue revision = node.data().headValue();
        if (revision != null) {
            ModelHeadState head = revision.head();
            return head == null ? -1L : head.getStateIndex();
        }
        Entity<?> entity = node.data().entity(node);
        return entity instanceof ModelRoot<?> root ? root.stateIndex()
                : entity != null ? stateIndex() : node.data().durable().revisionStateIndex();
    }

    @Override
    public String lastEventId() {
        ApplyReads.noteOther();
        CommitAttempt.graphValueRead(this);
        Entity<?> entity = node.data().entity(node);
        return entity == null ? node.data().durable().lastEventId() : entity.lastEventId();
    }

    @Override
    public Long lastEventIndex() {
        ApplyReads.noteOther();
        CommitAttempt.graphValueRead(this);
        Entity<?> entity = node.data().entity(node);
        return entity == null ? node.data().durable().lastEventIndex() : entity.lastEventIndex();
    }

    @Override
    public long sequenceNumber() {
        ApplyReads.noteRevision();
        CommitAttempt.graphValueRead(this);
        ModelGraphResolver.HeadValue revision = node.data().headValue();
        if (revision != null) {
            ModelHeadState head = revision.head();
            return head == null ? -1L : head.getSequenceNumber();
        }
        Entity<?> entity = node.data().entity(node);
        return entity == null ? node.data().durable().sequenceNumber() : entity.sequenceNumber();
    }

    @Override
    public java.util.Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines() {
        CommitAttempt.graphValueRead(this);
        Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> materialized = node.data().materializedDeadlines();
        if (materialized != null) { return materialized; }
        Entity<?> entity = node.data().entity(node);
        return entity == null ? node.data().durable().deadlines()
                : io.fluxzero.sdk.scheduling.DeadlineMetadata.get(entity);
    }

    @Override
    public Instant timestamp() {
        ApplyReads.noteRevision();
        CommitAttempt.graphValueRead(this);
        Entity<?> entity = node.data().entity(node);
        if (entity != null && entity.isEmpty()) { ApplyReads.noteOther(); }
        return entity == null ? node.data().durable().timestamp() : entity.timestamp();
    }

    @Override
    public Graph<?> root() {
        if (node.parent() != null) {
            GraphState.Node result = node;
            while (result.parent() != null) {
                CommitAttempt.graphRelationshipRead(context.view(result),
                        ModelRelationshipRead.Direction.PARENTS, null);
                result = result.parent();
            }
            return context.view(result);
        }
        return parent().map(Graph::root).orElse(this);
    }

    @Override
    public Optional<Graph<?>> parent() {
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.PARENTS, null);
        if (node.parent() != null) {
            return Optional.of(context.view(node.parent()));
        }
        if (context.selected()) {
            return Optional.empty();
        }
        List<Graph<?>> parents = directParents();
        if (parents.size() > 1) {
            throw new IllegalStateException("Model %s has multiple parents; request a typed parent".formatted(id()));
        }
        return parents.stream().findFirst();
    }

    @Override
    public List<Graph<?>> parents() {
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.PARENTS, null);
        LinkedHashMap<String, Graph<?>> result = new LinkedHashMap<>();
        if (node.parent() != null) {
            Graph<?> placed = context.view(node.parent());
            result.put(Objects.toString(placed.id()), placed);
        }
        if (!context.selected()) {
            directParents().forEach(parent -> result.putIfAbsent(Objects.toString(parent.id()), parent));
        }
        return List.copyOf(result.values());
    }

    private List<Graph<?>> directParents() {
        List<Graph<?>> result = directParents;
        if (result == null) {
            synchronized (this) {
                result = directParents;
                if (result == null) {
                    directParents = result = state.directParents(node, context);
                }
            }
        }
        state.absentParents(node).forEach(id -> CommitAttempt.graphMissingRead(this, id));
        return result;
    }

    @Override
    public <P> Optional<Graph<P>> parent(Class<P> parentType) {
        registerRequestedType(parentType);
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.PARENTS, null);
        if (node.parent() != null) {
            Graph<?> placed = context.view(node.parent());
            if (Graphs.matchesType(placed, parentType)) {
                return Optional.of(Graphs.cast(placed));
            }
        }
        List<Graph<P>> matches = parents().stream()
                .filter(candidate -> Graphs.matchesType(candidate, parentType))
                .map(Graphs::<P>cast).toList();
        if (matches.size() > 1) {
            throw new IllegalStateException(
                    "Model %s has multiple parents assignable to %s".formatted(id(), parentType.getName()));
        }
        return matches.stream().findFirst();
    }

    @Override
    public <A> Optional<Graph<A>> ancestor(Class<A> ancestorType) {
        Objects.requireNonNull(ancestorType, "ancestorType");
        registerRequestedType(ancestorType);
        GraphState.Node placed = node;
        while (placed != null) {
            if (placed.data().type() != null && ancestorType.isAssignableFrom(placed.data().type())) {
                return Optional.of(Graphs.cast(context.view(placed)));
            }
            CommitAttempt.graphRelationshipRead(context.view(placed),
                    ModelRelationshipRead.Direction.PARENTS, null);
            placed = placed.parent();
        }
        GraphState.Identity identity = state.identity();
        if (!state.metadataNavigation() && identity != null && EntityMetadata.of(type()).isModel()
            && state.repository() instanceof ModelAncestorResolver resolver) {
            Optional<Graph<A>> resolved = resolveAncestor(resolver, identity.repositoryId(), identity.type(), ancestorType);
            if (resolved.isPresent()) {
                return resolved.map(graph -> Graphs.cast(context.decorate(graph)));
            }
            node.data().entity(node);
            String resolvedId = node.data().id();
            if (identity.detachedLookup()) {
                resolved = resolveAncestor(resolver, resolvedId, identity.type(), ancestorType);
                if (resolved.isPresent()) {
                    return resolved.map(graph -> Graphs.cast(context.decorate(graph)));
                }
            }
        }
        List<Graph<?>> level = List.of(this);
        Set<String> visited = new LinkedHashSet<>();
        while (!level.isEmpty()) {
            List<Graph<A>> matches = level.stream()
                    .filter(candidate -> Graphs.matchesType(candidate, ancestorType))
                    .map(Graphs::<A>cast).toList();
            if (matches.size() > 1) {
                throw new IllegalStateException(
                        "Model %s has multiple ancestors assignable to %s".formatted(id(), ancestorType.getName()));
            }
            if (!matches.isEmpty()) {
                return Optional.of(matches.getFirst());
            }
            List<Graph<?>> next = new ArrayList<>();
            for (Graph<?> candidate : level) {
                String key = Objects.toString(candidate.id());
                if (visited.add(key)) {
                    next.addAll(candidate.parents());
                }
            }
            level = List.copyOf(next);
        }
        return Optional.empty();
    }

    private <A> Optional<Graph<A>> resolveAncestor(
            ModelAncestorResolver resolver, String id, Class<?> type, Class<A> ancestorType) {
        if (!CommitAttempt.tracksGraph(this)) {
            return resolver.loadAncestorGraph(id, type, ancestorType, state.boundary());
        }
        boolean[] observed = {false};
        Optional<Graph<A>> result = resolver.loadAncestorGraph(id, type, ancestorType, state.boundary(), reads -> {
            CommitAttempt.graphAncestorsRead(this, reads);
            observed[0] = true;
        });
        if (!observed[0]) {
            // Preserve custom resolvers. Repositories without identity-only proof use the existing parent fallback.
            List<Graph<?>> frontier = List.of(this);
            Set<Object> visited = new HashSet<>();
            while (!frontier.isEmpty()) {
                List<Graph<?>> next = new ArrayList<>();
                for (Graph<?> candidate : frontier) {
                    if (visited.add(candidate.id())) {
                        next.addAll(candidate.parents());
                    }
                }
                frontier = next;
            }
        }
        return result;
    }

    @Override
    public List<Graph<?>> children() {
        if (state.complete() || node.data().type() != null) {
            return childrenAtPath(null);
        }
        return scopedChildren(null, null, false, true);
    }

    @Override
    public List<Graph<?>> children(String path, String modelName, boolean knownOnly) {
        return scopedChildren(path, modelName, knownOnly, false);
    }

    @Override
    public List<Graph<?>> namedChildren(String modelName, boolean knownOnly) {
        return scopedChildren(null, Objects.requireNonNull(modelName, "modelName"), knownOnly, true);
    }

    List<Graph<?>> scopedChildren(String path, String modelName, boolean knownOnly, boolean allPaths) {
        if (!state.complete() && !state.metadataNavigation()) {
            Graph<?> expanded = expanded();
            return expanded instanceof GraphView<?> view
                    ? view.scopedChildren(path, modelName, knownOnly, allPaths)
                    : expanded.children().stream()
                            .filter(child -> allPaths || Objects.equals(path, child.relationshipPath()))
                            .filter(child -> modelName == null || modelName.equals(child.modelName()))
                            .filter(child -> !knownOnly || child.knownType().isPresent()).toList();
        }
        List<GraphState.Node> children = context.metadataChildren(node);
        CommitAttempt.graphRelationshipRead(this, ModelRelationshipRead.Direction.CHILDREN,
                                            context.readPath(allPaths ? null : path == null ? "" : path));
        return children.stream().filter(child -> allPaths || Objects.equals(path, context.path(child)))
                .filter(child -> modelName == null || modelName.equals(child.data().modelName()))
                .filter(child -> !knownOnly || child.data().type() != null)
                .<Graph<?>>map(context::view)
                .filter(child -> !context.hideEmpty() || child.isPresent()).toList();
    }

    private List<Graph<?>> childrenAtPath(String path) {
        if (state.metadataNavigation() && context.selected()) {
            return scopedChildren(path, null, false, path == null);
        }
        if (!state.complete()) {
            Graph<?> expanded = expanded();
            if (expanded instanceof GraphView<?> view) {
                return view.childrenAtPath(path);
            }
            return path == null ? expanded.children() : expanded.children().stream()
                    .filter(child -> Objects.equals(path, child.relationshipPath())).toList();
        }
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.CHILDREN, context.readPath(path));
        var children = context.children(node).stream();
        if (path != null) {
            children = children.filter(child -> Objects.equals(path, context.path(child)));
        }
        var views = children.<Graph<?>>map(context::view);
        return (context.hideEmpty() ? views.filter(Graph::isPresent) : views).toList();
    }

    @Override
    public List<String> childPaths() {
        CommitAttempt.graphRelationshipRead(this,
                ModelRelationshipRead.Direction.CHILDREN, null);
        return state.complete() || state.metadataNavigation() ? context.childPaths(node) : expanded().childPaths();
    }

    @Override
    public <C> List<Graph<C>> children(Class<C> childType) {
        registerRequestedType(childType);
        LinkedHashMap<String, List<Graph<C>>> byPath = new LinkedHashMap<>();
        scopedChildren(null, null, true, true).stream()
                .filter(child -> Graphs.matchesType(child, childType)).map(Graphs::<C>cast)
                .forEach(child -> byPath.computeIfAbsent(viewPath(child),
                        ignored -> new ArrayList<>()).add(child));
        if (byPath.size() > 1) {
            throw new IllegalStateException("Model %s has %s children at multiple paths %s; request an explicit path"
                                                    .formatted(id(), childType.getName(), byPath.keySet()));
        }
        return byPath.values().stream().findFirst().map(List::copyOf).orElse(List.of());
    }

    @Override
    public <C> List<Graph<C>> children(String path, Class<C> childType) {
        registerRequestedType(childType);
        return scopedChildren(path, null, true, false).stream()
                .filter(child -> Graphs.matchesType(child, childType))
                .map(Graphs::<C>cast).toList();
    }

    private static String viewPath(Graph<?> graph) {
        return graph instanceof GraphView<?> view ? view.context.path(view.node) : graph.relationshipPath();
    }

    @Override
    public <D> List<Graph<D>> descendants(Class<D> descendantType) {
        return descendants(null, descendantType);
    }

    @Override
    public <D> List<Graph<D>> descendants(String path, Class<D> descendantType) {
        if (!state.metadataNavigation()) {
            String selectedPath = normalizePath(path);
            List<Graph<D>> result = new ArrayList<>();
            Deque<PathGraph> remaining = new ArrayDeque<>();
            children().forEach(child -> remaining.addLast(new PathGraph(child, child.relationshipPath())));
            while (!remaining.isEmpty()) {
                PathGraph candidate = remaining.removeFirst();
                if ((selectedPath == null || Objects.equals(selectedPath, candidate.path()))
                    && Graphs.matchesType(candidate.graph(), descendantType)) {
                    result.add(Graphs.cast(candidate.graph()));
                }
                if (selectedPath == null || candidate.path() != null && selectedPath.startsWith(candidate.path() + '/')) {
                    candidate.graph().children().forEach(child -> remaining.addLast(new PathGraph(
                            child, candidate.path() == null || child.relationshipPath() == null ? null
                            : candidate.path() + '/' + child.relationshipPath())));
                }
            }
            return List.copyOf(result);
        }
        registerRequestedType(descendantType);
        return Graphs.descendants(this, path,
                                  candidate -> Graphs.matchesType(candidate, descendantType))
                .stream().map(Graphs::<D>cast).toList();
    }

    void registerRequestedType(Class<?> type) {
        Objects.requireNonNull(type, "modelType");
        if (state.repository() instanceof ModelTypeResolver types) {
            EntityMetadata metadata = EntityMetadata.of(type);
            if (metadata.isModel() && metadata.entityId().isPresent()) {
                state.registerKnownType(types.modelName(type), type);
            }
        }
    }

    static String normalizePath(String path) {
        if (path == null) {
            return null;
        }
        String result = path.strip();
        while (result.startsWith("/")) {
            result = result.substring(1);
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        if (result.isEmpty() || result.contains("//")) {
            throw new IllegalArgumentException("Graph descendant path must contain non-empty segments");
        }
        return result;
    }

    record PathGraph(Graph<?> graph, String path) {
    }

    @Override
    public Graph<T> apply(Object update) {
        Message message = ModelCommitHandlerRegistry.modelMessage(Objects.requireNonNull(update, "update"));
        if (storesDirectly()) {
            Graphs.requireOwnNamespace(this);
            String id = id().toString();
            ChangeSet.await(Fluxzero.get().executeModelApply(message, id, Graphs.modelType(this)));
            return stored(id, type());
        }
        Graph<T> computed = computed(message);
        return computed != null ? computed
                : operate(entity -> entity instanceof ImmutableModelRoot<T> model
                        ? model.compute(message, state.changes().values()) : entity.apply(update), graph -> graph.apply(update), false);
    }

    @Override
    public Graph<T> update(UnaryOperator<T> update) {
        Objects.requireNonNull(update, "update");
        if (storesDirectly()) {
            // A value from a search result can be older than the Model that is changed.
            if (node.data().materialized()) { return current().update(update); }
            Entity<?> stored = node.data().entity(node);
            if (stored != null) { return updateDirectly(stored.isEmpty(), update); }
        }
        UnaryOperator<T> change = EntityMetadata.of(type()).isModel() ? CommitAttempt.change(update) : update;
        return operate(entity -> entity.update(change), graph -> graph.update(update), true);
    }

    /** Commits a change of which the function runs in that commit, which thereby guards what the function reads. */
    @SuppressWarnings("unchecked")
    private Graph<T> updateDirectly(boolean absent, UnaryOperator<T> update) {
        Graphs.requireOwnNamespace(this);
        String id = id().toString();
        UnaryOperator<T> change = CommitAttempt.change(update);
        ChangeSet.commitDirectly(this, absent, current -> ((Entity<T>) current).update(change));
        return stored(id, type());
    }

    /**
     * Whether a change of this Graph is a commit of its own. It is not when it can only become part of something else:
     * of the evaluation in which it is made, or of nothing, as with an older state or a value without repository.
     */
    private boolean storesDirectly() {
        if (!past() && node.data().type() != null && storedByApplication()) { CommitAttempt.requireOutsideChange(); }
        if (context.readContext() != null || past() || CommitAttempt.insideEvaluation()
            || node.data().type() == null
            || !(state.repository() instanceof DefaultModelRepository) && !inApplicationRepository()) {
            return false;
        }
        if (EntityMetadata.of(node.data().type()).isModel()) { return true; }
        if (node.data().type() == Object.class) {
            throw new IllegalStateException(("There is no Model '%s', so its type is unknown. Load it with its type to "
                                             + "create it.").formatted(id()));
        }
        return false;
    }

    /** Whether the application stores changes of this Model. Without an application, that fails. */
    private boolean storedByApplication() {
        return EntityMetadata.of(type()).isModel()
               && (Fluxzero.getOptionally().isPresent() || state.repository() instanceof DefaultModelRepository);
    }

    /** Whether this Graph was asked for an older state. The values of a search result are older only by chance. */
    private boolean past() {
        return context.past() || state.historical() && !node.data().materialized();
    }

    /** Whether nothing is left to store, because every change of this Graph is stored by the call that makes it. */
    boolean stored() {
        return state.stagedChanges().isEmpty() && !state.isApplyResult() && storesDirectly();
    }

    /** Computes an update in the active evaluation, or returns null if this Graph is not one that it reads. */
    private Graph<T> computed(Message update) {
        if (past() || !(state.repository() instanceof DefaultModelRepository repository) || node.data().type() == null
            || CommitAttempt.currentReadContext(repository) == null
            || context.readContext() != null && context.readContext().owner().readsDurableStateOnly()) { return null; }
        Map<String, Entity<?>> changed = ChangeSet.compute(
                update, id().toString(), Graphs.modelType(this), state.changes().values());
        return changed == null ? null : withChanges(state.changes().with(changed), true);
    }

    @Override
    public Graph<T> stageChanges() {
        ChangeSet.requireOutsideEvaluation();
        if (past()) {
            throw new IllegalStateException(
                    "Changes of an earlier state cannot be stored. Call current() before stageChanges().");
        }
        if (!storesDirectly()) {
            throw new UnsupportedOperationException("Only the changes of a stored Model can be staged");
        }
        Graphs.requireOwnNamespace(this);
        if (node.data().materialized()) { return current().stageChanges(); }
        // What a staged change reads is as of one moment, so earlier changes of the message batch have to be stored first.
        ((ModelGraphResolver) state.repository()).graphStagedValues(ModelReadBoundary.current());
        return new StagedGraph<>(new ChangeSet(), this);
    }

    GraphView<T> withChanges(ChangeSet.State changes) { return withChanges(changes, false); }

    private GraphView<T> withChanges(ChangeSet.State changes, boolean applied) {
        return Graphs.adapt(Graphs.cast(context.decorate(state.withChanges(node.data(), changes, applied))));
    }

    /** This view on what the active evaluation, or otherwise the current state, holds. */
    GraphView<T> reloaded() {
        return Graphs.adapt(Graphs.cast(context.decorate(Graphs.lazy(id().toString(), type(), state.repository(), false))));
    }

    /** The state after a commit of this Model. */
    Graph<T> stored(String id, Class<T> type) {
        return Graphs.committed(id, type, state.repository());
    }

    private Graph<T> operate(
            Function<Entity<T>, Entity<T>> entityOperation, Function<Graph<T>, Graph<T>> graphOperation,
            boolean staged) {
        if (!staged && context.readContext() != null && context.readContext().owner().readsDurableStateOnly()) {
            throw new IllegalStateException("Atomic Graph callbacks support update() and delete(), not apply()");
        }
        node.data().entity(node);
        CommitAttempt.graphAliasRead(this);
        // The change can read this Graph, and its proof is that of the Graph before the change.
        CommitAttempt.GraphReadProof aliasProof = CommitAttempt.aliasReadProof(this);
        Graph<T> result = changed(entityOperation, graphOperation, staged);
        return Graphs.withReadProof(Graphs.cast(context.decorate(result)), aliasProof);
    }

    @SuppressWarnings("unchecked")
    private Graph<T> changed(
            Function<Entity<T>, Entity<T>> entityOperation, Function<Graph<T>, Graph<T>> graphOperation,
            boolean staged) {
        Entity<?> raw = node.data().entity(node);
        if (raw == null) {
            Graph<T> durable = (Graph<T>) node.data().durable();
            return graphOperation.apply(context.past() ? Graphs.past(durable) : durable);
        }
        if (staged) { CommitAttempt.graphChangeRead(this); }
        Entity<T> current = Graphs.usable((Entity<T>) raw, state.repository());
        if (!staged && !ChangeSet.insideApply()) { Graphs.requireOwnNamespace(this); }
        Entity<T> next = entityOperation.apply(current);
        return staged ? state.replace(next, current, entity -> entityOperation.apply((Entity<T>) entity))
                : state.replaceUnstaged(next, true);
    }

    @Override
    public Graph<T> commit() {
        if (!state.stagedChanges().isEmpty() && storedByApplication()) {
            Fluxzero.assertAndApply(this);
            return stored(id().toString(), type());
        }
        Entity<?> entity = node.data().entity(node);
        if (entity != null && entity.root() instanceof ModelRoot<?>) { return this; }
        Graph<T> result = entity == null ? Graphs.cast(node.data().durable().commit())
                : state.replaceUnstaged(castEntity(entity).commit(), false);
        return Graphs.cast(context.decorate(result));
    }

    @Override
    public <E extends Exception> Graph<T> assertLegal(Object update) throws E {
        CompletableFuture<Void> check = checkedAsCommit()
                ? Fluxzero.get().executeModelAssertions(ModelCommitHandlerRegistry.modelMessage(update), this) : null;
        if (check != null) {
            ChangeSet.await(check);
            return this;
        }
        Entity<?> entity = node.data().entity(node);
        if (entity == null) {
            node.data().durable().assertLegal(update);
        } else {
            entity.assertLegal(update);
        }
        return this;
    }

    /** Whether this is a Model of the current application, in the namespace to which that application commits. */
    private boolean checkedAsCommit() {
        // Not type(): that reads the value, and an active operation would take a local value for the stored one.
        return knownType().filter(type -> EntityMetadata.of(type).isModel()).isPresent() && inApplicationRepository();
    }

    private boolean inApplicationRepository() {
        ModelRepository repository = state.repository();
        return repository != null && Fluxzero.getOptionally().map(Fluxzero::modelRepository).filter(
                own -> repository instanceof DefaultModelRepository standard
                        ? standard.sharesReadContext(own) : repository == own).isPresent();
    }

    @Override
    public Graph<T> assertAndApply(Object update) {
        if (storesDirectly() || storedByApplication()) { return Fluxzero.assertAndApply(this, update); }
        Entity<T> entity = castEntity(node.data().entity(node));
        Graph<T> result = entity == null ? Graphs.<T>cast(node.data().durable()).assertAndApply(update)
                : entity instanceof ImmutableModelRoot<T> ? assertLegal(update).apply(update)
                : state.replaceUnstaged(entity.assertAndApply(update), false);
        return Graphs.cast(context.decorate(result));
    }

    @Override
    public void reindex() {
        state.repository().reindex(node.data().id(true), knownType().orElseThrow());
    }

    @Override
    public Graph<T> current() {
        if (node.data().type() == null) {
            throw node.data().unknownType();
        }
        if (!(state.repository() instanceof ModelGraphResolver)) {
            throw new UnsupportedOperationException("Graph.current() requires a current-read-capable Model repository");
        }
        String id = node.data().id(true);
        CommitAttempt.graphAliasRead(this);
        return Graphs.withReadProof(Graphs.current(id, knownType().orElseThrow(), state.repository()),
                                   CommitAttempt.aliasReadProof(this));
    }

    @Override
    public Graph<T> previous() {
        ApplyReads.noteOther();
        if (!context.documentFallbackEnabled()) { return previousUncached(); }
        synchronized (this) {
            if (!previousResolved) {
                previousView = previousUncached();
                previousResolved = true;
            }
            return previousView;
        }
    }

    private Graph<T> previousUncached() {
        if (context.previousSpecified(node)) {
            Graph<?> explicit = context.previous(node);
            return explicit == null ? null : CommitAttempt.historicalGraph(Graphs.past(
                    Graphs.withDocumentFallback(Graphs.cast(explicit), context.documentFallbackEnabled())));
        }
        // A value that a commit replaced is always present: do not read the document to find out.
        boolean replacedInCommit = node.data().resolvedEntity() instanceof ImmutableModelRoot<?> root
                                   && root.replaced() != null;
        if (!replacedInCommit && !Entity.isLoading() && Graphs.documentOnly(node.data().type())
            && state.repository() instanceof ModelGraphResolver resolver) {
            long revision = revisionStateIndex();
            if (revision < 0) { return null; }
            ModelGraphResolver.Identity identity;
            try {
                identity = resolver.resolveGraphIdentity(id(), true, type(), ModelReadBoundary.at(revision - 1));
            } catch (Exception failure) {
                Throwable cause = ObjectUtils.unwrapException(failure);
                while (cause instanceof java.lang.reflect.UndeclaredThrowableException wrapper) {
                    cause = ObjectUtils.unwrapException(wrapper.getUndeclaredThrowable());
                }
                if (cause instanceof ServiceException service && service.getModelHistoryUnavailable() != null
                    && id().toString().equals(service.getModelHistoryUnavailable().modelId())
                    && revision - 1 == service.getModelHistoryUnavailable().readStateIndex()) {
                    // Older Runtimes reject DOCUMENT-only historical heads. Preserve the retained predecessor
                    // (or null) that previous() supplied before metadata-based traversal was introduced.
                    return previousRetained();
                }
                throw failure;
            }
            if (identity == null || !identity.hasIdentity()) { return null; }
            Graph<T> previous = GraphState.identity(identity.modelId(), identity.modelId(), true, type(), state.repository())
                    .retainIdentity(identity).valueHistory(true).root();
            Graph<T> result = CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(previous)));
            return context.documentFallbackEnabled() || available(result) ? result : previousRetained();
        }
        return previousRetained();
    }

    /** Whether a strict view can show this value: not every revision of a DOCUMENT-only Model is kept. */
    private static boolean available(Graph<?> graph) {
        try {
            graph.get();
            return true;
        } catch (EventSourcingException unavailable) {
            return false;
        }
    }

    private Graph<T> previousRetained() {
        if (node.data().previousStateIndex() != null && node == state.rootNode()) {
            return CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(state.repository().loadGraphAt(
                    id().toString(), node.data().type(), node.data().previousStateIndex(), Graph.Options.DEFAULT))));
        }
        Entity<T> entity = castEntity(node.data().entity(node));
        if (entity == null) {
            Graph<T> previous = Graphs.<T>cast(node.data().durable()).previous();
            return previous == null ? null : CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(previous)));
        }
        Entity<T> previous = entity.previous();
        if (previous == null) {
            if (entity instanceof ModelRoot<?> root && root.sequenceNumber() > 0 && root.stateIndex() >= 0
                && root.rootConfiguration().eventSourced() && state.repository() != null) {
                // Snapshot loads and bounded caches need not retain an in-memory predecessor.
                return CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(
                        context.documentFallbackEnabled() && state.repository() instanceof ModelGraphResolver
                                ? Graphs.changedGraph(id().toString(), type(), root.stateIndex() - 1, state.repository())
                                : state.repository().loadGraphBefore(id().toString(), type(), root.stateIndex(),
                                        Graph.Options.DEFAULT))));
            }
            return null;
        }
        if (previous instanceof ModelRoot<?> root && root.stateIndex() < 0 && root.sequenceNumber() < 0
                && root.isEmpty() && root.previous() == null) {
            // The retained empty pre-creation entity is not a Graph revision. Keep Entity history unchanged.
            return null;
        }
        long currentStateIndex = entity instanceof ModelRoot<?> root && root.stateIndex() >= -1L
                ? root.stateIndex() : state.stateIndex();
        ModelReadBoundary boundary = state.boundary();
        if (entity instanceof ModelRoot<?> current && previous instanceof ModelRoot<?> preceding
            && current.stateIndex() >= 0L && current.stateIndex() != preceding.stateIndex()) {
            boundary = !boundary.before() && Objects.equals(boundary.stateIndex(), current.stateIndex())
                    ? boundary.asBefore() : ModelReadBoundary.state(current.stateIndex(), false).asBefore();
        }
        Graph<T> result = GraphState.entity(
                previous, currentStateIndex, state.repository(), Map.of(previous.id().toString(), previous),
                state.historical(), true, boundary, Map.of()).root();
        return CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(result)));
    }

    @Override
    public Graph<T> atStateIndex(long stateIndex) {
        if (stateIndex < -1L) {
            throw new IllegalArgumentException("Graph stateIndex must be at least -1");
        }
        if (node.data().type() == null) {
            throw node.data().unknownType();
        }
        Graph<?> historical = context.documentFallbackEnabled() && state.repository() instanceof ModelGraphResolver
                ? Graphs.changedGraph(id().toString(), node.data().type(), stateIndex, state.repository())
                : state.repository().loadGraphAt(id().toString(), node.data().type(), stateIndex, Graph.Options.DEFAULT);
        return CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(historical)));
    }

    @Override
    public Optional<Graph<T>> playBackToEvent(Long eventIndex, String eventId) {
        Entity<T> entity = castEntity(node.data().entity(node));
        Optional<Graph<T>> result = entity == null ? Graphs.<T>cast(node.data().durable())
                .playBackToEvent(eventIndex, eventId) : entity.playBackToEvent(eventIndex, eventId)
                .map(previous -> GraphState.entity(
                        previous, previous instanceof ModelRoot<?> root ? root.stateIndex() : state.stateIndex(),
                        state.repository(), Map.of(previous.id().toString(), previous), true, true,
                        ModelReadBoundary.state(state.stateIndex(), false), Map.of()).<T>root());
        return result.map(graph -> CommitAttempt.historicalGraph(Graphs.cast(context.decorateHistorical(graph))));
    }

    @Override
    public Optional<Graph<T>> playBackToCondition(Predicate<Graph<T>> condition) {
        Graph<T> result = this;
        while (result != null && !condition.test(result)) {
            result = result.previous();
        }
        return Optional.ofNullable(result);
    }

    @SuppressWarnings("unchecked")
    private Entity<T> castEntity(Entity<?> entity) {
        return (Entity<T>) entity;
    }
}
