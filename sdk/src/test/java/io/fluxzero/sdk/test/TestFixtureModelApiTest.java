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
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublication;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.SearchSettings;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestFixtureModelApiTest {

    @Test
    void synchronousFixtureDistinguishesModelEventFromSourceCommandWithSameMessageId() {
        AtomicInteger handled = new AtomicInteger();
        CreateModel command = new CreateModel("model-1");

        TestFixture.create(new ModelEventHandler(handled))
                .whenCommand(command)
                .expectOnlyEvents(command)
                .expectTrue(ignored -> handled.get() == 1);
    }

    @Test
    @Timeout(2)
    void synchronousStoredEventHandlersObserveTheCommittedModel() {
        AtomicReference<FixtureModel> observed = new AtomicReference<>();

        TestFixture.create(new ModelReadingEventHandler(observed))
                .whenCommand(new CreateModel("model-1"))
                .expectOnlyEvents(new CreateModel("model-1"))
                .expectTrue(ignored -> new FixtureModel("model-1").equals(observed.get()));
    }

    @Test
    @Timeout(2)
    void synchronousStoredDeleteEventHandlersReceiveTheDeletedModelHistory() {
        AtomicReference<FixtureModel> previous = new AtomicReference<>();

        TestFixture.create(new ModelDeletionEventHandler(previous))
                .givenCommands(new CreateModel("model-1"))
                .whenCommand(new DeleteFixtureModel("model-1"))
                .expectOnlyEvents(new DeleteFixtureModel("model-1"))
                .expectTrue(ignored -> new FixtureModel("model-1").equals(previous.get()));
    }

    @Test
    @Timeout(2)
    void asynchronousStoredDeleteEventHandlersPreferTheExactModelCommitBoundary() {
        AtomicReference<FixtureModel> previous = new AtomicReference<>();

        TestFixture.createAsync(new ModelDeletionEventHandler(previous))
                .givenCommands(new CreateModel("model-1"))
                .whenCommand(new DeleteFixtureModel("model-1"))
                .expectOnlyEvents(new DeleteFixtureModel("model-1"))
                .expectTrue(ignored -> new FixtureModel("model-1").equals(previous.get()));
    }

    @Test
    @Timeout(2)
    void ordinaryEventsResolveIndependentModelsFromOneCurrentContext() {
        AtomicReference<FixtureModel> observed = new AtomicReference<>();

        TestFixture.createAsync(new OrdinaryEventModelHandler(observed))
                .givenCommands(new CreateModel("model-1"))
                .whenEvent(new OrdinaryEvent("model-1"))
                .expectNoErrors()
                .expectTrue(ignored -> new FixtureModel("model-1").equals(observed.get()));
    }

    @Test
    void givenEventsApplyIndependentModelsAndDispatchTheStoredEventOnce() {
        AtomicInteger handled = new AtomicInteger();
        StoredModelEvent event = new StoredModelEvent("model-1");

        TestFixture.create(new ModelEventHandler(handled))
                .givenEvents(event)
                .whenApplying(ignored -> Fluxzero.<FixtureModel>loadModel("model-1").get())
                .expectResult(new FixtureModel("model-1"))
                .andThen()
                .whenApplying(ignored -> handled.get())
                .expectResult(1);
    }

    @Test
    void givenStoreOnlyEventsApplyIndependentModelsAndDispatchTheOriginalEventOnce() {
        AtomicInteger handled = new AtomicInteger();
        StoreOnlyStoredModelEvent event = new StoreOnlyStoredModelEvent("model-1");

        TestFixture.create(new StoreOnlyModelEventHandler(handled))
                .givenEvents(event)
                .whenApplying(ignored -> Fluxzero.<FixtureModel>loadModel("model-1").get())
                .expectResult(new FixtureModel("model-1"))
                .andThen()
                .whenApplying(ignored -> handled.get())
                .expectResult(1);
    }

    @Test
    void givenEventsPublishPayloadsWithLegacyApplyInterceptors() {
        AtomicInteger handled = new AtomicInteger();

        TestFixture.create(new LegacyInterceptedEventHandler(handled))
                .givenEvents(new LegacyInterceptedEvent())
                .whenApplying(ignored -> handled.get())
                .expectResult(1);
    }

    @Test
    @Timeout(2)
    void asynchronousFixturesAutomaticallyRegisterInterceptOnlyModelCommands() {
        TestFixture.createAsync()
                .whenCommand(new InterceptedCreateModel("model-1"))
                .expectOnlyEvents(new CreateModel("model-1"));
    }

    @Test
    void givenEventsUpdateTheSameUncachedDocumentModelSynchronously() {
        TestFixture.create()
                .givenEvents(new UpdateUncachedDocument("document-1", 1),
                             new UpdateUncachedDocument("document-1", 2))
                .whenApplying(ignored -> Fluxzero.loadModel(
                        "document-1", UncachedDocument.class).get())
                .expectResult(new UncachedDocument("document-1", 3));
    }

    @Test
    void cachelessEventlessDocumentModelSupportsItsCompleteLifecycle() {
        String id = "document-lifecycle";

        TestFixture.create(UncachedDocument.class)
                .whenExecuting(ignored -> Fluxzero.loadGraph(id, UncachedDocument.class)
                        .update(current -> new UncachedDocument(id, 1))
                        .commit())
                .expectSuccessfulResult()
                .expectNoEvents()
                .andThen()
                .whenExecuting(ignored -> Fluxzero.loadGraph(id, UncachedDocument.class)
                        .update(current -> new UncachedDocument(id, current.value() + 1))
                        .commit())
                .expectSuccessfulResult()
                .expectNoEvents()
                .andThen()
                .whenExecuting(ignored -> Fluxzero.loadGraph(id, UncachedDocument.class)
                        .update(current -> new UncachedDocument(id, current.value() + 1))
                        .commit())
                .expectSuccessfulResult()
                .expectNoEvents()
                .andThen()
                .whenExecuting(ignored -> Fluxzero.loadGraph(id, UncachedDocument.class)
                        .update(current -> null)
                        .commit())
                .expectSuccessfulResult()
                .expectNoEvents()
                .expectTrue(ignored -> Fluxzero.loadModel(id, UncachedDocument.class).isEmpty())
                .andThen()
                .whenExecuting(ignored -> Fluxzero.loadGraph(id, UncachedDocument.class)
                        .update(current -> new UncachedDocument(id, 4))
                        .commit())
                .expectSuccessfulResult()
                .expectNoEvents()
                .andThen()
                .whenApplying(ignored -> Fluxzero.loadModel(id, UncachedDocument.class).get())
                .expectResult(new UncachedDocument(id, 4))
                .andThen()
                .whenApplying(ignored -> Fluxzero.search(UncachedDocument.class).fetchAll())
                .expectResult(List.of());
    }

    @Test
    void givenAppliedEventsAutomaticallyUseIndependentModelApplies() {
        StoredModelEvent event = new StoredModelEvent("model-1");

        TestFixture.create()
                .givenAppliedEvents("model-1", FixtureModel.class, event)
                .whenApplying(ignored -> Fluxzero.<FixtureModel>loadModel("model-1").get())
                .expectResult(new FixtureModel("model-1"));
    }

    @ParameterizedTest
    @CsvSource({"false,MESSAGE", "true,MESSAGE", "false,DATA", "true,DATA",
                "false,FILE", "true,FILE", "false,WRAPPED_FILE", "true,WRAPPED_FILE"})
    void givenModelEventsApplyEveryResultOfASplitUpcast(boolean async, LegacyEvent form) {
        splitFixture(async)
                .givenModelEvents("model-1", SplitModel.class, form.split(), form.dropped(), new Append("model-1", "d"))
                .whenApplying(fc -> Fluxzero.loadModel("model-1", SplitModel.class).get())
                .expectResult(new SplitModel("model-1", List.of("a", "b", "c", "d")));
    }

    @ParameterizedTest
    @CsvSource({"false,MESSAGE", "true,MESSAGE", "false,DATA", "true,DATA",
                "false,FILE", "true,FILE", "false,WRAPPED_FILE", "true,WRAPPED_FILE"})
    void givenEventsApplyAndPublishEveryResultOfASplitUpcast(boolean async, LegacyEvent form) {
        SplitEventHandler handler = new SplitEventHandler();
        splitFixture(async, handler)
                .givenEvents(form.split(), form.dropped(), new Append("model-1", "d"))
                .whenApplying(fc -> Fluxzero.loadModel("model-1", SplitModel.class).get())
                .expectResult(new SplitModel("model-1", List.of("a", "b", "c", "d")))
                .expectTrue(fc -> List.of("a", "b", "c", "d").equals(handler.values))
                .expectTrue(fc -> form != LegacyEvent.MESSAGE
                                  || List.of("legacy", "legacy", "legacy").equals(handler.messageIds.subList(0, 3)));
    }

    @ParameterizedTest
    @CsvSource({"false,MESSAGE", "true,MESSAGE", "false,DATA", "true,DATA",
                "false,FILE", "true,FILE", "false,WRAPPED_FILE", "true,WRAPPED_FILE"})
    void whenEventPublishesEveryResultOfASplitUpcast(boolean async, LegacyEvent form) {
        splitFixture(async, new SplitEventReporter())
                .whenEvent(form.split())
                .expectOnlyCommands(new Report("a"), new Report("b"), new Report("c"))
                .expectNoEvents().expectNoErrors();
        assertThrows(DeserializationException.class, () -> splitFixture(async).whenEvent(form.dropped()));
    }

    @ParameterizedTest
    @CsvSource({"false,x y z", "true,x y z", "false,local x y", "true,local x y",
                "false,x local", "true,x local", "false,ON ON ON"})
    void asynchronousFixtureAwaitsEachResultOfASplitUpcast(boolean given, String results) {
        List<String> log = new CopyOnWriteArrayList<>();
        TestFixture fixture = TestFixture.createAsync(
                DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
                    if (type == MessageType.EVENT) {
                        log.add("publish " + ShapeEventLogger.describe(message.getPayload()));
                    }
                    return message;
                }), new ShapeEventLogger(log)).registerCasters(new SplitUpcaster());
        List<String> values = List.of(results.split(" "));
        SerializedMessage message = LegacyEvent.message("legacy", "com.example.LegacySplit", values);
        Object old = values.contains("ON") ? message.getData() : message;

        (given ? fixture.givenEvents(List.of(old, old)).whenNothingHappens()
                : fixture.whenEvent(old).andThen().whenEvent(old)).expectNoErrors();

        assertEquals(Stream.concat(values.stream(), values.stream())
                             .flatMap(v -> Stream.of("publish " + v, "handled " + v)).toList(), log);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void handlersReceiveEveryResultOfASplitUpcastThatIsAppliedToAnAggregate(boolean async, boolean given) {
        SerializedMessage old = LegacyEvent.message("legacy", "com.example.LegacySplit", List.of("x", "y", "z"));
        for (int i = 0; i < 10; i++) {
            List<String> log = new CopyOnWriteArrayList<>();
            TestFixture fixture = splitFixture(async, new ShapeEventLogger(log));

            (given ? fixture.givenAppliedEvents("drawing", Drawing.class, old).whenNothingHappens()
                    : fixture.whenEventsAreApplied("drawing", Drawing.class, old)).expectNoErrors();

            assertEquals(List.of("handled x", "handled y", "handled z"), log);
        }
    }

    @Test
    void eventThatIsAppliedByItsOwnHandlerIsCapturedOnce() {
        ShapeChanged event = new ShapeChanged(new ShapeId("shape"), "x");
        TestFixture.create(new Object() {
            @HandleCommand
            void handle(Report command) {
                Fluxzero.publishEvent(event);
            }

            @HandleEvent
            void handle(ShapeChanged event, Message message) {
                var drawing = Fluxzero.loadAggregate("drawing", Drawing.class);
                if (drawing.isEmpty()) {
                    drawing.apply(message);
                }
            }
        }).whenCommand(new Report("x")).expectOnlyEvents(event);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whenEventHandlesASplitUpcastThatStartsWithoutPayload(boolean async) {
        splitFixture(async, new SplitEventReporter())
                .whenEvent(LegacyEvent.message("legacy", "com.example.LegacySplit", List.of("null", "b")))
                .expectOnlyCommands(new Report("b"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whenModelEventsAreAppliedAppliesEveryResultOfASplitUpcast(boolean async) {
        splitFixture(async)
                .whenModelEventsAreApplied("model-1", SplitModel.class, LegacyEvent.MESSAGE.split())
                .expectSuccessfulResult()
                .expectThat(fc -> assertEquals(
                        new SplitModel("model-1", List.of("a", "b", "c")),
                        Fluxzero.loadModel("model-1", SplitModel.class).get()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void givenModelEventsApplyASplitThroughApplyMethodsOfAnotherTypeThanTheGivenOne(boolean async) {
        SerializedMessage old = LegacyEvent.message("legacy", "com.example.LegacySplit", List.of("x", "y", "z"));
        ShapeId id = new ShapeId("model-1");
        splitFixture(async, Circle.class)
                .givenModelEvents(id, old)
                .whenApplying(fc -> Fluxzero.loadModel(id).get())
                .expectResult(new Circle(id, List.of("x", "y", "z")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whenModelEventsAreAppliedReportsADroppedEvent(boolean async) {
        splitFixture(async)
                .whenModelEventsAreApplied("model-1", SplitModel.class, LegacyEvent.MESSAGE.dropped())
                .expectExceptionalResult(DeserializationException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRepeatedSplitEventIsAppliedOnce(boolean async) {
        splitFixture(async)
                .givenModelEvents("model-1", SplitModel.class, LegacyEvent.MESSAGE.split(), LegacyEvent.MESSAGE.split())
                .givenEvents(LegacyEvent.MESSAGE.split())
                .whenApplying(fc -> Fluxzero.loadModel("model-1", SplitModel.class).get())
                .expectResult(new SplitModel("model-1", List.of("a", "b", "c")));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void firstAppliedResultOfASplitKeepsTheMessageId(boolean async, boolean published) {
        SerializedMessage old = LegacyEvent.message("legacy", "com.example.LegacySplit", List.of("plain", "a", "b"));
        TestFixture fixture = splitFixture(async);
        (published ? fixture.givenEvents(old) : fixture.givenModelEvents("model-1", SplitModel.class, old))
                .whenApplying(fc -> fc.eventStore().getEvents("model-1")
                        .map(event -> event.getMessageId()).toList())
                .expectResult(List.of("legacy", "legacy$split-2"));
    }

    private static TestFixture splitFixture(boolean async, Object... handlers) {
        return (async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers))
                .registerCasters(new SplitUpcaster());
    }

    @Test
    void aModelHasNoEntity() {
        TestFixture.create()
                .givenCommands(new CreateModel("model-1"))
                .whenExecuting(ignored -> {
                    for (Runnable load : List.<Runnable>of(
                            () -> Fluxzero.loadEntity("model-1"), () -> Fluxzero.loadEntity("model-1", FixtureModel.class),
                            () -> Fluxzero.loadEntityValue("model-1", FixtureModel.class),
                            () -> Fluxzero.loadAggregate(new FixtureModelId("model-1")),
                            () -> Fluxzero.loadAggregate("model-1", FixtureModel.class))) {
                        assertTrue(assertThrows(UnsupportedOperationException.class, load::run).getMessage()
                                           .contains("Load it as a Graph with Fluxzero.loadModel()"));
                    }
                    var revision = Fluxzero.get().modelRepository().load("model-1", FixtureModel.class);
                    assertThrows(UnsupportedOperationException.class, () -> revision.assertAndApply(new CreateModel("model-1")));
                    assertThrows(UnsupportedOperationException.class, revision::commit);
                    assertTrue(Fluxzero.loadEntity("unknown").isEmpty());
                }).expectSuccessfulResult().expectNoErrors();
        Predicate<Throwable> refused = failure -> failure.getMessage().contains("Use FixtureModel or Graph<FixtureModel> instead");
        TestFixture.create().whenCommand(new UpdateWithEntity("model-1")).expectExceptionalResult(refused);
        for (Object handler : List.of(
                new Object() { @HandleEvent void handle(CreateModel event, Entity<FixtureModel> model) {} },
                new Object() { @HandleQuery String handle(CreateModel query, Entity<FixtureModel> model) { return ""; } },
                new Object() { @HandleSchedule void handle(CreateModel schedule, Entity<FixtureModel> model) {} })) {
            assertTrue(refused.test(assertThrows(IllegalStateException.class, () -> TestFixture.create(handler))));
        }
    }

    @Test
    void manualAssertAndApplyInheritsTheHandledMessageContext() {
        ContextualCreate command = new ContextualCreate("model-1");

        TestFixture.create(new ContextualHandler())
                .whenCommand(new Message(command, Metadata.of("tenant", "alpha")))
                .expectNoErrors()
                .andThen()
                .whenApplying(ignored -> Fluxzero.<ContextualModel>loadModel("model-1").get())
                .expectResult(new ContextualModel("model-1", "alpha"))
                .andThen()
                .whenApplying(ignored -> Fluxzero.<ContextualModel>loadModel("model-2").get())
                .expectResult(new ContextualModel("model-2", "alpha"));
    }

    @Test
    @Timeout(5)
    void consecutiveFixturesCompleteHandlersAwaitingDependentModelCommands() {
        TestFixture.create()
                .givenCommands(new CreateFixtureRoot("root"),
                               new CreateFixtureLocation("root", "location"),
                               new ImportFixtureModels("root", "location", "parent", "child"));

        TestFixture.create()
                .givenCommands(new CreateFixtureRoot("root"),
                               new CreateFixtureLocation("root", "location"))
                .whenCommand(new ImportFixtureModels("root", "location", "parent", "child"))
                .expectNoErrors();
    }

    @Test
    void parentScopedModelsKeepFunctionalIdsAndRemainUniqueBelowTheirParents() {
        TestFixture.create()
                .givenCommands(new CreateFixtureRoot("root-a"),
                               new CreateFixtureRoot("root-b"),
                               new PutScopedFixtureChild("root-a", "shared"),
                               new PutScopedFixtureChild("root-b", "shared"))
                .whenApplying(ignored -> Fluxzero.loadGraph("root-a", FixtureRoot.class)
                        .find("shared", ScopedFixtureChild.class)
                        .map(graph -> graph.get().rootId())
                        .orElse(null))
                .expectResult("root-a")
                .andThen()
                .whenApplying(ignored -> Fluxzero.loadModel(
                        "root-b", FixtureRoot.class,
                        "shared", ScopedFixtureChild.class).get())
                .expectResult(new ScopedFixtureChild("shared", "root-b"));
    }

    @Test
    void modelEventsUseTheSameCompiledStoredEventPipeline() {
        TestFixture fixture = TestFixture.create();
        Fluxzero fluxzero = mock(Fluxzero.class);
        List<Message> events = List.of(new Message("created"));
        when(fluxzero.executeStoredModelEvent(org.mockito.ArgumentMatchers.any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        fixture.applyEvents("model-1", TestModel.class, fluxzero, events);

        verify(fluxzero).executeStoredModelEvent(argThat(event ->
                "model-1".equals(event.getMetadata().get(Entity.AGGREGATE_ID_METADATA_KEY))
                && TestModel.class.getName().equals(
                        event.getMetadata().get(Entity.AGGREGATE_TYPE_METADATA_KEY))));
    }

    @Model(searchable = false)
    private record TestModel(@EntityId String id) {
    }

    @Model(searchable = false)
    private record FixtureModel(@EntityId String id) {
    }

    private static class FixtureModelId extends Id<FixtureModel> {
        private FixtureModelId(String id) {
            super(id, FixtureModel.class);
        }
    }

    private record CreateModel(String id) {
        @Apply
        FixtureModel apply() {
            return new FixtureModel(id);
        }
    }

    private record InterceptedCreateModel(String id) {
        @InterceptApply
        CreateModel intercept() {
            return new CreateModel(id);
        }
    }

    private record StoredModelEvent(String id) {
        @AssertLegal
        void mustNotRunForStoredEvents() {
            throw new AssertionError("Stored events must not run command assertions");
        }

        @Apply
        FixtureModel apply() {
            return new FixtureModel(id);
        }
    }

    private record StoreOnlyStoredModelEvent(String id) {
        @Apply(publicationStrategy = io.fluxzero.sdk.modeling.EventPublicationStrategy.STORE_ONLY)
        FixtureModel apply() {
            return new FixtureModel(id);
        }
    }

    private record LegacyInterceptedEvent() {
        @InterceptApply
        Object intercept() {
            return this;
        }
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER, cached = false)
    private record UncachedDocument(@EntityId String id, int value) {
    }

    private record UpdateUncachedDocument(String id, int delta) {
        @Apply
        UncachedDocument apply(@Nullable UncachedDocument current) {
            return new UncachedDocument(id, (current == null ? 0 : current.value()) + delta);
        }
    }

    private record DeleteFixtureModel(String id) {
        @Apply
        FixtureModel apply(FixtureModel model) {
            return null;
        }
    }

    @Model(searchable = false)
    private record FixtureRoot(@EntityId String rootId) {
    }

    @Model(searchable = false)
    private record FixtureLocation(
            @EntityId String locationId,
            @Parent(value = FixtureRoot.class, pathInParent = "locations") String rootId) {
    }

    @Model(searchable = false)
    private record FixtureParent(
            @EntityId String parentId,
            @Parent(value = FixtureLocation.class, pathInParent = "parents") String locationId) {
    }

    @Model(searchable = false)
    private record FixtureChild(
            @EntityId String childId,
            @Parent(value = FixtureParent.class, pathInParent = "children") String parentId) {
    }

    @Model(searchable = false)
    private record ScopedFixtureChild(
            @EntityId(parentScoped = true) String childId,
            @Parent(value = FixtureRoot.class, pathInParent = "scopedChildren") String rootId) {
    }

    private record CreateFixtureRoot(String rootId) {
        @Apply
        FixtureRoot apply() {
            return new FixtureRoot(rootId);
        }
    }

    private record CreateFixtureLocation(String rootId, String locationId) {
        @Apply
        FixtureLocation apply() {
            return new FixtureLocation(locationId, rootId);
        }
    }

    private record PutScopedFixtureChild(String rootId, String childId) {
        @Apply
        ScopedFixtureChild apply() {
            return new ScopedFixtureChild(childId, rootId);
        }
    }

    private record CreateFixtureParent(String rootId, String locationId, String parentId) {
        @AssertLegal
        void assertRoot(FixtureRoot root) {
        }

        @AssertLegal
        void assertLocation(FixtureLocation location) {
        }

        @Apply
        FixtureParent apply() {
            return new FixtureParent(parentId, locationId);
        }
    }

    private record CreateFixtureChildren(String rootId, String locationId, String parentId, String childId) {
        @AssertLegal
        void assertRoot(FixtureRoot root) {
        }

        @AssertLegal
        void assertLocation(FixtureLocation location) {
        }

        @InterceptApply
        CreateFixtureChild intercept(FixtureParent parent) {
            return new CreateFixtureChild(parent.parentId(), childId);
        }
    }

    private record CreateFixtureChild(String parentId, String childId) {
        @Apply
        FixtureChild apply() {
            return new FixtureChild(childId, parentId);
        }
    }

    private record ImportFixtureModels(String rootId, String locationId, String parentId, String childId) {
        @HandleCommand
        CompletableFuture<?> handle() {
            return CompletableFuture.allOf(
                    Fluxzero.sendCommand(new CreateFixtureParent(rootId, locationId, parentId)),
                    Fluxzero.sendCommand(new CreateFixtureChildren(rootId, locationId, parentId, childId)));
        }
    }

    private record ModelEventHandler(AtomicInteger handled) {
        @HandleEvent
        void handle(CreateModel ignored) {
            handled.incrementAndGet();
        }

        @HandleEvent
        void handle(StoredModelEvent ignored) {
            handled.incrementAndGet();
        }
    }

    private record StoreOnlyModelEventHandler(AtomicInteger handled) {
        @HandleEvent
        void handle(StoreOnlyStoredModelEvent ignored) {
            handled.incrementAndGet();
        }
    }

    private record LegacyInterceptedEventHandler(AtomicInteger handled) {
        @HandleEvent
        void handle(LegacyInterceptedEvent ignored) {
            handled.incrementAndGet();
        }
    }

    private record ModelReadingEventHandler(AtomicReference<FixtureModel> observed) {
        @HandleEvent
        void handle(CreateModel event) {
            observed.set(Fluxzero.<FixtureModel>loadModel(event.id()).get());
        }
    }

    private record ModelDeletionEventHandler(AtomicReference<FixtureModel> previous) {
        @HandleEvent
        void handle(DeleteFixtureModel event, Graph<FixtureModel> model) {
            previous.set(model.previous().get());
        }
    }

    private record UpdateWithEntity(String id) {
        @Apply FixtureModel apply(Entity<FixtureModel> model) { return model.get(); }
    }

    private record OrdinaryEvent(String id) {
    }

    private record OrdinaryEventModelHandler(AtomicReference<FixtureModel> observed) {
        @HandleEvent
        void handle(OrdinaryEvent event, Graph<FixtureModel> model) {
            observed.set(model.get());
        }
    }

    @Model(searchable = false)
    private record ContextualModel(@EntityId String id, String tenant) {
    }

    private record ContextualCreate(String id) {
        @Apply(automaticHandling = io.fluxzero.sdk.modeling.AutomaticModelHandling.DISABLED)
        ContextualModel apply(Metadata metadata) {
            return new ContextualModel(id, metadata.get("tenant"));
        }
    }

    private static class ContextualHandler {
        @HandleCommand
        @LocalHandler
        void handle(ContextualCreate command) {
            Fluxzero.assertAndApply(command);
            Fluxzero.assertAndApply(new ContextualCreate("model-2"));
        }
    }

    @Model(searchable = false)
    private record SplitModel(@EntityId String id, List<String> values) {
    }

    private record Create(String id, String value) {
        @Apply
        SplitModel apply() {
            return new SplitModel(id, List.of(value));
        }
    }

    private record Append(String id, String value) {
        @Apply
        SplitModel apply(SplitModel current) {
            return new SplitModel(id, Stream.concat(current.values().stream(), Stream.of(value)).toList());
        }
    }

    @Model(searchable = false)
    private sealed interface Shape permits Circle {
        @EntityId
        ShapeId id();
    }

    @Model(searchable = false)
    private record Circle(ShapeId id, List<String> values) implements Shape {
        @Apply
        static Circle create(ShapeChanged event) {
            return new Circle(event.id(), List.of(event.value()));
        }

        @Apply
        Circle change(ShapeChanged event) {
            return new Circle(id, Stream.concat(values.stream(), Stream.of(event.value())).toList());
        }
    }

    @Aggregate
    private record Drawing(@EntityId String id, List<String> values) {
        @Apply
        static Drawing create(ShapeChanged event) {
            return new Drawing("drawing", List.of(event.value()));
        }

        @Apply
        Drawing change(ShapeChanged event) {
            return new Drawing(id, Stream.concat(values.stream(), Stream.of(event.value())).toList());
        }
    }

    private static class ShapeId extends Id<Shape> {
        private ShapeId(String id) {
            super(id);
        }
    }

    private record ShapeChanged(ShapeId id, String value) {
    }

    private record NotApplied(String id, String value) {
    }

    /** The ways to pass an event that was stored before the upcasters below were written. */
    private enum LegacyEvent {
        MESSAGE, DATA, FILE, WRAPPED_FILE;

        Object split() {
            return form("legacy", "com.example.LegacySplit", "split-event-revision-0.json");
        }

        Object dropped() {
            return form("legacy-dropped", "com.example.LegacyDropped", "dropped-event-revision-0.json");
        }

        private Object form(String messageId, String type, String file) {
            SerializedMessage message = message(messageId, type, List.of("a", "b", "c"));
            return switch (this) {
                case MESSAGE -> message;
                case DATA -> message.getData();
                case FILE -> file;
                case WRAPPED_FILE -> new Message(file, Metadata.empty(), messageId, null);
            };
        }

        static SerializedMessage message(String messageId, String type, List<String> values) {
            return new SerializedMessage(
                    new Data<>(JsonUtils.asBytes(Map.of("id", "model-1", "values", values)), type, 0, Data.JSON_FORMAT),
                    Metadata.empty(), messageId, 0L);
        }
    }

    private static class SplitUpcaster {
        @Upcast(type = "com.example.LegacySplit", revision = 0)
        Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            JsonNode id = input.getValue().get("id");
            return input.getValue().get("values").valueStream().map(value -> {
                JsonNode event = switch (value.asText()) {
                    case "null" -> JsonUtils.valueToTree(null);
                    case "ON" -> value;
                    default -> JsonUtils.newObjectNode("id", id, "value", value);
                };
                Class<?> type = switch (value.asText()) {
                    case "a" -> Create.class;
                    case "plain" -> NotApplied.class;
                    case "ON" -> Switched.class;
                    case "local" -> HandledLocally.class;
                    case "x", "y", "z" -> ShapeChanged.class;
                    default -> Append.class;
                };
                return new Data<>(event, type.getName(), 0, input.getFormat());
            });
        }

        @Upcast(type = "com.example.LegacyDropped", revision = 0)
        void drop(JsonNode ignored) {
        }
    }

    private record Report(String value) {
    }

    private enum Switched {
        ON
    }

    private record HandledLocally(String value) {
        @Override
        public String toString() {
            return value;
        }
    }

    private static class SplitEventReporter {
        @HandleEvent
        void handle(Create event) {
            Fluxzero.sendAndForgetCommand(new Report(event.value()));
        }

        @HandleEvent
        void handle(Append event) {
            Fluxzero.sendAndForgetCommand(new Report(event.value()));
        }
    }

    private record ShapeEventLogger(List<String> log) {
        static String describe(Object event) {
            return event instanceof ShapeChanged changed ? changed.value() : event.toString();
        }

        @HandleEvent
        void handle(ShapeChanged event) {
            log.add("handled " + describe(event));
        }

        @LocalHandler
        @HandleEvent
        void handle(HandledLocally event) {
            log.add("handled " + describe(event));
        }

        @HandleEvent
        void handle(Switched event) {
            log.add("handled " + describe(event));
        }
    }

    private static class SplitEventHandler {
        private final List<String> values = new CopyOnWriteArrayList<>();
        private final List<String> messageIds = new CopyOnWriteArrayList<>();

        @HandleEvent
        void handle(Create event, Message message) {
            values.add(event.value());
            messageIds.add(message.getMessageId());
        }

        @HandleEvent
        void handle(Append event, Message message) {
            values.add(event.value());
            messageIds.add(message.getMessageId());
        }
    }
}
