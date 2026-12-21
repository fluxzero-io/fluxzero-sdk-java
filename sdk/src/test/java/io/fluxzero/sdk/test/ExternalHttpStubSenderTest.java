/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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
 *
 */

package io.fluxzero.sdk.test;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.HandleSocketOpen;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ExternalHttpStubSenderTest {
    private static final String PAYMENT = "https://payment.example.invalid/pay";
    private static final String HTTP = "http://example.invalid/pay";
    private static final String OTHER = "custom://example.invalid/pay";
    private static final Actor EMPLOYEE = new Actor("employee");
    private static final Actor SYSTEM = new Actor("system");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalServiceUsesHttpCredentialsIndependentlyOfTheCommand(boolean async) {
        fixture(async, SYSTEM)
                .whenCommandByUser(EMPLOYEE, new Pay(PAYMENT, "unknown")).expectResult("anonymous").expectNoErrors()
                .andThen().whenCommandByUser(EMPLOYEE, new Pay(PAYMENT, "valid")).expectResult("service").expectNoErrors()
                .andThen().whenCommandByUser(EMPLOYEE, new Pay(HTTP, "unknown")).expectResult("anonymous")
                .andThen().whenCommandByUser(EMPLOYEE, new Pay("/pay", "unknown")).expectResult("system")
                .andThen().whenCommandByUser(EMPLOYEE, new Pay(OTHER, "unknown")).expectResult("system");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noSystemUserDoesNotLetTheStubInheritTheEmployee(boolean async) {
        var result = fixture(async, null)
                .whenCommandByUser(EMPLOYEE, new Pay(HTTP + "/protected", "unknown"));
        if (async) {
            result.expectResult("status 401");
        } else {
            result.expectExceptionalResult(UnauthenticatedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitSendersStillRequireResolutionAndAuthorization(boolean async) {
        fixture(async, SYSTEM)
                .whenPostByUser(EMPLOYEE, HTTP + "/protected", "body").expectResult("employee")
                .andThen().whenPostByUser(null, HTTP, "body").expectResult("anonymous")
                .andThen().whenPostByUser(EMPLOYEE, PAYMENT, "body").expectWebResponse(r -> r.getStatus() == 401);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void savedGatewayUsesItsOwnProviderEvenWhenAnotherFixtureIsCurrent(boolean async) {
        var original = fixture(async, SYSTEM);
        var gateway = original.getFluxzero().webRequestGateway();
        var request = WebRequest.post(HTTP).payload("body").build();
        TestFixture.create();
        assertEquals("anonymous", gateway.sendAndWait(request).getPayloadAs(String.class));
        original.withProductionUserProvider();
        assertEquals("anonymous", gateway.sendAndWait(request).getPayloadAs(String.class));
    }

    @Test
    void originalFixtureStillUsesItsProviderAfterCreatingACopy() {
        var original = fixture(false, SYSTEM);
        original.withProductionUserProvider();
        original.whenPost(PAYMENT, "body").expectResult("anonymous").expectNoErrors();
    }

    @Test
    void websocketMethodsOnHttpUrlsKeepTheirSender() {
        fixture(false, SYSTEM).whenWebRequest(WebRequest.builder().method(WS_OPEN).url(HTTP + "/socket").build())
                .expectResult("system").expectNoErrors();
    }

    @Test
    void cannotFallBackToAnActiveUserWhenTheProviderIgnoresAnonymousSenders() {
        var provider = new AbstractUserProvider(Actor.class) {
            @Override public User getUserById(Object id) { return null; }
            @Override public User getSystemUser() { return null; }
            @Override public User getActiveUser() { return EMPLOYEE; }
            @Override public Metadata addToMetadata(Metadata metadata, User user, boolean ifAbsent) { return metadata; }
        };
        TestFixture.create(DefaultFluxzero.builder().registerUserProvider(provider), new Stub())
                .whenPost(HTTP + "/protected", "body")
                .expectExceptionalResult((IllegalStateException e) -> e.getMessage().contains("anonymous external HTTP"));
    }

    private TestFixture fixture(boolean async, Actor system) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new AbstractUserProvider("sender", Actor.class) {
            @Override public User getUserById(Object id) { return EMPLOYEE.id().equals(id) ? EMPLOYEE : null; }
            @Override public User getSystemUser() { return system; }

            @Override
            public User fromMessage(HasMessage message) {
                var metadata = message.getMetadata();
                if (PAYMENT.equals(metadata.get(WebRequest.urlKey))) {
                    return WebRequest.getHeader(metadata, "Authorization").filter("Bearer valid"::equals)
                            .map(token -> new Actor("service")).orElse(null);
                }
                return super.fromMessage(message);
            }
        }).addDispatchInterceptor((m, type, topic) -> m.addMetadata("intercepted", "yes"), MessageType.WEBREQUEST);
        return async ? TestFixture.createAsync(builder, new Invoices(), new Stub())
                : TestFixture.create(builder, new Invoices(), new Stub());
    }

    record Actor(String id) implements User {
        @Override public boolean hasRole(String role) { return id.equals(role); }
    }

    record Pay(String url, String token) {}

    @Consumer(name = "invoices")
    static class Invoices {
        @HandleCommand
        @RequiresAnyRole("employee")
        String pay(Pay payment) {
            var request = WebRequest.post(payment.url()).header("Authorization", "Bearer " + payment.token())
                    .payload("body").build();
            WebResponse response = Fluxzero.get().webRequestGateway().sendAndWait(request);
            return response.getStatus() == 200 ? response.getPayloadAs(String.class) : "status " + response.getStatus();
        }
    }

    @Consumer(name = "payment-stub")
    static class Stub {
        @HandlePost({PAYMENT, HTTP, OTHER, "/pay"})
        String receive(WebRequest request) {
            assertEquals("yes", request.getMetadata().get("intercepted"));
            User current = User.getCurrent();
            return current == null ? "anonymous" : current.id();
        }

        @HandleSocketOpen(HTTP + "/socket")
        String socket(User user) {
            return user.id();
        }

        @HandlePost(HTTP + "/protected")
        @RequiresAnyRole("employee")
        String protectedStub(User user) {
            return user.id();
        }
    }
}
