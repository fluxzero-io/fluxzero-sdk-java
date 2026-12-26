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
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @Apply} that a Model declares can change Models of another type. The stored event names the declaring Model,
 * so that rebuilding the changed Models runs the same method again.
 */
@Timeout(60)
class ModelApplyOnOtherModelTest {

    private final List<TestFixture> fixtures = new ArrayList<>();

    @AfterEach
    void close() {
        fixtures.forEach(fixture -> fixture.getFluxzero().close());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelsChangedByTheirParentRemainReadable(boolean async) {
        Bump bump = new Bump("o");
        orders(async).givenCommands(bump, new Rename("s1", "x")).whenCommand(bump).expectNoErrors().expectOnlyEvents(bump)
                .expectThat(fc -> {
                    assertStored(new Shipment("s1", "o", 3, "x"));
                    assertStored(new Shipment("s2", "o", 3, null));
                    assertStored(new Order("o", 0));
                    assertEquals(4, fc.eventStore().getEvents("s1").count());
                });
    }

    @Test
    void aSingleReturnedModelRemainsReadable() {
        orders(false).givenCommands(new AddShipment("o", "s3")).whenCommand(new Bump("o"))
                .expectThat(fc -> assertStored(new Shipment("s3", "o", 2, null)));
    }

    @Test
    void theDeclaringModelMayChangeInTheSameUpdate() {
        orders(false).givenCommands(new BumpBoth("o")).whenCommand(new BumpBoth("o")).expectThat(fc -> {
            assertStored(new Order("o", 2));
            assertStored(new Shipment("s1", "o", 3, null));
        });
    }

    @Test
    void theChangedModelMayApplyTheUpdateItself() {
        orders(false).whenCommand(new BumpAndLabel("o", "s1")).expectThat(fc -> {
            assertStored(new Order("o", 1));
            assertStored(new Shipment("s1", "o", 1, "labelled"));
        });
    }

    @Test
    void otherModelsOfTheDeclaringTypeAreRebuiltFromTheEvent() {
        orders(false).givenCommands(new NewNode("n", null, 1), new NewNode("m", "n", 10), new BumpNodes("n"))
                .whenCommand(new BumpNodes("n")).expectThat(fc -> {
                    assertStored(new Node("n", null, 3));
                    assertStored(new Node("m", "n", 12));
                });
    }

    @Test
    void aStaticApplyOfAnotherModelRemainsReadable() {
        orders(false).whenCommand(new CreateShipment("s4", "o"))
                .expectThat(fc -> assertStored(new Shipment("s4", "o", 7, "static")));
    }

    @Test
    void theUpdateMayApplyTheSameModelFirst() {
        orders(false).whenCommand(new LabelAndBump("o", "s1"))
                .expectThat(fc -> assertStored(new Shipment("s1", "o", 2, "payload")));
    }

    /** The update names no Order, or another one than the Order on which it is called. */
    @ParameterizedTest
    @ValueSource(classes = {Take.class, TakeById.class, TakeDirectly.class, TakeNested.class})
    void theModelOnWhichTheUpdateIsCalledAppliesItAgain(Class<?> type) {
        orders(false).givenCommands(new NewOrder("p")).whenExecuting(fc -> {
            if (type == TakeNested.class) { Fluxzero.assertAndApply(new TakeNested("o", "p", "s1")); }
            else {
                Fluxzero.loadGraph("p", Order.class).assertAndApply(
                        type == Take.class ? new Take("o", "s1") : type == TakeById.class ? new TakeById("s1")
                                : new TakeDirectly("o", "s1"));
            }
        }).expectNoErrors().expectThat(fc -> {
            assertStored(new Order("o", 0));
            assertStored(new Order("p", 1));
            assertStored(new Shipment("s1", "p", 2, null));
        });
    }

    /** The changed Shipment applies this update too, but not if the update is called on the Order. */
    @ParameterizedTest
    @ValueSource(classes = {Inspect.class, InspectByOrder.class, InspectAll.class})
    void anApplyThatTheSelectedModelSkipsIsAlsoSkippedWhenRebuilding(Class<?> type) {
        orders(false).whenExecuting(fc -> Fluxzero.loadGraph("o", Order.class).assertAndApply(
                type == Inspect.class ? new Inspect("o", "s1") : type == InspectByOrder.class
                        ? new InspectByOrder("o", "s1") : new InspectAll("o"))).expectNoErrors().expectThat(fc -> {
            assertStored(new Order("o", type == Inspect.class ? 1 : 0));
            assertStored(new Shipment("s1", "o", 2, null));
            assertStored(new Shipment("s2", "o", type == InspectAll.class ? 2 : 1, null));
        });
    }

    @Test
    void aMemberApplyThatTheSelectedModelSkipsIsAlsoSkippedWhenRebuilding() {
        orders(false).registerHandlers(Ledger.class).givenCommands(new OpenLedger("l")).whenExecuting(fc -> {
            Fluxzero.loadGraph("o", Order.class).assertAndApply(new Audit("o", "l", "line"));
            fc.cache().clear();
            assertEquals(new Ledger("l", 1, new Line("line", 0)), Fluxzero.loadModel("l", Ledger.class).get());
            Fluxzero.assertAndApply(new Audit("o", "l", "line"));
            fc.cache().clear();
            assertEquals(new Ledger("l", 2, new Line("line", 1)), Fluxzero.loadModel("l", Ledger.class).get());
        }).expectNoErrors();
    }

    @Test
    void theSelectedModelMayApplyTheUpdateOnItsOwn() {
        orders(false).whenExecuting(fc -> {
            Fluxzero.loadGraph("s1", Shipment.class).assertAndApply(new BumpAndLabel("o", "s1"));
            Fluxzero.loadGraph("o", Order.class).assertAndApply(new BumpAndLabel("o", "s2"));
        }).expectNoErrors().expectThat(fc -> {
            assertStored(new Order("o", 1));
            assertStored(new Shipment("s1", "o", 1, "labelled"));
            assertStored(new Shipment("s2", "o", 1, null));
            fc.eventStore().getEvents("s1").forEach(event -> assertNull(
                    event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS)));
        });
    }

    @Test
    void anotherModelOfTheTypeOnWhichTheUpdateIsCalledIsRebuiltFromIt() {
        orders(false).givenCommands(new NewNode("n", null, 1), new NewNode("m", "n", 10), new NewNode("l", "m", 20))
                .whenExecuting(fc -> Fluxzero.loadGraph("n", Node.class).assertAndApply(new BumpSelected()))
                .expectNoErrors().expectThat(fc -> {
                    assertStored(new Node("n", null, 2));
                    assertStored(new Node("m", "n", 11));
                    assertStored(new Node("l", "m", 20));
                });
    }

    /** The update has no id, and only the Model on which it is called changes. */
    @ParameterizedTest
    @ValueSource(classes = {Restart.class, RestartAll.class, RestartDirectly.class})
    void aModelThatReceivesItselfRemainsReadable(Class<?> type) throws Exception {
        Object update = type.getDeclaredConstructor().newInstance();
        orders(false).givenCommands(new NewNode("n", null, 5), new NewNode("m", "n", 6))
                .whenExecuting(fc -> Fluxzero.loadGraph("m", Node.class).assertAndApply(update)).expectNoErrors()
                .expectThat(fc -> {
                    assertStored(new Node("m", "n", 0));
                    assertStored(new Node("n", null, 5));
                });
    }

    /** The changed Model does not depend on the Model on which the update was called, so its event does not name it. */
    @Test
    void anUpdateThatIdentifiesItsModelsRetainsNoTarget() {
        orders(false).whenExecuting(fc -> {
            Fluxzero.loadGraph("o", Order.class).assertAndApply(new CreateElsewhere("s4"));
            Fluxzero.loadGraph("o", Order.class).assertAndApply(new TakeDirectly("o", "s1"));
            Fluxzero.loadGraph("s2", Shipment.class).assertAndApply(new RenameSelected("x"));
        }).expectNoErrors().expectThat(fc -> {
            assertStored(new Shipment("s4", "x", 1, null));
            assertStored(new Shipment("s1", "o", 2, null));
            assertStored(new Shipment("s2", "o", 1, "x"));
            for (String id : List.of("s1", "s2", "s4")) {
                fc.eventStore().getEvents(id).forEach(event -> assertNull(
                        event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS), id));
            }
        });
    }

    /** The declaring Model gets the Model that the alias selected when the update was applied. */
    @Test
    void anAliasThatMovedDoesNotChangeWhatTheDeclaringModelReceived() {
        orders(false).givenCommands(new PutCarrier("c1", "fast", 5), new Assign("o", "s1", "fast"),
                                    new PutCarrier("c1", "slow", 5))
                .whenCommand(new PutCarrier("c2", "fast", 9))
                .expectThat(fc -> assertStored(new Shipment("s1", "o", 5, "c1")));
    }

    /** The update's own apply can still be found then, so the change of the unknown Model would silently be lost. */
    @Test
    void anUnknownDeclaringModelIsReported() throws Exception {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new NewOrder("o"), new NewShipment("s1", "o"));
        commit(client, new LabelAndBump("o", "s1"));
        Throwable failure = assertThrows(Throwable.class, () -> loadWithoutOrder(client, "s1"));
        while (failure.getCause() != null) { failure = failure.getCause(); }
        assertTrue(failure.getMessage().contains("Order"), failure.getMessage());
    }

    /** The event names the Order on which the update was called, but only the Order itself needs that. */
    @Test
    void anUnknownSelectedModelOnlyMattersToModelsThatNeedIt() throws Exception {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new NewOrder("o"));
        try (Fluxzero app = app(client)) {
            app.execute(fc -> Fluxzero.loadGraph("o", Order.class).assertAndApply(new CreateCounted("s1")));
        }
        assertEquals(new Shipment("s1", "x", 1, null), loadWithoutOrder(client, "s1"));
        try (Fluxzero app = app(client)) {
            assertEquals(new Order("o", 1), app.<Order>apply(fc -> Fluxzero.loadModel("o", Order.class).get()));
        }
    }

    /** Test classes share one Model index, so an application without Order has to be imitated. */
    private static Shipment loadWithoutOrder(LocalClient client, String shipmentId) throws Exception {
        try (Fluxzero app = app(client)) {
            DefaultModelRepository repository = (DefaultModelRepository) app.modelRepository();
            repository.configureModelTypes(() -> List.of(Shipment.class));
            var types = DefaultModelRepository.class.getDeclaredField("modelTypesByName");
            types.setAccessible(true);
            ((Map<?, ?>) types.get(repository)).values().remove(Order.class);
            return app.apply(fc -> Fluxzero.loadModel(shipmentId, Shipment.class).get());
        }
    }

    @Test
    void deletionByAnotherModelRemainsReadable() {
        orders(false).whenCommand(new RemoveShipment("o", "s1")).expectThat(fc -> {
            fc.cache().clear();
            assertNull(Fluxzero.loadModel("s1", Shipment.class).get());
            assertStored(new Shipment("s2", "o", 1, null));
        });
    }

    /** The declaring Model reads the Models that it changes; rebuilding must show it their earlier state. */
    @Test
    void rebuildingReadsTheStateBeforeTheUpdate() {
        orders(false).givenCommands(new BumpAndCount("o")).whenCommand(new BumpAndCount("o")).expectThat(fc -> {
            assertStored(new Order("o", 6));
            assertStored(new Shipment("s2", "o", 3, null));
        });
    }

    @Test
    void protectedDataIsNotCopiedIntoTheEvent() {
        orders(false).whenCommand(new SecretLabel("o", "secret")).expectThat(fc -> {
            assertStored(new Shipment("s1", "o", 1, "secret"));
            fc.eventStore().getEvents("s1").forEach(event -> assertFalse(
                    new String(event.getSerializedObject().getData().getValue(), StandardCharsets.UTF_8)
                            .contains("secret")));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eventHandlersSeeTheCompleteUpdate(boolean async) {
        orders(async, new Object() {
            @HandleEvent
            void handle(BumpBoth event) {
                Fluxzero.get().cache().clear();
                Fluxzero.publishEvent(List.of(Fluxzero.loadModel("o", Order.class).get().total(),
                                              Fluxzero.loadModel("s1", Shipment.class).get().version()).toString());
            }
        }).whenCommand(new BumpBoth("o")).expectNoErrors().expectEvents("[1, 2]");
    }

    @Test
    void acceptedConflictsAreRebuiltFromTheEvent() {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new NewOrder("o"), new NewParcel("x", "o"));
        Order.interference = () -> {
            Order.interference = null;
            commit(client, new BumpParcels("o"));
        };
        try {
            commit(client, new BumpParcels("o"));
        } finally {
            Order.interference = null;
        }
        assertEquals(3, read(client, "x", Parcel.class).version());
    }

    private TestFixture orders(boolean async, Object... handlers) {
        TestFixture result = async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
        fixtures.add(result);
        return result.registerHandlers(Order.class, Shipment.class, Node.class)
                .givenCommands(new NewOrder("o"), new NewShipment("s1", "o"), new NewShipment("s2", "o"));
    }

    private static void assertStored(Object expected) {
        Fluxzero.get().cache().clear();
        String id = switch (expected) {
            case Order order -> order.orderId();
            case Shipment shipment -> shipment.shipmentId();
            default -> ((Node) expected).nodeId();
        };
        assertEquals(expected, Fluxzero.loadModel(id, expected.getClass()).get());
    }

    /** Every call uses a new application on the same storage, so it starts without cached Models. */
    private static Fluxzero app(LocalClient client) {
        Fluxzero result = DefaultFluxzero.builder().makeApplicationInstance(false).disableKeepalive()
                .disableShutdownHook().build(client);
        result.registerHandlers(Order.class, Shipment.class, Parcel.class, Node.class);
        return result;
    }

    private static void commit(LocalClient client, Object... updates) {
        try (Fluxzero app = app(client)) {
            for (Object update : updates) {
                app.execute(fc -> Fluxzero.assertAndApply(update));
            }
        }
    }

    private static <T> T read(LocalClient client, String id, Class<T> type) {
        try (Fluxzero app = app(client)) {
            return app.apply(fc -> Fluxzero.loadModel(id, type).get());
        }
    }

    @Model(searchable = false)
    record Order(@EntityId String orderId, int total) {
        @Apply
        Order count(CreateCounted update) {
            return new Order(orderId, total + 1);
        }

        static volatile Runnable interference;

        @Apply
        List<Shipment> bump(Bump update, Graph<Order> self) {
            return shipments(self);
        }

        @Apply
        List<Object> bump(BumpBoth update, Graph<Order> self) {
            List<Object> result = new ArrayList<>(shipments(self));
            result.add(new Order(orderId, total + 1));
            return result;
        }

        @Apply
        Shipment add(AddShipment update) {
            return new Shipment(update.shipmentId(), orderId, 1, null);
        }

        @Apply
        static Shipment create(CreateShipment update) {
            return new Shipment(update.shipmentId(), update.owner(), 7, "static");
        }

        @Apply
        Shipment bump(LabelAndBump update, Shipment shipment) {
            return new Shipment(shipment.shipmentId(), orderId, shipment.version() + 1, shipment.label());
        }

        @Apply
        Shipment assign(Assign update, Shipment shipment, @Association("code") Carrier carrier) {
            return new Shipment(shipment.shipmentId(), orderId, carrier.days(), carrier.carrierId());
        }

        @Apply
        List<Object> take(Take update) {
            return take(Fluxzero.loadModel(update.shipmentId(), Shipment.class).get());
        }

        @Apply
        Shipment inspected(InspectByOrder update, Shipment shipment) {
            return new Shipment(shipment.shipmentId(), orderId, shipment.version(), "inspected");
        }

        @Apply
        List<Object> inspect(InspectByOrder update) {
            return take(Fluxzero.loadModel(update.shipmentId(), Shipment.class).get()).subList(1, 2);
        }

        @Apply
        List<Object> take(TakeById update) {
            return take(Fluxzero.loadModel(update.shipmentId(), Shipment.class).get());
        }

        List<Object> take(Shipment shipment) {
            return List.of(new Order(orderId, total + 1),
                           new Shipment(shipment.shipmentId(), orderId, shipment.version() + 1, shipment.label()));
        }

        @Apply
        Shipment remove(RemoveShipment update, Shipment shipment) {
            return null;
        }

        @Apply
        List<Object> count(BumpAndCount update, Graph<Order> self) {
            List<Object> result = new ArrayList<>(shipments(self));
            result.add(new Order(orderId, total + self.children(Shipment.class).stream()
                    .mapToInt(shipment -> shipment.get().version()).sum()));
            return result;
        }

        @Apply
        List<Shipment> label(SecretLabel update, Graph<Order> self) {
            return self.children(Shipment.class).stream().map(Graph::get).map(shipment -> new Shipment(
                    shipment.shipmentId(), orderId, shipment.version(), update.label())).toList();
        }

        @Apply
        Order label(BumpAndLabel update) {
            return new Order(orderId, total + 1);
        }

        @Apply
        List<Parcel> bump(BumpParcels update, Graph<Order> self) {
            List<Parcel> result = self.children(Parcel.class).stream().map(Graph::get)
                    .map(parcel -> new Parcel(parcel.parcelId(), parcel.orderId(), parcel.version() + 1)).toList();
            Runnable action = interference;
            if (action != null) { action.run(); }
            return result;
        }

        private static List<Shipment> shipments(Graph<Order> self) {
            return self.children(Shipment.class).stream().map(Graph::get).map(shipment -> new Shipment(
                    shipment.shipmentId(), shipment.orderId(), shipment.version() + 1, shipment.label())).toList();
        }
    }

    @Model(searchable = false)
    record Shipment(@EntityId String shipmentId, @Parent(Order.class) String orderId, int version, String label) {
        @Apply
        Shipment label(BumpAndLabel update) {
            return new Shipment(shipmentId, orderId, version, "labelled");
        }

        @Apply
        Shipment inspected(Inspect update) {
            return new Shipment(shipmentId, orderId, version, "inspected");
        }

        @Apply
        Shipment inspected(InspectAll update) {
            return new Shipment(shipmentId, orderId, version, "inspected");
        }
    }

    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.ACCEPT)
    record Parcel(@EntityId String parcelId, @Parent(Order.class) String orderId, int version) {
    }

    @Model(searchable = false)
    record Carrier(@EntityId String carrierId, @Alias String code, int days) {
    }

    @Model(searchable = false)
    record Ledger(@EntityId String ledgerId, int audits, @Member Line line) {
    }

    record Line(@EntityId String lineId, int seen) {
        @Apply
        Line audited(Audit update) {
            return new Line(lineId, seen + 1);
        }
    }

    record OpenLedger(String ledgerId) {
        @Apply
        Ledger apply() {
            return new Ledger(ledgerId, 0, new Line("line", 0));
        }
    }

    record Audit(String orderId, String ledgerId, String lineId) {
        @Apply
        List<Object> apply(Order order, Ledger ledger) {
            return List.of(new Order(orderId, order.total() + 1),
                           new Ledger(ledgerId, ledger.audits() + 1, ledger.line()));
        }
    }

    record PutCarrier(String carrierId, String code, int days) {
        @Apply
        Carrier apply(@Nullable Carrier before) {
            return new Carrier(carrierId, code, days);
        }
    }

    record Assign(String orderId, String shipmentId, String code) {
    }

    record Take(String orderId, String shipmentId) {
    }

    record TakeById(String shipmentId) {
    }

    record TakeDirectly(String orderId, String shipmentId) {
        @Apply
        List<Object> apply(Graph<Order> order, Shipment shipment) {
            return order.get().take(shipment);
        }
    }

    record Inspect(String orderId, String shipmentId) {
        @Apply
        List<Object> apply(Order order, Shipment shipment) {
            return order.take(shipment);
        }
    }

    record InspectByOrder(String orderId, String shipmentId) {
    }

    record InspectAll(String orderId) {
        @Apply
        List<Object> apply(Graph<Order> order) {
            return List.copyOf(Order.shipments(order));
        }
    }

    record TakeNested(String orderId, String takerId, String shipmentId) {
        @Apply
        Order apply(Order order) {
            Fluxzero.loadGraph(takerId, Order.class).assertAndApply(new Take(orderId, shipmentId));
            return order;
        }
    }

    record CreateElsewhere(String shipmentId) {
        @Apply
        List<Object> apply() {
            return List.of(new Shipment(shipmentId, "x", 1, null));
        }
    }

    record CreateCounted(String shipmentId) {
        @Apply
        List<Object> apply() {
            return List.of(new Shipment(shipmentId, "x", 1, null));
        }
    }

    record RenameSelected(String label) {
        @Apply
        Shipment apply(Shipment shipment) {
            return new Shipment(shipment.shipmentId(), shipment.orderId(), shipment.version(), label);
        }
    }

    record NewOrder(String orderId) {
        @Apply
        Order apply() {
            return new Order(orderId, 0);
        }
    }

    record NewShipment(String shipmentId, String orderId) {
        @Apply
        Shipment apply() {
            return new Shipment(shipmentId, orderId, 1, null);
        }
    }

    record NewParcel(String parcelId, String orderId) {
        @Apply
        Parcel apply() {
            return new Parcel(parcelId, orderId, 1);
        }
    }

    record Rename(String shipmentId, String label) {
        @Apply
        Shipment apply(Shipment shipment) {
            return new Shipment(shipmentId, shipment.orderId(), shipment.version(), label);
        }
    }

    record Bump(String orderId) {
    }

    record BumpBoth(String orderId) {
    }

    record BumpParcels(String orderId) {
    }

    record AddShipment(String orderId, String newId) {
        String shipmentId() {
            return newId;
        }
    }

    record CreateShipment(String shipmentId, String owner) {
    }

    record LabelAndBump(String orderId, String shipmentId) {
        @Apply
        Shipment apply(Shipment shipment) {
            return new Shipment(shipmentId, shipment.orderId(), shipment.version(), "payload");
        }
    }

    record RemoveShipment(String orderId, String shipmentId) {
    }

    record BumpAndCount(String orderId) {
    }

    record SecretLabel(String orderId, @ProtectData String label) {
    }

    record BumpAndLabel(String orderId, String shipmentId) {
    }

    @Model(searchable = false)
    record Node(@EntityId String nodeId, @Parent(Node.class) String parentId, int version) {
        @Apply
        List<Node> bump(BumpNodes update, Graph<Node> self) {
            List<Node> result = new ArrayList<>(self.children(Node.class).stream().map(Graph::get).map(Node::next).toList());
            result.add(next());
            return result;
        }

        @Apply
        List<Node> bump(BumpSelected update, Graph<Node> self) {
            return bump((BumpNodes) null, self);
        }

        @Apply
        Node restart(Restart update, Graph<Node> self) {
            return new Node(self.get().nodeId(), parentId, 0);
        }

        @Apply
        List<Node> restart(RestartAll update, Graph<Node> self) {
            return List.of(new Node(self.get().nodeId(), parentId, 0));
        }

        private Node next() {
            return new Node(nodeId, parentId, version + 1);
        }
    }

    record NewNode(String nodeId, String parentId, int version) {
        @Apply
        Node apply() {
            return new Node(nodeId, parentId, version);
        }
    }

    record BumpNodes(String nodeId) {
    }

    record BumpSelected() {
    }

    record Restart() {
    }

    record RestartAll() {
    }

    record RestartDirectly() {
        @Apply
        List<Object> apply(Node node) {
            return List.of(new Node(node.nodeId(), node.parentId(), 0));
        }
    }
}
