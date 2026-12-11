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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

/**
 * Implemented by a {@link DispatchInterceptor} that treats the event of a Model commit differently from an event
 * published through a gateway.
 *
 * <p>A Model commit stores and publishes the update it applies. Before the update is applied, its event passes the
 * dispatch interceptors registered for {@link MessageType#EVENT} through
 * {@link DispatchInterceptor#interceptDispatch(Message, MessageType, String, String)}, like any other event. An
 * interceptor only implements this interface when that is not appropriate for a Model event; the SDK uses it for
 * data protection, which protects the serialized event instead of the update the Model applies, and for the
 * publication guard, which does not count the event as a further publication. Interceptors that delegate to other
 * interceptors implement it to pass the distinction on.</p>
 */
public interface ModelEventDispatchInterceptor {

    /**
     * Intercepts the event of an update that a Model commit is about to apply. The current message is the message
     * whose handling caused the commit, if any.
     *
     * @param event     the event to intercept, carrying the update as its payload
     * @param update    the update as the Model pipeline evaluates it
     * @param namespace the namespace the event is published to (can be null)
     * @return the event to apply and store, or {@code null} to suppress the update
     */
    Message interceptModelEvent(Message event, DeserializingMessage update, String namespace);

    /**
     * Intercepts a Model event with the given interceptor, using its Model-specific treatment when it has one and
     * ordinary event dispatch interception otherwise.
     */
    static Message intercept(DispatchInterceptor interceptor, Message event, DeserializingMessage update,
                             String namespace) {
        return interceptor instanceof ModelEventDispatchInterceptor modelEvents
                ? modelEvents.interceptModelEvent(event, update, namespace)
                : interceptor.interceptDispatch(event, MessageType.EVENT, null, namespace);
    }
}
