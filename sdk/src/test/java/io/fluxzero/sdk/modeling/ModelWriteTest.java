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

import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.params.provider.CsvSource;
import java.util.function.UnaryOperator;
import static org.junit.jupiter.api.Assertions.assertSame;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write to a Model is stored, whichever handle application code uses: the entity of {@link Fluxzero#loadModel} or a
 * {@link Graph}, with {@code apply}, {@code update}, {@code delete} or {@code assertAndApply}, with or without
 * {@code commit()}, inside or outside a handler, in both fixtures, for event-sourced and document Models. Only an
 * {@code immutable()} handle computes without storing.
 */
class ModelWriteTest {

    private static final String ID = "item";

    enum Handle { GRAPH, ENTITY }

    enum Write {
        APPLY, APPLY_COMMIT, UPDATE, UPDATE_COMMIT, ASSERT_AND_APPLY, ASSERT_AND_APPLY_COMMIT,
        DELETE, CREATE_BY_APPLY, CREATE_BY_UPDATE, MEMBER_APPLY
    }

    static Stream<Arguments> writes() {
        List<Arguments> result = new ArrayList<>();
        for (boolean async : new boolean[]{false, true}) {
            for (boolean inHandler : new boolean[]{false, true}) {
                for (boolean document : new boolean[]{false, true}) {
                    for (Handle handle : Handle.values()) {
                        for (Write write : Write.values()) {
                            result.add(Arguments.of(async, inHandler, document, handle, write));
                        }
                    }
                }
            }
        }
        return result.stream();
    }

    @ParameterizedTest(name = "async={0} inHandler={1} document={2} {3} {4}")
    @MethodSource("writes")
    void everyWriteIsStored(boolean async, boolean inHandler, boolean document, Handle handle, Write write) {
        boolean creates = write == Write.CREATE_BY_APPLY || write == Write.CREATE_BY_UPDATE;
        TestFixture fixture = fixture(async);
        if (!creates) {
            fixture.givenCommands(document ? new CreateDoc(ID) : new CreateEs(ID));
        }
        Run run = new Run(document, handle, write);
        (inHandler ? fixture.whenCommand(run) : fixture.whenExecuting(fc -> perform(run)))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    Item stored = (Item) Fluxzero.loadModel(ID, type(document)).get();
                    switch (write) {
                        case DELETE -> assertNull(stored);
                        case CREATE_BY_APPLY -> assertEquals("new", stored.name());
                        case MEMBER_APPLY -> assertEquals(List.of(new Part("part")), stored.parts());
                        default -> assertEquals("changed", stored.name());
                    }
                });
    }

    /** Performs the write and checks that the handle and a later load in the same context show the stored Model. */
    static String perform(Run run) {
        Class<Item> type = type(run.document());
        Object rename = run.document() ? new RenameDoc(ID, "changed") : new RenameEs(ID, "changed");
        Object create = run.document() ? new CreateDoc(ID) : new CreateEs(ID);
        Object addPart = run.document() ? new AddDocPart(ID, "part") : new AddEsPart(ID, "part");
        Supplier<Item> changed = () -> run.document() ? new DocItem(ID, "changed", List.of())
                : new EsItem(ID, "changed", List.of());
        Item returned;
        if (run.handle() == Handle.GRAPH) {
            Graph<Item> graph = Fluxzero.loadGraph(ID, type);
            returned = (switch (run.write()) {
                case APPLY -> graph.apply(rename);
                case APPLY_COMMIT -> graph.apply(rename).commit();
                case UPDATE, CREATE_BY_UPDATE -> graph.update(item -> changed.get());
                case UPDATE_COMMIT -> graph.update(item -> changed.get()).commit();
                case ASSERT_AND_APPLY -> graph.assertAndApply(rename);
                case ASSERT_AND_APPLY_COMMIT -> graph.assertAndApply(rename).commit();
                case DELETE -> graph.delete();
                case CREATE_BY_APPLY -> graph.apply(create);
                case MEMBER_APPLY -> graph.apply(addPart);
            }).get();
        } else {
            Entity<Item> entity = Fluxzero.loadModel(ID, type);
            returned = (switch (run.write()) {
                case APPLY -> entity.apply(rename);
                case APPLY_COMMIT -> entity.apply(rename).commit();
                case UPDATE, CREATE_BY_UPDATE -> entity.update(item -> changed.get());
                case UPDATE_COMMIT -> entity.update(item -> changed.get()).commit();
                case ASSERT_AND_APPLY -> entity.assertAndApply(rename);
                case ASSERT_AND_APPLY_COMMIT -> entity.assertAndApply(rename).commit();
                case DELETE -> entity.update(item -> null);
                case CREATE_BY_APPLY -> entity.apply(create);
                case MEMBER_APPLY -> entity.apply(addPart);
            }).get();
        }
        Item seen = Fluxzero.loadModel(ID, type).get();
        assertEquals(seen, returned, "the handle shows the stored Model");
        return seen == null ? null : seen.name();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applySkipsAssertionsAndAssertAndApplyRunsThem(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    assertThrows(IllegalCommandException.class, () -> Fluxzero.loadModel(ID, EsItem.class)
                            .assertAndApply(new RenameEs(ID, "forbidden")));
                    assertThrows(IllegalCommandException.class, () -> Fluxzero.loadGraph(ID, EsItem.class)
                            .assertAndApply(new RenameEs(ID, "forbidden")));
                    assertEquals("new", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(1, fc.eventStore().getEvents(ID).count());
                    assertEquals("forbidden", Fluxzero.loadModel(ID, EsItem.class)
                            .apply(new RenameEs(ID, "forbidden")).get().name());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new RenameEs(ID, "forbidden"))
                .expectThat(fc -> assertEquals(2, fc.eventStore().getEvents(ID).count()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteInAHandlerThatFailsAfterwardsStaysStored(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new WriteAndFail())
                .expectExceptionalResult(IllegalCommandException.class)
                .expectThat(fc -> assertEquals("changed", Fluxzero.loadModel(ID, EsItem.class).get().name()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anImmutableGraphOnlyComputesUntilCommit(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Graph<EsItem> graph = Fluxzero.loadGraph(ID, EsItem.class).immutable();
                    assertEquals("preview", graph.apply(new RenameEs(ID, "preview")).get().name());
                    Graph<EsItem> staged = graph.update(item -> new EsItem(ID, "staged", List.of()))
                            .update(item -> new EsItem(ID, item.name() + "-twice", List.of()));
                    assertEquals("staged-twice", staged.get().name());
                    assertEquals("new", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(1, fc.eventStore().getEvents(ID).count());
                    Graph<EsItem> committed = staged.commit();
                    assertEquals("staged-twice", committed.get().name());
                    assertEquals("staged-twice", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(2, fc.eventStore().getEvents(ID).count(), "both updates are one commit");
                    committed.update(item -> new EsItem(ID, "still-immutable", List.of()));
                    assertEquals("staged-twice", Fluxzero.loadModel(ID, EsItem.class).get().name());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anImmutableEntityOnlyComputes(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Entity<EsItem> entity = Fluxzero.loadModel(ID, EsItem.class).immutable();
                    assertEquals("preview", entity.apply(new RenameEs(ID, "preview")).get().name());
                    assertEquals("preview", entity.assertAndApply(new RenameEs(ID, "preview")).get().name());
                    assertEquals("preview", entity.update(item -> new EsItem(ID, "preview", List.of()))
                            .commit().get().name());
                    assertEquals("new", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(1, fc.eventStore().getEvents(ID).count());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberOfALoadedModelWritesThroughItsModel(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Fluxzero.loadModel(ID, EsItem.class).apply(new AddEsPart(ID, "part"));
                    Entity<?> part = Fluxzero.loadModel(ID, EsItem.class).getEntity("part").orElseThrow();
                    assertEquals(new Part("part"), part.get());
                    Entity<EsItem> model = Fluxzero.loadModel(ID, EsItem.class);
                    assertNull(model.getEntity("part").orElseThrow().update(ignored -> null));
                    assertEquals(List.of(), Fluxzero.loadModel(ID, EsItem.class).get().parts());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals(List.of(), Fluxzero.loadModel(ID, EsItem.class).get().parts());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterceptorStillPreviewsAndStagesOnItsGraph(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameThroughInterceptor(ID))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals("intercepted", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(2, fc.eventStore().getEvents(ID).count(), "the preview stored nothing");
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aHistoricalGraphOnlyComputes(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new RenameEs(ID, "second"))
                .whenExecuting(fc -> {
                    Graph<EsItem> previous = Fluxzero.loadGraph(ID, EsItem.class).previous();
                    assertEquals("new", previous.get().name());
                    assertEquals("preview", previous.apply(new RenameEs(ID, "preview")).get().name());
                    assertEquals("second", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    assertEquals(2, fc.eventStore().getEvents(ID).count());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEntityInjectedIntoAHandlerWritesLikeALoadedOne(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameInjected(ID))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals("changed", Fluxzero.loadModel(ID, EsItem.class).get().name());
                });
    }

    @ParameterizedTest
    @CsvSource({"false,event-entity", "false,event-graph", "true,event-entity", "true,event-graph"})
    void aWriteInAnEventHandlerIsStored(boolean async, String name) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameEs(ID, name))
                .expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals(name + "!", Fluxzero.loadModel(ID, EsItem.class).get().name());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void navigatingFromAMemberKeepsTheWritingHandle(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Fluxzero.loadModel(ID, EsItem.class).apply(new AddEsPart(ID, "part"));
                    Entity<?> part = Fluxzero.loadModel(ID, EsItem.class).getEntity("part").orElseThrow();
                    assertSame(part.root(), part.parent());
                    ((Entity<EsItem>) part.root()).update(item -> new EsItem(ID, "via-root", item.parts()));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals("via-root", Fluxzero.loadModel(ID, EsItem.class).get().name());
                    Entity<?> reloaded = Fluxzero.loadModel(ID, EsItem.class).getEntity("part").orElseThrow();
                    Entity<Part> typed = (Entity<Part>) reloaded;
                    assertEquals("renamed", typed.update(p -> new Part("part", "renamed")).get().label());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals("renamed", Fluxzero.loadModel(ID, EsItem.class).get().parts().getFirst().label());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void oneHandleCanBeWrittenSeveralTimes(boolean async, boolean entity) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    UnaryOperator<EsItem> mark = item -> new EsItem(ID, item.name() + "!", item.parts());
                    if (entity) {
                        Entity<EsItem> handle = Fluxzero.loadModel(ID, EsItem.class);
                        handle.apply(new RenameEs(ID, "a"));
                        handle.update(mark);
                        assertEquals("a!!", handle.update(mark).get().name());
                    } else {
                        Graph<EsItem> handle = Fluxzero.loadGraph(ID, EsItem.class);
                        handle.apply(new RenameEs(ID, "a"));
                        handle.update(mark);
                        assertEquals("a!!", handle.update(mark).get().name());
                    }
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(ID));
                    assertEquals("a!!", Fluxzero.loadModel(ID, EsItem.class).get().name());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anUntypedLookupThatFindsNothingReturnsTheAggregate(boolean async, boolean withModels) {
        TestFixture fixture = withModels ? fixture(async)
                : async ? TestFixture.createAsync(new LegacyHandler()) : TestFixture.create(new LegacyHandler());
        if (withModels) { fixture.registerHandlers(new LegacyHandler()); }
        fixture.whenCommand(new CreateLegacyThroughEntity("legacy"))
                .expectEvents(new CreateLegacy("legacy")).expectNoErrors()
                .expectThat(fc -> assertEquals(new Legacy("legacy"),
                                               Fluxzero.loadAggregate("legacy", Legacy.class).get()));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Class<Item> type(boolean document) {
        return (Class) (document ? DocItem.class : EsItem.class);
    }

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync(new Runner(), EsItem.class, DocItem.class)
                : TestFixture.create(new Runner(), EsItem.class, DocItem.class);
    }

    static class Runner {
        @HandleCommand
        String handle(Run run) {
            return perform(run);
        }

        @HandleCommand
        void handle(RenameInjected command, Entity<EsItem> item) {
            assertEquals("changed", item.update(current -> new EsItem(ID, "changed", current.parts())).get().name());
        }

        @HandleEvent
        void on(RenameEs event) {
            UnaryOperator<EsItem> mark = item -> new EsItem(ID, item.name() + "!", item.parts());
            if (event.name().equals("event-entity")) {
                Fluxzero.loadModel(ID, EsItem.class).update(mark);
            } else if (event.name().equals("event-graph")) {
                Fluxzero.loadGraph(ID, EsItem.class).update(mark);
            }
        }

        @HandleCommand
        void handle(WriteAndFail command) {
            Fluxzero.loadModel(ID, EsItem.class).update(item -> new EsItem(ID, "changed", List.of()));
            assertTrue(Fluxzero.loadGraph(ID, EsItem.class).isPresent());
            throw new IllegalCommandException("after the write");
        }
    }

    @SuppressWarnings("removal")
    @io.fluxzero.sdk.modeling.Aggregate
    record Legacy(String id) {}

    record CreateLegacy(String id) {
        @Apply Legacy apply() { return new Legacy(id); }
    }

    record CreateLegacyThroughEntity(String id) {}

    static class LegacyHandler {
        @HandleCommand
        void handle(CreateLegacyThroughEntity command) {
            Entity<Object> entity = Fluxzero.loadEntity(command.id());
            assertTrue(entity.isEmpty());
            assertEquals(new Legacy(command.id()), entity.apply(new CreateLegacy(command.id())).get());
        }
    }

    record RenameInjected(String itemId) {}

    record Run(boolean document, Handle handle, Write write) {}

    record WriteAndFail() {}

    interface Item {
        String name();

        List<Part> parts();
    }

    @Model(searchable = false)
    record EsItem(@EntityId String itemId, String name, @Member List<Part> parts) implements Item {}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record DocItem(@EntityId String itemId, String name, @Member List<Part> parts) implements Item {}

    record Part(@EntityId String partId, String label) {
        Part(String partId) { this(partId, null); }
    }

    record CreateEs(String itemId) {
        @Apply EsItem apply() { return new EsItem(itemId, "new", List.of()); }
    }

    record RenameEs(String itemId, String name) {
        @AssertLegal void allowed() {
            if (name.equals("forbidden")) { throw new IllegalCommandException("forbidden name"); }
        }

        @Apply EsItem apply(EsItem item) { return new EsItem(itemId, name, item.parts()); }
    }

    record AddEsPart(String itemId, String partId) {
        @Apply Part apply() { return new Part(partId); }
    }

    record CreateDoc(String itemId) {
        @Apply DocItem apply() { return new DocItem(itemId, "new", List.of()); }
    }

    record RenameDoc(String itemId, String name) {
        @Apply DocItem apply(DocItem item) { return new DocItem(itemId, name, item.parts()); }
    }

    record AddDocPart(String itemId, String partId) {
        @Apply Part apply() { return new Part(partId); }
    }

    record RenameThroughInterceptor(String itemId) {
        @InterceptApply
        Object intercept(Graph<EsItem> item) {
            Graph<EsItem> preview = item.apply(new RenameEs(itemId, "preview"));
            assertEquals("preview", preview.get().name());
            return item.update(current -> new EsItem(itemId, "intercepted", current.parts()));
        }
    }
}
