/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Collections;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A Model of which the type is a sealed interface is one Model, whatever subtype is stored. An update finds that Model
 * by its ID, and then uses the methods that the stored record declares or inherits. It must not matter which of the types
 * are registered, with which type a Graph is loaded, or how the update is made.
 * <p>
 * To cover another registration, update, rule or route, add it to the enum: all combinations with it are then made.
 */
class ModelSubtypeTest {

    enum Registered {
        NOTHING, SUPERTYPE(Pet.class), RECORDS(Cat.class, Lion.class, Dog.class),
        ALL(Pet.class, Feline.class, Cat.class, Lion.class, Dog.class);

        final Object[] types;

        Registered(Object... types) { this.types = types; }
    }

    /** Where the {@code @Apply} of the update is declared. Each update also exists as one that changes another Model too. */
    enum Update {
        ON_SUPERTYPE(Feed::new, FeedAndCount::new), ON_MIDDLE_TYPE(Stroke::new, StrokeAndCount::new),
        ON_ONE_RECORD(Groom::new, GroomAndCount::new), ON_EACH_RECORD(Wash::new, WashAndCount::new),
        ON_UPDATE(Weigh::new, WeighAndCount::new), ON_UPDATE_FOR_EACH_RECORD(Brush::new, BrushAndCount::new),
        ON_MEMBER(Throw::new, ThrowAndCount::new),
        ON_OPEN_MEMBER(Chew::new, ChewAndCount::new);

        final BiFunction<String, String, Object> single, counted;

        Update(BiFunction<String, String, Object> single, BiFunction<String, String, Object> counted) {
            this.single = single;
            this.counted = counted;
        }

        boolean accepts(Class<? extends Pet> type) {
            return this == ON_MIDDLE_TYPE ? Feline.class.isAssignableFrom(type) : this != ON_ONE_RECORD || type == Cat.class;
        }
    }

    /** Which rule refuses the update: every pet with this many points is refused by the rule that is declared there. */
    enum Rule {
        NONE(0), ON_RECORD(100), ON_MIDDLE_TYPE(200), ON_SUPERTYPE(300), ON_UPDATE(400);

        final int points;

        Rule(int points) { this.points = points; }

        boolean refuses(Class<? extends Pet> type) {
            return this == ON_RECORD ? type == Cat.class : this == ON_MIDDLE_TYPE ? Feline.class.isAssignableFrom(type) : this != NONE;
        }
    }

    enum Route {
        COMMAND, DIRECT, ADDED_BY_UPDATE, ADDED_BY_SUPERTYPE, ADDED_BY_RECORD, ADDED_TWICE,
        GRAPH, GRAPH_OF_SUPERTYPE, STAGED, GRAPH_ADDED_BY_UPDATE, GRAPH_ADDED_BY_SUPERTYPE, GRAPH_ADDED_BY_RECORD,
        GRAPH_ADDED_TWICE;

        boolean usesGraph() { return ordinal() >= GRAPH.ordinal(); }

        boolean adds() { return name().contains("ADDED"); }

        /** The update that a sender gives. The sender is another pet, of which the interceptor adds the update. */
        Object sent(String sender, String walker, Object update) {
            return switch (name().replace("GRAPH_", "")) {
                case "ADDED_BY_UPDATE" -> new Send(sender, List.of(update));
                case "ADDED_BY_SUPERTYPE" -> new SendByPet(sender, List.of(update));
                case "ADDED_BY_RECORD" -> new SendByRecord(sender, List.of(update));
                case "ADDED_TWICE" -> new Send(sender, List.of(new Walk(walker, List.of(update))));
                default -> update;
            };
        }

        Then<?> when(Given<?> fixture, String modelId, Class<? extends Pet> type, Object update) {
            return this == COMMAND ? fixture.whenCommand(update) : fixture.whenExecuting(fc -> apply(modelId, type, update));
        }

        private void apply(String modelId, Class<? extends Pet> type, Object update) {
            switch (this) {
                case STAGED -> Fluxzero.loadModel(modelId, Pet.class).stageChanges().assertAndApply(update).commit();
                case GRAPH_OF_SUPERTYPE -> Fluxzero.loadModel(modelId, Pet.class).assertAndApply(update);
                default -> {
                    if (usesGraph()) { Fluxzero.loadModel(modelId, type).assertAndApply(update); }
                    else { Fluxzero.assertAndApply(update); }
                }
            }
        }
    }

    @ParameterizedTest(name = "registered={0}, async={1}")
    @CsvSource({"NOTHING,false", "SUPERTYPE,false", "SUPERTYPE,true", "RECORDS,false", "ALL,false", "ALL,true"})
    void anUpdateUsesTheMethodsOfTheStoredType(Registered registered, boolean async) {
        Given<?> fixture = async ? TestFixture.createAsync(registered.types) : TestFixture.create(registered.types);
        Expected expected = new Expected();
        for (Route route : Route.values()) {
            for (Update update : Update.values()) {
                // Without a Graph, the methods of a Model that is not registered are only known if the update names it.
                if (registered == Registered.NOTHING && !route.usesGraph()
                    && (!update.name().startsWith("ON_UPDATE") || route.adds() && route != Route.ADDED_BY_UPDATE)) {
                    continue;
                }
                // A command is not handled automatically if only a member of an open type has an @Apply for it.
                if (route == Route.COMMAND && update == Update.ON_OPEN_MEMBER) { continue; }
                for (Class<? extends Pet> type : List.of(Cat.class, Lion.class, Dog.class)) {
                    if (!update.accepts(type)) { continue; }
                    for (Class<? extends Pet> senderType : route.adds() ? List.of(Cat.class, Dog.class) : List.<Class<? extends Pet>>of(type)) {
                        for (Rule rule : Rule.values()) {
                            fixture = expected.run(fixture, route, update, type, senderType, rule, rule == Rule.NONE);
                            if (rule == Rule.NONE) {
                                fixture = expected.run(fixture, route, update, type, senderType, rule, false);
                            }
                        }
                    }
                }
            }
        }
        fixture.whenExecuting(fc -> fc.cache().clear()).expectThat(fc -> expected.check("rebuilt", expected.models.keySet()));
        assertEquals("", String.join("\n", expected.differences));
    }

    /** An update of which each {@code @Apply} is for another record, or gives another record, than the one that is stored. */
    enum Unsuitable {
        RETURNS_RECORD(CleanOther::new), RETURNS_SUPERTYPE(TrainOther::new), RETURNS_STORED_RECORD(BecomeCat::new),
        FACTORY(AdoptOther::new), OF_UPDATE(TeachOther::new), OF_UPDATE_AS_SUPERTYPE(TeachOtherAsPet::new),
        OF_UPDATE_FOR_OTHER_RECORDS(TeachOthers::new);

        final Function<String, Object> update;

        Unsuitable(Function<String, Object> update) { this.update = update; }
    }

    /** Every route refuses it. It would otherwise be accepted without a change. */
    @ParameterizedTest
    @CsvSource({"SUPERTYPE,false", "SUPERTYPE,true", "RECORDS,false", "ALL,false", "ALL,true"})
    void anUpdateForAnotherRecordIsRefused(Registered registered, boolean async) {
        List<String> differences = new ArrayList<>();
        (async ? TestFixture.createAsync(registered.types) : TestFixture.create(registered.types)).whenExecuting(fc -> {
            for (Unsuitable unsuitable : Unsuitable.values()) {
                String id = unsuitable.name();
                Object update = unsuitable.update.apply(id);
                Cat stored = new Cat(id, 1, 0, List.of(), List.of());
                Fluxzero.loadModel(id, Pet.class).update(ignored -> stored);
                Map<String, Runnable> routes = new LinkedHashMap<>();
                routes.put("command", () -> Fluxzero.sendCommandAndWait(update));
                routes.put("direct", () -> Fluxzero.assertAndApply(update));
                routes.put("assertLegal", () -> Fluxzero.assertLegal(update));
                for (Class<? extends Pet> type : List.of(Pet.class, Cat.class)) {
                    String graph = "Graph of " + type.getSimpleName();
                    routes.put(graph, () -> Fluxzero.loadModel(id, type).assertAndApply(update));
                    routes.put(graph + " without rules", () -> Fluxzero.loadModel(id, type).apply(update));
                    routes.put(graph + " assertLegal", () -> Fluxzero.loadModel(id, type).assertLegal(update));
                    routes.put(graph + " staged", () -> Fluxzero.loadModel(id, type).stageChanges().apply(update));
                }
                routes.forEach((route, action) -> {
                    try {
                        action.run();
                        differences.add(id + " " + route + " was accepted");
                    } catch (Throwable expected) {
                        // Which error it is depends on the route.
                    }
                });
                if (!stored.equals(Fluxzero.loadModel(id, Pet.class).get())) { differences.add(id + " was changed"); }
            }
        }).expectSuccessfulResult();
        assertEquals("", String.join("\n", differences));
    }

    enum RegisteredVessels {
        SUPERTYPE(Harbor.class, Vessel.class), RECORDS(Harbor.class, Canoe.class, Ferry.class),
        ALL(Harbor.class, Vessel.class, Canoe.class, Ferry.class);

        final Object[] types;

        RegisteredVessels(Object... types) { this.types = types; }
    }

    /** What a record has in addition to its sealed interface: members, an alias, a parent, and rules for its children. */
    @ParameterizedTest
    @EnumSource
    void aRecordCanDeclareMoreThanItsInterface(RegisteredVessels registered) {
        var builder = DefaultFluxzero.builder().replacePropertySource(source -> new SimplePropertySource(
                Map.of("fluxzero.model.aliasTargets", "true")));
        TestFixture.create(builder, registered.types).whenExecuting(fc -> {
            Fluxzero.sendCommandAndWait(new CreateHarbor("harbor", 1));
            Fluxzero.sendCommandAndWait(new BuildFerry("ferry", "FE-1", "harbor"));
            Fluxzero.sendCommandAndWait(new BuildCanoe("canoe"));
            Fluxzero.sendCommandAndWait(new AddDeck("ferry", "deck"));
            Fluxzero.sendCommandAndWait(new PaintDeck("ferry", "deck", "red"));
            Fluxzero.assertAndApply(new Sail("ferry"));
            Fluxzero.assertAndApply(new Sail("canoe"));
            Fluxzero.assertAndApply(new SailByNumber("FE-1"));
            Fluxzero.loadModel("ferry", Vessel.class).assertAndApply(new Sail("ferry"));
            // A canoe has no decks.
            assertThrows(IllegalCommandException.class, () -> Fluxzero.sendCommandAndWait(new AddDeck("canoe", "deck")));
            Fluxzero.assertAndApply(new Dock("ferry"));
            // The harbor of the ferry has a rule for the vessels in it. It precedes the update.
            Fluxzero.sendCommandAndWait(new CloseHarbor("harbor"));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new Sail("ferry")));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new SailByNumber("FE-1")));
            assertThrows(IllegalCommandException.class,
                         () -> Fluxzero.loadModel("ferry", Vessel.class).assertAndApply(new Sail("ferry")));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new Dock("ferry")));
            Fluxzero.assertAndApply(new Sail("canoe"));
            for (int i = 0; i < 2; i++) {
                assertEquals(new Ferry("ferry", 4, "FE-1", "harbor", List.of(new Deck("deck", "red"))),
                             Fluxzero.loadModel("ferry", Vessel.class).get());
                assertEquals(new Canoe("canoe", 2), Fluxzero.loadModel("canoe", Vessel.class).get());
                fc.cache().clear();
            }
            Fluxzero.sendCommandAndWait(new RemoveHarbor("harbor"));
            assertNull(Fluxzero.loadModel("ferry", Vessel.class).get());
        }).expectSuccessfulResult();
    }

    /** An ID without a Model has no type yet, whichever type it was looked up as. */
    @ParameterizedTest
    @ValueSource(strings = {"events", "document", "snapshots", "uncached"})
    void anAbsentModelCanBeLookedUpAsAnyType(String storage) {
        Map<String, List<Class<?>>> types = Map.of(
                "events", List.of(Truck.class, Car.class, Van.class), "document", List.of(TruckDocument.class, CarDocument.class, VanDocument.class),
                "snapshots", List.of(TruckSnapshot.class, CarSnapshot.class, VanSnapshot.class), "uncached", List.of(UncachedTruck.class, UncachedCar.class, UncachedVan.class));
        List<String> differences = new ArrayList<>();
        TestFixture.createAsync(Tally.class).whenExecuting(fc -> {
            int number = 0;
            for (Class<?> first : types.get(storage)) {
                for (Class<?> second : types.get(storage)) {
                    for (String between : List.of("nothing", "other model", "empty cache")) {
                        String id = "id" + number++;
                        try {
                            assertTrue(Fluxzero.loadModel(id, first).isEmpty());
                            switch (between) {
                                case "other model" -> Fluxzero.loadModel("tally", Tally.class).update(tally -> new Tally("tally", tally == null ? 1 : tally.count() + 1));
                                case "empty cache" -> fc.cache().clear();
                                default -> {}
                            }
                            assertTrue(Fluxzero.loadModel(id, second).update(value -> null).isEmpty());
                            assertTrue(Fluxzero.loadModel(id, first).isEmpty());
                            // Not even another Model has to take that type into account.
                            Fluxzero.assertAndApply(new CountTally(id));
                            assertEquals(1, Fluxzero.loadModel(id, Tally.class).get().count());
                        } catch (Throwable e) {
                            differences.add(first.getSimpleName() + ", " + between + ", " + second.getSimpleName() + ": " + e);
                        }
                    }
                }
            }
        }).expectSuccessfulResult();
        assertEquals("", String.join("\n", differences));
    }

    record CountTally(String tallyId) { @Apply Tally count(@Nullable Tally tally) { return new Tally(tallyId, tally == null ? 1 : tally.count() + 1); } }
    @Model sealed interface Truck { @EntityId String truckId(); }
    record Car(String truckId) implements Truck {}
    record Van(String truckId) implements Truck {}
    @Model(persistence = ModelPersistence.DOCUMENT) sealed interface TruckDocument { @EntityId String truckId(); }
    record CarDocument(String truckId) implements TruckDocument {}
    record VanDocument(String truckId) implements TruckDocument {}
    @Model(snapshotPeriod = 1) sealed interface TruckSnapshot { @EntityId String truckId(); }
    record CarSnapshot(String truckId) implements TruckSnapshot {}
    record VanSnapshot(String truckId) implements TruckSnapshot {}
    @Model(cached = false) sealed interface UncachedTruck { @EntityId String truckId(); }
    record UncachedCar(String truckId) implements UncachedTruck {}
    record UncachedVan(String truckId) implements UncachedTruck {}

    enum RegisteredPlants {
        SUPERTYPE(Plant.class), ONE_RECORD(Rose.class), RECORDS(Rose.class, Tulip.class), ALL(Plant.class, Rose.class, Tulip.class);

        final Object[] types;

        RegisteredPlants(Object... types) { this.types = types; }
    }

    /** The records of an interface that is not sealed are found through the index of all Models. */
    @ParameterizedTest
    @EnumSource
    void theInterfaceCanBeOpen(RegisteredPlants registered) {
        TestFixture.create(registered.types).whenExecuting(fc -> {
            Fluxzero.sendCommandAndWait(new PlantRose("rose"));
            Fluxzero.sendCommandAndWait(new PlantTulip("tulip"));
            for (String id : List.of("rose", "tulip")) {
                Fluxzero.sendCommandAndWait(new Water(id));
                Fluxzero.assertAndApply(new Water(id));
                Fluxzero.loadModel(id, Plant.class).assertAndApply(new Water(id));
            }
            Fluxzero.sendCommandAndWait(new Prune("rose"));
            Fluxzero.assertAndApply(new Prune("rose"));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.sendCommandAndWait(new Prune("tulip")));
            // Only a rose has a rule for this.
            Fluxzero.sendCommandAndWait(new Water("rose"));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.sendCommandAndWait(new Water("rose")));
            assertThrows(IllegalCommandException.class, () -> Fluxzero.loadModel("rose", Plant.class)
                    .assertAndApply(new Water("rose")));
            for (int i = 0; i < 2; i++) {
                assertEquals(new Rose("rose", 6, true), Fluxzero.loadModel("rose", Plant.class).get());
                assertEquals(new Tulip("tulip", 3), Fluxzero.loadModel("tulip", Plant.class).get());
                fc.cache().clear();
            }
        }).expectSuccessfulResult();
    }

    @Model(searchable = false) interface Plant {
        @EntityId String plantId();
        @Apply Plant water(Water update);
    }
    record Rose(String plantId, int water, boolean pruned) implements Plant {
        @AssertLegal void check(Water update) { if (water == 6) { throw new IllegalCommandException("enough"); } }
        @Override public Rose water(Water update) { return new Rose(plantId, water + 1, pruned); }
        @Apply Rose prune(Prune update) { return new Rose(plantId, water + 1, true); }
    }
    record Tulip(String plantId, int water) implements Plant {
        @Override @Apply public Tulip water(Water update) { return new Tulip(plantId, water + 1); }
    }
    record PlantRose(String plantId) { @Apply Rose plant() { return new Rose(plantId, 0, false); } }
    record PlantTulip(String plantId) { @Apply Tulip plant() { return new Tulip(plantId, 0); } }
    record Water(String plantId) {}
    record Prune(String plantId) {}

    @Model(searchable = false) record Harbor(@EntityId String harborId, int open) {
        @AssertLegal(cascade = true) void check(Sail update) { check(); }
        @AssertLegal(cascade = true) void check(SailByNumber update) { check(); }
        @AssertLegal(cascade = true) void check(Dock update) { check(); }
        private void check() { if (open == 0) { throw new IllegalCommandException("closed"); } }
    }
    @Model(searchable = false) sealed interface Vessel {
        @EntityId String vesselId();
        int trips();
        Vessel withTrips(int trips);
        @Apply default Vessel sail(Sail update) { return withTrips(trips() + 1); }
    }
    record Canoe(String vesselId, int trips) implements Vessel {
        public Canoe withTrips(int trips) { return new Canoe(vesselId, trips); }
    }
    record Ferry(String vesselId, int trips, @Alias String number, @Parent(Harbor.class) String harborId,
                 @Member List<Deck> decks) implements Vessel {
        public Ferry withTrips(int trips) { return new Ferry(vesselId, trips, number, harborId, decks); }
        @Apply Ferry sail(SailByNumber update) { return withTrips(trips + 1); }
        @Apply Ferry dock(Dock update, Harbor harbor) {
            assertEquals(1, harbor.open());
            return withTrips(trips + harbor.open());
        }
    }
    record Deck(@EntityId String deckId, String color) {
        @Apply static Deck add(AddDeck update) { return new Deck(update.deckId(), null); }
        @Apply Deck paint(PaintDeck update) { return new Deck(deckId, update.color()); }
    }
    record CreateHarbor(String harborId, int open) { @Apply Harbor create() { return new Harbor(harborId, open); } }
    record CloseHarbor(String harborId) { @Apply Harbor close(Harbor harbor) { return new Harbor(harborId, 0); } }
    record RemoveHarbor(String harborId) { @Apply Harbor remove(Harbor harbor) { return null; } }
    record BuildFerry(String vesselId, String number, String harborId) {
        @Apply Ferry build() { return new Ferry(vesselId, 0, number, harborId, List.of()); }
    }
    record BuildCanoe(String vesselId) { @Apply Canoe build() { return new Canoe(vesselId, 0); } }
    record AddDeck(String vesselId, String deckId) {}
    record PaintDeck(String vesselId, String deckId, String color) {}
    record Sail(String vesselId) {}
    record Dock(String vesselId) {}
    record SailByNumber(String number) {}

    /** What the Models must be, and where they were not. */
    static final class Expected {
        final Map<String, Object> models = new LinkedHashMap<>();
        final List<String> differences = new ArrayList<>();

        Given<?> run(Given<?> fixture, Route route, Update update, Class<? extends Pet> type, Class<? extends Pet> senderType, Rule rule, boolean counted) {
            String id = Stream.of(route, update, type.getSimpleName(), senderType.getSimpleName(), rule, counted ? "counted" : "single")
                    .map(Object::toString).reduce((a, b) -> a + "/" + b).orElseThrow();
            String sender = route.adds() ? id + "-sender" : id, walker = id + "-walker", tally = id + "-tally";
            List<Object> before = new ArrayList<>();
            Pet pet = create(id, type, rule.points, before);
            if (route.adds()) { create(sender, senderType, 0, before); }
            Pet walking = route.name().endsWith("TWICE") ? create(walker, Lion.class, 0, before) : null;
            put(tally, new Tally(tally, 0), before);
            Object payload = (counted ? update.counted : update.single).apply(id, tally);
            boolean refused = rule.refuses(type);
            if (!refused) {
                models.put(id, switch (update) {
                    case ON_MEMBER -> pet.withMembers(List.of(new Bowl("bowl", 1)), pet.toys());
                    case ON_OPEN_MEMBER -> pet.withMembers(pet.dishes(), List.of(new Ball("ball", 1)));
                    default -> pet.withPoints(pet.points() + 1);
                });
                if (walking != null) { models.put(walker, walking.withWalks(1)); }
                // An update that is made through a Graph changes only the Models of its type.
                if (counted && (!route.usesGraph() || route.adds())) { models.put(tally, new Tally(tally, 1)); }
            }
            var then = route.when(fixture.given(fc -> before.forEach(Expected::store)), sender, route.adds() ? senderType : type,
                                  route.sent(sender, walker, payload));
            return (refused ? then.expectExceptionalResult((Throwable e) -> e instanceof IllegalCommandException
                                                                            && rule.name().equals(e.getMessage()))
                    : then.expectSuccessfulResult())
                    .expectThat(fc -> check("live", List.of(id, sender, walker, tally))).andThen();
        }

        Pet create(String id, Class<? extends Pet> type, int points, List<Object> before) {
            List<Dish> dishes = List.of(new Bowl("bowl", 0));
            List<Toy> toys = List.of(new Ball("ball", 0));
            Pet pet = type == Cat.class ? new Cat(id, points, 0, dishes, toys)
                    : type == Lion.class ? new Lion(id, points, 0, dishes, toys) : new Dog(id, points, 0, dishes, toys);
            put(id, pet, before);
            return pet;
        }

        void put(String id, Object model, List<Object> before) {
            models.put(id, model);
            before.add(model);
        }

        @SuppressWarnings("unchecked")
        static void store(Object model) {
            String id = model instanceof Pet pet ? pet.petId() : ((Tally) model).tallyId();
            Fluxzero.loadModel(id, (Class<Object>) model.getClass()).update(ignored -> model);
        }

        void check(String moment, Collection<String> ids) {
            ids.stream().filter(models::containsKey).forEach(id -> {
                Object model = models.get(id);
                try {
                    Class<?> type = model instanceof Pet ? Pet.class : Tally.class;
                    Object actual = Fluxzero.loadModel(id, type).get();
                    if (!model.equals(actual)) {
                        differences.add("%s %s: expected %s but was %s".formatted(id, moment, model, actual));
                    }
                } catch (Throwable e) {
                    differences.add(id + " " + moment + ": " + e);
                }
            });
        }
    }

    @Model(searchable = false) sealed interface Pet permits Feline, Dog {
        @EntityId String petId();
        int points();
        int walks();
        @Member List<Dish> dishes();
        @Member List<Toy> toys();
        Pet withPoints(int points);
        Pet withWalks(int walks);
        Pet withMembers(List<Dish> dishes, List<Toy> toys);
        @AssertLegal default void checkPet(Care update) { refuse(this, Rule.ON_SUPERTYPE); }
        @InterceptApply default List<Object> send(SendByPet update) { return update.updates(); }
        @Apply default Pet feed(Feeding update) { return withPoints(points() + 1); }
        @Apply default Pet walk(Walk update) { return withWalks(walks() + 1); }
    }

    sealed interface Feline extends Pet permits Cat, Lion {
        @AssertLegal default void checkFeline(Care update) { refuse(this, Rule.ON_MIDDLE_TYPE); }
        @Apply default Pet stroke(Stroking update) { return withPoints(points() + 1); }
    }

    record Cat(String petId, int points, int walks, @Member List<Dish> dishes, @Member List<Toy> toys) implements Feline {
        @AssertLegal void checkCat(Care update) { refuse(this, Rule.ON_RECORD); }
        @InterceptApply List<Object> send(SendByRecord update) { return update.updates(); }
        @Apply Cat groom(Grooming update) { return withPoints(points + 1); }
        @Apply Pet wash(Washing update) { return withPoints(points + 1); }
        public Cat withPoints(int points) { return new Cat(petId, points, walks, dishes, toys); }
        public Cat withWalks(int walks) { return new Cat(petId, points, walks, dishes, toys); }
        public Cat withMembers(List<Dish> dishes, List<Toy> toys) { return new Cat(petId, points, walks, dishes, toys); }
    }

    record Lion(String petId, int points, int walks, @Member List<Dish> dishes, @Member List<Toy> toys) implements Feline {
        @Apply Lion wash(Washing update) { return withPoints(points + 1); }
        public Lion withPoints(int points) { return new Lion(petId, points, walks, dishes, toys); }
        public Lion withWalks(int walks) { return new Lion(petId, points, walks, dishes, toys); }
        public Lion withMembers(List<Dish> dishes, List<Toy> toys) { return new Lion(petId, points, walks, dishes, toys); }
    }

    record Dog(String petId, int points, int walks, @Member List<Dish> dishes, @Member List<Toy> toys) implements Pet {
        @InterceptApply List<Object> send(SendByRecord update) { return update.updates(); }
        @Apply Dog wash(Washing update) { return withPoints(points + 1); }
        @Apply Dog clean(CleanOther update) { return withPoints(points + 1); }
        @Apply Pet train(TrainOther update) { return withPoints(points + 1); }
        @Apply Cat become(BecomeCat update) { return new Cat(petId, points, walks, dishes, toys); }
        @Apply static Dog adopt(AdoptOther update) { return new Dog(update.petId(), 0, 0, List.of(), List.of()); }
        public Dog withPoints(int points) { return new Dog(petId, points, walks, dishes, toys); }
        public Dog withWalks(int walks) { return new Dog(petId, points, walks, dishes, toys); }
        public Dog withMembers(List<Dish> dishes, List<Toy> toys) { return new Dog(petId, points, walks, dishes, toys); }
    }

    private static void refuse(Pet pet, Rule rule) {
        if (pet.points() == rule.points) { throw new IllegalCommandException(rule.name()); }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) sealed interface Dish { @EntityId String dishId(); }
    record Bowl(String dishId, int thrown) implements Dish {
        @Apply Bowl apply(Throwing update) { return new Bowl(dishId, thrown + 1); }
    }

    /** An ordinary interface: which types it has is only known when a pet is read. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) interface Toy { @EntityId String toyId(); }
    record Ball(String toyId, int chewed) implements Toy {
        @Apply Ball apply(Chewing update) { return new Ball(toyId, chewed + 1); }
    }

    static class PetId extends Id<Pet> {
        PetId(String id) { super(id); }
    }

    @Model(searchable = false) record Tally(@EntityId String tallyId, int count) {}

    record CleanOther(String petId) {}
    record TrainOther(String petId) {}
    record BecomeCat(String petId) {}
    record AdoptOther(String petId) {}
    record TeachOther(String petId) { @Apply Dog teach(Dog dog) { return dog.withPoints(dog.points() + 1); } }
    record TeachOtherAsPet(String petId) { @Apply Pet teach(Dog dog) { return dog.withPoints(dog.points() + 1); } }
    record TeachOthers(String petId) {
        @Apply Dog teach(Dog dog) { return dog.withPoints(dog.points() + 1); }
        @Apply Lion teach(Lion lion) { return lion.withPoints(lion.points() + 1); }
    }

    interface Care {
        Object petId();
        @AssertLegal default void check(Pet pet) { refuse(pet, Rule.ON_UPDATE); }
    }
    interface Counted {
        @Apply default Tally count(Tally tally) { return new Tally(tally.tallyId(), tally.count() + 1); }
    }
    interface Feeding extends Care {}
    record Feed(String petId, String note) implements Feeding {}
    record FeedAndCount(String petId, String tallyId) implements Feeding, Counted {}
    interface Stroking extends Care {}
    record Stroke(String petId, String note) implements Stroking {}
    record StrokeAndCount(String petId, String tallyId) implements Stroking, Counted {}
    interface Grooming extends Care {}
    record Groom(String petId, String note) implements Grooming {}
    record GroomAndCount(String petId, String tallyId) implements Grooming, Counted {}
    interface Washing extends Care {}
    record Wash(String petId, String note) implements Washing {}
    record WashAndCount(String petId, String tallyId) implements Washing, Counted {}
    interface Weighing extends Care {
        @Apply default Pet weigh(Pet pet) { return pet.withPoints(pet.points() + 1); }
    }
    record Weigh(String petId, String note) implements Weighing {}
    record WeighAndCount(String petId, String tallyId) implements Weighing, Counted {}
    interface Brushing extends Care {
        @Apply default Cat brush(Cat cat) { return cat.withPoints(cat.points() + 1); }
        @Apply default Lion brush(Lion lion) { return lion.withPoints(lion.points() + 1); }
        @Apply default Dog brush(Dog dog) { return dog.withPoints(dog.points() + 1); }
    }
    record Brush(String petId, String note) implements Brushing {}
    record BrushAndCount(String petId, String tallyId) implements Brushing, Counted {}
    interface Throwing extends Care { String dishId(); }
    record Throw(String petId, String dishId, String note) implements Throwing {
        Throw(String petId, String note) { this(petId, "bowl", note); }
    }
    record ThrowAndCount(String petId, String dishId, String tallyId) implements Throwing, Counted {
        ThrowAndCount(String petId, String tallyId) { this(petId, "bowl", tallyId); }
    }
    /** Only an ID with the type of the Model says that a member of an open type can be meant. */
    interface Chewing extends Care {
        String toyId();
    }
    record Chew(PetId petId, String toyId, String note) implements Chewing {
        Chew(String petId, String note) { this(new PetId(petId), "ball", note); }
    }
    record ChewAndCount(PetId petId, String toyId, String tallyId) implements Chewing, Counted {
        ChewAndCount(String petId, String tallyId) { this(new PetId(petId), "ball", tallyId); }
    }

    record Send(String petId, List<Object> updates) { @InterceptApply List<Object> send() { return updates; } }
    record SendByPet(String petId, List<Object> updates) {}
    record SendByRecord(String petId, List<Object> updates) {}
    /** Changes this pet and then adds the other updates. */
    record Walk(String petId, List<Object> updates) {
        @InterceptApply List<Object> send() { return Stream.concat(Stream.of(this), updates.stream()).toList(); }
    }

    /** The rules of the record hold as soon as it exists, also for the next update in the same commit. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSubtypeCanBeCreatedAndChangedInOneCommit(boolean async) {
        for (Class<? extends Pet> type : List.of(Cat.class, Lion.class, Dog.class)) {
            for (Rule rule : List.of(Rule.ON_SUPERTYPE, Rule.ON_MIDDLE_TYPE, Rule.ON_RECORD, Rule.ON_UPDATE)) {
                TestFixture fixture = async ? TestFixture.createAsync() : TestFixture.create();
                Pet expected = new Expected().create("pet", type, rule.points, new ArrayList<>());
                var then = fixture.whenCommand(new AdoptAndFeed("pet", type, rule.points));
                if (rule.refuses(type)) {
                    then.expectExceptionalResult(IllegalCommandException.class)
                            .expectThat(fc -> assertTrue(Fluxzero.loadModel("pet", Pet.class).isEmpty()));
                } else {
                    then.expectSuccessfulResult().expectThat(fc -> {
                        for (int i = 0; i < 2; i++) {
                            assertEquals(expected.withPoints(rule.points + 1), Fluxzero.loadModel("pet", Pet.class).get());
                            fc.cache().clear();
                        }
                    });
                }
            }
        }
    }

    record AdoptAndFeed(String petId, Class<? extends Pet> type, int points) {
        @InterceptApply List<Object> intercept() { return List.of(new Adopt(petId, type, points), new Feed(petId, null)); }
    }
    record Adopt(String petId, Class<? extends Pet> type, int points) {
        @Apply Pet adopt() { return new Expected().create(petId, type, points, new ArrayList<>()); }
    }

    /** What was stored for the ID before, by an update without a Model, does not concern the later Model. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelCanBeCreatedForAnIdThatAnEarlierEventMentioned(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Pet.class)
                .givenEvents(new Feed("pet", "before")).givenCommands(new Adopt("pet", Cat.class, 0), new Feed("pet", "after"))
                .whenApplying(fc -> {
                    Object live = Fluxzero.loadModel("pet", Pet.class).get();
                    fc.cache().clear();
                    return List.of(live, Fluxzero.loadModel("pet", Pet.class).get());
                }).expectResult(Collections.nCopies(2, new Expected().create("pet", Cat.class, 1, new ArrayList<>())))
                .expectNoErrors();
    }

    /**
     * As for updates, a handler does not match if the Model has another type than it asks for. That does not concern the
     * other handlers of the event.
     */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void anEventHandlerOnlyGetsModelsOfTheTypeThatItAsksFor(boolean async, boolean local) {
        List<String> seen = new CopyOnWriteArrayList<>();
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Pet.class)
                .registerHandlers(local ? localWatchers(seen) : watchers(seen))
                .givenCommands(new Adopt("cat", Cat.class, 0), new Adopt("dog", Dog.class, 0))
                .whenCommand(new Feed("cat", null)).expectSuccessfulResult().andThen()
                .whenCommand(new Feed("dog", null)).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(
                        List.of("cat Cat 1", "graph of a cat Cat 1", "graph of a dog Dog 1", "graph of Cat 1",
                                "graph of Dog 1", "nullable cat Cat 1", "pet Cat 1", "pet Dog 1"),
                        seen.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList()));
    }

    /** The type that a handler asks for is all that is known of a Model that does not exist. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void aGraphOfAnAbsentModelHasTheTypeThatTheHandlerAsksFor(boolean async, boolean deleted) {
        List<Class<?>> types = new CopyOnWriteArrayList<>();
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Pet.class, new Object() {
            @HandleEvent void handle(Seen event, Graph<Cat> cat) { types.add(cat.type()); }
        }, new Object() {
            @HandleEvent void handle(Seen event, @Nullable Graph<Cat> cat) { types.add(cat.type()); }
        }).given(fc -> { if (deleted) { Fluxzero.loadModel("pet", Pet.class).update(pet -> new Cat("pet", 0, 0, List.of(), List.of())).delete(); } })
                .whenEvent(new Seen("pet")).expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(Cat.class, Cat.class), types));
    }

    record Seen(String petId) {}
    @Model(searchable = false) record Shelter(@EntityId String shelterId) {}

    /** Asking for another Model than the ID is of is a mistake in that handler, of which the others have no trouble. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void aHandlerThatAsksForAnotherModelDoesNotKeepTheOthersFromTheEvent(boolean async, boolean local) {
        List<String> seen = new CopyOnWriteArrayList<>();
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Pet.class, Shelter.class)
                .registerHandlers(local ? new Object[]{new Object() {
                    @LocalHandler @HandleEvent void handle(Seen event, Cat cat) { seen.add("cat"); }
                }, new Object() {
                    @LocalHandler @HandleEvent void handle(Seen event, @Nullable Cat cat) { seen.add("nullable cat"); }
                }, new Object() {
                    @LocalHandler @HandleEvent void handle(Seen event, Graph<Pet> pet) { seen.add("graph of " + pet.get()); }
                }, new Object() {
                    @LocalHandler @HandleEvent void handle(Seen event) { seen.add("event"); }
                }} : new Object[]{new Object() {
                    @HandleEvent void handle(Seen event, Cat cat) { seen.add("cat"); }
                }, new Object() {
                    @HandleEvent void handle(Seen event, @Nullable Cat cat) { seen.add("nullable cat"); }
                }, new Object() {
                    @HandleEvent void handle(Seen event, Graph<Pet> pet) { seen.add("graph of " + pet.get()); }
                }, new Object() {
                    @HandleEvent void handle(Seen event) { seen.add("event"); }
                }}).given(fc -> Fluxzero.loadModel("shelter", Shelter.class).update(shelter -> new Shelter("shelter")))
                .whenEvent(new Seen("shelter"))
                .expectThat(fc -> assertEquals(List.of("event"), seen));
    }

    /** Only handlers of events and schedules are skipped. Any other must not take a Model of another type for an absent one. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMetricsHandlerDoesNotGetAModelOfAnotherTypeAsAbsent(boolean async) {
        List<Object> seen = new CopyOnWriteArrayList<>();
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Pet.class, new Object() {
            @HandleMetrics void handle(Seen event, @Nullable Cat cat) { seen.add(cat == null ? "absent" : cat); }
        }).givenCommands(new Adopt("dog", Dog.class, 0))
                .whenExecuting(fc -> { Fluxzero.publishMetrics(new Seen("nobody")); Fluxzero.publishMetrics(new Seen("dog")); })
                .expectThat(fc -> assertEquals(List.of("absent"), seen));
    }

    private static Object[] watchers(List<String> seen) {
        return new Object[]{new Object() {
            @HandleEvent void handle(Feed event, Graph<Pet> pet) { seen.add("graph of " + describe(pet.get())); }
        }, new Object() {
            @HandleEvent void handle(Feed event, Pet pet) { seen.add("pet " + describe(pet)); }
        }, new Object() {
            @HandleEvent void handle(Feed event, Cat cat) { seen.add("cat " + describe(cat)); }
        }, new Object() {
            @HandleEvent void handle(Feed event, @Nullable Cat cat) { seen.add("nullable cat " + describe(cat)); }
        }, new Object() {
            @HandleEvent void cat(Feed event, Graph<Cat> cat) { seen.add("graph of a cat " + describe(cat.get())); }
            @HandleEvent void dog(Feed event, Graph<Dog> dog) { seen.add("graph of a dog " + describe(dog.get())); }
        }};
    }

    private static Object[] localWatchers(List<String> seen) {
        return new Object[]{new Object() {
            @LocalHandler @HandleEvent void handle(Feed event, Graph<Pet> pet) { seen.add("graph of " + describe(pet.get())); }
        }, new Object() {
            @LocalHandler @HandleEvent void handle(Feed event, Pet pet) { seen.add("pet " + describe(pet)); }
        }, new Object() {
            @LocalHandler @HandleEvent void handle(Feed event, Cat cat) { seen.add("cat " + describe(cat)); }
        }, new Object() {
            @LocalHandler @HandleEvent void handle(Feed event, @Nullable Cat cat) { seen.add("nullable cat " + describe(cat)); }
        }, new Object() {
            @LocalHandler @HandleEvent void cat(Feed event, Graph<Cat> cat) { seen.add("graph of a cat " + describe(cat.get())); }
            @LocalHandler @HandleEvent void dog(Feed event, Graph<Dog> dog) { seen.add("graph of a dog " + describe(dog.get())); }
        }};
    }

    private static String describe(Pet pet) { return pet.getClass().getSimpleName() + " " + pet.points(); }
}
