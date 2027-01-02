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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CompletableFuture;

import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;

/**
 * A failed socket request is answered over the connection it came from. Other failures close the connection.
 */
class SocketEndpointFailureTest {

    @ParameterizedTest
    @CsvSource({
            "false, too low, Too low", "false, too low later, Too low",
            "false, broken, Request failed", "false, broken later, Request failed",
            "true, too low, Too low", "true, too low later, Too low",
            "true, broken, Request failed", "true, broken later, Request failed"})
    void failedRequestIsAnsweredAndKeepsTheConnectionAndItsState(boolean async, String bid, String error) {
        TestFixture fixture = opened(fixture(async, Endpoint.class)).givenWebRequest(request(1, new Bid("5")));
        expectOpen(fixture.whenWebRequest(request(2, new Bid(bid)))
                           .expectWebResponse(r -> answer(r, 2, null, error)));
        // the same instance still handles requests and notifications
        expectOpen(fixture.whenWebRequest(request(3, new Bid("6")))
                           .expectWebResponse(r -> answer(r, 3, "highest 6, was 5", null)));
        fixture.whenEvent("sold").expectOnlyEvents("sold for 6")
                .andThen().whenWebRequest(frame(WS_CLOSE, "1000")).expectOnlyEvents("closed 1000");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestWithAnUnreadablePayloadIsAnsweredAndKeepsTheConnection(boolean async) {
        TestFixture fixture = opened(fixture(async, StrictEndpoint.class));
        expectOpen(fixture.whenWebRequest(request(1, "no number"))
                           .expectWebResponse(r -> answer(r, 1, null, "Request failed")));
        expectOpen(fixture.whenWebRequest(request(2, 4)).expectWebResponse(r -> answer(r, 2, "5", null)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRequestKeepsTheConnectionIfAnInterceptorReplacesThePayload(boolean async) {
        HandlerInterceptor trimming = (next, invoker) -> message -> next.apply(
                WS_MESSAGE.equals(WebRequest.getMethod(message.getMetadata()))
                        ? message.withPayload(new Bid(message.getPayloadAs(Bid.class).amount().trim())) : message);
        var builder = DefaultFluxzero.builder().addHandlerInterceptor(trimming, WEBREQUEST);
        TestFixture fixture = opened(async ? TestFixture.createAsync(builder, Endpoint.class)
                                             : TestFixture.create(builder, Endpoint.class));
        expectOpen(fixture.whenWebRequest(request(1, new Bid(" too low ")))
                           .expectWebResponse(r -> answer(r, 1, null, "Too low")));
        expectOpen(fixture.whenWebRequest(request(2, new Bid(" 6 ")))
                           .expectWebResponse(r -> answer(r, 2, "highest 6, was 0", null)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedMessageWithoutRequestIdClosesTheConnection(boolean async) {
        opened(fixture(async, Endpoint.class)).whenWebRequest(frame(WS_MESSAGE, new Bid("too low")))
                .expectWebResponse(r -> isClose(r, "1006"))
                .expectEvents("closed 1006")
                .expectError(IllegalCommandException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestToAnEndpointThatCannotBeCreatedClosesTheConnection(boolean async) {
        opened(fixture(async, WithoutInstance.class)).whenWebRequest(request(1, new Bid("5")))
                .expectWebResponse(r -> isClose(r, "1006"))
                .expectWebResponse(r -> answer(r, 1, null, "Request failed"));
    }

    private static TestFixture fixture(boolean async, Class<?> endpoint) {
        return async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
    }

    private static TestFixture opened(TestFixture fixture) {
        return fixture.givenWebRequest(frame(WS_OPEN, null));
    }

    private static void expectOpen(Then<?> then) {
        then.expectNoWebResponseLike(r -> "close".equals(r.getMetadata().get("function")))
                .expectNoEventLike(event -> String.valueOf(event).contains("closed"));
    }

    private static boolean answer(WebResponse response, long requestId, String result, String error) {
        return response.getPayload() instanceof SocketResponse answer && answer.getRequestId() == requestId
               && (error == null ? answer.getResult().asText().equals(result) : error.equals(answer.getError()));
    }

    private static boolean isClose(WebResponse response, String code) {
        return "close".equals(response.getMetadata().get("function")) && code.equals(response.getPayload());
    }

    private static WebRequest request(long requestId, Object payload) {
        return frame(WS_MESSAGE, new RequestFrame(requestId, payload));
    }

    private static WebRequest frame(String method, Object payload) {
        return WebRequest.builder().method(method).url("/auction").metadata(Metadata.of("sessionId", "session"))
                .payload(payload).build();
    }

    record RequestFrame(long requestId, Object request) {
    }

    record Bid(String amount) {
    }

    @SocketEndpoint
    @Path("/auction")
    static class Endpoint {
        private int highest;

        @HandleSocketMessage
        Object bid(Bid bid) {
            RuntimeException failure = bid.amount().startsWith("too low") ? new IllegalCommandException("Too low")
                    : bid.amount().startsWith("broken") ? new IllegalStateException("private detail") : null;
            if (failure != null) {
                if (bid.amount().endsWith("later")) {
                    return CompletableFuture.failedFuture(failure);
                }
                throw failure;
            }
            int previous = highest;
            highest = Integer.parseInt(bid.amount());
            return "highest " + highest + ", was " + previous;
        }

        @HandleNotification
        void sold(String event) {
            if (event.equals("sold")) {
                Fluxzero.publishEvent("sold for " + highest);
            }
        }

        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketClose
        void close(String code) {
            Fluxzero.publishEvent("closed " + code);
        }
    }

    @SocketEndpoint
    @Path("/auction")
    static class StrictEndpoint {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        String increment(Integer number) {
            return "" + (number + 1);
        }
    }

    @SocketEndpoint
    @Path("/auction")
    record WithoutInstance(String name) {
        @HandleSocketOpen
        static void open(SocketSession session) {
        }

        @HandleSocketMessage
        String bid(Bid bid) {
            return name;
        }
    }
}
