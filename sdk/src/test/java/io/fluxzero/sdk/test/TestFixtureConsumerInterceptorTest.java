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

package io.fluxzero.sdk.test;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The handler and dispatch interceptors of a handler's consumer apply in both fixture modes.
 */
class TestFixtureConsumerInterceptorTest {
    private static final List<String> CALLS = new CopyOnWriteArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumerHandlerInterceptorWrapsHandling(boolean async) {
        CALLS.clear();
        fixture(async, new TimedHandler())
                .whenEvent(new Ping("a"))
                .expectThat(fc -> assertEquals(List.of("before:Ping", "handled:a", "after:Ping"), CALLS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumerDispatchInterceptorAppliesToMessagesThatTheHandlerPublishes(boolean async) {
        fixture(async, new RelayHandler())
                .whenCommand(new Relay("a"))
                .expectEvents(Relayed.class)
                .expectThat(fc -> assertEquals("relay", consumerMetadata(fc, Relayed.class)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerInAnotherConsumerDoesNotInheritTheDispatchInterceptorsOfItsCaller(boolean async) {
        fixture(async, new RelayHandler(), new ForwardHandler())
                .whenCommand(new Relay("a"))
                .expectEvents(Relayed.class, Forwarded.class)
                .expectThat(fc -> {
                    assertEquals("relay", consumerMetadata(fc, Relayed.class));
                    assertNull(consumerMetadata(fc, Forwarded.class));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlerOutsideTheConsumerIsNotIntercepted(boolean async) {
        CALLS.clear();
        fixture(async, new TimedHandler(), new PlainHandler())
                .whenEvent(new Pong("b"))
                .expectThat(fc -> assertEquals(List.of("plain:b"), CALLS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localHandlerGetsNoConsumerInterceptors(boolean async) {
        CALLS.clear();
        fixture(async, new LocalTimedHandler())
                .whenEvent(new Ping("c"))
                .expectThat(fc -> assertEquals(List.of("local:c"), CALLS));
    }

    private static String consumerMetadata(Fluxzero fluxzero, Class<?> eventType) {
        return fluxzero.client().getTrackingClient(MessageType.EVENT).readFromIndex(0, 100).stream()
                .filter(e -> e.getData().getType().equals(eventType.getName()))
                .findFirst().orElseThrow().getMetadata().get("consumer");
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    record Ping(String id) {
    }

    record Pong(String id) {
    }

    record Relay(String id) {
    }

    record Relayed(String id) {
    }

    record Forward(String id) {
    }

    record Forwarded(String id) {
    }

    public static class Timing implements HandlerInterceptor {
        @Override
        public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> next,
                                                                        HandlerInvoker invoker) {
            return message -> {
                CALLS.add("before:" + message.getPayloadClass().getSimpleName());
                try {
                    return next.apply(message);
                } finally {
                    CALLS.add("after:" + message.getPayloadClass().getSimpleName());
                }
            };
        }
    }

    public static class MarkConsumer implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return messageType == MessageType.EVENT ? message.addMetadata("consumer", "relay") : message;
        }
    }

    @Consumer(name = "timed", handlerInterceptors = Timing.class)
    static class TimedHandler {
        @HandleEvent
        void handle(Ping ping) {
            CALLS.add("handled:" + ping.id());
        }
    }

    static class PlainHandler {
        @HandleEvent
        void handle(Pong pong) {
            CALLS.add("plain:" + pong.id());
        }
    }

    @LocalHandler
    @Consumer(name = "local-timed", handlerInterceptors = Timing.class)
    static class LocalTimedHandler {
        @HandleEvent
        void handle(Ping ping) {
            CALLS.add("local:" + ping.id());
        }
    }

    @Consumer(name = "relay", dispatchInterceptors = MarkConsumer.class)
    static class RelayHandler {
        @HandleCommand
        void handle(Relay relay) {
            Fluxzero.publishEvent(new Relayed(relay.id()));
            Fluxzero.sendAndForgetCommand(new Forward(relay.id()));
        }
    }

    @Consumer(name = "forward")
    static class ForwardHandler {
        @HandleCommand
        void handle(Forward forward) {
            Fluxzero.publishEvent(new Forwarded(forward.id()));
        }
    }
}
