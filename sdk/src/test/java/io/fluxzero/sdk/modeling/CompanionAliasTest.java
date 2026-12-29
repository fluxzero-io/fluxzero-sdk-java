/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompanionAliasTest {
    enum Read { MODEL, CURRENT_MODEL, GRAPH, CURRENT_GRAPH, GRAPH_IDENTITY }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalEventReadStaysAbsentAfterNestedCompanionCreation(boolean async) {
        Object observer = new Object() {
            @HandleEvent void observe(CreateProject event) {
                Fluxzero.sendCommandAndWait(new CreateDetails(event.projectId(), "later"));
                assertNull(read(event.projectId(), Read.MODEL));
                assertNull(read(event.projectId(), Read.GRAPH));
                assertNotNull(read(event.projectId(), Read.CURRENT_MODEL));
                assertNotNull(read(event.projectId(), Read.CURRENT_GRAPH));
            }
        };
        (async ? TestFixture.createAsync(observer) : TestFixture.create(observer))
                .whenCommand(new CreateProject(new ProjectId("event")))
                .expectSuccessfulResult().expectNoErrors();
    }

    private static Object read(Object id, Read read) {
        return switch (read) {
            case MODEL -> Fluxzero.loadModel(id, Details.class).get();
            case CURRENT_MODEL -> Fluxzero.get().modelRepository().loadCurrent(id, Details.class).get();
            case GRAPH -> Fluxzero.loadGraph(id, Details.class).get();
            case CURRENT_GRAPH -> Fluxzero.loadCurrentGraph(id, Details.class).get();
            case GRAPH_IDENTITY -> {
                var graph = Fluxzero.loadGraph(id, Details.class);
                assertNotNull(graph.id());
                yield graph.get();
            }
        };
    }

    static final class ProjectId extends Id<Project> {
        ProjectId(String value) { super(value, "project-"); }
    }
    @Model(searchable = false) record Project(@EntityId ProjectId projectId) {}
    @Model(searchable = false) record Details(@EntityId(prefix = "details-") @Parent(pathInParent = "details") ProjectId projectId,
                          @Alias String alias) {}
    record CreateProject(ProjectId projectId) {
        @Apply Project create() { return new Project(projectId); }
    }
    record CreateDetails(ProjectId projectId, String alias) {
        @Apply Details create() { return new Details(projectId, alias); }
    }
}
