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

import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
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
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    TestFixture fixture;

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    /**
     * Commits the Card "first" and then holds the cache at that boundary, as if its tracker were slow. Every later
     * commit is missing at the boundary at which a command on "first" reads.
     */
    void holdCacheAfterFirst(boolean async) throws Exception {
        // The constructor is protected: only an asynchronous fixture has a factory method that takes a client.
        fixture = new TestFixture(DefaultFluxzero.builder().replacePropertySource(
                source -> new SimplePropertySource(properties)), fluxzero -> List.of(), client, !async) {};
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
        volatile Runnable beforeCommit;
        volatile boolean unavailable;

        LaggingClient() { super(null); }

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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleSeesAModelThatWasJustCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkByRule("first", "second"));
        fixture.givenCommands(new AddCard("second"));
        fixture.whenCommand(new LinkByRule("first", "second")).expectSuccessfulResult()
                .expectEvents(LinkByRule.class);
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplySeesAModelThatWasJustCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.whenCommand(new LinkByApply("first", "second")).expectExceptionalResult().expectNoEvents();
        fixture.givenCommands(new AddCard("second"));
        fixture.whenCommand(new LinkByApply("first", "second")).expectSuccessfulResult()
                .expectEvents(LinkByApply.class);
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyInterceptorSeesAModelThatWasJustCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkByInterceptor("first", "second"));
        fixture.givenCommands(new AddCard("second"));
        fixture.whenCommand(new LinkByInterceptor("first", "second")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAfterHandlerRuleSeesAModelThatWasJustCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkByAfterHandlerRule("first", "second"));
        fixture.givenCommands(new AddCard("second"));
        fixture.whenCommand(new LinkByAfterHandlerRule("first", "second")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleSeesTheJustCommittedValueOfAModelThatExistedBefore(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkToLinked("first", "second"));
        fixture.givenCommands(new AddCard("second"));
        assertRefused(new LinkToLinked("first", "second"));
        fixture.givenCommands(new Link("second"));
        fixture.whenCommand(new LinkToLinked("first", "second")).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleSeesAJustCommittedChild(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkWithNote("first"));
        fixture.givenCommands(new AddNote("note", "first"));
        fixture.whenCommand(new LinkWithNote("first")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aJustCommittedChildCanBeChangedAfterItsRoot(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddNote("note", "first"));
        fixture.whenExecuting(fc -> {
            Graph<Card> card = Fluxzero.loadModel("first", Card.class).stageChanges();
            card.update(Card::link);
            Graph<?> note = card.children().getFirst();
            note.delete();
            assertNull(note.get());
            card.commit();
            assertNull(Fluxzero.loadModel("note", Note.class).get());
        }).expectSuccessfulResult();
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleSeesAJustCommittedAlias(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkByLabel("first", "blue"));
        fixture.givenCommands(new AddLabel("label", "blue"));
        fixture.whenCommand(new LinkByLabel("first", "blue")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rulesAndAppliesSeeAJustCommittedDocument(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkByDocument("first", "document", 1));
        fixture.givenCommands(new PutDocument("document", 1));
        fixture.whenCommand(new LinkByDocument("first", "document", 1)).expectSuccessfulResult();
        fixture.givenCommands(new PutDocument("document", 2));
        fixture.whenCommand(new LinkByDocument("first", "document", 2)).expectSuccessfulResult();
        fixture.givenCommands(new PutDocument("document", 3));
        fixture.whenCommand(new LinkByDocumentInApply("first", "document")).expectSuccessfulResult();
        fixture.givenCommands(new PutDocument("document", 4));
        fixture.whenCommand(new LinkByDocumentCheck("first", "document", 4)).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDeletionCascadesToAJustCommittedDocument(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new PutMemo("memo", "first", 1));
        // Moves the cached boundary past the version of the document that is replaced next.
        fixture.givenCommands(new Link("first"));
        fixture.givenCommands(new PutMemo("memo", "first", 2));
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new DeleteCard("first"))).expectSuccessfulResult();
        fixture.whenCommand(new DeleteCard("first")).expectSuccessfulResult().expectEvents(DeleteCard.class);
        fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            assertNull(Fluxzero.loadModel("first", Card.class).get());
            assertNull(Fluxzero.loadModel("memo", Memo.class).get());
            return null;
        });
    }

    /** Deleting the parent left no event of the document, but the change of the parent does not use that document. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDocumentThatReturnsAfterItsParentWasDeletedCanChangeTogetherWithThatParent(boolean async) {
        fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new AddCard("card"), new PutMemo("memo", "card", 1), new DeleteCard("card"),
                              new AddCard("card"), new PutMemo("memo", "card", 2))
                .whenCommand(new LinkAndPutMemo("memo", "card", 3)).expectSuccessfulResult()
                .andThen().whenApplying(fc -> {
                    fc.cache().clear();
                    return List.of(Fluxzero.loadModel("card", Card.class).get(), Fluxzero.loadModel("memo", Memo.class).get());
                }).expectResult(List.of(new Card("card", 1), new Memo("memo", "card", 3)));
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

    /** Also when the nested check depends on nothing but the changed Model. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckSeesWhatAnotherInstanceChanged(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        assertRefused(new LinkIfLinkedByCheck("first"));
        try (Fluxzero other = otherInstance()) {
            other.apply(fc -> { Fluxzero.assertAndApply(new Link("first")); return null; });
            fixture.whenCommand(new LinkIfLinkedByCheck("first")).expectSuccessfulResult();
            assertEquals(2, links("first"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckSelectsAJustCommittedAliasTarget(boolean async) throws Exception {
        properties = Map.of("fluxzero.model.aliasTargets", "true");
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddLabel("label", "blue"));
        fixture.whenCommand(new LinkByAliasTargetCheck("first", "blue")).expectSuccessfulResult();
        assertEquals(1, links("first"));
    }

    /** Replay uses the Model that the alias selected in the evaluation that was committed. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyThatSeesAJustCommittedAliasReplaysTheSameSelection(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.whenCommand(new LinkByLabelInApply("first", "blue")).expectExceptionalResult();
        fixture.givenCommands(new AddLabel("label", "blue"));
        fixture.whenCommand(new LinkByLabelInApply("first", "blue")).expectSuccessfulResult();
        fixture.givenCommands(new RenameLabel("label", "red"));
        assertEquals("label".length(), links("first"));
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleSeesAModelThatAnotherInstanceCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        try (Fluxzero other = otherInstance()) {
            other.apply(fc -> { Fluxzero.assertAndApply(new AddCard("second")); return null; });
            fixture.whenCommand(new LinkByRule("first", "second")).expectSuccessfulResult();
            assertEquals(1, links("first"));
        }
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

    /** The conflict is on "first" alone, so its boundary precedes the commit of "third". */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRetryAfterAConflictSeesAModelThatWasCommittedSince(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        try (Fluxzero other = otherInstance()) {
            for (Object command : List.of(new LinkOnceLinked("first", "third"), new LinkOnceLinkedByCheck("first", "fourth"))) {
                client.beforeCommit = () -> other.apply(fc -> {
                    Fluxzero.assertAndApply(new Link("first"));
                    Fluxzero.assertAndApply(new AddCard(((Linking) command).other()));
                    return null;
                });
                fixture.whenCommand(command).expectSuccessfulResult();
            }
            assertEquals(4, links("first"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRefusalOnTheChangedModelAfterAConflictMakesNoRequest(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        try (Fluxzero other = otherInstance()) {
            // The first commit of the other instance starts its own cache.
            other.apply(fc -> { Fluxzero.assertAndApply(new AddCard("other")); return null; });
            awaitCacheTracker();
            client.beforeCommit = () -> other.apply(fc -> { Fluxzero.assertAndApply(new Link("first")); return null; });
            client.requests.clear();
            assertRefused(new LinkUnlinked("first"));
            assertEquals(0, Collections.frequency(client.requests, "updates"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNestedCheckOfADocumentOnlyVerifiesThatDocument(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new PutDocument("document", 1));
        for (int i = 0; i < 300; i++) { fixture.givenCommands(new AddCard("card" + i)); }
        // More commits than one request returns do not cause another evaluation.
        for (String documentId : List.of("document", "missing")) {
            checks.set(0);
            client.requests.clear();
            assertRefused(new RaiseDocumentByCheck(documentId, 2));
            assertEquals(1, checks.get());
            assertEquals(0, Collections.frequency(client.requests, "updates"));
        }
        fixture.whenCommand(new RaiseDocumentByCheck("document", 1)).expectSuccessfulResult();
        try (Fluxzero other = otherInstance()) {
            other.apply(fc -> { Fluxzero.assertAndApply(new PutDocument("document", 5)); return null; });
            fixture.whenCommand(new RaiseDocumentByCheck("document", 5)).expectSuccessfulResult();
        }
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

    /** Its own commit is not one that it missed, and the storage does not tell whose commit it finds. */
    @ParameterizedTest
    @CsvSource({"false,false,false", "false,false,true", "false,true,false",
                "true,false,false", "true,false,true", "true,true,false"})
    void anEvaluationThatStoredOrSentSomethingIsNotRepeated(boolean async, boolean send, boolean refuse) throws Exception {
        holdCacheAfterFirst(async);
        fixture.registerHandlers(new Linker()).givenCommands(new AddCard("second"));
        checks.set(0);
        assertEquals(refuse, isRefused(new LinkInRule("first", "second", send, refuse)));
        assertEquals(1, checks.get());
        assertEquals(1, links("second"));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anUpdateOfWhichARuleSentSomethingIsNotRefusedOnAnOldState(boolean async, boolean inApply) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"));
        assertFalse(isRefused(new SendAndLink("first", "second", inApply)));
        assertEquals(1, links("first"));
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRefusalStandsWhenTheStorageCannotTellWhatWasCommitted(boolean async) throws Exception {
        holdCacheAfterFirst(async);
        fixture.givenCommands(new AddCard("second"));
        client.unavailable = true;
        assertRefused(new LinkByRule("first", "second"));
    }

    interface Linking {
        String other();
    }

    @Model(searchable = false)
    record Card(@EntityId String cardId, int links) {
        Card link() { return new Card(cardId, links + 1); }
    }

    @Model(searchable = false)
    record Note(@EntityId String noteId, @Parent(Card.class) String cardId) {}

    @Model(searchable = false)
    record Label(@EntityId String labelId, @Alias String name) {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Document(@EntityId String documentId, int version) {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Memo(@EntityId String memoId, @Parent(Card.class) String cardId, int version) {}

    record PutMemo(String memoId, String cardId, int version) {
        @Apply Memo apply(@Nullable Memo current) { return new Memo(memoId, cardId, version); }
    }

    record LinkAndPutMemo(String memoId, String cardId, int version) {
        @InterceptApply List<?> split() { return List.of(new PutMemo(memoId, cardId, version), new Link(cardId)); }
    }

    record DeleteCard(String cardId) {
        @Apply Card apply(Card card) { return null; }
    }

    record PutDocument(String documentId, int version) {
        @Apply Document apply(@Nullable Document current) { return new Document(documentId, version); }
    }

    record LinkByDocument(String cardId, String documentId, int version) {
        @AssertLegal void check() {
            Document document = Fluxzero.loadGraph(documentId, Document.class).get();
            require(document != null && document.version() == version);
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkByDocumentInApply(String cardId, String documentId) {
        @Apply Card apply(Card card) {
            return new Card(cardId, card.links() + Fluxzero.loadModel(documentId, Document.class).get().version());
        }
    }

    record LinkByDocumentCheck(String cardId, String documentId, int version) {
        @AssertLegal void check() { Fluxzero.assertLegal(new CheckDocument(documentId, version)); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record CheckDocument(String documentId, int version) {
        @AssertLegal void check(Document document) { require(document.version() == version); }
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

    record RaiseDocumentByCheck(String documentId, int version) {
        @AssertLegal void check() { Fluxzero.assertLegal(new CheckVersion(documentId, version)); }
        @Apply Document apply(@Nullable Document current) { return new Document(documentId, version + 1); }
    }

    record CheckVersion(String documentId, int version) {
        @AssertLegal void check(@Nullable Document document) {
            require(document != null && document.version() == version);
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

    record LinkIfLinkedByCheck(String cardId) {
        @AssertLegal void check() { Fluxzero.assertLegal(new CheckLinked(cardId)); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record CheckLinked(String cardId) {
        @AssertLegal void check(Card card) { require(card.links() > 0); }
    }

    record LinkByAliasTargetCheck(String cardId, String name) {
        @AssertLegal void check() { Fluxzero.assertLegal(new CheckLabel(name)); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record CheckLabel(String name) {
        @AssertLegal void check(Label label) { require(label != null); }
    }

    record AddCard(String cardId) { @Apply Card apply() { return new Card(cardId, 0); } }
    record AddNote(String noteId, String cardId) { @Apply Note apply() { return new Note(noteId, cardId); } }
    record AddLabel(String labelId, String name) { @Apply Label apply() { return new Label(labelId, name); } }
    record RenameLabel(String labelId, String name) {
        @Apply Label apply(Label label) { return new Label(labelId, name); }
    }
    record Link(String cardId) { @Apply Card apply(Card card) { return card.link(); } }

    static void require(boolean condition) {
        checks.incrementAndGet();
        if (!condition) { throw new IllegalCommandException("Refused"); }
    }

    record Refuse(String cardId) {
        @AssertLegal void check(Card card) { require(card.links() < 0); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkUnlinked(String cardId) {
        @AssertLegal void check(Card card) { require(card.links() == 0); }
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

    record SendLink(String cardId) {}
    /** Another consumer than the one that waits for it. */
    @io.fluxzero.sdk.tracking.Consumer(name = "linker")
    static class Linker {
        @HandleCommand void handle(SendLink command) { Fluxzero.assertAndApply(new Link(command.cardId())); }
    }

    record LinkInRule(String cardId, String other, boolean send, boolean refuse) {
        @AssertLegal void check(Card card) {
            checks.incrementAndGet();
            Fluxzero.loadModel(other, Card.class).get();
            if (send) { Fluxzero.sendCommandAndWait(new SendLink(other)); } else { Fluxzero.assertAndApply(new Link(other)); }
            if (refuse) { throw new IllegalCommandException("refused"); }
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

    record KeepLinks(String cardId) {
        @Apply Card apply(Card card) {
            checks.incrementAndGet();
            return card;
        }
    }

    record LinkToExisting(String cardId, String other) {
        @Apply Card apply(Card card, @Association("other") Card other) { return card.link(); }
    }

    record LinkByApply(String cardId, String other) {
        @Apply Card apply(Card card) {
            return new Card(cardId, card.links() + Fluxzero.loadModel(other, Card.class).get().links() + 1);
        }
    }

    record LinkByInterceptor(String cardId, String other) {
        @InterceptApply Link intercept() {
            require(Fluxzero.loadGraph(other, Card.class).get() != null);
            return new Link(cardId);
        }
    }

    record LinkByAfterHandlerRule(String cardId, String other) {
        @AssertLegal(afterHandler = true) void check() {
            require(Fluxzero.loadGraph(other, Card.class).get() != null);
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkToLinked(String cardId, String other) {
        @AssertLegal void check() {
            Card value = Fluxzero.loadGraph(other, Card.class).get();
            require(value != null && value.links() > 0);
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkWithNote(String cardId) {
        @AssertLegal void check() {
            require(!Fluxzero.loadGraph(cardId, Card.class).children(Note.class).isEmpty());
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkByLabel(String cardId, String name) {
        @AssertLegal void check() { require(Fluxzero.loadGraph(name, Label.class).get() != null); }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkByLabelInApply(String cardId, String name) {
        @Apply Card apply(Card card) {
            return new Card(cardId, card.links() + Fluxzero.loadGraph(name, Label.class).get().labelId().length());
        }
    }

    /** Reads the other Card only in the retry, when the Card already has the link of the conflicting commit. */
    record LinkOnceLinked(String cardId, String other) implements Linking {
        @AssertLegal void check(Card card) {
            if (card.links() == 1) { require(Fluxzero.loadGraph(other, Card.class).get() != null); }
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

    record LinkOnceLinkedByCheck(String cardId, String other) implements Linking {
        @AssertLegal void check(Card card) {
            if (card.links() == 3) { Fluxzero.assertLegal(new Link(other)); }
        }
        @Apply Card apply(Card card) { return card.link(); }
    }

}
