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

package io.fluxzero.testserver;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the durable handoff from a failed tracked command to its automatically published ERROR.
 * The failed-storage case exposes an unmet acceptance condition; it is not a passing test of data loss.
 */
class ErrorPublicationHandoffTest {
    private static final String CONSUMER = "ErrorHandoffProbe";

    @ParameterizedTest(name = "errorStorageFails={0}")
    @ValueSource(booleans = {false, true})
    void errorMustBeStoredBeforeTheFailedCommandIsAcknowledged(boolean failErrorStorage) throws Exception {
        var server = TestServer.startServer(0);
        try {
            var config = WebSocketClient.ClientConfig.builder()
                    .runtimeBaseUrl("ws://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort())
                    .namespace("error-handoff-" + UUID.randomUUID()).applicationId("error-handoff-probe")
                    .name("reader").disableMetrics(true).build();
            var fault = new ErrorStorageFault(failErrorStorage);
            try (var app = DefaultFluxzero.builder().makeApplicationInstance(false)
                    .build(fault.wrap(WebSocketClient.newInstance(config)))) {
                app.registerHandlers(new FailedCompletion());
                var command = new Message(new Fail());
                assertThrows(ExecutionException.class,
                        () -> app.commandGateway().send(command).get(10, TimeUnit.SECONDS));
                // A stopped consumer retaining the command is safe too; acknowledgement is not mandatory.
                fault.positionStored.await(5, TimeUnit.SECONDS);
                var tracking = app.client().getTrackingClient(MessageType.COMMAND);
                var storedCommand = tracking.readFromIndex(0, 100).stream()
                        .filter(m -> command.getMessageId().equals(m.getMessageId())).findFirst().orElseThrow();
                var storedErrors = app.client().getTrackingClient(MessageType.ERROR).readFromIndex(0, 100);
                boolean acknowledged = !tracking.getPosition(CONSUMER).isNewMessage(storedCommand);
                assertTrue(fault.attempts.get() > 0, "The real SDK error reporter must reach the injector");
                assertEquals(Guarantee.STORED, fault.guarantee.get(), "Do not qualify a weaker publication guarantee");
                if (!failErrorStorage) {
                    assertEquals(1, storedErrors.size(), "Positive reporting control");
                    assertTrue(acknowledged, "Successful error publication should allow source progress");
                }
                System.out.printf("ERROR_HANDOFF_TRANSPORT failedStorage=%s attempts=%d storedErrors=%d acknowledged=%s%n",
                        failErrorStorage, fault.attempts.get(), storedErrors.size(), acknowledged);
                assertFalse(acknowledged && storedErrors.isEmpty(),
                        "The original command was acknowledged without a durable ERROR handoff");
            }
        } finally {
            server.stop();
        }
    }

    record Fail() {}

    @Consumer(name = CONSUMER, minIndex = 0)
    static class FailedCompletion {
        @HandleCommand
        void complete(Fail ignored) {
            throw new IllegalStateException("synthetic completion failure");
        }
    }

    private static final class ErrorStorageFault {
        final boolean fail;
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicReference<Guarantee> guarantee = new AtomicReference<>();
        final CountDownLatch positionStored = new CountDownLatch(1);

        ErrorStorageFault(boolean fail) {
            this.fail = fail;
        }

        Client wrap(Client delegate) {
            var errors = delegate.getGatewayClient(MessageType.ERROR);
            var errorGateway = Proxy.newProxyInstance(GatewayClient.class.getClassLoader(),
                    new Class<?>[]{GatewayClient.class}, (proxy, method, args) -> {
                        if (method.getName().equals("append")) {
                            attempts.incrementAndGet();
                            guarantee.set((Guarantee) args[0]);
                            if (fail) {
                                return CompletableFuture.failedFuture(
                                        new IOException("synthetic ERROR storage unavailable"));
                            }
                        }
                        try {
                            return method.invoke(errors, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            var tracking = delegate.getTrackingClient(MessageType.COMMAND);
            var commandTracking = Proxy.newProxyInstance(TrackingClient.class.getClassLoader(),
                    new Class<?>[]{TrackingClient.class}, (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(tracking, args);
                            if (method.getName().equals("storePosition") && CONSUMER.equals(args[0])) {
                                ((CompletableFuture<?>) result).thenRun(positionStored::countDown);
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            return (Client) Proxy.newProxyInstance(Client.class.getClassLoader(), new Class<?>[]{Client.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("forNamespace")) {
                            var namespaced = delegate.forNamespace((String) args[0]);
                            return namespaced == delegate ? proxy : wrap(namespaced);
                        }
                        if (method.getName().equals("getGatewayClient") && args[0] == MessageType.ERROR) {
                            return errorGateway;
                        }
                        if (method.getName().equals("getTrackingClient") && args[0] == MessageType.COMMAND) {
                            return commandTracking;
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }
}
