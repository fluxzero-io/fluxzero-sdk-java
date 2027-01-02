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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.common.MessageType.WEBRESPONSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_OPEN;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_PONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several {@link SocketEndpoint} classes in one application each only see their own connections.
 */
class SocketEndpointIsolationTest {

    private final Recorder recorder = new Recorder();

    /** How the handlers of the application get their messages. */
    enum Mode {
        SYNC(null),
        CONSUMER_PER_CLASS("2026.05.21"),
        SHARED_CONSUMER("2026.05.19"),
        SHARED_CONSUMER_WITH_WORKERS("2026.08.01");

        private final String defaultsVersion;

        Mode(String defaultsVersion) {
            this.defaultsVersion = defaultsVersion;
        }
    }

    static Stream<Arguments> registrations() {
        return Arrays.stream(Mode.values()).flatMap(mode -> Stream.of(
                Arguments.of(mode, List.of(Auction.class, Chat.class)),
                Arguments.of(mode, List.of(Chat.class, Auction.class)),
                Arguments.of(mode, List.of(Status.class, Auction.class, Chat.class)),
                Arguments.of(mode, List.of(SeparateChat.class, Auction.class, Chat.class))));
    }

    @ParameterizedTest
    @MethodSource("registrations")
    void notificationOnlyReachesConnectionsOfItsOwnClass(Mode mode, List<Class<?>> endpoints) {
        TestFixture fixture = fixture(mode, endpoints)
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"));
        then(fixture.whenEvent(new Said("a", "hi")));
        then(fixture.givenWebRequest(frame(WS_OPEN, "/chat/a", "s2"))
                     .givenWebRequest(frame(WS_OPEN, "/chat/b", "s3"))
                     .whenEvent(new Said("a", "hi")), "chat s2 said hi");
        then(fixture.whenEvent(new BidPlaced("a", 5)), "auction s1 bid 5");
        then(fixture.whenEvent(new Announced("closing")), "auction s1 announced", "chat s2 announced",
             "chat s3 announced");
    }

    @ParameterizedTest
    @MethodSource("registrations")
    void framesAreHandledOnceByTheClassOfTheConnection(Mode mode, List<Class<?>> endpoints) {
        TestFixture fixture = fixture(mode, endpoints)
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/chat/a", "s2"));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/auction/a", "s1", "7")), "auction s1 message 7");
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/chat/a", "s2", "hi")), "chat s2 message hi");
        then(fixture.whenWebRequest(frame(WS_PONG, "/auction/a", "s1")), "auction s1 pong");
        // the connection decides, also when the path of a frame matches no method
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/elsewhere", "s1", "1000")));
        then(fixture.whenEvent(new Announced("closing")), "chat s2 announced");
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/chat/a", "s2", "1000")), "chat s2 closed 1000 by user-chat");
        then(fixture.whenEvent(new Announced("closing")));
    }

    @ParameterizedTest
    @MethodSource("registrations")
    void closeHandlerKeepsTheSessionAndUserOfItsConnection(Mode mode, List<Class<?>> endpoints) {
        TestFixture fixture = fixture(mode, endpoints)
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/chat/a", "s2"));
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000")),
             "auction s1 closed 1000 by user-auction");
        then(fixture.whenExecuting(fc -> recorder.session("s2").close(4000)), "chat s2 closed 4000 by user-chat");
        assertTrue(recorder.sessions.stream().noneMatch(SocketSession::isOpen));
        // the proxy confirms the close that the application started
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/chat/a", "s2", "4000")));
    }

    @ParameterizedTest
    @MethodSource("registrations")
    void sessionIdCanBeReusedByAnotherClass(Mode mode, List<Class<?>> endpoints) {
        TestFixture fixture = fixture(mode, endpoints)
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"));
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000")),
             "auction s1 closed 1000 by user-auction");
        fixture.givenWebRequest(frame(WS_OPEN, "/chat/a", "s1"));
        then(fixture.whenEvent(new BidPlaced("a", 5)));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/chat/a", "s1", "hi")), "chat s1 message hi");
        then(fixture.whenEvent(new Announced("closing")), "chat s1 announced");
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/chat/a", "s1", "1000")), "chat s1 closed 1000 by user-chat");
        fixture.givenWebRequest(frame(WS_OPEN, "/auction/b", "s1"));
        then(fixture.whenEvent(new BidPlaced("a", 5)));
        then(fixture.whenEvent(new BidPlaced("b", 6)), "auction s1 bid 6");
    }

    @ParameterizedTest
    @EnumSource
    void answerToASocketRequestIsHandledOnce(Mode mode) {
        List<Long> requests = new CopyOnWriteArrayList<>();
        TestFixture fixture = fixture(recordingRequests(requests), mode, List.of(Chat.class, Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"));
        then(fixture.whenExecuting(fc -> recorder.session("s1").sendRequest(new AskName(), Duration.ofSeconds(30))
                .whenComplete((r, e) -> recorder.add("answer " + (e == null ? r : e)))));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/auction/a", "s1",
                                          SocketResponse.success(requests.getFirst(), "Jo"))), "answer Jo");
    }

    /** The consumer of the endpoint is blocked, so the consumer of the other class has to handle the answer. */
    @Test
    void endpointCanWaitForAnAnswerThatAnotherConsumerReceives() {
        FluxzeroBuilder builder = DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
            if (message.getPayload() instanceof SocketRequest request) {
                Fluxzero.get().webRequestGateway().sendAndForget(Guarantee.STORED, frame(
                        WS_MESSAGE, "/waiting", "s1", SocketResponse.success(request.getRequestId(), "Jo")));
            }
            return message;
        }, WEBRESPONSE);
        TestFixture fixture = fixture(builder, Mode.CONSUMER_PER_CLASS, List.of(Waiting.class, Status.class))
                .givenWebRequest(frame(WS_OPEN, "/waiting", "s1"));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/waiting", "s1", "ask")), "waiting answer Jo");
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "SYNC")
    void connectionIsClosedWhenItsClassIsNoLongerRegistered(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Status.class, Auction.class));
        Registration chat = fixture.getFluxzero().registerHandlers(Chat.class);
        fixture.givenWebRequest(frame(WS_OPEN, "/chat/a", "s1"));
        assertTrue(recorder.session("s1").isOpen());
        chat.cancel();
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/chat/a", "s1", "1000")));
        assertFalse(recorder.session("s1").isOpen());
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "SYNC")
    void closedSessionIsNotUsedForAnotherConnection(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Status.class, Greeting.class));
        Registration chat = fixture.getFluxzero().registerHandlers(Chat.class);
        List.of("s1", "s2").forEach(id -> fixture.givenWebRequest(frame(WS_OPEN, "/chat/a", id)));
        chat.cancel();
        List.of("s1", "s2").forEach(id -> fixture.givenWebRequest(frame(WS_CLOSE, "/chat/a", id, "1000")));
        fixture.givenWebRequest(frame(WS_OPEN, "/status", "s1"));
        assertTrue(recorder.sessions.getLast().isOpen());
        // also when the next handler does not use the session
        fixture.givenWebRequest(frame(WS_OPEN, "/greeting", "s2"));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/greeting", "s2", "hi")), "greeting from nobody of /chat");
    }

    @Test
    void closedSessionOfAnEndpointThatMissedTheCloseIsNotUsedAgainInASynchronousFixture() {
        fixture(Mode.SYNC, List.of(AuctionClosings.class, Status.class, Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000"))
                .givenWebRequest(frame(WS_OPEN, "/status", "s1"));
        assertEquals(List.of(false, true), recorder.sessions.stream().map(SocketSession::isOpen).toList());
    }

    /**
     * Each class has its own consumer. One is still busy with the connection while it closes. Another one only then gets
     * to see that the connection was opened.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void lateConsumerDoesNotTakeTheSessionFromAnEndpointThatIsStillBusy(boolean closedByApplication) {
        TestFixture fixture = fixture(Mode.CONSUMER_PER_CLASS, List.of(Busy.class, Late.class, Status.class));
        then(fixture.whenExecuting(fc -> {
            send(fc, frame(WS_MESSAGE, "/late", "s1", "wait"));
            send(fc, frame(WS_OPEN, "/busy", "s2"));
            send(fc, frame(WS_MESSAGE, "/busy", "s2", "wait"));
            recorder.gate("busy started").join();
            SocketSession session = recorder.session("s2");
            // an open request fails as soon as the session is closed, before the endpoint handles the close
            var closing = session.sendRequest(new AskName(), Duration.ofSeconds(30)).handle((name, e) -> {
                recorder.gate("late").complete(null);
                send(fc, frame(WS_MESSAGE, "/late", "s1", "done"));
                return recorder.gate("late done").join();
            }).toCompletableFuture();
            if (closedByApplication) {
                session.close(4000);
            } else {
                send(fc, frame(WS_CLOSE, "/busy", "s2", "1000"));
            }
            closing.join();
            recorder.gate("busy").complete(null);
        }), "busy closed by user-busy");
    }

    @ParameterizedTest
    @EnumSource
    void connectionIsClosedWhenAnOrdinaryHandlerGetsTheCloseFirst(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(AuctionClosings.class, Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000"));
        assertTrue(recorder.take().contains("closing 1000"));
        assertFalse(recorder.session("s1").isOpen());
    }

    static Stream<Arguments> ordinaryRegistrations() {
        return Arrays.stream(Mode.values()).flatMap(mode -> Stream.of(
                Arguments.of(mode, List.of(Lobby.class, Auction.class)),
                Arguments.of(mode, List.of(Auction.class, Lobby.class)),
                Arguments.of(mode, List.of(Status.class, Lobby.class)),
                Arguments.of(mode, List.of(LobbyOpenings.class, LobbyClosings.class)),
                Arguments.of(mode, List.of(LobbyEndpoint.class, LobbyClosings.class)),
                Arguments.of(mode, List.of(LobbyClosings.class, LobbyOpenings.class)),
                Arguments.of(mode, List.of(new Hall("/hall"), Lobby.class)),
                // locally only one handler is invoked per class
                Arguments.of(mode, mode == Mode.SYNC ? List.of(new Hall("/lobby"))
                        : List.of(new Hall("/hall"), new Hall("/lobby")))));
    }

    @ParameterizedTest
    @MethodSource("ordinaryRegistrations")
    void ordinaryCloseHandlerKeepsTheSessionAndUserOfItsConnection(Mode mode, List<?> handlers) {
        TestFixture fixture = fixture(mode, handlers)
                .givenWebRequest(frame(WS_OPEN, "/lobby", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/lobby", "s2"));
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/lobby", "s1", "1000")), "lobby s1 closed 1000 by user-lobby");
        then(fixture.whenExecuting(fc -> recorder.session("s2").close(4000)), "lobby s2 closed 4000 by user-lobby");
        // the proxy confirms the close
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/lobby", "s2", "4000")), "lobby s2 closed 4000 by user-lobby");
        // the ID can be used again
        fixture.givenWebRequest(frame(WS_OPEN, "/lobby", "s1"));
        assertTrue(recorder.sessions.getLast().isOpen());
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/lobby", "s1", "1001")), "lobby s1 closed 1001 by user-lobby");
    }

    @ParameterizedTest
    @EnumSource
    void closeHandlerIsInvokedIfNoHandlerUsedTheConnection(Mode mode) {
        then(fixture(mode, List.of(Auction.class, Status.class, LobbyClosings.class))
                     .whenWebRequest(frame(WS_CLOSE, "/lobby", "s1", "1000")),
             "lobby s1 closed 1000 by system in another session");
    }

    @ParameterizedTest
    @EnumSource
    void connectionCanBeOpenedAgainAfterTheApplicationClosedIt(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Lobby.class)).givenWebRequest(frame(WS_OPEN, "/lobby", "s1"));
        then(fixture.whenExecuting(fc -> recorder.session("s1").close(4000)), "lobby s1 closed 4000 by user-lobby");
        fixture.givenWebRequest(frame(WS_OPEN, "/lobby", "s1"));
        assertTrue(recorder.sessions.getLast().isOpen());
    }

    @ParameterizedTest
    @EnumSource
    void messageAfterTheCloseDoesNotKeepAnEndpointAlive(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Ticker.class)).givenWebRequest(frame(WS_OPEN, "/ticker", "s1"));
        fixture.given(fc -> recorder.session("s1").close(4000))
                .givenWebRequest(frame(WS_MESSAGE, "/ticker", "s1", "hi"));
        then(fixture.whenEvent(new Announced("news")), "ticker announced");
        // without an answer to its ping
        then(fixture.givenElapsedTime(Duration.ofMinutes(5)).whenEvent(new Announced("news")));
    }

    @ParameterizedTest
    @EnumSource
    void failureWithoutASessionDoesNotHideTheUserOfTheClose(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Presence.class))
                .givenWebRequest(frame(WS_OPEN, "/presence", "s1"));
        fixture.whenWebRequest(frame(WS_MESSAGE, "/presence", "s1", "fail"))
                .expectError(IllegalCommandException.class)
                .andThen()
                // the proxy confirms the close
                .whenWebRequest(frame(WS_CLOSE, "/presence", "s1", "1000"))
                .expectNoErrors();
        assertEquals("presence closed by system", recorder.calls.getLast());
    }

    @ParameterizedTest
    @EnumSource
    void closedSessionIsReleasedAfterAWhile(Mode mode) {
        then(fixture(mode, List.of(Lobby.class))
                     .givenWebRequest(frame(WS_OPEN, "/lobby", "s1"))
                     .givenWebRequest(frame(WS_CLOSE, "/lobby", "s1", "1000"))
                     .givenElapsedTime(Duration.ofMinutes(2))
                     .whenWebRequest(frame(WS_CLOSE, "/lobby", "s1", "1000")),
             "lobby s1 closed 1000 by system in another session", "lobby s1 closed 1000 by user-lobby");
    }

    @ParameterizedTest
    @EnumSource
    void passiveCloseHandlerDoesNotPreventTheClose(Mode mode) {
        for (List<Class<?>> handlers : List.<List<Class<?>>>of(List.of(PassiveClosings.class, Status.class),
                                                              List.of(Status.class, PassiveClosings.class))) {
            TestFixture fixture = fixture(mode, handlers).givenWebRequest(frame(WS_OPEN, "/status", "s1"));
            then(fixture.whenWebRequest(frame(WS_CLOSE, "/status", "s1", "1000")), "passive closing 1000");
            assertFalse(recorder.session("s1").isOpen());
            recorder.sessions.clear();
        }
    }

    @ParameterizedTest
    @EnumSource
    void closeHandlerWithoutSessionParameterKeepsTheUserOfTheConnection(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Auction.class, Visitors.class))
                .givenWebRequest(frame(WS_OPEN, "/visitors", "s1"))
                .givenWebRequest(frame(WS_MESSAGE, "/visitors", "s1", "hi"));
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/visitors", "s1", "1000")), "visitor user-visitors left");
    }

    @ParameterizedTest
    @EnumSource
    void closeHandlerCanUseItsOwnInstance(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Auction.class, Drafts.class))
                .givenWebRequest(frame(WS_OPEN, "/drafts", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/drafts", "s2"));
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/drafts", "s1", "1000")), "closed with draft of s1");
        then(fixture.whenExecuting(fc -> recorder.session("s2").close(4000)), "closed with draft of s2");
    }

    @ParameterizedTest
    @EnumSource
    void bodyParametersAreReadFromTheRequestOfTheFrame(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Auction.class, Fields.class))
                .givenWebRequest(frame(WS_OPEN, "/fields", "s1"));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/fields", "s1", new RequestFrame(1, new Amount(5)))),
             "fields amount 5");
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/fields", "s1", new Amount(6))), "fields amount 6");
    }

    @ParameterizedTest
    @EnumSource
    void staticNotificationHandlerIsNotRepeatedForAClosedConnection(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Auction.class, AuctionLog.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000"));
        recorder.take();
        then(fixture.whenEvent(new Archived("a")), "log archived a");
    }

    @Test
    void staticNotificationHandlerIsNotRepeatedForAnOpeningConnection() {
        then(fixture(Mode.SYNC, List.of(Opening.class)).whenWebRequest(frame(WS_OPEN, "/opening", "s1")),
             "opening archived");
    }

    @Test
    void pongDoesNotStartPingsForAClassWithoutTheSession() {
        Logger logger = (Logger) LoggerFactory.getLogger(SocketEndpointHandler.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            fixture(Mode.CONSUMER_PER_CLASS, List.of(Auction.class, AuctionPongs.class))
                    .givenWebRequest(frame(WS_OPEN, "/auction/a", "ponged"))
                    .givenWebRequest(frame(WS_PONG, "/auction/a", "ponged"))
                    .whenTimeElapses(Duration.ofSeconds(55));
            assertEquals(List.of(), appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter("Failed to send ping message"::equals).toList());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "SYNC")
    void classesOnTheSamePathEachKeepTheirOwnInstance(Mode mode) {
        List<Long> requests = new CopyOnWriteArrayList<>();
        TestFixture fixture = fixture(recordingRequests(requests), mode,
                                      List.of(Auction.class, AuctionLog.class, AuctionStatus.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/auction/a", "s1", "7")),
             "auction s1 message 7", "log s1 message 7", "status message 7");
        then(fixture.whenEvent(new BidPlaced("a", 5)), "auction s1 bid 5");
        then(fixture.whenExecuting(fc -> recorder.session("s1").sendRequest(new AskName(), Duration.ofSeconds(30))
                .thenAccept(name -> recorder.add("answer " + name))));
        then(fixture.whenWebRequest(frame(WS_MESSAGE, "/auction/a", "s1",
                                          SocketResponse.success(requests.getFirst(), "Jo"))), "answer Jo");
        then(fixture.whenWebRequest(frame(WS_CLOSE, "/auction/a", "s1", "1000")),
             "auction s1 closed 1000 by user-auction", "log s1 closed by user-auction");
        assertTrue(recorder.sessions.stream().noneMatch(SocketSession::isOpen));
    }

    @ParameterizedTest
    @MethodSource("registrations")
    void shutdownClosesEachConnectionOnce(Mode mode, List<Class<?>> endpoints) {
        List<String> closes = new CopyOnWriteArrayList<>();
        TestFixture fixture = fixture(recordingCloses(closes), mode, endpoints)
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/chat/a", "s2"));
        recorder.calls.clear();
        fixture.getFluxzero().close(true);
        assertEquals(List.of("s1 1001", "s2 1001"), closes.stream().sorted().toList());
        assertEquals(List.of("auction s1 closed 1001 by user-auction", "chat s2 closed 1001 by user-chat"),
                     recorder.take());
    }

    @ParameterizedTest
    @EnumSource
    void closedConnectionsLeaveNothingToShutDown(Mode mode) {
        TestFixture fixture = fixture(mode, List.of(Auction.class, Chat.class));
        List<Integer> tasks = new ArrayList<>();
        for (String id : List.of("s1", "s2", "s3")) {
            fixture.givenWebRequest(frame(WS_OPEN, "/auction/a", id))
                    .givenWebRequest(frame(WS_CLOSE, "/auction/a", id, "1000"));
            tasks.add(shutdownTasks(fixture.getFluxzero()).size());
        }
        assertEquals(1, tasks.stream().distinct().count(), "Shutdown tasks after each connection: " + tasks);
    }

    @ParameterizedTest
    @EnumSource
    void openRequestFailsAfterTheCloseWasSent(Mode mode) {
        List<String> closes = new CopyOnWriteArrayList<>();
        fixture(recordingCloses(closes), mode, List.of(Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .whenExecuting(fc -> {
                    SocketSession session = recorder.session("s1");
                    session.sendRequest(new AskName(), Duration.ofSeconds(30))
                            .whenComplete((name, e) -> session.close(4008));
                    session.close(4000);
                }).expectNoErrors();
        // the client only uses the first close
        assertEquals(List.of("s1 4000", "s1 4008"), closes);
    }

    /** The application is still sending the close of one connection in another thread when it shuts down. */
    @ParameterizedTest
    @EnumSource
    @Timeout(30)
    void shutdownDoesNotRepeatACloseInProgress(Mode mode) {
        List<String> closes = new CopyOnWriteArrayList<>();
        FluxzeroBuilder builder = recordingCloses(closes).addDispatchInterceptor((message, type, topic) -> {
            if ("4000".equals(message.getPayload())) {
                recorder.gate("closing").complete(null);
                recorder.gate("shutdown").join();
            }
            return message;
        }, WEBRESPONSE);
        TestFixture fixture = fixture(builder, mode, List.of(Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s2"));
        Fluxzero fluxzero = fixture.getFluxzero();
        var closing = CompletableFuture.runAsync(
                () -> fluxzero.execute(fc -> recorder.session("s1").close(4000)));
        recorder.gate("closing").join();
        fluxzero.beforeShutdown(() -> recorder.gate("shutdown").complete(null));
        fluxzero.close(true);
        closing.join();
        assertEquals(List.of("s1 4000", "s2 1001"), closes.stream().sorted().toList());
        assertEquals(List.of("auction s1 closed 4000 by user-auction", "auction s2 closed 1001 by user-auction"),
                     recorder.take());
    }

    /** The shutdown starts after the opening of the second connection was selected, but before it is handled. */
    @ParameterizedTest
    @EnumSource
    @Timeout(30)
    void connectionThatOpensDuringShutdownIsClosed(Mode mode) {
        List<String> closes = new CopyOnWriteArrayList<>();
        FluxzeroBuilder builder = recordingCloses(closes).addHandlerInterceptor((next, invoker) -> message -> {
            if ("s2".equals(WebRequest.getSocketSessionId(message.getMetadata()))) {
                recorder.gate("opening").complete(null);
                recorder.gate("shutdown").join();
            }
            return next.apply(message);
        }, WEBREQUEST);
        TestFixture fixture = fixture(builder, mode, List.of(Auction.class))
                .givenWebRequest(frame(WS_OPEN, "/auction/a", "s1"));
        Fluxzero fluxzero = fixture.getFluxzero();
        var opening = CompletableFuture.runAsync(
                () -> fluxzero.execute(fc -> send(fc, frame(WS_OPEN, "/auction/a", "s2"))));
        recorder.gate("opening").join();
        fluxzero.beforeShutdown(() -> recorder.gate("shutdown").complete(null));
        fluxzero.close(true);
        opening.join();
        assertEquals(List.of("s1 1001", "s2 1001"), closes.stream().sorted().toList());
        assertEquals(List.of("auction s1 closed 1001 by user-auction", "auction s2 closed 1001 by user-auction"),
                     recorder.take());
    }

    private static Collection<?> shutdownTasks(Fluxzero fluxzero) {
        while (!(fluxzero instanceof DefaultFluxzero)) {
            fluxzero = ReflectionUtils.<Fluxzero>getFieldValue("delegate", fluxzero).orElseThrow();
        }
        return ReflectionUtils.<Collection<?>>getFieldValue("cleanupTasks", fluxzero).orElseThrow();
    }

    private static FluxzeroBuilder recordingRequests(List<Long> requests) {
        return DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
            if (message.getPayload() instanceof SocketRequest request) {
                requests.add(request.getRequestId());
            }
            return message;
        }, WEBRESPONSE);
    }

    private static FluxzeroBuilder recordingCloses(List<String> closes) {
        return DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
            if ("close".equals(message.getMetadata().get("function"))) {
                closes.add(message.getMetadata().get("sessionId") + " " + message.getPayload());
            }
            return message;
        }, WEBRESPONSE);
    }

    private TestFixture fixture(Mode mode, List<?> endpoints) {
        return fixture(DefaultFluxzero.builder(), mode, endpoints);
    }

    private TestFixture fixture(FluxzeroBuilder builder, Mode mode, List<?> endpoints) {
        builder = builder.registerUserProvider(new OpeningUserProvider());
        if (mode.defaultsVersion != null) {
            builder = builder.replacePropertySource(source -> new SimplePropertySource(
                    Map.of(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, mode.defaultsVersion)).andThen(source));
        }
        Object[] handlers = endpoints.toArray();
        return (mode != Mode.SYNC ? TestFixture.createAsync(builder, handlers) : TestFixture.create(builder, handlers))
                .withBean(recorder);
    }

    private void then(Then<?> then, String... calls) {
        then.expectNoErrors();
        assertEquals(List.of(calls), recorder.take());
    }

    private static void send(Fluxzero fluxzero, WebRequest frame) {
        fluxzero.webRequestGateway().sendAndForget(Guarantee.STORED, frame);
    }

    private static WebRequest frame(String method, String url, String sessionId) {
        return frame(method, url, sessionId, null);
    }

    private static WebRequest frame(String method, String url, String sessionId, Object payload) {
        return WebRequest.builder().method(method).url(url).metadata(Metadata.of("sessionId", sessionId))
                .payload(payload).build();
    }

    record Said(String roomId, String text) {
    }

    record BidPlaced(String saleId, int amount) {
    }

    record Announced(String text) {
    }

    record Archived(String saleId) {
    }

    record Amount(int amount) {
    }

    record RequestFrame(long requestId, Object request) {
    }

    record AskName() implements Request<String> {
    }

    static class Recorder {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<SocketSession> sessions = new CopyOnWriteArrayList<>();

        final Map<String, CompletableFuture<Void>> gates = new ConcurrentHashMap<>();

        CompletableFuture<Void> gate(String name) {
            return gates.computeIfAbsent(name, n -> new CompletableFuture<>());
        }

        void add(String call) {
            calls.add(call);
        }

        void opened(SocketSession session) {
            sessions.add(session);
        }

        void closed(String path, String code, SocketSession current, User user) {
            add(path + " " + current.sessionId() + " closed " + code + " by " + ((NamedUser) user).id()
                + (sessions.contains(current) ? "" : " in another session"));
        }

        SocketSession session(String sessionId) {
            return sessions.stream().filter(s -> s.sessionId().equals(sessionId)).findFirst().orElseThrow();
        }

        List<String> take() {
            List<String> result = new ArrayList<>(calls);
            calls.clear();
            return result.stream().sorted().toList();
        }
    }

    /** Only knows the user while a connection opens. Later frames depend on the user of the session. */
    static class OpeningUserProvider extends AbstractUserProvider {
        OpeningUserProvider() {
            super(User.class);
        }

        @Override
        public User fromMessage(HasMessage message) {
            if (!message.getMetadata().containsKey(WebRequest.methodKey)) {
                return super.fromMessage(message);
            }
            return WS_OPEN.equals(message.getMetadata().get(WebRequest.methodKey))
                    ? user("user-" + WebRequest.getUrl(message.getMetadata()).split("/")[1]) : null;
        }

        @Override
        public User getUserById(Object userId) {
            return user(userId.toString());
        }

        @Override
        public User getSystemUser() {
            return user("system");
        }

        private static User user(String name) {
            return new NamedUser(name);
        }
    }

    record NamedUser(String id) implements User {
        @Override
        public boolean hasRole(String role) {
            return id.startsWith(role);
        }
    }

    @SocketEndpoint
    @Path("/auction/{saleId}")
    record Auction(SocketSession session, @Association String saleId) {
        @HandleSocketOpen
        static Auction open(SocketSession session, @PathParam("saleId") String saleId, @Autowired Recorder recorder) {
            recorder.opened(session);
            return new Auction(session, saleId);
        }

        @HandleSocketMessage
        void message(String amount, @Autowired Recorder recorder) {
            recorder.add("auction " + session.sessionId() + " message " + amount);
        }

        @HandleSocketPong
        void pong(@Autowired Recorder recorder) {
            recorder.add("auction " + session.sessionId() + " pong");
        }

        @HandleNotification
        void bid(BidPlaced event, @Autowired Recorder recorder) {
            recorder.add("auction " + session.sessionId() + " bid " + event.amount());
        }

        @HandleNotification
        void announced(Announced event, @Autowired Recorder recorder) {
            recorder.add("auction " + session.sessionId() + " announced");
        }

        @HandleSocketClose
        @RequiresUser
        void close(String code, SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.add("auction " + session.sessionId() + " closed " + code + " by " + user.getName()
                         + (current == session ? "" : " in another session"));
        }
    }

    @SocketEndpoint
    @Path("/chat/{roomId}")
    record Chat(SocketSession session, @Association String roomId) {
        @HandleSocketOpen
        static Chat open(SocketSession session, @PathParam("roomId") String roomId, @Autowired Recorder recorder) {
            recorder.opened(session);
            return new Chat(session, roomId);
        }

        @HandleSocketMessage
        void message(String text, @Autowired Recorder recorder) {
            recorder.add("chat " + session.sessionId() + " message " + text);
        }

        @HandleNotification
        void said(Said event, @Autowired Recorder recorder) {
            recorder.add("chat " + session.sessionId() + " said " + event.text());
        }

        @HandleNotification
        void announced(Announced event, @Autowired Recorder recorder) {
            recorder.add("chat " + session.sessionId() + " announced");
        }

        @HandleSocketClose
        @RequiresUser
        void close(String code, SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.add("chat " + session.sessionId() + " closed " + code + " by " + user.getName()
                         + (current == session ? "" : " in another session"));
        }
    }

    /** Tracked by its own consumer, so its position relative to the other endpoints is not fixed. */
    @Consumer(name = "separate-chat")
    @SocketEndpoint
    @Path("/separate/{roomId}")
    record SeparateChat(SocketSession session, @Association String roomId) {
        @HandleSocketOpen
        static SeparateChat open(SocketSession session, @PathParam("roomId") String roomId) {
            return new SeparateChat(session, roomId);
        }

        @HandleSocketMessage
        void message(String text, @Autowired Recorder recorder) {
            recorder.add("separate " + session.sessionId() + " message " + text);
        }

        @HandleNotification
        void said(Said event, @Autowired Recorder recorder) {
            recorder.add("separate " + session.sessionId() + " said " + event.text());
        }

        @HandleSocketClose
        void close(@Autowired Recorder recorder) {
            recorder.add("separate " + session.sessionId() + " closed");
        }
    }

    /** Shares the path of {@link Auction}, so both classes handle each connection on it. */
    @SocketEndpoint
    @Path("/auction/{saleId}")
    record AuctionLog(SocketSession session) {
        @HandleSocketOpen
        static AuctionLog open(SocketSession session) {
            return new AuctionLog(session);
        }

        @HandleNotification
        static void archived(Archived event, @Autowired Recorder recorder) {
            recorder.add("log archived " + event.saleId());
        }

        @HandleSocketMessage
        void message(String amount, @Autowired Recorder recorder) {
            recorder.add("log " + session.sessionId() + " message " + amount);
        }

        @HandleSocketClose
        @RequiresUser
        void close(SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.add("log " + session.sessionId() + " closed by " + user.getName()
                         + (current == session ? "" : " in another session"));
        }
    }

    @SocketEndpoint
    @Path("/fields")
    static class Fields {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        void message(@BodyParam("amount") Integer amount, @Autowired Recorder recorder) {
            recorder.add("fields amount " + amount);
        }
    }

    @Path("/greeting")
    static class Greeting {
        @HandleSocketOpen
        void open() {
        }

        @HandleSocketMessage
        void message(String text, User user, @Autowired Recorder recorder) {
            recorder.add("greeting from " + (user != null && user.getName().equals("user-chat")
                    ? "the user" : "nobody") + " of /chat");
        }
    }

    @SocketEndpoint
    @Path("/ticker")
    static class Ticker {
        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
        }

        @HandleSocketMessage
        void message(String text) {
        }

        @HandleNotification
        void announced(Announced event, @Autowired Recorder recorder) {
            recorder.add("ticker announced");
        }
    }

    @SocketEndpoint
    @Path("/busy")
    static class Busy {
        private SocketSession session;

        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            this.session = session;
            recorder.opened(session);
        }

        @HandleSocketMessage
        void message(String text, @Autowired Recorder recorder) {
            recorder.gate("busy started").complete(null);
            recorder.gate("busy").join();
        }

        @HandleSocketClose
        void close(SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.add("busy closed by " + user.getName() + (current == session ? "" : " in another session"));
        }
    }

    @SocketEndpoint
    @Path("/late")
    static class Late {
        @HandleSocketMessage
        void message(String text, @Autowired Recorder recorder) {
            if (text.equals("wait")) {
                recorder.gate("late").join();
            } else {
                recorder.gate("late done").complete(null);
            }
        }
    }

    @SocketEndpoint
    @Path("/opening")
    static class Opening {
        @HandleSocketOpen
        static Opening open(SocketSession session) {
            Fluxzero.publishEvent(new Archived("a"));
            return new Opening();
        }

        @HandleNotification
        static void archived(Archived event, @Autowired Recorder recorder) {
            recorder.add("opening archived");
        }
    }

    /** Gets the pongs of a connection before it gets the session with a message. */
    @SocketEndpoint
    @Path("/auction/{saleId}")
    static class AuctionPongs {
        @HandleSocketMessage
        void message(String text) {
        }

        @HandleSocketPong
        void pong() {
        }
    }

    /** Ordinary socket handlers without a method for the close of a connection. */
    @Path("/status")
    static class Status {
        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
        }

        @HandleSocketMessage
        void message(String text, @Autowired Recorder recorder) {
            recorder.add("status message " + text);
        }
    }

    @Path("/auction/{saleId}")
    static class AuctionStatus extends Status {
    }

    @Path("/auction/{saleId}")
    static class AuctionClosings {
        @HandleSocketClose
        void close(String code, @Autowired Recorder recorder) {
            recorder.add("closing " + code);
        }
    }

    @Path("/lobby")
    static class Lobby {
        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
        }

        @HandleSocketClose
        void close(String code, SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.closed("lobby", code, current, user);
        }
    }

    /** Can be registered at several paths. */
    record Hall(@Path String path) {
        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
        }

        @HandleSocketClose
        void close(String code, SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.closed("lobby", code, current, user);
        }
    }

    /** Does not use a session. */
    @Path("/presence")
    static class Presence {
        @HandleSocketOpen
        void open() {
        }

        @HandleSocketMessage
        void message(String text) {
            throw new IllegalCommandException(text);
        }

        @HandleSocketClose
        void close(User user, @Autowired Recorder recorder) {
            recorder.add("presence closed by " + (user == null ? null : ((NamedUser) user).id()));
        }
    }

    @SocketEndpoint
    @Path("/lobby")
    static class LobbyEndpoint extends LobbyOpenings {
    }

    @Path("/lobby")
    static class LobbyOpenings {
        @HandleSocketOpen
        void open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
        }
    }

    @Path("/lobby")
    static class LobbyClosings {
        @HandleSocketClose
        void close(String code, SocketSession current, User user, @Autowired Recorder recorder) {
            recorder.closed("lobby", code, current, user);
        }
    }

    @Path("/status")
    static class PassiveClosings {
        @HandleWeb(value = "", method = WS_CLOSE, passive = true)
        void close(String code, @Autowired Recorder recorder) {
            recorder.add("passive closing " + code);
        }
    }

    @Path("/visitors")
    static class Visitors {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        void message(String text) {
        }

        @HandleSocketClose
        void close(User user, @Autowired Recorder recorder) {
            recorder.add("visitor " + ((NamedUser) user).id() + " left");
        }
    }

    record FindDraft(@Association String sessionId) implements Request<String> {
    }

    @SocketEndpoint
    @Path("/drafts")
    record Drafts(@Association String sessionId) {
        @HandleSocketOpen
        static Drafts open(SocketSession session, @Autowired Recorder recorder) {
            recorder.opened(session);
            return new Drafts(session.sessionId());
        }

        @HandleQuery
        @LocalHandler
        String find(FindDraft query) {
            return "draft of " + sessionId;
        }

        @HandleSocketClose
        void close(@Autowired Recorder recorder) {
            recorder.add("closed with " + Fluxzero.queryAndWait(new FindDraft(sessionId)));
        }
    }

    @SocketEndpoint
    @Path("/waiting")
    static class Waiting {
        @HandleSocketOpen
        void open(SocketSession session) {
        }

        @HandleSocketMessage
        void message(String text, SocketSession session, @Autowired Recorder recorder) throws Exception {
            recorder.add("waiting answer " + session.sendRequest(new AskName(), Duration.ofSeconds(5))
                    .toCompletableFuture().get());
        }
    }
}
