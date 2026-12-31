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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.UuidFactory;
import lombok.SneakyThrows;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Callable;

/**
 * Notes what the {@code @Apply} methods that change one Model read while they run. A rebuild repeats those methods, so
 * a change that used more than the message and the previous value of its own Model has to be stored with its outcome.
 *
 * <p>Every read is noted before it is attempted: a method that catches the failure of a read has used that read too.
 * This type is public only so that other packages can report reads; it is not an application extension point.
 */
public final class ApplyReads {
    private static final ThreadLocal<ApplyReads> current = new ThreadLocal<>();

    private volatile String modelId;
    private volatile boolean other;
    private volatile boolean revision;

    /**
     * Notes a read of anything but the value of one Model, if an {@code @Apply} method of a new change is running on
     * this thread.
     */
    public static void noteOther() {
        ApplyReads reads = current.get();
        if (reads != null) { reads.other = true; }
    }

    /** Notes that the revision of a loaded Model was read, next to its value. */
    static void noteRevision() {
        ApplyReads reads = current.get();
        if (reads != null) { reads.revision = true; }
    }

    /** Notes a read of anything but the value of one Model, also from a scan that the given owner's method joins. */
    static void noteOther(CommitAttempt owner) {
        ApplyReads reads = active(owner);
        if (reads != null) { reads.other = true; }
    }

    /** The time of the application for values that the SDK itself creates, which is not a read by the application. */
    public static Instant now() {
        return Fluxzero.getOptionally().map(Fluxzero::clock).orElseGet(Clock::systemUTC).instant();
    }

    /** An ID for values that the SDK itself creates, which is not a read by the application. */
    public static String technicalId() {
        return Fluxzero.getOptionally().map(Fluxzero::identityProvider).orElseGet(UuidFactory::new).nextTechnicalId();
    }

    /** Notes that the value of the given Model was read. */
    static void noteModel(CommitAttempt owner, String modelId) {
        ApplyReads reads = active(owner);
        if (reads != null) {
            if (reads.modelId == null) { reads.modelId = modelId; }
            else if (!reads.modelId.equals(modelId)) { reads.other = true; }
        }
    }

    /** Notes that this loaded Model, if any, was selected. */
    static void noteModel(Entity<?> entity) {
        if (entity != null && current.get() != null) { noteModel(null, entity.id().toString()); }
    }

    private static ApplyReads active(CommitAttempt owner) {
        ApplyReads reads = current.get();
        return reads != null || owner == null ? reads : owner.activeApplyReads;
    }

    /** Runs {@code @Apply} methods of a new change; a rebuild passes {@code null} and notes nothing. */
    @SneakyThrows
    static <T> T note(ApplyReads reads, CommitAttempt owner, Callable<T> applies) {
        if (reads == null) { return applies.call(); }
        ApplyReads previous = current.get();
        // An apply that starts another evaluation depends on whatever that evaluation reads.
        if (previous != null) { previous.other = true; }
        ApplyReads previousOfOwner = owner == null ? null : owner.activeApplyReads;
        current.set(reads);
        if (owner != null) { owner.activeApplyReads = reads; }
        try {
            return applies.call();
        } finally {
            if (owner != null) { owner.activeApplyReads = previousOfOwner; }
            if (previous == null) { current.remove(); } else { current.set(previous); }
        }
    }

    /** Whether the revision of a loaded Model was read. */
    boolean revision() { return revision; }

    /** Whether nothing was read but, possibly, the previous value of the given Model. */
    boolean only(String modelId) {
        return !other && (this.modelId == null || this.modelId.equals(modelId));
    }
}
