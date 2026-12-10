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
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Event handlers with a Model parameter receive ordinary events in synchronous and asynchronous fixtures alike. */
class ModelEventHandlerFixtureParityTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ordinaryEventReachesHandlerWithTheCurrentModel(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenEvent(new PaymentReceived("o"))
                .expectThat(fz -> assertEquals(List.of("paid:Order[orderId=o, shipped=false]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eventPublishedByTheTestReachesHandler(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenExecuting(fz -> Fluxzero.publishEvent(new PaymentReceived("o")))
                .expectThat(fz -> assertEquals(List.of("paid:Order[orderId=o, shipped=false]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requiredModelThatDoesNotExistSkipsTheHandler(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).whenEvent(new PaymentReceived("missing"))
                .expectNoErrors().expectThat(fz -> assertEquals(List.of(), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void presenceIsDecidedPerEvent(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .givenEvents(new PaymentReceived("missing"), new PaymentReceived("o"))
                .whenEvent(new PaymentReceived("other"))
                .expectNoErrors()
                .expectThat(fz -> assertEquals(List.of("paid:Order[orderId=o, shipped=false]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletedModelSkipsTheHandler(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"), new DeleteOrder("o"))
                .whenEvent(new PaymentReceived("o"))
                .expectNoErrors().expectThat(fz -> assertEquals(List.of(), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullableModelThatDoesNotExistIsPassedAsNull(boolean sync) {
        NullableHandler handler = new NullableHandler();
        fixture(sync, handler).whenEvent(new PaymentReceived("missing"))
                .expectThat(fz -> assertEquals(List.of("paid:null"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void appliedCommandReachesHandlerWithTheModelAfterTheCommand(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenCommand(new ShipOrder("o"))
                .expectThat(fz -> assertEquals(List.of("shipped:Order[orderId=o, shipped=true]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void appliedCommandPayloadGivenAsEvent(boolean sync) {
        Handler handler = new Handler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenEvent(new ShipOrder("o"))
                .expectThat(fz -> assertEquals(List.of("shipped:Order[orderId=o, shipped=false]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void localHandlerReceivesTheCurrentModel(boolean sync) {
        LocalEventHandler handler = new LocalEventHandler();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenEvent(new PaymentReceived("o"))
                .expectThat(fz -> assertEquals(List.of("paid:Order[orderId=o, shipped=false]"), handler.calls));
    }

    private static TestFixture fixture(boolean sync, Object... handler) {
        return sync ? TestFixture.create(handler) : TestFixture.createAsync(handler);
    }

    static class Handler {
        final List<String> calls = new CopyOnWriteArrayList<>();
        @HandleEvent void handle(PaymentReceived event, Order order) { calls.add("paid:" + order); }
        @HandleEvent void handle(ShipOrder event, Order order) { calls.add("shipped:" + order); }
    }

    @LocalHandler
    static class LocalEventHandler {
        final List<String> calls = new CopyOnWriteArrayList<>();
        @HandleEvent void handle(PaymentReceived event, Order order) { calls.add("paid:" + order); }
    }

    static class NullableHandler {
        final List<String> calls = new CopyOnWriteArrayList<>();
        @HandleEvent void handle(PaymentReceived event, @Nullable Order order) { calls.add("paid:" + order); }
    }

    @Model record Order(@EntityId String orderId, boolean shipped) {}
    record CreateOrder(String orderId) { @Apply Order apply() { return new Order(orderId, false); } }
    record ShipOrder(String orderId) { @Apply Order apply(Order order) { return new Order(orderId, true); } }
    record DeleteOrder(String orderId) { @Apply Order apply(Order order) { return null; } }
    record PaymentReceived(String orderId) {}
}
