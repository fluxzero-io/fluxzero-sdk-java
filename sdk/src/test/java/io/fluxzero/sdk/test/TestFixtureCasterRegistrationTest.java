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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TestFixtureCasterRegistrationTest {
    private static final String OLD_GREETING = "caster-greeting-revision-0.json";
    private static final String GREET_TYPE = "io.fluxzero.sdk.test.TestFixtureCasterRegistrationTest$Greet";

    @Test
    void castersOfAHandlerObjectAreRegisteredInTheSynchronousFixture() {
        TestFixture.create(new GreetingHandler())
                .whenCommand(OLD_GREETING).expectResult("hello old, upcasted");
    }

    @Test
    void castersOfAHandlerObjectAreRegisteredInTheAsynchronousFixture() {
        TestFixture.createAsync(new GreetingHandler())
                .whenCommand(OLD_GREETING).expectResult("hello old, upcasted");
    }

    @Test
    void castersOfLaterRegisteredHandlersAreRegistered() {
        TestFixture.create().registerHandlers(List.of(new GreetingHandler()))
                .whenUpcasting(OLD_GREETING).expectResult(new Greet("old", "upcasted"));
    }

    @Test
    void aCasterGivenAsHandlerAndAsCasterIsRegisteredOnce() {
        GreetingHandler handler = new GreetingHandler();
        TestFixture.create(handler).registerCasters(handler)
                .whenUpcasting(OLD_GREETING).expectResult(new Greet("old", "upcasted"));
        assertEquals(1, handler.upcasts.get());

        GreetingHandler first = new GreetingHandler();
        TestFixture.create().registerCasters(first).registerHandlers(new GreetingHandler())
                .whenUpcasting(OLD_GREETING).expectResult(new Greet("old", "upcasted"));
        assertEquals(1, first.upcasts.get());
    }

    @Test
    void castersOfAHandlerClassAreRegisteredWhenItCanBeInstantiated() {
        TestFixture.create(GreetingHandler.class)
                .whenUpcasting(OLD_GREETING).expectResult(new Greet("old", "upcasted"));
    }

    @Test
    void aHandlerClassWithoutDefaultConstructorKeepsWorkingWithoutItsCasters() {
        TestFixture.create(ConfiguredGreetingHandler.class)
                .whenUpcasting(OLD_GREETING).expectResult(new Greet("old", null));
    }

    @Test
    void aHandlerWithoutCasterMethodsLeavesOldDataUntouched() {
        TestFixture.create(new PlainHandler())
                .whenCommand(OLD_GREETING).expectResult("hello old, null");
    }

    @Revision(1)
    record Greet(String name, String origin) {
    }

    static class GreetingHandler {
        final AtomicInteger upcasts = new AtomicInteger();

        @HandleCommand
        String handle(Greet command) {
            return "hello %s, %s".formatted(command.name(), command.origin());
        }

        @Upcast(type = GREET_TYPE, revision = 0)
        ObjectNode addOrigin(ObjectNode greeting) {
            upcasts.incrementAndGet();
            return greeting.put("origin", "upcasted");
        }
    }

    static class ConfiguredGreetingHandler {
        ConfiguredGreetingHandler(String origin) {
        }

        @Upcast(type = GREET_TYPE, revision = 0)
        ObjectNode addOrigin(ObjectNode greeting) {
            return greeting.put("origin", "upcasted");
        }
    }

    static class PlainHandler {
        @HandleCommand
        String handle(Greet command) {
            return "hello %s, %s".formatted(command.name(), command.origin());
        }
    }
}
