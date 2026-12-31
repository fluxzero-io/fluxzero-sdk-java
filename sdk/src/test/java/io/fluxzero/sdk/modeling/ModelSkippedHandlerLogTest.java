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
 */
package io.fluxzero.sdk.modeling;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A handler that is skipped because its required Model does not exist leaves one INFO line per message. */
class ModelSkippedHandlerLogTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(EntityParameterResolver.class);
    private final Thread owner = Thread.currentThread();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            if (Thread.currentThread() == owner) {
                super.append(event);
            }
        }
    };
    private Level previousLevel;

    @BeforeEach
    void capture() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
    }

    @Test
    void skippedEventHandlerIsLoggedOnceAtInfo() {
        TestFixture.create(new Handler()).whenEvent(new PaymentReceived("missing")).expectNoErrors();

        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.getFirst();
        assertEquals(Level.INFO, event.getLevel());
        String message = event.getFormattedMessage();
        assertTrue(message.contains("Handler.handle("), message);
        assertTrue(message.contains("event PaymentReceived"), message);
        assertTrue(message.contains("Order 'missing' does not exist"), message);
    }

    static class Handler {
        @HandleEvent void handle(PaymentReceived event, Order order) {}
        @HandleSchedule void handle(Remind schedule, Order order) {}
    }

    @Model record Order(@EntityId String orderId) {}
    record PaymentReceived(String orderId) {}
    record Remind(String orderId) {}
}
