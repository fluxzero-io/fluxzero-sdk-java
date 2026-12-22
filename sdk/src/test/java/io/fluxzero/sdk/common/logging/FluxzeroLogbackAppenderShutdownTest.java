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
package io.fluxzero.sdk.common.logging;

import ch.qos.logback.classic.Logger;
import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FluxzeroLogbackAppenderShutdownTest {

    @Test
    void synchronousPublicationLeavesTheAppenderAvailableToTheConnectionCallback() {
        var logger = (Logger) LoggerFactory.getLogger(getClass().getName() + ".publication");
        var additive = logger.isAdditive();
        var appender = new FluxzeroLogbackAppender(false) {};
        appender.start();
        logger.setAdditive(false);
        logger.addAppender(appender);
        try (var app = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                .build(LocalClient.newInstance())) {
            List<Boolean> locks = new CopyOnWriteArrayList<>();
            // A WebSocket opening the ERROR channel logs on another thread before the first append returns.
            app.client().getGatewayClient(MessageType.ERROR).registerMonitor(
                    messages -> locks.add(Thread.holdsLock(appender)));
            app.execute(fc -> logger.error("first report"));
            assertEquals(List.of(false), locks);
        } finally {
            logger.detachAppender(appender);
            logger.setAdditive(additive);
            appender.stop();
        }
    }

    @Test
    void stopsReportingWhenFluxzeroStartsShuttingDown() {
        Logger logger = (Logger) LoggerFactory.getLogger(FluxzeroLogbackAppenderShutdownTest.class.getName() + ".probe");
        logger.setAdditive(false);
        var appender = new FluxzeroLogbackAppender(false) {};
        appender.start();
        logger.addAppender(appender);
        Fluxzero fluxzero = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                .build(LocalClient.newInstance());
        List<String> reported = new CopyOnWriteArrayList<>();
        try {
            fluxzero.client().getGatewayClient(MessageType.ERROR).registerMonitor(messages -> messages.forEach(
                    m -> reported.add(m.getMetadata().get("message"))));

            fluxzero.execute(fc -> logger.warn("while running"));
            assertEquals(List.of("while running"), reported);

            // Registered after the appender's own task, so it runs once reporting has stopped.
            fluxzero.beforeShutdown(() -> fluxzero.execute(fc -> logger.warn("while shutting down")));
            fluxzero.close();
            fluxzero.execute(fc -> logger.warn("after shutdown"));

            assertEquals(List.of("while running"), reported);
        } finally {
            fluxzero.close();
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
