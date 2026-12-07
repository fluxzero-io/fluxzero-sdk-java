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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.TestTask;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DefaultSpringTeardownTest {
    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
                "false,false,true", "true,true,true"})
    void acceptedContinuationCannotFallBackRemotelyAfterLocalDependencyTeardown(
            boolean proxied, boolean asynchronousEvents, boolean customRegistration) throws Exception {
        var client = spy(LocalClient.newInstance(null));
        var queryClient = spy(client.getGatewayClient(MessageType.QUERY));
        doReturn(queryClient).when(client).getGatewayClient(MessageType.QUERY, null);
        var context = new AnnotationConfigApplicationContext();
        context.register(FluxzeroSpringConfig.class);
        var asynchronous = new java.util.concurrent.atomic.AtomicBoolean();
        if (asynchronousEvents) {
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
        var registrationCancelled = new java.util.concurrent.atomic.AtomicBoolean();
        if (customRegistration) {
            context.registerBean(SpringHandlerRegistry.class, () -> handlers -> {
                var registration = context.getBean(Fluxzero.class).registerHandlers(handlers);
                return () -> {
                    registration.cancel();
                    registrationCancelled.set(true);
                };
            });
        }
        context.registerBean(Client.class, () -> client, definition -> definition.setDestroyMethodName(""));
        context.registerBean(FluxzeroCustomizer.class, () -> builder -> builder.makeApplicationInstance(false)
                .disableKeepalive().disableApplicationLifecycleMetrics().disableCacheEvictionMetrics()
                .disableTrackingMetrics().disableScheduledCommandHandler()
                .configureDefaultConsumer(MessageType.COMMAND, c -> c.toBuilder().threads(1)
                        .handlingMode(ConsumerHandlingMode.ASYNC).awaitAsyncResults(false).build()));
        var release = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var followUp = new AtomicReference<CompletableFuture<String>>();
        var dependency = new Dependency();
        context.registerBean(Dependency.class, () -> dependency);
        context.registerBean("commandHandler", Object.class, () -> new Object() {
            @HandleCommand
            CompletableFuture<String> handle(String ignored, DeserializingMessage message) {
                var app = context.getBean(Fluxzero.class);
                var result = release.thenCompose(message.captureContext().wrap(value -> {
                    CompletableFuture<String> query;
                    try {
                        query = app.queryGateway().send(new Lookup());
                    } catch (Throwable error) {
                        query = CompletableFuture.failedFuture(error);
                    }
                    followUp.set(query);
                    return query;
                }));
                entered.countDown();
                return result;
            }
        });
        context.refresh();
        asynchronous.set(true);
        var app = context.getBean(Fluxzero.class);
        try {
            assertEquals("dependency", app.queryGateway().sendAndWait(new Lookup()));
            clearInvocations(queryClient);
            var response = app.commandGateway().send("accepted");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try (var close = new TestTask(context::close, () -> {
                var query = followUp.get();
                if (query != null) {
                    query.completeExceptionally(new java.util.concurrent.CancellationException("Test cleanup"));
                }
                dependency.finishDestroy.countDown();
            })) {
                assertTrue(dependency.destroyStarted.await(5, TimeUnit.SECONDS));
                if (customRegistration) { assertTrue(registrationCancelled.get()); }
                release.complete(null);
                assertNotNull(followUp.get());
                assertAll(() -> assertTrue(followUp.get().isCompletedExceptionally(),
                                           "A removed local dependency must fail explicitly"),
                          () -> verify(queryClient, never()).append(any(Guarantee.class), any(SerializedMessage[].class)));
                assertThrows(java.util.concurrent.ExecutionException.class,
                             () -> response.get(5, TimeUnit.SECONDS));
                dependency.finishDestroy.countDown();
                close.awaitCompletion(Duration.ofSeconds(5));
            }
        } finally {
            release.complete(null);
            dependency.finishDestroy.countDown();
            context.close();
            app.close(true);
        }
    }

    record Lookup() {}

    static class Dependency implements DisposableBean {
        final CountDownLatch destroyStarted = new CountDownLatch(1);
        final CountDownLatch finishDestroy = new CountDownLatch(1);

        @LocalHandler
        @HandleQuery
        String handle(Lookup ignored) { return "dependency"; }

        @Override
        public void destroy() throws Exception {
            destroyStarted.countDown();
            assertTrue(finishDestroy.await(5, TimeUnit.SECONDS));
        }
    }
}
