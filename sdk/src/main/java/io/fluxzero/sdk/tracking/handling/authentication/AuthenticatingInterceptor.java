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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.LocalDispatchDescriptor;
import io.fluxzero.sdk.publishing.PreparedLocalDispatch;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.scheduling.SchedulingInterceptor;
import io.fluxzero.sdk.tracking.handling.CompositeLocalPlan;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import io.fluxzero.sdk.tracking.handling.LocalHandlerInput;
import io.fluxzero.sdk.tracking.handling.RequestGraphResponseInterceptor;
import io.fluxzero.sdk.tracking.handling.RequestResultInterceptor;
import io.fluxzero.sdk.tracking.handling.contentfiltering.ContentFilterInterceptor;
import io.fluxzero.sdk.tracking.handling.errorreporting.ErrorReportingInterceptor;
import io.fluxzero.sdk.tracking.handling.validation.ValidatingInterceptor;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.Authorization;
import io.fluxzero.sdk.tracking.metrics.HandlerMonitor;
import lombok.AllArgsConstructor;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.fluxzero.common.MessageType.WEBREQUEST;
import static io.fluxzero.common.ObjectUtils.rethrow;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_CLOSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_MESSAGE;
import static io.fluxzero.sdk.web.HttpRequestMethod.WS_PONG;
import static io.fluxzero.sdk.web.WebRequest.methodKey;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.assertAuthorized;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.canIgnoreSilently;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.declaresAuthorization;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.requiresAuthorization;
import static java.util.Optional.ofNullable;

public class AuthenticatingInterceptor implements DispatchInterceptor, HandlerInterceptor {

    private final UserProvider userProvider;
    private final boolean broadMethodSelection;

    /** Uses the compatibility rule for choosing between equally declared handler methods. */
    public AuthenticatingInterceptor(UserProvider userProvider) {
        this(userProvider, false);
    }

    /** Enables selection across declarations when the application opts in to the broader rule. */
    public AuthenticatingInterceptor(UserProvider userProvider, boolean broadMethodSelection) {
        this.userProvider = userProvider;
        this.broadMethodSelection = broadMethodSelection;
    }

    /** Whether equally specific methods may differ in their declarations. */
    public boolean broadMethodSelection() {
        return broadMethodSelection;
    }

    @Override
    public Message interceptDispatch(Message m, MessageType messageType, String topic) {
        if (!userProvider.containsUser(m.getMetadata())) {
            User user = getDispatchUser(m, messageType);
            if (user != null) {
                m = m.withMetadata(userProvider.addToMetadata(m.getMetadata(), user));
            }
        }
        return m;
    }

    @Override
    public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
        if (getClass() != AuthenticatingInterceptor.class
            || descriptor.messageType() == WEBREQUEST
            || userProvider.requiresMessageBasedLocalResolution()
            || userProvider.containsUser(Metadata.empty())) {
            return null;
        }
        return new PreparedLocalDispatch() {
            @Override
            public boolean prepare(io.fluxzero.sdk.tracking.handling.LocalExecution execution) {
                User activeUser = userProvider.getActiveUser();
                User dispatchedUser = activeUser != null ? activeUser : userProvider.getSystemUser();
                execution.setUser(dispatchedUser);
                return dispatchedUser != null;
            }

            @Override
            public Metadata interceptMetadata(
                    Metadata metadata,
                    io.fluxzero.sdk.tracking.handling.LocalExecution execution) {
                User user = execution.getUser(userProvider);
                return user == null ? metadata : userProvider.addToMetadata(metadata, user);
            }
        };
    }

    @Override
    public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> function,
                                                                    HandlerInvoker invoker) {
        PreparedHandlerInterceptor prepared = prepare(invoker);
        return prepared.interceptHandling(function, invoker);
    }

    @Override
    public PreparedHandlerInterceptor prepare(HandlerDescriptor handler) {
        return (message, descriptor, combiner, next) -> {
            SkippableInvoker skippable = descriptor instanceof SkippableInvoker i ? i : null;
            if (skippable != null) {
                skippable.skipped = false;
            }
            User previous = User.getCurrent();
            try {
                var request = descriptor instanceof SenderInvoker sender ? sender.request : null;
                User user = request == null ? getCurrentUser(message) : request.user();
                User.current.set(user);
                if (!authorizeInvocation(message, descriptor, user, request)) {
                    if (skippable != null) {
                        skippable.skipped = true;
                    }
                    return null;
                }
                return next.apply(message, descriptor, combiner);
            } finally {
                if (skippable != null) {
                    skippable.completeSkipDecision();
                }
                User.current.set(previous);
            }
        };
    }

    private boolean authorizeInvocation(DeserializingMessage message, HandlerDescriptor descriptor,
                                        User sender, MethodAuthorization request) {
        Class<?> type = message.getType() == null ? null : message.getPayloadClass();
        if (request == null) {
            return type == null || assertAuthorized(type, sender);
        }
        boolean checkPayload = type != null && requiresAuthorization(type);
        boolean checkMethod = request.recheckMethods(descriptor);
        if (!checkMethod && !checkPayload) {
            return true;
        }
        // An outer interceptor may defer execution. Both the original and the current sender
        // must still qualify, including when a replacement supplied a different principal.
        if (checkPayload && !request.authorizePayload(type)
            || checkMethod && !request.authorizeMethods(descriptor)) {
            return false;
        }
        User current = getCurrentUser(message);
        return current == sender || (!checkPayload || assertAuthorized(type, current))
                && (!checkMethod || request.authorizeMethods(descriptor, current));
    }

    @Override
    public PreparedHandlerInputInterceptor prepareInput(HandlerDescriptor handler) {
        return prepareInput(handler, null);
    }

    @Override
    public PreparedHandlerInputInterceptor prepareInput(
            HandlerDescriptor handler, HandlerInput<DeserializingMessage> preparedInput) {
        if (userProvider.requiresMessageBasedLocalResolution()) {
            return null;
        }
        Object preparedPayload = preparedInput == null ? null : preparedInput.getPayload();
        boolean authorizePayload = preparedInput == null
                || preparedPayload != null && requiresAuthorization(preparedPayload.getClass());
        return (input, descriptor, next) -> {
            if (!(input instanceof LocalHandlerInput localInput) || !localInput.hasResolvedUser()) {
                return prepare(descriptor).interceptHandling(
                        input.getMessage(), descriptor, (first, second) -> first,
                        (current, nextMessage, ignored, combiner) -> next.apply(input, descriptor));
            }
            User previous = User.getCurrent();
            User user = localInput.getUser(userProvider);
            try {
                User.current.set(user);
                Object payload = input.getPayload();
                if (authorizePayload && payload != null
                    && !assertAuthorized(payload.getClass(), user)) {
                    if (input instanceof LocalExecution execution) {
                        execution.markSkipped();
                    }
                    return null;
                }
                return next.apply(input, descriptor);
            } finally {
                User.current.set(previous);
            }
        };
    }

    @Override
    public boolean supportsPreparation() {
        return true;
    }

    /**
     * Resolves the sender of a message while its handlers are being selected. The provider is asked once for all
     * candidates, such as the instances of a stateful handler. Invocation always resolves the user again.
     * @hidden
     */
    public User resolveSender(DeserializingMessage message) {
        if (message.getContext(RefreshableUser.class).isPresent()) {
            return getCurrentUser(message); // refreshed at most once per message
        }
        User activeUser = User.getCurrent();
        var known = message.getContext(SelectionSender.class).orElse(null);
        // Copies share their context, but may identify another sender.
        if (known == null || known.message() != message || known.activeUser() != activeUser) {
            known = new SelectionSender(message, activeUser, getCurrentUser(message));
            message.putContext(SelectionSender.class, known);
        }
        return known.user();
    }

    private record SelectionSender(DeserializingMessage message, User activeUser, User user) {
    }

    protected User getCurrentUser(DeserializingMessage m) {
        return getAuthorizingUser(m);
    }

    protected User getDispatchUser(Message m, MessageType messageType) {
        Optional<DeserializingMessage> currentMessage = ofNullable(DeserializingMessage.getCurrent());
        Optional<RefreshableUser> refreshableUser =
                currentMessage.flatMap(message -> message.getContext(RefreshableUser.class));
        if (refreshableUser.isPresent()) {
            return refreshableUser.get().user();
        }
        if (isEstablishedWebsocketFrame(m, messageType)) {
            return null;
        }
        if (currentMessage.isPresent()) {
            return currentMessage.get().getMessageType() == WEBREQUEST
                    ? userProvider.getActiveUser() : userProvider.getSystemUser();
        }
        User activeUser = userProvider.getActiveUser();
        return activeUser != null || messageType == WEBREQUEST ? activeUser : userProvider.getSystemUser();
    }

    protected boolean isEstablishedWebsocketFrame(Message m, MessageType messageType) {
        if (messageType != WEBREQUEST) {
            return false;
        }
        return switch (m.getMetadata().get(methodKey)) {
            case WS_MESSAGE, WS_PONG, WS_CLOSE -> true;
            case null, default -> false;
        };
    }

    /** Resolves the sender before authorization. Only an absent sender may inherit the active user. */
    protected User getAuthorizingUser(DeserializingMessage m) {
        Optional<RefreshableUser> refreshableUser = m.getContext(RefreshableUser.class);
        if (refreshableUser.isPresent()) {
            return refreshUser(refreshableUser.get(), m);
        }
        User user = userProvider.fromMessage(m);
        if (user != null) {
            return user;
        }
        var metadata = m.getMetadata();
        if (!userProvider.containsUser(metadata)) {
            return userProvider.getActiveUser();
        }
        if (isExplicitlyAnonymous(metadata)) {
            return null;
        }
        throw new UnauthenticatedException("The message sender could not be resolved.");
    }

    // Message.addUser(null) writes JSON null. Every sender entry must be an anonymous marker,
    // including when several providers use different keys.
    private boolean isExplicitlyAnonymous(Metadata metadata) {
        if (!metadata.getEntries().containsValue("null")) {
            return false;
        }
        var withoutUser = userProvider.removeFromMetadata(metadata);
        return !metadata.equals(withoutUser) && metadata.entrySet().stream()
                .allMatch(e -> withoutUser.containsKey(e.getKey()) || "null".equals(e.getValue()));
    }

    protected User refreshUser(RefreshableUser refreshableUser, DeserializingMessage m) {
        Optional<RefreshedUser> refreshedUser = m.getContext(RefreshedUser.class);
        if (refreshedUser.isPresent()) {
            return refreshedUser.get().user();
        }
        User user = refreshableUser.user();
        if (userProvider instanceof RefreshingUserProvider<?> refreshingUserProvider) {
            user = refreshUser(refreshingUserProvider, user, m);
            refreshableUser.update(user);
        }
        m.putContext(RefreshedUser.class, new RefreshedUser(user));
        return user;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private User refreshUser(RefreshingUserProvider refreshingUserProvider, User user, DeserializingMessage m) {
        return (User) refreshingUserProvider.refreshUser(user, m);
    }

    private record RefreshedUser(User user) {
    }

    @Override
    public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
        return wrap(handler, null);
    }

    /**
     * Restricted declarations must be compared using the actual bound inputs.
     * @hidden
     */
    public static boolean requiresResolvedInput(Class<?> type, Executable method) {
        return requiresAuthorization(type, method);
    }

    /**
     * Resolves injected users from the same sender that this interceptor authenticated.
     * @hidden
     */
    public List<ParameterResolver<? super DeserializingMessage>> bindSender(
            List<ParameterResolver<? super DeserializingMessage>> resolvers, Class<? extends Annotation> handlerAnnotation) {
        var result = new ArrayList<>(resolvers);
        result.replaceAll(r -> r.getClass() == UserParameterResolver.class
                ? ((UserParameterResolver) r).forAuthenticatedHandlers(handlerAnnotation) : r);
        return result;
    }

    /**
     * Builds the per-registration rules for the factory, before matching any messages.
     * @hidden
     */
    public HandlerAuthorization registration(boolean stateful, boolean registeredClass,
                                             BiPredicate<DeserializingMessage, HandlerInvoker> expired) {
        return new HandlerAuthorization(this::getAuthorizingUser, expired, broadMethodSelection,
                                        stateful && (!broadMethodSelection || registeredClass));
    }

    /**
     * Binds one registration to this interceptor at its original position in the chain.
     * @hidden
     */
    public Handler<DeserializingMessage> wrap(List<HandlerDecorator> chain, Handler<DeserializingMessage> handler,
                                             HandlerAuthorization selection) {
        int boundary = chain.indexOf(this);
        if (boundary < 0) {
            throw new IllegalStateException("The configured authentication interceptor is missing from the handler chain");
        }
        for (int i = 0; i < chain.size(); i++) {
            if (needsSenderBinding(chain.get(i))) {
                selection.requireSenderBinding();
                if (i < boundary) {
                    selection.deferAuthorization();
                }
                break;
            }
        }
        if (selection.active()) {
            handler = selection.bind(handler);
        }
        // Build inside out. Only decorators inside authentication can reuse the current decision.
        for (int i = chain.size() - 1; i >= 0; i--) {
            var decorator = chain.get(i);
            if (i == boundary) {
                handler = wrap(handler, selection);
            } else if (i > boundary && decorator != HandlerDecorator.noOp && !(decorator instanceof HandlerInterceptor)) {
                handler = selection.decorate(decorator, handler);
            } else {
                handler = decorator.wrap(handler);
            }
        }
        return handler;
    }

    // Unknown decorators can replace a message or resume on a different worker on either side
    // of authentication. Only the exact built-in implementations keep the original sender in place.
    private static boolean needsSenderBinding(HandlerDecorator decorator) {
        var type = decorator.getClass();
        return decorator != HandlerDecorator.noOp && type != AuthenticatingInterceptor.class && type != HandlerMonitor.class
               && type != RequestGraphResponseInterceptor.class && type != RequestResultInterceptor.class
               && type != DataProtectionInterceptor.class
               && type != ContentFilterInterceptor.class && type != ValidatingInterceptor.class
               && type != SchedulingInterceptor.class && type != ErrorReportingInterceptor.class;
    }

    private Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler,
                                              HandlerAuthorization selection) {
        if (!usesDefaultInterception()) {
            // Custom interception owns its completion semantics; retain its existing wrapping contract.
            return new AuthorizingHandler(HandlerInterceptor.super.wrap(handler), null);
        }
        boolean silentMethods = selection == null || selection.hasSilentMethods();
        Handler<DeserializingMessage> skippable = new Handler.DelegatingHandler<>(handler) {
            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                HandlerInvoker invoker = delegate.getInvokerOrNull(message);
                Class<?> payloadClass = message.getPayloadClass();
                if (invoker == null) {
                    return null;
                }
                var request = selection == null ? null : selection.currentRequest();
                // The first descriptor of a stateful call need not expose the member that may silently refuse.
                if (payloadClass != null && canIgnoreSilently(payloadClass)
                    || silentMethods && request != null && request.hasMembers()
                    || silentMethods && invoker.getMethod() != null
                       && canIgnoreSilently(invoker.getTargetClass(), invoker.getMethod())) {
                    return new SkippableInvoker(invoker, request);
                }
                return request == null ? invoker : new SenderInvoker(invoker, request);
            }

            @Override
            public HandlerMethodPlanner<DeserializingMessage> getHandlerMethodPlanner() {
                return delegate.getHandlerMethodPlanner();
            }

            @Override
            public io.fluxzero.common.api.tracking.ConsumerFilter getConsumerFilter() {
                return delegate.getConsumerFilter();
            }
        };
        return new AuthorizingHandler(HandlerInterceptor.super.wrap(skippable), selection);
    }

    // The prepared prefix always ends with an unconditional fallback. Cache checks, never their outcomes.
    private CompositeLocalPlan authorizeLocal(CompositeLocalPlan plan) {
        var methods = plan.methods();
        var checks = methods.subList(0, methods.size() - 1).stream()
                .map(m -> ValidationUtils.prepareAuthorization(m.getTargetClass(), m.getMethod())).toList();
        return plan.selectWith(input -> {
            User user = input.getUser(userProvider);
            for (int i = 0; i < checks.size(); i++) {
                if (checks.get(i).apply(user) == Authorization.ALLOWED) {
                    return i;
                }
            }
            return checks.size();
        });
    }

    private boolean usesDefaultInterception() {
        return usesDefaultInterception("prepare", HandlerDescriptor.class)
               && usesDefaultInterception("interceptHandling", Function.class, HandlerInvoker.class);
    }

    private boolean usesDefaultInterception(String name, Class<?>... parameterTypes) {
        return io.fluxzero.common.reflection.ReflectionUtils.getAllMethods(getClass()).stream()
                .filter(m -> m.getName().equals(name) && Arrays.equals(m.getParameterTypes(), parameterTypes)).findFirst()
                .filter(m -> m.getDeclaringClass() == AuthenticatingInterceptor.class).isPresent();
    }

    // Keep the sender on the invocation, outside the cached interceptor plan.
    private static class SenderInvoker extends HandlerInvoker.DelegatingHandlerInvoker {
        private final MethodAuthorization request;

        private SenderInvoker(HandlerInvoker delegate, MethodAuthorization request) {
            super(delegate);
            this.request = request;
        }

        @Override
        public Object invoke(BiFunction<Object, Object, Object> combiner) {
            return delegate.invoke(combiner);
        }
    }

    private final ScopedValue<Replacement> replacement = ScopedValue.newInstance();

    private record Replacement(Object message, SkippableInvoker original) {}

    private class SkippableInvoker extends SenderInvoker {
        private volatile boolean skipped;
        private volatile boolean skipPending = true;
        private CompletableFuture<Void> skipDecision;

        private SkippableInvoker(HandlerInvoker delegate, MethodAuthorization request) {
            super(delegate, request);
        }

        @Override
        public HandlerInvoker rebind(Object message, Supplier<HandlerInvoker> matcher) {
            var rebound = ScopedValue.where(replacement, new Replacement(message, this))
                    .call(() -> delegate.rebind(message, matcher));
            if (skipped || rebound == null || !rebound.maySkip()) {
                completeSkipDecision();
                return skipped ? HandlerInvoker.noOp() : rebound;
            }
            // A second outer interceptor may copy the message again on another thread.
            rebound.onSkipDecision(() -> {
                skipped = rebound.wasSkipped();
                completeSkipDecision();
            });
            return rebound;
        }

        @Override
        public boolean maySkip() {
            return true;
        }

        @Override
        public boolean isSkipPending() {
            return skipPending || delegate.isSkipPending();
        }

        @Override
        public void onSkipDecision(Runnable callback) {
            CompletableFuture<Void> decision;
            synchronized (this) {
                if (skipPending && skipDecision == null) {
                    skipDecision = new CompletableFuture<>();
                }
                decision = skipDecision;
            }
            if (decision == null) {
                delegate.onSkipDecision(callback);
            } else {
                decision.thenRun(() -> delegate.onSkipDecision(callback));
            }
        }

        private void completeSkipDecision() {
            CompletableFuture<Void> decision;
            synchronized (this) {
                skipPending = false;
                decision = skipDecision;
            }
            if (decision != null) {
                decision.complete(null);
            }
        }

        @Override
        public boolean wasSkipped() {
            return skipped || delegate.wasSkipped();
        }
    }

    @AllArgsConstructor
    private class AuthorizingHandler implements Handler<DeserializingMessage> {
        private final Handler<DeserializingMessage> delegate;
        private final HandlerAuthorization selection;

        @Override
        public io.fluxzero.common.api.tracking.ConsumerFilter getConsumerFilter() {
            return delegate.getConsumerFilter();
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(DeserializingMessage m) {
            return Optional.ofNullable(getInvokerOrNull(m));
        }

        @Override
        public HandlerInvoker getInvokerOrNull(DeserializingMessage m) {
            var request = selection == null ? null : selection.request(m);
            var invoker = request == null ? delegate.getInvokerOrNull(m) : request.select(() -> delegate.getInvokerOrNull(m));
            if (invoker == null) {
                return null;
            }
            var result = authorize(m, invoker, request);
            if (result == null && replacement.isBound() && replacement.get().message == m) {
                // A matched method was silently refused on reentry. A missing match still fails normally.
                replacement.get().original.skipped = true;
            }
            return result;
        }

        private HandlerInvoker authorize(DeserializingMessage m, HandlerInvoker i, MethodAuthorization request) {
            Class<?> payloadClass = m.getPayloadClass();
            boolean silentPayload = payloadClass != null && canIgnoreSilently(payloadClass);
            try {
                User user = null;
                if (request != null) {
                    // A silent payload refusal cannot mask a lookup that already failed.
                    if (request.failure() != null) {
                        throw request.failure();
                    }
                    if (silentPayload && !request.authorizePayload(payloadClass)) {
                        return null;
                    }
                    if (request.decided(i)) {
                        return request.enforce() && (!request.resumedMembers() || request.authorizeMethods(i)) ? i : null;
                    }
                } else if (silentPayload) {
                    user = getCurrentUser(m);
                    if (!assertAuthorized(payloadClass, user)) {
                        return null;
                    }
                }
                if (payloadClass != null && i.getTargetClass().isAssignableFrom(payloadClass)
                    && !declaresAuthorization(i.getMethod())) {
                    // Payload policy runs at invocation. Capture the sender before a continuation can
                    // switch to another worker or another active user.
                    if (request != null) {
                        request.user();
                    }
                    return i;
                }
                if (request != null) {
                    user = request.user();
                } else if (!silentPayload || AuthenticatingInterceptor.this.getClass() != AuthenticatingInterceptor.class) {
                    user = getAuthorizingUser(m);
                }
                return assertAuthorized(i.getTargetClass(), i.getMethod(), user)
                        ? i : null;
            } catch (Throwable e) {
                return failed(i, m, e);
            }
        }

        private HandlerInvoker failed(HandlerInvoker i, DeserializingMessage m, Throwable failure) {
            Throwable error = mapAuthorizationFailure(failure, m);
            return new HandlerInvoker.DelegatingHandlerInvoker(i) {
                @Override
                public HandlerInvoker rebind(Object replacement, Supplier<HandlerInvoker> matcher) {
                    // A copying outer interceptor must not retry a refusal or a failed role lookup.
                    return this;
                }

                @Override
                public Object invoke(BiFunction<Object, Object, Object> resultCombiner) {
                    throw rethrow(error);
                }
            };
        }

        @Override
        public HandlerMethodPlanner<DeserializingMessage> getHandlerMethodPlanner() {
            HandlerMethodPlanner<DeserializingMessage> planner = delegate.getHandlerMethodPlanner();
            if (planner == null) {
                return null;
            }
            return new HandlerMethodPlanner<>() {
                @Override
                public Object getCacheKey(DeserializingMessage message) {
                    return planner.getCacheKey(message);
                }

                @Override
                public Object getCacheKey(HandlerInput<DeserializingMessage> input) {
                    return planner.getCacheKey(input);
                }

                @Override
                public HandlerMethodPreparation<DeserializingMessage> prepare(DeserializingMessage message) {
                    return authorize(planner.prepare(message), message.getPayloadClass(), false);
                }

                @Override
                public HandlerMethodPreparation<DeserializingMessage> prepare(
                        HandlerInput<DeserializingMessage> input) {
                    Object payload = input.getPayload();
                    return authorize(planner.prepare(input), payload == null ? null : payload.getClass(),
                                     input instanceof LocalExecution);
                }

                @Override
                public HandlerMethodApplicability<DeserializingMessage> prepareApplicability(
                        HandlerInput<DeserializingMessage> input) {
                    HandlerMethodApplicability<DeserializingMessage> source = planner.prepareApplicability(input);
                    if (!source.isCacheable()) {
                        return HandlerMethodApplicability.unsupported();
                    }
                    Object payload = input.getPayload();
                    return source.withPreparation(authorize(
                            source.preparation(), payload == null ? null : payload.getClass(),
                            input instanceof LocalExecution));
                }

                private HandlerMethodPreparation<DeserializingMessage> authorize(
                        HandlerMethodPreparation<DeserializingMessage> preparation, Class<?> payloadClass,
                        boolean localExecution) {
                    if (!preparation.isPrepared()) {
                        return preparation;
                    }
                    HandlerMethodPlan<DeserializingMessage> plan = preparation.plan();
                    if (plan instanceof CompositeLocalPlan local) {
                        return localExecution && selection != null
                                ? HandlerMethodPreparation.prepared(authorizeLocal(local))
                                : HandlerMethodPreparation.unsupported();
                    }
                    if (selection != null && selection.hasAlternatives(plan.getMethod())) {
                        return HandlerMethodPreparation.unsupported();
                    }
                    if ((!(payloadClass != null && plan.getTargetClass().isAssignableFrom(payloadClass))
                         || declaresAuthorization(plan.getMethod()))
                        && requiresAuthorization(plan.getTargetClass(), plan.getMethod())) {
                        return HandlerMethodPreparation.unsupported();
                    }
                    if (payloadClass == null || !canIgnoreSilently(payloadClass)) {
                        return preparation;
                    }
                    // Silent payloads need per-invocation skip and failure reporting. A failed
                    // role lookup during applicability must never be retried as a fresh decision.
                    return HandlerMethodPreparation.unsupported();
                }

                @Override
                public boolean isPayloadClassKey(HandlerInput<DeserializingMessage> input) {
                    return planner.isPayloadClassKey(input);
                }

                @Override
                public boolean isNoMatchPayloadClassKey(HandlerInput<DeserializingMessage> input) {
                    return planner.isNoMatchPayloadClassKey(input);
                }
            };
        }

        protected Throwable mapAuthorizationFailure(Throwable failure, DeserializingMessage message) {
            return message.getContext(AuthorizationFailureMapper.class)
                    .map(mapper -> mapper.mapAuthorizationFailure(failure))
                    .orElse(failure);
        }

        @Override
        public Class<?> getTargetClass() {
            return delegate.getTargetClass();
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }
}
