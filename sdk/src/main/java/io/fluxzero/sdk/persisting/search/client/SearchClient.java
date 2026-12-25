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

package io.fluxzero.sdk.persisting.search.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.search.AdoptModelMigration;
import io.fluxzero.common.api.search.CreateAuditTrail;
import io.fluxzero.common.api.search.DocumentStats;
import io.fluxzero.common.api.search.DocumentUpdate;
import io.fluxzero.common.api.search.FacetStats;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocumentResult;
import io.fluxzero.common.api.search.GetDocuments;
import io.fluxzero.common.api.search.GetModelMigration;
import io.fluxzero.common.api.search.GetModelMigrationResult;
import io.fluxzero.common.api.search.GetModelMigrations;
import io.fluxzero.common.api.search.GetModelMigrationsResult;
import io.fluxzero.common.api.search.GetSearchHistogram;
import io.fluxzero.common.api.search.HasDocument;
import io.fluxzero.common.api.search.SearchCollection;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchHistogram;
import io.fluxzero.common.api.search.SearchModelDocuments;
import io.fluxzero.common.api.search.SearchModelGraphDocuments;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.SetCollectionRetention;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.SearchHit;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Low-level interface for interacting with a search and indexing service in Fluxzero.
 * <p>
 * The {@code SearchClient} operates exclusively on serialized forms of documents (see {@link SerializedDocument}) and
 * search-related requests. It is the primary interface used by internal components like
 * {@link io.fluxzero.sdk.persisting.search.DocumentStore} to execute actual search operations against a backing
 * implementation (e.g., Fluxzero Runtime or an in-memory search engine for testing).
 *
 * @see SerializedDocument
 * @see io.fluxzero.sdk.persisting.search.DocumentStore
 * @see DocumentSerializer
 */
public interface SearchClient extends AutoCloseable {


    /**
     * Retrieves existing regular search collections and audit trails.
     * <p>
     * Implementations predating this operation may throw {@link UnsupportedOperationException}.
     *
     * @return the available collections with their storage types, in deterministic order
     */
    default List<SearchCollection> getSearchCollections() {
        throw new UnsupportedOperationException("Retrieving search collections is not supported by this client");
    }

    /**
     * Asynchronously retrieves existing regular search collections and audit trails. The default implementation adapts
     * {@link #getSearchCollections()} to a future. Remote clients can override this method to use a native asynchronous
     * transport.
     */
    default CompletableFuture<List<SearchCollection>> getSearchCollectionsAsync() {
        return SearchClientAsyncSupport.supplyAsync(this::getSearchCollections);
    }

    /**
     * Indexes a list of serialized documents into the search engine.
     *
     * @param documents   the documents to index
     * @param guarantee   delivery guarantee (see {@link Guarantee})
     * @param ifNotExists if {@code true}, only index documents that do not already exist
     * @return a future that completes according to the selected delivery guarantee
     */
    CompletableFuture<Void> index(List<SerializedDocument> documents, Guarantee guarantee, boolean ifNotExists);

    /**
     * Conditionally replaces one materialized model-graph document while its manifest still matches the handled
     * version. Implementations without durable model-graph projections may retain the unsupported default.
     */
    default CompletableFuture<Void> rewriteModelGraphDocument(
            SerializedDocument document,
            String expectedManifest,
            Guarantee guarantee) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "Materialized model graph document migration is not supported by this client"));
    }

    /** Atomically rewrites a verified internal source at the same Model head and document proof. */
    default CompletableFuture<Void> rewriteModelSourceDocument(
            io.fluxzero.common.api.search.RewriteModelSourceDocument request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "Conditional Model source migration is not supported by this client"));
    }

    /**
     * Executes a streaming search query using the given criteria and fetch size.
     *
     * @param searchDocuments the search parameters and query
     * @param fetchSize       the number of results to fetch per page
     * @return a stream of search hits matching the query
     */
    Stream<SearchHit<SerializedDocument>> search(SearchDocuments searchDocuments, int fetchSize);

    /**
     * Executes a bounded current-state search across independent model relationships.
     */
    default Stream<SearchHit<SerializedDocument>> searchModels(
            SearchModelDocuments searchDocuments,
            int fetchSize) {
        throw new UnsupportedOperationException(
                "Independent-model graph search is not supported by this client");
    }

    /**
     * Executes a current-state model search and composes each matching root's explicitly placed child graph.
     */
    default Stream<SearchHit<SerializedDocument>> searchModelGraph(
            SearchModelGraphDocuments searchDocuments,
            int fetchSize) {
        throw new UnsupportedOperationException(
                "Independent-model graph composition is not supported by this client");
    }

    /**
     * Asynchronously executes a search query using the given criteria and fetch size and materializes the matching hits.
     * <p>
     * The default implementation adapts {@link #search(SearchDocuments, int)} to a future. Remote clients can override
     * this method to use a native asynchronous transport.
     *
     * @param searchDocuments the search parameters and query
     * @param fetchSize       the number of results to fetch per page
     * @return a future with search hits matching the query
     */
    default CompletableFuture<List<SearchHit<SerializedDocument>>> searchAsync(SearchDocuments searchDocuments,
                                                                               int fetchSize) {
        return SearchClientAsyncSupport.supplyAsync(() -> search(searchDocuments, fetchSize).toList());
    }

    /**
     * Asynchronously executes a bounded current-state search across independent model relationships.
     */
    default CompletableFuture<List<SearchHit<SerializedDocument>>> searchModelsAsync(
            SearchModelDocuments searchDocuments,
            int fetchSize) {
        return SearchClientAsyncSupport.supplyAsync(
                () -> searchModels(
                        searchDocuments, fetchSize).toList());
    }

    /**
     * Asynchronously searches and composes current independent-model graphs.
     */
    default CompletableFuture<List<SearchHit<SerializedDocument>>> searchModelGraphAsync(
            SearchModelGraphDocuments searchDocuments,
            int fetchSize) {
        return SearchClientAsyncSupport.supplyAsync(
                () -> searchModelGraph(
                        searchDocuments, fetchSize).toList());
    }

    /**
     * Checks whether a document with the given criteria exists.
     *
     * @param request an object describing the document (e.g., id and collection)
     * @return {@code true} if the document exists, {@code false} otherwise
     */
    boolean documentExists(HasDocument request);

    /**
     * Fetches a single serialized document matching the given request.
     *
     * @param request an object describing the document to retrieve
     * @return an optional containing the document, if found
     */
    Optional<SerializedDocument> fetch(GetDocument request);

    /**
     * Fetches a direct Model document together with the durable head written by the same
     * materialization transaction.
     */
    default GetDocumentResult fetchModelDocument(GetDocument request) {
        throw new UnsupportedOperationException(
                "Versioned Model document loading is not supported by this search client");
    }

    /** Retrieves the production and staged direct documents used to verify one Model migration. */
    default GetModelMigrationResult getModelMigration(
            GetModelMigration request) {
        throw new UnsupportedOperationException(
                "Model migration inspection is not supported by this search client");
    }

    /** Retrieves a bounded batch of staged direct Model migrations. */
    default GetModelMigrationsResult getModelMigrations(
            GetModelMigrations request) {
        throw new UnsupportedOperationException(
                "Model migration enumeration is not supported by this search client");
    }

    /**
     * Atomically adopts a previously inspected and application-verified staged Model document while retaining the
     * accepted normalized source until an ordinary Model write ends legacy-write coexistence.
     */
    default CompletableFuture<Void> adoptModelMigration(
            AdoptModelMigration request) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "Model migration adoption is not supported by this search client"));
    }

    /**
     * Fetches a collection of serialized documents that match the given request.
     *
     * @param request an object describing the documents to retrieve
     * @return a collection of retrieved documents matching
     */
    Collection<SerializedDocument> fetch(GetDocuments request);

    /**
     * Deletes documents matching a given query.
     *
     * @param query     the search query specifying which documents to delete
     * @param guarantee delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    default CompletableFuture<Void> delete(SearchQuery query, Guarantee guarantee) {
        return delete(query, guarantee, 0);
    }

    /**
     * Deletes documents matching a given query using the requested batch size.
     * <p>
     * A value of {@code 0} uses the runtime default, a positive value requests that batch size, and a negative value
     * requests a single unbounded statement.
     *
     * @param query     the search query specifying which documents to delete
     * @param guarantee delivery guarantee
     * @param batchSize requested delete batch size
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> delete(SearchQuery query, Guarantee guarantee, int batchSize);

    /**
     * Moves documents matching a given query to the given target collection.
     *
     * @param query            the search query specifying which documents to move
     * @param targetCollection the name of the collection to move documents to
     * @param guarantee        delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> move(SearchQuery query, String targetCollection, Guarantee guarantee);

    /**
     * Deletes a document by its unique id and collection name.
     *
     * @param documentId the document id
     * @param collection the collection to delete from
     * @param guarantee  delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> delete(String documentId, String collection, Guarantee guarantee);

    /**
     * Moves a document to another collection.
     *
     * @param documentId       the document id
     * @param collection       the collection to move from
     * @param targetCollection the collection to move to
     * @param guarantee        delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> move(String documentId, String collection, String targetCollection, Guarantee guarantee);

    /**
     * Configures Fluxzero to use a search collection as a searchable audit trail.
     *
     * @param request a request object specifying the collection to use as an audit trail and retention configuration
     * @return a future that completes according to the selected delivery guarantee
     */
    CompletableFuture<Void> createAuditTrail(CreateAuditTrail request);

    /**
     * Sets how long documents are retained in a search collection.
     *
     * @param request a request object specifying the collection and its retention time
     * @return a future that completes according to the selected delivery guarantee
     */
    default CompletableFuture<Void> setCollectionRetention(SetCollectionRetention request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                getClass().getSimpleName() + " does not support collection retention"));
    }

    /**
     * Deletes an entire document collection and all its contents.
     *
     * @param collection the name of the collection to delete
     * @return a future that completes when the selected delivery guarantee is reached
     */
    default CompletableFuture<Void> deleteCollection(String collection) {
        return deleteCollection(collection, Guarantee.DEFAULT);
    }

    /**
     * Deletes an entire document collection and all its contents.
     *
     * @param collection the name of the collection to delete
     * @param guarantee  delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> deleteCollection(String collection, Guarantee guarantee);

    /**
     * Retrieves search statistics (counts, averages, etc.) over matching documents.
     *
     * @param query   the query to filter documents
     * @param fields  the fields to compute statistics for
     * @param groupBy field names used to group statistics
     * @return a list of {@link DocumentStats}
     */
    List<DocumentStats> fetchStatistics(SearchQuery query, List<String> fields, List<String> groupBy);

    /**
     * Asynchronously retrieves search statistics over matching documents.
     * <p>
     * The default implementation adapts {@link #fetchStatistics(SearchQuery, List, List)} to a future. Remote clients
     * can override this method to use a native asynchronous transport.
     *
     * @param query   the query to filter documents
     * @param fields  the fields to compute statistics for
     * @param groupBy field names used to group statistics
     * @return a future with search statistics
     */
    default CompletableFuture<List<DocumentStats>> fetchStatisticsAsync(SearchQuery query, List<String> fields,
                                                                        List<String> groupBy) {
        return SearchClientAsyncSupport.supplyAsync(() -> fetchStatistics(query, fields, groupBy));
    }

    /**
     * Fetches a histogram (bucketed time-series view) for documents matching the query.
     *
     * @param request the histogram query parameters
     * @return a {@link SearchHistogram} representing the result
     */
    SearchHistogram fetchHistogram(GetSearchHistogram request);

    /**
     * Asynchronously fetches a histogram for documents matching the query.
     * <p>
     * The default implementation adapts {@link #fetchHistogram(GetSearchHistogram)} to a future. Remote clients can
     * override this method to use a native asynchronous transport.
     *
     * @param request the histogram query parameters
     * @return a future with the histogram for matching documents
     */
    default CompletableFuture<SearchHistogram> fetchHistogramAsync(GetSearchHistogram request) {
        return SearchClientAsyncSupport.supplyAsync(() -> fetchHistogram(request));
    }

    /**
     * Retrieves facet statistics (i.e., value counts) for a given query.
     *
     * @param query the query to match documents against
     * @return a list of facet statistics
     */
    List<FacetStats> fetchFacetStats(SearchQuery query);

    /**
     * Asynchronously retrieves facet statistics for a given query.
     * <p>
     * The default implementation adapts {@link #fetchFacetStats(SearchQuery)} to a future. Remote clients can override
     * this method to use a native asynchronous transport.
     *
     * @param query the query to match documents against
     * @return a future with facet statistics
     */
    default CompletableFuture<List<FacetStats>> fetchFacetStatsAsync(SearchQuery query) {
        return SearchClientAsyncSupport.supplyAsync(() -> fetchFacetStats(query));
    }

    /**
     * Performs a batch update on a set of documents.
     *
     * @param updates   the update operations to perform
     * @param guarantee delivery guarantee
     * @return a future that completes when the selected delivery guarantee is reached
     */
    CompletableFuture<Void> bulkUpdate(Collection<DocumentUpdate> updates, Guarantee guarantee);

    /**
     * Closes any underlying resources.
     */
    @Override
    void close();
}
