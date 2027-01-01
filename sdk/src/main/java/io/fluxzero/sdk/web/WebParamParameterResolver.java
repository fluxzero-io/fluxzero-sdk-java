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

package io.fluxzero.sdk.web;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ParameterRegistry;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static io.fluxzero.sdk.web.DefaultWebRequestContext.getWebRequestContext;
import static io.fluxzero.common.ObjectUtils.isBlank;

/**
 * Resolves method parameters in web handler methods based on meta-annotations derived from {@link WebParam}.
 *
 * <p>This resolver targets parameters in methods that handle {@link MessageType#WEBREQUEST} messages.
 * It looks for parameters annotated with a concrete annotation that is itself meta-annotated with {@code @WebParam},
 * such as {@code @PathParam}, {@code @QueryParam}, or other custom parameter annotations used in web APIs.
 *
 * <p>The resolver extracts the desired parameter value from the associated {@link WebRequestContext}
 * using the rules and source defined by the meta-annotation (e.g. from the path, query string, or headers).
 *
 * <p>To determine the parameter name to resolve, the following resolution strategy is used:
 * <ul>
 *   <li>If {@code @WebParam.value()} is set, it is used directly.</li>
 *   <li>Otherwise, if Java parameter names are available (compiled with {@code -parameters}) or if the method was compiled from Kotlin source, the parameter name is used.</li>
 *   <li>If neither is available, the name is resolved from a generated {@link ParameterRegistry} class.</li>
 * </ul>
 *
 * <p>The value is converted to the declared type of the parameter, including its type arguments: a {@code Set<UserId>}
 * contains {@code UserId} objects. Such a collection receives every value of a repeated query parameter, header or
 * form field; an array receives only the first. A blank text in a collection may become {@code null}. Elements of a
 * multipart field can be {@link WebFormPart}, {@code String}, {@code byte[]} or {@code InputStream}.
 *
 * <p>If the parameter cannot be found in the request, {@code null} is returned. A primitive parameter cannot receive
 * {@code null}: its absence, and a value that cannot be read as the declared type, is rejected with a
 * {@link ValidationException} that names the parameter, which the default response mapper answers with 400 Bad
 * Request. Declare a wrapper type such as {@code Integer} to make a parameter optional.
 *
 * @see WebRequest
 * @see io.fluxzero.common.api.Metadata
 * @see WebParam
 * @see WebParameterSource
 */
@AllArgsConstructor
public class WebParamParameterResolver implements ParameterResolver<HasMessage> {

    /**
     * Resolves the parameter value from a {@link WebRequestContext} using the metadata provided by a
     * parameter annotation that is meta-annotated with {@link WebParam}.
     *
     * <p>The parameter name is determined based on the annotation value, Java reflection, or a generated
     * {@link ParameterRegistry}, and the value is extracted from the request using the declared
     * {@link WebParameterSource} (e.g. QUERY, PATH, HEADER).
     *
     * @param p the method parameter to resolve
     * @param methodAnnotation the handler method annotation (not used here)
     * @return a function that resolves the argument from the incoming {@link HasMessage}
     */
    @Override
    public Function<HasMessage, Object> resolve(Parameter p, Annotation methodAnnotation) {
        return m -> {
            WebRequestContext context = getWebRequestContext((DeserializingMessage) m);
            Optional<ParamField> field = ReflectionUtils.getAnnotationAs(p, WebParam.class, ParamField.class);
            if (field.isEmpty()) {
                return null;
            }
            ParamField f = field.get();
            String name = parameterName(p, f);
            ParameterValue parameterValue = context.getParameter(name, f.getType());
            Object result;
            try {
                result = parameterValue == null ? null
                        : parameterValue.as(p.getParameterizedType(), p.getType());
            } catch (RuntimeException e) {
                // The caller sent a value that cannot be read as the declared type.
                throw invalidParameter(f.getType(), name, "invalid");
            }
            if (result == null && p.getType().isPrimitive()) {
                // A primitive cannot represent an absent value; declare a wrapper type to make it optional.
                throw invalidParameter(f.getType(), name, "required");
            }
            return result;
        };
    }

    /**
     * Returns the name under which a web request supplies the given handler parameter: the name in its
     * {@link WebParam} annotation such as {@link QueryParam}, or else the name of the Java parameter.
     *
     * @param parameter a handler method parameter
     * @return the name of the web parameter, or empty if the parameter has no {@link WebParam} annotation
     */
    public static Optional<String> webParameterName(Parameter parameter) {
        return ReflectionUtils.getAnnotationAs(parameter, WebParam.class, ParamField.class)
                .map(field -> parameterName(parameter, field));
    }

    private static String parameterName(Parameter p, ParamField field) {
        if (!isBlank(field.getValue())) {
            return field.getValue();
        }
        return p.isNamePresent() ? p.getName()
                : ParameterRegistry.of(p.getDeclaringExecutable().getDeclaringClass()).getParameterName(p);
    }

    private static ValidationException invalidParameter(WebParameterSource source, String name, String problem) {
        return new ValidationException(
                "The %s parameter '%s' is %s.".formatted(source.name().toLowerCase(Locale.ROOT), name, problem),
                Set.of());
    }

    /**
     * Determines if this resolver is applicable to a given method parameter.
     *
     * <p>This returns {@code true} if:
     * <ul>
     *   <li>The incoming message is a {@link DeserializingMessage}</li>
     *   <li>The message type is {@link MessageType#WEBREQUEST}</li>
     *   <li>The parameter is annotated with an annotation that is meta-annotated with {@link WebParam}</li>
     * </ul>
     *
     * @param parameter the method parameter
     * @param methodAnnotation the enclosing method annotation (not used here)
     * @param value the message passed to the handler
     * @return {@code true} if the parameter is eligible for resolution
     */
    @Override
    public boolean matches(Parameter parameter, Annotation methodAnnotation, HasMessage value) {
        return value instanceof DeserializingMessage m && m.getMessageType() == MessageType.WEBREQUEST
               && ReflectionUtils.isAnnotationPresent(parameter, WebParam.class);
    }

    @Override
    public boolean mayApply(Executable method, Class<?> targetClass) {
        for (Parameter parameter : method.getParameters()) {
            if (ReflectionUtils.isAnnotationPresent(parameter, WebParam.class)) {
                return true;
            }
        }
        return false;
    }

    @Value
    static class ParamField {
        String value;
        WebParameterSource type;
    }
}
