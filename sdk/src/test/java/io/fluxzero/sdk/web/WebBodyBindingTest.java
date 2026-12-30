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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.validation.constraints.AssertTrue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static io.fluxzero.sdk.web.BodyBinding.EXACT;
import static io.fluxzero.sdk.web.BodyBinding.STRICT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebBodyBindingTest {
    private static final int LIMIT = 256 * 1024;
    private static final String VALID = "{\"expected\":{\"revision\":2}}";

    record Expected(long revision) {}
    record Service(int value) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void limitsMultipartBeforeBinding(boolean async) {
        var calls = new AtomicInteger();
        var endpoint = new Object() {
            @HandlePost(value = "/upload", maxBodyBytes = 1024)
            String upload(@FormParam("file") @jakarta.validation.constraints.NotNull WebFormPart file) {
                calls.incrementAndGet();
                return file.getFileName();
            }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            String prefix = "--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"file.txt\"\r\n\r\n";
            String suffix = "\r\n--x--\r\n";
            for (int size : new int[]{1023, 1024, 1025}) {
                String body = prefix + "a".repeat(size - prefix.length() - suffix.length()) + suffix;
                var result = fixture.whenWebRequest(WebRequest.post("/upload")
                        .contentType("multipart/form-data; boundary=x").body(body).build());
                if (size <= 1024) {
                    result.expectWebResponse(r -> r.getStatus() == 200 && "file.txt".equals(r.getPayload())).andThen();
                } else {
                    result.expectError(WebBodyTooLargeException.class)
                            .expectWebResponse(r -> r.getStatus() == 413).andThen();
                }
            }
            assertEquals(2, calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void formLimitPreservesValidationAuthorizationAndStrictBinding(boolean async) {
        var calls = new AtomicInteger();
        var endpoint = new Object() {
            @HandlePost(value = "/form", maxBodyBytes = 16, bodyBinding = STRICT)
            String form(@FormParam("name") @jakarta.validation.constraints.NotNull String name,
                        @FormParam("other") String other, @QueryParam("q") String query) {
                calls.incrementAndGet();
                return name + other + query;
            }

            @RequiresAnyRole("admin")
            @HandlePost(value = "/protected-form", maxBodyBytes = 16)
            void protectedForm(@FormParam("name") String name) { calls.incrementAndGet(); }

            @HandlePost("/unlimited-form")
            String unlimited(@FormParam("name") String name) { return name; }

            @HandlePost(value = "/empty-form", maxBodyBytes = 0)
            String empty(@FormParam("name") String name) { return name == null ? "empty" : name; }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            fixture.whenWebRequest(WebRequest.post("/form?q=!").contentType("application/x-www-form-urlencoded")
                            .body("name=a&other=b").build())
                    .expectWebResponse(r -> r.getStatus() == 200 && "ab!".equals(r.getPayload())).andThen();
            fixture.whenWebRequest(WebRequest.post("/form").contentType("application/x-www-form-urlencoded")
                            .body("other=b").build())
                    .expectWebResponse(r -> r.getStatus() == 400).andThen();
            // Malformed multipart must be rejected for its size, without running its parser.
            fixture.whenWebRequest(WebRequest.post("/form").contentType("multipart/form-data; boundary=x")
                            .body("--x\r\n" + "x".repeat(16)).build())
                    .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413).andThen();
            fixture.whenWebRequest(WebRequest.post("/protected-form").contentType("application/x-www-form-urlencoded")
                            .body("name=a").build())
                    .expectWebResponse(r -> r.getStatus() == 401).andThen();
            fixture.whenWebRequest(WebRequest.post("/unlimited-form").contentType("application/x-www-form-urlencoded")
                            .body("name=" + "a".repeat(32)).build())
                    .expectWebResponse(r -> "a".repeat(32).equals(r.getPayload())).andThen();
            fixture.whenWebRequest(WebRequest.post("/empty-form").build())
                    .expectWebResponse(r -> "empty".equals(r.getPayload())).andThen();
            fixture.whenWebRequest(WebRequest.post("/empty-form").body("x").build())
                    .expectWebResponse(r -> r.getStatus() == 413).andThen();
            assertEquals(1, calls.get());
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(value = "/exact-form", bodyBinding = EXACT, maxBodyBytes = 16)
                void exact(@FormParam("file") WebFormPart file) {}
            }));
        }
    }

    @Test
    void formLimitBuffersLocalStreamsOnceAndReadsOnlyOneBytePastTheLimit() {
        var endpoint = new Object() {
            @HandlePost(value = "/form", maxBodyBytes = 16)
            String form(@FormParam("name") String name, @FormParam("other") String other) {
                return name + other;
            }
        };
        var fixture = TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            var accepted = new ByteArrayInputStream("name=a&other=b".getBytes(UTF_8));
            fixture.whenWebRequest(WebRequest.post("/form").contentType("application/x-www-form-urlencoded")
                            .body(accepted).build())
                    .expectWebResponse(r -> "ab".equals(r.getPayload())).andThen();
            var oversized = new ByteArrayInputStream(new byte[100]);
            fixture.whenWebRequest(WebRequest.post("/form").contentType("application/x-www-form-urlencoded")
                            .body(oversized).build())
                    .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413);
            assertEquals(83, oversized.available());
        }
    }

    @Test
    void exactBindingReadsOnlyTheWireSliceWithoutCopyingIt() {
        var serializer = new JacksonSerializer();
        byte[] bytes = "x{\"revision\":2}y".getBytes(UTF_8);
        var view = mock(Data.ByteArrayView.class);
        when(view.array()).thenReturn(bytes);
        when(view.offset()).thenReturn(1);
        when(view.length()).thenReturn(bytes.length - 2);
        var wire = WebRequest.post("/slice").contentType("application/json").build().serialize(serializer)
                .withData(new Data<byte[]>(view, null, 0, "application/json"));
        var message = new DeserializingMessage(wire, t -> null, MessageType.WEBREQUEST, null, serializer);
        var policy = new WebBodyPolicy(EXACT, bytes.length - 2);
        assertEquals(new Expected(2), policy.read(message).bindExact(Expected.class));
        assertThrows(WebBodyTooLargeException.class,
                     () -> new WebBodyPolicy(EXACT, bytes.length - 3).read(message));
        verify(view, never()).get();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsNullBeforeJacksonCanSubstituteAnObject(boolean async) {
        var calls = new AtomicInteger();
        var endpoint = new Object() {
            @HandlePost(value = "/tree", bodyBinding = EXACT)
            void tree(JsonNode input) { calls.incrementAndGet(); }

            @HandlePost(value = "/optional", bodyBinding = EXACT)
            void optional(Optional<Expected> input) { calls.incrementAndGet(); }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var ignored = fixture.getFluxzero()) {
            for (String path : List.of("/tree", "/optional")) {
                fixture.whenWebRequest(WebRequest.post(path).rawJson("null").build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
            }
            assertEquals(0, calls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void socketInputUsesTheOriginalFrameAndRespectsAnExplicitFormat(boolean async) {
        var jackson = new JacksonSerializer();
        var wrapper = (Serializer) Proxy.newProxyInstance(Serializer.class.getClassLoader(),
                new Class<?>[]{Serializer.class}, (proxy, method, args) -> method.invoke(jackson, args));
        var builder = DefaultFluxzero.builder().replaceSerializer(wrapper);
        var endpoint = new Object() {
            @HandleSocketMessage(value = "/exact", bodyBinding = EXACT)
            long change(Expected body) { return body.revision; }
        };
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var ignored = fixture.getFluxzero()) {
            for (String format : List.of("unknown", "application/json", "application/vnd.change+json",
                                         "application/octet-stream", "text/plain")) {
                var request = WebRequest.builder().url("/exact")
                        .method(HttpRequestMethod.WS_MESSAGE).metadata(Metadata.of(WebRequest.sessionIdKey, "session"))
                        .contentType(format);
                byte[] json = "{\"revision\":2}".getBytes(UTF_8);
                var response = fixture.whenWebRequest((format.endsWith("json") ? request.rawJson(json)
                        : request.payload(json)).build());
                if (format.equals("unknown") || format.endsWith("json")) {
                    response.expectWebResponses(2L).andThen();
                } else {
                    response.expectError(DeserializationException.class).andThen();
                }
            }
        }
    }

    @Test
    void socketEnvelopeRetainsItsExplicitMediaType() {
        var serializer = new JacksonSerializer();
        var frame = WebRequest.builder().method(HttpRequestMethod.WS_MESSAGE).url("/socket")
                .rawJson("{\"revision\":2}").build();
        var wire = serializer.deserializeMessage(frame.serialize(serializer), MessageType.WEBREQUEST);
        byte[] original = "{\"requestId\":1,\"request\":{\"revision\":2}}".getBytes(UTF_8);
        var request = new DefaultSocketSession.RequestMessage(wire, original, "application/octet-stream");
        var policy = new WebBodyPolicy(EXACT, -1);
        assertThrowsExactly(DeserializationException.class, () -> policy.read(request));
        var json = new DefaultSocketSession.RequestMessage(wire, original, "unknown");
        var replacement = json.withData(new Data<>("{\"revision\":7}".getBytes(UTF_8), null, 0));
        assertEquals(new Expected(7), policy.read(replacement).bindExact(Expected.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyTheBodyResolverCanSatisfyThePolicy(boolean async) {
        var endpoint = new Object() {
            @HandlePost(value = "/last", bodyBinding = EXACT, maxBodyBytes = 16)
            long last(Expected body, @Autowired Service service, WebRequest request) {
                return body.revision + service.value;
            }

            @HandlePost(value = "/first", bodyBinding = EXACT, maxBodyBytes = 16)
            long first(WebRequest request, @Autowired Service service, Expected body) {
                return body.revision + service.value;
            }
        };
        var fixture = (async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint))
                .withBean(new Service(3));
        try (var ignored = fixture.getFluxzero()) {
            for (String path : List.of("/last", "/first")) {
                fixture.whenWebRequest(WebRequest.post(path).rawJson("{\"revision\":2}").build())
                        .expectWebResponse(r -> r.getStatus() == 200 && r.getPayload().toString().equals("5")).andThen();
                fixture.whenWebRequest(WebRequest.post(path).rawJson("{\"revision\":2.5}").build())
                        .expectError(DeserializationException.class).andThen();
                fixture.whenWebRequest(WebRequest.post(path).rawJson("{\"revision\":2}   ").build())
                        .expectError(WebBodyTooLargeException.class).andThen();
                fixture.whenWebRequest(WebRequest.post(path).rawJson("{".repeat(17)).build())
                        .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413).andThen();
            }
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(value = "/bean", bodyBinding = EXACT, maxBodyBytes = 2)
                void bean(@Autowired Service service) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(value = "/two", bodyBinding = EXACT)
                void two(Expected first, Expected second) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(value = "/two-limited", maxBodyBytes = 20)
                void two(Expected first, String second) {}
            }));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void respectsPreparedAndMessageDependentResolvers(boolean async) {
        var calls = new AtomicInteger();
        var resolver = new ParameterResolver<DeserializingMessage>() {
            @Override
            public Function<DeserializingMessage, Object> prepare(Parameter p, Annotation annotation) {
                return p.getType() == Service.class ? m -> new Service(3) : null;
            }

            @Override
            public boolean matches(Parameter p, Annotation annotation, DeserializingMessage m) {
                return p.getType() == String.class
                       || p.getType() == Expected.class && "yes".equals(m.getMetadata().get("inject"));
            }

            @Override
            public Function<DeserializingMessage, Object> resolve(Parameter p, Annotation annotation) {
                return p.getType() == String.class ? m -> "tenant" : m -> new Expected(42);
            }
        };
        var endpoint = new Object() {
            @HandlePost(value = "/custom", bodyBinding = EXACT, maxBodyBytes = 16)
            long change(Expected body, Service service, String tenant) {
                assertEquals("tenant", tenant);
                calls.incrementAndGet();
                return body.revision + service.value;
            }

            @HandlePost(value = "/tenant", maxBodyBytes = 2)
            String tenant(WebRequest request, String tenant) { return tenant; }

            @HandlePost(value = "/dynamic", maxBodyBytes = 16)
            long dynamic(Expected body, String tenant) {
                assertEquals("tenant", tenant);
                return body.revision;
            }
        };
        var builder = DefaultFluxzero.builder().addParameterResolver(resolver);
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var ignored = fixture.getFluxzero()) {
            var request = WebRequest.post("/custom").rawJson("{\"revision\":2}").build();
            fixture.whenWebRequest(request.addMetadata("inject", "yes")).expectError(DeserializationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400).andThen();
            assertEquals(0, calls.get());
            fixture.whenWebRequest(request).expectWebResponse(r -> r.getStatus() == 200).andThen();
            assertEquals(1, calls.get());
            fixture.whenWebRequest(WebRequest.post("/tenant").body("ab").build())
                    .expectWebResponse(r -> "tenant".equals(r.getPayload())).andThen();
            fixture.whenWebRequest(WebRequest.post("/tenant").body("abc").build())
                    .expectError(WebBodyTooLargeException.class).andThen();
            fixture.whenWebRequest(WebRequest.post("/dynamic").rawJson("{\"revision\":2}").build())
                    .expectWebResponse(r -> r.getStatus() == 200 && "2".equals(r.getPayload().toString()));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(value = "/injected", maxBodyBytes = 2)
                void injected(Service service) {}
            }));
        }
    }

    @Test
    void refusesPoliciesThatCannotBeEnforcedOnTheWholeBody() {
        var fixture = TestFixture.create();
        try (var app = fixture.getFluxzero()) {
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(bodyBinding = EXACT)
                void raw(byte[] body) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(bodyBinding = EXACT, maxBodyBytes = 64)
                void missingDto(WebRequest request) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost("/different")
                @HandlePut(value = "/different", maxBodyBytes = 2)
                void different(Expected body) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandleWeb("/mixed-limit")
                @HandlePost(value = "/mixed-limit", maxBodyBytes = 2)
                void mixedLimit(Expected body) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(maxBodyBytes = -2)
                void invalidLimit(Expected body) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost(maxBodyBytes = 16)
                void named(@BodyParam String field, Expected body) {}
            }));
        }
    }

    @Test
    void routesSharingAMethodMustAgreeOnBinding() {
        var fixture = TestFixture.create(new Object() {
            @HandlePost(value = "/same", strictBody = true)
            @HandlePut(value = "/same", bodyBinding = STRICT)
            long same(Expected input) { return input.revision; }
        });
        try (var app = fixture.getFluxzero()) {
            fixture.whenWebRequest(WebRequest.put("/same").rawJson("{\"revision\":2} {}").build())
                    .expectError(DeserializationException.class);
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePost("/first")
                @HandlePut(value = "/first", bodyBinding = EXACT)
                void first(Expected input) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandlePut(value = "/last", bodyBinding = EXACT)
                @HandlePost("/last")
                void last(Expected input) {}
            }));
            assertThrows(IllegalArgumentException.class, () -> fixture.registerHandlers(new Object() {
                @HandleWeb("/mixed")
                @HandlePost(value = "/mixed", bodyBinding = EXACT)
                void mixed(Expected input) {}
            }));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void checksTheSharedLimitBeforeTheMediaType(boolean async) {
        var endpoint = new Object() {
            @HandlePost(value = "/size", bodyBinding = EXACT, maxBodyBytes = 2)
            @HandlePut(value = "/size", bodyBinding = EXACT, maxBodyBytes = 2)
            long change(long revision) { return revision; }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            fixture.whenWebRequest(WebRequest.post("/size").contentType("text/plain").rawJson("12").build())
                    .expectWebResponse(r -> r.getStatus() == 400).andThen();
            fixture.whenWebRequest(WebRequest.put("/size").contentType("text/plain").rawJson("123").build())
                    .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactBindingErrorsRespectMethodAuthorizationAndRouteContext(boolean async) {
        record Update(@JsonProperty(required = true) Boolean enabled) {}
        var calls = new AtomicInteger();
        var endpoint = new Object() {
            @RequiresAnyRole("editor")
            @HandlePost(value = {"/edit/{id}", "/review/{id}"}, bodyBinding = EXACT)
            String update(WebRequest request, @PathParam("id") String id, User user, Update body) {
                calls.incrementAndGet();
                return user.id() + ":" + id + ":" + request.getHeader("X-Trace") + ":" + body.enabled;
            }

            @RequiresAnyRole("admin")
            @HandlePost(value = "/admin", bodyBinding = EXACT)
            void admin(WebRequest request, Update body) { calls.incrementAndGet(); }
        };
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(new MockUser("editor")))
                .replaceWebResponseMapper((result, metadata) -> {
                    if (result instanceof DeserializationException) {
                        var request = DefaultWebRequestContext.getCurrentWebRequestContext();
                        String code = request.getRequestPath().startsWith("/edit/") ? "invalid-edit" : "invalid-review";
                        return WebResponse.builder().status(400)
                                .header("X-Trace", request.getHeaderParameter("X-Trace").as(String.class))
                                .payload(code + "-" + request.getPathParameter("id").as(String.class)).build();
                    }
                    return new DefaultWebResponseMapper().map(result, metadata);
                });
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var ignored = fixture.getFluxzero()) {
            fixture.withHeader("X-Trace", "ok").whenWebRequest(WebRequest.post("/admin").rawJson("{").build())
                    .expectError(UnauthorizedException.class).andThen();
            for (String route : List.of("edit", "review")) {
                String input = route.equals("edit") ? "{}" : "{";
                fixture.whenWebRequest(WebRequest.post("/" + route + "/7").rawJson(input).build())
                        .expectWebResponse(r -> r.getStatus() == 400 && "ok".equals(r.getHeader("X-Trace"))
                                                && ("invalid-" + route + "-7").equals(r.getPayload())).andThen();
            }
            fixture.whenWebRequest(WebRequest.post("/edit/7").rawJson("{\"enabled\":null}").build())
                    .expectWebResponse(r -> "mockUser:7:ok:null".equals(r.getPayload()));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void exactBindingLeavesOtherEndpointsPermissive() {
        var fixture = TestFixture.create(new Object() {
            @HandlePost("/ordinary")
            long ordinary(Expected input) { return input.revision; }

            @HandlePost(value = "/syntax", strictBody = true)
            long syntax(Expected input) { return input.revision; }

            @HandlePost(value = "/limited", maxBodyBytes = 32)
            long limited(Expected input) { return input.revision; }

            @HandlePost(value = "/strict", bodyBinding = STRICT, maxBodyBytes = 32)
            long strict(Expected input) { return input.revision; }

            @HandlePost(value = "/exact", bodyBinding = EXACT)
            long exact(Expected input) { return input.revision; }

            @HandlePost(value = "/exact-with-flag", bodyBinding = EXACT, strictBody = true)
            long exactWithFlag(Expected input) { return input.revision; }
        });
        try (var app = fixture.getFluxzero()) {
            byte[] bytes = "{\"revision\":2.5}".getBytes(UTF_8);
            for (String path : List.of("/exact", "/exact-with-flag")) {
                fixture.whenWebRequest(WebRequest.post(path).rawJson(bytes).build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
            }
            for (String path : List.of("/ordinary", "/syntax", "/strict", "/limited")) {
                fixture.whenWebRequest(WebRequest.post(path).rawJson(bytes).build()).expectResult(2L).andThen();
            }
            for (String json : List.of("{\"revision\":1,\"revision\":2}", "{\"revision\":2} {}")) {
                for (String path : List.of("/syntax", "/strict")) {
                    fixture.whenWebRequest(WebRequest.post(path).rawJson(json).build())
                            .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400)
                            .andThen();
                }
            }
            for (String path : List.of("/limited", "/strict")) {
                fixture.whenWebRequest(WebRequest.post(path).rawJson(new byte[33]).build())
                        .expectError(WebBodyTooLargeException.class)
                        .expectWebResponse(r -> r.getStatus() == 413
                                                && "The request body is too large.".equals(r.getPayload())).andThen();
            }
        }
    }

    record Change(@JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) Expected expected,
                  @JsonSetter(nulls = Nulls.FAIL) String label, String note, List<Expected> history) {
        static final AtomicInteger validations = new AtomicInteger();

        @JsonIgnore
        @AssertTrue
        public boolean isValid() {
            validations.incrementAndGet();
            return true;
        }
    }

    static class Endpoint {
        final List<Change> calls = new ArrayList<>();

        @HandlePost(value = "/changes", bodyBinding = EXACT, maxBodyBytes = LIMIT)
        WebResponse change(Change change) {
            calls.add(change);
            return WebResponse.builder().status(change.expected.revision == 2 ? 200 : 409).build();
        }
    }

    @Test
    void sameBytesReachValidationAndHandlerOnlyAfterSuccessfulBinding() {
        for (boolean async : new boolean[]{false, true}) {
            var endpoint = new Endpoint();
            var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
            try (var app = fixture.getFluxzero()) {
                Change.validations.set(0);
                var invalid = new ArrayList<String>();
                for (String token : List.of("2.5", "\"2\"", "2.0", "2e0", "9223372036854775808", "true", "null",
                                            "2,\"extra\":true", "3,\"revision\":2")) {
                    invalid.add(VALID.replace("2", token));
                }
                invalid.addAll(List.of("{", "{}", "null", "{\"expected\":{}}", "{\"expected\":null}", VALID + " {}",
                                       withField("\"other\":true"), withField("\"label\":null"),
                                       withField("\"label\":true"), withField("\"note\":2"),
                                       withField("\"note\":null,\"note\":null"),
                                       withField("\"history\":[{\"revision\":2.0}]"),
                                       withField("\"history\":{\"revision\":2}")));
                var error = WebResponse.builder().status(400)
                        .payload("The request could not be read. Please check its format.").build();
                for (String input : invalid) {
                    fixture.whenWebRequest(request(input)).expectError(DeserializationException.class)
                            .expectOnlyWebResponses(error).andThen();
                    assertEquals(0, Change.validations.get(), input);
                    assertEquals(List.of(), endpoint.calls, input);
                }
                fixture.whenWebRequest(request(VALID)).expectWebResponse(r -> r.getStatus() == 200).andThen();
                fixture.whenWebRequest(request(withField("\"note\":null,\"label\":\"  keep  \",\"history\":null")))
                        .expectWebResponse(r -> r.getStatus() == 200).andThen();
                fixture.whenWebRequest(request(VALID.replace("2", "1"))).expectWebResponse(r -> r.getStatus() == 409);
                assertEquals(List.of(new Change(new Expected(2), null, null, null),
                                     new Change(new Expected(2), "  keep  ", null, null),
                                     new Change(new Expected(1), null, null, null)), endpoint.calls);
                assertEquals(3, Change.validations.get());
            }
        }
    }

    private static String withField(String field) {
        return VALID.substring(0, VALID.length() - 1) + "," + field + "}";
    }

    private static WebRequest request(String json) {
        return WebRequest.post("/changes").rawJson(json).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void byteLimitIsInclusiveAndCanBeMappedSeparately(boolean async) {
        var builder = DefaultFluxzero.builder().replaceWebResponseMapper((result, metadata) ->
                result instanceof WebBodyTooLargeException error
                        ? WebResponse.builder().status(422).header("Cache-Control", "no-store")
                                .payload("Limit " + error.getMaxBodyBytes()).build()
                        : new DefaultWebResponseMapper().map(result, metadata));
        var invocations = new AtomicInteger();
        record Limited(Expected expected, String label) {}
        var endpoint = new Object() {
            @HandlePost(value = "/changes", bodyBinding = EXACT, maxBodyBytes = LIMIT)
            String limited(Limited body) {
                invocations.incrementAndGet();
                return body.label();
            }
        };
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var app = fixture.getFluxzero()) {
            String json = withField("\"label\":\"é\"");
            String boundary = json + " ".repeat(LIMIT - json.getBytes(UTF_8).length);
            fixture.whenWebRequest(request(boundary).toBuilder().header("Content-Length", "0").build())
                    .expectWebResponse(r -> r.getStatus() == 200).andThen();
            fixture.whenWebRequest(request(boundary + " "))
                    .expectWebResponse(r -> r.getStatus() == 422 && "no-store".equals(r.getHeader("Cache-Control"))
                                            && "Limit 262144".equals(r.getPayload()));
            assertEquals(1, invocations.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void distinguishesAnAbsentBodyFromExplicitJsonNullAtTheZeroByteLimit(boolean async) {
        var endpoint = new Object() {
            @HandlePost(value = "/empty", maxBodyBytes = 0)
            String empty(WebRequest request) {
                return request.getPayload() == null ? "absent" : "present";
            }

            @HandlePost(value = "/typed", maxBodyBytes = 0)
            String typed(Expected body) {
                return body == null ? "absent" : "present";
            }

            @HandlePost(value = "/exact", maxBodyBytes = 0, bodyBinding = EXACT)
            void exact(Expected body) {
                throw new AssertionError("Exact binding requires a body");
            }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var ignored = fixture.getFluxzero()) {
            for (String path : List.of("/empty", "/typed")) {
                fixture.whenWebRequest(WebRequest.post(path).build())
                        .expectWebResponse(r -> r.getStatus() == 200 && "absent".equals(r.getPayload())).andThen();
                fixture.whenWebRequest(WebRequest.post(path).rawJson("null").build())
                        .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413).andThen();
            }
            fixture.whenWebRequest(WebRequest.post("/exact").contentType("application/json").build())
                    .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void limitsTheRequestWithoutRequiringATypedBody(boolean async) {
        var calls = new AtomicInteger();
        var endpoint = new Object() {
            @HandlePost(value = "/raw", maxBodyBytes = 64)
            String raw(WebRequest request) {
                calls.incrementAndGet();
                return request.getPayload() == null ? "absent" : request.getPayloadAs(String.class);
            }

            @HandlePost(value = "/raw/{id}", maxBodyBytes = 64)
            String byId(@PathParam("id") String id, WebRequest request) {
                return id + ":" + raw(request);
            }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var ignored = fixture.getFluxzero()) {
            String text = "é" + " ".repeat(62);
            fixture.whenWebRequest(WebRequest.post("/raw").build())
                    .expectWebResponse(r -> "absent".equals(r.getPayload())).andThen();
            fixture.whenWebRequest(WebRequest.post("/raw/7").body(text).build())
                    .expectWebResponse(r -> ("7:" + text).equals(r.getPayload())).andThen();
            for (String path : List.of("/raw", "/raw/7")) {
                fixture.whenWebRequest(WebRequest.post(path).body(text + " ").build())
                        .expectError(WebBodyTooLargeException.class).expectWebResponse(r -> r.getStatus() == 413).andThen();
            }
            assertEquals(2, calls.get());
        }
    }

    @Test
    void sharesTheBoundedStreamWithTheTypedBody() {
        var fixture = TestFixture.create(new Object() {
            @HandlePost(value = "/stream", bodyBinding = EXACT, maxBodyBytes = 14)
            String stream(WebRequest request, Expected body) throws Exception {
                var bytes = ((InputStream) request.getPayload()).readAllBytes();
                return request.getMessageId() + ":" + body.revision + ":" + new String(bytes, UTF_8);
            }
        });
        try (var ignored = fixture.getFluxzero()) {
            String json = "{\"revision\":2}";
            var request = WebRequest.post("/stream").contentType("application/json")
                    .body(new ByteArrayInputStream(json.getBytes(UTF_8))).build();
            fixture.whenWebRequest(request)
                    .expectWebResponse(r -> (request.getMessageId() + ":2:" + json).equals(r.getPayload()));
        }
    }

    @Test
    void aFailedStreamReadCannotExposeTheRemainderOnRetry() {
        var stream = new ByteArrayInputStream("abc{}".getBytes(UTF_8));
        var request = WebRequest.post("/stream").contentType("application/json").body(stream).build();
        var message = new DeserializingMessage(request, MessageType.WEBREQUEST, new JacksonSerializer());
        var policy = new WebBodyPolicy(BodyBinding.DEFAULT, 2);
        assertThrows(WebBodyTooLargeException.class, () -> policy.checkedRequest(message));
        assertThrows(WebBodyTooLargeException.class, () -> policy.read(message));
        assertEquals(2, stream.available());
    }

    @Test
    void streamLimitStopsAtFirstExcessByteWithoutConsumingDuringSelection() throws Exception {
        var method = Endpoint.class.getDeclaredMethod("change", Change.class);
        var stream = new ByteArrayInputStream(new byte[LIMIT + 100]);
        var request = WebRequest.post("/changes").contentType("application/json").payload(stream).build();
        var bind = new WebPayloadParameterResolver(true, true).resolveIfPossible(
                method.getParameters()[0], method.getAnnotation(HandlePost.class), request);
        assertEquals(LIMIT + 100, stream.available());
        assertThrows(WebBodyTooLargeException.class, () -> bind.apply(request));
        assertEquals(99, stream.available());
    }

    @Test
    void rawJsonSurvivesCopiesAndDoesNotChangeNormalArraySerialization() {
        var serializer = new JacksonSerializer();
        String json = " \n{\"label\":\"café ☕\"}\t";
        byte[] bytes = json.getBytes(UTF_8);
        var request = request(json).addMetadata("key", "value").withMessageId("new-id").toBuilder().build();
        assertEquals("application/json", request.getContentType());
        assertArrayEquals(bytes, request.serialize(serializer).getData().getValue());
        var custom = WebRequest.post("/changes").contentType("application/vnd.change+json").rawJson(bytes).build();
        assertEquals("application/vnd.change+json", custom.getContentType());
        assertArrayEquals(bytes, custom.serialize(serializer).getData().getValue());
        assertArrayEquals(serializer.serialize(bytes).getValue(),
                          request.toBuilder().payload(bytes).build().serialize(serializer).getData().getValue());
    }

    @Test
    void exactRequiresJsonAndSupportsStructuredMediaTypes() {
        var endpoint = new Endpoint();
        var fixture = TestFixture.create(endpoint);
        try (var ignored = fixture.getFluxzero()) {
            for (String type : List.of("text/plain", "application/x-www-form-urlencoded", "application/octet-stream")) {
                fixture.whenWebRequest(WebRequest.post("/changes").contentType(type).payload(VALID).build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
            }
            fixture.whenWebRequest(WebRequest.post("/changes").contentType("application/vnd.change+json; charset=UTF-8")
                    .payload(VALID).build()).expectWebResponse(r -> r.getStatus() == 200);
            assertEquals(List.of(new Change(new Expected(2), null, null, null)), endpoint.calls);
        }
    }
}
