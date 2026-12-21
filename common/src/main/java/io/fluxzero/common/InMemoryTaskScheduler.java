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

package io.fluxzero.common;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.ObjectUtils.asRunnable;
import static io.fluxzero.common.ObjectUtils.newPlatformThreadFactory;
import static io.fluxzero.common.TimingUtils.isMissedDeadline;

/**
 * An in-memory implementation of the {@link TaskScheduler} interface, enabling scheduling and execution of tasks in a
 * virtualized time environment. This class is suitable for deterministic testing and scenarios where precise control
 * over task execution is required.
 * <p>
 * This scheduler uses a {@link ScheduledExecutorService} to periodically check for and execute tasks that have passed
 * their deadlines. Tasks can be submitted for immediate execution or scheduled for execution at a specified time.
 * <p>
 * The scheduler also allows for asynchronous task execution using a provided {@link ExecutorService} or a default
 * direct executor if one is not provided.
 */
@Slf4j
public class InMemoryTaskScheduler implements TaskScheduler {
    // Dispatch every expired task before waiting for work triggered by explicit clock advancement.
    private final ScopedValue<List<CompletableFuture<?>>> completions = ScopedValue.newInstance();

    void awaitDuringClockAdvance(CompletableFuture<?> task) {
        if (completions.isBound()) {
            completions.get().add(task);
        }
    }

    public static int defaultDelay = 100;
    public static Clock defaultclock = Clock.systemUTC();
    public static String defaultThreadName = "InMemoryTaskScheduler";

    private final ScheduledExecutorService executorService;
    private final ExecutorService workerPool;
    private final Clock clock;
    private final Registration clockChangeRegistration;
    private final Set<Task> tasks = ConcurrentHashMap.newKeySet();

    public InMemoryTaskScheduler() {
        this(defaultclock);
    }

    public InMemoryTaskScheduler(Clock clock) {
        this(defaultDelay, clock);
    }

    public InMemoryTaskScheduler(String threadName) {
        this(threadName, defaultclock);
    }

    public InMemoryTaskScheduler(String threadName, Clock clock) {
        this(defaultDelay, threadName, clock);
    }

    public InMemoryTaskScheduler(ExecutorService workerPool) {
        this(defaultThreadName, workerPool);
    }

    public InMemoryTaskScheduler(String threadName, ExecutorService workerPool) {
        this(threadName, defaultclock, workerPool);
    }

    public InMemoryTaskScheduler(String threadName, Clock clock, ExecutorService workerPool) {
        this(defaultDelay, threadName, clock, workerPool);
    }

    public InMemoryTaskScheduler(int delay) {
        this(delay, defaultclock);
    }

    public InMemoryTaskScheduler(int delay, Clock clock) {
        this(delay, defaultThreadName, clock);
    }

    public InMemoryTaskScheduler(int delay, String threadName) {
        this(delay, threadName, defaultclock);
    }

    public InMemoryTaskScheduler(int delay, String threadName, Clock clock) {
        this(delay, threadName, clock, DirectExecutorService.newInstance());
    }

    public InMemoryTaskScheduler(int delay, String threadName, Clock clock, ExecutorService workerPool) {
        this(delay, threadName, clock, workerPool, true);
    }

    public InMemoryTaskScheduler(String threadName, Clock clock, ExecutorService workerPool, boolean pollingEnabled) {
        this(defaultDelay, threadName, clock, workerPool, pollingEnabled);
    }

    public InMemoryTaskScheduler(int delay, String threadName, Clock clock, ExecutorService workerPool,
                                 boolean pollingEnabled) {
        this.executorService = pollingEnabled
                ? Executors.newSingleThreadScheduledExecutor(newPlatformThreadFactory(threadName))
                : null;
        this.workerPool = workerPool;
        this.clock = clock;
        this.clockChangeRegistration = clock instanceof DelegatingClock delegatingClock
                ? delegatingClock.onChange(this::clockChanged) : Registration.noOp();
        if (pollingEnabled) {
            executorService.scheduleWithFixedDelay(this::submitExpiredTasks, delay, delay, TimeUnit.MILLISECONDS);
        }
    }

    private void clockChanged() {
        // Only an explicit clock change waits for asynchronous work triggered by this tick.
        // A subclass can supply its own expired tasks via executeExpiredTasksOnce.
        if (getClass() == InMemoryTaskScheduler.class && tasks.isEmpty()) {
            return;
        }
        var pending = new ArrayList<CompletableFuture<?>>();
        ScopedValue.where(completions, pending).run(this::executeExpiredTasks);
        pending.forEach(CompletableFuture::join);
    }

    @Override
    public void executeExpiredTasks() {
        while (executeExpiredTasksOnce()) {
        }
    }

    protected boolean executeExpiredTasksOnce() {
        AtomicBoolean executedTask = new AtomicBoolean();
        tasks.forEach(task -> {
            if (isMissedDeadline(clock(), task.deadline) && tasks.remove(task)) {
                executedTask.set(true);
                tryRunTask(task);
            }
        });
        return executedTask.get();
    }

    /**
     * Returns the currently scheduled deadlines in chronological order.
     */
    public List<Instant> getScheduledDeadlines() {
        return tasks.stream().map(task -> Instant.ofEpochMilli(task.deadline)).sorted(Comparator.naturalOrder())
                .toList();
    }

    /**
     * Removes tasks whose deadlines have passed and submits them to the configured worker pool.
     * Execution and completion depend on that executor; the default direct executor runs tasks inline.
     */
    public void submitExpiredTasks() {
        tasks.forEach(task -> {
            if (isMissedDeadline(clock(), task.deadline) && tasks.remove(task)) {
                workerPool.submit(() -> tryRunTask(task));
            }
        });
    }

    protected void tryRunTask(Task task) {
        try {
            task.runnable.run();
        } catch (Throwable e) {
            log.error("Failed to execute scheduled task", e);
        }
    }

    @Override
    public void submit(ThrowingRunnable task) {
        workerPool.submit(asRunnable(task));
    }

    @Override
    public Registration schedule(long deadline, ThrowingRunnable task) {
        Task schedulerTask = new Task(task, deadline);
        tasks.add(schedulerTask);
        return () -> tasks.remove(schedulerTask);
    }

    @Override
    public Clock clock() {
        return clock;
    }

    @Override
    @SneakyThrows
    public void shutdown() {
        clockChangeRegistration.cancel();
        if (executorService != null) {
            executorService.shutdownNow();
        }
        workerPool.shutdown();
        if (!workerPool.awaitTermination(5, TimeUnit.SECONDS)) {
            log.warn("Failed to shutdown worker pool before finishing all tasks");
        }
    }

    protected static class Task {
        private final ThrowingRunnable runnable;
        private final long deadline;

        public Task(ThrowingRunnable runnable, long deadline) {
            this.runnable = runnable;
            this.deadline = deadline;
        }
    }
}
