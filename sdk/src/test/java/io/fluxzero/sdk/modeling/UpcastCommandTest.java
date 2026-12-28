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

package io.fluxzero.sdk.modeling;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Nullable;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.scheduling.ScheduledCommand;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.COMMAND;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Commands that were stored before their upcaster was written, read from the log by a consumer. */
class UpcastCommandTest {
    private static final String CONSUMER = "upcast-commands";

    @ParameterizedTest
    @EnumSource
    void everyResultOfAnOldCommandIsApplied(Route route) {
        for (List<String> values : List.<List<String>>of(
                List.of(), List.of("a"), List.of("a", "b"), List.of("a", "b", "c"))) {
            fixture(route)
                    .givenCommands(new Create("basket"))
                    .whenExecuting(fc -> append(fc, old(values)))
                    .expectNoErrors()
                    .expectThat(fc -> assertEquals(values, addedValues()));
        }
    }

    /** A handler that applies the payload only makes a new update of it, which has an ID of its own. */
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "PAYLOAD")
    void aRepeatedOldCommandIsAppliedOnce(Route route) {
        fixture(route)
                .givenCommands(new Create("basket"))
                .given(fc -> append(fc, old(List.of("a", "b", "c"))))
                // the consumer reads the log again, and the sender repeats the command
                .given(fc -> fc.client().getTrackingClient(COMMAND).resetPosition(CONSUMER, -1L).join())
                .given(fc -> append(fc, old(List.of("a", "b", "c"))))
                .whenCommand(new Add("basket", "later"))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(List.of("a", "b", "c", "later"), addedValues()));
    }

    @ParameterizedTest
    @EnumSource
    void everyResultOfAnOldScheduledCommandIsApplied(Route route) {
        fixture(route)
                .givenCommands(new Create("basket"))
                .given(fc -> fc.messageScheduler().schedule(
                        new ScheduledCommand(old(List.of("a", "b", "c"))), Duration.ofMinutes(1)))
                .whenTimeElapses(Duration.ofMinutes(1))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(List.of("a", "b", "c"), addedValues()));
    }

    /** The Models are read from a snapshot, a document or their events. */
    @ParameterizedTest
    @EnumSource(value = ConsumerHandlingMode.class, names = {"SYNC", "ASYNC"})
    void everyResultChangesItsOwnModelOnce(ConsumerHandlingMode mode) {
        SerializedMessage old = old("com.example.AddParts", Map.of("targets", List.of(
                "Snapshot:x", "Document:x", "Plain:x", "Snapshot:x", "Document:y", "Document:x", "Snapshot:y",
                "Plain:x")));
        TestFixture.createAsync(
                        DefaultFluxzero.builder().addConsumerConfiguration(
                                ConsumerConfiguration.builder().name(CONSUMER).handlingMode(mode).build(), COMMAND),
                        AddSnapshot.class, AddDocument.class, AddPlain.class)
                .registerCasters(new AddPartsUpcaster())
                .given(fc -> append(fc, old))
                .given(fc -> fc.client().getTrackingClient(COMMAND).resetPosition(CONSUMER, -1L).join())
                .given(fc -> append(fc, old))
                .whenCommand(new AddPlain("later", 0))
                .expectNoErrors()
                .expectThat(fc -> {
                    for (boolean cold : List.of(false, true)) {
                        if (cold) {
                            fc.cache().clear();
                        }
                        assertEquals(List.of(0, 3), Fluxzero.loadModel("Snapshot:x", Snapshot.class).get().parts());
                        assertEquals(List.of(1, 5), Fluxzero.loadModel("Document:x", Document.class).get().parts());
                        assertEquals(List.of(2, 7), Fluxzero.loadModel("Plain:x", Plain.class).get().parts());
                        assertEquals(List.of(6), Fluxzero.loadModel("Snapshot:y", Snapshot.class).get().parts());
                        assertEquals(List.of(4), Fluxzero.loadModel("Document:y", Document.class).get().parts());
                    }
                });
    }

    /** The application that sends a scheduled command may know fewer upcasters than the one that handles it. */
    @Test
    void aSentResultMayBeSplitAgain() {
        fixture(Route.AUTOMATIC)
                .givenCommands(new Create("basket"))
                .given(fc -> append(fc, sentResult(0, List.of("a", "b"))))
                .given(fc -> append(fc, sentResult(1, List.of("c", "d"))))
                .whenCommand(new Add("basket", "later"))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(List.of("a", "b", "c", "d", "later"), addedValues()));
    }

    private static SerializedMessage sentResult(int part, List<String> values) {
        return old(values).withMetadata(Metadata.of(DeserializingMessage.SPLIT_PART_METADATA_KEY, part));
    }

    private static List<String> addedValues() {
        return Fluxzero.loadModel("basket", Basket.class).get().values();
    }

    private static void append(Fluxzero fluxzero, SerializedMessage command) {
        fluxzero.client().getGatewayClient(COMMAND).append(Guarantee.STORED, command).join();
    }

    private static SerializedMessage old(List<String> values) {
        return old("com.example.AddAll", Map.of("id", "basket", "values", values));
    }

    private static SerializedMessage old(String type, Map<String, ?> payload) {
        return new SerializedMessage(new Data<>(JsonUtils.asBytes(payload), type, 0, Data.JSON_FORMAT),
                                     Metadata.empty(), "old", 0L);
    }

    private static TestFixture fixture(Route route) {
        return TestFixture.createAsync(
                        DefaultFluxzero.builder().addConsumerConfiguration(
                                ConsumerConfiguration.builder().name(CONSUMER).handlingMode(route.mode).build(), COMMAND),
                        route.handlers)
                .registerCasters(new AddAllUpcaster());
    }

    private enum Route {
        AUTOMATIC(ConsumerHandlingMode.SYNC, Create.class, Add.class),
        AUTOMATIC_ASYNC(ConsumerHandlingMode.ASYNC, Create.class, Add.class),
        PAYLOAD(ConsumerHandlingMode.SYNC, Create.class, new PayloadHandler()),
        MESSAGE(ConsumerHandlingMode.SYNC, Create.class, new MessageHandler()),
        MESSAGE_ASYNC(ConsumerHandlingMode.ASYNC, Create.class, new MessageHandler()),
        STORED_EVENT(ConsumerHandlingMode.SYNC, Create.class, new StoredEventHandler());

        private final ConsumerHandlingMode mode;
        private final Object[] handlers;

        Route(ConsumerHandlingMode mode, Object... handlers) {
            this.mode = mode;
            this.handlers = handlers;
        }
    }

    private static class PayloadHandler {
        @HandleCommand
        void handle(Add command) {
            Fluxzero.assertAndApply(command);
        }
    }

    private static class MessageHandler {
        @HandleCommand
        void handle(Add command, Message message) {
            Fluxzero.assertAndApply(message);
        }
    }

    private static class StoredEventHandler {
        @HandleCommand
        void handle(Add command, Message message) {
            Fluxzero.loadAggregate("basket", Basket.class).apply(message);
        }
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

    @Model(snapshotPeriod = 1)
    private record Snapshot(@EntityId String id, List<Integer> parts) {
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    private record Document(@EntityId String id, List<Integer> parts) {
    }

    @Model
    private record Plain(@EntityId String id, List<Integer> parts) {
    }

    private record AddSnapshot(String id, int part) {
        @Apply
        Snapshot apply(@Nullable Snapshot model) {
            return new Snapshot(id, append(model == null ? List.of() : model.parts(), part));
        }
    }

    private record AddDocument(String id, int part) {
        @Apply
        Document apply(@Nullable Document model) {
            return new Document(id, append(model == null ? List.of() : model.parts(), part));
        }
    }

    private record AddPlain(String id, int part) {
        @Apply
        Plain apply(@Nullable Plain model) {
            return new Plain(id, append(model == null ? List.of() : model.parts(), part));
        }
    }

    private static List<Integer> append(List<Integer> parts, int part) {
        return Stream.concat(parts.stream(), Stream.of(part)).toList();
    }

    private static class AddPartsUpcaster {
        @Upcast(type = "com.example.AddParts", revision = 0)
        Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            List<String> targets = input.getValue().get("targets").valueStream().map(JsonNode::asText).toList();
            return IntStream.range(0, targets.size()).mapToObj(i -> new Data<>(
                    JsonUtils.newObjectNode("id", targets.get(i), "part", i),
                    UpcastCommandTest.class.getName() + "$Add" + targets.get(i).split(":")[0], 0,
                    input.getFormat()));
        }
    }

    private static class AddAllUpcaster {
        @Upcast(type = "com.example.AddAll", revision = 0)
        Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            return input.getValue().get("values").valueStream().map(value -> new Data<>(
                    JsonUtils.newObjectNode("id", input.getValue().get("id"), "value", value),
                    Add.class.getName(), 0, input.getFormat()));
        }
    }
}
