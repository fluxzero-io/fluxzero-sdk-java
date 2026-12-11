/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.scheduling;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Annotation processor that rejects a type declaring more than one {@link Deadline} method with the same category.
 * <p>
 * The category of a deadline identifies its stored state and its schedule, so every deadline of a Model needs its
 * own.
 * Without this check the mistake only surfaces when the application first uses the Model. Deadlines inherited from
 * superclasses and interfaces are included when the type declares a deadline of its own; a type that only inherits
 * deadlines is still checked at runtime.
 *
 * <h2>Example</h2>
 * <pre>{@code
 * @Deadline("reminder") SendReminder reminder() { ... }
 * @Deadline("expiry") ExpireOrder expiry() { ... }
 * }</pre>
 */
@SupportedAnnotationTypes("io.fluxzero.sdk.scheduling.Deadline")
public class DeadlineProcessor extends AbstractProcessor {
    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        Set<TypeElement> owners = new LinkedHashSet<>();
        for (TypeElement annotation : annotations) {
            for (Element method : roundEnv.getElementsAnnotatedWith(annotation)) {
                if (method.getKind() == ElementKind.METHOD
                    && method.getEnclosingElement() instanceof TypeElement owner) {
                    owners.add(owner);
                }
            }
        }
        owners.forEach(this::validate);
        return false;
    }

    private void validate(TypeElement owner) {
        Map<String, List<ExecutableElement>> methodsByCategory = new LinkedHashMap<>();
        List<ExecutableElement> seen = new ArrayList<>();
        collect(owner, owner, seen, new LinkedHashSet<>(), methodsByCategory);
        methodsByCategory.forEach((category, methods) -> {
            List<ExecutableElement> own = methods.stream().filter(m -> m.getEnclosingElement().equals(owner)).toList();
            boolean sameSupertype = methods.stream().map(Element::getEnclosingElement).distinct().count() == 1;
            if (methods.size() < 2 || (own.isEmpty() && sameSupertype)) {
                return; // nothing to report, or already reported on the supertype that declares them all
            }
            String message = duplicateName(owner.getQualifiedName().toString(), category, methods.stream()
                    .map(m -> (m.getEnclosingElement().equals(owner) ? ""
                            : m.getEnclosingElement().getSimpleName() + ".") + m.getSimpleName() + "()")
                    .collect(Collectors.joining(", ")));
            if (own.isEmpty()) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, owner);
            } else {
                own.forEach(m -> processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, m));
            }
        });
    }

    /**
     * Collects the deadline methods of a type and its supertypes. A method that is overridden counts once, as the
     * overriding method, with the category of the most specific declaration that carries the annotation.
     */
    private void collect(TypeElement owner, TypeElement type, List<ExecutableElement> seen, Set<TypeElement> visited,
                         Map<String, List<ExecutableElement>> methodsByCategory) {
        if (!visited.add(type)) {
            return;
        }
        for (Element member : type.getEnclosedElements()) {
            if (member.getKind() != ElementKind.METHOD || member.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            ExecutableElement method = (ExecutableElement) member;
            Deadline deadline = method.getAnnotation(Deadline.class);
            ExecutableElement overrider = seen.stream().filter(
                    s -> processingEnv.getElementUtils().overrides(s, method, owner)).findFirst().orElse(null);
            if (overrider == null) {
                seen.add(method);
                if (deadline != null) {
                    methodsByCategory.computeIfAbsent(deadline.value(), c -> new ArrayList<>()).add(method);
                }
            } else if (deadline != null && methodsByCategory.values().stream().noneMatch(m -> m.contains(overrider))) {
                methodsByCategory.computeIfAbsent(deadline.value(), c -> new ArrayList<>()).add(overrider);
            }
        }
        List<TypeMirror> supertypes = new ArrayList<>();
        supertypes.add(type.getSuperclass());
        supertypes.addAll(type.getInterfaces());
        for (TypeMirror supertype : supertypes) {
            if (processingEnv.getTypeUtils().asElement(supertype) instanceof TypeElement element) {
                collect(owner, element, seen, visited, methodsByCategory);
            }
        }
    }

    /**
     * Returns the message for a type that declares several deadlines under one category.
     *
     * @param type    name of the declaring type
     * @param name    the category that is used more than once
     * @param methods the conflicting methods, comma separated
     */
    public static String duplicateName(String type, String name, String methods) {
        return ("%s declares more than one @Deadline with category \"%s\": %s. Give each its own category, for "
                + "example @Deadline(\"reminder\"). Only one deadline of a Model can use the default category. The "
                + "category identifies the stored deadline, so keep the category of a deadline that is already in use.")
                .formatted(type, name, methods);
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }
}
