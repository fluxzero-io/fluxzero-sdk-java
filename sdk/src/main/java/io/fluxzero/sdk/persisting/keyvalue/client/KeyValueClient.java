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

package io.fluxzero.sdk.persisting.keyvalue.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;

import java.util.concurrent.CompletableFuture;

/**
 * Represents a service to store and retrieve a piece of serialized data by key.
 */
public interface KeyValueClient extends AutoCloseable {

    /** Whether the current peer supports managed protected values. Older clients keep legacy behavior. */
    default boolean supportsProtectedValueErasure() { return false; }

    /**
     * Adds or replaces the given value in the key value store.
     *
     * @param key       The key associated with this value
     * @param value     The value to store
     * @param guarantee The guarantee for storing
     * @return a handle that enables clients to wait until the value was sent or stored depending on the guarantee
     */
    CompletableFuture<Void> putValue(String key, Data<byte[]> value, Guarantee guarantee);

    /**
     * Adds the given value in the key value store if the key is not already mapped to a value.
     *
     * @param key       The key associated with this value
     * @param value     The value to store
     * @return a handle that enables clients to wait until the value was sent or stored depending on the guarantee
     */
    CompletableFuture<Boolean> putValueIfAbsent(String key, Data<byte[]> value);

    /**
     * Returns the {@link Data} object associated with the given key. Returns {@code null} if there is no associated
     * value.
     *
     * @param key The key associated with the value
     * @return the value for the given key or null
     */
    Data<byte[]> getValue(String key);

    /**
     * Deletes the value associated with the given key.
     *
     * @param key The key associated with this value
     * @return a handle that enables clients to wait until the command was safely sent to the store
     */
    default CompletableFuture<Void> deleteValue(String key) {
        return deleteValue(key, Guarantee.DEFAULT);
    }

    /**
     * Deletes the value associated with the given key.
     *
     * @param key The key associated with this value
     * @return a handle that enables clients to wait until the command was safely sent to the store
     */
    CompletableFuture<Void> deleteValue(String key, Guarantee guarantee);

    /**
     * Stores a new message-owned value, eligible for last-Model erasure. An identical write is idempotent
     * while the message owns the value. Callers must generate a fresh key for each new value.
     * The store keeps no record of erased keys.
     */
    default CompletableFuture<Void> putProtectedValue(String messageId, String key, Data<byte[]> value) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Protected value erasure unavailable"));
    }

    /** Releases only values still owned by this message and unused by Models. */
    default CompletableFuture<Void> releaseProtectedValues(String messageId, java.util.List<String> keys) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Protected value erasure unavailable"));
    }

    @Override
    void close();
}
