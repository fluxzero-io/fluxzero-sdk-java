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
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @LocalHandler
    static class Queries {
        @HandleQuery @RequiresAnyRole("admin") String edit(Request request) { return "admin"; }
        @HandleQuery @ForbidsUser String anonymous(Request request) { return "anonymous"; }
        @HandleQuery String read(Request request) { return "open"; }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localSelectionDistinguishesAnonymousFromUnresolved(boolean broad) {
        TestFixture.create(DefaultFluxzero.builder().registerUserProvider(users), new Queries())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .withProperty("fluxzero.auth.broadMethodSelection", broad)
                .whenApplying(fc -> {
                    var gateway = fc.queryGateway();
                    var request = new Message(new Request());
                    assertThrows(UnauthenticatedException.class,
                                 () -> gateway.sendAndWait(request.addMetadata("sender", "deleted")));
                    assertEquals(1, lookups.get());
                    assertEquals("anonymous", gateway.sendAndWait(request.addUser(null)));
                    assertEquals("open", gateway.sendAndWait(request.addMetadata("sender", "reader")));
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
