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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.sdk.modeling.Graph;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.Collection;
import java.util.List;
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
        // Preserve the unknown type of GetBatch<?> when its contract is Request<List<T>>.
        DeclaredType declaredRequest = findSuperType(getTypeUtils().capture(payloadType), requestType);
        if (declaredRequest != null) {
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
                && !isGraphJsonCompatible(handlerReturnType, expectedReturnType,
                                          runtimeResponseType(payloadType, expectedReturnType), false)) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "Return type of request handler is invalid. Should be " + expectedReturnType,
                        method);
            }
        }
    }

    // A concrete payload can't rely on a handler parameter to bind its erased type variables, so the runtime only knows
    // the response type in its own declaration. A subtype may still bind an abstract payload's direct response variable.
    private TypeMirror runtimeResponseType(TypeMirror payloadType, TypeMirror expectedType) {
        TypeElement element = (TypeElement) getTypeUtils().asElement(payloadType);
        DeclaredType contract = findSuperType(element.asType(), rawType(Request.class));
        if (contract == null || contract.getTypeArguments().isEmpty()) {
            return getTypeUtils().getNoType(TypeKind.NONE);
        }
        TypeMirror response = contract.getTypeArguments().getFirst();
        if (response instanceof TypeVariable && element.getModifiers().contains(Modifier.ABSTRACT)) {
            return expectedType;
        }
        // A request can explicitly supply the runtime type, including an instance-specific binding.
        return ElementFilter.methodsIn(getElementUtils().getAllMembers(element)).stream()
                .anyMatch(m -> m.getSimpleName().contentEquals("responseType") && m.getParameters().isEmpty()
                               && !m.getEnclosingElement().equals(contract.asElement())) ? expectedType : response;
    }

    /**
     * A Graph is an intentional JSON response representation: the central serializer emits its recursively composed
     * model document. Permit that representation behind an explicitly JSON-typed request contract while retaining the
     * ordinary exact request return-type validation for every non-JSON response.
     * <p>
     * The runtime must convert the Graph to its own view of the response type, and the resulting object document must
     * satisfy the type expected by the caller. In a collection an absent model can become a JSON null node of the
     * runtime element type, so there that type itself must satisfy the caller.
     */
    private boolean isGraphJsonCompatible(
            TypeMirror handlerType, TypeMirror expectedType, TypeMirror runtimeType, boolean element) {
        if (runtimeType instanceof TypeVariable variable) {
            return isGraphJsonCompatible(handlerType, expectedType, variable.getUpperBound(), element);
        }
        if (!(handlerType instanceof DeclaredType handler)
            || !(expectedType instanceof DeclaredType expected)
            || !(runtimeType instanceof DeclaredType runtime)) {
            return false;
        }
        var types = getTypeUtils();
        if (types.isSubtype(handler, rawType(Graph.class))) {
            return types.isSubtype(expected, rawType(JsonNode.class))
                   && types.isSubtype(runtime, rawType(JsonNode.class))
                   && types.isSubtype(rawType(ObjectNode.class), types.erasure(runtime))
                   && types.isSubtype(element ? runtime : rawType(ObjectNode.class), expected);
        }
        // A collection is an exception to ordinary assignability only for actual Graph-to-JSON conversion.
        return types.isSubtype(handler, types.erasure(expected))
               && exposesCollectionElement(handler) && exposesCollectionElement(expected)
               && exposesCollectionElement(runtime)
               && isGraphJsonCompatible(
                       handler.getTypeArguments().getFirst(), expected.getTypeArguments().getFirst(),
                       runtime.getTypeArguments().getFirst(), true);
    }

    private boolean exposesCollectionElement(DeclaredType type) {
        if (type.getTypeArguments().size() != 1) {
            return false;
        }
        DeclaredType collection = findSuperType(type, rawType(Collection.class));
        return collection != null && !collection.getTypeArguments().isEmpty()
               && getTypeUtils().isSameType(collection.getTypeArguments().getFirst(), type.getTypeArguments().getFirst());
    }

    private DeclaredType rawType(Class<?> type) {
        return (DeclaredType) getTypeUtils().erasure(getElementUtils().getTypeElement(type.getCanonicalName()).asType());
    }

    // Walk the instantiated supertypes so the compiler substitutes nested arguments at each step.
    private DeclaredType findSuperType(TypeMirror type, TypeMirror rawTarget) {
        Types types = getTypeUtils();
        if (type.getKind() != TypeKind.DECLARED) {
            return null;
        }
        if (type instanceof DeclaredType declared) {
            TypeMirror rawType = types.erasure(type);
            if (types.isSameType(rawType, rawTarget)) {
                return declared;
            }
            if (!types.isSubtype(rawType, rawTarget)) {
                return null;
            }
            TypeElement element = (TypeElement) declared.asElement();
            if (declared.getTypeArguments().isEmpty() && types.isSameType(declared, rawType)
                && !types.isSameType(declared, element.asType())
                && types.isSameType(rawTarget, rawType(Request.class))) {
                return rawRequestContract(element, rawTarget);
            }
        }
        for (TypeMirror parent : types.directSupertypes(type)) {
            DeclaredType result = findSuperType(parent, rawTarget);
            if (result != null) {
                return result;
            }
        }
        return null;
    }

    // A raw intermediate type erases even a fixed Request<String>. Keep that contract and the existing
    // Object fallback for an unbound Request<T>. A directly raw Request still has no response to check.
    private DeclaredType rawRequestContract(TypeElement element, TypeMirror rawTarget) {
        DeclaredType contract = findSuperType(element.asType(), rawTarget);
        if (contract != null && !contract.getTypeArguments().isEmpty()
            && contract.getTypeArguments().getFirst().getKind() == TypeKind.TYPEVAR) {
            return getTypeUtils().getDeclaredType((TypeElement) contract.asElement(), rawType(Object.class));
        }
        return contract;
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
