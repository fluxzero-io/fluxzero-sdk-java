/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Per-node search configuration, independent of activation through {@link Model#searchable()}.
 * A node included by a searchable ancestor uses its own collection and timestamp settings.
 */
@Documented
@Target({})
@Retention(RetentionPolicy.RUNTIME)
public @interface SearchSettings {
    /**
     * Whether a searchable scope started at this Model includes composed descendants.
     * <p>
     * Defaults to {@code true}. Setting this to {@code false} limits this Model's own root scope to itself; it does
     * not veto inclusion of this Model in a broader searchable ancestor scope. Descendant traversal still follows only
     * composed parent relationships, and {@link Parent#propagateSearch()} may block propagation across individual edges.
     */
    boolean includeDescendants() default true;

    /** Canonical node collection. Blank retains the stable internal collection derived from the logical Model name. */
    String collection() default "";

    /** Optional property path used as the document's start timestamp. */
    String timestampPath() default "";

    /** Optional property path used as the document's end timestamp. */
    String endPath() default "";

    /**
     * How long search documents of this Model are retained after their end timestamp, as an ISO-8601 duration in days
     * or smaller units, such as {@code "P90D"}. Without timestamp paths, that is the time since the Model last changed.
     * <p>
     * Only the search document is removed: the Model itself can still be loaded, and its document returns when the
     * Model changes or is reindexed with {@link Graph#reindex()}. If the document has already expired, first disable or
     * extend retention, as it is otherwise removed again. Until the document returns,
     * {@link io.fluxzero.sdk.Fluxzero#loadCurrentModelState(String, Class)} fails, because it reads that document.
     * Retention requires event-sourced persistence, as the documents of other Models hold their state. Models that ever
     * changed without storing the event are kept. If the namespace had Models before Fluxzero Runtime 2.16, they are
     * all kept until the Runtime has completed its backfill of Model events.
     * <p>
     * Before switching a Model to {@link ModelPersistence#DOCUMENT} only, use {@code "-"} in a separate deployment.
     * Once all old instances have stopped, disable retention using
     * {@link io.fluxzero.sdk.persisting.search.DocumentStore#setRetentionTime} as well, and then reindex the Models
     * without a document.
     * <p>
     * A stored Graph projection remains searchable after the document of its root is removed, until something in it
     * changes: that Graph is then removed as well, until the document returns. A child without a document is left out
     * when a stored Graph is updated. A {@link io.fluxzero.sdk.tracking.handling.HandleDocument} method for a
     * {@link Graph} does not receive a Model while its document is missing. SDK versions without this setting report
     * the Model as deleted to such methods, so upgrade those applications first.
     * <p>
     * The value is sent when a Model of this type is first committed or reindexed. It follows the same rules as
     * {@link io.fluxzero.sdk.persisting.search.Searchable#retention()}: every application instance sends one value per
     * collection and namespace, the last value set wins, an empty value leaves the current setting in place, and
     * {@code "-"} disables retention. The property {@code fluxzero.search.retention.<collection>} replaces this value
     * too. It ends with the name that {@link io.fluxzero.sdk.persisting.search.DocumentStore#determineCollection}
     * returns for the type: without a configured collection, that is not the name of the Model. An invalid value makes
     * the Model itself invalid, unless it contains a property placeholder: then an error is logged and the current
     * setting stays in place.
     */
    String retention() default "";
}
