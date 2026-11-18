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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.eventsourcing.EventBatch;
import io.fluxzero.common.api.eventsourcing.GetEvents;
import io.fluxzero.common.api.eventsourcing.GetEventsResult;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.ModelEventDataBlock;
import io.fluxzero.common.api.modeling.ModelEventPageDecoder;
import io.fluxzero.common.api.modeling.ModelEventPayload;
import io.fluxzero.common.api.modeling.ModelEventStream;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelOutcome;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelCommitWireCodec;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.persisting.eventsourcing.AggregateEventStream;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessageBufferPacker;
import org.msgpack.core.MessagePack;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.fluxzero.common.Guarantee.STORED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class WebSocketEventStoreClientTest {

    @Test
    void explicitProtectedDeletionAndConfirmedPlansRequireSupportOnTheSelectedSession() {
        var client = new RecordingEventStoreClient();
        var session = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        var cascade = io.fluxzero.common.api.modeling.ModelDeletionCascade.DESCENDANTS;
        var plan = new io.fluxzero.common.api.modeling.PlanModelDeletion("model", cascade, true);
        var delete = io.fluxzero.common.api.modeling.DeleteModel.builder()
                .deletionId("delete").modelId("model").cascade(cascade).dropProtectedData(true).build();
        try {
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.PROTECTED_VALUE_ERASURE_HEADER, List.of("2")));
            var commit = commit("protected");
            commit.setProtectedValueKeys(List.of(List.of("fz-protected-1:secret")));
            client.sessions = List.of(session);
            assertFalse(client.sameProtectedNamespace("Tenant", "tenant"));
            assertThrows(UnsupportedOperationException.class, () -> client.sameProtectedNamespaceForWrite("Tenant", "tenant"));
            assertFalse(client.sameProtectedNamespaceForWrite("Tenant", "foreign"));
            assertTrue(client.sameProtectedNamespaceForWrite("Tenant", "Tenant"));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.PROTECTED_VALUE_NAMESPACE_HEADER, List.of("exact")));
            assertFalse(client.sameProtectedNamespaceForWrite("Tenant", "tenant"));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.PROTECTED_VALUE_ERASURE_HEADER, List.of("2"),
                    io.fluxzero.common.websocket.WebSocketCapabilities.PROTECTED_VALUE_NAMESPACE_HEADER, List.of("lowercase")));
            assertTrue(client.sameProtectedNamespace("Tenant", "tenant"));
            assertTrue(client.sameProtectedNamespaceForWrite("Tenant", "tenant"));
            assertFalse(client.sameProtectedNamespace("Tenant", "another"));
            assertEquals(commit, client.adaptRequestForSession(commit, session));
            assertEquals(plan, client.adaptRequestForSession(plan, session));
            assertEquals(delete, client.adaptRequestForSession(delete, session));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(commit, session));
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(plan, session));
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(delete, session));
        } finally { client.close(); }
    }

    @Test
    void outcomesAreOnlySentToAStoreThatKeepsThem() {
        var client = new RecordingEventStoreClient();
        var session = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        try {
            var ordinary = commit("outcome");
            var target = io.fluxzero.common.api.modeling.ModelCommitTarget.builder().modelId("model").storeEvent(true)
                    .updateState(true).relationships(List.of())
                    .outcome(new ModelOutcome(new Data<>(new byte[]{1}, "order", 0))).build();
            var commit = new CommitModels(ordinary.getCommitId(), 0L, List.of("model"),
                    List.of(io.fluxzero.common.api.modeling.ModelCommitStep.builder().targets(List.of(target)).build()),
                    ordinary.getConflictPolicy(), ordinary.getGuarantee(), false);
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.MODEL_OUTCOME_VERSION_HEADER, List.of("1")));
            assertSame(commit, client.adaptRequestForSession(commit, session));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
            var sent = (CommitModels) client.adaptRequestForSession(commit, session);
            assertFalse(sent.hasOutcomes());
            assertEquals(commit.getRequestId(), sent.getRequestId());
            assertSame(ordinary, client.adaptRequestForSession(ordinary, session));
        } finally { client.close(); }
    }

    @Test
    void migrationCapabilityUsesEveryCurrentSessionAndLegacyDeletesRemainAllowed() {
        var client = new RecordingEventStoreClient();
        var oldPeer = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        var newPeer = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        org.mockito.Mockito.when(oldPeer.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
        org.mockito.Mockito.when(newPeer.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                io.fluxzero.common.websocket.WebSocketCapabilities.MODEL_EVENT_EFFECTS_VERSION_HEADER, List.of("1")));
        try {
            client.sessions = List.of(newPeer, oldPeer);
            assertFalse(client.supportsModelEventEffects());
            client.sessions = List.of(newPeer);
            org.junit.jupiter.api.Assertions.assertTrue(client.supportsModelEventEffects());
            client.sessions = List.of(oldPeer);
            assertFalse(client.supportsModelEventEffects());
            var legacy = new CommitModels("legacy-delete", -1L, List.of("parent"),
                    List.of(io.fluxzero.common.api.modeling.ModelCommitStep.builder().event(event(1))
                            .targets(List.of(io.fluxzero.common.api.modeling.ModelCommitTarget.builder()
                                    .modelId("parent").delete(true).build())).build()),
                    io.fluxzero.common.api.modeling.ModelConflictPolicy.RETRY,
                    io.fluxzero.common.Guarantee.STORED, true, true);
            assertEquals(legacy, client.adaptRequestForSession(legacy, oldPeer));
            var cascade = new CommitModels("cascade", -1L, List.of("parent"), List.of(
                    legacy.getSubsteps().getFirst().toBuilder().targets(List.of(
                            io.fluxzero.common.api.modeling.ModelCommitTarget.builder()
                                    .modelId("parent").delete(true).cascadeDelete(true).build())).build(),
                    legacy.getSubsteps().getFirst()),
                    io.fluxzero.common.api.modeling.ModelConflictPolicy.RETRY,
                    io.fluxzero.common.Guarantee.STORED, true, true);
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(cascade, oldPeer));
            assertEquals(cascade, client.adaptRequestForSession(cascade, newPeer));
        } finally { client.close(); }
    }

    @Test
    void capabilityLossOnTheSelectedSessionCompletesLocally() {
        var client = new RecordingEventStoreClient();
        var session = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        var request = new io.fluxzero.common.api.modeling.GetModelReconstruction("model",
                ModelReadBoundary.current(), 10, 1024L, false);
        try {
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.MODEL_RECONSTRUCTION_VERSION_HEADER, List.of("1")));
            org.junit.jupiter.api.Assertions.assertNull(client.localResponseForSession(request, session));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
            var local = (io.fluxzero.common.api.modeling.GetModelReconstructionResult) client.localResponseForSession(request, session);
            assertFalse(local.isSupported());
            assertEquals(request.getRequestId(), local.getRequestId());
            assertEquals(0L, local.getTimestamp());
            org.junit.jupiter.api.Assertions.assertNull(local.toMetric());
        } finally { client.close(); }
    }

    @Test
    void expandsPackedMembershipsForEveryAliasOfTheCanonicalModel() throws Exception {
        GetModelEvents request = new GetModelEvents(
                List.of(
                        new ModelEventStreamRequest("first-code", -1L, 1),
                        new ModelEventStreamRequest("second-code", -1L, 1)),
                ModelReadBoundary.current(), 1_024L);
        SerializedMessage event = new SerializedMessage(
                new Data<>(new byte[]{1}, "event", 0), Metadata.empty(), "event-1", 1L);
        GetModelEventsResult packed = new GetModelEventsResult(
                request.getRequestId(), 11L,
                true,
                List.of(new ModelEventPayload(11L, event)),
                List.of(
                        stream("first-code", "model-1"),
                        stream("second-code", "model-1")),
                new long[0], List.of(), new long[0],
                List.of(new ModelEventDataBlock(membershipBlock("model-1"))));

        GetModelEventsResult expanded =
                ModelEventPageDecoder.expand(request, packed);

        assertEquals(List.of(1, 1), expanded.getStreams().stream()
                .map(stream -> stream.getMemberships().size()).toList());
        assertEquals(List.of("first-code", "second-code"), expanded.getStreams().stream()
                .map(ModelEventStream::getModelId).toList());
    }

    @Test
    void absentAliasNeverReceivesPackedMembershipsOfItsEqualPrimaryId() throws Exception {
        var request = new io.fluxzero.common.api.modeling.GetModelEventsByIdentity(
                List.of(new ModelEventStreamRequest("model-1", -1L, 1),
                        new ModelEventStreamRequest("alias", -1L, 1)), ModelReadBoundary.current(), 1024,
                io.fluxzero.common.api.modeling.GetModelEventsByIdentity.Selection.ALIAS);
        var event = new SerializedMessage(new Data<>(new byte[]{1}, "event", 0), Metadata.empty(), "event-1", 1L);
        var packed = new GetModelEventsResult(request.getRequestId(), 11L, true,
                List.of(new ModelEventPayload(11L, event)),
                List.of(new ModelEventStream("model-1", null, List.of()), stream("alias", "model-1")),
                new long[0], List.of(), new long[0],
                List.of(new ModelEventDataBlock(membershipBlock("model-1"))));
        var expanded = ModelEventPageDecoder.expand(request, packed);
        assertEquals(List.of(0, 1), expanded.getStreams().stream().map(value -> value.getMemberships().size()).toList());
    }

    @Test
    void liveMigrationRequiresCapabilityWithoutChangingLegacyRequests() {
        var client = new RecordingEventStoreClient();
        var session = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        var ordinary = commit("migration");
        var staged = new io.fluxzero.common.api.modeling.CommitModels(ordinary.getCommitId(), ordinary.getReadStateIndex(),
                ordinary.getReadModelIds(), ordinary.getSubsteps(), ordinary.getConflictPolicy(), ordinary.getGuarantee(), true, true);
        var live = new io.fluxzero.common.api.modeling.CommitModelsWithLiveMigrationDocuments(staged);
        try {
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
            assertEquals(staged, client.adaptRequestForSession(staged, session));
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(live, session));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.LIVE_MODEL_MIGRATION_VERSION_HEADER, List.of("1")));
            assertEquals(live, client.adaptRequestForSession(live, session));
        } finally { client.close(); }
    }

    @Test
    void identityRequestsRequireCapabilityWhileLegacyRequestsRemainUsable() {
        var client = new RecordingEventStoreClient();
        var session = mock(io.fluxzero.sdk.common.websocket.WebsocketSession.class);
        var legacy = new GetModelEvents(List.of(), ModelReadBoundary.current(), 0);
        var explicit = new io.fluxzero.common.api.modeling.GetModelEventsByIdentity(
                List.of(), ModelReadBoundary.current(), 0,
                io.fluxzero.common.api.modeling.GetModelEventsByIdentity.Selection.PRIMARY);
        var guarded = new io.fluxzero.common.api.modeling.CommitModelsWithIdentityReads(commit("identity"),
                List.of(new io.fluxzero.common.api.modeling.ModelAliasObservation("missing", null)));
        try {
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of());
            assertEquals(legacy, client.adaptRequestForSession(legacy, session));
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(explicit, session));
            assertThrows(UnsupportedOperationException.class, () -> client.adaptRequestForSession(guarded, session));
            org.mockito.Mockito.when(session.getHandshakeResponseHeaders()).thenReturn(java.util.Map.of(
                    io.fluxzero.common.websocket.WebSocketCapabilities.MODEL_IDENTITY_SELECTION_VERSION_HEADER,
                    List.of("1")));
            assertEquals(explicit, client.adaptRequestForSession(explicit, session));
            assertEquals(guarded, client.adaptRequestForSession(guarded, session));
        } finally { client.close(); }
    }

    @Test
    void preservesModelResultJfrClassificationInConcreteClient() {
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        try {
            assertEquals("MODEL_COMMIT", subject.resultType(List.of(
                    mock(CommitModelsResult.class), mock(CommitModelsResult.class))));
            assertEquals("MODEL_UPDATE", subject.resultType(List.of(mock(TrackModelUpdatesResult.class))));
            assertEquals("RESULT", subject.resultType(List.of(
                    mock(CommitModelsResult.class), mock(TrackModelUpdatesResult.class))));
            assertEquals("RESULT", subject.resultType(List.of()));
        } finally {
            subject.close();
        }
    }

    @Test
    void classifiesCompactModelResultsBeforeRequestCorrelation() throws Exception {
        CommitModelsResult result = CommitModelsResult.acceptedSingleTarget(
                1L, "commit", 2L, 3L, "model", 4L, true);
        ResultBatch decoded = (ResultBatch) ModelCommitWireCodec.tryDecode(
                ModelCommitWireCodec.tryEncode(new ResultBatch(List.of(result))));
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        try {
            assertEquals("MODEL_COMMIT", subject.resultType(decoded.getResults()));
        } finally {
            subject.close();
        }
    }

    @Test
    void completesAlignedModelResultsOncePerRequestOwnedProcessor() {
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        AtomicInteger invocations = new AtomicInteger();
        AtomicReference<List<CommitModelsResult>> processedResults = new AtomicReference<>();
        AtomicReference<List<Object>> processedContexts = new AtomicReference<>();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        ModelCommitBatchingClient.ModelCommitResultProcessor processor =
                (results, contexts) -> {
                    invocations.incrementAndGet();
                    processedResults.set(results);
                    processedContexts.set(contexts);
                    return gate;
                };
        CommitModelsResult first = mock(CommitModelsResult.class);
        CommitModelsResult second = mock(CommitModelsResult.class);

        try {
            CompletableFuture<Void> completion = subject.prepareResultsForTest(
                    List.of(first, second),
                    List.of(
                            new ModelCommitBatchingClient.ModelCommitCompletion("first", processor),
                            new ModelCommitBatchingClient.ModelCommitCompletion("second", processor)));

            assertEquals(1, invocations.get());
            assertEquals(List.of(first, second), processedResults.get());
            assertEquals(List.of("first", "second"), processedContexts.get());
            assertFalse(completion.isDone());

            gate.complete(null);
            completion.join();
        } finally {
            subject.close();
        }
    }

    @Test
    void readyModelCommitBatchSendsFullChunksAndFlushesItsTail() {
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        ModelCommitBatchingClient.ModelCommitBatch batch =
                subject.beginReadyModelCommitBatch();

        try {
            for (int index = 0; index < 256; index++) {
                assertFalse(batch.add(index, commit("commit-" + index)).isDone());
            }
            assertEquals(List.of(256), subject.sentBatchSizes);

            assertFalse(batch.add(256, commit("tail")).isDone());
            assertEquals(List.of(256), subject.sentBatchSizes);

            batch.flush();
            assertEquals(List.of(256, 1), subject.sentBatchSizes);
            batch.flush();
            assertEquals(List.of(256, 1), subject.sentBatchSizes);
        } finally {
            subject.close();
        }
    }

    @Test
    void fixedModelCommitBatchReleasesWhenCommitsAndSkippedSlotsSettle() {
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        ModelCommitBatchingClient.ModelCommitBatch batch =
                subject.beginModelCommitBatch(3);

        try {
            assertFalse(batch.add(0, commit("first")).isDone());
            batch.skip(1);
            assertEquals(List.of(), subject.sentBatchSizes);

            assertFalse(batch.add(2, commit("last")).isDone());
            assertEquals(List.of(2), subject.sentBatchSizes);
            batch.skip(2);
            batch.flush();
            assertEquals(List.of(2), subject.sentBatchSizes);
        } finally {
            subject.close();
        }
    }

    @Test
    void fixedModelCommitBatchRejectsDuplicateCommits() {
        RecordingEventStoreClient subject = new RecordingEventStoreClient();
        ModelCommitBatchingClient.ModelCommitBatch batch =
                subject.beginModelCommitBatch(2);

        try {
            batch.add(0, commit("first"));
            assertThrows(IllegalStateException.class,
                         () -> batch.add(0, commit("duplicate")));
        } finally {
            batch.fail(new IllegalStateException("test complete"));
            subject.close();
        }
    }

    @Test
    void explicitMaxSizeIsAppliedAcrossCountBoundedPages() {
        List<GetEvents> requests = new ArrayList<>();
        List<SerializedMessage> history = events(8, 1);

        AggregateEventStream<SerializedMessage> result = WebSocketEventStoreClient.getEvents(
                "aggregate", -1L, 5, 2, 0L, recordingStore(history, requests, false));

        assertEquals(5, result.count());
        assertEquals(Optional.of(4L), result.getLastSequenceNumber());
        assertEquals(List.of(2, 2, 1), requests.stream().map(GetEvents::getBatchSize).toList());
    }

    @Test
    void byteBoundedShortPagesContinueUntilTheRuntimeReturnsEmpty() {
        List<GetEvents> requests = new ArrayList<>();
        List<SerializedMessage> history = events(3, 3);

        AggregateEventStream<SerializedMessage> result = WebSocketEventStoreClient.getEvents(
                "aggregate", -1L, -1, 4, 5L, recordingStore(history, requests, true));

        assertEquals(3, result.count());
        assertEquals(Optional.of(2L), result.getLastSequenceNumber());
        assertEquals(List.of(-1L, 0L, 1L, 2L),
                     requests.stream().map(GetEvents::getLastSequenceNumber).toList());
        assertTrue(requests.stream().allMatch(request -> request.getMaxBytes() == 5L));
    }

    @Test
    void byteBoundedClientRemainsCompatibleWithCountOnlyRuntime() {
        List<GetEvents> requests = new ArrayList<>();
        List<SerializedMessage> history = events(3, 1);

        AggregateEventStream<SerializedMessage> result = WebSocketEventStoreClient.getEvents(
                "aggregate", -1L, -1, 2, 5L, recordingStore(history, requests, false));

        assertEquals(3, result.count());
        assertEquals(3, requests.size(), "An old Runtime needs one final empty request when byte paging is active");
        assertEquals(List.of(-1L, 1L, 2L), requests.stream().map(GetEvents::getLastSequenceNumber).toList());
    }

    @Test
    void countOnlyClientRetainsLegacyShortPageTermination() {
        List<GetEvents> requests = new ArrayList<>();
        List<SerializedMessage> history = events(3, 1);

        AggregateEventStream<SerializedMessage> result = WebSocketEventStoreClient.getEvents(
                "aggregate", -1L, -1, 2, 0L, recordingStore(history, requests, false));

        assertEquals(3, result.count());
        assertEquals(2, requests.size());
    }

    @Test
    void individuallyOversizedEventDoesNotStopPagination() {
        List<GetEvents> requests = new ArrayList<>();
        List<SerializedMessage> history = List.of(event(8), event(2));

        AggregateEventStream<SerializedMessage> result = WebSocketEventStoreClient.getEvents(
                "aggregate", -1L, -1, 4, 5L, recordingStore(history, requests, true));

        assertEquals(history, result.toList());
        assertEquals(Optional.of(1L), result.getLastSequenceNumber());
        assertEquals(3, requests.size());
    }

    @Test
    void rejectsNonAdvancingNonEmptyPage() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                                                    () -> WebSocketEventStoreClient.getEvents(
                                                            "aggregate", 5L, -1, 2, 10L,
                                                            request -> new GetEventsResult(
                                                                    request.getRequestId(), new EventBatch(
                                                                    "aggregate", List.of(event(1)), false), 5L)));
        assertTrue(error.getMessage().contains("did not advance"));
    }

    @Test
    void rejectsPageThatExceedsRequestedCount() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                                                    () -> WebSocketEventStoreClient.getEvents(
                                                            "aggregate", -1L, 1, 2, 0L,
                                                            request -> new GetEventsResult(
                                                                    request.getRequestId(), new EventBatch(
                                                                    "aggregate", events(2, 1), false), 1L)));
        assertTrue(error.getMessage().contains("at most 1"));
    }

    private static Function<GetEvents, GetEventsResult> recordingStore(
            List<SerializedMessage> history, List<GetEvents> requests, boolean enforceBytes) {
        return request -> {
            requests.add(request);
            int from = Math.min(history.size(), Math.toIntExact(request.getLastSequenceNumber() + 1L));
            int to = Math.min(history.size(), from + request.getBatchSize());
            List<SerializedMessage> page = new ArrayList<>();
            long bytes = 0L;
            for (SerializedMessage event : history.subList(from, to)) {
                if (enforceBytes && request.getMaxBytes() > 0 && !page.isEmpty()
                    && bytes + event.getBytes() > request.getMaxBytes()) {
                    break;
                }
                page.add(event);
                bytes += event.getBytes();
            }
            long lastSequenceNumber = page.isEmpty() ? -1L : from + page.size() - 1L;
            return new GetEventsResult(request.getRequestId(),
                                       new EventBatch(request.getAggregateId(), page, false), lastSequenceNumber);
        };
    }

    private static List<SerializedMessage> events(int count, int bytes) {
        List<SerializedMessage> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            result.add(event(bytes));
        }
        return result;
    }

    private static SerializedMessage event(int bytes) {
        return new SerializedMessage(new Data<>(new byte[bytes], "event", 0), Metadata.empty(), "event", 0L);
    }

    private static CommitModels commit(String id) {
        return new CommitModels(
                id, -1L, List.of(), List.of(),
                ModelConflictPolicy.ACCEPT, STORED, true);
    }

    private static ModelEventStream stream(String requestedId, String modelId) {
        return new ModelEventStream(
                requestedId,
                new ModelHeadState(modelId, "TestModel", 1L, 11L, true, false),
                List.of());
    }

    private static byte[] membershipBlock(String modelId) throws IOException {
        try (MessageBufferPacker packer = MessagePack.newDefaultBufferPacker()) {
            packer.packInt(7);
            packer.packArrayHeader(1);
            packer.packLong(0L);
            packer.packLong(0L);
            packer.packLong(0L);
            packer.packBoolean(true);
            packer.packString("TestModel");
            packer.packString(modelId);
            packer.packLong(11L);
            packer.packLong(7L);
            packer.packLong(10L);
            packer.packString("commit-1");
            packer.packLong(1L);
            packer.packBoolean(true);
            packer.packLong(1L);
            packer.packNil();
            return packer.toByteArray();
        }
    }

    private static final class RecordingEventStoreClient
            extends WebSocketEventStoreClient {
        private final List<Integer> sentBatchSizes = new ArrayList<>();

        private List<io.fluxzero.sdk.common.websocket.WebsocketSession> sessions;

        @Override
        protected List<io.fluxzero.sdk.common.websocket.WebsocketSession> sessionsForCapabilities() {
            return sessions == null ? super.sessionsForCapabilities() : sessions;
        }

        private RecordingEventStoreClient() {
            super(
                    URI.create("ws://localhost/event-sourcing"),
                    8_192,
                    WebSocketClient.newInstance(
                            WebSocketClient.ClientConfig.builder()
                                    .runtimeBaseUrl("ws://localhost")
                                    .name("ready-model-commit-test")
                                    .disableMetrics(true)
                                    .build()),
                    false);
        }

        @Override
        protected void sendPreparedRequests(
                List<? extends PreparedRequest<?>> preparedRequests) {
            sentBatchSizes.add(preparedRequests.size());
        }

        private String resultType(List<RequestResult> results) {
            return jfrResultType(results);
        }

        private CompletableFuture<Void> prepareResultsForTest(
                List<RequestResult> results,
                List<Object> contexts) {
            return prepareResults(results, contexts);
        }
    }
}
