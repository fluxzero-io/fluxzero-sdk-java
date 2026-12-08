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
 *
 */

package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.SimpleApplicationEventMulticaster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.spy;

/**
 * Verifies that a Spring-managed application finishes accepted work while its local handlers and their dependencies
 * are still available, then shuts Fluxzero down, and only then lets Spring destroy the beans.
 */
class SpringShutdownOrderTest {

    @Test
    void acceptedWorkKeepsLocalHandlersAndDependenciesWhileShutdownAwaitsIt() throws Exception {
        assertAcceptedWorkFinishesLocally(new AnnotationConfigApplicationContext(), () -> {});
    }

    @Test
    void asynchronousContextEventsDoNotDelayShutdownPastBeanDestruction() throws Exception {
        var context = new AnnotationConfigApplicationContext();
        // Once enabled, asynchronously delivered context events arrive only after the dependency was destroyed.
        AtomicReference<CountDownLatch> dependencyDestroyed = new AtomicReference<>();
        context.registerBean("applicationEventMulticaster", SimpleApplicationEventMulticaster.class, () -> {
            var multicaster = new SimpleApplicationEventMulticaster();
            multicaster.setTaskExecutor(task -> {
                CountDownLatch destroyed = dependencyDestroyed.get();
                if (destroyed == null) {
                    task.run();
                } else {
                    Thread.ofVirtual().start(() -> {
                        try {
                            destroyed.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        task.run();
                    });
                }
            });
            return multicaster;
        });
        assertAcceptedWorkFinishesLocally(
                context, () -> dependencyDestroyed.set(context.getBean(Dependency.class).destroyedSignal));
    }

    private void assertAcceptedWorkFinishesLocally(AnnotationConfigApplicationContext context, Runnable beforeClose)
            throws Exception {
        Thread continuation;
        Work work;
        CompletableFuture<String> answer = new CompletableFuture<>();
        List<MessageType> remoteDispatches = new CopyOnWriteArrayList<>();
        try {
            context.register(Config.class);
            context.refresh();
            Fluxzero fluxzero = context.getBean(Fluxzero.class);
            work = context.getBean(Work.class);

            fluxzero.commandGateway().sendAndForget(new StartWork());
            assertTrue(work.accepted.await(10, TimeUnit.SECONDS), "The command was not handled");
            fluxzero.client().getGatewayClient(MessageType.QUERY)
                    .registerMonitor(messages -> remoteDispatches.add(MessageType.QUERY));

            // The accepted work continues only once shutdown is waiting for its result.
            continuation = Thread.ofVirtual().start(() -> {
                try {
                    work.shutdownAwaitsResult.await();
                    fluxzero.queryGateway().send(new GetAnswer()).whenComplete((result, error) -> {
                        if (error == null) {
                            answer.complete((String) result);
                            work.result.complete((String) result);
                        } else {
                            answer.completeExceptionally(error);
                            work.result.completeExceptionally(error);
                        }
                    });
                } catch (Throwable e) {
                    answer.completeExceptionally(e);
                    work.result.completeExceptionally(e);
                }
            });
            beforeClose.run();
        } catch (Throwable e) {
            context.close();
            throw e;
        }

        context.close();

        assertTrue(continuation.join(Duration.ofSeconds(30)), "Shutdown never awaited the accepted work");
        assertFalse(work.shutdownWaitTimedOut.get(), "Shutdown stopped waiting before the accepted work finished");
        assertEquals(List.of(), remoteDispatches, "The follow-up query left the application");
        assertTrue(answer.isDone(), "Shutdown did not wait for the follow-up query of accepted work");
        assertEquals("dependency available", answer.get());
    }

    @Test
    void beforeShutdownTaskCanStillPublishAndUseLocalHandlers() {
        List<MessageType> published = new CopyOnWriteArrayList<>();
        AtomicReference<Object> answer = new AtomicReference<>();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Config.class);
            context.refresh();
            Fluxzero fluxzero = context.getBean(Fluxzero.class);
            fluxzero.client().getGatewayClient(MessageType.EVENT)
                    .registerMonitor(messages -> published.add(MessageType.EVENT));
            fluxzero.beforeShutdown(() -> {
                answer.set(fluxzero.queryGateway().sendAndWait(new GetAnswer()));
                fluxzero.eventGateway().publish("cleanup");
            });
        }
        assertEquals("dependency available", answer.get());
        assertEquals(List.of(MessageType.EVENT), published);
    }

    @Test
    void messagesAfterShutdownAreRejectedInsteadOfLeavingTheApplication() {
        List<MessageType> remoteDispatches = new CopyOnWriteArrayList<>();
        CleanupBean cleanup;
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Config.class, CleanupConfig.class);
            context.refresh();
            cleanup = context.getBean(CleanupBean.class);
            Client client = context.getBean(Fluxzero.class).client();
            for (MessageType type : List.of(MessageType.QUERY, MessageType.EVENT)) {
                client.getGatewayClient(type).registerMonitor(messages -> remoteDispatches.add(type));
            }
        }
        assertEquals(List.of(), remoteDispatches, "A message left the application after shutdown");
        assertInstanceOf(IllegalStateException.class, cleanup.requestFailure.get(),
                         "A request after shutdown was not rejected");
        assertInstanceOf(IllegalStateException.class, rootCause(cleanup.publicationFailure.get()),
                         "A publication after shutdown was not rejected");
    }

    private static Throwable rootCause(Throwable error) {
        while (error != null && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    @Test
    void externallyOwnedInstanceKeepsTrackingAfterTheContextCloses() throws Exception {
        Fluxzero fluxzero = DefaultFluxzero.builder().disableShutdownHook().build(LocalClient.newInstance());
        try {
            ExternalConfig.fluxzero.set(fluxzero);
            try (var context = new AnnotationConfigApplicationContext()) {
                context.register(ExternalConfig.class);
                context.refresh();
            }
            CountDownLatch handled = new CountDownLatch(1);
            fluxzero.registerHandlers(new Object() {
                @HandleCommand
                void handle(StartWork command) {
                    handled.countDown();
                }
            });
            fluxzero.commandGateway().sendAndForget(new StartWork());
            assertTrue(handled.await(10, TimeUnit.SECONDS), "The owner's instance stopped tracking");
        } finally {
            ExternalConfig.fluxzero.remove();
            fluxzero.close();
        }
    }

    @Test
    void applicationSuppliedBuilderGetsNoJvmShutdownHook() {
        FluxzeroBuilder builder = spy(DefaultFluxzero.builder());
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(FluxzeroBuilder.class, () -> builder);
            context.register(FluxzeroSpringConfig.class);
            context.refresh();
            context.getBean(Fluxzero.class);
        }
        InOrder order = inOrder(builder);
        order.verify(builder).disableShutdownHook();
        order.verify(builder).build(any(Client.class));
    }

    @Test
    void builderReplacedByCustomizerGetsNoJvmShutdownHook() {
        FluxzeroBuilder replacement = spy(DefaultFluxzero.builder());
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(FluxzeroCustomizer.class, () -> ignored -> replacement);
            context.register(FluxzeroSpringConfig.class);
            context.refresh();
            context.getBean(Fluxzero.class);
        }
        InOrder order = inOrder(replacement);
        order.verify(replacement).disableShutdownHook();
        order.verify(replacement).build(any(Client.class));
    }

    record StartWork() {
    }

    record GetAnswer() {
    }

    /**
     * Result of the accepted command; reports when shutdown starts waiting for it or for a stage derived from it.
     */
    static class PendingResult<T> extends CompletableFuture<T> {
        private final CountDownLatch awaited;
        private final AtomicBoolean timedOut;

        PendingResult(CountDownLatch awaited, AtomicBoolean timedOut) {
            this.awaited = awaited;
            this.timedOut = timedOut;
        }

        @Override
        public T get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            awaited.countDown();
            try {
                return super.get(timeout, unit);
            } catch (TimeoutException e) {
                timedOut.set(true);
                throw e;
            }
        }

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            return new PendingResult<>(awaited, timedOut);
        }
    }

    static class Work {
        final CountDownLatch accepted = new CountDownLatch(1);
        final CountDownLatch shutdownAwaitsResult = new CountDownLatch(1);
        final AtomicBoolean shutdownWaitTimedOut = new AtomicBoolean();
        final PendingResult<String> result = new PendingResult<>(shutdownAwaitsResult, shutdownWaitTimedOut);
    }

    static class Dependency implements DisposableBean {
        final CountDownLatch destroyedSignal = new CountDownLatch(1);

        String describe() {
            return destroyedSignal.getCount() == 0 ? "dependency destroyed" : "dependency available";
        }

        @Override
        public void destroy() {
            destroyedSignal.countDown();
        }
    }

    static class WorkHandler {
        private final Work work;

        WorkHandler(Work work) {
            this.work = work;
        }

        @HandleCommand
        CompletableFuture<String> handle(StartWork command) {
            work.accepted.countDown();
            return work.result;
        }
    }

    @LocalHandler
    static class AnswerHandler {
        private final Dependency dependency;

        AnswerHandler(Dependency dependency) {
            this.dependency = dependency;
        }

        @HandleQuery
        String handle(GetAnswer query) {
            return dependency.describe();
        }
    }

    static class CleanupBean implements DisposableBean {
        private final Fluxzero fluxzero;

        CleanupBean(Fluxzero fluxzero) {
            this.fluxzero = fluxzero;
        }

        final AtomicReference<Throwable> requestFailure = new AtomicReference<>();
        final AtomicReference<Throwable> publicationFailure = new AtomicReference<>();

        @Override
        public void destroy() {
            // Spring has not destroyed the query handler's dependency yet, but Fluxzero has already shut down.
            try {
                fluxzero.queryGateway().send(new GetAnswer()).get(10, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                requestFailure.set(e.getCause());
            } catch (Throwable e) {
                requestFailure.set(e);
            }
            try {
                fluxzero.eventGateway().publish(Guarantee.SENT, "cleanup").get(10, TimeUnit.SECONDS);
            } catch (Throwable e) {
                publicationFailure.set(e);
            }
        }
    }

    // The configurations below are registered explicitly; they are not stereotyped, so component scans of other
    // tests in this package do not pick them up.
    static class CleanupConfig {
        @Bean
        CleanupBean cleanupBean(Fluxzero fluxzero) {
            return new CleanupBean(fluxzero);
        }
    }

    @Import(FluxzeroSpringConfig.class)
    static class ExternalConfig {
        static final ThreadLocal<Fluxzero> fluxzero = new ThreadLocal<>();

        @Bean(destroyMethod = "")
        @Primary
        Fluxzero externalFluxzero() {
            return fluxzero.get();
        }
    }

    @Import(FluxzeroSpringConfig.class)
    static class Config {
        @Bean
        FluxzeroCustomizer isolatedInstance() {
            return builder -> builder.makeApplicationInstance(false);
        }

        @Bean
        Work work() {
            return new Work();
        }

        @Bean
        Dependency dependency() {
            return new Dependency();
        }

        @Bean
        WorkHandler workHandler(Work work) {
            return new WorkHandler(work);
        }

        @Bean
        AnswerHandler answerHandler(Dependency dependency) {
            return new AnswerHandler(dependency);
        }
    }
}
