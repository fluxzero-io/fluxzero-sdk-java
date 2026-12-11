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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Local event handlers receive the events that a Model or an aggregate stores, and a logging local handler does not
 * append an already stored event to the event log again.
 */
class StoredEventLocalHandlerTest {
    private static final List<String> HANDLED = new CopyOnWriteArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingLocalHandlerReceivesAModelEventWithoutStoringItAgain(boolean async) {
        HANDLED.clear();
        fixture(async)
                .whenCommand(new CreateNote("n"))
                .expectThat(fc -> {
                    assertEquals(List.of("CreateNote"), HANDLED);
                    assertEquals(List.of(CreateNote.class.getName()), eventLog(fc));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingLocalHandlerReceivesAnAggregateEventWithoutStoringItAgain(boolean async) {
        HANDLED.clear();
        fixture(async)
                .whenCommand(new CreateLegacy("l"))
                .expectThat(fc -> {
                    assertEquals(List.of("LegacyCreated"), HANDLED);
                    assertEquals(List.of(LegacyCreated.class.getName()), eventLog(fc));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingLocalHandlerStillLogsAnEventThatOnlyItHandled(boolean async) {
        HANDLED.clear();
        fixture(async)
                .whenCommand(new Announce("a"))
                .expectThat(fc -> {
                    assertEquals(List.of("Announced"), HANDLED);
                    assertEquals(List.of(Announced.class.getName()), eventLog(fc));
                });
    }

    private static TestFixture fixture(boolean async) {
        Object[] handlers = {Note.class, new Commands(), new LoggingHandler()};
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    private static List<String> eventLog(Fluxzero fluxzero) {
        return fluxzero.client().getTrackingClient(MessageType.EVENT).readFromIndex(0, 100).stream()
                .map(event -> event.getData().getType()).toList();
    }

    record CreateNote(String id) {
    }

    record CreateLegacy(String id) {
    }

    record LegacyCreated(String id) {
    }

    record Announce(String id) {
    }

    record Announced(String id) {
    }

    @Model(searchable = false)
    record Note(@EntityId String id) {
        @Apply
        static Note create(CreateNote command) {
            return new Note(command.id());
        }
    }

    @Aggregate
    record Legacy(String id) {
        @Apply
        static Legacy create(LegacyCreated event) {
            return new Legacy(event.id());
        }
    }

    static class Commands {
        @HandleCommand
        void handle(CreateLegacy command) {
            Fluxzero.loadAggregate(command.id(), Legacy.class).apply(new LegacyCreated(command.id()));
        }

        @HandleCommand
        void handle(Announce command) {
            Fluxzero.publishEvent(new Announced(command.id()));
        }
    }

    @LocalHandler(logMessage = true)
    static class LoggingHandler {
        @HandleEvent
        void on(CreateNote event) {
            HANDLED.add("CreateNote");
        }

        @HandleEvent
        void on(LegacyCreated event) {
            HANDLED.add("LegacyCreated");
        }

        @HandleEvent
        void on(Announced event) {
            HANDLED.add("Announced");
        }
    }
}
