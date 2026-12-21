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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.FileWatcher;
import io.fluxzero.sdk.common.ClientUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.List;

/** Only fixed messages and numeric status fields belong here. Never include a path, value or parser exception. */
final class ConfigurationDiagnostics {
    private static final Logger log = LoggerFactory.getLogger("io.fluxzero.diagnostics.configuration");

    static void warn(String message) {
        report(Level.WARN, message, List.of());
    }

    static void report(int index, int sources, FileWatcher.Update update) {
        var fields = new ArrayList<KeyValuePair>(6);
        fields.add(new KeyValuePair("revision", update.revision()));
        if (sources > 1) {
            fields.add(new KeyValuePair("source", index + 1));
        }
        if (update.revision() != update.appliedRevision() || update.status() == FileWatcher.Status.UNAVAILABLE
            || update.status() == FileWatcher.Status.STALE) {
            fields.add(new KeyValuePair("appliedRevision", update.appliedRevision()));
        }
        if (update.status() == FileWatcher.Status.APPLIED || update.status() == FileWatcher.Status.REMOVED) {
            if (update.modifiedAt() != null) {
                fields.add(new KeyValuePair("modifiedAt", update.modifiedAt().toEpochMilli()));
            }
            fields.add(new KeyValuePair("observedAt", update.observedAt().toEpochMilli()));
            fields.add(new KeyValuePair("appliedAt", update.appliedAt().toEpochMilli()));
        }
        report(update.level(), switch (update.status()) {
            case APPLIED -> "Configuration applied";
            case REMOVED -> "Optional configuration removed";
            case UNCHANGED -> "Configuration unchanged";
            case UNAVAILABLE -> "Configuration unavailable";
            case REJECTED -> "Configuration rejected";
            case STALE -> "Configuration still invalid or unavailable";
            case RECOVERED -> "Configuration restored";
            case POLLING -> "Directory watch unavailable, checking the configuration file periodically";
            case WATCHING -> "Configuration directory watch restored";
            case CHECK_FAILED -> "Periodic configuration checks unavailable, manual refresh remains available";
        }, fields);
    }

    private static void report(Level level, String message, List<KeyValuePair> fields) {
        boolean problem = level == Level.WARN || level == Level.ERROR;
        try {
            if (log.isEnabledForLevel(level)) {
                var event = log.atLevel(level);
                if (level == Level.WARN) {
                    event.addMarker(ClientUtils.ignoreMarker);
                }
                fields.forEach(field -> event.addKeyValue(field.key, field.value));
                event.log(message);
                return;
            }
        } catch (RuntimeException | AssertionError | StackOverflowError ignored) {
            // A broken logging backend must not change the result of a refresh.
        }
        if (problem) {
            try {
                System.err.println("Fluxzero " + level + " " + message + " " + fields);
            } catch (RuntimeException | AssertionError | StackOverflowError ignored) {
                // Both diagnostic outputs are unavailable.
            }
        }
    }
}
