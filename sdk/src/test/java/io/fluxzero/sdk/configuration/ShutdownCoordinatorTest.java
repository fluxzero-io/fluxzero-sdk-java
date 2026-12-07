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

package io.fluxzero.sdk.configuration;

import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ThreadLocalContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ShutdownCoordinatorTest {
    private final AtomicLong clock = new AtomicLong();
    private final AtomicInteger cleanup = new AtomicInteger();
    private final CompletableFuture<Void> forced = new CompletableFuture<>();
    private final ShutdownCoordinator subject = new ShutdownCoordinator(Duration.ofHours(1), clock::get);

    ShutdownCoordinatorTest() {
        subject.configure(cleanup::incrementAndGet, () -> forced.complete(null), () -> {});
    }

    @Test
    void scopeOnlyReentryKeepsTheLiveActivityBindingDuringDrain() throws Exception {
        var captured = subject.handleLocal(() -> AsyncCompletionScope.captureContext(() -> {
            subject.handleLocal(() -> null, ignored -> null);
            return null;
        }), ignored -> null);
        subject.handleLocal(() -> {
            var stopping = subject.shutdown().toCompletableFuture();
            captured.get();
            assertFalse(stopping.isDone());
            return null;
        }, ignored -> null);
        assertEquals(ShutdownOutcome.Result.COMPLETED,
                     subject.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void scopeOnlyBindingSurvivesNestedCompletionScopes(boolean ownership) throws Exception {
        var write = new CompletableFuture<Void>();
        Runnable nested = () -> subject.handleLocal(() -> write, Function.identity());
        var captured = subject.handleLocal(() -> AsyncCompletionScope.captureContext(() -> {
            if (ownership) {
                AsyncCompletionScope.takeOwnership(() -> {
                    nested.run();
                    return CompletableFuture.completedFuture(null);
                });
            } else {
                AsyncCompletionScope.runAndAwait(nested);
            }
            return null;
        }), ignored -> null);
        var stopping = subject.handleLocal(() -> {
            var result = subject.shutdown().toCompletableFuture();
            captured.get();
            return result;
        }, ignored -> null);
        assertFalse(stopping.isDone());
        write.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void scopeOnlyCaptureDoesNotAdoptItsObserverOutsideARequest() throws Exception {
        var work = new CompletableFuture<Void>();
        var captured = subject.handleLocal(() -> AsyncCompletionScope.captureContext(() ->
                subject.handleLocal(() -> null, ignored -> null)), ignored -> work);
        var stopping = subject.shutdown().toCompletableFuture();
        assertThrows(IllegalStateException.class, captured::get);
        work.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void fullSnapshotOfScopeAliasRetainsItsActualExecutionBinding() throws Exception {
        var capturedScope = subject.handleLocal(() -> AsyncCompletionScope.captureContext(ThreadLocalContext::capture),
                                                ignored -> null);
        var anchor = new CompletableFuture<Void>();
        var snapshot = subject.handleLocal(capturedScope, ignored -> anchor);
        var write = new CompletableFuture<Void>();
        var stopping = subject.shutdown().toCompletableFuture();
        snapshot.supply(() -> subject.handleLocal(() -> write, Function.identity()));
        anchor.complete(null);
        assertFalse(stopping.isDone());
        write.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void concurrentReservationsRetainOneActivityUntilItsLastCompletion() throws Exception {
        int count = 100;
        var reservations = new java.util.ArrayList<AsyncCompletionScope.Completion>();
        subject.handleLocal(() -> {
            for (int i = 0; i < count; i++) { reservations.add(AsyncCompletionScope.reserveCompletion()); }
            return null;
        }, ignored -> null);
        var stopping = subject.shutdown().toCompletableFuture();
        assertEquals(1, subject.status().pendingActivities());
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var completed = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = count - 1; i > 0; i--) {
                int index = i;
                completed.add(workers.submit(() -> reservations.get(index).complete(null)));
            }
            for (var future : completed) { future.get(5, TimeUnit.SECONDS); }
            assertFalse(stopping.isDone());
            reservations.getFirst().complete(new IllegalStateException("publication failed"));
            assertEquals(ShutdownOutcome.Result.FAILED, stopping.get(5, TimeUnit.SECONDS).result());
            assertEquals(0, subject.status().pendingActivities());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void completedCapturedContextCanStartNewAcceptedWorkWhileActive(boolean anotherApplication) throws Exception {
        var captured = subject.handleLocal(ThreadLocalContext::capture, ignored -> null);
        var owner = anotherApplication ? new ShutdownCoordinator(Duration.ofHours(1), clock::get) : subject;
        if (anotherApplication) { owner.configure(() -> {}, () -> {}, () -> {}); }
        var write = new CompletableFuture<Void>();
        captured.supply(() -> owner.handleLocal(() -> AsyncCompletionScope.register(write),
                                                java.util.function.Function.identity()));
        var stopping = owner.shutdown().toCompletableFuture();
        try {
            assertFalse(stopping.isDone());
            if (anotherApplication) {
                assertEquals(0, subject.status().pendingActivities());
            }
            write.complete(null);
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            write.complete(null);
            subject.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void completedAncestorDoesNotReportAnotherApplicationsFailureDuringItsOwnDrain() throws Exception {
        var captured = subject.handleLocal(ThreadLocalContext::capture, ignored -> null);
        var firstWork = new CompletableFuture<Void>();
        subject.handleLocal(() -> firstWork, Function.identity());
        var stopping = subject.shutdown().toCompletableFuture();
        var other = new ShutdownCoordinator(Duration.ofHours(1), clock::get);
        other.configure(() -> {}, () -> {}, () -> {});
        var otherWork = new CompletableFuture<Void>();
        try {
            captured.supply(() -> other.handleLocal(() -> {
                AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalArgumentException()));
                return otherWork;
            }, Function.identity()));
            var otherStopping = other.shutdown().toCompletableFuture();
            otherWork.complete(null);
            assertEquals(ShutdownOutcome.Result.FAILED, otherStopping.get(5, TimeUnit.SECONDS).result());
            firstWork.complete(null);
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            firstWork.complete(null);
            otherWork.complete(null);
            other.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void detachedStaleContextStillRejectsUnownedPendingWork(boolean failed) {
        var captured = subject.handleLocal(ThreadLocalContext::capture, ignored -> null);
        var write = failed ? CompletableFuture.<Void>failedFuture(new IllegalStateException())
                : new CompletableFuture<Void>();
        try {
            assertThrows(IllegalStateException.class, () -> captured.supply(() -> AsyncCompletionScope.register(write)));
        } finally {
            write.complete(null);
            subject.shutdown().toCompletableFuture().join();
        }
    }

    @Test
    void ownershipObservesWorkWithoutAnOrdinaryBatchWait() throws Exception {
        var write = new CompletableFuture<Void>();
        subject.handleLocal(() -> {
            AsyncCompletionScope.takeOwnership(() -> {
                AsyncCompletionScope.observeFuture(write);
                return CompletableFuture.completedFuture(null);
            });
            return null;
        }, ignored -> null);
        var stopping = subject.shutdown().toCompletableFuture();
        assertFalse(stopping.isDone());
        write.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void blockedExceptionInspectionCannotHoldTheShutdownDeadline() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var work = new CompletableFuture<Void>();
        subject.handleLocal(() -> AsyncCompletionScope.register(work), Function.identity());
        var failure = new java.util.concurrent.CompletionException(new IllegalStateException()) {
            @Override
            public Throwable getCause() {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return super.getCause();
            }
        };
        try (var completing = new io.fluxzero.common.TestTask(() -> work.completeExceptionally(failure),
                                                            release::countDown)) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // A separate caller must not wait for application-controlled Throwable code under a lifecycle lock.
            var stopping = CompletableFuture.supplyAsync(() -> subject.shutdown().toCompletableFuture())
                    .get(1, TimeUnit.SECONDS);
            clock.set(Duration.ofHours(1).toNanos());
            subject.expire();
            assertEquals(ShutdownOutcome.Result.TIMED_OUT, stopping.get(1, TimeUnit.SECONDS).result());
            forced.get(1, TimeUnit.SECONDS);
            release.countDown();
            completing.awaitCompletion(Duration.ofSeconds(5));
        } finally {
            release.countDown();
        }
    }

    @Test
    void nestedCleanupKeepsBothOwnersVisible() {
        var other = new ShutdownCoordinator(Duration.ofHours(1), clock::get);
        subject.runCleanup(() -> other.runCleanup(() -> {
            assertTrue(subject.isHandling());
            assertTrue(other.isHandling());
        }));
        assertFalse(subject.isHandling());
        assertFalse(other.isHandling());
    }

    @Test
    void concurrentShutdownDoesNotRestartCleanupOrExtendItsBudget() throws Exception {
        var work = new CompletableFuture<Void>();
        subject.handleLocal(() -> work, Function.identity());
        var first = subject.shutdown().toCompletableFuture();
        clock.set(Duration.ofMinutes(20).toNanos());
        var second = subject.shutdown().toCompletableFuture();
        assertEquals(Duration.ofMinutes(40).toNanos(), subject.remainingNanos());
        work.complete(null);
        assertEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
        assertEquals(ShutdownOutcome.Result.COMPLETED, first.join().result());
        assertEquals(1, cleanup.get());
    }

    @Test
    void deadlineCoversCleanupAndDoesNotDependOnApplicationClock() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocked = new ShutdownCoordinator(Duration.ofHours(1), clock::get);
        blocked.configure(() -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, () -> forced.complete(null), () -> {});
        var result = blocked.shutdown().toCompletableFuture();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            clock.set(Duration.ofHours(1).toNanos());
            blocked.expire();
            assertEquals(ShutdownOutcome.Result.TIMED_OUT, result.get(5, TimeUnit.SECONDS).result());
            forced.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void elapsedDeadlineCannotBecomeCompletedWhenWorkFinallyFinishes() throws Exception {
        var work = new CompletableFuture<Void>();
        subject.handleLocal(() -> work, Function.identity());
        var stopping = subject.shutdown().toCompletableFuture();
        clock.set(Duration.ofHours(1).toNanos());
        work.complete(null);
        assertEquals(ShutdownOutcome.Result.TIMED_OUT, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void blockedCallerCallbackCannotHoldAnotherCallerOrCleanup() throws Exception {
        var work = new CompletableFuture<Void>();
        subject.handleLocal(() -> work, Function.identity());
        var first = subject.shutdown().toCompletableFuture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        subject.shutdown().thenRun(() -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            work.complete(null);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(ShutdownOutcome.Result.COMPLETED, first.get(5, TimeUnit.SECONDS).result());
            assertEquals(1, cleanup.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void eachTrackerCanReleaseWithoutWaitingForAnotherTrackersWork() throws Exception {
        var stoppedFast = new CompletableFuture<Void>();
        var stoppedSlow = new CompletableFuture<Void>();
        var fast = subject.registerTracker(false, () -> stoppedFast.complete(null));
        var slow = subject.registerTracker(false, () -> stoppedSlow.complete(null));
        var pending = new CompletableFuture<Void>();
        slow.handleBatch(() -> AsyncCompletionScope.observeFuture(pending));
        var result = subject.shutdown().toCompletableFuture();
        stoppedFast.get(5, TimeUnit.SECONDS);
        fast.workFinished().toCompletableFuture().get(5, TimeUnit.SECONDS);
        fast.terminated(null);
        assertFalse(result.isDone());
        assertFalse(slow.workFinished().toCompletableFuture().isDone());
        pending.complete(null);
        slow.workFinished().toCompletableFuture().get(5, TimeUnit.SECONDS);
        slow.terminated(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, result.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void continuationBatchesRemainAdmissibleOnlyWhileAcceptedWorkNeedsThem() throws Exception {
        var root = new CompletableFuture<Void>();
        subject.handleLocal(() -> root, Function.identity());
        var stopped = new CompletableFuture<Void>();
        var continuation = subject.registerTracker(true, () -> stopped.complete(null));
        var result = subject.shutdown().toCompletableFuture();
        var calls = new AtomicInteger();
        continuation.handleBatch(calls::incrementAndGet);
        assertEquals(1, calls.get());
        assertFalse(stopped.isDone());
        root.complete(null);
        stopped.get(5, TimeUnit.SECONDS);
        continuation.handleBatch(calls::incrementAndGet);
        assertEquals(1, calls.get());
        continuation.terminated(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, result.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void contextFromCompletedWorkCannotOpenNewIntakeDuringDrain() throws Exception {
        var stale = subject.handleLocal(ThreadLocalContext::capture, ignored -> null);
        var pending = new CompletableFuture<Void>();
        subject.handleLocal(() -> pending, Function.identity());
        var stopping = subject.shutdown().toCompletableFuture();
        assertThrows(IllegalStateException.class,
                     () -> stale.supply(() -> subject.handleLocal(() -> "new", ignored -> null)));
        pending.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void wholeAcceptedBatchIncludesTheInterceptorStackAfterItsConsumerReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stopped = new CompletableFuture<Void>();
        var handle = subject.registerTracker(false, () -> stopped.complete(null));
        try (var worker = new io.fluxzero.common.TestTask(() -> handle.handleBatch(() -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
        }), release::countDown)) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var result = subject.shutdown().toCompletableFuture();
            assertFalse(stopped.isDone(), "Active batch/interceptor code must not be interrupted by the fence");
            assertFalse(result.isDone());
            release.countDown();
            worker.awaitCompletion(Duration.ofSeconds(5));
            stopped.get(5, TimeUnit.SECONDS);
            handle.terminated(null);
            assertEquals(ShutdownOutcome.Result.COMPLETED, result.get(5, TimeUnit.SECONDS).result());
        }
    }

    @Test
    void aCapturedWorkerRetainsWorkAfterTheOriginalRootFutureCompletes() throws Exception {
        var root = new CompletableFuture<Void>();
        var context = subject.handleLocal(() -> {
            AsyncCompletionScope.observeFuture(root);
            return ThreadLocalContext.capture();
        }, ignored -> null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var worker = new io.fluxzero.common.TestTask(() -> context.run(() ->
                subject.handleLocal(() -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
                    return null;
                }, ignored -> null)), release::countDown)) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stopping = subject.shutdown().toCompletableFuture();
            root.complete(null);
            assertFalse(stopping.isDone());
            assertEquals(0, cleanup.get());
            release.countDown();
            worker.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
        }
    }

    @Test
    void nestedDispatchRetainsAsyncWorkWhenItInitiatesShutdown() throws Exception {
        var pending = new CompletableFuture<Void>();
        var stopping = subject.handleLocal(() -> {
            subject.handleLocal(() -> {
                subject.shutdown();
                return pending;
            }, value -> value);
            assertEquals(0, cleanup.get());
            return subject.shutdown();
        }, ignored -> null).toCompletableFuture();
        assertFalse(stopping.isDone());
        pending.complete(null);
        assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result());
    }
    @Test
    void nestedApplicationStillRecognizesItsAcceptedAncestorWhenClosing() throws Exception {
        var other = new ShutdownCoordinator(Duration.ofSeconds(10));
        other.configure(() -> {}, () -> {}, () -> {});
        subject.handleLocal(() -> other.handleLocal(() -> {
            assertTrue(subject.isHandling(), "Closing an accepted ancestor must not join its own work");
            subject.shutdown();
            return "nested";
        }, ignored -> null), ignored -> null);
        assertEquals(ShutdownOutcome.Result.COMPLETED,
                     subject.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
        assertEquals(ShutdownOutcome.Result.COMPLETED,
                     other.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
    }

    @Test
    void deadlineReachedDuringPreparationIsObservedWhenPreparationReturns() throws Exception {
        var preparing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var coordinator = new ShutdownCoordinator(Duration.ofHours(1), clock::get);
        coordinator.configure(() -> {}, () -> {}, () -> {
            preparing.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
        });
        var stopping = coordinator.shutdown().toCompletableFuture();
        try {
            assertTrue(preparing.await(5, TimeUnit.SECONDS));
            clock.set(Duration.ofHours(1).toNanos());
            release.countDown();
            assertEquals(ShutdownOutcome.Result.TIMED_OUT, stopping.get(5, TimeUnit.SECONDS).result());
        } finally {
            release.countDown();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void writeFailureBeforeDrainRemainsPartOfAnUnfinishedAcceptedOperation(boolean asynchronous) throws Exception {
        var pending = new CompletableFuture<Void>();
        var write = new CompletableFuture<Void>();
        if (!asynchronous) { write.completeExceptionally(new IllegalArgumentException("write")); }
        subject.handleLocal(() -> {
            AsyncCompletionScope.register(write);
            return pending;
        }, Function.identity());
        if (asynchronous) { write.completeExceptionally(new IllegalArgumentException("write")); }
        var stopping = subject.shutdown().toCompletableFuture();
        pending.complete(null);
        var result = stopping.get(5, TimeUnit.SECONDS);
        assertEquals(ShutdownOutcome.Result.FAILED, result.result());
        assertEquals(java.util.List.of(IllegalArgumentException.class.getName()), result.failureTypes());
    }

    @Test
    void fullySettledHistoricalFailuresDoNotPoisonALaterShutdown() throws Exception {
        subject.handleLocal(() -> {
            AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalArgumentException("old write")));
            return "settled";
        }, ignored -> null);
        assertEquals(ShutdownOutcome.Result.COMPLETED,
                     subject.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void foreignFutureRegistrationSettlesItsActivityOnce(boolean localResult, boolean callbackFirst) throws Exception {
        var registrationFailure = new IllegalArgumentException("callback registration failed");
        var foreign = new CompletableFuture<Void>() {
            @Override
            public CompletableFuture<Void> whenComplete(
                    java.util.function.BiConsumer<? super Void, ? super Throwable> callback) {
                super.whenComplete(callback);
                if (callbackFirst) { complete(null); }
                throw registrationFailure;
            }
        };
        var anchor = new CompletableFuture<Void>();
        subject.handleLocal(() -> {
            AsyncCompletionScope.observeFuture(anchor);
            Runnable observe = localResult ? () -> subject.handleLocal(() -> foreign, Function.identity())
                    : () -> AsyncCompletionScope.observeFuture(foreign);
            if (callbackFirst) { observe.run(); }
            else { assertSame(registrationFailure, assertThrows(IllegalArgumentException.class, observe::run)); }
            return null;
        }, ignored -> null);

        var stopping = subject.shutdown().toCompletableFuture();
        assertEquals(1, subject.status().pendingActivities(), "The independent write still owns this activity");
        assertFalse(stopping.isDone());
        anchor.complete(null);
        assertEquals(0, subject.status().pendingActivities(), "Failed registration cannot retain the activity");
        var outcome = stopping.get(5, TimeUnit.SECONDS);
        assertEquals(callbackFirst ? ShutdownOutcome.Result.COMPLETED : ShutdownOutcome.Result.FAILED, outcome.result());
        assertEquals(callbackFirst ? java.util.List.of() : java.util.List.of(IllegalArgumentException.class.getName()),
                     outcome.failureTypes());
        foreign.complete(null);
        assertEquals(0, subject.status().pendingActivities());
    }

    @Test
    void timeoutRetainsTheKnownFailureOfAnAcceptedOperationThatNeverFinishes() throws Exception {
        var pending = new CompletableFuture<Void>();
        subject.handleLocal(() -> {
            AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalArgumentException("write")));
            return pending;
        }, Function.identity());
        var stopping = subject.shutdown().toCompletableFuture();
        try {
            clock.set(Duration.ofHours(1).toNanos());
            subject.expire();
            var result = stopping.get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.TIMED_OUT, result.result());
            assertEquals(java.util.List.of(IllegalArgumentException.class.getName()), result.failureTypes());
        } finally {
            pending.complete(null);
        }
    }

    @Test
    void ownerAbortIncludesFailuresOfItsStillAcceptedWork() throws Exception {
        var pending = new CompletableFuture<Void>();
        subject.handleLocal(() -> {
            AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalArgumentException("write")));
            return pending;
        }, Function.identity());
        try {
            subject.abort(new IllegalStateException("owner lifecycle"));
            var result = subject.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.FAILED, result.result());
            assertEquals(java.util.List.of(IllegalArgumentException.class.getName(), IllegalStateException.class.getName()),
                         result.failureTypes());
        } finally {
            pending.complete(null);
        }
    }

}
