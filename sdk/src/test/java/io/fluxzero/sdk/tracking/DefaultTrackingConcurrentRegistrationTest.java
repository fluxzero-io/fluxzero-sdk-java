/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Registrations that share a consumer may come and go while that consumer dispatches a message. That must not affect
 * the messages which the other handlers receive.
 */
@Timeout(20)
class DefaultTrackingConcurrentRegistrationTest {

    private static final int LAST = 3;

    private final Fluxzero app = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
            .addConsumerConfiguration(ConsumerConfiguration.builder().name("shared").handlerFilter(h -> true).build(),
                                      MessageType.EVENT).build(LocalClient.newInstance());

    @AfterEach
    void tearDown() {
        app.close(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingTheCurrentHandlerDoesNotSkipTheNextOne(boolean fromHandler) throws Exception {
        Recorder first = new Recorder(), second = new Recorder(), third = new Recorder();
        Registration registration = app.registerHandlers(first);
        app.registerHandlers(second);
        app.registerHandlers(third);

        duringSecondEvent(first, fromHandler, registration::cancel);

        assertEquals(List.of(1, 2), first.events);
        assertEquals(List.of(1, 2, 3), second.awaitLast());
        assertEquals(List.of(1, 2, 3), third.awaitLast());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingEarlierHandlersDoesNotSkipLaterOnes(boolean fromHandler) throws Exception {
        Recorder first = new Recorder(), second = new Recorder(), current = new Recorder(),
                fourth = new Recorder(), fifth = new Recorder();
        Registration registration = app.registerHandlers(first, second);
        app.registerHandlers(current);
        app.registerHandlers(fourth, fifth);

        duringSecondEvent(current, fromHandler, registration::cancel);

        assertEquals(List.of(1, 2, 3), current.awaitLast());
        assertEquals(List.of(1, 2, 3), fourth.awaitLast());
        assertEquals(List.of(1, 2, 3), fifth.awaitLast());
        assertEquals(List.of(1, 2), first.events);
        assertEquals(List.of(1, 2), second.events);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removedLaterHandlerNoLongerReceivesTheCurrentMessage(boolean fromHandler) throws Exception {
        Recorder first = new Recorder(), removed = new Recorder(), third = new Recorder();
        app.registerHandlers(first);
        Registration registration = app.registerHandlers(removed);
        app.registerHandlers(third);

        duringSecondEvent(first, fromHandler, registration::cancel);

        assertEquals(List.of(1, 2, 3), third.awaitLast());
        assertEquals(List.of(1, 2, 3), first.events);
        assertEquals(List.of(1), removed.events);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerAddedDuringAMessageStillReceivesIt(boolean fromHandler) throws Exception {
        Recorder first = new Recorder(), second = new Recorder(), added = new Recorder();
        Registration registration = app.registerHandlers(first);
        app.registerHandlers(second);

        duringSecondEvent(first, fromHandler, () -> {
            registration.cancel();
            app.registerHandlers(added);
        });

        assertEquals(List.of(2, 3), added.awaitLast());
        assertEquals(List.of(1, 2, 3), second.events);
        assertEquals(List.of(1, 2), first.events);
    }

    @Test
    void sameHandlerInTwoRegistrationsKeepsItsRemainingOccurrence() throws Exception {
        Recorder repeated = new Recorder(), second = new Recorder();
        Registration registration = app.registerHandlers(repeated);
        app.registerHandlers(second);
        app.registerHandlers(repeated);

        duringSecondEvent(repeated, true, registration::cancel);

        assertEquals(List.of(1, 2, 3), second.awaitLast());
        repeated.awaitLast();
        assertEquals(List.of(1, 1, 2, 2, 3), repeated.events);
    }

    /** Runs the change while the given handler is handling the second event, and then publishes a last event. */
    private void duringSecondEvent(Recorder handler, boolean fromHandler, Runnable change) throws Exception {
        CountDownLatch started = new CountDownLatch(1), changed = new CountDownLatch(1);
        handler.onSecondEvent = () -> {
            if (fromHandler) {
                change.run();
                changed.countDown();
            }
            started.countDown();
            assertTrue(changed.await(5, TimeUnit.SECONDS));
        };
        publish(1);
        publish(2);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        if (!fromHandler) {
            change.run();
            changed.countDown();
        }
        publish(LAST);
    }

    private void publish(Integer event) throws Exception {
        app.eventGateway().publish(Guarantee.STORED, event).get(5, TimeUnit.SECONDS);
    }

    private interface Action {
        void run() throws Exception;
    }

    private static class Recorder {
        final List<Integer> events = new CopyOnWriteArrayList<>();
        final CountDownLatch last = new CountDownLatch(1);
        volatile Action onSecondEvent;

        @HandleEvent
        void handle(Integer event) throws Exception {
            events.add(event);
            Action action = onSecondEvent;
            if (event == 2 && action != null) {
                onSecondEvent = null;
                action.run();
            }
            if (event == LAST) {
                last.countDown();
            }
        }

        List<Integer> awaitLast() throws InterruptedException {
            assertTrue(last.await(5, TimeUnit.SECONDS), () -> "Last event is missing: " + events);
            return events;
        }
    }
}
