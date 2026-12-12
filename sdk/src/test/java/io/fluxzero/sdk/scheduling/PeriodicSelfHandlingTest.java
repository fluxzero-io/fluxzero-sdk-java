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

package io.fluxzero.sdk.scheduling;

import io.fluxzero.common.Registration;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers payloads that handle their own schedules: they run once per schedule when they are also registered as a
 * handler.
 */
class PeriodicSelfHandlingTest {
    // Calls per application, so that parallel tests do not see each other's calls
    private static final Map<Fluxzero, List<String>> calls = new ConcurrentHashMap<>();

    private static void record(String call) {
        calls.computeIfAbsent(Fluxzero.get(), ignored -> new CopyOnWriteArrayList<>()).add(call);
    }

    private static List<String> calls(TestFixture fixture) {
        return calls.getOrDefault(fixture.getFluxzero(), List.of());
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    public static class SelfParam {
        @HandleSchedule
        void handle(SelfParam self) {
            record("param");
        }
    }


    public record Reminder() {
        @HandleSchedule
        void handle(Reminder self) {
            record("reminder");
        }
    }

    private static TestFixture fixture(boolean async, Map<String, String> properties, Object... handlers) {
        var builder = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(properties).andThen(existing));
        return async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers);
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return fixture(async, Map.of(), handlers);
    }

    private static TestFixture elapseThreeMinutes(TestFixture fixture) {
        fixture.whenTimeElapses(Duration.ofMinutes(1)).andThen()
                .whenTimeElapses(Duration.ofMinutes(1)).andThen()
                .whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        return fixture;
    }

    private static TestFixture scheduleReminderAndElapse(TestFixture fixture) {
        fixture.given(fc -> fc.messageScheduler().schedule(new Reminder(), Duration.ofMinutes(1)))
                .whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        return fixture;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredSelfHandlingPayloadRunsOncePerPeriod(boolean async) {
        var fixture = elapseThreeMinutes(fixture(async, new SelfParam()));
        assertEquals(List.of("param", "param", "param"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredSelfHandlingClassRunsOncePerPeriod(boolean async) {
        var fixture = elapseThreeMinutes(fixture(async, SelfParam.class));
        assertEquals(List.of("param", "param", "param"), calls(fixture));
    }



    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unregisteredPayloadStillHandlesItsOwnSchedule(boolean async) {
        var fixture = scheduleReminderAndElapse(fixture(async));
        assertEquals(List.of("reminder"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredPayloadScheduledByHandRunsOnce(boolean async) {
        var fixture = scheduleReminderAndElapse(fixture(async, new Reminder()));
        assertEquals(List.of("reminder"), calls(fixture));
    }

    @Test
    void cancellingTrackedRegistrationRestoresLocalSelfHandling() {
        var fixture = fixture(false);
        var scheduler = (DefaultMessageScheduler) fixture.getFluxzero().messageScheduler();
        Registration registration = scheduler.registerTrackedHandler(new Reminder());
        scheduleReminderAndElapse(fixture);
        assertEquals(List.of(), calls(fixture));

        registration.cancel();
        scheduleReminderAndElapse(fixture);
        assertEquals(List.of("reminder"), calls(fixture));
    }
}
