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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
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
 *     <li>Handlers may wrap the value in {@code Optional}, then in {@code Future} or {@code CompletionStage}</li>
 *     <li>Handlers marked as {@code passive=true} are skipped</li>
 *     <li>Errors are reported at compile time with descriptive messages</li>
 * </ul>
 *
 * <h3>Example</h3>
 * <pre>{@code
 * @HandleQuery
 * UserProfile handle(GetUser query) {
 *     return Fluxzero.search(UserProfile.class).match(query.getUserId()).fetchFirstOrNull();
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
    private DeclaredType futureType, stageType, optionalType;

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        TypeMirror requestType = rawType(Request.class);
        futureType = rawType(Future.class);
        stageType = rawType(CompletionStage.class);
        optionalType = rawType(Optional.class);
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
        // Batch<?> may be Batch<String>. Its response List<T> must retain that unknown T, unlike Request<List<?>>.
        DeclaredType request = findSuperType(getTypeUtils().capture(payloadType), requestType);
        if (request == null || request.getTypeArguments().isEmpty()) {
            return;
        }

        TypeMirror expectedReturnType = request.getTypeArguments().getFirst();
        TypeMirror declaredReturnType = ((ExecutableType) method.asType()).getReturnType();
        DeclaredType async = findSuperType(declaredReturnType, futureType);
        if (async == null) {
            async = findSuperType(declaredReturnType, stageType);
        }
        TypeMirror handlerReturnType = unwrap(method, declaredReturnType, async, expectedReturnType);
        if (handlerReturnType == null) {
            return;
        }
        handlerReturnType = unwrap(method, handlerReturnType, findSuperType(handlerReturnType, optionalType),
                                   expectedReturnType);
        if (handlerReturnType == null) {
            return;
        }

        if (!getTypeUtils().isAssignable(handlerReturnType, expectedReturnType)
            && !(isGraphJsonCompatible(handlerReturnType, expectedReturnType)
                 && retainsResponseType(payloadType, request))) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR,
                    "Return type of request handler is invalid. Should be " + expectedReturnType,
                    method);
        }
    }

    // A concrete payload can't rely on a handler parameter to bind its erased type variables.
    private boolean retainsResponseType(TypeMirror payloadType, DeclaredType request) {
        if (!(payloadType instanceof DeclaredType payload)) {
            return true;
        }
        TypeElement element = (TypeElement) payload.asElement();
        DeclaredType contract = findSuperType(element.asType(), rawType(Request.class));
        if (contract == null || contract.getTypeArguments().isEmpty()) {
            return false;
        }
        if (getTypeUtils().isSameType(contract, request)) {
            return true;
        }
        if (contract.getTypeArguments().getFirst() instanceof TypeVariable variable
            && (element.getModifiers().contains(Modifier.ABSTRACT)
                || getTypeUtils().isSameType(variable.getUpperBound(), request.getTypeArguments().getFirst())
                || getTypeUtils().isSubtype(variable.getUpperBound(), rawType(JsonNode.class)))) {
            return true;
        }
        // A request can explicitly supply the runtime type, including an instance-specific binding.
        return ElementFilter.methodsIn(getElementUtils().getAllMembers(element)).stream()
                .anyMatch(m -> m.getSimpleName().contentEquals("responseType") && m.getParameters().isEmpty()
                               && !m.getEnclosingElement().equals(request.asElement()));
    }

    private TypeMirror unwrap(Element method, TypeMirror type, DeclaredType wrapper, TypeMirror expected) {
        if (wrapper == null) {
            return type;
        }
        if (wrapper.getTypeArguments().isEmpty()) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR, "Return type of request handler is invalid. Should be assignable to "
                                           + wrapper.asElement().getSimpleName() + "<" + expected + ">", method);
            return null;
        }
        return wrapper.getTypeArguments().getFirst();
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
        if (types.isSubtype(handler, rawType(Graph.class))
            && types.isSubtype(expected, rawType(JsonNode.class))) {
            return true;
        }
        // A collection is an exception to ordinary assignability only for actual Graph-to-JSON conversion.
        return types.isSubtype(handler, types.erasure(expected))
               && exposesCollectionElement(handler) && exposesCollectionElement(expected)
               && isGraphJsonCompatible(handler.getTypeArguments().getFirst(), expected.getTypeArguments().getFirst());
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
        if (type.getKind() != TypeKind.DECLARED && type.getKind() != TypeKind.TYPEVAR) {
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
