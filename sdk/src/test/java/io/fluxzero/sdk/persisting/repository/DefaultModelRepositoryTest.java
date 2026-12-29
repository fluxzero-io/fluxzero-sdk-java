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

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.DeleteModel;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelDeletionPlan;
import io.fluxzero.common.api.modeling.ModelDeletionResult;
import io.fluxzero.common.api.modeling.ModelDocumentMutation;
import io.fluxzero.common.api.modeling.ModelGraphProjectionStatus;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocumentResult;
import io.fluxzero.common.api.search.GetModelMigrationResult;
import io.fluxzero.common.api.search.GetModelMigrationsResult;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.caching.AdaptiveObjectCache;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.caching.MemoryPressureController;
import io.fluxzero.common.caching.NoOpCache;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.modeling.EntityHelper;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Alias;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.DefaultEntityHelper;
import io.fluxzero.sdk.modeling.SearchSettings;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.GraphProjection;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelRoot;
import io.fluxzero.sdk.modeling.ModelCommitTestBuilder;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.caching.SoftReferenceCache;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.reflection.ReflectionUtils.getFieldValue;

@Execution(ExecutionMode.CONCURRENT)
class DefaultModelRepositoryTest {

    private final Client client = mock(Client.class);
    private final EventStoreClient eventStoreClient = mock(EventStoreClient.class);
    private final DocumentStore documentStore = mock(DocumentStore.class);
    private final SearchClient searchClient = mock(SearchClient.class);
    private final JacksonSerializer serializer = new JacksonSerializer();
    private final DefaultModelRepository repository = repository();

    private DefaultModelRepository repository() {
        when(client.getEventStoreClient()).thenReturn(eventStoreClient);
        when(client.getSearchClient()).thenReturn(searchClient);
        when(documentStore.getSerializer()).thenReturn(serializer);
        when(searchClient.fetchModelDocument(any())).thenAnswer(invocation -> {
            var request = (io.fluxzero.common.api.search.GetDocument) invocation.getArgument(0);
            Product value = documentStore
                    .<Product>fetchDocument(request.getId(), request.getCollection(), Product.class)
                    .orElse(null);
            return new GetDocumentResult(
                    request.getRequestId(),
                    value == null ? null : serializer.toDocument(
                            value, request.getId(), request.getCollection(), null, null, Metadata.empty()),
                    value == null ? null : new ModelHeadState(
                            request.getId(), Product.class.getSimpleName(), 0L, 0L, true, false));
        });
        return new DefaultModelRepository(
                client, documentStore, serializer,
                new DefaultEntityHelper(List.of(), false), null,
                NoOpCache.INSTANCE, List.of());
    }

    @Test
    void waitsForDurableMigrationProgressOnlyUntilTheLegacyEventIsCovered() {
        TrackingClient trackingClient = mock(TrackingClient.class);
        when(client.getTrackingClient(EVENT)).thenReturn(trackingClient);
        when(trackingClient.getPosition("model-migration"))
                .thenReturn(new Position(41L), new Position(42L));
        repository.followPublishedEventMigration(
                "model-migration", Duration.ofSeconds(1));

        assertTrue(repository.awaitPublishedEventMigration(42L));
        assertTrue(repository.awaitPublishedEventMigration(42L));

        verify(trackingClient, times(2)).getPosition("model-migration");
    }

    @Test
    void boundsWaitingForAStoppedMigrationConsumer() {
        TrackingClient trackingClient = mock(TrackingClient.class);
        when(client.getTrackingClient(EVENT)).thenReturn(trackingClient);
        when(trackingClient.getPosition("model-migration"))
                .thenReturn(Position.newPosition());
        repository.followPublishedEventMigration(
                "model-migration", Duration.ofNanos(1));

        EventSourcingException failure = assertThrows(
                EventSourcingException.class,
                () -> repository.awaitPublishedEventMigration(42L));

        assertTrue(failure.getMessage().contains("no durable position"));
        assertTrue(failure.getMessage().contains("legacy event 42"));
    }

    @Test
    void pluralMigrationAdoptionRebuildsApplicationGraphProjectionsEvenWhenResumed() {
        ModelHeadState migratedHead = new ModelHeadState(
                "root-1", ProjectedRoot.class.getSimpleName(),
                0L, 5L, true, false);
        SerializedDocument migratedDocument = serializer.toDocument(
                new ProjectedRoot("root-1"), "root-1", "ProjectedRoot",
                null, null, Metadata.empty());
        ModelGraphProjectionStatus status = new ModelGraphProjectionStatus(
                0L, "repository-graphs", 5L, 5L, 0L, 0L, false);
        repository.configureModelTypes(() -> List.of(ProjectedRoot.class));
        when(searchClient.getModelMigrations(any())).thenReturn(
                new GetModelMigrationsResult(0L, List.of(migratedHead)),
                new GetModelMigrationsResult(0L, List.of()));
        when(searchClient.getModelMigration(any())).thenReturn(
                new GetModelMigrationResult(
                        0L, null, null, migratedDocument, migratedHead));
        when(searchClient.adoptModelMigration(any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(eventStoreClient.registerModelGraphProjection(any()))
                .thenReturn(CompletableFuture.completedFuture(status));

        assertEquals(1, repository.adoptModelMigrations().join());
        assertEquals(0, repository.adoptModelMigrations().join());

        verify(searchClient).adoptModelMigration(any());
        var registrations = org.mockito.ArgumentCaptor.forClass(
                io.fluxzero.common.api.modeling.RegisterModelGraphProjection.class);
        verify(eventStoreClient, times(2))
                .registerModelGraphProjection(registrations.capture());
        assertTrue(registrations.getAllValues().stream()
                           .allMatch(io.fluxzero.common.api.modeling.RegisterModelGraphProjection::isRebuild));
    }

    @Test
    void appliesTheRepositoryScopedPrefixToLogicalModelNames() {
        DefaultModelRepository prefixedRepository = new DefaultModelRepository(
                client, documentStore, serializer,
                new DefaultEntityHelper(List.of(), false), null,
                NoOpCache.INSTANCE, List.of(), "billing");

        assertEquals("billingRenamedAccount",
                     prefixedRepository.modelName(AliasedAccount.class));
        assertEquals(AliasedAccount.class,
                     prefixedRepository.modelType(
                             "billingRenamedAccount", "test lookup"));
    }

    @Test
    void registersAChangedChildSchemaThroughTheExistingProjectionFence() {
        EventStoreClient eventStore = mock(EventStoreClient.class);
        ModelGraphProjectionStatus status = new ModelGraphProjectionStatus(
                0L, "repository-graphs", -1L, -1L, 0L, 0L, false);
        when(client.getEventStoreClient()).thenReturn(eventStore);
        CompletableFuture<ModelGraphProjectionStatus> firstRegistration =
                new CompletableFuture<>();
        when(eventStore.registerModelGraphProjection(any()))
                .thenReturn(firstRegistration)
                .thenReturn(CompletableFuture.completedFuture(status));
        java.util.concurrent.atomic.AtomicReference<List<Class<?>>> modelTypes =
                new java.util.concurrent.atomic.AtomicReference<>(
                        List.of(ProjectedRoot.class));
        repository.configureModelTypes(modelTypes::get);

        CompletableFuture<ModelGraphProjectionStatus> rootRegistration =
                repository.registerGraphProjection(ProjectedRoot.class, false);
        modelTypes.set(List.of(ProjectedRoot.class, RevisionedProjectedChild.class));
        CompletableFuture<ModelGraphProjectionStatus> changedRegistration =
                repository.registerGraphProjection(ProjectedRoot.class, false);
        assertFalse(changedRegistration.isDone());
        verify(eventStore).registerModelGraphProjection(any());

        firstRegistration.complete(status);
        rootRegistration.join();
        changedRegistration.join();
        repository.registerGraphProjection(ProjectedRoot.class, false).join();

        var requests = org.mockito.ArgumentCaptor.forClass(
                io.fluxzero.common.api.modeling.RegisterModelGraphProjection.class);
        verify(eventStore, times(2)).registerModelGraphProjection(requests.capture());
        assertEquals(
                List.of(1, 2),
                requests.getAllValues().stream()
                        .map(request -> request.getConfiguration().getModelRevisions())
                        .map(List::size)
                        .toList());
        assertEquals(
                1,
                requests.getAllValues().getLast().getConfiguration()
                        .getModelRevisions().getLast().revision());
        assertEquals(
                List.of(false, false),
                requests.getAllValues().stream()
                        .map(io.fluxzero.common.api.modeling.RegisterModelGraphProjection::isRebuild)
                        .toList());
    }

    @Test
    void deletionPlanningComposesEntityIdAndTypedIdAffixes() {
        EventStoreClient eventStore = mock(EventStoreClient.class);
        ModelDeletionPlan expected = new ModelDeletionPlan(
                1L, "move-affixed-1-state", ModelDeletionCascade.NONE,
                0, 1, 1L, "fingerprint", 1, 0, 1L, 0L,
                List.of("move-affixed-1-state"));
        when(client.getEventStoreClient()).thenReturn(eventStore);
        when(eventStore.planModelDeletion(any())).thenReturn(expected);

        assertEquals(expected, repository.planDeletion(
                new AffixedDeletionId("1"), ModelDeletionCascade.NONE));
        verify(eventStore).planModelDeletion(
                org.mockito.ArgumentMatchers.argThat(request ->
                        "move-affixed-1-state".equals(request.getModelId())));
    }

    @Test
    void executesConfirmedDeletionPlanWithExplicitIdempotencyKey() {
        EventStoreClient eventStore =
                mock(EventStoreClient.class);
        ModelDeletionPlan plan =
                new ModelDeletionPlan(
                        1L, "product-1",
                        ModelDeletionCascade.DESCENDANTS,
                        12, 5_000,
                        12L, "fingerprint",
                        3, 1, 5L, 2L,
                        List.of("product-1"));
        ModelDeletionResult expected =
                new ModelDeletionResult(
                        2L, "erasure-1",
                        ModelDeletionCascade.DESCENDANTS,
                        13L, 3, 5L, 2L,
                        false);
        when(client.getEventStoreClient())
                .thenReturn(eventStore);
        when(eventStore.deleteModel(any()))
                .thenReturn(
                        java.util.concurrent.CompletableFuture
                                .completedFuture(expected));

        ModelDeletionResult result =
                repository.deleteModel(
                                "erasure-1", plan)
                        .join();

        assertEquals(expected, result);
        verify(eventStore).deleteModel(
                org.mockito.ArgumentMatchers
                        .argThat(request ->
                                         "erasure-1".equals(
                                                 request.getDeletionId())
                                         && "product-1".equals(
                                                 request.getModelId())
                                         && "fingerprint".equals(
                                                 request.getPlanFingerprint())
                                         && request.getMaxDepth()
                                            == 12
                                         && request.getMaxModels()
                                            == 5_000));
    }

    @Test
    void compatibleFallbackKeepsCustomHeadlessDocumentReads() {
        LocalClient local = LocalClient.newInstance(null);
        try {
            when(eventStoreClient.getModelEvents(any())).thenAnswer(invocation ->
                    local.getEventStoreClient().getModelEvents(invocation.getArgument(0)));
            var value = new HeadlessAliasedDocument("one", "code");
            doAnswer(invocation -> {
                GetDocument request = invocation.getArgument(0);
                return new GetDocumentResult(request.getRequestId(),
                        request.getId().equals("headless-one") ? serializer.toDocument(value, request.getId(),
                                request.getCollection(), null, null, Metadata.empty()) : null, null);
            }).when(searchClient).fetchModelDocument(any());
            assertEquals(value, repository.load((Object) "headless-one", HeadlessAliasedDocument.class).get());
            assertEquals(value, repository.loadCurrent((Object) "headless-one", HeadlessAliasedDocument.class).get());
        } finally {
            local.shutDown();
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    private record HeadlessAliasedDocument(@EntityId(prefix = "headless-") String id, @Alias String alias) {}

    @Test
    void explicitModelCommitsReadEarlierPendingChangesFromTheCurrentMessageBatch()
            throws Exception {
        AccountId id = new AccountId("explicit-batch");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient delegate = localClient.getEventStoreClient();
        EventStoreClient eventStoreClient = spy(delegate);
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        AtomicBoolean delayNextCommit = new AtomicBoolean();
        CompletableFuture<Void> releaseFirstCommit =
                new CompletableFuture<>();
        doAnswer(invocation -> {
            CommitModels commit = invocation.getArgument(0);
            if (delayNextCommit.compareAndSet(true, false)) {
                return releaseFirstCommit.thenCompose(
                        ignored -> delegate.commitModels(commit));
            }
            return delegate.commitModels(commit);
        }).when(eventStoreClient).commitModels(any());

        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(client))) {
            fluxzero.executeModelCommit(
                    new Message(new CreateAccount(id, 5))).join();
            clearInvocations(eventStoreClient);
            delayNextCommit.set(true);
            @SuppressWarnings("unchecked")
            CompletableFuture<Void>[] updates =
                    new CompletableFuture[2];

            fluxzero.apply(ignored -> {
                DeserializingMessage first =
                        new DeserializingMessage(
                                new Message("first"), COMMAND,
                                fluxzero.serializer());
                DeserializingMessage second =
                        new DeserializingMessage(
                                new Message("second"), COMMAND,
                                fluxzero.serializer());
                first.getSerializedObject().setSegment(17);
                second.getSerializedObject().setSegment(17);
                DeserializingMessage.forEachInBatch(
                        List.of(first, second),
                        current -> {
                            int index =
                                    DeserializingMessage
                                            .getMessageBatchIndex();
                            updates[index] =
                                    fluxzero.executeModelCommit(
                                            new Message(
                                                    new ChangeAccount(
                                                            id,
                                                            index == 0
                                                                    ? 2 : 3)));
                        });
                return null;
            });

            verify(eventStoreClient, times(1))
                    .commitModels(any());
            assertFalse(updates[0].isDone());
            assertFalse(updates[1].isDone());

            releaseFirstCommit.complete(null);
            CompletableFuture.allOf(updates)
                    .get(5, TimeUnit.SECONDS);

            assertEquals(
                    new Account(id, 10),
                    fluxzero.modelRepository().load(id).get());
            verify(eventStoreClient, times(2))
                    .commitModels(any());
        }
    }

    @Test
    void explicitBatchMutationReevaluatesAfterItsPendingPredecessorFails()
            throws Exception {
        AccountId id = new AccountId("explicit-batch-failure");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient delegate = localClient.getEventStoreClient();
        EventStoreClient eventStoreClient = spy(delegate);
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        AtomicReference<CompletableFuture<CommitModelsResult>>
                pendingResponse = new AtomicReference<>();
        doAnswer(invocation -> {
            CommitModels commit = invocation.getArgument(0);
            CompletableFuture<CommitModelsResult> pending =
                    pendingResponse.getAndSet(null);
            return pending == null
                    ? delegate.commitModels(commit)
                    : pending;
        }).when(eventStoreClient).commitModels(any());

        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(client))) {
            fluxzero.executeModelCommit(
                    new Message(new CreateAccount(id, 5))).join();
            clearInvocations(eventStoreClient);
            CompletableFuture<CommitModelsResult> rejected =
                    new CompletableFuture<>();
            pendingResponse.set(rejected);
            @SuppressWarnings("unchecked")
            CompletableFuture<Void>[] updates =
                    new CompletableFuture[2];

            fluxzero.apply(ignored -> {
                DeserializingMessage first =
                        new DeserializingMessage(
                                new Message("first"), COMMAND,
                                fluxzero.serializer());
                DeserializingMessage second =
                        new DeserializingMessage(
                                new Message("second"), COMMAND,
                                fluxzero.serializer());
                first.getSerializedObject().setSegment(23);
                second.getSerializedObject().setSegment(23);
                DeserializingMessage.forEachInBatch(
                        List.of(first, second),
                        current -> {
                            int index = DeserializingMessage
                                    .getMessageBatchIndex();
                            updates[index] =
                                    fluxzero.executeModelCommit(
                                            new Message(
                                                    new ChangeAccount(
                                                            id, index + 1)));
                        });
                return null;
            });

            verify(eventStoreClient, times(1))
                    .commitModels(any());
            rejected.completeExceptionally(
                    new IllegalStateException("predecessor failed"));

            assertThrows(
                    CompletionException.class,
                    () -> updates[0].join());
            updates[1].join();
            assertEquals(
                    new Account(id, 7),
                    fluxzero.modelRepository().load(id).get());
            verify(eventStoreClient, times(2))
                    .commitModels(any());
        }
    }

    @Test
    void cachedModelDisappearsAfterExternallyCompletedHardDelete() {
        AccountId id =
                new AccountId(
                        "externally-erased");
        LocalClient localClient =
                LocalClient.newInstance(null);
        try (Fluxzero fluxzero = withModelHandlers(
                     DefaultFluxzero.builder()
                             .disableKeepalive()
                             .disableShutdownHook()
                             .build(localClient))) {
            fluxzero.commandGateway().send(
                    new CreateAccount(id, 5))
                    .join();
            assertEquals(
                    new Account(id, 5),
                    fluxzero.modelRepository()
                            .load(id).get());

            localClient.getEventStoreClient()
                    .deleteModel(
                            DeleteModel.builder()
                                    .deletionId(
                                            "external-erasure")
                                    .modelId(
                                            id.toString())
                                    .cascade(
                                            ModelDeletionCascade
                                                    .NONE)
                                    .maxDepth(0)
                                    .maxModels(1)
                                    .build())
                    .join();

            long deadline =
                    System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS
                            .toNanos(5L);
            while (fluxzero.modelRepository()
                           .load(id)
                           .isPresent()
                   && System.nanoTime()
                      < deadline) {
                Thread.onSpinWait();
            }
            assertFalse(
                    fluxzero.modelRepository()
                            .load(id)
                            .isPresent());
        }
    }

    @Test
    @Timeout(20)
    void olderReconstructionCompletionCannotOverwriteANewerCachedModel()
            throws Exception {
        for (Cache cache : modelCaches()) {
            try {
                verifyOlderReconstructionCannotOverwriteNewerCommit(cache);
            } finally {
                cache.close();
            }
        }
    }

    private void verifyOlderReconstructionCannotOverwriteNewerCommit(Cache cache)
            throws Exception {
        AccountId id = new AccountId("reconstruction-fence");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient =
                spy(localClient.getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient)
                .when(client).getEventStoreClient();
        CountDownLatch reconstructionLoaded =
                new CountDownLatch(1);
        CountDownLatch allowReconstructionCompletion =
                new CountDownLatch(1);
        AtomicBoolean intercept =
                new AtomicBoolean();
        doAnswer(invocation -> {
            GetModelEventsResult result =
                    (GetModelEventsResult)
                            invocation.callRealMethod();
            GetModelEvents request = invocation.getArgument(0);
            boolean reconstructsTarget = request.getRequests().stream()
                    .anyMatch(stream -> id.toString().equals(stream.getModelId())
                                        && stream.getMaxSize() > 0);
            if (reconstructsTarget
                && intercept.compareAndSet(true, false)) {
                reconstructionLoaded.countDown();
                allowReconstructionCompletion.await();
            }
            return result;
        }).when(eventStoreClient)
                .getModelEvents(any());
        Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive().disableShutdownHook().withModelCache(cache).build(client));
        ExecutorService reconstructionExecutor =
                Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try {
            fluxzero.commandGateway().send(
                    new CreateAccount(id, 5)).join();
            long oldStateIndex =
                    currentStateIndex(fluxzero);
            DefaultModelRepository repository =
                    (DefaultModelRepository)
                            fluxzero.modelRepository();
            getFieldValue(
                    "modelCacheTracker", repository)
                    .map(ModelCacheTracker.class::cast)
                    .orElseThrow()
                    .close();
            repository.invalidateModels(
                    List.of(id.toString()));
            intercept.set(true);

            CompletableFuture<Entity<Account>>
                    olderReconstruction =
                    CompletableFuture.supplyAsync(
                            () -> repository.load(id),
                            reconstructionExecutor);
            assertTrue(reconstructionLoaded.await(5L, TimeUnit.SECONDS));

            repository.updateAfterCommit(
                    List.of(committed(
                            repository, id, 20, 1L,
                            oldStateIndex + 1L)));
            allowReconstructionCompletion
                    .countDown();

            assertEquals(
                    new Account(id, 5),
                    olderReconstruction.get(5L, TimeUnit.SECONDS).get());
            AtomicReference<Entity<?>> cached =
                    new AtomicReference<>();
            cache.<Object>modifyEach((ignored, value) -> {
                if (value instanceof Entity<?> entity) {
                    cached.set(entity);
                }
                return value;
            });
            assertNotNull(cached.get());
            assertEquals(
                    new Account(id, 20),
                    cached.get().get());
            assertEquals(
                    oldStateIndex + 1L,
                    ((ModelRoot<?>) cached.get())
                            .stateIndex());
        } finally {
            allowReconstructionCompletion.countDown();
            try {
                reconstructionExecutor.shutdownNow();
                assertTrue(reconstructionExecutor.awaitTermination(5L, TimeUnit.SECONDS));
            } finally {
                fluxzero.close();
            }
        }
    }

    private static List<Cache> modelCaches() {
        // These tests exercise revision fencing; GC and unrelated parallel tests must not evict the asserted entry.
        return List.of(
                new SoftReferenceCache(100, Runnable::run, null, Duration.ofMinutes(1), false),
                new AdaptiveObjectCache(100, MemoryPressureController.none()));
    }

    private static DefaultModelRepository.Commit.Outcome
            committed(
                    DefaultModelRepository repository,
                    AccountId id,
                    int balance,
                    long sequenceNumber,
                    long stateIndex) {
        try {
            JacksonSerializer serializer = new JacksonSerializer();
            Account value = new Account(id, balance);
            DeserializingMessage message = new DeserializingMessage(
                    new Message(new ChangeAccount(id, 0)), EVENT, serializer);
            CommitAttempt attempt = ModelCommitTestBuilder.attempt(
                    Math.max(0L, stateIndex - 1L), id.toString(), Account.class,
                    sequenceNumber - 1L, null, value,
                    ChangeAccount.class.getDeclaredMethod("apply", Account.class), message);
            DefaultModelRepository.Commit committer = repository.new Commit(
                    mock(EventStoreClient.class), serializer, serializer,
                    DispatchInterceptor.noOp, "test", serializer,
                    GraphProjectionCompletion.ASYNC);
            DefaultModelRepository.Commit.Outcome prepared =
                    committer.prepare("commit-" + stateIndex, attempt);
            return prepared.accepted(
                    CommitModelsResult.acceptedSingleTarget(
                            prepared.commit().getRequestId(),
                            prepared.commit().getCommitId(),
                            stateIndex, sequenceNumber, id.toString(),
                            stateIndex, true));
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void interceptorOutputsPrefetchDistinctModelsInOnePinnedBatch() {
        AccountId first = new AccountId("bulk-1");
        AccountId second = new AccountId("bulk-2");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient = spy(localClient.getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableAutomaticModelCaching()
                .disableShutdownHook()
                .build(client))) {
            fluxzero.commandGateway().send(new CreateAccounts(List.of(
                    new CreateAccount(first, 1),
                    new CreateAccount(second, 2)))).join();

            var captor = org.mockito.ArgumentCaptor.forClass(GetModelEvents.class);
            verify(eventStoreClient, atLeastOnce())
                    .getModelEvents(captor.capture());
            assertEquals(
                    List.of(2),
                    captor.getAllValues().stream()
                            .filter(request -> !request.getRequests().isEmpty())
                            .map(request -> request.getRequests().size())
                            .toList());
            clearInvocations(eventStoreClient);
            assertEquals(
                    new Account(first, 1),
                    fluxzero.modelRepository().load(first).get());
            assertEquals(
                    new Account(second, 2),
                    fluxzero.modelRepository().load(second).get());
        }
    }

    @Test
    void olderCommitCompletionCannotOverwriteANewerCachedModel() {
        modelCaches().forEach(cache -> {
            try {
                JacksonSerializer serializer = new JacksonSerializer();
                DefaultModelRepository repository = new DefaultModelRepository(
                        client, documentStore, serializer,
                        mock(EntityHelper.class), null,
                        cache, List.of());
                AccountId id = new AccountId("fenced");
                repository.updateAfterCommit(List.of(
                        committed(repository, id, 20, 1L, 20L)));
                repository.updateAfterCommit(List.of(
                        committed(repository, id, 10, 0L, 10L)));
                AtomicReference<Entity<?>> cached = new AtomicReference<>();
                cache.<Object>modifyEach((ignored, value) -> {
                    if (value instanceof Entity<?> entity) {
                        cached.set(entity);
                    }
                    return value;
                });

                assertNotNull(cached.get());
                assertEquals(new Account(id, 20), cached.get().get());
                assertEquals(20L, ((ModelRoot<?>) cached.get()).stateIndex());
            } finally {
                cache.close();
            }
        });
    }

    private static Fluxzero withModelHandlers(Fluxzero fluxzero) {
        Object[] handlerTypes = Arrays.stream(
                        DefaultModelRepositoryTest.class.getDeclaredClasses())
                .filter(type -> {
                    EntityMetadata metadata = EntityMetadata.of(type);
                    return metadata.isModel() || metadata.handlerMethods().stream()
                            .anyMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                                                 || handler.kind() == EntityMetadata.HandlerKind.APPLY
                                                    && !handler.targetModelTypes().isEmpty());
                })
                .toArray();
        fluxzero.registerHandlers(handlerTypes);
        return fluxzero;
    }

    private static long commit(
            Fluxzero fluxzero,
            String commitId,
            long readStateIndex,
            Object event,
            Class<?> modelType,
            String... targetIds) {
        ModelCommitStep substep = ModelCommitStep.builder()
                .event(new Message(event).serialize(fluxzero.serializer()))
                .publishEvent(false)
                .targets(java.util.Arrays.stream(targetIds)
                                 .map(modelId -> ModelCommitTarget.builder()
                                         .modelId(modelId)
                                         .modelType(io.fluxzero.sdk.modeling.ModelNames.name(modelType))
                                         .storeEvent(true)
                                         .updateState(true)
                                         .relationships(List.of())
                                         .build())
                                 .toList())
                .build();
        CommitModels commit = new CommitModels(
                commitId, readStateIndex, List.of(targetIds),
                List.of(substep), ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);
        CommitModelsResult result = fluxzero.client().getEventStoreClient()
                .commitModels(commit).join();
        if (result.isRebaseRequired()) {
            commit = new CommitModels(
                    commitId, result.getRebaseStateIndex(), List.of(targetIds),
                    List.of(substep), ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);
            result = fluxzero.client().getEventStoreClient()
                    .commitModels(commit).join();
        }
        assertTrue(result.isAccepted());
        return result.getUpdates().getLast()
                .getStateIndex();
    }

    private static void commitDirectDocument(
            Fluxzero fluxzero, String commitId, String modelId,
            String modelType, String collection, Object value) {
        commitDirectDocument(
                fluxzero.client(), fluxzero.serializer(),
                fluxzero.configuration().documentSerializer(),
                commitId, modelId, modelType, collection, value,
                null, null, Metadata.empty());
    }

    private static void commitDirectDocument(
            Client client,
            Serializer serializer,
            DocumentSerializer documentSerializer,
            String commitId,
            String modelId,
            String modelType,
            String collection,
            Object value,
            Instant timestamp,
            Instant end,
            Metadata metadata) {
        ModelCommitStep substep = ModelCommitStep.builder()
                .event(new Message(value).serialize(serializer))
                .targets(List.of(ModelCommitTarget.builder()
                                         .modelId(modelId)
                                         .modelType(modelType)
                                         .expectedSequenceNumber(-1L)
                                         .updateState(true)
                                         .document(new ModelDocumentMutation(
                                                 collection,
                                                 documentSerializer.toDocument(
                                                         value, modelId, collection,
                                                         timestamp, end, metadata)))
                                         .relationships(List.of())
                                         .build()))
                .build();
        CommitModelsResult result = client.getEventStoreClient()
                .commitModels(new CommitModels(
                        commitId, -1L, List.of(modelId), List.of(substep),
                        ModelConflictPolicy.ACCEPT, Guarantee.STORED, true))
                .join();
        assertTrue(result.isAccepted());
    }

    private static long commitModels(
            Fluxzero fluxzero,
            String commitId,
            long readStateIndex,
            List<String> readModelIds,
            CommitEvent... events) {
        List<ModelCommitStep> substeps = java.util.Arrays.stream(events)
                .map(event -> ModelCommitStep.builder()
                        .event(new Message(event.payload()).serialize(fluxzero.serializer()))
                        .publishEvent(false)
                        .targets(List.of(ModelCommitTarget.builder()
                                                 .modelId(event.targetId())
                                                 .modelType(io.fluxzero.sdk.modeling.ModelNames.name(event.modelType()))
                                                 .storeEvent(true)
                                                 .updateState(true)
                                                 .relationships(List.of())
                                                 .build()))
                        .build())
                .toList();
        CommitModels commit = new CommitModels(
                commitId, readStateIndex, readModelIds, substeps,
                ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);
        CommitModelsResult result = fluxzero.client().getEventStoreClient()
                .commitModels(commit).join();
        if (result.isRebaseRequired()) {
            commit = new CommitModels(
                    commitId, result.getRebaseStateIndex(), readModelIds, substeps,
                    ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);
            result = fluxzero.client().getEventStoreClient()
                    .commitModels(commit).join();
        }
        assertTrue(result.isAccepted());
        return result.getUpdates().getLast()
                .getStateIndex();
    }

    private static long currentStateIndex(
            Fluxzero fluxzero) {
        return fluxzero.client()
                .getEventStoreClient()
                .getModelEvents(
                        new GetModelEvents(
                                List.of(), ModelReadBoundary.current(), 0L))
                .getStateIndex();
    }

    private record CommitEvent(Object payload, String targetId, Class<?> modelType) {
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "products"))
    private record Product(@EntityId ProductId productId, String name) {
    }

    private static class ProductId extends Id<Product> {
        ProductId(String id) {
            super(id, "product-");
        }
    }

    @Model(searchable = false)
    private record AffixedDeletion(
            @EntityId(prefix = "move-", postfix = "-state") AffixedDeletionId id) {
    }

    private static class AffixedDeletionId extends Id<AffixedDeletion> {
        private AffixedDeletionId(String id) {
            super(id, "affixed-");
        }
    }

    @Model(searchable = false)
    private record Account(@EntityId AccountId accountId, int balance) {
    }

    private static class AccountId extends Id<Account> {
        private AccountId(String id) {
            super(id, "account-");
        }
    }

    private record ChangeAccount(AccountId accountId, int delta) {
        @Apply
        Account apply(Account account) {
            return new Account(accountId, (account == null ? 0 : account.balance()) + delta);
        }
    }

    private record CreateAccount(AccountId accountId, int balance) {
        @Apply
        Account apply() {
            return new Account(accountId, balance);
        }
    }

    @Model(searchable = false, checkpointPeriod = 1)
    private record CheckpointAccount(
            @EntityId CheckpointAccountId accountId,
            int balance) {
    }

    private static class CheckpointAccountId
            extends Id<CheckpointAccount> {
        private CheckpointAccountId(String id) {
            super(id, "checkpoint-account-");
        }
    }

    @Model(searchable = true, name = "RenamedAccount", persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "aliasedAccounts"))
    private record AliasedAccount(
            @EntityId AliasedAccountId accountId,
            int balance) {
    }

    private static class AliasedAccountId
            extends Id<AliasedAccount> {
        private AliasedAccountId(String id) {
            super(id, "aliased-account-");
        }
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    private record AliasAccount(
            @EntityId AliasAccountId accountId,
            @Alias String code,
            int balance) {
    }

    private static class AliasAccountId
            extends Id<AliasAccount> {
        private AliasAccountId(String id) {
            super(id, "alias-account-");
        }
    }

    private record CreateAccounts(List<CreateAccount> accounts) {
        @InterceptApply
        List<CreateAccount> expand() {
            return accounts;
        }
    }

    @Model(searchable = false, cachingDepth = 2)
    private record HistoryAccount(
            @EntityId HistoryAccountId accountId,
            int balance) {
    }

    private static class HistoryAccountId
            extends Id<HistoryAccount> {
        private HistoryAccountId(String id) {
            super(id, "history-account-");
        }
    }

    @Model(searchable = false)
    private record Inventory(@EntityId InventoryId inventoryId, int available) {
    }

    private static class InventoryId extends Id<Inventory> {
        private InventoryId(String id) {
            super(id, "inventory-");
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "documentInventory"))
    private record DocumentInventory(
            @EntityId DocumentInventoryId inventoryId,
            int available) {
    }

    private static class DocumentInventoryId
            extends Id<DocumentInventory> {
        private DocumentInventoryId(String id) {
            super(id, "document-inventory-");
        }
    }

    @Model(searchable = false)
    private record Order(@EntityId OrderId orderId, int observedInventory) {
    }

    private static class OrderId extends Id<Order> {
        private OrderId(String id) {
            super(id, "order-");
        }
    }

    @Model(searchable = false)
    private record DocumentOrder(
            @EntityId DocumentOrderId orderId,
            int observedInventory) {
    }

    private static class DocumentOrderId
            extends Id<DocumentOrder> {
        private DocumentOrderId(String id) {
            super(id, "document-order-");
        }
    }

    @Model(searchable = false)
    private record UpcastAccount(
            @EntityId UpcastAccountId accountId,
            int balance) {
    }

    private static class UpcastAccountId
            extends Id<UpcastAccount> {
        private UpcastAccountId(String id) {
            super(id, "upcast-account-");
        }
    }

    @Model(searchable = false, cached = true)
    private record EvolvedLedger(
            @EntityId EvolvedLedgerId id,
            int balance) {
    }

    private static class EvolvedLedgerId
            extends Id<EvolvedLedger> {
        private EvolvedLedgerId(String id) {
            super(id, "evolved-ledger-");
        }
    }

    @Revision(1)
    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, cached = true, searchSettings = @SearchSettings(collection = "evolvedDocuments"))
    private record EvolvedDocument(
            @EntityId EvolvedDocumentId id,
            int balance,
            String marker) {
    }

    private static class EvolvedDocumentId
            extends Id<EvolvedDocument> {
        private EvolvedDocumentId(String id) {
            super(id, "evolved-document-");
        }
    }

    @Revision(1)
    @Model(searchable = false, snapshotPeriod = 2, maxSnapshotCount = 2, cached = false)
    private record EvolvedSnapshot(
            @EntityId EvolvedSnapshotId id,
            int balance,
            String marker) {
    }

    private static class EvolvedSnapshotId
            extends Id<EvolvedSnapshot> {
        private EvolvedSnapshotId(String id) {
            super(id, "evolved-snapshot-");
        }
    }

    @Model(searchable = false, snapshotPeriod = 2, cached = false)
    private record SnapshotAccount(
            @EntityId SnapshotAccountId accountId, int balance) {
    }

    private static class SnapshotAccountId extends Id<SnapshotAccount> {
        private SnapshotAccountId(String id) {
            super(id, "snapshot-account-");
        }
    }

    @Model(searchable = false, ignoreUnknownEvents = true)
    private record LenientAccount(
            @EntityId LenientAccountId accountId, int balance) {
    }

    private static class LenientAccountId extends Id<LenientAccount> {
        private LenientAccountId(String id) {
            super(id, "lenient-account-");
        }
    }

    @Model(searchable = false)
    private record Shipment(
            @EntityId ShipmentId shipmentId, int score) {
    }

    private static class ShipmentId extends Id<Shipment> {
        private ShipmentId(String id) {
            super(id, "shipment-");
        }
    }

    @Model(searchable = false)
    private record GraphRoot(
            @EntityId GraphRootId graphRootId, String name) {
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, graphProjection = @GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC,
                    collection = "repository-graphs"))
    private record ProjectedRoot(
            @EntityId String id) {
    }

    @Model(searchable = false)
    @Revision(1)
    private record RevisionedProjectedChild(
            @EntityId String id,
            @Parent(value = ProjectedRoot.class, pathInParent = "children")
            String rootId) {
    }

    private static class GraphRootId extends Id<GraphRoot> {
        private GraphRootId(String id) {
            super(id, "graph-root-");
        }
    }

    @Model(searchable = false)
    private record GraphChild(
            @EntityId GraphChildId graphChildId,
            @Parent(pathInParent = "children") GraphRootId graphRootId,
            String name) {
    }

    private static class GraphChildId extends Id<GraphChild> {
        private GraphChildId(String id) {
            super(id, "graph-child-");
        }
    }

    @Model(searchable = false)
    private record GraphGrandchild(
            @EntityId GraphGrandchildId graphGrandchildId,
            @Parent(pathInParent = "grandchildren") GraphChildId graphChildId,
            String name) {
    }

    private static class GraphGrandchildId extends Id<GraphGrandchild> {
        private GraphGrandchildId(String id) {
            super(id, "graph-grandchild-");
        }
    }

    @Model(searchable = false)
    private record UnplacedChild(
            @EntityId UnplacedChildId unplacedChildId,
            @Parent GraphRootId graphRootId) {
    }

    private static class UnplacedChildId extends Id<UnplacedChild> {
        private UnplacedChildId(String id) {
            super(id, "unplaced-child-");
        }
    }

}
