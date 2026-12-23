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
package io.fluxzero.sdk.modeling.explicithandler;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.spring.FluxzeroSpringConfig;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In a Spring application, which discovers the command and its handler by scanning, an explicit command handler takes
 * a command with an {@code @Apply} method over from automatic handling.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = ExplicitHandlerModelCommandSpringTest.Config.class)
class ExplicitHandlerModelCommandSpringTest {
    static final AtomicInteger applies = new AtomicInteger();
    static final AtomicInteger handles = new AtomicInteger();

    @Autowired
    Fluxzero fluxzero;

    @Test
    @Timeout(20)
    void scannedHandlerHandlesTheScannedCommandOnce() {
        assertEquals("done", fluxzero.commandGateway().sendAndWait(new MakeScanned("x")));
        // Both commands have the same consumer, which handles them in order: every handler has seen the first now.
        fluxzero.commandGateway().sendAndWait(new MakeAutomatic("y"));
        assertEquals("made", fluxzero.apply(fz -> Fluxzero.loadModel("y", Scanned.class).get().text()));
        assertEquals(1, handles.get());
        assertEquals(1, applies.get());
    }

    @Configuration
    @Import(FluxzeroSpringConfig.class)
    @ComponentScan
    static class Config {
        @Autowired
        void configure(FluxzeroBuilder builder) {
            builder.makeApplicationInstance(false);
        }
    }

    @Model
    public record Scanned(@EntityId String scannedId, String text) {
    }

    public record MakeScanned(String scannedId) {
        @Apply
        Scanned apply() {
            applies.incrementAndGet();
            return new Scanned(scannedId, "made");
        }
    }

    /** Has no handler of its own, so it is handled automatically. */
    public record MakeAutomatic(String scannedId) {
        @Apply
        Scanned apply() {
            return new Scanned(scannedId, "made");
        }
    }

    @Component
    public static class Applying {
        @HandleCommand
        String handle(MakeScanned command) {
            handles.incrementAndGet();
            Fluxzero.assertAndApply(command);
            return "done";
        }
    }
}
