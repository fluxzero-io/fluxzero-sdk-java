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

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Value;
import lombok.With;

/**
 * Lightweight membership of one shared event payload in one model stream.
 */
@Value
public class ModelEventMembership {
    long sequenceNumber;

    /**
     * Opaque namespace-wide boundary at which this membership was stored.
     */
    long stateIndex;

    /**
     * Exact state boundary read by the commit before this membership was produced.
     */
    long readStateIndex;
    String commitId;
    int substep;

    /**
     * State that the event gave this model, or {@code null} if it follows from applying the event to the model's
     * previous state. Only sent to clients that support it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @With
    ModelOutcome outcome;
}
