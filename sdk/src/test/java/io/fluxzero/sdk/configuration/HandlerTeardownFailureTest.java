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
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.tracking.handling.RepositoryProvider;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class HandlerTeardownFailureTest {
    enum FailureKind {
        DIRECT, COMPLETION, NO_CAUSE_COMPLETION, EXECUTION, NESTED, ERROR, SUPPRESSION_DISABLED;

        Throwable create() {
            return switch (this) {
                case DIRECT -> new IllegalStateException("primary");
                case COMPLETION -> new CompletionException(new IllegalStateException("cause"));
                case NO_CAUSE_COMPLETION -> new CompletionException(null);
                case EXECUTION -> new ExecutionException(new IllegalStateException("cause"));
                case NESTED -> new CompletionException(new ExecutionException(new IllegalArgumentException("cause")));
                case ERROR -> new AssertionError("primary");
                case SUPPRESSION_DISABLED -> new RuntimeException("primary", null, false, false) {};
            };
        }
    }

    @ParameterizedTest
    @EnumSource(FailureKind.class)
    void mergedHooksPreserveTheExactPrimaryAndLaterFailures(FailureKind kind) {
        for (boolean fallback : List.of(false, true)) {
            for (Consumer<HasLocalHandlers> hook : List.<Consumer<HasLocalHandlers>>of(
                    HasLocalHandlers::prepareLocalHandlerTeardown, HasLocalHandlers::retireLocalHandlers)) {
                var first = extension();
                var second = extension();
                Throwable primary = kind.create();
                var existing = new IllegalArgumentException("pre-existing detail");
                var secondary = new AssertionError("later hook");
                primary.addSuppressed(existing);
                var visited = new AtomicInteger();
                doAnswer(call -> { visited.incrementAndGet(); throw primary; }).when(first).prepareLocalHandlerTeardown();
                doAnswer(call -> { visited.incrementAndGet(); throw primary; }).when(first).retireLocalHandlers();
                doAnswer(call -> { visited.incrementAndGet(); throw secondary; }).when(second).prepareLocalHandlerTeardown();
                doAnswer(call -> { visited.incrementAndGet(); throw secondary; }).when(second).retireLocalHandlers();
                var merged = fallback ? first.orThen(second) : first.andThen(second);
                Throwable thrown = assertThrows(Throwable.class, () -> hook.accept(merged));
                assertSame(primary, thrown);
                assertEquals(2, visited.get());
                assertEquals(kind == FailureKind.SUPPRESSION_DISABLED ? List.of() : List.of(existing, secondary),
                             List.of(thrown.getSuppressed()));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(FailureKind.class)
    void ownerCancellationKeepsTheExactFailureAndStillRetiresNativeSelection(FailureKind kind) {
        try (var app = create(null, LocalClient.newInstance(null))) {
            app.queryGateway().registerHandler(new LocalHandlerTeardownTest.QueryHandler());
            var primary = kind.create();
            assertSame(primary, assertThrows(Throwable.class,
                    () -> app.prepareHandlerTeardown(() -> fail(primary))));
            assertThrows(IllegalStateException.class,
                         () -> app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
        }
    }

    @Test
    void ownerAttemptsPrepareCancelAndRetireWhileKeepingTheFirstEnvelope() {
        var hook = extension();
        var active = new AtomicBoolean(true);
        var order = new ArrayList<String>();
        var primary = new CompletionException(new IllegalArgumentException("primary cause"));
        var cancellation = new ExecutionException(new IllegalStateException("cancel cause"));
        var retirement = new AssertionError("retire");
        doAnswer(call -> { if (active.get()) { order.add("prepare"); throw primary; } return null; })
                .when(hook).prepareLocalHandlerTeardown();
        doAnswer(call -> { if (active.get()) { order.add("retire"); throw retirement; } return null; })
                .when(hook).retireLocalHandlers();
        try (var app = create(hook, LocalClient.newInstance(null))) {
            app.queryGateway().registerHandler(new LocalHandlerTeardownTest.QueryHandler());
            try {
                assertSame(primary, assertThrows(Throwable.class, () -> app.prepareHandlerTeardown(() -> {
                    order.add("cancel"); fail(cancellation);
                })));
                assertEquals(List.of("prepare", "cancel", "retire"), order);
                assertEquals(List.of(cancellation, retirement), List.of(primary.getSuppressed()));
                assertThrows(IllegalStateException.class,
                             () -> app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            } finally { active.set(false); }
        }
    }

    @Test
    void preparationErrorCannotSkipTheExistingCleanup() {
        var hook = extension();
        var primary = new AssertionError("prepare failed");
        var active = new AtomicBoolean(true);
        doAnswer(call -> { if (active.get()) { throw primary; } return null; })
                .when(hook).prepareLocalHandlerTeardown();
        var client = spy(LocalClient.newInstance(null));
        var app = create(hook, client);
        var cleanup = new AtomicInteger();
        app.beforeShutdown(cleanup::incrementAndGet);
        try {
            assertSame(primary, assertThrows(Throwable.class, () -> app.close(true)));
            assertAll(() -> assertEquals(1, cleanup.get()), () -> verify(client).shutDown());
        } finally {
            active.set(false);
            app.close(true);
            client.shutDown();
        }
    }

    @Test
    void retirementRetryCannotReplaceTheFirstError() {
        var hook = extension();
        var primary = new AssertionError("first retirement");
        var retry = new AssertionError("retry retirement");
        var calls = new AtomicInteger();
        var active = new AtomicBoolean(true);
        doAnswer(call -> {
            if (active.get()) { throw calls.incrementAndGet() == 1 ? primary : retry; }
            return null;
        }).when(hook).retireLocalHandlers();
        var client = spy(LocalClient.newInstance(null));
        var app = create(hook, client);
        try {
            assertSame(primary, assertThrows(Throwable.class, () -> app.close(true)));
            assertEquals(List.of(retry), List.of(primary.getSuppressed()));
            assertEquals(2, calls.get());
            verify(client).shutDown();
        } finally {
            active.set(false);
            app.close(true);
            client.shutDown();
        }
    }

    @Test
    void repeatedIdenticalFailureDoesNotAttemptSelfSuppression() {
        var first = extension();
        var second = extension();
        var failure = new CompletionException(new IllegalStateException("same failure"));
        doAnswer(call -> { throw failure; }).when(first).retireLocalHandlers();
        doAnswer(call -> { throw failure; }).when(second).retireLocalHandlers();
        assertSame(failure, assertThrows(Throwable.class, () -> first.andThen(second).retireLocalHandlers()));
        assertEquals(0, failure.getSuppressed().length);
    }

    private static HandlerRegistry extension() {
        var registry = mock(HandlerRegistry.class, CALLS_REAL_METHODS);
        doReturn(Registration.noOp()).when(registry).registerHandler(any());
        doReturn(Registration.noOp()).when(registry).registerHandler(any(), any());
        return registry;
    }

    @SneakyThrows
    private static void fail(Throwable failure) { throw failure; }

    private static DefaultFluxzero create(HandlerRegistry extension, Client client) {
        var builder = new DefaultFluxzero.Builder() {
            @Override
            protected HandlerRegistry localHandlerRegistry(
                    MessageType type, Map<MessageType, HandlerDecorator> decorators,
                    List<ParameterResolver<? super DeserializingMessage>> resolvers,
                    Map<MessageType, DispatchInterceptor> dispatch,
                    Function<Class<?>, HandlerRepository> repositories, RepositoryProvider provider) {
                var nativeRegistry = super.localHandlerRegistry(type, decorators, resolvers, dispatch,
                                                                repositories, provider);
                return type == MessageType.QUERY && extension != null ? nativeRegistry.andThen(extension) : nativeRegistry;
            }
        };
        return (DefaultFluxzero) builder.makeApplicationInstance(false).disableShutdownHook().disableKeepalive()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .disableScheduledCommandHandler().build(client);
    }
}
