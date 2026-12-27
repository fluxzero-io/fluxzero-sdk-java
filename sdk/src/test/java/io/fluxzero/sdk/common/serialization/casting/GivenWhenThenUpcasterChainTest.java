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

package io.fluxzero.sdk.common.serialization.casting;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.fluxzero.common.api.Data.JSON_FORMAT;
import static io.fluxzero.common.serialization.JsonUtils.asBytes;
import static io.fluxzero.common.serialization.JsonUtils.fromFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class GivenWhenThenUpcasterChainTest {
    private static final String aggregateId = "test";
    private static final List<Object> splitResults = List.of(new CreateModel("created"), new UpdateModel("one", "two"));

    private final TestFixture testFixture = TestFixture.create(new Handler()).registerCasters(new JsonNodeUpcaster());

    @Test
    void testUpcastingWithDataInput() {
        testFixture.givenAppliedEvents(aggregateId, TestModel.class, "create-model-revision-0.json")
                .whenQuery(new GetModel()).expectResult(new TestModel(List.of(new CreateModel("patchedContent"))));
    }

    @Test
    void givenAppliedEventsFlattensSplitUpcastResults() {
        testFixture.givenAppliedEvents(aggregateId, TestModel.class, splitModelMessage())
                .whenQuery(new GetModel())
                .expectResult(new TestModel(List.of(new CreateModel("created"), new UpdateModel("one", "two"))));
    }

    @Test
    void givenEventsFlattensSplitUpcastResults() {
        testFixture.givenEvents(splitModelMessage())
                .whenQuery(new GetHandledEvents())
                .expectResult(List.of(new CreateModel("created"), new UpdateModel("one", "two")));
    }

    @ParameterizedTest
    @CsvSource({"false,MESSAGE", "true,MESSAGE", "false,DATA", "true,DATA",
                "false,FILE", "true,FILE", "false,WRAPPED_FILE", "true,WRAPPED_FILE"})
    void everyResultOfASplitIsUsed(boolean async, LegacyEvent form) {
        TestModel model = new TestModel(splitResults);
        Handler handler = new Handler();
        fixture(async, handler).givenEvents(form.split(), form.dropped()).whenNothingHappens().expectNoErrors();
        assertEquals(splitResults, handler.handledEvents);

        handler = new Handler();
        fixture(async, handler).whenEvent(form.split()).expectNoEvents().expectNoErrors();
        assertEquals(splitResults, handler.handledEvents);

        fixture(async, new Handler()).givenAppliedEvents(aggregateId, TestModel.class, form.split(), form.dropped())
                .whenQuery(new GetModel()).expectResult(model);
        fixture(async, new Handler()).whenEventsAreApplied(aggregateId, TestModel.class, form.split())
                .expectOnlyEvents(splitResults.toArray()).expectNoErrors()
                .andThen().whenQuery(new GetModel()).expectResult(model);
    }

    @ParameterizedTest
    @EnumSource(LegacyEvent.class)
    void eventWithoutResultsIsAnErrorInTheWhenPhase(LegacyEvent form) {
        assertThrows(DeserializationException.class, () -> testFixture.whenEvent(form.dropped()));
        testFixture.whenEventsAreApplied(aggregateId, TestModel.class, form.dropped())
                .expectExceptionalResult(DeserializationException.class);
    }

    @ParameterizedTest
    @EnumSource(value = LegacyEvent.class, names = "WRAPPED_FILE", mode = EnumSource.Mode.EXCLUDE)
    void whenUpcastingReturnsEveryResultOfASplit(LegacyEvent form) {
        testFixture.whenUpcasting(form.split()).expectResult(splitResults).expectResult("split-model-current.json")
                .andThen().whenUpcasting(form.dropped()).expectExceptionalResult(DeserializationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"given", "when", "givenApplied", "whenApplied"})
    void asynchronousFixtureAwaitsEveryResultOfASplit(String phase) {
        for (int i = 0; i < 10; i++) {
            Handler handler = new Handler();
            TestFixture fixture = fixture(true, handler);
            Object old = splitModelMessage();
            // The same old event is used twice, so four messages share an ID.
            switch (phase) {
                case "given" -> fixture.givenEvents(List.of(old, old)).whenNothingHappens().expectNoErrors();
                case "when" -> fixture.whenEvent(old).andThen().whenEvent(old).expectNoErrors();
                case "givenApplied" -> fixture.givenAppliedEvents(aggregateId, TestModel.class, old, old)
                        .whenNothingHappens().expectNoErrors();
                default -> fixture.whenEventsAreApplied(aggregateId, TestModel.class, old, old).expectNoErrors();
            }
            assertEquals(Stream.concat(splitResults.stream(), splitResults.stream()).toList(), handler.handledEvents);
        }
    }

    @Test
    @Timeout(30)
    void asynchronousFixtureDoesNotWaitForALocalResultOfASplit() {
        Handler handler = new Handler();
        TestFixture.createAsync(handler, new Object() {
                    @LocalHandler
                    @HandleEvent
                    void handle(CreateModel event) {
                    }
                })
                .registerCasters(new JsonNodeUpcaster()).consumerTimeout(Duration.ofMinutes(1))
                .givenEvents(splitModelMessage()).whenEvent(splitModelMessage()).expectNoErrors();
        assertEquals(List.of(splitResults.getLast(), splitResults.getLast()), handler.handledEvents);
    }

    @Test
    void localResultOfASplitDoesNotEndTheWaitForAnotherResult() {
        for (int i = 0; i < 10; i++) {
            FilteredHandler handler = new FilteredHandler(new CopyOnWriteArrayList<>());
            TestFixture.createAsync(handler, new Object() {
                        @LocalHandler
                        @HandleEvent
                        void handle(UpdateModel event) {
                        }
                    })
                    .registerCasters(new JsonNodeUpcaster()).givenEvents(splitModelMessage())
                    .whenNothingHappens().expectNoErrors();
            assertEquals(List.of(splitResults.getFirst()), handler.handledEvents());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asynchronousFixtureAwaitsASelfTrackingResultOfASplit(boolean applied) {
        for (int i = 0; i < 10; i++) {
            SelfTracking.handled.set(0);
            SerializedMessage old = new SerializedMessage(
                    new Data<>(asBytes(Map.of()), "com.example.LegacySelfTracking", 0, JSON_FORMAT),
                    Metadata.empty(), "legacy", 0L);
            TestFixture fixture = TestFixture.createAsync().registerCasters(new JsonNodeUpcaster());
            (applied ? fixture.givenAppliedEvents(aggregateId, TestModel.class, old) : fixture.givenEvents(old))
                    .whenNothingHappens().expectNoErrors();
            assertEquals(1, SelfTracking.handled.get());
        }
    }

    @Test
    void upcastCommand() {
        testFixture.whenCommand("create-model-revision-0.json")
                .expectEvents(new CreateModel("patchedContent"));
    }

    @Test
    void whenUpcast() {
        testFixture.whenUpcasting("create-model-revision-0.json")
                .expectResult(new CreateModel("patchedContent"));
    }

    @Test
    void revisionPropertyRemainsPartOfPayload() {
        testFixture.whenUpcasting("revisioned-payload-revision-0.json")
                .expectResult(new RevisionedPayload(42, "patchedContent"));
    }

    @Test
    void plainRevisionPropertyDoesNotTriggerUpcasting() {
        testFixture.whenUpcasting("revisioned-payload-current.json")
                .expectResult(new RevisionedPayload(42, "someContent"));
    }

    @Test
    void revisionMetadataCanBeInherited() {
        testFixture.whenUpcasting("extended-revisioned-payload.json")
                .expectResult(new RevisionedPayload(43, "patchedContent"));
    }

    @Test
    void droppedCommandDoesNotInvokeHandler() {
        testFixture.whenCommand("dropped-create-model-revision-0.json").expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void storedEventMayLackAMessageId(boolean async) {
        SerializedMessage stored = new SerializedMessage(
                new Data<>(asBytes(Map.of("content", "stored")), CreateModel.class.getName(), 1, JSON_FORMAT),
                Metadata.empty(), null, 0L).withSegment(0);
        Handler handler = new Handler();
        fixture(async, handler, new BoundedHandler())
                .given(fc -> fc.client().getEventStoreClient().storeEvents(aggregateId, List.of(stored), false).get())
                .whenEvent(new UpdateModel("one", "two")).expectNoErrors()
                .andThen().whenQuery(new GetModel())
                .expectResult(new TestModel(List.of(new CreateModel("stored"))));
        assertEquals(new UpdateModel("one", "two"), handler.handledEvents.getLast());
    }

    @Test
    void asynchronousFixtureCountsAResultOnceIfAConsumerIgnoresSegments() {
        for (int i = 0; i < 10; i++) {
            SegmentIgnoringHandler handler = new SegmentIgnoringHandler(new CopyOnWriteArrayList<>());
            TestFixture.createAsync(handler).registerCasters(new JsonNodeUpcaster())
                    .whenEvent(splitModelMessage()).expectNoErrors();
            assertEquals(Set.copyOf(splitResults), Set.copyOf(handler.handledEvents()));
        }
    }

    @Test
    void resultsOfASplitWithoutMessageIdAreInputOfWhenEvent() {
        SerializedMessage old = splitModelMessage();
        old.setMessageId(null);
        testFixture.whenEvent(old).expectNoEvents().expectNoErrors();
    }

    @Test
    void testApplyingUnknownTypeThrows() {
        testFixture
                .given(fc -> fc.client().getEventStoreClient().storeEvents(
                        "test", List.of((SerializedMessage) fromFile("create-model-unknown-type.json")), true))
                .whenApplying(fc -> Fluxzero.loadAggregate("test", TestModel.class))
                .expectExceptionalResult(EventSourcingException.class);
    }

    @Test
    void testApplyingUnknownTypeIgnoredIfConfigured() {
        testFixture
                .given(fc -> fc.client().getEventStoreClient().storeEvents(
                        "test", List.of((SerializedMessage) fromFile("create-model-unknown-type.json")), true))
                .whenApplying(fc -> Fluxzero.loadAggregate("test", TestModelIgnoringUnknownEvent.class))
                .<Entity<TestModelIgnoringUnknownEvent>>expectResult(
                        e -> e != null && e.type().equals(TestModelIgnoringUnknownEvent.class)
                             && e.isEmpty() && e.sequenceNumber() == 0L);
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return (async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers))
                .registerCasters(new JsonNodeUpcaster());
    }

    /** The ways to pass an event that was stored before the upcasters below were written. */
    private enum LegacyEvent {
        MESSAGE, DATA, FILE, WRAPPED_FILE;

        Object split() {
            return form(splitModelMessage(), "split-model-revision-0.json");
        }

        Object dropped() {
            return form(new SerializedMessage(
                    new Data<>(asBytes(Map.of("content", "dropped")), "com.example.LegacyDropped", 0, JSON_FORMAT),
                    Metadata.empty(), "dropped-model-message", 0L), "dropped-model-revision-0.json");
        }

        private Object form(SerializedMessage message, String file) {
            return switch (this) {
                case MESSAGE -> message;
                case DATA -> message.getData();
                case FILE -> file;
                case WRAPPED_FILE -> new Message(file);
            };
        }
    }

    private static SerializedMessage splitModelMessage() {
        Data<byte[]> data = new Data<>(asBytes(Map.of("content", "created", "one", "one", "two", "two")),
                                      LegacyModelCreated.class.getName(), 0, JSON_FORMAT);
        return new SerializedMessage(data, Metadata.empty(), "split-model-message", 0L);
    }

    public static class JsonNodeUpcaster {
        @Upcast(type = "io.fluxzero.sdk.common.serialization.casting.GivenWhenThenUpcasterChainTest$CreateModel",
                revision = 0)
        public ObjectNode upcast(ObjectNode input) {
            return input.put("content", "patchedContent");
        }

        @Upcast(type = "io.fluxzero.sdk.common.serialization.casting.GivenWhenThenUpcasterChainTest$RevisionedPayload",
                revision = 0)
        public ObjectNode upcastRevisionedPayload(ObjectNode input) {
            return input.put("content", "patchedContent");
        }

        @Upcast(type = "io.fluxzero.sdk.common.serialization.casting.GivenWhenThenUpcasterChainTest$DroppedCreateModel",
                revision = 0)
        public ObjectNode drop(ObjectNode input) {
            return null;
        }

        @Upcast(type = "com.example.LegacySelfTracking", revision = 0)
        public Stream<Data<JsonNode>> splitToSelfTracking(Data<JsonNode> input) {
            return Stream.of(new Data<>(input.getValue(), CreateModel.class.getName(), 1, input.getFormat()),
                             new Data<>(input.getValue(), SelfTracking.class.getName(), 0, input.getFormat()));
        }

        @Upcast(type = "com.example.LegacyDropped", revision = 0)
        public void dropLegacy(ObjectNode input) {
        }

        @Upcast(type = "io.fluxzero.sdk.common.serialization.casting.GivenWhenThenUpcasterChainTest$LegacyModelCreated",
                revision = 0)
        public Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            ObjectNode createModel = input.getValue().deepCopy();
            createModel.remove(List.of("one", "two"));
            ObjectNode updateModel = input.getValue().deepCopy();
            updateModel.remove("content");
            return Stream.of(new Data<>(createModel, CreateModel.class.getName(), 1, input.getFormat()),
                             new Data<>(updateModel, UpdateModel.class.getName(), 3, input.getFormat()));
        }
    }

    private record LegacyModelCreated(String content, String one, String two) {
    }

    @Value
    public static class DroppedCreateModel {
        String content;
    }

    @Value
    @Revision(1)
    public static class CreateModel {
        String content;
    }

    @Value
    @Revision(1)
    public static class RevisionedPayload {
        int revision;
        String content;
    }

    @Value
    @Revision(3)
    public static class UpdateModel {
        String one, two;
    }

    @Value
    public static class GetModel {
    }

    @Value
    public static class GetHandledEvents {
    }

    @TrackSelf
    record SelfTracking() {
        static final AtomicInteger handled = new AtomicInteger();

        @HandleEvent
        void handle() {
            handled.incrementAndGet();
        }
    }

    @Consumer(name = "filtered", typeFilter = ".*CreateModel")
    record FilteredHandler(List<Object> handledEvents) {
        @HandleEvent
        void handle(CreateModel event) {
            handledEvents.add(event);
        }
    }

    @Consumer(name = "bounded", minIndex = Long.MAX_VALUE - 1, typeFilter = ".*CreateModel")
    static class BoundedHandler {
        @HandleEvent
        void handle(CreateModel event) {
        }
    }

    @Consumer(name = "ignoresSegments", ignoreSegment = true, threads = 2)
    record SegmentIgnoringHandler(List<Object> handledEvents) {
        @HandleEvent
        void handle(Object event) {
            handledEvents.add(event);
        }
    }

    private static class Handler {
        private final List<Object> handledEvents = new CopyOnWriteArrayList<>();

        @HandleCommand
        void handle(@NonNull Object command, Metadata metadata) {
            Fluxzero.loadAggregate(aggregateId, TestModel.class).assertLegal(command).apply(command, metadata);
        }

        @HandleEvent
        void handleEvent(Object event) {
            handledEvents.add(event);
        }

        @HandleQuery
        TestModel handle(GetModel query) {
            return Fluxzero.loadAggregate(aggregateId, TestModel.class).get();
        }

        @HandleQuery
        List<Object> handle(GetHandledEvents query) {
            return List.copyOf(handledEvents);
        }

    }

    @Aggregate
    @Value
    @Builder(toBuilder = true)
    public static class TestModel {
        @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        @Singular
        List<Object> events;

        @Apply
        public static TestModel handle(CreateModel event) {
            return new TestModel(List.of(event));
        }

        @Apply
        public TestModel handle(UpdateModel event) {
            return toBuilder().event(event).build();
        }
    }

    @Aggregate(ignoreUnknownEvents = true)
    public static class TestModelIgnoringUnknownEvent {
    }
}
