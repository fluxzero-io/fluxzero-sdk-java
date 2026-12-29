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

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.IndexUtils;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Creation terminates Graph history without removing real deletion revisions or legacy Entity state. */
class GraphRevisionHistoryTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadlineMetadataRevisionsRemainDistinctFromBusinessVersions(boolean async) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Instant due = now.plusSeconds(3600);
        var fixture = async ? TestFixture.createAsync(DeadlineOwner.class, DeadlinePolicy.class)
                : TestFixture.create(DeadlineOwner.class, DeadlinePolicy.class);
        fixture.atFixedTime(now)
                .givenCommands(new SetDeadlinePolicy("policy", due), new SetDeadlineOwner("owner", "policy", 1),
                        new SetDeadlineOwner("owner", "policy", 2))
                .whenCommand(new SetDeadlinePolicy("policy", null))
                .expectNoErrors().expectOnlyActiveScheduledCommands()
                .expectThat(fc -> {
                    inspectDeadlineHistory(false, due);
                    fc.cache().clear();
                    inspectDeadlineHistory(false, due);
                }).andThen()
                .whenCommand(new SetDeadlinePolicy("policy", due))
                .expectNoErrors().expectOnlyActiveScheduledCommands("expire")
                .expectThat(fc -> {
                    inspectDeadlineHistory(true, due);
                    fc.cache().clear();
                    inspectDeadlineHistory(true, due);
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEarlierRevisionCanBeFoundByItsValueAndByItsTime(boolean async) {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        (async ? TestFixture.createAsync() : TestFixture.create()).atFixedTime(start)
                .given(fc -> Fluxzero.assertAndApply(new SetDeadlinePolicy("policy", null)))
                .given(fc -> Fluxzero.assertAndApply(new SetDeadlineOwner("owner", "policy", 1)))
                .givenElapsedTime(Duration.ofHours(2))
                .given(fc -> Fluxzero.assertAndApply(new SetDeadlineOwner("owner", "policy", 2)))
                .whenApplying(fc -> {
                    Graph<DeadlineOwner> owner = Fluxzero.loadModel("owner", DeadlineOwner.class);
                    assertTrue(owner.playBackToCondition(g -> g.isPresent() && g.get().version() == 9).isEmpty());
                    return List.of(
                            owner.playBackToCondition(g -> g.isPresent() && g.get().version() == 1).orElseThrow().get().version(),
                            owner.atStateIndex(IndexUtils.maxIndexFromMillis(start.plusSeconds(3600).toEpochMilli())).get().version(),
                            owner.get().version());
                })
                .expectResult(List.of(1, 1, 2));
    }

    @Test
    void aLazyGraphHasNoStateIndexBeforeItsFirstRead() {
        TestFixture.create().givenCommands(new SetDeadlinePolicy("policy", null))
                .given(fc -> Fluxzero.assertAndApply(new SetDeadlineOwner("owner", "policy", 1)))
                .whenExecuting(fc -> {
                    Graph<DeadlineOwner> owner = Fluxzero.loadGraph("owner", DeadlineOwner.class);
                    assertEquals(-1, owner.stateIndex());
                    assertEquals(1, owner.get().version());
                    assertTrue(owner.stateIndex() > 0);
                })
                .expectSuccessfulResult();
    }

    private void inspectDeadlineHistory(boolean restored, Instant due) {
        Graph<DeadlineOwner> graph = Fluxzero.loadGraph("owner", DeadlineOwner.class);
        var revisions = graph.revisions().toList();
        assertEquals(restored ? List.of(3L, 2L, 1L, 0L) : List.of(2L, 1L, 0L),
                revisions.stream().map(Graph::sequenceNumber).toList());
        assertEquals(restored ? List.of(2, 2, 2, 1) : List.of(2, 2, 1),
                revisions.stream().map(g -> g.get().version()).toList());
        assertEquals(List.of(2, 1), graph.revisions().filter(g -> g.hasChanged(DeadlineOwner::version))
                .map(g -> g.get().version()).toList());
        assertEquals(revisions.size(), revisions.stream().map(Graph::revisionStateIndex).distinct().count());
        Graph<DeadlineOwner> cancelled = restored ? graph.previous() : graph;
        assertTrue(cancelled.deadlines().isEmpty());
        assertEquals(due, cancelled.previous().deadlines().get("default").deadline());
        assertFalse(cancelled.hasChanged(DeadlineOwner::version));
        if (restored) {
            assertEquals(due, graph.deadlines().get("default").deadline());
            assertTrue(graph.atStateIndex(cancelled.revisionStateIndex()).deadlines().isEmpty());
        }
    }

    @Model record DeadlinePolicy(@EntityId String policyId, Instant due) {}
    @Model(snapshotPeriod = 1) record DeadlineOwner(
            @EntityId String ownerId, @Parent(DeadlinePolicy.class) String policyId, int version) {
        @Deadline Schedule expiration(DeadlinePolicy policy) {
            return policy.due() == null ? null : new Schedule("expire", policy.due());
        }
    }
    record SetDeadlinePolicy(String policyId, Instant due) {
        @Apply DeadlinePolicy apply(@Nullable DeadlinePolicy previous) { return new DeadlinePolicy(policyId, due); }
    }
    record SetDeadlineOwner(String ownerId, String policyId, int version) {
        @Apply DeadlineOwner apply(@Nullable DeadlineOwner previous) { return new DeadlineOwner(ownerId, policyId, version); }
    }
}
