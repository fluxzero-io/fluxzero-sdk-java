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

package io.fluxzero.common;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

/**
 * Watches local files. The default observer logs through SLF4J. Its provider controls error publication.
 * Registrations may be added after startup, including for files that do not exist yet. Each
 * filesystem shares one watch service across all active directories. Cancelling the last
 * subscriber releases the corresponding directory key and any unused service.
 * When directory notifications resume, all existing subscriptions in that directory are rechecked.
 * This also applies when registering another file restores notifications.
 * The caller owns the scheduler and closes the watcher before shutting it down.
 * <p>
 * Publish complete files by atomic replacement. Notifications are hints and may be coalesced.
 * The configured parent and writer are trusted. Use FILE to avoid directory listing on platforms whose JDK
 * implements notifications by polling directory entries. FILE still requires traversal permission.
 * A relative link {@code name -> alias/name} can point through a second relative link
 * {@code alias -> version} in that parent. Publish a complete, immutable version directory
 * before atomically switching the alias. This requires secure relative directory access.
 * A SHA-256 digest of the bytes detects changes even when modification times stay equal.
 * <pre>{@code
 * var watcher = new FileWatcher(scheduler);
 * var subscription = watcher.watch(path, change -> {
 *     if (change instanceof FileWatcher.FileRefreshed file) {
 *         settings.set(parseAndValidate(file.contents()));
 *     }
 * });
 * }</pre>
 * Call {@link Registration#cancel()} to unsubscribe or {@link #close()} to release all registrations.
 * No raw content is retained by the watcher between checks. Different registrations can deliver
 * concurrently. Cancellation prevents further checks without waiting for user code already in progress.
 * A callback already entered remains responsible for its own side effects. The first delivery runs on
 * the registering thread. Later checks use virtual threads without inherited thread locals.
 * By default up to eight reads can materialize bytes at once. A slow callback can retain one
 * additional file per subscription.
 */
@Slf4j(topic = "io.fluxzero.diagnostics.files")
public final class FileWatcher implements AutoCloseable {
    private static final Duration DEFAULT_REFRESH_INTERVAL = Duration.ofSeconds(10);
    private static final Executor LISTENERS = ObjectUtils.newWorkerExecutor("fluxzero-file-watch-");

    /** DIRECTORY registers the parent. FILE reads only the named path on a timer. */
    public enum Mode { DIRECTORY, FILE }

    /**
     * @param maxFileBytes maximum bytes per regular or projected file, including the first read
     * @param maxConcurrentReads maximum concurrent reads and hashes per watcher, excluding callbacks
     */
    public record Limits(int maxFileBytes, int maxConcurrentReads) {
        /** One MiB per file and eight reads per watcher. */
        public static final Limits DEFAULTS = new Limits(1024 * 1024, 8);

        public Limits {
            if (maxFileBytes < 1 || maxConcurrentReads < 1) {
                throw new IllegalArgumentException("Expected positive maxFileBytes and maxConcurrentReads");
            }
        }
    }

    /**
     * @param mode whether parent directory notifications are allowed
     * @param refreshInterval optional extra check, or the file-only polling interval. The latter defaults to 10 seconds.
     * @param errorAfter delay before one error per outage. Timer rejection escalates immediately. Zero disables escalation.
     * @param limits read limits shared by all subscriptions on this watcher
     */
    public record Settings(@NonNull Mode mode, Duration refreshInterval, @NonNull Duration errorAfter,
                           @NonNull Limits limits) {
        /** Parent notifications only, with one error after ten seconds of continuous failure. */
        public static final Settings DEFAULTS = new Settings(Mode.DIRECTORY, null, Duration.ofSeconds(10));

        /** Uses the default read limits. */
        public Settings(Mode mode, Duration refreshInterval, Duration errorAfter) {
            this(mode, refreshInterval, errorAfter, Limits.DEFAULTS);
        }

        public Settings {
            if (mode == Mode.FILE && refreshInterval == null) {
                refreshInterval = DEFAULT_REFRESH_INTERVAL;
            }
            if ((!errorAfter.isZero() && errorAfter.toMillis() < 1)
                || (refreshInterval != null && refreshInterval.toMillis() < 1)) {
                throw new IllegalArgumentException("Expected positive millisecond durations or zero for errorAfter");
            }
        }
    }

    /** Local file lifecycle, including the initial presence or absence. */
    public sealed interface Change permits FileRefreshed, FileRemoved {}

    /**
     * @param contents exact bytes used for comparison, owned by the consumer
     * @param modifiedAt last writer timestamp observed on the file or projection target.
     *                   This filesystem hint does not determine change or ordering.
     */
    public record FileRefreshed(byte[] contents, Instant modifiedAt) implements Change {}

    /** The named file is absent. Throw from the callback if it is required. */
    public record FileRemoved() implements Change {}

    /** Outcome of a check or change of notification availability. */
    public enum Status {
        APPLIED, REMOVED, UNCHANGED, UNAVAILABLE, REJECTED, STALE, RECOVERED, POLLING, WATCHING, CHECK_FAILED
    }

    /**
     * Diagnostic snapshot for one registration. Times use the scheduler clock except for the
     * filesystem timestamp. Neither file times nor clock differences establish ordering.
     *
     * @param status result of the check or change in notification availability
     * @param revision local revision of the last distinct content or accepted removal
     * @param appliedRevision last successfully delivered revision, initially zero
     * @param modifiedAt filesystem modification time of the observed file, null when unavailable
     * @param observedAt time of the check, before consumer validation, null before the first read
     * @param appliedAt time the last successful callback returned, null until then
     */
    public record Update(Status status, long revision, long appliedRevision, Instant modifiedAt,
                         Instant observedAt, Instant appliedAt) {
        /** Report a safe diagnostic. Only a persistent failure is eligible for error publication by default. */
        public void log() {
            if (level() == Level.WARN) {
                FileWatcher.log.warn(LogMarkers.ignoreError, "File watch {}", this);
            } else {
                FileWatcher.log.atLevel(level()).log("File watch {}", this);
            }
        }

        /** Whether this outcome replaces the last delivery or failure for this file. */
        public boolean recordsOutcome() {
            return switch (status) {
                case APPLIED, REMOVED, REJECTED, UNAVAILABLE, STALE, RECOVERED -> true;
                case POLLING, WATCHING, CHECK_FAILED, UNCHANGED -> false;
            };
        }

        /** Default severity of this notification. */
        public Level level() {
            return switch (status) {
                case UNCHANGED -> Level.DEBUG;
                case UNAVAILABLE, REJECTED, POLLING, CHECK_FAILED -> Level.WARN;
                case STALE -> Level.ERROR;
                default -> Level.INFO;
            };
        }
    }

    final TaskScheduler scheduler;
    final Settings settings;
    private final Map<Path, Directory> directories = new HashMap<>();
    private final Map<FileSystem, Service> services = new HashMap<>();
    private final Set<WatchedFile> subscriptions = new LinkedHashSet<>();
    private final Set<Directory> polling = new HashSet<>();
    private CompletableFuture<Registration> timer;
    private boolean closed;

    // Limit simultaneous reads during overflow. Never keep a permit while calling user code.
    final Semaphore readers;
    final Consumer<Update> defaultObserver;

    /**
     * Reads a regular file or versioned entry using {@link Limits#DEFAULTS}. The parent directory must
     * be trusted. The returned bytes are the input to both hashing and parsing.
     */
    public static byte[] read(Path path) throws IOException {
        return read(path, Limits.DEFAULTS);
    }

    /** Reads one file with the same byte limit as a subscription. Standalone reads do not share a watcher. */
    public static byte[] read(Path path, Limits limits) throws IOException {
        return WatchedFile.read(path.toAbsolutePath(), limits.maxFileBytes, null).contents();
    }

    /** Uses parent notifications without periodic verification while the registration works. */
    public FileWatcher(TaskScheduler scheduler) {
        this(scheduler, Settings.DEFAULTS);
    }

    /** All registrations use the supplied settings and the caller's scheduler. */
    public FileWatcher(TaskScheduler scheduler, Settings settings) {
        this(scheduler, settings, Update::log);
    }

    /** Set the local diagnostic sink for registrations without their own observer. */
    public FileWatcher(@NonNull TaskScheduler scheduler, @NonNull Settings settings,
                       @NonNull Consumer<Update> defaultObserver) {
        this.defaultObserver = defaultObserver;
        this.scheduler = scheduler;
        this.settings = settings;
        readers = new Semaphore(settings.limits.maxConcurrentReads);
    }

    /**
     * Subscribes to one logical path and delivers its initial state before returning. Validate the
     * candidate before replacing active state. An exception rejects the change. Cancelling the last
     * subscriber releases the directory. Callbacks run serially per registration.
     * A rejected update leaves the last successful revision in place. A missing file is delivered
     * as {@link FileRemoved}, including on registration. Throw if absence should reject the update.
     * A later creation is delivered even if the bytes match the version before removal.
     * <p>Registration returns even if the initial callback rejects the file. If startup requires
     * an accepted value, check that {@link WatchedFile#lastUpdate()} is non-null and its
     * {@link Update#appliedRevision()} is positive. Cancel the subscription on failure.
     */
    public WatchedFile watch(Path path, ThrowingConsumer<Change> onChange) {
        return register(path, onChange, null);
    }

    /**
     * Adds a diagnostic observer. No path, contents, digest or exception is included in updates.
     * A broken projection is unavailable. Removal requires the named entry itself to be absent.
     * If scheduling fails, CHECK_FAILED signals that callers can still use explicit refresh.
     */
    public WatchedFile watch(Path path, ThrowingConsumer<Change> onChange, @NonNull Consumer<Update> onUpdate) {
        return register(path, onChange, onUpdate);
    }

    private WatchedFile register(Path path, @NonNull ThrowingConsumer<Change> onChange, Consumer<Update> onUpdate) {
        Path absolute = path.toAbsolutePath();
        if (absolute.getParent() == null) {
            throw new IllegalArgumentException("Expected a file path");
        }
        var file = new WatchedFile(this, absolute, onChange, onUpdate);
        // A notification arriving during the initial read must queue behind that delivery.
        try {
            synchronized (this) {
                if (closed) {
                    throw new IllegalStateException("File watcher is closed");
                }
                subscriptions.add(file);
                directories.computeIfAbsent(absolute.getParent(), Directory::new).add(absolute.getFileName(), file);
            }
            updateTimer();
            file.run();
            return file;
        } catch (RuntimeException | Error e) {
            file.cancel();
            throw e;
        }
    }

    /**
     * Rechecks all registrations concurrently and waits for each check or its cancellation.
     * Returns true if at least one change was applied. A recursive call from a callback or a
     * call after close returns false.
     */
    public boolean refresh() {
        List<WatchedFile> files;
        synchronized (this) {
            files = List.copyOf(subscriptions);
        }
        return WatchedFile.refreshAll(files);
    }

    static void cancel(Registration registration) {
        try {
            registration.cancel();
        } catch (RuntimeException ignored) {
            // A custom scheduler may already be stopped. Late tasks also check their reservation.
        }
    }

    // Called with this watcher locked, before reading the version link. No filesystem I/O here.
    void relink(WatchedFile file, Path parent, Path previous, Path next) {
        var links = directories.get(parent).links;
        if (previous != null) {
            removeFrom(links, previous, file);
        }
        if (next != null) {
            links.computeIfAbsent(next, k -> new LinkedHashSet<>()).add(file);
        }
    }

    private static void removeFrom(Map<Path, Set<WatchedFile>> index, Path name, WatchedFile file) {
        var group = index.get(name);
        group.remove(file);
        if (group.isEmpty()) {
            index.remove(name);
        }
    }

    void remove(WatchedFile file, Path path) {
        Registration escalation;
        synchronized (this) {
            if (!subscriptions.remove(file)) {
                return;
            }
            escalation = file.close();
            directories.get(path.getParent()).remove(path.getFileName(), file);
        }
        updateTimer();
        cancel(escalation);
    }

    /** Releases every subscription, watch service and pending check. */
    @Override
    public void close() {
        List<Service> active;
        List<Registration> cancellations;
        synchronized (this) {
            closed = true;
            cancellations = subscriptions.stream().map(WatchedFile::close).toList();
            subscriptions.clear();
            directories.clear();
            polling.clear();
            active = List.copyOf(services.values());
            services.clear();
        }
        active.forEach(Service::close);
        updateTimer();
        cancellations.forEach(FileWatcher::cancel);
    }

    // Reserve the only timer under the lock. A late schedule still delivers its handle for cancellation.
    private void updateTimer() {
        CompletableFuture<Registration> reservation;
        boolean start;
        synchronized (this) {
            start = !polling.isEmpty();
            if (start == (timer != null)) {
                return;
            }
            reservation = start ? new CompletableFuture<>() : timer;
            timer = start ? reservation : null;
        }
        if (!start) {
            reservation.thenAccept(FileWatcher::cancel);
            return;
        }
        try {
            var interval = settings.refreshInterval == null ? DEFAULT_REFRESH_INTERVAL : settings.refreshInterval;
            reservation.complete(scheduler.schedule(interval, () -> check(reservation)));
        } catch (RuntimeException e) {
            reservation.completeExceptionally(e);
            check(reservation);
        }
    }

    private void check(CompletableFuture<Registration> reservation) {
        boolean failed = reservation.isCompletedExceptionally();
        synchronized (this) {
            if (timer != reservation) {
                return;
            }
            timer = null;
            for (Directory directory : List.copyOf(polling)) {
                if (failed) {
                    directory.notice(Status.CHECK_FAILED);
                } else if (directory.key == null && settings.mode == Mode.DIRECTORY) {
                    directory.register();
                }
                directory.checkAll();
            }
        }
        if (!failed) {
            updateTimer();
        }
    }

    @RequiredArgsConstructor
    private final class Directory {
        private final Path parent;
        private final Map<Path, Set<WatchedFile>> files = new HashMap<>();
        private final Map<Path, Set<WatchedFile>> links = new HashMap<>();
        private WatchKey key;
        private boolean fallback;

        private void add(Path name, WatchedFile file) {
            files.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(file);
            if (key == null && register()) {
                // Restoring the key can cancel the only pending check for earlier subscribers.
                checkAll();
            }
        }

        private void remove(Path name, WatchedFile file) {
            removeFrom(files, name, file);
            if (files.isEmpty()) {
                directories.remove(parent);
                polling.remove(this);
                if (key != null) {
                    services.get(parent.getFileSystem()).remove(this);
                }
            }
        }

        // A periodic check can be configured independently of a missing directory key.
        private boolean register() {
            boolean retry = fallback;
            if (settings.mode == Mode.DIRECTORY) {
                var system = parent.getFileSystem();
                Service service = services.get(system);
                try {
                    if (service == null) {
                        service = new Service(system);
                        services.put(system, service);
                    }
                    key = parent.register(service.watch, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
                    service.keys.computeIfAbsent(key, k -> new HashSet<>()).add(this);
                    if (fallback) {
                        fallback = false;
                        notice(Status.WATCHING);
                    }
                } catch (IOException | UnsupportedOperationException | SecurityException e) {
                    if (service != null) {
                        service.closeIfUnused();
                    }
                    if (!fallback) {
                        fallback = true;
                        notice(Status.POLLING);
                    }
                }
            }
            if (fallback || settings.refreshInterval != null) {
                polling.add(this);
            } else {
                polling.remove(this);
            }
            return retry && !fallback;
        }

        private void notice(Status status) {
            files.values().forEach(group -> group.forEach(file -> file.notice(status)));
        }

        private void checkAll() {
            files.values().forEach(group -> group.forEach(file -> file.request(false)));
        }
    }

    static <T> void dispatch(Map<Path, Set<T>> files, Map<Path, Set<T>> links,
                             List<WatchEvent<?>> events, Consumer<T> check) {
        for (var event : events) {
            if (event.kind() == OVERFLOW) {
                files.values().forEach(group -> group.forEach(check));
                return;
            }
            files.getOrDefault(event.context(), Set.of()).forEach(check);
            links.getOrDefault(event.context(), Set.of()).forEach(check);
        }
    }

    // Different logical paths may resolve to the same JDK key.
    private final class Service {
        private final FileSystem system;
        private final WatchService watch;
        private final Map<WatchKey, Set<Directory>> keys = new HashMap<>();

        private Service(FileSystem system) throws IOException {
            this.system = system;
            watch = system.newWatchService();
            LISTENERS.execute(this::listen);
        }

        private void remove(Directory directory) {
            var aliases = keys.get(directory.key);
            aliases.remove(directory);
            if (aliases.isEmpty()) {
                keys.remove(directory.key);
                directory.key.cancel();
                closeIfUnused();
            }
        }

        private void listen() {
            try {
                while (true) {
                    var key = watch.take();
                    var events = key.pollEvents();
                    boolean valid = key.reset();
                    synchronized (FileWatcher.this) {
                        if (services.get(system) != this || !keys.containsKey(key)) {
                            continue;
                        }
                        if (valid) {
                            keys.get(key).forEach(d -> dispatch(d.files, d.links, events,
                                                                file -> file.request(true)));
                        } else {
                            keys.remove(key).forEach(d -> {
                                d.key = null;
                                d.register();
                                d.checkAll();
                            });
                            closeIfUnused();
                        }
                    }
                    if (!valid) {
                        updateTimer();
                    }
                }
            } catch (ClosedWatchServiceException ignored) {
                // Last subscription cancelled.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void closeIfUnused() {
            if (keys.isEmpty() && services.remove(system, this)) {
                close();
            }
        }

        private void close() {
            try {
                watch.close();
            } catch (IOException ignored) {
                log.warn(LogMarkers.ignoreError, "Could not close file watch service");
            }
        }
    }
}
