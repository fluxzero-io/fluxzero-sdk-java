/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.common.api.modeling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.serialization.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelMetricsTest {

    @Test
    void sampleKeepsTheExactCountAndTheFirstDistinctValues() {
        ModelMetricSample sample = new ModelMetricSample();
        sample.add(null);
        ids(40).forEach(sample::add);
        ids(40).forEach(sample::add);

        assertEquals(40, sample.count());
        assertEquals(ids(ModelMetricSample.MAX_VALUES), sample.values());
        assertEquals(ids(ModelMetricSample.MAX_VALUES), ModelMetricSample.of(ids(40)));
        assertEquals(List.of("a", "b"), ModelMetricSample.of(List.of("a", "b", "a")));
        assertEquals(List.of(), ModelMetricSample.of((String) null));
        assertEquals(List.of(), ModelMetricSample.of((List<String>) null));
    }

    @Test
    void eventReadNamesTheRequestedModels() {
        var metric = new GetModelEvents(
                List.of(new ModelEventStreamRequest("order-1", -1L, 10), new ModelEventStreamRequest("order-2", 3L, 0)),
                ModelReadBoundary.current(), 0L).toMetric();

        assertEquals(2, metric.getStreamCount());
        assertEquals(List.of("order-1", "order-2"), metric.getModelIds());
        assertEquals(1, metric.getHeadOnlyCount());

        var large = new GetModelEvents(
                ids(40).stream().map(id -> new ModelEventStreamRequest(id, -1L, 1)).toList(),
                ModelReadBoundary.current(), 0L).toMetric();
        assertEquals(40, large.getStreamCount());
        assertEquals(ids(ModelMetricSample.MAX_VALUES), large.getModelIds());

        var reconstruction = new GetModelReconstruction("order-1", ModelReadBoundary.current(), 10, 0L, false).toMetric();
        assertEquals(1, reconstruction.getStreamCount());
        assertEquals(List.of("order-1"), reconstruction.getModelIds());
    }

    @Test
    void eventResultNamesTheReturnedModelTypes() {
        var metric = new GetModelEventsResult(1L, 7L, List.of(), List.of(
                new ModelEventStream("order-1", new ModelHeadState("order-1", "Order", 1L, 5L, true, false), List.of()),
                new ModelEventStream("order-2", new ModelHeadState("order-2", "Order", 1L, 6L, true, false), List.of()),
                new ModelEventStream("user-1", new ModelHeadState("user-1", "User", 1L, 7L, true, false), List.of()),
                new ModelEventStream("missing", null, List.of()))).toMetric();

        assertEquals(4, metric.getStreamCount());
        assertEquals(2, metric.getModelTypeCount());
        assertEquals(List.of("Order", "User"), metric.getModelTypes());
    }

    @Test
    void graphReadNamesItsRootsAndPeriod() {
        var metric = GetModelGraph.ancestors(
                List.of("line-1", "line-2"), ModelReadBoundary.at(9L), -1, -1, 0, 0L).toMetric();

        assertEquals(2, metric.getRootCount());
        assertEquals(List.of("line-1", "line-2"), metric.getModelIds());
        assertEquals(GetModelGraph.TraversalDirection.ANCESTORS, metric.getDirection());
        assertNull(metric.getSinceStateIndex());

        var period = new GetModelGraph(
                List.of("line-1"), ModelReadBoundary.at(9L), -1, -1, 0, 0L,
                GetModelGraph.TraversalDirection.ANCESTORS, false, false, null, 4L).toMetric();
        assertEquals(4L, period.getSinceStateIndex());
    }

    @Test
    void commitNamesTheModelsItReadsAndChanges() {
        List<ModelCommitStep> substeps = new ArrayList<>();
        substeps.add(step(target("order-1", "Order"), target("line-1", "OrderLine")));
        substeps.add(step(target("order-1", "Order")));
        var metric = new CommitModels("commit-1", 4L, List.of("order-1", "customer-1"), substeps,
                                      ModelConflictPolicy.RETRY, Guarantee.STORED, false).toMetric();

        assertEquals(2, metric.getReadModelCount());
        assertEquals(List.of("order-1", "customer-1"), metric.getReadModelIds());
        assertEquals(3, metric.getTargetCount());
        assertEquals(2, metric.getTargetModelCount());
        assertEquals(List.of("order-1", "line-1"), metric.getTargetModelIds());
        assertEquals(List.of("Order", "OrderLine"), metric.getTargetModelTypes());
    }

    @Test
    void largeCommitReportsEveryChangedModelButNamesOnlyTheFirst() {
        ModelCommitTarget[] targets = ids(1_000).stream().map(id -> target(id, "Order")).toArray(ModelCommitTarget[]::new);
        var metric = new CommitModels("commit-1", 4L, ids(1_000), List.of(step(targets)),
                                      ModelConflictPolicy.RETRY, Guarantee.STORED, false).toMetric();

        assertEquals(1_000, metric.getReadModelCount());
        assertEquals(ids(ModelMetricSample.MAX_VALUES), metric.getReadModelIds());
        assertEquals(1_000, metric.getTargetModelCount());
        assertEquals(ids(ModelMetricSample.MAX_VALUES), metric.getTargetModelIds());
        assertEquals(List.of("Order"), metric.getTargetModelTypes());
    }

    @Test
    void commitResultNamesTheConflictingModels() {
        var metric = new CommitModelsResult(
                1L, "commit-1", List.of(),
                List.of(new ModelCommitConflict("order-1", 8L, -1L), new ModelCommitConflict("order-2", 9L, -1L)),
                true, false, null, null).toMetric();

        assertEquals(2, metric.getConflictCount());
        assertEquals(List.of("order-1", "order-2"), metric.getConflictModelIds());
    }

    @Test
    void trackedUpdatesNameTheChangedModels() {
        var metric = new TrackModelUpdatesResult(1L, 6L, 6L, 6L, List.of(
                update(5L, "order-1", "line-1"), update(6L, "order-1"))).toMetric();

        assertEquals(2, metric.getUpdateCount());
        assertEquals(3, metric.getTargetCount());
        assertEquals(2, metric.getModelCount());
        assertEquals(List.of("order-1", "line-1"), metric.getModelIds());
    }

    @Test
    void deletionAndChangeMetricsNameTheirModels() throws Exception {
        assertEquals("order-1", DeleteModel.builder().deletionId("deletion-1").modelId("order-1")
                .cascade(ModelDeletionCascade.NONE).build().toMetric().getModelId());
        assertEquals("order-1", new PlanModelDeletion("order-1", ModelDeletionCascade.DESCENDANTS)
                .toMetric().getModelId());

        var change = new GetModelChangeResult(1L, "commit-1", 0, 5L, null, List.of(
                new ModelChangeTarget("order-1", "Order"), new ModelChangeTarget("line-1", "OrderLine"))).toMetric();
        assertEquals(2, change.getTargetCount());
        assertEquals(List.of("order-1", "line-1"), change.getModelIds());
        assertEquals(List.of("Order", "OrderLine"), change.getModelTypes());

        String json = JsonUtils.writer.writeValueAsString(change);
        assertTrue(json.contains("\"modelIds\":[\"order-1\",\"line-1\"]"), json);
        assertFalse(json.contains("commit-1"), json);
    }

    @Test
    void metricsWithoutModelIdentifiersKeepCountsAndTypes() throws Exception {
        var commit = new CommitModels(
                "commit-1", 4L, List.of("order-1"), List.of(step(target("order-1", "Order"),
                                                                 target("line-1", "OrderLine"))),
                ModelConflictPolicy.RETRY, Guarantee.STORED, false).toMetric();
        var anonymous = commit.withoutModelIdentifiers();
        assertNull(anonymous.getReadModelIds());
        assertNull(anonymous.getTargetModelIds());
        assertEquals(commit.getReadModelCount(), anonymous.getReadModelCount());
        assertEquals(2, anonymous.getTargetModelCount());
        assertEquals(List.of("Order", "OrderLine"), anonymous.getTargetModelTypes());

        var tracked = new TrackModelUpdatesResult(1L, 6L, 6L, 6L, List.of(update(5L, "order-1", "line-1")))
                .toMetric().withoutModelIdentifiers();
        assertNull(tracked.getModelIds());
        assertEquals(2, tracked.getModelCount());

        List<ModelIdentifierMetric> named = List.of(
                commit, tracked,
                DeleteModel.builder().deletionId("deletion-1").modelId("order-1")
                        .cascade(ModelDeletionCascade.NONE).build().toMetric(),
                new PlanModelDeletion("order-1", ModelDeletionCascade.DESCENDANTS).toMetric(),
                new GetModelChangeResult(1L, "commit-1", 0, 5L, null, List.of(
                        new ModelChangeTarget("order-1", "Order"), new ModelChangeTarget("line-1", "OrderLine")))
                        .toMetric());
        for (ModelIdentifierMetric metric : named) {
            String json = JsonUtils.writer.writeValueAsString(metric.withoutModelIdentifiers());
            assertFalse(json.contains("order-1") || json.contains("line-1"), json);
        }
    }

    private static List<String> ids(int count) {
        return IntStream.range(0, count).mapToObj(i -> "model-" + i).toList();
    }

    private static ModelCommitTarget target(String modelId, String modelType) {
        return ModelCommitTarget.builder().modelId(modelId).modelType(modelType).updateState(true)
                .relationships(List.of()).build();
    }

    private static ModelCommitStep step(ModelCommitTarget... targets) {
        return ModelCommitStep.builder().targets(List.of(targets)).build();
    }

    private static ModelUpdate update(long stateIndex, String... modelIds) {
        return new ModelUpdate(ModelUpdateKind.COMMIT, "commit-" + stateIndex, 0, stateIndex, null,
                               List.of(modelIds).stream().map(id -> new ModelCommitTargetResult(id, 1L, true)).toList());
    }
}
