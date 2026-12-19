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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.test.When;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class WebInputFailureTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyJsonBodyBinding(boolean async) {
        var endpoint = new Object() {
            @HandlePost("/ordinary")
            String ordinary(Input input) {
                return input == null ? "absent" : "value";
            }

            @HandlePost(value = "/strict", strictBody = true)
            String strict(Input input) {
                return ordinary(input);
            }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            for (String type : List.of("application/json", "application/json; charset=utf-8", "application/problem+json")) {
                fixture.whenWebRequest(WebRequest.post("/ordinary").contentType(type)
                                               .rawJson(" \t\r\n").build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
                fixture.whenWebRequest(WebRequest.post("/ordinary").contentType(type).build())
                        .expectWebResponse(r -> r.getStatus() == 200 && "absent".equals(r.getPayload())).andThen();
                fixture.whenWebRequest(WebRequest.post("/ordinary").contentType(type).rawJson("").build())
                        .expectWebResponse(r -> r.getStatus() == 200 && "absent".equals(r.getPayload())).andThen();
                fixture.whenWebRequest(WebRequest.post("/strict").contentType(type).rawJson("").build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
                fixture.whenWebRequest(WebRequest.post("/strict").contentType(type).build())
                        .expectError(DeserializationException.class).expectWebResponse(r -> r.getStatus() == 400).andThen();
                fixture.whenWebRequest(WebRequest.post("/strict").contentType(type).rawJson("null").build())
                        .expectWebResponse(r -> r.getStatus() == 200 && "absent".equals(r.getPayload())).andThen();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void strictSocketBindingUsesTheDecoderBehindADelegatingSerializer(boolean inheritDefaults) {
        var jackson = new JacksonSerializer();
        var wrapper = (Serializer) Proxy.newProxyInstance(Serializer.class.getClassLoader(),
                new Class<?>[]{Serializer.class}, (proxy, method, args) -> inheritDefaults && method.isDefault()
                        ? InvocationHandler.invokeDefault(proxy, method, args) : method.invoke(jackson, args));
        var endpoint = new SocketEndpoint();
        var fixture = TestFixture.createAsync(DefaultFluxzero.builder().replaceSerializer(wrapper), endpoint);
        try (var ignored = fixture.getFluxzero()) {
            for (String json : List.of("{\"revision\":1,\"revision\":2}", "{\"revision\":2} {}")) {
                fixture.whenWebRequest(frame(json)).expectError(DeserializationException.class);
            }
            assertEquals(0, endpoint.calls.get());
            fixture.whenWebRequest(frame("{\"revision\":2}")).expectWebResponses(2L);
            assertEquals(1, endpoint.calls.get());
        }
    }

    private static WebRequest frame(String json) {
        return WebRequest.builder().method(HttpRequestMethod.WS_MESSAGE).url("/direct")
                .metadata(Metadata.of(WebRequest.sessionIdKey, "session"))
                .contentType("unknown").payload(json.getBytes(StandardCharsets.UTF_8)).build();
    }

    static class SocketEndpoint {
        final AtomicInteger calls = new AtomicInteger();

        @HandleSocketMessage(value = "/direct", strictBody = true)
        long handle(Revision body) {
            calls.incrementAndGet();
            return body.revision;
        }
    }

    static class Revision {
        public long revision;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void strictBodyRejectsAmbiguityAcrossChunks(boolean jsonHeader) {
        String body = jsonHeader ? "{\"count\":1} {}" : "{\"nested\":{\"x\":1,\"x\":2}}";
        var endpoint = new StrictEndpoint();
        var fixture = TestFixture.createAsync(endpoint);
        try (var app = fixture.getFluxzero()) {
            var request = jsonHeader ? request(body) : WebRequest.post("/typed").build();
            var handled = new CompletableFuture<Integer>();
            var monitor = app.client().getGatewayClient(MessageType.WEBRESPONSE).registerMonitor(
                    batch -> batch.forEach(response -> handled.complete(WebResponse.getStatusCode(response.getMetadata()))));
            try {
                fixture.whenApplying(fc -> {
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    var parts = new SerializedMessage[2];
                    for (int i = 0; i < 2; i++) {
                        var data = new Data<>(java.util.Arrays.copyOfRange(bytes, i == 0 ? 0 : 7,
                                                                          i == 0 ? 7 : bytes.length),
                                              byte[].class.getName(), 0,
                                              jsonHeader ? "application/octet-stream" : "application/json");
                        parts[i] = new SerializedMessage(data, request.getMetadata().with(
                                HasMetadata.FIRST_CHUNK, i == 0, HasMetadata.FINAL_CHUNK, i == 1,
                                HasMetadata.CHUNK_INDEX, i),
                                request.getMessageId(), request.getTimestamp().toEpochMilli());
                        parts[i].setSource("web-input-test");
                        parts[i].setRequestId(1);
                    }
                    fc.client().getGatewayClient(MessageType.WEBREQUEST).append(Guarantee.STORED, parts).join();
                    return handled.get(5, TimeUnit.SECONDS);
                }).expectResult(400);
                assertEquals(0, endpoint.invocations.get());
            } finally {
                monitor.cancel();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void strictEndpointRejectsAmbiguousJsonBeforeInvocation(boolean async) {
        var processed = new AtomicReference<CompletableFuture<Void>>();
        var builder = DefaultFluxzero.builder().configureDefaultConsumer(MessageType.WEBREQUEST,
                c -> c.toBuilder().awaitAsyncResults(true).batchInterceptor((consumer, tracker) -> batch -> {
                    consumer.accept(batch);
                    if (processed.get() != null && !batch.getMessages().isEmpty()) {
                        processed.get().complete(null);
                    }
                }).build());
        var endpoint = new StrictEndpoint();
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var app = fixture.getFluxzero()) {
            var responses = new ArrayList<Object>();
            for (String body : List.of("{\"count\":1,\"count\":2}", "{\"count\":1} {\"count\":2}",
                                       "{\"count\":1} true", "{\"count\":1,\"nested\":{\"x\":1,\"x\":2}}")) {
                responses.add(WebResponse.builder().status(400)
                        .payload("The request could not be read. Please check its format.").build());
                send(fixture, async, processed, body).expectOnlyWebResponses(responses.toArray());
                assertEquals(0, endpoint.invocations.get());
            }
            responses.add(WebResponse.builder().status(200).payload("accepted").build());
            send(fixture, async, processed, "{\"count\":1}  ").expectOnlyWebResponses(responses.toArray());
            assertEquals(1, endpoint.invocations.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryEndpointRetainsPermissiveJsonBinding(boolean async) {
        var endpoint = new Endpoint();
        var processed = new AtomicReference<CompletableFuture<Void>>();
        var builder = DefaultFluxzero.builder().configureDefaultConsumer(MessageType.WEBREQUEST,
                c -> c.toBuilder().awaitAsyncResults(true).batchInterceptor((consumer, tracker) -> batch -> {
                    consumer.accept(batch);
                    if (processed.get() != null && !batch.getMessages().isEmpty()) {
                        processed.get().complete(null);
                    }
                }).build());
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var app = fixture.getFluxzero()) {
            send(fixture, async, processed, "{\"count\":1,\"count\":2} {\"count\":3}")
                    .expectNoErrors().expectWebResponse(r -> r.getStatus() == 200);
            assertEquals(1, endpoint.invocations.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void malformedTypedInputReturnsBadRequestWithoutInvokingEndpoint(boolean async, boolean explicitUserProvider) {
        var processed = new AtomicReference<CompletableFuture<Void>>();
        var mappedResult = new AtomicReference<Object>();
        var builder = DefaultFluxzero.builder().replaceWebResponseMapper((result, metadata) -> {
            mappedResult.set(result);
            return new DefaultWebResponseMapper().map(result, metadata);
        }).configureDefaultConsumer(MessageType.WEBREQUEST,
                c -> c.toBuilder().awaitAsyncResults(true).batchInterceptor((consumer, tracker) -> batch -> {
                    var completion = processed.get();
                    consumer.accept(batch);
                    if (completion != null && !batch.getMessages().isEmpty()) {
                        completion.complete(null);
                    }
                }).build());
        if (explicitUserProvider) {
            builder.registerUserProvider(new FixedUserProvider(new MockUser()));
        }
        var endpoint = new Endpoint();
        var fixture = async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
        try (var app = fixture.getFluxzero()) {
            send(fixture, async, processed, "{\"date\":\"2026-01-20\",\"count\":1}")
                    .expectWebResponse(response -> response.getStatus() == 200 && "accepted".equals(response.getPayload()))
                    .expectNoErrors();
            assertEquals(1, endpoint.invocations.get());
            var responses = new ArrayList<Object>();
            responses.add(WebResponse.builder().status(200).payload("accepted").build());
            for (String body : List.of("{", " \t\r\n", "{\"date\":\"102026-01-20\",\"count\":1}",
                                       "{\"date\":\"2026-01-20\",\"count\":\"invalid\"}")) {
                responses.add(WebResponse.builder().status(400)
                                      .payload("The request could not be read. Please check its format.").build());
                send(fixture, async, processed, body).expectOnlyWebResponses(responses.toArray());
                assertInstanceOf(DeserializationException.class, mappedResult.get());
                assertEquals(1, endpoint.invocations.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unrelatedHandlerFailureRemainsInternalServerError(boolean async) {
        var endpoint = new Object() {
            @HandleGet("/failure")
            void fail() { throw new IllegalArgumentException("internal detail"); }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            fixture.whenGet("/failure").expectError(IllegalArgumentException.class)
                    .expectWebResponse(r -> r.getStatus() == 500 && "An unexpected error occurred.".equals(r.getPayload()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidFormValueReturnsBadRequest(boolean async) {
        var endpoint = new Endpoint();
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        try (var app = fixture.getFluxzero()) {
            fixture.whenWebRequest(WebRequest.post("/typed").contentType("application/x-www-form-urlencoded")
                                           .payload("date=invalid&count=1").build())
                    .expectError(DeserializationException.class)
                    .expectWebResponse(r -> r.getStatus() == 400
                            && "The request could not be read. Please check its format.".equals(r.getPayload()));
            assertEquals(0, endpoint.invocations.get());
        }
    }

    private static Then<?> send(When phase,
                                                      boolean async, AtomicReference<CompletableFuture<Void>> processed, String body) {
        if (!async) {
            return phase.whenWebRequest(request(body));
        }
        // Match the proxy wire envelope: raw JSON bytes have no Java payload type.
        return phase.whenApplying(fc -> {
            var request = request(body);
            var wire = new SerializedMessage(new Data<>(body.getBytes(StandardCharsets.UTF_8),
                                                        null, 0, "application/json"),
                                             request.getMetadata(), request.getMessageId(), request.getTimestamp().toEpochMilli());
            wire.setSource("web-input-test");
            wire.setRequestId(1);
            var completion = new CompletableFuture<Void>();
            processed.set(completion);
            fc.client().getGatewayClient(MessageType.WEBREQUEST).append(Guarantee.STORED, wire).join();
            completion.get(5, TimeUnit.SECONDS);
            return null;
        });
    }

    private static WebRequest request(String body) {
        return WebRequest.builder().method(HttpRequestMethod.POST).url("/typed")
                .header("Content-Type", "application/json").payload(body.getBytes(StandardCharsets.UTF_8))
                .build();
    }

    record Input(LocalDate date, int count) {}

    static class StrictEndpoint extends Endpoint {
        @Override
        @HandlePost(value = "/typed", strictBody = true)
        String handle(Input input) {
            return super.handle(input);
        }
    }

    static class Endpoint {
        final AtomicInteger invocations = new AtomicInteger();

        @HandlePost("/typed")
        String handle(Input input) {
            invocations.incrementAndGet();
            return "accepted";
        }
    }
}
