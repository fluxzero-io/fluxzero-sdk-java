package io.fluxzero.common;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InMemoryTaskSchedulerTest {

    @Test
    void clockChangeExecutesExpiredTasks() {
        DelegatingClock clock = new DelegatingClock();
        clock.setDelegate(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        InMemoryTaskScheduler scheduler = new InMemoryTaskScheduler("scheduler-test", clock);
        AtomicInteger invocations = new AtomicInteger();

        try {
            scheduler.schedule(Instant.EPOCH.plusSeconds(1), invocations::incrementAndGet);

            assertEquals(0, invocations.get());

            clock.setDelegate(Clock.fixed(Instant.EPOCH.plusSeconds(1), ZoneOffset.UTC));

            assertEquals(1, invocations.get());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void drainsCustomDeadlinesEvenWhenTheBuiltInQueueIsEmpty() {
        var checks = new AtomicInteger();
        var scheduler = new InMemoryTaskScheduler("custom", Clock.systemUTC(), DirectExecutorService.newInstance(), false) {
            @Override
            protected boolean executeExpiredTasksOnce() {
                return checks.incrementAndGet() == 1;
            }
        };
        try {
            scheduler.executeExpiredTasks();
            assertEquals(2, checks.get());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void submitExpiredTasksDelegatesExpiredTasksToWorkerPool() {
        RecordingExecutorService workerPool = new RecordingExecutorService();
        InMemoryTaskScheduler scheduler = new InMemoryTaskScheduler(
                "scheduler-test", Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), workerPool, false);

        try {
            scheduler.schedule(-1, () -> {});
            scheduler.schedule(-1, () -> {});

            scheduler.submitExpiredTasks();

            assertEquals(2, workerPool.submittedTasks.size());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void submitExpiredTasksRunsInlineWithDirectExecutor() {
        var order = new java.util.ArrayList<String>();
        InMemoryTaskScheduler scheduler = new InMemoryTaskScheduler(
                "scheduler-test", Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), DirectExecutorService.newInstance(), false);
        try {
            scheduler.schedule(-1, () -> order.add("task"));
            order.add("before");
            scheduler.submitExpiredTasks();
            order.add("after");
            assertEquals(List.of("before", "task", "after"), order);
            assertEquals(List.of(), scheduler.getScheduledDeadlines());
        } finally {
            scheduler.shutdown();
        }
    }

    private static class RecordingExecutorService extends AbstractExecutorService {
        private final AtomicBoolean shutdown = new AtomicBoolean();
        private final List<Runnable> submittedTasks = new CopyOnWriteArrayList<>();

        @Override
        public void shutdown() {
            shutdown.set(true);
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return submittedTasks;
        }

        @Override
        public boolean isShutdown() {
            return shutdown.get();
        }

        @Override
        public boolean isTerminated() {
            return isShutdown();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            submittedTasks.add(command);
        }
    }
}
