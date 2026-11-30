/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.serialization.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SearchDocumentsMetricTest {
    @Test
    void metricRetainsDiagnosticsWithoutReadingLazyCursorContent() throws Exception {
        var cursor = SerializedDocument.builder().id("last-id").collection("records").timestamp(20L).end(30L)
                .data(() -> { throw new AssertionError("Metric must not serialize cursor content"); })
                .summary("excluded summary").facets(Set.of()).indexes(Set.of()).build();
        var query = SearchQuery.builder().collection("records").build();
        var request = SearchDocuments.builder().query(query).sorting(List.of("-timestamp"))
                .collectionValueSorting(true).maxSize(50).skip(2).pathFilters(List.of("name"))
                .documentIds(List.of("last-id", "next-id")).lastHit(cursor).build();
        var metric = request.toMetric();
        assertEquals(request.getRequestId(), metric.getRequestId());
        assertSame(query, metric.getQuery());
        assertEquals(request.getSorting(), metric.getSorting());
        assertEquals(request.isCollectionValueSorting(), metric.isCollectionValueSorting());
        assertEquals(request.getMaxSize(), metric.getMaxSize());
        assertEquals(request.getSkip(), metric.getSkip());
        assertEquals(request.getPathFilters(), metric.getPathFilters());
        assertEquals(request.getDocumentIds(), metric.getDocumentIds());
        assertEquals(new SearchDocuments.CursorMetric("last-id", "records", 20L, 30L), metric.getLastHit());
        var json = JsonUtils.writer.valueToTree(metric);
        assertEquals(4, json.path("lastHit").size());
        assertFalse(json.path("lastHit").has("document"));
        assertSame(cursor, request.getLastHit());
        assertNotNull(JsonUtils.reader.readValue(JsonUtils.writer.writeValueAsBytes(metric), SearchDocuments.Metric.class));
    }

    @Test
    void metricSizeDoesNotGrowWithCursorButWireRequestRetainsItsFullContent() throws Exception {
        var small = searchWithPayload(1024);
        var large = searchWithPayload(10 * 1024 * 1024);
        var smallMetric = JsonUtils.writer.valueToTree(small.toMetric());
        var largeMetric = JsonUtils.writer.valueToTree(large.toMetric());
        ((com.fasterxml.jackson.databind.node.ObjectNode) smallMetric).remove("requestId");
        ((com.fasterxml.jackson.databind.node.ObjectNode) largeMetric).remove("requestId");
        assertEquals(smallMetric, largeMetric);
        assertTrue(JsonUtils.writer.writeValueAsBytes(large.toMetric()).length < 1024);
        var wire = JsonUtils.writer.writeValueAsBytes(large);
        var decoded = (SearchDocuments) JsonUtils.reader.readValue(wire, JsonType.class);
        assertArrayEquals(large.getLastHit().getDocument().getValue(), decoded.getLastHit().getDocument().getValue());
        assertEquals(large.getLastHit().getId(), decoded.getLastHit().getId());
        assertEquals(large.getQuery(), decoded.getQuery());
    }

    @Test
    void firstPageAndWrappedSearchesUseCompactMetrics() {
        assertNull(searchWithPayload(0).toBuilder().lastHit(null).build().toMetric().getLastHit());
        var request = searchWithPayload(1024 * 1024);
        var wrapper = new CollectionSearchRequest(request);
        var metric = assertInstanceOf(CollectionSearchRequest.Metric.class, wrapper.toMetric());
        assertEquals(request.getRequestId(), metric.getRequestId());
        assertEquals(request.toMetric(), metric.getSearch());
        assertEquals("SearchDocuments", JsonUtils.writer.valueToTree(metric).path("requestType").asText());
        assertSame(request, wrapper.getSearch());
        assertFalse(JsonUtils.writer.valueToTree(metric).path("search").path("lastHit").has("document"));
    }

    @Test
    void wrapperPreservesRequestsWithoutASeparateMetricRepresentation() {
        var query = SearchQuery.builder().collection("records").build();
        var wrapper = new CollectionSearchRequest(new GetDocumentStats(query, List.of("size"), List.of()));
        assertSame(wrapper, wrapper.toMetric());
    }

    @Test
    void wrapperUsesExistingModelSearchMetric() {
        var search = new SearchModelDocuments(searchWithPayload(1024), List.of(ModelRelationConstraint.builder()
                .direction(ModelRelationConstraint.RelationDirection.ANCESTOR).relatedModelId("parent").build()));
        var wrapper = new CollectionSearchRequest(search);
        var metric = assertInstanceOf(CollectionSearchRequest.Metric.class, wrapper.toMetric());
        assertEquals(search.toMetric(), metric.getSearch());
        assertEquals("SearchModelDocuments", JsonUtils.writer.valueToTree(metric).path("requestType").asText());
        assertEquals(search.getRequestId(), metric.getRequestId());
    }

    private static SearchDocuments searchWithPayload(int size) {
        var cursor = new SerializedDocument("last-id", 20L, 30L, "records",
                new Data<>(new byte[size], "Record", 0), "excluded summary", Set.of(), Set.of());
        return SearchDocuments.builder().query(SearchQuery.builder().collection("records").build())
                .lastHit(cursor).maxSize(50).build();
    }
}
