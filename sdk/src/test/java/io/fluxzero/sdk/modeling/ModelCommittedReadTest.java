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

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.BlockingQueue;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.persisting.keyvalue.client.InMemoryKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Rules and applies decide on every Model that was committed before their command, also while the cache of the
 * changed Model still lags behind that commit.
 */
@Timeout(30)
class ModelCommittedReadTest {
    static final AtomicInteger checks = new AtomicInteger();

    final LaggingClient client = new LaggingClient();
    Map<String, String> properties = Map.of();
    ModelConflictPolicy conflictPolicy = ModelConflictPolicy.RETRY;
    TestFixture fixture;

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    /**
     * Commits the Card "first" and then holds the cache at that boundary, as if its tracker were slow. Every later
     * commit is missing at the boundary at which a command on "first" reads.
     */
    void holdCacheAfterFirst(boolean async) throws Exception {
        // The constructor is protected: only an asynchronous fixture has a factory method that takes a client.
        fixture = new TestFixture(DefaultFluxzero.builder().replacePropertySource(
                source -> new SimplePropertySource(properties)).configureModelConflictHandling(
                        conflictPolicy, DefaultModelConflictResolver.INSTANCE, 10), fluxzero -> List.of(), client, !async) {};
        fixture.givenCommands(new AddCard("first"));
        awaitCacheTracker();
        // The tracker only knows Models that were loaded after it started.
        assertRefused(new Refuse("first"));
    }

    /** Waits until the cache of one more instance has started, as the request that starts it is noted as well. */
    void awaitCacheTracker() throws Exception {
        assertTrue(client.polling.tryAcquire(5, TimeUnit.SECONDS));
    }

    /** Never answers the poll of the cache tracker, and notes the requests that evaluations make. */
    static class LaggingClient extends LocalClient {
        final List<String> requests = new CopyOnWriteArrayList<>();
        final Semaphore polling = new Semaphore(0);
        final BlockingQueue<List<String>> released = new LinkedBlockingQueue<>();
        volatile Runnable beforeCommit;
        volatile boolean unavailable;

        LaggingClient() { super(null); }

        @Override
        protected KeyValueClient createKeyValueClient() {
            return new InMemoryKeyValueStore() {
                @Override
                public CompletableFuture<Void> releaseProtectedValues(String owner, List<String> keys) {
                    return super.releaseProtectedValues(owner, keys).thenRun(() -> released.add(keys));
                }
            };
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            EventStoreClient result = mock(EventStoreClient.class, delegatesTo(storage));
            doAnswer(invocation -> {
                TrackModelUpdates request = invocation.getArgument(0);
                if (request.getMaxWaitMillis() == 0) {
                    requests.add("updates");
                    return unavailable ? CompletableFuture.failedFuture(new IllegalStateException("Unavailable"))
                            : storage.trackModelUpdates(request);
                }
                polling.release();
                // The repository cancels this poll when the fixture closes.
                return new CompletableFuture<TrackModelUpdatesResult>();
            }).when(result).trackModelUpdates(any());
            doAnswer(invocation -> {
                requests.add("events");
                return storage.getModelEvents(invocation.getArgument(0));
            }).when(result).getModelEvents(any());
            doAnswer(invocation -> {
                requests.add("graph");
                return storage.getModelGraph(invocation.getArgument(0));
            }).when(result).getModelGraph(any());
            doAnswer(invocation -> {
                Runnable action = beforeCommit;
                beforeCommit = null;
                if (action != null) { action.run(); }
                return storage.commitModels(invocation.getArgument(0));
            }).when(result).commitModels(any());
            return result;
        }
    }

    Fluxzero otherInstance() {
        return DefaultFluxzero.builder().disableShutdownHook().build(client);
    }

    int links(String cardId) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(cardId, Card.class).get().links();
        });
    }

    void assertRefused(Object command) {
        fixture.whenCommand(command).expectExceptionalResult(IllegalCommandException.class)
                .expectNoEventsLike(command.getClass());
    }

    /** Also if it found none in the state that the cache still showed. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aStagedFunctionSeesAJustCommittedChild(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddNote("note", "first"));
        fixture.whenExecuting(fc -> {
            Graph<Card> card = Fluxzero.loadModel("first", Card.class).stageChanges();
            card.update(value -> new Card("first", 5 + card.children(Note.class).size()));
            assertEquals(6, card.get().links());
            Fluxzero.assertAndApply(new AddNote("later", "first"));
            card.commit();
        }).expectSuccessfulResult();
        assertEquals(7, links("first"));
    }

    /** A document has no earlier state: the read at the cached boundary fails, and a rule can hide that failure. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleThatHidesAFailedReadSeesAJustCommittedDocument(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new PutDocument("document", 1));
        try (Fluxzero other = otherInstance()) {
            int version = 1;
            for (boolean nested : new boolean[]{false, true}) {
                for (boolean untyped : new boolean[]{false, true}) {
                    // Moves the cached boundary past the version that the other instance replaces.
                    fixture.givenCommands(new Link("first"));
                    int next = ++version;
                    other.apply(fc -> { Fluxzero.assertAndApply(new PutDocument("document", next)); return null; });
                    fixture.whenCommand(new LinkByHiddenRead("first", "document", next, untyped, nested))
                            .expectSuccessfulResult();
                }
            }
            fixture.whenCommand(new LinkByHiddenRead("first", "document", 1, false, false))
                    .expectExceptionalResult(IllegalCommandException.class);
            assertEquals(8, links("first"));
        }
    }

    /** What the first evaluation refused is not stored, and the repeated one that changes nothing does not need it either. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRepeatedUpdateReleasesTheProtectedValuesThatItDoesNotUse(boolean refusedAgain) throws Exception {
        properties = Map.of(ApplicationProperties.MANAGE_PROTECTED_DATA_LIFECYCLE_PROPERTY, "true");
        holdCacheAfterFirst(true);
        fixture.givenCommands(new AddCard("second"), new Link("second"));
        checks.set(0);
        var then = fixture.whenCommand(new CheckCode("first", "second", refusedAgain ? 2 : 1, "secret"));
        if (refusedAgain) { then.expectExceptionalResult(IllegalCommandException.class); } else { then.expectSuccessfulResult(); }
        assertEquals(2, checks.get());
        List<String> released = client.released.poll(5, TimeUnit.SECONDS);
        assertEquals(1, released.size());
        assertNull(client.getKeyValueClient().getValue(released.getFirst()));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitUpdatesAndChecksSeeAModelThatWasJustCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        LinkByRule update = new LinkByRule("first", "second");
        for (Consumer<Object> entryPoint : List.<Consumer<Object>>of(Fluxzero::assertLegal, Fluxzero::assertAndApply)) {
            fixture.whenExecuting(fc -> entryPoint.accept(update))
                    .expectExceptionalResult(IllegalCommandException.class);
        }
        fixture.givenCommands(new AddCard("second"));
        for (Consumer<Object> entryPoint : List.<Consumer<Object>>of(Fluxzero::assertLegal, Fluxzero::assertAndApply)) {
            fixture.whenExecuting(fc -> entryPoint.accept(update)).expectSuccessfulResult();
        }
        assertEquals(1, links("first"));
        fixture.whenExecuting(fc -> Fluxzero.loadModel("first", Card.class).stageChanges()
                .apply(new LinkToExisting("first", "second")).commit()).expectSuccessfulResult();
        assertEquals(2, links("first"));
        // An earlier state is only computed on.
        fixture.givenCommands(new Link("second")).whenExecuting(fc -> {
            Graph<Card> first = Fluxzero.loadModel("first", Card.class);
            assertEquals(2, first.get().links());
            assertEquals(1, first.atStateIndex(first.stateIndex()).apply(new CopyLinks("first", "second")).get().links());
        }).expectSuccessfulResult();
    }

    /** A command on a parent that children protect only verifies its cached value when it reads another Model. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckOfAProtectedParentSeesWhatAnotherInstanceChanged(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new PutShelf("shelf", 1), new AddBook("book", "shelf"));
        assertRefused(new RaiseShelfByCheck("shelf", 2));
        try (Fluxzero other = otherInstance()) {
            other.apply(fc -> { Fluxzero.assertAndApply(new PutShelf("shelf", 5)); return null; });
            awaitCacheTracker();
            client.requests.clear();
            fixture.whenCommand(new RaiseShelfByCheck("shelf", 5)).expectSuccessfulResult();
            assertEquals(0, Collections.frequency(client.requests, "updates"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void onlyARefusalThatReadAnotherModelAsksForMissedCommits(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        // A refusal on the state of the changed Model makes no request at all.
        expectChecksAndRequests(1, List.of(), new Refuse("first"));
        expectChecksAndRequests(1, List.of("events", "updates"), new LinkByRule("first", "missing"));
        fixture.givenCommands(new AddCard("other"));
        // Commits that the refusal does not depend on do not cause another evaluation.
        expectChecksAndRequests(1, List.of("events", "updates"), new LinkByRule("first", "missing"));
        expectChecksAndRequests(1, List.of(), new Refuse("first"));
        fixture.givenCommands(new AddCard("second"));
        expectChecksAndRequests(2, List.of("events", "updates", "events"), new LinkByRule("first", "second"));
        // An accepted command that reads another Model only makes that read.
        fixture.getFluxzero().apply(fc -> Fluxzero.sendCommandAndWait(new Link("first")));
        expectChecksAndRequests(1, List.of("events"), new LinkByRule("first", "second"));
    }

    /** Nothing is committed for such an update, so no conflict tells that it missed a commit. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anUpdateWithoutChangesIsEvaluatedAgainWhenItMissedACommit(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"), new CopyLinks("first", "second"));
        assertEquals(0, links("first"));
        assertRefused(new Refuse("first"));
        fixture.givenCommands(new Link("second"));
        fixture.whenCommand(new CopyLinks("first", "second")).expectSuccessfulResult();
        assertEquals(1, links("first"));
        assertRefused(new Refuse("first"));
        fixture.givenCommands(new AddCard("third"), new Link("third"), new Link("third"));
        fixture.whenCommand(new CopyLinksIfPresent("first", "third")).expectSuccessfulResult();
        assertEquals(2, links("first"));
        assertRefused(new Refuse("first"));
        // Commits that the result does not depend on do not cause another evaluation.
        expectChecksAndRequests(1, List.of("events", "updates"), new CopyLinks("first", "third"));
        expectChecksAndRequests(1, List.of(), new KeepLinks("first"));
    }

    /** The evaluation on its own last commit can still miss a later one by another application. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anUpdateThatCannotBeRetriedAlsoSeesWhatAnotherInstanceChanged(boolean async) throws Exception {
        conflictPolicy = ModelConflictPolicy.FAIL;
        otherInstance().execute(fc -> Fluxzero.assertAndApply(new AddCard("other")));
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("later"));
        otherInstance().execute(fc -> Fluxzero.assertAndApply(new Link("other")));
        fixture.whenCommand(new CopyLinks("first", "other")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleOfAnUpdateWithoutChangesSendsOnce(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        List<Object> sent = new CopyOnWriteArrayList<>();
        fixture.registerHandlers(new Object() {
            @LocalHandler @HandleEvent void handle(String event) { sent.add(event); }
        }).givenCommands(new AddCard("second"));
        assertFalse(isRefused(new SendAndKeep("first", "second")));
        assertEquals(List.of("checked"), sent);
    }

    static Stream<Arguments> commitsByRules() {
        return Stream.of(false, true).flatMap(async -> Arrays.stream(LinkBy.values())
                .map(how -> Arguments.of(async, how)));
    }

    /** What a rule commits itself, also indirectly, is not a commit that its update missed. */
    @ParameterizedTest @MethodSource("commitsByRules")
    void anEvaluationThatStoredSomethingIsNotRepeated(boolean async, LinkBy how) throws Exception {
        otherInstance().execute(fc -> Stream.of("second", "third", "wrapper").forEach(
                id -> Fluxzero.assertAndApply(new AddCard(id))));
        holdCacheAfterFirst(async);
        checks.set(0);
        assertTrue(isRefused(new LinkInRule("first", "second", how, true)));
        assertEquals(1, checks.get());
        assertEquals(1, links("second"));
        assertFalse(isRefused(new LinkInRule("first", "second", how, false)));
        assertFalse(isRefused(new LinkInRuleAndApply("first", "second", "third", how)));
        assertEquals(3, links("second"));
        assertEquals(1, links("third"));
    }

    /** A rule only commits something itself on a state that misses no other commit, so that this happens once. */
    @ParameterizedTest @MethodSource("commitsByRules")
    void aRuleStoresNothingOnAnOldState(boolean async, LinkBy how) throws Exception {
        Fluxzero other = otherInstance();
        other.execute(fc -> Stream.of("second", "wrapper").forEach(id -> Fluxzero.assertAndApply(new AddCard(id))));
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("third"));
        assertFalse(isRefused(new LinkAndRequire("first", "second", "third", how)));
        assertEquals(1, links("second"));
        other.execute(fc -> Fluxzero.assertAndApply(new Link("first")));
        assertTrue(isRefused(new LinkAndRequire("first", "second", "absent", how)));
        assertEquals(2, links("second"));
        assertEquals(2, links("first"));
    }

    /** The cached parent that children protect is only compared with the storage when something else is read or stored. */
    @ParameterizedTest @MethodSource("commitsByRules")
    void aRuleStoresNothingOnAnOldProtectedParent(boolean async, LinkBy how) throws Exception {
        Fluxzero other = otherInstance();
        other.execute(fc -> Stream.of("second", "wrapper").forEach(id -> Fluxzero.assertAndApply(new AddCard(id))));
        holdCacheAfterFirst(async);
        fixture.givenCommands(new PutShelf("shelf", 1), new AddBook("book", "shelf"));
        assertRefused(new RaiseShelfByCheck("shelf", 2));
        other.execute(fc -> Fluxzero.assertAndApply(new PutShelf("shelf", 5)));
        assertTrue(isRefused(new RaiseShelfAndRequire("shelf", "second", "absent", how)));
        assertEquals(1, links("second"));
    }

    /** A handler that a rule calls by sending something is a part of its evaluation, which stops there if it is old. */
    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aLocalHandlerThatARuleCallsStoresNothingOnAnOldState(boolean async, boolean event) throws Exception {
        holdCacheAfterFirst(async);
        fixture.registerHandlers(new Object() {
            @LocalHandler @HandleCommand void handle(LinkLater command) { Fluxzero.assertAndApply(new Link(command.cardId())); }
            @LocalHandler @HandleEvent void on(LinkLater event) { Fluxzero.assertAndApply(new Link(event.cardId())); }
        }).givenCommands(new AddCard("second"));
        checks.set(0);
        assertFalse(isRefused(new LinkByLocalHandler("first", "second", event)));
        assertEquals(1, checks.get());
        assertEquals(1, links("second"));
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anUpdateOfWhichARuleSentSomethingIsNotRefusedOnAnOldState(boolean async, boolean inApply) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"));
        assertFalse(isRefused(new SendAndLink("first", "second", inApply)));
        assertEquals(1, links("first"));
    }

    /** What the rule stores itself does not hide that it missed the commit of another Model. */
    @ParameterizedTest @CsvSource({"false,COMMIT", "false,COMMIT_ASYNC", "false,COMMIT_ALL",
                                   "true,COMMIT", "true,COMMIT_ASYNC", "true,COMMIT_ALL"})
    void anUpdateOfWhichARuleStoredSomethingIsNotRefusedOnAnOldState(boolean async, LinkBy how) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"), new AddCard("third"));
        assertFalse(isRefused(new LinkAndRequire("first", "second", "third", how)));
        assertEquals(1, links("first"));
        assertTrue(isRefused(new LinkAndRequire("first", "second", "absent", how)));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleChangesAnAggregateOnce(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"));
        assertFalse(isRefused(new TotalInRule("first", "second")));
        int count = fixture.getFluxzero().apply(fc -> Fluxzero.loadAggregate("total", Total.class).get().count());
        assertEquals(1, count);
    }

    /** The interceptor lets this command read the current state, although the cache holds an earlier one. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theHistoryOfAModelIncludesWhatAnotherInstanceChanged(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        try (Fluxzero other = otherInstance()) {
            other.apply(fc -> { Fluxzero.assertAndApply(new Link("first")); return null; });
            fixture.givenCommands(new LinkByInterceptor("first", "first"))
                    .whenApplying(fc -> Stream.iterate(Fluxzero.loadGraph("first", Card.class), Objects::nonNull, Graph::previous)
                            .map(card -> card.get().links()).toList())
                    .expectResult(List.of(2, 1, 0));
        }
    }

    private boolean isRefused(Object command) {
        try {
            fixture.getFluxzero().apply(fc -> Fluxzero.sendCommandAndWait(command));
            return false;
        } catch (IllegalCommandException refused) {
            return true;
        }
    }

    void expectChecksAndRequests(int expectedChecks, List<String> expectedRequests, Object command) {
        checks.set(0);
        client.requests.clear();
        isRefused(command); // Only the work it took matters here.
        assertEquals(expectedChecks, checks.get());
        assertEquals(expectedRequests, client.requests);
    }

    @Model(searchable = false)
    record Card(@EntityId String cardId, int links) {
        Card link() { return new Card(cardId, links + 1); }
    }

    @Model(searchable = false)
    record Note(@EntityId String noteId, @Parent(Card.class) String cardId) {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Document(@EntityId String documentId, int version) {}

    record PutDocument(String documentId, int version) {
        @Apply Document apply(@Nullable Document current) { return new Document(documentId, version); }
    }

    record LinkByHiddenRead(String cardId, String documentId, int version, boolean untyped, boolean nested) {
        @AssertLegal void check() {
            HiddenRead read = new HiddenRead(documentId, version, untyped);
            if (nested) { Fluxzero.assertLegal(read); } else { read.check(); }
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record HiddenRead(String readId, int version, boolean untyped) {
        @AssertLegal void check() {
            Object value;
            try {
                value = untyped ? Fluxzero.loadModel((Object) readId).get()
                        : Fluxzero.loadModel(readId, Document.class).get();
            } catch (RuntimeException failure) {
                throw new IllegalCommandException("Refused");
            }
            require(value instanceof Document document && document.version() == version);
        }
    }

    @Model(searchable = false)
    record Shelf(@EntityId String shelfId, int version) {}

    @Model(searchable = false)
    record Book(@EntityId String bookId, @Parent(value = Shelf.class, preventParentDeletion = true) String shelfId) {}

    record PutShelf(String shelfId, int version) {
        @Apply Shelf apply(@Nullable Shelf current) { return new Shelf(shelfId, version); }
    }

    record AddBook(String bookId, String shelfId) { @Apply Book apply() { return new Book(bookId, shelfId); } }

    record RaiseShelfByCheck(String shelfId, int version) {
        @AssertLegal void check() { Fluxzero.assertLegal(new CheckShelf(shelfId, version)); }
        @Apply Shelf apply(Shelf current) { return new Shelf(shelfId, version + 1); }
    }

    record CheckShelf(String shelfId, int version) {
        @AssertLegal void check(Shelf shelf) { require(shelf.version() == version); }
    }

    record AddCard(String cardId) { @Apply Card apply() { return new Card(cardId, 0); } }
    record AddNote(String noteId, String cardId) { @Apply Note apply() { return new Note(noteId, cardId); } }
    record Link(String cardId) { @Apply Card apply(Card card) { return card.link(); } }

    static void require(boolean condition) {
        checks.incrementAndGet();
        if (!condition) { throw new IllegalCommandException("Refused"); }
    }

    record CheckCode(String cardId, String other, int links, @ProtectData String code) {
        @AssertLegal void check() {
            checks.incrementAndGet();
            Graph<Card> card = Fluxzero.loadModel(other, Card.class);
            if (card.isEmpty() || card.get().links() != links) { throw new IllegalCommandException("Not " + code); }
        }
        @Apply Card apply(Card card) { return card; }
    }

    record Refuse(String cardId) {
        @AssertLegal void check(Card card) { require(card.links() < 0); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkByRule(String cardId, String other) {
        @AssertLegal void check() { require(Fluxzero.loadGraph(other, Card.class).get() != null); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record CopyLinks(String cardId, String other) {
        @Apply Card apply(Card card) {
            checks.incrementAndGet();
            return new Card(cardId, Fluxzero.loadModel(other, Card.class).get().links());
        }
    }

    record CopyLinksIfPresent(String cardId, String other) {
        @InterceptApply Object intercept() {
            return Fluxzero.loadModel(other, Card.class).isPresent() ? new CopyLinks(cardId, other) : List.of();
        }
    }

    record SendAndKeep(String cardId, String other) {
        @AssertLegal void check(Card card) {
            checks.incrementAndGet();
            Fluxzero.loadModel(other, Card.class).get();
            Fluxzero.publishEvent("checked");
        }
        @Apply Card apply(Card card) { return card; }
    }

    enum LinkBy {
        COMMIT, COMMIT_ASYNC, COMMIT_ALL, INDIRECT, IN_CHECK, DELETE_FIRST;

        void link(String cardId) {
            switch (this) {
                case COMMIT -> Fluxzero.assertAndApply(new Link(cardId));
                case COMMIT_ASYNC -> Fluxzero.assertAndApplyAsync(new Link(cardId)).join();
                case COMMIT_ALL -> Fluxzero.assertAndApplyAllAsync(List.of(new Link(cardId))).join();
                case INDIRECT -> Fluxzero.assertAndApply(new LinkInRule("wrapper", cardId, COMMIT, false));
                case IN_CHECK -> Fluxzero.assertLegal(new LinkInRule("wrapper", cardId, COMMIT, false));
                case DELETE_FIRST -> {
                    Fluxzero.get().modelRepository().deleteModel("wrapper", ModelDeletionCascade.NONE).join();
                    COMMIT.link(cardId);
                }
            }
        }
    }

    record LinkAndRequire(String cardId, String linked, String required, LinkBy how) {
        @AssertLegal void check(Card card) {
            Fluxzero.publishEvent("checked");
            how.link(linked);
            require(Fluxzero.loadModel(required, Card.class).isPresent());
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record RaiseShelfAndRequire(String shelfId, String linked, String required, LinkBy how) {
        @AssertLegal void check() {
            how.link(linked);
            require(Fluxzero.loadModel(required, Card.class).isPresent());
        }
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, shelf.version() + 1); }
    }

    record LinkLater(String cardId) {}

    record LinkByLocalHandler(String cardId, String other, boolean event) {
        @AssertLegal void check(Card card) {
            if (event) { Fluxzero.publishEvent(new LinkLater(other)); }
            else { Fluxzero.sendAndForgetCommand(new LinkLater(other)); }
            checks.incrementAndGet();
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkInRuleAndApply(String cardId, String inRule, String inApply, LinkBy how) {
        @AssertLegal void check(Card card) { how.link(inRule); }
        @Apply Card apply(Card card) {
            Fluxzero.assertAndApply(new Link(inApply));
            return card.link();
        }
    }

    record LinkInRule(String cardId, String other, LinkBy how, boolean refuse) {
        @AssertLegal void check(Card card) {
            if (refuse) {
                checks.incrementAndGet();
                Fluxzero.loadModel(other, Card.class).get();
            }
            how.link(other);
            if (refuse) {
                Fluxzero.loadModel(other, Card.class).get();
                throw new IllegalCommandException("refused");
            }
        }
        @Apply Card apply(Card card) { return card; }
    }

    record KeepLinks(String cardId) {
        @Apply Card apply(Card card) {
            checks.incrementAndGet();
            return card;
        }
    }

    record LinkToExisting(String cardId, String other) {
        @Apply Card apply(Card card, @Association("other") Card other) { return card.link(); }
    }

    // Stored before the result, unlike with the default policy.
    @Aggregate(commitPolicy = AggregateCommitPolicy.SYNC_AFTER_HANDLER) record Total(@EntityId String totalId, int count) {}
    record AddTotal(String totalId) {
        @Apply Total create() { return new Total(totalId, 1); }
        @Apply Total apply(Total total) { return new Total(totalId, total.count() + 1); }
    }
    record TotalInRule(String cardId, String other) {
        @AssertLegal void check(Card card) {
            checks.incrementAndGet();
            Fluxzero.loadModel(other, Card.class).get();
            Fluxzero.loadAggregate("total", Total.class).apply(new AddTotal("total"));
        }
        @Apply Card apply(Card card) { return card; }
    }
    record SendAndLink(String cardId, String other, boolean inApply) {
        @AssertLegal void check() {
            Fluxzero.publishEvent("checked");
            if (!inApply) { require(Fluxzero.loadModel(other, Card.class).isPresent()); }
        }
        @Apply Card apply(Card card) {
            if (inApply) { Fluxzero.assertAndApply(new Link(other)); }
            return card.link();
        }
    }
    record LinkByInterceptor(String cardId, String other) {
        @InterceptApply Link intercept() {
            require(Fluxzero.loadGraph(other, Card.class).get() != null);
            return new Link(cardId);
        }
    }
}
