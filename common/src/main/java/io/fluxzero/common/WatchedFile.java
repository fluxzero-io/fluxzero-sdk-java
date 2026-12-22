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

import io.fluxzero.common.FileWatcher.Change;
import io.fluxzero.common.FileWatcher.FileRefreshed;
import io.fluxzero.common.FileWatcher.FileRemoved;
import io.fluxzero.common.FileWatcher.Status;
import io.fluxzero.common.FileWatcher.Update;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/**
 * One subscription to a logical file. Checks are serialized per subscription. Cancelling it
 * leaves other subscribers running, including subscribers to the same path.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public final class WatchedFile implements Registration {
    private static final ScopedValue<FileWatcher> delivering = ScopedValue.newInstance();
    private static final Executor CHECKS = ObjectUtils.newWorkerExecutor("fluxzero-file-refresh-");

    private final FileWatcher owner;
    private final Path path;
    private final ThrowingConsumer<Change> onChange;
    private final Consumer<Update> onUpdate;

    private Registration escalation = Registration.noOp();
    private EnumSet<Status> notices;
    // Reserve the first check for the registering thread, even if an event arrives during registration.
    private CompletableFuture<Boolean> running, pending = new CompletableFuture<>();
    private volatile boolean closed;
    private volatile Update lastUpdate;
    private Path alias;
    private boolean notifyUnchanged, missing, removed;
    private long escalationDue;
    private byte[] received, applied;
    private long revision, appliedRevision, failures;
    private Status failure;
    private Instant modifiedAt, observedAt, appliedAt;

    /**
     * The latest delivery or failure, available as soon as registration returns. Unchanged checks and
     * changes in notification availability do not displace the last content outcome. Returns null
     * only if the watcher closed before the first delivery finished.
     */
    public Update lastUpdate() {
        return lastUpdate;
    }

    /** Recheck this subscription and wait for delivery. Returns false after cancellation or for a recursive check. */
    public boolean refresh() {
        return enqueue(true).join();
    }

    /**
     * Request all checks before waiting for any. Returns true if at least one delivery succeeded.
     * Callbacks never wait on their own watcher or an already busy subscription on another watcher.
     * Use {@link #requestRefresh()} to request a follow-up check in those cases.
     */
    public static boolean refreshAll(Collection<WatchedFile> files) {
        var checks = new ArrayList<CompletableFuture<Boolean>>(files.size());
        for (var file : files) {
            checks.add(file.enqueue(true));
        }
        boolean changed = false;
        for (var check : checks) {
            changed |= check.join();
        }
        return changed;
    }

    /** Queue one check without waiting. Safe from callbacks, repeated requests may coalesce. */
    public void requestRefresh() {
        enqueue(false);
    }

    private CompletableFuture<Boolean> enqueue(boolean wait) {
        synchronized (owner) {
            // A callback on another watcher may itself be waiting for this delivery.
            if (closed || wait && delivering.isBound()
                          && (delivering.get() == owner || pending != null || running != null && !running.isDone())) {
                return CompletableFuture.completedFuture(false);
            }
            return request(true);
        }
    }

    @Override
    public void cancel() {
        owner.remove(this, path);
    }

    // Called with the owner locked. Coalesce bursts into at most one follow-up read.
    CompletableFuture<Boolean> request(boolean notify) {
        notifyUnchanged |= notify;
        if (pending == null) {
            pending = new CompletableFuture<>();
            CHECKS.execute(this::run);
        }
        if (!delivering.isBound() && owner.scheduler instanceof InMemoryTaskScheduler inMemory) {
            inMemory.awaitDuringClockAdvance(pending);
        }
        return pending;
    }

    synchronized void run() {
        boolean notify;
        long due;
        Set<Status> changes;
        synchronized (owner) {
            if (closed) {
                return;
            }
            running = pending;
            pending = null;
            notify = notifyUnchanged;
            notifyUnchanged = false;
            due = escalationDue;
            escalationDue = 0;
            changes = notices;
            notices = null;
        }
        try {
            running.complete(ScopedValue.where(delivering, owner).call(() -> {
                if (changes != null) {
                    changes.forEach(this::report);
                }
                boolean changed = check(notify);
                if (due != 0 && failure != null && due == failures) {
                    report(Status.STALE);
                }
                return changed;
            }));
        } catch (Throwable e) {
            running.completeExceptionally(e);
            throw e;
        }
    }

    void notice(Status status) {
        if (notices == null) {
            notices = EnumSet.noneOf(Status.class);
        }
        // A slow observer may span multiple outages. Only the last directory state is still relevant.
        if (status == Status.POLLING || status == Status.WATCHING) {
            notices.remove(status == Status.POLLING ? Status.WATCHING : Status.POLLING);
        }
        notices.add(status);
    }

    private boolean check(boolean notifyUnchanged) {
        if (closed) {
            return false;
        }
        observedAt = owner.scheduler.clock().instant();
        modifiedAt = null;
        FileRefreshed content;
        byte[] digest;
        try {
            owner.readers.acquireUninterruptibly();
            try {
                if (closed) {
                    return false;
                }
                content = read(path, owner.settings.limits().maxFileBytes(), this);
                digest = digest(content.contents());
            } finally {
                owner.readers.release();
            }
        } catch (NoSuchFileException e) {
            follow(null);
            if (removed) {
                return unchanged(false);
            }
            boolean changed = !missing;
            missing = true;
            received = applied = null;
            return deliver(new FileRemoved(), changed);
        } catch (IOException | SecurityException | UnsupportedOperationException e) {
            fail(Status.UNAVAILABLE, false);
            return false;
        }
        missing = removed = false;
        modifiedAt = content.modifiedAt();
        boolean changed = !Arrays.equals(received, digest);
        if (changed) {
            received = digest;
            revision++;
        }
        if (Arrays.equals(applied, digest)) {
            return unchanged(notifyUnchanged);
        }
        if (!changed && failure == Status.REJECTED && !notifyUnchanged) {
            return false;
        }
        return deliver(content, changed);
    }

    private boolean unchanged(boolean notify) {
        if (failure != null) {
            recover();
            report(Status.RECOVERED);
        } else if (notify) {
            report(Status.UNCHANGED);
        }
        return false;
    }

    private boolean deliver(Change change, boolean changed) {
        if (closed) {
            return false;
        }
        try {
            onChange.accept(change);
        } catch (Exception | AssertionError | StackOverflowError e) {
            // Conversion exceptions can contain the complete input, including credentials.
            fail(missing ? Status.UNAVAILABLE : Status.REJECTED, changed);
            return false;
        }
        if (closed) {
            return false;
        }
        if (missing) {
            removed = true;
            revision++;
        }
        applied = received;
        appliedRevision = revision;
        appliedAt = owner.scheduler.clock().instant();
        recover();
        report(missing ? Status.REMOVED : Status.APPLIED);
        return true;
    }

    private void follow(Path next) {
        if (!Objects.equals(alias, next) && owner.settings.mode() == FileWatcher.Mode.DIRECTORY) {
            synchronized (owner) {
                if (!closed) {
                    owner.relink(this, path.getParent(), alias, next);
                    alias = next;
                }
            }
        }
    }

    static FileRefreshed read(Path path, int maxBytes, WatchedFile subscription) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            if (!Files.isDirectory(path.getParent())) {
                throw new IOException("Parent unavailable", e);
            }
            throw e;
        }
        try {
            Path alias = attributes.isSymbolicLink() ? aliasOf(path) : null;
            if (subscription != null) {
                subscription.follow(alias);
            }
            if (alias != null) {
                return readProjection(path, alias, maxBytes);
            }
            validate(attributes, maxBytes);
            try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                return new FileRefreshed(readBounded(input, maxBytes), attributes.lastModifiedTime().toInstant());
            }
        } catch (NoSuchFileException e) {
            // A disappearing target or version directory is not removal of the logical path.
            throw new IOException("File changed during read", e);
        }
    }

    private static Path aliasOf(Path path) throws IOException {
        var target = Files.readSymbolicLink(path);
        // A rejected link also drops any previous alias. The regular-file check rejects the link itself.
        return target.getNameCount() == 2 && localName(target.getParent())
               && target.getFileName().equals(path.getFileName()) && !target.getParent().equals(path.getFileName())
                ? target.getParent() : null;
    }

    private static boolean localName(Path name) {
        return name.getRoot() == null && name.getNameCount() == 1
               && !name.toString().equals("..") && !name.toString().equals(".");
    }

    // Pin the sibling version directory. Neither that directory nor its file may be another link.
    private static FileRefreshed readProjection(Path path, Path alias, int maxBytes) throws IOException {
        Path parent = path.getParent(), name = path.getFileName();
        Path version = Files.readSymbolicLink(parent.resolve(alias));
        if (!localName(version)) {
            throw new IOException("Unexpected projection directory");
        }
        try (var root = Files.newDirectoryStream(parent)) {
            if (!(root instanceof SecureDirectoryStream<Path> secure)) {
                throw new IOException("Secure projection access unavailable");
            }
            try (var dir = secure.newDirectoryStream(version, NOFOLLOW_LINKS)) {
                var view = dir.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS);
                var attributes = view.readAttributes();
                validate(attributes, maxBytes);
                try (var input = Channels.newInputStream(dir.newByteChannel(name, Set.of(READ, NOFOLLOW_LINKS)))) {
                    return new FileRefreshed(readBounded(input, maxBytes), attributes.lastModifiedTime().toInstant());
                }
            }
        }
    }

    private static void validate(BasicFileAttributes attributes, int maxBytes) throws IOException {
        if (!attributes.isRegularFile() || attributes.size() > maxBytes) {
            throw new IOException("Expected a regular file within the configured size limit");
        }
    }

    static byte[] readBounded(InputStream input, int maxBytes) throws IOException {
        byte[] bytes = input.readNBytes(maxBytes);
        if (bytes.length == maxBytes && input.read() != -1) {
            throw new IOException("File exceeds configured size limit");
        }
        return bytes;
    }

    @SneakyThrows
    private static byte[] digest(byte[] content) {
        return MessageDigest.getInstance("SHA-256").digest(content);
    }

    private void fail(Status reason, boolean changed) {
        if (closed) {
            return;
        }
        boolean first = failure == null;
        // Log once per outage. A custom observer also needs each newly rejected revision and reason.
        boolean updated = failure != reason || changed;
        failure = reason;
        if (updated) {
            report(reason, first || onUpdate != null);
        }
        var errorAfter = owner.settings.errorAfter();
        if (first && !closed && !errorAfter.isZero()) {
            long id = ++failures;
            try {
                var scheduled = owner.scheduler.schedule(errorAfter, () -> escalate(id));
                synchronized (owner) {
                    if (!closed) {
                        escalation = scheduled;
                        return;
                    }
                }
                FileWatcher.cancel(scheduled);
            } catch (RuntimeException e) {
                report(Status.STALE);
            }
        }
    }

    private void escalate(long id) {
        synchronized (owner) {
            if (!closed) {
                escalationDue = id;
                request(true);
            }
        }
    }

    private void recover() {
        if (failure != null) {
            Registration previous;
            synchronized (owner) {
                previous = escalation;
                escalation = Registration.noOp();
                failure = null;
            }
            FileWatcher.cancel(previous);
        }
    }

    private void report(Status status) {
        report(status, true);
    }

    private void report(Status status, boolean notify) {
        if (closed) {
            return;
        }
        var update = new Update(status, revision, appliedRevision, modifiedAt, observedAt, appliedAt);
        if (update.recordsOutcome()) {
            lastUpdate = update;
        }
        if (!notify) {
            return;
        }
        try {
            (onUpdate == null ? owner.defaultObserver : onUpdate).accept(update);
        } catch (RuntimeException | AssertionError | StackOverflowError ignored) {
            // A failing observer cannot veto delivery or trigger recursive diagnostics.
        }
    }

    Registration close() {
        if (alias != null) {
            owner.relink(this, path.getParent(), alias, null);
        }
        closed = true;
        if (running != null) {
            running.complete(false);
        }
        if (pending != null) {
            pending.complete(false);
        }
        return escalation;
    }
}
