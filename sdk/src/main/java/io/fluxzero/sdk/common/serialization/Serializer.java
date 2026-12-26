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

package io.fluxzero.sdk.common.serialization;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.SerializedObject;
import io.fluxzero.common.reflection.ReflectionUtils;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Mechanism to serialize and deserialize objects to and from {@code byte[]} representations.
 * <p>
 * A {@code Serializer} transforms Java objects into {@link Data} containers (holding raw byte arrays) and restores them
 * back, optionally using format hints or handling type revisions via upcasting/downcasting.
 * </p>
 *
 * <p>
 * It also provides lazy deserialization and registration hooks for custom (de)casters. This makes it central to
 * Fluxzero’s persistence, transport, and replay systems.
 * </p>
 *
 * <h2>Responsibilities</h2>
 * <ul>
 *   <li>Serialize objects with optional format hints</li>
 *   <li>Deserialize to objects or messages, lazily if needed</li>
 *   <li>Support revisioned types via upcasting and downcasting</li>
 *   <li>Enable flexible error strategies for unknown types</li>
 * </ul>
 *
 * @see Data
 * @see DeserializingObject
 * @see SerializedObject
 * @see DeserializationException
 * @see SerializationException
 */
public interface Serializer extends ContentFilter {

    /**
     * Resolves a slash-separated Java property path to its serialized names, with the canonical name first and any
     * accepted aliases following it. Data protection uses this when editing an intermediate payload without losing
     * unrelated serialized fields. An empty list means the property is not serialized.
     *
     * <p>Serializers that rename, flatten, or alias properties must override this method using their own
     * configuration. Returned path segments use JSON Pointer escaping ({@code ~0} and {@code ~1}), without a leading
     * slash. Implementations must reject configurations whose mapping cannot be established safely. The default
     * throws rather than guessing a mapping that could leave private values in the serialized payload.</p>
     *
     * @param payload the logical payload, used to resolve polymorphic nested values
     * @param propertyPath the Java property path
     * @return canonical serialized path and aliases, or an empty list for an omitted property
     * @throws UnsupportedOperationException if safe property mapping is not supported
     */
    /**
     * Completes handler delivery metadata with this serializer's type names, aliases and migration inputs.
     * Unknown/custom serializers remain unrestricted unless they explicitly provide this guarantee.
     */
    default io.fluxzero.common.api.tracking.ConsumerFilter describeConsumerFilter(
            io.fluxzero.common.api.tracking.ConsumerFilter handlers) {
        return io.fluxzero.common.api.tracking.ConsumerFilter.unrestricted();
    }

    /** Observes changes that can widen a consumer's accepted serialized inputs. */
    default Registration observeConsumerFilters(Runnable listener) {
        return Registration.noOp();
    }

    default List<String> serializedPropertyPaths(Object payload, String propertyPath) {
        throw new UnsupportedOperationException("This serializer does not provide safe serialized property paths");
    }

    /**
     * Describes the type, revision and format produced by {@link #serialize(Object, String)} without reading the
     * payload body, evaluating its getters or running custom codecs. The returned data has an empty body and must
     * only be used for consumer admission. An empty result means the header cannot be known safely in advance;
     * callers must retain broad admission, rather than guess or serialize the payload as a fallback.
     *
     * @param object the logical payload
     * @param format the requested format, or {@code null} for the serializer default
     * @return a header-only description, or empty for an unsupported/custom serialization contract
     */
    default Optional<Data<byte[]>> describeSerialization(Object object, String format) {
        return Optional.empty();
    }

    /**
     * Serializes the given object to a {@link Data} wrapper using the default format.
     *
     * @param object the object to serialize
     * @return the serialized object wrapped in {@link Data}
     * @throws SerializationException if serialization fails
     */
    default Data<byte[]> serialize(Object object) {
        return serialize(object, null);
    }

    /**
     * Normalizes an already-serialized object to the target byte-based representation of this serializer.
     *
     * @param serializedObject the serialized object to normalize
     * @return the normalized byte-based serialized object
     */
    SerializedObject<byte[]> normalize(SerializedObject<?> serializedObject);

    /**
     * Serializes the given object into a {@link Data} wrapper using the specified format.
     *
     * @param object the object to serialize
     * @param format the desired serialization format (e.g. \"json\"); may be {@code null}
     * @return serialized object as {@link Data}
     * @throws SerializationException if serialization fails
     */
    Data<byte[]> serialize(Object object, String format);

    /**
     * Upcasts and deserializes the given {@link Data} object to an object of type T. If the input data cannot be
     * deserialized to a single result (due to upcasting) a {@link DeserializationException} is thrown.
     *
     * @param data Data to deserialize
     * @param <T>  Type of object to deserialize to
     * @return Object resulting from the deserialization
     * @throws DeserializationException if deserialization fails
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    default <T> T deserialize(SerializedObject<byte[]> data) {
        List<DeserializingObject<T, ?>> list = deserialize((Stream) Stream.of(data), UnknownTypeStrategy.FAIL).toList();
        if (list.size() != 1) {
            throw new DeserializationException(
                    String.format("Invalid deserialization result for a '%s'. Expected a single object but got %s",
                                  data, list.stream().map(DeserializingObject::getClass).toList()));
        }
        return list.getFirst().getPayload();
    }

    /**
     * Upcasts and deserializes like {@link #deserialize(SerializedObject)}, but without the lenient conversions that
     * suit input from outside, such as blank text that becomes {@code null}. This restores a value that this
     * application serialized itself. The default is the ordinary deserialization.
     */
    default <T> T deserializeUnchanged(SerializedObject<byte[]> data) {
        return deserialize(data);
    }

    /**
     * Upcasts and deserializes the given {@link Data} object to an object of type T. If the input data cannot be
     * deserialized to a single result (due to upcasting) a {@link DeserializationException} is thrown.
     *
     * @param data Data to deserialize
     * @param <T>  Type of object to deserialize to
     * @return Object resulting from the deserialization
     * @throws DeserializationException if deserialization fails
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    default <T> T deserialize(SerializedObject<byte[]> data, Class<T> type) {
        List<DeserializingObject<T, ?>> list =
                deserialize((Stream) Stream.of(data), UnknownTypeStrategy.AS_INTERMEDIATE).toList();
        if (list.size() != 1) {
            throw new DeserializationException(
                    String.format("Invalid deserialization result for a '%s'. Expected a single object but got %s",
                                  data, list.stream().map(DeserializingObject::getClass).toList()));
        }
        return list.getFirst().getPayloadAs(type);
    }

    /**
     * Upcasts and deserializes a stream of serialized objects. Each result in the output stream contains both a
     * provider for the deserialized object and the serialized object after upcasting that is used as the source of the
     * deserialized object.
     * <p>
     * Deserialization is performed lazily. This means that actual conversion for a given result in the output stream
     * only happens if {@link DeserializingObject#getPayload()} is invoked on the result. This has the advantage that a
     * caller can inspect what type will be returned via {@link DeserializingObject} method
     * {@code getSerializedObject()} before deciding to go through with the deserialization.
     * <p>
     * You can specify whether deserialization of a result in the output stream should fail with a
     * {@link DeserializationException} if a type is unknown (not a class). It is up to the implementation to determine
     * what should happen if a type is unknown but the {@code failOnUnknownType} flag is false.
     *
     * @param dataStream          data input stream to deserialize
     * @param unknownTypeStrategy value that determines what to do when encountering unknown types
     * @param <I>                 the type of the serialized object
     * @return a stream containing deserialization results
     */
    <I extends SerializedObject<byte[]>> Stream<DeserializingObject<byte[], I>> deserialize(
            Stream<I> dataStream, UnknownTypeStrategy unknownTypeStrategy);

    /**
     * Deserializes a stream of {@link SerializedMessage} into {@link DeserializingMessage} instances with the specified
     * {@link MessageType}.
     *
     * @param dataStream  the stream of messages
     * @param messageType the type of message (COMMAND, EVENT, etc.)
     * @return stream of deserialized messages
     */
    default Stream<DeserializingMessage> deserializeMessages(Stream<SerializedMessage> dataStream,
                                                             MessageType messageType) {
        return deserializeMessages(dataStream, messageType, (String) null);
    }

    /**
     * Deserializes a stream of {@link SerializedMessage} into {@link DeserializingMessage} instances with the specified
     * {@link MessageType}.
     *
     * @param dataStream  the stream of messages
     * @param messageType the type of message (COMMAND, EVENT, etc.)
     * @param topic       the topic of the message if the type is CUSTOM or DOCUMENT, otherwise {@code null}
     * @return stream of deserialized messages
     * @see io.fluxzero.sdk.persisting.search.DocumentMessageReader#retainSource(DeserializingMessage, SerializedMessage)
     */
    default Stream<DeserializingMessage> deserializeMessages(Stream<SerializedMessage> dataStream,
                                                             MessageType messageType, String topic) {
        return deserializeMessages(dataStream, messageType, topic, UnknownTypeStrategy.AS_INTERMEDIATE);
    }

    /**
     * Deserializes a stream of {@link SerializedMessage} into {@link DeserializingMessage} instances with the specified
     * {@link MessageType}.
     *
     * @param dataStream          the stream of messages
     * @param messageType         the type of message (COMMAND, EVENT, etc.)
     * @param unknownTypeStrategy value that determines what to do when encountering unknown types
     * @return stream of deserialized messages
     */
    default Stream<DeserializingMessage> deserializeMessages(Stream<SerializedMessage> dataStream,
                                                             MessageType messageType,
                                                             UnknownTypeStrategy unknownTypeStrategy) {
        return deserializeMessages(dataStream, messageType, null, unknownTypeStrategy);
    }

    /**
     * Deserializes a stream of {@link SerializedMessage} into {@link DeserializingMessage} instances with the specified
     * {@link MessageType}.
     *
     * Custom document serializers that construct new envelopes or decoded messages must retain the association
     * with each original stored input. See
     * {@link io.fluxzero.sdk.persisting.search.DocumentMessageReader#retainSource(DeserializingMessage, SerializedMessage)}
     * for the explicit source-transfer contract. Standard input-envelope withers already preserve this association.
     *
     * @param dataStream          the stream of messages
     * @param messageType         the type of message (COMMAND, EVENT, etc.)
     * @param topic               the topic of the message if the type is CUSTOM or DOCUMENT, otherwise {@code null}
     * @param unknownTypeStrategy value that determines what to do when encountering unknown types
     * @return stream of deserialized messages
     */
    default Stream<DeserializingMessage> deserializeMessages(Stream<SerializedMessage> dataStream,
                                                             MessageType messageType, String topic,
                                                             UnknownTypeStrategy unknownTypeStrategy) {
        return deserialize(dataStream, unknownTypeStrategy).map(s -> new DeserializingMessage(s, messageType, topic,
                                                                                              this));
    }

    /**
     * Deserializes one {@link SerializedMessage} into the first resulting {@link DeserializingMessage}, or
     * {@code null} if no result remains.
     *
     * <p>This preserves the same semantics as {@code deserializeMessages(Stream.of(message), ...).findAny()}:
     * upcasters that drop a message return {@code null}, and upcasters that split a message contribute only
     * their first result.
     *
     * @param message     the serialized message
     * @param messageType the type of message (COMMAND, EVENT, etc.)
     * @param topic       the topic of the message if the type is CUSTOM or DOCUMENT, otherwise {@code null}
     * @return the first deserialized message, or {@code null}
     */
    default DeserializingMessage deserializeFirstMessageOrNull(SerializedMessage message, MessageType messageType,
                                                               String topic) {
        return deserializeMessages(Stream.of(message), messageType, topic).findAny().orElse(null);
    }

    /**
     * Deserializes one {@link SerializedMessage} into the first resulting {@link DeserializingMessage}.
     *
     * <p>This preserves the same semantics as {@code deserializeMessages(Stream.of(message), ...).findAny()}:
     * upcasters that drop a message return {@link Optional#empty()}, and upcasters that split a message contribute only
     * their first result.
     *
     * @param message     the serialized message
     * @param messageType the type of message (COMMAND, EVENT, etc.)
     * @param topic       the topic of the message if the type is CUSTOM or DOCUMENT, otherwise {@code null}
     * @return the first deserialized message, if any
     */
    default Optional<DeserializingMessage> deserializeFirstMessage(SerializedMessage message, MessageType messageType,
                                                                   String topic) {
        return Optional.ofNullable(deserializeFirstMessageOrNull(message, messageType, topic));
    }

    /**
     * Resolves the payload class when this serialized value is guaranteed not to require structural upcasting.
     *
     * <p>This conservative hook supports allocation-sensitive replay planning. {@code null} means that callers must
     * use the normal deserialization pipeline; it does not mean that the serialized type is unknown.</p>
     */
    default Class<?> serializedClassWithoutUpcasting(SerializedObject<?> serializedObject) {
        return null;
    }

    /**
     * Deserializes a single {@link SerializedMessage} into a {@link DeserializingMessage}. If the input data cannot be
     * deserialized to a single result (due to upcasting) a {@link DeserializationException} is thrown.
     *
     * @param message     the message to deserialize
     * @param messageType the message type
     * @return the deserialized message
     */
    default DeserializingMessage deserializeMessage(SerializedMessage message, MessageType messageType) {
        return Optional.ofNullable(deserializeFirstMessageOrNull(message, messageType, null))
                .orElseThrow(DeserializationException::new);
    }

    /**
     * Converts a given object to another type using the serializer's object mapping rules.
     *
     * @param value the input value
     * @param type  the target type
     * @param <V>   the result type
     * @return the converted value
     */
    <V> V convert(Object value, Type type);

    /**
     * Creates a deep copy of the given object using serialization.
     *
     * @param value the object to clone
     * @param <V> the type of the value
     * @return a deep copy
     */
    <V> V clone(Object value);

    /**
     * Registers one or more upcaster candidates.
     *
     * @param casterCandidates beans with upcasting logic
     * @return a registration handle
     */
    Registration registerUpcasters(Object... casterCandidates);

    /**
     * Registers one or more downcaster candidates.
     *
     * @param casterCandidates beans with downcasting logic
     * @return a registration handle
     */
    Registration registerDowncasters(Object... casterCandidates);

    /**
     * Registers upcasters and downcasters in one step.
     *
     * @param casterCandidates beans with casting logic
     * @return a merged registration handle
     */
    default Registration registerCasters(Object... casterCandidates) {
        return registerUpcasters(casterCandidates).merge(registerDowncasters(casterCandidates));
    }

    /**
     * Registers a mapping from an old type identifier to a new one.
     *
     * @param oldType the legacy type name
     * @param newType the canonical or updated type name
     * @return a registration handle
     */
    Registration registerTypeCaster(String oldType, String newType);

    /**
     * Registers an exact alias from a serialized type name to its current type name.
     * <p>
     * This is the preferred name for {@link #registerTypeCaster(String, String)}. Multiple aliases may be registered
     * and chained. Exact aliases take precedence over package aliases.
     *
     * @param oldType the legacy serialized type name
     * @param newType the current type name
     * @return a registration handle
     */
    default Registration registerTypeAlias(String oldType, String newType) {
        return registerTypeCaster(oldType, newType);
    }

    /**
     * Registers an alias from a legacy package and all its subpackages to a current package.
     * <p>
     * Implementations that support package aliases should preserve the class-name suffix and prefer the longest
     * matching package prefix when multiple aliases match.
     *
     * @param oldPackage the legacy package name, without a trailing wildcard
     * @param newPackage the current package name, without a trailing wildcard
     * @return a registration handle
     */
    default Registration registerPackageAlias(String oldPackage, String newPackage) {
        throw new UnsupportedOperationException("This Serializer does not support package aliases");
    }

    /**
     * Returns the upcasted type name for a legacy type identifier.
     *
     * @param type the original type
     * @return the remapped (or unchanged) type name
     */
    String upcastType(String type);

    /**
     * Resolves a serialized type identifier after applying historical aliases. Fully qualified and canonical type names
     * remain valid, while unique simple or partial names registered through
     * {@link io.fluxzero.common.serialization.RegisterType} resolve to their fully qualified class name.
     *
     * @param type the serialized type identifier
     * @return the current resolvable type name, or the unchanged identifier if it is unknown
     */
    default String resolveTypeName(String type) {
        String currentType = upcastType(type);
        if (currentType == null || currentType.contains("<")) {
            return currentType;
        }
        Class<?> resolvedType = ReflectionUtils.classForName(currentType, null);
        return resolvedType == null ? currentType : resolvedType.getName();
    }

    /**
     * Inspects a serialized identifier without reading payloads or running structural upcasters. Custom serializers
     * may leave this unavailable. A known type/revision does not prove decoding or replay compatibility.
     */
    default TypeInspection inspectType(String type) {
        return new TypeInspection(TypeInspection.Status.UNAVAILABLE, type, null);
    }

    /**
     * Downcasts the given object to a previous revision.
     *
     * @param object the object to downcast
     * @param desiredRevision the target revision
     * @return a revisioned form of the object
     */
    Object downcast(Object object, int desiredRevision);

    /**
     * Downcasts a {@link Data} object to the specified revision level.
     *
     * @param data the serialized data
     * @param desiredRevision the target revision number
     * @return a transformed object matching the older revision
     */
    Object downcast(Data<?> data, int desiredRevision);
}
