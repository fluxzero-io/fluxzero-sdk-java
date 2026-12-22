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

package io.fluxzero.sdk.tracking.metrics;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Isolated("Replaces the global Fluxzero application")
class LocalHandlerMetricsTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asyncCompletionBelongsToTheOriginalApplication(boolean closeOwner) {
        verifyApplicationSwitch(false, closeOwner ? Completion.AFTER_SHUTDOWN : Completion.SUCCESS);
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    void applicationChangesBeforeHandlerReturns(Completion completion) {
        verifyApplicationSwitch(true, completion);
    }

    private enum Completion { SUCCESS, FAILURE, AFTER_SHUTDOWN }

    private void verifyApplicationSwitch(boolean switchDuringHandling, Completion completion) {
        var pending = new CompletableFuture<Void>();
        var first = new ArrayList<Observation>();
        var second = new ArrayList<Observation>();
        var previous = Fluxzero.applicationInstance.get();
        try (var replacement = applicationRecording(second); var owner = applicationRecording(first)) {
            owner.registerHandlers(new Object() {
                @HandleEvent
                @LocalHandler(logMetrics = true)
                CompletableFuture<Void> handle(String event) {
                    assertSame(owner, Fluxzero.get());
                    if (switchDuringHandling) {
                        Fluxzero.applicationInstance.set(replacement);
                    }
                    return pending;
                }
            });
            Fluxzero.publishEvent("created");
            assertNull(Fluxzero.instance.get());
            assertSame(switchDuringHandling ? replacement : owner, Fluxzero.get());
            assertEquals(1, first.size());
            var handled = first.getFirst();
            assertSame(owner, handled.application());
            assertEquals(owner.client().id(), handled.message().getMetadata().get("$clientId"));
            assertFalse(assertInstanceOf(HandleMessageEvent.class, handled.message().getPayload()).isCompleted());

            if (completion == Completion.AFTER_SHUTDOWN) {
                owner.close();
            }
            if (!switchDuringHandling) {
                Fluxzero.applicationInstance.set(replacement);
            }
            replacement.execute(fc -> {
                if (completion == Completion.FAILURE) {
                    pending.completeExceptionally(new IllegalStateException("Failed to handle event"));
                } else {
                    pending.complete(null);
                }
                assertSame(replacement, Fluxzero.instance.get());
            });
            assertNull(Fluxzero.instance.get());
            assertSame(replacement, Fluxzero.get());
            assertTrue(second.isEmpty());
            assertEquals(completion == Completion.AFTER_SHUTDOWN ? 1 : 2, first.size());
            if (completion != Completion.AFTER_SHUTDOWN) {
                var completed = first.getLast();
                assertSame(owner, completed.application());
                var event = assertInstanceOf(CompleteMessageEvent.class, completed.message().getPayload());
                assertEquals(completion == Completion.FAILURE, event.isExceptionalResult());
                assertNotNull(completed.message().getMetadata().get("$correlationId"));
                assertEquals(owner.client().id(), completed.message().getMetadata().get("$clientId"));
                assertEquals(handled.message().getMetadata().get("$correlationId"),
                             completed.message().getMetadata().get("$correlationId"));
            }
        } finally {
            Fluxzero.applicationInstance.set(previous);
        }
    }

    @Test
    void failedMetricsContextBindingPreservesTheHandlerOutcome() throws Exception {
        var invoker = HandlerInvoker.noOp(getClass(), getClass().getDeclaredMethod("handle", String.class));
        var message = new DeserializingMessage(new Message("created"), MessageType.EVENT, null);
        var owner = mock(Fluxzero.class);
        doThrow(new IllegalStateException("Application closed")).when(owner).execute(any());
        var previous = Fluxzero.applicationInstance.getAndSet(owner);
        try {
            var monitor = new HandlerMonitor();
            assertEquals("ok", monitor.interceptHandling(input -> "ok", invoker).apply(message));
            var failure = new IllegalArgumentException("Handler failed");
            var failingHandler = monitor.interceptHandling(input -> {
                throw failure;
            }, invoker);
            assertSame(failure, assertThrows(IllegalArgumentException.class, () -> failingHandler.apply(message)));
            verify(owner, times(2)).execute(any());
        } finally {
            Fluxzero.applicationInstance.set(previous);
        }
    }

    @Test
    void startingAnApplicationDuringHandlingDoesNotGiveItTheInvocation() throws Exception {
        var metrics = new ArrayList<Observation>();
        var previous = Fluxzero.applicationInstance.get();
        try (var app = applicationRecording(metrics)) {
            Fluxzero.applicationInstance.set(null);
            var invoker = HandlerInvoker.noOp(getClass(), getClass().getDeclaredMethod("handle", String.class));
            var message = new DeserializingMessage(new Message("created"), MessageType.EVENT, null);
            new HandlerMonitor().interceptHandling(input -> {
                Fluxzero.applicationInstance.set(app);
                return null;
            }, invoker).apply(message);
            assertTrue(metrics.isEmpty());

            // A direct call to the existing protected hook still uses the global instance.
            new HandlerMonitor().publishMetrics(invoker, message, false, Instant.now(), null);
            assertEquals(1, metrics.size());
            assertSame(app, metrics.getFirst().application());
        } finally {
            Fluxzero.applicationInstance.set(previous);
        }
    }

    @HandleEvent
    void handle(String event) {
    }

    private static Fluxzero applicationRecording(List<Observation> metrics) {
        return DefaultFluxzero.builder().makeApplicationInstance(true).disableShutdownHook()
                .disableAutomaticTracking().disableApplicationLifecycleMetrics().disableKeepalive()
                .addDispatchInterceptor((message, type, topic) -> {
                    metrics.add(new Observation(Fluxzero.get(), message));
                    return message;
                }, MessageType.METRICS).build(LocalClient.newInstance());
    }

    private record Observation(Fluxzero application, Message message) {
    }
}
