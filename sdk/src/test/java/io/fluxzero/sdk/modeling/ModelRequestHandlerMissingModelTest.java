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

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A request handler with a required Model parameter reports a missing Model as the functional Not found error. */
class ModelRequestHandlerMissingModelTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commandHandlerClassReportsNotFound(boolean sync) {
        fixture(sync, new Receipts()).whenCommand(new SendReceipt("missing"))
                .expectExceptionalResult(ModelErrors.NOT_FOUND_EXCEPTION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queryHandlerClassReportsNotFound(boolean sync) {
        fixture(sync, new Receipts()).whenQuery(new GetReceipt("missing"))
                .expectExceptionalResult(ModelErrors.NOT_FOUND_EXCEPTION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commandHandledInThePayloadReportsNotFound(boolean sync) {
        fixture(sync).whenCommand(new SelfHandled("missing"))
                .expectExceptionalResult(ModelErrors.NOT_FOUND_EXCEPTION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queryHandledInThePayloadReportsNotFound(boolean sync) {
        fixture(sync).whenQuery(new SelfQuery("missing"))
                .expectExceptionalResult(ModelErrors.NOT_FOUND_EXCEPTION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void existingModelIsPassed(boolean sync) {
        fixture(sync, new Receipts()).givenCommands(new CreateOrder("o"))
                .whenCommand(new SendReceipt("o")).expectResult("receipt:o")
                .andThen().whenQuery(new GetReceipt("o")).expectResult("receipt:o");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullableParameterReceivesNull(boolean sync) {
        fixture(sync, new Receipts()).whenCommand(new SendOptionalReceipt("missing")).expectResult("receipt:null");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eventHandlerWithMissingRequiredModelIsNotInvoked(boolean sync) {
        Receipts handler = new Receipts();
        fixture(sync, handler).whenEvent(new ReceiptRequested("missing"))
                .expectThat(fz -> assertEquals(List.of(), handler.events));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestWithoutTheIdIsInvalid(boolean sync) {
        fixture(sync, new Receipts()).whenCommand(new SendReceipt(null))
                .expectExceptionalResult(ModelErrors.missingId(Order.class))
                .andThen().whenQuery(new GetReceipt(null))
                .expectExceptionalResult(ValidationException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commandAppliedToAModelWithoutTheIdIsInvalid(boolean sync) {
        fixture(sync).givenCommands(new CreateOrder("o1")).whenCommand(new MarkPaid(null))
                .expectExceptionalResult(ValidationException.class)
                .expectExceptionalResult(e -> "The ID of the order is required.".equals(e.getMessage()))
                .andThen().whenCommand(new MarkPaid("o1")).expectSuccessfulResult();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullableParameterWithoutTheIdReceivesNull(boolean sync) {
        fixture(sync, new Receipts()).whenCommand(new SendOptionalReceipt(null)).expectResult("receipt:null");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scheduleHandlerWithMissingRequiredModelIsSkipped(boolean sync) {
        Receipts handler = new Receipts();
        fixture(sync, handler).whenScheduleExpires(new RemindReceipt("missing"))
                .expectNoErrors().expectThat(fz -> assertEquals(List.of(), handler.events));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scheduleHandlerReceivesAnExistingOrNullableModel(boolean sync) {
        Receipts handler = new Receipts();
        fixture(sync, handler).givenCommands(new CreateOrder("o"))
                .whenScheduleExpires(new RemindReceipt("o"))
                .expectThat(fz -> assertEquals(List.of("remind:o"), handler.events))
                .andThen().whenScheduleExpires(new RemindOptionalReceipt("missing"))
                .expectNoErrors()
                .expectThat(fz -> assertEquals(List.of("remind:o", "remind:null"), handler.events));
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
    record MarkPaid(String orderId) { @Apply Order apply(Order order) { return order; } }
    record SendOptionalReceipt(String orderId) {}
    record GetReceipt(String orderId) implements Request<String> {}
    record ReceiptRequested(String orderId) {}
    record RemindReceipt(String orderId) {}
    record RemindOptionalReceipt(String orderId) {}
    record SelfHandled(String orderId) {
        @HandleCommand String handle(Order order) { return "receipt:" + order.orderId(); }
    }
    record SelfQuery(String orderId) implements Request<String> {
        @HandleQuery String handle(Order order) { return "receipt:" + order.orderId(); }
    }
}
