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

package io.fluxzero.sdk.scheduling.client;

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.tracking.DefaultTrackingStrategy;
import io.fluxzero.common.tracking.MessageStore;
import io.fluxzero.common.tracking.MessageStoreBatch;
import io.fluxzero.common.tracking.PositionStore;
import io.fluxzero.common.tracking.TrackingStrategy;
import io.fluxzero.sdk.tracking.client.LocalTrackingClient;
import lombok.experimental.Delegate;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;

import static io.fluxzero.common.ObjectUtils.newWorkerPool;

/**
 * A client implementation for managing scheduling operations using an in-memory schedule store.
 * This class extends {@link LocalTrackingClient} and implements the {@link SchedulingClient} interface.
 * It serves as a local, non-distributed scheduling client primarily useful for testing scenarios
 * or where an in-memory schedule store suffices.
 */
public class LocalSchedulingClient extends LocalTrackingClient implements SchedulingClient {

    public LocalSchedulingClient(Duration messageExpiration) {
        super(new InMemoryScheduleStore(messageExpiration), MessageType.SCHEDULE);
    }

    /**
     * Creates a local scheduling client with a configurable look-back for consumers without a stored position.
     *
     * @param messageExpiration  retention duration for local schedules
     * @param initialPositionLag duration subtracted from the current time for a new consumer
     */
    public LocalSchedulingClient(Duration messageExpiration, Duration initialPositionLag) {
        super(new InMemoryScheduleStore(messageExpiration), MessageType.SCHEDULE, null, initialPositionLag);
    }

    public LocalSchedulingClient(Duration messageExpiration, Clock clock) {
        super(new InMemoryScheduleStore(messageExpiration, clock), MessageType.SCHEDULE);
    }

    /**
     * Creates a clock-controlled local scheduling client with a configurable initial look-back.
     *
     * @param messageExpiration  retention duration for local schedules
     * @param clock              clock used by the schedule store
     * @param initialPositionLag duration subtracted from the current time for a new consumer
     */
    public LocalSchedulingClient(Duration messageExpiration, Clock clock, Duration initialPositionLag) {
        super(new InMemoryScheduleStore(messageExpiration, clock), MessageType.SCHEDULE, null, initialPositionLag);
    }

    /**
     * Replaces the schedule clock and wakes waiting readers. If a deadline passes between ticks, the
     * tracker rechecks at increasing intervals for up to one minute from its initial clock reading.
     * With a coarse clock, delivery can lag the first visible tick. For manually advanced time or ticks
     * longer than a minute, call this method on each change or update a {@link DelegatingClock} delegate.
     */
    public void setClock(Clock clock) {
        getMessageStore().setClock(clock);
    }

    @Override
    protected TrackingStrategy createTrackingStrategy(MessageStore store, PositionStore positions, Duration lag) {
        var scheduler = createScheduler(store);
        var schedules = (InMemoryScheduleStore) store;
        return new DefaultTrackingStrategy(store, positions, scheduler, lag) {
            // Keep initialization independent of the store lock. A store callback can itself start a read.
            private final InMemoryScheduleStore.TrackerTimer timer =
                    new InMemoryScheduleStore.TrackerTimer(scheduler, () -> onUpdate(List.of()));

            @Override
            protected MessageStoreBatch scanBatch(int[] segment, Position position, int batchSize, long maxBytes,
                                                  Predicate<? super SerializedMessage> filter,
                                                  boolean includeDocumentTombstones) {
                return schedules.scanForTracker(position.lowestIndexForSegment(segment).orElse(null),
                                                batchSize, maxBytes, filter, timer);
            }
        };
    }

    InMemoryTaskScheduler createScheduler(MessageStore store) {
        return new InMemoryTaskScheduler(
                "tracking-scheduler-%s".formatted(store), newWorkerPool("tracking-worker-%s".formatted(store), 8));
    }

    @Override
    @Delegate
    public InMemoryScheduleStore getMessageStore() {
        return (InMemoryScheduleStore) super.getMessageStore();
    }

    @Override
    public void close() {
        super.close();
    }

}
