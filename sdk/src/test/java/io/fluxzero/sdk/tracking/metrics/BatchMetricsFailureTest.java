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

package io.fluxzero.sdk.tracking.metrics;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.fluxzero.sdk.tracking.metrics.BatchMetricsDelivery.Failure;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import static io.fluxzero.sdk.common.ClientUtils.ignoreMarker;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchMetricsFailureTest {
    @ParameterizedTest
    @EnumSource(Failure.class)
    void continuesTrackingAndReportsAnOutageOnce(Failure failure) throws Exception {
        var unavailable = new IllegalStateException("Metrics unavailable");
        var logger = (Logger) LoggerFactory.getLogger("io.fluxzero.diagnostics.metrics");
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            BatchMetricsDelivery.verifyRecovery(failure, unavailable);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
        var warnings = logs.list.stream().filter(event -> event.getThrowableProxy() instanceof ThrowableProxy proxy
                && (proxy.getThrowable() == unavailable || proxy.getThrowable().getCause() == unavailable)).toList();
        assertEquals(1, warnings.size());
        var warning = warnings.getFirst();
        assertEquals(Level.WARN, warning.getLevel());
        assertTrue(warning.getMarkerList().contains(ignoreMarker));
        assertTrue(warning.getFormattedMessage().contains("batch-metrics"));
    }
}
