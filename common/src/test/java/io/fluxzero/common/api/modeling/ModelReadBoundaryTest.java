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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.modeling.ModelRelationshipQueries;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelReadBoundaryTest {

    @Test
    void callersCannotMutateTheSharedIdentityKeySet() {
        assertThrows(UnsupportedOperationException.class,
                     () -> ModelEventMetadata.IDENTITY_KEYS.add(ModelEventMetadata.COMMIT_ID));
    }

    @Test
    void validatesOptionalCascadeReferencesWithoutAssumingAnEvaluationStepLimit() {
        assertEquals(List.of(), ModelEventMetadata.cascadeSubsteps(null));
        assertEquals(List.of(), ModelEventMetadata.cascadeSubsteps(Metadata.empty()));
        Metadata boundary = Metadata.of(ModelEventMetadata.COMMIT_ID, "cascade", ModelEventMetadata.SUBSTEP, 3);
        assertEquals(List.of(4, 20_001), ModelEventMetadata.cascadeSubsteps(
                boundary.with(ModelEventMetadata.CASCADE_SUBSTEPS, "4,20001")));
        for (String invalid : List.of("", "3", "2", "4,4", "5,4", "4,", "other", "2147483648",
                                      "4,".repeat(30_001))) {
            assertThrows(IllegalArgumentException.class, () -> ModelEventMetadata.cascadeSubsteps(
                    boundary.with(ModelEventMetadata.CASCADE_SUBSTEPS, invalid)), invalid);
        }
        assertThrows(IllegalArgumentException.class, () -> ModelEventMetadata.cascadeSubsteps(
                Metadata.of(ModelEventMetadata.CASCADE_SUBSTEPS, "4")));
    }

    /** Such changes precede or follow the event; its handlers see the state after the last of them. */
    @Test
    void anEventCanReportChangesOfOtherSubsteps() {
        Metadata boundary = Metadata.of(ModelEventMetadata.COMMIT_ID, "graphs", ModelEventMetadata.SUBSTEP, 3);
        assertEquals(List.of(3), ModelEventMetadata.changeSubsteps(boundary));
        Metadata reporting = boundary.with(ModelEventMetadata.CHANGE_SUBSTEPS, "0,2,5");
        assertEquals(List.of(0, 2, 3, 5), ModelEventMetadata.changeSubsteps(reporting));
        assertEquals(ModelReadBoundary.commit("graphs", 3), ModelEventMetadata.readBoundary(reporting));
        assertEquals(ModelReadBoundary.commit("graphs", 5),
                     ModelEventMetadata.readBoundary(reporting, MessageType.EVENT, 42L));
        for (String invalid : List.of("", "3", "2,2", "2,1", "-1", "2,", "other")) {
            assertThrows(IllegalArgumentException.class, () -> ModelEventMetadata.changeSubsteps(
                    boundary.with(ModelEventMetadata.CHANGE_SUBSTEPS, invalid)), invalid);
        }
    }

    @Test
    void readsOneValidatedCommitBoundaryFromEventMetadata() {
        assertEquals(
                ModelReadBoundary.commit("commit-1", 2),
                ModelEventMetadata.readBoundary(Metadata.of(
                        ModelEventMetadata.COMMIT_ID, "commit-1",
                        ModelEventMetadata.SUBSTEP, 2)));
        assertNull(ModelEventMetadata.readBoundary(Metadata.empty()));
        assertThrows(IllegalArgumentException.class, () -> ModelEventMetadata.readBoundary(Metadata.of(
                ModelEventMetadata.COMMIT_ID, "commit-1",
                ModelEventMetadata.SUBSTEP, "invalid")));
    }

    @Test
    void fallsBackToTheGlobalEventBoundaryForLegacyEvents() {
        assertEquals(
                ModelReadBoundary.eventOrCurrent(42L),
                ModelEventMetadata.readBoundary(
                        Metadata.empty(), MessageType.EVENT, 42L));
        assertEquals(
                ModelReadBoundary.commit("commit-1", 2),
                ModelEventMetadata.readBoundary(Metadata.of(
                        ModelEventMetadata.COMMIT_ID, "commit-1",
                        ModelEventMetadata.SUBSTEP, 2), MessageType.EVENT, 42L));
        assertNull(ModelEventMetadata.readBoundary(
                Metadata.empty(), MessageType.EVENT, null));
        assertNull(ModelEventMetadata.readBoundary(
                Metadata.empty(), MessageType.NOTIFICATION, 42L));
    }

    @Test
    void eventOrCurrentRetainsOrdinaryEventsAndResolvesMigratedEventsExactly() {
        ModelReadBoundary fallback = ModelReadBoundary.eventOrCurrent(42L);

        assertEquals(7L, ModelRelationshipQueries.resolveBoundary(
                fallback, true, () -> 7L, (commit, substep) -> null, event -> null));
        assertEquals(3L, ModelRelationshipQueries.resolveBoundary(
                fallback, true, () -> 7L, (commit, substep) -> null,
                event -> event == 42L ? 3L : null));
        assertFalse(ModelRelationshipQueries.resolveBoundaryWithEvidence(
                fallback, true, () -> 7L,
                (commit, substep) -> null, event -> null).exact());
        assertTrue(ModelRelationshipQueries.resolveBoundaryWithEvidence(
                fallback, true, () -> 7L,
                (commit, substep) -> null,
                event -> event == 42L ? 3L : null).exact());
        assertThrows(IllegalArgumentException.class, () ->
                ModelRelationshipQueries.resolveBoundary(
                        ModelReadBoundary.event(42L), true,
                        () -> 7L, (commit, substep) -> null, event -> null));
    }

    @Test
    void canonicalizesStorageRequestsWithoutDiscardingOpaqueIdentity() {
        ModelReadBoundary currentRequest = ModelReadBoundary.current().forRequest();
        assertFalse(currentRequest.historical());
        assertFalse(currentRequest.includeMessageBatch());
        assertSame(currentRequest, currentRequest.forRequest());

        ModelReadBoundary commit = ModelReadBoundary.commit("commit-1", 2);
        ModelReadBoundary resolved = commit.resolved(42L);
        assertEquals(42L, resolved.stateIndex());
        assertEquals(commit, resolved.forRequest());
    }

    @Test
    void anEventThatMayFallBackToCurrentStateKeepsTheStateItResolvedTo() {
        ModelReadBoundary resolved = ModelReadBoundary.eventOrCurrent(42L).resolved(7L);
        assertEquals(ModelReadBoundary.state(7L, false), resolved);
        assertEquals(ModelReadBoundary.state(7L, false), resolved.forRequest());
        assertEquals(ModelReadBoundary.state(7L, false).asBefore(), resolved.asBefore());

        ModelReadBoundary exact = ModelReadBoundary.event(42L);
        assertEquals(exact, exact.resolved(7L).forRequest());
    }

    @Test
    void retainsPendingValuesOnlyWhenResolutionExplicitlyRequestsThem() {
        assertFalse(ModelReadBoundary.current().resolved(42L).includeMessageBatch());
        ModelReadBoundary includingBatch = ModelReadBoundary.current().resolved(42L, true);
        assertTrue(includingBatch.includeMessageBatch());
        assertSame(includingBatch, includingBatch.resolved(42L, true));
    }
}
