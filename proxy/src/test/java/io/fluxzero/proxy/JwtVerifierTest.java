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

package io.fluxzero.proxy;

import com.sun.net.httpserver.HttpServer;
import io.fluxzero.common.DelegatingClock;
import io.fluxzero.proxy.JwtVerifier.KeysUnavailableException;
import io.fluxzero.sdk.Fluxzero;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

@Timeout(60)
class JwtVerifierTest {
    /** Longer than the test timeout, so that a test using it can never pass because a fetch timed out. */
    private static final Duration NO_FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");

    private final DelegatingClock clock = new DelegatingClock();
    private final Fluxzero fluxzero = mock(Fluxzero.class, CALLS_REAL_METHODS);
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final JwksEndpoint endpoint = new JwksEndpoint();

    @BeforeEach
    void setUp() {
        doReturn(clock).when(fluxzero).clock();
        setTime(Duration.ZERO);
    }

    @AfterEach
    void tearDown() {
        endpoint.close();
        executor.shutdownNow();
    }

    @Test
    void cachedKeyStaysUsableWhileRefreshIsRunning() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        PublicKey cached = resolve(verifier, "k");

        setTime(Duration.ofMinutes(16));
        endpoint.stall();
        FutureTask<PublicKey> refresher = resolveAsync(verifier, "k");
        endpoint.awaitStalledRequest();

        // beyond the rate limit, so this caller is due for a refresh as well
        setTime(Duration.ofMinutes(18));
        assertEquals(cached, resolveAsync(verifier, "k").get(30, SECONDS));
        assertFalse(refresher.isDone());
        assertEquals(2, endpoint.requests());

        endpoint.resume();
        assertEquals(cached, refresher.get());
    }

    @Test
    void callerWithoutCachedKeyWaitsForRunningRefresh() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        endpoint.stall();
        FutureTask<PublicKey> refresher = resolveAsync(verifier, "k");
        endpoint.awaitStalledRequest();

        setTime(Duration.ofMinutes(2));
        FutureTask<PublicKey> waiting = new FutureTask<>(() -> resolve(verifier, "k"));
        Thread waitingThread = Thread.ofPlatform().start(waiting);
        while (waitingThread.getState() != Thread.State.WAITING && waitingThread.getState() != Thread.State.BLOCKED
               && waitingThread.isAlive()) {
            Thread.onSpinWait();
        }
        endpoint.resume();

        assertEquals(refresher.get(), waiting.get());
        assertEquals(1, endpoint.requests());
    }

    @Test
    void runningFirstFetchSaysNothingAboutTheKey() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        endpoint.stall();
        FutureTask<PublicKey> refresher = resolveAsync(verifier, "k");
        endpoint.awaitStalledRequest();

        // does not wait, as any request can carry a token with an unknown key
        assertThrows(KeysUnavailableException.class, () -> resolve(verifier, "k"));
        assertFalse(refresher.isDone());

        endpoint.resume();
        assertEquals(refresher.get(), resolve(verifier, "k"));
        assertEquals(1, endpoint.requests());
    }

    @Test
    void failedFirstFetchSaysNothingAboutTheKey() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        endpoint.respond(503, "unavailable");
        assertThrows(IOException.class, () -> resolve(verifier, "k"));
        assertThrows(KeysUnavailableException.class, () -> resolve(verifier, "k"));
        assertEquals(1, endpoint.requests());

        endpoint.respond(200, jwks("k"));
        setTime(Duration.ofMinutes(1));
        assertNotNull(resolve(verifier, "k"));
        assertEquals("Unknown kid", assertThrows(SecurityException.class, () -> resolve(verifier, "other")).getMessage());
        assertEquals(2, endpoint.requests());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{"})
    void fetchIsAbortedWhenEndpointDoesNotCompleteItsResponse(String partialResponse) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            CompletableFuture<Void> connectionClosed = new CompletableFuture<>();
            executor.execute(() -> {
                try (var socket = server.accept()) {
                    var in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                                                                      StandardCharsets.US_ASCII));
                    String header;
                    do {
                        header = in.readLine();
                    } while (header != null && !header.isEmpty());
                    socket.getOutputStream().write(partialResponse.getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    try {
                        assertEquals(-1, in.read());
                    } catch (IOException ignored) {
                        // a reset also means that the client gave up on the connection
                    }
                    connectionClosed.complete(null);
                } catch (Throwable e) {
                    connectionClosed.completeExceptionally(e);
                }
            });
            JwtVerifier verifier = verifier("http://127.0.0.1:%s/jwks".formatted(server.getLocalPort()),
                                            Duration.ofSeconds(1));

            assertThrows(HttpTimeoutException.class, () -> resolve(verifier, "k"));
            connectionClosed.get();
        }
    }

    @Test
    void failedRefreshKeepsCachedKeyAndIsRetriedAfterRateLimit() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        PublicKey cached = resolve(verifier, "k");

        endpoint.respond(503, "unavailable");
        setTime(Duration.ofMinutes(16));
        assertEquals(cached, resolve(verifier, "k"));
        assertEquals(cached, resolve(verifier, "k"));
        assertEquals(2, endpoint.requests());

        setTime(Duration.ofMinutes(17));
        assertEquals(cached, resolve(verifier, "k"));
        assertEquals(3, endpoint.requests());

        // the first successful refresh after the outage removes the key
        endpoint.respond(200, jwks("rotated"));
        setTime(Duration.ofMinutes(18));
        assertEquals("Unknown kid", assertThrows(SecurityException.class, () -> resolve(verifier, "k")).getMessage());
        assertNotNull(resolve(verifier, "rotated"));
        assertEquals(4, endpoint.requests());
    }

    @Test
    void cachedKeyIsRejectedOnceRefreshesFailedForMaximumKeyAge() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        PublicKey cached = resolve(verifier, "k");

        endpoint.respond(503, "unavailable");
        setTime(Duration.ofHours(24).minusMillis(1));
        assertEquals(cached, resolve(verifier, "k"));

        // still rate limited, but the keys are now too old
        setTime(Duration.ofHours(24));
        assertThrows(KeysUnavailableException.class, () -> resolve(verifier, "k"));
        assertEquals(2, endpoint.requests());

        setTime(Duration.ofHours(24).plusMinutes(2));
        assertThrows(IOException.class, () -> resolve(verifier, "k"));
        assertEquals(3, endpoint.requests());

        endpoint.respond(200, jwks("k"));
        setTime(Duration.ofHours(24).plusMinutes(4));
        assertEquals(cached, resolve(verifier, "k"));
    }

    @Test
    void unknownKeyTriggersRateLimitedRefresh() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        resolve(verifier, "k");

        endpoint.respond(200, jwks("rotated"));
        setTime(Duration.ofSeconds(59));
        assertThrows(SecurityException.class, () -> resolve(verifier, "rotated"));
        assertEquals(1, endpoint.requests());

        setTime(Duration.ofSeconds(60));
        assertNotNull(resolve(verifier, "rotated"));
        assertEquals(2, endpoint.requests());

        endpoint.respond(503, "unavailable");
        setTime(Duration.ofMinutes(3));
        assertThrows(IOException.class, () -> resolve(verifier, "unknown"));
        assertNotNull(resolve(verifier, "rotated"));

        setTime(Duration.ofMinutes(20));
        assertThrows(IOException.class, () -> resolve(verifier, "unknown"));
    }

    @Test
    void interruptedRefreshIsNotMistakenForFailedRefresh() throws Exception {
        JwtVerifier verifier = verifier(endpoint.url(), NO_FETCH_TIMEOUT);
        resolve(verifier, "k");

        setTime(Duration.ofMinutes(16));
        endpoint.stall();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread refresher = Thread.ofPlatform().start(() -> {
            try {
                resolve(verifier, "k");
                failure.complete(null);
            } catch (Throwable e) {
                failure.complete(e);
            }
        });
        endpoint.awaitStalledRequest();
        refresher.interrupt();

        assertInstanceOf(InterruptedException.class, failure.get());
    }

    private static JwtVerifier verifier(String url, Duration fetchTimeout) {
        return new JwtVerifier(url, Clock.systemUTC(), fetchTimeout);
    }

    private static String jwks(String kid) {
        return TestJwtUtil.create("test", kid).getValue();
    }

    private void setTime(Duration sinceStart) {
        clock.setDelegate(Clock.fixed(START.plus(sinceStart), ZoneOffset.UTC));
    }

    private PublicKey resolve(JwtVerifier verifier, String kid) throws Exception {
        return fluxzero.apply(fc -> verifier.resolveKey(kid));
    }

    private FutureTask<PublicKey> resolveAsync(JwtVerifier verifier, String kid) {
        FutureTask<PublicKey> task = new FutureTask<>(() -> resolve(verifier, kid));
        executor.execute(task);
        return task;
    }

    private static class JwksEndpoint implements AutoCloseable {
        private final AtomicInteger requests = new AtomicInteger();
        private final Semaphore stalledRequests = new Semaphore(0);
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final HttpServer server;
        private volatile CountDownLatch gate = new CountDownLatch(0);
        private volatile int status = 200;
        private volatile String body = jwks("k");

        JwksEndpoint() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            server.setExecutor(executor);
            server.createContext("/jwks", exchange -> {
                requests.incrementAndGet();
                CountDownLatch gate = this.gate;
                if (gate.getCount() > 0) {
                    stalledRequests.release();
                }
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    exchange.close();
                    return;
                }
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:%s/jwks".formatted(server.getAddress().getPort());
        }

        int requests() {
            return requests.get();
        }

        void respond(int status, String body) {
            this.status = status;
            this.body = body;
        }

        void stall() {
            gate = new CountDownLatch(1);
        }

        void resume() {
            gate.countDown();
        }

        void awaitStalledRequest() throws InterruptedException {
            stalledRequests.acquire();
        }

        @Override
        public void close() {
            resume();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
