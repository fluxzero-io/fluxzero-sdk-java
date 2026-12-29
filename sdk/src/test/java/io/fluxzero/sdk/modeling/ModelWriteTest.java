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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Trigger;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A change of a loaded Model is stored when the call returns, whichever method makes it, with or without
 * {@code commit()}, inside or outside a handler, in both fixtures, for event-sourced and document Models. Code that is
 * part of an evaluation, and code that looks at an older state, only computes.
 */
class ModelWriteTest {

    private static final String ID = "item";

    enum Write {
        APPLY, APPLY_COMMIT, UPDATE, UPDATE_COMMIT, ASSERT_AND_APPLY, ASSERT_AND_APPLY_COMMIT,
        DELETE, CREATE_BY_APPLY, CREATE_BY_UPDATE, MEMBER_APPLY
    }

    /** Performs the write and checks that its result and a later load in the same context show the stored Model. */
    static String perform(Run run) {
        Class<Item> type = type(run.document());
        Object rename = run.document() ? new RenameDoc(ID, "changed") : new RenameEs(ID, "changed");
        Item changed = run.document() ? new DocItem(ID, "changed", List.of()) : new EsItem(ID, "changed", List.of());
        Graph<Item> graph = Fluxzero.loadModel(ID, type);
        Item returned = (switch (run.write()) {
            case APPLY -> graph.apply(rename);
            case APPLY_COMMIT -> graph.apply(rename).commit();
            case UPDATE, CREATE_BY_UPDATE -> graph.update(item -> changed);
            case UPDATE_COMMIT -> graph.update(item -> changed).commit();
            case ASSERT_AND_APPLY -> graph.assertAndApply(rename);
            case ASSERT_AND_APPLY_COMMIT -> graph.assertAndApply(rename).commit();
            case DELETE -> graph.delete();
            case CREATE_BY_APPLY -> graph.apply(run.document() ? new CreateDoc(ID) : new CreateEs(ID));
            case MEMBER_APPLY -> graph.apply(run.document() ? new AddDocPart(ID, "part") : new AddEsPart(ID, "part"));
        }).get();
        Item seen = Fluxzero.loadModel(ID, type).get();
        assertEquals(seen, returned, "the result shows the stored Model");
        return seen == null ? null : seen.name();
    }

    /** An application can replace the repository by one that delegates to it. */
    @ParameterizedTest(name = "document={0} {1}")
    @MethodSource("writesInWrappedRepository")
    void everyWriteIsStoredInAWrappedRepository(boolean document, Write write) {
        TestFixture fixture = fixture(false);
        if (write != Write.CREATE_BY_APPLY && write != Write.CREATE_BY_UPDATE) {
            fixture.givenCommands(document ? new CreateDoc(ID) : new CreateEs(ID));
        }
        fixture.whenExecuting(fc -> {
            ModelRepository repository = mock(ModelRepository.class, delegatesTo(fc.modelRepository()));
            Fluxzero wrapper = mock(Fluxzero.class, delegatesTo(fc));
            doReturn(repository).when(wrapper).modelRepository();
            wrapper.execute(ignored -> perform(new Run(document, write)));
        }).expectSuccessfulResult().expectNoErrors();
    }

    static Stream<Arguments> writesInWrappedRepository() {
        return Stream.of(false, true).flatMap(document -> Stream.of(Write.values())
                .map(write -> Arguments.of(document, write)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyAssertAndApplyRunsTheRulesOfTheUpdate(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    for (String refused : List.of("forbidden", "taken", "a name that is too long")) {
                        assertThrows(Exception.class, () -> Fluxzero.loadModel(ID, EsItem.class)
                                .assertAndApply(new RenameEs(ID, refused)));
                        assertEquals(refused, Fluxzero.loadModel(ID, EsItem.class)
                                .apply(new RenameEs(ID, refused)).get().name());
                    }
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectOnlyEvents(new RenameEs(ID, "forbidden"), new RenameEs(ID, "taken"),
                                  new RenameEs(ID, "a name that is too long"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void severalUpdatesAreCommitsOfTheirOwn(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Graph<EsItem> graph = Fluxzero.loadModel(ID, EsItem.class);
                    assertThrows(IllegalCommandException.class, () -> graph.apply(
                            new RenameEs(ID, "first"), new CreateEs(ID), new RenameEs(ID, "never")));
                    assertEquals("first", stored(fc, EsItem.class).name());
                    // The Graph from before those commits can still be used.
                    UnaryOperator<EsItem> mark = item -> new EsItem(ID, item.name() + "!", item.parts());
                    graph.update(mark);
                    assertEquals("first!!", graph.update(mark).get().name());
                    graph.apply(new RenameEs(ID, "last"), Metadata.of("key", "value"));
                    assertEquals("last", stored(fc, EsItem.class).name());
                })
                .expectSuccessfulResult().expectNoErrors()
                .<Message>expectEvent(event -> "value".equals(event.getMetadata().get("key")));
    }

    /** The rule reads the changed limit, of which the state that the Graph shows no longer exists. */
    @ParameterizedTest
    @CsvSource({"CREATE,false", "CREATE,true", "UPDATE,false", "UPDATE,true", "DELETE,false", "DELETE,true",
            "RECREATE,false", "RECREATE,true"})
    void anOlderGraphDoesNotReplaceWhatWasStoredSince(OldGraph change, boolean limitChanged) {
        fixture(false).givenCommands(new SetLimit(1), new CreateBox("box"))
                .givenCommands(change == OldGraph.CREATE ? new SetLimit(1) : new SetItem("boxed", "first"))
                .whenExecuting(fc -> {
                    Graph<BoxItem> graph = Fluxzero.loadModel("boxed", BoxItem.class);
                    graph.get();
                    Fluxzero.assertAndApply(change == OldGraph.RECREATE ? new RemoveItem("boxed") : new SetItem("boxed", "theirs"));
                    if (limitChanged) { Fluxzero.assertAndApply(new SetLimit(2)); }
                    assertThrows(ModelCommitConflictException.class, () -> {
                        if (change == OldGraph.DELETE) { graph.delete(); }
                        else { graph.update(item -> new BoxItem("boxed", "box", "mine")); }
                    });
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    fc.cache().clear();
                    assertEquals(change == OldGraph.RECREATE ? null : new BoxItem("boxed", "box", "theirs"),
                                 Fluxzero.loadModel("boxed", BoxItem.class).get());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOlderGraphCanBeUpdatedAfterAnotherDocumentChanged(boolean ruleStores) {
        fixture(false).givenCommands(new CreateEs(ID), new SetLimit(1),
                                     new CreateBox(ruleStores ? "counting" : "box"),
                                     new CreateItem("boxed", ruleStores ? "counting" : "box"))
                .whenApplying(fc -> {
                    Graph<BoxItem> graph = Fluxzero.loadModel("boxed", BoxItem.class);
                    graph.get();
                    Fluxzero.assertAndApply(new SetLimit(2));
                    Fluxzero.loadModel(ID, EsItem.class).update(item -> new EsItem(ID, "new", item.parts()));
                    return graph.update(item -> new BoxItem("boxed", item.boxId(), "mine")).get().owner();
                })
                .expectResult("mine")
                // What a rule stored is not stored twice.
                .expectThat(fc -> assertEquals(ruleStores ? "new+" : "new",
                                               Fluxzero.loadModel(ID, EsItem.class).get().name()));
    }

    static final List<String> checked = new ArrayList<>();

    /** The rules of the Shelf get the same Models as when a command changes the Book. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRuleOfAParentCanUseTheChildThatIsChangedThroughItsGraph(boolean delete) {
        fixture(false).givenCommands(new CreateBox("owner"), new AddShelf("shelf"), new AddBook("book", "shelf", "owner"))
                .whenExecuting(fc -> {
                    checked.clear();
                    Fluxzero.assertAndApply(new ChangeBook(new BookId("book"), delete));
                    List<String> byCommand = List.copyOf(checked);
                    assertEquals(5, byCommand.size());
                    Fluxzero.assertAndApply(new AddBook("book", "shelf", "owner"));
                    checked.clear();
                    if (delete) { Fluxzero.loadModel("book", Book.class).delete(); }
                    else { Fluxzero.loadModel("book", Book.class).update(book -> new Book("book", "shelf", "owner", "new")); }
                    assertTrue(checked.remove("any book"));
                    assertEquals(byCommand, checked);
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @Model(searchable = false) record Shelf(@EntityId String shelfId) {
        @AssertLegal(cascade = true) void any(Graph<?> change) { checked.add("any " + change.id()); }
        @AssertLegal(cascade = true) void graph(Graph<Book> book) { checked.add("graph " + title(book.get())); }
        @AssertLegal(cascade = true) void nullable(@Nullable Graph<Book> book) { checked.add("nullable " + title(book.get())); }
        @AssertLegal(cascade = true) void value(@Nullable Book book) { checked.add("value " + title(book)); }
        @AssertLegal(cascade = true) void associated(@Association("bookId") Book book) { checked.add("associated " + title(book)); }
        @AssertLegal(cascade = true) void otherParent(Box owner) { checked.add("owner " + owner.boxId()); }
        private static String title(@Nullable Book book) { return book == null ? null : book.title(); }
    }
    @Model(searchable = false) record Book(@EntityId String bookId, @Parent(Shelf.class) String shelfId,
                                           @Parent(Box.class) String boxId, String title) {}
    record AddShelf(String shelfId) { @Apply Shelf apply() { return new Shelf(shelfId); } }
    record AddBook(String bookId, String shelfId, String boxId) {
        @Apply Book apply(@Nullable Book before) { return new Book(bookId, shelfId, boxId, "old"); }
    }
    static class BookId extends Id<Book> { BookId(String id) { super(id); } }
    record ChangeBook(BookId bookId, boolean delete) {
        @Apply Book apply(Book book) { return delete ? null : new Book(book.bookId(), book.shelfId(), book.boxId(), "new"); }
    }

    enum OldGraph {CREATE, UPDATE, DELETE, RECREATE}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT) record Limit(@EntityId String limitId, int max) {}
    record SetLimit(String limitId, int max) {
        SetLimit(int max) { this("limit", max); }
        @Apply Limit apply(@Nullable Limit limit) { return new Limit(limitId, max); }
    }
    @Model(searchable = false) record Box(@EntityId String boxId) {
        @AssertLegal(cascade = true) void rule(Graph<Box> self, Object update) {
            if (self.get().boxId().equals("closed") && !(update instanceof CreateItem)) {
                throw new IllegalCommandException("closed");
            }
            if (boxId.equals("counting")) { Fluxzero.assertAndApply(new AppendName(ID)); }
            Fluxzero.loadModel("limit", Limit.class).get();
        }
    }
    record AppendName(String itemId) { @Apply EsItem apply(EsItem item) { return new EsItem(itemId, item.name() + "+", item.parts()); } }
    record CreateBox(String boxId) { @Apply Box apply() { return new Box(boxId); } }
    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.FAIL)
    record BoxItem(@EntityId String boxItemId, @Parent(Box.class) String boxId, String owner) {}
    record CreateItem(String boxItemId, String boxId) { @Apply BoxItem apply() { return new BoxItem(boxItemId, boxId, "first"); } }
    record SetItem(String boxItemId, String owner) {
        @Apply BoxItem apply(@Nullable BoxItem item) { return new BoxItem(boxItemId, "box", owner); }
    }
    record RemoveItem(String boxItemId) { @Apply BoxItem apply(BoxItem item) { return null; } }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aSearchResultStoresChangesOfTheCurrentModel(boolean async, boolean adHoc) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateNote("note", ID, "a"))
                .whenExecuting(fc -> {
                    Graph<Note> found = fc.documentStore().searchGraph(Note.class, adHoc).<Graph<Note>>fetch(1).getFirst();
                    assertEquals("a", found.get().text());
                    UnaryOperator<Note> append = note -> new Note("note", ID, note.text() + "+");
                    Fluxzero.loadModel("note", Note.class).update(append);
                    assertEquals("a++", found.update(append).get().text());
                    assertEquals("a+++", found.stageChanges().update(append).commit().get().text());
                    assertEquals("applied", found.apply(new RenameNote("note", "applied")).get().text());
                    assertNull(found.delete().get());
                    assertNull(Fluxzero.loadModel("note", Note.class).get());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    /** That Model can have the type of the Model that the Graph selects. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterceptorCanAddAChangeOfAnotherModelOfTheSameType(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new CreateEs("other"), new CreateEs("third"))
                .whenExecuting(fc -> {
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
                    item.assertAndApply(new RenameBoth(ID, "other", "stored"));
                    assertEquals(List.of("stored", "stored"), names(ID, "other"));
                    item.apply(new RenameBoth(ID, "other", "applied"));
                    assertEquals(List.of("applied", "applied"), names(ID, "other"));
                    item.stageChanges().apply(new RenameBoth(ID, "other", "staged")).commit();
                    assertEquals(List.of("staged", "staged"), names(ID, "other"));
                    assertThrows(IllegalCommandException.class,
                                 () -> item.assertLegal(new RenameBoth(ID, "missing", "x")));
                    item.apply(new RenameBoth(ID, "associated:other", "associated"));
                    assertEquals(List.of("associated", "associated"), names(ID, "other"));
                    // The Graph replaces the ID that the intercepted update carries as well.
                    item.apply(new RenameBoth("third", "other", "replaced"));
                    assertEquals(List.of("replaced", "replaced", "new"), names(ID, "other", "third"));
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    /** A property that the Graph replaces for the apply refers to that same Model in every rule, whatever members it can have. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphReplacesAnAssociationInEveryRule(boolean async) {
        selected.clear();
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PutDrawer("a"));
            Fluxzero.assertAndApply(new PutDrawer("b"));
            Fluxzero.loadModel("a", Drawer.class).assertAndApply(new FillDrawer("b", new DrawerCheck("nested")));
            assertEquals(List.of("a", "a", "a", "a"), selected);
            assertEquals(1, Fluxzero.loadModel("a", Drawer.class).get().fills());
        }).expectSuccessfulResult().expectNoErrors();
    }

    /** Also if the update names the other Model with a typed ID, which is a possible child of the parent that is asked for. */
    @Test
    void aGraphReplacesTheOwnerOfAMemberThatUsesItsParent() {
        fixture(false).givenCommands(new PlaceRack("first", 1), new PlaceRack("second", 20), new PlaceTray(new TrayId("a"), "first"),
                                     new PlaceTray(new TrayId("b"), "second"))
                .whenApplying(fc -> Fluxzero.loadModel(new TrayId("a")).assertAndApply(new FillCup(new TrayId("b"), "cup")).get())
                .expectResult(new Tray(new TrayId("a"), "first", new Cup("cup", "first 1")));
    }

    static class TrayId extends Id<Tray> { TrayId(String id) { super(id); } }
    @Model(searchable = false) record Tray(@EntityId TrayId trayId, @Parent(Rack.class) String rackId, @Member Cup cup) {}
    record Cup(@EntityId String cupId, String content) {
        @AssertLegal void check(FillCup update, Tray tray, Rack rack) { assertEquals(tray.rackId(), rack.rackId()); }
        @Apply Cup apply(FillCup update, Tray tray, Rack rack) { return new Cup(cupId, tray.rackId() + " " + rack.free()); }
    }
    record PlaceTray(TrayId trayId, String rackId) { @Apply Tray apply() { return new Tray(trayId, rackId, new Cup("cup", "")); } }
    record FillCup(TrayId trayId, String cupId) {}

    private static final List<String> selected = new CopyOnWriteArrayList<>();

    @Model(searchable = false) record Drawer(@EntityId String drawerId, int fills, @Member Lining lining) {
        @AssertLegal(cascade = true) void check(FillDrawer update, @Association("target") Drawer drawer) { selected.add(drawer.drawerId()); }
    }
    interface Lining {}
    record PutDrawer(String drawerId) { @Apply Drawer apply() { return new Drawer(drawerId, 0, null); } }
    record DrawerCheck(String name) {
        @AssertLegal void check(@Association("target") Drawer drawer) { selected.add(drawer.drawerId()); }
    }
    record FillDrawer(String target, @AssertLegal DrawerCheck check) {
        @AssertLegal void direct(@Association("target") Drawer drawer) { selected.add(drawer.drawerId()); }
        @Apply Drawer apply(@Association("target") Drawer drawer) {
            selected.add(drawer.drawerId());
            return new Drawer(drawer.drawerId(), drawer.fills() + 1, null);
        }
    }

    /** The declared result does not have to know the methods of the Model that is returned. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReturnedSubtypeRunsItsOwnMethods(boolean async) {
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlaceRack(ID, 3));
            Fluxzero.assertAndApply(new PlaceLabel("label", ID, 1));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new PlaceLabel("other", ID, 9)));
            assertEquals(4, Fluxzero.loadModel("label", Label.class).get().size);
            fc.cache().clear();
            assertEquals(4, Fluxzero.loadModel("label", Label.class).get().size);
        }).expectSuccessfulResult().expectNoErrors();
    }

    @Model(searchable = false) record Pot(@EntityId String potId, int size) {}
    @Model(searchable = false) record Lid(@EntityId String lidId, int size) {
        @Apply Lid fit(PlacePair update, @Nullable Pot pot) { return new Lid(lidId, pot == null ? -1 : size + pot.size()); }
    }
    record PlacePair(String lidId, String potId) {
        @Apply List<Object> apply() { return List.of(new Pot(potId, 5), new Lid(lidId, 5)); }
    }

    @Model(searchable = false)
    @Getter @AllArgsConstructor @NoArgsConstructor
    static class Label { @EntityId String labelId; int size; }

    @Model(searchable = false)
    @NoArgsConstructor
    static class RackLabel extends Label {
        RackLabel(String labelId, int size) { super(labelId, size); }
        @AssertLegal(afterHandler = true) void fits(PlaceLabel update) {
            if (size > 9) { throw new IllegalCommandException("too large"); }
        }
        @Apply RackLabel widen(PlaceLabel update, Rack rack) { return new RackLabel(labelId, size + rack.free()); }
    }

    record PlaceLabel(String labelId, String rackId, int size) {
        @Apply Label apply() { return new RackLabel(labelId, size); }
    }

    private static Rack rack(Fluxzero fc) {
        Rack live = Fluxzero.loadModel(ID, Rack.class).get();
        fc.cache().clear();
        assertEquals(live, Fluxzero.loadModel(ID, Rack.class).get());
        return live;
    }

    /** Only a function of the same changes sees what is stored: any other reader sees the collected changes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherUpdateReadsCollectedChanges(boolean async) {
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlaceRack(ID, 3));
            Fluxzero.loadModel(ID, Rack.class).update(rack -> new Rack(ID, 4, rack.fills()));
            Fluxzero.assertAndApply(new PlaceRack("other", 0));
            Graph<Rack> collected = Fluxzero.loadModel(ID, Rack.class).stageChanges();
            collected.update(rack -> new Rack(ID, 50, rack.fills()));
            Fluxzero.loadModel("other", Rack.class).update(rack -> new Rack("other", collected.get().free(), 0));
            assertEquals(50, Fluxzero.loadModel("other", Rack.class).get().free());
            Graph<Rack> other = Fluxzero.loadModel("other", Rack.class).stageChanges();
            assertEquals(51, other.update(rack -> new Rack("other", collected.get().free() + 1, 0)).get().free());
            assertEquals(51, other.commit().get().free());

            // A function of the same changes also finds what was stored below them.
            collected.update(rack -> {
                assertEquals(4, Fluxzero.get().modelRepository().loadGraph(ID, Rack.class, Graph.Options.DEFAULT)
                        .previous().get().free());
                return new Rack(ID, rack.free() + collected.previous().get().free(), rack.fills());
            });
            assertEquals(54, collected.commit().get().free());
        }).expectSuccessfulResult().expectNoErrors();
    }

    @Model(searchable = false)
    record Rack(@EntityId String rackId, int free, int fills) {
        @AssertLegal(afterHandler = true) void hasRoom() { if (free < 0) { throw new IllegalCommandException("full"); } }
        @AssertLegal(afterHandler = true) void hasCrate(Graph<Rack> rack, Fill update) {
            assertEquals(1, rack.children(Crate.class).size());
        }
        @Apply Rack count(Fill update) { return new Rack(rackId, free, fills + 1); }
        @Apply Rack recount(Recount update, Crate crate) { return new Rack(rackId, free, crate.size()); }
        Rack take(int size) { return new Rack(rackId, free - size, fills); }
    }
    @Model(searchable = false) record Crate(@EntityId String crateId, @Parent(Rack.class) String rackId, int size) {}
    record PlaceRack(String rackId, int free) { @Apply Rack apply() { return new Rack(rackId, free, 0); } }
    record Fill(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), crate.size() + size); }
        @Apply Rack apply(Rack rack) { return rack.take(size); }
    }
    record Recount(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), size); }
        @Apply Rack apply(Rack rack) { return rack.take(-1); }
    }

    private static int size(Fluxzero fc) {
        fc.cache().clear();
        return Fluxzero.loadModel(ID, Limited.class).mapIfPresent(limited -> limited.get().size()).orElse(0);
    }

    @Model(searchable = false)
    record Limited(@EntityId String itemId, int size) {
        @AssertLegal void check() { if (size > 9) { throw new IllegalCommandException("too large"); } }
    }

    /** Without registered Models, only the Graph tells in which type of Model the added member is. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anInterceptorCanAddAMemberToAnotherModelOfTheSameType(boolean async, boolean registered) {
        TestFixture fixture = registered ? fixture(async) : async ? TestFixture.createAsync() : TestFixture.create();
        fixture.whenExecuting(fc -> {
            Fluxzero.assertAndApply(new CreateEs(ID));
            Fluxzero.assertAndApply(new CreateEs("other"));
            Fluxzero.loadModel(ID, EsItem.class).assertAndApply(new AddPartToBoth(ID, "other", "part"));
            assertEquals(List.of(new Part("part")), Fluxzero.loadModel(ID, EsItem.class).get().parts());
            assertEquals(List.of(new Part("part")), Fluxzero.loadModel("other", EsItem.class).get().parts());
        }).expectSuccessfulResult().expectNoErrors();
    }

    private static List<String> names(String... ids) {
        return Stream.of(ids).map(id -> Fluxzero.loadModel(id, EsItem.class).get().name()).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberUpdateCanReadAnotherModel(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new CreateNote("note", ID, "text"))
                .whenExecuting(fc -> {
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
                    item.apply(new AddNotedPart(ID, "a", "note"));
                    item.assertAndApply(new AddNotedPart(ID, "b", "note"));
                    item.stageChanges().apply(new AddNotedPart(ID, "c", "note")).commit();
                    item.apply(new ChangeNotedPart(ID, "b", "note"));
                    assertEquals(List.of(new Part("a", "text"), new Part("b", "text+text"), new Part("c", "text")),
                                 stored(fc, EsItem.class).parts());
                    assertThrows(IllegalCommandException.class,
                                 () -> item.apply(new ChangeNotedPart(ID, "missing", "note")));
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMessageChangesOneModel(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new CreateEs("other"))
                .whenExecuting(fc -> {
                    Message rename = new Message(new RenameEs(ID, "renamed"));
                    Fluxzero.loadModel(ID, EsItem.class).apply(rename).apply(rename);
                    Graph<EsItem> other = Fluxzero.loadModel("other", EsItem.class);
                    assertThrows(IllegalStateException.class, () -> other.apply(rename));
                    assertThrows(IllegalStateException.class, () -> other.assertAndApply(rename));
                    assertEquals("new", Fluxzero.loadModel("other", EsItem.class).get().name());
                    assertEquals("renamed", other.apply(rename.<Object>getPayload()).get().name());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectOnlyEvents(new RenameEs(ID, "renamed"), new RenameEs(ID, "renamed"));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void rename(Graph<? extends Item> item, String id) {
        ((Graph) item).update(value -> value instanceof DocItem ? new DocItem(id, "x", List.of()) : new EsItem(id, "x", List.of()));
    }

    /** Nothing could be stored, so none of these calls may look successful. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChangeThatCannotBeStoredIsRefused(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
                    try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                        for (UnaryOperator<Graph<EsItem>> change : List.<UnaryOperator<Graph<EsItem>>>of(
                                g -> g.apply(new RenameEs(ID, "x")), g -> g.assertAndApply(new RenameEs(ID, "x")),
                                g -> g.update(value -> value), Graph::delete)) {
                            // This thread belongs to no application.
                            assertEquals(IllegalStateException.class, executor.submit(() -> assertThrows(
                                    IllegalStateException.class, () -> change.apply(item))).get().getClass());
                        }
                    }
                    Graph<Object> missing = Fluxzero.loadModel("missing");
                    assertThrows(IllegalStateException.class, () -> missing.apply(new CreateEs("missing")));
                    assertThrows(IllegalStateException.class, () -> missing.assertAndApply(new CreateEs("missing")));
                    assertThrows(IllegalStateException.class, () -> missing.update(value -> new EsItem("missing", "x", List.of())));
                    assertThrows(IllegalStateException.class, missing::stageChanges);
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    /** A loaded Model shows the state in which it was loaded, also if it is first used after a change. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aLoadedModelKeepsItsValue(boolean async, boolean document) {
        List<Object> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        Object handler = new Object() {
            @HandleEvent void handle(Look event) {
                Graph<? extends Item> before = Fluxzero.loadModel(ID, type(document));
                Graph<? extends Item> missing = Fluxzero.loadModel("missing", type(document));
                Fluxzero.assertAndApply(document ? new RenameDoc(ID, "changed") : new RenameEs(ID, "changed"));
                Fluxzero.assertAndApply(document ? new CreateDoc("missing") : new CreateEs("missing"));
                seen.add(before.get().name());
                seen.add(missing.isEmpty());
            }
        };
        fixture(async).registerHandlers(handler).givenCommands(document ? new CreateDoc(ID) : new CreateEs(ID))
                .whenExecuting(fc -> Fluxzero.publishEvent(new Look()))
                .expectNoErrors().expectThat(fc -> assertEquals(List.of("new", true), seen));
    }

    record Look() {}

    static Stream<Arguments> updatesOfSelectedAccounts() {
        return Stream.of(Arguments.of(new Collect("second"), false), Arguments.of(new CollectOf("second"), true),
                         Arguments.of(new Reward(5), true), Arguments.of(new CollectFrom("first", "second"), false),
                         Arguments.of(new CollectByAlias("4"), false), Arguments.of(new CollectOrReward(), true),
                         Arguments.of(new WeighCoin("second", "coin"), true), Arguments.of(new WeighCoin(null, "coin"), true),
                         Arguments.of(new WeighCoin("first", "coin"), false), Arguments.of(new PourCoin("second", "coin", "second"), true),
                         Arguments.of(new PourCoin(null, "coin", "second"), true), Arguments.of(new PourCoin("first", "coin", "second"), false),
                         Arguments.of(new CollectInto("second", "second"), true), Arguments.of(new CollectInto("first", "second"), false),
                         Arguments.of(new CheckCoin("first", "coin", "second"), false));
    }

    /** By default an alias selects no Model to change, but replaying the event does look at it. */
    @Test
    void anOlderRuntimeCanReadAnUpdateOfTheAliasThroughAGraph() {
        TestFixture.createAsync(DefaultFluxzero.builder(), new WithoutOutcomesClient())
                .registerHandlers(Tip.class).givenCommands(new LeaveTip("tip", 4, "4"))
                .whenApplying(fc -> {
                    Fluxzero.loadModel("tip", Tip.class).assertAndApply(new ChangeCode("5"));
                    fc.cache().clear();
                    return Fluxzero.loadModel("tip", Tip.class).get().code();
                }).expectResult("5");
    }

    /** Without the stored result, a rebuild selects the Models again, and it does not know which one the Graph was. */
    @ParameterizedTest
    @MethodSource("updatesOfSelectedAccounts")
    void anUpdateIsRefusedIfAnOlderRuntimeCouldNotReadItBack(Object update, boolean refused) {
        for (boolean older : new boolean[]{true, false}) {
            TestFixture fixture = TestFixture.createAsync(DefaultFluxzero.builder().replacePropertySource(
                            source -> new SimplePropertySource(Map.of("fluxzero.model.aliasTargets", "true"))),
                    older ? new WithoutOutcomesClient() : LocalClient.newInstance(null));
            fixture.registerHandlers(Purse.class, Tip.class)
                    .givenCommands(new OpenPurse("first", 1), new OpenPurse("second", 4), new LeaveTip("tip", 4, "4"))
                    .whenExecuting(fc -> Fluxzero.loadModel("first", Purse.class).assertAndApply(update));
            Purse stored = fixture.getFluxzero().apply(fc -> {
                fc.cache().clear();
                return Fluxzero.loadModel("first", Purse.class).get();
            });
            if (update instanceof WeighCoin || update instanceof PourCoin || update instanceof CheckCoin) {
                assertEquals(older && refused ? 0 : update instanceof WeighCoin ? 1 : 4, stored.coin().weight());
                continue;
            }
            assertEquals(older && refused ? update instanceof CollectOrReward ? 2 : 1 : update instanceof Reward ? 6 : 5,
                         stored.balance());
        }
    }

    @Model(searchable = false)
    record Purse(@EntityId String purseId, int balance, @Member Coin coin) {
        Purse(String purseId, int balance) { this(purseId, balance, new Coin("coin", 0)); }
        @Apply Purse collect(CollectOf update, @Association("from") Purse other) { return plus(other.balance()); }
        @Apply Purse collect(CollectInto update, @Association("from") Purse other) { return plus(other.balance()); }
        Purse plus(int amount) { return new Purse(purseId, balance + amount); }
    }
    record Coin(@EntityId String coinId, int weight) {
        @Apply Coin apply(WeighCoin update, Purse purse) { return new Coin(coinId, purse.balance()); }
        @AssertLegal void check(CheckCoin update, @Association("from") Purse other) {}
        @Apply Coin apply(CheckCoin update, Purse purse) { return new Coin(coinId, 4 * purse.balance()); }
        @Apply Coin apply(PourCoin update, @Association("from") Purse other) { return new Coin(coinId, other.balance()); }
    }
    record WeighCoin(String purseId, String coinId) {}
    record PourCoin(String purseId, String coinId, String from) {}
    record CheckCoin(String purseId, String coinId, String from) {}
    record CollectInto(String purseId, String from) {}
    @Model(searchable = false) record Tip(@EntityId String tipId, int amount, @Alias String code) {}
    record LeaveTip(String tipId, int amount, String code) { @Apply Tip apply() { return new Tip(tipId, amount, code); } }
    record ChangeCode(String code) { @Apply Tip apply(Tip tip) { return new Tip(tip.tipId(), tip.amount(), code); } }
    record CollectByAlias(String code) { @Apply Purse apply(Purse purse, Tip tip) { return purse.plus(tip.amount()); } }
    /** Only after a conflict it adds an update that cannot be read back. */
    record CollectOrReward() {
        @InterceptApply Object intercept(Purse purse) {
            return purse.balance() == 1 ? new Interrupted() : new Reward(5 - purse.balance());
        }
    }
    record Interrupted() {
        @Apply Purse apply(Purse purse) {
            Fluxzero fluxzero = Fluxzero.get();
            java.util.concurrent.CompletableFuture.runAsync(() -> fluxzero.execute(
                    fc -> Fluxzero.assertAndApply(new SetBalance("first", 2)))).join();
            return purse.plus(100);
        }
    }
    record SetBalance(String purseId, int balance) { @Apply Purse apply(Purse purse) { return new Purse(purseId, balance); } }
    record OpenPurse(String purseId, int balance) { @Apply Purse apply() { return new Purse(purseId, balance); } }
    record Collect(String purseId) {
        @Apply Purse apply(Purse purse) { return purse.plus(Fluxzero.loadModel(purseId, Purse.class).get().balance()); }
    }
    record CollectOf(String from) {}
    record CollectFrom(String purseId, String from) {
        @Apply Purse apply(Purse purse, @Association("from") Purse other) { return purse.plus(other.balance()); }
    }
    record Reward(int amount) { @Apply List<Purse> apply(Purse purse) { return List.of(purse.plus(amount)); } }

    record RenameBoth(String itemId, String otherId, String name) {
        @InterceptApply List<?> intercept() {
            return List.of(new RenameEs(itemId, name), otherId.startsWith("associated:")
                    ? new RenameTarget(otherId.substring(11), name) : new RenameEs(otherId, name));
        }
    }

    record RenameTarget(String targetId, String name) {
        @Apply EsItem apply(@Association("targetId") EsItem item) {
            return new EsItem(item.itemId(), name, item.parts());
        }
    }

    record AddPartToBoth(String itemId, String otherId, String partId) {
        @InterceptApply List<?> intercept() {
            return List.of(new AddEsPart(itemId, partId), new AddEsPart(otherId, partId));
        }
    }

    /** Code from before writes were stored directly still passes the changed Graph on. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphWithoutUnstoredChangesCanBeCommittedAgain(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    UnaryOperator<EsItem> mark = item -> new EsItem(ID, item.name() + "!", List.of());
                    Fluxzero.assertAndApply(Fluxzero.loadModel(ID, EsItem.class).update(mark));
                    Fluxzero.assertAndApplyAsync(Fluxzero.loadModel(ID, EsItem.class).update(mark)).join();
                    assertEquals("new!!", stored(fc, EsItem.class).name());
                    Fluxzero.assertAndApply(Fluxzero.loadModel(ID, EsItem.class).delete());
                    assertNull(stored(fc, EsItem.class));
                    assertEquals(4, fc.eventStore().getEvents(ID).count());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @CsvSource({"false,event-update", "false,event-apply", "true,event-update", "true,event-apply"})
    void aWriteInAnEventHandlerChangesTheCurrentModel(boolean async, String name) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameEs(ID, name))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(name + "!!", stored(fc, EsItem.class).name()));
    }

    /** Rules and interceptors that run outside a commit of a Model compute as well. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rulesAndInterceptorsOfAnAggregateOnlyCompute(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .givenAppliedEvents("legacy", Legacy.class, new CreateLegacy())
                .whenExecuting(fc -> {
                    Fluxzero.loadAggregate("legacy", Legacy.class).assertLegal(new CheckedLegacyUpdate());
                    Fluxzero.loadAggregate("legacy", Legacy.class).assertAndApply(new CheckedLegacyUpdate());
                    Fluxzero.loadAggregate("legacy", Legacy.class).assertAndApply(new InterceptedLegacyUpdate());
                    Fluxzero.loadAggregate("legacy", Legacy.class).assertLegal(new LazilyInterceptedLegacyUpdate());
                    Fluxzero.loadAggregate("legacy", Legacy.class).assertAndApply(new LazilyInterceptedLegacyUpdate());
                    Fluxzero.loadModel(ID, EsItem.class).assertLegal(new CheckedRename(ID));
                    assertEquals("new", stored(fc, EsItem.class).name());
                    assertEquals(1, fc.eventStore().getEvents(ID).count());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFilteredViewStoresItsChanges(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new CreateNote("note", ID, "keep"), new CreateNote("other", ID, "no"))
                .whenExecuting(fc -> {
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class)
                            .filterBranches(graph -> graph.get() instanceof Note note && note.text().equals("keep"))
                            .withContext("context");
                    Graph<Note> note = item.children(Note.class).getFirst();
                    item.update(current -> new EsItem(ID, "changed", List.of()));
                    assertEquals("changed", stored(fc, EsItem.class).name());
                    // The filter does not keep this value.
                    note.update(current -> new Note("note", ID, "changed"));
                    assertEquals("changed", Fluxzero.loadModel("note", Note.class).get().text());
                    // Whether a Model exists does not depend on the value that a view shows.
                    Fluxzero.loadModel("note", Note.class).filterNodes(graph -> false)
                            .update(current -> new Note("note", ID, current.text() + " again"));
                    assertEquals("changed again", Fluxzero.loadModel("note", Note.class).get().text());
                    note.delete();
                    assertNull(Fluxzero.loadModel("note", Note.class).get());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    /** The function can run again on a later state, which would repeat or lose the other change. */
    @ParameterizedTest
    @EnumSource(FunctionPlace.class)
    void theFunctionOfAnUpdateCannotStoreOtherChanges(FunctionPlace place) {
        Map<String, Runnable> changes = new LinkedHashMap<>();
        changes.put("assertAndApply", () -> Fluxzero.assertAndApply(new RenameNote("note", "changed")));
        changes.put("async", () -> Fluxzero.assertAndApplyAsync(new RenameNote("note", "changed")));
        changes.put("all async", () -> Fluxzero.assertAndApplyAllAsync(List.of(new RenameNote("note", "changed"))));
        changes.put("own Model", () -> Fluxzero.assertAndApply(new RenameEs(ID, "other")));
        changes.put("graph update", () -> note().update(note -> new Note("note", ID, "changed")));
        changes.put("graph apply", () -> note().apply(new RenameNote("note", "changed")));
        changes.put("graph assertAndApply", () -> note().assertAndApply(new RenameNote("note", "changed")));
        changes.put("graph delete", () -> note().delete());
        changes.put("compareAndSet", () -> note().compareAndSet(new Note("note", ID, "changed")));
        changes.put("updateAndGet", () -> note().updateAndGet(Graph::delete, 0));
        changes.put("stageChanges", () -> note().stageChanges());
        fixture(false).givenCommands(new CreateEs(ID), new CreateNote("note", ID, "text")).whenExecuting(fc -> {
            changes.forEach((name, change) -> {
                IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> place.update(item -> {
                    change.run();
                    return new EsItem(ID, "changed", item.parts());
                }), name);
                assertTrue(refusal.getMessage().contains("Graph.update"), name + ": " + refusal.getMessage());
            });
            assertEquals("new", stored(fc, EsItem.class).name());
            assertEquals("text", note().get().text());
            // It can read, compute what an update would do, and check that.
            place.update(item -> {
                Fluxzero.assertLegal(new RenameEs(ID, "other"));
                return new EsItem(ID, note().get().text(), item.parts());
            });
            assertEquals("text", stored(fc, EsItem.class).name());
        }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @EnumSource(FunctionPlace.class)
    void aCommandThatIsHandledInAFunctionCannotStoreChanges(FunctionPlace place) {
        fixture(false).registerHandlers(new Object() {
            @LocalHandler @HandleCommand void handle(RenameLocally command) {
                note().update(note -> new Note("note", ID, command.text()));
            }
        }).givenCommands(new CreateEs(ID), new CreateNote("note", ID, "text"))
                .whenExecuting(fc -> place.update(item -> {
                    Fluxzero.sendCommandAndWait(new RenameLocally("note", "changed"));
                    return new EsItem(ID, "changed", item.parts());
                })).expectExceptionalResult(IllegalStateException.class)
                .expectThat(fc -> assertEquals("text", note().get().text()));
    }

    enum FunctionPlace {
        DIRECT {
            @Override void update(UnaryOperator<EsItem> function) { Fluxzero.loadModel(ID, EsItem.class).update(function); }
        },
        STAGED {
            @Override void update(UnaryOperator<EsItem> function) {
                Fluxzero.loadModel(ID, EsItem.class).stageChanges().update(function).commit();
            }
        },
        INTERCEPTOR {
            @Override void update(UnaryOperator<EsItem> function) { Fluxzero.assertAndApply(new UpdateByFunction(ID, function)); }
        };

        abstract void update(UnaryOperator<EsItem> function);
    }

    record RenameLocally(String noteId, String text) {}
    record UpdateByFunction(String itemId, UnaryOperator<EsItem> function) {
        @InterceptApply Graph<EsItem> intercept(Graph<EsItem> item) { return item.update(function); }
    }

    private static Graph<Note> note() { return Fluxzero.loadModel("note", Note.class); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFunctionOfAnUpdateHasTheMessageOfItsCaller(boolean async) {
        List<Object> seen = new CopyOnWriteArrayList<>();
        fixture(async).registerHandlers(new Object() {
            @HandleCommand void handle(WriteWithFunctions command) {
                for (FunctionPlace place : List.of(FunctionPlace.DIRECT, FunctionPlace.STAGED)) {
                    place.update(item -> {
                        seen.add(DeserializingMessage.getCurrent().getPayload());
                        return new EsItem(ID, "" + place, item.parts());
                    });
                }
            }
        }).givenCommands(new CreateEs(ID)).whenCommand(new WriteWithFunctions())
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(Set.of(new WriteWithFunctions()), Set.copyOf(seen)));
    }

    record WriteWithFunctions() {}

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aChangeCannotGiveAModelAnotherId(boolean async, boolean document) {
        fixture(async).givenCommands(document ? new CreateDoc(ID) : new CreateEs(ID))
                .whenExecuting(fc -> {
                    Graph<? extends Item> item = Fluxzero.loadModel(ID, type(document));
                    assertThrows(IllegalStateException.class, () -> rename(item, "other"));
                    assertThrows(IllegalStateException.class, () -> rename(item.stageChanges(), "other"));
                    assertThrows(NullPointerException.class, () -> item.apply((Object) null));
                    assertEquals("new", stored(fc, type(document)).name());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    /** Such a rule is about every update of its own Model, not about an update that has nothing to do with it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRuleWithoutParametersOnlyConcernsItsOwnModel(boolean async) {
        (async ? TestFixture.createAsync(Limited.class) : TestFixture.create(Limited.class)).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new CreateUnlimited("other"));
            assertEquals("other", Fluxzero.loadModel("other", Unlimited.class).get().otherId());
            Fluxzero.assertAndApply(new CreateLimited(ID));
            Fluxzero.loadModel(ID, Limited.class).apply(new Resize(10));
            assertEquals(10, size(fc));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new CreateLimited(ID)));
            // The rule also runs when the update finds the Model by another name.
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new CopySize("missing", ID)));
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadModel(ID, Limited.class).assertAndApply(new Resize(1)));
        }).expectSuccessfulResult().expectNoErrors();
    }

    /** The command that commits collected changes is their trigger, as it is for a change that is stored directly. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void collectedChangesHaveTheTriggerOfADirectChange(boolean async) {
        List<Object> handled = new CopyOnWriteArrayList<>();
        (async ? TestFixture.createAsync(new TriggerHandlers(handled)) : TestFixture.create(new TriggerHandlers(handled)))
                .givenCommands(new PlaceRack(ID, 3), new PlaceCrate("crate", ID))
                .whenCommand(new ResizeTwice("crate")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(new Resized("crate", 1), new Resized("crate", 2)), handled));
    }

    /** The other Model does not have to be stored before, or read by the update itself. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReturnedModelCanUseAnotherReturnedModel(boolean async) {
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlacePair("lid", "pot"));
            assertEquals(10, Fluxzero.loadModel("lid", Lid.class).get().size());
            fc.cache().clear();
            assertEquals(10, Fluxzero.loadModel("lid", Lid.class).get().size());
        }).expectSuccessfulResult().expectNoErrors();
    }

    private static <T extends Item> T stored(Fluxzero fluxzero, Class<T> type) {
        ((DefaultModelRepository) fluxzero.modelRepository()).invalidateModels(List.of(ID));
        return Fluxzero.loadModel(ID, type).get();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Class<Item> type(boolean document) {
        return (Class) (document ? DocItem.class : EsItem.class);
    }

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync(new Runner(), EsItem.class, DocItem.class, Note.class, DocNote.class)
                : TestFixture.create(new Runner(), EsItem.class, DocItem.class, Note.class, DocNote.class);
    }

    static class Runner {
        @HandleCommand
        String handle(Run run) { return perform(run); }

        @HandleEvent
        void on(RenameEs event) {
            Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
            if (event.name().equals("event-update")) {
                UnaryOperator<EsItem> mark = current -> new EsItem(ID, current.name() + "!", current.parts());
                assertEquals(event.name() + "!!", item.update(mark).update(mark).get().name());
            } else if (event.name().equals("event-apply")) {
                assertEquals(event.name() + "!", item.apply(new RenameEs(ID, event.name() + "!")).get().name());
                assertEquals(event.name() + "!!", item.assertAndApply(new RenameEs(ID, event.name() + "!!")).get().name());
            }
            // Other loads show the state right after the event.
            assertEquals(event.name(), Fluxzero.loadModel(ID, EsItem.class).get().name());
        }

        @HandleCommand
        void handle(WriteAndFail command) {
            Fluxzero.loadModel(ID, EsItem.class).update(item -> new EsItem(ID, "changed", List.of()));
            throw new IllegalCommandException("after the write");
        }
    }

    record Run(boolean document, Write write) {}

    record WriteAndFail() {}

    interface Item {
        String name();

        List<Part> parts();
    }

    @Model(searchable = true)
    record Note(@EntityId String noteId, @Parent(EsItem.class) String itemId, String text) {}

    record CreateNote(String noteId, String itemId, String text) {
        @Apply Note apply() { return new Note(noteId, itemId, text); }
    }

    record RenameNote(String noteId, String text) {
        @Apply Note apply(Note note) { return new Note(noteId, note.itemId(), text); }
    }

    @Model(searchable = false)
    record EsItem(@EntityId String itemId, String name, @Member List<Part> parts) implements Item {
        @AssertLegal
        void free(RenameEs update) {
            if (update.name().equals("taken")) { throw new IllegalCommandException("taken name"); }
        }
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record DocItem(@EntityId String itemId, String name, @Member List<Part> parts) implements Item {}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record DocNote(@EntityId String noteId, @Parent(DocItem.class) String itemId, String text) {}

    record Part(@EntityId String partId, String text) {
        Part(String partId) { this(partId, null); }
    }

    record CreateEs(String itemId) {
        @Apply EsItem apply() { return new EsItem(itemId, "new", List.of()); }
    }

    record RenameEs(String itemId, @Size(max = 20) String name) {
        @AssertLegal void allowed() {
            if (name.equals("forbidden")) { throw new IllegalCommandException("forbidden name"); }
        }

        @Apply EsItem apply(EsItem item) { return new EsItem(item.itemId(), name, item.parts()); }
    }

    record AddEsPart(String itemId, String partId) {
        @Apply Part apply() { return new Part(partId); }
    }

    record AddNotedPart(String itemId, String partId, String noteId) {
        @Apply Part apply(Note note) { return new Part(partId, note.text()); }
    }

    record ChangeNotedPart(String itemId, String partId, String noteId) {
        @Apply Part apply(Part part, Note note) { return new Part(partId, part.text() + "+" + note.text()); }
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

    record ResizeTwice(String crateId) {}
    record TriggerHandlers(List<Object> handled) {
        @HandleCommand void handle(ResizeTwice command) {
            Graph<Crate> crate = Fluxzero.loadModel(command.crateId(), Crate.class);
            crate.apply(new Resized(command.crateId(), 1)).stageChanges().apply(new Resized(command.crateId(), 2)).commit();
        }
        @HandleEvent void handle(Resized event, @Trigger ResizeTwice trigger) { handled.add(event); }
    }
    record Resized(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), size); }
    }
    record PlaceCrate(String crateId, String rackId) { @Apply Crate apply() { return new Crate(crateId, rackId, 0); } }
    @Model(searchable = false) record Unlimited(@EntityId String otherId) {}
    record CreateUnlimited(String otherId) { @Apply Unlimited apply() { return new Unlimited(otherId); } }
    record CopySize(String from, String to) {
        @Apply Limited apply(@Association("from") @jakarta.annotation.Nullable Limited from, @Association("to") Limited to) {
            return new Limited(to.itemId(), from == null ? 0 : from.size());
        }
    }
    record Resize(int size) { @Apply Limited apply(Limited limited) { return new Limited(limited.itemId(), size); } }
    record CreateLimited(String itemId) { @Apply Limited apply() { return new Limited(itemId, 1); } }
    static void changeItem() {
        Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
        assertEquals("computed", item.update(current -> new EsItem(ID, "computed", List.of())).get().name());
        assertThrows(IllegalStateException.class, item::stageChanges);
    }
    @Aggregate
    record Legacy(@EntityId String legacyId) {}
    record CreateLegacy() { @Apply Legacy apply() { return new Legacy("legacy"); } }
    record CheckedLegacyUpdate() {
        @AssertLegal void check(Legacy legacy) { changeItem(); }

        @Apply Legacy apply(Legacy legacy) { return legacy; }
    }
    record InterceptedLegacyUpdate() {
        @InterceptApply Object intercept(Legacy legacy) {
            changeItem();
            return this;
        }

        @Apply Legacy apply(Legacy legacy) { return legacy; }
    }
    record LazilyInterceptedLegacyUpdate() {
        @InterceptApply Stream<?> intercept(Legacy legacy) {
            return Stream.of(this).peek(update -> changeItem());
        }

        @Apply Legacy apply(Legacy legacy) { return legacy; }
    }
    record CheckedRename(String itemId) {
        @AssertLegal void check(EsItem item) { changeItem(); }

        @Apply EsItem apply(EsItem item) { return item; }
    }
}
