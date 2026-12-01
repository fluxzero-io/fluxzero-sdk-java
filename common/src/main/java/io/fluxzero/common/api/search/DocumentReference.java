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
import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.search.DefaultDocumentSerializer;
import io.fluxzero.common.search.Document;
import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.search.Document.Path;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A search continuation reference with the same wire fields as a serialized document, limited to its identity,
 * timestamps and the sorting data needed by the search. It contains no summary, facets or unrelated document fields.
 * The document blob contains only the requested sort fields, or an empty document when none are needed. Keeping these
 * values avoids a lookup and preserves the continuation position if the original document changes or is deleted.
 * References belong to the search that produced them; a selected sort value can itself be large.
 */
@Value
public class DocumentReference {
    private static final Data<byte[]> EMPTY_DOCUMENT = DefaultDocumentSerializer.INSTANCE.serialize(
            Document.builder().id("").collection("").type(Object.class.getName()).entries(Map.of()).build(),
            CompressionAlgorithm.LZ4);

    String id;
    Long timestamp;
    Long end;
    String collection;
    /** Minimal sorting data in the existing document encoding, readable by older Runtime versions. */
    Data<byte[]> document;
    /** Requested stored indexes, retaining the distinction between an absent index and an unindexed field. */
    Set<SortableEntry> indexes;
    /** Response continuation values for explicit collection MIN/MAX sorting. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Map<String, String> collectionSortKeys;

    @Getter(lazy = true)
    @JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    SerializedDocument serializedDocument = new SerializedDocument(id, timestamp, end, collection, document,
            null, Set.of(), indexes).toBuilder().collectionSortKeys(collectionSortKeys).build();

    @ConstructorProperties({"id", "timestamp", "end", "collection", "document", "indexes", "collectionSortKeys"})
    public DocumentReference(String id, Long timestamp, Long end, String collection, Data<byte[]> document,
                             Set<SortableEntry> indexes, Map<String, String> collectionSortKeys) {
        this.id = id;
        this.timestamp = timestamp;
        this.end = end == null || timestamp == null || end > timestamp ? end : timestamp;
        this.collection = collection;
        this.document = document == null ? EMPTY_DOCUMENT.map(bytes -> bytes.clone()) : document;
        this.indexes = indexes == null ? Set.of() : Set.copyOf(indexes);
        this.collectionSortKeys = collectionSortKeys == null ? Map.of() : Map.copyOf(collectionSortKeys);
    }

    /** Returns the memoized minimal document view used by the ordinary search comparator. */
    public Document deserializeDocument() {
        return getSerializedDocument().deserializeDocument();
    }

    /**
     * Captures only this search's sort fields. Temporal sorts do not decode the body; other sorts retain raw values
     * as well as stored indexes so legacy Runtime comparators keep the same ordering.
     */
    public static DocumentReference from(SerializedDocument source, List<String> sorting, boolean collectionValues) {
        if (source == null) return null;
        SerializedDocument envelope = source;
        if (source.getSearchReference() != null) source = source.getSearchReference().getSerializedDocument();
        Set<SortableEntry> indexes = new LinkedHashSet<>();
        Map<String, String> keys = new LinkedHashMap<>();
        Map<Entry, List<Path>> entries = new LinkedHashMap<>();
        List<Predicate<Path>> rawPaths = new ArrayList<>();
        for (String instruction : sorting) {
            boolean descending = instruction.startsWith("-");
            String path = (descending ? instruction.substring(1) : instruction).replaceFirst(":nulls(First|Last)$", "");
            SearchValue selected = collectionValues ? SearchValue.fromSortPath(path) : null;
            var predicate = Path.pathPredicate(selected == null ? path : selected.path());
            var matchingIndexes = source.getIndexes() == null ? List.<SortableEntry>of()
                    : source.getIndexes().stream().filter(e -> predicate.test(e.getPath())).toList();
            indexes.addAll(matchingIndexes);
            if (selected != null) {
                String key = selected.key(source);
                if (key != null) keys.put(selected.sortPath(), key);
            } else if (!path.equals("timestamp") && !path.equals("end")) {
                rawPaths.add(predicate);
            }
        }
        if (!rawPaths.isEmpty()) {
            // Preserve order and all values at the selected paths. Entry's mixed numeric/text comparison is not
            // transitive, so reducing each path to an extremum can change another overlapping sort's result.
            source.deserializeDocument().getEntries().forEach((entry, paths) -> {
                var selectedPaths = paths.stream().filter(p -> rawPaths.stream().anyMatch(test -> test.test(p)))
                        .filter(p -> !io.fluxzero.common.search.SearchExclusions.isMetadataPath(p))
                        .toList();
                if (!selectedPaths.isEmpty()) entries.put(entry, selectedPaths);
            });
        }
        Data<byte[]> data = entries.isEmpty() ? null : DefaultDocumentSerializer.INSTANCE.serialize(
                source.deserializeDocument().toBuilder().entries(entries).build(), CompressionAlgorithm.LZ4);
        return new DocumentReference(envelope.getId(), envelope.getTimestamp(), envelope.getEnd(), envelope.getCollection(),
                                     data, indexes, keys);
    }
}
