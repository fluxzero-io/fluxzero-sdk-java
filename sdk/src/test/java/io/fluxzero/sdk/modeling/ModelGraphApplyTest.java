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

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import lombok.With;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class ModelGraphApplyTest {
    private static final OrderId order = new OrderId("1");
    private static final ShipmentId a = new ShipmentId("a"), b = new ShipmentId("b"), c = new ShipmentId("c");

    private final List<TestFixture> fixtures = new ArrayList<>();

    @AfterEach
    void close() {
        fixtures.forEach(fixture -> fixture.getFluxzero().close());
    }

    private TestFixture shipped(boolean async) {
        TestFixture fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixtures.add(fixture);
        return fixture.givenCommands(new CreateOrder(order), new CreateShipment(a, order),
                                     new CreateShipment(b, order));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharedChangeOfDerivedGraphsAppliesOnce(boolean async) {
        CloseOrder command = new CloseOrder(order);
        shipped(async).whenCommand(command)
                .expectSuccessfulResult().expectNoErrors().expectOnlyEvents(command)
                .expectThat(fc -> {
                    fc.cache().clear();
                    assertEquals(new Order(order, 1), Fluxzero.loadModel(order).get());
                    assertNull(Fluxzero.loadModel(a).get());
                    assertNull(Fluxzero.loadModel(b).get());
                });
    }

    @Test
    void changesOfOneModelKeepTheirOrder() {
        TestFixture.create().givenCommands(new Count("counter", 1)).whenCommand(new CountInTurns("counter"))
                .expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals(1234, Fluxzero.loadModel("counter", Counter.class).get().value());
                    fc.cache().clear();
                    assertEquals(1234, Fluxzero.loadModel("counter", Counter.class).get().value());
                });
    }

    /** Later parts of the commit build on the change that the equal one follows, and see each revision once. */
    @Test
    void aGraphChangeWithoutEffectKeepsTheEarlierChange() {
        seen.clear();
        TestFixture.create().givenCommands(new Count("counter", 1)).whenCommand(new CountOnce("counter"))
                .expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals(List.of(1234, 123, 12, 1), seen);
                    assertEquals(12345, Fluxzero.loadModel("counter", Counter.class).get().value());
                    fc.cache().clear();
                    assertEquals(12345, Fluxzero.loadModel("counter", Counter.class).get().value());
                });
    }

    private static final List<Integer> seen = new ArrayList<>();

    record CountOnce(String counterId) {
        @InterceptApply List<Object> count(Graph<Counter> counter) {
            return List.of(new Count(counterId, 2), counter.update(c -> c), counter.update(c -> c.next(3)), counter.update(c -> c),
                           new Count(counterId, 4), new CountSeen(counterId));
        }
    }
    record CountSeen(String counterId) {
        @AssertLegal void check(Graph<Counter> counter) {
            for (Graph<Counter> revision = counter; revision != null && revision.isPresent(); revision = revision.previous()) {
                seen.add(revision.get().value());
            }
        }
        @Apply Counter apply(Counter counter) { return counter.next(5); }
    }

    @Model(searchable = false) record Counter(@EntityId String counterId, int value) {
        Counter next(int digit) { return new Counter(counterId, value * 10 + digit); }
    }
    record CountInTurns(String counterId) {
        @InterceptApply List<Object> count(Graph<Counter> counter) {
            return List.of(counter.update(c -> c.next(2)), new Count(counterId, 3), counter.update(c -> c.next(4)));
        }
    }
    record Count(String counterId, int digit) {
        @Apply Counter create() { return new Counter(counterId, digit); }
        @Apply Counter apply(Counter counter) { return counter.next(digit); }
    }

    @ParameterizedTest
    @CsvSource({"RETRY,change", "RETRY,add", "FAIL,change", "ACCEPT,change"})
    void detectsConcurrentChanges(ModelConflictPolicy policy, String change) {
        GateClient client = new GateClient();
        try (Fluxzero app = app(client); Fluxzero other = app(client)) {
            commit(app, new CreateOrder(order), new CreateShipment(a, order), new CreateShipment(b, order));
            Object command = policy == ModelConflictPolicy.FAIL
                    ? new RemoveOrFail(order) : policy == ModelConflictPolicy.ACCEPT
                    ? new RemoveAnyway(order) : new RemoveShipments(order);
            AtomicReference<Object> concurrent = new AtomicReference<>(
                    change.equals("add") ? new CreateShipment(c, order) : new SetVersion(b, 5));
            List<CommitModels> attempts = new ArrayList<>();
            client.beforeCommit = request -> {
                if (request.getSubsteps().stream().flatMap(step -> step.getTargets().stream())
                        .anyMatch(target -> target.getModelId().equals(a.toString()))) {
                    attempts.add(request);
                }
                Object next = attempts.isEmpty() ? null : concurrent.getAndSet(null);
                if (next != null) { commit(other, next); }
            };
            if (policy == ModelConflictPolicy.FAIL) {
                Throwable failure = assertThrows(CompletionException.class, () -> commit(app, command));
                while (failure.getCause() != null) { failure = failure.getCause(); }
                assertInstanceOf(ModelCommitConflictException.class, failure);
                assertEquals(1, attempts.size());
                assertEquals(5, other.apply(fc -> Fluxzero.loadModel(b).get()).version());
            } else {
                commit(app, command);
                if (policy == ModelConflictPolicy.RETRY) { assertEquals(2, attempts.size()); }
                app.apply(fc -> {
                    fc.cache().clear();
                    assertTrue(Fluxzero.loadGraph(order).children(Shipment.class).isEmpty());
                    return null;
                });
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesResultsThatCannotBeApplied(boolean async) {
        refuse(async, new ReturnStream(order), "return type is not supported");
        refuse(async, new ReturnOptional(order), "return type is not supported");
        refuse(async, new ReturnArray(order), "return type is not supported");
        refuse(async, new ReturnEntity(a), "return type is not supported");
        refuse(async, new ReturnRawList(order), "return type is not supported");
        refuse(async, new ReturnText(order), "return type is not supported");
        refuse(async, new ReturnBox(order), "return type is not supported");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesInvalidGraphs(boolean async) {
        refuse(async, new ReturnNullGraph(a), "use Graph.delete()");
        refuse(async, new ReturnNullElement(order), "use Graph.delete()");
        refuse(async, new ReturnOtherType(order), "instead of " + Shipment.class.getName());
        refuse(async, new ReturnApplied(a), "result of Graph.apply");
        refuse(async, new ReturnOtherId(a), "changes the ID");
        refuse(async, new ReturnTwice(order), "is written by both");
    }

    @Test
    void aMemberOfAJavaTypeIsUpdatedNextToAnInjectedModel() {
        LocalClient client = LocalClient.newInstance(null);
        NoteId id = new NoteId("note");
        try (Fluxzero writer = app(client)) {
            commit(writer, new CreateNote(id), new SetNoteText(id, "changed"));
        }
        try (Fluxzero reader = app(client)) {
            reader.apply(fc -> { assertEquals("changed", Fluxzero.loadModel(id).get().text()); return null; });
        }
    }

    @Test
    void legalityChecksEvaluateReturnedGraphsWithoutChangingThem() {
        try (Fluxzero app = app(LocalClient.newInstance(null))) {
            commit(app, new CreateOrder(order), new CreateShipment(a, order), new CreateShipment(b, order));
            app.apply(fc -> { Fluxzero.assertLegal(new RemoveShipments(order)); return null; });
            app.apply(fc -> assertThrows(IllegalStateException.class,
                                         () -> Fluxzero.assertLegal(new ReturnStream(order))));
            app.apply(fc -> assertThrows(IllegalStateException.class,
                                         () -> Fluxzero.assertLegal(new ReturnOtherId(a))));
            assertEquals(List.of(1, 1), app.apply(fc -> Fluxzero.loadGraph(order).children(Shipment.class).stream()
                    .map(shipment -> shipment.get().version()).toList()));

            commit(app, new CheckedRemove(order));
            app.apply(fc -> {
                assertTrue(Fluxzero.loadGraph(order).children(Shipment.class).isEmpty());
                assertEquals(2, fc.eventStore().getEvents(a.toString()).count());
                return null;
            });
            commit(app, new CreateShipment(c, order), new SetVersion(c, 99));
            app.apply(fc -> assertThrows(IllegalCommandException.class,
                                         () -> Fluxzero.assertLegal(new RemoveShipments(order))));
        }
    }

    /** A cached Order does not prove which shipments it has. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readsCurrentChildrenThroughACachedModel(boolean applyOnModel) {
        GateClient client = new GateClient();
        try (Fluxzero app = app(client)) {
            commit(app, new CreateOrder(order));
            app.apply(fc -> assertDoesNotThrow(() -> Fluxzero.loadModel(order).get()));
            client.trackUpdates = false;
            commit(app, new CreateShipment(a, order));
            if (applyOnModel) {
                Throwable failure = assertThrows(Throwable.class, () -> commit(app, new RemoveFromOrder(order)));
                assertTrue(message("declare the @Apply on the update").test(failure), failure::toString);
            } else {
                commit(app, new RemoveLoaded(order));
                app.apply(fc -> { assertNull(Fluxzero.loadModel(a).get()); return null; });
            }
        }
    }

    @Test
    void leavesLegacyAppliesAlone() {
        assertTrue(EntityMetadata.of(LegacyUpdate.class).handlerMethods().stream()
                           .noneMatch(EntityMetadata.HandlerMethod::unsupportedApplyResult));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void changesAreKeptWhenNavigatingToAnotherModel(boolean toParent, boolean typed) {
        shipped(false).whenCommand(new ChangeBoth(order, a, toParent, typed)).expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals(5, Fluxzero.loadModel(order).get().closed());
                    assertEquals(5, Fluxzero.loadModel(a).get().version());
                });
    }

    /** An apply only stores Models of its own type; events that were stored that way must stay readable. */
    @Test
    void anApplyLeavesOutTheChangeOfAParent() {
        shipped(false).whenCommand(new UpdateShipmentsOfClosed(order)).expectSuccessfulResult()
                .expectThat(fc -> {
                    fc.cache().clear();
                    assertEquals(0, Fluxzero.loadModel(order).get().closed());
                    assertEquals(5, Fluxzero.loadModel(a).get().version());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingAReturnedGraphCascades(boolean async) {
        LabelId label = new LabelId("l");
        shipped(async).givenCommands(new CreateLabel(label, a)).whenCommand(new RemoveShipments(order))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    fc.cache().clear();
                    assertNull(Fluxzero.loadModel(label).get());
                })
                .andThen().givenCommands(new CreateShipment(c, order)).whenCommand(new RemoveOrderAndShipments(order))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    fc.cache().clear();
                    assertNull(Fluxzero.loadModel(order).get());
                    assertNull(Fluxzero.loadModel(c).get());
                });
    }

    private void refuse(boolean async, Object command, String expected) {
        shipped(async).whenCommand(command).expectExceptionalResult(message(expected)).expectNoEvents();
    }

    private static Predicate<Throwable> message(String expected) {
        return failure -> {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null && cause.getMessage().contains(expected)) { return true; }
            }
            return false;
        };
    }

    private static Fluxzero app(LocalClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    private static void commit(Fluxzero app, Object... commands) {
        for (Object command : commands) {
            app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
        }
    }

    private static class GateClient extends LocalClient {
        volatile Consumer<CommitModels> beforeCommit = ignored -> { };
        volatile boolean trackUpdates = true;

        GateClient() {
            super(null);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient delegate = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(
                    EventStoreClient.class.getClassLoader(), new Class<?>[]{EventStoreClient.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("commitModels")) {
                            beforeCommit.accept((CommitModels) arguments[0]);
                        }
                        try {
                            if (method.getName().equals("trackModelUpdates")) {
                                // An update that is already on its way is withheld as well.
                                return ((CompletableFuture<?>) method.invoke(delegate, arguments)).thenCompose(
                                        page -> trackUpdates ? CompletableFuture.completedFuture(page)
                                                : new CompletableFuture<>());
                            }
                            return method.invoke(delegate, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    static class OrderId extends Id<Order> { OrderId(String id) { super(id, "order-"); } }
    static class ShipmentId extends Id<Shipment> { ShipmentId(String id) { super(id, "shipment-"); } }
    static class LabelId extends Id<Label> { LabelId(String id) { super(id, "label-"); } }

    @Model(searchable = false) record Order(@EntityId OrderId orderId, int closed) {
        @AssertLegal(cascade = true) void check(RemoveShipments command) {
            if (closed < 0) { throw new IllegalCommandException("Order is locked"); }
        }
        @Apply List<Graph<Shipment>> apply(RemoveFromOrder command) {
            return Fluxzero.loadGraph(orderId).children(Shipment.class).stream().map(Graph::delete).toList();
        }
    }
    @Model(searchable = false) record Shipment(@EntityId ShipmentId shipmentId,
                                               @Parent(pathInParent = "shipments") OrderId orderId, int version) {
        Shipment next() { return new Shipment(shipmentId, orderId, version + 1); }
        @AssertLegal void check(RemoveShipments command) {
            if (version == 99) { throw new IllegalCommandException("Shipment was sent"); }
        }
    }
    @Model(searchable = false) record Label(@EntityId LabelId labelId,
                                            @Parent(pathInParent = "labels") ShipmentId shipmentId) {}

    record CreateOrder(OrderId orderId) { @Apply Order apply() { return new Order(orderId, 0); } }
    record CreateShipment(ShipmentId shipmentId, OrderId orderId) {
        @Apply Shipment apply() { return new Shipment(shipmentId, orderId, 1); }
    }
    record SetVersion(ShipmentId shipmentId, int version) {
        @Apply Shipment apply(Shipment current) { return new Shipment(shipmentId, current.orderId(), version); }
    }

    record RemoveShipments(OrderId orderId) {
        @Apply List<Graph<Shipment>> apply(Graph<Order> order) {
            return order.children(Shipment.class).stream().map(Graph::delete).toList();
        }
    }
    record RemoveOrFail(OrderId orderId) {
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL) List<Graph<Shipment>> apply(Graph<Order> order) {
            return order.children(Shipment.class).stream().map(Graph::delete).toList();
        }
    }
    record RemoveAnyway(OrderId orderId) {
        @Apply(conflictPolicy = ModelConflictPolicy.ACCEPT) List<Graph<Shipment>> apply(Graph<Order> order) {
            return order.children(Shipment.class).stream().map(Graph::delete).toList();
        }
    }
    record CloseOrder(OrderId orderId) {
        @Apply List<Graph<?>> apply(Graph<Order> order) {
            Graph<Order> closed = order.update(current -> new Order(orderId, current.closed() + 1));
            return closed.children(Shipment.class).stream().<Graph<?>>map(Graph::delete).toList();
        }
    }

    record ReturnStream(OrderId orderId) {
        @Apply Stream<Graph<Shipment>> apply(Graph<Order> order) {
            return order.children(Shipment.class).stream().map(Graph::delete);
        }
    }
    record ReturnOptional(OrderId orderId) {
        @Apply Optional<Shipment> apply(Graph<Order> order) { return Optional.empty(); }
    }
    record ReturnArray(OrderId orderId) { @Apply Shipment[] apply(Graph<Order> order) { return new Shipment[0]; } }
    record ReturnEntity(ShipmentId shipmentId) {
        @Apply Entity<Shipment> apply(Graph<Shipment> shipment) { return Fluxzero.asEntity(shipment.get()); }
    }
    @SuppressWarnings("rawtypes")
    record ReturnRawList(OrderId orderId) { @Apply List apply(Graph<Order> order) { return List.of(); } }
    record ReturnText(OrderId orderId) { @Apply String apply(Graph<Order> order) { return "text"; } }
    interface Box<T> {}
    record ReturnBox(OrderId orderId) {
        @Apply Box<Graph<Shipment>> apply(Graph<Order> order) { return new Box<>() {}; }
    }

    static class NoteId extends Id<Note> { NoteId(String id) { super(id, "note-"); } }
    @Model(searchable = false) record Note(@EntityId NoteId noteId, @Member @With String text) {}
    record CreateNote(NoteId noteId) { @Apply Note apply() { return new Note(noteId, "new"); } }
    record SetNoteText(NoteId noteId, String text) { @Apply String apply(Note note) { return text; } }

    record RemoveFromOrder(OrderId orderId) {}
    record CheckedRemove(OrderId orderId) {
        @InterceptApply RemoveShipments check(Graph<Order> order) {
            Fluxzero.assertLegal(new RemoveShipments(orderId));
            Fluxzero.assertLegal(new RemoveShipments(orderId));
            return new RemoveShipments(orderId);
        }
    }
    record RemoveLoaded(OrderId orderId) {
        @Apply List<Graph<Shipment>> apply(Order current) {
            return Fluxzero.loadGraph(orderId).children(Shipment.class).stream().map(Graph::delete).toList();
        }
    }
    record ReturnNullGraph(ShipmentId shipmentId) {
        @Apply Graph<Shipment> apply(Graph<Shipment> shipment) { return null; }
    }
    record ReturnNullElement(OrderId orderId) {
        @Apply List<Graph<Shipment>> apply(Graph<Order> order) { return Collections.singletonList(null); }
    }
    record ReturnOtherType(OrderId orderId) {
        @Apply List<Graph<Shipment>> apply(Graph<Order> order) {
            return order.update(current -> new Order(orderId, 1)).children(Shipment.class);
        }
    }
    record ReturnApplied(ShipmentId shipmentId) {
        @Apply Graph<Shipment> apply(Graph<Shipment> shipment) {
            return shipment.apply(new SetVersion(shipmentId, 3));
        }
    }
    record ReturnOtherId(ShipmentId shipmentId) {
        @Apply Graph<Shipment> apply(Graph<Shipment> shipment) {
            return shipment.update(current -> new Shipment(c, current.orderId(), 1));
        }
    }
    record ReturnTwice(OrderId orderId) {
        @Apply List<Object> apply(Graph<Order> order) {
            Graph<Shipment> first = order.children(Shipment.class).getFirst();
            return List.of(first.get().next(), first.delete());
        }
    }
    record LegacyUpdate(String id) {
        @Apply List<String> apply(List<String> current) { return current; }
        @Apply Optional<String> apply(Optional<String> current) { return current; }
        @Apply Integer apply(Integer current) { return current; }
    }

    record UpdateShipmentsOfClosed(OrderId orderId) {
        @Apply List<Graph<Shipment>> apply(Graph<Order> order) {
            return order.update(current -> new Order(current.orderId(), 1)).children().stream().map(ChangeBoth::ship).toList();
        }
    }
    record ChangeBoth(OrderId orderId, ShipmentId shipmentId, boolean toParent, boolean typed) {
        @InterceptApply Graph<?> change(Graph<Order> order, Graph<Shipment> shipment) {
            if (toParent) {
                Graph<Shipment> changed = ship(shipment);
                return close(typed ? changed.parent(Order.class).orElseThrow() : changed.parents().getFirst());
            }
            Graph<Order> changed = close(order);
            return ship((typed ? changed.children(Shipment.class) : changed.children()).stream()
                                .filter(child -> child.id().toString().equals(shipmentId.toString())).findFirst().orElseThrow());
        }
        @SuppressWarnings("unchecked") private static Graph<Order> close(Graph<?> order) {
            return ((Graph<Order>) order).update(current -> new Order(current.orderId(), 5));
        }
        @SuppressWarnings("unchecked") private static Graph<Shipment> ship(Graph<?> shipment) {
            return ((Graph<Shipment>) shipment).update(current -> new Shipment(current.shipmentId(), current.orderId(), 5));
        }
    }

    record CreateLabel(LabelId labelId, ShipmentId shipmentId) {
        @Apply Label apply() { return new Label(labelId, shipmentId); }
    }
    record RemoveOrderAndShipments(OrderId orderId) {
        @Apply List<Graph<?>> apply(Graph<Order> order) {
            return Stream.concat(Stream.of(order.delete()), order.children(Shipment.class).stream().map(Graph::delete))
                    .<Graph<?>>map(graph -> graph).toList();
        }
    }
}
