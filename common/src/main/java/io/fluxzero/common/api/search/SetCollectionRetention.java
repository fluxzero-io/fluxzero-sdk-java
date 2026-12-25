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

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Command;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.Value;

import java.util.List;

/**
 * Command to set how long documents are retained in a search collection. The last value set for a collection wins.
 * <p>
 * Documents become eligible for removal once their end timestamp is older than the retention time. Documents without an
 * end timestamp are never removed. For an audit trail, this sets the retention time of its partitions instead: these are
 * removed by start timestamp, including documents without an end timestamp.
 */
@EqualsAndHashCode(callSuper = true)
@Value
public class SetCollectionRetention extends Command {

    /**
     * The collection to configure.
     */
    @NonNull String collection;

    /**
     * The retention time in seconds, or {@code null} to retain documents indefinitely.
     */
    Long retentionTimeInSeconds;

    /**
     * The logical names of the event-sourced Models of which documents may be removed. Documents of other Models are
     * kept, as they may hold the state of the Model.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    List<String> modelTypes;

    /**
     * The guarantee to use when applying the retention time.
     */
    Guarantee guarantee;

    public List<String> getModelTypes() {
        return modelTypes == null ? List.of() : modelTypes;
    }

    /**
     * Uses the collection name as routing key to ensure consistent configuration.
     */
    @Override
    public String routingKey() {
        return collection;
    }
}
