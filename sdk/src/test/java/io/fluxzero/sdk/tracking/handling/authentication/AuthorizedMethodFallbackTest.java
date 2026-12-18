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

import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.HandleWeb;
import io.fluxzero.sdk.web.HttpRequestMethod;
import io.fluxzero.sdk.web.PathParam;
import io.fluxzero.sdk.web.ServeStatic;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A handler class may declare several methods for the same message that differ in who may call them. A user who may
 * not call the best matching method gets the next method that matches and that the user may call.
 */
class AuthorizedMethodFallbackTest {
    private static final User ADMIN = new MockUser("admin"), CUSTOMER = new MockUser("customer");

    private final AtomicReference<User> user = new AtomicReference<>();

    private TestFixture fixture(boolean sync, Object... handlers) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(user::get));
        TestFixture fixture = sync ? TestFixture.create(builder, handlers) : TestFixture.createAsync(builder, handlers);
        return fixture;
    }

    private TestFixture as(User user, TestFixture fixture) {
        this.user.set(user);
        return fixture;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherMethodHandlesTheMessageWhenTheFirstIsNotAllowed(boolean sync) {
        var fixture = fixture(sync, new Dashboards());
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("admin dashboard");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("customer dashboard");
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
    void anUnrestrictedMethodIsTheFallback(boolean sync) {
        var fixture = fixture(sync, new RestrictedFirst());
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRestrictedMethodGoesBeforeAnEqualUnrestrictedMethod(boolean sync) {
        var fixture = fixture(sync, new UnrestrictedFirst());
        as(ADMIN, fixture).whenCommand(new Greet()).expectResult("hello admin");
        as(CUSTOMER, fixture).whenCommand(new Greet()).expectResult("hello");
        as(ADMIN, fixture).whenGet("/greet").expectWebResponse(ok("hello admin"));
        as(CUSTOMER, fixture).whenGet("/greet").expectWebResponse(ok("hello"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theBestMatchingMethodStillDecidesWhenNoMethodIsAllowed(boolean sync) {
        as(CUSTOMER, fixture(sync, new AdminOrSupport())).whenQuery(new GetDashboard())
                .expectExceptionalResult(UnauthorizedException.class);
        as(null, fixture(sync, new AdminOrSupport())).whenQuery(new GetDashboard())
                .expectExceptionalResult(UnauthenticatedException.class);
        as(new MockUser("support"), fixture(sync, new AdminOrSupport())).whenQuery(new GetDashboard())
                .expectResult("support dashboard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMoreSpecificMethodIsStillPreferredAmongTheAllowedOnes(boolean sync) {
        var fixture = fixture(sync, new SpecificAndGeneral());
        as(ADMIN, fixture).whenQuery(new GetDashboard()).expectResult("specific for admin");
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectResult("general");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSharedWebRouteFallsBackToAnAllowedMethod(boolean sync) {
        var fixture = fixture(sync, new WebDashboards());
        as(ADMIN, fixture).whenGet("/dashboard").expectWebResponse(ok("admin dashboard"));
        as(CUSTOMER, fixture).whenGet("/dashboard").expectWebResponse(ok("customer dashboard"));
        as(ADMIN, fixture).whenGet("/dashboard/7").expectWebResponse(ok("admin 7"));
        as(CUSTOMER, fixture).whenGet("/dashboard/7").expectWebResponse(ok("customer 7"));
        as(ADMIN, fixture).whenPost("/dashboard", new Note("a")).expectWebResponse(ok("admin a"));
        as(CUSTOMER, fixture).whenPost("/dashboard", new Note("c")).expectWebResponse(ok("customer c"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherWebRouteIsNoFallback(boolean sync) throws Exception {
        var fixture = fixture(sync, new WebRoutes());
        as(CUSTOMER, fixture).whenGet("/admin").expectWebResponse(r -> r.getStatus() >= 400);
        as(CUSTOMER, fixture).whenGet("/open").expectWebResponse(ok("open"));
        assertTrue(AuthorizedMethodFilter.alternatives(
                WebRoutes.class, WebRoutes.class.getDeclaredMethod("admin"), HandleGet.class, false).isEmpty());
        assertEquals(Set.of(WebDashboards.class.getDeclaredMethod("oneForOthers", String.class)),
                     AuthorizedMethodFilter.alternatives(
                             WebDashboards.class, WebDashboards.class.getDeclaredMethod("oneForAdmin", String.class),
                             HandleGet.class, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHandlerThatFluxzeroAddsToTheClassIsNoFallback(boolean sync) {
        var fixture = fixture(sync, new StaticAndRestricted());
        as(ADMIN, fixture).whenGet("/").expectWebResponse(ok("admin"));
        as(new MockUser("support"), fixture).whenGet("/").expectWebResponse(ok("support"));
        as(CUSTOMER, fixture).whenGet("/").expectWebResponse(r -> r.getStatus() >= 400);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailingRoleLookupForAnotherMethodKeepsTheRefusal(boolean sync) {
        AtomicReference<String> firstRole = new AtomicReference<>();
        User failing = new User() {
            @Override
            public String id() {
                return "failing";
            }

            @Override
            public boolean hasRole(String role) {
                // The lookup fails for the method that is tried second, whichever that is
                if (firstRole.compareAndSet(null, role) || role.equals(firstRole.get())) {
                    return false;
                }
                throw new IllegalStateException("lookup failed");
            }
        };
        as(failing, fixture(sync, new AdminOrSupport())).whenQuery(new GetDashboard())
                .expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void customMessagesAndSchedulesFallBackToo(boolean sync) {
        var fixture = fixture(sync, new CustomAndSchedule());
        as(ADMIN, fixture).whenCustom("greetings", new Greet()).expectEvents("admin greeting");
        as(CUSTOMER, fixture).whenCustom("greetings", new Greet()).expectEvents("greeting");
        as(CUSTOMER, fixture).whenScheduleExpires(new Greet()).expectEvents("scheduled greeting");
    }

    private static ThrowingPredicate<WebResponse> ok(String body) {
        return r -> r.getStatus() == 200 && body.equals(r.getPayloadAs(String.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodForAnotherMessageIsNoFallback(boolean sync) {
        var fixture = fixture(sync, new UnrelatedMessages());
        as(CUSTOMER, fixture).whenQuery(new GetDashboard()).expectExceptionalResult(UnauthorizedException.class);
        as(CUSTOMER, fixture).whenQuery(new Greet()).expectResult("hello");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailingRoleLookupIsNotARefusal(boolean sync) {
        User failing = new User() {
            @Override
            public String id() {
                return "failing";
            }

            @Override
            public boolean hasRole(String role) {
                throw new IllegalStateException("lookup failed");
            }
        };
        // The failure is reported (as a technical failure when the command is tracked), not answered by forAnyone
        as(failing, fixture(sync, new RestrictedFirst())).whenCommand(new Greet())
                .expectExceptionalResult(Exception.class);
    }

    @Test
    void onlyRestrictedMethodsThatShareTheirMessageAreSelectedAgain() throws Exception {
        assertTrue(hasAlternative(Dashboards.class, "forAdmin", GetDashboard.class));
        assertTrue(hasAlternative(SpecificAndGeneral.class, "specific", GetDashboard.class));
        assertFalse(hasAlternative(SpecificAndGeneral.class, "general", Object.class));
        assertFalse(hasAlternative(RestrictedFirst.class, "forAnyone", Greet.class));
        assertFalse(hasAlternative(UnrelatedMessages.class, "forAdmin", GetDashboard.class));
        assertTrue(hasAlternative(InterfaceMessages.class, "open", OpenType.class));
        assertFalse(hasAlternative(InterfaceMessages.class, "sealed", GetDashboard.class));
        // Methods that the same users may call are no alternative for each other
        assertFalse(hasAlternative(SameUsers.class, "first", GetDashboard.class));
        assertSame(MessageFilter.allowAll(), AuthorizedMethodFilter.getInstance().prepare(
                UnrelatedMessages.class.getDeclaredMethod("forAdmin", GetDashboard.class), HandleQuery.class,
                UnrelatedMessages.class));
    }

    private static boolean hasAlternative(Class<?> type, String method, Class<?> parameter) throws Exception {
        var annotation = type == RestrictedFirst.class ? HandleCommand.class : HandleQuery.class;
        return !AuthorizedMethodFilter.alternatives(type, type.getDeclaredMethod(method, parameter), annotation, true)
                .isEmpty();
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

    static class RestrictedFirst {
        @HandleCommand
        @RequiresAnyRole("admin")
        String forAdmin(Greet command) {
            return "hello admin";
        }

        @HandleCommand
        String forAnyone(Greet command) {
            return "hello";
        }
    }

    static class UnrestrictedFirst {
        @HandleCommand
        String forAnyone(Greet command) {
            return "hello";
        }

        @HandleCommand
        @RequiresAnyRole("admin")
        String forAdmin(Greet command) {
            return "hello admin";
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

    @RequiresUser
    static class SameUsers {
        @HandleQuery
        String first(GetDashboard query) {
            return "first";
        }

        @HandleQuery
        String second(Object query) {
            return "second";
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
        @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
        String specific(GetDashboard query) {
            return "specific for admin";
        }
    }

    interface Marker {
    }

    static class OpenType {
    }

    static class InterfaceMessages {
        @HandleQuery
        @RequiresAnyRole("admin")
        String open(OpenType query) {
            return "open";
        }

        @HandleQuery
        @RequiresAnyRole("admin")
        String sealed(GetDashboard query) {
            return "sealed";
        }

        @HandleQuery
        String marked(Marker query) {
            return "marked";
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
}
