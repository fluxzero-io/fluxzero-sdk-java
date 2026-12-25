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
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Shelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Tear;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void seesTheChangesMadeInTheGraphAndLeavesThem(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> added = Fluxzero.loadGraph("new", Book.class).apply(new AddBook("new", "open", 1));
            added.assertLegal(new Rename("new", "title"));
            assertThrows(IllegalCommandException.class, () -> added.assertLegal(new AddBook("new", "open", 1)));
            assertEquals("untitled", added.get().title());

            Graph<Book> book = Fluxzero.loadGraph("book", Book.class);
            Graph<Book> applied = book.apply(new Rename("book", "applied"));
            applied.assertLegal(new RequireTitle("book", "applied"));
            Graph<Book> staged = book.update(value -> value.withTitle("staged"));
            staged.assertLegal(new RequireTitle("book", "staged"));
            assertThrows(IllegalCommandException.class, () -> staged.assertLegal(new RequireTitle("book", "untitled")));
            assertThrows(IllegalCommandException.class, () -> book.delete().assertLegal(new Rename("book", "title")));
            book.delete().assertLegal(new AddBook("book", "open", 1));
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
            Graph<Book> book = Fluxzero.loadGraph("book", Book.class).apply(new Rename("book", "local"));
            book.assertLegal(new Move("book", "open"));
            assertSame(ModelLegalityCheckTest.CLOSED, assertThrows(
                    IllegalCommandException.class, () -> book.assertLegal(new Move("book", "closed"))));
            Graph<Shelf> shelf = Fluxzero.loadGraph("open", Shelf.class).update(value -> new Shelf("open", false));
            assertEquals(ModelErrors.parentDeletionBlocked(Shelf.class, Book.class).getMessage(), assertThrows(
                    Exception.class, () -> shelf.assertLegal(new RemoveShelf("open"))).getMessage());
            Graph<Note> note = Fluxzero.loadGraph("note", Note.class).update(value -> new Note("note", "book"));
            note.assertLegal(new MoveNote("note", "book"));
            assertEquals(ModelErrors.parentNotFound(Book.class).getMessage(), assertThrows(
                    Exception.class, () -> note.assertLegal(new MoveNote("note", "missing"))).getMessage());
            // The children of a changed parent see that change.
            Graph<Book> child = Fluxzero.loadGraph("open", Shelf.class).update(value -> new Shelf("open", true))
                    .children(Book.class).getFirst();
            assertThrows(IllegalCommandException.class, () -> child.assertLegal(new OtherModelRule("book", "open")));
        }).expectSuccessfulResult().expectNoEvents();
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
