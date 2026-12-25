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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.serialization.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SearchDocumentsMetricTest {
    @Test
    void metricOnlyChangesCursorContentsAndPreservesRequestTypeAndIdentity() {
        var request = search(100);
        var original = JsonUtils.valueToTree(request);
        var metric = request.toMetric();
        assertEquals(request.getClass(), metric.getClass());
        assertEquals(request.getRequestId(), metric.getRequestId());
        assertSame(request.getQuery(), metric.getQuery());
        ObjectNode expected = original.deepCopy();
        expected.set("lastHit", JsonUtils.valueToTree(Map.of("id", "last-id")));
        assertEquals(expected, JsonUtils.valueToTree(metric));
        assertEquals(original, JsonUtils.valueToTree(request));
        assertEquals(request, JsonUtils.fromJson(JsonUtils.asJson(request), JsonType.class));
        assertEquals(metric, JsonUtils.fromJson(JsonUtils.asJson(metric), JsonType.class));
    }

    @Test
    void metricSizeIsIndependentOfDocumentContentsWhileTransportRetainsThem() {
        var small = search(1024);
        var large = search(1024 * 1024);
        ObjectNode smallMetric = JsonUtils.valueToTree(small.toMetric());
        ObjectNode largeMetric = JsonUtils.valueToTree(large.toMetric());
        smallMetric.remove("requestId");
        largeMetric.remove("requestId");
        assertEquals(smallMetric, largeMetric);
        assertTrue(JsonUtils.asBytes(large.toMetric()).length < 1024);
        var decoded = (SearchDocuments) JsonUtils.fromJson(JsonUtils.asJson(large), JsonType.class);
        assertEquals(large.getLastHit(), decoded.getLastHit());
    }

    @Test
    void metricCopyCanClearItsLastHit() {
        var firstPage = search(0).toMetric().toBuilder().lastHit(null).build();
        assertFalse(JsonUtils.valueToTree(firstPage).has("lastHit"));
    }

    @Test
    void metricDoesNotEvaluateLazyDocumentContents() {
        var cursor = search(0).getLastHit().withData(() -> {
            throw new AssertionError("Metric must not read document bytes");
        });
        var request = search(0).toBuilder().lastHit(cursor).build();
        assertEquals(JsonUtils.valueToTree(Map.of("id", "last-id")),
                     JsonUtils.valueToTree(request.toMetric()).get("lastHit"));
    }

    @Test
    void firstPageAndOtherCollectionRequestsKeepTheirMetricRepresentation() {
        var request = search(0).toBuilder().lastHit(null).build();
        assertSame(request, request.toMetric());
        var wrapper = new CollectionSearchRequest(request);
        assertSame(wrapper, wrapper.toMetric());
        var stats = new CollectionSearchRequest(new GetDocumentStats(request.getQuery(), List.of("size"), List.of()));
        assertSame(stats, stats.toMetric());
    }

    @Test
    void allCollectionSearchEnvelopesKeepTypesAndCorrelationWhileReducingNestedCursors() {
        var search = search(1024);
        var model = new SearchModelDocuments(search, List.of(ModelRelationConstraint.builder()
                .direction(ModelRelationConstraint.RelationDirection.ANCESTOR).relatedModelId("parent").build()));
        var graph = new SearchModelGraphDocuments(search, List.of(), ModelGraphComposition.builder().build());
        var modelMetric = model.toMetric();
        var graphMetric = graph.toMetric();
        for (Request nested : List.of(search, model, graph)) {
            var wrapper = new CollectionSearchRequest(nested);
            var metric = wrapper.toMetric();
            assertEquals(wrapper.getClass(), metric.getClass());
            assertEquals(wrapper.getRequestId(), metric.getRequestId());
            assertEquals(nested.getClass(), metric.getSearch().getClass());
            assertEquals(nested.getRequestId(), metric.getSearch().getRequestId());
            ObjectNode expected = JsonUtils.valueToTree(wrapper);
            ObjectNode nestedSearch = (ObjectNode) expected.path("search");
            if (!(nested instanceof SearchDocuments)) nestedSearch = (ObjectNode) nestedSearch.path("search");
            nestedSearch.set("lastHit", JsonUtils.valueToTree(Map.of("id", "last-id")));
            assertEquals(expected, JsonUtils.valueToTree(metric));
            assertEquals(metric, JsonUtils.fromJson(JsonUtils.asJson(metric), JsonType.class));
            assertSame(nested, wrapper.getSearch());
        }
        assertEquals(modelMetric, model.toMetric());
        assertEquals(graphMetric, graph.toMetric());
        assertEquals(1, modelMetric.getRelatedModelCount());
        assertEquals(List.of("parent"), modelMetric.getRelatedModelIds());
        assertEquals(0, graphMetric.getRelatedModelCount());
        assertEquals(List.of(), graphMetric.getRelatedModelIds());
        assertFalse(search.getLastHit().getIndexes().isEmpty());
    }

    private static SearchDocuments search(int size) {
        var cursor = new SerializedDocument("last-id", 20L, 30L, "records",
                new Data<>(new byte[size], "document", 0, "application/json"), "summary",
                Set.of(new FacetEntry("category", "test")), Set.of(new SortableEntry("rank", "x".repeat(size))));
        return SearchDocuments.builder().query(SearchQuery.builder().collection("records").build())
                .sorting(List.of("rank")).collectionValueSorting(true).maxSize(50).skip(2)
                .pathFilters(List.of("name")).documentIds(List.of("last-id", "next-id")).lastHit(cursor).build();
    }

    @Test
    void wholeRequestMetricsCanLeaveOutModelIdentifiers() {
        var model = new SearchModelDocuments(search(0), List.of(ModelRelationConstraint.builder()
                .direction(ModelRelationConstraint.RelationDirection.ANCESTOR).relatedModelId("parent").build()));
        var enveloped = new CollectionSearchRequest(model).toMetric();
        assertTrue(JsonUtils.asJson(enveloped).contains("\"parent\""));
        var anonymous = enveloped.withoutModelIdentifiers();
        assertEquals(model.toMetric().withoutModelIdentifiers(), anonymous);
        assertFalse(JsonUtils.asJson(anonymous).contains("\"parent\""));

        var plain = new CollectionSearchRequest(search(0).toBuilder().lastHit(null).build());
        assertSame(plain, plain.withoutModelIdentifiers());

        assertFalse(JsonUtils.asJson(new GetModelMigration("order-1", "orders").withoutModelIdentifiers())
                            .contains("order-1"));
        assertFalse(JsonUtils.asJson(new AdoptModelMigration(
                "order-1", "orders", null, 4L, io.fluxzero.common.Guarantee.STORED).withoutModelIdentifiers())
                            .contains("order-1"));
        var await = new io.fluxzero.common.api.modeling.AwaitModelGraphProjection("orders", 4L, List.of("order-1"));
        assertEquals(new io.fluxzero.common.api.modeling.AwaitModelGraphProjection.Metric("orders", 4L, 4L, 1),
                     await.withoutModelIdentifiers());
    }

    @Test
    void documentReadsGraphRewritesAndSnapshotSearchesCanLeaveOutModelIdentifiers() {
        assertEquals(new GetDocument.Metric("orders", true, true, false, false),
                     new GetDocument("order-1", "orders", true, true).withoutModelIdentifiers());
        assertEquals(new GetDocument.Metric("orders", false, false, false, false),
                     new GetDocument("order-1", "orders").withoutModelIdentifiers());

        var graphDocument = new SerializedDocument("order-1", 20L, 30L, "orders",
                new Data<>(new byte[0], "document", 0, "application/json"), "summary", Set.of(), Set.of());
        var rewrite = new RewriteModelGraphDocument(graphDocument, "manifest", io.fluxzero.common.Guarantee.STORED);
        assertTrue(JsonUtils.asJson(rewrite).contains("order-1"));
        assertEquals(new RewriteModelGraphDocument.Metric("orders", io.fluxzero.common.Guarantee.STORED),
                     rewrite.withoutModelIdentifiers());

        var snapshots = SearchDocuments.builder().query(SearchQuery.builder()
                        .collection(io.fluxzero.common.api.modeling.ModelSnapshotMutation.COLLECTION)
                        .constraint(io.fluxzero.common.api.search.constraints.FacetConstraint.matchFacet(
                                io.fluxzero.common.api.modeling.ModelSnapshotMutation.MODEL_ID_FACET, "order-1"))
                        .build())
                .sorting(List.of("sequenceNumber")).maxSize(1).build();
        assertTrue(JsonUtils.asJson(snapshots.toMetric()).contains("order-1"));
        assertFalse(JsonUtils.asJson(snapshots.toMetric().withoutModelIdentifiers()).contains("order-1"));
        assertFalse(JsonUtils.asJson(new CollectionSearchRequest(snapshots).toMetric().withoutModelIdentifiers())
                            .contains("order-1"));

        var plain = search(0).toBuilder().lastHit(null).build();
        assertSame(plain, plain.withoutModelIdentifiers());
    }
}
