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
 *
 */

package io.fluxzero.sdk.common.serialization;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.SerializedObject;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.serialization.Converter;
import io.fluxzero.sdk.common.serialization.casting.CasterChain;
import io.fluxzero.sdk.common.serialization.casting.DefaultCasterChain;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.forceThrow;
import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.reflection.GenericTypeResolver.parameterize;
import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Abstract base implementation of the {@link Serializer} interface.
 *
 * <p>
 * This class provides common functionality for serialization frameworks including:
 * <ul>
 *     <li>Upcasting and downcasting of serialized data based on revision</li>
 *     <li>Support for multiple serialization formats</li>
 *     <li>Lazy deserialization with memoization</li>
 *     <li>Type upcasting via explicit mappings</li>
 * </ul>
 *
 * <p>
 * Concrete subclasses must implement the core logic for serializing and deserializing objects using a specific
 * format (e.g., JSON or Protobuf). This includes:
 * <ul>
 *     <li>{@link #doSerialize(Object)}</li>
 *     <li>{@link #doDeserialize(Data, String)}</li>
 *     <li>{@link #doClone(Object)}</li>
 *     <li>{@link #doConvert(Object, Type)}</li>
 *     <li>{@link #asIntermediateValue(Object)} for downcasting</li>
 * </ul>
 *
 * <p>
 * Thread-safe and reusable. Used throughout the Fluxzero framework for all (de)serialization needs.
 *
 * @param <I> the internal intermediate format (e.g., JsonNode) used during downcasting
 */
@Slf4j
public abstract class AbstractSerializer<I> implements Serializer {

    private final CasterChain<SerializedObject<byte[]>, SerializedObject<?>> upcasterChain;
    private final CasterChain<Data<I>, Data<I>> downcasterChain;
    @Getter
    private final String format;
    private final Object typeAliasMonitor = new Object();
    private final Map<String, String> typeAliases = new LinkedHashMap<>();
    private final Map<String, String> packageAliases = new LinkedHashMap<>();
    private volatile TypeAliasResolver typeAliasResolver = TypeAliasResolver.empty();
    private final List<Runnable> consumerFilterListeners = new CopyOnWriteArrayList<>();

    /**
     * Constructs a new serializer with the provided caster candidates and converter.
     *
     * @param casterCandidates a collection of objects providing up/down-casting functionality
     * @param converter        a converter used to assist in interpreting serialized data
     * @param format           the default serialization format name (e.g., "json")
     */
    protected AbstractSerializer(Collection<?> casterCandidates, Converter<byte[], I> converter, String format) {
        this.upcasterChain = DefaultCasterChain.createUpcaster(
                casterCandidates, converter, this::resolveRegisteredTypeBeforeUpcasting);
        this.downcasterChain = DefaultCasterChain.createDowncaster(casterCandidates, converter.getOutputType());
        this.format = format;
    }

    /** Copies registrations into a serializer with independent alias lookups, caster chains and listeners. */
    protected AbstractSerializer(AbstractSerializer<I> source) {
        this.format = source.format;
        synchronized (source.typeAliasMonitor) {
            typeAliases.putAll(source.typeAliases);
            packageAliases.putAll(source.packageAliases);
            typeAliasResolver = source.typeAliasResolver;
        }
        upcasterChain = DefaultCasterChain.copyOf(source.upcasterChain, this::resolveRegisteredTypeBeforeUpcasting);
        downcasterChain = DefaultCasterChain.copyOf(source.downcasterChain, java.util.function.UnaryOperator.identity());
    }

    /**
     * Serializes the given object into a byte-based {@link Data} object, using the specified format.
     *
     * @param object the object to serialize
     * @param format the desired serialization format
     * @return a {@code Data<byte[]>} object containing the serialized bytes
     */
    @Override
    public Data<byte[]> serialize(Object object, String format) {
        if (format == null) {
            format = this.format;
        }
        try {
            if (Objects.equals(this.format, format)) {
                return new Data<>(doSerialize(object), getTypeString(object), getRevision(object), format);
            } else {
                return serializeToOtherFormat(object, format);
            }
        } catch (Exception e) {
            throw new SerializationException(String.format("Could not serialize a %s (format %s)",
                                                           formatValue(object), format), e);
        }
    }

    @Override
    public Optional<Data<byte[]>> describeSerialization(Object object, String format) {
        if (!supportsConsumerFiltering() || object instanceof Collection<?> || object instanceof Map<?, ?>) {
            // Inferring generic container types would iterate application-controlled payload contents.
            return Optional.empty();
        }
        String selectedFormat = format == null ? this.format : format;
        if (Objects.equals(this.format, selectedFormat)) {
            return Optional.of(new Data<>(new byte[0], getTypeString(object), getRevision(object), selectedFormat));
        }
        return switch (object) {
            case null -> Optional.of(new Data<>(new byte[0], null, 0, selectedFormat));
            case String ignored -> Optional.of(new Data<>(new byte[0], asString(String.class), 0, selectedFormat));
            case byte[] ignored -> Optional.of(new Data<>(new byte[0], asString(byte[].class), 0, selectedFormat));
            case InputStream ignored -> Optional.of(new Data<>(new byte[0], asString(byte[].class), 0, selectedFormat));
            default -> Optional.empty();
        };
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public SerializedObject<byte[]> normalize(SerializedObject<?> serializedObject) {
        Data<?> data = serializedObject.data();
        try {
            if (data.getValue() instanceof byte[]) {
                return (SerializedObject<byte[]>) serializedObject;
            }
            Data<byte[]> normalized = new Data<>(serialize(data.getValue(), data.getFormat()).getValue(),
                                                 data.getType(), data.getRevision(), data.getFormat());
            return (SerializedObject<byte[]>) ((SerializedObject) serializedObject).withData(normalized);
        } catch (Exception e) {
            throw new SerializationException(String.format("Could not normalize serialized data of type %s",
                                                           data.getType()), e);
        }
    }

    /** Whether the given object, if no upcaster applies to it, needs no conversion from another format either. */
    private boolean isUntouched(SerializedObject<?> prepared) {
        return prepared != null && Objects.equals(format, prepared.data().getFormat());
    }

    /** Whether the upcaster chain may have replaced the bytes of its input by an intermediate form. */
    private static boolean isConverted(SerializedObject<?> input, SerializedObject<?> casted) {
        return casted != input && casted.data().byteArrayView() == null;
    }

    /**
     * Makes sure that the upcaster behind the given result runs once at most, as it may modify its input.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private SerializedObject<?> memoizeValue(SerializedObject<?> upcast) {
        Data<?> data = upcast.data();
        return ((SerializedObject) upcast).withData(new Data<>(
                memoize((Supplier<Object>) data::getValue), data.getType(), data.getRevision(), data.getFormat()));
    }

    /**
     * Exposes the serialized data of an upcast object as bytes, like that of any other object.
     * <p>
     * An upcaster leaves the data in its intermediate form. The payload is read from that form directly, so the bytes
     * are only made when they are first requested, for example to store a handled message as an event.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private SerializedObject<byte[]> withBytes(SerializedObject<?> source) {
        Data<?> data = source.data();
        Supplier<byte[]> bytes = memoize(() -> switch ((Object) data.getValue()) {
            case null -> null;
            case byte[] value -> value;
            default -> normalize(source).data().getValue();
        });
        return ((SerializedObject) source).withData(
                new Data<>(bytes, data.getType(), data.getRevision(), data.getFormat()));
    }

    private DeserializingObject<byte[], ?> withBytes(DeserializingObject<byte[], ?> upcast) {
        SerializedObject<byte[]> serializedObject = withBytes(upcast.getSerializedObject());
        return upcast instanceof UntypedPayload<?> untyped
                ? new UntypedPayload<>(serializedObject, upcast::getPayloadAs, untyped.format)
                : new DeserializingObject<>(serializedObject, upcast::getPayloadAs);
    }

    private String formatValue(Object value) {
        return value == null ? "null" : asClass(value).getName();
    }

    /**
     * Converts common simple object types (e.g., String, byte[]) to the requested alternative format. Used when the
     * object cannot be serialized using the current default format.
     */
    @SneakyThrows
    protected Data<byte[]> serializeToOtherFormat(Object object, String format) {
        return switch (object) {
            case null -> new Data<>(new byte[0], null, 0, format);
            case String s -> new Data<>(s.getBytes(UTF_8), asString(String.class), 0, format);
            case byte[] bytes -> new Data<>(bytes, asString(byte[].class), 0, format);
            case InputStream inputStream -> new Data<>(inputStream.readAllBytes(), asString(byte[].class), 0, format);
            default -> throw new UnsupportedOperationException();
        };
    }

    /**
     * Determines the revision written alongside {@link #getTypeString(Object)}. The default uses the payload's
     * runtime class; serializers that normalize that class can override this to keep type and revision consistent.
     */
    protected int getRevision(Object object) {
        return io.fluxzero.sdk.common.ClientUtils.getRevisionNumber(object);
    }

    /**
     * Determines the full type signature of the given object.
     */
    protected Type getType(Object object) {
        if (object == null) {
            return Void.class;
        }
        return switch (object) {
            case Collection<?> collection -> collectionType(collection);
            case Map<?, ?> map -> mapType(map);
            default -> object.getClass();
        };
    }

    private Type collectionType(Collection<?> collection) {
        Class<?> type = collection.getClass();
        var bindings = ContainerBindings.forClass(type, 1);
        if (bindings.layout == ContainerLayout.INFER) {
            return collection.isEmpty() ? type : containerType(collection, bindings);
        }
        List<Class<?>> children = ReflectionUtils.determineCommonAncestors(collection);
        if (!children.isEmpty()) {
            return parameterize(type, children.getFirst());
        }
        return type;
    }

    private Type mapType(Map<?, ?> map) {
        Class<?> type = map.getClass();
        var bindings = ContainerBindings.forClass(type, 2);
        if (bindings.layout == ContainerLayout.INFER) {
            return map.isEmpty() ? type : containerType(map, bindings);
        }
        List<Class<?>> keys = ReflectionUtils.determineCommonAncestors(map.keySet());
        if (!keys.isEmpty()) {
            List<Class<?>> values = ReflectionUtils.determineCommonAncestors(map.values());
            if (!values.isEmpty()) {
                return bindings.layout == ContainerLayout.REVERSED ? parameterize(type, values.getFirst(), keys.getFirst())
                        : parameterize(type, keys.getFirst(), values.getFirst());
            }
        }
        return type;
    }

    private Type containerType(Object container, ContainerBindings bindings) {
        Class<?> type = container.getClass();
        int count = bindings.count();
        if (count == 0) {
            return type;
        }
        Type[] arguments = new Type[count];
        bindings.collectRoot(container, arguments);
        Arrays.setAll(arguments, i -> switch (arguments[i]) {
            case null -> Object.class;
            case SharedType(Class<?> shared) -> readableArgument(shared);
            default -> arguments[i];
        });
        return parameterize(type, arguments);
    }

    // Only check inferred common types. An exact array component or a declared bound may have
    // its own contextual reader (e.g. a map key deserializer).
    private record SharedType(Class<?> type) implements Type {}

    private Class<?> readableArgument(Class<?> type) {
        if (type.isArray()) {
            Class<?> component = readableArgument(type.componentType());
            return component == type.componentType() ? type : component.arrayType();
        }
        return type.isInterface() && !supportsInferredInterface(type) ? Object.class : type;
    }

    /** Whether the reader can use an interface inferred from container values, e.g. an array component. */
    protected boolean supportsInferredInterface(Class<?> type) {
        return true;
    }

    /** How the class parameters correspond to the element or key and value types in a container name. */
    protected enum ContainerLayout { DIRECT, REVERSED, INFER }

    /** Returns the same mapping used when inferring parameters from an instance of this container. */
    protected static ContainerLayout containerLayout(Class<?> type) {
        return ContainerBindings.forClass(type, Collection.class.isAssignableFrom(type) ? 1 : 2).layout;
    }

    // Trace declared parameters once, e.g. Index<V> -> Map<String, V>. Only inspect values in slots that
    // can supply one of those parameters. Nulls give no type information.
    private record ContainerBindings(int count, List<Type> slots, ContainerLayout layout) {
        private static final ContainerBindings fixed = new ContainerBindings(0, List.of(), ContainerLayout.INFER);
        private static final ContainerBindings standard = new ContainerBindings(0, List.of(), ContainerLayout.DIRECT);

        static ContainerBindings forClass(Class<?> type, int arity) {
            var metadata = ReflectionUtils.getTypeMetadata(type);
            if (metadata.typeParameterCount() == 0) {
                return fixed;
            }
            // The JDK's ordinary collections and maps bind their arguments in encounter order.
            if (type.getModule() == Object.class.getModule() && metadata.typeParameterCount() == arity) {
                return standard;
            }
            return metadata.specializedMetadata(ContainerBindings.class, ContainerBindings::inspect);
        }

        private record Parameter(int index, Class<?> bound) implements Type {
            Type merge(Type previous, Class<?> observed) {
                if (previous == null || previous == observed) {
                    return observed;
                }
                Class<?> current = previous instanceof SharedType s ? s.type : (Class<?>) previous;
                Class<?> shared = commonClass(current, observed);
                if (shared == bound || !bound.isAssignableFrom(shared)) {
                    return bound;
                }
                if (shared == current && previous instanceof SharedType) {
                    return previous;
                }
                return shared.isInterface() || shared.isArray() ? new SharedType(shared) : shared;
            }

            private static Class<?> commonClass(Class<?> first, Class<?> second) {
                if (first == second) {
                    return first;
                }
                if (first.isArray() && second.isArray() && !first.componentType().isPrimitive()
                    && !second.componentType().isPrimitive()) {
                    return commonClass(first.componentType(), second.componentType()).arrayType();
                }
                if (first.isInterface() && first.isAssignableFrom(second)) {
                    return first;
                }
                if (second.isInterface() && second.isAssignableFrom(first)) {
                    return second;
                }
                // Keep shared classes such as Number and AbstractSet. For internal JDK implementations
                // (e.g. Map.of) use a public container contract instead of an inaccessible base class.
                for (Class<?> c = first; c != null && c != Object.class && !c.isInterface(); c = c.getSuperclass()) {
                    if (c == Enum.class || c == AbstractCollection.class
                        || (c.getModule() == Object.class.getModule() && !Modifier.isPublic(c.getModifiers()))) {
                        continue;
                    }
                    if (c.isAssignableFrom(second)) {
                        return c;
                    }
                }
                for (Class<?> contract : containerContracts) {
                    if (contract.isAssignableFrom(first) && contract.isAssignableFrom(second)) {
                        return contract;
                    }
                }
                return Object.class;
            }

            private static final List<Class<?>> containerContracts = List.of(
                    SortedSet.class, Set.class, List.class, Collection.class, SortedMap.class, Map.class);
        }
        private record ArraySlot(Type component) implements Type {}
        private record Nested(Supplier<ContainerBindings> bindings) implements Type {}

        static ContainerBindings inspect(Class<?> type) {
            var variables = type.getTypeParameters();
            Type[] parameters = new Type[variables.length];
            Arrays.setAll(parameters, i -> new Parameter(i, ReflectionUtils.rawClass(variables[i].getBounds()[0])));
            return resolve(parameterize(type, parameters));
        }

        static ContainerBindings resolve(ParameterizedType type) {
            Class<?> contract = Collection.class.isAssignableFrom((Class<?>) type.getRawType())
                    ? Collection.class : Map.class;
            var arguments = ReflectionUtils.getTypeArguments(ReflectionUtils.getGenericType(type, contract));
            List<Type> slots = arguments.stream().map(ContainerBindings::slot).toList();
            int count = type.getActualTypeArguments().length;
            return new ContainerBindings(count, slots, layout(count, arguments));
        }

        private static ContainerLayout layout(int count, List<Type> slots) {
            if (count != slots.size()) {
                return ContainerLayout.INFER;
            }
            if (count == 2 && references(slots.getFirst(), 1) && references(slots.getLast(), 0)) {
                return slots.getFirst() instanceof Parameter && slots.getLast() instanceof Parameter
                        ? ContainerLayout.REVERSED : ContainerLayout.INFER;
            }
            // Only reinterpret a nested slot when its argument would be expanded again on read.
            // Fixed positions and unused tags can already carry a working concrete type.
            for (int i = 0; i < count; i++) {
                Type slot = slots.get(i);
                if (!(slot instanceof Parameter) && references(slot, i)) {
                    return ContainerLayout.INFER;
                }
            }
            return ContainerLayout.DIRECT;
        }

        private static boolean references(Type type, int index) {
            return switch (type) {
                case Parameter p -> p.index == index;
                case GenericArrayType array -> references(array.getGenericComponentType(), index);
                case ParameterizedType nested when isContainer(nested) -> Arrays.stream(nested.getActualTypeArguments())
                        .anyMatch(argument -> references(argument, index));
                case WildcardType wildcard -> references(wildcard.getUpperBounds()[0], index);
                default -> false;
            };
        }

        private static boolean isContainer(ParameterizedType type) {
            return type.getRawType() instanceof Class<?> raw
                   && (Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw));
        }

        private static Type slot(Type type) {
            if (type instanceof WildcardType wildcard) {
                return slot(wildcard.getUpperBounds()[0]);
            }
            if (type instanceof GenericArrayType array) {
                return new ArraySlot(slot(array.getGenericComponentType()));
            }
            if (type instanceof ParameterizedType nested && isContainer(nested)) {
                // Delay expansion for recursive container declarations and reuse it across elements.
                return new Nested(memoize(() -> resolve(nested)));
            }
            return type;
        }

        void collectRoot(Object container, Type[] arguments) {
            // In Map<K,List<V>> the key still uses the original common-ancestor lookup. A shared
            // interface can carry a custom key reader. Apply the same rule to a direct value.
            if (count == 2 && slots.size() == 2 && container instanceof Map<?, ?> map) {
                if (slots.getFirst() instanceof Parameter key) {
                    collectMap(key, map.keySet(), slots.getLast(), map.values(), arguments);
                    return;
                }
                if (slots.getLast() instanceof Parameter value) {
                    collectMap(value, map.values(), slots.getFirst(), map.keySet(), arguments);
                    return;
                }
            }
            collect(container, arguments);
        }

        private void collectMap(Parameter direct, Collection<?> values, Type nested,
                                Collection<?> nestedValues, Type[] arguments) {
            var types = ReflectionUtils.determineCommonAncestors(values);
            Class<?> type = types.isEmpty() ? Object.class : types.getFirst();
            arguments[direct.index] = type;
            nestedValues.forEach(value -> bind(nested, value, arguments));
            // In Map<K,Map<K,V>> compatible inner keys must not turn a direct key reader
            // into a value reader for an inferred interface.
            if ((direct == slots.getFirst() || type.isInterface())
                && arguments[direct.index] instanceof SharedType shared && shared.type == type) {
                arguments[direct.index] = type;
            }
        }

        void collect(Object container, Type[] arguments) {
            if (container instanceof Collection<?> collection && slots.size() == 1) {
                collection.forEach(element -> bind(slots.getFirst(), element, arguments));
            } else if (container instanceof Map<?, ?> map && slots.size() == 2) {
                map.forEach((key, value) -> {
                    bind(slots.getFirst(), key, arguments);
                    bind(slots.getLast(), value, arguments);
                });
            }
        }

        private static void bind(Type slot, Object value, Type[] arguments) {
            if (value == null || slot instanceof Class<?>) {
                return;
            }
            Class<?> observed = value.getClass();
            while (slot instanceof ArraySlot array && observed.isArray()) {
                slot = array.component();
                observed = observed.componentType();
            }
            if (slot instanceof Parameter parameter) {
                arguments[parameter.index] = parameter.merge(arguments[parameter.index], observed);
            } else if (slot instanceof Nested nested) {
                if (value instanceof Object[] elements) {
                    for (Object element : elements) {
                        bind(nested, element, arguments);
                    }
                } else {
                    nested.bindings.get().collect(value, arguments);
                }
            }
        }
    }

    /**
     * Converts a {@link Type} to a readable string name.
     */
    protected String asString(Type type) {
        return type.getTypeName();
    }

    /**
     * Resolves the effective string representation of an object's type, including generic parameters if applicable.
     */
    protected String getTypeString(Object object) {
        return asString(getType(object));
    }

    /**
     * Hook for serializing the object to bytes using the primary format. Must be implemented by subclasses.
     */
    protected abstract byte[] doSerialize(Object object) throws Exception;

    /**
     * Deserializes a single value directly when the caster chain guarantees that it cannot transform, split or drop
     * that value. All other inputs retain the stream-based path so their existing casting and format semantics remain
     * unchanged.
     */
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> T deserialize(SerializedObject<byte[]> serializedObject) {
        SerializedObject<byte[]> prepared = upcasterChain.prepareForSkippingCast(serializedObject, null);
        if (prepared != null) {
            Data<byte[]> data = prepared.data();
            String type = data.getType();
            String upcastedType = upcastType(type);
            if (Objects.equals(format, data.getFormat()) && isKnownType(upcastedType)) {
                if (!Objects.equals(type, upcastedType)) {
                    data = (Data) data.withType(upcastedType);
                }
                try {
                    return (T) doDeserialize(data, upcastedType);
                } catch (Exception e) {
                    throw new DeserializationException("Could not deserialize a " + upcastedType, e);
                }
            }
        }
        return Serializer.super.deserialize(serializedObject);
    }

    /**
     * Deserializes a stream of {@link SerializedObject} values into deserialized objects. Applies upcasters, format
     * detection, and lazy deserialization as needed.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    @Override
    public <S extends SerializedObject<byte[]>> Stream<DeserializingObject<byte[], S>> deserialize(
            Stream<S> dataStream, UnknownTypeStrategy unknownTypeStrategy) {
        return (Stream) dataStream.flatMap(input -> {
            SerializedObject<byte[]> prepared = upcasterChain.prepareForSkippingCast(input, null);
            if (isUntouched(prepared)) {
                return deserializeCasted(prepared, unknownTypeStrategy, false);
            }
            return upcasterChain.cast(Stream.of(input)).flatMap(casted -> {
                boolean converted = isConverted(input, casted);
                return deserializeCasted(converted && prepared == null ? memoizeValue(casted) : casted,
                                         unknownTypeStrategy, converted);
            });
        });
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Stream<DeserializingObject<byte[], ?>> deserializeCasted(SerializedObject<?> casted,
                                                                     UnknownTypeStrategy unknownTypeStrategy,
                                                                     boolean converted) {
        SerializedObject<byte[]> input = (SerializedObject<byte[]>) attachClassNameMapper(casted);
        String type = input.data().getType();
        String upcastedType = upcastType(type);
        SerializedObject<byte[]> s = Objects.equals(type, upcastedType)
                ? input : input.withData((Data) input.data().withType(upcastedType));
        if (!Objects.equals(format, s.data().getFormat())) {
            return converted ? deserializeOtherFormat(s).map(this::withBytes) : deserializeOtherFormat(s);
        }
        if (!isKnownType(s.data().getType())) {
            if (unknownTypeStrategy == UnknownTypeStrategy.FAIL) {
                throw new UnknownSerializedTypeException(s.data().getType(), s.data().getRevision());
            }
            if (unknownTypeStrategy == UnknownTypeStrategy.IGNORE) {
                return Stream.empty();
            }
            return converted ? deserializeUnknownType(s).map(this::withBytes) : deserializeUnknownType(s);
        }
        return Stream.of(new DeserializingObject(converted ? withBytes(s) : s, (Function<Type, Object>) requestedType -> {
            try {
                return Object.class.equals(requestedType)
                        ? doDeserialize(s.data(), s.data().getType())
                        : doDeserialize(s.data(), asString(requestedType));
            } catch (Exception e) {
                throw new DeserializationException("Could not deserialize a " + s.data().getType(), e);
            }
        }));
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Optional<DeserializingMessage> deserializeFirstMessage(SerializedMessage message, MessageType messageType,
                                                                  String topic) {
        return Optional.ofNullable(deserializeFirstMessageOrNull(message, messageType, topic));
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public DeserializingMessage deserializeFirstMessageOrNull(SerializedMessage message, MessageType messageType,
                                                              String topic) {
        SerializedObject<byte[]> prepared = upcasterChain.prepareForSkippingCast(message, null);
        SerializedObject<?> casted = prepared;
        boolean converted = false;
        if (!isUntouched(prepared)) {
            casted = upcasterChain.castFirstOrNull(message, null);
            if (casted == null) {
                return null;
            }
            converted = isConverted(message, casted);
        }
        casted = attachClassNameMapper(converted && prepared == null ? memoizeValue(casted) : casted);
        DeserializingObject<byte[], ?> object = deserializeFirstObject(casted, UnknownTypeStrategy.AS_INTERMEDIATE);
        if (object == null) {
            return null;
        }
        if (converted) {
            object = withBytes(object);
        }
        return new DeserializingMessage((DeserializingObject) object, messageType, topic, this);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Class<?> serializedClassWithoutUpcasting(SerializedObject<?> serializedObject) {
        Data<?> data = serializedObject.data();
        if (data.byteArrayView() == null && !(data.getValue() instanceof byte[])
            || !Objects.equals(format, data.getFormat())) {
            return null;
        }
        SerializedObject<byte[]> prepared = upcasterChain.prepareForSkippingCast(
                (SerializedObject<byte[]>) serializedObject, null);
        if (prepared == null) {
            return null;
        }
        String type = upcastType(prepared.data().getType());
        return isKnownType(type)
                ? ReflectionUtils.classForName(type, null)
                : null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private DeserializingObject<byte[], ?> deserializeFirstObject(SerializedObject<?> input,
                                                                  UnknownTypeStrategy unknownTypeStrategy) {
        SerializedObject<byte[]> s = (SerializedObject<byte[]>) input;
        String type = s.data().getType();
        String upcastedType = upcastType(type);
        if (!Objects.equals(type, upcastedType)) {
            s = (SerializedObject<byte[]>) s.withData((Data) s.data().withType(upcastedType));
        }
        if (!Objects.equals(format, s.data().getFormat())) {
            return deserializeOtherFormat(s).findAny().orElse(null);
        }
        if (!isKnownType(s.data().getType())) {
            if (unknownTypeStrategy == UnknownTypeStrategy.FAIL) {
                throw new UnknownSerializedTypeException(s.data().getType(), s.data().getRevision());
            }
            if (unknownTypeStrategy == UnknownTypeStrategy.IGNORE) {
                return null;
            }
            return deserializeUnknownType(s).findAny().orElse(null);
        }
        SerializedObject<byte[]> serializedObject = s;
        return new DeserializingObject(serializedObject, (Function<Type, Object>) requestedType -> {
            try {
                return Object.class.equals(requestedType)
                        ? doDeserialize(serializedObject.data(), serializedObject.data().getType())
                        : doDeserialize(serializedObject.data(), asString(requestedType));
            } catch (Exception e) {
                throw new DeserializationException("Could not deserialize a " + serializedObject.data().getType(), e);
            }
        });
    }

    /**
     * Converts the given object to the specified target type.
     */
    @SuppressWarnings("unchecked")
    @Override
    public <V> V convert(Object value, Type type) {
        if (type == null || Object.class.equals(type)) {
            return (V) value;
        }
        return doConvert(value, type);
    }

    /**
     * Creates a deep copy of the object. For known types (collections, maps, etc.) a shallow copy is made; otherwise,
     * uses {@link #doClone(Object)}.
     */
    @SuppressWarnings("unchecked")
    @Override
    public <V> V clone(Object value) {
        if (value == null || value.getClass().isPrimitive() || value instanceof String) {
            return (V) value;
        }
        if (value instanceof Collection<?> collection) {
            return switch (value) {
                case List<?> __ -> (V) new ArrayList<>(collection);
                case SortedSet<?> __ -> (V) new TreeSet<>(collection);
                case Set<?> __ -> (V) new LinkedHashSet<>(collection);
                default -> (V) new LinkedList<>(collection);
            };
        }
        if (value instanceof Map<?, ?> map) {
            return value instanceof SortedMap<?, ?> ? (V) new TreeMap<>(map) : (V) new LinkedHashMap<>(map);
        }
        return (V) doClone(value);
    }

    /**
     * Whether this concrete serializer preserves the standard declared-type contract for delivery filtering and
     * header-only serialization descriptions. Custom serialization overrides must keep both descriptions consistent.
     */
    protected boolean supportsConsumerFiltering() {
        return false;
    }

    @Override
    public ConsumerFilter describeConsumerFilter(
            ConsumerFilter handlers) {
        var migrations = upcasterChain.inputRevisions();
        if (!supportsConsumerFiltering() || handlers == null || migrations == null
            || handlers.version() != ConsumerFilter.VERSION || handlers.referenceOnly()) {
            return ConsumerFilter.unrestricted();
        }
        List<ConsumerFilter.PayloadType> bypass = new ArrayList<>();
        bypass.addAll(handlers.upcastInputs());
        migrations.forEach(input -> addConsumerTypeNames(bypass, input.name(), input.revision()));
        List<ConsumerFilter.PayloadType> payloads = null;
        if (handlers.payloadRestricted() && (handlers.format() == null || Objects.equals(format, handlers.format()))) {
            payloads = new ArrayList<>();
            for (var input : handlers.payloadTypes()) {
                addConsumerTypeNames(payloads, input.name(), input.revision(), input.prefix());
            }
        }
        List<ConsumerFilter.PayloadType> accepted = payloads == null ? null : List.copyOf(payloads);
        List<ConsumerFilter.PayloadType> migrationInputs = List.copyOf(bypass);
        synchronized (typeAliasMonitor) {
            for (String type : typeAliases.keySet()) {
                String target = pureAliasTarget(type, migrationInputs);
                if (target == null) {
                    addConsumerTypeNames(bypass, type, null);
                } else if (accepted != null) {
                    for (var input : accepted) {
                        if (matchesConsumerType(input, target)) {
                            addConsumerTypeNames(payloads, type, input.revision());
                        }
                    }
                }
                // Generic signatures are outside the exact, header-only alias proof.
                addConsumerTypeNames(bypass, type + "<", null, true);
            }
            packageAliases.keySet().forEach(prefix -> bypass.add(
                    new ConsumerFilter.PayloadType(prefix + ".", null, true)));
        }
        return ConsumerFilter.select(null, 0L, ConsumerFilter.VERSION, format,
                payloads == null ? null : payloads.stream().distinct().toList(), handlers.routeRestricted() ? handlers.routes() : null,
                bypass.stream().distinct().toList());
    }

    private String pureAliasTarget(String source, List<ConsumerFilter.PayloadType> migrations) {
        if (!packageAliases.isEmpty()) {
            return null;
        }
        String target = source;
        while (true) {
            if (target.contains("<") || target.contains("[")
                || containsConsumerType(migrations, target)) {
                return null;
            }
            String next = typeAliases.get(target);
            if (next == null || next.equals(target)) {
                break;
            }
            target = next;
        }
        Class<?> resolved;
        try {
            resolved = ReflectionUtils.loadClassWithoutInitialization(target, ReflectionUtils.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError unavailable) {
            return null;
        }
        if (containsConsumerType(migrations, resolved.getName())) {
            return null;
        }
        return resolved.getName();
    }

    private static boolean matchesConsumerType(ConsumerFilter.PayloadType input, String type) {
        return input.prefix() ? type.startsWith(input.name()) : type.equals(input.name());
    }

    private static boolean containsConsumerType(List<ConsumerFilter.PayloadType> inputs, String type) {
        return inputs.stream().anyMatch(input -> matchesConsumerType(input, type));
    }

    private static void addConsumerTypeNames(
            List<ConsumerFilter.PayloadType> target,
            String name, Integer revision) {
        // Admitting ambiguous/unregistered suffixes is conservative; resolution still belongs to the serializer.
        addConsumerTypeNames(target, name, revision, false);
    }

    private static void addConsumerTypeNames(
            List<ConsumerFilter.PayloadType> target,
            String name, Integer revision, boolean prefix) {
        for (String variant : Stream.of(name)
                .flatMap(type -> Stream.of(type, type.replace('$', '.'))).distinct().toList()) {
            target.add(new ConsumerFilter.PayloadType(variant, revision, prefix));
            for (int i = 0; i < variant.length(); i++) {
                if (variant.charAt(i) == '.' || variant.charAt(i) == '$') {
                    target.add(new ConsumerFilter.PayloadType(variant.substring(i + 1), revision, prefix));
                    if (variant.charAt(i) == '.') {
                        target.add(new ConsumerFilter.PayloadType(variant.substring(i), revision, prefix));
                    }
                }
            }
        }
    }

    @Override
    public Registration observeConsumerFilters(Runnable listener) {
        consumerFilterListeners.add(listener);
        return () -> consumerFilterListeners.remove(listener);
    }

    private Registration refreshConsumerFilters(Registration registration) {
        notifyConsumerFilters();
        return () -> {
            registration.cancel();
            notifyConsumerFilters();
        };
    }

    private void notifyConsumerFilters() {
        Throwable failure = null;
        for (Runnable listener : consumerFilterListeners) {
            try {
                listener.run();
            } catch (Throwable e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            forceThrow(failure);
        }
    }

    /**
     * Registers custom upcasters for handling older serialized formats.
     */
    @Override
    public Registration registerUpcasters(Object... casterCandidates) {
        return refreshConsumerFilters(upcasterChain.registerCasterCandidates(casterCandidates));
    }

    /**
     * Registers custom downcasters for transforming newer object states to older revisions.
     */
    @Override
    public Registration registerDowncasters(Object... casterCandidates) {
        return downcasterChain.registerCasterCandidates(casterCandidates);
    }

    /**
     * Registers a type mapping for upcasting old type names to new ones.
     */
    @Override
    public Registration registerTypeCaster(String oldType, String newType) {
        return refreshConsumerFilters(registerAlias(typeAliases, Objects.requireNonNull(oldType, "oldType"),
                             Objects.requireNonNull(newType, "newType")));
    }

    @Override
    public Registration registerTypeAlias(String oldType, String newType) {
        return registerTypeCaster(oldType, newType);
    }

    @Override
    public Registration registerPackageAlias(String oldPackage, String newPackage) {
        return refreshConsumerFilters(registerAlias(packageAliases, validatePackageName(oldPackage, "oldPackage"),
                             validatePackageName(newPackage, "newPackage")));
    }

    /**
     * Resolves the current type from potentially chained exact and package aliases.
     */
    @Override
    public String upcastType(String type) {
        if (type == null) {
            return null;
        }
        TypeAliasResolver resolver = typeAliasResolver;
        if (resolver.isEmpty()) {
            return type;
        }
        return resolver.hasPackageAliases() ? resolver.resolve(type) : resolver.resolveExact(type);
    }

    /**
     * Indicates whether exact or package aliases are currently registered.
     */
    protected boolean hasTypeAliases() {
        return !typeAliasResolver.isEmpty();
    }

    private String resolveRegisteredTypeBeforeUpcasting(String type) {
        String resolvedName = ReflectionUtils.resolveRegisteredTypeName(type);
        if (Objects.equals(type, resolvedName) || !Objects.equals(type, upcastType(type))) {
            return type;
        }
        return resolvedName;
    }

    private SerializedObject<?> attachClassNameMapper(SerializedObject<?> input) {
        TypeAliasResolver resolver = typeAliasResolver;
        if (resolver.isEmpty() || !(input instanceof SerializedMessage message)) {
            return input;
        }
        return message.mapMetadata(metadata -> metadata.withClassNameMapper(this::resolveTypeName));
    }

    private Registration registerAlias(Map<String, String> aliases, String source, String target) {
        synchronized (typeAliasMonitor) {
            String previous = aliases.put(source, target);
            try {
                updateTypeAliasResolver();
            } catch (RuntimeException e) {
                if (previous == null) {
                    aliases.remove(source);
                } else {
                    aliases.put(source, previous);
                }
                updateTypeAliasResolver();
                throw e;
            }
        }
        AtomicBoolean active = new AtomicBoolean(true);
        return () -> {
            synchronized (typeAliasMonitor) {
                if (active.get() && aliases.remove(source, target)) {
                    try {
                        updateTypeAliasResolver();
                        active.set(false);
                    } catch (RuntimeException e) {
                        aliases.put(source, target);
                        updateTypeAliasResolver();
                        throw e;
                    }
                } else {
                    active.set(false);
                }
            }
        };
    }

    private void updateTypeAliasResolver() {
        TypeAliasResolver resolver = TypeAliasResolver.create(typeAliases, packageAliases);
        resolver.validate();
        typeAliasResolver = resolver;
    }

    private static String validatePackageName(String value, String parameterName) {
        Objects.requireNonNull(value, parameterName);
        String result = value.strip();
        if (result.isEmpty()) {
            throw new IllegalArgumentException(parameterName + " must not be blank");
        }
        if (result.startsWith(".") || result.endsWith(".") || result.indexOf('*') >= 0) {
            throw new IllegalArgumentException(parameterName + " must be a package name without wildcards: " + value);
        }
        return result;
    }

    /**
     * Downcasts a deserialized object to the desired revision number.
     */
    @Override
    public Object downcast(Object object, int desiredRevision) {
        return downcastIntermediate(new Data<>(
                asIntermediateValue(object), asString(getType(object)),
                getRevision(object), format), desiredRevision);
    }

    /**
     * Downcasts an object already in {@link Data} form.
     */
    @Override
    public Object downcast(Data<?> object, int desiredRevision) {
        return downcastIntermediate(new Data<>(asIntermediateValue(object.getValue()), object.getType(),
                                               object.getRevision(), format), desiredRevision);
    }

    /**
     * Internal helper to run the downcaster chain and extract the object(s) at the desired revision.
     */
    @Nullable
    private Object downcastIntermediate(Data<I> data, int desiredRevision) {
        var result = downcasterChain.cast(Stream.of(data), desiredRevision).map(Data::getValue)
                .filter(Objects::nonNull).toList();
        return switch (result.size()) {
            case 0 -> null;
            case 1 -> result.getFirst();
            default -> result;
        };
    }

    /**
     * Hook to clone a deserialized object. Subclasses must implement this if custom cloning is needed.
     */
    protected abstract Object doClone(Object value);

    /**
     * Converts a deserialized object to the desired target type. May delegate to a type mapping library.
     */
    protected abstract <V> V doConvert(Object value, Type type);

    @Override
    public TypeInspection inspectType(String type) {
        String resolved = resolveTypeName(type);
        boolean known = resolved != null && isKnownType(resolved);
        Class<?> javaType = known ? ReflectionUtils.classForName(resolved, null) : null;
        return new TypeInspection(known ? TypeInspection.Status.KNOWN : TypeInspection.Status.UNKNOWN,
                                  resolved, javaType == null ? null
                                          : io.fluxzero.sdk.common.ClientUtils.getRevisionNumberForType(javaType));
    }

    /**
     * Checks whether a given serialized type is recognized on the classpath.
     */
    protected boolean isKnownType(String type) {
        return type != null && ReflectionUtils.classExists(type);
    }

    /**
     * Handles deserialization of objects in formats other than the current default (e.g., fallback string
     * deserialization).
     */
    protected Stream<DeserializingObject<byte[], ?>> deserializeOtherFormat(SerializedObject<byte[]> s) {
        Function<Type, Object> decode = type -> {
            try {
                if (Object.class.equals(type)) {
                    return s.data().getValue();
                }
                if (type instanceof Class<?> clazz) {
                    if (byte[].class.isAssignableFrom(clazz)) {
                        return s.data().getValue();
                    }
                    if (String.class.isAssignableFrom(clazz)) {
                        return new String(s.data().getValue());
                    }
                    if (InputStream.class.isAssignableFrom(clazz)) {
                        return new ByteArrayInputStream(s.data().getValue());
                    }
                }
                return doDeserialize(s.data(), asString(type));
            } catch (Exception e) {
                throw new DeserializationException("Could not deserialize a " + s.data().getType(), e);
            }
        };
        return Stream.of("unknown".equals(s.data().getFormat())
                ? new UntypedPayload<>(s, decode, getFormat()) : new DeserializingObject<>(s, decode));
    }

    static final class UntypedPayload<S extends SerializedObject<byte[]>> extends DeserializingObject<byte[], S> {
        final String format;

        UntypedPayload(S object, Function<Type, Object> decode, String format) {
            super(object, decode);
            this.format = format;
        }
    }

    /**
     * Hook for handling deserialization of unknown types. Subclasses can override to log or recover gracefully.
     */
    protected Stream<DeserializingObject<byte[], ?>> deserializeUnknownType(SerializedObject<?> serializedObject) {
        return Stream.empty();
    }

    /**
     * Core method to deserialize the given {@link Data} with an explicit type hint. Must be implemented by concrete
     * subclasses.
     */
    protected abstract Object doDeserialize(Data<?> data, String type) throws Exception;

    /**
     * Converts an object into its intermediate form (e.g., JsonNode) used for revision downcasting. Must be implemented
     * by concrete serializers.
     */
    protected abstract I asIntermediateValue(Object input);

    private static final class TypeAliasResolver {
        private static final TypeAliasResolver EMPTY =
                new TypeAliasResolver(Map.of(), List.of(), null);

        private final Map<String, String> typeAliases;
        private final List<PackageAlias> packageAliases;
        private final PrefixNode packageAliasRoot;
        private final int aliasCount;

        private TypeAliasResolver(Map<String, String> typeAliases, List<PackageAlias> packageAliases,
                                  PrefixNode packageAliasRoot) {
            this.typeAliases = typeAliases;
            this.packageAliases = packageAliases;
            this.packageAliasRoot = packageAliasRoot;
            this.aliasCount = typeAliases.size() + packageAliases.size();
        }

        static TypeAliasResolver empty() {
            return EMPTY;
        }

        static TypeAliasResolver create(Map<String, String> typeAliases, Map<String, String> packageAliases) {
            if (typeAliases.isEmpty() && packageAliases.isEmpty()) {
                return EMPTY;
            }
            List<PackageAlias> packageAliasList = packageAliases.entrySet().stream()
                    .map(e -> new PackageAlias(e.getKey() + ".", e.getValue() + "."))
                    .sorted(Comparator.comparingInt((PackageAlias a) -> a.source().length()).reversed())
                    .toList();
            PrefixNode packageAliasRoot = null;
            if (!packageAliasList.isEmpty()) {
                MutablePrefixNode mutableRoot = new MutablePrefixNode();
                packageAliasList.forEach(a -> mutableRoot.add(a.source(), a.target()));
                packageAliasRoot = mutableRoot.freeze();
            }
            return new TypeAliasResolver(new ConcurrentHashMap<>(typeAliases), packageAliasList, packageAliasRoot);
        }

        boolean isEmpty() {
            return this == EMPTY;
        }

        boolean hasPackageAliases() {
            return packageAliasRoot != null;
        }

        String resolveExact(String type) {
            String result = type;
            int numberOfAppliedAliases = 0;
            while (true) {
                String next = typeAliases.get(result);
                if (next == null || next.equals(result)) {
                    return result;
                }
                if (++numberOfAppliedAliases > aliasCount) {
                    throw new IllegalStateException("Type alias cycle detected while resolving " + type);
                }
                result = next;
            }
        }

        String resolve(String type) {
            String result = type;
            int numberOfAppliedAliases = 0;
            while (true) {
                String next = typeAliases.get(result);
                if (next == null) {
                    next = applyPackageAlias(result);
                }
                if (next == null || next.equals(result)) {
                    return result;
                }
                if (++numberOfAppliedAliases > aliasCount) {
                    throw new IllegalStateException("Type alias cycle detected while resolving " + type);
                }
                result = next;
            }
        }

        void validate() {
            typeAliases.keySet().forEach(this::validate);
            packageAliases.forEach(a -> validatePackages(a.source() + "TypeAliasProbe"));
        }

        private void validate(String type) {
            try {
                resolve(type);
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
        }

        private void validatePackages(String type) {
            String result = type;
            int numberOfAppliedAliases = 0;
            while (true) {
                String next = applyPackageAlias(result);
                if (next == null || next.equals(result)) {
                    return;
                }
                if (++numberOfAppliedAliases > packageAliases.size()) {
                    throw new IllegalArgumentException("Package alias cycle detected while resolving " + type);
                }
                result = next;
            }
        }

        private String applyPackageAlias(String type) {
            return packageAliasRoot == null ? null : packageAliasRoot.apply(type);
        }

        private record PackageAlias(String source, String target) {
        }

        private static final class MutablePrefixNode {
            private final Map<Character, MutablePrefixNode> children = new TreeMap<>();
            private String replacement;

            void add(String source, String target) {
                MutablePrefixNode node = this;
                for (int i = 0; i < source.length(); i++) {
                    node = node.children.computeIfAbsent(source.charAt(i), ignored -> new MutablePrefixNode());
                }
                node.replacement = target;
            }

            PrefixNode freeze() {
                char[] childCharacters = new char[children.size()];
                PrefixNode[] childNodes = new PrefixNode[children.size()];
                int index = 0;
                for (Map.Entry<Character, MutablePrefixNode> entry : children.entrySet()) {
                    childCharacters[index] = entry.getKey();
                    childNodes[index] = entry.getValue().freeze();
                    index++;
                }
                return new PrefixNode(childCharacters, childNodes, replacement);
            }
        }

        private record PrefixNode(char[] childCharacters, PrefixNode[] childNodes, String replacement) {
            String apply(String type) {
                PrefixNode node = this;
                String matchedReplacement = null;
                int matchedLength = 0;
                for (int i = 0; i < type.length(); i++) {
                    node = node.child(type.charAt(i));
                    if (node == null) {
                        break;
                    }
                    if (node.replacement != null) {
                        matchedReplacement = node.replacement;
                        matchedLength = i + 1;
                    }
                }
                return matchedReplacement == null ? null : matchedReplacement + type.substring(matchedLength);
            }

            private PrefixNode child(char character) {
                for (int i = 0; i < childCharacters.length; i++) {
                    char candidate = childCharacters[i];
                    if (candidate == character) {
                        return childNodes[i];
                    }
                    if (candidate > character) {
                        return null;
                    }
                }
                return null;
            }
        }
    }
}
