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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.deser.std.FromStringDeserializer;
import com.fasterxml.jackson.databind.util.ClassUtil;
import io.fluxzero.sdk.common.serialization.DeserializationException;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/** Preserve Jackson's null handling and contextual configuration while checking the original scalar token. */
final class ExactScalars extends DelegatingDeserializer {
    private final Class<?> type;

    static JsonDeserializer<?> guard(Class<?> type, JsonDeserializer<?> delegate) {
        Class<?> boxed = type.isPrimitive() ? ClassUtil.wrapperType(type) : type;
        if (type == byte[].class || type == float[].class || type == double[].class) {
            return new ExactScalars(type, delegate);
        }
        return boxed == Byte.class || boxed == Float.class || boxed == Double.class || boxed == String.class
               || boxed == Instant.class || boxed.isEnum() || delegate instanceof FromStringDeserializer<?>
               ? new ExactScalars(boxed, delegate) : delegate;
    }

    private ExactScalars(Class<?> type, JsonDeserializer<?> delegate) {
        super(delegate);
        this.type = type;
    }

    @Override
    protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> delegate) {
        return new ExactScalars(type, delegate);
    }

    @Override
    public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (type == String.class || type == Instant.class || type.isEnum()
            || _delegatee instanceof FromStringDeserializer<?>) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                throw new DeserializationException("Expected a JSON string");
            }
            String text = parser.getText();
            if (type == String.class) {
                return text;
            }
            if (type == Instant.class) {
                try {
                    return Instant.parse(text);
                } catch (DateTimeParseException e) {
                    throw new DeserializationException("Expected an ISO-8601 instant", e);
                }
            }
            if (type.isEnum() && !text.equals(text.strip())) {
                throw new DeserializationException("Expected an exact JSON enum name");
            }
            return super.deserialize(parser, context);
        }
        if (type.isArray()) {
            if (!parser.isExpectedStartArrayToken()) {
                throw new DeserializationException("Expected a JSON array of numbers");
            }
            return super.deserialize(new JsonParserDelegate(parser) {
                @Override
                public JsonToken nextToken() throws IOException {
                    JsonToken token = super.nextToken();
                    if (token != JsonToken.END_ARRAY) {
                        checkNumber(parser, type.componentType());
                    }
                    return token;
                }
            }, context);
        }
        checkNumber(parser, type);
        return super.deserialize(parser, context);
    }

    private static void checkNumber(JsonParser parser, Class<?> type) throws IOException {
        if (type == Byte.class || type == byte.class) {
            if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                int value = parser.getIntValue();
                if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
                    return;
                }
            }
            throw new DeserializationException("Expected a signed JSON byte");
        }
        if (!parser.hasToken(JsonToken.VALUE_NUMBER_FLOAT) && !parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            throw new DeserializationException("Expected a JSON number");
        }
        double value = type == Float.class || type == float.class ? parser.getFloatValue() : parser.getDoubleValue();
        if (!Double.isFinite(value) || value == 0 && parser.getDecimalValue().signum() != 0) {
            throw new DeserializationException("JSON number exceeds floating-point range");
        }
    }
}
