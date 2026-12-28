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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.DeleteModel;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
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
import io.fluxzero.common.api.modeling.ModelSnapshotMutation;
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
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Alias;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.DefaultEntityHelper;
import io.fluxzero.sdk.modeling.SearchSettings;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityHelper;
import io.fluxzero.sdk.modeling.EventPublicationStrategy;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.Graph;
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
import io.fluxzero.sdk.persisting.search.Searchable;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void delegatesDeletionPlanningUsingTheExactId() {
        EventStoreClient eventStore =
                mock(EventStoreClient.class);
        ModelDeletionPlan expected =
                new ModelDeletionPlan(
                        1L, "product-1",
                        ModelDeletionCascade.DESCENDANTS,
                        12, 5_000,
                        12L, "fingerprint",
                        3, 1, 5L, 2L,
                        List.of("product-1"));
        when(client.getEventStoreClient())
                .thenReturn(eventStore);
        when(eventStore.planModelDeletion(any()))
                .thenReturn(expected);

        ModelDeletionPlan result =
                repository.planDeletion(
                        new ProductId("1"),
                        ModelDeletionCascade.DESCENDANTS);

        assertEquals(expected, result);
        verify(eventStore)
                .planModelDeletion(
                        org.mockito.ArgumentMatchers.argThat(
                                request ->
                                        "product-1".equals(
                                                request.getModelId())
                                        && request.getCascade()
                                           == ModelDeletionCascade.DESCENDANTS));
    }

    @Test
    void ownsIdempotentGraphProjectionRegistrationAndRetriesFailures() {
        EventStoreClient eventStore = mock(EventStoreClient.class);
        ModelGraphProjectionStatus status =
                new ModelGraphProjectionStatus(
                        0L, "repository-graphs",
                        -1L, -1L, 0L, 0L, false);
        when(client.getEventStoreClient()).thenReturn(eventStore);
        when(eventStore.registerModelGraphProjection(any()))
                .thenReturn(
                        CompletableFuture.failedFuture(
                                new IllegalStateException("temporarily unavailable")),
                        CompletableFuture.completedFuture(status),
                        CompletableFuture.completedFuture(status));

        assertThrows(
                CompletionException.class,
                () -> repository.registerGraphProjection(
                        ProjectedRoot.class, false).join());
        assertEquals(status, repository.registerGraphProjection(
                ProjectedRoot.class, false).join());
        assertEquals(status, repository.registerGraphProjection(
                ProjectedRoot.class, false).join());
        assertEquals(status, repository.registerGraphProjection(
                ProjectedRoot.class, true).join());

        var requests = org.mockito.ArgumentCaptor.forClass(
                io.fluxzero.common.api.modeling.RegisterModelGraphProjection.class);
        verify(eventStore, times(3))
                .registerModelGraphProjection(requests.capture());
        assertEquals(
                List.of(false, false, true),
                requests.getAllValues().stream()
                        .map(io.fluxzero.common.api.modeling.RegisterModelGraphProjection::isRebuild)
                        .toList());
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
    void rejectsDuplicateLogicalModelNamesAtCatalogRegistration() {
        @Model(searchable = false, name = "DuplicateLogicalName")
        record First(@EntityId String id) {
        }
        @Model(searchable = false, name = "DuplicateLogicalName")
        record Second(@EntityId String id) {
        }
        IllegalStateException failure = assertThrows(
                IllegalStateException.class,
                () -> repository.configureModelTypes(
                        () -> List.of(First.class, Second.class)));

        assertTrue(failure.getMessage().contains("DuplicateLogicalName"));
        assertTrue(failure.getMessage().contains(First.class.getName()));
        assertTrue(failure.getMessage().contains(Second.class.getName()));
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
    void delegatesGraphProjectionAwaitToItsDurableCapability() {
        EventStoreClient eventStore = mock(EventStoreClient.class);
        ModelGraphProjectionStatus status =
                new ModelGraphProjectionStatus(
                        0L, "repository-graphs",
                        3L, 5L, 0L, 0L, false);
        when(client.getEventStoreClient()).thenReturn(eventStore);
        when(eventStore.awaitModelGraphProjection(any()))
                .thenReturn(CompletableFuture.completedFuture(status));

        Map<Class<?>, Set<String>> projections = new LinkedHashMap<>();
        projections.put(ProjectedRoot.class, Set.of("root-1"));
        projections.put(AlternateProjectedRoot.class, Set.of("root-2"));

        repository.awaitGraphProjections(projections, 3L, 5L).join();
        verify(eventStore).awaitModelGraphProjection(
                org.mockito.ArgumentMatchers.argThat(request ->
                        "repository-graphs".equals(request.getCollection())
                        && request.getFirstStateIndex() == 3L
                        && request.getStateIndex() == 5L
                        && Set.copyOf(request.getModelIds())
                                .equals(Set.of("root-1", "root-2"))));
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
    void refusesUnplannedDescendantDeletion() {
        CompletionException failure =
                assertThrows(
                        CompletionException.class,
                        () -> repository.deleteModel(
                                        new ProductId("1"),
                                        ModelDeletionCascade.DESCENDANTS)
                                .join());

        assertInstanceOf(
                IllegalArgumentException.class,
                failure.getCause());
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
    void loadsDocumentBasedModelFromItsInternalSourceCollection() {
        ProductId id = new ProductId("1");
        Product product = new Product(id, "first");
        when(documentStore.fetchDocument(id.toString(), "products", Product.class))
                .thenReturn(Optional.of(product));

        var result = repository.load(id);

        assertEquals(id.toString(), result.id());
        assertEquals(Product.class, result.type());
        assertEquals(product, result.get());
        assertEquals("productId", result.idProperty());
        assertEquals(0L, result.sequenceNumber());
        assertEquals(0L, ((ModelRoot<?>) result.root()).stateIndex());
        verify(documentStore).fetchDocument(id.toString(), "products", Product.class);
        verify(eventStoreClient, times(0)).getModelEvents(any());
    }

    @Test
    void missingDirectDocumentReturnsTypedEmptyEntity() {
        ProductId id = new ProductId("missing");
        when(documentStore.fetchDocument(id.toString(), "products", Product.class))
                .thenReturn(Optional.empty());

        LocalClient local = LocalClient.newInstance(null);
        try {
            when(eventStoreClient.getModelEvents(any())).thenAnswer(invocation ->
                    local.getEventStoreClient().getModelEvents(invocation.getArgument(0)));
            var result = repository.load(id);
            assertEquals(id.toString(), result.id());
            assertEquals(Product.class, result.type());
            assertFalse(result.isPresent());
        } finally {
            local.shutDown();
        }
    }

    @Test
    void rejectsDocumentWhoseEntityIdDoesNotMatchStorageKey() {
        when(documentStore.fetchDocument("product-1", "products", Product.class))
                .thenReturn(Optional.of(new Product(new ProductId("other"), "wrong")));

        EventSourcingException exception = assertThrows(
                EventSourcingException.class,
                () -> repository.load("product-1", Product.class));

        assertEquals(
                "Stored model document 'product-1' reports @EntityId 'product-other'",
                exception.getMessage());
    }

    @Test
    void untypedLoadResolvesStoredLogicalModelNameWithoutAClassNameAlias() {
        AliasedAccountId id =
                new AliasedAccountId("renamed-type");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            commitDirectDocument(
                    fluxzero, "renamed-type", id.toString(),
                    io.fluxzero.sdk.modeling.ModelNames.name(AliasedAccount.class),
                    "aliasedAccounts",
                    new AliasedAccount(id, 7));

            Entity<Object> loaded =
                    fluxzero.modelRepository()
                            .load(id.toString(),
                                  Object.class);

            assertEquals(AliasedAccount.class,
                         loaded.type());
            assertEquals(new AliasedAccount(id, 7),
                         loaded.get());
        }
    }

    @Test
    void missingUntypedModelReturnsEmptyObjectEntity() {
        try (Fluxzero fluxzero = configuredFluxzero()) {
            Entity<Object> loaded =
                    fluxzero.modelRepository()
                            .load("missing-model");

            assertEquals("missing-model", loaded.id());
            assertEquals(Object.class, loaded.type());
            assertTrue(loaded.isEmpty());
            assertEquals(-1L, loaded.sequenceNumber());
            assertEquals(
                    -1L,
                    assertInstanceOf(
                            ModelRoot.class,
                            loaded).stateIndex());
        }
    }

    @Test
    void reconstructsCheckpointedStreamsInParallelWithinOneReplaySession() {
        List<CreateCheckpointAccount> creates = IntStream.range(0, 256)
                .mapToObj(index -> new CreateCheckpointAccount(
                        new CheckpointAccountId(Integer.toString(index)), index))
                .toList();
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway()
                    .send(new CreateCheckpointAccounts(creates))
                    .join();
            List<CheckpointAccountId> ids = creates.stream()
                    .map(CreateCheckpointAccount::accountId)
                    .toList();
            DefaultModelRepository repository =
                    (DefaultModelRepository) fluxzero.modelRepository();
            repository.invalidateModels(ids.stream().map(Object::toString).toList());

            List<Entity<CheckpointAccount>> loaded =
                    repository.loadAll(ids, CheckpointAccount.class);

            assertEquals(
                    creates.stream()
                            .map(create -> new CheckpointAccount(
                                    create.accountId(), create.balance()))
                            .toList(),
                    loaded.stream().map(Entity::get).toList());
        }
    }

    @Test
    void firstModelStateRequiresAStoredType() {
        try (Fluxzero fluxzero = configuredFluxzero()) {
            CompletionException failure = assertThrows(
                    CompletionException.class,
                    () -> fluxzero.client()
                            .getEventStoreClient().commitModels(
                                    new CommitModels(
                                            "untyped-head",
                                            -1L,
                                            List.of("untyped-head"),
                                            List.of(
                                                    ModelCommitStep.builder()
                                                            .event(new Message("state")
                                                                           .serialize(
                                                                                   fluxzero.serializer()))
                                                            .targets(List.of(
                                                                    ModelCommitTarget.builder()
                                                                            .modelId("untyped-head")
                                                                            .storeEvent(false)
                                                                            .updateState(true)
                                                                            .relationships(List.of())
                                                                            .build()))
                                                    .build()),
                                            ModelConflictPolicy.ACCEPT,
                                            Guarantee.STORED, true)).join());

            assertEquals(
                    "Model untyped-head has no type",
                    failure.getCause().getMessage());
        }
    }

    @Test
    void untypedLoadDoesNotOverrideTheDurableModelTypeFromPayloadHandlers() {
        AccountId id =
                new AccountId("payload-type");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            ModelCommitStep substep =
                    ModelCommitStep.builder()
                            .event(new Message(
                                    new CreateAccount(id, 9))
                                           .serialize(
                                                   fluxzero.serializer()))
                            .targets(List.of(
                                    ModelCommitTarget.builder()
                                            .modelId(id.toString())
                                            .modelType(
                                                    "missing.example.Account")
                                            .storeEvent(true)
                                            .updateState(true)
                                            .relationships(List.of())
                                            .build()))
                            .build();
            CommitModelsResult result =
                    fluxzero.client()
                            .getEventStoreClient()
                            .commitModels(
                                    new CommitModels(
                                            "payload-type",
                                            -1L,
                                            List.of(id.toString()),
                                            List.of(substep),
                                            ModelConflictPolicy.ACCEPT,
                                            Guarantee.STORED, true))
                            .join();
            assertTrue(result.isAccepted());

            EventSourcingException failure = assertThrows(
                    EventSourcingException.class,
                    () -> fluxzero.modelRepository()
                            .load(id.toString(), Object.class));

            ModelReadException contextual = org.junit.jupiter.api.Assertions.assertInstanceOf(ModelReadException.class, failure);
            assertEquals(ModelReadException.Kind.MISSING_MODEL_CONTRACT, contextual.getKind());
            assertEquals("missing.example.Account", contextual.getContext().modelType());
            assertEquals(id.toString(), contextual.getContext().modelId());
        }
    }

    @Test
    void reconstructsEventSourcedModelFromItsIndependentStream() {
        AccountId id = new AccountId("one");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            long created = commit(
                    fluxzero, "create", -1L,
                    new CreateAccount(id, 5), Account.class, id.toString());
            commit(fluxzero, "change", created,
                   new ChangeAccount(id, 2), Account.class, id.toString());

            var result = fluxzero.modelRepository().load(id);

            assertEquals(new Account(id, 7), result.get());
            assertEquals(1L, result.sequenceNumber());
        }
    }

    @Test
    void staleAcceptedEventReconstructsAgainstItsRebasedReadBoundary() {
        AccountId id = new AccountId("stale");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            long created = commit(
                    fluxzero, "create-stale", -1L,
                    new CreateAccount(id, 0), Account.class, id.toString());
            commit(fluxzero, "first-writer", created,
                   new ChangeAccount(id, 1), Account.class, id.toString());
            commit(fluxzero, "stale-writer", created,
                   new ChangeAccount(id, 10), Account.class, id.toString());

            var result = fluxzero.modelRepository().load(id);

            assertEquals(new Account(id, 11), result.get());
            assertEquals(2L, result.sequenceNumber());
        }
    }

    @Test
    void reconstructsHistoricalCrossModelDependencyAtStoredReadBoundary() {
        InventoryId inventoryId = new InventoryId("one");
        OrderId orderId = new OrderId("one");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            long stock = commit(
                    fluxzero, "stock-5", -1L,
                    new CreateInventory(inventoryId, 5),
                    Inventory.class, inventoryId.toString());
            long order = commit(
                    fluxzero, "create-order", stock,
                    new CreateOrder(orderId, inventoryId),
                    Order.class, orderId.toString());
            commit(fluxzero, "stock-100", order,
                   new ChangeInventory(inventoryId, 95), Inventory.class, inventoryId.toString());

            var result = fluxzero.modelRepository().load(orderId);

            assertEquals(new Order(orderId, 5), result.get());
        }
    }

    @Test
    void reconstructsNormallyDocumentLoadedDependencyFromStoredHistory() {
        DocumentInventoryId inventoryId =
                new DocumentInventoryId("history");
        DocumentOrderId orderId =
                new DocumentOrderId("history");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateDocumentInventory(
                            inventoryId, 5)).join();
            fluxzero.commandGateway().send(
                    new CreateDocumentOrder(
                            orderId, inventoryId)).join();
            fluxzero.commandGateway().send(
                    new ChangeDocumentInventory(
                            inventoryId, 95)).join();

            assertEquals(
                    new DocumentInventory(
                            inventoryId, 100),
                    fluxzero.modelRepository()
                            .load(inventoryId).get());
            ((DefaultModelRepository)
                    fluxzero.modelRepository())
                    .invalidateModels(
                            List.of(orderId.toString()));

            assertEquals(
                    new DocumentOrder(orderId, 5),
                    fluxzero.modelRepository()
                            .load(orderId).get());
        }
    }

    @Test
    void selectsHistoryForHistoricalDocumentGraphAndProjectionForCurrentGraph() {
        DocumentInventoryId inventoryId =
                new DocumentInventoryId("historical-graph");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateDocumentInventory(
                            inventoryId, 5)).join();
            Graph<DocumentInventory> original =
                    fluxzero.modelRepository().loadGraph(inventoryId);

            fluxzero.commandGateway().send(
                    new ChangeDocumentInventoryWithoutHistory(
                            inventoryId, 95)).join();

            assertEquals(
                    new DocumentInventory(inventoryId, 5),
                    fluxzero.modelRepository().loadGraphAt(
                            inventoryId, original.stateIndex()).get());
            assertEquals(
                    new DocumentInventory(inventoryId, 100),
                    fluxzero.modelRepository().loadGraph(inventoryId).get());
        }
    }

    @Test
    void rejectsEventSourcedDependencyOnIncompleteDocumentModelHistory() {
        DocumentInventoryId inventoryId =
                new DocumentInventoryId("gap");
        DocumentOrderId orderId =
                new DocumentOrderId("gap");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateDocumentInventory(
                            inventoryId, 5)).join();
            fluxzero.commandGateway().send(
                    new ChangeDocumentInventoryWithoutHistory(
                            inventoryId, 95)).join();

            CompletionException failure = assertThrows(
                    CompletionException.class,
                    () -> fluxzero.executeModelCommit(
                            new Message(new CreateDocumentOrder(
                                    orderId,
                                    inventoryId))).join());

            assertInstanceOf(
                    EventSourcingException.class,
                    failure.getCause());
            assertTrue(
                    failure.getCause().getMessage()
                            .matches(
                                    "Model 'document-inventory-gap' cannot be reconstructed at state index \\d+ "
                                    + "because its stored history is incomplete: a change was stored without an event.*"));
            assertFalse(
                    fluxzero.modelRepository()
                            .load(orderId).isPresent());
        }
    }

    @Test
    void logicalDeleteAndRecreateReplayAsDistinctStoredRevisions() {
        AccountId id =
                new AccountId("delete-recreate");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateAccount(id, 1)).join();
            fluxzero.commandGateway().send(
                    new DeleteAccount(id)).join();
            fluxzero.commandGateway().send(
                    new CreateAccount(id, 7)).join();
            ((DefaultModelRepository)
                    fluxzero.modelRepository())
                    .invalidateModels(
                            List.of(id.toString()));

            var result =
                    fluxzero.modelRepository().load(id);

            assertEquals(
                    new Account(id, 7), result.get());
            assertEquals(2L, result.sequenceNumber());
        }
    }

    @Test
    void reconstructionUsesTheConfiguredEventUpcasters() {
        UpcastAccountId id =
                new UpcastAccountId("one");
        JacksonSerializer serializer =
                new JacksonSerializer();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null)))) {
            fluxzero.commandGateway().send(
                    new CreateUpcastAccount(id, 1)).join();
            fluxzero.commandGateway().send(
                    new UpcastAccountChange(id, 2)).join();
            serializer.registerUpcasters(
                    new AccountChangeUpcaster());
            ((DefaultModelRepository)
                    fluxzero.modelRepository())
                    .invalidateModels(
                            List.of(id.toString()));

            assertEquals(
                    new UpcastAccount(id, 21),
                    fluxzero.modelRepository()
                            .load(id).get());
        }
    }

    @Test
    void modelEventUpcastingPreservesSplitDropHistoricalAndFreshRepositoryReads() {
        EvolvedLedgerId id = new EvolvedLedgerId("matrix");
        JacksonSerializer serializer = new JacksonSerializer();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null)))) {
            commit(
                    fluxzero, "evolution-create", -1L,
                    new OpenEvolvedLedger(id, 1),
                    EvolvedLedger.class, id.toString());
            long splitBoundary = commit(
                    fluxzero, "evolution-split", 0L,
                    new LegacySplitLedgerChange(id, 2),
                    EvolvedLedger.class, id.toString());
            long dropBoundary = commit(
                    fluxzero, "evolution-drop", splitBoundary,
                    new LegacyDroppedLedgerChange(id, 100),
                    EvolvedLedger.class, id.toString());
            commit(
                    fluxzero, "evolution-current", dropBoundary,
                    new CurrentLedgerChange(id, 3),
                    EvolvedLedger.class, id.toString());
            serializer.registerUpcasters(new LedgerEventUpcaster());

            DefaultModelRepository repository =
                    (DefaultModelRepository) fluxzero.modelRepository();
            repository.invalidateModels(List.of(id.toString()));

            assertEquals(
                    new EvolvedLedger(id, 5),
                    repository.loadGraphAt(id, splitBoundary).get());
            assertEquals(
                    new EvolvedLedger(id, 5),
                    repository.loadGraphAt(id, dropBoundary).get());
            assertEquals(
                    new EvolvedLedger(id, 8),
                    repository.load(id).get());
            assertEquals(
                    new EvolvedLedger(id, 8),
                    freshRepository(fluxzero, serializer).load(id).get());
        }
    }

    @Test
    void reconstructionIncludesEarlierSubstepsFromTheSameCommit() {
        InventoryId inventoryId = new InventoryId("prefix");
        OrderId orderId = new OrderId("prefix");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            long stock = commit(
                    fluxzero, "prefix-stock", -1L,
                    new CreateInventory(inventoryId, 5),
                    Inventory.class, inventoryId.toString());
            commitModels(
                    fluxzero, "prefix-commit", stock,
                    List.of(inventoryId.toString(), orderId.toString()),
                    new CommitEvent(
                            new ChangeInventory(inventoryId, 1),
                            inventoryId.toString(), Inventory.class),
                    new CommitEvent(
                            new CreateOrder(orderId, inventoryId),
                            orderId.toString(), Order.class));

            var result = fluxzero.modelRepository().load(orderId);

            assertEquals(new Order(orderId, 6), result.get());
        }
    }

    @Test
    void standardFluxzeroConfigurationLoadsItsAtomicDirectModelDocument() {
        ProductId id = new ProductId("configured");
        Product product = new Product(id, "configured");
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null))) {
            commitDirectDocument(
                    fluxzero, "configured-product", id.toString(),
                    Product.class.getSimpleName(), "products", product);

            var result = fluxzero.modelRepository().load(id);

            assertEquals(product, result.get());
            assertEquals(id.toString(), result.id());
        }
    }

    @Test
    void customDocumentSerializerRoundTripsRepositoryReadsAfterRestart() {
        JacksonSerializer serializer = new JacksonSerializer();
        EnvelopeDocumentSerializer documentSerializer =
                new EnvelopeDocumentSerializer(serializer);
        Instant timestamp = Instant.parse("2026-08-31T10:15:30Z");
        Instant end = timestamp.plusSeconds(60);
        Metadata metadata = Metadata.of("tenant", "acme");
        ProductId firstId = new ProductId("enveloped-first");
        ProductId secondId = new ProductId("enveloped-second");
        Product first = new Product(firstId, "first");
        Product second = new Product(secondId, "second");
        LocalClient client = LocalClient.newInstance(null);

        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .replaceDocumentSerializer(documentSerializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(client))) {
            commitDirectDocument(
                    client, serializer, documentSerializer,
                    "enveloped-first", firstId.toString(),
                    Product.class.getSimpleName(), "products", first,
                    timestamp, end, metadata);
            commitDirectDocument(
                    client, serializer, documentSerializer,
                    "enveloped-second", secondId.toString(),
                    Product.class.getSimpleName(), "products", second,
                    timestamp, end, metadata);

            DefaultModelRepository restarted =
                    freshRepository(fluxzero, serializer);

            assertEquals(first, restarted.load(firstId).get());
            assertEquals(second, restarted.loadCurrent(
                    secondId, Product.class).get());
            assertEquals(
                    List.of(first, second),
                    restarted.loadAll(
                                    List.of(firstId, secondId), Product.class)
                            .stream().map(Entity::get).toList());
            assertEquals(first, restarted.loadGraph(firstId).get());

            String namespace = "customer";
            ProductId namespacedId =
                    new ProductId("enveloped-namespaced");
            Product namespaced =
                    new Product(namespacedId, "namespaced");
            commitDirectDocument(
                    client.forNamespace(namespace), serializer,
                    documentSerializer, "enveloped-namespaced",
                    namespacedId.toString(), Product.class.getSimpleName(),
                    "products", namespaced, timestamp, end, metadata);
            assertEquals(
                    namespaced,
                    restarted.forNamespace(namespace)
                            .load(namespacedId).get());

            assertTrue(documentSerializer.reads().stream().allMatch(
                    read -> "products".equals(read.collection())
                            && timestamp.toEpochMilli()
                            == read.timestamp()
                            && end.toEpochMilli() == read.end()
                            && metadata.equals(read.metadata())));
            assertTrue(documentSerializer.reads().stream()
                               .map(DocumentRead::id)
                               .collect(java.util.stream.Collectors.toSet())
                               .containsAll(Set.of(
                                       firstId.toString(),
                                       secondId.toString(),
                                       namespacedId.toString())));
        }
    }

    @Nested
    class CacheFastPathTests {
        @Test
        void acceptedLocalCommitSeedsCacheWithoutPerLoadHeadChecks() {
            AccountId id = new AccountId("cached");
            LocalClient localClient = LocalClient.newInstance(null);
            EventStoreClient eventStoreClient = spy(localClient.getEventStoreClient());
            LocalClient client = spy(localClient);
            doReturn(eventStoreClient).when(client).getEventStoreClient();
            try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                    .disableKeepalive()
                    .disableShutdownHook()
                    .replaceCache(testCache())
                    .build(client))) {
                assertTrue(((DefaultModelRepository) fluxzero.modelRepository())
                                   .cacheTrackingReadiness().join());
                fluxzero.executeModelCommit(
                        new Message(new CreateAccount(id, 5))).join();
                clearInvocations(eventStoreClient);

                assertEquals(new Account(id, 5), fluxzero.modelRepository().load(id).get());
                assertEquals(new Account(id, 5), fluxzero.modelRepository().load(id).get());

                verify(eventStoreClient, times(0))
                        .getModelEvents(any());
            }
        }

        @Test
        void acceptedLocalCommitSeedsTheNextAutomaticApplyWithoutAStoreReload() {
            AccountId id = new AccountId("cached-apply");
            LocalClient localClient = LocalClient.newInstance(null);
            EventStoreClient eventStoreClient = spy(localClient.getEventStoreClient());
            LocalClient client = spy(localClient);
            doReturn(eventStoreClient).when(client).getEventStoreClient();
            try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                    .disableKeepalive()
                    .disableShutdownHook()
                    .replaceCache(testCache())
                    .build(client))) {
                assertTrue(((DefaultModelRepository) fluxzero.modelRepository())
                                   .cacheTrackingReadiness().join());
                fluxzero.executeModelCommit(
                        new Message(new CreateAccount(id, 5))).join();
                clearInvocations(eventStoreClient);

                fluxzero.executeModelCommit(
                        new Message(new ChangeAccount(id, 2))).join();

                assertEquals(
                        new Account(id, 7),
                        fluxzero.modelRepository().load(id).get());
                verify(eventStoreClient, times(0))
                        .getModelEvents(any());
                verify(eventStoreClient, times(1))
                        .commitModels(any());
            }
        }
    }

    @Test
    void loadsIndependentModelByCurrentAliasWithoutSearch() {
        AliasAccountId id = new AliasAccountId("1");
        JacksonSerializer serializer = new JacksonSerializer();
        EnvelopeDocumentSerializer documentSerializer =
                new EnvelopeDocumentSerializer(serializer);
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .replaceDocumentSerializer(documentSerializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(client))) {
            fluxzero.executeModelCommit(
                    new Message(new CreateAliasAccount(
                            id, "first-code", 5))).join();
            String collection = EntityMetadata.validate(AliasAccount.class)
                    .modelDocumentCollection().orElseThrow();
            assertEquals("$modelGraphComponents/AliasAccount", collection);
            SerializedDocument stored = client.getSearchClient()
                    .fetch(new GetDocument(id.toString(), collection)).orElseThrow();
            assertNotNull(stored);
            assertNull(stored.getSummary());
            assertTrue(stored.getFacets().isEmpty());
            assertTrue(stored.getIndexes().isEmpty());
            assertEquals(new AliasAccount(id, "first-code", 5),
                         fluxzero.documentStore()
                                 .fetchDocument(id, AliasAccount.class, AliasAccount.class)
                                 .orElseThrow());
            assertTrue(fluxzero.documentStore().search(AliasAccount.class)
                               .fetchAll().isEmpty());
            ((DefaultModelRepository) fluxzero.modelRepository())
                    .invalidateModels(List.of(id.toString()));

            Graph<AliasAccount> typed = fluxzero.apply(ignored ->
                    Fluxzero.loadModel(
                            "first-code", AliasAccount.class));
            Graph<Object> untyped = fluxzero.apply(ignored ->
                    Fluxzero.loadModel("first-code"));

            assertEquals(id.toString(), typed.id());
            assertEquals(new AliasAccount(
                    id, "first-code", 5), typed.get());
            assertEquals(AliasAccount.class, untyped.type());
            assertEquals(typed.get(), untyped.get());

            fluxzero.executeModelCommit(
                    new Message(new RenameAliasAccount(
                            id, "second-code"))).join();
            ((DefaultModelRepository) fluxzero.modelRepository())
                    .invalidateModels(List.of(id.toString()));

            assertTrue(fluxzero.apply(ignored ->
                    Fluxzero.loadModel(
                            "first-code", AliasAccount.class))
                    .isEmpty());
            Graph<AliasAccount> renamed = fluxzero.apply(ignored ->
                    Fluxzero.loadModel(
                            "second-code", AliasAccount.class));
            assertEquals(id.toString(), renamed.id());
            assertEquals("second-code", renamed.get().code());
            assertTrue(documentSerializer.reads().stream()
                               .anyMatch(read -> id.toString().equals(read.id())
                                                 && collection.equals(read.collection())));
        }
    }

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

            var publicationBarrier = new AtomicReference<CompletableFuture<Void>>();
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
                            if (index == 1) {
                                assertEquals(
                                        new Account(id, 6),
                                        fluxzero.modelRepository()
                                                .load(id).get());
                                publicationBarrier.set(io.fluxzero.sdk.tracking.handling.Invocation.resultPublicationBarrier(current));
                            }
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
            assertThrows(CompletionException.class, () -> publicationBarrier.get().join());
            assertEquals(
                    new Account(id, 7),
                    fluxzero.modelRepository().load(id).get());
            verify(eventStoreClient, times(2))
                    .commitModels(any());
        }
    }

    @Test
    void periodicSnapshotBecomesTheLongStreamLoadCursor() {
        SnapshotAccountId id = new SnapshotAccountId("snapshotted");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient = spy(localClient.getEventStoreClient());
        // Keep the separate-read cursor contract as an older-peer compatibility control.
        doReturn(false).when(eventStoreClient).supportsModelReconstruction(any());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(client))) {
            fluxzero.commandGateway().send(
                    new CreateSnapshotAccount(id, 1)).join();
            fluxzero.commandGateway().send(
                    new ChangeSnapshotAccount(id, 1)).join();
            assertEquals(
                    1L, fluxzero.documentStore()
                            .search("$modelSnapshots").count());
            clearInvocations(eventStoreClient);

            assertEquals(
                    new SnapshotAccount(id, 2),
                    fluxzero.modelRepository().load(id).get());

            var captor = org.mockito.ArgumentCaptor.forClass(GetModelEvents.class);
            verify(eventStoreClient).getModelEvents(captor.capture());
            assertEquals(
                    1L, captor.getValue().getRequests().getFirst()
                            .getLastSequenceNumber());
        }
    }

    @Test
    void directModelDocumentUpcastingSurvivesCacheAndFreshRepositoryReads() {
        EvolvedDocumentId id =
                new EvolvedDocumentId("matrix");
        JacksonSerializer serializer =
                new JacksonSerializer();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null)))) {
            fluxzero.commandGateway().send(
                    new CreateEvolvedDocument(id, 2)).join();
            downgradeOnlyDocument(
                    fluxzero, "evolvedDocuments", id.toString());
            serializer.registerUpcasters(
                    new ModelStateUpcaster());
            DefaultModelRepository repository =
                    (DefaultModelRepository) fluxzero.modelRepository();
            repository.invalidateModels(
                    List.of(id.toString()));

            EvolvedDocument expected =
                    new EvolvedDocument(id, 20, "upcast");
            assertEquals(expected, repository.load(id).get());
            assertEquals(expected, repository.load(id).get());
            assertEquals(
                    expected,
                    freshRepository(fluxzero, serializer)
                            .load(id).get());
        }
    }

    @Test
    void upcastSnapshotCanProduceANewCurrentRevisionSnapshot() {
        EvolvedSnapshotId id =
                new EvolvedSnapshotId("matrix");
        JacksonSerializer serializer =
                new JacksonSerializer();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null)))) {
            fluxzero.commandGateway().send(
                    new CreateEvolvedSnapshot(id, 1)).join();
            fluxzero.commandGateway().send(
                    new ChangeEvolvedSnapshot(id, 1)).join();
            downgradeDocument(
                    fluxzero,
                    fluxzero.documentStore()
                            .search(ModelSnapshotMutation.COLLECTION)
                            .fetchFirst(SerializedDocument.class)
                            .orElseThrow());
            serializer.registerUpcasters(
                    new ModelStateUpcaster());

            Entity<EvolvedSnapshot> evolved =
                    freshRepository(fluxzero, serializer)
                            .load(id);
            long oldSnapshotBoundary =
                    ((ModelRoot<?>) evolved).stateIndex();
            assertEquals(
                    new EvolvedSnapshot(id, 20, "upcast"),
                    evolved.get());

            fluxzero.commandGateway().send(
                    new ChangeEvolvedSnapshot(id, 1)).join();
            fluxzero.commandGateway().send(
                    new ChangeEvolvedSnapshot(id, 1)).join();

            DefaultModelRepository restarted =
                    freshRepository(fluxzero, serializer);
            assertEquals(
                    new EvolvedSnapshot(id, 22, "upcast"),
                    restarted.load(id).get());
            List<SerializedDocument> retainedSnapshots =
                    fluxzero.documentStore()
                            .search(ModelSnapshotMutation.COLLECTION)
                            .fetchAll(SerializedDocument.class);
            assertEquals(
                    2,
                    retainedSnapshots.size());
            assertEquals(
                    new EvolvedSnapshot(id, 20, "upcast"),
                    new ModelSnapshotStore(
                            fluxzero.documentStore(), serializer)
                            .getSnapshot(
                                    id.toString(), oldSnapshotBoundary)
                            .orElseThrow().value());
            assertEquals(
                    new EvolvedSnapshot(id, 20, "upcast"),
                    restarted.loadGraphAt(
                            id, oldSnapshotBoundary).get());
            assertEquals(
                    Set.of(0, 1),
                    retainedSnapshots.stream()
                            .map(document -> document.getDocument()
                                    .getRevision())
                            .collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void cachedModelCatchesUpWithAStoredExternalSuffix() {
        AccountId id = new AccountId("external");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(new CreateAccount(id, 5)).join();
            commit(fluxzero, "external-change",
                   currentStateIndex(fluxzero),
                   new ChangeAccount(id, 2), Account.class, id.toString());

            awaitModelValue(
                    fluxzero, id,
                    new Account(id, 7));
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
    void defaultModelCacheRetainsTenPreviousRevisionsAcrossCommitSubsteps() {
        AccountId id = new AccountId("default-history");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(new CreateAccount(id, 0)).join();
            fluxzero.commandGateway().send(new IncrementAccountRepeatedly(id, 11)).join();

            var revision = fluxzero.modelRepository().load(id);
            for (int balance = 11; balance >= 1; balance--) {
                assertNotNull(revision);
                assertEquals(new Account(id, balance), revision.get());
                revision = revision.previous();
            }
            assertNull(revision);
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
    void boundedCacheRetainsEveryLocalSubstepUpToConfiguredDepth() {
        HistoryAccountId id =
                new HistoryAccountId("bounded");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateHistoryAccount(id, 1)).join();
            fluxzero.commandGateway().send(
                    new ChangeHistoryAccountTwice(id)).join();

            var result = fluxzero.modelRepository().load(id);

            assertEquals(
                    new HistoryAccount(id, 3), result.get());
            assertNotNull(result.previous());
            assertEquals(
                    new HistoryAccount(id, 2),
                    result.previous().get());
            assertNotNull(result.previous().previous());
            assertEquals(
                    new HistoryAccount(id, 1),
                    result.previous().previous().get());
            assertNull(result.previous().previous().previous());
        }
    }

    @Test
    void unknownStoredMembershipFailsUnlessModelExplicitlyIgnoresIt() {
        AccountId accountId = new AccountId("unknown");
        LenientAccountId lenientId = new LenientAccountId("unknown");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            long accountCreated = commit(
                    fluxzero, "unknown-account-create", -1L,
                    new CreateAccount(accountId, 1),
                    Account.class, accountId.toString());
            long accountUnknown = commit(
                    fluxzero, "unknown-account-event",
                    accountCreated,
                    new UnknownAccountEvent(accountId),
                    Account.class, accountId.toString());
            long lenientCreated = commit(
                    fluxzero, "unknown-lenient-create",
                    accountUnknown,
                    new CreateLenientAccount(lenientId, 2),
                    LenientAccount.class, lenientId.toString());
            commit(fluxzero, "unknown-lenient-event",
                   lenientCreated,
                   new UnknownLenientEvent(lenientId), LenientAccount.class, lenientId.toString());

            assertThrows(
                    EventSourcingException.class,
                    () -> fluxzero.modelRepository().load(accountId));
            assertEquals(
                    new LenientAccount(lenientId, 2),
                    fluxzero.modelRepository().load(lenientId).get());
        }
    }

    @Test
    void historicalDependenciesForOneApplyAreBatchLoaded() {
        AccountId accountId = new AccountId("batched");
        InventoryId inventoryId = new InventoryId("batched");
        ShipmentId shipmentId = new ShipmentId("batched");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient = spy(localClient.getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(client)) {
            long account = commit(
                    fluxzero, "batch-account", -1L,
                    new CreateAccount(accountId, 3),
                    Account.class, accountId.toString());
            long inventory = commit(
                    fluxzero, "batch-inventory", account,
                    new CreateInventory(inventoryId, 5),
                    Inventory.class, inventoryId.toString());
            commit(fluxzero, "batch-shipment", inventory,
                   new CreateShipment(shipmentId, inventoryId, accountId),
                   Shipment.class, shipmentId.toString());
            clearInvocations(eventStoreClient);

            assertEquals(
                    new Shipment(shipmentId, 8),
                    fluxzero.modelRepository().load(shipmentId).get());

            var captor = org.mockito.ArgumentCaptor.forClass(GetModelEvents.class);
            verify(eventStoreClient, times(2))
                    .getModelEvents(captor.capture());
            assertEquals(
                    2, captor.getAllValues().getLast()
                            .getRequests().size());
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
    void reconstructsAndMovesAnExplicitlyPlacedModelGraph() {
        GraphRootId firstRootId = new GraphRootId("first");
        GraphRootId secondRootId = new GraphRootId("second");
        GraphChildId childId = new GraphChildId("child");
        GraphGrandchildId grandchildId = new GraphGrandchildId("grandchild");
        UnplacedChildId unplacedId = new UnplacedChildId("unplaced");
        try (Fluxzero fluxzero = configuredFluxzero()) {
            fluxzero.commandGateway().send(
                    new CreateGraphRoot(firstRootId, "first")).join();
            fluxzero.commandGateway().send(
                    new CreateGraphRoot(secondRootId, "second")).join();
            fluxzero.commandGateway().send(
                    new CreateGraphChild(childId, firstRootId, "child")).join();
            fluxzero.commandGateway().send(
                    new CreateGraphGrandchild(
                            grandchildId, childId, "grandchild")).join();
            fluxzero.commandGateway().send(
                    new CreateUnplacedChild(unplacedId, firstRootId)).join();

            Graph<GraphRoot> first =
                    fluxzero.modelRepository().loadGraph(firstRootId);

            assertEquals(
                    new GraphRoot(firstRootId, "first"),
                    first.get());
            assertEquals(
                    List.of(new GraphChild(childId, firstRootId, "child")),
                    first.childModels("children", GraphChild.class));
            assertEquals(
                    List.of(new GraphGrandchild(
                            grandchildId, childId, "grandchild")),
                    first.children("children", GraphChild.class).getFirst()
                            .childModels("grandchildren", GraphGrandchild.class));
            assertEquals(3, first.descendants(Object.class).size());
            assertTrue(first.descendants(Object.class).stream()
                               .anyMatch(node -> node.id().equals(unplacedId.toString())));
            assertFalse(first.children("children", Object.class).stream()
                                .anyMatch(node -> node.id().equals(unplacedId.toString())));

            fluxzero.commandGateway().send(
                    new MoveGraphChild(childId, secondRootId)).join();

            Graph<GraphRoot> historical =
                    fluxzero.modelRepository().loadGraphAt(
                            firstRootId,
                            first.stateIndex());
            Graph<GraphRoot> oldRoot =
                    fluxzero.modelRepository().loadGraph(firstRootId);
            Graph<GraphRoot> newRoot =
                    fluxzero.modelRepository().loadGraph(secondRootId);
            assertEquals(
                    new GraphChild(
                            childId, firstRootId, "child"),
                    historical.children("children", GraphChild.class)
                            .getFirst().get());
            assertEquals(
                    new GraphGrandchild(
                            grandchildId, childId,
                            "grandchild"),
                    historical.children("children", GraphChild.class)
                            .getFirst()
                            .children("grandchildren", GraphGrandchild.class)
                            .getFirst().get());
            assertEquals(List.of(), oldRoot.children("children", GraphChild.class));
            assertEquals(
                    new GraphChild(childId, secondRootId, "child"),
                    newRoot.children("children", GraphChild.class).getFirst().get());
            assertEquals(
                    new GraphGrandchild(grandchildId, childId, "grandchild"),
                    newRoot.children("children", GraphChild.class).getFirst()
                            .children("grandchildren", GraphGrandchild.class).getFirst().get());
        }
    }

    @Test
    void lazyAncestorNavigationLoadsOnlyTheSelectedAncestorValue() {
        GraphRootId rootId = new GraphRootId("lazy-ancestor");
        GraphChildId childId = new GraphChildId("lazy-ancestor");
        GraphGrandchildId grandchildId =
                new GraphGrandchildId("lazy-ancestor");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient =
                spy(localClient.getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        try (Fluxzero fluxzero = withModelHandlers(
                     DefaultFluxzero.builder()
                             .disableKeepalive()
                             .disableShutdownHook()
                             .disableAutomaticModelCaching()
                             .build(client))) {
            fluxzero.commandGateway().send(
                    new CreateGraphRoot(rootId, "root")).join();
            fluxzero.commandGateway().send(
                    new CreateGraphChild(childId, rootId, "child")).join();
            fluxzero.commandGateway().send(
                    new CreateGraphGrandchild(
                            grandchildId, childId,
                            "grandchild")).join();
            fluxzero.commandGateway().send(
                    new RenameGraphRoot(rootId, "updated root")).join();

            Graph<GraphGrandchild> graph = fluxzero.apply(
                    ignored -> Fluxzero.loadGraph(grandchildId));
            clearInvocations(eventStoreClient);

            Graph<GraphRoot> root =
                    graph.ancestor(GraphRoot.class).orElseThrow();

            assertEquals(
                    new GraphRoot(rootId, "updated root"), root.get());
            var graphRequests = org.mockito.ArgumentCaptor.forClass(
                    GetModelGraph.class);
            verify(eventStoreClient, times(1)).getModelGraph(
                    graphRequests.capture());
            GetModelGraph ancestors = graphRequests.getAllValues().stream()
                    .filter(request -> request.getDirection() == GetModelGraph.TraversalDirection.ANCESTORS)
                    .findFirst().orElseThrow();
            assertEquals(
                    List.of(grandchildId.toString()),
                    ancestors.getModelIds());
            assertEquals(0,
                         ancestors.getMaxEventsPerModel());
            assertEquals(0L,
                         ancestors.getMaxBytes());
            assertEquals(-1,
                         ancestors.getMaxDepth());
            assertEquals(-1,
                         ancestors.getMaxModels());

            var eventRequests = org.mockito.ArgumentCaptor.forClass(GetModelEvents.class);
            verify(eventStoreClient, atLeastOnce()).getModelEvents(eventRequests.capture());
            assertEquals(Set.of(rootId.toString()), eventRequests.getAllValues().stream()
                    .flatMap(request -> request.getRequests().stream()).filter(request -> request.getMaxSize() != 0)
                    .map(ModelEventStreamRequest::getModelId).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void currentGraphReusesCachedModelsAtItsPinnedBoundary() {
        GraphRootId rootId =
                new GraphRootId("cached");
        GraphChildId childId =
                new GraphChildId("cached");
        LocalClient localClient =
                LocalClient.newInstance(null);
        EventStoreClient eventStoreClient =
                spy(localClient
                            .getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient)
                .when(client)
                .getEventStoreClient();
        try (Fluxzero fluxzero = withModelHandlers(
                     DefaultFluxzero.builder()
                             .disableKeepalive()
                             .disableShutdownHook()
                             .withModelCache(testCache())
                             .build(client))) {
            assertTrue(((DefaultModelRepository) fluxzero.modelRepository())
                               .cacheTrackingReadiness().join());
            fluxzero.commandGateway().send(
                    new CreateGraphRoot(
                            rootId, "root"))
                    .join();
            fluxzero.commandGateway().send(
                    new CreateGraphChild(
                            childId, rootId,
                            "child"))
                    .join();
            ((DefaultModelRepository)
                    fluxzero.modelRepository())
                    .invalidateModels(
                            List.of(
                                    rootId.toString(),
                                    childId.toString()));

            fluxzero.modelRepository()
                    .loadGraph(rootId);
            clearInvocations(
                    eventStoreClient);
            fluxzero.modelRepository()
                    .loadGraph(rootId);

            var captor =
                    org.mockito.ArgumentCaptor
                            .forClass(
                                    GetModelEvents.class);
            verify(eventStoreClient,
                   atLeastOnce())
                    .getModelEvents(
                            captor.capture());
            List<ModelEventStreamRequest> requests =
                    captor.getAllValues()
                            .stream()
                            .flatMap(request ->
                                             request.getRequests()
                                                     .stream())
                            .toList();
            assertFalse(requests.isEmpty());
            assertTrue(
                    requests.stream()
                            .allMatch(request ->
                                              request.getLastSequenceNumber()
                                              >= 0L), requests::toString);
        }
    }

    @Test
    void modelEventHandlerLoadsEveryModelAtItsMappedStateBoundary() {
        AccountId accountId = new AccountId("event-boundary");
        InventoryId inventoryId =
                new InventoryId("event-boundary");
        LocalClient localClient = LocalClient.newInstance(null);
        EventStoreClient eventStoreClient =
                spy(localClient.getEventStoreClient());
        LocalClient client = spy(localClient);
        doReturn(eventStoreClient).when(client).getEventStoreClient();
        try (Fluxzero fluxzero = withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .disableAutomaticModelCaching()
                .build(client))) {
            fluxzero.commandGateway().send(
                    new CreateInventory(inventoryId, 5)).join();
            fluxzero.commandGateway().send(
                    new CreateAccount(accountId, 10)).join();
            var handledEvent = eventStoreClient
                    .getEvents(accountId.toString())
                    .findFirst().orElseThrow();
            assertNotNull(handledEvent.getIndex());
            String handledCommitId = (String) handledEvent.getMetadata().get(
                    io.fluxzero.common.api.modeling.ModelEventMetadata.COMMIT_ID);
            int handledSubstep = Integer.parseInt(handledEvent.getMetadata().get(
                    io.fluxzero.common.api.modeling.ModelEventMetadata.SUBSTEP));

            fluxzero.commandGateway().send(
                    new ChangeInventory(inventoryId, 95)).join();
            fluxzero.commandGateway().send(
                    new ChangeAccount(accountId, 90)).join();
            long handledStateIndex =
                    eventStoreClient.getModelEvents(
                                    new GetModelEvents(
                                            List.of(),
                                            ModelReadBoundary.event(
                                                    handledEvent.getIndex()),
                                            0L))
                            .getStateIndex();
            clearInvocations(eventStoreClient);

            List<Object> handledView = fluxzero.serializer()
                    .deserializeMessage(handledEvent, EVENT)
                    .apply(message -> List.of(
                            fluxzero.modelRepository()
                                    .load(accountId).get(),
                            fluxzero.modelRepository()
                                    .load(inventoryId).get()));

            assertEquals(
                    List.of(
                            new Account(accountId, 10),
                            new Inventory(inventoryId, 5)),
                    handledView);
            var requests = org.mockito.ArgumentCaptor.forClass(
                    GetModelEvents.class);
            verify(eventStoreClient, times(2))
                    .getModelEvents(
                            requests.capture());
            assertEquals(
                    handledCommitId,
                    requests.getAllValues().getFirst()
                            .getBoundary().commitId());
            assertEquals(
                    handledSubstep,
                    requests.getAllValues().getFirst()
                            .getBoundary().substep());
            assertEquals(
                    handledStateIndex,
                    requests.getAllValues().getLast()
                            .getBoundary().stateIndex());
        }
    }

    private static Fluxzero configuredFluxzero() {
        return withModelHandlers(DefaultFluxzero.builder()
                .disableKeepalive()
                .disableShutdownHook()
                .build(LocalClient.newInstance(null)));
    }

    private static DefaultModelRepository freshRepository(
            Fluxzero fluxzero,
            JacksonSerializer serializer) {
        return new DefaultModelRepository(
                fluxzero.client(), fluxzero.documentStore(),
                serializer, new DefaultEntityHelper(List.of(), false),
                serializer, NoOpCache.INSTANCE, List.of());
    }

    private static void downgradeOnlyDocument(
            Fluxzero fluxzero,
            String collection,
            String documentId) {
        SerializedDocument document = fluxzero.client()
                .getSearchClient()
                .fetchModelDocument(
                        new GetDocument(documentId, collection))
                .getDocument();
        assertNotNull(document);
        downgradeDocument(fluxzero, document);
    }

    private static void downgradeDocument(
            Fluxzero fluxzero,
            SerializedDocument document) {
        Data<byte[]> data = document.getDocument();
        fluxzero.client().getSearchClient().index(
                List.of(document.withData(
                        () -> data.withRevision(0))),
                Guarantee.STORED, false).join();
    }

    private static Cache testCache() {
        return new AdaptiveObjectCache(
                100, MemoryPressureController.none());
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

    private static <T> void awaitModelValue(
            Fluxzero fluxzero,
            Id<T> id,
            T expected) {
        long deadline =
                System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS
                        .toNanos(5L);
        T actual;
        do {
            actual =
                    fluxzero.modelRepository()
                            .load(id).get();
            if (Objects.equals(
                    expected, actual)) {
                return;
            }
            Thread.onSpinWait();
        } while (System.nanoTime()
                 < deadline);
        assertEquals(expected, actual);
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

    private record DocumentRead(
            String id,
            String collection,
            Long timestamp,
            Long end,
            Metadata metadata) {
    }

    private static final class EnvelopeDocumentSerializer
            implements DocumentSerializer {
        private static final byte[] PREFIX =
                new byte[]{'F', 'Z', '2', ':'};

        private final DocumentSerializer delegate;
        private final List<DocumentRead> reads =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        private EnvelopeDocumentSerializer(
                DocumentSerializer delegate) {
            this.delegate = delegate;
        }

        @Override
        public SerializedDocument toDocument(
                Object value, String id, String collection,
                Instant timestamp, Instant end, Metadata metadata) {
            return transform(
                    delegate.toDocument(
                            value, id, collection,
                            timestamp, end, metadata),
                    bytes -> {
                        byte[] wrapped =
                                new byte[PREFIX.length + bytes.length];
                        System.arraycopy(
                                PREFIX, 0, wrapped, 0, PREFIX.length);
                        System.arraycopy(
                                bytes, 0, wrapped, PREFIX.length,
                                bytes.length);
                        return wrapped;
                    });
        }

        @Override
        public <T> T fromDocument(
                SerializedDocument document) {
            SerializedDocument unwrapped = unwrap(document);
            recordRead(document, unwrapped);
            return delegate.fromDocument(unwrapped);
        }

        @Override
        public <T> T fromDocument(
                SerializedDocument document, Class<T> type) {
            SerializedDocument unwrapped = unwrap(document);
            recordRead(document, unwrapped);
            return delegate.fromDocument(unwrapped, type);
        }

        private SerializedDocument unwrap(
                SerializedDocument document) {
            return transform(document, bytes -> {
                if (bytes.length < PREFIX.length
                    || !Arrays.equals(
                            PREFIX,
                            Arrays.copyOf(bytes, PREFIX.length))) {
                    throw new IllegalArgumentException(
                            "Missing document envelope");
                }
                return Arrays.copyOfRange(
                        bytes, PREFIX.length, bytes.length);
            });
        }

        private static SerializedDocument transform(
                SerializedDocument document,
                java.util.function.Function<byte[], byte[]> transform) {
            Data<byte[]> data = document.getDocument();
            return document.withData(
                    () -> new Data<>(
                            transform.apply(data.getValue()),
                            data.getType(), data.getRevision(),
                            data.getFormat()));
        }

        private void recordRead(
                SerializedDocument document,
                SerializedDocument unwrapped) {
            reads.add(new DocumentRead(
                    document.getId(), document.getCollection(),
                    document.getTimestamp(), document.getEnd(),
                    unwrapped.getMetadata()));
        }

        private List<DocumentRead> reads() {
            return List.copyOf(reads);
        }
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

    private record IncrementAccountRepeatedly(AccountId accountId, int count) {
        @InterceptApply
        List<ChangeAccount> expand() {
            return IntStream.range(0, count).mapToObj(i -> new ChangeAccount(accountId, 1)).toList();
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

    private record CreateCheckpointAccount(
            CheckpointAccountId accountId,
            int balance) {
        @Apply
        CheckpointAccount apply() {
            return new CheckpointAccount(accountId, balance);
        }
    }

    private record CreateCheckpointAccounts(
            List<CreateCheckpointAccount> accounts) {
        @InterceptApply
        List<CreateCheckpointAccount> expand() {
            return accounts;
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

    private record CreateAliasedAccount(
            AliasedAccountId accountId, int balance) {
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

    private record CreateAliasAccount(
            AliasAccountId accountId,
            String code,
            int balance) {
        @Apply
        AliasAccount apply() {
            return new AliasAccount(
                    accountId, code, balance);
        }
    }

    private record RenameAliasAccount(
            AliasAccountId accountId,
            String code) {
        @Apply
        AliasAccount apply(AliasAccount account) {
            return new AliasAccount(
                    accountId, code, account.balance());
        }
    }

    private record DeleteAccount(AccountId accountId) {
        @Apply
        Account apply(Account account) {
            return null;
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

    private record CreateHistoryAccount(
            HistoryAccountId accountId, int balance) {
        @Apply
        HistoryAccount apply() {
            return new HistoryAccount(accountId, balance);
        }
    }

    private record ChangeHistoryAccount(
            HistoryAccountId accountId) {
        @Apply
        HistoryAccount apply(HistoryAccount account) {
            return new HistoryAccount(
                    accountId, account.balance() + 1);
        }
    }

    private record ChangeHistoryAccountTwice(
            HistoryAccountId accountId) {
        @InterceptApply
        List<ChangeHistoryAccount> expand() {
            return List.of(
                    new ChangeHistoryAccount(accountId),
                    new ChangeHistoryAccount(accountId));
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

    private record ChangeInventory(InventoryId inventoryId, int delta) {
        @Apply
        Inventory apply(Inventory inventory) {
            return new Inventory(
                    inventoryId, (inventory == null ? 0 : inventory.available()) + delta);
        }
    }

    private record CreateInventory(InventoryId inventoryId, int available) {
        @Apply
        Inventory apply() {
            return new Inventory(inventoryId, available);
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

    private record CreateDocumentInventory(
            DocumentInventoryId inventoryId,
            int available) {
        @Apply
        DocumentInventory apply() {
            return new DocumentInventory(
                    inventoryId, available);
        }
    }

    private record ChangeDocumentInventory(
            DocumentInventoryId inventoryId,
            int delta) {
        @Apply
        DocumentInventory apply(
                DocumentInventory inventory) {
            return new DocumentInventory(
                    inventoryId,
                    inventory.available() + delta);
        }
    }

    private record ChangeDocumentInventoryWithoutHistory(
            DocumentInventoryId inventoryId,
            int delta) {
        @Apply(
                publicationStrategy =
                        EventPublicationStrategy.PUBLISH_ONLY)
        DocumentInventory apply(
                DocumentInventory inventory) {
            return new DocumentInventory(
                    inventoryId,
                    inventory.available() + delta);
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

    private record CreateDocumentOrder(
            DocumentOrderId orderId,
            DocumentInventoryId inventoryId) {
        @Apply
        DocumentOrder apply(
                DocumentInventory inventory) {
            return new DocumentOrder(
                    orderId,
                    inventory.available());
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

    private record CreateUpcastAccount(
            UpcastAccountId accountId,
            int balance) {
        @Apply
        UpcastAccount apply() {
            return new UpcastAccount(
                    accountId, balance);
        }
    }

    private record UpcastAccountChange(
            UpcastAccountId accountId,
            int delta) {
        @Apply
        UpcastAccount apply(
                UpcastAccount account) {
            return new UpcastAccount(
                    accountId,
                    account.balance() + delta);
        }
    }

    private static class AccountChangeUpcaster {
        @Upcast(
                type = "io.fluxzero.sdk.persisting.repository."
                       + "DefaultModelRepositoryTest$UpcastAccountChange",
                revision = 0)
        ObjectNode upcast(ObjectNode input) {
            return input.deepCopy().put(
                    "delta",
                    input.get("delta").asInt() * 10);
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

    private record OpenEvolvedLedger(
            EvolvedLedgerId id,
            int balance) {
        @Apply
        EvolvedLedger apply() {
            return new EvolvedLedger(id, balance);
        }
    }

    private record LegacySplitLedgerChange(
            EvolvedLedgerId id,
            int delta) {
    }

    private record LegacyDroppedLedgerChange(
            EvolvedLedgerId id,
            int delta) {
    }

    @Revision(1)
    private record CurrentLedgerChange(
            EvolvedLedgerId id,
            int delta) {
        @Apply
        EvolvedLedger apply(EvolvedLedger current) {
            return new EvolvedLedger(
                    id, current.balance() + delta);
        }
    }

    private static class LedgerEventUpcaster {
        @Upcast(
                type = "io.fluxzero.sdk.persisting.repository."
                       + "DefaultModelRepositoryTest$LegacySplitLedgerChange",
                revision = 0)
        Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            ObjectNode first = ((ObjectNode) input.getValue())
                    .deepCopy();
            ObjectNode second = first.deepCopy();
            return Stream.of(
                    new Data<>(
                            first,
                            CurrentLedgerChange.class.getName(),
                            1, input.getFormat()),
                    new Data<>(
                            second,
                            CurrentLedgerChange.class.getName(),
                            1, input.getFormat()));
        }

        @Upcast(
                type = "io.fluxzero.sdk.persisting.repository."
                       + "DefaultModelRepositoryTest$LegacyDroppedLedgerChange",
                revision = 0)
        void drop() {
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

    private record CreateEvolvedDocument(
            EvolvedDocumentId id,
            int balance) {
        @Apply
        EvolvedDocument apply() {
            return new EvolvedDocument(
                    id, balance, "legacy");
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

    private record CreateEvolvedSnapshot(
            EvolvedSnapshotId id,
            int balance) {
        @Apply
        EvolvedSnapshot apply() {
            return new EvolvedSnapshot(
                    id, balance, "legacy");
        }
    }

    private record ChangeEvolvedSnapshot(
            EvolvedSnapshotId id,
            int delta) {
        @Apply
        EvolvedSnapshot apply(EvolvedSnapshot current) {
            return new EvolvedSnapshot(
                    id, current.balance() + delta,
                    current.marker());
        }
    }

    private static class ModelStateUpcaster {
        @Upcast(
                type = "io.fluxzero.sdk.persisting.repository."
                       + "DefaultModelRepositoryTest$EvolvedDocument",
                revision = 0)
        ObjectNode document(ObjectNode input) {
            return evolve(input);
        }

        @Upcast(
                type = "io.fluxzero.sdk.persisting.repository."
                       + "DefaultModelRepositoryTest$EvolvedSnapshot",
                revision = 0)
        ObjectNode snapshot(ObjectNode input) {
            return evolve(input);
        }

        private static ObjectNode evolve(ObjectNode input) {
            return input.deepCopy()
                    .put("balance", input.get("balance").asInt() * 10)
                    .put("marker", "upcast");
        }
    }

    private record CreateOrder(OrderId orderId, InventoryId inventoryId) {
        @Apply
        Order apply(Inventory inventory) {
            return new Order(orderId, inventory.available());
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

    private record CreateSnapshotAccount(
            SnapshotAccountId accountId, int balance) {
        @Apply
        SnapshotAccount apply() {
            return new SnapshotAccount(accountId, balance);
        }
    }

    private record ChangeSnapshotAccount(
            SnapshotAccountId accountId, int delta) {
        @Apply
        SnapshotAccount apply(SnapshotAccount account) {
            return new SnapshotAccount(
                    accountId, account.balance() + delta);
        }
    }

    private record UnknownAccountEvent(AccountId accountId) {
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

    private record CreateLenientAccount(
            LenientAccountId accountId, int balance) {
        @Apply
        LenientAccount apply() {
            return new LenientAccount(accountId, balance);
        }
    }

    private record UnknownLenientEvent(LenientAccountId accountId) {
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

    private record CreateShipment(
            ShipmentId shipmentId,
            InventoryId inventoryId,
            AccountId accountId) {
        @Apply
        Shipment apply(Inventory inventory, Account account) {
            return new Shipment(
                    shipmentId, inventory.available() + account.balance());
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

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, graphProjection = @GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC,
                    collection = "repository-graphs"))
    private record AlternateProjectedRoot(
            @EntityId String id) {
    }

    private static class GraphRootId extends Id<GraphRoot> {
        private GraphRootId(String id) {
            super(id, "graph-root-");
        }
    }

    private record CreateGraphRoot(GraphRootId graphRootId, String name) {
        @Apply
        GraphRoot apply() {
            return new GraphRoot(graphRootId, name);
        }
    }

    private record RenameGraphRoot(GraphRootId graphRootId, String name) {
        @Apply
        GraphRoot apply(GraphRoot root) {
            return new GraphRoot(root.graphRootId(), name);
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

    private record CreateGraphChild(
            GraphChildId graphChildId, GraphRootId graphRootId, String name) {
        @Apply
        GraphChild apply() {
            return new GraphChild(graphChildId, graphRootId, name);
        }
    }

    private record MoveGraphChild(
            GraphChildId graphChildId, GraphRootId graphRootId) {
        @Apply
        GraphChild apply(GraphChild child) {
            return new GraphChild(graphChildId, graphRootId, child.name());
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

    private record CreateGraphGrandchild(
            GraphGrandchildId graphGrandchildId,
            GraphChildId graphChildId,
            String name) {
        @Apply
        GraphGrandchild apply() {
            return new GraphGrandchild(
                    graphGrandchildId, graphChildId, name);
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

    private record CreateUnplacedChild(
            UnplacedChildId unplacedChildId, GraphRootId graphRootId) {
        @Apply
        UnplacedChild apply() {
            return new UnplacedChild(unplacedChildId, graphRootId);
        }
    }
}
