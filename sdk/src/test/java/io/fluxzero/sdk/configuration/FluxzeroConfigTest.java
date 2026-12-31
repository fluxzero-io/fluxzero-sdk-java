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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.caching.AdaptiveObjectCache;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.ModelConflictResolver;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.persisting.caching.SoftReferenceCache;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.util.Map;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.QUERY;
import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.ASYNC;
import static io.fluxzero.sdk.tracking.ConsumerHandlingMode.SYNC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FluxzeroConfigTest {

    @Test
    void retryModelDefaultDoesNotDependOnTheDefaultsVersion() {
        for (String version : java.util.List.of("", "2026.09.08", "2026.09.09", "2027.01.01")) {
            DefaultFluxzero.Builder builder = DefaultFluxzero.builder();
            builder.replacePropertySource(ignored -> new SimplePropertySource(
                    Map.of(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version)));
            assertEquals(ModelConflictPolicy.RETRY, builder.configuredModelConflictPolicy(), version);
        }
    }

    @Test
    void explicitModelPolicyOverridesTheDefaultRegardlessOfDefaultsVersion() {
        for (String version : java.util.List.of("2020.01.01", "2027.01.01")) {
            for (ModelConflictPolicy policy : ModelConflictPolicy.values()) {
                DefaultFluxzero.Builder builder = DefaultFluxzero.builder();
                builder.replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version,
                        "fluxzero.model.conflictPolicy", policy.name())));
                assertEquals(ModelConflictPolicy.resolve(policy), builder.configuredModelConflictPolicy());
            }
        }
    }

    @Test
    void automaticModelRoutingIsVersionedAndExplicitlyOverridable() {
        for (String version : java.util.List.of("", "2026.09.09", "2026.09.10", "2027.01.01")) {
            DefaultFluxzero.Builder builder = DefaultFluxzero.builder();
            builder.replacePropertySource(ignored -> new SimplePropertySource(
                    Map.of(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version)));
            assertEquals(version.equals("2026.09.10") || version.equals("2027.01.01"),
                         builder.configuredAutomaticModelRouting(), version);
            for (boolean enabled : java.util.List.of(false, true)) {
                builder.replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, version,
                        "fluxzero.model.automaticRouting", Boolean.toString(enabled))));
                assertEquals(enabled, builder.configuredAutomaticModelRouting());
            }
        }
    }

    @Test
    void invalidModelDefaultsVersionFailsConfiguration() {
        DefaultFluxzero.Builder builder = DefaultFluxzero.builder();
        builder.replacePropertySource(ignored -> new SimplePropertySource(
                Map.of(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "invalid")));
        assertThrows(IllegalArgumentException.class, builder::configuredAutomaticModelRouting);
    }

    @Test
    void modelConflictPropertiesSupplyApplicationDefaults() {
        DefaultFluxzero.Builder builder =
                DefaultFluxzero.builder();
        builder.replacePropertySource(existing ->
                new SimplePropertySource(
                        Map.of(
                                "fluxzero.model.conflictPolicy",
                                "retry",
                                "fluxzero.model.maxConflictRetries",
                                "7"))
                        .andThen(existing));

        assertEquals(ModelConflictPolicy.RETRY,
                     builder.configuredModelConflictPolicy());
        assertEquals(7,
                     builder.configuredMaxModelConflictRetries());
    }

    @ParameterizedTest
    @CsvSource({"fluxzero.model.conflictPolicy, sometimes",
            "fluxzero.model.maxConflictRetries, -1", "fluxzero.model.maxConflictRetries, some"})
    void anInvalidModelSettingIsRefusedByName(String property, String value) {
        DefaultFluxzero.Builder builder = DefaultFluxzero.builder();
        builder.replacePropertySource(ignored -> new SimplePropertySource(Map.of(property, value)));
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class, () -> builder.build(LocalClient.newInstance()));
        assertTrue(error.getMessage().contains(property), error.getMessage());
    }

    @Test
    void explicitModelConflictConfigurationOverridesProperties() {
        DefaultFluxzero.Builder builder =
                DefaultFluxzero.builder();
        builder.replacePropertySource(existing ->
                new SimplePropertySource(
                        Map.of(
                                "fluxzero.model.conflictPolicy",
                                "retry",
                                "fluxzero.model.maxConflictRetries",
                                "7"))
                        .andThen(existing));
        builder.configureModelConflictHandling(
                ModelConflictPolicy.FAIL,
                ModelConflictResolver.fail(),
                2);

        assertEquals(ModelConflictPolicy.FAIL,
                     builder.configuredModelConflictPolicy());
        assertEquals(2,
                     builder.configuredMaxModelConflictRetries());
    }

    @Test
    void automaticModelHandlingUsesPropertyUnlessBuilderOverridesIt() {
        DefaultFluxzero.Builder builder =
                DefaultFluxzero.builder();
        builder.replacePropertySource(existing ->
                new SimplePropertySource(
                        Map.of(
                                "fluxzero.model.automaticHandling",
                                "disabled"))
                        .andThen(existing));

        assertEquals(AutomaticModelHandling.DISABLED,
                     builder.configuredAutomaticModelHandling());
        builder.configureAutomaticModelHandling(
                AutomaticModelHandling.ENABLED);
        assertEquals(AutomaticModelHandling.ENABLED,
                     builder.configuredAutomaticModelHandling());
    }

    @Test
    void graphProjectionCompletionUsesPropertyUnlessBuilderOverridesIt() {
        DefaultFluxzero.Builder builder =
                DefaultFluxzero.builder();
        builder.replacePropertySource(existing ->
                new SimplePropertySource(
                        Map.of(
                                "fluxzero.model.graphProjectionCompletion",
                                "await"))
                        .andThen(existing));

        assertEquals(GraphProjectionCompletion.AWAIT,
                     builder.configuredGraphProjectionCompletion());
        builder.configureGraphProjectionCompletion(
                GraphProjectionCompletion.ASYNC);
        assertEquals(GraphProjectionCompletion.ASYNC,
                     builder.configuredGraphProjectionCompletion());
    }

    @Test
    void globalWebSocketMetricSettingControlsAutomaticClientMetrics() {
        WebSocketClient enabled = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                                                                      .name("enabled")
                                                                      .runtimeBaseUrl("ws://localhost")
                                                                      .build());
        WebSocketClient disabled = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                                                                       .name("disabled")
                                                                       .runtimeBaseUrl("ws://localhost")
                                                                       .disableMetrics(true)
                                                                       .build());

        assertTrue(DefaultFluxzero.Builder.clientMetricsEnabled(enabled));
        assertFalse(DefaultFluxzero.Builder.clientMetricsEnabled(disabled));
    }

    @Test
    void testAddConsumerWithExistingNameNotAllowed() {
        ConsumerConfiguration config1 =
                ConsumerConfiguration.builder().name("test").build();
        ConsumerConfiguration config2 =
                ConsumerConfiguration.builder().name("test").build();
        assertThrows(IllegalArgumentException.class, () -> DefaultFluxzero.builder()
                .addConsumerConfiguration(config1, QUERY)
                .addConsumerConfiguration(config2, QUERY));
    }

    @Test
    void testAddConsumerWithExistingNameAllowedIfDifferentMessageType() {
        ConsumerConfiguration config1 =
                ConsumerConfiguration.builder().name("test").build();
        ConsumerConfiguration config2 =
                ConsumerConfiguration.builder().name("test").build();
        DefaultFluxzero.builder()
                .addConsumerConfiguration(config1, QUERY)
                .addConsumerConfiguration(config2, COMMAND);
    }

    @Test
    void typeAliasesCanBeConfiguredOnBuilder() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .addTypeAliases(Map.of("legacy.First", "current.First", "legacy.Second", "current.Second"))
                .addPackageAliases(Map.of("host.example", "io.example", "old.example", "new.example"))
                .build(LocalClient.newInstance())) {
            assertEquals("current.First", fluxzero.serializer().upcastType("legacy.First"));
            assertEquals("current.Second", fluxzero.serializer().upcastType("legacy.Second"));
            assertEquals("io.example.Type", fluxzero.serializer().upcastType("host.example.Type"));
            assertEquals("new.example.Type", fluxzero.serializer().upcastType("old.example.Type"));
        }
    }

    @Test
    void typeAliasesCanBeConfiguredByProperty() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        FluxzeroBuilder.TYPE_ALIASES_PROPERTY,
                        "legacy.Type=current.Type, host.example.*=io.example.*")))
                .build(LocalClient.newInstance())) {
            assertEquals("current.Type", fluxzero.serializer().upcastType("legacy.Type"));
            assertEquals("io.example.sub.Type", fluxzero.serializer().upcastType("host.example.sub.Type"));
        }
    }

    @Test
    void builderTypeAliasOverridesPropertyAlias() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        FluxzeroBuilder.TYPE_ALIASES_PROPERTY, "legacy.Type=property.Type")))
                .addTypeAlias("legacy.Type", "builder.Type")
                .build(LocalClient.newInstance())) {
            assertEquals("builder.Type", fluxzero.serializer().upcastType("legacy.Type"));
        }
    }

    @Test
    void typeAliasesApplyToDistinctConfiguredSerializers() {
        JacksonSerializer serializer = new JacksonSerializer();
        JacksonSerializer snapshotSerializer = new JacksonSerializer();
        JacksonSerializer documentSerializer = new JacksonSerializer();
        try (Fluxzero ignored = DefaultFluxzero.builder()
                .replaceSerializer(serializer)
                .replaceSnapshotSerializer(snapshotSerializer)
                .replaceDocumentSerializer(documentSerializer)
                .addPackageAlias("host.example", "io.example")
                .build(LocalClient.newInstance())) {
            assertEquals("io.example.Type", serializer.upcastType("host.example.Type"));
            assertEquals("io.example.Type", snapshotSerializer.upcastType("host.example.Type"));
            assertEquals("io.example.Type", documentSerializer.upcastType("host.example.Type"));
        }
    }

    @Test
    void invalidTypeAliasPropertyFailsDuringBuild() {
        var builder = DefaultFluxzero.builder()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        FluxzeroBuilder.TYPE_ALIASES_PROPERTY, "host.example.*=io.example.Type")));

        assertThrows(IllegalArgumentException.class, () -> builder.build(LocalClient.newInstance()));
    }

    @Test
    void publicationDepthIsExposedByConfiguration() {
        FluxzeroConfiguration configuration = DefaultFluxzero.builder().setMaxPublicationDepth(42);

        assertEquals(42, configuration.maxPublicationDepth());
    }

    @Test
    void publicationDepthDefaultCanBeConfiguredByProperty() {
        FluxzeroConfiguration configuration = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        "fluxzero.maxPublicationDepth", "37")).andThen(existing));

        assertEquals(37, configuration.maxPublicationDepth());
    }

    @Test
    void missingProtectedDataPolicyCanBeConfiguredByProperty() {
        FluxzeroConfiguration configuration = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        MissingProtectedDataPolicy.PROPERTY, "warn")).andThen(existing));

        assertEquals(MissingProtectedDataPolicy.WARN, configuration.onMissingProtectedData());
    }

    @Test
    void explicitMissingProtectedDataPolicyOverridesProperty() {
        FluxzeroConfiguration configuration = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        MissingProtectedDataPolicy.PROPERTY, "skip")).andThen(existing))
                .onMissingProtectedData(MissingProtectedDataPolicy.HANDLE);

        assertEquals(MissingProtectedDataPolicy.HANDLE, configuration.onMissingProtectedData());
    }

    @Test
    void defaultMaxFetchBytesCanBeConfiguredByPropertySource() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .addConsumerConfiguration(ConsumerConfiguration.builder().name("custom").build(), COMMAND)
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ConsumerConfiguration.MAX_FETCH_BYTES_PROPERTY, "4096")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertEquals(ConsumerConfiguration.USE_DEFAULT_MAX_FETCH_BYTES,
                         fluxzero.configuration().defaultConsumerConfigurations()
                                 .get(COMMAND).getMaxFetchBytes());
            assertEquals(ConsumerConfiguration.USE_DEFAULT_MAX_FETCH_BYTES,
                         fluxzero.configuration().customConsumerConfigurations()
                                 .get(COMMAND).getFirst().getMaxFetchBytes());
            long defaultMaxFetchBytes = fluxzero.apply(fc -> fc.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).effectiveMaxFetchBytes());
            long customMaxFetchBytes = fluxzero.apply(fc -> fc.configuration().customConsumerConfigurations()
                    .get(COMMAND).getFirst().effectiveMaxFetchBytes());
            assertEquals(4096L, defaultMaxFetchBytes);
            assertEquals(4096L, customMaxFetchBytes);
        }
    }

    @Test
    void explicitMaxFetchBytesOverridesPropertySourceDefault() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .configureDefaultConsumer(COMMAND, c -> c.toBuilder().maxFetchBytes(0L).build())
                .addConsumerConfiguration(
                        ConsumerConfiguration.builder().name("custom").maxFetchBytes(8192L).build(), COMMAND)
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ConsumerConfiguration.MAX_FETCH_BYTES_PROPERTY, "4096")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertEquals(0L, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getMaxFetchBytes());
            assertEquals(8192L, fluxzero.configuration().customConsumerConfigurations()
                    .get(COMMAND).getFirst().getMaxFetchBytes());
            long defaultMaxFetchBytes = fluxzero.apply(fc -> fc.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).effectiveMaxFetchBytes());
            long customMaxFetchBytes = fluxzero.apply(fc -> fc.configuration().customConsumerConfigurations()
                    .get(COMMAND).getFirst().effectiveMaxFetchBytes());
            assertEquals(0L, defaultMaxFetchBytes);
            assertEquals(8192L, customMaxFetchBytes);
        }
    }

    @Test
    void compatibilityDefaultsResolveConsumerHandlingModeToSync() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of()))
                .build(LocalClient.newInstance())) {
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(WEBREQUEST).getHandlingMode());
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getHandlingMode());
        }
    }

    @Test
    void defaultsVersionEnablesAsyncWebRequestHandling() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.06.20")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(WEBREQUEST).getHandlingMode());
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getHandlingMode());
        }
    }

    @Test
    void appDefaultConsumerHandlingModeCanBeConfiguredByProperty() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY, "async")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(EVENT).getHandlingMode());
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(WEBREQUEST).getHandlingMode());
        }
    }

    @Test
    void messageTypeDefaultConsumerHandlingModeCanBeConfiguredByProperty() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY, "async",
                        ConsumerConfiguration.defaultHandlingModeProperty(COMMAND), "sync",
                        ConsumerConfiguration.DEFAULT_HANDLING_MODE_BY_MESSAGE_TYPE_PROPERTY_PREFIX
                        + "WEBREQUEST", "sync")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getHandlingMode());
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(WEBREQUEST).getHandlingMode());
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(QUERY).getHandlingMode());
        }
    }

    @Test
    void messageTypeDefaultConsumerHandlingModeOverridesAppDefault() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .configureDefaultConsumerHandlingMode(ASYNC)
                .configureDefaultConsumer(COMMAND, c -> c.toBuilder().handlingMode(SYNC).build())
                .build(LocalClient.newInstance())) {
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getHandlingMode());
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(QUERY).getHandlingMode());
        }
    }

    @Test
    void defaultConsumerHandlingModeCanBeConfiguredForSpecificMessageTypes() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .configureDefaultConsumerHandlingMode(ASYNC, WEBREQUEST, QUERY)
                .build(LocalClient.newInstance())) {
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(WEBREQUEST).getHandlingMode());
            assertEquals(ASYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(QUERY).getHandlingMode());
            assertEquals(SYNC, fluxzero.configuration().defaultConsumerConfigurations()
                    .get(COMMAND).getHandlingMode());
        }
    }

    @Test
    void customConsumerDefaultHandlingModeInheritsMessageTypeDefault() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.06.20")).andThen(existing))
                .addConsumerConfiguration(ConsumerConfiguration.builder().name("web-custom").build(), WEBREQUEST)
                .addConsumerConfiguration(ConsumerConfiguration.builder().name("command-custom").build(), COMMAND)
                .build(LocalClient.newInstance())) {
            assertEquals(ConsumerHandlingMode.DEFAULT, ConsumerConfiguration.builder().name("raw").build()
                    .getHandlingMode());
            assertEquals(ASYNC, fluxzero.configuration().customConsumerConfigurations()
                    .get(WEBREQUEST).getFirst().getHandlingMode());
            assertEquals(SYNC, fluxzero.configuration().customConsumerConfigurations()
                    .get(COMMAND).getFirst().getHandlingMode());
        }
    }

    @Test
    void compatibilityDefaultsUseSoftReferenceCache() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of()))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.cache(), SoftReferenceCache.class);
        }
    }

    @Test
    void compatibilityDefaultsUseSoftReferenceRelationshipsCache() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of()))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.configuration().relationshipsCache(), SoftReferenceCache.class);
        }
    }

    @Test
    void adaptiveCacheCanBeEnabledExplicitly() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        DefaultCache.MODE_PROPERTY, DefaultCache.MODE_ADAPTIVE)).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.cache(), AdaptiveObjectCache.class);
        }
    }

    @Test
    void defaultsVersionEnablesAdaptiveCache() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.05.25")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.cache(), AdaptiveObjectCache.class);
        }
    }

    @Test
    void defaultsVersionEnablesAdaptiveRelationshipsCache() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.05.25")).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.configuration().relationshipsCache(), AdaptiveObjectCache.class);
        }
    }

    @Test
    void softRefCacheModeOverridesDefaultsVersion() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.05.25",
                        DefaultCache.MODE_PROPERTY, DefaultCache.MODE_SOFT_REFERENCE)).andThen(existing))
                .build(LocalClient.newInstance())) {
            assertDefaultCacheDelegate(fluxzero.cache(), SoftReferenceCache.class);
        }
    }

    @Test
    void cacheModePropertyRequiresSupportedValue() {
        assertThrows(IllegalArgumentException.class, () -> DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        DefaultCache.MODE_PROPERTY, "sometimes")).andThen(existing))
                .build(LocalClient.newInstance()));
    }

    @Test
    void defaultsVersionEnablesAdaptiveCacheUnlessCacheWasConfiguredExplicitly() {
        Cache customCache = new DefaultCache(1);
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new SimplePropertySource(Map.of(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.05.25")).andThen(existing))
                .replaceCache(customCache)
                .build(LocalClient.newInstance())) {
            assertEquals(customCache, fluxzero.cache());
        }
    }

    private static <T extends Cache> T assertDefaultCacheDelegate(Cache cache, Class<T> delegateType) {
        DefaultCache defaultCache = assertInstanceOf(DefaultCache.class, cache);
        return assertInstanceOf(delegateType, defaultCache.delegate());
    }

}
