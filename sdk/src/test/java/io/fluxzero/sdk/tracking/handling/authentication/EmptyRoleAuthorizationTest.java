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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** A role annotation that names no roles is an alias of {@link RequiresUser}. */
class EmptyRoleAuthorizationTest {
    private volatile User user;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingUserIsRefused(boolean async) {
        for (Object request : new Object[]{new EmptyRoles(), new EmptyCustomRoles(), new CustomWithoutValue(),
                new SelfHandling(), new HandledWithEmptyRoles(), new HandledByRestrictedClass()}) {
            fixture(async).whenCommand(request)
                    .expectNoEvents().expectExceptionalResult(UnauthenticatedException.class);
            fixture(async).whenQuery(request)
                    .expectNoEvents().expectExceptionalResult(UnauthenticatedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userWithoutRolesIsAllowed(boolean async) {
        user = new MockUser();
        for (Object request : new Object[]{new EmptyRoles(), new EmptyCustomRoles(), new CustomWithoutValue(),
                new SelfHandling(), new HandledWithEmptyRoles(), new HandledByRestrictedClass(),
                new SilentEmptyRoles(), new SilentEmptyCustomRoles(), new SilentMetaAnnotation()}) {
            fixture(async).whenCommand(request).expectEvents("handled").expectResult("handled");
            fixture(async).whenQuery(request).expectEvents("handled").expectResult("handled");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingUserIsSkippedWhenRefusalsAreSilent(boolean async) {
        for (Object request : new Object[]{
                new SilentEmptyRoles(), new SilentEmptyCustomRoles(), new SilentMetaAnnotation()}) {
            fixture(async).whenExecuting(fc -> {
                var responses = Stream.<CompletableFuture<?>>of(
                        fc.commandGateway().send(request), fc.queryGateway().send(request)).toList();
                // The marker is handled after the requests, so their absent responses are final.
                fc.commandGateway().sendAndWait(new Marker());
                fc.queryGateway().sendAndWait(new Marker());
                responses.forEach(response -> {
                    assertFalse(response.isDone(), "A skipped request must not get a response");
                    response.cancel(false);
                });
            }).expectNoEvents().expectNoErrors();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void webRequestWithoutUserIsUnauthenticated(boolean async) {
        for (String path : new String[]{"/sdk", "/custom"}) {
            fixture(async).whenGet(path).expectNoEvents().expectWebResponse(r -> r.getStatus() == 401);
        }
        fixture(async).whenPost("/payload", new EmptyRoles())
                .expectNoEvents().expectWebResponse(r -> r.getStatus() == 401);
        user = new MockUser();
        for (String path : new String[]{"/sdk", "/custom"}) {
            fixture(async).whenGet(path).expectWebResponse(r -> r.getStatus() == 200 && "handled".equals(r.getPayload()));
        }
        fixture(async).whenPost("/payload", new EmptyRoles())
                .expectWebResponse(r -> r.getStatus() == 200 && "handled".equals(r.getPayload()));
    }

    private TestFixture fixture(boolean async) {
        var fixture = TestFixture.create(
                DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(() -> user)),
                new PublicHandler(), new RestrictedHandler(), new RestrictedClass(), new Endpoint());
        return async ? fixture.async() : fixture;
    }

    private static String handled() {
        Fluxzero.publishEvent("handled");
        return "handled";
    }

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresAnyRole
    @interface CustomRoles {
        Role[] value() default {};

        boolean throwIfUnauthorized() default true;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresAnyRole
    @interface SignedIn {}

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresAnyRole(throwIfUnauthorized = false)
    @interface SignedInOrSkipped {}

    enum Role {admin}

    interface Request {}

    record Marker() {}

    @RequiresAnyRole
    record EmptyRoles() implements Request {}

    @CustomRoles
    record EmptyCustomRoles() implements Request {}

    @SignedIn
    record CustomWithoutValue() implements Request {}

    @RequiresAnyRole(throwIfUnauthorized = false)
    record SilentEmptyRoles() implements Request {}

    @CustomRoles(throwIfUnauthorized = false)
    record SilentEmptyCustomRoles() implements Request {}

    @SignedInOrSkipped
    record SilentMetaAnnotation() implements Request {}

    @RequiresAnyRole
    record SelfHandling() {
        @HandleCommand
        @HandleQuery
        String handle() {
            return handled();
        }
    }

    record HandledWithEmptyRoles() {}

    record HandledByRestrictedClass() {}

    static class PublicHandler {
        @HandleCommand
        @HandleQuery
        String handle(Request request) {
            return handled();
        }

        @HandleCommand
        @HandleQuery
        String handle(Marker marker) {
            return "marker";
        }
    }

    static class RestrictedHandler {
        @HandleCommand
        @HandleQuery
        @RequiresAnyRole
        String handle(HandledWithEmptyRoles request) {
            return handled();
        }
    }

    @RequiresAnyRole
    static class RestrictedClass {
        @HandleCommand
        @HandleQuery
        String handle(HandledByRestrictedClass request) {
            return handled();
        }
    }

    static class Endpoint {
        @HandleGet("/sdk")
        @RequiresAnyRole
        String sdk() {
            return handled();
        }

        @HandleGet("/custom")
        @CustomRoles
        String custom() {
            return handled();
        }

        @HandlePost("/payload")
        String payload(EmptyRoles payload) {
            return handled();
        }
    }
}
