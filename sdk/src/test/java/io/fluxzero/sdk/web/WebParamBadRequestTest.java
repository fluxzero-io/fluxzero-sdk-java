/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.web;

import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import io.fluxzero.common.ThrowingPredicate;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A web parameter that is missing for a primitive or cannot be read is the caller's mistake: 400, not 500. */
class WebParamBadRequestTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void missingPrimitiveParameterIsABadRequest(boolean sync) {
        fixture(sync).whenGet("/orders?term=a").expectWebResponse(badRequest("The query parameter 'page' is required."));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unreadableParameterIsABadRequest(boolean sync) {
        fixture(sync).whenGet("/orders?page=abc")
                .expectWebResponse(badRequest("The query parameter 'page' is invalid."))
                .andThen().whenGet("/orders?page=1&status=NOPE")
                .expectWebResponse(badRequest("The query parameter 'status' is invalid."))
                .andThen().whenGet("/orders/x")
                .expectWebResponse(badRequest("The path parameter 'id' is invalid."));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void presentAndOptionalParametersAreUnchanged(boolean sync) {
        fixture(sync).whenGet("/orders?term=a&status=OPEN&page=2").expectWebResponse(ok("a/OPEN/2"))
                .andThen().whenGet("/orders?page=0").expectWebResponse(ok("null/null/0"))
                .andThen().whenGet("/boxed").expectWebResponse(ok("null"))
                .andThen().whenGet("/orders/7").expectWebResponse(ok("7"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constraintOnAParameterIsReportedWithoutTheHandlerMethod(boolean sync) throws Exception {
        // The compiled parameter name, which is arg0 unless the code is compiled with -parameters
        String parameter = Handler.class.getDeclaredMethod("constrained", String.class).getParameters()[0].getName();
        fixture(sync).whenGet("/constrained?term=")
                .expectWebResponse(badRequest(parameter + " must not be blank"));
    }

    @Test
    void theRejectionIsAValidationException() {
        TestFixture.create(new Handler()).whenGet("/orders?term=a")
                .expectExceptionalResult(ValidationException.class)
                .expectExceptionalResult(e -> "The query parameter 'page' is required.".equals(e.getMessage()))
                .andThen().whenGet("/orders?page=abc")
                .expectExceptionalResult(ValidationException.class);
    }

    private static ThrowingPredicate<WebResponse> badRequest(String message) {
        return r -> r.getStatus() == 400 && message.equals(r.getPayloadAs(String.class));
    }

    private static ThrowingPredicate<WebResponse> ok(String body) {
        return r -> r.getStatus() == 200 && body.equals(r.getPayloadAs(String.class));
    }

    private static TestFixture fixture(boolean sync) {
        return sync ? TestFixture.create(new Handler()) : TestFixture.createAsync(new Handler());
    }

    enum Status { OPEN, PAID }

    static class Handler {
        @HandleGet("/orders")
        String find(@QueryParam("term") String term, @QueryParam("status") Status status,
                    @QueryParam("page") int page) {
            return term + "/" + status + "/" + page;
        }

        @HandleGet("/constrained")
        String constrained(@QueryParam("term") @NotBlank String term) {
            return term;
        }

        @HandleGet("/boxed")
        String boxed(@QueryParam("page") Integer page) {
            return String.valueOf(page);
        }

        @HandleGet("/orders/{id}")
        String get(@PathParam("id") long id) {
            return String.valueOf(id);
        }
    }
}
