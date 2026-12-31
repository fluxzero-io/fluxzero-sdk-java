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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.Guarantee;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModelCommitValidatorTest {

    @Test
    void liveMigrationRoundTripsWithoutChangingLegacyStagingOrReadDependencies() {
        CommitModels legacy = existingEventCommit("event-1", "event-1", 42L);
        var live = new CommitModelsWithLiveMigrationDocuments(
                new CommitModelsWithAliasReads(legacy, List.of("order-1")));
        assertTrue(legacy.stagesMigrationDocuments());
        assertTrue(live.isMigration());
        assertFalse(live.stagesMigrationDocuments());
        assertDoesNotThrow(() -> ModelCommitValidator.validate(live));
        var decoded = (CommitModels) io.fluxzero.common.serialization.JsonUtils.fromJson(
                io.fluxzero.common.serialization.JsonUtils.asJson(live), io.fluxzero.common.api.JsonType.class);
        assertEquals(live, decoded);
        assertFalse(decoded.stagesMigrationDocuments());
        assertEquals(List.of("order-1"), decoded.getReadAliasIds());
        assertFalse(live.withDeadlineUpdates(List.of()).stagesMigrationDocuments());
        var oldDecoded = (CommitModels) io.fluxzero.common.serialization.JsonUtils.fromJson(
                io.fluxzero.common.serialization.JsonUtils.asJson(legacy), io.fluxzero.common.api.JsonType.class);
        assertTrue(oldDecoded.stagesMigrationDocuments());
        assertThrows(IllegalArgumentException.class, () -> new CommitModelsWithLiveMigrationDocuments(publishedCommit(-1L)));
        assertThrows(IllegalArgumentException.class, () -> new CommitModelsWithLiveMigrationDocuments(
                new CommitModelsWithIdentityReads(legacy, List.of(new ModelAliasObservation("alias", "order-1")))));
    }

    @Test
    void liveMigrationPreservesSourceIdentityAndNoPublicationValidation() {
        var live = new CommitModelsWithLiveMigrationDocuments(existingEventCommit("event-1", "event-1", 42L));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(live));
        var invalid = new CommitModelsWithLiveMigrationDocuments(existingEventCommit("different", "event-1", 42L));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(invalid));
        live.getSubsteps().getFirst().getEvent().setIndex(null);
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(live));
    }

    @Test
    void acceptsSimplePublishedCreateAndUpdate() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(publishedCommit(-1L)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(publishedCommit(42L)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(publishedCommit(null)));
    }

    @Test
    void aliasReadsRequireCanonicalLookupHeadsAndUniqueKeys() {
        CommitModels base = publishedCommit(-1L);
        String id = base.getReadModelIds().getFirst();
        assertDoesNotThrow(() -> ModelCommitValidator.validate(new CommitModelsWithAliasReads(base, List.of(id))));
        assertThrows(IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(new CommitModelsWithAliasReads(base, List.of("missing"))));
        assertThrows(IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(new CommitModelsWithAliasReads(base, List.of(id, id))));
        assertThrows(IllegalArgumentException.class, () -> new CommitModelsWithAliasReads(base, List.of()));
    }

    @Test
    void identityObservationsRequireCanonicalHeadsAndUniqueNonEmptyAliases() {
        CommitModels base = publishedCommit(-1L);
        String id = base.getReadModelIds().getFirst();
        assertDoesNotThrow(() -> ModelCommitValidator.validate(new CommitModelsWithIdentityReads(base,
                List.of(new ModelAliasObservation("email", id), new ModelAliasObservation("missing", null)))));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(
                new CommitModelsWithIdentityReads(base, List.of(new ModelAliasObservation("email", "unread")))));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(
                new CommitModelsWithIdentityReads(base, List.of(new ModelAliasObservation(" ", null)))));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(
                new CommitModelsWithIdentityReads(base, List.of(new ModelAliasObservation("email", id),
                        new ModelAliasObservation("email", id)))));
    }

    @Test
    void rejectsMalformedSimplePublishedUpdate() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(publishedCommit(-2L)));
        CommitModels indexedEvent = publishedCommit(42L);
        indexedEvent.getSubsteps().getFirst().getEvent().setIndex(1L);
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(indexedEvent));
    }

    @Test
    void acceptsOneExistingGlobalEventWithoutRepublishingIt() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                existingEventCommit("event-1", "event-1", 42L)));
    }

    @Test
    void validatesExistingGlobalEventIdentityAndShape() {
        CommitModels republished = existingEventCommit("event-1", "event-1", 42L);
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(new CommitModels(
                        republished.getCommitId(), republished.getReadStateIndex(),
                        republished.getReadModelIds(),
                        List.of(republished.getSubsteps().getFirst().toBuilder()
                                        .publishEvent(true)
                                        .build()),
                        republished.getConflictPolicy(), republished.getGuarantee(), true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        existingEventCommit("other", "event-1", 42L)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        existingEventCommit("event-1", "event-1", -1L)));

        CommitModels multiple = existingEventCommit("event-1", "event-1", 42L);
        SerializedMessage second = new SerializedMessage(
                new Data<>(new byte[]{2}, "event", 0), Metadata.empty(), "event-1", 1L);
        second.setIndex(43L);
        CommitModels multipleSteps = new CommitModels(
                multiple.getCommitId(), multiple.getReadStateIndex(),
                multiple.getReadModelIds(),
                List.of(
                        multiple.getSubsteps().getFirst(),
                        ModelCommitStep.builder()
                                .event(second)
                                .targets(List.of(target("order-1")))
                                .build()),
                multiple.getConflictPolicy(), multiple.getGuarantee(), true);
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(multipleSteps));
    }

    @Test
    void acceptsOneCompleteStateOnlyTransition() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(commit(
                List.of("order-1"),
                ModelCommitTarget.builder()
                        .modelId("order-1")
                        .updateState(true)
                        .relationships(List.of())
                        .build())));
    }

    @Test
    void acceptsEventOnlyTransitionButRejectsEmptyNoOp() {
        ModelCommitTarget eventOnly = ModelCommitTarget.builder()
                .modelId("order-1")
                .updateState(false)
                .relationships(List.of())
                .build();
        CommitModels published = new CommitModels(
                "commit-1", -1L, List.of("order-1"),
                List.of(ModelCommitStep.builder()
                                .event(new SerializedMessage(
                                        new Data<>(new byte[]{1}, "event", 0), Metadata.empty(), "event-1", 1L))
                                .publishEvent(true)
                                .targets(List.of(eventOnly))
                                .build()),
                ModelConflictPolicy.ACCEPT, Guarantee.STORED, true);

        assertDoesNotThrow(() -> ModelCommitValidator.validate(published));
        assertThrows(IllegalArgumentException.class,
                     () -> ModelCommitValidator.validate(commit(List.of("order-1"), eventOnly)));
    }

    @Test
    void rejectsDuplicateReadsAndMalformedTargets() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(commit(
                        List.of("order-1", "order-1"),
                        target("order-1"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-2"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-1").toBuilder()
                                .relationships(List.of(
                                        ModelRelationship.builder()
                                                .parentId(" ")
                                                .build()))
                                .build())));
    }

    @Test
    void rejectsSnapshotsThatCannotBeReconstructed() {
        ModelCommitTarget invalid = target("order-1").toBuilder()
                .snapshot(new ModelSnapshotMutation(null, 0L, 10, 2, null))
                .build();

        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(commit(List.of("order-1"), invalid)));
    }

    @Test
    void acceptsNegativeSnapshotLimitsButRejectsZeroOnTheWire() {
        for (int maximum : new int[]{-1, -7, Integer.MIN_VALUE, 1, 2, 0}) {
            CommitModels base = publishedCommit(-1L);
            var step = base.getSubsteps().getFirst();
            var target = step.getTargets().getFirst().toBuilder()
                    .snapshot(new ModelSnapshotMutation(new Data<>(new byte[]{1}, "order", 0), 1L, 1, maximum, null))
                    .build();
            var request = new CommitModels(base.getCommitId(), base.getReadStateIndex(), base.getReadModelIds(),
                    List.of(step.toBuilder().targets(List.of(target)).build()), base.getConflictPolicy(),
                    base.getGuarantee(), true);
            if (maximum == 0) {
                assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(request));
            } else {
                assertDoesNotThrow(() -> ModelCommitValidator.validate(request));
            }
        }
    }

    @Test
    void outcomesRequireAStoredEventAndFollowTheDeletion() {
        var value = new ModelOutcome(new Data<>(new byte[]{1}, "order", 0));
        var deletion = new ModelOutcome(null);
        CommitModels base = publishedCommit(-1L);
        ModelCommitTarget update = base.getSubsteps().getFirst().getTargets().getFirst();
        ModelCommitTarget delete = update.toBuilder().delete(true).updateRelationships(true).build();
        for (ModelCommitTarget valid : List.of(update.toBuilder().outcome(value).build(),
                                               delete.toBuilder().outcome(deletion).build())) {
            assertDoesNotThrow(() -> ModelCommitValidator.validate(withTarget(base, valid)));
        }
        for (ModelCommitTarget invalid : List.of(
                update.toBuilder().outcome(deletion).build(), delete.toBuilder().outcome(value).build(),
                update.toBuilder().outcome(new ModelOutcome(new Data<>((byte[]) null, "order", 0))).build(),
                update.toBuilder().storeEvent(false).outcome(value).build(),
                update.toBuilder().updateState(false).outcome(value).build())) {
            assertThrows(IllegalArgumentException.class,
                         () -> ModelCommitValidator.validate(withTarget(base, invalid)));
        }
    }

    private static CommitModels withTarget(CommitModels base, ModelCommitTarget target) {
        return new CommitModels(base.getCommitId(), base.getReadStateIndex(), base.getReadModelIds(),
                List.of(base.getSubsteps().getFirst().toBuilder().targets(List.of(target)).build()),
                base.getConflictPolicy(), base.getGuarantee(), true);
    }

    @Test
    void validatesCompleteAliasReplacement() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(commit(
                List.of("order-1"),
                target("order-1").toBuilder()
                        .aliases(List.of("code-1", "code-2"))
                        .build())));
        assertThrows(IllegalArgumentException.class, () ->
                ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-1").toBuilder()
                                .aliases(List.of("code", "code"))
                                .build())));
        assertThrows(IllegalArgumentException.class, () ->
                ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-1").toBuilder()
                                .aliases(List.of(" "))
                                .build())));
        assertThrows(IllegalArgumentException.class, () ->
                ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-1").toBuilder()
                                .delete(true)
                                .updateRelationships(true)
                                .aliases(List.of("code"))
                                .build())));
    }

    @Test
    void acceptsCascadeDeletionButRejectsCascadeWithoutDeletion() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(commit(
                List.of("order-1"),
                target("order-1").toBuilder()
                        .delete(true)
                        .cascadeDelete(true)
                        .updateRelationships(true)
                        .build())));
        assertThrows(IllegalArgumentException.class, () ->
                ModelCommitValidator.validate(commit(
                        List.of("order-1"),
                        target("order-1").toBuilder()
                                .cascadeDelete(true)
                                .build())));
    }

    @Test
    void validatesRelationshipPeriods() {
        GetModelGraph ancestors = GetModelGraph.ancestors(
                List.of("child-1"), ModelReadBoundary.state(9L, false), 16, 10_000, 0, 0L);
        assertDoesNotThrow(() -> ModelCommitValidator.validate(ancestors.withSinceStateIndex(3L)));
        assertThrows(IllegalArgumentException.class,
                     () -> ModelCommitValidator.validate(ancestors.withSinceStateIndex(-1L)));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(GetModelGraph.ancestors(
                List.of("child-1"), ModelReadBoundary.state(9L, false).asBefore(), 16, 10_000, 0, 0L)
                .withSinceStateIndex(3L)));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(new GetModelGraph(
                "root-1", ModelReadBoundary.state(9L, false), 16, 10_000, 0, 0L, false).withSinceStateIndex(3L)));
    }

    @Test
    void validatesTemporalGraphBoundsAndBoundaries() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                new GetModelGraph(
                        "root-1", ModelReadBoundary.current(),
                        16, 10_000, 100, 0L, true)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                new GetModelGraph(
                        "root-1", ModelReadBoundary.current(),
                        -1, -1, 100, 0L, true)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                new GetModelGraph(
                        "root-1", ModelReadBoundary.current(), Integer.MAX_VALUE, Integer.MAX_VALUE,
                        100, 0L, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        new GetModelGraph(
                                "root-1", ModelReadBoundary.current(), -2, 10_000,
                                100, 0L, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        new GetModelGraph(
                                "root-1", ModelReadBoundary.current(), 16, -2,
                                100, 0L, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        GetModelGraph.ancestors(
                                List.of("child-1", "child-2"), ModelReadBoundary.current(),
                                1, 1, 100, 0L)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                GetModelGraph.ancestors(
                        List.of("child-1"), ModelReadBoundary.current(),
                        -1, -1, 0, 0L)));
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                GetModelGraph.ancestors(
                        List.of("child-1"), ModelReadBoundary.state(2L, false).asBefore(),
                        -1, -1, 0, 0L)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        GetModelGraph.ancestors(
                                List.of("child-1"), ModelReadBoundary.current(),
                                -2, -1, 0, 0L)));
    }

    @Test
    void validatesModelChangeBoundary() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                new GetModelChange("commit-1", 0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        new GetModelChange(" ", 0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        new GetModelChange("commit-1", -1)));
    }

    @Test
    void validatesDeletionBounds() {
        assertDoesNotThrow(() -> ModelCommitValidator.validate(
                new PlanModelDeletion("root-1", ModelDeletionCascade.NONE)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelCommitValidator.validate(
                        new PlanModelDeletion(
                                "root-1", ModelDeletionCascade.DESCENDANTS,
                                1_025, 100_000, 100)));
    }

    @Test
    void perReadStateIndicesMatchTheirReadsAndAreNeverOlderThanTheBoundary() {
        CommitModels valid = commit(List.of("model-1"), target("model-1"));
        valid.setReadModelStateIndices(List.of(4L));
        ModelCommitValidator.validate(valid);

        CommitModels wrongSize = commit(List.of("model-1"), target("model-1"));
        wrongSize.setReadModelStateIndices(List.of(4L, 5L));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(wrongSize));

        CommitModels olderThanBoundary = commit(List.of("model-1"), target("model-1"));
        olderThanBoundary.setReadModelStateIndices(List.of(-2L));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(olderThanBoundary));

        CommitModels withoutRelationshipReads = commit(List.of("model-1"), target("model-1"));
        withoutRelationshipReads.setReadRelationshipStateIndices(List.of(4L));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(withoutRelationshipReads));
    }

    @Test
    void derivedRequestsKeepThePerReadStateIndices() {
        CommitModels commit = commit(List.of("model-1"), target("model-1"));
        commit.setReadModelStateIndices(List.of(4L));
        assertEquals(List.of(4L), new CommitModelsWithDocumentProjections(commit).getReadModelStateIndices());
        assertEquals(List.of(4L), commit.withDeadlineUpdates(List.of()).getReadModelStateIndices());
    }

    private static CommitModels commit(
            List<String> readModelIds,
            ModelCommitTarget target) {
        return new CommitModels(
                "commit-1", -1L, readModelIds,
                List.of(ModelCommitStep.builder()
                                .targets(List.of(target))
                                .build()),
                ModelConflictPolicy.ACCEPT,
                Guarantee.STORED, true);
    }

    private static ModelCommitTarget target(String modelId) {
        return ModelCommitTarget.builder()
                .modelId(modelId)
                .updateState(true)
                .relationships(List.of())
                .build();
    }

    private static CommitModels publishedCommit(Long expectedSequenceNumber) {
        SerializedMessage event = new SerializedMessage(
                new Data<>(new byte[]{1}, "event", 0), Metadata.empty(), "event-1", 1L);
        ModelCommitTarget target = ModelCommitTarget.builder()
                .modelId("order-1")
                .modelType("order")
                .expectedSequenceNumber(expectedSequenceNumber)
                .storeEvent(true)
                .updateState(true)
                .relationships(List.of())
                .build();
        return new CommitModels(
                "commit-1", 42L, List.of("order-1"),
                List.of(ModelCommitStep.builder()
                                .event(event)
                                .publishEvent(true)
                                .targets(List.of(target))
                                .build()),
                ModelConflictPolicy.ACCEPT,
                Guarantee.STORED, true);
    }

    private static CommitModels existingEventCommit(
            String commitId, String messageId, long eventIndex) {
        SerializedMessage event = new SerializedMessage(
                new Data<>(new byte[]{1}, "event", 0), Metadata.empty(), messageId, 1L);
        event.setIndex(eventIndex);
        return new CommitModels(
                commitId, -1L, List.of("order-1"),
                List.of(ModelCommitStep.builder()
                                .event(event)
                                .targets(List.of(target("order-1").toBuilder()
                                                         .modelType("order")
                                                         .storeEvent(true)
                                                         .build()))
                                .build()),
                ModelConflictPolicy.ACCEPT, Guarantee.STORED, true, true);
    }
}
