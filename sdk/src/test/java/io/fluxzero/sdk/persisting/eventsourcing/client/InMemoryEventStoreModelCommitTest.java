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

package io.fluxzero.sdk.persisting.eventsourcing.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsWithIdentityReads;
import io.fluxzero.common.api.modeling.ModelAliasObservation;
import io.fluxzero.common.api.modeling.GetModelEventsByIdentity;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.CommitModelsWithDeadlines;
import io.fluxzero.common.api.modeling.ModelDeadlineUpdate;
import io.fluxzero.common.api.modeling.DeleteModel;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelDocumentMutation;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelRelationship;
import io.fluxzero.common.api.modeling.ModelUpdate;
import io.fluxzero.common.api.modeling.ModelUpdateKind;
import io.fluxzero.common.api.modeling.PlanModelDeletion;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.sdk.persisting.search.client.InMemorySearchStore;
import io.fluxzero.sdk.tracking.IndexUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryEventStoreModelCommitTest {

    // These tests deliberately block one operation while starting another. The common pool may have one worker.
    private final ExecutorService operations = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stopOperations() throws InterruptedException {
        operations.shutdownNow();
        assertTrue(operations.awaitTermination(2, TimeUnit.SECONDS), "Test operations did not terminate");
    }

    @Test
    void graphReadsUseTheConfiguredStreamReaderEvenWhenDocumentEvidenceIsUnavailable() {
        AtomicInteger streamReads = new AtomicInteger(), versionReads = new AtomicInteger();
        var store = new InMemoryEventStore() {
            @Override
            public GetModelEventsResult getModelEvents(GetModelEvents request) {
                streamReads.incrementAndGet();
                return super.getModelEvents(request);
            }
        };
        store.setModelCommitMaterializer(new InMemorySearchStore(Duration.ofMinutes(2))::prepareModelCommit);
        var document = new io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer()
                .toDocument("value", "root", "roots", null, null);
        var target = storedTarget("root").toBuilder().document(new ModelDocumentMutation("roots", document)).build();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create")).targets(List.of(target)).build())).join();
        store.setDocumentVersionReader((collection, head) -> {
            versionReads.incrementAndGet();
            assertFalse(Thread.holdsLock(store));
            throw new IllegalStateException("Document store unavailable");
        });
        var request = new GetModelGraph("root", ModelReadBoundary.current(), 0, 1, 0, 0, false);
        var original = store.getModelGraph(request);
        var optedIn = request.withIncludeDocumentVersions(true);
        var observed = store.getModelGraph(optedIn);
        assertEquals(optedIn.getRequestId(), observed.getRequestId());
        var expected = original.getEvents().getStreams().getFirst().getHead();
        assertNotNull(expected);
        assertEquals(expected, observed.getEvents().getStreams().getFirst().getHead());
        var unrelated = store.getModelGraph(request.withDocumentVersionTypes(java.util.Set.of("unrelated")));
        assertEquals(expected, unrelated.getEvents().getStreams().getFirst().getHead());
        assertEquals(3, streamReads.get());
        assertEquals(1, versionReads.get());
    }

    @Test
    void explicitAliasSelectionSeesAnOwnerBehindAPrimaryAndDoesNotFallBackOnAbsence() {
        var store = denseStore();
        store.commitModels(commit("primary", ModelCommitStep.builder().event(event("primary"))
                .targets(List.of(storedTarget("shared"), storedTarget("only-primary"))).build())).join();
        store.commitModels(commit("alias", ModelCommitStep.builder().event(event("alias"))
                .targets(List.of(storedTarget("owner").toBuilder().aliases(List.of("shared", "only-alias")).build()))
                .build())).join();
        var requests = List.of("shared", "only-primary", "only-alias").stream()
                .map(id -> new ModelEventStreamRequest(id, -1L, 10)).toList();
        var aliases = store.getModelEvents(new GetModelEventsByIdentity(requests, ModelReadBoundary.current(), 0,
                GetModelEventsByIdentity.Selection.ALIAS));
        assertEquals("owner", aliases.getStreams().get(0).getHead().getModelId());
        assertEquals(null, aliases.getStreams().get(1).getHead());
        assertTrue(aliases.getStreams().get(1).getMemberships().isEmpty());
        assertEquals("owner", aliases.getStreams().get(2).getHead().getModelId());
        assertEquals(1, aliases.getPayloads().size(), "An absent alias must not leak equal-primary events");
        var primaries = store.getModelEvents(new GetModelEventsByIdentity(requests, ModelReadBoundary.current(), 0,
                GetModelEventsByIdentity.Selection.PRIMARY));
        assertEquals("shared", primaries.getStreams().get(0).getHead().getModelId());
        assertEquals("only-primary", primaries.getStreams().get(1).getHead().getModelId());
        assertEquals(null, primaries.getStreams().get(2).getHead());
        assertEquals("shared", modelStream(store, "shared").getHead().getModelId(), "Generic lookup is unchanged");
    }

    @Test
    void aliasOwnerChangeUnderPrimaryShadowRejectsAcceptWithoutRebasingTheOldDecision() {
        var store = denseStore();
        var initial = store.commitModels(commit("primary", ModelCommitStep.builder().event(event("primary"))
                .targets(List.of(storedTarget("selected"))).build())).join();
        long boundary = initial.getUpdates().getLast().getStateIndex();
        var decision = new CommitModelsWithIdentityReads(commit("decision", boundary, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("decision")).targets(List.of(storedTarget("new"))).build()),
                List.of(new ModelAliasObservation("selected", null)));
        store.commitModels(commit("concurrent", ModelCommitStep.builder().event(event("concurrent"))
                .targets(List.of(storedTarget("owner").toBuilder().aliases(List.of("selected")).build())).build())).join();
        var result = store.commitModels(decision).join();
        assertFalse(result.isAccepted());
        assertFalse(result.isRebaseRequired(), "Changed target selection cannot use apply-only ACCEPT rebase");
        assertEquals("selected", result.getConflicts().getFirst().getModelId());
        assertEquals(null, modelStream(store, "new").getHead());
    }

    @Test
    void unchangedAbsentAliasUnderPrimaryShadowCanCommitAndRetainsIdempotency() {
        var store = denseStore();
        var initial = store.commitModels(commit("primary", ModelCommitStep.builder().event(event("primary"))
                .targets(List.of(storedTarget("selected"))).build())).join();
        var request = new CommitModelsWithIdentityReads(commit("create", initial.getUpdates().getLast().getStateIndex(),
                ModelConflictPolicy.RETRY, ModelCommitStep.builder().event(event("create"))
                        .targets(List.of(storedTarget("new").toBuilder().aliases(List.of("selected")).build())).build()),
                List.of(new ModelAliasObservation("selected", null)));
        assertTrue(store.commitModels(request).join().isAccepted());
        assertTrue(store.commitModels(request).join().isDuplicate(), "A committed receipt precedes later observation checks");
        assertEquals("selected", modelStream(store, "selected").getHead().getModelId());
    }

    @Test
    void scheduleObserversSeeTheReceiptOutsideTheModelLock() {
        InMemoryEventStore store = denseStore();
        var request = new CommitModelsWithDeadlines(commit("deadline", ModelCommitStep.builder()
                .event(event("deadline")).targets(List.of(storedTarget("root"))).build()),
                List.of(new ModelDeadlineUpdate("root", "default", "schedule", null, true, null)));
        AtomicInteger notifications = new AtomicInteger();
        store.setModelScheduleWriter(updates -> () -> {
            assertFalse(Thread.holdsLock(store));
            assertTrue(store.commitModels(request).join().isDuplicate());
            notifications.incrementAndGet();
        }, System::currentTimeMillis);
        assertTrue(store.commitModels(request).join().isAccepted());
        assertEquals(1, notifications.get());
    }

    @Test
    void schemaInvalidationDuringRebuildCannotBeAcknowledgedByTheEarlierRebuild() {
        var store = denseStore();
        var calls = new AtomicInteger();
        store.setModelGraphProjectionMaterializer((definition, roots, boundary, rebuild) -> {
            if (calls.incrementAndGet() == 1) { store.invalidateModelGraphSchema("Root"); }
            return () -> { };
        });
        var configuration = new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration(
                "Root", "roots", "graphs", io.fluxzero.common.api.search.ModelGraphComposition.builder().build(),
                List.of(new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration.ModelRevision("Root", 0)),
                List.of(), false);
        store.registerModelGraphProjection(new io.fluxzero.common.api.modeling.RegisterModelGraphProjection(
                configuration, false)).join();
        assertEquals(2, calls.get(), "A rewrite during materialization must retain a second rebuild request");
        assertFalse(store.getModelGraphProjectionStatus(
                new io.fluxzero.common.api.modeling.GetModelGraphProjectionStatus("graphs")).isRebuilding());
    }

    @Test
    void ordinaryPublicationSurvivesAFailingSchemaMaterialization() {
        var store = denseStore();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create"))
                .targets(List.of(storedTarget("a"), storedTarget("b"))).build())).join();
        store.setModelGraphProjectionMaterializer((configuration, roots, boundary, rebuild) -> () -> { });
        var configuration = new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration(
                "example.Model", "roots", "graphs", io.fluxzero.common.api.search.ModelGraphComposition.builder().build(),
                List.of(new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration.ModelRevision("example.Model", 0)),
                List.of(), false);
        store.registerModelGraphProjection(new io.fluxzero.common.api.modeling.RegisterModelGraphProjection(configuration, false)).join();
        AtomicInteger published = new AtomicInteger();
        store.setModelGraphProjectionMaterializer(new InMemoryEventStore.ModelGraphProjectionMaterializer() {
            @Override
            public Runnable materialize(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                        java.util.Set<String> roots, long boundary, boolean rebuild) {
                return roots.contains("a") ? published::incrementAndGet : () -> { };
            }
            @Override
            public Runnable materializeSchema(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                              java.util.Set<String> roots, long boundary) {
                assertEquals(java.util.Set.of("b"), roots);
                throw new IllegalStateException("Temporary schema failure");
            }
        });
        store.invalidateModelGraphSchema("b", "example.Model");
        var updated = store.commitModels(commit("update-a", 0L, ModelConflictPolicy.ACCEPT, ModelCommitStep.builder().event(event("update-a"))
                .targets(List.of(storedTarget("a"))).build())).join();
        assertTrue(updated.getConflicts().isEmpty());
        store.invalidateModelGraphSchema("b", "example.Model");
        assertEquals(1, published.get(), "An accepted ordinary write must retain its notification on schema failure");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void schemaPublicationSurvivesAnAbsentOrFailingOrdinaryCallback(boolean failOrdinary) {
        var store = denseStore();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create"))
                .targets(List.of(storedTarget("root"))).build())).join();
        store.setModelGraphProjectionMaterializer((configuration, roots, boundary, rebuild) -> null);
        var configuration = new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration(
                "example.Model", "roots", "graphs", io.fluxzero.common.api.search.ModelGraphComposition.builder().build(),
                List.of(new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration.ModelRevision("example.Model", 0)),
                List.of(), false);
        store.registerModelGraphProjection(new io.fluxzero.common.api.modeling.RegisterModelGraphProjection(configuration, false)).join();
        AtomicInteger published = new AtomicInteger();
        store.setModelGraphProjectionMaterializer(new InMemoryEventStore.ModelGraphProjectionMaterializer() {
            @Override
            public Runnable materialize(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                        java.util.Set<String> roots, long boundary, boolean rebuild) {
                return failOrdinary ? () -> { throw new IllegalStateException("Notification failure"); } : null;
            }
            @Override
            public Runnable materializeSchema(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                              java.util.Set<String> roots, long boundary) {
                assertEquals(java.util.Set.of("root"), roots);
                return published::incrementAndGet;
            }
        });
        if (failOrdinary) {
            assertThrows(IllegalStateException.class, () -> store.invalidateModelGraphSchema("root", "example.Model"));
        } else {
            store.invalidateModelGraphSchema("root", "example.Model");
        }
        assertEquals(1, published.get());
    }

    @Test
    void pendingOrdinarySignalsCannotHideASchemaRewriteAtTheSameBoundary() {
        var store = denseStore();
        var search = new io.fluxzero.sdk.persisting.search.client.InMemorySearchStore(
                java.time.Duration.ofDays(1), null, store::resolveCurrentGraph, store::resolveModelDocumentCollections);
        store.setModelCommitMaterializer(search::prepareModelCommit);
        search.setModelNodeSchemaInvalidation(store::invalidateModelGraphSchema);
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean();
        store.setModelGraphProjectionMaterializer(new InMemoryEventStore.ModelGraphProjectionMaterializer() {
            @Override
            public Runnable materialize(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                        java.util.Set<String> roots, long boundary, boolean rebuild) {
                if (c.getCollection().equals("otherGraphs") && unavailable.get()) {
                    throw new IllegalStateException("Temporary other projection failure");
                }
                return search.prepareModelGraphProjection(c, roots, boundary, rebuild);
            }
            @Override
            public Runnable materializeSchema(io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration c,
                                              java.util.Set<String> roots, long boundary) {
                if (c.getCollection().equals("otherGraphs") && unavailable.get()) {
                    throw new IllegalStateException("Temporary other projection failure");
                }
                return search.prepareModelGraphSchemaProjection(c, roots, boundary);
            }
        });
        var document = new io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer()
                .toDocument(java.util.Map.of("value", "current"), "root", "roots", null, null);
        var target = storedTarget("root").toBuilder().updateState(true)
                .document(new ModelDocumentMutation("roots", document)).build();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create")).targets(List.of(target)).build())).join();
        for (String collection : List.of("graphs", "otherGraphs")) {
            var configuration = new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration(
                    "example.Model", "roots", collection, io.fluxzero.common.api.search.ModelGraphComposition.builder().build(),
                    List.of(new io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration.ModelRevision("example.Model", 0)),
                    List.of(), true);
            store.registerModelGraphProjection(new io.fluxzero.common.api.modeling.RegisterModelGraphProjection(configuration, false)).join();
        }
        unavailable.set(true);
        var committed = store.commitModels(commit("update", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("update")).targets(List.of(target)).build())).join();
        assertTrue(committed.getConflicts().isEmpty());
        var source = search.fetchModelDocument(new io.fluxzero.common.api.search.GetDocument("root", "roots", true, true));
        var revised = new io.fluxzero.common.api.search.SerializedDocument(
                source.getDocument().deserializeDocument().toBuilder().revision(1).build());
        search.rewriteModelSourceDocument(new io.fluxzero.common.api.search.RewriteModelSourceDocument(
                revised, source.getModelHead(), io.fluxzero.common.modeling.ModelDocumentProof.of(
                source.getDocument(), source.getModelHead()), Guarantee.STORED)).join();
        unavailable.set(false);
        store.invalidateModelGraphSchema("root", "example.Model");
        for (String collection : List.of("graphs", "otherGraphs")) {
            var projected = search.fetch(new io.fluxzero.common.api.search.GetDocument("root", collection)).orElseThrow();
            var manifest = io.fluxzero.common.search.ModelGraphDocumentManifest.from(projected).orElseThrow();
            assertEquals(1, manifest.nodes().getFirst().revision());
            assertEquals(source.getModelHead().getStateIndex(), manifest.stateIndex());
        }
    }

    @Test
    void hardErasurePurgesPendingSchemaIdentityAndRejectsLateInvalidation() {
        var store = denseStore();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create"))
                .targets(List.of(storedTarget("root"))).build())).join();
        store.invalidateModelGraphSchema("root", "example.Model");
        // Inspect retained identities because an erased pending ID cannot be exposed through public graph reads.
        var pending = io.fluxzero.common.reflection.ReflectionUtils.<java.util.Map<?, ?>>getFieldValue(
                "modelNodeSchemaInvalidations", store).orElseThrow();
        assertTrue(pending.containsKey("root"));
        store.deleteModel(DeleteModel.builder().deletionId("erase").modelId("root")
                .cascade(ModelDeletionCascade.NONE).maxDepth(1).maxModels(1).build()).join();
        assertFalse(pending.containsKey("root"));
        store.invalidateModelGraphSchema("root", "example.Model");
        assertTrue(pending.isEmpty());
    }

    @Test
    void hardErasureCleanupRunsOutsideTheModelLockAndRetriesBeforeAdvancingItsFence() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit("create", ModelCommitStep.builder().event(event("create"))
                .targets(List.of(storedTarget("root"))).build())).join();
        AtomicInteger calls = new AtomicInteger();
        store.setModelErasureMaterializer(ids -> {
            assertFalse(Thread.holdsLock(store), "Search cleanup must not invert the Graph composition lock order");
            assertEquals(java.util.Set.of("root"), ids);
            if (calls.incrementAndGet() == 1) { throw new IllegalStateException("cleanup unavailable"); }
        });
        var deletion = DeleteModel.builder().deletionId("erase").modelId("root")
                .cascade(ModelDeletionCascade.NONE).maxDepth(1).maxModels(1).build();
        assertThrows(CompletionException.class, () -> store.deleteModel(deletion).join());
        var pending = store.trackModelUpdates(new TrackModelUpdates(-1L, 10, 0L, 0L)).join();
        assertEquals(1L, pending.getCurrentStateIndex());
        assertEquals(0L, pending.getMaterializedStateIndex());
        assertTrue(store.deleteModel(deletion).join().isDuplicate());
        assertEquals(2, calls.get());
        assertEquals(1L, store.trackModelUpdates(new TrackModelUpdates(-1L, 10, 0L, 0L)).join()
                .getMaterializedStateIndex());
        assertThrows(CompletionException.class, () -> store.commitModels(commit("recreate", 1L,
                ModelConflictPolicy.ACCEPT, ModelCommitStep.builder().event(event("recreate"))
                        .targets(List.of(storedTarget("root"))).build())).join());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void deletionLineageSurvivesSameStepTreeDeletion(boolean reverseOrder) {
        InMemoryEventStore store = denseStore();
        var parents = java.util.Map.of("a", "root", "b", "root", "c", "root", "d", "root",
                "aa", "a", "ab", "a", "ca", "c");
        var ids = List.of("root", "a", "b", "c", "d", "aa", "ab", "ca");
        var created = ids.stream().map(id -> storedTarget(id).toBuilder().updateRelationships(true)
                .relationships(parents.containsKey(id) ? List.of(ModelRelationship.builder()
                        .parentId(parents.get(id)).deleteOnParentDeletion(true).build()) : List.of())
                .build()).toArray(ModelCommitTarget[]::new);
        store.commitModels(commit("tree-create", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("tree-create")).targets(List.of(created)).build())).join();
        var ordered = reverseOrder ? ids.reversed() : ids;
        var deleted = ordered.stream().map(id -> storedTarget(id).toBuilder()
                .delete(true).cascadeDelete(true).updateRelationships(true).relationships(List.of()).build())
                .toArray(ModelCommitTarget[]::new);
        store.commitModels(commit("tree-delete", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("tree-delete")).targets(List.of(deleted)).build())).join();
        var plan = store.planModelDeletion(new PlanModelDeletion(
                "root", ModelDeletionCascade.DESCENDANTS, 10, 100, 100));
        assertEquals(java.util.Set.copyOf(ids), java.util.Set.copyOf(plan.getSampleModelIds()));
        assertEquals(8, plan.getModelCount());
        assertEquals(7, store.getModelGraph(new GetModelGraph("root", ModelReadBoundary.state(0L, false),
                10, 100, 0, 0L, false)).getEdges().size());
        var result = store.deleteModel(DeleteModel.builder().deletionId("tree-erase").modelId("root")
                .cascade(ModelDeletionCascade.DESCENDANTS).maxDepth(10).maxModels(100)
                .planFingerprint(plan.getFingerprint()).build()).join();
        assertEquals(8, result.getDeletedModelCount());
        ids.forEach(id -> assertTrue(store.getEvents(id).toList().isEmpty()));
    }

    @Test
    void recreatedParentDoesNotRetainDeletedChildAsCascadeLineage() {
        InMemoryEventStore store = denseStore();
        var root = storedTarget("root").toBuilder().updateRelationships(true).build();
        var child = storedTarget("child").toBuilder().updateRelationships(true)
                .relationships(List.of(ModelRelationship.builder().parentId("root")
                        .deleteOnParentDeletion(true).build())).build();
        store.commitModels(commit("recreation-create", -1L, ModelConflictPolicy.ACCEPT, ModelCommitStep.builder().event(event("create")).targets(List.of(root, child)).build())).join();
        store.commitModels(commit("recreation-delete", 0L, ModelConflictPolicy.ACCEPT, ModelCommitStep.builder().event(event("delete")).targets(List.of(root.toBuilder().delete(true).cascadeDelete(true).build(),
                child.toBuilder().delete(true).relationships(List.of()).build())).build(),
                ModelCommitStep.builder().event(event("recreate")).targets(List.of(root)).build())).join();
        var plan = store.planModelDeletion(new PlanModelDeletion(
                "root", ModelDeletionCascade.DESCENDANTS, 10, 100, 100));
        assertEquals(List.of("root"), plan.getSampleModelIds());
    }

    @Test
    void deletionLineageExcludesEarlierDetachAndSameStepMove() {
        InMemoryEventStore store = denseStore();
        var relation = ModelRelationship.builder().parentId("root").deleteOnParentDeletion(true).build();
        var detached = storedTarget("detached").toBuilder().updateRelationships(true).relationships(List.of(relation)).build();
        var moved = storedTarget("moved").toBuilder().updateRelationships(true).relationships(List.of(relation)).build();
        store.commitModels(commit("lineage-create", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("lineage-create")).targets(List.of(storedTarget("root"), storedTarget("other"), detached, moved)).build())).join();
        store.commitModels(commit("lineage-detach", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("lineage-detach")).targets(List.of(detached.toBuilder().relationships(List.of()).build())).build())).join();
        store.commitModels(commit("lineage-delete", 1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("lineage-delete")).targets(List.of(storedTarget("root").toBuilder().delete(true).cascadeDelete(true).updateRelationships(true).build(),
                moved.toBuilder().relationships(List.of(relation.toBuilder().parentId("other").build())).build())).build())).join();
        var plan = store.planModelDeletion(new PlanModelDeletion(
                "root", ModelDeletionCascade.DESCENDANTS, 10, 100, 100));
        assertEquals(List.of("root"), plan.getSampleModelIds());
    }

    @Test
    void expectedSequenceCollisionRejectsASecondCreate() {
        InMemoryEventStore store = denseStore();
        ModelCommitTarget creation = storedTarget("model-1")
                .toBuilder()
                .expectedSequenceNumber(-1L)
                .build();
        store.commitModels(commit(
                "first-create",
                ModelCommitStep.builder()
                        .event(event("first"))
                        .targets(List.of(creation))
                        .build())).join();

        CommitModelsResult conflict = store.commitModels(commit(
                "second-create", 0L,
                ModelConflictPolicy.FAIL,
                ModelCommitStep.builder()
                        .event(event("second"))
                        .targets(List.of(creation))
                        .build())).join();

        assertFalse(conflict.isAccepted());
        assertEquals(List.of("model-1"),
                     conflict.getConflicts().stream()
                             .map(io.fluxzero.common.api.modeling.ModelCommitConflict::getModelId)
                             .toList());
        assertEquals(1, modelStream(store, "model-1")
                .getMemberships().size());
    }

    @Test
    void resolvesAndAtomicallyReplacesIndependentModelAliases() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-alias-owner",
                ModelCommitStep.builder()
                        .event(event("created"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .modelType("example.Model")
                                .aliases(List.of("old-code"))
                                .build()))
                        .build())).join();

        var initial = modelStream(store, "old-code");
        assertEquals("old-code", initial.getModelId());
        assertEquals("model-1", initial.getHead().getModelId());
        assertEquals("example.Model", initial.getHead().getModelType());
        assertEquals(1, initial.getMemberships().size());

        store.commitModels(commit(
                "legacy-update", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("legacy"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .modelType("example.Model")
                                .aliases(null)
                                .build()))
                        .build())).join();
        assertEquals(2, modelStream(store, "old-code")
                .getMemberships().size());

        store.commitModels(commit(
                "replace-alias", 1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("updated"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .modelType("example.Model")
                                .aliases(List.of("new-code"))
                                .build()))
                        .build())).join();

        assertEquals(null, modelStream(store, "old-code").getHead());
        var updated = modelStream(store, "new-code");
        assertEquals("model-1", updated.getHead().getModelId());
        assertEquals(3, updated.getMemberships().size());
    }

    @Test
    void aliasCollisionRejectsWholeCommitAndPrimaryIdWinsAliasLookup() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "alias-owner",
                ModelCommitStep.builder()
                        .event(event("owner"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .aliases(List.of("shared"))
                                .build()))
                        .build())).join();

        assertThrows(CompletionException.class, () ->
                store.commitModels(commit(
                        "alias-collision",
                        ModelCommitStep.builder()
                                .event(event("rejected"))
                                .targets(List.of(storedTarget("model-2")
                                        .toBuilder()
                                        .aliases(List.of("shared"))
                                        .build()))
                                .build())).join());
        assertEquals(null, modelStream(store, "model-2").getHead());

        store.commitModels(commit(
                "primary-owner",
                ModelCommitStep.builder()
                        .event(event("primary"))
                        .targets(List.of(storedTarget("shared")))
                        .build())).join();

        assertEquals("shared", modelStream(store, "shared")
                .getHead().getModelId());
    }

    @Test
    void logicalDeletionClearsIndependentModelAliases() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-deleted-alias",
                ModelCommitStep.builder()
                        .event(event("created"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .aliases(List.of("code"))
                                .build()))
                        .build())).join();
        store.commitModels(commit(
                "delete-alias-owner", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("deleted"))
                        .targets(List.of(storedTarget("model-1")
                                .toBuilder()
                                .delete(true)
                                .aliases(null)
                                .updateRelationships(true)
                                .relationships(List.of())
                                .build()))
                        .build())).join();

        assertEquals(null, modelStream(store, "code").getHead());
        assertTrue(modelStream(store, "model-1").getHead().isDeleted());
    }

    @Test
    void publishedModelEventIsObservedAfterItsModelState() {
        InMemoryEventStore store = denseStore();
        AtomicBoolean modelVisible = new AtomicBoolean();
        store.registerMonitor(ignored -> modelVisible.set(
                store.getModelEvents(new GetModelEvents(
                                List.of(new ModelEventStreamRequest("visible-model", -1L, 10)),
                                ModelReadBoundary.current(), 1_024L))
                        .getStreams().getFirst().getMemberships().size() == 1));

        store.commitModels(commit(
                "visible-model-commit",
                ModelCommitStep.builder()
                        .event(event("visible"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("visible-model")))
                        .build())).join();

        assertTrue(modelVisible.get());
    }

    @Test
    void publishedModelEventMonitorCanWaitForTheCommittedModelUpdate() {
        InMemoryEventStore store = denseStore();
        AtomicBoolean modelVisible = new AtomicBoolean();
        store.registerMonitor(ignored -> modelVisible.set(
                !store.trackModelUpdates(new TrackModelUpdates(-1L, 10, 1_000L)).join().getUpdates().isEmpty()));

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> store.commitModels(commit(
                "visible-model-update-commit",
                ModelCommitStep.builder()
                        .event(event("visible-update"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("visible-update-model")))
                        .build())).join());

        assertTrue(modelVisible.get());
    }

    @Test
    void modelUpdateSuffixPreservesExclusiveCursorAndPageBoundaries() {
        InMemoryEventStore store = denseStore();
        for (int i = 0; i < 7; i++) {
            store.commitModels(commit("commit-" + i, ModelCommitStep.builder()
                    .event(event("event-" + i)).targets(List.of(storedTarget("model-" + i))).build())).join();
        }
        for (long cursor = -1; cursor <= 8; cursor++) {
            for (int size : List.of(1, 3, 10)) {
                var page = store.trackModelUpdates(new TrackModelUpdates(cursor, size, 0L)).join();
                var expected = java.util.stream.LongStream.range(Math.min(cursor + 1L, 7L), 7L)
                        .limit(size).boxed().toList();
                assertEquals(expected, page.getUpdates().stream().map(
                        ModelUpdate::getStateIndex).toList());
                assertEquals(expected.isEmpty() ? cursor : expected.getLast(), page.getLastStateIndex());
                assertEquals(6L, page.getCurrentStateIndex());
                assertEquals(6L, page.getMaterializedStateIndex());
            }
        }
    }

    @Test
    void modelUpdateSuffixHandlesIndexGapsAndByteLimits() {
        AtomicInteger index = new AtomicInteger();
        InMemoryEventStore store = new InMemoryEventStore(Duration.ofMinutes(2), () -> index.getAndAdd(10));
        for (int i = 0; i < 3; i++) {
            store.commitModels(commit("commit-" + i, ModelCommitStep.builder()
                    .event(event("event-" + i)).targets(List.of(storedTarget("model-" + i))).build())).join();
        }
        var first = store.trackModelUpdates(new TrackModelUpdates(5L, 10, 0L, 1L)).join();
        assertEquals(List.of(10L), first.getUpdates().stream().map(
                ModelUpdate::getStateIndex).toList());
        assertEquals(10L, first.getLastStateIndex());
        var next = store.trackModelUpdates(new TrackModelUpdates(first.getLastStateIndex(), 10, 0L, 1L)).join();
        assertEquals(List.of(20L), next.getUpdates().stream().map(
                ModelUpdate::getStateIndex).toList());
        var beyondTail = store.trackModelUpdates(new TrackModelUpdates(Long.MAX_VALUE, 10, 0L)).join();
        assertTrue(beyondTail.getUpdates().isEmpty());
        assertEquals(Long.MAX_VALUE, beyondTail.getLastStateIndex());
    }

    @Test
    void emptyModelUpdateHeartbeatKeepsTheClientCursor() {
        InMemoryEventStore store =
                denseStore();

        var heartbeat =
                store.trackModelUpdates(
                                new TrackModelUpdates(
                                        -1L, 10, 1L))
                        .join();

        assertTrue(
                heartbeat.getUpdates()
                        .isEmpty());
        assertEquals(
                -1L,
                heartbeat.getLastStateIndex());
        assertEquals(
                -1L,
                heartbeat.getCurrentStateIndex());
    }

    @Test
    void emptyLongPollWakesAfterACommit()
            throws Exception {
        InMemoryEventStore store =
                denseStore();
        var waiting =
                store.trackModelUpdates(
                        new TrackModelUpdates(
                                -1L, 10,
                                5_000L));
        assertFalse(waiting.isDone());

        store.commitModels(
                        commit(
                                "wake-in-memory-tracker",
                                ModelCommitStep.builder()
                                        .event(
                                                event("wake"))
                                        .publishEvent(false)
                                        .targets(
                                                List.of(
                                                        storedTarget(
                                                                "wake-model")))
                                        .build()))
                .join();

        assertEquals(
                "wake-in-memory-tracker",
                waiting.get(
                                5L,
                                TimeUnit.SECONDS)
                        .getUpdates()
                        .getFirst()
                        .getCommitId());
    }

    @Test
    void longPollTracksStoreOnlyCommitsAndCompletedHardDeletes() {
        InMemoryEventStore store = denseStore();
        CommitModelsResult committed =
                store.commitModels(
                                commit(
                                        "tracked-commit",
                                        ModelCommitStep.builder()
                                                .event(
                                                        event(
                                                                "stored"))
                                                .publishEvent(
                                                        false)
                                                .targets(
                                                        List.of(
                                                                storedTarget(
                                                                        "tracked-1")))
                                                .build()))
                        .join();
        var commitPage =
                store.trackModelUpdates(
                                new TrackModelUpdates(
                                        -1L, 10, 0L))
                        .join();

        assertEquals(
                ModelUpdateKind.COMMIT,
                commitPage.getUpdates()
                        .getFirst().getKind());
        assertEquals(
                committed.getUpdates()
                        .getFirst().getStateIndex(),
                commitPage.getLastStateIndex());
        assertEquals(
                null,
                commitPage.getUpdates()
                        .getFirst().getEventIndex());
        assertEquals(
                1,
                store.trackModelUpdates(
                                new TrackModelUpdates(
                                        -1L, 10,
                                        0L, 1L))
                        .join()
                        .getUpdates()
                        .size());

        var deleted =
                store.deleteModel(
                                DeleteModel.builder()
                                        .deletionId(
                                                "tracked-deletion")
                                        .modelId(
                                                "tracked-1")
                                        .cascade(
                                                ModelDeletionCascade.NONE)
                                        .maxDepth(0)
                                        .maxModels(1)
                                        .build())
                        .join();
        var deletionPage =
                store.trackModelUpdates(
                                new TrackModelUpdates(
                                        commitPage
                                                .getLastStateIndex(),
                                        10, 0L))
                        .join();

        assertEquals(
                ModelUpdateKind.HARD_DELETE,
                deletionPage.getUpdates()
                        .getFirst().getKind());
        assertTrue(
                deletionPage.getUpdates()
                        .getFirst().getTargets()
                        .isEmpty());
        assertEquals(
                deleted.getStateIndex(),
                deletionPage
                        .getLastStateIndex());
    }

    @Test
    void stateIndicesRemainOrderedWhenTheClockStandsStillOrMovesBackwards() {
        long base = IndexUtils.indexFromTimestamp(Instant.parse("2026-07-26T12:00:00Z"));
        var clockIndex = new AtomicLong(base);
        var store = new InMemoryEventStore(Duration.ofMinutes(2), clockIndex::get);
        var assigned = new ArrayList<Long>();
        long[] clockOffsets = {0L, 0L, -100L, 100L, 0L};
        for (int i = 0; i < clockOffsets.length; i++) {
            clockIndex.set(base + clockOffsets[i]);
            var result = store.commitModels(commit("clock-" + i, ModelCommitStep.builder()
                    .event(event("clock-event-" + i))
                    .targets(List.of(storedTarget("clock-model-" + i))).build())).join();
            assigned.add(result.getUpdates().getFirst().getStateIndex());
        }
        assertEquals(List.of(base, base + 1L, base + 2L, base + 100L, base + 101L), assigned);
        var page = store.trackModelUpdates(new TrackModelUpdates(-1L, 10, 0L)).join();
        assertEquals(assigned, page.getUpdates().stream()
                .map(ModelUpdate::getStateIndex).toList());
        assertEquals(base + 101L, page.getLastStateIndex());
        assertTrue(store.trackModelUpdates(new TrackModelUpdates(base + 101L, 10, 0L))
                .join().getUpdates().isEmpty());
    }

    @Test
    void allocatesTimeDerivedContiguousStateIndices() {
        long timeIndex = IndexUtils.indexFromTimestamp(
                Instant.parse("2026-07-26T12:34:56.789Z"));
        InMemoryEventStore store =
                new InMemoryEventStore(
                        Duration.ofMinutes(2),
                        () -> timeIndex);

        CommitModelsResult result =
                store.commitModels(commit(
                        "time-based",
                        ModelCommitStep.builder()
                                .event(event("first"))
                                .targets(List.of(
                                        storedTarget("a")))
                                .build(),
                        ModelCommitStep.builder()
                                .event(event("second"))
                                .targets(List.of(
                                        storedTarget("b")))
                                .build())).join();

        assertEquals(
                List.of(timeIndex, timeIndex + 1L),
                result.getUpdates().stream()
                        .map(substep ->
                                     substep.getStateIndex())
                        .toList());
        assertEquals(
                Instant.parse("2026-07-26T12:34:56.789Z"),
                IndexUtils.timestampFromIndex(
                        result.getUpdates()
                                .getFirst()
                                .getStateIndex()));
    }

    @Test
    void publishesOneEventAndStoresSharedMembershipsForEveryTarget() {
        InMemoryEventStore store = denseStore();
        SerializedMessage event = event("event-1");
        CommitModels commit = commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event)
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1"), storedTarget("inventory-1")))
                        .build());

        CommitModelsResult result = store.commitModels(commit).join();

        assertEquals(0L, result.getUpdates().getFirst().getStateIndex());
        assertNotNull(result.getUpdates().getFirst().getEventIndex());
        assertEquals(0L, result.getUpdates().getFirst().getTargets().get(0).getSequenceNumber());
        assertEquals(0L, result.getUpdates().getFirst().getTargets().get(1).getSequenceNumber());
        assertEquals(1, store.getBatch(null, 10, true).size());
        assertSame(event, store.getEvents("order-1").findFirst().orElseThrow());
        assertSame(event, store.getEvents("inventory-1").findFirst().orElseThrow());
    }

    @Test
    void linksAnExistingGlobalEventWithoutRepublishingOrCopyingIt() {
        InMemoryEventStore store = denseStore();
        SerializedMessage source = event("legacy-event");
        store.append(List.of(source)).join();
        var beforeMigration = store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("model-1", -1L, 10)),
                ModelReadBoundary.eventOrCurrent(source.getIndex()), 0L));
        var graphBeforeMigration = store.getModelGraph(new GetModelGraph(
                "model-1", ModelReadBoundary.eventOrCurrent(source.getIndex()),
                1, 10, 0, 0L, false));
        assertFalse(beforeMigration.isExactBoundary());
        assertFalse(graphBeforeMigration.getEvents().isExactBoundary());
        ModelCommitStep migration = ModelCommitStep.builder()
                .event(source)
                .publishEvent(false)
                .targets(List.of(
                        storedTarget("model-1"),
                        storedTarget("model-2")))
                .build();

        CommitModelsResult result = store.commitModels(
                migrationCommit(source.getMessageId(), migration)).join();

        assertEquals(1, store.getBatch(null, 10, true).size());
        assertEquals(source.getIndex(), result.getUpdates().getFirst().getEventIndex());
        assertSame(source, store.getEvents("model-1").findFirst().orElseThrow());
        assertSame(source, store.getEvents("model-2").findFirst().orElseThrow());
        var atSource = store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("model-1", -1L, 10),
                        new ModelEventStreamRequest("model-2", -1L, 10)),
                ModelReadBoundary.event(source.getIndex()), 0L));
        assertEquals(result.getUpdates().getFirst().getStateIndex(), atSource.getStateIndex());
        assertTrue(atSource.isExactBoundary());
        assertTrue(store.getModelGraph(new GetModelGraph(
                "model-1", ModelReadBoundary.eventOrCurrent(source.getIndex()),
                1, 10, 0, 0L, false)).getEvents().isExactBoundary());
        assertEquals(1, atSource.getStreams().getFirst().getMemberships().size());
        assertEquals(1, atSource.getStreams().get(1).getMemberships().size());

        CommitModelsResult duplicate = store.commitModels(
                migrationCommit(source.getMessageId(), migration)).join();
        assertTrue(duplicate.isDuplicate());
        assertEquals(result.getUpdates(), duplicate.getUpdates());
        assertEquals(1, store.getBatch(null, 10, true).size());
        assertEquals(1, store.getEvents("model-1").count());
        assertEquals(1, store.getEvents("model-2").count());
    }

    @Test
    void rejectsMissingOrMismatchedExistingGlobalEventsBeforeWritingModels() {
        InMemoryEventStore store = denseStore();
        SerializedMessage global = event("global-event");
        store.append(List.of(global)).join();
        SerializedMessage mismatched = event("migration-event");
        mismatched.setIndex(global.getIndex());
        SerializedMessage missing = event("missing-event");
        missing.setIndex(global.getIndex() + 1L);

        assertThrows(CompletionException.class, () -> store.commitModels(commit(
                mismatched.getMessageId(),
                ModelCommitStep.builder()
                        .event(mismatched)
                        .targets(List.of(storedTarget("mismatched")))
                        .build())).join());
        assertThrows(CompletionException.class, () -> store.commitModels(commit(
                missing.getMessageId(),
                ModelCommitStep.builder()
                        .event(missing)
                        .targets(List.of(storedTarget("missing")))
                        .build())).join());

        assertEquals(null, modelStream(store, "mismatched").getHead());
        assertEquals(null, modelStream(store, "missing").getHead());
        assertEquals(1, store.getBatch(null, 10, true).size());
    }

    @Test
    void duplicateCommitReturnsDurableResultWithoutWritingAgain() {
        InMemoryEventStore store = denseStore();
        CommitModels first = commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-1"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1")))
                        .build());
        CommitModels retry = commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-2"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1")))
                        .build());

        CommitModelsResult firstResult = store.commitModels(first).join();
        CommitModelsResult retryResult = store.commitModels(retry).join();

        assertEquals(firstResult.getUpdates(), retryResult.getUpdates());
        assertEquals(retry.getRequestId(), retryResult.getRequestId());
        assertTrue(retryResult.isDuplicate());
        assertEquals(1, store.getBatch(null, 10, true).size());
        assertEquals(1, store.getEvents("order-1").count());
    }

    @Test
    void duplicateCommitRetriesTheOriginalDirectMaterialization() {
        InMemoryEventStore store = denseStore();
        AtomicInteger attempts =
                new AtomicInteger();
        store.setModelCommitMaterializer(
                (commit, assigned, excluded) -> {
                    assertEquals(
                            "commit-1",
                            commit.getCommitId());
                    assertEquals(
                            0L,
                            assigned.getFirst()
                                    .getStateIndex());
                    assertTrue(excluded.isEmpty());
                    if (attempts.getAndIncrement()
                        == 0) {
                        throw new IllegalStateException(
                                "search unavailable");
                    }
                    return () -> { };
                });
        CommitModels commit =
                commit(
                        "commit-1",
                        ModelCommitStep.builder()
                                .event(event("event-1"))
                                .publishEvent(true)
                                .targets(
                                        List.of(
                                                storedTarget(
                                                        "order-1")
                                                        .toBuilder()
                                                        .document(
                                                                new ModelDocumentMutation(
                                                                        "orders",
                                                                        null))
                                                        .build()))
                                .build());

        assertThrows(
                CompletionException.class,
                () -> store.commitModels(
                                commit)
                        .join());
        var pendingPosition = store.trackModelUpdates(
                new TrackModelUpdates(-1L, 1, 0L)).join();
        assertEquals(0L, pendingPosition.getCurrentStateIndex());
        assertEquals(-1L, pendingPosition.getMaterializedStateIndex());
        CommitModels retryCommit =
                commit(
                        "commit-1",
                        ModelCommitStep.builder()
                                .event(event("event-2"))
                                .publishEvent(true)
                                .targets(
                                        commit.getSubsteps()
                                                .getFirst()
                                                .getTargets())
                                .build());
        CommitModelsResult retry =
                store.commitModels(
                                retryCommit)
                        .join();

        assertEquals(2, attempts.get());
        assertTrue(retry.isDuplicate());
        var completedPosition = store.trackModelUpdates(
                new TrackModelUpdates(-1L, 1, 0L)).join();
        assertEquals(0L, completedPosition.getMaterializedStateIndex());
        assertEquals(
                1,
                store.getEvents("order-1")
                        .count());
    }

    @Test
    void directMaterializerCanSynchronouslyStartAnotherModelCommit() {
        InMemoryEventStore store = denseStore();
        AtomicBoolean nested = new AtomicBoolean();
        store.setModelCommitMaterializer(
                (commit, assigned, excluded) -> {
                    if (nested.compareAndSet(false, true)) {
                        CompletableFuture.runAsync(() -> store.commitModels(
                                commit(
                                        "nested-commit",
                                        ModelCommitStep.builder()
                                                .event(event("nested-event"))
                                                .targets(List.of(storedTarget("nested-model")))
                                        .build())).join(), operations).join();
                    }
                    return () -> { };
                });
        CommitModels outer = commit(
                "outer-commit",
                ModelCommitStep.builder()
                        .event(event("outer-event"))
                        .targets(List.of(storedTarget("outer-model")
                                                 .toBuilder()
                                                 .document(new ModelDocumentMutation(
                                                         "models", null))
                                                 .build()))
                        .build());

        assertTimeoutPreemptively(
                Duration.ofSeconds(2),
                () -> store.commitModels(outer).join());
        assertNotNull(modelStream(store, "outer-model").getHead());
        assertNotNull(modelStream(store, "nested-model").getHead());
    }

    @Test
    void concurrentAppendAndPublishingModelCommitUseConsistentLockOrder() {
        BlockingNotificationEventStore store = new BlockingNotificationEventStore();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            CompletableFuture<Void> append = CompletableFuture.runAsync(
                    () -> store.append(List.of(event("ordinary-event"))).join(), operations);
            try {
                store.notificationStarted.await();
                AtomicReference<Thread> commitThread = new AtomicReference<>();
                CompletableFuture<Void> commit = CompletableFuture.runAsync(() -> {
                    commitThread.set(Thread.currentThread());
                    store.commitModels(commit(
                            "model-commit",
                            ModelCommitStep.builder()
                                    .event(event("model-event"))
                                    .publishEvent(true)
                                    .targets(List.of(storedTarget("model-1")))
                                    .build())).join();
                }, operations);
                while (commitThread.get() == null
                       || commitThread.get().getState() != Thread.State.BLOCKED) {
                    // Let the preemptive timeout release the notification latch, even if the contender never starts.
                    Thread.sleep(1);
                }
                store.continueNotification.countDown();
                append.join();
                commit.join();
            } finally {
                store.continueNotification.countDown();
            }
        });

        assertEquals(List.of("ordinary-event", "model-event"),
                     store.getBatch(null, 10, true).stream()
                             .map(SerializedMessage::getMessageId)
                             .toList());
        assertNotNull(modelStream(store, "model-1").getHead());
    }

    @Test
    void nonStoredStateUpdateMarksHistoryIncompleteWithoutAdvancingStream() {
        InMemoryEventStore store = denseStore();
        CommitModels commit = commit(
                "commit-1",
                ModelCommitStep.builder()
                        .targets(List.of(ModelCommitTarget.builder()
                                                 .modelId("document-1")
                                                 .modelType("example.Document")
                                                 .updateState(true)
                                                 .relationships(List.of())
                                                 .build()))
                        .build());

        CommitModelsResult result = store.commitModels(commit).join();

        var target = result.getUpdates().getFirst().getTargets().getFirst();
        assertEquals(-1L, target.getSequenceNumber());
        assertFalse(target.isHistoryComplete());
        assertEquals(0, store.getEvents("document-1").count());
        assertEquals(0, store.getBatch(null, 10, true).size());
    }

    @Test
    void batchReadDeduplicatesSharedPayloadAcrossTargetStreams() {
        InMemoryEventStore store = denseStore();
        SerializedMessage event = event("event-1");
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event)
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1"), storedTarget("inventory-1")))
                        .build())).join();

        var result = store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("order-1", -1L, 10),
                        new ModelEventStreamRequest("inventory-1", -1L, 10)),
                ModelReadBoundary.current(), 0L));

        assertEquals(0L, result.getStateIndex());
        assertEquals(1, result.getPayloads().size());
        assertSame(event, result.getPayloads().getFirst().getEvent());
        assertEquals(2, result.getStreams().size());
        assertEquals(0L, result.getStreams().get(0).getHead().getSequenceNumber());
        assertEquals(0L, result.getStreams().get(1).getHead().getSequenceNumber());
        assertEquals(0L, result.getStreams().get(0).getMemberships().getFirst().getStateIndex());
        assertEquals(0L, result.getStreams().get(1).getMemberships().getFirst().getStateIndex());
    }

    @Test
    void batchReadResolvesPublishedEventBoundaryInsideTheLoadRequest() {
        InMemoryEventStore store = denseStore();
        SerializedMessage published = event("published");
        store.commitModels(commit(
                "published-commit",
                ModelCommitStep.builder()
                        .event(published)
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();
        store.commitModels(commit(
                "later-store-only",
                ModelCommitStep.builder()
                        .event(event("later"))
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();

        var result = store.getModelEvents(
                new GetModelEvents(
                        List.of(new ModelEventStreamRequest(
                                "order-1", -1L, 10)),
                        ModelReadBoundary.commit("published-commit", 0), 0L));

        assertEquals(0L, result.getStateIndex());
        assertEquals(
                0L,
                result.getStreams().getFirst()
                        .getHead().getSequenceNumber());
        assertEquals(
                1,
                result.getStreams().getFirst()
                        .getMemberships().size());
    }

    @Test
    void batchReadBoundsUniquePayloadBytesAndAlwaysReturnsTheOldestPayload() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("shared"))
                        .targets(List.of(storedTarget("order-1"), storedTarget("inventory-1")))
                        .build(),
                ModelCommitStep.builder()
                        .event(event("next"))
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();

        var result = store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("order-1", -1L, 10),
                        new ModelEventStreamRequest("inventory-1", -1L, 10)),
                ModelReadBoundary.current(), 1L));

        assertEquals(1, result.getPayloads().size());
        assertEquals(0L, result.getPayloads().getFirst().getStateIndex());
        assertEquals(1, result.getStreams().getFirst().getMemberships().size());
        assertEquals(1, result.getStreams().getLast().getMemberships().size());
    }

    @Test
    void batchReadDoesNotSkipAnExcludedEarlierStateFromAnotherStream() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("a0"))
                        .targets(List.of(storedTarget("a")))
                        .build(),
                ModelCommitStep.builder()
                        .event(event("a1"))
                        .targets(List.of(storedTarget("a")))
                        .build(),
                ModelCommitStep.builder()
                        .event(event("b0"))
                        .targets(List.of(storedTarget("b")))
                        .build())).join();

        var result = store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("a", -1L, 1),
                        new ModelEventStreamRequest("b", -1L, 1)),
                ModelReadBoundary.current(), 0L));

        assertEquals(List.of(0L), result.getPayloads().stream()
                .map(payload -> payload.getStateIndex()).toList());
        assertEquals(1, result.getStreams().getFirst().getMemberships().size());
        assertTrue(result.getStreams().getLast().getMemberships().isEmpty());
    }

    @Test
    void headOnlyAndHistoricalReadsUseTheRequestedStateBoundary() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-1"))
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();
        store.commitModels(new CommitModels(
                "commit-2", 0L, List.of("order-1"),
                List.of(ModelCommitStep.builder()
                                .event(event("event-2"))
                                .targets(List.of(storedTarget("order-1")))
                                .build()),
                ModelConflictPolicy.ACCEPT, Guarantee.STORED, true)).join();

        var historical = store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", -1L, 0)),
                ModelReadBoundary.state(0L, false), 0L));
        var current = store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", -1L, 0)),
                ModelReadBoundary.current(), 0L));

        assertEquals(0L, historical.getStateIndex());
        assertEquals(0L, historical.getStreams().getFirst().getHead().getSequenceNumber());
        assertEquals(1L, current.getStateIndex());
        assertEquals(1L, current.getStreams().getFirst().getHead().getSequenceNumber());
        assertTrue(historical.getPayloads().isEmpty());
        assertTrue(current.getPayloads().isEmpty());

        for (long cursor : new long[]{1L, 99L}) {
            var tail = store.getModelEvents(new GetModelEvents(
                    List.of(new ModelEventStreamRequest("order-1", cursor, 10)),
                    ModelReadBoundary.current(), 0L));
            assertTrue(tail.getPayloads().isEmpty());
            assertTrue(tail.getStreams().getFirst().getMemberships().isEmpty());
            assertEquals(current.getStreams().getFirst().getHead(), tail.getStreams().getFirst().getHead());
            var oldTail = store.getModelEvents(new GetModelEvents(
                    List.of(new ModelEventStreamRequest("order-1", cursor, 10)),
                    ModelReadBoundary.state(0L, false), 0L));
            assertTrue(oldTail.getPayloads().isEmpty());
            assertEquals(historical.getStreams().getFirst().getHead(), oldTail.getStreams().getFirst().getHead());
        }
        var suffix = store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", 0L, 10)),
                ModelReadBoundary.current(), 0L));
        assertEquals(List.of(1L), suffix.getPayloads().stream().map(payload -> payload.getStateIndex()).toList());
    }

    @Test
    void publicationFailureLeavesEveryModelStreamUntouched() {
        InMemoryEventStore store =
                new InMemoryEventStore(
                        Duration.ofMinutes(2),
                        () -> 0L) {
            @Override
            public CompletableFuture<Void> append(List<SerializedMessage> messages) {
                return CompletableFuture.failedFuture(new IllegalStateException("simulated"));
            }
        };
        CommitModels commit = commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-1"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1")))
                        .build(),
                ModelCommitStep.builder()
                        .event(event("event-2"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("inventory-1")))
                        .build());

        assertThrows(CompletionException.class, () -> store.commitModels(commit).join());

        var result = store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("order-1", -1L, 10),
                        new ModelEventStreamRequest("inventory-1", -1L, 10)),
                ModelReadBoundary.current(), 0L));
        assertEquals(-1L, result.getStateIndex());
        assertTrue(result.getPayloads().isEmpty());
        assertTrue(result.getStreams().stream().allMatch(stream -> stream.getHead() == null));
        assertEquals(0, store.getBatch(null, 10, true).size());
    }

    @Test
    void acceptPolicyRequestsRebaseBeforeCommittingAgainstAStaleReadBoundary() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-1"))
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();

        CommitModels stale = commit(
                "commit-2", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("event-2"))
                        .targets(List.of(storedTarget("order-1")))
                        .build());

        CommitModelsResult rebase = store.commitModels(stale).join();

        assertTrue(rebase.isRebaseRequired());
        assertEquals(0L, rebase.getRebaseStateIndex());
        assertEquals(1, store.getEvents("order-1").count());

        CommitModelsResult result = store.commitModels(commit(
                stale.getCommitId(), rebase.getRebaseStateIndex(),
                ModelConflictPolicy.ACCEPT, stale.getSubsteps().toArray(ModelCommitStep[]::new))).join();

        assertTrue(result.isAccepted());
        assertEquals(1L, result.getUpdates().getFirst().getStateIndex());
        assertEquals(2, store.getEvents("order-1").count());
    }

    @Test
    void failPolicyRejectsBeforePublicationAndDoesNotRetainTheCommitId() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "commit-1",
                ModelCommitStep.builder()
                        .event(event("event-1"))
                        .targets(List.of(storedTarget("order-1")))
                        .build())).join();
        ModelCommitStep staleSubstep = ModelCommitStep.builder()
                .event(event("event-2"))
                .publishEvent(true)
                .targets(List.of(storedTarget("order-1")))
                .build();

        CommitModelsResult rejected = store.commitModels(commit(
                "retryable-commit", -1L, ModelConflictPolicy.FAIL, staleSubstep)).join();

        assertFalse(rejected.isAccepted());
        assertFalse(rejected.isRetryAllowed());
        assertEquals("order-1", rejected.getConflicts().getFirst().getModelId());
        assertEquals(0L, rejected.getConflicts().getFirst().getCurrentStateIndex());
        assertEquals(-1L, rejected.getConflicts().getFirst().getCurrentRelationStateIndex());
        assertEquals(0, store.getBatch(null, 10, true).size());
        assertEquals(0L, store.getModelEvents(
                new GetModelEvents(
                        List.of(), ModelReadBoundary.current(), 0L)).getStateIndex());

        CommitModelsResult rebase = store.commitModels(commit(
                "retryable-commit", -1L, ModelConflictPolicy.ACCEPT, staleSubstep)).join();
        assertTrue(rebase.isRebaseRequired());

        CommitModelsResult accepted = store.commitModels(commit(
                "retryable-commit", rebase.getRebaseStateIndex(),
                ModelConflictPolicy.ACCEPT, staleSubstep)).join();
        assertTrue(accepted.isAccepted());
    }

    @Test
    void relationAwarePolicyAllowsRetryWhenOnlyModelStateChanged() {
        InMemoryEventStore store = denseStore();
        ModelCommitTarget target = storedTarget("order-1").toBuilder()
                .updateRelationships(true)
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId("customer-1")
                                               .parentType("Customer")
                                               .path("orders")
                                               .build()))
                .build();
        store.commitModels(commit(
                "commit-1", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-1"))
                        .targets(List.of(target)).build())).join();
        store.commitModels(commit(
                "commit-2", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-2"))
                        .targets(List.of(target)).build())).join();

        CommitModelsResult result = store.commitModels(commit(
                "commit-3", 0L, ModelConflictPolicy.RETRY,
                ModelCommitStep.builder().event(event("event-3"))
                        .targets(List.of(target)).build())).join();

        assertFalse(result.isAccepted());
        assertTrue(result.isRetryAllowed());
        assertEquals(1L, result.getConflicts().getFirst().getCurrentStateIndex());
        assertEquals(0L, result.getConflicts().getFirst().getCurrentRelationStateIndex());
    }

    @Test
    void retryPolicyAllowsFreshEvaluationWhenARelevantRelationshipChanged() {
        InMemoryEventStore store = denseStore();
        ModelCommitTarget initial = storedTarget("order-1").toBuilder()
                .updateRelationships(true)
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId("customer-1")
                                               .parentType("Customer")
                                               .path("orders")
                                               .build()))
                .build();
        ModelCommitTarget moved = initial.toBuilder()
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId("customer-2")
                                               .parentType("Customer")
                                               .path("orders")
                                               .build()))
                .build();
        store.commitModels(commit(
                "commit-1", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-1"))
                        .targets(List.of(initial)).build())).join();
        store.commitModels(commit(
                "commit-2", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-2"))
                        .targets(List.of(moved)).build())).join();

        CommitModelsResult result = store.commitModels(commit(
                "commit-3", 0L, ModelConflictPolicy.RETRY,
                ModelCommitStep.builder().event(event("event-3"))
                        .targets(List.of(initial)).build())).join();

        assertFalse(result.isAccepted());
        assertTrue(result.isRetryAllowed());
        assertEquals(1L, result.getConflicts().getFirst().getCurrentRelationStateIndex());
    }

    @Test
    void staleUnchangedRelationshipDoesNotOverwriteTheCurrentEdge() {
        InMemoryEventStore store = denseStore();
        ModelCommitTarget attached = storedTarget("order-1").toBuilder()
                .updateRelationships(true)
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId("customer-1")
                                               .parentType("Customer")
                                               .path("orders")
                                               .build()))
                .build();
        ModelCommitTarget moved = attached.toBuilder()
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId("customer-2")
                                               .parentType("Customer")
                                               .path("orders")
                                               .build()))
                .build();
        store.commitModels(commit(
                "attach", -1L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-1"))
                        .targets(List.of(attached)).build())).join();
        store.commitModels(commit(
                "move", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-2"))
                        .targets(List.of(moved)).build())).join();
        CommitModelsResult rebase = store.commitModels(commit(
                "stale-rename", 0L, ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-3"))
                        .targets(List.of(attached)).build())).join();
        assertTrue(rebase.isRebaseRequired());
        store.commitModels(commit(
                "stale-rename", rebase.getRebaseStateIndex(), ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder().event(event("event-3"))
                        .targets(List.of(moved)).build())).join();

        CommitModelsResult result = store.commitModels(commit(
                "probe", 1L, ModelConflictPolicy.RETRY,
                ModelCommitStep.builder().event(event("event-4"))
                        .targets(List.of(moved)).build())).join();

        assertFalse(result.isAccepted());
        assertTrue(result.isRetryAllowed());
        assertEquals(1L, result.getConflicts().getFirst().getCurrentRelationStateIndex());
    }

    @Test
    void parentDeleteDetachesAChildAndAnOrdinaryChildWriteDoesNotReattachIt() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-parent", -1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("parent"))
                        .targets(List.of(
                                storedTarget("parent-1")))
                        .build())).join();
        ModelCommitTarget attached =
                storedTarget("child-1").toBuilder()
                        .updateRelationships(true)
                        .relationships(List.of(
                                ModelRelationship.builder()
                                        .parentId("parent-1")
                                        .parentType("Parent")
                                        .path("children")
                                        .build()))
                        .build();
        store.commitModels(commit(
                "create-child", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("child"))
                        .targets(List.of(attached))
                        .build())).join();

        ModelCommitTarget deletedParent =
                storedTarget("parent-1").toBuilder()
                        .delete(true)
                        .updateRelationships(true)
                        .relationships(List.of())
                        .build();
        store.commitModels(commit(
                "delete-parent", 1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("delete"))
                        .targets(List.of(deletedParent))
                        .build())).join();

        assertEquals(
                1,
                store.getModelGraph(new GetModelGraph(
                                "parent-1", ModelReadBoundary.state(1L, false),
                                1, 10, 0, 0L, false))
                        .getEdges().size());
        assertEquals(
                1,
                store.getModelGraph(new GetModelGraph(
                                "parent-1", ModelReadBoundary.state(1L, false),
                                -1, -1, 0, 0L, false))
                        .getEdges().size());
        assertTrue(
                store.getModelGraph(new GetModelGraph(
                                "parent-1", ModelReadBoundary.state(2L, false),
                                1, 10, 0, 0L, false))
                        .getEdges().isEmpty());
        assertEquals(
                1,
                store.getModelGraph(new GetModelGraph(
                                "parent-1", ModelReadBoundary.state(2L, false).asBefore(),
                                1, 10, 0, 0L, false))
                        .getEdges().size());
        assertEquals(
                "parent-1",
                store.getModelGraph(GetModelGraph.ancestors(
                                List.of("child-1"), ModelReadBoundary.state(1L, false),
                                1, 10, 0, 0L))
                        .getEdges().getFirst().getParentId());
        assertEquals("parent-1", store.getModelGraph(GetModelGraph.ancestors(
                        List.of("child-1"), ModelReadBoundary.state(2L, false).asBefore(),
                        1, 10, 0, 0L)).getEdges().getFirst().getParentId());
        var closed = GetModelGraph.ancestors(List.of("child-1"), ModelReadBoundary.state(2L, false), 1, 10, 0, 0L);
        assertTrue(store.getModelGraph(closed).getEdges().isEmpty());
        assertNull(store.getModelGraph(closed).getSinceStateIndex());
        // A relationship period also returns the relationship that ended within it, with its validity.
        var period = store.getModelGraph(closed.withSinceStateIndex(1L));
        assertEquals(1L, period.getSinceStateIndex());
        assertEquals(2L, period.getEvents().getStateIndex());
        assertEquals(1, period.getEdges().size());
        assertEquals("parent-1", period.getEdges().getFirst().getParentId());
        assertEquals(1L, period.getEdges().getFirst().getValidFrom());
        assertEquals(2L, period.getEdges().getFirst().getValidUntil());
        assertThrows(IllegalArgumentException.class, () -> store.getModelGraph(closed.withSinceStateIndex(3L)));

        ModelCommitTarget ordinaryChildUpdate =
                storedTarget("child-1");
        store.commitModels(commit(
                "rename-child", 2L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("rename"))
                        .targets(List.of(
                                ordinaryChildUpdate))
                        .build())).join();

        assertTrue(
                store.getModelGraph(new GetModelGraph(
                                "parent-1", ModelReadBoundary.state(3L, false),
                                1, 10, 0, 0L, false))
                        .getEdges().isEmpty());
    }

    @Test
    void staleCascadeDeleteRebasesWhenAChildWasAttachedAfterItsReadBoundary() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-parent", -1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("parent"))
                        .targets(List.of(storedTarget("parent-1")))
                        .build())).join();
        store.commitModels(commit(
                "create-child", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("child"))
                        .targets(List.of(storedTarget("child-1").toBuilder()
                                                 .updateRelationships(true)
                                                 .relationships(List.of(
                                                         ModelRelationship.builder()
                                                                 .parentId("parent-1")
                                                                 .parentType("Parent")
                                                                 .path("children")
                                                                 .build()))
                                                 .build()))
                        .build())).join();
        ModelCommitTarget staleCascadeDelete = storedTarget("parent-1").toBuilder()
                .delete(true)
                .cascadeDelete(true)
                .updateRelationships(true)
                .relationships(List.of())
                .build();

        CommitModelsResult result = store.commitModels(commit(
                "delete-parent", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("delete"))
                        .targets(List.of(staleCascadeDelete))
                        .build())).join();

        assertTrue(result.isRebaseRequired());
        assertEquals("parent-1", result.getConflicts().getFirst().getModelId());
        assertEquals(1L, result.getConflicts().getFirst().getCurrentRelationStateIndex());
        assertFalse(modelStream(store, "parent-1").getHead().isDeleted());
    }

    @Test
    void staleCascadeDeleteRebasesWhenADeepDescendantIsMissingFromThePlan() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-parent", -1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("parent"))
                        .targets(List.of(storedTarget("parent-1")))
                        .build())).join();
        store.commitModels(commit(
                "create-child", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("child"))
                        .targets(List.of(ownedTarget("child-1", "parent-1")))
                        .build())).join();
        store.commitModels(commit(
                "create-grandchild", 1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("grandchild"))
                        .targets(List.of(ownedTarget("grandchild-1", "child-1")))
                        .build())).join();

        CommitModelsResult result = store.commitModels(commit(
                "delete-incomplete-tree", 1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("delete"))
                        .targets(List.of(
                                cascadeDeleteTarget("parent-1"),
                                deleteTarget("child-1")))
                        .build())).join();

        assertTrue(result.isRebaseRequired());
        assertEquals("parent-1", result.getConflicts().getFirst().getModelId());
        assertEquals(2L, result.getConflicts().getFirst().getCurrentRelationStateIndex());
        assertFalse(modelStream(store, "parent-1").getHead().isDeleted());
        assertFalse(modelStream(store, "child-1").getHead().isDeleted());
    }

    @Test
    void deletionPlanIncludesDetachedAndExternallySharedDescendantsWithoutMutating() {
        InMemoryEventStore store =
                denseStore();
        store.commitModels(commit(
                "create-parent", -1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("parent"))
                        .publishEvent(true)
                        .targets(List.of(
                                storedTarget("parent-1")))
                        .build())).join();
        ModelCommitTarget child =
                storedTarget("child-1")
                        .toBuilder()
                        .updateRelationships(true)
                        .relationships(List.of(
                                ModelRelationship.builder()
                                        .parentId("parent-1")
                                        .path("children")
                                        .build(),
                                ModelRelationship.builder()
                                        .parentId("other-parent")
                                        .path("children")
                                        .build()))
                        .build();
        store.commitModels(commit(
                "create-child", 0L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("child"))
                        .publishEvent(true)
                        .targets(List.of(child))
                        .build())).join();
        store.commitModels(commit(
                "delete-parent", 1L,
                ModelConflictPolicy.ACCEPT,
                ModelCommitStep.builder()
                        .event(event("deleted"))
                        .targets(List.of(
                                storedTarget("parent-1")
                                        .toBuilder()
                                        .delete(true)
                                        .updateRelationships(true)
                                        .relationships(List.of())
                                        .build()))
                        .build())).join();

        var plan = store.planModelDeletion(
                new PlanModelDeletion(
                        "parent-1",
                        ModelDeletionCascade.DESCENDANTS,
                        10, 100, 10));

        assertEquals(
                2, plan.getModelCount());
        assertEquals(
                1,
                plan.getExternallySharedModelCount());
        assertEquals(
                3L,
                plan.getStoredEventMembershipCount());
        assertEquals(
                2L,
                plan.getPublishedEventCount());
        assertEquals(
                List.of("child-1", "parent-1"),
                plan.getSampleModelIds());
        assertEquals(
                1,
                store.getEvents("child-1").count());
        assertEquals(
                2,
                store.getEvents("parent-1").count());

        var deleted = store.deleteModel(
                DeleteModel.builder()
                        .deletionId(
                                "erase-parent")
                        .modelId("parent-1")
                        .cascade(
                                ModelDeletionCascade.NONE)
                        .maxDepth(0)
                        .maxModels(1)
                        .build()).join();

        assertEquals(
                1,
                deleted.getDeletedModelCount());
        assertEquals(
                2L,
                deleted
                        .getDeletedEventMembershipCount());
        assertEquals(
                1L,
                deleted
                        .getRetainedPublishedEventCount());
        assertTrue(
                store.deleteModel(
                                DeleteModel.builder()
                                        .deletionId(
                                                "erase-parent")
                                        .modelId(
                                                "parent-1")
                                        .cascade(
                                                ModelDeletionCascade.NONE)
                                        .maxDepth(0)
                                        .maxModels(1)
                                        .build())
                        .join()
                        .isDuplicate());

        var followupPlan =
                store.planModelDeletion(
                        new PlanModelDeletion(
                                "parent-1",
                                ModelDeletionCascade.DESCENDANTS,
                                10, 100, 10));
        assertEquals(
                2,
                followupPlan.getModelCount());
        assertEquals(
                List.of(
                        "child-1", "parent-1"),
                followupPlan.getSampleModelIds());
        assertEquals(
                2,
                store.getBatch(
                                null, 10, true)
                        .size());

        assertThrows(
                CompletionException.class,
                () -> store.commitModels(
                                commit(
                                        "recreate-parent",
                                        ModelCommitStep
                                                .builder()
                                                .event(
                                                        event(
                                                                "again"))
                                                .targets(
                                                        List.of(
                                                                storedTarget(
                                                                        "parent-1")))
                                                .build()))
                        .join());
    }

    @Test
    void descendantDeletionRequiresTheCurrentPlanFingerprint() {
        InMemoryEventStore store =
                denseStore();
        ModelCommitTarget child =
                storedTarget("child")
                        .toBuilder()
                        .updateRelationships(true)
                        .relationships(List.of(
                                ModelRelationship.builder()
                                        .parentId("parent")
                                        .build()))
                        .build();
        store.commitModels(commit(
                "create-child",
                ModelCommitStep.builder()
                        .event(event("child"))
                        .targets(List.of(child))
                        .build())).join();
        var plan =
                store.planModelDeletion(
                        new PlanModelDeletion(
                                "parent",
                                ModelDeletionCascade.DESCENDANTS,
                                10, 100, 10));

        assertThrows(
                CompletionException.class,
                () -> store.deleteModel(
                                DeleteModel.builder()
                                        .deletionId(
                                                "stale")
                                        .modelId("parent")
                                        .cascade(
                                                ModelDeletionCascade.DESCENDANTS)
                                        .planFingerprint(
                                                "not-the-plan")
                                        .maxDepth(10)
                                        .maxModels(100)
                                        .build())
                        .join());

        var result = store.deleteModel(
                DeleteModel.builder()
                        .deletionId("confirmed")
                        .modelId("parent")
                        .cascade(
                                ModelDeletionCascade.DESCENDANTS)
                        .planFingerprint(
                                plan.getFingerprint())
                        .maxDepth(
                                plan.getMaxDepth())
                        .maxModels(
                                plan.getMaxModels())
                        .build()).join();

        assertEquals(
                2,
                result.getDeletedModelCount());
        var streams = store.getModelEvents(
                new GetModelEvents(
                        List.of(
                                new ModelEventStreamRequest(
                                        "parent", -1L, 10),
                                new ModelEventStreamRequest(
                                        "child", -1L, 10)),
                        ModelReadBoundary.current(), 0L));
        assertTrue(
                streams.getStreams()
                        .stream()
                        .allMatch(stream ->
                                          stream.getHead()
                                          == null));
    }

    @Test
    void deletionPlanFailsInsteadOfReturningATruncatedClosure() {
        InMemoryEventStore store =
                denseStore();
        ModelCommitTarget child =
                storedTarget("child")
                        .toBuilder()
                        .updateRelationships(true)
                        .relationships(List.of(
                                ModelRelationship.builder()
                                        .parentId("parent")
                                        .build()))
                        .build();
        store.commitModels(commit(
                "create-child",
                ModelCommitStep.builder()
                        .event(event("child"))
                        .targets(List.of(child))
                        .build())).join();

        assertThrows(
                IllegalArgumentException.class,
                () -> store.planModelDeletion(
                        new PlanModelDeletion(
                                "parent",
                                ModelDeletionCascade.DESCENDANTS,
                                0, 100, 10)));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.planModelDeletion(
                        new PlanModelDeletion(
                                "parent",
                                ModelDeletionCascade.DESCENDANTS,
                                10, 1, 10)));
    }

    @Test
    void validatesWholeCommitBeforePublishingAnything() {
        InMemoryEventStore store = denseStore();
        CommitModels commit = new CommitModels(
                "invalid", -1L, List.of("order-1"),
                List.of(
                        ModelCommitStep.builder()
                                .event(event("event-1"))
                                .publishEvent(true)
                                .targets(List.of(storedTarget("order-1")))
                                .build(),
                        ModelCommitStep.builder()
                                .event(event("event-2"))
                                .publishEvent(true)
                                .targets(List.of(storedTarget("missing-read-model")))
                                .build()),
                ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);

        assertThrows(CompletionException.class, () -> store.commitModels(commit).join());
        assertEquals(0, store.getBatch(null, 10, true).size());
        assertEquals(-1L, store.getModelEvents(
                new GetModelEvents(
                        List.of(), ModelReadBoundary.current(), 0L)).getStateIndex());
    }

    @Test
    void rejectsModelTypeChangesBeforePublishingAnything() {
        InMemoryEventStore store = denseStore();
        store.commitModels(commit(
                "create-typed",
                ModelCommitStep.builder()
                        .event(event("created"))
                        .publishEvent(true)
                        .targets(List.of(storedTarget("order-1").toBuilder()
                                                 .modelType("old").build()))
                        .build())).join();

        assertThrows(
                CompletionException.class,
                () -> store.commitModels(commit(
                        "change-type", 0L, ModelConflictPolicy.ACCEPT,
                        ModelCommitStep.builder()
                                .event(event("rejected"))
                                .publishEvent(true)
                                .targets(List.of(storedTarget("order-1").toBuilder()
                                                         .modelType("new").build()))
                                .build())).join());

        assertEquals(1, store.getBatch(null, 10, true).size());
        assertEquals("old", modelStream(store, "order-1").getHead().getModelType());
        assertEquals(0L, store.getModelEvents(
                new GetModelEvents(
                        List.of(), ModelReadBoundary.current(), 0L)).getStateIndex());
    }

    @Test
    void rejectsDynamicRelationshipCyclesBeforePublishingOrMutating() {
        InMemoryEventStore store = denseStore();
        ModelCommitTarget child = storedTarget("b")
                .toBuilder()
                .updateRelationships(true)
                .relationships(List.of(
                        ModelRelationship.builder()
                                .parentId("a")
                                .build()))
                .build();
        store.commitModels(commit(
                "create-b",
                ModelCommitStep.builder()
                        .event(event("event-b"))
                        .publishEvent(true)
                        .targets(List.of(child))
                        .build())).join();
        ModelCommitTarget cyclic = storedTarget("a")
                .toBuilder()
                .updateRelationships(true)
                .relationships(List.of(
                        ModelRelationship.builder()
                                .parentId("b")
                                .build()))
                .build();

        assertThrows(
                CompletionException.class,
                () -> store.commitModels(
                                commit(
                                        "cycle", 0L,
                                        ModelConflictPolicy.ACCEPT,
                                        ModelCommitStep.builder()
                                                .event(event("event-a"))
                                                .publishEvent(true)
                                                .targets(List.of(cyclic))
                                                .build()))
                        .join());

        assertEquals(1, store.getBatch(null, 10, true).size());
        assertEquals(0, store.getEvents("a").count());
        assertEquals(0L, store.getModelEvents(
                new GetModelEvents(
                        List.of(), ModelReadBoundary.current(), 0L)).getStateIndex());
    }

    @Test
    void rejectsDuplicateAndNegativeBatchRequests() {
        InMemoryEventStore store = denseStore();

        assertThrows(IllegalArgumentException.class, () -> store.getModelEvents(new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("order-1", -1L, 1),
                        new ModelEventStreamRequest("order-1", -1L, 1)),
                ModelReadBoundary.current(), 0L)));
        assertThrows(IllegalArgumentException.class, () -> store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", -1L, -1)),
                ModelReadBoundary.current(), 0L)));
        assertThrows(IllegalArgumentException.class, () -> store.getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", -1L, 1)),
                ModelReadBoundary.current(), -1L)));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.getModelEvents(
                        new GetModelEvents(
                                List.of(),
                                new ModelReadBoundary(
                                        null, "commit", null, null,
                                        false, false, false),
                                0L)));
    }

    /** Commits "target" after reading "early", "late" and "target" itself, with the oldest read as the boundary. */
    private static CommitModels threeReads(String commitId, long boundary, List<Long> readModelStateIndices) {
        CommitModels commit = new CommitModels(
                commitId, boundary, List.of("early", "late", "target"),
                List.of(ModelCommitStep.builder().event(event(commitId)).targets(List.of(storedTarget("target")))
                                .build()),
                ModelConflictPolicy.RETRY, Guarantee.STORED, true);
        commit.setReadModelStateIndices(readModelStateIndices);
        return commit;
    }

    private static long stateAfter(InMemoryEventStore store, String commitId, String modelId, long readStateIndex) {
        return store.commitModels(commit(commitId, readStateIndex, ModelConflictPolicy.RETRY,
                        ModelCommitStep.builder().event(event(commitId)).targets(List.of(storedTarget(modelId))).build()))
                .join().getUpdates().getFirst().getStateIndex();
    }

    @Test
    void readsObservedAtDifferentStatesAreEachCheckedAgainstTheirOwnState() {
        var store = denseStore();
        long early = stateAfter(store, "early", "early", -1L);
        long late = stateAfter(store, "late-2", "late", stateAfter(store, "late-1", "late", early));

        var oneBoundary = store.commitModels(threeReads("one-boundary", early, List.of())).join();
        assertEquals(List.of("late"), oneBoundary.getConflicts().stream().map(c -> c.getModelId()).toList(),
                     "One boundary cannot express that \"late\" was read at a later state than \"early\"");

        var perRead = store.commitModels(threeReads("per-read", early, List.of(early, late, late))).join();
        assertTrue(perRead.getConflicts().isEmpty());
        long committed = perRead.getUpdates().getFirst().getStateIndex();
        assertEquals(committed - 1L, modelStream(store, "target").getMemberships().getFirst().getReadStateIndex(),
                     "A replay reads the dependencies as they were just before the commit");
    }

    @Test
    void readThatChangedAfterItsOwnStateIsAConflict() {
        var store = denseStore();
        long early = stateAfter(store, "early", "early", -1L);
        long staleLate = stateAfter(store, "late-1", "late", early);
        long late = stateAfter(store, "late-2", "late", staleLate);

        var stale = store.commitModels(threeReads("stale", early, List.of(early, staleLate, late))).join();
        assertEquals(List.of("late"), stale.getConflicts().stream().map(c -> c.getModelId()).toList());
        assertEquals(null, modelStream(store, "target").getHead());
    }

    @Test
    void readStateNewerThanTheStoreIsRejected() {
        var store = denseStore();
        long early = stateAfter(store, "early", "early", -1L);
        var failure = assertThrows(Exception.class, () -> store.commitModels(
                threeReads("future", early, List.of(early, early + 9L, early))).join());
        assertTrue(failure.toString().contains("newer than visible stateIndex"), failure::toString);
    }

    private static CommitModels commit(String commitId, ModelCommitStep... substeps) {
        return commit(commitId, -1L, ModelConflictPolicy.ACCEPT, substeps);
    }

    private static CommitModels migrationCommit(
            String commitId,
            ModelCommitStep... substeps) {
        CommitModels commit = commit(commitId, substeps);
        return new CommitModels(
                commit.getCommitId(), commit.getReadStateIndex(),
                commit.getReadModelIds(), commit.getSubsteps(),
                commit.getConflictPolicy(), commit.getGuarantee(),
                commit.isPossibleDuplicate(), true);
    }

    private static InMemoryEventStore denseStore() {
        return new InMemoryEventStore(
                Duration.ofMinutes(2), () -> 0L);
    }

    private static io.fluxzero.common.api.modeling.ModelEventStream
            modelStream(InMemoryEventStore store, String modelId) {
        return store.getModelEvents(new GetModelEvents(
                        List.of(new ModelEventStreamRequest(
                                modelId, -1L, 10)),
                        ModelReadBoundary.current(), 1_024L))
                .getStreams().getFirst();
    }

    private static CommitModels commit(
            String commitId,
            long readStateIndex,
            ModelConflictPolicy conflictPolicy,
            ModelCommitStep... substeps) {
        List<String> readModelIds = List.of(substeps).stream()
                .flatMap(substep -> substep.getTargets().stream())
                .map(ModelCommitTarget::getModelId)
                .distinct()
                .toList();
        return new CommitModels(
                commitId, readStateIndex, readModelIds, List.of(substeps),
                conflictPolicy, Guarantee.STORED, true);
    }

    private static ModelCommitTarget storedTarget(String modelId) {
        return ModelCommitTarget.builder()
                .modelId(modelId)
                .modelType("example.Model")
                .storeEvent(true)
                .updateState(true)
                .relationships(List.of())
                .build();
    }

    private static ModelCommitTarget ownedTarget(
            String modelId,
            String parentId) {
        return storedTarget(modelId).toBuilder()
                .updateRelationships(true)
                .relationships(List.of(ModelRelationship.builder()
                                               .parentId(parentId)
                                               .parentType("example.Model")
                                               .path("children")
                                               .deleteOnParentDeletion(true)
                                               .build()))
                .build();
    }

    private static ModelCommitTarget cascadeDeleteTarget(String modelId) {
        return deleteTarget(modelId).toBuilder()
                .cascadeDelete(true)
                .build();
    }

    private static ModelCommitTarget deleteTarget(String modelId) {
        return storedTarget(modelId).toBuilder()
                .delete(true)
                .updateRelationships(true)
                .relationships(List.of())
                .build();
    }

    private static SerializedMessage event(String messageId) {
        return new SerializedMessage(
                new Data<>(messageId.getBytes(), "event", 0),
                Metadata.empty(), messageId, 1L);
    }

    private static class BlockingNotificationEventStore extends InMemoryEventStore {

        private final AtomicBoolean blockNotification = new AtomicBoolean(true);
        private final CountDownLatch notificationStarted = new CountDownLatch(1);
        private final CountDownLatch continueNotification = new CountDownLatch(1);

        private BlockingNotificationEventStore() {
            super(Duration.ofMinutes(2), () -> 0L);
        }

        @Override
        protected void notifyMonitors(List<SerializedMessage> messages) {
            if (blockNotification.compareAndSet(true, false)) {
                notificationStarted.countDown();
                try {
                    continueNotification.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            super.notifyMonitors(messages);
        }
    }
}
