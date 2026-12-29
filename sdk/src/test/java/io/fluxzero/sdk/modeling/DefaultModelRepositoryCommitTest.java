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
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.common.api.modeling.ModelCommitTargetResult;
import io.fluxzero.common.api.modeling.ModelCommitValidator;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelUpdate;
import io.fluxzero.common.api.modeling.ModelUpdateKind;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.common.search.Facet;
import io.fluxzero.common.search.Sortable;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.ModelCommitBatchingClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository.Commit;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class DefaultModelRepositoryCommitTest {

    private final DefaultModelRepository repository = mock(DefaultModelRepository.class);
    private final EventStoreClient eventStoreClient = mock(EventStoreClient.class);
    private final JacksonSerializer serializer = new JacksonSerializer();
    private final Commit protocol = repository.new Commit(
            eventStoreClient, serializer, serializer,
            DispatchInterceptor.noOp, "client-1", serializer,
            GraphProjectionCompletion.ASYNC);

    @Test
    void publishesAStandaloneGraphUpdateWithoutStoringTheDomainEventAsItsReplay() {
        OrderId id = new OrderId("standalone-graph");
        Order before = new Order(id, null, "before", Instant.EPOCH);
        Order after = new Order(id, null, "after", Instant.EPOCH.plusSeconds(1));
        UpdateOrder event = new UpdateOrder(id);
        var transition = Change.applied(
                id.toString(), Order.class, 0L,
                before, after, null, current -> current, false);
        var evaluation = evaluation(
                List.of(id.toString()), substep(event, transition),
                Map.of(id.toString(), after));

        Commit.Outcome prepared =
                protocol.prepare("standalone-graph", evaluation);

        ModelCommitValidator.validate(prepared.commit());
        assertEquals(2, prepared.commit().getSubsteps().size());
        var publication = prepared.commit().getSubsteps().getFirst();
        assertEquals(UpdateOrder.class.getName(), publication.getEvent().getType());
        assertTrue(publication.isPublishEvent());
        assertEquals(1, publication.getTargets().size());
        assertEquals(id.toString(), publication.getTargets().getFirst().getModelId());
        assertNull(publication.getTargets().getFirst().getExpectedSequenceNumber());
        assertFalse(publication.getTargets().getFirst().isStoreEvent());
        assertFalse(publication.getTargets().getFirst().isUpdateState());
        var storage = prepared.commit().getSubsteps().getLast();
        assertEquals(DirectModelUpdate.class.getName(), storage.getEvent().getType());
        assertFalse(storage.isPublishEvent());
        assertEquals(id.toString(), storage.getTargets().getFirst().getModelId());
        assertTrue(storage.getTargets().getFirst().isStoreEvent());
        DirectModelUpdate direct = assertInstanceOf(
                DirectModelUpdate.class,
                serializer.deserializeMessage(
                        storage.getEvent(), MessageType.EVENT).getPayload());
        assertEquals(
                after,
                serializer.deserialize(direct.target(id.toString()).getState()));
        assertEquals(
                List.of(transition.withEffects(true, false, true)),
                List.copyOf(prepared.changes()));
    }

    @Test
    void localAcceptRebaseReevaluatesInline() {
        OrderId id = new OrderId("local-rebase");
        Order before = new Order(id, null, "before", Instant.EPOCH);
        Order stale = new Order(id, null, "stale", Instant.EPOCH.plusMillis(1));
        Order after = new Order(id, null, "after", Instant.EPOCH.plusSeconds(1));
        UpdateOrder event = new UpdateOrder(id);
        var original = evaluation(
                List.of(id.toString()),
                substep(event, Change.applied(
                        id.toString(), Order.class, 0L,
                        before, stale, null, current -> current, false)),
                Map.of(id.toString(), stale));
        var rebased = evaluation(
                51L, List.of(id.toString()), Map.of(id.toString(), Order.class),
                List.of(substep(event, Change.applied(
                        id.toString(), Order.class, 0L,
                        before, after, null, current -> current, false))),
                Map.of(id.toString(), after));
        AtomicInteger commits = new AtomicInteger();
        when(eventStoreClient.commitModels(any())).thenAnswer(invocation -> {
            CommitModels request = invocation.getArgument(0);
            return commits.getAndIncrement() == 0
                    ? CompletableFuture.completedFuture(CommitModelsResult.rebase(
                            request.getRequestId(), request.getCommitId(),
                            List.of(new ModelCommitConflict(id.toString(), 51L, 0L)), 51L))
                    : CompletableFuture.completedFuture(result(request));
        });
        String callerThread = Thread.currentThread().getName();
        AtomicReference<String> rebaseThread = new AtomicReference<>();

        CompletableFuture<Optional<CommitModelsResult>> completion = ModelPipeline.commit(
                protocol, "local-rebase", original, ModelConflictPolicy.ACCEPT,
                ModelPipeline.Retry.accepting((result, current) -> {
                    rebaseThread.set(Thread.currentThread().getName());
                    return CompletableFuture.completedFuture(rebased);
                }), null, -1, false);

        assertTrue(completion.isDone());
        assertTrue(completion.join().orElseThrow().isAccepted());
        assertEquals(callerThread, rebaseThread.get());
    }

    @Test
    void includesTheCompleteRelationshipReplacementWhenAParentChanges() throws Exception {
        OrderId orderId = new OrderId("1");
        CustomerId previousCustomer = new CustomerId("1");
        CustomerId nextCustomer = new CustomerId("2");
        Order before = new Order(
                orderId, previousCustomer, "pending",
                Instant.parse("2026-01-01T00:00:00Z"));
        Order after = new Order(
                orderId, nextCustomer, "confirmed",
                Instant.parse("2026-01-02T00:00:00Z"));
        var evaluation = evaluation(
                List.of(
                        orderId.toString(),
                        previousCustomer.toString(),
                        nextCustomer.toString()),
                substep(
                        new UpdateOrder(orderId),
                        transition(
                                orderId, Order.class, before, after,
                                UpdateOrder.class, "apply", Order.class)),
                Map.of(orderId.toString(), after));
        when(eventStoreClient.commitModels(any()))
                .thenAnswer(invocation ->
                                    CompletableFuture.completedFuture(
                                            result(invocation.getArgument(0))));
        protocol.commit("move-order", evaluation).join();

        ArgumentCaptor<CommitModels> captor =
                ArgumentCaptor.forClass(CommitModels.class);
        verify(eventStoreClient).commitModels(captor.capture());
        var target = captor.getValue().getSubsteps()
                .getFirst().getTargets().getFirst();
        assertTrue(target.isUpdateRelationships());
        assertEquals(1, target.getRelationships().size());
        assertEquals(
                nextCustomer.toString(),
                target.getRelationships().getFirst().getParentId());
        assertEquals(
                Customer.class.getSimpleName(),
                target.getRelationships().getFirst().getParentType());
        assertEquals(
                "orders",
                target.getRelationships().getFirst().getPath());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relationSafeConflictCanReloadAndRetryWithinTheConfiguredBound(boolean asynchronous) throws Exception {
        OrderId orderId = new OrderId("1");
        Order before = new Order(orderId, null, "pending", Instant.parse("2026-01-01T00:00:00Z"));
        Order first = new Order(orderId, null, "confirmed", Instant.parse("2026-01-02T00:00:00Z"));
        Order reloaded = new Order(orderId, null, "confirmed", Instant.parse("2026-01-03T00:00:00Z"));
        var firstEvaluation = evaluation(
                List.of(orderId.toString()),
                substep(
                        new UpdateOrder(orderId),
                        transition(orderId, Order.class, before, first, UpdateOrder.class, "apply", Order.class)),
                Map.of(orderId.toString(), first));
        var reloadedEvaluation = evaluation(
                42L, firstEvaluation.readModelIds(),
                firstEvaluation.readModelTypes(),
                List.of(substep(
                        new UpdateOrder(orderId),
                        transition(
                                orderId, Order.class, before, reloaded,
                                UpdateOrder.class, "apply", Order.class))),
                Map.of(orderId.toString(), reloaded));
        AtomicInteger commits = new AtomicInteger();
        when(eventStoreClient.commitModels(any())).thenAnswer(invocation -> {
            CommitModels request = invocation.getArgument(0);
            return CompletableFuture.completedFuture(
                    commits.getAndIncrement() == 0 ? conflict(request, true) : result(request));
        });
        AtomicInteger reloads = new AtomicInteger();
        Thread caller = Thread.currentThread();

        var completion = ModelPipeline.commit(
                protocol, "commit-1", firstEvaluation,
                ModelConflictPolicy.RETRY,
                ModelPipeline.Retry.conflicts(
                        context -> {
                            if (!asynchronous) {
                                assertSame(caller, Thread.currentThread(), "local retry decision must remain synchronous");
                            }
                            return ModelConflictResolver.retryIfAllowed().resolve(context);
                        }, 1,
                        (conflict, current) -> {
                    if (!asynchronous) {
                        assertSame(caller, Thread.currentThread(), "local reevaluation must remain synchronous");
                    }
                    reloads.incrementAndGet();
                    return CompletableFuture.completedFuture(reloadedEvaluation);
                }), null, -1, asynchronous);
        if (!asynchronous) {
            assertTrue(completion.isDone(), "an immediately completed local retry must finish before returning");
        }
        var result = completion.join();

        assertTrue(result.orElseThrow().isAccepted());
        assertEquals(2, commits.get());
        assertEquals(1, reloads.get());
        ArgumentCaptor<CommitModels> updates =
                ArgumentCaptor.forClass(
                        CommitModels.class);
        verify(eventStoreClient, times(2))
                .commitModels(
                        updates.capture());
        var update =
                updates.getAllValues().getLast()
                        .getSubsteps().getFirst()
                        .getTargets().getFirst()
                        .getDocument().getDocument();
        assertEquals(reloaded, serializer.fromDocument(
                update, Order.class));
    }

    @Test
    void successfulCommitWaitsForTheAuthoritativeStore() throws Exception {
        OrderId id = new OrderId("1");
        Order after = new Order(
                id, null, "confirmed", Instant.parse("2026-01-02T00:00:00Z"));
        var evaluation = evaluation(
                List.of(id.toString()),
                substep(new UpdateOrder(id), transition(
                        id, Order.class, null, after, UpdateOrder.class, "apply", Order.class)),
                Map.of(id.toString(), after));
        CompletableFuture<CommitModelsResult> stored =
                new CompletableFuture<>();
        when(eventStoreClient.commitModels(any()))
                .thenReturn(stored);

        var completion = protocol.commit("commit-1", evaluation);

        assertFalse(completion.isDone());
        ArgumentCaptor<CommitModels> request =
                ArgumentCaptor.forClass(
                        CommitModels.class);
        verify(eventStoreClient)
                .commitModels(request.capture());
        stored.complete(
                result(request.getValue()));
        assertTrue(completion.join().isPresent());
    }

    @Test
    void batchedCommitCompletionAppliesOneRequestOwnedPostCommitGroup() throws Exception {
        OrderId id = new OrderId("batch-completion");
        Order after = new Order(
                id, null, "confirmed", Instant.parse("2026-01-02T00:00:00Z"));
        var evaluation = evaluation(
                List.of(id.toString()),
                substep(new UpdateOrder(id), transition(
                        id, Order.class, null, after, UpdateOrder.class, "apply", Order.class)),
                Map.of(id.toString(), after));
        Commit batchProtocol = repository.new Commit(
                eventStoreClient, serializer, serializer,
                DispatchInterceptor.noOp, "client-1", serializer,
                GraphProjectionCompletion.ASYNC);
        Commit.Outcome prepared =
                batchProtocol.prepare("batch-completion", evaluation);
        CompletableFuture<CommitModelsResult> transport = new CompletableFuture<>();
        ModelCommitBatchingClient.ModelCommitBatch batch = new ModelCommitBatchingClient.ModelCommitBatch() {
            @Override
            public CompletableFuture<CommitModelsResult> add(int slot, CommitModels commit) {
                throw new AssertionError("Missing request-owned completion context");
            }

            @Override
            public CompletableFuture<CommitModelsResult> add(
                    int slot,
                    CommitModels commit,
                    ModelCommitBatchingClient.ModelCommitCompletion completion) {
                return transport.thenCompose(result -> completion.processor()
                        .process(List.of(result), List.of(completion.value()))
                        .thenApply(ignored -> result));
            }

            @Override
            public void skip(int slot) {
            }

            @Override
            public void flush() {
            }

            @Override
            public void fail(Throwable failure) {
                transport.completeExceptionally(failure);
            }
        };

        CompletableFuture<Optional<CommitModelsResult>> completion =
                batchProtocol.commitPrepared(prepared, batch, 0);
        CommitModelsResult result = result(prepared.commit());
        transport.complete(result);

        assertSame(result, completion.join().orElseThrow());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Commit.Outcome>> outcomes =
                ArgumentCaptor.forClass(List.class);
        verify(repository).updateAfterCommit(outcomes.capture());
        assertEquals(1, outcomes.getValue().size());
        assertSame(prepared.commit(), outcomes.getValue().getFirst().commit());
        assertSame(result, outcomes.getValue().getFirst().result());
    }

    @Test
    void createOverStateWithoutStoredEventsFailsOnlyItsOwnCallerInABatchedResultGroup() throws Exception {
        Commit batchProtocol = repository.new Commit(
                eventStoreClient, serializer, serializer,
                DispatchInterceptor.noOp, "client-1", serializer,
                GraphProjectionCompletion.ASYNC);
        Commit.Outcome ordinary = batchProtocol.prepare("ordinary", creation(new SnapshotId("ordinary")));
        Commit.Outcome replacing = batchProtocol.prepare("replacing", creation(new SnapshotId("replacing")));
        CommitModelsResult ordinaryResult = result(ordinary.commit());
        CommitModelsResult replacingResult = result(replacing.commit(), false);
        List<ModelCommitBatchingClient.ModelCommitCompletion> completions = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> transport = new CompletableFuture<>();
        ModelCommitBatchingClient.ModelCommitBatch batch = new ModelCommitBatchingClient.ModelCommitBatch() {
            @Override
            public CompletableFuture<CommitModelsResult> add(int slot, CommitModels commit) {
                throw new AssertionError("Missing request-owned completion context");
            }

            @Override
            public CompletableFuture<CommitModelsResult> add(
                    int slot,
                    CommitModels commit,
                    ModelCommitBatchingClient.ModelCommitCompletion completion) {
                completions.add(completion);
                return transport.thenApply(ignored -> slot == 0 ? ordinaryResult : replacingResult);
            }

            @Override
            public void skip(int slot) {
            }

            @Override
            public void flush() {
            }

            @Override
            public void fail(Throwable failure) {
                transport.completeExceptionally(failure);
            }
        };

        CompletableFuture<Optional<CommitModelsResult>> ordinaryCompletion =
                batchProtocol.commitPrepared(ordinary, batch, 0);
        CompletableFuture<Optional<CommitModelsResult>> replacingCompletion =
                batchProtocol.commitPrepared(replacing, batch, 1);
        // Both results arrive in one frame and are processed as one group before either caller completes.
        completions.getFirst().processor().process(
                List.of(ordinaryResult, replacingResult),
                List.of(completions.get(0).value(), completions.get(1).value())).join();
        transport.complete(null);

        assertSame(ordinaryResult, ordinaryCompletion.join().orElseThrow());
        CompletionException failure = assertThrows(CompletionException.class, replacingCompletion::join);
        assertInstanceOf(EventSourcingException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("replacing")
                   && failure.getCause().getMessage().contains("without stored events"),
                   failure.getCause().getMessage());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Commit.Outcome>> outcomes = ArgumentCaptor.forClass(List.class);
        verify(repository).updateAfterCommit(outcomes.capture());
        assertEquals(List.of(ordinaryResult, replacingResult),
                     outcomes.getValue().stream().map(Commit.Outcome::result).toList(),
                     "Storage accepted both commits, so both are processed");
    }

    private static CommitAttempt creation(SnapshotId id) throws Exception {
        SnapshotModel after = new SnapshotModel(id, "created");
        return evaluation(
                List.of(id.toString()),
                substep(new UpdateSnapshot(id), transition(
                        id, SnapshotModel.class, null, after, UpdateSnapshot.class, "apply", SnapshotModel.class)),
                Map.of(id.toString(), after));
    }

    @Test
    void acceptKeepsTheOriginalEventAndRebasesItsDerivedDocument() throws Exception {
        OrderId id = new OrderId("rebase");
        Order stale = new Order(
                id, null, "stale",
                Instant.parse("2026-01-01T00:00:00Z"));
        Order merged = new Order(
                id, null, "merged",
                Instant.parse("2026-01-03T00:00:00Z"));
        UpdateOrder event = new UpdateOrder(id);
        var original = evaluation(
                List.of(id.toString()),
                substep(event, transition(
                        id, Order.class, null, stale,
                        UpdateOrder.class, "apply",
                        Order.class)),
                Map.of(id.toString(), stale));
        var rebased = evaluation(
                53L, List.of(id.toString()),
                Map.of(id.toString(), Order.class),
                List.of(substep(event, transition(
                        id, Order.class, stale, merged,
                        UpdateOrder.class, "apply",
                        Order.class))),
                Map.of(id.toString(), merged));
        AtomicInteger commits = new AtomicInteger();
        when(eventStoreClient.commitModels(any()))
                .thenAnswer(invocation -> {
                    CommitModels request =
                            invocation.getArgument(0);
                    if (commits.getAndIncrement() == 0) {
                        return CompletableFuture.completedFuture(
                                CommitModelsResult.rebase(
                                        request.getRequestId(),
                                        request.getCommitId(),
                                        List.of(
                                                new ModelCommitConflict(
                                                        id.toString(),
                                                        51L, -1L)),
                                        51L));
                    }
                    return CompletableFuture.completedFuture(
                            result(request));
                });

        var accepted = ModelPipeline.commit(
                protocol, "commit-rebase", original, ModelConflictPolicy.ACCEPT,
                ModelPipeline.Retry.accepting((result, current) -> {
                    assertEquals(51L, result.getRebaseStateIndex());
                    assertEquals(1, current.steps().size());
                    return CompletableFuture.completedFuture(
                            rebased);
                }), null, -1, true).join();

        assertTrue(accepted.orElseThrow().isAccepted());
        ArgumentCaptor<CommitModels> requests =
                ArgumentCaptor.forClass(
                        CommitModels.class);
        verify(eventStoreClient, times(2))
                .commitModels(requests.capture());
        CommitModels initial =
                requests.getAllValues().getFirst();
        CommitModels retried =
                requests.getAllValues().getLast();
        assertEquals(
                initial.getSubsteps().getFirst().getEvent()
                        .getData(),
                retried.getSubsteps().getFirst().getEvent()
                        .getData());
        assertEquals(53L, retried.getReadStateIndex());
        assertEquals(
                merged,
                serializer.fromDocument(
                        retried.getSubsteps().getFirst()
                                .getTargets().getFirst()
                                .getDocument().getDocument(),
                        Order.class));
    }

    @Test
    void acceptRebaseDoesNotLoadModelsOnTheCommitResultCallback() throws Exception {
        OrderId id = new OrderId("callback-rebase");
        Order stale = new Order(
                id, null, "stale",
                Instant.parse("2026-01-01T00:00:00Z"));
        Order merged = new Order(
                id, null, "merged",
                Instant.parse("2026-01-03T00:00:00Z"));
        UpdateOrder event = new UpdateOrder(id);
        var original = evaluation(
                List.of(id.toString()),
                substep(event, transition(
                        id, Order.class, null, stale,
                        UpdateOrder.class, "apply",
                        Order.class)),
                Map.of(id.toString(), stale));
        var rebased = evaluation(
                51L, List.of(id.toString()),
                Map.of(id.toString(), Order.class),
                List.of(substep(event, transition(
                        id, Order.class, stale, merged,
                        UpdateOrder.class, "apply",
                        Order.class))),
                Map.of(id.toString(), merged));
        CompletableFuture<CommitModelsResult> firstCommit =
                new CompletableFuture<>();
        AtomicReference<CommitModels> firstRequest =
                new AtomicReference<>();
        AtomicInteger commits = new AtomicInteger();
        when(eventStoreClient.commitModels(any()))
                .thenAnswer(invocation -> {
                    CommitModels request =
                            invocation.getArgument(0);
                    if (commits.getAndIncrement() == 0) {
                        firstRequest.set(request);
                        return firstCommit;
                    }
                    return CompletableFuture.completedFuture(
                            result(request));
                });
        AtomicReference<String> completionThread =
                new AtomicReference<>();
        AtomicReference<String> rebaseThread =
                new AtomicReference<>();
        Fluxzero expectedContext =
                mock(Fluxzero.class);

        CompletableFuture<Optional<CommitModelsResult>> completion;
        Fluxzero.instance.set(
                expectedContext);
        try {
            completion = ModelPipeline.commit(
                            protocol, "callback-rebase", original,
                            ModelConflictPolicy.ACCEPT,
                            ModelPipeline.Retry.accepting((result, current) -> {
                                assertSame(
                                        expectedContext,
                                        Fluxzero.instance.get());
                                rebaseThread.set(
                                        Thread.currentThread()
                                                .getName());
                                return CompletableFuture.completedFuture(
                                        rebased);
                            }), null, -1, true);
        } finally {
            Fluxzero.instance.remove();
        }
        Thread transportCallback =
                new Thread(() -> {
                    completionThread.set(
                            Thread.currentThread()
                                    .getName());
                    CommitModels request =
                            firstRequest.get();
                    firstCommit.complete(
                            CommitModelsResult.rebase(
                                    request.getRequestId(),
                                    request.getCommitId(),
                                    List.of(
                                            new ModelCommitConflict(
                                                    id.toString(),
                                                    51L, -1L)),
                                    51L));
                }, "serialized-transport-result");
        transportCallback.start();
        transportCallback.join();

        assertTrue(completion.orTimeout(
                5, java.util.concurrent.TimeUnit.SECONDS)
                           .join().orElseThrow()
                           .isAccepted());
        assertNotEquals(
                completionThread.get(),
                rebaseThread.get());
    }

    private void assertRetryPreparationContext(boolean accepting, boolean completedEvaluation, boolean asynchronous)
            throws Exception {
        assertRetryPreparationContext(accepting, completedEvaluation, asynchronous, MessageType.EVENT);
        assertRetryPreparationContext(accepting, completedEvaluation, asynchronous, MessageType.COMMAND);
    }

    private void assertRetryPreparationContext(boolean accepting, boolean completedEvaluation, boolean asynchronous,
                                               MessageType messageType) throws Exception {
        Thread caller = Thread.currentThread();
        Fluxzero expected = mock(Fluxzero.class);
        Instant eventTime = Instant.parse("2026-11-07T13:00:00Z");
        when(expected.clock()).thenReturn(Clock.fixed(eventTime, ZoneOffset.UTC));
        Fluxzero callbackContext = mock(Fluxzero.class);
        List<String> contextChecks = new CopyOnWriteArrayList<>();
        JacksonSerializer contextSerializer = new JacksonSerializer() {
            @Override
            public Data<byte[]> serialize(Object value, String format) {
                if (value instanceof ContextModel) {
                    assertSame(expected, Fluxzero.instance.get(), "snapshot serialization context");
                    contextChecks.add("snapshot");
                }
                return super.serialize(value, format);
            }

            @Override
            public SerializedDocument toDocument(Object value, String id, String collection,
                                                 Instant timestamp, Instant end, Metadata metadata) {
                assertSame(expected, Fluxzero.instance.get(), "document serialization context");
                contextChecks.add("document");
                return super.toDocument(value, id, collection, timestamp, end, metadata);
            }
        };
        DispatchInterceptor interceptor = new DispatchInterceptor() {
            @Override
            public Message interceptDispatch(Message message, MessageType type, String topic) {
                return message;
            }

            @Override
            public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                             MessageType type, String topic) {
                assertSame(expected, Fluxzero.instance.get(), "event dispatch context");
                contextChecks.add("event");
                return serialized;
            }
        };
        EventStoreClient client = mock(EventStoreClient.class);
        Commit contextProtocol = repository.new Commit(client, contextSerializer, contextSerializer,
                interceptor, "client", contextSerializer, GraphProjectionCompletion.ASYNC);
        ContextModel stale = new ContextModel("context-model", "stale");
        ContextModel merged = new ContextModel("context-model", "merged");
        var original = contextEvaluation(41L, null, stale, messageType);
        var rebased = contextEvaluation(51L, stale, merged, messageType);
        CompletableFuture<CommitModelsResult> first = new CompletableFuture<>();
        CompletableFuture<CommitAttempt> deferredEvaluation = new CompletableFuture<>();
        CountDownLatch evaluated = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        when(client.commitModels(any())).thenAnswer(invocation -> {
            assertSame(expected, Fluxzero.instance.get(), "submission context");
            if (attempts.getAndIncrement() == 0) {
                when(expected.clock()).thenReturn(Clock.fixed(eventTime.plusSeconds(60), ZoneOffset.UTC));
                return first;
            }
            return CompletableFuture.completedFuture(result(invocation.getArgument(0)));
        });
        ModelPipeline.RetryEvaluator evaluator = (response, attempt) -> {
            assertSame(expected, Fluxzero.instance.get(), "evaluation context");
            if (asynchronous) {
                assertTrue(Thread.currentThread().isVirtual(), "reevaluation must not occupy a common-pool worker");
                assertTrue(Thread.currentThread().getName().startsWith("fluxzero-model-async-"));
            } else {
                assertSame(caller, Thread.currentThread(), "local reevaluation must remain synchronous");
            }
            evaluated.countDown();
            return completedEvaluation ? CompletableFuture.completedFuture(rebased) : deferredEvaluation;
        };
        CompletableFuture<Optional<CommitModelsResult>> completion;
        Fluxzero.instance.set(expected);
        try {
            completion = ModelPipeline.commit(contextProtocol, "context", original,
                    accepting ? ModelConflictPolicy.ACCEPT : ModelConflictPolicy.RETRY,
                    accepting ? ModelPipeline.Retry.accepting(evaluator)
                            : ModelPipeline.Retry.conflicts(ignored -> {
                                if (asynchronous) {
                                    assertTrue(Thread.currentThread().isVirtual(), "conflict resolver must use a virtual worker");
                                } else {
                                    assertSame(caller, Thread.currentThread(), "local resolver must remain synchronous");
                                }
                                assertSame(expected, Fluxzero.instance.get(), "conflict resolver context");
                                return ModelConflictResolver.Resolution.RETRY;
                            }, 1, evaluator),
                    null, -1, asynchronous);
        } finally {
            Fluxzero.instance.remove();
        }
        Fluxzero.instance.set(callbackContext);
        try {
            first.complete(accepting
                    ? CommitModelsResult.rebase(1L, "context", List.of(new ModelCommitConflict("context-model", 51L, -1L)), 51L)
                    : CommitModelsResult.conflict(1L, "context", List.of(new ModelCommitConflict("context-model", 51L, -1L)), true));
            assertTrue(evaluated.await(5, TimeUnit.SECONDS));
            deferredEvaluation.complete(rebased);
            assertTrue(completion.orTimeout(5, TimeUnit.SECONDS).join().orElseThrow().isAccepted());
            assertSame(callbackContext, Fluxzero.instance.get(), "caller context must be restored");
        } finally {
            Fluxzero.instance.remove();
        }
        assertEquals(2, attempts.get());
        ArgumentCaptor<CommitModels> captured = ArgumentCaptor.forClass(CommitModels.class);
        verify(client, times(2)).commitModels(captured.capture());
        String firstEventId = captured.getAllValues().getFirst().getSubsteps().getFirst().getEvent().getMessageId();
        String retriedEventId = captured.getAllValues().getLast().getSubsteps().getFirst().getEvent().getMessageId();
        if (messageType == MessageType.COMMAND) {
            assertNotEquals(original.steps().getFirst().message().getMessageId(), firstEventId);
            assertEquals(firstEventId, retriedEventId);
            for (CommitModels request : captured.getAllValues()) {
                var step = request.getSubsteps().getFirst();
                assertEquals(eventTime.toEpochMilli(), step.getEvent().getTimestamp());
                assertEquals(eventTime.toEpochMilli(), step.getTargets().getFirst().getSnapshot().getTimestamp());
                assertEquals(eventTime.toEpochMilli(), step.getTargets().getFirst().getDocument().getDocument().getTimestamp());
            }
        } else {
            assertEquals(original.steps().getFirst().message().getMessageId(), firstEventId);
            assertEquals(rebased.steps().getFirst().message().getMessageId(), retriedEventId);
        }
        for (String phase : List.of("event", "document", "snapshot")) {
            assertEquals(2L,
                         contextChecks.stream().filter(phase::equals).count(), phase);
        }
    }

    private static CommitAttempt contextEvaluation(long boundary, ContextModel before, ContextModel after)
            throws Exception {
        return contextEvaluation(boundary, before, after, MessageType.COMMAND);
    }

    private static CommitAttempt contextEvaluation(long boundary, ContextModel before, ContextModel after,
                                                    MessageType messageType) throws Exception {
        var message = new DeserializingMessage(new Message(new UpdateContextModel()), messageType, null);
        return evaluation(boundary, List.of(after.id()), Map.of(after.id(), ContextModel.class),
                List.of(new TestStep(message, List.of(transition(after.id(), ContextModel.class, before, after,
                        UpdateContextModel.class, "apply", ContextModel.class)))), Map.of(after.id(), after));
    }

    private static CommitAttempt evaluation(
            List<String> readModelIds,
            TestStep substep,
            Map<String, Object> finalValues) {
        return evaluation(readModelIds, List.of(substep), finalValues);
    }

    private static CommitAttempt evaluation(
            List<String> readModelIds,
            List<TestStep> substeps,
            Map<String, Object> finalValues) {
        return evaluation(
                41L, readModelIds,
                finalValues.entrySet().stream()
                        .filter(entry ->
                                        entry.getValue() != null)
                        .collect(java.util.stream.Collectors.toMap(
                                Map.Entry::getKey,
                                entry -> entry.getValue()
                                        .getClass())),
                substeps, finalValues);
    }

    private static CommitAttempt evaluation(
            long readStateIndex,
            List<String> readModelIds,
            Map<String, Class<?>> readModelTypes,
            List<TestStep> substeps,
            Map<String, Object> finalValues) {
        return CommitAttempt.fromSteps(
                readStateIndex, readModelIds, readModelTypes,
                substeps.stream().map(step -> new CommitAttempt.Step(
                        step.message(), step.transitions())).toList());
    }

    private static TestStep substep(
            Object event, Change... transitions) {
        return substep(Metadata.empty(), event, transitions);
    }

    private static TestStep substep(
            Metadata metadata, Object event, Change... transitions) {
        return new TestStep(
                new DeserializingMessage(new Message(event, metadata), MessageType.EVENT, null),
                List.of(transitions));
    }

    private record TestStep(
            DeserializingMessage message,
            List<Change> transitions) {
    }

    private static Change transition(
            Object id, Class<?> modelType, Object before, Object after,
            Class<?> handlerType, String methodName, Class<?> parameterType) throws Exception {
        return transition(
                id, modelType, -1L, before, after,
                handlerType, methodName, parameterType);
    }

    private static Change transition(
            Object id, Class<?> modelType, long beforeSequenceNumber,
            Object before, Object after,
            Class<?> handlerType, String methodName,
            Class<?> parameterType) throws Exception {
        Method handler = handlerType.getDeclaredMethod(methodName, parameterType);
        return Change.applied(
                id.toString(), modelType, beforeSequenceNumber,
                before, after, handler,
                null, false);
    }

    private static CommitModelsResult result(CommitModels request) {
        return result(request, true);
    }

    private static CommitModelsResult result(CommitModels request, boolean historyComplete) {
        List<ModelUpdate> updates = new java.util.ArrayList<>();
        for (int i = 0; i < request.getSubsteps().size(); i++) {
            var substep = request.getSubsteps().get(i);
            updates.add(new ModelUpdate(
                    ModelUpdateKind.COMMIT, request.getCommitId(), i,
                    42L, substep.isPublishEvent() ? 100L : null,
                    substep.getTargets().stream().map(target ->
                            new ModelCommitTargetResult(
                                    target.getModelId(), target.isStoreEvent() ? 0L : -1L,
                                    target.isStoreEvent() && historyComplete)).toList()));
        }
        return CommitModelsResult.accepted(
                request.getRequestId(), request.getCommitId(), updates);
    }

    private static CommitModelsResult conflict(
            CommitModels request, boolean retryAllowed) {
        return CommitModelsResult.conflict(
                request.getRequestId(), request.getCommitId(),
                List.of(new ModelCommitConflict(
                        request.getReadModelIds().getFirst(),
                        request.getReadStateIndex() + 1L,
                        request.getReadStateIndex())),
                retryAllowed);
    }

    @Revision(7)
    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "orders", timestampPath = "changedAt"))
    private record Order(
            @EntityId OrderId orderId,
            @Parent(value = Customer.class, pathInParent = "orders") CustomerId customerId,
            String status,
            Instant changedAt) {
    }

    private static class OrderId extends Id<Order> {
        OrderId(String id) {
            super(id, "order-");
        }
    }

    @Model(searchable = false)
    private record Customer(@EntityId CustomerId customerId) {
    }

    private static class CustomerId extends Id<Customer> {
        CustomerId(String id) {
            super(id, "customer-");
        }
    }

    @Model(searchable = false)
    private record AlternateCustomer(@EntityId AlternateCustomerId customerId) {
    }

    private static class AlternateCustomerId extends Id<AlternateCustomer> {
        AlternateCustomerId(String id) {
            super(id, "alternate-customer-");
        }
    }

    @Model(searchable = false)
    private record GraphOnlyChild(
            @EntityId GraphOnlyChildId childId,
            @Parent(pathInParent = "children")
            CustomerId customerId,
            String value) {
    }

    private static class GraphOnlyChildId
            extends Id<GraphOnlyChild> {
        GraphOnlyChildId(String id) {
            super(id, "graph-child-");
        }
    }

    private record UpdateOrder(OrderId orderId) {
        @Apply
        Order apply(Order current) {
            return current;
        }
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "privateDocuments"), eventPublication = EventPublication.NEVER)
    private record PrivateDocument(
            @EntityId PrivateDocumentId documentId,
            String description,
            @Facet String category,
            @Sortable int priority) {
    }

    private static class PrivateDocumentId extends Id<PrivateDocument> {
        PrivateDocumentId(String id) {
            super(id, "private-");
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    private record ConditionalModel(@EntityId ConditionalId conditionalId, String value) {
    }

    private static class ConditionalId extends Id<ConditionalModel> {
        ConditionalId(String id) {
            super(id, "conditional-");
        }
    }

    @Model(searchable = false)
    private static final class EqualsProbeModel {
        private static final AtomicInteger equalsCalls =
                new AtomicInteger();

        @EntityId
        private final EqualsProbeId id;
        private final String value;

        private EqualsProbeModel(
                EqualsProbeId id, String value) {
            this.id = id;
            this.value = value;
        }

        @Override
        public boolean equals(Object other) {
            equalsCalls.incrementAndGet();
            return other instanceof EqualsProbeModel that
                   && id.equals(that.id)
                   && value.equals(that.value);
        }

        @Override
        public int hashCode() {
            return 31 * id.hashCode() + value.hashCode();
        }
    }

    private static class EqualsProbeId
            extends Id<EqualsProbeModel> {
        EqualsProbeId(String id) {
            super(id, "equals-probe-");
        }
    }

    @Model(searchable = false, snapshotPeriod = 2, maxSnapshotCount = 3)
    private record SnapshotModel(
            @EntityId SnapshotId id, String value) {
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, snapshotPeriod = 1)
    private record ContextModel(@EntityId String id, String value) {
    }

    private record UpdateContextModel() {
        @Apply
        ContextModel apply(ContextModel current) {
            return current;
        }
    }

    private static class SnapshotId
            extends Id<SnapshotModel> {
        SnapshotId(String id) {
            super(id, "snapshot-");
        }
    }

    private record UpdateSnapshot(SnapshotId id) {
        @Apply
        SnapshotModel apply(
                SnapshotModel current) {
            return current;
        }
    }

    @Model(searchable = false)
    private record AliasedModel(
            @EntityId AliasedId id,
            @Alias(prefix = "code-") String code,
            @Alias(prefix = "alternative-") List<String> alternatives) {
    }

    private static class AliasedId extends Id<AliasedModel> {
        AliasedId(String id) {
            super(id, "aliased-");
        }
    }

    @Model(searchable = false, publicationStrategy = EventPublicationStrategy.STORE_ONLY)
    private record StoredOnly(@EntityId StoredOnlyId id) {
    }

    private static class StoredOnlyId extends Id<StoredOnly> {
        StoredOnlyId(String id) {
            super(id, "stored-");
        }
    }

    @Model(searchable = false, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    private record PublishedOnly(@EntityId PublishedOnlyId id) {
    }

    @Model(searchable = false, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    private record UnsafePublished(
            @EntityId UnsafePublishedId id,
            String value) {
    }

    private static class UnsafePublishedId
            extends Id<UnsafePublished> {
        UnsafePublishedId(String id) {
            super(id, "unsafe-published-");
        }
    }

    private static class PublishedOnlyId extends Id<PublishedOnly> {
        PublishedOnlyId(String id) {
            super(id, "published-");
        }
    }
}
