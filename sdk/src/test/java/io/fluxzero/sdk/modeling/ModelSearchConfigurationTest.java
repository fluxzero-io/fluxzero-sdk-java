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

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModelSearchConfigurationTest {

    private Fluxzero application(String collection) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of("nodeCollection", collection)))
                .build(LocalClient.newInstance(null));
    }

    @org.junit.jupiter.api.Test
    void projectionCatalogIncludesConcreteAncestorsAndStoredAbstractContracts() {
        var roots = EntityMetadata.graphProjectionRoots(CatalogChild.class,
                java.util.List.of(CatalogParent.class, ConcreteCatalogParent.class, CatalogAncestor.class,
                        ConcreteCatalogAncestor.class, CatalogChild.class));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(CatalogParent.class, ConcreteCatalogAncestor.class),
                roots.stream().map(EntityMetadata.GraphProjectionRoot::modelType).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void duplicatePathsKeepCascadeAndLetSearchExclusionWin() {
        var relations = EntityMetadata.of(DuplicateBranch.class).parentRelationships(
                "child", new DuplicateBranch("child", "parent", "parent"));
        assertEquals(1, relations.size());
        org.junit.jupiter.api.Assertions.assertTrue(relations.getFirst().searchExcluded());
        org.junit.jupiter.api.Assertions.assertTrue(relations.getFirst().deleteOnParentDeletion());
    }

    @Model(searchable = true)
    record DuplicateBranch(@EntityId String id,
            @Parent(value = CatalogParent.class, pathInParent = "children", deleteOnParentDeletion = false) String first,
            @Parent(value = CatalogParent.class, pathInParent = "children", propagateSearch = false) String second) { }

    @Model(searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT))
    interface CatalogParent { @EntityId String id(); }
    @Model(searchable = true, searchSettings = @SearchSettings(includeDescendants = false),
            graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT))
    record ConcreteCatalogParent(@EntityId String id,
            @Parent(value = CatalogAncestor.class, pathInParent = "parents") String ancestor) implements CatalogParent { }
    @Model(searchable = true)
    interface CatalogAncestor { @EntityId String id(); }
    @Model(searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT))
    record ConcreteCatalogAncestor(@EntityId String id) implements CatalogAncestor { }
    @Model
    record CatalogChild(@EntityId String id, @Parent(value = CatalogParent.class, pathInParent = "children") String parent) { }
}
