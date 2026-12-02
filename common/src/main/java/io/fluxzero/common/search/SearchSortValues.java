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
 *
 */

package io.fluxzero.common.search;

import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.api.search.SearchValue;

import java.time.Instant;

/** Values used to order a document or its captured continuation position. */
public interface SearchSortValues {
    String getId();
    String getCollection();
    Instant getTimestamp();
    Instant getEnd();
    /** Selected scalar for a field sort; missing and JSON null values return null. */
    Entry getSortValue(FieldSort sort);

    /** A field selection with its matcher prepared once for the complete sort operation. */
    record FieldSort(String path, boolean descending, java.util.function.Predicate<Document.Path> predicate) {
        public FieldSort(String path, boolean descending) {
            this(path, descending, Document.Path.pathPredicate(path));
        }
        public String key() { return (descending ? "-" : "") + path; }
    }
    /** Selected collection extremum, using the collection value ordering. */
    String getCollectionSortValue(SearchValue selection);
}
