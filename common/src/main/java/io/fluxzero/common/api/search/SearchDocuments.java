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

package io.fluxzero.common.api.search;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.SearchUtils;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.search.Document.Path;
import io.fluxzero.common.serialization.JsonUtils;
import lombok.Builder;
import lombok.Builder.Default;
import lombok.EqualsAndHashCode;
import lombok.Value;

import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

import static io.fluxzero.common.SearchUtils.normalizePath;
import static io.fluxzero.common.search.Document.Path.isLongPath;

/**
 * Request used to perform a search over documents indexed in the Fluxzero search store.
 * <p>
 * This class is sent to the Fluxzero Runtime and supports a rich query mechanism, pagination, sorting, and selective field
 * filtering.
 *
 * <p><strong>Query:</strong> The {@link #query} field specifies the main search criteria (document type, text query,
 * constraints, etc.).
 *
 * <p><strong>Sorting:</strong> Use {@link #sorting} to specify the fields used for ordering results. Each entry should
 * refer to a field name, optionally prefixed with {@code -} to indicate descending order (e.g., {@code -timestamp}).
 * A sort entry may also end with {@code :nullsFirst} or {@code :nullsLast} to override the default null ordering
 * (e.g., {@code name:nullsFirst}, {@code -age:nullsLast}).
 *
 * <p><strong>Pagination:</strong> Use {@link #skip} to offset the result window. The {@link #maxSize} limits the
 * number of results returned. If {@link #lastHit} is provided, the search will continue from the given last result
 * (useful for deep pagination). The cursor is a {@link DocumentReference} containing identity, timestamps and scalar sort anchors. Use {@link #continueAfter(SerializedDocument)} to
 * capture a cursor from an unprojected document. For result pages, pass {@link SearchDocumentsResult#lastHit};
 * the ordinary search client does this automatically. Upgrade Runtime before using this cursor protocol. Old full-document cursors
 * remain readable. The low-level builder now takes a reference instead of a full document.
 *
 * <p><strong>Path filtering:</strong> The {@link #pathFilters} field lets you restrict which fields are included in
 * each search hit, using glob-like syntax (e.g., {@code details/name}, {@code -private/**} to exclude sensitive paths).
 * Filtering is applied using {@link #computePathFilter()}.
 * <p><strong>ID filtering:</strong> A non-empty {@link #documentIds} list restricts results to those exact document
 * IDs. A null or empty list leaves IDs unrestricted for wire compatibility. Graph-search handlers return an empty
 * result directly when relationship traversal produces no candidates.
 */
@EqualsAndHashCode(callSuper = true)
@Value
@Builder(toBuilder = true)
public class SearchDocuments extends Request {
    @Default
    SearchQuery query = SearchQuery.builder().build();
    @Default
    List<String> sorting = Collections.emptyList();
    /** Whether sorting contains explicit collection-value selectors. Absent/false preserves all legacy field names. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    boolean collectionValueSorting;
    Integer maxSize;
    @Default
    List<String> pathFilters = Collections.emptyList();
    int skip;
    DocumentReference lastHit;
    List<String> documentIds;

    /**
     * Retains the original constructor descriptor for clients compiled before exact document-ID filtering was added.
     */
    SearchDocuments(SearchQuery query, List<String> sorting, Integer maxSize,
                    List<String> pathFilters, int skip, SerializedDocument lastHit) {
        this(query, sorting, false, maxSize, pathFilters, skip,
             DocumentReference.from(lastHit, sorting, false), null);
    }

    SearchDocuments(SearchQuery query, List<String> sorting, boolean collectionValueSorting, Integer maxSize,
                    List<String> pathFilters, int skip, DocumentReference lastHit,
                    List<String> documentIds) {
        this.query = query;
        this.sorting = sorting;
        this.collectionValueSorting = collectionValueSorting;
        this.maxSize = maxSize;
        this.pathFilters = pathFilters;
        this.skip = skip;
        this.lastHit = lastHit;
        this.documentIds = documentIds;
    }

    private SearchDocuments(SearchDocuments source) {
        super(source.getRequestId());
        query = source.query;
        sorting = source.sorting;
        collectionValueSorting = source.collectionValueSorting;
        maxSize = source.maxSize;
        pathFilters = source.pathFilters;
        skip = source.skip;
        lastHit = new DocumentReference(source.lastHit.getId(), null, null, null, null, null);
        documentIds = source.documentIds;
    }

    /**
     * Retains the request type and diagnostics, with only the previous hit's ID in {@code lastHit}.
     * The metric omits continuation values and must not be used to resume a search.
     */
    @Override
    public SearchDocuments toMetric() {
        return lastHit == null ? this : new SearchDocuments(this);
    }

    /** Continues this search from a result, retaining only its identity and required sorting data. */
    public SearchDocuments continueAfter(SerializedDocument document) {
        return toBuilder().lastHit(DocumentReference.from(document, sorting, collectionValueSorting)).build();
    }

    /** Continues from the server's captured position, including sort fields excluded from the matches. */
    public SearchDocuments continueAfter(SearchDocumentsResult result) {
        if (result.size() > 0 && result.getLastHit() == null) {
            throw new UnsupportedOperationException("Runtime did not return a search cursor; upgrade Runtime before paginating");
        }
        return toBuilder().lastHit(result.getLastHit()).build();
    }

    @JsonCreator
    private static SearchDocuments fromJson(
            @JsonProperty("query") SearchQuery query,
            @JsonProperty("sorting") List<String> sorting,
            @JsonProperty("collectionValueSorting") boolean collectionValueSorting,
            @JsonProperty("maxSize") Integer maxSize,
            @JsonProperty("pathFilters") List<String> pathFilters,
            @JsonProperty("skip") int skip,
            @JsonProperty("lastHit") JsonNode lastHit,
            @JsonProperty("documentIds") List<String> documentIds) {
        List<String> sort = sorting == null ? List.of() : sorting;
        // Read old clients' full-document cursors, but never retain their body in the decoded request or its metrics.
        DocumentReference reference = lastHit == null || lastHit.isNull() ? null
                : lastHit.hasNonNull("document")
                ? DocumentReference.from(JsonUtils.convertValue(lastHit, SerializedDocument.class), sort,
                                         collectionValueSorting)
                : JsonUtils.convertValue(lastHit, DocumentReference.class);
        return new SearchDocuments(query == null ? SearchQuery.builder().build() : query, sort,
                                   collectionValueSorting, maxSize, pathFilters == null ? List.of() : pathFilters,
                                   skip, reference, documentIds);
    }

    /**
     * Computes a path-level filter based on the {@link #pathFilters} list.
     * <p>
     * Each entry in the list can be a glob pattern for inclusion (e.g., {@code details/name}) or exclusion
     * (e.g., {@code -details/private/**}).
     * <p>
     * Patterns are matched against both the short and long form of a {@link Path},
     * depending on the structure of the pattern.
     *
     * @return a {@link Predicate} that returns {@code true} for paths that should be included in search hits.
     */
    public Predicate<Path> computePathFilter() {
        Predicate<Path> excludeFilter = pathFilters.stream().filter(p -> p.startsWith("-"))
                .<Predicate<Path>>map(path -> {
                    path = normalizePath(path.substring(1));
                    Predicate<String> predicate = SearchUtils.getGlobMatcher(path + "/**")
                            .or(SearchUtils.getGlobMatcher(path)).negate();
                    return isLongPath(path)
                            ? p -> predicate.test(p.getLongValue()) : p -> predicate.test(p.getShortValue());
                }).reduce(Predicate::and).orElse(p -> true);
        Predicate<Path> includeFilter = pathFilters.stream().filter(p -> !p.startsWith("-"))
                .<Predicate<Path>>map(path -> {
                    path = normalizePath(path);
                    Predicate<String> predicate = SearchUtils.getGlobMatcher(path + "/**")
                            .or(SearchUtils.getGlobMatcher(path));
                    return isLongPath(path)
                            ? p -> predicate.test(p.getLongValue()) : p -> predicate.test(p.getShortValue());
                }).reduce(Predicate::or).orElse(p -> true);
        return includeFilter.and(excludeFilter);
    }
}
