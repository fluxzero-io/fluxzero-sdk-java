/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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
package io.fluxzero.sdk.modeling;

import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Embedded handlers authorize a change to their owning Model, never to a separate member stream. */
record EmbeddedModelPlan(Class<?> rootType, List<EntityMetadata.HandlerMethod> methods, boolean writes,
                         boolean lateDependencies) {
    private EmbeddedModelPlan(Class<?> root, List<EntityMetadata.HandlerMethod> methods, boolean writes) {
        this(root, methods, writes, open(root) || methods.stream().anyMatch(method -> !method.modelParameters().isEmpty()));
    }
    static boolean hasMembers(Class<?> root) { return !structure(root).types().isEmpty(); }

    /** The declared type of the root and of each of its members. */
    static List<Class<?>> entityTypes(Class<?> root) {
        List<Class<?>> result = new ArrayList<>(structure(root).types());
        result.add(root);
        return result;
    }

    /** See {@link AnnotatedEntityHolder#requireWithers(Class)}. */
    static void requireWithers(Class<?> root) {
        entityTypes(root).stream().filter(type -> !java.lang.reflect.Modifier.isAbstract(type.getModifiers()))
                .forEach(AnnotatedEntityHolder::requireWithers);
    }

    boolean dynamic() { return open(rootType); }

    private static boolean open(Class<?> root) {
        return structure(root).open();
    }

    boolean requiresStorageBoundary() {
        return dynamic() || structure(rootType).types().stream().anyMatch(type -> !EntityMetadata.of(type).assertionFields().isEmpty())
                || methods.stream().anyMatch(method -> method.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                || method.modelParameters().stream().anyMatch(EntityMetadata.ModelParameter::graphWrapped)
                || method.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL
                   && method.executable() instanceof java.lang.reflect.Method executable && executable.getReturnType() != void.class);
    }
    static final class MemberMessage extends DeserializingMessage implements HasEntity {
        private final Entity<?> entity;
        MemberMessage(DeserializingMessage original, Entity<?> entity) {
            super(original);
            this.entity = entity;
        }
        @Override public Entity<?> getEntity() { return entity; }
    }
    static List<EmbeddedModelPlan> compile(Class<?> payloadType, Collection<Class<?>> roots) {
        return compile(payloadType, roots, roots, roots);
    }

    static List<EmbeddedModelPlan> compile(Class<?> payloadType, Collection<Class<?>> roots,
                                           Collection<Class<?>> addressedRoots, Collection<Class<?>> writableRoots) {
        List<EmbeddedModelPlan> result = new ArrayList<>();
        for (Class<?> root : new LinkedHashSet<>(roots)) {
            Structure structure = structure(root);
            if (structure.types().isEmpty()) { continue; }
            List<EntityMetadata.HandlerMethod> methods = new ArrayList<>(structure.types().stream()
                    .flatMap(type -> EntityMetadata.of(type).handlerMethods().stream())
                    .filter(method -> EntityMetadata.acceptsPayload(method, payloadType)).distinct().toList());
            EntityMetadata.of(payloadType).applyMethods().stream().filter(method ->
                    method.executable() instanceof java.lang.reflect.Method executable
                    && structure.types().stream().anyMatch(type -> type.isAssignableFrom(executable.getReturnType())))
                    .forEach(methods::add);
            boolean dynamicRoot = addressedRoots.contains(root) && open(root);
            boolean writes = dynamicRoot && writableRoots.contains(root)
                    || methods.stream().anyMatch(m -> m.kind() != EntityMetadata.HandlerKind.ASSERT_LEGAL);
            boolean memberAssertion = EntityMetadata.of(payloadType).handlerMethods().stream()
                    .filter(method -> method.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL)
                    .anyMatch(method -> Arrays.stream(method.executable().getParameters())
                            .map(parameter -> Entity.class.isAssignableFrom(parameter.getType())
                                    ? ReflectionUtils.getCollectionElementType(parameter.getParameterizedType())
                                            .orElse(Object.class)
                                    : parameter.getType())
                            .anyMatch(parameter -> structure.types().stream().anyMatch(parameter::isAssignableFrom)));
            if (dynamicRoot || writes || memberAssertion || !methods.isEmpty() || structure.types().stream()
                    .anyMatch(type -> !EntityMetadata.of(type).assertionFields().isEmpty())) {
                result.add(new EmbeddedModelPlan(root, List.copyOf(methods), writes));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Returns whether the payload declares an {@code @Apply} method whose result is a member of a Model that the
     * payload addresses with a typed ID. Such a payload is a command of its own, although its result is not a Model.
     */
    static boolean declaresMemberApply(Class<?> payloadType) {
        return !EntityMetadata.of(payloadType).applyMethods().isEmpty()
               && declaresMemberApply(payloadType, MutationPlan.referencedModelTypes(payloadType));
    }

    /**
     * Returns whether the payload declares an {@code @Apply} method whose result is a member of one of the given
     * Models. Used for a payload that addresses its owner with an untyped ID: the Models an application registers
     * then stand in for the owner the payload does not name.
     */
    static boolean declaresMemberApply(Class<?> payloadType, Collection<Class<?>> modelTypes) {
        List<EntityMetadata.HandlerMethod> applies = EntityMetadata.of(payloadType).applyMethods();
        if (applies.isEmpty() || modelTypes.isEmpty()) {
            return false;
        }
        // a member that declares its own @Apply is not a command; its owner tracks the payloads it names
        return modelTypes.stream().map(EmbeddedModelPlan::structure)
                .filter(structure -> structure.types().stream().noneMatch(type -> type.isAssignableFrom(payloadType)))
                .anyMatch(structure -> applies.stream().anyMatch(
                        method -> method.executable() instanceof java.lang.reflect.Method executable
                                  && structure.types().stream()
                                          .anyMatch(type -> type.isAssignableFrom(executable.getReturnType()))));
    }

    /** Whether the {@code @Apply} method is declared by, or returns, a member of the given Model. */
    static boolean appliesToMember(EntityMetadata.HandlerMethod apply, Class<?> root) {
        return apply.executable() instanceof java.lang.reflect.Method method
               && structure(root).types().stream().anyMatch(type -> type.isAssignableFrom(method.getReturnType())
                                                                    || type.isAssignableFrom(method.getDeclaringClass()));
    }

    static List<EntityMetadata.HandlerMethod> methods(Class<?> root) {
        return structure(root).types().stream().flatMap(type -> EntityMetadata.of(type).handlerMethods().stream())
                .distinct().toList();
    }

    private static Structure structure(Class<?> root) {
        return ReflectionUtils.getTypeMetadata(root).specializedMetadata(Structure.class, Structure::new);
    }

    private record Structure(List<Class<?>> types, boolean open) {
        Structure(Class<?> root) { this(find(root)); }
        private Structure(List<Class<?>> types) {
            this(types, types.stream().anyMatch(type -> !type.isSealed()
                    && !java.lang.reflect.Modifier.isFinal(type.getModifiers())));
        }

        private static List<Class<?>> find(Class<?> root) {
            Set<Class<?>> visited = new LinkedHashSet<>();
            visited.add(root);
            Set<Class<?>> result = new LinkedHashSet<>();
            collect(root, visited, result);
            return List.copyOf(result);
        }

        private static void collect(Class<?> type, Set<Class<?>> visited, Set<Class<?>> result) {
            for (var property : ReflectionUtils.getTypeMetadata(type).annotatedProperties(Member.class)) {
                Class<?> propertyType = ReflectionUtils.getPropertyType(property);
                Class<?> member = Collection.class.isAssignableFrom(propertyType) || Map.class.isAssignableFrom(propertyType)
                        ? ReflectionUtils.getCollectionElementType(property).orElse(propertyType) : propertyType;
                result.add(member);
                collectMember(member, visited, result);
            }
        }

        private static void collectMember(Class<?> member, Set<Class<?>> visited, Set<Class<?>> result) {
            if (!visited.add(member)) { return; }
            collect(member, visited, result);
            if (member.isSealed()) {
                for (Class<?> subtype : member.getPermittedSubclasses()) {
                    result.add(subtype);
                    collectMember(subtype, visited, result);
                }
            }
        }
    }
}
