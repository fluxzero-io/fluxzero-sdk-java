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

package io.fluxzero.common.api.keyvalue;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Recognizes managed references on the wire. The store must still verify ownership of the actual value. */
public final class ProtectedValueKeys {
    /** Namespace reserved for new, message-owned technical keys. */
    public static final String PREFIX = "fz-protected-1:";

    private ProtectedValueKeys() {}

    /** Returns the distinct managed references from the final event or command. */
    public static List<String> from(Metadata metadata) {
        String encoded = metadata.get("$protectedData");
        if (encoded == null || !encoded.contains(PREFIX)) { return List.of(); }
        Map<?, ?> fields = metadata.get("$protectedData", Map.class);
        return fields.values().stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(key -> key.startsWith(PREFIX)).distinct().toList();
    }

    /** Returns the managed keys actually referenced by this event, independent of the Model namespace. */
    public static List<String> fromEvent(SerializedMessage event) {
        return event == null || !event.metadataContainsKey("$protectedData") ? List.of() : from(event.getMetadata());
    }

    /**
     * Derives local references in step order, using the durable source of migrated events. Foreign and
     * ambiguous references remain readable by consumers but cannot authorize a change to this store.
     * An empty result avoids allocation on ordinary Model commits.
     */
    public static List<List<String>> localReferences(CommitModels commit, String namespace,
                                                      UnaryOperator<String> normalize,
                                                      Map<Long, SerializedMessage> existingEvents) {
        List<List<String>> result = null;
        var steps = commit.getSubsteps();
        for (int i = 0; i < steps.size(); i++) {
            SerializedMessage event = steps.get(i).getEvent();
            if (event != null && event.getIndex() != null) {
                event = existingEvents.get(event.getIndex());
            }
            List<String> keys = fromEvent(event);
            if (keys.isEmpty()) { continue; }
            String owner = event.getMetadataValue("$protectedDataNamespace");
            if (owner == null || owner.isBlank() || !namespace.equals(normalize.apply(owner))) { continue; }
            if (result == null) { result = new ArrayList<>(Collections.nCopies(steps.size(), List.of())); }
            result.set(i, keys);
        }
        return result == null ? List.of() : result;
    }
}
