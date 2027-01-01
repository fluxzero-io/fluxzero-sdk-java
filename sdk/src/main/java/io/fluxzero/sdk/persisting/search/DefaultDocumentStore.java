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
 *
 */

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.search.BulkUpdate;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.api.search.DocumentStats;
import io.fluxzero.common.api.search.DocumentUpdate;
import io.fluxzero.common.api.search.FacetStats;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocuments;
import io.fluxzero.common.api.search.GetSearchHistogram;
import io.fluxzero.common.api.search.Group;
import io.fluxzero.common.api.search.HasDocument;
import io.fluxzero.common.api.search.ModelRelationConstraint;
import io.fluxzero.common.api.search.ModelGraphComposition;
import io.fluxzero.common.api.modeling.ModelGraphPathOverride;
import io.fluxzero.common.api.search.SearchCollection;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchHistogram;
import io.fluxzero.common.api.search.SearchModelDocuments;
import io.fluxzero.common.api.search.SearchModelGraphDocuments;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.bulkupdate.IndexDocument;
import io.fluxzero.common.api.search.bulkupdate.IndexDocumentIfNotExists;
import io.fluxzero.common.api.search.constraints.FacetConstraint;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.search.JacksonInverter;
import io.fluxzero.common.search.ModelGraphDocumentManifest;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelNames;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.search.client.LocalDocumentHandlerRegistry;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NonNull;
import lombok.With;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.lang.String.format;
import static java.util.function.UnaryOperator.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

@Slf4j
public class DefaultDocumentStore extends AbstractNamespaced<DocumentStore> implements DocumentStore, HasLocalHandlers {


    private static final String NON_SEARCHABLE_MODEL_QUERY_PREFIX = "$nonSearchableModels/";


    @With
    private final Client client;
    @Getter
    private final DocumentSerializer serializer;
    private boolean collectionValues;
    private boolean functionalIdFacets;
    private Guarantee defaultGuarantee = Guarantee.STORED;
    private PropertySource propertySource = ApplicationProperties::getProperty;
    @Delegate
    private final HasLocalHandlers handlerRegistry;
    private final String modelNamePrefix;
    private volatile Supplier<ModelRepository> modelRepositorySupplier = () -> null;
    private volatile Supplier<List<Class<?>>> modelTypesSupplier = List::of;

    public DefaultDocumentStore(
            Client client,
            DocumentSerializer serializer,
            HasLocalHandlers handlerRegistry) {
        this(client, serializer, handlerRegistry,
             ApplicationProperties.getProperty(
                     ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    public DefaultDocumentStore(
            Client client,
            DocumentSerializer serializer,
            HasLocalHandlers handlerRegistry,
            String modelNamePrefix) {
        this.client = client;
        this.serializer = serializer;
        this.handlerRegistry = handlerRegistry;
        this.modelNamePrefix = modelNamePrefix == null ? "" : modelNamePrefix;
    }

    private DefaultDocumentStore(
            Client client,
            DocumentSerializer serializer,
            boolean collectionValues,
            boolean functionalIdFacets,
            Guarantee defaultGuarantee,
            PropertySource propertySource,
            HasLocalHandlers handlerRegistry,
            String modelNamePrefix,
            Supplier<ModelRepository> modelRepositorySupplier,
            Supplier<List<Class<?>>> modelTypesSupplier) {
        this(client, serializer, handlerRegistry, modelNamePrefix);
        this.modelRepositorySupplier = modelRepositorySupplier;
        this.modelTypesSupplier = modelTypesSupplier;
        this.defaultGuarantee = defaultGuarantee;
        this.propertySource = propertySource;
        this.collectionValues = collectionValues;
        this.functionalIdFacets = functionalIdFacets;
    }

    /** Configures annotation-independent collection queries before first use; namespace copies inherit it. */
    public DefaultDocumentStore withCollectionValues(boolean enabled) {
        collectionValues = enabled;
        return this;
    }

    /** Configures storing and matching facets by functional ID before first use; namespace copies inherit it. */
    public DefaultDocumentStore withFunctionalIdFacets(boolean enabled) {
        functionalIdFacets = enabled;
        return this;
    }

    /**
     * Runs a task that creates documents to store, so that their facets get the form in which the application of the
     * given store keeps them.
     */
    public static <T> T createDocuments(DocumentStore store, Supplier<T> task) {
        return JacksonInverter.withFunctionalIdFacets(
                store instanceof DefaultDocumentStore s && s.functionalIdFacets, task);
    }

    /** Configures the concrete application delivery default before first use; namespace copies inherit it. */
    public DefaultDocumentStore withDefaultGuarantee(Guarantee guarantee) {
        if (Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        return this;
    }

    /** Configures the source of properties for search collections before first use; namespace copies inherit it. */
    public DefaultDocumentStore withPropertySource(PropertySource propertySource) {
        this.propertySource = Objects.requireNonNull(propertySource);
        return this;
    }

    private Guarantee resolveGuarantee(Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
    }

    /** Configures typed materialized-graph reconstruction after the model subsystem has initialized. */
    public void configureModelGraphSupport(
            ModelRepository modelRepository,
            Supplier<List<Class<?>>> modelTypesSupplier) {
        this.modelRepositorySupplier = () -> Objects.requireNonNull(
                modelRepository, "modelRepository");
        this.modelTypesSupplier = Objects.requireNonNull(
                modelTypesSupplier, "modelTypesSupplier");
    }

    @Getter(lazy = true)
    private final SearchClient searchClient = client.getSearchClient();

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    private final CollectionSettings collectionSettings = new CollectionSettings(this, propertySource);

    @Override
    public List<SearchCollection> getSearchCollections() {
        try {
            return getSearchClient().getSearchCollections();
        } catch (Exception e) {
            throw new DocumentStoreException("Could not retrieve search collections", e);
        }
    }

    @Override
    public CompletableFuture<Void> index(@NonNull Object object, @NonNull Object id, @NonNull Object collection,
                                         Instant begin, Instant end, Metadata metadata, Guarantee guarantee,
                                         boolean ifNotExists) {
        try {
            Object value = object instanceof Entity<?> e ? e.get() : object;
            String name = determineCollection(collection);
            var documents = List.of(createDocuments(this, () -> serializer.toDocument(
                    value, id.toString(), name, begin, end, metadata)));
            return AsyncCompletionScope.register(getCollectionSettings().write(
                    writeTarget(name, Collections.singletonList(value)),
                    () -> getSearchClient().index(documents, resolveGuarantee(guarantee), ifNotExists)));
        } catch (Exception e) {
            throw new DocumentStoreException(format(
                    "Failed to store a document %s to collection %s", id, collection), e);
        }
    }

    @Override
    public CompletableFuture<Void> index(Collection<?> objects, Object collection,
                                         String idPath, String beginPath,
                                         String endPath, Guarantee guarantee, boolean ifNotExists) {
        var documents = objects.stream().map(v -> DefaultIndexOperation.prepare(
                        this, v, collection, idPath, beginPath, endPath)
                .ifNotExists(ifNotExists).toDocument()).toList();
        try {
            return documents.isEmpty() ? CompletableFuture.completedFuture(null)
                    : AsyncCompletionScope.register(getCollectionSettings().write(
                            writeTarget(determineCollection(collection), objects),
                            () -> getSearchClient().index(documents, resolveGuarantee(guarantee), ifNotExists)));
        } catch (Exception e) {
            throw new DocumentStoreException(
                    format("Could not store a list of documents for collection %s", collection), e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Override
    public <T> CompletableFuture<Void> index(Collection<? extends T> objects, Object collection,
                                             Function<? super T, ?> idFunction,
                                             Function<? super T, Instant> beginFunction,
                                             Function<? super T, Instant> endFunction, Guarantee guarantee,
                                             boolean ifNotExists) {
        var documents = objects.stream().map(v -> DefaultIndexOperation.prepare(
                        this, v, collection,
                        (Function) idFunction, (Function) beginFunction, (Function) endFunction)
                .ifNotExists(ifNotExists).toDocument()).toList();
        try {
            return documents.isEmpty() ? CompletableFuture.completedFuture(null)
                    : AsyncCompletionScope.register(getCollectionSettings().write(
                            writeTarget(determineCollection(collection), objects),
                            () -> getSearchClient().index(documents, resolveGuarantee(guarantee), ifNotExists)));
        } catch (Exception e) {
            throw new DocumentStoreException(
                    format("Could not store a list of documents for collection %s", collection), e);
        }
    }

    @Override
    public CompletableFuture<Void> bulkUpdate(Collection<? extends BulkUpdate> updates, Guarantee guarantee) {
        try {
            if (updates.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            Map<String, List<Object>> written = new LinkedHashMap<>();
            Set<String> deletedFrom = new HashSet<>();
            updates.forEach(update -> {
                String collection = determineCollection(update.getCollection());
                switch (update) {
                    case IndexDocument u -> written.computeIfAbsent(
                            collection, name -> new ArrayList<>()).add(u.getObject());
                    case IndexDocumentIfNotExists u -> written.computeIfAbsent(
                            collection, name -> new ArrayList<>()).add(u.getObject());
                    default -> deletedFrom.add(collection);
                }
            });
            var targets = written.entrySet().stream()
                    .map(entry -> writeTarget(entry.getKey(), entry.getValue())).toList();
            var actions = updates.stream().map(this::serializeAction)
                    .collect(toMap(a -> format("%s_%s", a.getCollection(), a.getId()), identity(), (a, b) -> b))
                    .values();
            return AsyncCompletionScope.register(getCollectionSettings().write(
                    targets, deletedFrom, () -> getSearchClient().bulkUpdate(actions, resolveGuarantee(guarantee))));
        } catch (Exception e) {
            throw new DocumentStoreException("Could not apply batch of search actions", e);
        }
    }

    /**
     * Converts a bulk update into its protocol action, resolving the collection and identifier and serializing
     * index payloads unless already serialized.
     */
    public DocumentUpdate serializeAction(BulkUpdate update) {
        String collection = determineCollection(update.getCollection());
        var builder = DocumentUpdate.builder().collection(collection)
                .id(update.getId().toString()).type(update.getType());
        if (update instanceof IndexDocument u) {
            var document = u.getObject() instanceof SerializedDocument s
                    ? s : createDocuments(this, () -> serializer.toDocument(
                            u.getObject(), u.getId().toString(), collection, u.getTimestamp(), u.getEnd()));
            return builder.object(document).build();
        } else if (update instanceof IndexDocumentIfNotExists u) {
            var document = u.getObject() instanceof SerializedDocument s
                    ? s : createDocuments(this, () -> serializer.toDocument(
                            u.getObject(), u.getId().toString(), collection, u.getTimestamp(), u.getEnd()));
            return builder.object(document).build();
        }
        return builder.build();
    }


    @Override
    public <T> Search<T> search(SearchQuery.Builder searchBuilder) {
        return new DefaultSearch<>(searchBuilder);
    }

    @Override
    public <T> Search<T> search(@NonNull Class<T> collection) {
        EntityMetadata.RootConfiguration model = EntityMetadata.of(collection).rootConfiguration()
                .filter(configuration -> configuration.kind() == EntityMetadata.RootKind.MODEL)
                .orElse(null);
        Class<?> targetModelType = model == null ? null : collection;
        String queryCollection = model != null && !EntityMetadata.of(collection).isSearchable()
                ? NON_SEARCHABLE_MODEL_QUERY_PREFIX
                  + ModelNames.name(collection, modelNamePrefix)
                : determineCollection(collection);
        return new DefaultSearch<>(
                SearchQuery.builder().collection(queryCollection),
                targetModelType);
    }

    @Override
    public <T> Search<Graph<T>> searchGraph(
            Class<T> rootModelType,
            boolean forceAdHoc) {
        EntityMetadata metadata = EntityMetadata.validate(rootModelType);
        EntityMetadata.RootConfiguration root =
                metadata.rootConfiguration()
                        .orElseThrow(() ->
                                             new IllegalArgumentException(
                                                     rootModelType.getName()
                                                     + " is not an independent model"));
        if (root.kind()
            != EntityMetadata.RootKind.MODEL) {
            throw new IllegalArgumentException(
                    rootModelType.getName()
                    + " is not an independent model");
        }
        if (!metadata.isSearchable()) {
            throw metadata.notSearchable();
        }
        String rootCollection = modelSourceCollection(metadata)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Graph search root %s has no current document"
                                .formatted(rootModelType.getName())));
        Optional<io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration>
                projection =
                modelRepositorySupplier.get() instanceof DefaultModelRepository repository
                        ? repository.graphSearchDefinition(rootModelType)
                        : metadata.graphSearchConfiguration(modelTypesSupplier.get(), modelNamePrefix);
        boolean live =
                forceAdHoc
                || !root.materializeGraph();
        String collection =
                live
                        ? projection.map(
                                        io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration
                                                ::getRootCollection)
                                .orElse(rootCollection)
                        : projection.orElseThrow()
                                .getCollection();
        ModelGraphComposition composition =
                live
                        ? projection.map(
                                        io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration
                                                ::getComposition)
                                .orElseGet(metadata::graphComposition)
                        : null;
        List<ModelGraphPathOverride> pathOverrides =
                live
                        ? projection.map(
                                        io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration
                                                ::getPathOverrides)
                                .orElseGet(List::of)
                        : List.of();
        Map<String, String> projectionPathOverrides =
                new LinkedHashMap<>();
        projection.ifPresent(configuration ->
                configuration.getPathOverrides().forEach(override ->
                        projectionPathOverrides.put(
                                override.getPath(),
                                override.getProjectionPath())));
        return new DefaultGraphSearch(
                SearchQuery.builder()
                        .collection(collection),
                rootModelType, composition,
                projectionPathOverrides,
                pathOverrides);
    }

    @Override
    public boolean hasDocument(Object id, Object collection) {
        return getSearchClient().documentExists(new HasDocument(id.toString(), determineCollection(collection)));
    }

    @Override
    public <T> Optional<T> fetchDocument(Object id, Object collection) {
        try {
            return getSearchClient().fetch(new GetDocument(id.toString(), determineCollection(collection)))
                    .map(serializer::fromDocument);
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not get document %s from collection %s", id, collection), e);
        }
    }

    @Override
    public <T> Optional<T> fetchDocument(Object id, Object collection, Class<T> type) {
        try {
            return getSearchClient().fetch(new GetDocument(id.toString(), determineCollection(collection)))
                    .map(d -> serializer.fromDocument(d, type));
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not get document %s from collection %s", id, collection), e);
        }
    }

    @Override
    public <T> Collection<T> fetchDocuments(Collection<?> ids, Object collection) {
        try {
            return getSearchClient().fetch(
                            new GetDocuments(ids.stream().map(Object::toString).collect(Collectors.toSet()),
                                             determineCollection(collection)))
                    .stream().map(serializer::<T>fromDocument).toList();
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not get documents %s from collection %s", ids, collection),
                                             e);
        }
    }

    @Override
    public <T> Collection<T> fetchDocuments(Collection<?> ids, Object collection, Class<T> type) {
        try {
            return getSearchClient().fetch(
                            new GetDocuments(ids.stream().map(Object::toString).collect(Collectors.toSet()),
                                             determineCollection(collection)))
                    .stream().map(d -> serializer.fromDocument(d, type)).toList();
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not get documents %s from collection %s", ids, collection),
                                             e);
        }
    }

    @Override
    public CompletableFuture<Void> deleteDocument(Object id, Object collection, Guarantee guarantee) {
        try {
            String name = determineCollection(collection);
            return AsyncCompletionScope.register(getCollectionSettings().follow(
                    Set.of(name), () -> getSearchClient().delete(id.toString(), name, resolveGuarantee(guarantee))));
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not delete document %s from collection %s", id, collection),
                                             e);
        }
    }

    @Override
    public CompletableFuture<Void> moveDocument(Object id, Object collection, Object targetCollection,
                                                Guarantee guarantee) {
        try {
            String source = determineCollection(collection), target = determineCollection(targetCollection);
            return AsyncCompletionScope.register(getCollectionSettings().write(
                    List.of(new CollectionSettings.Target(target, List.of())), Set.of(source),
                    () -> getSearchClient().move(id.toString(), source, target, resolveGuarantee(guarantee))));
        } catch (Exception e) {
            throw new DocumentStoreException(format(
                    "Could not move document %s from collection %s to collection %s", id, collection, targetCollection),
                                             e);
        }
    }

    @Override
    public CompletableFuture<Void> deleteCollection(Object collection) {
        try {
            String name = determineCollection(collection);
            return AsyncCompletionScope.register(getCollectionSettings().deleteCollection(
                    name, () -> getSearchClient().deleteCollection(name, defaultGuarantee)));
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not delete collection %s", collection), e);
        }
    }

    @Override
    public CompletableFuture<Void> createAuditTrail(Object collection, Duration retentionTime) {
        try {
            var target = CollectionSettings.Target.of(collection, determineCollection(collection));
            return AsyncCompletionScope.register(getCollectionSettings().createAuditTrail(
                    target, retentionTime, defaultGuarantee));
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not create audit trail %s", collection), e);
        }
    }

    @Override
    public CompletableFuture<Void> setRetentionTime(@NonNull Object collection, Duration retentionTime) {
        if (retentionTime != null && retentionTime.getSeconds() < 1) {
            throw new IllegalArgumentException("Retention time should be at least one second: " + retentionTime);
        }
        var target = CollectionSettings.Target.of(collection, determineCollection(collection));
        try {
            return AsyncCompletionScope.register(getCollectionSettings().setRetentionTime(target, retentionTime));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new DocumentStoreException(format("Could not set retention time of collection %s", collection), e);
        }
    }

    /** Sends the declared retention time for Models, because their documents are not written through this store. */
    public void sendDeclaredRetention(Class<?> type, String collection) {
        getCollectionSettings().sendDeclaredRetention(new CollectionSettings.Target(collection, List.of(type)));
    }

    private static CollectionSettings.Target writeTarget(String collection, Collection<?> objects) {
        Set<Class<?>> types = new LinkedHashSet<>();
        for (Object object : objects) {
            Class<?> type = switch (object) {
                case null -> null;
                case Entity<?> entity -> entity.type();
                case SerializedDocument document when document.getDocument().getType() != null ->
                        ReflectionUtils.classForName(document.getDocument().getType(), null);
                case SerializedDocument ignored -> null;
                default -> object.getClass();
            };
            if (type != null) {
                types.add(type);
            }
        }
        return new CollectionSettings.Target(collection, types);
    }

    List<Class<?>> getModelTypes() {
        return modelTypesSupplier.get();
    }

    String getModelName(Class<?> modelType) {
        return ModelNames.name(modelType, modelNamePrefix);
    }

    @Override
    protected DocumentStore createForNamespace(String namespace) {
        Client namespacedClient = client.forNamespace(namespace);
        HasLocalHandlers namespacedHandlerRegistry = handlerRegistry instanceof LocalDocumentHandlerRegistry local
                ? local.forNamespace(namespace) : handlerRegistry;
        return namespacedClient == client && namespacedHandlerRegistry == handlerRegistry ? this
                : new DefaultDocumentStore(
                        namespacedClient, serializer, collectionValues, functionalIdFacets, defaultGuarantee,
                        propertySource,
                        namespacedHandlerRegistry,
                        modelNamePrefix,
                        () -> modelRepositorySupplier.get()
                                .forNamespace(namespace),
                        () -> modelTypesSupplier.get());
    }

    protected class DefaultSearch<R> implements Search<R> {

        private final SearchQuery.Builder queryBuilder;
        private final Class<?> targetModelType;
        private final List<String> sorting = new ArrayList<>();
        private final List<String> pathFilters = new ArrayList<>();
        private final List<ModelRelationConstraint> relationConstraints =
                new ArrayList<>();
        protected ModelGraphComposition graphComposition;
        protected List<ModelGraphPathOverride>
                graphPathOverrides = List.of();
        private volatile int skip;

        protected DefaultSearch() {
            this(SearchQuery.builder(), null);
        }

        protected DefaultSearch(SearchQuery.Builder queryBuilder) {
            this(queryBuilder, null);
        }

        protected DefaultSearch(
                SearchQuery.Builder queryBuilder,
                Class<?> targetModelType) {
            this.queryBuilder = queryBuilder;
            this.targetModelType = targetModelType;
        }

        private boolean explicitValueSorting;

        private SearchQuery buildQuery() {
            return resolve(queryBuilder.build());
        }

        private SearchQuery resolve(SearchQuery query) {
            query = FacetConstraint.resolveIds(query, functionalIdFacets);
            return collectionValues ? io.fluxzero.common.api.search.constraints.CollectionValuesConstraint.apply(query) : query;
        }

        @Override
        public Search<R> since(Instant start, boolean inclusive) {
            queryBuilder.since(start).sinceExclusive(!inclusive);
            return this;
        }

        @Override
        public Search<R> before(Instant end, boolean inclusive) {
            queryBuilder.before(end).beforeInclusive(inclusive);
            return this;
        }

        @Override
        public Search<R> inPeriod(Instant start, boolean startInclusive, Instant end, boolean endInclusive) {
            queryBuilder.since(start).sinceExclusive(!startInclusive).before(end).beforeInclusive(endInclusive);
            return this;
        }

        @Override
        public Search<R> constraint(Constraint... constraints) {
            switch (constraints.length) {
                case 0:
                    break;
                case 1:
                    queryBuilder.constraint(constraints[0]);
                    break;
                default:
                    queryBuilder.constraints(Arrays.asList(constraints));
                    break;
            }
            return this;
        }

        @Override
        public Search<R> relation(
                ModelRelationConstraint... constraints) {
            for (ModelRelationConstraint constraint :
                    constraints) {
                useModelCurrentDocumentCollection();
                Objects.requireNonNull(constraint, "Model relation constraint");
                SearchQuery query = constraint.getQuery() == null ? null : resolve(constraint.getQuery());
                relationConstraints.add(
                        query == constraint.getQuery() ? constraint : constraint.toBuilder().query(query).build());
            }
            return this;
        }

        private void useModelCurrentDocumentCollection() {
            if (targetModelType == null) {
                return;
            }
            EntityMetadata metadata = EntityMetadata.validate(targetModelType);
            if (!metadata.isSearchable()) {
                throw metadata.notSearchable();
            }
            String collection = modelSourceCollection(metadata)
                    .orElseThrow(() -> new IllegalArgumentException(
                            ("Relationship search target %s has no current-state document; "
                             + "load it as a Model or Graph instead")
                                    .formatted(targetModelType.getName())));
            queryBuilder.collections(List.of(collection));
        }

        @Override
        public Search<R> sortByTimestamp(boolean descending) {
            return sortBy("timestamp", descending);
        }

        @Override
        public Search<R> sortByScore() {
            sorting.add("-score");
            return this;
        }

        @Override
        public Search<R> sortBy(io.fluxzero.common.api.search.SearchValue value, boolean descending) {
            return sortBy(value, descending, NullOrder.LAST);
        }

        @Override
        public Search<R> sortBy(io.fluxzero.common.api.search.SearchValue value, boolean descending, NullOrder nullOrder) {
            if (!collectionValues && !explicitValueSorting) {
                for (int i = 0; i < sorting.size(); i++) {
                    String old = sorting.get(i);
                    boolean reverse = old.startsWith("-");
                    sorting.set(i, (reverse ? "-" : "") + collectionSortPath(reverse ? old.substring(1) : old, reverse));
                }
            }
            explicitValueSorting = true;
            sorting.add((descending ? "-" : "") + value.sortPath()
                    + (nullOrder == NullOrder.FIRST ? ":nullsFirst" : ":nullsLast"));
            return this;
        }

        @Override
        public Search<R> sortBy(String path, boolean descending) {
            if (collectionValues || explicitValueSorting) path = collectionSortPath(path, descending);
            sorting.add((descending ? "-" : "") + path);
            return this;
        }

        private String collectionSortPath(String path, boolean descending) {
            if (List.of("timestamp", "end", "score").contains(path.split(":nulls", 2)[0])) return path;
            String suffix = path.endsWith(":nullsFirst") ? ":nullsFirst" : ":nullsLast";
            String field = path.replaceFirst(":nulls(?:First|Last)$", "");
            return new io.fluxzero.common.api.search.SearchValue(field, descending
                    ? io.fluxzero.common.api.search.ValueSelection.MAX : io.fluxzero.common.api.search.ValueSelection.MIN)
                    .sortPath() + suffix;
        }

        @Override
        public Search<R> exclude(String... paths) {
            pathFilters.addAll(Arrays.stream(paths).map(p -> "-" + p).toList());
            return this;
        }

        @Override
        public Search<R> includeOnly(String... paths) {
            pathFilters.addAll(Arrays.asList(paths));
            return this;
        }

        @Override
        public Search<R> skip(Integer n) {
            if (n != null) {
                this.skip = n;
            }
            return this;
        }

        @Override
        public Stream<SearchHit<R>> streamHits() {
            return fetchHitStream(null, null);
        }

        @Override
        public Stream<SearchHit<R>> streamHits(int fetchSize) {
            return fetchHitStream(null, null, fetchSize);
        }

        @Override
        public <T> Stream<SearchHit<T>> streamHits(Class<T> type) {
            return fetchHitStream(null, type);
        }

        @Override
        public <T> Stream<SearchHit<T>> streamHits(Class<T> type, int fetchSize) {
            return fetchHitStream(null, type, fetchSize);
        }

        @Override
        public List<R> fetch(int maxSize) {
            return this.<R>fetchHitStream(maxSize, null).map(SearchHit::getValue).collect(toList());
        }

        @Override
        public <T> List<T> fetch(int maxSize, Class<T> type) {
            return fetchHitStream(maxSize, type).map(SearchHit::getValue).collect(toList());
        }

        @Override
        public CompletableFuture<List<R>> fetchAsync(int maxSize) {
            return fetchAsync(maxSize, null);
        }

        @Override
        public <T> CompletableFuture<List<T>> fetchAsync(int maxSize, Class<T> type) {
            SearchDocuments request = searchRequest(maxSize);
            int fetchSize = Math.min(
                    maxSize, defaultFetchSize);
            CompletableFuture<List<SearchHit<SerializedDocument>>> future =
                    graphComposition != null
                            ? getSearchClient().searchModelGraphAsync(
                                    new SearchModelGraphDocuments(
                                            request,
                                            relationConstraints,
                                            graphComposition,
                                            graphPathOverrides),
                                    fetchSize)
                            : relationConstraints.isEmpty()
                                    ? getSearchClient().searchAsync(
                                            request, fetchSize)
                                    : getSearchClient().searchModelsAsync(
                                            new SearchModelDocuments(
                                                    request,
                                                    relationConstraints),
                                            fetchSize);
            return future.thenApply(hits -> mapHits(hits, type));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private <T> List<T> mapHits(List<SearchHit<SerializedDocument>> hits, Class<T> type) {
            if (SerializedDocument.class.equals(type)) {
                return (List) hits.stream().map(SearchHit::getValue).toList();
            }
            Function<SerializedDocument, T> convertFunction =
                    converter(type);
            return hits.stream().map(hit -> hit.map(convertFunction).getValue()).toList();
        }

        protected <T> Stream<SearchHit<T>> fetchHitStream(Integer maxSize, Class<T> type) {
            return fetchHitStream(maxSize, type, maxSize == null
                    ? defaultFetchSize : Math.min(maxSize, defaultFetchSize));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        protected <T> Stream<SearchHit<T>> fetchHitStream(Integer maxSize, Class<T> type, int fetchSize) {
            SearchDocuments request = searchRequest(maxSize);
            Stream<SearchHit<SerializedDocument>> hitStream =
                    graphComposition != null
                            ? getSearchClient().searchModelGraph(
                                    new SearchModelGraphDocuments(
                                            request,
                                            relationConstraints,
                                            graphComposition,
                                            graphPathOverrides),
                                    fetchSize)
                            : relationConstraints.isEmpty()
                                    ? getSearchClient().search(
                                            request, fetchSize)
                                    : getSearchClient().searchModels(
                                            new SearchModelDocuments(
                                                    request,
                                                    relationConstraints),
                                            fetchSize);
            if (SerializedDocument.class.equals(type)) {
                return (Stream) hitStream;
            }
            Function<SerializedDocument, T> convertFunction =
                    converter(type);
            return hitStream.map(hit -> hit.map(convertFunction));
        }

        @SuppressWarnings("unchecked")
        protected <T> Function<SerializedDocument, T>
                converter(Class<T> type) {
            Class<?> effectiveType =
                    type == null
                            ? defaultResultType()
                            : type;
            return document -> (T) convert(
                    document, effectiveType);
        }

        protected Object convert(
                SerializedDocument document,
                Class<?> effectiveType) {
            return effectiveType == null
                    ? serializer.fromDocument(document)
                    : serializer.fromDocument(
                            document, effectiveType);
        }

        protected Class<?> defaultResultType() {
            return null;
        }

        protected boolean hasPathFilters() {
            return !pathFilters.isEmpty();
        }

        @Override
        public SearchHistogram fetchHistogram(int resolution, int maxSize) {
            requireOrdinarySearch("histograms");
            return getSearchClient().fetchHistogram(new GetSearchHistogram(buildQuery(), resolution, maxSize));
        }

        @Override
        public GroupSearch groupBy(String... paths) {
            return new DefaultGroupSearch(Arrays.asList(paths));
        }

        @Override
        public List<FacetStats> facetStats() {
            if (requiresModelSelection()) {
                try (var documents = statisticsDocuments()) {
                    return computeFacetStats(documents);
                }
            }
            return getSearchClient().fetchFacetStats(buildQuery())
                    .stream().filter(this::isPublicFacet).toList();
        }

        @Override
        public CompletableFuture<List<FacetStats>> facetStatsAsync() {
            if (requiresModelSelection()) {
                return statisticsDocumentsAsync().thenApply(documents -> computeFacetStats(documents.stream()));
            }
            return getSearchClient().fetchFacetStatsAsync(buildQuery())
                    .thenApply(stats -> stats.stream().filter(this::isPublicFacet).toList());
        }

        private boolean requiresModelSelection() {
            return graphComposition != null || !relationConstraints.isEmpty();
        }

        // Statistics operate on the complete selection; presentation paging and field filters do not apply.
        private SearchDocuments statisticsRequest() {
            return SearchDocuments.builder().collectionValueSorting(collectionValues || explicitValueSorting).query(buildQuery()).build();
        }

        private Stream<SerializedDocument> statisticsDocuments() {
            SearchDocuments request = statisticsRequest();
            return (graphComposition != null
                    ? getSearchClient().searchModelGraph(new SearchModelGraphDocuments(
                            request, relationConstraints, graphComposition, graphPathOverrides), defaultFetchSize)
                    : getSearchClient().searchModels(new SearchModelDocuments(request, relationConstraints), defaultFetchSize))
                    .map(SearchHit::getValue);
        }

        private CompletableFuture<List<SerializedDocument>> statisticsDocumentsAsync() {
            SearchDocuments request = statisticsRequest();
            return (graphComposition != null
                    ? getSearchClient().searchModelGraphAsync(new SearchModelGraphDocuments(
                            request, relationConstraints, graphComposition, graphPathOverrides), defaultFetchSize)
                    : getSearchClient().searchModelsAsync(new SearchModelDocuments(request, relationConstraints), defaultFetchSize))
                    .thenApply(hits -> hits.stream().map(SearchHit::getValue).toList());
        }

        private List<FacetStats> computeFacetStats(Stream<SerializedDocument> documents) {
            return documents.flatMap(document -> document.getFacets().stream())
                    .collect(Collectors.groupingBy(identity(), java.util.TreeMap::new, Collectors.counting()))
                    .entrySet().stream().map(entry -> new FacetStats(entry.getKey().getName(),
                            entry.getKey().getValue(), Math.toIntExact(entry.getValue())))
                    .filter(this::isPublicFacet).sorted(java.util.Comparator.comparing(FacetStats::getCount).reversed())
                    .toList();
        }

        private boolean isPublicFacet(FacetStats stats) {
            return !stats.getName().startsWith("$metadata/")
                   && !ModelGraphDocumentManifest.FACET_NAME.equals(stats.getName());
        }

        @Override
        public CompletableFuture<Void> delete(int batchSize) {
            return delete(batchSize, Guarantee.DEFAULT);
        }

        @Override
        public CompletableFuture<Void> delete(int batchSize, Guarantee guarantee) {
            requireOrdinarySearch("bulk delete");
            SearchQuery query = buildQuery();
            return AsyncCompletionScope.register(getCollectionSettings().follow(
                    query.getCollections(),
                    () -> getSearchClient().delete(query, resolveGuarantee(guarantee), batchSize)));
        }

        @Override
        public CompletableFuture<Void> move(Object targetCollection) {
            requireOrdinarySearch("bulk move");
            String target = determineCollection(targetCollection);
            SearchQuery query = buildQuery();
            return AsyncCompletionScope.register(getCollectionSettings().write(
                    List.of(new CollectionSettings.Target(target, List.of())), query.getCollections(),
                    () -> getSearchClient().move(query, target, defaultGuarantee)));
        }

        private SearchDocuments searchRequest(
                Integer maxSize) {
            return SearchDocuments.builder().collectionValueSorting(collectionValues || explicitValueSorting)
                    .query(buildQuery())
                    .maxSize(maxSize)
                    .sorting(sorting)
                    .pathFilters(pathFilters)
                    .skip(skip)
                    .build();
        }

        private void requireOrdinarySearch(
                String operation) {
            if (!relationConstraints.isEmpty()
                || graphComposition != null) {
                throw new UnsupportedOperationException(
                        "Model relationship search and graph composition are not yet supported for "
                        + operation);
            }
        }

        @AllArgsConstructor
        protected class DefaultGroupSearch implements GroupSearch {
            private final List<String> groupBy;

            @Override
            public Map<Group, Map<String, DocumentStats.FieldStats>> aggregate(String... fields) {
                if (requiresModelSelection()) {
                    try (var documents = statisticsDocuments()) {
                        return DocumentStats.compute(documents.map(SerializedDocument::deserializeDocument),
                                        Arrays.asList(fields), groupBy).stream()
                                .collect(toMap(DocumentStats::getGroup, DocumentStats::getFieldStats));
                    }
                }
                return getSearchClient().fetchStatistics(buildQuery(), Arrays.asList(fields), groupBy).stream()
                        .collect(toMap(DocumentStats::getGroup, DocumentStats::getFieldStats));
            }

            @Override
            public CompletableFuture<Map<Group, Map<String, DocumentStats.FieldStats>>> aggregateAsync(
                    String... fields) {
                if (requiresModelSelection()) {
                    return statisticsDocumentsAsync().thenApply(documents -> DocumentStats.compute(
                                    documents.stream().map(SerializedDocument::deserializeDocument), Arrays.asList(fields), groupBy)
                            .stream().collect(toMap(DocumentStats::getGroup, DocumentStats::getFieldStats)));
                }
                return getSearchClient().fetchStatisticsAsync(buildQuery(), Arrays.asList(fields), groupBy)
                        .thenApply(stats -> stats.stream()
                                .collect(toMap(DocumentStats::getGroup, DocumentStats::getFieldStats)));
            }
        }
    }

    private Optional<String> modelSourceCollection(EntityMetadata metadata) {
        return modelRepositorySupplier.get() instanceof DefaultModelRepository repository
                ? repository.modelSourceCollection(metadata.type())
                : metadata.modelSourceDocumentCollection(modelNamePrefix);
    }

    @Override
    public String determineCollection(@NonNull Object collection) {
        Class<?> type = io.fluxzero.common.reflection.ReflectionUtils.ifClass(collection);
        if (type != null) {
            EntityMetadata metadata = EntityMetadata.of(type);
            if (metadata.isModel()) {
                return modelSourceCollection(metadata).orElseGet(() -> metadata.modelDocumentReadCollection(modelNamePrefix));
            }
        }
        return DocumentStore.super.determineCollection(collection);
    }

    protected class DefaultGraphSearch<T> extends DefaultSearch<Graph<T>> {

        private final Class<T> rootModelType;
        private final Map<String, String> pathOverrides;

        protected DefaultGraphSearch(
                SearchQuery.Builder queryBuilder,
                Class<T> rootModelType,
                ModelGraphComposition composition,
                Map<String, String> pathOverrides,
                List<ModelGraphPathOverride>
                        requestPathOverrides) {
            super(queryBuilder);
            this.rootModelType = rootModelType;
            this.pathOverrides = Map.copyOf(pathOverrides);
            this.graphComposition = composition;
            this.graphPathOverrides =
                    List.copyOf(requestPathOverrides);
        }

        @Override
        protected Class<?> defaultResultType() {
            return Graph.class;
        }

        @Override
        protected Object convert(
                SerializedDocument document,
                Class<?> effectiveType) {
            if (Graph.class.equals(effectiveType)) {
                if (hasPathFilters()) {
                    throw new IllegalStateException(
                            "Typed Graph results require complete model documents; "
                            + "request ObjectNode results when includeOnly or exclude is configured");
                }
                return MaterializedGraphFactory.create(
                        document, rootModelType, serializer,
                        modelRepositorySupplier,
                        modelTypesSupplier.get(),
                        pathOverrides);
            }
            return super.convert(document, effectiveType);
        }
    }
}
