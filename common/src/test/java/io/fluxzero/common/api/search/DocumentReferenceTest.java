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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.search.Document;
import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.search.Document.EntryType;
import io.fluxzero.common.search.Document.Path;
import io.fluxzero.common.serialization.JsonUtils;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DocumentReferenceTest {
    @Test
    void bodyGrowthDoesNotAffectReferenceOrRequestMetrics() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("timestamp", "end")).build();
        List<Integer> sizes = new ArrayList<>();
        for (int bodySize : List.of(1024, 10 * 1024 * 1024)) {
            var document = new SerializedDocument("one", 100L, 50L, "collection",
                    new Data<>(new byte[bodySize], "Example", 0), "large summary".repeat(100),
                    Set.of(), Set.of(new SortableEntry("rank", "7"), new SortableEntry("unrelated", "large".repeat(100))))
                    .withData(() -> { throw new AssertionError("Cursor must not read the body"); });
            var request = search.continueAfter(document);
            String json = JsonUtils.asJson(request.getLastHit());
            sizes.add(json.length());
            assertTrue(request.getLastHit().deserializeDocument().getEntries().isEmpty());
            // Older Runtime versions can still read the reference as an ordinary SerializedDocument.
            var legacy = JsonUtils.fromJson(json, SerializedDocument.class);
            assertEquals(request.getLastHit().getIndexes(), legacy.getIndexes());
            assertTrue(legacy.deserializeDocument().getEntries().isEmpty());
            assertFalse(json.contains("summary"));
            assertFalse(json.contains("facets"));

            assertFalse(json.contains("unrelated"));
            assertEquals(100L, request.getLastHit().getEnd());
            assertEquals(Set.of(), request.getLastHit().getIndexes());
            assertEquals(JsonUtils.asJson(request), JsonUtils.asJson(request.toMetric()));
        }
        assertEquals(sizes.getFirst(), sizes.getLast());
        System.out.println("Search reference bytes for 1KiB/10MiB bodies: " + sizes);
    }

    @Test
    void legacyAndNewWireFormsPreserveRequestIdentityAndOrdering() {
        var document = document("one", 10, true);
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("rank", "missing:nullsFirst")).skip(3).maxSize(5)
                .documentIds(List.of("one", "two")).build();
        var expected = search.continueAfter(document);
        ObjectNode legacy = JsonUtils.valueToTree(expected);
        legacy.set("lastHit", JsonUtils.valueToTree(document));
        for (String wire : List.of(JsonUtils.asJson(expected), legacy.toString())) {
            var actual = (SearchDocuments) JsonUtils.fromJson(wire, JsonType.class);
            assertEquals(expected.getQuery(), actual.getQuery());
            assertEquals(expected.getSorting(), actual.getSorting());
            assertEquals(expected.getSkip(), actual.getSkip());
            assertEquals(expected.getMaxSize(), actual.getMaxSize());
            assertEquals(expected.getDocumentIds(), actual.getDocumentIds());
            assertEquals(expected.getLastHit(), actual.getLastHit());
            assertEquals(expected.getRequestId(), actual.getRequestId());
            assertEquals(new Entry(EntryType.NUMERIC, "10"), actual.getLastHit().deserializeDocument().getEntryAtPath("rank").orElseThrow());
            assertTrue(actual.getLastHit().deserializeDocument().getEntryAtPath("missing").isEmpty());
            assertEquals(1, actual.getLastHit().deserializeDocument().getEntries().size());
        }
    }

    @Test
    void referenceComparisonMatchesDocumentComparisonAcrossSortOrders() {
        var documents = List.of(document("a", 2, false), document("b", 10, true), document("c", null, false));
        List<List<String>> orders = new ArrayList<>(List.of(List.of(), List.of("timestamp"), List.of("-timestamp"),
                List.of("end"), List.of("-end:nullsLast"), List.of("rank"), List.of("-rank"),
                List.of("rank:nullsFirst"), List.of("-rank:nullsLast"), List.of("missing", "rank"),
                List.of("items/*"), List.of("-items/*")));
        for (boolean collectionValues : List.of(false, true)) {
            var selected = SearchValue.min("items").sortPath();
            var sorts = new ArrayList<>(orders);
            if (collectionValues) sorts.addAll(List.of(List.of(selected), List.of("-" + selected + ":nullsFirst"),
                    List.of(SearchValue.max("rank").sortPath(), "timestamp")));
            for (var order : sorts) {
                var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(order).collectionValueSorting(collectionValues).build();
                var comparator = Document.createComparator(search);
                for (var anchor : documents) for (var candidate : documents) {
                    var reference = search.continueAfter(anchor).getLastHit();
                    assertEquals(Integer.signum(comparator.compare(candidate.deserializeDocument(), anchor.deserializeDocument())),
                            Integer.signum(Document.createComparator(search.toBuilder().lastHit(reference).build())
                                    .compare(candidate.deserializeDocument(), reference.deserializeDocument())), order.toString());
                }
            }
        }
    }

    @Test
    void projectionRetainsTheOriginalSortAnchorWithoutRetainingOtherFields() {
        var original = document("one", 10, true);
        for (var search : List.of(SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank", "missing")).pathFilters(List.of("public")).build(),
                SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).collectionValueSorting(true)
                        .sorting(List.of(SearchValue.min("items").sortPath())).pathFilters(List.of("public")).build())) {
            var projected = JsonUtils.fromJson(JsonUtils.asJson(original.project(search)), SerializedDocument.class);
            assertTrue(projected.deserializeDocument().getEntries().isEmpty());
            assertEquals(search.continueAfter(original).getLastHit(), search.continueAfter(projected).getLastHit());
        }
    }

    @Test
    void compactionPreservesOverlappingWildcardsAndDropsUnrelatedMetadata() {
        Map<Entry, List<Path>> entries = new LinkedHashMap<>();
        entries.put(new Entry(EntryType.NUMERIC, "2"), List.of(new Path("items/a"), new Path("secondary/x")));
        entries.put(new Entry(EntryType.NUMERIC, "10"), List.of(new Path("items/b")));
        entries.put(new Entry(EntryType.NUMERIC, "30"), List.of(new Path("secondary/y")));
        entries.put(new Entry(EntryType.TEXT, "secret".repeat(1000)), List.of(new Path("$metadata/private")));
        var source = new SerializedDocument(Document.builder().id("one").collection("collection").type("Example")
                .entries(entries).summary(() -> null).build());
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("items/*", "-items/b", "secondary/*", "-secondary/*")).build();
        var reference = search.continueAfter(source).getLastHit();
        var view = reference.deserializeDocument();
        assertEquals(3, view.getEntries().size());
        assertTrue(view.getEntryAtPath("$metadata/private").isEmpty());
        assertEquals(0, Document.createComparator(search).compare(source.deserializeDocument(), view));
        var legacy = JsonUtils.fromJson(JsonUtils.asJson(reference), SerializedDocument.class);
        assertEquals(view.getEntries(), legacy.deserializeDocument().getEntries());
    }

    @Test
    void rawFieldDoesNotBecomeAStoredIndexAndIndexedEndIsRetained() {
        var source = document("one", 10, true).toBuilder().indexes(Set.of(new SortableEntry("end", "12"))).build();
        var reference = DocumentReference.from(source, List.of("rank", "end"), false);
        assertEquals(Set.of(new SortableEntry("end", "12")), reference.getIndexes());
        assertEquals(new Entry(EntryType.NUMERIC, "10"), reference.deserializeDocument().getEntryAtPath("rank").orElseThrow());
    }

    @Test
    void emptyReferencesDoNotShareMutablePayloadBytes() {
        var first = DocumentReference.from(document("one", 10, true), List.of("timestamp"), false);
        java.util.Arrays.fill(first.getDocument().getValue(), (byte) 0);
        var second = DocumentReference.from(document("two", 20, true), List.of("timestamp"), false);
        assertTrue(second.deserializeDocument().getEntries().isEmpty());
    }

    @Test
    void indexedSortsAlsoRetainTheRawValueForLegacyRuntimeComparators() {
        var source = document("one", 10, true).toBuilder().indexes(Set.of(new SortableEntry("rank", "encoded-10"))).build();
        var reference = DocumentReference.from(source, List.of("rank", "missing"), false);
        assertEquals(source.getIndexes(), reference.getIndexes());
        assertEquals(new Entry(EntryType.NUMERIC, "10"), reference.deserializeDocument().getEntryAtPath("rank").orElseThrow());
        assertEquals(source.deserializeDocument().getEntryAtPath("missing"), reference.deserializeDocument().getEntryAtPath("missing"));
    }

    @Test
    void wildcardAnchorsDoNotCopyExcludedPathsSharingTheSelectedValue() {
        var entry = new Entry(EntryType.NUMERIC, "10");
        var source = new SerializedDocument(Document.builder().id("one").collection("collection").type("Example")
                .entries(Map.of(entry, List.of(new Path("rank"), new Path("$metadata/$searchExcluded/private"))))
                .summary(() -> null).build());
        var reference = DocumentReference.from(source, List.of("**"), false);
        assertEquals(Map.of(entry, List.of(new Path("rank"))), reference.deserializeDocument().getEntries());
    }

    @Test
    void mixedNumericAndTextValuesRetainTheirOriginalReductionOrder() {
        Map<Entry, List<Path>> entries = new LinkedHashMap<>();
        entries.put(new Entry(EntryType.NUMERIC, "2"), List.of(new Path("items/a")));
        entries.put(new Entry(EntryType.NUMERIC, "10"), List.of(new Path("items/b")));
        entries.put(new Entry(EntryType.TEXT, "15"), List.of(new Path("items/c")));
        var source = new SerializedDocument(Document.builder().id("one").collection("collection").type("Example")
                .entries(entries).summary(() -> null).build());
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("items/*", "items/b")).build();
        var reference = search.continueAfter(source).getLastHit();
        assertEquals(0, Document.createComparator(search).compare(source.deserializeDocument(), reference.deserializeDocument()));
        assertEquals(entries, reference.deserializeDocument().getEntries());
    }

    private static SerializedDocument document(String id, Integer value, boolean timestamp) {
        Map<Entry, List<Path>> entries = new LinkedHashMap<>();
        if (value != null) {
            entries.put(new Entry(EntryType.NUMERIC, value.toString()), List.of(new Path("rank"), new Path("items/0")));
            entries.put(new Entry(EntryType.NUMERIC, "30"), List.of(new Path("items/1")));
        }
        return new SerializedDocument(Document.builder().id(id).collection("collection").type("Example")
                .timestamp(timestamp ? Instant.ofEpochMilli(1000) : null)
                .end(timestamp ? Instant.ofEpochMilli(2000) : null).summary(() -> null).entries(entries).build());
    }
}
