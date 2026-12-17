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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import lombok.NonNull;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;

import static io.fluxzero.sdk.common.ClientUtils.getLocalHandlerAnnotation;
import static io.fluxzero.sdk.common.ClientUtils.isSelfTracking;

/**
 * Selects the handler methods that a tracked consumer invokes.
 * <p>
 * A method marked with {@link LocalHandler} takes part only when it {@link LocalHandler#allowExternalMessages() allows
 * external messages}. The same applies to a payload class that handles its own requests or schedules: such a
 * self-handler is a local handler unless it is marked with {@link io.fluxzero.sdk.tracking.TrackSelf}. When that class
 * is also registered as a handler, tracking does not invoke it for a payload of exactly that class; the application
 * that dispatches or schedules such a payload handles it locally. Use
 * {@code @LocalHandler(allowExternalMessages = true)} or {@code @TrackSelf} to also handle such payloads published by
 * other applications.
 *
 * @param messageType the message type of the tracked consumer
 */
public record TrackedHandlerFilter(@NonNull MessageType messageType) implements HandlerFilter {

    @Override
    public boolean test(Class<?> ownerType, Executable executable) {
        return getLocalHandlerAnnotation(ownerType, executable).map(LocalHandler::allowExternalMessages).orElse(true);
    }

    MessageFilter<DeserializingMessage> restrict(MessageFilter<? super DeserializingMessage> filter) {
        if (handlesSelfLocally(messageType)) {
            return NOT_LOCAL_SELF_HANDLING.and(filter);
        }
        @SuppressWarnings("unchecked")
        MessageFilter<DeserializingMessage> result = (MessageFilter<DeserializingMessage>) filter;
        return result;
    }

    /**
     * Returns whether payloads of the given message type are handled locally by their own handler methods.
     */
    static boolean handlesSelfLocally(MessageType messageType) {
        return messageType.isRequest() || messageType == MessageType.SCHEDULE;
    }

    private static final MessageFilter<DeserializingMessage> NOT_LOCAL_SELF_HANDLING = new MessageFilter<>() {
        @Override
        public boolean test(DeserializingMessage message, Executable executable,
                            Class<? extends Annotation> handlerAnnotation, Class<?> targetClass) {
            return !mayHandleOwnPayload(executable, targetClass) || !targetClass.equals(message.getPayloadClass());
        }

        @Override
        public MessageFilter<? super DeserializingMessage> prepare(Executable executable,
                                                                   Class<? extends Annotation> handlerAnnotation,
                                                                   Class<?> targetClass) {
            return mayHandleOwnPayload(executable, targetClass) ? NOT_OWN_PAYLOAD : MessageFilter.allowAll();
        }
    };

    /*
        Prepared for a method that is known to be a local self-handler, so that tracking only compares the payload
        class of each message.
     */
    private static final MessageFilter<DeserializingMessage> NOT_OWN_PAYLOAD =
            (message, executable, handlerAnnotation, targetClass) -> !targetClass.equals(message.getPayloadClass());

    /*
        A method is a local self-handler only when it may receive a payload of its own class and neither @LocalHandler
        nor @TrackSelf decides where it runs.
     */
    private static boolean mayHandleOwnPayload(Executable executable, Class<?> targetClass) {
        if (targetClass == null || getLocalHandlerAnnotation(targetClass, executable).isPresent()
            || isSelfTracking(targetClass, executable)) {
            return false;
        }
        return executable.getParameterCount() == 0
               || executable.getParameterTypes()[0].isAssignableFrom(targetClass);
    }
}
