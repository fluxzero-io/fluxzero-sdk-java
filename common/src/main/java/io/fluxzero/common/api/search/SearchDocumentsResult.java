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
 */

package io.fluxzero.common.api.search;

import io.fluxzero.common.api.AbstractRequestResult;
import lombok.Value;
import lombok.With;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * The result of a {@link io.fluxzero.common.api.search.SearchDocuments} request.
 * <p>
 * This result contains the list of {@link SerializedDocument} matches that satisfied the search query.
 *
 * @see io.fluxzero.common.api.search.SearchDocuments
 * @see SerializedDocument
 */
@Value
public class SearchDocumentsResult extends AbstractRequestResult {

    /**
     * The unique identifier of the originating search request.
     */
    @With
    long requestId;

    /**
     * The list of documents that matched the search query.
     */
    List<SerializedDocument> matches;

    /** Continuation position captured before response field projection; null for an empty page. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    DocumentReference lastHit;

    /** Creates a result without a continuation position, such as an empty result or a legacy response. */
    public SearchDocumentsResult(long requestId, List<SerializedDocument> matches) {
        this(requestId, matches, null);
    }

    @java.beans.ConstructorProperties({"requestId", "matches", "lastHit"})
    public SearchDocumentsResult(long requestId, List<SerializedDocument> matches, DocumentReference lastHit) {
        this.requestId = requestId;
        this.matches = matches;
        this.lastHit = lastHit;
    }

    /** Projects a result page and captures its last position from the original, unprojected hit. */
    public static SearchDocumentsResult from(SearchDocuments search, java.util.stream.Stream<SerializedDocument> documents) {
        var last = new java.util.concurrent.atomic.AtomicReference<SerializedDocument>();
        var result = documents.sequential().peek(last::set);
        if (!search.getPathFilters().isEmpty()) {
            var filter = search.computePathFilter();
            result = result.map(d -> search.isCollectionValueSorting()
                    ? SearchValue.project(d, search.getSorting(), filter)
                    : new SerializedDocument(d.deserializeDocument().filterPaths(filter)).toBuilder().indexes(d.getIndexes()).build());
        }
        var matches = result.toList();
        return new SearchDocumentsResult(search.getRequestId(), matches,
                DocumentReference.from(last.get(), search.getSorting(), search.isCollectionValueSorting()));
    }

    /**
     * The timestamp (epoch millis) indicating when this result was created.
     */
    long timestamp = System.currentTimeMillis();

    /**
     * Converts this result into a serializable metrics object that logs match count and timing,
     * instead of full search result payloads.
     */
    @Override
    public Metric toMetric() {
        return new Metric(matches.size(), matches.stream().mapToLong(SerializedDocument::bytes).sum(), timestamp);
    }

    /**
     * Returns the number of matched documents.
     */
    public int size() {
        return matches.size();
    }

    /**
     * Returns the last document in the result list, or {@code null} if no matches were found.
     * <p>
     * For pagination, use {@link #getLastHit()} so excluded sort fields remain available.
     */
    public SerializedDocument lastMatch() {
        return matches.isEmpty() ? null : matches.getLast();
    }

    /**
     * Lightweight metric representation used for logging search result metadata.
     */
    @Value
    public static class Metric {
        /**
         * The number of documents that matched the search query.
         */
        int size;

        /**
         * The total size of all documents in bytes.
         */
        long bytes;

        /**
         * The timestamp (epoch millis) indicating when this result was created.
         */
        long timestamp;
    }
}
