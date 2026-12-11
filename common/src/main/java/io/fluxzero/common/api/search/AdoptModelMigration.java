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

package io.fluxzero.common.api.search;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Command;
import io.fluxzero.common.api.modeling.ModelIdentifierMetric;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.Value;
import lombok.experimental.NonFinal;

import java.beans.ConstructorProperties;

/**
 * Atomically adopts an application-verified staged Model document.
 * <p>
 * A {@code null} expected document index means that the production document was observed to be absent. Otherwise the
 * Runtime only adds the direct Model head while that exact production document version still exists. Adoption retains
 * the accepted normalized document in an invisible source collection until the first ordinary Model write. A later
 * migration pass can therefore stage and adopt a newer legacy boundary without exposing unadopted state to Graph
 * composition. The first ordinary Model write atomically removes that source, ends legacy-write coexistence and makes
 * the cutover forward-only.
 */
@EqualsAndHashCode(callSuper = true)
@Value
@NonFinal
public class AdoptModelMigration extends Command implements ModelIdentifierMetric {
    @NonNull String modelId;
    @NonNull String collection;
    Long expectedDocumentIndex;
    long expectedStateIndex;
    @NonNull Guarantee guarantee;

    @ConstructorProperties({"modelId", "collection", "expectedDocumentIndex",
            "expectedStateIndex", "guarantee"})
    public AdoptModelMigration(
            String modelId,
            String collection,
            Long expectedDocumentIndex,
            long expectedStateIndex,
            Guarantee guarantee) {
        if (expectedStateIndex < 0L) {
            throw new IllegalArgumentException(
                    "Expected migration state index must not be negative");
        }
        this.modelId = java.util.Objects.requireNonNull(modelId, "modelId");
        this.collection = java.util.Objects.requireNonNull(collection, "collection");
        this.expectedDocumentIndex = expectedDocumentIndex;
        this.expectedStateIndex = expectedStateIndex;
        this.guarantee = java.util.Objects.requireNonNull(guarantee, "guarantee");
    }

    @Override
    public String routingKey() {
        return modelId;
    }

    /** Internal source destination; older adoption requests share their production collection. */
    public String sourceCollection() { return collection; }

    /** This command is its own metric; without the Model identifier its other fields remain. */
    @Override
    public Object withoutModelIdentifiers() {
        return new Metric(collection, expectedDocumentIndex, expectedStateIndex, guarantee);
    }

    /** One Model migration adoption, without the Model it concerns. */
    public record Metric(String collection, Long expectedDocumentIndex, long expectedStateIndex,
                         Guarantee guarantee) {}
}
