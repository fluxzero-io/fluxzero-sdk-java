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

import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static io.fluxzero.sdk.persisting.repository.ModelCacheTestSupport.awaitCacheTracking;
import static org.junit.jupiter.api.Assertions.*;

class GraphMetadataNavigationTest {

    @Test
    void descendantExpansionKeepsTheOriginalPreviousTreeWithoutChangingItsRootIdentity() {
        var client = new ObservedClient();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            seed(app);
            Graph<Root> before = Graphs.lazy("root", Root.class, app.modelRepository());
            Graph<Root> changed = Graphs.withPrevious(Graphs.lazy("root", Root.class, app.modelRepository()), before);

            Graph<?> leaf = changed.children(Foreign.class).getFirst().children().getFirst();

            assertEquals("leaf", leaf.id());
            assertEquals("leaf", leaf.previous().id());
            assertEquals("foreign", leaf.root().id());
            assertEquals("foreign", leaf.root().previous().id());
        }
    }

    @Test
    void aliasLookupPreservesSuppliedEntitiesAndCustomMetadataResolvers() {
        var client = new ObservedClient();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            commit(app, new CreateRoot("root", 1));
            Entity<Root> stored = app.modelRepository().load("root", Root.class);
            @SuppressWarnings("unchecked")
            Entity<Root> wrapped = (Entity<Root>) Proxy.newProxyInstance(
                    Entity.class.getClassLoader(), new Class<?>[]{Entity.class}, (proxy, method, args) -> {
                        if (method.getName().equals("aliases")) {
                            return List.of("external-alias");
                        }
                        try {
                            return method.invoke(stored, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            long boundary = ((ModelRoot<?>) stored).stateIndex();
            Graph<Root> supplied = Graphs.lazy(wrapped, boundary, app.modelRepository());
            assertEquals("root", supplied.find("external-alias").orElseThrow().id());

            ModelRepository custom = (ModelRepository) Proxy.newProxyInstance(
                    ModelRepository.class.getClassLoader(), new Class<?>[]{ModelRepository.class, ModelGraphResolver.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("resolveGraphIdentity")) {
                            return new ModelGraphResolver.Identity("root", true, ModelReadBoundary.at(boundary), false,
                                                                   () -> wrapped);
                        }
                        if (method.getName().equals("loadGraphRelations")) {
                            return new ModelGraphResolver.Relations(ModelReadBoundary.at(boundary),
                                    java.util.Map.of("root", new ModelGraphResolver.ModelNode("root", "root", Root.class,
                                                                                            () -> wrapped)),
                                    List.of(), java.util.Set.of("root"), false, Set.of(), List.of());
                        }
                        try {
                            return method.invoke(app.modelRepository(), args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            Graph<Root> graph = Graphs.lazy("root", Root.class, custom);
            assertEquals("root", graph.find("external-alias", Root.class).orElseThrow().id());
            assertEquals("root", graph.find("external-alias").orElseThrow().id());
        }
    }

    @Test
    void currentAndUntypedFactoriesPinRootsWithoutReplay() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            seed(writer);
            commit(writer, new CreateAliased("canonical", "alias", 1));
            catalog(reader, Root.class, Aliased.class, KnownChild.class);
            Graph<Root> current = reader.apply(fc -> Fluxzero.loadCurrentGraph("root", Root.class));
            Graph<?> untyped = reader.apply(fc -> Fluxzero.loadGraph((Object) "root"));
            Graph<?> alias = reader.apply(fc -> Fluxzero.loadGraph((Object) "alias"));
            assertEquals("root", current.id());
            assertEquals(Root.class, untyped.type());
            assertEquals("canonical", alias.id());
            assertEquals(1, current.namedChildren("known").size());
            assertEquals(1, untyped.namedChildren("known").size());
            assertEquals(0, rejected.get());
            assertTrue(reader.<Boolean>apply(fc -> Fluxzero.loadGraph((Object) "missing").isEmpty()));
            assertThrows(RuntimeException.class, current::get);
        }
    }

    @Test
    void currentGraphValuesSeedTheValidatedCacheWithoutWeakeningSnapshotBoundaries() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            commit(writer, new CreateRoot("root", 1));
            Graph<Root> cold = Graphs.lazyCurrent("root", Root.class, reader.modelRepository());
            assertEquals(new Root("root", 1), cold.get());
            // Each current factory pins a fresh head; once bootstrap validates the value, get() needs no replay.
            Graph<Root> cached = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                while (!Thread.currentThread().isInterrupted()) {
                    Graph<Root> candidate = Graphs.lazyCurrent("root", Root.class, reader.modelRepository());
                    int requests = client.eventQueries.size();
                    assertEquals(new Root("root", 1), candidate.get());
                    if (client.eventQueries.size() == requests) {
                        return candidate;
                    }
                    Thread.yield();
                }
                throw new AssertionError("The current Graph value never became reusable");
            });
            long revision = cached.sequenceNumber();
            ModelGraphResolver.Identity beforeCreation = ((ModelGraphResolver) reader.modelRepository())
                    .resolveGraphIdentity("root", Root.class, ModelReadBoundary.current().asBefore());
            assertFalse(beforeCreation.present());
            assertTrue(beforeCreation.entity().get().isEmpty(), "A current cache entry is not a before-current revision");
            commit(writer, new CreateRoot("root", 2));
            assertEquals(new Root("root", 1), cached.get());
            assertEquals(revision, cached.sequenceNumber());
        }
    }

    @Test
    void typedLookupRegistersItsContractAndProvesAbsenceWithoutReplay() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            seed(writer);
            catalog(reader, Root.class);
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals("known", graph.find("known", KnownChild.class).orElseThrow().id());
            assertTrue(graph.find("missing", KnownChild.class).isEmpty());
            assertEquals(0, rejected.get());
        }
    }

    @Test
    void lateIdentityLookupBatchesSiblingRelationshipReads() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            commit(writer, new CreateRoot("root", 1));
            for (int i = 0; i < 100; i++) commit(writer, new CreateKnown("child-%03d".formatted(i), "root"));
            catalog(reader, Root.class, KnownChild.class);
            client.queries.clear();
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals("child-099", graph.find("child-099", KnownChild.class).orElseThrow().id());
            assertTrue(client.queries.size() <= 2, "Root and one bounded sibling frontier: " + client.queries.size());
            assertEquals(0, rejected.get());
        }
    }

    @Test
    void selectsPathsAndNamesWithoutReadingKnownOrUnknownValues() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            seed(writer);
            catalog(reader, Root.class, KnownChild.class, Leaf.class);
            client.queries.clear();
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals(List.of("known"), ids(graph.children("children")));
            assertEquals(List.of("known", "foreign"), ids(graph.children("children", false)));
            assertEquals(List.of(), graph.namedChildren("foreign"));
            assertEquals(List.of("foreign"), ids(graph.namedChildren("foreign", false)));
            assertEquals(List.of("foreign"), ids(graph.children("children", "foreign", false)));
            assertEquals(List.of(), graph.children("other", "foreign", false));
            assertEquals(List.of("known"), ids(graph.children("children", "known")));
            assertEquals(List.of("known"), ids(graph.children(KnownChild.class)));
            assertEquals(List.of(), graph.children((String) null, false));
            assertEquals(0, rejected.get());
            assertEquals(1, client.queries.size(), "Repeated selections reuse their pinned metadata");
            assertEquals(1, client.queries.getFirst().getMaxDepth());
            assertEquals(0, client.queries.getFirst().getMaxEventsPerModel());
            Graph<?> foreign = graph.namedChildren("foreign", false).getFirst();
            assertEquals("foreign", foreign.modelName());
            assertEquals(Optional.empty(), foreign.knownType());
            assertEquals(List.of("leaves"), foreign.childPaths());
            assertThrows(IllegalStateException.class, foreign::type);
            assertThrows(IllegalStateException.class, foreign::get);
            assertThrows(IllegalStateException.class, foreign::isEmpty);
            assertThrows(IllegalStateException.class, foreign::sequenceNumber);
            assertThrows(IllegalStateException.class, foreign::revisionStateIndex);
            assertThrows(IllegalStateException.class, () -> foreign.filterNodes(ignored -> false).get());
            assertThrows(IllegalStateException.class, () -> Graphs.mapValues(foreign, ignored -> null).get());
            assertThrows(IllegalStateException.class, () -> foreign.apply(new Object()));
            assertEquals("root", foreign.parent().orElseThrow().id());
            assertEquals("root", foreign.ancestor(Root.class).orElseThrow().id());
            assertEquals("root", foreign.root().id());
            assertEquals(0, rejected.get());
            assertThrows(RuntimeException.class, () -> graph.namedChildren("known").getFirst().get());
            assertTrue(rejected.get() > 0, "Known type replay errors remain errors");
            assertThrows(RuntimeException.class,
                         () -> reader.modelRepository().loadGraph("root", Root.class, Graph.Options.DEFAULT));
        }
    }

    @Test
    void traversesUnknownIntermediatesAndBatchesMetadataFrontiers() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            seed(writer);
            catalog(reader, Root.class, KnownChild.class, Leaf.class);
            client.queries.clear();
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals(List.of("leaf"), ids(graph.descendants("children/leaves")));
            assertEquals(List.of("leaf"), ids(graph.descendants("children/leaves", "leaf")));
            assertEquals(List.of("foreign"), ids(graph.descendants("children", "foreign", false)));
            assertEquals(List.of(), graph.namedDescendants("foreign"));
            assertEquals(List.of("foreign"), ids(graph.namedDescendants("foreign", false)));
            assertEquals(List.of("leaf"), ids(graph.namedDescendants("leaf")));
            assertEquals(List.of("leaf"), ids(graph.descendants(Leaf.class)));
            assertEquals(List.of("known", "leaf"), ids(graph.descendants(Object.class)));
            assertTrue(client.queries.stream().allMatch(query -> query.getMaxDepth() == 1));
            assertTrue(client.queries.stream().anyMatch(query -> query.getModelIds().size() == 2));
            assertEquals(0, rejected.get());
        }
    }

    @Test
    void metadataAndLaterValuesStayOnTheFirstSnapshot() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            seed(writer);
            catalog(reader, Root.class, KnownChild.class);
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals(1, graph.namedChildren("known").size());
            long first = graph.stateIndex();
            commit(writer, new CreateKnown("later", "root"));
            commit(writer, new CreateRoot("root", 2));
            assertEquals(1, graph.namedChildren("known").size());
            assertEquals(new Root("root", 1), graph.get());
            assertEquals(first, graph.stateIndex());
            Graph<Root> updated = staged(reader, graph, root -> new Root(root.rootId(), 3));
            assertEquals(first, updated.stateIndex());
            assertEquals(1, updated.namedChildren("known").size());
            assertEquals(new Root("root", 3), updated.get());
            assertEquals(2, Graphs.lazy("root", Root.class, reader.modelRepository()).namedChildren("known").size());
        }
    }

    @Test
    void affixedIdentityPrecedenceAndMissingFallbackRemainMetadataOnly() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            commit(writer, new CreateAffixed("first", "raw-alias"));
            commit(writer, new CreateAffixed("second", "first"));
            for (var entry : Map.of("first", "prefix-first", "raw-alias", "prefix-first",
                                    "absent", "prefix-absent").entrySet()) {
                Graph<Affixed> graph = Graphs.lazy(entry.getKey(), Affixed.class, reader.modelRepository());
                assertEquals(entry.getValue(), graph.id());
                assertTrue(graph.namedChildren("AliasChild").isEmpty());
            }
            assertEquals(0, rejected.get());
        }
    }

    @Test
    void selectedValuesReplayInBatchesWithoutLoadingUnrelatedModels() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            seed(writer);
            for (int i = 0; i < 32; i++) {
                commit(writer, new CreateKnown("child-" + i, "root"));
            }
            catalog(reader, Root.class, KnownChild.class);
            client.eventQueries.clear();
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            assertEquals(33, graph.childModels(KnownChild.class).size());
            List<GetModelEvents> replay = client.eventQueries.stream()
                    .filter(query -> query.getRequests().stream().anyMatch(request -> request.getMaxSize() > 0)).toList();
            assertEquals(1, replay.size(), "Selected values share a batched replay request");
            var replayIds = replay.getFirst().getRequests().stream().map(request -> request.getModelId()).toList();
            assertEquals(33, replayIds.size());
            assertFalse(replayIds.contains("foreign"));
            assertFalse(replayIds.contains("root"));
        }
    }

    @Test
    void currentDocumentModelsNeverSwitchToReplayBecauseTheirMetadataWasPinned() {
        var client = new ObservedClient();
        var rejected = new AtomicInteger();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, rejecting(rejected))) {
            commit(writer, new CreateDocument("document", null));
            commit(writer, new CreateDocument("first", "document"));
            commit(writer, new CreateDocument("second", "document"));
            catalog(reader, Document.class);
            Graph<Document> graph = Graphs.lazy("document", Document.class, reader.modelRepository());
            assertEquals(new Document("document", null), graph.get());
            assertEquals(2, graph.childModels(Document.class).size());
            assertTrue(graph.children(Document.class).getFirst().namedChildren("Document").isEmpty());
            assertEquals(new Document("first", "document"), graph.children(Document.class).getFirst().get());
            Graph<Document> current = Graphs.lazyCurrent("document", Document.class, reader.modelRepository());
            assertEquals(2, current.childModels(Document.class).size());
            assertEquals(2, graph.children().size());
            assertEquals(2, current.children().size());
            Graph<Document> complete = reader.modelRepository().loadGraph("document", Document.class, Graph.Options.DEFAULT);
            assertEquals(2, staged(reader, complete, value -> value).childModels(Document.class).size());
            assertEquals(0, rejected.get());
        }
    }

    @Test
    void aCompanionAliasCannotShadowAnUnrelatedPrimary() {
        var client = new ObservedClient();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            commit(app, new CreateRoot("root", 1));
            afterCommit(app, new CreatePrefixedAlias("other", "root"), () -> {
                assertNull(Fluxzero.loadModel((Object) "root", PrefixedAlias.class).get());
                assertNull(Fluxzero.loadGraph("root", PrefixedAlias.class).get());
                var identityFirst = Fluxzero.loadGraph("root", PrefixedAlias.class);
                assertEquals("details-root", identityFirst.id());
                assertNull(identityFirst.get());
                assertNull(Fluxzero.loadCurrentGraph("root", PrefixedAlias.class).get());
            });
            afterCommit(app, new CreatePrefixedAlias("available", "free"), () -> {
                var expected = new PrefixedAlias("available", "free");
                assertEquals(expected, Fluxzero.loadModel((Object) "free", PrefixedAlias.class).get());
                assertEquals(expected, Fluxzero.loadGraph("free", PrefixedAlias.class).get());
                assertEquals(expected, Fluxzero.loadCurrentGraph("free", PrefixedAlias.class).get());
            });
        }
    }

    @Model(searchable = false) record PrefixedAlias(@EntityId(prefix = "details-") String id, @Alias String alias) {}
    record CreatePrefixedAlias(String id, String alias) {
        @Apply PrefixedAlias apply() { return new PrefixedAlias(id, alias); }
    }

    @Test
    void currentKeepsMissingCanonicalIdentityDespiteNewAliases() {
        var client = new ObservedClient();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            Graph<Aliased> missing = Graphs.lazyCurrent("missing", Aliased.class, app.modelRepository());
            commit(app, new CreateAliased("other", "missing", 1));
            assertEquals("missing", missing.current().id());
            assertTrue(missing.current().isEmpty());
            assertEquals("other", Graphs.lazyCurrent("missing", Aliased.class, app.modelRepository()).id());

            Graph<Aliased> pendingAlias = Graphs.lazyCurrent("pending-alias", Aliased.class, app.modelRepository());
            afterCommit(app, new CreateAliased("pending", "pending-alias", 2), () -> {
                assertEquals("pending-alias", pendingAlias.current().id());
                assertTrue(pendingAlias.current().isEmpty());
                assertEquals("pending", Graphs.lazyCurrent("pending-alias", Aliased.class, app.modelRepository()).id());
            });
            Graph<Aliased> canonical = Graphs.lazyCurrent("pending", Aliased.class, app.modelRepository());
            Graph<Aliased> sameNamespace = Graphs.lazyCurrent(
                    "pending", Aliased.class, app.modelRepository().forNamespace(null));
            afterCommit(app, new CreateAliased("pending", "changed-alias", 3), () -> {
                assertEquals(new Aliased("pending", "changed-alias", 3), canonical.current().get());
                assertEquals(new Aliased("pending", "changed-alias", 3), sameNamespace.current().get());
                assertEquals(new Aliased("pending", "pending-alias", 2), canonical.get());
            });
        }
    }

    @Test
    void mutationDoesNotBorrowAnotherApplicationsPendingRevision() {
        var firstClient = new ObservedClient();
        var otherClient = new ObservedClient();
        try (Fluxzero first = app(firstClient, new JacksonSerializer());
             Fluxzero other = app(otherClient, new JacksonSerializer())) {
            commit(first, new CreateRoot("same", 1));
            commit(other, new CreateRoot("same", 9));
            var result = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<?>>();
            inPendingBatch(other, otherClient, new UpdateRootAndChild("same", 10, "foreign"), () ->
                    result.set(first.apply(fc -> fc.executeModelCommit(new Message(new IncrementOwnedRoot("same", 1))))));
            result.get().join();
            assertEquals(new Root("same", 2), first.modelRepository().load("same", Root.class).get());
            assertEquals(new Root("same", 10), other.modelRepository().load("same", Root.class).get());
        }
    }

    record IncrementOwnedRoot(String rootId, int expected) {
        @Apply Root apply(Root root) {
            assertEquals(expected, root.version());
            return new Root(rootId, root.version() + 1);
        }
    }

    @Test
    void fullExpansionAfterReparentKeepsExistingDescendantsAndSnapshot() {
        var client = new ObservedClient();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            seed(app);
            commit(app, new CreateRoot("other", 1));
            afterCommit(app, new CreateForeign("foreign", "other"), () -> {
                Graph<Root> graph = Graphs.lazy("other", Root.class, app.modelRepository());
                assertEquals(new Root("other", 1), graph.get());
                assertEquals(1, graph.namedChildren("foreign", false).size());
                Graph<Root> updated = graph.stageChanges().update(root -> new Root(root.rootId(), 2));
                assertEquals("foreign", updated.children().getFirst().id());
                assertEquals("leaf", updated.children().getFirst().children().getFirst().id());
                assertEquals(new Root("other", 2), updated.get());
            });
        }
    }

    @Test
    void rootDeletionSuppressesRelationshipsRegardlessOfIdentityReadOrder() {
        for (boolean idFirst : List.of(false, true)) {
            var client = new ObservedClient();
            try (Fluxzero app = app(client, new JacksonSerializer())) {
                commit(app, new CreateAliased("root", "alias", 1));
                commit(app, new CreateAliasChild("child", "root"));
                afterCommit(app, new DeleteAliased("root"), () -> {
                    Graph<Aliased> graph = Graphs.lazy("root", Aliased.class, app.modelRepository());
                    if (idFirst) {
                        assertEquals("root", graph.id());
                    }
                    assertTrue(graph.children(AliasChild.class).isEmpty());
                    assertTrue(graph.isEmpty());
                    assertTrue(graph.children().isEmpty());
                    assertTrue(graph.stream().findFirst().orElseThrow().children(AliasChild.class).isEmpty());
                });
            }
        }
    }

    @Test
    void customMetadataResolverRetainsValueLookupAndMaterializedProjectionsWithoutOptingIn() {
        Entity<Aliased> empty = ImmutableModelRoot.initial("missing", Aliased.class, "rootId", null);
        var value = new java.util.concurrent.atomic.AtomicReference<Entity<Aliased>>(empty);
        var complete = Graphs.materialized(List.of(
                new Graphs.MaterializedNode("missing", Aliased.class, -1, null, () -> null, Map.of()),
                new Graphs.MaterializedNode("child", AliasChild.class, 0, "children", () -> new AliasChild("child", "missing"), Map.of())),
                Aliased.class, 0L, null, null, Map.of(), Map.of());
        ModelGraphResolver resolver = (ModelGraphResolver) Proxy.newProxyInstance(
                ModelGraphResolver.class.getClassLoader(), new Class<?>[]{ModelGraphResolver.class, ModelRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    return switch (method.getName()) {
                        case "loadGraphValue" -> new ModelGraphResolver.Value(value.get(), ModelReadBoundary.at(0L), false);
                        case "loadGraphProjection" -> complete;
                        case "graphStagedValues" -> ModelBatchScope.Snapshot.EMPTY;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
        assertNull(resolver.resolveGraphIdentity("missing", Aliased.class, ModelReadBoundary.current()));
        Graph<Aliased> graph = Graphs.lazy("missing", Aliased.class, (ModelRepository) resolver);
        assertEquals("missing", graph.id());
        assertTrue(graph.isEmpty());
        assertEquals(List.of("child"), ids(graph.children()));
        assertThrows(UnsupportedOperationException.class,
                () -> resolver.loadGraphProjection("missing", Aliased.class, ModelReadBoundary.at(0L), false, empty));
    }

    @Test
    void concurrentIdentityValueAndRelationshipReadsShareOneResolution() throws Exception {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            commit(writer, new CreateAliased("root", "alias", 1));
            commit(writer, new CreateAliasChild("child", "root"));
            catalog(reader, Aliased.class, AliasChild.class);
            Graph<Aliased> graph = Graphs.lazy("alias", Aliased.class, reader.modelRepository());
            var entered = new CompletableFuture<Void>();
            var release = new CompletableFuture<Void>();
            var lookups = new AtomicInteger();
            client.beforeEvents = request -> {
                if (request.getRequests().getFirst().getModelId().equals("alias")) {
                    lookups.incrementAndGet();
                    entered.complete(null);
                    release.join();
                }
            };
            var identity = new CompletableFuture<Object>();
            var value = new CompletableFuture<Object>();
            var children = new CompletableFuture<Object>();
            try {
                Thread.ofVirtual().start(() -> identity.completeAsync(graph::id, Runnable::run));
                entered.get(5, TimeUnit.SECONDS);
                Thread.ofVirtual().start(() -> value.completeAsync(graph::get, Runnable::run));
                Thread.ofVirtual().start(() -> children.completeAsync(() -> ids(graph.children(AliasChild.class)), Runnable::run));
            } finally {
                release.complete(null);
            }
            assertEquals("root", identity.get(5, TimeUnit.SECONDS));
            assertEquals(new Aliased("root", "alias", 1), value.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("child"), children.get(5, TimeUnit.SECONDS));
            assertEquals(1, lookups.get());
        }
    }

    private static void afterCommit(Fluxzero app, Object command, Runnable read) {
        commit(app, command);
        app.execute(fc -> read.run());
    }

    private static void inPendingBatch(Fluxzero app, ObservedClient client, Object command, Runnable read) {
        var gate = new CompletableFuture<Void>();
        client.commitGate = gate;
        try {
            app.apply(fc -> {
                var messages = List.of("producer", "consumer").stream().map(value -> {
                    var message = new DeserializingMessage(new Message(value), io.fluxzero.common.MessageType.COMMAND,
                                                           fc.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        assertFalse(fc.executeModelCommit(new Message(command)).isDone());
                    } else {
                        read.run();
                    }
                });
                return null;
            });
        } finally {
            client.commitGate = null;
            gate.complete(null);
        }
    }

    @Test
    void explicitClassSelectionCanResolvePreviouslyUnknownMetadata() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            seed(writer);
            catalog(reader, Root.class);
            Graph<Root> graph = Graphs.lazy("root", Root.class, reader.modelRepository());
            Graph<?> child = graph.namedChildren("known", false).getFirst();
            assertTrue(child.knownType().isEmpty());
            assertThrows(IllegalStateException.class, child::current);
            assertSame(child, graph.children(KnownChild.class).getFirst());
            assertEquals(Optional.of(KnownChild.class), child.knownType());
            assertEquals(new KnownChild("known", "root"), child.get());
        }
    }

    @Test
    void rejectsIncompatibleTypedRootsAndPreservesMissingParents() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            commit(writer, new CreateRoot("root", 1));
            commit(writer, new CreateForeign("foreign", "missing"));
            catalog(reader, Root.class, Foreign.class);
            Graph<KnownChild> wrong = Graphs.lazy("root", KnownChild.class, reader.modelRepository());
            assertThrows(IllegalStateException.class, () -> wrong.namedChildren("known", false));
            Graph<Foreign> orphan = Graphs.lazy("foreign", Foreign.class, reader.modelRepository());
            assertTrue(orphan.parent().isEmpty());
            assertTrue(orphan.parents().isEmpty());
            assertTrue(orphan.ancestor(Root.class).isEmpty());
        }
    }

    @Test
    void remappedMetadataViewsPreservePathsContextAndDeferredMapping() {
        var client = new ObservedClient();
        try (Fluxzero writer = app(client, new JacksonSerializer());
             Fluxzero reader = app(client, new JacksonSerializer())) {
            seed(writer);
            catalog(reader, Root.class, KnownChild.class);
            Graph<Root> graph = Graphs.remapPaths(Graphs.lazy("root", Root.class, reader.modelRepository()),
                                                java.util.Map.of("children", "items")).withContext("response");
            assertTrue(graph.children("children", false).isEmpty());
            var calls = new AtomicInteger();
            Graph<Root> mapped = Graphs.mapValues(graph, node -> {
                calls.incrementAndGet();
                return node.get();
            });
            Graph<?> child = mapped.children("items", "known").getFirst();
            assertEquals(0, calls.get());
            assertEquals("items", child.relationshipPath());
            assertEquals(Optional.of("response"), child.context(String.class));
            assertEquals(new KnownChild("known", "root"), child.get());
            assertEquals(1, calls.get());
        }
    }

    private static void seed(Fluxzero writer) {
        // Otherwise the cache may reload the committed Models in the background while a test observes event queries.
        awaitCacheTracking(writer);
        commit(writer, new CreateRoot("root", 1));
        commit(writer, new CreateKnown("known", "root"));
        commit(writer, new CreateForeign("foreign", "root"));
        commit(writer, new CreateLeaf("leaf", "foreign"));
    }

    private static List<Object> ids(List<? extends Graph<?>> graphs) {
        return graphs.stream().map(Graph::id).toList();
    }

    private static void catalog(Fluxzero app, Class<?>... types) {
        ((DefaultModelRepository) app.modelRepository()).configureModelTypes(() -> List.of(types));
    }

    private static Fluxzero app(LocalClient client, JacksonSerializer serializer) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().replaceSerializer(serializer).build(client);
    }

    private static JacksonSerializer rejecting(AtomicInteger rejected) {
        return new JacksonSerializer() {
            @Override protected boolean isKnownType(String type) {
                if (type.contains("GraphMetadataNavigationTest$Create")) {
                    rejected.incrementAndGet();
                    return false;
                }
                return super.isKnownType(type);
            }
        };
    }

    /** Changes the Graph in memory: without {@code stageChanges()} the application would store the change. */
    private static <T> Graph<T> staged(Fluxzero reader, Graph<T> graph, UnaryOperator<T> change) {
        return reader.apply(fc -> graph.stageChanges().update(change));
    }

    private static void commit(Fluxzero app, Object command) {
        app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    private static class ObservedClient extends LocalClient {
        final List<GetModelGraph> queries = new CopyOnWriteArrayList<>();
        final List<GetModelEvents> eventQueries = new CopyOnWriteArrayList<>();
        Consumer<CommitModels> beforeCommit = ignored -> {};
        Consumer<GetModelEvents> beforeEvents = ignored -> {};
        CompletableFuture<Void> commitGate;

        ObservedClient() { super(null); }

        @Override protected EventStoreClient createEventStoreClient() {
            EventStoreClient delegate = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(EventStoreClient.class.getClassLoader(),
                    new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("getModelGraph")) {
                            queries.add((GetModelGraph) arguments[0]);
                        }
                        if (method.getName().equals("getModelEvents")) {
                            eventQueries.add((GetModelEvents) arguments[0]);
                            beforeEvents.accept((GetModelEvents) arguments[0]);
                        }
                        if (method.getName().equals("commitModels")) {
                            beforeCommit.accept((CommitModels) arguments[0]);
                            if (commitGate != null) {
                                return commitGate.thenCompose(ignored -> delegate.commitModels((CommitModels) arguments[0]));
                            }
                        }
                        try {
                            return method.invoke(delegate, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Model(searchable = false, name = "root") record Root(@EntityId String rootId, int version) {}
    @Model(searchable = false) record Aliased(@EntityId String rootId, @Alias String alias, int version) {}
    record DeleteAliased(String rootId) { @Apply Aliased apply() { return null; } }
    @Model(searchable = false) record Affixed(@EntityId(prefix = "prefix-") String rootId, @Alias String alias) {}
    record CreateAffixed(String rootId, String alias) {
        @Apply Affixed apply() { return new Affixed(rootId, alias); }
    }
    @Model(searchable = false) record AliasChild(@EntityId String childId, @Parent(Aliased.class) String rootId) {}
    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    record Document(@EntityId String documentId, @Parent(Document.class) String parentId) {}
    record CreateDocument(String documentId, String parentId) {
        @Apply Document apply(@jakarta.annotation.Nullable Document existing) { return new Document(documentId, parentId); }
    }
    record CreateAliased(String rootId, String alias, int version) {
        @Apply Aliased apply(@jakarta.annotation.Nullable Aliased existing) { return new Aliased(rootId, alias, version); }
    }
    record CreateAliasChild(String childId, String rootId) {
        @Apply AliasChild apply() { return new AliasChild(childId, rootId); }
    }
    @Model(searchable = false, name = "known") record KnownChild(@EntityId String childId,
            @Parent(value = Root.class, pathInParent = "children") String rootId) {}
    @Model(searchable = false, name = "foreign") record Foreign(@EntityId String childId,
            @Parent(value = Root.class, pathInParent = "children") String rootId) {}
    @Model(searchable = false, name = "leaf") record Leaf(@EntityId String leafId,
            @Parent(value = Foreign.class, pathInParent = "leaves") String childId) {}
    record CreateRoot(String rootId, int version) { @Apply Root apply(@jakarta.annotation.Nullable Root existing) { return new Root(rootId, version); } }
    record UpdateRootAndChild(String rootId, int version, String childId) {
        @Apply Root root(@jakarta.annotation.Nullable Root existing) { return new Root(rootId, version); }
        @Apply KnownChild child() { return new KnownChild(childId, rootId); }
    }
    record CreateKnown(String childId, String rootId) { @Apply KnownChild apply() { return new KnownChild(childId, rootId); } }
    record CreateForeign(String childId, String rootId) { @Apply Foreign apply(@jakarta.annotation.Nullable Foreign existing) { return new Foreign(childId, rootId); } }
    record CreateLeaf(String leafId, String childId) { @Apply Leaf apply() { return new Leaf(leafId, childId); } }
}
