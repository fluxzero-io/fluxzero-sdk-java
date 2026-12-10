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
import javax.lang.model.element.TypeElement;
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
 * Without this check the mistake only surfaces when the application first uses the Model. The check covers the
 * methods a type declares itself; a category that clashes with an inherited deadline is still reported at runtime.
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
        Map<String, List<Element>> methodsByName = new LinkedHashMap<>();
        for (Element member : owner.getEnclosedElements()) {
            Deadline deadline = member.getKind() == ElementKind.METHOD ? member.getAnnotation(Deadline.class) : null;
            if (deadline != null) {
                methodsByName.computeIfAbsent(deadline.value(), name -> new ArrayList<>()).add(member);
            }
        }
        methodsByName.forEach((name, methods) -> {
            if (methods.size() > 1) {
                String message = duplicateName(owner.getQualifiedName().toString(), name, methods.stream()
                        .map(method -> method.getSimpleName() + "()").collect(Collectors.joining(", ")));
                methods.forEach(method -> processingEnv.getMessager()
                        .printMessage(Diagnostic.Kind.ERROR, message, method));
            }
        });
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
