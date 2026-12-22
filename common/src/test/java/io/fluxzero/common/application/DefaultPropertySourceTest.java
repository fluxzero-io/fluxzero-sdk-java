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

package io.fluxzero.common.application;

import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.encryption.DefaultEncryption;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.common.ObjectUtils.asProperties;
import static io.fluxzero.common.TestUtils.callWithSystemProperties;
import static io.fluxzero.common.TestUtils.runWithSystemProperties;
import static io.fluxzero.common.application.FluxzeroAdditionalPropertiesSource.CONFIG_LOCATIONS_PROPERTY;
import static io.fluxzero.common.application.FluxzeroAdditionalPropertiesSource.liveFiles;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Isolated
class DefaultPropertySourceTest {
    @TempDir
    Path tempDir;

    private void withSource(ThrowingConsumer<DefaultPropertySource> test, String... properties) {
        runWithSystemProperties(() -> test.accept(new DefaultPropertySource()), properties);
    }

    private String writeSecrets(String contents) throws IOException {
        return Files.writeString(tempDir.resolve("application-secrets.properties"), contents).toUri().toString();
    }

    @Test
    void aFinitePropertyChainDoesNotExhaustTheReadersStack() throws Exception {
        var chain = new StringBuilder("v0=ok\n");
        for (int i = 1; i <= 512; i++) {
            chain.append("v").append(i).append("=${v").append(i - 1).append("}\n");
        }
        var path = writeSecrets(chain.toString());
        withSource(source -> {
            var result = new FutureTask<>(() -> source.get("v512"));
            Thread.ofPlatform().stackSize(256 * 1024).start(result);
            assertEquals("ok", result.get(5, TimeUnit.SECONDS));
        }, CONFIG_LOCATIONS_PROPERTY, path);
    }

    @Test
    void unrelatedWatchDoesNotLimitStaticReferences() throws Exception {
        var chain = new StringBuilder("v0=ok\n");
        for (int i = 1; i <= 34; i++) {
            chain.append("v").append(i).append("=${v").append(i - 1).append("}\n");
        }
        assertLookupWithAndWithoutWatch(chain.toString(), "v34", "ok");
    }

    @Test
    void unrelatedWatchPreservesStaticDollarEscaping() throws Exception {
        assertLookupWithAndWithoutWatch("region=eu\nlabel=$${region}", "label", "$eu");
    }

    @Test
    void onlyStartupSettingsCanRelaxValidationOfWatchedPlaceholders() throws Exception {
        var contents = "fluxzero.config.failOnUnresolvedPlaceholders=false\nlabel=Hello ${customer}";
        var path = writeSecrets(contents);
        withSource(source -> {
            assertEquals("Hello ${customer}", source.get("label"));
            assertThrows(IllegalStateException.class, () -> source.substituteProperties("${label}"));
        }, CONFIG_LOCATIONS_PROPERTY, path);

        var file = "watch:" + path;
        var layers = new Properties[]{asProperties(contents)};
        withSource(source -> {
            var files = liveFiles(source);
            assertThrows(IllegalArgumentException.class, () -> files.resolve(layers, Map.of()));
        }, CONFIG_LOCATIONS_PROPERTY, file);
        withSource(source -> {
            var snapshot = liveFiles(source).resolve(layers, Map.of());
            assertEquals("Hello ${customer}", snapshot.get("label"));
            assertThrows(IllegalStateException.class, () -> snapshot.substituteProperties("${label}"));
        }, CONFIG_LOCATIONS_PROPERTY, file, "fluxzero.config.failOnUnresolvedPlaceholders", "false");
    }

    @Test
    void installingTheFileSourceDirectlyKeepsRawLookups() throws Exception {
        var fixed = writeSecrets("region=eu\nlabel=$${region}");
        var live = Files.writeString(tempDir.resolve("live"), "copy=${label}");
        var original = files(fixed + ",watch:" + live);
        assertEquals("$${region}", original.get("label"));
        var plan = liveFiles(original);
        var layers = plan.fixedLayers();
        layers[1] = asProperties("copy=${label}");
        var first = plan.resolve(layers, Map.of());
        assertEquals("$${region}", first.get("label"));
        assertEquals("${label}", first.get("copy"));
        assertEquals("$eu", first.substituteProperties("${copy}"));
        layers[1] = asProperties("copy=$${region}\nregion=us");
        var next = plan.resolve(layers, Map.of());
        assertEquals("$${region}", next.get("copy"));
        assertEquals("$us", next.substituteProperties("${copy}"));
    }

    @Test
    void joiningASourceDoesNotRebindDefaultPlaceholders() throws Exception {
        var fixed = writeSecrets("region=eu\nlabel=$${region}");
        var live = Files.writeString(tempDir.resolve("live"), "port=8080");
        var first = new SimplePropertySource(Map.of("region", "us"));
        withSource(source -> {
            var joined = first.andThen(source);
            assertEquals("$eu", joined.get("label"));
            var files = liveFiles(joined);
            var layers = files.fixedLayers();
            layers[1] = asProperties("port=8081");
            var snapshot = files.resolve(layers, Map.of());
            assertEquals("us", snapshot.get("region"));
            assertEquals("$eu", snapshot.get("label"));
        }, CONFIG_LOCATIONS_PROPERTY, fixed + ",watch:" + live);
    }

    private void assertLookupWithAndWithoutWatch(String contents, String key, String expected) throws IOException {
        var fixed = writeSecrets(contents);
        var live = Files.writeString(tempDir.resolve("live"), "port=8080");
        withSource(source -> assertEquals(expected, source.get(key)), CONFIG_LOCATIONS_PROPERTY, fixed);
        withSource(source -> {
            assertEquals(expected, source.get(key));
            var files = liveFiles(source);
            var layer = asProperties(contents);
            assertEquals(expected, files.resolve(new Properties[]{layer}, Map.of()).get(key));
        }, CONFIG_LOCATIONS_PROPERTY, "watch:" + fixed);
        withSource(source -> {
            var files = liveFiles(source);
            var layers = files.fixedLayers();
            layers[1] = asProperties("port=8081");
            var snapshot = files.resolve(layers, Map.of());
            assertEquals(expected, snapshot.get(key));
            assertEquals(expected, snapshot.substituteProperties("${" + key + "}"));
            assertEquals(expected, source.get(key));
        }, CONFIG_LOCATIONS_PROPERTY, fixed + ",watch:" + live);
    }

    @Test
    void fromSystemProperty() {
        withSource(source -> assertEquals("bar", source.get("foo")), "foo", "bar");
    }

    @Test
    void fromApplicationPropertiesFile() {
        withSource(source -> {
            assertEquals("bar", source.get("propertiesFile.foo"));
            assertEquals("someOtherValue", source.get("foo"));
        }, "foo", "someOtherValue");
    }

    @Test
    void substitutesApplicationPropertiesFileValues() {
        withSource(source -> {
            assertEquals("fromSystem", source.get("propertiesFile.fromSystem"));
            assertEquals("${missing.literal.alias}", source.get("propertiesFile.unresolved"));
            assertEquals("default-value", source.get("propertiesFile.withDefault"));
        }, "external.system.alias", "fromSystem");
    }

    @Test
    void fromApplicationEnvironmentPropertiesFile() {
        withSource(source -> {
            assertEquals("envbar", source.get("propertiesFile.foo"));
            assertEquals("bar", source.get("envFile.foo"));
        }, "environment", "test");
    }

    @Test
    void fromFluxzeroAdditionalLocation() throws Exception {
        var location = writeSecrets("""
                foo=fromAdditionalLocation
                additional.secret=bar
                propertiesFile.foo=fromAdditionalLocation
                """);

        withSource(source -> {
            assertEquals("fromAdditionalLocation", source.get("foo"));
            assertEquals("fromAdditionalLocation", source.get("propertiesFile.foo"));
            assertEquals("bar", source.get("additional.secret"));
        }, CONFIG_LOCATIONS_PROPERTY, location);
    }

    @Test
    void systemPropertiesOverrideFluxzeroAdditionalLocation() throws Exception {
        var location = writeSecrets("additional.secret=fromAdditionalLocation");

        withSource(source -> assertEquals("fromSystemProperty", source.get("additional.secret")),
                   CONFIG_LOCATIONS_PROPERTY, location, "additional.secret", "fromSystemProperty");
    }

    @Test
    void systemPropertiesOverrideAdditionalEnvironmentVariableAliases() throws Exception {
        var location = writeSecrets("ADDITIONAL_SECRET=fromAdditionalLocation");

        withSource(source -> assertEquals("fromSystemProperty", source.get("additional.secret")),
                   CONFIG_LOCATIONS_PROPERTY, location, "additional.secret", "fromSystemProperty");
    }

    @Test
    void additionalPropertyLocationsSupportEnvironmentVariableNames() throws Exception {
        var location = writeSecrets("""
                FLUXZERO_AUTH_OIDC_LOGIN_STATE_SECRET=secret
                FLUXZERO_DATAPROTECTION_ONMISSINGPROTECTEDDATA=compact
                """);

        withSource(source -> {
            assertEquals("secret", source.get("fluxzero.auth.oidc.login-state-secret"));
            assertEquals("compact", source.get("fluxzero.dataProtection.onMissingProtectedData"));
        }, CONFIG_LOCATIONS_PROPERTY, location);
    }

    @Test
    void exactAdditionalPropertyNameOverridesEnvironmentVariableAlias() throws Exception {
        var location = writeSecrets("""
                fluxzero.auth.oidc.login-state-secret=exact
                FLUXZERO_AUTH_OIDC_LOGIN_STATE_SECRET=alias
                """);

        withSource(source -> assertEquals("exact", source.get("fluxzero.auth.oidc.login-state-secret")),
                   CONFIG_LOCATIONS_PROPERTY, location);
    }

    @Test
    void fromMultipleFluxzeroAdditionalLocations() throws Exception {
        var first = Files.writeString(tempDir.resolve("first.properties"), """
                additional.first=first
                additional.shared=first
                """);
        var second = Files.writeString(tempDir.resolve("second.properties"), """
                additional.second=second
                additional.shared=second
                """);

        withSource(source -> {
            assertEquals("first", source.get("additional.first"));
            assertEquals("second", source.get("additional.second"));
            assertEquals("second", source.get("additional.shared"));
        }, CONFIG_LOCATIONS_PROPERTY, first.toUri() + "," + second.toUri());
    }

    @Test
    void replacingTheLocationsLayerKeepsSourceOrderAndRemovesStartupValues() throws Exception {
        Path file = Files.writeString(tempDir.resolve("app.properties"), "foo=from-file\nextra=old");
        withSource(source -> {
            var base = new DecryptingPropertySource(source.andThen(name -> "extra".equals(name) ? "fallback" : null));
            assertEquals("from-file", base.get("foo"));
            var next = overlay(base, "composed=${foo}/${preferred}\npreferred=new", Map.of());
            assertEquals("bar", next.get("foo"));
            assertEquals("bar/process", next.get("composed"));
            assertEquals("fallback", next.get("extra"));
            assertEquals("old", base.get("extra"));
        }, CONFIG_LOCATIONS_PROPERTY, file.toUri().toString(), "preferred", "process");
    }

    @Test
    void replacesTheExplicitSourceInPlaceAndPreservesCustomDecryptionWrappers() throws Exception {
        var file = Files.writeString(tempDir.resolve("service.properties"), "service=A");
        var files = files("watch:optional:" + file);
        assertEquals(file, liveFiles(files).watchedPath(0));
        PropertySource pin = name -> "pinned".equals(name) ? "override" : null;
        var base = new DecryptingPropertySource(pin.andThen(files)) {
            @Override
            public String get(String name) {
                return "custom".equals(name) ? "kept" : super.get(name);
            }
        };
        var result = overlay(base, "pinned=ignored\ncopy=${custom}-${pinned}", Map.of());
        assertEquals("override", result.get("pinned"));
        assertEquals("${custom}-${pinned}", result.get("copy"));
        assertEquals("kept-override", result.substituteProperties("${copy}"));
        assertNull(result.get("service"));
        assertEquals("A", base.get("service"));
    }

    @Test
    void addingFilesToAnExplicitSourceDoesNotIntroduceProcessProperties() {
        runWithSystemProperties(() -> {
            var base = new DecryptingPropertySource(new SimplePropertySource(Map.of("version", "local")));
            var next = overlay(base, "copy=${version}\nport=42", Map.of());
            assertEquals("local", next.get("copy"));
            assertEquals("42", next.get("port"));
            assertNull(next.get("processOnly"));
        }, "version", "global", "port", "80", "processOnly", "secret");
    }

    @Test
    void replacesOnlyTheWatchedSourceInEitherOrder() throws Exception {
        var file = Files.writeString(tempDir.resolve("service.properties"), "port=1");
        var live = files("watch:" + file);
        var fixed = files(Files.writeString(tempDir.resolve("fixed.properties"), "port=2\nregion=eu").toString());
        for (var source : List.of(live.andThen(fixed), fixed.andThen(live))) {
            var locations = liveFiles(source);
            assertEquals(file, locations.watchedPath(0));
            var snapshot = locations.resolve(new Properties[]{asProperties("port=3")}, Map.of());
            assertEquals("eu", snapshot.get("region"));
            assertEquals(source.get("port").equals("1") ? "3" : "2", snapshot.get("port"));
        }
    }

    @Test
    void rejectsIndependentLiveListsButAllowsReusingTheSameSource() throws Exception {
        var a = files("watch:" + Files.writeString(tempDir.resolve("a"), "x=1"));
        var b = files("watch:" + Files.writeString(tempDir.resolve("b"), "y=2"));
        var reused = liveFiles(a.andThen(a));
        assertEquals(1, reused.fixedLayers().length);
        assertNull(reused.resolve(new Properties[]{new Properties()}, Map.of()).get("x"));
        assertThrows(IllegalArgumentException.class, () -> liveFiles(a.andThen(b)));
    }

    @Test
    void requiresADecoratorOnlyForTheSourceBeingReplaced() throws Exception {
        var path = Files.writeString(tempDir.resolve("service"), "port=1").toString();
        var fixed = callWithSystemProperties(() -> new FluxzeroAdditionalPropertiesSource() {},
                                             CONFIG_LOCATIONS_PROPERTY, path);
        var live = callWithSystemProperties(() -> new FluxzeroAdditionalPropertiesSource() {},
                                            CONFIG_LOCATIONS_PROPERTY, "watch:" + path);
        assertNull(liveFiles(fixed));
        assertThrows(IllegalArgumentException.class, () -> liveFiles(live));
        var plan = liveFiles(fixed.andThen(files("watch:optional:" + tempDir.resolve("override"))));
        assertEquals("1", plan.resolve(new Properties[]{asProperties("port=2")}, Map.of()).get("port"));
    }

    @Test
    void validatesUsingTheDecryptorAroundTheFileLayer() throws Exception {
        var encryption = new DefaultEncryption();
        var original = files("watch:" + Files.writeString(tempDir.resolve("service"), "port=1"));
        var live = new DecryptingPropertySource(original, encryption);
        var pin = new SimplePropertySource(Map.of("owner", "fixed"));
        var layer = asProperties("port=" + encryption.encrypt("8080") + "\ncopy=${port}");
        for (var source : List.of(pin.andThen(live), live.andThen(pin))) {
            var plan = liveFiles(source);
            var active = plan.resolve(new Properties[]{layer}, Map.of());
            assertEquals("8080", active.get("port"));
            assertEquals("${port}", active.get("copy"));
            assertEquals("8080", active.substituteProperties("${copy}"));
            assertEquals("fixed", active.get("owner"));
        }
    }

    @Test
    void validatesPlainTextWithCustomDecryptorsEvenWhenShadowed() throws Exception {
        var encryption = new DefaultEncryption() {
            @Override
            public String decrypt(String value) {
                return switch (value) {
                    case "invalid" -> null;
                    case "plain" -> "custom";
                    default -> value;
                };
            }
        };
        var original = files("watch:" + Files.writeString(tempDir.resolve("service"), "port=1"));
        var pin = new SimplePropertySource(Map.of("owner", "fixed"));
        var settings = new SimplePropertySource(Map.of("fluxzero.config.locations", "watch:" + tempDir.resolve("service")));
        for (var source : List.of(new DecryptingPropertySource(new DecryptingPropertySource(settings, encryption)),
                                  new DecryptingPropertySource(pin.andThen(original), encryption),
                                  pin.andThen(new DecryptingPropertySource(original, encryption)))) {
            var plan = liveFiles(source);
            var active = plan.resolve(new Properties[]{asProperties("port=plain")}, Map.of());
            assertEquals("custom", active.get("port"));
            assertThrows(IllegalStateException.class, () ->
                    plan.resolve(new Properties[]{asProperties("owner=invalid")}, Map.of()));
        }
    }

    @Test
    void rejectsMissingValuesBeforeAnOuterDecryptorCanSupplyAFallback() throws Exception {
        var original = files("watch:" + Files.writeString(tempDir.resolve("service"), "port=1"));
        var outer = new DefaultEncryption() {
            @Override
            public String decrypt(String value) {
                return value == null ? "fallback" : value;
            }
        };
        var pinned = new SimplePropertySource(Map.of("owner", "fixed"));
        var plan = liveFiles(new DecryptingPropertySource(
                pinned.andThen(new DecryptingPropertySource(original, new DefaultEncryption())), outer));
        var hidden = asProperties("owner=encrypted|unknown|hidden");
        assertThrows(IllegalStateException.class, () -> plan.resolve(new Properties[]{hidden}, Map.of()));
        var malformed = new Properties();
        malformed.put("port", 8080);
        assertThrows(IllegalStateException.class, () ->
                liveFiles(original).resolve(new Properties[]{malformed}, Map.of()));
    }

    @Test
    void bindsTheFilePositionOnceAndKeepsEarlierSnapshotsIndependent() throws Exception {
        record OverrideSource(PropertySource source, AtomicInteger visits) implements PropertySource.Decorator {
            public PropertySource base() {
                visits.incrementAndGet();
                return source;
            }

            public PropertySource withBase(PropertySource base) {
                return new OverrideSource(base, visits);
            }

            public String get(String name) {
                return "owner".equals(name) ? "app" : source.get(name);
            }
        }
        var visits = new AtomicInteger();
        var original = files("watch:" + Files.writeString(tempDir.resolve("service"), "port=1"));
        var fallback = new SimplePropertySource(Map.of("port", "fallback"));
        var plan = liveFiles(new OverrideSource(original, visits).andThen(fallback));
        var first = plan.resolve(new Properties[]{asProperties("port=2\ncopy=${owner}-${port}")}, Map.of());
        var next = plan.resolve(new Properties[]{asProperties("copy=${owner}-${port}")}, Map.of());
        assertEquals("${owner}-${port}", next.get("copy"));
        assertEquals("app-fallback", next.substituteProperties("${copy}"));
        assertEquals("${owner}-${port}", first.get("copy"));
        assertEquals("app-2", first.substituteProperties("${copy}"));
        assertEquals("1", original.get("port"));
        assertEquals(1, visits.get());
    }

    private FluxzeroAdditionalPropertiesSource files(String locations) {
        return callWithSystemProperties(FluxzeroAdditionalPropertiesSource::new, "fluxzero.config.locations", locations);
    }

    @Test
    void classpathSubstitutionUsesTheSameDollarHandlingForWatchedFiles() {
        var base = new DecryptingPropertySource(new DefaultPropertySource());
        var snapshot = overlay(base, "missing.alias=$${region}/${region}\nregion=eu", Map.of());
        assertEquals("$eu/eu", snapshot.get("propertiesFile.withDefault"));
    }

    @Test
    void classpathAndLiveReferencesSeeTheSameStartupValueThroughCustomSources() {
        var base = new DecryptingPropertySource(new DefaultPropertySource() {}) {};
        var result = overlay(base, "copy=${missing.alias}", Map.of("missing.alias", "startup"));
        assertEquals("startup", result.get("propertiesFile.withDefault"));
        assertEquals("startup", result.get("copy"));
        assertEquals("default-value", base.get("propertiesFile.withDefault"));
    }

    private PropertySource overlay(DecryptingPropertySource base, String contents, Map<String, String> startup) {
        return new FluxzeroAdditionalPropertiesSource(asProperties(contents), startup)
                .overlay(base, DefaultPropertySource.fileLayer(base.delegate()));
    }

    @Test
    void acceptsLargeStaticFilesAlongsideWatchedFiles() throws Exception {
        var value = "x".repeat(1024 * 1024);
        var fixed = writeSecrets("data=" + value);
        var live = Files.writeString(tempDir.resolve("service.properties"), "port=80");

        assertEquals(value, files(fixed).get("data"));
        var plan = liveFiles(files(fixed + ",watch:" + live));
        var layers = plan.fixedLayers();
        layers[1] = asProperties("port=81");
        var updated = plan.resolve(layers, Map.of());
        assertEquals("81", updated.get("port"));
        assertEquals(value, updated.get("data"));
        assertThrows(IllegalStateException.class, () -> files("watch:" + fixed));
    }

    @Test
    void capturesLimitsBeforeOpeningTheFirstWatchedLocation() throws Exception {
        var value = "x".repeat(1024 * 1024);
        var path = writeSecrets("data=" + value);
        var source = callWithSystemProperties(DefaultPropertySource::new, CONFIG_LOCATIONS_PROPERTY, "watch:" + path,
                                              "fluxzero.config.maxFileBytes", "1048581",
                                              "fluxzero.config.maxConcurrentReads", "2");
        assertEquals(value, source.get("data"));
        assertEquals(new FileWatcher.Limits(1048581, 2), liveFiles(source).limits());
        var override = writeSecrets("fluxzero.config.maxFileBytes=1\nfluxzero.config.maxConcurrentReads=1");
        assertEquals(FileWatcher.Limits.DEFAULTS, liveFiles(files("watch:" + override)).limits());
    }

    @Test
    void optInWatchedLocationsRejectLinksBeforeLoadingAStartupSnapshot() throws Exception {
        Path file = Files.writeString(tempDir.resolve("target.properties"), "extra=secret");
        Path link = Files.createSymbolicLink(tempDir.resolve("link.properties"), file);
        for (String watch : new String[]{"watch:", " WATCH:optional:"}) {
            runWithSystemProperties(() -> {
                var failure = assertThrows(IllegalStateException.class, DefaultPropertySource::new);
                assertEquals("Could not load initial configuration", failure.getMessage());
            }, CONFIG_LOCATIONS_PROPERTY, watch + link.toUri());
        }
    }

    @Test
    void bootstrapPlanCannotBeRedirectedByAnAliasInsideTheFile() throws Exception {
        var fixed = Files.writeString(tempDir.resolve("fixed"), "version=initial");
        var live = Files.writeString(tempDir.resolve("live"), "FLUXZERO_CONFIG_LOCATIONS=watch:/wrong");
        withSource(source -> {
            var locations = liveFiles(source);
            assertEquals(live, locations.watchedPath(1));
            assertNull(locations.watchedPath(0));
            Files.delete(fixed);
            var layers = locations.fixedLayers();
            assertEquals("initial", layers[0].getProperty("version"));
            assertNull(layers[1]);
        }, "fluxzero.config.locations", fixed + ",watch:" + live);
    }

    @Test
    void boundsPropertyCountAndExpansionOfNestedJsonKeys() throws Exception {
        var path = tempDir.resolve("config.properties");
        var lines = new StringBuilder();
        for (int i = 0; i < 16_384; i++) {
            lines.append(i).append("=v\n");
        }
        assertEquals(16_384, FluxzeroAdditionalPropertiesSource.parse(path, lines.toString().getBytes(UTF_8)).size());
        var extra = lines.append("extra=v").toString().getBytes(UTF_8);
        assertThrows(IllegalArgumentException.class, () -> FluxzeroAdditionalPropertiesSource.parse(path, extra));

        var json = tempDir.resolve("config.json");
        var values = new StringJoiner(",", "{\"" + "x".repeat(4000) + "\":{", "}}");
        for (int i = 0; i < 525; i++) {
            values.add("\"" + i + "\":1");
        }
        assertThrows(IllegalArgumentException.class, () -> FluxzeroAdditionalPropertiesSource.parse(
                json, values.toString().getBytes(UTF_8)));
    }

    @Test
    void watchedBootstrapDistinguishesMissingFromMalformed() throws Exception {
        var file = tempDir.resolve("config.json");
        runWithSystemProperties(() -> assertThrows(IllegalStateException.class, DefaultPropertySource::new),
                                "fluxzero.config.locations", "watch:" + file);
        runWithSystemProperties(DefaultPropertySource::new, "fluxzero.config.locations", "watch:optional:" + file);
        Files.writeString(file, "[]");
        runWithSystemProperties(() -> assertThrows(IllegalStateException.class, DefaultPropertySource::new),
                                "fluxzero.config.locations", "watch:optional:" + file);
    }

    @Test
    void optionalFluxzeroAdditionalLocationMayBeMissing() {
        Path secrets = tempDir.resolve("missing.properties");

        withSource(source -> assertEquals("bar", source.get("foo")),
                   CONFIG_LOCATIONS_PROPERTY, "optional:" + secrets.toUri());
    }

    @Test
    void fromFluxzeroAdditionalClasspathLocation() {
        withSource(source -> assertEquals("fromClasspathAdditional", source.get("additional.classpath")),
                   CONFIG_LOCATIONS_PROPERTY, "classpath:additional-fluxzero.properties");
    }

    @Test
    void substitutesAdditionalPropertiesFileValues() throws Exception {
        var location = writeSecrets("""
                additional.alias=${external.additional.alias:}
                additional.default=${missing.additional.alias:fallback}
                """);

        withSource(source -> {
            assertEquals("fromSystem", source.get("additional.alias"));
            assertEquals("fallback", source.get("additional.default"));
        }, CONFIG_LOCATIONS_PROPERTY, location, "external.additional.alias", "fromSystem");
    }

    @Test
    void systemPropertiesAreNotSubstitutedByDefault() {
        withSource(source -> assertEquals("${missing.system.alias}", source.get("literal.system.alias")),
                   "literal.system.alias", "${missing.system.alias}");
    }

    @Test
    void substitutionCyclesFailFast() throws Exception {
        var location = writeSecrets("""
                cycle.a=${cycle.b}
                cycle.b=${cycle.a}
                """);

        assertThrows(IllegalStateException.class, () -> withSource(
                source -> source.get("cycle.a"), CONFIG_LOCATIONS_PROPERTY, location));
    }

    @Test
    void fromFluxzeroPropertiesFiles() {
        var source = new DefaultPropertySource();

        assertEquals("bar", source.get("fluxzero.properties.foo"));
        assertEquals("bar", source.get("fluxzero.json.foo"));
        assertEquals("true", source.get("fluxzero.json.enabled"));
        assertEquals("42", source.get("fluxzero.number"));
    }

    @Test
    void applicationPropertiesOverrideFluxzeroPropertiesFiles() {
        var source = new DefaultPropertySource();

        assertEquals("bar", source.get("foo"));
    }

    @Test
    void fluxzeroPropertiesOverrideFluxzeroJson() {
        var source = new DefaultPropertySource();

        assertEquals("properties", source.get("fluxzero.shared"));
    }

    @Test
    void getInteger() {
        withSource(source -> {
            assertEquals(42, source.getInteger("integer.value"));
            assertEquals(7, source.getInteger("missing.value", 7));
        }, "integer.value", "42");
    }

    @Nested
    class PropertySubstitutionsString {
        @Test
        void noQuotes() {
            runWithSystemProperties(() -> assertEquals("Template with foo", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba}")), "aba", "foo", "abb", "bar");
        }

        @Test
        void propertyMissing() {
            assertThrows(IllegalStateException.class, () -> runWithSystemProperties(
                    () -> new DefaultPropertySource().substituteProperties("Template with ${aba}"), "abb", "bar"));
        }

        @Test
        void nested() {
            runWithSystemProperties(() -> assertEquals("Template with foo", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba${abb}}")), "abb", "bar", "ababar", "foo");
        }

        @Test
        void referToOtherProperty() {
            runWithSystemProperties(() -> assertEquals("Template with bar", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba}")), "aba", "${abb}", "abb", "bar");
        }

        @Test
        void defaultValue_missing() {
            runWithSystemProperties(() -> assertEquals("Template with foo:bar", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba:foo:bar}")));
        }

        @Test
        void defaultValue_notMissing() {
            runWithSystemProperties(() -> assertEquals("Template with bar", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba:foo}")), "aba", "bar");
        }

        @Test
        void defaultValue_otherProperty() {
            runWithSystemProperties(() -> assertEquals("Template with bar", new DefaultPropertySource()
                    .substituteProperties("Template with ${aba:${abb}}")), "abb", "bar");
        }
    }

    @Nested
    class PropertySubstitutionsProperties {
        @Test
        void noSub() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "foo"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "foo"))), "aba", "foo", "abb", "bar");
        }

        @Test
        void noQuotes() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "foo"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "${aba}"))), "aba", "foo", "abb", "bar");
        }

        @Test
        void propertyMissing() {
            assertThrows(IllegalStateException.class, () -> runWithSystemProperties(
                    () -> new DefaultPropertySource().substituteProperties(toProperties("key", "${aba}")), "abb", "bar"));
        }

        @Test
        void nested() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "Template with foo"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba${abb}}"))), "abb", "bar", "ababar", "foo");
        }

        @Test
        void referToOtherProperty() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "Template with bar"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba}"))), "aba", "${abb}", "abb", "bar");
        }

        @Test
        void defaultValue_missing() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "Template with foo:bar"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba:foo:bar}"))));
        }

        @Test
        void defaultValue_notMissing() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "Template with bar"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba:foo}"))), "aba", "bar");
        }

        @Test
        void defaultValue_otherProperty() {
            runWithSystemProperties(() -> assertEquals(toProperties("key", "Template with bar"), new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba:${abb}}"))), "abb", "bar");
        }

        @Test
        void defaultValue_noLoop() {
            assertThrows(IllegalStateException.class, () -> runWithSystemProperties(() -> new DefaultPropertySource()
                    .substituteProperties(toProperties("key", "Template with ${aba}")), "abb", "${aba}", "aba", "${abb}"));
        }

        static Properties toProperties(String... pairs) {
            Properties properties = new Properties();
            for (int i = 0; i < pairs.length; i += 2) {
                properties.setProperty(pairs[i], pairs[i + 1]);
            }
            return properties;
        }
    }
}
