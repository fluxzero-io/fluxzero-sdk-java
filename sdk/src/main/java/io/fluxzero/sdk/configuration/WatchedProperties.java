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
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.WatchedFile;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.FluxzeroAdditionalPropertiesSource.LiveFiles;
import io.fluxzero.sdk.Fluxzero;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/** Application-local snapshots. Each file is validated against the other files in declared order. */
final class WatchedProperties extends DecryptingPropertySource {
    private final LiveFiles files;
    private final boolean fixture;
    private Map<String, String> startup = Map.of();
    private final Map<Integer, WatchedFile> subscriptions = new HashMap<>();
    private final Set<Integer> rejected = new HashSet<>();
    private final Map<Integer, Properties> ready = new HashMap<>();
    private final DecryptingPropertySource base;
    private final ReentrantLock batchValidator = new ReentrantLock();
    private final Map<Integer, FileWatcher.Update> metrics = new HashMap<>();
    private Clock clock;
    private FileWatcher watcher;
    private volatile Fluxzero owner;
    private final Instant[] appliedAt;
    private volatile Snapshot current;
    private boolean closed;

    private record Snapshot(Properties[] layers, DecryptingPropertySource source) {}

    WatchedProperties(LiveFiles files, DecryptingPropertySource base, boolean fixture) {
        super(base, base.getEncryption());
        this.files = files;
        this.base = base;
        this.fixture = fixture;
        current = new Snapshot(files.fixedLayers(), null);
        appliedAt = new Instant[current.layers.length];
    }

    FileWatcher.Limits limits() {
        return files.limits();
    }

    synchronized Map<Integer, FileWatcher.Update> metrics() {
        return current.source == null ? Map.of() : Map.copyOf(metrics);
    }

    @Override
    public String get(String name) {
        return snapshot().get(name);
    }

    DecryptingPropertySource snapshot() {
        var source = current.source;
        return source == null ? base : source;
    }

    @Override
    public String substituteProperties(String template) {
        return snapshot().substituteProperties(template);
    }

    @Override
    public Properties substituteProperties(Properties properties) {
        return snapshot().substituteProperties(properties);
    }

    FileWatcher watcher() {
        return watcher;
    }

    // Register before reading, so changes during component construction cannot fall into a gap.
    DecryptingPropertySource start(TaskScheduler scheduler) {
        clock = scheduler.clock();
        watcher = new FileWatcher(scheduler, ApplicationProperties.watchSettings(this),
                                  update -> execute(update::log));
        for (int i = 0; i < appliedAt.length; i++) {
            int index = i;
            var path = files.watchedPath(i);
            if (path != null) {
                var file = watcher.watch(path, change -> execute(() -> apply(index, change)),
                                         update -> execute(() -> report(index, update)));
                var initial = file.lastUpdate();
                if (initial == null || initial.appliedRevision() == 0) {
                    throw new IllegalArgumentException("Cannot load configuration source " + (i + 1));
                }
                subscriptions.put(i, file);
            }
        }
        try {
            return activate(Map.of());
        } catch (RuntimeException | StackOverflowError e) {
            throw new IllegalArgumentException("Cannot resolve watched configuration");
        }
    }

    boolean attached() {
        return owner != null;
    }

    void attach(Fluxzero application) {
        application.beforeShutdown(this::close);
        Map<Integer, FileWatcher.Update> initial;
        synchronized (this) {
            owner = application;
            initial = Map.copyOf(metrics);
        }
        initial.forEach((source, update) ->
                ConfigurationDiagnostics.report(source - 1, appliedAt.length, update, fixture));
    }

    private void execute(ThrowingRunnable task) {
        var application = owner;
        if (application == null) {
            ObjectUtils.run(task);
        } else {
            application.execute(f -> task.run());
        }
    }

    void close() {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        if (watcher != null) {
            watcher.close();
        }
    }

    private void report(int index, FileWatcher.Update update) {
        synchronized (this) {
            if (closed) {
                return;
            }
            if (update.recordsOutcome()) {
                if (update.status() == FileWatcher.Status.RECOVERED) {
                    rejected.remove(index);
                }
                update = activated(index, update);
                var previous = metrics.put(index + 1, update);
                if (owner == null) {
                    notifyAll();
                    if (update.appliedRevision() > 0) {
                        return;
                    }
                }
                if (repeatedFailure(previous, update)) {
                    return;
                }
            }
        }
        ConfigurationDiagnostics.report(index, appliedAt.length, update, false);
    }

    private static boolean repeatedFailure(FileWatcher.Update previous, FileWatcher.Update update) {
        return previous != null && (update.status() == FileWatcher.Status.REJECTED
                                    || update.status() == FileWatcher.Status.UNAVAILABLE)
               && switch (previous.status()) {
                   case REJECTED, UNAVAILABLE, STALE -> true;
                   default -> false;
               };
    }

    // File delivery and property activation are distinct, especially for forward references at startup.
    private FileWatcher.Update activated(int index, FileWatcher.Update update) {
        return new FileWatcher.Update(update.status(), update.revision(), update.appliedRevision(),
                                      update.modifiedAt(), update.observedAt(), appliedAt[index]);
    }

    private void apply(int index, FileWatcher.Change change) throws Exception {
        Properties candidate = files.read(index, change);
        if (current.source == null && stage(index, candidate)) {
            return;
        }
        if (subscriptions.size() == 1 || !applyTogether(index, candidate)) {
            activate(Map.of(index, candidate));
        }
    }

    // Before publication only the staging array is mutable. Validation always works on a copy.
    private synchronized boolean stage(int index, Properties candidate) {
        if (current.source != null) {
            return false;
        }
        current.layers[index] = candidate;
        current = new Snapshot(current.layers, null); // invalidate an in-flight initial validation
        metrics.remove(index + 1); // the new revision arrives with the delivery notification
        return true;
    }

    // Group already pending replacements only when keys and dependencies cannot move between files.
    private boolean applyTogether(int index, Properties candidate) throws InterruptedException {
        Properties previous = current.layers[index];
        if (!previous.keySet().equals(candidate.keySet()) || hasReferences(previous) || hasReferences(candidate)) {
            return false;
        }
        synchronized (this) {
            ready.put(index, candidate);
        }
        boolean locked = false;
        try {
            // Only wait behind an active validation. Bypass a stalled custom lookup after 10 ms.
            locked = batchValidator.tryLock(10, MILLISECONDS);
            if (locked) {
                Map<Integer, Properties> group;
                synchronized (this) {
                    if (!ready.containsKey(index)) {
                        return current.layers[index] == candidate;
                    }
                    group = Map.copyOf(ready);
                }
                activate(group);
            }
        } finally {
            synchronized (this) {
                ready.remove(index);
            }
            if (locked) {
                batchValidator.unlock();
            }
        }
        return current.layers[index] == candidate;
    }

    private static boolean hasReferences(Properties values) {
        return values.values().stream().anyMatch(value -> value.toString().contains("${"));
    }

    // A withdrawn participant may already be processing its next update. Check before retry and commit.
    private boolean cancelled(Map<Integer, Properties> changes) {
        if (closed) {
            throw new IllegalStateException("Configuration source closed");
        }
        return changes.size() > 1 && changes.entrySet().stream()
                .anyMatch(e -> ready.get(e.getKey()) != e.getValue());
    }

    // Startup waits for each staged file to report its revision. Callbacks never wait for startup.
    private void awaitRevisions() {
        while (!closed && metrics.size() < subscriptions.size()) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static Map<String, String> startupDefaults(DecryptingPropertySource source) {
        // An uppercase key on an exact-only source must not opt in to versioned defaults.
        String version = source.get(ApplicationProperties.DEFAULTS_VERSION_PROPERTY);
        var result = new HashMap<String, String>();
        result.put(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version);
        result.put("FLUXZERO_DEFAULTS_VERSION", version == null ? null : source.get("FLUXZERO_DEFAULTS_VERSION"));
        return result;
    }

    private DecryptingPropertySource activate(Map<Integer, Properties> changes) {
        while (true) {
            Snapshot snapshot;
            Properties[] next;
            synchronized (this) {
                if (current.source == null) {
                    awaitRevisions();
                }
                if (cancelled(changes)) {
                    return null;
                }
                snapshot = current;
                next = snapshot.layers.clone();
                changes.forEach((i, layer) -> next[i] = layer);
            }
            DecryptingPropertySource resolved;
            Map<String, String> pinned;
            try {
                resolved = files.resolve(next, startup);
                pinned = snapshot.source == null ? startupDefaults(resolved) : startup;
            } catch (RuntimeException | AssertionError | StackOverflowError e) {
                synchronized (this) {
                    if (snapshot != current) {
                        continue;
                    }
                    if (changes.size() > 1) {
                        // Each participant retries its own file after a rejected combination.
                        changes.forEach((i, value) -> ready.computeIfPresent(i, (k, v) -> v == value ? null : v));
                        return null;
                    }
                    rejected.addAll(changes.keySet());
                }
                throw e;
            }
            var now = clock.instant();
            synchronized (this) {
                if (cancelled(changes)) {
                    return null;
                }
                if (snapshot != current) {
                    continue;
                }
                if (snapshot.source == null) {
                    startup = pinned;
                    Arrays.fill(appliedAt, now);
                    metrics.replaceAll((source, update) -> activated(source - 1, update));
                }
                changes.keySet().forEach(i -> {
                    appliedAt[i] = now;
                    ready.remove(i);
                });
                current = new Snapshot(next, resolved);
                rejected.removeAll(changes.keySet());
                // A previously unresolved reference can now be valid without new bytes on disk.
                rejected.forEach(i -> subscriptions.get(i).requestRefresh());
                return resolved;
            }
        }
    }

    boolean refresh() {
        return current.source != null && WatchedFile.refreshAll(subscriptions.values());
    }
}
