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

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExactJsonBindingTest {
    @Test
    void rejectsUnknownFieldsEvenWhenThePropertyOrClassIgnoresThem() {
        record Expected(long revision) {}
        record Change(@JsonIgnoreProperties(ignoreUnknown = true) Expected expected) {}
        @JsonIgnoreProperties(ignoreUnknown = true) record Lenient(long revision) {}
        record OtherChange(Lenient expected) {}
        String valid = "{\"expected\":{\"revision\":2}}";
        assertEquals(new Change(new Expected(2)), ExactJsonBinding.bind(valid.getBytes(UTF_8), Change.class, false));
        String unknown = "{\"expected\":{\"revision\":2,\"extra\":1}}";
        reject(unknown, Change.class);
        reject(unknown, OtherChange.class);
    }

    @JsonDeserialize(using = IndexReader.class)
    record Index(int value) {}

    static class IndexReader extends JsonDeserializer<Index> {
        @Override
        public Index deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return new Index(parser.readValueAs(Integer.class));
        }
    }

    @Test
    void onlyTheTopLevelReaderLooksForTrailingTokens() {
        record Indexed(Index index, long revision) {}
        String json = "{\"index\":42,\"revision\":2}";
        assertEquals(new Indexed(new Index(42), 2), ExactJsonBinding.bind(json.getBytes(UTF_8), Indexed.class, false));
        reject(json + " {}", Indexed.class);
    }

    @Test
    void explicitPropertyReadersAndConstructorsControlTheirOwnConversions() {
        record Label(@JsonDeserialize(using = TextReader.class) String name, String code) {
            Label { code = code.strip(); }
        }
        byte[] json = "{\"name\":123,\"code\":\"  abc  \"}".getBytes(UTF_8);
        assertEquals(new Label("123", "abc"), ExactJsonBinding.bind(json, Label.class, false));
    }

    static class TextReader extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return parser.getValueAsString();
        }
    }

    @Test
    void exactEnvelopePreservesNumericTokensAndChecksTheEntireFrame() {
        record Revision(long revision) {}
        var valid = "{\"requestId\":1,\"request\":{\"revision\":2}}";
        assertEquals(new Revision(2), ExactJsonBinding.bind(valid.getBytes(UTF_8), Revision.class, true));
        assertThrows(DeserializationException.class, () -> ExactJsonBinding.bind(
                "{\"requestId\":1,\"request\":null}".getBytes(UTF_8), JsonNode.class, true));
        for (String invalid : List.of(valid + " {}", valid.replace("2", "2e0"), valid.replace("2", "2,\"extra\":2"),
                                      valid.replace("2", "2,\"revision\":3"), valid.replace("1,", "1,\"requestId\":1,"),
                                      "{\"requestId\":1}", "{\"request\":null}", "null", "")) {
            assertThrows(DeserializationException.class,
                         () -> ExactJsonBinding.bind(invalid.getBytes(UTF_8), Revision.class, true), invalid);
        }
    }

    @Test
    void numericMapKeysMustRoundTripWithoutCollisions() {
        record Data(Map<Byte, String> labels, Map<Double, String> amounts) {}
        String valid = "{\"labels\":{\"-1\":\"one\"},\"amounts\":{\"1.5\":\"two\"}}";
        assertEquals(new Data(Map.of((byte) -1, "one"), Map.of(1.5, "two")),
                     ExactJsonBinding.bind(valid.getBytes(UTF_8), Data.class, false));
        reject("{\"labels\":{\"-1\":\"first\",\"255\":\"second\"}}", Data.class);
        reject("{\"amounts\":{\"1e999\":\"overflow\"}}", Data.class);
        reject("{\"amounts\":{\"NaN\":\"not a number\"}}", Data.class);
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(name = "item", value = Item.class))
    interface Entry {}

    record Item(@JsonAlias("rev") long revision, String label) implements Entry {}

    @Test
    void aliasesCanOnlyAssignAPropertyOncePerObject() {
        record Change(@JsonAlias({"rev", "version"}) long revision, String label) {}
        String json = "[{\"rev\":1},{\"version\":2},{\"revision\":3}]";
        assertArrayEquals(new Change[]{new Change(1, null), new Change(2, null), new Change(3, null)},
                          (Change[]) ExactJsonBinding.bind(json.getBytes(UTF_8), Change[].class, false));
        reject("{\"revision\":1,\"rev\":2,\"label\":\"x\"}", Change.class);
        reject("{\"rev\":1,\"revision\":2,\"label\":\"x\"}", Change.class);
        reject("{\"rev\":1,\"version\":2}", Change.class);
        String typed = "{\"revision\":1,\"kind\":\"item\"}";
        assertEquals(new Item(1, null), ExactJsonBinding.bind(typed.getBytes(UTF_8), Entry.class, false));
        reject("{\"revision\":1,\"kind\":\"item\",\"rev\":2}", Entry.class);
    }

    @Test
    void equivalentUuidKeysCannotOverwriteAnEntry() {
        record Data(Map<UUID, Integer> items) {}
        String id = "aaaaaaaa-0000-0000-0000-000000000000";
        String valid = "{\"items\":{\"%s\":1}}".formatted(id);
        assertEquals(new Data(Map.of(UUID.fromString(id), 1)),
                     ExactJsonBinding.bind(valid.getBytes(UTF_8), Data.class, false));
        String json = "{\"items\":{\"%s\":1,\"%s\":2}}".formatted(id.toUpperCase(), id);
        reject(json, Data.class);
    }

    record Time(Instant timestamp) {}

    @Test
    void floatingPointBoundsAndTimeValues() {
        var values = (Arrays) ExactJsonBinding.bind(
                "{\"amounts\":[0.0,5e-324],\"ratios\":[-0.0,1.4e-45]}".getBytes(UTF_8), Arrays.class, false);
        assertArrayEquals(new double[]{0, Double.MIN_VALUE}, values.amounts);
        assertArrayEquals(new float[]{-0f, Float.MIN_VALUE}, values.ratios);
        for (String field : List.of("\"amounts\":[1e-999]", "\"ratios\":[-1e-99]")) {
            reject("{" + field + "}", Arrays.class);
        }
        assertEquals(new Time(Instant.EPOCH), ExactJsonBinding.bind(
                "{\"timestamp\":\"1970-01-01T00:00:00Z\"}".getBytes(UTF_8), Time.class, false));
        for (String value : List.of("0", "1e999", "\"invalid\"")) {
            reject("{\"timestamp\":" + value + "}", Time.class);
        }
    }

    enum State { OPEN }

    record Arrays(byte[] small, double[] amounts, float[] ratios) {}

    @Test
    void primitiveArraysFollowTheSameScalarRules() {
        var valid = (Arrays) ExactJsonBinding.bind(
                "{\"small\":[-128,127],\"amounts\":[2.5],\"ratios\":[1]}".getBytes(UTF_8), Arrays.class, false);
        assertArrayEquals(new byte[]{-128, 127}, valid.small);
        assertArrayEquals(new double[]{2.5}, valid.amounts);
        assertArrayEquals(new float[]{1}, valid.ratios);
        for (String field : List.of("\"small\":[255]", "\"amounts\":[1e999]", "\"amounts\":[\"NaN\"]",
                                    "\"ratios\":[1e60]", "\"ratios\":[null]", "\"small\":\"Ag==\"",
                                    "\"small\":[0,128]", "\"small\":[2.0]", "\"amounts\":[1,1e-999]",
                                    "\"ratios\":[1,\"2\"]")) {
            reject("{" + field + "}", Arrays.class);
        }
    }

    @Test
    void exactNumbersRespectPrimitiveAndBoxedNullability() {
        record Numbers(float ratio, double value, byte small, Float optional) {}
        String json = "{\"ratio\":0.5,\"value\":2.0,\"small\":-128,\"optional\":null}";
        assertEquals(new Numbers(0.5f, 2, (byte) -128, null),
                     ExactJsonBinding.bind(json.getBytes(UTF_8), Numbers.class, false));
        for (String token : List.of("0.5", "2.0", "-128")) {
            reject(json.replace(token, "null"), Numbers.class);
        }
    }

    @Test
    void stringBasedTypesRequireAStringToken() {
        record Link(URI target, UUID id) {}
        String json = "{\"target\":\"/changes\",\"id\":\"00000000-0000-0000-0000-000000000001\"}";
        assertEquals(new Link(URI.create("/changes"), new UUID(0, 1)),
                     ExactJsonBinding.bind(json.getBytes(UTF_8), Link.class, false));
        reject("{\"target\":true}", Link.class);
        reject("{\"id\":1234567890123456789012}", Link.class);
    }

    record Scalars(Byte small, Double amount, Float ratio, State state, List<String> names) {}

    @ParameterizedTest
    @ValueSource(strings = {"\"small\":128", "\"small\":-129", "\"amount\":1e999", "\"ratio\":1e60",
                            "\"ratio\":\"NaN\"", "\"amount\":\"Infinity\"", "\"state\":\" OPEN \"",
                            "\"state\":0", "\"names\":[false]", "\"amount\":1e-999", "\"ratio\":-1e-99"})
    void scalarBindingRejectsOverflowAndImplicitConversions(String field) {
        reject("{" + field + "}", Scalars.class);
    }

    private static void reject(String json, Class<?> type) {
        assertThrows(DeserializationException.class, () -> ExactJsonBinding.bind(json.getBytes(UTF_8), type, false), json);
    }
}
