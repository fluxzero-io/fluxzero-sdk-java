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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.validation.DefaultValidator;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import io.fluxzero.sdk.tracking.handling.validation.Validator;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link Fluxzero#assertLegal(Object)} refuses what sending the command refuses, and explicit updates have their
 * constraints checked once.
 */
class ModelLegalityCheckTest {
    static final IllegalCommandException CLOSED = new IllegalCommandException("Shelf is closed");
    static final IllegalCommandException FROZEN = new IllegalCommandException("Book is frozen");
    static final IllegalCommandException AFTER = new IllegalCommandException("Too many pages");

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

    void assertRefusedLikeSending(Object command, Class<? extends Throwable> error, String message) {
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(command))
                .<Throwable>expectExceptionalResult(e -> error.isInstance(e) && e.getMessage().contains(message))
                .expectNoEvents();
        fixture.whenCommand(command)
                .<Throwable>expectExceptionalResult(e -> error.isInstance(e) && e.getMessage().contains(message))
                .expectNoEvents();
    }

    Book book(String id) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(id, Book.class).get();
        });
    }

    // Fluxzero.assertLegal

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalRefusesAViolatedConstraint(boolean async) {
        fixture(async);
        assertRefusedLikeSending(new Rename("book", null), ValidationException.class, "title must not be null");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalRefusesAnUpdateOfAMissingModel(boolean async) {
        fixture(async);
        assertRefusedLikeSending(new Rename("missing", "title"),
                                 ModelErrors.notFound().getClass(), ModelErrors.notFound().getMessage());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalRefusesAnUpdateOfAMissingModelThatDeclaresTheApply(boolean async) {
        fixture(async, Book.class);
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new Tear("book"))).expectSuccessfulResult().expectNoEvents();
        assertRefusedLikeSending(new Tear("missing"),
                                 ModelErrors.notFound().getClass(), ModelErrors.notFound().getMessage());
        assertEquals(10, book("book").pages());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalRefusesACreateOfAnExistingModel(boolean async) {
        fixture(async);
        assertRefusedLikeSending(new AddBook("book", "open", 1),
                                 IllegalCommandException.class, Entity.ALREADY_EXISTS_EXCEPTION.getMessage());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalRefusesWhatOnlyTheResultReveals(boolean async) {
        fixture(async).givenCommands(new AddShelf("closed", true));
        // The parent of a new child and the new parent of a moved child are known only from the apply.
        assertRefusedLikeSending(new AddBook("other", "closed", 1), IllegalCommandException.class, CLOSED.getMessage());
        assertRefusedLikeSending(new Move("book", "closed"), IllegalCommandException.class, CLOSED.getMessage());
        assertRefusedLikeSending(new AddNote("note", "missing"), Exception.class,
                                 ModelErrors.parentNotFound(Book.class).getMessage());
        assertRefusedLikeSending(new RemoveShelf("open"), Exception.class,
                                 ModelErrors.parentDeletionBlocked(Shelf.class, Book.class).getMessage());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalKeepsTheErrorThatSendingGives(boolean async) {
        fixture(async).givenCommands(new AddShelf("closed", true));
        // The parent rule of a new child comes after the rules of the command, also when the command reads the parent.
        assertRefusedLikeSending(new AddCheckedBook("other", "closed"),
                                 IllegalCommandException.class, FROZEN.getMessage());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalFollowsEachPartOfASplitCommand(boolean async) {
        fixture(async);
        // The second part changes a Model that the first part creates.
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new AddTitled("new", "title")))
                .expectSuccessfulResult().expectNoEvents();
        assertNull(book("new"));
        assertRefusedLikeSending(new AddTwice("new"),
                                 IllegalCommandException.class, Entity.ALREADY_EXISTS_EXCEPTION.getMessage());
        fixture.whenCommand(new AddTitled("new", "title"))
                .expectSuccessfulResult();
        assertEquals("title", book("new").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalStoresAndPublishesNothing(boolean async) {
        fixture(async);
        for (Object command : List.of(new Rename("book", "changed"), new AddBook("new", "open", 1),
                                      new RemoveBook("book"), new Tear("book"))) {
            fixture.whenExecuting(fc -> Fluxzero.assertLegal(command)).expectSuccessfulResult()
                    .expectNoEvents().expectNoCommands();
        }
        assertEquals(new Book("book", "open", 10, "untitled"), book("book"));
        assertNull(book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalOfAStagedGraphStoresNothing(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
                    Graph<Book> loaded = Fluxzero.loadGraph("book", Book.class);
                    loaded.get();
                    Fluxzero.assertLegal(loaded.atStateIndex(loaded.stateIndex()).update(
                            book -> book.withTitle("changed")));
                })
                .expectSuccessfulResult().expectNoEvents();
        assertEquals("untitled", book("book").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalLeavesOutAfterHandlerRules(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new Extend("book", 1000)))
                .expectSuccessfulResult().expectNoEvents();
        fixture.whenCommand(new Extend("book", 1000)).expectExceptionalResult(AFTER);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalAcceptsWhatAnApplyDeclaresAcceptable(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Fluxzero.assertLegal(new PutBook("book", "open"));
            Fluxzero.assertLegal(new PutBook("new", "open"));
            Fluxzero.assertLegal(new Unchecked("missing"));
            Fluxzero.assertLegal(new RuleOnly("missing"));
        }).expectSuccessfulResult().expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckSeesTheActiveOperationAndLeavesItUnchanged(boolean async) {
        fixture(async);
        fixture.whenCommand(new Guarded("book", "missing")).<Throwable>expectExceptionalResult(
                e -> e.getMessage().equals(ModelErrors.notFound().getMessage())).expectNoEvents();
        // The guard previews two renames of the book that the first part creates and drops the preview.
        fixture.whenCommand(new AddGuarded("new")).expectSuccessfulResult();
        assertEquals(new Book("new", "open", 2, "untitled"), book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckOfANewChildSeesTheParentThatTheOperationChanged(boolean async) {
        for (boolean nested : List.of(false, true)) {
            fixture(async).givenCommands(new AddShelf("closed", true))
                    .whenCommand(new AddToChangedShelf("new", "closed", false, nested)).expectSuccessfulResult();
            fixture.getFluxzero().close();
            fixture(async).whenCommand(new AddToChangedShelf("new", "open", true, nested))
                    .expectExceptionalResult(CLOSED).expectNoEvents();
            fixture.getFluxzero().close();
        }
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
    void assertLegalPreparesNoSchedules(boolean async) {
        List<String> dispatched = new CopyOnWriteArrayList<>();
        fixture(async, DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
            dispatched.add(type + " " + message.getPayloadClass().getSimpleName());
            return message;
        }, MessageType.COMMAND, MessageType.SCHEDULE));
        fixture = fixture.spy();
        // A deadline method that fails refuses the check as it refuses the commit.
        for (Consumer<Object> entryPoint : List.<Consumer<Object>>of(Fluxzero::assertLegal, Fluxzero::assertAndApply)) {
            fixture.whenExecuting(fc -> entryPoint.accept(new AddLoan("other", null)))
                    .<Throwable>expectExceptionalResult(e -> e.getMessage().equals("Deadline evaluation failed"))
                    .expectNoEvents();
        }
        dispatched.clear();
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new AddLoan("loan", "secret")))
                .expectSuccessfulResult().expectNoEvents().expectNoSchedules();
        assertEquals(List.of(), dispatched);
        verifyNoInteractions(fixture.getFluxzero().client().getKeyValueClient());
        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(new AddLoan("loan", "secret")))
                .expectSuccessfulResult();
        assertEquals(List.of("COMMAND Remind", "SCHEDULE ScheduledCommand"), dispatched);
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void assertLegalUsesTheTimeOfACommit(boolean async) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        fixture(async).atFixedTime(now);
        Message late = new Message(new BeforeNoon("book"), Metadata.empty(), "late", now.minusSeconds(60));
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(late)).expectExceptionalResult(CLOSED);
        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(late)).expectExceptionalResult(CLOSED);
    }

    // Constraints of explicit updates

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitUpdatesAreValidated(boolean async) {
        fixture(async);
        Rename invalid = new Rename("book", null);
        List<Consumer<Object>> entryPoints = List.of(
                Fluxzero::assertAndApply,
                update -> Fluxzero.assertAndApply(update, Metadata.of("key", "value")),
                update -> Fluxzero.assertAndApplyAsync(update).join(),
                update -> Fluxzero.assertAndApplyAllAsync(List.of(update)).join(),
                update -> Fluxzero.loadGraph("book", Book.class).assertAndApply(update),
                update -> Fluxzero.loadGraph("book", Book.class).assertAndApply(update, Metadata.of("key", "value")));
        for (var entryPoint : entryPoints) {
            fixture.whenExecuting(fc -> entryPoint.accept(invalid))
                    .<Throwable>expectExceptionalResult(e -> io.fluxzero.common.ObjectUtils.unwrapException(e)
                            instanceof ValidationException).expectNoEvents();
        }
        assertEquals("untitled", book("book").title());
        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(new Rename("book", "title"))).expectSuccessfulResult();
        assertEquals("title", book("book").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void oneInvalidUpdateDoesNotStopIndependentUpdates(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> Fluxzero.assertAndApplyAllAsync(
                        List.of(new Rename("book", null), new AddBook("new", "open", 1))).join())
                .expectExceptionalResult();
        assertEquals("untitled", book("book").title());
        assertEquals(new Book("new", "open", 1, "untitled"), book("new"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aHandledCommandIsValidatedOnce(boolean async) {
        fixture(async, new Object() {
            @HandleCommand void handle(Edit command) {
                Fluxzero.assertLegal(command);
                switch (command.title()) {
                    case "graph" -> Fluxzero.loadGraph("book", Book.class).assertAndApply(command);
                    case "all" -> Fluxzero.assertAndApplyAllAsync(List.of(command)).join();
                    default -> Fluxzero.assertAndApply(command);
                }
            }
        });
        for (String title : List.of("direct", "graph", "all")) {
            validations.set(0);
            fixture.whenCommand(new Edit("book", title)).expectSuccessfulResult();
            assertEquals(title, book("book").title());
            assertEquals(1, validations.get(), title);
        }
        fixture.whenCommand(new Edit("book", null)).expectExceptionalResult(ValidationException.class);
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anotherPayloadInAHandlerIsValidated(boolean async) {
        fixture(async, new Object() {
            @HandleCommand void handle(EditAll command) {
                Fluxzero.assertAndApply(new Edit(command.bookId(), command.title()));
            }
            @HandleEvent void handle(Imported event) { Fluxzero.assertAndApply(event); }
        });
        fixture.whenCommand(new EditAll("book", null)).expectExceptionalResult(ValidationException.class);
        assertEquals(1, validations.get());
        // Events are not validated before they are handled.
        fixture.whenEvent(new Imported("book", null)).expectError(ValidationException.class);
        assertEquals("untitled", book("book").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void replayDoesNotValidate(boolean async) {
        fixture(async).whenCommand(new Edit("book", "title")).expectSuccessfulResult();
        validations.set(0);
        assertEquals("title", book("book").title());
        assertEquals(0, validations.get());
        // A stored event that no longer satisfies the constraints is still applied.
        fixture.whenExecuting(fc -> fc.executeStoredModelEvent(
                new Message(new Edit("book", null))).join()).expectSuccessfulResult();
        assertEquals(0, validations.get());
        assertNull(book("book").title());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void disabledPayloadValidationCoversExplicitUpdates(boolean async) {
        fixture(async, countingValidator(DefaultFluxzero.builder()).disablePayloadValidation());
        fixture.whenExecuting(fc -> {
            Fluxzero.assertLegal(new Edit("book", null));
            Fluxzero.assertAndApply(new Edit("book", null));
        }).expectSuccessfulResult();
        assertEquals(0, validations.get());
        assertNull(book("book").title());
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

    @Model(searchable = false)
    record Loan(@EntityId String loanId, String note) {
        @Deadline(delay = 10, timeUnit = TimeUnit.MINUTES) Remind remind() {
            if (note == null) { throw FROZEN; }
            return new Remind(loanId, note);
        }
    }

    record Remind(String loanId, @ProtectData String note) {}
    record AddLoan(String loanId, String note) { @Apply Loan apply() { return new Loan(loanId, note); } }
    record FillTitle(String bookId, String title) {
        @Apply Book apply(Book book) { return book.withTitle(Objects.requireNonNull(title)); }
    }
    record BeforeNoon(String bookId) {
        @AssertLegal void check(Instant now) {
            if (!now.isBefore(Instant.parse("2026-01-01T00:00:00Z"))) { throw CLOSED; }
        }
        @Apply Book apply(Book book) { return book; }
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
    record AddToChangedShelf(String bookId, String shelfId, boolean closed, boolean nested) {
        @InterceptApply List<Object> split() {
            AddBook add = new AddBook(bookId, shelfId, 1);
            return List.of(new SetClosed(shelfId, closed), nested ? new Checked("book", add) : add);
        }
    }
    record Checked(String bookId, AddBook add) {
        @AssertLegal void check() { Fluxzero.assertLegal(add); }
        @Apply Book apply(Book book) { return book.withPages(book.pages() + 1); }
    }
    record RemoveShelf(String shelfId) { @Apply Shelf apply(Shelf shelf) { return null; } }
    record AddBook(String bookId, String shelfId, int pages) implements ShelfChange {
        @Apply Book apply() { return new Book(bookId, shelfId, pages, "untitled"); }
    }
    record AddCheckedBook(String bookId, String shelfId) implements ShelfChange {
        @AssertLegal void check(Shelf shelf) { throw FROZEN; }
        @Apply Book apply() { return new Book(bookId, shelfId, 1, "untitled"); }
    }
    record PutBook(String bookId, String shelfId) {
        @Apply Book apply(@Nullable Book current) { return new Book(bookId, shelfId, 1, "put"); }
    }
    record Unchecked(String bookId) {
        @Apply(disableCompatibilityCheck = true) Book apply(Book book) { return book; }
    }
    record RuleOnly(String bookId) { @AssertLegal void check(Book book) { throw FROZEN; } }
    record RemoveBook(String bookId) { @Apply Book apply(Book book) { return null; } }
    record AddNote(String noteId, String bookId) { @Apply Note apply() { return new Note(noteId, bookId); } }
    record Move(String bookId, String shelfId) implements ShelfChange {
        @Apply Book apply(Book book) { return new Book(bookId, shelfId, book.pages(), book.title()); }
    }
    record Rename(String bookId, @NotNull String title) {
        @Apply Book apply(Book book) { return book.withTitle(title); }
    }
    record Edit(String bookId, @NotNull String title) { @Apply Book apply(Book book) { return book.withTitle(title); } }
    record EditAll(String bookId, String title) {}
    record Imported(String bookId, @NotNull String title) {
        @Apply Book apply(Book book) { return book.withTitle(title); }
    }
    record Tear(String bookId) {}
    record Retitle(String bookId, @NotNull String title) {}
    record Extend(String bookId, int pages) {
        @AssertLegal(afterHandler = true) void check(Book book) { if (book.pages() > 100) { throw AFTER; } }
        @Apply Book apply(Book book) { return book.withPages(book.pages() + pages); }
    }
    record AddTitled(String bookId, String title) {
        @InterceptApply List<Object> split() {
            return List.of(new AddBook(bookId, "open", 1), new Rename(bookId, title));
        }
    }
    record AddTwice(String bookId) {
        @InterceptApply List<Object> split() {
            return List.of(new AddBook(bookId, "open", 1), new AddBook(bookId, "open", 2));
        }
    }
    record RenameTwice(String bookId) {
        @InterceptApply List<Object> split() {
            return List.of(new Rename(bookId, "previewed"), new Rename(bookId, "again"));
        }
    }
    record AddGuarded(String bookId) {
        @InterceptApply List<Object> split() {
            return List.of(new AddBook(bookId, "open", 1), new Guarded(bookId, bookId));
        }
    }
    record Guarded(String bookId, String previewed) {
        @AssertLegal void check() {
            Fluxzero.assertLegal(new RenameTwice(previewed));
        }
        @Apply Book apply(Book book) { return book.withPages(book.pages() + 1); }
    }
}
