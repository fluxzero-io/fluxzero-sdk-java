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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.reflection.DefaultMemberInvoker;
import io.fluxzero.common.reflection.MemberInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.Serializer;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.call;
import static io.fluxzero.common.ObjectUtils.capitalize;
import static io.fluxzero.common.reflection.ReflectionUtils.copyFields;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedProperties;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedProperty;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotationAs;
import static io.fluxzero.common.reflection.ReflectionUtils.getCollectionElementType;
import static io.fluxzero.common.reflection.ReflectionUtils.getName;
import static io.fluxzero.common.reflection.ReflectionUtils.getValue;
import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;
import static io.fluxzero.common.reflection.ReflectionUtils.readProperty;
import static java.beans.Introspector.decapitalize;

/**
 * Helper class for {@link Entity} instances that manage nested entity relationships annotated with
 * {@link Member @Member}.
 * <p>
 * The {@code AnnotatedEntityHolder} provides a way to access and update a composite object (holder) that contains one
 * or more nested entities. It supports collections, maps, and single-value member fields. It extracts member values
 * using reflection and allows updating them through generated "wither" or "setter" logic, making it possible to
 * reconstruct an updated parent entity when one of its children changes.
 * <p>
 * The holder is typically tied to a specific {@link AccessibleObject} (field or method), which is analyzed and cached
 * to optimize repeated operations.
 *
 * <h2>Responsibilities:</h2>
 * <ul>
 *   <li>Extract and cache metadata about a member location (field/method), including its type, ID property, and wither.</li>
 *   <li>Create {@link ImmutableEntity} instances from nested values at this member location.</li>
 *   <li>Apply updates to these entities and propagate the changes back to the parent object via a wither or clone-and-set.</li>
 *   <li>Support updating collection and map-based member fields while preserving immutability semantics.</li>
 * </ul>
 *
 * <p>
 * The holder is initialized and cached via {@link #getEntityHolder(Class, AccessibleObject, EntityHelper, Serializer)},
 * and update logic falls back to serialization-based cloning if a wither method is not explicitly defined.
 *
 * @see ImmutableEntity
 * @see Member
 */
@Slf4j
public class AnnotatedEntityHolder {
    private static final Map<Location, AnnotatedEntityHolder> cache = new ConcurrentHashMap<>();
    /**
     * Replay-local cache for wrapper reuse while event sourcing an aggregate.
     * <p>
     * This optimization assumes the aggregate forms a tree: the same child object instance may only occur once in the
     * aggregate graph during replay. Re-encountering the same raw child instance under a different parent would make
     * the cached wrapper ambiguous, because replay updates the wrapper's parent pointer as it walks back up the tree.
     */
    private static final ThreadLocal<Map<AnnotatedEntityHolder, IdentityHashMap<Object, ImmutableEntity<?>>>>
            loadingEntityCache = ThreadLocal.withInitial(IdentityHashMap::new);
    private static final ThreadLocal<Map<AnnotatedEntityHolder, IdentityHashMap<Object, Collection<String>>>>
            loadingRouteValuesCache = ThreadLocal.withInitial(IdentityHashMap::new);
    private static final Pattern getterPattern = Pattern.compile("(get|is)([A-Z].*)");

    private final AccessibleObject location;
    private final BiFunction<Object, Object, Object> wither;
    private final BiFunction<Object, Object, Object> modelWither;
    private final Class<?> holderType;
    private final boolean collectionHolder;
    private final boolean mapHolder;
    private final Function<Object, Id> idProvider;
    private final Class<?> entityType;

    private final EntityHelper entityHelper;
    private final Serializer serializer;

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Getter(lazy = true)
    private final ImmutableEntity<?> emptyEntity = ImmutableEntity.builder()
            .type((Class) entityType)
            .entityHelper(entityHelper)
            .serializer(serializer)
            .holder(this)
            .idProperty(idProvider.apply(entityType).property())
            .build();

    /**
     * Retrieves or creates a cached {@code AnnotatedEntityHolder} at the given member location.
     *
     * @param ownerType    the class that owns the annotated member
     * @param location     the accessible field or method annotated with @Member
     * @param entityHelper the helper used to apply/validate/apply logic to nested entities
     * @param serializer   the serializer used for cloning values during updates
     * @return a cached or new instance of {@code AnnotatedEntityHolder}
     */
    public static AnnotatedEntityHolder getEntityHolder(Class<?> ownerType, AccessibleObject location,
                                                        EntityHelper entityHelper, Serializer serializer) {
        return cache.computeIfAbsent(new Location(ownerType, location), ignored ->
                new AnnotatedEntityHolder(ownerType, location, entityHelper, serializer));
    }

    /** Types that inherit a member from the same class each have their own way to update it. */
    private record Location(Class<?> ownerType, AccessibleObject member) {
    }

    /**
     * Copies the current thread's loading-entity cache, including its identity-keyed inner maps, for later
     * restoration.
     */
    public static Map<?, ?> snapshotLoadingEntityCache() {
        Map<AnnotatedEntityHolder, IdentityHashMap<Object, ImmutableEntity<?>>> snapshot = new IdentityHashMap<>();
        loadingEntityCache.get().forEach((holder, entities) -> snapshot.put(holder, new IdentityHashMap<>(entities)));
        return snapshot;
    }

    /**
     * Replaces the current thread's loading-entity cache from a snapshot obtained through {@link
     * #snapshotLoadingEntityCache()}.
     */
    @SuppressWarnings("unchecked")
    public static void restoreLoadingEntityCache(Map<?, ?> snapshot) {
        Map<AnnotatedEntityHolder, IdentityHashMap<Object, ImmutableEntity<?>>> target = loadingEntityCache.get();
        target.clear();
        ((Map<AnnotatedEntityHolder, IdentityHashMap<Object, ImmutableEntity<?>>>) snapshot)
                .forEach((holder, entities) -> target.put(holder, new IdentityHashMap<>(entities)));
    }

    /**
     * Clears the current thread's loading-entity cache.
     */
    public static void clearLoadingEntityCache() {
        loadingEntityCache.get().clear();
    }

    /**
     * Copies the current thread's loading-route-value cache and its identity-keyed inner maps for later
     * restoration.
     */
    public static Map<?, ?> snapshotLoadingRouteValuesCache() {
        Map<AnnotatedEntityHolder, IdentityHashMap<Object, Collection<String>>> snapshot = new IdentityHashMap<>();
        loadingRouteValuesCache.get().forEach((holder, routes) -> snapshot.put(holder, new IdentityHashMap<>(routes)));
        return snapshot;
    }

    /**
     * Replaces the current thread's loading-route-value cache from a snapshot obtained through {@link
     * #snapshotLoadingRouteValuesCache()}.
     */
    @SuppressWarnings("unchecked")
    public static void restoreLoadingRouteValuesCache(Map<?, ?> snapshot) {
        Map<AnnotatedEntityHolder, IdentityHashMap<Object, Collection<String>>> target = loadingRouteValuesCache.get();
        target.clear();
        ((Map<AnnotatedEntityHolder, IdentityHashMap<Object, Collection<String>>>) snapshot)
                .forEach((holder, routes) -> target.put(holder, new IdentityHashMap<>(routes)));
    }

    /**
     * Clears the current thread's loading-route-value cache.
     */
    public static void clearLoadingRouteValuesCache() {
        loadingRouteValuesCache.get().clear();
    }

    private AnnotatedEntityHolder(Class<?> ownerType, AccessibleObject location,
                                  EntityHelper entityHelper, Serializer serializer) {
        this.entityHelper = entityHelper;
        this.serializer = serializer;
        this.location = location;
        this.holderType = ReflectionUtils.getPropertyType(location);
        this.collectionHolder = Collection.class.isAssignableFrom(holderType);
        this.mapHolder = Map.class.isAssignableFrom(holderType);
        this.entityType = getCollectionElementType(location).orElse(holderType);
        Member member = ReflectionUtils.getAnnotation(location, Member.class).orElseThrow();
        String pathToId = member.idProperty();
        this.idProvider = pathToId.isBlank() ?
                v -> (v == null ? Optional.<MemberInvoker>empty()
                                : ReflectionUtils.getAnnotatedPropertyInvoker(v.getClass(), EntityId.class)).map(
                                p -> new Id(p.invoke(v), p.getMember().getName()))
                        .orElseGet(() -> {
                            if (ifClass(v) instanceof Class<?> c) {
                                return new Id(null, getAnnotatedProperty(c, EntityId.class)
                                        .map(ReflectionUtils::getName).orElse(null));
                            }
                            return new Id(null, null);
                        }) :
                v -> new Id(readProperty(pathToId, v).orElse(null), pathToId);
        this.wither = computeWither(ownerType, location, serializer, member, false);
        this.modelWither = computeWither(ownerType, location, serializer, member, true);
    }

    /**
     * Refuses a Model, or an owner inside it, with a member that can only be replaced with a setter. A Model is
     * immutable: its member is replaced in a copy, while a setter would change a value that can be cached.
     */
    static void requireWithers(Class<?> ownerType) {
        for (AccessibleObject location : getAnnotatedProperties(ownerType, Member.class)) {
            Member member = ReflectionUtils.getAnnotation(location, Member.class).orElseThrow();
            onlySetter(ownerType, location, member).ifPresent(setter -> { throw changesModel(location, setter); });
        }
    }

    private static Optional<Method> onlySetter(Class<?> ownerType, AccessibleObject location, Member member) {
        String propertyName = propertyName(location);
        List<Method> methods = updateMethods(ownerType, location, member)
                .filter(method -> ReflectionUtils.getAnnotation(method, AssertLegal.class).isEmpty()).toList();
        return methods.stream().anyMatch(method -> !isVoid(method))
               || computeRecordWither(ownerType, propertyName).isPresent()
               || computeCopyMethodWither(ownerType, propertyName, true).isPresent() ? Optional.empty()
                : methods.stream().filter(method -> !member.wither().isBlank() || isSetter(ownerType, method, propertyName))
                        .findFirst();
    }

    /** If the member has its own field, another method with this parameter only looks like a setter. */
    private static boolean isSetter(Class<?> ownerType, Method method, String propertyName) {
        String name = sourceName(method);
        return ReflectionUtils.getField(ownerType, propertyName)
                .filter(field -> field.getType().equals(method.getParameterTypes()[0]))
                .map(field -> !Modifier.isFinal(field.getModifiers())
                              && (name.equals("set" + capitalize(propertyName)) || name.equals(propertyName)))
                .orElse(name.startsWith("set") || name.equals(propertyName));
    }

    private static IllegalStateException changesModel(AccessibleObject location, Method method) {
        return new IllegalStateException(
                ("@Member %s can only be updated with %s, which changes its own object. A Model must be immutable: use a "
                 + "record, or a Kotlin data class with its properties in the constructor, or add a method that returns "
                 + "a changed copy, such as with%s(...).")
                        .formatted(location, method, capitalize(propertyName(location))));
    }

    private static boolean isVoid(Method method) { return method.getReturnType().equals(void.class); }

    private static String propertyName(AccessibleObject location) {
        return decapitalize(Optional.of(getName(location)).map(name -> Optional.of(
                        getterPattern.matcher(name)).map(matcher -> matcher.matches() ? matcher.group(2) : name)
                .orElse(name)).orElseThrow());
    }

    private static Stream<Method> updateMethods(Class<?> ownerType, AccessibleObject location, Member member) {
        String propertyName = propertyName(location);
        Class<?>[] witherParams = new Class<?>[]{ReflectionUtils.getPropertyType(location)};
        Stream<Method> candidates = ReflectionUtils.getAllMethods(ownerType).stream().filter(
                m -> m.getReturnType().isAssignableFrom(ownerType) || isVoid(m));
        return member.wither().isBlank() ?
                candidates.filter(m -> Arrays.equals(witherParams, m.getParameterTypes())
                                       && m.getName().toLowerCase().contains(propertyName.toLowerCase())) :
                candidates.filter(m -> Objects.equals(member.wither(), m.getName()));
    }

    /**
     * Returns how the owner gets another value for this member. Because a Model is immutable, that is a changed copy.
     */
    private static BiFunction<Object, Object, Object> computeWither(
            Class<?> ownerType, AccessibleObject location, Serializer serializer, Member member, boolean ofModel) {
        Optional<Method> setter = ofModel ? onlySetter(ownerType, location, member) : Optional.empty();
        if (setter.isPresent()) {
            // Only the value tells the type of an owner that is declared as an interface or open class.
            return (o, h) -> { throw changesModel(location, setter.get()); };
        }
        String propertyName = propertyName(location);
        Optional<Field> field = ReflectionUtils.getField(ownerType, propertyName);
        return updateMethods(ownerType, location, member)
                .filter(m -> !ofModel || !isVoid(m))
                // In a Model a method that is not named like a setter is most likely to return a copy.
                .min(Comparator.comparing(m -> ofModel && m.getName().startsWith("set")))
                .map(ReflectionUtils::ensureAccessible)
                .<BiFunction<Object, Object, Object>>map(m -> ofModel ? modelWither(ownerType, location, m)
                        : (o, h) -> call(() -> m.invoke(o, h)))
                .or(() -> computeRecordWither(ownerType, propertyName))
                .or(() -> computeCopyMethodWither(ownerType, propertyName, ofModel))
                .orElseGet(() -> {
                    AtomicBoolean warningIssued = new AtomicBoolean();
                    MemberInvoker invoker = field.map(DefaultMemberInvoker::asInvoker).orElse(null);
                    Function<Object, Object> ownerCloner = computeOwnerCloner(ownerType, serializer);
                    return (o, h) -> {
                        // Events that were stored before stay readable.
                        boolean refuse = ofModel && !Entity.isLoading();
                        if (warningIssued.get() && !refuse) {
                            return o;
                        }
                        if (invoker == null) {
                            if (refuse) { throw notUpdatable(location, ownerType, propertyName, null); }
                            if (warningIssued.compareAndSet(false, true)) {
                                log.warn("No update function found for @Member {}. {}",
                                         location, updateFunctionAdvice(ownerType, propertyName, ofModel));
                            }
                        } else {
                            try {
                                o = ownerCloner.apply(o);
                                invoker.invoke(o, h);
                            } catch (Exception e) {
                                if (refuse) { throw notUpdatable(location, ownerType, propertyName, e); }
                                if (warningIssued.compareAndSet(false, true)) {
                                    log.warn("Not able to update @Member {}. {}", location,
                                             updateFunctionAdvice(ownerType, propertyName, ofModel), e);
                                }
                            }
                        }
                        return o;
                    };
                });
    }

    /**
     * Invokes a method that must return a changed copy of a Model or one of its members. If it changes its own object
     * instead, the update is refused and the object gets its previous values back.
     */
    private static BiFunction<Object, Object, Object> modelWither(
            Class<?> ownerType, AccessibleObject location, Method method) {
        List<Field> changeable = ReflectionUtils.getTypeMetadata(ownerType).fields().stream()
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !Modifier.isFinal(field.getModifiers()))
                .map(ReflectionUtils::ensureAccessible).toList();
        int member = changeable.stream().map(Field::getName).toList().indexOf(propertyName(location));
        return (owner, holder) -> {
            boolean changes = !Objects.equals(getValue(location, owner), holder);
            Object[] values = changeable.stream().map(field -> getValue(field, owner)).toArray();
            Object result = null;
            try {
                result = call(() -> method.invoke(owner, holder));
            } finally {
                if (member >= 0 && getValue(changeable.get(member), owner) != values[member]
                    || changes && result == owner && Objects.equals(getValue(location, owner), holder)) {
                    for (int i = 0; i < values.length; i++) {
                        ReflectionUtils.setField(changeable.get(i), owner, values[i]);
                    }
                    throw changesModel(location, method);
                }
            }
            return result;
        };
    }

    private static Optional<BiFunction<Object, Object, Object>> computeCopyMethodWither(
            Class<?> ownerType, String propertyName, boolean ofModel) {
        List<Field> fields = Arrays.stream(ownerType.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .filter(field -> !field.isSynthetic())
                .map(ReflectionUtils::ensureAccessible)
                .toList();
        int memberIndex = -1;
        for (int i = 0; i < fields.size(); i++) {
            if (Objects.equals(fields.get(i).getName(), propertyName)) {
                memberIndex = i;
                break;
            }
        }
        if (memberIndex < 0) {
            return Optional.empty();
        }
        int updateIndex = memberIndex;
        return Stream.concat(ReflectionUtils.getAllMethods(ownerType).stream(),
                             ofModel ? Arrays.stream(ownerType.getDeclaredMethods()) : Stream.empty())
                .filter(method -> !method.isSynthetic()
                                  && "copy".equals(ofModel ? sourceName(method) : method.getName()))
                .filter(method -> ownerType.isAssignableFrom(method.getReturnType()))
                .filter(method -> method.getParameterCount() > updateIndex && matchesCopyParameters(method, fields, ofModel))
                .findFirst()
                .map(ReflectionUtils::ensureAccessible)
                .map(method -> (owner, holder) -> call(() -> {
                    Object[] args = new Object[method.getParameterCount()];
                    for (int i = 0; i < args.length; i++) {
                        args[i] = i == updateIndex ? holder : fields.get(i).get(owner);
                    }
                    return method.invoke(owner, args);
                }));
    }

    private static boolean matchesCopyParameters(Method method, List<Field> fields, boolean ofModel) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        if (parameterTypes.length != fields.size() && !(ofModel && copiesDataClass(method, fields))) {
            return false;
        }
        for (int i = 0; i < parameterTypes.length; i++) {
            Class<?> fieldType = fields.get(i).getType();
            Class<?> parameterType = parameterTypes[i];
            if (fieldType.isPrimitive() || parameterType.isPrimitive()) {
                if (!fieldType.equals(parameterType)) {
                    return false;
                }
            } else if (!parameterType.isAssignableFrom(fieldType) && !fieldType.isAssignableFrom(parameterType)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether this is the generated {@code copy} of a Kotlin data class with only {@code by lazy} properties in its body.
     * Those follow from the properties in the constructor, which are the only ones that are copied.
     */
    private static boolean copiesDataClass(Method method, List<Field> fields) {
        int copied = method.getParameterCount();
        Set<String> methods = Arrays.stream(method.getDeclaringClass().getDeclaredMethods())
                .map(AnnotatedEntityHolder::sourceName).collect(Collectors.toSet());
        return copied < fields.size() && methods.contains("component" + copied) && !methods.contains("component" + (copied + 1))
               && fields.stream().skip(copied).allMatch(field -> field.getType().getName().equals("kotlin.Lazy"));
    }

    /** Kotlin extends the name of a method that is internal, or that has the value of an inline class as parameter. */
    private static String sourceName(Method method) {
        return method.getName().split("[-$]", 2)[0];
    }

    private static Optional<BiFunction<Object, Object, Object>> computeRecordWither(Class<?> ownerType,
                                                                                    String propertyName) {
        if (!ownerType.isRecord()) {
            return Optional.empty();
        }
        RecordComponent[] components = ownerType.getRecordComponents();
        int memberIndex = -1;
        Class<?>[] constructorTypes = new Class<?>[components.length];
        Method[] accessors = new Method[components.length];
        for (int i = 0; i < components.length; i++) {
            constructorTypes[i] = components[i].getType();
            accessors[i] = ReflectionUtils.ensureAccessible(components[i].getAccessor());
            if (Objects.equals(components[i].getName(), propertyName)) {
                memberIndex = i;
            }
        }
        if (memberIndex < 0) {
            return Optional.empty();
        }
        int updateIndex = memberIndex;
        return call(() -> {
            var constructor = ReflectionUtils.ensureAccessible(ownerType.getDeclaredConstructor(constructorTypes));
            return Optional.<BiFunction<Object, Object, Object>>of((owner, holder) -> call(() -> {
                Object[] args = new Object[components.length];
                for (int i = 0; i < components.length; i++) {
                    args[i] = i == updateIndex ? holder : accessors[i].invoke(owner);
                }
                return constructor.newInstance(args);
            }));
        });
    }

    private static Function<Object, Object> computeOwnerCloner(Class<?> ownerType, Serializer serializer) {
        try {
            var constructor = ReflectionUtils.ensureAccessible(ownerType.getDeclaredConstructor());
            return owner -> copyFields(owner, call(constructor::newInstance));
        } catch (Exception ignored) {
            return serializer::clone;
        }
    }


    private static IllegalStateException notUpdatable(
            AccessibleObject location, Class<?> ownerType, String propertyName, Exception cause) {
        return new IllegalStateException("Not able to update @Member %s of %s. %s".formatted(
                location, ownerType.getSimpleName(), updateFunctionAdvice(ownerType, propertyName, true)), cause);
    }

    private static String updateFunctionAdvice(Class<?> ownerType, String propertyName, boolean ofModel) {
        if (ownerType.isRecord()) {
            return "Record component '%s' could not be updated through the canonical constructor. Add an explicit wither such as with%s(...) or @Member(wither = \"...\")."
                    .formatted(propertyName,
                               capitalize(propertyName));
        }
        return ofModel ? "Please add a wither method." : "Please add a wither or setter method.";
    }

    /**
     * Returns the set of {@link ImmutableEntity} instances that are defined at the member location within the specified
     * parent entity. This includes actual members and an "empty" fallback entity used for creating new entities or
     * assertions to carry out before an entity is created.
     *
     * @param parent the parent entity instance
     * @return a stream of nested {@link ImmutableEntity} instances
     */
    public List<? extends ImmutableEntity<?>> getEntities(Entity<?> parent) {
        if (parent.get() == null) {
            return List.of();
        }
        Object holderValue = getValue(location, parent.get(), false);
        ImmutableEntity<?> emptyEntity = getEmptyEntity().toBuilder().parent(parent).build();
        if (holderValue == null) {
            return List.of(emptyEntity);
        }
        if (collectionHolder) {
            Collection<?> collection = (Collection<?>) holderValue;
            List<ImmutableEntity<?>> result = new ArrayList<>(collection.size() + 1);
            for (Object value : collection) {
                ImmutableEntity<?> entity = createEntity(value, idProvider, parent);
                if (entity != null) {
                    result.add(entity);
                }
            }
            result.add(emptyEntity);
            return result;
        }
        if (mapHolder) {
            Map<?, ?> map = (Map<?, ?>) holderValue;
            List<ImmutableEntity<?>> result = new ArrayList<>(map.size() + 1);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                ImmutableEntity<?> entity = createEntity(
                        entry.getValue(), v -> new Id(entry.getKey(), idProvider.apply(v).property()), parent);
                if (entity != null) {
                    result.add(entity);
                }
            }
            result.add(emptyEntity);
            return result;
        }
        ImmutableEntity<?> entity = createEntity(holderValue, idProvider, parent);
        return entity == null ? List.of(emptyEntity) : List.of(entity, emptyEntity);
    }

    /**
     * Finds the first entity in this holder matching the routing value, or returns null when the parent value,
     * holder value, or matching entity is absent. The parent entity itself must be non-null.
     */
    public ImmutableEntity<?> getEntityByRoute(Entity<?> parent, String routeValue) {
        if (parent.get() == null) {
            return null;
        }
        Object holderValue = getValue(location, parent.get(), false);
        if (holderValue == null) {
            return null;
        }
        if (collectionHolder) {
            for (Object value : (Collection<?>) holderValue) {
                ImmutableEntity<?> entity = getEntityByRoute(value, idProvider, parent, routeValue);
                if (entity != null) {
                    return entity;
                }
            }
            return null;
        }
        if (mapHolder) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) holderValue).entrySet()) {
                ImmutableEntity<?> entity = getEntityByRoute(
                        entry.getValue(), v -> new Id(entry.getKey(), idProvider.apply(v).property()), parent, routeValue);
                if (entity != null) {
                    return entity;
                }
            }
            return null;
        }
        return getEntityByRoute(holderValue, idProvider, parent, routeValue);
    }

    private ImmutableEntity<?> getEntityByRoute(Object member, Function<Object, Id> idProvider,
                                                Entity<?> parent, String routeValue) {
        if (member == null) {
            return null;
        }
        for (String candidate : routeValues(member, idProvider)) {
            if (routeValue.equals(candidate)) {
                return createEntity(member, idProvider, parent);
            }
        }
        return null;
    }

    private Collection<String> routeValues(Object member, Function<Object, Id> idProvider) {
        if (member == null) {
            return List.of();
        }
        if (Entity.isLoading() && !mapHolder) {
            IdentityHashMap<Object, Collection<String>> cache = loadingRouteValuesCache.get()
                    .computeIfAbsent(this, ignored -> new IdentityHashMap<>());
            Collection<String> cached = cache.get(member);
            if (cached != null) {
                return cached;
            }
            Collection<String> computed = computeRouteValues(member, idProvider);
            cache.put(member, computed);
            return computed;
        }
        return computeRouteValues(member, idProvider);
    }

    private Collection<String> computeRouteValues(Object member, Function<Object, Id> idProvider) {
        List<String> results = new ArrayList<>(4);
        Id id = idProvider.apply(member);
        if (id.value() != null) {
            addRouteValue(results, id.value().toString());
        }
        for (AccessibleObject aliasLocation : getAnnotatedProperties(member.getClass(), Alias.class)) {
            Object aliasValue = getValue(aliasLocation, member, false);
            if (aliasValue == null) {
                continue;
            }
            getAnnotationAs(aliasLocation, Alias.class, Alias.class).ifPresent(alias -> {
                if (aliasValue instanceof Collection<?> collection) {
                    for (Object item : collection) {
                        if (item != null) {
                            addRouteValue(results, alias.prefix() + item + alias.postfix());
                        }
                    }
                } else {
                    addRouteValue(results, alias.prefix() + aliasValue + alias.postfix());
                }
            });
        }
        return List.copyOf(results);
    }

    private static void addRouteValue(List<String> results, String candidate) {
        if (!results.contains(candidate)) {
            results.add(candidate);
        }
    }

    @SuppressWarnings({"unchecked"})
    private ImmutableEntity<?> createEntity(Object member, Function<Object, Id> idProvider,
                                            Entity<?> parent) {
        if (member == null) {
            return null;
        }
        if (Entity.isLoading()) {
            IdentityHashMap<Object, ImmutableEntity<?>> cache = loadingEntityCache.get()
                    .computeIfAbsent(this, ignored -> new IdentityHashMap<>());
            ImmutableEntity<?> cached = cache.get(member);
            if (cached != null) {
                return cached.replayParent(parent);
            }
            ImmutableEntity<?> created = createNewEntity(member, idProvider, parent);
            cache.put(member, created);
            return created;
        }
        return createNewEntity(member, idProvider, parent);
    }

    @SuppressWarnings({"unchecked"})
    private ImmutableEntity<?> createNewEntity(Object member, Function<Object, Id> idProvider,
                                               Entity<?> parent) {
        Id id = idProvider.apply(member);
        return ImmutableEntity.builder().id(id.value()).type((Class<Object>) member.getClass())
                .value(member).idProperty(id.property()).parent(parent).holder(this)
                .entityHelper(entityHelper).serializer(serializer).build();
    }

    /**
     * Updates the parent object with the new state of a child entity. Uses a wither method if available; otherwise
     * attempts a reflective update through cloning and direct field access. If the entity has been removed (value has
     * become {@code null}), the entity is removed from the owner object if possible.
     * <p>
     * Note that this method typically returns a new clone of the owner object containing the updated child entity
     * value.
     *
     * @param owner  the parent object containing the member field
     * @param before the old entity (before update)
     * @param after  the new entity (after update)
     * @return a new updated parent object, or the original if mutation fails
     */
    @SneakyThrows
    public Object updateOwner(Object owner, Entity<?> before, Entity<?> after) {
        return updateOwner(owner, List.of(new EntityUpdate(before, after)));
    }

    /**
     * Updates the parent object with multiple child entity changes for the same holder in one pass. Collection and map
     * holders are cloned once, all updates are applied in order, and the owner wither is invoked once.
     *
     * @param owner   the parent object containing the member field
     * @param updates ordered entity updates to apply to this holder
     * @return a new updated parent object, or the original if mutation fails
     */
    @SneakyThrows
    @SuppressWarnings("unchecked")
    public Object updateOwner(Object owner, Collection<EntityUpdate> updates) {
        List<EntityUpdate> updateList = updates instanceof List<?> ? (List<EntityUpdate>) updates
                : new ArrayList<>(updates);
        if (updateList.isEmpty()) {
            return owner;
        }
        Object holder = ReflectionUtils.getValue(location, owner);
        if (collectionHolder) {
            Collection<Object> collection = serializer.clone(holder);
            if (collection == null) {
                collection = new ArrayList<>();
            }
            if (collection instanceof List<?>) {
                List<Object> list = (List<Object>) collection;
                for (EntityUpdate update : updateList) {
                    int index = indexOf(list, update);
                    if (index < 0) {
                        if (update.after().get() != null) {
                            list.add(update.after().get());
                        }
                    } else if (update.after().get() == null) {
                        list.remove(index);
                    } else {
                        list.set(index, update.after().get());
                    }
                }
                holder = list;
            } else {
                for (EntityUpdate update : updateList) {
                    if (!collection.remove(update.before().get()) && update.before().id() != null) {
                        removeEntityId(collection, update.before().id());
                    }
                    if (update.after().get() != null) {
                        Object id = Optional.ofNullable(update.after().id()).orElse(update.before().id());
                        if (id != null) {
                            removeEntityId(collection, id);
                        }
                        collection.add(update.after().get());
                    }
                }
                holder = collection;
            }
        } else if (mapHolder) {
            Map<Object, Object> map = serializer.clone(holder);
            if (map == null) {
                map = new LinkedHashMap<>();
            }
            for (EntityUpdate update : updateList) {
                Object previousId = update.before().id();
                if (update.after().get() == null) {
                    Object id = Optional.ofNullable(update.after().id()).orElse(previousId);
                    map.remove(id);
                } else {
                    Object id = Optional.ofNullable(update.after().id())
                            .orElseGet(() -> idProvider.apply(update.after().get()).value());
                    if (id == null) {
                        throw new IllegalStateException(
                                "Cannot add @Member map value without a member id. Add @EntityId to the member type "
                                + "or configure @Member(idProperty = \"...\") on " + location + ".");
                    }
                    if (previousId != null && !Objects.equals(previousId, id)) {
                        map.remove(previousId);
                    }
                    map.put(id, update.after().get());
                }
            }
            holder = map;
        } else {
            holder = updateList.getLast().after().get();
        }
        Object result = (updateList.getLast().before().root() instanceof ModelRoot<?> ? modelWither : wither)
                .apply(owner, holder);
        return result == null ? owner : result;
    }

    private int indexOf(List<Object> list, EntityUpdate update) {
        Object before = update.before().get();
        int index = before == null ? -1 : list.indexOf(before);
        if (index < 0) {
            Object id = update.after().get() == null
                    ? update.before().id() : Optional.ofNullable(update.after().id()).orElse(update.before().id());
            if (id != null) {
                index = indexOfEntityId(list, id);
            }
        }
        return index;
    }

    private int indexOfEntityId(List<Object> list, Object id) {
        for (int i = 0; i < list.size(); i++) {
            Object candidate = list.get(i);
            if (candidate != null && Objects.equals(idProvider.apply(candidate).value(), id)) {
                return i;
            }
        }
        return -1;
    }

    private void removeEntityId(Collection<Object> collection, Object id) {
        collection.removeIf(candidate -> candidate != null && Objects.equals(idProvider.apply(candidate).value(), id));
    }

    /**
     * A single child entity replacement within an {@link AnnotatedEntityHolder}.
     */
    public record EntityUpdate(Entity<?> before, Entity<?> after) {
    }

    @Value
    @Accessors(fluent = true)
    private static class Id {
        Object value;
        String property;
    }

}
