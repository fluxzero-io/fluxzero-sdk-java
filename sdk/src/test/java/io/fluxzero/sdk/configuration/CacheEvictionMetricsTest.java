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
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TestTask;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.caching.CacheEviction;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.websocket.SessionPool;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.persisting.caching.CacheEvictionEvent;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.persisting.caching.SoftReferenceCache;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.client.LocalTrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.fluxzero.common.MessageType.METRICS;
import static io.fluxzero.common.caching.CacheEviction.Reason.manual;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CacheEvictionMetricsTest {
    @Test
    void shutdownSkipsMetricsInAnAlreadyRunningListenerSnapshot() throws Exception {
        var properties = new SimplePropertySource(Map.of(DefaultCache.MODE_PROPERTY, DefaultCache.MODE_SOFT_REFERENCE));
        var cache = new DefaultCache(properties);
        var started = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        cache.registerEvictionListener(event -> {
            started.complete(null);
            resume.join();
        });
        var metrics = new ArrayList<CacheEvictionEvent>();
        var app = builder(cache, metrics).build(LocalClient.newInstance(null));
        var finished = new CompletableFuture<Void>();
        cache.registerEvictionListener(event -> finished.complete(null));
        try {
            CompletableFuture.runAsync(cache::clear).get(5, SECONDS);
            started.get(5, SECONDS);
            CompletableFuture.runAsync(() -> app.close(true)).get(5, SECONDS);
            resume.complete(null);
            finished.get(5, SECONDS);
            assertTrue(metrics.isEmpty());
        } finally {
            resume.complete(null);
            app.close(true);
        }
    }

    @Test
    void earlierListenerCanCloseTheApplicationOnAnExternalExecutor() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cache = new SoftReferenceCache(10, executor, null);
            var app = new AtomicReference<Fluxzero>();
            cache.registerEvictionListener(event -> app.get().close(true));
            var metrics = new ArrayList<CacheEvictionEvent>();
            try (var instance = builder(cache, metrics).build(LocalClient.newInstance(null))) {
                app.set(instance);
                var finished = new CompletableFuture<Void>();
                cache.registerEvictionListener(event -> finished.complete(null));
                cache.clear();
                assertTrue(executor.submit(finished::isDone).get(5, SECONDS));
                assertFalse(executor.isShutdown());
                assertTrue(metrics.isEmpty());
            }
        }
    }

    private enum PauseAt { INTERCEPTOR, APPEND, LOCAL_HANDLER_APPEND }

    @ParameterizedTest
    @EnumSource(PauseAt.class)
    void shutdownDoesNotWaitForOrFailAnAutomaticPublication(PauseAt pauseAt) throws Exception {
        verifyShutdownDuringDispatch(pauseAt, false);
    }

    @Test
    void applicationShutdownDoesNotMaskAnIndependentClientClose() throws Exception {
        var failure = assertThrows(ExecutionException.class, () -> verifyShutdownDuringDispatch(PauseAt.APPEND, true));
        assertInstanceOf(GatewayException.class, failure.getCause());
        assertInstanceOf(IllegalStateException.class, failure.getCause().getCause());
    }

    private void verifyShutdownDuringDispatch(PauseAt pauseAt, boolean closeClientFirst) throws Exception {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var started = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        Runnable pause = () -> {
            started.complete(null);
            resume.join();
        };
        var gateway = new LocalTrackingClient(METRICS, null, null) {
            boolean attempted;

            @Override
            public CompletableFuture<Void> append(Guarantee guarantee, SerializedMessage... messages) {
                attempted = true;
                if (pauseAt != PauseAt.INTERCEPTOR) {
                    pause.run();
                }
                return super.append(guarantee, messages);
            }
        };
        var app = builder(cache).addDispatchInterceptor((message, type, topic) -> {
            if (pauseAt == PauseAt.INTERCEPTOR) {
                pause.run();
            }
            return message;
        }, METRICS).build(metricsClient(gateway));
        if (pauseAt == PauseAt.LOCAL_HANDLER_APPEND) {
            app.metricsGateway().registerHandler(new Object() {
                @HandleMetrics
                @LocalHandler(logMessage = true)
                void onEviction(CacheEvictionEvent event) {
                }
            });
        }
        try (app; var dispatch = new TestTask(() -> app.execute(fc -> cache.clear()), () -> resume.complete(null))) {
            started.get(5, SECONDS);
            if (closeClientFirst) {
                gateway.close();
            }
            CompletableFuture.runAsync(() -> app.close(true)).get(5, SECONDS);
            resume.complete(null);
            dispatch.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(pauseAt != PauseAt.INTERCEPTOR, gateway.attempted);
            if (pauseAt == PauseAt.APPEND) {
                var cause = assertThrows(GatewayException.class,
                        () -> app.metricsGateway().publish(new CacheEvictionEvent(null, manual))).getCause();
                assertEquals(IllegalStateException.class, cause.getClass());
                assertEquals("Cannot append messages. This client has closed", cause.getMessage());
            }
        }
    }

    private enum WebsocketClose { APPLICATION, CLIENT, UNRELATED_POOL }

    @ParameterizedTest
    @EnumSource(WebsocketClose.class)
    void shutdownDuringWebsocketAppendAbandonsOnlyTheAutomaticPublication(WebsocketClose close) throws Exception {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var started = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        // The pool opens a session lazily. Close it before the first session lookup.
        var transport = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://127.0.0.1:0").name("metrics").disableMetrics(true).build());
        var gateway = new WebsocketGatewayClient("ws://127.0.0.1:0", transport, METRICS, null) {
            @Override
            public CompletableFuture<Void> append(Guarantee guarantee, SerializedMessage... messages) {
                started.complete(null);
                resume.join();
                return super.append(guarantee, messages);
            }
        };
        var builder = builder(cache);
        var unrelated = new SessionPool(1, () -> { throw new AssertionError("Unexpected connection"); });
        unrelated.close();
        var failure = assertThrows(IllegalStateException.class, unrelated::get);
        if (close == WebsocketClose.UNRELATED_POOL) {
            builder.replaceCorrelationDataProvider(previous -> new CorrelationDataProvider() {
                @Override
                public Map<String, String> getCorrelationData() {
                    if (resume.isDone()) {
                        throw failure;
                    }
                    return previous.getCorrelationData();
                }
            });
        }
        try (var app = builder.build(metricsClient(gateway));
             var dispatch = new TestTask(() -> app.execute(fc -> cache.clear()), () -> resume.complete(null))) {
            started.get(5, SECONDS);
            if (close == WebsocketClose.CLIENT) {
                gateway.close();
            }
            CompletableFuture.runAsync(() -> app.close(true)).get(5, SECONDS);
            resume.complete(null);
            if (close == WebsocketClose.APPLICATION) {
                dispatch.awaitCompletion(Duration.ofSeconds(5));
                var explicit = assertThrows(GatewayException.class,
                        () -> app.metricsGateway().publish(new CacheEvictionEvent(null, manual))).getCause();
                assertEquals(failure.getClass(), explicit.getClass());
                assertEquals(failure.getMessage(), explicit.getMessage());
            } else {
                var error = assertThrows(ExecutionException.class,
                        () -> dispatch.awaitCompletion(Duration.ofSeconds(5)));
                var cause = assertInstanceOf(GatewayException.class, error.getCause()).getCause();
                if (close == WebsocketClose.UNRELATED_POOL) {
                    assertSame(failure, cause);
                } else {
                    assertEquals(failure.getClass(), cause.getClass());
                }
            }
        } finally {
            transport.shutDown();
        }
    }

    private static LocalClient metricsClient(GatewayClient gateway) {
        return new LocalClient(null) {
            @Override
            protected GatewayClient createGatewayClient(MessageType type, String topic) {
                return type == METRICS ? gateway : super.createGatewayClient(type, topic);
            }
        };
    }

    @Test
    void shutdownDoesNotMaskAnEarlierAppendFailure() {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var client = LocalClient.newInstance(null);
        var failure = new IllegalStateException("Cannot append messages. This client has closed");
        try (var app = builder(cache).build(client)) {
            client.getGatewayClient(METRICS).registerMonitor(messages -> {
                app.close(true);
                throw failure;
            });
            assertSame(failure, assertThrows(GatewayException.class, cache::clear).getCause());
        }
    }

    @Test
    void shutdownInsideLocalMetricsHandlerSkipsOnlyTheAutomaticAppend() {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var handled = new ArrayList<CacheEvictionEvent>();
        try (var app = builder(cache).build(LocalClient.newInstance(null))) {
            app.metricsGateway().registerHandler(new Object() {
                @HandleMetrics
                @LocalHandler(logMessage = true)
                void onEviction(CacheEvictionEvent event) {
                    handled.add(event);
                    if (handled.size() == 2) {
                        app.close(true);
                    }
                }
            });
            app.execute(fc -> {
                cache.clear();
                assertEquals(1, fc.client().getTrackingClient(METRICS).readFromIndex(0, 10).size());
                cache.clear();
                assertEquals(2, handled.size());
                assertThrows(IllegalStateException.class, () -> fc.metricsGateway().publish(handled.getLast()));
                assertEquals(3, handled.size());
            });
        }
    }

    @Test
    void propagatesGatewayFailuresWhileRunning() {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var client = LocalClient.newInstance(null);
        var failure = new IllegalStateException("metric append failed");
        client.monitorDispatch((type, topic, namespace, messages) -> {
            throw failure;
        }, METRICS);
        try (var app = builder(cache).build(client)) {
            assertEquals(failure, assertThrows(GatewayException.class, cache::clear).getCause());
            client.getGatewayClient(METRICS).close();
            var closed = assertThrows(GatewayException.class, cache::clear).getCause();
            assertInstanceOf(IllegalStateException.class, closed);
            assertEquals("Cannot append messages. This client has closed", closed.getMessage());
        }
    }

    @Test
    void failedListenerDoesNotInterfereWithOtherApplicationsOrShutdown() {
        var cache = new SoftReferenceCache(10, Runnable::run, null) {
            int registrations;

            @Override
            public Registration registerEvictionListener(Consumer<CacheEviction> listener) {
                registrations++;
                return super.registerEvictionListener(listener).merge(() -> registrations--);
            }
        };
        var first = new ArrayList<CacheEvictionEvent>();
        var second = new ArrayList<CacheEvictionEvent>();
        var failure = new IllegalStateException("listener failed");
        var listener = cache.registerEvictionListener(event -> { throw failure; });
        try (var other = builder(cache, second).build(LocalClient.newInstance(null))) {
            try (var app = builder(cache, first).build(LocalClient.newInstance(null))) {
                assertEquals(failure, assertThrows(IllegalStateException.class, cache::clear));
                listener.cancel();
                assertEquals(2, cache.registrations);
                cache.clear();
                assertEquals(List.of(new CacheEvictionEvent(null, manual)), first);
                assertEquals(first, second);
            }
            assertEquals(1, cache.registrations);
            cache.clear();
            assertEquals(1, first.size());
            assertEquals(2, second.size());
        }
        assertEquals(0, cache.registrations);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void publishesEvictionsOnlyWhileEnabled(boolean enabled) {
        var cache = new SoftReferenceCache(10, Runnable::run, null);
        var models = new SoftReferenceCache(10, Runnable::run, null);
        var builder = DefaultFluxzero.builder().replaceCache(cache).withModelCache(models);
        var fixture = TestFixture.create(enabled ? builder : builder.disableCacheEvictionMetrics());
        var result = fixture.whenExecuting(fc -> {
            cache.put("entry", "value");
            cache.remove("entry");
            models.put("model", "value");
            models.remove("model");
        }).expectNoErrors();
        if (enabled) {
            result.expectOnlyMetrics(new CacheEvictionEvent("entry", manual), new CacheEvictionEvent("model", manual));
        } else {
            result.expectNoMetrics();
        }
    }

    private static FluxzeroBuilder builder(Cache cache) {
        return DefaultFluxzero.builder().replaceCache(cache).makeApplicationInstance(false)
                .disableScheduledCommandHandler().disableAutomaticAggregateCaching()
                .disableTrackingMetrics().disableApplicationLifecycleMetrics().disableKeepalive().disableShutdownHook();
    }

    private static FluxzeroBuilder builder(Cache cache, List<CacheEvictionEvent> metrics) {
        return builder(cache).disableAutomaticModelCaching().addDispatchInterceptor((message, type, topic) -> {
            metrics.add(message.getPayload());
            return message;
        }, METRICS);
    }
}
