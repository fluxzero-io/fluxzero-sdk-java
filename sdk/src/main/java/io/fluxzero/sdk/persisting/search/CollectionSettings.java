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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final Map<String, RetentionSource> configuredRetentions = new ConcurrentHashMap<>();

    /** Completes once a collection has its storage type and the writes that waited for that have been sent. */
    private final Map<String, CompletableFuture<Void>> preparations = new ConcurrentHashMap<>();

    /**
     * A collection to which documents of the given type are written.
     *
     * @param type the type of the documents, or {@code null} if it is not known
     */
    record Target(String collection, Class<?> type) {
    }

    /** Performs a write after the declared settings of its collections have been applied. */
    CompletableFuture<Void> write(Set<Target> targets, Supplier<CompletableFuture<Void>> write) {
        return write(targets, Set.of(), write);
    }

    /**
     * Performs a write that also removes documents.
     *
     * @param sources the collections from which documents are removed, see {@link #follow}
     */
    CompletableFuture<Void> write(Set<Target> targets, Collection<String> sources,
                                  Supplier<CompletableFuture<Void>> write) {
        return afterPreparing(targets, this::getUnsentRetentionTime, sources, () -> {
            targets.forEach(this::sendDeclaredRetention);
            return write.get();
        });
    }

    /** Performs an operation that does not apply declared settings, after earlier writes to the same collections. */
    CompletableFuture<Void> follow(Collection<String> collections, Supplier<CompletableFuture<Void>> operation) {
        return afterPreparing(Set.of(), this::getUnsentRetentionTime, collections, operation);
    }

    /** Sets a retention time that the declared one never replaces, also if this fails. */
    CompletableFuture<Void> setRetentionTime(Target target, SetCollectionRetention request) {
        markExplicit(target.collection());
        Long retention = request.getRetentionTimeInSeconds();
        Supplier<CompletableFuture<Void>> operation = () -> store.getSearchClient().setCollectionRetention(request);
        return retention == null ? follow(Set.of(target.collection()), operation)
                : afterPreparing(Set.of(target), ignored -> retention, Set.of(), operation);
    }

    /**
     * Creates an audit trail for the application. Writes that follow are sent after it, like for a declared one.
     *
     * @param retentionTime a retention time that the declared one never replaces, or {@code null} to use that one
     */
    CompletableFuture<Void> createAuditTrail(Target target, Duration retentionTime) {
        String collection = target.collection();
        var request = new CreateAuditTrail(collection, retentionTime == null ? getUnsentRetentionTime(target)
                : (Long) retentionTime.getSeconds(), Guarantee.STORED);
        if (retentionTime != null) {
            markExplicit(collection);
        }
        synchronized (preparations) {
            CompletableFuture<Void> result = preparations
                    .getOrDefault(collection, CompletableFuture.completedFuture(null))
                    .handle((ignored, error) -> null)
                    .thenCompose(ignored -> store.getSearchClient().createAuditTrail(request));
            preparations.put(collection, result);
            return result.copy(); // later writes do not depend on what the application does with its future
        }
    }

    /** Applies the declared settings again on the next write, since a deleted collection has lost its settings. */
    void reset(String collection) {
        preparations.computeIfPresent(collection, (name, preparation) -> preparation.isDone() ? null : preparation);
        configuredRetentions.remove(collection, RetentionSource.DECLARED);
    }

    private void markExplicit(String collection) {
        synchronized (configuredRetentions) {
            configuredRetentions.put(collection, RetentionSource.EXPLICIT);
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
    private CompletableFuture<Void> afterPreparing(Set<Target> targets, Function<Target, Long> retentionInSeconds,
                                                   Collection<String> others,
                                                   Supplier<CompletableFuture<Void>> operation) {
        if (targets.stream().allMatch(target -> isReady(preparations.get(target.collection())))
            && others.stream().noneMatch(collection -> isPending(preparations.get(collection)))) {
            return operation.get();
        }
        synchronized (preparations) {
            Map<String, CompletableFuture<Void>> current = new HashMap<>();
            List<CompletableFuture<?>> required = new ArrayList<>();
            others.forEach(collection -> {
                CompletableFuture<Void> preparation = preparations.get(collection);
                if (isPending(preparation)) {
                    current.put(collection, preparation);
                    required.add(preparation.handle((ignored, error) -> null));
                }
            });
            targets.forEach(target -> {
                CompletableFuture<Void> preparation = prepare(target, retentionInSeconds);
                current.put(target.collection(), preparation);
                required.add(preparation);
            });
            CompletableFuture<Void> ready = CompletableFuture.allOf(required.toArray(CompletableFuture<?>[]::new));
            if (!isReady(ready)) {
                Supplier<CompletableFuture<Void>> inContext = ThreadLocalContext.capture().wrap(operation);
                CompletableFuture<CompletableFuture<Void>> sent = ready.thenApply(ignored -> inContext.get());
                CompletableFuture<Void> handled = sent.handle((ignored, error) -> null);
                current.forEach((collection, preparation) -> preparations.put(
                        collection, preparation.thenCombine(handled, (first, second) -> null)));
                return sent.thenCompose(Function.identity());
            }
        }
        return operation.get();
    }

    private static boolean isPending(CompletableFuture<Void> preparation) {
        return preparation != null && !preparation.isDone();
    }

    private static boolean isReady(CompletableFuture<Void> preparation) {
        return preparation != null && preparation.state() == Future.State.SUCCESS;
    }

    private CompletableFuture<Void> prepare(Target target, Function<Target, Long> retentionInSeconds) {
        String collection = target.collection();
        CompletableFuture<Void> result = preparations.get(collection);
        if (result == null || result.isCompletedExceptionally()) {
            result = isInternal(collection) || ApplicationProperties.collectionStorage(propertySource, collection)
                                               == SearchCollectionType.regular
                    ? CompletableFuture.completedFuture(null)
                    : createAuditTrailIfAbsent(target, retentionInSeconds.apply(target));
            preparations.put(collection, result);
        }
        return result;
    }

    private CompletableFuture<Void> createAuditTrailIfAbsent(Target target, Long retentionInSeconds) {
        String collection = target.collection();
        var mutableType = Stream.concat(Stream.ofNullable(target.type()), store.getModelTypes().stream())
                .filter(type -> isStateful(type) || EntityMetadata.of(type).rootConfiguration().isPresent()
                                                    && isStoredIn(collection, type)).findFirst();
        if (mutableType.isPresent()) {
            log.error("Collection {} is configured as an audit trail, but remains a regular collection, because its "
                      + "documents of {} have to be updated.", collection, mutableType.get());
            return CompletableFuture.completedFuture(null);
        }
        // The retention time also determines the size of the partitions, so it is not left to a later request.
        var request = new CreateAuditTrail(collection, retentionInSeconds, Guarantee.STORED);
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
     * Sends the retention time that is declared for a collection once, when a document is written to it. The write does
     * not wait for the result and never fails because of it: a failure is only logged.
     */
    void sendDeclaredRetention(Target target) {
        String collection = target.collection();
        if (configuredRetentions.containsKey(collection)) {
            return;
        }
        DeclaredRetention retention = getDeclaredRetention(target).orElse(null);
        if (retention == null) {
            return;
        }
        AsyncCompletionScope.takeOwnership(() -> {
            try {
                synchronized (configuredRetentions) { // never sent after an explicit value
                    return configuredRetentions.putIfAbsent(collection, RetentionSource.DECLARED) != null
                            ? CompletableFuture.completedFuture(null)
                            : store.getSearchClient().setCollectionRetention(
                                    createRetentionRequest(target, retention.time()));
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

    private Long getUnsentRetentionTime(Target target) {
        return configuredRetentions.containsKey(target.collection()) ? null
                : getDeclaredRetention(target).map(DeclaredRetention::time).map(Duration::getSeconds).orElse(null);
    }

    /**
     * Returns the property for the collection, or otherwise the annotation on the type if this is its annotated
     * collection. An invalid property is not replaced by the annotation.
     */
    private Optional<DeclaredRetention> getDeclaredRetention(Target target) {
        Optional<DeclaredRetention> property =
                retentionProperties.computeIfAbsent(target.collection(), this::getRetentionProperty);
        return (property.isPresent() || target.type() == null ? property
                : annotatedRetentions.computeIfAbsent(target.type(), this::getAnnotatedRetention)
                        .filter(retention -> retention.collection().equals(target.collection())))
                .filter(DeclaredRetention::valid);
    }

    private Optional<DeclaredRetention> getRetentionProperty(String collection) {
        try {
            return isInternal(collection) ? Optional.empty()
                    : Optional.ofNullable(ApplicationProperties.collectionRetention(propertySource, collection))
                            .map(value -> new DeclaredRetention(
                                    collection, EntityMetadata.parseRetention(value), true));
        } catch (Exception e) {
            log.error("Ignored the invalid retention property of collection {}. Its current retention remains.",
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
                            store.determineCollection(type), EntityMetadata.parseRetention(value), true));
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
                .or(() -> ReflectionUtils.getAnnotationAs(type, Searchable.class, Map.class)
                        .map(attributes -> (String) attributes.get("retention"))).orElse("");
    }

    /**
     * Documents of event-sourced Models may be removed, since their events remain. A collection that is known to hold
     * the state of other Models or Aggregates is rejected. The Runtime always confirms the request, so that a failure
     * is noticed.
     */
    SetCollectionRetention createRetentionRequest(Target target, Duration retentionTime) {
        String collection = target.collection();
        if (retentionTime == null) {
            return new SetCollectionRetention(collection, null, List.of(), Guarantee.STORED);
        }
        Set<String> modelTypes = new TreeSet<>();
        Stream.concat(Stream.ofNullable(target.type()), store.getModelTypes().stream()).forEach(candidate -> {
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
            return collection.equals(store.determineCollection(type));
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

    private enum RetentionSource { DECLARED, EXPLICIT }

    private record DeclaredRetention(String collection, Duration time, boolean valid) {
    }
}
