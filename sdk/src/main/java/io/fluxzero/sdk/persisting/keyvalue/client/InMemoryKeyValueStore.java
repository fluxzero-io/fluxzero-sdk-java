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
import io.fluxzero.common.api.keyvalue.ProtectedValueKeys;
import io.fluxzero.common.api.modeling.CommitModels;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An in-memory implementation of the {@link KeyValueClient} interface.
 * This class provides methods for storing, retrieving, and deleting key-value pairs in a local memory store.
 * <p>
 * It is thread-safe by utilizing a {@link ConcurrentHashMap} as an underlying data structure.
 */
public class InMemoryKeyValueStore implements KeyValueClient {

    private final Map<String, Data<byte[]>> values;

    // Only the opaque key survives a drop. A delayed store must never resurrect the payload.
    private final Set<String> retired = new HashSet<>();
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, Set<String>> models = new HashMap<>();
    private final Map<String, Set<String>> references = new HashMap<>();

    @Override
    public boolean supportsProtectedValueErasure() { return true; }

    @Override
    public synchronized CompletableFuture<Void> putProtectedValue(String messageId, String key, Data<byte[]> value) {
        if (!key.startsWith(ProtectedValueKeys.PREFIX) || messageId == null || messageId.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a managed key and message id"));
        }
        if (retired.contains(key)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Protected key already in use"));
        }
        Data<byte[]> previous = values.putIfAbsent(key, value);
        if (previous != null) {
            return messageId.equals(owners.get(key)) && previous.equals(value)
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.failedFuture(new IllegalStateException("Protected key already in use"));
        }
        owners.put(key, messageId);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public synchronized CompletableFuture<Void> releaseProtectedValues(String messageId, List<String> keys) {
        for (String key : keys) {
            if (messageId.equals(owners.get(key)) && !models.containsKey(key)) {
                deleteValue(key, Guarantee.STORED);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Called under the namespace's Model commit lock, after acceptance. */
    public synchronized void link(CommitModels commit) {
        var keys = commit.getProtectedValueKeys();
        for (int i = 0; i < keys.size(); i++) {
            for (String key : keys.get(i)) {
                if (owners.containsKey(key)) {
                    for (var target : commit.getSubsteps().get(i).getTargets()) {
                        models.computeIfAbsent(key, ignored -> new HashSet<>()).add(target.getModelId());
                        references.computeIfAbsent(target.getModelId(), ignored -> new HashSet<>()).add(key);
                    }
                }
            }
        }
    }

    /** Unlinks selected Models. A retained last value also loses automatic command ownership. */
    public synchronized void erase(Set<String> selected, boolean dropProtectedData) {
        for (String id : selected) {
            Set<String> keys = references.remove(id);
            if (keys == null) { continue; }
            for (String key : keys) {
                Set<String> remaining = models.get(key);
                remaining.remove(id);
                if (remaining.isEmpty()) {
                    models.remove(key);
                    if (dropProtectedData) {
                        owners.remove(key);
                        retired.add(key);
                        values.remove(key);
                    } else {
                        // Retain provenance for future links, without permitting a delayed command release.
                        owners.put(key, null);
                    }
                }
            }
        }
    }

    private void detach(String key) {
        if (owners.containsKey(key)) {
            owners.remove(key);
            retired.add(key);
        }
        Set<String> linked = models.remove(key);
        if (linked != null) {
            for (String id : linked) {
                Set<String> keys = references.get(id);
                keys.remove(key);
                if (keys.isEmpty()) { references.remove(id); }
            }
        }
    }

    public InMemoryKeyValueStore() {
        this(new ConcurrentHashMap<>());
    }

    protected InMemoryKeyValueStore(Map<String, Data<byte[]>> map) {
        values = map;
    }

    @Override
    public synchronized CompletableFuture<Void> putValue(String key, Data<byte[]> value, Guarantee guarantee) {
        detach(key);
        values.put(key, value);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Boolean> putValueIfAbsent(String key, Data<byte[]> value) {
        return CompletableFuture.completedFuture(values.putIfAbsent(key, value) == null);
    }

    @Override
    public Data<byte[]> getValue(String key) {
        return values.get(key);
    }

    @Override
    public synchronized CompletableFuture<Void> deleteValue(String key, Guarantee guarantee) {
        detach(key);
        values.remove(key);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void close() {
        //no op
    }
}
