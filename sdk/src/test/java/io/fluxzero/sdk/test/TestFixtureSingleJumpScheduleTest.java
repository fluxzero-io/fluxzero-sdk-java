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

package io.fluxzero.sdk.test;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TestFixtureSingleJumpScheduleTest {
    static final Instant START = Instant.parse("2026-01-01T00:10:00Z");

    @ParameterizedTest(name = "async={0}, cron={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aPeriodicScheduleRunsOnceWhenTimeJumpsOverSeveralPeriods(boolean async, boolean cron) {
        fixture(async, cron).advanceTimeIncrementally(false)
                .whenTimeElapses(Duration.ofHours(5))
                .expectEvents(new Polled())
                .expectThat(fz -> assertEquals(
                        cron ? Instant.parse("2026-01-01T06:00:00Z") : START.plus(Duration.ofHours(6)),
                        fz.messageScheduler().getSchedule(scheduleId(cron)).map(Schedule::getDeadline).orElse(null)));
    }

    @ParameterizedTest(name = "cron={0}")
    @CsvSource({"false", "true"})
    void aPeriodicScheduleStillRunsForEveryPeriodWhenTimeAdvancesIncrementally(boolean cron) {
        fixture(false, cron)
                .whenTimeElapses(Duration.ofHours(5))
                .expectEvents(new Polled(), new Polled(), new Polled(), new Polled(), new Polled());
    }

    @ParameterizedTest(name = "async={0}")
    @CsvSource({"false", "true"})
    void aScheduleThatIsNotLateKeepsItsOwnDeadline(boolean async) {
        fixture(async, false).advanceTimeIncrementally(false)
                .whenTimeElapses(Duration.ofHours(1))
                .expectEvents(new Polled())
                .expectThat(fz -> assertEquals(
                        START.plus(Duration.ofHours(2)),
                        fz.messageScheduler().getSchedule(scheduleId(false)).map(Schedule::getDeadline).orElse(null)));
    }

    private static TestFixture fixture(boolean async, boolean cron) {
        Object handler = cron ? new CronHandler() : new DelayHandler();
        return (async ? TestFixture.createAsync() : TestFixture.create()).atFixedTime(START).registerHandlers(handler);
    }

    private static String scheduleId(boolean cron) {
        return (cron ? CronPoll.class : DelayPoll.class).getName();
    }

    @Periodic(cron = "0 * * * *", timeZone = "UTC")
    public record CronPoll() {
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.HOURS, initialDelay = 1)
    public record DelayPoll() {
    }

    public record Polled() {
    }

    static class CronHandler {
        @HandleSchedule
        void handle(CronPoll schedule) {
            Fluxzero.publishEvent(new Polled());
        }
    }

    static class DelayHandler {
        @HandleSchedule
        void handle(DelayPoll schedule) {
            Fluxzero.publishEvent(new Polled());
        }
    }
}
