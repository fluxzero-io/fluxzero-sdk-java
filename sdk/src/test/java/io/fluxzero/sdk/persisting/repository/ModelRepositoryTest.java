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

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.Alias;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelRepositoryTest {

    @AfterEach
    void clearFluxzero() {
        Fluxzero.instance.remove();
    }

    @Test
    void affixedModelStillFallsBackToAnUndecoratedAlias() {
        java.util.ArrayList<String> actualIds = new java.util.ArrayList<>();
        Entity<AffixedModel> missing = entity();
        Entity<AffixedModel> expected = entity();
        when(missing.isPresent()).thenReturn(false);
        when(expected.isPresent()).thenReturn(true);
        ModelRepository repository = new ModelRepository() {
            @Override
            public <T> Entity<T> load(String modelId, Class<T> modelType) {
                actualIds.add(modelId);
                @SuppressWarnings("unchecked")
                Entity<T> result = (Entity<T>) ("legacy-code".equals(modelId) ? expected : missing);
                return result;
            }
        };

        Entity<AffixedModel> result = repository.load((Object) "legacy-code", AffixedModel.class);

        assertSame(expected, result);
        assertEquals(java.util.List.of("move-model-legacy-code-state", "legacy-code", "legacy-code"), actualIds);
    }

    @Test
    void defaultFallbackDoesNotReinterpretAnUnrelatedPrimary() {
        Entity<AffixedModel> missing = entity();
        Entity<TestModel> parent = entity();
        when(parent.isPresent()).thenReturn(true);
        when(parent.id()).thenReturn("parent");
        org.mockito.Mockito.doReturn(TestModel.class).when(parent).type();
        java.util.ArrayList<Class<?>> requestedTypes = new java.util.ArrayList<>();
        ModelRepository repository = new ModelRepository() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> Entity<T> load(String id, Class<T> type) {
                requestedTypes.add(type);
                if (id.equals("parent")) {
                    assertSame(Object.class, type, "The parent must not be loaded as the companion");
                    return (Entity<T>) parent;
                }
                return (Entity<T>) missing;
            }
        };
        assertSame(missing, repository.load((Object) "parent", AffixedModel.class));
        assertSame(missing, repository.loadCurrent((Object) "parent", AffixedModel.class));
        assertEquals(java.util.List.of(AffixedModel.class, Object.class, AffixedModel.class, Object.class), requestedTypes);
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> entity() {
        return (Entity<T>) mock(Entity.class);
    }

    private record TestModel(String id) {
    }

    @Model(searchable = false)
    private record AffixedModel(
            @EntityId(prefix = "move-", postfix = "-state") AffixedId id,
            @Alias String code) {
    }

    private static class AffixedId extends Id<AffixedModel> {
        AffixedId(String id) {
            super(id, "model-");
        }
    }
}
