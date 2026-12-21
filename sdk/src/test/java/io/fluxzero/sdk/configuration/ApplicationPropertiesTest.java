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

import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.encryption.DefaultEncryption;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.sdk.configuration.WatchedPropertiesTest.writeAndRefresh;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ApplicationPropertiesTest {
    @Test
    void explicitAliasesPreserveExactLookupAndParseOnlyTheSelectedValue() {
        testFixture.withProperty("canonical", "42").withProperty("LEGACY", "invalid")
                .whenApplying(fc -> ApplicationProperties.getIntegerProperty("canonical", 0, "LEGACY"))
                .expectResult(42);
        testFixture.withProperty("LEGACY_ONLY", "43")
                .whenApplying(fc -> ApplicationProperties.getProperty("legacy.only"))
                .expectResult((Object) null)
                .andThen()
                .whenApplying(fc -> ApplicationProperties.getIntegerProperty("legacy.only", 0, "LEGACY_ONLY"))
                .expectResult(43);
    }

    @Test
    void explicitAliasesDoNotSkipEmptyOrMalformedPreferredValues() {
        testFixture.withProperty("canonical", "").withProperty("LEGACY", "42")
                .whenApplying(fc -> ApplicationProperties.getIntegerProperty("canonical", 0, "LEGACY"))
                .expectExceptionalResult(NumberFormatException.class);
        testFixture.withProperty("canonical", "invalid")
                .whenApplying(fc -> ApplicationProperties.getIntegerProperty("canonical", 0, "LEGACY"))
                .expectExceptionalResult(NumberFormatException.class);
    }

    private final DefaultEncryption encryption = new DefaultEncryption();
    private final TestFixture testFixture = TestFixture.create();

    @Test
    void ableToReadApplicationProperties() {
        testFixture.whenApplying(fc -> ApplicationProperties.getProperty("foo2"))
                .expectResult("bar2")
                .andThen()
                .whenApplying(fc -> ApplicationProperties.getProperty("sdk.foo"))
                .expectResult("barOverride");
    }

    @Test
    void refreshesAndDecryptsApplicationProperties(@TempDir Path temp) throws Exception {
        var file = Files.writeString(temp.resolve("live.json"), "{}");
        var source = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + file,
                                                     ApplicationProperties.CONFIG_WATCH_MODE_PROPERTY, "FILE",
                                                     "code", "original"));
        withFixedClock(new DecryptingPropertySource(source, encryption), () -> {
            assertEquals("original", ApplicationProperties.getProperty("code"));
            String inner = encryption.encrypt("inner");
            assertTrue(writeAndRefresh(file, "{\"code\":\"" + encryption.encrypt(inner) + "\"}"));
            assertEquals(inner, ApplicationProperties.getProperty("code"));
            assertTrue(writeAndRefresh(file, "{\"code\":\"" + encryption.encrypt("changed") + "\"}"));
            assertEquals("changed", ApplicationProperties.getProperty("code"));
            assertTrue(writeAndRefresh(file, """
                    {"code":"changed","example.mode":"manual"}
                    """));
            assertEquals("manual", ApplicationProperties.getProperty("example.mode"));
            var applied = ApplicationProperties.reloadMetrics().get(1);
            assertEquals(FileWatcher.Status.APPLIED, applied.status());
            assertEquals(Instant.EPOCH, applied.appliedAt());
            assertFalse(ApplicationProperties.refresh());
            assertEquals(applied, ApplicationProperties.reloadMetrics().get(1));
            assertFalse(writeAndRefresh(file, """
                    {"code":"rejected","other":"encrypted|unknown|private"}
                    """));
            assertEquals("changed", ApplicationProperties.getProperty("code"));
            var rejected = ApplicationProperties.reloadMetrics().get(1);
            assertEquals(FileWatcher.Status.REJECTED, rejected.status());
            assertEquals(applied.appliedAt(), rejected.appliedAt());
            assertEquals(applied.revision(), rejected.appliedRevision());
            assertFalse(writeAndRefresh(file, "[]"));
            assertEquals("changed", ApplicationProperties.getProperty("code"));
            assertTrue(writeAndRefresh(file, "{}"));
            assertEquals("original", ApplicationProperties.getProperty("code"));
        });
    }

    @Test
    void refreshesConcurrentLayersAgainstTheLastCommittedSnapshot(@TempDir Path temp) throws Exception {
        var first = Files.writeString(temp.resolve("first.properties"), "");
        var second = Files.writeString(temp.resolve("second.properties"), "");
        var validating = new CountDownLatch(2);
        var settings = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + first + ",watch:" + second,
                                                       "fluxzero.config.watchMode", "FILE"));
        PropertySource source = key -> {
            if (!key.equals("firstInput") && !key.equals("secondInput")) {
                return settings.get(key);
            }
            validating.countDown();
            try {
                if (!validating.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Independent validations did not start");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return key;
        };
        withWatchedFiles(source, () -> {
            Files.writeString(first, "one=${firstInput}\norder=first");
            Files.writeString(second, "two=${secondInput}\norder=second");
            assertTrue(ApplicationProperties.refresh());
            assertEquals("firstInput", ApplicationProperties.getProperty("one"));
            assertEquals("secondInput", ApplicationProperties.getProperty("two"));
            assertEquals("second", ApplicationProperties.getProperty("order"));
            assertEquals(2, ApplicationProperties.reloadMetrics().get(1).appliedRevision());
            assertEquals(2, ApplicationProperties.reloadMetrics().get(2).appliedRevision());
        });
    }

    @Test
    void keepsRequiredFilesAndRevealsLowerLayersOnOptionalRemoval(@TempDir Path temp) throws Exception {
        var required = Files.writeString(temp.resolve("base.properties"),
                                         "size=20\nbanner=" + "${size}".repeat(257));
        var overrides = Files.writeString(temp.resolve("override.json"), "{\"size\":50}");
        var source = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + required + ",watch:optional:" + overrides,
                                                     "fluxzero.config.watchMode", "FILE"));
        withWatchedFiles(source, () -> {
            assertEquals("50", ApplicationProperties.getProperty("size"));
            assertFalse(writeAndRefresh(overrides, "{\"size\":\"" + "x".repeat(8192) + "\"}"));
            assertEquals("50".repeat(257), ApplicationProperties.getProperty("banner"));
            Files.delete(overrides);
            assertTrue(ApplicationProperties.refresh());
            assertEquals("20", ApplicationProperties.getProperty("size"));
            var status = ApplicationProperties.reloadMetrics();
            assertEquals(FileWatcher.Status.REMOVED, status.get(2).status());
            assertThrows(UnsupportedOperationException.class, status::clear);
            Files.delete(required);
            assertFalse(ApplicationProperties.refresh());
            assertEquals("20", ApplicationProperties.getProperty("size"));
            assertEquals(FileWatcher.Status.UNAVAILABLE, ApplicationProperties.reloadMetrics().get(1).status());
            assertFalse(writeAndRefresh(required, "size=40\nkey=\\uXYZ0"));
            assertTrue(writeAndRefresh(required, "size=80"));
            assertEquals("80", ApplicationProperties.getProperty("size"));
        });
        assertTrue(ApplicationProperties.reloadMetrics().isEmpty());
    }

    @Test
    void liveOverridesCannotChangeTheSelectedDefaultsVersion(@TempDir Path temp) throws Exception {
        var file = Files.writeString(temp.resolve("live.json"), "{}");
        var source = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + file,
                                                     "fluxzero.config.watchMode", "FILE",
                                                     "fluxzero.defaults.version", "2026.01.01"));
        withFixedClock(source, () -> {
            assertTrue(writeAndRefresh(file, """
                    {"fluxzero.defaults.version":"2026.12.16","copy":"${fluxzero.defaults.version}","example":"before"}
                    """));
            assertEquals("2026.01.01", ApplicationProperties.getProperty("copy"));
            assertFalse(ApplicationProperties.defaultsVersionAtLeast(LocalDate.of(2026, 12, 16)));
            assertFalse(writeAndRefresh(file, """
                    {"example":"after","a.b":1,"a":{"b":2}}
                    """));
            assertEquals("before", ApplicationProperties.getProperty("example"));
        });
    }

    private static void withWatchedFiles(PropertySource source, ThrowingRunnable test) {
        try (var app = DefaultFluxzero.builder().disableShutdownHook().disableKeepalive().disableAutomaticTracking()
                .replacePropertySource(ignored -> source).build(LocalClient.newInstance())) {
            app.execute(f -> test.run());
        }
    }

    private static void withFixedClock(PropertySource source, ThrowingRunnable test) {
        try (var app = DefaultFluxzero.builder().disableShutdownHook().makeApplicationInstance(false)
                .replacePropertySource(ignored -> source).build(LocalClient.newInstance())) {
            app.withClock(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
            app.execute(f -> test.run());
        }
    }

    @Test
    void ableToDecrypt() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new DecryptingPropertySource(
                        new SimplePropertySource(Map.of("encrypted", encryption.encrypt("bar"))).andThen(existing),
                        encryption))
                .build(LocalClient.newInstance())) {
            assertEquals("bar", fluxzero.apply(fc -> ApplicationProperties.getProperty("encrypted")));
        }
    }

    @Test
    void encryptValueWithoutKeyKeepsTheReadableFormOnCompatibilityDefaults() {
        for (String defaultsVersion : new String[]{null, "2026.12.11"}) {
            assertEquals("encrypted|no-op|secret", encryptWithoutKey(defaultsVersion, null));
        }
        assertEquals("encrypted|no-op|secret", encryptWithoutKey("2026.12.12", "false"));
        assertEquals("encrypted|no-op|secret", encryptWithoutKey("2027.01.01", " false "));
    }

    @Test
    void encryptValueWithoutKeyFailsFromTheDefaultsVersionOrWhenRequired() {
        for (String defaultsVersion : new String[]{"2026.12.12", "2027.01.01"}) {
            assertThrows(IllegalStateException.class, () -> encryptWithoutKey(defaultsVersion, null));
        }
        var failure = assertThrows(IllegalStateException.class, () -> encryptWithoutKey(null, "true"));
        assertTrue(failure.getMessage().contains("ENCRYPTION_KEY"));
        assertThrows(IllegalStateException.class, () -> encryptWithoutKey("2026.12.11", "true"));
    }

    @Test
    void encryptValueWithKeyIsNotAffectedAndReadableFormStaysReadable() {
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new DecryptingPropertySource(
                        new SimplePropertySource(Map.of(
                                ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.12.12",
                                "legacy", "encrypted|no-op|bar")).andThen(existing),
                        encryption))
                .build(LocalClient.newInstance())) {
            String encrypted = fluxzero.apply(fc -> ApplicationProperties.encryptValue("secret"));
            assertTrue(encrypted.startsWith("encrypted|ChaCha20|"));
            assertFalse(encrypted.contains("secret"));
            assertEquals("secret", fluxzero.apply(fc -> ApplicationProperties.decryptValue(encrypted)));
        }
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new DecryptingPropertySource(
                        new SimplePropertySource(Map.of(
                                ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.12.12",
                                "legacy", "encrypted|no-op|bar")).andThen(existing), (String) null))
                .build(LocalClient.newInstance())) {
            assertEquals("bar", fluxzero.apply(fc -> ApplicationProperties.getProperty("legacy")));
            assertEquals("bar", fluxzero.apply(fc -> ApplicationProperties.decryptValue("encrypted|no-op|bar")));
        }
    }

    @Test
    void aTestFixtureEncryptsWithoutKeyUnlessAKeyIsExplicitlyRequired() {
        assumeTrue("no-op".equals(testFixture.getFluxzero().apply(fc -> ApplicationProperties.getEncryption())
                                          .getAlgorithm()), "an encryption key is configured in this environment");
        TestFixture.create().withProperty(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.12.12")
                .whenApplying(fc -> ApplicationProperties.encryptValue("secret"))
                .expectResult("encrypted|no-op|secret");
        TestFixture.createAsync().withProperty(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, "2026.12.12")
                .whenApplying(fc -> ApplicationProperties.encryptValue("secret"))
                .expectResult("encrypted|no-op|secret");
        TestFixture.create().withProperty(ApplicationProperties.REQUIRE_ENCRYPTION_KEY_PROPERTY, "true")
                .whenApplying(fc -> ApplicationProperties.encryptValue("secret"))
                .expectExceptionalResult(IllegalStateException.class);
    }

    private static String encryptWithoutKey(String defaultsVersion, String requireKey) {
        Map<String, String> properties = new java.util.HashMap<>();
        if (defaultsVersion != null) {
            properties.put(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, defaultsVersion);
        }
        if (requireKey != null) {
            properties.put(ApplicationProperties.REQUIRE_ENCRYPTION_KEY_PROPERTY, requireKey);
        }
        try (Fluxzero fluxzero = DefaultFluxzero.builder()
                .replacePropertySource(existing -> new DecryptingPropertySource(
                        new SimplePropertySource(properties).andThen(existing), (String) null))
                .build(LocalClient.newInstance())) {
            return fluxzero.apply(fc -> ApplicationProperties.encryptValue("secret"));
        }
    }

    @Test
    void readsDefaultsVersion() {
        var propertySource = defaultsVersion("2026.06.09");

        assertEquals(LocalDate.of(2026, 6, 9), ApplicationProperties.getDefaultsVersion(propertySource));
        assertTrue(ApplicationProperties.defaultsVersionAtLeast(propertySource, LocalDate.of(2026, 6, 9)));
        assertTrue(ApplicationProperties.defaultsVersionAtLeast(propertySource, LocalDate.of(2026, 6, 8)));
        assertFalse(ApplicationProperties.defaultsVersionAtLeast(propertySource, LocalDate.of(2026, 6, 10)));
    }

    @Test
    void missingDefaultsVersionMeansCompatibilityDefaults() {
        assertNull(ApplicationProperties.getDefaultsVersion(defaultsVersion(null)));
        assertNull(ApplicationProperties.getDefaultsVersion(defaultsVersion(" ")));
        assertFalse(ApplicationProperties.defaultsVersionAtLeast(defaultsVersion(null), LocalDate.of(2026, 6, 9)));
    }

    @Test
    void rejectsInvalidDefaultsVersion() {
        assertThrows(IllegalArgumentException.class,
                     () -> ApplicationProperties.getDefaultsVersion(defaultsVersion("2026-06-09")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
            "null,null,false", "2026.01.01,null,false", "2030.01.01,null,false",
            "null,true,true", "2026.01.01,true,true", "2030.01.01,true,true",
            "null,false,false", "2030.01.01,false,false"
    }, nullValues = "null")
    void graphStrictnessIsIndependentOfDefaultsVersion(String version, String configured, boolean expected) {
        PropertySource properties = key -> switch (key) {
            case ApplicationProperties.DEFAULTS_VERSION_PROPERTY -> version;
            case ApplicationProperties.GRAPH_STRICT_PROPERTY -> configured;
            default -> null;
        };
        assertEquals(expected, ApplicationProperties.graphStrict(properties));
    }

    private static PropertySource defaultsVersion(String value) {
        return name -> ApplicationProperties.DEFAULTS_VERSION_PROPERTY.equals(name) ? value : null;
    }
}
