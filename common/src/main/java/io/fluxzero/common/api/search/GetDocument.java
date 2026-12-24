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

package io.fluxzero.common.api.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.modeling.ModelIdentifierMetric;
import lombok.EqualsAndHashCode;
import lombok.Value;
import lombok.With;

import java.beans.ConstructorProperties;

/**
 * Request to fetch a single document from the search store by ID and collection.
 * <p>
 * This is typically used to retrieve the latest indexed version of a document for inspection or
 * further processing. If no document is found, an empty result is returned.
 */
@EqualsAndHashCode(callSuper = true)
@Value
public class GetDocument extends Request implements ModelIdentifierMetric {
    /**
     * The unique ID of the document to fetch.
     */
    String id;

    /**
     * The collection in which the document is stored.
     */
    String collection;

    /**
     * Whether the result should include the durable Model head stored atomically with a direct
     * Model document. Ordinary document reads leave this disabled.
     */
    boolean includeModelHead;

    /** Require proof that the returned body still belongs to the durable Model fence; old Runtimes cannot attest it. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    boolean verifyModelState;

    /** Ask the store to attach the materialized body version to the returned Model head. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    boolean includeDocumentVersion;

    /**
     * Report a live Model whose document has been removed like a Model that has never existed, without a document and
     * head, instead of failing. Only suitable if the events of the Model are authoritative: otherwise the removed
     * document held its state.
     */
    @With
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    boolean allowMissingDocument;

    public GetDocument(String id, String collection) {
        this(id, collection, false);
    }

    public GetDocument(String id, String collection, boolean includeModelHead) {
        this(id, collection, includeModelHead, false);
    }

    public GetDocument(String id, String collection, boolean includeModelHead, boolean verifyModelState) {
        this(id, collection, includeModelHead, verifyModelState, false);
    }

    public GetDocument(String id, String collection, boolean includeModelHead, boolean verifyModelState,
                       boolean includeDocumentVersion) {
        this(id, collection, includeModelHead, verifyModelState, includeDocumentVersion, false);
    }

    @ConstructorProperties({"id", "collection", "includeModelHead", "verifyModelState", "includeDocumentVersion",
            "allowMissingDocument"})
    public GetDocument(String id, String collection, boolean includeModelHead, boolean verifyModelState,
                       boolean includeDocumentVersion, boolean allowMissingDocument) {
        this.allowMissingDocument = allowMissingDocument;
        this.includeDocumentVersion = includeDocumentVersion;
        this.id = id;
        this.collection = collection;
        this.includeModelHead = includeModelHead;
        if (verifyModelState && !includeModelHead) {
            throw new IllegalArgumentException("Verified Model state requires its durable head");
        }
        this.verifyModelState = verifyModelState;
    }

    /**
     * This request is its own metric. The document identifier is the Model identifier when a Model is read from its
     * document, and the request cannot tell such a read apart from another, so without Model identifiers the document
     * identifier is left out of every document read; the collection and read options remain.
     */
    @Override
    public Object withoutModelIdentifiers() {
        return new Metric(collection, includeModelHead, verifyModelState, includeDocumentVersion, allowMissingDocument);
    }

    /** One document read, without the document it reads. */
    public record Metric(String collection, boolean includeModelHead, boolean verifyModelState,
                         boolean includeDocumentVersion, boolean allowMissingDocument) {}
}
