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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.util.List;
import java.util.ServiceLoader;

/**
 * Mechanism that enables modification, monitoring, or conditional suppression of messages before they are dispatched to
 * local handlers or published to the Fluxzero Runtime.
 * <p>
 * A {@code DispatchInterceptor} allows observing and transforming messages during the dispatch process. It is typically
 * used to inject metadata, rewrite payloads, log outgoing messages, or prevent dispatching certain messages based on
 * custom rules.
 * <p>
 * Implementations can also be registered via Java's {@link ServiceLoader}. Service-loaded interceptors are picked up
 * automatically by Fluxzero, including when using the {@code TestFixture}, and are ordered using {@link
 * io.fluxzero.sdk.common.Order @Order}.
 *
 * <p><strong>Key behaviors:</strong>
 * <ul>
 *   <li>{@link #interceptDispatch} is used for altering or blocking a message before it's handled or published.</li>
 *   <li>{@link #modifySerializedMessage} can change the final serialized message before it's stored or sent to the Fluxzero Runtime.</li>
 *   <li>{@link #monitorDispatch} is a post-processing hook for monitoring without side effects or blocking.</li>
 * </ul>
 *
 * @see io.fluxzero.sdk.configuration.FluxzeroBuilder#addDispatchInterceptor
 */
@FunctionalInterface
public interface DispatchInterceptor {

    /**
     * Default dispatch interceptors discovered via Java's service loader, sorted by {@link
     * io.fluxzero.sdk.common.Order}. These interceptors are applied automatically by Fluxzero.
     */
    List<DispatchInterceptor> defaultInterceptors = ClientUtils.loadServices(DispatchInterceptor.class);

    /**
     * No-op implementation of the {@code DispatchInterceptor} that returns the original message unchanged.
     */
    DispatchInterceptor noOp = new DispatchInterceptor() {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return message;
        }

        @Override
        public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
            return PreparedLocalDispatch.noOp;
        }
    };

    /**
     * Intercepts the dispatch of a message before it is serialized and published or locally handled.
     * <p>
     * You may modify the message or return {@code null} to block dispatching. Throwing an exception also prevents
     * dispatching.
     *
     * @param message     the message to be dispatched
     * @param messageType the type of the message (e.g., COMMAND, EVENT, etc.)
     * @param topic       the target topic or null if not applicable
     * @return the modified message, the same message, or {@code null} to prevent dispatch
     */
    Message interceptDispatch(Message message, MessageType messageType, String topic);

    /**
     * Intercepts a dispatch to a specific namespace.
     * <p>
     * The default implementation delegates to the namespace-agnostic method so existing interceptors retain their
     * behavior. Interceptors that access namespace-sensitive resources can override this method.
     *
     * @param message     the message to be dispatched
     * @param messageType the type of the message
     * @param topic       the target topic or {@code null}
     * @param namespace   the target namespace or {@code null} for the application namespace
     * @return the modified message, the same message, or {@code null} to prevent dispatch
     */
    default Message interceptDispatch(Message message, MessageType messageType, String topic, String namespace) {
        return interceptDispatch(message, messageType, topic);
    }

    /**
     * Intercepts a message that may still be handled locally.
     *
     * <p>The default delegates to the regular dispatch hook. Interceptors that externalize data may defer that side
     * effect until external publication is certain while keeping the message safe for the remaining interceptor
     * chain.</p>
     *
     * @param message     the message to be dispatched
     * @param messageType the type of the message
     * @param topic       the target topic or {@code null}
     * @param namespace   the target namespace or {@code null} for the application namespace
     * @return the modified message, the same message, or {@code null} to prevent dispatch
     */
    default Message interceptLocalDispatch(Message message, MessageType messageType, String topic, String namespace) {
        return interceptDispatch(message, messageType, topic, namespace);
    }

    /**
     * Carries interceptor-private local dispatch state across a replacement {@link Message}.
     *
     * <p>The default does nothing. Stateful interceptors may override this without exposing
     * their transient state through message metadata or serialization.</p>
     *
     * @param previousMessage the message before another interceptor replaced it
     * @param replacement     the replacement returned by that interceptor, or {@code null} when dispatch was suppressed
     */
    default void preserveLocalDispatchState(Message previousMessage, Message replacement) {
        // No-op by default
    }

    /**
     * Returns whether this interceptor may attach transient state during {@link #interceptLocalDispatch}.
     */
    default boolean storesLocalDispatchState() {
        return false;
    }

    /**
     * Completes side effects that were deferred while a message was still eligible for local handling.
     *
     * <p>This hook may be called before a local handler whose message will subsequently be published. Implementations
     * should be idempotent because multiple local registries may independently request publication, and should also
     * complete deferred work from {@link #modifySerializedMessage} for a direct external fallback.</p>
     *
     * @param message     the intercepted message
     * @param messageType the type of the message
     * @param topic       the target topic or {@code null}
     */
    default void beforeExternalDispatch(Message message, MessageType messageType, String topic) {
        // No-op by default
    }

    /**
     * Releases transient state retained for a completed local dispatch candidate.
     *
     * @param message the final intercepted message
     */
    default void completeLocalDispatch(Message message) {
        // No-op by default
    }

    /**
     * Returns a view that supplies the given namespace when callers use the namespace-agnostic dispatch method.
     * Other dispatch hooks continue to delegate to this interceptor.
     *
     * @param namespace the namespace to attach to dispatch interception
     * @return a namespace-bound view of this interceptor
     */
    default DispatchInterceptor withNamespace(String namespace) {
        DispatchInterceptor delegate = this;
        return new DispatchInterceptor() {
            @Override
            public Message interceptDispatch(Message message, MessageType messageType, String topic) {
                return delegate.interceptDispatch(message, messageType, topic, namespace);
            }

            @Override
            public Message interceptDispatch(Message message, MessageType messageType, String topic,
                                             String dispatchNamespace) {
                return delegate.interceptDispatch(message, messageType, topic, dispatchNamespace);
            }

            @Override
            public Message interceptLocalDispatch(Message message, MessageType messageType, String topic,
                                                  String dispatchNamespace) {
                return delegate.interceptLocalDispatch(message, messageType, topic, dispatchNamespace);
            }

            @Override
            public void preserveLocalDispatchState(Message previousMessage, Message replacement) {
                delegate.preserveLocalDispatchState(previousMessage, replacement);
            }

            @Override
            public boolean storesLocalDispatchState() {
                return delegate.storesLocalDispatchState();
            }

            @Override
            public void beforeExternalDispatch(Message message, MessageType messageType, String topic) {
                delegate.beforeExternalDispatch(message, messageType, topic);
            }

            @Override
            public void completeLocalDispatch(Message message) {
                delegate.completeLocalDispatch(message);
            }

            @Override
            public void monitorLocalOnlyDispatch(Message message, MessageType type, String topic, String namespace,
                                                 boolean request) {
                delegate.monitorLocalOnlyDispatch(message, type, topic, namespace, request);
            }

            @Override
            public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
                return delegate.prepareLocalDispatch(descriptor);
            }

            @Override
            public SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage, Message message,
                                                             MessageType messageType, String topic) {
                return delegate.modifySerializedMessage(serializedMessage, message, messageType, topic);
            }

            @Override
            public Message interceptModelEvent(Message event, DeserializingMessage update,
                                               String dispatchNamespace) {
                return delegate.interceptModelEvent(event, update, dispatchNamespace);
            }

            @Override
            public SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage,
                                                             DeserializingMessage source, MessageType messageType,
                                                             String topic, String dispatchNamespace) {
                return delegate.modifySerializedMessage(serializedMessage, source, messageType, topic,
                                                        dispatchNamespace);
            }

            @Override
            public void monitorDispatch(Message message, MessageType messageType, String topic,
                                        String dispatchNamespace, boolean request) {
                delegate.monitorDispatch(message, messageType, topic, dispatchNamespace, request);
            }
        };
    }

    /**
     * Prepares this interceptor for repeated local dispatches with the same static message characteristics.
     *
     * <p>This optional method lets local handling apply an interceptor without creating a complete {@link Message}
     * first. Implementations must preserve the observable behavior of {@link #interceptDispatch(Message, MessageType,
     * String)}. Return {@code null} when that is not possible; Fluxzero will then use the regular dispatch path for
     * this payload type.</p>
     *
     * <p>The returned policy may be cached and used concurrently. State belonging to a single dispatch must be stored
     * in the supplied {@link io.fluxzero.sdk.tracking.handling.LocalExecution}, not in the policy itself.</p>
     *
     * @param descriptor payload class, message type, and topic shared by the local dispatches
     * @return a thread-safe prepared policy, or {@code null} to use regular message-based dispatch
     */
    default PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
        return null;
    }

    /**
     * Allows modifications to the serialized representation of the message before it is actually published.
     * <p>
     * This is called after {@link #interceptDispatch} and should not be used to block dispatching — use
     * {@link #interceptDispatch} for that purpose instead.
     *
     * @param serializedMessage the serialized form of the message
     * @param message           the deserialized message object
     * @param messageType       the message type
     * @param topic             the target topic
     * @return the modified or original {@link SerializedMessage}
     */
    default SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage,
                                                      Message message, MessageType messageType, String topic) {
        return serializedMessage;
    }

    /**
     * Modifies an event derived from a handled message while retaining access to its transient handling context.
     *
     * <p>Model commits use this hook because an applied command can contain restored private values that must not
     * enter the event stream. The default invokes the ordinary serialized-message hook, preserving existing
     * interceptors and their ordering. The source remains the complete logical update; changes to the supplied
     * serialized candidate must not change what was asserted or applied.</p>
     *
     * @param serializedMessage the current serialized candidate, including preceding interceptor changes
     * @param source the applied message and its non-persistent handling context
     * @param messageType the outgoing message type
     * @param topic the outgoing topic, or {@code null}
     * @param namespace the outgoing namespace, or {@code null} for the application namespace
     * @return the modified or original serialized message
     */
    default SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage,
                                                      DeserializingMessage source, MessageType messageType,
                                                      String topic, String namespace) {
        return modifySerializedMessage(serializedMessage, source.toMessage(), messageType, topic);
    }

    /**
     * Intercepts the event of an update that a Model commit is about to apply.
     *
     * <p>A Model commit does not publish through the event gateway; it stores and publishes the update it applies.
     * This method gives dispatch interceptors the same opportunity they have for other events. The default
     * implementation delegates to {@link #interceptDispatch(Message, MessageType, String, String)} with
     * {@link MessageType#EVENT}, so an interceptor written for events also sees Model events. Override it only when
     * a Model event needs different treatment than an event published through the gateway. While it runs, the
     * current message is the message whose handling caused the commit, if any.</p>
     *
     * <p>Interception happens after apply interceptors and before the update is applied. The returned metadata
     * becomes the metadata of the event. A replaced payload, which must have the same type, is what the Model
     * applies and what is stored. Returning {@code null} suppresses the update: it is not applied, stored or
     * published, exactly like an apply that changes nothing.</p>
     *
     * @param event     the event to intercept, carrying the update as its payload
     * @param update    the update as the Model pipeline evaluates it
     * @param namespace the namespace the event is published to (can be null)
     * @return the event to apply and store, or {@code null} to suppress the update
     */
    default Message interceptModelEvent(Message event, DeserializingMessage update, String namespace) {
        return interceptDispatch(event, MessageType.EVENT, null, namespace);
    }

    /**
     * Hook to observe the dispatch of a message. This method is called after all interceptors have had a chance to
     * block or modify the message.
     * <p>
     * Use this for logging or metrics, but <em>not</em> to alter or block the message.
     *
     * @param message     the final message about to be handled or published
     * @param messageType the type of the message
     * @param topic       the topic to which the message is dispatched (can be null)
     * @param namespace   the namespace to which the message is dispatched (can be null)
     * @param request     whether the sender expects a response to this dispatch
     */
    default void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                 boolean request) {
        // No-op by default
    }

    /**
     * Observes a dispatch attempt for which external publication is forbidden. The restriction includes the original
     * payload even when interception replaces it with an unmarked type. This does not imply a local handler exists.
     * The default preserves existing monitors by delegating to {@link #monitorDispatch}.
     *
     * @param message the final intercepted message
     * @param messageType the message type
     * @param topic the optional topic
     * @param namespace the optional namespace
     * @param request whether the sender expects a response
     */
    default void monitorLocalOnlyDispatch(Message message, MessageType messageType, String topic, String namespace,
                                         boolean request) {
        monitorDispatch(message, messageType, topic, namespace, request);
    }

    /**
     * Chains this interceptor with another. The resulting interceptor applies this one first, then the next one.
     *
     * @param nextInterceptor the interceptor to run after this one
     * @return a new {@code DispatchInterceptor} representing the combined logic
     */
    default DispatchInterceptor andThen(DispatchInterceptor nextInterceptor) {
        return CompositeDispatchInterceptor.combine(this, nextInterceptor);
    }
}
