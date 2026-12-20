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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Stateful;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SenderAuthorizationTest {
    private final AtomicInteger lookups = new AtomicInteger();
    private final IllegalStateException failure = new IllegalStateException("Directory unavailable");
    private final User admin = new MockUser("admin");
    private final AbstractUserProvider users = new AbstractUserProvider("sender", MockUser.class) {
        @Override public User getActiveUser() { return admin; }
        @Override public User getSystemUser() { return null; }

        @Override
        public User getUserById(Object id) {
            lookups.incrementAndGet();
            return switch (id.toString()) {
                case "deleted" -> null;
                case "reader" -> new MockUser("reader");
                default -> throw failure;
            };
        }
    };

    record Request() {}

    static class Commands {
        @HandleCommand @RequiresAnyRole("admin") String edit(Request request) { return "admin"; }
        @HandleCommand @NoUserRequired String read(Request request) { return "open"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletedSenderCannotUseTheActiveUserOrAnOpenAlternative(boolean sync) {
        var builder = DefaultFluxzero.builder().registerUserProvider(users);
        var fixture = sync ? TestFixture.create(builder, new Commands())
                : TestFixture.createAsync(builder, new Commands());
        fixture.withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .whenCommand(new Message(new Request(), Metadata.of("sender", "deleted").withNull("other")))
                .expectExceptionalResult(UnauthenticatedException.class);
        assertEquals(1, lookups.get());
    }

    static class Identity {
        @HandleCommand @RequiresAnyRole("admin") String edit(Request request, User user) { return "admin"; }
        @HandleCommand String read(Request request, User user) { return identity(user); }
    }

    static class SingleIdentity {
        @HandleCommand String read(Request request, User user) { return identity(user); }
    }

    @Stateful
    static class DirectIdentity extends SingleIdentity {}

    private static String identity(User user) {
        assertSame(User.getCurrent(), user);
        return user == null ? "anonymous" : user.hasRole("reader") ? "reader" : "other";
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void messageCopyCannotChangeTheInjectedSender(boolean sync) {
        for (Object handler : List.of(new Identity(), new SingleIdentity(), new DirectIdentity())) {
            lookups.set(0);
            checkSender(sync, handler);
        }
    }

    private void checkSender(boolean sync, Object handler) {
        var builder = DefaultFluxzero.builder().registerUserProvider(users)
                .addHandlerInterceptor((next, invoker) -> m -> CompletableFuture.supplyAsync(() -> admin.apply(() -> {
                    var result = next.apply(m.withMetadata(m.getMetadata().with("sender", "unavailable")));
                    assertSame(admin, User.getCurrent());
                    return result;
                }), Thread::startVirtualThread).join(), MessageType.COMMAND);
        var fixture = sync ? TestFixture.create(builder, handler) : TestFixture.createAsync(builder, handler);
        fixture.withProperty(USE_USER_ID_METADATA_PROPERTY, true);
        fixture.whenCommand(new Message(new Request(), Metadata.of("sender", "reader"))).expectResult("reader");
        assertEquals(1, lookups.get());
        fixture.whenCommand(new Message(new Request(), Metadata.empty().withNull("sender"))).expectResult("anonymous");
        assertEquals(1, lookups.get());
    }

    record ModeProbe() {}

    @LocalHandler
    static class Queries {
        @HandleQuery @RequiresAnyRole("admin") String change(ModeProbe probe, User user) { return "admin"; }
        @HandleQuery String inspect(ModeProbe probe) { return "open"; }

        @HandleQuery @RequiresAnyRole("admin") String edit(Request request) { return "admin"; }
        @HandleQuery @ForbidsUser String anonymous(Request request) { return "anonymous"; }
        @HandleQuery String read(Request request) { return "open"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localSelectionDistinguishesAnonymousFromUnresolved(boolean broad) {
        var builder = DefaultFluxzero.builder().registerUserProvider(users)
                .replacePropertySource(previous -> key -> "fluxzero.auth.broadMethodSelection".equals(key)
                        ? Boolean.toString(broad) : previous.get(key));
        TestFixture.create(builder, new Queries())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .whenApplying(fc -> {
                    var gateway = fc.queryGateway();
                    var request = new Message(new Request());
                    assertThrows(UnauthenticatedException.class,
                                 () -> gateway.sendAndWait(request.addMetadata("sender", "deleted")));
                    assertEquals(1, lookups.get());
                    assertEquals("anonymous", gateway.sendAndWait(request.addUser(null)));
                    assertEquals("open", gateway.sendAndWait(request.addMetadata("sender", "reader")));
                    var probe = new Message(new ModeProbe(), Metadata.of("sender", "reader"));
                    if (broad) {
                        assertEquals("open", gateway.sendAndWait(probe));
                    } else {
                        assertThrows(UnauthorizedException.class, () -> gateway.sendAndWait(probe));
                    }
                    return null;
                }).expectNoResult();
    }

    @Test
    void explicitAnonymousSenderSurvivesAProviderChainAndAnActiveUser() {
        var chain = NoOpUserProvider.INSTANCE.andThen(users);
        TestFixture.create(DefaultFluxzero.builder().registerUserProvider(chain), new Queries())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, false)
                .whenApplying(fc -> admin.apply(() -> fc.queryGateway().sendAndWait(
                        new Message(new Request()).addUser(null))))
                .expectResult("anonymous");
    }

    @Test
    void unknownSenderDoesNotCountAsAnonymousWithoutAnActiveUser() {
        var chain = NoOpUserProvider.INSTANCE.andThen(users);
        TestFixture.create(DefaultFluxzero.builder().registerUserProvider(chain), new Queries())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .whenQuery(new Message(new Request(), Metadata.of("sender", "deleted")))
                .expectExceptionalResult(UnauthenticatedException.class);
        assertEquals(1, lookups.get());
    }

    @LocalHandler
    static class Single {
        @HandleQuery String handle(Request request) { return "open"; }
    }

    @Test
    void singleMethodReportsSenderFailureOnce() {
        TestFixture.create(DefaultFluxzero.builder().registerUserProvider(users), new Single())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .whenApplying(fc -> {
                    var gateway = fc.queryGateway();
                    var request = new Message(new Request());
                    assertThrows(UnauthenticatedException.class,
                                 () -> gateway.sendAndWait(request.addMetadata("sender", "deleted")));
                    assertEquals(1, lookups.get());
                    assertSame(failure, assertThrows(IllegalStateException.class,
                            () -> gateway.sendAndWait(request.addMetadata("sender", "unavailable"))));
                    assertEquals(2, lookups.get());
                    return null;
                }).expectNoResult();
    }
}
