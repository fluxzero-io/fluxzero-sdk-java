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
import io.fluxzero.sdk.tracking.handling.authentication.signedin.PackageProtected;
import io.fluxzero.sdk.tracking.handling.authentication.signedin.open.PackageOpen;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.web.HandleGet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An application's own annotation that carries {@link NoUserRequired} or {@link ForbidsUser} works like it. */
public class PublicAccessMetaAnnotationTest {
    private volatile User user;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicAccessReplacesBroaderRules(boolean async) {
        for (User sender : new User[]{null, new MockUser()}) {
            user = sender;
            fixture(async).whenCommand(new Open()).expectResult("open");
            fixture(async).whenCommand(new PackageOpen.Payload()).expectResult("open");
            fixture(async).whenGet("/open").expectWebResponse(r -> r.getStatus() == 200);
        }
        user = null;
        fixture(async).whenCommand(new Closed()).expectExceptionalResult(UnauthenticatedException.class);
        fixture(async).whenGet("/closed").expectWebResponse(r -> r.getStatus() == 401);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void presentUserIsRefused(boolean async) {
        fixture(async).whenCommand(new GuestPayload()).expectResult("guest");
        fixture(async).whenCommand(new GuestMethod()).expectResult("guest");
        fixture(async).whenGet("/guest").expectWebResponse(r -> r.getStatus() == 200);
        user = new MockUser();
        fixture(async).whenCommand(new GuestPayload()).expectExceptionalResult(UnauthorizedException.class);
        fixture(async).whenCommand(new GuestMethod()).expectExceptionalResult(UnauthorizedException.class);
        fixture(async).whenGet("/guest").expectWebResponse(r -> r.getStatus() == 401);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void methodIsChosenBySender(boolean async) {
        fixture(async).whenCommand(new Choice()).expectResult("anonymous");
        fixture(async).whenCommand(new GuestChoice()).expectResult("guest");
        user = new MockUser();
        fixture(async).whenCommand(new Choice()).expectResult("signedIn");
        fixture(async).whenCommand(new GuestChoice()).expectResult("other");
    }

    @Test
    void publicAccessAppliesOnEveryLevel() throws Exception {
        assertThrows(UnauthenticatedException.class,
                     () -> ValidationUtils.assertAuthorized(PackageProtected.Payload.class, null));
        for (Class<?> type : List.of(OpenPayload.class, PackageOpen.Payload.class)) {
            assertTrue(ValidationUtils.assertAuthorized(type, null));
            assertFalse(ValidationUtils.requiresAuthorization(type));
        }
        var open = ProtectedHandler.class.getDeclaredMethod("handle", Open.class);
        assertTrue(ValidationUtils.assertAuthorized(ProtectedHandler.class, open, null));
        assertFalse(ValidationUtils.declaresAuthorization(open));
        var inherited = OpenHandler.class.getDeclaredMethod("inherited");
        assertTrue(ValidationUtils.assertAuthorized(OpenHandler.class, inherited, null));
        var restricted = OpenHandler.class.getDeclaredMethod("restricted");
        assertThrows(UnauthenticatedException.class,
                     () -> ValidationUtils.assertAuthorized(OpenHandler.class, restricted, null));
    }

    @Test
    void refusalIsSilentWhenTheAnnotationOrItsRequirementSaysSo() {
        for (Class<?> type : List.of(SilentAttribute.class, SilentRequirement.class)) {
            assertTrue(ValidationUtils.canIgnoreSilently(type));
            assertTrue(ValidationUtils.assertAuthorized(type, null));
            assertFalse(ValidationUtils.assertAuthorized(type, new MockUser()));
        }
        assertFalse(ValidationUtils.canIgnoreSilently(GuestPayload.class));
    }

    @Test
    void stricterRuleOnTheSameAnnotationWins() {
        assertThrows(UnauthenticatedException.class, () -> ValidationUtils.assertAuthorized(OpenAdmin.class, null));
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(OpenAdmin.class, new MockUser()));
        assertThrows(UnauthenticatedException.class, () -> ValidationUtils.assertAuthorized(OpenUser.class, null));
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(OpenGuest.class, new MockUser()));
    }

    private TestFixture fixture(boolean async) {
        var fixture = TestFixture.create(
                DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(() -> user)),
                new ProtectedHandler(), new GuestHandler(), new ChoiceHandler(), new GuestChoiceHandler());
        return async ? fixture.async() : fixture;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @NoUserRequired
    public @interface PublicAccess {}

    @Retention(RetentionPolicy.RUNTIME)
    @ForbidsUser
    @interface GuestsOnly {
        boolean throwIfUnauthorized() default true;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @ForbidsUser(throwIfUnauthorized = false)
    @interface GuestsOrSkipped {}

    @Retention(RetentionPolicy.RUNTIME)
    @NoUserRequired
    @RequiresAnyRole("admin")
    @interface PublicAdmin {}

    @Retention(RetentionPolicy.RUNTIME)
    @NoUserRequired
    @RequiresUser
    @interface PublicSignedIn {}

    @Retention(RetentionPolicy.RUNTIME)
    @NoUserRequired
    @ForbidsUser
    @interface PublicGuest {}

    record Open() {}

    record Closed() {}

    record Choice() {}

    record GuestChoice() {}

    record GuestMethod() {}

    @PublicAccess
    record OpenPayload() {}

    @GuestsOnly
    record GuestPayload() {}

    @GuestsOnly(throwIfUnauthorized = false)
    record SilentAttribute() {}

    @GuestsOrSkipped
    record SilentRequirement() {}

    @PublicAdmin
    record OpenAdmin() {}

    @PublicSignedIn
    record OpenUser() {}

    @PublicGuest
    record OpenGuest() {}

    @RequiresUser
    static class ProtectedHandler {
        @HandleCommand
        @PublicAccess
        String handle(Open request) {
            return "open";
        }

        @HandleCommand
        @PublicAccess
        String handle(PackageOpen.Payload request) {
            return "open";
        }

        @HandleCommand
        String handle(Closed request) {
            return "closed";
        }

        @HandleGet("/open")
        @PublicAccess
        String open() {
            return "open";
        }

        @HandleGet("/closed")
        String closed() {
            return "closed";
        }
    }

    @PublicAccess
    static class OpenHandler {
        void inherited() {}

        @RequiresUser
        void restricted() {}
    }

    static class GuestHandler {
        @HandleCommand
        String handle(GuestPayload request) {
            return "guest";
        }

        @HandleCommand
        @GuestsOnly
        String handle(GuestMethod request) {
            return "guest";
        }

        @HandleGet("/guest")
        @GuestsOnly
        String get() {
            return "guest";
        }
    }

    /** Only the inherited requirement and the exception to it tell these methods apart. */
    @RequiresUser
    static class ChoiceHandler {
        @HandleCommand
        String aSignedIn(Choice request) {
            return "signedIn";
        }

        @HandleCommand
        @PublicAccess
        String bAnonymous(Choice request) {
            return "anonymous";
        }
    }

    static class GuestChoiceHandler {
        @HandleCommand
        String aOther(GuestChoice request) {
            return "other";
        }

        @HandleCommand
        @GuestsOnly
        String bGuest(GuestChoice request) {
            return "guest";
        }
    }
}
