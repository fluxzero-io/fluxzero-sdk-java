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

import io.fluxzero.common.api.search.BulkUpdate;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.bulkupdate.DeleteDocument;
import io.fluxzero.common.api.search.bulkupdate.IndexDocument;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.Entry;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.tracking.handling.Stateful;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.Value;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static io.fluxzero.sdk.common.serialization.DeserializingMessage.computeForBatchIfAbsent;
import static io.fluxzero.sdk.common.serialization.DeserializingMessage.getCurrent;
import static io.fluxzero.sdk.common.serialization.DeserializingMessage.whenBatchCompletes;
import static io.fluxzero.sdk.persisting.search.DefaultDocumentStore.createDocuments;

/**
 * A batching wrapper for {@link HandlerRepository} that delays persistence operations until the end of the current
 * message batch.
 * <p>
 * This implementation is intended for use with {@link Stateful#commitInBatch() @Stateful(commitInBatch = true)}
 * handlers. It buffers all {@code put()} and {@code delete()} calls and flushes them via
 * {@link DocumentStore#bulkUpdate} once batch processing completes.
 * <p>
 * Association lookups during batch processing always take into account:
 * <ul>
 *     <li>The persisted state (from the backing repository), and</li>
 *     <li>The in-memory cache of batch-local updates (created, updated, or deleted handlers) that have not been committed.</li>
 * </ul>
 */
@AllArgsConstructor
public class BatchingHandlerRepository extends AbstractNamespaced<HandlerRepository> implements HandlerRepository {

    private final DefaultHandlerRepository delegate;
    private final DocumentSerializer documentSerializer;

    @Override
    protected HandlerRepository createForNamespace(String namespace) {
        HandlerRepository namespacedDelegate = delegate.forNamespace(namespace);
        return namespacedDelegate == delegate ? this
                : new BatchingHandlerRepository((DefaultHandlerRepository) namespacedDelegate, documentSerializer);
    }

    @Override
    public Collection<? extends Entry<?>> findByAssociation(Map<Object, String> associations) {
        if (associations.isEmpty()) {
            return Collections.emptyList();
        }
        return withUpdates(delegate.asConstraint(associations), delegate.findByAssociation(associations));
    }

    @Override
    public Collection<? extends Entry<?>> findByAssociations(Map<Object, Set<String>> associations) {
        if (getClass() != BatchingHandlerRepository.class || delegate.getClass() != DefaultHandlerRepository.class) {
            // A subclass may have changed how associations are searched.
            return HandlerRepository.super.findByAssociations(associations);
        }
        if (associations.isEmpty()) {
            return Collections.emptyList();
        }
        return withUpdates(delegate.asMultiPathConstraint(associations), delegate.findByAssociations(associations));
    }

    private Collection<? extends Entry<?>> withUpdates(Constraint constraint, Collection<? extends Entry<?>> stored) {
        var query = SearchQuery.builder().constraint(constraint).collection(delegate.getCollection()).build();
        return Stream.concat(updates().values().stream().filter(u -> query.matches(u.getDocument())),
                             removeOutdatedValues(stored)).toList();
    }

    @Override
    public Collection<? extends Entry<?>> getAll() {
        return Stream.concat(updates().values().stream(),
                             removeOutdatedValues(delegate.getAll())).toList();
    }

    protected Stream<? extends Entry<?>> removeOutdatedValues(Collection<? extends Entry<?>> delegateResult) {
        var updates = updates();
        return delegateResult.stream().filter(e -> !updates.containsKey(e.getId()));
    }

    @Override
    public CompletableFuture<?> put(Object id, Object value) {
        if (getCurrent() == null) {
            return value == null ? delegate.delete(id) : delegate.put(id, value);
        }
        updates().put(id.toString(), new Update(id.toString(), value));
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<?> delete(Object id) {
        return put(id, null);
    }

    protected Map<Object, Update> updates() {
        return computeForBatchIfAbsent(this, __ -> {
            Map<Object, Update> map = new LinkedHashMap<>();
            whenBatchCompletes(e -> flushUpdates(map));
            return map;
        });
    }

    @SneakyThrows
    protected void flushUpdates(Map<Object, Update> map) {
        List<BulkUpdate> updates = map.values().stream().map(update -> update.getValue() == null ?
                DeleteDocument.builder().id(update.getId()).collection(delegate.getCollection())
                        .build() : IndexDocument.fromDocument(update.getDocument())).toList();
        delegate.getDocumentStore().bulkUpdate(updates).get();
    }

    /**
     * Represents a buffered update to a handler instance (either index or delete).
     */
    @Value
    protected class Update implements Entry<Object> {
        String id;
        Object value;

        @Getter(lazy = true)
        SerializedDocument document = value == null ? null : createDocuments(
                delegate.getDocumentStore(), () -> documentSerializer.toDocument(
                        value, id, delegate.getCollection(), delegate.getTimestampFunction().apply(value),
                        delegate.getEndFunction().apply(value)));
    }
}
