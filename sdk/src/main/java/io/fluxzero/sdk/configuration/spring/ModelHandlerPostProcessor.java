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

package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelCommitHandlerRegistry;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.MethodMetadata;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.core.type.filter.TypeFilter;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Discovers independent models and self-applying model command types within Spring component-scan boundaries.
 * <p>
 * Discovered types are registered as {@link FluxzeroPrototype Fluxzero prototypes}, just like self-tracking payloads.
 * Their automatic command handlers therefore use the asynchronous tracker infrastructure and never turn publishing
 * from the same application into local command handling. A discovered command only becomes a handler when its locally
 * registered model chain contains a reachable model {@link Apply @Apply}. An interceptor with a dynamically typed
 * result is also tracked because its concrete output can only be known during command handling.
 * A command whose {@code @Apply} returns a {@link io.fluxzero.sdk.modeling.Member member} is discovered when it
 * addresses the owning Model with a typed ID, or when a Model of the same component scan holds that member. In the
 * latter case the command stays out if an {@link Aggregate} of the scan holds the member as well: it may be a command
 * of that aggregate, which another application handles.
 */
public class ModelHandlerPostProcessor extends ComponentScanPrototypePostProcessor {

    @Override
    protected Class<Model> getTargetAnnotation() {
        return Model.class;
    }

    @Override
    protected String getBeanNameSuffix() {
        return "$$ModelHandler";
    }

    /**
     * Names of scanned classes that only matched because an {@code @Apply} method returns a type that is not a Model.
     * Whether that type is a member of an addressed Model is known once the class is loaded.
     */
    private final Set<String> memberApplyCandidates = ConcurrentHashMap.newKeySet();
    private final Set<String> aggregates = ConcurrentHashMap.newKeySet();

    @Override
    protected TypeFilter getTargetTypeFilter() {
        return (metadataReader, metadataReaderFactory) -> {
            AnnotationMetadata metadata = metadataReader.getAnnotationMetadata();
            if (metadata.hasAnnotation(Model.class.getName())
                || metadata.hasMetaAnnotation(Model.class.getName())) {
                return true;
            }
            if (isAggregate(metadata)) { aggregates.add(metadata.getClassName()); }
            var applies = metadata.getAnnotatedMethods(Apply.class.getName());
            if (applies.stream()
                        .anyMatch(method -> {
                            if (mayContainModels(method.getReturnTypeName())) {
                                return true;
                            }
                            try {
                                AnnotationMetadata resultMetadata =
                                        metadataReaderFactory.getMetadataReader(method.getReturnTypeName())
                                                .getAnnotationMetadata();
                                return resultMetadata.hasAnnotation(Model.class.getName())
                                       || resultMetadata.hasMetaAnnotation(Model.class.getName());
                            } catch (IOException ignored) {
                                return false;
                            }
                        })
                || metadata.hasAnnotatedMethods(InterceptApply.class.getName())) {
                return true;
            }
            if (applies.stream()
                    .map(MethodMetadata::getReturnTypeName)
                    .anyMatch(result -> result.contains(".") && !result.startsWith("java.")
                                        && !isAggregate(result, metadataReaderFactory))) {
                memberApplyCandidates.add(metadata.getClassName());
                return true;
            }
            return false;
        };
    }

    /**
     * Whether an apply with this result may concern models without naming one as its return type. This is only known
     * once the class is loaded, see {@link #isTargetType}.
     */
    private static boolean mayContainModels(String returnType) {
        return returnType.startsWith("java.") && !returnType.equals(Object.class.getName())
               || returnType.startsWith("kotlin.") || returnType.endsWith("[]")
               || returnType.indexOf('.') < 0 && !returnType.equals(void.class.getName())
               || returnType.equals(Graph.class.getName()) || returnType.equals(Entity.class.getName());
    }

    @Override
    protected Stream<Class<?>> expandCandidateTypes(List<Class<?>> candidates, List<String> basePackages,
                                                     ComponentScan componentScan, BeanDefinitionRegistry registry,
                                                     ResourceLoader resourceLoader) {
        // A command with an untyped owner ID names no owner. The Models of the same scan are its possible owners.
        List<Class<?>> models = candidates.stream()
                .filter(type -> !memberApplyCandidates.contains(type.getName()) && EntityMetadata.of(type).isModel())
                .toList();
        List<Class<?>> legacyOwners = memberApplyCandidates.isEmpty() ? List.of() : aggregates.stream()
                .<Class<?>>map(name -> loadIfPossible(name, resourceLoader)).filter(Objects::nonNull).toList();
        // Only the filter above is imprecise about applies. Other candidates were selected by the application.
        return candidates.stream().filter(type -> memberApplyCandidates.contains(type.getName())
                ? declaresMemberApply(type, models, legacyOwners)
                : isTargetType(type) || EntityMetadata.of(type).handlerMethods().stream()
                        .noneMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY));
    }

    /**
     * A class that only matched on the shape of its {@code @Apply} result, such as a command of a legacy aggregate,
     * was not part of this scan before members were discovered. When it cannot be inspected it stays out, as before.
     */
    private static boolean declaresMemberApply(Class<?> type, List<Class<?>> models, List<Class<?>> legacyOwners) {
        try {
            return ModelCommitHandlerRegistry.declaresMemberApply(type)
                   || ModelCommitHandlerRegistry.declaresMemberApply(type, models)
                      && !ModelCommitHandlerRegistry.declaresMemberApply(type, legacyOwners);
        } catch (LinkageError | TypeNotPresentException e) {
            return false;
        }
    }

    private static boolean isAggregate(AnnotationMetadata metadata) {
        return metadata.hasAnnotation(Aggregate.class.getName()) || metadata.hasMetaAnnotation(Aggregate.class.getName());
    }

    private static boolean isAggregate(String className, MetadataReaderFactory metadata) {
        try {
            return isAggregate(metadata.getMetadataReader(className).getAnnotationMetadata());
        } catch (IOException e) {
            return false;
        }
    }

    private static Class<?> loadIfPossible(String className, ResourceLoader resourceLoader) {
        try {
            return ClassUtils.forName(className, resourceLoader.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    @Override
    protected boolean skipUnloadable(String className) {
        return memberApplyCandidates.contains(className);
    }

    @Override
    protected boolean isTargetType(Class<?> type) {
        EntityMetadata metadata = EntityMetadata.of(type);
        return metadata.isModel() || metadata.handlerMethods().stream()
                .anyMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                                     || handler.kind() == EntityMetadata.HandlerKind.APPLY
                                        && (!handler.targetModelTypes().isEmpty() || handler.collectionApplyResult()
                                            || handler.unsupportedApplyResult()))
               || ModelCommitHandlerRegistry.declaresMemberApply(type);
    }

}
