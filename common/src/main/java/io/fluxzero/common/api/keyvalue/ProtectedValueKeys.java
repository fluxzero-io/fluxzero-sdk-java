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

    /** Recover managed references omitted by an older writer, without decoding ordinary event payloads. */
    public static void recoverMissing(CommitModels commit, String namespace, java.util.function.UnaryOperator<String> normalize) {
        var supplied = commit.getProtectedValueKeys();
        List<List<String>> keys = null;
        var steps = commit.getSubsteps();
        for (int i = 0; i < steps.size(); i++) {
            SerializedMessage event = steps.get(i).getEvent();
            if (event == null || event.getIndex() != null || !event.metadataContainsKey("$protectedData")) { continue; }
            List<String> references = localKeys(event, namespace, normalize);
            if (!references.isEmpty()) {
                if (!supplied.isEmpty() && supplied.get(i).equals(references)) { continue; }
                if (keys == null) {
                    keys = supplied.isEmpty() ? new ArrayList<>(Collections.nCopies(steps.size(), List.of()))
                            : new ArrayList<>(supplied);
                }
                keys.set(i, references);
            }
        }
        if (keys != null) { commit.setProtectedValueKeys(keys); }
    }

    private static List<String> localKeys(SerializedMessage event, String namespace,
                                          java.util.function.UnaryOperator<String> normalize) {
        List<String> keys = from(event.getMetadata());
        String owner = event.getMetadataValue("$protectedDataNamespace");
        if (!keys.isEmpty() && (owner == null || owner.isBlank() || !normalize.apply(owner).equals(namespace))) {
            throw new IllegalArgumentException("Cannot verify protected event namespace");
        }
        return keys;
    }

    /**
     * A migration may originate from an older client. The event already loaded by the store is authoritative
     * for the single existing-event step, even when the submitted copy lacks its original metadata.
     */
    public static void restoreLinkedEvent(CommitModels commit, SerializedMessage stored, String namespace,
                                          java.util.function.UnaryOperator<String> normalize) {
        if (stored == null) { return; }
        List<String> keys = stored.metadataContainsKey("$protectedData") ? localKeys(stored, namespace, normalize) : List.of();
        if (keys.isEmpty() && commit.getProtectedValueKeys().isEmpty()) { return; }
        for (int i = 0; i < commit.getSubsteps().size(); i++) {
            var step = commit.getSubsteps().get(i);
            if (step.getEvent() != null && stored.getIndex().equals(step.getEvent().getIndex())) {
                List<List<String>> updated = commit.getProtectedValueKeys().isEmpty()
                        ? new ArrayList<>(Collections.nCopies(commit.getSubsteps().size(), List.of()))
                        : new ArrayList<>(commit.getProtectedValueKeys());
                updated.set(i, keys);
                commit.setProtectedValueKeys(updated);
                return;
            }
        }
    }
}
