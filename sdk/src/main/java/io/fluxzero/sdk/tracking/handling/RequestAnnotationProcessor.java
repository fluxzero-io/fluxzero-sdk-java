/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.tracking.handling;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Future;


/**
 * Annotation processor that validates whether handler methods annotated with {@link HandleCommand}, {@link HandleQuery}
 * or {@link HandleCustom} correctly match the response type declared by a {@link Request} payload.
 * <p>
 * The processor enforces compile-time consistency between:
 * <ul>
 *     <li>The generic type {@code R} in {@code Request<R>}</li>
 *     <li>The actual return type of the handler method (or {@code Future<R>})</li>
 * </ul>
 *
 * <h2>Validation Rules</h2>
 * <ul>
 *     <li>If a handler method accepts a {@code Request<R>} as a parameter, its return type must match {@code R}</li>
 *     <li>Asynchronous handlers that return {@code Future<R>} are also supported</li>
 *     <li>Handlers marked as {@code passive=true} are skipped</li>
 *     <li>Errors are reported at compile time with descriptive messages</li>
 * </ul>
 *
 * <h3>Example</h3>
 * <pre>{@code
 * @HandleQuery
 * UserProfile handle(GetUser query) {
 *     return Fluxzero.search(UserProfile.class).match(query.getUserId(), "userId").fetchFirstOrNull();
 * }
 * }</pre>
 *
 * <p>
 * If the method were to return e.g. {@code String} instead of {@code UserProfile}, a compile-time error would be raised.
 *
 * <h3>Supported Annotations</h3>
 * <ul>
 *     <li>{@link HandleCommand}</li>
 *     <li>{@link HandleQuery}</li>
 *     <li>{@link HandleCustom}</li>
 * </ul>
 */
@SupportedAnnotationTypes({
        "io.fluxzero.sdk.tracking.handling.HandleQuery",
        "io.fluxzero.sdk.tracking.handling.HandleCommand",
        "io.fluxzero.sdk.tracking.handling.HandleCustom"})
public class RequestAnnotationProcessor extends AbstractProcessor {
    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        TypeMirror requestType = getTypeUtils().erasure(getElementUtils().getTypeElement(
                "io.fluxzero.sdk.tracking.handling.Request").asType());
        for (TypeElement annotation : annotations) {
            for (Element method : roundEnv.getElementsAnnotatedWith(annotation)) {
                validateMethod(method, requestType);
            }
        }
        return false;
    }

    protected void validateMethod(Element method, TypeMirror requestType) {
        if (isPassive(method)) {
            return;
        }
        var classType = method.getEnclosingElement().asType();
        if (getTypeUtils().isAssignable(classType, requestType)) {
            //request handles itself
            validateReturnType(method, classType, requestType);
        } else {
            for (TypeMirror p : ((ExecutableType) method.asType()).getParameterTypes()) {
                validateReturnType(method, p, requestType);
            }
        }
    }

    protected void validateReturnType(Element method, TypeMirror payloadType, TypeMirror requestType) {
        if (findSuperType(payloadType, requestType) instanceof DeclaredType declaredRequest) {
            List<? extends TypeMirror> typeArguments = declaredRequest.getTypeArguments();
            if (typeArguments.isEmpty()) {
                return;
            }

            TypeMirror expectedReturnType = typeArguments.getFirst();
            TypeMirror handlerReturnType = ((ExecutableType) method.asType()).getReturnType();

            {
                //check for Future<R>
                TypeMirror futureType = getElementUtils().getTypeElement(Future.class.getCanonicalName()).asType();
                if (getTypeUtils().isAssignable(getTypeUtils().erasure(handlerReturnType),
                                                getTypeUtils().erasure(futureType))) {
                    List<? extends TypeMirror> futureTypeArgs = ((DeclaredType) handlerReturnType).getTypeArguments();
                    if (futureTypeArgs.isEmpty()) {
                        processingEnv.getMessager().printMessage(
                                Diagnostic.Kind.ERROR,
                                "Return type of request handler is invalid. Should be assignable to Future<"
                                + expectedReturnType + ">",
                                method);
                        return;
                    }
                    handlerReturnType = futureTypeArgs.getFirst();
                }
            }

            {
                //check for Optional<R>
                TypeMirror optionalType = getElementUtils().getTypeElement(Optional.class.getCanonicalName()).asType();
                if (getTypeUtils().isAssignable(getTypeUtils().erasure(handlerReturnType),
                                                getTypeUtils().erasure(optionalType))) {
                    List<? extends TypeMirror> wrapperTypeArgs = ((DeclaredType) handlerReturnType).getTypeArguments();
                    if (wrapperTypeArgs.isEmpty()) {
                        processingEnv.getMessager().printMessage(
                                Diagnostic.Kind.ERROR,
                                "Return type of request handler is invalid. Should be assignable to Optional<"
                                + expectedReturnType + ">",
                                method);
                        return;
                    }
                    handlerReturnType = wrapperTypeArgs.getFirst();
                }
            }

            if (!getTypeUtils().isAssignable(handlerReturnType, expectedReturnType)
                && !isGraphJsonCompatible(
                        handlerReturnType,
                        expectedReturnType)) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "Return type of request handler is invalid. Should be " + expectedReturnType,
                        method);
            }
        }
    }

    /**
     * A Graph is an intentional JSON response representation: the central serializer emits its recursively composed
     * model document. Permit that representation behind an explicitly JSON-typed request contract while retaining the
     * ordinary exact request return-type validation for every non-JSON response.
     */
    private boolean isGraphJsonCompatible(
            TypeMirror handlerType,
            TypeMirror expectedType) {
        if (!(handlerType instanceof DeclaredType handler)
            || !(expectedType instanceof DeclaredType expected)) {
            return false;
        }
        var types = getTypeUtils();
        TypeMirror graphType = getElementUtils()
                .getTypeElement(
                        io.fluxzero.sdk.modeling.Graph.class
                                .getCanonicalName())
                .asType();
        TypeMirror jsonNodeType = getElementUtils()
                .getTypeElement(
                        com.fasterxml.jackson.databind.JsonNode.class
                                .getCanonicalName())
                .asType();
        if (types.isAssignable(
                    types.erasure(handler),
                    types.erasure(graphType))
            && types.isAssignable(
                    types.erasure(expected),
                    types.erasure(jsonNodeType))) {
            return true;
        }
        List<? extends TypeMirror> handlerArguments =
                handler.getTypeArguments();
        List<? extends TypeMirror> expectedArguments =
                expected.getTypeArguments();
        TypeMirror collectionType = getElementUtils()
                .getTypeElement(Collection.class.getCanonicalName())
                .asType();
        return !handlerArguments.isEmpty()
               && handlerArguments.size()
                  == expectedArguments.size()
               && types.isAssignable(
                       types.erasure(handler),
                       types.erasure(collectionType))
               && types.isAssignable(
                       types.erasure(expected),
                       types.erasure(collectionType))
               && types.isAssignable(
                       types.erasure(handler),
                       types.erasure(expected))
               && java.util.stream.IntStream
                       .range(0, handlerArguments.size())
                       .allMatch(index ->
                               types.isAssignable(
                                       handlerArguments.get(index),
                                       expectedArguments.get(index))
                               || isGraphJsonCompatible(
                                       handlerArguments.get(index),
                                       expectedArguments.get(index)));
    }

    private TypeMirror findSuperType(TypeMirror type, TypeMirror target) {
        return findSuperType(type, target, new HashMap<>());
    }

    private TypeMirror findSuperType(TypeMirror type, TypeMirror target, Map<TypeVariable, TypeMirror> typeVarMap) {
        Types types = getTypeUtils();

        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return null;
        }

        DeclaredType declaredType = (DeclaredType) type;
        TypeElement element = (TypeElement) declaredType.asElement();

        if (types.isSameType(types.erasure(type), types.erasure(target))) {
            return reifyType(declaredType, typeVarMap);
        }

        // Build map of type vars in this level
        List<? extends TypeMirror> typeArgs = declaredType.getTypeArguments();
        List<? extends TypeParameterElement> typeParams = element.getTypeParameters();
        Map<TypeVariable, TypeMirror> newMap = new HashMap<>(typeVarMap);
        for (int i = 0; i < Math.min(typeParams.size(), typeArgs.size()); i++) {
            TypeVariable variable = (TypeVariable) typeParams.get(i).asType();
            newMap.put(variable, resolveTypeVar(typeArgs.get(i), typeVarMap));
        }

        // Check interfaces
        for (TypeMirror iface : element.getInterfaces()) {
            TypeMirror resolved = findSuperType(iface, target, newMap);
            if (resolved != null) {
                return resolved;
            }
        }

        // Check superclass
        TypeMirror superclass = element.getSuperclass();
        if (superclass.getKind() != TypeKind.NONE) {
            return findSuperType(superclass, target, newMap);
        }
        return null;
    }

    private TypeMirror resolveTypeVar(TypeMirror type, Map<TypeVariable, TypeMirror> map) {
        if (type instanceof TypeVariable var) {
            return map.getOrDefault(var, getObjectType());
        } else {
            return type;
        }
    }

    private DeclaredType reifyType(DeclaredType type, Map<TypeVariable, TypeMirror> map) {
        List<? extends TypeMirror> args = type.getTypeArguments();
        List<TypeMirror> resolvedArgs = new ArrayList<>();
        for (TypeMirror arg : args) {
            resolvedArgs.add(resolveTypeVar(arg, map));
        }
        return getTypeUtils().getDeclaredType((TypeElement) type.asElement(), resolvedArgs.toArray(new TypeMirror[0]));
    }

    private TypeMirror getObjectType() {
        return getElementUtils().getTypeElement("java.lang.Object").asType();
    }

    @SuppressWarnings("RedundantIfStatement")
    private boolean isPassive(Element method) {
        if (Optional.ofNullable(method.getAnnotation(HandleCommand.class))
                .map(HandleCommand::passive).orElse(false)) {
            return true;
        }
        if (Optional.ofNullable(method.getAnnotation(HandleQuery.class))
                .map(HandleQuery::passive).orElse(false)) {
            return true;
        }
        if (Optional.ofNullable(method.getAnnotation(HandleCustom.class))
                .map(HandleCustom::passive).orElse(false)) {
            return true;
        }
        return false;
    }

    private Types getTypeUtils() {
        return processingEnv.getTypeUtils();
    }

    private Elements getElementUtils() {
        return processingEnv.getElementUtils();
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }
}
