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

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.fluxzero.common.api.Data;
import lombok.Value;

/**
 * The state that one stored event gave a model, retained when that state depends on more than the event and the model's
 * own previous state. Reconstruction uses it instead of applying the event again, so it never depends on another model.
 * <p>
 * An outcome belongs to the membership of the event in the stream of that model. It is not part of the event and is
 * erased together with the model. A membership without an outcome is reconstructed by applying its event.
 */
@Value
public class ModelOutcome {
    /**
     * Serialized state after the event, or {@code null} if the event deleted the model.
     */
    Data<byte[]> value;

    /**
     * Returns the serialized state size without protocol framing.
     */
    @JsonIgnore
    public long getBytes() {
        return value == null || value.getValue() == null ? 0L : value.getValue().length;
    }
}
