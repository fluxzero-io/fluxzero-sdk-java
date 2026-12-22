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

import io.fluxzero.common.encryption.Encryption;
import lombok.Getter;

import java.util.HashMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * A layered {@link PropertySource} implementation used as the default source for resolving application properties in a
 * Fluxzero application.
 *
 * <p>This source provides a prioritized resolution order by chaining multiple individual sources:
 * <ol>
 *   <li>{@link EnvironmentVariablesSource} – highest precedence</li>
 *   <li>{@link SystemPropertiesSource}</li>
 *   <li>{@link FluxzeroAdditionalPropertiesSource} – extra locations declared with
 *       {@code FLUXZERO_CONFIG_LOCATIONS}</li>
 *   <li>{@link ApplicationEnvironmentPropertiesSource} – e.g. application-dev.properties</li>
 *   <li>{@link ApplicationPropertiesSource} – fallback base configuration</li>
 *   <li>{@link FluxzeroPropertiesSource} – Fluxzero-specific SDK defaults</li>
 * </ol>
 *
 * <p>Property values are resolved from the first source that defines them in this sequence.
 *
 * <p>This is used as the default property source in the {@code Fluxzero} client if no custom source is provided.
 */
public class DefaultPropertySource implements PropertySource {
    @Getter(lazy = true)
    private static final DefaultPropertySource instance = new DefaultPropertySource();

    private final PropertySource[] resources;
    private final FluxzeroAdditionalPropertiesSource additional;
    private final ScopedValue<PropertySource> replacement =
            getClass() == DefaultPropertySource.class ? null : ScopedValue.newInstance();

    public DefaultPropertySource() {
        this(new PropertySource[]{new ApplicationEnvironmentPropertiesSource(), new ApplicationPropertiesSource(),
                                  new FluxzeroPropertiesSource()}, null);
    }

    private DefaultPropertySource(PropertySource[] resources, FluxzeroAdditionalPropertiesSource snapshot) {
        this.resources = resources;
        additional = snapshot == null ? new FluxzeroAdditionalPropertiesSource(resources) : snapshot;
        PropertySource files = snapshot == null ? new SubstitutingPropertySource(additional, this) : snapshot.liveLayer();
        for (var resource : resources) {
            files = files.andThen(new SubstitutingPropertySource(resource, this));
        }
        delegate = EnvironmentVariablesSource.INSTANCE.andThen(new SystemPropertiesSource()).andThen(files);
    }

    /** Locate the file layer once. Snapshots rebuild only its enclosing wrappers and joins. */
    record FileLayer(FluxzeroAdditionalPropertiesSource original,
                     Function<FluxzeroAdditionalPropertiesSource, PropertySource> snapshot,
                     Function<String, String> decrypt) {
        private static final Function<String, String> direct = Function.identity();

        private FileLayer(FluxzeroAdditionalPropertiesSource original,
                          Function<FluxzeroAdditionalPropertiesSource, PropertySource> snapshot) {
            this(original, snapshot, direct);
        }

        // Each validation attempt owns its cache so the active snapshot never retains hidden values through it.
        Function<String, String> validator(Encryption encryption) {
            var cache = new HashMap<String, String>();
            var chain = thenDecrypt(encryption);
            Function<String, String> cached = value -> cache.computeIfAbsent(value, chain);
            return decrypt == direct ? DecryptingPropertySource.skipPlainText(encryption, cached) : cached;
        }

        private Function<String, String> thenDecrypt(Encryption encryption) {
            return decrypt.andThen(value -> value == null ? null : encryption.decrypt(value));
        }

        private FileLayer wrap(DecryptingPropertySource source) {
            return new FileLayer(original, snapshot.andThen(source::withDelegate), thenDecrypt(source.getEncryption()));
        }

        private FileLayer wrap(UnaryOperator<PropertySource> wrapper) {
            return new FileLayer(original, snapshot.andThen(wrapper), decrypt);
        }
    }

    static FileLayer fileLayer(PropertySource source) {
        if (source instanceof Decorator wrapper) {
            return fileLayer(wrapper.base()).wrap(wrapper::withBase);
        }
        if (source instanceof DecryptingPropertySource decrypting) {
            return fileLayer(decrypting.delegate()).wrap(decrypting);
        }
        var layer = find(source);
        // Explicit sources without a file layer need no extra JVM or environment lookups.
        return layer != null ? layer : new FileLayer(null, files -> files.liveLayer().andThen(source));
    }

    private static FileLayer find(PropertySource source) {
        if (source instanceof DefaultPropertySource defaults) {
            return new FileLayer(defaults.additional, defaults::withFiles);
        }
        if (source instanceof FluxzeroAdditionalPropertiesSource files) {
            // A directly installed file list exposes raw values. An empty layer can host a custom list.
            return new FileLayer(files, values -> files.locations.isEmpty() ? values.liveLayer() : values);
        }
        if (source instanceof JoinedPropertySource joined) {
            var first = find(joined.first);
            var next = find(joined.next);
            if (first == null) {
                return next == null ? null : next.wrap(joined.first::andThen);
            }
            if (next != null && first.original == next.original) {
                return new FileLayer(first.original,
                                     files -> first.snapshot.apply(files).andThen(next.snapshot.apply(files)),
                                     first.decrypt);
            }
            if (next != null && !next.original.locations.isEmpty()) {
                if (first.original.live && next.original.live) {
                    throw new IllegalArgumentException("Use one fluxzero.config.locations list for all watched files");
                }
                if (next.original.live || first.original.locations.isEmpty()) {
                    return next.wrap(joined.first::andThen);
                }
            }
            return first.wrap(values -> values.andThen(joined.next));
        }
        if (source instanceof Decorator wrapper) {
            var layer = find(wrapper.base());
            return layer == null ? null : layer.wrap(wrapper::withBase);
        }
        if (source instanceof DecryptingPropertySource decrypting) {
            var layer = find(decrypting.delegate());
            return layer == null ? null : layer.wrap(decrypting);
        }
        return null;
    }

    private PropertySource withFiles(FluxzeroAdditionalPropertiesSource files) {
        var snapshot = new DefaultPropertySource(resources, files);
        // Preserve a subclass's get override, including its delegation to super.get.
        PropertySource result = replacement == null ? snapshot
                : name -> ScopedValue.where(replacement, snapshot).call(() -> get(name));
        // A list declared by this source keeps its own placeholder scope after composition.
        if (!additional.locations.isEmpty()) {
            files.resolver = result;
        }
        return result;
    }

    private final PropertySource delegate;

    @Override
    public String get(String name) {
        return (replacement == null ? delegate : replacement.orElse(delegate)).get(name);
    }
}
