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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import lombok.SneakyThrows;

import java.lang.reflect.Executable;
import java.util.concurrent.Callable;

/**
 * Rejects messages that a Model's {@link Apply @Apply} method publishes.
 *
 * <p>An {@code @Apply} method of a Model computes the Model's next state. It also runs when a Model that is not
 * cached is rebuilt from its stored events, so anything it publishes would be published again on every rebuild, and
 * it is never part of the commit. Gateways therefore refuse a message dispatched while a Model's {@code @Apply}
 * method runs. Handle the applied event instead, or use a {@code @Deadline} for delayed work.
 *
 * <p>Legacy {@code @Aggregate} applies are not affected. This class is part of the SDK's internal wiring between Model
 * application and the gateways; applications do not call it.
 */
public final class ModelApplyPublicationGuard {
    private static final ThreadLocal<Executable> currentApply = new ThreadLocal<>();

    private ModelApplyPublicationGuard() {
    }

    /**
     * Runs a Model's {@code @Apply} method, rejecting any message it publishes.
     *
     * @param applyMethod the {@code @Apply} method that the task invokes
     * @param task        the invocation
     * @return the result of the invocation
     */
    @SneakyThrows
    public static <T> T run(Executable applyMethod, Callable<T> task) {
        Executable previous = currentApply.get();
        currentApply.set(applyMethod);
        try {
            return task.call();
        } finally {
            if (previous == null) {
                currentApply.remove();
            } else {
                currentApply.set(previous);
            }
        }
    }

    /**
     * Fails when a Model's {@code @Apply} method is running on this thread.
     *
     * @param messageType  the type of the message being published
     * @param payloadClass the payload class of the message, or {@code null} when unknown
     * @throws IllegalStateException when called from a Model's {@code @Apply} method
     */
    public static void checkPublication(MessageType messageType, Class<?> payloadClass) {
        Executable applyMethod = currentApply.get();
        if (applyMethod != null) {
            throw new IllegalStateException(
                    ("@Apply method %s of a Model must not publish messages, but published %s %s. An @Apply method "
                     + "computes the Model's next state and also runs when the Model is rebuilt from its events, so "
                     + "the message would be published again. Handle the applied event in an event handler instead, "
                     + "or use a @Deadline for delayed work.").formatted(
                            describe(applyMethod), messageType,
                            payloadClass == null ? "message" : payloadClass.getName()));
        }
    }

    private static String describe(Executable method) {
        String owner = method.getDeclaringClass().getName();
        return method instanceof java.lang.reflect.Constructor<?> ? owner + "(..)" : owner + "." + method.getName() + "(..)";
    }
}
