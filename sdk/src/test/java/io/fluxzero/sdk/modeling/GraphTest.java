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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.ModelAncestorResolver;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.sdk.modeling.MutationPlan.Access.READ_ONLY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GraphTest {

    @Test
    void valueAndHistoryOperationsDoNotMaterializeRelationships() {
        ModelRepository repository = mock(ModelRepository.class);
        @SuppressWarnings("unchecked")
        Entity<Root> current = mock(Entity.class);
        @SuppressWarnings("unchecked")
        Entity<Root> previous = mock(Entity.class);
        @SuppressWarnings("unchecked")
        Entity<Root> updated = mock(Entity.class);
        Root before = new Root(new RootId("one"), "before");
        Root earlier = new Root(new RootId("one"), "earlier");
        Root after = new Root(new RootId("one"), "after");
        Object update = new Object();
        when(current.id()).thenReturn(before.id().toString());
        when(current.type()).thenReturn(Root.class);
        when(current.get()).thenReturn(before);
        when(current.previous()).thenReturn(previous);
        when(current.playBackToEvent(10L, null)).thenReturn(Optional.of(previous));
        when(current.apply(update)).thenReturn(updated);
        when(previous.id()).thenReturn(earlier.id().toString());
        when(previous.type()).thenReturn(Root.class);
        when(previous.get()).thenReturn(earlier);
        when(updated.id()).thenReturn(after.id().toString());
        when(updated.type()).thenReturn(Root.class);
        when(updated.get()).thenReturn(after);

        Graph<Root> graph = Graphs.lazy(current, 42L, repository);

        assertEquals(before, graph.get());
        assertEquals(earlier, graph.previous().get());
        assertEquals(earlier, graph.playBackToEvent(10L, null).orElseThrow().get());
        assertEquals(after, graph.apply(update).get());
        assertTrue(graph.hasChanged(Root::name));
        assertEquals("earlier", graph.previousValue(Root::name));
        verifyNoInteractions(repository);
    }

    @Test
    void optionalAndRevisionConveniencesDoNotMaterializeRelationships() {
        ModelRepository repository = mock(ModelRepository.class);
        Root value = new Root(new RootId("convenience"), "current");
        Root previousValue = new Root(value.id(), "previous");
        Entity<Root> current = entity(value.id().toString(), Root.class, value);
        Entity<Root> previous = entity(previousValue.id().toString(), Root.class, previousValue);
        when(current.previous()).thenReturn(previous);
        when(current.lastEventIndex()).thenReturn(null);
        when(previous.lastEventIndex()).thenReturn(91L);

        Graph<Root> graph = Graphs.lazy(current, 42L, repository);

        assertEquals(Optional.of(value), graph.optional());
        assertEquals(Optional.of(graph), graph.mapGraph(currentGraph -> currentGraph));
        assertEquals(Optional.of(graph), graph.filterGraph(currentGraph -> currentGraph.type() == Root.class));
        assertEquals(Optional.of(graph), graph.filterPresent());
        assertEquals(Optional.of("current"), graph.mapIfPresent(currentGraph -> currentGraph.get().name()));
        assertEquals(Optional.of("current"), graph.map(Root::name));
        assertSame(value, graph.orElse(new Root(new RootId("fallback"), "fallback")));
        assertSame(value, graph.orElseGet(() -> new Root(new RootId("fallback"), "fallback")));
        assertSame(value, graph.orElseThrow());
        assertSame(graph, graph.ifPresent(currentGraph -> currentGraph));
        assertEquals(91L, graph.highestEventIndex());
        verifyNoInteractions(repository);
    }

    @Test
    void functionalIdOmitsRepositoryAffixesAndSurvivesDeletion() {
        ModelRepository repository = mock(ModelRepository.class);
        Root value = new Root(new RootId("identity"), "current");
        Entity<Root> current = entity(value.id().toString(), Root.class, value);
        Entity<Root> deleted = entity(value.id().toString(), Root.class, null);
        when(deleted.previous()).thenReturn(current);

        Graph<Root> currentGraph = Graphs.lazy(current, 42L, repository);
        Graph<Root> deletedGraph = Graphs.lazy(deleted, 43L, repository);

        assertEquals("graph-root-identity", currentGraph.id());
        assertEquals("identity", currentGraph.functionalId());
        assertEquals("identity", deletedGraph.functionalId());
        verifyNoInteractions(repository);
    }

    @Test
    void emptyGraphConveniencesPreserveWrapperSemanticsWithoutLoadingRelationships() {
        ModelRepository repository = mock(ModelRepository.class);
        Entity<Root> missing = entity("graph-root-missing", Root.class, null);
        Graph<Root> graph = Graphs.lazy(missing, 42L, repository);
        Root fallback = new Root(new RootId("fallback"), "fallback");
        AtomicBoolean invoked = new AtomicBoolean();

        assertEquals(Optional.empty(), graph.optional());
        assertEquals(Optional.of(graph), graph.mapGraph(currentGraph -> currentGraph));
        assertEquals(Optional.of(graph), graph.filterGraph(currentGraph -> currentGraph.isEmpty()));
        assertEquals(Optional.empty(), graph.filterPresent());
        assertEquals(Optional.empty(), graph.mapIfPresent(currentGraph -> {
            invoked.set(true);
            return currentGraph;
        }));
        assertEquals(Optional.empty(), graph.map(Root::name));
        assertSame(fallback, graph.orElse(fallback));
        assertSame(fallback, graph.orElseGet(() -> fallback));
        assertThrows(NoSuchElementException.class, graph::orElseThrow);
        assertThrows(IllegalStateException.class,
                     () -> graph.orElseThrow(() -> new IllegalStateException("missing")));
        assertSame(graph, graph.ifPresent(currentGraph -> {
            invoked.set(true);
            return currentGraph;
        }));
        assertFalse(invoked.get());
        verifyNoInteractions(repository);
    }

    @Test
    void parentScopedLookupSelectsTheMostRecentRevisionOrFailsOnAmbiguity() {
        ModelRepository repository = mock(ModelRepository.class);
        Root rootValue = new Root(new RootId("scoped-lookup"), "root");
        Child olderParent = new Child(
                new ChildId("older-parent"), rootValue.id(), "older");
        Child newerParent = new Child(
                new ChildId("newer-parent"), rootValue.id(), "newer");
        ScopedLeaf older = new ScopedLeaf("shared", olderParent.id());
        ScopedLeaf newer = new ScopedLeaf("shared", newerParent.id());
        String olderId = EntityMetadata.of(ScopedLeaf.class)
                .repositoryId("shared", olderParent.id(), Child.class);
        String newerId = EntityMetadata.of(ScopedLeaf.class)
                .repositoryId("shared", newerParent.id(), Child.class);
        Graph<Root> graph = Graphs.compose(
                rootValue.id().toString(), 21L,
                Map.of(
                        rootValue.id().toString(), entity(
                                rootValue.id().toString(), Root.class, rootValue),
                        olderParent.id().toString(), entity(
                                olderParent.id().toString(), Child.class, olderParent),
                        newerParent.id().toString(), entity(
                                newerParent.id().toString(), Child.class, newerParent),
                        olderId, modelEntity(
                                olderId, ScopedLeaf.class, older, 12L,
                                Instant.parse("2026-08-07T10:00:00Z")),
                        newerId, modelEntity(
                                newerId, ScopedLeaf.class, newer, 20L,
                                Instant.parse("2026-08-07T11:00:00Z"))),
                List.of(
                        new ModelGraphEdge(
                                olderParent.id().toString(), rootValue.id().toString(),
                                Root.class.getName(), "children", 0L, null, false),
                        new ModelGraphEdge(
                                newerParent.id().toString(), rootValue.id().toString(),
                                Root.class.getName(), "children", 0L, null, false),
                        new ModelGraphEdge(
                                olderId, olderParent.id().toString(),
                                Child.class.getName(), "scopedLeaves", 0L, null, false),
                        new ModelGraphEdge(
                                newerId, newerParent.id().toString(),
                                Child.class.getName(), "scopedLeaves", 0L, null, false)),
                repository, false);

        Graph<ScopedLeaf> selected = graph.find(
                "shared", ScopedLeaf.class).orElseThrow();

        assertEquals(newerId, selected.id());
        assertEquals(20L, selected.revisionStateIndex());
        assertThrows(
                IllegalStateException.class,
                () -> graph.find(
                        "shared", ScopedLeaf.class,
                        GraphLookupPolicy.FAIL_ON_AMBIGUITY));
        verifyNoInteractions(repository);
    }

    @Test
    void selectsDescendantsByComposedRelationshipPath() {
        ModelRepository repository = mock(ModelRepository.class);
        Root rootValue = new Root(new RootId("path"), "root");
        Child childValue = new Child(new ChildId("path"), rootValue.id(), "child");
        Grandchild grandchildValue = new Grandchild("grandchild", childValue.id());
        Entity<Root> root = entity(rootValue.id().toString(), Root.class, rootValue);
        Entity<Child> child = entity(childValue.id().toString(), Child.class, childValue);
        Entity<Grandchild> grandchild = entity(grandchildValue.id(), Grandchild.class, grandchildValue);
        Graph<Root> graph = Graphs.compose(
                rootValue.id().toString(), 7L,
                Map.of(rootValue.id().toString(), root,
                       childValue.id().toString(), child,
                       grandchildValue.id(), grandchild),
                List.of(
                        new ModelGraphEdge(
                                childValue.id().toString(), rootValue.id().toString(),
                                Root.class.getName(), "children", 0L, null, false),
                        new ModelGraphEdge(
                                grandchildValue.id(), childValue.id().toString(),
                                Child.class.getName(), "details/grandchildren", 0L, null, false)),
                repository, false);

        assertEquals(
                List.of(grandchildValue),
                graph.descendantModels("children/details/grandchildren", Grandchild.class));
        assertEquals(List.of(), graph.descendantModels("details/grandchildren", Grandchild.class));

        Graph<Root> changed = Graphs.withPrevious(graph, graph);
        assertEquals(
                List.of(grandchildValue),
                changed.descendantModels(
                        "children/details/grandchildren",
                        Grandchild.class));
        assertSame(graph, changed.previous());
    }

    @Test
    void retainsPathlessRelationshipsForGeneralNavigation() {
        ModelRepository repository = mock(ModelRepository.class);
        Root rootValue = new Root(new RootId("pathless"), "root");
        Child childValue = new Child(new ChildId("pathless"), rootValue.id(), "child");
        Grandchild grandchildValue = new Grandchild("pathless-leaf", childValue.id());
        Graph<Root> graph = Graphs.compose(
                rootValue.id().toString(), 7L,
                Map.of(rootValue.id().toString(), entity(rootValue.id(), Root.class, rootValue),
                       childValue.id().toString(), entity(childValue.id(), Child.class, childValue),
                       grandchildValue.id(), entity(grandchildValue.id(), Grandchild.class, grandchildValue)),
                List.of(
                        new ModelGraphEdge(
                                childValue.id().toString(), rootValue.id().toString(),
                                Root.class.getName(), null, 0L, null, false),
                        new ModelGraphEdge(
                                grandchildValue.id(), childValue.id().toString(),
                                Child.class.getName(), null, 0L, null, false)),
                repository, false);

        assertEquals(List.of(childValue), graph.childModels(Child.class));
        assertEquals(List.of(childValue, grandchildValue), graph.descendantModels(Object.class));
        assertEquals(List.of(), graph.descendantModels("children", Child.class));
        assertNull(graph.children(Child.class).getFirst().relationshipPath());
        Graph<?> selected = graph.children(Child.class).getFirst().selectPaths("unused");
        assertEquals(List.of(childValue), selected.parent().orElseThrow().childModels(Child.class));
        assertEquals(List.of(childValue), selected.root().childModels(Child.class));
    }

    @Test
    void typedAncestorNavigationDisambiguatesMultipleParentBranches() {
        ModelRepository repository = mock(ModelRepository.class);
        Root rootValue = new Root(new RootId("multi"), "root");
        OtherRoot otherValue = new OtherRoot("other", "other");
        MultiChild childValue = new MultiChild("multi-child", rootValue.id(), otherValue.id());
        Entity<Root> root = entity(rootValue.id().toString(), Root.class, rootValue);
        Entity<OtherRoot> other = entity(otherValue.id(), OtherRoot.class, otherValue);
        Entity<MultiChild> child = entity(childValue.id(), MultiChild.class, childValue);
        CommitAttempt context = CommitAttempt.create(
                12L,
                new MutationPlan.Resolution(
                        List.of(
                                new MutationPlan.ResolvedModel(
                                        rootValue.id().toString(), Root.class, READ_ONLY, List.of("id")),
                                new MutationPlan.ResolvedModel(
                                        otherValue.id(), OtherRoot.class, READ_ONLY, List.of("id")),
                                new MutationPlan.ResolvedModel(
                                        childValue.id(), MultiChild.class, READ_ONLY, List.of("id"))),
                        List.of(), List.of()),
                Map.of(rootValue.id().toString(), root, otherValue.id(), other, childValue.id(), child));

        Graph<MultiChild> graph = Graphs.lazy(child, context, repository);

        assertEquals(rootValue, graph.ancestor(Root.class).orElseThrow().get());
        assertEquals(otherValue, graph.ancestor(OtherRoot.class).orElseThrow().get());
        assertEquals(List.of(rootValue, otherValue), graph.parents().stream().map(Graph::get).toList());
        assertThrows(IllegalStateException.class, graph::parent);
        verifyNoInteractions(repository);
    }

    @Test
    void placedGraphRetainsEveryDirectParent() {
        ModelRepository repository = mock(ModelRepository.class);
        Root rootValue = new Root(new RootId("placed-multi"), "root");
        OtherRoot otherValue = new OtherRoot("placed-other", "other");
        MultiChild childValue = new MultiChild("placed-child", rootValue.id(), otherValue.id());
        Graph<Root> graph = Graphs.compose(
                rootValue.id().toString(), 12L,
                Map.of(rootValue.id().toString(), entity(rootValue.id(), Root.class, rootValue),
                       otherValue.id(), entity(otherValue.id(), OtherRoot.class, otherValue),
                       childValue.id(), entity(childValue.id(), MultiChild.class, childValue)),
                List.of(new ModelGraphEdge(
                        childValue.id(), rootValue.id().toString(),
                        Root.class.getName(), "rootChildren", 0L, null, false)),
                repository, false);

        Graph<MultiChild> child = graph.children(MultiChild.class).getFirst();

        assertEquals(rootValue, child.parent().orElseThrow().get());
        assertEquals(rootValue, child.parent(Root.class).orElseThrow().get());
        assertEquals(otherValue, child.parent(OtherRoot.class).orElseThrow().get());
        assertEquals(List.of(rootValue, otherValue), child.parents().stream().map(Graph::get).toList());
        verifyNoInteractions(repository);
    }

    @Test
    void parentScopedIdentityGraphDoesNotLoadItsSourceToResolveThePrimaryId() {
        ModelRepository repository = mock(ModelRepository.class);
        RootId rootId = new RootId("scoped");
        String primaryId = EntityMetadata.of(ScopedChild.class)
                .repositoryId("child", rootId, Root.class);
        ScopedChild value = new ScopedChild("child", rootId);
        Entity<ScopedChild> entity = entity(primaryId, ScopedChild.class, value);
        when(repository.load(primaryId, ScopedChild.class))
                .thenReturn(entity);

        Graph<ScopedChild> graph = Graphs.lazy(
                rootId, Root.class, "child", ScopedChild.class, repository);

        assertEquals(primaryId, graph.id());
        verifyNoInteractions(repository);
        assertSame(value, graph.get());
        verify(repository).load(primaryId, ScopedChild.class);
    }

    @Test
    void identityOnlyGraphFallsBackToModelRelationshipsWhenTheIdentityIndexLags() {
        Root rootValue = new Root(new RootId("fallback"), "root");
        Child childValue = new Child(new ChildId("fallback"), rootValue.id(), "child");
        Grandchild sourceValue = new Grandchild("fallback", childValue.id());
        FallbackAncestorRepository repository = new FallbackAncestorRepository(Map.of(
                sourceValue.id(), entity(sourceValue.id(), Grandchild.class, sourceValue),
                childValue.id().toString(), entity(childValue.id().toString(), Child.class, childValue),
                rootValue.id().toString(), entity(rootValue.id().toString(), Root.class, rootValue)));

        Graph<Grandchild> graph = Graphs.lazy(sourceValue.id(), Grandchild.class, repository);

        assertEquals(rootValue, graph.ancestorModel(Root.class).orElseThrow());
        assertTrue(repository.sourceLoaded);
        assertEquals(2, repository.identityLookups);
    }

    @Test
    void modelEventAncestorNavigationRetainsItsExactCommitSubstep() {
        @SuppressWarnings("unchecked")
        Entity<Grandchild> source = mock(Entity.class);
        @SuppressWarnings("unchecked")
        Graph<Root> ancestor = mock(Graph.class);
        when(source.id()).thenReturn("grandchild");
        when(source.type()).thenReturn(Grandchild.class);
        MutationPlan.ResolvedModel target =
                new MutationPlan.ResolvedModel(
                        "grandchild", Grandchild.class,
                        READ_ONLY, List.of("id"));
        CommitAttempt context = CommitAttempt.create(
                42L,
                new MutationPlan.Resolution(
                        List.of(target), List.of(), List.of()),
                Map.of("grandchild", source));
        AncestorRepository repository = new AncestorRepository(ancestor);
        Metadata metadata = Metadata.of(
                ModelEventMetadata.COMMIT_ID, "commit-1",
                ModelEventMetadata.SUBSTEP, 3);
        DeserializingMessage event = new DeserializingMessage(
                new Message(new Object(), metadata),
                MessageType.EVENT, null);

        Graph<Grandchild> graph = event.apply(
                ignored -> Graphs.lazy(source, context, repository));

        assertSame(ancestor, graph.ancestor(Root.class).orElseThrow());
        assertEquals("commit-1", repository.boundary.commitId());
        assertEquals(3, repository.boundary.substep());
        assertFalse(repository.boundary.includeMessageBatch());
        verify(source, never()).get();
    }

    @Test
    void stagedUpdatesRetainAReplayableOperation() {
        ModelRepository repository = mock(ModelRepository.class);
        RootId id = new RootId("staged-update");
        Graph<Root> graph = Graphs.lazy(
                ImmutableEntity.<Root>builder()
                        .id(id.toString()).type(Root.class)
                        .value(new Root(id, "before")).build(),
                42L, repository);

        Graph<Root> staged = graph
                .update(value -> new Root(value.id(), value.name() + "-one"))
                .update(value -> new Root(value.id(), value.name() + "-two"));
        GraphMutation change = Graphs.stagedChanges(staged).getFirst();
        Entity<Root> concurrent = ImmutableEntity.<Root>builder()
                .id(id.toString()).type(Root.class)
                .value(new Root(id, "concurrent")).build();

        assertEquals(new Root(id, "before-one-two"), staged.get());
        assertEquals(42L, change.expectedStateIndex());
        assertEquals(
                new Root(id, "concurrent-one-two"),
                change.replay().apply(concurrent).get());
    }

    @Test
    void committingAStagedGraphClearsItsReplayMetadata() {
        Root value = new Root(new RootId("committed-update"), "before");
        Entity<Root> current = entity(value.id().toString(), Root.class, value);
        Entity<Root> stagedEntity = entity(
                value.id().toString(), Root.class,
                new Root(value.id(), "after"));
        Entity<Root> committedEntity = entity(
                value.id().toString(), Root.class,
                new Root(value.id(), "after"));
        when(current.update(any())).thenReturn(stagedEntity);
        when(stagedEntity.commit()).thenReturn(committedEntity);

        Graph<Root> staged = Graphs.lazy(
                current, 42L, mock(ModelRepository.class))
                .update(ignored -> new Root(value.id(), "after"));
        Graph<Root> committed = staged.commit();

        assertEquals(1, Graphs.stagedChanges(staged).size());
        assertTrue(Graphs.stagedChanges(committed).isEmpty());
        assertEquals(new Root(value.id(), "after"), committed.get());
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> entity(Object id, Class<T> type, T value) {
        return entity(id, type, value, List.of());
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> entity(Object id, Class<T> type, T value, List<?> aliases) {
        Entity<T> entity = mock(Entity.class);
        when(entity.id()).thenReturn(id);
        when(entity.type()).thenReturn(type);
        when(entity.get()).thenReturn(value);
        when(entity.isPresent()).thenReturn(value != null);
        when(entity.isEmpty()).thenReturn(value == null);
        doReturn(aliases).when(entity).aliases();
        return entity;
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> modelEntity(
            Object id, Class<T> type, T value,
            long stateIndex, Instant timestamp) {
        ModelRoot<T> entity = mock(ModelRoot.class);
        when(entity.id()).thenReturn(id);
        when(entity.type()).thenReturn(type);
        when(entity.get()).thenReturn(value);
        when(entity.isPresent()).thenReturn(value != null);
        when(entity.isEmpty()).thenReturn(value == null);
        when(entity.aliases()).thenReturn(List.of());
        when(entity.stateIndex()).thenReturn(stateIndex);
        when(entity.timestamp()).thenReturn(timestamp);
        return entity;
    }

    @Model(searchable = false)
    private record Root(@EntityId RootId id, String name) {
    }

    private static final class RootId extends Id<Root> {
        private RootId(String id) {
            super(id, "graph-root-");
        }
    }

    @Model(searchable = false)
    private record Child(
            @EntityId ChildId id,
            @Parent(pathInParent = "children") RootId rootId,
            String name) {
    }

    @Model(searchable = false)
    private record Grandchild(
            @EntityId String id,
            @Parent(value = Child.class, pathInParent = "details/grandchildren") ChildId childId) {
    }

    @Model(searchable = false)
    private record ScopedChild(
            @EntityId(parentScoped = true) String id,
            @Parent(value = Root.class, pathInParent = "scopedChildren") RootId rootId) {
    }

    @Model(searchable = false)
    private record ScopedLeaf(
            @EntityId(parentScoped = true) String id,
            @Parent(value = Child.class, pathInParent = "scopedLeaves") ChildId childId) {
    }

    @Model(searchable = false)
    private record OtherRoot(@EntityId String id, String name) {
    }

    @Model(searchable = false)
    private record MultiChild(
            @EntityId String id,
            @Parent(pathInParent = "rootChildren") RootId rootId,
            @Parent(value = OtherRoot.class, pathInParent = "otherChildren") String otherRootId) {
    }

    private static final class ChildId extends Id<Child> {
        private ChildId(String id) {
            super(id, "graph-child-");
        }
    }

    private static final class AncestorRepository
            implements ModelRepository, ModelAncestorResolver {
        private final Graph<?> result;
        private String modelId;
        private Class<?> modelType;
        private Class<?> ancestorType;
        private ModelReadBoundary boundary;
        private boolean sourceLoaded;

        private AncestorRepository(Graph<?> result) {
            this.result = result;
        }

        @Override
        public <T> Entity<T> load(String modelId, Class<T> modelType) {
            sourceLoaded = true;
            throw new AssertionError("Ancestor identity resolution must not load intermediate models");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <A> Optional<Graph<A>> loadAncestorGraph(
                String modelId, Class<?> modelType,
                Class<A> ancestorType,
                ModelReadBoundary boundary) {
            this.modelId = modelId;
            this.modelType = modelType;
            this.ancestorType = ancestorType;
            this.boundary = boundary;
            return Optional.of((Graph<A>) result);
        }
    }

    private static final class FallbackAncestorRepository
            implements ModelRepository, ModelAncestorResolver {
        private final Map<String, Entity<?>> models;
        private boolean sourceLoaded;
        private int identityLookups;

        private FallbackAncestorRepository(Map<String, Entity<?>> models) {
            this.models = models;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Entity<T> load(String modelId, Class<T> modelType) {
            sourceLoaded = true;
            return (Entity<T>) models.get(modelId);
        }

        @Override
        public <A> Optional<Graph<A>> loadAncestorGraph(
                String modelId, Class<?> modelType,
                Class<A> ancestorType,
                ModelReadBoundary boundary) {
            identityLookups++;
            return Optional.empty();
        }
    }
}
