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

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Property source decorator that resolves placeholders in values returned by its delegate.
 */
class SubstitutingPropertySource implements PropertySource {
    private static final Pattern livePlaceholder = Pattern.compile("(?<!\\$)" + substitutionPattern);

    // Bound the complete resolution, including nested lookups through other sources, before appending.
    private static final ScopedValue<Expansion> expansion = ScopedValue.newInstance();

    private static final class Expansion {
        final boolean strict;
        boolean bounded;
        int depth;

        Expansion(boolean strict) {
            this.strict = strict;
            bounded = strict;
        }

        int remaining = 2 * 1024 * 1024;
        int replacements = 65_536;

        void accept(String value) {
            remaining -= value.length();
            if (remaining < 0 || --replacements < 0) {
                throw new IllegalArgumentException("Live configuration expansion limit exceeded");
            }
        }
    }

    static void validate(PropertySource source, Set<Object> keys, boolean strict) {
        ScopedValue.where(expansion, new Expansion(strict)).run(() -> {
            for (Object name : keys) {
                source.require((String) name);
            }
        });
    }

    private final PropertySource delegate;
    private final PropertySource resolver;
    private final boolean live;
    private final ThreadLocal<Set<String>> resolving = ThreadLocal.withInitial(HashSet::new);

    SubstitutingPropertySource(PropertySource delegate, PropertySource resolver, boolean live) {
        this.delegate = delegate;
        this.resolver = resolver;
        this.live = live;
    }

    @Override
    public String get(String name) {
        String value = delegate.get(name);
        if (value == null || !value.contains("${") || !substitutionPattern.matcher(value).find()) {
            return value;
        }

        boolean watched = delegate instanceof FluxzeroAdditionalPropertiesSource files && files.watched(name);
        if (live && !expansion.isBound()) {
            var scope = new Expansion(false);
            String result = ScopedValue.where(expansion, scope).call(() -> resolve(name, value, watched));
            return scope.bounded ? result.replace("$${", "${") : result;
        }
        return resolve(name, value, watched);
    }

    private String resolve(String name, String value, boolean watched) {
        Set<String> names = resolving.get();
        if (!names.add(name)) {
            throw new IllegalStateException("Recursive substitution detected for property \"%s\"".formatted(name));
        }
        try {
            if (watched) {
                var scope = expansion.get();
                scope.bounded = true;
                if (++scope.depth > 32) {
                    throw new IllegalArgumentException("Live property references nested too deeply");
                }
            }
            return substituteOrOriginal(value, resolver, watched);
        } finally {
            if (watched) {
                expansion.get().depth--;
            }
            names.remove(name);
            if (names.isEmpty()) {
                resolving.remove();
            }
        }
    }

    static String substitute(String template, PropertySource resolver) {
        if (template == null || !template.contains("${")) {
            return template;
        }
        // Keep escaped placeholders intact until all nested lookups and substitution passes have finished.
        return ScopedValue.where(expansion, new Expansion(true))
                .call(() -> substituteOrOriginal(template, resolver, false)).replace("$${", "${");
    }

    private static String substituteOrOriginal(String template, PropertySource resolver, boolean watched) {
        String current = template;
        Expansion limit = expansion.isBound() ? expansion.get() : null;
        int passes = 0;
        while (true) {
            if (limit != null && limit.bounded && ++passes > 32) {
                throw new IllegalArgumentException("Live property substitution did not converge");
            }
            // Static declarations use legacy dollar handling. Preserve escaped values returned by live references.
            Matcher matcher = (watched ? livePlaceholder : substitutionPattern).matcher(current);
            StringBuilder result = new StringBuilder();
            boolean found = false;
            while (matcher.find()) {
                found = true;
                String value = resolvePlaceholder(matcher.group(1), resolver);
                if (value == null) {
                    if (limit != null && limit.strict) {
                        throw new IllegalStateException("Unresolved live property");
                    }
                    return template;
                }
                if (limit != null && limit.bounded) {
                    watched |= value.contains("$${");
                    limit.accept(value);
                }
                matcher.appendReplacement(result, Matcher.quoteReplacement(value));
            }
            if (!found) {
                return current;
            }
            matcher.appendTail(result);
            String next = result.toString();
            if (next.equals(current)) {
                if (limit != null && limit.bounded) {
                    throw new IllegalArgumentException("Recursive live property");
                }
                return next;
            }
            current = next;
        }
    }

    private static String resolvePlaceholder(String key, PropertySource resolver) {
        var keyWithDefault = key.split(":", 2);
        if (keyWithDefault.length == 1) {
            return resolver.get(key);
        }
        String value = resolver.get(keyWithDefault[0]);
        return value == null ? keyWithDefault[1] : value;
    }
}
