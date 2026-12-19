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

package io.fluxzero.sdk.test;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An HTTP stub for an external service receives the request body as the service would: serialized bytes, without the
 * Java type, and therefore without that type's authorization requirements.
 */
class ExternalHttpStubPayloadTest {
    static final String EXTERNAL = "https://dns.example.invalid/zones/records";

    @Test
    void externalJsonDropsOnlyTheSendingTypesRoleRequirement() {
        for (boolean async : new boolean[]{false, true}) {
            var endpoint = new Object() {
                @HandlePost(EXTERNAL)
                String receive(WebRequest request, StubRecord body) {
                    return request.getContentType() + " " + body.name();
                }

                @HandlePost("/internal")
                String internal(DashboardDnsRequest body) {
                    throw new AssertionError("Internal payload authorization was skipped");
                }

                @HandlePost(EXTERNAL + "/protected")
                @RequiresAnyRole("dashboard")
                String protectedStub(StubRecord body) {
                    throw new AssertionError("Stub authorization was skipped");
                }
            };
            var payload = new DashboardDnsRequest("www.example.com");
            java.util.function.Supplier<TestFixture> create = () -> {
                var builder = DefaultFluxzero.builder().registerUserProvider(new OperatorProvider());
                return async ? TestFixture.createAsync(builder, endpoint) : TestFixture.create(builder, endpoint);
            };
            var fixture = create.get();
            try (var app = fixture.getFluxzero()) {
                for (String type : List.of("application/json", "application/json; charset=utf-8",
                                           "application/problem+json")) {
                    fixture.whenWebRequestByUser(OPERATOR.id(), WebRequest.post(EXTERNAL)
                                    .contentType(type).payload(payload).build())
                            .expectWebResult(r -> (type + " " + payload.name()).equals(r.getPayloadAs(String.class)));
                }
            }
            for (String url : List.of("/internal", EXTERNAL + "/protected")) {
                var denied = create.get();
                try (var app = denied.getFluxzero()) {
                    denied.whenWebRequestByUser(OPERATOR.id(), WebRequest.post(url).payload(payload).build())
                            .expectWebResponse(r -> r.getStatus() == 401);
                }
            }
        }
    }

    @Test
    void stubReceivesSerializedBodyWithoutTheRequestTypeOrItsAuthorization() {
        for (boolean async : new boolean[]{false, true}) {
            List<Received> received = new ArrayList<>();
            var builder = DefaultFluxzero.builder().registerUserProvider(new OperatorProvider());
            var fixture = async
                    ? TestFixture.createAsync(builder, new DnsWorkflow(), new DnsStub(received))
                    : TestFixture.create(builder, new DnsWorkflow(), new DnsStub(received));
            fixture.whenCommandByUser(OPERATOR.id(), new CreateDnsRecord("www.example.com"))
                    .expectResult(201)
                    .expectWebRequests(WebRequest.post(EXTERNAL).payload(
                            new DashboardDnsRequest("www.example.com")).build())
                    .expectNoErrors();
            assertEquals(1, received.size(), "async=" + async);
            Received request = received.getFirst();
            assertArrayEquals("{\"name\":\"www.example.com\"}".getBytes(StandardCharsets.UTF_8), request.payload());
            assertEquals("www.example.com", request.body().get("name").asText());
            assertEquals("www.example.com", request.record().name());
            assertNull(request.contentType());
        }
    }

    @Test
    void stubKeepsStringAndByteArrayBodiesAndHeaders() {
        for (boolean async : new boolean[]{false, true}) {
            List<Object> payloads = new ArrayList<>();
            List<String> contentTypes = new ArrayList<>();
            var stub = new Object() {
                @HandlePost(EXTERNAL)
                WebResponse handle(WebRequest request) {
                    payloads.add(request.getPayload());
                    contentTypes.add(request.getContentType());
                    return WebResponse.builder().status(204).build();
                }
            };
            var fixture = async ? TestFixture.createAsync(stub) : TestFixture.create(stub);
            fixture.whenApplying(fc -> {
                fc.webRequestGateway().sendAndWait(WebRequest.post(EXTERNAL).payload("text").build());
                fc.webRequestGateway().sendAndWait(WebRequest.post(EXTERNAL).payload(new byte[]{1, 2}).build());
                return fc.webRequestGateway().sendAndWait(WebRequest.post(EXTERNAL).contentType("application/json")
                                                                  .payload(new StubRecord("json")).build())
                        .getStatus();
            }).expectResult(204);
            assertEquals("text", async ? new String((byte[]) payloads.get(0), StandardCharsets.UTF_8)
                    : payloads.get(0));
            assertArrayEquals(new byte[]{1, 2}, (byte[]) payloads.get(1));
            assertEquals("json", ((JsonNode) payloads.get(2)).get("name").asText());
            assertEquals(List.of("text/plain", "application/octet-stream", "application/json"), contentTypes);
        }
    }

    @Test
    void anySchemeCountsAsExternal() {
        for (boolean async : new boolean[]{false, true}) {
            String url = "partner+api.v1://records.example.invalid/create";
            List<Object> payloads = new ArrayList<>();
            var stub = new Object() {
                @HandlePost("partner+api.v1://records.example.invalid/create")
                WebResponse handle(WebRequest request) {
                    payloads.add(request.getPayload());
                    return WebResponse.builder().status(204).build();
                }
            };
            var fixture = async ? TestFixture.createAsync(stub) : TestFixture.create(stub);
            fixture.whenApplying(fc -> fc.webRequestGateway().sendAndWait(
                            WebRequest.post(url).payload(new StubRecord("other")).build()).getStatus())
                    .expectResult(204);
            assertArrayEquals("{\"name\":\"other\"}".getBytes(StandardCharsets.UTF_8), (byte[]) payloads.getFirst());
        }
    }

    @Test
    void recognizesOnlyASchemeFollowedBySlashes() {
        for (String url : List.of("https://a.test", "HTTP://a.test", "ws://a.test", "wss://a.test/s",
                                  "git+ssh://a.test", "x-y.z://a")) {
            assertTrue(ExternalWebRequests.isAbsoluteUrl(url), url);
        }
        for (String url : List.of("/records", "/records?next=https://a.test", "records", "mailto:a@b.test",
                                  "1http://a.test", "://a.test", "ht tp://a.test", "")) {
            assertFalse(ExternalWebRequests.isAbsoluteUrl(url), url);
        }
    }

    @Test
    void applicationRoutesStillReceiveTheJavaPayload() {
        for (boolean async : new boolean[]{false, true}) {
            List<Object> payloads = new ArrayList<>();
            var endpoint = new Object() {
                @HandlePost("/records")
                WebResponse handle(WebRequest request) {
                    payloads.add(request.getPayload());
                    return WebResponse.builder().status(204).build();
                }
            };
            var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
            fixture.whenPost("/records", new StubRecord("local")).expectWebResult(r -> r.getStatus() == 204);
            assertEquals(new StubRecord("local"), payloads.getFirst());
        }
    }

    record CreateDnsRecord(String name) {
    }

    @RequiresAnyRole("dashboard")
    record DashboardDnsRequest(String name) {
    }

    record StubRecord(String name) {
    }

    record Received(byte[] payload, JsonNode body, StubRecord record, String contentType) {
    }

    @Consumer(name = "dns-workflow")
    static class DnsWorkflow {
        @HandleCommand
        int handle(CreateDnsRecord command) {
            return Fluxzero.get().webRequestGateway().sendAndWait(
                    WebRequest.post(EXTERNAL).payload(new DashboardDnsRequest(command.name())).build()).getStatus();
        }
    }

    @Consumer(name = "dns-provider-stub")
    static class DnsStub {
        private final List<Received> received;

        DnsStub(List<Received> received) {
            this.received = received;
        }

        @HandlePost(EXTERNAL)
        WebResponse handle(WebRequest request, JsonNode body, StubRecord record) {
            received.add(new Received((byte[]) request.getPayload(), body, record, request.getContentType()));
            return WebResponse.builder().status(201).build();
        }
    }

    static final Operator OPERATOR = new Operator("operator");

    record Operator(String id) implements User {
        @Override
        public String getName() {
            return id;
        }

        @Override
        public boolean hasRole(String role) {
            return false;
        }
    }

    static class OperatorProvider extends AbstractUserProvider {
        OperatorProvider() {
            super(Operator.class);
        }

        @Override
        public User getUserById(Object id) {
            return OPERATOR.id().equals(id) ? OPERATOR : null;
        }

        @Override
        public User getSystemUser() {
            return OPERATOR;
        }
    }
}
