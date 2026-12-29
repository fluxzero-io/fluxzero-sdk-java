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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.reflection.ReflectionUtils;
import lombok.SneakyThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Compares two values of a Model. Types of the application are compared by their fields: their own {@code equals} can be
 * absent, or ignore a field, for example because only the ID counts.
 */
public final class ModelValue {

    /** Whether an update changed a value. A transient field is not stored, so it can only hold what follows from others. */
    public static boolean changed(Object before, Object after) {
        return before != after && (!Objects.equals(before, after) || !new ModelValue(false).same(before, after));
    }

    /** Whether nothing of a value is lost in the copy that is read back after it is serialized. */
    public static boolean restored(Object value, Object copy) { return new ModelValue(true).same(value, copy); }

    private final boolean transientFields;
    private final Set<Pair> compared = new HashSet<>();

    private ModelValue(boolean transientFields) { this.transientFields = transientFields; }

    private boolean same(Object value, Object restored) {
        if (value == restored) { return true; }
        if (value == null || restored == null) { return false; }
        if (value instanceof Collection<?> a && restored instanceof Collection<?> b) {
            return a.size() == b.size() && (a instanceof Set<?> && !(a instanceof SortedSet<?>)
                    ? sameContent(a, b) : sameElements(a, b)) && sameOwnFields(a, b);
        }
        if (value instanceof Map<?, ?> a && restored instanceof Map<?, ?> b) {
            return a.size() == b.size() && (a instanceof SortedMap<?, ?>
                    ? sameElements(a.keySet(), b.keySet()) : sameContent(a.keySet(), b.keySet()))
                   && sameValues(a, b) && sameOwnFields(a, b);
        }
        if (value instanceof Optional<?> a && restored instanceof Optional<?> b) {
            return same(a.orElse(null), b.orElse(null));
        }
        if (value instanceof Map.Entry<?, ?> a && restored instanceof Map.Entry<?, ?> b) {
            return same(a.getKey(), b.getKey()) && same(a.getValue(), b.getValue());
        }
        if (value instanceof AtomicReference<?> a && restored instanceof AtomicReference<?> b) {
            return same(a.get(), b.get());
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return type == restored.getClass() && (type.getComponentType().isPrimitive()
                    ? Objects.deepEquals(value, restored)
                    : same(Arrays.asList((Object[]) value), Arrays.asList((Object[]) restored)));
        }
        if (value instanceof AtomicInteger || value instanceof AtomicLong || value instanceof AtomicBoolean) {
            return type == restored.getClass() && value.toString().equals(restored.toString());
        }
        if (value instanceof Enum<?> || value instanceof Metadata || !ofApplication(type)) { return value.equals(restored); }
        return type == restored.getClass() && sameFields(value, restored, field -> !field.getName().startsWith("$")
                && (transientFields || !Modifier.isTransient(field.getModifiers())));
    }

    /**
     * Compares a field. Its value can be computed when it is used, by Kotlin or by a getter of Lombok: then it follows
     * from the other fields, unless it was changed later.
     */
    @SneakyThrows
    private boolean sameField(Field field, Object value, Object restored) {
        Object a = ReflectionUtils.getValue(field, value), b = ReflectionUtils.getValue(field, restored);
        if (field.getType().getName().equals("kotlin.Lazy")) {
            Method content = field.getType().getMethod("getValue");
            return !(boolean) field.getType().getMethod("isInitialized").invoke(a)
                   || sameContent(content.invoke(a), content.invoke(b));
        }
        return same(a, b) || (isUnused(a) || isUnused(b))
                && same(ReflectionUtils.readProperty(field.getName(), value),
                        ReflectionUtils.readProperty(field.getName(), restored));
    }

    private static boolean isUnused(Object value) { return value instanceof AtomicReference<?> lazy && lazy.get() == null; }

    /** A type of a library, such as a regular expression, can have no {@code equals}. Then its text tells the difference. */
    @SneakyThrows
    private boolean sameContent(Object a, Object b) {
        return same(a, b) || a != null && b != null && a.getClass() == b.getClass()
                && (!ofApplication(a.getClass()) || ofKotlin(a.getClass()))
                && a.getClass().getMethod("equals", Object.class).getDeclaringClass() == Object.class
                && a.toString().equals(b.toString());
    }

    /** The application can add fields to a collection. Libraries keep its content in transient fields, except Kotlin. */
    private boolean sameOwnFields(Object value, Object restored) {
        return !ofApplication(value.getClass()) || sameFields(
                value, restored, field -> ofApplication(field.getDeclaringClass())
                                          && !Modifier.isTransient(field.getModifiers())
                                          && !ofKotlin(field.getDeclaringClass()));
    }

    private boolean sameFields(Object value, Object restored, Predicate<Field> filter) {
        if (!compared.add(new Pair(value, restored))) { return true; }
        for (Field field : ReflectionUtils.getTypeMetadata(value.getClass()).fields()) {
            if (Modifier.isStatic(field.getModifiers()) || !filter.test(field)) { continue; }
            if (!field.getDeclaringClass().isInstance(restored)) { return false; }
            if (!sameField(field, value, restored)) { return false; }
        }
        return true;
    }

    private boolean sameElements(Collection<?> value, Collection<?> restored) {
        Iterator<?> other = restored.iterator();
        for (Object element : value) {
            if (!other.hasNext() || !same(element, other.next())) { return false; }
        }
        return true;
    }

    /** Ignores the order, unless elements cannot be found because they have no {@code equals}. */
    private boolean sameContent(Collection<?> value, Collection<?> restored) {
        Map<Object, Object> others = new HashMap<>();
        restored.forEach(element -> others.put(element, element));
        for (Object element : value) {
            if (!others.containsKey(element)) { return sameElements(value, restored); }
            if (!same(element, others.get(element))) { return false; }
        }
        return true;
    }

    private boolean sameValues(Map<?, ?> value, Map<?, ?> restored) {
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            if (!restored.containsKey(entry.getKey())) { return sameElements(value.values(), restored.values()); }
            if (!same(entry.getValue(), restored.get(entry.getKey()))) { return false; }
        }
        return true;
    }

    /** The fields of other types can differ, or be inaccessible, while nothing is lost. */
    private static boolean ofApplication(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return loader != null && loader != ClassLoader.getPlatformClassLoader();
    }

    private static boolean ofKotlin(Class<?> type) { return type.getName().matches("kotlinx?\\..*"); }

    /** Two instances that were compared. One instance can occur twice and be written differently each time. */
    private record Pair(Object value, Object restored) {
        @Override public boolean equals(Object other) {
            return other instanceof Pair pair && pair.value == value && pair.restored == restored;
        }

        @Override public int hashCode() {
            return 31 * System.identityHashCode(value) + System.identityHashCode(restored);
        }
    }
}
