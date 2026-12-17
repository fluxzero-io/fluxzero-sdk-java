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
import io.fluxzero.common.api.scheduling.ScheduleAutoCancelled;
import io.fluxzero.sdk.persisting.eventsourcing.client.InMemoryEventStore;
import io.fluxzero.common.tracking.MessageStoreBatch;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.client.InMemoryMessageStore;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Consumer;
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
    // Subclasses can mutate the live view passed to asList. Only track their Model-owned schedules.
    private final boolean indexById = getClass() == InMemoryScheduleStore.class;
    // Accessed under the store monitor together with scheduleIdsByIndex. Both maps share the same index keys.
    private Map<String, Long> indicesByScheduleId = new HashMap<>();
    private final AtomicLong minScheduleIndex = new AtomicLong();
    private final DelegatingClock clock = new DelegatingClock();
    private Registration clockChangeRegistration = Registration.noOp();
    private boolean closed;
    private WakeUp wakeUp;
    private InMemoryEventStore modelStore;
    private Consumer<ScheduleAutoCancelled> cancellationMetrics = ignored -> {};
    private final Map<String, Map<String, Long>> ownedSchedules = new HashMap<>();
    private final Map<String, Set<String>> schedulesByParent = new HashMap<>();

    /** Links scheduling to the namespace's committed Model store and payload-free metrics sink. */
    public void configureParents(InMemoryEventStore modelStore, Consumer<ScheduleAutoCancelled> metrics) {
        this.modelStore = modelStore;
        this.cancellationMetrics = metrics;
        modelStore.setScheduleDeletionMonitor(this::cancelDeletedParents);
        modelStore.setModelScheduleWriter(updates -> {
            List<SerializedMessage> messages = new ArrayList<>();
            synchronized (this) {
                updates.stream().map(io.fluxzero.common.api.modeling.ModelDeadlineUpdate::previousScheduleId)
                        .filter(java.util.Objects::nonNull).forEach(id -> cancelSchedule(id, Guarantee.STORED).join());
                for (var update : updates) {
                    if (update.schedule() != null) {
                        Map<String, Long> parents = update.cancelOnDeletion()
                                ? modelStore.bindScheduleParents(List.of(update.modelId())) : Map.of();
                        messages.addAll(storeSchedules(parents, new ArrayList<>(), update.schedule()));
                    }
                }
            }
            return () -> notifyMonitors(messages);
        }, clock::millis);
    }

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

    @Override
    public CompletableFuture<Void> schedule(Guarantee guarantee, SerializedSchedule... schedules) {
        return scheduleBound(Map.of(), schedules);
    }

    @Override
    public CompletableFuture<Map<String, Long>> bindScheduleParents(List<String> parentIds) {
        if (modelStore == null) {
            return SchedulingClient.super.bindScheduleParents(parentIds);
        }
        try {
            return CompletableFuture.completedFuture(modelStore.bindScheduleParents(parentIds));
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public CompletableFuture<Void> scheduleBoundToParents(Guarantee guarantee, Map<String, Long> parents,
                                                          SerializedSchedule... schedules) {
        if (modelStore == null || parents.isEmpty()) {
            return SchedulingClient.super.scheduleBoundToParents(guarantee, parents, schedules);
        }
        return scheduleBound(Map.copyOf(parents), schedules);
    }

    private CompletableFuture<Void> scheduleBound(Map<String, Long> parents, SerializedSchedule... schedules) {
        List<ScheduleAutoCancelled> cancellations = new ArrayList<>();
        try {
            return doScheduleBound(parents, cancellations, schedules);
        } finally {
            publishCancellations(cancellations);
        }
    }

    private CompletableFuture<Void> doScheduleBound(Map<String, Long> parents,
                                                     List<ScheduleAutoCancelled> cancellations,
                                                     SerializedSchedule... schedules) {
        synchronized (monitorNotificationLock()) {
            List<SerializedMessage> storedMessages = null;
            try {
                synchronized (this) {
                    storedMessages = storeSchedules(parents, cancellations, schedules);
                }
                return CompletableFuture.completedFuture(null);
            } finally {
                if (storedMessages != null) {
                    notifyMonitors(storedMessages);
                }
            }
        }
    }

    private List<SerializedMessage> storeSchedules(Map<String, Long> parents,
                                                 List<ScheduleAutoCancelled> cancellations,
                                                 SerializedSchedule... schedules) {
        if (!parents.isEmpty() && !modelStore.validScheduleParentBindings(parents)) {
            throw new IllegalStateException("Schedule parent lifetime has changed; the schedule was not accepted");
        }
        List<SerializedSchedule> filtered = new ArrayList<>(schedules.length);
        for (SerializedSchedule schedule : schedules) {
            if (!schedule.isIfAbsent() || !containsSchedule(schedule.getScheduleId())) {
                filtered.add(schedule);
            }
        }
        long now = clock.millis();
        for (SerializedSchedule schedule : filtered) {
            String scheduleId = schedule.getScheduleId();
            removeSchedule(scheduleId);

            Long index = schedule.getTimestamp() > now ? indexFromMillis(schedule.getTimestamp())
                    : minScheduleIndex.updateAndGet(i -> Math.max(indexFromMillis(now), i + 1));
            while (scheduleIdsByIndex.putIfAbsent(index, scheduleId) != null) {
                index++;
            }
            if (indexById || !parents.isEmpty()) {
                indicesByScheduleId.put(scheduleId, index);
            }
            schedule.getMessage().setIndex(index);
            // An overridden setter can cancel or move the schedule before ownership is registered.
            if (!parents.isEmpty() && index.equals(indicesByScheduleId.get(scheduleId))) {
                ownedSchedules.put(scheduleId, parents);
                parents.keySet().forEach(id -> schedulesByParent.computeIfAbsent(id, ignored -> new HashSet<>())
                        .add(scheduleId));
            }
        }
        scheduleRemoved();
        List<SerializedMessage> storedMessages = filtered.stream().map(SerializedSchedule::getMessage).toList();
        appendMessages(storedMessages);
        if (!parents.isEmpty()) {
            // Deletion may have completed and its notification drained between binding and insertion.
            parents.keySet().forEach(id -> cancelStaleParent(id, modelStore.scheduleParentEpoch(id), cancellations));
        }
        return storedMessages;
    }

    @Override
    public synchronized CompletableFuture<Void> cancelSchedule(String scheduleId, Guarantee guarantee) {
        removeSchedule(scheduleId);
        scheduleRemoved();
        return CompletableFuture.completedFuture(null);
    }

    private void removeSchedule(String scheduleId) {
        Long index = forgetSchedule(scheduleId);
        if (!indexById) {
            scheduleIdsByIndex.values().removeIf(s -> s.equals(scheduleId));
        } else if (index != null) {
            scheduleIdsByIndex.remove(index);
        }
    }

    private Long forgetSchedule(String scheduleId) {
        Long index = indicesByScheduleId.remove(scheduleId);
        if (index == null) {
            return null;
        }
        var parents = ownedSchedules.remove(scheduleId);
        if (parents != null) {
            parents.keySet().forEach(parent -> {
                var schedules = schedulesByParent.get(parent);
                schedules.remove(scheduleId);
                if (schedules.isEmpty()) {
                    schedulesByParent.remove(parent);
                }
            });
        }
        return index;
    }

    private void cancelDeletedParents(Map<String, Long> parents) {
        List<ScheduleAutoCancelled> cancellations = new ArrayList<>();
        synchronized (this) {
            parents.forEach((id, epoch) -> cancelStaleParent(id, epoch, cancellations));
        }
        publishCancellations(cancellations);
    }

    private void cancelStaleParent(String parent, long epoch, List<ScheduleAutoCancelled> cancellations) {
        for (String id : List.copyOf(schedulesByParent.getOrDefault(parent, Set.of()))) {
            if (ownedSchedules.get(id).get(parent) < epoch) {
                long index = indicesByScheduleId.get(id);
                var message = getMessage(index);
                scheduleIdsByIndex.remove(index);
                forgetSchedule(id);
                scheduleRemoved();
                if (message != null) {
                    cancellations.add(new ScheduleAutoCancelled(id, message.getMessageId(), millisFromIndex(index)));
                }
            }
        }
    }

    private void publishCancellations(List<ScheduleAutoCancelled> cancellations) {
        cancellations.forEach(metric -> {
            try {
                cancellationMetrics.accept(metric);
            } catch (Exception e) {
                log.warn("Failed to publish schedule auto-cancellation metric", e);
            }
        });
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
        return scan(minIndex, maxSize, inclusive, maxBytes, filter, clock.millis(), null);
    }

    record TrackerTimer(TaskScheduler scheduler, Runnable signal) {}

    synchronized MessageStoreBatch scanForTracker(Long minIndex, int maxSize, long maxBytes,
                                                  Predicate<? super SerializedMessage> filter, TrackerTimer timer) {
        long now;
        try {
            now = clock.millis();
        } catch (RuntimeException e) {
            // A transient clock failure must not strand a waiting reader. Never retry a filter or a direct read.
            now = clock.millis();
        }
        if (wakeUp != null && wakeUp.fired && now != wakeUp.observed) {
            cancelWakeUp();
        }
        return scan(minIndex, maxSize, false, maxBytes, filter, now, timer);
    }

    private MessageStoreBatch scan(Long minIndex, int maxSize, boolean inclusive, long maxBytes,
                                   Predicate<? super SerializedMessage> filter, long now, TrackerTimer timer) {
        Iterable<SerializedMessage> messages = () -> new Iterator<>() {
            private final Iterator<Long> indices = scheduleIdsByIndex
                    .tailMap(Optional.ofNullable(minIndex).orElse(-1L), inclusive).keySet().iterator();
            private Long next;

            @Override
            public boolean hasNext() {
                long maximumIndex = maxIndexFromMillis(now);
                if (next == null && indices.hasNext()) {
                    next = indices.next();
                    if (next > maximumIndex && timer != null) {
                        // The first hidden entry covers all offsets in its millisecond.
                        wakeAt(next, now, timer);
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

    private void wakeAt(long index, long now, TrackerTimer timer) {
        if (closed) {
            return;
        }
        if (wakeUp == null || index < wakeUp.index) {
            cancelWakeUp();
            wakeUp = new WakeUp(index, now, timer.scheduler().clock().millis() - now, timer);
        } else if (wakeUp.fired) {
            wakeUp.checkNextTick();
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
                wakeUp = new WakeUp(next, previous.observed, previous.offset, previous.timer);
            }
        }
    }

    private final class WakeUp {
        private static final long MAX_TICK_MILLIS = 60_000;
        private final long index, observed, offset;
        private final TrackerTimer timer;
        private long delay;
        private Registration task;
        private boolean fired;

        WakeUp(long index, long observed, long offset, TrackerTimer timer) {
            this.index = index;
            this.observed = observed;
            this.offset = offset;
            this.timer = timer;
            schedule(millisFromIndex(index) - observed);
        }

        private void schedule(long delay) {
            this.delay = delay;
            fired = false;
            task = timer.scheduler().schedule(observed + offset + delay, this::run);
        }

        private void checkNextTick() {
            // A paused clock and a coarse tick look alike. Advance from the check that actually fired:
            // sampling wall time again could skip a tick that occurred just after the application clock read.
            if (delay < MAX_TICK_MILLIS) {
                schedule(delay < 1_000 ? 1_000 : Math.min(2 * delay, MAX_TICK_MILLIS));
            }
        }

        private void run() {
            synchronized (InMemoryScheduleStore.this) {
                if (wakeUp == this) {
                    // Only trackers rescan. Store monitors must not see a second dispatch.
                    fired = true;
                    timer.signal().run();
                }
            }
        }
    }

    /**
     * Replaces the scheduling clock, refreshes clock-change monitoring, resets the minimum schedule index, and
     * notifies monitors.
     */
    public void setClock(@NonNull Clock clock) {
        synchronized (monitorNotificationLock()) {
            synchronized (this) {
                clockChangeRegistration.cancel();
                this.clock.setDelegate(clock);
                clockChangeRegistration = clock instanceof DelegatingClock delegatingClock
                        ? delegatingClock.onChange(this::clockChanged) : Registration.noOp();
                cancelWakeUp();
                this.minScheduleIndex.set(0L);
            }
            notifyMonitors();
        }
    }

    protected void clockChanged() {
        synchronized (monitorNotificationLock()) {
            synchronized (this) {
                cancelWakeUp();
                this.minScheduleIndex.set(0L);
            }
            notifyMonitors();
        }
    }

    @Override
    public void truncate() {
        synchronized (monitorNotificationLock()) {
            synchronized (this) {
                cancelWakeUp();
                clearSchedules();
                minScheduleIndex.set(0L);
                truncateMessages();
            }
            notifyMonitors();
        }
    }

    /**
     * Returns only schedules after the current millisecond, regardless of their offset within it.
     */
    public synchronized List<Schedule> getFutureSchedules(Serializer serializer) {
        return asList(scheduleIdsByIndex.tailMap(maxIndexFromMillis(clock.millis()), false), serializer);
    }

    /**
     * Removes schedules due by the current clock time, clears their ownership records, and returns their
     * deserialized values.
     */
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
        synchronized (this) {
            clearExpired(scheduleIdsByIndex.headMap(maxIndexFromMillis(
                    clock.millis() - messageExpiration.toMillis()), true));
        }
        super.purgeExpiredMessages(messageExpiration);
    }

    private void clearExpired(NavigableMap<Long, String> expired) {
        if (expired.isEmpty()) {
            return;
        }
        if (indexById && expired.lastKey().equals(scheduleIdsByIndex.lastKey())) {
            clearSchedules();
        } else {
            expired.values().forEach(this::forgetSchedule);
            expired.clear();
        }
        scheduleRemoved();
    }

    private void clearSchedules() {
        scheduleIdsByIndex.clear();
        indicesByScheduleId = new HashMap<>();
        ownedSchedules.clear();
        schedulesByParent.clear();
    }

    @Override
    public String toString() {
        return "InMemoryScheduleStore";
    }

    @Override
    public void close() {
        synchronized (monitorNotificationLock()) {
            synchronized (this) {
                cancelWakeUp();
                closed = true;
                clockChangeRegistration.cancel();
                super.close();
            }
        }
    }
}
