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
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PolymorphicParentIntegrationTest {

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void collectionsPreserveEachPolymorphicTypeOnReplay(boolean async) {
        var project = new ProjectId("same");
        var folder = new FolderId("same");
        (async ? TestFixture.createAsync() : TestFixture.create())
                .givenCommands(new CreateProject(project), new CreateFolder(folder),
                        new CreateMultiItem("multi", List.of(project, folder)))
                .whenExecuting(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("multi"));
                    var item = Fluxzero.loadModel("multi", MultiItem.class).get();
                    assertInstanceOf(ProjectId.class, item.parents().get(0));
                    assertInstanceOf(FolderId.class, item.parents().get(1));
                    assertEquals(List.of(item), Fluxzero.loadCurrentGraph(project).childModels("multiItems", MultiItem.class));
                    assertEquals(List.of(item), Fluxzero.loadCurrentGraph(folder).childModels("multiItems", MultiItem.class));
                }).expectSuccessfulResult().expectNoErrors();
    }
    @Model(searchable = false, cached = false)
    record MultiItem(@EntityId String itemId,
            @Parent(types = {Project.class, Folder.class}, pathInParent = "multiItems") List<Id<?>> parents) {}
    record CreateMultiItem(String itemId,
            @Parent(types = {Project.class, Folder.class}) List<Id<?>> parents) {
        @Apply MultiItem apply() { return new MultiItem(itemId, parents); }
    }

    @Model(searchable = true, name = "wire-project", cached = false, graphProjection = @io.fluxzero.sdk.modeling.GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC))
    record Project(@EntityId ProjectId id) { }
    @Model(searchable = false, name = "wire-folder", cached = false)
    record Folder(@EntityId FolderId id) { }
    record CreateProject(ProjectId id) {
        @Apply Project create() { return new Project(id); }
    }
    record CreateFolder(FolderId id) {
        @Apply Folder create() { return new Folder(id); }
    }
    static final class ProjectId extends Id<Project> {
        ProjectId(String id) { super(id, "wire-project-"); }
    }
    static final class FolderId extends Id<Folder> {
        FolderId(String id) { super(id, "wire-folder-"); }
    }
}
