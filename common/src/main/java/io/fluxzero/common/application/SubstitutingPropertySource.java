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

import lombok.RequiredArgsConstructor;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Property source decorator that resolves placeholders in values returned by its delegate.
 */
class SubstitutingPropertySource implements PropertySource {
    // Limit expansion only while validating a candidate. All sources use the same placeholder syntax.
    private static final ScopedValue<Budget> budget = ScopedValue.newInstance();

    static void validate(PropertySource source, Set<Object> keys, boolean failOnUnresolvedPlaceholders) {
        ScopedValue.where(budget, new Budget(failOnUnresolvedPlaceholders)).run(() -> {
            for (Object name : keys) {
                source.require((String) name);
            }
        });
    }

    @RequiredArgsConstructor
    private static final class Budget {
        private final boolean failOnUnresolvedPlaceholders;
        private int remaining = 2 * 1024 * 1024;
        private int replacements = 65_536;

        void accept(String value) {
            remaining -= value.length();
            if (remaining < 0 || --replacements < 0) {
                throw new IllegalArgumentException("Live configuration expansion limit exceeded");
            }
        }
    }

    private final PropertySource delegate;
    private final PropertySource resolver;
    private final ThreadLocal<Set<String>> resolving = ThreadLocal.withInitial(HashSet::new);

    SubstitutingPropertySource(PropertySource delegate, PropertySource resolver) {
        this.delegate = delegate;
        this.resolver = resolver;
    }

    @Override
    public String get(String name) {
        String value = delegate.get(name);
        if (value == null || !value.contains("${") || !substitutionPattern.matcher(value).find()) {
            return value;
        }

        Set<String> names = resolving.get();
        if (!names.add(name)) {
            throw new IllegalStateException("Recursive substitution detected for property \"%s\"".formatted(name));
        }
        try {
            return substituteOrOriginal(value);
        } finally {
            names.remove(name);
            if (names.isEmpty()) {
                resolving.remove();
            }
        }
    }

    private String substituteOrOriginal(String template) {
        Budget limit = budget.isBound() ? budget.get() : null;
        String current = template;
        while (true) {
            Matcher matcher = substitutionPattern.matcher(current);
            StringBuilder result = new StringBuilder();
            boolean found = false;
            while (matcher.find()) {
                found = true;
                String value = resolvePlaceholder(matcher.group(1));
                if (value == null) {
                    if (limit != null && limit.failOnUnresolvedPlaceholders) {
                        throw new IllegalArgumentException("Unresolved configuration placeholder");
                    }
                    return template;
                }
                if (limit != null) {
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
                return next;
            }
            current = next;
        }
    }

    private String resolvePlaceholder(String key) {
        var keyWithDefault = key.split(":", 2);
        if (keyWithDefault.length == 1) {
            return resolver.get(key);
        }
        String value = resolver.get(keyWithDefault[0]);
        return value == null ? keyWithDefault[1] : value;
    }
}
