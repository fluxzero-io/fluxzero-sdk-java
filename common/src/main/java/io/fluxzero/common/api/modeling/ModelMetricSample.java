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

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Collects the distinct Model identifiers or Model types of one request or result for its operational metric.
 * <p>
 * A metric reports how many distinct values the operation involved and names at most {@link #MAX_VALUES} of them, in
 * the order in which the operation listed them. The count is exact; the sample keeps a metric small when one
 * operation touches many Models.
 */
public final class ModelMetricSample {

    /** Maximum number of identifiers or types a single metric field names. */
    public static final int MAX_VALUES = 16;

    private final Set<String> values = new LinkedHashSet<>();

    /** Returns the first {@link #MAX_VALUES} distinct non-null values in iteration order. */
    public static List<String> of(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        ModelMetricSample sample = new ModelMetricSample();
        for (String value : values) {
            sample.add(value);
            if (sample.values.size() == MAX_VALUES) {
                break;
            }
        }
        return sample.values();
    }

    /** Returns a sample of the single value, or an empty sample when it is absent. */
    public static List<String> of(String value) {
        return value == null ? List.of() : List.of(value);
    }

    /** Adds a value; null and repeated values are ignored. */
    public void add(String value) {
        if (value != null) {
            values.add(value);
        }
    }

    /** Returns the exact number of distinct values added. */
    public int count() {
        return values.size();
    }

    /** Returns the first {@link #MAX_VALUES} distinct values in the order in which they were added. */
    public List<String> values() {
        return values.size() <= MAX_VALUES
                ? List.copyOf(values) : values.stream().limit(MAX_VALUES).toList();
    }
}
