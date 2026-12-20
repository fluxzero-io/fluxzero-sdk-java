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

package io.fluxzero.testserver.websocket;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.keyvalue.DeleteValue;
import io.fluxzero.common.api.keyvalue.GetValue;
import io.fluxzero.common.api.keyvalue.GetValueResult;
import io.fluxzero.common.api.keyvalue.KeyValuePair;
import io.fluxzero.common.api.keyvalue.ReleaseProtectedValues;
import io.fluxzero.common.api.keyvalue.StoreProtectedValue;
import io.fluxzero.common.api.keyvalue.StoreValueIfAbsent;
import io.fluxzero.common.api.keyvalue.StoreValues;
import io.fluxzero.sdk.persisting.keyvalue.client.InMemoryKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import lombok.AllArgsConstructor;

import java.util.concurrent.CompletableFuture;

@AllArgsConstructor
public class KeyValueEndPoint extends WebsocketEndpoint {

    private final KeyValueClient keyValueStore;

    public KeyValueEndPoint(KeyValueClient keyValueStore, CommandIdempotencyStore commandIdempotencyStore) {
        super(commandIdempotencyStore);
        this.keyValueStore = keyValueStore;
    }

    /**
     * Stores each key-value pair using {@link Guarantee#NONE} in the underlying key-value store.
     */
    @Handle
    public void handle(StoreValues storeValues) {
        for (KeyValuePair value : storeValues.getValues()) {
            keyValueStore.putValue(value.getKey(), value.getValue(), Guarantee.NONE);
        }
    }

    @Handle
    CompletableFuture<Void> handle(StoreProtectedValue command) {
        var pair = command.getValue();
        if (command.isPossibleDuplicate()) {
            if (keyValueStore instanceof InMemoryKeyValueStore store) {
                return store.verifyProtectedValue(command.getMessageId(), pair.getKey(), pair.getValue());
            }
            throw new UnsupportedOperationException("Cannot confirm protected value");
        }
        return keyValueStore.putProtectedValue(command.getMessageId(), pair.getKey(), pair.getValue());
    }

    @Handle
    CompletableFuture<Void> handle(ReleaseProtectedValues command) {
        return keyValueStore.releaseProtectedValues(command.getMessageId(), command.getKeys());
    }

    @Handle
    CompletableFuture<Boolean> handle(StoreValueIfAbsent r) {
        return keyValueStore.putValueIfAbsent(r.getValue().getKey(), r.getValue().getValue());
    }

    @Handle
    GetValueResult handle(GetValue getValue) {
        return new GetValueResult(getValue.getRequestId(), keyValueStore.getValue(getValue.getKey()));
    }

    @Handle
    CompletableFuture<Void> handle(DeleteValue deleteValue) {
        return keyValueStore.deleteValue(deleteValue.getKey(), deleteValue.getGuarantee());
    }
}
