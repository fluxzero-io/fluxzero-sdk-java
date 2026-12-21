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

import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.apidoc.excluded.ExcludedApiDocHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Type;
import java.util.List;

import static io.fluxzero.sdk.web.HttpRequestMethod.POST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiDocExtractorTest {

    @Test
    void infersRoutesParametersBodyAndResponse() {
        ApiDocCatalog catalog = ApiDocExtractor.extract(AutoHandler.class);

        assertEquals(1, catalog.endpoints().size());
        ApiDocEndpoint endpoint = catalog.endpoints().getFirst();

        assertEquals("/v1/meters/{meterId}/readings", endpoint.path());
        assertEquals(POST, endpoint.method());
        assertEquals(ReadingResponse.class, endpoint.responseType());
        assertEquals(List.of(CreateReading.class), endpoint.requestBodies().stream()
                .map(ApiDocRequestBody::type).toList());
        assertParameter(endpoint, "meterId", WebParameterSource.PATH, String.class);
        assertParameter(endpoint, "limit", WebParameterSource.QUERY, int.class);
        assertParameter(endpoint, "X-Tenant", WebParameterSource.HEADER, String.class);
        assertParameter(endpoint, "session", WebParameterSource.COOKIE, String.class);
        assertParameter(endpoint, "comment", WebParameterSource.FORM, String.class);
    }

    @Test
    void excludesAutowiredParametersFromRequestBodies() {
        var endpoints = ApiDocExtractor.extract(InjectedHandler.class).endpoints();
        assertEquals(3, endpoints.size());
        for (var endpoint : endpoints) {
            assertEquals(endpoint.path().equals("/service-only") ? List.of() : List.of(CreateReading.class),
                         endpoint.requestBodies().stream().map(ApiDocRequestBody::type).toList(), endpoint.path());
        }
    }

    @Test
    void expandsOptionalRouteFragments() {
        ApiDocCatalog catalog = ApiDocExtractor.extract(OptionalHandler.class);

        assertEquals(List.of("/optional/users/{id}", "/optional/users"),
                     catalog.endpoints().stream().map(ApiDocEndpoint::path).toList());
        ApiDocEndpoint withId = catalog.endpoints().getFirst();
        ApiDocEndpoint withoutId = catalog.endpoints().get(1);

        assertParameter(withId, "id", WebParameterSource.PATH, String.class);
        assertTrue(withoutId.parameters().isEmpty());
    }

    @Test
    void mergesDocumentationMetadataAndRepeatableResponses() {
        ApiDocCatalog catalog = ApiDocExtractor.extract(DocumentedHandler.class);

        ApiDocEndpoint endpoint = catalog.endpoints().getFirst();

        assertEquals("Find meter", endpoint.documentation().summary());
        assertEquals("Meter endpoints", endpoint.documentation().description());
        assertEquals("findMeter", endpoint.documentation().operationId());
        assertEquals(List.of("Meters", "Reads"), endpoint.documentation().tags());
        assertTrue(endpoint.documentation().deprecated());
        assertEquals(List.of(401, 404), endpoint.responses().stream().map(ApiDocResponseDescriptor::status).toList());
        assertEquals("Endpoint-specific unauthorized response", endpoint.responses().getFirst().description());
        assertEquals(NotFound.class, endpoint.responses().get(1).type());
    }

    @Test
    void excludesPackagesTypesAndMethodsFromDocsOnly() {
        assertEquals(List.of("/visible"), ApiDocExtractor.extract(PartiallyExcludedHandler.class)
                .endpoints().stream().map(ApiDocEndpoint::path).toList());
        assertTrue(ApiDocExtractor.extract(ExcludedHandler.class).endpoints().isEmpty());
        assertTrue(ApiDocExtractor.extract(ApiDocExcludedHandler.class).endpoints().isEmpty());
        assertTrue(ApiDocExtractor.extract(ExcludedApiDocHandler.class).endpoints().isEmpty());
    }

    @Test
    void onlyIncludesHandlersOptedInWithApiDoc() {
        assertTrue(ApiDocExtractor.extract(UndocumentedHandler.class).endpoints().isEmpty());
    }

    @Test
    void rejectsAmbiguousTypedAndModelGraphResponses() {
        assertThrows(IllegalArgumentException.class,
                     () -> ApiDocExtractor.extract(AmbiguousResponseHandler.class));
    }

    @Test
    void rejectsModelGraphPathsWithoutModelGraph() {
        assertThrows(IllegalArgumentException.class,
                     () -> ApiDocExtractor.extract(ModelGraphPathsWithoutRootHandler.class));
    }

    private static void assertParameter(ApiDocEndpoint endpoint, String name, WebParameterSource source, Type type) {
        ApiDocParameter parameter = endpoint.parameters().stream()
                .filter(p -> p.source() == source && p.name().equals(name))
                .findFirst().orElseThrow();
        assertEquals(type, parameter.type());
    }

    @Path("/v1")
    @ApiDoc
    static class AutoHandler {
        @HandlePost("/meters/{meterId}/readings")
        ReadingResponse createReading(
                @PathParam("meterId") String meterId,
                @QueryParam("limit") int limit,
                @HeaderParam("X-Tenant") String tenant,
                @CookieParam("session") String session,
                @FormParam("comment") String comment,
                CreateReading body,
                WebRequest request,
                User user) {
            return null;
        }
    }

    @ApiDoc
    static class InjectedHandler {
        interface Service {}

        @Autowired
        @Retention(RetentionPolicy.RUNTIME)
        @interface Injected {}

        @HandlePost("/service-first")
        void first(@Autowired Service service, CreateReading body) {}

        @HandlePost("/service-last")
        void last(CreateReading body, @Autowired Service service) {}

        @HandlePost("/service-only")
        void only(@Injected Service service) {}
    }

    @Path("/optional")
    @ApiDoc
    static class OptionalHandler {
        @HandleGet("/users[/{id}]")
        String getUser(@PathParam("id") String id) {
            return id;
        }
    }

    @ApiDoc(description = "Meter endpoints", tags = "Meters")
    @ApiDocResponse(status = 401, description = "Unauthorized")
    static class DocumentedHandler {
        @ApiDoc(summary = "Find meter", operationId = "findMeter", tags = "Reads", deprecated = true)
        @ApiDocResponse(status = 401, description = "Endpoint-specific unauthorized response")
        @ApiDocResponse(status = 404, description = "Meter not found", type = NotFound.class)
        @HandleGet("/meters/{id}")
        ReadingResponse findMeter(@PathParam("id") String id) {
            return null;
        }
    }

    @ApiDoc
    static class PartiallyExcludedHandler {
        @HandleGet("/visible")
        String visible() {
            return "visible";
        }

        @ApiDocExclude
        @HandleGet("/hidden")
        String hidden() {
            return "hidden";
        }

        @ApiDoc(exclude = true)
        @HandleGet("/also-hidden")
        String alsoHidden() {
            return "hidden";
        }
    }

    @ApiDocExclude
    static class ExcludedHandler {
        @HandleGet("/hidden")
        String hidden() {
            return "hidden";
        }
    }

    @ApiDoc(exclude = true)
    static class ApiDocExcludedHandler {
        @HandleGet("/hidden")
        String hidden() {
            return "hidden";
        }
    }

    static class UndocumentedHandler {
        @HandleGet("/internal")
        String internal() {
            return "internal";
        }
    }

    @ApiDoc
    static class AmbiguousResponseHandler {
        @ApiDocResponse(status = 200, type = ReadingResponse.class, modelGraph = ReadingResponse.class)
        @HandleGet("/ambiguous")
        Object ambiguous() {
            return null;
        }
    }

    @ApiDoc
    static class ModelGraphPathsWithoutRootHandler {
        @ApiDocResponse(status = 200, modelGraphPaths = "children")
        @HandleGet("/missing-model-graph")
        Object missingModelGraph() {
            return null;
        }
    }

    record CreateReading(String value) {
    }

    record ReadingResponse(String value) {
    }

    record NotFound(String message) {
    }
}
