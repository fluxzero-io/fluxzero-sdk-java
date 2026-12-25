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

package io.fluxzero.sdk.web;

import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Stateful;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsUser;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A payload rule with {@code throwIfUnauthorized = false} is checked against the sender of the web request. */
class SilentWebPayloadAuthorizationTest {
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private volatile User user;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allowedSenderIsHandled(boolean async) {
        user = new MockUser("admin");
        fixture(async).whenPost("/admin", new AdminOnly("x")).expectWebResponse(r -> r.getStatus() == 200);
        user = new MockUser();
        fixture(async).whenPost("/user", new UserOnly("x")).expectWebResponse(r -> r.getStatus() == 200);
        user = null;
        fixture(async).whenPost("/guest", new GuestOnly("x")).expectWebResponse(r -> r.getStatus() == 200);
        assertEquals(List.of("admin", "user", "guest"), handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusedSenderIsSkipped(boolean async) {
        assertSkipped(async, "/admin", new AdminOnly("x"));
        assertSkipped(async, "/user", new UserOnly("x"));
        user = new MockUser();
        assertSkipped(async, "/admin", new AdminOnly("x"));
        assertSkipped(async, "/guest", new GuestOnly("x"));
    }

    @Test
    void streamedBodyIsNeverHandledForARefusedSender() {
        for (User sender : new User[]{null, new MockUser()}) {
            user = sender;
            fixture(false).whenWebRequest(streamed("/admin")).expectWebResponse(r -> r.getStatus() == 401);
        }
        fixture(false).whenWebRequest(streamed("/guest")).expectWebResponse(r -> r.getStatus() == 401);
        assertEquals(List.of(), handled);
        user = new MockUser("admin");
        fixture(false).whenWebRequest(streamed("/admin")).expectWebResponse(r -> r.getStatus() == 200);
        assertEquals(List.of("admin"), handled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void senderLookupsDoNotGrowWithStatefulInstances(boolean async) {
        assertEquals(lookupsForRooms(async, "1"), lookupsForRooms(async, "1", "2", "3", "4", "5"));
    }

    private int lookupsForRooms(boolean async, String... rooms) {
        var lookups = new AtomicInteger();
        var users = new FixedUserProvider(() -> user) {
            @Override
            public User fromMessage(HasMessage message) {
                if (message instanceof DeserializingMessage m && m.getMessageType() == MessageType.WEBREQUEST) {
                    lookups.incrementAndGet();
                }
                return super.fromMessage(message);
            }
        };
        var fixture = TestFixture.create(DefaultFluxzero.builder().registerUserProvider(users), Room.class);
        (async ? fixture.async() : fixture).givenCommands(stream(rooms).map(CreateRoom::new).toArray())
                .whenPost("/room", new GuestOnly("x")).expectEvents(stream(rooms).map(Entered::new).toArray());
        return lookups.get();
    }

    private static WebRequest streamed(String path) {
        return WebRequest.post(path).contentType("application/json")
                .payload(new ByteArrayInputStream("{\"value\":\"x\"}".getBytes(UTF_8))).build();
    }

    private void assertSkipped(boolean async, String path, Object payload) {
        fixture(async).whenExecuting(fc -> {
            var response = fc.webRequestGateway().send(WebRequest.post(path).payload(payload).build());
            // This request is handled after the skipped one, so its absent response is final.
            fc.webRequestGateway().sendAndWait(WebRequest.post("/open").payload(new Open("x")).build());
            assertFalse(response.isDone(), "A skipped request must not get a response");
            response.cancel(false);
        }).expectNoErrors();
        assertEquals(List.of("open"), handled);
        handled.clear();
    }

    private TestFixture fixture(boolean async) {
        var fixture = TestFixture.create(
                DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(() -> user)), new Endpoint());
        return async ? fixture.async() : fixture;
    }

    @RequiresAnyRole(value = "admin", throwIfUnauthorized = false)
    record AdminOnly(String value) {}

    @RequiresUser(throwIfUnauthorized = false)
    record UserOnly(String value) {}

    @ForbidsUser(throwIfUnauthorized = false)
    record GuestOnly(String value) {}

    record Open(String value) {}

    record CreateRoom(String id) {}

    record Entered(String id) {}

    @Stateful
    record Room(@EntityId String id) {
        @HandleCommand
        static Room create(CreateRoom command) {
            return new Room(command.id());
        }

        @HandlePost("/room")
        @Association(always = true)
        String enter(GuestOnly request) {
            Fluxzero.publishEvent(new Entered(id));
            return id;
        }
    }

    class Endpoint {
        @HandlePost("/admin")
        String admin(AdminOnly request) {
            return handle("admin");
        }

        @HandlePost("/user")
        String user(UserOnly request) {
            return handle("user");
        }

        @HandlePost("/guest")
        String guest(GuestOnly request) {
            return handle("guest");
        }

        @HandlePost("/open")
        String open(Open request) {
            return handle("open");
        }

        private String handle(String name) {
            handled.add(name);
            return name;
        }
    }
}
