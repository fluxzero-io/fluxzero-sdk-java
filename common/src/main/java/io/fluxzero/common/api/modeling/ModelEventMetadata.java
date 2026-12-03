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

/**
 * Reserved metadata keys identifying events emitted by an independent-model commit.
 *
 * <p>These four fields describe one committed Model change, not trace or correlation context. Standard
 * request-to-event metadata inheritance excludes them; a new Model commit supplies its own identity.
 * Applications should not copy them onto independent derived facts. An explicitly forwarded logical message
 * retains its metadata and the receiving handler's existing read semantics.</p>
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

    /** Canonical property-qualified Model references observed by this substep, encoded as a JSON string map. */
    public static final String ALIAS_BINDINGS = "$modelAliasBindings";

    /**
     * Comma-separated internal cascade substeps caused by this event. Complete Graph-change handlers observe their
     * targets at those substeps' own boundaries; ordinary payload handlers retain {@link #SUBSTEP}.
     */
    public static final String CASCADE_SUBSTEPS = "$modelCascadeSubsteps";

    /** Returns the bounded, ordered cascade references, rejecting malformed or backward references. */
    public static List<Integer> cascadeSubsteps(Metadata metadata) {
        String value = metadata == null ? null : metadata.get(CASCADE_SUBSTEPS);
        if (value == null) {
            return List.of();
        }
        ModelReadBoundary boundary = readBoundary(metadata);
        if (boundary == null || value.length() > 60_000) {
            throw new IllegalArgumentException("Invalid Model cascade references");
        }
        List<Integer> result = new ArrayList<>();
        int preceding = boundary.substep();
        for (String field : value.split(",", -1)) {
            int substep = Integer.parseInt(field);
            if (substep <= preceding) {
                throw new IllegalArgumentException("Invalid Model cascade substep " + substep);
            }
            result.add(substep);
            preceding = substep;
        }
        return List.copyOf(result);
    }

    /**
     * Returns the commit boundary carried by {@code metadata}, or {@code null} when it is not a Model event.
     *
     * <p>This method parses metadata only; it does not establish a handler's read context. In particular,
     * finding these keys on a custom message does not make its ordinary Model or Graph reads historical.</p>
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
     * Returns the Model boundary carried by a Model event, or falls back to an existing global event index.
     *
     * <p>The fallback lets events that predate Model metadata address state reconstructed from that same published
     * event. Without migration coordination, an event without a Model mapping retains ordinary current-state behavior.
     * A repository configured with {@code followPublishedEventMigration} may instead wait for the mapping or reject a
     * processed event that produced none. An event index is never interpreted as a Model state index.</p>
     */
    public static ModelReadBoundary readBoundary(
            Metadata metadata, MessageType messageType, Long messageIndex) {
        ModelReadBoundary boundary = readBoundary(metadata);
        return boundary != null
               || messageType != MessageType.EVENT
               || messageIndex == null
                ? boundary : ModelReadBoundary.eventOrCurrent(messageIndex);
    }

    private ModelEventMetadata() {
    }
}
