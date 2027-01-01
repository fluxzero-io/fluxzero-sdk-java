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

import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.constraints.AnyConstraint;
import io.fluxzero.common.api.search.constraints.MatchConstraint;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Entry;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.tracking.handling.Stateful;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.fluxzero.common.SearchUtils.parseTimeProperty;
import static io.fluxzero.sdk.common.ClientUtils.memoize;
import static java.util.Optional.ofNullable;
import static java.util.function.Predicate.not;

/**
 * Default implementation of {@link HandlerRepository}, backed by a {@link DocumentStore}.
 * <p>
 * This repository provides direct indexing and retrieval of {@code @Stateful} handlers, using values from fields and
 * methods annotated with {@link io.fluxzero.sdk.tracking.handling.Association}.
 * <p>
 * Timestamp information can optionally be derived from paths specified in the
 * {@link Stateful} annotation on the handler class.
 */
@Slf4j
@Getter(AccessLevel.PROTECTED)
public class DefaultHandlerRepository extends AbstractNamespaced<HandlerRepository> implements HandlerRepository {

    /**
     * Returns a factory function that creates a {@link HandlerRepository} for a given handler type.
     * <p>
     * If the handler type is annotated with {@code @Stateful(commitInBatch = true)}, the returned repository will
     * buffer updates and commit them as a batch using {@link BatchingHandlerRepository}.
     *
     * @param documentStore      the underlying document store supplier
     * @param documentSerializer serializer used for creating {@link SerializedDocument} objects
     * @return a factory function that returns a suitable {@link HandlerRepository} for each handler class
     */
    public static Function<Class<?>, HandlerRepository> handlerRepositorySupplier(Supplier<DocumentStore> documentStore,
                                                                                  DocumentSerializer documentSerializer) {
        return memoize(type -> {
            Stateful stateful = ReflectionUtils.getTypeAnnotation(type, Stateful.class);
            var defaultRepo = new DefaultHandlerRepository(
                    documentStore.get(), ClientUtils.getSearchParameters(type).getCollection(), type, stateful);
            return ofNullable(stateful).filter(Stateful::commitInBatch)
                    .<HandlerRepository>map(s -> new BatchingHandlerRepository(
                            defaultRepo, documentSerializer)).orElse(defaultRepo);
        });
    }

    private final DocumentStore documentStore;
    private final String collection;
    private final Class<?> type;
    private final Function<Object, Instant> timestampFunction;
    private final Function<Object, Instant> endFunction;

    public DefaultHandlerRepository(DocumentStore documentStore, String collection, Class<?> type,
                                    Stateful annotation) {
        this.documentStore = documentStore;
        this.collection = collection;
        this.type = type;
        String timestampPath = Optional.of(annotation)
                .map(Stateful::timestampPath)
                .filter(not(String::isEmpty))
                .orElse(null);
        this.timestampFunction = handler -> parseTimeProperty(timestampPath, handler, false, Fluxzero::currentTime);
        String endPath = Optional.of(annotation)
                .map(Stateful::endPath)
                .filter(not(String::isBlank))
                .orElse(null);
        this.endFunction = handler -> parseTimeProperty(endPath, handler, true, () -> timestampFunction.apply(handler));
    }

    private DefaultHandlerRepository(DocumentStore documentStore, String collection, Class<?> type,
                                     Function<Object, Instant> timestampFunction,
                                     Function<Object, Instant> endFunction) {
        this.documentStore = documentStore;
        this.collection = collection;
        this.type = type;
        this.timestampFunction = timestampFunction;
        this.endFunction = endFunction;
    }

    @Override
    protected HandlerRepository createForNamespace(String namespace) {
        DocumentStore namespacedStore = documentStore.forNamespace(namespace);
        return namespacedStore == documentStore ? this : new DefaultHandlerRepository(
                namespacedStore, collection, type, timestampFunction, endFunction);
    }

    @Override
    public Collection<? extends Entry<Object>> findByAssociation(Map<Object, String> associations) {
        if (associations.isEmpty()) {
            return Collections.emptyList();
        }
        return find(asConstraint(associations));
    }

    @Override
    public Collection<? extends Entry<?>> findByAssociations(Map<Object, Set<String>> associations) {
        if (getClass() != DefaultHandlerRepository.class) {
            // A subclass may have changed how associations are searched.
            return HandlerRepository.super.findByAssociations(associations);
        }
        if (associations.isEmpty()) {
            return Collections.emptyList();
        }
        return find(asMultiPathConstraint(associations));
    }

    private Collection<? extends Entry<Object>> find(Constraint constraint) {
        return documentStore.search(collection).constraint(constraint).streamHits()
                .filter(h -> type.isAssignableFrom(h.getValue().getClass())).toList();
    }

    protected Constraint asConstraint(Map<Object, String> associations) {
        return AnyConstraint.any(associations.entrySet().stream().map(e -> MatchConstraint.match(
                e.getKey(), e.getValue())).toArray(Constraint[]::new));
    }

    Constraint asMultiPathConstraint(Map<Object, Set<String>> associations) {
        return AnyConstraint.any(associations.entrySet().stream().map(e -> MatchConstraint.match(
                e.getKey(), e.getValue().toArray(String[]::new))).toArray(Constraint[]::new));
    }

    @Override
    public Collection<? extends Entry<?>> getAll() {
        return documentStore.search(collection).streamHits()
                .filter(h -> type.isAssignableFrom(h.getValue().getClass())).toList();
    }

    @Override
    @SneakyThrows
    public CompletableFuture<?> put(Object id, Object value) {
        return documentStore.index(value, id, collection, timestampFunction.apply(value), endFunction.apply(value), io.fluxzero.common.Guarantee.STORED, false);
    }

    @Override
    @SneakyThrows
    public CompletableFuture<?> delete(Object id) {
        return documentStore.deleteDocument(id, collection, io.fluxzero.common.Guarantee.STORED);
    }
}
