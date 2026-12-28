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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.beans.ConstructorProperties;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;

/**
 * A command may declare the abstract supertype of a Model as its write target, and a Model may be loaded by that
 * supertype. Events, cached values and documents belong to the stored concrete type, so both resolve it.
 */
class ModelSupertypeAccessTest {

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aStoredConcreteModelIsUpdatedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenSavings(new AccountId("a1")), new Deposit(new AccountId("a1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Deposit(new AccountId("a1"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel("a1", Savings.class).get())
                .expectResult(new Savings(new AccountId("a1"), 2));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aSearchableConcreteModelIsUpdatedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenListed(new ListedId("l1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Relist(new ListedId("l1"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel("l1", ListedSavings.class).get())
                .expectResult(new ListedSavings(new ListedId("l1"), 1));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aStoredConcreteModelIsDeletedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenSavings(new AccountId("a1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Close(new AccountId("a1"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel("a1", Savings.class).get()).expectNoResult();
    }

    @ParameterizedTest @CsvSource({"false", "true"})
    void anAbsentModelIsNotFoundThroughItsSupertype(boolean async) {
        fixture(async).givenCommands(new OpenSavings(new AccountId("a1")))
                .whenCommand(new Deposit(new AccountId("a2"))).expectExceptionalResult(ModelErrors.notFound())
                .expectNoEvents();
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aWriteThroughTheConcreteTypeIsUnaffected(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenSavings(new AccountId("a1")), new Deposit(new AccountId("a1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new DepositSavings(new AccountId("a1"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel("a1", Savings.class).get())
                .expectResult(new Savings(new AccountId("a1"), 2));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aDocumentModelIsLoadedByItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenSavings(new AccountId("a1")), new Deposit(new AccountId("a1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenApplying(fz -> Fluxzero.loadModel(new AccountId("a1")).get())
                .expectResult(new Savings(new AccountId("a1"), 1));
        fixture.whenApplying(fz -> Fluxzero.loadModel("a1", Account.class).get())
                .expectResult(new Savings(new AccountId("a1"), 1));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new AccountId("a2")).get()).expectNoResult();
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anEventSourcedModelIsUpdatedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenPlan(new PlanId("p1")), new Extend(new PlanId("p1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Extend(new PlanId("p1"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel("p1", YearPlan.class).get())
                .expectResult(new YearPlan(new PlanId("p1"), 2));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new PlanId("p1")).get())
                .expectResult(new YearPlan(new PlanId("p1"), 2));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anEventSourcedModelCreatedThroughItsSupertypeIsUpdatedThroughIt(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenAnyPlan(new PlanId("p1")), new Extend(new PlanId("p1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Extend(new PlanId("p1"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new PlanId("p1")).get())
                .expectResult(new YearPlan(new PlanId("p1"), 2));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anEventSourcedModelIsDeletedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenPlan(new PlanId("p1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Cancel(new PlanId("p1"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel("p1", YearPlan.class).get()).expectNoResult();
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anEventSourcedWriteThroughTheConcreteTypeIsUnaffected(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenPlan(new PlanId("p1")), new Extend(new PlanId("p1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new ExtendYearPlan(new PlanId("p1"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel("p1", YearPlan.class).get())
                .expectResult(new YearPlan(new PlanId("p1"), 2));
    }

    @ParameterizedTest @CsvSource({"false", "true"})
    void anAbsentEventSourcedModelIsNotFoundThroughItsSupertype(boolean async) {
        fixture(async).givenCommands(new OpenPlan(new PlanId("p1")))
                .whenCommand(new Extend(new PlanId("p2"))).expectExceptionalResult(ModelErrors.notFound())
                .expectNoEvents();
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aModelStoredAsASiblingTypeIsStillRefused(boolean async, boolean cold) {
        // Only the supertype accepts both subtypes; a sibling type is another Model type for this ID.
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenPlan(new PlanId("p1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new ExtendMonthPlan(new PlanId("p1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("p1", "YearPlan")).expectNoEvents();
    }

    @ParameterizedTest @CsvSource({"false", "true"})
    void aFailingApplyDuringReplayIsNotRepeatedForTheStoredType(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenAnyPlan(new PlanId("p1")), new Review(new PlanId("p1")));
        fixture.getFluxzero().cache().clear();
        Review.calls.set(0);
        Review.failing = true;
        try {
            // Replay through the supertype worked for this Model; its failure is not a reason to replay again.
            fixture.whenCommand(new Extend(new PlanId("p1")))
                    .expectExceptionalResult(Throwable.class).expectNoEvents()
                    .expectThat(fz -> assertEquals(1, Review.calls.get()));
        } finally {
            Review.failing = false;
        }
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aModelIsLoadedByAConcreteSupertypeThatHasModelSubtypes(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenTruck(new VehicleId("v1")), new OpenVehicle(new VehicleId("v2")),
                              new OpenTaxi(new CarId("c1")), new OpenCar(new CarId("c2")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenApplying(fz -> Fluxzero.loadModel(new VehicleId("v1")).get())
                .expectResult(new Truck(new VehicleId("v1"), 0, 5));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new VehicleId("v2")).get())
                .expectResult(new Vehicle(new VehicleId("v2"), 0));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new VehicleId("v3")).get()).expectNoResult();
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenApplying(fz -> Fluxzero.loadModel(new CarId("c1")).get())
                .expectResult(new Taxi(new CarId("c1"), 0, 5));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new CarId("c2")).get())
                .expectResult(new Car(new CarId("c2"), 0));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new CarId("c3")).get()).expectNoResult();
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aSnapshotOfTheStoredTypeIsABaseForAWriteThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenLog(new LogId("s1")), new Append(new LogId("s1")), new Append(new LogId("s1")),
                              new Append(new LogId("s1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new Append(new LogId("s1"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LogId("s1")).get())
                .expectResult(new DayLog(new LogId("s1"), 4));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aChildModelIsUpdatedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new OpenBox(new BoxId("b1")), new AddItem(new ItemId("i1"), new BoxId("b1")),
                              new AddSlip(new SlipId("d1"), new BoxId("b1")));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new CountItem(new ItemId("i1"))).expectSuccessfulResult().expectNoErrors();
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new CountSlip(new SlipId("d1"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new ItemId("i1")).get())
                .expectResult(new BoxItem(new ItemId("i1"), new BoxId("b1"), 1));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new SlipId("d1")).get())
                .expectResult(new BoxSlip(new SlipId("d1"), new BoxId("b1"), 1));
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anAliasedDocumentModelIsReachedThroughItsSupertype(boolean async, boolean cold) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new IssueCard(new CardId("c1"), "nr-1"));
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenCommand(new UseCard(new CardId("c1"))).expectSuccessfulResult().expectNoErrors();
        if (cold) { fixture.getFluxzero().cache().clear(); }
        DebitCard used = new DebitCard(new CardId("c1"), "nr-1", 1);
        fixture.whenApplying(fz -> Fluxzero.loadModel(new CardId("c1")).get()).expectResult(used);
        fixture.whenApplying(fz -> Fluxzero.loadModel("nr-1", Card.class).get()).expectResult(used);
        fixture.whenApplying(fz -> Fluxzero.loadModel("nr-1", DebitCard.class).get()).expectResult(used);
    }

    /** An update may reach one stored Model by its supertype while it returns the others by their stored type. */
    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anUpdateThroughASupertypeMayAlsoReturnModelsOfTheStoredType(boolean byBox, boolean async) {
        BoxId box = new BoxId("b1");
        Object count = byBox ? new CountItemByBox(box, new ItemId("i1")) : new CountItemOfBox(box, new ItemId("i1"));
        TestFixture fixture = fixture(async).registerHandlers(Box.class);
        fixture.givenCommands(new OpenBox(box), new AddItem(new ItemId("i1"), box), new AddItem(new ItemId("i2"), box))
                .whenExecuting(fz -> { Fluxzero.assertAndApply(count); Fluxzero.assertAndApply(count); })
                .expectNoErrors();
        BoxItem first = new BoxItem(new ItemId("i1"), box, 2), second = new BoxItem(new ItemId("i2"), box, 20);
        for (Class<? extends Item> type : List.of(Item.class, BoxItem.class)) {
            assertRebuilt(fixture, first, type);
            assertRebuilt(fixture, second, type);
        }
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadGraph(box).childModels(Item.class).stream()
                .sorted(Comparator.comparing(Item::count)).toList()).expectResult(List.of(first, second));
        fixture.getFluxzero().cache().clear();
        fixture.whenCommand(new CountItem(new ItemId("i2"))).expectSuccessfulResult().expectNoErrors();
        assertRebuilt(fixture, new BoxItem(new ItemId("i2"), box, 21), Item.class);
    }

    /** The returned collection may declare another type of the hierarchy than the Graph that the apply receives. */
    @ParameterizedTest @ValueSource(classes = {TouchDir.class, TouchDirByItself.class, TouchDirWithoutGraph.class, TouchDirs.class})
    void anUpdateMayReturnACollectionOfAnotherTypeOfTheHierarchy(Class<?> type) throws Exception {
        Object touch = type.getDeclaredConstructor(String.class).newInstance("d1");
        TestFixture fixture = fixture(false).registerHandlers(Entry.class, Dir.class, Leaf.class);
        fixture.givenCommands(new AddDir("d1", null), new AddDir("d2", "d1"), new AddLeaf("l1", "d1"))
                .whenExecuting(fz -> { Fluxzero.assertAndApply(touch); Fluxzero.assertAndApply(touch); })
                .expectNoErrors();
        for (Entry expected : List.of(new Dir("d1", null, 2), new Dir("d2", "d1", 2),
                                      new Leaf("l1", "d1", type == TouchDirs.class ? 0 : 2))) {
            assertRebuilt(fixture, expected, expected.entryId(), Entry.class);
            assertRebuilt(fixture, expected, expected.entryId(), expected.getClass());
        }
    }

    /** Only the stored subtype of the Model that a later update of the commit reads declares its applies. */
    @Test
    void aLaterUpdateMayReadAModelThroughItsSupertype() {
        TestFixture fixture = fixture(false).registerHandlers(Entry.class, Dir.class, Leaf.class);
        fixture.givenCommands(new AddDir("d1", null), new AddLeaf("l1", "d1"), new TouchDirByItself("d1"))
                .whenExecuting(fz -> Fluxzero.assertAndApply(new CopyLater("l1", "d1"))).expectNoErrors();
        assertRebuilt(fixture, new Leaf("l1", "d1", 11), "l1", Leaf.class);
    }

    /** The supertype may also be an ordinary class, and a snapshot may lie between the events that change it. */
    @ParameterizedTest @CsvSource({"1", "2", "3"})
    void aSnapshotMayPrecedeAnUpdateThatAlsoReturnsModelsOfTheStoredType(int updates) {
        BoxId box = new BoxId("b1");
        TestFixture fixture = fixture(false).givenCommands(
                new OpenBox(box), new AddCrate("c1", box), new AddCrate("c2", box));
        for (int i = 0; i < updates; i++) { fixture.givenCommands(new FillCrate(box, "c1")); }
        assertRebuilt(fixture, new SteelCrate("c1", box, updates), "c1", Crate.class);
        assertRebuilt(fixture, new SteelCrate("c2", box, 10 * updates), "c2", Crate.class);
    }

    /** Only the stored subtype declares the member, so the supertype has no apply for its update. */
    @ParameterizedTest @CsvSource({"false", "true"})
    void anUpdateThroughASupertypeSeesMembersOfTheStoredType(boolean ignoreUnknownEvents) {
        BoxId box = new BoxId("b1");
        TestFixture fixture = fixture(false).registerHandlers(Folder.class, DraftFolder.class)
                .givenCommands(new OpenBox(box));
        Object rename = ignoreUnknownEvents ? new RenameDraft(box, "a") : new Rename(box, "a");
        for (String id : List.of("a", "b")) {
            fixture.givenCommands(ignoreUnknownEvents ? new CreateDraftFolder(id, box) : new CreateFolder(id, box));
            fixture.given(fz -> Fluxzero.assertAndApply(ignoreUnknownEvents ? new AddNote(id, "p1") : new AddPage(id, "p1")));
        }
        fixture.givenCommands(rename);
        fixture.given(fz -> Fluxzero.assertAndApply(ignoreUnknownEvents ? new AddNote("a", "p2") : new AddPage("a", "p2")));
        fixture.givenCommands(rename);
        String first = "-renamed-renamed", second = "-with1-with2"; // the second name counts the members of the first
        if (ignoreUnknownEvents) {
            DraftFolder a = new DraftFolder("a", box, first, List.of(new Note("p1"), new Note("p2")));
            DraftFolder b = new DraftFolder("b", box, second, List.of(new Note("p1")));
            for (var type : List.of(Draft.class, DraftFolder.class)) {
                assertRebuilt(fixture, a, "a", type);
                assertRebuilt(fixture, b, "b", type);
            }
        } else {
            Folder a = new Folder("a", box, first, List.of(new Page("p1"), new Page("p2")));
            Folder b = new Folder("b", box, second, List.of(new Page("p1")));
            for (var type : List.of(Node.class, Folder.class)) {
                assertRebuilt(fixture, a, "a", type);
                assertRebuilt(fixture, b, "b", type);
            }
        }
    }

    /** A refused update may leave the deleted Model in the cache under the supertype that it was read by. */
    @Test
    void aModelDeletedByItsStoredTypeStaysReadableByItsSupertypeAfterRefusedUpdates() {
        BoxId box = new BoxId("b1");
        try (Fluxzero app = app(LocalClient.newInstance(null))) {
            for (Object update : List.of(new OpenBox(box), new CreateContainer("a", box), new Rename(box, "a"),
                                         new DeleteFolder("a"))) {
                app.execute(fc -> Fluxzero.assertAndApply(update));
            }
            for (Object refused : List.of(new CreateLink("a", box), new ReadName("a"))) {
                assertThrows(RuntimeException.class, () -> app.execute(fc -> Fluxzero.assertAndApply(refused)));
            }
            assertNull(app.<Object>apply(fc -> Fluxzero.loadGraph("a", Node.class).get()));
            assertNull(app.<Object>apply(fc -> Fluxzero.loadModel("a", Node.class).get()));
            assertNull(app.<Object>apply(fc -> Fluxzero.loadModel("a", Folder.class).get()));
        }
    }

    /** Neither a member of the stored type nor an event that no type knows makes each update read the store again. */
    @ParameterizedTest @CsvSource({"true", "false"})
    void eventsThatTheSupertypeCannotApplyDoNotAddReadsPerUpdate(boolean known) {
        assertEquals(eventReads(known, 10), eventReads(known, 40));
    }

    private static long eventReads(boolean known, int updates) {
        BoxId box = new BoxId("b1");
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero app = app(client)) {
            app.registerHandlers(Archive.class);
            app.execute(fc -> {
                for (Object update : List.of(new OpenBox(box), new CreateArchive("archive"),
                                             new CreateDraftFolder("a", box), new CreateDraftFolder("b", box))) {
                    Fluxzero.assertAndApply(update);
                }
                for (int i = 0; i < updates; i++) {
                    Fluxzero.assertAndApply(known ? new AddNote("a", "p" + i) : new MarkArchived("archive", "a"));
                    Fluxzero.assertAndApply(new RenameDraft(box, "a"));
                }
            });
        }
        EventStoreClient eventStore = spy(client.getEventStoreClient());
        LocalClient counting = spy(client);
        doReturn(eventStore).when(counting).getEventStoreClient();
        try (Fluxzero app = app(counting)) { // does not know the Archive that applied MarkArchived
            assertNotNull(app.<Object>apply(fc -> Fluxzero.loadModel("b", Draft.class).get()));
        }
        return mockingDetails(eventStore).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("getModelEvents")).count();
    }

    private static Fluxzero app(LocalClient client) {
        Fluxzero result = DefaultFluxzero.builder().makeApplicationInstance(false).disableKeepalive()
                .disableShutdownHook().build(client);
        result.registerHandlers(Box.class, Node.class, Folder.class, Link.class, Draft.class, DraftFolder.class);
        return result;
    }

    private static void assertRebuilt(TestFixture fixture, Item expected, Class<? extends Item> type) {
        assertRebuilt(fixture, expected, expected.itemId().toString(), type);
    }

    private static void assertRebuilt(TestFixture fixture, Object expected, String id, Class<?> type) {
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(id, type).get()).expectResult(expected);
    }

    /** Also if only the supertype is registered, or no type at all. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aGraphOfASubtypeUsesTheInheritedMethodsOnce(boolean async, boolean registered) {
        TestFixture fixture = fixture(async);
        if (registered) { fixture.registerHandlers(Pet.class); }
        fixture.givenCommands(new AdoptCat("tom", 1), new AdoptCat("kit", 10), new AdoptDog("rex", 5), new AdoptCat("leo", 1))
                .whenApplying(fc -> {
                    Graph<Pet> tom = Fluxzero.loadModel("tom", Pet.class);
                    tom.assertLegal(new FeedTwice("tom"));
                    return tom.assertAndApply(new FeedTwice("tom")).assertAndApply(new FeedLike("tom", "kit"))
                            .assertAndApply(new FeedBoth("tom", "rex")).get();
                })
                .expectResult(new Cat("tom", 14)).expectNoErrors()
                .expectThat(fc -> assertEquals(new Dog("rex", 6), Fluxzero.loadModel("rex", Pet.class).get()))
                // Only the record has these methods.
                .andThen().whenApplying(fc -> {
                    Fluxzero.loadModel("tom", Cat.class).assertAndApply(new GroomBoth("tom", "leo"));
                    return List.of(Fluxzero.loadModel("tom", Pet.class).get(), Fluxzero.loadModel("leo", Pet.class).get());
                }).expectResult(List.of(new Cat("tom", 114), new Cat("leo", 101))).expectNoErrors()
                // The other Model has a rule that neither the changed Model nor the supertype has.
                .andThen().givenCommands(new AdoptCat("fat", 2000))
                .whenExecuting(fc -> Fluxzero.loadModel("rex", Dog.class).assertAndApply(new FeedBoth("rex", "fat")))
                .expectExceptionalResult(IllegalCommandException.class)
                .andThen().whenExecuting(fc -> Fluxzero.loadModel("rex", Pet.class).stageChanges()
                        .assertAndApply(new AdoptAndFeed("rex", "new", 2000)).commit())
                .expectExceptionalResult(IllegalCommandException.class)
                // Neither has the supertype the member that this rule is about.
                .andThen().whenExecuting(fc -> Fluxzero.loadModel("rex", Dog.class).assertAndApply(new CallBoth("rex", "tom")))
                .expectExceptionalResult(IllegalCommandException.class)
                // An added update can add an update for a Model of yet another subtype, also if only that has the @Apply.
                .andThen().whenApplying(fc -> {
                    Fluxzero.loadModel("rex", Dog.class).assertAndApply(new StartFeeding("rex", "tom", "rex"));
                    return List.of(Fluxzero.loadModel("tom", Pet.class).get(), Fluxzero.loadModel("rex", Pet.class).get());
                })
                .expectResult(List.of(new Cat("tom", 115), new Dog("rex", 107))).expectNoErrors()
                // The supertype has no @Apply for its own Model, only for another one.
                .andThen().givenCommands(new AdoptLion("leo2"), new CountStrokes("count"))
                .whenApplying(fc -> {
                    Fluxzero.loadModel("tom", Cat.class).assertAndApply(new StrokeBoth("tom", "leo2", "count"));
                    return List.of(Fluxzero.loadModel("tom", Pet.class).get(), Fluxzero.loadModel("leo2", Pet.class).get(),
                                   Fluxzero.loadModel("count", Strokes.class).get());
                })
                // The update of the Graph itself changes only the Cat.
                .expectResult(List.of(new Cat("tom", 116), new Lion("leo2", 1), new Strokes("count", 1))).expectNoErrors();
    }

    /** Replay cannot tell which of the two is the Model of the Graph, because no property has the name of its ID. */
    @Test
    void anUpdateIsRefusedIfAnOlderRuntimeCannotTellTheSubtypeFromTheSupertype() {
        for (boolean older : new boolean[]{true, false}) {
            TestFixture fixture = TestFixture.createAsync(
                    DefaultFluxzero.builder(), older ? new WithoutOutcomesClient() : LocalClient.newInstance(null));
            fixture.registerHandlers(Pet.class).givenCommands(new AdoptCat("tom", 1), new AdoptCat("kit", 10))
                    .whenExecuting(fc -> Fluxzero.loadModel("tom", Cat.class).assertAndApply(new FeedCat(new CatId("tom"), "kit")));
            assertEquals(new Cat("tom", older ? 1 : 11), fixture.getFluxzero().apply(fc -> {
                fc.cache().clear();
                return Fluxzero.loadModel("tom", Cat.class).get();
            }));
            // An inherited method that returns the supertype changes its own Model.
            assertEquals(new Cat("kit", older ? 11 : 21), fixture.getFluxzero().apply(fc -> {
                Fluxzero.assertAndApply(new FeedLike("kit", "tom"));
                fc.cache().clear();
                return Fluxzero.loadModel("kit", Cat.class).get();
            }));
        }
    }

    static class CatId extends Id<Cat> { CatId(String id) { super(id); } }
    record FeedCat(CatId cat, String other) {
        @Apply Cat apply(Cat cat, @Association("other") Pet other) { return new Cat(cat.petId(), cat.meals() + other.meals()); }
    }
    @Model(searchable = false) sealed interface Pet permits Feline, Dog {
        @EntityId String petId();
        int meals();
        @InterceptApply default List<Feed> intercept(FeedTwice update) { return List.of(new Feed(petId()), new Feed(petId())); }
        @InterceptApply default List<Feed> intercept(FeedBoth update) { return List.of(new Feed(petId()), new Feed(update.other())); }
        @InterceptApply default List<Call> intercept(CallBoth update) {
            return List.of(new Call(petId(), "none"), new Call(update.other(), update.other() + "-bell"));
        }
        @Apply default Pet apply(Call update) { return this; }
        @InterceptApply default List<Object> intercept(AdoptAndFeed update) {
            return List.of(new AdoptCat(update.other(), update.meals()), new Feed(update.other()));
        }
        @Apply default Pet apply(Feed update) {
            return this instanceof Dog ? new Dog(petId(), meals() + 1) : new Cat(petId(), meals() + 1);
        }
        @Apply default Pet apply(FeedLike update, @Association("other") Pet other) { return new Cat(petId(), meals() + other.meals()); }
    }
    sealed interface Feline extends Pet permits Cat, Lion {
        @Apply default Feline apply(Stroke update) {
            return this instanceof Lion ? new Lion(petId(), meals() + 1) : new Cat(petId(), meals() + 1);
        }
    }
    record Lion(String petId, int meals) implements Feline {}
    record AdoptLion(String petId) { @Apply Lion apply() { return new Lion(petId, 0); } }
    @Model(searchable = false) record Strokes(@EntityId String countId, int strokes) {}
    record CountStrokes(String countId) { @Apply Strokes apply() { return new Strokes(countId, 0); } }
    record Stroke(String petId, String countId) {
        @Apply Strokes apply(Strokes count) { return new Strokes(countId, count.strokes() + 1); }
    }
    record StrokeBoth(String petId, String other, String countId) {
        @InterceptApply List<Stroke> intercept() { return List.of(new Stroke(petId, countId), new Stroke(other, countId)); }
    }
    record Cat(String petId, int meals, @Member Bell bell) implements Feline {
        Cat(String petId, int meals) { this(petId, meals, new Bell(petId + "-bell")); }
        @InterceptApply List<Groom> intercept(GroomBoth update) { return List.of(new Groom(petId), new Groom(update.other())); }
        @Apply Cat apply(Groom update) { return new Cat(petId, meals + 100); }
        @AssertLegal void check(Feed update) { if (meals > 1000) { throw new IllegalCommandException("overfed"); } }
    }
    record Groom(String petId) {}
    record GroomBoth(String petId, String other) {}
    record Dog(String petId, int meals) implements Pet {
        @Apply Dog apply(Fetch update) { return new Dog(petId, meals + 100); }
    }
    record Fetch(String petId) {}
    record AdoptDog(String petId, int meals) { @Apply Dog apply() { return new Dog(petId, meals); } }
    record FeedBoth(String petId, String other) {}
    record Bell(@EntityId String bellId) {}
    record Call(String petId, String bellId) {
        @AssertLegal void check(Bell bell) { throw new IllegalCommandException("already has a bell"); }
    }
    record CallBoth(String petId, String other) {}
    record AdoptAndFeed(String petId, String other, int meals) {}
    record StartFeeding(String petId, String first, String second) {
        @InterceptApply FeedInTurn intercept() { return new FeedInTurn(first, second); }
    }
    record FeedInTurn(String petId, String next) {
        @Apply Pet apply(Pet pet) { return pet; }
        @InterceptApply List<Object> intercept() { return List.of(this, new Feed(petId), new Feed(next), new Fetch(next)); }
    }
    record AdoptCat(String petId, int meals) { @Apply Cat apply() { return new Cat(petId, meals); } }
    record Feed(String petId) {}
    record FeedTwice(String petId) {}
    record FeedLike(String petId, String other) {}

    static TestFixture fixture(boolean async) { return async ? TestFixture.createAsync() : TestFixture.create(); }

    static class AccountId extends Id<Account> { AccountId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Account { @EntityId AccountId accountId(); int deposits(); }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record Savings(@EntityId AccountId accountId, int deposits) implements Account {}
    record OpenSavings(AccountId accountId) { @Apply Savings apply() { return new Savings(accountId, 0); } }
    record Deposit(AccountId accountId) {
        @Apply Account apply(Account account) { return new Savings(accountId, account.deposits() + 1); }
    }
    record DepositSavings(AccountId accountId) {
        @Apply Savings apply(Savings savings) { return new Savings(accountId, savings.deposits() + 1); }
    }
    record Close(AccountId accountId) { @Apply Account apply(Account account) { return null; } }

    static class ListedId extends Id<Listed> { ListedId(String id) { super(id); } }
    @Model(persistence = ModelPersistence.DOCUMENT) interface Listed { @EntityId ListedId listedId(); int relisted(); }
    @Model(persistence = ModelPersistence.DOCUMENT)
    record ListedSavings(@EntityId ListedId listedId, int relisted) implements Listed {}
    record OpenListed(ListedId listedId) { @Apply ListedSavings apply() { return new ListedSavings(listedId, 0); } }
    record Relist(ListedId listedId) {
        @Apply Listed apply(Listed listed) { return new ListedSavings(listedId, listed.relisted() + 1); }
    }

    static class PlanId extends Id<Plan> { PlanId(String id) { super(id); } }
    @Model(searchable = false) interface Plan { @EntityId PlanId planId(); int extensions(); }
    @Model(searchable = false) record YearPlan(@EntityId PlanId planId, int extensions) implements Plan {}
    @Model(searchable = false) record MonthPlan(@EntityId PlanId planId, int extensions) implements Plan {}
    record OpenPlan(PlanId planId) { @Apply YearPlan apply() { return new YearPlan(planId, 0); } }
    record OpenAnyPlan(PlanId planId) { @Apply Plan apply() { return new YearPlan(planId, 0); } }
    record Extend(PlanId planId) {
        @Apply Plan apply(Plan plan) { return new YearPlan(planId, plan.extensions() + 1); }
    }
    record ExtendYearPlan(PlanId planId) {
        @Apply YearPlan apply(YearPlan plan) { return new YearPlan(planId, plan.extensions() + 1); }
    }
    record ExtendMonthPlan(PlanId planId) {
        @Apply MonthPlan apply(MonthPlan plan) { return new MonthPlan(planId, plan.extensions() + 1); }
    }
    record Review(PlanId planId) {
        static final AtomicInteger calls = new AtomicInteger();
        static volatile boolean failing;

        @Apply Plan apply(Plan plan) {
            calls.incrementAndGet();
            if (failing) { throw new IllegalStateException("review failed"); }
            return new YearPlan(planId, plan.extensions() + 1);
        }
    }
    record Cancel(PlanId planId) { @Apply Plan apply(Plan plan) { return null; } }

    static class VehicleId extends Id<Vehicle> { VehicleId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    @Getter @AllArgsConstructor @EqualsAndHashCode @ToString
    static class Vehicle { @EntityId VehicleId vehicleId; int km; }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    @Getter @EqualsAndHashCode(callSuper = true) @ToString(callSuper = true)
    static class Truck extends Vehicle {
        int load;
        @ConstructorProperties({"vehicleId", "km", "load"})
        Truck(VehicleId vehicleId, int km, int load) { super(vehicleId, km); this.load = load; }
    }
    record OpenTruck(VehicleId vehicleId) { @Apply Truck apply() { return new Truck(vehicleId, 0, 5); } }
    record OpenVehicle(VehicleId vehicleId) { @Apply Vehicle apply() { return new Vehicle(vehicleId, 0); } }

    static class CarId extends Id<Car> { CarId(String id) { super(id); } }
    @Model(searchable = false) @Getter @AllArgsConstructor @EqualsAndHashCode @ToString
    static class Car { @EntityId CarId carId; int km; }
    @Model(searchable = false) @Getter @EqualsAndHashCode(callSuper = true) @ToString(callSuper = true)
    static class Taxi extends Car {
        int fares;
        @ConstructorProperties({"carId", "km", "fares"})
        Taxi(CarId carId, int km, int fares) { super(carId, km); this.fares = fares; }
    }
    record OpenTaxi(CarId carId) { @Apply Taxi apply() { return new Taxi(carId, 0, 5); } }
    record OpenCar(CarId carId) { @Apply Car apply() { return new Car(carId, 0); } }

    static class LogId extends Id<Log> { LogId(String id) { super(id); } }
    @Model(searchable = false, snapshotPeriod = 2) interface Log { @EntityId LogId logId(); int entries(); }
    @Model(searchable = false, snapshotPeriod = 2) record DayLog(@EntityId LogId logId, int entries) implements Log {}
    record OpenLog(LogId logId) { @Apply DayLog apply() { return new DayLog(logId, 0); } }
    record Append(LogId logId) { @Apply Log apply(Log log) { return new DayLog(logId, log.entries() + 1); } }

    static class BoxId extends Id<Box> { BoxId(String id) { super(id); } }
    static class ItemId extends Id<Item> { ItemId(String id) { super(id); } }
    static class SlipId extends Id<Slip> { SlipId(String id) { super(id); } }
    @Model(searchable = false) record Box(@EntityId BoxId boxId) {
        @Apply List<BoxItem> others(CountItemByBox update, Graph<Box> box) { return countOthers(box, update.itemId()); }
    }
    record OpenBox(BoxId boxId) { @Apply Box apply() { return new Box(boxId); } }
    @Model(searchable = false) interface Item { @EntityId ItemId itemId(); BoxId boxId(); int count(); }
    @Model(searchable = false)
    record BoxItem(@EntityId ItemId itemId, @Parent BoxId boxId, int count) implements Item {}
    record AddItem(ItemId itemId, BoxId boxId) { @Apply BoxItem apply() { return new BoxItem(itemId, boxId, 0); } }
    record CountItem(ItemId itemId) {
        @Apply Item apply(Item item) { return new BoxItem(itemId, item.boxId(), item.count() + 1); }
    }
    record CountItemOfBox(BoxId boxId, ItemId itemId) {
        @Apply Item apply(Item item) { return new BoxItem(itemId, item.boxId(), item.count() + 1); }
        @Apply List<BoxItem> others(Graph<Box> box) { return countOthers(box, itemId); }
    }
    record CountItemByBox(BoxId boxId, ItemId itemId) {
        @Apply Item apply(Item item) { return new BoxItem(itemId, item.boxId(), item.count() + 1); }
    }
    static List<BoxItem> countOthers(Graph<Box> box, ItemId counted) {
        return box.childModels(Item.class).stream().filter(item -> !item.itemId().equals(counted))
                .map(item -> new BoxItem(item.itemId(), item.boxId(), item.count() + 10)).toList();
    }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Slip { @EntityId SlipId slipId(); BoxId boxId(); int count(); }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record BoxSlip(@EntityId SlipId slipId, @Parent BoxId boxId, int count) implements Slip {}
    record AddSlip(SlipId slipId, BoxId boxId) { @Apply BoxSlip apply() { return new BoxSlip(slipId, boxId, 0); } }
    record CountSlip(SlipId slipId) {
        @Apply Slip apply(Slip slip) { return new BoxSlip(slipId, slip.boxId(), slip.count() + 1); }
    }

    @Model(searchable = false) sealed interface Entry permits Dir, Leaf { @EntityId String entryId(); int touched(); }
    @Model(searchable = false)
    record Dir(@EntityId String entryId, @Parent(Entry.class) String parentId, int touched) implements Entry {
        @Apply List<Entry> touch(TouchDirByItself update, Graph<Dir> self) { return touchAll(self); }
        @Apply List<Entry> touch(TouchDirWithoutGraph update) { return touchAll(Fluxzero.loadGraph(entryId, Dir.class)); }
    }
    @Model(searchable = false)
    record Leaf(@EntityId String entryId, @Parent(Entry.class) String parentId, int touched) implements Entry {}
    record AddDir(String entryId, String parentId) { @Apply Dir apply() { return new Dir(entryId, parentId, 0); } }
    record AddLeaf(String entryId, String parentId) { @Apply Leaf apply() { return new Leaf(entryId, parentId, 0); } }
    record TouchDir(String entryId) { @Apply List<Entry> apply(Graph<Dir> dir) { return touchAll(dir); } }
    record TouchDirByItself(String entryId) {}
    record TouchDirWithoutGraph(String entryId) {}
    record TouchDirs(String entryId) {
        @Apply List<Dir> apply(Graph<Entry> entry) {
            return touchAll(entry).stream().filter(Dir.class::isInstance).map(Dir.class::cast).toList();
        }
    }
    record CopyLater(String leafId, String dirId) {
        @InterceptApply List<Object> split() { return List.of(new AddLeaf("l2", dirId), new CopyTouched(leafId, dirId)); }
    }
    record CopyTouched(String entryId, String dirId) {
        @Apply Leaf apply(Leaf leaf) {
            return new Leaf(entryId, leaf.parentId(), 10 + Fluxzero.loadModel(dirId, Entry.class).get().touched());
        }
    }
    static List<Entry> touchAll(Graph<? extends Entry> dir) {
        return Stream.concat(Stream.of(dir.get()), dir.childModels(Entry.class).stream()).<Entry>map(entry -> switch (entry) {
            case Dir d -> new Dir(d.entryId(), d.parentId(), d.touched() + 1);
            case Leaf l -> new Leaf(l.entryId(), l.parentId(), l.touched() + 1);
        }).toList();
    }

    static class CardId extends Id<Card> { CardId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Card { @EntityId CardId cardId(); @Alias String number(); int uses(); }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record DebitCard(@EntityId CardId cardId, @Alias String number, int uses) implements Card {}
    record IssueCard(CardId cardId, String number) {
        @Apply DebitCard apply() { return new DebitCard(cardId, number, 0); }
    }
    record UseCard(CardId cardId) {
        @Apply Card apply(Card card) { return new DebitCard(cardId, card.number(), card.uses() + 1); }
    }

    @Model(searchable = false, snapshotPeriod = 2) @Getter @AllArgsConstructor @EqualsAndHashCode @ToString
    static class Crate { @EntityId String crateId; @Parent BoxId boxId; int items; }
    @EqualsAndHashCode(callSuper = true) @ToString(callSuper = true)
    static class SteelCrate extends Crate {
        @ConstructorProperties({"crateId", "boxId", "items"})
        SteelCrate(String crateId, BoxId boxId, int items) { super(crateId, boxId, items); }
    }
    record AddCrate(String crateId, BoxId boxId) { @Apply SteelCrate apply() { return new SteelCrate(crateId, boxId, 0); } }
    record FillCrate(BoxId boxId, String crateId) {
        @Apply Crate apply(Crate crate) { return new SteelCrate(crateId, boxId, crate.getItems() + 1); }
        @Apply List<SteelCrate> others(Graph<Box> box) {
            return box.childModels(Crate.class).stream().filter(other -> !other.getCrateId().equals(crateId))
                    .map(other -> new SteelCrate(other.getCrateId(), boxId, other.getItems() + 10)).toList();
        }
    }

    @Model(searchable = false, snapshotPeriod = 2)
    sealed interface Node permits Container, Link { @EntityId String nodeId(); }
    sealed interface Container extends Node permits Folder {}
    record Folder(@EntityId String nodeId, @Parent BoxId boxId, String name, @Member List<Page> members)
            implements Container {
        Folder renamed(String suffix) { return new Folder(nodeId, boxId, name + suffix, members); }
    }
    record Link(@EntityId String nodeId, @Parent BoxId boxId) implements Node {}
    record Page(@EntityId String pageId) {}
    record CreateFolder(String nodeId, BoxId boxId) {
        @Apply Node apply() { return new Folder(nodeId, boxId, "", List.of()); }
    }
    record CreateContainer(String nodeId, BoxId boxId) {
        @Apply Container apply() { return new Folder(nodeId, boxId, "", List.of()); }
    }
    record CreateLink(String nodeId, BoxId boxId) { @Apply Link apply() { return new Link(nodeId, boxId); } }
    record AddPage(String nodeId, String pageId) { @Apply Page apply() { return new Page(pageId); } }
    record DeleteFolder(String nodeId) { @Apply Folder apply(Folder folder) { return null; } }
    record ReadName(String nodeId) {
        @Apply Node apply(Graph<Node> node) { return ((Folder) node.get()).renamed("-read"); }
    }
    record Rename(BoxId boxId, String nodeId) {
        @Apply Node apply(Node node) { return ((Folder) node).renamed("-renamed"); }
        @Apply List<Folder> others(Graph<Box> box, Node renamed) {
            return box.childModels(Folder.class).stream().filter(other -> !other.nodeId().equals(nodeId))
                    .map(other -> other.renamed("-with" + ((Folder) renamed).members().size())).toList();
        }
    }

    @Model(searchable = false, ignoreUnknownEvents = true)
    sealed interface Draft permits DraftFolder { @EntityId String draftId(); }
    record DraftFolder(@EntityId String draftId, @Parent BoxId boxId, String name, @Member List<Note> members)
            implements Draft {
        DraftFolder renamed(String suffix) { return new DraftFolder(draftId, boxId, name + suffix, members); }
    }
    record Note(@EntityId String noteId) {}
    record CreateDraftFolder(String draftId, BoxId boxId) {
        @Apply Draft apply() { return new DraftFolder(draftId, boxId, "", List.of()); }
    }
    record AddNote(String draftId, String noteId) { @Apply Note apply() { return new Note(noteId); } }
    record RenameDraft(BoxId boxId, String draftId) {
        @Apply Draft apply(Draft draft) { return ((DraftFolder) draft).renamed("-renamed"); }
        @Apply List<DraftFolder> others(Graph<Box> box, Draft renamed) {
            return box.childModels(DraftFolder.class).stream().filter(other -> !other.draftId().equals(draftId))
                    .map(other -> other.renamed("-with" + ((DraftFolder) renamed).members().size())).toList();
        }
    }
    @Model(searchable = false) record Archive(@EntityId String archiveId) {
        @Apply Draft apply(MarkArchived mark, Draft draft) { return draft; }
    }
    record CreateArchive(String archiveId) { @Apply Archive apply() { return new Archive(archiveId); } }
    record MarkArchived(String archiveId, String draftId) {}
}
