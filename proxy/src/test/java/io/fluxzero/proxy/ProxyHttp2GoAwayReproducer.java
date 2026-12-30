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

package io.fluxzero.proxy;

import io.fluxzero.common.Registration;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.web.HttpVersion;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opt-in reproducer for JDK-8398571. Run in a fresh JVM with
 * {@code -Djdk.httpclient.HttpClient.log=frames:control,requests} and one of
 * {@code direct}, {@code heap}, {@code native} or {@code forward}. An affected JDK fails the recovery check.
 */
public final class ProxyHttp2GoAwayReproducer {
    public static void main(String[] args) {
        // This stand-alone process owns the SDK's shared platform worker pools on Java 21.
        try {
            run(args);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static void run(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected direct, heap, native or forward");
        }
        try (var race = new GoAwayRace()) {
            switch (args[0]) {
                case "direct", "heap" -> new ProxyHttp2HeaderLimitTest()
                        .smallHttp2ResponsesReuseBoundedBuffersAndRecoverAfterOversizedHeaders(args[0].equals("direct"));
                case "native", "forward" -> {
                    boolean nativeClient = args[0].equals("native");
                    checkGateway(nativeClient, false);
                    checkGateway(nativeClient, true);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
            race.verify();
        }
    }

    private static void checkGateway(boolean nativeClient, boolean http2) throws Exception {
        var builder = WebRequestSettings.builder().useNativeHttpClient(nativeClient)
                .timeout(Duration.ofSeconds(10)).maxRetries(0);
        if (http2) {
            builder.httpVersion(HttpVersion.HTTP_2);
        }
        var settings = builder.build();
        // Keep the caller's message log separate from the local origin's handlers.
        try (var origin = new HeaderBufferTestSupport(true, true);
             var caller = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                     .build(LocalClient.newInstance())) {
            var forwarder = nativeClient ? Registration.noOp() : ForwardProxyConsumer.start(caller.client());
            try {
                for (int size : new int[]{100, 17000, 100}) {
                    var request = WebRequest.get(origin.url("/buffer"))
                            .header("X-Header-Bytes", String.valueOf(size)).build();
                    var response = caller.webRequestGateway().sendAndWait(request, settings);
                    System.out.printf("%s header=%d status=%d%n", settings.getHttpVersion(), size, response.getStatus());
                    assertEquals(http2 && size == 17000 ? 502 : 200, response.getStatus());
                }
            } finally {
                forwarder.cancel();
            }
        }
    }

    // The JDK logs incoming frames before dispatch and requests after reservation, before registration.
    // Block only those two points. No extra HTTP request or control frame is sent.
    private static final class GoAwayRace extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger("jdk.httpclient.HttpClient");
        private final Level previousLevel = logger.getLevel();
        private final boolean useParents = logger.getUseParentHandlers();
        private final CountDownLatch reserved = new CountDownLatch(1);
        private final CompletableFuture<Thread> reader = new CompletableFuture<>();
        private volatile boolean reset;
        private volatile boolean observed;
        private volatile Exception failure;

        GoAwayRace() {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            String message = record.getMessage();
            if (message == null || failure != null) {
                return;
            }
            try {
                if (message.startsWith("FRAME: IN: RESET:")) {
                    reset = true;
                    System.out.println(message);
                } else if (message.startsWith("FRAME: IN: GOAWAY:") && !reader.isDone()) {
                    System.out.println(message);
                    if (!inMethod(Thread.currentThread(), "Http2Connection", "processFrame")) {
                        throw new IllegalStateException("Unexpected JDK frame logging point");
                    }
                    reader.complete(Thread.currentThread());
                    if (!reserved.await(2, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("No reservation during GOAWAY");
                    }
                } else if (reset && message.startsWith("REQUEST:")) {
                    reset = false;
                    awaitGoAway();
                } else if (observed && (message.startsWith("FRAME: OUT: HEADERS:")
                                        || message.startsWith("FRAME: IN: HEADERS:"))) {
                    System.out.println(message);
                }
            } catch (Exception e) {
                // A logging callback can run on a client worker. Surface failures on the calling thread.
                failure = e;
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void awaitGoAway() throws Exception {
            if (!inMethod(Thread.currentThread(), "Stream", "sendHeadersAsync")) {
                throw new IllegalStateException("Unexpected JDK request logging point");
            }
            reserved.countDown();
            Thread thread = reader.get(2, TimeUnit.SECONDS);
            long start = System.nanoTime();
            while (inMethod(thread, "Http2Connection", "processFrame")) {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(2)) {
                    throw new IllegalStateException("GOAWAY processing stalled");
                }
                Thread.onSpinWait();
            }
            observed = true;
            System.out.println("GOAWAY processed between reservation and request headers");
        }

        private boolean inMethod(Thread thread, String type, String method) {
            return Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                    frame.getClassName().equals("jdk.internal.net.http." + type)
                    && frame.getMethodName().equals(method));
        }

        void verify() throws Exception {
            if (failure != null) {
                throw failure;
            }
            assertTrue(observed, "Missing overlap. Check the JDK HTTP client logging option and logging points");
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(useParents);
        }
    }
}
