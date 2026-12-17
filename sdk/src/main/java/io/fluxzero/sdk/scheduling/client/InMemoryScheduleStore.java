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

package io.fluxzero.sdk.scheduling.client;

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.tracking.MessageStoreBatch;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.client.InMemoryMessageStore;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.SCHEDULE;
import static io.fluxzero.sdk.tracking.IndexUtils.indexFromMillis;
import static io.fluxzero.sdk.tracking.IndexUtils.maxIndexFromMillis;
import static io.fluxzero.sdk.tracking.IndexUtils.millisFromIndex;
import static io.fluxzero.sdk.tracking.IndexUtils.timestampFromIndex;

/**
 * An in-memory implementation of a scheduling store that allows the scheduling, retrieval, and management of scheduled
 * messages. It extends `InMemoryMessageStore` to reuse the functionalities for storing and managing messages and
 * implements `SchedulingClient` to support scheduling-specific operations.
 * <p>
 * This implementation provides thread-safe mechanisms for scheduling, retrieving, and cancelling messages. Messages are
 * scheduled to be processed at specific timestamps, with support for expiration and filtering of schedules.
 */
@Slf4j
public class InMemoryScheduleStore extends InMemoryMessageStore implements SchedulingClient {

    private final ConcurrentSkipListMap<Long, String> scheduleIdsByIndex = new ConcurrentSkipListMap<>();
    // Subclasses may mutate the live asList view or schedule again from cancelSchedule.
    private final boolean indexById = getClass() == InMemoryScheduleStore.class;
    // Accessed under the store monitor together with scheduleIdsByIndex. Both maps share the same index keys.
    private Map<String, Long> indicesByScheduleId = new HashMap<>();
    private final AtomicLong minScheduleIndex = new AtomicLong();
    private final DelegatingClock clock = new DelegatingClock();
    private Registration clockChangeRegistration = Registration.noOp();
    private TaskScheduler scheduler;
    private Runnable wakeTrackers;
    private WakeUp wakeUp;

    public InMemoryScheduleStore() {
        super(SCHEDULE);
    }

    public InMemoryScheduleStore(Duration messageExpiration) {
        super(SCHEDULE, messageExpiration);
    }

    public InMemoryScheduleStore(Duration messageExpiration, Clock clock) {
        super(SCHEDULE, messageExpiration);
        if (clock != null) {
            setClock(clock);
        }
    }

    @Override
    public CompletableFuture<Void> append(SerializedMessage... messages) {
        throw new UnsupportedOperationException();
    }

    @SneakyThrows
    @Override
    public synchronized CompletableFuture<Void> schedule(Guarantee guarantee, SerializedSchedule... schedules) {
        List<SerializedSchedule> filtered = new ArrayList<>(schedules.length);
        for (SerializedSchedule schedule : schedules) {
            if (!schedule.isIfAbsent() || !containsSchedule(schedule.getScheduleId())) {
                filtered.add(schedule);
            }
        }
        long now = clock.millis();
        for (SerializedSchedule schedule : filtered) {
            String scheduleId = schedule.getScheduleId();
            if (scheduler == null) {
                cancelSchedule(scheduleId);
            } else {
                // A local replacement is one write. Move the timer only after the whole batch is indexed.
                removeSchedule(scheduleId);
            }

            Long index = schedule.getTimestamp() > now ? indexFromMillis(schedule.getTimestamp())
                    : minScheduleIndex.updateAndGet(i -> Math.max(indexFromMillis(now), i + 1));
            while (scheduleIdsByIndex.putIfAbsent(index, scheduleId) != null) {
                index++;
            }
            if (indexById) {
                indicesByScheduleId.put(scheduleId, index);
            }
            schedule.getMessage().setIndex(index);
        }
        scheduleRemoved();
        return super.append(filtered.stream().map(SerializedSchedule::getMessage).toList());
    }

    @Override
    public synchronized CompletableFuture<Void> cancelSchedule(String scheduleId, Guarantee guarantee) {
        removeSchedule(scheduleId);
        scheduleRemoved();
        return CompletableFuture.completedFuture(null);
    }

    private void removeSchedule(String scheduleId) {
        if (indexById) {
            Long index = indicesByScheduleId.remove(scheduleId);
            if (index != null) {
                scheduleIdsByIndex.remove(index);
            }
        } else {
            scheduleIdsByIndex.values().removeIf(s -> s.equals(scheduleId));
        }
    }

    private boolean containsSchedule(String scheduleId) {
        return indexById ? indicesByScheduleId.containsKey(Objects.requireNonNull(scheduleId))
                : scheduleIdsByIndex.containsValue(scheduleId);
    }

    @Override
    public synchronized SerializedSchedule getSchedule(String scheduleId) {
        Long index = indexById && scheduleId != null ? indicesByScheduleId.get(scheduleId)
                : scheduleIdsByIndex.entrySet().stream().filter(e -> scheduleId.equals(e.getValue()))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
        return index == null ? null : new SerializedSchedule(
                scheduleId, millisFromIndex(index), getMessage(index), false);
    }

    @Override
    public CompletableFuture<Void> append(List<SerializedMessage> messages) {
        throw new UnsupportedOperationException("Use method #schedule instead");
    }

    /**
     * Returns a batch of schedules that are due for delivery.
     * <p>
     * Unlike a regular message store, this schedule store only exposes entries whose deadline has passed and whose
     * schedule id is still active.
     */
    @Override
    public synchronized List<SerializedMessage> getBatch(Long minIndex, int maxSize, boolean inclusive) {
        return getBatch(minIndex, maxSize, inclusive, false);
    }

    /**
     * Returns a batch of schedules from the active schedule index.
     * <p>
     * When {@code includeFuture} is {@code false}, only schedules whose deadline has passed are returned. When it is
     * {@code true}, future schedules are also included. This is used by the test server to discover the next hidden
     * deadline and wake waiting trackers as soon as that deadline expires.
     */
    public synchronized List<SerializedMessage> getBatch(Long minIndex, int maxSize, boolean inclusive,
                                                         boolean includeFuture) {
        if (includeFuture) {
            return scheduleIdsByIndex.tailMap(Optional.ofNullable(minIndex).orElse(-1L), inclusive).keySet().stream()
                    .map(this::getMessage)
                    .limit(maxSize)
                    .toList();
        }
        long maximumIndex = maxIndexFromMillis(clock.millis());
        return scheduleIdsByIndex.tailMap(Optional.ofNullable(minIndex).orElse(-1L), inclusive).keySet().stream()
                .filter(aLong -> aLong <= maximumIndex).map(this::getMessage).limit(maxSize).toList();
    }

    @Override
    public synchronized MessageStoreBatch scanBatch(Long minIndex, int maxSize, boolean inclusive, long maxBytes,
                                                    Predicate<? super SerializedMessage> filter) {
        long now = scanTime();
        long maximumIndex = maxIndexFromMillis(now);
        Iterable<SerializedMessage> messages = () -> new Iterator<>() {
            private final Iterator<Long> indices = scheduleIdsByIndex
                    .tailMap(Optional.ofNullable(minIndex).orElse(-1L), inclusive).keySet().iterator();
            private Long next;

            @Override
            public boolean hasNext() {
                if (next == null && indices.hasNext()) {
                    next = indices.next();
                    if (next > maximumIndex) {
                        // The first hidden entry covers all offsets in its millisecond.
                        wakeAt(next, now);
                    }
                }
                return next != null && next <= maximumIndex;
            }

            @Override
            public SerializedMessage next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                SerializedMessage message = getMessage(next);
                next = null;
                return message;
            }
        };
        return MessageStoreBatch.scan(messages, maxSize, maxBytes, filter);
    }

    synchronized void configureWakeUp(TaskScheduler scheduler, Runnable wakeTrackers) {
        this.scheduler = scheduler;
        this.wakeTrackers = wakeTrackers;
    }

    private long scanTime() {
        long now;
        try {
            now = clock.millis();
        } catch (RuntimeException e) {
            if (scheduler == null) {
                throw e;
            }
            // Each reader gets the same chance to recover. An earlier reader may have cleared the alarm.
            // Only retry the clock read, never the scan, its filter or delivery.
            now = clock.millis();
        }
        // An independent read must not cancel an undelivered signal for other waiting trackers.
        if (wakeUp != null && wakeUp.fired && now != wakeUp.observed) {
            cancelWakeUp();
        }
        return now;
    }

    private void wakeAt(long index, long now) {
        if (scheduler != null && (wakeUp == null || index < wakeUp.index)) {
            cancelWakeUp();
            wakeUp = new WakeUp(index, now, scheduler.clock().millis() - now);
        }
    }

    private void cancelWakeUp() {
        if (wakeUp != null) {
            wakeUp.task.cancel();
            wakeUp = null;
        }
    }

    private void scheduleRemoved() {
        var previous = wakeUp;
        if (previous != null && !scheduleIdsByIndex.containsKey(previous.index)) {
            cancelWakeUp();
            // Reuse the original mapping to wall time. A cancellation must neither read the application
            // clock nor wake a tracker in the middle of a replacement batch.
            Long next = scheduleIdsByIndex.higherKey(previous.index);
            if (next != null && !previous.fired) {
                wakeUp = new WakeUp(next, previous.observed, previous.offset);
            }
        }
    }

    private final class WakeUp {
        private final long index, observed, offset;
        private final Registration task;
        private boolean fired;

        WakeUp(long index, long observed, long offset) {
            this.index = index;
            this.observed = observed;
            this.offset = offset;
            task = scheduler.schedule(millisFromIndex(index) + offset, this::run);
        }

        private void run() {
            synchronized (InMemoryScheduleStore.this) {
                if (wakeUp == this) {
                    // The worker rescan checks the application clock. Never poll a stationary clock.
                    fired = true;
                    wakeTrackers.run();
                }
            }
        }
    }

    public synchronized void setClock(@NonNull Clock clock) {
        clockChangeRegistration.cancel();
        this.clock.setDelegate(clock);
        clockChangeRegistration = clock instanceof DelegatingClock delegatingClock
                ? delegatingClock.onChange(this::clockChanged) : Registration.noOp();
        clockChanged();
    }

    protected synchronized void clockChanged() {
        cancelWakeUp();
        this.minScheduleIndex.set(0L);
        notifyMonitors();
    }

    @Override
    public synchronized void truncate() {
        cancelWakeUp();
        clearSchedules();
        minScheduleIndex.set(0L);
        super.truncate();
    }

    /** Returns only schedules after the current millisecond, regardless of their offset within it. */
    public synchronized List<Schedule> getFutureSchedules(Serializer serializer) {
        return asList(scheduleIdsByIndex.tailMap(maxIndexFromMillis(clock.millis()), false), serializer);
    }

    public synchronized List<Schedule> removeExpiredSchedules(Serializer serializer) {
        var expired = scheduleIdsByIndex.headMap(maxIndexFromMillis(clock.millis()), true);
        List<Schedule> result = asList(expired, serializer);
        clearExpired(expired);
        return result;
    }

    @SuppressWarnings("OptionalGetWithoutIsPresent")
    protected List<Schedule> asList(Map<Long, String> scheduleIdsByIndex, Serializer serializer) {
        return scheduleIdsByIndex.entrySet().stream().map(e -> {
            SerializedMessage m = getMessage(e.getKey());
            DeserializingMessage deserializingMessage =
                    serializer.deserializeMessages(Stream.of(m), SCHEDULE).findFirst().get();
            return new Schedule(deserializingMessage.getPayload(),
                    m.getMetadata(), m.getMessageId(), deserializingMessage.getTimestamp(),
                                e.getValue(), timestampFromIndex(e.getKey()));
        }).toList();
    }

    @Override
    protected void purgeExpiredMessages(Duration messageExpiration) {
        clearExpired(scheduleIdsByIndex.headMap(maxIndexFromMillis(
                clock.millis() - messageExpiration.toMillis()), true));
        super.purgeExpiredMessages(messageExpiration);
    }

    private void clearExpired(NavigableMap<Long, String> expired) {
        if (expired.isEmpty()) {
            return;
        }
        if (indexById && expired.lastKey().equals(scheduleIdsByIndex.lastKey())) {
            clearSchedules();
        } else {
            if (indexById) {
                expired.values().forEach(indicesByScheduleId::remove);
            }
            expired.clear();
        }
        scheduleRemoved();
    }

    private void clearSchedules() {
        scheduleIdsByIndex.clear();
        indicesByScheduleId = new HashMap<>();
    }

    @Override
    public String toString() {
        return "InMemoryScheduleStore";
    }

    @Override
    public synchronized void close() {
        cancelWakeUp();
        scheduler = null;
        wakeTrackers = null;
        clockChangeRegistration.cancel();
        super.close();
    }
}
