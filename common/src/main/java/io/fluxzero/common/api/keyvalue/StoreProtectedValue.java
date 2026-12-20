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

package io.fluxzero.common.api.keyvalue;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Command;
import io.fluxzero.common.api.RetryAwareRequest;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import lombok.experimental.NonFinal;

/** Stores a fresh protected value owned by a message. Never replaces an existing value. */
@Value
@RequiredArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class StoreProtectedValue extends Command implements RetryAwareRequest {
    String messageId;
    KeyValuePair value;

    /** After a reconnect, a cache miss may only confirm a live write, never recreate an erased value. */
    @NonFinal
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    volatile boolean possibleDuplicate;

    @Override
    public void markPossibleDuplicate() {
        possibleDuplicate = true;
    }

    @Override
    public Guarantee getGuarantee() {
        return Guarantee.STORED;
    }

    @Override
    public String routingKey() {
        return messageId;
    }

    @Override
    public Object toMetric() {
        return "StoreProtectedValue";
    }

    @Override
    public String toString() {
        return "StoreProtectedValue";
    }
}
