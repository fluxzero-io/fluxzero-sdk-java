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
package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.sdk.tracking.CommandOwnershipNamespaceTest.CreateItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Exercises registration ownership through the public observer without background tracking or timeouts. */
class CommandOwnershipLifecycleTest {

    @Test
    void failingCancellationStillReleasesCommandOwnership() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                DefaultTracking tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Handler<DeserializingMessage> automatic = observeAutomatic(fc, tracking);
                DeserializingMessage command = command(fc);
                assertNotNull(automatic.getInvokerOrNull(command));

                IllegalStateException failure = new IllegalStateException("consumer cancellation failed");
                Registration owner = tracking.observeConsumers(fc, List.of(new Owner()),
                        (configuration, handlers) -> () -> { throw failure; });
                assertNull(automatic.getInvokerOrNull(command));

                assertSame(failure, assertThrows(IllegalStateException.class, owner::cancel));
                assertNotNull(automatic.getInvokerOrNull(command),
                              "Failed consumer cleanup must not leave a ghost owner suppressing automatic handling");
            });
        }
    }

    @Test
    void cancellingOneRegistrationTwicePreservesTheOtherRegistrationOfTheSameHandler() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                DefaultTracking tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Handler<DeserializingMessage> automatic = observeAutomatic(fc, tracking);
                DeserializingMessage command = command(fc);
                HandlerInvoker invocation = mock(HandlerInvoker.class);
                Handler<DeserializingMessage> owner = new Handler<>() {
                    @Override public Class<?> getTargetClass() { return Owner.class; }
                    @Override public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                        return Optional.of(invocation);
                    }
                };
                Registration first = tracking.observeConsumers(fc, List.of(owner),
                        (configuration, handlers) -> Registration.noOp());
                Registration second = tracking.observeConsumers(fc, List.of(owner),
                        (configuration, handlers) -> Registration.noOp());
                try {
                    assertNull(automatic.getInvokerOrNull(command));
                    first.cancel();
                    assertNull(automatic.getInvokerOrNull(command), "The second registration still owns the command");
                    first.cancel();
                    assertNull(automatic.getInvokerOrNull(command),
                               "Idempotent cancellation must not remove another registration's owner");
                } finally {
                    second.cancel();
                }
                assertNotNull(automatic.getInvokerOrNull(command));
            });
        }
    }

    @Test
    void failedActivationDoesNotLeaveCommandOwnershipBehind() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                DefaultTracking tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Handler<DeserializingMessage> automatic = observeAutomatic(fc, tracking);
                IllegalStateException failure = new IllegalStateException("consumer activation failed");
                assertSame(failure, assertThrows(IllegalStateException.class, () ->
                        tracking.observeConsumers(fc, List.of(new Owner()), (configuration, handlers) -> {
                            throw failure;
                        })));
                assertNotNull(automatic.getInvokerOrNull(command(fc)));
            });
        }
    }

    @Test
    void failedActivationRollsBackEarlierConsumersAndPreservesTheOriginalFailure() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                DefaultTracking tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Handler<DeserializingMessage> automatic = observeAutomatic(fc, tracking);
                AtomicInteger activations = new AtomicInteger();
                AtomicInteger cancellations = new AtomicInteger();
                IllegalStateException failure = new IllegalStateException("activation failed");
                IllegalStateException cleanupFailure = new IllegalStateException("cleanup failed");
                assertSame(failure, assertThrows(IllegalStateException.class, () -> tracking.observeConsumers(
                        fc, List.of(new Owner(), new OtherConsumerOwner()), (configuration, handlers) -> {
                            if (activations.incrementAndGet() == 2) { throw failure; }
                            return () -> {
                                cancellations.incrementAndGet();
                                throw cleanupFailure;
                            };
                        })));
                assertEquals(2, activations.get());
                assertEquals(1, cancellations.get());
                assertEquals(List.of(cleanupFailure), List.of(failure.getSuppressed()));
                assertNotNull(automatic.getInvokerOrNull(command(fc)));
            });
        }
    }

    @Test
    void cancellationAttemptsEveryConsumerEvenWhenEachCleanupFails() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                DefaultTracking tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Handler<DeserializingMessage> automatic = observeAutomatic(fc, tracking);
                AtomicInteger cancellations = new AtomicInteger();
                Registration registration = tracking.observeConsumers(fc,
                        List.of(new Owner(), new OtherConsumerOwner()), (configuration, handlers) -> () -> {
                            throw new IllegalStateException("cleanup " + cancellations.incrementAndGet());
                        });
                assertNull(automatic.getInvokerOrNull(command(fc)));
                var failure = assertThrows(IllegalStateException.class, registration::cancel);
                assertEquals(2, cancellations.get());
                assertEquals("cleanup 1", failure.getMessage());
                assertEquals("cleanup 2", failure.getSuppressed()[0].getMessage());
                registration.cancel();
                assertEquals(2, cancellations.get());
                assertNotNull(automatic.getInvokerOrNull(command(fc)));
            });
        }
    }

    @Consumer(name = "other-owner")
    static class OtherConsumerOwner {
        @HandleCommand void handle(CreateItem command) {}
    }

    private static Handler<DeserializingMessage> observeAutomatic(Fluxzero app, DefaultTracking tracking) {
        AtomicReference<Handler<DeserializingMessage>> result = new AtomicReference<>();
        tracking.observeConsumers(app, List.of(CreateItem.class), (configuration, prepared) -> {
            prepared.stream().filter(p -> p.handler().getTargetClass() == CreateItem.class)
                    .forEach(p -> result.set(p.handler()));
            return Registration.noOp();
        });
        return java.util.Objects.requireNonNull(result.get(), "Automatic Model handler must be prepared");
    }

    private static DeserializingMessage command(Fluxzero app) {
        return new DeserializingMessage(new Message(new CreateItem("item")), MessageType.COMMAND, app.serializer());
    }

    static class Owner {
        @HandleCommand void handle(CreateItem command) {}
    }
}
