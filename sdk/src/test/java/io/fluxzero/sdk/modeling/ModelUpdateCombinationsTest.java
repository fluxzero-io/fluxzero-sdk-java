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

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import lombok.Value;
import lombok.With;
import lombok.experimental.Accessors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Combines what an update can be with every way to make it. Each combination must give the value that follows from the
 * updates themselves: at once, in staged changes, from the cache and when the Model is rebuilt.
 * <p>
 * To cover another kind of Model, update or route, add it to the enum: all combinations with it are then made.
 */
class ModelUpdateCombinationsTest {

    /** The Model that is changed, and another one of the same kind. */
    enum Kind {
        RECORD(Depot.class, Depot.class, Depot.class), DOCUMENT(Archive.class, Archive.class, Archive.class),
        SNAPSHOT(Hall.class, Hall.class, Hall.class), SEARCHABLE(Site.class, Site.class, Site.class),
        CLASS(Yard.class, Yard.class, Yard.class), SUBTYPE(Shop.class, Kiosk.class, Store.class);

        final Class<? extends Place> type, otherType, declared;

        Kind(Class<? extends Place> type, Class<? extends Place> otherType, Class<? extends Place> declared) {
            this.type = type;
            this.otherType = otherType;
            this.declared = declared;
        }
    }

    /** What is changed, and which IDs the update has. The amount can come from another Model. */
    enum Change {
        ROOT((id, bin) -> new AddToPlace(id, 1)),
        ROOT_READING((id, bin) -> new AddPriceToPlace(id, "price")),
        RETURNED_READING((id, bin) -> new ReplacePlace(id, "price")),
        MEMBER((id, bin) -> new AddToRack(id, rack(bin), 1)),
        MEMBER_READING((id, bin) -> new AddPriceToRack(id, rack(bin), "price")),
        NESTED((id, bin) -> new AddToRackBin(id, rack(bin), bin, 1)),
        NESTED_ONLY((id, bin) -> new AddToBin(id, bin, 1)),
        NESTED_WITH_LABEL((id, bin) -> new AddToLabeledBin(id, bin, "two-label", 1)),
        NESTED_WITH_COVER((id, bin) -> new AddToCoveredBin(id, bin, "two-cover", 1)),
        NESTED_ROUTED((id, bin) -> new AddToRoutedBin(id, bin, 1)),
        NESTED_READING((id, bin) -> new AddPriceToBin(id, bin, "price")),
        REMOVED((id, bin) -> new RemoveBin(id, bin)),
        CREATED((id, bin) -> new CreateBin(id, rack(bin), bin + "-new", 1)),
        CREATED_READING((id, bin) -> new CreateBinForPrice(id, rack(bin), bin + "-new", "price"));

        final BiFunction<String, String, Object> update;

        Change(BiFunction<String, String, Object> update) { this.update = update; }

        boolean reads() { return name().endsWith("READING"); }

        /** The IDs of the bins that are updated one after another, in different racks and also more than once. */
        List<String> bins() {
            return this == REMOVED || name().startsWith("CREATED") ? List.of("a", "b", "c") : List.of("a", "b", "a", "c");
        }

        /** What the update must give, computed without Fluxzero. */
        Place expected(Place place, String bin, int price) {
            int added = reads() ? price : 1;
            if (name().startsWith("RO") || name().startsWith("RETURNED")) { return place.plus(added); }
            return newPlace(place.getClass().getSimpleName(), place.placeId(), place.amount(), place.racks().stream().map(rack -> {
                if (!rack.rackId().equals(rack(bin))) { return rack; }
                if (name().startsWith("MEMBER")) { return new Rack(rack.rackId(), rack.amount() + added, rack.bins()); }
                Stream<Bin> bins = rack.bins().stream();
                return new Rack(rack.rackId(), rack.amount(), (
                        this == REMOVED ? bins.filter(b -> !b.binId().equals(bin))
                        : name().startsWith("CREATED") ? Stream.concat(bins, Stream.of(new Bin(bin + "-new", added)))
                        : bins.map(b -> b.binId().equals(bin) ? new Bin(bin, b.amount() + added) : b)).toList());
            }).toList());
        }
    }

    enum Route {
        DIRECT, COMMAND, GRAPH, GRAPH_OF_SUPERTYPE, STAGED, STAGED_TOGETHER, ADDED, ADDED_THROUGH_GRAPH, IN_A_RULE;

        /** Makes the updates of the Model and of the other one. */
        void apply(Kind kind, String id, Object update, Object otherUpdate, Expected expected) {
            Added both = new Added(id, List.of(update, otherUpdate));
            switch (this) {
                case DIRECT -> { Fluxzero.assertAndApply(update); Fluxzero.assertAndApply(otherUpdate); }
                case COMMAND -> { Fluxzero.sendCommandAndWait(update); Fluxzero.sendCommandAndWait(otherUpdate); }
                case GRAPH -> {
                    expected.check("result", id, Fluxzero.loadModel(id, kind.type).assertAndApply(update).get());
                    Fluxzero.loadModel(other(id), kind.otherType).assertAndApply(otherUpdate);
                }
                case GRAPH_OF_SUPERTYPE -> {
                    expected.check("result", id, Fluxzero.loadModel(id, kind.declared).assertAndApply(update).get());
                    Fluxzero.loadModel(other(id), kind.declared).assertAndApply(otherUpdate);
                }
                case STAGED -> {
                    var staged = Fluxzero.loadModel(id, kind.declared).stageChanges().assertAndApply(update);
                    expected.check("staged", id, staged.get());
                    staged.commit();
                    Fluxzero.loadModel(other(id), kind.declared).stageChanges().assertAndApply(otherUpdate).commit();
                }
                case STAGED_TOGETHER -> {
                    var staged = Fluxzero.loadModel(id, kind.declared).stageChanges().assertAndApply(both);
                    expected.check("staged", id, staged.get());
                    staged.commit();
                }
                case ADDED -> Fluxzero.assertAndApply(both);
                case ADDED_THROUGH_GRAPH -> expected.check(
                        "result", id, Fluxzero.loadModel(id, kind.type).assertAndApply(both).get());
                case IN_A_RULE -> Fluxzero.assertAndApply(new MadeInRule(id, both.updates()));
            }
        }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(false, true).flatMap(async -> Stream.of(false, true).map(
                older -> Arguments.of(kind, async, older))));
    }

    @ParameterizedTest(name = "{0}, async={1}, older Runtime={2}")
    @MethodSource("settings")
    void everyRouteGivesTheSameModel(Kind kind, boolean async, boolean olderRuntime) {
        var client = olderRuntime ? new WithoutOutcomesClient() : LocalClient.newInstance(null);
        var fixture = async ? TestFixture.createAsync(DefaultFluxzero.builder(), client, kind.declared)
                : TestFixture.create(DefaultFluxzero.builder(), client, kind.declared);
        Expected expected = new Expected(kind);
        fixture.whenExecuting(fc -> {
            Fluxzero.assertAndApply(new SetPrice("price", 10));
            for (Change change : Change.values()) {
                // An older Runtime does not keep what was read, so that rebuilding reads the price again.
                if (olderRuntime && change.reads()) { continue; }
                for (Route route : Route.values()) {
                    String id = (change + "-" + route).toLowerCase();
                    expected.create(id);
                    expected.create(other(id));
                    int price = 10;
                    for (String bin : change.bins()) {
                        Fluxzero.assertAndApply(new SetPrice("price", ++price));
                        expected.add(id, change, bin, price);
                        expected.add(other(id), change, bin, price);
                        try {
                            route.apply(kind, id, change.update.apply(id, bin), change.update.apply(other(id), bin), expected);
                        } catch (Throwable e) {
                            expected.differences.add(id + " " + bin + ": " + e);
                        }
                    }
                }
            }
            Fluxzero.assertAndApply(new SetPrice("price", 1000));
            expected.checkAll("cached");
            fc.cache().clear();
            expected.checkAll("rebuilt");
        }).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(), expected.differences);
    }

    /** What the Models must be, and where they were not. */
    static final class Expected {
        final Kind kind;
        final Map<String, Place> places = new LinkedHashMap<>();
        final List<String> differences = new ArrayList<>();

        Expected(Kind kind) { this.kind = kind; }

        void create(String id) {
            Class<? extends Place> type = id.endsWith("-other") ? kind.otherType : kind.type;
            create(id, type);
        }

        private <T extends Place> void create(String id, Class<T> type) {
            Place place = newPlace(type.getSimpleName(), id, 0, List.of(
                    new Rack("one", 0, List.of(new Bin("a", 0), new Bin("c", 0))), new Rack("two", 0, List.of(new Bin("b", 0)))));
            places.put(id, place);
            Fluxzero.loadModel(id, type).update(ignored -> type.cast(place));
        }

        void add(String id, Change change, String bin, int price) {
            places.computeIfPresent(id, (key, place) -> change.expected(place, bin, price));
        }

        void check(String moment, String id, Object actual) {
            if (!places.get(id).equals(actual)) {
                differences.add("%s %s: expected %s but was %s".formatted(id, moment, places.get(id), actual));
            }
        }

        void checkAll(String moment) {
            for (String id : places.keySet()) {
                try {
                    check(moment, id, Fluxzero.loadModel(id, kind.declared).get());
                } catch (Throwable e) {
                    differences.add(id + " " + moment + ": " + e);
                }
            }
        }
    }

    static String other(String id) { return id + "-other"; }

    static String rack(String bin) { return bin.equals("b") ? "two" : "one"; }

    static Place newPlace(String type, String id, int amount, List<Rack> racks) {
        return switch (type) {
            case "Depot" -> new Depot(id, amount, racks);
            case "Archive" -> new Archive(id, amount, racks);
            case "Hall" -> new Hall(id, amount, racks);
            case "Site" -> new Site(id, amount, racks);
            case "Yard" -> new Yard(id, amount, racks);
            case "Shop" -> new Shop(id, amount, racks);
            default -> new Kiosk(id, amount, racks);
        };
    }

    interface Place {
        String placeId();
        int amount();
        List<Rack> racks();
        default Place plus(int added) { return newPlace(getClass().getSimpleName(), placeId(), amount() + added, racks()); }
        @Apply default Object add(AddToPlace update) { return plus(update.amount()); }
        @Apply default Object add(AddPriceToPlace update, Price price) { return plus(price.amount()); }
        @Apply default List<Object> add(ReplacePlace update, Price price) { return List.of(plus(price.amount())); }
        @InterceptApply default List<Object> addAll(Added update) { return update.updates(); }
        @AssertLegal default void addInRule(MadeInRule update) { update.updates().forEach(Fluxzero::assertAndApply); }
    }

    @Model(searchable = false) record Depot(@EntityId String placeId, int amount, @Member List<Rack> racks) implements Place {}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record Archive(@EntityId String placeId, int amount, @Member List<Rack> racks) implements Place {}

    @Model(searchable = false, snapshotPeriod = 2)
    record Hall(@EntityId String placeId, int amount, @Member List<Rack> racks) implements Place {}

    @Model(searchable = true) record Site(@EntityId String placeId, int amount, @Member List<Rack> racks) implements Place {}

    @Model(searchable = false) @Value @With @Accessors(fluent = true) @JsonAutoDetect(fieldVisibility = ANY)
    static class Yard implements Place { @EntityId String placeId; int amount; @Member List<Rack> racks; }

    @Model(searchable = false) sealed interface Store extends Place permits Shop, Kiosk {
        @EntityId String placeId();
        @Member List<Rack> racks();
    }
    record Shop(String placeId, int amount, List<Rack> racks) implements Store {
        /** A rule that the other subtype does not have. */
        @AssertLegal void check(AddToPlace update) { if (amount < 0) { throw new IllegalStateException("closed"); } }
    }
    record Kiosk(String placeId, int amount, List<Rack> racks) implements Store {}

    record Rack(@EntityId String rackId, int amount, @Member List<Bin> bins, @Member Label label, @Member Cover cover) {
        Rack(String rackId, int amount, List<Bin> bins) { 
            this(rackId, amount, bins, new Label(rackId + "-label"), new Lid(rackId + "-cover"));
        }
        @Apply Rack add(AddToRack update) { return new Rack(rackId, amount + update.amount(), bins); }
        @Apply Rack add(AddPriceToRack update, Price price) { return new Rack(rackId, amount + price.amount(), bins); }
    }

    record Label(@EntityId String labelId) {}
    /** Only the record tells which property of an update names it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) sealed interface Cover permits Lid {}
    record Lid(@EntityId String coverId) implements Cover {}
    record Bin(@EntityId String binId, int amount) {
        @Apply Bin add(AddToRackBin update) { return new Bin(binId, amount + update.amount()); }
        @Apply Bin add(AddToBin update) { return new Bin(binId, amount + update.amount()); }
        @Apply Bin add(AddToLabeledBin update) { return new Bin(binId, amount + update.amount()); }
        @Apply Bin add(AddToCoveredBin update) { return new Bin(binId, amount + update.amount()); }
        @Apply Bin add(AddToRoutedBin update) { return new Bin(binId, amount + update.amount()); }
        @Apply Bin add(AddPriceToBin update, Price price) { return new Bin(binId, amount + price.amount()); }
        @Apply Bin remove(RemoveBin update) { return null; }
        @Apply static Bin create(CreateBin update) { return new Bin(update.binId(), update.amount()); }
        @Apply static Bin create(CreateBinForPrice update, Price price) { return new Bin(update.binId(), price.amount()); }
    }
    @Model(searchable = false) record Price(@EntityId String priceId, int amount) {}

    record SetPrice(String priceId, int amount) { @Apply Price set(@Nullable Price price) { return new Price(priceId, amount); } }
    record AddToPlace(String placeId, int amount) {}
    record AddPriceToPlace(String placeId, String priceId) {}
    record AddToRack(String placeId, String rackId, int amount) {}
    record AddPriceToRack(String placeId, String rackId, String priceId) {}
    record AddToRackBin(String placeId, String rackId, String binId, int amount) {}
    record AddToBin(String placeId, String binId, int amount) {}
    /** The label can be that of another rack. */
    record AddToLabeledBin(String placeId, String binId, String labelId, int amount) {}
    record AddToCoveredBin(String placeId, String binId, String coverId, int amount) {}
    record AddToRoutedBin(String placeId, @RoutingKey String binId, int amount) {}
    record AddPriceToBin(String placeId, String binId, String priceId) {}
    record RemoveBin(String placeId, String binId) {}
    record CreateBin(String placeId, String rackId, String binId, int amount) {}
    record CreateBinForPrice(String placeId, String rackId, String binId, String priceId) {}
    record Added(String placeId, List<Object> updates) {}
    record MadeInRule(String placeId, List<Object> updates) {}
    record ReplacePlace(String placeId, String priceId) {}
}
