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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.givenwhenthen.packagepolicy.secured.silent.SilentRequest;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.fluxzero.sdk.publishing.DefaultRequestHandler.SHUTDOWN_TIMEOUT_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class LocalAuthorizationTest {
    private User user;
    private final List<String> invocations = new ArrayList<>();

    @Test
    void roleFilteredHandlersFollowTheUserOfEachRequest() {
        try (Fluxzero fluxzero = createFluxzero(new AdminHandler(), new MemberHandler())) {
            user = new MockUser("admin");
            assertResponse(fluxzero, new Request(), "admin");
            user = new MockUser("member");
            assertResponse(fluxzero, new Request(), "member");
            user = null;
            assertSkipped(fluxzero, new Request());
            user = new MockUser("admin");
            assertResponse(fluxzero, new Request(), "admin");
            assertEquals(List.of("admin", "admin", "member", "member", "admin", "admin"), invocations);
        }
    }

    @Test
    void silentRoleFilterDoesNotDiscardAuthorizedRequestsWithoutDataProtection() {
        try (Fluxzero fluxzero = createFluxzero(DefaultFluxzero.builder().disableDataProtection(), new AdminHandler())) {
            user = new MockUser("admin");
            assertResponse(fluxzero, new Request(), "admin");
            user = new MockUser("member");
            assertSkipped(fluxzero, new Request());
            user = new MockUser("admin");
            assertResponse(fluxzero, new Request(), "admin");
        }
    }

    @Test
    void anonymousHandlerDoesNotRemainEligibleWhenAUserLogsIn() {
        try (Fluxzero fluxzero = createFluxzero(new AnonymousHandler())) {
            assertResponse(fluxzero, new Request(), "anonymous");
            user = new MockUser();
            assertSkipped(fluxzero, new Request());
            user = null;
            assertResponse(fluxzero, new Request(), "anonymous");
        }
    }

    @Test
    void throwingAnonymousHandlerDoesNotRemainEligibleWhenAUserLogsIn() {
        try (Fluxzero fluxzero = createFluxzero(new ThrowingAnonymousHandler())) {
            assertResponse(fluxzero, new Request(), "anonymous");
            user = new MockUser();
            assertThrows(UnauthorizedException.class, () -> fluxzero.commandGateway().sendAndWait(new Request()));
            assertThrows(UnauthorizedException.class, () -> fluxzero.queryGateway().sendAndWait(new Request()));
            assertEquals(List.of("anonymous", "anonymous"), invocations);
            user = null;
            assertResponse(fluxzero, new Request(), "anonymous");
        }
    }

    @Test
    void silentPayloadPolicyRejectsRequestsBeforeInvokingTheHandler() {
        try (Fluxzero fluxzero = createFluxzero(new PublicHandler())) {
            assertSkipped(fluxzero, new SilentRequest());
            user = new MockUser("admin");
            assertResponse(fluxzero, new SilentRequest(), "handled");
            user = new MockUser("member");
            assertSkipped(fluxzero, new SilentRequest());
            user = new MockUser("admin");
            assertResponse(fluxzero, new SilentRequest(), "handled");
        }
    }

    @Test
    void emptyRolePolicyStillRejectsAnonymousRequests() {
        try (Fluxzero fluxzero = createFluxzero(new PublicHandler())) {
            user = new MockUser();
            assertResponse(fluxzero, new EmptyRoleRequest(), "handled");
            user = null;
            assertThrows(UnauthenticatedException.class,
                         () -> fluxzero.commandGateway().sendAndWait(new EmptyRoleRequest()));
            assertThrows(UnauthenticatedException.class,
                         () -> fluxzero.queryGateway().sendAndWait(new EmptyRoleRequest()));
            assertEquals(List.of("handled", "handled"), invocations);
        }
    }

    @Test
    void selfHandlingPayloadChecksTheCurrentUserBeforeUsingItsPreparedHandler() {
        try (Fluxzero fluxzero = createFluxzero()) {
            user = new MockUser("admin");
            assertEquals("self", fluxzero.commandGateway().sendAndWait(new SelfHandlingRequest()));
            assertEquals("self", fluxzero.queryGateway().sendAndWait(new SelfHandlingRequest()));
            user = null;
            assertSkipped(fluxzero, new SelfHandlingRequest());
            user = new MockUser("admin");
            assertResponse(fluxzero, new SelfHandlingRequest(), "self");
        }
    }

    @Test
    void roleFilteredHandlerSupportsRawRequestsAndRequestsWithMetadata() {
        try (Fluxzero fluxzero = createFluxzero(new AdminHandler())) {
            user = new MockUser("admin");
            assertEquals("admin", fluxzero.commandGateway().sendAndWait(new Request()));
            assertEquals("admin", fluxzero.queryGateway().sendAndWait(new Request()));
            assertResponse(fluxzero, new Message(new Request()).addMetadata("origin", "test"), "admin");
            user = new MockUser("member");
            assertSkipped(fluxzero, new Request());
            user = new MockUser("admin");
            assertResponse(fluxzero, new Request(), "admin");
        }
    }

    @Test
    void publicPayloadRemainsAccessibleWithoutAUser() {
        try (Fluxzero fluxzero = createFluxzero(new PublicHandler())) {
            assertResponse(fluxzero, new PublicRequest(), "handled");
        }
    }

    @Test
    void lateRawPayloadDenialDoesNotLeakIntoTheNextPooledExecution() {
        var builder = DefaultFluxzero.builder().addPropertySource(
                key -> AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY.equals(key) ? "true" : null);
        try (Fluxzero fluxzero = createFluxzero(builder, new PublicHandler())) {
            java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
            user = new User() {
                @Override public String id() { return "actor"; }
                @Override public boolean hasRole(String role) { return checks.incrementAndGet() == 1; }
            };
            assertThrows(io.fluxzero.sdk.publishing.TimeoutException.class,
                         () -> fluxzero.execute(f -> f.commandGateway().sendAndWait(new RawSilentRequest())));
            assertTrue(invocations.isEmpty());
            user = new MockUser("admin");
            assertEquals("handled", fluxzero.commandGateway().sendAndWait(new RawSilentRequest()));
            assertNull(User.getCurrent());
        }
    }

    @Test
    void nestedSilentDenialDoesNotMarkItsAuthorizedParentAsSkipped() {
        try (Fluxzero fluxzero = createFluxzero(new NestedHandler())) {
            user = new MockUser("admin");
            fluxzero.apply(f -> {
                assertEquals("outer", f.commandGateway().sendAndWait(new NestedRequest(false)));
                assertEquals("outer", f.commandGateway().sendAndWait(new NestedRequest(false)));
                return null;
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dispatchUserCannotOverrideTheMessageSender(boolean chained) {
        var sender = new MockUser("reader");
        var provider = new FixedUserProvider(new MockUser("admin")) {
            @Override public User fromMessage(HasMessage message) { return sender; }
            @Override public boolean requiresMessageBasedLocalResolution() { return true; }
        };
        try (var fluxzero = localQueries(chained ? NoOpUserProvider.INSTANCE.andThen(provider) : provider)) {
            var gateway = fluxzero.queryGateway();
            assertSame(sender, gateway.sendAndWait(new Request()));
            assertSame(sender, gateway.sendAndWait(new Request()));
            assertSame(sender, gateway.send(new Request()).join());
            assertEquals(List.of("read", "read", "read"), invocations);
            assertNull(User.getCurrent());
        }
    }

    @Test
    void preparedChoicesFollowTheDispatchedUserEvenWhenIdsMatch() {
        var admin = new MockUser("admin");
        var reader = new MockUser("reader");
        assertEquals(admin.id(), reader.id());
        try (var fluxzero = localQueries(new FixedUserProvider(() -> user))) {
            var gateway = fluxzero.queryGateway();
            var query = new Request();
            user = admin;
            assertSame(admin, gateway.sendAndWait(query));
            user = reader;
            assertSame(reader, gateway.sendAndWait(query));
            user = admin;
            assertSame(admin, gateway.sendAndWait(query));
            assertEquals(List.of("admin", "read", "admin"), invocations);
            assertNull(User.getCurrent());
        }
    }

    @Test
    void senderLookupFailureCannotGrantTheActiveUsersRoles() {
        var failure = new IllegalStateException("user store unavailable");
        var provider = new FixedUserProvider(new MockUser("admin")) {
            @Override public boolean requiresMessageBasedLocalResolution() { return true; }
            @Override public User fromMessage(HasMessage message) { throw failure; }
        };
        try (var fluxzero = localQueries(provider)) {
            var gateway = fluxzero.queryGateway();
            assertSame(failure, assertThrows(IllegalStateException.class, () -> gateway.sendAndWait(new Request())));
            assertSame(failure, assertThrows(IllegalStateException.class,
                                             () -> gateway.sendAndWait(new Message(new Request()))));
            assertTrue(invocations.isEmpty());
            assertNull(User.getCurrent());
        }
    }

    @Test
    void senderIdCanDifferFromTheResolvedUsersId() {
        @LocalHandler
        class Handler {
            @HandleQuery @RequiresAnyRole("admin")
            String edit(Request request, @SenderId String senderId) { return "edit"; }

            @HandleQuery
            String read(Request request, @SenderId String senderId) { return senderId; }
        }
        var provider = new FixedUserProvider(new MockUser("reader")) {
            @Override public String getUserId(HasMessage message) { return "stored"; }
        };
        try (var fluxzero = DefaultFluxzero.builder().registerUserProvider(provider).build(LocalClient.newInstance(null))) {
            var gateway = fluxzero.queryGateway();
            gateway.registerHandler(new Handler());
            assertEquals("stored", gateway.sendAndWait(new Message(new Request())));
            assertEquals("stored", gateway.sendAndWait(new Request()));
        }
    }

    @Test
    void preparedChoicesRecheckRevokedRolesAndNeverRetryAFailedLookup() {
        var failure = new IllegalStateException("lookup");
        var completions = new ArrayList<Throwable>();
        class Principal implements User {
            String role = "admin";
            int checks;
            @Override public String id() { return "one"; }
            @Override public boolean hasRole(String role) {
                checks++;
                if (this.role == null) {
                    DeserializingMessage.whenBatchCompletes(completions::add);
                    throw failure;
                }
                return role.equals(this.role);
            }
        }
        var principal = new Principal();
        var provider = new FixedUserProvider(principal) {
            int lookups;
            @Override public User fromMessage(HasMessage message) {
                lookups++;
                return principal;
            }
        };
        try (var fluxzero = localQueries(provider)) {
            var gateway = fluxzero.queryGateway();
            var query = new Request();
            assertSame(principal, gateway.sendAndWait(query));
            principal.role = "staff";
            assertSame(principal, gateway.sendAndWait(query));
            principal.role = "reader";
            assertSame(principal, gateway.sendAndWait(query));
            principal.role = null;
            assertSame(failure, assertThrows(IllegalStateException.class, () -> gateway.sendAndWait(query)));
            assertEquals(List.of(failure), completions);
            principal.role = "admin";
            assertSame(principal, gateway.sendAndWait(query));
            assertEquals(0, provider.lookups);
            assertEquals(7, principal.checks); // 1 admin, 2 staff, 2 reader, 1 failure, 1 admin
            assertEquals(List.of("admin", "staff", "read", "admin"), invocations);
            assertNull(User.getCurrent());
        }
    }

    @Test
    void preparedChoicesCannotUseALeadingContextToPromoteABroaderMethod() {
        @LocalHandler
        class Handler {
            @HandleQuery @RequiresAnyRole("admin")
            String edit(Metadata metadata, Request request, Object payload) { return "edit"; }

            @HandleQuery
            String read(Metadata metadata, Object payload) { return "read"; }
        }
        var builder = DefaultFluxzero.builder().replacePropertySource(previous -> new SimplePropertySource(
                Map.of("fluxzero.auth.broadMethodSelection", "true")).andThen(previous));
        user = new MockUser("reader");
        try (var fluxzero = createFluxzero(builder, new Handler())) {
            var gateway = fluxzero.queryGateway();
            assertThrows(UnauthorizedException.class, () -> gateway.sendAndWait(new Message(new Request())));
            assertThrows(UnauthorizedException.class, () -> gateway.sendAndWait(new Request()));
        }
    }

    private Fluxzero localQueries(UserProvider provider) {
        var fluxzero = DefaultFluxzero.builder().registerUserProvider(provider).build(LocalClient.newInstance(null));
        fluxzero.queryGateway().registerHandler(new Choices());
        return fluxzero;
    }

    @LocalHandler
    class Choices {
        @HandleQuery @RequiresAnyRole("admin")
        User admin(Request request) {
            invocations.add("admin");
            return User.getCurrent();
        }

        @HandleQuery @RequiresAnyRole("staff")
        User staff(Request request) {
            invocations.add("staff");
            return User.getCurrent();
        }

        @HandleQuery
        User read(Request request) {
            invocations.add("read");
            return User.getCurrent();
        }

        @HandleQuery
        String unrelated(PublicRequest request) {
            return "other";
        }
    }

    private Fluxzero createFluxzero(Object... handlers) {
        return createFluxzero(DefaultFluxzero.builder(), handlers);
    }

    private Fluxzero createFluxzero(FluxzeroBuilder builder, Object... handlers) {
        Fluxzero fluxzero = builder.registerUserProvider(new FixedUserProvider(() -> user))
                .replacePropertySource(source -> new SimplePropertySource(Map.of(SHUTDOWN_TIMEOUT_PROPERTY, "0"))
                        .andThen(source))
                .build(LocalClient.newInstance(null));
        for (Object handler : handlers) {
            fluxzero.commandGateway().registerHandler(handler);
            fluxzero.queryGateway().registerHandler(handler);
        }
        return fluxzero;
    }

    private void assertResponse(Fluxzero fluxzero, Object request, String expected) {
        var command = fluxzero.commandGateway().send(request);
        assertTrue(command.isDone(), "The authorized local command must produce a result");
        assertEquals(expected, command.join());
        var query = fluxzero.queryGateway().send(request);
        assertTrue(query.isDone(), "The authorized local query must produce a result");
        assertEquals(expected, query.join());
        assertNull(User.getCurrent(), "Handling must restore the caller's user context");
    }

    private void assertSkipped(Fluxzero fluxzero, Object request) {
        int previousInvocations = invocations.size();
        var command = fluxzero.commandGateway().send(request);
        var query = fluxzero.queryGateway().send(request);
        try {
            assertFalse(command.isDone(), "A rejected command must not produce a response");
            assertFalse(query.isDone(), "A rejected query must not produce a response");
            assertEquals(previousInvocations, invocations.size());
            assertNull(User.getCurrent());
        } finally {
            command.cancel(false);
            query.cancel(false);
        }
    }

    private String recordInvocation(String value) {
        invocations.add(value);
        return value;
    }

    @io.fluxzero.sdk.publishing.Timeout(value = 10, timeUnit = java.util.concurrent.TimeUnit.MILLISECONDS)
    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record RawSilentRequest() {}

    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record NestedRequest(boolean nested) {}

    @LocalHandler
    class NestedHandler {
        @HandleCommand
        @HandleQuery
        String handle(NestedRequest request) {
            if (request.nested()) {
                throw new AssertionError("Denied nested request reached the handler");
            }
            user = new MockUser("member");
            var nested = Fluxzero.get().commandGateway().send(new NestedRequest(true));
            try {
                assertFalse(nested.isDone());
                assertTrue(User.getCurrent().hasRole("admin"));
            } finally {
                nested.cancel(false);
                user = new MockUser("admin");
            }
            return "outer";
        }
    }

    record Request() {}

    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record SelfHandlingRequest() {
        @HandleCommand
        @HandleQuery
        String handle() {
            return "self";
        }
    }

    @RequiresAnyRole
    record EmptyRoleRequest() {}

    @NoUserRequired
    record PublicRequest() {}

    @LocalHandler
    class AdminHandler {
        @HandleCommand
        @HandleQuery
        @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
        String handle(Request request) {
            return recordInvocation("admin");
        }
    }

    @LocalHandler
    class MemberHandler {
        @HandleCommand
        @HandleQuery
        @ForbidsAnyRole(value = "admin", throwIfUnauthorized = false)
        String handle(Request request) {
            return recordInvocation("member");
        }
    }

    @LocalHandler
    class AnonymousHandler {
        @HandleCommand
        @HandleQuery
        @ForbidsUser(throwIfUnauthorized = false)
        String handle(Request request) {
            return recordInvocation("anonymous");
        }
    }

    @LocalHandler
    class ThrowingAnonymousHandler {
        @HandleCommand
        @HandleQuery
        @ForbidsUser
        String handle(Request request) {
            return recordInvocation("anonymous");
        }
    }

    @LocalHandler
    class PublicHandler {
        @HandleCommand
        @HandleQuery
        String handle(Object request) {
            return recordInvocation("handled");
        }
    }
}
