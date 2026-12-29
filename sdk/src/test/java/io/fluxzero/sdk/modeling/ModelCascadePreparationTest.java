/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.GetModelGraphResult;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class ModelCascadePreparationTest {

    @ParameterizedTest
    @CsvSource({"1,50", "11,1", "35,1"})
    void cascadeMetadataRequestsDoNotGrowWithDepth(int depth, int width) {
        CountingClient client = new CountingClient();
        try (Fluxzero app = application(client)) {
            app.registerHandlers(ModelCascadePreparationBenchmark.TreeNode.class);
            commit(app, new PutRoot("root", true));
            commit(app, new CreateScratch("scratch"));
            commit(app, new ModelCascadePreparationBenchmark.SeedTree("scratch", width, depth, 0, false));
            app.cache().clear();
            client.reset();
            commit(app, new Complete("scratch", "root", "receipt", false));
            assertEquals(2, client.graphRequests.size());
            assertEquals(1, client.eventCount.get(), "Only the ordinary event-sourced Apply input needs event history");
            assertEquals(1, client.commits.size());
            app.cache().clear();
            app.apply(fc -> {
                for (int branch = 0; branch < width; branch++) {
                    for (int level = 0; level < depth; level++) {
                        assertNull(Fluxzero.loadModel("scratch/" + branch + "/" + level,
                                                      ModelCascadePreparationBenchmark.TreeNode.class).get());
                    }
                }
                return null;
            });
        }
    }

    @Test
    void pendingCascadeReleasesChildAliasesForTheNextBatchCommand() {
        CountingClient client = new CountingClient();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        AtomicReference<CompletableFuture<?>> deletion = new AtomicReference<>(), creation = new AtomicReference<>();
        try (Fluxzero app = application(client)) {
            app.registerHandlers(AliasedChild.class);
            commit(app, new PutBranch("root", null, null));
            commit(app, new PutBranch("retained", null, null));
            commit(app, new PutAliasedChild("old-child", "root", "shared-alias"));
            app.cache().clear();
            app.apply(fc -> {
                var messages = List.of(new Message(new DeleteBranch("root")),
                        new Message(new PutAliasedChild("new-child", "retained", "shared-alias"))).stream().map(command -> {
                    var message = new DeserializingMessage(command, io.fluxzero.common.MessageType.COMMAND, fc.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        client.commitGate = gate;
                        deletion.set(fc.executeModelCommit(message.toMessage()));
                        client.commitGate = null;
                        assertFalse(deletion.get().isDone());
                    } else {
                        try {
                            assertTrue(Fluxzero.loadModel("shared-alias", AliasedChild.class).isEmpty(),
                                       "The pending cascade must release its child's alias in the batch view");
                            creation.set(fc.executeModelCommit(message.toMessage()));
                        }
                        finally { gate.complete(null); }
                    }
                });
                return null;
            });
            deletion.get().join();
            creation.get().join();
            app.cache().clear();
            app.apply(fc -> {
                assertEquals(new AliasedChild("new-child", "retained", "shared-alias"),
                        Fluxzero.loadModel("shared-alias", AliasedChild.class).get());
                assertTrue(Fluxzero.loadModel("old-child", AliasedChild.class).isEmpty());
                return null;
            });
        } finally { gate.complete(null); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFinalMoveBackIntoTheCascadeRetainsChildrenHiddenByAnEarlierPendingMove(boolean initiallyInside) {
        CountingClient client = new CountingClient();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        AtomicReference<CompletableFuture<?>> move = new AtomicReference<>(), deletion = new AtomicReference<>();
        try (Fluxzero app = application(client)) {
            app.registerHandlers(Branch.class);
            commit(app, new PutBranch("deleted", null, null));
            commit(app, new PutBranch("retained", null, null));
            commit(app, new PutBranch("child", initiallyInside ? "deleted" : "retained", null));
            commit(app, new PutBranch("grandchild", "child", null));
            app.apply(fc -> {
                var messages = List.of("move", "delete").stream().map(value -> {
                    var message = new DeserializingMessage(new Message(value), io.fluxzero.common.MessageType.COMMAND,
                                                           fc.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        client.commitGate = gate;
                        move.set(fc.executeModelCommit(new Message(new PutBranch("child",
                                initiallyInside ? "retained" : "deleted", null))));
                        client.commitGate = null;
                        assertFalse(move.get().isDone());
                    } else {
                        try {
                            deletion.set(fc.executeModelCommit(new Message(new MoveThenDelete("deleted", "child"))));
                            assertFalse(deletion.get().isDone());
                            assertNull(Fluxzero.loadModel("grandchild", Branch.class).get(),
                                       "The provisional cascade must include descendants hidden by the earlier move");
                        } finally {
                            gate.complete(null);
                        }
                    }
                });
                return null;
            });
            move.get().join();
            deletion.get().join();
            app.cache().clear();
            app.apply(fc -> {
                for (String id : List.of("deleted", "child", "grandchild")) {
                    assertNull(Fluxzero.loadModel(id, Branch.class).get(), id);
                }
                assertNotNull(Fluxzero.loadModel("retained", Branch.class).get());
                return null;
            });
        } finally {
            client.commitGate = null;
            gate.complete(null);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"attach", "move-in", "move-out"})
    void concurrentRelationshipChangesReevaluateARealCascade(String race) {
        CountingClient client = new CountingClient();
        AtomicBoolean raced = new AtomicBoolean();
        try (Fluxzero app = application(client); Fluxzero writer = application(client)) {
            app.registerHandlers(Branch.class);
            commit(app, new PutBranch("deleted", null, null));
            commit(app, new PutBranch("retained", null, null));
            commit(app, new PutBranch("existing", "deleted", null));
            if (!race.equals("attach")) {
                commit(app, new PutBranch("moving", race.equals("move-in") ? "retained" : "deleted", null));
                commit(app, new PutBranch("grandchild", "moving", null));
            }
            client.reset();
            List<CommitModels> deletionAttempts = new CopyOnWriteArrayList<>();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("deleted") && raced.compareAndSet(false, true)) {
                    commit(writer, new PutBranch("moving", race.equals("move-out") ? "retained" : "deleted", null));
                    if (race.equals("attach")) { commit(writer, new PutBranch("grandchild", "moving", null)); }
                }
                if (request.getSubsteps().stream().flatMap(step -> step.getTargets().stream())
                        .anyMatch(target -> target.getModelId().equals("deleted"))) {
                    deletionAttempts.add(request);
                }
            };
            commit(app, new DeleteBranchRetry("deleted"));
            assertTrue(raced.get());
            // Separate writer commits expose two successive conflict boundaries when attaching a new subtree.
            assertEquals(race.equals("attach") ? 3 : 2, deletionAttempts.size(), () -> deletionAttempts.stream()
                    .map(c -> c.getReadStateIndex() + ":" + c.getSubsteps().stream()
                            .flatMap(s -> s.getTargets().stream()).map(t -> t.getModelId()).toList()).toList().toString());
            app.cache().clear();
            app.apply(fc -> {
                assertNull(Fluxzero.loadModel("deleted", Branch.class).get());
                assertNull(Fluxzero.loadModel("existing", Branch.class).get());
                assertEquals(!race.equals("move-out"), Fluxzero.loadModel("moving", Branch.class).isEmpty());
                assertEquals(!race.equals("move-out"), Fluxzero.loadModel("grandchild", Branch.class).isEmpty());
                return null;
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRejectedEarlierBatchMoveCannotChangeTheCascade(boolean moveIntoCascade) {
        CountingClient client = new CountingClient();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        AtomicReference<CompletableFuture<?>> deletion = new AtomicReference<>();
        AtomicReference<CompletableFuture<?>> move = new AtomicReference<>();
        IllegalStateException rejected = new IllegalStateException("Move rejected");
        try (Fluxzero app = application(client)) {
            app.registerHandlers(Branch.class);
            commit(app, new PutBranch("deleted", null, null));
            commit(app, new PutBranch("retained", null, null));
            commit(app, new PutBranch("child", moveIntoCascade ? "retained" : "deleted", null));
            commit(app, new PutBranch("grandchild", "child", null));
            commit(app, new PutBranch("other", "deleted", null));
            app.apply(fc -> {
                var messages = List.of("move", "delete").stream().map(value -> {
                    var message = new DeserializingMessage(new Message(value), io.fluxzero.common.MessageType.COMMAND,
                                                           fc.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        client.commitGate = gate;
                        move.set(fc.executeModelCommit(new Message(new PutBranch("child",
                                moveIntoCascade ? "deleted" : "retained", null))));
                        assertFalse(move.get().isDone());
                        client.commitGate = null;
                    } else {
                        deletion.set(fc.executeModelCommit(new Message(new DeleteBranchRetry("deleted"))));
                        assertFalse(deletion.get().isDone(), "Deletion must depend on the pending relationship move");
                        gate.completeExceptionally(rejected);
                    }
                });
                return null;
            });
            var failure = assertThrows(CompletionException.class, () -> move.get().join());
            assertSame(rejected, failure.getCause());
            deletion.get().join();
            app.cache().clear();
            app.apply(fc -> {
                assertNull(Fluxzero.loadModel("deleted", Branch.class).get());
                assertEquals(!moveIntoCascade, Fluxzero.loadModel("child", Branch.class).isEmpty());
                assertEquals(!moveIntoCascade, Fluxzero.loadModel("grandchild", Branch.class).isEmpty());
                assertNull(Fluxzero.loadModel("other", Branch.class).get());
                return null;
            });
        } finally {
            client.commitGate = null;
            gate.completeExceptionally(rejected);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void currentDeletionProtectionOverridesAnOlderStoredOwningEdge(boolean nested) {
        CountingClient client = new CountingClient();
        try (Fluxzero app = application(client)) {
            app.registerHandlers(Protected.class, Branch.class);
            commit(app, new PutBranch("root", null, null));
            if (nested) { commit(app, new PutBranch("nested", "root", null)); }
            // Reproduce an older writer's wire relation; current SDK protection is deliberately not a stored rule.
            client.mapCommit = request -> {
                com.fasterxml.jackson.databind.node.ObjectNode json = JsonUtils.valueToTree(request);
                for (var step : json.withArray("substeps")) {
                    for (var target : step.withArray("targets")) {
                        for (var relation : target.withArray("relationships")) {
                            ((com.fasterxml.jackson.databind.node.ObjectNode) relation).put("deleteOnParentDeletion", true);
                        }
                    }
                }
                return JsonUtils.fromJson(JsonUtils.asBytes(json), request.getClass());
            };
            commit(app, new PutProtected("protected", nested ? "nested" : "root"));
            client.mapCommit = UnaryOperator.identity();
            app.cache().clear();
            client.reset();
            var failure = assertThrows(CompletionException.class, () -> commit(app, new DeleteBranch("root")));
            assertInstanceOf(IllegalCommandException.class, failure.getCause());
            assertTrue(client.commits.isEmpty(), "Protection must reject before submission");
            app.cache().clear();
            app.apply(fc -> {
                assertNotNull(Fluxzero.loadModel("root", Branch.class).get());
                assertNotNull(Fluxzero.loadModel("protected", Protected.class).get());
                if (nested) { assertNotNull(Fluxzero.loadModel("nested", Branch.class).get()); }
                return null;
            });
        }
    }

    static Fluxzero application(CountingClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    static void seedHistory(Fluxzero fc, int children, int events) {
        commit(fc, new PutRoot("root", true));
        for (int child = 0; child < children; child++) {
            for (int event = 0; event < events; event++) {
                commit(fc, new PutEntry("entry-" + child, "root", event));
            }
        }
    }

    static void commit(Fluxzero fc, Object command) {
        fc.apply(app -> app.executeModelCommit(Message.asMessage(command)).join());
    }

    /** Counts real storage calls; the delegate owns persistence and all conflict decisions. */
    static class CountingClient extends LocalClient {
        final List<String> graphRoots = new CopyOnWriteArrayList<>();
        final List<GetModelGraph> graphRequests = new CopyOnWriteArrayList<>();
        final List<GetModelGraphResult> graphResults = new CopyOnWriteArrayList<>();
        final List<String> eventStreams = new CopyOnWriteArrayList<>();
        final List<CommitModels> commits = new CopyOnWriteArrayList<>();
        final AtomicLong eventCount = new AtomicLong(), eventBytes = new AtomicLong(), valueReads = new AtomicLong();
        final AtomicBoolean loseNextResponse = new AtomicBoolean();
        volatile Consumer<CommitModels> beforeCommit = ignored -> {};
        volatile Consumer<GetModelGraph> afterGraph = ignored -> {};
        volatile CompletableFuture<Void> commitGate;
        volatile UnaryOperator<CommitModels> mapCommit = UnaryOperator.identity();

        CountingClient() { super(null); }

        void reset() {
            valueReads.set(0);
            graphRoots.clear(); graphRequests.clear(); graphResults.clear(); eventStreams.clear(); commits.clear();
            eventCount.set(0); eventBytes.set(0);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient delegate = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(EventStoreClient.class.getClassLoader(),
                    new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("commitModels")) {
                            CommitModels request = (CommitModels) arguments[0];
                            commits.add(request);
                            beforeCommit.accept(request);
                            arguments[0] = request = mapCommit.apply(request);
                            CompletableFuture<Void> gate = commitGate;
                            CommitModels mapped = request;
                            if (gate != null) { return gate.thenCompose(ignored -> delegate.commitModels(mapped)); }
                        } else if (method.getName().equals("getModelGraph")) {
                            GetModelGraph request = (GetModelGraph) arguments[0];
                            graphRoots.addAll(request.getModelIds());
                            graphRequests.add(request);
                        }
                        try {
                            Object result = method.invoke(delegate, arguments);
                            if (method.getName().equals("getModelGraph")) {
                                graphResults.add((GetModelGraphResult) result);
                                afterGraph.accept((GetModelGraph) arguments[0]);
                            }
                            if (method.getName().equals("commitModels") && loseNextResponse.compareAndSet(true, false)) {
                                return ((CompletableFuture<?>) result).thenCompose(ignored ->
                                        CompletableFuture.failedFuture(new IllegalStateException("Lost commit response")));
                            }
                            if (result instanceof GetModelEventsResult events) {
                                if (!events.getPayloads().isEmpty()) { valueReads.incrementAndGet(); }
                                events.getStreams().forEach(stream -> eventStreams.add(stream.getModelId()));
                                eventCount.addAndGet(events.getPayloads().size());
                                eventBytes.addAndGet(events.getPayloads().stream().mapToLong(p -> p.getEvent().getBytes()).sum());
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Model(searchable = false)
    record Root(@EntityId String rootId, boolean enabled, int version) {}
    @Model(searchable = false)
    record Entry(@EntityId String entryId,
                 @Parent(value = Root.class, deleteOnParentDeletion = false) String rootId, int version) {}
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, cached = false)
    record Scratch(@EntityId String scratchId) {}
    @Model(searchable = false)
    record Receipt(@EntityId String receiptId,
                   @Parent(value = Root.class, deleteOnParentDeletion = false) String rootId) {}
    @Model(searchable = false)
    record Owned(@EntityId String ownedId, @Parent(Scratch.class) String scratchId) {}
    @Model(searchable = false)
    record Branch(@EntityId String branchId, @Parent(Branch.class) String parentId,
                  @Parent(Owned.class) String ownedId) {}
    @Model(searchable = false)
    record Protected(@EntityId String protectedId,
                     @Parent(value = Branch.class, preventParentDeletion = true) String branchId) {}

    record PutProtected(String protectedId, String branchId) {
        @Apply Protected apply() { return new Protected(protectedId, branchId); }
    }

    @Model(searchable = false)
    record GuardedChild(@EntityId String childId, @Parent(Branch.class) String branchId, int version) {
        static final AtomicLong checks = new AtomicLong();
        @AssertLegal(cascade = true)
        void check(DeleteBranch ignored) {
            if (version < 0) { throw new IllegalStateException("Invalid child"); }
            checks.incrementAndGet();
        }
    }
    record PutGuardedChild(String childId, String branchId, int version) {
        @Apply GuardedChild apply(@Nullable GuardedChild before) { return new GuardedChild(childId, branchId, version); }
    }

    @Model(searchable = false)
    record AliasedChild(@EntityId String childId, @Parent(Branch.class) String branchId, @Alias String alias) {}
    record PutAliasedChild(String childId, String branchId, String alias) {
        @AssertLegal void aliasAvailable() {
            assertTrue(Fluxzero.loadModel(alias, AliasedChild.class).isEmpty(), "Alias must be available");
        }
        @Apply AliasedChild apply(@Nullable AliasedChild before) { return new AliasedChild(childId, branchId, alias); }
    }

    record PutRoot(String rootId, boolean enabled) {
        @Apply Root apply(@Nullable Root before) { return new Root(rootId, enabled, 0); }
    }
    record PutEntry(String entryId, String rootId, int version) {
        @Apply Entry apply(@Nullable Entry before) { return new Entry(entryId, rootId, version); }
    }
    record CreateScratch(String scratchId) {
        @Apply Scratch apply() { return new Scratch(scratchId); }
    }
    record CreateOwned(String ownedId, String scratchId) {
        @Apply Owned apply() { return new Owned(ownedId, scratchId); }
    }
    record PutBranch(String branchId, String parentId, String ownedId) {
        @Apply Branch apply(@Nullable Branch before) { return new Branch(branchId, parentId, ownedId); }
    }
    record Complete(String scratchId, String rootId, String receiptId, boolean modifyRoot) {
        @AssertLegal void check(Root root) {
            if (!root.enabled()) { throw new IllegalCommandException("Root is disabled"); }
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Scratch consume(Scratch before) { return null; }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Root update(Root before) {
            return modifyRoot ? new Root(rootId, before.enabled(), before.version() + 1) : before;
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Receipt create() { return new Receipt(receiptId, rootId); }
    }
    record DeleteBranch(String branchId) {
        @Apply Branch apply(Branch before) { return null; }
    }
    record DeleteBranchRetry(String branchId) {
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Branch apply(Branch before) { return null; }
    }
    record TouchBranch(String branchId) {
        @Apply Branch apply(Branch before) { return before; }
    }
    record MoveThenDelete(String branchId, String childId) {
        @InterceptApply List<?> expand() {
            return List.of(new PutBranch(childId, branchId, null), new TouchBranch(childId), new DeleteBranch(branchId));
        }
    }
}
