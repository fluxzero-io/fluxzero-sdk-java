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

package io.fluxzero.downstream;

import com.fasterxml.jackson.core.type.TypeReference;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingObject;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class PayloadClassDownstreamTest {
    @Test
    void infersNestedExpressionsAndMethodReferences() {
        var response = WebResponse.builder().payload("{\"value\":\"test\"}").build();
        assertEquals("test", JsonUtils.readTree(response.getPayloadAs(String.class)).path("value").asText());
        var text = response.getPayloadAs(String.class);
        assertTrue(text.startsWith("{"));
        Function<Class<String>, String> convert = response::getPayloadAs;
        assertEquals(text, convert.apply(String.class));
        Function<Type, String> legacyConvert = response::getPayloadAs;
        assertEquals(text, legacyConvert.apply(String.class));
        assertEquals(text, response.<String>getPayloadAs(String.class));
    }

    @Test
    void preservesParameterizedTypesAndExplicitTypeEscapeHatch() {
        HasMessage message = new Message(List.of("first", "second"));
        Type type = new TypeReference<List<String>>() {}.getType();
        List<String> result = message.getPayloadAs(type);
        assertEquals(List.of("first", "second"), result);
        Class<?> unknownClass = String.class;
        String text = new Message("value").getPayloadAs((Type) unknownClass);
        assertEquals("value", text);
        int number = new Message(42).getPayloadAs(int.class);
        assertEquals(42, number);
        assertNull(new Message(null).getPayloadAs(String.class));
    }

    @Test
    void dispatchesClassAndNullArgumentsToCustomTypeOverride() {
        var observed = new AtomicReference<Type>();
        var calls = new AtomicInteger();
        HasMessage message = new Message("unused") {
            @Override
            @SuppressWarnings("unchecked")
            public <R> R getPayloadAs(Type type) {
                observed.set(type);
                calls.incrementAndGet();
                return (R) "custom";
            }
        };
        assertEquals("custom", message.getPayloadAs(String.class));
        assertSame(String.class, observed.get());
        String nullResult = message.getPayloadAs(null);
        assertEquals("custom", nullResult);
        assertNull(observed.get());
        assertEquals(2, calls.get());
    }

    @Test
    void sharesLazyCacheWithTypeCallsIncludingNullResults() {
        var calls = new AtomicInteger();
        var object = new DeserializingObject<byte[], Data<byte[]>>(null, type -> {
            calls.incrementAndGet();
            return type == String.class ? "{\"value\":1}" : null;
        });
        assertEquals(0, calls.get());
        assertEquals(1, JsonUtils.readTree(object.getPayloadAs(String.class)).path("value").intValue());
        assertSame(object.getPayloadAs(String.class), object.getPayloadAs((Type) String.class));
        assertNull(object.getPayloadAs(Integer.class));
        assertNull(object.getPayloadAs((Type) Integer.class));
        assertEquals(2, calls.get());
        assertFalse(object.isDeserialized());
    }

    @Test
    void deserializingObjectClassOverloadUsesCustomTypeOverride() {
        var object = new DeserializingObject<byte[], Data<byte[]>>(null, type -> {
            throw new AssertionError("Must use the Type override");
        }) {
            @Override
            @SuppressWarnings("unchecked")
            public <R> R getPayloadAs(Type type) {
                return (R) "custom";
            }
        };
        assertEquals("custom", object.getPayloadAs(String.class));
    }
}
