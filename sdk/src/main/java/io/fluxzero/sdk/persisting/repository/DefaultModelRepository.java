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

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.internal.BinaryWire;
import io.fluxzero.common.api.modeling.AwaitModelGraphProjection;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsWithRelationships;
import io.fluxzero.common.api.modeling.CommitModelsWithAliasReads;
import io.fluxzero.common.api.modeling.CommitModelsWithDocumentProjections;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.DeleteModel;
import io.fluxzero.common.api.modeling.GetModelGraphProjectionStatus;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelDeletionPlan;
import io.fluxzero.common.api.modeling.ModelDeletionResult;
import io.fluxzero.common.api.modeling.ModelDocumentMutation;
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration;
import io.fluxzero.common.api.modeling.ModelGraphProjectionStatus;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelCommitTargetResult;
import io.fluxzero.common.api.modeling.ModelUpdate;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelRelationship;
import io.fluxzero.common.api.modeling.ModelSnapshotMutation;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.PlanModelDeletion;
import io.fluxzero.common.api.modeling.RegisterModelGraphProjection;
import io.fluxzero.common.api.search.AdoptModelMigration;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocumentResult;
import io.fluxzero.common.api.search.GetModelMigration;
import io.fluxzero.common.api.search.GetModelMigrationResult;
import io.fluxzero.common.api.search.GetModelMigrations;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.caching.NoOpCache;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityHelper;
import io.fluxzero.sdk.modeling.Change;
import io.fluxzero.sdk.modeling.DirectModelUpdate;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ModelState;
import io.fluxzero.sdk.modeling.ModelCommitConflictException;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.ImmutableModelRoot;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.Graphs;
import io.fluxzero.sdk.modeling.ModelBatchScope;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.MutationPlan;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.ModelCommitBatchingClient;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.ModelEventDispatchInterceptor;
import io.fluxzero.sdk.publishing.correlation.CorrelatingInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.routing.MessageRoutingInterceptor;
import io.fluxzero.sdk.tracking.Tracker;
import lombok.NonNull;

import io.fluxzero.sdk.scheduling.DeadlineMetadata;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.NOTIFICATION;
import static io.fluxzero.common.SearchUtils.parseTimeProperty;
import static io.fluxzero.common.api.search.ModelGraphComposition.UNBOUNDED;
import static io.fluxzero.common.api.tracking.SegmentRange.MAX_SEGMENT;

/**
 * Default repository for independently stored models.
 * <p>
 * Current document-based models use their synchronously maintained direct document. Event-sourced and historical
 * loads use the model-stream protocol and reconstruct every selected stream at one pinned {@code stateIndex}.
 * Standalone current alias reads may reuse an exact cached event-sourced revision after validating the original
 * lookup's head in storage. Alias hints do not replace storage validation or establish new cache-tracker coverage.
 */
public class DefaultModelRepository extends AbstractNamespaced<ModelRepository>
        implements ModelRepository, ModelAncestorResolver, ModelTypeResolver, ModelGraphResolver {
    private static final int COMMITTED_CACHE_UPDATE_BATCH_SIZE = 128;
    private static final java.util.concurrent.Executor MIGRATION_EXECUTOR =
            io.fluxzero.common.ObjectUtils.newWorkerExecutor("fluxzero-model-migration-");
    private static final CompletableFuture<Void> COMPLETED_VOID =
            CompletableFuture.completedFuture(null);
    private static final long INITIAL_MIGRATION_POLL_NANOS = Duration.ofMillis(10).toNanos();
    private static final long MAX_MIGRATION_POLL_NANOS = Duration.ofMillis(250).toNanos();

    private final Client client;
    private final String publicationNamespace;
    private final String modelNamePrefix;
    private final DocumentStore documentStore;
    private final Serializer serializer;
    private final EntityHelper entityHelper;
    private final MutationPlan.Compiler modelDefinitionCompiler;
    private final ModelReplayCursor replayCursor;
    private final ModelReplayCursor primaryReplayCursor;
    private final Cache cacheSource;
    // Opaque family token: shared namespace views, but no cached key retains the application or compiler.
    private final Object cacheOwner;
    private final AtomicReference<Fluxzero> owningApplication;
    private final ConcurrentHashMap<Class<?>, Optional<String>> sourceCollections = new ConcurrentHashMap<>();
    private final Cache modelCache;
    private final Serializer snapshotSerializer;
    private final ModelSnapshotStore snapshotStore;
    private final ModelCacheTracker modelCacheTracker;
    private final AtomicReference<MigrationReadBarrierConfiguration>
            migrationReadBarrierConfiguration;
    private final AtomicLong migratedThrough = new AtomicLong(-1L);
    private final ConcurrentHashMap<Class<?>, GraphProjectionRegistration>
            graphProjectionRegistrations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Class<?>> modelTypesByName;
    private volatile Supplier<List<Class<?>>> modelTypes = List::of;
    private boolean automaticModelRouting;
    private GraphProjectionCompletion reindexProjectionCompletion = GraphProjectionCompletion.ASYNC;
    private boolean documentFallback = true;
    private volatile io.fluxzero.sdk.tracking.handling.HandlerRegistry localEventHandlers =
            io.fluxzero.sdk.tracking.handling.HandlerRegistry.noOp();

    /** Configures the application default before this repository is used. Namespace views inherit it. */
    public void configureGraphStrict(boolean strict) { documentFallback = !strict; }
    /** Highest state index assigned to a commit of this instance. */
    private final AtomicLong latestLocalCommit = new AtomicLong(-1L);
    /**
     * Counts the mutations, commits, rejected commits and deletions of this instance; a Graph shared within a message
     * predates none of them.
     */
    private final AtomicLong localChanges = new AtomicLong();
    private static final int MAX_SHARED_CURRENT_GRAPHS = 64;
    /** Models that a commit showed to exist after they were assumed absent; these are read like any other. */
    private final Set<String> refutedAbsence = ConcurrentHashMap.newKeySet();
    private static final int REFUTED_ABSENCE_MAX_SIZE = 4096;

    /**
     * Configures the local handlers that receive the events a Model commit publishes, as local handlers receive the
     * events an aggregate publishes. Namespace views inherit it.
     */
    public void configureLocalEventHandlers(io.fluxzero.sdk.tracking.handling.HandlerRegistry localEventHandlers) {
        this.localEventHandlers = Objects.requireNonNull(localEventHandlers);
    }

    @Override
    public boolean documentFallbackEnabled() { return documentFallback; }

    @Override
    public Object historicalDocumentFallback(String modelId, Class<?> modelType, ModelReadBoundary boundary,
                                              RuntimeException failure) {
        if (!(failure instanceof ModelReplayCursor.GraphBoundaryMovedException moved)
            || !modelId.equals(moved.documentModelId) || !boundary.historical()
            || EntityMetadata.validate(modelType).rootConfiguration().orElseThrow().eventSourced()) {
            throw failure;
        }
        ModelReadBoundary selected = boundary.before()
                ? ModelReadBoundary.at(boundary.stateIndex() - 1) : boundary;
        ModelGraphResolver.Identity identity = graphIdentity(modelId, true, modelType, selected);
        if (!identity.present()) { return null; }
        // Exact persisted ID: an alias reassignment must never redirect a historical node's fallback.
        return resolveCurrentGraphIdentity(modelId, true, modelType, ModelBatchScope.Snapshot.EMPTY).entity().get().get();
    }

    private boolean protectedValueErasure, dropOnDeletion, explicitDropPolicy;
    private final AtomicBoolean warnedAboutRetainedValues = new AtomicBoolean();

    private boolean defaultDropOnDeletion() {
        // A version preference cannot upgrade a peer. Explicit choices remain binding across reconnects.
        if (!dropOnDeletion || explicitDropPolicy || client.getEventStoreClient().supportsProtectedValueErasure()) {
            return dropOnDeletion;
        }
        if (warnedAboutRetainedValues.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger(DefaultModelRepository.class).warn(
                    "Model deletion will retain protected values because the event store lacks erasure support. "
                    + "Pass dropProtectedData=true to require erasure.");
        }
        return false;
    }

    /** Configures erasure of newly managed protected values before this repository is used. */
    public void configureProtectedValueErasure(boolean enabled, boolean dropOnDeletion, boolean explicitDropPolicy) {
        this.explicitDropPolicy = explicitDropPolicy;
        this.dropOnDeletion = dropOnDeletion;
        protectedValueErasure = enabled;
    }

    /** Whether automatic Model commands use the managed protected value lifecycle. */
    public boolean managesProtectedValues() {
        return protectedValueErasure;
    }

    private UnaryOperator<DeserializingMessage> replayRestoration = UnaryOperator.identity();

    public DefaultModelRepository(
            Client client,
            DocumentStore documentStore,
            Serializer serializer,
            EntityHelper entityHelper,
            Serializer snapshotSerializer,
            Cache cache,
            List<ParameterResolver<? super DeserializingMessage>> parameterResolvers) {
        this(client, documentStore, serializer, entityHelper, snapshotSerializer, cache,
             parameterResolvers, ApplicationProperties.getProperty(
                        ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    public DefaultModelRepository(
            Client client,
            DocumentStore documentStore,
            Serializer serializer,
            EntityHelper entityHelper,
            Serializer snapshotSerializer,
            Cache cache,
            List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
            String modelNamePrefix) {
        this(client, documentStore, serializer, entityHelper, snapshotSerializer, cache, parameterResolvers,
             modelNamePrefix, ApplicationProperties.assertCurrent());
    }

    /** Creates a repository with the owning application's resolved interceptor validation default. */
    public DefaultModelRepository(Client client, DocumentStore documentStore, Serializer serializer,
                                  EntityHelper entityHelper, Serializer snapshotSerializer, Cache cache,
                                  List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                  String modelNamePrefix, boolean assertCurrentDefault) {
        this(client, documentStore, serializer, entityHelper, snapshotSerializer, cache, parameterResolvers,
             modelNamePrefix, assertCurrentDefault, false);
    }

    /** Creates a repository with the owning application's resolved Model defaults. */
    public DefaultModelRepository(Client client, DocumentStore documentStore, Serializer serializer,
                                  EntityHelper entityHelper, Serializer snapshotSerializer, Cache cache,
                                  List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                                  String modelNamePrefix, boolean assertCurrentDefault, boolean aliasTargets) {
        this(client, documentStore, serializer, entityHelper, snapshotSerializer, cache,
             new MutationPlan.Compiler(Objects.requireNonNull(
                     parameterResolvers, "parameterResolvers"), assertCurrentDefault, aliasTargets),
             new AtomicReference<>(), modelNamePrefix, new ConcurrentHashMap<>(), new Object(), new AtomicReference<>());
    }

    private DefaultModelRepository(
            Client client,
            DocumentStore documentStore,
            Serializer serializer,
            EntityHelper entityHelper,
            Serializer snapshotSerializer,
            Cache cache,
            MutationPlan.Compiler modelDefinitionCompiler,
            AtomicReference<MigrationReadBarrierConfiguration>
                    migrationReadBarrierConfiguration,
            String modelNamePrefix,
            ConcurrentHashMap<String, Class<?>> modelTypesByName, Object cacheOwner, AtomicReference<Fluxzero> owningApplication) {
        this.client = Objects.requireNonNull(client, "client");
        this.publicationNamespace = ClientUtils.isApplicationNamespace(client) ? null : client.namespace();
        this.modelNamePrefix = modelNamePrefix == null ? "" : modelNamePrefix;
        this.modelTypesByName = Objects.requireNonNull(modelTypesByName, "Model type catalog");
        this.documentStore = Objects.requireNonNull(documentStore, "documentStore");
        this.serializer = Objects.requireNonNull(serializer, "serializer");
        this.entityHelper = Objects.requireNonNull(entityHelper, "entityHelper");
        this.snapshotSerializer = snapshotSerializer;
        this.modelDefinitionCompiler = Objects.requireNonNull(
                modelDefinitionCompiler, "modelDefinitionCompiler");
        this.migrationReadBarrierConfiguration = Objects.requireNonNull(
                migrationReadBarrierConfiguration, "migrationReadBarrierConfiguration");
        this.cacheSource = Objects.requireNonNull(cache, "cache");
        this.cacheOwner = Objects.requireNonNull(cacheOwner, "cacheOwner");
        this.owningApplication = Objects.requireNonNull(owningApplication, "owningApplication");
        this.modelCache = cache == NoOpCache.INSTANCE
                ? cache : ModelCache.shared(cache, cacheOwner, client.namespace());
        this.snapshotStore = snapshotSerializer == null
                ? null : new ModelSnapshotStore(documentStore, snapshotSerializer);
        EventStoreClient eventStoreClient = Objects.requireNonNull(
                client.getEventStoreClient(), "eventStoreClient");
        this.replayCursor = new ModelReplayCursor(
                eventStoreClient, serializer, entityHelper,
                modelDefinitionCompiler, modelCache, snapshotStore,
                this::loadDocumentProjection, this,
                this::awaitPublishedEventMigration, this);
        this.primaryReplayCursor = modelDefinitionCompiler.aliasTargets() ? replayCursor.primaryOnly() : replayCursor;
        this.modelCacheTracker = cache == NoOpCache.INSTANCE
                ? null
                : new ModelCacheTracker(
                        eventStoreClient,
                        (ModelCache) modelCache,
                        this::refreshCurrentModels, owningApplication::get);
        if (modelCacheTracker != null) {
            client.beforeShutdown(() -> {
                replayCursor.clearAliasCandidates();
                modelCacheTracker.close();
                ((ModelCache) modelCache).releaseShared();
            });
        }
    }

    @Override
    protected ModelRepository createForNamespace(String namespace) {
        Client namespacedClient = client.forNamespace(namespace);
        DocumentStore namespacedDocumentStore = documentStore.forNamespace(namespace);
        if (namespacedClient == client && namespacedDocumentStore == documentStore) {
            return this;
        }
        DefaultModelRepository result = new DefaultModelRepository(
                namespacedClient, namespacedDocumentStore, serializer, entityHelper,
                snapshotSerializer, cacheSource, modelDefinitionCompiler,
                migrationReadBarrierConfiguration, modelNamePrefix, modelTypesByName, cacheOwner, owningApplication);
        result.configureModelTypes(modelTypes);
        result.configureAutomaticModelRouting(automaticModelRouting);
        result.configureGraphProjectionCompletion(reindexProjectionCompletion);
        result.configureGraphStrict(!documentFallback);
        result.configureProtectedValueErasure(protectedValueErasure, dropOnDeletion, explicitDropPolicy);
        result.configureReplayRestoration(replayRestoration);
        result.configureLocalEventHandlers(localEventHandlers);
        return result;
    }

    /** Whether two repository views address the same application-owned Model state and exact namespace. */
    public boolean sharesReadContext(ModelRepository other) {
        return this == other || other instanceof DefaultModelRepository that
                && cacheOwner == that.cacheOwner && Objects.equals(client.namespace(), that.client.namespace());
    }

    /**
     * Binds background cache replay to this repository's owning application, including namespace views. Builders
     * configure this before exposing the repository. Standalone repositories do not infer ownership from callers.
     */
    public void configureOwningApplication(Fluxzero application) {
        Objects.requireNonNull(application, "application");
        if (!owningApplication.compareAndSet(null, application) && owningApplication.get() != application) {
            throw new IllegalStateException("Model repository already belongs to another application");
        }
    }

    private Optional<String> sourceCollection(EntityMetadata metadata) {
        Fluxzero application = owningApplication == null ? null : owningApplication.get();
        return application == null ? metadata.modelSourceDocumentCollection(modelNamePrefix)
                : sourceCollections.computeIfAbsent(metadata.type(), ignored -> application.apply(
                        owner -> metadata.modelSourceDocumentCollection(modelNamePrefix)));
    }

    /** Resolves the canonical Model source using this repository's application properties. */
    public Optional<String> modelSourceCollection(Class<?> type) {
        return sourceCollection(EntityMetadata.validate(type));
    }

    /** Resolves search composition with this repository's model catalog and application properties. */
    public Optional<ModelGraphProjectionConfiguration> graphSearchDefinition(Class<?> type) {
        Fluxzero application = owningApplication.get();
        Supplier<Optional<ModelGraphProjectionConfiguration>> resolve = () -> EntityMetadata.validate(type)
                .graphSearchConfiguration(modelTypes.get(), modelNamePrefix);
        return application == null ? resolve.get() : application.apply(owner -> resolve.get());
    }

    /** Configures application-owned event payload restoration before this repository is made available to callers. */
    public void configureReplayRestoration(UnaryOperator<DeserializingMessage> restoration) {
        this.replayRestoration = Objects.requireNonNull(restoration);
        replayCursor.configureReplayRestoration(restoration);
        if (primaryReplayCursor != replayCursor) { primaryReplayCursor.configureReplayRestoration(restoration); }
    }

    /** Returns the model-definition compiler shared by live commits and stored-event replay. */
    public MutationPlan.Compiler modelDefinitionCompiler() {
        return modelDefinitionCompiler;
    }

    @Override
    public ModelRepository followPublishedEventMigration(
            @NonNull String migrationName,
            @NonNull Duration maxWait) {
        MigrationReadBarrierConfiguration requested =
                new MigrationReadBarrierConfiguration(migrationName, maxWait);
        MigrationReadBarrierConfiguration configured =
                migrationReadBarrierConfiguration.updateAndGet(
                        current -> current == null ? requested : current);
        if (!configured.equals(requested)) {
            throw new IllegalStateException(
                    "Model repository already follows published-event migration "
                    + configured.migrationName());
        }
        return this;
    }

    boolean awaitPublishedEventMigration(long eventIndex) {
        MigrationReadBarrierConfiguration configuration =
                migrationReadBarrierConfiguration.get();
        if (configuration == null) {
            return false;
        }
        if (eventIndex < 0L) {
            throw new IllegalArgumentException(
                    "Legacy event index must not be negative");
        }
        if (migratedThrough.get() >= eventIndex) {
            return true;
        }
        long started = System.nanoTime();
        long timeoutNanos = configuration.maxWait().toNanos();
        long pollNanos = INITIAL_MIGRATION_POLL_NANOS;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw interruptedMigrationWait(configuration, eventIndex);
            }
            Position position = client.getTrackingClient(EVENT)
                    .getPosition(configuration.migrationName());
            Long observed = position == null
                    ? null
                    : position.lowestIndexForSegment(
                            new int[]{0, MAX_SEGMENT}).orElse(null);
            if (observed != null) {
                migratedThrough.accumulateAndGet(observed, Math::max);
            }
            long current = migratedThrough.get();
            if (current >= eventIndex) {
                return true;
            }
            long elapsed = System.nanoTime() - started;
            if (elapsed >= timeoutNanos) {
                throw new EventSourcingException(
                        "Published-event Model migration %s reached event %s while legacy event %d requires an exact Model state"
                                .formatted(
                                        configuration.migrationName(),
                                        current < 0L ? "no durable position" : Long.toString(current),
                                        eventIndex));
            }
            LockSupport.parkNanos(Math.min(pollNanos, timeoutNanos - elapsed));
            pollNanos = Math.min(MAX_MIGRATION_POLL_NANOS, pollNanos * 2L);
        }
    }

    private static EventSourcingException interruptedMigrationWait(
            MigrationReadBarrierConfiguration configuration,
            long eventIndex) {
        Thread.currentThread().interrupt();
        return new EventSourcingException(
                "Interrupted while waiting for published-event Model migration %s to process legacy event %d"
                        .formatted(configuration.migrationName(), eventIndex));
    }

    private record MigrationReadBarrierConfiguration(
            String migrationName,
            Duration maxWait) {
        private MigrationReadBarrierConfiguration {
            if (migrationName == null || migrationName.isBlank()) {
                throw new IllegalArgumentException(
                        "Migration name must not be blank");
            }
            Objects.requireNonNull(maxWait, "maxWait");
            if (maxWait.isZero() || maxWait.isNegative()) {
                throw new IllegalArgumentException(
                        "Migration read maxWait must be positive");
            }
            try {
                maxWait.toNanos();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException(
                        "Migration read maxWait is too large", e);
            }
        }
    }

    @Override
    public ModelDeletionPlan planDeletion(
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        return planDeletion(modelId, cascade, defaultDropOnDeletion());
    }

    @Override
    public ModelDeletionPlan planDeletion(@NonNull Object modelId, @NonNull ModelDeletionCascade cascade,
                                          boolean dropProtectedData) {
        var events = client.getEventStoreClient();
        if (dropProtectedData && !events.supportsProtectedValueErasure()) {
            throw new UnsupportedOperationException("The event store does not support protected value erasure");
        }
        return events.planModelDeletion(new PlanModelDeletion(exactModelId(modelId), cascade, dropProtectedData));
    }

    @Override
    public CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        return deleteModel(
                UUID.randomUUID().toString(),
                modelId, cascade);
    }

    @Override
    public CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId,
            @NonNull Object modelId,
            @NonNull ModelDeletionCascade cascade) {
        return deleteModel(deletionId, modelId, cascade, defaultDropOnDeletion());
    }

    @Override
    public CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId, @NonNull Object modelId, @NonNull ModelDeletionCascade cascade,
            boolean dropProtectedData) {
        if (cascade != ModelDeletionCascade.NONE) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException(
                            "DESCENDANTS hard deletion requires a confirmed plan from planDeletion"));
        }
        String exactId = exactModelId(modelId);
        return executeDeletion(
                DeleteModel.builder()
                        .dropProtectedData(dropProtectedData)
                        .deletionId(
                                deletionId)
                        .modelId(exactId)
                        .cascade(cascade)
                        .maxDepth(0)
                        .maxModels(1)
                        .build());
    }

    @Override
    public CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull ModelDeletionPlan plan) {
        return deleteModel(
                UUID.randomUUID().toString(),
                plan);
    }

    @Override
    public CompletableFuture<ModelDeletionResult> deleteModel(
            @NonNull String deletionId,
            @NonNull ModelDeletionPlan plan) {
        return executeDeletion(
                DeleteModel.builder()
                        .dropProtectedData(plan.isDropProtectedData())
                        .deletionId(deletionId)
                        .modelId(plan.getModelId())
                        .cascade(plan.getCascade())
                        .planFingerprint(
                                plan.getCascade()
                                == ModelDeletionCascade.DESCENDANTS
                                        ? plan.getFingerprint()
                                        : null)
                        .maxDepth(
                                plan.getMaxDepth())
                        .maxModels(
                                plan.getMaxModels())
                        .build());
    }

    private CompletableFuture<ModelDeletionResult>
            executeDeletion(
                    DeleteModel request) {
        var events = client.getEventStoreClient();
        if (request.isDropProtectedData() && !events.supportsProtectedValueErasure()) {
            return CompletableFuture.failedFuture(
                    new UnsupportedOperationException("The event store does not support protected value erasure"));
        }
        return events.deleteModel(request)
                .thenApply(result -> {
                    localChanges.incrementAndGet();
                    if (result.getCascade()
                        == ModelDeletionCascade.DESCENDANTS) {
                        if (modelCacheTracker != null) {
                            modelCacheTracker.forgetAll();
                        }
                        modelCache.clear();
                    } else {
                        if (modelCacheTracker != null) {
                            modelCacheTracker.forget(
                                    request.getModelId());
                        }
                        modelCache.remove(request.getModelId());
                    }
                    return result;
                });
    }

    private static String exactModelId(Object modelId) {
        Objects.requireNonNull(modelId, "Model ID must not be null");
        return modelId instanceof Id<?> id
                ? EntityMetadata.of(id.getType()).repositoryId(id)
                : modelId.toString();
    }

    private CompletableFuture<Void> adoptPersistedModelMigration(
            String persistedId,
            Class<?> modelType,
            EntityMetadata metadata) {
        String collection = sourceCollection(metadata)
                .orElseThrow(() -> new IllegalArgumentException(
                        modelType.getName() + " has no current document to adopt"));
        GetModelMigrationResult migration = client.getSearchClient()
                .getModelMigration(new GetModelMigration(
                        persistedId, collection));
        ModelHeadState migratedHead = migration.getMigratedHead();
        if (migratedHead == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException(
                            "No staged Model migration exists for " + persistedId));
        }
        if (!modelName(modelType).equals(migratedHead.getModelType())) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException(
                            "Staged Model type %s does not match requested type %s for %s"
                                    .formatted(
                                            migratedHead.getModelType(),
                                            modelName(modelType), persistedId)));
        }
        SerializedDocument production = migration.getProductionDocument();
        SerializedDocument staged = migration.getMigratedDocument();
        if (production != null
            && (staged == null
                || !sameCurrentValue(
                        production, staged, modelType))) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException(
                            "Migrated Model value differs from the production document for "
                            + persistedId));
        }
        return client.getSearchClient().adoptModelMigration(
                new AdoptModelMigration(persistedId, collection, migration.getProductionDocumentIndex(),
                                        migratedHead.getStateIndex(), STORED));
    }

    @Override
    public CompletableFuture<Integer> adoptModelMigrations() {
        return adoptModelMigrationBatch(0)
                .thenCompose(adopted -> rebuildApplicationGraphProjections()
                        .thenApply(ignored -> adopted));
    }

    private CompletableFuture<Integer> adoptModelMigrationBatch(
            int adopted) {
        List<ModelHeadState> migrations = client.getSearchClient()
                .getModelMigrations(new GetModelMigrations(1_000))
                .getMigrations();
        if (migrations.isEmpty()) {
            return CompletableFuture.completedFuture(adopted);
        }
        CompletableFuture<Void> batch = CompletableFuture.completedFuture(null);
        for (ModelHeadState migration : migrations) {
            Class<?> modelType = migrationType(migration);
            EntityMetadata metadata = EntityMetadata.validate(modelType);
            metadata.rootConfiguration()
                    .filter(root -> root.kind() == EntityMetadata.RootKind.MODEL)
                    .orElseThrow(() -> new IllegalStateException(
                            migration.getModelType() + " is not a Model root"));
            batch = batch.thenCompose(ignored -> adoptPersistedModelMigration(
                    migration.getModelId(), modelType, metadata));
        }
        // Trampoline between batches so a large, immediately completed in-memory migration
        // cannot grow the caller stack once per thousand adopted Models.
        return batch.thenComposeAsync(ignored ->
                adoptModelMigrationBatch(adopted + migrations.size()), MIGRATION_EXECUTOR);
    }

    private CompletableFuture<Void> rebuildApplicationGraphProjections() {
        return CompletableFuture.allOf(
                modelTypes.get().stream()
                        .flatMap(type -> EntityMetadata.graphProjectionRoots(type, modelTypes.get()).stream())
                        .map(EntityMetadata.GraphProjectionRoot::modelType)
                        .distinct()
                        .sorted(Comparator.comparing(Class::getName))
                        .map(type -> registerGraphProjection(type, true))
                        .toArray(CompletableFuture[]::new));
    }

    private Class<?> migrationType(
            ModelHeadState migration) {
        return modelTypes.get().stream()
                .filter(type -> modelName(type).equals(
                        migration.getModelType()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Staged Model type %s for %s is not registered in this application"
                                .formatted(
                                        migration.getModelType(),
                                        migration.getModelId())));
    }

    private boolean sameCurrentValue(
            SerializedDocument left,
            SerializedDocument right,
            Class<?> modelType) {
        DocumentSerializer documentSerializer = documentStore.getSerializer();
        SerializedDocument normalizedLeft = documentSerializer.toDocument(
                documentSerializer.fromDocument(left, modelType),
                "$migration", "$migration", null, null, Metadata.empty());
        SerializedDocument normalizedRight = documentSerializer.toDocument(
                documentSerializer.fromDocument(right, modelType),
                "$migration", "$migration", null, null, Metadata.empty());
        return normalizedLeft.getDocument().equals(
                        normalizedRight.getDocument())
               && Objects.equals(
                       normalizedLeft.getSummary(),
                       normalizedRight.getSummary())
               && Objects.equals(
                       normalizedLeft.getFacets(),
                       normalizedRight.getFacets())
               && Objects.equals(
                       normalizedLeft.getIndexes(),
                       normalizedRight.getIndexes());
    }

    @Override
    public CompletableFuture<ModelGraphProjectionStatus>
            registerGraphProjection(
                    @NonNull Class<?> modelType,
                    boolean rebuild) {
        ModelGraphProjectionConfiguration configuration =
                graphProjectionDefinition(modelType);
        return graphProjectionRegistrations.compute(
                modelType,
                (ignored, current) -> rebuild
                        || current == null
                        || current.future().isCompletedExceptionally()
                        || !current.configuration().equals(configuration)
                        ? new GraphProjectionRegistration(
                                configuration,
                                current == null
                                        ? requestGraphProjectionRegistration(
                                                configuration, rebuild)
                                        : current.future()
                                                .handle((status, failure) -> null)
                                                .thenCompose(ignoredStatus ->
                                                        requestGraphProjectionRegistration(
                                                                configuration, rebuild)))
                        : current).future();
    }

    /** Configures the application-bound model catalog used to version materialized Graph schemas. */
    public void configureModelTypes(
            Supplier<List<Class<?>>> modelTypes) {
        this.modelTypes = Objects.requireNonNull(
                modelTypes, "Model types");
        List<Class<?>> knownTypes = modelTypes.get();
        knownTypes.forEach(this::modelName);
        knownTypes.stream().map(EntityMetadata::validate).filter(EntityMetadata::isSearchable)
                .forEach(metadata -> metadata.validateSearchScope(knownTypes));
    }

    /** Configures the single-Model event-routing fallback before this repository starts handling commits. */
    public void configureAutomaticModelRouting(boolean enabled) {
        automaticModelRouting = enabled;
    }

    /** Configures the application default for explicit reindex completion before the repository is used. */
    public void configureGraphProjectionCompletion(GraphProjectionCompletion completion) {
        reindexProjectionCompletion = Objects.requireNonNull(completion).orElse(GraphProjectionCompletion.ASYNC);
    }

    @Override
    public ModelDiagnostics diagnostics() {
        return new ModelDiagnostics(client.getEventStoreClient(), this, serializer);
    }

    @Override
    public String modelName(Class<?> modelType) {
        String name = io.fluxzero.sdk.modeling.ModelNames.name(modelType, modelNamePrefix);
        Class<?> existing = modelTypesByName.putIfAbsent(name, modelType);
        if (existing != null && !existing.equals(modelType)) {
            throw new IllegalStateException(
                    "Logical Model name '%s' is used by both %s and %s"
                            .formatted(name, existing.getName(), modelType.getName()));
        }
        return name;
    }

    @Override
    public Class<?> modelType(String modelName, String modelId) {
        return knownModelType(modelName, modelId).orElseThrow(() -> new IllegalStateException(
                "Stored Model type '%s' for %s is not registered in this application"
                        .formatted(modelName, modelId)));
    }

    @Override
    public Optional<Class<?>> knownModelType(String modelName, String modelId) {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalStateException("Model '%s' has no stored type metadata".formatted(modelId));
        }
        modelTypes.get().forEach(this::modelName);
        return Optional.ofNullable(modelTypesByName.get(modelName));
    }

    /** Returns the application-resolved durable definition owned by this repository. */
    public ModelGraphProjectionConfiguration graphProjectionDefinition(
            @NonNull Class<?> modelType) {
        modelName(modelType);
        modelTypes.get().forEach(this::modelName);
        return graphSearchDefinition(modelType)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                modelType.getName()
                                + " does not enable a graph projection"));
    }

    /** Completes when every affected durable graph projection has processed the supplied commit range. */
    public CompletableFuture<Void> awaitGraphProjections(
            @NonNull Map<Class<?>, Set<String>> projections,
            long firstStateIndex,
            long stateIndex) {
        Map<String, Set<String>> collections = new LinkedHashMap<>();
        projections.forEach((modelType, modelIds) ->
                collections.computeIfAbsent(
                                graphProjectionDefinition(modelType).getCollection(),
                                ignored -> new LinkedHashSet<>())
                        .addAll(modelIds));
        return CompletableFuture.allOf(
                collections.entrySet().stream()
                        .map(entry -> client.getEventStoreClient()
                                .awaitModelGraphProjection(
                                        new AwaitModelGraphProjection(
                                                entry.getKey(), stateIndex,
                                                firstStateIndex, entry.getValue())))
                        .toArray(CompletableFuture[]::new));
    }

    private CompletableFuture<ModelGraphProjectionStatus>
            requestGraphProjectionRegistration(
                    ModelGraphProjectionConfiguration configuration,
                    boolean rebuild) {
        return client.getEventStoreClient()
                .registerModelGraphProjection(
                        new RegisterModelGraphProjection(
                                configuration, rebuild));
    }

    @Override
    public ModelGraphProjectionStatus
            graphProjectionStatus(
                    @NonNull Class<?> modelType) {
        String collection = graphProjectionDefinition(
                modelType).getCollection();
        return client.getEventStoreClient()
                .getModelGraphProjectionStatus(
                        new GetModelGraphProjectionStatus(
                                collection));
    }

    private record GraphProjectionRegistration(
            ModelGraphProjectionConfiguration configuration,
            CompletableFuture<ModelGraphProjectionStatus> future) {
    }

    @Override
    public <T> Entity<T> load(@NonNull Object modelId, @NonNull Class<T> modelType) {
        return loadWithFallback(modelId, modelType, false);
    }

    @Override
    public <T> Entity<T> loadCurrent(@NonNull Object modelId, @NonNull Class<T> modelType) {
        return loadWithFallback(modelId, modelType, true);
    }

    private <T> Entity<T> loadWithFallback(Object modelId, Class<T> modelType, boolean current) {
        EntityMetadata metadata = EntityMetadata.of(modelType);
        String requested = modelId.toString();
        String primary = metadata.entityId().isEmpty() ? requested : metadata.repositoryId(modelId);
        if (primary.equals(requested) || !metadata.hasAliases()) {
            return current ? loadCurrent(primary, modelType) : load(primary, modelType);
        }
        if (!current) {
            Entity<T> scoped = Graphs.loadModelInScope(modelId, modelType, this, ModelIdResolution.FUNCTIONAL);
            if (scoped != null) { return scoped; }
        }
        PinnedBoundary handler = current ? null : handlerBoundary();
        ModelReadBoundary boundary = boundary(handler);
        var probe = new ModelReplayCursor.HeadProbe(requested);
        CommitAttempt context = loadDurableContext(primary, modelType, boundary, handler, probe);
        Entity<T> result = ModelBatchScope.overlayCurrent(messageBatchNamespace(), primary, modelType,
                cast(context.entity(context.targets().getFirst().modelId())), modelDefinitionCompiler);
        if (result.isPresent()) {
            return result;
        }
        ModelGraphResolver.Identity fallback = replayCursor.graphFallbackIdentity(
                requested, modelType, boundary.resolved(context.readStateIndex()), boundary.historical(), modelCacheTracker, probe);
        if (fallback == null) {
            return result;
        }
        pin(handler, fallback.boundary().stateIndex());
        // Ordinary current Model reads retain document authority. A pinned Graph boundary would instead
        // turn this into historical replay and reject document-only state without a Model head.
        Entity<T> durable = metadata.rootConfiguration().orElseThrow().eventSourced()
                ? cast(fallback.entity().get()) : loadDurable(requested, modelType, boundary, handler);
        Entity<T> alias = ModelBatchScope.overlayCurrent(messageBatchNamespace(), requested, modelType,
                durable, modelDefinitionCompiler);
        return alias.isPresent() ? alias : result;
    }

    @Override
    public <T> Entity<T> load(@NonNull String modelId, @NonNull Class<T> modelType) {
        Entity<T> scoped = Graphs.loadModelInScope(modelId, modelType, this, ModelIdResolution.LITERAL);
        if (scoped != null) { return scoped; }
        return ModelBatchScope.overlayCurrent(
                messageBatchNamespace(), modelId, modelType,
                loadDurable(modelId, modelType), modelDefinitionCompiler);
    }

    @Override
    public <T> Entity<T> loadCurrent(@NonNull String modelId, @NonNull Class<T> modelType) {
        return ModelBatchScope.overlayCurrent(
                messageBatchNamespace(), modelId, modelType,
                loadDurable(modelId, modelType, ModelReadBoundary.current(), null), modelDefinitionCompiler);
    }

    private <T> Entity<T> loadDurable(
            String modelId,
            Class<T> modelType) {
        PinnedBoundary handlerBoundary =
                handlerBoundary();
        return loadDurable(
                modelId, modelType,
                boundary(handlerBoundary), handlerBoundary);
    }

    private <T> Entity<T> loadDurable(
            String modelId,
            Class<T> modelType,
            ModelReadBoundary boundary,
            PinnedBoundary handlerBoundary) {
        if (Object.class.equals(modelType)) {
            Class<?> resolvedType = resolveStoredType(
                    modelId, boundary, handlerBoundary);
            if (resolvedType == null) {
                return cast(emptyUntyped(modelId));
            }
            return cast(loadDurable(
                    modelId, resolvedType,
                    boundary, handlerBoundary));
        }
        CommitAttempt context = loadDurableContext(modelId, modelType, boundary, handlerBoundary);
        return cast(context.entity(context.targets().getFirst().modelId()));
    }

    private CommitAttempt loadDurableContext(String modelId, Class<?> modelType, ModelReadBoundary boundary,
                                             PinnedBoundary handlerBoundary) {
        return loadDurableContext(modelId, modelType, boundary, handlerBoundary, null);
    }

    private CommitAttempt loadDurableContext(String modelId, Class<?> modelType, ModelReadBoundary boundary,
                                             PinnedBoundary handlerBoundary, ModelReplayCursor.HeadProbe probe) {
        modelName(modelType);
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        metadata.rootConfiguration()
                .filter(root -> root.kind() == EntityMetadata.RootKind.MODEL)
                .orElseThrow(() -> new IllegalArgumentException(
                modelType.getName() + " is not annotated with @Model"));
        MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                modelId, modelType, MutationPlan.Access.READ_ONLY,
                List.of(metadata.entityId().orElseThrow().name()));
        var resolution = new MutationPlan.Resolution(List.of(target), List.of());
        if (handlerBoundary == null && !boundary.historical() && probe == null
            && reusesReadFacts(metadata)) {
            return loadFactContext(resolution);
        }
        CommitAttempt context = coveredReplayContext(resolution, boundary, handlerBoundary);
        if (context == null) {
            context = replayCursor.contextWithHeadProbe(resolution, boundary, modelCacheTracker,
                                                       handlerBoundary != null, probe);
        }
        pin(handlerBoundary, context.readStateIndex());
        if (handlerBoundary == null && !boundary.historical()) { retainHandlerReads(context, metadata); }
        return context;
    }

    @Override
    public <T> List<Entity<T>> loadAll(
            @NonNull List<?> modelIds,
            @NonNull Class<T> modelType) {
        return loadAllWithAffixes(modelIds, modelType, true);
    }

    @Override
    public <T> List<Entity<T>> loadAll(@NonNull List<?> modelIds, @NonNull Class<T> modelType, boolean applyAffixes) {
        return applyAffixes ? loadAll(modelIds, modelType) : loadAllWithAffixes(modelIds, modelType, false);
    }

    private <T> List<Entity<T>> loadAllWithAffixes(List<?> modelIds, Class<T> modelType, boolean applyAffixes) {
        if (modelIds.isEmpty()) {
            return List.of();
        }
        modelName(modelType);
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        String idProperty = metadata.entityId().orElseThrow().name();
        LinkedHashSet<String> uniqueIds = new LinkedHashSet<>();
        List<String> ids = modelIds.stream()
                .map(modelId -> Objects.requireNonNull(
                        modelId, "Model ID must not be null"))
                .map(id -> applyAffixes ? metadata.repositoryId(id) : id.toString())
                .peek(modelId -> {
                    if (!uniqueIds.add(modelId)) {
                        throw new IllegalArgumentException(
                                "Duplicate model ID " + modelId);
                    }
                })
                .toList();
        List<Entity<T>> scoped = Graphs.loadModelsInScope(ids, modelType, this);
        if (scoped != null) { return scoped; }
        List<MutationPlan.ResolvedModel> targets = ids.stream()
                .map(modelId -> new MutationPlan.ResolvedModel(
                        modelId,
                        modelType,
                        MutationPlan.Access.READ_ONLY,
                        List.of(idProperty)))
                .toList();
        boolean current = handlerBoundary() == null;
        CommitAttempt context = current && reusesReadFacts(metadata)
                ? loadFactContext(new MutationPlan.Resolution(targets, List.of()))
                : loadContext(new MutationPlan.Resolution(targets, List.of()));
        if (current) { retainHandlerReads(context, metadata); }
        return context.modelIds().stream()
                .map(context::entity)
                .map(DefaultModelRepository::<T>cast)
                .toList();
    }

    @Override
    public <T> Graph<T> loadGraph(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            @NonNull Graph.Options options) {
        EntityMetadata.validate(rootType);
        CommitAttempt replay = CommitAttempt.currentReplayContext(this);
        PinnedBoundary handlerBoundary = replay == null ? handlerBoundary() : null;
        return reconstructGraph(
                rootId, rootType, options, boundary(handlerBoundary),
                handlerBoundary, true, replay);
    }

    @Override
    public boolean allowsAliasFallback(String requestedId, Class<?> modelType, ModelReadBoundary boundary) {
        return replayCursor.graphFallbackIdentity(requestedId, modelType, boundary, boundary.historical(),
                                                  modelCacheTracker) != null;
    }

    @Override
    public ModelBatchScope.Snapshot graphStagedValues(ModelReadBoundary boundary) {
        return boundary.includeMessageBatch()
                ? ModelBatchScope.snapshot(messageBatchNamespace(), modelDefinitionCompiler) : ModelBatchScope.Snapshot.EMPTY;
    }

    @Override
    public Graph<?> loadGraphProjection(String rootId, Class<?> rootType, ModelReadBoundary boundary, boolean historical) {
        return loadGraphProjection(rootId, rootType, boundary, historical, null);
    }

    @Override
    public Graph<?> loadGraphProjection(String rootId, Class<?> rootType, ModelReadBoundary boundary,
                                        boolean historical, Entity<?> resolvedRoot) {
        modelName(rootType);
        return replayCursor.graphAtBoundary(rootId, rootType, Graph.Options.DEFAULT, boundary.withoutMessageBatch(),
                                            messageBatchNamespace(), Map.of(), historical, resolvedRoot);
    }

    /**
     * Shares one deliberately current Graph per Model within a message. The Graph resolved first is handed out again
     * until this instance starts a mutation, commits or deletes a Model, has a commit rejected, or until its tracker
     * has observed a newer Model update. Without a message or a healthy tracker there is nothing to notice such a
     * change with, and every call loads.
     */
    @Override
    public <T> Graph<T> currentGraphInMessage(Object modelId, Class<T> modelType, boolean applyAffixes,
                                              Supplier<Graph<T>> loader) {
        DeserializingMessage message = DeserializingMessage.getCurrent();
        Long observed = message == null || modelCacheTracker == null ? null : modelCacheTracker.observedBoundary();
        if (observed == null) {
            return loader.get();
        }
        // Read both markers before loading: a change during the load must not be mistaken for one the Graph includes.
        long changes = localChanges.get();
        CurrentGraphs shared = message.computeContextIfAbsent(CurrentGraphs.class, ignored -> new CurrentGraphs());
        var key = new CurrentGraphs.Key(this, modelId, modelType, applyAffixes);
        CurrentGraphs.Resolved known = shared.graphs.get(key);
        if (known != null && known.observed() == observed && known.localChanges() == changes) {
            @SuppressWarnings("unchecked") Graph<T> graph = (Graph<T>) known.graph();
            return graph;
        }
        Graph<T> graph = loader.get();
        if (known != null || shared.graphs.size() < MAX_SHARED_CURRENT_GRAPHS) {
            shared.graphs.put(key, new CurrentGraphs.Resolved(graph, observed, changes));
        }
        return graph;
    }

    /**
     * Internal: makes the next deliberately current Graph load resolve again instead of returning a Graph shared
     * earlier in the same message.
     */
    public void endCurrentGraphSharing() {
        localChanges.incrementAndGet();
    }

    /** The current Graphs resolved while one message is handled; kept in that message's context. */
    private static final class CurrentGraphs {
        private final Map<Key, Resolved> graphs = new ConcurrentHashMap<>();

        private record Key(Object repository, Object modelId, Class<?> modelType, boolean applyAffixes) {
            @Override
            public boolean equals(Object other) {
                return other instanceof Key key && repository == key.repository && modelId.equals(key.modelId)
                       && modelType == key.modelType && applyAffixes == key.applyAffixes;
            }

            @Override
            public int hashCode() {
                return Objects.hash(System.identityHashCode(repository), modelId, modelType, applyAffixes);
            }
        }

        private record Resolved(Graph<?> graph, long observed, long localChanges) {}
    }

    @Override
    public ModelGraphResolver.Value loadCurrentGraphValue(Object modelId, Class<?> modelType) {
        return graphValue(modelId, false, modelType, ModelReadBoundary.current().forRequest());
    }

    @Override
    public ModelGraphResolver.Value loadGraphValue(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary boundary) {
        PinnedBoundary handlerBoundary = boundary.historical() ? null : handlerBoundary();
        ModelReadBoundary selected = handlerBoundary == null ? boundary : boundary(handlerBoundary);
        ModelGraphResolver.Value result = graphValue(modelId, exact, modelType, selected);
        pin(handlerBoundary, result.boundary().stateIndex());
        return result;
    }

    @Override
    public ModelGraphResolver.Identity resolveGraphIdentity(
            Object modelId, Class<?> modelType, ModelReadBoundary boundary) {
        return resolveGraphIdentity(modelId, false, modelType, boundary);
    }

    @Override
    public ModelGraphResolver.Identity resolveGraphIdentity(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary boundary) {
        PinnedBoundary handlerBoundary = boundary.historical() ? null : handlerBoundary();
        ModelReadBoundary selected = handlerBoundary == null ? boundary : boundary(handlerBoundary);
        ModelGraphResolver.Identity result = graphIdentity(modelId, exact, modelType, selected);
        pin(handlerBoundary, result.boundary().stateIndex());
        return result;
    }

    @Override
    public Map<String, ModelGraphResolver.Identity> resolveBoundGraphIdentities(Map<String, Class<?>> modelTypes) {
        modelTypes.values().forEach(this::modelName);
        PinnedBoundary handler = handlerBoundary();
        ModelReadBoundary selected = handler == null ? ModelReadBoundary.current() : boundary(handler);
        var result = replayCursor.boundGraphIdentities(modelTypes, selected, modelCacheTracker);
        result.values().stream().findFirst().ifPresent(identity -> pin(handler, identity.boundary().stateIndex()));
        return result;
    }

    @Override
    public ModelGraphResolver.Identity resolveCurrentGraphIdentity(Object modelId, Class<?> modelType) {
        return resolveCurrentGraphIdentity(modelId, false, modelType);
    }

    @Override
    public ModelGraphResolver.Identity resolveCurrentGraphIdentity(Object modelId, boolean exact, Class<?> modelType) {
        return graphIdentity(modelId, exact, modelType, ModelReadBoundary.current().forRequest());
    }

    @Override
    public ModelGraphResolver.Identity resolveCurrentGraphIdentity(
            Object modelId, boolean exact, Class<?> modelType, ModelBatchScope.Snapshot snapshot) {
        return resolveCurrentGraphIdentityWithPolicy(modelId, ModelIdResolution.ofExact(exact), modelType, snapshot);
    }

    @Override
    public ModelGraphResolver.Identity resolveCurrentGraphIdentity(
            Object modelId, ModelIdResolution resolution, Class<?> modelType, ModelBatchScope.Snapshot snapshot) {
        return resolution == ModelIdResolution.LITERAL
                ? resolveCurrentGraphIdentityWithPolicy(modelId, resolution, modelType, snapshot)
                : ModelGraphResolver.super.resolveCurrentGraphIdentity(modelId, resolution, modelType, snapshot);
    }

    private ModelGraphResolver.Identity resolveCurrentGraphIdentityWithPolicy(
            Object modelId, ModelIdResolution resolution, Class<?> modelType, ModelBatchScope.Snapshot snapshot) {
        // A cached root may be valid only through an older tracker cursor. Relationships can have changed since
        // that cursor without changing the root. Pin an explicitly current Graph at storage, not at the cache.
        for (int attempt = 1; ; attempt++) {
            try {
                ModelGraphResolver.Identity identity = resolution == ModelIdResolution.LITERAL
                        ? resolveGraphIdentity(modelId, resolution, modelType, ModelReadBoundary.current().forRequest(), false)
                        : resolution.exact() ? resolveCurrentGraphIdentity(modelId, true, modelType)
                        : resolveCurrentGraphIdentity(modelId, modelType);
                if (identity != null && identity.entity() instanceof ModelGraphResolver.HeadValue source
                    && source.type() != Object.class
                    && !EntityMetadata.validate(source.type()).rootConfiguration().orElseThrow().eventSourced()
                    && (snapshot.values().isEmpty()
                        || Graphs.currentRootOverlay(modelId, resolution, modelType, this, snapshot, identity) == null)) {
                    // DOCUMENT-only roots cannot reconstruct this revision after replacement. Resolve the
                    // head and value together before exposing the pinned identity, never retry its supplier.
                    Entity<?> value = source.get();
                    return new ModelGraphResolver.Identity(identity.modelId(), identity.present(), identity.boundary(),
                            identity.historical(), new ModelGraphResolver.HeadValue() {
                        @Override public Class<?> type() { return source.type(); }
                        @Override public ModelHeadState head() { return source.head(); }
                        @Override public Entity<?> get() { return value; }
                    });
                }
                return identity;
            } catch (ModelReplayCursor.GraphBoundaryMovedException failure) {
                if (attempt >= ModelReplayCursor.MAX_CURRENT_GRAPH_RECONSTRUCTION_ATTEMPTS) {
                    throw new EventSourcingException(
                            "Could not establish a coherent current Graph for '%s' after %d attempts"
                                    .formatted(modelId, attempt), failure);
                }
            }
        }
    }

    @Override
    public ModelGraphResolver.Identity resolveUntypedGraphIdentity(Object modelId) {
        return resolveGraphIdentity(modelId, false, Object.class, ModelReadBoundary.current());
    }

    private ModelGraphResolver.Identity graphIdentity(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary selected) {
        return resolveGraphIdentity(modelId, exact, modelType, selected, selected.historical());
    }

    @Override
    public ModelGraphResolver.Identity resolveGraphIdentity(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary selected, boolean historical) {
        return resolveGraphIdentityWithPolicy(modelId, ModelIdResolution.ofExact(exact), modelType, selected, historical);
    }

    @Override
    public ModelGraphResolver.Identity resolveGraphIdentity(Object id, ModelIdResolution resolution, Class<?> type,
                                                            ModelReadBoundary boundary) {
        if (resolution != ModelIdResolution.LITERAL) {
            return ModelGraphResolver.super.resolveGraphIdentity(id, resolution, type, boundary);
        }
        PinnedBoundary handler = boundary.historical() ? null : handlerBoundary();
        ModelGraphResolver.Identity result = resolveGraphIdentityWithPolicy(
                id, resolution, type, handler == null ? boundary : boundary(handler),
                handler == null ? boundary.historical() : boundary(handler).historical());
        pin(handler, result.boundary().stateIndex());
        return result;
    }

    @Override
    public ModelGraphResolver.Identity resolveGraphIdentity(Object id, ModelIdResolution resolution, Class<?> type,
                                                            ModelReadBoundary boundary, boolean historical) {
        return resolution == ModelIdResolution.LITERAL
                ? resolveGraphIdentityWithPolicy(id, resolution, type, boundary, historical)
                : ModelGraphResolver.super.resolveGraphIdentity(id, resolution, type, boundary, historical);
    }

    private ModelGraphResolver.Identity resolveGraphIdentityWithPolicy(
            Object modelId, ModelIdResolution resolution, Class<?> modelType, ModelReadBoundary selected, boolean historical) {
        if (modelType != Object.class) { modelName(modelType); }
        EntityMetadata metadata = EntityMetadata.of(modelType);
        boolean exact = resolution.exact();
        String primary = resolution.primaryId(modelId, modelType);
        if (!historical && !selected.historical() && modelType != Object.class && reusesReadFacts(metadata)) {
            Map<String, ReadFact> unit = currentFacts(false);
            ReadFact known = unit == null ? null : unit.get(primary);
            if (known != null && modelType.isAssignableFrom(known.entity().type())) {
                return new ModelGraphResolver.Identity(primary, known.entity().isPresent(),
                        selected.resolved(known.stateIndex()), false, known::entity);
            }
        }
        // A root's cached revision cannot establish a current relationship boundary. The head read
        // pins the complete view; its value supplier can still reuse that exact cached revision.
        ModelGraphResolver.Identity result = replayCursor.graphIdentity(primary, modelType, selected,
                                                                        historical, modelCacheTracker, exact);
        if (!exact && !result.present() && !primary.equals(modelId.toString()) && metadata.hasAliases()) {
            ModelGraphResolver.Identity alias = replayCursor.graphFallbackIdentity(
                    modelId.toString(), modelType, result.boundary(), historical, modelCacheTracker);
            if (alias != null && alias.present()) {
                result = alias;
            }
        }
        return rememberGraphIdentity(result);
    }

    private ModelGraphResolver.Value graphValue(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary boundary) {
        return loadGraphValue(modelId, exact, modelType, boundary, boundary.historical());
    }

    @Override
    public ModelGraphResolver.Value loadGraphValue(
            Object modelId, boolean exact, Class<?> modelType, ModelReadBoundary boundary, boolean historical) {
        return loadGraphValueWithPolicy(modelId, ModelIdResolution.ofExact(exact), modelType, boundary, historical);
    }

    @Override
    public ModelGraphResolver.Value loadGraphValue(Object id, ModelIdResolution resolution, Class<?> type,
                                                   ModelReadBoundary boundary) {
        if (resolution != ModelIdResolution.LITERAL) {
            return ModelGraphResolver.super.loadGraphValue(id, resolution, type, boundary);
        }
        PinnedBoundary handler = boundary.historical() ? null : handlerBoundary();
        ModelReadBoundary selected = handler == null ? boundary : boundary(handler);
        ModelGraphResolver.Value result = loadGraphValueWithPolicy(id, resolution, type, selected, selected.historical());
        pin(handler, result.boundary().stateIndex());
        return result;
    }

    @Override
    public ModelGraphResolver.Value loadGraphValue(Object id, ModelIdResolution resolution, Class<?> type,
                                                   ModelReadBoundary boundary, boolean historical) {
        return resolution == ModelIdResolution.LITERAL
                ? loadGraphValueWithPolicy(id, resolution, type, boundary, historical)
                : ModelGraphResolver.super.loadGraphValue(id, resolution, type, boundary, historical);
    }

    @Override
    public ModelGraphResolver.Value loadCurrentGraphValue(Object id, Class<?> type, boolean applyAffixes) {
        return applyAffixes ? loadCurrentGraphValue(id, type)
                : loadGraphValueWithPolicy(id, ModelIdResolution.LITERAL, type, ModelReadBoundary.current().forRequest(), false);
    }

    private ModelGraphResolver.Value loadGraphValueWithPolicy(
            Object modelId, ModelIdResolution resolution, Class<?> modelType, ModelReadBoundary boundary, boolean historical) {
        if (!historical && !boundary.historical() && !boundary.before()
            && modelType != Object.class && reusesReadFacts(EntityMetadata.of(modelType))) {
            Map<String, ReadFact> unit = currentFacts(false);
            ReadFact known = unit == null ? null : unit.get(resolution.primaryId(modelId, modelType));
            if (known != null && modelType.isAssignableFrom(known.entity().type())) {
                return new ModelGraphResolver.Value(known.entity(), boundary.resolved(known.stateIndex()), false);
            }
        }
        boolean retryCurrent = !historical && !boundary.historical() && !boundary.before()
                               && CommitAttempt.currentReadContext(this) == null;
        for (int attempt = 1; ; attempt++) {
            try {
                return loadGraphValueOnce(modelId, resolution, modelType, boundary, historical);
            } catch (ModelReplayCursor.GraphBoundaryMovedException failure) {
                if (!retryCurrent) { throw failure; }
                if (attempt >= ModelReplayCursor.MAX_CURRENT_GRAPH_RECONSTRUCTION_ATTEMPTS) {
                    throw new EventSourcingException(
                            "Could not establish a coherent current Graph for '%s' after %d attempts"
                                    .formatted(modelId, attempt), failure);
                }
            }
        }
    }

    private ModelGraphResolver.Value loadGraphValueOnce(
            Object modelId, ModelIdResolution resolution, Class<?> modelType, ModelReadBoundary boundary, boolean historical) {
        boolean exact = resolution.exact();
        modelName(modelType);
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        String primary = resolution.primaryId(modelId, modelType);
        var probe = !exact && !primary.equals(modelId.toString()) && metadata.hasAliases()
                ? new ModelReplayCursor.HeadProbe(modelId.toString()) : null;
        ModelGraphResolver.Value result = replayCursor.graphValue(primary, modelType, boundary, modelCacheTracker,
                                                                  historical, probe);
        if (!exact && result.entity().isEmpty() && !primary.equals(modelId.toString()) && metadata.hasAliases()) {
            ModelGraphResolver.Identity alias = replayCursor.graphFallbackIdentity(
                    modelId.toString(), modelType, result.boundary(), historical, modelCacheTracker, probe);
            if (alias != null && alias.present()) {
                result = replayCursor.graphFallbackValue(alias, modelCacheTracker, historical);
            }
        }
        if (!historical) { rememberGraphValue(result.entity(), result.boundary()); }
        return result;
    }

    @Override
    public Map<String, Entity<?>> loadGraphValues(Map<String, Class<?>> modelTypes, ModelReadBoundary boundary,
                                                 Map<String, Entity<?>> staged, boolean historical) {
        Map<String, Entity<?>> values = replayCursor.graphValues(modelTypes, boundary, staged, historical, modelCacheTracker);
        if (!historical) {
            values.forEach((id, entity) -> { if (!staged.containsKey(id)) { rememberGraphValue(entity, boundary); } });
        }
        return values;
    }

    /** Pins cascade revision evidence, keeping event-sourced values lazy and verifying exact document revisions. */
    public Map<String, ModelGraphResolver.Revision> loadGraphRevisions(
            Map<String, Class<?>> modelTypes, ModelReadBoundary boundary) {
        return replayCursor.graphRevisions(modelTypes, boundary);
    }

    @Override
    public ModelGraphResolver.Relations loadGraphRelations(
            List<String> modelIds, io.fluxzero.common.api.modeling.ModelRelationshipRead.Direction direction,
            ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical) {
        PinnedBoundary handlerBoundary = boundary.historical() ? null : handlerBoundary();
        ModelGraphResolver.Relations result = replayCursor.graphRelations(
                modelIds, direction, handlerBoundary == null ? boundary : boundary(handlerBoundary), staged,
                historical || handlerBoundary != null && boundary(handlerBoundary).historical(), modelCacheTracker);
        pin(handlerBoundary, result.boundary().stateIndex());
        return result;
    }

    /** Reads a complete descendant metadata closure for cascade preparation without reconstructing its values. */
    public ModelGraphResolver.Relations loadCascadeRelations(
            List<String> modelIds, ModelReadBoundary boundary, Map<String, Entity<?>> staged) {
        return replayCursor.graphRelations(modelIds,
                io.fluxzero.common.api.modeling.ModelRelationshipRead.Direction.CHILDREN, boundary, staged, false, true);
    }

    @Override
    public <T> Graph<T> loadGraph(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            @NonNull ModelReadBoundary boundary,
            @NonNull Graph.Options options) {
        return reconstructGraph(
                rootId, rootType, options, boundary, null,
                boundary.includeMessageBatch(), boundary.historical() ? null : CommitAttempt.currentReplayContext(this));
    }

    @Override
    public <A> Optional<Graph<A>> loadAncestorGraph(
            String modelId,
            Class<?> modelType,
            Class<A> ancestorType,
            ModelReadBoundary boundary) {
        return loadAncestorGraphs(
                modelId, modelType, ancestorType,
                boundary, false).stream().findFirst();
    }

    @Override
    public <A> List<Graph<A>> loadAncestorGraphs(
            String modelId,
            Class<?> modelType,
            Class<A> ancestorType,
            ModelReadBoundary boundary) {
        return loadAncestorGraphs(
                modelId, modelType, ancestorType,
                boundary, true);
    }

    private <A> List<Graph<A>> loadAncestorGraphs(
            String modelId,
            Class<?> modelType,
            Class<A> ancestorType,
            ModelReadBoundary boundary,
            boolean all) {
        return loadAncestorGraphs(modelId, modelType, ancestorType, boundary, all, null);
    }

    @Override
    public <A> Optional<Graph<A>> loadAncestorGraph(
            String modelId, Class<?> modelType, Class<A> ancestorType, ModelReadBoundary boundary,
            Consumer<ModelAncestorResolver.AncestorReads> observer) {
        return loadAncestorGraphs(modelId, modelType, ancestorType, boundary, false, observer).stream().findFirst();
    }

    private <A> List<Graph<A>> loadAncestorGraphs(
            String modelId, Class<?> modelType, Class<A> ancestorType, ModelReadBoundary boundary, boolean all,
            Consumer<ModelAncestorResolver.AncestorReads> observer) {
        modelName(modelType);
        modelName(ancestorType);
        EntityMetadata sourceMetadata = EntityMetadata.validate(modelType);
        MutationPlan.ResolvedModel source =
                new MutationPlan.ResolvedModel(
                        modelId, modelType,
                        MutationPlan.Access.READ_ONLY,
                        List.of(sourceMetadata.entityId()
                                        .orElseThrow().name()));
        MutationPlan.Resolution request =
                new MutationPlan.Resolution(
                        List.of(source), List.of(),
                        List.of(new MutationPlan.AncestorDependency(
                                ancestorType, null,
                                "Graph.ancestor(%s)".formatted(
                                        ancestorType.getName()))));
        Map<String, Object> stagedValues;
        if (!boundary.includeMessageBatch()) {
            stagedValues = Map.of();
        } else {
            Map<String, Entity<?>> staged =
                    ModelBatchScope.currentValues(
                            messageBatchNamespace(), modelDefinitionCompiler);
            if (staged.isEmpty()) {
                stagedValues = Map.of();
            } else {
                LinkedHashMap<String, Object> values =
                        new LinkedHashMap<>(staged.size());
                staged.forEach((id, value) ->
                        values.put(id, value.get()));
                stagedValues = values;
            }
        }
        AncestorResolution resolved = resolveAncestors(
                request,
                boundary.withoutMessageBatch(),
                stagedValues, boundary.includeMessageBatch(),
                false, !all, all,
                UNBOUNDED, UNBOUNDED);
        if (observer != null) {
            observer.accept(resolved.reads());
        }
        List<MutationPlan.ResolvedModel> targets =
                resolved.resolution().models().stream()
                        .filter(candidate ->
                                !candidate.modelId().equals(modelId))
                        .filter(candidate ->
                                ancestorType.isAssignableFrom(
                                        candidate.modelType()))
                        .toList();
        Graph.Options rootOnly = new Graph.Options(0, 1);
        ModelReadBoundary graphBoundary = boundary.resolved(
                resolved.stateIndex(), boundary.includeMessageBatch());
        return targets.stream().map(target -> {
            @SuppressWarnings("unchecked") Class<A> targetType =
                    (Class<A>) target.modelType();
            return loadGraph(
                    target.modelId(), targetType,
                    graphBoundary, rootOnly);
        }).toList();
    }

    /**
     * Reconstructs a graph at an exact durable boundary and overlays pending values from earlier messages in the
     * current message batch. This is used by atomic model planning that must retain read-your-writes semantics without
     * advancing beyond its already pinned durable boundary.
     */
    public <T> Graph<T> loadGraphAtIncludingMessageBatch(
            @NonNull String rootId,
            @NonNull Class<T> rootType,
            long stateIndex,
            @NonNull Graph.Options options) {
        return loadGraph(
                rootId, rootType,
                ModelReadBoundary.state(stateIndex, true), options);
    }

    /**
     * Translates loss of a pinned document during mutation preparation. Unrelated application, replay and
     * serialization failures retain their original contract; fresh current reads use their own bounded retry path.
     */
    public Exception preparationFailure(String commitId, long readStateIndex, Exception failure) {
        Throwable cause = io.fluxzero.common.ObjectUtils.unwrapException(failure);
        while (cause instanceof java.lang.reflect.UndeclaredThrowableException wrapper) {
            cause = io.fluxzero.common.ObjectUtils.unwrapException(wrapper.getUndeclaredThrowable());
        }
        String unavailableModelId = null;
        if (cause instanceof ModelReplayCursor.GraphBoundaryMovedException moved
            && moved.documentModelId != null) {
            unavailableModelId = moved.documentModelId;
        } else if (cause instanceof io.fluxzero.sdk.common.exception.ServiceException service
                   && service.getModelHistoryUnavailable() != null
                   && service.getModelHistoryUnavailable().readStateIndex() == readStateIndex) {
            unavailableModelId = service.getModelHistoryUnavailable().modelId();
        }
        if (unavailableModelId != null) {
            return new ModelCommitConflictException(
                    new ModelCommitConflictException.ReadConflict(
                            commitId, unavailableModelId, readStateIndex), cause);
        }
        return failure;
    }

    private <T> Graph<T> reconstructGraph(
            String rootId,
            Class<T> rootType,
            Graph.Options options,
            ModelReadBoundary boundary,
            PinnedBoundary handlerBoundary,
            boolean includeMessageBatch,
            CommitAttempt replay) {
        modelName(rootType);
        EntityMetadata.validate(rootType);
        CommitAttempt mutation = boundary.historical() ? null : CommitAttempt.currentReadContext(this);
        if (mutation == null) { mutation = replay; }
        Map<String, Entity<?>> staged =
                includeMessageBatch && replay == null
                        ? ModelBatchScope.currentValues(
                                messageBatchNamespace(), modelDefinitionCompiler)
                        : Map.of();
        Graph<T> result;
        if (mutation == null) {
            result = replayCursor.graph(rootId, rootType, options, boundary, messageBatchNamespace(), staged);
        } else {
            mutation.ensureReadBoundary();
            Map<String, Entity<?>> overlay = new LinkedHashMap<>(staged);
            overlay.putAll(mutation.graphEntities());
            result = mutation.trackGraph(replayCursor.graphAtBoundary(
                    rootId, rootType, options, mutation.graphReadBoundary(),
                    messageBatchNamespace(), overlay, false), this);
        }
        if (handlerBoundary != null) { pin(handlerBoundary, result.stateIndex()); }
        return result;
    }

    private Class<?> resolveStoredType(
            String modelId,
            ModelReadBoundary boundary,
            PinnedBoundary handlerBoundary) {
        if (client.getEventStoreClient() == null) {
            throw new EventSourcingException(
                    "Loading an independent model by untyped ID requires model-head type metadata");
        }
        ModelReplayCursor.LoadResult result = replayCursor.loadHeads(List.of(modelId), boundary);
        if (handlerBoundary != null) { pin(handlerBoundary, result.stateIndex()); }
        ModelHeadState head = result.heads().get(modelId);
        if (head == null) {
            return null;
        }
        return replayCursor.modelType(head.getModelType(), modelId);
    }

    private Entity<Object> emptyUntyped(String modelId) {
        return ImmutableModelRoot.initial(
                modelId, Object.class, null, null, entityHelper, serializer);
    }

    private PinnedBoundary handlerBoundary() {
        if (CommitAttempt.currentReadContext(this) != null) { return null; }
        DeserializingMessage current =
                DeserializingMessage.getCurrent();
        if (current == null
            || current.getMessageType() != EVENT
               && current.getMessageType() != NOTIFICATION) {
            return null;
        }
        CommitAttempt replay = CommitAttempt.currentReplayContext(this);
        if (replay != null) {
            // Do not share a replay-derived pin through the message's context with other repositories.
            ModelReadBoundary published = ModelEventMetadata.readBoundary(current.getMetadata());
            ModelEventMembership membership = replay.replayMembership();
            if (published != null && published.commitId().equals(membership.getCommitId())
                && published.substep() == membership.getSubstep()) {
                return new PinnedBoundary(published, membership.getStateIndex(), replay.replayStorageFence());
            }
        }
        return current.computeContextIfAbsent(
                        PinnedBoundary.class,
                        message -> {
                            ModelReadBoundary boundary = ModelEventMetadata.readBoundary(
                                    message.getMetadata(), message.getMessageType(), message.getIndex());
                            return boundary == null ? null : new PinnedBoundary(boundary);
                        });
    }

    private static final class PinnedBoundary {
        private final ModelReadBoundary source;
        private final LongSupplier replayStorageFence;
        private Long stateIndex;

        private PinnedBoundary(ModelReadBoundary source) {
            this(source, null, null);
        }

        private PinnedBoundary(ModelReadBoundary source, Long stateIndex, LongSupplier replayStorageFence) {
            this.source = source;
            this.replayStorageFence = replayStorageFence;
            this.stateIndex = stateIndex;
        }

        private synchronized ModelReadBoundary request() {
            return stateIndex == null
                    ? source
                    : ModelReadBoundary.state(stateIndex, false);
        }

        private synchronized void pin(long value) {
            if (stateIndex != null && stateIndex != value) {
                String description = source.commitId() == null
                        ? "event %d".formatted(source.eventIndex())
                        : "commit %s substep %d".formatted(
                                source.commitId(), source.substep());
                throw new EventSourcingException(
                        "Published model boundary %s resolved to both state %d and %d"
                                .formatted(description, stateIndex, value));
            }
            stateIndex = value;
        }
    }

    private static ModelReadBoundary boundary(
            PinnedBoundary boundary) {
        return boundary == null
                ? ModelReadBoundary.CURRENT
                : boundary.request();
    }

    private static void pin(
            PinnedBoundary boundary,
            long stateIndex) {
        if (boundary != null) {
            boundary.pin(stateIndex);
        }
    }

    /**
     * Loads all direct commit targets at one state boundary.
     * <p>
     * A {@code null} boundary pins the current event-store state once. Historical document-model dependencies are
     * reconstructed from stored model events; current document-model targets retain their direct-document load path.
     */
    @Override
    public CommitAttempt loadContext(
            MutationPlan.Resolution resolution) {
        PinnedBoundary handlerBoundary =
                handlerBoundary();
        ModelReadBoundary boundary = boundary(handlerBoundary);
        CommitAttempt context = coveredReplayContext(resolution, boundary, handlerBoundary);
        if (context != null) {
            return overlayPendingContext(context);
        }
        context = loadContext(resolution, boundary, Map.of(), true);
        pin(handlerBoundary, context.readStateIndex());
        return context;
    }

    private CommitAttempt coveredReplayContext(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                               PinnedBoundary handlerBoundary) {
        return handlerBoundary != null && handlerBoundary.replayStorageFence != null
                ? replayCursor.coveredReplayContext(
                        resolution, boundary, modelCacheTracker, handlerBoundary.replayStorageFence)
                : null;
    }

    /**
     * Loads a commit context with an explicit choice whether pending values from the surrounding tracking batch should
     * be overlaid. Automatic model handling disables this generic overlay because its preplanned batch view already
     * supplies exactly the required predecessors; explicit operations and ordinary handlers enable it.
     */
    public CommitAttempt loadContext(
            MutationPlan.Resolution resolution,
            Long maxStateIndex,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch) {
        return loadContext(
                resolution,
                ModelReadBoundary.at(maxStateIndex),
                stagedValues, includeMessageBatch, false, false);
    }

    /**
     * Loads a commit attempt for the resolved Models at the supplied maximum state index, with staged values and
     * the requested message-batch and migration visibility.
     */
    public CommitAttempt loadContext(
            MutationPlan.Resolution resolution,
            Long maxStateIndex,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch,
            boolean migration) {
        return loadContext(
                resolution, ModelReadBoundary.at(maxStateIndex), stagedValues,
                includeMessageBatch, migration, false);
    }

    /**
     * Reloads a conflict retry or ACCEPT rebase, waiting for pending document materialization and allowing an
     * incomplete authoritative document to advance the exact boundary before mutation evaluation.
     * Ordinary historical reads never enable this retry mode.
     */
    public CommitAttempt loadRebaseContext(
            MutationPlan.Resolution resolution,
            Long maxStateIndex,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch,
            boolean migration) {
        return loadContext(
                resolution,
                ModelReadBoundary.at(maxStateIndex),
                stagedValues, includeMessageBatch, migration, true);
    }

    /**
     * Loads one transaction's initial context at a freshly observed storage boundary. A cached root's validation
     * cursor is not evidence of current Graph membership. Values still reuse exact matching cached revisions;
     * incomplete document history follows the existing bounded boundary-advance protocol before evaluation begins.
     * Direct DOCUMENT-only contexts retain document authority, verifying all heads at one namespace boundary and
     * retrying the complete preparation before user code runs instead of replaying published history.
     */
    public CommitAttempt loadCurrentContext(MutationPlan.Resolution resolution, Map<String, Object> stagedValues,
                                            boolean includeMessageBatch) {
        if (!resolution.hasAncestorDependencies() && (resolution.models().stream().allMatch(target ->
                EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow().eventSourced())
                || resolution.models().stream().noneMatch(target ->
                EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow().eventSourced()))) {
            return loadContext(resolution, ModelReadBoundary.current(), stagedValues, includeMessageBatch,
                               false, false, true);
        }
        long current = replayCursor.loadHeads(List.of(), ModelReadBoundary.current()).stateIndex();
        return loadRebaseContext(resolution, current, stagedValues, includeMessageBatch, false);
    }

    /** Replaces stale unit observations with a coherent retry's authoritative input, preserving later local writes. */
    public void retainFreshCurrentReads(CommitAttempt context, java.util.Set<String> stagedIds) {
        Map<String, ReadFact> unit = currentFacts(false);
        if (unit == null) { return; }
        context.entities().forEach((id, entity) -> {
            EntityMetadata metadata = EntityMetadata.of(entity.type());
            if (stagedIds.contains(id) || metadata.hasAliases() || !metadata.rootConfiguration().orElseThrow().eventSourced()
                || context.isProvisionalRead(id)) { return; }
            unit.compute(id, (ignored, previous) -> previous != null && previous.stateIndex() > context.readStateIndex()
                    ? previous : new ReadFact(entity, context.readStateIndex()));
        });
    }

    /** Retains only a physically loaded durable value; retries can refresh it without exposing staged changes. */
    void rememberGraphValue(Entity<?> entity, ModelReadBoundary boundary) {
        EntityMetadata metadata = EntityMetadata.of(entity.type());
        if (boundary.stateIndex() == null || metadata.hasAliases()
            || !metadata.rootConfiguration().orElseThrow().eventSourced()
            || CommitAttempt.currentReplayContext(this) != null) { return; }
        ActiveReadScope scoped = activeReadScope.get();
        CommitAttempt context = scoped != null && scoped.scope.repository == this
                ? scoped.scope.context.apply(scoped.generation) : CommitAttempt.currentReadContext(this);
        if (scoped != null && scoped.scope.repository == this && context == null) { return; }
        if (context != null) {
            Map<String, ReadFact> unit = scoped != null && scoped.scope.repository == this
                    ? scoped.scope.unit : currentFacts(false);
            if (unit != null) {
                unit.compute(entity.id().toString(), (ignored, previous) -> {
                    // A worker can finish after its invocation, including while waiting for this entry's lock.
                    if (scoped != null && scoped.scope.repository == this
                        && scoped.scope.context.apply(scoped.generation) != context) { return previous; }
                    return previous != null
                           && (context.reusesCurrentFacts() || previous.stateIndex() >= boundary.stateIndex())
                            ? previous : new ReadFact(entity, boundary.stateIndex());
                });
            }
        } else if (shareableCurrentFacts(metadata)) {
            retainNewest(currentFacts(true), entity.id().toString(), entity, boundary.stateIndex());
        }
    }

    private ModelGraphResolver.Identity rememberGraphIdentity(ModelGraphResolver.Identity identity) {
        if (identity.historical() || !(identity.entity() instanceof ModelGraphResolver.HeadValue source)
            || source.type() == null || source.type() == Object.class
            || CommitAttempt.currentReplayContext(this) != null
            || EntityMetadata.of(source.type()).hasAliases()
            || !EntityMetadata.of(source.type()).rootConfiguration().orElseThrow().eventSourced()
            || DeserializingMessage.getCurrent() == null) {
            return identity;
        }
        return new ModelGraphResolver.Identity(identity.modelId(), identity.present(), identity.boundary(), false,
                new ModelGraphResolver.HeadValue() {
                    @Override public Class<?> type() { return source.type(); }
                    @Override public ModelHeadState head() { return source.head(); }
                    @Override public Entity<?> get() { return get(null, null); }
                    @Override public Entity<?> get(String parentId, String path) {
                        Entity<?> value = source.get(parentId, path);
                        rememberGraphValue(value, identity.boundary());
                        return value;
                    }
                });
    }

    private boolean shareableCurrentFacts(EntityMetadata metadata) {
        return getClass() == DefaultModelRepository.class && DeserializingMessage.getCurrent() != null
               && (CommitAttempt.currentReadContext(this) == null
                   || CommitAttempt.currentReadContext(this).reusesCurrentFacts())
               && CommitAttempt.currentReplayContext(this) == null && !metadata.hasAliases()
               && metadata.rootConfiguration().orElseThrow().eventSourced()
               && client.getEventStoreClient().supportsModelReadFacts();
    }

    /**
     * Whether a read may be answered from the message's retained facts. Only an action can do that: its commit validates
     * every fact it consumed. Nothing validates what handler code reads itself, so those reads always load again.
     */
    private boolean reusesReadFacts(EntityMetadata metadata) {
        return CommitAttempt.currentReadContext(this) != null && shareableCurrentFacts(metadata);
    }

    /** Retains what handler code just loaded for its later actions, without answering later handler reads from it. */
    private void retainHandlerReads(CommitAttempt context, EntityMetadata metadata) {
        if (CommitAttempt.currentReadContext(this) != null || !shareableCurrentFacts(metadata)) { return; }
        Map<String, ReadFact> unit = currentFacts(true);
        context.entities().forEach((id, entity) -> {
            if (!context.isProvisionalRead(id)) { retainNewest(unit, id, entity, context.readStateIndex()); }
        });
    }

    private static void retainNewest(Map<String, ReadFact> unit, String id, Entity<?> entity, long stateIndex) {
        unit.compute(id, (ignored, previous) -> previous != null && previous.stateIndex() > stateIndex
                ? previous : new ReadFact(entity, stateIndex));
    }

    private record ReadFact(Entity<?> entity, long stateIndex) {}

    private static final ThreadLocal<ActiveReadScope> activeReadScope = new ThreadLocal<>();
    private record ActiveReadScope(CurrentReadScope scope, long generation) {}

    /** Captures only read retention ownership, without propagating a handler or application context to workers. */
    public CurrentReadScope captureCurrentReadScope(long generation,
                                                  java.util.function.LongFunction<CommitAttempt> context) {
        Map<String, ReadFact> unit = currentFacts(false);
        return unit == null ? null : new CurrentReadScope(this, unit, generation, context);
    }

    /** Internal scope for physical Graph loads; staged values still follow the existing loader exclusions. */
    public static final class CurrentReadScope {
        private final DefaultModelRepository repository;
        private final Map<String, ReadFact> unit;
        private final long generation;
        private final java.util.function.LongFunction<CommitAttempt> context;

        private CurrentReadScope(DefaultModelRepository repository, Map<String, ReadFact> unit, long generation,
                                 java.util.function.LongFunction<CommitAttempt> context) {
            this.repository = repository;
            this.unit = unit;
            this.generation = generation;
            this.context = context;
        }

        /** Whether a physical load needs an explicit scope instead of the current thread's invocation. */
        public boolean requiresScope() {
            CommitAttempt selected = context.apply(generation);
            return selected == null || selected != CommitAttempt.currentReadContext(repository)
                   || activeReadScope.get() != null;
        }

        /** Runs one physical load with its generation-bound retention owner and restores any enclosing scope. */
        public <T> T supply(Supplier<T> load) {
            if (!requiresScope()) { return load.get(); }
            ActiveReadScope previous = activeReadScope.get();
            activeReadScope.set(new ActiveReadScope(this, generation));
            try { return load.get(); }
            finally {
                if (previous == null) { activeReadScope.remove(); }
                else { activeReadScope.set(previous); }
            }
        }
    }

    private static final class CurrentFacts {
        final DefaultModelRepository owner;
        final Map<String, ReadFact> reads = new ConcurrentHashMap<>();
        private Map<DefaultModelRepository, Map<String, ReadFact>> otherRepositories;

        CurrentFacts(DefaultModelRepository owner) { this.owner = owner; }

        Map<String, ReadFact> forRepository(DefaultModelRepository repository) {
            if (owner == repository) { return reads; }
            synchronized (this) {
                if (otherRepositories == null) { otherRepositories = new java.util.IdentityHashMap<>(); }
                return otherRepositories.computeIfAbsent(repository, ignored -> new ConcurrentHashMap<>());
            }
        }
    }

    /** Shares immutable read facts with an explicit action invoked by the current message handler. */
    public void shareCurrentReads(DeserializingMessage action) {
        if (getClass() != DefaultModelRepository.class) { return; }
        DeserializingMessage current = DeserializingMessage.getCurrent();
        if (current != null) {
            action.putContext(CurrentFacts.class, current.computeContextIfAbsent(CurrentFacts.class, ignored -> new CurrentFacts(this)));
        }
    }

    private Map<String, ReadFact> currentFacts(boolean create) {
        if (getClass() != DefaultModelRepository.class) { return null; }
        DeserializingMessage current = DeserializingMessage.getCurrent();
        if (current == null) { return null; }
        CurrentFacts facts = create ? current.computeContextIfAbsent(CurrentFacts.class, ignored -> new CurrentFacts(this))
                : current.getContext(CurrentFacts.class).orElse(null);
        return facts == null ? null : facts.forRepository(this);
    }

    /** Internal current preparation whose independent read facts are validated atomically by the peer. */
    public CommitAttempt loadFactContext(MutationPlan.Resolution resolution) {
        Map<String, Entity<?>> values = new LinkedHashMap<>();
        Map<String, Long> indices = new LinkedHashMap<>();
        Map<String, ReadFact> unit = currentFacts(true);
        // Pending predecessors own ordering and provisional revisions; retain their established load path.
        if (resolution.models().stream().anyMatch(target -> ModelBatchScope.currentValue(
                messageBatchNamespace(), target.modelId(), modelDefinitionCompiler) != null)) {
            CommitAttempt loaded = loadCurrentContext(resolution, Map.of(), true);
            loaded.modelIds().forEach(id -> indices.put(id, loaded.readStateIndex()));
            loaded.aliasResolutions().keySet().forEach(id -> indices.put(id, loaded.readStateIndex()));
            return loaded.withReadFacts(indices);
        }
        List<MutationPlan.ResolvedModel> missing = new ArrayList<>();
        for (var target : resolution.models()) {
            var metadata = EntityMetadata.validate(target.modelType());
            // Alias selection is a separate fact; only reuse an unambiguous canonical cache entry here.
            ReadFact known = unit == null || metadata.hasAliases() ? null : unit.get(target.modelId());
            if (known != null && !target.modelType().isAssignableFrom(known.entity().type())) { known = null; }
            if (known == null) {
                var cached = modelCacheTracker == null || metadata.hasAliases()
                        ? null : modelCacheTracker.cachedVersion(target.modelId(), target.modelType());
                if (cached != null) { known = new ReadFact(cached.entity(), cached.validThrough()); }
            }
            if (known == null) { missing.add(target); }
            else {
                values.put(target.modelId(), known.entity());
                indices.put(target.modelId(), known.stateIndex());
            }
        }
        CommitAttempt loaded = null;
        if (!missing.isEmpty() || resolution.models().isEmpty()) {
            var selection = resolution.withResolvedModels(missing);
            loaded = loadContext(selection, ModelReadBoundary.current(), Map.of(), true);
            for (String id : loaded.modelIds()) {
                values.put(id, loaded.entity(id));
                indices.put(id, loaded.readStateIndex());
            }
            for (String alias : loaded.aliasResolutions().keySet()) { indices.put(alias, loaded.readStateIndex()); }
        }
        if (loaded != null && !loaded.aliasResolutions().isEmpty()) {
            // Target normalization remains owned by the established identity loader.
            if (missing.size() != resolution.models().size()) {
                loaded = loadCurrentContext(resolution, Map.of(), true);
                indices.clear();
                for (String id : loaded.modelIds()) { indices.put(id, loaded.readStateIndex()); }
                for (String alias : loaded.aliasResolutions().keySet()) { indices.put(alias, loaded.readStateIndex()); }
            }
            return loaded.withReadFacts(indices);
        }
        if (unit != null) {
            CommitAttempt source = loaded;
            values.forEach((id, entity) -> {
                if (source == null || !source.isProvisionalRead(id)) {
                    unit.putIfAbsent(id, new ReadFact(entity, indices.get(id)));
                }
            });
        }
        long boundary = indices.values().stream().mapToLong(Long::longValue).min()
                .orElse(loaded == null ? -1L : loaded.readStateIndex());
        return CommitAttempt.create(boundary, resolution, values).withReadFacts(indices);
    }

    /** Internal fast preparation for a direct DOCUMENT target; pending mutations retain eager preparation. */
    public CommitAttempt loadDeferredDocumentContext(MutationPlan.Resolution resolution) {
        if (!ModelBatchScope.currentValues(messageBatchNamespace(), modelDefinitionCompiler).isEmpty()) {
            return loadCurrentContext(resolution, Map.of(), true);
        }
        return replayCursor.deferredDocumentContext(resolution);
    }

    /**
     * Internal preparation of a Model that is assumed not to exist, or {@code null} when this instance holds a value
     * for it, the surrounding message batch has a pending value for it, or no observed state is available.
     */
    public CommitAttempt assumeAbsentContext(MutationPlan.ResolvedModel target) {
        Long observed = modelCacheTracker == null ? null : modelCacheTracker.observedBoundary();
        if (observed == null || refutedAbsence.contains(target.modelId())
            || modelCache.get(target.modelId()) != null
            // Only a pending value of this Model matters; asking for it orders this commit after its producer.
            || ModelBatchScope.currentValue(messageBatchNamespace(), target.modelId(), modelDefinitionCompiler)
               != null) {
            return null;
        }
        // This instance's own commits may be ahead of what its tracker has examined.
        return replayCursor.assumedAbsentContext(target, Math.max(observed, latestLocalCommit.get()));
    }

    /**
     * Records that storage rejected a commit because of these Models, so that none of them is assumed absent again.
     * The next command reads the Model, which also makes it resident where its type is cached.
     */
    public void rememberConflicts(Collection<String> modelIds) {
        if (refutedAbsence.size() + modelIds.size() > REFUTED_ABSENCE_MAX_SIZE) {
            // Forgetting only costs one rejected commit for a Model that is created again while it exists.
            refutedAbsence.clear();
        }
        refutedAbsence.addAll(modelIds);
    }

    private String messageBatchNamespace() {
        DeserializingMessage message =
                DeserializingMessage.getCurrent();
        if (message == null) {
            return client.namespace();
        }
        String consumerNamespace =
                ClientUtils.getConsumerNamespace(message);
        String resolvedConsumerNamespace =
                client.forNamespace(consumerNamespace).namespace();
        return Objects.equals(
                client.namespace(), resolvedConsumerNamespace)
                ? consumerNamespace : client.namespace();
    }

    /**
     * Supplies one independently proven current cache value without allocating an intermediate result object.
     */
    public boolean supplyCurrentModel(
            String modelId,
            Class<?> modelType,
            CurrentModelSink sink) {
        return modelCacheTracker != null
               && modelCacheTracker.supplyCurrentVersion(
                       modelId, modelType, sink);
    }

    /** Internal single-Model snapshot promotion before reading additional transactional dependencies. */
    public long verifyCurrentModelBoundary(String modelId, long expectedStateIndex) {
        var current = replayCursor.loadHeads(List.of(modelId), ModelReadBoundary.current());
        ModelHeadState head = current.heads().get(modelId);
        if (head == null || head.getStateIndex() != expectedStateIndex) {
            throw new CommitAttempt.ReadBoundaryConflict(modelId, current.stateIndex());
        }
        return current.stateIndex();
    }

    private CommitAttempt loadContext(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch) {
        return loadContext(
                resolution, boundary, stagedValues,
                includeMessageBatch, false, false);
    }

    private CommitAttempt loadContext(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch,
            boolean migration,
            boolean advanceIncompleteDocumentBoundary) {
        return loadContext(resolution, boundary, stagedValues, includeMessageBatch, migration,
                           advanceIncompleteDocumentBoundary, false);
    }

    private CommitAttempt loadContext(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                       Map<String, Object> stagedValues, boolean includeMessageBatch,
                                       boolean migration, boolean advanceIncompleteDocumentBoundary,
                                       boolean forceStorageBoundary) {
        String namespace = includeMessageBatch ? messageBatchNamespace() : null;
        Map<String, Object> effectiveStagedValues = stagedValues;
        if (includeMessageBatch) {
            Map<String, Object> batchValues = ModelBatchScope.currentValues(
                    namespace, resolution, modelDefinitionCompiler);
            if (!batchValues.isEmpty()) {
                if (stagedValues.isEmpty()) {
                    effectiveStagedValues = batchValues;
                } else {
                    LinkedHashMap<String, Object> combined = new LinkedHashMap<>(batchValues);
                    combined.putAll(stagedValues);
                    effectiveStagedValues = combined;
                }
            }
        }
        ModelReplayCursor cursor = resolution.primaryOnly() ? primaryReplayCursor : replayCursor;
        CommitAttempt context = forceStorageBoundary
                ? cursor.contextAtStorage(resolution, effectiveStagedValues,
                        includeMessageBatch
                                ? modelId -> ModelBatchScope.currentValue(namespace, modelId, modelDefinitionCompiler)
                                : null, modelCacheTracker)
                : cursor.context(
                resolution, boundary, effectiveStagedValues,
                includeMessageBatch
                        ? modelId -> ModelBatchScope.currentValue(namespace, modelId, modelDefinitionCompiler)
                        : null,
                migration ? null : modelCacheTracker, true,
                migration, advanceIncompleteDocumentBoundary);
        context.withProvisionalReads(effectiveStagedValues.keySet());
        return includeMessageBatch ? overlayPendingContext(context) : context;
    }

    /** Adds this repository's visible pending values and commit dependencies to a prefetched durable context. */
    public CommitAttempt overlayPendingContext(CommitAttempt context) {
        return ModelBatchScope.overlayCurrent(messageBatchNamespace(), context, modelDefinitionCompiler);
    }

    private AncestorResolution resolveAncestors(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            boolean includeMessageBatch,
            boolean requireAncestors,
            boolean closestAncestorsOnly,
            boolean allowMultipleAncestors,
            int maxDepth,
            int maxModels) {
        String namespace = includeMessageBatch ? messageBatchNamespace() : null;
        ModelReplayCursor.AncestorResult result = replayCursor.resolveAncestors(
                resolution, boundary, stagedValues,
                includeMessageBatch
                        ? modelId -> ModelBatchScope.currentValue(namespace, modelId, modelDefinitionCompiler)
                        : null,
                requireAncestors, closestAncestorsOnly, allowMultipleAncestors,
                maxDepth, maxModels);
        return new AncestorResolution(result.stateIndex(), result.resolution(), result.reads());
    }

    /**
     * Makes accepted local model transitions immediately visible through this repository.
     */
    public void updateAfterCommit(
            List<Commit.Outcome> outcomes) {
        localChanges.incrementAndGet();
        if (outcomes.size() == 1 && outcomes.getFirst().revisions().size() == 1) {
            Commit.Outcome outcome = outcomes.getFirst();
            CommittedRevision revision = outcome.revisions().getFirst();
            latestLocalCommit.accumulateAndGet(revision.result().getStateIndex(), Math::max);
            String id = revision.change().modelId();
            Entity<?> accepted = updateAfterCommit(Map.entry(id, outcome.revisions()));
            retainAcceptedRead(outcome.readUnit, id, outcome.revisions(), accepted);
            return;
        }
        LinkedHashMap<String, List<CommittedRevision>> byModel = new LinkedHashMap<>();
        outcomes.stream().flatMap(outcome -> outcome.revisions().stream())
                .forEach(revision -> {
                    latestLocalCommit.accumulateAndGet(revision.result().getStateIndex(), Math::max);
                    byModel.computeIfAbsent(
                            revision.change().modelId(), ignored -> new ArrayList<>()).add(revision);
                });
        if (byModel.isEmpty()) {
            return;
        }
        List<Map.Entry<String, List<CommittedRevision>>> committedModels = new ArrayList<>(byModel.entrySet());
        if (committedModels.size() == 1 && outcomes.size() == 1) {
            var committed = committedModels.getFirst();
            Entity<?> accepted = updateAfterCommit(committed);
            retainAcceptedRead(outcomes.getFirst().readUnit, committed.getKey(), committed.getValue(), accepted);
            return;
        }
        for (int offset = 0;
             offset < committedModels.size();
             offset += COMMITTED_CACHE_UPDATE_BATCH_SIZE) {
            modelCache.<Map.Entry<String, List<CommittedRevision>>, Entity<?>>updateAll(
                    committedModels.subList(
                            offset,
                            Math.min(
                                    committedModels.size(),
                                    offset
                                    + COMMITTED_CACHE_UPDATE_BATCH_SIZE)),
                    Map.Entry::getKey,
                    (committed, current) ->
                            applyCommittedModel(
                                    current, committed.getKey(), committed.getValue()));
        }
        for (Commit.Outcome outcome : outcomes) {
            if (outcome.readUnit == null) { continue; }
            Map<String, List<CommittedRevision>> own = new LinkedHashMap<>();
            outcome.revisions().forEach(revision -> own.computeIfAbsent(revision.change().modelId(),
                    ignored -> new ArrayList<>()).add(revision));
            own.forEach((id, revisions) -> retainAcceptedRead(outcome.readUnit, id, revisions, modelCache.get(id)));
        }
        if (modelCacheTracker != null) { committedModels.forEach(this::updateTrackerAfterCommit); }
    }

    private void retainAcceptedRead(Map<String, ReadFact> unit, String id,
                                    List<CommittedRevision> revisions, Entity<?> cached) {
        if (unit == null) { return; }
        CommittedRevision last = revisions.getLast();
        long index = last.result().getStateIndex();
        unit.compute(id, (ignored, previous) -> {
            // Responses can complete out of storage order. Never undo a newer accepted write or observation.
            if (previous != null && previous.stateIndex() > index) { return previous; }
            if (!last.target().isHistoryComplete()) { return null; }
            Entity<?> accepted = cached != null && ModelReplayCursor.stateIndex(cached) == index ? cached
                    : committedEntity(id, last.change(), revisions, previous == null ? null : previous.entity());
            return new ReadFact(accepted, index);
        });
    }

    private Entity<?> applyCommittedModel(
            Entity<?> current,
            String modelId,
            List<CommittedRevision> revisions) {
        CommittedRevision committed = revisions.getLast();
        Change transition = committed.change();
        long stateIndex = committed.result().getStateIndex();
        if (!committed.target().isHistoryComplete()) {
            return current != null
                   && ModelReplayCursor.stateIndex(current) > stateIndex
                    ? current : null;
        }
        if (!transition.configuration().cached()) {
            return null;
        }
        if (current != null && ModelReplayCursor.stateIndex(current) >= stateIndex) {
            return current;
        }
        return committedEntity(
                modelId, transition, revisions, current);
    }

    private void updateTrackerAfterCommit(
            Map.Entry<String, List<CommittedRevision>> committed) {
        String modelId = committed.getKey();
        CommittedRevision revision = committed.getValue().getLast();
        Change transition = revision.change();
        if (!revision.target().isHistoryComplete()) {
            modelCacheTracker.forget(modelId);
        } else if (transition.configuration().cached()) {
            modelCacheTracker.committed(
                    modelId, transition.modelType(),
                    revision.result().getStateIndex(),
                    retainsRelationships(modelId, committed.getValue()));
        }
    }

    private static final int RETAINED_RELATIONSHIP_MAX_STEP_TARGETS = 8;

    /** Whether one committed step left the Model in existence with the parent relationships it already had. */
    private static boolean retainsRelationships(String modelId, List<CommittedRevision> revisions) {
        // Presence only: materializing the previous value would replay Models that a cascade never needs to read.
        if (revisions.size() != 1 || !revisions.getFirst().change().existedBefore()) {
            return false;
        }
        List<ModelCommitTarget> targets = revisions.getFirst().request().getTargets();
        if (targets.size() > RETAINED_RELATIONSHIP_MAX_STEP_TARGETS) {
            // Keeps this per-Model lookup linear for wide steps; their relationships are simply read again.
            return false;
        }
        for (ModelCommitTarget target : targets) {
            if (modelId.equals(target.getModelId())) {
                return !target.isDelete() && !target.isUpdateRelationships();
            }
        }
        return false;
    }

    private Entity<?> updateAfterCommit(
            Map.Entry<String, List<CommittedRevision>> committed) {
        Entity<?> accepted = modelCache.<Entity<?>>compute(
                committed.getKey(),
                (ignored, current) ->
                        applyCommittedModel(
                                current, committed.getKey(), committed.getValue()));
        if (modelCacheTracker != null) {
            updateTrackerAfterCommit(committed);
        }
        return accepted;
    }

    /**
     * Marks model targets as belonging to an in-flight commit from this SDK so a concurrently observed tracker update
     * does not race the authoritative accepted result into an unnecessary cache refresh.
     *
     * @return an idempotent completion callback
     */
    public Runnable beginLocalCommit(
            Collection<String> modelIds) {
        return modelCacheTracker == null
                ? () -> {
                }
                : modelCacheTracker
                        .beginLocalCommit(modelIds);
    }

    CompletableFuture<Boolean> cacheTrackingReadiness() {
        return modelCacheTracker == null
                ? CompletableFuture.completedFuture(false)
                : modelCacheTracker.readiness();
    }

    /**
     * Removes commit-scoped entries before a strict-policy retry reload.
     */
    public void invalidateModels(Iterable<String> modelIds) {
        Map<String, ReadFact> unit = currentFacts(false);
        modelIds.forEach(modelId -> {
            if (unit != null) { unit.remove(modelId); }
            if (modelCacheTracker != null) {
                modelCacheTracker.forget(modelId);
            }
            modelCache.remove(modelId);
        });
    }

    @SuppressWarnings("unchecked")
    private Entity<?> committedEntity(
            String modelId,
            Change finalTransition,
            List<CommittedRevision> revisions,
            Entity<?> previous) {
        EntityMetadata.Property entityId =
                finalTransition.metadata().entityId().orElseThrow();
        EntityMetadata.RootConfiguration model = finalTransition.configuration();
        Entity<?> result = previous;
        for (CommittedRevision revision : revisions) {
            Change transition = revision.change();
            ModelCommitStep requestStep = revision.request();
            ModelUpdate resultStep = revision.result();
            ModelCommitTargetResult targetResult = revision.target();
            result = ImmutableModelRoot.revision(
                    modelId, (Class<Object>) finalTransition.modelType(), entityId.name(), transition.after(),
                    entityHelper, serializer,
                    requestStep.getEvent() == null ? null : requestStep.getEvent().getMessageId(),
                    resultStep.getEventIndex(), Instant.ofEpochMilli(revision.timestamp()),
                    targetResult.getSequenceNumber(), resultStep.getStateIndex(),
                    castPrevious(ImmutableRoot.retainPrevious(result, model)))
                    .withDeadlines(transition.deadlines() == null ? DeadlineMetadata.get(result) : transition.deadlines());
        }
        if (result == null) {
            throw new IllegalStateException(
                    "Committed model has no revisions: "
                    + modelId);
        }
        return result;
    }

    /** Internal atomic-operation result built from its acknowledged revisions, never a post-commit load. */
    @SuppressWarnings("unchecked")
    public <T> Graph<T> committedGraph(Commit.Outcome prepared, CommitModelsResult result, String modelId,
                                      Entity<T> previous) {
        List<CommittedRevision> revisions = prepared.accepted(result).revisions().stream()
                .filter(revision -> modelId.equals(revision.target().getModelId())).toList();
        if (revisions.isEmpty()) { throw new IllegalStateException("Atomic commit omitted target " + modelId); }
        Entity<T> entity = (Entity<T>) committedEntity(
                modelId, revisions.getLast().change(), revisions, previous);
        return Graphs.pinnedRevision(entity, result.getUpdates().getLast().getStateIndex(), this);
    }

    private record CommittedRevision(
            Change change,
            ModelCommitStep request,
            ModelUpdate result,
            ModelCommitTargetResult target,
            long timestamp) {
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> castPrevious(Entity<?> entity) {
        return (Entity<T>) entity;
    }

    @Override
    public void reindex(@NonNull String modelId, @NonNull Class<?> modelType) {
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        String collection = sourceCollection(metadata).orElseThrow(() ->
                new IllegalArgumentException("Reindex requires a maintained Model source: " + modelType.getName()));
        Long cutoff = io.fluxzero.sdk.tracking.Tracker.current()
                .map(tracker -> tracker.getConfiguration().getMaxIndexExclusive()).orElse(null);
        if (cutoff != null && (cutoff <= 0 || cutoff > (System.currentTimeMillis() << 16))) {
            throw new IllegalArgumentException("Reindex requires a fixed past consumer time cutoff");
        }
        GraphProjectionCompletion completion = Tracker.current().map(Tracker::getConfiguration)
                .map(configuration -> configuration.getGraphProjectionCompletion()).orElse(GraphProjectionCompletion.DEFAULT);
        List<Class<?>> awaited = EntityMetadata.graphProjectionRoots(modelType, modelTypes).stream()
                .filter(root -> completion.orElse(root.projection().mode().completion())
                        .orElse(reindexProjectionCompletion) == GraphProjectionCompletion.AWAIT)
                .map(EntityMetadata.GraphProjectionRoot::modelType).distinct().toList();
        awaited.forEach(type -> registerGraphProjection(type, false).join());
        var searchClient = client.getSearchClient();
        DocumentSerializer documents = documentStore.getSerializer();
        for (int attempt = 0; attempt < 8; attempt++) {
            var source = searchClient.fetchModelDocument(new GetDocument(modelId, collection, true, true));
            if (!source.isModelStateVerified()) {
                throw new UnsupportedOperationException("Reindex requires verified Model source support");
            }
            if (source.getDocument() != null && cutoff != null && source.getModelStorageIndex() != null
                && source.getModelStorageIndex() >= cutoff) {
                awaitReindexProjections(awaited, modelId, source.getModelHead().getStateIndex());
                return;
            }
            var expected = replayCursor.loadHeads(List.of(modelId), ModelReadBoundary.current()).heads().get(modelId);
            if (expected == null || expected.isDeleted()) { return; }
            if (!modelName(modelType).equals(expected.getModelType())) {
                throw new IllegalArgumentException("Reindex Model type does not match stored head: " + modelId);
            }
            if (source.getModelHead() != null
                && source.getModelHead().getStateIndex() > expected.getStateIndex()) { continue; }
            // Bypass both historical handler boundaries and uncommitted batch overlays.
            Entity<?> current = loadDurable(modelId, modelType, ModelReadBoundary.at(expected.getStateIndex()), null);
            if (current.isEmpty() || !expected.equals(
                    replayCursor.loadHeads(List.of(modelId), ModelReadBoundary.current()).heads().get(modelId))) { continue; }
            var old = source.getDocument();
            var settings = metadata.rootConfiguration().orElseThrow();
            boolean sameHead = old != null && expected.equals(source.getModelHead());
            Instant begin = parseTimeProperty(settings.timestampPath().isBlank() ? null : settings.timestampPath(),
                    current.get(), false, () -> sameHead
                            ? old.getTimestamp() == null ? null : Instant.ofEpochMilli(old.getTimestamp()) : current.timestamp());
            Instant end = parseTimeProperty(settings.endPath().isBlank() ? null : settings.endPath(),
                    current.get(), true, () -> sameHead
                            ? old.getEnd() == null ? null : Instant.ofEpochMilli(old.getEnd()) : begin);
            SerializedDocument document = documents.toDocument(current.get(), modelId, collection, begin, end,
                    old == null ? Metadata.empty() : old.getMetadata().without(io.fluxzero.common.search.ModelSearchDocument.SUMMARY));
            document = metadata.isSearchable() ? io.fluxzero.common.search.ModelSearchDocument.preserveSummary(document)
                    : document.withoutSearchIndexes();
            var request = new io.fluxzero.common.api.modeling.ReindexModel(document, expected,
                    old == null ? null : io.fluxzero.common.modeling.ModelDocumentProof.of(old, source.getModelHead()), cutoff);
            if (client.getEventStoreClient().reindexModel(request).join()) {
                awaitReindexProjections(awaited, modelId, expected.getStateIndex());
                return;
            }
        }
        throw new EventSourcingException("Model changed repeatedly during reindex; retry: " + modelId);
    }

    private void awaitReindexProjections(List<Class<?>> awaited, String modelId, long stateIndex) {
        CompletableFuture.allOf(awaited.stream().map(type -> client.getEventStoreClient().awaitModelGraphProjection(
                new io.fluxzero.common.api.modeling.AwaitModelGraphReindex(
                        graphProjectionDefinition(type).getCollection(), stateIndex, List.of(modelId))))
                .toArray(CompletableFuture[]::new)).join();
    }

    @Override
    public <T> ModelState<T> loadCurrentState(@NonNull String modelId, @NonNull Class<T> modelType) {
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        modelName(modelType);
        if (sourceCollection(metadata).isEmpty()) {
            throw new EventSourcingException(
                    "Current-state read for Model '%s' (%s) requires a maintained Model document; enable DOCUMENT "
                    .formatted(modelId, modelType.getName()) + "on the writer or use ordinary model replay");
        }
        for (int attempt = 0; attempt < 8; attempt++) {
            var observed = replayCursor.loadHeads(List.of(modelId), ModelReadBoundary.current());
            ModelHeadState expected = observed.heads().get(modelId);
            ModelReplayCursor.DocumentVersion document;
            try {
                document = loadDocumentUnchecked(modelId, modelType, metadata, false, true);
            } catch (RuntimeException failure) {
                if (failure instanceof ModelReadException contextual) { throw contextual; }
                throw new EventSourcingException(
                        "Current-state read for Model '%s' (%s) failed document verification or decoding"
                                .formatted(modelId, modelType.getName()), failure);
            }
            if (Objects.equals(expected, document.head())) {
                if ((expected == null || expected.isDeleted()) != document.entity().isEmpty()) {
                    throw new EventSourcingException(
                            "Current-state read for Model '%s' (%s) found a document inconsistent with its Model head"
                                    .formatted(modelId, modelType.getName()));
                }
                return new ModelState<>(modelId, modelType, modelType.cast(document.entity().get()),
                                        expected, observed.stateIndex());
            }
            // A newer document can race the head read. Retry from a new boundary, never replay or accept stale state.
            if (document.head() == null || expected != null
                && document.head().getStateIndex() <= expected.getStateIndex()) {
                throw new EventSourcingException(
                        "Current-state read for Model '%s' (%s) has no document matching head %s; "
                        .formatted(modelId, modelType.getName(), expected)
                        + "check the shared state contract and document materialization before retrying");
            }
        }
        throw new EventSourcingException("Current-state read for Model '%s' (%s) kept moving during verification; retry"
                                                .formatted(modelId, modelType.getName()));
    }

    private ModelReplayCursor.DocumentVersion loadDocumentProjection(
            String modelId, Class<?> modelType, boolean migration) {
        EntityMetadata metadata = EntityMetadata.validate(modelType);
        // Published-event replay maintains the same canonical documents as ordinary Model updates.
        ModelReplayCursor.DocumentVersion document = loadDocumentUnchecked(modelId, modelType, metadata, false);
        if (document.head() == null && document.entity().isEmpty() && hasModelSubtypes(modelType)) {
            // Documents are stored per concrete type, so a supertype finds a subtype's document under neither name.
            // The head names the stored type; an ID without a head stays absent.
            ModelHeadState head = replayCursor.loadHeads(List.of(modelId), ModelReadBoundary.current())
                    .heads().get(modelId);
            Class<?> storedType = head == null || head.getModelType() == null || !modelId.equals(head.getModelId())
                    ? null : knownModelType(head.getModelType(), modelId).orElse(null);
            if (storedType != null && storedType != modelType && modelType.isAssignableFrom(storedType)) {
                return loadDocumentUnchecked(modelId, storedType, EntityMetadata.validate(storedType), false);
            }
        }
        return document;
    }

    /** Whether a Model of another type can be stored for this one: an abstract type, or a known Model subtype. */
    private boolean hasModelSubtypes(Class<?> modelType) {
        int modifiers = modelType.getModifiers();
        if (java.lang.reflect.Modifier.isAbstract(modifiers)) { return true; }
        if (java.lang.reflect.Modifier.isFinal(modifiers)) { return false; }
        for (Class<?> known : modelTypes.get()) {
            if (known != modelType && modelType.isAssignableFrom(known)) { return true; }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private ModelReplayCursor.DocumentVersion loadDocumentUnchecked(
            String modelId, Class<?> modelType, EntityMetadata metadata,
            boolean migration) {
        return loadDocumentUnchecked(modelId, modelType, metadata, migration, false);
    }

    @SuppressWarnings("unchecked")
    private ModelReplayCursor.DocumentVersion loadDocumentUnchecked(
            String modelId, Class<?> modelType, EntityMetadata metadata,
            boolean migration, boolean verifyState) {
        String collection = sourceCollection(metadata)
                .orElseGet(() -> metadata.modelDocumentReadCollection(modelNamePrefix));
        GetDocumentResult result = client.getSearchClient().fetchModelDocument(
                new GetDocument(
                        modelId,
                        migration
                                ? ModelDocumentMutation.MIGRATION_COLLECTION
                                : collection, true, verifyState, !migration && !verifyState && modelCache instanceof ModelCache
                                && !metadata.rootConfiguration().orElseThrow().eventSourced()
                                && metadata.rootConfiguration().orElseThrow().cached()));
        if (verifyState && !result.isModelStateVerified()) {
            throw new EventSourcingException(
                    "Current-state read for Model '%s' (%s) requires body/head verification from the Runtime; "
                    .formatted(modelId, modelType.getName())
                    + "use a matching Runtime and a document written by a proof-capable Model materializer");
        }
        ModelHeadState head = result.getModelHead();
        if (head == null && result.getDocument() == null && !migration
                && !metadata.rootConfiguration().orElseThrow().collection().isBlank()
                && client.getSearchClient().fetch(new GetDocument(modelId, collection)).isPresent()) {
            throw new EventSourcingException("Collection '%s' contains an ordinary projection of Model '%s'; "
                    .formatted(collection, modelId)
                    + "retain the canonical source collection when migrating search settings");
        }
        if (head != null) {
            if (!modelId.equals(head.getModelId())) {
                throw new EventSourcingException(
                        "Direct Model document '%s' reports head identity '%s'"
                                .formatted(modelId, head.getModelId()));
            }
            Class<?> storedType = replayCursor.modelType(
                    head.getModelType(), modelId);
            if (!modelType.isAssignableFrom(storedType)) {
                throw new EventSourcingException(
                        "Direct Model document '%s' has stored type %s instead of %s"
                                .formatted(modelId, storedType.getName(), modelType.getName()));
            }
        }
        Object value;
        try {
            value = result.getDocument() == null ? null
                    : documentStore.getSerializer().fromDocument(result.getDocument(), modelType);
        } catch (RuntimeException failure) {
            var document = result.getDocument();
            throw ModelReadException.failure(ModelReadException.Kind.DECODING_FAILURE,
                    ModelReadException.Operation.READ_DOCUMENT, modelId,
                    head == null ? null : head.getModelType(), modelType,
                    document == null ? null : document.serializedDataIfPresent().orElse(null),
                    documentStore.getSerializer() instanceof Serializer documentSerializer ? documentSerializer : null, failure);
        }
        if (value != null && !modelType.isInstance(value)) {
            throw new EventSourcingException(
                    "Direct Model document '%s' contains %s instead of %s"
                            .formatted(modelId, value.getClass().getName(), modelType.getName()));
        }
        String idProperty = metadata.entityId().orElseThrow().name();
        ModelReplayCursor.validateValueId(modelId, metadata, value);
        Entity<?> entity = ImmutableModelRoot.initial(
                modelId, (Class<Object>) modelType, idProperty, value,
                entityHelper, serializer);
        if (head == null) {
            return new ModelReplayCursor.DocumentVersion(entity, null);
        }
        Entity<?> revision = ImmutableModelRoot.revision(
                entity.id(), (Class<Object>) entity.type(), entity.idProperty(), entity.get(),
                entityHelper, serializer, null, null, entity.timestamp(),
                head.getSequenceNumber(), head.getStateIndex(), null)
                .withDeadlines(result.getDocument() == null ? Map.of()
                        : DeadlineMetadata.read(result.getDocument().getMetadata(), modelId, Map.of()));
        return new ModelReplayCursor.DocumentVersion(revision, head);
    }

    /**
     * Advances stale cached models in one bounded store round trip for event-sourced targets and direct document
     * reads for document-based targets.
     */
    private ModelCacheTracker.RefreshedBatch
            refreshCurrentModels(
                    Map<String, Class<?>> targets,
                    long safeStateIndex) {
        return replayCursor.refresh(targets, safeStateIndex);
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> cast(Entity<?> entity) {
        return (Entity<T>) entity;
    }

    private record AncestorResolution(
            long stateIndex,
            MutationPlan.Resolution resolution,
            ModelAncestorResolver.AncestorReads reads) {
    }

    /** Receives a cache value and the boundaries that prove it current. */
    @FunctionalInterface
    public interface CurrentModelSink {
        /**
         * Receives a current Model entity together with the state index through which it is valid and its own
         * Model state index.
         */
        void accept(
                Entity<?> entity,
                long validThrough,
                long modelStateIndex);
    }

    /**
     * Converts a side-effect-free {@link CommitAttempt} evaluation into one authoritative runtime commit package.
     * <p>
     * The original event payload is serialized once per substep. Per-target stream membership remains separate, while
     * global publication is the union of all targeted model publication policies. Optional direct documents and snapshots
     * travel with the same package. The runtime durably retains incomplete materialization work and reports completion
     * before a successful model commit returns, preserving immediate direct-search visibility across retries and restarts.
     */
    public final class Commit {
        private final EventStoreClient eventStoreClient;
        private final Serializer serializer;
        private final Serializer snapshotSerializer;
        private final DocumentSerializer documentSerializer;
        private final DispatchInterceptor dispatchInterceptor;
        private final String source;
        private final GraphProjectionCompletion graphProjectionCompletion;
        private final ConcurrentHashMap<Class<?>, Optional<String>> documentCollections =
                new ConcurrentHashMap<>();
        private final ModelCommitBatchingClient.ModelCommitResultProcessor resultProcessor =
                this::processCommitResults;

        public Commit(
                EventStoreClient eventStoreClient,
                Serializer serializer,
                DocumentSerializer documentSerializer,
                DispatchInterceptor dispatchInterceptor,
                String source,
                Serializer snapshotSerializer,
                GraphProjectionCompletion graphProjectionCompletion) {
            this.eventStoreClient = Objects.requireNonNull(eventStoreClient);
            this.serializer = Objects.requireNonNull(serializer);
            this.snapshotSerializer = snapshotSerializer;
            this.documentSerializer = Objects.requireNonNull(documentSerializer);
            this.dispatchInterceptor = Objects.requireNonNull(dispatchInterceptor);
            this.source = source;
            this.graphProjectionCompletion =
                    graphProjectionCompletion == GraphProjectionCompletion.DEFAULT
                            ? GraphProjectionCompletion.ASYNC
                            : Objects.requireNonNull(
                                    graphProjectionCompletion,
                                    "graphProjectionCompletion");
        }

        /**
         * Prepares and commits an attempt with {@link ModelConflictPolicy#ACCEPT}; returns an empty result when
         * there is no commit to send.
         */
        public CompletableFuture<Optional<CommitModelsResult>> commit(
                String commitId, CommitAttempt evaluation) {
            return commit(commitId, evaluation, ModelConflictPolicy.ACCEPT);
        }

        /**
         * Prepares and commits an attempt with the supplied conflict policy. The future contains the authoritative
         * result, or an empty optional when no commit is required.
         */
        public CompletableFuture<Optional<CommitModelsResult>> commit(
                String commitId,
                CommitAttempt evaluation,
                ModelConflictPolicy conflictPolicy) {
            return commitPrepared(
                    prepare(commitId, evaluation, conflictPolicy),
                    null, -1);
        }

        /**
         * Submits a prepared commit directly or through a reserved batch slot and completes required result
         * processing. A preparation without a commit returns an already-completed empty optional.
         */
        public CompletableFuture<Optional<CommitModelsResult>>
                commitPrepared(
                        Outcome prepared,
                        ModelCommitBatchingClient.ModelCommitBatch batch,
                        int batchSlot) {
            return commitPrepared(prepared, batch, batchSlot, null);
        }

        /** Observes the store boundary independently of deadline registration and local result processing. */
        public interface SubmissionObserver {
            /** A request is about to be handed to the store or its transport batch. */
            void submitting();

            /** The store returned an authoritative result. */
            void confirmed(CommitModels request, CommitModelsResult result);
        }

        private record ObservedCommit(Outcome prepared, SubmissionObserver observer) {}

        /** Submits a prepared commit with an optional observer for its store outcome. */
        public CompletableFuture<Optional<CommitModelsResult>> commitPrepared(
                Outcome prepared, ModelCommitBatchingClient.ModelCommitBatch batch, int batchSlot,
                SubmissionObserver observer) {
            if (prepared.commit() == null) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            java.util.function.Consumer<CommitModelsResult> deadlineCompletion =
                    !prepared.commit().getDeadlineUpdates().isEmpty()
                    ? Fluxzero.get().messageScheduler().forNamespace(client.namespace())
                            .registerDeadlineCommit(prepared.commit().getDeadlineUpdates()) : null;
            CompletableFuture<CommitModelsResult> committed;
            try {
                if (observer != null) { observer.submitting(); }
                committed =
                    io.fluxzero.sdk.common.AsyncCompletionScope.takeOwnership(() -> batch == null
                    ? eventStoreClient.commitModels(prepared.commit())
                    : batch.add(
                            batchSlot,
                            prepared.commit(),
                            new ModelCommitBatchingClient.ModelCommitCompletion(
                                    observer == null ? prepared : new ObservedCommit(prepared, observer),
                                    resultProcessor)));
            } catch (RuntimeException | Error failure) {
                if (deadlineCompletion != null) { deadlineCompletion.accept(null); }
                throw failure;
            }
            CompletableFuture<Optional<CommitModelsResult>> completion = batch != null
                    ? committed.thenApply(result -> processed(prepared, result))
                    : committed.thenCompose(result -> {
                        if (observer != null) { observer.confirmed(prepared.commit(), result); }
                        return result.isAccepted()
                                ? processCommits(List.of(prepared.accepted(result)))
                                        .thenApply(ignored -> processed(prepared, result))
                                : CompletableFuture.completedFuture(Optional.of(rejected(result)));
                    });
            var localEventHandlers = DefaultModelRepository.this.localEventHandlers;
            if (localEventHandlers != null && localEventHandlers.hasLocalHandlers()
                && prepared.commit().getSubsteps().stream().anyMatch(ModelCommitStep::isPublishEvent)) {
                var context = io.fluxzero.sdk.common.ThreadLocalContext.capture();
                java.util.function.BiConsumer<Optional<CommitModelsResult>, Throwable> deliver =
                        context.wrap((result, failure) -> {
                            if (failure == null && result.isPresent() && result.get().isAccepted()) {
                                handlePublishedEventsLocally(localEventHandlers, prepared.commit());
                            }
                        });
                // A local commit delivers in the committing thread; a remote reply must not run handlers on its worker.
                completion = (completion.isDone() ? completion.whenComplete(deliver)
                        : completion.whenCompleteAsync(deliver, task -> Thread.ofVirtual()
                                .name("Fluxzero-model-event-local-handling").start(task)))
                        .thenApply(java.util.function.Function.identity());
            }
            if (deadlineCompletion != null) {
                var context = io.fluxzero.sdk.common.ThreadLocalContext.capture();
                java.util.function.BiConsumer<Optional<CommitModelsResult>, Throwable> activate = context.wrap((result, failure) ->
                        deadlineCompletion.accept(committed.isCompletedExceptionally() || committed.isCancelled()
                                ? null : committed.getNow(null)));
                // Local commits keep synchronous completion; remote activation stays off bounded reply workers.
                var activated = completion.isDone() ? completion.whenComplete(activate)
                        : completion.whenCompleteAsync(activate,
                                task -> Thread.ofVirtual().name("Fluxzero-deadline-activation").start(task));
                // Cancellation by a caller must not abandon the internal reservation/completion callback.
                return activated.thenApply(java.util.function.Function.identity());
            }
            return completion;
        }

        /** Completes the caller of a commit whose result has been processed with the rest of its result group. */
        private static Optional<CommitModelsResult> processed(Outcome prepared, CommitModelsResult result) {
            if (result.isAccepted()) {
                prepared.requireCreatedHistories(result);
            }
            return Optional.of(result);
        }

        /** A rejected commit proves that a Model is newer than this instance read it, before its tracker says so. */
        private CommitModelsResult rejected(CommitModelsResult result) {
            endCurrentGraphSharing();
            return result;
        }

        /**
         * Gives the events an accepted commit published to local event handlers, as the event store does for the
         * events of an aggregate. A failing handler is logged and does not affect the commit.
         */
        private void handlePublishedEventsLocally(
                io.fluxzero.sdk.tracking.handling.HandlerRegistry localEventHandlers, CommitModels commit) {
            for (ModelCommitStep step : commit.getSubsteps()) {
                if (!step.isPublishEvent() || step.getEvent() == null) {
                    continue;
                }
                try {
                    DeserializingMessage event = io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry.markStored(
                            ClientUtils.setConsumerNamespace(
                            serializer.deserializeMessages(java.util.stream.Stream.of(step.getEvent()), EVENT).findFirst().orElseThrow(),
                            publicationNamespace));
                    localEventHandlers.handle(event).ifPresent(handled -> handled.getNow(null));
                } catch (Throwable e) {
                    org.slf4j.LoggerFactory.getLogger(DefaultModelRepository.class).error(
                            "Failed to locally handle Model event {}. Continuing..",
                            step.getEvent().getData().getType(), io.fluxzero.common.ObjectUtils.unwrapException(e));
                }
            }
        }

        private CompletableFuture<Void> processCommitResults(
                List<CommitModelsResult> results,
                List<Object> contexts) {
            if (results.size() != contexts.size()) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException(
                                "Model commit results and contexts must have equal sizes"));
            }
            List<Outcome> committed = new ArrayList<>(results.size());
            for (int index = 0; index < results.size(); index++) {
                Object context = contexts.get(index);
                if (context instanceof ObservedCommit observed) {
                    observed.observer().confirmed(observed.prepared().commit(), results.get(index));
                    context = observed.prepared();
                }
                if (!(context instanceof Outcome prepared)) {
                    return CompletableFuture.failedFuture(
                            new IllegalArgumentException(
                                    "Unexpected model commit completion context: "
                                    + context.getClass().getName()));
                }
                CommitModelsResult result = results.get(index);
                if (result.isAccepted()) {
                    committed.add(prepared.accepted(result));
                } else {
                    rejected(result);
                }
            }
            return committed.isEmpty()
                    ? CompletableFuture.completedFuture(null)
                    : processCommits(committed);
        }

        /**
         * Begins a batch for the supplied number of producers, or returns null if the event-store client does not
         * support batching.
         */
        public ModelCommitBatchingClient.ModelCommitBatch beginBatch(int producers) {
            return eventStoreClient instanceof ModelCommitBatchingClient batching
                    ? batching.beginModelCommitBatch(producers) : null;
        }

        /**
         * Begins a batch for independently ready commits, or returns null when that batching mode is unsupported.
         */
        public ModelCommitBatchingClient.ModelCommitBatch beginReadyBatch() {
            return eventStoreClient instanceof ModelCommitBatchingClient batching
                    ? batching.beginReadyModelCommitBatch() : null;
        }

        /** Keeps tracker fencing around the complete commit and retry lifecycle. */
        public CompletableFuture<Optional<CommitModelsResult>> trackLocalCommit(
                CommitAttempt attempt,
                DeserializingMessage message,
                boolean migration,
                Supplier<CompletableFuture<Optional<CommitModelsResult>>> operation) {
            return trackLocalCommit(attempt, message, migration, operation, () -> {
            });
        }

        /** Releases process-local commit ordering after cache/tracker publication and before optional Graph waiting. */
        public CompletableFuture<Optional<CommitModelsResult>> trackLocalCommit(
                CommitAttempt attempt,
                DeserializingMessage message,
                boolean migration,
                Supplier<CompletableFuture<Optional<CommitModelsResult>>> operation,
                Runnable afterCommit) {
            GraphProjectionCommit projections = graphProjections(attempt);
            CompletableFuture<Void> registrations = projections.roots().isEmpty()
                    ? COMPLETED_VOID
                    : CompletableFuture.allOf(
                            projections.roots().stream()
                                    .map(root -> DefaultModelRepository.this
                                            .registerGraphProjection(root.modelType(), false))
                                    .toArray(CompletableFuture[]::new));
            CompletableFuture<Optional<CommitModelsResult>> committed =
                    registrations == COMPLETED_VOID
                            ? trackLocalChanges(attempt, operation)
                            : registrations.thenCompose(message.captureContext().wrap(
                                    ignored -> trackLocalChanges(attempt, operation)));
            CompletableFuture<Optional<CommitModelsResult>> released =
                    committed.whenComplete((ignored, failure) -> afterCommit.run());
            return projections.awaitedTargets().isEmpty()
                    ? released
                    : released.thenCompose(result ->
                            awaitGraphProjections(projections.awaitedTargets(), result));
        }


        private CompletableFuture<Optional<CommitModelsResult>> trackLocalChanges(
                CommitAttempt attempt,
                Supplier<CompletableFuture<Optional<CommitModelsResult>>> operation) {
            List<String> modelIds = attempt.transitions().size() == 1
                    ? List.of(attempt.transitions().getFirst().modelId())
                    : attempt.transitions().stream()
                            .map(Change::modelId).distinct().toList();
            Runnable complete = DefaultModelRepository.this.beginLocalCommit(modelIds);
            try {
                return Objects.requireNonNull(
                                operation.get(), "Model repository commit operation returned null")
                        .whenComplete((ignored, failure) -> complete.run());
            } catch (Throwable failure) {
                complete.run();
                throw failure;
            }
        }

        private CompletableFuture<Optional<CommitModelsResult>> awaitGraphProjections(
                Map<Class<?>, Set<String>> projections,
                Optional<CommitModelsResult> commitResult) {
            if (commitResult.isEmpty() || commitResult.get().getUpdates().isEmpty()) {
                return CompletableFuture.completedFuture(commitResult);
            }
            CommitModelsResult result = commitResult.get();
            return DefaultModelRepository.this.awaitGraphProjections(
                            projections,
                            result.getUpdates().getFirst().getStateIndex(),
                            result.getUpdates().getLast().getStateIndex())
                    .thenApply(ignored -> commitResult);
        }

        private GraphProjectionCommit graphProjections(CommitAttempt attempt) {
            GraphProjectionCompletion consumer = null;
            LinkedHashSet<EntityMetadata.GraphProjectionRoot> definitions =
                    new LinkedHashSet<>();
            LinkedHashMap<Class<?>, LinkedHashSet<String>> awaited = new LinkedHashMap<>();
            for (Change change : attempt.transitions()) {
                List<EntityMetadata.GraphProjectionRoot> roots =
                        EntityMetadata.graphProjectionRoots(change.modelType(), modelTypes);
                if (roots.isEmpty()) {
                    continue;
                }
                definitions.addAll(roots);
                if (consumer == null) {
                    consumer = Tracker.current()
                            .map(Tracker::getConfiguration)
                            .map(configuration -> configuration.getGraphProjectionCompletion())
                            .orElse(GraphProjectionCompletion.DEFAULT);
                }
                for (EntityMetadata.GraphProjectionRoot root : roots) {
                    if (change.graphProjectionCompletion()
                            .orElse(consumer)
                            .orElse(root.projection().mode().completion())
                            .orElse(graphProjectionCompletion) == GraphProjectionCompletion.AWAIT) {
                        awaited.computeIfAbsent(
                                        root.modelType(), ignored -> new LinkedHashSet<>())
                                .add(change.modelId());
                    }
                }
            }
            return definitions.isEmpty()
                    ? GraphProjectionCommit.EMPTY
                    : new GraphProjectionCommit(
                            Set.copyOf(definitions),
                            awaited.entrySet().stream().collect(
                                    java.util.stream.Collectors.toUnmodifiableMap(
                                            Map.Entry::getKey,
                                            entry -> Set.copyOf(entry.getValue()))));
        }

        private record GraphProjectionCommit(
                Set<EntityMetadata.GraphProjectionRoot> roots,
                Map<Class<?>, Set<String>> awaitedTargets) {
            private static final GraphProjectionCommit EMPTY =
                    new GraphProjectionCommit(Set.of(), Map.of());
        }

        private CompletableFuture<Void> processCommits(
                List<Outcome> committed) {
            DefaultModelRepository.this.updateAfterCommit(committed);
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Prepares the wire commit and change correlation for an attempt using {@link ModelConflictPolicy#ACCEPT},
         * without submitting it.
         */
        public Outcome prepare(String commitId, CommitAttempt evaluation) {
            return prepare(commitId, evaluation, ModelConflictPolicy.ACCEPT);
        }

        /**
         * Prepares an ordinary, non-migration commit with the supplied conflict policy, without submitting it.
         */
        public Outcome prepare(
                String commitId,
                CommitAttempt evaluation,
                ModelConflictPolicy conflictPolicy) {
            return prepare(commitId, evaluation, conflictPolicy, false);
        }

        /**
         * Prepares a commit with the supplied conflict and migration policies, without treating its input as an
         * already stored event or submitting it.
         */
        public Outcome prepare(
                String commitId,
                CommitAttempt evaluation,
                ModelConflictPolicy conflictPolicy,
                boolean migration) {
            return prepare(commitId, evaluation, conflictPolicy, migration, false);
        }

        /**
         * Prepares the wire commit and change correlation using the supplied conflict, migration, and
         * existing-event policies, without submitting the commit.
         */
        public Outcome prepare(
                String commitId,
                CommitAttempt evaluation,
                ModelConflictPolicy conflictPolicy,
                boolean migration,
                boolean existingEvent) {
            return doPrepare(commitId, evaluation, conflictPolicy, migration, existingEvent,
                             evaluation.steps().isEmpty() ? EventCreationTime.now().value()
                                     : evaluation.steps().getFirst().message().getContext(EventCreationTime.class)
                                             .orElseGet(EventCreationTime::now).value(),
                             EventCause.current(), null);
        }

        private Outcome doPrepare(
                String commitId, CommitAttempt evaluation, ModelConflictPolicy conflictPolicy, boolean migration,
                boolean existingEvent, Instant eventCreationTime, EventCause eventCause, Outcome rebase) {
            if (protectedValueErasure) {
                return DataProtectionInterceptor.prepareModelEvents(() -> buildCommit(
                        commitId, evaluation, conflictPolicy, migration, existingEvent, eventCreationTime, eventCause, rebase));
            }
            return buildCommit(commitId, evaluation, conflictPolicy, migration, existingEvent, eventCreationTime,
                               eventCause, rebase);
        }

        private Outcome buildCommit(
                String commitId,
                CommitAttempt evaluation,
                ModelConflictPolicy conflictPolicy,
                boolean migration,
                boolean existingEvent,
                Instant eventCreationTime,
                EventCause eventCause,
                Outcome rebase) {
            Objects.requireNonNull(commitId, "commitId");
            if (commitId.isBlank()) {
                throw new IllegalArgumentException("Model commit ID must not be blank");
            }
            Objects.requireNonNull(evaluation, "evaluation");
            Objects.requireNonNull(conflictPolicy, "conflictPolicy");

            Map<String, List<Change>> graphPublications = new LinkedHashMap<>();
            Set<String> ordinaryEventIds = new java.util.HashSet<>();
            for (CommitAttempt.Step step : evaluation.steps()) {
                DeserializingMessage message = step.message();
                List<Change> transitions = step.changes().stream()
                        .peek(Change::validate)
                        .filter(Change::active)
                        .toList();
                if (transitions.isEmpty()) {
                    continue;
                }
                boolean direct = step.directMutation();
                String messageId = message.getMessageId();
                if (direct) {
                    List<Change> published = (message.getPayload() instanceof Graph<?> || existingEvent)
                            ? List.of()
                            : transitions.stream().filter(Change::publishEvent).toList();
                    if (!published.isEmpty()) {
                        graphPublications.computeIfAbsent(
                                messageId, ignored -> new ArrayList<>()).addAll(published);
                    }
                } else {
                    ordinaryEventIds.add(messageId);
                }
            }

            List<ModelCommitStep> protocolSteps = new ArrayList<>();
            boolean checkProtectedKeys = false;
            boolean hasDocumentProjections = false;
            Map<ModelCommitTarget, Change> preparedChanges = new IdentityHashMap<>();
            Map<String, Long> nextSequences = new LinkedHashMap<>();
            Set<String> cascadeRoots = evaluation.cascadeRootIds();
            Map<String, Integer> deletionSteps = cascadeRoots.isEmpty() ? Map.of() : new LinkedHashMap<>();
            Map<String, String> deletionSources = cascadeRoots.isEmpty() ? Map.of() : new LinkedHashMap<>();
            Map<String, Integer> publicationSteps = cascadeRoots.isEmpty() ? Map.of() : new LinkedHashMap<>();
            for (CommitAttempt.Step step : evaluation.steps()) {
                DeserializingMessage message = step.message();
                List<Change> transitions = step.changes().stream()
                        .filter(Change::active).map(change -> {
                            if (change.deadlines() != null) { return change; }
                            Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> retained = DeadlineMetadata.get(
                                    evaluation.deadlineOrigin(change.modelId()));
                            if (migration || existingEvent) {
                                retained = DeadlineMetadata.read(message.getMetadata(), change.modelId(), retained);
                            }
                            return retained.isEmpty() ? change : change.withDeadlines(retained);
                        }).toList();
                if (transitions.isEmpty()) {
                    continue;
                }
                boolean direct = step.directMutation();
                Instant eventTime = message.getMessageType() != EVENT
                                    || transitions.stream().anyMatch(Change::cascadedDeletion)
                        ? eventCreationTime : message.getTimestamp();
                List<Change> committedTransitions = direct
                        ? transitions.stream().map(transition -> transition.withEffects(
                                transition.storeEvent(), false, transition.updateState())).toList()
                        : transitions;
                List<Change> graphPublished = graphPublications.getOrDefault(
                        message.getMessageId(), List.of());
                if (direct && !graphPublished.isEmpty()
                    && !ordinaryEventIds.contains(message.getMessageId())) {
                    SerializedMessage publication = serialize(
                            message, commitId, protocolSteps.size(), false,
                            routingTarget(graphPublished, List.of()), eventTime, eventCause);
                    // A suppressed publication is simply not published; the direct mutation itself is unaffected.
                    if (publication != null) {
                        publication.setSource(source);
                        checkProtectedKeys |= publication.metadataContainsKey(DataProtectionInterceptor.METADATA_KEY);
                        publication = BinaryWire.prepareEnvelope(publication);
                        Change anchor = graphPublished.getFirst();
                        ModelCommitTarget publicationTarget = target(
                                anchor.withEffects(false, true, false), message,
                                anchor.beforeSequenceNumber(), false, migration, eventTime)
                                .toBuilder().expectedSequenceNumber(null).build();
                        protocolSteps.add(new ModelCommitStep(
                                publication, true, List.of(publicationTarget)));
                        if (!cascadeRoots.isEmpty()) {
                            publicationSteps.put(message.getMessageId(), protocolSteps.size() - 1);
                        }
                    }
                }
                Long existingEventIndex = existingEventIndex(message);
                boolean publishEvent = !direct
                                       && !existingEvent
                                       && existingEventIndex == null
                                       && (transitions.stream().anyMatch(Change::publishEvent)
                                           || !graphPublished.isEmpty());
                boolean eventRequired = existingEventIndex != null
                                        || publishEvent
                                        || committedTransitions.stream().anyMatch(Change::storeEvent);
                SerializedMessage event = !eventRequired ? null
                        : direct ? serializeDirectModelUpdate(
                                message, committedTransitions, commitId, protocolSteps.size(), eventCreationTime)
                        : serialize(
                                message, commitId, protocolSteps.size(),
                                transitions.stream().anyMatch(Change::cascadedDeletion),
                                routingTarget(transitions, graphPublished), eventTime, eventCause);
                if (event == null && eventRequired && !direct) {
                    // Only reachable for an update that was not intercepted before it was applied.
                    if (existingEventIndex != null || committedTransitions.stream().anyMatch(Change::storeEvent)) {
                        throw new IllegalStateException(
                                "A dispatch interceptor suppressed the event of Model update %s after it was applied"
                                        .formatted(message.getPayloadClass().getName()));
                    }
                    publishEvent = false;
                }
                if (event != null) {
                    checkProtectedKeys |= event.getIndex() != null
                                          || event.metadataContainsKey(DataProtectionInterceptor.METADATA_KEY);
                    event.setSource(source);
                    event = BinaryWire.prepareEnvelope(event);
                }
                Instant stateTime = event == null ? message.getTimestamp() : Instant.ofEpochMilli(event.getTimestamp());
                List<ModelCommitTarget> targets = new ArrayList<>(committedTransitions.size());
                for (Change transition : committedTransitions) {
                    ModelCommitTarget target = target(
                            transition, message, nextSequences,
                            cascadeRoots.contains(transition.modelId()),
                            migration, stateTime);
                    targets.add(target);
                    hasDocumentProjections |= target.getDocumentProjection() != null;
                    preparedChanges.put(target, transition);
                }
                if (event != null && event.getIndex() == null) {
                    Metadata reserved = DeadlineMetadata.strip(event.getMetadata())
                            .without(ModelEventMetadata.ALIAS_BINDINGS);
                    if (!step.aliasBindings().isEmpty()) {
                        reserved = reserved.with(ModelEventMetadata.ALIAS_BINDINGS,
                                io.fluxzero.common.serialization.JsonUtils.asJson(step.aliasBindings()));
                    }
                    for (Change change : committedTransitions) {
                        if (change.deadlines() != null) {
                            reserved = DeadlineMetadata.with(reserved, change.modelId(), change.deadlines());
                        }
                    }
                    event = BinaryWire.prepareEnvelope(event.withMetadata(reserved));
                }
                int protocolIndex = protocolSteps.size();
                protocolSteps.add(new ModelCommitStep(event, publishEvent, List.copyOf(targets)));
                if (!cascadeRoots.isEmpty()) {
                    if (!direct && !(message.getPayload() instanceof io.fluxzero.sdk.modeling.CascadedModelDeletion)) {
                        publicationSteps.put(message.getMessageId(), protocolIndex);
                    }
                    if (message.getPayload() instanceof io.fluxzero.sdk.modeling.CascadedModelDeletion cascade) {
                        int cause = cascade.parentIds().stream().map(id -> publicationSteps.getOrDefault(
                                        deletionSources.get(id), deletionSteps.get(id)))
                                .filter(Objects::nonNull).mapToInt(Integer::intValue).max().orElseThrow();
                        ModelCommitStep original = protocolSteps.get(cause);
                        if (original.getEvent() != null && original.getEvent().getIndex() == null) {
                            Metadata metadata = original.getEvent().getMetadata();
                            String previous = metadata.get(ModelEventMetadata.CASCADE_SUBSTEPS);
                            metadata = metadata.with(ModelEventMetadata.CASCADE_SUBSTEPS,
                                    previous == null ? Integer.toString(protocolIndex) : previous + "," + protocolIndex);
                            protocolSteps.set(cause, original.toBuilder().event(BinaryWire.prepareEnvelope(
                                    original.getEvent().withMetadata(metadata))).build());
                        }
                    } else {
                        for (Change change : transitions) {
                            if (cascadeRoots.contains(change.modelId()) && change.after() == null) {
                                deletionSteps.put(change.modelId(), protocolIndex);
                                deletionSources.put(change.modelId(), message.getMessageId());
                            }
                        }
                    }
                }
            }
            boolean possibleDuplicate = possibleDuplicate(evaluation, preparedChanges.values());
            if (protocolSteps.isEmpty()) {
                if (rebase != null) { throw changedRebaseShape(); }
                return new Outcome(null, preparedChanges, existingEvent, eventCreationTime, eventCause, currentFacts(false));
            }
            CommitModels commit = new CommitModels(
                    commitId, evaluation.commitReadStateIndex(), evaluation.readModelIds(conflictPolicy),
                    List.copyOf(protocolSteps), conflictPolicy, STORED,
                    possibleDuplicate, migration);
            var relationshipReads = evaluation.readRelationships(conflictPolicy);
            if (!relationshipReads.isEmpty()) {
                commit = new CommitModelsWithRelationships(commit, relationshipReads);
            }
            if (hasDocumentProjections) {
                commit = new CommitModelsWithDocumentProjections(commit);
            }
            var aliasReads = evaluation.readAliasIds(conflictPolicy);
            if (!aliasReads.isEmpty()) {
                commit = new CommitModelsWithAliasReads(commit, aliasReads);
            }
            if (evaluation.managesDeadlines()) {
                commit = new io.fluxzero.common.api.modeling.CommitModelsWithDeadlines(
                        commit, evaluation.deadlineUpdates());
            }
            if (!evaluation.identityReads().isEmpty()) {
                commit = new io.fluxzero.common.api.modeling.CommitModelsWithIdentityReads(commit, evaluation.identityReads());
            }
            if (migration) {
                commit = new io.fluxzero.common.api.modeling.CommitModelsWithLiveMigrationDocuments(commit);
            }
            evaluation.attachReadFacts(commit);
            // The producer switch controls new keys. Already managed references still require links on replay.
            if (checkProtectedKeys) {
                attachProtectedKeys(commit);
            }
            var outcome = new Outcome(commit, preparedChanges, existingEvent, eventCreationTime, eventCause, currentFacts(false));
            return rebase == null ? outcome : preserveShape(rebase, outcome);
        }

        // Interpret protected fields only in the SDK, after all serialized dispatch interceptors.
        private void attachProtectedKeys(CommitModels commit) {
            List<List<String>> keys = null;
            List<ModelCommitStep> steps = commit.getSubsteps();
            for (int i = 0; i < steps.size(); i++) {
                SerializedMessage event = originalEvent(steps.get(i).getEvent());
                List<String> references = DataProtectionInterceptor.managedKeys(event);
                if (references.isEmpty()) {
                    continue;
                }
                String owner = event.getMetadataValue(DataProtectionInterceptor.NAMESPACE_METADATA_KEY);
                if (owner == null || owner.isBlank() || !client.getEventStoreClient()
                        .sameProtectedNamespaceForWrite(owner, ClientUtils.protectedNamespace(client))) {
                    continue;
                }
                if (keys == null) {
                    if (!client.getEventStoreClient().supportsProtectedValueErasure()) {
                        throw new UnsupportedOperationException(
                                "Cannot commit managed protected values without event store support");
                    }
                    keys = new ArrayList<>(Collections.nCopies(steps.size(), List.of()));
                }
                keys.set(i, references);
            }
            if (keys != null) {
                commit.setProtectedValueKeys(keys);
            }
        }

        // Upcasting can replace event metadata. For a published event, use the original tracked envelope.
        private static SerializedMessage originalEvent(SerializedMessage event) {
            if (event == null || event.getIndex() == null) { return event; }
            Tracker tracker = Tracker.current.get();
            if (tracker == null || tracker.getMessageType() != EVENT || tracker.getMessageBatch() == null) {
                return event;
            }
            return tracker.originalMessage(event.getIndex(), event.getMessageId());
        }

        /**
         * Prepares an ACCEPT rebase with the original commit shape, delivery guarantee, duplicate flag, and
         * migration policy. Empty originals and incompatible shapes are rejected.
         */
        public Outcome prepareRebased(
                String commitId,
                Outcome original,
                CommitAttempt evaluation) {
            return prepareUpdated(commitId, original, evaluation, ModelConflictPolicy.ACCEPT);
        }

        /** Rebuilds all deadline metadata and effects without changing the original conflict or event policy. */
        public Outcome prepareDeadlineReevaluation(String commitId, Outcome original, CommitAttempt evaluation) {
            return prepareUpdated(commitId, original, evaluation, original.commit().getConflictPolicy());
        }

        /** Prepares a conflict retry while retaining the original event creation time and migration policy. */
        public Outcome prepareRetry(String commitId, Outcome original, CommitAttempt evaluation,
                                    ModelConflictPolicy policy) {
            return doPrepare(commitId, evaluation, policy, original.commit().isMigration(),
                             original.existingEvent, original.eventCreationTime, original.eventCause, null);
        }

        private Outcome prepareUpdated(String commitId, Outcome original, CommitAttempt evaluation,
                                       ModelConflictPolicy policy) {
            if (original.commit() == null) {
                throw new IllegalArgumentException(
                        "Cannot rebase an empty model commit");
            }
            return doPrepare(commitId, evaluation, policy, original.commit().isMigration(), original.existingEvent,
                             original.eventCreationTime, original.eventCause, original);
        }

        private Outcome preserveShape(Outcome original, Outcome rebased) {
            requireSameShape(original, rebased);
            CommitModels candidate = rebased.commit();
            CommitModels commit = new CommitModels(
                    candidate.getCommitId(), candidate.getReadStateIndex(),
                    candidate.getReadModelIds(), candidate.getSubsteps(),
                    candidate.getConflictPolicy(), original.commit().getGuarantee(),
                    original.commit().isPossibleDuplicate(),
                    original.commit().isMigration());
            if (!candidate.getReadRelationships().isEmpty()) {
                commit = new CommitModelsWithRelationships(
                        commit, candidate.getReadRelationships());
            }
            if (candidate instanceof CommitModelsWithDocumentProjections) {
                commit = new CommitModelsWithDocumentProjections(commit);
            }
            if (!candidate.getReadAliasIds().isEmpty()) {
                commit = new CommitModelsWithAliasReads(commit, candidate.getReadAliasIds());
            }
            if (!candidate.getDeadlineUpdates().isEmpty()) {
                commit = commit.withDeadlineUpdates(candidate.getDeadlineUpdates());
            }
            if (!candidate.getAliasObservations().isEmpty()) {
                commit = new io.fluxzero.common.api.modeling.CommitModelsWithIdentityReads(
                        commit, candidate.getAliasObservations());
            }
            if (candidate instanceof io.fluxzero.common.api.modeling.CommitModelsWithLiveMigrationDocuments) {
                commit = new io.fluxzero.common.api.modeling.CommitModelsWithLiveMigrationDocuments(commit);
            }
            if (!candidate.getProtectedValueKeys().isEmpty()) {
                commit.setProtectedValueKeys(candidate.getProtectedValueKeys());
            }
            commit.setReadModelStateIndices(candidate.getReadModelStateIndices());
            commit.setReadRelationshipStateIndices(candidate.getReadRelationshipStateIndices());
            return new Outcome(commit, rebased.changes, original.existingEvent, original.eventCreationTime,
                               original.eventCause, original.readUnit);
        }

        private static void requireSameShape(
                Outcome original,
                Outcome rebased) {
            List<ModelCommitStep> originalSteps = commandSteps(original), rebasedSteps = commandSteps(rebased);
            if (rebased.commit() == null || originalSteps.size() != rebasedSteps.size()) {
                throw changedRebaseShape();
            }
            for (int substep = 0;
                 substep < originalSteps.size();
                 substep++) {
                ModelCommitStep before = originalSteps.get(substep);
                ModelCommitStep after = rebasedSteps.get(substep);
                if (before.isPublishEvent() != after.isPublishEvent()
                    || before.getTargets().size() != after.getTargets().size()) {
                    throw changedRebaseShape();
                }
                for (int target = 0; target < before.getTargets().size(); target++) {
                    ModelCommitTarget left = before.getTargets().get(target);
                    ModelCommitTarget right = after.getTargets().get(target);
                    if (!left.getModelId().equals(right.getModelId())
                        || !Objects.equals(left.getModelType(), right.getModelType())
                        || left.isStoreEvent() != right.isStoreEvent()
                        || left.isUpdateState() != right.isUpdateState()) {
                        throw changedRebaseShape();
                    }
                }
            }
        }

        private static List<ModelCommitStep> commandSteps(Outcome outcome) {
            if (outcome.commit() == null) { return List.of(); }
            return outcome.commit().getSubsteps().stream().filter(step -> step.getTargets().stream().anyMatch(target -> {
                Change change = outcome.changes.get(target);
                return change == null || !change.deadlineOnly();
            })).toList();
        }

        private static IllegalStateException changedRebaseShape() {
            return new IllegalStateException(
                    "Apply-only rebase changed the model commit shape");
        }

        private ModelCommitTarget target(
                Change transition,
                DeserializingMessage message,
                Map<String, Long> nextSequences,
                boolean cascadeDelete,
                boolean migration,
                Instant eventTime) {
            return target(
                    transition,
                    message,
                    nextSequence(transition, nextSequences),
                    cascadeDelete, migration, eventTime);
        }

        private ModelCommitTarget target(
                Change transition,
                DeserializingMessage message,
                long nextSequence,
                boolean cascadeDelete,
                boolean migration,
                Instant eventTime) {
            Metadata modelMetadata = DeadlineMetadata.strip(message.getMetadata());
            if (transition.deadlines() != null) {
                modelMetadata = DeadlineMetadata.with(modelMetadata, transition.modelId(), transition.deadlines());
            }
            ModelDocumentMutation document = transition.updateState()
                    && (existingEventIndex(message) == null
                        || migration)
                    ? directDocument(
                            transition,
                            eventTime, modelMetadata, false)
                    : null;
            ModelDocumentMutation projection = null;
            RelationshipUpdate relationships = transition.updateState()
                    ? relationshipUpdate(transition)
                    : RelationshipUpdate.UNCHANGED;
            ModelSnapshotMutation snapshot = snapshot(
                    transition, nextSequence,
                    eventTime, modelMetadata);
            List<String> aliases = transition.updateState()
                    ? transition.metadata().aliases(transition.after())
                    : null;
            return new ModelCommitTarget(
                    transition.modelId(),
                    modelName(transition.modelType()),
                    transition.beforeSequenceNumber(),
                    transition.storeEvent(),
                    transition.updateState(),
                    transition.updateState()
                    && transition.after() == null,
                    cascadeDelete
                    && transition.updateState()
                    && transition.after() == null,
                    document,
                    projection,
                    snapshot,
                    relationships.update(),
                    relationships.relationships(),
                    aliases);
        }

        private SerializedMessage serialize(
                DeserializingMessage message,
                String commitId,
                int substep,
                boolean internalLifecycleEvent,
                String routingTarget,
                Instant eventTime,
                EventCause eventCause) {
            SerializedMessage source = message.getSerializedObject(serializer);
            io.fluxzero.sdk.common.Message logicalMessage =
                    message.toMessage();
            /*
             * The applied update is the event payload. Tracked commands already carry the
             * current, post-upcast serialized representation, while intercepted updates
             * lazily create that representation through getSerializedObject(). Reusing it
             * avoids serializing every automatic model update a second time. Only payload
             * data is shared: transport/tracking fields intentionally stay behind on the
             * command and event dispatch interceptors still receive an independent message.
             */
            // Crossing from a handled command (or schedule) into an event creates a new identity.
            // Commit/substep identity survives preparation, conflict reevaluation and redelivery; a fresh
            // random ID here would not. Keep the logical update untouched for evaluation and interceptors.
            String eventId = !internalLifecycleEvent && message.getMessageType() != EVENT
                    ? commitId + "$model-event-" + substep : logicalMessage.getMessageId();
            Long existingEventIndex = existingEventIndex(message);
            /*
             * An update that becomes an event passes dispatch interception like any other new event, with the
             * message that caused the commit as its trigger. An existing or internal event keeps its own metadata.
             */
            io.fluxzero.sdk.common.Message event = internalLifecycleEvent || existingEventIndex != null
                                                   || message.getMessageType() == EVENT
                    ? logicalMessage : message.getContext(InterceptedEvent.class)
                    .map(intercepted -> logicalMessage.withMetadata(intercepted.metadata()))
                    .orElseGet(() -> intercept(logicalMessage, message, eventId, eventTime, eventCause));
            if (event == null) {
                return null;
            }
            SerializedMessage candidate = new SerializedMessage(
                    event.getPayload() == logicalMessage.getPayload()
                            ? source.getData() : serializer.serialize(event.getPayload()),
                    event.getMetadata(),
                    eventId,
                    eventTime.toEpochMilli());
            if (existingEventIndex != null) {
                candidate.setIndex(existingEventIndex);
                return candidate;
            }
            SerializedMessage serialized = internalLifecycleEvent
                    ? candidate
                    : dispatchInterceptor.modifySerializedMessage(
                            candidate, message, EVENT, null, publicationNamespace);
            if (serialized == null) {
                throw new IllegalStateException(
                        "Serialized model event was suppressed after @Apply evaluation; "
                        + "logical event suppression must happen before model applies");
            }
            if (!internalLifecycleEvent && routingTarget != null && serialized.getSegment() == null
                && !MessageRoutingInterceptor.hasExplicitRouting(logicalMessage)) {
                serialized.setSegment(ConsistentHashing.computeSegment(routingTarget));
            }
            Metadata eventMetadata = serialized.getMetadata();
            if (eventMetadata.containsKey(ModelEventMetadata.CASCADE_SUBSTEPS)) {
                eventMetadata = eventMetadata.without(ModelEventMetadata.CASCADE_SUBSTEPS);
            }
            serialized.setMetadata(eventMetadata.with(
                    ModelEventMetadata.COMMIT_ID, commitId,
                    ModelEventMetadata.SUBSTEP, substep));
            return serialized;
        }

        /**
         * Passes an update that is about to be applied through event dispatch interception, with the message that
         * caused the commit as the current message. The intercepted metadata is retained on the returned update for
         * serialization. Returns {@code null} when an interceptor suppressed the event.
         */
        public DeserializingMessage interceptEvent(DeserializingMessage update) {
            io.fluxzero.sdk.common.Message intercepted = intercept(
                    update.toMessage(), update, update.getMessageId(), update.getTimestamp(), EventCause.current());
            if (intercepted == null) {
                return null;
            }
            Object payload = intercepted.getPayload();
            if (payload != update.getPayload()) {
                if (payload == null || payload.getClass() != update.getPayloadClass()) {
                    throw new IllegalStateException(
                            "A dispatch interceptor replaced Model update %s with %s; a replacement must have the "
                            + "same type".formatted(update.getPayloadClass().getName(),
                                                    payload == null ? null : payload.getClass().getName()));
                }
                update = update.withPayload(payload);
            }
            return update.putContext(InterceptedEvent.class, new InterceptedEvent(intercepted.getMetadata()));
        }

        private io.fluxzero.sdk.common.Message intercept(
                io.fluxzero.sdk.common.Message update, DeserializingMessage message, String eventId,
                Instant eventTime, EventCause eventCause) {
            DeserializingMessage cause = eventCause == null ? null : eventCause.message();
            io.fluxzero.sdk.common.Message event = new io.fluxzero.sdk.common.Message(
                    update.getPayload(), CorrelatingInterceptor.modelEventMetadata(update.getMetadata(), cause),
                    eventId, eventTime);
            return DeserializingMessage.withCurrent(
                    cause, () -> ModelEventDispatchInterceptor.intercept(
                            dispatchInterceptor, event, message, publicationNamespace));
        }

        private String routingTarget(List<Change> changes, List<Change> graphChanges) {
            if (!automaticModelRouting || changes.isEmpty()) {
                return null;
            }
            String modelId = changes.getFirst().modelId();
            for (Change change : changes) {
                if (!modelId.equals(change.modelId())) {
                    return null;
                }
            }
            for (Change change : graphChanges) {
                if (!modelId.equals(change.modelId())) {
                    return null;
                }
            }
            return modelId;
        }

        private static Long existingEventIndex(
                DeserializingMessage message) {
            return message.getMessageType() == EVENT
                   ? message.getIndex() : null;
        }

        private SerializedMessage serializeDirectModelUpdate(
                DeserializingMessage sourceMessage,
                List<Change> transitions,
                String commitId,
                int substep,
                Instant eventTime) {
            List<DirectModelUpdate.Target> targets = transitions.stream()
                    .filter(transition -> transition.storeEvent())
                    .map(transition -> new DirectModelUpdate.Target(
                            transition.modelId(),
                            transition.after() == null
                                    ? null
                                    : serializer.serialize(
                                            transition.after())))
                    .toList();
            if (targets.isEmpty()) {
                return null;
            }
            io.fluxzero.sdk.common.Message logical = sourceMessage.toMessage();
            DeserializingMessage direct = new DeserializingMessage(
                    new io.fluxzero.sdk.common.Message(
                            new DirectModelUpdate(targets),
                            logical.getMetadata(),
                            logical.getMessageId() + "$direct-model-update",
                            eventTime),
                    EVENT, null, serializer);
            return serialize(direct, commitId, substep, true, null, eventTime, null);
        }

        private static boolean possibleDuplicate(
                CommitAttempt evaluation,
                Collection<Change> changes) {
            Long sourceIndex = DeserializingMessage.getOptionally()
                    .map(DeserializingMessage::getIndex)
                    .orElse(null);
            if (sourceIndex == null
                || changes.stream().anyMatch(transition ->
                        !transition.storeEvent() || !transition.publishEvent())) {
                return true;
            }
            return evaluation.transitions().stream()
                    .map(Change::beforeLastEventIndex)
                    .filter(Objects::nonNull)
                    .anyMatch(index -> index >= sourceIndex);
        }

        private RelationshipUpdate relationshipUpdate(
                Change transition) {
            if (transition.after() == null) { return RelationshipUpdate.CLEARED; }
            EntityMetadata metadata = transition.metadata();
            if (metadata.parentReferences().isEmpty()) {
                return RelationshipUpdate.UNCHANGED;
            }
            List<ModelRelationship> before = metadata.parentRelationships(
                            transition.modelId(), transition.before()).stream()
                    .map(relationship -> relationship.asCommitRelationship(modelNamePrefix))
                    .toList();
            List<ModelRelationship> after = metadata.parentRelationships(
                            transition.modelId(), transition.after()).stream()
                    .map(relationship -> relationship.asCommitRelationship(modelNamePrefix))
                    .toList();
            boolean update = !before.equals(after);
            return new RelationshipUpdate(
                    update, update ? after : List.of());
        }

        private static long nextSequence(
                Change transition,
                Map<String, Long> nextSequences) {
            long previous = nextSequences.getOrDefault(
                    transition.modelId(),
                    transition.beforeSequenceNumber());
            long result = previous
                          + (transition.storeEvent()
                                     ? 1L : 0L);
            nextSequences.put(
                    transition.modelId(), result);
            return result;
        }

        private ModelSnapshotMutation snapshot(
                Change transition,
                long nextSequence,
                Instant timestamp, Metadata metadata) {
            EntityMetadata.RootConfiguration model = transition.configuration();
            EntityMetadata.SnapshotSettings snapshotSettings = model.snapshotSettings(false);
            if (snapshotSerializer == null
                || !model.eventSourced()
                || !transition.storeEvent()
                || transition.after() == null
                || !snapshotSettings.due(nextSequence, 1)) {
                return null;
            }
            return new ModelSnapshotMutation(
                    snapshotSerializer.serialize(
                            transition.after()),
                    timestamp.toEpochMilli(),
                    snapshotSettings.period(),
                    snapshotSettings.maxCount(),
                    metadata.withoutIf(k -> !k.startsWith(DeadlineMetadata.PREFIX)));
        }

        private ModelDocumentMutation directDocument(
                Change transition,
                Instant eventTimestamp,
                Metadata metadata,
                boolean projection) {
            EntityMetadata.RootConfiguration model = transition.configuration();
            String collection = projection
                    ? transition.metadata().configuredModelDocumentCollection(modelNamePrefix)
                    : documentCollection(transition);
            if (collection == null) {
                return null;
            }
            Object value = transition.after();
            if (value == null) {
                return new ModelDocumentMutation(collection, null);
            }
            Instant begin = parseTimeProperty(
                    blankToNull(model.timestampPath()), value, false, () -> eventTimestamp);
            Instant end = parseTimeProperty(
                    blankToNull(model.endPath()), value, true, () -> begin);
            SerializedDocument document = documentSerializer.toDocument(
                    value, transition.modelId(), collection,
                    begin, end, metadata);
            document = transition.metadata().isSearchable()
                    ? io.fluxzero.common.search.ModelSearchDocument.preserveSummary(document)
                    : document.withoutSearchIndexes();
            return new ModelDocumentMutation(collection, document);
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }

        private String documentCollection(Change transition) {
            return documentCollections.computeIfAbsent(
                    transition.metadata().type(),
                    ignored -> sourceCollection(transition.metadata()))
                    .orElse(null);
        }

        /** The metadata event dispatch interception produced for an update, kept with the update until it is stored. */
        private record InterceptedEvent(Metadata metadata) {
        }

        /**
         * The message whose handling caused a Model commit, recorded on an update that entered the Model pipeline
         * from application code. A handled message that is applied itself is its own cause and carries no record.
         *
         * @param message the handled message, or {@code null} when the update was applied outside message handling
         */
        public record EventCause(DeserializingMessage message) {
            /** Marks an update entering the Model pipeline with the message that is being handled right now. */
            public static DeserializingMessage mark(DeserializingMessage update) {
                DeserializingMessage current = DeserializingMessage.getCurrent();
                return update.putContext(EventCause.class, current == null ? new EventCause(null)
                        : current.getContext(EventCause.class).orElseGet(() -> new EventCause(current)));
            }

            /**
             * Returns the cause of the commit that is first prepared on this thread. Later preparations of the same
             * commit, such as a conflict retry, reuse this result.
             */
            static EventCause current() {
                DeserializingMessage current = DeserializingMessage.getCurrent();
                return current == null ? new EventCause(null)
                        : current.getContext(EventCause.class).orElseGet(() -> new EventCause(current));
            }
        }

        /** Internal lifecycle time shared by live evaluation and its independently created event envelopes. */
        public record EventCreationTime(Instant value) {
            /** Captures the application clock at millisecond precision. */
            public static EventCreationTime now() {
                return new EventCreationTime(Instant.ofEpochMilli(Fluxzero.currentTime().toEpochMilli()));
            }

            /** Retains source data and handling context without changing the incoming envelope. */
            public DeserializingMessage forEvaluation(DeserializingMessage source) {
                return new EvaluationMessage(source, this);
            }
        }

        private static final class EvaluationMessage extends DeserializingMessage {
            private final EventCreationTime creationTime;
            private io.fluxzero.sdk.common.Message logical;

            private EvaluationMessage(DeserializingMessage source, EventCreationTime creationTime) {
                super(source);
                this.creationTime = creationTime;
                putContext(EventCreationTime.class, creationTime);
            }

            @Override
            public Instant getTimestamp() { return creationTime.value(); }

            @Override
            public io.fluxzero.sdk.common.Message toMessage() {
                if (logical == null) { logical = super.toMessage().withTimestamp(getTimestamp()); }
                return logical;
            }

            @Override
            public DeserializingMessage withMetadata(Metadata metadata) {
                return creationTime.forEvaluation(super.withMetadata(metadata));
            }

            @Override
            public DeserializingMessage withPayload(Object payload) {
                return creationTime.forEvaluation(super.withPayload(payload));
            }

            @Override
            public DeserializingMessage withMessage(io.fluxzero.sdk.common.Message message) {
                return creationTime.forEvaluation(super.withMessage(message));
            }
        }

        /** The one repository-owned carrier from prepared request through authoritative accepted result. */
        public static final class Outcome {
            private final CommitModels commit;
            private final Map<ModelCommitTarget, Change> changes;
            private final CommitModelsResult result;
            private final List<CommittedRevision> revisions;
            private final boolean existingEvent;
            private final Instant eventCreationTime;
            private final EventCause eventCause;
            private final Map<String, ReadFact> readUnit;

            private Outcome(
                    CommitModels commit,
                    Map<ModelCommitTarget, Change> changes,
                    boolean existingEvent,
                    Instant eventCreationTime,
                    EventCause eventCause, Map<String, ReadFact> readUnit) {
                this(commit, changes, null, List.of(), existingEvent, eventCreationTime, eventCause, readUnit);
            }

            private Outcome(
                    CommitModels commit,
                    Map<ModelCommitTarget, Change> changes,
                    CommitModelsResult result,
                    List<CommittedRevision> revisions,
                    boolean existingEvent,
                    Instant eventCreationTime,
                    EventCause eventCause, Map<String, ReadFact> readUnit) {
                this.commit = commit;
                this.changes = new IdentityHashMap<>(Objects.requireNonNull(changes));
                this.result = result;
                this.revisions = revisions;
                this.existingEvent = existingEvent;
                this.eventCreationTime = eventCreationTime;
                this.eventCause = eventCause;
                this.readUnit = readUnit;
            }

            /**
             * Returns the prepared wire commit, or null when the attempt requires no commit.
             */
            public CommitModels commit() {
                return commit;
            }

            /**
             * Returns an unmodifiable view of the changes correlated with this outcome.
             */
            public Collection<Change> changes() {
                return Collections.unmodifiableCollection(changes.values());
            }

            /**
             * Returns whether any retained change represents a cascaded deletion.
             */
            public boolean hasCascadedDeletion() {
                return changes.values().stream().anyMatch(Change::cascadedDeletion);
            }

            /**
             * Returns the authoritative result attached to this outcome, or null before a result is attached.
             */
            public CommitModelsResult result() {
                return result;
            }

            Outcome accepted(CommitModelsResult accepted) {
                if (!accepted.isAccepted()) {
                    throw new IllegalArgumentException(
                            "A repository commit outcome requires an accepted result");
                }
                if (commit.getSubsteps().size() != accepted.getUpdates().size()) {
                    throw new IllegalStateException(
                            "Model commit returned a different number of substeps than requested");
                }
                List<CommittedRevision> revisions = new ArrayList<>();
                for (int substep = 0; substep < commit.getSubsteps().size(); substep++) {
                    ModelCommitStep requestStep = commit.getSubsteps().get(substep);
                    ModelUpdate resultStep = accepted.getUpdates().get(substep);
                    if (requestStep.getTargets().size() != resultStep.getTargets().size()) {
                        throw new IllegalStateException(
                                "Model commit returned a different number of targets than requested");
                    }
                    long timestamp = requestStep.getEvent() == null
                            ? System.currentTimeMillis()
                            : requestStep.getEvent().getTimestamp();
                    for (int target = 0; target < requestStep.getTargets().size(); target++) {
                        Change change = changes.get(requestStep.getTargets().get(target));
                        if (change != null && change.updateState()) {
                            revisions.add(new CommittedRevision(
                                    change, requestStep, resultStep,
                                    resultStep.getTargets().get(target), timestamp));
                        }
                    }
                }
                return new Outcome(
                        commit, changes, accepted, List.copyOf(revisions), existingEvent, eventCreationTime,
                        eventCause, readUnit);
            }

            /**
             * Fails the caller of this commit when storage accepted a creation of an event-sourced Model over state
             * that no stored event produced. A Model created from stored events has a complete history; an incomplete
             * one means storage held state for this identifier that the commit has now replaced.
             * <p>
             * The commit was accepted and is processed like any other before this check. Only its own caller fails,
             * not the other commits or requests whose results arrived together with this one.
             */
            void requireCreatedHistories(CommitModelsResult accepted) {
                int substeps = Math.min(commit.getSubsteps().size(), accepted.getUpdates().size());
                for (int substep = 0; substep < substeps; substep++) {
                    ModelCommitStep requestStep = commit.getSubsteps().get(substep);
                    List<ModelCommitTargetResult> resultTargets = accepted.getUpdates().get(substep).getTargets();
                    int targets = Math.min(requestStep.getTargets().size(), resultTargets.size());
                    for (int target = 0; target < targets; target++) {
                        Change change = changes.get(requestStep.getTargets().get(target));
                        if (change != null && change.storeEvent() && !change.existedBefore()
                            && change.configuration().eventSourced()
                            && !resultTargets.get(target).isHistoryComplete()) {
                            throw new EventSourcingException(
                                    ("Model '%s' of event-sourced type %s was created over state that storage already "
                                     + "held without stored events; that state has been replaced. This happens when "
                                     + "a type becomes event-sourced over existing document-only data. Migrate the "
                                     + "existing Models before creating them under the event-sourced type.")
                                            .formatted(requestStep.getTargets().get(target).getModelId(),
                                                       change.modelType().getName()));
                        }
                    }
                }
            }

            List<CommittedRevision> revisions() {
                return revisions;
            }

        }

        private record RelationshipUpdate(
                boolean update,
                List<ModelRelationship> relationships) {
            private static final RelationshipUpdate UNCHANGED =
                    new RelationshipUpdate(false, List.of());
            private static final RelationshipUpdate CLEARED =
                    new RelationshipUpdate(true, List.of());
        }
    }
}
