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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.beans.ConstructorProperties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    @Model(searchable = false) record Box(@EntityId BoxId boxId) {}
    record OpenBox(BoxId boxId) { @Apply Box apply() { return new Box(boxId); } }
    @Model(searchable = false) interface Item { @EntityId ItemId itemId(); BoxId boxId(); int count(); }
    @Model(searchable = false)
    record BoxItem(@EntityId ItemId itemId, @Parent BoxId boxId, int count) implements Item {}
    record AddItem(ItemId itemId, BoxId boxId) { @Apply BoxItem apply() { return new BoxItem(itemId, boxId, 0); } }
    record CountItem(ItemId itemId) {
        @Apply Item apply(Item item) { return new BoxItem(itemId, item.boxId(), item.count() + 1); }
    }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Slip { @EntityId SlipId slipId(); BoxId boxId(); int count(); }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record BoxSlip(@EntityId SlipId slipId, @Parent BoxId boxId, int count) implements Slip {}
    record AddSlip(SlipId slipId, BoxId boxId) { @Apply BoxSlip apply() { return new BoxSlip(slipId, boxId, 0); } }
    record CountSlip(SlipId slipId) {
        @Apply Slip apply(Slip slip) { return new BoxSlip(slipId, slip.boxId(), slip.count() + 1); }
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
}
