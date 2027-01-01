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

import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.web.SocketEndpointIsolationTest.OpeningUserProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.common.MessageType.WEBRESPONSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A client can send a request as soon as its connection is open. The handler of that request may then be selected
 * before any handler used the session of the connection.
 */
class EarlySocketRequestTest {
    private final BlockingQueue<Object> responses = new LinkedBlockingQueue<>();

    /** The defaults version decides how frames are tracked. Without a version they are handled synchronously. */
    static Stream<Arguments> endpoints() {
        return Stream.of(null, "2026.05.21", "2026.08.01").flatMap(version -> Stream.of(
                Arguments.of(version, Endpoint.class, " user-echo"),
                Arguments.of(version, WithoutOpen.class, ""),
                Arguments.of(version, Ordinary.class, " user-echo"),
                Arguments.of(version, Protected.class, " user-echo")));
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void firstRequestIsAnswered(String version, Class<?> endpoint, String user) throws Exception {
        try (Fluxzero app = start(version, endpoint)) {
            assertEquals(SocketResponse.success(1, new TextNode("hi" + user)),
                         answer(app, version, frame(WS_OPEN, null), request(1, "hi")));
        }
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void failureOfTheFirstRequestIsAnsweredAndKeepsTheConnection(String version, Class<?> endpoint, String user)
            throws Exception {
        try (Fluxzero app = start(version, endpoint)) {
            assertEquals(SocketResponse.error(1, "Bad request"),
                         answer(app, version, frame(WS_OPEN, null), request(1, "bad")));
            // the next response would be the close of the connection
            assertEquals(SocketResponse.success(2, new TextNode("hi" + user)), answer(app, version, request(2, "hi")));
            assertTrue(responses.isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void firstMessageWithoutRequestIdIsHandledAsMessage(String version, Class<?> endpoint, String user)
            throws Exception {
        try (Fluxzero app = start(version, endpoint)) {
            assertEquals("hi" + user,
                         answer(app, version, frame(WS_OPEN, null), frame(WS_MESSAGE, new Text("hi"))));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"2026.05.21", "2026.08.01"})
    void handlerOfAConnectionWithoutSessionGetsTheEnvelope(String version) throws Exception {
        try (Fluxzero app = start(version, WithoutSession.class)) {
            assertEquals("request 1", answer(app, version, frame(WS_OPEN, null), request(1, "hi")));
        }
    }

    @Test
    void refusalDependsOnTheUserThatOpenedTheConnection() throws Exception {
        for (Object endpoint : List.of(ForUsers.class, new ForUsersAt("/echo"))) {
            try (Fluxzero app = startWithEarlySelection(endpoint)) {
                assertEquals(SocketResponse.success(1, new TextNode("hi")),
                             answer(app, "2026.08.01", frame(WS_OPEN, null), request(1, "hi")));
            }
        }
        try (Fluxzero app = startWithEarlySelection(ForSystem.class)) {
            assertEquals("closed", answer(app, "2026.08.01", frame(WS_OPEN, null), request(1, "hi"),
                                          frame(WS_CLOSE, "1000")));
        }
    }

    @Test
    void refusalIsReconsideredIfTheConnectionWasOpenedDuringTheSelection() throws Exception {
        Listener listener = new Listener(new CountDownLatch(1));
        // the first handler uses the connection while the second one is being selected
        try (Fluxzero app = startWithEarlySelection(
                () -> assertTrue(listener.handled().await(5, TimeUnit.SECONDS)), listener, ForUsers.class)) {
            assertEquals("hi", answer(app, "2026.08.01", frame(WS_OPEN, null), frame(WS_MESSAGE, new Text("hi"))));
        }
    }

    private Fluxzero startWithEarlySelection(Object endpoint) {
        return startWithEarlySelection(() -> { }, endpoint);
    }

    /** The last handler of the first message is always being selected before the opening of the connection is handled. */
    private Fluxzero startWithEarlySelection(Executable duringSelection, Object... endpoints) {
        CountDownLatch selecting = new CountDownLatch(1);
        AtomicInteger lookups = new AtomicInteger();
        return start(DefaultFluxzero.builder().registerUserProvider(new OpeningUserProvider() {
            @Override
            public User fromMessage(HasMessage message) {
                if (WS_MESSAGE.equals(message.getMetadata().get(WebRequest.methodKey))
                    && lookups.incrementAndGet() == endpoints.length) {
                    selecting.countDown();
                    assertDoesNotThrow(duringSelection);
                }
                return super.fromMessage(message);
            }
        }).addHandlerInterceptor((next, invoker) -> message -> {
            if (WS_OPEN.equals(WebRequest.getMethod(message.getMetadata()))) {
                assertDoesNotThrow(() -> assertTrue(selecting.await(5, TimeUnit.SECONDS)));
            }
            return next.apply(message);
        }, WEBREQUEST), "2026.08.01", endpoints);
    }

    private Object answer(Fluxzero app, String version, WebRequest... frames) throws Exception {
        if (version != null) {
            // sent together, so that the consumer gets the frames in the same batch
            app.webRequestGateway().sendAndForget(Guarantee.STORED, frames).get();
            return responses.poll(5, TimeUnit.SECONDS);
        }
        for (WebRequest frame : List.of(frames).subList(0, frames.length - 1)) {
            app.webRequestGateway().sendAndForget(Guarantee.STORED, frame).get();
        }
        return app.webRequestGateway().send(frames[frames.length - 1]).get().getPayload();
    }

    private Fluxzero start(String version, Class<?> endpoint) {
        return start(DefaultFluxzero.builder().registerUserProvider(new OpeningUserProvider()), version, endpoint);
    }

    private Fluxzero start(FluxzeroBuilder builder, String version, Object... endpoints) {
        builder = builder.addDispatchInterceptor(new ConnectionSegment(), WEBREQUEST)
                .addDispatchInterceptor((message, messageType, topic) -> {
                    if (message.getPayload() != null) {
                        responses.add(message.getPayload());
                    }
                    return message;
                }, WEBRESPONSE);
        return (version == null ? TestFixture.create(builder, endpoints)
                : TestFixture.createAsync(builder.replacePropertySource(source -> new SimplePropertySource(
                Map.of(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version)).andThen(source)), endpoints))
                .getFluxzero();
    }

    private static WebRequest request(long requestId, String text) {
        return frame(WS_MESSAGE, new RequestFrame(requestId, new Text(text)));
    }

    private static WebRequest frame(String method, Object payload) {
        return WebRequest.builder().method(method).url("/echo").metadata(Metadata.of("sessionId", "session"))
                .payload(payload).build();
    }

    /** Like the proxy, which gives all frames of a connection the same segment to keep them in order. */
    static class ConnectionSegment implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return message;
        }

        @Override
        public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                         MessageType messageType, String topic) {
            serialized.setSegment(1);
            return serialized;
        }
    }

    record RequestFrame(long requestId, Object request) {
    }

    record Text(String text) {
        String echo() {
            if ("bad".equals(text)) {
                throw new IllegalCommandException("Bad request");
            }
            return text;
        }
    }

    @SocketEndpoint
    @Path("/echo")
    static class Endpoint {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        String echo(Text text, User user) {
            return text.echo() + " " + ((SocketEndpointIsolationTest.NamedUser) user).id();
        }
    }

    @SocketEndpoint
    @Path("/echo")
    static class WithoutOpen {
        @HandleSocketMessage
        String echo(Text text) {
            return text.echo();
        }
    }

    @Path("/echo")
    static class Ordinary {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        String echo(Text text, User user) {
            return text.echo() + " " + ((SocketEndpointIsolationTest.NamedUser) user).id();
        }
    }

    @Path("/echo")
    static class Protected {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @RequiresUser
        @HandleSocketMessage
        String echo(Text text, User user) {
            return text.echo() + " " + ((SocketEndpointIsolationTest.NamedUser) user).id();
        }
    }

    @Path("/echo")
    static class ForUsers {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @RequiresAnyRole(value = "user", throwIfUnauthorized = false)
        @HandleSocketMessage
        String echo(Text text) {
            return text.echo();
        }
    }

    @Path("/echo")
    record Listener(CountDownLatch handled) {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        void handle(Text text) {
            handled.countDown();
        }
    }

    record ForUsersAt(@Path String path) {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @RequiresAnyRole(value = "user", throwIfUnauthorized = false)
        @HandleSocketMessage
        String echo(Text text) {
            return text.echo();
        }
    }

    @Path("/echo")
    static class ForSystem {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @RequiresAnyRole(value = "system", throwIfUnauthorized = false)
        @HandleSocketMessage
        String echo(Text text) {
            return text.echo();
        }

        @HandleSocketClose
        void close(SocketSession session) {
            session.sendMessage("closed");
        }
    }

    @Path("/echo")
    static class WithoutSession {
        @HandleSocketOpen("/other")
        void openOther(SocketSession session) {
        }

        @HandleSocketMessage
        String handle(RequestFrame frame) {
            return "request " + frame.requestId();
        }
    }
}
