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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.SerializationException;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.publishing.GenericGateway;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An object payload with a JSON content type other than exactly {@code application/json} is serialized as JSON,
 * while every combination that already worked keeps its exact serialized form.
 */
class WebJsonContentTypeTest {
    private static final String URL = "https://api.example.test/records";
    private static final JacksonSerializer serializer = new JacksonSerializer();

    record Body(String name) {
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json; charset=utf-8", "application/json;charset=UTF-8",
            "application/json; charset=\"utf-8\"", "application/json; charset=utf8", "Application/JSON",
            "application/problem+json", "application/vnd.api+json; version=1",
            "application/merge-patch+json; charset=utf-8",
            "application/json; profile=\"x;charset=utf-16;y\"; charset=utf-8",
            "application/problem+json; profile=\"x\\\";charset=utf-16;y\""})
    void objectPayloadWithJsonContentTypeSerializesAsJson(String contentType) {
        for (Object payload : List.of(new Body("n"), Map.of("m", 1))) {
            Data<byte[]> expected = serializer.serialize(payload);
            assertSameData(expected, data(request(contentType, payload)));
            assertSameData(expected, data(response(contentType, payload)));
            assertEquals(contentType, request(contentType, payload).getContentType());
            assertEquals(List.of(contentType), response(contentType, payload).getHeaders("Content-Type"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json; charset=iso-8859-1", "application/json; charset=utf-16",
            "application/json; profile=\"x;charset=utf-8;y\"; charset=utf-16",
            "application/json; charset=utf-8; charset=utf-16",
            "text/plain", "application/xml", "text/json-ish"})
    void objectPayloadWithOtherContentTypeStillFails(String contentType) {
        assertThrows(SerializationException.class, () -> data(request(contentType, new Body("n"))));
        assertThrows(SerializationException.class, () -> data(response(contentType, new Body("n"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/json; charset=utf-8", "Application/JSON",
            "application/problem+json", "application/json; charset=iso-8859-1", "text/plain"})
    void textBytesAndEmptyPayloadsKeepTheirSerializedForm(String contentType) {
        for (Object payload : new Object[]{"{\"s\":1}", "{\"b\":1}".getBytes(UTF_8), null}) {
            Data<byte[]> expected = serializer.serialize(payload, contentType);
            assertSameData(expected, data(request(contentType, payload)));
            assertSameData(expected, data(response(contentType, payload)));
        }
    }

    @Test
    void exactJsonAndMissingContentTypeAreUnchanged() {
        Body payload = new Body("n");
        assertSameData(serializer.serialize(payload), data(request("application/json", payload)));
        assertSameData(serializer.serialize(payload), data(WebRequest.post(URL).payload(payload).build()));
        assertArrayEquals("\"{\\\"s\\\":1}\"".getBytes(UTF_8),
                          data(request("application/json", "{\"s\":1}")).getValue());
    }

    @Test
    void nativeClientSendsJsonBodyWithGivenContentType() {
        HttpClient httpClient = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> nativeResponse = mock(HttpResponse.class);
        when(nativeResponse.statusCode()).thenReturn(204);
        when(nativeResponse.body()).thenReturn(new byte[0]);
        when(nativeResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        when(httpClient.sendAsync(any(), anyByteArrayBodyHandler()))
                .thenReturn(CompletableFuture.completedFuture(nativeResponse));
        var gateway = new DefaultWebRequestGateway(mock(GenericGateway.class),
                                                   new NativeWebRequestClient(httpClient, serializer));

        gateway.sendAndWait(request("application/json; charset=utf-8", new Body("n")),
                            WebRequestSettings.builder().useNativeHttpClient(true).timeout(Duration.ofSeconds(5))
                                    .build());
        gateway.close();

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(captor.capture(), anyByteArrayBodyHandler());
        assertEquals(List.of("application/json; charset=utf-8"),
                     captor.getValue().headers().allValues("Content-Type"));
        assertArrayEquals("{\"name\":\"n\"}".getBytes(UTF_8), body(captor.getValue()));
    }

    @Test
    void fixtureSendsAndRespondsWithJsonContentTypeParameters() {
        for (boolean async : new boolean[]{false, true}) {
            Function<Object[], TestFixture> create = handlers -> async
                    ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
            create.apply(new Object[]{new App(), new Provider()})
                    .whenGet("/records/n")
                    .expectWebResult(response -> response.getStatus() == 200
                            && List.of("application/problem+json").equals(response.getHeaders("Content-Type"))
                            && new Body("provider n").equals(response.getPayloadAs(Body.class)))
                    .expectNoErrors();
        }
    }

    @Consumer(name = "json-content-type-app")
    static class App {
        @HandleGet("/records/{name}")
        WebResponse get(@PathParam("name") String name) {
            Body fromProvider = Fluxzero.get().webRequestGateway()
                    .sendAndWait(request("application/json; charset=utf-8", new Body(name)))
                    .getPayloadAs(Body.class);
            return response("application/problem+json", fromProvider);
        }
    }

    @Consumer(name = "json-content-type-provider")
    static class Provider {
        @HandlePost(URL)
        WebResponse post(Body body) {
            return response("application/json; charset=utf-8", new Body("provider " + body.name()));
        }
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse.BodyHandler<byte[]> anyByteArrayBodyHandler() {
        return any(HttpResponse.BodyHandler.class);
    }

    private static WebRequest request(String contentType, Object payload) {
        return WebRequest.post(URL).contentType(contentType).payload(payload).build();
    }

    private static WebResponse response(String contentType, Object payload) {
        return WebResponse.builder().status(200).contentType(contentType).payload(payload).build();
    }

    private static Data<byte[]> data(WebRequest request) {
        return request.serialize(serializer).getData();
    }

    private static Data<byte[]> data(WebResponse response) {
        SerializedMessage serialized = response.serialize(serializer);
        return serialized.getData();
    }

    private static void assertSameData(Data<byte[]> expected, Data<byte[]> actual) {
        assertEquals(expected.getType(), actual.getType());
        assertEquals(expected.getRevision(), actual.getRevision());
        assertEquals(expected.getFormat(), actual.getFormat());
        assertArrayEquals(expected.getValue(), actual.getValue());
    }

    private static byte[] body(HttpRequest request) {
        var result = new ByteArrayOutputStream();
        var done = new CompletableFuture<Void>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                result.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.join();
        return result.toByteArray();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/plain", "application/octet-stream", ""})
    void missingDtoBodyHasTheSameOutcomeInBothFixtureModes(String mediaType) {
        var handler = new Object() {
            @HandlePost("/items")
            String handle(Body body) {
                return body == null ? "missing" : body.name();
            }
        };
        var builder = WebRequest.post("/items");
        if (!mediaType.isEmpty()) {
            builder.contentType(mediaType);
        }
        var request = builder.build();
        var synchronous = new AtomicInteger();
        TestFixture.create(handler).whenWebRequest(request).expectWebResult(response -> {
            synchronous.set(response.getStatus());
            return response.getStatus() == 200 || response.getStatus() == 400;
        });
        TestFixture.createAsync(handler).whenWebRequest(request)
                .expectWebResult(response -> {
                    assertEquals(synchronous.get(), response.getStatus(), mediaType);
                    return true;
                });
    }
}
