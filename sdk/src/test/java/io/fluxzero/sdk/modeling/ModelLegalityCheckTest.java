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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.validation.DefaultValidator;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import io.fluxzero.sdk.tracking.handling.validation.Validator;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * {@link Fluxzero#assertLegal(Object)} refuses what sending the command refuses, and explicit updates have their
 * constraints checked once.
 */
class ModelLegalityCheckTest {
    static final IllegalCommandException CLOSED = new IllegalCommandException("Shelf is closed");

    final AtomicInteger validations = new AtomicInteger();
    TestFixture fixture;

    TestFixture fixture(boolean async, Object... handlers) {
        return fixture(async, countingValidator(DefaultFluxzero.builder()), handlers);
    }

    TestFixture fixture(boolean async, FluxzeroBuilder builder, Object... handlers) {
        fixture = async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers);
        return givenBook(fixture);
    }

    TestFixture givenBook(TestFixture fixture) {
        fixture.givenCommands(new AddShelf("open", false), new AddBook("book", "open", 10));
        fixture.getFluxzero().execute(fc -> validations.set(0));
        return fixture;
    }

    /** Counts how often the payload of an {@link Edit} or {@link Retitle} is validated. */
    FluxzeroBuilder countingValidator(FluxzeroBuilder builder) {
        Validator delegate = DefaultValidator.createDefault();
        return builder.replaceValidator(ignored -> new Validator() {
            @Override public <T> Optional<ValidationException> checkValidity(T object, Class<?>... groups) {
                if (object instanceof Edit || object instanceof Retitle) { validations.incrementAndGet(); }
                return delegate.checkValidity(object, groups);
            }
        });
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    Book book(String id) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(id, Book.class).get();
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckAcceptsAModelThatTheCachedBoundaryPrecedes(boolean async) throws Exception {
        // Stub before the first command: that starts the cache tracker, which polls the same spy on its own thread.
        FluxzeroBuilder builder = countingValidator(DefaultFluxzero.builder());
        fixture = (async ? TestFixture.createAsync(builder) : TestFixture.create(builder)).spy();
        CountDownLatch polling = new CountDownLatch(1);
        doAnswer(invocation -> {
            TrackModelUpdates request = invocation.getArgument(0);
            if (request.getMaxWaitMillis() == 0) { return invocation.callRealMethod(); }
            polling.countDown();
            // Holds the cache at its boundary; the repository cancels this poll when the fixture closes.
            return new CompletableFuture<TrackModelUpdatesResult>();
        }).when(fixture.getFluxzero().client().getEventStoreClient()).trackModelUpdates(any());
        givenBook(fixture).givenCommands(new AddCard("first"));
        assertTrue(polling.await(5, TimeUnit.SECONDS));
        fixture.givenCommands(new AddCard("second"));
        fixture.whenCommand(new StampAfterCheck("first", "missing")).<Throwable>expectExceptionalResult(
                e -> e.getMessage().equals(ModelErrors.notFound().getMessage())).expectNoEvents();
        fixture.whenCommand(new StampAfterCheck("first", "second")).expectSuccessfulResult();
        fixture.whenExecuting(fc -> {
            assertEquals(1, Fluxzero.loadGraph("first", Card.class).get().stamps());
            assertEquals(0, Fluxzero.loadGraph("second", Card.class).get().stamps());
        }).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckThatReadsItsPreviewDoesNotHideTheChangeOfTheOperation(boolean async) {
        // Guard and operation reach the same value: taken for the stored value, the operation would change nothing.
        for (String from : List.of("rule", "interceptor")) {
            fixture(async);
            fixture.whenCommand(new PreviewedTitles("book", "title", from)).expectSuccessfulResult()
                    .expectOnlyEvents(PreviewedTitles.class);
            assertEquals("title", book("book").title());
            assertEquals("title", book("copy-of-book").title());
            fixture.getFluxzero().close();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalFollowsEventDispatchInterceptors(boolean async) {
        fixture(async, DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) ->
                message.getPayload() instanceof AddBook add && add.pages() < 0 ? null
                : message.getPayload() instanceof FillTitle fill && fill.title() == null
                        ? message.withPayload(new FillTitle(fill.bookId(), "filled")) : message, MessageType.EVENT));
        for (Object command : List.of(new AddBook("book", "open", -1), new FillTitle("book", null))) {
            fixture.whenExecuting(fc -> Fluxzero.assertLegal(command)).expectSuccessfulResult().expectNoEvents();
        }
        assertEquals("untitled", book("book").title());
        fixture.whenCommand(new AddBook("book", "open", -1)).expectSuccessfulResult().expectNoEvents();
        fixture.whenCommand(new FillTitle("book", null)).expectSuccessfulResult();
        assertEquals("filled", book("book").title());
    }

    @ParameterizedTest @ValueSource(strings = {"direct", "async", "all"})
    void aPayloadFirstLocalCommandIsValidatedOnce(String variant) {
        // A regular message context would take the ordinary path, so this runs outside a fixture.
        Fluxzero fluxzero = countingValidator(DefaultFluxzero.builder())
                .registerUserProvider(new FixedUserProvider(new MockUser())).disableMessageCorrelation()
                .disableTrackingMetrics().disableShutdownHook().build(LocalClient.newInstance());
        try {
            List<Boolean> regularContext = new CopyOnWriteArrayList<>();
            fluxzero.registerHandlers(Book.class, new Object() {
                @LocalHandler @HandleCommand void handle(Retitle command) {
                    regularContext.add(DeserializingMessage.hasThreadLocalContext());
                    switch (variant) {
                        case "async" -> Fluxzero.assertAndApplyAsync(command).join();
                        case "all" -> Fluxzero.assertAndApplyAllAsync(List.of(command)).join();
                        default -> Fluxzero.assertAndApply(command);
                    }
                }
            });
            fluxzero.execute(fc -> {
                Fluxzero.assertAndApply(new AddBook("book", "open", 1));
                fc.commandGateway().sendAndWait(new Retitle("book", "title"));
                assertEquals("title", Fluxzero.loadModel("book", Book.class).get().title());
            });
            assertEquals(List.of(false), regularContext);
            assertEquals(1, validations.get());
        } finally {
            fluxzero.close();
        }
    }

    @Model(searchable = false)
    record Card(@EntityId String cardId, int stamps) {}
    record AddCard(String cardId) { @Apply Card apply() { return new Card(cardId, 0); } }
    record Stamp(String cardId) { @Apply Card apply(Card card) { return new Card(cardId, card.stamps() + 1); } }
    record StampAfterCheck(String cardId, String checked) {
        @AssertLegal void check() { Fluxzero.assertLegal(new Stamp(checked)); }
        @Apply Card apply(Card card) { return new Card(cardId, card.stamps() + 1); }
    }

    interface ShelfChange {}

    @Model(searchable = false)
    record Shelf(@EntityId String shelfId, boolean closed) {
        @AssertLegal(cascade = true, allowedClasses = ShelfChange.class)
        void assertOpen() { if (closed) { throw CLOSED; } }
    }

    @Model(searchable = false)
    record Book(@EntityId String bookId,
                @Parent(value = Shelf.class, preventParentDeletion = true) String shelfId, int pages, String title) {
        Book withTitle(String title) { return new Book(bookId, shelfId, pages, title); }
        Book withPages(int pages) { return new Book(bookId, shelfId, pages, title); }
        @Apply Book tear(Tear command) { return withPages(pages - 1); }
        @Apply Book retitle(Retitle command) { return withTitle(command.title()); }
    }

    @Model(searchable = false)
    record Note(@EntityId String noteId, @Parent(value = Book.class, required = true) String bookId) {}

    record FillTitle(String bookId, String title) {
        @Apply Book apply(Book book) { return book.withTitle(Objects.requireNonNull(title)); }
    }
    record ReadTitle(String readId) {
        @AssertLegal void check() { Fluxzero.loadGraph(readId, Book.class).get(); }
    }
    record PreviewTitle(String id, String title) {
        @InterceptApply List<Object> split() {
            return List.of(new Rename(id, title), new ReadTitle(id),
                           new AddBook("copy-of-" + id, "open", 1), new Rename("copy-of-" + id, title),
                           new ReadTitle("copy-of-" + id));
        }
    }
    record PreviewedTitles(String id, String title, String from) {
        void preview(String at) { if (from.equals(at)) { Fluxzero.assertLegal(new PreviewTitle(id, title)); } }
        @InterceptApply PreviewedTitles intercept() { preview("interceptor"); return this; }
        @AssertLegal void check() { preview("rule"); }
        @Apply List<Book> apply() {
            // Reads the loaded book, so that returning it is an update.
            Fluxzero.loadGraph(id, Book.class).get();
            return List.of(new Book(id, "open", 10, title), new Book("copy-of-" + id, "open", 1, title));
        }
    }

    record AddShelf(String shelfId, boolean closed) { @Apply Shelf apply() { return new Shelf(shelfId, closed); } }
    record SetClosed(String shelfId, boolean closed) {
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, closed); }
    }
    record RemoveShelf(String shelfId) { @Apply Shelf apply(Shelf shelf) { return null; } }
    record AddBook(String bookId, String shelfId, int pages) implements ShelfChange {
        @Apply Book apply() { return new Book(bookId, shelfId, pages, "untitled"); }
    }
    record AddNote(String noteId, String bookId) { @Apply Note apply() { return new Note(noteId, bookId); } }
    record Rename(String bookId, @NotNull String title) {
        @Apply Book apply(Book book) { return book.withTitle(title); }
    }
    record Edit(String bookId, @NotNull String title) { @Apply Book apply(Book book) { return book.withTitle(title); } }
    record Tear(String bookId) {}
    record Retitle(String bookId, @NotNull String title) {}
}
