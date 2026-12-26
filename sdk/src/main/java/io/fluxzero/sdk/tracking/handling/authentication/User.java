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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.modeling.ApplyReads;
import lombok.SneakyThrows;

import java.security.Principal;
import java.util.concurrent.Callable;

/**
 * Represents an authenticated or system-level user identity within the Fluxzero Runtime.
 * <p>
 * A {@code User} provides role-based access information. User instances are propagated through message metadata and can
 * be made available to business logic via {@link User#getCurrent()} or injection into handler methods.
 * <p>
 * To execute logic with a specific user bound to the current thread context, use {@link #apply(Callable)} or
 * {@link #run(ThrowingRunnable)}.
 *
 * @see UserProvider
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
public interface User extends Principal {

    /**
     * Thread-local reference to the current user. Typically managed by the Fluxzero Runtime and automatically
     * injected for message handling.
     */
    ThreadLocal<User> current = ThreadLocalContext.create();

    /**
     * Returns the user currently associated with the executing thread.
     *
     * @param <U> the expected user subtype
     * @return the current {@code User}, or {@code null} if none is set
     */
    @SuppressWarnings("unchecked")
    static <U extends User> U getCurrent() {
        ApplyReads.noteOther();
        return (U) current.get();
    }

    /**
     * Returns the stable identifier of this user.
     * <p>
     * Every implementation must supply this identity explicitly. There is no fallback to {@link #getName()}; a
     * principal or display name is not an identity contract. Fluxzero uses this value for ID-based user metadata,
     * provider lookups, and diagnostics that identify the acting user. Implementations should return a non-null,
     * stable identifier that their {@link UserProvider} can resolve.
     *
     * @return the stable user identifier
     */
    String id();

    /**
     * Returns this user's principal name, using the explicit identity when no separate name is supplied.
     * Override this method for a distinct principal or display name; identity-dependent behavior still uses
     * {@link #id()}. This one-way default does not infer an identity from a name.
     *
     * @return the principal name
     */
    @Override
    default String getName() {
        return id();
    }

    /**
     * Executes a callable task with this user set as the current thread-local user. Restores the previous user (if any)
     * after execution.
     *
     * @param <T> the type of result returned by the callable
     * @param f   the callable task to run
     * @return the result of the callable
     */
    @SneakyThrows
    default <T> T apply(Callable<T> f) {
        User previousUser = User.getCurrent();
        try {
            User.current.set(this);
            return f.call();
        } finally {
            User.current.set(previousUser);
        }
    }

    /**
     * Executes a runnable task with this user set as the current thread-local user. Restores the previous user (if any)
     * after execution.
     *
     * @param f the task to run
     */
    @SneakyThrows
    default void run(ThrowingRunnable f) {
        apply(() -> {
            f.run();
            return null;
        });
    }

    /**
     * Indicates whether this user has the specified role.
     *
     * @param role a role string such as {@code "admin"} or {@code "viewer"}
     * @return {@code true} if the user has the role, {@code false} otherwise
     */
    boolean hasRole(String role);
}
