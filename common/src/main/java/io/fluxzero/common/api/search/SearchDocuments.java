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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.fluxzero.common.SearchUtils;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.modeling.ModelIdentifierMetric;
import io.fluxzero.common.api.modeling.ModelSnapshotMutation;
import io.fluxzero.common.search.Document.Path;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Builder;
import lombok.Builder.Default;
import lombok.EqualsAndHashCode;
import lombok.Value;
import lombok.ToString;

import java.beans.ConstructorProperties;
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
 * (useful for deep pagination).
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
public class SearchDocuments extends Request implements ModelIdentifierMetric {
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
    @Getter(AccessLevel.NONE)
    SerializedDocument lastHit;
    List<String> documentIds;
    @Getter(AccessLevel.NONE)
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    @JsonIgnore
    @Default
    boolean metric = false;

    /**
     * Retains the original constructor descriptor for clients compiled before exact document-ID filtering was added.
     */
    SearchDocuments(SearchQuery query, List<String> sorting, Integer maxSize,
                    List<String> pathFilters, int skip, SerializedDocument lastHit) {
        this(query, sorting, false, maxSize, pathFilters, skip, lastHit, null);
    }

    @ConstructorProperties({
            "query", "sorting", "collectionValueSorting", "maxSize", "pathFilters", "skip",
            "lastHit", "documentIds"})
    SearchDocuments(SearchQuery query, List<String> sorting, boolean collectionValueSorting, Integer maxSize,
                    List<String> pathFilters, int skip, @JsonProperty("lastHit") SerializedDocument lastHit,
                    List<String> documentIds) {
        this(query, sorting, collectionValueSorting, maxSize, pathFilters, skip, lastHit, documentIds, false);
    }

    private SearchDocuments(SearchQuery query, List<String> sorting, boolean collectionValueSorting, Integer maxSize,
                            List<String> pathFilters, int skip, SerializedDocument lastHit,
                            List<String> documentIds, boolean metric) {
        this.query = query;
        this.sorting = sorting;
        this.collectionValueSorting = collectionValueSorting;
        this.maxSize = maxSize;
        this.pathFilters = pathFilters;
        this.skip = skip;
        this.lastHit = lastHit;
        this.documentIds = documentIds;
        this.metric = metric;
    }

    private SearchDocuments(SearchDocuments source) {
        super(source.getRequestId());
        query = source.query;
        sorting = source.sorting;
        collectionValueSorting = source.collectionValueSorting;
        maxSize = source.maxSize;
        pathFilters = source.pathFilters;
        skip = source.skip;
        lastHit = new SerializedDocument(source.lastHit.getId(), null, null, null, null, null,
                                         Collections.emptySet(), Collections.emptySet());
        documentIds = source.documentIds;
        metric = true;
    }

    /** Returns the previous hit used for pagination, or its ID-only representation in a metric copy. */
    @JsonIgnore
    public SerializedDocument getLastHit() {
        return lastHit;
    }

    @JsonProperty("lastHit")
    Object lastHitForSerialization() {
        return metric && lastHit != null ? Collections.singletonMap("id", lastHit.getId()) : lastHit;
    }

    /**
     * Retains the request type and diagnostics, with only the previous hit's ID in {@code lastHit}.
     * The original request and its full pagination document remain unchanged.
     */
    @Override
    public SearchDocuments toMetric() {
        return lastHit == null ? this : new SearchDocuments(this);
    }

    /**
     * A search of Model snapshots names its Model in a facet constraint. Without Model identifiers it is reported as
     * the measurements of that search; any other search is unchanged.
     */
    @Override
    public Object withoutModelIdentifiers() {
        return query != null && query.getCollections() != null
               && query.getCollections().contains(ModelSnapshotMutation.COLLECTION)
                ? new Metric(query.getCollections(), sorting, maxSize, skip) : this;
    }

    /** One search of Model snapshots, without the Model it concerns. */
    public record Metric(List<String> collections, List<String> sorting, Integer maxSize, int skip) {}

    public static class SearchDocumentsBuilder {
        private SearchDocumentsBuilder metric(boolean value) {
            metric$value = value;
            metric$set = true;
            return this;
        }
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
