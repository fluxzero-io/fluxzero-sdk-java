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

package io.fluxzero.sdk.publishing.dataprotection.policy.nested;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.persisting.keyvalue.KeyValueStore;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.DropProtectedData;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.publishing.dataprotection.policy.nested.keep.Keep;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.EVENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DropProtectedDataTest {
    private final JacksonSerializer serializer = new JacksonSerializer();
    private final KeyValueStore store = mock(KeyValueStore.class);
    private final DataProtectionInterceptor interceptor = new DataProtectionInterceptor(store, serializer);
    private final CompletableFuture<Void> deleting = new CompletableFuture<>();
    private final CompletableFuture<Void> deletion = new CompletableFuture<>();

    DropProtectedDataTest() {
        when(store.forNamespace("source")).thenReturn(store);
        when(store.get("key")).thenReturn("secret");
        when(store.delete("key", Guarantee.STORED)).thenAnswer(invocation -> {
            deleting.complete(null);
            return deletion;
        });
    }

    @Test
    void ancestorPackageAppliesToActiveCommandsOnly() {
        deletion.complete(null);
        var target = new Active();
        assertEquals(new Command("secret"), invoke(new Command(null), target, EVENT, false));
        assertEquals(new Command("secret"), invoke(new Command(null), target, COMMAND, true));
        assertEquals(new Command("secret"), invoke(new Command(null), new Passive(), COMMAND, false));
        assertEquals(new Keep("secret"), invoke(new Keep(null), target, COMMAND, false));
        assertEquals(new Retained("secret"), invoke(new Retained(null), target, COMMAND, false));
        assertEquals(new Overridden("secret"), invoke(new Overridden(null), target, COMMAND, false));
        verify(store, never()).delete(anyString(), any());
        assertEquals(new Command("secret"), invoke(new Command(null), target, COMMAND, false));
        verify(store).delete("key", Guarantee.STORED);
    }

    @Test
    void methodOverridesCommandAndPassiveHandlersMayExplicitlyDrop() {
        deletion.complete(null);
        invoke(new Command(null), new OverrideHandler(), COMMAND, false);
        verify(store, never()).delete(anyString(), any());
        invoke(new Retained(null), new Object() {
            @HandleCommand(passive = true) @DropProtectedData
            void handle(Retained command) {}
        }, COMMAND, true);
        verify(store).delete("key", Guarantee.STORED);
    }

    @Test
    void waitsForBothAsyncHandlerAndDurableDelete() throws Exception {
        var handler = new Async();
        var result = (CompletableFuture<?>) invoke(new Command(null), handler, COMMAND, false);
        verify(store, never()).delete(anyString(), any());
        handler.response.complete("ok");
        deleting.get(3, TimeUnit.SECONDS);
        verify(store).delete("key", Guarantee.STORED);
        assertFalse(result.isDone());
        deletion.complete(null);
        assertEquals("ok", result.join());
    }

    @Test
    void handlerCompletionCannotBlockAcknowledgementOfPendingLocalPublication() throws Exception {
        Message local = interceptor.interceptLocalDispatch(new Message(new Command("secret")), COMMAND, null, "source");
        var references = local.getMetadata().get(DataProtectionInterceptor.METADATA_KEY, Map.class);
        String key = (String) references.get("value");
        var storing = new CompletableFuture<Void>();
        var stored = new CompletableFuture<Void>();
        when(store.store(key, "secret", Guarantee.STORED)).thenAnswer(invocation -> {
            storing.complete(null);
            return stored;
        });
        when(store.delete(key, Guarantee.STORED)).thenReturn(CompletableFuture.completedFuture(null));
        var response = new CompletableFuture<String>();
        var action = interceptor.interceptHandling(m -> response, HandlerInvoker.call(() -> null));
        var result = (CompletableFuture<?>) action.apply(new DeserializingMessage(local, COMMAND, serializer));
        var publication = CompletableFuture.runAsync(
                () -> interceptor.beforeExternalDispatch(local, COMMAND, null), Thread::startVirtualThread);
        try {
            storing.get(3, TimeUnit.SECONDS);
            // The same transport worker must remain free to acknowledge the pending write.
            CompletableFuture.runAsync(() -> response.complete("ok"), Thread::startVirtualThread)
                    .get(3, TimeUnit.SECONDS);
            assertFalse(result.isDone());
        } finally {
            stored.complete(null);
        }
        publication.get(3, TimeUnit.SECONDS);
        assertEquals("ok", result.get(3, TimeUnit.SECONDS));
        verify(store).delete(key, Guarantee.STORED);
        interceptor.completeLocalDispatch(local);
    }

    @Test
    void cancellingCallerDoesNotSkipCleanup() throws Exception {
        var handler = new Async();
        var result = (CompletableFuture<?>) invoke(new Command(null), handler, COMMAND, false);
        result.cancel(false);
        verify(store, never()).delete(anyString(), any());
        handler.response.cancel(false);
        deleting.get(3, TimeUnit.SECONDS);
        verify(store).delete("key", Guarantee.STORED);
        deletion.complete(null);
    }

    @Test
    void cleanupFailureCannotMaskHandlerFailure() {
        var handler = new Async();
        var result = (CompletableFuture<?>) invoke(new Command(null), handler, COMMAND, false);
        var failure = new IllegalStateException("handling");
        var cleanup = new IllegalStateException("deletion");
        handler.response.completeExceptionally(failure);
        deletion.completeExceptionally(cleanup);
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertArrayEquals(new Throwable[]{cleanup}, failure.getSuppressed());
    }

    @Test
    void cleanupFailureDoesNotTurnSuccessIntoARetry() throws Exception {
        deletion.completeExceptionally(new IllegalStateException("deletion"));
        assertEquals(new Command("secret"), invoke(new Command(null), new Active(), COMMAND, false));
        var handler = new Async();
        var result = (CompletableFuture<?>) invoke(new Command(null), handler, COMMAND, false);
        handler.response.complete("ok");
        assertEquals("ok", result.get(3, TimeUnit.SECONDS));
        verify(store, times(2)).delete("key", Guarantee.STORED);
    }

    @Test
    void resolvedHandlerDeterminesPolicy() throws Exception {
        var retained = HandlerInvoker.noOp(OverrideHandler.class,
                OverrideHandler.class.getDeclaredMethod("handle", Command.class));
        Handler<DeserializingMessage> dynamic = new Handler<>() {
            public Class<?> getTargetClass() { return OverrideHandler.class; }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage m) {
                return Optional.of(m.<Command>getPayload().value() == null ? HandlerInvoker.call(() -> null) : retained);
            }
        };
        deletion.complete(null);
        interceptor.wrap(dynamic).getInvokerOrNull(message(new Command(null), COMMAND)).invoke();
        verify(store, never()).delete(anyString(), any());
    }

    @Test
    void unknownDecoratorOfAutomaticInvokerCannotDropSharedKeys() {
        var decorator = mock(HandlerInvoker.class);
        when(decorator.getMethod()).thenReturn(HandlerInvoker.noOp().getMethod());
        deletion.complete(null);
        interceptor.interceptHandling(m -> null, decorator).apply(message(new Command(null), COMMAND));
        verify(store, never()).delete(anyString(), any());
    }

    @Test
    void observerCannotBlockCompletionOfACallable() throws Exception {
        deletion.complete(null);
        var command = message(new Command(null), COMMAND);
        command.putContext(DataProtectionInterceptor.DropObserver.class, id -> { throw new IllegalStateException(); });
        var response = new CompletableFuture<String>();
        var action = interceptor.interceptHandling(m -> response, HandlerInvoker.call(() -> null));
        var result = (CompletableFuture<?>) action.apply(command);
        response.complete("ok");
        assertEquals("ok", result.get(3, TimeUnit.SECONDS));
        verify(store).delete("key", Guarantee.STORED);
    }

    @Test
    void completedResultIsDroppedBeforeTheNextLocalInvocation() {
        var handler = new Async();
        handler.response.complete("ok");
        deletion.complete(null);
        var result = (CompletableFuture<?>) invoke(new Command(null), handler, COMMAND, false);
        verify(store).delete("key", Guarantee.STORED);
        assertTrue(result.isDone());
        assertEquals("ok", result.join());
        var action = interceptor.interceptHandling(m -> CompletableFuture.completedStage("ok"),
                                                   HandlerInvoker.call(() -> null));
        var minimal = (CompletableFuture<?>) action.apply(message(new Command(null), COMMAND));
        verify(store, times(2)).delete("key", Guarantee.STORED);
        assertTrue(minimal.isDone());
        assertEquals("ok", minimal.join());
    }

    @Test
    void interceptorFunctionAlsoDropsAfterInvocation() throws Exception {
        var invoker = HandlerInvoker.noOp(Active.class, Active.class.getDeclaredMethod("handle", Object.class));
        deletion.complete(null);
        var failure = new IllegalStateException("failed");
        var action = interceptor.interceptHandling(m -> {
            assertEquals(new Command("secret"), m.getPayload());
            verify(store, never()).delete(anyString(), any());
            throw failure;
        }, invoker);
        assertSame(failure, assertThrows(IllegalStateException.class,
                                         () -> action.apply(message(new Command(null), COMMAND))));
        verify(store).delete("key", Guarantee.STORED);
    }

    private Object invoke(Object payload, Object target, MessageType type, boolean passive) {
        var input = message(payload, type);
        if (passive) {
            input.putContext(ConsumerConfiguration.class,
                             ConsumerConfiguration.builder().name("observer").passive(true).build());
        }
        var handler = HandlerInspector.<DeserializingMessage>createHandler(target,
                type == COMMAND ? HandleCommand.class : HandleEvent.class, List.of(new PayloadParameterResolver()));
        return interceptor.wrap(handler).getInvokerOrNull(input).invoke();
    }

    private DeserializingMessage message(Object payload, MessageType type) {
        var metadata = Metadata.of(DataProtectionInterceptor.METADATA_KEY, Map.of("value", "key"))
                .with(DataProtectionInterceptor.NAMESPACE_METADATA_KEY, "source");
        return new DeserializingMessage(new Message(payload, metadata), type, serializer);
    }

    @DropProtectedData(disabled = true) @Retention(RetentionPolicy.RUNTIME)
    @interface Retain {}
    @Retain @Retention(RetentionPolicy.RUNTIME)
    @interface Shared {}

    @DropProtectedData @Retention(RetentionPolicy.RUNTIME)
    @interface Configurable { boolean disabled() default false; }

    @Configurable(disabled = true) record Overridden(@ProtectData String value) {}
    record Command(@ProtectData String value) {}
    @Shared record Retained(@ProtectData String value) {}

    static class OverrideHandler {
        @HandleCommand @DropProtectedData(disabled = true)
        void handle(Command command) {}
    }

    static class Active {
        @HandleCommand @HandleEvent Object handle(Object command) { return command; }
    }

    static class Passive {
        @HandleCommand(passive = true) Command handle(Command command) { return command; }
    }

    static class Async {
        final CompletableFuture<String> response = new CompletableFuture<>();
        @HandleCommand CompletableFuture<String> handle(Command command) { return response; }
    }
}
