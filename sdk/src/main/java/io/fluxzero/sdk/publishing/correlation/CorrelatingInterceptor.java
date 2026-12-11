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

package io.fluxzero.sdk.publishing.correlation;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.LocalDispatchDescriptor;
import io.fluxzero.sdk.publishing.PreparedLocalDispatch;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import lombok.AllArgsConstructor;

import java.util.Objects;

import static io.fluxzero.sdk.Fluxzero.currentCorrelationData;
import static io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor.METADATA_KEY;
import static io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor.NAMESPACE_METADATA_KEY;
import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.DEFAULT_USER_KEY;

/**
 * A {@link DispatchInterceptor} that enriches outgoing messages with correlation metadata,
 * enabling full traceability across message flows within Fluxzero.
 *
 * <p>This interceptor ensures that dispatched messages inherit and extend the correlation context
 * from the currently handled message and runtime environment.
 * It collects metadata such as:
 * <ul>
 *   <li>Application ID, deployed application version, and client identifiers</li>
 *   <li>Consumer/tracker information (if running inside a {@link io.fluxzero.sdk.tracking.Tracker})</li>
 *   <li>Invocation ID (if within a tracked {@link io.fluxzero.sdk.tracking.handling.Invocation})</li>
 *   <li>Correlation ID and trace ID</li>
 *   <li>Trigger type and message type</li>
 * </ul>
 *
 * <p>When handling a {@link MessageType#COMMAND}, {@link MessageType#QUERY}, {@link MessageType#WEBREQUEST}
 * or {@link MessageType#CUSTOM} request, a newly published {@link MessageType#EVENT} inherits the application
 * metadata of that request: every entry whose key does not start with {@code $}, plus the standard {@code $user} entry and the
 * user entry written by the configured {@link UserProvider}. Other {@code $}-prefixed entries are reserved for the SDK and describe the incoming
 * message itself, such as its Model or aggregate identity, chunking, scheduling or request timeout; they are never
 * inherited. Trace entries reach the event through the correlation data below, exactly as for other message types.
 * Inherited values never overwrite explicit outgoing metadata, and the incoming message remains unchanged.
 *
 * <p>In all cases, the interceptor adds the current correlation data retrieved from:
 * {@link Fluxzero#currentCorrelationData()}.
 *
 * <h2>Example</h2>
 * <pre>{@code
 * Event event = new MyEvent(...);
 * eventGateway.publish(event);
 * }</pre>
 * The published event will automatically contain metadata such as:
 * <ul>
 *   <li>{@code $applicationVersion}, when configured</li>
 *   <li>{@code $taskId}, when configured</li>
 *   <li>{@code $correlationId}</li>
 *   <li>{@code $traceId}</li>
 *   <li>{@code $trigger}</li>
 *   <li>{@code $clientId}, {@code $clientName}</li>
 *   <li>{@code $tracker}, {@code $consumer}</li>
 * </ul>
 *
 * @see Fluxzero#currentCorrelationData()
 * @see DefaultCorrelationDataProvider
 * @see DispatchInterceptor
 */
@AllArgsConstructor
public class CorrelatingInterceptor implements DispatchInterceptor {
    private static final String RESERVED_KEY_PREFIX = "$";

    @Override
    public Message interceptDispatch(Message message, MessageType messageType, String topic) {
        Metadata metadata = message.getMetadata();
        DeserializingMessage currentMessage = DeserializingMessage.getCurrent();
        if (messageType == MessageType.EVENT) {
            if (currentMessage != null && currentMessage.getMessageType().isRequest()) {
                metadata = inheritedMetadata(currentMessage.getMetadata()).with(metadata);
            }
        }
        if (currentMessage != null) {
            String triggerNamespaceKey = DefaultCorrelationDataProvider.INSTANCE.getTriggerNamespaceKey();
            if (metadata.containsKey(triggerNamespaceKey)) {
                metadata = metadata.without(triggerNamespaceKey);
            }
        }
        CorrelationDataProvider provider = Fluxzero.getOptionally().map(Fluxzero::correlationDataProvider)
                .orElse(DefaultCorrelationDataProvider.INSTANCE);
        return message.withMetadata(provider == DefaultCorrelationDataProvider.INSTANCE
                                            ? metadata.with(DefaultCorrelationDataProvider.INSTANCE
                                                                    .getCorrelationMetadata(currentMessage))
                                            : metadata.with(currentCorrelationData()));
    }

    /**
     * Returns the request metadata a new event inherits: application entries and the user entry. Reserved
     * {@code $}-prefixed entries and protected-data references stay with the request.
     *
     * <p>The standard user key is always inherited, so an application that relays requests without resolving users
     * itself still passes the upstream actor on to its events.
     */
    static Metadata inheritedMetadata(Metadata requestMetadata) {
        Fluxzero fluxzero = Fluxzero.getOptionally().orElse(null);
        UserProvider userProvider = fluxzero == null ? UserProvider.defaultUserProvider : fluxzero.userProvider();
        Metadata withoutUser = userProvider != null && userProvider.containsUser(requestMetadata)
                ? userProvider.removeFromMetadata(requestMetadata) : requestMetadata;
        return requestMetadata.withoutIf(
                key -> key.equals(METADATA_KEY) || key.equals(NAMESPACE_METADATA_KEY)
                       || (key.startsWith(RESERVED_KEY_PREFIX) && !key.equals(DEFAULT_USER_KEY)
                           && withoutUser.containsKey(key)));
    }

    /**
     * Returns the metadata a Model event starts with before dispatch interception: the metadata of the applied
     * update without the reserved entries it merely copied from the message that caused the commit.
     *
     * <p>An update that is the handled message itself, or that was created while handling a message, carries that
     * message's metadata. Entries a new event would not inherit from that message are removed when the update still
     * holds the same value; application entries, the user entry, entries the update set itself and protected-data
     * references stay.</p>
     *
     * @param updateMetadata the metadata of the applied update
     * @param cause          the message whose handling caused the commit, or {@code null}
     * @return the metadata for the Model event
     */
    public static Metadata modelEventMetadata(Metadata updateMetadata, DeserializingMessage cause) {
        if (cause == null) {
            return updateMetadata;
        }
        Metadata causeMetadata = cause.getMetadata();
        Metadata inherited = inheritedMetadata(causeMetadata);
        return updateMetadata.withoutIf(
                key -> !key.equals(METADATA_KEY) && !key.equals(NAMESPACE_METADATA_KEY)
                       && causeMetadata.containsKey(key) && !inherited.containsKey(key)
                       && Objects.equals(causeMetadata.get(key), updateMetadata.get(key)));
    }

    @Override
    public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
        if (descriptor.messageType() == MessageType.EVENT) {
            return null;
        }
        return new PreparedLocalDispatch() {
            private volatile Metadata correlationMetadata;

            @Override
            public boolean prepare(io.fluxzero.sdk.tracking.handling.LocalExecution execution) {
                CorrelationDataProvider provider = Fluxzero.getOptionally().map(Fluxzero::correlationDataProvider)
                        .orElse(DefaultCorrelationDataProvider.INSTANCE);
                if (provider != DefaultCorrelationDataProvider.INSTANCE
                    && !(provider instanceof ApplicationVersionCorrelationDataProvider applicationVersionProvider
                         && applicationVersionProvider.decoratesDefaultProvider())
                    && !(provider instanceof TaskIdCorrelationDataProvider taskIdProvider
                         && taskIdProvider.decoratesDefaultProvider())) {
                    return false;
                }
                if (correlationMetadata == null) {
                    synchronized (this) {
                        if (correlationMetadata == null) {
                            correlationMetadata = Metadata.of(provider.getCorrelationData((DeserializingMessage) null));
                        }
                    }
                }
                return true;
            }

            @Override
            public Metadata interceptMetadata(Metadata metadata,
                                              io.fluxzero.sdk.tracking.handling.LocalExecution execution) {
                return metadata.with(correlationMetadata);
            }
        };
    }
}
