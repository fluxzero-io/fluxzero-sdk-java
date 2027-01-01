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

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.common.Entry;
import io.fluxzero.sdk.common.Namespaced;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Repository interface for storing and retrieving {@code @Stateful} handler instances.
 * <p>
 * Handlers are typically indexed and matched based on their {@code @Association} fields and methods.
 * Implementations of this interface provide the backing logic to locate, store, and remove these handlers.
 * <p>
 * This interface is particularly useful in scenarios involving sagas, process managers, or other
 * stateful event-driven components where runtime state needs to be persisted and recalled based on
 * message correlation data.
 */
public interface HandlerRepository extends Namespaced<HandlerRepository> {

    @Override
    default HandlerRepository forNamespace(String namespace) {
        return this;
    }

    /**
     * Finds all handler instances that match the given set of associations.
     * <p>
     * The association map typically represents values extracted from incoming messages
     * (e.g., correlation keys) and will be matched against fields or methods annotated with
     * {@code @Association} in registered handler instances.
     *
     * @param associations a map of association values, where the key is the value to match and the
     *                     value is the corresponding property name or path (e.g. {@code foo/bar/name}) in the handler
     * @return a collection of entries representing matching handler instances
     */
    Collection<? extends Entry<?>> findByAssociation(Map<Object, String> associations);

    /**
     * Finds all handler instances that match the given set of associations, where a value may be found at any of several
     * paths. An empty path matches the value anywhere in the handler and must be the only path of that value.
     * <p>
     * By default, this calls {@link #findByAssociation(Map)} once, or as many times as the largest number of paths of a
     * value. Override this method to use a single search.
     *
     * @param associations a map of association values, where the key is the value to match and the value contains one
     *                     or more property names or paths in the handler
     * @return a collection of entries representing matching handler instances, without duplicates
     */
    default Collection<? extends Entry<?>> findByAssociations(Map<Object, Set<String>> associations) {
        int searches = associations.values().stream().mapToInt(Set::size).max().orElse(1);
        Map<String, Entry<?>> result = new LinkedHashMap<>();
        for (int i = 0; i < searches; i++) {
            Map<Object, String> singlePaths = new LinkedHashMap<>();
            for (Map.Entry<Object, Set<String>> association : associations.entrySet()) {
                if (i < association.getValue().size()) {
                    singlePaths.put(association.getKey(), List.copyOf(association.getValue()).get(i));
                }
            }
            Collection<? extends Entry<?>> matches = findByAssociation(singlePaths);
            if (searches == 1) {
                return matches;
            }
            matches.forEach(entry -> result.putIfAbsent(entry.getId(), entry));
        }
        return result.values();
    }

    /**
     * Retrieves all currently stored handler instances.
     *
     * @return a collection of all known handler entries
     */
    Collection<? extends Entry<?>> getAll();

    /**
     * Persists or updates the handler instance identified by the given ID.
     *
     * @param id    the unique identifier for the handler instance
     * @param value the handler instance to persist
     * @return a future that completes when the operation has finished
     */
    CompletableFuture<?> put(Object id, Object value);

    /**
     * Removes the handler instance identified by the given ID from the repository.
     *
     * @param id the identifier of the handler instance to delete
     * @return a future that completes when the deletion has finished
     */
    CompletableFuture<?> delete(Object id);
}
