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

package io.fluxzero.common.api.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Reserved metadata keys identifying events emitted by an independent-model commit.
 *
 * <p>Like all reserved {@code $}-prefixed metadata, these keys are not part of standard request-to-event metadata
 * inheritance. Explicit outgoing metadata remains intact.</p>
 */
public final class ModelEventMetadata {

    /**
     * Durable idempotency identity of the model commit that emitted an event.
     */
    public static final String COMMIT_ID = "$modelCommitId";

    /**
     * Ordered substep within the model commit.
     */
    public static final String SUBSTEP = "$modelCommitSubstep";

    /**
     * Canonical Model references observed by this substep, encoded as a JSON string map. Property-qualified entries hold
     * the Model that an alias property selected. Entries that start with {@code $alias:} hold the Model that a lookup in
     * an {@code @Apply} method, or one of its Model parameters, selected through an alias, or an empty id if it found
     * nothing. They end with a 16-bit hash of the lookup, never with the looked-up value. Readers ignore entries they do
     * not know.
     */
    public static final String ALIAS_BINDINGS = "$modelAliasBindings";

    /**
     * Comma-separated internal cascade substeps caused by this event. Complete Graph-change handlers observe their
     * targets at those substeps' own boundaries; ordinary payload handlers retain {@link #SUBSTEP}.
     */
    public static final String CASCADE_SUBSTEPS = "$modelCascadeSubsteps";

    /**
     * Comma-separated other substeps with changes that this event reports. An update that changes Models through their
     * Graphs is published once, while these changes are stored in substeps of their own. Handlers of the event observe
     * the state after the last of them. Without this key, the event reports the changes of {@link #SUBSTEP}.
     */
    public static final String CHANGE_SUBSTEPS = "$modelChangeSubsteps";

    /** Immutable metadata keys scoped to one committed Model change. */
    public static final Set<String> IDENTITY_KEYS = Set.of(
            COMMIT_ID, SUBSTEP, ALIAS_BINDINGS, CASCADE_SUBSTEPS, CHANGE_SUBSTEPS);

    /** Returns the bounded, ordered cascade references, rejecting malformed or backward references. */
    public static List<Integer> cascadeSubsteps(Metadata metadata) {
        return substeps(metadata, CASCADE_SUBSTEPS, false);
    }

    /** Returns the ordered substeps with the changes that an event reports, its own substep included. */
    public static List<Integer> changeSubsteps(Metadata metadata) {
        List<Integer> others = substeps(metadata, CHANGE_SUBSTEPS, true);
        return Stream.concat(Stream.of(readBoundary(metadata).substep()), others.stream()).sorted().toList();
    }

    private static List<Integer> substeps(Metadata metadata, String key, boolean preceding) {
        String value = metadata == null ? null : metadata.get(key);
        if (value == null) {
            return List.of();
        }
        ModelReadBoundary boundary = readBoundary(metadata);
        if (boundary == null || value.length() > 60_000) {
            throw new IllegalArgumentException("Invalid Model substep references");
        }
        List<Integer> result = new ArrayList<>();
        int previous = preceding ? -1 : boundary.substep();
        for (String field : value.split(",", -1)) {
            int substep = Integer.parseInt(field);
            if (substep <= previous || substep == boundary.substep()) {
                throw new IllegalArgumentException("Invalid Model substep " + substep);
            }
            result.add(substep);
            previous = substep;
        }
        return List.copyOf(result);
    }

    /**
     * Returns the commit boundary carried by {@code metadata}, or {@code null} when it is not a Model event.
     *
     * <p>Parsing does not change the active read boundary.</p>
     */
    public static ModelReadBoundary readBoundary(Metadata metadata) {
        if (metadata == null) {
            return null;
        }
        String commitId = metadata.get(COMMIT_ID);
        String value = metadata.get(SUBSTEP);
        if (commitId == null || value == null) {
            return null;
        }
        try {
            return ModelReadBoundary.commit(commitId, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid model commit substep " + value, e);
        }
    }

    /**
     * Returns the Model boundary after the changes that an event reports, or falls back to an existing global event index.
     *
     * <p>The fallback lets events that predate Model metadata address state reconstructed from that same published
     * event. Without migration coordination, an event without a Model mapping retains ordinary current-state behavior.
     * A repository configured with {@code followPublishedEventMigration} may instead wait for the mapping or reject a
     * processed event that produced none. An event index is never interpreted as a Model state index.</p>
     */
    public static ModelReadBoundary readBoundary(
            Metadata metadata, MessageType messageType, Long messageIndex) {
        ModelReadBoundary boundary = readBoundary(metadata);
        if (boundary != null && metadata.containsKey(CHANGE_SUBSTEPS)) {
            return ModelReadBoundary.commit(boundary.commitId(), changeSubsteps(metadata).getLast());
        }
        return boundary != null
               || messageType != MessageType.EVENT
               || messageIndex == null
                ? boundary : ModelReadBoundary.eventOrCurrent(messageIndex);
    }

    private ModelEventMetadata() {
    }
}
