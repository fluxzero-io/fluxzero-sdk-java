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

package io.fluxzero.sdk.givenwhenthen;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Nullable;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static io.fluxzero.sdk.configuration.FluxzeroBuilder.TYPE_ALIASES_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TestFixtureResourceSequenceTest {

    @Test
    void givenCommandsLoadsCurrentAndRevisionedCommandsFromRootArrayInOrder() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands("sequence-commands.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("current", "upcasted legacy"));
    }

    @Test
    void givenCommandsLoadsNdjsonRecordsInOrder() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands("sequence-commands.ndjson")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("first", "second"));
    }

    @Test
    void givenCommandsLoadsSingleElementRootArray() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands("single-sequence-command.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("only"));
    }

    @Test
    void givenCommandsResolvesExtendsPerArrayElementBeforeTypeResolutionAndUpcasting() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands("extended-sequence-commands.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("current", "upcasted nested legacy"));
    }

    @Test
    void classMetadataInJsonResourceUsesPackageAlias() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).registerPackageAlias("host.example", "io.fluxzero.sdk.givenwhenthen")
                .givenCommands("aliased-current-command.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("aliased current"));
    }

    @Test
    void classMetadataInJsonResourceUsesRegisteredSimpleName() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands("registered-simple-command.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("registered simple"));
    }

    @Test
    void classMetadataInJsonResourceUsesPackageAliasFromProperty() {
        RecordingHandler handler = new RecordingHandler();
        var builder = DefaultFluxzero.builder()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        TYPE_ALIASES_PROPERTY, "host.example.*=io.fluxzero.sdk.givenwhenthen.*")));

        TestFixture.create(builder, handler).registerCasters(new SequenceCommandUpcaster())
                .givenCommands("aliased-sequence-command.json")
                .whenQuery(new HandledCommands())
                .expectResult(List.of("aliased"));
    }

    @Test
    void givenCommandsByUserAddsTheSameUserToEveryArrayCommand() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommandsByUser("user-123", "sequence-commands.json")
                .whenQuery(new HandlingUsers())
                .expectResult(List.of("user-123", "user-123"));
    }

    @Test
    void directCollectionsAndJavaArraysRetainTheirExistingBehavior() {
        RecordingHandler handler = new RecordingHandler();

        fixture(handler).givenCommands(List.of(new SequenceCommand("collection")),
                                       new SequenceCommand[]{new SequenceCommand("array")})
                .whenQuery(new HandledCommands())
                .expectResult(List.of("collection", "array"));
    }

    @Test
    void aCollectionNestedInTwoOthersIsASinglePayload() {
        List<Object> handled = new ArrayList<>();
        SequenceCommand command = new SequenceCommand("nested");
        TestFixture fixture = TestFixture.create(new Object() {
            @HandleCommand
            void handle(Object payload) {
                handled.add(payload);
            }
        });
        Object serialized = fixture.getFluxzero().serializer().serialize(new ArrayList<>(List.of(command)));
        fixture.givenCommands(List.of(List.of(command, List.of(command), serialized))).whenNothingHappens();
        assertEquals(List.of(command, List.of(command), List.of(command)), handled);
    }

    /** Reading it again would generate another ID, and shift every ID that is generated later in the test. */
    @Test
    void aResourceIsReadOnce() {
        String resource = "generated-id.json";
        Instant now = Instant.EPOCH;
        List<Function<TestFixture, Then<?>>> inputs = List.of(
                fixture -> fixture.whenCommand(resource),
                fixture -> fixture.whenQuery(resource),
                fixture -> fixture.whenCustom("topic", resource),
                fixture -> fixture.whenEvent(resource),
                fixture -> fixture.whenMetric(resource),
                fixture -> fixture.whenScheduleExpires(resource),
                fixture -> fixture.givenCommands(resource).whenNothingHappens(),
                fixture -> fixture.givenCommands(new Message(resource)).whenNothingHappens(),
                fixture -> fixture.givenEvents(new Message(resource)).whenNothingHappens(),
                fixture -> fixture.givenSchedules(new Schedule(resource, "id", now)).whenNothingHappens(),
                fixture -> fixture.givenScheduledCommands(new Schedule(resource, "id", now)).whenNothingHappens());
        for (int i = 0; i < inputs.size(); i++) {
            AtomicInteger reads = new AtomicInteger();
            GeneratedId.reads.set(reads);
            try {
                inputs.get(i).apply(TestFixture.create(new Object() {
                    @HandleCommand
                    @HandleQuery
                    @HandleCustom("topic")
                    String handle(GeneratedId message) {
                        return message.id();
                    }
                }).atFixedTime(now)).expectNoErrors();
            } finally {
                GeneratedId.reads.remove();
            }
            assertEquals(1, reads.get(), "Reads of input " + i);
        }
    }

    private static TestFixture fixture(RecordingHandler handler) {
        NamedUser user = new NamedUser("user-123");
        return TestFixture.create(DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user)), handler)
                .registerCasters(new SequenceCommandUpcaster());
    }

    public static class SequenceCommandUpcaster {
        @Upcast(type = "io.fluxzero.sdk.givenwhenthen.TestFixtureResourceSequenceTest$SequenceCommand", revision = 0)
        ObjectNode upcast(ObjectNode input) {
            return input.put("value", "upcasted " + input.remove("legacyValue").textValue());
        }
    }

    record GeneratedId(String id) {
        private static final ThreadLocal<AtomicInteger> reads = new ThreadLocal<>();

        GeneratedId {
            if (id == null) {
                reads.get().incrementAndGet();
                id = Fluxzero.currentIdentityProvider().nextFunctionalId();
            }
        }
    }

    private static class RecordingHandler {
        private final List<String> commands = new ArrayList<>();
        private final List<String> users = new ArrayList<>();

        @HandleCommand
        void handle(SequenceCommand command, @Nullable User user) {
            commands.add(command.value());
            users.add(user == null ? "anonymous" : user.getName());
        }

        @HandleQuery
        List<String> handle(HandledCommands query) {
            return List.copyOf(commands);
        }

        @HandleQuery
        List<String> handle(HandlingUsers query) {
            return List.copyOf(users);
        }
    }

    @Revision(1)
    public record SequenceCommand(String value) {
    }

    private record HandledCommands() {
    }

    private record HandlingUsers() {
    }

    private record NamedUser(String name) implements User {
        @Override
        public String id() {
            return name;
        }

        @Override
        public boolean hasRole(String role) {
            return false;
        }

        @Override
        public String getName() {
            return name;
        }
    }
}
