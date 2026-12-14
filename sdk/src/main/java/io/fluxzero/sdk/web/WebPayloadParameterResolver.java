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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.fluxzero.common.handling.PreparedParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.AllArgsConstructor;
import lombok.SneakyThrows;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.function.Function;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.assertAuthorized;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.assertValid;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.ignoreSilently;

/**
 * Resolves a method parameter from the payload of a {@link io.fluxzero.sdk.web.WebRequest}.
 * <p>
 * This resolver is only applied to methods annotated with {@link HandleWeb} or any of its meta-annotations (e.g.
 * {@link HandlePost}). It converts the deserialized payload to the method parameter's declared type.
 * For raw request bodies such as {@code multipart/form-data}, this resolver can still provide the full body as
 * {@code byte[]} or {@code String}. Individual multipart fields and files are resolved via {@link FormParam}.
 * <p>
 * Optionally, the resolver can enforce validation and authorization:
 * <ul>
 *   <li>If {@code validatePayload} is {@code true}, the resolved payload is validated using {@code assertValid()}.</li>
 *   <li>If {@code authoriseUser} is {@code true}, the current {@link User} must be authorized to execute the payload’s type via {@code assertAuthorized()}.</li>
 * </ul>
 *
 * Body deserialization failures are reported during invocation rather than treated as a route mismatch.
 * The default web response mapper returns HTTP 400 without exposing internal deserialization details.
 *
 * @see HandleWeb
 */
@AllArgsConstructor
public class WebPayloadParameterResolver implements PreparedParameterResolver<HasMessage> {
    private static final JsonFactory strictJson = JsonFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private final boolean validatePayload;
    private final boolean authoriseUser;

    /** Prepare the binding once when selection is independent of the current user and message. */
    @Override
    public Function<HasMessage, Object> prepare(Parameter p, Annotation methodAnnotation) {
        return getClass() == WebPayloadParameterResolver.class && !authoriseUser
               && ReflectionUtils.isOrHas(methodAnnotation, HandleWeb.class) ? resolve(p, methodAnnotation) : null;
    }

    /**
     * Resolves the value for the given method parameter by converting the message payload to the expected parameter
     * type. If configured, it also validates and authorizes the payload.
     *
     * @param p                the method parameter to resolve
     * @param methodAnnotation the annotation on the handler method (typically {@code @HandleWeb})
     * @return a function that resolves the parameter from a {@link HasMessage} instance
     */
    @Override
    public Function<HasMessage, Object> resolve(Parameter p, Annotation methodAnnotation) {
        return resolve(p, BodyBinding.of(p.getDeclaringExecutable()));
    }

    private Function<HasMessage, Object> resolve(Parameter p, BodyBinding policy) {
        Type type = p.getParameterizedType();
        return m -> checkPayload(resolvePayload(m, p, type, policy));
    }

    private Object checkPayload(Object payload) {
        if (payload != null) {
            if (validatePayload) {
                assertValid(payload);
            }
            if (authoriseUser) {
                assertAuthorized(payload.getClass(), User.getCurrent());
            }
        }
        return payload;
    }

    @Override
    public Function<HasMessage, Object> resolveIfPossible(Parameter parameter, Annotation methodAnnotation,
                                                         HasMessage message) {
        if (!matches(parameter, methodAnnotation, message)) {
            return null;
        }
        try {
            if (getClass() != WebPayloadParameterResolver.class) {
                return test(message, parameter) ? resolve(parameter, methodAnnotation) : null;
            }
            var policy = BodyBinding.of(parameter.getDeclaringExecutable());
            if (authoriseUser && !hasStreamingPayload(message, policy)) {
                Type type = parameter.getParameterizedType();
                Object payload = resolvePayload(message, parameter, type, policy);
                if (shouldIgnore(payload)) {
                    return null;
                }
                if (policy == BodyBinding.EXACT || policy == BodyBinding.STRICT && !isRaw(type)) {
                    return m -> checkPayload(m == message ? payload : resolvePayload(m, parameter, type, policy));
                }
            }
            return resolve(parameter, policy);
        } catch (DeserializationException failure) {
            // The route still applies. Report this exact binding failure during invocation, inside the normal
            // error handling and response mapping, without attempting to deserialize the same body again.
            return ignored -> { throw failure; };
        }
    }

    @Override
    public boolean test(HasMessage message, Parameter parameter) {
        var policy = BodyBinding.of(parameter.getDeclaringExecutable());
        return !authoriseUser || hasStreamingPayload(message, policy)
               || !shouldIgnore(resolvePayload(message, parameter, parameter.getParameterizedType(), policy));
    }

    private static boolean shouldIgnore(Object payload) {
        return payload != null && ignoreSilently(payload.getClass(), User.getCurrent());
    }

    private boolean hasStreamingPayload(HasMessage message, BodyBinding policy) {
        if (policy == BodyBinding.EXACT && message instanceof DeserializingMessage wire) {
            if (wire instanceof ChunkedDeserializingMessage) {
                return true;
            }
            if (wire.getSerializedObjectIfPresent().isPresent()) {
                return false;
            }
        }
        return message.toMessage().getPayload() instanceof InputStream;
    }

    /**
     * Determines whether this resolver should be used for the given method parameter. This resolver is active for any
     * method annotated with {@link HandleWeb} or any annotation that is meta-annotated with it.
     *
     * @param parameter        the method parameter
     * @param methodAnnotation the annotation on the method
     * @param value            the incoming message
     * @return {@code true} if the resolver is applicable to this parameter
     */
    @Override
    public boolean matches(Parameter parameter, Annotation methodAnnotation, HasMessage value) {
        return ReflectionUtils.isOrHas(methodAnnotation, HandleWeb.class);
    }

    @Override
    public boolean mayApply(Executable method, Class<?> targetClass) {
        return ReflectionUtils.isMethodAnnotationPresent(method, HandleWeb.class);
    }

    @SneakyThrows
    private Object resolvePayload(HasMessage message, Parameter parameter, Type type, BodyBinding policy) {
        try {
            if (policy == BodyBinding.EXACT) {
                return resolveExactJson(message, type);
            }
            if (message instanceof DeserializingMessage m && shouldBindFormPayload(m, parameter)) {
                var formObject = DefaultWebRequestContext.getWebRequestContext(m).formObject();
                return formObject.isEmpty() ? null : JsonUtils.convertValue(formObject, type);
            }
            if (policy == BodyBinding.STRICT && !isRaw(type)) {
                return resolveStrictJson(message, type);
            }
            return message.getPayloadAs(type);
        } catch (Exception e) {
            // Local and form binding use Jackson directly rather than the message serializer. Keep the same
            // deserialization contract on these paths, without reclassifying unrelated application failures.
            if (e instanceof JsonProcessingException
                || e instanceof IllegalArgumentException && e.getCause() instanceof JsonProcessingException) {
                throw new DeserializationException("Could not deserialize web request body", e);
            }
            throw e;
        }
    }

    static boolean isRaw(Type type) {
        return type == String.class || type == byte[].class
               || type instanceof Class<?> c && InputStream.class.isAssignableFrom(c);
    }

    static Object resolveExactJson(HasMessage message, Type type) {
        boolean socket = HttpRequestMethod.WS_MESSAGE.equals(message.getMetadata().get(WebRequest.methodKey));
        if (!socket && !WebUtils.isJsonContentType(DefaultWebRequestContext.contentType(message))) {
            throw new DeserializationException("Expected a JSON content type");
        }
        if (message instanceof ChunkedDeserializingMessage chunks) {
            return ExactJsonBinding.bind(chunks.getAggregatedPayloadBytes(), type, false);
        }
        if (message instanceof DeserializingMessage wire && wire.getSerializedObjectIfPresent().isPresent()) {
            var request = wire instanceof DefaultSocketSession.RequestMessage wrapped ? wrapped : null;
            var data = wire.getSerializedObject().getData();
            String format = request == null ? data.getFormat() : request.format;
            if (socket && !WebUtils.isJsonContentType(format) && !"unknown".equals(format)) {
                throw new DeserializationException("Expected a JSON socket message");
            }
            if (request != null) {
                return ExactJsonBinding.bind(request.frame, type, true);
            }
            var view = data.byteArrayView();
            return view == null ? ExactJsonBinding.bind(data.getValue(), type, false)
                    : ExactJsonBinding.bind(view.array(), view.offset(), view.length(), type, false);
        }
        try {
            byte[] bytes = switch (message.getPayload()) {
                case byte[] b -> b;
                case String text -> text.getBytes(StandardCharsets.UTF_8);
                case InputStream stream -> stream.readAllBytes();
                case null, default -> throw new DeserializationException("Expected original request bytes or JSON text");
            };
            return ExactJsonBinding.bind(bytes, type, false);
        } catch (IOException e) {
            throw new DeserializationException("Could not read web request body", e);
        }
    }

    private static Object resolveStrictJson(HasMessage message, Type type) throws IOException {
        if (message instanceof ChunkedDeserializingMessage chunks) {
            if (WebUtils.isJsonContentType(DefaultWebRequestContext.contentType(message))
                || WebUtils.isJsonContentType(chunks.getSerializedObject().getData().getFormat())) {
                validateJsonBytes(chunks.getAggregatedPayloadBytes());
            }
            return message.getPayloadAs(type);
        }
        // Inspect existing wire bytes before a permissive tree conversion can discard duplicate keys.
        // Do not materialize a wire envelope for local objects or consume a local stream during selection.
        if (message instanceof DefaultSocketSession.RequestMessage request) {
            validateJsonBytes(request.frame);
            return request.getPayloadAs(type);
        }
        if (message instanceof DeserializingMessage wire && wire.getSerializedObjectIfPresent().isPresent()) {
            var data = wire.getSerializedObject().getData();
            if (WebUtils.isJsonContentType(data.getFormat())
                || "unknown".equals(data.getFormat())
                   && HttpRequestMethod.WS_MESSAGE.equals(wire.getMetadataValue(WebRequest.methodKey))
                   && DefaultSocketSession.RequestMessage.usesJsonDecoder(wire)) {
                validateJsonBytes(data.getValue());
            }
            return wire.getPayloadAs(type);
        }
        String contentType = DefaultWebRequestContext.contentType(message);
        if (contentType != null && !WebUtils.isJsonContentType(contentType)) {
            return message.getPayloadAs(type);
        }
        Object payload = message.getPayload();
        if (payload instanceof InputStream stream) {
            byte[] bytes = stream.readAllBytes();
            validateJsonBytes(bytes);
            return message.toMessage().withPayload(bytes).getPayloadAs(type);
        }
        if (payload instanceof byte[] bytes) {
            validateJsonBytes(bytes);
        } else if (payload instanceof String text) {
            try (JsonParser parser = strictJson.createParser(text)) {
                validateSingleValue(parser);
            }
        }
        return message.getPayloadAs(type);
    }

    private static void validateJsonBytes(byte[] bytes) throws IOException {
        if (bytes != null) {
            try (JsonParser parser = strictJson.createParser(bytes)) {
                validateSingleValue(parser);
            }
        }
    }

    private static void validateSingleValue(JsonParser parser) throws IOException {
        if (parser.nextToken() == null) {
            throw new DeserializationException("Expected one JSON value in web request body");
        }
        parser.skipChildren();
        if (parser.nextToken() != null) {
            throw new DeserializationException("Trailing JSON value in web request body");
        }
    }

    boolean shouldBindFormPayload(DeserializingMessage message, Parameter parameter) {
        String contentType = DefaultWebRequestContext.contentType(message);
        Class<?> type = parameter.getType();
        return isFormContentType(contentType)
               && !type.isPrimitive()
               && !type.isArray()
               && !type.isEnum()
               && !String.class.isAssignableFrom(type)
               && !Number.class.isAssignableFrom(type)
               && !Boolean.class.isAssignableFrom(type)
               && !Character.class.isAssignableFrom(type)
               && !Collection.class.isAssignableFrom(type)
               && !InputStream.class.isAssignableFrom(type)
               && !WebFormPart.class.isAssignableFrom(type)
               && !type.getPackageName().startsWith("java.");
    }

    private static boolean isFormContentType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String normalized = contentType.toLowerCase(Locale.ROOT);
        int separatorIndex = normalized.indexOf(';');
        if (separatorIndex >= 0) {
            normalized = normalized.substring(0, separatorIndex);
        }
        normalized = normalized.trim();
        return "application/x-www-form-urlencoded".equals(normalized) || "multipart/form-data".equals(normalized);
    }
}
