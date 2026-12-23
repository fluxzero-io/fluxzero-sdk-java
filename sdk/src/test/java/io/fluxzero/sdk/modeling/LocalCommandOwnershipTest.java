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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.DefaultTracking;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.LocalDispatchFilter;
import io.fluxzero.sdk.tracking.handling.Stateful;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalCommandOwnershipTest {

    @ParameterizedTest
    @ValueSource(strings = {"payload", "envelope", "forget"})
    void emptyLocalStatefulRegistrationReservesUntilItsLastRegistrationIsCancelled(String dispatch) {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                Registration first = fc.commandGateway().registerHandler(Owner.class, HandlerFilter.ALWAYS_HANDLE);
                Registration second = fc.commandGateway().registerHandler(Owner.class, HandlerFilter.ALWAYS_HANDLE);
                first.cancel();
                first.cancel();
                CompletableFuture<?> pending = switch (dispatch) {
                    case "payload" -> fc.commandGateway().send(new CreateItem("reserved"));
                    case "envelope" -> fc.commandGateway().sendForMessage(new Message(new CreateItem("reserved")));
                    default -> {
                        fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("reserved")).join();
                        yield null;
                    }
                };
                try {
                    assertNull(Fluxzero.loadModel("reserved", Item.class).get());
                    assertEquals(1, publishedCommands(fc), "Unclaimed invocation must still be externalized");
                    if (pending != null) {
                        assertFalse(pending.isDone(), "Reservation must not fabricate a successful null result");
                    }
                } finally {
                    if (pending != null && !pending.isDone()) {
                        var request = fc.client().getTrackingClient(MessageType.COMMAND).readFromIndex(0, 1).getFirst();
                        fc.resultGateway().respond("external", request.getSource(), request.getRequestId()).join();
                        pending.orTimeout(5, TimeUnit.SECONDS).join();
                    }
                }
                second.cancel();
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("released")).join();
                assertEquals(new Item("released"), Fluxzero.loadModel("released", Item.class).get());
                assertEquals(1, publishedCommands(fc), "Automatic handling returns after the final cancellation");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fixtureRetainsOwnershipWithoutAnInstance(boolean async) {
        fixture(async).whenExecuting(fc ->
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("absent")).join())
                .expectNoErrors().expectThat(fc -> {
                    assertNull(Fluxzero.loadModel("absent", Item.class).get());
                    assertEquals(1, publishedCommands(fc));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fixtureRetainsOwnershipAfterTheLastInstanceDeletesItself(boolean async) {
        fixture(async).givenStateful(new Owner("same")).givenCommands(new CreateItem("same"))
                .whenExecuting(fc -> {
                    assertTrue(Fluxzero.search(Owner.class).fetchAll().isEmpty(), "First dispatch deletes its handler");
                    int before = publishedCommands(fc);
                    fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("same")).join();
                    assertEquals(before + 1, publishedCommands(fc), "Second dispatch remains unhandled and publishable");
                }).expectNoErrors().expectThat(fc -> assertNull(Fluxzero.loadModel("same", Item.class).get()));
    }

    @Test
    void trackedOwnershipUsesItsResolvedNamespaceAndCancellation() {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                var tracking = (DefaultTracking) fc.tracking(MessageType.COMMAND);
                Registration other = tracking.observeConsumers(fc, List.of(OtherNamespaceOwner.class),
                                                               (config, handlers) -> Registration.noOp());
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("other")).join();
                assertEquals(new Item("other"), Fluxzero.loadModel("other", Item.class).get());
                Registration same = tracking.observeConsumers(fc, List.of(PublicOwner.class),
                                                              (config, handlers) -> Registration.noOp());
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("same")).join();
                assertNull(Fluxzero.loadModel("same", Item.class).get());
                assertEquals(1, publishedCommands(fc));
                same.cancel();
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("released")).join();
                assertEquals(new Item("released"), Fluxzero.loadModel("released", Item.class).get());
                other.cancel();
            });
        }
    }

    @Test
    void simulatedTrackedRegistrationDoesNotBecomeALocalOwner() {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                fc.commandGateway().registerHandler(OtherNamespaceOwner.class,
                        new LocalDispatchFilter(HandlerFilter.ALWAYS_HANDLE, (m, e, a, t) -> false));
                ((DefaultTracking) fc.tracking(MessageType.COMMAND)).observeConsumers(
                        fc, List.of(OtherNamespaceOwner.class), (config, handlers) -> Registration.noOp());
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("local")).join();
                assertEquals(new Item("local"), Fluxzero.loadModel("local", Item.class).get());
                assertEquals(0, publishedCommands(fc));
            });
        }
    }

    @Test
    void passiveDeclarationDoesNotReserveAutomaticCommands() {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                fc.commandGateway().registerHandler(PassiveOwner.class, HandlerFilter.ALWAYS_HANDLE);
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("passive")).join();
                assertEquals(new Item("passive"), Fluxzero.loadModel("passive", Item.class).get());
                assertEquals(0, publishedCommands(fc));
            });
        }
    }

    @Test
    void opaqueCustomHandlerRetainsInvocationBasedFallback() {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                Handler<DeserializingMessage> custom = new Handler<>() {
                    @Override public Class<?> getTargetClass() { return Owner.class; }
                    @Override public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                        return Optional.empty();
                    }
                };
                fc.commandGateway().registerHandler(custom, HandlerFilter.ALWAYS_HANDLE);
                ((DefaultTracking) fc.tracking(MessageType.COMMAND)).observeConsumers(
                        fc, List.of(custom), (config, handlers) -> Registration.noOp());
                fc.commandGateway().sendAndForget(Guarantee.STORED, new CreateItem("custom")).join();
                assertEquals(new Item("custom"), Fluxzero.loadModel("custom", Item.class).get());
                assertEquals(0, publishedCommands(fc));
            });
        }
    }

    @Test
    void explicitApplyRemainsAvailableWhileTheCommandIsReserved() {
        try (Fluxzero app = application()) {
            app.execute(fc -> {
                fc.commandGateway().registerHandler(Owner.class, HandlerFilter.ALWAYS_HANDLE);
                Fluxzero.assertAndApply(new CreateItem("explicit"));
                assertEquals(new Item("explicit"), Fluxzero.loadModel("explicit", Item.class).get());
            });
        }
    }

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync(Owner.class) : TestFixture.create(Owner.class);
    }

    private static Fluxzero application() {
        Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance());
        app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
        return app;
    }

    private static int publishedCommands(Fluxzero app) {
        return app.client().getTrackingClient(MessageType.COMMAND).readFromIndex(0, 100).size();
    }

    @Model(searchable = false)
    record Item(@EntityId String itemId) {}

    record CreateItem(String itemId) {
        @Apply Item apply() { return new Item(itemId); }
    }

    @Stateful
    record Owner(@EntityId @Association String itemId) {
        @HandleCommand Owner handle(CreateItem command) { return null; }
    }

    @Stateful
    @Consumer(name = "public-owner", namespace = "public")
    record PublicOwner(@EntityId @Association String itemId) {
        @HandleCommand void handle(CreateItem command) {}
    }

    @Stateful
    @Consumer(name = "other-owner", namespace = "other")
    record OtherNamespaceOwner(@EntityId @Association String itemId) {
        @HandleCommand void handle(CreateItem command) {}
    }

    @Stateful
    record PassiveOwner(@EntityId @Association String itemId) {
        @HandleCommand(passive = true) void handle(CreateItem command) {}
    }
}
