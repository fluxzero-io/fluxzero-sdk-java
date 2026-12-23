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
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method or constructor as a handler for command messages ({@link MessageType#COMMAND}).
 * <p>
 * Command handlers typically represent intent to perform an action or change state. They often return a result,
 * which is published to the result log unless marked {@code passive}.
 * </p>
 *
 * <p>
 * This annotation is a concrete specialization of {@link HandleMessage} for commands.
 * </p>
 *
 * A registered, non-passive tracked handler reserves its declared command types against automatic Model handling
 * in the same application and effective namespace. Reservation lasts until cancellation, including when a
 * {@code @Stateful} handler has no matching instance or the consumer's type filter excludes the command.
 * A passive handler does not reserve commands.
 *
 * @see HandleMessage
 * @see MessageType#COMMAND
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
@HandleMessage(MessageType.COMMAND)
public @interface HandleCommand {
    /**
     * Determines how the handler responds when referenced protected data is no longer available.
     */
    MissingProtectedDataPolicy onMissingProtectedData() default MissingProtectedDataPolicy.DEFAULT;

    /**
     * If {@code true}, disables this handler during discovery.
     */
    boolean disabled() default false;

    /**
     * If {@code true}, this handler is considered passive and will not emit a result message.
     * Useful when the handler is for side effects only.
     */
    boolean passive() default false;

    /**
     * If {@code true}, indexed request messages whose effective timeout has already expired may be skipped before this
     * handler is invoked.
     * <p>
     * Defaults to {@code false} so a sender-side timeout does not change command execution semantics. Enable this only
     * for commands that are safe to drop when they are stale.
     */
    boolean skipExpiredRequests() default false;

    /**
     * Restricts which payload types this handler may be invoked for.
     */
    Class<?>[] allowedClasses() default {};
}
