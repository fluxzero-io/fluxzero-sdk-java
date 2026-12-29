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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    static Stream<Arguments> writes() {
        List<Arguments> result = new ArrayList<>();
        for (boolean async : new boolean[]{false, true}) {
            for (boolean inHandler : new boolean[]{false, true}) {
                for (boolean document : new boolean[]{false, true}) {
                    for (Write write : Write.values()) { result.add(Arguments.of(async, inHandler, document, write)); }
                }
            }
        }
        return result.stream();
    }

    @ParameterizedTest(name = "async={0} inHandler={1} document={2} {3}")
    @MethodSource("writes")
    void everyWriteIsStored(boolean async, boolean inHandler, boolean document, Write write) {
        TestFixture fixture = fixture(async);
        if (write != Write.CREATE_BY_APPLY && write != Write.CREATE_BY_UPDATE) {
            fixture.givenCommands(document ? new CreateDoc(ID) : new CreateEs(ID));
        }
        Run run = new Run(document, write);
        (inHandler ? fixture.whenCommand(run) : fixture.whenExecuting(fc -> perform(run)))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    Item stored = stored(fc, type(document));
                    switch (write) {
                        case DELETE -> assertNull(stored);
                        case CREATE_BY_APPLY -> assertEquals("new", stored.name());
                        case MEMBER_APPLY -> assertEquals(List.of(new Part("part")), stored.parts());
                        default -> assertEquals("changed", stored.name());
                    }
                });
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
    void anUpdateThatDoesNotFitTheStateIsNotSilentlyIgnored(boolean async) {
        fixture(async).whenExecuting(fc -> {
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadModel(ID, EsItem.class).apply(new RenameEs(ID, "missing")));
            Fluxzero.loadModel(ID, EsItem.class).apply(new CreateEs(ID));
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadModel(ID, EsItem.class).apply(new CreateEs(ID)));
        }).expectSuccessfulResult().expectOnlyEvents(new CreateEs(ID));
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteInAHandlerThatFailsAfterwardsStaysStored(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new WriteAndFail())
                .expectExceptionalResult(IllegalCommandException.class)
                .expectThat(fc -> assertEquals("changed", stored(fc, EsItem.class).name()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterceptorComputesOnItsGraph(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameThroughInterceptor(ID))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals("intercepted", stored(fc, EsItem.class).name());
                    assertEquals(2, fc.eventStore().getEvents(ID).count());
                });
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
                    note.delete();
                    assertNull(Fluxzero.loadModel("note", Note.class).get());
                })
                .expectSuccessfulResult().expectNoErrors();
    }

    /** The cached parent is then older than its child, of which a document keeps no earlier version. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aParentCanBeDeletedAfterItsDocumentChildChanged(boolean async) {
        fixture(async).givenCommands(new CreateDoc(ID), new CreateDocNote("note", ID), new RenameDoc(ID, "text"),
                                     new CopyName("note"))
                .whenExecuting(fc -> Fluxzero.loadModel(ID, DocItem.class).delete())
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertNull(Fluxzero.loadModel("note", DocNote.class).get()));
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
                    try {
                        return graph.update(item -> new BoxItem("boxed", item.boxId(), "mine")).get().owner();
                    } catch (ModelCommitConflictException e) {
                        return "refused";
                    }
                })
                // What a rule stored is not stored twice.
                .expectResult(ruleStores ? "refused" : "mine")
                .expectThat(fc -> assertEquals(ruleStores ? "new+" : "new",
                                               Fluxzero.loadModel(ID, EsItem.class).get().name()));
    }

    /** The payload of such a change is the changed Graph, but the rule asks for its own Model. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRuleOfAParentChecksThatParentWhenAChildIsChangedThroughItsGraph(boolean delete) {
        for (String box : List.of("box", "closed")) {
            fixture(false).givenCommands(new CreateBox(box), new CreateItem("boxed", box))
                    .whenExecuting(fc -> {
                        Graph<BoxItem> item = Fluxzero.loadModel("boxed", BoxItem.class);
                        Runnable change = delete ? item::delete : () -> item.update(v -> new BoxItem("boxed", box, "changed"));
                        if (box.equals("closed")) { assertThrows(IllegalCommandException.class, change::run); }
                        else { change.run(); }
                    })
                    .expectSuccessfulResult().expectNoErrors();
        }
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

    /** The Graph selects the Model that is changed, so this update would otherwise be lost without a trace. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateThatOnlyChangesAModelOfAnotherTypeIsRefused(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    CreateNote update = new CreateNote("note", ID, "text");
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
                    assertThrows(IllegalArgumentException.class, () -> item.apply(update));
                    assertThrows(IllegalArgumentException.class, () -> item.assertAndApply(update));
                    assertThrows(IllegalArgumentException.class, () -> item.stageChanges().apply(update));
                    assertThrows(IllegalArgumentException.class, () -> item.assertLegal(update));
                    assertThrows(IllegalArgumentException.class, () -> item.stageChanges().assertLegal(update));
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    /** The added update selects its own Models, as it does when it is applied without a Graph. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterceptorCanAddAChangeOfAnotherModel(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenExecuting(fc -> {
                    Graph<EsItem> item = Fluxzero.loadModel(ID, EsItem.class);
                    item.assertLegal(new RenameWithNote(ID, "checked"));
                    item.assertAndApply(new RenameWithNote(ID, "stored"));
                    item.stageChanges().apply(new RenameWithNote(ID, "staged")).commit();
                    assertEquals("staged", stored(fc, EsItem.class).name());
                    assertNull(Fluxzero.loadModel("checked", Note.class).get());
                    assertEquals(new Note("stored", ID, "added"), Fluxzero.loadModel("stored", Note.class).get());
                    assertEquals(new Note("staged", ID, "added"), Fluxzero.loadModel("staged", Note.class).get());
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

    /** A rule of the Model without parameters does not name a Model of its own. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelWithARuleWithoutParametersCanBeChanged(boolean async) {
        (async ? TestFixture.createAsync(Limited.class) : TestFixture.create(Limited.class)).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new CreateLimited(ID));
            Graph<Limited> limited = Fluxzero.loadModel(ID, Limited.class).update(value -> new Limited(ID, 2));
            assertEquals(2, size(fc));
            limited.stageChanges().update(value -> new Limited(ID, 3)).commit();
            assertEquals(3, size(fc));
            Fluxzero.loadModel(ID, Limited.class).delete();
            assertEquals(0, size(fc));
        }).expectSuccessfulResult().expectNoErrors();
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

    /** An update that reaches a Model as a parent, or only in its result, runs the methods of that Model as well. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aChangedModelRunsItsOwnMethodsHoweverItWasReached(boolean async, boolean registered) {
        Object[] models = registered ? new Object[]{Rack.class, Crate.class} : new Object[0];
        (async ? TestFixture.createAsync(models) : TestFixture.create(models)).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlaceRack(ID, 9));
            Fluxzero.assertAndApply(new PlaceCrate("crate", ID));
            Fluxzero.assertAndApply(new Fill("crate", 3));
            Fluxzero.assertAndApply(new Weigh("crate"));
            assertEquals(new Rack(ID, 6, 1), rack(fc));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new Fill("crate", 7)));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new FillAll("crate", 7)));
            Fluxzero.assertAndApply(new FillAll("crate", 6));
            assertEquals(new Rack(ID, 0, 1), rack(fc));

            // Its own method can use the other Models of the update, as the update leaves them.
            Fluxzero.assertAndApply(new Recount("crate", 4));
            assertEquals(new Rack(ID, 1, 4), rack(fc));
        }).expectSuccessfulResult().expectNoErrors();
    }

    /** A result is compared with what the earlier updates of the same commit made of its Model. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultCanRestoreTheStoredValue(boolean async) {
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlaceRack(ID, 3));
            Fluxzero.assertAndApply(new PlaceCrate("crate", ID));
            Crate stored = Fluxzero.loadModel("crate", Crate.class).get();
            Fluxzero.assertAndApply(new InOneCommit(List.of(new Resized("crate", 2), new Replace(stored))));
            assertEquals(stored, Fluxzero.loadModel("crate", Crate.class).get());
        }).expectSuccessfulResult().expectNoErrors();
    }

    record InOneCommit(List<Object> updates) { @InterceptApply List<Object> split() { return updates; } }
    record Replace(Crate crate) { @Apply List<Crate> apply() { return List.of(crate); } }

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

    record ResizeTwice(String crateId) {}
    record TriggerHandlers(List<Object> handled) {
        @HandleCommand void handle(ResizeTwice command) {
            Graph<Crate> crate = Fluxzero.loadModel(command.crateId(), Crate.class);
            crate.apply(new Resized(command.crateId(), 1)).stageChanges().apply(new Resized(command.crateId(), 2)).commit();
        }
        @HandleEvent void handle(Resized event, @Trigger ResizeTwice trigger) { handled.add(event); }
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

    /** A function that reads the Graph on which it collects changes sees what that Graph showed at that point. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aStagedFunctionReadsItsOwnGraph(boolean async, boolean changedMeanwhile) {
        fixture(async).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PlaceRack(ID, 3));
            Fluxzero.assertAndApply(new PlaceCrate("a", ID));
            Fluxzero.assertAndApply(new PlaceCrate("b", ID));
            Fluxzero.assertAndApply(new Resized("a", 1));
            Fluxzero.assertAndApply(new Resized("b", 2));
            Graph<Rack> rack = Fluxzero.loadModel(ID, Rack.class).stageChanges();
            rack.update(value -> new Rack(ID, load(rack), value.fills()));
            rack.children(Crate.class).stream().filter(crate -> crate.id().equals("b")).findFirst().orElseThrow().delete();
            assertEquals(3, rack.get().free());
            if (changedMeanwhile) {
                CompletableFuture.runAsync(() -> fc.execute(f -> Fluxzero.assertAndApply(new Resized("a", 10)))).join();
            }
            assertEquals(changedMeanwhile ? 12 : 3, rack.commit().get().free());
            assertEquals(changedMeanwhile ? 12 : 3, rack(fc).free());
        }).expectSuccessfulResult().expectNoErrors();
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

    private static int load(Graph<Rack> rack) {
        return rack.children(Crate.class).stream().mapToInt(crate -> crate.get().size()).sum();
    }

    record Resized(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), size); }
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
    record PlaceCrate(String crateId, String rackId) { @Apply Crate apply() { return new Crate(crateId, rackId, 0); } }
    record Weigh(String crateId) { @Apply Crate apply(Crate crate, Rack rack) { return crate; } }
    record Fill(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), crate.size() + size); }
        @Apply Rack apply(Rack rack) { return rack.take(size); }
    }
    record Recount(String crateId, int size) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.rackId(), size); }
        @Apply Rack apply(Rack rack) { return rack.take(-1); }
    }
    record FillAll(String crateId, int size) {
        @Apply List<Object> apply(Graph<Crate> crate, Graph<Rack> rack) {
            return List.of(new Crate(crateId, crate.get().rackId(), crate.get().size() + size), rack.get().take(size));
        }
    }

    private static int size(Fluxzero fc) {
        fc.cache().clear();
        return Fluxzero.loadModel(ID, Limited.class).mapIfPresent(limited -> limited.get().size()).orElse(0);
    }

    @Model(searchable = false)
    record Limited(@EntityId String itemId, int size) {
        @AssertLegal void check() { if (size > 9) { throw new IllegalCommandException("too large"); } }
    }
    @Model(searchable = false) record Unlimited(@EntityId String otherId) {}
    record CreateUnlimited(String otherId) { @Apply Unlimited apply() { return new Unlimited(otherId); } }
    record CopySize(String from, String to) {
        @Apply Limited apply(@Association("from") @jakarta.annotation.Nullable Limited from, @Association("to") Limited to) {
            return new Limited(to.itemId(), from == null ? 0 : from.size());
        }
    }
    record Resize(int size) { @Apply Limited apply(Limited limited) { return new Limited(limited.itemId(), size); } }
    record CreateLimited(String itemId) { @Apply Limited apply() { return new Limited(itemId, 1); } }

    /** Whatever the names of its properties are, and whether it changes that Model by itself or through a further update. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anAddedUpdateSelectsItsOwnModel(boolean async, boolean registered) {
        var builder = DefaultFluxzero.builder().replacePropertySource(
                source -> new SimplePropertySource(Map.of("fluxzero.model.aliasTargets", "true")));
        Object[] handlers = registered ? new Object[]{Account.class} : new Object[0];
        (async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers)).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new OpenAccount("a", "first"));
            Fluxzero.assertAndApply(new OpenAccount("b", "second"));
            Fluxzero.loadModel("a", Account.class).assertAndApply(new Transfer("a", "b", 5));
            assertEquals(List.of(-5, 5), balances());
            Fluxzero.loadModel("a", Account.class).assertAndApply(new DepositTwice("a", "b"));
            assertEquals(List.of(-4, 8), balances());
            Fluxzero.loadModel("a", Account.class).assertAndApply(new DepositWithBonus("a", "b"));
            assertEquals(List.of(-3, 58), balances());
            Fluxzero.loadModel("a", Account.class).assertAndApply(new AddCards("a", "second"));
            assertEquals(List.of(new Card("own")), Fluxzero.loadModel("a", Account.class).get().cards());
            assertEquals(List.of(new Card("added")), Fluxzero.loadModel("b", Account.class).get().cards());
        }).expectSuccessfulResult().expectNoErrors();
    }

    private static List<Integer> balances() {
        return Stream.of("a", "b").map(id -> Fluxzero.loadModel(id, Account.class).get().balance()).toList();
    }

    @Model(searchable = false)
    record Account(@EntityId String accountId, @Alias String number, int balance, @Member List<Card> cards) {
        Account with(int added) { return new Account(accountId, number, balance + added, cards); }

        @Apply Account apply(Bonus bonus) { return with(50); }
    }
    record Card(@EntityId String cardId) {}
    record OpenAccount(String accountId, String number) {
        @Apply Account apply() { return new Account(accountId, number, 0, List.of()); }
    }
    record Bonus(String accountId) {}
    record Withdraw(String fromId, int amount) {
        @Apply Account apply(@Association("fromId") Account account) { return account.with(-amount); }
    }
    record Deposit(String toId, int amount) {
        @Apply Account apply(@Association("toId") Account account) { return account.with(amount); }
    }
    record Transfer(String fromId, String toId, int amount) {
        @InterceptApply List<?> intercept() { return List.of(new Withdraw(fromId, amount), new Deposit(toId, amount)); }
    }
    record Deposits(String accountId) {
        @InterceptApply List<?> intercept() { return List.of(new Deposit(accountId, 1), new Deposit(accountId, 2)); }
    }
    record DepositTwice(String accountId, String otherId) {
        @InterceptApply List<?> intercept() { return List.of(new Deposit(accountId, 1), new Deposits(otherId)); }
    }
    record DepositWithBonus(String accountId, String otherId) {
        @InterceptApply List<?> intercept() { return List.of(new Deposit(accountId, 1), new Bonus(otherId)); }
    }
    record AddCard(String accountId, String cardId) { @Apply Card apply() { return new Card(cardId); } }
    record AddCardByNumber(String number, String cardId) { @Apply Card apply() { return new Card(cardId); } }
    record AddCards(String accountId, String otherNumber) {
        @InterceptApply List<?> intercept() {
            return List.of(new AddCard(accountId, "own"), new AddCardByNumber(otherNumber, "added"));
        }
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

    record RenameWithNote(String itemId, String name) {
        @InterceptApply List<?> intercept() { return List.of(this, new CreateNote(name, itemId, "added")); }

        @Apply EsItem apply(EsItem item) { return new EsItem(item.itemId(), name, item.parts()); }
    }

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
    @ValueSource(booleans = {false, true})
    void aGraphOfAnOlderStateOnlyComputes(boolean async) {
        fixture(async).givenCommands(new CreateEs(ID), new RenameEs(ID, "second"))
                .whenExecuting(fc -> {
                    Graph<EsItem> previous = Fluxzero.loadModel(ID, EsItem.class).previous();
                    assertEquals("new", previous.get().name());
                    assertEquals("preview", previous.apply(new RenameEs(ID, "preview")).get().name());
                    assertEquals("preview", Fluxzero.loadModel(ID, EsItem.class).atStateIndex(previous.stateIndex())
                            .update(item -> new EsItem(ID, "preview", List.of())).get().name());
                    assertEquals("second", stored(fc, EsItem.class).name());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @CsvSource({"false,event-update", "false,event-apply", "true,event-update", "true,event-apply"})
    void aWriteInAnEventHandlerChangesTheCurrentModel(boolean async, String name) {
        fixture(async).givenCommands(new CreateEs(ID))
                .whenCommand(new RenameEs(ID, name))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(name + "!!", stored(fc, EsItem.class).name()));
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

    record CreateDocNote(String noteId, String itemId) {
        @Apply DocNote apply() { return new DocNote(noteId, itemId, "new"); }
    }

    record CopyName(String noteId) {
        @Apply DocNote apply(Graph<DocNote> note) {
            return new DocNote(noteId, note.get().itemId(), note.parent(DocItem.class).orElseThrow().get().name());
        }
    }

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

    record RenameThroughInterceptor(String itemId) {
        @InterceptApply
        Object intercept(Graph<EsItem> item) {
            assertEquals("preview", item.apply(new RenameEs(itemId, "preview")).get().name());
            return item.update(current -> new EsItem(itemId, "intercepted", current.parts()));
        }
    }
}
