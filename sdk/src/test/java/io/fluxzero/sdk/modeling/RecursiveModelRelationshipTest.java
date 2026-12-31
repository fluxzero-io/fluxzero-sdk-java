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
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RecursiveModelRelationshipTest {

    @Test
    void rejectsConcreteRecursiveCycleAtomically() {
        RecursiveFolderId root = new RecursiveFolderId("cycle-root");
        RecursiveFolderId child = new RecursiveFolderId("cycle-child");
        RecursiveFolderId grandchild = new RecursiveFolderId("cycle-grandchild");

        TestFixture.create()
                .givenCommands(
                        new CreateRecursiveFolder(root, null, "root"),
                        new CreateRecursiveFolder(child, root, "child"),
                        new CreateRecursiveFolder(grandchild, child, "grandchild"))
                .whenCommand(new MoveRecursiveFolder(root, grandchild))
                .expectExceptionalResult(IllegalCommandException.class)
                .expectNoEvents()
                .expectThat(fluxzero -> {
                    assertEquals(
                            new RecursiveFolder(root, null, "root"),
                            fluxzero.modelRepository().load(root).get());
                    assertEquals(
                            List.of(child, grandchild),
                            folderIds(fluxzero.modelRepository().loadGraph(root)
                                              .descendantModels(RecursiveFolder.class)));
                });
    }

    private static List<RecursiveFolderId> folderIds(List<RecursiveFolder> folders) {
        return folders.stream().map(RecursiveFolder::folderId).toList();
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, graphProjection = @GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC, collection = "recursiveFolderGraphs"))
    private record RecursiveFolder(
            @EntityId RecursiveFolderId folderId,
            @Parent(pathInParent = "children") RecursiveFolderId parentId,
            String name) {
    }

    private static final class RecursiveFolderId extends Id<RecursiveFolder> {
        private RecursiveFolderId(String id) {
            super(id);
        }
    }

    private record CreateRecursiveFolder(
            RecursiveFolderId folderId,
            RecursiveFolderId parentId,
            String name) {
        @Apply
        RecursiveFolder apply() {
            return new RecursiveFolder(folderId, parentId, name);
        }
    }

    private record MoveRecursiveFolder(
            RecursiveFolderId folderId,
            RecursiveFolderId parentId) {
        @Apply
        RecursiveFolder apply(RecursiveFolder current) {
            return new RecursiveFolder(current.folderId(), parentId, current.name());
        }
    }
}
