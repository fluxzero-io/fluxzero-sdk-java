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
     * If the value is not present, {@code null} is returned. A value that cannot be read as the given type is refused
     * with an exception.
     *
     * @param type the desired target type
     * @param <V>  the generic type to cast to
     * @return the converted value or {@code null} if unavailable
     */
    public <V> V as(Class<V> type) {
        Object rawValue = value;
        if (rawValue == null) {
            return null;
        }
        if (rawValue instanceof List<?> values && !type.isInstance(rawValue)) {
            rawValue = values.isEmpty() ? null : values.getFirst();
            if (rawValue == null) {
                return null;
            }
        }
        if (type.isInstance(rawValue)) {
            return type.cast(rawValue);
        }
        if (rawValue instanceof WebFormPart part) {
            if (type == String.class) {
                return type.cast(part.asString());
            }
            if (type == byte[].class) {
                return type.cast(part.getContent());
            }
            if (type == InputStream.class) {
                return type.cast(part.getInputStream());
            }
        }
        if (rawValue instanceof JsonNode node) {
            return JsonUtils.convertValue(node, type);
        }
        return JsonUtils.convertValue(JsonUtils.valueToTree(rawValue), type);
    }

    /**
     * Converts the underlying value to the declared type of a handler parameter, including its type arguments. A
     * collection receives every value that the request supplies under the name. A type variable of a generic handler
     * class is unknown here, so a type that contains one is converted as its class.
     *
     * @param declaredType the type as declared, such as {@code Set<UserId>}
     * @param rawType      the class of that type
     * @return the converted value or {@code null} if unavailable
     */
    Object as(Type declaredType, Class<?> rawType) {
        if (value == null || declaredType instanceof Class<?> || hasTypeVariable(declaredType)) {
            return as(rawType);
        }
        if (value instanceof JsonNode node) {
            return JsonUtils.convertValue(node, declaredType);
        }
        JavaType type = JsonUtils.typeFactory().constructType(declaredType);
        JavaType elementType = type.isCollectionLikeType() ? type.getContentType() : type.containedTypeOrUnknown(0);
        if (value instanceof List<?> && rawType.isInstance(value) && containsOnly((List<?>) value, elementType)) {
            return value;
        }
        boolean acceptsAll = Iterable.class.isAssignableFrom(rawType);
        List<?> values = value instanceof List<?> list ? list : List.of(value);
        if (values.stream().anyMatch(WebFormPart.class::isInstance)) {
            // A form part does not survive a conversion through JSON, so convert each like a single parameter.
            if (acceptsAll) {
                Collection<Object> result = JsonUtils.convertValue(List.of(), declaredType);
                values.forEach(part -> result.add(new ParameterValue(part).as(elementType.getRawClass())));
                return result;
            }
            if (rawType == Optional.class) {
                return Optional.ofNullable(as(elementType.getRawClass()));
            }
        }
        Object source = acceptsAll ? value : values.isEmpty() ? null : values.getFirst();
        return JsonUtils.convertValue(JsonUtils.valueToTree(source), declaredType);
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
