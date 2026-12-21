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
package io.fluxzero.sdk.test;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** A {@code null} user in a {@code ...ByUser} method sends the message without a sender. */
class TestFixtureNullUserTest {
    private static final User SYSTEM = new MockUser("system");
    private static final User ALICE = new MockUser("alice");

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void whenByNullUserHasNoSender(boolean sync) {
        fixture(sync).whenCommandByUser(null, new Who()).expectResult("none")
                .andThen().whenQueryByUser(null, new Who()).expectResult("none")
                .andThen().whenCustomByUser(null, "who", new Who()).expectResult("none")
                .andThen().whenPostByUser(null, "/who", "x").expectResult("none")
                .andThen().whenWebRequestByUser(null, WebRequest.post("/who").payload("x").build())
                .expectResult("none");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullUserIdIsTreatedLikeANullUser(boolean sync) {
        fixture(sync).whenCommandByUser((String) null, new Who()).expectResult("none");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void givenByNullUserHasNoSender(boolean sync) {
        fixture(sync).givenCommandsByUser(null, new Remember()).whenQuery(new Remembered()).expectResult("none")
                .andThen().givenCustomByUser(null, "who", new Remember())
                .whenQuery(new Remembered()).expectResult("none")
                .andThen().givenPostByUser(null, "/remember", "x")
                .whenQuery(new Remembered()).expectResult("none");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aUserOrNoByUserVariantKeepsItsSender(boolean sync) {
        fixture(sync).whenCommand(new Who()).expectResult("system")
                .andThen().whenQuery(new Who()).expectResult("system")
                .andThen().whenPost("/who", "x").expectResult("system")
                .andThen().whenCommandByUser(ALICE, new Who()).expectResult("alice")
                .andThen().whenCommandByUser("alice", new Who()).expectResult("alice");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void payloadThatRequiresAUserIsRefusedWithoutSender(boolean sync) {
        fixture(sync).whenCommandByUser(null, new Guarded())
                .expectExceptionalResult(UnauthenticatedException.class)
                .andThen().whenCommand(new Guarded()).expectResult("system")
                .andThen().whenCommandByUser(ALICE, new Guarded()).expectResult("alice");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void modelPayloadThatRequiresAUserIsRefusedWithoutSender(boolean sync) {
        fixture(sync).whenCommandByUser(null, new CreateNote("n1"))
                .expectExceptionalResult(UnauthenticatedException.class)
                .andThen().whenCommandByUser(ALICE, new CreateNote("n2")).expectSuccessfulResult();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageSentFromAWebRequestWithoutSenderHasNoSenderEither(boolean sync) {
        fixture(sync).whenPostByUser(null, "/forward", "who").expectResult("none")
                .andThen().whenPostByUser(null, "/forward", "query").expectResult("none")
                .andThen().whenPostByUser(null, "/forward", "guarded").expectWebResponse(r -> r.getStatus() == 401)
                .andThen().whenPostByUser(null, "/forward", "note").expectWebResponse(r -> r.getStatus() == 401)
                .andThen().whenPostByUser(null, "/forward", "asAlice").expectResult("alice");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageSentFromAWebRequestKeepsTheSenderOfTheRequest(boolean sync) {
        fixture(sync).whenPost("/forward", "who").expectResult("system")
                .andThen().whenPost("/forward", "guarded").expectResult("system")
                .andThen().whenPostByUser(ALICE, "/forward", "who").expectResult("alice")
                .andThen().whenPostByUser(ALICE, "/forward", "guarded").expectResult("alice")
                .andThen().whenPost("/forward", "note").expectSuccessfulResult();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageSentFromAnotherMessageWithoutSenderIsSentBySystem(boolean sync) {
        fixture(sync).whenCommandByUser(null, new Forward()).expectResult("system");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nestedFixtureCannotInheritTheCallingHandlersUser(boolean sync) {
        var inner = fixture(true);
        var gateway = inner.getFluxzero().commandGateway();
        var outer = fixture(sync).registerHandlers(new Object() {
            @HandlePost("/nest")
            String nest(String command) {
                assertThrows(IllegalStateException.class, () -> inner.whenCommand(new Who()));
                assertThrows(IllegalStateException.class, () -> gateway.sendAndWait(new Who()));
                return name(User.getCurrent());
            }
        });
        outer.whenPostByUser(ALICE, "/nest", "nest").expectResult("alice");
        inner.whenCommand(new Who()).expectResult("system");
    }

    private static TestFixture fixture(boolean sync) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new Users());
        return sync ? TestFixture.create(builder, new Handler()) : TestFixture.createAsync(builder, new Handler());
    }

    private static String name(User user) {
        return user == null ? "none" : user.hasRole("system") ? "system" : "alice";
    }

    static class Handler {
        private volatile String remembered = "unset";
        @HandleCommand String handle(Who command) { return name(User.getCurrent()); }
        @HandleQuery String query(Who query) { return name(User.getCurrent()); }
        @HandleCustom("who") String custom(Who request) { return name(User.getCurrent()); }
        @HandlePost("/who") String post(String body) { return name(User.getCurrent()); }
        @HandleCommand void handle(Remember command) { remembered = name(User.getCurrent()); }
        @HandleCustom("who") void custom(Remember request) { remembered = name(User.getCurrent()); }
        @HandlePost("/remember") void remember(String body) { remembered = name(User.getCurrent()); }
        @HandleQuery String handle(Remembered query) { return remembered; }
        @HandleCommand String handle(Guarded command) { return name(User.getCurrent()); }
        @HandleCommand String handle(Forward command) { return Fluxzero.queryAndWait(new Who()); }
        @HandlePost("/forward") Object forward(String body) {
            return switch (body) {
                case "who" -> Fluxzero.sendCommandAndWait(new Who());
                case "query" -> Fluxzero.queryAndWait(new Who());
                case "guarded" -> Fluxzero.sendCommandAndWait(new Guarded());
                case "asAlice" -> Fluxzero.sendCommandAndWait(new Message(new Who()).addUser(ALICE));
                default -> Fluxzero.sendCommandAndWait(new CreateNote("forwarded"));
            };
        }
    }

    record Who() {}
    record Forward() {}
    @RequiresUser record Guarded() {}
    @RequiresUser record CreateNote(String noteId) {
        @Apply Note apply() { return new Note(noteId); }
    }
    @Model record Note(@EntityId String noteId) {}
    record Remember() {}
    record Remembered() {}

    static class Users extends AbstractUserProvider {
        Users() { super(User.class); }
        @Override public User getUserById(Object userId) { return ALICE; }
        @Override public User getSystemUser() { return SYSTEM; }
    }
}
