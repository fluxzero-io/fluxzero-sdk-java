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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.tracking.handling.LocalExecution;

import java.util.ArrayList;
import java.util.List;

/** Ordered, flat dispatch chain that can compile the same order into a local policy. */
final class CompositeDispatchInterceptor implements DispatchInterceptor, ModelEventDispatchInterceptor {
    private final DispatchInterceptor[] interceptors;
    private final DispatchInterceptor[] monitoringInterceptors;
    private final DispatchInterceptor[] localStateOwners;

    private CompositeDispatchInterceptor(List<DispatchInterceptor> interceptors) {
        this.interceptors = interceptors.toArray(
                DispatchInterceptor[]::new);
        this.monitoringInterceptors = interceptors.stream()
                .filter(CompositeDispatchInterceptor::overridesMonitorDispatch)
                .toArray(DispatchInterceptor[]::new);
        this.localStateOwners = interceptors.stream()
                .filter(CompositeDispatchInterceptor::observesLocalDispatch)
                .toArray(DispatchInterceptor[]::new);
    }

    static DispatchInterceptor combine(DispatchInterceptor first, DispatchInterceptor second) {
        List<DispatchInterceptor> result = new ArrayList<>();
        add(result, first);
        add(result, second);
        return new CompositeDispatchInterceptor(result);
    }

    private static void add(List<DispatchInterceptor> target, DispatchInterceptor interceptor) {
        if (interceptor instanceof CompositeDispatchInterceptor composite) {
            for (DispatchInterceptor nested :
                    composite.interceptors) {
                target.add(nested);
            }
        } else {
            target.add(interceptor);
        }
    }

    static boolean requiresMonitoring(DispatchInterceptor interceptor, MessageType messageType) {
        if (interceptor instanceof CompositeDispatchInterceptor composite) {
            return composite.requiresMonitoring(messageType);
        }
        return overridesMonitorDispatch(interceptor)
               && requiresMonitoringInterceptor(interceptor, messageType);
    }

    private boolean requiresMonitoring(MessageType messageType) {
        for (DispatchInterceptor interceptor : monitoringInterceptors) {
            if (requiresMonitoringInterceptor(interceptor, messageType)) {
                return true;
            }
        }
        return false;
    }

    private static boolean requiresMonitoringInterceptor(DispatchInterceptor interceptor, MessageType messageType) {
        return interceptor.getClass() != AdhocDispatchInterceptor.class
               || AdhocDispatchInterceptor.hasAdhocInterceptor(messageType);
    }

    /*
        Only interceptors that override a local dispatch hook take part in it, so the default chain does no extra work.
     */
    private static boolean observesLocalDispatch(DispatchInterceptor interceptor) {
        try {
            Class<?> type = interceptor.getClass();
            return type.getMethod("completeLocalDispatch", Message.class).getDeclaringClass()
                           != DispatchInterceptor.class
                   || type.getMethod("completeLocalDispatch", Message.class, boolean.class).getDeclaringClass()
                           != DispatchInterceptor.class
                   || type.getMethod("preserveLocalDispatchState", Message.class, Message.class).getDeclaringClass()
                           != DispatchInterceptor.class;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("DispatchInterceptor contract is missing a local dispatch hook", e);
        }
    }

    private static boolean overridesMonitorDispatch(DispatchInterceptor interceptor) {
        try {
            return interceptor.getClass().getMethod(
                            "monitorDispatch", Message.class, MessageType.class, String.class, String.class,
                            boolean.class)
                    .getDeclaringClass() != DispatchInterceptor.class
                   || interceptor.getClass().getMethod("monitorLocalOnlyDispatch", Message.class, MessageType.class,
                            String.class, String.class, boolean.class).getDeclaringClass() != DispatchInterceptor.class;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("DispatchInterceptor contract is missing monitorDispatch", e);
        }
    }

    @Override
    public Message interceptDispatch(Message message, MessageType messageType, String topic) {
        return interceptDispatch(message, messageType, topic, null);
    }

    @Override
    public Message interceptDispatch(Message message, MessageType messageType, String topic, String namespace) {
        for (int index = 0;
             index < interceptors.length;
             index++) {
            if (message == null) {
                return null;
            }
            message = interceptors[index].interceptDispatch(
                    message, messageType, topic,
                    namespace);
        }
        return message;
    }

    @Override
    public Message interceptLocalDispatch(Message message, MessageType messageType, String topic, String namespace) {
        Message original = message;
        for (DispatchInterceptor interceptor : interceptors) {
            if (message == null) {
                return null;
            }
            Message previous = message;
            try {
                // Only the built-in interceptor needs the original restriction before negotiating KV storage.
                // Keep custom interceptors and subclasses on their existing dispatch hook.
                message = message != original && interceptor.getClass() == DataProtectionInterceptor.class
                        && original.getPayloadClass() != message.getPayloadClass()
                        && DefaultGenericGateway.isLocalOnly(original.getPayloadClass())
                        ? ((DataProtectionInterceptor) interceptor).interceptLocalOnlyReplacement(message, messageType, namespace)
                        : interceptor.interceptLocalDispatch(message, messageType, topic, namespace);
            } catch (RuntimeException | Error e) {
                completeLocalDispatch(previous, false);
                throw e;
            }
            if (message != previous) {
                for (DispatchInterceptor stateOwner : localStateOwners) {
                    stateOwner.preserveLocalDispatchState(previous, message);
                }
            }
        }
        return message;
    }

    @Override
    public void beforeExternalDispatch(Message message, MessageType messageType, String topic) {
        for (DispatchInterceptor interceptor : interceptors) {
            interceptor.beforeExternalDispatch(message, messageType, topic);
        }
    }

    @Override
    public void completeLocalDispatch(Message message) {
        for (DispatchInterceptor stateOwner : localStateOwners) {
            stateOwner.completeLocalDispatch(message);
        }
    }

    @Override
    public void completeLocalDispatch(Message message, boolean published) {
        for (DispatchInterceptor stateOwner : localStateOwners) {
            stateOwner.completeLocalDispatch(message, published);
        }
    }

    @Override
    public void preserveLocalDispatchState(Message previousMessage, Message replacement) {
        for (DispatchInterceptor stateOwner : localStateOwners) {
            stateOwner.preserveLocalDispatchState(previousMessage, replacement);
        }
    }

    @Override
    public void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                boolean request) {
        for (int index = 0;
             index < monitoringInterceptors.length;
             index++) {
            monitoringInterceptors[index].monitorDispatch(
                    message, messageType, topic,
                    namespace, request);
        }
    }

    @Override
    public void monitorLocalOnlyDispatch(Message message, MessageType messageType, String topic, String namespace,
                                         boolean request) {
        for (DispatchInterceptor interceptor : monitoringInterceptors) {
            interceptor.monitorLocalOnlyDispatch(message, messageType, topic, namespace, request);
        }
    }

    @Override
    public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                     MessageType messageType, String topic) {
        for (int index = 0;
             index < interceptors.length;
             index++) {
            if (serialized == null) {
                return null;
            }
            serialized = interceptors[index]
                    .modifySerializedMessage(
                            serialized, message,
                            messageType, topic);
        }
        return serialized;
    }

    @Override
    public Message interceptModelEvent(Message event, DeserializingMessage update, String namespace) {
        for (DispatchInterceptor interceptor : interceptors) {
            if (event == null) {
                return null;
            }
            event = ModelEventDispatchInterceptor.intercept(interceptor, event, update, namespace);
        }
        return event;
    }

    @Override
    public SerializedMessage modifySerializedMessage(SerializedMessage serialized, DeserializingMessage source,
                                                     MessageType messageType, String topic, String namespace) {
        for (DispatchInterceptor interceptor : interceptors) {
            if (serialized == null) {
                return null;
            }
            serialized = interceptor.modifySerializedMessage(serialized, source, messageType, topic, namespace);
        }
        return serialized;
    }

    @Override
    public PreparedLocalDispatch prepareLocalDispatch(LocalDispatchDescriptor descriptor) {
        List<PreparedLocalDispatch> prepared = new ArrayList<>(interceptors.length);
        for (int index = 0;
             index < interceptors.length;
             index++) {
            PreparedLocalDispatch policy = interceptors[index]
                    .prepareLocalDispatch(descriptor);
            if (policy == null) {
                return null;
            }
            if (policy != PreparedLocalDispatch.noOp) {
                prepared.add(policy);
            }
        }
        if (prepared.isEmpty()) {
            return PreparedLocalDispatch.noOp;
        }
        PreparedLocalDispatch[] preparePolicies = prepared.stream()
                .filter(PreparedLocalDispatch::requiresPreparation).toArray(PreparedLocalDispatch[]::new);
        PreparedLocalDispatch[] metadataPolicies = prepared.toArray(PreparedLocalDispatch[]::new);
        return new PreparedLocalDispatch() {
            @Override
            public boolean prepare(LocalExecution execution) {
                return switch (preparePolicies.length) {
                    case 0 -> true;
                    case 1 -> preparePolicies[0].prepare(execution);
                    case 2 -> preparePolicies[0].prepare(execution)
                              && preparePolicies[1].prepare(execution);
                    case 3 -> preparePolicies[0].prepare(execution)
                              && preparePolicies[1].prepare(execution)
                              && preparePolicies[2].prepare(execution);
                    case 4 -> preparePolicies[0].prepare(execution)
                              && preparePolicies[1].prepare(execution)
                              && preparePolicies[2].prepare(execution)
                              && preparePolicies[3].prepare(execution);
                    default -> prepareAll(preparePolicies, execution);
                };
            }

            @Override
            public Metadata interceptMetadata(Metadata metadata, LocalExecution execution) {
                for (PreparedLocalDispatch policy : metadataPolicies) {
                    metadata = policy.interceptMetadata(metadata, execution);
                }
                return metadata;
            }
        };
    }

    private static boolean prepareAll(PreparedLocalDispatch[] policies, LocalExecution execution) {
        for (PreparedLocalDispatch policy : policies) {
            if (!policy.prepare(execution)) {
                return false;
            }
        }
        return true;
    }
}
