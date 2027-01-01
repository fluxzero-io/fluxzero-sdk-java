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

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.serialization.JsonUtils;
import lombok.Value;

import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Wrapper around a resolved parameter value in a web request.
 * <p>
 * This class is used internally by Fluxzero to abstract over raw parameter values retrieved
 * from different parts of a {@link WebRequestContext} (such as query strings, form data, path variables,
 * headers, or cookies).
 *
 * <h2>Usage</h2>
 * {@code ParameterValue} instances are returned by methods such as:
 * <ul>
 *   <li>{@link WebRequestContext#getParameter(String, WebParameterSource...)}</li>
 *   <li>{@link WebRequestContext#getQueryParameter(String)}</li>
 *   <li>{@link WebRequestContext#getFormParameter(String)}</li>
 * </ul>
 * These are used during web handler method resolution to supply method argument values.
 *
 * @see WebRequestContext
 */
@Value
public class ParameterValue {

    /**
     * The underlying parameter value.
     */
    Object value;

    /**
     * Returns whether a non-null parameter value is present.
     */
    public boolean hasValue() {
        return value != null;
    }

    /**
     * Converts the underlying value to the specified target type.
     * <p>
     * If the value is not present, {@code null} is returned. An array receives every value that the request supplies
     * under the name, except a {@code byte[]} or {@code char[]}, which holds a single value. A value that cannot be
     * read as the given type is refused with an exception.
     *
     * @param type the desired target type
     * @param <V>  the generic type to cast to
     * @return the converted value or {@code null} if unavailable
     */
    @SuppressWarnings("unchecked")
    public <V> V as(Class<V> type) {
        if (value == null || type.isInstance(value)) {
            return (V) value;
        }
        if (value instanceof List<?> values) {
            return holdsSeveralValues(type) ? (V) toArray(values, type.getComponentType())
                    : values.isEmpty() ? null : new ParameterValue(values.getFirst()).as(type);
        }
        if (value instanceof JsonNode node) {
            return JsonUtils.convertValue(node, type);
        }
        if (value instanceof WebFormPart part) {
            if (type == String.class) {
                return (V) part.asString();
            }
            if (type == byte[].class) {
                return (V) part.getContent();
            }
            if (type == InputStream.class) {
                return (V) part.getInputStream();
            }
            if (holdsSeveralValues(type)) {
                return (V) toArray(List.of(part), type.getComponentType());
            }
        }
        return JsonUtils.convertValue(toTree(value), type);
    }

    /**
     * Converts the underlying value to the declared type of a handler parameter, including its type arguments. A
     * collection or array receives every value that the request supplies under the name. A type variable of a generic
     * handler class is unknown here, so a type that contains one is converted as its class.
     *
     * @param declaredType the type as declared, such as {@code Set<UserId>}
     * @param rawType      the class of that type
     * @return the converted value or {@code null} if unavailable
     */
    Object as(Type declaredType, Class<?> rawType) {
        if (value == null || declaredType instanceof Class<?> || hasTypeVariable(declaredType)
            || declaredType instanceof JavaType known && !known.hasGenericTypes()) {
            return as(rawType);
        }
        if (value instanceof JsonNode node) {
            return JsonUtils.convertValue(node, declaredType);
        }
        JavaType type = JsonUtils.typeFactory().constructType(declaredType);
        JavaType elementType = type.isContainerType() && type.getContentType() != null
                ? type.getContentType() : type.containedTypeOrUnknown(0);
        if (value instanceof List<?> && rawType.isInstance(value) && containsOnly((List<?>) value, elementType)) {
            return value;
        }
        List<?> values = value instanceof List<?> list ? list : List.of(value);
        if (rawType.isArray()) {
            return toArray(values, elementType);
        }
        boolean acceptsAll = Iterable.class.isAssignableFrom(rawType);
        boolean hasParts = values.stream().anyMatch(WebFormPart.class::isInstance);
        Class<?> elementClass = elementType.getRawClass();
        if (rawType == Optional.class
            && (hasParts || holdsSeveralValues(elementClass) || Iterable.class.isAssignableFrom(elementClass))) {
            return Optional.ofNullable(as(elementType, elementClass));
        }
        if (acceptsAll && hasParts) {
            // A form part does not survive a conversion through JSON, so convert each like a single parameter.
            Collection<Object> result = JsonUtils.convertValue(List.of(), declaredType);
            values.forEach(part -> result.add(new ParameterValue(part).as(elementType, elementClass)));
            return result;
        }
        Object source = acceptsAll ? value : values.isEmpty() ? null : values.getFirst();
        return JsonUtils.convertValue(toTree(source), declaredType);
    }

    private static boolean holdsSeveralValues(Class<?> type) {
        return type.isArray() && type != byte[].class && type != char[].class;
    }

    private static Object toArray(List<?> values, Type elementType) {
        Class<?> elementClass = elementType instanceof JavaType type ? type.getRawClass() : (Class<?>) elementType;
        Object result = Array.newInstance(elementClass, values.size());
        for (int i = 0; i < values.size(); i++) {
            Array.set(result, i, new ParameterValue(values.get(i)).as(elementType, elementClass));
        }
        return result;
    }

    /** A text field of a multipart form is read like the same field of a URL-encoded form. */
    private static JsonNode toTree(Object value) {
        return JsonUtils.valueToTree(textOrValue(value));
    }

    static Object textOrValue(Object value) {
        return value instanceof WebFormPart part && !part.isFile() ? part.asString() : value;
    }

    private static boolean hasTypeVariable(Type type) {
        return switch (type) {
            case TypeVariable<?> ignored -> true;
            case ParameterizedType t ->
                    Arrays.stream(t.getActualTypeArguments()).anyMatch(ParameterValue::hasTypeVariable);
            case GenericArrayType t -> hasTypeVariable(t.getGenericComponentType());
            case WildcardType t -> Arrays.stream(t.getUpperBounds()).anyMatch(ParameterValue::hasTypeVariable);
            default -> false;
        };
    }

    private static boolean containsOnly(List<?> values, JavaType elementType) {
        return !elementType.hasGenericTypes() && values.stream().allMatch(elementType.getRawClass()::isInstance);
    }
}
