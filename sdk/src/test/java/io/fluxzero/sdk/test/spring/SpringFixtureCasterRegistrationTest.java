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

package io.fluxzero.sdk.test.spring;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {FluxzeroTestConfig.class, SpringFixtureCasterRegistrationTest.Config.class})
class SpringFixtureCasterRegistrationTest {
    private static final String GREET_TYPE = "io.fluxzero.sdk.test.spring.SpringFixtureCasterRegistrationTest$Greet";

    @Autowired
    TestFixture testFixture;
    @Autowired
    GreetingHandler handler;

    @Test
    void aBeanThatIsBothHandlerAndCasterCastsOnce() {
        testFixture.whenCommand("caster-greeting-revision-0.json").expectResult("hello old, upcasted");
        assertEquals(1, handler.upcasts.get());
    }

    @Configuration
    static class Config {
        @Bean
        GreetingHandler greetingHandler() {
            return new GreetingHandler();
        }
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
}
