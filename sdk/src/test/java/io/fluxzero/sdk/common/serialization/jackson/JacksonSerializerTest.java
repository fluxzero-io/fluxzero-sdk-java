/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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
 *
 */

package io.fluxzero.sdk.common.serialization.jackson;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonSubTypes.Type;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.search.SearchExclude;
import io.fluxzero.common.search.SearchInclude;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.serialization.RegisterType;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingObject;
import io.fluxzero.sdk.common.serialization.FilterContent;
import io.fluxzero.sdk.common.serialization.UnknownTypeStrategy;
import io.fluxzero.sdk.common.serialization.casting.Downcast;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.serialization.JsonUtils.valueToTree;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JacksonSerializerTest {
    private static final String TYPE =
            "io.fluxzero.sdk.common.serialization.jackson.JacksonSerializerTest$RevisedObject";
    private static final String FIRST_MESSAGE_TYPE =
            "io.fluxzero.sdk.common.serialization.jackson.JacksonSerializerTest$FirstMessageObject";
    private static final String DROPPED_MESSAGE_TYPE =
            "io.fluxzero.sdk.common.serialization.jackson.JacksonSerializerTest$DroppedMessageObject";
    private static final String METADATA_MESSAGE_TYPE =
            "io.fluxzero.sdk.common.serialization.jackson.JacksonSerializerTest$MetadataMessageObject";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JacksonSerializer serializer = new JacksonSerializer(List.of(new CasterStub()));

    private class InnerList<E> extends ArrayList<E> {
    }

    @Test
    void testSerialization() {
        Data<byte[]> data = serializer.serialize(new RevisedObject("test", 42));
        assertEquals(TYPE, data.getType());
        assertEquals(3, data.getRevision());
    }

    @Test
    void testDeserializeWithoutUpcasting() {
        RevisedObject testObject = new RevisedObject("test", 42);
        assertEquals(testObject, serializer.deserialize(serializer.serialize(testObject)));
    }

    @Test
    void deserializesAByteRangeWithoutMaterializingItsSupplier() throws Exception {
        byte[] json = objectMapper.writeValueAsBytes(new RevisedObject("range", 42));
        byte[] source = new byte[json.length + 4];
        System.arraycopy(json, 0, source, 2, json.length);
        Data.ByteArrayView view = new Data.ByteArrayView() {
            @Override
            public byte[] array() {
                return source;
            }

            @Override
            public int offset() {
                return 2;
            }

            @Override
            public int length() {
                return json.length;
            }

            @Override
            public byte[] get() {
                throw new AssertionError("Byte range was materialized");
            }
        };
        JacksonSerializer subject = new JacksonSerializer();

        RevisedObject result = subject.deserialize(
                new Data<>(view, TYPE, 3, Data.JSON_FORMAT));

        assertEquals(new RevisedObject("range", 42), result);
    }

    @Test
    void deserializesRegisteredSimpleTypeName() throws JsonProcessingException {
        RegisteredPayload expected = new RegisteredPayload("test");
        Data<byte[]> data = new Data<>(objectMapper.writeValueAsBytes(expected), "RegisteredPayload", 0,
                                      Data.JSON_FORMAT);

        assertEquals(expected, serializer.deserialize(data));
    }

    @Test
    void deserializesRegisteredPartialTypeName() throws JsonProcessingException {
        RegisteredPayload expected = new RegisteredPayload("test");
        Data<byte[]> data = new Data<>(objectMapper.writeValueAsBytes(expected),
                                      "JacksonSerializerTest$RegisteredPayload", 0, Data.JSON_FORMAT);

        assertEquals(expected, serializer.deserialize(data));
    }

    @Test
    void testDeserializeWithUpcasting() throws JsonProcessingException {
        RevisedObject expected = new RevisedObject("test", 5);
        assertEquals(expected, serializer.deserialize(createRev0Data("test")));
    }

    @Test
    void testDeserializeStream() throws JsonProcessingException {
        List<RevisedObject> expected = asList(new RevisedObject("test0", 5), new RevisedObject("test2", 42));
        List<?> actual = serializer.deserialize(
                        Stream.of(createRev0Data(expected.get(0).getName()), serializer.serialize(expected.get(1))),
                        UnknownTypeStrategy.FAIL)
                .map(DeserializingObject::getPayload)
                .collect(Collectors.toList());
        assertEquals(expected, actual);
    }

    @Test
    void deserializeFirstMessageKeepsFirstSplitUpcastResultOnly() throws JsonProcessingException {
        JacksonSerializer subject = new JacksonSerializer(List.of(new FirstMessageCaster()));
        SerializedMessage message = message(createMessageData(FIRST_MESSAGE_TYPE, "first"));

        DeserializingMessage expected =
                subject.deserializeMessages(Stream.of(message), MessageType.EVENT).findAny().orElseThrow();
        DeserializingMessage actual =
                subject.deserializeFirstMessage(message, MessageType.EVENT, null).orElseThrow();

        assertEquals(List.of(new FirstMessageObject("first"), new FirstMessageObject("second")),
                     subject.deserializeMessages(Stream.of(message), MessageType.EVENT)
                             .map(DeserializingMessage::getPayload).toList());
        FirstMessageObject expectedPayload = expected.getPayloadAs(FirstMessageObject.class);
        FirstMessageObject actualPayload = actual.getPayloadAs(FirstMessageObject.class);
        assertEquals(expectedPayload, actualPayload);
    }

    @Test
    void upcastMessagesHaveSerializedDataThatIsOnlyMadeWhenItIsRead() throws JsonProcessingException {
        AtomicInteger serialized = new AtomicInteger();
        JacksonSerializer subject = new JacksonSerializer(List.of(new FirstMessageCaster(), new UnknownResultCaster())) {
            @Override
            protected byte[] doSerialize(Object object) throws Exception {
                serialized.incrementAndGet();
                return super.doSerialize(object);
            }
        };
        SerializedMessage split = message(createMessageData(FIRST_MESSAGE_TYPE, "first"));
        SerializedMessage unknown = message(createMessageData("com.example.Old", "unknown"));
        for (MessageType type : List.of(MessageType.COMMAND, MessageType.EVENT, MessageType.WEBREQUEST)) {
            List<DeserializingMessage> results = Stream.of(split, unknown).flatMap(m -> Stream.concat(
                    subject.deserializeMessages(Stream.of(m), type),
                    subject.deserializeFirstMessage(m, type, null).stream())).toList();
            results.forEach(DeserializingMessage::getPayload);
            assertEquals(0, serialized.getAndSet(0));

            List<String> values = results.stream().map(result -> {
                byte[] bytes = result.withMetadata(Metadata.of("a", "b")).getSerializedObject().getData().getValue();
                assertSame(bytes, result.getSerializedObject().getData().getValue());
                return JsonUtils.readTree(bytes).get("value").asText();
            }).toList();
            assertEquals(List.of("first", "second", "first", "unknown", "unknown"), values);
            assertEquals(results.size(), serialized.getAndSet(0));
        }
    }

    @Test
    void laterResultsOfAnUpcasterAreOnlyDeserializedWhenTheyAreRequested() throws JsonProcessingException {
        JacksonSerializer subject = new JacksonSerializer(List.of(new Object() {
            @Upcast(type = "com.example.Old", revision = 0)
            @SuppressWarnings("unused")
            Stream<Data<JsonNode>> split(Data<JsonNode> input) {
                return Stream.of(new Data<>(input.getValue(), String.class.getName(), 0, input.getFormat()),
                                 new Data<>(input.getValue(), "com.example.Removed", 0, input.getFormat()));
            }
        }));
        assertEquals("x", subject.deserialize(Stream.of(createMessageData("com.example.Old", "x")), UnknownTypeStrategy.FAIL)
                .findFirst().orElseThrow().getSerializedObject().data().map(
                        bytes -> JsonUtils.readTree(bytes).get("value").asText()).getValue());
    }

    /** An upcaster may modify its input, so running it again could fail or give another result. */
    @Test
    void upcasterRunsOnceForThePayloadAndTheSerializedData() throws JsonProcessingException {
        AtomicInteger upcasts = new AtomicInteger();
        JacksonSerializer subject = new JacksonSerializer(List.of(new Object() {
            @Upcast(type = "com.example.Old", revision = 0)
            @SuppressWarnings("unused")
            ObjectNode rename(ObjectNode input) {
                upcasts.incrementAndGet();
                return input.set("renamed", input.remove("value"));
            }
        }));
        for (boolean first : List.of(false, true)) {
            SerializedMessage message = message(createMessageData("com.example.Old", "x"));
            DeserializingMessage result = first
                    ? subject.deserializeFirstMessage(message, MessageType.COMMAND, null).orElseThrow()
                    : subject.deserializeMessage(message, MessageType.COMMAND);
            for (int i = 0; i < 2; i++) {
                assertEquals("x", result.<JsonNode>getPayloadAs(JsonNode.class).get("renamed").asText());
                assertEquals("x", JsonUtils.readTree(result.getSerializedObject().getData().getValue())
                        .get("renamed").asText());
            }
            assertEquals(1, upcasts.getAndSet(0));
        }
    }

    @Test
    void deserializeFirstMessageReturnsEmptyWhenUpcasterDropsMessage() throws JsonProcessingException {
        JacksonSerializer subject = new JacksonSerializer(List.of(new FirstMessageCaster()));
        SerializedMessage message = message(createMessageData(DROPPED_MESSAGE_TYPE, "dropped"));

        assertTrue(subject.deserializeMessages(Stream.of(message), MessageType.EVENT).findAny().isEmpty());
        assertTrue(subject.deserializeFirstMessage(message, MessageType.EVENT, null).isEmpty());
        assertThrows(DeserializationException.class,
                     () -> subject.deserializeMessage(message, MessageType.EVENT));
    }

    @Test
    void upcasterCanInjectAndReturnMetadata() throws JsonProcessingException {
        JacksonSerializer subject = new JacksonSerializer(List.of(new MetadataMessageCaster()));
        Metadata originalMetadata = Metadata.of("replacement", "from metadata", "existing", "value");
        SerializedMessage message = message(createMessageData(METADATA_MESSAGE_TYPE, "original"))
                .withMetadata(originalMetadata);

        DeserializingMessage result = subject.deserializeFirstMessage(message, MessageType.EVENT, null).orElseThrow();

        assertEquals(new MetadataMessageObject("from metadata"), result.getPayload());
        assertEquals(originalMetadata.with("upcasted", true), result.getMetadata());
        assertEquals(originalMetadata, message.getMetadata());
    }

    @Test
    @SuppressWarnings("ResultOfMethodCallIgnored")
    void testFailOnUnknownType() {
        assertThrows(DeserializationException.class,
                     () -> serializer.deserialize(Stream.of(new Data<>("bla".getBytes(), "unknownType", 0,
                                                                       Data.JSON_FORMAT)), UnknownTypeStrategy.FAIL)
                             .collect(Collectors.toList()));
    }

    @Test
    void testReturnsJsonNodeIfTypeUnknownAndFailFlagIsOff() throws JsonProcessingException {
        Data<byte[]> data =
                new Data<>(objectMapper.writeValueAsBytes(new Foo("bar")), "unknownType", 0, Data.JSON_FORMAT);
        List<DeserializingObject<byte[], Data<byte[]>>> result =
                serializer.deserialize(Stream.of(data), UnknownTypeStrategy.AS_INTERMEDIATE).toList();
        assertTrue(JsonNode.class.isAssignableFrom(result.get(0).getPayloadClass()));
        assertEquals(new ObjectNode(objectMapper.getNodeFactory(), singletonMap("foo", TextNode.valueOf("bar"))),
                     result.get(0).getPayload());
    }

    @Test
    void testReturnsNothingIfTypeUnknownAndIgnoring() throws JsonProcessingException {
        Data<byte[]> data =
                new Data<>(objectMapper.writeValueAsBytes(new Foo("bar")), "unknownType", 0, Data.JSON_FORMAT);
        List<DeserializingObject<byte[], Data<byte[]>>> result =
                serializer.deserialize(Stream.of(data), UnknownTypeStrategy.IGNORE).toList();
        assertTrue(result.isEmpty());
    }

    @Test
    void testConvertGetPayloadAs() throws JsonProcessingException {
        Foo foo = new Foo("bar");
        Data<byte[]> data = new Data<>(objectMapper.writeValueAsBytes(foo), "unknownType", 0, Data.JSON_FORMAT);
        List<DeserializingObject<byte[], Data<byte[]>>> result =
                serializer.deserialize(Stream.of(data), UnknownTypeStrategy.AS_INTERMEDIATE).toList();
        assertEquals(foo, result.get(0).getPayloadAs(Foo.class));
    }

    @Test
    void testConvertGetPayloadAsParameterizedType() throws Exception {
        List<Foo> input = List.of(new Foo("bar"), new Foo("baz"));
        Data<byte[]> data = new Data<>(JsonUtils.asBytes(input), "unknownType", 0, "application/json");
        var type = new TypeReference<List<Foo>>() {
        }.getType();
        var result = serializer.deserialize(Stream.of(data), UnknownTypeStrategy.AS_INTERMEDIATE)
                .findFirst().orElseThrow().getPayloadAs(type);
        assertEquals(input, result);
    }

    @Test
    void testDeserializeTypedCollection() {
        List<Foo> input = asList(new Foo("bla1"), new Foo("bla2"));
        assertEquals(input, serializer.deserialize(serializer.serialize(input)));
    }

    @Test
    void preservesParameterizedTypeNamesForCollectionImplementations() {
        class LocalList<E> extends ArrayList<E> {
        }
        LocalList<String> local = new LocalList<>();
        local.add("value");
        InnerList<String> inner = new InnerList<>();
        inner.add("value");
        List<Collection<String>> collections = List.of(
                new ArrayList<>(List.of("value")), new LinkedList<>(List.of("value")),
                new HashSet<>(List.of("value")), List.of("value"), Collections.singletonList("value"),
                Arrays.asList("value"), local, inner);

        collections.forEach(collection -> assertEquals(
                parameterizedTypeName(collection.getClass(), String.class), serializer.serialize(collection).getType()));
    }

    @Test
    void preservesParameterizedTypeNamesForMapImplementations() {
        List<Map<String, Integer>> maps = List.of(
                new HashMap<>(Map.of("value", 1)), new LinkedHashMap<>(Map.of("value", 1)),
                Map.of("value", 1), Collections.singletonMap("value", 1));

        maps.forEach(map -> assertEquals(parameterizedTypeName(map.getClass(), String.class, Integer.class),
                                         serializer.serialize(map).getType()));
    }

    static class FixedList extends ArrayList<Foo> {
    }

    static class Index<V> extends HashMap<CharSequence, V> {
    }

    static class TaggedMap<Tag, V> extends LinkedHashMap<Class<?>, V> {}

    @Test
    void preservesFixedKeysAndPolymorphicValuesWithAnUnusedParameter() {
        var map = new TaggedMap<Integer, Bar>();
        map.put(String.class, new Foo("one"));
        map.put(Long.class, new Foo2("two"));
        assertRoundTrip(map, TaggedMap.class.getName() + "<java.lang.Class<java.lang.Object>," + Bar.class.getName() + ">");
    }

    static class Buckets<T> extends ArrayList<List<T>> {}

    static class NestedMap<K, V> extends LinkedHashMap<K, List<V>> {}

    static class Reversed<V, K> extends LinkedHashMap<K, V> {}

    @Test
    void infersTheDeclaredArgumentInsideNestedLists() {
        var buckets = new Buckets<Foo>();
        buckets.add(List.of());
        buckets.add(List.of(new Foo("one")));
        assertRoundTrip(buckets, parameterizedTypeName(Buckets.class, Foo.class));

        var map = new NestedMap<String, Foo>();
        map.put("key", buckets.getLast());
        assertRoundTrip(map, parameterizedTypeName(NestedMap.class, String.class, Foo.class));
    }

    interface Key {}
    static class NestedIndex<K, V> extends LinkedHashMap<K, Map<K, V>> {}

    @Test
    void nestedValueInferencePreservesTheCommonKeyReader() {
        Key first = new Key() {};
        Key second = new Key() {};
        var map = new NestedIndex<Key, Foo>();
        map.put(first, Map.of(first, new Foo("one")));
        map.put(second, Map.of());
        var module = new SimpleModule().addKeyDeserializer(Key.class, new KeyDeserializer() {
            @Override
            public Object deserializeKey(String key, DeserializationContext context) {
                return key.equals(first.toString()) ? first : second;
            }
        });
        var subject = new JacksonSerializer(JsonMapper.builder().addModule(module).build());
        assertEquals(map, subject.deserialize(subject.serialize(map)));
    }

    @Test
    void readsLegacyNestedListsWhenTheCallerKnowsTheElementType() {
        var buckets = new Buckets<Foo>();
        buckets.add(List.of(new Foo("one")));
        var data = serializer.serialize(buckets).withType(Buckets.class.getName()
                + "<java.util.List<java.util.ArrayList<java.lang.Object>>>");
        var message = serializer.deserialize(Stream.of(data), UnknownTypeStrategy.FAIL).findFirst().orElseThrow();
        assertEquals(buckets, message.getPayloadAs(new TypeReference<Buckets<Foo>>() {}.getType()));
    }

    @Test
    void keepsReorderedMapParametersInDeclaredOrderForBothReads() {
        var map = new Reversed<Integer, String>();
        map.put("key", 42);
        assertRoundTrip(map, parameterizedTypeName(Reversed.class, Integer.class, String.class));
        var message = serializer.deserialize(Stream.of(serializer.serialize(map)), UnknownTypeStrategy.FAIL)
                .findFirst().orElseThrow();
        assertEquals(map, message.getPayloadAs(new TypeReference<Reversed<Integer, String>>() {}.getType()));
    }

    static class SameType<T> extends HashMap<T, T> {
    }

    static class EntryValue {
        public String name;
    }

    static class FirstValue extends EntryValue {}
    static class SecondValue extends EntryValue {}
    static class MixedIndex<V extends EntryValue> extends LinkedHashMap<String, V> {}

    @Test
    void mixedSubtypesRetainTheirSharedBaseInEitherOrder() {
        var index = new MixedIndex<EntryValue>();
        index.put("first", new FirstValue());
        index.put("second", new SecondValue());
        index.put("base", new EntryValue());
        for (int i = 0; i < 2; i++) {
            Data<byte[]> data = serializer.serialize(index);
            assertEquals(parameterizedTypeName(MixedIndex.class, EntryValue.class), data.getType());
            MixedIndex<EntryValue> result = serializer.deserialize(data);
            assertEquals(EntryValue.class, result.get("base").getClass());
            index.putFirst("base", index.get("base"));
        }
    }

    static class Columns<V> extends LinkedHashMap<String, V[]> {
    }

    static class Groups<V> extends HashMap<String, List<? extends V>[]> {
    }

    static class TaggedList<Tag, E> extends ArrayList<E> {
    }

    @Test
    void roundTripsCollectionWithFixedElementType() {
        var list = new FixedList();
        list.add(new Foo("one"));
        assertRoundTrip(list, FixedList.class.getName());
    }

    @Test
    void bindsOnlyTheValueOfAMapWithFixedKeyType() {
        var index = new Index<Foo>();
        assertRoundTrip(index, Index.class.getName());
        index.put("key", new Foo("one"));
        assertRoundTrip(index, parameterizedTypeName(Index.class, Foo.class));
        index.put("missing", null);
        Data<byte[]> data = serializer.serialize(index);
        assertEquals(parameterizedTypeName(Index.class, Foo.class), data.getType());
        // The default mapper omits null map entries.
        var expected = Map.of("key", new Foo("one"));
        assertEquals(expected, serializer.deserialize(data));
        var type = new TypeReference<Index<Foo>>() {}.getType();
        var message = serializer.deserialize(Stream.of(data), UnknownTypeStrategy.IGNORE)
                .findFirst().orElseThrow();
        assertEquals(expected, message.getPayloadAs(type));
    }

    @Test
    @SuppressWarnings("unchecked")
    void preservesArrayAndNestedListValuesInMaps() {
        var columns = new Columns<Foo>();
        columns.put("key", new Foo[]{new Foo("one")});
        Columns<Foo> decoded = serializer.deserialize(serializer.serialize(columns));
        assertEquals(new Foo("one"), decoded.get("key")[0]);

        var groups = new Groups<Foo>();
        groups.put("key", new List[]{List.of(new Foo("one"))});
        Groups<Foo> decodedGroups = serializer.deserialize(serializer.serialize(groups));
        assertEquals(new Foo("one"), decodedGroups.get("key")[0].getFirst());
    }

    @Test
    void retainsNumberAsTheCommonComponentOfNumericArrays() {
        var columns = new Columns<Number>();
        columns.put("one", new Integer[]{1});
        columns.put("two", new Double[]{2.5});
        Columns<Number> result = serializer.deserialize(serializer.serialize(columns));
        assertEquals(Number[].class, result.get("one").getClass());
        assertEquals(2.5, result.get("two")[0].doubleValue());
    }

    @Test
    void preservesAnExplicitInterfaceComponentForEmptyArrays() {
        var columns = new Columns<Comparable<?>>();
        columns.put("empty", new Comparable<?>[0]);
        Columns<Comparable<?>> result = serializer.deserialize(serializer.serialize(columns));
        assertEquals(Comparable[].class, result.get("empty").getClass());
    }

    @Test
    void avoidsInferringAnIncidentalInterfaceFromDifferentArrayComponents() {
        var columns = new Columns<Object>();
        columns.put("one", new Integer[]{1});
        columns.put("two", new Comparable<?>[]{2});
        for (int i = 0; i < 2; i++) {
            Columns<Object> result = serializer.deserialize(serializer.serialize(columns));
            assertEquals(2, result.get("two")[0]);
            columns.putFirst("two", columns.get("two"));
        }
    }

    @Test
    void retainsAnExplicitCharSequenceComponentForStringArrays() {
        var columns = new Columns<CharSequence>();
        columns.put("one", new CharSequence[]{"a"});
        columns.put("two", new String[]{"b"});
        Columns<CharSequence> result = serializer.deserialize(serializer.serialize(columns));
        assertEquals("a", result.get("one")[0]);
    }

    @Test
    void preservesTheSetContractAcrossImplementationsAndArrayComponents() {
        var index = new Index<Set<Integer>>();
        index.put("one", new HashSet<>(Set.of(1)));
        index.put("two", new TreeSet<>(Set.of(2)));
        assertEquals(index, serializer.deserialize(serializer.serialize(index)));

        var columns = new Columns<Set<?>>();
        columns.put("one", new Set<?>[]{Set.of(1)});
        columns.put("two", new HashSet<?>[]{new HashSet<>(Set.of(2))});
        Columns<Set<?>> result = serializer.deserialize(serializer.serialize(columns));
        assertEquals(Set.of(1), result.get("one")[0]);
    }

    @Test
    void doesNotSelectAnAbstractImplementationForDifferentMapValues() {
        var index = new Index<Map<String, Integer>>();
        index.put("one", Map.of("a", 1));
        index.put("two", Map.of("b", 2, "c", 3));
        assertEquals(index, serializer.deserialize(serializer.serialize(index)));
    }

    @Test
    void keepsTheArrayShapeWhenComponentTypesDiffer() {
        var index = new Index<Object[]>();
        index.put("one", new String[]{"one"});
        index.put("two", new Integer[]{2});
        Index<Object[]> result = serializer.deserialize(serializer.serialize(index));
        assertEquals("one", result.get("one")[0]);
        assertEquals(2, result.get("two")[0]);
    }

    @Test
    void doesNotInferTheTypeOfTheKeyFromADifferentValueType() {
        var map = new SameType<Object>();
        map.put("key", 42);
        assertRoundTrip(map, parameterizedTypeName(SameType.class, Object.class));
    }

    @Test
    void bindsElementsInDeclarationOrderWithAnUnusedTypeParameter() {
        var list = new TaggedList<String, Foo>();
        list.add(new Foo("one"));
        assertRoundTrip(list, parameterizedTypeName(TaggedList.class, Object.class, Foo.class));
    }

    private void assertRoundTrip(Object input, String type) {
        Data<byte[]> data = serializer.serialize(input);
        assertEquals(type, data.getType());
        Object output = serializer.deserialize(data);
        assertEquals(input.getClass(), output.getClass());
        assertEquals(input, output);
    }

    private String parameterizedTypeName(Class<?> rawType, Class<?>... arguments) {
        return rawType.getName() + Arrays.stream(arguments).map(Class::getTypeName)
                .collect(Collectors.joining(",", "<", ">"));
    }

    @Test
    void testDeserializeTypedMap() {
        Map<String, Foo> input = new HashMap<>();
        input.put("key1", new Foo("foo1"));
        input.put("key2", new Foo("foo2"));
        Object output = serializer.deserialize(serializer.serialize(input));
        assertEquals(input, output);
    }

    @Test
    void testDeserializeMixedCollection() {
        List<?> input = Arrays.asList(new Foo("bla1"), "bla2");
        assertEquals(objectMapper.convertValue(input, Object.class),
                     serializer.deserialize(serializer.serialize(input)));
    }

    @Test
    void testDeserializeMixedCollectionSharedInterface() {
        List<Bar> input = Arrays.asList(new Foo("bla1"), new Foo2("bla2"));
        Data<byte[]> serialized = serializer.serialize(input);
        assertEquals(input, serializer.deserialize(serialized));
    }

    @Nested
    class RecordTests {

        @SearchExclude
        record FooBar(@SearchInclude String foo, String bar, @SearchInclude int n) {
        }

        @Test
        void testSerializeRecord() {
            FooBar input = new FooBar("foo", "bar", 123);
            FooBar output = serializer.convert(input, FooBar.class);
            assertNotSame(input, output);
            assertEquals(input, output);
        }

        @Test
        void testSerializePartialRecord() {
            FooBar input = new FooBar("foo", null, 123);
            FooBar output = serializer.convert(input, FooBar.class);
            assertNotSame(input, output);
            assertEquals(input, output);
            output = serializer.deserialize(new Data<>(
                    """
                            {
                                "foo": "foo",
                                "n": 123
                            }
                            """.getBytes(), serializer.asString(FooBar.class), 0, serializer.getFormat()));
            assertNotSame(input, output);
            assertEquals(input, output);
            output = serializer.deserialize(new Data<>(
                    """
                            {
                                "foo": "foo",
                                "bar": "bar"
                            }
                            """.getBytes(), serializer.asString(FooBar.class), 0, serializer.getFormat()));
            assertEquals(new FooBar("foo", "bar", 0), output);
        }

        @Test
        void serializeToDocument() {
            FooBar input = new FooBar("foo", "bar", 123);
            var document = serializer.toDocument(input, "foobar", "test", null, null);
            FooBar output = serializer.fromDocument(document);
            assertNotSame(input, output);
            assertEquals(input, output);
        }
    }

    @Nested
    class CloningTests {
        @Test
        void testCloningObject() {
            Foo input = new Foo("bar");
            Foo output = serializer.clone(input);
            assertNotSame(input, output);
            assertEquals(input, output);
        }

        @Test
        void testCloningComplexObject() {
            Object input = new ComplexObject(new ComplexObject.Child("bar", 123), 0.23);
            Object output = serializer.clone(input);
            assertNotSame(input, output);
            assertEquals(input, output);
        }
    }

    @Nested
    class DownCastingTests {
        @Test
        void downcastToIntermediateRevision() {
            Object result = serializer.downcast(new RevisedObject("bla", 42), 1);
            assertEquals(valueToTree(Map.of("n", "bla", "someInteger", 42)), result);
        }

        @Test
        void downcastAllTheWay() {
            Object result = serializer.downcast(new RevisedObject("bla", 42), 0);
            assertEquals(valueToTree(Map.of("n", "bla")), result);
        }

        @Test
        void downcastData() {
            Object result = serializer.downcast(
                    new Data<>(valueToTree(Map.of("n", "bla", "someInteger", 42)),
                               RevisedObject.class.getName(), 1), 0);
            assertEquals(valueToTree(Map.of("n", "bla")), result);
        }
    }

    @Nested
    class ContentFilterTests {

        private final ComplexObject complex = new ComplexObject(new ComplexObject.Child("bar", 123), 0.23);

        @Test
        void filterFieldFromChild() {
            var output = serializer.filterContent(complex, new MockUser("normal"));
            assertEquals(123, output.getChild().getNumber());
            assertNull(output.getChild().getFoo());
        }

        @Test
        void removeNestedObject() {
            var output = serializer.filterContent(complex, new MockUser("unfit"));
            assertNull(output.getChild());
        }

        @Test
        void dontFilterFieldIfAdmin() {
            var output = serializer.filterContent(complex, new MockUser("admin"));
            assertEquals(complex, output);
        }

        @Test
        void removeFromArray() {
            var output = serializer.filterContent(List.of(complex.getChild()), new MockUser("unfit"));
            assertTrue(output.isEmpty());
        }

        @Test
        void leaveInArray() {
            List<ComplexObject.Child> input = List.of(complex.getChild());
            var output = serializer.filterContent(input, new MockUser("admin"));
            assertEquals(input, output);
        }

        @Test
        void removeFromMapValue() {
            Map<String, ComplexObject.Child> input = Map.of("child", complex.getChild());
            var output = serializer.filterContent(new ComplexObjectWithMap(input), new MockUser("unfit"));
            assertTrue(output.getChildren().isEmpty());
        }

        @Test
        void keepFilteredMapValue() {
            Map<String, ComplexObject.Child> input = Map.of("child", complex.getChild());
            var output = serializer.filterContent(new ComplexObjectWithMap(input), new MockUser("normal"));
            assertEquals(1, output.getChildren().size());
            assertNull(output.getChildren().get("child").getFoo());
            assertEquals(123, output.getChildren().get("child").getNumber());
        }

        @Test
        void preserveJsonIgnoredFieldWhenFilteringRootObject() {
            var input = new JsonIgnoredContent("public", "private");

            var output = serializer.filterContent(input, new MockUser("admin"));

            assertEquals(input.visible, output.visible);
            assertEquals(input.hidden, output.hidden);
        }

        @Test
        void keepSerializerMapperJsonIgnoreBehaviorUntouched() {
            var input = new JsonIgnoredContent("public", "private");

            var tree = serializer.getObjectMapper().valueToTree(input);

            assertFalse(tree.has("hidden"));
        }
    }

    @Value
    static class ComplexObject {
        Child child;
        double dbl;

        @Value
        @AllArgsConstructor
        @Builder(toBuilder = true)
        static class Child {
            String foo;
            int number;

            @FilterContent
            Child removeFoo(User viewer) {
                return viewer.hasRole("admin") ? this : viewer.hasRole("unfit") ? null : toBuilder().foo(null).build();
            }
        }
    }

    @Value
    static class ComplexObjectWithMap {
        Map<String, ComplexObject.Child> children;
    }

    @Value
    static class JsonIgnoredContent {
        public String visible;
        @JsonIgnore
        public String hidden;

        @FilterContent
        JsonIgnoredContent filter(User viewer) {
            return viewer.hasRole("admin") ? this : new JsonIgnoredContent(visible, null);
        }
    }


    private Data<byte[]> createRev0Data(String name) throws JsonProcessingException {
        ObjectNode rev0Payload = new ObjectNode(objectMapper.getNodeFactory());
        rev0Payload.put("n", name);
        return new Data<>(objectMapper.writeValueAsBytes(rev0Payload), TYPE, 0, Data.JSON_FORMAT);
    }

    private Data<byte[]> createMessageData(String type, String value) throws JsonProcessingException {
        ObjectNode payload = new ObjectNode(objectMapper.getNodeFactory());
        payload.put("value", value);
        return new Data<>(objectMapper.writeValueAsBytes(payload), type, 0, Data.JSON_FORMAT);
    }

    private static SerializedMessage message(Data<byte[]> data) {
        return new SerializedMessage(data, Metadata.empty(), "message-id", 0L);
    }

    @Revision(3)
    @Value
    private static class RevisedObject {
        String name;
        int someInteger;
    }

    @RegisterType
    @Value
    static class RegisteredPayload {
        String value;
    }

    @Revision(1)
    private record FirstMessageObject(String value) {
    }

    @Revision(1)
    private record DroppedMessageObject(String value) {
    }

    @Revision(2)
    private record MetadataMessageObject(String value) {
    }

    public static class CasterStub {
        @Upcast(type = TYPE, revision = 0)
        public ObjectNode upcastFrom0(ObjectNode input) {
            return input.put("someInteger", 5);
        }

        @Upcast(type = TYPE, revision = 1)
        public ObjectNode upcastFrom1(ObjectNode input) {
            return input.put("name", input.remove("n").asText());
        }

        @Upcast(type = TYPE, revision = 2)
        public Data<?> upcastFrom2(Data<?> input) {
            return new Data<>(input.getValue(), input.getType(), 3, Data.JSON_FORMAT);
        }

        @Downcast(type = TYPE, revision = 3)
        public Data<ObjectNode> downcastFrom3(Data<ObjectNode> input) {
            return new Data<>(input.getValue(), input.getType(), 2, Data.JSON_FORMAT);
        }

        @Downcast(type = TYPE, revision = 2)
        public ObjectNode downcastFrom2(ObjectNode input) {
            return input.put("n", input.remove("name").asText());
        }

        @Downcast(type = TYPE, revision = 1)
        public ObjectNode downcastFrom1(ObjectNode input) {
            return input.without("someInteger");
        }
    }

    public static class FirstMessageCaster {
        @Upcast(type = FIRST_MESSAGE_TYPE, revision = 0)
        public Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            ObjectNode second = input.getValue().deepCopy();
            second.put("value", "second");
            return Stream.of(new Data<>(input.getValue(), input.getType(), 1, input.getFormat()),
                             new Data<>(second, input.getType(), 1, input.getFormat()));
        }

        @Upcast(type = DROPPED_MESSAGE_TYPE, revision = 0)
        public Stream<Data<JsonNode>> drop(Data<JsonNode> input) {
            return Stream.empty();
        }
    }

    public static class UnknownResultCaster {
        @Upcast(type = "com.example.Old", revision = 0)
        public Data<JsonNode> rename(Data<JsonNode> input) {
            return new Data<>(input.getValue(), "com.example.Unknown", 1, input.getFormat());
        }
    }

    public static class MetadataMessageCaster {

        @Upcast(type = METADATA_MESSAGE_TYPE, revision = 0)
        public ObjectNode injectMetadata(ObjectNode input, Metadata metadata) {
            return input.put("value", metadata.get("replacement"));
        }

        @Upcast(type = METADATA_MESSAGE_TYPE, revision = 1)
        public Metadata mapMetadata(Metadata metadata) {
            return metadata.with("upcasted", true);
        }
    }

    @Value
    private static class Foo implements Bar {
        String foo;
    }

    @Value
    private static class Foo2 implements Bar {
        String foo2;
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION, defaultImpl = Foo.class)
    @JsonSubTypes({@Type(Foo.class), @Type(Foo2.class)})
    interface Bar {

    }
}
