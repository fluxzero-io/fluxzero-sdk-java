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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.scheduling.client.LocalSchedulingClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.sdk.configuration.ApplicationProperties.DEFAULTS_VERSION_PROPERTY;
import static io.fluxzero.sdk.scheduling.SchedulingInterceptor.AUTO_START_SELF_HANDLING_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers payloads that handle their own schedules. Such a self-handler is a local handler: its schedules stay in memory
 * unless it logs them, it runs once per schedule when it is also registered as a handler, and it ignores stored
 * schedules unless it allows external messages. Registration starts a {@code @Periodic} payload whose handler method
 * takes no parameter.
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

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    public static class SelfNoArg {
        @HandleSchedule
        void handle() {
            record("noArg");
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
    void payloadHandlingItsScheduleWithoutParameterIgnoresOtherSchedules(boolean async) {
        var fixture = fixture(async, Map.of(AUTO_START_SELF_HANDLING_PROPERTY, "true"), SelfNoArg.class);
        // A schedule of another type in the schedule log, for example one a tracked handler handles
        storeSchedule(fixture, new Ping(), "other");
        elapseThreeMinutes(fixture);
        assertEquals(List.of("noArg", "noArg", "noArg"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registrationStartsPayloadHandlingItsScheduleWithoutParameter(boolean async) {
        var fixture = elapseThreeMinutes(fixture(async, Map.of(AUTO_START_SELF_HANDLING_PROPERTY, "true"),
                                                 new SelfNoArg()));
        assertEquals(List.of("noArg", "noArg", "noArg"), calls(fixture));
        assertTrue(fixture.getFluxzero().messageScheduler().getSchedule(SelfNoArg.class.getName()).isPresent());
    }

    @ParameterizedTest
    @CsvSource(value = {
            "null, null, false", "2026.12.12, null, false", "2026.12.13, null, true", "2027.01.01, null, true",
            "2027.01.01, false, false", "null, true, true", "2026.12.12, true, true"}, nullValues = "null")
    void defaultsVersionDecidesWhetherRegistrationStartsPayload(String version, String override, boolean started) {
        var properties = new HashMap<String, String>();
        if (version != null) {
            properties.put(DEFAULTS_VERSION_PROPERTY, version);
        }
        if (override != null) {
            properties.put(AUTO_START_SELF_HANDLING_PROPERTY, override);
        }
        assertEquals(started, SchedulingInterceptor.autoStartsSelfHandlingPayloads(new SimplePropertySource(properties)));
        var fixture = elapseThreeMinutes(fixture(false, properties, new SelfNoArg()));
        assertEquals(started, fixture.getFluxzero().messageScheduler().getSchedule(SelfNoArg.class.getName())
                .isPresent());
        assertEquals(started ? 3 : 0, calls(fixture).size());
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void locallyHandledScheduleIsKeptInMemory(boolean async) {
        var fixture = fixture(async, new SelfParam());
        var schedulingClient = (LocalSchedulingClient) fixture.getFluxzero().client().getSchedulingClient();
        String scheduleId = SelfParam.class.getName();
        assertNull(schedulingClient.getSchedule(scheduleId));
        assertTrue(fixture.getFluxzero().messageScheduler().getSchedule(scheduleId).isPresent());
        fixture.whenNothingHappens().expectSchedules(SelfParam.class);

        fixture.getFluxzero().messageScheduler().cancelSchedule(scheduleId);
        assertTrue(fixture.getFluxzero().messageScheduler().getSchedule(scheduleId).isEmpty());
        elapseThreeMinutes(fixture);
        assertEquals(List.of(), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingLocalHandlerKeepsScheduleInMemoryAndPublishesItWhenHandled(boolean async) {
        var fixture = fixture(async, new LoggedObserver());
        var schedulingClient = (LocalSchedulingClient) fixture.getFluxzero().client().getSchedulingClient();
        fixture.given(fc -> fc.messageScheduler().schedule(new Logged(), "logged", Duration.ofMinutes(1)));
        assertNull(schedulingClient.getSchedule("logged"));
        assertTrue(fixture.getFluxzero().messageScheduler().getSchedule("logged").isPresent());

        fixture.whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of("logged", "observed"), calls(fixture).stream().sorted().toList());
    }

    @Test
    void storedScheduleOfLocalSelfHandlerIsIgnored() {
        var fixture = fixture(true, new Reminder());
        storeSchedule(fixture, new Reminder(), "stored");
        fixture.whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of(), calls(fixture));
    }

    @Test
    void schedulingInMemoryReplacesAStoredScheduleWithTheSameId() {
        var fixture = fixture(true, new ExternalPingHandler());
        storeSchedule(fixture, new Ping(), "stored");
        fixture.given(fc -> fc.messageScheduler().schedule(new Ping(), "stored", Duration.ofMinutes(1)))
                .whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of("externalPing"), calls(fixture));
        assertNull(((LocalSchedulingClient) fixture.getFluxzero().client().getSchedulingClient())
                           .getSchedule("stored"));
    }

    @Test
    void cancellingAnInMemoryScheduleAlsoCancelsAStoredScheduleWithTheSameId() {
        var fixture = fixture(true, new ExternalPingHandler());
        fixture.given(fc -> fc.messageScheduler().schedule(new Ping(), "stored", Duration.ofMinutes(1)));
        storeSchedule(fixture, new Ping(), "stored");
        fixture.given(fc -> fc.messageScheduler().cancelSchedule("stored"))
                .whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of(), calls(fixture));
    }

    @Test
    void storedScheduleReachesSelfHandlerThatAllowsExternalMessages() {
        var fixture = fixture(true, new ExternalReminder());
        storeSchedule(fixture, new ExternalReminder(), "stored");
        fixture.whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of("external"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void storedPeriodicScheduleOfLocalSelfHandlerIsReplacedInMemory(boolean async) {
        var fixture = fixture(async);
        String scheduleId = SelfParam.class.getName();
        storeSchedule(fixture, new SelfParam(), scheduleId);
        fixture.registerHandlers(new SelfParam());
        var schedulingClient = (LocalSchedulingClient) fixture.getFluxzero().client().getSchedulingClient();
        assertNull(schedulingClient.getSchedule(scheduleId));
        elapseThreeMinutes(fixture);
        assertEquals(List.of("param", "param", "param"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void storedLoggedPeriodicScheduleIsHandledLocallyAfterRestart(boolean async) {
        var fixture = fixture(async);
        String scheduleId = LoggedPeriodic.class.getName();
        storeSchedule(fixture, new LoggedPeriodic(), scheduleId);
        fixture.registerHandlers(LoggedPeriodic.class);
        elapseThreeMinutes(fixture);
        assertEquals(List.of("loggedPeriodic", "loggedPeriodic", "loggedPeriodic"), calls(fixture));
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @LocalHandler(logMessage = true)
    public static class LoggedPeriodic {
        @HandleSchedule
        void handle(LoggedPeriodic self) {
            record("loggedPeriodic");
        }
    }

    @Test
    void externalCommandIsNotHandledByRegisteredSelfHandler() {
        var fixture = fixture(true, new SelfCommand());
        var command = new Message(new SelfCommand()).serialize(fixture.getFluxzero().serializer());
        fixture.getFluxzero().client().getGatewayClient(MessageType.COMMAND).append(Guarantee.STORED, command).join();
        fixture.whenNothingHappens().expectThat(fc -> {});
        assertEquals(List.of(), calls(fixture));

        fixture.whenCommand(new SelfCommand()).expectThat(fc -> {});
        assertEquals(List.of("command"), calls(fixture));
    }

    @Test
    void inMemoryScheduleFallsBackToRuntimeWhenNoLocalHandlerHandlesIt() {
        var fixture = fixture(true, new PingObserver());
        var scheduler = (DefaultMessageScheduler) fixture.getFluxzero().messageScheduler();
        var registration = scheduler.registerHandler(new LocalPingHandler());
        fixture.given(fc -> fc.messageScheduler().schedule(new Ping(), "ping", Duration.ofMinutes(1)));
        var schedulingClient = (LocalSchedulingClient) fixture.getFluxzero().client().getSchedulingClient();
        assertNull(schedulingClient.getSchedule("ping"));

        registration.cancel();
        fixture.whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of("observed ping"), calls(fixture));
    }

    @Test
    void storedScheduleReplacesInMemoryScheduleWithTheSameId() {
        var fixture = fixture(true, new PingObserver());
        var scheduler = (DefaultMessageScheduler) fixture.getFluxzero().messageScheduler();
        var registration = scheduler.registerHandler(new LocalPingHandler());
        fixture.given(fc -> fc.messageScheduler().schedule(new Ping(), "ping", Duration.ofMinutes(1)));
        assertEquals(1, scheduler.getInMemorySchedules().size());

        // Without its local handler the same ID is stored; the in-memory schedule must not outlive it
        registration.cancel();
        Instant deadline = fixture.getFluxzero().clock().instant().plus(Duration.ofMinutes(3));
        fixture.given(fc -> fc.messageScheduler().schedule(new Ping(), "ping", deadline));
        assertEquals(List.of(), scheduler.getInMemorySchedules());
        assertEquals(deadline, scheduler.getSchedule("ping").orElseThrow().getDeadline());

        fixture.whenTimeElapses(Duration.ofMinutes(1)).expectThat(fc -> {});
        assertEquals(List.of(), calls(fixture));
        assertEquals(deadline, scheduler.getSchedule("ping").orElseThrow().getDeadline());
        fixture.whenTimeElapses(Duration.ofMinutes(2)).expectThat(fc -> {});
        assertEquals(List.of("observed ping"), calls(fixture));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggedPeriodicScheduleIsPublishedEveryPeriod(boolean async) {
        var fixture = elapseThreeMinutes(fixture(async, LoggedPeriodic.class, new LoggedPeriodicObserver()));
        assertEquals(List.of("loggedPeriodic", "loggedPeriodic", "loggedPeriodic",
                             "observedPeriodic", "observedPeriodic", "observedPeriodic"),
                     calls(fixture).stream().sorted().toList());
    }

    public static class LoggedPeriodicObserver {
        @HandleSchedule
        void observe(LoggedPeriodic schedule) {
            record("observedPeriodic");
        }
    }

    public record Ping() {
    }

    @LocalHandler
    public static class LocalPingHandler {
        @HandleSchedule
        void on(Ping ping) {
            record("local ping");
        }
    }

    public static class PingObserver {
        @HandleSchedule
        void on(Ping ping) {
            record("observed ping");
        }
    }

    @LocalHandler(logMessage = true)
    public record Logged() {
        @HandleSchedule
        void handle(Logged self) {
            record("logged");
        }
    }

    public static class LoggedObserver {
        @HandleSchedule
        void observe(Logged schedule) {
            record("observed");
        }
    }

    @LocalHandler(allowExternalMessages = true)
    public static class ExternalPingHandler {
        @HandleSchedule
        void handle(Ping ping) {
            record("externalPing");
        }
    }

    @LocalHandler(allowExternalMessages = true)
    public record ExternalReminder() {
        @HandleSchedule
        void handle(ExternalReminder self) {
            record("external");
        }
    }

    public record SelfCommand() {
        @HandleCommand
        void handle() {
            record("command");
        }
    }

    // Stores a schedule as another application, or an earlier SDK version, would have
    private static void storeSchedule(TestFixture fixture, Object payload, String scheduleId) {
        Fluxzero fluxzero = fixture.getFluxzero();
        Instant deadline = fluxzero.clock().instant().plus(Duration.ofMinutes(1));
        var message = new Schedule(payload, scheduleId, deadline)
                .addMetadata(Schedule.scheduleIdMetadataKey, scheduleId).serialize(fluxzero.serializer());
        fluxzero.client().getSchedulingClient().schedule(
                Guarantee.STORED, new SerializedSchedule(scheduleId, deadline.toEpochMilli(), message, false)).join();
    }
}
