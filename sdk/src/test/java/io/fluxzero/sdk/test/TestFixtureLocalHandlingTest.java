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
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Both fixtures deliver a message to tracked handlers only when production would publish it: when no local handler
 * handles it, or when a local handler logs it.
 */
class TestFixtureLocalHandlingTest {
    private static final List<String> SEEN = new CopyOnWriteArrayList<>();
    private static final java.util.concurrent.atomic.AtomicLong START = new java.util.concurrent.atomic.AtomicLong();

    @BeforeEach
    void reset() {
        SEEN.clear();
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
        fixture(async, new LocalEventHandler(), new TrackedHandler())
                .consumerTimeout(java.time.Duration.ofMinutes(1))
                .whenExecuting(fc -> {
                    long start = System.nanoTime();
                    Fluxzero.publishEvent(new LocalEvent());
                    START.set(start);
                })
                .expectThat(fc -> assertEquals(List.of("local"), SEEN))
                .expectThat(fc -> org.junit.jupiter.api.Assertions.assertTrue(
                        java.time.Duration.ofNanos(System.nanoTime() - START.get()).toSeconds() < 30,
                        "The fixture waited for an event that was never published"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trackedHandlersStillGetMessagesWithoutLocalHandlers(boolean async) {
        fixture(async, new LocalEventHandler(), new TrackedHandler())
                .whenEvent(new Sentinel())
                .expectThat(fc -> assertEquals(List.of("tracked-sentinel"), SEEN));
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
