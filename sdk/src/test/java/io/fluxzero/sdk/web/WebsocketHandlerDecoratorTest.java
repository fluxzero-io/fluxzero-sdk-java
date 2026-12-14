/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.web;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.DefaultHandlerFactory;
import io.fluxzero.sdk.tracking.handling.MessageParameterResolver;
import io.fluxzero.sdk.tracking.handling.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.common.Guarantee.NONE;
import static io.fluxzero.sdk.common.ClientUtils.setConsumerNamespace;
import static io.fluxzero.sdk.web.HttpRequestMethod.GET;
import static io.fluxzero.sdk.web.HttpRequestMethod.OPTIONS;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_HANDSHAKE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebsocketHandlerDecoratorTest {

    record Question(String text) implements Request<String> {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestLimitDoesNotCloseTheSessionOnALargerCorrelatedReply(boolean binaryReply) {
        var endpoint = new Object() {
            SocketSession session;
            CompletionStage<String> reply;

            @HandleSocketOpen("/limited")
            void open(SocketSession session) {
                this.session = session;
                reply = session.sendRequest(new Question("hello"), Duration.ofSeconds(10));
            }

            @HandleSocketMessage(value = "/limited", maxBodyBytes = 48)
            void incoming(String question) {
                throw new AssertionError("A reply must not reach the request handler");
            }
        };
        var fixture = TestFixture.create(endpoint);
        try (var ignored = fixture.getFluxzero()) {
            var sent = new AtomicReference<SocketRequest>();
            var metadata = Metadata.of(WebRequest.sessionIdKey, "session");
            fixture.whenWebRequest(WebRequest.builder().url("/limited").method(WS_OPEN).metadata(metadata).build())
                    .expectWebResponse(response -> {
                        if (response.getPayload() instanceof SocketRequest request) {
                            sent.set(request);
                            return true;
                        }
                        return false;
                    }).andThen();
            long requestId = sent.get().getRequestId();
            String result = "x".repeat(64);
            var session = (DefaultSocketSession) endpoint.session;
            var serializer = new JacksonSerializer();
            String mixed = "{\"requestId\":" + requestId
                           + ",\"result\":\"" + result + "\",\"request\":{}}";
            var wire = WebRequest.builder().url("/limited").method(WS_MESSAGE).metadata(metadata)
                    .rawJson(mixed.getBytes(java.nio.charset.StandardCharsets.UTF_8)).build().serialize(serializer);
            assertTrue(session.tryCompletePendingRequest(serializer.deserializeMessage(wire, MessageType.WEBREQUEST))
                               .isEmpty());
            // An unrecognized frame must not reach a custom decoder just because a call is pending.
            var binary = wire.withData(new Data<>(new byte[64], null, 0, "application/octet-stream"));
            var decoded = new AtomicBoolean();
            var unknown = new DeserializingMessage(binary, type -> {
                decoded.set(true);
                return SocketResponse.success(requestId, result);
            }, MessageType.WEBREQUEST, null, serializer);
            assertTrue(session.tryCompletePendingRequest(unknown).isEmpty());
            assertFalse(decoded.get());
            var typed = binary.withData(binary.getData().withType(SocketResponse.class.getName()));
            var unrelated = new DeserializingMessage(typed, type -> SocketResponse.success(
                    requestId + 1, result), MessageType.WEBREQUEST, null, serializer);
            assertTrue(session.tryCompletePendingRequest(unrelated).isEmpty());
            assertFalse(endpoint.reply.toCompletableFuture().isDone());
            if (binaryReply) {
                var response = new DeserializingMessage(typed, type -> SocketResponse.success(requestId, result),
                                                          MessageType.WEBREQUEST, null, serializer);
                session.tryCompletePendingRequest(response).orElseThrow().invoke();
            } else {
                fixture.whenWebRequest(WebRequest.builder().url("/limited").method(WS_MESSAGE).metadata(metadata)
                        .payload(SocketResponse.success(requestId, result)).build()).expectNoErrors();
            }
            assertTrue(endpoint.session.isOpen());
            assertEquals(result, endpoint.reply.toCompletableFuture().getNow(null));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyActiveSocketRoutesAtTheResolvedPathCanLimitAnEnvelope(boolean async) {
        var endpoint = new Object() {
            @HandleSocketOpen("/*")
            void open(SocketSession session) {}

            @HandleSocketMessage("/*")
            String handle(Question question) { return question.text(); }

            @HandleSocketMessage(value = "/limited", maxBodyBytes = 10, disabled = true)
            void disabled(Question question) { throw new AssertionError(); }
        };
        var mounted = new Object() {
            @Path String base = "/tenant";

            @HandleSocketMessage(value = "limited", maxBodyBytes = 10)
            void limited(Question question) { throw new AssertionError(); }
        };
        var fixture = async ? TestFixture.createAsync(endpoint, mounted) : TestFixture.create(endpoint, mounted);
        try (var app = fixture.getFluxzero()) {
            var metadata = Metadata.of(WebRequest.sessionIdKey, "session");
            fixture.whenWebRequest(WebRequest.builder().url("/limited").method(WS_OPEN).metadata(metadata).build())
                    .expectNoErrors().andThen();
            fixture.whenWebRequest(WebRequest.builder().url("/limited").method(WS_MESSAGE).metadata(metadata)
                            .rawJson("{\"requestId\":42,\"request\":{\"text\":\"hello\"}}").build())
                    .expectWebResponses(SocketResponse.success(42, "hello"));
        }
    }

    @Test
    void anotherControllerCannotDecodeAnOversizedFrameBeforeRouteSelection() {
        var serializer = new JacksonSerializer();
        var gateway = mock(ResultGateway.class);
        when(gateway.forNamespace("tenant")).thenReturn(gateway);
        var decorator = new WebsocketHandlerDecorator(gateway, serializer, mock(TaskScheduler.class));
        var otherController = decorator.lifecycleDecorator().wrap(handler(new ParameterEndpoint(), decorator));
        decorator.lifecycleDecorator().wrap(handler(new Object() {
            @Path String base = "/tenant";
            @HandleSocketMessage(value = "socket", maxBodyBytes = 32)
            void limited(String body) {}
        }, decorator));
        decorator.getOrCreateSocketSession(request("tenant"));
        var view = mock(Data.ByteArrayView.class);
        when(view.length()).thenReturn(33);
        decorator.lifecycleDecorator().wrap(handler(new Object() {
            @HandleSocketMessage(value = "/socket", maxBodyBytes = 32)
            void limited(String body) {}
        }, decorator));
        for (String url : List.of("/socket", "/tenant/socket")) {
            var metadata = WebRequest.builder().url(url).method(WS_MESSAGE)
                    .metadata(Metadata.of(WebRequest.sessionIdKey, "shared-session")).build().getMetadata();
            var wire = new SerializedMessage(new Data<byte[]>(view, null, 0, "unknown"), metadata, "frame", 0L);
            var frame = new DeserializingMessage(wire, t -> null, MessageType.WEBREQUEST, null, serializer);
            assertTrue(otherController.getInvoker(setConsumerNamespace(frame, "tenant")).isEmpty());
        }
        verify(view, never()).get();
    }

    @Test
    void automaticHandshakeFilterPreservesRawPathsAndOriginIndependentMatching() {
        var serializer = new JacksonSerializer();
        var handler = handler(new ParameterEndpoint(), new WebsocketHandlerDecorator(null, serializer, null));
        var filter = handler.getConsumerFilter();
        assertNotNull(filter);
        assertTrue(filter.routeRestricted());
        for (String url : List.of("/socket/a%2Fb", "/socket/a+b", "https://example.com/socket/a%252Fb",
                                   "https://[::1]:8443/socket/%E2%82%AC", "/elsewhere")) {
            var request = WebRequest.builder().method(WS_HANDSHAKE).url(url).build().serialize(serializer);
            boolean handled = handler.getInvoker(serializer.deserializeMessage(request, MessageType.WEBREQUEST))
                    .isPresent();
            assertEquals(!url.equals("/elsewhere"), handled);
            assertEquals(handled, filter.compile().test(request), url);
        }
        var legacy = WebRequest.builder().method(WS_HANDSHAKE).url("/elsewhere").build().serialize(serializer);
        assertFalse(filter.compile().test(legacy));
        legacy.setRoute(null);
        assertTrue(filter.compile().test(legacy), "legacy requests must remain eligible without a route");
        for (String method : List.of(GET, OPTIONS)) {
            var request = WebRequest.builder().method(method).url("/socket/a").build().serialize(serializer);
            assertTrue(handler.getInvoker(serializer.deserializeMessage(request, MessageType.WEBREQUEST)).isEmpty());
            assertFalse(filter.compile().test(request), "socket routes do not create automatic HTTP OPTIONS");
        }
    }

    @Test
    void customSocketDecoratorRetainsUnknownSelection() {
        var handler = handler(new ParameterEndpoint(), new WebsocketHandlerDecorator(null, null, null) {});
        assertNull(handler.getConsumerFilter());
    }

    @Test
    void consumerProjectionRetainsHandshakeWhenAnotherFactoryAlreadyRegisteredItsPath() {
        var serializer = new JacksonSerializer();
        var decorator = new WebsocketHandlerDecorator(null, serializer, null);
        var local = handler(new ParameterEndpoint(), decorator);
        var tracked = handler(new ParameterEndpoint(), decorator);
        var request = WebRequest.builder().method(WS_HANDSHAKE).url("/socket/a").build().serialize(serializer);
        assertTrue(local.getInvoker(serializer.deserializeMessage(request, MessageType.WEBREQUEST)).isPresent());
        assertTrue(tracked.getConsumerFilter().routeRestricted());
        assertTrue(tracked.getConsumerFilter().compile().test(request),
                   "the tracking projection must admit a handshake owned by the local handler factory");
    }

    private static Handler<DeserializingMessage> handler(Object target, WebsocketHandlerDecorator decorator) {
        return new DefaultHandlerFactory(MessageType.WEBREQUEST, decorator,
                List.of(new MessageParameterResolver(), new WebPayloadParameterResolver(false, false)),
                MethodInvocationValidator.noOp(), ignored -> null, null, false, new JacksonSerializer())
                .createHandler(target, HandlerFilter.ALWAYS_HANDLE, List.of()).orElseThrow();
    }

    @Test
    void lifecycleDecoratorsDoNotExposeReusableHandlerMethodThatCouldBypassSocketState() {
        DeserializingMessage message = new DeserializingMessage(new Message("payload"), MessageType.WEBREQUEST, null);
        Handler<DeserializingMessage> handler = HandlerInspector.createHandler(
                new SocketEndpoint(), List.of(new MessageParameterResolver()),
                HandlerConfiguration.<DeserializingMessage>builder().methodAnnotation(HandleWeb.class).build());

        assertNotNull(handler.getHandlerMethodOrNull(message));

        Handler<DeserializingMessage> wrapped =
                new WebsocketHandlerDecorator(null, null, null).lifecycleDecorator().wrap(handler);

        assertNull(wrapped.getHandlerMethodOrNull(message));
    }

    @Test
    void socketSessionResponsesUseRequestNamespace() {
        ResultGateway defaultGateway = mock(ResultGateway.class);
        ResultGateway tenantGateway = mock(ResultGateway.class);
        ResultGateway otherGateway = mock(ResultGateway.class);
        when(defaultGateway.forNamespace("tenant")).thenReturn(tenantGateway);
        when(defaultGateway.forNamespace("other")).thenReturn(otherGateway);
        WebsocketHandlerDecorator decorator = new WebsocketHandlerDecorator(
                defaultGateway, new JacksonSerializer(), mock(TaskScheduler.class));

        DefaultSocketSession tenantSession = decorator.getOrCreateSocketSession(request("tenant"));
        DefaultSocketSession otherSession = decorator.getOrCreateSocketSession(request("other"));
        tenantSession.sendMessage("hello", NONE);
        otherSession.sendMessage("hello", NONE);

        assertNotSame(tenantSession, otherSession);
        verify(tenantGateway).respond(eq("hello"), any(Metadata.class), any(), any(), eq(NONE));
        verify(otherGateway).respond(eq("hello"), any(Metadata.class), any(), any(), eq(NONE));
    }

    private static DeserializingMessage request(String namespace) {
        WebRequest request = WebRequest.builder().method(WS_OPEN).url("/socket")
                .metadata(Metadata.of("sessionId", "shared-session")).build();
        return setConsumerNamespace(new DeserializingMessage(
                request, MessageType.WEBREQUEST, new JacksonSerializer()), namespace);
    }

    private static class SocketEndpoint {
        @HandleSocketMessage("/socket")
        void onMessage() {
        }
    }

    private static class ParameterEndpoint {
        @HandleSocketMessage("/socket/{id}")
        void onMessage() {}
    }
}
