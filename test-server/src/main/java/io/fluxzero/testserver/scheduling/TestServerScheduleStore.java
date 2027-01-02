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

package io.fluxzero.testserver.scheduling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.tracking.MessageStoreBatch;
import io.fluxzero.common.tracking.MessageStore;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.scheduling.client.InMemoryScheduleStore;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.IndexUtils;
import lombok.Value;
import lombok.experimental.Delegate;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import static io.fluxzero.sdk.tracking.IndexUtils.indexForCurrentTime;

public class TestServerScheduleStore implements MessageStore, SchedulingClient {
    private final TaskScheduler scheduler;
    @Delegate
    private final InMemoryScheduleStore delegate;
    private volatile Deadline upcomingDeadline;

    public TestServerScheduleStore(InMemoryScheduleStore delegate) {
        this(delegate, new InMemoryTaskScheduler());
    }

    public TestServerScheduleStore(InMemoryScheduleStore delegate, TaskScheduler scheduler) {
        this.delegate = delegate;
        this.scheduler = scheduler;
        getBatch(indexForCurrentTime(), 1).stream().findFirst().map(SerializedMessage::getIndex)
                .ifPresent(this::rescheduleNextDeadline);
    }

    @Override
    public synchronized CompletableFuture<Void> schedule(Guarantee guarantee, SerializedSchedule... schedules) {
        long now = Fluxzero.currentClock().millis();
        try {
            return delegate.schedule(guarantee, schedules);
        } finally {
            Arrays.stream(schedules).mapToLong(SerializedSchedule::getTimestamp).filter(t -> t > now)
                    .map(IndexUtils::indexFromMillis).findFirst().ifPresent(this::rescheduleNextDeadline);
        }
    }

    @Override
    public synchronized CompletableFuture<Void> scheduleBoundToParents(
            Guarantee guarantee, Map<String, Long> parents, SerializedSchedule... schedules) {
        return delegate.scheduleBoundToParents(guarantee, parents, schedules).thenRun(() ->
                Arrays.stream(schedules).mapToLong(SerializedSchedule::getTimestamp)
                        .filter(t -> t > Fluxzero.currentClock().millis())
                        .map(IndexUtils::indexFromMillis).min().ifPresent(this::rescheduleNextDeadline));
    }

    @Override
    public List<SerializedMessage> getBatch(Long minIndex, int maxSize) {
        return getBatch(minIndex, maxSize, false);
    }

    @Override
    public synchronized List<SerializedMessage> getBatch(Long minIndex, int maxSize, boolean inclusive) {
        List<SerializedMessage> unfiltered = delegate.getBatch(
                minIndex == null ? -1L : inclusive ? minIndex : minIndex + 1, maxSize, true, true);
        List<SerializedMessage> filtered = delegate.getBatch(minIndex, maxSize, inclusive);
        unfiltered.stream().filter(m -> !filtered.contains(m)).map(SerializedMessage::getIndex)
                .min(Comparator.naturalOrder()).ifPresent(this::rescheduleNextDeadline);
        return filtered;
    }

    @Override
    public synchronized MessageStoreBatch scanBatch(Long minIndex, int maxSize, boolean inclusive, long maxBytes,
                                                    Predicate<? super SerializedMessage> filter) {
        return MessageStore.super.scanBatch(minIndex, maxSize, inclusive, maxBytes, filter);
    }

    protected void rescheduleNextDeadline(long nextIndex) {
        var nextDeadline = IndexUtils.millisFromIndex(nextIndex);
        if (upcomingDeadline == null || nextDeadline < upcomingDeadline.getTimestamp()) {
            if (upcomingDeadline != null) {
                upcomingDeadline.getScheduleToken().cancel();
            }
            Registration token = scheduler.schedule(nextDeadline, () -> {
                upcomingDeadline = null;
                delegate.notifyMonitors();
            });
            upcomingDeadline = new Deadline(nextDeadline, token);
        }
    }

    @Override
    public synchronized void truncate() {
        if (upcomingDeadline != null) {
            upcomingDeadline.getScheduleToken().cancel();
            upcomingDeadline = null;
        }
        delegate.truncate();
    }

    @Value
    static class Deadline {
        long timestamp;
        Registration scheduleToken;
    }
}
