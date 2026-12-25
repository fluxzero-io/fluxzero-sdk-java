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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.handling.PreparedParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.SneakyThrows;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Locale;
import java.util.function.Function;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.assertAuthorized;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.assertValid;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.canIgnoreSilently;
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
 *   <li>If {@code authoriseUser} is {@code true}, the current {@link User} must be authorized to execute the payload’s type via {@code assertAuthorized()}.
 *   With {@code throwIfUnauthorized = false}, a refused handler is skipped during selection. A streamed body can only be
 *   checked during invocation; a refusal is then reported as an exception.</li>
 * </ul>
 *
 * A zero-length HTTP JSON body binds to {@code null} for ordinary DTO parameters.
 * A nonempty body containing only JSON whitespace is invalid.
 * Body deserialization failures are reported during invocation rather than treated as a route mismatch.
 * The default web response mapper returns HTTP 400 without exposing internal deserialization details.
 *
 * @see HandleWeb
 */
public class WebPayloadParameterResolver implements PreparedParameterResolver<HasMessage> {
    private final boolean validatePayload;
    private final boolean authoriseUser;
    private final Function<DeserializingMessage, User> senderResolver;

    /**
     * Creates a resolver that authorizes payloads for the user that is active on the current thread.
     *
     * @param validatePayload whether to validate the resolved payload
     * @param authoriseUser   whether to check the access rules of the payload type
     */
    public WebPayloadParameterResolver(boolean validatePayload, boolean authoriseUser) {
        this(validatePayload, authoriseUser, null);
    }

    /**
     * Creates a resolver that authorizes payloads for the sender of the web request.
     *
     * @param validatePayload whether to validate the resolved payload
     * @param authoriseUser   whether to check the access rules of the payload type
     * @param senderResolver  determines the sender while a handler is being selected, before authentication makes it
     *                        the active user; {@code null} to use the active user
     */
    public WebPayloadParameterResolver(boolean validatePayload, boolean authoriseUser,
                                       Function<DeserializingMessage, User> senderResolver) {
        this.validatePayload = validatePayload;
        this.authoriseUser = authoriseUser;
        this.senderResolver = senderResolver;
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
        return m -> {
            Object payload = resolvePayload(m, p, p.getParameterizedType());
            if (payload != null) {
                if (validatePayload) {
                    assertValid(payload);
                }
                if (authoriseUser) {
                    assertAccess(payload.getClass());
                }
            }
            return payload;
        };
    }

    @Override
    public Function<HasMessage, Object> resolveIfPossible(Parameter parameter, Annotation methodAnnotation,
                                                         HasMessage message) {
        if (!matches(parameter, methodAnnotation, message)) {
            return null;
        }
        try {
            return test(message, parameter) ? resolve(parameter, methodAnnotation) : null;
        } catch (DeserializationException failure) {
            // The route still applies. Report this exact binding failure during invocation, inside the normal
            // error handling and response mapping, without attempting to deserialize the same body again.
            return ignored -> { throw failure; };
        }
    }

    @Override
    public boolean test(HasMessage m, Parameter p) {
        if (authoriseUser && !hasStreamingPayload(m)) {
            if (shouldIgnore(m, resolvePayload(m, p, p.getParameterizedType()))) {
                return false;
            }
        }
        return PreparedParameterResolver.super.test(m, p);
    }

    private static void assertAccess(Class<?> payloadType) {
        User user = User.getCurrent();
        if (!assertAuthorized(payloadType, user)) {
            // The body could not be checked during selection, so the handler can no longer be skipped.
            throw user == null ? new UnauthenticatedException("Authentication required.")
                    : new UnauthorizedException("You are not allowed to perform this action.");
        }
    }

    private boolean shouldIgnore(HasMessage message, Object payload) {
        if (payload == null || !canIgnoreSilently(payload.getClass())) {
            return false;
        }
        User user;
        try {
            user = senderResolver != null && message instanceof DeserializingMessage m
                    ? senderResolver.apply(m) : User.getCurrent();
        } catch (Throwable ignored) {
            return false; // Access is checked again, and enforced, when the handler is invoked.
        }
        return ignoreSilently(payload.getClass(), user);
    }

    private boolean hasStreamingPayload(HasMessage message) {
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
    Object resolvePayload(HasMessage message, Parameter parameter, Type type) {
        try {
            if (message instanceof DeserializingMessage m && shouldBindFormPayload(m, parameter)) {
                var formObject = DefaultWebRequestContext.getWebRequestContext(m).formObject();
                return formObject.isEmpty() ? null : JsonUtils.convertValue(formObject, type);
            }
            if (!isRaw(type) && message instanceof DeserializingMessage wire && emptyJsonBody(wire)) {
                return null;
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

    private static boolean isRaw(Type type) {
        return type == String.class || type == byte[].class
               || type instanceof Class<?> c && InputStream.class.isAssignableFrom(c);
    }

    private static boolean emptyJsonBody(DeserializingMessage message) {
        if (message instanceof ChunkedDeserializingMessage chunks) {
            // The first chunk alone cannot tell us whether the body contains a value.
            byte[] bytes = chunks.getAggregatedPayloadBytes();
            return emptyJsonBody(message, bytes, 0, bytes.length);
        }
        var wire = message.getSerializedObjectIfPresent().orElse(null);
        if (wire == null) {
            return message.getPayload() instanceof byte[] bytes && emptyJsonBody(message, bytes, 0, bytes.length);
        }
        var data = wire.getData();
        // Proxy JSON can carry a tree type. Leave serialized Java objects to their decoder.
        if ("application/json".equals(data.getFormat())) {
            if (data.getType() != null && !JsonNode.class.getName().equals(data.getType())) {
                return false;
            }
        } else if (!WebUtils.isJsonContentType(data.getFormat())) {
            return false;
        }
        byte[] bytes = data.getValue();
        return bytes != null && emptyJsonBody(message, bytes, 0, bytes.length);
    }

    private static boolean emptyJsonBody(DeserializingMessage message, byte[] bytes, int offset, int length) {
        // Tree decoding can turn whitespace alone into the same missing value as a zero-byte request.
        for (int i = offset, end = offset + length; i < end; i++) {
            byte b = bytes[i];
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return false;
            }
        }
        if (!isJsonRequest(message)) {
            return false;
        }
        if (length > 0) {
            throw new DeserializationException("Expected a JSON value in the request body");
        }
        return true;
    }

    private static boolean isJsonRequest(DeserializingMessage message) {
        return !HttpRequestMethod.isWebsocket(message.getMetadata().get(WebRequest.methodKey))
               && WebUtils.isJsonContentType(WebRequest.getHeader(message.getMetadata(), "Content-Type").orElse(null));
    }

    boolean shouldBindFormPayload(DeserializingMessage message, Parameter parameter) {
        String contentType = WebRequest.getHeader(message.getMetadata(), "Content-Type").orElse(null);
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
