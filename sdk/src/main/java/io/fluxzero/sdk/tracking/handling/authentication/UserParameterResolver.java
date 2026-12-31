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

import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInputResolver;
import io.fluxzero.common.handling.TypedParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.modeling.ApplyReads;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.LocalHandlerInput;
import lombok.NonNull;

import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.util.Optional;
import java.util.function.Function;

import static java.util.Optional.ofNullable;

/**
 * Resolves parameters of type {@link User}, typically representing the current user in a request context.
 * <p>
 * This resolver delegates the extraction of user information to a configured {@link UserProvider}, which defines how to
 * extract a user from a {@link HasMessage} or {@link DeserializingMessage}.
 * <p>
 * If no user can be determined from the message context, the {@link User#getCurrent()} thread-local fallback is used.
 * <p>
 * A stored event that is replayed to rebuild a Model is the exception: in an {@code @Apply} method its user comes
 * from that event only and is {@code null} when the event identifies none. Legacy aggregates retain the fallback,
 * and so does every message handler, whatever {@code @HandleMessage} annotation it carries. See
 * {@link ApplicationProperties#MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY} and
 * {@link ApplicationProperties#AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY}.
 */
public class UserParameterResolver extends TypedParameterResolver<Object>
        implements HandlerInputResolver<Object> {
    private final UserProvider userProvider;
    private final Class<? extends Annotation> authenticatedHandler;
    private final boolean modelReplayActiveUserFallback;
    private final boolean aggregateReplayActiveUserFallback;

    /**
     * Creates a resolver that resolves the user of replayed Model events from those events only and retains the
     * fallback to the replaying user for legacy aggregates.
     *
     * @param userProvider the provider that extracts users from messages
     */
    public UserParameterResolver(@NonNull UserProvider userProvider) {
        this(userProvider, false, true);
    }

    /**
     * Creates a resolver with explicit replay behaviour, resolved once by the owning application.
     *
     * @param userProvider                  the provider that extracts users from messages
     * @param modelReplayActiveUserFallback     whether a replayed Model event without a user of its own falls
     *                                          back to the active user instead of yielding {@code null}
     * @param aggregateReplayActiveUserFallback the same choice for replayed events of legacy aggregates
     * @see ApplicationProperties#MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY
     * @see ApplicationProperties#AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY
     */
    public UserParameterResolver(@NonNull UserProvider userProvider, boolean modelReplayActiveUserFallback,
                                 boolean aggregateReplayActiveUserFallback) {
        this(userProvider, modelReplayActiveUserFallback, aggregateReplayActiveUserFallback, null);
    }

    private UserParameterResolver(UserProvider userProvider, boolean modelReplayActiveUserFallback,
                                  boolean aggregateReplayActiveUserFallback,
                                  Class<? extends Annotation> authenticatedHandler) {
        super(User.class);
        this.authenticatedHandler = authenticatedHandler;
        this.userProvider = userProvider;
        this.modelReplayActiveUserFallback = modelReplayActiveUserFallback;
        this.aggregateReplayActiveUserFallback = aggregateReplayActiveUserFallback;
    }

    /**
     * Binds handler parameters to the user installed by authentication, including an anonymous sender.
     * @hidden
     */
    public UserParameterResolver forAuthenticatedHandlers(Class<? extends Annotation> annotation) {
        return new UserParameterResolver(userProvider, modelReplayActiveUserFallback,
                                         aggregateReplayActiveUserFallback, annotation);
    }

    @Override
    public boolean isContextParameter(Parameter parameter) {
        return getClass() == UserParameterResolver.class;
    }

    @Override
    public boolean mayApply(Parameter parameter, Annotation methodAnnotation, Class<?> targetClass) {
        return getClass() == UserParameterResolver.class ? User.class.isAssignableFrom(parameter.getType())
                : mayApply(parameter.getDeclaringExecutable(), targetClass);
    }

    @Override
    public Function<Object, Object> resolve(Parameter p, Annotation methodAnnotation) {
        boolean applies = isApplyMethod(methodAnnotation);
        return m -> {
            DeserializingMessage currentMessage =
                    m instanceof DeserializingMessage dm ? dm : DeserializingMessage.getCurrent();
            if (currentMessage != null) {
                Optional<RefreshableUser> refreshableUser = currentMessage.getContext(RefreshableUser.class);
                if (refreshableUser.isPresent()) {
                    ApplyReads.noteOther();
                    return refreshableUser.get().user();
                }
            }
            HasMessage message = m instanceof HasMessage hasMessage ? hasMessage : currentMessage;
            User user = message == null ? null : userProvider.fromMessage(message);
            if (user != null) {
                return user;
            }
            // a replayed event is identified by its own metadata; whether the active user may stand in is
            // configurable. Message handlers, whatever their @HandleMessage annotation, always fall back to it
            return applies && isReplayed(m) && !fallsBackToActiveUser()
                    ? null : activeUser();
        };
    }

    /** The active user, which a rebuild cannot know. Without one it has no user either, unless configured otherwise. */
    static User activeUser() {
        User result = User.current.get();
        if (result != null) { ApplyReads.noteOther(); }
        return result;
    }

    /**
     * Returns whether the annotated method rebuilds state from events. Only such methods are invoked for replayed
     * events; methods with a {@code @HandleMessage} annotation, legal checks and apply interceptors are not.
     */
    static boolean isApplyMethod(Annotation methodAnnotation) {
        return ReflectionUtils.isOrHas(methodAnnotation, Apply.class);
    }

    /**
     * Returns whether the given input is a stored event that is being applied to rebuild state. A message that is
     * applied to loaded state without having been stored is not.
     */
    static boolean isReplayed(Object input) {
        return input instanceof DeserializingMessage && ImmutableRoot.isReplaying();
    }

    /**
     * Returns whether a {@link User} parameter of a replayed event may fall back to the active user. Both choices
     * were resolved once for the application; the replay itself knows whether it rebuilds a Model or an aggregate.
     */
    private boolean fallsBackToActiveUser() {
        return ImmutableRoot.isReplayingModel() ? modelReplayActiveUserFallback : aggregateReplayActiveUserFallback;
    }

    @Override
    public Function<Object, Object> prepare(Parameter parameter, Annotation methodAnnotation) {
        if (!User.class.isAssignableFrom(parameter.getType())) {
            return null;
        }
        // Association discovery calls resolve directly, before authentication runs.
        return authenticatedHandler != null && ReflectionUtils.isOrHas(methodAnnotation, authenticatedHandler)
                ? ignored -> User.getCurrent() : resolve(parameter, methodAnnotation);
    }

    @Override
    public Object getInputCacheKey(
            Parameter parameter, Annotation methodAnnotation, HandlerInput<Object> representative) {
        return getClass() == UserParameterResolver.class ? UserParameterResolver.class : null;
    }

    @Override
    public boolean isPayloadClassKey(
            Parameter parameter, Annotation methodAnnotation, HandlerInput<Object> representative) {
        return getClass() == UserParameterResolver.class;
    }

    @Override
    public boolean isNoMatchPayloadClassKey(
            Parameter parameter, Annotation methodAnnotation, HandlerInput<Object> representative) {
        return isPayloadClassKey(parameter, methodAnnotation, representative);
    }

    @Override
    public Resolution<Object> prepareInput(
            Parameter parameter, Annotation methodAnnotation, HandlerInput<Object> representative) {
        if (getClass() != UserParameterResolver.class) {
            return null;
        }
        if (!User.class.isAssignableFrom(parameter.getType())) {
            return Resolution.unmatched();
        }
        var resolver = prepare(parameter, methodAnnotation);
        return Resolution.resolved(input -> {
            Object rawInput = input;
            return rawInput instanceof LocalHandlerInput localInput && localInput.hasResolvedUser()
                    ? localInput.getUser(userProvider)
                    : resolver.apply(input.getMessage());
        });
    }
}
