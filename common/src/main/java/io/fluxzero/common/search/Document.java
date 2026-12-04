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

package io.fluxzero.common.search;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.fluxzero.common.SearchUtils;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.search.FacetEntry;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.SortableEntry;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NonNull;
import lombok.ToString;
import lombok.Value;
import lombok.experimental.Accessors;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.search.Document.EntryType.NUMERIC;
import static java.util.Comparator.naturalOrder;
import static java.util.stream.Collectors.joining;

/**
 * Represents a structured, searchable, and indexable document within a Fluxzero collection.
 * <p>
 * A {@code Document} encapsulates metadata (such as ID, type, revision, timestamps) and document content structured as
 * a map of {@link Entry} values associated with one or more {@link Path}s.
 * <p>
 * Documents are typically constructed from user-defined data and then serialized via {@link SerializedDocument} for
 * indexing, querying, or audit purposes.
 *
 * <h2>Components</h2>
 * <ul>
 *   <li><b>entries</b>: the core field/value content of the document, including support for multiple path aliases</li>
 *   <li><b>facets</b>: fast lookup values, commonly used in {@link io.fluxzero.common.api.search.FacetStats}</li>
 *   <li><b>indexes</b>: normalized and sortable values (e.g. timestamps, numbers) used for filtering and sorting</li>
 * </ul>
 *
 * @see SerializedDocument
 * @see Entry
 * @see Path
 * @see FacetEntry
 * @see SortableEntry
 */
@Value
@Builder(toBuilder = true)
@AllArgsConstructor
public class Document implements SearchSortValues {
    public static Function<Document, ?> identityFunction = d -> String.format("%s_%s", d.getCollection(), d.getId());

    /**
     * Globally unique identifier for the document.
     */
    @NonNull
    String id;

    /**
     * Logical type of the document (may represent a domain concept or discriminator).
     */
    String type;

    /**
     * Revision number for version control or optimistic concurrency.
     */
    int revision;

    /**
     * Name of the collection in which this document resides.
     */
    String collection;

    /**
     * Timestamp at which the document was created or last updated.
     */
    Instant timestamp;

    /**
     * Optional end time for the document's lifecycle or temporal range.
     */
    Instant end;

    /**
     * Map of document entries to associated access paths.
     */
    Map<Entry, List<Path>> entries;

    @JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    Supplier<String> summary;

    /**
     * Set of fast-access facet values, used in facet-based filtering.
     */
    @Builder.Default
    Set<FacetEntry> facets = Collections.emptySet();

    /**
     * Set of sortable values used for range queries and ordering.
     */
    @Builder.Default
    Set<SortableEntry> sortables = Collections.emptySet();

    /**
     * Returns the document metadata reconstructed from internally stored metadata entries.
     * <p>
     * Metadata keys are treated as flat keys, even when they contain characters such as dots or slashes.
     * The metadata is reconstructed lazily and is not part of the regular document JSON returned by deserialization.
     */
    @Getter(lazy = true)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    Metadata metadata = JacksonInverter.extractMetadata(entries);

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    Set<String> searchExcludedPaths = SearchExclusions.read(entries);

    /**
     * Returns whether this concrete property path participates in text matching. Excluded values remain available
     * for deserialization, existence and range constraints, facets, and sorting.
     */
    public boolean isSearchablePath(Path path) {
        return !SearchExclusions.isMetadataPath(path) && !getSearchExcludedPaths().contains(path.getValue());
    }

    /**
     * Retrieves the summary of the document or {@code null} if no summary is available.
     * <p>
     * A summary describes the document contents as a single string concatenating all property values.
     */
    @JsonIgnore
    public String getSummary() {
        return summary.get();
    }

    /**
     * Retrieves the first matching {@link Entry} for a given query path.
     */
    public Optional<Entry> getEntryAtPath(String queryPath) {
        return getMatchingEntries(Path.pathPredicate(queryPath)).findFirst();
    }

    /**
     * Retrieves a stream of entries that match the provided path predicate.
     */
    public Stream<Entry> getMatchingEntries(Predicate<Path> pathPredicate) {
        return entries.entrySet().stream()
                .filter(e -> e.getValue().stream().anyMatch(
                        p -> !SearchExclusions.isMetadataPath(p) && pathPredicate.test(p)))
                .map(Map.Entry::getKey);
    }

    /**
     * Retrieves a stream of {@link SortableEntry} objects from the document's indexes that match the provided path
     * predicate.
     */
    public Stream<SortableEntry> getSortableEntries(Predicate<Path> pathPredicate) {
        return sortables.stream().filter(e -> pathPredicate.test(e.getPath()));
    }

    /**
     * Filters document entries by a {@link Path} predicate, retaining internal search exclusions so that
     * subsequent matching cannot make an excluded property searchable.
     */
    public Document filterPaths(Predicate<Path> pathFilter) {
        Map<Entry, List<Path>> result = new LinkedHashMap<>();
        for (Map.Entry<Entry, List<Path>> e : entries.entrySet()) {
            List<Path> filtered = e.getValue().stream()
                    .filter(p -> SearchExclusions.isMetadataPath(p) || pathFilter.test(p)).toList();
            if (!filtered.isEmpty()) {
                result.put(e.getKey(), filtered);
            }
        }
        return toBuilder().entries(result).build();
    }

    /**
     * Returns the document end timestamp, clamped to the start timestamp when both are present and the end
     * precedes it; an absent end remains null.
     */
    public Instant getEnd() {
        return end == null || timestamp == null || end.isAfter(timestamp) ? end : timestamp;
    }

    /**
     * Constructs a {@link Comparator} to sort documents based on the sorting options in {@link SearchDocuments}.
     */
    public static Comparator<Document> createComparator(SearchDocuments searchDocuments) {
        return buildComparator(searchDocuments);
    }

    /** Compares documents with captured continuation positions using the same ordering rules. */
    public static Comparator<SearchSortValues> createSortComparator(SearchDocuments searchDocuments) {
        return buildComparator(searchDocuments);
    }

    private static <T extends SearchSortValues> Comparator<T> buildComparator(SearchDocuments searchDocuments) {
        Comparator<T> result = searchDocuments.getSorting().stream().map(Document::parseSortInstruction).<Comparator<T>>map(sort -> switch (sort.path()) {
            case "timestamp" -> Comparator.comparing(T::getTimestamp,
                                                     comparator(sort.descending(), sort.nullHandling(),
                                                                NullHandling.FIRST, NullHandling.LAST));
            case "end" -> Comparator.comparing(T::getEnd,
                                               comparator(sort.descending(), sort.nullHandling(),
                                                          NullHandling.LAST, NullHandling.FIRST));
            default -> {
                var selected = searchDocuments.isCollectionValueSorting() ? io.fluxzero.common.api.search.SearchValue.fromSortPath(sort.path()) : null;
                if (selected != null) {
                    yield Comparator.comparing((T d) -> d.getCollectionSortValue(selected),
                            collectionValueComparator(sort.descending(), sort.nullHandling()));
                }
                var field = new FieldSort(sort.path(), sort.descending());
                yield Comparator.comparing((T d) -> d.getSortValue(field), comparator
                        (sort.descending(), sort.nullHandling(), NullHandling.LAST, NullHandling.FIRST));
            }
        }).reduce(Comparator::thenComparing).orElseGet(
                () -> Comparator.comparing(T::getTimestamp, Comparator.nullsLast(naturalOrder())).reversed());
        if (searchDocuments.isCollectionValueSorting()) {
            boolean descending = searchDocuments.getSorting().isEmpty() || searchDocuments.getSorting().getFirst().startsWith("-");
            Comparator<String> textOrder = CollectionValues::compare;
            if (descending) textOrder = textOrder.reversed();
            result = result.thenComparing(T::getId, textOrder)
                    .thenComparing(T::getCollection, textOrder)
                    .thenComparing(T::getTimestamp, descending
                            ? Comparator.nullsLast(Comparator.<Instant>reverseOrder())
                            : Comparator.nullsFirst(Comparator.<Instant>naturalOrder()));
        }
        return result;
    }

    private static Comparator<String> collectionValueComparator(boolean descending, NullHandling nullHandling) {
        Comparator<String> order = CollectionValues::compare;
        if (descending) order = order.reversed();
        return nullHandling == NullHandling.FIRST ? Comparator.nullsFirst(order) : Comparator.nullsLast(order);
    }

    @Override
    public Entry getSortValue(FieldSort sort) {
        return extractSortValue(this, sort.predicate(), sort.descending());
    }

    @Override
    public String getCollectionSortValue(io.fluxzero.common.api.search.SearchValue selection) {
        return selection.key(this);
    }

    private static Entry extractSortValue(Document document, Predicate<Path> pathPredicate, boolean descending) {
        Optional<SortableEntry> sortable = descending
                ? document.getSortableEntries(pathPredicate).max(naturalOrder())
                : document.getSortableEntries(pathPredicate).min(naturalOrder());
        if (sortable.isPresent()) {
            return new Entry(EntryType.TEXT, sortable.get().getValue());
        }
        Stream<Entry> matchingEntries = document.getMatchingEntries(pathPredicate)
                .filter(entry -> entry.getType() != EntryType.NULL);
        return (descending ? matchingEntries.max(naturalOrder()) : matchingEntries.min(naturalOrder())).orElse(null);
    }

    private static SortInstruction parseSortInstruction(String sortInstruction) {
        boolean descending = sortInstruction.startsWith("-");
        String value = descending ? sortInstruction.substring(1) : sortInstruction;
        NullHandling nullHandling = NullHandling.DEFAULT;
        if (value.endsWith(":nullsFirst")) {
            value = value.substring(0, value.length() - ":nullsFirst".length());
            nullHandling = NullHandling.FIRST;
        } else if (value.endsWith(":nullsLast")) {
            value = value.substring(0, value.length() - ":nullsLast".length());
            nullHandling = NullHandling.LAST;
        }
        return new SortInstruction(value, descending, nullHandling);
    }

    private static <T extends Comparable<? super T>> Comparator<T> comparator(
            boolean descending, NullHandling nullHandling, NullHandling defaultAscending,
            NullHandling defaultDescending) {
        Comparator<T> valueComparator = descending ? Comparator.<T>naturalOrder().reversed() : Comparator.naturalOrder();
        NullHandling resolved = nullHandling == NullHandling.DEFAULT
                ? (descending ? defaultDescending : defaultAscending)
                : nullHandling;
        return resolved == NullHandling.FIRST
                ? Comparator.nullsFirst(valueComparator)
                : Comparator.nullsLast(valueComparator);
    }

    private record SortInstruction(String path, boolean descending, NullHandling nullHandling) {
    }

    private enum NullHandling {
        DEFAULT,
        FIRST,
        LAST
    }

    /**
     * Represents a typed field value within a document (e.g. text, number, boolean).
     * <p>
     * Each entry is associated with one or more paths in the document and may be normalized for search.
     */
    @Value
    @AllArgsConstructor
    public static class Entry implements Comparable<Entry> {
        /**
         * Specifies the type of the document entry value.
         */
        EntryType type;

        /**
         * Represents the value of an entry in a document. This value is typically a string representation that may need
         * to be interpreted depending on the entry type (e.g., as text or numeric). It is often used to store
         * normalized or processed data for search and comparison purposes.
         */
        String value;

        /**
         * A lazily evaluated string representation of the entry's value, suitable for phrase-based search or display.
         * If the entry's type is {@link EntryType#TEXT}, the value is normalized using
         * {@link SearchUtils#normalize(String)}. Otherwise, the raw value is returned.
         */
        @JsonIgnore
        @Getter(lazy = true)
        @Accessors(fluent = true)
        @EqualsAndHashCode.Exclude
        @ToString.Exclude
        String asPhrase = getType() == EntryType.TEXT ? SearchUtils.normalize(getValue()) : getValue();

        /**
         * A lazily evaluated numeric representation of the entry's value.
         * <p>
         * If the entry's type is {@link EntryType#NUMERIC}, the value is converted into a {@link BigDecimal}. If the
         * type is not numeric, this property is null.
         */
        @JsonIgnore
        @Getter(lazy = true)
        @Accessors(fluent = true)
        @EqualsAndHashCode.Exclude
        @ToString.Exclude
        BigDecimal asNumber = getType() == NUMERIC ? new BigDecimal(getValue()) : null;

        /**
         * Compares this entry with the specified entry for order. The comparison is primarily based on the type of the
         * entries. If both entries are numeric, their numeric values are compared. Otherwise, their string values are
         * compared case-insensitively.
         */
        @Override
        public int compareTo(@NonNull Entry o) {
            if (type == NUMERIC && type == o.getType()) {
                return asNumber().compareTo(o.asNumber());
            }
            return getValue().compareToIgnoreCase(o.getValue());
        }
    }

    /**
     * Represents a navigable field access path for a {@link Document} entry.
     * <p>
     * A {@code Path} is used to locate or filter entries within a document's hierarchical structure (e.g., nested
     * objects or arrays). It supports glob-based pattern matching and two normalized representations:
     * <ul>
     *     <li><strong>Short form</strong>: omits numeric indices used in list paths (e.g. {@code items/price})</li>
     *     <li><strong>Long form</strong>: includes all components, such as array indices (e.g. {@code items/0/price})</li>
     * </ul>
     *
     * <h2>Examples</h2>
     * <pre>{@code
     * new Path("customer/addresses/1/city").getShortValue(); // "customer/addresses/city"
     * new Path("customer/addresses/1/city").getLongValue();  // "customer/addresses/1/city"
     * }</pre>
     *
     * <p>
     * Paths are typically normalized during search and comparison to ensure consistent behavior regardless of source data structure.
     *
     * @see Document
     * @see SearchUtils#normalizePath(String)
     */
    @Value
    public static class Path {

        /**
         * Singleton instance representing an empty path.
         */
        public static Path EMPTY_PATH = new Path("");

        private static final Pattern splitPattern = Pattern.compile("(?<!\\\\)/");

        private static final Function<String, Stream<String>> splitFunction = Path::split;

        private static final Function<String, String> shortValueFunction = memoize(Path::computeShortValue);

        /** Normalizes transient composed paths without retaining every child ordinal in the shared path cache. */
        static String computeShortValue(String value) {
            if (value.indexOf('/') < 0 && value.indexOf('\\') < 0 && value.indexOf('"') < 0) {
                return SearchUtils.isInteger(value) ? "" : value;
            }
            return splitFunction.apply(value).filter(p -> !SearchUtils.isInteger(p))
                    .map(SearchUtils::unescapeFieldName).collect(joining("/"));
        }

        /**
         * Splits a given path string into a stream of its segments. The path is split based on the forward slash ('/')
         * separator if it does not contain any backslashes ('\\'). If the path contains backslashes, a pre-defined
         * pattern is used for splitting.
         *
         * @param path the string representation of the path to be split into segments
         * @return a Stream of strings, each representing a segment of the path
         */
        public static Stream<String> split(String path) {
            if (path.indexOf('\\') < 0) {
                int n = path.length();
                ArrayList<String> parts = new ArrayList<>(8);
                int segStart = 0;
                for (int i = 0; i < n; i++) {
                    if (path.charAt(i) == '/') {
                        parts.add(path.substring(segStart, i));
                        segStart = i + 1;
                    }
                }
                parts.add(path.substring(segStart));
                return parts.stream();
            }
            return splitPattern.splitAsStream(path);
        }

        /**
         * Determines whether a given path string qualifies as a "long path".
         * <p>
         * A path is considered long if any of its components are numeric (indicating array indices).
         *
         * @param queryPath path string to analyze
         * @return true if the path includes numeric segments, false otherwise
         */
        public static boolean isLongPath(String queryPath) {
            return split(queryPath).anyMatch(SearchUtils::isInteger);
        }

        /**
         * Constructs a predicate to match {@link Path} instances against the given glob-style path query.
         * <p>
         * Internally distinguishes between short and long paths for matching.
         *
         * @param queryPath a glob pattern such as {@code foo/name}
         * @return a predicate that matches paths by their normalized form
         */
        public static Predicate<Path> pathPredicate(String queryPath) {
            if (queryPath == null) {
                return p -> true;
            }
            queryPath = SearchUtils.normalizePath(queryPath);
            Predicate<String> predicate = SearchUtils.getGlobMatcher(queryPath);
            return isLongPath(queryPath)
                    ? p -> predicate.test(p.getLongValue()) : p -> predicate.test(p.getShortValue());
        }

        /**
         * Raw path string as provided in the document (e.g. {@code foo/bar/1/baz}).
         */
        String value;

        /**
         * Returns the short form of this path: a normalized version with numeric segments (e.g. array indices)
         * excluded.
         * <p>
         * Useful for matching semantic fields regardless of list position.
         */
        @JsonIgnore
        @Getter(lazy = true)
        @EqualsAndHashCode.Exclude
        @ToString.Exclude
        String shortValue = shortValueFunction.apply(getValue());

        /**
         * Returns the long form of this path: a fully unescaped version including list indices and other structure.
         */
        @JsonIgnore
        @Getter(lazy = true)
        @EqualsAndHashCode.Exclude
        @ToString.Exclude
        String longValue = Arrays.stream(splitPattern.split(getValue())).map(SearchUtils::unescapeFieldName)
                .collect(joining("/"));

    }

    /**
     * Enumerates the supported types of values that can appear in a {@link Document} entry.
     * <p>
     * These types provide a normalized internal representation of different JSON-compatible values, allowing for
     * efficient indexing, filtering, and serialization within the Fluxzero document store.
     *
     * <h2>Supported Types</h2>
     * <ul>
     *     <li>{@link #TEXT} – textual content, including strings and non-numeric identifiers</li>
     *     <li>{@link #NUMERIC} – numeric values such as integers, floats, or decimals</li>
     *     <li>{@link #BOOLEAN} – boolean values: {@code true} or {@code false}</li>
     *     <li>{@link #NULL} – explicitly null entries (i.e., JSON {@code null})</li>
     *     <li>{@link #EMPTY_ARRAY} – empty arrays (e.g. {@code []})</li>
     *     <li>{@link #EMPTY_OBJECT} – empty objects (e.g. {@code {}})</li>
     * </ul>
     *
     * <p>
     * Each entry type can be serialized into a compact {@code byte} identifier for efficient wire
     * transfer or storage. Use {@link #serialize()} and {@link #deserialize(byte)} to convert
     * between enum instances and their byte representation.
     *
     * @see Document.Entry
     * @see Document
     */
    public enum EntryType {

        /**
         * Represents textual values such as plain strings (e.g., {@code "hello"}).
         */
        TEXT(0),

        /**
         * Represents numeric values including integers and decimals (e.g., {@code 42}, {@code 3.14}).
         */
        NUMERIC(1),

        /**
         * Represents boolean values: {@code true} or {@code false}.
         */
        BOOLEAN(2),

        /**
         * Represents explicitly {@code null} entries.
         */
        NULL(3),

        /**
         * Represents empty arrays (e.g., {@code []}).
         */
        EMPTY_ARRAY(4),

        /**
         * Represents empty objects (e.g., {@code {}}).
         */
        EMPTY_OBJECT(5);

        private final byte index;

        EntryType(int index) {
            this.index = (byte) index;
        }

        /**
         * Serializes this entry type to a single byte.
         * <p>
         * Useful for compact storage or transmission over the wire.
         *
         * @return byte value representing this type
         */
        public byte serialize() {
            return index;
        }

        /**
         * Deserializes a byte into an {@link EntryType} enum instance.
         *
         * @param b the serialized byte value
         * @return corresponding {@link EntryType}
         * @throws IllegalArgumentException if the byte value is unrecognized
         */
        public static EntryType deserialize(byte b) {
            return switch (b) {
                case 0 -> TEXT;
                case 1 -> NUMERIC;
                case 2 -> BOOLEAN;
                case 3 -> NULL;
                case 4 -> EMPTY_ARRAY;
                case 5 -> EMPTY_OBJECT;
                default -> throw new IllegalArgumentException("Cannot convert to EntryType: " + b);
            };
        }
    }
}
