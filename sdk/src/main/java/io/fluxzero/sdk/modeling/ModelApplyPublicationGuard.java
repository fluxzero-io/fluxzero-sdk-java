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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.websocket.WebsocketMetricDispatch;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.LocalDispatchDescriptor;
import io.fluxzero.sdk.publishing.ModelEventDispatchInterceptor;
import io.fluxzero.sdk.publishing.PreparedLocalDispatch;
import io.fluxzero.sdk.tracking.handling.LocalExecution;
import lombok.SneakyThrows;

import java.lang.reflect.Executable;
import java.util.concurrent.Callable;

/**
 * Rejects messages that a Model's {@link Apply @Apply} method publishes.
 *
 * <p>An {@code @Apply} method of a Model computes the Model's next state. It also runs when a Model that is not
 * cached is rebuilt from its stored events, so anything it publishes would be published again on every rebuild, and
 * it is never part of the commit. Model application marks the thread while such a method runs, and Fluxzero registers
 * {@link #INSTANCE} as the first dispatch interceptor for commands, events, queries, custom messages, metrics, web
 * requests and schedules, so an application publication in that scope fails before any other interceptor sees it.
 * The SDK may still report a WebSocket read through the normal metrics chain. Handle the applied event in an
 * event handler, or use a {@code @Deadline} for delayed work.
 *
 * <p>Model events published by the commit are not affected, and neither are legacy {@code @Aggregate} applies, which
 * do not mark the thread. This class is part of the SDK's internal wiring between Model application and dispatch;
 * applications do not call it.
 */
public final class ModelApplyPublicationGuard implements DispatchInterceptor, ModelEventDispatchInterceptor {
    /**
     * The dispatch interceptor that rejects messages published from a Model's {@code @Apply} method.
     */
    public static final ModelApplyPublicationGuard INSTANCE = new ModelApplyPublicationGuard();

    private static final ThreadLocal<Executable> currentApply = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> rebuilding = new ThreadLocal<>();

    private static final PreparedLocalDispatch preparedLocalDispatch = new PreparedLocalDispatch() {
        @Override
        public boolean prepare(LocalExecution execution) {
            return !Graph.isApplying();
        }
    };

    private ModelApplyPublicationGuard() {
    }

    @Override
    public Message interceptDispatch(Message message, MessageType messageType, String topic) {
        if (Graph.isApplying() && !(messageType == MessageType.METRICS && WebsocketMetricDispatch.claim(message))) {
            throw new IllegalStateException(FluxzeroErrors.modelApplyPublished(
                    describe(currentApply.get()), messageType, message.getPayloadClass()).format());
        }
        return message;
    }

    /**
     * Leaves the Model events of a commit unchanged: Fluxzero publishes them, not an {@code @Apply} method.
     */
    @Override
    public Message interceptModelEvent(Message event, DeserializingMessage update, String namespace) {
        return event;
    }

    /**
     * Keeps prepared local dispatch available. Inside a Model's {@code @Apply} method the policy falls back to regular
     * dispatch, where {@link #interceptDispatch} rejects the message.
     */
    @Override
    public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
        return preparedLocalDispatch;
    }

    /**
     * Runs a Model's {@code @Apply} method, rejecting any message it publishes.
     *
     * @param applyMethod the {@code @Apply} method that the task invokes
     * @param task        the invocation
     * @return the result of the invocation
     */
    public static <T> T run(Executable applyMethod, Callable<T> task) {
        return run(applyMethod, null, CommitAttempt.LookupPhase.PAYLOAD, task);
    }

    /** Runs an Apply while retaining the identity of a separately invoked Model or member receiver. */
    @SneakyThrows
    static <T> T run(Executable applyMethod, Object receiverIdentity, CommitAttempt.LookupPhase phase, Callable<T> task) {
        Executable previous = currentApply.get();
        CommitAttempt context = CommitAttempt.lookupInvocation();
        Executable previousLookup = context == null ? null : context.lookupMethod;
        Object previousReceiver = context == null ? null : context.lookupReceiver;
        String previousScope = context == null ? null : context.lookupScope;
        CommitAttempt.LookupPhase previousPhase = context == null ? null : context.lookupPhase;
        if (context != null) {
            context.lookupMethod = applyMethod;
            context.lookupReceiver = receiverIdentity;
            context.lookupScope = null;
            context.lookupPhase = phase;
        }
        currentApply.set(applyMethod);
        try {
            return task.call();
        } finally {
            if (context != null) {
                context.lookupMethod = previousLookup;
                context.lookupReceiver = previousReceiver;
                context.lookupScope = previousScope;
                context.lookupPhase = previousPhase;
            }
            if (previous == null) {
                currentApply.remove();
            } else {
                currentApply.set(previous);
            }
        }
    }

    /**
     * Rebuilds a Model from a stored event, for {@link Graph#isLoading()}.
     */
    @SneakyThrows
    static <T> T rebuild(Callable<T> task) {
        if (rebuilding.get() != null) {
            return task.call();
        }
        rebuilding.set(Boolean.TRUE);
        try {
            return task.call();
        } finally {
            rebuilding.remove();
        }
    }

    static boolean applying() {
        return currentApply.get() != null;
    }

    static boolean loading() {
        return rebuilding.get() != null;
    }

    private static String describe(Executable method) {
        String owner = method.getDeclaringClass().getName();
        return method instanceof java.lang.reflect.Constructor<?> ? owner + "(..)" : owner + "." + method.getName() + "(..)";
    }
}
