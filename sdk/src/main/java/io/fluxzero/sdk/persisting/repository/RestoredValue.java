/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.reflection.ReflectionUtils;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;

/**
 * Compares a value with its copy after serialization. Types of the application are compared by their fields: their own
 * {@code equals} can be absent, or ignore a field that was lost.
 */
final class RestoredValue {

    static boolean same(Object value, Object restored) {
        return same(value, restored, new HashSet<>());
    }

    private static boolean same(Object value, Object restored, Set<Pair> compared) {
        if (value == restored) { return true; }
        if (value == null || restored == null) { return false; }
        if (value instanceof Collection<?> a && restored instanceof Collection<?> b) {
            return a.size() == b.size() && (a instanceof Set<?> && !(a instanceof SortedSet<?>)
                    ? sameContent(a, b, compared) : sameElements(a, b, compared));
        }
        if (value instanceof Map<?, ?> a && restored instanceof Map<?, ?> b) {
            return a.size() == b.size() && (a instanceof SortedMap<?, ?>
                    ? sameElements(a.keySet(), b.keySet(), compared) : sameContent(a.keySet(), b.keySet(), compared))
                   && sameValues(a, b, compared);
        }
        if (value instanceof Optional<?> a && restored instanceof Optional<?> b) {
            return same(a.orElse(null), b.orElse(null), compared);
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            int length = Array.getLength(value);
            if (type != restored.getClass() || length != Array.getLength(restored)) { return false; }
            if (type.getComponentType().isPrimitive()) { return Objects.deepEquals(value, restored); }
            for (int i = 0; i < length; i++) {
                if (!same(Array.get(value, i), Array.get(restored, i), compared)) { return false; }
            }
            return true;
        }
        if (hasReliableEquals(value, type)) { return value.equals(restored); }
        if (type != restored.getClass()) { return false; }
        if (!compared.add(new Pair(value, restored))) { return true; }
        for (Field field : ReflectionUtils.getTypeMetadata(type).fields()) {
            if (!Modifier.isStatic(field.getModifiers())
                && !same(ReflectionUtils.getValue(field, value), ReflectionUtils.getValue(field, restored), compared)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameElements(Collection<?> value, Collection<?> restored, Set<Pair> compared) {
        Iterator<?> other = restored.iterator();
        for (Object element : value) {
            if (!other.hasNext() || !same(element, other.next(), compared)) { return false; }
        }
        return true;
    }

    /** Ignores the order, unless elements cannot be found because they have no {@code equals}. */
    private static boolean sameContent(Collection<?> value, Collection<?> restored, Set<Pair> compared) {
        Map<Object, Object> others = new HashMap<>();
        restored.forEach(element -> others.put(element, element));
        for (Object element : value) {
            if (!others.containsKey(element)) { return sameElements(value, restored, compared); }
            if (!same(element, others.get(element), compared)) { return false; }
        }
        return true;
    }

    private static boolean sameValues(Map<?, ?> value, Map<?, ?> restored, Set<Pair> compared) {
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            if (!restored.containsKey(entry.getKey())) { return sameElements(value.values(), restored.values(), compared); }
            if (!same(entry.getValue(), restored.get(entry.getKey()), compared)) { return false; }
        }
        return true;
    }

    /** The fields of these types can differ, or be inaccessible, while nothing is lost. */
    private static boolean hasReliableEquals(Object value, Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return loader == null || loader == ClassLoader.getPlatformClassLoader()
               || value instanceof Enum<?> || value instanceof Metadata;
    }

    /** Two instances that were compared. One instance can occur twice and be written differently each time. */
    private record Pair(Object value, Object restored) {
        @Override public boolean equals(Object other) {
            return other instanceof Pair pair && pair.value == value && pair.restored == restored;
        }

        @Override public int hashCode() {
            return 31 * System.identityHashCode(value) + System.identityHashCode(restored);
        }
    }

    private RestoredValue() {}
}
