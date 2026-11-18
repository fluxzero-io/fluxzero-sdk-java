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

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Utility methods for exchanging Fluxzero websocket client capabilities through handshake headers.
 */
public final class WebSocketCapabilities {
    /** Supported document compression codecs; stored bytes are preserved when the client knows their codec. */
    public static final String SUPPORTED_DOCUMENT_COMPRESSION_HEADER = "Fluxzero-Supported-Document-Compression";
    /** Explicit packed Model membership versions understood by this client (independent of transport format). */
    public static final String SUPPORTED_MODEL_MEMBERSHIP_VERSIONS_HEADER =
            "Fluxzero-Supported-Model-Membership-Versions";
    /** This reader accepts mixed legacy and binary records within one compact Model-event block. */
    public static final String SUPPORTS_MIXED_MODEL_EVENT_BLOCKS_HEADER =
            "Fluxzero-Supports-Mixed-Model-Event-Blocks";
    public static final String SUPPORTED_COMPRESSION_ALGORITHMS_HEADER =
            "Fluxzero-Supported-Compression-Algorithms";
    public static final String SELECTED_COMPRESSION_ALGORITHM_HEADER =
            "Fluxzero-Selected-Compression-Algorithm";
    public static final String SUPPORTED_TRANSPORT_FORMATS_HEADER =
            "Fluxzero-Supported-Transport-Formats";
    public static final String SELECTED_TRANSPORT_FORMAT_HEADER =
            "Fluxzero-Selected-Transport-Format";
    public static final String CLIENT_SESSION_ID_HEADER = "Fluxzero-Client-Session-Id";
    public static final String REPLACES_SESSION_ID_HEADER = "Fluxzero-Replaces-Session-Id";
    public static final String CLIENT_SDK_VERSION_HEADER = "Fluxzero-Client-Sdk-Version";
    public static final String RUNTIME_SESSION_ID_HEADER = "Fluxzero-Runtime-Session-Id";
    public static final String RUNTIME_VERSION_HEADER = "Fluxzero-Runtime-Version";

    /** Managed protected values, conditional release and last-Model erasure. */
    public static final String PROTECTED_VALUE_ERASURE_HEADER = "Fluxzero-Protected-Value-Erasure";

    /** Version 2 carries explicit Model references, including in compact commit batches. */
    public static final String PROTECTED_VALUE_ERASURE_VERSION = "2";

    /** Namespace comparison policy for protected references. Case-only aliases require a known policy for writes. */
    public static final String PROTECTED_VALUE_NAMESPACE_HEADER = "Fluxzero-Protected-Value-Namespace";

    /** True only when the peer advertises the managed value protocol on this session. */
    public static boolean supportsProtectedValueErasure(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream().anyMatch(entry ->
                PROTECTED_VALUE_ERASURE_HEADER.equalsIgnoreCase(entry.getKey())
                && entry.getValue() != null && entry.getValue().contains(PROTECTED_VALUE_ERASURE_VERSION));
    }

    /** Whether the server normalizes namespace identifiers to lowercase before storage. */
    public static boolean usesLowercaseProtectedNamespaces(Map<String, List<String>> headers) {
        return getHeaderValue(headers, PROTECTED_VALUE_NAMESPACE_HEADER).filter("lowercase"::equals).isPresent();
    }

    /** Whether the server confirms that namespace identifiers are case-sensitive. */
    public static boolean usesExactProtectedNamespaces(Map<String, List<String>> headers) {
        return getHeaderValue(headers, PROTECTED_VALUE_NAMESPACE_HEADER).filter("exact"::equals).isPresent();
    }

    /** Reject operations requiring erasure when the current connection did not negotiate it. */
    public static void requireProtectedValueErasure(Map<String, List<String>> headers) {
        if (!supportsProtectedValueErasure(headers)) {
            throw new UnsupportedOperationException("This Runtime does not support protected value erasure");
        }
    }

    /** Published-event replay can materialize directly into its configured Model collections. */
    public static final String LIVE_MODEL_MIGRATION_VERSION_HEADER = "Fluxzero-Live-Model-Migration-Version";

    /** Missing or unknown capability versions never permit live migration materialization. */
    public static boolean supportsLiveModelMigration(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream()
                .filter(entry -> LIVE_MODEL_MIGRATION_VERSION_HEADER.equalsIgnoreCase(entry.getKey()))
                .filter(entry -> entry.getValue() != null)
                .flatMap(entry -> entry.getValue().stream())
                .anyMatch("1"::equals);
    }

    /** Event boundaries include every internal effect of one migrated published event. */
    public static final String MODEL_EVENT_EFFECTS_VERSION_HEADER = "Fluxzero-Model-Event-Effects-Version";

    /** Missing or unknown versions never permit atomic migration-event boundaries. */
    public static boolean supportsModelEventEffects(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream()
                .filter(entry -> MODEL_EVENT_EFFECTS_VERSION_HEADER.equalsIgnoreCase(entry.getKey()))
                .filter(entry -> entry.getValue() != null)
                .flatMap(entry -> entry.getValue().stream())
                .anyMatch("1"::equals);
    }

    /** Explicit primary/alias selection and atomic alias-owner observations understood by the server. */
    public static final String MODEL_IDENTITY_SELECTION_VERSION_HEADER = "Fluxzero-Model-Identity-Selection-Version";

    /** Missing or unknown capability versions never enable explicit identity selection. */
    public static boolean supportsModelIdentitySelection(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream()
                .filter(entry -> MODEL_IDENTITY_SELECTION_VERSION_HEADER.equalsIgnoreCase(entry.getKey()))
                .filter(entry -> entry.getValue() != null)
                .flatMap(entry -> entry.getValue().stream())
                .anyMatch("1"::equals);
    }

    /** A tracking client that can decode compact mixed result batches advertises version 1. */
    public static final String MIXED_TRACKING_RESULTS_HEADER = "Fluxzero-Mixed-Tracking-Results";

    /** Missing and unknown versions retain the original result encoding. */
    public static boolean supportsMixedTrackingResults(Map<String, List<String>> headers) {
        return getHeaderValue(headers, MIXED_TRACKING_RESULTS_HEADER).filter("1"::equals).isPresent();
    }

    /** Filter languages accepted by the server, including live refresh and independent scan/idle boundaries. */
    public static final String CONSUMER_FILTER_VERSIONS_HEADER = "Fluxzero-Consumer-Filter-Versions";

    /** Whether this peer advertises the consumer filter language understood by this SDK. Missing means unsupported. */
    public static boolean supportsConsumerFiltering(Map<String, List<String>> headers) {
        if (headers == null) {
            return false;
        }
        return headers.entrySet().stream()
                .filter(entry -> CONSUMER_FILTER_VERSIONS_HEADER.equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .anyMatch(Integer.toString(io.fluxzero.common.api.tracking.ConsumerFilter.VERSION)::equals);
    }

    /** Highest native message envelope version this peer can read, including packed Model-event blocks. */
    public static final String MESSAGE_ENVELOPE_VERSION_HEADER = "Fluxzero-Message-Envelope-Version";

    /** Routed native envelopes are sent only after an explicit peer capability. Missing means v1. */
    public static boolean supportsRoutedEnvelopes(Map<String, List<String>> headers) {
        if (headers == null) return false;
        return headers.entrySet().stream()
                .filter(entry -> MESSAGE_ENVELOPE_VERSION_HEADER.equalsIgnoreCase(entry.getKey()))
                .filter(entry -> entry.getValue() != null)
                .flatMap(entry -> entry.getValue().stream()).filter(Objects::nonNull)
                .anyMatch(value -> {
                    try { return Integer.parseInt(value.strip()) >= 2; }
                    catch (NumberFormatException ignored) { return false; }
                });
    }

    /** Peer support for one read returning a Model snapshot and its event suffix. */
    public static final String MODEL_RECONSTRUCTION_VERSION_HEADER = "Fluxzero-Model-Reconstruction-Version";

    public static boolean supportsModelReconstruction(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream()
                .filter(e -> MODEL_RECONSTRUCTION_VERSION_HEADER.equalsIgnoreCase(e.getKey()))
                .filter(e -> e.getValue() != null).flatMap(e -> e.getValue().stream()).anyMatch("1"::equals);
    }

    /** Peer support for storing and returning the state that an event gave a Model. */
    public static final String MODEL_OUTCOME_VERSION_HEADER = "Fluxzero-Model-Outcome-Version";

    /** Missing or unknown versions never exchange outcomes: events are then stored and read without them. */
    public static boolean supportsModelOutcomes(Map<String, List<String>> headers) {
        return headers != null && headers.entrySet().stream()
                .filter(entry -> MODEL_OUTCOME_VERSION_HEADER.equalsIgnoreCase(entry.getKey()))
                .filter(entry -> entry.getValue() != null)
                .flatMap(entry -> entry.getValue().stream()).anyMatch("1"::equals);
    }

    private WebSocketCapabilities() {
    }

    /**
     * Serializes the supplied compression capabilities into websocket request headers.
     *
     * @param supportedCompressionAlgorithms ordered list of supported compression algorithms, most preferred first
     * @return websocket request headers representing the supplied capabilities
     */
    public static Map<String, List<String>> asHeaders(Collection<CompressionAlgorithm> supportedCompressionAlgorithms) {
        List<CompressionAlgorithm> algorithms = Optional.ofNullable(supportedCompressionAlgorithms).orElse(List.of())
                .stream().filter(Objects::nonNull).distinct().toList();
        if (algorithms.isEmpty()) {
            return Map.of();
        }
        return Map.of(SUPPORTED_COMPRESSION_ALGORITHMS_HEADER,
                      List.of(algorithms.stream().map(CompressionAlgorithm::name).collect(Collectors.joining(","))));
    }

    /**
     * Serializes the supplied websocket transport formats into websocket request headers.
     *
     * @param supportedTransportFormats ordered list of supported transport formats, most preferred first
     * @return websocket request headers representing the supplied transport capabilities
     */
    public static Map<String, List<String>> asTransportHeaders(
            Collection<WebSocketTransportFormat> supportedTransportFormats) {
        List<WebSocketTransportFormat> formats = Optional.ofNullable(supportedTransportFormats).orElse(List.of())
                .stream().filter(Objects::nonNull).distinct().toList();
        if (formats.isEmpty()) {
            return Map.of();
        }
        return Map.of(SUPPORTED_TRANSPORT_FORMATS_HEADER,
                      List.of(formats.stream().map(WebSocketTransportFormat::name).collect(Collectors.joining(","))));
    }

    /**
     * Extracts the ordered list of compression algorithms from websocket request headers.
     */
    public static List<CompressionAlgorithm> getSupportedCompressionAlgorithms(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return List.of();
        }
        return headers.entrySet().stream()
                .filter(entry -> SUPPORTED_COMPRESSION_ALGORITHMS_HEADER.equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .map(WebSocketCapabilities::parseCompressionAlgorithm)
                .flatMap(Optional::stream)
                .distinct()
                .toList();
    }

    /**
     * Returns the most preferred compression algorithm advertised via request headers, if available.
     */
    public static Optional<CompressionAlgorithm> getPreferredCompressionAlgorithm(Map<String, List<String>> headers) {
        return getSupportedCompressionAlgorithms(headers).stream().findFirst();
    }

    /**
     * Reads the negotiated compression algorithm from handshake headers, returning empty for a missing or
     * unrecognized selection.
     */
    public static Optional<CompressionAlgorithm> getSelectedCompressionAlgorithm(Map<String, List<String>> headers) {
        return getHeaderValue(headers, SELECTED_COMPRESSION_ALGORITHM_HEADER)
                .flatMap(WebSocketCapabilities::parseCompressionAlgorithm);
    }

    /**
     * Extracts the ordered list of websocket transport formats from websocket request headers.
     */
    public static List<WebSocketTransportFormat> getSupportedTransportFormats(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return List.of();
        }
        return headers.entrySet().stream()
                .filter(entry -> SUPPORTED_TRANSPORT_FORMATS_HEADER.equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .map(WebSocketCapabilities::parseTransportFormat)
                .flatMap(Optional::stream)
                .distinct()
                .toList();
    }

    /**
     * Returns the most preferred websocket transport format advertised via request headers, if available.
     */
    public static Optional<WebSocketTransportFormat> getPreferredTransportFormat(Map<String, List<String>> headers) {
        return getSupportedTransportFormats(headers).stream().findFirst();
    }

    /**
     * Reads the negotiated transport format from handshake headers, returning empty for a missing or unrecognized
     * selection.
     */
    public static Optional<WebSocketTransportFormat> getSelectedTransportFormat(Map<String, List<String>> headers) {
        return getHeaderValue(headers, SELECTED_TRANSPORT_FORMAT_HEADER)
                .flatMap(WebSocketCapabilities::parseTransportFormat);
    }

    /**
     * Reads the client's session identifier from handshake headers, if present.
     */
    public static Optional<String> getClientSessionId(Map<String, List<String>> headers) {
        return getHeaderValue(headers, CLIENT_SESSION_ID_HEADER);
    }

    /**
     * Reads the identifier of the session being replaced by this connection, if present.
     */
    public static Optional<String> getReplacedSessionId(Map<String, List<String>> headers) {
        return getHeaderValue(headers, REPLACES_SESSION_ID_HEADER);
    }

    /**
     * Reads the advertised client SDK version from handshake headers, if present.
     */
    public static Optional<String> getClientSdkVersion(Map<String, List<String>> headers) {
        return getHeaderValue(headers, CLIENT_SDK_VERSION_HEADER);
    }

    /**
     * Reads the Runtime session identifier from handshake headers, if present.
     */
    public static Optional<String> getRuntimeSessionId(Map<String, List<String>> headers) {
        return getHeaderValue(headers, RUNTIME_SESSION_ID_HEADER);
    }

    /**
     * Reads the advertised Runtime version from handshake headers, if present.
     */
    public static Optional<String> getRuntimeVersion(Map<String, List<String>> headers) {
        return getHeaderValue(headers, RUNTIME_VERSION_HEADER);
    }

    /**
     * Generates a twelve-character hexadecimal session identifier from a random UUID.
     */
    public static String newShortSessionId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static Optional<CompressionAlgorithm> parseCompressionAlgorithm(String value) {
        try {
            return Optional.of(CompressionAlgorithm.valueOf(value));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<WebSocketTransportFormat> parseTransportFormat(String value) {
        try {
            return Optional.of(WebSocketTransportFormat.valueOf(value));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> getHeaderValue(Map<String, List<String>> headers, String headerName) {
        if (headers == null || headers.isEmpty()) {
            return Optional.empty();
        }
        return headers.entrySet().stream()
                .filter(entry -> headerName.equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .findFirst();
    }
}
