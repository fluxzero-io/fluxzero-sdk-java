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

package io.fluxzero.sdk.tracking.handling.authentication;

import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInputResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.modeling.ApplyReads;
import io.fluxzero.sdk.tracking.handling.LocalHandlerInput;
import lombok.NonNull;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.Optional;
import java.util.function.Function;

/**
 * Resolves the sender's {@link User#id()} for parameters annotated with {@link SenderId}, or whose type is annotated
 * with it, and converts it to the parameter type.
 * <p>
 * The ID is read with {@link UserProvider#getUserId(HasMessage)}, so the complete user is not resolved when the
 * message metadata already identifies the sender. A message without user information yields the ID of the current
 * user, except while a stored event is replayed in an {@code @Apply} method: such an event is identified by its own
 * metadata only and yields {@code null} when it has none. Message handlers, whatever {@code @HandleMessage}
 * annotation they carry, always fall back to the current user.
 * <p>
 * A parameter that is matched through its type alone is left to the payload resolver when the handled payload is of
 * that type. As the first parameter of a method it is only resolved when the method is declared by the payload
 * itself, as with a self-handling message or an {@code @Apply} method of an event; elsewhere a first parameter
 * remains the payload parameter that selects the handled messages. Parameters that another resolver claims through
 * an annotation of their own, such as a path or query parameter, are left to that resolver.
 *
 * @see SenderId
 */
public class SenderIdParameterResolver implements HandlerInputResolver<Object> {
    private final UserProvider userProvider;

    public SenderIdParameterResolver(@NonNull UserProvider userProvider) {
        this.userProvider = userProvider;
    }

    @Override
    public boolean isContextParameter(Parameter parameter) {
        return isAnnotated(parameter) || isTagged(parameter) && !isFirstParameter(parameter);
    }

    @Override
    public boolean mayApply(Executable method, Class<?> targetClass) {
        for (Parameter parameter : method.getParameters()) {
            if (applies(parameter)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mayApply(Parameter parameter, Annotation methodAnnotation, Class<?> targetClass) {
        return applies(parameter);
    }

    @Override
    public boolean matches(Parameter parameter, Annotation methodAnnotation, Object value) {
        if (isAnnotated(parameter)) {
            return true;
        }
        return isTagged(parameter)
               && claimsTagged(parameter, value instanceof HasMessage message ? message.getPayloadClass() : null);
    }

    @Override
    public Function<Object, Object> resolve(Parameter parameter, Annotation methodAnnotation) {
        if (!applies(parameter)) {
            return null;
        }
        Function<String, Object> converter = converter(parameter);
        boolean applies = UserParameterResolver.isApplyMethod(methodAnnotation);
        return input -> {
            DeserializingMessage current =
                    input instanceof DeserializingMessage message ? message : DeserializingMessage.getCurrent();
            if (current != null) {
                Optional<RefreshableUser> refreshableUser = current.getContext(RefreshableUser.class);
                if (refreshableUser.isPresent()) {
                    ApplyReads.noteOther();
                    return convert(refreshableUser.get().user(), converter);
                }
            }
            HasMessage message = input instanceof HasMessage hasMessage ? hasMessage : current;
            String id = message == null ? null : userProvider.getUserId(message);
            if (id != null) {
                return converter.apply(id);
            }
            return applies && UserParameterResolver.isReplayed(input) ? null
                    : convert(UserParameterResolver.activeUser(), converter);
        };
    }

    @Override
    public Function<Object, Object> prepare(Parameter parameter, Annotation methodAnnotation) {
        return isAnnotated(parameter) ? resolve(parameter, methodAnnotation) : null;
    }

    @Override
    public Object getInputCacheKey(Parameter parameter, Annotation methodAnnotation,
                                   HandlerInput<Object> representative) {
        if (getClass() != SenderIdParameterResolver.class) {
            return null;
        }
        if (isAnnotated(parameter) || !isTagged(parameter)) {
            return SenderIdParameterResolver.class;
        }
        Object payload = representative.getPayload();
        return payload == null ? Void.class : payload.getClass();
    }

    @Override
    public boolean isPayloadClassKey(Parameter parameter, Annotation methodAnnotation,
                                     HandlerInput<Object> representative) {
        return getClass() == SenderIdParameterResolver.class;
    }

    @Override
    public boolean isNoMatchPayloadClassKey(Parameter parameter, Annotation methodAnnotation,
                                            HandlerInput<Object> representative) {
        return isPayloadClassKey(parameter, methodAnnotation, representative);
    }

    @Override
    public Resolution<Object> prepareInput(Parameter parameter, Annotation methodAnnotation,
                                           HandlerInput<Object> representative) {
        if (getClass() != SenderIdParameterResolver.class) {
            return null;
        }
        if (!applies(parameter)) {
            return Resolution.unmatched();
        }
        if (!isAnnotated(parameter)) {
            Object payload = representative.getPayload();
            if (!claimsTagged(parameter, payload == null ? null : payload.getClass())) {
                return Resolution.unmatched();
            }
        }
        Function<String, Object> converter = converter(parameter);
        Function<Object, Object> messageResolver = resolve(parameter, methodAnnotation);
        return Resolution.resolved(input -> {
            Object rawInput = input;
            return rawInput instanceof LocalHandlerInput localInput && localInput.hasResolvedUser()
                    ? convert(localInput.getUser(userProvider), converter)
                    : messageResolver.apply(input.getMessage());
        });
    }

    private static boolean applies(Parameter parameter) {
        return isAnnotated(parameter) || isTagged(parameter);
    }

    private static boolean isAnnotated(Parameter parameter) {
        return ReflectionUtils.isAnnotationPresent(parameter, SenderId.class);
    }

    private static boolean isTagged(Parameter parameter) {
        return ReflectionUtils.getTypeMetadata(parameter.getType()).typeAnnotation(SenderId.class) != null;
    }

    /**
     * Decides whether a parameter that is matched through its type alone receives the sender ID. It does not when
     * the payload is of that type. As first parameter it could also be the payload parameter that selects the
     * messages a handler receives, so it is only claimed there when the method is declared by the payload itself.
     */
    private static boolean claimsTagged(Parameter parameter, Class<?> payloadClass) {
        if (payloadClass != null && parameter.getType().isAssignableFrom(payloadClass)) {
            return false;
        }
        return !isFirstParameter(parameter) || payloadClass != null
               && parameter.getDeclaringExecutable().getDeclaringClass().isAssignableFrom(payloadClass);
    }

    private static boolean isFirstParameter(Parameter parameter) {
        return parameter.getDeclaringExecutable().getParameters()[0].equals(parameter);
    }

    private static Function<String, Object> converter(Parameter parameter) {
        if (parameter.getType().isAssignableFrom(String.class)) {
            return id -> id;
        }
        Type type = parameter.getParameterizedType();
        return id -> JsonUtils.convertValue(TextNode.valueOf(id), type);
    }

    private static Object convert(User user, Function<String, Object> converter) {
        String id = user == null ? null : user.id();
        return id == null ? null : converter.apply(id);
    }
}
