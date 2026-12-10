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

import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.NotFoundException;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Defaults version 2026.12.10 reports a missing Model as a {@link NotFoundException} (404) and answers an
 * unauthorized web request with 403. Each has a dedicated property that wins in both directions.
 */
class WebErrorStatusDefaultsTest {
    private static final User VIEWER = new MockUser("viewer");
    private static final String DEFAULTS = "fluxzero.defaults.version";
    private static final String NOT_FOUND = "fluxzero.errors.notFoundException";
    private static final String FORBIDDEN = "fluxzero.web.forbiddenStatus";

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "-, -, 401, 403", "2026.12.09, -, 401, 403", "2026.12.10, -, 403, 404", "2027.01.01, -, 403, 404",
            "-, true, 403, 404", "2026.12.10, false, 401, 403"})
    void statusesFollowTheDefaultsVersionAndItsOverrides(
            String defaults, String override, int unauthorized, int missingModel) {
        for (boolean sync : new boolean[]{true, false}) {
            TestFixture fixture = fixture(sync, defaults, override, override);
            fixture.whenPostByUser(VIEWER, "/guarded", "x").expectWebResponse(status(unauthorized))
                    .andThen().whenPost("/notes/missing/rename", "x").expectWebResponse(status(missingModel))
                    .andThen().whenCommand(new RenameNote("missing"))
                    .expectExceptionalResult(IllegalCommandException.class)
                    .expectExceptionalResult(e -> (e instanceof NotFoundException) == (missingModel == 404)
                                                  && "Not found.".equals(e.getMessage()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachPropertyOnlyChangesItsOwnBehaviour(boolean sync) {
        fixture(sync, null, "true", null).whenPostByUser(VIEWER, "/guarded", "x").expectWebResponse(status(401))
                .andThen().whenPost("/notes/missing/rename", "x").expectWebResponse(status(404));
        fixture(sync, null, null, "true").whenPostByUser(VIEWER, "/guarded", "x").expectWebResponse(status(403))
                .andThen().whenPost("/notes/missing/rename", "x").expectWebResponse(status(403));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unauthenticatedAndOtherFunctionalErrorsKeepTheirStatus(boolean sync) {
        fixture(sync, "2026.12.10", null, null)
                .whenPostByUser(null, "/guarded", "x").expectWebResponse(status(401))
                .andThen().whenPost("/refused", "x").expectWebResponse(status(403))
                .andThen().whenPost("/notes/n1", "x").expectWebResponse(status(204))
                .andThen().whenPost("/notes/n1/rename", "x").expectWebResponse(status(204));
    }

    @Test
    void mapperAnswersNotFoundWith404AndKeepsOtherMappings() {
        var mapper = new DefaultWebResponseMapper();
        assertEquals(404, mapper.map(new NotFoundException("Not found.")).getStatus());
        assertEquals("Not found.", mapper.map(new NotFoundException("Not found.")).getPayload());
        assertEquals(403, mapper.map(new IllegalCommandException("No.")).getStatus());
        assertEquals(401, mapper.map(new UnauthorizedException("No.")).getStatus());
        assertEquals(401, mapper.map(new UnauthenticatedException("No.")).getStatus());
    }

    @Test
    void notFoundExceptionSurvivesSerializationAndKeepsTheLegacyConstant() {
        var serializer = new JacksonSerializer();
        Object read = serializer.deserialize(serializer.serialize(new NotFoundException("Not found.")));
        assertEquals("Not found.", assertInstanceOf(NotFoundException.class, read).getMessage());
        assertSame(io.fluxzero.sdk.modeling.Entity.NOT_FOUND_EXCEPTION, ModelErrors.NOT_FOUND_EXCEPTION);
        assertSame(ModelErrors.NOT_FOUND_EXCEPTION, ModelErrors.notFound());
    }

    private static ThrowingPredicate<WebResponse> status(int status) {
        return r -> r.getStatus() == status;
    }

    private static TestFixture fixture(boolean sync, String defaults, String notFound, String forbidden) {
        var builder = DefaultFluxzero.builder().registerUserProvider(new Users());
        TestFixture fixture = sync ? TestFixture.create(builder, new Handler())
                : TestFixture.createAsync(builder, new Handler());
        if (defaults != null) { fixture = fixture.withProperty(DEFAULTS, defaults); }
        if (notFound != null) { fixture = fixture.withProperty(NOT_FOUND, notFound); }
        if (forbidden != null) { fixture = fixture.withProperty(FORBIDDEN, forbidden); }
        return fixture;
    }

    static class Users extends AbstractUserProvider {
        Users() { super(User.class); }
        @Override public User getUserById(Object userId) { return VIEWER; }
        @Override public User getSystemUser() { return new MockUser("system"); }
    }

    static class Handler {
        @HandlePost("/guarded") @RequiresAnyRole("admin") void guarded(String body) {}
        @HandlePost("/refused") void refused(String body) { throw new IllegalCommandException("Refused."); }
        @HandlePost("/notes/{id}") void create(@PathParam("id") String id) {
            io.fluxzero.sdk.Fluxzero.sendCommandAndWait(new CreateNote(id));
        }
        @HandlePost("/notes/{id}/rename") void rename(@PathParam("id") String id) {
            io.fluxzero.sdk.Fluxzero.sendCommandAndWait(new RenameNote(id));
        }
        @HandleCommand void handle(RenameNote command, Note note) {}
    }

    @Model record Note(@EntityId String noteId) {}
    record CreateNote(String noteId) { @Apply Note apply() { return new Note(noteId); } }
    record RenameNote(String noteId) {}
}
