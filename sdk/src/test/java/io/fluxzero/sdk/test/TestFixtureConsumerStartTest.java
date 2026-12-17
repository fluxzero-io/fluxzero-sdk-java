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

import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In the asynchronous test fixture a consumer that is registered later starts at the beginning of the message log,
 * where a new consumer of an application starts at the current time. A consumer with its own
 * {@link Consumer#minIndex()} starts there, as it does in an application.
 */
class TestFixtureConsumerStartTest {
    // Index of 2030-01-01T00:00:00Z
    private static final long INDEX_2030 = 1_893_456_000_000L << 16;

    @Test
    void laterConsumerStartsAtTheBeginningOfTheLog() {
        assertEquals(List.of("before", "after"), eventsSeenBy(new Recorder(), true));
    }

    @Test
    void laterConsumerWithMinIndexSkipsOlderMessages() {
        assertEquals(List.of("after"), eventsSeenBy(new RecorderFrom2030(), true));
    }

    @Test
    void laterHandlerOfSynchronousFixtureReceivesNoEarlierMessages() {
        // The synchronous fixture hands a message to the handlers that exist when it is published
        assertEquals(List.of("after"), eventsSeenBy(new Recorder(), false));
    }

    private static List<String> eventsSeenBy(Recorder handler, boolean async) {
        TestFixture fixture = (async ? TestFixture.createAsync() : TestFixture.create())
                .atFixedTime(Instant.parse("2020-01-01T00:00:00Z"));
        fixture.givenEvents("before").givenTimeAdvancedTo(Instant.parse("2040-01-01T00:00:00Z"));
        fixture.registerHandlers(handler);
        fixture.whenEvent("after").expectThat(fc -> {});
        return handler.seen;
    }

    static class Recorder {
        final List<String> seen = new CopyOnWriteArrayList<>();

        @HandleEvent
        void handle(String event) {
            seen.add(event);
        }
    }

    @Consumer(name = "recorder-from-2030", minIndex = INDEX_2030)
    static class RecorderFrom2030 extends Recorder {
    }
}
