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

package io.fluxzero.sdk.test;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.exception.FluxzeroErrorReport;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleError;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failed expectation names the exception that a handler threw, in its message and in its trace, so that the cause
 * of a failing test can be read without the stack trace.
 */
class FixtureFailureDiagnosticsTest {

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    private static String messageOf(org.junit.jupiter.api.function.Executable test) {
        return assertThrows(GivenWhenThenAssertionError.class, test).getMessage();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingEventNamesTheExceptionOfTheHandler(boolean async) {
        String message = messageOf(() -> fixture(async, new OrderHandler())
                .whenCommand(new CreateOrder("stock is empty")).expectEvents(OrderCreated.class));
        assertTrue(message.startsWith("Published messages did not match. Probable cause is an exception that "
                                      + "occurred during handling: IllegalStateException: stock is empty\n"), message);
        assertTrue(message.contains("handler OrderHandler"), message);
        assertTrue(message.contains("[failed with IllegalStateException: stock is empty]"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unexpectedExceptionalResultNamesTheException(boolean async) {
        String message = messageOf(() -> fixture(async, new OrderHandler())
                .whenCommand(new CreateOrder("stock is empty")).expectResult("created"));
        assertTrue(message.startsWith("An unexpected exception occurred during handling: "
                                      + "IllegalStateException: stock is empty\n"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expectNoErrorsNamesTheException(boolean async) {
        String message = messageOf(() -> fixture(async, new FailingEventHandler())
                .whenEvent(new OrderCreated()).expectNoErrors());
        assertTrue(message.startsWith("An unexpected exception occurred during handling: "
                                      + "IllegalStateException: mail server is down\n"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedModelChangeIsReportedForThePayloadThatMadeIt(boolean async) {
        String message = messageOf(() -> fixture(async)
                .whenCommand(new RenameItem("item", "forbidden")).expectEvents(RenameItem.class));
        assertTrue(message.contains("occurred during handling: IllegalStateException: name is not allowed\n"),
                   message);
        assertTrue(message.contains("handler RenameItem"), message);
        assertTrue(message.contains("[failed with IllegalStateException: name is not allowed]"), message);
        assertFalse(message.contains("SimpleInvoker"), message);
        assertFalse(message.contains("returned null"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedModelChangeIsTracedForThePayloadThatMadeIt(boolean async) {
        String message = messageOf(() -> fixture(async)
                .whenCommand(new RenameItem("item", "fine")).expectNoEvents());
        assertTrue(message.startsWith("Published messages did not match\n"), message);
        assertTrue(message.contains("handler RenameItem"), message);
        assertFalse(message.contains("SimpleInvoker"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unexpectedMessageIsNotBlamedOnAnExceptionAndItsHandlerIsTraced(boolean async) {
        // The failing handler does not explain the event that the error handler published
        String message = messageOf(() -> fixture(async, new FailingEventHandler(), new ErrorHandler())
                .whenEvent(new OrderCreated()).expectNoEvents());
        assertTrue(message.startsWith("Published messages did not match\n"), message);
        assertTrue(message.contains("handler ErrorHandler"), message);
        assertTrue(message.contains("- EVENT ErrorSeen"), message);
    }

    @Test
    void exceptionIsNamedInAFullErrorReport() {
        String report = String.join(System.lineSeparator(),
                "FluxzeroError FZ-SDK-0003: Handler failed while processing a message", "",
                "What happened:", "  Handler `OrderHandler.handle` threw an exception while processing `CreateOrder`.",
                "", "Context:", "  Handler: OrderHandler.handle", "  Message: CreateOrder",
                "  Cause:   java.lang.IllegalStateException: stock is empty", "",
                "Docs:", "  https://fluxzero.io/docs/errors#FZ-SDK-0003");
        assertEquals("IllegalStateException: stock is empty",
                     GivenWhenThenAssertionError.describeCause(new TechnicalException(report)));
    }

    @Test
    void exceptionIsNamedInAShortenedErrorReport() {
        // The SDK shortens a report once the same error has occurred often in a JVM. Render it until that happens,
        // so that this test does not depend on the failures that other tests caused before it.
        FluxzeroErrorReport report = FluxzeroErrors.handlerInvocationFailed(
                "OrderHandler.handle", "CreateOrder", new IllegalStateException("stock is empty; Cause=unknown"));
        String message = report.format();
        for (int i = 0; i < 1000 && !message.contains("Full error details suppressed"); i++) {
            message = report.format();
        }
        assertTrue(message.contains("Full error details suppressed"), message);
        assertEquals("IllegalStateException: stock is empty; Cause=unknown",
                     GivenWhenThenAssertionError.describeCause(new TechnicalException(message)));
    }

    record CreateOrder(String failure) {
    }

    record OrderCreated() {
    }

    record ErrorSeen() {
    }

    static class OrderHandler {
        @HandleCommand
        String handle(CreateOrder command) {
            throw new IllegalStateException(command.failure());
        }
    }

    static class FailingEventHandler {
        @HandleEvent
        void handle(OrderCreated event) {
            throw new IllegalStateException("mail server is down");
        }
    }

    static class ErrorHandler {
        @HandleError
        void handle(Throwable error) {
            Fluxzero.publishEvent(new ErrorSeen());
        }
    }

    @Model
    record Item(@EntityId String itemId, String name) {
    }

    record RenameItem(String itemId, String name) {
        @AssertLegal
        void check(@Nullable Item current) {
            if (name.equals("forbidden")) {
                throw new IllegalStateException("name is not allowed");
            }
        }

        @Apply
        Item apply(@Nullable Item current) {
            return new Item(itemId, name);
        }
    }
}
