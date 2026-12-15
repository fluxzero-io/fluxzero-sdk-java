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

package io.fluxzero.sdk.scheduling;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/**
 * Declares one desired, one-shot deadline on a Model. A pure instance method returns {@link
 * Schedule}, a payload when annotation timing is configured, or null to cancel. Parameters may be
 * typed Model ancestors or Graph views. Cron selects the next match without enabling periodic
 * execution. Both sides of a change use the same reference clock; unchanged declarations retain
 * their recorded original time. Once that time has arrived, changed timing, payload, application
 * metadata or schedule ID cannot recreate the deadline. Return null and later a payload to start
 * a new cycle. Runtime rechecks the original time at transaction acceptance in scheduler milliseconds;
 * an expired replacement rebuilds deadline effects and Model metadata without reexecuting applies or handlers.
 * External cancellation is neither queried nor recorded by deadline planning. Both evaluations use current
 * configuration, so a property change alone does not reconcile an existing deadline.
 *
 * <p>Comparison includes time, payload, application metadata and explicitly supplied schedule IDs.
 * Generated IDs, message timestamps and reserved metadata (keys starting with {@code $}) are ignored.
 * The SDK retains category metadata under {@code $fluxzero.deadline.*} in existing Model storage;
 * {@link io.fluxzero.sdk.modeling.Graph#deadlines()} exposes it for the exact revision. These values
 * describe planned work, not successful execution. Reads and replay never schedule work. Commands
 * execute as the configured system user. Concrete scheduler changes share the Model commit.
 * All writers of the Model or its injected context must run the same declarations. Stateful
 * handlers are not supported.
 */
@Retention(RUNTIME)
@Target(METHOD)
public @interface Deadline {
    /** A property-resolvable cron value that disables the declaration. */
    String DISABLED = Periodic.DISABLED;

    /**
     * Cron expression selecting the next deadline, with the same syntax and property substitution
     * as {@link Periodic}. For example {@code "${reminder.cron}"}. {@link #DISABLED} disables
     * scheduling. Takes precedence over delay. A returned {@link Schedule} supplies its own time.
     */
    String cron() default "";

    /** Time zone for cron evaluation. */
    String timeZone() default "UTC";

    /**
     * Delay from the change that creates or changes the payload. Required for plain payloads
     * without cron. The SDK adds the full delay, including microseconds or nanoseconds, to the
     * reference time before rounding the deadline up to a whole millisecond.
     */
    long delay() default -1;

    /** Unit of {@link #delay()}. */
    TimeUnit timeUnit() default TimeUnit.MILLISECONDS;

    /**
     * Stable category within the Model. Declare distinct names when a Model has multiple deadlines: two deadlines
     * of one Model with the same category, including two that leave it out, are rejected at compile time by
     * {@link DeadlineProcessor} and otherwise when the Model is first used. The category identifies the stored deadline
     * and its derived schedule ID, so renaming it changes that identity.
     */
    String value() default "default";

    /**
     * Whether the payload is dispatched as a command. False selects ordinary HandleSchedule
     * handling.
     */
    boolean command() default true;

    /** Cancels the last committed schedule on logical Model deletion, including cascades. */
    boolean cancelOnDeletion() default true;
}
