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

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.search.BulkUpdate;
import io.fluxzero.common.api.search.SearchCollection;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Namespaced;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Id;
import jakarta.validation.constraints.NotNull;
import lombok.NonNull;
import lombok.SneakyThrows;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedPropertyValue;
import static io.fluxzero.sdk.Fluxzero.currentIdentityProvider;
import static java.util.Collections.singletonList;

/**
 * Interface for storing, updating, and querying documents in the Fluxzero Runtime.
 * <p>
 * This API allows objects to be indexed into searchable document collections, with support for metadata, timestamps,
 * audit trails, conditional indexing, and deletion. It also supports typed or faceted full-text search queries via
 * {@link Search}.
 * <p>
 * The interface provides various convenience methods for indexing single objects, collections, and for bulk update
 * operations. Indexing behavior can be configured by annotating model classes or customizing indexing strategies
 * manually.
 *
 * <p>Note that collection names are resolved using {@link #determineCollection(Object)} in many of this API's methods.
 *
 * @see Search
 * @see Fluxzero#search(Object)
 */
public interface DocumentStore extends Namespaced<DocumentStore> {


    /**
     * Retrieves existing regular search collections and audit trails.
     *
     * @return the available collections with their storage types, in deterministic order
     */
    default List<SearchCollection> getSearchCollections() {
        throw new UnsupportedOperationException("Retrieving search collections is not supported by this store");
    }

    /**
     * Begins an index operation for the given object. Use the returned {@link IndexOperation} to set additional
     * indexing parameters before committing.
     */
    default IndexOperation prepareIndex(@NonNull Object object) {
        return DefaultIndexOperation.prepare(this, object);
    }

    /**
     * Indexes one or more objects using the default configuration, using {@link Guarantee#DEFAULT}. Timestamps,
     * collection names, and IDs are inferred from annotations or fallback strategies.
     */
    default CompletableFuture<Void> index(@NonNull Object object) {
        if (object.getClass().isArray()) {
            if (!object.getClass().arrayType().isPrimitive()) {
                object = Arrays.asList((Object[]) object);
            }
        }
        if (object instanceof Collection<?> collection) {
            return CompletableFuture.allOf(collection.stream().map(this::index).toArray(CompletableFuture[]::new));
        }
        if (object instanceof Entity<?> entity) {
            if (entity.isEmpty()) {
                Objects.requireNonNull(entity.id(), "Entity ID must not be null");
                Objects.requireNonNull(entity.type(), "Entity Type must not be null");
                return deleteDocument(entity.id(), entity.type());
            }
        }
        return prepareIndex(object).index();
    }

    /**
     * Indexes one or more objects into the specified collection, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> index(@NonNull Object object, Object collection) {
        if (object.getClass().isArray()) {
            if (!object.getClass().arrayType().isPrimitive()) {
                object = Arrays.asList((Object[]) object);
            }
        }
        if (object instanceof Collection<?> col) {
            return CompletableFuture.allOf(
                    col.stream().map(v -> index(v, collection)).toArray(CompletableFuture[]::new));
        }
        if (object instanceof Entity<?> entity) {
            if (entity.isEmpty()) {
                Objects.requireNonNull(entity.id(), "Entity ID must not be null");
                return deleteDocument(entity.id(), collection);
            }
        }
        return prepareIndex(object).collection(collection).index();
    }

    /**
     * Indexes a single object with an explicitly provided ID and collection, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> index(@NonNull Object object, Object id, Object collection) {
        if (object instanceof Entity<?> entity) {
            if (entity.isEmpty()) {
                return deleteDocument(id, collection);
            }
        }
        return prepareIndex(object).collection(collection).id(id).index();
    }

    /**
     * Indexes a single object at a specific timestamp, using {@link Guarantee#DEFAULT}.
     * <p>
     * The same value is used as both start and end time of the document.
     */
    @SneakyThrows
    default CompletableFuture<Void> index(@NonNull Object object, Object id, Object collection, Instant timestamp) {
        return index(object, id, collection, timestamp, timestamp, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a single object with a specific start and end time, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default CompletableFuture<Void> index(@NonNull Object object, Object id, Object collection, Instant begin,
                                          Instant end) {
        return index(object, id, collection, begin, end, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a document with the specified guarantee, metadata, and if-not-exists condition.
     */
    default CompletableFuture<Void> index(@NotNull Object object, Object id, Object collection, Instant begin,
                                          Instant end,
                                          Guarantee guarantee, boolean ifNotExists) {
        return index(object, id, collection, begin, end, Metadata.empty(), guarantee, ifNotExists);
    }

    /**
     * Indexes a document with the specified guarantee, metadata, and if-not-exists condition.
     */
    CompletableFuture<Void> index(@NotNull Object object, Object id, Object collection, Instant begin, Instant end,
                                  Metadata metadata, Guarantee guarantee, boolean ifNotExists);

    /**
     * Indexes a collection of objects into a named collection, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> index(Collection<?> objects, Object collection) {
        return index(objects, collection, v -> getAnnotatedPropertyValue(v, EntityId.class).map(Object::toString)
                .orElseGet(() -> currentIdentityProvider().nextTechnicalId()));
    }

    /**
     * Indexes a collection of objects using a function to extract the object ID, using {@link Guarantee#DEFAULT}.
     */
    default <T> CompletableFuture<Void> index(Collection<? extends T> objects, Object collection,
                                              Function<? super T, ?> idFunction) {
        return index(objects, collection, idFunction, v -> null);
    }

    /**
     * Indexes a collection of objects using property paths for ID and timestamps, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default CompletableFuture<Void> index(Collection<?> objects, Object collection, String idPath,
                                          String timestampPath) {
        return index(objects, collection, idPath, timestampPath, timestampPath, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a collection of objects using property paths for ID, start, and end timestamps, using
     * {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default CompletableFuture<Void> index(Collection<?> objects, Object collection, String idPath,
                                          String beginPath, String endPath) {
        return index(objects, collection, idPath, beginPath, endPath, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a collection of objects using the supplied ID/time accessors and delivery guarantee.
     */
    CompletableFuture<Void> index(Collection<?> objects, Object collection, String idPath,
                                  String beginPath, String endPath, Guarantee guarantee, boolean ifNotExists);

    /**
     * Indexes a collection of objects using property paths for ID, start, and end timestamps, using
     * {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> index(Collection<? extends T> objects, Object collection,
                                              Function<? super T, ?> idFunction,
                                              Function<? super T, Instant> timestampFunction) {
        return index(objects, collection, idFunction, timestampFunction, timestampFunction, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a collection of objects using property paths for ID, start, and end timestamps, using
     * {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> index(Collection<? extends T> objects, Object collection,
                                              Function<? super T, ?> idFunction,
                                              Function<? super T, Instant> beginFunction,
                                              Function<? super T, Instant> endFunction) {
        return index(objects, collection, idFunction, beginFunction, endFunction, Guarantee.DEFAULT, false);
    }

    /**
     * Indexes a collection of objects using the supplied ID/time accessors and delivery guarantee.
     */
    <T> CompletableFuture<Void> index(Collection<? extends T> objects, Object collection,
                                      Function<? super T, ?> idFunction,
                                      Function<? super T, Instant> beginFunction,
                                      Function<? super T, Instant> endFunction, Guarantee guarantee,
                                      boolean ifNotExists);

    /**
     * Indexes a document only if it is not already present in the index, using {@link Guarantee#DEFAULT}. The given
     * object may be a collection of objects.
     */
    default CompletableFuture<Void> indexIfNotExists(Object object, Object collection) {
        return indexIfNotExists(object instanceof Collection<?> ? (Collection<?>) object : singletonList(object),
                                collection);
    }

    /**
     * Indexes a document only if it is not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> indexIfNotExists(Object object, Object id, Object collection) {
        return indexIfNotExists(object, id, collection, null);
    }

    /**
     * Indexes a document only if it is not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default CompletableFuture<Void> indexIfNotExists(Object object, Object id, Object collection, Instant timestamp) {
        return index(object, id, collection, timestamp, timestamp, Guarantee.DEFAULT, true);
    }

    /**
     * Indexes a document only if it is not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default CompletableFuture<Void> indexIfNotExists(Object object, Object id, Object collection, Instant begin,
                                                     Instant end) {
        return index(object, id, collection, begin, end, Guarantee.DEFAULT, true);
    }

    /**
     * Indexes documents only if there are not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection) {
        return indexIfNotExists(objects, collection,
                                v -> getAnnotatedPropertyValue(v, EntityId.class).map(Object::toString)
                                        .orElseGet(() -> currentIdentityProvider().nextTechnicalId()));
    }

    /**
     * Indexes documents only if there are not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection,
                                                         Function<? super T, ?> idFunction) {
        return indexIfNotExists(objects, collection, idFunction, v -> null);
    }

    /**
     * Indexes documents only if there are not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection,
                                                         String idPath, String timestampPath) {
        return index(objects, collection, idPath, timestampPath, timestampPath, Guarantee.DEFAULT, true);
    }

    /**
     * Indexes documents only if there are not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection,
                                                         String idPath, String beginPath, String endPath) {
        return index(objects, collection, idPath, beginPath, endPath, Guarantee.DEFAULT, true);
    }

    /**
     * Indexes documents only if there are not already present in the index, using {@link Guarantee#DEFAULT}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection,
                                                         Function<? super T, ?> idFunction,
                                                         Function<? super T, Instant> timestampFunction) {
        return index(objects, collection, idFunction, timestampFunction, timestampFunction, Guarantee.DEFAULT, true);
    }

    /**
     * Indexes documents only if there are not already present in the index, using given {@link Guarantee}.
     */
    @SneakyThrows
    default <T> CompletableFuture<Void> indexIfNotExists(Collection<? extends T> objects, Object collection,
                                                         Function<? super T, ?> idFunction,
                                                         Function<? super T, Instant> beginFunction,
                                                         Function<? super T, Instant> endFunction) {
        return index(objects, collection, idFunction, beginFunction, endFunction, Guarantee.DEFAULT, true);
    }

    /**
     * Applies a batch of document updates, using {@link Guarantee#STORED}.
     */
    @SneakyThrows
    default CompletableFuture<Void> bulkUpdate(Collection<? extends BulkUpdate> updates) {
        return bulkUpdate(updates, Guarantee.STORED);
    }

    /**
     * Prepares a fluent bulk update builder for the specified collection.
     */
    default BulkUpdateBuilder bulkUpdate(@NonNull Object collection) {
        return new DefaultBulkUpdateBuilder(this, collection);
    }

    /**
     * Applies a batch of document updates, using given {@link Guarantee}.
     */
    CompletableFuture<Void> bulkUpdate(Collection<? extends BulkUpdate> updates, Guarantee guarantee);

    /**
     * Prepares a search query for one or more document collections. {@code  collections} may be a
     * {@link Collection list} of collections. Collection names are resolved using
     * {@link #determineCollection(Object)}.
     */
    default <T> Search<T> search(@NonNull Object collection) {
        List<String> collections = (collection instanceof Collection<?> list ? list.stream() : Stream.of(collection))
                .map(this::determineCollection).toList();
        return search(SearchQuery.builder().collections(collections));
    }

    /**
     * Prepares a typed search for the collection represented by the given document class.
     * <p>
     * For independent Models, unrestricted search requires a public direct document. Adding a relationship selector
     * can instead use a direct reference-only or internal Graph-component document. Neither route replays Models or
     * inherits a handler's historical boundary. See {@link Search} for capabilities and consistency limits.
     */
    default <T> Search<T> search(@NonNull Class<T> collection) {
        return this.<T>search((Object) collection);
    }

    /**
     * Prepares a search query based on the specified {@link SearchQuery.Builder}.
     */
    <T> Search<T> search(SearchQuery.Builder queryBuilder);

    /**
     * Searches complete graph views for an independent model root.
     * <p>
     * A configured materialized graph collection is used by default. If the root has no materialized projection, the
     * current graph is composed live from its public or private current document and explicit parent paths.
     * A root without any current document is rejected; having children alone does not supply that root document.
     * <p>
     * Results contain complete composed documents, not pathless relationships. Graph predicates select roots without
     * pruning their nonmatching children. {@link Graph#get()} returns only the root Model value; navigate children
     * through the Graph. Use raw JSON results when configuring output field selection.
     * <p>
     * Live composition applies root and nested field predicates, ordering and pagination after composition; related
     * selectors can narrow candidate roots first. It reads current documents, not an atomic historical snapshot.
     * Materialized projections may lag commits. Related predicates still select current related documents even when
     * the returned projection is older. These searches do not inherit an event boundary or a transaction readset.
     */
    default <T> Search<Graph<T>> searchGraph(
            @NonNull Class<T> rootModelType) {
        return searchGraph(
                rootModelType, false);
    }

    /**
     * Searches complete graph views for an independent model root.
     *
     * @param rootModelType root model class
     * @param forceAdHoc whether to bypass a configured materialized view and compose the current graph live
     */
    default <T> Search<Graph<T>> searchGraph(
            @NonNull Class<T> rootModelType,
            boolean forceAdHoc) {
        throw new UnsupportedOperationException(
                "Independent-model graph search is not supported by this document store");
    }

    /**
     * Checks whether a document exists for the given identifier and its associated type. The type is used to determine
     * the document collection.
     */
    default boolean hasDocument(Id<?> id) {
        return hasDocument(id, id.getType());
    }

    /**
     * Checks if a document exists in the specified collection.
     */
    boolean hasDocument(Object id, Object collection);

    /**
     * Fetches a document by id using the associated type to determine the collection. The result is deserialized into
     * the stored type.
     */
    default <T> Optional<T> fetchDocument(Id<T> id) {
        return fetchDocument(id, id.getType());
    }

    /**
     * Fetches a document by ID and deserializes it into the stored type.
     */
    <T> Optional<T> fetchDocument(Object id, Object collection);

    /**
     * Fetches a document by ID and deserializes it into the provided type.
     */
    <T> Optional<T> fetchDocument(Object id, Object collection, Class<T> type);

    /**
     * Fetches a collection of documents by their IDs and deserializes them into the stored type.
     */
    <T> Collection<T> fetchDocuments(Collection<?> ids, Object collection);

    /**
     * Fetches a collection of documents by their IDs and deserializes them into the provided type.
     */
    <T> Collection<T> fetchDocuments(Collection<?> ids, Object collection, Class<T> type);

    /**
     * Deletes a document from the collection, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> deleteDocument(Object id, Object collection) {
        return deleteDocument(id, collection, Guarantee.DEFAULT);
    }

    /**
     * Deletes a document from the collection, using given {@link Guarantee}.
     */
    CompletableFuture<Void> deleteDocument(Object id, Object collection, Guarantee guarantee);

    /**
     * Moves a document to the target collection, using {@link Guarantee#DEFAULT}.
     */
    default CompletableFuture<Void> moveDocument(Object id, Object collection, Object targetCollection) {
        return moveDocument(id, collection, targetCollection, Guarantee.DEFAULT);
    }

    /**
     * Moves a document to the target collection, using the given {@link Guarantee}.
     */
    CompletableFuture<Void> moveDocument(Object id, Object collection, Object targetCollection, Guarantee guarantee);

    /**
     * Deletes an entire collection of documents using {@link Guarantee#DEFAULT}.
     */
    CompletableFuture<Void> deleteCollection(Object collection);

    /**
     * Configures Fluxzero to use a search collection as a searchable audit trail with the given retention time and
     * {@link Guarantee#DEFAULT}. This has no effect on an existing regular collection. The property
     * {@code fluxzero.search.storage.<collection>=auditTrail} does the same before the first document is written. For a
     * collection with that property, this method uses {@link Guarantee#STORED} as well. A retention time that is passed
     * here is not replaced by one in a property or annotation, also if the collection remains regular. With
     * {@code null}, the retention time that this instance has already set in code applies, or otherwise the one in a
     * property or annotation. Documents are retained indefinitely if there is none. Writes that follow immediately are
     * sent after this operation has completed with that guarantee, and fail if it fails.
     */
    CompletableFuture<Void> createAuditTrail(Object collection, Duration retentionTime);

    /**
     * Sets how long documents are retained in the given collection, using {@link Guarantee#STORED}. Pass {@code null}
     * to retain documents indefinitely, which is the default.
     * <p>
     * Fluxzero Runtime stores one retention time per collection and namespace, and keeps enforcing it while the
     * application is offline. The last value set wins, so applications sharing a collection should configure the same
     * value. Deleting the collection also removes the setting. For an audit trail, this replaces the retention time
     * passed to {@link #createAuditTrail}: its partitions are removed by start timestamp, including documents without
     * an end timestamp.
     * <p>
     * Other documents are removed some time after their end timestamp is older than the retention time. Documents
     * without an end timestamp are kept. Reducing the retention time permanently deletes older documents; increasing it
     * later does not restore them. For an event-sourced {@link io.fluxzero.sdk.modeling.Model} this only removes
     * documents used for search: the Model itself can still be loaded from its events, and its document returns when
     * the Model changes or is reindexed. A document that has already expired is then removed again, unless retention is
     * disabled or extended first. See {@link io.fluxzero.sdk.modeling.SearchSettings#retention()} for the conditions.
     * Without its document, the Model is missing from search results, including composed Graphs returned by a search.
     * {@link io.fluxzero.sdk.Fluxzero#loadCurrentModelState(String, Class)} reads the document itself, so it fails too.
     * <p>
     * Documents of other Models hold their state. A retention time is rejected for the collection of such a Model if
     * this application knows it. In any case, the Runtime only removes documents of event-sourced Models for which the
     * retention time was set. To be sure that these are recognized, pass their type instead of the collection name. An
     * {@link io.fluxzero.sdk.modeling.Aggregate} that is not event-sourced is only recognized, and rejected, if its
     * type is passed. The documents of {@link io.fluxzero.sdk.tracking.handling.Stateful} handlers are removed like any
     * other, including those of active handlers. {@code null} is always accepted.
     * <p>
     * Call this method when the application starts to override {@link Searchable#retention()} and the property
     * {@code fluxzero.search.retention.<collection>}. The returned future fails
     * if the connected Runtime does not support collection retention, which requires Fluxzero Runtime 2.21.0 or later. A
     * value that could not be set is not replaced by the annotated one, so call this method again in that case.
     *
     * @param collection    the collection name, or a type whose collection should be configured
     * @param retentionTime the time to retain documents (at least one second), or {@code null} to disable retention
     * @throws IllegalArgumentException if the retention time is too short or is rejected for this collection
     */
    default CompletableFuture<Void> setRetentionTime(Object collection, Duration retentionTime) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                getClass().getSimpleName() + " does not support collection retention"));
    }

    /**
     * Resolves a given collection specifier to a collection name, using {@link ClientUtils#determineSearchCollection}.
     */
    default String determineCollection(@NonNull Object c) {
        return ClientUtils.determineSearchCollection(c);
    }

    /**
     * Retrieves the serializer used for document operations within the document store.
     */
    DocumentSerializer getSerializer();

}
