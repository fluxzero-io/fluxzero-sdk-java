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
import io.fluxzero.common.FileWatcher.Limits;
import io.fluxzero.common.FileWatcher.Settings;
import io.fluxzero.common.FileWatcher.Status;
import io.fluxzero.common.FileWatcher.Update;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchEvent;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static io.fluxzero.common.FileWatcher.Mode.DIRECTORY;
import static io.fluxzero.common.FileWatcher.Mode.FILE;
import static io.fluxzero.common.FileWatcher.Status.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardWatchEventKinds.*;
import static org.junit.jupiter.api.Assertions.*;

class FileWatcherTest {
    private static final Settings FILE_ONLY = new Settings(FILE, null, Duration.ZERO);

    private final DelegatingClock clock = new DelegatingClock();
    private final InMemoryTaskScheduler scheduler =
            new InMemoryTaskScheduler("watch", clock, DirectExecutorService.newInstance(), false);
    private final List<Update> updates = new CopyOnWriteArrayList<>();
    private final List<String> accepted = new ArrayList<>();
    private Path file;

    @BeforeEach
    void prepare(@TempDir Path temp) throws IOException {
        advanceTo(0);
        file = Files.writeString(temp.resolve("settings"), "one");
    }

    @AfterEach
    void stop() {
        try {
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void aTypedCallbackCanRetainTheLastAcceptedValue() throws Exception {
        record Limit(int value) {
            Limit {
                if (value <= 0) {
                    throw new IllegalArgumentException("Expected a positive limit");
                }
            }
        }
        var active = new AtomicReference<Limit>();
        Files.writeString(file, "10");
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            watcher.watch(file, change -> active.set(new Limit(Integer.parseInt(text(change)))), updates::add);
            assertEquals(new Limit(10), active.get());
            assertFalse(writeAndRefresh(watcher, "-1"));
            assertEquals(REJECTED, updates.getLast().status());
            assertEquals(new Limit(10), active.get());
            assertTrue(writeAndRefresh(watcher, "20"));
            assertEquals(new Limit(20), active.get());
        }
    }

    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void registersBeforeReadingAndReopensTheLogicalPathOnAtomicReplacement() throws Exception {
        var next = new CompletableFuture<String>();
        try (var watch = new FileWatcher(scheduler)) {
            watch.watch(file, change -> {
                var value = text(change);
                if ("one".equals(value)) {
                    Path replacement = Files.writeString(file.resolveSibling("new"), "two");
                    Files.setLastModifiedTime(replacement, FileTime.from(Instant.EPOCH.plusSeconds(5)));
                    Files.move(replacement, file, ATOMIC_MOVE, REPLACE_EXISTING);
                } else {
                    next.complete(value);
                }
            });
            assertEquals("two", next.get(20, TimeUnit.SECONDS));
            assertFalse(watch.refresh());
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
        }
    }

    @Test
    void respondsToProjectedVolumeSwapsAndOverflowButIgnoresUnrelatedEntries() {
        for (var kind : List.of(ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)) {
            assertEquals(List.of(file), matchedFiles(new Event<>(kind, file.getFileName())));
            assertEquals(List.of(file), matchedFiles(new Event<>(kind, Path.of("..data"))));
            assertEquals(List.of(file), matchedFiles(new Event<>(kind, Path.of("current"))));
            assertTrue(matchedFiles(new Event<>(kind, Path.of("..data_tmp")),
                                    new Event<>(kind, Path.of("other"))).isEmpty());
        }
        var overflow = matchedFiles(new Event<>(OVERFLOW, null));
        assertEquals(2, overflow.size());
        assertEquals(Set.of(file, file.resolveSibling("plain")), Set.copyOf(overflow));
        assertTrue(scheduler.getScheduledDeadlines().isEmpty());
    }

    private List<Path> matchedFiles(WatchEvent<?>... events) {
        List<Path> matches = new ArrayList<>();
        var plain = file.resolveSibling("plain");
        FileWatcher.dispatch(Map.of(file.getFileName(), Set.of(file), plain.getFileName(), Set.of(plain)),
                             Map.of(Path.of("..data"), Set.of(file), Path.of("current"), Set.of(file)),
                             List.of(events), matches::add);
        return matches;
    }

    private void assertUpdate(Update update, Status status, long revision, long applied) {
        assertEquals(status, update.status());
        assertEquals(revision, update.revision());
        assertEquals(applied, update.appliedRevision());
    }

    @Test
    void distinguishesModificationObservationAndSuccessfulActivation() throws Exception {
        var stamp = Instant.EPOCH.plusSeconds(42);
        Files.setLastModifiedTime(file, FileTime.from(stamp));
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            watcher.watch(file, change -> {
                if (change instanceof FileRefreshed value && value.contents().length == 3) {
                    advanceTo(1);
                } else {
                    throw new IllegalArgumentException();
                }
            }, updates::add);
            var first = updates.getFirst();
            assertEquals(stamp, first.modifiedAt());
            assertEquals(Instant.EPOCH, first.observedAt());
            assertEquals(Instant.EPOCH.plusSeconds(1), first.appliedAt());
            advanceTo(2);
            Files.writeString(file, "invalid");
            Files.setLastModifiedTime(file, FileTime.from(stamp));
            assertFalse(watcher.refresh());
            var rejected = updates.getLast();
            assertUpdate(rejected, REJECTED, 2, 1);
            assertEquals(stamp, rejected.modifiedAt());
            assertEquals(Instant.EPOCH.plusSeconds(2), rejected.observedAt());
            assertEquals(first.appliedAt(), rejected.appliedAt());
        }
    }

    @Test
    void checksBytesInFileModeAndStopsOnCancellation() throws Exception {
        var watch = watch(FILE_ONLY);
        try (watch) {
            var time = Files.getLastModifiedTime(file);
            Files.writeString(file, "two");
            Files.setLastModifiedTime(file, time);
            advanceTo(9);
            assertEquals(List.of("one"), accepted);
            advanceTo(10);
            assertEquals(List.of("one", "two"), accepted);
            assertFalse(writeAndRefresh(watch, "two"));
            assertUpdate(updates.getLast(), UNCHANGED, 2, 2);
            advanceTo(20);
            assertEquals(3, updates.size());
            Files.delete(file);
            advanceTo(30);
            advanceTo(40);
            assertUpdate(updates.getLast(), UNAVAILABLE, 2, 2);
            assertEquals(4, updates.size());
            Files.writeString(file, "two");
            advanceTo(50);
            assertUpdate(updates.getLast(), APPLIED, 3, 3);
            assertEquals(List.of("one", "two", "two"), accepted);
        }
        Files.writeString(file, "three");
        advanceTo(90);
        assertFalse(watch.refresh());
        assertEquals(List.of("one", "two", "two"), accepted);
    }

    @Test
    void escalatesOncePerContinuousFailureAndCancelsOnRecovery() throws Exception {
        try (var watch = watch(new Settings(FILE, Duration.ofMinutes(1), Duration.ofSeconds(10)))) {
            assertFalse(writeAndRefresh(watch, "bad"));
            assertFalse(watch.refresh());
            assertEquals(2, updates.size());
            assertUpdate(updates.getFirst(), APPLIED, 1, 1);
            assertUpdate(updates.getLast(), REJECTED, 2, 1);
            advanceTo(9);
            Files.delete(file);
            assertFalse(watch.refresh());
            advanceTo(10);
            assertUpdate(updates.getLast(), STALE, 2, 1);
            advanceTo(30);
            assertEquals(4, updates.size());
            assertTrue(writeAndRefresh(watch, "one"));
            assertUpdate(updates.getLast(), APPLIED, 3, 3);
            assertFalse(writeAndRefresh(watch, "bad"));
            Files.writeString(file, "two");
            advanceTo(40);
            assertUpdate(updates.getLast(), APPLIED, 5, 5);
            assertFalse(writeAndRefresh(watch, "bad"));
            assertTrue(writeAndRefresh(watch, "three"));
            advanceTo(50);
            assertUpdate(updates.getLast(), APPLIED, 7, 7);
            assertEquals(List.of("one", "one", "two", "three"), accepted);
        }
    }

    @Test
    void fallsBackWhenDirectoryIsMissingAndStopsPollingOnceRegistered() throws Exception {
        file = file.resolveSibling("missing").resolve("config");
        try (var watch = watch(Settings.DEFAULTS)) {
            assertEquals(List.of(POLLING, UNAVAILABLE), updates.stream().map(Update::status).toList());
            Files.createDirectory(file.getParent());
            Files.writeString(file, "ready");
            advanceTo(10);
            assertTrue(updates.stream().anyMatch(u -> u.status() == WATCHING));
            assertEquals(List.of("ready"), accepted);
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
            assertFalse(watch.refresh());
        }
    }

    @Test
    void registeringAnotherFileRestoresEarlierSubscriptionsWithoutWaitingForATimer() throws Exception {
        var parent = file.resolveSibling("missing");
        var restored = new CompletableFuture<String>();
        var deliveries = new AtomicInteger();
        try (var watcher = new FileWatcher(scheduler)) {
            watcher.watch(parent.resolve("first"), change -> restored.complete(text(change)), updates::add);
            assertEquals(POLLING, updates.getFirst().status());
            Files.writeString(Files.createDirectory(parent).resolve("first"), "restored");
            var second = Files.writeString(parent.resolve("second"), "new");
            watcher.watch(second, c -> deliveries.incrementAndGet(), u -> {});

            assertEquals("restored", restored.get(5, TimeUnit.SECONDS));
            assertFalse(watcher.refresh());
            assertEquals(1, deliveries.get());
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
        }
    }

    @Test
    void coalescesDirectoryStateToTheLastTransitionWithoutLosingTimerFailures() throws Exception {
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            var subscription = (WatchedFile) watcher.watch(file, change -> {}, updates::add);
            subscription.notice(WATCHING);
            subscription.notice(CHECK_FAILED);
            subscription.notice(POLLING);
            assertFalse(watcher.refresh());
            var statuses = updates.stream().map(Update::status).toList();
            assertTrue(statuses.containsAll(List.of(CHECK_FAILED, POLLING)));
            assertFalse(statuses.contains(WATCHING));
        }
    }

    @Test
    void optionalCheckAndManualRefreshSerializeOneConsumer() throws Exception {
        var calls = new AtomicInteger();
        try (var watch = new FileWatcher(scheduler, new Settings(DIRECTORY, Duration.ofSeconds(3), Duration.ZERO))) {
            watch.watch(file, change -> calls.incrementAndGet(), updates::add);
            assertEquals(List.of(Instant.EPOCH.plusSeconds(3)), scheduler.getScheduledDeadlines());
            Files.move(Files.writeString(file.resolveSibling("new"), "next"), file, ATOMIC_MOVE, REPLACE_EXISTING);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 10; i++) {
                    executor.submit(watch::refresh);
                }
                advanceTo(3);
            }
            assertEquals(2, calls.get());
            assertEquals(List.of(Instant.EPOCH.plusSeconds(6)), scheduler.getScheduledDeadlines());
        }
    }

    @Test
    void fileModeUsesExactlyOneConfiguredOrDefaultInterval() throws Exception {
        assertEquals(Duration.ofSeconds(10), FILE_ONLY.refreshInterval());
        assertNull(Settings.DEFAULTS.refreshInterval());
        try (var watcher = watch(new Settings(FILE, Duration.ofSeconds(7), Duration.ZERO))) {
            Files.writeString(file, "two");
            advanceTo(6);
            assertEquals(List.of("one"), accepted);
            advanceTo(7);
            assertEquals(List.of("one", "two"), accepted);
            assertEquals(List.of(Instant.EPOCH.plusSeconds(14)), scheduler.getScheduledDeadlines());
            watcher.close();
            watcher.close();
            assertFalse(watcher.refresh());
            assertThrows(IllegalStateException.class, () -> watcher.watch(file, c -> fail()));
        }
    }

    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void followsTheVersionLinkBeforeInitialDeliveryAndSharesItUntilTheLastCancellation() throws Exception {
        Files.delete(file);
        Files.createSymbolicLink(file, Path.of("current", "settings"));
        var alias = Files.createSymbolicLink(file.resolveSibling("current"), Path.of("one"));
        for (String version : List.of("one", "two")) {
            var directory = Files.createDirectory(file.resolveSibling(version));
            Files.writeString(directory.resolve("settings"), version);
        }
        var updated = new CompletableFuture<String>();
        try (var watcher = new FileWatcher(scheduler)) {
            var first = watcher.watch(file, c -> accepted.add(text(c)));
            watcher.watch(file, change -> {
                if ("one".equals(text(change))) {
                    first.cancel();
                    var next = Files.createSymbolicLink(file.resolveSibling("next"), Path.of("two"));
                    Files.setLastModifiedTime(next, FileTime.from(Instant.EPOCH.plusSeconds(5)));
                    Files.move(next, alias, ATOMIC_MOVE, REPLACE_EXISTING);
                } else {
                    updated.complete(text(change));
                }
            });
            assertEquals("two", updated.get(20, TimeUnit.SECONDS));
            assertEquals(List.of("one"), accepted);
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
        }
    }

    @Test
    void requiresTheSameNameThroughExactlyOneLocalVersionLink() throws Exception {
        var dir = Files.createDirectory(file.resolveSibling("v1"));
        Files.writeString(dir.resolve("other"), "value");
        Files.writeString(dir.resolve("settings"), "value");
        Files.createSymbolicLink(file.resolveSibling("release"), Path.of("v1"));
        Files.delete(file);
        for (String target : List.of("release/other", "v1/settings", "../settings", "./settings",
                                     "release/sub/settings", "settings/settings")) {
            Files.createSymbolicLink(file, Path.of(target));
            assertThrows(IOException.class, () -> FileWatcher.read(file));
            Files.delete(file);
        }
        Files.createSymbolicLink(file, Path.of("release/settings"));
        Files.delete(dir.resolve("settings"));
        Files.createSymbolicLink(dir.resolve("settings"), Path.of("other"));
        assertThrows(IOException.class, () -> FileWatcher.read(file));
    }

    @Test
    void aBrokenProjectionIsNotRemovalOfAnOptionalFile() throws Exception {
        Files.delete(file);
        Files.createSymbolicLink(file, Path.of("..data", "settings"));
        var pointer = Files.createSymbolicLink(file.resolveSibling("..data"), Path.of("v1"));
        Files.writeString(Files.createDirectory(file.resolveSibling("v1")).resolve("settings"), "old");
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            watcher.watch(file, c -> accepted.add(c instanceof FileRefreshed ? text(c) : "removed"), updates::add);
            Files.delete(pointer);
            assertFalse(watcher.refresh());
            Files.createSymbolicLink(pointer, Path.of("v2"));
            assertFalse(watcher.refresh());
            assertEquals(List.of("old"), accepted);
            assertEquals(UNAVAILABLE, updates.getLast().status());
            Files.writeString(Files.createDirectory(file.resolveSibling("v2")).resolve("settings"), "new");
            assertTrue(watcher.refresh());
            Files.delete(file);
            assertTrue(watcher.refresh());
            assertEquals(List.of("old", "new", "removed"), accepted);
        }
    }

    @Test
    void rejectedRemovalCanBeReevaluatedAndAnObserverCannotRejectAChange() throws Exception {
        var attempts = new AtomicInteger();
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            watcher.watch(file, change -> {
                if (change instanceof FileRemoved && attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException();
                }
            }, update -> { throw new IllegalStateException(); });
            Files.delete(file);
            assertFalse(watcher.refresh());
            assertTrue(watcher.refresh());
            assertFalse(watcher.refresh());
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void cancellingFromInsideARejectedCallbackDoesNotLeaveATimer() throws Exception {
        try (var watcher = new FileWatcher(scheduler, new Settings(FILE, null, Duration.ofSeconds(2)))) {
            watcher.watch(file, change -> {
                watcher.close();
                throw new IllegalStateException();
            }, updates::add);
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
            assertTrue(updates.isEmpty());
        }
    }

    @Test
    void closeReleasesWaitersAndDiscardsInFlightAndLaterChecks() throws Exception {
        var pause = new Pause();
        var returned = new CompletableFuture<Void>();
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            watcher.watch(file, c -> {
                if (text(c).equals("next")) {
                    pause.block();
                    returned.complete(null);
                }
            }, updates::add);
            Files.writeString(file, "next");
            var refresh = pool.submit(watcher::refresh);
            pause.whileBlocked(() -> {
                pool.submit(watcher::close).get(5, TimeUnit.SECONDS);
                assertFalse(refresh.get(5, TimeUnit.SECONDS));
                assertFalse(returned.isDone());
            });
            returned.get(5, TimeUnit.SECONDS);
            assertFalse(writeAndRefresh(watcher, "later"));
            advanceTo(10);
            assertEquals(1, updates.size());
        }
    }

    @Test
    void advancingTheClockFromACallbackQueuesTheNextReadWithoutWaitingForIt() throws Exception {
        var next = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            CompletableFuture.runAsync(() -> watcher.watch(file, c -> {
                if (calls.incrementAndGet() == 1) {
                    Files.writeString(file, "two");
                    advanceTo(10);
                } else {
                    next.complete(null);
                }
            }), Thread::startVirtualThread).get(5, TimeUnit.SECONDS);
            next.get(5, TimeUnit.SECONDS);
            assertFalse(watcher.refresh());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void blockedSubscriberDoesNotPreventDeliveryOrCancellationInTheSameDirectory() throws Exception {
        var pause = new Pause();
        var applied = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        var other = Files.writeString(file.resolveSibling("other"), "one");
        var singleReader = new Settings(FILE, null, Duration.ZERO, new Limits(1024, 1));
        try (var watcher = new FileWatcher(scheduler, singleReader);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var slow = watcher.watch(file, c -> {
                if (calls.incrementAndGet() == 2) {
                    pause.block();
                }
            }, updates::add);
            Files.writeString(file, "two");
            var refresh = pool.submit(watcher::refresh);
            pause.whileBlocked(() -> {
                pool.submit(() -> watcher.watch(other, c -> {
                    if ("two".equals(text(c))) {
                        applied.complete(null);
                    }
                })).get(5, TimeUnit.SECONDS);
                Files.writeString(file, "three");
                Files.writeString(other, "two");
                var tick = pool.submit(() -> advanceTo(10));
                applied.get(5, TimeUnit.SECONDS);
                pool.submit(slow::cancel).get(5, TimeUnit.SECONDS);
                tick.get(5, TimeUnit.SECONDS);
                assertFalse(refresh.get(5, TimeUnit.SECONDS));
                assertFalse(watcher.refresh());
            });
            assertEquals(2, calls.get());
            assertEquals(1, updates.size());
        }
    }

    @Test
    void rejectsOversizeFilesAndInvalidSettings() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Settings(FILE, Duration.ZERO, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new Settings(FILE, null, Duration.ofNanos(1)));
        try (var watch = watch(FILE_ONLY)) {
            Files.write(file, new byte[1024 * 1024 + 1]);
            assertFalse(watch.refresh());
            assertUpdate(updates.getLast(), UNAVAILABLE, 1, 1);
            assertEquals(List.of("one"), accepted);
        }
    }

    @Test
    void sharesOneCheckPerParentAndReleasesItWithTheLastRegistration() throws Exception {
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            var other = file.resolveSibling("later");
            var first = watcher.watch(file, c -> accepted.add("first"));
            var second = watcher.watch(other, c -> accepted.add(c instanceof FileRemoved ? "gone" : "second"));
            assertEquals(List.of("first", "gone"), accepted);
            assertEquals(1, scheduler.getScheduledDeadlines().size());
            first.cancel();
            first.cancel();
            Files.writeString(file, "unrelated");
            Files.writeString(other, "two");
            advanceTo(10);
            Files.delete(other);
            assertTrue(watcher.refresh());
            assertFalse(watcher.refresh());
            Files.writeString(other, "two");
            assertTrue(watcher.refresh());
            assertEquals(List.of("first", "gone", "second", "gone", "second"), accepted);
            second.cancel();
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
        }
    }

    @Test
    void rejectsUntrustedLinksAndNonRegularFiles(@TempDir Path outside) throws Exception {
        Path secret = Files.writeString(outside.resolve("settings"), "never-read");
        try (var watcher = watch(FILE_ONLY)) {
            Files.delete(file);
            Files.createSymbolicLink(file, secret);
            assertFalse(watcher.refresh());
            Files.delete(file);
            Files.createSymbolicLink(file, Path.of("..data", "settings"));
            Path pointer = Files.createSymbolicLink(file.resolveSibling("..data"), outside);
            assertFalse(watcher.refresh());
            Files.delete(pointer);
            Files.createSymbolicLink(pointer, Path.of("version"));
            Files.createSymbolicLink(file.resolveSibling("version"), outside);
            assertFalse(watcher.refresh());
            Files.delete(file);
            Files.createDirectory(file);
            assertFalse(watcher.refresh());
            assertEquals(List.of("one"), accepted);
        }
    }

    @Test
    void unregistersKeysIndependentlyAndReusesTheWatcher() throws Exception {
        var other = Files.createDirectory(file.resolveSibling("other")).resolve("config");
        var alias = Files.createSymbolicLink(file.resolveSibling("alias"), other.getParent()).resolve("config");
        try (var watcher = new FileWatcher(scheduler)) {
            var a = watcher.watch(file, change -> {});
            var b = watcher.watch(other, change -> {});
            var c = watcher.watch(alias, change -> {});
            var d = watcher.watch(other, change -> {});
            a.cancel();
            b.cancel();
            c.cancel();
            d.cancel();
            var fresh = watcher.watch(file, change -> accepted.add("new"));
            assertFalse(WatchedFile.refreshAll(List.of(a, b, d)));
            a.requestRefresh();
            b.requestRefresh();
            assertFalse(fresh.refresh());
            assertEquals(List.of("new"), accepted);
            assertThrows(IllegalArgumentException.class, () -> watcher.watch(file.getRoot(), change -> fail()));
        }
    }

    @Test
    void missingDirectoryRetainsOptionalValuesAndRecoversToConfirmedAbsence() throws Exception {
        var parent = Files.createDirectory(file.resolveSibling("volume"));
        var offline = file.resolveSibling("offline");
        var config = Files.writeString(parent.resolve("config"), "value");
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            watcher.watch(config, c -> accepted.add(c instanceof FileRemoved ? "gone" : "value"), updates::add);
            Files.move(parent, offline);
            assertFalse(watcher.refresh());
            assertUpdate(updates.getLast(), UNAVAILABLE, 1, 1);
            Files.move(offline, parent);
            assertFalse(watcher.refresh());
            assertUpdate(updates.getLast(), RECOVERED, 1, 1);
            Files.delete(config);
            assertTrue(watcher.refresh());
            Files.move(parent, offline);
            advanceTo(10);
            assertUpdate(updates.getLast(), UNAVAILABLE, 2, 2);
            Files.move(offline, parent);
            advanceTo(20);
            assertUpdate(updates.getLast(), RECOVERED, 2, 2);
            assertEquals(List.of("value", "gone"), accepted);
        }
    }

    @Test
    void reportsRejectedTimersAndStillAllowsExplicitRefresh() throws Exception {
        var refusing = scheduler((deadline, task) -> { throw new IllegalStateException(); });
        try (var watcher = new FileWatcher(refusing, new Settings(FILE, null, Duration.ofSeconds(1)))) {
            watcher.watch(file, change -> {
                if (((FileRefreshed) change).contents().length == 3) {
                    throw new IllegalArgumentException();
                }
            }, updates::add);
            assertEquals(List.of(CHECK_FAILED, REJECTED, STALE), updates.stream().map(Update::status).toList());
            assertTrue(writeAndRefresh(watcher, "fixed"));
            assertUpdate(updates.getLast(), APPLIED, 2, 2);
        } finally {
            refusing.shutdown();
        }
    }

    @Test
    void cancelledTimersCannotResurrectOrInterruptAnotherSubscription() throws Exception {
        List<ThrowingRunnable> tasks = new ArrayList<>();
        var custom = scheduler((deadline, task) -> {
            tasks.add(task);
            return () -> { throw new IllegalStateException(); };
        });
        try (var watcher = new FileWatcher(custom, new Settings(FILE, null, Duration.ofSeconds(1)))) {
            watcher.watch(file, c -> { throw new IllegalStateException(); }, updates::add).cancel();
            var other = watcher.watch(file, c -> accepted.add("active"));
            assertEquals(3, tasks.size());
            Files.writeString(file, "new");
            tasks.get(0).run();
            tasks.get(1).run();
            assertTrue(other.refresh());
            assertEquals(List.of("active", "active"), accepted);
            assertEquals(3, tasks.size());
        } finally {
            custom.shutdown();
        }
    }

    @Test
    void coalescesBurstsBehindABlockedObserverAndDoesNotInheritTheCallerContext() throws Exception {
        var context = new InheritableThreadLocal<String>();
        var pause = new Pause();
        var done = new CompletableFuture<Void>();
        var checks = new AtomicInteger();
        var registering = Thread.currentThread();
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY);
             var independent = new FileWatcher(scheduler, FILE_ONLY)) {
            var other = Files.writeString(file.resolveSibling("other"), "one");
            independent.watch(other, c -> checks.incrementAndGet());
            Files.writeString(other, "two");
            var first = watcher.watch(file, c -> {
                accepted.add(context.get() == null ? text(c) : "inherited");
                if (accepted.size() == 1) {
                    assertSame(registering, Thread.currentThread());
                    assertFalse(watcher.refresh());
                    assertTrue(independent.refresh());
                }
            }, u -> {
                if (u.revision() == 2) {
                    pause.block();
                } else if (u.revision() == 3) {
                    done.complete(null);
                }
            });
            // A callback assertion failure is reported as a rejected delivery.
            assertUpdate(first.lastUpdate(), APPLIED, 1, 1);
            assertEquals(2, checks.get());
            context.set("sensitive");
            Files.writeString(file, "two");
            first.requestRefresh();
            pause.whileBlocked(() -> {
                Files.writeString(file, "last");
                for (int i = 0; i < 10_000; i++) {
                    first.requestRefresh();
                }
                watcher.watch(other, c -> checks.incrementAndGet()).cancel();
                assertEquals(3, checks.get());
            });
            done.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("one", "two", "last"), accepted);
        } finally {
            context.remove();
        }
    }

    @Test
    void appliesReadLimitsToRegularAndVersionedFiles() throws Exception {
        assertEquals(new Limits(1024 * 1024, 8), Settings.DEFAULTS.limits());
        assertThrows(IllegalArgumentException.class, () -> new Limits(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Limits(1, -1));
        var limits = new Limits(3, 1);
        try (var watcher = new FileWatcher(scheduler, new Settings(FILE, null, Duration.ZERO, limits))) {
            var sub = watcher.watch(file, change -> accepted.add(text(change)), updates::add);
            assertEquals(1, watcher.readers.availablePermits());
            Files.writeString(file, "four");
            assertFalse(sub.refresh());
            assertUpdate(sub.lastUpdate(), UNAVAILABLE, 1, 1);
            var dir = Files.createDirectory(file.resolveSibling("version"));
            Files.move(file, dir.resolve("settings"));
            Files.createSymbolicLink(file, Path.of("latest/settings"));
            Files.createSymbolicLink(file.resolveSibling("latest"), Path.of("version"));
            assertThrows(IOException.class, () -> FileWatcher.read(file, limits));
            assertFalse(sub.refresh());
            Files.writeString(dir.resolve("settings"), "two");
            assertTrue(sub.refresh());
            assertEquals(List.of("one", "two"), accepted);
        }
        assertArrayEquals("two".getBytes(UTF_8), FileWatcher.read(file, new Limits(Integer.MAX_VALUE, 1)));
    }

    @Test
    void enforcesReadLimitsAndRejectsTraversalInProjectionLinks() throws Exception {
        byte[] full = new byte[1024 * 1024];
        assertArrayEquals(full, FileWatcher.read(Files.write(file, full)));
        var oversized = new ByteArrayInputStream(new byte[full.length + 1]);
        assertThrows(IOException.class, () -> WatchedFile.readBounded(oversized, full.length));
        Files.delete(file);
        Files.createSymbolicLink(file, Path.of("..data", "settings"));
        for (String target : List.of("..", ".", "../other", "x/y")) {
            var link = Files.createSymbolicLink(file.resolveSibling("..data"), Path.of(target));
            assertThrows(IOException.class, () -> FileWatcher.read(file));
            Files.delete(link);
        }
    }

    @Test
    void repeatingInvalidContentDoesNotPromptPeriodicValidationOrAdditionalErrors() throws Exception {
        try (var watcher = watch(FILE_ONLY)) {
            Files.writeString(file, "bad");
            advanceTo(10);
            advanceTo(20);
            assertEquals(List.of(APPLIED, REJECTED), updates.stream().map(Update::status).toList());
            assertEquals(org.slf4j.event.Level.DEBUG, new Update(UNCHANGED, 0, 0, null, null, null).level());
            assertEquals(org.slf4j.event.Level.ERROR, new Update(STALE, 0, 0, null, null, null).level());
            assertThrows(IllegalArgumentException.class, () -> new Settings(FILE, Duration.ofNanos(1), Duration.ZERO));
            assertThrows(NullPointerException.class, () -> new Settings(null, null, Duration.ZERO));
            assertThrows(NullPointerException.class, () -> new Settings(FILE, null, null));
        }
    }

    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void losingOneDirectoryKeepsTheOtherKeyLiveAndReregistersAfterRecovery() throws Exception {
        var parent = Files.createDirectory(file.resolveSibling("volume"));
        var config = parent.resolve("settings");
        var polling = new CompletableFuture<Void>();
        var next = new CompletableFuture<Void>();
        var restored = new CompletableFuture<Void>();
        var scheduled = new CompletableFuture<Long>();
        var timer = new InMemoryTaskScheduler("watch", clock, DirectExecutorService.newInstance(), false) {
            @Override
            public Registration schedule(long deadline, ThrowingRunnable task) {
                var registration = super.schedule(deadline, task);
                scheduled.complete(deadline);
                return registration;
            }
        };
        var fallback = new CompletableFuture<Void>();
        var reloaded = new CompletableFuture<Void>();
        try (var watcher = new FileWatcher(timer, new Settings(DIRECTORY, null, Duration.ZERO));
             var periodic = new FileWatcher(scheduler, new Settings(DIRECTORY, Duration.ofMinutes(2), Duration.ZERO))) {
            periodic.watch(config, c -> {}, signal(POLLING, fallback).andThen(signal(APPLIED, reloaded)));
            watcher.watch(config, c -> {}, signal(POLLING, polling).andThen(signal(WATCHING, restored)));
            watcher.watch(file, c -> {
                if (((FileRefreshed) c).contents().length > 3) {
                    next.complete(null);
                }
            });
            Files.delete(parent);
            var temp = Files.writeString(file.resolveSibling("replacement"), "changed");
            Files.setLastModifiedTime(temp, FileTime.fromMillis(10_000));
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING);
            polling.get(15, TimeUnit.SECONDS);
            fallback.get(15, TimeUnit.SECONDS);
            next.get(15, TimeUnit.SECONDS);
            // The observer and the listener scheduling the fallback run independently.
            assertEquals(10_000L, scheduled.get(5, TimeUnit.SECONDS));
            Files.createDirectory(parent);
            Files.writeString(config, "back");
            periodic.watch(parent.resolve("second"), c -> {}, u -> {});
            reloaded.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(Instant.EPOCH.plusSeconds(120)), scheduler.getScheduledDeadlines());
            advanceTo(10);
            restored.get(5, TimeUnit.SECONDS);
            assertTrue(timer.getScheduledDeadlines().isEmpty());
        } finally {
            timer.shutdown();
        }
    }

    @Test
    void defaultObserverKeepsRepeatedFailuresLocalAndRecovers() throws Exception {
        assertThrows(NullPointerException.class, () -> new FileWatcher(null));
        assertThrows(NullPointerException.class, () -> new FileWatcher(scheduler, null));
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY)) {
            assertThrows(NullPointerException.class, () -> watcher.watch(file, null, updates::add));
            assertThrows(NullPointerException.class, () -> watcher.watch(file, c -> {}, null));
            var subscription = watcher.watch(file, c -> {
                if (c instanceof FileRefreshed f && f.contents().length != 3) {
                    throw new IllegalArgumentException();
                }
            });
            assertFalse(watcher.refresh());
            assertFalse(writeAndRefresh(watcher, "bad value"));
            assertFalse(writeAndRefresh(watcher, "invalid again"));
            assertUpdate(subscription.lastUpdate(), REJECTED, 3, 1);
            assertFalse(writeAndRefresh(watcher, "one"));
            assertUpdate(subscription.lastUpdate(), RECOVERED, 4, 1);
            Files.delete(file);
            assertTrue(watcher.refresh());
            assertUpdate(subscription.lastUpdate(), REMOVED, 5, 5);
        }
    }

    @Test
    void onlyTheDefaultRegistrationCoalescesRepeatedWarnings() throws Exception {
        Consumer<Update> observer = updates::add;
        try (var watcher = new FileWatcher(scheduler, FILE_ONLY, observer)) {
            var quiet = watcher.watch(file, c -> { throw new IOException(); });
            var detailed = watcher.watch(file, c -> { throw new IOException(); }, observer);
            assertFalse(writeAndRefresh(watcher, "different"));
            assertEquals(List.of(1L, 1L, 2L), updates.stream().map(Update::revision).toList());
            assertUpdate(quiet.lastUpdate(), REJECTED, 2, 0);
            assertUpdate(detailed.lastUpdate(), REJECTED, 2, 0);
        }
    }

    @Test
    void refreshesAllSelectedSubscriptionsEvenWhenTheirOwnersDiffer() throws Exception {
        try (var first = new FileWatcher(scheduler, FILE_ONLY); var second = new FileWatcher(scheduler, FILE_ONLY)) {
            var b = second.watch(file, c -> {
                if ("nested".equals(text(c))) {
                    assertFalse(first.refresh());
                }
            }, u -> { throw new IllegalStateException(); });
            var a = first.watch(file, c -> {
                if ("nested".equals(text(c))) {
                    assertTrue(b.refresh());
                }
            });
            Files.writeString(file, "nested");
            assertTrue(CompletableFuture.supplyAsync(a::refresh, Thread::startVirtualThread).get(5, TimeUnit.SECONDS));
            assertUpdate(a.lastUpdate(), APPLIED, 2, 2);
            assertUpdate(b.lastUpdate(), APPLIED, 2, 2);
            Files.writeString(file, "two");
            assertTrue(WatchedFile.refreshAll(List.of(a, b)));
            assertUpdate(a.lastUpdate(), APPLIED, 3, 3);
            assertUpdate(b.lastUpdate(), APPLIED, 3, 3);
            a.cancel();
            Files.writeString(file, "three");
            assertTrue(WatchedFile.refreshAll(List.of(a, b)));
            assertUpdate(a.lastUpdate(), APPLIED, 3, 3);
            assertUpdate(b.lastUpdate(), APPLIED, 4, 4);
        }
    }

    @Test
    void closingDuringInitialNoticePreventsAnyLaterDelivery() {
        var callbacks = new AtomicInteger();
        try (var watcher = new FileWatcher(scheduler)) {
            watcher.watch(file.resolve("absent"), c -> callbacks.incrementAndGet(), u -> watcher.close());
            assertEquals(0, callbacks.get());
            assertFalse(watcher.refresh());
        }
    }

    @Test
    void closeDuringSchedulingCancelsTheLateTimerAndSkipsInitialDelivery() throws Exception {
        var pause = new Pause();
        var cancelled = new AtomicInteger();
        var delivered = new AtomicInteger();
        var slow = scheduler((deadline, task) -> {
            pause.block();
            return cancelled::incrementAndGet;
        });
        try (var watcher = new FileWatcher(slow, FILE_ONLY);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var initial = pool.submit(() -> watcher.watch(file, c -> delivered.incrementAndGet()));
            pause.whileBlocked(() -> pool.submit(watcher::close).get(5, TimeUnit.SECONDS));
            initial.get(5, TimeUnit.SECONDS);
            assertEquals(1, cancelled.get());
            assertEquals(0, delivered.get());
        } finally {
            slow.shutdown();
        }
    }

    private static Consumer<Update> signal(Status status, CompletableFuture<Void> reached) {
        return update -> {
            if (update.status() == status) {
                reached.complete(null);
            }
        };
    }

    private boolean writeAndRefresh(FileWatcher watcher, String value) throws IOException {
        Files.writeString(file, value);
        return watcher.refresh();
    }

    private static String text(Change change) {
        return new String(((FileRefreshed) change).contents(), UTF_8);
    }

    private FileWatcher watch(Settings settings) {
        var watcher = new FileWatcher(scheduler, settings);
        watcher.watch(file, change -> {
            if (change instanceof FileRemoved) {
                throw new IOException("required");
            }
            String value = text(change);
            if ("bad".equals(value)) {
                throw new IOException("invalid");
            }
            accepted.add(value);
        }, updates::add);
        return watcher;
    }

    private InMemoryTaskScheduler scheduler(BiFunction<Long, ThrowingRunnable, Registration> schedule) {
        return new InMemoryTaskScheduler("custom", clock, DirectExecutorService.newInstance(), false) {
            @Override
            public Registration schedule(long deadline, ThrowingRunnable task) {
                return schedule.apply(deadline, task);
            }
        };
    }

    private void advanceTo(long seconds) {
        clock.setDelegate(Clock.fixed(Instant.EPOCH.plusSeconds(seconds), ZoneOffset.UTC));
    }

    private static class Pause {
        private final CompletableFuture<Void> entered = new CompletableFuture<>(), release = new CompletableFuture<>();

        void block() {
            entered.complete(null);
            release.join();
        }

        void whileBlocked(ThrowingRunnable task) throws Exception {
            try {
                entered.get(5, TimeUnit.SECONDS);
                task.run();
            } finally {
                release.complete(null);
            }
        }
    }

    private record Event<T>(WatchEvent.Kind<T> kind, T context) implements WatchEvent<T> {
        @Override public int count() { return 1; }
    }
}
