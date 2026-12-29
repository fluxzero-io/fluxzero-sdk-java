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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.Association;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ModelGraphReadConflictTest {
    private static final AtomicInteger attempts = new AtomicInteger();
    private static final AtomicReference<Runnable> manualReadRace = new AtomicReference<>();
    private static final AtomicReference<Graph<Aliased>> absentAliasGraph = new AtomicReference<>();

    @ParameterizedTest
    @CsvSource({"remove,value", "remove,id", "remove,children", "remove,current",
            "reassign,value", "reassign,id", "remove,sequence", "remove,revision", "remove,event", "remove,time", "remove,literal", "reassign,literal", "remove,current-literal", "reassign,current-literal"})
    void positiveAliasSelectionIsProtectedEvenWithoutReadingItsValue(String change, String access) {
        GateClient client = new GateClient();
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(app, new ChangeAlias("owner", "selected", null, "typed"));
            AtomicBoolean once = new AtomicBoolean();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("receipt") && once.compareAndSet(false, true)) {
                    assertTrue(request.getReadAliasIds().contains("selected"), request::toString);
                    commit(app, new ChangeAlias("owner", "old", "selected", "typed"));
                    if (change.equals("reassign")) {
                        commit(app, new ChangeAlias("second", "selected", null, "typed"));
                    }
                }
            };
            attempts.set(0);
            commit(app, new ObserveAlias("receipt", access));
            assertEquals(2, attempts.get());
        }
    }

    record ObserveAlias(String receiptId, String access) {
        @AssertLegal void check() {
            attempts.incrementAndGet();
            Graph<Aliased> graph = switch (access) {
                case "literal" -> Fluxzero.loadGraph("selected", Aliased.class, false);
                case "current-literal" -> Fluxzero.loadCurrentGraph("selected", Aliased.class, false);
                default -> Fluxzero.loadGraph("selected", Aliased.class);
            };
            switch (access) {
                case "id" -> graph.id();
                case "children" -> graph.children();
                case "current" -> graph.current();
                case "sequence" -> graph.sequenceNumber();
                case "revision" -> graph.revisionStateIndex();
                case "event" -> graph.lastEventId();
                case "time" -> graph.timestamp();
                default -> graph.get();
            }
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Receipt apply() { return new Receipt(receiptId, 0); }
    }

    @Test
    void canonicalApplyBindingDoesNotInheritANestedAssertionAlias() {
        GateClient client = new GateClient();
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .configureModelConflictHandling(ModelConflictPolicy.ACCEPT, context -> ModelConflictResolver.Resolution.RETRY,
                                                3).build(client)) {
            commit(app, new ChangeAlias("owner", "selected", null, "typed"));
            commit(app, new RetryReceipt("receipt", 0));
            AtomicBoolean checked = new AtomicBoolean();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("receipt")) {
                    assertEquals(ModelConflictPolicy.ACCEPT, request.getConflictPolicy());
                    assertTrue(request.getReadAliasIds().isEmpty(), request::toString);
                    checked.set(true);
                }
            };
            commit(app, new CanonicalAfterAliasCheck("receipt", "owner"));
            assertTrue(checked.get());
        }
    }
    record CanonicalAfterAliasCheck(String receiptId, String aliasId) {
        @AssertLegal void check() { Fluxzero.assertLegal(new AliasGuard("selected")); }
        @Apply(conflictPolicy = ModelConflictPolicy.ACCEPT)
        Receipt apply(Receipt receipt, Aliased canonical) { return new Receipt(receiptId, canonical.alias().length()); }
    }
    record AliasGuard(String aliasId) {
        @AssertLegal void check(Graph<Aliased> graph) { assertEquals("owner", graph.id()); }
    }

    @Test
    void injectedAliasReadsSeeTheirOwnStagedRemoval() {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(new GateClient())) {
            commit(app, new ChangeAlias("owner", "selected", null, "typed"));
            commit(app, new RenameAndCheckAlias("owner"));
        }
    }
    record RenameAndCheckAlias(String aliasId) {
        @AssertLegal void before() { Fluxzero.assertLegal(new AliasExpectation("selected", "owner")); }
        @Apply Aliased apply(Aliased previous) { return new Aliased(aliasId, "old"); }
        @AssertLegal(afterHandler = true) void after() { Fluxzero.assertLegal(new AliasExpectation("selected", null)); }
    }
    record AliasExpectation(String aliasId, String expected) {
        @AssertLegal void check(Graph<Aliased> graph) {
            assertEquals(expected, graph.get() == null ? null : graph.get().aliasId());
        }
    }

    @Test
    void injectedDeletedCanonicalIdentityStillShadowsAStagedAlias() {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(new GateClient())) {
            commit(app, new ChangeAlias("selected", "other", null, "typed"));
            commit(app, new ChangeAlias("selected", null, "other", "typed"));
            commit(app, new ChangeAlias("owner", "old", null, "typed"));
            commit(app, new CheckDeletedCanonical("owner"));
        }
    }
    record CheckDeletedCanonical(String aliasId) {
        @AssertLegal void before() { Fluxzero.assertLegal(new AliasExpectation("selected", null)); }
        @Apply Aliased apply(Aliased previous) { return new Aliased(aliasId, "selected"); }
        @AssertLegal(afterHandler = true) void after() {
            assertNull(Fluxzero.loadGraph("selected", Aliased.class).get());
            Fluxzero.assertLegal(new AliasExpectation("selected", null));
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "1,false", "1,true", "2,false", "2,true"})
    void currentKeepsExactMissingIdentityWhenAnAliasIsAssigned(int readOrder, boolean committed) {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(new GateClient())) {
            commit(app, new ChangeAlias("owner", "old", null, "typed"));
            absentAliasGraph.set(app.apply(fc -> Fluxzero.loadCurrentGraph("free", Aliased.class)));
            if (committed) { commit(app, new ChangeAlias("owner", "free", "old", "typed")); }
            commit(app, new AssignMissingAlias("owner", "free", readOrder));
        } finally { absentAliasGraph.set(null); }
    }
    record AssignMissingAlias(String aliasId, String alias, int readOrder) {
        @Apply Aliased apply(Aliased before) { return new Aliased(aliasId, alias); }
        @AssertLegal(afterHandler = true) void check() {
            Graph<Aliased> current = absentAliasGraph.get().current();
            if (readOrder == 1) { assertEquals("free", current.id()); }
            if (readOrder == 2) { assertTrue(current.namedChildren("unrelated", false).isEmpty()); }
            assertNull(current.get(), "current() must not redirect an exact missing Model to a newly staged alias");
        }
    }

    @Test
    void currentShortcutsKeepTheAttemptBoundaryUntilRetry() {
        GateClient client = new GateClient();
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(app, new CreateParent("parent", 10));
            manualReadRace.set(() -> CompletableFuture.runAsync(() -> commit(app, new CreateChild("child", "parent")),
                    task -> Thread.ofVirtual().name("manual-graph-writer").start(task)).join());
            AtomicInteger submissions = new AtomicInteger();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("receipt")) { submissions.incrementAndGet(); }
            };
            commit(app, new PinManualReads("receipt", "parent"));
            assertEquals(2, submissions.get());
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());
        } finally { manualReadRace.set(null); }
    }
    record PinManualReads(String receiptId, String parentId) {
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Receipt apply() {
            Graph<ParentModel> first = Fluxzero.loadGraph(parentId, ParentModel.class);
            int size = first.children().size();
            Runnable race = manualReadRace.getAndSet(null);
            if (race != null) { race.run(); }
            Graph<ParentModel> current = Fluxzero.loadCurrentGraph(parentId, ParentModel.class);
            assertEquals(size, current.children().size());
            assertEquals(first.stateIndex(), current.stateIndex());
            assertEquals(size, first.current().children().size());
            return new Receipt(receiptId, size);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "untyped", "current", "literal", "current-literal"})
    void manualReadsSeeOwnStagedAliasChangesAndDeletion(String route) {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(new GateClient())) {
            commit(app, new ChangeAlias("aliased", "old", null, route));
            commit(app, new ChangeAlias("aliased", "new", "old", route));
            commit(app, new ChangeAlias("aliased", null, "new", route));
        }
    }

    @Model(searchable = false) record Aliased(@EntityId String aliasId, @Alias String alias) {}

    record ChangeAlias(String aliasId, String alias, String previousAlias, String route) {
        @Apply Aliased apply(@jakarta.annotation.Nullable Aliased before) {
            return alias == null ? null : new Aliased(aliasId, alias);
        }
        @AssertLegal(afterHandler = true)
        void check() {
            if (alias != null) {
                assertEquals(new Aliased(aliasId, alias), read(alias).get());
                assertEquals(aliasId, read(alias).id());
            }
            if (previousAlias != null) { assertEquals(null, read(previousAlias).get()); }
            assertEquals(alias == null ? null : new Aliased(aliasId, alias), read(aliasId).get());
        }
        private Graph<?> read(String id) {
            return switch (route) {
                case "untyped" -> Fluxzero.loadGraph((Object) id);
                case "current" -> Fluxzero.loadCurrentGraph(id, Aliased.class);
                case "literal" -> Fluxzero.loadGraph(id, Aliased.class, false);
                case "current-literal" -> Fluxzero.loadCurrentGraph(id, Aliased.class, false);
                default -> Fluxzero.loadGraph(id, Aliased.class);
            };
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"manual", "helper", "caught-helper"})
    void acceptReappliesManualAndNestedApplyDependencies(String route) {
        GateClient client = new GateClient();
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(app, new CreateParent("parent", 10));
            commit(app, new SeedReceipt("receipt"));
            AtomicInteger submissions = new AtomicInteger();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("receipt") && submissions.incrementAndGet() == 1) {
                    assertFalse(request.getReadRelationships().isEmpty());
                    commit(app, new CreateChild("child", "parent"));
                }
            };
            commit(app, new CountChildren("receipt", "parent", route));
            assertEquals(2, submissions.get());
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());
        }
    }
    record CountChildren(String receiptId, String parentId, String route) {
        @Apply(conflictPolicy = ModelConflictPolicy.ACCEPT) Receipt apply(Receipt previous) {
            if (!route.equals("manual")) {
                AtomicInteger count = new AtomicInteger();
                try { Fluxzero.assertLegal(new MembershipGuard(parentId, route.equals("caught-helper"), count)); }
                catch (IllegalCommandException ignored) { /* The read still contributed to this decision. */ }
                return new Receipt(receiptId, count.get());
            }
            return new Receipt(receiptId, Fluxzero.loadGraph(parentId, ParentModel.class).children().size());
        }
    }
    record MembershipGuard(String parentId, boolean reject, AtomicInteger count) {
        @AssertLegal void check(Graph<ParentModel> parent) {
            count.set(parent.children().size());
            if (reject) { throw new IllegalCommandException("Deliberate rejection"); }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "untyped", "current", "shortcut", "metadata", "value-first", "repository"})
    void manualGraphAssertionsProtectInitiallyEmptyMembership(String route) {
        GateClient client = new GateClient();
        try (Fluxzero fluxzero = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(fluxzero, new CreateParent("parent", 1));
            AtomicBoolean once = new AtomicBoolean();
            AtomicInteger relationshipReads = new AtomicInteger();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("contender") && once.compareAndSet(false, true)) {
                    relationshipReads.set(request.getReadRelationships().size());
                    commit(fluxzero, new CreateChild("winner", "parent"));
                }
            };
            CompletionException rejected = assertThrows(CompletionException.class,
                    () -> commit(fluxzero, new ManualChild("contender", "parent", route)));
            Throwable cause = rejected;
            while (cause.getCause() != null) { cause = cause.getCause(); }
            assertInstanceOf(IllegalCommandException.class, cause);
            assertTrue(relationshipReads.get() > 0, "Manual reads must register membership");
            assertEquals(1, fluxzero.apply(fc -> Fluxzero.loadCurrentGraph("parent", ParentModel.class)
                    .children().size()).intValue());
        }
    }

    record ManualChild(String childId, String parentId, String route) {
        @AssertLegal
        void check() {
            Graph<?> parent = switch (route) {
                case "untyped", "metadata" -> Fluxzero.loadGraph((Object) parentId);
                case "current" -> Fluxzero.loadCurrentGraph(parentId, ParentModel.class);
                case "shortcut" -> Fluxzero.loadGraph(parentId, ParentModel.class).current();
                case "repository" -> Fluxzero.get().modelRepository()
                        .loadGraph(parentId, ParentModel.class, Graph.Options.DEFAULT);
                default -> Fluxzero.loadGraph(parentId, ParentModel.class);
            };
            if (route.equals("value-first")) { parent.get(); }
            int size = route.equals("metadata") ? parent.namedChildren("Child", false).size()
                    : parent.children("children", Child.class).size();
            if (size >= 1) { throw new IllegalCommandException("Parent is full"); }
        }

        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        Child apply() { return new Child(childId, parentId); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"model", "graph", "returned", "explicit", "metadata"})
    void independentProductUpdateInvalidatesReservation(String route) {
        GateClient client = new GateClient();
        try (Fluxzero fluxzero = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(fluxzero, new SetProduct("product", true));
            // Warm the ordinary Model cache before evaluating the invariant.
            fluxzero.apply(fc -> fc.modelRepository().load("product", Product.class));
            AtomicBoolean once = new AtomicBoolean();
            client.beforeCommit = request -> {
                if (request.getReadModelIds().contains("reservation") && once.compareAndSet(false, true)) {
                    commit(fluxzero, new SetProduct("product", false));
                }
            };
            CompletionException failure = assertThrows(CompletionException.class,
                    () -> commit(fluxzero, reservation("reservation", "product", route)));
            assertInstanceOf(IllegalCommandException.class, rootCause(failure));
            assertTrue(once.get(), "The original active read must reach commit before the concurrent update");
            assertFalse(fluxzero.apply(fc -> fc.modelRepository().load("reservation", Reservation.class).isPresent())
                                .booleanValue());
        }
    }

    private static Throwable rootCause(Throwable failure) {
        while (failure.getCause() != null) { failure = failure.getCause(); }
        return failure;
    }

    @Model(searchable = false)
    record MemberOwner(@EntityId String ownerId, @Member List<GuardedMember> members) {}
    static class MemberOwnerId extends Id<MemberOwner> { MemberOwnerId(String id) { super(id); } }
    record RenameGuardedMember(MemberOwnerId ownerId, String itemId, String productId) {}
    record GuardedMember(@EntityId String itemId, int changes) {
        @AssertLegal void check(RenameGuardedMember event, Graph<Product> product) { requireActive(product.get()); }
        @Apply GuardedMember apply(RenameGuardedMember event) { return new GuardedMember(itemId, changes + 1); }
    }

    private static Object reservation(String reservationId, String productId, String route) {
        return switch (route) {
            case "model" -> new ReserveWithModel(reservationId, productId);
            case "graph" -> new ReserveWithGraph(reservationId, productId);
            case "returned" -> new ReserveWithGuard(reservationId, productId);
            case "explicit" -> new ReserveWithHelper(reservationId, productId);
            default -> new Message(new ReserveFromContext(reservationId), Metadata.of("product", productId));
        };
    }

    @Model(searchable = false)
    record Product(@EntityId String productId, boolean active) {}

    @Model(searchable = false)
    record Reservation(@EntityId String reservationId) {}

    record SetProduct(String productId, boolean active) {
        @Apply Product apply(@jakarta.annotation.Nullable Product current) { return new Product(productId, active); }
    }

    private static void requireActive(Product product) {
        if (product == null || !product.active()) { throw new IllegalCommandException("Product is not active"); }
    }

    record ReserveWithModel(String reservationId, String productId) {
        @AssertLegal void check(@jakarta.annotation.Nullable Product product) { requireActive(product); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply() { return new Reservation(reservationId); }
    }

    record ReserveWithGraph(String reservationId, String productId) {
        @AssertLegal void check(Graph<Product> product) { requireActive(product.get()); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply() { return new Reservation(reservationId); }
    }

    record ReserveWithGuard(String reservationId, String productId) {
        @AssertLegal ProductGuard check() { return new ProductGuard(productId); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply() { return new Reservation(reservationId); }
    }

    record ProductGuard(String productId) {
        @AssertLegal void check(@jakarta.annotation.Nullable Product product) { requireActive(product); }
    }

    record ReserveWithHelper(String reservationId, String productId) {
        @AssertLegal void check() { Fluxzero.assertLegal(new ProductGuard(productId)); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply() { return new Reservation(reservationId); }
    }

    record ReserveFromContext(String reservationId) {
        @AssertLegal void check(@Association("product") @jakarta.annotation.Nullable Product product) {
            requireActive(product);
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply() { return new Reservation(reservationId); }
    }

    @Test
    void dynamicWritesRetryUsingFreshChildRevisions() throws Exception {
        GateClient client = new GateClient();
        try (Fluxzero fluxzero = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(fluxzero, new CreateParent("parent", 10));
            commit(fluxzero, new CreateChild("child", "parent"));
            commit(fluxzero, new SeedLeaf("first-leaf", "child"));
            commit(fluxzero, new SeedLeaf("second-leaf", "child"));
            client.armed.set(true);
            CompletableFuture<?> first = CompletableFuture.supplyAsync(() -> commit(fluxzero, new IncrementLeaves("child")),
                    task -> Thread.ofVirtual().name("dynamic-write-contender").start(task));
            first.whenComplete((result, failure) -> {
                if (failure != null) { client.entered.completeExceptionally(failure); }
            });
            try {
                client.entered.get(10, TimeUnit.SECONDS);
                commit(fluxzero, new SetLeaf("first-leaf", 10));
            } finally {
                client.release.complete(null);
            }
            first.get(10, TimeUnit.SECONDS);
            fluxzero.cache().clear();
            assertEquals(11, fluxzero.apply(fc -> fc.modelRepository().load("first-leaf", Leaf.class).get().version()).intValue());
            assertEquals(1, fluxzero.apply(fc -> fc.modelRepository().load("second-leaf", Leaf.class).get().version()).intValue());
        } finally {
            client.release.complete(null);
        }
    }

    @Test
    void retryRechecksInitiallyEmptyChildrenBeforeCreatingAnotherIdentity() throws Exception {
        GateClient client = new GateClient();
        try (Fluxzero fluxzero = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            commit(fluxzero, new CreateParent("parent", 1));
            attempts.set(0);
            client.armed.set(true);
            // A CompletableFuture wait can help execute queued common-pool tasks on the waiting test thread.
            // The gated contender must run independently so that this thread can release its transport gate.
            CompletableFuture<?> first = CompletableFuture.supplyAsync(() ->
                    commit(fluxzero, new CreateChild("first", "parent")),
                    task -> Thread.ofVirtual().name("graph-conflict-contender").start(task));
            first.whenComplete((result, failure) -> {
                if (failure != null) {
                    client.entered.completeExceptionally(failure);
                }
            });
            try {
                client.entered.get(10, TimeUnit.SECONDS);
                commit(fluxzero, new CreateChild("second", "parent"));
            } finally {
                client.release.complete(null);
            }
            CompletionException failure = assertThrows(CompletionException.class, first::join);
            Throwable cause = failure;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertInstanceOf(IllegalCommandException.class, cause);
            assertEquals(2, attempts.get());
            assertEquals(1, fluxzero.apply(fc -> fc.modelRepository()
                    .loadGraph("parent", ParentModel.class, Graph.Options.DEFAULT)
                    .children("children", Child.class).size()).intValue());
        } finally {
            client.release.complete(null);
        }
    }

    private static Object commit(Fluxzero fluxzero, Object command) {
        return fluxzero.apply(fc -> fc.executeModelCommit(Message.asMessage(command)).join());
    }

    /** Gates transport only; every conflict decision is made by the real LocalClient Model store. */
    private static class GateClient extends LocalClient {
        volatile Consumer<CommitModels> beforeCommit = ignored -> {};
        final AtomicBoolean armed = new AtomicBoolean();
        final CompletableFuture<Void> entered = new CompletableFuture<>();
        final CompletableFuture<Void> release = new CompletableFuture<>();

        GateClient() {
            super(null);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient delegate = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(EventStoreClient.class.getClassLoader(),
                    new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("commitModels")) {
                            beforeCommit.accept((CommitModels) arguments[0]);
                        }
                        if (method.getName().equals("commitModels") && armed.compareAndSet(true, false)) {
                            entered.complete(null);
                            release.get(10, TimeUnit.SECONDS);
                        }
                        try {
                            return method.invoke(delegate, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.ACCEPT)
    record ParentModel(@EntityId String parentId, int capacity) {
    }

    @Model(searchable = false)
    record Child(@EntityId String childId,
                 @Parent(value = ParentModel.class, pathInParent = "children") String parentId) {
    }

    record CreateParent(String parentId, int capacity) {
        @Apply
        ParentModel apply(@jakarta.annotation.Nullable ParentModel existing) {
            return new ParentModel(parentId, capacity);
        }
    }

    record CreateChild(String childId, String parentId) {
        @AssertLegal
        void check(Graph<ParentModel> parent) {
            if (childId.equals("first")) {
                attempts.incrementAndGet();
            }
            if (parent.children("children", Child.class).size() >= parent.get().capacity()) {
                throw new IllegalCommandException("Parent is full");
            }
        }

        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        Child apply() {
            return new Child(childId, parentId);
        }
    }

    @Model(searchable = false)
    record Receipt(@EntityId String receiptId, int observed) {
    }

    record SeedReceipt(String receiptId) {
        @Apply
        Receipt apply() {
            return new Receipt(receiptId, -1);
        }
    }

    @Model(searchable = false)
    record Leaf(@EntityId String leafId, @Parent(value = Child.class, pathInParent = "leaves") String childId,
                int version) {
    }

    record SeedLeaf(String leafId, String childId) {
        @Apply
        Leaf apply() {
            return new Leaf(leafId, childId, 0);
        }
    }

    record SetLeaf(String leafId, int version) {
        @Apply Leaf apply(Leaf current) { return new Leaf(leafId, current.childId(), version); }
    }

    record IncrementLeaves(String childId) {
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        List<Leaf> apply(Graph<Child> child) {
            return child.childModels(Leaf.class).stream()
                    .map(leaf -> new Leaf(leaf.leafId(), leaf.childId(), leaf.version() + 1)).toList();
        }
    }

    record RetryReceipt(String receiptId, int observed) {
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY)
        Receipt apply(@jakarta.annotation.Nullable Receipt existing) {
            return new Receipt(receiptId, observed);
        }
    }
}
