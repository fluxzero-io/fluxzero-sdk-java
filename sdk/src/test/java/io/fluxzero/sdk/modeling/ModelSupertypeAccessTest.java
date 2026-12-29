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

import java.beans.ConstructorProperties;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A command may declare the abstract supertype of a Model as its write target, and a Model may be loaded by that
 * supertype. Events, cached values and documents belong to the stored concrete type, so both resolve it.
 */
class ModelSupertypeAccessTest {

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

    private static void assertRebuilt(TestFixture fixture, Item expected, Class<? extends Item> type) {
        assertRebuilt(fixture, expected, expected.itemId().toString(), type);
    }

    private static void assertRebuilt(TestFixture fixture, Object expected, String id, Class<?> type) {
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(id, type).get()).expectResult(expected);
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
    @Model(searchable = false) record Strokes(@EntityId String countId, int strokes) {}
    record Stroke(String petId, String countId) {
        @Apply Strokes apply(Strokes count) { return new Strokes(countId, count.strokes() + 1); }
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
    record FeedBoth(String petId, String other) {}
    record Bell(@EntityId String bellId) {}
    record Call(String petId, String bellId) {
        @AssertLegal void check(Bell bell) { throw new IllegalCommandException("already has a bell"); }
    }
    record CallBoth(String petId, String other) {}
    record AdoptAndFeed(String petId, String other, int meals) {}
    record AdoptCat(String petId, int meals) { @Apply Cat apply() { return new Cat(petId, meals); } }
    record Feed(String petId) {}
    record FeedTwice(String petId) {}
    record FeedLike(String petId, String other) {}

    static TestFixture fixture(boolean async) { return async ? TestFixture.createAsync() : TestFixture.create(); }

    static class AccountId extends Id<Account> { AccountId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Account { @EntityId AccountId accountId(); int deposits(); }

    static class ListedId extends Id<Listed> { ListedId(String id) { super(id); } }
    @Model(persistence = ModelPersistence.DOCUMENT) interface Listed { @EntityId ListedId listedId(); int relisted(); }

    static class PlanId extends Id<Plan> { PlanId(String id) { super(id); } }
    @Model(searchable = false) interface Plan { @EntityId PlanId planId(); int extensions(); }
    @Model(searchable = false) record YearPlan(@EntityId PlanId planId, int extensions) implements Plan {}
    record OpenAnyPlan(PlanId planId) { @Apply Plan apply() { return new YearPlan(planId, 0); } }
    record Extend(PlanId planId) {
        @Apply Plan apply(Plan plan) { return new YearPlan(planId, plan.extensions() + 1); }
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
    record CountItemByBox(BoxId boxId, ItemId itemId) {
        @Apply Item apply(Item item) { return new BoxItem(itemId, item.boxId(), item.count() + 1); }
    }
    static List<BoxItem> countOthers(Graph<Box> box, ItemId counted) {
        return box.childModels(Item.class).stream().filter(item -> !item.itemId().equals(counted))
                .map(item -> new BoxItem(item.itemId(), item.boxId(), item.count() + 10)).toList();
    }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Slip { @EntityId SlipId slipId(); BoxId boxId(); int count(); }

    @Model(searchable = false) sealed interface Entry permits Dir, Leaf { @EntityId String entryId(); int touched(); }
    @Model(searchable = false)
    record Dir(@EntityId String entryId, @Parent(Entry.class) String parentId, int touched) implements Entry {
        @Apply List<Entry> touch(TouchDirByItself update, Graph<Dir> self) { return touchAll(self); }
        @Apply List<Entry> touch(TouchDirWithoutGraph update) { return touchAll(Fluxzero.loadGraph(entryId, Dir.class)); }
    }
    @Model(searchable = false)
    record Leaf(@EntityId String entryId, @Parent(Entry.class) String parentId, int touched) implements Entry {}
    record TouchDirByItself(String entryId) {}
    record TouchDirWithoutGraph(String entryId) {}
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
    record AddPage(String nodeId, String pageId) { @Apply Page apply() { return new Page(pageId); } }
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
}
