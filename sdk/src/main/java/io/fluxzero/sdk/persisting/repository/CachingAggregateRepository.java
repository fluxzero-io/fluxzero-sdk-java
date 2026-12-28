/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.Relationship;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.AnnotatedEntityHolder;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.NOTIFICATION;
import static io.fluxzero.sdk.common.serialization.DeserializingMessage.handleBatch;
import static io.fluxzero.sdk.modeling.Entity.getAggregateId;
import static io.fluxzero.sdk.modeling.Entity.getAggregateType;
import static io.fluxzero.sdk.modeling.Entity.hasSequenceNumber;
import static io.fluxzero.sdk.tracking.client.DefaultTracker.start;
import static java.lang.String.format;

/**
 * A wrapper around a delegate {@link AggregateRepository} that ensures cached aggregates stay in sync with the event
 * log.
 * <p>
 * This repository starts an internal {@link io.fluxzero.sdk.tracking.client.TrackingClient} that tails the
 * global event log. It deserializes received events and applies them to any corresponding aggregate in the cache,
 * thereby ensuring that all cached aggregates reflect the latest known state.
 * Each namespaced repository follows the event log in its own namespace. For custom namespaces, tracking starts
 * lazily when the first aggregate is added to that namespace's cache.
 *
 * <p>This design makes it possible to load up-to-date aggregates within event and notification handlers, allowing
 * these types of handlers to rely on the event model as a read model. This enables event-sourced read models without
 * requiring the developer to maintain separate query-oriented state.
 *
 * <p>Specifically, when an event handler loads an aggregate, the repository first ensures that all events up to and
 * including the event being handled have been processed by the tracker and applied to the cache. This prevents race
 * conditions and stale reads.
 *
 * <p>If a cache miss occurs, the aggregate is loaded from the delegate repository and cached for future access.
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Transparent event replay on cached aggregates.</li>
 *   <li>Ensures correct ordering and consistency during event handling via index synchronization.</li>
 *   <li>Relationship metadata is kept up to date using {@link Relationship} updates.</li>
 *   <li>Configurable slow-tracking detection via {@link #slowTrackingThreshold} (default 10 seconds).</li>
 * </ul>
 *
 * <p>This caching repository is enabled by default in all Fluxzero applications to support aggregate access
 * during event processing. If needed, it can be disabled using
 * {@link FluxzeroBuilder#disableAutomaticAggregateCaching()}, in which case aggregate state will not be tracked
 * or kept in sync automatically, and developers are expected to manage consistency manually.
 *
 * @see AggregateRepository
 * @see Entity
 * @see io.fluxzero.sdk.tracking.client.TrackingClient
 */
@Slf4j
public class CachingAggregateRepository extends AbstractNamespaced<AggregateRepository>
        implements AggregateRepository {
    public static Duration slowTrackingThreshold = Duration.ofSeconds(10L);

    private final AggregateRepository delegate;
    private final Client client;
    private final CachingAggregateRepository defaultRepository;
    private final Cache cacheSource;
    private final Cache relationshipsCacheSource;
    private final Cache cache;
    private final Cache relationshipsCacheDelegate;
    private final RelationshipsCache relationshipsCache;
    private final Serializer serializer;

    private final AtomicBoolean started = new AtomicBoolean();
    private volatile long lastEventIndex = -1L;

    public CachingAggregateRepository(AggregateRepository delegate, Client client, Cache cache, Cache relationshipsCache,
                                      Serializer serializer) {
        this(delegate, client, cache, relationshipsCache, serializer, null);
    }

    private CachingAggregateRepository(AggregateRepository delegate, Client client, Cache cache,
                                       Cache relationshipsCache, Serializer serializer,
                                       CachingAggregateRepository rootRepository) {
        this.delegate = delegate;
        this.client = client;
        this.defaultRepository = rootRepository;
        if (delegate instanceof DefaultAggregateRepository defaultRepository) {
            this.cacheSource = defaultRepository.aggregateCacheSource();
            this.relationshipsCacheSource = defaultRepository.relationshipsCacheSource();
            this.cache = defaultRepository.aggregateCache();
            this.relationshipsCacheDelegate = defaultRepository.relationshipsCacheDelegate();
        } else {
            this.cacheSource = cache;
            this.relationshipsCacheSource = relationshipsCache;
            this.cache = cache;
            this.relationshipsCacheDelegate = relationshipsCache;
        }
        this.relationshipsCache = RelationshipsCache.of(relationshipsCacheDelegate);
        this.serializer = serializer;
        if (rootRepository != null) {
            registerLazyTrackerStart(this.cache);
            registerLazyTrackerStart(this.relationshipsCacheDelegate);
        }
    }

    private void registerLazyTrackerStart(Cache candidate) {
        if (candidate instanceof RepositoryCache repositoryCache) {
            repositoryCache.onFirstWrite(this::replayMinIndex, this::startTrackerIfNeeded);
        }
    }

    private long replayMinIndex() {
        return IndexUtils.indexFromTimestamp(Fluxzero.currentTime().minusSeconds(2));
    }

    @Override
    protected AggregateRepository createForNamespace(String namespace) {
        CachingAggregateRepository root = defaultRepository == null ? this : defaultRepository;
        if (Objects.equals(namespace, client.namespace())) {
            return this;
        }
        if (namespace == null || Objects.equals(namespace, root.client.namespace())) {
            return root;
        }
        Client namespacedClient = client.forNamespace(namespace);
        AggregateRepository namespacedDelegate = root.delegate.forNamespace(namespace);
        Cache namespacedCache = namespacedDelegate instanceof DefaultAggregateRepository
                ? root.cacheSource : new RepositoryCache(
                root.cacheSource, "$Aggregate", namespacedClient.namespace());
        Cache namespacedRelationshipsCache = namespacedDelegate instanceof DefaultAggregateRepository
                ? root.relationshipsCacheSource : new RepositoryCache(
                root.relationshipsCacheSource, "$AggregateRelationships", namespacedClient.namespace());
        return new CachingAggregateRepository(namespacedDelegate, namespacedClient, namespacedCache,
                                              namespacedRelationshipsCache, serializer, root);
    }

    @Override
    public <T> Entity<T> load(@NonNull Object aggregateId, Class<T> type) {
        catchUpIfNeeded();
        return delegate.load(aggregateId, type);
    }

    @Override
    public <T> Entity<T> loadFor(@NonNull Object entityId, Class<?> defaultType) {
        catchUpIfNeeded();
        return delegate.loadFor(entityId, defaultType);
    }

    @Override
    public <T> Entity<T> loadEntityFallback(Object entityId, Class<T> entityType) {
        catchUpIfNeeded();
        return delegate.loadEntityFallback(entityId, entityType);
    }

    @Override
    public <T> Entity<T> asEntity(T entityId) {
        return delegate.asEntity(entityId);
    }

    @Override
    public CompletableFuture<Void> repairRelationships(Entity<?> aggregate) {
        return delegate.repairRelationships(aggregate);
    }

    @Override
    public Map<String, Class<?>> getAggregatesFor(Object entityId) {
        catchUpIfNeeded();
        return delegate.getAggregatesFor(entityId);
    }

    @Override
    public CompletableFuture<Void> deleteAggregate(Object aggregateId) {
        return delegate.deleteAggregate(aggregateId);
    }

    protected void handleEvents(List<SerializedMessage> messages) {
        try {
            handleBatch(serializer.deserializeMessages(messages.stream(), EVENT)).forEach(this::handleEvent);
        } finally {
            // This thread handles all events, so it would keep the members of every version of an aggregate.
            AnnotatedEntityHolder.clearLoadingEntityCache();
            AnnotatedEntityHolder.clearLoadingRouteValuesCache();
            messages.stream().reduce((a, b) -> b).map(SerializedMessage::getIndex).ifPresent(index -> {
                lastEventIndex = index;
                synchronized (cache) {
                    cache.notifyAll();
                }
            });
        }
    }

    private void handleEvent(DeserializingMessage m) {
        String id = getAggregateId(m);
        if (id != null && hasSequenceNumber(m)) {
            try {
                if (Objects.equals(client.id(), m.getSerializedObject().getSource())) {
                    cache.<Entity<?>>computeIfPresent(id, (i, a) -> {
                        try {
                            return a.withEventIndex(m.getIndex(), m.getMessageId());
                        } catch (Exception e) {
                            log.info("Failed to update event index {} for aggregate {}"
                                      + " (id {}, last event id {}). Clearing aggregate from cache.",
                                      m.getMessageId(), getAggregateType(m), id, a.lastEventId(), e);
                            relationshipsCache.invalidateLookupsFor(a);
                            return null;
                        }
                    });
                } else {
                    long index = m.getIndex();
                    cache.<Entity<?>>computeIfPresent(
                            id, (i, before) -> {
                                Long lastIndex = before.lastEventIndex();
                                if (lastIndex == null) {
                                    //The cached aggregate was last updated by this client, but we received an event
                                    // from another client. If we applied the event, the version ordering of this
                                    // aggregate would be inconsistent with the global event index order. To prevent
                                    // this, we delete this aggregate from the cache.
                                    relationshipsCache.invalidateLookupsFor(before);
                                    return null;
                                }
                                if (lastIndex < index) {
                                    boolean wasLoading = Entity.isLoading();
                                    Object replayToken = ImmutableRoot.enterReplay(before);
                                    try {
                                        Entity.loading.set(true);
                                        try {
                                            Entity<?> after = before.apply(m);
                                            updateRelationships(before, after);
                                            return after;
                                        } catch (Throwable e) {
                                            log.error("Failed to handle event {} for aggregate {}"
                                                      + " (id {}, last event id {}). Clearing aggregate from cache.",
                                                      m.getMessageId(), getAggregateType(m), id, before.lastEventId(),
                                                      e);
                                            relationshipsCache.invalidateLookupsFor(before);
                                            return null;
                                        }
                                    } finally {
                                        ImmutableRoot.exitReplay(replayToken);
                                        Entity.loading.set(wasLoading);
                                    }
                                }
                                return before;
                            });
                }
            } catch (Throwable e) {
                log.error("Failed to handle event {} for aggregate {} (id {})", m.getMessageId(),
                          getAggregateType(m), id, e);
            }
        }
    }

    protected void updateRelationships(Entity<?> before, Entity<?> after) {
        relationshipsCache.updateLinks(before, after);
    }

    protected void catchUpIfNeeded() {
        if (defaultRepository != null && !started.get()) {
            return;
        }
        startTrackerIfNeeded();
        DeserializingMessage current = DeserializingMessage.getCurrent();
        if (current != null && !Entity.isLoading()) {
            switch (current.getMessageType()) {
                case EVENT, NOTIFICATION -> {
                    Long eventIndex = current.getIndex();
                    if (eventIndex != null && lastEventIndex < eventIndex) {
                        synchronized (cache) {
                            Instant start = Instant.now();
                            while (lastEventIndex < eventIndex) {
                                try {
                                    cache.wait(5_000);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException("Failed to load aggregate for event " + current, e);
                                }
                            }
                            Duration fetchDuration = Duration.between(start, Instant.now());
                            if (fetchDuration.compareTo(slowTrackingThreshold) > 0) {
                                log.warn("It took over {} for the aggregate repo tracking to get in sync. This may "
                                         + "indicate that the repo has trouble keeping up.", fetchDuration);
                            }
                        }
                    }
                }
            }
        }
    }

    protected void startTrackerIfNeeded() {
        startTrackerIfNeeded(replayMinIndex());
    }

    protected void startTrackerIfNeeded(long minIndex) {
        if (started.compareAndSet(false, true)) {
            start(this::handleEvents, NOTIFICATION, ConsumerConfiguration.builder()
                    .ignoreSegment(true)
                    .clientControlledIndex(true)
                    .namespace(client.namespace())
                    .minIndex(lastEventIndex = minIndex)
                    .name(format("%s_%s", client.name(), CachingAggregateRepository.class.getSimpleName()))
                    .build(), client);
            synchronized (cache) {
                cache.notifyAll();
            }
        }
    }

}
