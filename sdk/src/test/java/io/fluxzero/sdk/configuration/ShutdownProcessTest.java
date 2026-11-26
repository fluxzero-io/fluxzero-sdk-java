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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.Guarantee;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ShutdownProcessTest {
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualTerminationSignalReachesJvmHook(boolean exhaustBudget) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-cp", System.getProperty("java.class.path"), Probe.class.getName(),
                Boolean.toString(exhaustBudget), "local").redirectErrorStream(true).start();
        var lines = new LinkedBlockingQueue<String>();
        var transcript = new java.util.concurrent.CopyOnWriteArrayList<String>();
        Thread.ofVirtual().start(() -> {
            try (var reader = process.inputReader()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    transcript.add(line);
                    lines.add(line);
                }
            } catch (Exception error) {
                lines.add("IO_FAILURE:" + error);
            }
        });
        try {
            awaitLine("READY", lines, transcript);
            assertTrue(process.toHandle().destroy(), "The OS rejected SIGTERM");
            awaitLine("DRAINING", lines, transcript);
            if (!exhaustBudget) {
                var input = new PrintWriter(process.getOutputStream(), true);
                input.println("finish");
            }
            awaitLine("OUTCOME:" + (exhaustBudget ? "TIMED_OUT" : "COMPLETED"), lines, transcript);
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), () -> "JVM did not exit: " + transcript);
            if (!exhaustBudget) {
                assertTrue(transcript.contains("RESULT:dependency"), transcript::toString);
                assertTrue(transcript.contains("CLEANUP:committed"), transcript::toString);
            }
            assertFalse(transcript.contains("CLOSED_EARLY"), transcript::toString);
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
        }
    }

    private static void awaitLine(String expected, LinkedBlockingQueue<String> lines, List<String> transcript)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        String line;
        while ((line = lines.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) != null) {
            if (line.equals(expected)) { return; }
        }
        fail("Did not observe " + expected + ": " + transcript);
    }

    /** Separate JVM entrypoint, also reusable for explicit container/Runtime qualification. */
    public static class Probe {
        public static void main(String[] args) throws Exception {
            boolean exhaustBudget = args.length > 0 ? Boolean.parseBoolean(args[0])
                    : ApplicationProperties.getBooleanProperty("shutdown.probe.exhaustBudget", false);
            String runtimeUrl = args.length > 1 ? args[1] : ApplicationProperties.getProperty("shutdown.probe.runtimeUrl", null);
            if ("local".equals(runtimeUrl)) { runtimeUrl = null; }
            String namespace = args.length > 2 ? args[2] : ApplicationProperties.getProperty("shutdown.probe.namespace", "shutdown-proof");
            boolean http = ApplicationProperties.getBooleanProperty("shutdown.probe.http");
            boolean event = ApplicationProperties.getBooleanProperty("shutdown.probe.event");
            Client client = runtimeUrl != null ? WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                    .runtimeBaseUrl(runtimeUrl).name("shutdown-probe").namespace(namespace).build())
                    : LocalClient.newInstance(null);
            Fluxzero app = DefaultFluxzero.builder().shutdownTimeout(
                            exhaustBudget ? Duration.ofMillis(300) : ApplicationProperties.mapProperty(
                                    "shutdown.probe.timeout", Duration::parse, () -> Duration.ofSeconds(10)))
                    .disableKeepalive().disableScheduledCommandHandler().disableApplicationLifecycleMetrics()
                    .disableCacheEvictionMetrics().disableTrackingMetrics().build(client);
            var release = new CompletableFuture<Void>();
            var entered = new CountDownLatch(1);
            var committed = new AtomicBoolean();
            var handlers = new Object() {
                @HandleCommand
                @io.fluxzero.sdk.web.HandleGet("/shutdown-probe")
                CompletableFuture<String> handle(DeserializingMessage message) {
                    entered.countDown();
                    return release.thenApply(message.captureContext().wrap(ignoredResult -> {
                        String result = app.queryGateway().sendAndWait(1L);
                        app.keyValueStore().store("shutdown-proof", "committed", Guarantee.STORED).join();
                        committed.set(true);
                        return result;
                    }));
                }

                @LocalHandler @HandleQuery String handle(Long ignored) { return "dependency"; }

                @io.fluxzero.sdk.web.HandleGet("/shutdown-probe-ready") String ready() { return "ready"; }
            };
            app.registerHandlers(handlers);
            if (event) {
                @io.fluxzero.sdk.tracking.Consumer(name = "shutdown-process-event")
                class EventHandler {
                    @io.fluxzero.sdk.tracking.handling.HandleEvent
                    CompletableFuture<String> handle(DeserializingMessage message) { return handlers.handle(message); }
                }
                // Persist the fixture's start boundary before publishing; a new consumer can otherwise start later.
                client.getTrackingClient(io.fluxzero.common.MessageType.EVENT)
                        .resetPosition("shutdown-process-event", 0L).join();
                app.registerHandlers(new EventHandler());
            }
            app.beforeShutdown(() -> {
                if (!exhaustBudget && !committed.get()) { System.out.println("CLOSED_EARLY"); }
                System.out.println("CLEANUP:" + app.keyValueStore().<String>get("shutdown-proof"));
            });
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                var completion = app.shutdown();
                System.out.println("DRAINING");
                if (client instanceof WebSocketClient websocket) {
                    System.out.println("TRANSPORT_PREPARED:" + websocket.isShuttingDown());
                }
                System.out.println("OUTCOME:" + completion.toCompletableFuture().join().result());
            }, "shutdown-observer"));
            if (http) {
                System.out.println("STARTED");
            } else if (event) {
                app.eventGateway().publish(Guarantee.STORED, "accepted").join();
            } else {
                app.commandGateway().<String>send("accepted").whenComplete((result, error) ->
                        System.out.println(error == null ? "RESULT:" + result : "RESPONSE_FAILURE:" + error.getClass().getName()));
            }
            if (!entered.await(10, TimeUnit.SECONDS)) { throw new IllegalStateException("Handler did not start"); }
            System.out.println("READY");
            if ("finish".equals(new BufferedReader(new InputStreamReader(System.in)).readLine())) {
                release.complete(null);
            }
            new CountDownLatch(1).await();
        }
    }
}
