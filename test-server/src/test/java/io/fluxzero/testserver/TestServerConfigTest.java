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

package io.fluxzero.testserver;

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestServerConfigTest {
    @Test
    void startsOnCanonicalPortWithoutParsingLosingLegacyPort() throws Exception {
        Fluxzero fluxzero = mock(Fluxzero.class, CALLS_REAL_METHODS);
        when(fluxzero.propertySource()).thenReturn(new SimplePropertySource(Map.of(
                "fluxzero.port", "0", "FLUX_PORT", "invalid")));
        var server = fluxzero.apply(ignored -> TestServer.startServer());
        try {
            assertTrue(server.isStarted());
            assertTrue(((ServerConnector) server.getConnectors()[0]).getLocalPort() > 0);
        } finally {
            server.stop();
        }
    }
}
