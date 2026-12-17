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

package io.fluxzero.sdk.scheduling.client;

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.DirectExecutorService;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.tracking.MessageStore;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.common.Guarantee.STORED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalSchedulingClientTest {
    private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");
    private final ConsumerConfiguration consumer = ConsumerConfiguration.builder().name("reader").build();
    private final DelegatingClock time = new DelegatingClock();
    private final DelegatingClock timer = new DelegatingClock();
    private final InMemoryTaskScheduler scheduler = new InMemoryTaskScheduler(
            "schedule-test", timer, DirectExecutorService.newInstance(), false);

    private LocalSchedulingClient client() {
        return client(scheduler);
    }

    private LocalSchedulingClient client(InMemoryTaskScheduler taskScheduler) {
        timer.setDelegate(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        time.setDelegate(Clock.fixed(START, ZoneOffset.UTC));
        // Advancing the schedule clock must not itself notify the store.
        return new LocalSchedulingClient(null, Clock.tick(time, Duration.ofMillis(1))) {
            @Override
            InMemoryTaskScheduler createScheduler(MessageStore store) {
                return taskScheduler;
            }
        };
    }

    private void advance(long millis) {
        time.setDelegate(Clock.fixed(START.plusMillis(millis), ZoneOffset.UTC));
        timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC));
    }

    @Test
    void firstTrackerCanInitializeWhileAScanHoldsTheStoreLock() {
        try (var client = client(); var worker = Executors.newSingleThreadExecutor()) {
            var due = schedule("one", "one", START);
            client.schedule(STORED, due).join();
            var store = client.getMessageStore();
            var batch = store.scanBatch(-1L, 1, false, 0, message -> {
                // A concurrent first read must release the lazy initialization lock before it needs the store.
                assertTrue(Thread.holdsLock(store));
                var initialized = worker.submit(client::getTrackingStrategy);
                try {
                    assertSame(initialized.get(2, SECONDS), client.getTrackingStrategy());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return client.read("nested", -1L, consumer).resultNow().getMessages().contains(message);
            });
            assertEquals(List.of(due.getMessage()), batch.messages());
        }
    }

    @Test
    void directReadsKeepTheirClockFailuresAndDoNotArmTrackerWakeUps() {
        try (var client = client()) {
            client.schedule(STORED, schedule("one", "one", START.plusSeconds(5))).join();
            var failure = new DateTimeException("failed to read the schedule clock");
            var calls = new AtomicInteger();
            onClockRead(() -> {
                if (calls.getAndIncrement() == 0) {
                    throw failure;
                }
            });
            for (int i = 0; i < 2; i++) {
                calls.set(0);
                assertSame(failure, assertThrows(DateTimeException.class,
                        () -> client.readRange(0, Long.MAX_VALUE, 10)));
                assertEquals(1, calls.get());
                assertEquals(List.of(), client.readRange(0, Long.MAX_VALUE, 10));
                assertEquals(List.of(), wakeUps());
                client.getTrackingStrategy();
            }
        }
    }

    @Test
    void tickingClockDeliversOnTheFirstVisibleSecondWithoutAnotherWrite() throws Exception {
        try (var client = client()) {
            client.setClock(Clock.tick(time, Duration.ofSeconds(1)));
            var due = schedule("one", "one", START.plusMillis(50));
            client.schedule(STORED, due).join();
            var first = client.read("first", -1L, consumer);
            var second = client.read("second", -1L, consumer.toBuilder().name("other").build());
            advance(100);
            advance(999);
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            advance(1000);
            assertEquals(List.of(due.getMessage()), first.get(2, SECONDS).getMessages());
            assertEquals(List.of(due.getMessage()), second.get(2, SECONDS).getMessages());
            assertEquals(List.of(), wakeUps());
        }
    }

    @Test
    void tickBetweenApplicationClockReadAndRearmingCannotSkipTheNextCheck() throws Exception {
        try (var client = client()) {
            var due = schedule("one", "one", START.plusMillis(950));
            client.schedule(STORED, due).join();
            var read = client.read("tracker", -1L, consumer);
            time.setDelegate(new DelegatingClock() {
                @Override
                public long millis() {
                    // Return the previous tick, but let both clocks advance before the tracker can rearm.
                    advance(1_000);
                    return START.toEpochMilli();
                }

                @Override
                public Instant instant() {
                    return Instant.ofEpochMilli(millis());
                }
            });
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(999), ZoneOffset.UTC));
            assertEquals(List.of(due.getMessage()), read.get(2, SECONDS).getMessages());
            assertEquals(List.of(), wakeUps());
        }
    }

    @Test
    void cancellationDuringATickCheckRetainsTheNextDeadline() throws Exception {
        try (var client = client()) {
            client.setClock(Clock.tick(time, Duration.ofMinutes(1)));
            var first = schedule("one", "one", START.plusMillis(50));
            var second = schedule("two", "two", START.plusSeconds(2));
            client.schedule(STORED, first, second).join();
            var read = client.read("tracker", -1L, consumer);
            advance(100);
            client.cancelSchedule("one", STORED).join();
            advance(2_000);
            assertFalse(read.isDone());
            assertEquals(List.of(Instant.ofEpochSecond(4)), wakeUps());
            advance(59_999);
            assertFalse(read.isDone());
            assertEquals(List.of(Instant.ofEpochSecond(60)), wakeUps());
            advance(60_000);
            assertEquals(List.of(second.getMessage()), read.get(2, SECONDS).getMessages());
            assertEquals(List.of(), wakeUps());
        }
    }

    @Test
    void pendingReadWakesAtTheRoundedDeadlineWithoutAnotherWrite() throws Exception {
        try (var client = client()) {
            var due = new Schedule("payload", START.plusNanos(1)).getDeadline();
            assertEquals(START.plusMillis(1), due);
            var first = schedule("one", "first", due);
            var second = schedule("two", "second", due);
            var notifications = new AtomicInteger();
            client.registerMonitor(messages -> notifications.incrementAndGet());
            client.schedule(STORED, first, second).join();

            var read = client.read("tracker", -1L, consumer);
            assertFalse(read.isDone());
            advance(1);

            var batch = read.get(2, SECONDS);
            assertEquals(List.of(first.getMessage(), second.getMessage()), batch.getMessages());
            assertEquals(second.getMessage().getIndex(), batch.getLastIndex());
            assertEquals(1, notifications.get(), "A deadline is not another dispatch");
        }
    }

    @Test
    void waitingReaderSeesOnlyActiveSchedulesAfterReplacementAndCancellation() throws Exception {
        try (var client = client()) {
            var later = START.plusSeconds(60);
            client.schedule(STORED, schedule("change", "old", later), schedule("cancel", "gone", later)).join();
            var read = client.read("tracker", -1L, consumer);
            assertFalse(read.isDone());

            var earlier = START.plusMillis(10);
            var replacement = schedule("change", "new", earlier);
            var marker = schedule("marker", "ready", START);
            client.cancelSchedule("cancel", STORED).join();
            client.schedule(STORED, marker, replacement).join();

            // Consume the write notification before advancing time. Only the earlier deadline can wake this read.
            var batch = read.get(2, SECONDS);
            assertEquals(List.of(marker.getMessage()), batch.getMessages());
            assertFalse(client.hasSchedule("cancel"));
            assertEquals(replacement.getMessage(), client.getSchedule("change").getMessage());
            var next = client.read("tracker", batch.getLastIndex(), consumer);
            assertFalse(next.isDone());
            advance(10);
            var delivered = next.get(2, SECONDS);
            assertEquals(List.of(replacement.getMessage()), delivered.getMessages());

            advance(60_000);
            var immediate = consumer.toBuilder().maxWaitDuration(Duration.ZERO).build();
            assertEquals(List.of(), client.read("tracker", delivered.getLastIndex(), immediate)
                    .get(2, SECONDS).getMessages());
        }
    }

    @Test
    void timeoutThreadNeverReadsTheApplicationClock() throws Exception {
        var tasks = new InMemoryTaskScheduler("timeout-test", Clock.tick(timer, Duration.ofMillis(1)),
                                              Executors.newSingleThreadExecutor(), false);
        try (var client = client(tasks)) {
            var due = schedule("one", "one", START.plusMillis(1));
            client.schedule(STORED, due).join();
            var read = client.read("tracker", -1L, consumer);
            var timeoutThread = Thread.currentThread();
            var calledInline = new AtomicBoolean();
            onClockRead(() -> {
                if (Thread.currentThread() == timeoutThread) {
                    calledInline.set(true);
                }
            });
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(1), ZoneOffset.UTC));
            tasks.executeExpiredTasksAsync();
            assertEquals(List.of(due.getMessage()), read.get(2, SECONDS).getMessages());
            assertFalse(calledInline.get());
        }
    }

    private void onClockRead(Runnable action) {
        time.setDelegate(new DelegatingClock() {
            @Override
            public Instant instant() {
                action.run();
                return START.plusMillis(1);
            }

            @Override
            public long millis() {
                return instant().toEpochMilli();
            }
        });
    }

    @Test
    void transientClockFailureOnTheWakeUpDoesNotStrandTheRead() throws Exception {
        try (var client = client()) {
            var due = schedule("one", "one", START.plusMillis(1));
            client.schedule(STORED, due).join();
            var read = client.read("tracker", -1L, consumer);
            var other = client.read("other", -1L, consumer.toBuilder().name("other").build());
            var calls = new AtomicInteger();
            onClockRead(() -> {
                if (calls.incrementAndGet() == 2) {
                    throw new DateTimeException("Transient clock failure on second consumer");
                }
            });
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(1), ZoneOffset.UTC));
            assertEquals(List.of(due.getMessage()), read.get(2, SECONDS).getMessages());
            assertEquals(List.of(due.getMessage()), other.get(2, SECONDS).getMessages());
            assertEquals(3, calls.get());
        }
    }

    @Test
    void cancellationMovesTheSingleWakeUpAndRemovesItWhenEmpty() {
        try (var client = client()) {
            client.schedule(STORED, schedule("one", "one", START.plusMillis(1)),
                            schedule("two", "two", START.plusMillis(2))).join();
            var read = client.read("tracker", -1L, consumer);
            var reads = new AtomicInteger();
            onClockRead(reads::incrementAndGet);
            assertEquals(List.of(Instant.ofEpochMilli(1)), wakeUps());
            client.cancelSchedule("one", STORED).join();
            assertEquals(List.of(Instant.ofEpochMilli(2)), wakeUps());
            client.cancelSchedule("two", STORED).join();
            assertEquals(List.of(), wakeUps());
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(2), ZoneOffset.UTC));
            assertEquals(0, reads.get());
            assertFalse(read.isDone());
        }
    }

    @Test
    void expiringTheFirstScheduleMovesTheWakeUpToTheNextActiveId() throws Exception {
        try (var client = client()) {
            var serializer = new JacksonSerializer();
            var message = new SerializedMessage(
                    serializer.serialize("first"), Metadata.empty(), "old", START.toEpochMilli());
            var first = new SerializedSchedule("one", START.plusMillis(1).toEpochMilli(), message, false);
            var second = schedule("two", "next", START.plusMillis(2));
            client.schedule(STORED, first, second).join();
            var read = client.read("tracker", -1L, consumer);
            assertEquals(List.of(Instant.ofEpochMilli(1)), wakeUps());

            time.setDelegate(Clock.fixed(START.plusMillis(1), ZoneOffset.UTC));
            client.getMessageStore().removeExpiredSchedules(serializer);
            assertFalse(client.hasSchedule("one"));
            assertEquals(List.of(Instant.ofEpochMilli(2)), wakeUps());
            advance(2);
            assertEquals(List.of(second.getMessage()), read.get(2, SECONDS).getMessages());
        }
    }

    @Test
    void independentReadCannotConsumeAnotherReadersWakeUp() throws Exception {
        try (var client = client()) {
            var due = schedule("one", "one", START.plusMillis(1));
            client.schedule(STORED, due).join();
            var waiting = client.read("tracker", -1L, consumer);
            time.setDelegate(Clock.fixed(START.plusMillis(1), ZoneOffset.UTC));
            var other = client.read("other", -1L, consumer.toBuilder().name("other").build());
            assertEquals(List.of(due.getMessage()), other.get(2, SECONDS).getMessages());
            assertFalse(waiting.isDone());
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(1), ZoneOffset.UTC));
            assertEquals(List.of(due.getMessage()), waiting.get(2, SECONDS).getMessages());
        }
    }

    @Test
    void stationaryClockStopsRecheckingAfterOneMinute() throws Exception {
        try (var client = client()) {
            var due = schedule("one", "one", START.plusMillis(1));
            client.schedule(STORED, due).join();
            var read = client.read("tracker", -1L, consumer);
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(1), ZoneOffset.UTC));
            assertFalse(read.isDone());
            for (long second : new long[]{1, 2, 4, 8, 16, 32, 60}) {
                assertEquals(List.of(Instant.ofEpochSecond(second)), wakeUps());
                timer.setDelegate(Clock.fixed(Instant.ofEpochSecond(second), ZoneOffset.UTC));
                assertFalse(read.isDone());
            }
            assertEquals(List.of(), wakeUps());
            client.setClock(Clock.fixed(START.plusMillis(1), ZoneOffset.UTC));
            assertEquals(List.of(due.getMessage()), read.get(2, SECONDS).getMessages());
        }
    }

    @Test
    void changingTheClockDelegateWakesAReaderAfterTheTimerHasFired() throws Exception {
        try (var client = client()) {
            client.setClock(time);
            var due = schedule("one", "one", START.plusMillis(1));
            client.schedule(STORED, due).join();
            var read = client.read("tracker", -1L, consumer);
            timer.setDelegate(Clock.fixed(Instant.ofEpochMilli(1), ZoneOffset.UTC));
            assertFalse(read.isDone());
            assertEquals(List.of(Instant.ofEpochSecond(1)), wakeUps());
            timer.setDelegate(Clock.fixed(Instant.ofEpochSecond(60), ZoneOffset.UTC));
            assertFalse(read.isDone());
            assertEquals(List.of(), wakeUps());

            time.setDelegate(Clock.fixed(START.plusMillis(1), ZoneOffset.UTC));
            assertEquals(List.of(due.getMessage()), read.get(2, SECONDS).getMessages());
        }
    }

    private List<Instant> wakeUps() {
        // Read timeouts and tracker maintenance use absolute wall time, well beyond this timer's epoch.
        return scheduler.getScheduledDeadlines().stream().filter(t -> t.isBefore(Instant.EPOCH.plusSeconds(120))).toList();
    }

    private static SerializedSchedule schedule(String id, String messageId, Instant deadline) {
        var message = new SerializedMessage(new Data<>(new byte[0], "test", 0), Metadata.empty(),
                                            messageId, START.toEpochMilli());
        return new SerializedSchedule(id, deadline.toEpochMilli(), message, false);
    }
}
