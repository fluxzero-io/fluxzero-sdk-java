/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ModelPublicationContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishOnlyDocumentLifecycleDoesNotRequireStoredEvents(boolean async) {
        fixture(async, PublishedDocument.class)
                .whenCommand(new Create("document"))
                .expectEvents(new Create("document")).expectSuccessfulResult().expectNoErrors()
                .andThen().whenCommand(new Update("document"))
                .expectEvents(new Update("document")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("document"));
                    assertEquals(new PublishedDocument("document", 2),
                                 Fluxzero.loadModel("document", PublishedDocument.class).get());
                    assertEquals(0, fc.eventStore().getEvents("document").count());
                })
                .andThen().whenCommand(new Delete("document"))
                .expectEvents(new Delete("document")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("document"));
                    assertNull(Fluxzero.loadModel("document", PublishedDocument.class).get());
                    assertTrue(Fluxzero.search(PublishedDocument.class).fetchAll().isEmpty());
                    assertEquals(0, fc.eventStore().getEvents("document").count());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eventSourcedNeverRejectsCreationUpdateAndDeletionWithoutLosingState(boolean async) {
        Class<? extends Throwable> failure = async ? TechnicalException.class : IllegalStateException.class;
        fixture(async, Sourced.class)
                .whenCommand(new SilentCreate("source"))
                .expectExceptionalResult(failure).expectNoEvents()
                .expectThat(fc -> assertNull(Fluxzero.loadModel("source", Sourced.class).get()))
                .andThen().givenCommands(new Create("source"))
                .whenCommand(new SilentUpdate("source"))
                .expectExceptionalResult(failure).expectNoEvents()
                .andThen().whenCommand(new SilentDelete("source"))
                .expectExceptionalResult(failure).expectNoEvents()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("source"));
                    assertEquals(new Sourced("source", 1), Fluxzero.loadModel("source", Sourced.class).get());
                    assertEquals(1, fc.eventStore().getEvents("source").count());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishOnlyNoOpCanNotifyWithoutChangingReplayState(boolean async) {
        fixture(async, Sourced.class).givenCommands(new Create("source"))
                .whenCommand(new Notify("source"))
                .expectEvents(new Notify("source")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("source"));
                    assertEquals(new Sourced("source", 1), Fluxzero.loadModel("source", Sourced.class).get());
                    assertEquals(1, fc.eventStore().getEvents("source").count());
                });
    }

    @ParameterizedTest
    @ValueSource(classes = {Announced.class, AnnouncedWithoutPredecessors.class, AnnouncedDocument.class})
    void anEventWithoutAChangeIsNotARevision(Class<?> type) {
        TestFixture.create(type).givenCommands(new PutBox("box", 1), new Announce("m"))
                .whenExecuting(fc -> assertHistory(fc, type))
                .expectNoErrors()
                .andThen().givenCommands(new Create("m"), new Update("m"), new Announce("m"), new Announce("m"))
                .whenExecuting(fc -> assertHistory(fc, type, 2, 1))
                .expectNoErrors()
                .andThen().givenCommands(new Delete("m"), new Announce("m"))
                .whenExecuting(fc -> assertHistory(fc, type, null, 2, 1))
                .expectNoErrors()
                .andThen().givenCommands(new Create("m"))
                .whenExecuting(fc -> assertHistory(fc, type, 1, null, 2, 1))
                .expectNoErrors();
    }

    /** An event reaches the Graph handlers of the Model that it refers to, also if that Model does not exist. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEventWithoutAChangeReachesTheHandlersOfItsModel(boolean async) {
        List<Integer> handled = new CopyOnWriteArrayList<>();
        Object handler = new Object() {
            @HandleEvent void on(Graph<Announced> graph) { handled.add(graph.isPresent() ? graph.get().value() : null); }
        };
        (async ? TestFixture.createAsync(Announced.class, handler) : TestFixture.create(Announced.class, handler))
                .givenCommands(new PutBox("box", 1), new Announce("m"), new Create("m"), new Announce("m"))
                .whenCommand(new Delete("m")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(Arrays.asList(null, 1, 1, null), handled));
    }

    @ParameterizedTest
    @MethodSource("updatesThatOnlyTellAChild")
    void anEarlierParentShowsItsChildrenAsTheyWere(Class<?> type, Object tell) {
        TestFixture.create(type)
                .givenCommands(new PutBox("box", 1), new Create("m"), tell)
                .whenExecuting(fc -> assertEquals(List.of(1), childValuesBefore(type))).expectNoErrors()
                .andThen().givenCommands(new Update("m"), tell)
                .whenExecuting(fc -> assertEquals(List.of(2), childValuesBefore(type))).expectNoErrors()
                .andThen().givenCommands(new UpdateBox("box", "m"))
                .whenExecuting(fc -> assertEquals(List.of(2), childValuesBefore(type))).expectNoErrors();
    }

    private static Stream<Arguments> updatesThatOnlyTellAChild() {
        return Stream.of(Arguments.of(Announced.class, new TellAnnounced("box", "m")),
                         Arguments.of(AnnouncedWithoutPredecessors.class, new TellWithoutPredecessors("box", "m")),
                         Arguments.of(AnnouncedDocument.class, new TellDocument("box", "m")));
    }

    private static List<Integer> childValuesBefore(Class<?> type) {
        return Fluxzero.loadGraph("box", Box.class).previous().children(type).stream()
                .map(child -> ((Valued) child.get()).value()).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDocumentWithoutStoredEventsCanBeUsedAfterAnEventWithoutAChange(boolean async) {
        fixture(async, Setting.class).givenCommands(new PutSetting("s", 1), new PutSetting("s", 1))
                .given(fc -> ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("s")))
                .whenExecuting(fc -> assertEquals(1, Fluxzero.loadGraph("s", Setting.class).get().value()))
                .expectNoErrors()
                .andThen().whenCommand(new PutSetting("s", 2)).expectSuccessfulResult()
                .expectThat(fc -> assertEquals(2, Fluxzero.loadGraph("s", Setting.class).get().value()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDocumentThatWasDeletedWithItsParentCanReturnAfterAnEventWithoutAChange(boolean async) {
        fixture(async, AnnouncedDocument.class)
                .givenCommands(new PutBox("box", 1), new Create("m"), new DeleteBox("box"), new Announce("m"), new PutBox("box", 1))
                .whenCommand(new Create("m")).expectSuccessfulResult()
                .expectThat(fc -> assertEquals(1, Fluxzero.loadGraph("m", AnnouncedDocument.class).get().value()))
                // Its history is incomplete, which does not matter to another document that finds it by its alias.
                .andThen().whenCommand(new Copies("copy", "alias-m")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(11, Fluxzero.loadGraph("copy", AnnouncedDocument.class).get().value()));
    }

    record Copies(String id, String source) { @InterceptApply List<Copy> split() { return List.of(new Copy(id, source)); } }
    record Copy(String id, String source) {
        @Apply AnnouncedDocument apply(@Nullable @Association("id") AnnouncedDocument current,
                                       @Association("source") AnnouncedDocument other) {
            return new AnnouncedDocument(id, other.boxId(), other.value() + 10);
        }
    }

    private static void assertHistory(Fluxzero fluxzero, Class<?> type, Integer... expected) {
        for (boolean cached : new boolean[]{true, false}) {
            if (!cached) { ((DefaultModelRepository) fluxzero.modelRepository()).invalidateModels(List.of("m")); }
            List<Integer> values = new ArrayList<>();
            for (Graph<?> graph = Fluxzero.loadGraph("m", type); graph != null; graph = graph.previous()) {
                values.add(graph.isPresent() ? ((Valued) graph.get()).value() : null);
            }
            assertEquals(expected.length == 0 ? Collections.singletonList(null) : Arrays.asList(expected), values);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void automaticCommandPublishesAnIndependentEventIdentity(boolean async) {
        Message command = new Message(new Create("identity"), Metadata.of("business", "value"),
                                      "command-identity", Instant.parse("2026-01-01T12:00:00Z"));
        Instant eventTime = Instant.parse("2026-11-07T13:00:00Z");
        fixture(async, Sourced.class).atFixedTime(eventTime).whenCommand(command)
                .expectOnlyEvents((Predicate<Message>) event -> event.getPayload().equals(command.getPayload())
                        && !event.getMessageId().equals(command.getMessageId())
                        && event.getTimestamp().equals(eventTime))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    var event = fc.eventStore().getEvents("identity").findFirst().orElseThrow();
                    assertNotEquals(command.getMessageId(), event.getMessageId());
                    assertEquals(eventTime, event.getTimestamp());
                    assertEquals(command.getTimestamp(), Instant.parse("2026-01-01T12:00:00Z"));
                    assertEquals("value", event.getMetadata().get("business"));
                    assertEquals(command.getMessageId(), event.getMetadata().get(ModelEventMetadata.COMMIT_ID));
                    String eventId = event.getMessageId();
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("identity"));
                    assertEquals(new Sourced("identity", 1), Fluxzero.loadModel("identity", Sourced.class).get());
                    assertEquals(eventId, fc.eventStore().getEvents("identity").findFirst().orElseThrow().getMessageId());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appliedTimeMatchesEventTimeDuringReconstruction(boolean async) {
        Instant now = Instant.parse("2026-11-07T13:00:00Z");
        Message command = new Message(new Create("timed"), Metadata.empty(), "old-command", Instant.EPOCH);
        fixture(async, Timed.class).atFixedTime(now).whenCommand(command)
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    Timed expected = new Timed("timed", now, now, now);
                    assertEquals(expected, Fluxzero.loadModel("timed", Timed.class).get());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("timed"));
                    assertEquals(expected, Fluxzero.loadModel("timed", Timed.class).get());
                    assertEquals(Instant.EPOCH, command.getTimestamp());
                });
    }

    @Model(searchable = false)
    record Timed(@EntityId String id, Instant timestamp, Instant clockTime, Instant messageTime) {
        @InterceptApply
        static DeserializingMessage intercept(Create event) {
            return new DeserializingMessage(
                    new Message(event, Metadata.empty(), "replacement", Instant.EPOCH),
                    MessageType.COMMAND, null);
        }

        @Apply static Timed create(Create event, Instant timestamp, Clock clock, Message message) {
            return new Timed(event.id(), timestamp, clock.instant(), message.getTimestamp());
        }
    }

    private TestFixture fixture(boolean async, Class<?> type) {
        return async ? TestFixture.createAsync(type) : TestFixture.create(type);
    }

    record Create(String id) {}
    record Update(String id) {}
    record Delete(String id) {}
    record SilentCreate(String id) {}
    record SilentUpdate(String id) {}
    record SilentDelete(String id) {}
    record Notify(String id) {}
    record Announce(String id) {}
    record PutBox(String boxId, int value) {
        @Apply Box apply(@Nullable Box box) { return new Box(boxId, value); }
    }
    record DeleteBox(String boxId) {
        @Apply Box apply(Box box) { return null; }
    }
    record TellAnnounced(String boxId, String id) {
        @Apply Box apply(Box box) { return new Box(boxId, box.value() + 1); }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        Announced tell(Announced child) { return child; }
    }
    record TellWithoutPredecessors(String boxId, String id) {
        @Apply Box apply(Box box) { return new Box(boxId, box.value() + 1); }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        AnnouncedWithoutPredecessors tell(AnnouncedWithoutPredecessors child) { return child; }
    }
    record TellDocument(String boxId, String id) {
        @Apply Box apply(Box box) { return new Box(boxId, box.value() + 1); }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        AnnouncedDocument tell(AnnouncedDocument child) { return child; }
    }
    record UpdateBox(String boxId, String id) {
        @Apply Box apply(Box box) { return new Box(boxId, box.value() + 1); }
    }
    record PutSetting(String id, int value) {
        @Apply(eventPublication = EventPublication.ALWAYS) Setting apply(@Nullable Setting setting) { return new Setting(id, value); }
    }

    @Model(searchable = false)
    record Box(@EntityId String boxId, int value) {}

    @Model(persistence = ModelPersistence.DOCUMENT, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record Setting(@EntityId String id, int value) {}

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record PublishedDocument(@EntityId String id, int value) {
        @Apply static PublishedDocument create(Create event) { return new PublishedDocument(event.id(), 1); }
        @Apply PublishedDocument update(Update event) { return new PublishedDocument(id, value + 1); }
        @Apply PublishedDocument delete(Delete event) { return null; }
    }

    @Model(searchable = false)
    record Sourced(@EntityId String id, int value) {
        @Apply static Sourced create(Create event) { return new Sourced(event.id(), 1); }
        @Apply(eventPublication = EventPublication.NEVER)
        static Sourced create(SilentCreate event) { return new Sourced(event.id(), 1); }
        @Apply(eventPublication = EventPublication.NEVER)
        Sourced update(SilentUpdate event) { return new Sourced(id, value + 1); }
        @Apply(eventPublication = EventPublication.NEVER)
        Sourced delete(SilentDelete event) { return null; }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        Sourced notify(Notify event) { return this; }
    }

    interface Valued {
        int value();
    }

    @Model(searchable = false)
    record Announced(@EntityId String id, @Parent(Box.class) String boxId, int value) implements Valued {
        @Apply static Announced create(Create event) { return new Announced(event.id(), "box", 1); }
        @Apply Announced update(Update event) { return new Announced(id, boxId, value + 1); }
        @Apply Announced update(UpdateBox event) { return new Announced(id, boxId, value + 1); }
        @Apply Announced delete(Delete event) { return null; }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        static Announced announce(Announce event, @Nullable Announced current) { return current; }
    }

    @Model(searchable = false, cachingDepth = 0)
    record AnnouncedWithoutPredecessors(@EntityId String id, @Parent(Box.class) String boxId, int value) implements Valued {
        @Apply static AnnouncedWithoutPredecessors create(Create event) { return new AnnouncedWithoutPredecessors(event.id(), "box", 1); }
        @Apply AnnouncedWithoutPredecessors update(Update event) { return new AnnouncedWithoutPredecessors(id, boxId, value + 1); }
        @Apply AnnouncedWithoutPredecessors update(UpdateBox event) { return new AnnouncedWithoutPredecessors(id, boxId, value + 1); }
        @Apply AnnouncedWithoutPredecessors delete(Delete event) { return null; }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        static AnnouncedWithoutPredecessors announce(Announce event, @Nullable AnnouncedWithoutPredecessors current) { return current; }
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    record AnnouncedDocument(@EntityId String id, @Parent(Box.class) String boxId, int value) implements Valued {
        @Alias String alias() { return "alias-" + id; }
        @Apply static AnnouncedDocument create(Create event) { return new AnnouncedDocument(event.id(), "box", 1); }
        @Apply AnnouncedDocument update(Update event) { return new AnnouncedDocument(id, boxId, value + 1); }
        @Apply AnnouncedDocument update(UpdateBox event) { return new AnnouncedDocument(id, boxId, value + 1); }
        @Apply AnnouncedDocument delete(Delete event) { return null; }
        @Apply(eventPublication = EventPublication.ALWAYS, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        static AnnouncedDocument announce(Announce event, @Nullable AnnouncedDocument current) { return current; }
    }
}
