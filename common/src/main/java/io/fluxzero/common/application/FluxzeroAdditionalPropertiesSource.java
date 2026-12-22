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

package io.fluxzero.common.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.FileWatcher.Limits;
import io.fluxzero.common.application.DefaultPropertySource.FileLayer;
import io.fluxzero.common.serialization.JsonUtils;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/**
 * A {@link PropertySource} that loads extra configuration from locations declared through
 * {@value #CONFIG_LOCATIONS_PROPERTY}.
 * <p>
 * The property can be set as an environment variable or JVM system property. Multiple locations can be separated with
 * commas. Supported locations are {@code file:/path/to/config.properties}, plain file paths, and
 * {@code classpath:config.properties}. Prefix a location with {@code optional:} to ignore it when it does not exist.
 * For custom lookup behavior around a live file source, implement {@link PropertySource.Decorator}
 * so the SDK can replace the file layer without changing precedence.
 * Prefix a local path with {@code watch:} or {@code watch:optional:} to opt into SDK reload.
 * The read limit (default 1 MiB) applies only to watched files, even in a list that also contains static files.
 * One instance can follow multiple files in one list. Composing two independent live lists with
 * {@link PropertySource#andThen(PropertySource)} fails at SDK startup. Fixed sources retain their position.
 * Direct lookups return raw values. {@link DefaultPropertySource} resolves placeholders around this layer.
 * Later locations override earlier locations. Property-style names can also be supplied using conventional environment
 * variable names; for example, {@code FLUXZERO_API_TOKEN} can be read as {@code fluxzero.api.token}. An exact property
 * name takes priority when both forms exist.
 */
@Slf4j
public class FluxzeroAdditionalPropertiesSource extends JavaPropertiesSource {
    /**
     * Environment variable or system property that points to extra Fluxzero configuration locations.
     */
    public static final String CONFIG_LOCATIONS_PROPERTY = "FLUXZERO_CONFIG_LOCATIONS";

    /**
     * Lower-case system property alias for {@link #CONFIG_LOCATIONS_PROPERTY}.
     */
    public static final String CONFIG_LOCATIONS_PROPERTY_ALIAS = "fluxzero.config.locations";

    /** Maximum bytes per watched file. Environment variable FLUXZERO_CONFIG_MAX_FILE_BYTES. */
    public static final String CONFIG_MAX_FILE_BYTES_PROPERTY = "fluxzero.config.maxFileBytes";

    /** Concurrent reads per watcher. Environment variable FLUXZERO_CONFIG_MAX_CONCURRENT_READS. */
    public static final String CONFIG_MAX_CONCURRENT_READS_PROPERTY = "fluxzero.config.maxConcurrentReads";

    /**
     * By default, an unresolved placeholder rejects a watched declaration. To allow templates in all
     * watched files in this list, set {@code FLUXZERO_CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS=false}
     * before loading the files. Resolvable values still undergo substitution.
     */
    public static final String CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS_PROPERTY =
            "fluxzero.config.failOnUnresolvedPlaceholders";

    private record Settings(Limits limits, boolean failOnUnresolvedPlaceholders) {
        Settings(PropertySource source) {
            this(readLimits(source),
                 !"false".equalsIgnoreCase(source.get(CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS_PROPERTY, "true").trim()));
        }
    }

    final boolean live;
    private final Settings settings;
    final List<ConfigLocation> locations;
    private boolean substituting;
    PropertySource resolver;
    private final Properties[] fixed;

    /** Loads the configured sources in declaration order. */
    public FluxzeroAdditionalPropertiesSource() {
        this(new PropertySource[0]);
    }

    FluxzeroAdditionalPropertiesSource(PropertySource[] resources) {
        this(locations(Optional.ofNullable(System.getenv(CONFIG_LOCATIONS_PROPERTY))
                               .or(() -> Optional.ofNullable(System.getProperty(CONFIG_LOCATIONS_PROPERTY)))
                               .or(() -> Optional.ofNullable(System.getProperty(CONFIG_LOCATIONS_PROPERTY_ALIAS)))
                               .orElse("")), new Properties(), resources);
    }

    private FluxzeroAdditionalPropertiesSource(List<ConfigLocation> locations, Properties properties,
                                               PropertySource[] resources) {
        super(properties, true);
        this.locations = locations;
        live = locations.stream().anyMatch(ConfigLocation::watched);
        // Read limits and validation policy before opening any listed file.
        settings = live ? new Settings(PropertySource.join(EnvironmentVariablesSource.INSTANCE,
                                                           new SystemPropertiesSource(), PropertySource.join(resources)))
                : null;
        fixed = live ? new Properties[locations.size()] : null;
        for (int i = 0; i < locations.size(); i++) {
            var location = locations.get(i);
            var values = location.watched ? loadWatched(location, settings.limits) : loadLocation(location);
            if (live && !location.watched) {
                fixed[i] = values;
            }
            properties.putAll(values);
        }
    }

    private FluxzeroAdditionalPropertiesSource(Properties properties) {
        super(properties, true);
        locations = List.of();
        live = true;
        fixed = null;
        settings = null;
    }

    /** Resolves positive startup limits from the source that supplies the file list. */
    public static Limits readLimits(PropertySource source) {
        try {
            var defaults = Limits.DEFAULTS;
            return new Limits(source.getInteger(CONFIG_MAX_FILE_BYTES_PROPERTY, defaults.maxFileBytes()),
                              source.getInteger(CONFIG_MAX_CONCURRENT_READS_PROPERTY, defaults.maxConcurrentReads()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected integer maxFileBytes and maxConcurrentReads");
        }
    }

    /** Binds one live file layer to the supplied chain and its encryption. Returns null for static configuration. */
    public static LiveFiles liveFiles(PropertySource source) {
        var layer = DefaultPropertySource.fileLayer(source instanceof DecryptingPropertySource d ? d.delegate() : source);
        var original = layer.original();
        var entries = liveLocations(source, original);
        if (entries == null) {
            return null;
        }
        if (original != null && original.getClass() != FluxzeroAdditionalPropertiesSource.class) {
            throw new IllegalArgumentException("Use a PropertySource.Decorator around live file sources");
        }
        var base = source instanceof DecryptingPropertySource d ? d : new DecryptingPropertySource(source);
        var settings = original != null && original.settings != null ? original.settings : new Settings(base);
        return new LiveFiles(base, layer, entries, settings);
    }

    private static List<ConfigLocation> liveLocations(PropertySource source, FluxzeroAdditionalPropertiesSource original) {
        if (original != null && !original.locations.isEmpty()) {
            return original.live ? original.locations : null;
        }
        String configured = source.get(CONFIG_LOCATIONS_PROPERTY);
        if (configured == null) {
            configured = source.get(CONFIG_LOCATIONS_PROPERTY_ALIAS);
        }
        if (configured == null || !configured.toLowerCase(Locale.ROOT).contains("watch:")) {
            return null;
        }
        var entries = locations(configured);
        return entries.stream().anyMatch(ConfigLocation::watched) ? entries : null;
    }

    /** The selected local files and their position in this application's property chain. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class LiveFiles {
        private final DecryptingPropertySource base;
        private final FileLayer fileLayer;
        private final List<ConfigLocation> locations;
        private final Settings settings;

        /** Retains the limits used by the initial read, even when the file defines these properties. */
        public Limits limits() {
            return settings.limits;
        }

        /** Startup snapshots in declaration order. Live slots are filled on first delivery. */
        public Properties[] fixedLayers() {
            var original = fileLayer.original();
            var result = new Properties[locations.size()];
            for (int i = 0; i < result.length; i++) {
                var location = locations.get(i);
                if (!location.watched) {
                    result[i] = original == null || original.fixed == null
                            ? loadLocation(location) : (Properties) original.fixed[i].clone();
                }
            }
            return result;
        }

        /** Path at a zero-based position, or null for a fixed layer. */
        public Path watchedPath(int index) {
            var entry = locations.get(index);
            return entry.watched ? entry.path() : null;
        }

        /** Parses the delivered bytes or removes an optional file's overrides. */
        public Properties read(int index, FileWatcher.Change change) throws IOException {
            if (change instanceof FileWatcher.FileRefreshed file) {
                return parse(locations.get(index).path(), file.contents());
            }
            if (!locations.get(index).optional) {
                throw new FileNotFoundException();
            }
            return new Properties();
        }

        /**
         * Resolve every declaration of a live file, including values hidden by higher-priority sources.
         * Validate each layer against the same effective snapshot, including references across files.
         * Placeholders and direct lookups retain the supplied startup values, including absent settings
         * represented by null. Reject the file if a value cannot be decrypted.
         * For sources that substitute placeholders, a missing key without a default rejects a watched
         * declaration unless {@value #CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS_PROPERTY} is false.
         * Each pass over a layer or the effective values allows 65,536 substitutions and 2,097,152 substituted UTF-16 code units.
         */
        public DecryptingPropertySource resolve(Properties[] layers, Map<String, String> startup) {
            int capacity = 0;
            for (var layer : layers) {
                capacity = Math.min(16_384, capacity + layer.size());
            }
            var combined = new Properties(capacity);
            // Only mixed lists need to distinguish live keys from unrelated fixed declarations.
            var watchedKeys = locations.stream().allMatch(ConfigLocation::watched) ? null : new HashSet<>();
            for (int i = 0; i < layers.length; i++) {
                combined.putAll(layers[i]);
                if (watchedKeys != null) {
                    if (locations.get(i).watched) {
                        watchedKeys.addAll(layers[i].keySet());
                    } else {
                        watchedKeys.removeAll(layers[i].keySet());
                    }
                }
            }
            var files = new FluxzeroAdditionalPropertiesSource(combined, startup);
            var snapshot = files.overlay(base, fileLayer);
            var decrypt = fileLayer.validator(base.getEncryption());
            for (int i = 0; i < layers.length; i++) {
                if (locations.get(i).watched) {
                    var values = new FluxzeroAdditionalPropertiesSource(layers[i]);
                    PropertySource resolved = files.substituting
                            ? new SubstitutingPropertySource(values, files.resolver) : values;
                    SubstitutingPropertySource.validate(key -> decrypt.apply(resolved.get(key)), layers[i].keySet(),
                                                        settings.failOnUnresolvedPlaceholders);
                }
            }
            // Validate effective values through custom decorators as well. A pinned absence removes the key.
            if (watchedKeys != null) {
                watchedKeys.retainAll(combined.keySet());
            }
            SubstitutingPropertySource.validate(snapshot, watchedKeys == null ? combined.keySet() : watchedKeys, false);
            return snapshot;
        }
    }

    /**
     * Parse one bounded file snapshot without reopening its path. A file can declare up to 16,384
     * properties with at most 2,097,152 UTF-16 code units in flattened keys and values.
     * Blank keys, duplicate declarations and JSON null properties are rejected.
     */
    static Properties parse(Path path, byte[] contents) throws IOException {
        Properties properties = new Properties() {
            private int characters;

            @Override
            public synchronized Object put(Object key, Object value) {
                characters += key.toString().length() + value.toString().length();
                if (size() >= 16_384 || characters > 2 * 1024 * 1024 || key.toString().isBlank()) {
                    throw new IllegalArgumentException("Invalid or oversized live property set");
                }
                if (containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate property in live configuration");
                }
                return super.put(key, value);
            }
        };
        if (path.toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
            var node = JsonUtils.writer.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                                                      DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(contents);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Expected a JSON configuration object");
            }
            FluxzeroPropertiesSource.flattenJsonProperties(properties, "", node, true);
        } else {
            properties.load(new ByteArrayInputStream(contents));
        }
        return properties;
    }

    FluxzeroAdditionalPropertiesSource(Properties properties, Map<String, String> startup) {
        this(properties);
        // Pin startup settings in the combined snapshot. Validate original declarations separately.
        startup.forEach((name, value) -> properties.compute(name, (key, previous) -> value));
    }

    DecryptingPropertySource overlay(DecryptingPropertySource base, FileLayer fileLayer) {
        var source = fileLayer.snapshot().apply(this);
        if (substituting && resolver == null) {
            resolver = base.bind(source);
        }
        return new DecryptingPropertySource(source, base.getEncryption(), true) {
            private final PropertySource lookup = base.bind(super::get);

            @Override
            public String get(String name) {
                return lookup.get(name);
            }
        };
    }

    PropertySource liveLayer() {
        substituting = true;
        return new SubstitutingPropertySource(this, name -> resolver.get(name));
    }

    private static Properties loadWatched(ConfigLocation location, Limits limits) {
        try {
            return parse(location.path(), FileWatcher.read(location.path(), limits));
        } catch (NoSuchFileException e) {
            if (location.optional()) {
                return new Properties();
            }
            throw new IllegalStateException("Required configuration unavailable");
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Could not load initial configuration");
        }
    }

    private static Properties loadLocation(ConfigLocation location) {
        try {
            return loadRequiredLocation(location.value());
        } catch (FileNotFoundException e) {
            if (location.optional()) {
                log.debug("Optional Fluxzero configuration location {} was not found", location.value());
                return new Properties();
            }
            throw new IllegalStateException("Fluxzero configuration location %s was not found".formatted(
                    location.value()), e);
        } catch (Exception e) {
            throw new IllegalStateException("Could not load Fluxzero configuration location %s".formatted(
                    location.value()), e);
        }
    }

    private static Properties loadRequiredLocation(String location) throws Exception {
        if (location.startsWith("classpath:")) {
            return loadClasspathLocation(location.substring("classpath:".length()));
        }
        Path path = location.startsWith("file:") ? filePath(location) : Path.of(location);
        if (!Files.exists(path)) {
            throw new FileNotFoundException(path.toString());
        }
        try (InputStream inputStream = Files.newInputStream(path)) {
            return load(inputStream, path.toString());
        }
    }

    @SneakyThrows
    private static Properties loadClasspathLocation(String location) {
        Properties result = new Properties();
        String normalized = location.startsWith("/") ? location.substring(1) : location;
        var resources = Collections.list(FluxzeroAdditionalPropertiesSource.class.getClassLoader()
                                             .getResources(normalized)).reversed();
        if (resources.isEmpty()) {
            throw new FileNotFoundException("classpath:" + normalized);
        }
        for (URL resource : resources) {
            try (InputStream inputStream = resource.openStream()) {
                result.putAll(load(inputStream, normalized));
            }
        }
        return result;
    }

    private static Properties load(InputStream inputStream, String location) throws Exception {
        if (location.toLowerCase(Locale.ROOT).endsWith(".json")) {
            return FluxzeroPropertiesSource.loadJsonProperties(inputStream);
        }
        Properties properties = new Properties();
        properties.load(inputStream);
        return properties;
    }

    private static Path filePath(String location) {
        URI uri = URI.create(location);
        return uri.isOpaque() ? Path.of(location.substring("file:".length())) : Path.of(uri);
    }

    /** Parses the same ordered, optionally prefixed locations as the startup source. */
    private static List<ConfigLocation> locations(String locations) {
        var result = Arrays.stream(locations.split(",")).filter(s -> !s.isBlank()).map(ConfigLocation::parse).toList();
        if (result.stream().anyMatch(ConfigLocation::watched)) {
            var files = new HashSet<Path>();
            for (var location : result) {
                var path = location.path();
                if (path == null ? location.watched : path.toAbsolutePath().getParent() == null
                        || !files.add(path.toAbsolutePath().normalize())) {
                    throw new IllegalArgumentException("Expected distinct files and only static classpath locations");
                }
            }
        }
        return result;
    }

    /** One explicit file or classpath entry. Classpath entries are snapshots. */
    record ConfigLocation(boolean optional, boolean watched, String value) {
        /** Returns the local file, or null for a classpath entry. */
        public Path path() {
            return value.startsWith("classpath:") ? null : value.startsWith("file:") ? filePath(value) : Path.of(value);
        }

        private static ConfigLocation parse(String rawValue) {
            String value = rawValue.trim();
            boolean watched = value.regionMatches(true, 0, "watch:", 0, 6);
            if (watched) {
                value = value.substring(6).trim();
            }
            boolean optional = value.regionMatches(true, 0, "optional:", 0, 9);
            if (optional) {
                value = value.substring(9).trim();
            }
            if (value.isBlank() || value.regionMatches(true, 0, "watch:", 0, 6)
                    || value.regionMatches(true, 0, "optional:", 0, 9)) {
                throw new IllegalArgumentException("Invalid Fluxzero configuration location");
            }
            return new ConfigLocation(optional, watched, value);
        }
    }
}
