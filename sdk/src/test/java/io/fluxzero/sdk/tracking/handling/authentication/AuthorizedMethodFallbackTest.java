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
import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Member;
import io.fluxzero.sdk.publishing.RequestHandler;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.Stateful;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.HandleWeb;
import io.fluxzero.sdk.web.HttpRequestMethod;
import io.fluxzero.sdk.web.PathParam;
import io.fluxzero.sdk.web.ServeStatic;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A handler class may declare several methods that match a message equally well and that differ in who may call them.
 * The sender gets a restricted method that it may call, otherwise a method that is open to everyone. Only methods
 * between which the inspection order would decide take each other's place.
 */
class AuthorizedMethodFallbackTest {
    private static final User ADMIN = new MockUser("admin"), CUSTOMER = new MockUser("customer"),
            SUPPORT = new MockUser("support");

    private static final User FAILING = new User() {
        @Override
        public String id() {
            return "failing";
        }

        @Override
        public boolean hasRole(String role) {
            throw new IllegalStateException("lookup failed");
        }
    };

    private static final User BROKEN = new User() {
        @Override
        public String id() {
            return "broken";
        }

        @Override
        public boolean hasRole(String role) {
            throw new AssertionError("lookup broke");
        }
    };

    private final AtomicReference<User> user = new AtomicReference<>();

    private TestFixture fixture(boolean sync, Object... handlers) {
        return fixture(sync, DefaultFluxzero.builder(), handlers);
    }

    private TestFixture fixture(boolean sync, FluxzeroBuilder builder, Object... handlers) {
        builder.registerUserProvider(new FixedUserProvider(user::get));
        return sync ? TestFixture.create(builder, handlers) : TestFixture.createAsync(builder, handlers);
    }

    private TestFixture as(User user, TestFixture fixture) {
        this.user.set(user);
        return fixture;
    }

    private static ThrowingPredicate<WebResponse> ok(String body) {
        return r -> r.getStatus() == 200 && body.equals(r.getPayloadAs(String.class));
    }

    private static ThrowingPredicate<WebResponse> status(int status) {
        return r -> r.getStatus() == status;
    }

    /*
        Whether the restricted method of the class is inspected before its other method. The classes of a pair must
        differ in this, or the pair covers one order only.
     */
    private static boolean restrictedFirst(Class<?> type) {
        List<java.lang.reflect.Method> methods = ReflectionUtils.getAllMethods(type).stream()
                .filter(m -> List.of("first", "second").contains(m.getName())).toList();
        assertEquals(2, methods.size());
        return methods.getFirst().isAnnotationPresent(RequiresAnyRole.class);
    }

    private static boolean adminFirst(Class<?> type) {
        return ReflectionUtils.getAllMethods(type).stream()
                .filter(m -> m.getDeclaringClass() == type && m.isAnnotationPresent(RequiresAnyRole.class))
                .findFirst().orElseThrow().getAnnotation(RequiresAnyRole.class).value()[0].equals("admin");
    }

    @Test
    void thePairsOfHandlersCoverBothInspectionOrders() {
        assertNotEquals(restrictedFirst(RestrictedFirst.class), restrictedFirst(UnrestrictedFirst.class));
        assertNotEquals(restrictedFirst(ClassRequiresUser.class), restrictedFirst(ClassRequiresUserSwapped.class));
        assertNotEquals(restrictedFirst(OtherParameterType.class), restrictedFirst(OtherParameterTypeSwapped.class));
        assertNotEquals(restrictedFirst(LocalDashboards.class), restrictedFirst(LocalDashboardsForOthersFirst.class));
    }

    /*
        The sender gets the method that it may call
     */

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRequirementOfTheMethodItselfGoesBeforeOneOfItsClass(boolean sync) {
        // Both methods require a user through their class; only the requirement of the method tells them apart
        for (Object handler : List.of(new ClassRequiresUser(), new ClassRequiresUserSwapped())) {
            var fixture = fixture(sync, handler);
            as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
            as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
            as(null, fixture).whenCommand(new Greet()).expectExceptionalResult(UnauthenticatedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherMethodHandlesTheMessageWhenTheFirstIsNotAllowed(boolean sync) {
        var fixture = fixture(sync, new Dashboards());
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
        // The choice is made for every message: an earlier answer does not decide for the next sender
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherMethodHandlesTheMessageWhenTheFirstIsSkippedSilently(boolean sync) {
        var fixture = fixture(sync, new SilentDashboards());
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRestrictedMethodGoesBeforeAnEqualMethodForEveryone(boolean sync) {
        // Whichever of the two the inspection order puts first
        for (Object handler : List.of(new RestrictedFirst(), new UnrestrictedFirst())) {
            var fixture = fixture(sync, handler);
            as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
            as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
            as(null, fixture).whenCommand(new Greet()).expectResult("hello");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theBestMatchingMethodStillDecidesWhenNoMethodIsAllowed(boolean sync) {
        var fixture = fixture(sync, new AdminOrSupport());
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectExceptionalResult(UnauthorizedException.class);
        as(null, fixture).whenQuery(new GetDashboard()).expectExceptionalResult(UnauthenticatedException.class);
        as(SUPPORT, fixture).whenQuery(new GetDashboard()).expectResult("support dashboard");
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void thePayloadMayBeAnyParameterOrNone(boolean sync) {
        var fixture = fixture(sync, new OtherParameters());
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLocalHandlerChoosesForEveryMessageToo(boolean sync) {
        // Whichever method the inspection order puts first: a prepared choice must not be kept for the next sender
        for (Object handler : List.of(new LocalDashboards(), new LocalDashboardsForOthersFirst())) {
            var fixture = fixture(sync, handler);
            as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
            as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
            as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
            as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
            as(CUSTOMER, fixture).whenQuery(new Greet()).expectResult("hello");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void customMessagesAndSchedulesChooseToo(boolean sync) {
        var fixture = fixture(sync, new CustomAndSchedule());
        as(ADMIN, fixture).whenCustom("greetings", new Greet()).expectEvents("admin greeting");
        as(CUSTOMER, fixture).whenCustom("greetings", new Greet()).expectEvents("greeting");
        as(CUSTOMER, fixture).whenScheduleExpires(new Greet()).expectEvents("scheduled greeting");
        as(ADMIN, fixture).whenScheduleExpires(new Greet()).expectEvents("admin scheduled greeting");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPayloadThatHandlesItselfChoosesToo(boolean sync) {
        var fixture = fixture(sync);
        for (Object query : List.of(new SelfHandled(), new SelfHandledSwapped(), new SelfTracked(),
                                    new SelfTrackedSwapped())) {
            as(ADMIN, fixture).whenQuery(query).expectResult("admin");
            as(CUSTOMER, fixture).whenQuery(query).expectResult("others");
            // A payload that is not tracked is handled where it is sent, so the failure is not wrapped
            boolean local = sync || query.getClass().getAnnotation(TrackSelf.class) == null;
            // Resolve the anonymous test sender by ID so its own role lookup runs.
            as(FAILING, fixture.withProperty(USE_USER_ID_METADATA_PROPERTY, true))
                    .whenQuery(query).expectExceptionalResult(failedLookup(local));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void methodsOfDifferentClassesKeepTheirInspectionOrder(boolean sync) {
        // The order of methods that a class inherits from different types is not left to the JVM
        for (Object handler : List.of(new Inherited(), new InheritedSwapped())) {
            var fixture = fixture(sync, handler);
            if (restrictedFirst(handler.getClass())) {
                as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
                as(CUSTOMER, fixture).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
            } else {
                as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello");
                as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodDoesNotTakeOverFromTheMethodThatOverridesIt(boolean sync) {
        // With another return type both are handler methods, but invoking either runs the overriding method
        var fixture = fixture(sync, new Overriding());
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
    }

    static class Overridden {
        @HandleCommand
        Object first(Greet command) {
            return "hello";
        }
    }

    static class Overriding extends Overridden {
        @Override
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "hello admin";
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodThatIsDeclaredInAnotherWayKeepsItsInspectionOrder(boolean sync) {
        // A passive method does not answer, so it is no alternative for a method that does
        for (Object handler : List.of(new PassiveAudit(), new PassiveAuditSwapped())) {
            var fixture = fixture(sync, handler);
            if (ReflectionUtils.getAllMethods(handler.getClass()).stream()
                    .filter(m -> m.isAnnotationPresent(HandleCommand.class)).findFirst().orElseThrow()
                    .getAnnotation(HandleCommand.class).passive()) {
                continue; // Nothing answers the command, as before
            }
            as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello");
            as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
        }
    }

    static class PassiveAudit {
        @HandleCommand(passive = true)
        @RequiresAnyRole("admin")
        void first(Greet command) {
        }

        @HandleCommand
        String second(Greet command) {
            return "hello";
        }
    }

    static class PassiveAuditSwapped {
        @HandleCommand
        String first(Greet command) {
            return "hello";
        }

        @HandleCommand(passive = true)
        @RequiresAnyRole("admin")
        void second(Greet command) {
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPublicMethodStaysBeforeAMethodThatIsNot(boolean sync) {
        // Reflection lists the public methods of a class first, so this order was never left to the JVM
        as(ADMIN, fixture(sync, new PublicRestricted())).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture(sync, new PublicRestricted())).whenCommand(new Greet())
                .expectExceptionalResult(UnauthorizedException.class);
        as(ADMIN, fixture(sync, new PublicOpen())).whenCommand(new Greet()).expectResult("hello");
        as(CUSTOMER, fixture(sync, new PublicOpen())).whenCommand(new Greet()).expectResult("hello");
    }

    static class PublicRestricted {
        @HandleCommand
        @RequiresAnyRole("admin")
        public String first(Greet command) {
            return "hello admin";
        }

        @HandleCommand
        String second(Greet command) {
            return "hello";
        }
    }

    static class PublicOpen {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "hello admin";
        }

        @HandleCommand
        public String second(Greet command) {
            return "hello";
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSenderThatMayCallSeveralRestrictedMethodsGetsTheFirstByName(boolean sync) {
        as(ADMIN, fixture(sync, new NarrowFirst())).whenCommand(new Greet()).expectResult("narrow");
        as(SUPPORT, fixture(sync, new NarrowFirst())).whenCommand(new Greet()).expectResult("wide");
        as(ADMIN, fixture(sync, new WideFirst())).whenCommand(new Greet()).expectResult("wide");
        as(SUPPORT, fixture(sync, new WideFirst())).whenCommand(new Greet()).expectResult("wide");
    }

    static class NarrowFirst {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "narrow";
        }

        @HandleCommand
        @RequiresAnyRole({"admin", "support"})
        String second(Greet command) {
            return "wide";
        }
    }

    static class WideFirst {
        @HandleCommand
        @RequiresAnyRole({"admin", "support"})
        String first(Greet command) {
            return "wide";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "narrow";
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void allMethodsOfAClassAreInvokedOnTheSameInstance(boolean sync) {
        Counting.instances.set(0);
        var fixture = fixture(sync, Counting.class);
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("admin 1");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("others 2");
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("admin 3");
        assertEquals(1, Counting.instances.get());
    }

    static class Counting {
        static final AtomicInteger instances = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();

        Counting() {
            instances.incrementAndGet();
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "admin " + calls.incrementAndGet();
        }

        @HandleCommand
        String second(Greet command) {
            return "others " + calls.incrementAndGet();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClassThatIsRegisteredAsKotlinClassChoosesToo(boolean sync) throws Exception {
        var toKotlinClass = Class.forName("kotlin.jvm.JvmClassMappingKt").getMethod("getKotlinClass", Class.class);
        for (Class<?> type : List.of(RestrictedFirst.class, UnrestrictedFirst.class)) {
            var fixture = fixture(sync, toKotlinClass.invoke(null, type));
            as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
            as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodThatIsHandledWhereItIsSentStaysBeforeATrackedMethod(boolean sync) {
        // Only the local method is known where the message is sent, so a tracked method is no alternative for it
        as(ADMIN, fixture(sync, new LocalRestricted())).whenCommand(new Greet()).expectResult("local admin");
        as(CUSTOMER, fixture(sync, new LocalRestricted())).whenCommand(new Greet())
                .expectExceptionalResult(UnauthorizedException.class);
        as(ADMIN, fixture(sync, new LocalOpen())).whenCommand(new Greet()).expectResult("local");
        as(CUSTOMER, fixture(sync, new LocalOpen())).whenCommand(new Greet()).expectResult("local");
    }

    static class LocalRestricted {
        @HandleCommand
        @LocalHandler
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "local admin";
        }

        @HandleCommand
        String second(Greet command) {
            return "tracked";
        }
    }

    static class LocalOpen {
        @HandleCommand
        @LocalHandler
        String first(Greet command) {
            return "local";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "tracked admin";
        }
    }

    @Test
    void aRequestThatHasExpiredIsDroppedWithoutLookingUpItsSender() {
        AtomicInteger userLookups = new AtomicInteger(), roleLookups = new AtomicInteger();
        User sender = new User() {
            @Override
            public String id() {
                return "customer";
            }

            @Override
            public boolean hasRole(String role) {
                roleLookups.incrementAndGet();
                return false;
            }
        };
        var interceptor = new AuthenticatingInterceptor(new FixedUserProvider(sender) {
            @Override
            public User fromMessage(HasMessage message) {
                userLookups.incrementAndGet();
                return sender;
            }
        });
        Handler<DeserializingMessage> handler = new DefaultHandlerFactory(
                MessageType.COMMAND, interceptor, List.of(new PayloadParameterResolver()),
                MethodInvocationValidator.noOp(), type -> null, null, false, null)
                .createHandler(new Expiring(), (type, method) -> true, List.of()).orElseThrow();

        Instant sent = Instant.now().minusSeconds(40);
        var expired = new SerializedMessage(
                new Data<>(new byte[0], Greet.class.getName(), 0),
                Metadata.empty().with(RequestHandler.REQUEST_TIMEOUT_METADATA_KEY, 1_000L), "expired",
                sent.toEpochMilli());
        expired.setIndex(IndexUtils.indexFromTimestamp(sent));
        assertTrue(handler.getInvoker(new DeserializingMessage(
                expired, type -> new Greet(), MessageType.COMMAND, null, null)).isEmpty());
        assertEquals(0, userLookups.get());
        assertEquals(0, roleLookups.get());

        var fresh = new SerializedMessage(new Data<>(new byte[0], Greet.class.getName(), 0), Metadata.empty(),
                                          "fresh", Instant.now().toEpochMilli());
        assertEquals("second", handler.getInvoker(new DeserializingMessage(
                fresh, type -> new Greet(), MessageType.COMMAND, null, null)).orElseThrow().getMethod().getName());
        assertTrue(userLookups.get() > 0);
    }

    static class ExpireReader {
        @HandleGet("/mixed") String first() { return "reader"; }
        @HandleGet(value = "/mixed", skipExpiredRequests = false) @RequiresAnyRole("admin")
        String second() { return "admin"; }
    }

    static class ExpireReaderSwapped {
        @HandleGet(value = "/mixed", skipExpiredRequests = false) @RequiresAnyRole("admin")
        String first() { return "admin"; }
        @HandleGet("/mixed") String second() { return "reader"; }
    }

    @Test
    void expirationAppliesToEachRouteCandidate() {
        for (var target : List.of(new ExpireReader(), new ExpireReaderSwapped())) {
            var factory = new DefaultHandlerFactory(MessageType.WEBREQUEST,
                    new AuthenticatingInterceptor(new FixedUserProvider(ADMIN)), List.of(new PayloadParameterResolver()),
                    MethodInvocationValidator.noOp(), type -> null, null, false, null);
            var handler = factory.createHandler(target, (c, e) -> true, List.of()).orElseThrow();
            var sent = Instant.now().minusSeconds(40);
            var request = WebRequest.builder().method(HttpRequestMethod.GET).url("/mixed").build();
            var expired = new SerializedMessage(new Data<>(new byte[0], String.class.getName(), 0),
                    request.getMetadata().with(RequestHandler.REQUEST_TIMEOUT_METADATA_KEY, 1_000L),
                    "expired", sent.toEpochMilli());
            expired.setIndex(IndexUtils.indexFromTimestamp(sent));
            var message = new DeserializingMessage(expired, type -> "", MessageType.WEBREQUEST, null, null);
            assertEquals("admin", handler.getInvoker(message).orElseThrow().invoke());
        }
    }

    static class Expiring {
        @HandleCommand(skipExpiredRequests = true)
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "hello admin";
        }

        @HandleCommand(skipExpiredRequests = true)
        String second(Greet command) {
            return "hello";
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStatefulHandlerKeepsItsInspectionOrder(boolean sync) {
        // It is created once, since it keeps state
        var stateful = new OpenCustomer("c", List.of(new OpenPayment("p")));
        if (restrictedFirst(OpenPayment.class)) {
            as(ADMIN, fixture(sync, OpenCustomer.class)).givenStateful(stateful)
                    .whenCommand(new Capture("p")).expectEvents("admin");
            as(CUSTOMER, fixture(sync, OpenCustomer.class)).givenStateful(stateful)
                    .whenCommand(new Capture("p")).expectExceptionalResult(UnauthorizedException.class);
        } else {
            as(ADMIN, fixture(sync, OpenCustomer.class)).givenStateful(stateful)
                    .whenCommand(new Capture("p")).expectEvents("others");
            as(CUSTOMER, fixture(sync, OpenCustomer.class)).givenStateful(stateful)
                    .whenCommand(new Capture("p")).expectEvents("others");
        }
    }

    /*
        A message that an inner interceptor replaces
     */

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageThatDataProtectionReplacesGetsTheSameMethod(boolean sync) {
        var fixture = fixture(sync, new ProtectedHandler());
        as(ADMIN, fixture).whenCommand(new Secret("x")).expectResult("admin x");
        as(CUSTOMER, fixture).whenCommand(new Secret("x")).expectResult("customer x");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theSenderThatWasAuthorizedDecidesForACopyOfTheMessage(boolean sync) {
        // The interceptor hands on a copy that names an administrator as its sender
        HandlerInterceptor renaming = (function, invoker) -> m -> {
            UserProvider users = Fluxzero.get().userProvider();
            return function.apply(m.withMetadata(
                    users.addToMetadata(users.removeFromMetadata(m.getMetadata()), ADMIN)));
        };
        class Profile {
            @HandleGet("/profile") String profile(User user) {
                return user.hasRole("customer") ? "customer" : "wrong sender";
            }
        }
        as(CUSTOMER, fixture(sync, DefaultFluxzero.builder().addHandlerInterceptor(
                renaming, MessageType.WEBREQUEST), new Profile())).whenGet("/profile").expectWebResponse(ok("customer"));
        // Also for methods of a web route that declare other parameters
        assertNotEquals(restrictedFirst(WebOtherParameters.class), restrictedFirst(WebOtherParametersSwapped.class));
        for (Object handler : List.of(new WebOtherParameters(), new WebOtherParametersSwapped())) {
            as(ADMIN, fixture(sync, handler)).whenGet("/m/7").expectWebResponse(ok("admin"));
            as(CUSTOMER, fixture(sync, DefaultFluxzero.builder().addHandlerInterceptor(
                    renaming, MessageType.WEBREQUEST), handler)).whenGet("/m/7").expectWebResponse(ok("others"));
        }
        for (Object handler : List.of(new RestrictedFirst(), new UnrestrictedFirst(), new AdminOrSupport())) {
            var fixture = fixture(sync, DefaultFluxzero.builder().addHandlerInterceptor(
                    renaming, MessageType.COMMAND, MessageType.QUERY), handler);
            if (handler instanceof AdminOrSupport) {
                as(SUPPORT, fixture).whenQuery(new GetDashboard()).expectResult("support dashboard");
                as(CUSTOMER, fixture).whenQuery(new GetDashboard())
                        .expectExceptionalResult(UnauthorizedException.class);
            } else {
                as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
            }
        }
    }

    /*
        Only an equally matching method takes over
     */

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLessSpecificMethodDoesNotTakeOver(boolean sync) {
        var fixture = fixture(sync, new SpecificAndGeneral());
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("specific for admin");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectExceptionalResult(UnauthorizedException.class);
        as(CUSTOMER, fixture).whenQuery(new Greet()).expectResult("general");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodThatIsLessSpecificThroughAllowedClassesDoesNotTakeOver(boolean sync) {
        var fixture = fixture(sync, new AllowedClassesHandler());
        as(ADMIN, fixture).whenCommand(new DeleteUser()).expectResult("delete");
        as(CUSTOMER, fixture).whenCommand(new DeleteUser()).expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodWithAnotherParameterTypeDoesNotTakeOver(boolean sync) {
        for (Object handler : List.of(new OtherParameterType(), new OtherParameterTypeSwapped())) {
            var fixture = fixture(sync, handler);
            as(ADMIN, fixture).whenCommand(new Greet()).expectResult("specific");
            as(CUSTOMER, fixture).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodWithFewerParametersDoesNotTakeOver(boolean sync) {
        var fixture = fixture(sync, new MoreParameters());
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodForAnotherMessageDoesNotTakeOver(boolean sync) {
        var fixture = fixture(sync, new UnrelatedMessages());
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectExceptionalResult(UnauthorizedException.class);
        as(CUSTOMER, fixture).whenQuery(new Greet()).expectResult("hello");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodForAnUnrelatedTypeOfThePayloadDoesNotTakeOver(boolean sync) throws Exception {
        // The inspection order decides between methods for unrelated types, as it does without restrictions
        var methods = ReflectionUtils.getAllMethods(UnrelatedTypes.class);
        boolean restrictedFirst = methods.indexOf(UnrelatedTypes.class.getDeclaredMethod("restricted", Audited.class))
                                  < methods.indexOf(UnrelatedTypes.class.getDeclaredMethod("open", Named.class));
        var fixture = fixture(sync, new UnrelatedTypes());
        if (restrictedFirst) {
            as(ADMIN, fixture).whenCommand(new Both()).expectResult("restricted");
            as(CUSTOMER, fixture).whenCommand(new Both()).expectExceptionalResult(UnauthorizedException.class);
        } else {
            as(ADMIN, fixture).whenCommand(new Both()).expectResult("open");
            as(CUSTOMER, fixture).whenCommand(new Both()).expectResult("open");
        }
    }

    /*
        A role lookup that fails
     */

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailingRoleLookupIsReportedAndNotAnsweredByAnotherMethod(boolean sync) {
        // Whichever method the inspection order puts first
        for (Object handler : List.of(new RestrictedFirst(), new UnrestrictedFirst())) {
            as(FAILING, fixture(sync, handler).withProperty(USE_USER_ID_METADATA_PROPERTY, true))
                    .whenCommand(new Greet())
                    .expectExceptionalResult(failedLookup(sync));
            // An error is reported too, and does not leave the request unanswered
            as(BROKEN, fixture(sync, handler).withProperty(USE_USER_ID_METADATA_PROPERTY, true))
                    .whenCommand(new Greet()).expectExceptionalResult(
                            sync ? e -> e instanceof AssertionError && "lookup broke".equals(e.getMessage())
                                    : e -> e instanceof TechnicalException);
        }
    }

    /*
        The sender is asked once for a message. A lookup that fails after the method was authorized, while an inner
        interceptor hands on a copy of the message, does not put another method in its place.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLookupThatFailsAfterTheMethodWasAuthorizedChangesNothing(boolean sync) {
        AtomicBoolean failing = new AtomicBoolean();
        AtomicInteger lookups = new AtomicInteger();
        User customer = new User() {
            @Override
            public String id() {
                return "customer";
            }

            @Override
            public boolean hasRole(String role) {
                lookups.incrementAndGet();
                if (failing.get()) {
                    throw new IllegalStateException("lookup failed");
                }
                return false;
            }
        };
        HandlerInterceptor copying = (function, invoker) -> m -> {
            failing.set(true);
            try {
                return function.apply(m.withMetadata(m.getMetadata().with("copied", "true")));
            } finally {
                failing.set(false);
            }
        };
        for (Object handler : List.of(new RestrictedFirst(), new UnrestrictedFirst(), new ProtectedHandler())) {
            lookups.set(0);
            var fixture = fixture(sync, DefaultFluxzero.builder().addHandlerInterceptor(
                    copying, MessageType.COMMAND), handler).withProperty(USE_USER_ID_METADATA_PROPERTY, true);
            if (handler instanceof ProtectedHandler) {
                as(customer, fixture).whenCommand(new Secret("x")).expectResult("customer x");
            } else {
                as(customer, fixture).whenCommand(new Greet()).expectResult("hello");
            }
            assertEquals(1, lookups.get());
        }
    }

    /*
        The same holds whatever message the inner interceptor hands on: a message that it builds anew shares nothing
        with the message that was authorized. Both methods are restricted here, so a lookup that fails would leave
        the choice to the inspection order.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theAuthorizedMethodStaysSelectedForAnyMessageThatIsHandedOn(boolean sync) {
        AtomicBoolean failing = new AtomicBoolean();
        User support = new User() {
            @Override
            public String id() {
                return "support";
            }

            @Override
            public boolean hasRole(String role) {
                if (failing.get()) {
                    throw new IllegalStateException("lookup failed");
                }
                return "support".equals(role);
            }
        };
        HandlerInterceptor rebuilding = (function, invoker) -> m -> {
            failing.set(true);
            try {
                return function.apply(new DeserializingMessage(
                        m.toMessage(), m.getMessageType(), m.getTopic(), Fluxzero.get().serializer()));
            } finally {
                failing.set(false);
            }
        };
        assertNotEquals(adminFirst(AdminThenSupport.class), adminFirst(SupportThenAdmin.class));
        for (Object handler : List.of(new AdminThenSupport(), new SupportThenAdmin())) {
            as(support, fixture(sync, DefaultFluxzero.builder().addHandlerInterceptor(
                    rebuilding, MessageType.COMMAND), handler).withProperty(USE_USER_ID_METADATA_PROPERTY, true))
                    .whenCommand(new Greet()).expectResult("support");
        }
    }

    record Capture(String paymentId) {
    }

    @Stateful
    record OpenCustomer(@EntityId @Association String customerId, @Member List<OpenPayment> payments) {
    }

    record OpenPayment(@Association String paymentId) {
        @HandleCommand
        @RequiresAnyRole("admin")
        void first(Capture command) {
            Fluxzero.publishEvent("admin");
        }

        @HandleCommand
        void second(Capture command) {
            Fluxzero.publishEvent("others");
        }
    }

    interface AdminApi {
        @HandleCommand
        @RequiresAnyRole("admin")
        default String first(Greet command) {
            return "hello admin";
        }
    }

    static class OpenBase {
        @HandleCommand
        String second(Greet command) {
            return "hello";
        }
    }

    static class Inherited extends OpenBase implements AdminApi {
    }

    interface OpenApi {
        @HandleCommand
        default String first(Greet command) {
            return "hello";
        }
    }

    static class AdminBase {
        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "hello admin";
        }
    }

    static class InheritedSwapped extends AdminBase implements OpenApi {
    }

    static class WebOtherParameters {
        @HandleGet("/m/{id}")
        @RequiresAnyRole("admin")
        String first(@PathParam("id") String id) {
            return "admin";
        }

        @HandleGet("/m/{id}")
        String second() {
            return "others";
        }
    }

    static class WebOtherParametersSwapped {
        @HandleGet("/m/{id}")
        String first(@PathParam("id") String id) {
            return "others";
        }

        @HandleGet("/m/{id}")
        @RequiresAnyRole("admin")
        String second() {
            return "admin";
        }
    }

    static class AdminThenSupport {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "admin";
        }

        @HandleCommand
        @RequiresAnyRole("support")
        String second(Greet command) {
            return "support";
        }
    }

    static class SupportThenAdmin {
        @HandleCommand
        @RequiresAnyRole("support")
        String first(Greet command) {
            return "support";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "admin";
        }
    }

    private static ThrowingPredicate<Throwable> failedLookup(boolean sync) {
        return sync ? e -> e instanceof IllegalStateException && "lookup failed".equals(e.getMessage())
                : e -> e instanceof TechnicalException;
    }

    /*
        Web routes
     */

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void methodsForTheSameWebRouteChooseToo(boolean sync) {
        var fixture = fixture(sync, new WebDashboards());
        as(ADMIN, fixture).whenGet("/dashboard").expectWebResponse(ok("admin dashboard"));
        as(CUSTOMER, fixture).whenGet("/dashboard").expectWebResponse(ok("customer dashboard"));
        as(ADMIN, fixture).whenGet("/dashboard/7").expectWebResponse(ok("admin 7"));
        as(CUSTOMER, fixture).whenGet("/dashboard/7").expectWebResponse(ok("customer 7"));
        as(ADMIN, fixture).whenPost("/dashboard", new Note("a")).expectWebResponse(ok("admin a"));
        as(CUSTOMER, fixture).whenPost("/dashboard", new Note("c")).expectWebResponse(ok("customer c"));
        as(ADMIN, fixture).whenGet("/greet").expectWebResponse(ok("hello admin"));
        as(CUSTOMER, fixture).whenGet("/greet").expectWebResponse(ok("hello"));
        as(null, fixture).whenGet("/greet").expectWebResponse(ok("hello"));
        // A request that Fluxzero answers with a method for GET gets the same method
        as(ADMIN, fixture).whenWebRequest(head("/dashboard")).expectWebResponse(status(200));
        as(CUSTOMER, fixture).whenWebRequest(head("/dashboard")).expectWebResponse(status(200));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aWebRouteIsRefusedWhenNoMethodIsAllowed(boolean sync) {
        var fixture = fixture(sync, new WebAdminOrSupport());
        as(ADMIN, fixture).whenGet("/desk").expectWebResponse(ok("admin"));
        as(SUPPORT, fixture).whenGet("/desk").expectWebResponse(ok("support"));
        as(CUSTOMER, fixture).whenGet("/desk").expectWebResponse(status(401));
        as(null, fixture).whenGet("/desk").expectWebResponse(status(401));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherWebRouteDoesNotTakeOver(boolean sync) throws Exception {
        var fixture = fixture(sync, new WebRoutes());
        as(CUSTOMER, fixture).whenGet("/admin").expectWebResponse(status(401));
        as(CUSTOMER, fixture).whenGet("/open").expectWebResponse(ok("open"));
        // A route with another spelling of the path parameter is another route: the inspection order decides
        var methods = ReflectionUtils.getAllMethods(WebRoutes.class);
        if (methods.indexOf(WebRoutes.class.getDeclaredMethod("itemForAdmin", String.class))
            < methods.indexOf(WebRoutes.class.getDeclaredMethod("itemForOthers", String.class))) {
            as(ADMIN, fixture).whenGet("/item/7").expectWebResponse(ok("admin 7"));
            as(CUSTOMER, fixture).whenGet("/item/7").expectWebResponse(status(401));
        } else {
            as(ADMIN, fixture).whenGet("/item/7").expectWebResponse(ok("customer 7"));
            as(CUSTOMER, fixture).whenGet("/item/7").expectWebResponse(ok("customer 7"));
        }
        // A route for any request method is another route than the route for GET
        as(ADMIN, fixture).whenGet("/any").expectWebResponse(ok("admin get"));
        as(CUSTOMER, fixture).whenGet("/any").expectWebResponse(status(401));
        as(CUSTOMER, fixture).whenPost("/any", "body").expectWebResponse(ok("any"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAutomaticHeadRequestOnlyGetsAMethodThatAnswersIt(boolean sync) {
        var fixture = fixture(sync, new HeadRoutes());
        as(ADMIN, fixture).whenGet("/head").expectWebResponse(ok("admin"));
        as(CUSTOMER, fixture).whenGet("/head").expectWebResponse(ok("customer"));
        as(ADMIN, fixture).whenWebRequest(head("/head")).expectWebResponse(status(200));
        // The method for others does not answer HEAD requests, so the refusal of the method for admins stays
        as(CUSTOMER, fixture).whenWebRequest(head("/head")).expectWebResponse(status(401));
    }

    private static WebRequest head(String url) {
        return WebRequest.builder().method(HttpRequestMethod.HEAD).url(url).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHandlerThatFluxzeroAddsToTheClassDoesNotTakeOver(boolean sync) {
        var fixture = fixture(sync, new StaticAndRestricted());
        as(ADMIN, fixture).whenGet("/").expectWebResponse(ok("admin"));
        as(SUPPORT, fixture).whenGet("/").expectWebResponse(ok("support"));
        as(CUSTOMER, fixture).whenGet("/").expectWebResponse(status(401));
    }

    record SelfHandled() {
        @HandleQuery
        @RequiresAnyRole("admin")
        String first() {
            return "admin";
        }

        @HandleQuery
        String second() {
            return "others";
        }
    }

    record SelfHandledSwapped() {
        @HandleQuery
        String first() {
            return "others";
        }

        @HandleQuery
        @RequiresAnyRole("admin")
        String second() {
            return "admin";
        }
    }

    @TrackSelf
    record SelfTracked() {
        @HandleQuery
        @RequiresAnyRole("admin")
        String first() {
            return "admin";
        }

        @HandleQuery
        String second() {
            return "others";
        }
    }

    @TrackSelf
    record SelfTrackedSwapped() {
        @HandleQuery
        String first() {
            return "others";
        }

        @HandleQuery
        @RequiresAnyRole("admin")
        String second() {
            return "admin";
        }
    }

    record GetDashboard() {
    }

    record Greet() {
    }

    record Note(String text) {
    }

    static class Dashboards {
        @HandleQuery
        @RequiresAnyRole("admin")
        String forAdmin(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        @ForbidsAnyRole("admin")
        String forOthers(GetDashboard query) {
            return "customer dashboard";
        }
    }

    static class SilentDashboards {
        @HandleQuery
        @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
        String forAdmin(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        @ForbidsAnyRole(value = "admin", throwIfUnauthorized = false)
        String forOthers(GetDashboard query) {
            return "customer dashboard";
        }
    }

    /*
        The JVM does not list methods in source order, and lists methods with the same names in the same order. The
        two classes of a pair therefore swap which of the names carries the restriction: in one of them the
        restricted method is inspected first, in the other the method for everyone.
     */
    static class RestrictedFirst {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "hello admin";
        }

        @HandleCommand
        String second(Greet command) {
            return "hello";
        }
    }

    static class UnrestrictedFirst {
        @HandleCommand
        String first(Greet command) {
            return "hello";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "hello admin";
        }
    }

    @RequiresUser
    static class ClassRequiresUser {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Greet command) {
            return "hello admin";
        }

        @HandleCommand
        String second(Greet command) {
            return "hello";
        }
    }

    @RequiresUser
    static class ClassRequiresUserSwapped {
        @HandleCommand
        String first(Greet command) {
            return "hello";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Greet command) {
            return "hello admin";
        }
    }

    static class OtherParameterType {
        @HandleCommand
        @RequiresAnyRole("admin")
        String first(Metadata metadata, Greet command) {
            return "specific";
        }

        @HandleCommand
        String second(Metadata metadata, Object command) {
            return "general";
        }
    }

    static class OtherParameterTypeSwapped {
        @HandleCommand
        String first(Metadata metadata, Object command) {
            return "general";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String second(Metadata metadata, Greet command) {
            return "specific";
        }
    }

    static class OtherParameters {
        @HandleCommand
        @RequiresAnyRole("admin")
        String forAdmin(Metadata metadata, Greet command) {
            return "hello admin";
        }

        @HandleCommand
        String forAnyone(Metadata metadata, Greet command) {
            return "hello";
        }

        @HandleQuery(allowedClasses = GetDashboard.class)
        @RequiresAnyRole("admin")
        String forAdmin() {
            return "admin dashboard";
        }

        @HandleQuery(allowedClasses = GetDashboard.class)
        String forAnyone() {
            return "customer dashboard";
        }
    }

    @LocalHandler
    static class LocalDashboards {
        @HandleQuery
        @RequiresAnyRole("admin")
        String first(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        String second(GetDashboard query) {
            return "customer dashboard";
        }

        @HandleQuery
        String greet(Greet query) {
            return "hello";
        }
    }

    @LocalHandler
    static class LocalDashboardsForOthersFirst {
        @HandleQuery
        String first(GetDashboard query) {
            return "customer dashboard";
        }

        @HandleQuery
        @RequiresAnyRole("admin")
        String second(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        String greet(Greet query) {
            return "hello";
        }
    }

    static class CustomAndSchedule {
        @HandleCustom("greetings")
        @RequiresAnyRole("admin")
        void forAdmin(Greet greet) {
            Fluxzero.publishEvent("admin greeting");
        }

        @HandleCustom("greetings")
        void forAnyone(Greet greet) {
            Fluxzero.publishEvent("greeting");
        }

        @HandleSchedule
        @RequiresAnyRole("admin")
        void scheduledForAdmin(Greet greet) {
            Fluxzero.publishEvent("admin scheduled greeting");
        }

        @HandleSchedule
        void scheduled(Greet greet) {
            Fluxzero.publishEvent("scheduled greeting");
        }
    }

    static class AdminOrSupport {
        @HandleQuery
        @RequiresAnyRole("admin")
        String forAdmin(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        @RequiresAnyRole("support")
        String forSupport(GetDashboard query) {
            return "support dashboard";
        }
    }

    static class SpecificAndGeneral {
        @HandleQuery
        String general(Object query) {
            return "general";
        }

        @HandleQuery
        @RequiresAnyRole("admin")
        String specific(GetDashboard query) {
            return "specific for admin";
        }
    }

    static class MoreParameters {
        @HandleCommand
        @RequiresAnyRole("admin")
        String forAdmin(Greet command, Metadata metadata) {
            return "hello admin";
        }

        @HandleCommand
        String forAnyone(Greet command) {
            return "hello";
        }
    }

    interface Audited {
    }

    interface Named {
    }

    record Both() implements Audited, Named {
    }

    static class UnrelatedTypes {
        @HandleCommand
        @RequiresAnyRole("admin")
        String restricted(Audited command) {
            return "restricted";
        }

        @HandleCommand
        String open(Named command) {
            return "open";
        }
    }

    record Secret(@ProtectData String value) {
    }

    static class ProtectedHandler {
        @HandleCommand
        @RequiresAnyRole("admin")
        String forAdmin(Secret command) {
            return "admin " + command.value();
        }

        @HandleCommand
        String forOthers(Secret command) {
            return "customer " + command.value();
        }
    }

    interface UserCommand {
    }

    record DeleteUser() implements UserCommand {
    }

    static class AllowedClassesHandler {
        @HandleCommand(allowedClasses = DeleteUser.class)
        @RequiresAnyRole("admin")
        String delete(UserCommand command) {
            return "delete";
        }

        @HandleCommand
        String any(UserCommand command) {
            return "any";
        }
    }

    static class UnrelatedMessages {
        @HandleQuery
        @RequiresAnyRole("admin")
        String forAdmin(GetDashboard query) {
            return "admin dashboard";
        }

        @HandleQuery
        String forAnyone(Greet query) {
            return "hello";
        }
    }

    static class WebDashboards {
        @HandleGet("/dashboard")
        @RequiresAnyRole("admin")
        String forAdmin() {
            return "admin dashboard";
        }

        @HandleGet("/dashboard")
        @ForbidsAnyRole("admin")
        String forOthers() {
            return "customer dashboard";
        }

        @HandleGet("/dashboard/{id}")
        @RequiresAnyRole("admin")
        String oneForAdmin(@PathParam("id") String id) {
            return "admin " + id;
        }

        @HandleWeb(value = "/dashboard/{id}", method = HttpRequestMethod.GET)
        String oneForOthers(@PathParam("id") String id) {
            return "customer " + id;
        }

        @HandlePost("/dashboard")
        @RequiresAnyRole("admin")
        String postForAdmin(Note note) {
            return "admin " + note.text();
        }

        @HandlePost("/dashboard")
        String postForOthers(Note note) {
            return "customer " + note.text();
        }

        @HandleGet("/greet")
        String getForAnyone() {
            return "hello";
        }

        @HandleGet("/greet")
        @RequiresAnyRole("admin")
        String getForAdmin() {
            return "hello admin";
        }
    }

    static class WebAdminOrSupport {
        @HandleGet("/desk")
        @RequiresAnyRole("admin")
        String forAdmin() {
            return "admin";
        }

        @HandleGet("/desk")
        @RequiresAnyRole("support")
        String forSupport() {
            return "support";
        }
    }

    static class WebRoutes {
        @HandleGet("/admin")
        @RequiresAnyRole("admin")
        String admin() {
            return "admin";
        }

        @HandleGet("/open")
        String open() {
            return "open";
        }

        @HandleGet("/item/{id}")
        @RequiresAnyRole("admin")
        String itemForAdmin(@PathParam("id") String id) {
            return "admin " + id;
        }

        @HandleGet("/item/{key}")
        String itemForOthers(@PathParam("key") String key) {
            return "customer " + key;
        }

        @HandleGet("/any")
        @RequiresAnyRole("admin")
        String getForAdmin() {
            return "admin get";
        }

        @HandleWeb(value = "/any", method = HttpRequestMethod.ANY)
        String any() {
            return "any";
        }
    }

    static class HeadRoutes {
        @HandleGet("/head")
        @RequiresAnyRole("admin")
        String forAdmin() {
            return "admin";
        }

        @HandleGet(value = "/head", autoHead = false)
        String forOthers() {
            return "customer";
        }
    }

    @ServeStatic(value = "/", resourcePath = "classpath:/web/static")
    static class StaticAndRestricted {
        @HandleGet("/")
        @RequiresAnyRole("admin")
        String forAdmin() {
            return "admin";
        }

        @HandleGet("/")
        @RequiresAnyRole("support")
        String forSupport() {
            return "support";
        }
    }
}
