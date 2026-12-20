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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Entry;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.modeling.Member;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.RequestHandler;
import io.fluxzero.sdk.publishing.correlation.DefaultCorrelationDataProvider;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.LocalHandlerRegistry;
import io.fluxzero.sdk.tracking.handling.MetadataParameterResolver;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.Stateful;
import io.fluxzero.sdk.tracking.handling.Trigger;
import io.fluxzero.sdk.tracking.handling.TriggerParameterResolver;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandleSocketClose;
import io.fluxzero.sdk.web.HandleSocketOpen;
import io.fluxzero.sdk.web.HandleWeb;
import io.fluxzero.sdk.web.HttpRequestMethod;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Executable;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static io.fluxzero.sdk.tracking.handling.authentication.AuthorizedMethodFallbackTest.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class BroadMethodSelectionTest {
    private static final User ADMIN = new MockUser("admin");
    private static final User CUSTOMER = new MockUser("customer");

    private TestFixture fixture(boolean sync, User user, Object handler) {
        return fixture(sync, user, handler, null, "true");
    }

    private TestFixture fixture(boolean sync, User user, Object handler, String version, String enabled) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user))
                .replacePropertySource(previous -> key -> switch (key) {
                    case "fluxzero.defaults.version" -> version;
                    case "fluxzero.auth.broadMethodSelection" -> enabled;
                    default -> previous.get(key);
                });
        return sync ? TestFixture.create(builder, handler) : TestFixture.createAsync(builder, handler);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"-, -, false", "2026.12.19, -, false", "2026.12.20, -, false",
            "2026.12.21, -, true",
            "2027.01.01, -, true", "2026.12.19, true, true", "2026.12.20, false, false",
            "2026.12.21, false, false"})
    void selectsPerApplication(String version, String enabled, boolean broad) {
        for (boolean sync : new boolean[]{true, false}) {
            var result = fixture(sync, CUSTOMER, new ExtraUser(), version, enabled).whenCommand(new Greet());
            if (broad) {
                result.expectResult("hello");
            } else {
                result.expectExceptionalResult(UnauthorizedException.class);
            }
        }
    }

    @Test
    void rejectsMalformedDefaults() {
        assertThrows(IllegalArgumentException.class, () -> ApplicationProperties.broadMethodSelection(
                key -> "fluxzero.defaults.version".equals(key) ? "bad-date" : null));
    }

    static class ExtraUser {
        @HandleCommand @RequiresAnyRole("admin")
        String first(Greet query, User user) { return "hello admin"; }

        @HandleCommand
        String second(Greet query) { return "hello"; }
    }

    static class Child extends OpenBase {
        @HandleCommand @RequiresAnyRole("admin")
        String forAdmin(Greet command) { return "hello admin"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void choosesAcrossVisibilityContextAndInheritance(boolean sync) {
        for (Object target : List.of(new PublicRestricted(), new PublicOpen(), new Inherited(), new InheritedSwapped(),
                                     new ExtraUser(), new MoreParameters(), new Child())) {
            fixture(sync, ADMIN, target).whenCommand(new Greet()).expectResult("hello admin");
            fixture(sync, CUSTOMER, target).whenCommand(new Greet()).expectResult("hello");
        }
    }

    record Change(String id) {}
    @Stateful
    record Account(@EntityId @Association String id) {
        @HandleCommand @RequiresAnyRole("admin")
        void first(Change command) { Fluxzero.publishEvent("admin " + id); }

        @HandleCommand
        void second(Change command) { Fluxzero.publishEvent("customer " + id); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void choosesOnlyAfterAssociationDiscovery(boolean sync) {
        for (User user : List.of(ADMIN, CUSTOMER)) {
            fixture(sync, user, Account.class).givenStateful(new Account("a")).givenStateful(new Account("b"))
                    .whenCommand(new Change("a")).expectEvents(user == ADMIN ? "admin a" : "customer a");
            fixture(sync, user, OpenCustomer.class)
                    .givenStateful(new OpenCustomer("c", List.of(new OpenPayment("p"), new OpenPayment("other"))))
                    .whenCommand(new Capture("p")).expectEvents(user == ADMIN ? "admin" : "others");
        }
    }

    @Stateful
    record OpenBasket(@EntityId @Association String id, @Member List<Line> lines) {
        @HandleCommand
        OpenBasket add(Add add) {
            Fluxzero.publishEvent("root");
            return lines.isEmpty() ? new OpenBasket(id, List.of(new Line(add.itemId()))) : this;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void memberAuthorizationIsIndependentOfAlternativeSelection(boolean sync) {
        var existing = new OpenBasket("c", List.of(new Line("i")));
        for (String broad : List.of("false", "true")) {
            fixture(sync, CUSTOMER, OpenBasket.class, null, broad).givenStateful(existing)
                    .whenCommand(new Add("c", "i")).expectExceptionalResult(UnauthorizedException.class).expectNoEvents();
            fixture(sync, new MockUser("line"), OpenBasket.class, null, broad).givenStateful(existing)
                    .whenCommand(new Add("c", "i")).expectOnlyEvents("root", "line");
            fixture(sync, CUSTOMER, OpenBasket.class, null, broad).givenStateful(new OpenBasket("c", List.of()))
                    .whenCommand(new Add("c", "i")).expectExceptionalResult(UnauthorizedException.class)
                    .expectOnlyEvents("root");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deferredInvocationRechecksExistingMembersBeforeRunningTheRoot(boolean broad) {
        var permitted = new AtomicBoolean(true);
        var user = new User() {
            public String id() { return "reviewer"; }
            public boolean hasRole(String role) { return permitted.get(); }
        };
        @Order(-1)
        class Defer implements HandlerInterceptor {
            @Override
            public Function<DeserializingMessage, Object> interceptHandling(
                    Function<DeserializingMessage, Object> next, HandlerInvoker invoker) {
                return message -> {
                    permitted.set(false);
                    return next.apply(message);
                };
            }
        }
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user))
                .addHandlerDecorator(new Defer(), MessageType.COMMAND)
                .replacePropertySource(previous -> key -> "fluxzero.auth.broadMethodSelection".equals(key)
                        ? Boolean.toString(broad) : previous.get(key));
        TestFixture.create(builder, OpenBasket.class).withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .givenStateful(new OpenBasket("c", List.of(new Line("i")))).whenCommand(new Add("c", "i"))
                .expectExceptionalResult(UnauthorizedException.class).expectNoEvents();
    }

    @Stateful
    record Basket(@EntityId @Association String id, @Member List<Line> lines) {
        @HandleCommand @RequiresAnyRole("admin")
        public void admin(Add add) { Fluxzero.publishEvent("admin"); }

        @HandleCommand
        Basket ordinary(Add add) {
            Fluxzero.publishEvent("root");
            return lines.isEmpty() ? new Basket(id, List.of(new Line(add.itemId()))) : this;
        }
    }

    record Line(@EntityId @Association String itemId) {
        @HandleCommand @RequiresAnyRole("line")
        void review(Add add) { Fluxzero.publishEvent("line"); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preflightsEveryAssociatedMethodBeforeInvokingTheRoot(boolean sync) {
        var existing = new Basket("c", List.of(new Line("i")));
        for (var user : List.of(CUSTOMER, ADMIN)) {
            fixture(sync, user, Basket.class).givenStateful(existing).whenCommand(new Add("c", "i"))
                    .expectExceptionalResult(UnauthorizedException.class).expectNoEvents();
        }
        var checks = new AtomicInteger();
        User allowed = new User() {
            public String id() { return "reviewer"; }
            public boolean hasRole(String role) {
                if (!role.equals("line")) return false;
                return checks.incrementAndGet() <= 2;
            }
        };
        fixture(sync, allowed, Basket.class).withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .givenStateful(existing).whenCommand(new Add("c", "i"))
                .expectOnlyEvents("root", "line");
        // The fixture itself wraps authentication, so check both selection and continuation.
        assertEquals(2, checks.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checkMemberOnceUnlessDeferredAndPreserveSilentRefusal(boolean broad) {
        var checks = new AtomicInteger();
        var effects = new AtomicInteger();
        var user = new User() {
            public String id() { return "reviewer"; }
            public boolean hasRole(String role) { return checks.incrementAndGet() == 1; }
        };
        record Item(@EntityId @Association String itemId, AtomicInteger effects) {
            @HandleCommand @RequiresAnyRole(value = "line", throwIfUnauthorized = false)
            void edit(Add add) { effects.incrementAndGet(); }
        }
        @LocalHandler @Stateful record Cart(@EntityId @Association String id, @Member List<Item> items) {
            @HandleCommand void add(Add add) { items.getFirst().effects().incrementAndGet(); }
        }
        var entry = new Entry<Cart>() {
            public String getId() { return "c"; }
            public Cart getValue() { return new Cart("c", List.of(new Item("i", effects))); }
        };
        var repository = mock(HandlerRepository.class);
        doReturn(List.of(entry)).when(repository).findByAssociation(anyMap());
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(user), broad),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> repository, null, false, null);
        var handler = factory.createHandler(Cart.class, (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message(new Add("c", "i")), MessageType.COMMAND, null);
        handler.getInvoker(message).orElseThrow().invoke();
        assertEquals(1, checks.get());
        assertEquals(2, effects.get());

        HandlerInterceptor defer = (next, i) -> next;
        var deferred = factory.createHandler(Cart.class, (c, e) -> true, List.of(defer)).orElseThrow();
        checks.set(0);
        var invoker = deferred.getInvoker(message).orElseThrow();
        invoker.invoke();
        assertTrue(invoker.wasSkipped());
        assertFalse(invoker.isSkipPending());
        assertEquals(2, checks.get());
        assertEquals(2, effects.get());

        // Release the callback only after invoke has returned, on a different worker.
        checks.set(0);
        var gate = new CompletableFuture<Void>();
        Thread caller = Thread.currentThread();
        HandlerInterceptor async = (next, i) -> input -> gate.thenApplyAsync(ignored -> {
            assertFalse(Thread.currentThread() == caller);
            return next.apply(input);
        });
        var pending = factory.createHandler(Cart.class, (c, e) -> true, List.of(async))
                .orElseThrow().getInvoker(message).orElseThrow();
        var completion = (CompletableFuture<?>) pending.invoke();
        assertTrue(pending.isSkipPending());
        assertEquals(1, checks.get());
        gate.complete(null);
        completion.orTimeout(10, TimeUnit.SECONDS).join();
        assertTrue(pending.wasSkipped());
        assertFalse(pending.isSkipPending());
        assertEquals(2, checks.get());
        assertEquals(2, effects.get());

        @LocalHandler class Alternative {
            @HandleCommand String respond(Add add) { return "other"; }
        }
        checks.set(0);
        var registry = new LocalHandlerRegistry(factory, DispatchInterceptor.noOp);
        registry.registerHandler(deferred, (c, e) -> true);
        registry.registerHandler(new Alternative(), (c, e) -> true);
        assertEquals("other", registry.handle(message, false).orElseThrow().join());
        assertEquals(2, checks.get());
        assertEquals(2, effects.get());

        checks.set(0);
        var delayed = new CompletableFuture<Void>();
        HandlerInterceptor wait = (next, i) -> input -> delayed.thenApply(ignored -> next.apply(input));
        var pendingRegistry = new LocalHandlerRegistry(factory, DispatchInterceptor.noOp);
        pendingRegistry.registerHandler(factory.createHandler(Cart.class, (c, e) -> true, List.of(wait)).orElseThrow(),
                                        (c, e) -> true);
        pendingRegistry.registerHandler(new Alternative(), (c, e) -> true);
        var response = pendingRegistry.handle(message, false).orElseThrow();
        assertFalse(response.isDone());
        delayed.complete(null);
        assertTrue(response.isDone());
        assertEquals("other", response.join());
        assertEquals(2, checks.get());
        assertEquals(2, effects.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportedSkipWaitsForTheEnclosingStage(boolean failed) {
        var gate = new CompletableFuture<Void>();
        var failure = new IllegalStateException("interceptor failed");
        if (failed) {
            gate.completeExceptionally(failure);
        }
        var first = new Handler<DeserializingMessage>() {
            public Class<?> getTargetClass() { return getClass(); }
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.of(new HandlerInvoker.DelegatingHandlerInvoker(HandlerInvoker.noOp()) {
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        return failed ? gate.minimalCompletionStage() : gate;
                    }
                    public boolean wasSkipped() { return true; }
                });
            }
        };
        var calls = new AtomicInteger();
        @LocalHandler class Alternative {
            @HandleCommand String respond(Greet request) {
                calls.incrementAndGet();
                return "open";
            }
        }
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(NoOpUserProvider.INSTANCE), List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        var registry = new LocalHandlerRegistry(factory, DispatchInterceptor.noOp);
        registry.registerHandler(first, (c, e) -> true);
        registry.registerHandler(new Alternative(), (c, e) -> true);
        var input = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        var response = registry.handle(input, false).orElseThrow();
        assertEquals(0, calls.get());
        if (failed) {
            assertSame(failure, assertThrows(CompletionException.class, response::join).getCause());
        } else {
            assertFalse(response.isDone());
            gate.complete(null);
            assertTrue(response.isDone());
            assertEquals("open", response.join());
            assertEquals(1, calls.get());
        }
    }

    enum WaitingHandler { LOOKUP_FAILURE, REVOKED, CHANGED_USER, INTERCEPTOR_FAILURE, EARLY_FAILURE, OPEN, CAPTURED_CONTEXT }

    @ParameterizedTest
    @EnumSource(WaitingHandler.class)
    void deferredFallbackPreservesLookupFailuresAndFinishesItsBatch(WaitingHandler scenario) {
        var gate = new CompletableFuture<Void>();
        var checks = new AtomicInteger();
        var finished = new AtomicBoolean();
        var admitted = new AtomicBoolean();
        var failure = new IllegalStateException("role lookup failed");
        var user = new User() {
            public String id() { return "reader"; }
            public boolean hasRole(String role) {
                if ("first".equals(role)) {
                    return !gate.isDone();
                }
                if (checks.incrementAndGet() == 1 && scenario == WaitingHandler.LOOKUP_FAILURE) {
                    throw failure;
                }
                return admitted.get();
            }
        };
        @LocalHandler class First {
            @HandleCommand @RequiresAnyRole(value = "first", throwIfUnauthorized = false)
            String first(Greet message) { throw new AssertionError(); }
        }
        @LocalHandler class Second {
            @HandleCommand @RequiresAnyRole("reader")
            String second(Greet message) { return "reader"; }
        }
        @LocalHandler class Last {
            @HandleCommand String last(Greet message) {
                DeserializingMessage.whenBatchCompletes(e -> finished.set(true));
                return "last";
            }
        }
        var sender = new AtomicReference<User>(user);
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(sender::get), true),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        boolean interceptorFailure = scenario == WaitingHandler.INTERCEPTOR_FAILURE
                                     || scenario == WaitingHandler.EARLY_FAILURE;
        HandlerInterceptor defer = (next, i) -> input -> {
            if (scenario == WaitingHandler.EARLY_FAILURE) {
                gate.complete(null);
            }
            return gate.thenApply(ignored -> {
                var result = next.apply(input);
                if (interceptorFailure) {
                    throw failure;
                }
                return result;
            });
        };
        var first = factory.createHandler(new First(), (c, e) -> true, List.of(defer)).orElseThrow();
        var registry = new LocalHandlerRegistry(factory, DispatchInterceptor.noOp);
        registry.registerHandler(first, (c, e) -> true);
        boolean open = scenario == WaitingHandler.OPEN || scenario == WaitingHandler.CAPTURED_CONTEXT;
        if (!open && !interceptorFailure) {
            registry.registerHandler(new Second(), (c, e) -> true);
        }
        registry.registerHandler(new Last(), (c, e) -> true);
        admitted.set(true);
        var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        var response = registry.handle(message, false).orElseThrow();
        if (scenario != WaitingHandler.EARLY_FAILURE) {
            assertFalse(response.isDone());
        }
        admitted.set(false);
        if (scenario == WaitingHandler.CHANGED_USER) {
            sender.set(new MockUser("reader"));
        }
        if (scenario == WaitingHandler.CAPTURED_CONTEXT) {
            message.captureContext().run(() -> gate.complete(null));
        } else {
            gate.complete(null);
        }
        assertTrue(response.isDone());
        if (open) {
            assertEquals("last", response.join());
            assertTrue(finished.get());
        } else {
            var cause = assertThrows(CompletionException.class, response::join).getCause();
            if (scenario == WaitingHandler.LOOKUP_FAILURE) {
                assertSame(failure, cause);
                assertEquals(1, checks.get());
            } else if (interceptorFailure) {
                assertSame(failure, cause);
            } else {
                assertTrue(cause instanceof UnauthorizedException);
            }
            assertFalse(finished.get());
        }
    }

    @Test
    void copyingAMessageCannotReplaceAnAdmittedMemberAfterRevocation() {
        var permitted = new AtomicBoolean(true);
        var effects = new AtomicInteger();
        var user = new User() {
            public String id() { return "reviewer"; }
            public boolean hasRole(String role) { return permitted.get(); }
        };
        record Item(@EntityId @Association String itemId, AtomicInteger effects) {
            @HandleCommand @RequiresAnyRole("line") void edit(Add add) { effects.incrementAndGet(); }
            @HandleCommand void view(Add add) { effects.incrementAndGet(); }
        }
        @Stateful record Cart(@EntityId @Association String id, @Member List<Item> items) {
            @HandleCommand void add(Add add) { items.getFirst().effects().incrementAndGet(); }
        }
        var entry = new Entry<Cart>() {
            public String getId() { return "c"; }
            public Cart getValue() { return new Cart("c", List.of(new Item("i", effects))); }
        };
        var repository = mock(HandlerRepository.class);
        doReturn(List.of(entry)).when(repository).findByAssociation(anyMap());
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(user), true),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> repository, null, false, null);
        HandlerInterceptor copy = (next, i) -> message -> {
            permitted.set(false);
            return next.apply(message.withMetadata(message.getMetadata().with("copy", "yes")));
        };
        var handler = factory.createHandler(Cart.class, (c, e) -> true, List.of(copy)).orElseThrow();
        var message = new DeserializingMessage(new Message(new Add("c", "i")), MessageType.COMMAND, null);
        var invoker = handler.getInvoker(message).orElseThrow();
        assertThrows(UnauthorizedException.class, () -> invoker.invoke());
        assertEquals(0, effects.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newlyCreatedSingletonMemberAlsoRequiresAuthorization(boolean sync) {
        fixture(sync, CUSTOMER, Basket.class).givenStateful(new Basket("c", List.of()))
                .whenCommand(new Add("c", "i")).expectExceptionalResult(UnauthorizedException.class)
                .expectOnlyEvents("root");
    }

    @Stateful
    static class DirectRegistration {
        @HandleCommand @RequiresAnyRole("admin") String edit(Greet query) { return "edit"; }
        @HandleCommand String view(Greet query) { return "view"; }
    }

    @Test
    void directInstanceUsesOrdinaryInvocationEvenIfTypeIsStateful() {
        var sender = new AtomicReference<>(CUSTOMER);
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(sender::get), true),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        var handler = factory.createHandler(new DirectRegistration(), (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
        assertEquals("view", handler.getInvoker(message).orElseThrow().invoke());
        sender.set(ADMIN);
        assertEquals("edit", handler.getInvoker(message).orElseThrow().invoke());
    }

    static class Routes {
        @HandleWeb(value = "/a", method = {HttpRequestMethod.GET, HttpRequestMethod.POST})
        @RequiresAnyRole("admin")
        String admin() { return "admin"; }

        @HandleGet("/a")
        String read() { return "reader"; }

        @HandleSocketOpen("/live")
        void open() {}

        @HandleSocketClose("/live")
        void close() { Fluxzero.publishEvent("closed"); }
    }

    private WebRequest socket(String method) {
        return WebRequest.builder().method(method).url("/live").metadata(Metadata.of("sessionId", "a")).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void choosesPerRouteWithoutDuplicatingSocketLifecycle(boolean sync) {
        var fixture = fixture(sync, CUSTOMER, new Routes());
        fixture.whenGet("/a").expectWebResponse(r -> "reader".equals(r.getPayloadAs(String.class)));
        fixture.whenPost("/a", "data").expectWebResponse(r -> r.getStatus() == 401);
        fixture.givenWebRequest(socket(HttpRequestMethod.WS_OPEN))
                .whenWebRequest(socket(HttpRequestMethod.WS_CLOSE)).expectEvents("closed");
        fixture(sync, ADMIN, new Routes()).whenGet("/a")
                .expectWebResponse(r -> "admin".equals(r.getPayloadAs(String.class)));
    }

    static class Generic<T> {
        @HandleCommand String handle(T message) { return "generic"; }
    }
    static class Strings extends Generic<String> {
        @Override @RequiresAnyRole("admin") @HandleCommand
        String handle(String message) { return "restricted"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cannotFallBackToOverriddenOrLessSpecificMethods(boolean sync) {
        fixture(sync, CUSTOMER, new Strings()).whenCommand("data").expectExceptionalResult(UnauthorizedException.class);
        fixture(sync, CUSTOMER, new Overriding()).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
        fixture(sync, CUSTOMER, new SpecificAndGeneral()).whenQuery(new GetDashboard())
                .expectExceptionalResult(UnauthorizedException.class);
        fixture(sync, CUSTOMER, new AllowedClassesHandler()).whenCommand(new DeleteUser())
                .expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void passiveMethodsKeepTheirOwnResultPolicy(boolean sync) {
        for (Object target : List.of(new PassiveAudit(), new PassiveAuditSwapped())) {
            fixture(sync, CUSTOMER, target).whenCommand(new Greet()).expectResult("hello");
        }
    }

    record Add(String id, String itemId) {}

    @Stateful
    record Cart(@EntityId @Association String id, @Member List<Item> items) {
        @HandleCommand Cart add(Add add) { return new Cart(id, List.of(new Item(add.itemId()))); }
    }

    record Item(@EntityId @Association String itemId) {
        @HandleCommand @RequiresAnyRole("admin")
        void first(Add add) { Fluxzero.publishEvent("admin"); }

        @HandleCommand
        void second(Add add) { Fluxzero.publishEvent("customer"); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newlyAssociatedMemberUsesOriginalSender(boolean sync) {
        for (User user : List.of(ADMIN, CUSTOMER)) {
            fixture(sync, user, Cart.class).givenStateful(new Cart("c", List.of()))
                    .whenCommand(new Add("c", "i")).expectOnlyEvents(user == ADMIN ? "admin" : "customer");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leadingContextDoesNotMakeASupertypeEquivalent(boolean sync) {
        for (Object target : List.of(new OtherParameterType(), new OtherParameterTypeSwapped())) {
            fixture(sync, ADMIN, target).whenCommand(new Greet()).expectResult("specific");
            fixture(sync, CUSTOMER, target).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
        }
    }

    static class SenderAndPayload {
        @HandleCommand @RequiresAnyRole("admin") String edit(String command, Object payload) { return "admin"; }
        @HandleCommand String read(@SenderId String sender, Object payload) { return "general"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void senderIdOfTheSameTypeAsThePayloadCannotMakeASupertypeEquivalent(boolean sync) {
        for (String broad : List.of("false", "true")) {
            fixture(sync, ADMIN, new SenderAndPayload(), null, broad).whenCommand("read").expectResult("admin");
            fixture(sync, CUSTOMER, new SenderAndPayload(), null, broad).whenCommand("read")
                    .expectExceptionalResult(UnauthorizedException.class);
        }
    }

    static class GeneralMiddle {
        @HandleCommand String a(Metadata metadata, Greet request) { return "open"; }
        @HandleCommand String b(Metadata metadata, Object request) { return "general"; }
        @HandleCommand @RequiresAnyRole("admin") String c(Metadata metadata, Greet request) { return "admin"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leadingContextKeepsBothSpecificAlternatives(boolean sync) {
        for (String broad : List.of("false", "true")) {
            fixture(sync, ADMIN, new GeneralMiddle(), null, broad).whenCommand(new Greet()).expectResult("admin");
            fixture(sync, CUSTOMER, new GeneralMiddle(), null, broad).whenCommand(new Greet()).expectResult("open");
        }
    }

    static class ExpireFirst {
        @HandleCommand(skipExpiredRequests = true) String first(Greet command) { return "reader"; }
        @HandleCommand @RequiresAnyRole("admin") String second(Greet command) { return "admin"; }
    }

    static class ExpireSecond {
        @HandleCommand @RequiresAnyRole("admin") String first(Greet command) { return "admin"; }
        @HandleCommand(skipExpiredRequests = true) String second(Greet command) { return "reader"; }
    }

    @Test
    void anExpiredAlternativeCannotDropAnEligibleCommand() {
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(ADMIN), true),
                List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        for (var target : List.of(new ExpireFirst(), new ExpireSecond())) {
            var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
            var sent = Instant.now().minusSeconds(40);
            var expired = new SerializedMessage(new Data<>(new byte[0], Greet.class.getName(), 0),
                    Metadata.empty().with(RequestHandler.REQUEST_TIMEOUT_METADATA_KEY, 1_000L),
                    "expired", sent.toEpochMilli());
            expired.setIndex(IndexUtils.indexFromTimestamp(sent));
            var message = new DeserializingMessage(expired, type -> new Greet(), MessageType.COMMAND, null, null);
            assertEquals("admin", handler.getInvoker(message).orElseThrow().invoke());
        }
    }

    static class PublicOnly {
        @HandleCommand @NoUserRequired String a(Greet input) { return "short"; }
        @HandleCommand String z(Greet input, Metadata metadata) { return "long"; }
    }

    @RequiresUser
    static class BothPublic {
        @HandleCommand @NoUserRequired String a(Greet input) { return "short"; }
        @HandleCommand @NoUserRequired String z(Greet input, Metadata metadata) { return "long"; }
    }

    @RequiresUser
    static class FilteredMember extends BothPublic {
        @HandleCommand @Trigger(consumer = "other") String member(Greet input) { return "member"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keepsOrdinaryWinnerWhenAllApplicableMethodsOverrideTheClassPolicy(boolean sync) {
        fixture(sync, null, new BothPublic()).whenCommand(new Greet()).expectResult("long");
        fixture(sync, null, new FilteredMember()).whenCommand(new Greet()).expectResult("long");
    }

    static class Topics {
        @HandleCustom("admin") @RequiresAnyRole("admin") void admin(Greet query) {}
        @HandleCustom("reader") void a(Greet query) { Fluxzero.publishEvent("short"); }
        @HandleCustom("reader") void z(Greet query, Metadata metadata) { Fluxzero.publishEvent("long"); }
    }

    static class Triggered {
        @HandleCommand @Trigger(consumer = "other") @RequiresAnyRole("admin")
        String admin(Greet input) { return "admin"; }
        @HandleCommand String a(Greet input) { return "short"; }
        @HandleCommand String z(Greet input, Metadata metadata) { return "long"; }

        @HandleGet("/trigger") @Trigger(consumer = "other") @RequiresAnyRole("admin")
        public String restricted() { return "admin"; }
        @HandleGet("/trigger") String read() { return "reader"; }
    }

    @RequiresUser
    static class SignedIn extends Triggered {}

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void filteredRestrictionsCannotReorderOrHideTheApplicableMethods(boolean sync) {
        fixture(sync, ADMIN, new Topics()).whenCustom("reader", new Greet()).expectOnlyEvents("long");
        fixture(sync, ADMIN, new SignedIn()).whenCommand(new Greet()).expectResult("long");
        var fixture = fixture(sync, ADMIN, new Triggered());
        fixture.whenCommand(new Greet()).expectResult("long");
        fixture.whenGet("/trigger").expectWebResponse(r -> "reader".equals(r.getPayloadAs(String.class)));
    }

    static class SharedContext {
        @HandleCommand @RequiresAnyRole("admin")
        String admin(Greet message, Metadata metadata) { return "admin"; }
        @HandleCommand String a(Change message, Metadata metadata) { return "short"; }
        @HandleCommand String z(Change message, Metadata metadata, User user) { return "long"; }
    }

    static class ExplicitInput {
        @HandleCommand(allowedClasses = Greet.class) @RequiresAnyRole("admin")
        String admin(Object input) { return "admin"; }
        @HandleCommand String reader(Metadata metadata, Greet input) { return "reader"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void distinguishesActualInputFromSharedContext(boolean sync) {
        fixture(sync, CUSTOMER, new PublicOnly()).whenCommand(new Greet()).expectResult("long");
        fixture(sync, CUSTOMER, new SharedContext()).whenCommand(new Change("a")).expectResult("long");
        fixture(sync, ADMIN, new ExplicitInput()).whenCommand(new Greet()).expectResult("admin");
        fixture(sync, CUSTOMER, new ExplicitInput()).whenCommand(new Greet()).expectResult("reader");
    }

    @Test
    void metadataDoesNotPutUnrelatedMessagesOnTheRoleSelectionPath() {
        var methods = HandlerInspector.inspectMethods(SharedContext.class,
                List.<ParameterResolver<? super DeserializingMessage>>of(
                        new UserParameterResolver(new FixedUserProvider(ADMIN)),
                        new MetadataParameterResolver(), new PayloadParameterResolver()),
                HandlerConfiguration.<DeserializingMessage>builder()
                        .requiresResolvedInput((target, method) -> true).methodAnnotation(HandleCommand.class).build());
        var peers = HandlerInspector.potentialAlternatives(methods);
        assertEquals(List.of("a", "z"), peers.keySet().stream().map(Executable::getName).sorted().toList());
    }

    static class SpecificInterfaces {
        @HandleCommand @RequiresAnyRole("admin")
        String first(Audited message) { return "audit"; }
        @HandleCommand @RequiresAnyRole("admin")
        String second(Named message) { return "name"; }
        @HandleCommand String general(Object message) { return "general"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unrelatedInterfacesCannotMakeAnObjectFallbackEligible(boolean sync) {
        fixture(sync, CUSTOMER, new SpecificInterfaces()).whenCommand(new Both())
                .expectExceptionalResult(UnauthorizedException.class);
    }

    static class PassiveObserver {
        @HandleQuery @RequiresAnyRole("admin") String answer(Greet query) { return "admin"; }
        @HandleQuery(passive = true) void audit(Greet query) { throw new AssertionError("no response"); }
    }

    @RequiresAnyRole("member")
    static class PassiveWinner {
        @HandleQuery(passive = true) @NoUserRequired
        void audit(Greet query, Metadata metadata) { throw new AssertionError("no response"); }
        @HandleQuery @RequiresAnyRole("admin") String answer(Greet query) { return "admin"; }
        @HandleQuery String reader(Greet query) { return "member"; }
    }

    static class MixedObservers extends PassiveObserver {
        @HandleQuery(passive = true) @RequiresAnyRole("auditor")
        void aAudit(Greet query, Metadata metadata) { throw new AssertionError("not permitted"); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPassiveFallbackCannotSwallowAnActiveQueryDenial(boolean sync) {
        for (var target : List.of(new PassiveObserver(), new MixedObservers(), new PassiveWinner())) {
            fixture(sync, CUSTOMER, target).whenQuery(new Greet()).expectExceptionalResult(UnauthorizedException.class);
        }
    }

    @Test
    void passiveAlternativeNeverPublishesAnActiveResult() {
        for (Object target : List.of(new PassiveAudit(), new PassiveAuditSwapped())) {
            var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                    new AuthenticatingInterceptor(new FixedUserProvider(ADMIN), true),
                    List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                    type -> null, null, false, null);
            var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
            var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
            assertTrue(handler.getInvoker(message).orElseThrow().isPassive());
        }
    }

    @Test
    void manyMethodsHaveOneChainAndOneWarning() {
        var wraps = new AtomicInteger();
        HandlerDecorator counted = handler -> {
            wraps.incrementAndGet();
            return handler;
        };
        Logger logger = (Logger) LoggerFactory.getLogger(MethodSelection.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                    new AuthenticatingInterceptor(new FixedUserProvider(ADMIN), true).andThen(counted),
                    List.of(new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                    type -> null, null, false, null);
            var handler = factory.createHandler(new Many(), (c, e) -> true, List.of()).orElseThrow();
            for (int i = 0; i < 2; i++) {
                var message = new DeserializingMessage(new Message(new Greet()), MessageType.COMMAND, null);
                assertEquals("a", handler.getInvoker(message).orElseThrow().invoke());
            }
            assertEquals(1, wraps.get());
            assertEquals(1, logs.list.stream().filter(e -> e.getFormattedMessage().contains(Many.class.getName())).count());
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    static class Many {
        @HandleCommand @RequiresAnyRole("admin") String a(Greet message) { return "a"; }
        @HandleCommand @RequiresAnyRole("admin") String b(Greet message) { return "b"; }
        @HandleCommand @RequiresAnyRole("admin") String c(Greet message) { return "c"; }
        @HandleCommand @RequiresAnyRole("admin") String d(Greet message) { return "d"; }
        @HandleCommand @RequiresAnyRole("admin") String e(Greet message) { return "e"; }
        @HandleCommand @RequiresAnyRole("admin") String f(Greet message) { return "f"; }
        @HandleCommand @RequiresAnyRole("admin") String g(Greet message) { return "g"; }
        @HandleCommand @RequiresAnyRole("admin") String h(Greet message) { return "h"; }
        @HandleCommand @RequiresAnyRole("admin") String i(Greet message) { return "i"; }
        @HandleCommand @RequiresAnyRole("admin") String j(Greet message) { return "j"; }
    }

    static class TriggerContext {
        @HandleCommand @RequiresAnyRole("admin") String edit(Greet input, Object payload) { return "edit"; }
        @HandleCommand String read(@Trigger Greet cause, Object payload) { return "general"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void triggerOfTheSameTypeCannotMakeAGeneralMethodSpecific(boolean broad) {
        var correlation = DefaultCorrelationDataProvider.INSTANCE;
        var previous = new DeserializingMessage(new Message(new Greet()), MessageType.QUERY, null);
        var metadata = Metadata.of(correlation.getTriggerKey(), Greet.class.getName())
                .with(correlation.getCorrelationIdKey(), previous.getMessageId())
                .with(correlation.getTriggerTypeKey(), MessageType.QUERY.name());
        var message = new DeserializingMessage(new Message(new Greet(), metadata), MessageType.COMMAND, null);
        previous.apply(m -> TriggerParameterResolver.rememberLocalTrigger(message));
        var factory = new DefaultHandlerFactory(MessageType.COMMAND,
                new AuthenticatingInterceptor(new FixedUserProvider(CUSTOMER), broad),
                List.of(new TriggerParameterResolver(null, null), new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        var handler = factory.createHandler(new TriggerContext(), (c, e) -> true, List.of()).orElseThrow();
        assertThrows(UnauthorizedException.class, () -> handler.getInvoker(message).orElseThrow().invoke());
    }

    @RequiresAnyRole("member")
    static class InheritedAnswer {
        @HandleQuery(passive = true) @NoUserRequired void audit(Greet query) { throw new AssertionError(); }
        @HandleQuery String reader(Greet query, Metadata metadata) { return "member"; }
    }

    @RequiresAnyRole("member")
    static class InheritedAnswerSwapped {
        @HandleQuery(passive = true) @NoUserRequired void audit(Greet query, Metadata metadata) { throw new AssertionError(); }
        @HandleQuery String reader(Greet query) { return "member"; }
    }

    static class MultipleAudits {
        @HandleQuery(passive = true) @RequiresAnyRole("admin") void admin(Greet q, Metadata m) { throw new AssertionError(); }
        @HandleQuery(passive = true) void audit(Greet q) { throw new AssertionError(); }
        @HandleQuery String view(Greet q) { return "view"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void passiveOverrideCannotReplaceAnActiveInheritedAnswer(boolean sync) {
        for (var target : List.of(new InheritedAnswer(), new InheritedAnswerSwapped())) {
            fixture(sync, new MockUser("member"), target).whenQuery(new Greet()).expectResult("member");
            fixture(sync, CUSTOMER, target).whenQuery(new Greet()).expectExceptionalResult(UnauthorizedException.class);
        }
        fixture(sync, CUSTOMER, new MultipleAudits()).whenQuery(new Greet()).expectResult("view");
    }

    static class FailingAudit {
        @HandleQuery(passive = true) @RequiresAnyRole("admin") void audit(Greet query) { throw new AssertionError(); }
        @HandleQuery String answer(Greet query, Metadata metadata) { return "answer"; }
    }

    static class FailingAuditSwapped {
        @HandleQuery(passive = true) @RequiresAnyRole("admin") void audit(Greet query, Metadata m) { throw new AssertionError(); }
        @HandleQuery String answer(Greet query) { return "answer"; }
    }

    @Test
    void failedPassiveRoleLookupKeepsAnActiveFailureDescriptor() {
        var failure = new IllegalStateException("lookup");
        var user = new User() {
            @Override public String id() { return "reader"; }
            @Override public boolean hasRole(String role) { throw failure; }
        };
        var factory = new DefaultHandlerFactory(MessageType.QUERY,
                new AuthenticatingInterceptor(new FixedUserProvider(user), true),
                List.of(new MetadataParameterResolver(), new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        for (var target : List.of(new FailingAudit(), new FailingAuditSwapped())) {
            var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
            var message = new DeserializingMessage(new Message(new Greet()), MessageType.QUERY, null);
            var invoker = handler.getInvoker(message).orElseThrow();
            assertFalse(invoker.isPassive());
            assertSame(failure, assertThrows(IllegalStateException.class, invoker::invoke));
        }
    }

    static class AnyRoutes {
        @HandleWeb("/live") @RequiresAnyRole("admin") String first() { return "admin"; }
        @HandleWeb("/live") String second() { return "open"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anyRoutesOnlySelectByRoleForHttp(boolean broad) {
        var auth = new AuthenticatingInterceptor(new FixedUserProvider(CUSTOMER), broad);
        var routes = new DefaultHandlerFactory(MessageType.WEBREQUEST, auth, List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null)
                .createHandler(new AnyRoutes(), (c, e) -> true, List.of()).orElseThrow();
        for (var method : List.of(HttpRequestMethod.GET, HttpRequestMethod.WS_MESSAGE, HttpRequestMethod.WS_HANDSHAKE)) {
            var request = WebRequest.builder().method(method).url("/live").build();
            var message = new DeserializingMessage(request, MessageType.WEBREQUEST, null);
            var invoker = routes.getInvoker(message).orElseThrow();
            if (method == HttpRequestMethod.GET) {
                assertEquals("open", invoker.invoke());
            } else {
                assertThrows(UnauthorizedException.class, invoker::invoke);
            }
        }
    }

    static class Overlap {
        @HandleCommand void one(Greet input, Object payload) {}
        @HandleCommand void two(Greet input, Object payload) {}
        @HandleCommand void other(Object payload) {}
    }

    @Test
    void overlappingInputGroupsShareOneOrderedList() {
        var methods = HandlerInspector.inspectMethods(Overlap.class,
                List.<ParameterResolver<? super DeserializingMessage>>of(new PayloadParameterResolver()),
                HandlerConfiguration.<DeserializingMessage>builder().methodAnnotation(HandleCommand.class).build());
        var peers = HandlerInspector.potentialAlternatives(methods);
        assertEquals(3, peers.size());
        var first = peers.values().iterator().next();
        assertEquals(methods, first);
        peers.values().forEach(group -> assertSame(first, group));
    }

    static class Plain {
        @HandleQuery String one(Metadata metadata, Object payload) { return "general"; }
        @HandleQuery String two(CharSequence payload) { return "specific"; }
    }

    @Test
    void unrestrictedOverloadsKeepTheirOriginalOrder() {
        for (var decorator : List.of(HandlerDecorator.noOp, new AuthenticatingInterceptor(new FixedUserProvider(ADMIN)))) {
            var handler = new DefaultHandlerFactory(MessageType.QUERY, decorator,
                    List.of(new MetadataParameterResolver(), new PayloadParameterResolver()),
                    MethodInvocationValidator.noOp(), type -> null, null, false, null)
                    .createHandler(new Plain(), (c, e) -> true, List.of()).orElseThrow();
            var message = new DeserializingMessage(new Message("value"), MessageType.QUERY, null);
            assertEquals("general", handler.getInvoker(message).orElseThrow().invoke());
        }
    }

    static class DynamicContext {
        @HandleQuery @RequiresAnyRole("admin") String edit(Greet q, Object value) { return "admin"; }
        @HandleQuery String general(Greet context, Object value) { throw new AssertionError(); }
    }

    static class DynamicFirst {
        @HandleQuery @RequiresAnyRole("admin") String edit(Greet q) { return "admin"; }
        @HandleQuery String general(Greet context, Object value) { throw new AssertionError(); }
    }

    static class SpecificLast {
        @HandleQuery @RequiresAnyRole("admin") String edit(Object value, String q) { return "admin"; }
        @HandleQuery String general(CharSequence q) { throw new AssertionError(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyActualPayloadBindingsDetermineSpecificity(boolean broad) {
        var matches = new AtomicInteger();
        ParameterResolver<DeserializingMessage> context = (p, a) -> {
            if (p.getDeclaringExecutable().getName().equals("general") && p.getType() == Greet.class) {
                return m -> {
                    matches.incrementAndGet();
                    return new Greet();
                };
            }
            return null;
        };
        var factory = new DefaultHandlerFactory(MessageType.QUERY,
                new AuthenticatingInterceptor(new FixedUserProvider(CUSTOMER), broad),
                List.of(context, new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        for (Object target : List.of(new DynamicContext(), new DynamicFirst(), new SpecificLast())) {
            matches.set(0);
            var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
            var input = new Message(target instanceof SpecificLast ? "hello" : new Greet());
            var message = new DeserializingMessage(input, MessageType.QUERY, null);
            assertThrows(UnauthorizedException.class, () -> handler.getInvoker(message).orElseThrow().invoke());
            if (target instanceof DynamicFirst) {
                assertEquals(1, matches.get());
            }
        }
    }

    @Test
    void contextOnlyBindingCanTieWithAParameterlessMethod() {
        class Handler {
            @HandleQuery @RequiresAnyRole("admin") String edit(Greet context) { return "edit"; }
            @HandleQuery String read() { return "read"; }
        }
        ParameterResolver<DeserializingMessage> context = (p, a) -> p.getType() == Greet.class
                ? m -> new Greet() : null;
        var factory = new DefaultHandlerFactory(MessageType.QUERY,
                new AuthenticatingInterceptor(new FixedUserProvider(CUSTOMER), true),
                List.of(context, new PayloadParameterResolver()), MethodInvocationValidator.noOp(),
                type -> null, null, false, null);
        var handler = factory.createHandler(new Handler(), (c, e) -> true, List.of()).orElseThrow();
        var message = new DeserializingMessage(new Message("other"), MessageType.QUERY, null);
        assertEquals("read", handler.getInvoker(message).orElseThrow().invoke());
    }

    static class WebPassive {
        @HandleGet("/view") String answer() { return "answer"; }
        @HandleGet(value = "/view", passive = true) @RequiresAnyRole("admin") void audit() {}
    }

    static class WebPassiveSwapped {
        @HandleGet(value = "/view", passive = true) @RequiresAnyRole("admin") void answer() {}
        @HandleGet("/view") String audit() { return "answer"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void passiveHttpAttributesRequireBroadSelection(boolean broad) {
        var request = WebRequest.builder().method(HttpRequestMethod.GET).url("/view").build();
        var input = new DeserializingMessage(request, MessageType.WEBREQUEST, null);
        var auth = new AuthenticatingInterceptor(new FixedUserProvider(ADMIN), broad);
        for (var target : List.of(new WebPassive(), new WebPassiveSwapped())) {
            boolean ordinary = passiveRoute(target, HandlerDecorator.noOp, input);
            assertEquals(broad || ordinary, passiveRoute(target, auth, input));
        }
    }

    private boolean passiveRoute(Object target, HandlerDecorator decorator, DeserializingMessage input) {
        var factory = new DefaultHandlerFactory(MessageType.WEBREQUEST, decorator, List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        return factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow()
                .getInvoker(input).orElseThrow().isPassive();
    }
}
