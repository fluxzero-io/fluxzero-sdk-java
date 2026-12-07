/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.TestTask;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.publishing.CommandGateway;
import io.fluxzero.sdk.scheduling.MessageScheduler;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class GracefulShutdownTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registrationUsesTheApplicationsGatewayAndScheduler(boolean bounded) {
        var builder = DefaultFluxzero.builder().disableShutdownHook().disableKeepalive().makeApplicationInstance(false)
                .disableScheduledCommandHandler();
        if (bounded) { builder.shutdownTimeout(Duration.ofSeconds(10)); }
        try (var app = spy((DefaultFluxzero) builder.build(LocalClient.newInstance(null)))) {
            var handler = new Object();
            var gateway = mock(CommandGateway.class);
            var scheduler = mock(MessageScheduler.class, withSettings().extraInterfaces(HasLocalHandlers.class));
            var schedulerHandlers = (HasLocalHandlers) scheduler;
            var gatewayCancelled = new AtomicBoolean();
            var schedulerCancelled = new AtomicBoolean();
            doReturn(gateway).when(app).commandGateway();
            doReturn(scheduler).when(app).messageScheduler();
            when(gateway.registerHandler(handler)).thenReturn(() -> gatewayCancelled.set(true));
            when(schedulerHandlers.registerHandler(handler)).thenReturn(() -> schedulerCancelled.set(true));

            var registration = app.registerHandlers(handler);
            verify(gateway).registerHandler(handler);
            verify(schedulerHandlers).registerHandler(handler);
            registration.cancel();
            assertTrue(gatewayCancelled.get());
            assertTrue(schedulerCancelled.get());
        }
    }

    @Test
    void recursiveApplicationCleanupRetainsAncestorOwnershipAcrossCleanupThreads() throws Exception {
        verifyRecursiveCleanup(false);
    }

    @Test
    void resourceCloseRetainsTheAncestorApplicationOnTheCleanupWorker() throws Exception {
        verifyRecursiveCleanup(true);
    }

    private void verifyRecursiveCleanup(boolean fromResource) throws Exception {
        Fluxzero first = quietApplication(LocalClient.newInstance(null));
        var client = spy(LocalClient.newInstance(null));
        Fluxzero second = quietApplication(client);
        first.beforeShutdown(second::close);
        if (fromResource) {
            doAnswer(invocation -> { first.close(); return invocation.callRealMethod(); }).when(client).shutDown();
        } else {
            second.beforeShutdown(first::close);
        }
        try {
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         first.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         second.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
            verify(client).shutDown();
        } finally {
            ((DefaultFluxzero) first).shutdownCoordinator().abort(new IllegalStateException("test cleanup"));
            ((DefaultFluxzero) second).shutdownCoordinator().abort(new IllegalStateException("test cleanup"));
            first.close(true);
            second.close(true);
        }
    }

    private Fluxzero quietApplication(LocalClient client) {
        return DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .build(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"perHandler", "perPackage", "defaultAppConsumer"})
    void customTopicsAndDefaultConsumerModesRetainAcceptedContinuations(String mode) throws Exception {
        var client = LocalClient.newInstance(null);
        var app = DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .configureDefaultConsumer(MessageType.CUSTOM, consumer -> consumer.toBuilder().namespace("business").build())
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY, mode)))
                .build(client);
        var release = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var followedUp = new CompletableFuture<String>();
        app.registerHandlers(new Object() {
            @HandleCustom("accepted")
            CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                entered.countDown();
                return release.thenApply(message.captureContext().wrap(value -> {
                    String result = app.queryGateway().sendAndWait(1L);
                    app.customGateway("lazy-followup").forNamespace("business")
                            .sendAndForget(Guarantee.STORED, new Message("complete")).join();
                    followedUp.complete(result);
                    return result;
                }));
            }
            @LocalHandler @HandleQuery String handle(Long ignored) { return "dependency"; }
        });
        try {
            client.forNamespace("business").getGatewayClient(MessageType.CUSTOM, "accepted").append(
                    Guarantee.STORED, new Message("accepted").serialize(new JacksonSerializer())).join();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            assertThrows(IllegalStateException.class, () -> app.customGateway("new-root").forNamespace("business")
                    .sendAndForget("rejected"));
            assertFalse(stopping.isDone());
            release.complete(null);
            assertEquals("dependency", followedUp.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            release.complete(null);
            app.close(true);
        }
    }

    @Test
    void configuredCloseKeepsDependenciesUntilAcceptedAsyncWorkFinishes() throws Exception {
        var entered = new CountDownLatch(1);
        var result = new CompletableFuture<String>();
        var completed = new AtomicBoolean();
        var closedEarly = new AtomicBoolean();
        TestFixture fixture = TestFixture.createAsync(DefaultFluxzero.builder().replacePropertySource(
                ignored -> key -> "fluxzero.shutdown.timeout".equals(key) ? "PT10S" : null));
        Fluxzero app = fixture.getFluxzero();
        app.registerHandlers(new Object() {
            @HandleCommand
            CompletableFuture<String> handle(String input) {
                entered.countDown();
                return result.thenApply(value -> {
                    completed.set(true);
                    return value;
                });
            }
        });
        app.beforeShutdown(() -> closedEarly.set(!completed.get()));
        var response = app.commandGateway().send("accepted");
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try (var closer = new TestTask(app::close, () -> result.complete("done"))) {
                closer.awaitBlockedIn(DefaultFluxzero.class, "close", Duration.ofSeconds(5));
                result.complete("done");
                closer.awaitCompletion(Duration.ofSeconds(5));
            }
            assertEquals("done", response.get(5, TimeUnit.SECONDS));
            assertFalse(closedEarly.get(), "Dependencies closed before accepted work completed");
        } finally {
            result.complete("done");
            app.close(true);
        }
    }

    @ParameterizedTest
    @CsvSource({"SYNC,false", "SYNC,true", "ASYNC,false", "ASYNC,true"})
    void drainObservationDoesNotMakeAsyncResultsBlockNormalBatchProgress(
            ConsumerHandlingMode mode, boolean outgoing) throws Exception {
        var entered = new CountDownLatch(1);
        var followerEntered = new CountDownLatch(1);
        var result = new CompletableFuture<String>();
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .configureDefaultConsumer(io.fluxzero.common.MessageType.COMMAND, c -> c.toBuilder()
                        .handlingMode(mode).awaitAsyncResults(false).awaitOutgoingWrites(outgoing)
                        .maxFetchSize(1).build()));
        Fluxzero app = fixture.getFluxzero();
        app.registerHandlers(new Object() {
            @HandleCommand
            CompletableFuture<String> handle(Integer value) {
                if (value == 1) {
                    entered.countDown();
                    return result;
                }
                followerEntered.countDown();
                return CompletableFuture.completedFuture("follower");
            }
        });
        try {
            var response = app.commandGateway().send(1);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var follower = app.commandGateway().send(2);
            assertTrue(followerEntered.await(5, TimeUnit.SECONDS), "An unfinished result blocked the next batch");
            var shutdown = app.shutdown().toCompletableFuture();
            assertFalse(shutdown.isDone());
            assertEquals(ShutdownStatus.Phase.DRAINING, app.shutdownStatus().phase());
            result.complete("first");
            assertEquals("first", response.get(5, TimeUnit.SECONDS));
            assertEquals("follower", follower.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, shutdown.get(5, TimeUnit.SECONDS).result());
            assertEquals(ShutdownStatus.Phase.CLOSED, app.shutdownStatus().phase());
        } finally {
            result.complete("first");
            app.close(true);
        }
    }

    @Test
    void shutdownWithoutBudgetDoesNotChangeTheApplication() {
        var fixture = TestFixture.create();
        Fluxzero app = fixture.getFluxzero();
        var failure = assertThrows(java.util.concurrent.CompletionException.class,
                                   () -> app.shutdown().toCompletableFuture().join());
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertEquals(new ShutdownStatus(ShutdownStatus.Phase.ACTIVE, 0, 0), app.shutdownStatus());
    }

    @Test
    void cleanupFailureIsReportedAndDoesNotSkipOtherCallbacks() throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        Fluxzero app = fixture.getFluxzero();
        var cleaned = new AtomicBoolean();
        app.beforeShutdown(() -> { throw new IllegalArgumentException("sensitive message must not be reported"); });
        app.beforeShutdown(() -> cleaned.set(true));
        ShutdownOutcome result = app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(ShutdownOutcome.Result.FAILED, result.result());
        assertEquals(java.util.List.of(IllegalArgumentException.class.getName()), result.failureTypes());
        assertTrue(cleaned.get());
    }

    @Test
    void zeroBudgetHasAnExplicitIncompleteOutcome() throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ZERO));
        var result = fixture.getFluxzero().shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(ShutdownOutcome.Result.TIMED_OUT, result.result());
    }

    @Test
    void reentrantCloseFromCleanupDoesNotWaitForItself() throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        Fluxzero app = fixture.getFluxzero();
        app.beforeShutdown(app::close);
        assertEquals(ShutdownOutcome.Result.COMPLETED,
                     app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void failedStartupClosesOnlyTheResourcesAlreadyAcquired() {
        var client = org.mockito.Mockito.spy(LocalClient.newInstance(null));
        var scheduler = org.mockito.Mockito.mock(io.fluxzero.common.TaskScheduler.class);
        var cache = org.mockito.Mockito.mock(io.fluxzero.common.caching.Cache.class);
        org.mockito.Mockito.when(cache.isEmpty()).thenThrow(new IllegalStateException("cache construction"));
        assertThrows(IllegalStateException.class, () -> DefaultFluxzero.builder()
                .shutdownTimeout(Duration.ofSeconds(10)).replaceTaskScheduler(ignored -> scheduler)
                .replaceCache(cache).build(client));
        org.mockito.Mockito.verify(scheduler).shutdown();
        org.mockito.Mockito.verify(client).shutDown();
        org.mockito.Mockito.verify(cache, org.mockito.Mockito.never()).close();
    }

    @Test
    void failedTrackerHookRegistrationRollsBackStartedWorkers() throws Exception {
        var client = org.mockito.Mockito.spy(LocalClient.newInstance(null));
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)), client);
        Fluxzero app = fixture.getFluxzero();
        org.mockito.Mockito.doThrow(new IllegalStateException("hook registration"))
                .when(client).beforeShutdown(org.mockito.ArgumentMatchers.any());
        try {
            assertThrows(IllegalStateException.class, () -> app.registerHandlers(new Object() {
                @HandleCommand void handle(Integer ignored) {}
            }));
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
            assertEquals(0, app.shutdownStatus().pendingTrackers());
        } finally {
            app.close(true);
        }
    }

    @Test
    void publishedBusinessFailureDoesNotBecomeAShutdownFailure() throws Exception {
        var pending = new CompletableFuture<String>();
        var entered = new CountDownLatch(1);
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        Fluxzero app = fixture.getFluxzero();
        app.registerHandlers(new Object() {
            @HandleCommand CompletableFuture<String> handle(Integer ignored) {
                entered.countDown();
                return pending;
            }
        });
        try {
            var response = app.commandGateway().send(1);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var shutdown = app.shutdown().toCompletableFuture();
            pending.completeExceptionally(new io.fluxzero.sdk.tracking.handling.IllegalCommandException("expected"));
            assertThrows(java.util.concurrent.ExecutionException.class, () -> response.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, shutdown.get(5, TimeUnit.SECONDS).result());
        } finally {
            pending.complete("released");
            app.close(true);
        }
    }

    @Test
    void partiallyConstructedTrackersAreRolledBackWithoutLeakingTheirLifecycle() throws Exception {
        var ids = new java.util.concurrent.atomic.AtomicInteger();
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .configureDefaultConsumer(io.fluxzero.common.MessageType.COMMAND, c -> c.toBuilder().threads(2)
                        .trackerIdFactory(client -> {
                            if (ids.incrementAndGet() == 2) { throw new IllegalStateException("construction"); }
                            return "first";
                        }).build()));
        Fluxzero app = fixture.getFluxzero();
        int baselineTrackers = app.shutdownStatus().pendingTrackers();
        try {
            assertThrows(IllegalStateException.class, () -> app.registerHandlers(new Object() {
                @HandleCommand void handle(Integer ignored) {}
            }));
            assertEquals(baselineTrackers, app.shutdownStatus().pendingTrackers());
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
        } finally {
            app.close(true);
        }
    }

    @Test
    void invalidBudgetFailsBeforeTheClientIsUsed() {
        for (String value : java.util.List.of("", "invalid", "-PT1S", "PT999999999999999999S")) {
            var client = org.mockito.Mockito.mock(io.fluxzero.sdk.configuration.client.Client.class);
            assertThrows(RuntimeException.class, () -> DefaultFluxzero.builder()
                    .replacePropertySource(ignored -> key -> FluxzeroBuilder.SHUTDOWN_TIMEOUT_PROPERTY.equals(key)
                            ? value : null).build(client));
            org.mockito.Mockito.verifyNoInteractions(client);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void localAsyncWorkAndCapturedFollowupRemainAvailableDuringDrain(boolean namespaced) throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        Fluxzero app = fixture.getFluxzero();
        var gateway = namespaced ? app.commandGateway().forNamespace("other") : app.commandGateway();
        var queryGateway = namespaced ? app.queryGateway().forNamespace("other") : app.queryGateway();
        var released = new CompletableFuture<String>();
        @LocalHandler class Dependency {
            @HandleQuery String handle(Long ignored) { return "dependency"; }
        }
        @LocalHandler class Business {
            @HandleCommand CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                return released.thenApply(message.captureContext().wrap(value ->
                        value + ":" + queryGateway.sendAndWait(1L)));
            }
        }
        app.registerHandlers(new Dependency(), new Business());
        var response = gateway.send("root");
        var stopping = app.shutdown().toCompletableFuture();
        try {
            assertFalse(stopping.isDone());
            assertThrows(IllegalStateException.class, () -> gateway.send("new root").join());
            released.complete("accepted");
            assertEquals("accepted:dependency", response.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            released.complete("accepted");
            app.close(true);
        }
    }

    @Test
    void anExplicitContinuationConsumerCanCompleteAcceptedWorkDuringDrain() throws Exception {
        var release = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .configureDefaultConsumer(io.fluxzero.common.MessageType.QUERY,
                        config -> config.toBuilder().shutdownContinuation(true).build()));
        Fluxzero app = fixture.getFluxzero();
        app.registerHandlers(new Object() {
            @HandleCommand CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                entered.countDown();
                return release.thenCompose(message.captureContext().wrap(value -> app.queryGateway().send(1L)));
            }

            @HandleQuery String handle(Long ignored) { return "continuation"; }
        });
        try {
            var response = app.commandGateway().send("accepted");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = app.shutdown().toCompletableFuture();
            release.complete(null);
            assertEquals("continuation", response.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            release.complete(null);
            app.close(true);
        }
    }

    @Test
    void sdkCloseFromHandlerDoesNotWaitForItself() throws Exception {
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        Fluxzero app = fixture.getFluxzero();
        app.registerHandlers(new Object() {
            @HandleCommand String handle(Integer ignored) {
                app.close();
                return "stopped";
            }
        });
        assertEquals("stopped", app.commandGateway().send(42).get(5, TimeUnit.SECONDS));
        assertEquals(ShutdownOutcome.Result.COMPLETED, app.shutdown().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).result());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void localResponseMappingBelongsToAcceptedDispatch(boolean async) throws Exception {
        var mapperEntered = new CountDownLatch(1);
        var releaseMapper = new CountDownLatch(1);
        var handlerResult = new CompletableFuture<String>();
        var dependencyClosed = new AtomicBoolean();
        var mapper = new io.fluxzero.sdk.tracking.handling.DefaultResponseMapper() {
            @Override
            public io.fluxzero.sdk.common.Message map(Object response) {
                mapperEntered.countDown();
                try {
                    assertTrue(releaseMapper.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                assertFalse(dependencyClosed.get());
                return super.map(response);
            }

            @Override
            public Object mapPayload(Object response) {
                return map(response).getPayload();
            }
        };
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .replaceDefaultResponseMapper(mapper));
        Fluxzero app = fixture.getFluxzero();
        @LocalHandler class Handler {
            @HandleCommand Object handle(String ignored) {
                return async ? handlerResult : "mapped";
            }
        }
        app.registerHandlers(new Handler());
        app.beforeShutdown(() -> dependencyClosed.set(true));
        var response = new CompletableFuture<String>();
        try (var caller = new TestTask(() -> response.complete(app.commandGateway().sendAndWait("root")),
                                      releaseMapper::countDown)) {
            if (async) {
                // Completion happens on a separate thread so mapping can block without blocking this test.
                caller.awaitBlockedIn(io.fluxzero.sdk.publishing.DefaultGenericGateway.class,
                                      "waitForResult", Duration.ofSeconds(5));
                Thread.ofVirtual().start(() -> handlerResult.complete("mapped"));
            }
            assertTrue(mapperEntered.await(5, TimeUnit.SECONDS));
            var shutdown = app.shutdown().toCompletableFuture();
            assertFalse(shutdown.isDone());
            assertFalse(dependencyClosed.get());
            releaseMapper.countDown();
            caller.awaitCompletion(Duration.ofSeconds(5));
            assertEquals("mapped", response.get(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, shutdown.get(5, TimeUnit.SECONDS).result());
        } finally {
            releaseMapper.countDown();
            app.close(true);
        }
    }
    @Test
    void failedRelationshipsCacheConstructionClosesTheAlreadyAcquiredModelCache() {
        var client = org.mockito.Mockito.spy(LocalClient.newInstance(null));
        var cache = org.mockito.Mockito.mock(io.fluxzero.common.caching.Cache.class);
        var modelCache = org.mockito.Mockito.mock(io.fluxzero.common.caching.Cache.class);
        org.mockito.Mockito.when(cache.isEmpty()).thenReturn(true);
        org.mockito.Mockito.when(modelCache.isEmpty()).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> DefaultFluxzero.builder()
                .shutdownTimeout(Duration.ofSeconds(10)).replaceCache(cache).withModelCache(modelCache)
                .replacePropertySource(ignored -> key -> "fluxzero.cache.mode".equals(key) ? "invalid" : null)
                .build(client));
        org.mockito.Mockito.verify(cache).close();
        org.mockito.Mockito.verify(modelCache).close();
        org.mockito.Mockito.verify(client).shutDown();
    }

    @Test
    void responseMapperFailureDuringDrainIsReportedAsFailedCompletion() throws Exception {
        var pending = new CompletableFuture<String>();
        var mapper = new io.fluxzero.sdk.tracking.handling.DefaultResponseMapper() {
            @Override public io.fluxzero.sdk.common.Message map(Object response) {
                throw new IllegalArgumentException("mapping failed");
            }
        };
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .replaceDefaultResponseMapper(mapper));
        Fluxzero app = fixture.getFluxzero();
        @LocalHandler class Handler {
            @HandleCommand CompletableFuture<String> handle(String ignored) { return pending; }
        }
        app.registerHandlers(new Handler());
        try {
            var response = app.commandGateway().send("root");
            var stopping = app.shutdown().toCompletableFuture();
            pending.complete("mapped");
            assertThrows(java.util.concurrent.ExecutionException.class, () -> response.get(5, TimeUnit.SECONDS));
            var outcome = stopping.get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.FAILED, outcome.result());
            assertTrue(outcome.failureTypes().contains(IllegalArgumentException.class.getName()));
        } finally {
            pending.complete("mapped");
            app.close(true);
        }
    }

    @Test
    void spyingFixtureDelegatesTheLifecycleApi() throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))).spy();
        Fluxzero app = fixture.getFluxzero();
        try {
            assertEquals(ShutdownStatus.Phase.ACTIVE, app.shutdownStatus().phase());
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
        } finally {
            app.close(true);
        }
    }

}
