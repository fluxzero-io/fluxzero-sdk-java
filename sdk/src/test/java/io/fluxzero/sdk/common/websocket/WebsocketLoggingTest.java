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
 *
 */

package io.fluxzero.sdk.common.websocket;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.core.spi.FilterReply;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.RetryConfiguration;
import io.fluxzero.common.RetryStatus;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.logging.ConsoleWarning;
import io.fluxzero.sdk.common.logging.FluxzeroLogbackAppender;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.persisting.search.client.WebSocketSearchClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.client.WebsocketTrackingClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import org.slf4j.event.Level;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Isolated // These tests temporarily configure the shared transport logger and its marker filters.
class WebsocketLoggingTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(AbstractWebsocketClient.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final List<AbstractWebsocketClient> clients = new ArrayList<>();
    private WebSocketClient owner;
    private ch.qos.logback.classic.Level previousLevel;
    private boolean previousAdditive;

    @BeforeEach
    void setUp() {
        owner = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("logging-test").disableMetrics(true).build());
        previousLevel = logger.getLevel();
        previousAdditive = logger.isAdditive();
        logger.setLevel(ch.qos.logback.classic.Level.TRACE);
        logger.setAdditive(false);
        events.start();
        logger.addAppender(events);
    }

    @AfterEach
    void tearDown() {
        clients.forEach(AbstractWebsocketClient::close);
        owner.shutDown();
        logger.detachAppender(events);
        events.stop();
        logger.setLevel(previousLevel);
        logger.setAdditive(previousAdditive);
    }

    @ParameterizedTest
    @EnumSource(value = MessageType.class, names = {"COMMAND", "EVENT", "CUSTOM", "DOCUMENT"})
    void concreteClientsShareLoggerAndTemplateWhileKeepingTheirContext(MessageType type) {
        String topic = type == MessageType.CUSTOM || type == MessageType.DOCUMENT ? "orders / café" : null;
        var tracking = register(new WebsocketTrackingClient(URI.create("ws://localhost"), owner, type, topic, false));
        var gateway = register(new WebsocketGatewayClient(URI.create("ws://localhost"), owner, type, topic, false));
        String template = "Failed to connect to {}. Reason: {}";
        for (AbstractWebsocketClient client : List.of(tracking, gateway)) {
            client.log(Level.WARN, template, "ws://runtime", "connection refused");
            ILoggingEvent event = events.list.getLast();
            assertEquals(AbstractWebsocketClient.class.getName(), event.getLoggerName());
            assertEquals("[{}] " + template, event.getMessage());
            assertEquals("[" + client.getClass().getSimpleName() + " " + type
                         + (topic == null ? "" : " " + topic) + "] Failed to connect to ws://runtime. Reason: connection refused",
                         event.getFormattedMessage());
            assertSame(logger, client.log());
            assertEquals(client.getClass().getSimpleName() + "-" + type + (topic == null ? "" : "_" + topic),
                         client.toString(), "Existing thread-name context must not change");
        }
        assertEquals(2, events.list.size());
    }

    @Test
    void clientsWithoutStreamContextOnlyShowTheirSimpleName() {
        var client = register(new WebSocketSearchClient(URI.create("ws://localhost"), owner, false));
        client.log(Level.INFO, "Connected");
        assertEquals("[WebSocketSearchClient] Connected", events.list.getFirst().getFormattedMessage());
    }

    @ParameterizedTest
    @EnumSource(Level.class)
    void preservesLevelMarkersArgumentsAndTrailingThrowable(Level level) {
        var client = register(new WebSocketSearchClient(URI.create("ws://localhost"), owner, false));
        var marker = MarkerFactory.getDetachedMarker("transport-test");
        var error = new IllegalStateException("original failure");
        client.log(level, marker, "Failed request {} in session {}", "request-1", "session-1", error);
        ILoggingEvent event = events.list.getFirst();
        assertEquals(level.toString(), event.getLevel().toString());
        assertEquals(List.of(marker), event.getMarkerList());
        assertEquals("[{}] Failed request {} in session {}", event.getMessage());
        assertEquals("[WebSocketSearchClient] Failed request request-1 in session session-1", event.getFormattedMessage());
        assertSame(error, ((ThrowableProxy) event.getThrowableProxy()).getThrowable());
        assertArrayEquals(error.getStackTrace(), ((ThrowableProxy) event.getThrowableProxy()).getThrowable().getStackTrace());
    }

    @Test
    void disabledLogsDoNotFormatArguments() {
        logger.setLevel(ch.qos.logback.classic.Level.OFF);
        var client = register(new WebSocketSearchClient(URI.create("ws://localhost"), owner, false));
        Object value = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("Disabled logging formatted argument");
            }
        };
        for (Level level : Level.values()) client.log(level, "Value {}", value);
        assertTrue(events.list.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void markerFiltersCanEnableOrDenyLogging(boolean accept) {
        logger.setLevel(accept ? ch.qos.logback.classic.Level.OFF : ch.qos.logback.classic.Level.TRACE);
        var marker = MarkerFactory.getDetachedMarker("transport-filter-test");
        var filter = new TurboFilter() {
            @Override
            public FilterReply decide(Marker candidate, Logger source, ch.qos.logback.classic.Level level,
                                      String template, Object[] arguments, Throwable throwable) {
                return source == logger && marker.equals(candidate) && "[{}] Filtered {}".equals(template)
                       && arguments != null && "WebSocketSearchClient".equals(arguments[0])
                        ? accept ? FilterReply.ACCEPT : FilterReply.DENY : FilterReply.NEUTRAL;
            }
        };
        filter.start();
        logger.getLoggerContext().addTurboFilter(filter);
        try {
            var client = register(new WebSocketSearchClient(URI.create("ws://localhost"), owner, false));
            client.log(Level.WARN, marker, "Filtered {}", "request-1");
            assertEquals(accept ? 1 : 0, events.list.size());
        } finally {
            logger.getLoggerContext().getTurboFilterList().remove(filter);
            filter.stop();
        }
    }

    @Test
    void retryLogsKeepTheirCadenceAndStableTemplateAcrossChannels() {
        var tracking = register(new WebsocketTrackingClient(URI.create("ws://localhost"), owner, MessageType.EVENT, null, false));
        var gateway = register(new WebsocketGatewayClient(URI.create("ws://localhost"), owner, MessageType.COMMAND, null, false));
        var status = RetryStatus.builder().retryConfiguration(RetryConfiguration.builder().build())
                .exception(new IllegalStateException("connection refused")).build();
        for (AbstractWebsocketClient client : List.of(tracking, gateway)) {
            client.logConnectionRetryStatus(URI.create("ws://runtime"), status);
            client.logConnectionRetryStatus(URI.create("ws://runtime"), status.toBuilder().numberOfTimesRetried(1).build());
            client.logConnectionRetryStatus(URI.create("ws://runtime"), status.toBuilder().numberOfTimesRetried(10).build());
        }
        assertEquals(4, events.list.size());
        assertEquals(events.list.get(0).getMessage(), events.list.get(2).getMessage());
        assertEquals(events.list.get(1).getMessage(), events.list.get(3).getMessage());
        assertTrue(events.list.get(0).getFormattedMessage().contains("Reason: connection refused"));
    }

    @Test
    void appenderPublishesOriginalTemplateAndSkipsIgnoredTransportFailure() {
        var fixture = TestFixture.create();
        var reports = new ArrayList<SerializedMessage>();
        var monitor = fixture.getFluxzero().client().getGatewayClient(MessageType.ERROR).registerMonitor(reports::addAll);
        var forwarding = new FluxzeroLogbackAppender(false) {};
        forwarding.setContext(logger.getLoggerContext());
        forwarding.start();
        logger.addAppender(forwarding);
        try {
            var client = register(new WebsocketGatewayClient(URI.create("ws://localhost"), owner, MessageType.COMMAND, null, false));
            fixture.whenApplying(fc -> {
                client.log(Level.WARN, "Failed to connect to {}. Reason: {}", "ws://runtime", "refused");
                client.log(Level.ERROR, ClientUtils.ignoreMarker, "Failed to send request {}", "request-1",
                           new IllegalStateException("closed"));
                return null;
            });
            assertEquals(1, reports.size());
            assertEquals(ConsoleWarning.class.getName(), reports.getFirst().getData().getType());
            var metadata = reports.getFirst().getMetadata();
            assertEquals("[{}] Failed to connect to {}. Reason: {}", metadata.get("messageTemplate"));
            assertEquals(AbstractWebsocketClient.class.getName(), metadata.get("loggerName"));
            assertEquals("[WebsocketGatewayClient COMMAND] Failed to connect to ws://runtime. Reason: refused",
                         metadata.get("message"));
            assertEquals(2, events.list.size(), "Ignored publications remain visible in the system log");
            assertTrue(events.list.getLast().getMarkerList().contains(ClientUtils.ignoreMarker));
        } finally {
            logger.detachAppender(forwarding);
            forwarding.stop();
            monitor.cancel();
        }
    }

    private <T extends AbstractWebsocketClient> T register(T client) {
        clients.add(client);
        return client;
    }
}
