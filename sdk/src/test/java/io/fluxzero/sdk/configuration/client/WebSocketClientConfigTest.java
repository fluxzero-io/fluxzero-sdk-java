/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.configuration.client;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.fluxzero.common.MessageType.CUSTOM;
import static io.fluxzero.sdk.configuration.ApplicationProperties.CLIENT_ID_PROPERTY;
import static io.fluxzero.sdk.configuration.ApplicationProperties.LEGACY_CLIENT_ID_PROPERTY;
import static io.fluxzero.sdk.configuration.ApplicationProperties.LEGACY_TASK_ID_PROPERTY;
import static io.fluxzero.sdk.configuration.ApplicationProperties.TASK_ID_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSocketClientConfigTest {
    @Test
    void replaySessionsFollowOnlyTheEventDefaultAndAllowOverrides() {
        String version = "fluxzero.defaults.version";
        String property = "fluxzero.tracking.event.replaySessions";
        assertEquals(1, eventReplayCount(Map.of()));
        assertEquals(1, eventReplayCount(Map.of(version, "2026.01.01")));
        assertEquals(1, eventReplayCount(Map.of(version, "2026.12.22")));
        assertEquals(0, eventReplayCount(Map.of(property, "0")));
        assertEquals(0, eventReplayCount(Map.of(version, "2026.01.01", property, "0")));
        assertEquals(1, eventReplayCount(Map.of(version, "2027.01.01")));
        assertEquals(0, eventReplayCount(Map.of(version, "2027.01.01", property, "0")));
        assertEquals(1, eventReplayCount(Map.of(version, "2026.12.22", property, "1")));
        assertEquals(2, eventReplayCount(Map.of("FLUXZERO_TRACKING_EVENT_REPLAY_SESSIONS", "2")));
        assertThrows(IllegalArgumentException.class, () -> eventReplayCount(Map.of(version, "invalid")));
        assertThrows(IllegalArgumentException.class, () -> eventReplayCount(Map.of(property, "-1")));
        assertThrows(IllegalArgumentException.class, () -> eventReplayCount(Map.of(property, "3")));
        assertThrows(IllegalArgumentException.class, () -> eventReplayCount(Map.of(property, "true")));
        var config = clientConfig(Map.of());
        for (MessageType type : MessageType.values()) {
            var tracking = config.getTrackingConfigs().get(type);
            assertEquals(1, tracking.getSessions());
            assertEquals(type == MessageType.EVENT ? 1 : 0, tracking.getReplaySessions());
        }
        var events = config.getTrackingConfigs().get(MessageType.EVENT);
        var disabled = config.withTrackingConfig(MessageType.EVENT, events.toBuilder().replaySessions(0).build());
        assertEquals(0, disabled.toBuilder().build().getTrackingConfigs().get(MessageType.EVENT).getReplaySessions());
        assertEquals(1, events.getReplaySessions());
    }

    private static int eventReplayCount(Map<String, String> properties) {
        return clientConfig(properties).getTrackingConfigs().get(MessageType.EVENT).getReplaySessions();
    }

    @Test
    void replaySessionsRespectApplicationLocalSources() {
        withProperties(Map.of("fluxzero.tracking.event.replaySessions", "2"), () -> {
            assertEquals(2, clientConfig().getTrackingConfigs().get(MessageType.EVENT).getReplaySessions());
            assertEquals(1, eventReplayCount(Map.of()));
            assertEquals(0, eventReplayCount(Map.of("fluxzero.tracking.event.replaySessions", "0")));
        });
    }

    @Test
    void replaySessionsAreOptInAndDoNotResizeOrdinarySessions() {
        var config = WebSocketClient.ClientConfig.builder().name("test").runtimeBaseUrl("ws://localhost:1").build();
        assertEquals(1, config.getTrackingConfigs().get(MessageType.EVENT).getReplaySessions());
        var original = config.getTrackingConfigs().get(CUSTOM);
        assertEquals(0, original.getReplaySessions());
        var changed = config.withTrackingConfig(CUSTOM, original.toBuilder().replaySessions(2).build());
        assertEquals(2, changed.getTrackingConfigs().get(CUSTOM).getReplaySessions());
        assertEquals(original.getSessions(), changed.getTrackingConfigs().get(CUSTOM).getSessions());
        assertEquals(0, config.getTrackingConfigs().get(CUSTOM).getReplaySessions());
        for (int count : new int[]{-1, 3}) {
            assertThrows(IllegalArgumentException.class,
                         () -> WebSocketClient.newInstance(config.withTrackingConfig(
                                 CUSTOM, original.toBuilder().replaySessions(count).build())));
        }
    }

    @Test
    void preferredNamespaceStillWinsOverLegacyNameInHigherPrioritySource() {
        var preferred = new SimplePropertySource(Map.of(
                "fluxzero.base-url", "ws://localhost:8080", "fluxzero.application.name", "app",
                "fluxzero.namespace", "preferred"));
        var legacy = new SimplePropertySource(Map.of("FLUXZERO_PROJECT_ID", "legacy"));
        assertEquals("preferred",
                WebSocketClient.ClientConfig.fromProperties(legacy.andThen(preferred)).getNamespace());
        assertEquals("preferred",
                WebSocketClient.ClientConfig.fromProperties(preferred.andThen(legacy)).getNamespace());
        assertEquals("programmatic", WebSocketClient.ClientConfig.fromProperties(legacy.andThen(preferred))
                .toBuilder().namespace("programmatic").build().getNamespace());
    }

    @Test
    void canonicalConnectionValuesRemainApplicationLocalAndDecryptNormally() {
        var encryption = new io.fluxzero.common.encryption.DefaultEncryption();
        var source = new io.fluxzero.common.application.DecryptingPropertySource(new SimplePropertySource(Map.of(
                "fluxzero.base-url", encryption.encrypt("ws://localhost:8080"),
                "fluxzero.application.name", "first-app",
                "fluxzero.namespace", "first-namespace")), encryption);
        withProperties(Map.of("fluxzero.application.name", "unrelated", "fluxzero.namespace", "unrelated"), () -> {
            var config = WebSocketClient.ClientConfig.fromProperties(source);
            assertEquals("first-app", config.getName());
            assertEquals("first-namespace", config.getNamespace());
            assertEquals("ws://localhost:8080", config.getRuntimeBaseUrl());
        });
    }


    @Test
    void propertyStyleConnectionSettingsWorkWithExplicitSourcesAndBuilderDefaults() {
        Map<String, String> properties = Map.of(
                "fluxzero.base-url", "ws://localhost:8080",
                "fluxzero.application.name", "canonical-app",
                "fluxzero.application.id", "canonical-application",
                "fluxzero.namespace", "canonical-namespace",
                "fluxzero.client.id", "canonical-client");
        var explicit = WebSocketClient.ClientConfig.fromProperties(new SimplePropertySource(properties));
        assertEquals("ws://localhost:8080", explicit.getRuntimeBaseUrl());
        assertEquals("canonical-app", explicit.getName());
        assertEquals("canonical-application", explicit.getApplicationId());
        assertEquals("canonical-namespace", explicit.getNamespace());
        assertEquals("canonical-client", explicit.getId());
        withProperties(properties, () -> {
            var defaults = WebSocketClient.ClientConfig.builder().build();
            assertEquals(explicit.getRuntimeBaseUrl(), defaults.getRuntimeBaseUrl());
            assertEquals(explicit.getName(), defaults.getName());
            assertEquals(explicit.getApplicationId(), defaults.getApplicationId());
            assertEquals(explicit.getNamespace(), defaults.getNamespace());
            assertEquals(explicit.getId(), defaults.getId());
        });
    }


    @Test
    void shutdownRejectsObservationsEvenForUnusedTopics() {
        var client = WebSocketClient.newInstance(clientConfigBuilder().build());
        client.shutDown();
        assertThrows(IllegalStateException.class, () -> client.monitorPublishing(CUSTOM, "unused", ignored -> {}));
        assertThrows(IllegalStateException.class, () -> client.monitorTracking(CUSTOM, "unused", ignored -> {}));
    }

    @Test
    void directClientDeliveryPolicyBelongsToItsExplicitPropertySource() {
        String property = io.fluxzero.sdk.configuration.ApplicationProperties.DEFAULT_DELIVERY_GUARANTEE_PROPERTY;
        var first = clientConfig(Map.of(property, "STORED"));
        var second = clientConfig(Map.of(property, "NONE"));
        assertEquals(io.fluxzero.common.Guarantee.STORED, first.getDefaultGuarantee());
        assertEquals(io.fluxzero.common.Guarantee.NONE, second.getDefaultGuarantee());
        assertEquals(io.fluxzero.common.Guarantee.STORED,
                     first.toBuilder().namespace("other").build().getDefaultGuarantee());
        assertThrows(IllegalArgumentException.class, () -> WebSocketClient.newInstance(
                first.toBuilder().defaultGuarantee(io.fluxzero.common.Guarantee.DEFAULT).build()));
    }

    @Test
    void taskIdentityPrefixesUniqueClientInstanceIds() {
        withProperties(Map.of(TASK_ID_PROPERTY, "task-123"), () -> {
            WebSocketClient.ClientConfig first = clientConfig();
            WebSocketClient.ClientConfig second = clientConfig();

            assertTrue(first.getId().startsWith("task-123_"));
            assertTrue(second.getId().startsWith("task-123_"));
            assertNotEquals(first.getId(), second.getId());
            assertDoesNotThrow(() -> UUID.fromString(first.getId().substring("task-123_".length())));
        });
    }

    @Test
    void legacyTaskIdentityAlsoPrefixesClientInstanceId() {
        withProperties(Map.of(LEGACY_TASK_ID_PROPERTY, "legacy-task"),
                       () -> assertTrue(clientConfig().getId().startsWith("legacy-task_")));
    }

    @Test
    void configuredClientIdTakesPrecedenceOverTaskIdentity() {
        withProperties(Map.of(CLIENT_ID_PROPERTY, " client-instance ", TASK_ID_PROPERTY, "task-123"),
                       () -> assertEquals("client-instance", clientConfig().getId()));
    }

    @Test
    void legacyConfiguredClientIdTakesPrecedenceOverTaskIdentity() {
        withProperties(Map.of(LEGACY_CLIENT_ID_PROPERTY, "legacy-client", TASK_ID_PROPERTY, "task-123"),
                       () -> assertEquals("legacy-client", clientConfig().getId()));
    }

    @Test
    void blankConfiguredClientIdFallsBackToTaskPrefixedIdentity() {
        withProperties(Map.of(CLIENT_ID_PROPERTY, " \t ", TASK_ID_PROPERTY, "task-123"),
                       () -> assertTrue(clientConfig().getId().startsWith("task-123_")));
    }

    @Test
    void explicitBuilderClientIdTakesPrecedenceOverConfiguredIdentity() {
        withProperties(Map.of(CLIENT_ID_PROPERTY, "configured", TASK_ID_PROPERTY, "task-123"),
                       () -> assertEquals("explicit", clientConfigBuilder().id("explicit").build().getId()));
    }

    @Test
    void derivedConfigurationRetainsClientInstanceId() {
        withProperties(Map.of(TASK_ID_PROPERTY, "task-123"), () -> {
            WebSocketClient.ClientConfig original = clientConfig();

            assertEquals(original.getId(), original.toBuilder().namespace("other").build().getId());
        });
    }

    @Test
    void generatesUuidWithoutConfiguredClientOrTaskIdentity() {
        withProperties(Map.of(), () -> assertDoesNotThrow(() -> UUID.fromString(clientConfig().getId())));
    }

    @Test
    void defaultsToBoundedRuntimeWebSocketCapacity() {
        withProperties(Map.of(), () -> {
            WebSocketClient.ClientConfig config = clientConfig();

            assertEquals(3, config.getMaxConcurrentRuntimeWebSocketMessages());
            assertEquals(128, config.getMaxRetainedRuntimeWebSocketMessages());
            assertEquals(64L * 1024 * 1024, config.getMaxRetainedRuntimeWebSocketBytes());
            assertEquals(8, config.getMaxConcurrentRuntimeResultCompletions());
            assertEquals(Duration.ZERO, config.getRuntimeIngressStallCloseTimeout());
        });
    }

    @Test
    void aggregateHistoryByteLimitUsesVersionedDefaultAndExplicitOverrides() {
        assertEquals(0L, clientConfig(Map.of()).getAggregateHistoryMaxFetchBytes());
        assertEquals(0L, clientConfig(Map.of("fluxzero.defaults.version", "2026.09.09"))
                .getAggregateHistoryMaxFetchBytes());
        assertEquals(100L * 1024 * 1024,
                     clientConfig(Map.of("fluxzero.defaults.version", "2026.09.10"))
                             .getAggregateHistoryMaxFetchBytes());
        assertEquals(100L * 1024 * 1024,
                     clientConfig(Map.of("fluxzero.defaults.version", "2027.01.01"))
                             .getAggregateHistoryMaxFetchBytes());
        assertEquals(0L, clientConfig(Map.of(
                "fluxzero.defaults.version", "2027.01.01",
                WebSocketClient.ClientConfig.AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY, " 0 "))
                .getAggregateHistoryMaxFetchBytes());
        assertEquals(1234L, clientConfig(Map.of(
                WebSocketClient.ClientConfig.AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY, "1234"))
                .getAggregateHistoryMaxFetchBytes());
        assertEquals(5678L, clientConfigBuilder(Map.of(
                WebSocketClient.ClientConfig.AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY, "1234"))
                .aggregateHistoryMaxFetchBytes(5678L).build().getAggregateHistoryMaxFetchBytes());
    }

    @Test
    void aggregateHistoryByteLimitUsesApplicationLocalPropertySource() {
        withProperties(Map.of("fluxzero.defaults.version", "2027.01.01",
                              WebSocketClient.ClientConfig.AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY, "9999"),
                       () -> {
                           assertEquals(0L, clientConfig(Map.of("fluxzero.defaults.version", "2026.09.09"))
                                   .getAggregateHistoryMaxFetchBytes());
                           assertEquals(1234L, clientConfig(Map.of(
                                   WebSocketClient.ClientConfig.AGGREGATE_HISTORY_MAX_FETCH_BYTES_PROPERTY, "1234"))
                                   .getAggregateHistoryMaxFetchBytes());
                       });
    }

    @Test
    void readsCanonicalRuntimeIngressProperties() {
        withProperties(Map.of(
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_MESSAGES_PROPERTY, "2",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_MESSAGES_PROPERTY, "11",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_BYTES_PROPERTY, "8388608",
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_RESULT_COMPLETIONS_PROPERTY, "5",
                WebSocketClient.ClientConfig.RUNTIME_INGRESS_STALL_CLOSE_TIMEOUT_PROPERTY, "PT45S"), () -> {
            WebSocketClient.ClientConfig config = clientConfig();

            assertEquals(2, config.getMaxConcurrentRuntimeWebSocketMessages());
            assertEquals(11, config.getMaxRetainedRuntimeWebSocketMessages());
            assertEquals(8L * 1024 * 1024, config.getMaxRetainedRuntimeWebSocketBytes());
            assertEquals(5, config.getMaxConcurrentRuntimeResultCompletions());
            assertEquals(Duration.ofSeconds(45), config.getRuntimeIngressStallCloseTimeout());
        });
    }

    @Test
    void canonicalRuntimeIngressPropertiesTakePrecedenceOverWebSocketAliases() {
        withProperties(Map.of(
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_MESSAGES_PROPERTY, "2",
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_ALIAS, "4",
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY, "6"),
                       () -> assertEquals(2, clientConfig().getMaxConcurrentRuntimeWebSocketMessages()));
    }

    @Test
    void readsDottedWebSocketAliases() {
        withProperties(Map.of(
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_ALIAS, "2",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_ALIAS, "12",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_ALIAS, "4194304"), () -> {
            WebSocketClient.ClientConfig config = clientConfig();

            assertEquals(2, config.getMaxConcurrentRuntimeWebSocketMessages());
            assertEquals(12, config.getMaxRetainedRuntimeWebSocketMessages());
            assertEquals(4L * 1024 * 1024, config.getMaxRetainedRuntimeWebSocketBytes());
        });
    }

    @Test
    void readsRuntimeWebSocketCapacityFromApplicationProperties() {
        withProperties(Map.of(
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY, "2",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY, "11",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_PROPERTY, "8388608"), () -> {
            WebSocketClient.ClientConfig config = clientConfig();

            assertEquals(2, config.getMaxConcurrentRuntimeWebSocketMessages());
            assertEquals(11, config.getMaxRetainedRuntimeWebSocketMessages());
            assertEquals(8L * 1024 * 1024, config.getMaxRetainedRuntimeWebSocketBytes());
        });
    }

    @Test
    void explicitRuntimeWebSocketCapacityOverridesApplicationProperties() {
        withProperties(Map.of(
                WebSocketClient.ClientConfig.MAX_CONCURRENT_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY, "2",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_MESSAGES_PROPERTY, "11",
                WebSocketClient.ClientConfig.MAX_RETAINED_RUNTIME_WEBSOCKET_BYTES_PROPERTY, "8388608"), () -> {
            WebSocketClient.ClientConfig config = clientConfigBuilder()
                    .maxConcurrentRuntimeWebSocketMessages(4)
                    .maxRetainedRuntimeWebSocketMessages(28)
                    .maxRetainedRuntimeWebSocketBytes(32L * 1024 * 1024)
                    .build();

            assertEquals(4, config.getMaxConcurrentRuntimeWebSocketMessages());
            assertEquals(28, config.getMaxRetainedRuntimeWebSocketMessages());
            assertEquals(32L * 1024 * 1024, config.getMaxRetainedRuntimeWebSocketBytes());
        });
    }

    @Test
    void rejectsInvalidRuntimeWebSocketCapacityAtClientConstruction() {
        IllegalArgumentException concurrencyError = assertThrows(IllegalArgumentException.class,
                                                                  () -> WebSocketClient.newInstance(
                                                                          clientConfigBuilder()
                                                                                  .maxConcurrentRuntimeWebSocketMessages(0)
                                                                                  .build()));
        IllegalArgumentException messageError = assertThrows(IllegalArgumentException.class,
                                                              () -> WebSocketClient.newInstance(
                                                                      clientConfigBuilder()
                                                                              .maxConcurrentRuntimeWebSocketMessages(4)
                                                                              .maxRetainedRuntimeWebSocketMessages(3)
                                                                              .build()));
        IllegalArgumentException byteError = assertThrows(IllegalArgumentException.class,
                                                           () -> WebSocketClient.newInstance(
                                                                   clientConfigBuilder()
                                                                           .maxRetainedRuntimeWebSocketBytes(0)
                                                                           .build()));
        IllegalArgumentException completionError = assertThrows(IllegalArgumentException.class,
                                                                 () -> WebSocketClient.newInstance(
                                                                         clientConfigBuilder()
                                                                                 .maxConcurrentRuntimeResultCompletions(0)
                                                                                 .build()));
        IllegalArgumentException stallError = assertThrows(IllegalArgumentException.class,
                                                            () -> WebSocketClient.newInstance(
                                                                    clientConfigBuilder()
                                                                            .runtimeIngressStallCloseTimeout(
                                                                                    Duration.ofSeconds(-1))
                                                                            .build()));
        IllegalArgumentException aggregateHistoryError = assertThrows(IllegalArgumentException.class,
                                                                       () -> WebSocketClient.newInstance(
                                                                               clientConfigBuilder()
                                                                                       .aggregateHistoryMaxFetchBytes(-1L)
                                                                                       .build()));

        assertTrue(concurrencyError.getMessage().contains("maxConcurrentRuntimeWebSocketMessages"));
        assertTrue(messageError.getMessage().contains("maxRetainedRuntimeWebSocketMessages"));
        assertTrue(byteError.getMessage().contains("maxRetainedRuntimeWebSocketBytes"));
        assertTrue(completionError.getMessage().contains("maxConcurrentRuntimeResultCompletions"));
        assertTrue(stallError.getMessage().contains("runtimeIngressStallCloseTimeout"));
        assertTrue(aggregateHistoryError.getMessage().contains("aggregateHistoryMaxFetchBytes"));
    }

    @Test
    void acceptsZeroPendingCapacityAndIntegerLimitWithoutOverflow() {
        assertDoesNotThrow(() -> WebSocketClient.newInstance(clientConfigBuilder()
                                                                      .maxConcurrentRuntimeWebSocketMessages(
                                                                              Integer.MAX_VALUE)
                                                                      .maxRetainedRuntimeWebSocketMessages(
                                                                              Integer.MAX_VALUE)
                                                                      .maxRetainedRuntimeWebSocketBytes(Long.MAX_VALUE)
                                                                      .build()));
    }

    @Test
    void defaultsToExistingMaxInFlightWebSocketBytesWhenPropertyIsUnset() {
        withProperties(Map.of(), () -> assertEquals(
                WebSocketClient.ClientConfig.DEFAULT_MAX_IN_FLIGHT_WEBSOCKET_BYTES,
                clientConfig().getMaxInFlightWebSocketBytes()));
    }

    @Test
    void readsMaxInFlightWebSocketBytesFromApplicationProperties() {
        withProperties(Map.of(WebSocketClient.ClientConfig.MAX_IN_FLIGHT_WEBSOCKET_BYTES_PROPERTY, "4096"),
                       () -> assertEquals(4096, clientConfig().getMaxInFlightWebSocketBytes()));
    }

    @Test
    void explicitMaxInFlightWebSocketBytesOverridesApplicationProperty() {
        withProperties(Map.of(WebSocketClient.ClientConfig.MAX_IN_FLIGHT_WEBSOCKET_BYTES_PROPERTY, "4096"),
                       () -> assertEquals(8192, clientConfigBuilder()
                               .maxInFlightWebSocketBytes(8192)
                               .build()
                               .getMaxInFlightWebSocketBytes()));
    }

    private static WebSocketClient.ClientConfig clientConfig() {
        return clientConfigBuilder().build();
    }

    private static WebSocketClient.ClientConfig.ClientConfigBuilder clientConfigBuilder() {
        return WebSocketClient.ClientConfig.builder()
                .name("test-app")
                .runtimeBaseUrl("ws://localhost");
    }

    private static WebSocketClient.ClientConfig clientConfig(Map<String, String> properties) {
        return WebSocketClient.ClientConfig.fromProperties(propertySource(properties));
    }

    private static WebSocketClient.ClientConfig.ClientConfigBuilder clientConfigBuilder(
            Map<String, String> properties) {
        return WebSocketClient.ClientConfig.fromProperties(propertySource(properties)).toBuilder();
    }

    private static SimplePropertySource propertySource(Map<String, String> properties) {
        Map<String, String> source = new HashMap<>(properties);
        source.put("FLUXZERO_APPLICATION_NAME", "test-app");
        source.put("FLUXZERO_BASE_URL", "ws://localhost");
        return new SimplePropertySource(source);
    }

    private static void withProperties(Map<String, String> properties, Runnable task) {
        Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(ignored -> new SimplePropertySource(properties))
                .disableShutdownHook()
                .disableKeepalive()
                .build(LocalClient.newInstance());
        try {
            fluxzero.execute(ignored -> task.run());
        } finally {
            fluxzero.close(true);
        }
    }
}
