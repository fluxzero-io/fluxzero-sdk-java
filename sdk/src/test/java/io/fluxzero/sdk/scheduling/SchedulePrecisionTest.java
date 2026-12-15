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

package io.fluxzero.sdk.scheduling;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchedulePrecisionTest {
    private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant SECOND = START.plusSeconds(10);

    @Test
    void deadlinesPreserveWholeMillisecondsAndRoundUpAcrossSeconds() {
        assertEquals(SECOND, deadline(SECOND));
        assertEquals(SECOND.plusMillis(1), deadline(SECOND.plusNanos(1)));
        assertEquals(SECOND.plusMillis(1), deadline(SECOND.plusNanos(999_999)));
        assertEquals(SECOND.plusMillis(1), deadline(SECOND.plusMillis(1)));
        assertEquals(SECOND.plusSeconds(1), deadline(SECOND.plusNanos(999_999_999)));
        assertEquals(Instant.EPOCH, deadline(Instant.EPOCH.minusNanos(1)));
        assertEquals(Instant.ofEpochMilli(-1), deadline(Instant.ofEpochMilli(-2).plusNanos(1)));
    }

    private static Instant deadline(Instant requested) {
        return new Schedule("payload", requested).getDeadline();
    }

    @Test
    void roundedDeadlineMustFitTheSchedulerIndex() {
        Instant first = IndexUtils.timestampFromIndex(Long.MIN_VALUE);
        Instant last = IndexUtils.timestampFromIndex(Long.MAX_VALUE);
        assertEquals(first, deadline(first.minusNanos(1)));
        assertEquals(last, deadline(last.minusNanos(1)));
        assertEquals(last, deadline(last));
        assertThrows(IllegalArgumentException.class, () -> deadline(first.minusMillis(1)));
        assertThrows(IllegalArgumentException.class, () -> deadline(last.plusNanos(1)));
        assertThrows(IllegalArgumentException.class, () -> deadline(last.plusMillis(1)));
        assertThrows(IllegalArgumentException.class, () -> deadline(Instant.MAX));
    }

    @Test
    void reschedulingOffsetsTheStoredMillisecondAndKeepsTheScheduleIdentity() {
        Schedule original = new Schedule("payload", Metadata.of("key", "value"), "same", SECOND.plusNanos(1));
        assertEquals(SECOND.plusMillis(1), original.getDeadline());
        assertEquals(original.getDeadline(), original.withPayload("other").getDeadline());
        Schedule shifted = original.reschedule(Duration.ofNanos(1));
        assertEquals(SECOND.plusMillis(2), shifted.getDeadline());
        assertEquals(original.getScheduleId(), shifted.getScheduleId());
        assertEquals(original.getMetadata(), shifted.getMetadata());
        assertNotEquals(original.getMessageId(), shifted.getMessageId());
        assertEquals(SECOND.plusMillis(1).plusSeconds(1), original.reschedule(Duration.ofSeconds(1)).getDeadline());
    }

    @Test
    void replacementAndIfAbsentKeepIdentityAndUseTheEffectiveDeadline() {
        var id = ScheduleId.of("reminder", "one");
        Instant due = SECOND.plusSeconds(1).minusNanos(1);
        Message replacement = new Message("new", Metadata.of("key", "value"));
        TestFixture.create().atFixedTime(START)
                .givenSchedules(new Schedule("old", id.toString(), SECOND))
                .given(fc -> fc.messageScheduler().schedule(replacement, id, due))
                .givenTimeAdvancedTo(due) // Still pending until the next whole millisecond.
                .whenExecuting(fc -> Fluxzero.schedule(new Schedule("later", id.toString(), due.plusSeconds(1)), true))
                .expectNoErrors().expectOnlySchedules("new")
                .expectThat(fc -> {
                    Schedule stored = fc.messageScheduler().getSchedule(id).orElseThrow();
                    assertEquals(SECOND.plusSeconds(1), stored.getDeadline());
                    assertEquals(replacement.getMessageId(), stored.getMessageId());
                    assertEquals("value", stored.getMetadata().get("key"));
                });
    }

    @Test
    void syntheticExpiryAtAFractionalClockDoesNotWaitForTheNextMillisecond() {
        var handler = new Handler();
        var now = START.plusNanos(1);
        TestFixture.create(handler).atFixedTime(now)
                .givenExpiredSchedules(new WakeUp("given", now))
                .whenScheduleExpires(new WakeUp("when", now))
                .expectNoErrors().expectNoSchedules();
        assertEquals(List.of("wake given", "wake when"), handler.calls);
        assertEquals(List.of(now, now), handler.accepted);
    }

    @Periodic(delay = 10_000, initialDelay = 10_000, autoStart = false)
    record Tick() {}

    @Test
    void periodicStartsAndAutomaticFollowUpsKeepTheirCadence() {
        TestFixture.create().atFixedTime(START.plusNanos(1)).registerHandlers(new PeriodicHandler())
                .whenExecuting(fc -> Fluxzero.schedulePeriodic(new Tick(), "manual"))
                .expectNoErrors()
                .expectThat(fc -> {
                    var scheduler = fc.messageScheduler();
                    assertEquals(SECOND, scheduler.getSchedule("manual").orElseThrow().getDeadline());
                    assertEquals(SECOND, scheduler.getSchedule("auto").orElseThrow().getDeadline());
                })
                .andThen().whenTimeAdvancesTo(SECOND)
                .expectNoErrors()
                .expectSchedule(s -> "auto".equals(s.getScheduleId()) && SECOND.plusSeconds(5).equals(s.getDeadline()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nonPeriodicFollowUpsRoundUpAfterResolvingTheDeadline(boolean async) {
        Instant due = SECOND.plusSeconds(5).plusNanos(1);
        Instant delivery = SECOND.plusSeconds(5).plusMillis(1);
        var handler = new FollowUps();
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .atFixedTime(START)
                .givenSchedules(new Schedule(new RetryAt(due), "absolute", SECOND),
                                new Schedule(new RetryAfter(Duration.between(SECOND, due)), "relative", SECOND))
                .whenTimeAdvancesTo(SECOND)
                .expectNoErrors()
                .expectThat(fc -> {
                    var scheduler = fc.messageScheduler();
                    assertEquals(delivery, scheduler.getSchedule("absolute").orElseThrow().getDeadline());
                    assertEquals(delivery, scheduler.getSchedule("relative").orElseThrow().getDeadline());
                });
    }

    record RetryAt(Instant due) {}
    record RetryAfter(Duration delay) {}

    static class FollowUps {
        @HandleSchedule Instant retry(RetryAt retry) { return retry.due(); }
        @HandleSchedule Duration retry(RetryAfter retry) { return retry.delay(); }
    }

    public record Ping() {}

    static class PeriodicHandler {
        @HandleSchedule
        @Periodic(initialDelay = 10_000, delay = 10_000, scheduleId = "auto")
        Duration wake(Ping ping) {
            return Duration.ofSeconds(5).plusNanos(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneShotTimersSurviveAPreciseTimeGuard(boolean async) {
        var handler = new Handler();
        var delay = Duration.ofSeconds(10);
        var due = SECOND.plusNanos(1);
        var delivery = SECOND.plusMillis(1);
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .atFixedTime(START.plusNanos(1))
                .given(fc -> {
                    Fluxzero.schedule(new WakeUp("absolute", due), "a", due);
                    Fluxzero.schedule(new WakeUp("relative", due), "b", delay);
                    Fluxzero.scheduleCommand(new Run("absolute", due), "c", due);
                    Fluxzero.scheduleCommand(new Run("relative", due), "d", delay);
                })
                .whenTimeAdvancesTo(SECOND)
                .expectNoErrors()
                .expectThat(fc -> assertTrue(handler.calls.isEmpty(), handler.calls::toString))
                .andThen().whenTimeAdvancesTo(delivery)
                .expectNoErrors().expectNoSchedules();
        assertEquals(List.of("run absolute", "run relative", "wake absolute", "wake relative"),
                     handler.calls.stream().sorted().toList());
        assertEquals(List.of(delivery, delivery, delivery, delivery), handler.accepted);
    }

    record WakeUp(String id, Instant due) {}
    record Run(String id, Instant due) {}

    static class Handler {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Instant> accepted = new CopyOnWriteArrayList<>();

        @HandleSchedule void wake(WakeUp event) { accept("wake " + event.id(), event.due()); }
        @HandleCommand void run(Run command) { accept("run " + command.id(), command.due()); }

        void accept(String id, Instant due) {
            calls.add(id);
            Instant now = Fluxzero.currentTime();
            if (!now.isBefore(due)) {
                accepted.add(now);
            }
        }
    }
}
