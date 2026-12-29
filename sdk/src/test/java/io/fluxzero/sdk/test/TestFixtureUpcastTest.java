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

package io.fluxzero.sdk.test;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.MockException;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Old messages of every kind, which an upcaster renames, splits or drops. {@link TestFixtureModelApiTest} has events. */
class TestFixtureUpcastTest {
    private static final Object USER = new MockUser("reader");

    static Stream<Arguments> kinds() {
        return Stream.of(false, true).flatMap(async -> Stream.of(Kind.values()).map(kind -> arguments(async, kind)));
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void givenHandlesEveryResultOnce(boolean async, Kind kind) {
        for (List<String> values : results()) {
            for (Object old : List.of(old(values), message("com.example.Old", values))) {
                if (kind.name().startsWith("WEB_REQUEST") && old instanceof SerializedMessage) {
                    continue; // is always given as WebRequest
                }
                Log log = new Log();
                kind.given(fixture(async, log), old).whenNothingHappens().expectNoErrors();
                assertEquals(kind.handled(values), log.handled);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void whenHandlesEveryResultOnceAndReturnsTheFirstAnswer(boolean async, Kind kind) {
        for (List<String> values : results()) {
            Log log = new Log();
            TestFixture fixture = fixture(async, log);
            if (values.isEmpty()) {
                assertThrows(DeserializationException.class, () -> kind.when(fixture, old(values)));
            } else {
                Then<?> then = kind.when(fixture, old(values)).expectNoErrors();
                if (kind.isRequest()) {
                    then.expectResult(values.getFirst());
                }
            }
            assertEquals(kind.handled(values), log.handled);
        }
    }

    /** As in an application, where the sender gets the first answer to the ID of its request. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultThatNobodyHandlesIsSkippedUnlessThereIsNoOther(boolean async) {
        Log log = new Log();
        TestFixture fixture = fixture(async, log).resultTimeout(Duration.ofMillis(100));
        fixture.givenCommands(old(List.of("unhandled", "a")))
                .whenCommand(old(List.of("unhandled", "b", "c"))).expectResult("b");
        assertEquals(List.of("a", "b", "c"), log.handled);
        assertThrows(IllegalStateException.class,
                     () -> fixture.givenCommands(old(List.of("unhandled", "unhandled"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resultsOfAnOldWebRequestShareItsId(boolean async) {
        List<String> ids = new CopyOnWriteArrayList<>();
        fixture(async, new Object() {
            @HandlePost("/do")
            String handle(Do request, WebRequest envelope) {
                ids.add(envelope.getMessageId());
                return request.value();
            }
        }).whenWebRequest(WebRequest.post("/do").payload(old(List.of("a", "b", "c"))).build().withMessageId("source"))
                .expectResult("a").expectNoWebRequests();
        assertEquals(List.of("source", "source", "source"), ids);
    }

    /** It is not scheduled then, so every result is awaited like that of any other command. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOldScheduleCanBeSentAsCommand(boolean async) {
        List<String> handled = new CopyOnWriteArrayList<>();
        fixture(async, new Object() {
            @HandleCommand
            String handle(Do command) {
                handled.add(command.value());
                return command.value();
            }
        }).whenCommand(new Schedule(old(List.of("a", "b", "c")), "id", Instant.EPOCH)).expectResult("a");
        assertEquals(List.of("a", "b", "c"), handled);
    }

    /** Its elements are separate messages, as opposed to the results of a split. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSerializedCollectionThatNoUpcasterSplitsStopsAtTheFirstFailure(boolean async) {
        Log log = new Log();
        TestFixture fixture = fixture(async, log);
        Data<byte[]> collection = fixture.getFluxzero().serializer().serialize(
                new ArrayList<>(List.of(new Do("a"), new Do("fail"), new Do("b"))));
        assertThrows(IllegalStateException.class, () -> fixture.givenCommands(collection));
        assertEquals(List.of("a", "fail"), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultThatFailsDoesNotStopTheNextOnes(boolean async) {
        Log log = new Log();
        fixture(async, log).whenCommand(old(List.of("fail", "b"))).expectExceptionalResult(MockException.class);
        assertEquals(List.of("fail", "b"), log.handled);

        TestFixture fixture = fixture(async, log);
        assertThrows(IllegalStateException.class, () -> fixture.givenCommands(old(List.of("fail", "c"))));
        assertEquals(List.of("fail", "b", "fail", "c"), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyResultOfASplitCommandIsAppliedToAModel(boolean async) {
        SerializedMessage command = message("com.example.AddAll", List.of("a", "b", "c"));
        fixture(async, Create.class, Add.class)
                .givenCommands(new Create("basket"), command, command)
                .whenCommand(message("com.example.AddAll", List.of("d", "e")).withMetadata(Metadata.of("k", "v")))
                .expectOnlyEvents(new Add("basket", "d"), new Add("basket", "e"))
                .andThen()
                .whenApplying(fc -> Fluxzero.loadModel("basket", Basket.class).get().values())
                .expectResult(List.of("a", "b", "c", "d", "e"));
    }

    @ParameterizedTest
    @CsvSource({"false,EVENT", "true,EVENT", "false,NOTIFICATION", "true,NOTIFICATION", "false,CUSTOM", "true,CUSTOM", "false,EXPIRED_SCHEDULE",
                "true,EXPIRED_SCHEDULE"})
    void aHandlerAppliesEveryResultOfASplitMessageToAModel(boolean async, String kind) {
        TestFixture fixture = fixture(async, Create.class, kind.equals("NOTIFICATION") ? new Object() {
            @HandleNotification
            void handle(Do message, Message envelope) {
                add(message, envelope);
            }
        } : new Object() {
            @HandleEvent
            @HandleCustom("topic")
            @HandleSchedule
            void handle(Do message, Message envelope) {
                add(message, envelope);
            }
        }).givenCommands(new Create("basket"));
        SerializedMessage old = message("com.example.Old", List.of("a", "b", "c"));
        (List.of("EVENT", "NOTIFICATION").contains(kind) ? fixture.givenEvents(old) : Kind.valueOf(kind).given(fixture, old))
                .whenApplying(fc -> Fluxzero.loadModel("basket", Basket.class).get().values())
                .expectResult(List.of("a", "b", "c"));
    }

    /** The fixture applies a given event to its Model itself, after which the handler repeats the same commit. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aHandlerThatAppliesASplitEventAsWellDoesNotApplyItTwice(boolean async) {
        SerializedMessage old = message("com.example.AddAll", List.of("unhandled", "a", "b"));
        fixture(async, new Object() {
            @HandleEvent
            void handle(Add event, Message envelope) {
                Fluxzero.loadAggregate("basket", Basket.class).apply(envelope);
            }
        }).givenEvents(new Create("basket"), old, old)
                .whenEvent(old)
                .expectThat(fc -> assertEquals(
                        List.of("a", "b"), Fluxzero.loadModel("basket", Basket.class).get().values()));
    }

    private static void add(Do message, Message envelope) {
        assertFalse(envelope.getMetadata().containsKey(DeserializingMessage.SPLIT_PART_METADATA_KEY));
        Fluxzero.assertAndApply(envelope.withPayload(new Add("basket", message.value())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOldMessageThatIsAddedToTheLogDirectlyIsAwaited(boolean async) {
        Log log = new Log();
        fixture(async, log)
                .whenExecuting(fc -> {
                    var gateway = fc.client().getGatewayClient(MessageType.COMMAND);
                    gateway.append(Guarantee.STORED, message("com.example.Old", List.of("a", "b"))).join();
                    gateway.append(Guarantee.STORED, message("com.example.Old", List.of())).join();
                })
                .expectOnlyCommands(new Do("a"), new Do("b"));
        assertEquals(async ? List.of("a", "b") : List.of(), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingAnOldScheduleCancelsEveryResult(boolean async) {
        for (boolean command : List.of(false, true)) {
            Log log = new Log();
            TestFixture fixture = fixture(async, log).atFixedTime(Instant.EPOCH);
            Schedule schedule = new Schedule(old(List.of("a", "b")), "id", Instant.EPOCH.plusSeconds(10));
            (command ? fixture.givenScheduledCommands(schedule) : fixture.givenSchedules(schedule))
                    .whenExecuting(fc -> fc.messageScheduler().cancelSchedule("id"))
                    .andThen()
                    .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20))
                    .expectNoErrors();
            assertEquals(List.of(), log.handled);
        }
    }

    /** Schedules with the same deadline are handled in any order by the synchronous fixture. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingAnOldScheduleWhenItIsDueCancelsEveryResultOrNone(boolean async) {
        for (int i = 0; i < 10; i++) {
            List<String> handled = new CopyOnWriteArrayList<>();
            fixture(async, new Object() {
                @HandleSchedule
                void handle(Do message) {
                    if (message.value().equals("cancel")) {
                        Fluxzero.cancelSchedule("id");
                    } else {
                        handled.add(message.value());
                    }
                }
            }).atFixedTime(Instant.EPOCH)
                    .givenSchedules(new Schedule(new Do("cancel"), "other", Instant.EPOCH.plusSeconds(10)),
                                    new Schedule(old(List.of("a", "b")), "id", Instant.EPOCH.plusSeconds(10)))
                    .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(10)).expectNoErrors();
            assertTrue(handled.isEmpty() || handled.equals(List.of("a", "b")), handled.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOldScheduleReplacesAnEarlierOneWithTheSameId(boolean async) {
        Log log = new Log();
        TestFixture fixture = fixture(async, log).atFixedTime(Instant.EPOCH);
        Schedule schedule = new Schedule(old(List.of("a", "b")), "id", Instant.EPOCH.plusSeconds(10));
        fixture.givenSchedules(schedule, schedule).whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("a", "b"), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oldSchedulesWithTheSameMessageIdAreHandledSeparately(boolean async) {
        ScheduleLog log = new ScheduleLog();
        fixture(async, log).atFixedTime(Instant.EPOCH)
                .givenSchedules(sameMessageId(old(List.of("a", "b")), "first", 10),
                                sameMessageId(old(List.of("c", "d")), "second", 15))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("a 10", "b 10", "c 15", "d 15"), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOldScheduleMayBeOverdue(boolean async) {
        for (String first : List.of("a", "unhandled")) {
            Log log = new Log();
            fixture(async, log).atFixedTime(Instant.EPOCH)
                    .whenScheduleExpires(sameMessageId(old(List.of(first, "b")), "id", -10)).expectNoErrors();
            assertEquals(first.equals("a") ? List.of("a", "b") : List.of("b"), log.handled);
        }
    }

    /** The first result is kept in memory for the handler, and stored after all when the handler does not accept it. */
    @Test
    void aLocalHandlerMayAcceptOnlyALaterResultOfAnOldSchedule() {
        List<String> handled = new CopyOnWriteArrayList<>();
        @LocalHandler
        class Handler {
            @HandleSchedule
            void handle(Visit visit, Basket basket) {
                handled.add(basket.id());
            }
        }
        fixture(false, new Handler()).atFixedTime(Instant.EPOCH)
                .givenCommands(new Create("basket"))
                .givenSchedules(new Schedule(message("com.example.OldVisits", List.of("missing", "basket")).getData(),
                                             "id", Instant.EPOCH.plusSeconds(10)))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("basket"), handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resultsOfAnOldScheduleMayGenerateValues(boolean async) {
        List<String> handled = new CopyOnWriteArrayList<>();
        fixture(async, new Object() {
            @HandleSchedule
            void handle(Generated message) {
                handled.add(message.value());
            }
        }).atFixedTime(Instant.EPOCH)
                .givenSchedules(new Schedule(message("com.example.OldGenerated", List.of("a", "b")).getData(), "id",
                                             Instant.EPOCH.plusSeconds(10)))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("a", "b"), handled);
    }

    /** A replacement can have the message ID of the schedule that it replaces. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplacedOldScheduleIsNotHandled(boolean async) {
        ScheduleLog log = new ScheduleLog();
        Schedule old = sameMessageId(old(List.of("a", "b")), "id", 10);
        fixture(async, log).atFixedTime(Instant.EPOCH)
                .givenSchedules(old).givenScheduledCommands(old)
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("command a", "command b"), log.handled);

        log.handled.clear();
        fixture(async, log).atFixedTime(Instant.EPOCH)
                .givenSchedules(old, sameMessageId(new Do("postpone"), "other", 5))
                .givenTimeAdvancedTo(Instant.EPOCH.plusSeconds(5))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(30)).expectNoErrors();
        assertEquals(List.of("postpone 5", "c 20"), log.handled);

        for (ScheduleLog handler : List.of(new ScheduleLog(), new LocalScheduleLog())) {
            fixture(async, handler).atFixedTime(Instant.EPOCH)
                    .givenSchedules(old).given(fc -> fc.messageScheduler().schedule(
                            fc.messageScheduler().getSchedule("id").orElseThrow().withPayload(new Do("c"))))
                    .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
            assertEquals(List.of("c 10"), handler.handled);
        }

        log.handled.clear();
        fixture(async, log).atFixedTime(Instant.EPOCH)
                .givenSchedules(sameMessageId(new Do("z"), "id", 10), sameMessageId(old(List.of()), "id", 15))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of(), log.handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDispatchInterceptorMayChangeAnOldSchedule(boolean async) {
        ScheduleLog log = new ScheduleLog();
        FluxzeroBuilder builder = DefaultFluxzero.builder().addDispatchInterceptor(new ScheduleChanger());
        (async ? TestFixture.createAsync(builder, log) : TestFixture.create(builder, log))
                .registerCasters(new SplitUpcaster()).atFixedTime(Instant.EPOCH)
                .givenSchedules(sameMessageId(old(List.of("a", "b")), "id", 10))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("a 15", "b 15"), log.handled);
    }

    private static Schedule sameMessageId(Object payload, String scheduleId, int deadline) {
        return new Schedule(payload, Metadata.empty(), "message", Instant.EPOCH, scheduleId,
                            Instant.EPOCH.plusSeconds(deadline));
    }

    @Order(Order.HIGHEST_PRECEDENCE)
    private static class ScheduleChanger implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return message instanceof Schedule schedule
                    ? new Schedule(schedule.getPayload(), schedule.getMetadata(), "changed", schedule.getTimestamp(),
                                   "changed", schedule.getDeadline().plusSeconds(5)) : message;
        }
    }

    @LocalHandler
    private static class LocalScheduleLog extends ScheduleLog {
    }

    private static class ScheduleLog {
        private final List<String> handled = new CopyOnWriteArrayList<>();

        @HandleSchedule
        void handle(Do message, Schedule schedule) {
            handled.add(message.value() + " " + schedule.getDeadline().getEpochSecond());
            if (message.value().equals("postpone")) {
                Fluxzero.get().messageScheduler().schedule(sameMessageId(new Do("c"), "id", 20));
            }
        }

        @HandleCommand
        void handleCommand(Do command) {
            handled.add("command " + command.value());
        }
    }

    /** The results of an old schedule have its ID, so that the next run that one of them returns replaces the others. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resultsOfAnOldScheduleAreHandledWhenItIsDueAndShareItsId(boolean async) {
        List<String> handled = new CopyOnWriteArrayList<>();
        TestFixture fixture = fixture(async, new Object() {
            @HandleSchedule
            Duration handle(Do message, Schedule schedule) {
                handled.add("%s %s %s %s".formatted(message.value(), schedule.getScheduleId(),
                                                    schedule.getDeadline().getEpochSecond(),
                                                    schedule.getMetadata().get("k")));
                return schedule.getScheduleId().equals("id") ? Duration.ofSeconds(10) : null;
            }
        }).atFixedTime(Instant.EPOCH);
        fixture.givenSchedules(
                        new Schedule(old(List.of("a", "b")), "id", Instant.EPOCH.plusSeconds(10)).addMetadata("k", "v"),
                        new Schedule(new Do("z"), "other", Instant.EPOCH.plusSeconds(15)))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
        assertEquals(List.of("a id 10 v", "b id 10 v", "z other 15 null", "b id 20 v"), handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailingResultOfAnOldScheduleDoesNotStopLaterSchedules(boolean async) {
        for (List<String> values : List.of(List.of("a", "fail", "b"), List.of("fail", "a", "b"))) {
            List<String> handled = new CopyOnWriteArrayList<>();
            fixture(async, new Object() {
                @HandleSchedule
                void handle(Do message) {
                    handled.add(message.value());
                    if (message.value().equals("fail")) {
                        throw new MockException();
                    }
                }
            }).atFixedTime(Instant.EPOCH)
                    .givenSchedules(new Schedule(old(values), "id", Instant.EPOCH.plusSeconds(10)),
                                    new Schedule(new Do("later"), "other", Instant.EPOCH.plusSeconds(15)))
                    .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20))
                    .expectError(MockException.class).expectNoResult()
                    .expectThat(fc -> assertEquals(Instant.EPOCH.plusSeconds(20), fc.clock().instant()));
            assertEquals(Stream.concat(values.stream(), Stream.of("later")).toList(), handled);
        }
    }

    /** The parent of a schedule is known when it is stored, although the message is only split when it is due. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOldScheduleIsCancelledWithTheParentOfItsResults(boolean async) {
        for (boolean command : List.of(false, true)) {
            for (boolean delete : List.of(false, true)) {
                List<String> handled = new CopyOnWriteArrayList<>();
                TestFixture fixture = fixture(async, Create.class, Delete.class, new Object() {
                    @HandleSchedule
                    @HandleCommand
                    void handle(Tick tick) {
                        handled.add(tick.value());
                    }
                }).atFixedTime(Instant.EPOCH).givenCommands(new Create("basket"));
                Schedule schedule = new Schedule(message("com.example.OldTick", List.of("a", "b")).getData(), "id",
                                                 Instant.EPOCH.plusSeconds(10));
                fixture = command ? fixture.givenScheduledCommands(schedule) : fixture.givenSchedules(schedule);
                (delete ? fixture.givenCommands(new Delete("basket")) : fixture)
                        .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(20)).expectNoErrors();
                assertEquals(delete ? List.of() : List.of("a", "b"), handled);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resultsOfAnOldScheduledCommandKeepTheirOwnProtectedValues(boolean async) {
        fixture(async, new Object() {
            @HandleCommand
            void handle(Secret command) {
            }
        }).atFixedTime(Instant.EPOCH)
                .givenScheduledCommands(new Schedule(message("com.example.OldSecret", List.of("a", "b")), "id",
                                                     Instant.EPOCH.plusSeconds(10)))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(10))
                .expectOnlyCommands(new Secret("a"), new Secret("b"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resultsOfAnOldScheduledCommandHaveTheMetadataOfTheSchedule(boolean async) {
        List<String> handled = new CopyOnWriteArrayList<>();
        fixture(async, new Object() {
            @HandleCommand
            void handle(Do command, Metadata metadata) {
                handled.add(command.value() + metadata.get("k"));
            }
        }).atFixedTime(Instant.EPOCH)
                .givenScheduledCommands(new Schedule(message("com.example.Old", List.of("a", "b")), "id",
                                                     Instant.EPOCH.plusSeconds(10)).addMetadata("k", "v"))
                .whenTimeAdvancesTo(Instant.EPOCH.plusSeconds(10)).expectNoErrors();
        assertEquals(List.of("av", "bv"), handled);
    }

    private static List<List<String>> results() {
        return List.of(List.of(), List.of("a"), List.of("a", "b"), List.of("a", "b", "c"));
    }

    private static Data<byte[]> old(List<String> values) {
        return message("com.example.Old", values).getData();
    }

    private static SerializedMessage message(String type, List<String> values) {
        return new SerializedMessage(new Data<>(JsonUtils.asBytes(Map.of("id", "basket", "values", values)), type, 0,
                                                Data.JSON_FORMAT), Metadata.empty(), "old" + values, 0L);
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        FluxzeroBuilder builder = DefaultFluxzero.builder().registerUserProvider(new Users());
        return (async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers))
                .registerCasters(new SplitUpcaster());
    }

    /** The ways to give a message to the fixture. */
    private enum Kind {
        COMMAND {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCommands(old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenCommand(old);
            }
        },
        COMMAND_BY_USER {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCommandsByUser(USER, old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenCommandByUser(USER, old);
            }
        },
        CUSTOM {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCustom("topic", old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenCustom("topic", old);
            }
        },
        CUSTOM_BY_USER {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCustomByUser(USER, "topic", old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenCustomByUser(USER, "topic", old);
            }
        },
        QUERY {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCommands(old); // there is no Given method for queries
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenQuery(old);
            }
        },
        QUERY_BY_USER {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenCommandsByUser(USER, old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenQueryByUser(USER, old);
            }
        },
        WEB_REQUEST {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenPost("/do", old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenPost("/do", old);
            }
        },
        WEB_REQUEST_BY_USER {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenPostByUser(USER, "/do", old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenPostByUser(USER, "/do", old);
            }
        },
        METRIC {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenMetrics(old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenMetric(old);
            }
        },
        SCHEDULE {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenSchedules(schedule(fixture, old)).givenTimeAdvancedTo(deadline(fixture));
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenScheduleExpires(schedule(fixture, old));
            }
        },
        EXPIRED_SCHEDULE {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenExpiredSchedules(old);
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenScheduleExpires(old);
            }
        },
        SCHEDULED_COMMAND {
            @Override
            TestFixture given(TestFixture fixture, Object old) {
                return fixture.givenScheduledCommands(schedule(fixture, old)).givenTimeAdvancedTo(deadline(fixture));
            }

            @Override
            Then<?> when(TestFixture fixture, Object old) {
                return fixture.whenScheduleExpires(schedule(fixture, old)); // there is no When method for commands
            }
        };

        abstract TestFixture given(TestFixture fixture, Object old);

        abstract Then<?> when(TestFixture fixture, Object old);

        boolean isRequest() {
            return ordinal() <= WEB_REQUEST_BY_USER.ordinal();
        }

        List<String> handled(List<String> values) {
            return name().endsWith("BY_USER") ? values.stream().map(value -> value + " by reader").toList() : values;
        }

        private static Instant deadline(TestFixture fixture) {
            return fixture.getCurrentTime().plusSeconds(10);
        }

        private static Schedule schedule(TestFixture fixture, Object old) {
            return new Schedule(old, "schedule", deadline(fixture));
        }
    }

    private static class Log {
        private final List<String> handled = new CopyOnWriteArrayList<>();

        @HandleCommand
        @HandleQuery
        @HandleCustom("topic")
        @HandlePost("/do")
        String handle(Do request, User user) {
            handled.add(user.hasRole("reader")
                                ? request.value() + " by reader" : request.value());
            if (request.value().equals("fail")) {
                throw new MockException();
            }
            return request.value();
        }

        @HandleMetrics
        @HandleSchedule
        void handle(Do message) {
            handled.add(message.value());
        }
    }

    private static class Users extends AbstractUserProvider {
        Users() {
            super(MockUser.class);
        }

        @Override
        public User getUserById(Object userId) {
            return new MockUser();
        }

        @Override
        public User getSystemUser() {
            return new MockUser("system");
        }
    }

    private record Do(String value) {
    }

    private record Unhandled(String value) {
    }

    @Model(searchable = false)
    private record Basket(@EntityId String id, List<String> values) {
    }

    private record Create(String id) {
        @Apply
        Basket apply() {
            return new Basket(id, List.of());
        }
    }

    private record Add(String id, String value) {
        @Apply
        Basket apply(Basket basket) {
            return new Basket(id, Stream.concat(basket.values().stream(), Stream.of(value)).toList());
        }
    }

    private record Delete(String id) {
        @Apply
        Basket apply(Basket basket) {
            return null;
        }
    }

    private record Tick(@Parent(Basket.class) String id, String value) {
    }

    private record Secret(@ProtectData String value) {
    }

    private record Visit(String id) {
    }

    private record Generated(String id, String value) {
        private Generated {
            id = id == null ? Fluxzero.generateId() : id;
        }
    }

    private static class SplitUpcaster {
        @Upcast(type = "com.example.OldTick", revision = 0)
        Stream<Data<JsonNode>> splitTick(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("id", input.getValue().get("id"), "value", value),
                    Tick.class.getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.OldGenerated", revision = 0)
        Stream<Data<JsonNode>> splitGenerated(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("value", value), Generated.class.getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.OldVisits", revision = 0)
        Stream<Data<JsonNode>> splitVisits(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("id", value), Visit.class.getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.OldSecret", revision = 0)
        Stream<Data<JsonNode>> splitSecret(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("value", value), Secret.class.getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.Old", revision = 0)
        Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("value", value),
                    (value.asText().equals("unhandled") ? Unhandled.class : Do.class).getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.AddAll", revision = 0)
        Stream<Data<JsonNode>> splitAdd(Data<JsonNode> input) {
            return values(input).map(value -> new Data<>(
                    JsonUtils.newObjectNode("id", input.getValue().get("id"), "value", value),
                    (value.asText().equals("unhandled") ? Unhandled.class : Add.class).getName(), 0,
                    input.getFormat()));
        }

        private static Stream<JsonNode> values(Data<JsonNode> input) {
            return input.getValue().get("values").valueStream();
        }
    }
}
