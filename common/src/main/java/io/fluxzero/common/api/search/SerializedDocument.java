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

package io.fluxzero.common.api.search;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.search.DefaultDocumentSerializer;
import io.fluxzero.common.search.Document;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.Value;
import lombok.With;

import java.time.Instant;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.memoize;
import static java.util.Optional.ofNullable;

/**
 * Represents a serialized form of a search document stored in a Fluxzero collection.
 * <p>
 * A {@code SerializedDocument} contains all metadata and content necessary to index, search, or retrieve a document.
 * It may encapsulate the document in two interchangeable forms:
 * <ul>
 *     <li>A lazily evaluated {@link Data} blob for serialized storage and transmission</li>
 *     <li>A lazily evaluated deserialized {@link Document} instance for programmatic access</li>
 * </ul>
 * Exactly one of {@code data} or {@code document} must be supplied during construction; the other will be lazily
 * derived and memoized as needed.
 *
 * @see Document
 */
@Value
@Builder(toBuilder = true)
public class SerializedDocument {

    /**
     * Unique identifier for this document within the collection.
     */
    String id;


    /**
     * Start timestamp (in epoch millis) representing when the document becomes valid.
     */
    Long timestamp;

    /**
     * End timestamp (in epoch millis) representing when the document expires or ends.
     */
    Long end;

    /**
     * Name of the document collection to which this document belongs.
     */
    String collection;

    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    @With
    Supplier<Data<byte[]>> data;

    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    Supplier<Document> document;

    /**
     * Optional short summary of the document, e.g., for display or search previews.
     */
    String summary;

    /**
     * Structured facet entries associated with this document, used for filtering or grouping in queries.
     */
    Set<FacetEntry> facets;

    /**
     * Structured sortable entries used for sorting or filtering.
     */
    Set<SortableEntry> indexes;

    /** Response-only continuation values, transported independently of the persisted document bytes. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    java.util.Map<String, String> collectionSortKeys;

    /** Response-only sort anchor captured before field projection. Never part of persisted document bytes. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    DocumentReference searchReference;

    /**
     * The document metadata reconstructed from the serialized document entries.
     */
    @Getter(lazy = true)
    @JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    Metadata metadata = deserializeDocument().getMetadata();

    /**
     * Constructs a new instance of the SerializedDocument class with the specified parameters.
     *
     * @param id          the unique identifier of the document
     * @param timestamp   the creation timestamp of the document, in milliseconds since epoch
     * @param end         the end timestamp of the document, in milliseconds since epoch, or null if not applicable
     * @param collection  the name of the collection to which the document belongs
     * @param document    the serialized data representing the document
     * @param summary     a brief summary or description of the document
     * @param facets      a set of {@link FacetEntry} objects, representing facet fields and values for searchability
     * @param indexes     a set of {@link SortableEntry} objects, representing fields for sorting and fast range querying
     */
    public SerializedDocument(String id, Long timestamp, Long end, String collection, Data<byte[]> document,
                              String summary, Set<FacetEntry> facets, Set<SortableEntry> indexes) {
        this(id, timestamp, end, collection, new SuppliedData(document), null, summary, facets, indexes, null, null);
    }

    @com.fasterxml.jackson.annotation.JsonCreator
    private static SerializedDocument fromJson(
            @com.fasterxml.jackson.annotation.JsonProperty("id") String id,
            @com.fasterxml.jackson.annotation.JsonProperty("timestamp") Long timestamp,
            @com.fasterxml.jackson.annotation.JsonProperty("end") Long end,
            @com.fasterxml.jackson.annotation.JsonProperty("collection") String collection,
            @com.fasterxml.jackson.annotation.JsonProperty("document") Data<byte[]> document,
            @com.fasterxml.jackson.annotation.JsonProperty("summary") String summary,
            @com.fasterxml.jackson.annotation.JsonProperty("facets") Set<FacetEntry> facets,
            @com.fasterxml.jackson.annotation.JsonProperty("indexes") Set<SortableEntry> indexes,
            @com.fasterxml.jackson.annotation.JsonProperty("collectionSortKeys") java.util.Map<String, String> keys,
            @com.fasterxml.jackson.annotation.JsonProperty("searchReference") DocumentReference reference) {
        return new SerializedDocument(id, timestamp, end, collection, new SuppliedData(document), null,
                                      summary, facets, indexes, keys, reference);
    }

    /**
     * Constructs a {@code SerializedDocument} from a deserialized {@link Document} representation.
     * Automatically extracts and converts its metadata.
     */
    public SerializedDocument(Document document) {
        this(document.getId(), ofNullable(document.getTimestamp()).map(Instant::toEpochMilli).orElse(null),
             ofNullable(document.getEnd()).map(Instant::toEpochMilli).orElse(null),
             document.getCollection(), null, () -> document,
             document.getSummary(), document.getFacets(), document.getSortables(), null, null);
    }

    @SuppressWarnings("unused")
    private SerializedDocument(String id, Long timestamp, Long end, String collection, Supplier<Data<byte[]>> data,
                               Supplier<Document> document, String summary, Set<FacetEntry> facets,
                               Set<SortableEntry> indexes, java.util.Map<String, String> collectionSortKeys,
                               DocumentReference searchReference) {
        if (data == null && document == null) {
            throw new IllegalStateException("Either the serialized data or deserialized document should be supplied");
        }
        this.id = id;
        this.searchReference = searchReference;
        this.collectionSortKeys = collectionSortKeys == null ? java.util.Map.of() : java.util.Map.copyOf(collectionSortKeys);
        this.timestamp = timestamp;
        this.end = end;
        this.collection = collection;
        if (data instanceof SuppliedData supplied && document != null && supplied.derivedView()) {
            // A builder or transformation may supply an independent logical view together with the original bytes.
            this.data = new SuppliedData(supplied.value(), false);
        } else {
            this.data = data == null ? memoize(() -> DefaultDocumentSerializer.INSTANCE.serialize(document.get())) : data;
        }
        this.document = document == null
                ? memoize(() -> {
            Data<byte[]> d = data.get();
            return new Document(id, d.getType(), d.getRevision(), collection,
                                ofNullable(timestamp).map(Instant::ofEpochMilli).orElse(null),
                                ofNullable(end).map(Instant::ofEpochMilli).orElse(null),
                                DefaultDocumentSerializer.INSTANCE.canDeserialize(d)
                                        ? DefaultDocumentSerializer.INSTANCE.deserialize(d)
                                        : Collections.emptyMap(),
                                () -> summary, facets, indexes);
        }) : document;
        this.summary = summary;
        this.facets = facets;
        this.indexes = indexes;
    }

    /**
     * Returns the adjusted end timestamp. If the end is null or invalid (i.e., before the start), the timestamp
     * is returned instead.
     */
    public Long getEnd() {
        return end == null || timestamp == null || end > timestamp ? end : timestamp;
    }

    /**
     * Returns the serialized representation of the document.
     */
    public Data<byte[]> getDocument() {
        return data.get();
    }

    /**
     * Returns directly supplied serialized data without evaluating a lazy source. Empty for documents created from
     * a Document or an arbitrary data supplier, including replacements made through {@code withData(...)}.
     * This identifies the source representation only; callers needing stable bytes must take their own snapshot.
     */
    public Optional<Data<byte[]>> serializedDataIfPresent() {
        return data instanceof SuppliedData supplied ? Optional.ofNullable(supplied.value()) : Optional.empty();
    }

    /**
     * Whether the logical view is known to be derived entirely from the directly supplied bytes and envelope fields.
     * A document with a separately supplied view can expose its own entries or retain finer timestamp precision.
     */
    @JsonIgnore
    public boolean hasDerivedDocumentView() {
        return data instanceof SuppliedData supplied && supplied.derivedView();
    }

    private record SuppliedData(Data<byte[]> value, boolean derivedView) implements Supplier<Data<byte[]>> {
        private SuppliedData(Data<byte[]> value) { this(value, true); }
        @Override public Data<byte[]> get() { return value; }
    }

    /**
     * Returns the number of bytes in the serialized representation of the document.
     */
    public int bytes() {
        byte[] value = getDocument().getValue();
        return value == null ? 0 : value.length;
    }

    /**
     * Creates a new {@code SerializedDocument} instance with the specified collection name.
     * Updates the collection field of the document and its serialized representation if present.
     *
     * @param collection the name of the collection to associate with this document
     * @return a new {@code SerializedDocument} instance with the updated collection
     */
    public SerializedDocument withCollection(String collection) {
        var builder = toBuilder().collection(collection).searchReference(null);
        if (document != null) {
            Document doc = document.get().toBuilder().collection(collection).build();
            builder.document(() -> doc);
        }
        return builder.build();
    }

    /**
     * Returns a retrieval-only view that preserves the complete serialized payload and document identity while
     * discarding all derived search data.
     * <p>
     * The returned document has no text summary, facets or sortable indexes. Its entries and metadata remain available
     * for deserialization, including through a custom document serializer.
     */
    public SerializedDocument withoutSearchIndexes() {
        Supplier<Document> retrievalDocument = memoize(() -> deserializeDocument()
                .toBuilder()
                .summary(() -> null)
                .facets(Collections.emptySet())
                .sortables(Collections.emptySet())
                .build());
        return new SerializedDocument(
                id, timestamp, end, collection, data,
                retrievalDocument, null,
                Collections.emptySet(), Collections.emptySet(), null, null);
    }

    /** Filters response fields while retaining the original continuation position. */
    public SerializedDocument project(SearchDocuments search) {
        return project(search, search.computePathFilter());
    }

    /** Projects a hit with a path predicate shared by all hits in the request. */
    public SerializedDocument project(SearchDocuments search, java.util.function.Predicate<Document.Path> pathFilter) {
        var reference = DocumentReference.from(this, search.getSorting(), search.isCollectionValueSorting());
        var projected = search.isCollectionValueSorting()
                ? SearchValue.project(this, search.getSorting(), pathFilter)
                : new SerializedDocument(deserializeDocument().filterPaths(pathFilter))
                        .toBuilder().indexes(indexes).build();
        return projected.toBuilder().searchReference(reference).build();
    }

    /**
     * Returns the deserialized document view.
     */
    public Document deserializeDocument() {
        return document.get();
    }
}
