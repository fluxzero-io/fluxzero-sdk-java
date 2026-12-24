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

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.authentication.signedin.PackageProtected;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An application's own annotation that carries {@link RequiresUser} requires a user wherever it is declared. */
public class UserRequirementMetaAnnotationTest {
    private static final List<Object> requests = List.of(
            new OnPayload(), new OnMethod(), new OnClass(), new PackageProtected.Payload(), new OnHandlerPackage());
    private static final List<String> paths = List.of("/method", "/class", "/package");

    private volatile User user;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingUserIsRefused(boolean async) {
        var checks = new ArrayList<Executable>();
        for (Object request : requests) {
            checks.add(() -> fixture(async).whenCommand(request)
                    .expectExceptionalResult(UnauthenticatedException.class));
            checks.add(() -> fixture(async).whenQuery(request)
                    .expectExceptionalResult(UnauthenticatedException.class));
        }
        for (String path : paths) {
            checks.add(() -> fixture(async).whenGet(path).expectWebResponse(r -> r.getStatus() == 401));
        }
        checks.add(() -> fixture(async).whenPost("/payload", new OnPayload())
                .expectWebResponse(r -> r.getStatus() == 401));
        assertAll(checks);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userWithoutRolesIsAllowed(boolean async) {
        user = new MockUser();
        for (Object request : requests) {
            fixture(async).whenCommand(request).expectResult("handled");
            fixture(async).whenQuery(request).expectResult("handled");
        }
        for (String path : paths) {
            fixture(async).whenGet(path).expectWebResponse(r -> r.getStatus() == 200);
        }
        fixture(async).whenPost("/payload", new OnPayload()).expectWebResponse(r -> r.getStatus() == 200);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void silentRefusalSkipsTheRequest(boolean async) {
        fixture(async).whenExecuting(fc -> {
            var responses = List.of(fc.commandGateway().send(new SilentAttribute()),
                                    fc.commandGateway().send(new SilentRequirement()));
            // This command is handled after the skipped ones, so their absent responses are final.
            fc.commandGateway().sendAndWait(new Choice());
            responses.forEach(response -> {
                assertFalse(response.isDone(), "A skipped request must not get a response");
                response.cancel(false);
            });
        }).expectNoErrors();
        user = new MockUser();
        fixture(async).whenCommand(new SilentAttribute()).expectResult("handled");
        fixture(async).whenCommand(new SilentRequirement()).expectResult("handled");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void annotatedMethodIsPreferredForUsers(boolean async) {
        fixture(async).whenCommand(new Choice()).expectResult("open");
        user = new MockUser();
        fixture(async).whenCommand(new Choice()).expectResult("signedIn");
    }

    @Test
    void refusalIsSilentWhenTheAnnotationOrItsRequirementSaysSo() {
        assertThrows(UnauthenticatedException.class, () -> ValidationUtils.assertAuthorized(OnPayload.class, null));
        for (Class<?> type : List.of(SilentAttribute.class, SilentRequirement.class)) {
            assertFalse(ValidationUtils.assertAuthorized(type, null));
            assertTrue(ValidationUtils.canIgnoreSilently(type));
            assertTrue(ValidationUtils.assertAuthorized(type, new MockUser()));
        }
    }

    @Test
    void mostSpecificPolicyApplies() throws Exception {
        var signedIn = Precedence.class.getDeclaredMethod("signedIn");
        assertThrows(UnauthenticatedException.class,
                     () -> ValidationUtils.assertAuthorized(Precedence.class, signedIn, null));
        assertTrue(ValidationUtils.assertAuthorized(Precedence.class, signedIn, new MockUser()));
        assertTrue(ValidationUtils.declaresAuthorization(signedIn));

        var inherited = Precedence.class.getDeclaredMethod("inherited");
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(Precedence.class, inherited, new MockUser()));

        var open = OnClassHandler.class.getDeclaredMethod("open");
        assertTrue(ValidationUtils.assertAuthorized(OnClassHandler.class, open, null));
    }

    @Test
    void roleRequirementsKeepApplying() {
        for (Class<?> type : List.of(RoleAndUser.class, NextToRole.class)) {
            assertThrows(UnauthenticatedException.class, () -> ValidationUtils.assertAuthorized(type, null));
            assertThrows(UnauthorizedException.class, () -> ValidationUtils.assertAuthorized(type, new MockUser()));
            assertTrue(ValidationUtils.assertAuthorized(type, new MockUser("admin")));
        }
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(ForbiddenRoleAndUser.class, new MockUser("guest")));
        assertTrue(ValidationUtils.assertAuthorized(ForbiddenRoleAndUser.class, new MockUser()));
        assertTrue(ValidationUtils.assertAuthorized(NextToPublic.class, null));
    }

    private TestFixture fixture(boolean async) {
        var fixture = TestFixture.create(
                DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(() -> user)),
                new Handler(), new ChoiceHandler(), new OnClassHandler(), new PackageProtected.Handler());
        return async ? fixture.async() : fixture;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresUser
    public @interface SignedIn {
        boolean throwIfUnauthorized() default true;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresUser(throwIfUnauthorized = false)
    @interface SignedInOrSkipped {}

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresUser
    @RequiresAnyRole("admin")
    @interface SignedInAdmin {}

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresUser
    @ForbidsAnyRole("guest")
    @interface SignedInExceptGuest {}

    @SignedIn
    record OnPayload() {}

    record OnMethod() {}

    record OnClass() {}

    record Choice() {}

    record OnHandlerPackage() implements PackageProtected.Request {}

    @SignedIn(throwIfUnauthorized = false)
    record SilentAttribute() {}

    @SignedInOrSkipped
    record SilentRequirement() {}

    @SignedInAdmin
    record RoleAndUser() {}

    @SignedInExceptGuest
    record ForbiddenRoleAndUser() {}

    @SignedIn
    @RequiresAnyRole("admin")
    record NextToRole() {}

    @SignedIn
    @NoUserRequired
    record NextToPublic() {}

    @RequiresAnyRole("admin")
    static class Precedence {
        @SignedIn
        void signedIn() {}

        void inherited() {}
    }

    static class Handler {
        @HandleCommand
        @HandleQuery
        String handle(OnPayload request) {
            return "handled";
        }

        @HandleCommand
        String handle(SilentAttribute request) {
            return "handled";
        }

        @HandleCommand
        String handle(SilentRequirement request) {
            return "handled";
        }

        @HandleCommand
        @HandleQuery
        String handle(PackageProtected.Payload request) {
            return "handled";
        }

        @HandleCommand
        @HandleQuery
        @SignedIn
        String handle(OnMethod request) {
            return "handled";
        }

        @HandleGet("/method")
        @SignedIn
        String get() {
            return "handled";
        }

        @HandlePost("/payload")
        String post(OnPayload request) {
            return "handled";
        }
    }

    static class ChoiceHandler {
        @HandleCommand
        String open(Choice request) {
            return "open";
        }

        @HandleCommand
        @SignedIn
        String signedIn(Choice request) {
            return "signedIn";
        }
    }

    @SignedIn
    static class OnClassHandler {
        @HandleCommand
        @HandleQuery
        String handle(OnClass request) {
            return "handled";
        }

        @HandleGet("/class")
        String get() {
            return "handled";
        }

        @NoUserRequired
        void open() {}
    }
}
