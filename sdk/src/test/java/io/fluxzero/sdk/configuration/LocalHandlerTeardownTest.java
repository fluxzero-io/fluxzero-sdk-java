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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LocalHandlerTeardownTest {
    private DefaultFluxzero app;
    private final List<SerializedMessage> published = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void createApplication() {
        var client = LocalClient.newInstance(null);
        client.monitorDispatch((type, topic, namespace, messages) -> published.addAll(messages),
                               MessageType.COMMAND, MessageType.QUERY, MessageType.CUSTOM, MessageType.EVENT);
        app = (DefaultFluxzero) DefaultFluxzero.builder().makeApplicationInstance(false).disableShutdownHook()
                .disableKeepalive().disableApplicationLifecycleMetrics().disableCacheEvictionMetrics()
                .disableTrackingMetrics().disableScheduledCommandHandler().build(client);
    }

    @AfterEach
    void closeApplication() { app.close(true); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void warmPayloadAndMessageLookupsFailBeforeRemoteFallback(boolean namespaced) {
        var gateway = namespaced ? app.queryGateway().forNamespace("other") : app.queryGateway();
        var registration = gateway.registerHandler(new QueryHandler());
        assertEquals("local", gateway.sendAndWait(new Lookup()));
        assertEquals("local", gateway.sendAndWait(new Message(new Lookup())));
        app.prepareHandlerTeardown(registration);
        assertRetired(() -> gateway.sendAndWait(new Lookup()));
        assertRetired(() -> gateway.sendAndWait(new Message(new Lookup())));
        assertTrue(published.isEmpty());
        assertEquals(ShutdownStatus.Phase.CLOSING, app.shutdownStatus().phase());
    }

    @Test
    void ordinaryCancellationStillPermitsRemoteDispatch() {
        var registration = app.commandGateway().registerHandler(new LocalCommandHandler());
        app.commandGateway().sendAndForget(Guarantee.STORED, new Command()).join();
        assertTrue(published.isEmpty());
        registration.cancel();
        app.commandGateway().sendAndForget(Guarantee.STORED, new Command()).join();
        assertEquals(1, published.size());
    }

    @Test
    void ownerCancellationKeepsDependenciesUntilItsExistingStopReturns() {
        var registration = app.queryGateway().registerHandler(new QueryHandler());
        app.prepareHandlerTeardown(() -> {
            registration.cancel();
            assertEquals("local", app.queryGateway().sendAndWait(new Lookup()));
            app.keyValueStore().store("cleanup", "stored").join();
            app.commandGateway().sendAndForget(Guarantee.STORED, new RemoteCommand()).join();
        });
        assertEquals("stored", app.keyValueStore().get("cleanup"));
        assertEquals(1, published.size());
        assertRetired(() -> app.queryGateway().sendAndWait(new Lookup()));
    }

    @Test
    void cleanupHooksRetainLocalDependenciesBeforePlainCloseRetiresThem() {
        var registration = app.queryGateway().registerHandler(new QueryHandler());
        var calls = new AtomicInteger();
        app.beforeShutdown(() -> {
            registration.cancel();
            assertEquals("local", app.queryGateway().sendAndWait(new Lookup()));
            calls.incrementAndGet();
        });
        app.close(true);
        assertEquals(1, calls.get());
        assertRetired(() -> app.queryGateway().sendAndWait(new Lookup()));
        assertTrue(published.isEmpty());
    }

    @Test
    void cancelledRegistrationAndRetirementAreIdempotent() {
        var registration = app.queryGateway().registerHandler(new QueryHandler());
        app.prepareHandlerTeardown(registration);
        registration.cancel();
        app.prepareHandlerTeardown(registration);
        assertRetired(() -> app.queryGateway().sendAndWait(new Lookup()));
        assertTrue(published.isEmpty());
    }

    @Test
    void selfHandlersIncludingLazyTopicsCannotStartAfterRetirement() {
        var calls = new AtomicInteger();
        var query = new SelfQuery(calls);
        assertEquals("self", app.queryGateway().sendAndWait(query));
        app.prepareHandlerTeardown(Registration.noOp());
        assertRetired(() -> app.queryGateway().sendAndWait(query));
        assertRetired(() -> app.customGateway("late-topic").sendAndWait(new CustomSelfQuery(calls)));
        assertEquals(1, calls.get());
        assertTrue(published.isEmpty());
    }

    @Test
    void customTopicNamespaceRetainsItsFormerSelection() {
        var gateway = app.customGateway("jobs").forNamespace("other");
        var registration = gateway.registerHandler(new CustomHandler());
        assertEquals("custom", gateway.sendAndWait(new Command()));
        app.prepareHandlerTeardown(registration);
        assertRetired(() -> gateway.sendAndWait(new Command()));
        assertRetired(() -> gateway.sendAndForget(Guarantee.STORED, new Command()).join());
        assertTrue(published.isEmpty());
    }

    @Test
    void mirroredLocalHandlerCannotPublishOrReportFireAndForgetSuccessAfterRetirement() {
        var handler = new MirroredHandler();
        var registration = app.commandGateway().registerHandler(handler);
        app.apply(f -> f.commandGateway().sendAndForget(Guarantee.STORED, new Command())).join();
        assertEquals(1, handler.calls);
        assertEquals(1, published.size());
        published.clear();
        app.prepareHandlerTeardown(registration);
        assertRetired(() -> app.apply(f -> f.commandGateway().sendAndForget(Guarantee.STORED, new Command())).join());
        assertEquals(1, handler.calls);
        assertTrue(published.isEmpty());
    }

    @Test
    void passiveHandlersDoNotTurnRemoteCleanupIntoARejection() {
        var handler = new PassiveHandler();
        var registration = app.commandGateway().registerHandler(handler);
        app.commandGateway().sendAndForget(Guarantee.STORED, new Command()).join();
        assertEquals(1, handler.calls);
        published.clear();
        app.prepareHandlerTeardown(registration);
        app.commandGateway().sendAndForget(Guarantee.STORED, new Command()).join();
        assertEquals(1, handler.calls);
        assertEquals(1, published.size());
    }

    @Test
    void retirementStillRunsAndPreservesFailureWhenCancellationFails() {
        app.queryGateway().registerHandler(new QueryHandler());
        var failure = new IllegalArgumentException("cancellation failed");
        assertSame(failure, assertThrows(IllegalArgumentException.class,
                                        () -> app.prepareHandlerTeardown(() -> { throw failure; })));
        assertRetired(() -> app.queryGateway().sendAndWait(new Lookup()));
        assertTrue(published.isEmpty());
    }

    private static void assertRetired(Runnable action) {
        Throwable failure = assertThrows(RuntimeException.class, action::run);
        while (failure.getCause() != null) { failure = failure.getCause(); }
        assertInstanceOf(IllegalStateException.class, failure);
        assertTrue(failure.getMessage().contains("teardown"), failure.toString());
    }

    record Lookup() {}
    record Command() {}
    record RemoteCommand() {}
    static class QueryHandler {
        @HandleQuery @LocalHandler String handle(Lookup ignored) { return "local"; }
    }
    static class LocalCommandHandler {
        @HandleCommand @LocalHandler String handle(Command ignored) { return "local"; }
    }
    static class MirroredHandler {
        int calls;
        @HandleCommand @LocalHandler(logMessage = true)
        String handle(Command ignored) { calls++; return "local"; }
    }
    static class PassiveHandler {
        int calls;
        @HandleCommand(passive = true) @LocalHandler
        void handle(Command ignored) { calls++; }
    }
    static class CustomHandler {
        @HandleCustom("jobs") @LocalHandler String handle(Command ignored) { return "custom"; }
    }
    record SelfQuery(AtomicInteger calls) {
        @HandleQuery String handle() { calls.incrementAndGet(); return "self"; }
    }
    record CustomSelfQuery(AtomicInteger calls) {
        @HandleCustom("late-topic") String handle() { calls.incrementAndGet(); return "self"; }
    }
}
