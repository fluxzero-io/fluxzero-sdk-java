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

package io.fluxzero.sdk.common.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.testserver.TestServer;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.mockito.ArgumentMatcher;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Slf4j
@Isolated
class FluxzeroLogbackAppenderTest {
    private static int port;
    private static Server server;

    private final Fluxzero fluxzero = TestFixture.create().spy().getFluxzero();

    @BeforeAll
    static void beforeAll() {
        server = TestServer.startServer(new InetSocketAddress("127.0.0.1", 0));
        port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    @AfterAll
    static void afterAll() throws Exception {
        server.stop();
    }

    @BeforeEach
    void setUp() {
        FluxzeroLogbackAppender.attach();
    }

    @AfterEach
    void tearDown() {
        FluxzeroLogbackAppender.detach();
    }

    @Test
    void testConsoleError() {
        log.error("mock error");
        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), timeout(1_000)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())));
    }

    @Test
    void attachingTheAppenderPreservesTheExistingLoggingProvider() {
        FluxzeroLogbackAppender.detach();
        var provider = assertInstanceOf(LoggerContext.class, LoggerFactory.getILoggerFactory());

        FluxzeroLogbackAppender.attach();

        assertSame(provider, LoggerFactory.getILoggerFactory());
    }

    @Test
    void programmaticAttachPublishesSynchronously() {
        log.error("mock synchronous error");
        verify(fluxzero.client().getGatewayClient(MessageType.ERROR)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())));
    }

    @Test
    void fileWatcherDiagnosticsStayLocal(@TempDir Path temp) {
        // The initial warnings are marked. A persistent failure can still produce a ConsoleError.
        var files = (Logger) LoggerFactory.getLogger("io.fluxzero.diagnostics.files");
        var appender = (Logger) LoggerFactory.getLogger(FluxzeroLogbackAppender.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        files.addAppender(events);
        appender.addAppender(events);
        try (var watcher = new FileWatcher(fluxzero.taskScheduler())) {
            watcher.watch(temp.resolve("missing"), change -> { throw new IllegalArgumentException(); });
            var file = fluxzero.watchFile(temp.resolve("unmounted/settings"), change -> {});
            assertEquals(FileWatcher.Status.UNAVAILABLE, file.lastUpdate().status());
            file.cancel();
            var warnings = events.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertEquals(3, warnings.size());
            assertTrue(warnings.stream().anyMatch(e -> e.getFormattedMessage().contains("POLLING")));
            warnings.forEach(e -> assertTrue(e.getMarkerList().contains(ClientUtils.ignoreMarker)));
            assertFalse(events.list.stream().anyMatch(e -> e.getMessage().startsWith("Ignoring error")));
            verify(fluxzero.client().getGatewayClient(MessageType.ERROR), never()).append(
                    any(Guarantee.class), any(SerializedMessage.class));

            LoggerFactory.getLogger("io.fluxzero.diagnostics.configuration").warn("unmarked warning");
            verify(fluxzero.client().getGatewayClient(MessageType.ERROR)).append(
                    any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                            ConsoleWarning.class.getName().equals(message.getData().getType())
                            && "unmarked warning".equals(message.getMetadata().get("messageTemplate"))));
        } finally {
            files.detachAppender(events);
            appender.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void reportsOneErrorPerPersistentConfigurationFailure(@TempDir Path temp) throws Exception {
        var file = Files.writeString(temp.resolve("app.properties"), "mode=ready");
        var settings = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + file,
                ApplicationProperties.CONFIG_WATCH_MODE_PROPERTY, "FILE",
                ApplicationProperties.CONFIG_REFRESH_INTERVAL_PROPERTY, "PT1H"));
        var app = TestFixture.create(DefaultFluxzero.builder().replacePropertySource(ignored -> settings)).getFluxzero();
        var reports = new ArrayList<SerializedMessage>();
        var monitor = app.client().getGatewayClient(MessageType.ERROR).registerMonitor(reports::addAll);
        try {
            Files.writeString(file, "mode=${missing}");
            assertFalse(ApplicationProperties.refresh());
            assertEquals(FileWatcher.Status.REJECTED, ApplicationProperties.reloadMetrics().get(1).status());
            Files.writeString(file, "mode=ready");
            assertFalse(ApplicationProperties.refresh());
            assertEquals(FileWatcher.Status.RECOVERED, ApplicationProperties.reloadMetrics().get(1).status());
            advancePastEscalation(app);
            assertTrue(reports.isEmpty());

            for (int outage = 1; outage <= 2; outage++) {
                Files.delete(file);
                assertFalse(ApplicationProperties.refresh());
                assertEquals("ready", ApplicationProperties.getProperty("mode"));
                assertEquals(outage - 1, reports.size());
                advancePastEscalation(app);
                assertEquals(FileWatcher.Status.STALE, ApplicationProperties.reloadMetrics().get(1).status());
                assertEquals(outage, reports.size());
                var report = reports.getLast();
                assertEquals(ConsoleError.class.getName(), report.getData().getType());
                assertEquals("io.fluxzero.diagnostics.configuration", report.getMetadata().get("loggerName"));
                advancePastEscalation(app);
                assertEquals(outage, reports.size());
                Files.writeString(file, "mode=ready");
                assertTrue(ApplicationProperties.refresh());
                assertEquals(FileWatcher.Status.APPLIED, ApplicationProperties.reloadMetrics().get(1).status());
                assertEquals(outage, reports.size());
            }
        } finally {
            monitor.cancel();
        }
    }

    @Test
    void aFailedFileReportDoesNotPublishRecursively(@TempDir Path temp) {
        var gateway = fluxzero.client().getGatewayClient(MessageType.ERROR);
        doThrow(new IllegalStateException("gateway unavailable")).doCallRealMethod()
                .when(gateway).append(any(Guarantee.class), any(SerializedMessage.class));
        var file = fluxzero.watchFile(temp.resolve("missing"), change -> { throw new IllegalArgumentException(); });
        verify(gateway, never()).append(any(Guarantee.class), any(SerializedMessage.class));
        advancePastEscalation(fluxzero);
        assertEquals(FileWatcher.Status.STALE, file.lastUpdate().status());
        verify(gateway).append(any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                ConsoleError.class.getName().equals(message.getData().getType())
                && "io.fluxzero.diagnostics.files".equals(message.getMetadata().get("loggerName"))));
        advancePastEscalation(fluxzero);
        verify(gateway).append(any(Guarantee.class), any(SerializedMessage.class));
        file.cancel();
        log.warn("ordinary warning after gateway recovery");
        verify(gateway, times(2)).append(any(Guarantee.class), any(SerializedMessage.class));
    }

    private static void advancePastEscalation(Fluxzero app) {
        app.withClock(Clock.fixed(app.clock().instant().plusSeconds(11), ZoneOffset.UTC));
    }

    @Test
    void publicationFollowsTheIgnoreEventOverride(@TempDir Path temp) {
        FluxzeroLogbackAppender.detach();
        var appender = new FluxzeroLogbackAppender(false) {
            @Override
            protected boolean ignoreEvent(ILoggingEvent event) {
                return "excluded".equals(event.getMessage());
            }
        };
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        appender.setContext(root.getLoggerContext());
        appender.start();
        root.addAppender(appender);
        log.warn("excluded");
        log.error(ClientUtils.ignoreMarker, "included");
        var gateway = fluxzero.client().getGatewayClient(MessageType.ERROR);
        verify(gateway).append(any(Guarantee.class), any(SerializedMessage.class));
        verify(gateway).append(any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                "included".equals(message.getMetadata().get("messageTemplate"))));

        var settings = new SimplePropertySource(Map.of(ApplicationProperties.CONFIG_WATCH_MODE_PROPERTY, "invalid"));
        var owner = TestFixture.create(DefaultFluxzero.builder().replacePropertySource(i -> settings)).getFluxzero();
        var reports = new ArrayList<SerializedMessage>();
        var monitor = owner.client().getGatewayClient(MessageType.ERROR).registerMonitor(reports::addAll);
        try {
            var trigger = new Message("trigger", Metadata.of("private", "unrelated"));
            fluxzero.execute(f -> new DeserializingMessage(trigger, MessageType.COMMAND, f.serializer()).run(m -> {
                owner.watchFile(temp.resolve("missing"), change -> { throw new IllegalArgumentException(); }).cancel();
                assertEquals(m, DeserializingMessage.getCurrent());
                assertEquals(f, Fluxzero.get());
            }));
            assertEquals(2, reports.size());
            reports.forEach(report -> {
                var metadata = report.getMetadata();
                assertEquals(owner.client().id(), metadata.get("$clientId"));
                assertFalse(metadata.containsKey("private"));
                assertFalse(metadata.containsKey("$trigger"));
            });
            verify(gateway).append(any(Guarantee.class), any(SerializedMessage.class));
        } finally {
            monitor.cancel();
        }
    }

    @Test
    void testConsoleErrorWithIgnoreMarker() {
        log.error(ClientUtils.ignoreMarker, "mock error");
        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), never()).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())));
    }

    @Test
    void testConsoleErrorWithoutFluxzeroInstanceIsIgnored(@TempDir Path temp) {
        Fluxzero previousApplicationInstance = Fluxzero.applicationInstance.get();
        Fluxzero.instance.remove();
        Fluxzero.applicationInstance.set(null);
        try (var watcher = new FileWatcher(fluxzero.taskScheduler())) {
            log.error("mock error without fluxzero");
            var file = watcher.watch(temp.resolve("missing"), change -> { throw new IllegalArgumentException(); });
            advancePastEscalation(fluxzero);
            assertEquals(FileWatcher.Status.STALE, file.lastUpdate().status());
            verify(fluxzero.client().getGatewayClient(MessageType.ERROR), never()).append(
                    any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                            ConsoleError.class.getName().equals(message.getData().getType())));
        } finally {
            Fluxzero.applicationInstance.set(previousApplicationInstance);
            Fluxzero.instance.set(fluxzero);
        }
    }

    @Test
    void testConsoleWarning() {
        String messageTemplate = "mock warning {}";
        log.warn(messageTemplate, "foo");
        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), timeout(1_000)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleWarning.class.getName().equals(message.getData().getType())
                        && messageTemplate.equals(message.getMetadata().get("messageTemplate"))));
    }

    @Test
    void testConsoleErrorPreservesCorrelationData() {
        Message trigger = new Message(
                "trigger", Metadata.empty().withTrace("user", "rene"), "trigger-message", Instant.now());

        new DeserializingMessage(trigger, MessageType.COMMAND, fluxzero.serializer()).run(
                __ -> log.error("correlated error"));

        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), timeout(1_000)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())
                        && "trigger-message".equals(message.getMetadata().get("$correlationId"))
                        && "trigger-message".equals(message.getMetadata().get("$traceId"))
                        && String.class.getName().equals(message.getMetadata().get("$trigger"))
                        && MessageType.COMMAND.name().equals(message.getMetadata().get("$triggerType"))
                        && "rene".equals(message.getMetadata().get("$trace.user"))));
    }

    @Test
    void testConsoleErrorDoesNotInheritPublisherInvocation() {
        Message trigger = new Message(
                "trigger", Metadata.of("$handler", "PublisherHandler", "$invocation", "publisher-invocation"),
                "trigger-message", Instant.now());

        new DeserializingMessage(trigger, MessageType.COMMAND, fluxzero.serializer()).run(
                __ -> log.error("error outside an active handler invocation"));

        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), timeout(1_000)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())
                        && "trigger-message".equals(message.getMetadata().get("$correlationId"))
                        && !message.getMetadata().containsKey("$handler")
                        && !message.getMetadata().containsKey("$invocation")));
    }

    @Test
    void testConsoleErrorUsesActiveInvocation() {
        Message trigger = new Message(
                "trigger", Metadata.of("$handler", "PublisherHandler", "$invocation", "publisher-invocation"),
                "trigger-message", Instant.now());

        new DeserializingMessage(trigger, MessageType.COMMAND, fluxzero.serializer()).run(__ ->
                Invocation.performInvocation(() -> {
                    log.error("error inside an active handler invocation");
                    return null;
                }));

        verify(fluxzero.client().getGatewayClient(MessageType.ERROR), timeout(1_000)).append(
                any(Guarantee.class), argThat((ArgumentMatcher<SerializedMessage>) message ->
                        ConsoleError.class.getName().equals(message.getData().getType())
                        && message.getMetadata().containsKey("$invocation")
                        && !"publisher-invocation".equals(message.getMetadata().get("$invocation"))
                        && !message.getMetadata().containsKey("$handler")));
    }

    @Test
    void logbackAppenderCanPublishErrorLogToWebsocketErrorGateway() throws Exception {
        FluxzeroLogbackAppender.detach();
        FluxzeroLogbackAppender.attach(true);
        TestFixture fixture = TestFixture.createAsync(
                DefaultFluxzero.builder().disableScheduledCommandHandler(),
                WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                        .runtimeBaseUrl("ws://127.0.0.1:" + port)
                        .namespace("logback-appender")
                        .name("Logback Appender Test")
                        .disableMetrics(true)
                        .build()));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> logged = executor.submit(() -> fixture.getFluxzero().execute(
                fc -> log.error("mock error for websocket appender reproduction")));
        try {
            assertDoesNotThrow(() -> logged.get(2, TimeUnit.SECONDS));
        } finally {
            if (!logged.isDone()) {
                logged.cancel(true);
            }
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
            fixture.getFluxzero().close(true);
            Fluxzero.instance.set(fluxzero);
        }
    }
}
