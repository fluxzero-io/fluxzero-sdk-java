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

import io.fluxzero.sdk.common.ClientUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelTest {

    @Test
    void liveModelGraphsAreUnboundedByDefault() {
        assertEquals(-1, Graph.Options.DEFAULT.maxDepth());
        assertEquals(-1, Graph.Options.DEFAULT.maxModels());
        assertDoesNotThrow(() -> new Graph.Options(
                Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertThrows(IllegalArgumentException.class,
                     () -> new Graph.Options(-2, 1));
        assertThrows(IllegalArgumentException.class,
                     () -> new Graph.Options(1, 0));
    }

    @Test
    void keepsReferenceOnlyDocumentsInTheirResolvedCollection() {
        EntityMetadata metadata = EntityMetadata.validate(
                ReferenceOnlyDocumentModel.class);
        SearchParameters search = ClientUtils.getSearchParameters(
                ReferenceOnlyDocumentModel.class);

        assertTrue(metadata.rootConfiguration().orElseThrow().directDocument());
        assertFalse(metadata.rootConfiguration().orElseThrow().publicDocument());
        assertEquals("$modelGraphComponents/ReferenceOnlyDocumentModel",
                     metadata.modelDocumentCollection().orElseThrow());
        assertEquals("$modelGraphComponents/billingReferenceOnlyDocumentModel",
                     metadata.modelDocumentCollection("billing").orElseThrow());
        assertFalse(search.isSearchable());
        assertEquals("$modelGraphComponents/ReferenceOnlyDocumentModel", search.getCollection());
        assertEquals("private-models",
                     EntityMetadata.validate(PrivateDocumentWithConfiguredCollection.class)
                             .modelDocumentCollection().orElseThrow());
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    private record ReferenceOnlyDocumentModel(@EntityId String id) {
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "private-models"))
    private record PrivateDocumentWithConfiguredCollection(
            @EntityId String id) {
    }
}
