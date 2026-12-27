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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddBook;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddNote;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddShelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Book;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Extend;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Move;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Note;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.RemoveBook;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.RemoveShelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Rename;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.SetClosed;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Shelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.ShelfChange;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Tear;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** {@link Graph#assertLegal(Object)} refuses what {@link Graph#assertAndApply(Object)} refuses. */
class GraphLegalityCheckTest {
    static final IllegalCommandException REFUSED = new IllegalCommandException("Refused by the rule");

    TestFixture fixture;

    void fixture(boolean async, Object... handlers) {
        fixture = async ? TestFixture.createAsync(DefaultFluxzero.builder(), handlers) : TestFixture.create(handlers);
        fixture.givenCommands(new AddShelf("open", false), new AddShelf("closed", true),
                              new AddBook("book", "open", 10));
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    <T> void assertRefusedLikeCommitting(String id, Class<T> type, Object update) {
        fixture.whenExecuting(fc -> {
            Graph<T> graph = Fluxzero.loadGraph(id, type);
            Throwable checked = assertThrows(Throwable.class, () -> graph.assertLegal(update), update::toString);
            Throwable committed = assertThrows(Throwable.class, () -> graph.assertAndApply(update));
            assertEquals(committed.getClass(), checked.getClass());
            assertEquals(committed.getMessage(), checked.getMessage());
        }).expectSuccessfulResult().expectNoEvents();
    }

    Book book(String id) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(id, Book.class).get();
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void refusesWhatACommitRefuses(boolean async) {
        fixture(async, Book.class);
        assertRefusedLikeCommitting("missing", Book.class, new Rename("missing", "title"));
        assertRefusedLikeCommitting("missing", Book.class, new Tear("missing"));
        assertRefusedLikeCommitting("book", Book.class, new AddBook("book", "open", 1));
        assertRefusedLikeCommitting("book", Book.class, new Rename("book", null));
        assertRefusedLikeCommitting("new", Book.class, new AddBook("new", "closed", 1));
        assertRefusedLikeCommitting("book", Book.class, new Move("book", "closed"));
        assertRefusedLikeCommitting("note", Note.class, new AddNote("note", "missing"));
        assertRefusedLikeCommitting("open", Shelf.class, new RemoveShelf("open"));
    }

    /** Also if nothing in the update itself involves that Model, and for a Model that is not registered. */
    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void runsTheRulesOfTheModelOfTheGraph(boolean async, boolean registered) {
        fixture(async, registered ? new Object[]{Shelf.class, Book.class, Ruled.class} : new Object[0]);
        fixture.whenExecuting(fc -> {
            Graph<Shelf> shelf = Fluxzero.loadCurrentGraph("open", Shelf.class);
            Graph<Book> book = Fluxzero.loadGraph("book", Book.class);
            for (Object check : List.of(new CheckShelf(), new CheckShelfWithOwnRule())) {
                shelf.assertLegal(check);
                book.assertLegal(check);
                assertClosed(() -> Fluxzero.loadGraph("closed", Shelf.class).assertLegal(check));
                assertClosed(() -> shelf.stageChanges().update(value -> new Shelf("open", true)).assertLegal(check));
            }
            Fluxzero.assertAndApply(new CheckingInRule("book", "open", "closed"));
            Fluxzero.assertAndApply(new SetClosed("open", true));
            for (Object check : List.of(new CheckShelf(), new CheckShelfWithOwnRule())) {
                assertClosed(() -> shelf.current().assertLegal(check));
                assertClosed(() -> book.assertLegal(check)); // the rule of its parent
            }
            Fluxzero.assertAndApply(new AddRuled("ruled"));
            assertSame(REFUSED, assertThrows(IllegalCommandException.class, () ->
                    Fluxzero.loadGraph("ruled", Ruled.class).assertLegal(new CheckShelf())));
        }).expectSuccessfulResult();
    }

    static void assertClosed(Executable check) {
        assertSame(ModelLegalityCheckTest.CLOSED, assertThrows(IllegalCommandException.class, check));
    }

    record CheckShelf() implements ShelfChange {}
    record CheckShelfWithOwnRule() implements ShelfChange { @AssertLegal void check() {} }
    record CheckingInRule(String bookId, String openId, String closedId) {
        @AssertLegal void check() {
            Fluxzero.loadGraph(openId, Shelf.class).assertLegal(new CheckShelf());
            assertClosed(() -> Fluxzero.loadGraph(closedId, Shelf.class).assertLegal(new CheckShelf()));
        }
        @Apply Book apply(Book book) { return book; }
    }
    @Model(searchable = false) record Ruled(@EntityId String ruledId) {
        @AssertLegal void check(CheckShelf check) { throw REFUSED; }
    }
    record AddRuled(String ruledId) { @Apply Ruled apply() { return new Ruled(ruledId); } }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void runsRulesThatReadModels(boolean async) {
        fixture(async);
        assertRefusedLikeCommitting("book", Book.class, new ValueRule("book"));
        assertRefusedLikeCommitting("book", Book.class, new NullableRule("book"));
        assertRefusedLikeCommitting("book", Book.class, new GraphRule("book"));
        assertRefusedLikeCommitting("book", Book.class, new OtherModelRule("book", "closed"));
        fixture.whenExecuting(fc -> Fluxzero.loadGraph("book", Book.class).assertLegal(
                new OtherModelRule("book", "open"))).expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void acceptsWithoutStoringAnything(boolean async) {
        fixture(async, Book.class);
        fixture.whenExecuting(fc -> {
            Graph<Book> graph = Fluxzero.loadGraph("book", Book.class);
            assertSame(graph, graph.assertLegal(new Rename("book", "changed")));
            graph.assertLegal(new RemoveBook("book")).assertLegal(new Tear("book"));
            Fluxzero.loadGraph("new", Book.class).assertLegal(new AddBook("new", "open", 1));
            assertEquals("untitled", graph.get().title());
        }).expectSuccessfulResult().expectNoEvents().expectNoCommands();
        assertEquals(new Book("book", "open", 10, "untitled"), book("book"));
        assertNull(book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void leavesOutAfterHandlerRules(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> Fluxzero.loadGraph("book", Book.class).assertLegal(new Extend("book", 1000)))
                .expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void checksTheModelOfTheGraphInsteadOfTheIdInTheUpdate(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Fluxzero.loadGraph("book", Book.class).assertLegal(new Rename("missing", "title"));
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadGraph("missing", Book.class).assertLegal(new Rename("book", "title")));
        }).expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void seesTheCurrentStateLikeACommit(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> before = Fluxzero.loadGraph("book", Book.class);
            assertEquals("untitled", before.get().title());
            Fluxzero.assertAndApply(new Rename("book", "current"));
            before.assertLegal(new RequireTitle("book", "current"));
            Fluxzero.loadGraph("book", Book.class).previous().assertLegal(new RequireTitle("book", "current"));
            assertThrows(IllegalCommandException.class,
                         () -> before.assertLegal(new RequireTitle("book", "untitled")));
        }).expectSuccessfulResult();
    }

    private static <T> Graph<T> staged(String id, Class<T> type) { return Fluxzero.loadGraph(id, type).stageChanges(); }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void seesTheChangesMadeInTheGraphAndLeavesThem(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> added = staged("new", Book.class).apply(new AddBook("new", "open", 1));
            added.assertLegal(new Rename("new", "title"));
            assertThrows(IllegalCommandException.class, () -> added.assertLegal(new AddBook("new", "open", 1)));
            assertEquals("untitled", added.get().title());

            Graph<Book> book = Fluxzero.loadGraph("book", Book.class);
            Graph<Book> applied = staged("book", Book.class).apply(new Rename("book", "applied"));
            applied.assertLegal(new RequireTitle("book", "applied"));
            Graph<Book> staged = staged("book", Book.class).update(value -> value.withTitle("staged"));
            staged.assertLegal(new RequireTitle("book", "staged"));
            assertThrows(IllegalCommandException.class, () -> staged.assertLegal(new RequireTitle("book", "untitled")));
            assertThrows(IllegalCommandException.class, () -> staged("book", Book.class).delete()
                    .assertLegal(new Rename("book", "title")));
            staged("book", Book.class).delete().assertLegal(new AddBook("book", "open", 1));
            book.assertLegal(new RequireTitle("book", "untitled"));
        }).expectSuccessfulResult().expectNoEvents();
        assertEquals("untitled", book("book").title());
        assertNull(book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void refusesOnParentsAndChildrenOfAGraphWithChanges(boolean async) {
        fixture(async);
        fixture.givenCommands(new AddNote("note", "book"));
        fixture.whenExecuting(fc -> {
            Graph<Book> book = staged("book", Book.class).apply(new Rename("book", "local"));
            book.assertLegal(new Move("book", "open"));
            assertSame(ModelLegalityCheckTest.CLOSED, assertThrows(
                    IllegalCommandException.class, () -> book.assertLegal(new Move("book", "closed"))));
            Graph<Shelf> shelf = staged("open", Shelf.class).update(value -> new Shelf("open", false));
            assertEquals(ModelErrors.parentDeletionBlocked(Shelf.class, Book.class).getMessage(), assertThrows(
                    Exception.class, () -> shelf.assertLegal(new RemoveShelf("open"))).getMessage());
            Graph<Note> note = staged("note", Note.class).update(value -> new Note("note", "book"));
            note.assertLegal(new MoveNote("note", "book"));
            assertEquals(ModelErrors.parentNotFound(Book.class).getMessage(), assertThrows(
                    Exception.class, () -> note.assertLegal(new MoveNote("note", "missing"))).getMessage());
            // The children of a changed parent see that change.
            Graph<Book> child = staged("open", Shelf.class).update(value -> new Shelf("open", true))
                    .children(Book.class).getFirst();
            assertThrows(IllegalCommandException.class, () -> child.assertLegal(new OtherModelRule("book", "open")));
        }).expectSuccessfulResult().expectNoEvents();
    }

    /** Also in checks that need the result of the update: rules and constraints of the parents of a new Model. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theChangesMadeInTheGraphCountAsStoredForEveryCheck(boolean async) {
        fixture(async, Book.class);
        fixture.givenCommands(new AddBook("noted", "open", 1), new AddNote("note", "noted"),
                              new AddShelf("empty", false));
        fixture.whenExecuting(fc -> {
            for (Graph<Shelf> opened : List.of(
                    staged("closed", Shelf.class).update(value -> new Shelf("closed", false)),
                    staged("closed", Shelf.class).apply(new SetClosed("closed", false)))) {
                opened.assertLegal(new Restock("closed", "new"));
            }
            assertSame(ModelLegalityCheckTest.CLOSED, assertThrows(IllegalCommandException.class, () ->
                    staged("open", Shelf.class).apply(new SetClosed("open", true)).assertLegal(new Restock("open", "new"))));

            Graph<Book> added = staged("new", Book.class).apply(new AddBook("new", "open", 1));
            added.assertLegal(new Annotate("new", "other"));
            String notFound = ModelErrors.parentNotFound(Book.class).getMessage();
            assertEquals(notFound, assertThrows(Exception.class, () -> staged("book", Book.class).delete().assertLegal(
                    new Annotate("book", "other"))).getMessage());
            // The Note is stored, but its Book is only deleted in the Graph: that itself is not checked again.
            staged("noted", Book.class).delete().assertLegal(new LoadMissing("noted"));

            // A child that was moved in the Graph no longer protects its former parent, but its new parent.
            Graph<Book> moved = staged("book", Book.class).update(value -> new Book("book", "empty", 10, "untitled"));
            String blocked = ModelErrors.parentDeletionBlocked(Shelf.class, Book.class).getMessage();
            assertEquals(blocked, assertThrows(Exception.class, () -> moved.assertLegal(
                    new RemoveShelfOf("book", "empty"))).getMessage());
        }).expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleThatLoadsAModelDeletedInTheGraphDoesNotFindIt(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> book = Fluxzero.loadGraph("book", Book.class);
            for (Graph<Book> deleted : List.of(
                    staged("book", Book.class).delete(), staged("book", Book.class).update(value -> null),
                    staged("book", Book.class).apply(new RemoveBook("book")))) {
                deleted.assertLegal(new LoadMissing("book"));
                deleted.assertLegal(new LoadMissingInCheck("book"));
                deleted.assertLegal(new LoadMissingInResult("book"));
            }
            assertThrows(IllegalCommandException.class, () -> book.assertLegal(new LoadMissing("book")));
        }).expectSuccessfulResult().expectNoEvents();
    }

    /** The checks that an operation makes on a changed Graph do not change what the operation itself reads. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleCanCheckAGraphWithChanges(boolean async) {
        fixture(async);
        fixture.whenCommand(new CheckingChanges("book", "open", "closed")).expectSuccessfulResult();
        assertEquals(new Book("book", "open", 11, "untitled"), book("book"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aSpyingFixtureChecksTheSame(boolean async) {
        fixture(async);
        fixture.spy().whenExecuting(fc -> {
            Fluxzero.loadGraph("book", Book.class).assertLegal(new Rename("book", "title"));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.loadGraph("book", Book.class).assertLegal(
                    new AddBook("book", "open", 1)));
        }).expectSuccessfulResult();
    }

    /** An application can wrap Fluxzero in its own class, which does not know this check. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anImplementationWithoutThisCheckKeepsTheCheckOfTheValue(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Fluxzero wrapper = mock(Fluxzero.class, delegatesTo(fc));
            doReturn(null).when(wrapper).executeModelAssertions(any(), any());
            wrapper.execute(ignored -> {
                Graph<Book> graph = Fluxzero.loadGraph("book", Book.class);
                assertSame(graph, graph.assertLegal(new Rename("book", "title")));
            });
        }).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aCheckInsideAnOperationSeesItAndLeavesItUnchanged(boolean async) {
        for (boolean read : new boolean[]{false, true}) {
            fixture(async);
            fixture.whenCommand(new Previewing("book", "missing", read))
                    .<Throwable>expectExceptionalResult(e -> e.getMessage().equals(ModelErrors.notFound().getMessage()))
                    .expectNoEvents();
            fixture.whenCommand(new Previewing("book", "book", read)).expectSuccessfulResult();
            assertEquals(new Book("book", "open", 11, "untitled"), book("book"));
            fixture.getFluxzero().close();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anOperationDoesNotReadTheLocalValuesThatItsRuleChecked(boolean async) {
        for (String bookId : new String[]{"book", "other"}) {
            fixture(async);
            fixture.givenCommands(new AddBook("other", "open", 10));
            fixture.whenCommand(new ReadingLocalValue("book", bookId)).expectSuccessfulResult();
            assertEquals(new Book("book", "open", 11, "untitled"), book("book"));
            fixture.getFluxzero().close();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aLocalValueThatARuleCheckedIsNotTakenForTheStoredValue(boolean async) {
        // A new Model has the value that the rule tried: taken for a stored value, nothing would be created.
        fixture(async);
        fixture.whenCommand(new AddTried("new", "open")).expectSuccessfulResult().expectOnlyEvents(AddTried.class);
        assertEquals(new Book("new", "open", 1, "untitled"), book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRebuiltModelIsNotCheckedAgain(boolean async) {
        fixture(async);
        fixture.whenCommand(new CheckedInApply("book")).expectSuccessfulResult();
        fixture.givenCommands(new Rename("book", "later"));
        assertEquals(new Book("book", "open", 11, "later"), book("book"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAtomicUpdateCanCheckItsGraph(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> book = Fluxzero.loadGraph("book", Book.class);
            assertThrows(IllegalCommandException.class, () -> book.updateAndGet(
                    current -> current.assertLegal(new RequireTitle("book", "other")).delete()));
            book.updateAndGet(current -> {
                Graph<Book> changed = current.assertLegal(new RequireTitle("book", "untitled"))
                        .update(value -> value.withTitle("changed"));
                return changed.assertLegal(new RequireTitle("book", "changed"));
            });
        }).expectSuccessfulResult();
        assertEquals("changed", book("book").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void usesTheMetadataOfTheHandledMessage(boolean async) {
        fixture(async, new Object() {
            @HandleCommand void handle(CheckMetadata command) {
                Fluxzero.loadGraph("book", Book.class).assertLegal(new RequireMetadata("book"));
            }
        });
        fixture.whenCommand(new Message(new CheckMetadata(), Metadata.of("allowed", "true"))).expectSuccessfulResult();
        fixture.whenCommand(new CheckMetadata()).expectExceptionalResult(REFUSED);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void keepsTheErrorOfTheRule(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> graph = Fluxzero.loadGraph("book", Book.class);
            assertThrows(IOException.class, () -> graph.assertLegal(new CheckedError("book")));
            assertThrows(AssertionError.class, () -> graph.assertLegal(new FailingRule("book")));
        }).expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aGraphOfAnotherNamespaceIsCheckedOnItsOwnValue(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> other = Graphs.lazy(
                    "book", Book.class, fc.modelRepository().forNamespace("other"));
            assertNull(other.get());
            assertDoesNotThrow(() -> other.assertLegal(new AddBook("book", "open", 1)));
        }).expectSuccessfulResult().expectNoEvents();
    }

    record ValueRule(String bookId) {
        @AssertLegal void check(Book book) { throw REFUSED; }
        @Apply Book apply(Book book) { return book; }
    }
    record NullableRule(String bookId) {
        @AssertLegal void check(@Nullable Book book) { throw REFUSED; }
    }
    record GraphRule(String bookId) {
        @AssertLegal void check(Graph<Book> book) { throw REFUSED; }
    }
    record OtherModelRule(String bookId, String shelfId) {
        @AssertLegal void check(Shelf shelf) { if (shelf.closed()) { throw REFUSED; } }
        @Apply Book apply(Book book) { return book.withTitle("changed"); }
    }
    record MoveNote(String noteId, String bookId) {
        @Apply Note apply(Note note) { return new Note(noteId, bookId); }
    }
    record RequireTitle(String bookId, String title) {
        @AssertLegal void check(Book book) { if (!title.equals(book.title())) { throw new IllegalCommandException("Title is " + book.title() + " instead of " + title); } }
        @Apply Book apply(Book book) { return book; }
    }
    record Previewing(String bookId, String previewed, boolean read) {
        @AssertLegal void check() {
            Graph<Book> graph = Fluxzero.loadGraph(previewed, Book.class);
            if (read) { graph.get(); }
            graph.assertLegal(new Rename(previewed, "previewed"));
            graph.apply(new Rename(previewed, "local")).assertLegal(new RequireTitle(previewed, "local"));
            graph.delete().assertLegal(new AddBook(previewed, "open", 1));
        }
        @Apply Book apply(Book book) { return book.withPages(book.pages() + 1); }
    }
    record ReadingLocalValue(String bookId, String checked) {
        @AssertLegal void check() {
            Graph<Book> local = Fluxzero.loadGraph(checked, Book.class).apply(new Rename(checked, "local"));
            local.assertLegal(new LoadTitle("missing", checked, "local"));
        }
        @Apply Book apply(Book book) {
            String title = Fluxzero.loadGraph(checked, Book.class).get().title();
            return new Book(bookId, book.shelfId(), book.pages() + 1, title);
        }
    }
    record LoadTitle(String bookId, String loaded, String title) {
        @AssertLegal void check(Book book) {
            // The ID of the update does not exist: the Graph that is checked supplies the Book.
            if (!title.equals(book.title()) || !title.equals(Fluxzero.loadGraph(loaded, Book.class).get().title())) {
                throw REFUSED;
            }
        }
        @Apply Book apply(Book book) { return book; }
    }
    record AddTried(String id, String shelfId) {
        @AssertLegal void check() {
            Fluxzero.loadGraph(id, Book.class).apply(new AddBook(id, shelfId, 1)).assertLegal(new LoadOnly(id));
        }
        @Apply List<Book> apply() { return List.of(new Book(id, shelfId, 1, "untitled")); }
    }
    record LoadOnly(String loaded) { @AssertLegal void check() { Fluxzero.loadGraph(loaded, Book.class).get(); } }
    record CheckedInApply(String bookId) {
        @Apply Book apply(Graph<Book> book) {
            book.assertLegal(new RequireTitle(bookId, "untitled"));
            return book.get().withPages(book.get().pages() + 1);
        }
    }
    record Restock(String shelfId, String bookId) {
        @InterceptApply Object intercept() { return new Message(new AddBook(bookId, shelfId, 1)); }
    }
    record Annotate(String bookId, String noteId) {
        @InterceptApply Object intercept() { return new Message(new AddNote(noteId, bookId)); }
    }
    record RemoveShelfOf(String bookId, String shelfId) {
        @InterceptApply Object intercept() { return new Message(new RemoveShelf(shelfId)); }
    }
    record LoadMissing(String loaded) {
        @AssertLegal void check() { if (Fluxzero.loadGraph(loaded, Book.class).get() != null) { throw REFUSED; } }
    }
    record LoadMissingInCheck(String loaded) {
        @AssertLegal void check() { Fluxzero.assertLegal(new LoadMissing(loaded)); }
    }
    record LoadMissingInResult(String loaded) {
        @AssertLegal Object check() { return new LoadMissing(loaded); }
    }
    record CheckingChanges(String bookId, String openId, String closedId) {
        @AssertLegal void check() {
            Graph<Shelf> open = Fluxzero.loadGraph(openId, Shelf.class);
            Fluxzero.loadGraph(closedId, Shelf.class).update(value -> new Shelf(closedId, false))
                    .assertLegal(new Restock(closedId, "new"));
            assertThrows(IllegalCommandException.class, () -> open.update(value -> new Shelf(openId, true))
                    .assertLegal(new Restock(openId, "new")));
            Fluxzero.loadGraph(bookId, Book.class).delete().assertLegal(new LoadMissing(bookId))
                    .assertLegal(new LoadMissingInCheck(bookId));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertLegal(new LoadMissing(bookId)));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertLegal(new Restock(closedId, "new")));
        }
        @Apply Book apply(Book book) { return book.withPages(book.pages() + 1); }
    }
    record CheckMetadata() {}
    record RequireMetadata(String bookId) {
        @AssertLegal void check(Metadata metadata) { if (!metadata.containsKey("allowed")) { throw REFUSED; } }
    }
    record CheckedError(String bookId) {
        @AssertLegal void check(Book book) throws IOException { throw new IOException("Unavailable"); }
    }
    record FailingRule(String bookId) {
        @AssertLegal void check(Book book) { throw new AssertionError("Broken rule"); }
    }
}
