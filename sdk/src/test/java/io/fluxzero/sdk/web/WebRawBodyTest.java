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
 */

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WebRawBodyTest {
    private static final List<String> PATHS = List.of(
            "/string", "/bytes", "/stream", "/request-string", "/request-bytes",
            "/limited-string", "/limited-bytes", "/limited-stream", "/strict-string");
    private static final List<String> BODIES = List.of(
            "{ \"a\" : 1 }", " \n{\"label\":\"caf\\u00e9 é ☕\",\"n\":1.0,\"n\":2e0}\t", "[1, 2]",
            "\"hello\"", "\"AQI=\"", "12.50", "true", "null");

    private final JacksonSerializer serializer = new JacksonSerializer();

    static class Endpoint {
        @HandlePost("/string") String string(String body) { return got(body); }
        @HandlePost("/bytes") String bytes(byte[] body) { return got(text(body)); }
        @HandlePost("/stream") String stream(InputStream body) throws Exception {
            return got(body == null ? null : text(body.readAllBytes()));
        }
        @HandlePost("/request-string") String requestString(WebRequest r) { return got(r.getPayloadAs(String.class)); }
        @HandlePost("/request-bytes") String requestBytes(WebRequest r) { return got(text(r.getPayloadAs(byte[].class))); }
        @HandlePost(value = "/limited-string", maxBodyBytes = 1000) String limitedString(String body) { return got(body); }
        @HandlePost(value = "/limited-bytes", maxBodyBytes = 1000) String limitedBytes(byte[] body) { return got(text(body)); }
        @HandlePost(value = "/limited-stream", maxBodyBytes = 1000) String limitedStream(InputStream body) throws Exception {
            return stream(body);
        }
        @HandlePost(value = "/strict-string", strictBody = true) String strict(String body) { return got(body); }
        @HandlePost("/node") String node(JsonNode body) { return got(body.path("a").asText()); }

        private static String got(String body) { return "<" + body + ">"; }
        private static String text(byte[] bytes) { return bytes == null ? null : new String(bytes, UTF_8); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rawParametersReceiveRawJsonAsSent(boolean async) {
        var fixture = fixture(async);
        try (var ignored = fixture.getFluxzero()) {
            for (String contentType : List.of("application/json", "application/json; charset=utf-8", "application/problem+json")) {
                for (String body : List.of(BODIES.get(1), "\"hello\"")) {
                    for (String path : PATHS) {
                        expect(fixture, WebRequest.post(path).contentType(contentType).rawJson(body).build(), body);
                    }
                }
            }
            expect(fixture, WebRequest.post("/node").rawJson("{ \"a\" : 1 }").build(), "1");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rawParametersReceiveOrdinaryPayloads(boolean async) {
        String text = "{ \"a\" : 1 }";
        var fixture = fixture(async);
        try (var ignored = fixture.getFluxzero()) {
            // A byte limit needs the original input, so it is covered with rawJson above.
            for (String path : PATHS.stream().filter(path -> !path.contains("limited")).toList()) {
                expect(fixture, WebRequest.post(path).payload(text).build(), text);
                expect(fixture, WebRequest.post(path).contentType("application/json").payload(text).build(), text);
                expect(fixture, WebRequest.post(path).contentType("application/json").payload(text.getBytes(UTF_8)).build(), text);
                expect(fixture, WebRequest.post(path).payload(Map.of("a", 1)).build(), "{\"a\":1}");
            }
        }
    }

    @Test
    void untypedWireBodiesAreExact() throws Exception {
        for (String body : BODIES) {
            for (DeserializingMessage message : List.of(
                    received(body, HttpRequestMethod.POST),
                    received(body, HttpRequestMethod.POST).withMetadata(metadata(HttpRequestMethod.POST).with("k", "v")))) {
                assertExact(body, message);
                WebRequest request = (WebRequest) message.toMessage();
                assertEquals(body, request.getPayloadAs(String.class));
                assertArrayEquals(body.getBytes(UTF_8), request.getPayloadAs(byte[].class));
                assertEquals(body, request.addMetadata("k", "v").withMessageId("other").getPayloadAs(String.class));
                assertEquals(body, request.toBuilder().header("X-Other", "1").build().getPayloadAs(String.class));
            }
        }
    }

    @Test
    void malformedJsonStillReachesRawParameters() throws Exception {
        assertExact("{", received("{", HttpRequestMethod.POST));
    }

    @Test
    void emptyJsonBodyIsNull() {
        var message = received("", HttpRequestMethod.POST);
        assertNull(message.getPayloadAs(String.class));
        assertNull(message.getPayloadAs(byte[].class));
        assertNull(message.getPayloadAs(InputStream.class));
        assertNull(message.toMessage().getPayloadAs(String.class));
        assertNull(message.toMessage().getPayloadAs(byte[].class));
    }

    @Test
    void wrappedRestoredPayloadIsNotReadFromItsSource() {
        class Wrapper extends DeserializingMessage {
            Wrapper(DeserializingMessage input) { super(input); }
        }
        var restored = new Wrapper(received("{ \"a\" : 1 }", HttpRequestMethod.POST).withRestoredPayload(Map.of("b", 2)));
        for (var message : List.of(restored, restored.withMetadata(restored.getMetadata().with("k", "v")))) {
            assertEquals("{\"b\":2}", message.getPayloadAs(String.class));
            assertEquals("{\"b\":2}", message.toMessage().getPayloadAs(String.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyRawJsonIsNullInFixtures(boolean async) {
        var fixture = fixture(async);
        try (var ignored = fixture.getFluxzero()) {
            for (String path : List.of("/string", "/bytes", "/stream", "/request-string", "/request-bytes")) {
                expect(fixture, WebRequest.post(path).rawJson("").build(), null);
            }
        }
    }

    @Test
    void payloadEditedInPlaceReplacesTheReceivedBody() {
        var message = received("{ \"a\" : 1, \"secret\" : 2 }", HttpRequestMethod.POST);
        ObjectNode payload = message.getPayload();
        payload.remove("secret");
        var edited = message.withPayload(payload);
        assertEquals("{\"a\":1}", edited.getPayloadAs(String.class));
        assertEquals("{\"a\":1}", edited.toMessage().getPayloadAs(String.class));
        assertEquals(message.getMessageId(), edited.getMessageId());
        assertEquals(message.getTimestamp(), edited.getTimestamp());
    }

    @Test
    void replacedPayloadIsNotHiddenByTheReceivedBody() {
        var message = received("{ \"a\" : 1 }", HttpRequestMethod.POST);
        Map<String, Integer> replacement = Map.of("b", 2);
        assertEquals("{\"b\":2}", message.withPayload(replacement).getPayloadAs(String.class));
        assertEquals("{\"b\":2}", message.withRestoredPayload(replacement).getPayloadAs(String.class));
        assertEquals("{\"b\":2}", message.withRestoredPayload(replacement).toMessage().getPayloadAs(String.class));
        assertEquals("{\"b\":2}", message.toMessage().withPayload(replacement).getPayloadAs(String.class));
    }

    @Test
    void receivedBodyIsNotPartOfRequestEquality() {
        var first = received("{ \"a\" : 1 }", HttpRequestMethod.POST).toMessage();
        var second = received("{\"a\":1}", HttpRequestMethod.POST).toMessage();
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertEquals(serializer.serialize(first), serializer.serialize(second));
        assertNotEquals((String) first.getPayloadAs(String.class), second.getPayloadAs(String.class));
    }

    @Test
    void socketAndOtherMessagesKeepDecodingJsonStrings() {
        assertEquals("hello", received("\"hello\"", HttpRequestMethod.WS_MESSAGE).getPayloadAs(String.class));
        assertEquals("hello", ((WebRequest) received("\"hello\"", HttpRequestMethod.WS_MESSAGE).toMessage())
                .getPayload().toString().replace("\"", ""));
        var command = serializer.deserializeMessage(wire("\"hello\"", Metadata.empty()), MessageType.COMMAND);
        assertEquals("hello", command.getPayloadAs(String.class));
    }

    private static void assertExact(String body, DeserializingMessage message) throws Exception {
        assertEquals(body, message.getPayloadAs(String.class));
        assertArrayEquals(body.getBytes(UTF_8), message.getPayloadAs(byte[].class));
        for (int i = 0; i < 2; i++) {
            InputStream stream = message.getPayloadAs(InputStream.class);
            assertArrayEquals(body.getBytes(UTF_8), stream.readAllBytes());
        }
    }

    private DeserializingMessage received(String body, String method) {
        return serializer.deserializeMessage(wire(body, metadata(method)), MessageType.WEBREQUEST);
    }

    /** The proxy sends the original bytes with the content type as format and without a Java type. */
    private static SerializedMessage wire(String body, Metadata metadata) {
        return new SerializedMessage(new Data<>(body.getBytes(UTF_8), null, 0, "application/json"), metadata, "id", 0L);
    }

    private static Metadata metadata(String method) {
        return WebRequest.builder().url("/raw").method(method).contentType("application/json").build().getMetadata();
    }

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync(new Endpoint()) : TestFixture.create(new Endpoint());
    }

    private static void expect(TestFixture fixture, WebRequest request, String body) {
        fixture.whenWebRequest(request).expectNoErrors().expectWebResponse(response -> {
            assertEquals("<" + body + ">", response.getPayloadAs(String.class),
                         () -> request.getPath() + " " + request.getContentType());
            return true;
        }).andThen();
    }
}
