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
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicReference;

/**
 * A payload that handles itself is authorized as a payload through its class and package. A requirement on its
 * handler method is checked as for any other handler method.
 */
class SelfHandlerAuthorizationTest {
    private static final User ADMIN = new MockUser("admin"), CUSTOMER = new MockUser("customer");

    private final AtomicReference<User> user = new AtomicReference<>();

    private TestFixture as(User user, boolean sync) {
        this.user.set(user);
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(this.user::get));
        return sync ? TestFixture.create(builder) : TestFixture.createAsync(builder);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRequirementOnTheHandlerMethodIsChecked(boolean sync) {
        as(ADMIN, sync).whenQuery(new ForAdmins()).expectResult("admin");
        as(CUSTOMER, sync).whenQuery(new ForAdmins()).expectExceptionalResult(UnauthorizedException.class);
        as(null, sync).whenQuery(new ForAdmins()).expectExceptionalResult(UnauthenticatedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRequirementOnTheHandlerMethodOfATrackedPayloadIsChecked(boolean sync) {
        as(ADMIN, sync).whenCommand(new TrackedForAdmins()).expectResult("admin");
        as(CUSTOMER, sync).whenCommand(new TrackedForAdmins()).expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRequirementOnTheMethodGoesBeforeOneOnThePayload(boolean sync) {
        // The payload admits support and admins; its handler method admits admins only
        as(ADMIN, sync).whenQuery(new MethodStricterThanPayload()).expectResult("admin");
        as(new MockUser("support"), sync).whenQuery(new MethodStricterThanPayload())
                .expectExceptionalResult(UnauthorizedException.class);
        as(CUSTOMER, sync).whenQuery(new MethodStricterThanPayload())
                .expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodWithoutRequirementFollowsThePayload(boolean sync) {
        as(CUSTOMER, sync).whenQuery(new Open()).expectResult("open");
        as(null, sync).whenQuery(new Open()).expectResult("open");
        as(ADMIN, sync).whenQuery(new PayloadForAdmins()).expectResult("admin");
        as(CUSTOMER, sync).whenQuery(new PayloadForAdmins()).expectExceptionalResult(UnauthorizedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMethodThatRequiresNoUserDoesNotOpenAPayloadThatRequiresOne(boolean sync) {
        as(CUSTOMER, sync).whenQuery(new NoUserOnMethod()).expectResult("handled");
        as(null, sync).whenQuery(new NoUserOnMethod()).expectExceptionalResult(UnauthenticatedException.class);
    }

    @Test
    void aSilentRequirementOnTheHandlerMethodSkipsTheMethod() {
        // Synchronous only: a skipped request gets no answer, which an asynchronous fixture can only wait out
        as(ADMIN, true).whenQuery(new SilentForAdmins()).expectResult("admin");
        as(CUSTOMER, true).whenQuery(new SilentForAdmins()).expectExceptionalResult();
    }

    record ForAdmins() {
        @HandleQuery
        @RequiresAnyRole("admin")
        String handle() {
            return "admin";
        }
    }

    @TrackSelf
    record TrackedForAdmins() {
        @HandleCommand
        @RequiresAnyRole("admin")
        String handle() {
            return "admin";
        }
    }

    @RequiresAnyRole({"admin", "support"})
    record MethodStricterThanPayload() {
        @HandleQuery
        @RequiresAnyRole("admin")
        String handle() {
            return "admin";
        }
    }

    record Open() {
        @HandleQuery
        String handle() {
            return "open";
        }
    }

    @RequiresAnyRole("admin")
    record PayloadForAdmins() {
        @HandleQuery
        String handle() {
            return "admin";
        }
    }

    @RequiresUser
    record NoUserOnMethod() {
        @HandleQuery
        @NoUserRequired
        String handle() {
            return "handled";
        }
    }

    record SilentForAdmins() {
        @HandleQuery
        @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
        String handle() {
            return "admin";
        }
    }
}
