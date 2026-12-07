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

package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.common.TestTask;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.ShutdownStatus;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GracefulSpringShutdownTest {
    private AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.register(FluxzeroSpringConfig.class);
        context.registerBean(FluxzeroCustomizer.class, () -> builder -> builder.makeApplicationInstance(false)
                .disableKeepalive().disableApplicationLifecycleMetrics().disableCacheEvictionMetrics()
                .disableTrackingMetrics().disableScheduledCommandHandler().shutdownTimeout(Duration.ofSeconds(10)));
        return context;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void springOwnsTheFinalCustomBuilderShutdownHookPolicy(boolean replaceInCustomizer) {
        var context = new AnnotationConfigApplicationContext();
        var builder = org.mockito.Mockito.spy(DefaultFluxzero.builder());
        context.register(FluxzeroSpringConfig.class);
        if (!replaceInCustomizer) {
            context.registerBean(io.fluxzero.sdk.configuration.FluxzeroBuilder.class, () -> builder);
        }
        context.registerBean(FluxzeroCustomizer.class, () -> original ->
                (replaceInCustomizer ? builder : original).makeApplicationInstance(false).disableKeepalive()
                        .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                        .disableScheduledCommandHandler());
        try (context) {
            context.refresh();
            var order = org.mockito.Mockito.inOrder(builder);
            order.verify(builder).disableShutdownHook();
            order.verify(builder).build(org.mockito.ArgumentMatchers.any(io.fluxzero.sdk.configuration.client.Client.class));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void managedSpringInstanceDrainsBeforeBeanDestructionAndClosesAfterIt(boolean proxied) throws Exception {
        assertManagedLifecycle(proxied, false);
    }

    @Test
    void asynchronousEventMulticasterCannotMoveDrainPastBeanDestruction() throws Exception {
        assertManagedLifecycle(false, true);
    }

    private void assertManagedLifecycle(boolean proxied, boolean asynchronousCloseEvents) throws Exception {
        var context = context();
        var asynchronous = new java.util.concurrent.atomic.AtomicBoolean();
        if (asynchronousCloseEvents) {
            context.registerBean("applicationEventMulticaster",
                    org.springframework.context.event.SimpleApplicationEventMulticaster.class, () -> {
                        var multicaster = new org.springframework.context.event.SimpleApplicationEventMulticaster();
                        multicaster.setTaskExecutor(task -> {
                            if (asynchronous.get()) { Thread.ofVirtual().start(task); } else { task.run(); }
                        });
                        return multicaster;
                    });
        }
        if (proxied) {
            context.registerBean(org.springframework.beans.factory.config.BeanPostProcessor.class, () ->
                    new org.springframework.beans.factory.config.BeanPostProcessor() {
                        @Override
                        public Object postProcessAfterInitialization(Object bean, String name) {
                            return bean instanceof Fluxzero
                                    ? new org.springframework.aop.framework.ProxyFactory(bean).getProxy() : bean;
                        }
                    });
        }
        var release = new CompletableFuture<String>();
        var entered = new CountDownLatch(1);
        context.registerBean(Dependency.class);
        context.registerBean("handler", Object.class, () -> new Object() {
            @HandleCommand CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                entered.countDown();
                var app = context.getBean(Fluxzero.class);
                return release.thenApply(message.captureContext().wrap(value ->
                        value + ":" + app.queryGateway().sendAndWait(1L)));
            }
        });
        context.refresh();
        asynchronous.set(true);
        Fluxzero app = context.getBean(Fluxzero.class);
        Dependency dependency = context.getBean(Dependency.class);
        dependency.app = app;
        try {
            var response = app.commandGateway().send("accepted");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try (var close = new TestTask(context::close, () -> release.complete("finished"))) {
                close.awaitBlockedIn(FluxzeroSpringConfig.class, "handle", Duration.ofSeconds(5));
                assertFalse(dependency.destroyed);
                release.complete("finished");
                assertEquals("finished:dependency", response.get(5, TimeUnit.SECONDS));
                close.awaitCompletion(Duration.ofSeconds(5));
            }
            assertTrue(dependency.destroyed);
            assertEquals(ShutdownStatus.Phase.DRAINING, dependency.destructionPhase);
            assertTrue(dependency.newDispatchRejected);
            assertEquals(ShutdownOutcome.Result.COMPLETED, app.shutdown().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS).result());
        } finally {
            release.complete("finished");
            context.close();
            app.close(true);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void externallyOwnedInstanceIsNotDrainedOrClosedBySpring(boolean drainConfigured) {
        var builder = DefaultFluxzero.builder();
        if (drainConfigured) { builder.shutdownTimeout(Duration.ofSeconds(10)); }
        var fixture = TestFixture.create(builder);
        Fluxzero app = fixture.getFluxzero();
        app.queryGateway().registerHandler(new Object() {
            @HandleQuery @LocalHandler String handle(Long ignored) { return "externally owned"; }
        });
        try (var context = context()) {
            context.registerBean("externalFluxzero", Fluxzero.class, () -> app,
                                 definition -> definition.setDestroyMethodName(""));
            context.refresh();
            context.close();
            assertEquals(ShutdownStatus.Phase.ACTIVE, app.shutdownStatus().phase());
            assertEquals("externally owned", app.queryGateway().sendAndWait(1L));
        } finally {
            app.close(true);
        }
    }

    @Test
    void externalOwnerPreparesThenDestroysBeansThenClosesTheSdk() throws Exception {
        var app = (DefaultFluxzero) DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
                .disableShutdownHook().makeApplicationInstance(false).disableKeepalive()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .disableScheduledCommandHandler().build(io.fluxzero.sdk.configuration.client.LocalClient.newInstance(null));
        var release = new CompletableFuture<String>();
        var entered = new CountDownLatch(1);
        try (var context = context()) {
            context.registerBean("externalFluxzero", Fluxzero.class, () -> app,
                                 definition -> definition.setDestroyMethodName(""));
            context.registerBean(Dependency.class);
            context.registerBean("handler", Object.class, () -> new Object() {
                @HandleCommand CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                    entered.countDown();
                    return release.thenApply(message.captureContext().wrap(value ->
                            value + ":" + app.queryGateway().sendAndWait(1L)));
                }
            });
            context.refresh();
            var dependency = context.getBean(Dependency.class);
            dependency.app = app;
            var result = app.commandGateway().send("accepted");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var prepared = app.prepareShutdown().toCompletableFuture();
            assertFalse(prepared.isDone());
            assertFalse(dependency.destroyed);
            release.complete("finished");
            assertEquals("finished:dependency", result.get(5, TimeUnit.SECONDS));
            prepared.get(5, TimeUnit.SECONDS);
            assertFalse(dependency.destroyed);
            context.close();
            assertTrue(dependency.destroyed);
            assertEquals(ShutdownStatus.Phase.DRAINING, dependency.destructionPhase);
            app.close();
            assertEquals(ShutdownOutcome.Result.COMPLETED,
                         app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
        } finally {
            release.complete("finished");
            app.close(true);
        }
    }

    @Test
    void managedBoundedShutdownRejectsAnUnobservableCustomHandlerRegistry() {
        try (var context = context()) {
            context.registerBean(SpringHandlerRegistry.class,
                    () -> org.mockito.Mockito.mock(SpringHandlerRegistry.class));
            var failure = assertThrows(IllegalStateException.class, context::refresh);
            assertTrue(failure.getMessage().contains("bounded shutdown completion"));
        }
    }

    @Test
    void synchronousSpringClosureFromAcceptedWorkIsAnExplicitFailedShutdown() throws Exception {
        var context = context();
        @LocalHandler class Handler {
            @HandleCommand String handle(String ignored) {
                context.close();
                return "closed";
            }
        }
        context.registerBean(Handler.class, Handler::new);
        context.refresh();
        Fluxzero app = context.getBean(Fluxzero.class);
        try {
            assertEquals("closed", app.commandGateway().sendAndWait("self"));
            var result = app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.FAILED, result.result());
            assertTrue(result.failureTypes().contains(IllegalStateException.class.getName()));
            assertFalse(context.isActive());
        } finally {
            context.close();
            app.close(true);
        }
    }

    @LocalHandler
    static class Dependency implements DisposableBean {
        Fluxzero app;
        boolean destroyed;
        boolean newDispatchRejected;
        ShutdownStatus.Phase destructionPhase;

        @HandleQuery String handle(Long ignored) {
            assertFalse(destroyed);
            return "dependency";
        }

        @Override
        public void destroy() {
            destroyed = true;
            destructionPhase = app.shutdownStatus().phase();
            newDispatchRejected = assertThrows(IllegalStateException.class,
                    () -> app.queryGateway().sendAndWait(1L)) != null;
        }
    }
}
