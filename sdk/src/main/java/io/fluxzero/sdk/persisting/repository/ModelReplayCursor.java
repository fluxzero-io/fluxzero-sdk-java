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

import io.fluxzero.common.api.modeling.GetModelReconstruction;
import io.fluxzero.common.api.modeling.ModelReconstructionLoader;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.GetModelGraphResult;
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelEventPayload;
import io.fluxzero.common.api.modeling.ModelEventStream;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.modeling.ModelRelationshipQueries;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.ServiceException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.UnknownTypeStrategy;
import io.fluxzero.sdk.modeling.CascadedModelDeletion;
import io.fluxzero.sdk.modeling.DirectModelUpdate;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityHelper;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Graphs;
import io.fluxzero.sdk.modeling.ImmutableModelRoot;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.modeling.ModelReducer;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelRoot;
import io.fluxzero.sdk.modeling.MutationPlan;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.InMemoryEventStore;
import io.fluxzero.sdk.persisting.eventsourcing.client.LocalEventStoreClient;

import io.fluxzero.sdk.scheduling.DeadlineMetadata;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.ObjectUtils.cpuParallelism;
import static io.fluxzero.common.ObjectUtils.inParallel;
import static io.fluxzero.common.ObjectUtils.runInParallel;

/**
 * Owns bounded model-stream reads and the reconstruction sessions that consume them.
 * <p>
 * Transport pages are released synchronously while a session retains only reusable model views, checkpoints and
 * compiled replay definitions. This keeps paging, boundary pinning and replay state under one lifecycle owner.
 */
final class ModelReplayCursor {

    private static final int COMMIT_ANCESTOR_MAX_DEPTH = 64;
    private static final int COMMIT_ANCESTOR_MAX_MODELS = 10_000;
    // A wider ancestry is read again on every use instead of being retained with its cache entry.
    private static final int RETAINED_ANCESTRY_MAX_EDGES = 32;
    static final int MAX_CURRENT_GRAPH_RECONSTRUCTION_ATTEMPTS = 8;
    private static final int MAX_DOCUMENT_REBASE_ATTEMPTS = 8;
    private static final long DOCUMENT_MATERIALIZATION_TIMEOUT_NANOS =
            5_000_000_000L;
    private static final long DOCUMENT_MATERIALIZATION_POLL_MILLIS = 50L;
    static final Settings DEFAULT_SETTINGS =
            new Settings(32_768, 131_072, 128, 64L * 1_024L * 1_024L);

    private final EventStoreClient eventStoreClient;
    /** Set once the store answered a relationship-period request with the relationships at its boundary only. */
    private volatile boolean relationshipPeriodsUnsupported;
    private final boolean primaryOnly;
    // Candidate identities only: every hit still validates the original spelling against storage.
    private final Map<String, AliasCandidate> aliasCandidates = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, AliasCandidate> eldest) {
                    return size() > 1_024;
                }
            });

    private record AliasCandidate(String modelId, Class<?> type, long observedThrough) {}

    private final ReadBatcher requestBatcher;
    private final boolean prefetchPages;
    private final Settings settings;
    private final Serializer serializer;
    private final EntityHelper entityHelper;
    private final MutationPlan.Compiler modelDefinitionCompiler;
    private final Cache modelCache;
    private final ModelSnapshotStore snapshotStore;
    private final DocumentReader documentReader;
    private final ModelRepository repository;
    private final EventBoundaryBarrier eventBoundaryBarrier;
    private final ModelTypeResolver modelTypeResolver;
    private UnaryOperator<DeserializingMessage> replayRestoration = UnaryOperator.identity();

    void configureReplayRestoration(UnaryOperator<DeserializingMessage> restoration) {
        this.replayRestoration = Objects.requireNonNull(restoration);
    }

    ModelReplayCursor(EventStoreClient eventStoreClient) {
        this(eventStoreClient, DEFAULT_SETTINGS);
    }

    ModelReplayCursor(EventStoreClient eventStoreClient, Settings settings) {
        this(eventStoreClient, settings, null, null, null, null, null, null, null,
             EventBoundaryBarrier.NONE, null);
    }

    ModelReplayCursor(
            EventStoreClient eventStoreClient,
            Settings settings,
            EventBoundaryBarrier eventBoundaryBarrier) {
        this(eventStoreClient, settings, null, null, null, null, null, null, null,
             eventBoundaryBarrier, null);
    }

    ModelReplayCursor(
            EventStoreClient eventStoreClient,
            Serializer serializer,
            EntityHelper entityHelper,
            MutationPlan.Compiler modelDefinitionCompiler,
            Cache modelCache,
            ModelSnapshotStore snapshotStore,
            DocumentReader documentReader,
            ModelRepository repository) {
        this(eventStoreClient, serializer, entityHelper, modelDefinitionCompiler, modelCache,
             snapshotStore, documentReader, repository, EventBoundaryBarrier.NONE, null);
    }

    ModelReplayCursor(
            EventStoreClient eventStoreClient,
            Serializer serializer,
            EntityHelper entityHelper,
            MutationPlan.Compiler modelDefinitionCompiler,
            Cache modelCache,
            ModelSnapshotStore snapshotStore,
            DocumentReader documentReader,
            ModelRepository repository,
            EventBoundaryBarrier eventBoundaryBarrier) {
        this(eventStoreClient, serializer, entityHelper, modelDefinitionCompiler, modelCache,
             snapshotStore, documentReader, repository, eventBoundaryBarrier, null);
    }

    ModelReplayCursor(
            EventStoreClient eventStoreClient,
            Serializer serializer,
            EntityHelper entityHelper,
            MutationPlan.Compiler modelDefinitionCompiler,
            Cache modelCache,
            ModelSnapshotStore snapshotStore,
            DocumentReader documentReader,
            ModelRepository repository,
            EventBoundaryBarrier eventBoundaryBarrier,
            ModelTypeResolver modelTypeResolver) {
        this(eventStoreClient, DEFAULT_SETTINGS, serializer, entityHelper, modelDefinitionCompiler,
             modelCache, snapshotStore, documentReader, repository, eventBoundaryBarrier,
             modelTypeResolver);
    }

    private ModelReplayCursor(
            EventStoreClient eventStoreClient,
            Settings settings,
            Serializer serializer,
            EntityHelper entityHelper,
            MutationPlan.Compiler modelDefinitionCompiler,
            Cache modelCache,
            ModelSnapshotStore snapshotStore,
            DocumentReader documentReader,
            ModelRepository repository,
            EventBoundaryBarrier eventBoundaryBarrier,
            ModelTypeResolver modelTypeResolver) {
        this(eventStoreClient, settings, serializer, entityHelper, modelDefinitionCompiler, modelCache, snapshotStore,
             documentReader, repository, eventBoundaryBarrier, modelTypeResolver, false);
    }

    private ModelReplayCursor(
            EventStoreClient eventStoreClient, Settings settings, Serializer serializer, EntityHelper entityHelper,
            MutationPlan.Compiler modelDefinitionCompiler, Cache modelCache, ModelSnapshotStore snapshotStore,
            DocumentReader documentReader, ModelRepository repository, EventBoundaryBarrier eventBoundaryBarrier,
            ModelTypeResolver modelTypeResolver, boolean primaryOnly) {
        this.primaryOnly = primaryOnly;
        this.eventStoreClient = Objects.requireNonNull(eventStoreClient, "eventStoreClient");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.eventBoundaryBarrier = Objects.requireNonNull(
                eventBoundaryBarrier, "eventBoundaryBarrier");
        this.requestBatcher = new ReadBatcher(
                eventStoreClient, this::getModelEvents,
                settings.maxStreamsPerRequest());
        this.prefetchPages = settings.prefetchPages()
                             && !(eventStoreClient instanceof LocalEventStoreClient
                                  || eventStoreClient instanceof InMemoryEventStore);
        this.serializer = serializer;
        this.entityHelper = entityHelper;
        this.modelDefinitionCompiler = modelDefinitionCompiler;
        this.modelCache = modelCache;
        this.snapshotStore = snapshotStore;
        this.documentReader = documentReader;
        this.repository = repository;
        this.modelTypeResolver = modelTypeResolver;
    }

    /** Independent batching lane for canonical mutation targets; shares metadata, projections and caches. */
    ModelReplayCursor primaryOnly() {
        return new ModelReplayCursor(eventStoreClient, settings, serializer, entityHelper,
                modelDefinitionCompiler, modelCache, snapshotStore, documentReader, repository,
                eventBoundaryBarrier, modelTypeResolver, true);
    }

    Session session() {
        return session(null);
    }

    private Session session(Map<String, Entity<?>> deferredCacheUpdates) {
        if (serializer == null || entityHelper == null || modelDefinitionCompiler == null
            || modelCache == null) {
            throw new EventSourcingException(
                    "Event-sourced model reconstruction requires a configured serializer and model entity helper");
        }
        return new Session(deferredCacheUpdates);
    }

    private GetModelEventsResult getModelEvents(GetModelEvents request) {
        GetModelEvents selected = primaryOnly ? new io.fluxzero.common.api.modeling.GetModelEventsByIdentity(
                request.getRequests(), request.getBoundary(), request.getMaxBytes(),
                io.fluxzero.common.api.modeling.GetModelEventsByIdentity.Selection.PRIMARY) : request;
        return readAtEventBoundary(
                request.getBoundary(),
                () -> eventStoreClient.getModelEvents(selected),
                GetModelEventsResult::isExactBoundary);
    }

    private GetModelGraphResult getModelGraph(GetModelGraph request) {
        return readAtEventBoundary(
                request.getBoundary(),
                () -> eventStoreClient.getModelGraph(request),
                response -> response.getEvents().isExactBoundary());
    }

    private <T> T readAtEventBoundary(
            ModelReadBoundary boundary,
            Supplier<T> reader,
            Predicate<T> exactBoundary) {
        T response;
        try {
            response = reader.get();
        } catch (Throwable failure) {
            if (readMoved(failure)) { CommitAttempt.noteMovedRead(); }
            throw failure;
        }
        if (!awaitMissingEventBoundary(
                boundary, exactBoundary.test(response))) {
            return response;
        }
        T retried = reader.get();
        requireExactEventBoundary(
                boundary, exactBoundary.test(retried));
        return retried;
    }

    private boolean awaitMissingEventBoundary(
            ModelReadBoundary boundary,
            boolean exactBoundary) {
        return !exactBoundary
               && boundary.eventIndex() != null
               && boundary.fallbackToCurrent()
               && eventBoundaryBarrier.await(boundary.eventIndex());
    }

    private static void requireExactEventBoundary(
            ModelReadBoundary boundary,
            boolean exactBoundary) {
        if (!exactBoundary) {
            throw new EventSourcingException(
                    "Published-event Model migration processed legacy event %d, but no Model state mapping is visible"
                            .formatted(boundary.eventIndex()));
        }
    }

    /**
     * Loads complete stored stream histories in bounded pages.
     *
     * @param modelIds      exact persisted model identities in deterministic order
     * @param maxStateIndex inclusive historical boundary, or {@code null} to pin the current boundary
     * @param pageConsumer  synchronous consumer that releases each page before the next is delivered; one following
     *                      transport page may be fetched concurrently and retained within the same configured bounds
     * @return the one state boundary shared by every delivered page
     */
    long load(
            List<String> modelIds,
            Long maxStateIndex,
            Consumer<ValidatedPage> pageConsumer) {
        LinkedHashMap<String, Long> cursors = new LinkedHashMap<>();
        validateIds(modelIds).forEach(modelId -> cursors.put(modelId, -1L));
        return load(cursors, maxStateIndex, pageConsumer).stateIndex();
    }

    /**
     * Loads stream suffixes after a caller-supplied sequence per model.
     * <p>
     * This is the cache/snapshot catch-up path: one request still pins all heads and suffixes to the same state
     * boundary, while already reconstructed prefixes are not transferred again.
     */
    LoadResult load(
            Map<String, Long> lastSequenceNumbers,
            Long maxStateIndex,
            Consumer<ValidatedPage> pageConsumer) {
        return load(lastSequenceNumbers, ModelReadBoundary.at(maxStateIndex), pageConsumer);
    }

    /**
     * Loads stream suffixes at either an explicit state boundary or the persisted state of one commit substep.
     * The commit boundary is resolved by the runtime in the first stream request and all following pages use the
     * returned state index.
     */
    LoadResult load(
            Map<String, Long> lastSequenceNumbers,
            ModelReadBoundary boundary,
            Consumer<ValidatedPage> pageConsumer) {
        return load(lastSequenceNumbers, boundary, pageConsumer, false, true);
    }

    private LoadResult load(
            Map<String, Long> lastSequenceNumbers,
            ModelReadBoundary boundary,
            Consumer<ValidatedPage> pageConsumer,
            boolean headsOnly,
            boolean requireCompleteHistory) {
        return load(lastSequenceNumbers, boundary, pageConsumer, headsOnly, requireCompleteHistory, null);
    }

    private LoadResult load(Map<String, Long> lastSequenceNumbers, ModelReadBoundary boundary,
                            Consumer<ValidatedPage> pageConsumer, boolean headsOnly,
                            boolean requireCompleteHistory, HeadProbe probe) {
        Objects.requireNonNull(lastSequenceNumbers, "lastSequenceNumbers");
        Objects.requireNonNull(boundary, "boundary");
        Objects.requireNonNull(pageConsumer, "pageConsumer");
        return loadValidated(validateCursors(lastSequenceNumbers), boundary, pageConsumer,
                             headsOnly, requireCompleteHistory, probe);
    }

    private LoadResult loadOwnedCursors(LinkedHashMap<String, Long> cursors, ModelReadBoundary boundary,
                                        Consumer<ValidatedPage> pageConsumer, HeadProbe probe,
                                        BiPredicate<String, ModelHeadState> absentAlias) {
        Objects.requireNonNull(boundary, "boundary");
        Objects.requireNonNull(pageConsumer, "pageConsumer");
        cursors.forEach(ModelReplayCursor::validateCursor);
        return loadValidated(cursors, boundary, pageConsumer, false, true, probe, absentAlias);
    }

    // May mutate this private validated map; its owner must not reuse it after this call.
    // External load callers always supply a defensive copy.
    private LoadResult loadValidated(LinkedHashMap<String, Long> validatedCursors, ModelReadBoundary boundary,
                                     Consumer<ValidatedPage> pageConsumer, boolean headsOnly,
                                     boolean requireCompleteHistory, HeadProbe probe) {
        return loadValidated(validatedCursors, boundary, pageConsumer, headsOnly, requireCompleteHistory, probe, null);
    }

    private LoadResult loadValidated(LinkedHashMap<String, Long> validatedCursors, ModelReadBoundary boundary,
                                     Consumer<ValidatedPage> pageConsumer, boolean headsOnly,
                                     boolean requireCompleteHistory, HeadProbe probe,
                                     BiPredicate<String, ModelHeadState> absentAlias) {
        if (validatedCursors.isEmpty()) {
            GetModelEventsResult response = getModelEvents(
                    new GetModelEvents(
                            List.of(), boundary,
                            settings.maxPayloadBytes()));
            validateBoundary(response, boundary.stateIndex());
            pageConsumer.accept(validatePage(
                    response, List.of(), validatedCursors,
                    new LinkedHashMap<>(), 0,
                    settings.maxPayloadBytes(), requireCompleteHistory));
            return new LoadResult(response.getStateIndex(), Map.of());
        }

        int maxStreamsPerChunk = headsOnly
                ? settings.maxStreamsPerRequest()
                : Math.min(settings.maxStreamsPerRequest(), settings.maxMembershipsPerRequest());
        if (validatedCursors.size() <= maxStreamsPerChunk) {
            return loadChunk(validatedCursors, boundary, pageConsumer, headsOnly, requireCompleteHistory, probe, absentAlias);
        }
        List<String> ids = List.copyOf(validatedCursors.keySet());
        ModelReadBoundary pinned = boundary;
        LinkedHashMap<String, ModelHeadState> heads = new LinkedHashMap<>();
        for (int offset = 0; offset < ids.size(); offset += maxStreamsPerChunk) {
            int until = Math.min(ids.size(), offset + maxStreamsPerChunk);
            List<String> chunkIds = ids.subList(offset, until);
            LinkedHashMap<String, Long> chunkCursors = new LinkedHashMap<>();
            chunkIds.forEach(modelId -> chunkCursors.put(modelId, validatedCursors.get(modelId)));
            LoadResult chunk = loadChunk(
                    chunkCursors, pinned,
                    pageConsumer, headsOnly, requireCompleteHistory, probe, absentAlias);
            pinned = ModelReadBoundary.state(chunk.stateIndex(), false);
            heads.putAll(chunk.heads());
        }
        return new LoadResult(pinned.stateIndex(), heads);
    }

    /**
     * Loads only model heads while pinning the same boundary across every request chunk.
     * <p>
     * This supports metadata and alias resolution without transferring event membership or payload.
     */
    LoadResult loadHeads(
            List<String> modelIds,
            ModelReadBoundary boundary) {
        return loadHeads(modelIds, boundary, false);
    }

    private LoadResult loadHeads(
            List<String> modelIds,
            ModelReadBoundary boundary,
            boolean requireCompleteHistory) {
        return loadHeads(modelIds, boundary, requireCompleteHistory, null);
    }

    private LoadResult loadHeads(List<String> modelIds, ModelReadBoundary boundary,
                                 boolean requireCompleteHistory, HeadProbe probe) {
        return loadHeads(modelIds, boundary, requireCompleteHistory, probe, null);
    }

    private LoadResult loadHeads(List<String> modelIds, ModelReadBoundary boundary,
                                 boolean requireCompleteHistory, HeadProbe probe,
                                 BiPredicate<String, ModelHeadState> absentAlias) {
        Objects.requireNonNull(boundary, "boundary");
        List<String> ids = validateIds(modelIds);
        LinkedHashMap<String, Long> cursors = new LinkedHashMap<>();
        ids.forEach(id -> cursors.put(id, -1L));
        return loadValidated(
                cursors, boundary, ignored -> {
                }, true, requireCompleteHistory, probe, absentAlias);
    }

    private LoadResult loadChunk(
            LinkedHashMap<String, Long> cursors,
            ModelReadBoundary boundary,
            Consumer<ValidatedPage> pageConsumer,
            boolean headsOnly,
            boolean requireCompleteHistory, HeadProbe probe, BiPredicate<String, ModelHeadState> absentAlias) {
        // This is already a private validated/chunk-local copy of the original caller's cursors.
        LinkedHashMap<String, ModelHeadState> heads = new LinkedHashMap<>();
        ModelReadBoundary pinned = boundary;
        PageRequest pageRequest = nextPageRequest(
                cursors, heads, pinned, headsOnly);
        CompletableFuture<GetModelEventsResult> prefetched = null;

        while (pageRequest != null) {
            GetModelEventsResult response = prefetched == null
                    ? readPage(pageRequest, probe) : await(prefetched);
            long responseStateIndex = validateBoundary(
                    response, pinned.stateIndex());
            pinned = ModelReadBoundary.state(responseStateIndex, false);

            ValidatedPage page = validatePage(
                    response, pageRequest.active(), cursors, heads,
                    pageRequest.perStreamLimit(),
                    settings.maxPayloadBytes(), requireCompleteHistory, absentAlias);
            if (headsOnly) {
                pageConsumer.accept(page);
                return new LoadResult(responseStateIndex, heads);
            }
            PageRequest next = nextPageRequest(
                    cursors, heads, pinned, false);
            if (page.advanced() == 0 && next != null) {
                throw invalid(
                        "Model event page made no progress at state index "
                        + pinned.stateIndex());
            }
            CompletableFuture<GetModelEventsResult> nextPage = next == null || !prefetchPages
                    ? null : requestBatcher.getAsync(next.request());
            try {
                pageConsumer.accept(page);
            } catch (RuntimeException | Error failure) {
                if (nextPage != null) {
                    nextPage.cancel(true);
                }
                throw failure;
            }
            pageRequest = next;
            prefetched = nextPage;
        }
        return new LoadResult(
                Objects.requireNonNull(pinned.stateIndex()), heads);
    }

    /** Invocation-local head evidence or a supplied first page, usable only at the returned boundary. */
    static final class HeadProbe {
        final String id;
        private LoadResult result;
        private GetModelEventsResult initialPage;

        HeadProbe(String id) { this.id = id; }

        HeadProbe(GetModelEventsResult initialPage) {
            this.id = "";
            this.initialPage = initialPage;
        }
    }

    private GetModelEventsResult readPage(PageRequest page, HeadProbe probe) {
        if (probe == null) { return requestBatcher.get(page.request()); }
        return readProbedPage(page, probe);
    }

    private GetModelEventsResult readProbedPage(PageRequest page, HeadProbe probe) {
        if (probe.initialPage != null) {
            GetModelEventsResult response = probe.initialPage;
            probe.initialPage = null;
            return response;
        }
        GetModelEvents request = page.request();
        if (probe.id.isBlank() || probe.result != null || page.active().contains(probe.id)
            || request.getRequests().size() >= settings.maxStreamsPerRequest()) {
            return requestBatcher.get(request);
        }
        List<ModelEventStreamRequest> requests = new ArrayList<>(request.getRequests());
        requests.add(new ModelEventStreamRequest(probe.id, -1L, 0));
        GetModelEventsResult response = requestBatcher.get(
                new GetModelEvents(requests, request.getBoundary(), request.getMaxBytes()));
        validateBoundary(response, request.getBoundary().stateIndex());
        if (response.getStreams().size() != requests.size()) {
            throw invalid("Model event response has unexpected stream count for fallback head probe");
        }
        Map<String, ModelHeadState> heads = new LinkedHashMap<>();
        // Validate the head separately: an unrelated Model may have incomplete history. It must not
        // transfer memberships, deserialize payloads, or become a reconstruction/cache target.
        validatePage(new GetModelEventsResult(response.getRequestId(), response.getStateIndex(),
                                              response.isExactBoundary(), List.of(),
                                              List.of(response.getStreams().getLast())),
                     List.of(probe.id), new LinkedHashMap<>(Map.of(probe.id, -1L)), heads, 0, 0, false);
        probe.result = new LoadResult(response.getStateIndex(), heads);
        return new GetModelEventsResult(response.getRequestId(), response.getStateIndex(), response.isExactBoundary(),
                                        response.getPayloads(), response.getStreams().subList(0, requests.size() - 1));
    }

    private PageRequest nextPageRequest(
            Map<String, Long> cursors,
            Map<String, ModelHeadState> heads,
            ModelReadBoundary boundary,
            boolean headsOnly) {
        List<String> active = null;
        for (Map.Entry<String, Long> entry : cursors.entrySet()) {
            ModelHeadState head = heads.get(entry.getKey());
            if (head == null ? !heads.containsKey(entry.getKey()) : entry.getValue() < head.getSequenceNumber()) {
                if (active == null) {
                    // Late pages may contain one remaining stream in a large original chunk.
                    active = new ArrayList<>(Math.min(16, cursors.size()));
                }
                active.add(entry.getKey());
            }
        }
        if (active == null) {
            return null;
        }
        int perStreamLimit = headsOnly ? 0 : Math.min(
                settings.maxMembershipsPerStream(),
                Math.max(1, settings.maxMembershipsPerRequest() / active.size()));
        List<ModelEventStreamRequest> requests = new ArrayList<>(active.size());
        for (String modelId : active) {
            requests.add(new ModelEventStreamRequest(modelId, cursors.get(modelId), perStreamLimit,
                    headsOnly && modelCache instanceof ModelCache cache && cache.hasDocumentVersion(modelId)));
        }
        return new PageRequest(
                active, perStreamLimit,
                new GetModelEvents(
                        List.copyOf(requests), boundary,
                        settings.maxPayloadBytes()));
    }

    private static GetModelEventsResult await(
            CompletableFuture<GetModelEventsResult> response) {
        try {
            return response.join();
        } catch (RuntimeException | Error failure) {
            throw io.fluxzero.common.ObjectUtils.rethrow(failure);
        }
    }

    private static List<String> validateIds(List<String> modelIds) {
        Objects.requireNonNull(modelIds, "modelIds");
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String modelId : modelIds) {
            if (modelId == null || modelId.isBlank()) {
                throw new IllegalArgumentException("Model ID must not be blank");
            }
            if (!unique.add(modelId)) {
                throw new IllegalArgumentException("Duplicate model ID " + modelId);
            }
        }
        return List.copyOf(unique);
    }

    private static LinkedHashMap<String, Long> validateCursors(
            Map<String, Long> lastSequenceNumbers) {
        LinkedHashMap<String, Long> result = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : lastSequenceNumbers.entrySet()) {
            String modelId = entry.getKey();
            Long sequenceNumber = entry.getValue();
            validateCursor(modelId, sequenceNumber);
            result.put(modelId, sequenceNumber);
        }
        return result;
    }

    private static void validateCursor(String modelId, Long sequenceNumber) {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("Model ID must not be blank");
        }
        if (sequenceNumber == null || sequenceNumber < -1L) {
            throw new IllegalArgumentException("Last model sequence number must be at least -1 for " + modelId);
        }
    }

    private static long validateBoundary(GetModelEventsResult response, Long expected) {
        if (response == null) {
            throw invalid("Model event store returned no response");
        }
        long stateIndex = response.getStateIndex();
        if (stateIndex < -1L) {
            throw invalid("Model event store returned invalid state index " + stateIndex);
        }
        if (expected != null && stateIndex != expected) {
            throw invalid(
                    "Model event store returned state index %d while reconstruction is pinned at %d"
                            .formatted(stateIndex, expected));
        }
        return stateIndex;
    }

    private static ValidatedPage validatePage(
            GetModelEventsResult response,
            List<String> requestedIds,
            Map<String, Long> cursors,
            Map<String, ModelHeadState> knownHeads,
            int perStreamLimit,
            long maxPayloadBytes,
            boolean requireCompleteHistory) {
        return validatePage(response, requestedIds, cursors, knownHeads, perStreamLimit, maxPayloadBytes,
                            requireCompleteHistory, null);
    }

    private static ValidatedPage validatePage(
            GetModelEventsResult response, List<String> requestedIds, Map<String, Long> cursors,
            Map<String, ModelHeadState> knownHeads, int perStreamLimit, long maxPayloadBytes,
            boolean requireCompleteHistory, BiPredicate<String, ModelHeadState> absentAlias) {
        PayloadLookup payloads = PayloadLookup.validate(
                Objects.requireNonNull(response.getPayloads(), "Model event payloads"),
                response.getStateIndex(), maxPayloadBytes);

        List<ModelEventStream> streams =
                Objects.requireNonNull(response.getStreams(), "Model event streams");
        if (streams.size() != requestedIds.size()) {
            throw invalid(
                    "Model event response contains %d streams for %d requests"
                            .formatted(streams.size(), requestedIds.size()));
        }
        boolean[] referencedPayloads = new boolean[payloads.size()];
        int advanced = 0;
        for (int i = 0; i < streams.size(); i++) {
            String requestedId = requestedIds.get(i);
            ModelEventStream stream = streams.get(i);
            if (stream == null || !requestedId.equals(stream.getModelId())) {
                throw invalid(
                        "Model event stream %d should be '%s' but was '%s'"
                                .formatted(i, requestedId, stream == null ? null : stream.getModelId()));
            }
            ModelHeadState head = stream.getHead();
            boolean absent = absentAlias != null && absentAlias.test(requestedId, head);
            long cursor = cursors.get(requestedId);
            boolean knownHead = knownHeads.containsKey(requestedId);
            ModelHeadState previousHead = knownHeads.get(requestedId);
            if (head != null) {
                if (knownHead && previousHead == null) {
                    throw invalid("Model head appeared while loading " + requestedId);
                }
                validateHead(
                        requestedId, head, response.getStateIndex(), previousHead,
                        requireCompleteHistory && !absent);
                if (cursor > head.getSequenceNumber()) {
                    throw invalid(
                            "Model stream '%s' starts after pinned head sequence %d"
                                    .formatted(requestedId, head.getSequenceNumber()));
                }
            } else if (knownHead && previousHead != null) {
                throw invalid("Model head disappeared while loading " + requestedId);
            }
            if (!knownHead) {
                // A foreign alias proves this primary write identity absent. Retain the original response for
                // protocol validation, but do not require or page through that unrelated owner's history.
                knownHeads.put(requestedId, absent ? null : head);
            }

            List<ModelEventMembership> memberships =
                    Objects.requireNonNull(stream.getMemberships(), "Model event memberships");
            if (memberships.size() > perStreamLimit) {
                throw invalid(
                        "Model stream '%s' returned %d memberships, exceeding requested limit %d"
                                .formatted(requestedId, memberships.size(), perStreamLimit));
            }
            for (ModelEventMembership membership : memberships) {
                if (membership == null) {
                    throw invalid("Model stream '" + requestedId + "' contains a null membership");
                }
                if (membership.getSequenceNumber() != cursor + 1L) {
                    throw invalid(
                            "Model stream '%s' returned sequence %d after %d"
                                    .formatted(requestedId, membership.getSequenceNumber(), cursor));
                }
                if (membership.getStateIndex() < 0L
                    || membership.getStateIndex() > response.getStateIndex()) {
                    throw invalid(
                            "Model stream '%s' has invalid membership state index %d"
                                    .formatted(requestedId, membership.getStateIndex()));
                }
                if (head != null && membership.getStateIndex() > head.getStateIndex()) {
                    throw invalid(
                            "Model stream '%s' has membership state %d beyond head state %d"
                                    .formatted(requestedId, membership.getStateIndex(), head.getStateIndex()));
                }
                int payloadOrdinal = payloads.ordinal(membership.getStateIndex());
                if (payloadOrdinal < 0) {
                    throw invalid(
                            "Model stream '%s' references missing payload at state index %d"
                                    .formatted(requestedId, membership.getStateIndex()));
                }
                if (membership.getReadStateIndex() < -1L
                    || membership.getReadStateIndex() >= membership.getStateIndex()) {
                    throw invalid(
                            "Model stream '%s' has invalid read state index %d at state %d"
                                    .formatted(requestedId, membership.getReadStateIndex(),
                                               membership.getStateIndex()));
                }
                if (membership.getCommitId() == null || membership.getCommitId().isBlank()
                    || membership.getSubstep() < 0) {
                    throw invalid("Model stream '" + requestedId + "' has invalid commit membership");
                }
                referencedPayloads[payloadOrdinal] = true;
                cursor = membership.getSequenceNumber();
                advanced++;
            }
            if (head != null && cursor > head.getSequenceNumber()) {
                throw invalid(
                        "Model stream '%s' advanced beyond head sequence %d"
                                .formatted(requestedId, head.getSequenceNumber()));
            }
            cursors.put(requestedId, cursor);
        }
        for (int index = 0; index < referencedPayloads.length; index++) {
            if (!referencedPayloads[index]) {
                throw invalid(
                        "Model event response contains unreferenced payload "
                        + payloads.stateIndex(index));
            }
        }
        return new ValidatedPage(response, payloads, advanced);
    }

    private static void validateHead(
            String requestedId,
            ModelHeadState head,
            long responseStateIndex,
            ModelHeadState previous,
            boolean requireCompleteHistory) {
        if (head.getModelId() == null
            || head.getModelId().isBlank()) {
            throw invalid(
                    "Model head for '%s' reports a blank resolved ID"
                            .formatted(requestedId));
        }
        if (requireCompleteHistory && !head.isHistoryComplete()) {
            throw invalid(
                    "Model '%s' cannot be reconstructed at state index %d because its stored history is incomplete"
                            .formatted(requestedId, responseStateIndex));
        }
        long minimumSequence = requireCompleteHistory ? 0L : -1L;
        if (head.getSequenceNumber() < minimumSequence
            || head.getStateIndex() < 0L
            || head.getStateIndex() > responseStateIndex) {
            throw invalid("Model head for '" + requestedId + "' contains invalid positions");
        }
        if (previous != null && !previous.equals(head)) {
            throw invalid("Model head changed while loading " + requestedId);
        }
    }

    private static long addSaturated(long left, long right) {
        return right > Long.MAX_VALUE - left ? Long.MAX_VALUE : left + right;
    }

    private static EventSourcingException invalid(String message) {
        return new EventSourcingException(message);
    }

    /**
     * Resolves direct, collection and dependency targets at one replay boundary.
     *
     * <p>Event streams, documents, cache proofs, aliases and ancestor projections all converge here. The caller may
     * supply batch-local ancestor values, but this reconstruction owner never discovers or stores batch state.</p>
     */
    CommitAttempt context(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor,
            ModelCacheTracker cacheTracker,
            boolean requireBoundary) {
        return context(
                resolution, boundary, stagedValues, pendingAncestor,
                cacheTracker, requireBoundary, false);
    }

    CommitAttempt context(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor,
            ModelCacheTracker cacheTracker,
            boolean requireBoundary,
            boolean migration) {
        return context(
                resolution, boundary, stagedValues, pendingAncestor,
                cacheTracker, requireBoundary, migration, false);
    }

    CommitAttempt context(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor,
            ModelCacheTracker cacheTracker,
            boolean requireBoundary,
            boolean migration,
            boolean advanceIncompleteDocumentBoundary) {
        if (!advanceIncompleteDocumentBoundary) {
            return contextAtBoundary(
                    resolution, boundary, stagedValues, pendingAncestor,
                    cacheTracker, requireBoundary, migration);
        }
        ModelReadBoundary candidate = boundary;
        long provenMaterializedBoundary = -1L;
        for (int attempt = 0;
             attempt < MAX_DOCUMENT_REBASE_ATTEMPTS;
             attempt++) {
            try {
                return contextAtBoundary(
                        resolution, candidate, stagedValues, pendingAncestor,
                        cacheTracker, requireBoundary, migration);
            } catch (IncompleteDocumentBoundaryException failure) {
                Long previous = candidate.stateIndex();
                if (previous == null
                    || failure.stateIndex < previous
                    || attempt + 1 >= MAX_DOCUMENT_REBASE_ATTEMPTS) {
                    throw failure;
                }
                if (failure.stateIndex == previous) {
                    if (provenMaterializedBoundary >= previous) {
                        throw failure;
                    }
                    provenMaterializedBoundary = awaitMaterializedBoundary(
                            previous);
                    if (provenMaterializedBoundary < previous) {
                        throw failure;
                    }
                } else {
                    candidate = ModelReadBoundary.state(
                            failure.stateIndex, false);
                    provenMaterializedBoundary = -1L;
                }
            }
        }
        throw new IllegalStateException("Unreachable document boundary retry state");
    }

    private long awaitMaterializedBoundary(
            long requiredStateIndex) {
        long deadline = System.nanoTime()
                        + DOCUMENT_MATERIALIZATION_TIMEOUT_NANOS;
        long cursor = requiredStateIndex;
        TrackModelUpdatesResult position = eventStoreClient.trackModelUpdates(
                new TrackModelUpdates(cursor, 1, 0L)).join();
        while (position.getMaterializedStateIndex() < requiredStateIndex) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                return position.getMaterializedStateIndex();
            }
            cursor = Math.max(cursor, position.getCurrentStateIndex());
            long waitMillis = Math.max(
                    1L, Math.min(
                            DOCUMENT_MATERIALIZATION_POLL_MILLIS,
                            remainingNanos / 1_000_000L));
            position = eventStoreClient.trackModelUpdates(
                    new TrackModelUpdates(cursor, 1, waitMillis)).join();
        }
        return position.getMaterializedStateIndex();
    }

    /** Loads one authoritative document, deferring its namespace proof until a dependency is requested. */
    CommitAttempt deferredDocumentContext(MutationPlan.Resolution resolution) {
        MutationPlan.ResolvedModel target = resolution.models().getFirst();
        DocumentVersion document = documentReader.load(target.modelId(), target.modelType(), false);
        long initialBoundary = document.head() == null ? -1L : document.head().getStateIndex();
        CommitAttempt context = CommitAttempt.create(
                        initialBoundary, resolution, Map.of(target.modelId(), document.entity()))
                .withDeferredBoundary(() -> {
                    LoadResult current = loadHeads(List.of(target.modelId()), ModelReadBoundary.current());
                    ModelHeadState head = current.heads().get(target.modelId());
                    // A deferred target declares no alias, so a head of another ID is an alias of another Model.
                    // It does not occupy this ID: the absent document stands, as in the eager preparation.
                    boolean aliasOfAnotherModel = head != null && document.head() == null
                            && !target.modelId().equals(head.getModelId());
                    if (!aliasOfAnotherModel && !Objects.equals(head, document.head())) {
                        throw new CommitAttempt.ReadBoundaryConflict(target.modelId(), current.stateIndex());
                    }
                    return current.stateIndex();
                });
        return document.head() == null ? context.verifyAbsenceOnRejection() : context;
    }

    /**
     * Prepares a Model that is assumed not to exist, without reading it. The commit asserts its absence; any further
     * read of the same evaluation first verifies it against storage. {@code boundary} is a state this instance has
     * already observed: the stored event records it as the state its own reads are replayed at.
     */
    CommitAttempt assumedAbsentContext(MutationPlan.ResolvedModel target, long boundary) {
        return CommitAttempt.createSingle(boundary, target.modelId(), target.modelType(), target.access(),
                        target.sourceProperties(), session().empty(target))
                .withDeferredBoundary(() -> {
                    LoadResult current = loadHeads(List.of(target.modelId()), ModelReadBoundary.current());
                    if (current.heads().get(target.modelId()) != null) {
                        throw new CommitAttempt.ReadBoundaryConflict(target.modelId(), current.stateIndex());
                    }
                    return current.stateIndex();
                });
    }

    /** Establishes a namespace boundary and validates current values before mutation evaluation begins. */
    CommitAttempt contextAtStorage(MutationPlan.Resolution resolution, Map<String, Object> stagedValues,
                                    Function<String, Entity<?>> pendingAncestor, ModelCacheTracker cacheTracker) {
        for (int attempt = 0; attempt < MAX_DOCUMENT_REBASE_ATTEMPTS; attempt++) {
            try {
                return contextAtBoundary(resolution, ModelReadBoundary.current(), stagedValues, pendingAncestor,
                                         cacheTracker, true, false, true);
            } catch (DocumentPreparationMovedException failure) {
                if (attempt + 1 == MAX_DOCUMENT_REBASE_ATTEMPTS) {
                    throw new EventSourcingException("Current document mutation context remained unstable after "
                            + MAX_DOCUMENT_REBASE_ATTEMPTS + " attempts", failure);
                }
            }
        }
        throw new IllegalStateException("Unreachable document context retry state");
    }

    private CommitAttempt contextAtBoundary(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor,
            ModelCacheTracker cacheTracker,
            boolean requireBoundary,
            boolean migration) {
        return contextAtBoundary(resolution, boundary, stagedValues, pendingAncestor, cacheTracker,
                                 requireBoundary, migration, false);
    }

    private CommitAttempt contextAtBoundary(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                             Map<String, Object> stagedValues,
                                             Function<String, Entity<?>> pendingAncestor, ModelCacheTracker cacheTracker,
                                             boolean requireBoundary, boolean migration, boolean forceStorageBoundary) {
        return contextAtBoundary(resolution, boundary, stagedValues, pendingAncestor, cacheTracker,
                                 requireBoundary, migration, forceStorageBoundary, null);
    }

    CommitAttempt contextWithHeadProbe(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                       ModelCacheTracker cacheTracker, boolean requireBoundary, HeadProbe probe) {
        boolean storedTypes = false;
        for (int attempt = 0; attempt < MAX_DOCUMENT_REBASE_ATTEMPTS; attempt++) {
            try {
                return contextAtBoundary(resolution, boundary, Map.of(), null, cacheTracker,
                        requireBoundary, false, false, probe, true);
            } catch (StoredSubtypeException failure) {
                MutationPlan.Resolution resolved = storedTypes ? resolution : withStoredTypes(resolution, boundary);
                if (resolved == resolution) { throw unresolved(failure); }
                resolution = resolved;
                storedTypes = true;
                attempt--;
            } catch (DocumentPreparationMovedException failure) {
                if (boundary.historical() || attempt + 1 == MAX_DOCUMENT_REBASE_ATTEMPTS) { throw failure; }
            }
        }
        throw new IllegalStateException("Unreachable abstract document context retry state");
    }

    private CommitAttempt contextAtBoundary(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                             Map<String, Object> stagedValues,
                                             Function<String, Entity<?>> pendingAncestor, ModelCacheTracker cacheTracker,
                                             boolean requireBoundary, boolean migration, boolean forceStorageBoundary,
                                             HeadProbe probe) {
        boolean storedWriteTypes = false;
        for (int attempt = 0; attempt < MAX_DOCUMENT_REBASE_ATTEMPTS; attempt++) {
            try {
                return contextAtBoundary(resolution, boundary, stagedValues, pendingAncestor, cacheTracker,
                        requireBoundary, migration, forceStorageBoundary, probe, false);
            } catch (StoredSubtypeException failure) {
                // A target declares a supertype of the stored Model. Prepare it once more for the stored type,
                // which is what replay and the cache hold. Only this failing case reads the heads.
                MutationPlan.Resolution resolved = storedWriteTypes ? resolution
                        : withStoredTypes(resolution, boundary);
                if (resolved == resolution) { throw unresolved(failure); }
                resolution = resolved;
                storedWriteTypes = true;
                attempt--;
            } catch (DocumentPreparationMovedException failure) {
                // A concrete DOCUMENT type can be discovered by an abstract current read. Select all types again
                // when its materialized value has moved; historical and mutation callers retain their own policy.
                if (forceStorageBoundary || boundary.historical() || attempt + 1 == MAX_DOCUMENT_REBASE_ATTEMPTS) {
                    throw failure;
                }
            }
        }
        throw new IllegalStateException("Unreachable abstract document context retry state");
    }

    private CommitAttempt contextAtBoundary(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                             Map<String, Object> stagedValues, Function<String, Entity<?>> pendingAncestor,
                                             ModelCacheTracker cacheTracker, boolean requireBoundary, boolean migration,
                                             boolean forceStorageBoundary, HeadProbe probe, boolean modelAliasRead) {
        Objects.requireNonNull(resolution, "resolution");
        Objects.requireNonNull(boundary, "boundary");
        Objects.requireNonNull(stagedValues, "stagedValues");
        boolean historicalBoundary = boundary.historical();
        if (!historicalBoundary
            && cacheTracker != null
            && resolution.models().stream().anyMatch(
                    target -> EntityMetadata.validate(target.modelType())
                            .rootConfiguration().orElseThrow().cached())) {
            cacheTracker.prepare();
        }

        Long ancestorStateIndex = null;
        ModelAncestorResolver.AncestorReads ancestorReads = null;
        Ancestry observedAncestry = null;
        String ancestryOwner = null;
        if (resolution.hasAncestorDependencies()) {
            boolean reusable = cacheTracker != null && !historicalBoundary && !migration && !forceStorageBoundary
                    && probe == null && stagedValues.isEmpty() && resolution.models().size() == 1
                    // An alias lookup owns no cache entry of its own and must establish its owner at storage.
                    && !EntityMetadata.validate(resolution.models().getFirst().modelType()).hasAliases();
            if (reusable) {
                CommitAttempt reused = reuseAncestry(resolution, pendingAncestor, cacheTracker);
                if (reused != null) {
                    return reused;
                }
                ancestryOwner = resolution.models().getFirst().modelId();
            }
            AncestorResult ancestors = resolveAncestors(
                    resolution, boundary, stagedValues, pendingAncestor);
            observedAncestry = ancestors.ancestry();
            resolution = ancestors.resolution();
            ancestorStateIndex = ancestors.stateIndex();
            ancestorReads = ancestors.reads();
            boundary = ModelReadBoundary.at(ancestorStateIndex);
        }

        boolean cacheAtReadBoundary = !boundary.historical();
        LoadResult resolvedTypes = null;
        Map<String, ModelCache.ReadToken> resolvedTypeReads = null;
        try {
        if (requiresStoredReadTypes(resolution.models())) {
            List<String> ids = resolution.models().stream().map(MutationPlan.ResolvedModel::modelId).toList();
            if (cacheAtReadBoundary && modelCache instanceof ModelCache guarded) {
                // The concrete configuration may enable caching even when its declared contract does not.
                resolvedTypeReads = guarded.beginReads(ids);
            }
            LoadResult heads = loadHeads(ids, boundary, false, probe);
            resolution = resolution.withResolvedModels(resolveStoredReadTypes(resolution.models(), heads.heads()));
            boundary = boundary.resolved(heads.stateIndex());
            resolvedTypes = heads;
            // Type selection and reconstruction must observe the same revision, including alias ownership.
            // Cascading assertion selection retains its declared contract in ModelReducer.CascadeChecks.
            forceStorageBoundary = true;
        }

        List<MutationPlan.ResolvedModel> replayTargets = new ArrayList<>();
        List<MutationPlan.ResolvedModel> documentTargets = new ArrayList<>();
        Map<String, ModelHeadState> incompleteHistoricalDocumentHeads = new LinkedHashMap<>();
        long historicalDocumentStateIndex = -1L;
        if (historicalBoundary) {
            List<MutationPlan.ResolvedModel> historicalDocuments = resolution.models().stream()
                    .filter(target -> !EntityMetadata.validate(target.modelType())
                            .rootConfiguration().orElseThrow().eventSourced())
                    .toList();
            if (!historicalDocuments.isEmpty()) {
                LoadResult heads = loadHeads(
                        historicalDocuments.stream()
                                .map(MutationPlan.ResolvedModel::modelId)
                                .toList(),
                        boundary);
                historicalDocumentStateIndex = heads.stateIndex();
                for (MutationPlan.ResolvedModel target : historicalDocuments) {
                    ModelHeadState head = heads.heads().get(target.modelId());
                    if (head != null
                        && !head.isHistoryComplete()
                        && target.modelId().equals(head.getModelId())) {
                        incompleteHistoricalDocumentHeads.put(target.modelId(), head);
                    }
                }
            }
        }
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            if (incompleteHistoricalDocumentHeads.containsKey(target.modelId())) {
                documentTargets.add(target);
            } else if (requiresReplay(target, historicalBoundary)) {
                replayTargets.add(target);
            } else {
                documentTargets.add(target);
            }
        }

        // A document's own revision is not the namespace snapshot: unrelated dependencies may be newer, and a
        // missing target has no revision at all. Observe all heads together without turning current document loads
        // into historical replay (DOCUMENT may still publish events that this application cannot deserialize).
        LoadResult currentDocumentHeads = resolvedTypes != null && !historicalBoundary && !documentTargets.isEmpty()
                ? resolvedTypes : forceStorageBoundary && !historicalBoundary && ancestorStateIndex == null
                && replayTargets.isEmpty() && !documentTargets.isEmpty()
                ? loadHeads(documentTargets.stream().map(MutationPlan.ResolvedModel::modelId).toList(), boundary)
                : null;
        Map<String, Entity<?>> loaded = new LinkedHashMap<>();
        long stateIndex;
        Map<String, ModelCache.Stamp> cachePublications = new LinkedHashMap<>();
        boolean cachedBoundary = false;
        if (replayTargets.isEmpty()) {
            CurrentProjection current = !forceStorageBoundary && !historicalBoundary && ancestorStateIndex == null
                    ? currentProjection(documentTargets, cacheTracker)
                    : null;
            if (current != null) {
                return CommitAttempt.create(
                        current.stateIndex(), resolution,
                        current.entities()).atCachedBoundary();
            }
            stateIndex = currentDocumentHeads != null ? currentDocumentHeads.stateIndex() : ancestorStateIndex == null
                    ? historicalDocumentStateIndex >= 0L
                            ? historicalDocumentStateIndex
                            : requireBoundary && documentTargets.isEmpty()
                                    ? load(Map.of(), boundary, ignored -> {
                                    }).stateIndex()
                                    : -1L
                    : ancestorStateIndex;
        } else {
            CurrentProjection current = !forceStorageBoundary && !historicalBoundary && ancestorStateIndex == null
                    ? currentProjection(replayTargets, cacheTracker)
                    : null;
            if (current == null) {
                MutationPlan.ResolvedModel only = replayTargets.size() == 1 ? replayTargets.getFirst() : null;
                ModelReadBoundary pinned = boundary;
                boolean aliasRead = modelAliasRead && !primaryOnly && !historicalBoundary && !migration
                        && !forceStorageBoundary && stagedValues.isEmpty() && pendingAncestor == null
                        && !resolution.hasAncestorDependencies() && documentTargets.isEmpty()
                        && only != null && only.access() == MutationPlan.Access.READ_ONLY
                        && modelCache instanceof ModelCache
                        && EntityMetadata.of(only.modelType()).hasAliases()
                        && EntityMetadata.of(only.modelType()).rootConfiguration().orElseThrow().cached();
                ReconstructionBatch batch = resolvedTypes != null
                        ? session().retryingStoredTypes().reconstructResolved(replayTargets, ReplayWindow.complete(boundary), cacheAtReadBoundary,
                                probe, resolvedTypes.heads(), resolvedTypeReads)
                        : aliasRead ? reconstructAliasRead(only, boundary, probe)
                        : observedAncestry != null && !historicalBoundary && !migration && probe == null
                        // The relationship read already returned these heads at its boundary. A resident
                        // revision that matches its head needs no events; only the others are read.
                        ? reuseRetained(replayTargets, observedAncestry.heads(), ancestorStateIndex, true,
                                missing -> session().retryingStoredTypes().reconstruct(missing, ReplayWindow.complete(pinned), false, null))
                        : session().retryingStoredTypes().reconstruct(replayTargets, ReplayWindow.complete(boundary), !boundary.historical(), probe);
                stateIndex = batch.stateIndex();
                loaded.putAll(batch.entities());
                cachePublications.putAll(batch.cachePublications());
                if (aliasRead) {
                    Entity<?> entity = batch.entities().get(only.modelId());
                    if (entity.isPresent() && !only.modelId().equals(entity.id().toString())) {
                        AliasCandidate next = new AliasCandidate(entity.id().toString(), only.modelType(), stateIndex);
                        aliasCandidates.compute(only.modelId(), (id, previous) -> previous != null
                                && previous.observedThrough() >= next.observedThrough() ? previous : next);
                    } else {
                        aliasCandidates.remove(only.modelId());
                    }
                }
            } else {
                stateIndex = current.stateIndex();
                loaded.putAll(current.entities());
                cachedBoundary = true;
            }
        }

        Long documentCacheBoundary = !historicalBoundary
                                     && cacheTracker != null
                                     && documentTargets.stream().anyMatch(
                target -> EntityMetadata.validate(target.modelType())
                        .rootConfiguration().orElseThrow().cached())
                ? cacheTracker.safeDocumentBoundary()
                : null;
        Map<String, ModelHeadState> documentHeads = new LinkedHashMap<>();
        for (MutationPlan.ResolvedModel target : documentTargets) {
            EntityMetadata metadata = EntityMetadata.validate(
                    target.modelType());
            ModelHeadState namespaceHead = currentDocumentHeads == null ? null
                    : currentDocumentHeads.heads().get(target.modelId());
            // An alias of another Model does not occupy the ID: a Model stored under it as its own ID shadows
            // the alias, as it does for an event-sourced target.
            boolean ownedByAlias = namespaceHead != null && !target.modelId().equals(namespaceHead.getModelId());
            if (!ownedByAlias) {
                // The document of this type can never match a head that another Model type owns. Refuse the write
                // as replay does, instead of retrying the preparation as if the document had moved.
                rejectWriteToOtherModelType(target, namespaceHead);
            }
            ModelCache.ReadToken readToken = documentCacheBoundary != null && modelCache instanceof ModelCache guarded
                    ? resolvedTypeReads == null ? guarded.beginRead(target.modelId())
                            : resolvedTypeReads.get(target.modelId()) : null;
            try {
            // A declared supertype has no document of its own: read the one of the stored concrete type.
            Class<?> storedType = namespaceHead == null || ownedByAlias ? null : storedSubtype(target, namespaceHead);
            DocumentVersion document = documentReader.load(
                    target.modelId(), storedType == null ? target.modelType() : storedType, migration);
            Entity<?> entity = document.entity();
            ModelHeadState historicalHead = incompleteHistoricalDocumentHeads.get(
                    target.modelId());
            if (historicalHead != null
                && !historicalHead.equals(document.head())) {
                if (document.head() != null
                    && document.head().getStateIndex() > stateIndex) {
                    throw new IncompleteDocumentBoundaryException(
                            target.modelId(), stateIndex,
                            document.head().getStateIndex(),
                            historicalHead, document.head());
                }
                throw new IncompleteDocumentBoundaryException(
                        target.modelId(), stateIndex, stateIndex,
                        historicalHead, document.head());
            }
            if (!primaryOnly && entity.isEmpty() && metadata.hasAliases()) {
                LoadResult alias = currentDocumentHeads != null ? currentDocumentHeads : loadHeads(
                        List.of(target.modelId()),
                        stateIndex < 0L ? boundary
                                : ModelReadBoundary.at(stateIndex));
                if (stateIndex < 0L) {
                    stateIndex = alias.stateIndex();
                }
                ModelHeadState head = alias.heads().get(target.modelId());
                String resolvedId = head == null
                        ? target.modelId() : head.getModelId();
                if (!resolvedId.equals(target.modelId()) && !aliasOfOtherModel(target, target.modelId(), head)) {
                    if (readToken != null) {
                        readToken.close();
                        readToken = resolvedTypeReads == null ? ((ModelCache) modelCache).beginRead(resolvedId)
                                : resolvedTypeReads.get(resolvedId);
                    }
                    document = documentReader.load(
                            resolvedId, target.modelType(), migration);
                    entity = document.entity();
                }
            }
            if (currentDocumentHeads != null
                && !(ownedByAlias && document.head() == null && otherModelType(target, namespaceHead))
                && !Objects.equals(currentDocumentHeads.heads().get(target.modelId()), document.head())) {
                ModelHeadState expected = currentDocumentHeads.heads().get(target.modelId());
                if (expected != null && (document.head() == null
                        || document.head().getStateIndex() < expected.getStateIndex())) {
                    // Materialization may lag the committed head. Retry all targets, not only this document.
                    if (awaitMaterializedBoundary(expected.getStateIndex()) < expected.getStateIndex()) {
                        throw new EventSourcingException("Document model '%s' did not materialize at state index %d"
                                .formatted(target.modelId(), expected.getStateIndex()));
                    }
                }
                throw new DocumentPreparationMovedException(target.modelId());
            }
            loaded.put(target.modelId(), entity);
            documentHeads.put(target.modelId(), document.head());
            if (metadata.rootConfiguration().orElseThrow().cached()
                && documentCacheBoundary != null) {
                String resolvedId = entity.isPresent() && entity.id() != null
                        ? entity.id().toString() : target.modelId();
                if (modelCache instanceof ModelCache guarded) {
                    ModelCache.Stamp stamp = readToken != null && readToken.forId(resolvedId)
                            ? guarded.publish(readToken, entity, documentCacheBoundary, document.head()) : null;
                    if (stamp != null) {
                        cachePublications.put(resolvedId, stamp);
                    }
                } else {
                    modelCache.put(resolvedId, entity);
                }
            }
            if (currentDocumentHeads == null && requireBoundary && replayTargets.isEmpty()
                && ancestorStateIndex == null
                && document.head() != null) {
                stateIndex = Math.max(stateIndex, document.head().getStateIndex());
            }
            } finally {
                if (readToken != null) {
                    readToken.close();
                }
            }
        }
        boolean writesEventSourcedModel = resolution.models().stream().anyMatch(
                target -> target.access().writes()
                          && EntityMetadata.validate(target.modelType())
                                  .rootConfiguration().orElseThrow().eventSourced());
        if (writesEventSourcedModel) {
            documentTargets.stream()
                    .filter(target -> target.access().reads())
                    .map(target -> documentHeads.get(target.modelId()))
                    .filter(Objects::nonNull)
                    .filter(head -> !head.isHistoryComplete())
                    .findFirst()
                    .ifPresent(head -> {
                        throw invalid(
                                "Model '%s' cannot be reconstructed at state index %d because its stored history is incomplete"
                                        .formatted(head.getModelId(), head.getStateIndex()));
                    });
        }
        if (!requireBoundary && replayTargets.isEmpty()
            && ancestorStateIndex == null && documentCacheBoundary != null) {
            stateIndex = documentCacheBoundary;
        }

        LinkedHashMap<String, Entity<?>> canonicalLoaded = new LinkedHashMap<>(loaded.size());
        List<MutationPlan.ResolvedModel> canonicalTargets =
                new ArrayList<>(resolution.models().size());
        boolean aliasesResolved = false;
        Map<String, String> aliasReads = null;
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            Entity<?> entity = loaded.get(target.modelId());
            String resolvedId = entity != null && entity.isPresent() && entity.id() != null
                    ? entity.id().toString() : target.modelId();
            if (!primaryOnly && !target.access().writes() && (!resolvedId.equals(target.modelId())
                    || entity != null && entity.isEmpty() && EntityMetadata.of(target.modelType()).hasAliases())) {
                if (aliasReads == null) { aliasReads = new LinkedHashMap<>(); }
                aliasReads.put(target.modelId(), resolvedId);
            }
            if (!resolvedId.equals(target.modelId())) {
                if (target.access().writes()) {
                    throw new EventSourcingException(
                            "Writable model target '%s' resolved through alias to '%s'"
                                    .formatted(target.modelId(), resolvedId));
                }
                aliasesResolved = true;
                target = new MutationPlan.ResolvedModel(
                        resolvedId, target.modelType(), target.access(), target.sourceProperties());
            }
            if (canonicalLoaded.put(resolvedId, entity) != null) {
                throw new EventSourcingException(
                        "Multiple requested model IDs resolve to " + resolvedId);
            }
            canonicalTargets.add(target);
        }
        if (aliasesResolved) {
            resolution = resolution.withResolvedModels(canonicalTargets);
            loaded = canonicalLoaded;
        }

        if (!historicalBoundary && cacheTracker != null) {
            for (MutationPlan.ResolvedModel target : resolution.models()) {
                EntityMetadata.RootConfiguration configuration = EntityMetadata.validate(target.modelType())
                        .rootConfiguration().orElseThrow();
                if (!configuration.cached()) {
                    continue;
                }
                if (configuration.eventSourced()) {
                    cacheTracker.loaded(target.modelId(), target.modelType(), stateIndex,
                                        cachePublications.get(target.modelId()));
                } else if (documentCacheBoundary != null) {
                    cacheTracker.loaded(
                            target.modelId(), target.modelType(), documentCacheBoundary,
                            cachePublications.get(target.modelId()));
                }
            }
        }
        if (ancestryOwner != null && observedAncestry != null) {
            cacheTracker.rememberAncestry(ancestryOwner, observedAncestry);
        }
        CommitAttempt context = CommitAttempt.create(stateIndex, resolution, loaded).withAncestorReads(ancestorReads)
                .withAliasResolutions(aliasReads == null ? Map.of() : aliasReads);
        return cachedBoundary ? context.atCachedBoundary() : context;
        } finally {
            if (resolvedTypeReads != null) {
                resolvedTypeReads.values().forEach(ModelCache.ReadToken::close);
            }
        }
    }

    /**
     * A mutation that targets an ID under which another Model type is stored would otherwise fail while replaying
     * that Model's events, or while matching its head to a document of the targeted type. Reads keep their technical
     * failure: a wrong type there is a programming error.
     */
    private void rejectWriteToOtherModelType(MutationPlan.ResolvedModel target, ModelHeadState head) {
        if (target.access().writes() && otherModelType(target, head)) {
            Class<?> storedType = modelTypeResolver.knownModelType(head.getModelType(), head.getModelId())
                    .orElse(null);
            throw ModelErrors.idUsedByOtherModel(
                    target.modelId(), storedType == null ? head.getModelType() : storedType.getSimpleName());
        }
    }

    /**
     * Whether a mutation targets an ID that is no primary ID yet and only equals an alias of a Model of another type.
     * Such an alias does not occupy the ID: the target is absent, whether or not the owner of the alias was read.
     */
    private boolean aliasOfOtherModel(MutationPlan.ResolvedModel target, String requestedId, ModelHeadState head) {
        return head != null && !requestedId.equals(head.getModelId()) && target.access().writes()
               && otherModelType(target, head);
    }

    private BiPredicate<String, ModelHeadState> absentAliases(List<MutationPlan.ResolvedModel> targets) {
        if (primaryOnly) { return null; }
        Map<String, MutationPlan.ResolvedModel> writes = null;
        for (var target : targets) {
            if (target.access().writes()) {
                if (writes == null) { writes = new HashMap<>(); }
                writes.put(target.modelId(), target);
            }
        }
        if (writes == null) { return null; }
        Map<String, MutationPlan.ResolvedModel> selected = writes;
        return (id, head) -> {
            var target = selected.get(id);
            return target != null && aliasOfOtherModel(target, id, head);
        };
    }

    /** The stored concrete type when the target declares a supertype of it, otherwise {@code null}. */
    private Class<?> storedSubtype(MutationPlan.ResolvedModel target, ModelHeadState head) {
        if (head.getModelType() == null || head.getModelType().isBlank() || modelTypeResolver == null
            || head.getModelType().equals(modelTypeResolver.modelName(target.modelType()))) {
            return null;
        }
        Class<?> storedType = modelTypeResolver.knownModelType(head.getModelType(), head.getModelId()).orElse(null);
        return storedType != null && storedType != target.modelType()
               && target.modelType().isAssignableFrom(storedType) ? storedType : null;
    }

    /** The known, incompatible Model type that owns the target's ID as its primary ID, or {@code null}. */
    private Class<?> primaryTypeOfOtherModel(MutationPlan.ResolvedModel target, ModelHeadState head) {
        if (head == null || head.getModelType() == null || modelTypeResolver == null
            || !target.modelId().equals(head.getModelId())) {
            return null;
        }
        Class<?> storedType = modelTypeResolver.knownModelType(head.getModelType(), head.getModelId()).orElse(null);
        return storedType == null || EntityMetadata.compatibleTypes(target.modelType(), storedType) ? null : storedType;
    }

    /** A read addressed an ID that is the primary ID of a Model of another type. */
    private static EventSourcingException primaryOfOtherModel(MutationPlan.ResolvedModel target, Class<?> storedType,
                                                              RuntimeException cause) {
        String message = "ID '%s' is the primary ID of Model type %s and cannot be loaded as %s."
                .formatted(target.modelId(), storedType.getSimpleName(), target.modelType().getSimpleName());
        if (EntityMetadata.of(target.modelType()).hasAliases()) {
            message += " A primary ID takes precedence over an equal alias: load the %s by its own ID, or keep the "
                    .formatted(target.modelType().getSimpleName())
                    + "primary IDs and aliases in disjoint namespaces, for example with an ID prefix.";
        }
        return new EventSourcingException(message, cause);
    }

    /** Whether the head belongs to a stored Model type that the target type can neither read nor replace. */
    private boolean otherModelType(MutationPlan.ResolvedModel target, ModelHeadState head) {
        if (head == null || head.getModelType() == null || modelTypeResolver == null
            || head.getModelType().equals(modelTypeResolver.modelName(target.modelType()))) {
            return false;
        }
        Class<?> storedType = modelTypeResolver.knownModelType(head.getModelType(), head.getModelId()).orElse(null);
        return storedType == null || !EntityMetadata.compatibleTypes(target.modelType(), storedType);
    }

    private static boolean requiresStoredReadTypes(List<MutationPlan.ResolvedModel> targets) {
        for (int i = 0; i < targets.size(); i++) {
            if (requiresStoredReadType(targets.get(i))) { return true; }
        }
        return false;
    }

    private List<MutationPlan.ResolvedModel> resolveStoredReadTypes(
            List<MutationPlan.ResolvedModel> targets, Map<String, ModelHeadState> heads) {
        List<MutationPlan.ResolvedModel> result = new ArrayList<>(targets.size());
        for (MutationPlan.ResolvedModel target : targets) {
            ModelHeadState head = heads.get(target.modelId());
            if (head != null && requiresStoredReadType(target)) {
                Class<?> storedType = modelType(head.getModelType(), head.getModelId());
                if (!target.modelType().isAssignableFrom(storedType)) {
                    throw new EventSourcingException("Model '%s' has stored type %s instead of %s"
                            .formatted(head.getModelId(), storedType.getName(), target.modelType().getName()));
                }
                target = new MutationPlan.ResolvedModel(target.modelId(), storedType,
                        target.access(), target.sourceProperties());
            }
            result.add(target);
        }
        return result;
    }

    private static boolean requiresStoredReadType(MutationPlan.ResolvedModel target) {
        return !target.access().writes() && Modifier.isAbstract(target.modelType().getModifiers())
                && EntityMetadata.of(target.modelType()).rootConfiguration().orElseThrow().eventSourced();
    }

    /** Replaces the declared type of each target by the stored subtype that its head names. */
    private MutationPlan.Resolution withStoredTypes(MutationPlan.Resolution resolution, ModelReadBoundary boundary) {
        List<String> ids = resolution.models().stream().map(MutationPlan.ResolvedModel::modelId).toList();
        if (ids.isEmpty()) { return resolution; }
        List<MutationPlan.ResolvedModel> models = withStoredTypes(resolution.models(), loadHeads(ids, boundary).heads());
        return models == resolution.models() ? resolution : new MutationPlan.Resolution(models, resolution.deferredWrites(),
                resolution.ancestorDependencies(), resolution.references(), resolution.aliasTargets(),
                resolution.primaryOnly());
    }

    /** Returns the same list when each target already declares its stored type. */
    private List<MutationPlan.ResolvedModel> withStoredTypes(List<MutationPlan.ResolvedModel> targets,
                                                             Map<String, ModelHeadState> heads) {
        boolean changed = false;
        List<MutationPlan.ResolvedModel> models = new ArrayList<>(targets.size());
        for (MutationPlan.ResolvedModel target : targets) {
            ModelHeadState head = heads.get(target.modelId());
            Class<?> storedType = head == null || !target.modelId().equals(head.getModelId()) ? null
                    : storedSubtype(target, head);
            if (storedType != null) {
                target = new MutationPlan.ResolvedModel(target.modelId(), storedType, target.access(),
                        target.sourceProperties());
                changed = true;
            }
            models.add(target);
        }
        return changed ? models : targets;
    }

    /** The failure as it was before a stored subtype was signalled, including the eviction of a mismatching entry. */
    private RuntimeException unresolved(StoredSubtypeException failure) {
        if (failure.cachedModelId != null) { modelCache.remove(failure.cachedModelId); }
        return failure.original();
    }

    /** A target declares a supertype of the Model that the cache or the stored events hold. */
    private static final class StoredSubtypeException extends EventSourcingException {
        private final RuntimeException original;
        private final String cachedModelId;

        private StoredSubtypeException(RuntimeException original, String cachedModelId) {
            // Where no retry applies, the failure reads as it did before.
            super(original.getMessage(), original);
            this.original = original;
            this.cachedModelId = cachedModelId;
        }

        private RuntimeException original() { return original; }
    }

    private static final class DocumentPreparationMovedException extends EventSourcingException {
        private DocumentPreparationMovedException(String modelId) {
            super("Document model '%s' moved while preparing mutation context".formatted(modelId));
        }
    }

    static final class IncompleteDocumentBoundaryException
            extends EventSourcingException {
        private final long stateIndex;

        private IncompleteDocumentBoundaryException(
                String modelId,
                long requestedStateIndex,
                long stateIndex,
                ModelHeadState historicalHead,
                ModelHeadState documentHead) {
            super(("Document model '%s' does not match incomplete historical head %s at boundary %d "
                   + "(document head: %s)")
                          .formatted(
                                  modelId, historicalHead,
                                  requestedStateIndex, documentHead));
            this.stateIndex = stateIndex;
            CommitAttempt.noteMovedRead();
        }
    }

    /** Advances cache projections through this cursor's current replay boundary. */
    ModelCacheTracker.RefreshedBatch refresh(
            Map<String, Class<?>> targets,
            long safeStateIndex) {
        List<MutationPlan.ResolvedModel> replayTargets = new ArrayList<>();
        List<MutationPlan.ResolvedModel> documentTargets = new ArrayList<>();
        targets.forEach((modelId, modelType) -> {
            EntityMetadata metadata = EntityMetadata.validate(modelType);
            MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                    modelId, modelType, MutationPlan.Access.READ_ONLY,
                    List.of(metadata.entityId().orElseThrow().name()));
            (metadata.rootConfiguration().orElseThrow().eventSourced() ? replayTargets : documentTargets).add(target);
        });
        Map<String, Entity<?>> cacheUpdates = new LinkedHashMap<>();
        if (!replayTargets.isEmpty()) {
            long reconstructedStateIndex = session(cacheUpdates).reconstruct(
                    replayTargets, ModelReadBoundary.CURRENT).stateIndex();
            if (reconstructedStateIndex < safeStateIndex) {
                throw new EventSourcingException(
                        "Model reconstruction stopped at state index %d before safe cache boundary %d"
                                .formatted(reconstructedStateIndex, safeStateIndex));
            }
        }
        documentTargets.forEach(target -> cacheUpdates.put(
                target.modelId(), documentReader.load(
                        target.modelId(), target.modelType(), false).entity()));
        return new ModelCacheTracker.RefreshedBatch(safeStateIndex, cacheUpdates);
    }

    private ReconstructionBatch reconstructAliasRead(MutationPlan.ResolvedModel target,
                                                      ModelReadBoundary boundary, HeadProbe probe) {
        ModelCache guarded = (ModelCache) modelCache;
        AliasCandidate hint = aliasCandidates.get(target.modelId());
        String canonical = hint != null && hint.type().equals(target.modelType()) ? hint.modelId() : null;
        ModelCache.Stamp stamp = canonical == null ? null : guarded.stamp(canonical);
        Entity<?> candidate = stamp == null ? null : guarded.get(canonical, stamp);
        if (candidate instanceof ModelRoot<?> && candidate.isPresent() && candidate.type().equals(target.modelType())
            && canonical.equals(candidate.id().toString())) {
            LoadResult heads = loadHeads(List.of(target.modelId()), boundary, true, probe);
            ModelHeadState head = heads.heads().get(target.modelId());
            if (head == null) {
                return new ReconstructionBatch(heads.stateIndex(), Map.of(target.modelId(), session().empty(target)), Map.of());
            }
            candidate = guarded.get(canonical, stamp);
            boolean sameType = modelTypeResolver.modelName(target.modelType()).equals(head.getModelType());
            if (!head.isDeleted() && canonical.equals(head.getModelId())
                && candidate instanceof ModelRoot<?> root && candidate.isPresent()
                && canonical.equals(root.id().toString()) && root.type().equals(target.modelType())
                && sameType
                && root.sequenceNumber() == head.getSequenceNumber() && root.stateIndex() == head.getStateIndex()) {
                // The head proves this read; it does not grant new tracker coverage or publish a cache stamp.
                return new ReconstructionBatch(heads.stateIndex(), Map.of(target.modelId(), root), Map.of());
            }
            // Preserve the old wrong-type path without disturbing an unrelated owner's cache.
            String selected = sameType ? head.getModelId() : target.modelId();
            MutationPlan.ResolvedModel resolved = new MutationPlan.ResolvedModel(
                    selected, target.modelType(), target.access(), target.sourceProperties());
            ReconstructionBatch loaded = session().reconstruct(List.of(resolved),
                    ReplayWindow.complete(ModelReadBoundary.at(heads.stateIndex())), true, probe,
                    null, Map.of(selected, head));
            return new ReconstructionBatch(loaded.stateIndex(),
                    Map.of(target.modelId(), loaded.entities().get(selected)), loaded.cachePublications());
        }
        // Cold aliases keep ordinary pagination; known identities register their fence before the first payload request.
        return session().reconstruct(List.of(target), ReplayWindow.complete(boundary), true, probe, canonical, null);
    }

    void clearAliasCandidates() {
        aliasCandidates.clear();
    }

    /** Returns a coherent current cache projection, or {@code null} when replay must establish the boundary. */
    private static CurrentProjection currentProjection(
            List<MutationPlan.ResolvedModel> targets,
            ModelCacheTracker cacheTracker) {
        if (cacheTracker == null || targets.isEmpty()) {
            return null;
        }
        if (targets.size() == 1) {
            return currentProjection(targets.getFirst(), cacheTracker);
        }
        LinkedHashMap<String, Entity<?>> entities = new LinkedHashMap<>();
        long latestModelStateIndex = -1L;
        long sharedValidThrough = Long.MAX_VALUE;
        for (MutationPlan.ResolvedModel target : targets) {
            ModelCacheTracker.CurrentModel current = cacheTracker.currentVersion(
                    target.modelId(), target.modelType());
            if (current == null
                || current.entity().isEmpty()
                   && EntityMetadata.validate(target.modelType()).hasAliases()) {
                return null;
            }
            entities.put(target.modelId(), current.entity());
            latestModelStateIndex = Math.max(
                    latestModelStateIndex, current.modelStateIndex());
            sharedValidThrough = Math.min(sharedValidThrough, current.validThrough());
        }
        return latestModelStateIndex > sharedValidThrough
                ? null
                : new CurrentProjection(sharedValidThrough, Map.copyOf(entities));
    }

    private static CurrentProjection currentProjection(
            MutationPlan.ResolvedModel target, ModelCacheTracker cacheTracker) {
        ModelCacheTracker.CurrentModel current = cacheTracker.currentVersion(target.modelId(), target.modelType());
        if (current == null || current.modelStateIndex() > current.validThrough()
            || current.entity().isEmpty() && EntityMetadata.validate(target.modelType()).hasAliases()) {
            return null;
        }
        return new CurrentProjection(current.validThrough(), Map.of(target.modelId(), current.entity()));
    }

    CommitAttempt coveredReplayContext(MutationPlan.Resolution resolution, ModelReadBoundary boundary,
                                       ModelCacheTracker cacheTracker, LongSupplier storageFence) {
        if (cacheTracker == null || resolution.hasAncestorDependencies() || resolution.models().isEmpty()) {
            return null;
        }
        var entities = new LinkedHashMap<String, Entity<?>>();
        for (var target : resolution.models()) {
            var configuration = EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow();
            // A document can hold state with no complete durable Model history.
            if (target.access().writes() || configuration.directDocument()) { return null; }
            var value = coveredVersion(target.modelId(), target.modelType(), boundary, cacheTracker);
            // Erasure applies to past states too. Local publication may advance an entry's proof without
            // advancing the tracker, so require the processed cursor that was observed with this value.
            if (value == null || value.observedCursor() < storageFence.getAsLong()) { return null; }
            entities.put(target.modelId(), value.entity());
        }
        return CommitAttempt.create(boundary.stateIndex(), resolution, entities);
    }

    Map<String, ModelGraphResolver.Identity> boundGraphIdentities(
            Map<String, Class<?>> modelTypes, ModelReadBoundary boundary, ModelCacheTracker cacheTracker) {
        if (modelTypes.isEmpty()) { return Map.of(); }
        LoadResult heads = loadHeads(List.copyOf(modelTypes.keySet()), boundary);
        ModelReadBoundary pinned = boundary.resolved(heads.stateIndex());
        Map<String, ModelGraphResolver.Identity> result = new LinkedHashMap<>();
        modelTypes.forEach((id, type) -> result.put(id, graphIdentity(
                id, type, pinned, boundary.historical(), cacheTracker, false, false, heads)));
        return result;
    }

    ModelGraphResolver.Identity graphIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                               boolean historical, ModelCacheTracker cacheTracker) {
        return graphIdentity(requestedId, type, boundary, historical, cacheTracker, false);
    }

    ModelGraphResolver.Identity graphIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                               boolean historical, ModelCacheTracker cacheTracker, boolean exact) {
        return graphIdentity(requestedId, type, boundary, historical, cacheTracker, exact, false);
    }

    /** An undecorated fallback may resolve an alias, but must not reconstruct an unrelated primary Model. */
    ModelGraphResolver.Identity graphFallbackIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                                       boolean historical, ModelCacheTracker cacheTracker) {
        return graphIdentity(requestedId, type, boundary, historical, cacheTracker, false, true);
    }

    ModelGraphResolver.Identity graphFallbackIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                                       boolean historical, ModelCacheTracker cacheTracker, HeadProbe probe) {
        return graphIdentity(requestedId, type, boundary, historical, cacheTracker, false, true,
                             probe == null || !probe.id.equals(requestedId) ? null : probe.result);
    }

    private ModelGraphResolver.Identity graphIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                                       boolean historical, ModelCacheTracker cacheTracker,
                                                       boolean exact, boolean fallback) {
        return graphIdentity(requestedId, type, boundary, historical, cacheTracker, exact, fallback, null);
    }

    private ModelGraphResolver.Identity graphIdentity(String requestedId, Class<?> type, ModelReadBoundary boundary,
                                                       boolean historical, ModelCacheTracker cacheTracker,
                                                       boolean exact, boolean fallback, LoadResult probed) {
        Entity<?> cached = fallback ? null : cachedGraphValue(requestedId, type, boundary, historical, cacheTracker);
        if (cached != null) {
            return new ModelGraphResolver.Identity(requestedId, true, boundary, false, () -> cached);
        }
        LoadResult loaded = probed != null && Objects.equals(boundary.stateIndex(), probed.stateIndex())
                ? probed : loadHeads(List.of(requestedId), boundary);
        ModelHeadState resolved = loaded.heads().get(requestedId);
        if (fallback && resolved != null && requestedId.equals(resolved.getModelId())
            && !type.isAssignableFrom(modelTypeResolver.knownModelType(
                    resolved.getModelType(), requestedId).orElse(Object.class))) {
            return null;
        }
        ModelHeadState head = exact && resolved != null && !requestedId.equals(resolved.getModelId()) ? null : resolved;
        String id = head == null ? requestedId : head.getModelId();
        Class<?> storedType = head == null ? type : modelType(head.getModelType(), id);
        if (!type.isAssignableFrom(storedType)) {
            throw new EventSourcingException("Graph root '%s' has stored type %s instead of %s"
                    .formatted(id, storedType.getName(), type.getName()));
        }
        ModelReadBoundary pinned = boundary.resolved(loaded.stateIndex());
        ReplayWindow prefix = applyPrefix(boundary, historical);
        if (prefix != null && head != null && head.getStateIndex() > prefix.baseStateIndex()
            && EntityMetadata.validate(storedType).rootConfiguration().orElseThrow().eventSourced()) {
            var target = new MutationPlan.ResolvedModel(id, storedType, MutationPlan.Access.READ_ONLY,
                    List.of(EntityMetadata.validate(storedType).entityId().orElseThrow().name()));
            var root = (ModelRoot<?>) session().reconstructResolved(List.of(target), prefix, false, null,
                    Map.of(id, head), null).entities().get(id);
            ModelHeadState prefixHead = root.sequenceNumber() < 0 ? null
                    : new ModelHeadState(id, head.getModelType(), root.sequenceNumber(), root.stateIndex(),
                                         head.isHistoryComplete(), root.isEmpty());
            Entity<?> value = prefixHead != null ? root : ImmutableModelRoot.initial(requestedId, type,
                    EntityMetadata.of(type).entityId().map(property -> property.name()).orElse(null),
                    null, entityHelper, serializer);
            return new ModelGraphResolver.Identity(value.id().toString(), value.isPresent(), pinned, false,
                    new ModelGraphResolver.HeadValue() {
                        @Override public Class<?> type() { return value.type(); }
                        @Override public ModelHeadState head() { return prefixHead; }
                        @Override public Entity<?> get() { return value; }
                    });
        }
        ModelHeadState presenceHead = boundary.before() && head != null && head.getStateIndex() == loaded.stateIndex()
                ? loadHeads(List.of(id), ModelReadBoundary.at(loaded.stateIndex() - 1)).heads().get(id) : head;
        boolean present = presenceHead != null && id.equals(presenceHead.getModelId()) && !presenceHead.isDeleted();
        return new ModelGraphResolver.Identity(id, present, pinned, historical,
                new ModelGraphResolver.HeadValue() {
                    @Override public Class<?> type() { return storedType; }
                    @Override public ModelHeadState head() { return presenceHead; }
                    @Override public Entity<?> get() {
                        if (head == null || boundary.before() && presenceHead == null && head.isHistoryComplete()
                            && head.getSequenceNumber() == 0 && canReuseRevision(storedType)) {
                            return ImmutableModelRoot.initial(id, storedType,
                                    EntityMetadata.of(storedType).entityId().map(property -> property.name()).orElse(null),
                                    null, entityHelper, serializer);
                        }
                        boolean cacheRevision = historical && canReuseRevision(storedType) && head.isHistoryComplete();
                        if (cacheRevision && sameStoredModel(head, presenceHead)) {
                            Entity<?> retained = retainedRevision(presenceHead, storedType, loaded.stateIndex(), true);
                            if (retained != null) { return retained; }
                        }
                        if (cacheTracker != null && !historical && !boundary.before()
                            && EntityMetadata.validate(storedType).rootConfiguration().orElseThrow().eventSourced()) {
                            ModelCacheTracker.CurrentModel cached = cacheTracker.peekCurrentVersion(id, storedType);
                            if (cached != null && matchesRevision(cached.entity(), storedType, head)) {
                                return cached.entity();
                            }
                        }
                        MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                                id, storedType, MutationPlan.Access.READ_ONLY,
                                List.of(EntityMetadata.validate(storedType).entityId().orElseThrow().name()));
                        // Historical admissions seed replay but do not claim current tracker coverage.
                        Map<String, ModelCache.Stamp> publications = cacheRevision && !boundary.before()
                                || cacheTracker != null && !historical && !boundary.before()
                                ? new LinkedHashMap<>() : null;
                        Entity<?> entity = reconstructProjection(List.of(target), Map.of(id, head), loaded.stateIndex(),
                                                                historical, publications).get(id);
                        if (!id.equals(entity.id().toString())) {
                            throw new EventSourcingException("Resolved Graph identity changed from '%s' to '%s'"
                                    .formatted(id, entity.id()));
                        }
                        if (!(entity instanceof ModelRoot<?> root)
                            || root.sequenceNumber() != head.getSequenceNumber() || root.stateIndex() != head.getStateIndex()) {
                            throw new EventSourcingException("Resolved Graph revision is no longer available for '%s' at state %d"
                                    .formatted(id, head.getStateIndex()));
                        }
                        if (!historical && publications != null && publications.get(id) != null) {
                            // Only this exact pinned reconstruction's publication proves that the cache can be reused.
                            cacheTracker.loaded(id, storedType, loaded.stateIndex(), publications.get(id));
                        }
                        return boundary.before() ? beforeBoundary(entity, loaded.stateIndex()) : entity;
                    }
                });
    }

    private boolean canReuseRevision(Class<?> type) {
        if (!(modelCache instanceof ModelCache)) { return false; }
        var configuration = EntityMetadata.of(type).rootConfiguration().orElseThrow();
        return configuration.eventSourced() && configuration.cached();
    }

    private static boolean sameStoredModel(ModelHeadState head, ModelHeadState other) {
        return head != null && other != null && head.getModelId().equals(other.getModelId())
               && head.getModelType() != null && head.getModelType().equals(other.getModelType());
    }

    private static boolean matchesRevision(Entity<?> candidate, Class<?> type, ModelHeadState head) {
        return candidate instanceof ModelRoot<?> root && root.type().equals(type)
               && head.getModelId().equals(root.id().toString()) && root.sequenceNumber() == head.getSequenceNumber()
               && root.stateIndex() == head.getStateIndex() && root.isEmpty() == head.isDeleted();
    }

    /** Storage selected this canonical head. A cache hit supplies its value, never a new read boundary. */
    private Entity<?> retainedRevision(ModelHeadState head, Class<?> type, long boundary, boolean includeLatest) {
        if (head == null || !head.isHistoryComplete() || head.getSequenceNumber() < 0
            || head.getStateIndex() < 0 || head.getStateIndex() > boundary) { return null; }
        Entity<?> candidate = modelCache.get(head.getModelId());
        if (!includeLatest && candidate instanceof ModelRoot<?> root && root.sequenceNumber() <= head.getSequenceNumber()) {
            // Current projections validate the top cached suffix against GetModelEvents under a read fence.
            return null;
        }
        while (candidate instanceof ModelRoot<?> root && root.type().equals(type)
               && head.getModelId().equals(root.id().toString())) {
            if (root.sequenceNumber() <= head.getSequenceNumber()) {
                return matchesRevision(root, type, head) ? root : null;
            }
            if (!(root instanceof ImmutableModelRoot<?>)) { break; }
            candidate = root.previous();
        }
        return null;
    }

    ModelGraphResolver.Value graphValue(String id, Class<?> type, ModelReadBoundary boundary,
                                        ModelCacheTracker cacheTracker, boolean historical) {
        return graphValue(id, type, boundary, cacheTracker, historical, null);
    }

    ModelGraphResolver.Value graphFallbackValue(ModelGraphResolver.Identity identity,
                                                 ModelCacheTracker cacheTracker, boolean historical) {
        var source = (ModelGraphResolver.HeadValue) identity.entity();
        if (identity.boundary().before() || applyPrefix(identity.boundary(), historical) != null
            || !EntityMetadata.validate(source.type()).rootConfiguration().orElseThrow().eventSourced()) {
            return new ModelGraphResolver.Value(source.get(), identity.boundary(), historical);
        }
        // Keep the pinned value-first path's existing cache-publication behavior. A cold alias read must
        // not acquire background cache lifecycle work merely because identity was checked before replay.
        ModelGraphResolver.Value value = graphValue(identity.modelId(), source.type(), identity.boundary(),
                                                    cacheTracker, historical);
        ModelHeadState head = source.head();
        if (!(value.entity() instanceof ModelRoot<?> root) || !identity.modelId().equals(root.id().toString())
            || root.sequenceNumber() != head.getSequenceNumber() || root.stateIndex() != head.getStateIndex()) {
            throw new EventSourcingException("Resolved Graph revision is no longer available for '%s' at state %d"
                    .formatted(identity.modelId(), head.getStateIndex()));
        }
        return value;
    }

    ModelGraphResolver.Value graphValue(String id, Class<?> type, ModelReadBoundary boundary,
                                        ModelCacheTracker cacheTracker, boolean historical, HeadProbe probe) {
        Entity<?> cached = cachedGraphValue(id, type, boundary, historical, cacheTracker);
        if (cached != null) {
            return new ModelGraphResolver.Value(cached, boundary, false);
        }
        EntityMetadata metadata = EntityMetadata.validate(type);
        if (!metadata.rootConfiguration().orElseThrow().eventSourced()) {
            LoadResult heads = loadHeads(List.of(id), boundary);
            ModelHeadState head = heads.heads().get(id);
            id = head == null ? id : head.getModelId();
            MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                    id, type, MutationPlan.Access.READ_ONLY, List.of(metadata.entityId().orElseThrow().name()));
            Entity<?> entity = reconstructProjection(List.of(target), head == null ? Map.of() : Map.of(id, head),
                                                     heads.stateIndex(), historical).get(id);
            if (boundary.before()) {
                entity = beforeBoundary(entity, heads.stateIndex());
            }
            return new ModelGraphResolver.Value(entity, boundary.resolved(heads.stateIndex()), historical);
        }
        if (historical && boundary.before() && canReuseRevision(type)
            && modelCache instanceof ModelCache guarded && guarded.mayHaveEntries()
            && (metadata.hasAliases() || modelCache.containsKey(id))) {
            LoadResult heads = loadHeads(List.of(id), boundary, false, probe);
            var identity = graphIdentity(id, type, boundary.resolved(heads.stateIndex()), true, cacheTracker,
                                         false, false, heads);
            return new ModelGraphResolver.Value(identity.entity().get(), identity.boundary(), true);
        }
        MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                id, type, MutationPlan.Access.READ_ONLY, List.of(metadata.entityId().orElseThrow().name()));
        ReplayWindow prefix = applyPrefix(boundary, historical);
        if (prefix != null) {
            var loaded = session().reconstructStored(List.of(target), prefix, probe);
            return new ModelGraphResolver.Value(loaded.entities().get(id), boundary.resolved(loaded.stateIndex()), false);
        }
        MutationPlan.Resolution resolution = new MutationPlan.Resolution(List.of(target), List.of());
        // Value-first Graph access must observe the same kind of fresh boundary as relationship-first
        // access. A validated cached suffix remains usable, but its old global cursor is not the view.
        CommitAttempt loaded = contextAtBoundary(resolution,
                boundary.historical() ? boundary : ModelReadBoundary.current(), Map.of(), null,
                cacheTracker, true, false, !boundary.historical(), probe);
        Entity<?> entity = loaded.entity(loaded.targets().getFirst().modelId());
        if (boundary.before()) {
            entity = beforeBoundary(entity, loaded.readStateIndex());
        }
        return new ModelGraphResolver.Value(entity, boundary.resolved(loaded.readStateIndex()), historical);
    }

    private Entity<?> cachedGraphValue(String id, Class<?> type, ModelReadBoundary boundary,
                                        boolean historical, ModelCacheTracker cacheTracker) {
        if (historical) { return null; }
        CommitAttempt replay = CommitAttempt.currentReplayContext(repository);
        ReplayWindow prefix = applyPrefix(boundary, false);
        var version = coveredVersion(id, type, prefix == null ? boundary : ModelReadBoundary.at(prefix.baseStateIndex()),
                                     cacheTracker);
        if (version == null || prefix != null && version.validThrough() < replay.replayMembership().getStateIndex()) {
            return null;
        }
        if (replay != null && (EntityMetadata.validate(type).rootConfiguration().orElseThrow().directDocument()
                              || version.observedCursor() < replay.replayStorageFence().getAsLong())) {
            return null;
        }
        return version.entity();
    }

    private ReplayWindow applyPrefix(ModelReadBoundary boundary, boolean historical) {
        if (historical || boundary.before() || boundary.commitId() == null) { return null; }
        CommitAttempt replay = CommitAttempt.currentReplayContext(repository);
        if (replay == null) { return null; }
        ModelEventMembership membership = replay.replayMembership();
        if (!boundary.commitId().equals(membership.getCommitId()) || boundary.substep() != membership.getSubstep() - 1) {
            return null;
        }
        // A selected commit step also includes unrelated commits made after the original read.
        return ReplayWindow.commitPrefix(membership.getReadStateIndex(), membership.getCommitId(), membership.getSubstep());
    }

    private ModelCacheTracker.CurrentModel coveredVersion(String id, Class<?> type, ModelReadBoundary boundary,
                                                          ModelCacheTracker cacheTracker) {
        if (cacheTracker != null && !boundary.before() && boundary.stateIndex() != null
            && boundary.commitId() == null && boundary.eventIndex() == null
            && type != Object.class && EntityMetadata.validate(type).rootConfiguration().orElseThrow().eventSourced()) {
            ModelCacheTracker.CurrentModel cached = cacheTracker.peekCurrentVersion(id, type);
            if (cached != null && cached.entity() instanceof ModelRoot<?> && cached.entity().isPresent()
                && id.equals(cached.entity().id().toString())
                && cached.modelStateIndex() <= boundary.stateIndex() && boundary.stateIndex() <= cached.validThrough()) {
                // The mutation already owns a boundary. Reuse only a canonical value proved valid at that exact
                // boundary, never a root revision as evidence of namespace freshness or an alias mapping.
                return cached;
            }
        }
        return null;
    }

    Map<String, ModelGraphResolver.Revision> graphRevisions(Map<String, Class<?>> types, ModelReadBoundary boundary) {
        LoadResult loaded = loadHeads(List.copyOf(types.keySet()), boundary);
        if (!Objects.equals(boundary.stateIndex(), loaded.stateIndex())) {
            throw new GraphBoundaryMovedException("Graph revisions changed their pinned state boundary");
        }
        List<MutationPlan.ResolvedModel> replay = new ArrayList<>(), documents = new ArrayList<>();
        types.forEach((id, type) -> {
            EntityMetadata metadata = EntityMetadata.validate(type);
            (metadata.rootConfiguration().orElseThrow().eventSourced() ? replay : documents).add(
                    new MutationPlan.ResolvedModel(id, type, MutationPlan.Access.READ_ONLY,
                            List.of(metadata.entityId().orElseThrow().name())));
        });
        // Documents must prove their exact pinned revisions even when no value consumer runs.
        Map<String, Entity<?>> verified = reconstructProjection(documents, loaded.heads(), loaded.stateIndex(), false);
        Supplier<Map<String, Entity<?>>> values = io.fluxzero.common.ObjectUtils.memoize(() ->
                reconstructProjection(replay, loaded.heads(), loaded.stateIndex(), false));
        Map<String, ModelGraphResolver.Revision> result = new LinkedHashMap<>();
        types.forEach((id, type) -> result.put(id, new ModelGraphResolver.Revision(loaded.heads().get(id),
                verified.containsKey(id) ? () -> verified.get(id) : () -> values.get().get(id))));
        return result;
    }

    Map<String, Entity<?>> graphValues(Map<String, Class<?>> types, ModelReadBoundary boundary,
                                      Map<String, Entity<?>> staged, boolean historical, ModelCacheTracker cacheTracker) {
        Map<String, Entity<?>> result = new LinkedHashMap<>();
        List<MutationPlan.ResolvedModel> targets = types.entrySet().stream()
                .filter(entry -> !staged.containsKey(entry.getKey()))
                .map(entry -> new MutationPlan.ResolvedModel(entry.getKey(), entry.getValue(), MutationPlan.Access.READ_ONLY,
                        List.of(EntityMetadata.validate(entry.getValue()).entityId().orElseThrow().name()))).toList();
        ReplayWindow prefix = applyPrefix(boundary, historical);
        boolean scoped = CommitAttempt.currentReadContext(repository) != null
                         || CommitAttempt.currentReplayContext(repository) != null;
        List<MutationPlan.ResolvedModel> ordinaryTargets = new ArrayList<>();
        List<MutationPlan.ResolvedModel> prefixTargets = new ArrayList<>();
        for (var target : targets) {
            Entity<?> cached = scoped
                    ? cachedGraphValue(target.modelId(), target.modelType(), boundary, historical, cacheTracker) : null;
            if (cached != null) {
                result.put(target.modelId(), cached);
            } else if (prefix != null && EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow().eventSourced()) {
                prefixTargets.add(target);
            } else {
                ordinaryTargets.add(target);
            }
        }
        if (!prefixTargets.isEmpty()) {
            result.putAll(session().reconstruct(prefixTargets, prefix, false).entities());
        }
        if (!ordinaryTargets.isEmpty()) {
            LoadResult heads = loadHeads(ordinaryTargets.stream().map(MutationPlan.ResolvedModel::modelId).toList(), boundary);
            if (boundary.stateIndex() != null && boundary.stateIndex() != heads.stateIndex()) {
                throw new GraphBoundaryMovedException("Graph values changed their pinned state boundary");
            }
            result.putAll(selectedProjection(ordinaryTargets, heads.heads(), heads.stateIndex(), historical, boundary.before()));
        }
        types.keySet().stream().filter(staged::containsKey).forEach(id -> result.put(id, staged.get(id)));
        return result;
    }

    /** Reads a bounded descendant frontier or ancestor metadata closure; values remain lazy. */
    ModelGraphResolver.Relations graphRelations(
            List<String> modelIds, ModelRelationshipRead.Direction direction,
            ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical) {
        return graphRelations(modelIds, direction, boundary, staged, historical, false);
    }

    /** Reads direct relationships, serving the ancestors of one tracked Model from retained relationships. */
    ModelGraphResolver.Relations graphRelations(
            List<String> modelIds, ModelRelationshipRead.Direction direction,
            ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical,
            ModelCacheTracker cacheTracker) {
        boolean retainable = cacheTracker != null && !historical && modelIds.size() == 1
                             && direction == ModelRelationshipRead.Direction.PARENTS
                             && !boundary.before() && boundary.commitId() == null && boundary.eventIndex() == null
                             && CommitAttempt.currentReplayContext(repository) == null;
        if (retainable && boundary.stateIndex() != null) {
            ModelGraphResolver.Relations retained = retainedParents(modelIds.getFirst(), boundary, staged, cacheTracker);
            if (retained != null) {
                return retained;
            }
        }
        return graphRelations(modelIds, direction, boundary, staged, historical, false, cacheTracker, retainable);
    }

    ModelGraphResolver.Relations graphRelations(
            List<String> modelIds, ModelRelationshipRead.Direction direction,
            ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical, boolean recursive) {
        return graphRelations(modelIds, direction, boundary, staged, historical, recursive, null, false);
    }

    /**
     * Builds the ancestor relationships of one Model at an already pinned boundary from the relationships retained
     * for it, or returns {@code null} when storage must be asked. Every stored Model of the ancestry must have a
     * cached value proven at that boundary and must have kept its identity and relationships since the retained
     * observation; the tracker must have examined every update through the boundary.
     */
    private ModelGraphResolver.Relations retainedParents(
            String rootId, ModelReadBoundary boundary, Map<String, Entity<?>> staged, ModelCacheTracker cacheTracker) {
        if (!(cacheTracker.ancestry(rootId) instanceof Ancestry ancestry)
            || ancestry.stateIndex() > boundary.stateIndex()) {
            return null;
        }
        Set<String> roots = Set.of(rootId);
        List<ModelGraphEdge> edges = new ArrayList<>();
        for (ModelGraphEdge edge : ancestry.edges()) {
            if (!staged.containsKey(edge.getChildId())) {
                edges.add(edge);
            }
        }
        staged.forEach((id, entity) -> {
            if (entity.get() != null) {
                EntityMetadata.validate(entity.type()).parentRelationships(id, entity.get()).stream()
                        .map(relationship -> relationship.asGraphEdge(id)).forEach(edges::add);
            }
        });
        LinkedHashSet<String> selected = new LinkedHashSet<>(roots);
        Graphs.ancestors(roots, edges, -1, -1).forEach(ancestor -> selected.add(ancestor.id()));
        edges.removeIf(edge -> !selected.contains(edge.getChildId()));
        edges.forEach(edge -> {
            selected.add(edge.getParentId());
            selected.add(edge.getChildId());
        });
        Map<String, ModelGraphResolver.ModelNode> nodes = new LinkedHashMap<>();
        for (String id : selected) {
            Entity<?> overlay = staged.get(id);
            if (overlay != null) {
                nodes.put(id, new ModelGraphResolver.ModelNode(
                        id, modelTypeResolver.modelName(overlay.type()), overlay.type(), () -> overlay));
                continue;
            }
            ModelHeadState head = ancestry.heads().get(id);
            if (head == null || !id.equals(head.getModelId()) || head.isDeleted()) {
                return null;
            }
            Class<?> type = modelTypeResolver.knownModelType(head.getModelType(), id).orElse(null);
            if (type == null) {
                return null;
            }
            EntityMetadata.validate(type);
            ModelCacheTracker.CurrentModel current = coveredVersion(id, type, boundary, cacheTracker);
            // A value proven beyond the cursor by a local commit says nothing about unexamined relationship changes.
            if (current == null || boundary.stateIndex() > current.observedCursor()
                || !cacheTracker.relationshipsRetainedSince(id, ancestry.stateIndex())) {
                return null;
            }
            Entity<?> entity = current.entity();
            nodes.put(id, new ModelGraphResolver.ModelNode(id, head.getModelType(), type, () -> entity));
        }
        edges.removeIf(edge -> staged.containsKey(edge.getParentId()) && staged.get(edge.getParentId()).get() == null);
        return new ModelGraphResolver.Relations(boundary, nodes, edges, selected, false);
    }

    private ModelGraphResolver.Relations graphRelations(
            List<String> modelIds, ModelRelationshipRead.Direction direction,
            ModelReadBoundary boundary, Map<String, Entity<?>> staged, boolean historical, boolean recursive,
            ModelCacheTracker cacheTracker, boolean retainAncestry) {
        GetModelGraphResult response = getModelGraph(new GetModelGraph(
                modelIds, boundary, direction == ModelRelationshipRead.Direction.CHILDREN && !recursive ? 1 : -1, -1, 0, 0L,
                direction == ModelRelationshipRead.Direction.CHILDREN
                        ? GetModelGraph.TraversalDirection.DESCENDANTS : GetModelGraph.TraversalDirection.ANCESTORS,
                false).withDocumentVersionTypes(documentVersionTypes()));
        long stateIndex = response.getEvents().getStateIndex();
        if (boundary.stateIndex() != null && boundary.stateIndex() != stateIndex) {
            throw new GraphBoundaryMovedException("Graph metadata changed its pinned state boundary");
        }
        if (retainAncestry && response.getEdges().size() <= RETAINED_ANCESTRY_MAX_EDGES
            && !(cacheTracker.ancestry(modelIds.getFirst()) instanceof Ancestry known
                 && known.stateIndex() >= stateIndex)) {
            Map<String, ModelHeadState> observed = new LinkedHashMap<>();
            response.getEvents().getStreams().forEach(stream -> {
                if (stream.getHead() != null) {
                    observed.put(stream.getModelId(), stream.getHead());
                }
            });
            cacheTracker.rememberAncestry(modelIds.getFirst(), new Ancestry(
                    stateIndex, List.copyOf(response.getEdges()), Map.copyOf(observed)));
        }
        ModelReadBoundary pinned = boundary.resolved(stateIndex);
        Set<String> roots = new LinkedHashSet<>(modelIds);
        List<ModelGraphEdge> edges = new ArrayList<>();
        for (ModelGraphEdge edge : response.getEdges()) {
            if (!staged.containsKey(edge.getChildId())) {
                edges.add(edge);
            }
        }
        staged.forEach((id, entity) -> {
            if (entity.get() != null) {
                EntityMetadata.validate(entity.type()).parentRelationships(id, entity.get()).stream()
                        .map(relationship -> relationship.asGraphEdge(id)).forEach(edges::add);
            }
        });
        LinkedHashSet<String> selected = new LinkedHashSet<>(roots);
        if (direction == ModelRelationshipRead.Direction.CHILDREN) {
            edges.removeIf(edge -> staged.containsKey(edge.getParentId()) && staged.get(edge.getParentId()).get() == null);
            if (recursive && !edges.isEmpty()) {
                Map<String, List<String>> children = new LinkedHashMap<>();
                edges.forEach(edge -> children.computeIfAbsent(edge.getParentId(), ignored -> new ArrayList<>())
                        .add(edge.getChildId()));
                selected.addAll(ModelRelationshipQueries.descendants(roots, frontier -> frontier.stream()
                        .flatMap(parent -> children.getOrDefault(parent, List.of()).stream()).toList()));
            }
            edges.removeIf(edge -> !selected.contains(edge.getParentId()));
        } else {
            Graphs.ancestors(roots, edges, -1, -1).forEach(ancestor -> selected.add(ancestor.id()));
            edges.removeIf(edge -> !selected.contains(edge.getChildId()));
        }
        edges.forEach(edge -> {
            selected.add(edge.getParentId());
            selected.add(edge.getChildId());
        });
        LinkedHashMap<String, ModelHeadState> heads = new LinkedHashMap<>();
        response.getEvents().getStreams().forEach(stream -> {
            if (stream.getHead() != null && stream.getModelId().equals(stream.getHead().getModelId())) {
                heads.put(stream.getModelId(), stream.getHead());
            }
        });
        List<String> missing = selected.stream().filter(id -> !heads.containsKey(id) && !staged.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            LoadResult loaded = loadHeads(missing, pinned.forRequest());
            if (loaded.stateIndex() != stateIndex) {
                throw new GraphBoundaryMovedException("Graph heads changed their pinned state boundary");
            }
            loaded.heads().forEach((id, head) -> {
                if (head != null && id.equals(head.getModelId())) {
                    heads.put(id, head);
                }
            });
        }
        Map<String, ModelGraphResolver.ModelNode> nodes = new LinkedHashMap<>();
        GraphValues values = new GraphValues(stateIndex, historical, cacheTracker);
        for (String id : selected) {
            Entity<?> overlay = staged.get(id);
            ModelHeadState head = heads.get(id);
            if (overlay != null) {
                nodes.put(id, new ModelGraphResolver.ModelNode(
                        id, modelTypeResolver.modelName(overlay.type()), overlay.type(), () -> overlay));
            } else if (head != null && (direction != ModelRelationshipRead.Direction.PARENTS
                                       || roots.contains(id) || !head.isDeleted()
                                       || boundary.before() && head.getStateIndex() == stateIndex)) {
                String name = head.getModelType();
                Class<?> type = modelTypeResolver.knownModelType(name, id).orElse(null);
                // A recursive metadata closure may contain contracts outside the eventual cascade.
                boolean resolved = type != null && !recursive;
                if (resolved) {
                    EntityMetadata.validate(type);
                }
                int position = resolved && direction == ModelRelationshipRead.Direction.CHILDREN
                               && !roots.contains(id) && !boundary.before()
                        ? values.readAhead.addSibling(type, head) : -1;
                nodes.put(id, new ModelGraphResolver.ModelNode(id, name, type,
                        new ModelGraphResolver.HeadValue() {
                            private ModelHeadState previousHead;
                            private boolean previousHeadResolved;

                            @Override public Class<?> type() { return type; }
                            @Override public ModelHeadState head() {
                                if (!boundary.before() || head.getStateIndex() != stateIndex) {
                                    return head;
                                }
                                synchronized (this) {
                                    if (!previousHeadResolved) {
                                        previousHead = loadHeads(List.of(id), ModelReadBoundary.at(stateIndex - 1)).heads().get(id);
                                        previousHeadResolved = true;
                                    }
                                    return previousHead;
                                }
                            }
                            @Override public Entity<?> get() { return get(null, null); }
                            @Override public Entity<?> get(String parentId, String path) {
                                Class<?> valueType = type == null ? modelTypeResolver.knownModelType(name, id).orElse(null) : type;
                                if (valueType == null) {
                                    throw ModelReadException.failure(ModelReadException.Kind.MISSING_MODEL_CONTRACT,
                                            ModelReadException.Operation.RESOLVE_MODEL_TYPE, id, name, null, null,
                                            serializer, null).withRoot(modelIds.size() == 1 ? modelIds.getFirst() : null);
                                }
                                MutationPlan.ResolvedModel target = new MutationPlan.ResolvedModel(
                                        id, valueType, MutationPlan.Access.READ_ONLY,
                                        List.of(EntityMetadata.validate(valueType).entityId().orElseThrow().name()));
                                if (boundary.before() && head.isHistoryComplete() && canReuseRevision(valueType)) {
                                    ModelHeadState selected = head();
                                    if (id.equals(head.getModelId()) && sameStoredModel(head, selected)) {
                                        Entity<?> retained = retainedForTarget(target, selected, stateIndex, true);
                                        if (retained != null) { return retained; }
                                    }
                                }
                                boolean tracked = cacheTracker != null && !historical && !boundary.before()
                                        && EntityMetadata.validate(valueType).rootConfiguration().orElseThrow()
                                                .eventSourced();
                                Entity<?> entity = values.get(target, head, tracked, position, parentId, path);
                                return boundary.before() ? beforeBoundary(entity, stateIndex) : entity;
                            }
                        }));
            } else if (!roots.contains(id) && direction == ModelRelationshipRead.Direction.CHILDREN) {
                throw new EventSourcingException("Graph relationship refers to missing Model head '" + id + "'");
            }
        }
        if (direction == ModelRelationshipRead.Direction.PARENTS) {
            edges.removeIf(edge -> !nodes.containsKey(edge.getParentId())
                                  || staged.containsKey(edge.getParentId()) && staged.get(edge.getParentId()).get() == null);
        }
        Set<String> complete = new LinkedHashSet<>(roots);
        if (recursive || direction == ModelRelationshipRead.Direction.PARENTS) {
            response.getEvents().getStreams().forEach(stream -> complete.add(stream.getModelId()));
            if (!recursive) { complete.addAll(staged.keySet()); }
            // Staged-only nodes and subtrees hidden by the overlay have not supplied complete collections.
            complete.retainAll(selected);
        }
        return new ModelGraphResolver.Relations(pinned, nodes, edges, complete, historical);
    }

    /**
     * Budget for a single relationship query, guarded by its GraphValues. Each requested child permits
     * one outstanding sibling. Only consumption restores that slot, even if an attempted batch failed.
     * Memberships estimate direct replay from the pinned heads, excluding bytes and replay dependencies.
     */
    static final class GraphReadAhead {
        private record Sibling(Class<?> type, ModelHeadState head) {
        }

        private static final int MAX_BATCH = 256;

        private final int membershipLimit;
        // The position captured by each lazy value stays valid when other values are read.
        private final List<Sibling> siblings = new ArrayList<>();
        private final BitSet unread = new BitSet();
        private final Set<Class<?>> requestedTypes = new LinkedHashSet<>();
        /** A null value reserves the ID before replay starts. A concurrent caller can still read it directly. */
        private final Map<String, Entity<?>> ahead = new HashMap<>();
        private boolean mixedTypes;
        private int remaining, requested;
        private int lastPosition = -1, lastStep;
        private long requestedMemberships, outstandingMemberships;

        GraphReadAhead(int membershipLimit) {
            this.membershipLimit = membershipLimit;
        }

        private int addSibling(Class<?> type, ModelHeadState head) {
            // A stream that exhausts the whole budget cannot share a batch.
            if (!head.isHistoryComplete() || head.isDeleted() || head.getSequenceNumber() < 0
                || head.getSequenceNumber() >= membershipLimit - 1) {
                return -1;
            }
            int position = siblings.size();
            mixedTypes |= position > 0 && siblings.getFirst().type() != type;
            unread.set(position);
            remaining++;
            siblings.add(new Sibling(type, head));
            return position;
        }

        private boolean take(int position) {
            if (position < 0 || !unread.get(position)) {
                return false;
            }
            unread.clear(position);
            remaining--;
            return true;
        }

        private int stepFrom(int position) {
            // In a typed selection the gaps between matching children can vary. Follow the
            // direction, and only infer a repeated stride within a single-type collection.
            int delta = position - lastPosition;
            int step = !mixedTypes && delta == lastStep ? delta : Integer.signum(delta);
            lastStep = lastPosition < 0 ? 0 : delta;
            lastPosition = position;
            return step;
        }

        private int next(int position, int step) {
            int from = position + step;
            int next = step < 0 ? unread.previousSetBit(Math.max(-1, from)) : unread.nextSetBit(from);
            // A mixed traversal can revisit earlier children on another path.
            if (next < 0 && requestedTypes.size() > 1) {
                return step < 0 ? unread.previousSetBit(siblings.size() - 1) : unread.nextSetBit(0);
            }
            return next;
        }

        int slotsForNextRead() {
            // Grow by at most the number already requested. Including this read, there must never
            // be more unconsumed siblings than values the caller has asked for.
            int available = requested + 1 - ahead.size();
            return Math.min(MAX_BATCH - 1, Math.min(requested, available));
        }

        boolean fits(ModelHeadState candidate, ModelHeadState target) {
            // Sequence numbers start at zero. Allow gradual growth, but do not use an earlier long read
            // to justify replaying a long sibling alongside a short target.
            long current = target.getSequenceNumber() + 1;
            long size = candidate.getSequenceNumber() + 1;
            long outstanding = outstandingMemberships + size;
            return size <= 2 * current && outstanding <= 2 * (requestedMemberships + current)
                   && current + outstanding <= membershipLimit;
        }

        boolean acceptsType(Class<?> type, Class<?> targetType, int scanRemaining, int slots) {
            // Prefer requested types. Once the caller is traversing mixed types, fill otherwise unused slots.
            return type == targetType || requestedTypes.contains(type)
                   || requestedTypes.size() > 1 && scanRemaining <= slots;
        }

        void request(Class<?> type, ModelHeadState head) {
            requestedTypes.add(type);
            requested++;
            requestedMemberships += head.getSequenceNumber() + 1;
        }

        void reserve(String id, ModelHeadState head) {
            ahead.put(id, null);
            outstandingMemberships += head.getSequenceNumber() + 1;
        }

        Entity<?> consume(String id, Class<?> type, ModelHeadState head) {
            if (!ahead.containsKey(id)) {
                return null;
            }
            outstandingMemberships -= head.getSequenceNumber() + 1;
            request(type, head);
            return ahead.remove(id);
        }

        void loaded(String id, Entity<?> entity) {
            // A concurrent direct read may already have consumed the reservation.
            ahead.replace(id, entity);
        }
    }

    /** Reconstructs lazy child values at the pinned boundary, sharing a bounded budget across traversed paths. */
    private final class GraphValues {
        private final long stateIndex;
        private final boolean historical;
        private final ModelCacheTracker cacheTracker;
        private final GraphReadAhead readAhead = new GraphReadAhead(settings.maxMembershipsPerRequest());
        private record ReadPath(String parentId, String path) {}
        private final Set<ReadPath> requestedPaths = new HashSet<>();

        private GraphValues(long stateIndex, boolean historical, ModelCacheTracker cacheTracker) {
            this.stateIndex = stateIndex;
            this.historical = historical;
            this.cacheTracker = cacheTracker;
        }

        private Entity<?> get(MutationPlan.ResolvedModel target, ModelHeadState head, boolean tracked, int position,
                              String parentId, String path) {
            String id = target.modelId();
            var cached = tracked ? cacheTracker.peekCurrentVersion(id, target.modelType()) : null;
            boolean hit = cached != null && matchesRevision(cached.entity(), target.modelType(), head);
            List<MutationPlan.ResolvedModel> targets;
            Map<String, ModelHeadState> heads;
            synchronized (this) {
                int step = position < 0 ? 1 : readAhead.stepFrom(position);
                boolean firstRead = readAhead.take(position);
                Entity<?> known = readAhead.consume(id, target.modelType(), head);
                if (hit || known != null) {
                    return hit ? cached.entity() : known;
                }
                targets = new ArrayList<>();
                heads = new LinkedHashMap<>();
                targets.add(target);
                heads.put(id, head);
                if (firstRead && requiresReplay(target, historical, head)) {
                    // Reads without placement retain their existing policy; first lookups on known paths stay selective.
                    // Continue to share the bounded budget across paths and types during collection traversal.
                    int extra = parentId == null || !requestedPaths.add(new ReadPath(parentId, path))
                            ? readAhead.slotsForNextRead() : 0;
                    // Inspect at most one batch of unread siblings, even when none fit.
                    int limit = Math.min(readAhead.remaining, GraphReadAhead.MAX_BATCH);
                    int index = position;
                    for (int scan = limit; extra > 0 && scan > 0; scan--) {
                        index = readAhead.next(index, step);
                        if (index < 0) {
                            break;
                        }
                        var candidate = readAhead.siblings.get(index);
                        Class<?> type = candidate.type();
                        ModelHeadState candidateHead = candidate.head();
                        String candidateId = candidateHead.getModelId();
                        if (!readAhead.fits(candidateHead, head)
                            || !readAhead.acceptsType(type, target.modelType(), scan, extra)) {
                            continue;
                        }
                        var metadata = EntityMetadata.validate(type);
                        var candidateTarget = new MutationPlan.ResolvedModel(
                                candidateId, type, MutationPlan.Access.READ_ONLY,
                                List.of(metadata.entityId().orElseThrow().name()));
                        boolean candidateTracked = cacheTracker != null && !historical
                                                   && metadata.rootConfiguration().orElseThrow().eventSourced();
                        // Only siblings that this read would treat exactly as the requested Model join it.
                        if (candidateTracked != tracked || !requiresReplay(candidateTarget, historical, candidateHead)) {
                            continue;
                        }
                        readAhead.take(index);
                        if (tracked && cacheTracker.peekCurrentVersion(candidateId, type)
                                instanceof ModelCacheTracker.CurrentModel current
                            && matchesRevision(current.entity(), type, candidateHead)) {
                            // Its own read finds the cached value.
                            continue;
                        }
                        targets.add(candidateTarget);
                        heads.put(candidateId, candidateHead);
                        readAhead.reserve(candidateId, candidateHead);
                        extra--;
                    }
                    readAhead.request(target.modelType(), head);
                }
            }
            Map<String, ModelCache.Stamp> publications = tracked ? new LinkedHashMap<>() : null;
            Map<String, Entity<?>> entities;
            try {
                entities = reconstructProjection(targets, heads, stateIndex, historical, publications);
            } catch (RuntimeException failure) {
                if (targets.size() == 1) {
                    throw failure;
                }
                // A sibling that cannot be read must only fail the caller that asks for that sibling.
                targets.subList(1, targets.size()).clear();
                if (publications != null) {
                    publications.clear();
                }
                entities = reconstructProjection(targets, Map.of(id, head), stateIndex, historical, publications);
            }
            for (MutationPlan.ResolvedModel loaded : targets) {
                Entity<?> entity = entities.get(loaded.modelId());
                ModelHeadState loadedHead = heads.get(loaded.modelId());
                if (tracked && publications.get(loaded.modelId()) != null && entity instanceof ModelRoot<?> root
                    && loaded.modelId().equals(entity.id().toString())
                    && root.sequenceNumber() == loadedHead.getSequenceNumber()
                    && root.stateIndex() == loadedHead.getStateIndex()) {
                    // Only this exact pinned reconstruction's publication proves the cache reusable.
                    cacheTracker.loaded(loaded.modelId(), loaded.modelType(), stateIndex, publications.get(loaded.modelId()));
                }
                if (loaded != target && entity != null) {
                    synchronized (this) {
                        readAhead.loaded(loaded.modelId(), entity);
                    }
                }
            }
            return entities.get(id);
        }
    }

    /** Resolves and reconstructs one Graph projection through this cursor and its pinned replay session. */
    <T> Graph<T> graph(
            String rootId,
            Class<T> rootType,
            Graph.Options options,
            ModelReadBoundary boundary,
            String namespace,
            Map<String, Entity<?>> staged) {
        Objects.requireNonNull(rootId, "rootId");
        Objects.requireNonNull(rootType, "rootType");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(boundary, "boundary");
        Objects.requireNonNull(staged, "staged");
        if (documentReader == null || repository == null) {
            throw new EventSourcingException(
                    "Graph reconstruction requires a configured document projection and model repository");
        }
        int attempts = 0;
        while (true) {
            try {
                return graphAtBoundary(
                        rootId, rootType, options, boundary,
                        namespace, staged, boundary.historical());
            } catch (ModelReadException failure) {
                throw failure.withRoot(rootId);
            } catch (GraphBoundaryMovedException failure) {
                if (boundary.historical()
                    || ++attempts >= MAX_CURRENT_GRAPH_RECONSTRUCTION_ATTEMPTS) {
                    throw failure;
                }
            }
        }
    }

    <T> Graph<T> graphAtBoundary(
            String rootId,
            Class<T> rootType,
            Graph.Options options,
            ModelReadBoundary boundary,
            String namespace,
            Map<String, Entity<?>> staged, boolean historicalBoundary) {
        return graphAtBoundary(rootId, rootType, options, boundary, namespace, staged, historicalBoundary, null);
    }

    <T> Graph<T> graphAtBoundary(
            String rootId, Class<T> rootType, Graph.Options options, ModelReadBoundary boundary,
            String namespace, Map<String, Entity<?>> staged, boolean historicalBoundary, Entity<?> resolvedRoot) {
        GetModelGraph request = new GetModelGraph(
                rootId, boundary, options.maxDepth(), options.maxModels(), 0, 0L, false).withDocumentVersionTypes(documentVersionTypes());
        GetModelGraphResult response = getModelGraph(request);
        GetModelEventsResult graphEvents = response.getEvents();
        long stateIndex = graphEvents.getStateIndex();
        List<ModelEventStream> streams = graphEvents.getStreams();
        LinkedHashMap<String, ModelHeadState> heads = new LinkedHashMap<>();
        streams.forEach(stream -> heads.put(stream.getModelId(), stream.getHead()));
        List<String> missingHeads = streams.stream()
                .filter(stream -> stream.getHead() == null)
                .map(ModelEventStream::getModelId)
                .toList();
        if (!missingHeads.isEmpty()) {
            LoadResult loaded = loadHeads(
                    missingHeads, ModelReadBoundary.at(stateIndex));
            if (loaded.stateIndex() != stateIndex) {
                throw new GraphBoundaryMovedException(
                        "Model graph moved from state index %d to %d while resolving heads"
                                .formatted(stateIndex, loaded.stateIndex()));
            }
            heads.putAll(loaded.heads());
        }
        List<MutationPlan.ResolvedModel> targets = new ArrayList<>(streams.size());
        for (ModelEventStream stream : streams) {
            if (resolvedRoot != null && rootId.equals(stream.getModelId())) {
                continue;
            }
            Class<?> modelType = graphModelType(
                    stream, heads.get(stream.getModelId()), rootId, rootType);
            targets.add(new MutationPlan.ResolvedModel(
                    stream.getModelId(), modelType, MutationPlan.Access.READ_ONLY,
                    List.of(EntityMetadata.validate(modelType).entityId().orElseThrow().name())));
        }
        List<String> unresolvedDocumentHeads = targets.stream()
                .filter(target -> !EntityMetadata.validate(target.modelType())
                        .rootConfiguration().orElseThrow().eventSourced())
                .map(MutationPlan.ResolvedModel::modelId)
                .filter(modelId -> heads.get(modelId) == null
                                   || heads.get(modelId).isHistoryComplete())
                .toList();
        if (!unresolvedDocumentHeads.isEmpty()) {
            LoadResult loaded = loadHeads(
                    unresolvedDocumentHeads, ModelReadBoundary.at(stateIndex));
            if (loaded.stateIndex() != stateIndex) {
                throw new GraphBoundaryMovedException(
                        "Model graph moved from state index %d to %d while resolving document heads"
                                .formatted(stateIndex, loaded.stateIndex()));
            }
            unresolvedDocumentHeads.forEach(heads::remove);
            heads.putAll(loaded.heads());
        }
        Map<String, Entity<?>> models = selectedProjection(targets, heads, stateIndex, historicalBoundary, boundary.before());
        Entity<?> stagedRoot = staged.get(rootId);
        if (stagedRoot instanceof io.fluxzero.sdk.modeling.PersistedRoot<?> persisted
            && persisted.sequenceNumber() < 0L && !models.containsKey(rootId)) {
            models.put(rootId, ImmutableModelRoot.initial(
                    rootId, (Class) stagedRoot.type(),
                    EntityMetadata.validate(stagedRoot.type()).entityId().orElseThrow().name(), null));
        }
        if (resolvedRoot != null) {
            models.put(rootId, resolvedRoot);
        }
        ModelReadBoundary resolvedBoundary = boundary.resolved(stateIndex);
        return Graphs.compose(
                rootId, stateIndex, models, response.getEdges(), repository, historicalBoundary,
                resolvedBoundary,
                namespace, rootType, options, staged,
                candidate -> graph(
                        candidate.id().toString(), (Class) candidate.type(), Graph.Options.DEFAULT,
                        resolvedBoundary, namespace, Map.of()));
    }

    private Map<String, Entity<?>> selectedProjection(List<MutationPlan.ResolvedModel> targets,
                                                       Map<String, ModelHeadState> heads, long stateIndex,
                                                       boolean historical, boolean before) {
        if (!before) { return reconstructProjection(targets, heads, stateIndex, historical); }
        // Relationships are selected at the original boundary. For Models changed at that boundary,
        // the value needs the preceding durable head, even if the inclusive revision is absent from the cache.
        Set<String> changed = new LinkedHashSet<>();
        for (var target : targets) {
            ModelHeadState head = heads.get(target.modelId());
            if (head != null && head.isHistoryComplete() && head.getStateIndex() == stateIndex
                && canReuseRevision(target.modelType()) && modelCache.containsKey(head.getModelId())) {
                changed.add(head.getModelId());
            }
        }
        Function<List<MutationPlan.ResolvedModel>, ReconstructionBatch> fallback = missing -> {
            var values = reconstructProjection(missing, heads, stateIndex, historical);
            values.replaceAll((id, entity) -> beforeBoundary(entity, stateIndex));
            return new ReconstructionBatch(stateIndex, values, Map.of());
        };
        if (changed.isEmpty()) { return fallback.apply(targets).entities(); }
        var previous = loadHeads(List.copyOf(changed), ModelReadBoundary.at(stateIndex - 1));
        Map<String, ModelHeadState> selected = new LinkedHashMap<>();
        heads.forEach((id, head) -> {
            ModelHeadState prior = head == null ? null : previous.heads().get(head.getModelId());
            if (sameStoredModel(head, prior)) {
                selected.put(id, prior);
            }
        });
        return reuseRetained(targets, selected, stateIndex, true, fallback).entities();
    }

    private LinkedHashMap<String, Entity<?>> reconstructProjection(
            List<MutationPlan.ResolvedModel> targets,
            Map<String, ModelHeadState> heads,
            long stateIndex,
            boolean historicalBoundary) {
        return reconstructProjection(targets, heads, stateIndex, historicalBoundary, null);
    }

    private LinkedHashMap<String, Entity<?>> reconstructProjection(
            List<MutationPlan.ResolvedModel> targets,
            Map<String, ModelHeadState> heads,
            long stateIndex,
            boolean historicalBoundary,
            Map<String, ModelCache.Stamp> cachePublications) {
        List<MutationPlan.ResolvedModel> replayTargets = new ArrayList<>();
        List<MutationPlan.ResolvedModel> documentTargets = new ArrayList<>();
        targets.forEach(target -> (requiresReplay(
                target, historicalBoundary, heads.get(target.modelId()))
                ? replayTargets : documentTargets).add(target));
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        if (!replayTargets.isEmpty()) {
            var window = ReplayWindow.complete(ModelReadBoundary.at(stateIndex));
            boolean publish = !historicalBoundary || cachePublications != null;
            ReconstructionBatch reconstructed;
            if (heads.isEmpty() || cachePublications != null) {
                reconstructed = session().reconstruct(replayTargets, window, publish);
            } else {
                reconstructed = reuseRetained(replayTargets, heads, stateIndex, historicalBoundary, missing -> {
                    // Older Graph responses may omit head metadata. Preserve their independent stream lookup.
                    boolean verifySelection = missing.size() < replayTargets.size() && missing.stream().allMatch(target -> {
                        ModelHeadState head = heads.get(target.modelId());
                        return head != null && head.isHistoryComplete() && head.getModelType() != null
                               && head.getSequenceNumber() >= 0;
                    });
                    return session().reconstruct(missing, window, publish, null, null, verifySelection ? heads : null,
                                                 null, null);
                });
            }
            if (reconstructed.stateIndex() != stateIndex) {
                throw new GraphBoundaryMovedException(
                        "Model graph moved from state index %d to %d during reconstruction"
                                .formatted(stateIndex, reconstructed.stateIndex()));
            }
            result.putAll(reconstructed.entities());
            if (cachePublications != null) {
                cachePublications.putAll(reconstructed.cachePublications());
            }
        }
        for (MutationPlan.ResolvedModel target : documentTargets) {
            ModelHeadState expected = heads.get(target.modelId());
            result.put(target.modelId(), loadGraphDocument(target, expected, stateIndex));
        }
        return result;
    }

    /** Only unresolved targets enter replay. Keep the caller's order and its publication fences for misses. */
    private ReconstructionBatch reuseRetained(List<MutationPlan.ResolvedModel> targets, Map<String, ModelHeadState> heads,
                                              long boundary, boolean includeLatest,
                                              Function<List<MutationPlan.ResolvedModel>, ReconstructionBatch> replay) {
        if (!(modelCache instanceof ModelCache)) { return replay.apply(targets); }
        Map<String, Entity<?>> values = new LinkedHashMap<>();
        List<MutationPlan.ResolvedModel> missing = new ArrayList<>();
        for (var target : targets) {
            Entity<?> retained = retainedForTarget(target, heads.get(target.modelId()), boundary, includeLatest);
            if (retained == null) { missing.add(target); }
            else { values.put(target.modelId(), retained); }
        }
        if (values.isEmpty()) { return replay.apply(targets); }
        if (missing.isEmpty()) { return new ReconstructionBatch(boundary, values, Map.of()); }
        ReconstructionBatch loaded = replay.apply(missing);
        values.putAll(loaded.entities());
        return new ReconstructionBatch(loaded.stateIndex(), ordered(targets, values), loaded.cachePublications());
    }

    private static Map<String, Entity<?>> ordered(
            List<MutationPlan.ResolvedModel> targets,
            Map<String, Entity<?>> values) {
        LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
        targets.forEach(target -> result.put(
                target.modelId(), values.get(target.modelId())));
        return result;
    }

    private Entity<?> retainedForTarget(MutationPlan.ResolvedModel target, ModelHeadState head, long boundary,
                                        boolean includeLatest) {
        if (head == null || head.getModelType() == null || !canReuseRevision(target.modelType())) { return null; }
        Entity<?> retained = retainedRevision(head, target.modelType(), boundary,
                includeLatest || !target.modelId().equals(head.getModelId()));
        if (retained == null || modelTypeResolver == null) { return null; }
        return head.getModelType().equals(modelTypeResolver.modelName(target.modelType())) ? retained : null;
    }

    private Entity<?> loadGraphDocument(
            MutationPlan.ResolvedModel target,
            ModelHeadState expected, long stateIndex) {
        DocumentVersion document = graphDocument(target, expected, stateIndex);
        ModelHeadState actual = document.head();
        if (!Objects.equals(expected, actual)
            && expected != null && !expected.isHistoryComplete()
            && (actual == null || actual.getStateIndex() < expected.getStateIndex())
            && awaitMaterializedBoundary(expected.getStateIndex())
               >= expected.getStateIndex()) {
            document = graphDocument(target, expected, stateIndex);
        }
        if (!matchesDocumentHead(expected, document.head())) {
            throw new GraphBoundaryMovedException(
                    "Document model '%s' moved while reconstructing graph boundary"
                            .formatted(target.modelId()), target.modelId());
        }
        return document.entity();
    }

    private static boolean matchesDocumentHead(ModelHeadState expected, ModelHeadState actual) {
        return Objects.equals(expected, actual) && (expected == null || expected.getDocumentVersion() == null
                || actual.getDocumentVersion() == null || expected.getDocumentVersion().equals(actual.getDocumentVersion()));
    }

    private Set<String> documentVersionTypes() {
        return modelCache instanceof ModelCache cache ? cache.documentVersionTypes() : Set.of();
    }

    private DocumentVersion graphDocument(MutationPlan.ResolvedModel target, ModelHeadState expected, long stateIndex) {
        String id = target.modelId();
        Class<?> type = target.modelType();
        if (expected == null || expected.isDeleted() || !id.equals(expected.getModelId())
            || !(modelCache instanceof ModelCache cache) || !EntityMetadata.of(type).rootConfiguration().orElseThrow().cached()) {
            return documentReader.load(id, type, false);
        }
        var stamp = cache.stamp(id);
        if (stamp != null && expected.getDocumentVersion() != null
            && expected.getDocumentVersion().equals(stamp.documentVersion)) {
            Entity<?> cached = cache.get(id, stamp);
            if (matchesRevision(cached, type, expected)) { return new DocumentVersion(cached, expected); }
        }
        try (var token = cache.beginRead(id)) {
            DocumentVersion loaded = documentReader.load(id, type, false);
            if (matchesDocumentHead(expected, loaded.head()) && loaded.head().getDocumentVersion() != null) {
                cache.publish(token, loaded.entity(), stateIndex, loaded.head());
            }
            return loaded;
        }
    }

    /** Whether a read failed because its Model can no longer be read at the requested boundary. */
    static boolean readMoved(Throwable failure) {
        // A client or the application can have wrapped the failure. The limit guards against a circular chain.
        return Stream.iterate(failure, Objects::nonNull, Throwable::getCause).limit(100)
                .anyMatch(cause -> cause instanceof GraphBoundaryMovedException
                        || cause instanceof IncompleteDocumentBoundaryException
                        || cause instanceof ServiceException service && service.getModelHistoryUnavailable() != null);
    }

    static final class GraphBoundaryMovedException extends EventSourcingException {
        final String documentModelId;

        private GraphBoundaryMovedException(String message) {
            this(message, null);
        }

        private GraphBoundaryMovedException(String message, String documentModelId) {
            super(message);
            this.documentModelId = documentModelId;
            CommitAttempt.noteMovedRead();
        }
    }

    private static boolean requiresReplay(MutationPlan.ResolvedModel target, boolean historicalBoundary) {
        return requiresReplay(target, historicalBoundary, null);
    }

    /**
     * An incomplete durable head identifies an authoritative document without replayable history. Its exactness is
     * proven immediately afterwards by comparing that head with the document that was actually loaded.
     */
    private static boolean requiresReplay(
            MutationPlan.ResolvedModel target,
            boolean historicalBoundary,
            ModelHeadState head) {
        return EntityMetadata.validate(target.modelType()).rootConfiguration()
                       .orElseThrow().eventSourced()
               || historicalBoundary && (head == null || head.isHistoryComplete());
    }

    private Class<?> graphModelType(
            ModelEventStream stream,
            ModelHeadState head,
            String rootId,
            Class<?> rootType) {
        String storedType = head == null ? null : head.getModelType();
        if (storedType == null) {
            if (stream.getModelId().equals(rootId)) {
                return rootType;
            }
            throw new EventSourcingException(
                    "Graph child '%s' has no stored model type".formatted(stream.getModelId()));
        }
        Class<?> result;
        try { result = modelType(storedType, stream.getModelId()); }
        catch (ModelReadException failure) { throw failure.withRoot(rootId); }
        if (stream.getModelId().equals(rootId) && !rootType.isAssignableFrom(result)) {
            throw new EventSourcingException(
                    "Graph root '%s' has stored type %s instead of %s"
                            .formatted(rootId, result.getName(), rootType.getName()));
        }
        return result;
    }

    Class<?> modelType(String storedType, String modelId) {
        if (storedType == null || storedType.isBlank()) {
            throw ModelReadException.failure(ModelReadException.Kind.INVALID_DATA,
                    ModelReadException.Operation.RESOLVE_MODEL_TYPE, modelId, storedType, null, null, serializer,
                    new EventSourcingException("Model '%s' has no stored type metadata".formatted(modelId)));
        }
        Class<?> result = null;
        try {
            if (modelTypeResolver == null) {
                throw new IllegalStateException("No application Model type catalog is configured");
            }
            result = modelTypeResolver.modelType(storedType, modelId);
            EntityMetadata.validate(result);
            return result;
        } catch (Throwable failure) {
            boolean missing = false;
            if (modelTypeResolver != null && result == null) {
                try { missing = modelTypeResolver.knownModelType(storedType, modelId).isEmpty(); }
                catch (RuntimeException | LinkageError ignored) { /* Preserve the original catalog failure. */ }
            }
            throw ModelReadException.failure(missing ? ModelReadException.Kind.MISSING_MODEL_CONTRACT
                                                     : ModelReadException.Kind.CATALOG_FAILURE,
                    ModelReadException.Operation.RESOLVE_MODEL_TYPE, modelId, storedType, result, null, serializer, failure);
        }
    }

    @SuppressWarnings("unchecked")
    private Entity<?> withHead(Entity<?> entity, ModelHeadState head, Entity<?> previous) {
        return ImmutableModelRoot.revision(
                entity.id(), (Class<Object>) entity.type(), entity.idProperty(), entity.get(),
                entityHelper, serializer, null, null, entity.timestamp(),
                head.getSequenceNumber(), head.getStateIndex(), castPrevious(previous))
                .withDeadlines(DeadlineMetadata.get(entity));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private Entity<?> beforeBoundary(Entity<?> entity, long stateIndex) {
        if (!(entity instanceof ModelRoot<?> root) || root.stateIndex() != stateIndex) {
            return entity;
        }
        Entity<?> previous = root.previous();
        if (root.sequenceNumber() > 0 && stateIndex >= 0 && root.rootConfiguration().eventSourced()
            && (!(previous instanceof ModelRoot<?> prior) || prior.sequenceNumber() != root.sequenceNumber() - 1
                || !prior.type().equals(root.type()) || !prior.id().toString().equals(root.id().toString())
                || prior.stateIndex() < 0 || prior.stateIndex() >= stateIndex)) {
            // A local commit may have linked an older cached base across a remote update.
            // Select the durable before-state when the immediate predecessor is absent.
            var target = new MutationPlan.ResolvedModel(entity.id().toString(), entity.type(),
                    MutationPlan.Access.READ_ONLY, List.of(entity.idProperty()));
            previous = reconstructProjection(List.of(target), Map.of(), stateIndex - 1, true).get(target.modelId());
        }
        return previous != null ? previous : ImmutableModelRoot.initial(
                entity.id(), (Class) entity.type(),
                EntityMetadata.validate(entity.type()).entityId().orElseThrow().name(), null,
                entityHelper, serializer);
    }

    AncestorResult resolveAncestors(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor) {
        return resolveAncestors(
                resolution, boundary, stagedValues, pendingAncestor,
                true, false, false,
                COMMIT_ANCESTOR_MAX_DEPTH, COMMIT_ANCESTOR_MAX_MODELS);
    }

    AncestorResult resolveAncestors(
            MutationPlan.Resolution resolution,
            ModelReadBoundary boundary,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor,
            boolean requireAncestors,
            boolean closestAncestorsOnly,
            boolean allowMultipleAncestors,
            int maxDepth,
            int maxModels) {
        if (resolution.models().isEmpty()) {
            throw new IllegalStateException(
                    "Ancestor injection requires at least one direct model target from which to traverse");
        }
        LinkedHashSet<String> roots = new LinkedHashSet<>();
        resolution.models().forEach(target -> roots.add(target.modelId()));
        LinkedHashMap<String, Object> effectiveStagedValues = new LinkedHashMap<>(stagedValues);
        Map<String, Class<?>> stagedTypes;
        List<ModelGraphEdge> stagedEdges;
        GetModelGraphResult graph;
        for (int expansion = 0; ; expansion++) {
            if (maxDepth >= 0 && expansion > maxDepth) {
                throw new IllegalStateException(
                        "Message-batch ancestor overlay exceeds maximum depth " + maxDepth);
            }
            LinkedHashSet<String> requestRoots = new LinkedHashSet<>(roots);
            stagedTypes = new LinkedHashMap<>();
            stagedEdges = new ArrayList<>();
            for (Map.Entry<String, Object> entry : effectiveStagedValues.entrySet()) {
                requestRoots.add(entry.getKey());
                Object value = entry.getValue();
                if (value == null) {
                    continue;
                }
                EntityMetadata metadata = EntityMetadata.validate(value.getClass());
                stagedTypes.put(entry.getKey(), value.getClass());
                for (EntityMetadata.ParentRelationship relationship :
                        metadata.parentRelationships(entry.getKey(), value)) {
                    requestRoots.add(relationship.parentId());
                    stagedEdges.add(relationship.asGraphEdge(entry.getKey()));
                }
            }
            if (maxModels >= 0 && requestRoots.size() > maxModels) {
                throw new IllegalStateException(
                        "Model commit requires more than %d ancestor traversal roots".formatted(maxModels));
            }
            graph = getModelGraph(GetModelGraph.ancestors(
                    List.copyOf(requestRoots), boundary, maxDepth, maxModels, 0, 0L));
            if (pendingAncestor == null || !addPendingAncestorValues(
                    requestRoots, graph, effectiveStagedValues, pendingAncestor)) {
                break;
            }
        }
        List<ModelGraphEdge> edges = new ArrayList<>(graph.getEdges());
        if (!effectiveStagedValues.isEmpty()) {
            edges.removeIf(edge -> effectiveStagedValues.containsKey(edge.getChildId()));
            edges.addAll(stagedEdges);
        }
        Map<String, ModelHeadState> heads = new LinkedHashMap<>();
        graph.getEvents().getStreams().forEach(stream -> {
            if (stream.getHead() != null) {
                heads.put(stream.getModelId(), stream.getHead());
            }
        });
        AncestorResult result = selectAncestors(
                resolution, roots, edges, heads, stagedTypes, effectiveStagedValues,
                graph.getEvents().getStateIndex(), requireAncestors, closestAncestorsOnly, allowMultipleAncestors, maxDepth, maxModels);
        return effectiveStagedValues.isEmpty() && edges.size() <= RETAINED_ANCESTRY_MAX_EDGES
                ? new AncestorResult(result.stateIndex(), result.resolution(), result.reads(), new Ancestry(
                        result.stateIndex(), List.copyOf(edges), Map.copyOf(heads)))
                : result;
    }

    /**
     * Selects the declared ancestor dependencies from relationships observed at one state boundary.
     * {@code stagedValues} is {@code null} for relationships that were retained rather than read at that boundary:
     * a missing ancestor is then always reported, so the caller reads storage before anything is concluded from it.
     */
    private AncestorResult selectAncestors(
            MutationPlan.Resolution resolution,
            Set<String> roots,
            List<ModelGraphEdge> edges,
            Map<String, ModelHeadState> heads,
            Map<String, Class<?>> stagedTypes,
            Map<String, Object> stagedValues,
            long stateIndex,
            boolean requireAncestors,
            boolean closestAncestorsOnly,
            boolean allowMultipleAncestors,
            int maxDepth,
            int maxModels) {
        List<Graphs.AncestorPlacement> reachable =
                Graphs.ancestors(roots, edges, maxDepth, maxModels);
        Map<String, Graphs.AncestorPlacement> reachableById = reachable.stream().collect(
                java.util.stream.Collectors.toMap(
                        Graphs.AncestorPlacement::id, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        Map<String, Class<?>> knownTypes = new LinkedHashMap<>();
        resolution.models().forEach(target -> knownTypes.put(target.modelId(), target.modelType()));
        knownTypes.putAll(stagedTypes);
        for (Graphs.AncestorPlacement placement : reachable) {
            String modelId = placement.id();
            Class<?> storedType = resolveAncestorType(
                    modelId, heads.get(modelId), placement.incoming());
            if (storedType != null) {
                knownTypes.merge(modelId, storedType,
                                 (left, right) -> EntityMetadata.compatibleTypes(left, right)
                                         ? left.isAssignableFrom(right) ? right : left
                                         : incompatibleStoredTypes(modelId, left, right));
            }
        }
        LinkedHashMap<String, MutationPlan.ResolvedModel> selected = new LinkedHashMap<>();
        resolution.models().forEach(target -> selected.put(target.modelId(), target));
        for (MutationPlan.AncestorDependency dependency : resolution.ancestorDependencies()) {
            List<String> candidates = reachable.stream()
                    .map(Graphs.AncestorPlacement::id)
                    .filter(modelId -> {
                        Class<?> actualType = knownTypes.get(modelId);
                        return actualType == null
                               || EntityMetadata.compatibleTypes(dependency.modelType(), actualType);
                    })
                    .filter(modelId -> dependency.association() == null
                                       || reachableById.get(modelId).incoming().stream().anyMatch(
                            edge -> dependency.association().equals(edge.getPath())))
                    .toList();
            if (closestAncestorsOnly && candidates.size() > 1) {
                int closestDepth = candidates.stream()
                        .mapToInt(candidate -> reachableById.get(candidate).depth()).min().orElseThrow();
                candidates = candidates.stream()
                        .filter(candidate -> reachableById.get(candidate).depth() == closestDepth).toList();
            }
            if (candidates.isEmpty()) {
                if (!requireAncestors || !dependency.required()) {
                    continue;
                }
                Map<String, Object> staged = stagedValues;
                if (staged != null && dependency.assertion() && dependency.association() == null
                    && roots.stream().noneMatch(root -> staged.containsKey(root)
                        ? staged.get(root) != null : heads.get(root) != null && !heads.get(root).isDeleted()
                                && resolution.models().stream().noneMatch(target -> target.modelId().equals(root)
                                        && aliasOfOtherModel(target, root, heads.get(root))))) {
                    // No Model exists to hang the ancestor from: an ID that is only an alias of another Model type
                    // is as absent as an unused one. The assertion is left without this dependency and
                    // is skipped, so the apply reports its own missing Model. Applies and interceptors keep the
                    // error, as does an explicit qualifier that matches nothing: it names a property or path.
                    continue;
                }
                throw new IllegalStateException(
                        "No reachable ancestor of type %s%s was found for %s from model roots %s"
                                .formatted(
                                        dependency.modelType().getName(),
                                        dependency.association() == null ? ""
                                                : " at @Parent.pathInParent '" + dependency.association() + "'",
                                        dependency.handler(), roots));
            }
            if (candidates.size() > 1 && !allowMultipleAncestors) {
                throw new IllegalStateException(
                        "Multiple reachable ancestors of type %s%s were found for %s: %s. "
                                .formatted(
                                        dependency.modelType().getName(),
                                        dependency.association() == null ? ""
                                                : " at @Parent.pathInParent '" + dependency.association() + "'",
                                        dependency.handler(), candidates)
                        + "Qualify the parameter with @Association(\"parentPath\").");
            }
            for (String modelId : candidates) {
                Class<?> modelType = knownTypes.getOrDefault(modelId, dependency.modelType());
                EntityMetadata.validate(modelType);
                String sourceProperty = dependency.association() == null
                        ? EntityMetadata.validate(modelType).entityId().orElseThrow().name()
                        : dependency.association();
                MutationPlan.merge(
                        selected, new MutationPlan.ResolvedModel(
                                modelId, modelType, dependency.access(),
                                List.of(sourceProperty)));
            }
        }
        return new AncestorResult(
                stateIndex,
                resolution.withResolvedModels(List.copyOf(selected.values())),
                new ModelAncestorResolver.AncestorReads(stateIndex,
                        java.util.stream.Stream.concat(roots.stream(), reachable.stream().map(Graphs.AncestorPlacement::id))
                                .collect(java.util.stream.Collectors.toSet()), knownTypes), null);
    }

    /**
     * Reuses the ancestor relationships last observed for one Model when the tracker proves that neither it nor any
     * Model in that ancestry was created, deleted or re-parented since. Returns {@code null} when the stored
     * relationships must be read again.
     */
    private CommitAttempt reuseAncestry(
            MutationPlan.Resolution resolution,
            Function<String, Entity<?>> pendingAncestor,
            ModelCacheTracker cacheTracker) {
        String rootId = resolution.models().getFirst().modelId();
        if (!(cacheTracker.ancestry(rootId) instanceof Ancestry ancestry)) {
            return null;
        }
        AncestorResult selection;
        try {
            selection = selectAncestors(
                    resolution, Set.of(rootId), ancestry.edges(), ancestry.heads(), Map.of(), null,
                    ancestry.stateIndex(),
                    true, false, false, COMMIT_ANCESTOR_MAX_DEPTH, COMMIT_ANCESTOR_MAX_MODELS);
        } catch (IllegalStateException unresolved) {
            // Report a missing or ambiguous ancestor only from relationships read at the current boundary.
            return null;
        }
        List<MutationPlan.ResolvedModel> targets = selection.resolution().models();
        if (requiresStoredReadTypes(targets)) {
            return null;
        }
        Map<String, Class<?>> types = new LinkedHashMap<>(selection.reads().modelTypes());
        targets.forEach(target -> types.put(target.modelId(), target.modelType()));
        Set<String> ancestryIds = selection.reads().parentCollections();
        Set<String> selected = new java.util.HashSet<>();
        targets.forEach(target -> selected.add(target.modelId()));
        Map<String, Entity<?>> current = new LinkedHashMap<>();
        long validThrough = Long.MAX_VALUE;
        long observedCursor = Long.MAX_VALUE;
        long latestModelStateIndex = -1L;
        for (String modelId : ancestryIds) {
            Class<?> modelType = types.get(modelId);
            if (modelType == null || pendingAncestor != null && pendingAncestor.apply(modelId) != null) {
                return null;
            }
            // A stale selected value awaits its pending refresh like any direct target. A Model that only links
            // the ancestry must not have its value refreshed on behalf of this read.
            ModelCacheTracker.CurrentModel model = selected.contains(modelId)
                    ? cacheTracker.currentVersion(modelId, modelType)
                    : cacheTracker.peekCurrentVersion(modelId, modelType);
            if (model == null || model.entity().isEmpty() || model.modelStateIndex() < 0L) {
                return null;
            }
            current.put(modelId, model.entity());
            validThrough = Math.min(validThrough, model.validThrough());
            observedCursor = Math.min(observedCursor, model.observedCursor());
            latestModelStateIndex = Math.max(latestModelStateIndex, model.modelStateIndex());
        }
        // The tracker has classified every update through its cursor; a value proven beyond it has not been.
        // Relationships observed after the boundary of the values could pair a later ancestry with earlier values.
        if (latestModelStateIndex > validThrough || validThrough > observedCursor
            || ancestry.stateIndex() > validThrough) {
            return null;
        }
        for (String modelId : ancestryIds) {
            if (!cacheTracker.relationshipsRetainedSince(modelId, ancestry.stateIndex())) {
                return null;
            }
        }
        Map<String, Entity<?>> loaded = new LinkedHashMap<>();
        for (MutationPlan.ResolvedModel target : targets) {
            Entity<?> entity = current.get(target.modelId());
            if (entity == null) {
                return null;
            }
            loaded.put(target.modelId(), entity);
        }
        return CommitAttempt.create(validThrough, selection.resolution(), loaded).atCachedBoundary().withAncestorReads(
                new ModelAncestorResolver.AncestorReads(
                        validThrough, selection.reads().parentCollections(), selection.reads().modelTypes()));
    }

    private boolean addPendingAncestorValues(
            Collection<String> requestRoots,
            GetModelGraphResult graph,
            Map<String, Object> stagedValues,
            Function<String, Entity<?>> pendingAncestor) {
        LinkedHashSet<String> candidateIds = new LinkedHashSet<>(requestRoots);
        graph.getEvents().getStreams().forEach(
                stream -> candidateIds.add(stream.getModelId()));
        graph.getEdges().forEach(edge -> {
            candidateIds.add(edge.getChildId());
            candidateIds.add(edge.getParentId());
        });
        boolean changed = false;
        for (String modelId : candidateIds) {
            if (stagedValues.containsKey(modelId)) {
                continue;
            }
            Entity<?> pending = pendingAncestor.apply(modelId);
            if (pending != null) {
                stagedValues.put(modelId, pending.get());
                changed = true;
            }
        }
        return changed;
    }

    private Class<?> resolveAncestorType(
            String modelId,
            ModelHeadState head,
            List<ModelGraphEdge> incoming) {
        LinkedHashSet<String> storedTypes = new LinkedHashSet<>();
        if (head != null && head.getModelType() != null) {
            storedTypes.add(head.getModelType());
        }
        incoming.stream().map(ModelGraphEdge::getParentType)
                .filter(Objects::nonNull).forEach(storedTypes::add);
        Class<?> result = null;
        for (String storedType : storedTypes) {
            Class<?> candidate = modelType(storedType, modelId);
            result = result == null ? candidate
                    : EntityMetadata.compatibleTypes(result, candidate)
                            ? result.isAssignableFrom(candidate) ? candidate : result
                            : incompatibleStoredTypes(modelId, result, candidate);
        }
        return result;
    }

    private static Class<?> incompatibleStoredTypes(
            String modelId,
            Class<?> left,
            Class<?> right) {
        throw new EventSourcingException(
                "Model ancestor '%s' is described by incompatible types %s and %s"
                        .formatted(modelId, left.getName(), right.getName()));
    }

    /**
     * States that the outermost rebuild on this thread has already read for its applies. An apply that reads Models which
     * the same update changed makes each of their rebuilds read the others again, one update earlier. Without these
     * states the number of reads would grow exponentially with the number of updates. A fixed limit would bring that back
     * for longer histories, so the references are soft: only a shortage of memory discards states before the rebuild ends.
     */
    private static final ThreadLocal<Map<ReplayedKey, NavigableMap<Long, SoftReference<Entity<?>>>>> replayedStates =
            new ThreadLocal<>();

    /**
     * The same for states within one commit: what a later update of that commit reads can include changes of its earlier
     * updates, without those that other commits made in between. The states are ordered by the update that read them.
     */
    private static final ThreadLocal<Map<PrefixKey, NavigableMap<Integer, SoftReference<Entity<?>>>>> replayedPrefixes =
            new ThreadLocal<>();

    /** What each cache had removed before the outermost rebuild read its first state. */
    private static final ThreadLocal<Map<ModelReplayCursor, ModelCache.Removals>> replayedSince = new ThreadLocal<>();

    private <T> T sharingReplayedStates(ModelCache.Removals removals, Supplier<T> rebuild) {
        if (replayedStates.get() != null) {
            replayedSince.get().putIfAbsent(this, removals);
            return rebuild.get();
        }
        replayedStates.set(new HashMap<>());
        replayedPrefixes.set(new HashMap<>());
        replayedSince.set(new HashMap<>());
        replayedSince.get().put(this, removals);
        try {
            return rebuild.get();
        } finally {
            replayedStates.remove();
            replayedPrefixes.remove();
            replayedSince.remove();
        }
    }

    private void rememberReplayedState(MutationPlan.ResolvedModel target, Entity<?> entity) {
        var states = replayedStates.get();
        if (states != null && entity.sequenceNumber() >= 0L) {
            states.computeIfAbsent(new ReplayedKey(this, target.modelId(), target.modelType()), ignored -> new TreeMap<>())
                    .put(stateIndex(entity), new SoftReference<>(entity));
        }
    }

    private void rememberReplayedState(MutationPlan.ResolvedModel target, Entity<?> entity, ReplayWindow window) {
        if (!window.prefix() || stateIndex(entity) <= window.baseStateIndex()) {
            rememberReplayedState(target, entity);
        } else if (replayedPrefixes.get() != null) {
            replayedPrefixes.get().computeIfAbsent(new PrefixKey(this, target, window), ignored -> new TreeMap<>())
                    .put(window.prefixSubstep(), new SoftReference<>(entity));
        }
    }

    /** Returns the latest state of a Model that the surrounding rebuild has read and that the given window includes. */
    private Entity<?> replayedState(MutationPlan.ResolvedModel target, ReplayWindow window) {
        var states = replayedStates.get();
        if (states == null || window.baseStateIndex() == null) { return null; }
        if (window.prefix()) {
            Entity<?> state = latest(replayedPrefixes.get().get(new PrefixKey(this, target, window)), window.prefixSubstep());
            if (state != null) { return state; }
        }
        return latest(states.get(new ReplayedKey(this, target.modelId(), target.modelType())), window.baseStateIndex());
    }

    private static <K> Entity<?> latest(NavigableMap<K, SoftReference<Entity<?>>> known, K boundary) {
        var entry = known == null ? null : known.floorEntry(boundary);
        while (entry != null) {
            Entity<?> state = entry.getValue().get();
            if (state != null) { return state; }
            entry = known.lowerEntry(entry.getKey());
        }
        return null;
    }

    /** Applications and namespaces have their own cursor. */
    private record ReplayedKey(ModelReplayCursor cursor, String modelId, Class<?> modelType) {
    }

    private record PrefixKey(ReplayedKey model, String commitId, long readStateIndex) {
        private PrefixKey(ModelReplayCursor cursor, MutationPlan.ResolvedModel target, ReplayWindow window) {
            this(new ReplayedKey(cursor, target.modelId(), target.modelType()), window.prefixCommitId(),
                 window.baseStateIndex());
        }
    }

    final class Session {
        private final Map<String, Entity<?>> deferredCacheUpdates;
        private final LongSupplier replayStorageFence = this::replayStorageFence;
        private volatile long observedStorageBoundary = Long.MIN_VALUE;
        private volatile boolean retryStoredTypes;

        private Session(Map<String, Entity<?>> deferredCacheUpdates) {
            this.deferredCacheUpdates = deferredCacheUpdates;
        }

        /** Signals a stored subtype of a target to a caller that prepares the target again for that type. */
        private Session retryingStoredTypes() {
            retryStoredTypes = true;
            return this;
        }

        private long replayStorageFence() {
            long observed = observedStorageBoundary;
            return observed == Long.MIN_VALUE ? readReplayStorageFence() : observed;
        }

        private synchronized long readReplayStorageFence() {
            if (observedStorageBoundary == Long.MIN_VALUE) {
                observedStorageBoundary = loadHeads(List.of(), ModelReadBoundary.current()).stateIndex();
            }
            return observedStorageBoundary;
        }

        private void observeReplayStorageBoundary(long stateIndex) {
            // All pages of an unpinned read share one storage boundary. A historical page alone is not
            // evidence that erasures through the current storage position have been observed.
            if (observedStorageBoundary == Long.MIN_VALUE) {
                observedStorageBoundary = stateIndex;
            }
        }

        private final Map<ViewKey, Entity<?>> reconstructed =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<ViewKey, Entity<?>> eldest) {
                        return size() > 1_024;
                    }
                };
        private final ConcurrentMap<ModelKey, NavigableMap<Long, Entity<?>>> checkpoints =
                new ConcurrentHashMap<>();
        /**
         * Views of a replay dependency by the read boundary of the events that needed it. The first use is an
         * ordinary read; from its second use the dependency is read once, onwards from the latest known view, for
         * all remaining boundaries.
         */
        private final Map<ModelKey, NavigableMap<Long, Entity<?>>> replayedDependencies =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<ModelKey, NavigableMap<Long, Entity<?>>> eldest) {
                        return size() > 256;
                    }
                };
        /** Replay dependencies whose read through later boundaries failed; each boundary is read on its own. */
        private final Set<ModelKey> unbatchedDependencies = new java.util.HashSet<>();
        /** Targets of an apply on a supertype whose events needed the stored subtype. */
        private final Set<ModelKey> storedAsSubtype = new HashSet<>();
        /** Ancestor relationships of replayed targets over a period of read boundaries, by traversal roots. */
        private final Map<Set<String>, AncestryPeriod> ancestryPeriods = new HashMap<>();
        private final ConcurrentMap<PayloadKey, List<DeserializingMessage>>
                deserializedEvents = new ConcurrentHashMap<>();
        private final Map<ReplayAncestorKey, MutationPlan.Resolution>
                replayAncestorResolutions =
                new LinkedHashMap<>(128, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<ReplayAncestorKey,
                                    MutationPlan.Resolution> eldest) {
                        return size() > 1_024;
                    }
                };

        ReconstructionBatch reconstruct(
                List<MutationPlan.ResolvedModel> targets,
                ModelReadBoundary boundary) {
            return reconstruct(
                    targets, ReplayWindow.complete(boundary),
                    !boundary.historical());
        }

        ReconstructionBatch reconstruct(
                List<MutationPlan.ResolvedModel> targets,
                ModelReadBoundary boundary,
                boolean cacheAtBoundary) {
            return reconstruct(
                    targets, ReplayWindow.complete(boundary),
                    cacheAtBoundary);
        }

        private ReconstructionBatch reconstruct(
                List<MutationPlan.ResolvedModel> targets,
                ReplayWindow window,
                boolean cacheAtBoundary) {
            return reconstruct(targets, window, cacheAtBoundary, null);
        }

        private ReconstructionBatch reconstruct(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                 boolean cacheAtBoundary, HeadProbe probe) {
            return reconstruct(targets, window, cacheAtBoundary, probe, null, null);
        }

        private ReconstructionBatch reconstruct(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                 boolean cacheAtBoundary, HeadProbe probe, String aliasCandidate,
                                                 Map<String, ModelHeadState> expectedHeads) {
            if (expectedHeads == null && mayUseCombinedRead(targets, window, probe)) {
                return reconstructWithSnapshot(targets, window, cacheAtBoundary, aliasCandidate);
            }
            if (expectedHeads == null && !cacheAtBoundary && !window.prefix() && window.boundary().historical()
                && modelCache instanceof ModelCache guarded && guarded.mayHaveEntries()
                && targets.stream().anyMatch(target -> mayNeedHistoricalHead(target, window))) {
                LoadResult heads = loadHeads(targets.stream().map(MutationPlan.ResolvedModel::modelId).toList(),
                        window.boundary(), true, probe, absentAliases(targets));
                var pinned = ReplayWindow.complete(ModelReadBoundary.at(heads.stateIndex()));
                return reuseRetained(targets, heads.heads(), heads.stateIndex(), true, missing ->
                        reconstruct(missing, pinned, false, probe, null, heads.heads(), null, null));
            }
            return reconstruct(targets, window, cacheAtBoundary, probe, aliasCandidate, expectedHeads, null, null);
        }

        private boolean mayNeedHistoricalHead(MutationPlan.ResolvedModel target, ReplayWindow window) {
            if (!canReuseRevision(target.modelType())) { return false; }
            // The canonical owner of a historical alias may be resident under a different key.
            if (!primaryOnly && EntityMetadata.of(target.modelType()).hasAliases()) { return true; }
            Entity<?> cached = modelCache.get(target.modelId());
            if (!(cached instanceof ModelRoot<?> root)) { return false; }
            // A plain state read already validates a suffix when the cache is at or behind its boundary.
            return !window.allowCurrentCache() || root.stateIndex() > window.baseStateIndex()
                    && root instanceof ImmutableModelRoot<?> && root.previous() != null;
        }

        private boolean mayUseCombinedRead(List<MutationPlan.ResolvedModel> targets, ReplayWindow window, HeadProbe probe) {
            return targets.size() == 1 && snapshotStore != null && deferredCacheUpdates == null
                   && !window.prefix() && !window.boundary().historical() && probe == null
                   && !targets.getFirst().access().writes()
                   && EntityMetadata.of(targets.getFirst().modelType()).rootConfiguration().orElseThrow().snapshotPeriod() > 0;
        }

        private ReconstructionBatch reconstructWithSnapshot(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                            boolean cacheAtBoundary, String aliasCandidate) {
            MutationPlan.ResolvedModel target = targets.getFirst();
            Map<String, ModelCache.ReadToken> readTokens = Map.of();
            if (modelCache instanceof ModelCache guarded && cacheAtBoundary
                && EntityMetadata.of(target.modelType()).rootConfiguration().orElseThrow().cached()) {
                readTokens = aliasCandidate == null ? Map.of(target.modelId(), guarded.beginRead(target.modelId()))
                        : guarded.beginReads(List.of(target.modelId(), aliasCandidate));
            }
            try {
                Entity<?> base = reconstructionBase(target, window.baseStateIndex(), window.allowCurrentCache(), false);
                if (base == null && snapshotStore.supportsCombinedReads(eventStoreClient)) {
                    return reconstructCombined(target, window, cacheAtBoundary, readTokens);
                }
                // The ordinary path selects its base under the same read fences. Avoid preparing a
                // separate singleton map when the peer or store cannot combine these reads.
                return reconstruct(targets, window, cacheAtBoundary, null, aliasCandidate, null, readTokens, null);
            } finally {
                readTokens.values().forEach(ModelCache.ReadToken::close);
            }
        }

        private ReconstructionBatch reconstructResolved(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                         boolean cacheAtBoundary, HeadProbe probe,
                                                         Map<String, ModelHeadState> heads,
                                                         Map<String, ModelCache.ReadToken> readTokens) {
            return reconstructResolved(targets, window, cacheAtBoundary, probe, heads, readTokens, null);
        }

        private ReconstructionBatch reconstructResolved(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                         boolean cacheAtBoundary, HeadProbe probe,
                                                         Map<String, ModelHeadState> heads,
                                                         Map<String, ModelCache.ReadToken> readTokens,
                                                         Map<ModelKey, Entity<?>> preparedBases) {
            boolean aliased = false;
            for (MutationPlan.ResolvedModel target : targets) {
                ModelHeadState head = heads.get(target.modelId());
                if (head != null && !target.modelId().equals(head.getModelId())) {
                    aliased = true;
                    break;
                }
            }
            if (!aliased) {
                return reconstructCanonical(targets, window, cacheAtBoundary, probe, heads, readTokens, preparedBases);
            }
            List<MutationPlan.ResolvedModel> canonicalTargets = new ArrayList<>(targets.size());
            Map<String, ModelHeadState> canonicalHeads = new LinkedHashMap<>();
            for (MutationPlan.ResolvedModel target : targets) {
                ModelHeadState head = heads.get(target.modelId());
                if (aliasOfOtherModel(target, target.modelId(), head)) { head = null; }
                String id = head == null ? target.modelId() : head.getModelId();
                if (canonicalHeads.containsKey(id)) {
                    throw new EventSourcingException("Multiple requested model IDs resolve to " + id);
                }
                canonicalHeads.put(id, head);
                canonicalTargets.add(new MutationPlan.ResolvedModel(id, target.modelType(),
                        target.access(), target.sourceProperties()));
            }
            // Alias ownership is current metadata. Once selected, load the canonical stream at the pinned boundary.
            // Keep the original read fences: an owner discovered after I/O cannot receive a new publication token.
            ReconstructionBatch loaded = reconstructCanonical(canonicalTargets, window, cacheAtBoundary, probe,
                    canonicalHeads, readTokens, preparedBases);
            Map<String, Entity<?>> requested = new LinkedHashMap<>();
            for (int i = 0; i < targets.size(); i++) {
                requested.put(targets.get(i).modelId(), loaded.entities().get(canonicalTargets.get(i).modelId()));
            }
            return new ReconstructionBatch(loaded.stateIndex(), requested, loaded.cachePublications());
        }

        private ReconstructionBatch reconstructCanonical(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                         boolean cacheAtBoundary, HeadProbe probe,
                                                         Map<String, ModelHeadState> heads,
                                                         Map<String, ModelCache.ReadToken> readTokens,
                                                         Map<ModelKey, Entity<?>> preparedBases) {
            Function<List<MutationPlan.ResolvedModel>, ReconstructionBatch> replay = missing ->
                    reconstruct(missing, window, cacheAtBoundary, probe, null, heads, readTokens, preparedBases);
            return !cacheAtBoundary && !window.prefix() && window.baseStateIndex() != null
                    ? reuseRetained(targets, heads, window.baseStateIndex(), true, replay) : replay.apply(targets);
        }

        private ReconstructionBatch reconstruct(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                 boolean cacheAtBoundary, HeadProbe probe, String aliasCandidate,
                                                 Map<String, ModelHeadState> expectedHeads,
                                                 Map<String, ModelCache.ReadToken> suppliedReadTokens,
                                                 Map<ModelKey, Entity<?>> preparedBases) {
            return reconstruct(targets, window, cacheAtBoundary, probe, aliasCandidate, expectedHeads,
                               suppliedReadTokens, preparedBases, null);
        }

        private ReconstructionBatch reconstruct(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                 boolean cacheAtBoundary, HeadProbe probe, String aliasCandidate,
                                                 Map<String, ModelHeadState> expectedHeads,
                                                 Map<String, ModelCache.ReadToken> suppliedReadTokens,
                                                 Map<ModelKey, Entity<?>> preparedBases, ViewRecorder recorder) {
            if (targets.isEmpty()) {
                long stateBoundary = ModelReplayCursor.this.load(
                        Map.of(), window.boundary(),
                        ignored -> {
                        }).stateIndex();
                return new ReconstructionBatch(stateBoundary, Map.of(), Map.of());
            }
            Map<String, ModelCache.ReadToken> readTokens = suppliedReadTokens == null ? Map.of() : suppliedReadTokens;
            if (suppliedReadTokens == null && deferredCacheUpdates == null && modelCache instanceof ModelCache guarded
                && cacheAtBoundary && !window.prefix()) {
                MutationPlan.ResolvedModel first = targets.getFirst();
                if (targets.size() == 1) {
                    if (EntityMetadata.of(first.modelType())
                            .rootConfiguration().orElseThrow().cached()) {
                        readTokens = aliasCandidate == null ? Map.of(first.modelId(), guarded.beginRead(first.modelId()))
                                : guarded.beginReads(List.of(first.modelId(), aliasCandidate));
                    }
                } else {
                    List<String> cachedIds = new ArrayList<>(targets.size());
                    for (MutationPlan.ResolvedModel target : targets) {
                        if (EntityMetadata.of(target.modelType())
                                .rootConfiguration().orElseThrow().cached()) {
                            cachedIds.add(target.modelId());
                        }
                    }
                    readTokens = guarded.beginReads(cachedIds);
                }
            }
            try {
            LinkedHashMap<String, MutableReconstruction> states = new LinkedHashMap<>(targets.size());
            LinkedHashMap<String, Long> cursors = new LinkedHashMap<>(targets.size());
            // A state of the surrounding rebuild was read before this read's cache fences. It is not published if anything
            // was removed since, because that may have been its Model.
            Set<String> outdatedBases = new HashSet<>();
            ModelCache.Removals removals = modelCache instanceof ModelCache guarded ? guarded.removals() : null;
            boolean resolveSnapshotOwners = false;
            boolean hasWriteTargets = false;
            for (MutationPlan.ResolvedModel target : targets) {
                hasWriteTargets |= target.access().writes();
                ModelKey key = preparedBases == null ? null : new ModelKey(target.modelId(), target.modelType());
                Entity<?> base = preparedBases == null ? null : preparedBases.get(key);
                // Reuse both selected bases and misses from before the owner probe, without another search.
                if (preparedBases == null || !preparedBases.containsKey(key)
                        || base != null && window.baseStateIndex() != null && stateIndex(base) > window.baseStateIndex()) {
                    base = reconstructionBase(target, window.baseStateIndex(), window.allowCurrentCache());
                    Entity<?> replayed = replayedState(target, window);
                    if (replayed != null && (base == null || stateIndex(base) < stateIndex(replayed))) {
                        base = replayed;
                        if (!Objects.equals(removals, replayedSince.get().get(ModelReplayCursor.this))) {
                            outdatedBases.add(target.modelId());
                        }
                    }
                }
                if (base == null && expectedHeads == null && snapshotStore != null && !primaryOnly
                        && deferredCacheUpdates == null && !target.access().writes()
                        && !window.boundary().historical()) {
                    EntityMetadata metadata = EntityMetadata.of(target.modelType());
                    resolveSnapshotOwners |= metadata.rootConfiguration().orElseThrow().snapshotPeriod() > 0
                            && metadata.hasAliases();
                }
                MutableReconstruction state = new MutableReconstruction(target, base);
                state.recorder = recorder;
                states.put(target.modelId(), state);
                cursors.put(
                        target.modelId(),
                        base == null ? -1L : base.sequenceNumber());
            }
            if (resolveSnapshotOwners) {
                LoadResult heads = loadHeads(targets.stream().map(MutationPlan.ResolvedModel::modelId).toList(),
                        window.boundary(), false, probe);
                ReplayWindow pinned = ReplayWindow.complete(window.boundary().resolved(heads.stateIndex()));
                Map<ModelKey, Entity<?>> bases = new LinkedHashMap<>();
                states.values().forEach(state -> bases.put(
                        new ModelKey(state.target.modelId(), state.target.modelType()), state.base));
                return reconstructResolved(targets, pinned, cacheAtBoundary, probe, heads.heads(), readTokens, bases);
            }
            BiPredicate<String, ModelHeadState> otherModelAlias = !primaryOnly && hasWriteTargets
                    ? (id, head) -> aliasOfOtherModel(states.get(id).target, id, head) : null;
            ModelReplayCursor.LoadResult loaded =
                    // Covers all pages: the states must outlive the page that needed them first.
                    sharingReplayedStates(removals, () -> loadOwnedCursors(
                            cursors, window.boundary(),
                            page -> {
                                if (expectedHeads != null) {
                                    for (ModelEventStream stream : page.response().getStreams()) {
                                        var target = states.get(stream.getModelId()).target;
                                        ModelHeadState expected = expectedHeads.get(stream.getModelId());
                                        ModelHeadState actual = stream.getHead();
                                        if (aliasOfOtherModel(target, stream.getModelId(), expected)) { expected = null; }
                                        if (aliasOfOtherModel(target, stream.getModelId(), actual)) { actual = null; }
                                        if (!Objects.equals(expected, actual)) {
                                            throw new EventSourcingException("Resolved Model revision is no longer available for '"
                                                    + stream.getModelId() + "' at state " + window.boundary().stateIndex());
                                        }
                                    }
                                }
                                if (!window.boundary().historical()) {
                                    observeReplayStorageBoundary(page.response().getStateIndex());
                                }
                                applyPage(page, states, window);
                            }, probe, otherModelAlias));
            LinkedHashMap<String, Entity<?>> cacheCandidates =
                    new LinkedHashMap<>(Math.min(16, targets.size()));
            LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>(targets.size());
            for (MutationPlan.ResolvedModel target : targets) {
                MutableReconstruction state = states.get(target.modelId());
                ModelHeadState storedHead = loaded.heads().get(target.modelId());
                ModelHeadState head = aliasOfOtherModel(state.target, target.modelId(), storedHead) ? null : storedHead;
                Entity<?> entity = window.prefix()
                        ? state.current
                        : head == null ? empty(target) : withHead(state.current, head);
                MutationPlan.ResolvedModel resolvedTarget = state.target;
                if (!window.prefix()) {
                    validateReconstruction(resolvedTarget, head, entity);
                }
                if (expectedHeads != null && (!resolvedTarget.modelId().equals(entity.id().toString())
                        || !resolvedTarget.modelType().equals(entity.type()))) {
                    EventSourcingException changed = new EventSourcingException(
                            "Resolved Model identity changed during reconstruction of " + target.modelId());
                    if (retryStoredTypes && resolvedTarget.modelId().equals(entity.id().toString())
                        && storedSubtype(resolvedTarget, head) == entity.type()) {
                        throw new StoredSubtypeException(changed, null);
                    }
                    throw changed;
                }
                boolean cacheable = !window.prefix()
                                    && cacheAtBoundary && head != null && head.isHistoryComplete()
                                    && EntityMetadata.of(resolvedTarget.modelType())
                                            .rootConfiguration().orElseThrow().cached();
                if (head != null && head.isHistoryComplete() && resolvedTarget.modelId().equals(target.modelId())) {
                    rememberReplayedState(resolvedTarget, entity, window);
                }
                if (cacheable) {
                    if (!outdatedBases.contains(target.modelId())) {
                        cacheCandidates.put(resolvedTarget.modelId(), entity);
                    }
                } else if (!window.prefix() && head == null) {
                    if (deferredCacheUpdates == null) {
                        if (modelCache instanceof ModelCache) {
                            cacheCandidates.put(target.modelId(), null);
                        } else {
                            modelCache.remove(target.modelId());
                        }
                    } else {
                        deferredCacheUpdates.put(target.modelId(), null);
                    }
                }
                result.put(target.modelId(), entity);
                if (!window.prefix()) {
                    reconstructed.put(ViewKey.state(
                            target, loaded.stateIndex()), entity);
                }
            }
            Map<String, ModelCache.Stamp> publications = new LinkedHashMap<>(Math.min(16, readTokens.size()));
            if (deferredCacheUpdates == null && modelCache instanceof ModelCache guarded) {
                cacheCandidates.keySet().retainAll(readTokens.keySet());
                guarded.<Map.Entry<String, Entity<?>>, Entity<?>>updateAll(cacheCandidates.entrySet(), Map.Entry::getKey, (candidate, current) -> {
                    Entity<?> next = candidate.getValue();
                    return current != null && stateIndex(current) > loaded.stateIndex() ? current
                            : next == null ? null
                            : current != null && stateIndex(current) >= stateIndex(next) ? current : next;
                }, readTokens, loaded.stateIndex());
                readTokens.forEach((id, token) -> {
                    if (token.published() != null) {
                        publications.put(id, token.published());
                    }
                });
            } else if (deferredCacheUpdates == null) {
                modelCache.mergeAll(
                        cacheCandidates,
                        (current, candidate) ->
                                current != null
                                && stateIndex(current)
                                   >= stateIndex(candidate)
                                        ? current
                                        : candidate);
            } else {
                // Background refresh publication must check the tracker entry that initiated this read.
                deferredCacheUpdates.putAll(cacheCandidates);
            }
            return new ReconstructionBatch(loaded.stateIndex(), result, publications);
            } finally {
                if (suppliedReadTokens == null) {
                    readTokens.values().forEach(ModelCache.ReadToken::close);
                }
            }
        }

        private ReconstructionBatch reconstructCombined(MutationPlan.ResolvedModel requested, ReplayWindow window,
                                                         boolean cacheAtBoundary,
                                                         Map<String, ModelCache.ReadToken> readTokens) {
            var request = new GetModelReconstruction(requested.modelId(),
                    window.boundary(), Math.min(settings.maxMembershipsPerStream(), settings.maxMembershipsPerRequest()),
                    settings.maxPayloadBytes(), primaryOnly);
            var response = readAtEventBoundary(window.boundary(), () -> eventStoreClient.getModelReconstruction(request),
                    value -> !value.isSupported() || value.getEvents().isExactBoundary());
            if (!response.isSupported()) {
                // A reconnect may select an older peer. No combined request was sent; select the ordinary seed now.
                Map<ModelKey, Entity<?>> bases = Collections.singletonMap(
                        new ModelKey(requested.modelId(), requested.modelType()),
                        reconstructionBase(requested, window.baseStateIndex(), window.allowCurrentCache(), true));
                return reconstruct(List.of(requested), window, cacheAtBoundary, null, null, null,
                        readTokens, bases);
            }
            var page = response.getEvents();
            validateBoundary(page, window.boundary().stateIndex());
            if (page.getStreams().size() != 1) { throw invalid("Reconstruction read must return one Model stream"); }
            var stream = page.getStreams().getFirst();
            var head = stream.getHead();
            String id = head == null ? requested.modelId() : head.getModelId();
            if (!id.equals(stream.getModelId()) || primaryOnly && !id.equals(requested.modelId())) {
                throw invalid("Reconstruction read returned an unexpected canonical identity");
            }
            if (head != null) { validateHead(id, head, page.getStateIndex(), null, true); }
            var target = id.equals(requested.modelId()) ? requested
                    : new MutationPlan.ResolvedModel(id, requested.modelType(), requested.access(), requested.sourceProperties());
            Entity<?> base = null;
            if (response.getSnapshot() != null) {
                if (head == null || !ModelReconstructionLoader.fits(response.getSnapshot(), head)) {
                    throw invalid("Reconstruction snapshot is outside the selected Model revision");
                }
                base = snapshotStore.deserialize(response.getSnapshot()).map(snapshot -> fromSnapshot(target, snapshot)).orElse(null);
                // An unreadable seed follows the existing delete-and-replay policy, at the already selected identity/boundary.
                if (base == null) { page = null; }
            }
            Map<ModelKey, Entity<?>> bases = Collections.singletonMap(new ModelKey(id, target.modelType()), base);
            Map<String, ModelHeadState> heads = Collections.singletonMap(id, head);
            long boundary = response.getEvents().getStateIndex();
            observeReplayStorageBoundary(boundary);
            ReconstructionBatch result = reconstruct(List.of(target),
                    ReplayWindow.complete(window.boundary().resolved(boundary)), cacheAtBoundary,
                    page == null ? null : new HeadProbe(page), null, heads, readTokens, bases);
            return id.equals(requested.modelId()) ? result
                    : new ReconstructionBatch(result.stateIndex(), Map.of(requested.modelId(), result.entities().get(id)),
                                              result.cachePublications());
        }

        private Entity<?> reconstructionBase(MutationPlan.ResolvedModel target, Long maxStateIndex,
                                             boolean allowCurrentCache) {
            return reconstructionBase(target, maxStateIndex, allowCurrentCache, true);
        }

        private Entity<?> reconstructionBase(
                MutationPlan.ResolvedModel target,
                Long maxStateIndex,
                boolean allowCurrentCache, boolean allowSnapshot) {
            if (maxStateIndex != null) {
                Entity<?> known = reconstructed.get(
                        ViewKey.state(target, maxStateIndex));
                if (known != null) {
                    return known;
                }
            }
            EntityMetadata.RootConfiguration configuration = EntityMetadata.of(target.modelType())
                    .rootConfiguration().orElseThrow();
            if (allowCurrentCache
                && configuration.cached()) {
                Entity<?> cached =
                        modelCache.get(
                                target.modelId());
                if (cached != null
                    && (maxStateIndex == null
                        || stateIndex(cached)
                           <= maxStateIndex)) {
                    if (cached.type() != null && cached.type() != target.modelType()
                        && cached.type().isAssignableFrom(target.modelType())) {
                        // Cached for a supertype, while the caller already resolved the stored type: rebuild it for that.
                        modelCache.remove(target.modelId());
                    } else if (!target.modelType()
                            .equals(cached.type())) {
                        EventSourcingException mismatch = new EventSourcingException(
                                "Cached model '%s' has type %s instead of %s"
                                        .formatted(
                                                target.modelId(),
                                                cached.type()
                                                        .getName(),
                                                target.modelType()
                                                        .getName()));
                        if (retryStoredTypes && cached.type() != null
                            && target.modelType().isAssignableFrom(cached.type())) {
                            // The cached value is valid for its own type: keep it for the retry with that type.
                            throw new StoredSubtypeException(mismatch, target.modelId());
                        }
                        modelCache.remove(
                                target.modelId());
                        if (target.access().writes() && cached.type() != null
                            && !EntityMetadata.compatibleTypes(target.modelType(), cached.type())) {
                            throw ModelErrors.idUsedByOtherModel(target.modelId(), cached.type().getSimpleName());
                        }
                        if (cached.type() != null && cached.id() != null
                            && target.modelId().equals(cached.id().toString())
                            && !EntityMetadata.compatibleTypes(target.modelType(), cached.type())) {
                            throw primaryOfOtherModel(target, cached.type(), mismatch);
                        }
                        throw mismatch;
                    } else {
                        return cached;
                    }
                }
            }
            Entity<?> result = null;
            if (allowSnapshot && configuration.snapshotPeriod() > 0 && snapshotStore != null
                && (maxStateIndex != null || allowCurrentCache)) {
                result = snapshotStore.getSnapshot(
                                target.modelId(), maxStateIndex)
                        .map(snapshot -> fromSnapshot(target, snapshot))
                        .orElse(null);
            }
            if (maxStateIndex != null) {
                NavigableMap<Long, Entity<?>> known = checkpoints.get(
                        new ModelKey(target.modelId(), target.modelType()));
                if (known != null) {
                    Map.Entry<Long, Entity<?>> floor =
                            known.floorEntry(maxStateIndex);
                    if (floor != null
                        && (result == null
                            || stateIndex(result) < floor.getKey())) {
                        result = floor.getValue();
                    }
                }
            }
            return result;
        }

        @SuppressWarnings("unchecked")
        private Entity<?> fromSnapshot(
                MutationPlan.ResolvedModel target,
                ModelSnapshotStore.Snapshot snapshot) {
            if (snapshot.value() == null
                || !target.modelType().isInstance(snapshot.value())) {
                throw new EventSourcingException(
                        "Snapshot for model '%s' contains %s instead of %s"
                                .formatted(
                                        target.modelId(),
                                        snapshot.value() == null
                                                ? "null" : snapshot.value().getClass().getName(),
                                        target.modelType().getName()));
            }
            validateValueId(
                    target.modelId(), EntityMetadata.of(target.modelType()),
                    snapshot.value());
            return ImmutableModelRoot.revision(
                    target.modelId(), (Class<Object>) target.modelType(),
                    EntityMetadata.of(target.modelType()).entityId().orElseThrow().name(), snapshot.value(),
                    entityHelper, serializer, null, null, snapshot.timestamp(),
                    snapshot.sequenceNumber(), snapshot.stateIndex(), null)
                    .withDeadlines(DeadlineMetadata.read(snapshot.metadata(), target.modelId(), Map.of()));
        }

        private void applyPage(
                ValidatedPage page,
                Map<String, MutableReconstruction> states,
                ReplayWindow window) {
            GetModelEventsResult response = page.response();
            response.getStreams().forEach(
                    stream -> resolveTarget(
                            stream.getModelId(), stream.getHead(), states));
            // The page and heads have already been validated, including complete history. Preserve alias
            // resolution above, but do not activate (or parallelize) replay for an unchanged cached suffix.
            if (page.advanced() == 0) {
                return;
            }
            PayloadLookup payloads = page.payloads();
            List<ModelEventStream> streams = response.getStreams();
            ThreadLocalContext.Snapshot replayContext = streams.size() >= 32 ? ThreadLocalContext.capture() : null;
            int parallelism = replayContext == null ? 1 : cpuParallelism();
            int chunkSize = Math.max(1, (streams.size() + parallelism * 4 - 1) / (parallelism * 4));
            int chunkCount = (streams.size() + chunkSize - 1) / chunkSize;
            boolean independent = replayContext != null
                                  && inParallel(() -> IntStream.range(0, chunkCount).parallel().allMatch(chunk -> {
                                      try (var context = ThreadLocalContext.openActivation()) {
                                          int end = Math.min(streams.size(), (chunk + 1) * chunkSize);
                                          for (int index = chunk * chunkSize; index < end; index++) {
                                              context.use(replayContext);
                                              ModelEventStream stream = streams.get(index);
                                              if (!canReplayIndependently(
                                                      stream, states.get(stream.getModelId()), payloads, window)) {
                                                  return false;
                                              }
                                          }
                                          return true;
                                      }
                                  }));
            Consumer<ModelEventStream> replayStream = stream -> {
                MutableReconstruction state = states.get(stream.getModelId());
                if (state == null) {
                    throw new EventSourcingException(
                            "Model event store returned unrelated stream "
                            + stream.getModelId());
                }
                if (aliasOfOtherModel(state.target, stream.getModelId(), stream.getHead())) {
                    return;
                }
                if (stream.getHead() != null
                    && !stream.getHead().isHistoryComplete()) {
                    throw incompleteHistory(stream.getModelId());
                }
                // An unchanged cached revision still needs head/alias validation and publication fencing,
                // but has no replay work and must not copy or activate entity-loading context caches.
                if (stream.getMemberships().isEmpty()) {
                    return;
                }
                rejectWriteToOtherModelType(state.target, stream.getHead());
                state.page = stream;
                state.window = window;
                state.readBoundaries = null;
                ImmutableRoot.replay(
                        state, window.memberships(stream),
                        (current, membership) -> {
                            StoredEvent storedEvent = new StoredEvent(
                                    membership,
                                    payloads.getRequired(membership.getStateIndex()));
                            try {
                                MutationPlan directDefinition = directReplayPlan(
                                        storedEvent.event(), current.target.modelType());
                                if (directDefinition == null) {
                                    current.apply(storedEvent);
                                } else {
                                    current.applyCompiled(storedEvent, directDefinition);
                                }
                            } catch (StoredSubtypeException mismatch) {
                                throw mismatch;
                            } catch (RuntimeException failure) {
                                RuntimeException readFailure = ModelReadException.failure(
                                        ModelReadException.Kind.DECODING_FAILURE,
                                        ModelReadException.Operation.READ_EVENT, current.target.modelId(),
                                        stream.getHead() == null ? null : stream.getHead().getModelType(),
                                        current.target.modelType(), storedEvent.event().getData(), serializer, failure,
                                        membership.getStateIndex());
                                // Only an event that targets the stored subtype qualifies; a failing apply does not.
                                if (retryStoredTypes && failure instanceof CommitAttempt.IncompatibleLoadedType
                                    && current.storedSubtype() != null) {
                                    throw new StoredSubtypeException(readFailure, null);
                                }
                                Class<?> storedType = primaryTypeOfOtherModel(current.target, stream.getHead());
                                if (storedType != null) {
                                    // The page already names the owner: say so instead of how its events failed.
                                    throw primaryOfOtherModel(current.target, storedType, readFailure);
                                }
                                throw readFailure;
                            }
                            return current;
                        },
                        (current, membership, error) ->
                                error instanceof EventSourcingException replayFailure
                                        ? replayFailure : new EventSourcingException(
                                        "Failed to apply model event at state %d to %s"
                                                .formatted(
                                                        membership.getStateIndex(),
                                                        current.target.modelId()), error));
            };
            if (independent) {
                // Activate once per chunk. Reusing the same snapshot is free of context switches unless a
                // serializer or apply handler changed participating values while replaying the previous model.
                runInParallel(() -> IntStream.range(0, chunkCount).parallel().forEach(chunk -> {
                    try (var context = ThreadLocalContext.openActivation()) {
                        int end = Math.min(streams.size(), (chunk + 1) * chunkSize);
                        for (int index = chunk * chunkSize; index < end; index++) {
                            context.use(replayContext);
                            replayStream.accept(streams.get(index));
                        }
                    }
                }));
            } else {
                streams.forEach(replayStream);
            }
            if (deserializedEvents.size() > 1_024) {
                deserializedEvents.clear();
            }
        }

        private boolean canReplayIndependently(
                ModelEventStream stream,
                MutableReconstruction state,
                PayloadLookup payloads,
                ReplayWindow window) {
            if (aliasOfOtherModel(state.target, stream.getModelId(), stream.getHead())) { return true; }
            ModelEventMembership previous = state.previous;
            Iterator<ModelEventMembership> memberships = window.memberships(stream);
            while (memberships.hasNext()) {
                ModelEventMembership membership = memberships.next();
                // Historical fallback reuses the session's ordered view caches and may reconstruct dependencies.
                // Keep that path sequential even when its immediate apply method qualifies for direct invocation.
                if (!state.followsCurrent(membership, previous)
                    || directReplayPlan(payloads.getRequired(membership.getStateIndex()),
                                        state.target.modelType()) == null) {
                    return false;
                }
                previous = membership;
            }
            return true;
        }

        private void resolveTarget(
                String requestedId,
                ModelHeadState head,
                Map<String, MutableReconstruction> states) {
            if (head == null
                || requestedId.equals(head.getModelId())) {
                return;
            }
            MutableReconstruction state = states.get(requestedId);
            if (state == null) {
                throw new EventSourcingException(
                        "Model alias response returned unrelated stream "
                        + requestedId);
            }
            if (aliasOfOtherModel(state.target, requestedId, head)) {
                return;
            }
            state.resolve(head.getModelId());
        }

        private MutationPlan directReplayPlan(
                SerializedMessage event,
                Class<?> modelType) {
            Class<?> payloadType =
                    serializer.serializedClassWithoutUpcasting(
                            event);
            if (payloadType == null) {
                return null;
            }
            MutationPlan definition = modelDefinitionCompiler.compileReplay(
                    payloadType, modelType);
            return definition.direct() && !hasApplyOwners(event.getMetadataValue(ModelEventMetadata.ALIAS_BINDINGS))
                    ? definition : null;
        }

        private static boolean hasApplyOwners(String bindings) {
            return bindings != null && bindings.contains("\"" + ModelEventMetadata.APPLY_OWNER);
        }

        private static Map<String, String> bindings(DeserializingMessage event) {
            return JsonUtils.fromJson(event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS),
                    factory -> factory.constructMapType(LinkedHashMap.class, String.class, String.class));
        }

        /** Selects the Model on which the update was called, if the event retained it. */
        private DeserializingMessage withUpdateTarget(DeserializingMessage event) {
            Map.Entry<String, String> target = updateTarget(event);
            return target == null ? event : modelTypeResolver.knownLocalModelType(target.getKey(), target.getValue())
                    .map(type -> MutationPlan.withTarget(event, target.getValue(), type)).orElse(event);
        }

        private Map.Entry<String, String> updateTarget(DeserializingMessage event) {
            String encoded = event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
            if (modelTypeResolver == null || encoded == null
                || !encoded.contains("\"" + ModelEventMetadata.UPDATE_TARGET)) { return null; }
            return bindings(event).entrySet().stream()
                    .filter(binding -> binding.getKey().startsWith(ModelEventMetadata.UPDATE_TARGET)).findFirst()
                    .map(binding -> Map.entry(binding.getKey().substring(ModelEventMetadata.UPDATE_TARGET.length()),
                                              binding.getValue())).orElse(null);
        }

        /** Without the Model on which the update was called, applies can read another one or run although they did not. */
        private void requireUpdateTarget(DeserializingMessage event, MutationPlan.ResolvedModel target,
                                         Set<Class<?>> applyOwners) {
            if (MutationPlan.hasTarget(event)) { return; }
            Map.Entry<String, String> selected = updateTarget(event);
            if (selected != null && modelDefinitionCompiler.dependsOnSelection(
                    event.getPayloadClass(), target.modelType(), applyOwners)
                && !EntityMetadata.of(target.modelType()).rootConfiguration().orElseThrow().ignoreUnknownEvents()) {
                throw new EventSourcingException(
                        "%s was applied to Model '%s', but this application does not know that Model"
                                .formatted(event.getPayloadClass().getName(), selected.getKey()));
            }
        }

        /** The Models of other types whose apply methods took part in this event. */
        private Set<Class<?>> applyOwners(DeserializingMessage event, MutationPlan.ResolvedModel target) {
            if (modelTypeResolver == null
                || !hasApplyOwners(event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS))) { return Set.of(); }
            Map<String, String> bindings = bindings(event);
            EntityMetadata metadata = EntityMetadata.of(target.modelType());
            Set<Class<?>> result = new LinkedHashSet<>();
            bindings.forEach((key, changed) -> {
                if (!key.startsWith(ModelEventMetadata.APPLY_OWNER)) { return; }
                String name = key.substring(ModelEventMetadata.APPLY_OWNER.length());
                Optional<Class<?>> owner = modelTypeResolver.knownLocalModelType(name, target.modelId());
                if (owner.isPresent()) {
                    result.add(owner.get());
                } else if (List.of(changed.split(",")).contains(metadata.localModelName())
                           && !metadata.rootConfiguration().orElseThrow().ignoreUnknownEvents()) {
                    // Other applies may still run, so rebuilding without this one could silently lose its change.
                    throw new EventSourcingException(
                            "Model '%s' declares an @Apply for %s that may have changed %s, but this application does not know that Model"
                                    .formatted(name, event.getPayloadClass().getName(), target.modelType().getName()));
                }
            });
            return result;
        }

        private Entity<?> viewAt(
                MutationPlan.ResolvedModel target,
                long readStateIndex,
                String commitId,
                int substep,
                long commitStateIndex) {
            return viewsAt(
                    List.of(target), readStateIndex, commitId,
                    substep, commitStateIndex).get(target.modelId());
        }

        private Map<String, Entity<?>> viewsAt(
                List<MutationPlan.ResolvedModel> targets,
                long readStateIndex,
                String commitId,
                int substep,
                long commitStateIndex) {
            return viewsAt(targets, readStateIndex, commitId, substep, commitStateIndex, null);
        }

        /**
         * Reads one dependency of {@code owner}'s replay for every remaining read boundary of the page being
         * replayed, once that dependency is needed a second time. A dependency that is needed once, such as the
         * parent of a creation, is read only up to that one boundary. Returns {@code null} to use the ordinary read,
         * whose result {@link #viewsAt} then remembers as the view to continue from.
         */
        private Entity<?> dependencyView(
                MutationPlan.ResolvedModel target, long readStateIndex, MutableReconstruction owner) {
            EntityMetadata metadata = EntityMetadata.of(target.modelType());
            if (!metadata.rootConfiguration().orElseThrow().eventSourced() || metadata.hasAliases()
                || requiresStoredReadTypes(List.of(target))) {
                return null;
            }
            ModelKey key = new ModelKey(target.modelId(), target.modelType());
            if (unbatchedDependencies.contains(key)) {
                return null;
            }
            NavigableMap<Long, Entity<?>> known = replayedDependencies.get(key);
            if (known == null) {
                replayedDependencies.put(key, new TreeMap<>());
                return null;
            }
            Entity<?> view = known.get(readStateIndex);
            if (view != null) {
                return view;
            }
            long[] boundaries = owner.readBoundaries();
            int first = Arrays.binarySearch(boundaries, readStateIndex);
            if (known.isEmpty() || first < 0 || first == boundaries.length - 1) {
                return null;
            }
            long last = boundaries[boundaries.length - 1];
            long[] recorded = Arrays.copyOfRange(boundaries, first, boundaries.length);
            // Continue from the latest known view at or before this boundary; read the events through the last one.
            Map.Entry<Long, Entity<?>> earlier = known.floorEntry(readStateIndex);
            Entity<?> base = earlier == null ? null : earlier.getValue();
            Map<Long, Entity<?>> views;
            boolean retrying = retryStoredTypes;
            retryStoredTypes = true;
            try {
                if (storedAsSubtype.contains(key)) {
                    views = recordViews(storedTarget(target, last), readStateIndex, recorded, base);
                } else {
                    try {
                        views = recordViews(target, readStateIndex, recorded, base);
                    } catch (StoredSubtypeException mismatch) {
                        views = recordViews(storedTarget(target, last), readStateIndex, recorded, base);
                        storedAsSubtype.add(key);
                    }
                }
            } catch (RuntimeException unavailable) {
                // The later boundaries may lie beyond any event that needs this dependency, where its history need
                // not be readable. The ordinary read reports a failure that affects this boundary.
                unbatchedDependencies.add(key);
                return null;
            } finally {
                retryStoredTypes = retrying;
            }
            if (views == null) {
                unbatchedDependencies.add(key);
                return null;
            }
            known.putAll(views);
            while (known.size() > 1_024) {
                known.pollFirstEntry();
            }
            return known.get(readStateIndex);
        }

        private MutationPlan.ResolvedModel storedTarget(MutationPlan.ResolvedModel target, long stateIndex) {
            return withStoredTypes(List.of(target), loadHeads(
                    List.of(target.modelId()), ModelReadBoundary.at(stateIndex)).heads()).getFirst();
        }

        /** The views of the target at each of the boundaries, or {@code null} if they could not be read up to the last. */
        private Map<Long, Entity<?>> recordViews(MutationPlan.ResolvedModel target, long readStateIndex,
                                                 long[] boundaries, Entity<?> base) {
            long last = boundaries[boundaries.length - 1];
            ViewRecorder recorder = new ViewRecorder(boundaries);
            // A view of the declared supertype cannot be continued as the stored type.
            Map<ModelKey, Entity<?>> bases = base == null || base.type() != target.modelType() ? null
                    : Map.of(new ModelKey(target.modelId(), target.modelType()), base);
            ReconstructionBatch loaded = reconstruct(
                    List.of(target), new ReplayWindow(ModelReadBoundary.at(last), readStateIndex, null, -1),
                    false, null, null, null, null, bases, recorder);
            return loaded.stateIndex() == last ? recorder.finish(loaded.entities().get(target.modelId())) : null;
        }

        private Map<String, Entity<?>> viewsAt(
                List<MutationPlan.ResolvedModel> targets,
                long readStateIndex,
                String commitId,
                int substep,
                long commitStateIndex,
                MutableReconstruction owner) {
            LinkedHashMap<String, Entity<?>> result = new LinkedHashMap<>();
            List<MutationPlan.ResolvedModel> missing =
                    new ArrayList<>();
            for (MutationPlan.ResolvedModel target : targets) {
                ViewKey key = new ViewKey(
                        target.modelId(), target.modelType(), readStateIndex,
                        commitId, substep, commitStateIndex);
                Entity<?> cached = reconstructed.get(key);
                if (cached == null && owner != null && substep == 0) {
                    cached = dependencyView(target, readStateIndex, owner);
                    if (cached != null) {
                        reconstructed.put(key, cached);
                    }
                }
                if (cached == null) {
                    missing.add(target);
                } else {
                    result.put(target.modelId(), cached);
                }
            }
            if (missing.isEmpty()) {
                return result;
            }
            ReplayWindow window = substep == 0
                    ? ReplayWindow.complete(
                            ModelReadBoundary.at(readStateIndex))
                    : ReplayWindow.commitPrefix(
                            readStateIndex, commitId, substep);
            ReconstructionBatch loaded;
            if (requiresStoredReadTypes(missing)) {
                LoadResult heads = loadHeads(missing.stream().map(MutationPlan.ResolvedModel::modelId).toList(),
                        window.boundary());
                loaded = reconstructResolved(resolveStoredReadTypes(missing, heads.heads()), window, false,
                        null, heads.heads(), null);
            } else {
                loaded = reconstructStored(missing, window, null);
            }
            if (substep == 0
                && loaded.stateIndex() != readStateIndex) {
                throw new EventSourcingException(
                        "Historical model load moved from state index %d to %d"
                                .formatted(readStateIndex, loaded.stateIndex()));
            }
            for (MutationPlan.ResolvedModel target : missing) {
                Entity<?> entity = loaded.entities().get(target.modelId());
                reconstructed.put(new ViewKey(
                        target.modelId(), target.modelType(), readStateIndex,
                        commitId, substep, commitStateIndex), entity);
                result.put(target.modelId(), entity);
                NavigableMap<Long, Entity<?>> known = owner == null || substep != 0 ? null
                        : replayedDependencies.get(new ModelKey(target.modelId(), target.modelType()));
                if (known != null) {
                    known.put(readStateIndex, entity);
                }
            }
            return ordered(targets, result);
        }

        /**
         * Reads targets that may declare a supertype of what was stored, like the target of an apply on that supertype.
         * Their events may need the stored type, so a mismatch is read once more with the types that their heads name.
         */
        private ReconstructionBatch reconstructStored(List<MutationPlan.ResolvedModel> targets, ReplayWindow window,
                                                      HeadProbe probe) {
            StoredSubtypeException mismatch = null;
            if (targets.stream().noneMatch(target -> storedAsSubtype.contains(
                    new ModelKey(target.modelId(), target.modelType())))) {
                boolean retrying = retryStoredTypes;
                retryStoredTypes = true;
                try {
                    return reconstruct(targets, window, false, probe);
                } catch (StoredSubtypeException failure) {
                    mismatch = failure;
                } finally {
                    retryStoredTypes = retrying;
                }
            }
            LoadResult heads = loadHeads(targets.stream().map(MutationPlan.ResolvedModel::modelId).toList(),
                    window.boundary());
            List<MutationPlan.ResolvedModel> stored = withStoredTypes(targets, heads.heads());
            if (stored == targets) {
                if (mismatch != null) { throw unresolved(mismatch); }
                return reconstruct(targets, window, false);
            }
            targets.stream().filter(target -> !stored.contains(target)).forEach(target -> storedAsSubtype.add(
                    new ModelKey(target.modelId(), target.modelType())));
            return reconstructResolved(stored, window, false, null, heads.heads(), null);
        }

        private EventSourcingException incompleteHistory(String modelId) {
            return new EventSourcingException(
                    "Cannot reconstruct model '%s' because its stored event history is incomplete"
                            .formatted(modelId));
        }

        private final class MutableReconstruction {
            private MutationPlan.ResolvedModel target;
            private final Entity<?> base;
            private Entity<?> current;
            private ModelEventMembership previous;
            private ModelEventStream page;
            private ReplayWindow window;
            private long[] readBoundaries;
            private ViewRecorder recorder;

            private Class<?> storedSubtype() {
                ModelHeadState head = page == null ? null : page.getHead();
                return head == null || !target.modelId().equals(head.getModelId()) ? null
                        : ModelReplayCursor.this.storedSubtype(target, head);
            }

            /** The distinct read boundaries, ascending, of the first-substep events replayed from the current page. */
            private long[] readBoundaries() {
                if (readBoundaries == null) {
                    var boundaries = LongStream.builder();
                    if (page != null) {
                        window.memberships(page).forEachRemaining(membership -> {
                            if (membership.getSubstep() == 0 && membership.getReadStateIndex() >= 0L) {
                                boundaries.add(membership.getReadStateIndex());
                            }
                        });
                    }
                    readBoundaries = boundaries.build().sorted().distinct().toArray();
                }
                return readBoundaries;
            }

            private MutableReconstruction(
                    MutationPlan.ResolvedModel target, Entity<?> base) {
                this.target = target;
                this.base = base;
                this.current = base == null ? empty(target) : base;
            }

            private void resolve(String modelId) {
                if (target.modelId().equals(modelId)) {
                    return;
                }
                if (previous != null
                    || base != null && base.isPresent()) {
                    throw new EventSourcingException(
                            "Model alias '%s' resolved after reconstruction started"
                                    .formatted(target.modelId()));
                }
                target = new MutationPlan.ResolvedModel(
                        modelId,
                        target.modelType(),
                        target.access(),
                        target.sourceProperties());
                current = empty(target);
            }

            private void apply(StoredEvent storedEvent) {
                apply(
                        storedEvent,
                        (List<PreparedReplay>) null);
            }

            private void apply(
                    StoredEvent storedEvent,
                    List<PreparedReplay> prepared) {
                ModelEventMembership membership = storedEvent.membership();
                if (recorder != null) {
                    recorder.before(membership.getStateIndex(), current);
                }
                if (window != null && window.prefix() && membership.getStateIndex() > window.baseStateIndex()
                    && stateIndex(current) <= window.baseStateIndex()) {
                    // Later commits continue from this state: what this commit reads does not include all others.
                    rememberReplayedState(target, current);
                }
                Entity<?> begin = followsCurrent(membership, previous)
                        ? current
                        : viewAt(
                                target, membership.getReadStateIndex(),
                                membership.getCommitId(), membership.getSubstep(),
                                membership.getStateIndex());
                current = Session.this.apply(
                        target, begin, storedEvent,
                        prepared == null ? prepareReplay(target, membership, storedEvent) : prepared, this);
                previous = membership;
                rememberCheckpoint(target, current);
            }

            private boolean followsCurrent(
                    ModelEventMembership membership,
                    ModelEventMembership previous) {
                return previous == null
                        ? base == null || membership.getReadStateIndex() >= stateIndex(base)
                          || window != null && window.prefix() && stateIndex(base) > window.baseStateIndex()
                             && membership.getCommitId().equals(window.prefixCommitId())
                        : membership.getReadStateIndex() >= previous.getStateIndex()
                          || sameEarlierCommit(previous, membership);
            }

            private void applyCompiled(
                    StoredEvent storedEvent,
                    MutationPlan definition) {
                DeserializingMessage event =
                        serializer.deserializeFirstMessageOrNull(
                                storedEvent.event(),
                                EVENT,
                                null);
                if (event == null) {
                    throw new EventSourcingException(
                            "Stored model event at state %d was unexpectedly dropped"
                                    .formatted(
                                            storedEvent.membership()
                                                    .getStateIndex()));
                }
                event = replayRestoration.apply(event);
                apply(storedEvent, List.of(
                        new PreparedReplay(event, definition, null)));
            }

        }

        private void rememberCheckpoint(
                MutationPlan.ResolvedModel target, Entity<?> entity) {
            EntityMetadata.RootConfiguration configuration = EntityMetadata.of(target.modelType())
                    .rootConfiguration().orElseThrow();
            int period = configuration.checkpointPeriod();
            if (period <= 0 || entity.sequenceNumber() < 0
                || Math.floorMod(entity.sequenceNumber() + 1L, period) != 0L) {
                return;
            }
            NavigableMap<Long, Entity<?>> known = checkpoints.computeIfAbsent(
                    new ModelKey(target.modelId(), target.modelType()),
                    ignored -> Collections.synchronizedNavigableMap(new TreeMap<>()));
            synchronized (known) {
                known.put(stateIndex(entity), entity);
                while (known.size() > 1_024) {
                    known.pollFirstEntry();
                }
            }
        }

        private Entity<?> apply(
                MutationPlan.ResolvedModel target,
                Entity<?> begin,
                StoredEvent storedEvent,
                List<PreparedReplay> prepared,
                MutableReconstruction owner) {
            ModelEventMembership membership =
                    storedEvent.membership();
            Entity<?> result = begin;
            for (PreparedReplay preparedReplay : prepared) {
                DeserializingMessage event = preparedReplay.event();
                Class<?> payloadType = event.getPayloadClass();
                if (event.getPayload() instanceof DirectModelUpdate update) {
                    Data<byte[]> state = update.target(target.modelId()).getState();
                    result = updateValue(
                            result,
                            state == null ? null : serializer.deserialize(state));
                    continue;
                }
                if (event.getPayload() instanceof CascadedModelDeletion) {
                    result = updateValue(result, null);
                    continue;
                }
                MutationPlan definition = preparedReplay.definition();
                if (definition.empty()) {
                    // The event may change a member that only the stored subtype declares.
                    Class<?> storedType = retryStoredTypes && owner != null ? owner.storedSubtype() : null;
                    boolean storedAsSubtype = storedType != null && !modelDefinitionCompiler.compileReplay(
                            payloadType, storedType, applyOwners(event, target)).empty();
                    if (!storedAsSubtype && EntityMetadata.of(target.modelType()).rootConfiguration().orElseThrow()
                            .ignoreUnknownEvents()) {
                        continue;
                    }
                    ModelReadException missing = ModelReadException.failure(ModelReadException.Kind.MISSING_REPLAY_HANDLER,
                            ModelReadException.Operation.APPLY_EVENT, target.modelId(), null, target.modelType(),
                            storedEvent.event().getData(), serializer, new EventSourcingException(
                                    "No replay apply found for %s on model %s"
                                            .formatted(payloadType.getName(), target.modelType().getName())));
                    throw storedAsSubtype ? new StoredSubtypeException(missing, null) : missing;
                }
                if (definition.direct()) {
                    CommitAttempt context = CommitAttempt.createSingle(
                            stateIndex(result), target.modelId(), target.modelType(),
                            MutationPlan.Access.READ_WRITE, List.of(), result);
                    result = updateValue(
                            result, replayValue(
                                    target, membership,
                                    event, context, definition));
                    continue;
                }
                Map<String, String> aliases = new LinkedHashMap<>();
                MutationPlan.Resolution resolution = selectRetainedAliases(
                        preparedReplay.resolution(), CommitAttempt.retainedAliasSelections(event), aliases);
                if (resolution.hasAncestorDependencies()) {
                    long relationshipBoundary =
                            membership.getReadStateIndex();
                    // Later substeps can use ancestors created within this first commit, even when its
                    // original read boundary precedes all model state. They resolve at commit(substep - 1).
                    if (relationshipBoundary < 0L && membership.getSubstep() == 0) {
                        throw new EventSourcingException(
                                "Model event at state %d requires an ancestor before any model state was observed"
                                        .formatted(
                                                membership
                                                        .getStateIndex()));
                    }
                    ReplayAncestorKey key =
                            new ReplayAncestorKey(
                                    resolution,
                                    relationshipBoundary,
                                    membership.getCommitId(),
                                    membership.getSubstep());
                    MutationPlan.Resolution directResolution =
                            resolution;
                    boolean firstSubstep =
                            membership.getSubstep() == 0;
                    resolution =
                            replayAncestorResolutions.computeIfAbsent(
                                    key, ignored -> {
                                        MutationPlan.Resolution known = !firstSubstep || owner == null ? null
                                                : ancestorsDuringReplay(directResolution, relationshipBoundary, owner);
                                        if (known != null) {
                                            return known;
                                        }
                                        AncestorResult ancestors =
                                                resolveAncestors(
                                                        directResolution,
                                                        firstSubstep
                                                                ? ModelReadBoundary.at(
                                                                        relationshipBoundary)
                                                                : ModelReadBoundary.commit(
                                                                        membership.getCommitId(),
                                                                        membership.getSubstep() - 1),
                                                        Map.of(), null,
                                                        true, false, false,
                                                        COMMIT_ANCESTOR_MAX_DEPTH,
                                                        COMMIT_ANCESTOR_MAX_MODELS);
                                        boolean invalidBoundary =
                                                firstSubstep
                                                        ? ancestors
                                                                  .stateIndex()
                                                          != relationshipBoundary
                                                        : ancestors
                                                                  .stateIndex()
                                                          < relationshipBoundary
                                                          || ancestors
                                                                     .stateIndex()
                                                             >= membership
                                                                     .getStateIndex();
                                        if (invalidBoundary) {
                                            throw new EventSourcingException(
                                                    "Historical ancestor graph for commit %s substep %d "
                                                    + "resolved invalid boundary %d (read=%d, event=%d)"
                                                            .formatted(
                                                                    membership
                                                                            .getCommitId(),
                                                                    membership
                                                                            .getSubstep(),
                                                                    ancestors
                                                                            .stateIndex(),
                                                                    relationshipBoundary,
                                                                    membership
                                                                            .getStateIndex()));
                                        }
                                        return ancestors.resolution();
                                    });
                }
                List<MutationPlan.ResolvedModel> dependencies =
                        resolution.models().stream()
                                .filter(dependency -> !dependency.modelId()
                                        .equals(target.modelId()))
                                .toList();
                Map<String, Entity<?>> dependencyViews = dependencies.isEmpty()
                        ? Map.of()
                        : viewsAt(
                                dependencies,
                                membership.getReadStateIndex(),
                                membership.getCommitId(),
                                membership.getSubstep(),
                                membership.getStateIndex(), owner);
                Map<String, Entity<?>> loaded;
                if (dependencies.isEmpty()
                    && resolution.models().size() == 1
                    && resolution.models().getFirst().modelId()
                            .equals(target.modelId())) {
                    loaded = Map.of(target.modelId(), result);
                } else {
                    loaded = new LinkedHashMap<>();
                    for (MutationPlan.ResolvedModel dependency :
                            resolution.models()) {
                        Entity<?> entity =
                                dependency.modelId().equals(target.modelId())
                                        ? result
                                        : dependencyViews.get(
                                                dependency.modelId());
                        loaded.put(dependency.modelId(), entity);
                    }
                }
                CommitAttempt context = replayContext(
                        membership.getReadStateIndex(), resolution, loaded, aliases);
                result = updateValue(
                        result, replayValue(
                                target, membership,
                                event, context, definition));
            }
            return withMembership(result, storedEvent, begin);
        }

        /**
         * Selects the ancestors that a replayed event observed at its read boundary from one read of the
         * relationships over all remaining read boundaries of the page being replayed. Returns {@code null} to read
         * the relationships at this boundary alone: when the store does not return periods, when this is the last
         * boundary, or when the selection fails and the ordinary read must report why.
         */
        private MutationPlan.Resolution ancestorsDuringReplay(
                MutationPlan.Resolution resolution, long readStateIndex, MutableReconstruction owner) {
            LinkedHashSet<String> roots = new LinkedHashSet<>();
            resolution.models().forEach(target -> roots.add(target.modelId()));
            AncestryPeriod period = ancestryPeriods.get(roots);
            if (period == AncestryPeriod.UNAVAILABLE) {
                return null;
            }
            if (period == null || readStateIndex < period.first() || readStateIndex > period.last()) {
                if (relationshipPeriodsUnsupported) {
                    return null;
                }
                long[] boundaries = owner.readBoundaries();
                int first = Arrays.binarySearch(boundaries, readStateIndex);
                if (first < 0 || first == boundaries.length - 1) {
                    return null;
                }
                long last = boundaries[boundaries.length - 1];
                GetModelGraphResult graph;
                try {
                    graph = getModelGraph(GetModelGraph.ancestors(
                                    List.copyOf(roots), ModelReadBoundary.at(last),
                                    COMMIT_ANCESTOR_MAX_DEPTH, COMMIT_ANCESTOR_MAX_MODELS, 0, 0L)
                                                  .withSinceStateIndex(readStateIndex));
                } catch (RuntimeException unavailable) {
                    // The relationships of the whole period may exceed limits that those of one boundary respect.
                    ancestryPeriods.put(roots, AncestryPeriod.UNAVAILABLE);
                    return null;
                }
                if (graph.getEvents().getStateIndex() != last) {
                    ancestryPeriods.put(roots, AncestryPeriod.UNAVAILABLE);
                    return null;
                }
                Map<String, ModelHeadState> heads = new LinkedHashMap<>();
                graph.getEvents().getStreams().forEach(stream -> {
                    if (stream.getHead() != null) {
                        heads.put(stream.getModelId(), stream.getHead());
                    }
                });
                boolean covered = Objects.equals(graph.getSinceStateIndex(), readStateIndex);
                // A store without periods answered with the relationships at the last boundary: keep those.
                period = new AncestryPeriod(covered ? readStateIndex : last, last, graph.getEdges(), heads);
                ancestryPeriods.put(roots, period);
                if (!covered) {
                    relationshipPeriodsUnsupported = true;
                    return null;
                }
            }
            List<ModelGraphEdge> edges = new ArrayList<>();
            for (ModelGraphEdge edge : period.edges()) {
                if (edge.getValidFrom() <= readStateIndex
                    && (edge.getValidUntil() == null || readStateIndex < edge.getValidUntil())) {
                    edges.add(edge);
                }
            }
            try {
                return selectAncestors(
                        resolution, roots, edges, period.heads(), Map.of(), null, readStateIndex, true, false, false,
                        COMMIT_ANCESTOR_MAX_DEPTH, COMMIT_ANCESTOR_MAX_MODELS).resolution();
            } catch (RuntimeException unresolved) {
                return null;
            }
        }

        private List<PreparedReplay> prepareReplay(
                MutationPlan.ResolvedModel target,
                ModelEventMembership membership,
                StoredEvent storedEvent) {
            return deserialize(target.modelType(), membership, storedEvent).stream()
                    .map(event -> {
                        Class<?> payloadType =
                                event.getPayloadClass();
                        Set<Class<?>> applyOwners = applyOwners(event, target);
                        requireUpdateTarget(event, target, applyOwners);
                        MutationPlan definition = modelDefinitionCompiler.compileReplay(
                                payloadType, target.modelType(), applyOwners);
                        return new PreparedReplay(
                                event,
                                definition,
                                definition.empty()
                                || definition.direct()
                                        ? null
                                        : definition.targets()
                                                .resolveReplay(event, target));
                    })
                    .toList();
        }

        private Object replayValue(
                MutationPlan.ResolvedModel target,
                ModelEventMembership membership,
                DeserializingMessage event,
                CommitAttempt context,
                MutationPlan definition) {
            try {
                context.withReplayReads(repository, membership.getSubstep() == 0
                        ? ModelReadBoundary.at(membership.getReadStateIndex())
                        : ModelReadBoundary.commit(membership.getCommitId(), membership.getSubstep() - 1),
                        membership, replayStorageFence)
                        .withAliasSelections(CommitAttempt.retainedAliasSelections(event));
                DeserializingMessage replayEvent = definition.direct()
                        ? event : MutationPlan.withTargetOf(event, new DeserializingMessage(
                                event.toMessage(), EVENT, null, serializer));
                if (!definition.requiresReplayDependencies()) {
                    return ModelReducer.replay(definition, replayEvent, context, target.modelId());
                }
                return ModelReducer.replay(
                        definition, replayEvent, context, target.modelId(),
                        (resolution, current) -> replayDependencies(resolution, current, membership));
            } catch (Throwable failure) {
                throw ModelReadException.failure(ModelReadException.Kind.APPLICATION_FAILURE,
                        ModelReadException.Operation.APPLY_EVENT, target.modelId(), null, target.modelType(),
                        event.getSerializedObject().getData(), serializer, failure).atState(membership.getStateIndex());
            }
        }

        /** Replaces ids in the payload by those of the Models that they selected as an alias when it was applied. */
        private MutationPlan.Resolution selectRetainedAliases(
                MutationPlan.Resolution resolution, Map<String, String> retained, Map<String, String> aliases) {
            if (retained.isEmpty()) { return resolution; }
            Map<String, MutationPlan.ResolvedModel> targets = new LinkedHashMap<>();
            for (MutationPlan.ResolvedModel target : resolution.models()) {
                String owner = target.access().writes() ? null
                        : CommitAttempt.injectedSelection(retained, target.modelId());
                if (owner != null) {
                    aliases.put(target.modelId(), owner);
                    target = withId(target, owner);
                }
                MutationPlan.merge(targets, target);
            }
            return aliases.isEmpty() ? resolution : resolution.withResolvedModels(List.copyOf(targets.values()));
        }

        /**
         * Creates the begin-state of a replayed apply. An id for which the event retained no selection follows the
         * alias as it is now. If Models are injected by id only, the apply may have received no Model instead, so
         * the context then refuses the Model that the alias selects.
         */
        private CommitAttempt replayContext(long readStateIndex, MutationPlan.Resolution resolution,
                                            Map<String, Entity<?>> loaded, Map<String, String> aliases) {
            Map<String, MutationPlan.ResolvedModel> targets = new LinkedHashMap<>();
            Map<String, Entity<?>> canonical = new LinkedHashMap<>();
            for (MutationPlan.ResolvedModel target : resolution.models()) {
                Entity<?> entity = loaded.get(target.modelId());
                String id = entity.id().toString();
                if (id.equals(target.modelId()) || target.access().writes()) {
                    canonical.put(target.modelId(), entity);
                } else if (aliases.containsValue(target.modelId())) {
                    canonical.put(target.modelId(), empty(target)); // has become an alias of another Model since
                } else if (modelDefinitionCompiler.aliasTargets()) {
                    canonical.put(target.modelId(), entity);
                } else {
                    aliases.put(target.modelId(), id);
                    target = withId(target, id);
                    canonical.putIfAbsent(id, entity);
                }
                MutationPlan.merge(targets, target);
            }
            return CommitAttempt.create(readStateIndex, aliases.isEmpty() ? resolution
                            : resolution.withResolvedModels(List.copyOf(targets.values())), canonical)
                    .withAliasResolutions(aliases);
        }

        private static MutationPlan.ResolvedModel withId(MutationPlan.ResolvedModel target, String modelId) {
            return new MutationPlan.ResolvedModel(
                    modelId, target.modelType(), target.access(), target.sourceProperties());
        }

        private CommitAttempt replayDependencies(MutationPlan.Resolution resolution, CommitAttempt context,
                                                  ModelEventMembership membership) {
            Map<String, String> aliases = new LinkedHashMap<>();
            resolution = selectRetainedAliases(resolution, context.replayedAliasSelections(), aliases);
            if (resolution.hasAncestorDependencies()) {
                Map<String, Object> staged = new LinkedHashMap<>();
                context.entities().forEach((id, entity) -> staged.put(id, entity.get()));
                resolution = resolveAncestors(resolution,
                        membership.getSubstep() == 0 ? ModelReadBoundary.at(membership.getReadStateIndex())
                                : ModelReadBoundary.commit(membership.getCommitId(), membership.getSubstep() - 1),
                        staged, null, true, false, false, COMMIT_ANCESTOR_MAX_DEPTH, COMMIT_ANCESTOR_MAX_MODELS)
                        .resolution();
            }
            List<MutationPlan.ResolvedModel> missing = resolution.models().stream()
                    .filter(value -> !context.entities().containsKey(value.modelId())).toList();
            Map<String, Entity<?>> loaded = new LinkedHashMap<>();
            resolution.models().forEach(value -> {
                Entity<?> existing = context.entity(value.modelId());
                if (existing != null) { loaded.put(value.modelId(), existing); }
            });
            if (!missing.isEmpty()) {
                loaded.putAll(viewsAt(missing, membership.getReadStateIndex(), membership.getCommitId(),
                        membership.getSubstep(), membership.getStateIndex()));
            }
            return replayContext(context.readStateIndex(), resolution, loaded, aliases)
                    .withReplayReads(repository, context.graphReadBoundary(), membership, replayStorageFence)
                    .withAliasSelections(context);
        }

        private List<DeserializingMessage> deserialize(
                Class<?> modelType,
                ModelEventMembership membership,
                StoredEvent storedEvent) {
            boolean ignoreUnknown = EntityMetadata.of(modelType).rootConfiguration().orElseThrow()
                    .ignoreUnknownEvents();
            PayloadKey key = new PayloadKey(
                    membership.getStateIndex(), ignoreUnknown);
            return deserializedEvents.computeIfAbsent(key, ignored ->
                    serializer.deserializeMessages(
                                    Stream.of(storedEvent.event()), EVENT,
                                    ignoreUnknown ? UnknownTypeStrategy.IGNORE : UnknownTypeStrategy.FAIL)
                            .map(replayRestoration)
                            .map(this::withUpdateTarget)
                            .toList());
        }

        @SuppressWarnings("unchecked")
        private Entity<?> empty(MutationPlan.ResolvedModel target) {
            EntityMetadata metadata = EntityMetadata.validate(target.modelType());
            return ImmutableModelRoot.initial(
                    target.modelId(), (Class<Object>) target.modelType(),
                    metadata.entityId().orElseThrow().name(), null, entityHelper, serializer);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private Entity<?> updateValue(Entity<?> entity, Object value) {
            return ((Entity) entity).update(ignored -> value);
        }

        @SuppressWarnings("unchecked")
        private Entity<?> withMembership(
                Entity<?> entity,
                StoredEvent storedEvent,
                Entity<?> previous) {
            ModelEventMembership membership = storedEvent.membership();
            return withMembership(
                    entity,
                    membership.getSequenceNumber(),
                    membership.getStateIndex(),
                    storedEvent.event(),
                    previous);
        }

        @SuppressWarnings("unchecked")
        private Entity<?> withMembership(
                Entity<?> entity,
                long sequenceNumber,
                long stateIndex,
                SerializedMessage event,
                Entity<?> previous) {
            return withMembershipValue(
                    entity,
                    entity.get(),
                    sequenceNumber,
                    stateIndex,
                    event,
                    previous);
        }

        @SuppressWarnings("unchecked")
        private Entity<?> withMembershipValue(
                Entity<?> entity,
                Object value,
                long sequenceNumber,
                long stateIndex,
                SerializedMessage event,
                Entity<?> previous) {
            EntityMetadata.RootConfiguration configuration = EntityMetadata.of(entity.type())
                    .rootConfiguration().orElseThrow();
            return ImmutableModelRoot.revision(
                    entity.id(), (Class<Object>) entity.type(), entity.idProperty(), value,
                    entityHelper, serializer, event.getMessageId(), event.getIndex(),
                    Instant.ofEpochMilli(event.getTimestamp()), sequenceNumber, stateIndex,
                    castPrevious(ImmutableRoot.retainPrevious(previous, configuration)))
                    .withDeadlines(DeadlineMetadata.read(event.getMetadata(), entity.id().toString(),
                                                        DeadlineMetadata.get(previous)));
        }

        private Entity<?> withHead(Entity<?> entity, ModelHeadState head) {
            if (head == null) {
                return entity;
            }
            if (entity instanceof ImmutableModelRoot<?> model
                && model.sequenceNumber() == head.getSequenceNumber()
                && model.stateIndex() == head.getStateIndex()) {
                return entity;
            }
            return ModelReplayCursor.this.withHead(entity, head, entity.previous());
        }

        private void validateReconstruction(
                MutationPlan.ResolvedModel target,
                ModelHeadState head,
                Entity<?> entity) {
            if (head == null) {
                if (entity.isPresent()) {
                    throw new EventSourcingException(
                            "Missing model head for reconstructed " + target.modelId());
                }
                return;
            }
            if (head.isDeleted() != entity.isEmpty()) {
                throw new EventSourcingException(
                        "Model '%s' reconstructed deletion=%s but its head reports deletion=%s"
                                .formatted(target.modelId(), entity.isEmpty(), head.isDeleted()));
            }
            validateValueId(target.modelId(), EntityMetadata.of(target.modelType()), entity.get());
        }
    }

    static long stateIndex(Entity<?> entity) {
        return entity instanceof ModelRoot<?> model ? model.stateIndex() : -1L;
    }

    private static boolean sameEarlierCommit(
            ModelEventMembership previous, ModelEventMembership current) {
        return previous.getCommitId().equals(current.getCommitId())
               && previous.getSubstep() < current.getSubstep();
    }

    static void validateValueId(
            String modelId, EntityMetadata metadata, Object value) {
        if (!metadata.identifies(modelId, value)) {
            throw new EventSourcingException(
                    "Stored model document '%s' reports @EntityId '%s'"
                            .formatted(modelId, metadata.functionalIdOf(value)));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> castPrevious(Entity<?> entity) {
        return (Entity<T>) entity;
    }

    record ReconstructionBatch(
            long stateIndex, Map<String, Entity<?>> entities, Map<String, ModelCache.Stamp> cachePublications) {
    }

    private record StoredEvent(
            ModelEventMembership membership,
            SerializedMessage event) {
    }

    /** Captures the view of one Model at each of a set of ascending boundaries while its events are replayed. */
    private static final class ViewRecorder {
        private final long[] boundaries;
        private final Map<Long, Entity<?>> views = new HashMap<>();
        private int next;

        private ViewRecorder(long[] boundaries) {
            this.boundaries = boundaries;
        }

        /** Called before an event is applied: {@code current} is the view at every boundary before that event. */
        private void before(long eventStateIndex, Entity<?> current) {
            while (next < boundaries.length && boundaries[next] < eventStateIndex) {
                views.put(boundaries[next++], current);
            }
        }

        private Map<Long, Entity<?>> finish(Entity<?> last) {
            while (next < boundaries.length) {
                views.put(boundaries[next++], last);
            }
            return views;
        }
    }

    private record ViewKey(
            String modelId,
            Class<?> modelType,
            long readStateIndex,
            String commitId,
            int substep,
            long commitStateIndex) {

        private static ViewKey state(
                MutationPlan.ResolvedModel target,
                long stateIndex) {
            return new ViewKey(
                    target.modelId(), target.modelType(), stateIndex,
                    null, Integer.MAX_VALUE, stateIndex);
        }
    }

    private record ReplayWindow(
            ModelReadBoundary boundary,
            Long baseStateIndex,
            String prefixCommitId,
            int prefixSubstep) {

        private static ReplayWindow complete(
                ModelReadBoundary boundary) {
            return new ReplayWindow(
                    boundary, boundary.stateIndex(), null, -1);
        }

        private static ReplayWindow commitPrefix(
                long readStateIndex,
                String commitId,
                int exclusiveSubstep) {
            return new ReplayWindow(
                    ModelReadBoundary.commit(
                            commitId, exclusiveSubstep - 1),
                    readStateIndex, commitId, exclusiveSubstep);
        }

        private boolean prefix() {
            return prefixCommitId != null;
        }

        private boolean allowCurrentCache() {
            return !prefix()
                   && boundary.commitId() == null
                   && boundary.eventIndex() == null;
        }

        private boolean includes(
                ModelEventMembership membership) {
            return !prefix()
                   || membership.getStateIndex() <= baseStateIndex
                      || prefixCommitId.equals(membership.getCommitId())
                         && membership.getSubstep() < prefixSubstep;
        }

        private Iterator<ModelEventMembership> memberships(
                ModelEventStream stream) {
            return prefix()
                    ? stream.getMemberships().stream()
                            .filter(this::includes).iterator()
                    : stream.getMemberships().iterator();
        }
    }

    private record ModelKey(String modelId, Class<?> modelType) {
    }

    private record PayloadKey(long stateIndex, boolean ignoreUnknown) {
    }

    private record PreparedReplay(
            DeserializingMessage event,
            MutationPlan definition,
            MutationPlan.Resolution resolution) {
    }

    record ValidatedPage(
            GetModelEventsResult response,
            PayloadLookup payloads,
            int advanced) {
    }

    private record PageRequest(
            List<String> active,
            int perStreamLimit,
            GetModelEvents request) {
    }

    private record PayloadLookup(
            long[] stateIndices,
            SerializedMessage[] events,
            Map<Long, Integer> unorderedOrdinals) {

        private static PayloadLookup validate(
                List<ModelEventPayload> payloads,
                long responseStateIndex,
                long maxPayloadBytes) {
            long[] stateIndices = new long[payloads.size()];
            SerializedMessage[] events = new SerializedMessage[payloads.size()];
            boolean sorted = true;
            long payloadBytes = 0L;
            for (int index = 0; index < payloads.size(); index++) {
                ModelEventPayload payload = payloads.get(index);
                if (payload == null || payload.getEvent() == null) {
                    throw invalid("Model event response contains a null payload");
                }
                if (payload.getStateIndex() < 0L
                    || payload.getStateIndex() > responseStateIndex) {
                    throw invalid(
                            "Model event payload has invalid state index "
                            + payload.getStateIndex());
                }
                stateIndices[index] = payload.getStateIndex();
                events[index] = payload.getEvent();
                sorted &= index == 0
                          || stateIndices[index - 1] < stateIndices[index];
                payloadBytes = addSaturated(
                        payloadBytes, payload.getEvent().getBytes());
            }
            Map<Long, Integer> unordered = null;
            if (!sorted) {
                unordered = new HashMap<>(payloads.size() * 4 / 3 + 1);
                for (int index = 0; index < stateIndices.length; index++) {
                    if (unordered.putIfAbsent(stateIndices[index], index) != null) {
                        throw invalid(
                                "Duplicate model event payload at state index "
                                + stateIndices[index]);
                    }
                }
            }
            if (payloads.size() > 1 && maxPayloadBytes > 0L
                && payloadBytes > maxPayloadBytes) {
                throw invalid(
                        "Model event response contains %d serialized event bytes, exceeding limit %d"
                                .formatted(payloadBytes, maxPayloadBytes));
            }
            return new PayloadLookup(stateIndices, events, unordered);
        }

        private int size() {
            return stateIndices.length;
        }

        private long stateIndex(int ordinal) {
            return stateIndices[ordinal];
        }

        private int ordinal(long stateIndex) {
            return unorderedOrdinals == null
                    ? Arrays.binarySearch(stateIndices, stateIndex)
                    : unorderedOrdinals.getOrDefault(stateIndex, -1);
        }

        private SerializedMessage getRequired(long stateIndex) {
            int ordinal = ordinal(stateIndex);
            return Objects.requireNonNull(
                    ordinal < 0 ? null : events[ordinal],
                    "Missing validated model payload");
        }
    }

    private record ReplayAncestorKey(
            MutationPlan.Resolution resolution,
            long relationshipBoundary,
            String commitId,
            int substep) {
    }

    record AncestorResult(
            long stateIndex,
            MutationPlan.Resolution resolution,
            ModelAncestorResolver.AncestorReads reads,
            Ancestry ancestry) {
    }

    /**
     * Every ancestor relationship that was valid at any state from {@code first} through {@code last}, with the
     * Model heads at {@code last}.
     */
    private record AncestryPeriod(
            long first, long last, List<ModelGraphEdge> edges, Map<String, ModelHeadState> heads) {
        private static final AncestryPeriod UNAVAILABLE = new AncestryPeriod(0L, -1L, List.of(), Map.of());
    }

    /** Ancestor relationships and heads of one Model as stored at {@code stateIndex}. */
    record Ancestry(long stateIndex, List<ModelGraphEdge> edges, Map<String, ModelHeadState> heads) {
    }

    private record CurrentProjection(
            long stateIndex,
            Map<String, Entity<?>> entities) {
    }

    @FunctionalInterface
    interface DocumentReader {
        DocumentVersion load(
                String modelId, Class<?> modelType, boolean migration);
    }

    record DocumentVersion(Entity<?> entity, ModelHeadState head) {
        DocumentVersion {
            Objects.requireNonNull(entity, "entity");
        }
    }

    record Settings(
            int maxStreamsPerRequest,
            int maxMembershipsPerRequest,
            int maxMembershipsPerStream,
            long maxPayloadBytes,
            boolean prefetchPages) {
        Settings(
                int maxStreamsPerRequest,
                int maxMembershipsPerRequest,
                int maxMembershipsPerStream,
                long maxPayloadBytes) {
            this(maxStreamsPerRequest, maxMembershipsPerRequest,
                 maxMembershipsPerStream, maxPayloadBytes, true);
        }

        Settings {
            if (maxStreamsPerRequest <= 0
                || maxMembershipsPerRequest <= 0
                || maxMembershipsPerStream <= 0
                || maxPayloadBytes <= 0L) {
                throw new IllegalArgumentException("Model event batch limits must be positive");
            }
        }
    }

    record LoadResult(long stateIndex, Map<String, ModelHeadState> heads) {
        LoadResult {
            heads = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(heads));
        }
    }

    @FunctionalInterface
    interface EventBoundaryBarrier {
        EventBoundaryBarrier NONE = ignored -> false;

        /** Waits until migration has processed the event and returns whether the read must be retried. */
        boolean await(long eventIndex);
    }

    /**
     * Drains compatible current reads without a collection timer. One worker performs calls serially; reads queued
     * during a call form the next batch and never inherit that in-flight call's snapshot. Local, large and historical
     * reads retain their direct route.
     */
    static final class ReadBatcher {
        private static final int DIRECT_REQUEST_SIZE = 1_024;

        private final EventStoreClient client;
        private final Function<GetModelEvents, GetModelEventsResult> loader;
        private final int maxStreams;
        private final ConcurrentLinkedQueue<PendingRead> pending = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean flushing = new AtomicBoolean();

        ReadBatcher(EventStoreClient client, int maxStreams) {
            this(client, client::getModelEvents, maxStreams);
        }

        ReadBatcher(
                EventStoreClient client,
                Function<GetModelEvents, GetModelEventsResult> loader,
                int maxStreams) {
            this.client = Objects.requireNonNull(client, "client");
            this.loader = Objects.requireNonNull(loader, "loader");
            this.maxStreams = maxStreams;
        }

        GetModelEventsResult get(GetModelEvents request) {
            if (direct(request)) {
                return loader.apply(request);
            }
            CompletableFuture<GetModelEventsResult> result = enqueue(request);
            try {
                return result.get();
            } catch (InterruptedException failure) {
                // Only abandon this reader. An in-flight storage call may also serve other readers.
                result.cancel(false);
                Thread.currentThread().interrupt();
                throw new EventSourcingException("Interrupted while reading Model events", failure);
            } catch (ExecutionException failure) {
                // This future is already complete. Retain join's exact existing failure contract.
                return result.join();
            }
        }

        CompletableFuture<GetModelEventsResult> getAsync(
                GetModelEvents request) {
            if (direct(request)) {
                CompletableFuture<GetModelEventsResult> result =
                        new CompletableFuture<>();
                Thread worker = Thread.ofVirtual()
                        .name("fluxzero-model-replay-prefetch")
                        .unstarted(() -> {
                            if (result.isCancelled()) {
                                return;
                            }
                            try {
                                result.complete(loader.apply(request));
                            } catch (Throwable failure) {
                                result.completeExceptionally(failure);
                            }
                        });
                result.whenComplete((ignored, failure) -> {
                    if (result.isCancelled()) {
                        worker.interrupt();
                    }
                });
                worker.start();
                return result;
            }
            return enqueue(request);
        }

        private boolean direct(GetModelEvents request) {
            return !current(request) || request.getRequests().isEmpty()
                   || client instanceof LocalEventStoreClient
                   || client instanceof InMemoryEventStore
                   || request.getRequests().size() >= DIRECT_REQUEST_SIZE;
        }

        private CompletableFuture<GetModelEventsResult> enqueue(
                GetModelEvents request) {
            PendingRead read = new PendingRead(request, new CompletableFuture<>());
            pending.add(read);
            if (flushing.compareAndSet(false, true)) {
                Thread.ofVirtual().name("fluxzero-model-read-batcher").start(this::flush);
            }
            return read.result();
        }

        private void flush() {
            while (true) {
                List<PendingRead> reads = new ArrayList<>(maxStreams);
                PendingRead read;
                while (reads.size() < maxStreams && (read = pending.poll()) != null) {
                    if (!read.result().isCancelled()) {
                        reads.add(read);
                    }
                }
                process(reads);
                if (pending.isEmpty()) {
                    flushing.set(false);
                    if (pending.isEmpty() || !flushing.compareAndSet(false, true)) {
                        return;
                    }
                }
            }
        }

        private void process(List<PendingRead> reads) {
            List<PendingRead> remaining = new ArrayList<>(reads);
            while (!remaining.isEmpty()) {
                ReadGroup group = new ReadGroup(maxStreams);
                for (int index = 0; index < remaining.size();) {
                    if (group.add(remaining.get(index))) {
                        remaining.remove(index);
                    } else {
                        index++;
                    }
                }
                group.execute(loader);
            }
        }

        private static boolean current(GetModelEvents request) {
            return !request.getBoundary().historical();
        }

        private record PendingRead(GetModelEvents request, CompletableFuture<GetModelEventsResult> result) {
        }

        private static final class ReadGroup {
            private final int limit;
            private final List<PendingRead> reads = new ArrayList<>();
            private final LinkedHashMap<String, ModelEventStreamRequest> streams = new LinkedHashMap<>();
            private long maxBytes;

            private ReadGroup(int limit) {
                this.limit = limit;
            }

            private boolean add(PendingRead read) {
                int additional = 0;
                for (ModelEventStreamRequest request : read.request().getRequests()) {
                    ModelEventStreamRequest existing = streams.get(request.getModelId());
                    if (existing == null) {
                        additional++;
                    } else if (!existing.equals(request)) {
                        return false;
                    }
                }
                if (!reads.isEmpty() && streams.size() + additional > limit) {
                    return false;
                }
                reads.add(read);
                read.request().getRequests().forEach(
                        request -> streams.putIfAbsent(request.getModelId(), request));
                maxBytes = Math.max(maxBytes, read.request().getMaxBytes());
                return true;
            }

            private void execute(
                    Function<GetModelEvents, GetModelEventsResult> loader) {
                try {
                    GetModelEventsResult response = loader.apply(new GetModelEvents(
                            List.copyOf(streams.values()), ModelReadBoundary.current(), maxBytes));
                    if (reads.size() == 1) {
                        reads.getFirst().result().complete(response);
                        return;
                    }
                    Map<String, ModelEventStream> responseStreams = new HashMap<>();
                    response.getStreams().forEach(stream -> responseStreams.put(stream.getModelId(), stream));
                    for (PendingRead read : reads) {
                        GetModelEventsResult split = split(read.request(), response, responseStreams);
                        if (madeNoProgress(read.request(), split)) {
                            split = loader.apply(read.request());
                        }
                        read.result().complete(split);
                    }
                } catch (Throwable failure) {
                    reads.forEach(read -> read.result().completeExceptionally(failure));
                }
            }

            private static GetModelEventsResult split(
                    GetModelEvents request, GetModelEventsResult response,
                    Map<String, ModelEventStream> responseStreams) {
                List<ModelEventStream> selected = request.getRequests().stream()
                        .map(ModelEventStreamRequest::getModelId).map(responseStreams::get).toList();
                Set<Long> payloads = new java.util.HashSet<>();
                selected.stream().filter(Objects::nonNull).flatMap(stream -> stream.getMemberships().stream())
                        .forEach(membership -> payloads.add(membership.getStateIndex()));
                return new GetModelEventsResult(
                        request.getRequestId(), response.getStateIndex(),
                        response.isExactBoundary(),
                        response.getPayloads().stream()
                                .filter(payload -> payloads.contains(payload.getStateIndex())).toList(), selected);
            }

            private static boolean madeNoProgress(GetModelEvents request, GetModelEventsResult response) {
                boolean incomplete = false;
                for (int index = 0; index < request.getRequests().size(); index++) {
                    ModelEventStreamRequest requested = request.getRequests().get(index);
                    ModelEventStream stream = response.getStreams().get(index);
                    if (stream != null && !stream.getMemberships().isEmpty()) {
                        return false;
                    }
                    incomplete |= requested.getMaxSize() > 0 && stream != null && stream.getHead() != null
                                  && requested.getLastSequenceNumber() < stream.getHead().getSequenceNumber();
                }
                return incomplete;
            }
        }
    }

}
