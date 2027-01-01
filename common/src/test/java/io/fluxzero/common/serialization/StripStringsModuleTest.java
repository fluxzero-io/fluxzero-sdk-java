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

package io.fluxzero.common.serialization;

import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StripStringsModuleTest {
    // JsonUtils uses the alternative module in tests, so build a mapper with the module that applications use.
    private final JsonMapper mapper = JsonMapper.builder().addModule(new StripStringsModule()).build();

    record Texts(String text, List<String> list, Map<String, String> map, String last) {}

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"last\": \"inner\"}", "[]", "[\"a\"]"})
    void refusesNestedValues(String nested) {
        for (String field : List.of("\"text\": %s", "\"list\": [%s]", "\"map\": {\"key\": %s}")) {
            String json = "{" + field.formatted(nested) + ", \"last\": \"outer\"}";
            var failure = assertThrows(MismatchedInputException.class, () -> mapper.readValue(json, Texts.class));
            assertTrue(failure.getMessage().contains("java.lang.String"), failure.getMessage());
            var tree = assertThrows(IllegalArgumentException.class,
                                    () -> mapper.convertValue(mapper.readTree(json), Texts.class));
            assertInstanceOf(MismatchedInputException.class, tree.getCause());
        }
        assertThrows(MismatchedInputException.class, () -> mapper.readValue(nested, String.class));
    }

    @Test
    void readsPlainValuesAsTrimmedText() throws Exception {
        assertEquals(new Texts("1", Arrays.asList("a b", null, null, "true", "1.50"), Map.of("key", "x"), null),
                     mapper.readValue("""
                             {"text": 1, "list": [" a b ", " ", null, true, 1.50], "map": {"key": "x "}, "last": ""}""",
                                      Texts.class));
    }
}
