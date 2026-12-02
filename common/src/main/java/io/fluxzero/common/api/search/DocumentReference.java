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

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.search.SearchSortValues;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A captured search position: identity, timestamps and scalar sort values, without document contents.
 * Values belong to the search that produced this reference and survive changes or deletion of the original hit.
 * A wildcard contributes one selected scalar per sort criterion, rather than all matching fields.
 */
@Value
public class DocumentReference implements SearchSortValues {
    String id;
    Instant timestamp;
    Instant end;
    String collection;
    /** Selected Java comparator values keyed by path, prefixed with '-' for descending sorts. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Map<String, Entry> sortValues;
    /** Requested stored indexes, distinct from raw values when an index is absent for this hit. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Map<String, String> indexValues;

    @ConstructorProperties({"id", "timestamp", "end", "collection", "sortValues", "indexValues"})
    public DocumentReference(String id, Instant timestamp, Instant end, String collection,
                             Map<String, Entry> sortValues, Map<String, String> indexes) {
        this.id = id;
        this.timestamp = timestamp;
        this.end = end;
        this.collection = collection;
        this.sortValues = sortValues == null ? Map.of() : Map.copyOf(sortValues);
        this.indexValues = indexes == null ? Map.of() : Map.copyOf(indexes);
    }

    @Override
    public Entry getSortValue(FieldSort sort) {
        return sortValues.get(sort.key());
    }

    @Override
    public String getCollectionSortValue(SearchValue selection) {
        var value = sortValues.get(selection.sortPath());
        return value == null ? null : value.getValue();
    }

    /** Captures the required scalar values once; temporal sorts do not decode document contents. */
    public static DocumentReference from(SerializedDocument source, List<String> sorting, boolean collectionValues) {
        if (source == null) return null;
        Map<String, String> indexes = new LinkedHashMap<>();
        Map<String, Entry> values = new LinkedHashMap<>();
        for (String instruction : sorting) {
            boolean descending = instruction.startsWith("-");
            String path = (descending ? instruction.substring(1) : instruction).replaceFirst(":nulls(First|Last)$", "");
            SearchValue selected = collectionValues ? SearchValue.fromSortPath(path) : null;
            String indexPath = io.fluxzero.common.SearchUtils.normalizePath(path);
            if (source.getIndexes() != null) source.getIndexes().stream()
                    .filter(e -> e.getName().equals(indexPath)).findFirst().ifPresent(e -> indexes.put(indexPath, e.getValue()));
            if (selected != null) {
                String key = selected.key(source);
                if (key != null) values.put(selected.sortPath(), new Entry(io.fluxzero.common.search.Document.EntryType.TEXT, key));
            } else if (!path.equals("timestamp") && !path.equals("end")) {
                Entry value = source.deserializeDocument().getSortValue(new FieldSort(path, descending));
                if (value != null) values.put((descending ? "-" : "") + path, value);
            }
        }
        return new DocumentReference(source.getId(), instant(source.getTimestamp()), instant(source.getEnd()),
                                     source.getCollection(), values, indexes);
    }

    private static Instant instant(Long millis) {
        return millis == null ? null : Instant.ofEpochMilli(millis);
    }
}
