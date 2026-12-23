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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A command with an {@code @Apply} method and an explicit command handler is handled by that handler only.
 */
class ExplicitHandlerModelCommandTest {
    static final AtomicInteger applies = new AtomicInteger();
    static final AtomicInteger handles = new AtomicInteger();

    @BeforeEach
    void reset() {
        applies.set(0);
        handles.set(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerThatAppliesTheCommandAppliesItOnce(boolean async) {
        fixture(async, new Applying()).whenCommand(new MakeThing("x"))
                .expectResult("done").expectNoErrors()
                .expectThat(fz -> assertEquals("made", Fluxzero.loadModel("x", Thing.class).get().text()));
        assertEquals(1, handles.get());
        assertEquals(1, applies.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerThatDoesNotApplyLeavesTheModelAlone(boolean async) {
        fixture(async, new Idle()).whenCommand(new MakeThing("x"))
                .expectResult("idle").expectNoErrors()
                .expectThat(fz -> assertNull(Fluxzero.loadModel("x", Thing.class).get()));
        assertEquals(1, handles.get());
        assertEquals(0, applies.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void passiveHandlerLeavesAutomaticHandlingInPlace(boolean async) {
        fixture(async, new Watching()).whenCommand(new MakeThing("x"))
                .expectNoErrors()
                .expectThat(fz -> assertEquals("made", Fluxzero.loadModel("x", Thing.class).get().text()));
        assertEquals(1, applies.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerOfAnotherCommandLeavesAutomaticHandlingInPlace(boolean async) {
        fixture(async, new Other()).whenCommand(new MakeThing("x"))
                .expectNoErrors()
                .expectThat(fz -> assertEquals("made", Fluxzero.loadModel("x", Thing.class).get().text()));
        assertEquals(0, handles.get());
        assertEquals(1, applies.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingLocalHandlerAppliesTheCommandOnceWhenAutomaticHandlingIsDisabled(boolean async) {
        // A local handler does not reserve a command for tracking, so its logged copy would be handled automatically.
        fixture(async, new LocalLogging()).registerHandlers(MakeThingExplicitly.class)
                .whenCommand(new MakeThingExplicitly("x"))
                .expectResult("done").expectNoErrors()
                .expectThat(fz -> assertEquals("made", Fluxzero.loadModel("x", Thing.class).get().text()));
        assertEquals(1, handles.get());
        assertEquals(1, applies.get());
    }

    @Test
    @Timeout(20)
    void trackedApplicationHandlesTheCommandOnce() {
        Fluxzero fluxzero = DefaultFluxzero.builder().build(LocalClient.newInstance());
        try {
            fluxzero.registerHandlers(new Applying(), MakeThing.class, new Marker());
            assertEquals("done", fluxzero.commandGateway().sendAndWait(new MakeThing("x")));
            // The consumer handles its commands in order: after this one every handler has seen the first.
            assertEquals("seen", fluxzero.commandGateway().sendAndWait(new Sentinel()));
            assertEquals(1, handles.get());
            assertEquals(1, applies.get());
        } finally {
            fluxzero.close();
        }
    }

    @Test
    @Timeout(20)
    void automaticHandlingReturnsWhenTheHandlerIsRemoved() {
        Fluxzero fluxzero = DefaultFluxzero.builder().build(LocalClient.newInstance());
        try {
            fluxzero.registerHandlers(MakeThing.class);
            fluxzero.registerHandlers(new Idle()).cancel();
            fluxzero.commandGateway().sendAndWait(new MakeThing("x"));
            assertEquals(0, handles.get());
            assertEquals(1, applies.get());
        } finally {
            fluxzero.close();
        }
    }

    private static TestFixture fixture(boolean async, Object handler) {
        return async ? TestFixture.createAsync(handler) : TestFixture.create(handler);
    }

    @Model
    record Thing(@EntityId String thingId, String text) {
    }

    record MakeThing(String thingId) {
        @Apply
        Thing apply() {
            applies.incrementAndGet();
            return new Thing(thingId, "made");
        }
    }

    record MakeThingExplicitly(String thingId) {
        @Apply(automaticHandling = AutomaticModelHandling.DISABLED)
        Thing apply() {
            applies.incrementAndGet();
            return new Thing(thingId, "made");
        }
    }

    static class LocalLogging {
        @LocalHandler(logMessage = true)
        @HandleCommand
        String handle(MakeThingExplicitly command) {
            handles.incrementAndGet();
            Fluxzero.assertAndApply(command);
            return "done";
        }
    }

    static class Applying {
        @HandleCommand
        String handle(MakeThing command) {
            handles.incrementAndGet();
            Fluxzero.assertAndApply(command);
            return "done";
        }
    }

    static class Idle {
        @HandleCommand
        String handle(MakeThing command) {
            handles.incrementAndGet();
            return "idle";
        }
    }

    static class Watching {
        @HandleCommand(passive = true)
        void handle(MakeThing command) {
            handles.incrementAndGet();
        }
    }

    record OtherCommand() {
    }

    record Sentinel() {
    }

    static class Marker {
        @HandleCommand
        String handle(Sentinel command) {
            return "seen";
        }
    }

    static class Other {
        @HandleCommand
        String handle(OtherCommand command) {
            handles.incrementAndGet();
            return "other";
        }
    }
}
