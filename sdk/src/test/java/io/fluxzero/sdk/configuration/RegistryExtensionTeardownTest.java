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
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.RepositoryProvider;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RegistryExtensionTeardownTest {
    @Test
    void registrationWhoseFactoryStartedBeforeTeardownCannotEnterTheRetiredRegistry() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var handler = new Handler<DeserializingMessage>() {
            public Class<?> getTargetClass() { return Object.class; }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) { return Optional.empty(); }
        };
        var registry = new LocalHandlerRegistry((target, filter, interceptors) -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
            return Optional.of(handler);
        }, (message, type, topic) -> message);
        try (var registration = new io.fluxzero.common.TestTask(
                () -> assertThrows(IllegalStateException.class, () -> registry.registerHandler(new Object())),
                release::countDown)) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            registry.prepareLocalHandlerTeardown();
            registry.retireLocalHandlers();
            release.countDown();
            registration.awaitCompletion(java.time.Duration.ofSeconds(5));
            assertTrue(registry.getLocalHandlers().isEmpty());
        }
    }

    @Test
    void cancellationInCustomEqualityCannotRemoveTheRetiredMatchingGuard() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var published = new java.util.concurrent.atomic.AtomicInteger();
        try (var app = create(new DefaultFluxzero.Builder())) {
            app.client().monitorDispatch((type, topic, namespace, messages) -> published.addAndGet(messages.size()),
                                         MessageType.QUERY);
            var method = LocalHandlerTeardownTest.QueryHandler.class.getDeclaredMethod(
                    "handle", LocalHandlerTeardownTest.Lookup.class);
            var handler = new Handler<DeserializingMessage>() {
                public Class<?> getTargetClass() { return LocalHandlerTeardownTest.QueryHandler.class; }
                public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                    return message.getPayload() instanceof LocalHandlerTeardownTest.Lookup
                            ? Optional.of(HandlerInvoker.noOp(getTargetClass(), method)) : Optional.empty();
                }
                @Override
                public boolean equals(Object other) {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                    return this == other;
                }
                @Override
                public int hashCode() { return System.identityHashCode(this); }
            };
            var handle = app.queryGateway().registerHandler(handler);
            assertNull(app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            try (var cancellation = new io.fluxzero.common.TestTask(handle::cancel, release::countDown)) {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                app.prepareHandlerTeardown(Registration.noOp());
                release.countDown();
                cancellation.awaitCompletion(java.time.Duration.ofSeconds(5));
                assertThrows(IllegalStateException.class,
                             () -> app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
                assertEquals(0, published.get());
            }
        }
    }

    @Test
    void terminalMetadataNoMatchCannotCacheAwayALaterMatchOfTheSamePayloadType() throws Exception {
        var published = new java.util.concurrent.atomic.AtomicInteger();
        try (var app = create(new DefaultFluxzero.Builder())) {
            app.client().monitorDispatch((type, topic, namespace, messages) -> published.addAndGet(messages.size()),
                                         MessageType.CUSTOM);
            var gateway = app.customGateway("metadata");
            var method = LocalHandlerTeardownTest.QueryHandler.class.getDeclaredMethod(
                    "handle", LocalHandlerTeardownTest.Lookup.class);
            var handler = new Handler<DeserializingMessage>() {
                public Class<?> getTargetClass() { return LocalHandlerTeardownTest.QueryHandler.class; }
                public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                    return message.getPayload() instanceof LocalHandlerTeardownTest.Lookup
                           && "yes".equals(message.getMetadata().get("flag"))
                            ? Optional.of(HandlerInvoker.noOp(getTargetClass(), method)) : Optional.empty();
                }
            };
            var handle = gateway.registerHandler(handler);
            var matching = new io.fluxzero.sdk.common.Message(new LocalHandlerTeardownTest.Lookup())
                    .addMetadata("flag", "yes");
            assertNull(gateway.sendAndWait(matching));
            app.prepareHandlerTeardown(handle);
            gateway.sendAndForget(io.fluxzero.common.Guarantee.STORED, matching.addMetadata("flag", "no")).join();
            assertEquals(1, published.get());
            assertThrows(IllegalStateException.class, () -> gateway.sendAndWait(matching));
            assertEquals(1, published.get());
        }
    }

    @Test
    void customHandlerEqualityMayRegisterFromAnotherThreadDuringCancellation() {
        var registry = new LocalHandlerRegistry((target, filter, interceptors) -> Optional.empty(),
                                                (message, type, topic) -> message);
        var nested = new Handler<DeserializingMessage>() {
            public Class<?> getTargetClass() { return Object.class; }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) { return Optional.empty(); }
        };
        var target = new Handler<DeserializingMessage>() {
            public Class<?> getTargetClass() { return Object.class; }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) { return Optional.empty(); }
            @Override
            public boolean equals(Object other) {
                var registered = new CompletableFuture<Void>();
                Thread.ofVirtual().start(() -> {
                    try {
                        registry.registerHandler(nested);
                        registered.complete(null);
                    } catch (Throwable failure) { registered.completeExceptionally(failure); }
                });
                try { registered.get(5, TimeUnit.SECONDS); }
                catch (Exception failure) { throw new AssertionError(failure); }
                return this == other;
            }
            @Override
            public int hashCode() { return System.identityHashCode(this); }
        };
        registry.registerHandler(target).cancel();
        assertEquals(1, registry.getLocalHandlers().size());
        assertSame(nested, registry.getLocalHandlers().getFirst());
    }

    @Test
    void plainCloseKeepsAcceptedLocalContinuationsUsableDuringTheExistingGatewayGrace() throws Exception {
        var builder = new CapturingBuilder();
        try (var app = create(builder)) {
            var release = new CompletableFuture<Void>();
            var graceStarted = new java.util.concurrent.CountDownLatch(1);
            var finishGrace = new java.util.concurrent.CountDownLatch(1);
            var closing = new java.util.concurrent.atomic.AtomicBoolean();
            builder.command.withShutdownTimeout(() -> {
                if (closing.get()) {
                    graceStarted.countDown();
                    try { assertTrue(finishGrace.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException error) { throw new AssertionError(error); }
                }
                return java.time.Duration.ofSeconds(2);
            });
            app.registerHandlers(new Object() {
                @io.fluxzero.sdk.tracking.handling.LocalHandler
                @io.fluxzero.sdk.tracking.handling.HandleCommand
                CompletableFuture<String> handle(LocalHandlerTeardownTest.Command ignored,
                                                 DeserializingMessage message) {
                    return release.thenApply(message.captureContext().wrap(value ->
                            app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup())));
                }

                @io.fluxzero.sdk.tracking.handling.LocalHandler
                @io.fluxzero.sdk.tracking.handling.HandleQuery
                String handle(LocalHandlerTeardownTest.Lookup ignored) { return "local"; }
            });
            CompletableFuture<String> response = app.commandGateway().send(new LocalHandlerTeardownTest.Command());
            assertFalse(response.isDone());
            closing.set(true);
            try (var close = new io.fluxzero.common.TestTask(() -> app.close(true), () -> {
                release.complete(null);
                finishGrace.countDown();
            })) {
                assertTrue(graceStarted.await(5, TimeUnit.SECONDS));
                release.complete(null);
                assertEquals("local", response.get(5, TimeUnit.SECONDS));
                finishGrace.countDown();
                close.awaitCompletion(java.time.Duration.ofSeconds(5));
            }
        }
    }

    @Test
    void retiredFirstRegistryCannotBeBypassedByASecondPayloadFirstRegistry() {
        var fallback = mock(HandlerRegistry.class, CALLS_REAL_METHODS);
        doReturn(Registration.noOp()).when(fallback).registerHandler(any());
        doReturn(Registration.noOp()).when(fallback).registerHandler(any(), any());
        when(fallback.supportsDeferredExternalization()).thenReturn(true);
        doReturn(Optional.of(CompletableFuture.completedFuture("fallback"))).when(fallback).handle(any());
        doReturn(Optional.of(CompletableFuture.completedFuture("fallback"))).when(fallback).handle(any(), anyBoolean());
        when(fallback.handleLocal(any())).thenAnswer(invocation -> {
            ((io.fluxzero.sdk.tracking.handling.LocalExecution) invocation.getArgument(0)).complete("fallback");
            return true;
        });
        var builder = new DefaultFluxzero.Builder() {
            @Override
            protected HandlerRegistry localHandlerRegistry(
                    MessageType type, Map<MessageType, HandlerDecorator> decorators,
                    List<ParameterResolver<? super DeserializingMessage>> resolvers,
                    Map<MessageType, DispatchInterceptor> dispatch,
                    Function<Class<?>, HandlerRepository> repositories, RepositoryProvider provider) {
                var nativeRegistry = super.localHandlerRegistry(type, decorators, resolvers, dispatch,
                                                                repositories, provider);
                return type == MessageType.QUERY ? nativeRegistry.orThen(fallback) : nativeRegistry;
            }
        };
        builder.registerUserProvider(new io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider(
                new io.fluxzero.sdk.tracking.handling.authentication.MockUser("teardown")));
        try (var app = create(builder)) {
            var registration = app.queryGateway().registerHandler(new LocalHandlerTeardownTest.QueryHandler());
            assertEquals("local", app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            app.prepareHandlerTeardown(registration);
            assertThrows(IllegalStateException.class,
                         () -> app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            verify(fallback, never()).handleLocal(any());
            assertEquals("fallback", app.queryGateway().sendAndWait(1L));
            verify(fallback).handleLocal(any());
        }
    }

    @Test
    void terminalSelectionRetainsCurrentMessageBindingForCustomHandlers() throws Exception {
        try (var app = create(new DefaultFluxzero.Builder())) {
            var method = LocalHandlerTeardownTest.QueryHandler.class.getDeclaredMethod(
                    "handle", LocalHandlerTeardownTest.Lookup.class);
            var handler = new Handler<DeserializingMessage>() {
                public Class<?> getTargetClass() { return LocalHandlerTeardownTest.QueryHandler.class; }
                public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                    return DeserializingMessage.getCurrent() == message
                           && message.getPayload() instanceof LocalHandlerTeardownTest.Lookup
                            ? Optional.of(HandlerInvoker.noOp(getTargetClass(), method)) : Optional.empty();
                }
            };
            var registration = app.queryGateway().registerHandler(handler);
            assertNull(app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            app.prepareHandlerTeardown(registration);
            assertThrows(IllegalStateException.class,
                         () -> app.queryGateway().sendAndWait(new LocalHandlerTeardownTest.Lookup()));
            assertThrows(IllegalStateException.class,
                         () -> app.queryGateway().sendAndWait(new io.fluxzero.sdk.common.Message(
                                 new LocalHandlerTeardownTest.Lookup())));
        }
    }

    @Test
    void handlerFactoryMayRegisterOnAnotherThreadWithoutHoldingTheRegistryLock() {
        var nested = new Handler<DeserializingMessage>() {
            public Class<?> getTargetClass() { return Object.class; }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) { return Optional.empty(); }
        };
        var owner = new java.util.concurrent.atomic.AtomicReference<LocalHandlerRegistry>();
        HandlerFactory factory = (target, filter, interceptors) -> {
            var completion = new CompletableFuture<Void>();
            Thread.ofVirtual().start(() -> {
                try {
                    owner.get().registerHandler(nested);
                    completion.complete(null);
                } catch (Throwable failure) { completion.completeExceptionally(failure); }
            });
            try { completion.get(5, TimeUnit.SECONDS); }
            catch (Exception failure) { throw new AssertionError(failure); }
            return Optional.empty();
        };
        var registry = new LocalHandlerRegistry(factory, (message, type, topic) -> message);
        owner.set(registry);
        registry.registerHandler(new Object());
        assertEquals(List.of(nested), registry.getLocalHandlers());
    }

    @Test
    void mergedHooksRetainBothFailuresAndAttemptBothDelegates() {
        var first = mock(HandlerRegistry.class, CALLS_REAL_METHODS);
        var second = mock(HandlerRegistry.class, CALLS_REAL_METHODS);
        var primary = new IllegalArgumentException("first hook");
        var secondary = new IllegalStateException("second hook");
        for (Consumer<HasLocalHandlers> hook : List.<Consumer<HasLocalHandlers>>of(
                HasLocalHandlers::prepareLocalHandlerTeardown, HasLocalHandlers::retireLocalHandlers)) {
            reset(first, second);
            doThrow(primary).when(first).prepareLocalHandlerTeardown();
            doThrow(secondary).when(second).prepareLocalHandlerTeardown();
            doThrow(primary).when(first).retireLocalHandlers();
            doThrow(secondary).when(second).retireLocalHandlers();
            assertSame(primary, assertThrows(IllegalArgumentException.class,
                                            () -> hook.accept(first.orThen(second))));
        }
        assertEquals(List.of(secondary, secondary), List.of(primary.getSuppressed()));
    }

    private static DefaultFluxzero create(DefaultFluxzero.Builder builder) {
        return (DefaultFluxzero) builder.makeApplicationInstance(false).disableShutdownHook().disableKeepalive()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .disableScheduledCommandHandler().build(LocalClient.newInstance(null));
    }

    private static class CapturingBuilder extends DefaultFluxzero.Builder {
        io.fluxzero.sdk.publishing.DefaultGenericGateway command;

        @Override
        protected io.fluxzero.sdk.publishing.GenericGateway createRequestGateway(
                io.fluxzero.sdk.configuration.client.Client client, MessageType type, String topic,
                io.fluxzero.sdk.publishing.RequestHandler requestHandler,
                Map<MessageType, DispatchInterceptor> dispatch, Map<MessageType, HandlerDecorator> decorators,
                List<ParameterResolver<? super DeserializingMessage>> resolvers,
                Function<Class<?>, HandlerRepository> repositories, RepositoryProvider provider,
                io.fluxzero.sdk.tracking.handling.ResponseMapper mapper) {
            var gateway = super.createRequestGateway(client, type, topic, requestHandler, dispatch, decorators,
                                                     resolvers, repositories, provider, mapper);
            if (type == MessageType.COMMAND) {
                command = (io.fluxzero.sdk.publishing.DefaultGenericGateway) gateway;
            }
            return gateway;
        }
    }
}
