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

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.fluxzero.sdk.web.BodyBinding.STRICT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class WebParameterTypeTest {
    private static final UserId ann = new UserId("ann"), bob = new UserId("bob");

    static class UserId extends Id<Object> {
        UserId(String id) {
            super(id);
        }
    }

    record Range<T>(T from, T to) {}

    record Attendance(String name, Set<UserId> present) {}

    abstract static class GenericEndpoint<I extends Id<?>> {
        Object received;

        @HandlePost("/generic")
        void generic(@QueryParam("id") List<I> ids) {
            received = ids;
        }
    }

    static class UserEndpoint extends GenericEndpoint<UserId> {}

    /** Keeps the arguments that the handlers received, so that tests can check the actual elements. */
    static class Endpoint {
        final List<Object> received = new ArrayList<>();

        private void receive(Object... arguments) {
            received.clear();
            received.addAll(Arrays.asList(arguments));
        }

        @HandlePost("/body/collections")
        void collections(@BodyParam("set") Set<UserId> set, @BodyParam("list") List<UserId> list,
                         @BodyParam("wildcard") List<? extends UserId> wildcard,
                         @BodyParam("iterable") Iterable<UserId> iterable) {
            receive(set, list, wildcard, iterable);
        }

        @HandlePost("/body/generics")
        void generics(@BodyParam("map") Map<UserId, Long> map, @BodyParam("range") Range<UserId> range,
                      @BodyParam("optional") Optional<UserId> optional, @BodyParam("nested") List<List<UserId>> nested,
                      @BodyParam("array") List<UserId>[] array) {
            receive(map, range, optional, nested, array);
        }

        @HandlePost("/body/plain")
        void plain(@BodyParam("text") String text, @BodyParam("number") Integer number, @BodyParam("id") UserId id,
                   @BodyParam("ids") UserId[] ids,
                   @BodyParam("attendance.present") List<String> texts, @BodyParam("attendance") Attendance attendance,
                   @BodyParam("node") JsonNode node) {
            receive(text, number, id, ids, texts, attendance, node);
        }

        @HandlePost(value = "/body/strict-field", bodyBinding = STRICT)
        void strictField(@BodyParam("name") String name) {
            receive(name);
        }

        @HandlePost("/body/object")
        void object(Attendance attendance) {
            receive(attendance);
        }

        @HandlePost(value = "/body/strict-object", bodyBinding = STRICT)
        void strictObject(Attendance attendance) {
            receive(attendance);
        }

        @HandlePost("/query")
        void query(@QueryParam("id") Set<UserId> set, @QueryParam("id") List<UserId> list,
                   @QueryParam("id") Iterable<UserId> iterable, @QueryParam("id") Optional<UserId> optional,
                   @QueryParam("id") UserId id, @QueryParam("id") List<String> texts) {
            receive(set, list, iterable, optional, id, texts);
        }

        @HandlePost("/query/untyped")
        @SuppressWarnings("rawtypes")
        void untyped(@QueryParam("id") UserId[] array, @QueryParam("id") List list) {
            receive(array, list);
        }

        @HandlePost("/numbers")
        void numbers(@QueryParam("number") List<Integer> number) {
            receive(number);
        }

        @HandlePost("/other/{id}")
        void other(@PathParam("id") List<UserId> path, @HeaderParam("X-Id") Set<UserId> header,
                   @CookieParam("id") List<UserId> cookie, @FormParam("id") Set<UserId> form) {
            receive(path, header, cookie, form);
        }

        @HandlePost("/arrays/{id}")
        void arrays(@PathParam("id") UserId[] path, @QueryParam("id") String[] texts,
                    @QueryParam("number") int[] numbers, @QueryParam("id") List<UserId>[] lists,
                    @HeaderParam("X-Id") UserId[] header,
                    @FormParam("id") UserId[] form, @QueryParam("bytes") byte[] bytes,
                    @QueryParam("bytes") char[] chars) {
            receive(path, texts, numbers, lists, header, form, bytes, chars);
        }

        @HandlePost("/multipart/text")
        void multipartText(@FormParam("id") UserId id, @FormParam("id") Set<UserId> ids,
                           @FormParam("id") UserId[] idArray, @FormParam("id") Optional<UserId> optional,
                           @FormParam("number") Integer number, @FormParam("number") List<Long> numbers,
                           @FormParam("id") WebFormPart[] parts) {
            receive(id, ids, idArray, optional, number, numbers, parts);
        }

        @HandlePost("/optionals")
        void optionals(@FormParam("id") Optional<List<UserId>> list, @FormParam("id") Optional<UserId[]> array) {
            receive(list, array.map(List::of));
        }

        @HandlePost("/form")
        void form(@FormParam("id") UserId id) {
            receive(id);
        }

        @HandlePost("/multipart")
        void multipart(@FormParam("file") List<WebFormPart> parts, @FormParam("file") Set<String> texts,
                       @FormParam("file") List<byte[]> bytes, @FormParam("file") List<InputStream> streams,
                       @FormParam("file") Optional<WebFormPart> optional) {
            receive(parts, texts, bytes, streams, optional);
        }
    }

    private final Endpoint endpoint = new Endpoint();

    private TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
    }

    private static WebRequest json(String path, String body) {
        return WebRequest.post(path).rawJson(body).build();
    }

    private List<Object> receive(TestFixture fixture, WebRequest request) {
        endpoint.received.clear();
        fixture.whenWebRequest(request).expectNoErrors()
                .expectWebResponse(r -> r.getStatus() < 300).andThen();
        return new ArrayList<>(endpoint.received);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bodyParametersKeepTheirTypeArguments(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            assertEquals(List.of(Set.of(ann, bob), List.of(ann, bob), List.of(ann, bob), List.of(ann)),
                         receive(fixture, json("/body/collections", """
                                 {"set": ["ann", "bob"], "list": ["ann", "bob"], "wildcard": ["ann", "bob"],
                                  "iterable": ["ann"]}""")));

            var generics = receive(fixture, json("/body/generics", """
                    {"map": {"ann": 3}, "range": {"from": "ann", "to": "bob"}, "optional": "ann",
                     "nested": [["ann"], ["bob"]], "array": [["ann"]]}"""));
            assertEquals(List.of(Map.of(ann, 3L), new Range<>(ann, bob), Optional.of(ann),
                                 List.of(List.of(ann), List.of(bob))), generics.subList(0, 4));
            assertArrayEquals(new Object[]{List.of(ann)}, (Object[]) generics.get(4));

            fixture.whenWebRequest(json("/body/collections", "{\"set\": [{\"unknown\": 1}]}"))
                    .expectError(ValidationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400
                                            && "The body parameter 'set' is invalid.".equals(r.getPayload()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentAndPlainBodyParametersAreUnchanged(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            for (String body : List.of("{}", "", "  ", "{\"set\": null, \"list\": null, \"wildcard\": null}")) {
                assertEquals(Arrays.asList(null, null, null, null),
                             receive(fixture, json("/body/collections", body)));
            }
            assertEquals(Arrays.asList(Set.of(), List.of(), List.of(), null), receive(fixture, json(
                    "/body/collections", "{\"set\": [], \"list\": [], \"wildcard\": []}")));

            var plain = receive(fixture, json("/body/plain", """
                    {"text": "hello", "number": 3, "id": "ann", "ids": ["ann", "bob"],
                     "attendance": {"name": "math", "present": ["bob"]}, "node": [1]}"""));
            assertEquals(List.of("hello", 3, ann), plain.subList(0, 3));
            assertArrayEquals(new UserId[]{ann, bob}, assertInstanceOf(UserId[].class, plain.get(3)));
            assertEquals(List.of(List.of("bob"), new Attendance("math", Set.of(bob))), plain.subList(4, 6));
            assertEquals("[1]", assertInstanceOf(JsonNode.class, plain.get(6)).toString());
            receive(fixture, json("/body/plain", "{}")).forEach(value -> assertNull(value));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void otherSourcesKeepTheirTypeArgumentsAndEveryValue(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            assertEquals(List.of(Set.of(ann), List.of(ann), List.of(ann), Optional.of(ann), ann, List.of("ann")),
                         receive(fixture, WebRequest.post("/query?id=ann").build()));
            assertEquals(List.of(Set.of(ann, bob), List.of(ann, bob), List.of(ann, bob), Optional.of(ann), ann,
                                 List.of("ann", "bob")),
                         receive(fixture, WebRequest.post("/query?id=ann&id=bob").build()));
            assertEquals(Arrays.asList(null, null, null, null, null, null),
                         receive(fixture, WebRequest.post("/query").build()));

            assertEquals(List.of(List.of(1, 2)),
                         receive(fixture, WebRequest.post("/numbers?number=1&number=2").build()));
            fixture.whenWebRequest(WebRequest.post("/numbers?number=1&number=two").build())
                    .expectError(ValidationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400
                                            && "The query parameter 'number' is invalid.".equals(r.getPayload()))
                    .andThen();

            assertEquals(List.of(List.of(ann), Set.of(ann, bob), List.of(bob), Set.of(ann, bob)),
                         receive(fixture, WebRequest.post("/other/ann").header("X-Id", "ann").header("X-Id", "bob")
                                 .header("Cookie", "id=bob").contentType("application/x-www-form-urlencoded")
                                 .body("id=ann&id=bob").build()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void typesWithoutKnownArgumentsAreConvertedByClass(boolean async) {
        var generic = new UserEndpoint();
        var fixture = fixture(async).registerHandlers(generic);
        try (var app = fixture.getFluxzero()) {
            var received = receive(fixture, WebRequest.post("/query/untyped?id=ann&id=bob").build());
            assertArrayEquals(new UserId[]{ann, bob}, assertInstanceOf(UserId[].class, received.getFirst()));
            assertEquals(List.of("ann", "bob"), received.get(1));

            receive(fixture, WebRequest.post("/generic?id=ann").build());
            assertEquals(List.of("ann"), generic.received);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipartParametersKeepTheirTypeArguments(boolean async) throws Exception {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            for (List<String> contents : List.of(List.of("one"), List.of("one", "two"))) {
                var body = new StringBuilder();
                contents.forEach(content -> body.append("""
                        --x\r
                        Content-Disposition: form-data; name="file"; filename="%1$s.txt"\r
                        \r
                        %1$s\r
                        """.formatted(content)));
                var received = receive(fixture, WebRequest.post("/multipart").body(body + "--x--\r\n")
                        .contentType("multipart/form-data; boundary=x").build());

                List<?> parts = (List<?>) received.get(0);
                List<?> bytes = (List<?>) received.get(2), streams = (List<?>) received.get(3);
                assertEquals(contents.size(), parts.size());
                assertEquals(Set.copyOf(contents), received.get(1));
                for (int i = 0; i < contents.size(); i++) {
                    String content = contents.get(i);
                    assertEquals(content + ".txt", assertInstanceOf(WebFormPart.class, parts.get(i)).getFileName());
                    assertEquals(content, new String(assertInstanceOf(byte[].class, bytes.get(i)), UTF_8));
                    assertEquals(content, new String(
                            assertInstanceOf(InputStream.class, streams.get(i)).readAllBytes(), UTF_8));
                }
                assertEquals(Optional.of(parts.getFirst()), received.get(4));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void arraysReceiveEveryValue(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            for (boolean several : new boolean[]{false, true}) {
                var received = receive(fixture, WebRequest
                        .post("/arrays/ann?id=ann&number=1&bytes=YW5u" + (several ? "&id=bob&number=2&bytes=Ym9i" : ""))
                        .header("X-Id", "ann").header("X-Id", several ? "bob" : "ann")
                        .contentType("application/x-www-form-urlencoded").body("id=ann" + (several ? "&id=bob" : ""))
                        .build());
                UserId[] ids = several ? new UserId[]{ann, bob} : new UserId[]{ann};
                assertArrayEquals(new UserId[]{ann}, (UserId[]) received.get(0));
                assertArrayEquals(several ? new String[]{"ann", "bob"} : new String[]{"ann"},
                                  (String[]) received.get(1));
                assertArrayEquals(several ? new int[]{1, 2} : new int[]{1}, (int[]) received.get(2));
                assertArrayEquals(Arrays.stream(ids).map(List::of).toArray(), (Object[]) received.get(3));
                assertArrayEquals(new UserId[]{ann, several ? bob : ann}, (UserId[]) received.get(4));
                assertArrayEquals(ids, (UserId[]) received.get(5));
                // Bytes and characters are one value.
                assertArrayEquals("ann".getBytes(UTF_8), (byte[]) received.get(6));
                assertArrayEquals("YW5u".toCharArray(), (char[]) received.get(7));
            }
            receive(fixture, WebRequest.post("/query/untyped").build()).forEach(value -> assertNull(value));
            fixture.whenWebRequest(WebRequest.post("/arrays/ann?number=1&number=two").build())
                    .expectError(ValidationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400
                                            && "The query parameter 'number' is invalid.".equals(r.getPayload()));
        }
    }

    private static WebRequest multipart(String path, String... fields) {
        var body = new StringBuilder();
        for (String field : fields) {
            String[] parts = field.split("=");
            body.append("--x\r\nContent-Disposition: form-data; name=\"").append(parts[0])
                    .append("\"\r\n\r\n").append(parts[1]).append("\r\n");
        }
        return WebRequest.post(path).contentType("multipart/form-data; boundary=x").body(body + "--x--\r\n").build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipartTextIsReadLikeAUrlEncodedForm(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            var received = receive(fixture, multipart("/multipart/text", "id=ann", "number=1", "id=bob", "number=2"));
            assertEquals(List.of(ann, Set.of(ann, bob)), received.subList(0, 2));
            assertArrayEquals(new UserId[]{ann, bob}, (UserId[]) received.get(2));
            assertEquals(List.of(Optional.of(ann), 1, List.of(1L, 2L)), received.subList(3, 6));
            assertEquals(List.of("ann", "bob"), Arrays.stream((WebFormPart[]) received.get(6))
                    .map(WebFormPart::asString).toList());

            for (WebRequest request : List.of(
                    multipart("/optionals", "id=ann", "id=bob"),
                    WebRequest.post("/optionals").contentType("application/x-www-form-urlencoded")
                            .body("id=ann&id=bob").build())) {
                assertEquals(List.of(Optional.of(List.of(ann, bob)), Optional.of(List.of(ann, bob))),
                             receive(fixture, request));
            }
            for (WebRequest request : List.of(
                    multipart("/body/object", "name=math", "present=ann", "present=bob"),
                    WebRequest.post("/body/object").contentType("application/x-www-form-urlencoded")
                            .body("name=math&present=ann&present=bob").build())) {
                assertEquals(List.of(new Attendance("math", Set.of(ann, bob))), receive(fixture, request));
            }

            fixture.whenWebRequest(multipart("/multipart/text", "number=one")).expectError(ValidationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400
                                            && "The form parameter 'number' is invalid.".equals(r.getPayload()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedFormsAreRefusedLikeMalformedJson(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            for (String path : List.of("/form", "/body/object")) {
                for (var form : Map.of("--x\r\nContent-Disposition: form-data; name=\"id\"",
                                       "multipart/form-data; boundary=x",
                                       "--x\r\nContent-Disposition: form-data; name=\"id\"\r\n\r\nann",
                                       "multipart/form-data; boundary=\"x\"",
                                       "id=%zz", "application/x-www-form-urlencoded").entrySet()) {
                    endpoint.received.clear();
                    fixture.whenWebRequest(WebRequest.post(path).contentType(form.getValue())
                                                   .body(form.getKey()).build())
                            .expectError(DeserializationException.class)
                            .expectWebResponse(r -> r.getStatus() == 400
                                                    && "The request could not be read. Please check its format."
                                                            .equals(r.getPayload())).andThen();
                    assertEquals(List.of(), endpoint.received);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedJsonIsRefusedLikeAnObjectBody(boolean async) {
        var fixture = fixture(async);
        try (var app = fixture.getFluxzero()) {
            for (String path : List.of("/body/object", "/body/strict-object", "/body/plain", "/body/strict-field",
                                       "/body/collections")) {
                for (String body : List.of("{\"name\":", "nope")) {
                    endpoint.received.clear();
                    fixture.whenWebRequest(json(path, body)).expectError(DeserializationException.class)
                            .expectWebResponse(r -> r.getStatus() == 400
                                                    && "The request could not be read. Please check its format."
                                                            .equals(r.getPayload())).andThen();
                    assertEquals(List.of(), endpoint.received);
                }
            }
            // Strict binding still refuses what an ordinary object body accepts.
            String trailing = "{\"name\": \"math\"} {}";
            assertEquals("math", ((Attendance) receive(fixture, json("/body/object", trailing)).getFirst()).name());
            fixture.whenWebRequest(json("/body/strict-object", trailing)).expectError(DeserializationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400);
        }
    }
}
