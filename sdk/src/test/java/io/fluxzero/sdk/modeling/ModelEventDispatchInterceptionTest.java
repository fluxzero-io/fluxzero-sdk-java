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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.RecursivePublicationGuard;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The event a Model commit creates for an applied update passes dispatch interception like any other new event.
 */
class ModelEventDispatchInterceptionTest {
    private static final List<String> APPLIED_NAMES = new CopyOnWriteArrayList<>();
    private static final List<String> HANDLED = new CopyOnWriteArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appliedCommandIsCorrelatedWithItself(boolean async) {
        fixture(async, UnaryOperator.identity())
                .whenCommand(new Message(new OpenAccount("a"), Metadata.of("tenant", "acme", "$note", "private")))
                .expectThat(fc -> {
                    SerializedMessage event = event(fc, OpenAccount.class);
                    Metadata metadata = event.getMetadata();
                    assertEquals(OpenAccount.class.getName(), metadata.get("$trigger"));
                    assertEquals("COMMAND", metadata.get("$triggerType"));
                    assertNotNull(metadata.get("$correlationId"));
                    assertNotNull(metadata.get("$traceId"));
                    assertEquals("acme", metadata.get("tenant"), "application metadata is inherited");
                    assertNull(metadata.get("$note"), "reserved request metadata stays with the command");
                    assertNull(metadata.get("$requestTimeout"));
                    assertEquals("0", metadata.get(RecursivePublicationGuard.PUBLICATION_DEPTH_METADATA_KEY));
                    assertNotNull(metadata.get(ModelEventMetadata.COMMIT_ID));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateAppliedInACommandHandlerIsCorrelatedWithThatCommand(boolean async) {
        fixture(async, UnaryOperator.identity()).givenCommands(new OpenAccount("a"))
                .whenCommand(new Message(new RenameViaHandler("a", "n"), Metadata.of("tenant", "acme")))
                .expectThat(fc -> {
                    Metadata metadata = event(fc, AccountRenamed.class).getMetadata();
                    assertEquals(RenameViaHandler.class.getName(), metadata.get("$trigger"));
                    assertEquals("COMMAND", metadata.get("$triggerType"));
                    assertEquals("acme", metadata.get("tenant"));
                    assertEquals("explicit", metadata.get("own"), "metadata of the update is kept");
                    assertEquals("kept", metadata.get("$own"), "reserved metadata set on the update is kept");
                    assertNotNull(metadata.get("$handler"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyAppliedCommandIsCorrelatedWithItself(boolean async) {
        fixture(async, UnaryOperator.identity()).givenCommands(new OpenAccount("a"))
                .whenCommand(new OpenAccount("b"))
                .expectThat(fc -> {
                    List<SerializedMessage> events = events(fc, OpenAccount.class);
                    assertEquals(2, events.size());
                    assertNotEquals(events.getFirst().getMetadata().get("$correlationId"),
                                    events.getLast().getMetadata().get("$correlationId"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updatesAppliedTogetherAreCorrelatedWithTheHandledCommand(boolean async) {
        fixture(async, UnaryOperator.identity()).givenCommands(new OpenAccount("a"), new OpenAccount("b"))
                .whenCommand(new RenameBoth("a", "b", "n"))
                .expectThat(fc -> {
                    List<SerializedMessage> events = events(fc, AccountRenamed.class);
                    assertEquals(2, events.size());
                    events.forEach(event -> {
                        assertEquals(RenameBoth.class.getName(), event.getMetadata().get("$trigger"));
                        assertEquals("COMMAND", event.getMetadata().get("$triggerType"));
                    });
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateAppliedOutsideMessageHandlingHasNoTrigger(boolean async) {
        fixture(async, UnaryOperator.identity())
                .whenExecuting(fc -> Fluxzero.assertAndApply(new OpenAccount("a"), Metadata.of("$own", "kept")))
                .expectThat(fc -> {
                    Metadata metadata = event(fc, OpenAccount.class).getMetadata();
                    assertNull(metadata.get("$trigger"));
                    assertEquals("kept", metadata.get("$own"));
                    assertNotNull(metadata.get("$clientId"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateAppliedInAnEventHandlerIsCorrelatedWithThatEvent(boolean async) {
        fixture(async, UnaryOperator.identity()).givenCommands(new OpenAccount("a"))
                .whenEvent(new Message(new NameReceived("a", "n"), Metadata.of("$external", "x")))
                .expectThat(fc -> {
                    Metadata metadata = event(fc, AccountRenamed.class).getMetadata();
                    assertEquals(NameReceived.class.getName(), metadata.get("$trigger"));
                    assertEquals("EVENT", metadata.get("$triggerType"));
                    assertNull(metadata.get("$external"), "reserved metadata of the handled event is not copied");
                    assertNotNull(metadata.get("$correlationId"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelEventPassesEventInterceptorsOnceAndReachesHandlersOnce(boolean async) {
        List<String> intercepted = new CopyOnWriteArrayList<>();
        HANDLED.clear();
        DispatchInterceptor probe = (message, type, topic) -> {
            intercepted.add(message.getPayloadClass().getSimpleName());
            return message;
        };
        fixture(async, builder -> builder.addDispatchInterceptor(probe, MessageType.EVENT))
                .whenCommand(new OpenAccount("a"))
                .expectEvents(OpenAccount.class)
                .expectThat(fc -> {
                    assertEquals(List.of("OpenAccount"), intercepted);
                    assertEquals(List.of("a"), HANDLED);
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customEventInterceptorSeesModelEvents(boolean async) {
        // The synchronous fixture dispatches a stored event to local handlers once more; keep the first stamp.
        DispatchInterceptor stamp = (message, type, topic) -> message.getMetadata().containsKey("stamped")
                ? message : message.addMetadata(
                "stamped", type + ":" + DeserializingMessage.getCurrent().getPayloadClass().getSimpleName());
        fixture(async, builder -> builder.addDispatchInterceptor(stamp, MessageType.EVENT))
                .givenCommands(new OpenAccount("a"))
                .whenCommand(new RenameViaHandler("a", "n"))
                .expectThat(fc -> {
                    assertEquals("EVENT:OpenAccount", event(fc, OpenAccount.class).getMetadata().get("stamped"));
                    assertEquals("EVENT:RenameViaHandler",
                                 event(fc, AccountRenamed.class).getMetadata().get("stamped"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void payloadReplacedByAnInterceptorIsAppliedAndStored(boolean async) {
        APPLIED_NAMES.clear();
        DispatchInterceptor mask = (message, type, topic) -> message.getPayload() instanceof AccountRenamed renamed
                                                             && !renamed.name().equals("***")
                ? message.withPayload(new AccountRenamed(renamed.id(), "***")) : message;
        fixture(async, builder -> builder.addDispatchInterceptor(mask, MessageType.EVENT))
                .givenCommands(new OpenAccount("a"))
                .whenCommand(new RenameViaHandler("a", "secret"))
                .expectNoErrors()
                .expectThat(fc -> {
                    AccountRenamed stored = fc.serializer().deserialize(event(fc, AccountRenamed.class).getData());
                    assertEquals("***", stored.name());
                    assertEquals(List.of("***"), APPLIED_NAMES, "the Model applies what is stored");
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateSuppressedByAnInterceptorChangesNothing(boolean async) {
        APPLIED_NAMES.clear();
        DispatchInterceptor block = (message, type, topic) -> message.getPayload() instanceof AccountRenamed
                ? null : message;
        fixture(async, builder -> builder.addDispatchInterceptor(block, MessageType.EVENT))
                .givenCommands(new OpenAccount("a"))
                .whenCommand(new RenameViaHandler("a", "n"))
                .expectNoErrors()
                .expectThat(fc -> {
                    assertTrue(events(fc, AccountRenamed.class).isEmpty(), "no event is stored or published");
                    assertTrue(APPLIED_NAMES.isEmpty(), "the update is not applied");
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suppressedCommandIsNotApplied(boolean async) {
        DispatchInterceptor block = (message, type, topic) -> message.getPayload() instanceof OpenAccount
                ? null : message;
        fixture(async, builder -> builder.addDispatchInterceptor(block, MessageType.EVENT))
                .whenCommand(new OpenAccount("a"))
                .expectNoErrors()
                .expectThat(fc -> assertTrue(events(fc, OpenAccount.class).isEmpty()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateReturnedByAnApplyInterceptorIsCorrelatedWithTheHandledCommand(boolean async) {
        fixture(async, UnaryOperator.identity()).givenCommands(new OpenAccount("a"))
                .whenCommand(new RequestRename("a", "n"))
                .expectThat(fc -> {
                    Metadata metadata = event(fc, AccountRenamed.class).getMetadata();
                    assertEquals(RequestRename.class.getName(), metadata.get("$trigger"));
                    assertEquals("COMMAND", metadata.get("$triggerType"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void protectedValueOfAnAppliedCommandStaysOutOfTheEvent(boolean async) {
        fixture(async, UnaryOperator.identity())
                .whenCommand(new OpenProtected("p", "secret"))
                .expectThat(fc -> {
                    SerializedMessage event = event(fc, OpenProtected.class);
                    OpenProtected stored = fc.serializer().deserialize(event.getData());
                    assertNull(stored.secret());
                    assertTrue(event.getMetadata().containsKey("$protectedData"));
                    assertEquals(OpenProtected.class.getName(), event.getMetadata().get("$trigger"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelEventKeepsThePublicationDepthOfItsCause(boolean async) {
        fixture(async, UnaryOperator.identity())
                .givenCommands(new OpenAccount("a"))
                .whenCommand(new Relay("a", "n"))
                .expectNoErrors()
                .expectThat(fc -> assertEquals("1", event(fc, AccountRenamed.class).getMetadata().get(
                        RecursivePublicationGuard.PUBLICATION_DEPTH_METADATA_KEY)));
    }

    private static TestFixture fixture(boolean async, UnaryOperator<FluxzeroBuilder> configuration) {
        FluxzeroBuilder builder = configuration.apply(DefaultFluxzero.builder());
        Object[] handlers = {Account.class, Vault.class, new Handler()};
        return async ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers);
    }

    private static SerializedMessage event(Fluxzero fluxzero, Class<?> payloadType) {
        List<SerializedMessage> events = events(fluxzero, payloadType);
        assertFalse(events.isEmpty(), "no event of type " + payloadType.getSimpleName());
        return events.getLast();
    }

    private static List<SerializedMessage> events(Fluxzero fluxzero, Class<?> payloadType) {
        return fluxzero.client().getTrackingClient(MessageType.EVENT).readFromIndex(0, 100)
                .stream().filter(e -> e.getData().getType().equals(payloadType.getName())).toList();
    }

    private static Throwable root(Throwable e) {
        while (e.getCause() != null && !(e instanceof IllegalStateException)) {
            e = e.getCause();
        }
        return e;
    }

    record OpenAccount(String id) {
    }

    record RenameViaHandler(String id, String name) {
    }

    record AccountRenamed(String id, String name) {
    }

    record NameReceived(String id, String name) {
    }

    record RequestRename(String id, String name) {
        @InterceptApply
        AccountRenamed map() {
            return new AccountRenamed(id, name);
        }
    }

    record RenameBoth(String first, String second, String name) {
    }

    record Relay(String id, String name) {
    }

    record OpenProtected(String id, @ProtectData String secret) {
    }

    @Model(searchable = false)
    record Account(@EntityId String id, String name) {
        @Apply
        static Account open(OpenAccount event) {
            return new Account(event.id(), null);
        }

        @Apply
        Account renamed(AccountRenamed event) {
            APPLIED_NAMES.add(event.name());
            return new Account(id, event.name());
        }
    }

    @Model(searchable = false)
    record Vault(@EntityId String id) {
        @Apply
        static Vault open(OpenProtected event) {
            return new Vault(event.id());
        }
    }

    static class Handler {
        @HandleEvent
        void on(OpenAccount event) {
            HANDLED.add(event.id());
        }

        @HandleCommand
        void handle(RenameViaHandler command) {
            Fluxzero.assertAndApply(new AccountRenamed(command.id(), command.name()),
                                    Metadata.of("own", "explicit", "$own", "kept"));
        }

        @HandleEvent
        void handle(NameReceived event) {
            Fluxzero.assertAndApply(new AccountRenamed(event.id(), event.name()));
        }

        @HandleCommand
        void handle(RenameBoth command) {
            Fluxzero.assertAndApplyAllAsync(List.of(new AccountRenamed(command.first(), command.name()),
                                                    new AccountRenamed(command.second(), command.name()))).join();
        }

        @HandleCommand
        void handle(Relay command) {
            Fluxzero.publishEvent(new NameReceived(command.id(), command.name()));
        }
    }
}
