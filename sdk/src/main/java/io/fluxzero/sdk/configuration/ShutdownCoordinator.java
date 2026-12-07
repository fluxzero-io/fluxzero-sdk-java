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
 *
 */

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.asRunnable;
import static io.fluxzero.sdk.configuration.ShutdownStatus.Phase.*;

/**
 * Application-owned shutdown coordination used by the SDK's trackers and local dispatch. Created only when an
 * application explicitly configures a shutdown budget. This infrastructure type is not a replacement for a host's
 * final process termination policy.
 * This is internal SDK infrastructure, not an application extension point.
 */
public final class ShutdownCoordinator {
    private static Activity currentActivity() {
        return AsyncCompletionScope.findContextObserver(Activity.class);
    }
    private static final ThreadLocal<Activity> executing = new ThreadLocal<>();
    private static final ThreadLocal<LifecycleScope> lifecycle = ThreadLocalContext.create();

    private final long budgetNanos;
    private final LongSupplier nanoTime;
    private int activeActivities;
    private final List<TrackerHandle> trackers = new ArrayList<>();
    private final Set<String> failures = new TreeSet<>();
    private Map<Activity, Set<String>> activeFailures;
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final CompletableFuture<ShutdownOutcome> outcome = new CompletableFuture<>();
    private ShutdownOutcome selectedOutcome;
    private volatile ShutdownStatus.Phase phase = ACTIVE;
    private long startedAt;
    private boolean continuationsClosed;
    private boolean finishRequested;
    private LifecycleScope cleanupAncestors;
    private boolean cleanupStarted;
    private boolean timedOut;
    private boolean preparing;
    private boolean drainSignaled;
    private Runnable cleanup;
    private Runnable force;
    private Runnable onDrain;

    public ShutdownCoordinator(Duration budget) {
        this(budget, System::nanoTime);
    }

    ShutdownCoordinator(Duration budget, LongSupplier nanoTime) {
        if (budget.isNegative()) {
            throw new IllegalArgumentException("Shutdown timeout must not be negative");
        }
        this.budgetNanos = budget.toNanos();
        this.nanoTime = nanoTime;
    }

    /** Configures application-owned cleanup before accepting application work. */
    public synchronized void configure(Runnable cleanup, Runnable force, Runnable onDrain) {
        if (this.cleanup != null || phase != ACTIVE) {
            throw new IllegalStateException("Shutdown cleanup is already configured");
        }
        this.cleanup = cleanup;
        this.force = force;
        this.onDrain = onDrain;
    }

    /** A local snapshot without Runtime I/O. */
    public synchronized ShutdownStatus status() {
        return new ShutdownStatus(phase, activeActivities, trackers.size());
    }

    /** Whether shutdown has yet to start. This observation does not reserve admission for new work. */
    public boolean isActive() {
        return phase == ACTIVE;
    }

    /** True only for execution that still belongs to this application's accepted work. */
    public boolean isHandling() {
        Activity activity = currentActivity();
        synchronized (this) {
            return ownsLifecycleStack()
                    || activity != null && activity.owner() == this && activity.references > 0
                    || AsyncCompletionScope.isObservedBy(observer -> observer instanceof Activity ancestor
                            && ancestor.owner() == this && ancestor.references > 0);
        }
    }

    /** Whether a nested synchronous dispatch can borrow this thread's retained execution stack. */
    public boolean canBorrowExecution() {
        Activity activity = executing.get();
        return phase != CLOSING && phase != CLOSED && activity != null && activity.owner() == this
                && currentActivity() == activity;
    }

    /** Executes owned cleanup so a callback can request close without waiting for itself. */
    public void runCleanup(Runnable task) {
        runCleanup(task, lifecycle.get());
    }

    /** Retains the submitting cleanup's owners when a resource closes on another thread. */
    Callable<Void> resourceCleanupTask(ThrowingRunnable task) {
        LifecycleScope ancestors = lifecycle.get();
        return () -> {
            try {
                runCleanup(asRunnable(task), ancestors);
            } catch (Throwable failure) {
                recordFailure(failure);
            }
            return null;
        };
    }

    private void runCleanup(Runnable task, LifecycleScope ancestors) {
        LifecycleScope previous = lifecycle.get();
        lifecycle.set(new LifecycleScope(this, ancestors));
        try {
            task.run();
        } finally {
            if (previous == null) { lifecycle.remove(); } else { lifecycle.set(previous); }
        }
    }

    private boolean ownsLifecycleStack() {
        for (LifecycleScope scope = lifecycle.get(); scope != null; scope = scope.parent()) {
            if (scope.owner() == this) { return true; }
        }
        return false;
    }

    private record LifecycleScope(ShutdownCoordinator owner, LifecycleScope parent) {}

    /** Starts draining without closing application resources, for framework-managed bean destruction. */
    public CompletionStage<Void> prepare() {
        begin(false);
        return detached(drained);
    }

    /** Requests resource closure after the accepted work has drained. Repeated calls share one outcome. */
    public CompletionStage<ShutdownOutcome> shutdown() {
        begin(true);
        return detached(outcome);
    }

    private static <T> CompletionStage<T> detached(CompletableFuture<T> source) {
        CompletableFuture<T> caller = new CompletableFuture<>();
        source.whenComplete((value, error) -> Thread.ofVirtual().name("fluxzero-shutdown-caller").start(() -> {
            if (error == null) {
                caller.complete(value);
            } else {
                caller.completeExceptionally(error);
            }
        }));
        return caller.minimalCompletionStage();
    }

    private void begin(boolean finish) {
        boolean startTimer = false;
        synchronized (this) {
            if (cleanup == null) {
                throw new IllegalStateException("Shutdown cleanup has not been configured");
            }
            if (finish && !finishRequested) { cleanupAncestors = lifecycle.get(); }
            finishRequested |= finish;
            if (phase == ACTIVE) {
                phase = DRAINING;
                startedAt = nanoTime.getAsLong();
                promoteActiveFailures();
                preparing = true;
                startTimer = true;
                trackers.forEach(t -> t.pauseWakeup.complete(null));
                trackers.stream().filter(t -> !t.continuation).forEach(TrackerHandle::requestStop);
            }
            advance();
        }
        if (startTimer) {
            Thread timer = Thread.ofVirtual().name("fluxzero-shutdown-deadline").unstarted(() -> {
                try {
                    while (!outcome.isDone()) {
                        long remaining = remainingNanos();
                        if (remaining <= 0) {
                            expire();
                            return;
                        }
                        TimeUnit.NANOSECONDS.sleep(remaining);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    expire();
                }
            });
            outcome.whenComplete((ignored, failure) -> {
                if (Thread.currentThread() != timer) {
                    timer.interrupt();
                }
            });
            timer.start();
            Thread.ofVirtual().name("fluxzero-shutdown-prepare").start(() -> {
                try {
                    runCleanup(onDrain);
                } catch (Throwable e) {
                    recordFailure(e);
                } finally {
                    synchronized (this) {
                        preparing = false;
                        advance();
                    }
                }
            });
        }
    }

    synchronized long remainingNanos() {
        return Math.max(0, budgetNanos - (nanoTime.getAsLong() - startedAt));
    }

    void expire() {
        ShutdownOutcome expired;
        synchronized (this) {
            if (selectedOutcome != null) {
                return;
            }
            timedOut = true;
            phase = CLOSING;
            continuationsClosed = true;
            trackers.forEach(t -> t.abandon.run());
            trackers.forEach(TrackerHandle::requestStop);
            signalDrained();
            startCleanup();
            Thread.ofVirtual().name("fluxzero-shutdown-force").start(() -> {
                try {
                    runCleanup(force);
                } catch (Throwable e) {
                    recordFailure(e);
                }
            });
            expired = new ShutdownOutcome(ShutdownOutcome.Result.TIMED_OUT, status(), List.copyOf(failures));
            selectOutcome(expired);
        }
    }

    /** Fails an unsupported owner lifecycle transition without waiting on its initiating accepted work. */
    public void abort(Throwable failure) {
        ShutdownOutcome aborted;
        synchronized (this) {
            if (selectedOutcome != null) {
                return;
            }
            if (phase == ACTIVE) {
                startedAt = nanoTime.getAsLong();
                promoteActiveFailures();
            }
            phase = CLOSING;
            // Abort must select an outcome without invoking application-controlled Throwable accessors.
            recordFailureType(null, failure.getClass().getName());
            continuationsClosed = true;
            trackers.forEach(t -> t.abandon.run());
            trackers.forEach(TrackerHandle::requestStop);
            signalDrained();
            aborted = new ShutdownOutcome(ShutdownOutcome.Result.FAILED, status(), List.copyOf(failures));
            selectOutcome(aborted);
        }
        synchronized (this) {
            startCleanup();
        }
        Thread.ofVirtual().name("fluxzero-shutdown-force").start(() -> {
            try { runCleanup(force); } catch (Throwable error) { recordFailure(error); }
        });
    }

    private void selectOutcome(ShutdownOutcome selected) {
        if (selectedOutcome == null) {
            selectedOutcome = selected;
            Thread.ofVirtual().name("fluxzero-shutdown-outcome").start(() -> outcome.complete(selected));
        }
    }

    private void promoteActiveFailures() {
        if (activeFailures != null) {
            activeFailures.values().forEach(failures::addAll);
            activeFailures = null;
        }
    }

    /** Records lifecycle failures without storing exception messages or application data. */
    public void recordFailure(Throwable failure) {
        Activity activity = currentActivity();
        recordFailure(activity != null && activity.owner() == this ? activity : null, failure);
    }

    private void recordFailure(Activity activity, Throwable failure) {
        // Throwable.getCause() can be overridden or wait on an application-held monitor. Never inspect it while
        // holding a lifecycle lock: the timer must still expire while completion/failure handling is blocked.
        var seen = new IdentityHashMap<Throwable, Boolean>();
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
               && seen.put(failure, Boolean.TRUE) == null) {
            Throwable cause;
            try { cause = failure.getCause(); }
            catch (Throwable inspectionFailure) { break; }
            if (cause == null) { break; }
            failure = cause;
        }
        synchronized (this) {
            recordFailureType(activity, failure.getClass().getName());
        }
    }

    private void recordFailureType(Activity activity, String type) {
        if (phase != ACTIVE) {
            failures.add(type);
        } else if (activity != null && activity.references > 0) {
            // Retain errors only while their operation can still be accepted at the drain fence. Successful
            // operations allocate no entries, and fully settled historical work cannot poison a later shutdown.
            if (activeFailures == null) { activeFailures = new IdentityHashMap<>(); }
            activeFailures.computeIfAbsent(activity, ignored -> new TreeSet<>()).add(type);
        }
    }

    private void advance() {
        if (phase != DRAINING || preparing || activeActivities != 0) {
            return;
        }
        if (remainingNanos() == 0) {
            expire();
            return;
        }
        if (!continuationsClosed) {
            continuationsClosed = true;
            trackers.forEach(TrackerHandle::requestStop);
        }
        if (!trackers.isEmpty()) {
            return;
        }
        signalDrained();
        if (finishRequested) {
            phase = CLOSING;
            startCleanup();
        }
    }

    private void signalDrained() {
        if (!drainSignaled) {
            drainSignaled = true;
            Thread.ofVirtual().name("fluxzero-shutdown-drained").start(() -> drained.complete(null));
        }
    }

    private void startCleanup() {
        if (cleanupStarted) {
            return;
        }
        cleanupStarted = true;
        LifecycleScope ancestors = cleanupAncestors;
        cleanupAncestors = null;
        Thread.ofVirtual().name("fluxzero-shutdown").start(() -> {
            try {
                runCleanup(cleanup, ancestors);
            } catch (Throwable e) {
                recordFailure(e);
            } finally {
                ShutdownOutcome completed;
                synchronized (this) {
                    phase = CLOSED;
                    timedOut |= remainingNanos() == 0;
                    completed = new ShutdownOutcome(
                            timedOut ? ShutdownOutcome.Result.TIMED_OUT : failures.isEmpty()
                                    ? ShutdownOutcome.Result.COMPLETED : ShutdownOutcome.Result.FAILED,
                            status(), List.copyOf(failures));
                    selectOutcome(completed);
                }
            }
        });
    }

    /** Registers a tracker before its worker starts. Stop callbacks must only stop fetching, without waiting. */
    public TrackerHandle registerTracker(boolean continuation, Runnable stop) {
        return registerTracker(continuation, stop, () -> {});
    }

    /**
     * Registers a checkpoint owner. Abandonment must fence automatic stores and new read cycles without waiting;
     * transport release must run independently of this coordinator's monitor and unfinished application code.
     */
    public synchronized TrackerHandle registerTracker(boolean continuation, Runnable stop, Runnable abandon) {
        if (!registrationAllowed()) {
            throw new IllegalStateException("Cannot start tracking during shutdown");
        }
        TrackerHandle handle = new TrackerHandle(continuation, stop, abandon);
        trackers.add(handle);
        if (phase != ACTIVE) {
            handle.pauseWakeup.complete(null);
            if (!continuation) { handle.requestStop(); }
        }
        return handle;
    }

    /** Registration begun before the fence is admitted atomically, without holding a lock while user code runs. */
    public <T> T register(Supplier<T> operation) {
        Activity previous = currentActivity();
        Activity activity;
        synchronized (this) {
            if (!registrationAllowed()) {
                throw new IllegalStateException("Cannot register handlers during shutdown");
            }
            if (previous != null && previous.owner() == this && previous.registration && previous.references > 0) {
                activity = previous;
                Activity.REFERENCES.incrementAndGet(activity);
            } else {
                activity = new Activity(null, true);
                activeActivities++;
            }
        }
        return run(activity, operation, previous);
    }

    public synchronized boolean registrationAllowed() {
        Activity activity = currentActivity();
        return phase == ACTIVE || phase == DRAINING && activity != null && activity.owner() == this
                && activity.registration && activity.references > 0;
    }

    /** Admits a due local schedule before its durable cancellation; rejected delivery remains available remotely. */
    public boolean handleScheduled(Runnable operation) {
        Activity activity;
        synchronized (this) {
            if (phase != ACTIVE) {
                return false;
            }
            activity = new Activity(null, false);
            activeActivities++;
        }
        run(activity, () -> {
            try {
                operation.run();
                return null;
            } catch (RuntimeException | Error failure) {
                recordFailure(activity, failure);
                throw failure;
            }
        }, currentActivity());
        return true;
    }

    /** Executes local dispatch within its existing activity, or admits a new root while active. */
    public <T> T handleLocal(Supplier<T> operation, Function<T, CompletionStage<?>> completion) {
        Activity previous = currentActivity();
        // A nested synchronous call borrows the outer stack's live reference. Captured worker contexts deliberately
        // do not carry this marker: they must retain a reference before entering their own execution stack.
        if (previous != null && previous.owner() == this && executing.get() == previous) {
            if (phase == CLOSING || phase == CLOSED) {
                throw new IllegalStateException("Application is closing");
            }
            T result = operation.get();
            trackCompletion(previous, completion.apply(result));
            return result;
        }
        Activity activity;
        synchronized (this) {
            if (phase == CLOSING || phase == CLOSED) {
                throw new IllegalStateException("Application is closing");
            }
            if (previous != null && previous.owner() == this && previous.references > 0) {
                activity = previous;
                Activity.REFERENCES.incrementAndGet(activity);
            } else {
                if (phase != ACTIVE) {
                    throw new IllegalStateException("Application is draining; new local intake is closed");
                }
                activity = new Activity(null, false);
                activeActivities++;
            }
        }
        return run(activity, () -> {
            T result = operation.get();
            CompletionStage<?> pending = completion.apply(result);
            trackCompletion(activity, pending);
            return result;
        }, previous);
    }

    private static void trackCompletion(Activity activity, CompletionStage<?> completion) {
        if (completion != null) {
            activity.track(completion.toCompletableFuture(), false);
        }
    }

    private <T> T run(Activity activity, Supplier<T> operation, Activity previous) {
        Activity previousExecution = executing.get();
        executing.set(activity);
        try {
            return previous == activity ? operation.get() : AsyncCompletionScope.observeContext(activity, operation);
        } finally {
            executing.set(previousExecution);
            activity.release();
        }
    }

    /** SDK-owned tracker lifecycle. The terminal future includes the actual final Runtime disconnect. */
    public final class TrackerHandle {
        private final boolean continuation;
        private final Runnable stop;
        private final Runnable abandon;
        private final CompletableFuture<Void> workFinished = new CompletableFuture<>();
        private final CompletableFuture<Void> pauseWakeup = new CompletableFuture<>();
        private int bodies;
        private int pendingActivities;
        private boolean stopRequested;
        private boolean workSignaled;

        private TrackerHandle(boolean continuation, Runnable stop, Runnable abandon) {
            this.continuation = continuation;
            this.stop = stop;
            this.abandon = abandon;
        }

        private void requestStop() {
            stopRequested = true;
            pauseWakeup.complete(null);
            if (bodies == 0) {
                stop.run();
            }
            if (pendingActivities == 0) {
                signalWorkFinished();
            }
        }

        private void signalWorkFinished() {
            if (!workSignaled) {
                workSignaled = true;
                Thread.ofVirtual().name("fluxzero-tracker-drained").start(() -> workFinished.complete(null));
            }
        }

        /** Admits an entire batch before invoking any of its interceptors. */
        public void handleBatch(Runnable operation) {
            Activity activity;
            synchronized (ShutdownCoordinator.this) {
                if (stopRequested || phase == CLOSING || phase == CLOSED
                    || phase == DRAINING && (!continuation || continuationsClosed)) {
                    requestStop();
                    return;
                }
                bodies++;
                pendingActivities++;
                activity = new Activity(this, false);
                activeActivities++;
            }
            try {
                run(activity, () -> { operation.run(); return null; }, currentActivity());
            } catch (RuntimeException | Error error) {
                recordFailure(activity, error);
                throw error;
            } finally {
                synchronized (ShutdownCoordinator.this) {
                    bodies--;
                    if (stopRequested) {
                        stop.run();
                    }
                }
            }
        }

        /** Keeps the reservation until accepted async work has finished, even after the worker stack exits. */
        public CompletionStage<Void> workFinished() {
            synchronized (ShutdownCoordinator.this) {
                requestStop();
                if (phase != DRAINING) {
                    return CompletableFuture.completedFuture(null);
                }
                return workFinished.minimalCompletionStage();
            }
        }

        /** Whether cancellation belongs to the application's graceful drain rather than ordinary active tracking. */
        public boolean isDraining() {
            return phase == DRAINING;
        }

        /** Wakes an SDK-owned max-index pause when draining starts; does not interrupt user processing. */
        public boolean awaitStopOrDrain(Duration timeout) throws InterruptedException {
            if (timeout.isZero()) {
                return pauseWakeup.isDone();
            }
            try {
                pauseWakeup.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
                return true;
            } catch (java.util.concurrent.TimeoutException ignored) {
                return false;
            } catch (ExecutionException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        /** Completes only after the final disconnect and interceptor shutdown have settled. */
        public void terminated(Throwable error) {
            if (error != null) {
                recordFailure(error);
            }
            synchronized (ShutdownCoordinator.this) {
                trackers.remove(this);
                advance();
            }
        }

        /** Records a final tracker cleanup failure on the application shutdown outcome. */
        public void failed(Throwable error) {
            recordFailure(error);
        }

        /** Runs tracker cleanup without allowing a reentrant close to wait for this tracker's own termination. */
        public void runCleanup(Runnable cleanup) {
            ShutdownCoordinator.this.runCleanup(cleanup);
        }
    }

    private final class Activity implements AsyncCompletionScope.CompletionObserver, AsyncCompletionScope.Completion {
        private static final AtomicIntegerFieldUpdater<Activity> REFERENCES =
                AtomicIntegerFieldUpdater.newUpdater(Activity.class, "references");
        private final TrackerHandle tracker;
        private final boolean registration;
        private volatile int references = 1;

        private Activity(TrackerHandle tracker, boolean registration) {
            this.tracker = tracker;
            this.registration = registration;
        }

        private ShutdownCoordinator owner() { return ShutdownCoordinator.this; }

        @Override
        public void accept(CompletableFuture<?> future) {
            track(future, true);
        }

        private void track(CompletableFuture<?> future, boolean reportFailure) {
            if (future.isDone() && (!reportFailure || !future.isCompletedExceptionally())) {
                return;
            }
            if (!retain(reportFailure)) { return; }
            if (future.getClass() == CompletableFuture.class) {
                future.whenComplete((ignored, error) -> complete(reportFailure ? error : null));
                return;
            }
            // A custom future can install or invoke its callback before throwing from registration.
            var settled = new AtomicBoolean();
            try {
                future.whenComplete((ignored, error) -> {
                    if (settled.compareAndSet(false, true)) { complete(reportFailure ? error : null); }
                });
            } catch (Throwable registrationFailure) {
                if (settled.compareAndSet(false, true)) {
                    complete(registrationFailure);
                    throw registrationFailure;
                }
            }
        }

        @Override
        public AsyncCompletionScope.Completion reserveCompletion() {
            return retain(true) ? this : null;
        }

        @Override
        public void complete(Throwable failure) {
            try {
                if (failure != null) { recordFailure(this, failure); }
            } finally {
                release();
            }
        }

        private boolean retain(boolean reportFailure) {
            for (int count; (count = references) != 0;) {
                if (REFERENCES.compareAndSet(this, count, count + 1)) { return true; }
            }
            // A completed captured ancestor must not observe a newly admitted root again.
            if (reportFailure && isSupersededObserver()) { return false; }
            throw new IllegalStateException("Accepted activity has already completed");
        }

        // An executing stack retains its own live reference.
        private boolean isSupersededObserver() {
            Activity active = executing.get();
            return references == 0 && active != null && active != this && currentActivity() == active;
        }

        private void release() {
            for (int count; (count = references) > 1;) {
                if (REFERENCES.compareAndSet(this, count, count - 1)) { return; }
            }
            synchronized (ShutdownCoordinator.this) {
                if (REFERENCES.decrementAndGet(this) == 0) {
                    if (activeFailures != null) {
                        activeFailures.remove(this);
                        if (activeFailures.isEmpty()) { activeFailures = null; }
                    }
                    activeActivities--;
                    if (tracker != null && --tracker.pendingActivities == 0 && tracker.stopRequested) {
                        tracker.signalWorkFinished();
                    }
                    advance();
                }
            }
        }
    }
}
