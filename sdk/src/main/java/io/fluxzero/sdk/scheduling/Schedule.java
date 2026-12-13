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

package io.fluxzero.sdk.scheduling;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.ToString;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static io.fluxzero.sdk.Fluxzero.currentTime;

/**
 * Represents a scheduled message to be delivered at a specific future time.
 * <p>
 * {@code Schedule} extends {@link Message} with a {@code scheduleId} and a {@code deadline} indicating when
 * the message should be delivered.
 * </p>
 *
 * <p>
 * A deadline is stored at the first whole millisecond at or after the requested instant. This keeps
 * a one-shot reminder from being consumed before a precise time check passes. Deadlines outside the
 * scheduler index range are rejected with {@link IllegalArgumentException}.
 * </p>
 *
 * <p>
 * It supports transformation and enrichment just like a regular {@link Message}, and includes convenience
 * methods for rescheduling.
 * </p>
 *
 * <h2>Typical Usage</h2>
 * <pre>{@code
 * Fluxzero.schedule(new Reminder("water the plants"), Duration.ofHours(1));
 * }</pre>
 *
 * @see Message
 */
@Value
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class Schedule extends Message {

    /**
     * Metadata key for the schedule identifier.
     */
    public static String scheduleIdMetadataKey = "$scheduleId";

    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final Instant BEFORE_FIRST_DEADLINE = IndexUtils.timestampFromIndex(Long.MIN_VALUE).minusMillis(1);
    private static final Instant LAST_DEADLINE = IndexUtils.timestampFromIndex(Long.MAX_VALUE);

    private static Instant roundUpToMillisecond(Instant deadline) {
        // Check before rounding so neither Instant arithmetic nor the scheduler index can wrap.
        if (!deadline.isAfter(BEFORE_FIRST_DEADLINE) || deadline.isAfter(LAST_DEADLINE)) {
            throw new IllegalArgumentException("Deadline outside the scheduler index range: " + deadline);
        }
        int remainder = deadline.getNano() % NANOS_PER_MILLI;
        return remainder == 0 ? deadline : deadline.plusNanos(NANOS_PER_MILLI - remainder);
    }

    /**
     * Metadata key that marks a schedule in the schedule log as the record of a schedule that a
     * {@link io.fluxzero.sdk.tracking.handling.LocalHandler#logMessage() logging} local handler already handled. A
     * handler that receives such a record does not schedule a {@link Periodic} payload again; the application that
     * handled the schedule locally does that.
     */
    public static String loggedLocallyMetadataKey = "$loggedLocally";

    @NonNull String scheduleId;

    @NonNull Instant deadline;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    boolean generatedScheduleId;

    /**
     * Resolves a Model deadline declaration at a common reference time. Null remains null; a Schedule keeps its
     * own time. Plain payloads (including Message envelopes) use the annotation's cron or delay. A disabled cron
     * returns null. This factory only constructs a value and never stores or dispatches it.
     *
     * @param value the declaration result
     * @param declaration annotation supplying one-shot timing
     * @param referenceTime reference shared by before/after evaluation
     * @return the desired schedule, or null when inactive
     */
    public static Schedule forDeadline(Object value, Deadline declaration, Instant referenceTime) {
        if (value == null) {
            return null;
        }
        if (value instanceof Schedule schedule) {
            return schedule;
        }
        Instant deadline;
        if (declaration.cron().isBlank()) {
            long delay = declaration.delay();
            if (delay < 0) {
                throw new IllegalArgumentException("A payload-returning @Deadline requires cron or a nonnegative delay");
            }
            var unit = declaration.timeUnit();
            deadline = switch (unit) {
                case NANOSECONDS, MICROSECONDS -> referenceTime.plus(delay, unit.toChronoUnit());
                default -> referenceTime.plusMillis(unit.toMillis(delay));
            };
        } else {
            deadline = PeriodicSchedulingDefaults.nextCronDeadline(
                    declaration.cron(), declaration.timeZone(), referenceTime);
        }
        if (deadline == null) {
            return null;
        }
        return value instanceof Message message
                ? new Schedule(message.getPayload(), deadline).withMetadata(message.getMetadata())
                : new Schedule(value, deadline);
    }

    /**
     * Returns a schedule owned by the current committed lifetime of each supplied Model parent.
     * Deletion of any parent asynchronously cancels it, including cascades. Parents must already exist
     * in the schedule's namespace. Typed IDs use their Model's identity mapping; strings are canonical IDs.
     * Nulls are ignored. An empty argument list explicitly disables payload {@code @Parent} declarations.
     * This explicit selection replaces (does not supplement) ownership inferred from the payload.
     * Already delivered messages cannot be recalled, so execution guards remain necessary.
     *
     * @param parentIds owning Model identities
     * @return a copy with explicit ownership metadata
     */
    public Schedule withParents(Object... parentIds) {
        return withMetadata(getMetadata().without(ScheduleParents.BINDINGS_KEY).without(ScheduleParents.NAMESPACE_KEY)
                                    .with(ScheduleParents.METADATA_KEY, ScheduleParents.explicit(parentIds)));
    }

    /**
     * Creates a new schedule using the current identity provider for the {@code scheduleId} and a future deadline.
     *
     * @param payload  the message payload
     * @param deadline the delivery deadline
     */
    public Schedule(Object payload, Instant deadline) {
        this(payload, Fluxzero.currentIdentityProvider().nextTechnicalId(), deadline, true);
    }

    private Schedule(Object payload, String scheduleId, Instant deadline, boolean generatedScheduleId) {
        super(payload, Metadata.empty());
        this.scheduleId = scheduleId;
        this.deadline = roundUpToMillisecond(deadline);
        this.generatedScheduleId = generatedScheduleId;
    }

    /**
     * Creates a new scheduled message with a given {@code scheduleId}.
     *
     * @param payload    the payload
     * @param scheduleId the unique schedule identifier
     * @param deadline   the delivery deadline
     */
    public Schedule(Object payload, String scheduleId, Instant deadline) {
        this(payload, Metadata.empty(), scheduleId, deadline);
    }

    /**
     * Full constructor specifying payload, metadata, scheduleId, and deadline.
     */
    public Schedule(Object payload, Metadata metadata, String scheduleId, Instant deadline) {
        super(payload, metadata);
        this.generatedScheduleId = false;
        this.scheduleId = scheduleId;
        this.deadline = roundUpToMillisecond(deadline);
    }

    /**
     * Full constructor including message ID and timestamp.
     */
    @ConstructorProperties({"payload", "metadata", "messageId", "timestamp", "scheduleId", "deadline"})
    public Schedule(Object payload, Metadata metadata, String messageId, Instant timestamp,
                    String scheduleId, Instant deadline) {
        this(payload, metadata, messageId, timestamp, scheduleId, deadline, false);
    }

    private Schedule(Object payload, Metadata metadata, String messageId, Instant timestamp,
                     String scheduleId, Instant deadline, boolean generatedScheduleId) {
        super(payload, metadata, messageId, timestamp);
        this.scheduleId = scheduleId;
        this.deadline = roundUpToMillisecond(deadline);
        this.generatedScheduleId = generatedScheduleId;
    }

    /** Whether the schedule identity was selected explicitly, rather than generated by a convenience constructor. */
    @java.beans.Transient
    public boolean hasExplicitScheduleId() { return !generatedScheduleId; }

    /**
     * Returns a new instance with the given payload.
     */
    @Override
    public Schedule withPayload(Object payload) {
        if (payload == getPayload()) {
            return this;
        }
        return new Schedule(payload, getMetadata(), getMessageId(), getTimestamp(), scheduleId, deadline, generatedScheduleId);
    }

    /**
     * Returns a new instance with the given metadata.
     */
    @Override
    public Schedule withMetadata(Metadata metadata) {
        return new Schedule(getPayload(), metadata, getMessageId(), getTimestamp(), scheduleId, deadline, generatedScheduleId);
    }

    /**
     * Returns a new instance with the given message ID.
     */
    @Override
    public Schedule withMessageId(String messageId) {
        return new Schedule(getPayload(), getMetadata(), messageId, getTimestamp(), scheduleId, deadline, generatedScheduleId);
    }

    /**
     * Returns a new instance with the given timestamp.
     */
    @Override
    public Schedule withTimestamp(Instant timestamp) {
        return new Schedule(getPayload(), getMetadata(), getMessageId(), timestamp, scheduleId, deadline, generatedScheduleId);
    }

    /**
     * Returns a new schedule with additional metadata.
     */
    @Override
    public Schedule addMetadata(Metadata metadata) {
        return (Schedule) super.addMetadata(metadata);
    }

    /**
     * Returns a new schedule with a single metadata entry added.
     */
    @Override
    public Schedule addMetadata(String key, Object value) {
        return (Schedule) super.addMetadata(key, value);
    }

    /**
     * Returns a new schedule with multiple metadata entries added.
     */
    @Override
    public Schedule addMetadata(Object... keyValues) {
        return (Schedule) super.addMetadata(keyValues);
    }

    /**
     * Returns a new schedule with all values from the given metadata map added.
     */
    @Override
    public Schedule addMetadata(Map<String, ?> values) {
        return (Schedule) super.addMetadata(values);
    }

    /**
     * Returns a new schedule with a {@link User} added to the metadata using the configured {@link UserProvider}.
     */
    @Override
    public Schedule addUser(User user) {
        return (Schedule) super.addUser(user);
    }

    /**
     * Returns a new {@code Schedule} with the same {@code scheduleId} and a new deadline offset by the given duration.
     *
     * <p>The offset starts at the stored millisecond. The resulting deadline rounds up to a whole millisecond.
     *
     * @param duration duration to shift the schedule forward
     * @return rescheduled instance
     */
    public Schedule reschedule(Duration duration) {
        return new Schedule(getPayload(), getMetadata(), Fluxzero.currentIdentityProvider().nextTechnicalId(), currentTime(),
                            scheduleId, deadline.plus(duration), generatedScheduleId);
    }

    /**
     * Unique identifier for this scheduled message. Used to replace, cancel, or retrieve the schedule.
     */
    public @NonNull String getScheduleId() {
        return scheduleId;
    }

    /**
     * The effective delivery time, rounded up to a whole millisecond.
     */
    public @NonNull Instant getDeadline() {
        return deadline;
    }
}
