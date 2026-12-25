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

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.sdk.Fluxzero;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Indicates that instances of the annotated type should be indexed for search within Fluxzero.
 * <p>
 * This annotation provides metadata to guide how an object is serialized and stored in a search index, including
 * which collection it belongs to and how timestamps are derived. Annotating a class with {@code @Searchable} enables
 * it to be stored and queried using {@link io.fluxzero.sdk.persisting.search.DocumentStore}.
 * <p>
 * This annotation can also be used as a meta-annotation to define custom searchable types with preconfigured values.
 * Independent Models use their dedicated {@link io.fluxzero.sdk.modeling.SearchSettings} configuration instead;
 * their {@link io.fluxzero.sdk.modeling.ModelPersistence} set determines whether a direct document exists.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * @Searchable(collection = "projects", timestampPath = "createdAt")
 * public class Project {
 *     @EntityId String id;
 *     Instant createdAt;
 *     String name;
 * }
 * }</pre>
 *
 * <h3>Searchable value classes can be published using:</h3>
 * <ul>
 *     <li>{@link io.fluxzero.sdk.Fluxzero#index(Object)}</li>
 *     <li>{@link io.fluxzero.sdk.persisting.search.DocumentStore}</li>
 * </ul>
 *
 * @see io.fluxzero.sdk.persisting.search.DocumentStore
 * @see io.fluxzero.sdk.persisting.search.IndexOperation
 */
@Documented
@Target({ElementType.ANNOTATION_TYPE, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface Searchable {

    /**
     * Whether the annotated type should be included in search indexing.
     * <p>
     * Set to {@code false} to explicitly opt out of indexing even if other settings are present.
     */
    boolean searchable() default true;

    /**
     * The name of the collection where instances of this class should be indexed.
     * <p>
     * If left blank, the collection name will default to the simple class name (e.g., {@code Project}).
     */
    String collection() default "";

    /**
     * A path expression used to extract the primary timestamp from the object for indexing.
     * <p>
     * This timestamp is used for sorting, querying ranges, and time-based document retrieval.
     * The path can point to a property (e.g., {@code "createdAt"}).
     * <p>
     * If an {@code endPath} is not provided, the document will be stored with both the start and end
     * equal to the timestamp extracted via this path. This is useful to represent point-in-time events
     * (e.g., a complaint submission) versus open-ended reference data (e.g., a record that is active
     * from a certain moment onward).
     */
    String timestampPath() default "";

    /**
     * A path expression used to extract an optional end timestamp from the object.
     * <p>
     * If set, this value is stored alongside the main timestamp to define a time window. This can be useful
     * to model data that is valid between two moments in time. If left empty, the start timestamp is also used as the end.
     */
    String endPath() default "";

    /**
     * How long documents in this type's {@link #collection()} are retained, as an ISO-8601 duration in days or smaller
     * units, such as {@code "P7D"}. Documents are removed some time after their end timestamp is older than this
     * duration. Documents without an end timestamp are kept, so set {@link #timestampPath()} or {@link #endPath()}, or
     * pass timestamps when indexing. {@link DocumentStore} ignores these paths when a list of objects is indexed
     * together with a collection name, or with {@code indexIfNotExists}.
     * <p>
     * This is shorthand for {@link DocumentStore#setRetentionTime(Object, java.time.Duration)}. Each application
     * instance sends one value per collection and namespace: that of the first type written to its annotated
     * collection, unless the instance already set a retention time for that collection explicitly. So types that share
     * a collection should declare the same value. It is sent again after the instance deleted the collection. The last
     * value set by any instance wins, so after a rolling deployment the old value may still apply. Set a longer
     * retention time in code as well, once all old instances have stopped. Writing this type to another collection does
     * not affect that collection. If the value is invalid or cannot be sent, an error is logged and it is not sent
     * again until the application restarts.
     * <p>
     * If left empty, nothing is sent and the collection keeps its current setting: removing a previously configured
     * value does <em>not</em> disable retention. Use {@code "-"} to disable it.
     * <p>
     * The property {@code fluxzero.search.retention.<collection>}, ending with the exact name of the collection,
     * replaces this value. It is sent on the first write of any type to that collection.
     * <p>
     * This value is ignored for a {@link io.fluxzero.sdk.tracking.handling.Stateful} handler, as removing its document
     * removes the handler instance. For a {@link io.fluxzero.sdk.modeling.Model}, use
     * {@link io.fluxzero.sdk.modeling.SearchSettings#retention()} instead.
     */
    String retention() default "";
}
