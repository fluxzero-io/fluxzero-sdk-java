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
import ch.qos.logback.classic.filter.LevelFilter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.Context;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.web.WebRequest;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;
import static io.fluxzero.common.ObjectUtils.isBlank;
import static io.fluxzero.common.ObjectUtils.stackTrace;

/**
 * A Logback-compatible appender that automatically publishes warning and error-level log events to the Fluxzero
 * Runtime.
 * <p>
 * This appender inspects log messages for severity {@code WARN} or higher and forwards them as {@link ConsoleWarning}
 * or {@link ConsoleError} messages to the Fluxzero error gateway, along with detailed metadata such as stack traces, logger
 * name, and message content. Web request metadata is limited to its method and bounded path without the origin,
 * query or fragment. Correlation data and explicit application diagnostics remain available.
 * <p>
 * Reporting to a Fluxzero instance stops when that instance starts shutting down: the appender registers a
 * {@link Fluxzero#beforeShutdown(Runnable)} task the first time it reports to an instance. Warnings and errors that
 * are logged while or after the instance closes are still handled by the other configured appenders.
 *
 * @see ConsoleWarning
 * @see ConsoleError
 * @see Fluxzero#errorGateway()
 */
@Slf4j
public class FluxzeroLogbackAppender extends AppenderBase<ILoggingEvent> {
    private final ExecutorService executor = newWorkerPool("FluxzeroLogbackAppender", 8);
    private final boolean async;
    /**
     * Fluxzero instances this appender has reported to, with a flag that their shutdown has started. The flag is set
     * from a {@link Fluxzero#beforeShutdown(Runnable)} task, so reporting stops before the instance closes.
     */
    private final Map<Fluxzero, AtomicBoolean> shutdownStarted = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Attaches this appender to the root logger in the Logback logging context.
     * <p>
     * Once attached, the appender will monitor and forward all warning and error logs to the Fluxzero error gateway as
     * {@link ConsoleWarning} or {@link ConsoleError} messages.
     * <p>
     * Typically, this appender is configured automatically via Logback's own configuration. This method exists for
     * dynamic attachment at runtime—e.g., during testing or in environments where programmatic logging configuration is
     * preferred.
     */
    public static void attach() {
        attach(false);
    }

    /**
     * Attaches this appender to the root logger.
     *
     * @param async whether reports should be published on a worker thread
     */
    public static void attach(boolean async) {
        Context loggerContext = (Context) LoggerFactory.getILoggerFactory();
        FluxzeroLogbackAppender appender = new FluxzeroLogbackAppender(async);
        LevelFilter filter = new LevelFilter();
        filter.setLevel(Level.WARN);
        appender.addFilter(filter);
        appender.setContext(loggerContext);
        appender.start();
        Logger rootLogger = getRootLogger();
        rootLogger.addAppender(appender);
    }

    /**
     * Detaches any active instances of this appender from the root logger.
     * <p>
     * This is useful for runtime cleanup or reconfiguration.
     */
    public static void detach() {
        Logger rootLogger = getRootLogger();
        Iterator<Appender<ILoggingEvent>> iterator = rootLogger.iteratorForAppenders();
        List<Appender<ILoggingEvent>> appenders = new ArrayList<>();
        while (iterator.hasNext()) {
            Appender<ILoggingEvent> appender = iterator.next();
            if (appender instanceof FluxzeroLogbackAppender) {
                appenders.add(appender);
            }
        }
        appenders.forEach(appender -> {
            rootLogger.detachAppender(appender);
            appender.stop();
        });
    }

    /**
     * Creates an asynchronous appender for Logback configuration.
     */
    public FluxzeroLogbackAppender() {
        this(true);
    }

    protected FluxzeroLogbackAppender(boolean async) {
        this.async = async;
    }

    /**
     * Processes log events of level {@code WARN} or higher.
     * <p>
     * Extracts the stack trace and relevant context, transforms the message into a {@link ConsoleWarning} or
     * {@link ConsoleError}, and sends it to the Fluxzero error gateway.
     *
     * @param event the logging event to be processed
     */
    @Override
    protected void append(ILoggingEvent event) {
        try {
            if (!event.getLevel().isGreaterOrEqual(Level.WARN)) {
                return;
            }
            Optional<Throwable> throwable =
                    ofNullable((ThrowableProxy) event.getThrowableProxy()).map(ThrowableProxy::getThrowable);
            if (ignoreEvent(event)) {
                throwable.ifPresentOrElse(e -> log.info("Ignoring error: {}", event.getFormattedMessage(), e),
                                          () -> log.info("Ignoring error: {}", event.getFormattedMessage()));
                return;
            }
            Optional<Fluxzero> fluxzero = Fluxzero.getOptionally();
            if (fluxzero.isEmpty()) {
                log.debug(ClientUtils.ignoreMarker, "Skipping console error publication because Fluxzero is not set");
                return;
            }
            AtomicBoolean shuttingDown = shutdownState(fluxzero.get());
            if (shuttingDown.get()) {
                log.debug(ClientUtils.ignoreMarker,
                          "Skipping console error publication because Fluxzero is shutting down");
                return;
            }
            // Handler and invocation on the triggering message describe its publisher. Only a currently active
            // invocation may attribute the log event to a handler; currentCorrelationData restores it below.
            Metadata metadata = ofNullable(DeserializingMessage.getCurrent())
                    .map(FluxzeroLogbackAppender::diagnosticMetadata).orElse(Metadata.empty())
                    .without("$handler").without("$invocation");
            metadata = metadata.with(Fluxzero.currentCorrelationData()).with(
                    "stackTrace", format("[%s] %s %s - %s%s", event.getThreadName(), event.getLevel(),
                                         event.getLoggerName(), event.getFormattedMessage(),
                                         throwable.map(e -> "\n" + stackTrace(e)).orElse("")),
                    "level", event.getLevel().toString(),
                    "loggerName", event.getLoggerName(),
                    "messageTemplate", event.getMessage());
            if (throwable.isPresent()) {
                Throwable e = throwable.get();
                metadata = metadata.with(
                        "error", e.getClass().getSimpleName(),
                        "message", event.getFormattedMessage(),
                        "errorMessage", isBlank(e.getMessage()) ? event.getFormattedMessage() : e.getMessage());
                StackTraceElement[] stackTraceElements =
                        ofNullable(e.getStackTrace()).filter(s -> s.length > 0).orElse(null);
                if (stackTraceElements != null) {
                    metadata = metadata.with(
                            "traceElement", stackTraceElements[0].toString());
                }
            } else {
                metadata = metadata.with(
                        "message", event.getFormattedMessage(), "errorMessage", event.getFormattedMessage());
            }
            Message message = new Message(event.getLevel() == Level.WARN ? new ConsoleWarning() : new ConsoleError(),
                                          metadata);
            if (async) {
                executor.execute(() -> publishReport(fluxzero.get(), message, shuttingDown));
            } else {
                publishReport(fluxzero.get(), message, shuttingDown);
            }
        } catch (Throwable e) {
            log.info(ClientUtils.ignoreMarker, "Failed to publish console error", e);
        }
    }

    private static Metadata diagnosticMetadata(DeserializingMessage message) {
        Metadata metadata = message.getMetadata();
        if (message.getMessageType() != MessageType.WEBREQUEST) {
            return metadata;
        }
        // Request headers, session data and query parameters must not become console error metadata.
        // Missing routing metadata must not prevent reporting the original failure.
        return Metadata.of(WebRequest.methodKey, metadata.get(WebRequest.methodKey),
                           WebRequest.urlKey, metadata.get(WebRequest.urlKey) == null
                                   ? null : WebRequest.getPathForLogging(metadata));
    }

    private AtomicBoolean shutdownState(Fluxzero fluxzero) {
        return shutdownStarted.computeIfAbsent(fluxzero, f -> {
            AtomicBoolean started = new AtomicBoolean();
            f.beforeShutdown(() -> started.set(true));
            return started;
        });
    }

    private void publishReport(Fluxzero fluxzero, Message message, AtomicBoolean shuttingDown) {
        if (shuttingDown.get()) {
            return;
        }
        try {
            fluxzero.execute(fc -> fc.errorGateway().report(Guarantee.NONE, message));
        } catch (Throwable e) {
            log.info(ClientUtils.ignoreMarker, "Failed to publish console error", e);
        }
    }

    @Override
    public void stop() {
        try {
            executor.shutdown();
        } finally {
            super.stop();
        }
    }

    /**
     * Determines whether the given log event should be ignored.
     * <p>
     * Events marked with {@code ClientUtils.ignoreMarker} will be skipped and not sent to Fluxzero.
     *
     * @param event the logging event to check
     * @return {@code true} if the event should be ignored, {@code false} otherwise
     */
    protected boolean ignoreEvent(ILoggingEvent event) {
        return Optional.ofNullable(event.getMarkerList()).map(markers -> markers.stream().anyMatch(
                m -> m.contains(ClientUtils.ignoreMarker))).orElse(false);
    }

    /**
     * Returns the root logger from the SLF4J/Logback environment.
     *
     * @return the root {@link Logger}
     */
    private static Logger getRootLogger() {
        return (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    }

}
