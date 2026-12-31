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

package io.fluxzero.common.websocket;

import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.fluxzero.common.websocket.WebSocketTransportFormat.CBOR;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.JSON;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.BINARY;
import static org.junit.jupiter.api.Assertions.*;

class WebSocketCapabilitiesTest {

    @Test
    void protectedErasureRequiresKnownVersionOnTheSendingSession() {
        String header = WebSocketCapabilities.PROTECTED_VALUE_ERASURE_HEADER;
        assertThrows(UnsupportedOperationException.class, () -> WebSocketCapabilities.requireProtectedValueErasure(null));
        assertThrows(UnsupportedOperationException.class, () -> WebSocketCapabilities.requireProtectedValueErasure(Map.of()));
        assertThrows(UnsupportedOperationException.class, () ->
                WebSocketCapabilities.requireProtectedValueErasure(Map.of(header, List.of("1"))));
        assertFalse(WebSocketCapabilities.supportsProtectedValueErasure(Map.of(header, List.of("3"))));
        WebSocketCapabilities.requireProtectedValueErasure(Map.of(header.toLowerCase(), List.of("2")));
    }

    @Test
    void liveMigrationRequiresAnExplicitSupportedVersion() {
        assertFalse(WebSocketCapabilities.supportsLiveModelMigration(null));
        assertFalse(WebSocketCapabilities.supportsLiveModelMigration(Map.of()));
        assertFalse(WebSocketCapabilities.supportsLiveModelMigration(Map.of(
                WebSocketCapabilities.LIVE_MODEL_MIGRATION_VERSION_HEADER, List.of("2"))));
        assertTrue(WebSocketCapabilities.supportsLiveModelMigration(Map.of(
                WebSocketCapabilities.LIVE_MODEL_MIGRATION_VERSION_HEADER.toLowerCase(), List.of("1"))));
    }

    @Test
    void modelOutcomesRequireAnExplicitSupportedVersion() {
        String header = WebSocketCapabilities.MODEL_OUTCOME_VERSION_HEADER;
        assertFalse(WebSocketCapabilities.supportsModelOutcomes(null));
        assertFalse(WebSocketCapabilities.supportsModelOutcomes(Map.of()));
        assertFalse(WebSocketCapabilities.supportsModelOutcomes(Map.of(header, List.of("2"))));
        assertTrue(WebSocketCapabilities.supportsModelOutcomes(Map.of(header.toLowerCase(), List.of("1"))));
    }

    @Test
    void identitySelectionRequiresAnExplicitSupportedVersion() {
        assertFalse(WebSocketCapabilities.supportsModelIdentitySelection(null));
        assertFalse(WebSocketCapabilities.supportsModelIdentitySelection(Map.of()));
        assertFalse(WebSocketCapabilities.supportsModelIdentitySelection(Map.of(
                WebSocketCapabilities.MODEL_IDENTITY_SELECTION_VERSION_HEADER, List.of("2"))));
        assertTrue(WebSocketCapabilities.supportsModelIdentitySelection(Map.of(
                WebSocketCapabilities.MODEL_IDENTITY_SELECTION_VERSION_HEADER.toLowerCase(), List.of("1"))));
    }

    @Test
    void consumerFilteringRequiresAnExplicitSupportedLanguage() {
        assertFalse(WebSocketCapabilities.supportsConsumerFiltering(null));
        assertFalse(WebSocketCapabilities.supportsConsumerFiltering(Map.of()));
        assertFalse(WebSocketCapabilities.supportsConsumerFiltering(Map.of(
                WebSocketCapabilities.CONSUMER_FILTER_VERSIONS_HEADER, List.of("1,unknown"))));
        assertTrue(WebSocketCapabilities.supportsConsumerFiltering(Map.of(
                WebSocketCapabilities.CONSUMER_FILTER_VERSIONS_HEADER.toLowerCase(), List.of("2, 1"))));
    }

    @Test
    void transportFormatsAreSerializedInPreferenceOrder() {
        Map<String, List<String>> headers =
                WebSocketCapabilities.asTransportHeaders(List.of(CBOR, JSON));

        assertEquals(List.of(CBOR, JSON), WebSocketCapabilities.getSupportedTransportFormats(headers));
        assertEquals(CBOR, WebSocketCapabilities.getPreferredTransportFormat(headers).orElseThrow());
    }

    @Test
    void transportFormatParsingIgnoresUnknownValues() {
        Map<String, List<String>> headers = Map.of(
                WebSocketCapabilities.SUPPORTED_TRANSPORT_FORMATS_HEADER, List.of("BINARY_V2, BINARY, CBOR, JSON"));

        assertEquals(List.of(BINARY, CBOR, JSON), WebSocketCapabilities.getSupportedTransportFormats(headers));
    }

    @Test
    void compressionAlgorithmParsingIgnoresUnknownValues() {
        Map<String, List<String>> headers = Map.of(
                WebSocketCapabilities.SUPPORTED_COMPRESSION_ALGORITHMS_HEADER, List.of("BROTLITE, LZ4, ZSTD, GZIP"));

        assertEquals(List.of(CompressionAlgorithm.LZ4, CompressionAlgorithm.ZSTD, CompressionAlgorithm.GZIP),
                     WebSocketCapabilities.getSupportedCompressionAlgorithms(headers));
    }

    @Test
    void selectedTransportFormatIsParsedCaseInsensitivelyByHeaderName() {
        Map<String, List<String>> headers = Map.of(
                WebSocketCapabilities.SELECTED_TRANSPORT_FORMAT_HEADER.toLowerCase(), List.of("JSON"));

        assertEquals(JSON, WebSocketCapabilities.getSelectedTransportFormat(headers).orElseThrow());
    }

    @Test
    void replacedSessionIdIsParsedCaseInsensitivelyByHeaderName() {
        Map<String, List<String>> headers = Map.of(
                WebSocketCapabilities.REPLACES_SESSION_ID_HEADER.toLowerCase(), List.of("old-client_old-runtime"));

        assertEquals("old-client_old-runtime", WebSocketCapabilities.getReplacedSessionId(headers).orElseThrow());
    }
}
