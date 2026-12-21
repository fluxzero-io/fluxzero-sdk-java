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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.MetadataParameterResolver;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.PathParam;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandlerSelectionFailureTest {
    private static final User adminUser = new MockUser("admin"), ordinaryUser = new MockUser("customer");

    record Change(String id) {}

    record Greet() {}
    record Other() {}
    static TestFixture fixture(boolean sync, User user, Object handler) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user));
        return sync ? TestFixture.create(builder, handler) : TestFixture.createAsync(builder, handler);
    }

    static class Pair {
        @HandleCommand @RequiresAnyRole("admin") String admin(Greet c) { return "admin"; }
        @HandleCommand String ordinary(Greet c) { return "ordinary"; }
    }
    static class PairSwapped {
        @HandleCommand String admin(Greet c) { return "ordinary"; }
        @HandleCommand @RequiresAnyRole("admin") String ordinary(Greet c) { return "admin"; }
    }
    static boolean firstRestricted(Class<?> clazz) {
        return ReflectionUtils.getAllMethods(clazz).stream().filter(m -> m.isAnnotationPresent(HandleCommand.class))
            .findFirst().orElseThrow().isAnnotationPresent(RequiresAnyRole.class);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void transientFailure(boolean sync) {
        AtomicInteger calls = new AtomicInteger();
        User user = new User() {
            public String id() { return "admin"; }
            public boolean hasRole(String role) {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("lookup failed");
                return true;
            }
        };
        Object handler = firstRestricted(Pair.class) ? new Pair() : new PairSwapped();
        assertTrue(firstRestricted(handler.getClass()));
        fixture(sync, user, handler).withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .whenCommand(new Greet()).expectExceptionalResult(
                e -> e instanceof TechnicalException || "lookup failed".equals(e.getMessage()));
        assertEquals(1, calls.get(), "role checks");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void outerCopyDoesNotRetryAuthorization(boolean fail) {
        var calls = new AtomicInteger();
        User user = new User() {
            public String id() { return "reader"; }
            public boolean hasRole(String role) {
                if (calls.incrementAndGet() > 1) return true;
                if (fail) throw new IllegalStateException("lookup failed");
                return false;
            }
        };
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(user)), List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        HandlerInterceptor copy = (next, invoker) -> m -> next.apply(m.withMetadata(m.getMetadata().with("copy", "yes")));
        Object target = firstRestricted(Pair.class) ? new Pair() : new PairSwapped();
        var handler = factory.createHandler(target, (c, e) -> true, List.of(copy)).orElseThrow();
        var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        var selected = handler.getInvoker(message).orElseThrow();
        if (fail) {
            assertEquals("lookup failed", assertThrows(IllegalStateException.class, () -> selected.invoke()).getMessage());
        } else {
            assertEquals("ordinary", selected.invoke());
        }
        assertEquals(1, calls.get());
    }

    @RequiresAnyRole("admin")
    record ProtectedCommand() {}

    static class ProtectedCommands {
        @HandleCommand @RequiresAnyRole("admin") String edit(ProtectedCommand c) { return "edit"; }
        @HandleCommand String view(ProtectedCommand c) { return "view"; }
    }

    @Test
    void outerCopyCannotChangeTheSenderForThePayloadPolicy() {
        var users = new FixedUserProvider(ordinaryUser) {
            @Override
            public User fromMessage(HasMessage message) {
                return message.getMetadata().containsKey("changed") ? adminUser : ordinaryUser;
            }
        };
        var factory = new DefaultHandlerFactory(MessageType.COMMAND, new AuthenticatingInterceptor(users),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        HandlerInterceptor copy = (next, i) -> m -> next.apply(m.withMetadata(m.getMetadata().with("changed", "yes")));
        var handler = factory.createHandler(new ProtectedCommands(), (c, e) -> true, List.of(copy)).orElseThrow();
        var message = new DeserializingMessage(new Message(new ProtectedCommand()), MessageType.COMMAND, null);
        var selected = handler.getInvoker(message).orElseThrow();
        assertThrows(UnauthorizedException.class, () -> selected.invoke());
    }

    static class GeneralHandlers {
        @HandleCommand @RequiresAnyRole("admin") String edit(Object c) { return "edit"; }
        @HandleCommand String view(Object c) { return "view"; }
    }

    @Test
    void replacementCannotDiscardAProtectedPayloadPolicyOnTheSameMethod() {
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(ordinaryUser)),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        HandlerInterceptor copy = (next, i) -> m -> next.apply(m.withPayload(new Greet()));
        var handler = factory.createHandler(new GeneralHandlers(), (c, e) -> true, List.of(copy)).orElseThrow();
        var message = new DeserializingMessage(new Message(new ProtectedCommand()), MessageType.COMMAND, null);
        var selected = handler.getInvoker(message).orElseThrow();
        assertThrows(UnsupportedOperationException.class, () -> selected.invoke());
    }

    @RequiresUser
    static class Anonymous {
        @HandleCommand @RequiresAnyRole("admin") String admin(Greet c) { return "admin"; }
        @HandleCommand String members(Greet c) { return "member"; }
        @HandleCommand @NoUserRequired String visitors(Greet c) { return "guest"; }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void explicitAnonymousFallback(boolean sync) {
        fixture(sync, null, new Anonymous()).whenCommand(new Greet()).expectResult("guest");
    }

    @RequiresUser
    static class InheritedAndPublic {
        @HandleCommand String members(Greet c) { return "member"; }
        @HandleCommand @NoUserRequired String visitors(Greet c) { return "guest"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void publicOverrideIsEligibleEvenWithoutAnExplicitRole(boolean sync) {
        fixture(sync, null, new InheritedAndPublic()).whenCommand(new Greet()).expectResult("guest");
    }

    @RequiresAnyRole(value = "payload", throwIfUnauthorized = false)
    @ForbidsAnyRole("blocked")
    record SilentPayload() {}

    static class SilentCommands {
        @HandleCommand @RequiresAnyRole("admin") String edit(SilentPayload c) { return "edit"; }
        @HandleCommand String view(SilentPayload c) { return "view"; }
    }

    static class SilentSingle {
        @HandleCommand String view(SilentPayload c) { throw new AssertionError(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void silentPayloadCannotHideOrRetryLookupFailures(boolean broad) {
        for (String failingRole : List.of("admin", "payload")) {
            var failure = new IllegalStateException("lookup failed");
            var calls = new AtomicInteger();
            User user = new User() {
                public String id() { return "reader"; }
                public boolean hasRole(String role) {
                    if (!role.equals(failingRole)) return false;
                    if (calls.incrementAndGet() == 1) throw failure;
                    return true;
                }
            };
            var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                    new AuthenticatingInterceptor(new FixedUserProvider(user), broad),
                    List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                    type -> null, null, false, null);
            var handler = factory.createHandler(new SilentCommands(), (c, e) -> true, List.of()).orElseThrow();
            var message = new DeserializingMessage(new Message(new SilentPayload()), MessageType.COMMAND, null);
            var selected = handler.getInvoker(message).orElseThrow();
            assertSame(failure, assertThrows(IllegalStateException.class, () -> selected.invoke()));
            assertEquals(1, calls.get());
            if (failingRole.equals("payload")) {
                calls.set(0);
                var single = factory.createHandler(new SilentSingle(), (c, e) -> true, List.of()).orElseThrow();
                assertSame(failure, assertThrows(IllegalStateException.class,
                        () -> single.getInvoker(message).orElseThrow().invoke()));
                assertEquals(1, calls.get());
            }
        }
    }

    @Test
    void mixedPayloadPolicyCannotRetryAHardDenial() {
        var checks = new AtomicInteger();
        User user = new User() {
            public String id() { return "reader"; }
            public boolean hasRole(String role) {
                return role.equals("payload") || role.equals("blocked") && checks.incrementAndGet() == 1;
            }
        };
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(user)),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        var handler = factory.createHandler(new SilentCommands(), (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message(new SilentPayload()), MessageType.COMMAND, null);
        var selected = handler.getInvoker(message).orElseThrow();
        assertThrows(UnauthorizedException.class, () -> selected.invoke());
        assertEquals(1, checks.get());
    }

    @RequiresAnyRole("member")
    static class Members {
        @HandleCommand String a(Greet c, Metadata metadata) { return "member"; }
        @HandleCommand String b(Greet c) { return "other member"; }
        @HandleCommand @NoUserRequired String z(Greet c) { return "visitor"; }
    }

    @RequiresUser
    static class SignedInReader {
        @HandleCommand @RequiresAnyRole("admin") String a(Greet c, Metadata metadata) { return "admin"; }
        @HandleCommand String b(Greet c) { return "reader"; }
        @HandleCommand @NoUserRequired String z(Greet c) { return "visitor"; }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void rejectedMethodIsNotProbedAgainDuringSelection(boolean broad) {
        class CountingFilter extends PayloadParameterResolver implements MessageFilter<HasMessage> {
            int visits;
            @Override
            public boolean test(HasMessage message, Executable method, Class<? extends Annotation> annotation,
                                Class<?> targetClass) {
                return !method.isAnnotationPresent(RequiresAnyRole.class) || ++visits > 1;
            }
        }
        var filter = new CountingFilter();
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(adminUser), broad),
                List.of(filter), MethodInvocationValidator.noOp(), type -> null, null, false, null);
        Object target = firstRestricted(Pair.class) ? new Pair() : new PairSwapped();
        assertTrue(firstRestricted(target.getClass()));
        var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        assertEquals("ordinary", handler.getInvoker(message).orElseThrow().invoke());
        assertEquals(1, filter.visits);
    }

    @Test
    void checksInheritedRoleAndPublicFilterOnce() {
        var checks = new AtomicInteger();
        User user = new User() {
            public String id() { return "guest"; }
            public boolean hasRole(String role) { return checks.incrementAndGet() > 1; }
        };
        class CountingFilter extends PayloadParameterResolver implements MessageFilter<HasMessage> {
            int visits;
            @Override
            public boolean test(HasMessage message, Executable method, Class<? extends Annotation> annotation,
                                Class<?> targetClass) {
                if (method.getName().equals("z")) visits++;
                return true;
            }
        }
        var filter = new CountingFilter();
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(user), true),
                List.of(new MetadataParameterResolver(), filter), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        var handler = factory.createHandler(new Members(), (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        assertEquals("visitor", handler.getInvoker(message).orElseThrow().invoke());
        assertEquals(1, checks.get());
        assertEquals(1, filter.visits);

        var signedIn = factory.createHandler(new SignedInReader(), (c, e) -> true, List.of()).orElseThrow();
        checks.set(0);
        filter.visits = 0;
        assertEquals("reader", signedIn.getInvoker(message).orElseThrow().invoke());
        assertEquals(1, checks.get());
        assertEquals(0, filter.visits, "stop after the first permitted fallback");
    }

    static class Overloads {
        @HandleGet("/orders/{id}") @RequiresAnyRole("admin") String get(@PathParam("id") String id) { return "admin"; }
        @HandleGet("/orders/{id}") String get() { return "guest"; }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void webOverloads(boolean sync) {
        fixture(sync, new MockUser("admin"), new Overloads()).whenGet("/orders/1")
            .expectWebResponse(r -> r.getStatus() == 200 && "admin".equals(r.getPayloadAs(String.class)));
        fixture(sync, new MockUser("other"), new Overloads()).whenGet("/orders/1")
            .expectWebResponse(r -> r.getStatus() == 200 && "guest".equals(r.getPayloadAs(String.class)));
    }
    static class FailsOnFirstConstruction {
        static final AtomicInteger count = new AtomicInteger();
        FailsOnFirstConstruction() {
            if (count.incrementAndGet() == 1) throw new IllegalStateException("failed initialization");
        }
        @HandleCommand @RequiresAnyRole("admin") String admin(Greet c) { return "admin"; }
        @HandleCommand String ordinary(Greet c) { return "ordinary"; }
        @HandleCommand String other(Other c) { return "other"; }
    }
    @Test void unrelatedMessage() {
        fixture(true, new MockUser("admin"), FailsOnFirstConstruction.class).whenCommand(new Other())
                .expectExceptionalResult(Throwable.class);
        assertEquals(1, FailsOnFirstConstruction.count.get(), "constructor calls");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void asynchronousContinuationRebindsOnlyTheOriginalMethod(boolean sync) {
        HandlerInterceptor copy = (next, invoker) -> m -> CompletableFuture.supplyAsync(
                () -> next.apply(m.withMetadata(m.getMetadata().with("copy", "yes"))), Thread::startVirtualThread);
        for (User user : List.of(adminUser, ordinaryUser)) {
            var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user))
                    .addHandlerInterceptor(copy, MessageType.COMMAND);
            var fixture = sync ? TestFixture.create(builder, new AuthorizedMethodFallbackTest.RestrictedFirst())
                    : TestFixture.createAsync(builder, new AuthorizedMethodFallbackTest.RestrictedFirst());
            // The synchronous fixture requires whenCommand to complete inline. Await the actual response
            // of this deliberately deferred continuation before returning from the fixture action.
            fixture.whenApplying(fc -> fc.commandGateway().send(new AuthorizedMethodFallbackTest.Greet()).join())
                    .expectResult(user == adminUser ? "hello admin" : "hello");
        }
    }

    static class Replacement {
        @HandleCommand @RequiresAnyRole("admin")
        String first(Greet greet) { return "admin"; }
        @HandleCommand String ordinary(Greet greet) { return "ordinary"; }
        @HandleCommand @RequiresAnyRole("admin")
        String other(Change change) { throw new AssertionError("different method invoked"); }
    }

    @Test
    void replacementCannotSwitchToAnUnrelatedMethod() {
        HandlerInterceptor replace = (next, invoker) -> m -> next.apply(m.withPayload(new Change("a")));
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(ordinaryUser))
                .addHandlerInterceptor(replace, MessageType.COMMAND);
        TestFixture.create(builder, new Replacement()).whenCommand(new Greet())
                .expectExceptionalResult(UnsupportedOperationException.class);
    }
}
