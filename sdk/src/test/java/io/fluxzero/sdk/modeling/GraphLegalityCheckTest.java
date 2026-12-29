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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddBook;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddNote;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.AddShelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Book;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Note;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.RemoveShelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Rename;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.SetClosed;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.Shelf;
import io.fluxzero.sdk.modeling.ModelLegalityCheckTest.ShelfChange;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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

    Book book(String id) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(id, Book.class).get();
        });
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

    private static <T> Graph<T> staged(String id, Class<T> type) { return Fluxzero.loadGraph(id, type).stageChanges(); }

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
    void aGraphOfAnotherNamespaceIsCheckedOnItsOwnValue(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Graph<Book> other = Graphs.lazy(
                    "book", Book.class, fc.modelRepository().forNamespace("other"));
            assertNull(other.get());
            assertDoesNotThrow(() -> other.assertLegal(new AddBook("book", "open", 1)));
        }).expectSuccessfulResult().expectNoEvents();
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
}
