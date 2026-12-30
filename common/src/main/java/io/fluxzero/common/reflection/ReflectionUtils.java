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

package io.fluxzero.common.reflection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NumericNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.Leaf;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.serialization.DefaultTypeRegistry;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.serialization.TypeRegistry;
import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.Value;

import java.beans.PropertyDescriptor;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.capitalize;
import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.reflection.DefaultMemberInvoker.asInvoker;
import static java.beans.Introspector.getBeanInfo;
import static java.lang.Integer.compare;
import static java.lang.String.format;
import static java.util.Arrays.stream;
import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

/**
 * Utility class for high-performance reflection-based operations across the Fluxzero Runtime.
 *
 * <p><strong>This class is intended for internal use only.</strong> It provides a wide range of methods for accessing
 * and manipulating object members via reflection, including:
 *
 * <ul>
 *   <li>Resolving annotated fields and methods (with support for meta-annotations)</li>
 *   <li>Accessing nested property paths via getters and setters (e.g., {@code "user/address/street"})</li>
 *   <li>Efficient member access using {@link DefaultMemberInvoker}, which leverages {@code LambdaMetafactory} for
 *       near-native invocation performance</li>
 *   <li>Generic type resolution, including collection element types and supertype inference</li>
 *   <li>Annotation hierarchy traversal and support for Kotlin nullability reflection (if available)</li>
 *   <li>Utilities for determining override relationships, class hierarchies, and bean property metadata</li>
 *   <li>Robust handling of {@link Class} loading and safe access to field/method/property values</li>
 * </ul>
 *
 * <h2>Performance Considerations</h2>
 * This class uses extensive caching and memoization to avoid redundant reflective operations at runtime. All public
 * methods are safe to use in high-performance contexts such as annotation scanning, handler dispatching, and JSON
 * schema validation.
 *
 * <h2>Modular Use</h2>
 * If Fluxzero adopts JPMS (Project Jigsaw) in the future, this utility would likely be placed in an internal module
 * and <strong>not exported</strong> to consumers, to preserve encapsulation and forward compatibility.
 *
 * @see MemberInvoker
 * @see DefaultMemberInvoker
 * @see JsonUtils
 * @see TypeRegistry
 */
public class ReflectionUtils {
    private static final int ACCESS_MODIFIERS = Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE;
    private static final List<Integer> ACCESS_ORDER = List.of(Modifier.PRIVATE, 0, Modifier.PROTECTED, Modifier.PUBLIC);
    private static final Map<Class<?>, Class<?>> primitiveWrappers = Map.of(
            boolean.class, Boolean.class,
            byte.class, Byte.class,
            char.class, Character.class,
            short.class, Short.class,
            int.class, Integer.class,
            long.class, Long.class,
            float.class, Float.class,
            double.class, Double.class,
            void.class, Void.class);
    private static final Map<Class<?>, Class<?>> wrapperPrimitives = primitiveWrappers.entrySet().stream()
            .collect(toMap(Map.Entry::getValue, Map.Entry::getKey));

    private static final ClassValue<TypeMetadata> typeMetadataCache = new ClassValue<>() {
        @Override
        protected TypeMetadata computeValue(Class<?> type) {
            return new TypeMetadata(type);
        }
    };
    private static final Function<String, Optional<Class<?>>> classForFqnCache
            = memoize(ReflectionUtils::computeClassForFqn);
    private static final Supplier<TypeRegistry> typeRegistrySupplier = memoize(() -> new DefaultTypeRegistry());
    private static final Supplier<List<Class<?>>> registeredTypesSupplier = memoize(() ->
            typeRegistrySupplier.get().getTypeNames().stream()
                    .map(classForFqnCache)
                    .flatMap(Optional::stream)
                    .toList());
    private static final ConcurrentHashMap<String, ClassLookup> classForNameCache = new ConcurrentHashMap<>();
    private static final Set<String> missingPackageInfoNames = ConcurrentHashMap.newKeySet();
    private static final BiFunction<Package, Boolean, Collection<? extends Annotation>> packageAnnotationsCache =
            memoize(ReflectionUtils::computePackageAnnotations);
    private static final Function<Parameter, Boolean> isNullableCache = memoize(
            parameter -> getParameterOverrideHierarchy(parameter).anyMatch(p -> {
                // Java declarations have no Kotlin nullability metadata. Resolving them through kotlin-reflect
                // needlessly initializes its compiler infrastructure on the first ordinary Java invocation.
                if (getAnnotations(p.getDeclaringExecutable().getDeclaringClass()).stream()
                        .anyMatch(a -> a.annotationType().getName().equals("kotlin.Metadata"))
                    && isKotlinReflectionSupported()) {
                    var kotlinParameter = KotlinReflectionUtils.asKotlinParameter(p);
                    if (kotlinParameter != null && kotlinParameter.getType().isMarkedNullable()) {
                        return true;
                    }
                }
                return isNullableAnnotationPresent(p);
            })
    );

    @Getter
    private static final Comparator<Class<?>> classSpecificityComparator = (o1, o2)
            -> Objects.equals(o1, o2) ? 0
            : o1 == null ? 1 : o2 == null ? -1
            : o1.isAssignableFrom(o2) ? 1
            : o2.isAssignableFrom(o1) ? -1
            : o1.isInterface() && !o2.isInterface() ? 1
            : !o1.isInterface() && o2.isInterface() ? -1
            : specificity(o2) - specificity(o1);

    static int specificity(Class<?> type) {
        int depth = 0;
        Class<?> t = type;
        if (type.isInterface()) {
            while (t.getInterfaces().length > 0) {
                depth++;
                t = t.getInterfaces()[0];
            }
        } else {
            while (t != null) {
                depth++;
                t = t.getSuperclass();
            }
        }
        return depth;
    }


    /**
     * Returns the method followed by the superclass and interface methods it overrides, without duplicates.
     */
    public static Stream<Method> getMethodOverrideHierarchy(Method method) {
        LinkedHashSet<Method> result = new LinkedHashSet<>();
        result.add(method);
        for (Class<?> current = method.getDeclaringClass().getSuperclass(); current != null;
             current = current.getSuperclass()) {
            addOverriddenMethods(method, current, result);
        }
        getAllInterfaces(method.getDeclaringClass()).forEach(type -> addOverriddenMethods(method, type, result));
        return result.stream();
    }

    /**
     * Returns the parameter at the same position throughout its method's override hierarchy, or just the supplied
     * constructor parameter.
     */
    public static Stream<Parameter> getParameterOverrideHierarchy(Parameter parameter) {
        if (parameter.getDeclaringExecutable() instanceof Method method) {
            Parameter[] parameters = method.getParameters();
            for (int i = 0; i < parameters.length; i++) {
                if (parameters[i].equals(parameter)) {
                    int index = i;
                    return getMethodOverrideHierarchy(method).map(m -> m.getParameters()[index]);
                }
            }
        }
        return Stream.of(parameter);
    }

    private static void addOverriddenMethods(Method method, Class<?> type, Set<Method> result) {
        Arrays.stream(type.getDeclaredMethods())
                .filter(candidate -> !candidate.isBridge() && !candidate.isSynthetic())
                .filter(candidate -> candidate.getName().equals(method.getName()))
                .filter(candidate -> candidate.getParameterCount() == method.getParameterCount())
                .filter(candidate -> overrides(method, candidate))
                .filter(candidate -> hasOverrideParameters(method, candidate))
                .forEach(result::add);
    }

    private static boolean hasOverrideParameters(Method method, Method candidate) {
        Type[] genericParameterTypes = candidate.getGenericParameterTypes();
        Class<?>[] parameterTypes = method.getParameterTypes();
        for (int i = 0; i < parameterTypes.length; i++) {
            Type resolved = GenericTypeResolver.resolve(genericParameterTypes[i], method.getDeclaringClass(),
                                                        candidate.getDeclaringClass());
            if (!parameterTypes[i].equals(rawClass(resolved))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns whether the optional Kotlin reflection implementation is available on the classpath.
     */
    public static boolean isKotlinReflectionSupported() {
        return ReflectionUtils.classExists("kotlin.reflect.full.KClasses");
    }

    /**
     * Whether a no-argument method is a compiler-generated Kotlin data-class component accessor.
     * These duplicate constructor properties and should not be inferred as additional domain properties.
     * Handwritten component methods and ordinary Java methods are not excluded.
     */
    public static boolean isKotlinDataClassComponent(Method method) {
        return method.getName().startsWith("component") && method.getParameterCount() == 0
               && isKotlinReflectionSupported() && KotlinReflectionUtils.isDataClassComponent(method);
    }

    /**
     * Determines and returns the {@link Class} of the provided object if it is either
     * an instance of {@link Class} or a Kotlin class that can be converted using Kotlin reflection utilities.
     * If the object does not satisfy these conditions or Kotlin reflection is not supported, returns {@code null}.
     *
     * @param value The object to check and convert to {@link Class}, if possible.
     * @return The {@link Class} of the provided object, or {@code null} if the object is not a class or cannot be converted.
     */
    public static Class<?> ifClass(Object value) {
        if (value instanceof Class<?> c) {
            return c;
        }
        if (isKotlinReflectionSupported()) {
            return KotlinReflectionUtils.convertIfKotlinClass(value);
        }
        return null;
    }

    /**
     * Returns whether the value represents a Java class or a supported Kotlin class literal.
     */
    public static boolean isClass(Object value) {
        return ifClass(value) != null;
    }

    /**
     * Returns the represented Java class for a class literal, or the runtime class of an ordinary object.
     */
    public static Class<?> asClass(@NonNull Object value) {
        return ifClass(value) instanceof Class<?> c ? c : value.getClass();
    }

    /**
     * Returns the shared, class-scoped structural metadata for the given type.
     */
    public static TypeMetadata getTypeMetadata(@NonNull Class<?> type) {
        return typeMetadataCache.get(type);
    }

    /**
     * Returns the cached methods discovered across the type hierarchy.
     */
    public static List<Method> getAllMethods(Class<?> type) {
        return getTypeMetadata(type).methods();
    }

    /**
     * Returns the default constructor declared by the supplied type, if present.
     */
    public static Optional<Constructor<?>> getDefaultConstructor(Class<?> type) {
        return getTypeMetadata(type).defaultConstructor();
    }

    /**
     * Returns all interfaces implemented by the supplied type, including interfaces inherited through superclasses and
     * parent interfaces.
     *
     * @param type the type to inspect, or {@code null}
     * @return interfaces in deterministic discovery order
     */
    public static List<Class<?>> getAllInterfaces(Class<?> type) {
        if (type == null) {
            return List.of();
        }
        LinkedHashSet<Class<?>> result = new LinkedHashSet<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            addInterfaces(current, result);
        }
        return List.copyOf(result);
    }

    private static void addInterfaces(Class<?> type, Set<Class<?>> result) {
        for (Class<?> interfaceType : type.getInterfaces()) {
            if (result.add(interfaceType)) {
                addInterfaces(interfaceType, result);
            }
        }
    }

    /**
     * Converts a primitive type to its wrapper class and leaves non-primitive types unchanged.
     *
     * @param type the type to box
     * @return the wrapper type for primitives, otherwise {@code type}
     */
    public static Class<?> box(Class<?> type) {
        return type.isPrimitive() ? primitiveWrappers.get(type) : type;
    }

    /**
     * Converts a primitive wrapper type to its primitive class and leaves other types unchanged.
     *
     * @param type the type to unbox
     * @return the primitive type for wrappers, otherwise {@code type}
     */
    public static Class<?> unbox(Class<?> type) {
        return wrapperPrimitives.getOrDefault(type, type);
    }

    /**
     * Resolves a reflective {@link Type} to the best raw {@link Class} representation available.
     *
     * @param type the reflective type to resolve
     * @return the raw class, or {@link Object} when no more specific class can be resolved
     */
    public static Class<?> rawClass(Type type) {
        return switch (type) {
            case Class<?> c -> c;
            case ParameterizedType p when p.getRawType() instanceof Class<?> c -> c;
            case GenericArrayType a -> Array.newInstance(rawClass(a.getGenericComponentType()), 0).getClass();
            case TypeVariable<?> ignored -> Object.class;
            case WildcardType w when w.getUpperBounds().length > 0 -> rawClass(w.getUpperBounds()[0]);
            default -> Object.class;
        };
    }

    /**
     * Returns the first discovered method with the given name; parameter types are not used to select an overload.
     */
    public static Optional<Method> getMethod(Class<?> type, String name) {
        return getTypeMetadata(type).method(name);
    }

    /*
       Adopted from https://stackoverflow.com/questions/28400408/what-is-the-new-way-of-getting-all-methods-of-a-class-including-inherited-defau
    */
    private static List<Method> computeAllMethods(Class<?> type) {
        Predicate<Method> include = m -> !m.getDeclaringClass().isHidden() && !m.isSynthetic() &&
                                         Character.isJavaIdentifierStart(m.getName().charAt(0))
                                         && m.getName().chars().skip(1).allMatch(Character::isJavaIdentifierPart);

        Set<Method> methods = new LinkedHashSet<>();
        Collections.addAll(methods, type.getMethods());
        methods.removeIf(include.negate());
        Stream.of(type.getDeclaredMethods()).filter(include).forEach(methods::add);

        final int access = Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE;

        Package p = type.getPackage();
        Map<Object, Set<Package>> types = new HashMap<>();
        final Set<Package> pkgIndependent = Collections.emptySet();
        for (Method m : methods) {
            int acc = m.getModifiers() & access;
            if (acc == Modifier.PRIVATE) {
                continue;
            }
            if (acc != 0) {
                types.put(methodKey(m), pkgIndependent);
            } else {
                types.computeIfAbsent(methodKey(m), x -> new HashSet<>()).add(p);
            }
        }
        include = include.and(m -> {
            int acc = m.getModifiers() & access;
            return acc != 0 ? acc == Modifier.PRIVATE
                              || types.putIfAbsent(methodKey(m), pkgIndependent) == null :
                    noPkgOverride(m, types, pkgIndependent);
        });
        for (type = type.getSuperclass(); type != null; type = type.getSuperclass()) {
            Stream.of(type.getDeclaredMethods()).filter(include).forEach(methods::add);
        }
        return new ArrayList<>(methods);
    }

    private static boolean noPkgOverride(
            Method m, Map<Object, Set<Package>> types, Set<Package> pkgIndependent) {
        Set<Package> pkg = types.computeIfAbsent(methodKey(m), key -> new HashSet<>());
        return pkg != pkgIndependent && pkg.add(m.getDeclaringClass().getPackage());
    }

    private static Object methodKey(Method m) {
        return Arrays.asList(m.getName(),
                             MethodType.methodType(m.getReturnType(), m.getParameterTypes()));
    }

    private static List<Field> computeAllFields(Class<?> type) {
        List<Field> result = new ArrayList<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            Collections.addAll(result, current.getDeclaredFields());
        }
        return result;
    }

    private static Optional<Constructor<?>> computeDefaultConstructor(Class<?> type) {
        try {
            return Optional.of(type.getDeclaredConstructor());
        } catch (NoSuchMethodException e) {
            return Optional.empty();
        }
    }

    /**
     * Returns annotated fields and readable methods, deduplicated by property name, including inherited and
     * meta-annotated properties.
     */
    public static List<? extends AccessibleObject> getAnnotatedProperties(Class<?> target,
                                                                          Class<? extends Annotation> annotation) {
        return getTypeMetadata(target).annotatedProperties(annotation);
    }

    /**
     * Returns the first matching annotated property on the target or represented class, or an empty optional for a
     * null target.
     */
    public static Optional<? extends AccessibleObject> getAnnotatedProperty(Object target,
                                                                            Class<? extends Annotation> annotation) {
        return target == null ? Optional.empty() : getAnnotatedProperty(asClass(target), annotation);
    }

    /**
     * Returns the first annotated property discovered for the type, or an empty optional when none matches.
     */
    public static Optional<? extends AccessibleObject> getAnnotatedProperty(Class<?> target,
                                                                            Class<? extends Annotation> annotation) {
        return getTypeMetadata(target).annotatedProperty(annotation);
    }

    /**
     * Returns a cached invoker for the first matching annotated property, with reflective access enabled.
     */
    public static Optional<MemberInvoker> getAnnotatedPropertyInvoker(
            Class<?> target, Class<? extends Annotation> annotation) {
        return getTypeMetadata(target).annotatedPropertyInvoker(annotation);
    }

    /**
     * Returns structural metadata for a nested property path; a null type or null or empty path yields missing
     * metadata.
     */
    public static TypeMetadata.PropertyPathMetadata getPropertyPathMetadata(Class<?> target, String propertyPath) {
        return target == null || propertyPath == null || propertyPath.isEmpty()
                ? TypeMetadata.PropertyPathMetadata.missing()
                : getTypeMetadata(target).propertyPath(propertyPath);
    }

    /**
     * Reads the first matching annotated property, returning an empty optional for a missing or null value.
     */
    public static Optional<Object> getAnnotatedPropertyValue(Object target, Class<? extends Annotation> annotation) {
        return Optional.ofNullable(getAnnotatedPropertyValueOrNull(target, annotation));
    }

    /**
     * Returns the value of the first property carrying the given annotation, or {@code null} when the target,
     * annotated property, or property value is absent.
     *
     * <p>This is the allocation-free counterpart of {@link #getAnnotatedPropertyValue(Object, Class)} for callers
     * that already use {@code null} as their absence sentinel. It uses the same centrally cached
     * {@link TypeMetadata} and compiled {@link MemberInvoker}.</p>
     *
     * @param target target object, or {@code null}
     * @param annotation annotation that identifies the property
     * @return the property value, or {@code null} when absent
     */
    public static Object getAnnotatedPropertyValueOrNull(
            Object target, Class<? extends Annotation> annotation) {
        if (target == null) {
            return null;
        }
        Optional<MemberInvoker> invoker = getAnnotatedPropertyInvoker(asClass(target), annotation);
        return invoker.isEmpty() ? null : invoker.get().invoke(target);
    }

    /**
     * Reads all matching annotated properties and returns their non-null values; a null target yields an empty
     * collection.
     */
    public static Collection<Object> getAnnotatedPropertyValues(Object target, Class<? extends Annotation> annotation) {
        if (target == null) {
            return emptyList();
        }
        List<Object> results = new ArrayList<>();
        for (AccessibleObject location : getAnnotatedProperties(target.getClass(), annotation)) {
            Object value = getValue(location, target, false);
            if (value != null) {
                results.add(value);
            }
        }
        return results;
    }

    /**
     * Returns the logical name of the first matching annotated property, if present.
     */
    public static Optional<String> getAnnotatedPropertyName(Object target, Class<? extends Annotation> annotation) {
        return getAnnotatedProperty(target, annotation).map(ReflectionUtils::getPropertyName);
    }

    /**
     * Returns a field name or derives a property name from a method, stripping conventional {@code get} and {@code
     * is} prefixes.
     */
    public static String getPropertyName(AccessibleObject property) {
        if (property instanceof Field field) {
            return field.getName();
        }
        if (property instanceof Method method) {
            String name = method.getName();
            if (name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3))) {
                char[] c = name.toCharArray();
                c[3] = Character.toLowerCase(c[3]);
                name = String.valueOf(c, 3, c.length - 3);
            } else if (name.length() > 2 && name.startsWith("is") && Character.isUpperCase(name.charAt(2))) {
                char[] c = name.toCharArray();
                c[2] = Character.toLowerCase(c[2]);
                name = String.valueOf(c, 2, c.length - 2);
            }
            return name;
        }
        throw new UnsupportedOperationException("Not a property: " + property);
    }

    /**
     * Returns discovered methods carrying the annotation directly, through a meta-annotation, or through an
     * overridden declaration.
     */
    public static List<Method> getAnnotatedMethods(Class<?> target, Class<? extends Annotation> annotation) {
        return getTypeMetadata(target).annotatedMethods(annotation);
    }

    /**
     * Returns matching annotated methods on the target's runtime class, or an empty list for a null target.
     */
    public static List<Method> getAnnotatedMethods(Object target, Class<? extends Annotation> annotation) {
        return target == null ? List.of() : getAnnotatedMethods(target.getClass(), annotation);
    }

    /**
     * Returns whether an executable has a matching direct, meta-, or inherited method annotation.
     */
    public static boolean isMethodAnnotationPresent(Executable method, Class<? extends Annotation> annotation) {
        return getMethodAnnotation(method, annotation).isPresent();
    }

    /**
     * Returns discovered fields carrying the annotation directly or through a meta-annotation.
     */
    public static List<Field> getAnnotatedFields(Class<?> target, Class<? extends Annotation> annotation) {
        return getTypeMetadata(target).annotatedFields(annotation);
    }

    /**
     * Returns matching annotated fields on the target or represented class, or an empty list for a null target.
     */
    public static List<Field> getAnnotatedFields(Object target, Class<? extends Annotation> annotation) {
        return target == null ? emptyList() : getAnnotatedFields(asClass(target), annotation);
    }

    /**
     * Returns whether the type, its interfaces, or an enclosing class supplies a matching annotation.
     */
    public static boolean isAnnotationPresent(Class<?> type, Class<? extends Annotation> annotationType) {
        return getTypeAnnotation(type, annotationType) != null;
    }

    /**
     * Finds a direct or composed type annotation, falling back to enclosing classes; returns null if absent. For a
     * composed annotation, the returned instance is the outer annotation.
     */
    @SuppressWarnings("unchecked")
    public static <A extends Annotation> A getTypeAnnotation(Class<?> type,
                                                             Class<? extends Annotation> annotationType) {
        if (type == null) {
            return null;
        }
        A result = (A) getTypeMetadata(type).typeAnnotation(annotationType);
        return result != null ? result : getTypeAnnotation(type.getEnclosingClass(), annotationType);
    }

    /**
     * Returns the cached annotations on the type and its interfaces, deduplicated by annotation type.
     */
    public static Collection<? extends Annotation> getTypeAnnotations(Class<?> type) {
        return getTypeMetadata(type).typeAnnotations();
    }

    /**
     * Returns the direct annotations present on an annotated element.
     * <p>
     * For type, field, method, constructor, and parameter elements, the result is cached in the declaring
     * {@link TypeMetadata}. Use {@link #getTypeAnnotations(Class)} when inherited Fluxzero type annotation semantics
     * are needed, and {@link #getPackageAnnotations(Package)} for recursive package annotation lookup.
     *
     * @param element the annotated element to inspect
     * @return annotations present on the element, or an empty list when {@code element} is {@code null}
     */
    public static List<Annotation> getAnnotations(AnnotatedElement element) {
        return switch (element) {
            case null -> List.of();
            case Class<?> type -> getTypeMetadata(type).annotations(type);
            case Field field -> getTypeMetadata(field.getDeclaringClass()).annotations(field);
            case Executable executable -> getTypeMetadata(executable.getDeclaringClass()).annotations(executable);
            case Parameter parameter -> getTypeMetadata(parameter.getDeclaringExecutable().getDeclaringClass())
                    .annotations(parameter);
            default -> rawAnnotations(element);
        };
    }

    private static List<Annotation> rawAnnotations(AnnotatedElement element) {
        return List.of(element.getAnnotations());
    }

    /**
     * Returns the requested annotation from the package or its enclosing package hierarchy, if present.
     */
    @SuppressWarnings("unchecked")
    public static <A extends Annotation> Optional<A> getPackageAnnotation(Package p, Class<A> annotationType) {
        return getPackageAnnotations(p).stream()
                .filter(a -> a.annotationType().equals(annotationType))
                .map(a -> (A) a).findFirst();
    }

    /**
     * Returns package annotations, including those discovered recursively on enclosing packages.
     */
    public static Collection<? extends Annotation> getPackageAnnotations(Package p) {
        return getPackageAnnotations(p, true);
    }

    /**
     * Returns package annotations, optionally including enclosing packages when {@code recursive} is true.
     * Each package uses the first {@code package-info} definition selected by its class loader; competing definitions
     * of the same package are not combined. For duplicate annotation types in parent packages, the nearest package wins.
     */
    public static Collection<? extends Annotation> getPackageAnnotations(Package p, boolean recursive) {
        return packageAnnotationsCache.apply(p, recursive);
    }

    private static Collection<? extends Annotation> computePackageAnnotations(Package p, boolean recursive) {
        if (p == null) {
            return emptyList();
        }
        Stream<Annotation> stream = rawAnnotations(p).stream();
        if (recursive) {
            stream = Stream.concat(stream,
                                   computePackageAnnotations(getFirstKnownAncestorPackage(p.getName()), true).stream());
            return stream.collect(toMap(Annotation::annotationType, Function.identity(),
                                        (a, b) -> a, LinkedHashMap::new)).values();
        } else {
            return stream.toList();
        }
    }

    /*
        Read a property
     */

    /**
     * Reads a nested property path. Null targets, blank paths, missing properties, and null values yield an empty
     * optional, including missing JSON fields and explicit JSON nulls; other access failures propagate.
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> readProperty(String propertyPath, Object target) {
        if (target == null) {
            return Optional.empty();
        }
        if (propertyPath == null || propertyPath.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(getTypeMetadata(target.getClass()).getter(propertyPath).apply(target))
                    .map(v -> (T) v);
        } catch (PropertyNotFoundException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Returns actual generic arguments for a parameterized type, or an empty list for a raw type.
     */
    public static List<Type> getTypeArguments(Type genericType) {
        if (genericType instanceof ParameterizedType pt) {
            return Arrays.asList(pt.getActualTypeArguments());
        }
        return emptyList();
    }

    /**
     * Returns the first actual generic argument. A raw type is rejected with {@link IllegalArgumentException}.
     */
    public static <T extends Type> T getFirstTypeArgument(Type genericType) {
        return getTypeArgument(genericType, 0);
    }

    /**
     * Returns the actual generic argument at the zero-based index. A raw type is rejected with {@link
     * IllegalArgumentException}.
     */
    @SuppressWarnings("unchecked")
    public static <T extends Type> T getTypeArgument(Type genericType, int index) {
        if (genericType instanceof ParameterizedType pt) {
            return (T) pt.getActualTypeArguments()[index];
        }
        throw new IllegalArgumentException("Type is raw and does not define arguments");
    }

    /**
     * Reads the value at a property path, returning an empty optional for a null target, missing property, or null
     * value, including missing JSON fields and explicit JSON nulls. Despite its name, this method reads a value
     * rather than annotation metadata.
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> getPropertyAnnotation(String propertyPath, Object target) {
        if (target == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(getTypeMetadata(target.getClass()).getter(propertyPath).apply(target))
                    .map(v -> (T) v);
        } catch (PropertyNotFoundException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Returns whether the property path can be read, including a property whose value is null. Null targets and
     * paths return false; failures other than a missing property propagate.
     */
    public static boolean hasProperty(String propertyPath, Object target) {
        if (target == null || propertyPath == null) {
            return false;
        }
        try {
            getTypeMetadata(target.getClass()).getter(propertyPath).apply(target);
            return true;
        } catch (PropertyNotFoundException ignored) {
            return false;
        }
    }

    /**
     * Returns whether the executable produces a result: constructors and methods whose return type is not {@code
     * void} do.
     */
    public static boolean hasReturnType(Executable executable) {
        return !(executable instanceof Method m) || !void.class.equals(m.getReturnType());
    }

    /**
     * Reads a named field with reflective access enabled, returning an empty optional for a null target, missing
     * field, or null value.
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> getFieldValue(String fieldName, Object target) {
        return target == null ? Optional.empty() :
                getField(asClass(target), fieldName).map(f -> (T) getValue(f, target, true));
    }

    /**
     * Reads a field or invokes a property method on the target. {@code forceAccess} controls whether Java access
     * checks are suppressed where permitted.
     */
    @SneakyThrows
    public static Object getValue(AccessibleObject fieldOrMethod, Object target, boolean forceAccess) {
        if (fieldOrMethod instanceof Method) {
            return asInvoker((Method) fieldOrMethod, forceAccess).invoke(target);
        }
        if (fieldOrMethod instanceof Field) {
            return asInvoker((Field) fieldOrMethod, forceAccess).invoke(target);
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /**
     * Reads a field or invokes a property method with reflective access enabled.
     */
    @SneakyThrows
    public static Object getValue(AccessibleObject fieldOrMethod, Object target) {
        return getValue(fieldOrMethod, target, true);
    }

    /**
     * Returns the member name; rejects accessible objects that do not represent a member.
     */
    @SneakyThrows
    public static String getName(AccessibleObject fieldOrMethod) {
        if (fieldOrMethod instanceof Member) {
            return ((Member) fieldOrMethod).getName();
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /**
     * Returns the class declaring the member; rejects accessible objects that do not represent a member.
     */
    @SneakyThrows
    public static Class<?> getEnclosingClass(AccessibleObject fieldOrMethod) {
        if (fieldOrMethod instanceof Member) {
            return ((Member) fieldOrMethod).getDeclaringClass();
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /**
     * Returns a field's declared type or a method's return type; rejects other accessible objects.
     */
    public static Class<?> getPropertyType(AccessibleObject fieldOrMethod) {
        if (fieldOrMethod instanceof Method) {
            return ((Method) fieldOrMethod).getReturnType();
        }
        if (fieldOrMethod instanceof Field) {
            return ((Field) fieldOrMethod).getType();
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /**
     * Returns a field's generic type or a method's generic return type; rejects other accessible objects.
     */
    public static Type getGenericPropertyType(AccessibleObject fieldOrMethod) {
        if (fieldOrMethod instanceof Method) {
            return ((Method) fieldOrMethod).getGenericReturnType();
        }
        if (fieldOrMethod instanceof Field) {
            return ((Field) fieldOrMethod).getGenericType();
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /*
        Write a property
     */

    /**
     * Writes a nested property if the target and property exist. A null target or missing property is ignored;
     * other write failures propagate.
     */
    public static void writeProperty(String propertyPath, Object target, Object value) {
        if (target != null) {
            try {
                getTypeMetadata(target.getClass()).setter(propertyPath).accept(target, value);
            } catch (PropertyNotFoundException ignored) {
            }
        }
    }

    @SneakyThrows
    private static void setValue(Member fieldOrMethod, Object target, Object value) {
        asInvoker(fieldOrMethod).invoke(target, value);
    }

    /**
     * Returns whether an annotation is of the requested type or directly carries that type as a meta-annotation.
     */
    public static boolean isOrHas(Annotation annotation, Class<? extends Annotation> annotationType) {
        return annotation != null && (Objects.equals(annotation.annotationType(), annotationType)
                                      || annotation.annotationType().isAnnotationPresent(annotationType));
    }

    /**
     * Returns whether the class is the requested annotation type or directly carries that annotation; null returns
     * false.
     */
    public static boolean isOrHas(Class<?> type, Class<? extends Annotation> annotationType) {
        return type != null && (Objects.equals(type, annotationType) || type.isAnnotationPresent(annotationType));
    }

    /**
     * Returns the first discovered field with the given name, including inherited fields.
     */
    public static Optional<Field> getField(Class<?> owner, String name) {
        return getTypeMetadata(owner).field(name);
    }

    /**
     * Returns the first calling class outside the immediate invoking class and {@code java.*}, or null if none is
     * found.
     */
    public static Class<?> getCallerClass() {
        return StackWalker.getInstance(Set.of(StackWalker.Option.RETAIN_CLASS_REFERENCE))
                .walk(s -> {
                    Iterator<StackWalker.StackFrame> iterator = s.skip(1).iterator();
                    Class<?> invoker = iterator.next().getDeclaringClass();
                    while (iterator.hasNext()) {
                        StackWalker.StackFrame frame = iterator.next();
                        var frameClass = frame.getDeclaringClass();
                        if (!frameClass.equals(invoker)
                            && !frameClass.getName().startsWith("java.")) {
                            return frameClass;
                        }
                    }
                    return null;
                });
    }

    /**
     * Returns whether a parameter or an overridden declaration allows null according to nullable annotations or
     * available Kotlin metadata.
     */
    public static boolean isNullable(Parameter parameter) {
        return isNullableCache.apply(parameter);
    }

    private static boolean isNullableAnnotationPresent(Parameter parameter) {
        return getAnnotations(parameter).stream().anyMatch(ReflectionUtils::isNullableAnnotation)
               || getAnnotations(parameter.getAnnotatedType()).stream().anyMatch(ReflectionUtils::isNullableAnnotation);
    }

    private static boolean isNullableAnnotation(Annotation annotation) {
        return annotation.annotationType().getSimpleName().equals("Nullable");
    }

    /**
     * Instantiates a Java or supported Kotlin class literal using its no-argument constructor; returns ordinary
     * instances unchanged. Construction failures are wrapped in {@link IllegalStateException}.
     */
    @SuppressWarnings("unchecked")
    public static <T> T asInstance(Object classOrInstance) {
        if (ifClass(classOrInstance) instanceof Class<?> c) {
            try {
                Constructor<?> defaultConstructor = getDefaultConstructor(c).orElseThrow(NoSuchMethodException::new);
                return (T) ensureAccessible(defaultConstructor).newInstance();
            } catch (Exception e) {
                throw new IllegalStateException(format(
                        "Failed to create an instance of class %s. Does it have an accessible default constructor?",
                        classOrInstance), e);
            }
        }
        return (T) classOrInstance;
    }

    /**
     * Returns the zero-based position of the parameter in its declaring executable.
     */
    public static int getParameterIndex(Parameter parameter) {
        var executable = parameter.getDeclaringExecutable();
        for (int i = 0; i < executable.getParameters().length; i++) {
            if (executable.getParameters()[i].equals(parameter)) {
                return i;
            }
        }
        throw new IllegalStateException("Could not get parameter index of " + parameter);
    }

    /*
    Based on this SO question https://stackoverflow.com/questions/9797212/finding-the-nearest-common-superclass-or-superinterface-of-a-collection-of-cla
     */
    /**
     * Returns common ancestor types for the runtime classes of the elements, treating null elements as {@link
     * Void}.
     */
    public static List<Class<?>> determineCommonAncestors(Collection<?> elements) {
        return determineCommonAncestors(
                elements.stream().map(e -> e == null ? Void.class : e.getClass()).distinct()
                        .toArray(Class<?>[]::new));
    }

    static List<Class<?>> determineCommonAncestors(Class<?>... classes) {
        return switch (classes.length) {
            case 0 -> Collections.emptyList();
            case 1 -> List.of(classes);
            default -> {
                Set<Class<?>> rollingIntersect = new LinkedHashSet<>(getClassHierarchy(classes[0]));
                for (int i = 1; i < classes.length; i++) {
                    rollingIntersect.retainAll(getClassHierarchy(classes[i]));
                }
                yield rollingIntersect.isEmpty() ? List.of(Object.class) : new LinkedList<>(rollingIntersect);
            }
        };
    }

    static Set<Class<?>> getClassHierarchy(Class<?> clazz) {
        Set<Class<?>> classes = new LinkedHashSet<>();
        Set<Class<?>> nextLevel = new LinkedHashSet<>();
        nextLevel.add(clazz);
        do {
            classes.addAll(nextLevel);
            Set<Class<?>> thisLevel = new LinkedHashSet<>(nextLevel);
            nextLevel.clear();
            for (Class<?> each : thisLevel) {
                Class<?> superClass = each.getSuperclass();
                if (superClass != null && superClass != Object.class) {
                    nextLevel.add(superClass);
                }
                Collections.addAll(nextLevel, each.getInterfaces());
            }
        } while (!nextLevel.isEmpty());
        return classes;
    }

    /**
     * Returns the package and the parent packages that can be resolved for its name.
     */
    public static List<Package> getPackageAndParentPackages(Package p) {
        List<Package> result = new ArrayList<>();
        while (p != null) {
            result.add(p);
            p = getFirstKnownAncestorPackage(p.getName());
        }
        return result;
    }

    /**
     * Returns the package and its resolvable ancestors in the owning class's module and loader.
     * Each ancestor first resolves its own module's {@code package-info}, matching {@link Package#getAnnotations()},
     * then uses loader delegation when the module has no definition. Loading unrelated classes first does not change
     * the policy. An already bound class identity remains authoritative. The thread context loader is not consulted.
     *
     * @param p the starting package, or {@code null}
     * @param owner the module of the class whose package policy is being resolved
     * @return nearest packages first, omitting ancestors that cannot be resolved
     */
    public static List<Package> getPackageAndParentPackages(Package p, Module owner) {
        Objects.requireNonNull(owner);
        List<Package> result = new ArrayList<>();
        if (p != null) {
            result.add(p);
            for (String name = getParentPackageName(p.getName()); name != null; name = getParentPackageName(name)) {
                Package ancestor = tryGetPackage(name, owner);
                if (ancestor != null) {
                    result.add(ancestor);
                }
            }
        }
        return result;
    }

    private static Package tryGetPackage(String name, Module owner) {
        try {
            Class<?> info = Class.forName(owner, name + ".package-info");
            if (info != null) {
                return info.getPackage();
            }
            return Class.forName(name + ".package-info", false, owner.getClassLoader()).getPackage();
        } catch (Throwable ignored) {
            ClassLoader loader = owner.getClassLoader();
            return loader == null ? null : loader.getDefinedPackage(name);
        }
    }

    static Package getFirstKnownAncestorPackage(String childPackageName) {
        for (String parentName = getParentPackageName(childPackageName); parentName != null;
                parentName = getParentPackageName(parentName)) {
            Package result = tryGetPackage(parentName);
            if (result != null) {
                return result;
            }
        }
        return null;
    }

    static String getParentPackageName(String name) {
        int lastIndex = name.lastIndexOf(".");
        return lastIndex < 0 ? null : name.substring(0, lastIndex);
    }

    private static Package tryGetPackage(String name) {
        ClassLoader loader = ReflectionUtils.class.getClassLoader();
        Package definedPackage = loader == null ? null : loader.getDefinedPackage(name);
        if (definedPackage != null) {
            return definedPackage;
        }
        if (missingPackageInfoNames.contains(name)) {
            return null;
        }
        try {
            return Class.forName(name + ".package-info", false, loader).getPackage();
        } catch (Throwable failure) {
            if (failure instanceof ClassNotFoundException) {
                missingPackageInfoNames.add(name);
            }
            return null;
        }
    }

    /**
     * Finds an annotation on a method with the supplied name, falling back to a case-insensitive field-name match
     * with an optional getter prefix removed.
     */
    public static <A extends Annotation> Optional<A> getMemberAnnotation(Class<?> type, String memberName,
                                                                         Class<? extends Annotation> a) {
        return getAnnotatedMethods(type, a).stream().filter(m -> m.getName().equals(memberName)).findFirst()
                .flatMap(m -> ReflectionUtils.<A>getMethodAnnotation(m, a)).or(() -> {
                    String alias = memberName.startsWith("get") ? memberName.substring(3) :
                            memberName.startsWith("is") ? memberName.substring(2) : memberName;
                    return getAnnotatedFields(type, a).stream()
                            .filter(f -> f.getName().equalsIgnoreCase(memberName) || f.getName()
                                    .equalsIgnoreCase(alias)).findFirst()
                            .flatMap(f -> ReflectionUtils.getFieldAnnotation(f, a));
                });
    }

    /**
     * Returns whether the executable has the Java {@code static} modifier.
     */
    public static boolean isStatic(Executable method) {
        return Modifier.isStatic(method.getModifiers());
    }

    private static final Set<Class<?>> leafValueTypes = Set.of(
            String.class, Number.class, Boolean.class, Character.class,
            java.util.UUID.class, java.net.URI.class,
            java.net.URL.class, java.util.Locale.class,
            java.util.Currency.class, java.time.temporal.Temporal.class,
            java.time.temporal.TemporalAmount.class
    );
    private static final ClassValue<Boolean> leafValueTypeCache = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> leafValueType : leafValueTypes) {
                if (leafValueType.isAssignableFrom(type)) {
                    return true;
                }
            }
            return type.isEnum() || Leaf.class.isAssignableFrom(type);
        }
    };

    /**
     * Returns whether the given value should be treated as a terminal scalar during reflective traversal.
     * <p>
     * Leaf values are not recursively inspected for nested annotated properties. This is used by infrastructure such
     * as search indexing and data protection to decide whether a value should be processed as a whole or traversed
     * further.
     * <p>
     * A value is considered a leaf when it is:
     * <ul>
     *   <li>{@code null}</li>
     *   <li>one of the built-in scalar types known to Fluxzero, such as strings, numbers, booleans, temporal values,
     *       URIs, locales, and similar primitives/value objects</li>
     *   <li>an enum</li>
     *   <li>an instance of a type implementing {@link Leaf}</li>
     * </ul>
     *
     * @param value the value to inspect
     * @return {@code true} if the value should be treated as a leaf, {@code false} otherwise
     */
    public static boolean isLeafValue(Object value) {
        if (value == null) {
            return true;
        }
        return leafValueTypeCache.get(value.getClass());
    }

    /**
     * Returns whether the parameter has a direct or composed annotation of the requested type.
     */
    public static boolean isAnnotationPresent(Parameter parameter, Class<? extends Annotation> annotationType) {
        return getAnnotation(parameter, annotationType).isPresent();
    }

    /** Resolves a generic supertype from a parameterized declaration, preserving its argument bindings. */
    public static Type getGenericType(Type candidate, Class<?> wantedClass) {
        return GenericTypeResolver.getGenericType(candidate, wantedClass);
    }

    /** Resolves the requested supertype's generic arguments in the context of the candidate class. */
    public static Type getGenericType(Class<?> candidate, Class<?> wantedClass) {
        return GenericTypeResolver.getGenericType(candidate, wantedClass);
    }

    // A type-only lookup (e.g. the response of a request) does not need JavaBeans introspection
    // or the classes referenced by unrelated member signatures.
    private static final class Members {
        private final List<Method> methods;
        private final List<Field> fields;
        private final Map<String, List<Method>> methodsByName;
        private final Map<String, Field> fieldsByName;
        private final Map<String, Field> declaredFieldsByName;
        private final Map<String, PropertyDescriptor> propertyDescriptors;
        private final Optional<Constructor<?>> defaultConstructor;
        private final Collection<? extends Annotation> typeAnnotations;

        @SneakyThrows
        private Members(Class<?> type) {
            this.methods = List.copyOf(computeAllMethods(type));
            this.fields = List.copyOf(computeAllFields(type));
            this.defaultConstructor = computeDefaultConstructor(type);
            this.typeAnnotations = Stream.concat(rawAnnotations(type).stream(),
                                                 getAllInterfaces(type).stream()
                                                         .flatMap(iType -> rawAnnotations(iType).stream()))
                    .filter(ObjectUtils.distinctByKey(Annotation::annotationType))
                    .collect(toCollection(LinkedHashSet::new));

            LinkedHashMap<String, List<Method>> methodsByName = new LinkedHashMap<>();
            for (Method method : methods) {
                methodsByName.computeIfAbsent(method.getName(), ignored -> new ArrayList<>()).add(method);
            }
            this.methodsByName = methodsByName.entrySet().stream()
                    .collect(toMap(Map.Entry::getKey, entry -> List.copyOf(entry.getValue()), (a, b) -> a,
                                   LinkedHashMap::new));

            LinkedHashMap<String, Field> fieldsByName = new LinkedHashMap<>();
            for (Field field : fields) {
                fieldsByName.putIfAbsent(field.getName(), field);
            }
            this.fieldsByName = Map.copyOf(fieldsByName);

            LinkedHashMap<String, Field> declaredFieldsByName = new LinkedHashMap<>();
            for (Field field : type.getDeclaredFields()) {
                declaredFieldsByName.putIfAbsent(field.getName(), field);
            }
            this.declaredFieldsByName = Map.copyOf(declaredFieldsByName);

            this.propertyDescriptors = stream(getBeanInfo(type, null).getPropertyDescriptors())
                    .collect(toMap(PropertyDescriptor::getName, Function.identity(), (a, b) -> a, LinkedHashMap::new));
        }
    }

    /**
     * Lazily computed reflection metadata for a single Java type.
     * <p>
     * This is the central cache for type-level reflection in Fluxzero. It keeps the structural model of a type
     * together in one place: methods, fields, property descriptors, type annotations, annotated members, cached
     * property-path accessors, and compiled {@link MemberInvoker} instances.
     */
    public static final class TypeMetadata {
        private final Class<?> type;
        private volatile int typeParameterCount = -1;
        private volatile Members members;

        private final ConcurrentHashMap<Class<? extends Annotation>, Optional<? extends Annotation>> typeAnnotationCache =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<? extends Annotation>, List<Field>> annotatedFields =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<? extends Annotation>, List<Method>> annotatedMethods =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<? extends Annotation>, List<? extends AccessibleObject>>
                annotatedProperties = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<? extends Annotation>, Optional<? extends AccessibleObject>>
                annotatedProperty = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<? extends Annotation>, Optional<MemberInvoker>>
                annotatedPropertyInvokers = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<AnnotatedMemberKey, Optional<? extends Annotation>> fieldAnnotationCache =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<AnnotatedMemberKey, Optional<? extends Annotation>> methodAnnotationCache =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<AnnotatedMemberKey, List<? extends Annotation>> methodAnnotationsCache =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<AnnotationProjectionKey, Optional<?>> annotationAsCache =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<AnnotatedElement, List<Annotation>> annotations =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Function<Object, Object>> getters = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, BiConsumer<Object, Object>> setters = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, PropertyPathMetadata> propertyPaths = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<MemberInvokerKey, MemberInvoker> invokers = new ConcurrentHashMap<>();
        private volatile ConcurrentHashMap<Class<?>, Object> specializedMetadata;

        private TypeMetadata(Class<?> type) {
            this.type = type;
        }

        private Members members() {
            Members result = members;
            if (result == null) {
                // Introspection can itself invoke application code. Only lock to publish the result.
                Members computed = new Members(type);
                synchronized (this) {
                    if (members == null) {
                        members = computed;
                    }
                    result = members;
                }
            }
            return result;
        }

        /**
         * Returns the class whose structural metadata this instance owns.
         */
        public Class<?> type() {
            return type;
        }

        /** Returns the number of declared type parameters without copying the reflective array on every call. */
        public int typeParameterCount() {
            int count = typeParameterCount;
            if (count < 0) {
                count = type.getTypeParameters().length;
                typeParameterCount = count;
            }
            return count;
        }

        /**
         * Returns the cached, immutable list of discovered methods across the type hierarchy.
         */
        public List<Method> methods() {
            return members().methods;
        }

        /**
         * Returns the type's no-argument constructor, if one exists.
         */
        public Optional<Constructor<?>> defaultConstructor() {
            return members().defaultConstructor;
        }

        /**
         * Returns the first discovered method with this name, without selecting by parameter types.
         */
        public Optional<Method> method(String name) {
            return methods(name).stream().findFirst();
        }

        /**
         * Returns all discovered overloads with this name, or an empty list if none exists.
         */
        public List<Method> methods(String name) {
            return members().methodsByName.getOrDefault(name, List.of());
        }

        /**
         * Returns the cached, immutable list of discovered fields across the type hierarchy.
         */
        public List<Field> fields() {
            return members().fields;
        }

        /**
         * Returns the first discovered field with this name, including inherited fields.
         */
        public Optional<Field> field(String name) {
            return Optional.ofNullable(members().fieldsByName.get(name));
        }

        /**
         * Returns whether this type itself declares the named field; inherited fields do not count.
         */
        public boolean declaresField(String fieldName) {
            return fieldName != null && !fieldName.isEmpty() && members().declaredFieldsByName.containsKey(fieldName);
        }

        /**
         * Returns type and interface annotations, deduplicated by annotation type.
         */
        public Collection<? extends Annotation> typeAnnotations() {
            return members().typeAnnotations;
        }

        /**
         * Returns cached annotations for the supplied element.
         */
        public List<Annotation> annotations(AnnotatedElement element) {
            return annotations.computeIfAbsent(element, ReflectionUtils::rawAnnotations);
        }

        /**
         * Returns a matching direct or composed type annotation, or null. For a composed annotation, returns the
         * outer annotation instance.
         */
        @SuppressWarnings("unchecked")
        public <A extends Annotation> A typeAnnotation(Class<? extends Annotation> annotationType) {
            return (A) typeAnnotationCache.computeIfAbsent(annotationType, this::computeTypeAnnotation).orElse(null);
        }

        /**
         * Returns fields matching the requested annotation directly or through a meta-annotation.
         */
        public List<Field> annotatedFields(Class<? extends Annotation> annotation) {
            return annotatedFields.computeIfAbsent(annotation, this::computeAnnotatedFields);
        }

        /**
         * Returns methods matching the requested annotation, including composed annotations and overridden
         * declarations.
         */
        public List<Method> annotatedMethods(Class<? extends Annotation> annotation) {
            return annotatedMethods.computeIfAbsent(annotation, this::computeAnnotatedMethods);
        }

        /**
         * Returns annotated methods, including inherited methods, followed by annotated constructors declared by this
         * type.
         */
        public List<Executable> annotatedExecutables(Class<? extends Annotation> annotation) {
            return Stream.concat(
                    annotatedMethods(annotation).stream(),
                    Stream.of(type.getDeclaredConstructors())
                            .filter(constructor -> methodAnnotation(constructor, annotation).isPresent()))
                    .map(Executable.class::cast)
                    .toList();
        }

        /**
         * Returns matching fields and readable methods, including interface properties, deduplicated by logical
         * property name.
         */
        public List<? extends AccessibleObject> annotatedProperties(Class<? extends Annotation> annotation) {
            List<? extends AccessibleObject> cached = annotatedProperties.get(annotation);
            if (cached != null) {
                return cached;
            }
            List<? extends AccessibleObject> computed = computeAnnotatedProperties(annotation);
            List<? extends AccessibleObject> existing = annotatedProperties.putIfAbsent(annotation, computed);
            return existing == null ? computed : existing;
        }

        /**
         * Returns the first matching annotated property, or an empty optional if none exists.
         */
        public Optional<? extends AccessibleObject> annotatedProperty(Class<? extends Annotation> annotation) {
            return annotatedProperty.computeIfAbsent(annotation, a -> annotatedProperties(a).stream().findFirst());
        }

        /**
         * Returns a cached invoker for the first matching annotated property, with reflective access enabled.
         */
        public Optional<MemberInvoker> annotatedPropertyInvoker(Class<? extends Annotation> annotation) {
            Optional<MemberInvoker> cached = annotatedPropertyInvokers.get(annotation);
            if (cached != null) {
                return cached;
            }
            Optional<MemberInvoker> computed = annotatedProperty(annotation)
                    .filter(Member.class::isInstance)
                    .map(Member.class::cast)
                    .map(DefaultMemberInvoker::asInvoker);
            Optional<MemberInvoker> existing = annotatedPropertyInvokers.putIfAbsent(annotation, computed);
            return existing == null ? computed : existing;
        }

        /**
         * Returns a cached reader for a nested property path, accepting dot or slash separators. Missing
         * properties raise {@link PropertyNotFoundException} when resolved or read.
         */
        public Function<Object, Object> getter(String propertyPath) {
            return getters.computeIfAbsent(normalizePropertyPath(propertyPath), this::computeNestedGetter);
        }

        /**
         * Returns a cached writer for a nested property path, accepting dot or slash separators. Missing
         * properties raise {@link PropertyNotFoundException} when resolved or written.
         */
        public BiConsumer<Object, Object> setter(String propertyPath) {
            return setters.computeIfAbsent(normalizePropertyPath(propertyPath), this::computeNestedSetter);
        }

        /**
         * Returns cached structural metadata for the normalized nested property path, including missing and
         * dynamically resolved paths.
         */
        public PropertyPathMetadata propertyPath(String propertyPath) {
            String normalizedPath = normalizePropertyPath(propertyPath);
            PropertyPathMetadata cached = propertyPaths.get(normalizedPath);
            if (cached != null) {
                return cached;
            }
            PropertyPathMetadata computed = computePropertyPath(normalizedPath);
            PropertyPathMetadata existing = propertyPaths.putIfAbsent(normalizedPath, computed);
            return existing == null ? computed : existing;
        }

        /**
         * Returns the class-owned cached invoker for the member and access policy.
         */
        public MemberInvoker invoker(Member member, boolean forceAccess) {
            return invokers.computeIfAbsent(new MemberInvokerKey(member, forceAccess),
                                            ignored -> new DefaultMemberInvoker(member, forceAccess));
        }

        /**
         * Returns type-specific structural metadata owned by this central type cache.
         * <p>
         * SDK features can use this extension point for immutable metadata that is derived only from {@link #type()}.
         * Runtime or instance state must not be captured by the factory or the returned value. Concurrent or reentrant
         * first access may compute more than one value; all callers receive the first value published successfully.
         *
         * @param metadataType unique metadata kind and expected result type
         * @param factory      computes non-null metadata from this Java type on first access
         * @param <M>          metadata type
         * @return the cached metadata instance
         */
        public <M> M specializedMetadata(Class<M> metadataType, Function<Class<?>, ? extends M> factory) {
            ConcurrentHashMap<Class<?>, Object> metadata = specializedMetadata;
            if (metadata == null) {
                synchronized (this) {
                    metadata = specializedMetadata;
                    if (metadata == null) {
                        specializedMetadata = metadata = new ConcurrentHashMap<>();
                    }
                }
            }
            Object result = metadata.get(metadataType);
            if (result == null) {
                M computed = Objects.requireNonNull(factory.apply(type), "Specialized metadata must not be null");
                Object existing = metadata.putIfAbsent(metadataType, computed);
                result = existing == null ? computed : existing;
            }
            return metadataType.cast(result);
        }

        /**
         * Returns the field's direct or composed annotation, if present; a composed match returns the outer
         * annotation instance.
         */
        @SuppressWarnings("unchecked")
        public <A extends Annotation> Optional<A> fieldAnnotation(Field field, Class<? extends Annotation> annotation) {
            return (Optional<A>) fieldAnnotationCache.computeIfAbsent(
                    new AnnotatedMemberKey(field, annotation),
                    ignored -> resolveFieldAnnotation(field, annotation));
        }

        /**
         * Returns the first direct or composed annotation found along the executable's override hierarchy.
         */
        @SuppressWarnings("unchecked")
        public <A extends Annotation> Optional<A> methodAnnotation(
                Executable executable, Class<? extends Annotation> annotation) {
            return (Optional<A>) methodAnnotationCache.computeIfAbsent(
                    new AnnotatedMemberKey(executable, annotation),
                    ignored -> resolveMethodAnnotation(executable, annotation));
        }

        /**
         * Returns matching annotations from the first declaration in the override hierarchy that supplies any.
         */
        @SuppressWarnings("unchecked")
        public <A extends Annotation> List<A> methodAnnotations(
                Executable executable, Class<? extends Annotation> annotation) {
            return (List<A>) methodAnnotationsCache.computeIfAbsent(
                    new AnnotatedMemberKey(executable, annotation),
                    ignored -> resolveMethodAnnotations(executable, annotation));
        }

        /**
         * Returns a cached projection of the matching annotation into the requested representation, or an empty
         * optional if absent.
         */
        @SuppressWarnings("unchecked")
        public <T> Optional<T> annotationAs(AnnotatedElement member,
                                            Class<? extends Annotation> annotationType,
                                            Class<? extends T> returnType) {
            return (Optional<T>) annotationAsCache.computeIfAbsent(
                    new AnnotationProjectionKey(member, annotationType, returnType),
                    ignored -> computeAnnotationAs(member, annotationType, returnType));
        }

        private Optional<? extends Annotation> computeTypeAnnotation(Class<? extends Annotation> annotationType) {
            for (Annotation annotation : typeAnnotations()) {
                if (annotation.annotationType().equals(annotationType)) {
                    return Optional.of(annotation);
                }
                for (Annotation metaAnnotation : getTypeMetadata(annotation.annotationType()).typeAnnotations()) {
                    if (metaAnnotation.annotationType().equals(annotationType)) {
                        return Optional.of(annotation);
                    }
                }
            }
            return Optional.empty();
        }

        private <T> Optional<T> computeAnnotationAs(AnnotatedElement member,
                                                    Class<? extends Annotation> annotationType,
                                                    Class<? extends T> returnType) {
            Annotation annotation = switch (member) {
                case Executable e -> methodAnnotation(e, annotationType).orElse(null);
                case Field f -> fieldAnnotation(f, annotationType).orElse(null);
                case Class<?> ignored -> typeAnnotation(annotationType);
                default -> getTopLevelAnnotation(member, annotationType);
            };
            return ReflectionUtils.getAnnotationAs(annotation, annotationType, returnType);
        }

        private List<Field> computeAnnotatedFields(Class<? extends Annotation> annotation) {
            return fields().stream().filter(field -> fieldAnnotation(field, annotation).isPresent()).toList();
        }

        private List<Method> computeAnnotatedMethods(Class<? extends Annotation> annotation) {
            return methods().stream().filter(method -> methodAnnotation(method, annotation).isPresent()).toList();
        }

        private List<? extends AccessibleObject> computeAnnotatedProperties(Class<? extends Annotation> annotation) {
            List<AccessibleObject> result = new ArrayList<>(annotatedFields(annotation));
            getAllInterfaces(type).forEach(i -> result.addAll(getTypeMetadata(i).annotatedFields(annotation)));
            result.addAll(annotatedMethods(annotation).stream()
                                  .filter(m -> m.getParameterCount() == 0)
                                  .filter(ReflectionUtils::hasReturnType)
                                  .filter(m -> !m.getDeclaringClass().isAssignableFrom(m.getReturnType()))
                                  .toList());
            getAllInterfaces(type).forEach(i -> result.addAll(getTypeMetadata(i).annotatedMethods(annotation).stream()
                                  .filter(m -> m.getParameterCount() == 0)
                                  .filter(ReflectionUtils::hasReturnType)
                                  .filter(m -> !m.getDeclaringClass().isAssignableFrom(m.getReturnType()))
                                  .toList()));
            LinkedHashMap<String, AccessibleObject> deduplicated = new LinkedHashMap<>();
            result.forEach(property -> deduplicated.putIfAbsent(getPropertyName(property), property));
            deduplicated.values().forEach(ReflectionUtils::ensureAccessible);
            return List.copyOf(deduplicated.values());
        }

        private PropertyPathMetadata computePropertyPath(String propertyPath) {
            String[] parts = splitPropertyPath(propertyPath);
            return parts.length == 0 ? PropertyPathMetadata.missing() : computePropertyPath(parts, 0);
        }

        private PropertyPathMetadata computePropertyPath(String[] parts, int index) {
            if (Map.class.isAssignableFrom(type) || ObjectNode.class.isAssignableFrom(type)) {
                return PropertyPathMetadata.dynamic(Object.class);
            }
            String propertyName = parts[index];
            Optional<Member> propertyMember = propertyMember(propertyName);
            if (propertyMember.isEmpty()) {
                return PropertyPathMetadata.missing();
            }
            Class<?> propertyType = getPropertyType((AccessibleObject) propertyMember.get());
            if (index == parts.length - 1) {
                return PropertyPathMetadata.declared(propertyType);
            }
            if (Collection.class.isAssignableFrom(propertyType)) {
                Optional<Class<?>> elementType = getCollectionElementType((AccessibleObject) propertyMember.get());
                if (elementType.isEmpty() || Object.class.equals(elementType.get())) {
                    return PropertyPathMetadata.dynamic(Object.class);
                }
                return PropertyPathMetadata.copyOf(
                        getTypeMetadata(elementType.get()).propertyPath(remainingPropertyPath(parts, index + 1)));
            }
            if (Object.class.equals(propertyType)) {
                return PropertyPathMetadata.dynamic(Object.class);
            }
            return PropertyPathMetadata.copyOf(
                    getTypeMetadata(propertyType).propertyPath(remainingPropertyPath(parts, index + 1)));
        }

        private Function<Object, Object> computeNestedGetter(String propertyPath) {
            String[] parts = splitPropertyPath(propertyPath);
            if (parts.length == 1) {
                return computeGetter(parts[0]);
            }
            return object -> {
                for (String part : parts) {
                    if (object == null) {
                        return null;
                    }
                    if (object instanceof Collection<?> collection) {
                        object = collection.stream().flatMap(
                                o -> {
                                    Object value = getTypeMetadata(o.getClass()).getter(part).apply(o);
                                    return value instanceof Collection<?> c ? c.stream() : Stream.of(value);
                                }).collect(toList());
                    } else {
                        object = getTypeMetadata(object.getClass()).getter(part).apply(object);
                    }
                }
                return object;
            };
        }

        private Function<Object, Object> computeGetter(String propertyName) {
            if (ObjectNode.class.isAssignableFrom(type)) {
                PropertyNotFoundException notFoundException = new PropertyNotFoundException(propertyName, type);
                return target -> {
                    JsonNode path = ((ObjectNode) target).path(propertyName);
                    if (path.isMissingNode()) {
                        throw notFoundException;
                    }
                    if (path.isNull()) {
                        return null;
                    }
                    return switch (path) {
                        case TextNode n -> n.asText();
                        case NumericNode n -> n.numberValue();
                        case BooleanNode b -> b.booleanValue();
                        default -> path;
                    };
                };
            }
            if (Map.class.isAssignableFrom(type)) {
                return target -> ((Map<?, ?>) target).get(propertyName);
            }
            PropertyNotFoundException notFoundException = new PropertyNotFoundException(propertyName, type);
            return propertyMember(propertyName)
                    .map(DefaultMemberInvoker::asInvoker)
                    .<Function<Object, Object>>map(invoker -> invoker::invoke)
                    .orElseGet(() -> ignored -> {
                        throw notFoundException;
                    });
        }

        private BiConsumer<Object, Object> computeNestedSetter(String propertyPath) {
            String[] parts = splitPropertyPath(propertyPath);
            if (parts.length == 1) {
                return computeSetter(parts[0]);
            }
            Function<Object, Object> parentSupplier = getter(
                    Arrays.stream(parts).limit(parts.length - 1).collect(Collectors.joining("/")));
            return (object, value) -> {
                Object parent = parentSupplier.apply(object);
                if (parent != null) {
                    getTypeMetadata(parent.getClass()).setter(parts[parts.length - 1]).accept(parent, value);
                }
            };
        }

        private BiConsumer<Object, Object> computeSetter(String propertyName) {
            if (ObjectNode.class.isAssignableFrom(type)) {
                return (target, propertyValue) -> ((ObjectNode) target).putPOJO(propertyName, propertyValue);
            }
            PropertyNotFoundException notFoundException = new PropertyNotFoundException(propertyName, type);
            return Optional.ofNullable(members().propertyDescriptors.get(propertyName))
                    .map(PropertyDescriptor::getWriteMethod)
                    .<Member>map(method -> method)
                    .or(() -> field(propertyName).map(field -> (Member) ensureAccessible(field)))
                    .map(DefaultMemberInvoker::asInvoker)
                    .<BiConsumer<Object, Object>>map(invoker -> invoker::invoke)
                    .orElseGet(() -> (target, value) -> {
                        throw notFoundException;
                    });
        }

        private Optional<Member> propertyMember(String propertyName) {
            return propertyAccessor("get" + capitalize(propertyName)).map(m -> (Member) m)
                    .or(() -> propertyAccessor(propertyName).map(m -> (Member) m))
                    .or(() -> field(propertyName).map(field -> (Member) field));
        }

        private Optional<Method> propertyAccessor(String methodName) {
            return methods(methodName).stream()
                    .filter(method -> method.getParameterCount() == 0)
                    .filter(ReflectionUtils::hasReturnType)
                    .findFirst();
        }

        @Getter
        public static final class PropertyPathMetadata {
            private final boolean exists;
            private final boolean dynamic;
            private final Class<?> leafType;
            private final AtomicBoolean missingTimestampWarningLogged = new AtomicBoolean();
            private final AtomicBoolean unsupportedTimestampWarningLogged = new AtomicBoolean();

            private PropertyPathMetadata(boolean exists, boolean dynamic, Class<?> leafType) {
                this.exists = exists;
                this.dynamic = dynamic;
                this.leafType = leafType;
            }

            private static PropertyPathMetadata missing() {
                return new PropertyPathMetadata(false, false, null);
            }

            private static PropertyPathMetadata declared(Class<?> leafType) {
                return new PropertyPathMetadata(true, false, leafType);
            }

            private static PropertyPathMetadata dynamic(Class<?> leafType) {
                return new PropertyPathMetadata(true, true, leafType);
            }

            private static PropertyPathMetadata copyOf(PropertyPathMetadata source) {
                if (!source.exists) {
                    return missing();
                }
                return source.dynamic ? dynamic(source.leafType) : declared(source.leafType);
            }

            /**
             * Returns whether the path is dynamic or its declared leaf type supports timestamp conversion.
             */
            public boolean supportsTimeConversion() {
                return dynamic || isTimePropertyType(leafType);
            }

            /**
             * Returns whether the property path exists according to the structural metadata.
             */
            public boolean exists() {
                return exists;
            }

            /**
             * Returns whether resolving the property path requires runtime values rather than declared types
             * alone.
             */
            public boolean dynamic() {
                return dynamic;
            }

            /**
             * Claims the one-time missing-timestamp warning for this metadata; returns true only for the first
             * claim on a missing path.
             */
            public boolean shouldLogMissingTimestampWarning() {
                return !exists && missingTimestampWarningLogged.compareAndSet(false, true);
            }

            /**
             * Claims the one-time unsupported-timestamp warning for this metadata; returns true only for the first
             * claim.
             */
            public boolean shouldLogUnsupportedTimestampWarning() {
                return unsupportedTimestampWarningLogged.compareAndSet(false, true);
            }
        }
    }

    private record MemberInvokerKey(Member member, boolean forceAccess) {
    }

    private record AnnotatedMemberKey(AnnotatedElement element, Class<? extends Annotation> annotationType) {
    }

    private record AnnotationProjectionKey(
            AnnotatedElement element, Class<? extends Annotation> annotationType, Class<?> returnType) {
    }

    @Value
    private static class PropertyNotFoundException extends RuntimeException {
        @NonNull
        String propertyName;
        @NonNull
        Class<?> type;
    }

    /**
     * Resolves the collection element or map value class from a field or method's generic type.
     */
    public static Optional<Class<?>> getCollectionElementType(AccessibleObject fieldOrMethod) {
        if (fieldOrMethod instanceof Method) {
            return getCollectionElementType(((Method) fieldOrMethod).getGenericReturnType());
        }
        if (fieldOrMethod instanceof Field) {
            return getCollectionElementType(((Field) fieldOrMethod).getGenericType());
        }
        throw new IllegalStateException("Object property should be field or method: " + fieldOrMethod);
    }

    /**
     * Resolves the first generic argument, or the value argument for maps, using a wildcard's upper bound. Returns
     * {@link Object} for unresolved arguments and an empty optional for raw types.
     */
    public static Optional<Class<?>> getCollectionElementType(Type parameterizedType) {
        if (parameterizedType instanceof ParameterizedType) {
            Type elementType;
            Type rawType = ((ParameterizedType) parameterizedType).getRawType();
            if (rawType instanceof Class<?> && Map.class.isAssignableFrom((Class<?>) rawType)) {
                elementType = ((ParameterizedType) parameterizedType).getActualTypeArguments()[1];
            } else {
                elementType = ((ParameterizedType) parameterizedType).getActualTypeArguments()[0];
            }
            if (elementType instanceof WildcardType) {
                Type[] upperBounds = ((WildcardType) elementType).getUpperBounds();
                elementType = upperBounds.length > 0 ? upperBounds[0] : null;
            }
            return Optional.of(elementType instanceof Class<?> ? (Class<?>) elementType : Object.class);
        }
        return Optional.empty();
    }

    /**
     * Returns whether the target type itself declares the named field, excluding inherited fields.
     */
    public static boolean declaresField(Class<?> target, String fieldName) {
        return getTypeMetadata(target).declaresField(fieldName);
    }

    /**
     * Assigns the field with reflective access enabled; access and assignment failures propagate.
     */
    @SneakyThrows
    public static void setField(Field field, Object target, Object value) {
        ensureAccessible(field).set(target, value);
    }

    /**
     * Assigns a field declared directly on the target's class, with reflective access enabled.
     */
    @SneakyThrows
    public static void setField(String fieldName, Object target, Object value) {
        setField(target.getClass().getDeclaredField(fieldName), target, value);
    }

    /**
     * Enables reflective access to the member and returns it; platform access restrictions can still reject the
     * operation.
     */
    public static <T extends AccessibleObject> T ensureAccessible(T member) {
        member.setAccessible(true);
        return member;
    }

    /**
     * Returns all no-argument attributes declared by an annotation instance.
     *
     * @param annotation the annotation to inspect
     * @return annotation attribute values keyed by attribute name
     */
    public static Map<String, Object> getAnnotationAttributes(Annotation annotation) {
        if (annotation == null) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Method method : annotation.annotationType().getDeclaredMethods()) {
            if (method.getParameterCount() == 0) {
                result.put(method.getName(), getTypeMetadata(annotation.annotationType())
                        .invoker(method, true).invoke(annotation));
            }
        }
        return Map.copyOf(result);
    }

    /**
     * Returns a single annotation attribute value when it exists and matches the requested type.
     *
     * @param annotation   the annotation to inspect
     * @param name         the attribute name
     * @param expectedType the expected attribute value type
     * @param <T>          attribute value type
     * @return the attribute value, or empty if the attribute is absent or has another type
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> getAnnotationAttribute(Annotation annotation, String name, Class<T> expectedType) {
        if (annotation == null || name == null || expectedType == null) {
            return Optional.empty();
        }
        return annotationAttributeMethod(annotation.annotationType(), name)
                .map(method -> getTypeMetadata(annotation.annotationType()).invoker(method, true).invoke(annotation))
                .filter(value -> box(expectedType).isInstance(value))
                .map(value -> (T) box(expectedType).cast(value));
    }

    /**
     * Returns whether an annotation attribute has a value that differs from its declared default.
     *
     * @param annotation the annotation to inspect
     * @param name       the attribute name
     * @return {@code true} if the attribute has a default and the actual value differs from it
     */
    public static boolean hasNonDefaultAnnotationAttribute(Annotation annotation, String name) {
        if (annotation == null || name == null) {
            return false;
        }
        return annotationAttributeMethod(annotation.annotationType(), name)
                .filter(method -> method.getDefaultValue() != null)
                .map(method -> !Objects.deepEquals(method.getDefaultValue(),
                                                   getTypeMetadata(annotation.annotationType())
                                                           .invoker(method, true).invoke(annotation)))
                .orElse(false);
    }

    private static Optional<Method> annotationAttributeMethod(Class<? extends Annotation> annotationType,
                                                             String name) {
        return getTypeMetadata(annotationType).method(name)
                .filter(method -> method.getParameterCount() == 0);
    }

    /*
        Returns meta annotation if desired
     */

    /**
     * Returns a direct or composed annotation, using inherited method and type lookup where applicable.
     */
    public static <A extends Annotation> Optional<A> getAnnotation(AnnotatedElement m, Class<A> a) {
        return getAnnotationAs(m, a, a);
    }

    /*
        Returns any object
     */
    /**
     * Finds a matching type annotation and projects its attributes into the requested representation; null or
     * unmatched targets yield an empty optional.
     */
    public static <T> Optional<T> getAnnotationAs(Class<?> target, Class<? extends Annotation> annotationType,
                                                  Class<T> returnType) {
        if (target == null) {
            return Optional.empty();
        }
        Annotation annotation = getTypeAnnotation(target, annotationType);
        return getAnnotationAs(annotation, annotationType, returnType);
    }

    /**
     * Finds a matching annotation on the element and projects its attributes into the requested representation, or
     * returns an empty optional if absent.
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> getAnnotationAs(AnnotatedElement member,
                                                  Class<? extends Annotation> annotationType,
                                                  Class<? extends T> returnType) {
        return switch (member) {
            case null -> Optional.empty();
            case Executable e -> getTypeMetadata(e.getDeclaringClass()).annotationAs(e, annotationType, returnType);
            case Field f -> getTypeMetadata(f.getDeclaringClass()).annotationAs(f, annotationType, returnType);
            case Class<?> c -> getAnnotationAs(c, annotationType, (Class<T>) returnType);
            case Package p -> getAnnotationAs((Annotation) getPackageAnnotation(p, annotationType).orElse(null),
                                              annotationType, returnType);
            default -> getAnnotationAs((Annotation) getTopLevelAnnotation(member, annotationType),
                                       annotationType, returnType);
        };
    }

    /**
     * Returns the annotation or its matching meta-annotation when {@code returnType} is the target annotation
     * type. For maps and converted objects, merges meta-annotation defaults with the outer annotation's
     * attributes, which take precedence. A null annotation or target annotation type yields an empty optional.
     */
    @SneakyThrows
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> getAnnotationAs(Annotation annotation,
                                                  Class<? extends Annotation> targetAnnotation,
                                                  Class<? extends T> returnType) {
        if (targetAnnotation == null) {
            return Optional.empty();
        }
        if (annotation == null) {
            return Optional.empty();
        }
        if (targetAnnotation.equals(returnType)) {
            if (annotation.annotationType().equals(returnType)) {
                return Optional.of((T) annotation);
            }
            return Optional.of((T) annotation.annotationType().getAnnotation(targetAnnotation));
        }
        Class<? extends Annotation> matchedType = annotation.annotationType();
        Map<String, Object> params = new HashMap<>();
        if (!matchedType.equals(targetAnnotation)) {
            var typeAnnotation = matchedType.getAnnotation(targetAnnotation);
            for (Method method : targetAnnotation.getDeclaredMethods()) {
                params.put(method.getName(), getTypeMetadata(targetAnnotation).invoker(method, true)
                        .invoke(typeAnnotation));
            }
        }
        for (Method method : matchedType.getDeclaredMethods()) {
            params.put(method.getName(), getTypeMetadata(matchedType).invoker(method, true).invoke(annotation));
        }
        if (Map.class.equals(returnType)) {
            return Optional.of((T) params);
        }
        return Optional.of(JsonUtils.convertValue(params, returnType));
    }

    /**
     * Converts the annotation's attributes into the requested representation.
     */
    public static <T> T convertAnnotation(Annotation annotation, Class<? extends T> returnType) {
        return getAnnotationAs(annotation, annotation.annotationType(), returnType).orElseThrow();
    }

    /**
     * Returns whether the method or an overridden declaration has the requested direct or composed annotation.
     */
    public static boolean has(Class<? extends Annotation> annotationClass, Method method) {
        return getMethodAnnotation(method, annotationClass).isPresent();
    }

    /**
     * Returns whether the parameter directly carries the annotation or a composed annotation of that type.
     */
    public static boolean has(Class<? extends Annotation> annotationClass, Parameter parameter) {
        for (Annotation annotation : getAnnotations(parameter)) {
            if (isOrHas(annotation, annotationClass)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the field's direct or composed annotation, if present; composed matches retain the outer annotation
     * instance.
     */
    public static <A extends Annotation> Optional<A> getFieldAnnotation(Field f, Class<? extends Annotation> a) {
        return getTypeMetadata(f.getDeclaringClass()).fieldAnnotation(f, a);
    }

    /*
       Adopted from https://stackoverflow.com/questions/49105303/how-to-get-annotation-from-overridden-method-in-java/49164791

       Returns annotation or meta annotation.
    */
    /**
     * Returns the first matching direct or composed annotation in the executable's override hierarchy.
     */
    public static <A extends Annotation> Optional<A> getMethodAnnotation(Executable m, Class<? extends Annotation> a) {
        return getTypeMetadata(m.getDeclaringClass()).methodAnnotation(m, a);
    }

    /**
     * Returns matching annotations from the first declaration in the override hierarchy that supplies them.
     */
    public static <A extends Annotation> List<A> getMethodAnnotations(Executable m, Class<? extends Annotation> a) {
        return getTypeMetadata(m.getDeclaringClass()).methodAnnotations(m, a);
    }

    private static boolean isTimePropertyType(Class<?> propertyType) {
        return propertyType != null && (LocalDate.class.isAssignableFrom(propertyType)
                                        || LocalDateTime.class.isAssignableFrom(propertyType)
                                        || TemporalAccessor.class.isAssignableFrom(propertyType)
                                        || String.class.isAssignableFrom(propertyType));
    }

    private static String normalizePropertyPath(String propertyPath) {
        return Arrays.stream(propertyPath.replace('.', '/').split("/"))
                .filter(s -> !s.isBlank())
                .collect(Collectors.joining("/"));
    }

    private static String[] splitPropertyPath(String propertyPath) {
        String normalized = normalizePropertyPath(propertyPath);
        return normalized.isEmpty() ? new String[0] : normalized.split("/");
    }

    private static String remainingPropertyPath(String[] parts, int startIndex) {
        return Arrays.stream(parts).skip(startIndex).collect(Collectors.joining("/"));
    }

    @SuppressWarnings("unchecked")
    private static <A extends Annotation> Optional<A> resolveFieldAnnotation(Field f, Class<? extends Annotation> a) {
        return Optional.ofNullable((A) f.getAnnotation(a)).or(() -> getAnnotations(f).stream()
                .filter(metaAnnotation -> metaAnnotation.annotationType().isAnnotationPresent(a))
                .findFirst().map(hit -> (A) hit));
    }

    private static <A extends Annotation> Optional<A> resolveMethodAnnotation(Executable m, Class<? extends Annotation> a) {
        if (m instanceof Method method) {
            return getMethodOverrideHierarchy(method)
                    .map(candidate -> ReflectionUtils.<A>getTopLevelAnnotation(candidate, a))
                    .filter(Objects::nonNull).findFirst();
        }
        return Optional.ofNullable(ReflectionUtils.<A>getTopLevelAnnotation(m, a));
    }

    private static <A extends Annotation> List<A> resolveMethodAnnotations(Executable m, Class<? extends Annotation> a) {
        if (m instanceof Method method) {
            return getMethodOverrideHierarchy(method)
                    .map(candidate -> ReflectionUtils.<A>getTopLevelAnnotations(candidate, a))
                    .filter(annotations -> !annotations.isEmpty()).findFirst().orElseGet(List::of);
        }
        return ReflectionUtils.<A>getTopLevelAnnotations(m, a);
    }

    @SuppressWarnings("unchecked")
    private static <A extends Annotation> A getTopLevelAnnotation(AnnotatedElement m, Class<? extends Annotation> a) {
        return Optional.ofNullable((A) m.getAnnotation(a)).orElseGet(() -> (A) getAnnotations(m).stream()
                .filter(metaAnnotation -> metaAnnotation.annotationType().isAnnotationPresent(a)).findFirst()
                .orElse(null));
    }

    @SuppressWarnings("unchecked")
    private static <A extends Annotation> List<A> getTopLevelAnnotations(AnnotatedElement m,
                                                                         Class<? extends Annotation> a) {
        return Optional.ofNullable(m.getAnnotation(a)).map(v -> Stream.of((A) v))
                .orElseGet(() -> getAnnotations(m).stream()
                        .filter(metaAnnotation -> metaAnnotation.annotationType().isAnnotationPresent(a))
                        .map(v -> (A) v))
                .collect(toCollection(ArrayList::new));
    }

    private static boolean overrides(Executable a, Executable b) {
        int modsA = a.getModifiers(), modsB = b.getModifiers();
        if (Modifier.isPrivate(modsA) || Modifier.isPrivate(modsB)) {
            return false;
        }
        if (Modifier.isStatic(modsA) || Modifier.isStatic(modsB)) {
            return false;
        }
        if (Modifier.isFinal(modsB)) {
            return false;
        }
        if (compareAccess(modsA, modsB) < 0) {
            return false;
        }
        return (notPackageAccess(modsA) && notPackageAccess(modsB))
               || a.getDeclaringClass().getPackage().equals(b.getDeclaringClass().getPackage());
    }

    private static boolean notPackageAccess(int mods) {
        return (mods & ACCESS_MODIFIERS) != 0;
    }

    private static int compareAccess(int lhs, int rhs) {
        return compare(ACCESS_ORDER.indexOf(lhs & ACCESS_MODIFIERS), ACCESS_ORDER.indexOf(rhs & ACCESS_MODIFIERS));
    }

    /**
     * Copies all non-static fields between objects of the same runtime class and returns the target. Null inputs
     * leave the target unchanged; arrays return the source instead of copying elements.
     */
    @SneakyThrows
    public static <V> V copyFields(V source, V target) {
        if (target == null || source == null) {
            return target;
        }
        if (!source.getClass().equals(target.getClass())) {
            throw new IllegalArgumentException("Source and target class should be equal");
        }
        Class<?> type = source.getClass();
        if (type.isPrimitive() || type.isArray()) {
            return source;
        }
        for (Field field : getTypeMetadata(type).fields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                ensureAccessible(field).set(target, field.get(source));
            }
        }
        return target;
    }

    /**
     * Resolves a class name through the SDK's class lookup; throws {@link ClassNotFoundException} if unresolved.
     */
    @SneakyThrows
    public static Class<?> classForName(String type) {
        Class<?> result = classLookup(type).type();
        if (result != null) {
            return result;
        }
        throw new ClassNotFoundException(type);
    }

    /**
     * Resolves a class name, returning {@code defaultClass} when it cannot be resolved.
     */
    public static Class<?> classForName(String type, Class<?> defaultClass) {
        Class<?> result = classLookup(type).type();
        return result == null ? defaultClass : result;
    }

    /**
     * Returns whether the SDK's class lookup can resolve the supplied class name.
     */
    public static boolean classExists(String className) {
        return classLookup(className).type() != null;
    }

    /**
     * Resolves a unique registered simple or partial name to its class name. Canonical names, unknown identifiers,
     * {@code null} and generic signatures are returned unchanged. Generic signatures do not initiate class loading.
     * Name normalization shares the class-lookup cache; it never caches application-specific serialization aliases.
     *
     * @param name the serialized type identifier
     * @return its uniquely registered class name, or the original identifier if no normalization is needed
     */
    public static String resolveRegisteredTypeName(String name) {
        if (name == null) {
            return null;
        }
        ClassLookup lookup = classForNameCache.get(name);
        if (lookup == null) {
            if (name.contains("<")) {
                return name;
            }
            lookup = classForNameCache.computeIfAbsent(name, ReflectionUtils::computeClassLookup);
        }
        return lookup.normalizedName() == null ? name : lookup.normalizedName();
    }

    private static ClassLookup classLookup(String name) {
        ClassLookup result = classForNameCache.get(name);
        return result == null ? classForNameCache.computeIfAbsent(name, ReflectionUtils::computeClassLookup) : result;
    }

    private static ClassLookup computeClassLookup(String name) {
        Class<?> type = computeClassForName(name).orElse(null);
        if (type == null) {
            return ClassLookup.unknown;
        }
        String resolvedName = type.getName();
        return new ClassLookup(type, name.equals(resolvedName) || name.contains("<") ? null : resolvedName);
    }

    private record ClassLookup(Class<?> type, String normalizedName) {
        private static final ClassLookup unknown = new ClassLookup(null, null);
    }

    /**
     * Returns the class name after its last package or nested-class separator.
     */
    public static String getSimpleName(Class<?> c) {
        return getSimpleName(c.getName());
    }

    /**
     * Returns the final component of the package name.
     */
    public static String getSimpleName(Package p) {
        return p.getName().substring(p.getName().lastIndexOf('.') + 1);
    }

    /**
     * Returns the name after the last dot or dollar separator; null or blank names are rejected.
     */
    public static String getSimpleName(String fullyQualifiedName) {
        if (fullyQualifiedName == null || fullyQualifiedName.trim().isEmpty()) {
            throw new IllegalArgumentException("Fully qualified name cannot be null or empty");
        }
        int lastSeparatorIndex = Math.max(fullyQualifiedName.lastIndexOf('.'), fullyQualifiedName.lastIndexOf('$'));
        return (lastSeparatorIndex == -1) ? fullyQualifiedName : fullyQualifiedName.substring(lastSeparatorIndex + 1);
    }

    /**
     * Returns the loadable types from the generated application type registry.
     * <p>
     * The result is resolved once and uses the same class cache as {@link #classForName(String)}.
     */
    public static List<Class<?>> getRegisteredTypes() {
        return registeredTypesSupplier.get();
    }

    /**
     * Loads an exact binary class name without executing its static initializer or resolving serialization aliases.
     * Uses the supplied index-owning classloader. Intended for generated structural indexes;
     * the JVM owns class identity and {@link #getTypeMetadata(Class)} owns subsequent structural reflection.
     *
     * @throws ClassNotFoundException when the named class is unavailable
     */
    public static Class<?> loadClassWithoutInitialization(String binaryName, ClassLoader classLoader)
            throws ClassNotFoundException {
        return Class.forName(binaryName, false, classLoader);
    }

    @SneakyThrows
    private static Optional<Class<?>> computeClassForFqn(String type) {
        try {
            return Optional.of(Class.forName(type.split("<")[0]));
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Class<?>> computeClassForName(String name) {
        var fqnResult = classForFqnCache.apply(name);
        if (fqnResult.isPresent()) {
            return fqnResult;
        }
        return typeRegistrySupplier.get().getTypeName(name).flatMap(classForFqnCache);
    }
}
