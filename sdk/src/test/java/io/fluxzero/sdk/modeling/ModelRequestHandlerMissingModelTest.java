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

import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A request handler with a required Model parameter reports a missing Model as the functional Not found error. */
class ModelRequestHandlerMissingModelTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void existingModelIsPassed(boolean sync) {
        fixture(sync, new Receipts()).givenCommands(new CreateOrder("o"))
                .whenCommand(new SendReceipt("o")).expectResult("receipt:o")
                .andThen().whenQuery(new GetReceipt("o")).expectResult("receipt:o");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestWithoutTheIdIsInvalid(boolean sync) {
        fixture(sync, new Receipts()).whenCommand(new SendReceipt(null))
                .expectExceptionalResult(ModelErrors.missingId(Order.class))
                .andThen().whenQuery(new GetReceipt(null))
                .expectExceptionalResult(ValidationException.class);
    }

    private static TestFixture fixture(boolean sync, Object... handlers) {
        return sync ? TestFixture.create(handlers) : TestFixture.createAsync(handlers);
    }

    static class Receipts {
        final List<String> events = new CopyOnWriteArrayList<>();
        @HandleCommand String handle(SendReceipt command, Order order) { return "receipt:" + order.orderId(); }
        @HandleCommand String handle(SendOptionalReceipt command, @Nullable Order order) { return "receipt:" + order; }
        @HandleQuery String handle(GetReceipt query, Order order) { return "receipt:" + order.orderId(); }
        @HandleEvent void handle(ReceiptRequested event, Order order) { events.add(order.orderId()); }
        @HandleSchedule void handle(RemindReceipt schedule, Order order) { events.add("remind:" + order.orderId()); }
        @HandleSchedule void handle(RemindOptionalReceipt schedule, @Nullable Order order) {
            events.add("remind:" + order);
        }
    }

    @Model record Order(@EntityId String orderId) {}
    record CreateOrder(String orderId) { @Apply Order apply() { return new Order(orderId); } }
    record SendReceipt(String orderId) {}
    record SendOptionalReceipt(String orderId) {}
    record GetReceipt(String orderId) implements Request<String> {}
    record ReceiptRequested(String orderId) {}
    record RemindReceipt(String orderId) {}
    record RemindOptionalReceipt(String orderId) {}
}
