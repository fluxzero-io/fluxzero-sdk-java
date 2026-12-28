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

import io.fluxzero.common.Registration;
import io.fluxzero.common.api.modeling.ModelCommitTargetResult;
import io.fluxzero.common.api.modeling.ModelUpdate;
import io.fluxzero.common.api.modeling.ModelUpdateKind;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelRoot;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Keeps cached independent models coherent by long-polling the durable model-commit position.
 * <p>
 * Updates first fence an affected cache entry as stale. A coalescing refresh worker then advances the cached value.
 * This deliberately retains an event-sourced value as a replay base while it is stale; foreground callers only use
 * entries that the tracker has proved current.
 */
@Slf4j
final class ModelCacheTracker implements AutoCloseable {

    private static final Runnable NO_OP = () -> {
    };

    private static final int TRACK_BATCH_SIZE = Math.max(
            1,
            Integer.getInteger(
                    "fluxzero.modelCacheTrackBatchSize",
                    65_536));
    private static final long TRACK_WAIT_MILLIS = 30_000L;
    private static final int REFRESH_BATCH_SIZE = 1_024;

    private final EventStoreClient eventStoreClient;
    private final ModelCache cache;
    private final Refresher refresher;
    private final ConcurrentHashMap<String, Entry> entries =
            new ConcurrentHashMap<>();
    private final Set<String> staleModelIds =
            ConcurrentHashMap.newKeySet();
    private final ExecutorService refreshExecutor =
            Executors.newSingleThreadExecutor(
                    Thread.ofVirtual()
                            .name("fluxzero-model-cache-refresh-", 0L)
                            .factory());
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean refreshScheduled =
            new AtomicBoolean();
    private final AtomicBoolean refreshRequested =
            new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Supplier<Fluxzero> application;
    private final Object startMonitor = new Object();
    // Only coordinates proof admission with page start; never held during I/O, cache access or entry locking.
    private final Object publicationMonitor = new Object();
    private final Object trackMonitor = new Object();
    private final Registration evictionRegistration;

    private volatile boolean healthy;
    private volatile boolean unsupported;
    private volatile long cursor = -1L;
    private volatile long materializedCursor = -1L;
    private volatile CompletableFuture<Boolean>
            bootstrap;
    private volatile CompletableFuture<TrackModelUpdatesResult>
            pendingBootstrap;
    private volatile CompletableFuture<TrackModelUpdatesResult>
            pendingTrack;
    private volatile CompletableFuture<Void> processingPage;
    private long processingBoundary = -1L; // guarded by publicationMonitor
    private volatile Thread trackerThread;

    ModelCacheTracker(
            EventStoreClient eventStoreClient,
            ModelCache cache,
            Refresher refresher) {
        this(eventStoreClient, cache, refresher, () -> null);
    }

    ModelCacheTracker(EventStoreClient eventStoreClient, ModelCache cache, Refresher refresher,
                      Supplier<Fluxzero> application) {
        this.application = Objects.requireNonNull(application, "application");
        this.eventStoreClient =
                Objects.requireNonNull(
                        eventStoreClient,
                        "eventStoreClient");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.refresher =
                Objects.requireNonNull(refresher, "refresher");
        this.evictionRegistration =
                cache.registerEvictionListener(
                        eviction -> {
                            if (eviction.getId() == null
                                || cache.get(eviction.getId())
                                   != null) {
                                return;
                            }
                            String modelId = eviction.getId().toString();
                            discardEntry(
                                    modelId,
                                    entries.get(modelId));
                        });
    }

    private void discardEntry(
            String modelId,
            Entry entry) {
        if (entry == null) {
            return;
        }
        // Cache listeners may run under cache locks. Never acquire the entry monitor here: readers hold it
        // while calling the cache. Retire under the map's per-key lock before a replacement can be published.
        entries.computeIfPresent(modelId, (ignored, current) -> {
            if (current != entry) {
                return current;
            }
            staleModelIds.remove(modelId);
            entry.retired = true;
            return null;
        });
        CompletableFuture<Void> refresh = entry.refresh;
        if (entry.retired && refresh != null) {
            refresh.complete(null);
        }
    }

    private static void ensureRefreshWaiter(Entry entry) {
        CompletableFuture<Void> refresh = entry.refresh;
        if (refresh == null || refresh.isDone()) {
            refresh = new CompletableFuture<>();
            entry.refresh = refresh;
        }
        // Retirement cannot take the entry monitor, so it may have completed just before this assignment.
        if (entry.retired) {
            refresh.complete(null);
        }
    }

    /**
     * Returns a cache entry only when every tracked update since its load boundary has been accounted for.
     */
    Entity<?> current(String modelId, Class<?> modelType) {
        CurrentModel current = currentVersion(modelId, modelType);
        return current == null ? null : current.entity();
    }

    /**
     * Returns a current cached model together with the latest global boundary through which that
     * exact value is known to be valid.
     */
    CurrentModel currentVersion(
            String modelId,
            Class<?> modelType) {
        return currentVersion(modelId, modelType, null);
    }

    /** Reuses only already-current evidence; metadata-only reads must not trigger a value refresh/replay. */
    CurrentModel peekCurrentVersion(String modelId, Class<?> modelType) {
        return currentVersion(modelId, modelType, null, false);
    }

    boolean supplyCurrentVersion(
            String modelId,
            Class<?> modelType,
            DefaultModelRepository.CurrentModelSink sink) {
        return currentVersion(modelId, modelType, sink) == SUPPLIED;
    }

    private CurrentModel currentVersion(
            String modelId,
            Class<?> modelType,
            DefaultModelRepository.CurrentModelSink sink) {
        return currentVersion(modelId, modelType, sink, true);
    }

    private CurrentModel currentVersion(String modelId, Class<?> modelType,
                                        DefaultModelRepository.CurrentModelSink sink, boolean refreshStale) {
        if (!healthy || unsupported || closed.get()) {
            return null;
        }
        Entry entry = entries.get(modelId);
        if (entry == null) {
            return null;
        }
        if (cache.publishing(modelId)) {
            return null;
        }
        if (entry.stale) {
            if (!refreshStale) {
                return null;
            }
            if (entry.latestUpdate
                > materializedCursor) {
                return null;
            }
            if (entry.pendingLocalCommits.get() > 0) {
                /*
                 * The accepted local revision will seed this entry when its commit completes. A refresh deliberately
                 * skips entries with a pending local commit, so waiting for that refresh here would make a handler
                 * processing the same message batch wait on its own commit. Bypass the cache until the authoritative
                 * local result has been published; the repository's message-batch view can still supply staged values.
                 */
                return null;
            }
            staleModelIds.add(modelId);
            scheduleRefresh();
            CompletableFuture<Void> refresh =
                    entry.refresh;
            if (refresh != null) {
                if (entry.latestUpdate > materializedCursor) {
                    return null;
                }
                try {
                    refresh.join();
                } catch (CompletionException ignored) {
                    return null;
                }
            }
            if (entry.stale) {
                return null;
            }
        }
        synchronized (entry) {
            if (entry.stale || entry.retired) {
                return null;
            }
            long observedCursor = cursor;
            Entity<?> cached = cache.get(modelId, entry.cacheStamp);
            if (cached == null) {
                return null;
            }
            if (!modelType.equals(cached.type())) {
                return null;
            }
            if (cached.isEmpty() && EntityMetadata.validate(modelType).hasAliases()) {
                // A newly assigned alias updates its owner, not this absent lookup ID. Revalidate that lookup.
                return null;
            }
            long modelStateIndex =
                    cached instanceof ModelRoot<?> model
                            ? model.stateIndex() : -1L;
            if (modelStateIndex > entry.validThrough) {
                /*
                 * Cache replacement and tracker publication are deliberately separate operations.
                 * Refuse the tiny intervening window instead of assigning an older proof to a newer value.
                 */
                return null;
            }
            /*
             * A healthy tracker has examined every model update through its global cursor. If none of those updates
             * invalidated this entry, the cached value is valid through that cursor even when this particular model
             * last changed much earlier. Returning only the model's own last state index makes otherwise homogeneous
             * commit batches carry thousands of needlessly old read boundaries and forces the runtime to recheck
             * already observed history.
             */
            entry.validThrough = Math.max(
                    entry.validThrough, observedCursor);
            if (sink != null) {
                sink.accept(
                        cached,
                        entry.validThrough,
                        modelStateIndex);
                return SUPPLIED;
            }
            return new CurrentModel(
                    cached,
                    entry.validThrough,
                    modelStateIndex,
                    observedCursor);
        }
    }

    /**
     * Starts boundary observation without waiting for its websocket round trip.
     */
    void prepare() {
        start();
    }

    CompletableFuture<Boolean> readiness() {
        if (start()) {
            return CompletableFuture.completedFuture(true);
        }
        CompletableFuture<Boolean> current = bootstrap;
        return current == null
                ? CompletableFuture.completedFuture(false)
                : current;
    }

    /**
     * Publishes a freshly loaded current value and its inclusive runtime read boundary.
     */
    void loaded(String modelId, Class<?> modelType, long readStateIndex) {
        loaded(modelId, modelType, readStateIndex, cache.stamp(modelId));
    }

    void loaded(String modelId, Class<?> modelType, long readStateIndex, ModelCache.Stamp stamp) {
        publish(modelId, modelType, readStateIndex, true, null, stamp, false);
    }

    private Entry publish(
            String modelId,
            Class<?> modelType,
            long readStateIndex,
            boolean requireGlobalBoundary) {
        return publish(modelId, modelType, readStateIndex, requireGlobalBoundary, null, cache.stamp(modelId), false);
    }

    private Entry publish(
            String modelId,
            Class<?> modelType,
            long readStateIndex,
            boolean requireGlobalBoundary,
            Entry expectedEntry) {
        return publish(modelId, modelType, readStateIndex, requireGlobalBoundary, expectedEntry,
                       cache.stamp(modelId), false);
    }

    private Entry publish(String modelId, Class<?> modelType, long readStateIndex, boolean requireGlobalBoundary,
                          Entry expectedEntry, ModelCache.Stamp stamp, boolean localCommit) {
        if (closed.get() || unsupported || !cache.isCurrent(stamp)) {
            return null;
        }
        if (!started.get()) {
            start();
        }
        if (!started.get()) {
            /*
             * Loading can complete on a websocket result callback. Blocking that callback on another request routed
             * to the same session deadlocks response delivery. Finish publication after the asynchronous bootstrap;
             * until then current() deliberately bypasses this cache entry.
             */
            CompletableFuture<Boolean> readiness =
                    bootstrap;
            if (readiness != null) {
                readiness.thenAccept(ready -> {
                    if (ready) {
                        publish(
                                modelId,
                                modelType,
                                readStateIndex,
                                requireGlobalBoundary, expectedEntry, stamp, localCommit);
                    }
                });
            }
            return null;
        }
        boolean created = false;
        Entry entry;
        CompletableFuture<Void> activePage = null;
        synchronized (publicationMonitor) {
            entry = expectedEntry == null ? entries.get(modelId) : expectedEntry;
            CompletableFuture<Void> page = processingPage;
            if (page != null && !page.isDone()
                && !(localCommit && entry != null && !entry.retired
                     && entry.pendingLocalCommits.get() > 0
                     && readStateIndex >= entry.latestUpdate && readStateIndex >= entry.latestLocalCommit)) {
                // New entries may have missed an earlier target in this page. An existing local-commit
                // placeholder also has complete coverage: beginLocalCommit pins its admission floor to the
                // active page boundary. Visited newer updates remain fenced below, and unvisited updates
                // still reach that same entry before the page publishes its cursor.
                if (!localCommit || entry != null) {
                    return null;
                }
                activePage = page;
            }
            if (entry == null && activePage == null) {
                Entry candidate = new Entry();
                // Preserve this admission floor through refreshes while document materialization lags.
                candidate.latestUpdate = cursor;
                candidate.relationshipChange = candidate.latestUpdate;
                Entry existing = entries.putIfAbsent(modelId, candidate);
                entry = existing == null ? candidate : existing;
                created = existing == null;
            }
        }
        if (activePage != null) {
            /*
             * The result of a commit can arrive while the tracker applies the page that carries that same commit.
             * A commit that began before tracking had started holds no in-flight marker, so a Model it created has
             * no entry yet. Dropping the accepted revision would leave that Model untracked until something loads it
             * again, and every replay that reads it meanwhile goes to the event store. Publish once the page has
             * completed instead: the entry is then created like any other late admission and is fenced only when the
             * tracker cursor has moved past the accepted revision.
             */
            activePage.thenRun(() -> publish(
                    modelId, modelType, readStateIndex, requireGlobalBoundary, expectedEntry, stamp, localCommit));
            return null;
        }
        CompletableFuture<Void> completedRefresh = null;
        boolean refreshNeeded = false;
        synchronized (entry) {
            if (entry.retired || closed.get() || !cache.isCurrent(stamp)) {
                return null;
            }
            entry.cacheStamp = stamp;
            entry.modelType = modelType;
            entry.loaded = true;
            entry.validThrough =
                    Math.max(
                            entry.validThrough,
                            readStateIndex);
            if (localCommit) {
                entry.latestLocalCommit = Math.max(entry.latestLocalCommit, readStateIndex);
            }
            entry.stale =
                    entry.latestUpdate > readStateIndex
                    || entry.latestLocalCommit > readStateIndex
                    || (requireGlobalBoundary
                        || created)
                       && started.get()
                       && readStateIndex
                          < cursor;
            if (entry.stale
                && entry.pendingLocalCommits.get() == 0) {
                staleModelIds.add(modelId);
                refreshNeeded = true;
            } else if (!entry.stale) {
                staleModelIds.remove(modelId);
            } else {
                refreshNeeded = staleModelIds.contains(modelId);
            }
            if (!entry.stale
                && entry.refresh != null) {
                completedRefresh = entry.refresh;
                entry.refresh = null;
            } else if (entry.stale) {
                ensureRefreshWaiter(entry);
            }
        }
        if (completedRefresh != null) {
            completedRefresh.complete(null);
        }
        if (refreshNeeded) {
            scheduleRefresh();
        }
        return entry;
    }

    /**
     * Records an authoritative local commit before its update is eventually observed through the tracker.
     */
    void committed(
            String modelId,
            Class<?> modelType,
            long stateIndex) {
        committed(modelId, modelType, stateIndex, false);
    }

    /**
     * Records an authoritative local commit. {@code relationshipsRetained} states that the commit neither created nor
     * deleted the Model nor changed its parent relationships, so relationships observed before it remain valid.
     */
    void committed(
            String modelId,
            Class<?> modelType,
            long stateIndex,
            boolean relationshipsRetained) {
        Entry committed = entries.get(modelId);
        if (committed != null) {
            synchronized (committed) {
                if (!relationshipsRetained) {
                    committed.relationshipChanged(stateIndex);
                } else if (committed.relationshipChange == stateIndex) {
                    // The tracker observed this update before its local classification arrived.
                    committed.relationshipChange = committed.previousRelationshipChange;
                } else if (stateIndex > committed.relationshipChange) {
                    committed.retainedRelationshipCommit = stateIndex;
                }
            }
        }
        /*
         * An entry that participated in the commit already recorded every relevant tracked update. A newer global
         * cursor may therefore consist entirely of unrelated model commits and must not force an event-store suffix
         * load after this authoritative local commit. A newly created entry keeps the global-boundary fence because
         * it may have missed an update for this model before it was registered.
         */
        ModelCache.Stamp stamp = cache.stamp(modelId);
        if (stamp == null || stamp.boundary < stateIndex) {
            return;
        }
        if (!closed.get() && !unsupported) {
            Entry current = entries.get(modelId);
            if (current != null) {
                synchronized (current) {
                    if (current.loaded && !current.stale && !current.retired && cache.isCurrent(stamp)) {
                        current.cacheStamp = stamp;
                        current.modelType = modelType;
                        current.validThrough = Math.max(
                                current.validThrough, stateIndex);
                        current.latestLocalCommit = Math.max(
                                current.latestLocalCommit, stateIndex);
                        return;
                    }
                }
            }
        }
        publish(
                modelId, modelType,
                stateIndex, false, null, stamp, true);
    }

    /**
     * Prevents a tracker update for an in-flight local commit from starting a redundant suffix refresh before the
     * accepted result can seed the same cache entry.
     */
    Runnable beginLocalCommit(
            Collection<String> modelIds) {
        List<String> targets =
                modelIds.size() == 1
                        ? List.of(modelIds.iterator().next())
                        : modelIds.stream()
                                .distinct()
                                .toList();
        start();
        /*
         * A tracker page is applied with healthy=false so readers cannot observe half a page. Local commits still
         * need to register during that short catch-up window; otherwise their own durable update can be mistaken for
         * a remote update and trigger a redundant event-store refresh after the commit succeeds.
         */
        boolean tracking =
                started.get()
                && !unsupported
                && !closed.get();
        if (!tracking || targets.isEmpty()) {
            return NO_OP;
        }
        if (targets.size() == 1) {
            String modelId = targets.getFirst();
            LocalCommit commit = beginLocalCommit(modelId);
            AtomicBoolean completed = new AtomicBoolean();
            return () -> {
                if (completed.compareAndSet(false, true)
                    && completeLocalCommit(commit)) {
                    scheduleRefresh();
                }
            };
        }
        List<LocalCommit> commits =
                new ArrayList<>(targets.size());
        targets.forEach(modelId ->
                commits.add(beginLocalCommit(modelId)));
        AtomicBoolean completed =
                new AtomicBoolean();
        return () -> {
            if (!completed.compareAndSet(
                    false, true)) {
                return;
            }
            boolean refreshNeeded = false;
            for (LocalCommit commit : commits) {
                refreshNeeded |= completeLocalCommit(commit);
            }
            if (refreshNeeded) {
                scheduleRefresh();
            }
        };
    }

    private LocalCommit beginLocalCommit(
            String modelId) {
        /*
         * Register the target before its request reaches the runtime. This lets the tracker remember
         * updates for a model that is being created and therefore has no cache entry yet. Without the
         * placeholder, a concurrent tracker page can advance the global cursor past the local commit;
         * the accepted revision is then needlessly treated as stale even when every intervening update
         * was unrelated.
         */
        Entry entry = entries.get(modelId);
        if (entry == null) {
            synchronized (publicationMonitor) {
                entry = entries.computeIfAbsent(modelId, ignored -> {
                    Entry candidate = new Entry();
                    CompletableFuture<Void> page = processingPage;
                    candidate.latestUpdate = page != null && !page.isDone()
                            ? Math.max(cursor, processingBoundary) : cursor;
                    candidate.relationshipChange = candidate.latestUpdate;
                    return candidate;
                });
            }
        }
        entry.pendingLocalCommits.incrementAndGet();
        return new LocalCommit(modelId, entry);
    }

    private boolean completeLocalCommit(
            LocalCommit commit) {
        String modelId = commit.modelId();
        Entry entry = commit.entry();
        int pending = entry.pendingLocalCommits.decrementAndGet();
        if (entries.get(modelId) != entry) {
            return false;
        }
        if (!entry.loaded
            && pending == 0
            && cache.get(modelId) == null) {
            discardEntry(modelId, entry);
            return false;
        }
        if (!entry.stale) {
            return false;
        }
        staleModelIds.add(modelId);
        return true;
    }

    /**
     * Retains the ancestor relationships observed for a tracked Model. The value is dropped with its cache entry.
     */
    void rememberAncestry(String modelId, Object ancestry) {
        Entry entry = entries.get(modelId);
        if (entry != null && !entry.retired) {
            entry.ancestry = ancestry;
        }
    }

    /** Returns the ancestor relationships last retained for a tracked Model, or {@code null}. */
    Object ancestry(String modelId) {
        Entry entry = entries.get(modelId);
        return entry == null || entry.retired ? null : entry.ancestry;
    }

    /**
     * Whether no examined update can have created or deleted this Model or changed its parent relationships after
     * {@code stateIndex}. Updates beyond the tracking cursor are not covered; callers bound their read by a cursor
     * observed through {@link #currentVersion(String, Class)} before asking.
     */
    boolean relationshipsRetainedSince(String modelId, long stateIndex) {
        Entry entry = entries.get(modelId);
        return entry != null && !entry.retired && entry.relationshipChange <= stateIndex;
    }

    void forget(String modelId) {
        cache.invalidate(modelId);
        discardEntry(modelId, entries.get(modelId));
    }

    void forgetAll() {
        cache.invalidateAll();
        entries.forEach(this::discardEntry);
    }

    /**
     * Returns the state index through which this tracker has examined every Model update, or {@code null} while it
     * cannot vouch for one. Never starts tracking.
     */
    Long observedBoundary() {
        if (!started.get() || !healthy || unsupported || closed.get()) {
            return null;
        }
        long observed = cursor;
        return observed < 0L ? null : observed;
    }

    /**
     * Returns a boundary through which a direct document is known to be materialized. Callers must obtain this before
     * fetching the document and publish the fetched value with the returned boundary.
     */
    Long safeDocumentBoundary() {
        if (!start() || !healthy) {
            return null;
        }
        long processed = cursor;
        long materialized = materializedCursor;
        return materialized >= processed
                ? materialized
                : null;
    }

    private boolean start() {
        if (started.get()) {
            return healthy && !unsupported && !closed.get();
        }
        synchronized (startMonitor) {
            if (started.get()) {
                return healthy && !unsupported
                       && !closed.get();
            }
            if (closed.get() || unsupported) {
                return false;
            }
            // Bootstrap completes outside startMonitor. Check started after observing completion: a successful
            // attempt may have finished since the check above, and must not launch a second cursor owner.
            // Failed attempts leave started false and remain retryable.
            if ((bootstrap == null || bootstrap.isDone()) && !started.get()) {
                CompletableFuture<Boolean> readiness =
                        new CompletableFuture<>();
                bootstrap = readiness;
                Thread.ofVirtual()
                        .name("fluxzero-model-cache-bootstrap")
                        .start(() ->
                                       bootstrap(
                                               readiness));
            }
            return false;
        }
    }

    private void bootstrap(
            CompletableFuture<Boolean> readiness) {
        try {
            /*
             * One zero-wait request per namespace establishes a cursor that cannot skip a commit whose direct
             * document materialization is still pending. Run it outside any websocket callback: JDK websocket
             * callbacks are ordered per session, so joining a nested request from such a callback can prevent its
             * own response from being delivered.
             */
            CompletableFuture<TrackModelUpdatesResult> request =
                    eventStoreClient.trackModelUpdates(
                            new TrackModelUpdates(
                                    -1L, 1, 0L));
            pendingBootstrap = request;
            TrackModelUpdatesResult position =
                    request.join();
            pendingBootstrap = null;
            validatePosition(position);
            if (closed.get()) {
                readiness.complete(false);
                return;
            }
            /*
             * No cache entries predate this tracker, so historical target updates need not be replayed. Start update
             * observation at the durable head while retaining the older materialized head separately; direct
             * documents remain uncacheable until that second head catches up.
             */
            cursor = position.getCurrentStateIndex();
            materializedCursor =
                    position.getMaterializedStateIndex();
            healthy = true;
            started.set(true);
            trackerThread = Thread.ofVirtual()
                    .name("fluxzero-model-cache-tracker")
                    .start(this::track);
            readiness.complete(true);
        } catch (Throwable failure) {
            pendingBootstrap = null;
            Throwable cause = unwrap(failure);
            healthy = false;
            if (cause
                instanceof UnsupportedOperationException) {
                unsupported = true;
                // Stop tracking proofs and release readers, but retain values for ordinary validated loads.
                entries.forEach(this::discardEntry);
                log.debug(
                        "Model update tracking is not supported by this event store");
            } else if (!closed.get()) {
                log.warn(
                        "Could not establish the model cache tracking boundary; current loads will bypass the cache",
                        cause);
            }
            readiness.complete(false);
        }
    }

    private void track() {
        long backoffMillis = 25L;
        while (!closed.get() && !unsupported) {
            try {
                CompletableFuture<TrackModelUpdatesResult> request;
                synchronized (trackMonitor) {
                    if (closed.get()) {
                        return;
                    }
                    request = eventStoreClient.trackModelUpdates(
                            new TrackModelUpdates(
                                    cursor,
                                    TRACK_BATCH_SIZE,
                                    TRACK_WAIT_MILLIS));
                    pendingTrack = request;
                }
                TrackModelUpdatesResult result =
                        request.join();
                pendingTrack = null;
                CompletableFuture<Void> catchUp;
                synchronized (publicationMonitor) {
                    processingBoundary = result.getLastStateIndex();
                    catchUp = processingPage;
                    if (healthy || catchUp == null || catchUp.isDone()) {
                        catchUp = new CompletableFuture<>();
                        processingPage = catchUp;
                    }
                }
                boolean globallyInvalidating =
                        result.getUpdates().stream()
                                .anyMatch(update ->
                                        update.getKind()
                                        == ModelUpdateKind.HARD_DELETE);
                if (globallyInvalidating) {
                    /*
                     * Erasure updates deliberately clear every cache entry because their target IDs may no longer be
                     * retained. Keep document loads fenced until both that clear and the page cursors are visible.
                     */
                    healthy = false;
                }
                process(result);
                /*
                 * The previous cursor remains a valid proof boundary while this page is applied. Entries affected by
                 * the page are fenced before the cursor advances, while unrelated entries remain usable at that
                 * previous boundary. A commit started there still carries the older cursor and is checked by the
                 * runtime against every intervening model update. Only an actual tracking failure makes the cache
                 * globally unhealthy.
                 */
                // A successful page proves the processed prefix, including recovery after a failed poll. Only
                // restore health after validation, invalidation and both cursor publications have completed.
                healthy = !closed.get() && !unsupported;
                catchUp.complete(null);
                backoffMillis = 25L;
            } catch (Throwable failure) {
                pendingTrack = null;
                Throwable cause = unwrap(failure);
                healthy = false;
                CompletableFuture<Void> catchUp =
                        processingPage;
                if (catchUp != null) {
                    catchUp.complete(null);
                }
                if (cause
                    instanceof UnsupportedOperationException) {
                    unsupported = true;
                    entries.forEach(this::discardEntry);
                    log.debug(
                            "Model update tracking is not supported by this event store");
                    return;
                }
                if (!closed.get()) {
                    log.warn(
                            "Model cache tracking failed; current loads will validate against the model store while tracking recovers",
                            cause);
                    LockSupport.parkNanos(
                            java.util.concurrent.TimeUnit.MILLISECONDS
                                    .toNanos(
                                            backoffMillis));
                    backoffMillis =
                            Math.min(
                                    5_000L,
                                    backoffMillis * 2L);
                }
            }
        }
    }

    private void process(TrackModelUpdatesResult result) {
        Objects.requireNonNull(result, "Model update result");
        validatePosition(result);
        List<ModelUpdate> updates =
                Objects.requireNonNull(
                        result.getUpdates(),
                        "Model updates");
        long previous = cursor;
        long previousMaterializedCursor =
                materializedCursor;
        boolean refreshNeeded = false;
        for (ModelUpdate update : updates) {
            if (update.getStateIndex() <= previous) {
                throw new IllegalStateException(
                        "Model updates are not strictly ordered after cursor "
                        + previous);
            }
            if (update.getKind()
                == ModelUpdateKind.HARD_DELETE) {
                forgetAll();
                cache.clear();
            } else {
                for (ModelCommitTargetResult target :
                        update.getTargets()) {
                    refreshNeeded |= markUpdated(
                            target,
                            update.getStateIndex());
                }
            }
            previous = update.getStateIndex();
        }
        if (result.getLastStateIndex() != previous) {
            throw new IllegalStateException(
                    "Model update response cursor "
                    + result.getLastStateIndex()
                    + " does not match its last update "
                    + previous);
        }
        cursor = previous;
        materializedCursor =
                result.getMaterializedStateIndex();
        if (refreshNeeded
            || materializedCursor
               > previousMaterializedCursor
               && !staleModelIds.isEmpty()) {
            scheduleRefresh();
        }
        if (cursor > materializedCursor) {
            updates.forEach(this::releaseReaders);
        }
    }

    /**
     * Lets readers that already wait for a refresh continue without the cache, as later readers do: the refresh cannot
     * include this update before its document is stored, which the tracker may only learn from its next long poll.
     */
    private void releaseReaders(ModelUpdate update) {
        for (ModelCommitTargetResult target : update.getTargets()) {
            Entry entry = entries.get(target.getModelId());
            if (entry == null) {
                continue;
            }
            CompletableFuture<Void> current;
            synchronized (entry) {
                current = entry.refresh;
                if (current == null || entry.latestUpdate <= materializedCursor) {
                    continue;
                }
                // Readers that come once the document is stored can wait for its refresh again.
                entry.refresh = null;
                ensureRefreshWaiter(entry);
            }
            current.complete(null);
        }
    }

    private boolean markUpdated(
            ModelCommitTargetResult target,
            long stateIndex) {
        String modelId =
                target.getModelId();
        Entry entry =
                entries.get(
                        modelId);
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            if (stateIndex != entry.retainedRelationshipCommit) {
                entry.relationshipChanged(stateIndex);
            }
        }
        if (!target.isHistoryComplete()
            && entry.modelType != null
            && EntityMetadata.validate(
                            entry.modelType)
                    .rootConfiguration().orElseThrow()
                    .eventSourced()) {
            forget(modelId);
            cache.remove(modelId);
            return false;
        }
        if (entry.loaded
            && !entry.stale
            && stateIndex
               <= entry.latestLocalCommit) {
            /*
             * The accepted local revision already contains this tracked update. The tracker is
             * the sole writer of latestUpdate, so advancing it here needs neither the entry
             * monitor nor another pending-local lookup.
             */
            entry.latestUpdate = stateIndex;
            return false;
        }
        boolean stale;
        synchronized (entry) {
            if (entry.retired) {
                return false;
            }
            entry.latestUpdate =
                    Math.max(
                            entry.latestUpdate,
                            stateIndex);
            if (entry.loaded
                && stateIndex
                   > entry.validThrough) {
                entry.stale = true;
                ensureRefreshWaiter(entry);
            }
            stale = entry.stale;
        }
        if (!stale
            || entry.pendingLocalCommits.get() > 0) {
            return false;
        }
        staleModelIds.add(modelId);
        return true;
    }

    private void scheduleRefresh() {
        if (closed.get()) {
            return;
        }
        refreshRequested.set(true);
        if (!refreshScheduled
                    .compareAndSet(
                            false, true)) {
            return;
        }
        refreshExecutor.execute(this::refresh);
    }

    private void refresh() {
        Map<String, Class<?>> targets =
                new LinkedHashMap<>();
        Map<String, Entry> targetEntries = new LinkedHashMap<>();
        Map<String, ModelCache.ReadToken> tokens = new LinkedHashMap<>();
        Throwable refreshFailure = null;
        boolean fullBatch = false;
        try {
            refreshRequested.set(false);
            // A concurrent request must be included in this snapshot or remain pending for the next worker.
            long refreshBoundary = Math.min(cursor, materializedCursor);
            //Collapse one tracker page and very closely following commits into one batched suffix load.
            LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS
                            .toNanos(1L));
            for (String modelId :
                    staleModelIds) {
                Entry entry =
                        entries.get(modelId);
                if (entry == null
                    || !entry.stale) {
                    staleModelIds.remove(modelId);
                    continue;
                }
                if (!cache.containsKey(modelId)) {
                    discardEntry(
                            modelId, entry);
                    continue;
                }
                synchronized (entry) {
                    if (entry.retired) {
                        continue;
                    }
                    if (entry.stale
                        && entry.latestUpdate <= refreshBoundary
                        && entry.pendingLocalCommits.get() == 0
                        && entry.modelType != null) {
                        targets.put(modelId, entry.modelType);
                        targetEntries.put(modelId, entry);
                        tokens.put(modelId, cache.beginRead(modelId));
                        ensureRefreshWaiter(entry);
                        if (targets.size() == REFRESH_BATCH_SIZE) {
                            fullBatch = true;
                            break;
                        }
                    }
                }
            }
            if (!targets.isEmpty()) {
                RefreshedBatch refreshed = refresh(
                        Map.copyOf(targets),
                        refreshBoundary);
                if (refreshed.readStateIndex()
                    > refreshBoundary) {
                    throw new IllegalStateException(
                            "Model cache refresh advanced beyond its safe tracking boundary "
                            + refreshBoundary);
                }
                publishCacheUpdates(refreshed, targetEntries, tokens);
                targets.forEach((modelId, modelType) -> {
                    Entry expected = targetEntries.get(modelId);
                    if (publish(modelId, modelType, refreshed.readStateIndex(), false, expected,
                                tokens.get(modelId).published(), false) == null) {
                        // A successful read can lose its publication race. Readers waiting on this attempt must
                        // still be released to take the ordinary cache-miss path.
                        CompletableFuture<Void> waiter;
                        synchronized (expected) {
                            waiter = expected.refresh;
                            expected.refresh = null;
                        }
                        if (waiter != null) {
                            waiter.complete(null);
                        }
                    }
                });
            }
            if (fullBatch) {
                refreshRequested.set(true);
            }
        } catch (Throwable failure) {
            refreshFailure = unwrap(failure);
            if (!closed.get()) {
                log.warn(
                        "Failed to refresh stale model cache entries; they remain unavailable to the cache fast path",
                        refreshFailure);
                LockSupport.parkNanos(
                        java.util.concurrent.TimeUnit.MILLISECONDS
                                .toNanos(100L));
            }
        } finally {
            tokens.values().forEach(ModelCache.ReadToken::close);
            if (refreshFailure != null) {
                Throwable failure =
                        refreshFailure;
                targetEntries.forEach(
                        (modelId, entry) -> {
                            CompletableFuture<Void> refresh = entry.refresh;
                            if (entries.get(modelId) == entry && refresh != null) {
                                refresh.completeExceptionally(failure);
                            }
                        });
            }
            refreshScheduled.set(false);
            if (!closed.get()
                && refreshRequested.get()) {
                scheduleRefresh();
            }
        }
    }

    private void publishCacheUpdates(RefreshedBatch refreshed, Map<String, Entry> targetEntries,
                                     Map<String, ModelCache.ReadToken> tokens) {
        // Replaying an event can also have read other Models than those of this batch.
        List<Map.Entry<String, Entity<?>>> updates = refreshed.cacheUpdates().entrySet().stream()
                .filter(update -> targetEntries.containsKey(update.getKey())).toList();
        cache.updateAll(updates, Map.Entry::getKey, (update, current) -> {
            if (targetEntries.get(update.getKey()).retired || closed.get()) {
                return current;
            }
            long currentState = current instanceof ModelRoot<?> model ? model.stateIndex() : -1L;
            Entity<?> candidate = update.getValue();
            if (candidate == null) {
                return currentState > refreshed.readStateIndex() ? current : null;
            }
            long candidateState = candidate instanceof ModelRoot<?> model ? model.stateIndex() : -1L;
            if (candidateState < 0L) {
                return currentState > refreshed.readStateIndex() ? current : candidate;
            }
            return currentState >= candidateState ? current : candidate;
        }, tokens, refreshed.readStateIndex());
    }

    private RefreshedBatch refresh(
            Map<String, Class<?>> targets,
            long refreshBoundary) {
        Fluxzero current = application.get();
        return current == null
                ? refresher.refresh(
                        targets, refreshBoundary)
                : current.apply(ignored ->
                        refresher.refresh(
                                targets,
                                refreshBoundary));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            healthy = false;
            CompletableFuture<TrackModelUpdatesResult>
                    bootstrapRequest =
                    pendingBootstrap;
            if (bootstrapRequest != null) {
                bootstrapRequest.cancel(true);
            }
            synchronized (trackMonitor) {
                CompletableFuture<TrackModelUpdatesResult>
                        request = pendingTrack;
                if (request != null) {
                    request.cancel(true);
                }
            }
            Thread thread = trackerThread;
            if (thread != null) {
                thread.interrupt();
            }
            IllegalStateException closedFailure =
                    new IllegalStateException(
                            "Model cache tracker is closed");
            entries.values().forEach(entry -> {
                CompletableFuture<Void> refresh =
                        entry.refresh;
                if (refresh != null) {
                    refresh.completeExceptionally(
                            closedFailure);
                }
            });
            staleModelIds.clear();
            evictionRegistration.cancel();
            refreshExecutor.shutdownNow();
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable result = failure;
        while ((result instanceof CompletionException
                || result
                   instanceof java.util.concurrent.ExecutionException)
               && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    private static void validatePosition(
            TrackModelUpdatesResult result) {
        Objects.requireNonNull(result, "Model update result");
        if (result.getCurrentStateIndex() < -1L
            || result.getMaterializedStateIndex() < -1L
            || result.getMaterializedStateIndex()
               > result.getCurrentStateIndex()
            || result.getLastStateIndex()
               > result.getCurrentStateIndex()) {
            throw new IllegalStateException(
                    "Invalid model update position: current="
                    + result.getCurrentStateIndex()
                    + ", materialized="
                    + result.getMaterializedStateIndex()
                    + ", last="
                    + result.getLastStateIndex());
        }
    }

    @FunctionalInterface
    interface Refresher {
        RefreshedBatch refresh(
                Map<String, Class<?>> targets,
                long safeStateIndex);
    }

    record RefreshedBatch(long readStateIndex, Map<String, Entity<?>> cacheUpdates) {
    }

    record CurrentModel(
            Entity<?> entity,
            long validThrough,
            long modelStateIndex,
            long observedCursor) {
    }

    private static final CurrentModel SUPPLIED =
            new CurrentModel(null, -1L, -1L, -1L);

    private static final class Entry {
        private ModelCache.Stamp cacheStamp;
        private volatile Class<?> modelType;
        private volatile boolean loaded;
        // Eviction listeners retire without taking this entry's monitor. The flag also avoids another map
        // lookup on the cache-hit path and prevents late refreshes from republishing a discarded proof.
        private volatile boolean retired;
        private volatile boolean stale;
        private volatile long validThrough = -1L;
        private volatile long latestUpdate = -1L;
        private volatile long latestLocalCommit = -1L;
        // Latest examined update that may have created or deleted this Model or changed its parent relationships.
        private volatile long relationshipChange = -1L;
        private long previousRelationshipChange = -1L;
        // Local commit known to retain the relationships; its tracked update must not advance relationshipChange.
        private long retainedRelationshipCommit = -1L;
        private volatile Object ancestry;

        private void relationshipChanged(long stateIndex) {
            if (stateIndex > relationshipChange) {
                previousRelationshipChange = relationshipChange;
                relationshipChange = stateIndex;
            }
        }
        private volatile CompletableFuture<Void> refresh;
        private final AtomicInteger pendingLocalCommits =
                new AtomicInteger();
    }

    private record LocalCommit(
            String modelId,
            Entry entry) {
    }

}
