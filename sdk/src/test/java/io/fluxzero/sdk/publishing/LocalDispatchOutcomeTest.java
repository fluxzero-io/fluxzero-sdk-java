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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static io.fluxzero.sdk.publishing.DefaultRequestHandler.SHUTDOWN_TIMEOUT_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link DispatchInterceptor#completeLocalDispatch(Message, boolean)} reports, once per message, whether
 * a dispatch publishes it.
 */
class LocalDispatchOutcomeTest {
    private final Recorder recorder = new Recorder();

    @Test
    void anEventWithoutLocalHandlersIsPublished() {
        run(fluxzero -> fluxzero.eventGateway().publish(new ExternalEvent()));
        assertEquals(List.of("ExternalEvent:true"), recorder.outcomes);
    }

    @Test
    void anEventThatALocalHandlerKeepsIsNotPublished() {
        run(fluxzero -> fluxzero.eventGateway().publish(new LocalEvent()), new LocalHandlers());
        assertEquals(List.of("LocalEvent:false"), recorder.outcomes);
    }

    @Test
    void anEventThatALocalHandlerLogsIsPublished() {
        run(fluxzero -> fluxzero.eventGateway().publish(new LoggedEvent()), new LoggingHandlers());
        assertEquals(List.of("LoggedEvent:true"), recorder.outcomes);
    }

    @Test
    void aLocallyHandledCommandIsNotPublishedOnEveryRequestPath() {
        run(fluxzero -> {
            fluxzero.commandGateway().sendAndForget(new LocalCommand());
            fluxzero.commandGateway().sendAndWait(new LocalCommand());
            fluxzero.commandGateway().send(new LocalCommand()).join();
        }, new LocalHandlers());
        assertEquals(List.of("LocalCommand:false", "LocalCommand:false", "LocalCommand:false"), recorder.outcomes);
    }

    @Test
    void aCommandThatALocalHandlerLogsIsPublishedOnEveryRequestPath() {
        run(fluxzero -> {
            fluxzero.commandGateway().sendAndForget(new LoggedCommand());
            fluxzero.commandGateway().sendAndWait(new LoggedCommand());
            fluxzero.commandGateway().send(new LoggedCommand()).join();
        }, new LoggingHandlers());
        assertEquals(List.of("LoggedCommand:true", "LoggedCommand:true", "LoggedCommand:true"), recorder.outcomes);
    }

    @Test
    void aCommandWithoutLocalHandlersIsPublished() {
        run(fluxzero -> {
            fluxzero.commandGateway().sendAndForget(new ExternalCommand());
            fluxzero.commandGateway().send(new ExternalCommand());
        });
        assertEquals(List.of("ExternalCommand:true", "ExternalCommand:true"), recorder.outcomes);
    }

    @Test
    void aLocalOnlyEventWithoutHandlersIsNotPublished() {
        run(fluxzero -> fluxzero.eventGateway().publish(new LocalOnlyEvent()));
        assertEquals(List.of("LocalOnlyEvent:false"), recorder.outcomes);
    }

    @Test
    void aMessageThatAnInterceptorBlocksAtSerializationIsNotPublished() {
        run(fluxzero -> {
            fluxzero.eventGateway().publish(new BlockedEvent());
            fluxzero.commandGateway().send(new BlockedEvent());
        });
        assertEquals(List.of("BlockedEvent:false", "BlockedEvent:false"), recorder.outcomes);
    }

    @Test
    void batchesReportEveryMessage() {
        int size = 300;
        run(fluxzero -> {
            fluxzero.eventGateway().publish(IntStream.range(0, size).mapToObj(
                    i -> i % 3 == 0 ? new LocalEvent() : i % 3 == 1 ? new LoggedEvent() : new BlockedEvent())
                                                     .toArray());
            fluxzero.commandGateway().sendForMessages(IntStream.range(0, size).mapToObj(
                    i -> new Message(i % 2 == 0 ? new LocalCommand() : new ExternalCommand()))
                                                              .toArray(Message[]::new));
        }, new LocalHandlers(), new LoggingHandlers());
        assertEquals(2 * size, recorder.outcomes.size());
        assertEquals(size / 3, count("LocalEvent:false"));
        assertEquals(size / 3, count("LoggedEvent:true"));
        assertEquals(size / 3, count("BlockedEvent:false"));
        assertEquals(size / 2, count("LocalCommand:false"));
        assertEquals(size / 2, count("ExternalCommand:true"));
    }

    @Test
    void aDeferredAuthorizationReportsTheOutcomeAfterItsDecision() {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        run(builder -> builder.registerUserProvider(new FixedUserProvider(() -> new MockUser("admin")))
                    .addHandlerInterceptor(new Deferring(ready), MessageType.COMMAND),
            fluxzero -> {
                fluxzero.commandGateway().sendAndForget(new SecuredCommand());
                assertEquals(List.of(), recorder.outcomes, "The outcome is open until authorization decides");
                ready.complete(null);
            }, new SecuredHandler());
        assertEquals(List.of("SecuredCommand:true"), recorder.outcomes);
    }

    @Test
    void aDeferredAuthorizationThatSkipsTheHandlerReportsNoPublication() {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        AtomicReference<String> role = new AtomicReference<>("admin");
        // Users are looked up by id, so a role revoked before the deferred handler runs is seen by its authorization.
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
        run(builder -> builder.registerUserProvider(users)
                    .addHandlerInterceptor(new Deferring(ready), MessageType.COMMAND)
                    .replacePropertySource(source -> new SimplePropertySource(Map.of(
                            AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY, "true")).andThen(source)),
            fluxzero -> {
                fluxzero.commandGateway().sendAndForget(
                        new Message(new SecuredCommand()).addMetadata("$user", "actor"));
                assertEquals(List.of(), recorder.outcomes);
                role.set("member");
                ready.complete(null);
            }, new SecuredHandler());
        assertEquals(List.of("SecuredCommand:false"), recorder.outcomes);
    }

    @Test
    void anotherLocalHandlerCanAnswerAndLogAfterADeferredRefusal() {
        var ready = new CompletableFuture<Void>();
        var role = new AtomicReference<>("admin");
        @LocalHandler class First {
            @HandleCommand @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
            String handle(LoggedCommand command) { return "first"; }
        }
        run(builder -> builder.registerUserProvider(new FixedUserProvider(() -> new MockUser(role.get())))
                    .addHandlerInterceptor(new Deferring(ready), MessageType.COMMAND)
                    .replacePropertySource(source -> new SimplePropertySource(Map.of(
                            AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY, "true")).andThen(source)),
            fluxzero -> {
                var response = fluxzero.commandGateway().send(new LoggedCommand());
                assertFalse(response.isDone());
                role.set("reader");
                ready.complete(null);
                assertTrue(response.isDone());
                assertEquals("ok", response.join());
            }, new First(), new LoggingHandlers());
        assertEquals(List.of("LoggedCommand:true"), recorder.outcomes);
    }

    @Test
    void aDeferredHandlerThatFailsBeforeItsDecisionReportsNoPublication() {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        run(builder -> builder.registerUserProvider(new FixedUserProvider(() -> new MockUser("admin")))
                    .addHandlerInterceptor(new Deferring(ready), MessageType.COMMAND),
            fluxzero -> {
                fluxzero.commandGateway().sendAndForget(new SecuredCommand());
                ready.completeExceptionally(new IllegalStateException("interceptor failed"));
            }, new SecuredHandler());
        assertEquals(List.of("SecuredCommand:false"), recorder.outcomes);
    }

    private long count(String outcome) {
        return recorder.outcomes.stream().filter(outcome::equals).count();
    }

    private void run(java.util.function.Consumer<Fluxzero> action, Object... handlers) {
        run(builder -> builder, action, handlers);
    }

    private void run(Function<FluxzeroBuilder, FluxzeroBuilder> configuration,
                     java.util.function.Consumer<Fluxzero> action, Object... handlers) {
        FluxzeroBuilder builder = configuration.apply(DefaultFluxzero.builder()
                .addDispatchInterceptor(recorder, MessageType.COMMAND, MessageType.EVENT)
                .replacePropertySource(source -> new SimplePropertySource(Map.of(SHUTDOWN_TIMEOUT_PROPERTY, "0"))
                        .andThen(source)));
        try (Fluxzero fluxzero = builder.build(LocalClient.newInstance(null))) {
            for (Object handler : handlers) {
                fluxzero.commandGateway().registerHandler(handler);
                fluxzero.eventGateway().registerHandler(handler);
            }
            fluxzero.apply(f -> {
                action.accept(f);
                return null;
            });
        }
    }

    static class Recorder implements DispatchInterceptor {
        final List<String> outcomes = new CopyOnWriteArrayList<>();

        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return message;
        }

        @Override
        public SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage, Message message,
                                                         MessageType messageType, String topic) {
            return message.getPayload() instanceof BlockedEvent ? null : serializedMessage;
        }

        @Override
        public void completeLocalDispatch(Message message, boolean published) {
            outcomes.add(message.getPayloadClass().getSimpleName() + ":" + published);
        }
    }

    @Order(Order.HIGHEST_PRECEDENCE)
    record Deferring(CompletableFuture<Void> ready) implements HandlerInterceptor {
        @Override
        public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> next,
                                                                        HandlerInvoker invoker) {
            return message -> ready.thenApply(ignored -> next.apply(message));
        }
    }

    record ExternalEvent() {}
    record LocalEvent() {}
    record LoggedEvent() {}
    record BlockedEvent() {}
    @LocalOnly
    record LocalOnlyEvent() {}
    record ExternalCommand() {}
    record LocalCommand() {}
    record LoggedCommand() {}
    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record SecuredCommand() {}

    @LocalHandler
    static class LocalHandlers {
        @HandleEvent void handle(LocalEvent event) {}
        @HandleCommand String handle(LocalCommand command) { return "ok"; }
    }

    @LocalHandler(logMessage = true)
    static class LoggingHandlers {
        @HandleEvent void handle(LoggedEvent event) {}
        @HandleCommand String handle(LoggedCommand command) { return "ok"; }
    }

    @LocalHandler(logMessage = true)
    static class SecuredHandler {
        @HandleCommand void handle(SecuredCommand command) {}
    }
}
