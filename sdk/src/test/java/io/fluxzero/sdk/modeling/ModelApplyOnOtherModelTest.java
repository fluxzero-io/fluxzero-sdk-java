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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An {@code @Apply} that a Model declares can change Models of another type. The changed Models must remain readable with
 * the value that they got, also without the declaring Model.
 */
@Timeout(60)
class ModelApplyOnOtherModelTest {

    private final List<TestFixture> fixtures = new ArrayList<>();

    @AfterEach
    void close() {
        fixtures.forEach(fixture -> fixture.getFluxzero().close());
    }

    @Test
    void anUnknownSelectedModelDoesNotPreventARebuild() throws Exception {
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

    record Audit(String orderId, String ledgerId, String lineId) {
        @Apply
        List<Object> apply(Order order, Ledger ledger) {
            return List.of(new Order(orderId, order.total() + 1),
                           new Ledger(ledgerId, ledger.audits() + 1, ledger.line()));
        }
    }

    record Assign(String orderId, String shipmentId, String code) {
    }

    record Take(String orderId, String shipmentId) {
    }

    record TakeById(String shipmentId) {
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

    record CreateCounted(String shipmentId) {
        @Apply
        List<Object> apply() {
            return List.of(new Shipment(shipmentId, "x", 1, null));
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

    record BumpNodes(String nodeId) {
    }

    record BumpSelected() {
    }

    record Restart() {
    }

    record RestartAll() {
    }

}
