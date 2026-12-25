/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.search.CreateAuditTrail;
import io.fluxzero.common.api.search.SearchCollectionType;
import io.fluxzero.common.api.search.SetCollectionRetention;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.persisting.eventsourcing.DefaultSnapshotStore;
import io.fluxzero.sdk.tracking.handling.Stateful;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Applies the storage type and retention time that are declared for search collections in properties and annotations,
 * once for each collection of a {@link DefaultDocumentStore}.
 */
@Slf4j
@RequiredArgsConstructor
final class CollectionSettings {

    private final DefaultDocumentStore store;
    private final PropertySource propertySource;

    private final Map<Class<?>, Optional<DeclaredRetention>> annotatedRetentions = new ConcurrentHashMap<>();
    private final Map<String, Optional<DeclaredRetention>> retentionProperties = new ConcurrentHashMap<>();
    private final Map<String, SentRetention> sentRetentions = new ConcurrentHashMap<>();

    /** Completes once a collection has its storage type. Also guards changes to {@link #queues}. */
    private final Map<String, CompletableFuture<Void>> preparations = new ConcurrentHashMap<>();

    /** Completes once all operations on a collection that had to wait have been sent. Absent if there are none. */
    private final Map<String, CompletableFuture<Void>> queues = new ConcurrentHashMap<>();

    /**
     * A collection to which documents are written.
     *
     * @param types the types of the documents in order, as far as they are known
     */
    record Target(String collection, Collection<Class<?>> types) {
        static Target of(Object collection, String name) {
            return new Target(name, ReflectionUtils.ifClass(collection) instanceof Class<?> type
                    ? List.of(type) : List.of());
        }
    }

    /** Performs a write after the declared settings of its collection have been applied. */
    CompletableFuture<Void> write(Target target, Supplier<CompletableFuture<Void>> write) {
        return write(List.of(target), Set.of(), write);
    }

    /**
     * Performs a write that may also remove documents.
     *
     * @param sources the collections from which documents are removed, see {@link #follow}
     */
    CompletableFuture<Void> write(Collection<Target> targets, Collection<String> sources,
                                  Supplier<CompletableFuture<Void>> write) {
        return afterPreparing(targets, sources, () -> {
            targets.forEach(this::sendDeclaredRetention);
            return write.get();
        });
    }

    /** Performs an operation that does not apply declared settings, after earlier writes to the same collections. */
    CompletableFuture<Void> follow(Collection<String> collections, Supplier<CompletableFuture<Void>> operation) {
        return afterPreparing(List.of(), collections, operation);
    }

    /** Sets a retention time that the declared one never replaces, also if this fails. */
    CompletableFuture<Void> setRetentionTime(Target target, Duration retentionTime) {
        SetCollectionRetention request = createRetentionRequest(target, retentionTime);
        setExplicitRetention(target.collection(), retentionTime);
        Supplier<CompletableFuture<Void>> operation = () -> store.getSearchClient().setCollectionRetention(request);
        return retentionTime == null ? follow(List.of(target.collection()), operation)
                : afterPreparing(List.of(target), Set.of(), operation);
    }

    /**
     * Creates an audit trail for the application. Writes that follow are sent after it, like for a declared one.
     *
     * @param retentionTime a retention time that the declared one never replaces, or {@code null} to use the one that
     *                      this instance has already set, or otherwise the declared one
     * @param guarantee     the guarantee of the application. {@code STORED} is used instead if a property declares the
     *                      collection as an audit trail, or if that property is invalid
     */
    CompletableFuture<Void> createAuditTrail(Target target, Duration retentionTime, Guarantee guarantee) {
        String collection = target.collection();
        if (retentionTime != null) {
            setExplicitRetention(collection, retentionTime);
        }
        CreateAuditTrail request = createAuditTrailRequest(
                target, isDeclaredRegular(collection) ? guarantee : Guarantee.STORED);
        synchronized (preparations) {
            return prepare(collection, () -> store.getSearchClient().createAuditTrail(request))
                    .copy(); // later writes do not depend on what the application does with its future
        }
    }

    /**
     * Deletes a collection. The next write sends the declared retention time again. It only creates a declared audit
     * trail again once the deletion has completed.
     */
    CompletableFuture<Void> deleteCollection(String collection, Supplier<CompletableFuture<Void>> deletion) {
        return follow(List.of(collection), () -> {
            CompletableFuture<Void> result = AsyncCompletionScope.takeOwnership(deletion);
            sentRetentions.computeIfPresent(collection, (name, sent) -> sent.explicit() ? sent : null);
            return result;
        }).thenRun(() -> preparations.computeIfPresent(
                collection, (name, preparation) -> preparation.isDone() ? null : preparation));
    }

    private void setExplicitRetention(String collection, Duration retentionTime) {
        synchronized (sentRetentions) {
            sentRetentions.put(collection, new SentRetention(retentionTime, true));
        }
    }

    /**
     * Performs an operation right away, unless one of its collections first has to become an audit trail. It then
     * follows without blocking the caller, which may be a thread that is needed to receive the results of the Runtime.
     * Operations on the same collection are sent in the order in which they arrived.
     *
     * @param targets collections to which documents are written. The operation fails if one of them could not become an
     *                audit trail, because it would otherwise become a regular collection. The next write tries a
     *                declared audit trail again
     * @param others  other collections of which only earlier operations have to be sent first
     */
    private CompletableFuture<Void> afterPreparing(Collection<Target> targets, Collection<String> others,
                                                   Supplier<CompletableFuture<Void>> operation) {
        if (queues.isEmpty() && targets.stream().allMatch(t -> isReady(preparations.get(t.collection())))) {
            return operation.get();
        }
        synchronized (preparations) {
            Set<String> collections = new HashSet<>(others);
            List<CompletableFuture<Void>> required = new ArrayList<>();
            targets.forEach(target -> {
                collections.add(target.collection());
                required.add(prepare(target));
            });
            collections.stream().map(queues::get).filter(Objects::nonNull).forEach(required::add);
            CompletableFuture<Void> ready = CompletableFuture.allOf(required.toArray(CompletableFuture<?>[]::new));
            if (!isReady(ready)) {
                Supplier<CompletableFuture<Void>> inContext = ThreadLocalContext.capture().wrap(
                        () -> AsyncCompletionScope.takeOwnership(operation));
                CompletableFuture<CompletableFuture<Void>> sent = ready.thenApply(ignored -> inContext.get());
                enqueue(collections, sent);
                return sent.thenCompose(Function.identity());
            }
        }
        return operation.get();
    }

    /** Lets later operations on the given collections wait, whether or not this one succeeds. */
    private void enqueue(Set<String> collections, CompletableFuture<?> operation) {
        if (operation.isDone()) {
            return;
        }
        CompletableFuture<Void> handled = operation.handle((ignored, error) -> null);
        collections.forEach(collection -> queues.put(collection, handled));
        handled.thenRun(() -> collections.forEach(collection -> queues.remove(collection, handled)));
    }

    private static boolean isReady(CompletableFuture<Void> preparation) {
        return preparation != null && preparation.state() == Future.State.SUCCESS;
    }

    private CompletableFuture<Void> prepare(Target target) {
        String collection = target.collection();
        CompletableFuture<Void> result = preparations.get(collection);
        if (result == null || result.isCompletedExceptionally()) {
            result = prepare(collection, isRegular(collection) ? () -> CompletableFuture.completedFuture(null)
                    : () -> createAuditTrailIfAbsent(target));
        }
        return result;
    }

    private boolean isRegular(String collection) {
        return isInternal(collection) || ApplicationProperties.collectionStorage(
                propertySource, collection) == SearchCollectionType.regular;
    }

    private boolean isDeclaredRegular(String collection) {
        try {
            return isRegular(collection);
        } catch (Exception e) {
            return false;
        }
    }

    /** Prepares a collection after the operations that wait for it. All later operations on it follow. */
    private CompletableFuture<Void> prepare(String collection, Supplier<CompletableFuture<Void>> preparation) {
        Supplier<CompletableFuture<Void>> inContext = ThreadLocalContext.capture().wrap(
                () -> AsyncCompletionScope.takeOwnership(preparation));
        CompletableFuture<Void> result = queues.getOrDefault(collection, CompletableFuture.completedFuture(null))
                .thenCompose(ignored -> inContext.get());
        preparations.put(collection, result);
        enqueue(Set.of(collection), result);
        return result;
    }

    private CompletableFuture<Void> createAuditTrailIfAbsent(Target target) {
        String collection = target.collection();
        var mutableType = Stream.concat(target.types().stream(), store.getModelTypes().stream())
                .filter(type -> isStateful(type) || EntityMetadata.of(type).rootConfiguration().isPresent()
                                                    && isStoredIn(collection, type)).findFirst();
        if (mutableType.isPresent()) {
            log.error("Collection {} is configured as an audit trail, but remains a regular collection, because its "
                      + "documents of {} have to be updated.", collection, mutableType.get());
            return CompletableFuture.completedFuture(null);
        }
        CreateAuditTrail request = createAuditTrailRequest(target, Guarantee.STORED);
        return store.getSearchClient().getSearchCollectionsAsync().thenCompose(collections -> {
            var existing = collections.stream().filter(c -> c.getName().equals(collection)).findFirst();
            if (existing.isEmpty()) {
                return AsyncCompletionScope.takeOwnership(() -> store.getSearchClient().createAuditTrail(request));
            }
            if (existing.get().getType() == SearchCollectionType.regular) {
                log.warn("Collection {} is configured as an audit trail, but it already is a regular collection and "
                         + "remains so.", collection);
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * Contains the current retention time, because that also determines the size of the partitions. Without it, an
     * existing audit trail would lose its retention.
     */
    private CreateAuditTrail createAuditTrailRequest(Target target, Guarantee guarantee) {
        SentRetention sent = sentRetentions.get(target.collection());
        Duration retentionTime = sent != null ? sent.time()
                : getDeclaredRetention(target).map(DeclaredRetention::time).orElse(null);
        return new CreateAuditTrail(target.collection(), retentionTime == null ? null : retentionTime.getSeconds(),
                                    guarantee);
    }

    /**
     * Sends the retention time that is declared for a collection once, when a document is written to it. The write does
     * not wait for the result and never fails because of it: a failure is only logged.
     */
    void sendDeclaredRetention(Target target) {
        String collection = target.collection();
        if (sentRetentions.containsKey(collection)) {
            return;
        }
        DeclaredRetention retention = getDeclaredRetention(target).orElse(null);
        if (retention == null) {
            return;
        }
        AsyncCompletionScope.takeOwnership(() -> {
            try {
                synchronized (sentRetentions) { // never sent after an explicit value
                    if (sentRetentions.putIfAbsent(collection, new SentRetention(retention.time(), false)) != null) {
                        return CompletableFuture.completedFuture(null);
                    }
                    SetCollectionRetention request = createRetentionRequest(target, retention.time());
                    log.info("Setting the declared retention time of collection {} to {}.", collection,
                             retention.time() == null ? "unlimited" : retention.time());
                    return store.getSearchClient().setCollectionRetention(request);
                }
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }).exceptionally(e -> {
            log.error("Could not set the declared retention time of collection {}. Its current retention remains.",
                      collection, e);
            return null;
        });
    }

    /**
     * Returns the property for the collection, or otherwise the annotation of the first type for which this is the
     * annotated collection. An invalid property is not replaced by an annotation.
     */
    private Optional<DeclaredRetention> getDeclaredRetention(Target target) {
        String collection = target.collection();
        return retentionProperties.computeIfAbsent(collection, this::getRetentionProperty)
                .or(() -> target.types().stream()
                        .flatMap(type -> annotatedRetentions.computeIfAbsent(type, this::getAnnotatedRetention).stream())
                        .filter(retention -> retention.collection().equals(collection)).findFirst())
                .filter(DeclaredRetention::valid);
    }

    private Optional<DeclaredRetention> getRetentionProperty(String collection) {
        try {
            return isInternal(collection) ? Optional.empty()
                    : Optional.ofNullable(ApplicationProperties.collectionRetention(propertySource, collection))
                            .map(value -> new DeclaredRetention(
                                    collection, EntityMetadata.parseRetention(value), true));
        } catch (Exception e) {
            log.error("Ignored the invalid retention property of collection {}. An annotated value is not used either.",
                      collection, e);
            return Optional.of(new DeclaredRetention(collection, null, false));
        }
    }

    private Optional<DeclaredRetention> getAnnotatedRetention(Class<?> type) {
        try {
            String value = propertySource.substituteProperties(getAnnotationValue(type));
            // Removing the document of a stateful handler removes the handler, so an annotation never implies that.
            return value.isBlank() || isStateful(type)
                    ? Optional.empty()
                    : Optional.of(new DeclaredRetention(
                            determineCollection(type), EntityMetadata.parseRetention(value), true));
        } catch (Exception e) {
            log.error("Ignored the invalid retention time of {}. The current retention of its collection remains.",
                      type, e);
            return Optional.empty();
        }
    }

    private static String getAnnotationValue(Class<?> type) {
        return EntityMetadata.of(type).rootConfiguration()
                .filter(configuration -> configuration.kind() == EntityMetadata.RootKind.MODEL)
                .map(EntityMetadata.RootConfiguration::retention)
                .or(() -> getSearchableValue(type, "retention")).orElse("");
    }

    private static Optional<String> getSearchableValue(Class<?> type, String attribute) {
        return ReflectionUtils.getAnnotationAs(type, Searchable.class, Map.class)
                .map(attributes -> (String) attributes.get(attribute));
    }

    /**
     * Resolves placeholders with the properties of the application itself, because documents may be written outside its
     * context. Aggregates do so once their events have been stored.
     */
    private String determineCollection(Class<?> type) {
        return EntityMetadata.of(type).isModel() ? store.determineCollection(type)
                : getSearchableValue(type, "collection").filter(collection -> !collection.isEmpty())
                        .map(propertySource::substituteProperties).orElseGet(type::getSimpleName);
    }

    /**
     * Documents of event-sourced Models may be removed, since their events remain. A collection that is known to hold
     * the state of other Models or Aggregates is rejected. The Runtime always confirms the request, so that a failure
     * is noticed.
     */
    private SetCollectionRetention createRetentionRequest(Target target, Duration retentionTime) {
        String collection = target.collection();
        if (retentionTime == null) {
            return new SetCollectionRetention(collection, null, List.of(), Guarantee.STORED);
        }
        Set<String> modelTypes = new TreeSet<>();
        Stream.concat(target.types().stream(), store.getModelTypes().stream()).forEach(candidate -> {
            EntityMetadata metadata = EntityMetadata.of(candidate);
            var configuration = metadata.rootConfiguration().orElse(null);
            if (configuration == null || !isStoredIn(collection, candidate)) {
                return;
            }
            if (!configuration.eventSourced()) {
                throw new IllegalArgumentException(
                        "Cannot set a retention time for collection %s: its documents hold the state of %s"
                                .formatted(collection, candidate.getName()));
            }
            if (metadata.isModel()) {
                modelTypes.add(store.getModelName(candidate));
            }
        });
        return new SetCollectionRetention(collection, retentionTime.getSeconds(), List.copyOf(modelTypes),
                                          Guarantee.STORED);
    }

    private boolean isStoredIn(String collection, Class<?> type) {
        try {
            return collection.equals(determineCollection(type));
        } catch (Exception e) {
            // The collection cannot be resolved here, for example because a property is missing. The Runtime recognizes
            // and keeps documents of Models by itself, but not those of Aggregates.
            return !EntityMetadata.of(type).isModel();
        }
    }

    private static boolean isStateful(Class<?> type) {
        return ReflectionUtils.getTypeMetadata(type).typeAnnotation(Stateful.class) != null;
    }

    /** An environment variable for a collection named snapshots would otherwise apply to this one too. */
    private static boolean isInternal(String collection) {
        return DefaultSnapshotStore.SNAPSHOT_COLLECTION.equals(collection);
    }

    private record SentRetention(Duration time, boolean explicit) {
    }

    private record DeclaredRetention(String collection, Duration time, boolean valid) {
    }
}
