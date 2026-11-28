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

package io.fluxzero.proxy;

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProxyServerConfigTest {
    @Test
    void readsPropertyStyleProxySettingsAndRetainsPreferredAliasOrder() {
        Fluxzero fluxzero = mock(Fluxzero.class, CALLS_REAL_METHODS);
        when(fluxzero.propertySource()).thenReturn(new SimplePropertySource(Map.of(
                "fluxzero.base-url", "ws://localhost:8080", "fluxzero.application.name", "canonical-proxy",
                "fluxzero.namespace", "canonical-namespace", "FLUXZERO_PROJECT_ID", "legacy-namespace",
                "fluxzero.proxy.port", "0", "FLUXZERO_PROXY_PORT", "invalid",
                "fluxzero.proxy.metrics-enabled", "false", "proxy.health.endpoint", "/health-custom",
                "fluxzero.proxy.compression-algorithms", "NONE")));
        var config = fluxzero.apply(ignored -> ProxyServerConfig.fromProperties());
        assertEquals("canonical-proxy", config.applicationName());
        assertEquals("canonical-namespace", config.namespace());
        assertEquals(0, config.port());
        assertEquals(false, config.metricsEnabled());
        assertEquals("/health-custom", config.healthEndpoint());
        assertEquals(java.util.List.of(io.fluxzero.common.serialization.compression.CompressionAlgorithm.NONE),
                     config.supportedCompressionAlgorithms());
    }

    @ParameterizedTest
    @CsvSource(value = {
            "NULL,NULL,8080",
            "NULL,9090,9090",
            "8081,NULL,8081",
            "8081,9090,8081",
            "0,9090,0",
            "8081,invalid,8081",
            "8081,'',8081",
            "8081,2147483648,8081"
    }, nullValues = "NULL")
    void selectsPortBeforeParsing(String preferred, String legacy, int expected) {
        assertEquals(expected, readConfig(preferred, legacy).port());
    }

    @ParameterizedTest
    @CsvSource(value = {
            "invalid,9090",
            "'',9090",
            "2147483648,9090",
            "NULL,invalid",
            "NULL,''",
            "NULL,2147483648"
    }, nullValues = "NULL")
    void rejectsMalformedSelectedPort(String preferred, String legacy) {
        assertThrows(NumberFormatException.class, () -> readConfig(preferred, legacy));
    }

    @ParameterizedTest
    @CsvSource(value = {"-1,9090", "NULL,-1"}, nullValues = "NULL")
    void rejectsNegativeSelectedPort(String preferred, String legacy) {
        assertThrows(IllegalArgumentException.class, () -> readConfig(preferred, legacy));
    }

    private ProxyServerConfig readConfig(String preferred, String legacy) {
        Map<String, String> properties = new HashMap<>();
        properties.put("FLUXZERO_BASE_URL", "ws://localhost:8080");
        if (preferred != null) {
            properties.put("FLUXZERO_PROXY_PORT", preferred);
        }
        if (legacy != null) {
            properties.put("PROXY_PORT", legacy);
        }
        Fluxzero fluxzero = mock(Fluxzero.class, CALLS_REAL_METHODS);
        when(fluxzero.propertySource()).thenReturn(new SimplePropertySource(properties));
        return fluxzero.apply(ignored -> ProxyServerConfig.fromProperties());
    }
}
