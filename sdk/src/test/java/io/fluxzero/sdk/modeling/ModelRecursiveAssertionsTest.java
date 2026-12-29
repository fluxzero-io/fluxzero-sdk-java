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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ModelRecursiveAssertionsTest {
    private TestFixture fixture;
    private static final AtomicInteger outer = new AtomicInteger();
    private static final AtomicInteger inner = new AtomicInteger();
    private static final AtomicReference<Runnable> race = new AtomicReference<>();
    private static final List<String> calls = new ArrayList<>();

    @AfterEach
    void close() {
        race.set(null);
        if (fixture != null) {
            fixture.getFluxzero().close();
        }
    }

    private TestFixture fixture(boolean async) {
        outer.set(0);
        inner.set(0);
        calls.clear();
        return fixture = async ? TestFixture.createAsync() : TestFixture.create();
    }

    @Test
    void returnedGuardsOwnReadIsValidatedByTheOuterCommit() {
        fixture(false).givenCommands(new Seed("target", 1), new Seed("witness", 2));
        race.set(() -> CompletableFuture.runAsync(() -> fixture.getFluxzero().apply(fc -> {
            Fluxzero.assertAndApply(new Seed("witness", 0));
            return null;
        }), task -> Thread.ofVirtual().name("nested-witness-update").start(task)).join());
        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(
                        new Message(new WithOwnReference("target", "witness"), Metadata.of("marker", "original"))))
                .expectExceptionalResult(IllegalCommandException.class);
        assertEquals(List.of("witness:2", "witness:0"), calls);
        assertEquals(1, fixture.getFluxzero().modelRepository().load("target", State.class).get().count());
    }

    @Test
    void returnedGuardResolvesAncestorsFromItsOwnChild() {
        fixture(false).givenCommands(new SetInventory("first-parent", true), new SetInventory("other-parent", true),
                                     new SetChild("target", "first-parent", 1),
                                     new SetChild("witness", "other-parent", 2))
                .whenCommand(new WithOwnAncestor(new ChildId("target"), "witness"))
                .expectSuccessfulResult();
        assertEquals(List.of("first-parent", "witness:other-parent"), calls);
    }

    @Test
    void fieldsAndRecordComponentsDelegateInBothPhases() {
        fixture(false).whenCommand(new FieldPhases("fields"))
                .expectExceptionalResult(IllegalCommandException.class);
        assertEquals(List.of("same-name-method", "field-before", "apply", "field-after"), calls);
        assertNull(fixture.getFluxzero().modelRepository().load("fields", State.class).get());
    }

    @Test
    void registeredFieldOnlyModelDoesNotAddRequiredReadsToUnrelatedCommands() {
        fixture = TestFixture.create(FieldOnly.class);
        fixture.whenCommand(new Seed("unrelated", 1)).expectSuccessfulResult();
        assertEquals(1, fixture.getFluxzero().modelRepository().load("unrelated", State.class).get().count());
        fixture.whenExecuting(fc -> Fluxzero.assertLegal(new Object())).expectSuccessfulResult();
    }

    /** The rules of a Model, also those in its fields, are for its own updates. */
    @Test
    void aRegisteredModelDoesNotCheckCommandsThatOnlyReadIt() {
        fixture = TestFixture.create(Depot.class, Box.class);
        fixture.givenCommands(new AddDepot("depot"), new AddBox("one", "depot"))
                .whenCommand(new CountDepots("count", List.of("depot"))).expectSuccessfulResult().andThen()
                .whenCommand(new NoteDepotOf("count", "one")).expectSuccessfulResult().andThen()
                .whenCommand(new EmptyDepot("depot")).expectExceptionalResult(IllegalCommandException.class).andThen()
                .whenApplying(fc -> Fluxzero.loadModel("count", State.class).get().count()).expectResult(6);
    }

    @Model(searchable = false) record Depot(@EntityId String depotId, @AssertLegal Closed guard) {}
    record Closed() {
        @AssertLegal void check(EmptyDepot update, Depot depot) { throw new IllegalCommandException("closed " + depot.depotId()); }
    }
    @Model(searchable = false) record Box(@EntityId String boxId, @Parent(Depot.class) String depotId) {}
    record AddDepot(String depotId) { @Apply Depot apply() { return new Depot(depotId, new Closed()); } }
    record EmptyDepot(String depotId) { @Apply Depot apply(Depot depot) { return depot; } }
    record AddBox(String boxId, String depotId) { @Apply Box apply() { return new Box(boxId, depotId); } }
    record CountDepots(String id, List<String> depotIds) {
        @Apply State apply(@Association("depotIds") List<Graph<Depot>> depots) { return new State(id, depots.size()); }
    }
    record NoteDepotOf(String id, String boxId) {
        @Apply State apply(State state, Box box, Depot depot) { return new State(id, state.count() + depot.depotId().length()); }
    }

    @Test
    void retryTracksEveryModelInANestedCollectionInjection() {
        fixture(false).givenCommands(new Seed("collection", 1),
                                     new SetInventory("one", true), new SetInventory("two", true));
        race.set(() -> CompletableFuture.runAsync(() -> fixture.getFluxzero().apply(fc -> {
            Fluxzero.assertAndApply(new SetInventory("two", false));
            return null;
        })).join());
        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(new WithCollection("collection", List.of("one", "two"))))
                .expectExceptionalResult(IllegalCommandException.class);
        assertEquals(2, inner.get());
        assertEquals(1, fixture.getFluxzero().modelRepository().load("collection", State.class).get().count());
    }

    @Test
    void acceptRebasesChangedWritesWithoutRerunningNestedGuards() {
        fixture = TestFixture.create(DefaultFluxzero.builder().configureModelConflictHandling(
                ModelConflictPolicy.ACCEPT, ModelConflictResolver.retryIfAllowed(), 3));
        fixture.givenCommands(new Seed("accept", 1), new SetInventory("stock", true));
        race.set(() -> CompletableFuture.runAsync(() -> fixture.getFluxzero().apply(fc -> {
            Fluxzero.assertAndApply(new SetInventory("stock", false));
            Fluxzero.assertAndApply(new Seed("accept", 10));
            return null;
        })).join());

        fixture.whenExecuting(fc -> Fluxzero.assertAndApply(new AcceptDependency("accept", "stock")))
                .expectSuccessfulResult();

        assertEquals(1, inner.get(), "ACCEPT rebase must preserve the accepted decision");
        assertEquals(11, fixture.getFluxzero().modelRepository().load("accept", State.class).get().count());
        assertEquals(1, inner.get(), "Replay must not rerun nested guards");
    }

    @Model(searchable = false, cached = false)
    record State(@EntityId String id, int count) {
    }

    record Before(String id) {
        @AssertLegal
        Object check() {
            outer.incrementAndGet();
            return new Deny();
        }

        @Apply
        State apply() {
            return new State(id, 1);
        }
    }

    static class Deny {
        @AssertLegal
        void check() {
            inner.incrementAndGet();
            throw new IllegalCommandException("nested rejection");
        }
    }

    record Seed(String id, int count) {
        @Apply
        State apply(@jakarta.annotation.Nullable State existing) {
            return new State(id, count);
        }
    }

    record Phased(String id) {
        @AssertLegal
        Object before() { return new PhaseGuard(false); }

        @AssertLegal(afterHandler = true)
        Object after() { return new PhaseGuard(true); }

        @Apply
        State apply(State state) { return new State(id, state.count() + 1); }
    }

    record WithOwnReference(String id, String otherId) {
        @AssertLegal Object check() { return new OwnReferenceGuard(otherId); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        State apply(State state) { return new State(id, state.count() + 1); }
    }

    record OwnReferenceGuard(String id) {
        @AssertLegal void check(WithOwnReference original, Metadata metadata, State selected) {
            assertEquals("target", original.id());
            assertEquals("original", metadata.get("marker"));
            assertEquals(id, selected.id());
            calls.add(selected.id() + ":" + selected.count());
            Runnable concurrent = race.getAndSet(null);
            if (concurrent != null) { concurrent.run(); }
            if (selected.count() == 0) { throw new IllegalCommandException("Witness is unavailable"); }
        }
    }

    record WithOwnAncestor(ChildId childId, String otherId) {
        @AssertLegal Object check(Inventory inventory) {
            calls.add(inventory.inventoryId());
            return new OwnAncestorGuard(otherId);
        }
        @Apply Child apply(Child child) { return new Child(child.childId(), child.inventoryId(), child.count() + 1); }
    }

    record OwnAncestorGuard(String childId) {
        @AssertLegal void check(Child child, Inventory inventory) {
            calls.add(child.childId() + ":" + inventory.inventoryId());
        }
    }

    static class ChildId extends Id<Child> {
        ChildId(String id) { super(id); }
    }

    record PhaseGuard(boolean after) {
        @AssertLegal
        void before(Phased payload, Metadata metadata, User user, State state) {
            assertEquals(false, after);
            assertEquals("original", metadata.get("marker"));
            assertEquals("caller", user.getName());
            assertEquals(payload.id(), state.id());
            calls.add("before:" + state.count());
        }

        @AssertLegal(afterHandler = true)
        void after(Phased payload, Metadata metadata, User user, State state) {
            assertEquals(true, after);
            assertEquals("original", metadata.get("marker"));
            assertEquals("caller", user.getName());
            assertEquals(payload.id(), state.id());
            calls.add("after:" + state.count());
        }
    }

    @Model(searchable = false)
    record Inventory(@EntityId String inventoryId, boolean allowed) { }

    record SetInventory(String inventoryId, boolean allowed) {
        @Apply
        Inventory apply(@jakarta.annotation.Nullable Inventory existing) { return new Inventory(inventoryId, allowed); }
    }

    record AcceptDependency(String id, String inventoryId) {
        @AssertLegal
        Object check() { return new InventoryGuard(); }

        @Apply(conflictPolicy = ModelConflictPolicy.ACCEPT)
        State apply(State state) {
            runRace();
            return new State(id, state.count() + 1);
        }
    }

    static class InventoryGuard {
        @AssertLegal
        void check(Inventory inventory) {
            inner.incrementAndGet();
            if (!inventory.allowed()) {
                throw new IllegalCommandException("inventory denied");
            }
        }
    }

    private static void runRace() {
        Runnable action = race.getAndSet(null);
        if (action != null) {
            action.run();
        }
    }

    record Unmatched(String id) {
        @AssertLegal
        Object check() { return new MixedGuard(); }

        @Apply
        State apply() { return new State(id, 1); }
    }

    static class MixedGuard {
        @AssertLegal(priority = 10)
        void other(Before differentPayload, Inventory missing) {
            throw new AssertionError("An unrelated guard must not be selected");
        }

        @AssertLegal
        void matching(Unmatched payload) { inner.incrementAndGet(); }
    }

    static class FieldPhases {
        final String id;
        @AssertLegal
        final GuardRecord check = new GuardRecord(new FieldGuard());

        FieldPhases(String id) { this.id = id; }

        @AssertLegal(priority = 10)
        void check() { calls.add("same-name-method"); }

        @Apply
        State apply() {
            calls.add("apply");
            return new State(id, 1);
        }
    }

    record GuardRecord(@AssertLegal FieldGuard guard) { }

    static class FieldGuard {
        @AssertLegal
        void before() { calls.add("field-before"); }

        @AssertLegal(afterHandler = true)
        void after() {
            calls.add("field-after");
            throw new IllegalCommandException("field after rejection");
        }
    }

    static class FieldModelId extends Id<FieldModel> {
        FieldModelId(String id) { super(id); }
    }

    @Model(searchable = false)
    record FieldModel(@EntityId FieldModelId fieldModelId, @AssertLegal Deny guard) { }

    @Model(searchable = false)
    static class FieldOnly {
        @EntityId
        String otherId;
        @AssertLegal
        final Deny guard = new Deny();
    }

    record WithCollection(String id, List<String> inventoryIds) {
        @AssertLegal
        Object check() { return new CollectionGuard(); }

        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        State apply(State state) {
            runRace();
            return new State(id, state.count() + 1);
        }
    }

    static class CollectionGuard {
        @AssertLegal
        void check(@Association("inventoryIds") List<Graph<Inventory>> inventory) {
            inner.incrementAndGet();
            assertEquals(2, inventory.size());
            if (inventory.stream().anyMatch(value -> !value.get().allowed())) {
                throw new IllegalCommandException("collection denied");
            }
        }
    }

    @Model(searchable = false, cached = false)
    record Child(@EntityId String childId, @Parent(Inventory.class) String inventoryId, int count) { }

    record SetChild(String childId, String inventoryId, int count) {
        @Apply
        Child apply(@jakarta.annotation.Nullable Child existing) { return new Child(childId, inventoryId, count); }
    }

    /** A validator uses its own reference, also if that is null, and otherwise the one of the update that contains it. */
    @Test
    void theNearestReferenceSelectsTheModel() {
        calls.clear();
        fixture(false).givenCommands(new SetInventory("outer", true), new SetInventory("inner", true))
                .whenExecuting(fc -> {
                    Fluxzero.assertLegal(new WithReferences("outer", new OwnReference("inner"), new NoReference()));
                    Fluxzero.assertLegal(new WithReferences("outer", new OwnReference(null), new NoReference()));
                })
                .expectSuccessfulResult();
        assertEquals(List.of("outer", "outer", "own inner", "own none"), calls.stream().sorted().toList());
    }

    record WithReferences(String inventoryId, @AssertLegal OwnReference first, @AssertLegal NoReference second) {
    }

    record OwnReference(String inventoryId) {
        @AssertLegal
        void check(@Nullable Inventory inventory) {
            calls.add("own " + (inventory == null ? "none" : inventory.inventoryId()));
        }
    }

    record NoReference() {
        @AssertLegal
        void check(@Nullable Inventory inventory) {
            calls.add(inventory == null ? "none" : inventory.inventoryId());
        }
    }
}
