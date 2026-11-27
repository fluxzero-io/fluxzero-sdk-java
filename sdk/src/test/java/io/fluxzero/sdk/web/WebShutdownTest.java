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

package io.fluxzero.sdk.web;

import com.sun.net.httpserver.HttpServer;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.GenericGateway;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebShutdownTest {
    private static final WebRequestSettings NATIVE = WebRequestSettings.builder().useNativeHttpClient(true).build();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeRequestsRetainTheirTransportAndFenceNewRoots(boolean namespaced) throws Exception {
        try (var server = new BlockingServer(200)) {
            var app = builder().build(LocalClient.newInstance(null));
            try {
                var gateway = namespaced ? app.webRequestGateway().forNamespace("other") : app.webRequestGateway();
                var response = gateway.send(WebRequest.get(server.url()).build(), NATIVE);
                assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                assertEquals(1, app.shutdownStatus().pendingActivities());
                var stopping = app.shutdown().toCompletableFuture();
                assertThrows(IllegalStateException.class,
                             () -> gateway.send(WebRequest.get(server.url()).build(), NATIVE));
                assertFalse(stopping.isDone());
                server.release.complete(null);
                assertEquals("complete", new String(response.get(5, TimeUnit.SECONDS).<byte[]>getPayload(), UTF_8));
                assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
            } finally {
                server.release.complete(null);
                app.close(true);
            }
        }
    }

    @Test
    void acceptedHandlerCanStartNativeFollowupAfterDrainBegins() throws Exception {
        try (var server = new BlockingServer(200)) {
            var app = builder().build(LocalClient.newInstance(null));
            var release = new CompletableFuture<Void>();
            var entered = new CountDownLatch(1);
            app.registerHandlers(new Object() {
                @LocalHandler @HandleCommand
                CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                    entered.countDown();
                    return release.thenCompose(message.captureContext().wrap(value -> app.webRequestGateway()
                            .send(WebRequest.get(server.url()).build(), NATIVE)))
                            .thenApply(response -> new String(response.<byte[]>getPayload(), UTF_8));
                }
            });
            try {
                var result = app.commandGateway().<String>send("accepted");
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var stopping = app.shutdown().toCompletableFuture();
                release.complete(null);
                assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                assertFalse(stopping.isDone());
                server.release.complete(null);
                assertEquals("complete", result.get(5, TimeUnit.SECONDS));
                assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
            } finally {
                release.complete(null);
                server.release.complete(null);
                app.close(true);
            }
        }
    }

    @Test
    void interruptingASynchronousNativeCallerDoesNotForgetItsRequest() throws Exception {
        try (var server = new BlockingServer(200)) {
            var app = builder().build(LocalClient.newInstance(null));
            var callerResult = new CompletableFuture<Throwable>();
            Thread caller = Thread.ofVirtual().start(() -> {
                try {
                    app.webRequestGateway().sendAndWait(WebRequest.get(server.url()).build(), NATIVE);
                    callerResult.complete(null);
                } catch (Throwable error) {
                    callerResult.complete(error);
                }
            });
            try {
                assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                caller.interrupt();
                assertInstanceOf(GatewayException.class, callerResult.get(5, TimeUnit.SECONDS));
                assertEquals(1, app.shutdownStatus().pendingActivities(), "The HTTP request itself still runs");
                var stopping = app.shutdown().toCompletableFuture();
                assertFalse(stopping.isDone());
                server.release.complete(null);
                assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
            } finally {
                server.release.complete(null);
                caller.join(Duration.ofSeconds(5));
                app.close(true);
            }
        }
    }

    @Test
    void aBoundedDelegateReplacementRetainsBothDispatchFences() throws Exception {
        try (var server = new BlockingServer(200)) {
            var app = builder().build(LocalClient.newInstance(null));
            var otherApp = builder().build(LocalClient.newInstance(null));
            var original = (DefaultWebRequestGateway) app.webRequestGateway();
            GenericGateway delegate = app.customGateway("replacement");
            var gateway = original.withDelegate(delegate);
            try {
                assertSame(gateway, gateway.withDelegate(delegate));
                assertThrows(IllegalStateException.class, () -> original.withDelegate(mock(GenericGateway.class)));
                assertThrows(IllegalStateException.class,
                             () -> original.withDelegate(otherApp.customGateway("replacement")));
                var response = gateway.send(WebRequest.get(server.url()).build(), NATIVE);
                assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                var stopping = app.shutdown().toCompletableFuture();
                assertThrows(IllegalStateException.class,
                             () -> gateway.send(WebRequest.get("/proxy").build()));
                assertThrows(IllegalStateException.class,
                             () -> gateway.send(WebRequest.get(server.url()).build(), NATIVE));
                server.release.complete(null);
                assertEquals(200, response.get(5, TimeUnit.SECONDS).getStatus());
                assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
            } finally {
                server.release.complete(null);
                gateway.close();
                app.close(true);
                otherApp.close(true);
            }
        }
    }

    @Test
    void repeatedRawDelegateReplacementPreservesTheNativeClientOwner() {
        var app = builder().build(LocalClient.newInstance(null));
        var unbounded = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                .disableKeepalive().build(LocalClient.newInstance(null));
        GenericGateway raw = unbounded.customGateway("raw");
        var replacement = ((DefaultWebRequestGateway) app.webRequestGateway()).withDelegate(raw);
        try {
            assertSame(replacement, replacement.withDelegate(raw));
            var namespaced = replacement.forNamespace("other");
            assertSame(namespaced, namespaced.withDelegate(raw.forNamespace("other")));
        } finally {
            replacement.close();
            app.close(true);
            unbounded.close(true);
        }
    }

    @Test
    void proxyResponseCorrelationRemainsAvailableDuringOutgoingDrain() throws Exception {
        var client = LocalClient.newInstance(null);
        var receiver = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                .disableKeepalive().disableScheduledCommandHandler().disableApplicationLifecycleMetrics()
                .disableCacheEvictionMetrics().disableTrackingMetrics().build(client);
        var caller = builder().build(client);
        var release = new CompletableFuture<WebResponse>();
        var entered = new CountDownLatch(1);
        receiver.registerHandlers(new Object() {
            @HandleGet("/proxy-call") CompletableFuture<WebResponse> handle() {
                entered.countDown();
                return release;
            }
        });
        try {
            var response = caller.webRequestGateway().send(WebRequest.get("/proxy-call").build());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = caller.shutdown().toCompletableFuture();
            assertThrows(IllegalStateException.class,
                         () -> caller.webRequestGateway().send(WebRequest.get("/proxy-call").build()));
            assertFalse(stopping.isDone());
            release.complete(WebResponse.builder().status(200).payload("complete".getBytes(UTF_8)).build());
            assertEquals("complete", new String(response.get(5, TimeUnit.SECONDS).<byte[]>getPayload(), UTF_8));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            release.complete(WebResponse.builder().status(200).build());
            caller.close(true);
            receiver.close(true);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "businessError", "publicationFailure", "ignored404"})
    void forwardingRetainsHttpHandlingAndResponsePublication(String scenario) throws Exception {
        try (var server = new BlockingServer(scenario.equals("businessError") ? 500
                                                    : scenario.equals("ignored404") ? 404 : 200)) {
            LocalClient client = spy(LocalClient.newInstance(null));
            TrackingClient tracking = spy(client.getTrackingClient(MessageType.WEBREQUEST));
            GatewayClient responses = mock(GatewayClient.class);
            doReturn(client).when(client).forNamespace(any());
            doReturn(tracking).when(client).getTrackingClient(MessageType.WEBREQUEST, null);
            doReturn(responses).when(client).getGatewayClient(MessageType.WEBRESPONSE, null);
            var dispatchedBatch = new AtomicBoolean();
            var nextRead = new CountDownLatch(1);
            doAnswer(invocation -> {
                if (dispatchedBatch.get()) { nextRead.countDown(); }
                MessageBatch batch = (MessageBatch) invocation.callRealMethod();
                if (!batch.getMessages().isEmpty()) { dispatchedBatch.set(true); }
                return batch;
            }).when(tracking).readAndWait(anyString(), any(), any());
            var publication = new CompletableFuture<Void>();
            var published = new CountDownLatch(1);
            var reply = new AtomicReference<SerializedMessage>();
            when(responses.append(any(), any(SerializedMessage.class))).thenAnswer(invocation -> {
                reply.set(invocation.getArgument(1));
                published.countDown();
                return publication;
            });
            var app = builder().forwardWebRequestsToLocalServer(server.server.getAddress().getPort()).build(client);
            try {
                SerializedMessage request = WebRequest.get("/").build().serialize(new JacksonSerializer());
                request.setSource("caller");
                request.setRequestId(42);
                client.getGatewayClient(MessageType.WEBREQUEST).append(Guarantee.STORED, request).join();
                assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                assertTrue(nextRead.await(5, TimeUnit.SECONDS), "The tracker must finish dispatching its batch");
                assertEquals(1, app.shutdownStatus().pendingActivities(), "Forwarded HTTP still belongs to its batch");
                var stopping = app.shutdown().toCompletableFuture();
                assertFalse(stopping.isDone());
                server.release.complete(null);
                if (scenario.equals("ignored404")) {
                    assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
                    verifyNoInteractions(responses);
                    return;
                }
                assertTrue(published.await(5, TimeUnit.SECONDS));
                assertFalse(stopping.isDone(), "Creating the response is not publication completion");
                assertEquals("caller", reply.get().getTarget());
                assertEquals(42, reply.get().getRequestId());
                assertEquals(scenario.equals("businessError") ? "500" : "200",
                             reply.get().getMetadata().get(WebResponse.statusKey));
                if (scenario.equals("publicationFailure")) {
                    publication.completeExceptionally(new IllegalStateException("publication failed"));
                } else {
                    publication.complete(null);
                }
                assertEquals(scenario.equals("publicationFailure") ? ShutdownOutcome.Result.FAILED
                                     : ShutdownOutcome.Result.COMPLETED,
                             stopping.get(5, TimeUnit.SECONDS).result());
            } finally {
                server.release.complete(null);
                publication.complete(null);
                app.close(true);
            }
        }
    }

    private static FluxzeroBuilder builder() {
        return DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics();
    }

    private static class BlockingServer implements AutoCloseable {
        final HttpServer server;
        final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<Void> release = new CompletableFuture<>();

        BlockingServer(int status) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    entered.countDown();
                    release.join();
                    byte[] body = "complete".getBytes(UTF_8);
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/"; }

        @Override
        public void close() {
            release.complete(null);
            server.stop(0);
            executor.close();
        }
    }
}
