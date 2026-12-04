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
import io.fluxzero.common.search.SearchSortValues;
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
    void temporalCursorDoesNotReadOrCopyDocumentContents() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("timestamp", "end")).build();
        var sizes = new ArrayList<Integer>();
        for (int bodySize : List.of(1024, 10 * 1024 * 1024)) {
            var document = new SerializedDocument("one", 100L, 50L, "collection",
                    new Data<>(new byte[bodySize], "Example", 0), "large summary".repeat(100),
                    Set.of(), Set.of(new SortableEntry("unrelated", "large".repeat(100))))
                    .withData(() -> { throw new AssertionError("Cursor must not read the body"); });
            var cursor = search.continueAfter(document).getLastHit();
            String json = JsonUtils.asJson(cursor);
            sizes.add(json.length());
            assertTrue(cursor.getSortValues().isEmpty());
            assertTrue(cursor.getIndexValues().isEmpty());
            assertEquals(Instant.ofEpochMilli(100), cursor.getEnd());
            assertFalse(json.contains("document"));
            assertFalse(json.contains("summary"));
            assertFalse(json.contains("facets"));
            assertFalse(json.contains("unrelated"));
            var request = search.toBuilder().lastHit(cursor).build();
            assertEquals("one", request.toMetric().getLastHit().getId());
            assertEquals(1, JsonUtils.valueToTree(request.toMetric()).path("lastHit").size());
            assertSame(cursor, request.getLastHit());
        }
        assertEquals(sizes.getFirst(), sizes.getLast());
        System.out.println("Scalar search reference bytes for 1KiB/10MiB bodies: " + sizes);
    }

    @Test
    void oldDocumentAndNewScalarCursorsPreserveRequestIdentity() {
        var source = document("one", 10, true);
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("rank", "missing:nullsFirst")).skip(3).maxSize(5).build();
        var expected = search.continueAfter(source);
        ObjectNode legacy = JsonUtils.valueToTree(expected);
        legacy.set("lastHit", JsonUtils.valueToTree(source));
        for (String wire : List.of(JsonUtils.asJson(expected), legacy.toString())) {
            var actual = (SearchDocuments) JsonUtils.fromJson(wire, JsonType.class);
            assertEquals(expected.getQuery(), actual.getQuery());
            assertEquals(expected.getSorting(), actual.getSorting());
            assertEquals(expected.getSkip(), actual.getSkip());
            assertEquals(expected.getMaxSize(), actual.getMaxSize());
            assertEquals(expected.getLastHit(), actual.getLastHit());
            assertEquals(expected.getRequestId(), actual.getRequestId());
            assertEquals(Map.of("rank", new Entry(EntryType.NUMERIC, "10")), actual.getLastHit().getSortValues());
        }
    }

    @Test
    void scalarComparisonMatchesTheOriginalDocumentAcrossSortOrders() {
        var documents = List.of(document("a", 2, false), document("b", 10, true), document("c", null, false));
        List<List<String>> orders = new ArrayList<>(List.of(List.of(), List.of("timestamp"), List.of("-timestamp"),
                List.of("end"), List.of("-end:nullsLast"), List.of("rank"), List.of("-rank"),
                List.of("rank:nullsFirst"), List.of("-rank:nullsLast"), List.of("missing", "rank"),
                List.of("items/*"), List.of("-items/*"), List.of("items/*", "-items/0")));
        for (boolean collectionValues : List.of(false, true)) {
            var sorts = new ArrayList<>(orders);
            if (collectionValues) sorts.addAll(List.of(List.of(SearchValue.min("items").sortPath()),
                    List.of("-" + SearchValue.max("rank").sortPath() + ":nullsFirst")));
            for (var order : sorts) {
                var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(order).collectionValueSorting(collectionValues).build();
                var comparator = Document.createSortComparator(search);
                assertEquals(0, Document.createComparator(search).thenComparing(Document::getType)
                        .compare(documents.getFirst().deserializeDocument(), documents.getFirst().deserializeDocument()));
                for (var anchor : documents) for (var candidate : documents) {
                    var reference = search.continueAfter(anchor).getLastHit();
                    assertEquals(Integer.signum(comparator.compare(candidate.deserializeDocument(), anchor.deserializeDocument())),
                            Integer.signum(comparator.compare(candidate.deserializeDocument(), reference)), order.toString());
                }
            }
        }
    }

    @Test
    void pageCapturesOneCursorBeforeProjectingTheLastHit() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank", "missing")).pathFilters(List.of("public")).build();
        var original = document("one", 10, true);
        var page = SearchDocumentsResult.from(search, java.util.stream.Stream.of(document("zero", 1, false), original));
        page = JsonUtils.fromJson(JsonUtils.asJson(page), SearchDocumentsResult.class);
        assertTrue(page.getMatches().stream().allMatch(d -> d.deserializeDocument().getEntries().isEmpty()));
        assertEquals(search.continueAfter(original).getLastHit(), search.continueAfter(page).getLastHit());
        assertFalse(JsonUtils.asJson(page.getMatches()).contains("searchReference"));
        assertEquals(page.getRequestId(), search.getRequestId());
        assertNull(SearchDocumentsResult.from(search, java.util.stream.Stream.empty()).getLastHit());
    }

    @Test
    void missingPageCursorFailsInsteadOfRestartingPagination() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).build();
        assertThrows(UnsupportedOperationException.class,
                () -> search.continueAfter(new SearchDocumentsResult(1, List.of(document("one", 1, false)))));
    }

    @Test
    void missingSqlIndexAndIndexedEndAreKeptSeparateFromJavaSortValues() {
        var source = document("one", 10, true).toBuilder().indexes(Set.of(new SortableEntry("end", "12"))).build();
        var reference = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank", "end")).build().continueAfter(source).getLastHit();
        assertEquals(Map.of("end", "12"), reference.getIndexValues());
        assertEquals(new Entry(EntryType.NUMERIC, "10"), reference.getSortValues().get("rank"));
    }

    @Test
    void capturedMapsAreImmutableAndReferencesAreIndependent() {
        var first = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank")).build().continueAfter(document("one", 10, true)).getLastHit();
        assertThrows(UnsupportedOperationException.class, () -> first.getSortValues().clear());
        var second = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank")).build().continueAfter(document("two", 20, true)).getLastHit();
        assertNotEquals(first.getSortValues(), second.getSortValues());
    }

    @Test
    void indexedSortUsesTheServingComparatorsSelectedValue() {
        var source = document("one", 10, true).toBuilder().indexes(Set.of(new SortableEntry("rank", "encoded-10"))).build();
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("rank", "missing")).build();
        var reference = search.continueAfter(source).getLastHit();
        assertEquals(Map.of("rank", "encoded-10"), reference.getIndexValues());
        assertEquals(0, Document.createSortComparator(search).compare(source.deserializeDocument(), reference));
    }

    @Test
    void mixedNumericAndTextWildcardValuesKeepOriginalReductionOrder() {
        Map<Entry, List<Path>> entries = new LinkedHashMap<>();
        entries.put(new Entry(EntryType.NUMERIC, "2"), List.of(new Path("items/a"), new Path("secondary/x")));
        entries.put(new Entry(EntryType.NUMERIC, "10"), List.of(new Path("items/b")));
        entries.put(new Entry(EntryType.TEXT, "15"), List.of(new Path("items/c")));
        entries.put(new Entry(EntryType.TEXT, "secret".repeat(1000)), List.of(new Path("$metadata/private")));
        var source = new SerializedDocument(Document.builder().id("one").collection("collection").type("Example")
                .entries(entries).summary(() -> null).build());
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).sorting(List.of("items/*", "items/b", "secondary/*", "-secondary/*")).build();
        var reference = search.continueAfter(source).getLastHit();
        assertEquals(new Entry(EntryType.TEXT, "15"), reference.getSortValues().get("items/*"));
        assertEquals(new Entry(EntryType.NUMERIC, "10"), reference.getSortValues().get("items/b"));
        assertFalse(JsonUtils.asJson(reference).contains("secret"));
        assertEquals(4, reference.getSortValues().size());
        assertEquals(0, Document.createSortComparator(search).compare(source.deserializeDocument(), reference));
    }

    @Test
    void excludedMetadataDoesNotEnterWildcardSortKeys() {
        var entry = new Entry(EntryType.NUMERIC, "10");
        var source = new SerializedDocument(Document.builder().id("one").collection("collection").type("Example")
                .entries(Map.of(entry, List.of(new Path("rank"), new Path("$metadata/$searchExcluded/private"))))
                .summary(() -> null).build());
        var reference = DocumentReference.from(source, List.of("**"), false);
        assertEquals(Map.of("**", entry), reference.getSortValues());
        assertFalse(JsonUtils.asJson(reference).contains("$metadata"));
    }

    @Test
    void projectedCollectionSortRetainsItsCapturedExtremum() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build()).collectionValueSorting(true)
                .sorting(List.of(SearchValue.max("items").sortPath())).pathFilters(List.of("public")).build();
        var original = document("one", 10, true);
        var page = SearchDocumentsResult.from(search, java.util.stream.Stream.of(original));
        assertEquals(search.continueAfter(original).getLastHit(), search.continueAfter(page).getLastHit());
        assertTrue(page.lastMatch().deserializeDocument().getEntries().isEmpty());
    }

    @Test
    void parallelInputStillCapturesTheLastHitInEncounterOrder() {
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("rank")).pathFilters(List.of("public")).build();
        var page = SearchDocumentsResult.from(search, java.util.stream.IntStream.range(0, 1000).parallel()
                .mapToObj(i -> document(Integer.toString(i), i, false)));
        assertEquals("999", page.lastMatch().getId());
        assertEquals(page.lastMatch().getId(), page.getLastHit().getId());
        assertEquals(new Entry(EntryType.NUMERIC, "999"), page.getLastHit().getSortValues().get("rank"));
    }

    @Test
    void projectionPreservesAuthoritativeOuterIndexesForLegacyClients() {
        var original = document("one", 10, true).toBuilder()
                .indexes(Set.of(new SortableEntry("rank", "outer-value")))
                .document(() -> document("one", 10, true).deserializeDocument()).build();
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("collection").build())
                .sorting(List.of("rank")).pathFilters(List.of("public")).build();
        var page = SearchDocumentsResult.from(search, java.util.stream.Stream.of(original));
        assertEquals(original.getIndexes(), page.lastMatch().getIndexes());
        assertEquals("outer-value", page.getLastHit().getIndexValues().get("rank"));
    }

    @Test
    void sqlIndexKeysUseNormalizedPathsWhileJavaKeysKeepTheRequestedCriterion() {
        var source = document("one", 10, true).toBuilder()
                .indexes(Set.of(new SortableEntry("address/city", "city"))).build();
        for (String path : List.of("address.city", "address/city")) {
            var reference = DocumentReference.from(source, List.of(path), false);
            assertEquals(Map.of("address/city", "city"), reference.getIndexValues());
        }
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
