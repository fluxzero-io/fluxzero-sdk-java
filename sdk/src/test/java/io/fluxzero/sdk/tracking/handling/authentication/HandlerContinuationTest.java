/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandlerContinuationTest {
    private static final User admin = new MockUser("admin"), customer = new MockUser("customer");

    record Read() {}
    record Write() {}
    record Alternative() {}
    record Other() {}

    static class Commands {
        @HandleCommand @RequiresAnyRole("admin") String edit(Read input) { return "edit"; }
        @HandleCommand String view(Read input) { return "view"; }
        @HandleCommand @RequiresAnyRole("admin") User write(Write input) { return User.getCurrent(); }
        @HandleCommand User alternative(Alternative input) { return User.getCurrent(); }
        @HandleCommand String other(Other input) { return "other"; }
    }

    private Handler<DeserializingMessage> handler(User sender, HandlerDecorator inner, HandlerInterceptor... outer) {
        return handler(new Commands(), false, sender, inner, outer);
    }

    private Handler<DeserializingMessage> handler(Object target, boolean broad, User sender,
                                                  HandlerDecorator inner, HandlerInterceptor... outer) {
        var users = new FixedUserProvider(sender) {
            @Override
            public User fromMessage(HasMessage message) {
                return message.getMetadata().containsKey("changed") ? (sender == admin ? customer : admin) : sender;
            }
        };
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(users, broad).andThen(inner), List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        return factory.createHandler(target, (c, e) -> true, List.of(outer)).orElseThrow();
    }

    private Object invoke(Handler<DeserializingMessage> handler, Object input) {
        var message = new DeserializingMessage(new Message(input), MessageType.COMMAND, null);
        return handler.getInvoker(message).orElseThrow().invoke();
    }

    private HandlerDecorator rematch(boolean async) {
        return handler -> new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return delegate.getInvoker(message).map(original -> new HandlerInvoker.DelegatingHandlerInvoker(original) {
                    @Override
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        if (async) {
                            return CompletableFuture.supplyAsync(
                                    () -> delegateInvoker(message).invoke(combiner), Thread::startVirtualThread).join();
                        }
                        return delegateInvoker(message).invoke(combiner);
                    }

                    private HandlerInvoker delegateInvoker(DeserializingMessage input) {
                        return handler.getInvoker(input).orElseThrow();
                    }
                });
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void decoratorCanRematchDuringInvocation(boolean async) {
        var decorated = handler(admin, rematch(async));
        assertEquals("other", invoke(decorated, new Other()));
        assertSame(admin, invoke(decorated, new Write()));
        assertNull(User.getCurrent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rematchingTheTieAlwaysChecksAccess(boolean async) {
        assertEquals("view", invoke(handler(customer, rematch(async)), new Read()));
        assertEquals("edit", invoke(handler(admin, rematch(async)), new Read()));
        assertEquals("view", invoke(handler(customer, rematch(async), changeSender), new Read()));
        HandlerInterceptor copy = (next, i) -> message ->
                next.apply(message.withMetadata(message.getMetadata().with("copy", "yes")));
        assertEquals("view", invoke(handler(customer, copy.andThen(rematch(async))), new Read()));
    }

    @Test
    void decoratorCanNarrowTheSessionThroughAnInitiallyEmptyContext() {
        HandlerDecorator session = inner -> new Handler.DelegatingHandler<>(inner) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return inner.getInvoker(message.putContext(RefreshableUser.class, new RefreshableUser(customer)));
            }
        };
        var handler = handler(admin, session);
        assertThrows(UnauthorizedException.class, () -> invoke(handler, new Write()));
        assertEquals("view", invoke(handler, new Read()));
    }

    @Test
    void delayedDecoratorsKeepSeparateDecisionsForTheSameInput() {
        var sender = new AtomicReference<>(customer);
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(sender::get)).andThen(rematch(true)),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        var handler = factory.createHandler(new Commands(), (c, e) -> true, List.of()).orElseThrow();
        var input = new DeserializingMessage(new Message(new Read()), MessageType.COMMAND, null);
        var first = handler.getInvoker(input).orElseThrow();
        sender.set(admin);
        var second = handler.getInvoker(input).orElseThrow();
        assertEquals("edit", second.invoke());
        assertEquals("view", first.invoke());
        assertNull(User.getCurrent());
    }

    @Test
    void aDecoratorMayResumeAfterInvokeReturns() {
        var start = new CompletableFuture<Void>();
        HandlerDecorator delayed = inner -> new Handler.DelegatingHandler<>(inner) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return inner.getInvoker(message).map(match -> new HandlerInvoker.DelegatingHandlerInvoker(match) {
                    @Override
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        return start.thenApplyAsync(ignored -> inner.getInvoker(message).orElseThrow().invoke(combiner),
                                                    Thread::startVirtualThread);
                    }
                });
            }
        };
        var result = (CompletableFuture<?>) invoke(handler(admin, delayed), new Write());
        start.complete(null);
        assertSame(admin, result.join());
        assertNull(User.getCurrent());
    }

    private static final HandlerInterceptor changeSender = (next, i) -> message ->
            next.apply(message.withMetadata(message.getMetadata().with("changed", "true")));

    @Test
    void outerInterceptorCannotKeepRevokedPermissions() {
        var handler = handler(admin, HandlerDecorator.noOp, changeSender);
        assertThrows(UnauthorizedException.class, () -> invoke(handler, new Write()));
        assertThrows(UnauthorizedException.class, () -> invoke(handler, new Read()));
        assertSame(customer, invoke(handler, new Alternative()));
        assertNull(User.getCurrent());
    }

    @Test
    void reenteringAuthenticationChecksRevocationEvenOnTheSamePrincipal() {
        var permitted = new AtomicBoolean(true);
        var user = new User() {
            @Override public String id() { return "actor"; }
            @Override public boolean hasRole(String role) { return permitted.get(); }
        };
        HandlerInterceptor revoke = (next, i) -> message -> {
            permitted.set(false);
            return next.apply(message.withMetadata(message.getMetadata().with("copy", "yes")));
        };
        var handler = handler(user, HandlerDecorator.noOp, revoke);
        assertThrows(UnauthorizedException.class, () -> invoke(handler, new Read()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void decoratorCannotRetryARefusedRole(boolean async) {
        var first = new AtomicBoolean(true);
        var user = new User() {
            @Override public String id() { return "actor"; }
            @Override public boolean hasRole(String role) { return !first.getAndSet(false); }
        };
        assertEquals("view", invoke(handler(user, rematch(async)), new Read()));
    }

    @Test
    void changedSenderCannotAcquireARestrictedMethod() {
        var handler = handler(customer, HandlerDecorator.noOp, changeSender);
        assertThrows(UnauthorizedException.class, () -> invoke(handler, new Write()));
        assertEquals("view", invoke(handler, new Read()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInterceptorCanSwitchBetweenOpenPayloads(boolean outer) {
        HandlerInterceptor replace = (next, i) -> message -> next.apply(message.withPayload(new Other()));
        var handler = outer ? handler(customer, HandlerDecorator.noOp, replace) : handler(customer, replace);
        assertEquals("other", invoke(handler, new Alternative()));
        assertEquals("other", invoke(handler, new Read()));
    }

    static class Distinct {
        @HandleCommand String view(Read input) { return "view"; }
        @HandleCommand @RequiresAnyRole("admin") String edit(Write input) { throw new AssertionError(); }
        @HandleCommand String other(Other input) { return "other"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void innerReplacementRespectsMethodAccessEvenWithoutAlternatives(boolean broad) {
        HandlerInterceptor edit = (next, i) -> message -> next.apply(message.withPayload(new Write()));
        HandlerInterceptor open = (next, i) -> message -> next.apply(message.withPayload(new Other()));
        assertThrows(UnsupportedOperationException.class,
                     () -> invoke(handler(new Distinct(), broad, customer, edit), new Read()));
        assertEquals("other", invoke(handler(new Distinct(), broad, customer, open), new Read()));
        HandlerInterceptor promote = (next, i) -> message -> next.apply(message.withPayload(new Write())
                .withMetadata(message.getMetadata().with("changed", "yes")));
        assertThrows(UnsupportedOperationException.class, () -> invoke(
                handler(new Distinct(), broad, customer, HandlerDecorator.noOp, promote), new Read()));
        HandlerInterceptor prepared = new HandlerInterceptor() {
            @Override public boolean supportsPreparation() { return true; }
            @Override public PreparedHandlerInterceptor prepare(HandlerDescriptor handler) {
                return (m, d, combiner, next) -> next.apply(m, m.withPayload(new Write()), d, combiner);
            }
            @Override public Function<DeserializingMessage, Object> interceptHandling(
                    Function<DeserializingMessage, Object> next, HandlerInvoker invoker) {
                return prepare(invoker).interceptHandling(next, invoker);
            }
        };
        assertThrows(UnsupportedOperationException.class,
                     () -> invoke(handler(new Distinct(), broad, customer, prepared), new Read()));
    }

    static class Quiet {
        @HandleCommand @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
        String edit(Read input) { throw new AssertionError(); }
        @HandleCommand String view(Read input) { throw new AssertionError(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void silentRefusalOnReentrySkipsTheOriginalInvocation(boolean broad) {
        HandlerInterceptor copy = (next, i) -> message ->
                next.apply(message.withMetadata(message.getMetadata().with("copy", "yes")));
        var handler = handler(new Quiet(), broad, admin, HandlerDecorator.noOp, copy, changeSender);
        var invoker = handler.getInvoker(new DeserializingMessage(new Message(new Read()), MessageType.COMMAND, null))
                .orElseThrow();
        assertTrue(invoker.maySkip());
        assertNull(invoker.invoke());
        assertTrue(invoker.wasSkipped());
        assertFalse(invoker.isSkipPending());
    }

    @Test
    void copiesSeeTheCurrentDecoratorContext() {
        HandlerDecorator copying = inner -> new Handler.DelegatingHandler<>(inner) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                message.putContext(String.class, "new");
                var copy = message.withMetadata(message.getMetadata().with("copy", "yes"));
                message.withoutContext(String.class);
                assertEquals(Optional.of("new"), copy.getContext(String.class));
                assertTrue(message.withPayload(new Read()).getContext(String.class).isEmpty());
                return inner.getInvoker(message);
            }
        };
        var handler = handler(customer, copying);
        assertEquals("view", invoke(handler, new Read()));
        var message = new DeserializingMessage(new Message(new Read()), MessageType.COMMAND, null);
        assertEquals("view", handler.getInvoker(message.putContext(String.class, "old")).orElseThrow().invoke());
    }

    @RequiresAnyRole("admin") record SelfHandling() {
        @HandleCommand String handle() { return "admin"; }
    }

    @Test
    void selfHandlerRetainsTheActiveSenderWhenAWorkerResumesTheCall() {
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(NoOpUserProvider.INSTANCE), List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        HandlerInterceptor defer = (next, i) -> message -> admin.apply(() -> next.apply(message));
        var handler = factory.createHandler(SelfHandling.class, (c, e) -> true, List.of(defer)).orElseThrow();
        assertThrows(UnauthorizedException.class, () -> customer.apply(() -> invoke(handler, new SelfHandling())));
    }

    @RequiresAnyRole("admin") record Restricted() {}

    static class Single {
        @HandleCommand User read(Read message) { return User.getCurrent(); }
        @HandleCommand String edit(Restricted message) { throw new AssertionError(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryMethodsKeepTheirOriginalSenderAcrossInterceptors(boolean broad) {
        var outer = handler(new Single(), broad, customer, HandlerDecorator.noOp, changeSender);
        assertThrows(UnauthorizedException.class, () -> invoke(outer, new Restricted()));
        HandlerInterceptor worker = (next, i) -> message -> CompletableFuture.supplyAsync(
                () -> admin.apply(() -> next.apply(message)), Thread::startVirtualThread).join();
        assertSame(customer, invoke(handler(new Single(), broad, customer, worker), new Read()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredMethodRechecksTheOriginalPrincipalEvenWhenTheNewSenderIsAllowed(boolean copy) {
        var permitted = new AtomicBoolean(true);
        var user = new User() {
            @Override public String id() { return "actor"; }
            @Override public boolean hasRole(String role) { return permitted.get(); }
        };
        HandlerInterceptor defer = (next, i) -> message -> {
            permitted.set(false);
            return next.apply(copy ? message.withMetadata(message.getMetadata().with("changed", "yes")) : message);
        };
        var message = new DeserializingMessage(new Message(new Read()), MessageType.COMMAND, null);
        var quiet = handler(new Quiet(), true, user, HandlerDecorator.noOp, defer).getInvoker(message).orElseThrow();
        assertNull(quiet.invoke());
        assertTrue(quiet.wasSkipped());
        permitted.set(true);
        assertThrows(UnauthorizedException.class, () -> invoke(handler(user, HandlerDecorator.noOp, defer), new Read()));
    }
}
