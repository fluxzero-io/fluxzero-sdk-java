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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Both fixtures deliver a message to tracked handlers only when production would publish it: when no local handler
 * handles it, or when a local handler logs it.
 */
class TestFixtureLocalHandlingTest {
    private static final List<String> SEEN = new CopyOnWriteArrayList<>();
    private static final java.util.concurrent.atomic.AtomicBoolean IDLE = new java.util.concurrent.atomic.AtomicBoolean();

    @BeforeEach
    void reset() {
        SEEN.clear();
        IDLE.set(false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyLocalHandlerOfAnEventGetsItButTrackedHandlersDoNot(boolean async) {
        fixture(async, new LocalEventHandler(), new OtherLocalEventHandler(), new TrackedHandler())
                .whenExecuting(fc -> {
                    Fluxzero.publishEvent(new LocalEvent());
                    Fluxzero.publishEvent(new Sentinel());
                })
                .expectThat(fc -> assertEquals(List.of("local", "other-local", "tracked-sentinel"), SEEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLoggedEventReachesTrackedHandlersOnce(boolean async) {
        fixture(async, new LoggingHandler(), new OtherLoggingHandler(), new TrackedHandler())
                .whenExecuting(fc -> {
                    Fluxzero.publishEvent(new LoggedEvent());
                    Fluxzero.publishEvent(new Sentinel());
                })
                .expectThat(fc -> assertEquals(
                        List.of("logging", "other-logging", "tracked-logged", "tracked-sentinel"), SEEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSelfHandledCommandDoesNotReachTrackedHandlers(boolean async) {
        fixture(async, new TrackedHandler())
                .whenExecuting(fc -> {
                    assertEquals("self", Fluxzero.sendCommandAndWait(new SelfHandled()));
                    Fluxzero.publishEvent(new Sentinel());
                })
                .expectThat(fc -> assertEquals(List.of("self", "tracked-sentinel"), SEEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommandOfALocalHandlerClassDoesNotReachTrackedHandlers(boolean async) {
        fixture(async, new LocalCommandHandler(), new PassiveLocalCommandHandler(), new TrackedHandler())
                .whenExecuting(fc -> {
                    assertEquals("local", Fluxzero.sendCommandAndWait(new LocalCommand()));
                    Fluxzero.publishEvent(new Sentinel());
                })
                .expectThat(fc -> assertEquals(List.of("local-command", "local-passive", "tracked-sentinel"), SEEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAsynchronousFixtureDoesNotWaitForAnEventThatStaysLocal(boolean async) {
        // Without local handling the fixture waits for the tracked handler; here nothing will ever consume the event.
        // The timeout only bounds a failing run: the evidence is that no consumer has work left after the dispatch
        TestFixture fixture = fixture(async, new LocalEventHandler(), new TrackedHandler())
                .consumerTimeout(java.time.Duration.ofSeconds(1));
        fixture.whenExecuting(fc -> {
                    Fluxzero.publishEvent(new LocalEvent());
                    IDLE.set(fixture.checkConsumers());
                })
                .expectThat(fc -> assertEquals(List.of("local"), SEEN))
                .expectThat(fc -> org.junit.jupiter.api.Assertions.assertTrue(
                        IDLE.get(), "The fixture waits for an event that was never published"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trackedHandlersStillGetMessagesWithoutLocalHandlers(boolean async) {
        fixture(async, new LocalEventHandler(), new TrackedHandler())
                .whenEvent(new Sentinel())
                .expectThat(fc -> assertEquals(List.of("tracked-sentinel"), SEEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommandLoggedAfterADeferredAuthorizationReachesTrackedHandlersWithItsProtectedData(boolean async) {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        securedFixture(async, ready, new AtomicReference<>("admin"))
                .whenExecuting(fc -> {
                    Fluxzero.sendAndForgetCommand(new Message(new SecuredCommand("s3cr3t")).addMetadata("$user", "a"));
                    ready.complete(null);
                    Fluxzero.publishEvent(new Sentinel());
                })
                // Commands and events have their own consumers, so only the local handler is known to come first.
                .expectThat(fc -> assertEquals("secured:s3cr3t", SEEN.getFirst()))
                .expectThat(fc -> assertEquals(
                        java.util.Set.of("secured:s3cr3t", "tracked-secured:s3cr3t", "tracked-sentinel"),
                        java.util.Set.copyOf(SEEN)))
                .expectThat(fc -> assertEquals(3, SEEN.size()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommandThatADeferredAuthorizationKeepsLocalIsNotAwaited(boolean async) {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        AtomicReference<String> role = new AtomicReference<>("admin");
        // The command is dispatched for an admin; the role is revoked before the deferred handler is authorized.
        // The timeout only bounds a failing run: the evidence is that no consumer has work left after the dispatch
        TestFixture fixture = securedFixture(async, ready, role).consumerTimeout(java.time.Duration.ofSeconds(1));
        fixture.whenExecuting(fc -> {
                    Fluxzero.sendAndForgetCommand(new Message(new SecuredCommand("s3cr3t")).addMetadata("$user", "a"));
                    role.set("member");
                    ready.complete(null);
                    IDLE.set(fixture.checkConsumers());
                })
                .expectThat(fc -> assertEquals(List.of(), SEEN))
                .expectThat(fc -> org.junit.jupiter.api.Assertions.assertTrue(
                        IDLE.get(), "The fixture waits for a command that was never published"));
    }

    private static TestFixture securedFixture(boolean async, CompletableFuture<Void> ready,
                                              AtomicReference<String> role) {
        UserProvider users = new AbstractUserProvider(MockUser.class) {
            @Override
            public User getSystemUser() {
                return null;
            }

            @Override
            public User getUserById(Object id) {
                return new MockUser(role.get());
            }
        };
        FluxzeroBuilder builder = DefaultFluxzero.builder().registerUserProvider(users)
                .addHandlerInterceptor(new Deferring(ready), MessageType.COMMAND)
                .replacePropertySource(source -> new SimplePropertySource(Map.of(
                        AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY, "true")).andThen(source));
        Object[] handlers = {new SecuredHandler(), new SecuredAudit(), new TrackedHandler()};
        return async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers);
    }

    /*
        Runs before authorization and continues handling later, so the authorization decision is deferred as well.
     */
    @Order(Order.HIGHEST_PRECEDENCE)
    record Deferring(CompletableFuture<Void> ready) implements HandlerInterceptor {
        @Override
        public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> next,
                                                                        HandlerInvoker invoker) {
            return message -> ready.thenApply(ignored -> next.apply(message));
        }
    }

    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record SecuredCommand(@ProtectData String secret) {
    }

    @LocalHandler(logMessage = true)
    static class SecuredHandler {
        @HandleCommand
        void handle(SecuredCommand command) {
            SEEN.add("secured:" + command.secret());
        }
    }

    static class SecuredAudit {
        @HandleCommand(passive = true)
        void audit(SecuredCommand command) {
            SEEN.add("tracked-secured:" + command.secret());
        }
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    record LocalEvent() {
    }

    record LoggedEvent() {
    }

    record Sentinel() {
    }

    record LocalCommand() {
    }

    record SelfHandled() {
        @HandleCommand
        String handle() {
            SEEN.add("self");
            return "self";
        }
    }

    @LocalHandler
    static class LocalEventHandler {
        @HandleEvent
        void handle(LocalEvent event) {
            SEEN.add("local");
        }
    }

    @LocalHandler
    static class OtherLocalEventHandler {
        @HandleEvent
        void handle(LocalEvent event) {
            SEEN.add("other-local");
        }
    }

    @LocalHandler(logMessage = true)
    static class LoggingHandler {
        @HandleEvent
        void handle(LoggedEvent event) {
            SEEN.add("logging");
        }
    }

    @LocalHandler(logMessage = true)
    static class OtherLoggingHandler {
        @HandleEvent
        void handle(LoggedEvent event) {
            SEEN.add("other-logging");
        }
    }

    @LocalHandler
    static class LocalCommandHandler {
        @HandleCommand
        String handle(LocalCommand command) {
            SEEN.add("local-command");
            return "local";
        }
    }

    @LocalHandler
    static class PassiveLocalCommandHandler {
        @HandleCommand(passive = true)
        void observe(LocalCommand command) {
            SEEN.add("local-passive");
        }
    }

    static class TrackedHandler {
        @HandleEvent
        void handle(LocalEvent event) {
            SEEN.add("tracked-local");
        }

        @HandleEvent
        void handle(LoggedEvent event) {
            SEEN.add("tracked-logged");
        }

        @HandleEvent
        void handle(Sentinel event) {
            SEEN.add("tracked-sentinel");
        }

        @HandleCommand(passive = true)
        void observe(SelfHandled command) {
            SEEN.add("tracked-self");
        }

        @HandleCommand(passive = true)
        void observe(LocalCommand command) {
            SEEN.add("tracked-command");
        }
    }
}
