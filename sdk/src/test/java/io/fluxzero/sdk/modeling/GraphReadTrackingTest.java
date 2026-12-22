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
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.ModelIdResolution;
import io.fluxzero.common.api.ErrorResult;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static io.fluxzero.common.api.modeling.ModelRelationshipRead.Direction.CHILDREN;
import static io.fluxzero.common.api.modeling.ModelRelationshipRead.Direction.PARENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GraphReadTrackingTest {
    interface NavigableRepository extends ModelRepository, ModelGraphResolver {}

    @Test
    @SuppressWarnings("unchecked")
    void olderRuntimeRetainsAnAvailableDocumentPredecessor() {
        NavigableRepository source = mock(NavigableRepository.class);
        Entity<StoredDocument> current = mock(Entity.class);
        var previous = ImmutableEntity.<StoredDocument>builder().id("one").type(StoredDocument.class)
                .value(new StoredDocument("one", 1)).build();
        when(current.id()).thenReturn("one");
        when(current.type()).thenReturn(StoredDocument.class);
        when(current.get()).thenReturn(new StoredDocument("one", 2));
        when(current.previous()).thenReturn(previous);
        when(source.documentFallbackEnabled()).thenReturn(true);
        when(source.resolveGraphIdentity("one", true, StoredDocument.class, ModelReadBoundary.at(41L)))
                .thenThrow(new ServiceException("Historical head unavailable",
                        new ErrorResult.ModelHistoryUnavailable("one", 41L)));
        Graph<StoredDocument> graph = Graphs.lazy(current, 42L, source);
        assertEquals(previous.get(), graph.previous().get());
        assertEquals(previous.get(), graph.previous().get());
        verify(source).resolveGraphIdentity("one", true, StoredDocument.class, ModelReadBoundary.at(41L));
    }

    @Test
    void pinnedCurrentExactValueRetainsCustomResolverWithoutIdentityMetadata() {
        NavigableRepository source = mock(NavigableRepository.class);
        ModelReadBoundary boundary = ModelReadBoundary.state(42L, true);
        Entity<Node> root = entity("parent", new Node("parent", "root"));
        when(source.graphStagedValues(boundary)).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        when(source.loadGraphValue("parent", true, Node.class, boundary, false))
                .thenReturn(new ModelGraphResolver.Value(root, boundary, false));
        Graph<?> graph = GraphState.identity("parent", "parent", true, Node.class, source, boundary, Map.of())
                .valueHistory(false).root();
        assertEquals(root.get(), graph.get());
        verify(source).loadGraphValue("parent", true, Node.class, boundary, false);
    }

    @Test
    void storedAliasIdentityRetainsCustomPinnedValueResolverWithDefaultIdentityMethods() {
        NavigableRepository source = mock(NavigableRepository.class, CALLS_REAL_METHODS);
        ModelReadBoundary boundary = ModelReadBoundary.at(42L);
        when(source.graphStagedValues(boundary)).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        doReturn(new ModelGraphResolver.Value(parent, boundary, false)).when(source)
                .loadGraphValue("parent", true, Node.class, boundary, false);
        var resolution = ModelIdResolution.FUNCTIONAL;
        String encoded = JsonUtils.asJson(
                Map.of(attempt.lookupKey("selected", "selected", Node.class, resolution), "parent"));
        var event = new DeserializingMessage(
                new Message("event", Metadata.of(
                        ModelEventMetadata.ALIAS_BINDINGS, encoded)),
                MessageType.EVENT, null);
        attempt.withReplayReads(source, boundary, null, () -> 42L).withReplayLookupBindings(event, "parent");
        boolean loading = Entity.isLoading();
        Entity.loading.set(true);
        try {
            assertEquals(parent.get(), read(() -> GraphState.identity(
                    "selected", "selected", false, Node.class, source, boundary, Map.of())
                    .valueHistory(false).trackLookup("selected", "selected", Node.class, resolution).root().get()));
        } finally {
            Entity.loading.set(loading);
        }
        verify(source).loadGraphValue("parent", true, Node.class, boundary, false);
        verify(source, never()).loadGraphValue("selected", false, Node.class, boundary, false);
    }

    @Test
    void changedGraphPreservesHistoricalNavigationMode() {
        NavigableRepository source = mock(NavigableRepository.class);
        ModelReadBoundary boundary = ModelReadBoundary.state(42L, false);
        Entity<Node> root = entity("parent", new Node("parent", "root"));
        when(source.resolveGraphIdentity("parent", true, Node.class, boundary))
                .thenReturn(new ModelGraphResolver.Identity("parent", true, boundary, true, () -> root));
        when(source.graphStagedValues(boundary)).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        when(source.loadGraphRelations(eq(List.of("parent")), eq(CHILDREN), eq(boundary), any(), eq(true)))
                .thenReturn(new ModelGraphResolver.Relations(boundary, Map.of(), List.of(), Set.of("parent"), true));
        assertTrue(Graphs.changedGraph("parent", Node.class, 42L, source).namedChildren("unused", false).isEmpty());
        verify(source).loadGraphRelations(eq(List.of("parent")), eq(CHILDREN), eq(boundary), any(), eq(true));
    }

    @Test
    void changedGraphValueFallbackPreservesHistoricalNavigationMode() {
        NavigableRepository source = mock(NavigableRepository.class);
        ModelReadBoundary boundary = ModelReadBoundary.state(42L, false);
        Entity<Node> root = entity("parent", new Node("parent", "root"));
        when(source.loadGraphValue("parent", true, Node.class, boundary))
                .thenReturn(new ModelGraphResolver.Value(root, boundary, true));
        when(source.graphStagedValues(boundary)).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        when(source.loadGraphRelations(eq(List.of("parent")), eq(CHILDREN), eq(boundary), any(), eq(true)))
                .thenReturn(new ModelGraphResolver.Relations(boundary, Map.of(), List.of(), Set.of("parent"), true));
        assertTrue(Graphs.changedGraph("parent", Node.class, 42L, source).namedChildren("unused", false).isEmpty());
        verify(source).loadGraphRelations(eq(List.of("parent")), eq(CHILDREN), eq(boundary), any(), eq(true));
    }
    private final ModelRepository repository = mock(ModelRepository.class);
    private final Entity<Node> parent = entity("parent", new Node("parent", "root"));
    private final Entity<Node> child = entity("child", new Node("child", "excluded"));
    private final CommitAttempt attempt = CommitAttempt.create(42L,
            new MutationPlan.Resolution(List.of(new MutationPlan.ResolvedModel(
                    "parent", Node.class, MutationPlan.Access.READ_ONLY, List.of("id"))), List.of()),
            Map.of("parent", parent));

    @Test
    void emptyPathReadAndPlainValueReadHaveDifferentDependencies() {
        Graph<Node> graph = graph();
        read(() -> graph.children("empty", Node.class));
        assertEquals(List.of(new ModelRelationshipRead("parent", CHILDREN, "empty")), relationships());
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT).isEmpty());
        attempt.resetGraphReads();
        Graph<Node> next = graph();
        read(next::get);
        assertTrue(relationships().isEmpty());
        assertEquals(List.of("parent"), values());
    }

    @Test
    void shortCircuitScansProtectExaminedValuesAndMembershipEvenWhenNoValueMatches() {
        Graph<Node> graph = graph();
        assertTrue(read(() -> graph.find(candidate -> candidate.get() instanceof Node node
                && node.label().equals("missing"))).isEmpty());
        assertTrue(relationships().contains(new ModelRelationshipRead("parent", CHILDREN, null)));
        assertTrue(relationships().contains(new ModelRelationshipRead("child", CHILDREN, null)));
        assertEquals(Set.of("parent", "child"), Set.copyOf(values()));
    }

    @Test
    void remappedPathsProtectPersistedMembershipRatherThanTheViewName() {
        Graph<Node> graph = Graphs.remapPaths(graph(), Map.of("children", "renamed"));
        assertEquals(1, read(() -> graph.children("renamed", Node.class)).size());
        assertTrue(relationships().contains(new ModelRelationshipRead("parent", CHILDREN, null)));
        assertFalse(relationships().contains(new ModelRelationshipRead("parent", CHILDREN, "renamed")));
    }

    @Test
    void cachedFilterReadsEnterTheApplySetWithoutRerunningPredicates() {
        Graph<Node> graph = graph();
        AtomicInteger calls = new AtomicInteger();
        Graph<Node> filtered = read(() -> Graphs.filterBranches(graph, node -> {
            calls.incrementAndGet();
            return false;
        }));
        int evaluated = calls.get();
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT).isEmpty());
        attempt.collectReads(new HashSet<>());
        read(filtered::children);
        assertEquals(evaluated, calls.get());
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT)
                .contains(new ModelRelationshipRead("child", CHILDREN, null)));
        values();
        assertTrue(attempt.readModelIds(ModelConflictPolicy.ACCEPT).contains("child"));
    }

    @Test
    void expandedAliasProofEntersTheApplySetWithoutRerunningTheFilter() {
        graph(); // Bind the attempt while keeping this source initially unexpanded.
        ModelReadBoundary boundary = ModelReadBoundary.state(42L, true);
        Graph<Node> source = attempt.trackGraph(GraphState.entity(parent, 42L, repository,
                Map.of("parent", parent), false, true, boundary, Map.of())
                .trackLookup("selected", "selected", Node.class, ModelIdResolution.FUNCTIONAL).root(), repository);
        when(repository.loadGraph("parent", Node.class, boundary, Graph.Options.DEFAULT))
                .thenReturn(Graphs.compose("parent", 42L, Map.of("parent", parent, "child", child),
                        List.of(new ModelGraphEdge("child", "parent", Node.class.getName(), "children", 0L, null, false)),
                        repository, true));
        AtomicInteger calls = new AtomicInteger();
        Graph<Node> filtered = read(() -> Graphs.filterBranches(source, node -> {
            calls.incrementAndGet();
            return false;
        }));
        int count = calls.get();
        assertEquals(List.of("selected"), attempt.readAliasIds(ModelConflictPolicy.RETRY));
        assertTrue(attempt.readAliasIds(ModelConflictPolicy.ACCEPT).isEmpty());
        attempt.collectReads(new HashSet<>());
        read(filtered::children);
        assertEquals(count, calls.get());
        assertEquals(List.of("selected"), attempt.readAliasIds(ModelConflictPolicy.ACCEPT));
        assertTrue(attempt.readModelIds(ModelConflictPolicy.ACCEPT).containsAll(List.of("selected", "parent")));
    }

    @Test
    void staticallyKnownAliasTypeAndNameDoNotResolveTheModel() {
        NavigableRepository source = mock(NavigableRepository.class);
        attempt.bindGraphReads(attempt);
        Graph<AliasedNode> graph = attempt.trackGraph(GraphState.identity("selected", "selected", false,
                AliasedNode.class, source, ModelReadBoundary.state(42L, true), Map.of())
                .trackLookup("selected", "selected", AliasedNode.class, ModelIdResolution.FUNCTIONAL).root(), source);
        assertEquals(AliasedNode.class, read(() -> graph.knownType().orElseThrow()));
        assertEquals("AliasedNode", read(graph::modelName));
        assertTrue(graph.isStrict());
        assertFalse(graph.strict(false).isStrict());
        assertTrue(graph.isStrict());
        assertTrue(attempt.readAliasIds(ModelConflictPolicy.RETRY).isEmpty());
        // Capturing a view reads its application policy, but static metadata must not resolve model state.
        verify(source).documentFallbackEnabled();
        org.mockito.Mockito.verifyNoMoreInteractions(source);
    }

    @Model(searchable = false) record AliasedNode(@EntityId String id, @Alias String name) {}

    @Test
    void injectedAliasSelectionEntersTheApplySetWhenTheInjectedViewIsConsumed() {
        attempt.bindGraphReads(attempt);
        attempt.withAliasResolutions(Map.of("selected", "parent"));
        Graph<Node> graph = Graphs.lazy(parent, attempt, repository);
        read(graph::get);
        assertTrue(attempt.readAliasIds(ModelConflictPolicy.ACCEPT).isEmpty());
        attempt.collectReads(new HashSet<>());
        read(graph::get);
        assertEquals(List.of("selected"), attempt.readAliasIds(ModelConflictPolicy.ACCEPT));
    }

    @Test
    void currentAliasSelectionEntersTheApplySetWhenTheCurrentViewIsConsumed() {
        NavigableRepository source = mock(NavigableRepository.class);
        ModelReducer.SubstepResolver resolver = mock(ModelReducer.SubstepResolver.class);
        when(resolver.repository()).thenReturn(source);
        attempt.bindGraphReads(attempt);
        attempt.readResolver(resolver);
        ModelReadBoundary boundary = ModelReadBoundary.state(42L, true);
        when(source.graphStagedValues(boundary)).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        Graph<Node> graph = attempt.trackGraph(GraphState.entity(parent, 42L, source,
                Map.of("parent", parent), false, true, boundary, Map.of())
                .trackLookup("selected", "selected", Node.class, ModelIdResolution.FUNCTIONAL).root(), source);
        Graph<Node> current = read(() -> graph.current().current());
        assertTrue(attempt.readAliasIds(ModelConflictPolicy.ACCEPT).isEmpty());
        attempt.collectReads(new HashSet<>());
        read(current::get);
        assertEquals(List.of("selected"), attempt.readAliasIds(ModelConflictPolicy.ACCEPT));
    }

    @Test
    void cachedMapperReadsEnterTheApplySetWithoutRerunningTheMapper() {
        Graph<Node> graph = graph();
        AtomicInteger calls = new AtomicInteger();
        Graph<Node> mapped = Graphs.mapValues(graph, node -> {
            calls.incrementAndGet();
            graph.children("children", Node.class).getFirst().get();
            return node.get();
        });
        read(mapped::get);
        attempt.collectReads(new HashSet<>());
        read(mapped::get);
        assertEquals(1, calls.get());
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT)
                .contains(new ModelRelationshipRead("parent", CHILDREN, "children")));
        values();
        assertTrue(attempt.readModelIds(ModelConflictPolicy.ACCEPT).contains("child"));
    }

    @Test
    void parentAndPlacedAncestorReadsProtectTheExaminedEdges() {
        Graph<Node> graph = graph();
        Graph<?> nested = read(() -> graph.children().getFirst());
        read(nested::root);
        assertTrue(relationships().contains(new ModelRelationshipRead("child", PARENTS, null)));
    }

    @Test
    void joinedParallelMapperReadsRemainInItsCachedProof() {
        Graph<Node> graph = graph();
        Graph<Node> mapped = Graphs.mapValues(graph, node -> {
            java.util.concurrent.CompletableFuture.runAsync(() -> graph.children("children", Node.class)
                    .parallelStream().forEach(Graph::get)).join();
            return node.get();
        });
        read(mapped::get);
        attempt.collectReads(new HashSet<>());
        read(mapped::get);
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT)
                .contains(new ModelRelationshipRead("parent", CHILDREN, "children")));
        values();
        assertTrue(attempt.readModelIds(ModelConflictPolicy.ACCEPT).contains("child"));
    }

    @Test
    void foreignRepositoriesAndPreviousAttemptsDoNotContaminateTheCurrentReadSet() {
        Graph<Node> previous = graph();
        attempt.resetGraphReads();
        read(previous::children);
        assertTrue(relationships().isEmpty());
        ModelRepository foreign = mock(ModelRepository.class);
        Graph<Node> foreignGraph = Graphs.compose("parent", 42L, Map.of("parent", parent), List.of(), foreign, true);
        read(foreignGraph::children);
        assertTrue(relationships().isEmpty());
        read(() -> graph().children());
        assertFalse(relationships().isEmpty());
    }

    @Test
    void currentFactoryPreservesTheCustomTypedIdentityEntryPoint() {
        NavigableRepository source = mock(NavigableRepository.class);
        when(source.graphStagedValues(ModelReadBoundary.current())).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        when(source.currentGraphInMessage(any(), any(), anyBoolean(), any())).thenCallRealMethod();
        when(source.resolveCurrentGraphIdentity("parent", false, Node.class, ModelBatchScope.Snapshot.EMPTY))
                .thenCallRealMethod();
        when(source.resolveCurrentGraphIdentity("parent", false, Node.class))
                .thenThrow(new AssertionError("The typed factory must retain its original resolver entry point"));
        when(source.resolveCurrentGraphIdentity("parent", Node.class)).thenReturn(new ModelGraphResolver.Identity(
                "parent", true, ModelReadBoundary.state(42L, false), false, () -> parent));
        assertEquals(parent.get(), Graphs.lazyCurrent("parent", Node.class, source).get());
    }

    @Test
    void currentViewDoesNotInheritTheOriginalAttemptReadProvenance() {
        NavigableRepository source = mock(NavigableRepository.class);
        ModelReadBoundary currentBoundary = ModelReadBoundary.state(42L, false);
        when(source.graphStagedValues(ModelReadBoundary.current())).thenReturn(ModelBatchScope.Snapshot.EMPTY);
        when(source.resolveCurrentGraphIdentity("parent", true, Node.class, ModelBatchScope.Snapshot.EMPTY))
                .thenCallRealMethod();
        when(source.resolveCurrentGraphIdentity("parent", true, Node.class))
                .thenReturn(new ModelGraphResolver.Identity("parent", true, currentBoundary, false, () -> parent));
        when(source.loadGraphRelations(eq(List.of("parent")), eq(CHILDREN), eq(currentBoundary), any(), eq(false)))
                .thenReturn(new ModelGraphResolver.Relations(currentBoundary, Map.of(), List.of(), Set.of("parent"), false));
        attempt.bindGraphReads(attempt);
        Graph<Node> original = attempt.trackGraph(Graphs.lazy(parent, 42L, source), source);

        read(() -> {
            Graph<Node> current = original.current();
            assertEquals(parent.get(), current.get());
            assertTrue(current.namedChildren("empty", false).isEmpty());
            return null;
        });
        assertTrue(values().isEmpty());
        assertTrue(relationships().isEmpty());
        read(original::get);
        assertEquals(List.of("parent"), values());
    }

    @Test
    void explicitHistoryAtTheSameNumericBoundaryIsNotALiveRead() {
        Graph<Node> graph = graph();
        Graph<Node> historical = Graphs.compose("parent", 42L, Map.of("parent", parent), List.of(), repository, true);
        when(repository.loadGraphAt("parent", Node.class, 42L, Graph.Options.DEFAULT)).thenReturn(historical);
        read(() -> graph.atStateIndex(42L).children());
        assertTrue(relationships().isEmpty());
        assertTrue(values().isEmpty());
    }

    @Test
    void mappedHistoricalSourcesAndParallelScansDoNotBecomeLiveDependencies() {
        Graph<Node> graph = graph();
        Graph<Node> historical = Graphs.compose("parent", 42L, Map.of("parent", parent), List.of(), repository, true);
        when(repository.loadGraphAt("parent", Node.class, 42L, Graph.Options.DEFAULT)).thenReturn(historical);
        Graph<Node> mapped = Graphs.mapValues(Graphs.mapValues(graph, source -> {
            java.util.concurrent.CompletableFuture.runAsync(() -> source.children().parallelStream().forEach(Graph::get)).join();
            return source.get();
        }), Graph::get);
        read(() -> mapped.atStateIndex(42L).get());
        assertTrue(relationships().isEmpty());
        assertTrue(values().isEmpty());
        assertTrue(read(() -> graph.context(Object.class)).isEmpty(), "Internal provenance is not application context");
    }

    @Test
    void redecoratingHistoricalFiltersDoesNotCaptureLiveReads() {
        Graph<Node> filtered = read(() -> Graphs.filterBranches(graph(), source -> source.get() != null));
        Graph<Node> historical = Graphs.compose("parent", 42L, Map.of("parent", parent), List.of(), repository, true);
        when(repository.loadGraphAt("parent", Node.class, 42L, Graph.Options.DEFAULT)).thenReturn(historical);
        List<ModelRelationshipRead> before = relationships();
        Set<String> beforeValues = Set.copyOf(values());
        attempt.collectReads(new HashSet<>());
        read(() -> filtered.atStateIndex(42L).get());
        assertEquals(before, relationships());
        assertEquals(beforeValues, Set.copyOf(values()));
        assertTrue(attempt.readRelationships(ModelConflictPolicy.ACCEPT).isEmpty());
        assertTrue(attempt.readModelIds(ModelConflictPolicy.ACCEPT).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ordinaryCustomGraphChildrenRemainLazyAndTransactionalNavigationFailsClosed() {
        Graph<Node> custom = mock(Graph.class);
        when(custom.children()).thenReturn(List.of());
        when(repository.load("parent", Node.class)).thenReturn(parent);
        when(repository.load((Object) "parent", Node.class)).thenReturn(parent);
        when(repository.loadGraph(eq("parent"), eq(Node.class), any(ModelReadBoundary.class), eq(Graph.Options.DEFAULT)))
                .thenReturn(custom);
        assertTrue(Graphs.lazy("parent", Node.class, repository).children().isEmpty());
        verify(custom, never()).stream();

        graph(); // Bind the evaluation owner, but do not materialize a custom repository graph.
        when(repository.loadGraphAt("parent", Node.class, 42L, Graph.Options.DEFAULT)).thenReturn(custom);
        Graph<Node> injected = Graphs.lazy(parent, attempt, repository);
        assertThrows(UnsupportedOperationException.class, () -> read(injected::children));
        verify(custom, never()).stream();
    }

    private Graph<Node> graph() {
        attempt.bindGraphReads(attempt);
        return attempt.trackGraph(Graphs.compose("parent", 42L, Map.of("parent", parent, "child", child),
                List.of(new ModelGraphEdge("child", "parent", Node.class.getName(), "children", 0L, null, false)),
                repository, true), repository);
    }

    private <T> T read(Supplier<T> action) {
        return CommitAttempt.withGraphReads(attempt, action);
    }

    private List<ModelRelationshipRead> relationships() {
        return attempt.readRelationships(ModelConflictPolicy.RETRY);
    }

    private List<String> values() {
        attempt.evaluated(42L, List.of(), Map.of(), List.of());
        return attempt.readModelIds();
    }

    private static Entity<Node> entity(String id, Node value) {
        return ImmutableEntity.<Node>builder().id(id).type(Node.class).value(value).build();
    }

    @Model(searchable = false)
    record Node(@EntityId String id, String label) {
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record StoredDocument(@EntityId String id, int version) {}
}
