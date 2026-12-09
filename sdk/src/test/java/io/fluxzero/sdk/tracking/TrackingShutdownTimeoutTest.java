/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.TestTask;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackingShutdownTimeoutTest {
    /** The wait that cancelling a single registration gets. */
    private static final Duration FIXED_WAIT = Duration.ofSeconds(1);

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shutdownLetsARunningBatchFinishBeyondOneSecond(boolean configured) throws Exception {
        BlockingHandler handler = new BlockingHandler();
        Fluxzero fluxzero = configured ? fluxzero("30000") : DefaultFluxzero.builder().build(LocalClient.newInstance());
        fluxzero.registerHandlers(handler);
        fluxzero.eventGateway().publish("first");
        handler.awaitStarted();

        try (var close = new TestTask(fluxzero.tracking(MessageType.EVENT)::close, handler::release)) {
            close.awaitBlockedIn(DefaultTracker.class, "awaitCancellation", Duration.ofSeconds(1));
            // Cancelling a single registration waits one second, so shutdown must outlast that to show its budget.
            Thread.sleep(FIXED_WAIT.plusMillis(300).toMillis());
            close.awaitBlockedIn(DefaultTracker.class, "awaitCancellation", Duration.ofSeconds(1));
            assertEquals(List.of(), handler.completed);

            handler.release();
            close.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(List.of("first"), handler.completed);
        } finally {
            fluxzero.close(true);
        }
    }

    @Test
    void zeroTimeoutDoesNotWaitForARunningBatch() throws Exception {
        BlockingHandler handler = new BlockingHandler();
        Fluxzero fluxzero = fluxzero("0");
        fluxzero.registerHandlers(handler);
        fluxzero.eventGateway().publish("first");
        handler.awaitStarted();
        try {
            long start = System.nanoTime();
            fluxzero.close(true);
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(FIXED_WAIT) < 0,
                       "Closing waited as long as the fixed wait although the timeout is zero");
            assertEquals(List.of(), handler.completed);
        } finally {
            handler.release();
        }
    }

    @Test
    void consumersShareOneBudget() throws Exception {
        BlockingHandler first = new BlockingHandler();
        OtherBlockingHandler second = new OtherBlockingHandler();
        ThirdBlockingHandler third = new ThirdBlockingHandler();
        Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(
                        Map.of(DefaultTracking.SHUTDOWN_TIMEOUT_PROPERTY, "400")))
                .addConsumerConfiguration(consumer("first", BlockingHandler.class), MessageType.EVENT)
                .addConsumerConfiguration(consumer("second", OtherBlockingHandler.class), MessageType.EVENT)
                .addConsumerConfiguration(consumer("third", ThirdBlockingHandler.class), MessageType.EVENT)
                .build(LocalClient.newInstance());
        fluxzero.registerHandlers(first, second, third);
        fluxzero.eventGateway().publish("first");
        first.awaitStarted();
        second.awaitStarted();
        third.awaitStarted();
        try {
            long start = System.nanoTime();
            fluxzero.close(true);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            // Three consumers that each waited 400 ms in turn would need at least 1200 ms.
            assertTrue(elapsed.compareTo(Duration.ofMillis(1000)) < 0, "Closing took " + elapsed);
        } finally {
            first.release();
            second.release();
            third.release();
        }
    }

    @Test
    void negativeTimeoutIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> fluxzero("-1"));
    }

    private static Fluxzero fluxzero(String timeoutMillis) {
        return DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(
                        Map.of(DefaultTracking.SHUTDOWN_TIMEOUT_PROPERTY, timeoutMillis)))
                .build(LocalClient.newInstance());
    }

    private static ConsumerConfiguration consumer(String name, Class<?> handlerType) {
        return ConsumerConfiguration.builder().name(name).handlerFilter(handler -> handler.getClass() == handlerType).build();
    }

    private static class BlockingHandler {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        final List<String> completed = new CopyOnWriteArrayList<>();

        void awaitStarted() throws InterruptedException {
            assertTrue(started.await(5, TimeUnit.SECONDS));
        }

        void release() {
            release.countDown();
        }

        @HandleEvent
        void handle(String event) throws InterruptedException {
            started.countDown();
            assertTrue(release.await(30, TimeUnit.SECONDS));
            completed.add(event);
        }
    }

    private static class OtherBlockingHandler extends BlockingHandler {
    }

    private static class ThirdBlockingHandler extends BlockingHandler {
    }
}
