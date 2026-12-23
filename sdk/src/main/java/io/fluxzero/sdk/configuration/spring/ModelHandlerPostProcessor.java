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

import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelCommitHandlerRegistry;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.filter.TypeFilter;

import java.io.IOException;
import java.util.List;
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
 * addresses the owning Model with a typed ID, or when a Model of the same component scan holds that member.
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

    @Override
    protected TypeFilter getTargetTypeFilter() {
        return (metadataReader, metadataReaderFactory) -> {
            AnnotationMetadata metadata = metadataReader.getAnnotationMetadata();
            if (metadata.hasAnnotation(Model.class.getName())
                || metadata.hasMetaAnnotation(Model.class.getName())) {
                return true;
            }
            var applies = metadata.getAnnotatedMethods(Apply.class.getName());
            if (applies.stream()
                        .anyMatch(method -> {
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
                    .anyMatch(method -> method.getReturnTypeName().contains(".")
                                        && !method.getReturnTypeName().startsWith("java."))) {
                memberApplyCandidates.add(metadata.getClassName());
                return true;
            }
            return false;
        };
    }

    @Override
    protected Stream<Class<?>> expandCandidateTypes(List<Class<?>> candidates, List<String> basePackages,
                                                     ComponentScan componentScan,
                                                     BeanDefinitionRegistry registry,
                                                     ResourceLoader resourceLoader) {
        // a command with an untyped owner ID names no owner; the Models of the same scan are its possible owners
        List<Class<?>> models = candidates.stream()
                .filter(type -> !memberApplyCandidates.contains(type.getName()) && EntityMetadata.of(type).isModel())
                .toList();
        return candidates.stream().filter(type -> !memberApplyCandidates.contains(type.getName())
                                                  || declaresMemberApply(type, models));
    }

    /**
     * A class that only matched on the shape of its {@code @Apply} result, such as a command of a legacy aggregate,
     * was not part of this scan before members were discovered. When it cannot be inspected it stays out, as before.
     */
    private static boolean declaresMemberApply(Class<?> type, List<Class<?>> models) {
        try {
            return ModelCommitHandlerRegistry.declaresMemberApply(type)
                   || ModelCommitHandlerRegistry.declaresMemberApply(type, models);
        } catch (LinkageError | TypeNotPresentException e) {
            return false;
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
                                        && !handler.targetModelTypes().isEmpty())
               || ModelCommitHandlerRegistry.declaresMemberApply(type);
    }

}
