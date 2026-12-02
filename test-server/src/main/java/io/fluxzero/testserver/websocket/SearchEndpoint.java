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

package io.fluxzero.testserver.websocket;

import io.fluxzero.common.api.BooleanResult;
import io.fluxzero.common.api.search.*;
import io.fluxzero.sdk.persisting.search.SearchHit;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static io.fluxzero.common.api.search.BulkUpdate.Type.delete;
import static io.fluxzero.common.api.search.BulkUpdate.Type.index;
import static io.fluxzero.common.api.search.BulkUpdate.Type.indexIfNotExists;
import static java.lang.String.format;
import static java.util.Collections.emptyList;
import static java.util.Optional.ofNullable;
import static java.util.function.UnaryOperator.identity;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;

@Slf4j
@AllArgsConstructor
public class SearchEndpoint extends WebsocketEndpoint {

    private final SearchClient store;

    public SearchEndpoint(SearchClient store, CommandIdempotencyStore commandIdempotencyStore) {
        super(commandIdempotencyStore);
        this.store = store;
    }


    @Handle
    Object handle(CollectionSearchRequest request) {
        if (request.getRequestId() != request.getSearch().getRequestId())
            throw new IllegalArgumentException("Collection search request identity mismatch");
        return switch (request.getSearch()) {
            case SearchDocuments r -> handle(r);
            case SearchModelDocuments r -> handle(r);
            case SearchModelGraphDocuments r -> handle(r);
            case GetDocumentStats r -> handle(r);
            case GetFacetStats r -> handle(r);
            case GetSearchHistogram r -> handle(r);
            default -> throw new IllegalArgumentException("Unsupported collection search request");
        };
    }

    @Handle
    CompletableFuture<Void> handle(CollectionSearchCommand request) {
        if (request.getRequestId() != request.getSearch().getRequestId())
            throw new IllegalArgumentException("Collection search command identity mismatch");
        return switch (request.getSearch()) {
            case DeleteDocuments r -> handle(r);
            case MoveDocuments r -> handle(r);
            default -> throw new IllegalArgumentException("Unsupported collection search command");
        };
    }

    @Handle
    GetSearchCollectionsResult handle(GetSearchCollections request) {
        return new GetSearchCollectionsResult(request.getRequestId(), store.getSearchCollections());
    }

    @Handle
    CompletableFuture<Void> handle(IndexDocuments request) {
        return store.index(request.getDocuments(), request.getGuarantee(), request.isIfNotExists());
    }

    @Handle
    CompletableFuture<Void> handle(RewriteModelGraphDocument request) {
        return store.rewriteModelGraphDocument(request.getDocument(), request.getExpectedManifest(),
                                              request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(io.fluxzero.common.api.search.RewriteModelSourceDocument request) {
        return store.rewriteModelSourceDocument(request);
    }

    @Handle
    CompletableFuture<Void> handle(BulkUpdateDocuments request) {
        Map<BulkUpdate.Type, List<DocumentUpdate>> updatesByType =
                request.getUpdates().stream().filter(Objects::nonNull)
                        .collect(toMap(a -> format("%s_%s", a.getCollection(), a.getId()), identity(), (a, b) -> b))
                        .values().stream()
                        .collect(groupingBy(DocumentUpdate::getType));
        Collection<CompletableFuture<Void>> results = new ArrayList<>();
        ofNullable(updatesByType.get(index)).ifPresent(updates -> {
            var documents = updates.stream().map(DocumentUpdate::getObject).toList();
            results.add(store.index(documents, request.getGuarantee(), false));
        });
        ofNullable(updatesByType.get(indexIfNotExists)).ifPresent(updates -> {
            var documents = updates.stream().map(DocumentUpdate::getObject).toList();
            results.add(store.index(documents, request.getGuarantee(), true));
        });
        updatesByType.getOrDefault(delete, emptyList())
                .forEach(delete -> store.delete(delete.getId(), delete.getCollection(), request.getGuarantee()));
        return CompletableFuture.allOf(results.toArray(CompletableFuture[]::new));
    }

    /**
     * Executes a document search and returns a response correlated to the request; logs search failures and
     * returns an empty result on failure.
     */
    @Handle
    public SearchDocumentsResult handle(SearchDocuments request) {
        try {
            Stream<SearchHit<SerializedDocument>> result = store.search(request.toBuilder().pathFilters(List.of()).build(), -1);
            return SearchDocumentsResult.from(request, result.map(SearchHit::getValue));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new SearchDocumentsResult(request.getRequestId(), emptyList());
        }
    }

    /**
     * Executes a Model-document search and returns a correlated response; logs search failures and returns an
     * empty result on failure.
     */
    @Handle
    public SearchDocumentsResult handle(
            SearchModelDocuments request) {
        try {
            return SearchDocumentsResult.from(request.getSearch(), store.searchModels(
                            new SearchModelDocuments(request.getSearch().toBuilder().pathFilters(List.of()).build(),
                                                     request.getRelations()), -1).map(SearchHit::getValue))
                    .withRequestId(request.getRequestId());
        } catch (Exception e) {
            log.error(
                    "Failed to handle {}",
                    request, e);
            return new SearchDocumentsResult(
                    request.getRequestId(),
                    emptyList());
        }
    }

    /**
     * Executes a Model-Graph document search and returns a correlated response; logs search failures and returns
     * an empty result on failure.
     */
    @Handle
    public SearchDocumentsResult handle(
            SearchModelGraphDocuments request) {
        try {
            return SearchDocumentsResult.from(request.getSearch(), store.searchModelGraph(
                            new SearchModelGraphDocuments(request.getSearch().toBuilder().pathFilters(List.of()).build(),
                                    request.getRelations(), request.getComposition(), request.getPathOverrides()),
                            -1).map(SearchHit::getValue)).withRequestId(request.getRequestId());
        } catch (Exception e) {
            log.error(
                    "Failed to handle {}",
                    request, e);
            return new SearchDocumentsResult(
                    request.getRequestId(),
                    emptyList());
        }
    }

    @Handle
    BooleanResult handle(HasDocument request) {
        return new BooleanResult(request.getRequestId(), store.documentExists(request));
    }

    /**
     * Computes the requested search histogram; logs failures and returns an empty histogram retaining the query's
     * time boundaries on failure.
     */
    @Handle
    public GetSearchHistogramResult handle(GetSearchHistogram request) {
        try {
            return new GetSearchHistogramResult(request.getRequestId(), store.fetchHistogram(request));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new GetSearchHistogramResult(request.getRequestId(),
                                                new SearchHistogram(request.getQuery().getSince(),
                                                                    request.getQuery().getBefore(),
                                                                    emptyList()));
        }
    }

    @Handle
    GetDocumentStatsResult handle(GetDocumentStats request) {
        try {
            return new GetDocumentStatsResult(request.getRequestId(),
                                              store.fetchStatistics(request.getQuery(), request.getFields(),
                                                                    request.getGroupBy()));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new GetDocumentStatsResult(request.getRequestId(), emptyList());
        }
    }

    @Handle
    GetDocumentResult handle(GetDocument request) {
        try {
            if (request.isIncludeModelHead()) {
                return store.fetchModelDocument(request);
            }
            return new GetDocumentResult(request.getRequestId(), store.fetch(request).orElse(null));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new GetDocumentResult(request.getRequestId(), null);
        }
    }

    @Handle
    GetDocumentsResult handle(GetDocuments request) {
        try {
            return new GetDocumentsResult(request.getRequestId(), store.fetch(request));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new GetDocumentsResult(request.getRequestId(), emptyList());
        }
    }

    @Handle
    GetModelMigrationResult handle(GetModelMigration request) {
        return store.getModelMigration(request);
    }

    @Handle
    GetModelMigrationsResult handle(GetModelMigrations request) {
        return store.getModelMigrations(request);
    }

    @Handle
    CompletableFuture<Void> handle(AdoptModelMigration request) {
        return store.adoptModelMigration(request);
    }

    @Handle
    CompletableFuture<Void> handle(DeleteDocuments request) {
        return store.delete(request.getQuery(), request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(MoveDocuments request) {
        return store.move(request.getQuery(), request.getTargetCollection(), request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(DeleteDocumentById request) {
        return store.delete(request.getId(), request.getCollection(), request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(MoveDocumentById request) {
        return store.move(request.getId(), request.getCollection(), request.getTargetCollection(), request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(DeleteCollection request) {
        return store.deleteCollection(request.getCollection(), request.getGuarantee());
    }

    @Handle
    CompletableFuture<Void> handle(CreateAuditTrail request) {
        return store.createAuditTrail(request);
    }

    @Handle
    GetFacetStatsResult handle(GetFacetStats request) {
        try {
            return new GetFacetStatsResult(request.getRequestId(), store.fetchFacetStats(request.getQuery()));
        } catch (Exception e) {
            log.error("Failed to handle {}", request, e);
            return new GetFacetStatsResult(request.getRequestId(), emptyList());
        }
    }
}
