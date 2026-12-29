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

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.DeleteModel;
import io.fluxzero.common.api.modeling.GetModelChange;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class GraphPinnedReadCostTest {
    private static final ValueId ROOT = new ValueId("root");
    private static final List<ValueId> DEPENDENCIES = List.of(
            new ValueId("first"), new ValueId("second"), new ValueId("third"));
    private static final List<Value> VALUES = List.of(
            new Value(ROOT, 1), new Value(DEPENDENCIES.get(0), 1),
            new Value(DEPENDENCIES.get(1), 1), new Value(DEPENDENCIES.get(2), 1));

    /** Warm snapshot reads retain head validation without replaying unchanged values. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedPinnedReadsReuseUnchangedDependencies(boolean pinned) {
        var client = new ObservedClient();
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder(), client)
                .givenCommands(VALUES.stream().map(v -> new PutValue(v.valueId(), v.revision())).toList())
                .given(fc -> {
                    // Fixture command completion does not wait for the separate Model cache tracker.
                    // Admit the warm values only after its commit page has finished processing.
                    client.awaitTrackerAtHead();
                    clearCache(fc);
                });
        var query = new GetValues(ROOT, DEPENDENCIES, pinned);

        // Warm the same path from an empty SDK cache. No writes occur between reads.
        fixture.whenQuery(query).expectResult((Snapshot result) -> result.values().equals(VALUES))
                .expectNoEvents().expectNoCommands();
        for (int repeat = 0; repeat < 2; repeat++) {
            client.reads.clear();
            fixture.whenQuery(query)
                    .expectResult((Snapshot result) -> {
                        assertEquals(VALUES, result.values());
                        if (pinned) {
                            assertTrue(client.reads.stream()
                                    .filter(r -> r.request().getRequests().stream()
                                            .noneMatch(s -> s.getModelId().equals(ROOT.toString())))
                                    .allMatch(r -> Long.valueOf(result.stateIndex())
                                            .equals(r.request().getBoundary().stateIndex())));
                        }
                        return true;
                    }).expectNoEvents().expectNoCommands();
            // The injected root needs no getModelEvents call in this minimal fixture.
            assertEquals(3, client.reads.size(), () -> "Unexpected storage reads: " + client.reads);
            assertEquals(Map.of("first", 1L,
                               "second", 1L, "third", 1L),
                    client.reads.stream().flatMap(r -> r.request().getRequests().stream())
                            .collect(groupingBy(r -> r.getModelId(), counting())));
            assertEquals(0, client.reads.stream()
                    .mapToInt(r -> r.result().getPayloadCount()).sum());
            long bytes = client.reads.stream().mapToLong(r -> r.result().getBytes()).sum();
            assertEquals(0L, bytes);
        }
    }

    @Test
    void changeHandlersReadTheRetainedPredecessorWithoutReplayingEvents() {
        var client = new ObservedClient();
        var cacheReady = new CompletableFuture<Void>();
        record Change(String consumer, int before, int after, long beforeBoundary) {}
        List<Change> changes = new CopyOnWriteArrayList<>();
        class Observer {
            void observe(Graph<Value> graph) throws Exception {
                cacheReady.get(5, TimeUnit.SECONDS);
                var previous = graph.previous();
                changes.add(new Change(Tracker.current().orElseThrow().getName(),
                        previous.get().revision(), graph.get().revision(), previous.stateIndex()));
            }
        }
        @Consumer(name = "first-event")
        class FirstEvent extends Observer {
            @HandleEvent(allowedClasses = IncrementValue.class)
            void on(Graph<Value> graph) throws Exception { observe(graph); }
        }
        @Consumer(name = "second-event")
        class SecondEvent extends Observer {
            @HandleEvent(allowedClasses = IncrementValue.class)
            void on(Graph<Value> graph) throws Exception { observe(graph); }
        }
        @Consumer(name = "notification")
        class Notification extends Observer {
            @HandleNotification(allowedClasses = IncrementValue.class)
            void on(Graph<Value> graph) throws Exception { observe(graph); }
        }
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder(), client)
                .registerHandlers(new FirstEvent(), new SecondEvent(), new Notification())
                .givenCommands(new PutValue(ROOT, 0), new PutValue(ROOT, 1),
                               new PutValue(ROOT, 2), new PutValue(ROOT, 3),
                               new PutValue(DEPENDENCIES.getFirst(), 1));
        fixture.whenExecuting(fc -> {
            try {
                // Initial command completion does not establish Model-cache tracker completion.
                // Exclude setup replay only after the intended warm predecessor is retained.
                client.awaitTrackerAtHead();
                Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", fc.modelRepository()).orElseThrow();
                Entity<Value> predecessor = cache.get(ROOT.toString());
                assertEquals(3, predecessor.get().revision());
                client.reads.clear();
                fc.commandGateway().sendAndWait(new IncrementValue(ROOT));
                client.awaitTrackerAtHead();
                Entity<Value> root = cache.get(ROOT.toString());
                assertEquals(4, root.get().revision());
                assertEquals(3, root.previous().get().revision());
                assertNull(root.previous().previous());
            } finally {
                cacheReady.complete(null);
            }
        }).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("first-event", "notification", "second-event"),
                changes.stream().map(Change::consumer).sorted().toList());
        long boundary = changes.getFirst().beforeBoundary();
        changes.forEach(change -> assertEquals(new Change(change.consumer(), 3, 4, boundary), change));
        assertEquals(0, client.reads.stream()
                .filter(r -> Long.valueOf(boundary).equals(r.request().getBoundary().stateIndex()))
                .mapToInt(r -> r.result().getPayloadCount()).sum());

        // Evict the predecessor and read the same boundary from durable history.
        fixture.whenExecuting(fc -> {
            clearCache(fc);
            client.reads.clear();
            assertEquals(3, Fluxzero.loadGraph(ROOT).atStateIndex(boundary).get().revision());
        }).expectSuccessfulResult().expectNoErrors();
        assertEquals(4, client.reads.stream().mapToInt(r -> r.result().getPayloadCount()).sum());
    }

    @Test
    void changeHandlerSelectionReadsEachAncestryBoundaryOnce() {
        var client = new ObservedClient();
        record RootChange(String id, boolean hadChild, boolean hasChild) {}
        List<RootChange> changes = new CopyOnWriteArrayList<>();
        @Consumer(name = "graph-observer")
        class GraphObserver {
            @HandleNotification(allowedClasses = PutChild.class)
            void onRoot(Graph<ParentRoot> graph) {
                changes.add(new RootChange(graph.id().toString(),
                        !graph.previous().children().isEmpty(), !graph.children().isEmpty()));
            }

            @HandleNotification(allowedClasses = PutChild.class)
            void onItem(Graph<Item> graph) { throw new AssertionError("Unrelated Item"); }

            @HandleNotification(allowedClasses = PutChild.class)
            void onRelated(Graph<Related> graph) { throw new AssertionError("Unrelated Related"); }

            @HandleNotification(allowedClasses = PutChild.class)
            void onValue(Graph<Value> graph) { throw new AssertionError("Unrelated Value"); }
        }
        TestFixture.createAsync(DefaultFluxzero.builder(), client)
                .registerHandlers(new GraphObserver())
                .givenCommands(new PutParentRoot("old"), new PutParentRoot("new"), new PutChild("child", "old"))
                .whenExecuting(fc -> {
                    changes.clear();
                    client.changeReads.clear();
                    client.graphReads.clear();
                    fc.commandGateway().sendAndWait(new PutChild("child", "new"));
                }).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(new RootChange("new", false, true), new RootChange("old", true, false)), changes);
        var ancestryReads = client.graphReads.stream()
                .filter(request -> request.getDirection() == GetModelGraph.TraversalDirection.ANCESTORS)
                .map(GetModelGraph::getModelIds).toList();
        assertEquals(List.of(1, 2), List.of(client.changeReads.size(), ancestryReads.size()), ancestryReads::toString);
        assertEquals(List.of(List.of("child"), List.of("child")), ancestryReads);
    }

    /** The parents of all Models in a Graph are not read one by one. */
    @Test
    void parentsOfAllModelsInAGraphAreKnownOrReadAtOnce() {
        var client = new ObservedClient();
        TestFixture.createAsync(DefaultFluxzero.builder(), client)
                .givenCommands(new PutParentRoot("root"))
                .givenCommands(IntStream.range(0, 20).mapToObj(i -> new PutChild("child" + i, "root")).toArray())
                .whenExecuting(fc -> {
                    var complete = fc.modelRepository().loadGraph("root", ParentRoot.class, Graph.Options.DEFAULT);
                    var lazy = Fluxzero.loadGraph("root", ParentRoot.class);
                    assertEquals(21, lazy.stream().count());
                    client.graphReads.clear();
                    assertEquals(20, complete.stream().mapToInt(node -> node.parents().size()).sum());
                    assertEquals(0, client.graphReads.size());
                    assertEquals(20, lazy.stream().mapToInt(node -> node.parents().size()).sum());
                    assertTrue(client.graphReads.size() <= 1);
                })
                .expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completeChangeUsesTheHeadsAlreadyReadForRootOnlyChanges(boolean update) {
        var client = new ObservedClient();
        List<String> observedRoots = new CopyOnWriteArrayList<>();
        List<Boolean> previous = new CopyOnWriteArrayList<>();
        @Consumer(name = "root-only-discovery")
        class Observer {
            @HandleNotification(allowedClasses = PutFolder.class)
            void on(Graph<Folder> graph) {
                previous.add(graph.previous() != null);
                observedRoots.add(graph.id().toString());
            }
        }
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder(), client).registerHandlers(new Observer());
        if (update) {
            fixture.whenCommand(new PutFolder("root", null, 0)).expectSuccessfulResult().expectNoErrors();
        }
        observedRoots.clear();
        previous.clear();
        client.reads.clear();
        client.graphReads.clear();
        client.changeReads.clear();
        fixture.whenCommand(new PutFolder("root", null, 1)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("root"), observedRoots);
        assertEquals(List.of(update), previous);
        assertEquals(1, client.changeReads.size());
        assertEquals(update ? 2 : 1, client.graphReads.size());
        assertEquals(0, client.reads.stream().filter(read -> "root-only-discovery".equals(read.consumer())).count());
    }

    @Test
    void changeOfAModelWithoutParentsNeverLooksForAncestors() {
        var client = new ObservedClient();
        List<Integer> observed = new CopyOnWriteArrayList<>();
        class Observer {
            @HandleNotification(allowedClasses = PutValue.class)
            void on(Graph<Value> graph) { observed.add(graph.get().revision()); }
        }
        TestFixture.createAsync(DefaultFluxzero.builder(), client).registerHandlers(new Observer())
                .givenCommands(new PutValue(ROOT, 1)).whenCommand(new PutValue(ROOT, 2))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(1, 2), observed);
        assertEquals(List.of(), List.copyOf(client.graphReads));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameTypeMoveNotifiesTheChangedNodeAndBothAncestors(boolean sharedAncestor) {
        var client = new ObservedClient();
        record Membership(String root, List<String> before, List<String> after) {}
        List<Membership> notifications = new CopyOnWriteArrayList<>();
        @Consumer(name = "same-type-graph-changes")
        class Observer {
            @HandleNotification(allowedClasses = MoveRelated.class)
            void on(Graph<Related> graph) {
                notifications.add(new Membership(graph.id().toString(),
                        graph.previous().children().stream().map(child -> child.id().toString()).sorted().toList(),
                        graph.children().stream().map(child -> child.id().toString()).sorted().toList()));
            }
        }
        TestFixture.createAsync(DefaultFluxzero.builder(), client)
                .registerHandlers(new Observer())
                .givenCommands(new PutRelated("top", null),
                               new PutRelated("old", sharedAncestor ? "top" : null),
                               new PutRelated("new", sharedAncestor ? "top" : null),
                               new PutRelated("child", "old"))
                .whenCommand(new MoveRelated("child", "new"))
                .expectSuccessfulResult().expectNoErrors();
        var expected = new ArrayList<>(List.of(new Membership("child", List.of(), List.of()),
                new Membership("new", List.of(), List.of("child")),
                new Membership("old", List.of("child"), List.of())));
        if (sharedAncestor) {
            expected.add(new Membership("top", List.of("new", "old"), List.of("new", "old")));
        }
        assertEquals(expected, notifications.stream().sorted(java.util.Comparator.comparing(Membership::root)).toList());
    }

    @Model(searchable = false, cached = false)
    record Folder(@EntityId String folderId, @Parent(value = Folder.class, pathInParent = "folders") String parentId,
                  int revision) {}

    record PutFolder(String folderId, String parentId, int revision) {
        @Apply Folder apply(@jakarta.annotation.Nullable Folder previous) { return new Folder(folderId, parentId, revision); }
    }

    record MoveRelated(String id, String parentId) {
        @Apply Related apply(Related previous) { return new Related(id, parentId); }
    }

    @Test
    void pinnedValuesShareRetainedRevisionsAcrossGraphReadPaths() throws Exception {
        var client = new ObservedClient();
        try (Fluxzero app = app(client)) {
            commit(app, new PutItem("parent", null, "p", 0));
            commit(app, new PutItem("child", "parent", "alias", 1));
            client.awaitTrackerAtHead();
            long first = app.apply(fc -> Fluxzero.loadCurrentGraph("child", Item.class).stateIndex());
            commit(app, new PutItem("child", "parent", "alias", 2));
            client.awaitTrackerAtHead();
            long second = app.apply(fc -> Fluxzero.loadCurrentGraph("child", Item.class).stateIndex());
            var resolver = (ModelGraphResolver) app.modelRepository();
            client.reads.clear();
            var creation = resolver.resolveGraphIdentity("child", true, Object.class, ModelReadBoundary.at(first).asBefore());
            var empty = creation.entity().get();
            assertTrue(empty.isEmpty());
            assertEquals(Item.class, empty.type());
            assertEquals("id", empty.idProperty());
            assertEquals(0, client.reads.stream().mapToInt(r -> r.result().getPayloadCount()).sum());

            var expected = new Item("child", "parent", "alias", 1);
            Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", app.modelRepository()).orElseThrow();
            for (var boundary : List.of(ModelReadBoundary.at(first), ModelReadBoundary.at(second).asBefore())) {
                if (boundary.before()) {
                    // Only the value before the selected change is resident.
                    Entity<Item> latest = cache.get("child");
                    cache.put("child", latest.previous());
                }
                client.reads.clear();
                var value = resolver.loadGraphValue("alias", false, Item.class, boundary);
                assertEquals(expected, value.entity().get());
                assertEquals(boundary.stateIndex(), value.boundary().stateIndex());
                var batch = resolver.loadGraphValues(Map.of("parent", Item.class, "child", Item.class),
                        boundary, Map.of(), true);
                assertEquals(expected, batch.get("child").get());
                assertEquals(0, ((Item) batch.get("parent").get()).version());
                var relations = resolver.loadGraphRelations(List.of("parent"), ModelRelationshipRead.Direction.CHILDREN,
                        boundary, Map.of(), true);
                assertEquals(expected, relations.models().get("child").entity().get().get());
                var projection = resolver.loadGraphProjection("parent", Item.class, boundary, true);
                assertEquals(expected, projection.children(Item.class).getFirst().get());
                assertEquals(0, client.reads.stream().mapToInt(r -> r.result().getPayloadCount()).sum());
            }

            // The parent remains resident. Only the evicted child needs replay.
            cache.remove("child");
            client.reads.clear();
            var mixed = resolver.loadGraphValues(Map.of("parent", Item.class, "child", Item.class),
                    ModelReadBoundary.at(first), Map.of(), true);
            assertEquals(expected, mixed.get("child").get());
            assertEquals(0, ((Item) mixed.get("parent").get()).version());
            assertEquals(List.of("child"), client.reads.stream().filter(r -> r.result().getPayloadCount() > 0)
                    .flatMap(r -> r.request().getRequests().stream()).map(r -> r.getModelId()).toList());
        }
    }

    @Test
    void exclusiveReadReconstructsAnIntermediateRevisionMissingFromTheRetainedChain() throws Exception {
        var client = new ObservedClient();
        try (Fluxzero app = app(client)) {
            Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", app.modelRepository()).orElseThrow();
            commit(app, new PutValue(ROOT, 0));
            client.awaitTrackerAtHead();
            Entity<Value> first = cache.get(ROOT.toString());
            commit(app, new PutValue(ROOT, 1));
            commit(app, new PutValue(ROOT, 2));
            client.awaitTrackerAtHead();
            ImmutableModelRoot<Value> latest = cache.get(ROOT.toString());
            cache.put(ROOT.toString(), latest.withPrevious(first));

            var resolver = (ModelGraphResolver) app.modelRepository();
            var before = ModelReadBoundary.at(latest.stateIndex()).asBefore();
            client.reads.clear();
            assertEquals(new Value(ROOT, 1), resolver.loadGraphProjection(ROOT.toString(), Value.class, before, true).get());
            assertTrue(client.reads.stream().anyMatch(r -> r.result().getPayloadCount() > 0));
        }
    }

    @Model(searchable = false)
    record Item(@EntityId String id, @Parent(value = Item.class, pathInParent = "children") String parentId,
                @Alias String alias, int version) {}

    record PutItem(String id, String parentId, String alias, int version) {
        @Apply Item apply(@jakarta.annotation.Nullable Item before) { return new Item(id, parentId, alias, version); }
    }

    @Test
    void olderSnapshotCannotReplaceANewerCachedRevision() throws Exception {
        var client = new ObservedClient();
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(ROOT, 1));
            client.awaitTrackerAtHead();
            long first = app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT).stateIndex());
            clearCache(app);
            assertEquals(1, app.apply(fc -> Fluxzero.loadGraph(ROOT).atStateIndex(first).get()).revision());
            commit(app, new PutValue(ROOT, 2));
            client.awaitTrackerAtHead();
            Value current = app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT).get());
            for (int repeat = 0; repeat < 2; repeat++) {
                assertEquals(1, app.apply(fc -> Fluxzero.loadGraph(ROOT).atStateIndex(first).get()).revision());
                assertSame(current, app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT).get()));
            }
            Graph<Value> latest = app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT));
            assertEquals(1, latest.previous().get().revision());
            clearCache(app);
            assertEquals(1, app.apply(fc -> Fluxzero.loadGraph(ROOT).atStateIndex(first).get()).revision());
            assertEquals(2, app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT).get()).revision());
        }
    }

    @Test
    void unchangedCachedValueRetainsTheRequestedRelationshipSnapshot() throws Exception {
        var client = new ObservedClient();
        try (Fluxzero app = app(client)) {
            commit(app, new PutRelated("parent", null));
            client.awaitTrackerAtHead();
            long first = app.apply(fc -> Fluxzero.loadCurrentGraph("parent", Related.class).stateIndex());
            clearCache(app);
            Related value = app.apply(fc -> Fluxzero.loadGraph("parent", Related.class).atStateIndex(first).get());
            commit(app, new PutRelated("child", "parent"));
            client.awaitTrackerAtHead();
            long second = app.apply(fc -> Fluxzero.loadCurrentGraph("parent", Related.class).stateIndex());

            Graph<Related> old = app.apply(fc -> Fluxzero.loadGraph("parent", Related.class).atStateIndex(first));
            Graph<Related> fresh = app.apply(fc -> Fluxzero.loadGraph("parent", Related.class).atStateIndex(second));
            assertSame(value, old.get());
            assertSame(value, fresh.get());
            assertEquals(first, old.stateIndex());
            assertEquals(second, fresh.stateIndex());
            assertTrue(old.children().isEmpty());
            assertEquals(List.of("child"), fresh.children(Related.class).stream().map(Graph::id).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalReadsHonorBothCacheOptOuts(boolean applicationOptOut) throws Exception {
        var client = new ObservedClient();
        var builder = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook();
        if (applicationOptOut) { builder.disableAutomaticModelCaching(); }
        try (Fluxzero app = builder.build(client)) {
            Class<?> type = applicationOptOut ? Value.class : Uncached.class;
            commit(app, applicationOptOut ? new PutValue(ROOT, 1) : new PutUncached(ROOT.toString()));
            long boundary = app.apply(fc -> Fluxzero.loadCurrentGraph(ROOT.toString(), type).stateIndex());
            clearCache(app);
            for (int repeat = 0; repeat < 2; repeat++) {
                client.reads.clear();
                Object value = app.apply(fc -> Fluxzero.loadGraph(ROOT.toString(), type).atStateIndex(boundary).get());
                assertNotNull(value);
                assertEquals(1, client.reads.stream().mapToInt(r -> r.result().getPayloadCount()).sum());
            }
        }
    }

    @Test
    void historicalCacheDoesNotCrossNamespacesOrHideErasure() throws Exception {
        LocalClient client = LocalClient.newInstance();
        try (Fluxzero writer = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client.forNamespace("blue"));
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                     .build(client.forNamespace("red"));
             Fluxzero app = app(client)) {
            var blue = app.modelRepository().forNamespace("blue");
            var red = app.modelRepository().forNamespace("red");
            commit(writer, new PutValue(ROOT, 1));
            commit(other, new PutValue(ROOT, 9));
            long blueBoundary = Graphs.lazyCurrent(ROOT, Value.class, blue).stateIndex();
            long redBoundary = Graphs.lazyCurrent(ROOT, Value.class, red).stateIndex();
            clearCache(app);
            for (int repeat = 0; repeat < 2; repeat++) {
                assertEquals(1, Graphs.lazy(ROOT, Value.class, blue).atStateIndex(blueBoundary).get().revision());
                assertEquals(9, Graphs.lazy(ROOT, Value.class, red).atStateIndex(redBoundary).get().revision());
            }
            writer.modelRepository().deleteModel(ROOT.toString(), ModelDeletionCascade.NONE).join();
            assertNull(Graphs.lazy(ROOT, Value.class, blue).atStateIndex(blueBoundary).get());
            assertEquals(9, Graphs.lazy(ROOT, Value.class, red).atStateIndex(redBoundary).get().revision());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"current", "historical", "batch"})
    void replayReusesAProvenModelAcrossManyDifferentEventBoundaries(String read) throws Exception {
        var client = new ObservedClient();
        client.outcomes = false;
        ValueId log = ROOT;
        ValueId dependency = DEPENDENCIES.getFirst();
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(dependency, 1));
            for (int revision = 0; revision < 256; revision++) {
                commit(app, new AppendObservation(log, dependency));
            }
            client.awaitTrackerAtHead();
            Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", app.modelRepository()).orElseThrow();
            assertNotNull(cache.get(dependency.toString()));
            Entity<Value> cachedLog = cache.get(log.toString());
            long stateIndex = ((ModelRoot<?>) cachedLog).stateIndex();
            cache.remove(log.toString());
            client.reads.clear();

            int revision = app.apply(fc -> switch (read) {
                case "historical" -> Fluxzero.loadGraph(log).atStateIndex(stateIndex).get().revision();
                case "batch" -> fc.modelRepository().loadAll(List.of(log), Value.class).getFirst().get().revision();
                default -> Fluxzero.loadModel(log).get().revision();
            });
            assertEquals(256, revision);
            assertEquals(0, client.reads.stream().filter(request -> request.request().getRequests().stream()
                    .anyMatch(stream -> stream.getModelId().equals(dependency.toString()))).count());
            assertEquals(read.equals("historical") ? 1L : 0L, client.reads.stream()
                    .filter(request -> request.request().getRequests().isEmpty()).count());
        }
    }

    /** Rebuilding a Model from updates that read all its siblings must not rebuild those siblings for every update. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayAppliesUpdatesThatReadAllSiblingsALimitedNumberOfTimes(boolean includeRoot) {
        int updates = 300;
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(ROOT, 0));
            for (int i = 0; i < Shift.CHILDREN; i++) { commit(app, new PutSibling("sibling" + i, ROOT, i)); }
            for (int i = 0; i < updates; i++) { commit(app, new Shift(ROOT, includeRoot)); }
        }
        Shift.applies.set(0);
        try (Fluxzero app = app(client)) {
            // Every update gives each sibling the value of the next one plus one, so a wrong state changes the outcome.
            assertEquals(updates % Shift.CHILDREN + updates,
                         app.<Integer>apply(fc -> Fluxzero.loadModel("sibling0", Sibling.class).get().value()));
        }
        // Every Model needs each update twice at most, also when its events span several pages.
        assertTrue(Shift.applies.get() <= 2 * (Shift.CHILDREN + 1) * updates, () -> Shift.applies + " applies");
    }

    /** What a rebuild reads for its applies stays cached, so later updates do not rebuild the siblings again. */
    @Test
    void updatesThatLoadTheirSiblingsContinueFromCachedStates() {
        int updates = 200;
        try (Fluxzero app = app(LocalClient.newInstance(null))) {
            commit(app, new PutValue(ROOT, 0));
            for (int i = 0; i < Shift.CHILDREN; i++) { commit(app, new PutSibling("sibling" + i, ROOT, i)); }
            CountSiblings.applies.set(new AtomicInteger());
            for (int i = 0; i < updates; i++) { commit(app, new CountSiblings("sibling" + i % Shift.CHILDREN, ROOT)); }
            assertTrue(CountSiblings.applies.get().get() <= 5 * updates, () -> CountSiblings.applies.get() + " applies");
        } finally {
            CountSiblings.applies.remove();
        }
    }

    /** The same holds for later updates of a commit, whose siblings may have changed earlier in that commit. */
    @ParameterizedTest
    @ValueSource(ints = {1, 40})
    void replayAppliesLaterUpdatesThatLoadAllSiblingsALimitedNumberOfTimes(int updatesPerCommit) {
        int commits = 120 / updatesPerCommit, updates = commits * updatesPerCommit;
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(ROOT, 0));
            for (int i = 0; i < Shift.CHILDREN; i++) { commit(app, new PutSibling("sibling" + i, ROOT, i)); }
            for (int i = 0; i < commits; i++) { commit(app, new ShiftLater(ROOT, i, updatesPerCommit)); }
        }
        ShiftLoaded.applies.set(0);
        ShiftLoaded.limit = 2 * (Shift.CHILDREN + 1) * updates;
        try (Fluxzero app = app(client)) {
            assertEquals(updates % Shift.CHILDREN + updates,
                         app.<Integer>apply(fc -> Fluxzero.loadModel("sibling0", Sibling.class).get().value()));
        } finally {
            ShiftLoaded.limit = Integer.MAX_VALUE;
        }
    }

    @Test
    void replayCannotUseACachedDependencyNewerThanItsEvent() throws Exception {
        var client = new ObservedClient();
        ValueId dependency = DEPENDENCIES.getFirst();
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(dependency, 1));
            commit(app, new AppendObservation(ROOT, dependency));
            commit(app, new PutValue(dependency, 99));
            client.awaitTrackerAtHead();
            Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", app.modelRepository()).orElseThrow();
            Entity<Value> cached = cache.get(dependency.toString());
            assertEquals(99, cached.get().revision());
            cache.remove(ROOT.toString());

            assertEquals(1, app.apply(fc -> Fluxzero.loadModel(ROOT).get().revision()).intValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayDoesNotReturnErasedDependenciesWhileTheTrackerIsBehind(boolean historicalRead) throws Exception {
        var client = new ObservedClient();
        client.outcomes = false;
        ValueId dependency = DEPENDENCIES.getFirst();
        try (Fluxzero app = app(client)) {
            commit(app, new PutValue(dependency, 1));
            commit(app, new AppendObservation(ROOT, dependency));
            client.awaitTrackerAtHead();
            Cache cache = ReflectionUtils.<Cache>getFieldValue("modelCache", app.modelRepository()).orElseThrow();
            Entity<Value> log = cache.get(ROOT.toString());
            long recordedBoundary = ((ModelRoot<?>) log).stateIndex();
            cache.remove(ROOT.toString());
            var releaseUpdates = new CompletableFuture<Void>();
            client.releaseUpdates = releaseUpdates;
            try {
                // Erase from a separate storage caller, without the reader's local invalidation.
                client.storageDelegate.deleteModel(DeleteModel.builder().deletionId("erase-source")
                        .modelId(dependency.toString()).cascade(ModelDeletionCascade.NONE).maxModels(1).build()).join();
                assertNotNull(cache.get(dependency.toString()));

                int observations = app.apply(fc -> historicalRead
                        ? Fluxzero.loadGraph(ROOT).atStateIndex(recordedBoundary).get().revision()
                        : Fluxzero.loadModel(ROOT).get().revision());
                assertEquals(0, observations);
            } finally {
                releaseUpdates.complete(null);
            }
        }
    }

    record AppendObservation(ValueId valueId, ValueId source) {
        @Apply Value append(@jakarta.annotation.Nullable Value before) {
            Value observed = Fluxzero.loadModel(source).get();
            return new Value(valueId, (before == null ? 0 : before.revision()) + (observed == null ? 0 : observed.revision()));
        }
    }

    private static Fluxzero app(LocalClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    private static void clearCache(Fluxzero app) throws Exception {
        var cleared = new CompletableFuture<Void>();
        // The default cache notifies its listeners asynchronously. A delayed clear notification can
        // invalidate a newly warmed Model revision, so observe completion before measuring reuse.
        var registration = app.cache().registerEvictionListener(event -> {
            if (event.getId() == null && event.getReason() == io.fluxzero.common.caching.CacheEviction.Reason.manual) {
                cleared.complete(null);
            }
        });
        try {
            app.cache().clear();
            cleared.get(5, TimeUnit.SECONDS);
        } finally {
            registration.cancel();
        }
    }

    private static void commit(Fluxzero app, Object command) {
        app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    @Model(searchable = false)
    record Related(@EntityId String id, @Parent(value = Related.class, pathInParent = "children") String parentId) {}

    record PutRelated(String id, String parentId) {
        @Apply Related apply() { return new Related(id, parentId); }
    }

    @Model(searchable = false, cached = false)
    record Uncached(@EntityId String id) {}

    record PutUncached(String id) {
        @Apply Uncached apply() { return new Uncached(id); }
    }

    record GetValues(ValueId valueId, List<ValueId> dependencies, boolean pinned) {
        @HandleQuery
        Snapshot handle(Graph<Value> root) {
            var values = new ArrayList<Value>();
            values.add(root.get());
            long stateIndex = root.stateIndex();
            for (ValueId id : dependencies) {
                values.add(pinned ? Fluxzero.loadGraph(id).atStateIndex(stateIndex).get()
                                  : Fluxzero.loadCurrentGraph(id).get());
            }
            return new Snapshot(stateIndex, values);
        }
    }

    record Snapshot(long stateIndex, List<Value> values) {}

    @Model(searchable = false, cachingDepth = 1)
    record Value(@EntityId ValueId valueId, int revision) {}

    static final class ValueId extends Id<Value> {
        ValueId(String id) { super(id); }
    }

    record PutValue(ValueId valueId, int revision) {
        @Apply
        Value apply(@jakarta.annotation.Nullable Value before) { return new Value(valueId, revision); }
    }

    record IncrementValue(ValueId valueId) {
        @Apply Value apply(Value before) { return new Value(valueId, before.revision() + 1); }
    }

    @Model(searchable = false)
    record ParentRoot(@EntityId String id) {}

    record PutParentRoot(String id) {
        @Apply ParentRoot apply() { return new ParentRoot(id); }
    }

    @Model(searchable = false)
    record Child(@EntityId String id, @Parent(value = ParentRoot.class, pathInParent = "children") String parent) {}

    record PutChild(String id, String parent) {
        @Apply Child apply(@jakarta.annotation.Nullable Child previous) { return new Child(id, parent); }
    }

    record Read(GetModelEvents request, GetModelEventsResult.Metric result, String consumer) {}

    /** Observes real in-memory storage; model responses are never synthesized. */
    @Model(searchable = false)
    record Sibling(@EntityId String siblingId, @Parent ValueId parentId, int value) {
    }

    record PutSibling(String siblingId, ValueId parentId, int value) {
        @Apply
        Sibling apply() {
            return new Sibling(siblingId, parentId, value);
        }
    }

    record Shift(ValueId valueId, boolean includeRoot) {
        static final int CHILDREN = 3;
        static final AtomicInteger applies = new AtomicInteger();

        @Apply
        List<Object> apply(Graph<Value> root) {
            applies.incrementAndGet();
            Map<String, Sibling> siblings = new HashMap<>();
            root.childModels(Sibling.class).forEach(sibling -> siblings.put(sibling.siblingId(), sibling));
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < CHILDREN; i++) {
                result.add(new Sibling("sibling" + i, valueId, siblings.get("sibling" + (i + 1) % CHILDREN).value() + 1));
            }
            if (includeRoot) { result.add(new Value(valueId, root.get().revision() + 1)); }
            return result;
        }
    }

    record CountSiblings(String siblingId, ValueId rootId) {
        /** Only the thread that updates counts: the cache also refreshes in the background. */
        static final ThreadLocal<AtomicInteger> applies = new ThreadLocal<>();

        @Apply
        Sibling apply(Sibling sibling) {
            if (applies.get() != null) { applies.get().incrementAndGet(); }
            return new Sibling(siblingId, sibling.parentId(),
                               Fluxzero.loadGraph(rootId).childModels(Sibling.class).size() + sibling.value());
        }
    }

    record ShiftLater(ValueId valueId, int revision, int updates) {
        @InterceptApply
        List<Object> split() {
            List<Object> result = new ArrayList<>(List.of(new PutValue(valueId, revision)));
            for (int i = 0; i < updates; i++) { result.add(new ShiftLoaded(valueId)); }
            return result;
        }
    }

    record ShiftLoaded(ValueId valueId) {
        static final AtomicInteger applies = new AtomicInteger();
        static volatile int limit = Integer.MAX_VALUE;

        @Apply
        List<Object> apply() {
            if (applies.incrementAndGet() > limit) { throw new IllegalStateException("Applied more than " + limit + " times"); }
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < Shift.CHILDREN; i++) {
                Sibling next = Fluxzero.loadModel("sibling" + (i + 1) % Shift.CHILDREN, Sibling.class).get();
                result.add(new Sibling("sibling" + i, valueId, next.value() + 1));
            }
            return result;
        }
    }

    private static final class ObservedClient extends LocalClient {
        final List<Read> reads = new CopyOnWriteArrayList<>();
        /** Whether events keep the outcome of their applies, unlike those of an older SDK or Runtime. */
        volatile boolean outcomes = true;
        final List<GetModelChange> changeReads = new CopyOnWriteArrayList<>();
        final List<GetModelGraph> graphReads = new CopyOnWriteArrayList<>();
        private final BlockingQueue<TrackModelUpdates> trackingRequests = new LinkedBlockingQueue<>();
        private EventStoreClient storageDelegate;
        private volatile CompletableFuture<Void> releaseUpdates;

        ObservedClient() { super(null); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            storageDelegate = storage;
            EventStoreClient observed = mock(EventStoreClient.class, delegatesTo(storage));
            doAnswer(invocation -> {
                GetModelEvents request = invocation.getArgument(0);
                GetModelEventsResult result = storage.getModelEvents(request);
                reads.add(new Read(request, result.toMetric(), Tracker.current().map(Tracker::getName).orElse(null)));
                return result;
            }).when(observed).getModelEvents(any());
            doAnswer(invocation -> {
                GetModelChange request = invocation.getArgument(0);
                changeReads.add(request);
                return storage.getModelChange(request);
            }).when(observed).getModelChange(any());
            doAnswer(invocation -> {
                CommitModels commit = invocation.getArgument(0);
                return storage.commitModels(outcomes ? commit : commit.withoutOutcomes());
            }).when(observed).commitModels(any());
            doAnswer(invocation -> {
                GetModelGraph request = invocation.getArgument(0);
                graphReads.add(request);
                return storage.getModelGraph(request);
            }).when(observed).getModelGraph(any());
            doAnswer(invocation -> {
                TrackModelUpdates request = invocation.getArgument(0);
                if (request.getMaxWaitMillis() <= 0) { return storage.trackModelUpdates(request); }
                trackingRequests.add(request);
                return storage.trackModelUpdates(request).thenCompose(page -> {
                    var release = releaseUpdates;
                    return release == null ? CompletableFuture.completedFuture(page) : release.thenApply(ignored -> page);
                });
            }).when(observed).trackModelUpdates(any());
            return observed;
        }

        private void awaitTrackerAtHead() throws Exception {
            // This real zero-wait read establishes the durable setup boundary, not tracker readiness.
            long boundary = storageDelegate.trackModelUpdates(new TrackModelUpdates(-1L, 1, 0L))
                    .get(5, TimeUnit.SECONDS).getCurrentStateIndex();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (;;) {
                // The tracker issues its next long poll only after publishing the previous page's cursor
                // and completing its processingPage future. Bootstrap completion alone proves neither.
                long remaining = deadline - System.nanoTime();
                assertTrue(remaining > 0, "The Model cache tracker did not reach setup boundary " + boundary);
                TrackModelUpdates request = trackingRequests.poll(remaining, TimeUnit.NANOSECONDS);
                assertNotNull(request, "The Model cache tracker did not reach setup boundary " + boundary);
                if (request.getLastStateIndex() >= boundary) { return; }
            }
        }
    }
}
