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

package io.fluxzero.sdk.publishing.dataprotection;

import io.fluxzero.common.reflection.ReflectionUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Executable;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Structural declarations only. Consumer mode and application defaults belong to the invocation. */
enum DropPolicy {
    DROP, RETAIN, DEFAULT;

    static DropPolicy onCommand(Class<?> type) {
        return ReflectionUtils.getTypeMetadata(type).specializedMetadata(DropPolicy.class, DropPolicy::resolveCommand);
    }

    private static DropPolicy resolveCommand(Class<?> type) {
        DropPolicy policy = declaration(type);
        if (policy != DEFAULT) { return policy; }
        for (Package scope : ReflectionUtils.getPackageAndParentPackages(type.getPackage(), type.getModule())) {
            policy = declaration(scope);
            if (policy != DEFAULT) { return policy; }
        }
        return DEFAULT;
    }

    static DropPolicy onHandler(Executable method) {
        return ReflectionUtils.getTypeMetadata(method.getDeclaringClass())
                .specializedMetadata(Handlers.class, ignored -> new Handlers())
                .policies.computeIfAbsent(method, DropPolicy::declaration);
    }

    private static final class Handlers {
        final ConcurrentMap<Executable, DropPolicy> policies = new ConcurrentHashMap<>();
    }

    private static DropPolicy declaration(AnnotatedElement element) {
        return declaration(element, new HashSet<>());
    }

    private static DropPolicy declaration(AnnotatedElement element, Set<Class<? extends Annotation>> visited) {
        DropProtectedData direct = element.getAnnotation(DropProtectedData.class);
        if (direct != null) { return direct.disabled() ? RETAIN : DROP; }
        for (Annotation annotation : ReflectionUtils.getAnnotations(element)) {
            var type = annotation.annotationType();
            if (type.getModule() == Object.class.getModule() || !visited.add(type)) { continue; }
            DropPolicy nested = declaration(type, visited);
            if (nested != DEFAULT) {
                return ReflectionUtils.getAnnotationAttribute(annotation, "disabled", Boolean.class)
                        .map(disabled -> disabled ? RETAIN : DROP).orElse(nested);
            }
        }
        return DEFAULT;
    }
}
