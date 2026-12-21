/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.fluxzero.sdk.configuration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.fluxzero.sdk.configuration.ApplicationProperties.*;
import static io.fluxzero.sdk.configuration.WatchedPropertiesTest.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Temporarily enables DEBUG on the shared configuration logger")
class ConfigurationDiagnosticsTest {
    @Test
    void onlyFixtureStartupUsesDebug(@TempDir Path root) throws Exception {
        var file = Files.writeString(root.resolve("page.properties"), "size=10");
        var source = source("watch:" + file);
        var logger = (Logger) LoggerFactory.getLogger("io.fluxzero.diagnostics.configuration");
        var previous = logger.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            logger.setLevel(Level.DEBUG);
            var fixture = TestFixture.create(builder(source));
            var async = fixture.async();
            var spy = async.spy();
            try (var app = builder(source).build(LocalClient.newInstance())) {
                assertEquals(List.of(Level.DEBUG, Level.DEBUG, Level.DEBUG, Level.INFO),
                             logs.list.stream().map(ILoggingEvent::getLevel).toList());
                assertTrue(logs.list.stream().allMatch(e -> e.getMessage().equals("Configuration applied")));
                for (var instance : List.of(fixture.getFluxzero(), async.getFluxzero(), spy.getFluxzero(), app)) {
                    logs.list.clear();
                    instance.execute(f -> {
                        assertTrue(writeAndRefresh(file, "size=20"));
                        assertFalse(writeAndRefresh(file, "size=${missing}"));
                        assertEquals("20", getProperty("size"));
                        assertFalse(writeAndRefresh(file, "size=20"));
                        assertEquals(2, reloadMetrics().get(1).appliedRevision());
                    });
                    assertEquals(List.of("INFO Configuration applied", "WARN Configuration rejected",
                                         "INFO Configuration restored"),
                                 logs.list.stream().map(e -> e.getLevel() + " " + e.getMessage()).toList());
                }
            }
        } finally {
            logger.detachAppender(logs);
            logger.setLevel(previous);
            logs.stop();
        }
    }
}
