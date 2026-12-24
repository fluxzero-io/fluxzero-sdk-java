/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.fluxzero.sdk.test.contracts;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.*;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocumentResult;
import io.fluxzero.common.modeling.ModelDocumentProof;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.*;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Same guarded reindex contracts on LocalClient, TestServer and PostgreSQL Runtime. */
public abstract class GraphReindexContract {
    protected abstract Client client(String namespace);

    @ParameterizedTest @EnumSource(GraphProjectionMode.class)
    void reindexBackfillsWithoutChangingHistoryAndSkipsRepeatedEvents(GraphProjectionMode mode) throws Exception {
        Class<?> type = type(mode);
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("reindex-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                ((DefaultModelRepository) fc.modelRepository()).configureModelTypes(() -> List.of(type));
                // Seed the event-only storage envelope independently of current searchable declarations.
                seed(app, type, 1);
                Graph<?> historical = Fluxzero.loadGraph("node", type);
                assertEquals(value(type, 1), historical.get());
                seed(app, type, 2);
                var events = heads(app);
                assertNull(source(app, type).getDocument());
                // A fixed past boundary suffices for an absent source; no host/storage clock comparison is needed.
                long cutoff = 1L;
                Tracker old = Tracker.current.get();
                Tracker.current.set(new Tracker("reindex", MessageType.EVENT, null,
                        ConsumerConfiguration.builder().name("reindex").maxIndexExclusive(cutoff).build(), null));
                try {
                    historical.reindex();
                    if (mode == GraphProjectionMode.AWAIT) {
                        assertEquals(1, Fluxzero.searchGraph(type).match(2, "version").fetchAll().size(),
                                "AWAIT must expose the new projection immediately after reindex");
                    }
                    var written = source(app, type);
                    assertNotNull(written.getModelStorageIndex());
                    assertSource(app, type, written, events, 2);
                    assertTrue(written.getModelStorageIndex() >= cutoff);
                    assertEquals(events.getStreams(), heads(app).getStreams());
                    assertEquals(events.getStateIndex(), heads(app).getStateIndex());
                    for (int i = 0; i < 20; i++) { historical.reindex(); }
                    assertEquals(written.getModelStorageIndex(), source(app, type).getModelStorageIndex());
                    assertEquals(value(type, 1), historical.get());
                    assertEquals(value(type, 1), Fluxzero.loadGraph("node", type).previous().get());
                } finally { Tracker.current.set(old); }
                fc.modelRepository().registerGraphProjection(type, true).join();
                io.fluxzero.common.TimingUtils.retryOnFailure(() -> {
                    assertEquals(1, Fluxzero.searchGraph(type).match(2, "version").fetchAll().size());
                    return null;
                }, io.fluxzero.common.RetryConfiguration.builder().maxRetries(100).delay(Duration.ofMillis(10))
                        .errorTest(failure -> failure instanceof AssertionError).throwOnFailingErrorTest(true).build());
                // An unconditional refresh is safe and parallel calls never change the Model stream.
                CompletableFuture.allOf(java.util.stream.IntStream.range(0, 4).mapToObj(i ->
                        CompletableFuture.runAsync(historical::reindex)).toArray(CompletableFuture[]::new)).join();
                assertEquals(events.getStreams(), heads(app).getStreams());
                assertEquals(events.getStateIndex(), heads(app).getStateIndex());
                long beforeCommit = source(app, type).getModelStorageIndex();
                app.executeModelCommit(new Message(event(type, 3))).join();
                if (mode == GraphProjectionMode.AWAIT) {
                    assertEquals(1, Fluxzero.searchGraph(type).match(3, "version").fetchAll().size(),
                            "AWAIT must expose the new projection immediately after commit");
                }
                var normal = source(app, type);
                var committed = heads(app);
                assertSource(app, type, normal, committed, 3);
                assertNotEquals(events.getStreams().getFirst().getHead(), normal.getModelHead());
                assertTrue(normal.getModelStorageIndex() >= beforeCommit);
                long normalCutoff = normal.getModelStorageIndex();
                awaitPastCutoff(normalCutoff);
                Tracker.current.set(new Tracker("normal", MessageType.EVENT, null,
                        ConsumerConfiguration.builder().name("normal").maxIndexExclusive(normalCutoff).build(), null));
                try {
                    historical.reindex();
                    assertEquals(normal.getModelStorageIndex(), source(app, type).getModelStorageIndex());
                } finally { Tracker.current.set(old); }
                // A later migration boundary must refresh even though the Model's business head is unchanged.
                // Observe a later write in the same source store. Advancing only the SDK clock says nothing
                // about PostgreSQL's storage clock, which may lag behind it.
                app.executeModelCommit(new Message(event(type, "boundary", 1))).join();
                var boundary = Fluxzero.loadGraph("boundary", type);
                long nextCutoff = io.fluxzero.common.TimingUtils.retryOnFailure(() -> {
                    boundary.reindex();
                    long index = source(app, type, "boundary").getModelStorageIndex();
                    assertTrue(index > normal.getModelStorageIndex());
                    return index;
                }, io.fluxzero.common.RetryConfiguration.builder().maxRetries(100).delay(Duration.ofMillis(10))
                        .errorTest(failure -> failure instanceof AssertionError).throwOnFailingErrorTest(true).build());
                awaitPastCutoff(nextCutoff);
                Tracker.current.set(new Tracker("next", MessageType.EVENT, null,
                        ConsumerConfiguration.builder().name("next").maxIndexExclusive(nextCutoff).build(), null));
                try {
                    historical.reindex();
                    var refreshed = source(app, type);
                    assertTrue(refreshed.getModelStorageIndex() >= nextCutoff);
                    assertEquals(normal.getModelHead(), refreshed.getModelHead());
                    assertSource(app, type, refreshed, committed, 3);
                } finally { Tracker.current.set(old); }
                app.modelRepository().deleteModel("node", ModelDeletionCascade.NONE).join();
                historical.reindex();
                assertNull(source(app, type).getDocument());
                return null;
            });
        }
    }

    @ParameterizedTest @EnumSource(GraphProjectionMode.class)
    void rejectsStaleHeadAndUntrustedSourceAndFutureCutoff(GraphProjectionMode mode) {
        Class<?> type = type(mode);
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("reindex-guards-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                ((DefaultModelRepository) fc.modelRepository()).configureModelTypes(() -> List.of(type));
                seed(app, type, 1);
                var graph = Fluxzero.loadGraph("node", type);
                graph.reindex();
                var old = source(app, type);
                seed(app, type, 2);
                var stale = new ReindexModel(old.getDocument(), old.getModelHead(),
                        ModelDocumentProof.of(old.getDocument(), old.getModelHead()), null);
                assertFalse(fc.client().getEventStoreClient().reindexModel(stale).join());
                // A source left behind by an older writer can be refreshed against a newer authoritative head.
                graph.reindex();
                assertSource(app, type, source(app, type), heads(app), 2);
                var trusted = source(app, type);
                assertEquals(2L, trusted.getDocument().getTimestamp());
                var untrusted = new io.fluxzero.common.api.search.SerializedDocument(trusted.getDocument().deserializeDocument()
                        .toBuilder().revision(999).build());
                app.client().getSearchClient().index(List.of(untrusted), Guarantee.STORED, false).join();
                assertThrows(Exception.class, graph::reindex);
                assertEquals(999, app.client().getSearchClient().fetch(new GetDocument("node",
                        untrusted.getCollection())).orElseThrow().getDocument().getRevision());

                Tracker previous = Tracker.current.get();
                Tracker.current.set(new Tracker("future", MessageType.EVENT, null,
                        ConsumerConfiguration.builder().name("future").maxIndexExclusive(Long.MAX_VALUE).build(), null));
                try { assertThrows(IllegalArgumentException.class, graph::reindex); }
                finally { Tracker.current.set(previous); }
                return null;
            });
        }
    }

    @ParameterizedTest @EnumSource(GraphProjectionMode.class)
    void restoresARemovedSourceFromHistory(GraphProjectionMode mode) {
        Class<?> type = type(mode);
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("reindex-removed-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                ((DefaultModelRepository) fc.modelRepository()).configureModelTypes(() -> List.of(type));
                app.executeModelCommit(new Message(event(type, 1))).join();
                app.executeModelCommit(new Message(event(type, 2))).join();
                var removed = source(app, type);
                var events = heads(app);
                String collection = removed.getDocument().getCollection();
                app.client().getSearchClient().delete("node", collection, Guarantee.STORED).join();
                assertFalse(isAttested(app, type), "A removed document may not be attested without an explicit request");
                var stale = new ReindexModel(removed.getDocument(), removed.getModelHead(),
                        ModelDocumentProof.of(removed.getDocument(), removed.getModelHead()), null);
                assertFalse(fc.client().getEventStoreClient().reindexModel(stale).join());

                // The removed source was stored after this cutoff, which may not be mistaken for a completed reindex.
                Tracker previous = Tracker.current.get();
                Tracker.current.set(new Tracker("restore", MessageType.EVENT, null,
                        ConsumerConfiguration.builder().name("restore").maxIndexExclusive(1L).build(), null));
                try { Fluxzero.loadGraph("node", type).reindex(); }
                finally { Tracker.current.set(previous); }
                assertSource(app, type, source(app, type), events, 2);
                assertEquals(removed.getDocument().getTimestamp(), source(app, type).getDocument().getTimestamp());
                assertEquals(1, Fluxzero.search(type).match(2, "version").fetchAll().size());
                if (mode == GraphProjectionMode.AWAIT) {
                    assertEquals(1, Fluxzero.searchGraph(type).match(2, "version").fetchAll().size());
                }
                assertEquals(events.getStreams(), heads(app).getStreams());

                app.executeModelCommit(new Message(event(type, 3))).join();
                assertSource(app, type, source(app, type), heads(app), 3);
                return null;
            });
        }
    }

    @Test
    void removedRootDocumentKeepsItsStoredGraphWithoutBlockingOthers() {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .configureGraphProjectionCompletion(GraphProjectionCompletion.AWAIT)
                .build(client("reindex-root-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                ((DefaultModelRepository) fc.modelRepository()).configureModelTypes(
                        () -> List.of(ReindexAwait.class, ReindexChild.class));
                app.executeModelCommit(new Message(new PutAwait("node", 1))).join();
                app.executeModelCommit(new Message(new PutAwait("other", 1))).join();
                app.executeModelCommit(new Message(new PutChild("child", "node", "before"))).join();
                String collection = source(app, ReindexAwait.class).getDocument().getCollection();
                app.client().getSearchClient().delete("node", collection, Guarantee.STORED).join();

                app.executeModelCommit(new Message(new PutChild("child", "node", "after")))
                        .orTimeout(20, TimeUnit.SECONDS).join();
                app.executeModelCommit(new Message(new PutChild("another", "other", "unrelated")))
                        .orTimeout(20, TimeUnit.SECONDS).join();
                assertEquals(1, graphsWithChild("before"), "The stored Graph is kept while its root has no document");
                assertEquals(1, graphsWithChild("unrelated"));

                Fluxzero.loadGraph("node", ReindexAwait.class).reindex();
                assertEquals(0, graphsWithChild("before"));
                assertEquals(1, graphsWithChild("after"));
                return null;
            });
        }
    }

    @Test
    void removedRootDocumentIsNotReportedAsDeletionToGraphHandlers() throws Exception {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("reindex-handler-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                ((DefaultModelRepository) fc.modelRepository()).configureModelTypes(() -> List.of(ReindexLive.class));
                fc.modelRepository().registerGraphProjection(ReindexLive.class, true).join();
                app.executeModelCommit(new Message(new PutLive("node", 1))).join();
                app.executeModelCommit(new Message(new PutLive("other", 1))).join();
                String graphs = ((DefaultModelRepository) fc.modelRepository())
                        .graphSearchDefinition(ReindexLive.class).orElseThrow().getCollection();
                app.client().getEventStoreClient().awaitModelGraphProjection(new AwaitModelGraphProjection(
                        graphs, heads(app, "other").getStateIndex())).join();
                String collection = source(app, ReindexLive.class).getDocument().getCollection();
                app.client().getSearchClient().delete("node", collection, Guarantee.STORED).join();

                // This handler starts late: the notification about the removed document is still waiting for it.
                LiveGraphHandler handler = new LiveGraphHandler();
                var registration = fc.registerHandlers(handler);
                try {
                    handler.await("other", false);
                    Fluxzero.loadGraph("node", ReindexLive.class).reindex();
                    handler.await("node", false);
                    app.executeModelCommit(new Message(new DeleteLive("node"))).join();
                    handler.await("node", true);
                } finally {
                    registration.cancel();
                }
                return null;
            });
        }
    }

    public static class LiveGraphHandler {
        private final BlockingQueue<Graph<ReindexLive>> graphs = new LinkedBlockingQueue<>();

        @HandleDocument
        void handle(Graph<ReindexLive> graph) {
            graphs.add(graph);
        }

        void await(String id, boolean deleted) throws InterruptedException {
            while (true) {
                Graph<ReindexLive> graph = graphs.poll(20, TimeUnit.SECONDS);
                assertNotNull(graph, "No Graph received for " + id);
                assertTrue(deleted || !graph.isEmpty(), () -> graph.id() + " has not been deleted");
                if (graph.id().equals(id) && graph.isEmpty() == deleted) {
                    return;
                }
            }
        }
    }

    private static int graphsWithChild(String value) {
        return Fluxzero.searchGraph(ReindexAwait.class).match(value, "children/value").fetchAll().size();
    }

    @Test
    void cannotRestoreARemovedDocumentThatHeldTheState() {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("reindex-document-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                app.executeModelCommit(new Message(new PutDocument("node", 1))).join();
                var graph = Fluxzero.loadGraph("node", ReindexDocument.class);
                graph.reindex();
                String collection = source(app, ReindexDocument.class).getDocument().getCollection();
                app.client().getSearchClient().delete("node", collection, Guarantee.STORED).join();
                assertThrows(Exception.class, graph::reindex);
                assertTrue(app.client().getSearchClient().fetch(new GetDocument("node", collection)).isEmpty());
                return null;
            });
        }
    }

    private static boolean isAttested(Fluxzero app, Class<?> type) {
        try {
            return source(app, type).isModelStateVerified();
        } catch (Exception refused) {
            return false;
        }
    }

    private static void assertSource(Fluxzero app, Class<?> type, GetDocumentResult source,
                                     GetModelEventsResult events, int version) {
        assertTrue(source.isModelStateVerified());
        assertNotNull(source.getDocument());
        assertEquals(events.getStreams().getFirst().getHead(), source.getModelHead());
        assertEquals(version - 1L, source.getModelHead().getSequenceNumber());
        assertEquals(value(type, version),
                app.documentStore().getSerializer().fromDocument(source.getDocument(), type));
    }

    private static void awaitPastCutoff(long cutoff) {
        // The public API rejects future cutoffs against the SDK clock. This wait only satisfies that guard
        // when storage is ahead; the tested source write and AWAIT completion are asserted without retries.
        io.fluxzero.common.TimingUtils.retryOnFailure(() -> {
            assertTrue((System.currentTimeMillis() << 16) >= cutoff);
            return null;
        }, io.fluxzero.common.RetryConfiguration.builder().maxRetries(500).delay(Duration.ofMillis(10))
                .errorTest(failure -> failure instanceof AssertionError).throwOnFailingErrorTest(true).build());
    }

    private static GetDocumentResult source(Fluxzero app, Class<?> type) {
        return source(app, type, "node");
    }

    private static GetDocumentResult source(Fluxzero app, Class<?> type, String id) {
        return app.client().getSearchClient().fetchModelDocument(new GetDocument(id,
                EntityMetadata.of(type).modelSourceDocumentCollection("").orElseThrow(), true, true));
    }

    private static GetModelEventsResult heads(Fluxzero app) {
        return heads(app, "node");
    }

    private static GetModelEventsResult heads(Fluxzero app, String id) {
        return app.client().getEventStoreClient().getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest(id, -1L, 100)), ModelReadBoundary.current(), 0));
    }

    private static Object value(Class<?> type, int version) {
        return switch (type.getSimpleName()) {
            case "ReindexLive" -> new ReindexLive("node", version);
            case "ReindexAsync" -> new ReindexAsync("node", version);
            default -> new ReindexAwait("node", version);
        };
    }

    private static Object event(Class<?> type, int version) {
        return event(type, "node", version);
    }

    private static Object event(Class<?> type, String id, int version) {
        return switch (type.getSimpleName()) {
            case "ReindexLive" -> new PutLive(id, version);
            case "ReindexAsync" -> new PutAsync(id, version);
            default -> new PutAwait(id, version);
        };
    }

    private static void seed(Fluxzero app, Class<?> type, int version) {
        Object event = event(type, version);
        var target = ModelCommitTarget.builder().modelId("node").modelType(type.getSimpleName())
                .expectedSequenceNumber((long) version - 2).storeEvent(true).updateState(true)
                .relationships(List.of()).build();
        var result = app.client().getEventStoreClient().commitModels(new CommitModels(UUID.randomUUID().toString(),
                version == 1 ? -1 : heads(app).getStateIndex(), List.of("node"),
                List.of(new ModelCommitStep(new Message(event).serialize(app.serializer()), true, List.of(target))),
                ModelConflictPolicy.RETRY, Guarantee.STORED, false)).join();
        assertTrue(result.isAccepted());
    }

    private static Class<?> type(GraphProjectionMode mode) {
        return switch (mode) { case NONE -> ReindexLive.class; case ASYNC -> ReindexAsync.class; case AWAIT -> ReindexAwait.class; };
    }
    @Model(searchable = true, searchSettings = @SearchSettings(timestampPath = "timestamp")) public record ReindexLive(@EntityId String id, int version) { public java.time.Instant getTimestamp() { return java.time.Instant.ofEpochMilli(version); } }
    @Model(searchable = true, searchSettings = @SearchSettings(timestampPath = "timestamp"), graphProjection = @GraphProjection(mode = GraphProjectionMode.ASYNC))
    public record ReindexAsync(@EntityId String id, int version) { public java.time.Instant getTimestamp() { return java.time.Instant.ofEpochMilli(version); } }
    @Model(searchable = true, searchSettings = @SearchSettings(timestampPath = "timestamp"), graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT))
    public record ReindexAwait(@EntityId String id, int version) { public java.time.Instant getTimestamp() { return java.time.Instant.ofEpochMilli(version); } }
    @Model(searchable = true)
    public record ReindexChild(@EntityId String id,
                               @Parent(value = ReindexAwait.class, pathInParent = "children") String parentId,
                               String value) {}
    public record PutChild(String id, String parentId, String value) {
        @Apply ReindexChild apply(@jakarta.annotation.Nullable ReindexChild previous) {
            return new ReindexChild(id, parentId, value);
        }
    }
    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    public record ReindexDocument(@EntityId String id, int version) {}
    public record PutDocument(String id, int version) {
        @Apply ReindexDocument apply() { return new ReindexDocument(id, version); }
    }
    public record PutLive(String id, int version) {
        @Apply ReindexLive apply(@jakarta.annotation.Nullable ReindexLive previous) { return new ReindexLive(id, version); }
    }
    public record DeleteLive(String id) {
        @Apply ReindexLive apply(ReindexLive previous) { return null; }
    }
    public record PutAsync(String id, int version) {
        @Apply ReindexAsync apply(@jakarta.annotation.Nullable ReindexAsync previous) { return new ReindexAsync(id, version); }
    }
    public record PutAwait(String id, int version) {
        @Apply ReindexAwait apply(@jakarta.annotation.Nullable ReindexAwait previous) { return new ReindexAwait(id, version); }
    }
}
