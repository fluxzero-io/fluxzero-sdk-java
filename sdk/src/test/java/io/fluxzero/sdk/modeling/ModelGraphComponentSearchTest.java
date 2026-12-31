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
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.fluxzero.common.api.search.constraints.MatchConstraint.match;

class ModelGraphComponentSearchTest {

    @Test
    void materializesNonSearchableRootFromPrivateComponents() {
        String rootId = "private-projection-root";
        String childId = "private-projection-child";

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(GraphProjectionCompletion.AWAIT))
                .givenCommands(
                        new CreatePrivateProjectionRoot(rootId),
                        new CreatePrivateProjectionChild(childId, rootId))
                .whenApplying(ignored -> List.of(
                        Fluxzero.search(PrivateProjectionRoot.class).fetchAll().isEmpty(),
                        privateProjectionChildIds(Fluxzero.searchGraph(PrivateProjectionRoot.class)
                                                          .fetchAll()),
                        privateProjectionChildIds(Fluxzero.searchGraph(PrivateProjectionRoot.class, true)
                                                          .fetchAll()),
                        Fluxzero.search(PrivateProjectionChild.class)
                                .whereParent(
                                        PrivateProjectionRoot.class,
                                        match(rootId, true, "id"))
                                .fetchAll().stream()
                                .map(PrivateProjectionChild::id).toList()))
                .expectResult(List.of(
                        false, List.of(childId), List.of(childId),
                        List.of(childId)));
    }

    private static List<String> privateProjectionChildIds(
            List<Graph<PrivateProjectionRoot>> graphs) {
        return graphs.getFirst().childModels("children", PrivateProjectionChild.class)
                .stream().map(PrivateProjectionChild::id).toList();
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, graphProjection = @io.fluxzero.sdk.modeling.GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC))
    private record SearchRoot(@EntityId SearchRootId searchRootId) {
    }

    private static final class SearchRootId extends Id<SearchRoot> {
        private SearchRootId(String id) {
            super(id, "component-search-root-");
        }
    }

    @Model(searchable = true, graphProjection = @io.fluxzero.sdk.modeling.GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC))
    private record PrivateProjectionRoot(@EntityId String id) {
    }

    private record CreatePrivateProjectionRoot(String id) {
        @Apply
        PrivateProjectionRoot apply() {
            return new PrivateProjectionRoot(id);
        }
    }

    @Model(searchable = false)
    private record PrivateProjectionChild(
            @EntityId String id,
            @Parent(value = PrivateProjectionRoot.class, pathInParent = "children")
            String rootId) {
    }

    private record CreatePrivateProjectionChild(String id, String rootId) {
        @Apply
        PrivateProjectionChild apply() {
            return new PrivateProjectionChild(id, rootId);
        }
    }

    @Model(searchable = false, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record PrivateChild(
            @EntityId PrivateChildId privateChildId,
            @Parent(pathInParent = "privateChildren") SearchRootId searchRootId,
            String status) {
    }

    private static final class PrivateChildId extends Id<PrivateChild> {
        private PrivateChildId(String id) {
            super(id, "private-child-");
        }
    }

    @Model(searchable = false)
    private record OtherPrivateChild(
            @EntityId OtherPrivateChildId otherPrivateChildId,
            @Parent(pathInParent = "otherPrivateChildren") SearchRootId searchRootId,
            String status) {
    }

    private static final class OtherPrivateChildId extends Id<OtherPrivateChild> {
        private OtherPrivateChildId(String id) {
            super(id, "other-private-child-");
        }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record SearchLeaf(
            @EntityId SearchLeafId searchLeafId,
            @Parent(pathInParent = "searchLeaves") PrivateChildId privateChildId) {
    }

    private static final class SearchLeafId extends Id<SearchLeaf> {
        private SearchLeafId(String id) {
            super(id, "component-search-leaf-");
        }
    }

    @Model(searchable = false)
    private record NoDocumentRoot(
            @EntityId NoDocumentRootId id) {
    }

    private static final class NoDocumentRootId extends Id<NoDocumentRoot> {
        private NoDocumentRootId(String id) {
            super(id, "no-document-root-");
        }
    }

    @Model(searchable = true)
    private record NoDocumentMiddle(
            @EntityId NoDocumentMiddleId id,
            @Parent(pathInParent = "middles") NoDocumentRootId rootId) {
    }

    private static final class NoDocumentMiddleId extends Id<NoDocumentMiddle> {
        private NoDocumentMiddleId(String id) {
            super(id, "no-document-middle-");
        }
    }

    @Model(searchable = false)
    private record NoDocumentLeaf(
            @EntityId NoDocumentLeafId id,
            @Parent(pathInParent = "leaves") NoDocumentMiddleId middleId) {
    }

    private static final class NoDocumentLeafId extends Id<NoDocumentLeaf> {
        private NoDocumentLeafId(String id) {
            super(id, "no-document-leaf-");
        }
    }
}
