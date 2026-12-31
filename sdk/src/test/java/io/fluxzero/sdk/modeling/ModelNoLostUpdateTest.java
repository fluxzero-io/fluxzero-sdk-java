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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import lombok.EqualsAndHashCode;
import lombok.Value;
import lombok.With;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update changes its Model once, or is refused. It never disappears without an error, whatever the types of the Model
 * look like and however the update is made. A rebuilt Model has the same value.
 */
class ModelNoLostUpdateTest {

    enum Route {
        COMMAND, DIRECT, ADDED, GRAPH, STAGED;

        Then<?> when(Given<?> fixture, Object update) {
            return this == COMMAND ? fixture.whenCommand(update) : fixture.whenExecuting(fc -> {
                switch (this) {
                    case ADDED -> Fluxzero.assertAndApply(new Add("shop", update));
                    case GRAPH -> Fluxzero.loadModel("shop", Shop.class).assertAndApply(update);
                    case STAGED -> Fluxzero.loadModel("shop", Shop.class).stageChanges().assertAndApply(update).commit();
                    default -> Fluxzero.assertAndApply(update);
                }
            });
        }
    }

    /** Two values that are equal can still differ, for example if only the ID counts. */
    @ParameterizedTest
    @EnumSource
    void aChangeThatEqualsIgnores(Route route) {
        Given<?> fixture = shop(false);
        fixture = route.when(fixture, new Rename("shop", "first")).expectThat(shop(Shop::getName, "first")).andThen();
        fixture = route.when(fixture, new Restock("shop", "listed", 5))
                .expectThat(shop(shop -> shop.getItems().getFirst().getStock(), 5)).andThen();
        fixture = route.when(fixture, new Restock("shop", "single", 6))
                .expectThat(shop(shop -> shop.getSpecial().getStock(), 6)).andThen();
        route.when(fixture, new Restock("shop", "mapped", 7))
                .expectThat(shop(shop -> shop.getEntries().get("mapped").getStock(), 7))
                .expectThat(shop(Shop::getName, "first"));
    }

    @Test
    void aFunctionWhoseChangeEqualsIgnores() {
        shop(false)
                .whenExecuting(fc -> Fluxzero.loadModel("shop", Shop.class).update(shop -> shop.withName("first")))
                .expectThat(shop(Shop::getName, "first"))
                .andThen()
                .whenExecuting(fc -> Fluxzero.loadModel("shop", Shop.class).stageChanges()
                        .update(shop -> shop.withName("second")).commit())
                .expectThat(shop(Shop::getName, "second"))
                .andThen()
                .whenCommand(new RenameByGraph("shop", "third"))
                .expectThat(fc -> assertEquals("second", Fluxzero.loadModel("shop", Shop.class).previous().get().getName()))
                .expectThat(shop(Shop::getName, "third"));
    }

    /** An interceptor can return a Graph and another one that was made from it. The first change is then in both. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aChangeInTwoReturnedGraphsCountsOnce(boolean async, boolean otherModel) {
        (async ? TestFixture.createAsync(Counter.class) : TestFixture.create(Counter.class))
                .givenCommands(new CreateCounter("a"), new CreateCounter("b"))
                .whenCommand(new CountInTwoGraphs("a", otherModel ? "b" : null))
                .expectThat(model("a", Counter.class, Counter::count, 11))
                .expectThat(model("b", Counter.class, Counter::count, otherModel ? 100 : 0));
    }

    /** As for an update of the Model itself, a Model that an update of a member needs must exist. */
    @ParameterizedTest
    @EnumSource
    void anotherModelThatAMemberNeedsIsMissing(Route route) {
        Given<?> fixture = route.when(shop(false), new CopyStock("shop", "listed", "unknown"))
                .expectExceptionalResult(NOT_FOUND).andThen();
        route.when(fixture, new CopyStockIfKnown("shop", "listed", "unknown"))
                .expectThat(shop(shop -> shop.getItems().getFirst().getStock(), -1));
    }

    /** A member can replace an update of another Model. Through the Graph of its owner, that update changes nothing. */
    @ParameterizedTest
    @EnumSource
    void anotherModelThanThatOfTheGraph(Route route) {
        ThrowingPredicate<Throwable> anotherModel = e -> String.valueOf(e.getMessage()).contains("Branch");
        Then<?> made = route.when(shop(false), new Sell("shop", "listed", "known", 5, false));
        if (route == Route.GRAPH || route == Route.STAGED) {
            made.expectExceptionalResult(anotherModel).andThen()
                    .whenExecuting(fc -> Fluxzero.loadModel("shop", Shop.class)
                            .assertLegal(new Sell("shop", "listed", "known", 5, false)))
                    .expectExceptionalResult(anotherModel);
        }
        made.expectThat(model("known", Branch.class, Branch::stock,
                              route == Route.GRAPH || route == Route.STAGED ? 1 : 6));
    }

    /** The parent of a missing Model is unknown. That must not hide that the Model itself is missing. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMissingModelOfWhichTheUpdateNeedsTheParent(boolean async) {
        shop(async).whenCommand(new MoveBranch("unknown")).expectExceptionalResult(NOT_FOUND)
                .andThen().whenCommand(new RestockBranch("unknown", 5)).expectExceptionalResult(NOT_FOUND)
                .andThen().whenCommand(new CopyBranch("unknown", "known")).expectExceptionalResult(NOT_FOUND)
                .andThen().whenCommand(new CopyBranch("known", "known"))
                .expectThat(model("known", Branch.class, Branch::stock, 2));
    }

    /** A Model is immutable: without a way to make a changed copy, an update of a member cannot be stored. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOwnerThatCannotBeCopied(boolean async) {
        (async ? TestFixture.createAsync(Sealed.class) : TestFixture.create(Sealed.class))
                .givenCommands(new CreateSealed("sealed"))
                .whenCommand(new Restock("sealed", "listed", 5))
                .expectExceptionalResult((Throwable e) -> e.toString().contains("Sealed"))
                .andThen().whenCommand(new Restock("sealed", "listed", 5))
                .expectExceptionalResult((Throwable e) -> e.toString().contains("Sealed"));
    }

    private static final ThrowingPredicate<Throwable> NOT_FOUND =
            e -> e instanceof IllegalCommandException && "Not found.".equals(e.getMessage());

    private static TestFixture shop(boolean async) {
        Object[] types = {Shop.class, Branch.class};
        return (async ? TestFixture.createAsync(types) : TestFixture.create(types))
                .givenCommands(new OpenShop("shop"), new OpenBranch("known", "shop", 1));
    }

    private static <T> Consumer<Fluxzero> shop(Function<Shop, T> property, T expected) {
        return model("shop", Shop.class, property, expected);
    }

    /** Checks the Model as it is after the update, and after it is rebuilt. */
    private static <M, T> Consumer<Fluxzero> model(String id, Class<M> type, Function<M, T> property, T expected) {
        return fc -> {
            assertEquals(expected, property.apply(Fluxzero.loadModel(id, type).get()));
            fc.cache().clear();
            assertEquals(expected, property.apply(Fluxzero.loadModel(id, type).get()));
        };
    }

    @Model
    @Value
    @With
    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    static class Shop {
        @EntityId @EqualsAndHashCode.Include String shopId;
        String name;
        @Member List<Item> items;
        @Member Special special;
        @Member Map<String, Entry> entries;

        @Apply Shop apply(Rename update) { return withName(update.name()); }
    }

    @Value
    @With
    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    static class Item {
        @EntityId @EqualsAndHashCode.Include String itemId;
        int stock;

        @InterceptApply Object replace(Sell update) {
            return update.checked() ? update : new Sell(update.shopId(), itemId, update.branchId(), update.stock() + 1, true);
        }
        @Apply Item apply(Restock update) { return withStock(update.stock()); }
        @Apply Item apply(CopyStock update, Branch branch) { return withStock(branch.stock()); }
        @Apply Item apply(CopyStockIfKnown update, @Nullable Branch branch) {
            return withStock(branch == null ? -1 : branch.stock());
        }
    }

    @Value
    @With
    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    static class Special {
        @EntityId @EqualsAndHashCode.Include String itemId;
        int stock;

        @Apply Special apply(Restock update) { return withStock(update.stock()); }
    }

    @Value
    @With
    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    static class Entry {
        @EntityId @EqualsAndHashCode.Include String itemId;
        int stock;

        @Apply Entry apply(Restock update) { return withStock(update.stock()); }
    }

    record OpenShop(String shopId) {
        @Apply Shop apply() {
            return new Shop(shopId, "", List.of(new Item("listed", 0)), new Special("single", 0),
                            Map.of("mapped", new Entry("mapped", 0)));
        }
    }

    record Rename(String shopId, String name) {}

    record RenameByGraph(String shopId, String name) {
        @InterceptApply Graph<Shop> intercept(Graph<Shop> shop) {
            return shop.update(value -> value.withName(name));
        }
    }

    record Sell(String shopId, String itemId, String branchId, int stock, boolean checked) {
        @Apply Branch apply(Branch branch) { return new Branch(branchId, branch.shopId(), stock); }
    }
    record Restock(String shopId, String itemId, int stock) {}

    record CopyStock(String shopId, String itemId, String branchId) {}

    record CopyStockIfKnown(String shopId, String itemId, String branchId) {}

    record Add(String shopId, Object update) {
        @InterceptApply Object intercept() { return List.of(update); }
    }

    @Model
    record Branch(@EntityId String branchId, @Parent(Shop.class) String shopId, int stock) {
        @Apply Branch apply(MoveBranch update, Shop shop) { return new Branch(branchId, shop.getShopId(), stock); }
    }

    record OpenBranch(String branchId, String shopId, int stock) {
        @Apply Branch apply() { return new Branch(branchId, shopId, stock); }
    }

    record MoveBranch(String branchId) {}

    record RestockBranch(String branchId, int stock) {
        @Apply Branch apply(Branch branch, Shop shop) { return new Branch(branchId, shop.getShopId(), stock); }
    }

    /** The other branch does have a parent, but not the one that this update needs. */
    record CopyBranch(String branchId, String fromId) {
        @Apply Branch apply(Branch branch, @Association("fromId") Branch from, Shop shop) {
            return new Branch(branchId, shop.getShopId(), branch.stock() + from.stock());
        }
    }

    @Model
    record Counter(@EntityId String counterId, int count) {}

    record CreateCounter(String counterId) {
        @Apply Counter apply() { return new Counter(counterId, 0); }
    }

    record CountInTwoGraphs(String counterId, String otherId) {
        @InterceptApply List<?> intercept(Graph<Counter> counter) {
            Graph<Counter> first = counter.update(value -> new Counter(value.counterId(), value.count() + 1));
            Graph<Counter> second = first.update(value -> new Counter(value.counterId(), value.count() + 10));
            return otherId == null ? List.of(first, second)
                    : List.of(first, Fluxzero.loadModel(otherId, Counter.class)
                    .update(value -> new Counter(value.counterId(), 100)), second);
        }
    }

    @Model
    static class Sealed {
        @EntityId private final String shopId;
        @Member private final List<Item> items;

        Sealed(String shopId, int stock) {
            this.shopId = Objects.requireNonNull(shopId);
            this.items = List.of(new Item("listed", stock));
        }

        @JsonCreator static Sealed read(@JsonProperty("shopId") String shopId, @JsonProperty("items") List<Item> items) {
            return new Sealed(shopId, items.getFirst().getStock());
        }

        @JsonProperty public String getShopId() { return shopId; }

        @JsonProperty public List<Item> getItems() { return items; }
    }

    record CreateSealed(String shopId) {
        @Apply Sealed apply() { return new Sealed(shopId, 0); }
    }
}
