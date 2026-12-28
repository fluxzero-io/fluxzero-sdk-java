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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    enum OldGraph {CREATE, UPDATE, DELETE, RECREATE}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT) record Limit(@EntityId String limitId, int max) {}
    record SetLimit(String limitId, int max) {
        SetLimit(int max) { this("limit", max); }
        @Apply Limit apply(@Nullable Limit limit) { return new Limit(limitId, max); }
    }
    @Model(searchable = false) record Box(@EntityId String boxId) {
        @AssertLegal(cascade = true) void rule(Graph<Box> self) {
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
                    item.assertLegal(update);
                    item.stageChanges().assertLegal(update).commit();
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
            // The rule is not skipped when the update does concern its Model, but does not tell which one.
            assertThrows(IllegalStateException.class, () -> Fluxzero.assertAndApply(new CopySize("other", ID)));
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadModel(ID, Limited.class).assertAndApply(new Resize(1)));
        }).expectSuccessfulResult().expectNoErrors();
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
