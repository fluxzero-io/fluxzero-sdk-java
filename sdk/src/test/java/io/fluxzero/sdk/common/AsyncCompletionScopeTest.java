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

package io.fluxzero.sdk.common;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncCompletionScopeTest {

    @Test
    void scopeOnlyCaptureReusesAnUnchangedRequestSnapshot() {
        AsyncCompletionScope.observe(ignored -> {}, () -> {
            var captured = AsyncCompletionScope.captureContext(ThreadLocalContext::capture);
            var snapshot = ThreadLocalContext.capture();
            assertSame(snapshot, captured.get());
            assertSame(snapshot, ThreadLocalContext.capture());
            return null;
        });
    }

    @Test
    void directReservationsObserveOnlyTheirOwnScopeAndDoNotAddAWait() {
        var reservations = new java.util.ArrayList<Throwable>();
        var outer = new java.util.ArrayList<CompletableFuture<?>>();
        var direct = new AsyncCompletionScope.CompletionObserver() {
            public void accept(CompletableFuture<?> future) { throw new AssertionError("No future bridge expected"); }
            public AsyncCompletionScope.Completion reserveCompletion() { return reservations::add; }
        };
        AsyncCompletionScope.observe(outer::add, () -> AsyncCompletionScope.observe(direct, () -> {
            AsyncCompletionScope.runAndAwait(() -> {
                var completion = AsyncCompletionScope.reserveCompletion();
                completion.complete(null);
                assertTrue(AsyncCompletionScope.isActive());
            });
            return null;
        }));
        org.junit.jupiter.api.Assertions.assertEquals(1, reservations.size());
        assertTrue(outer.isEmpty());
        org.junit.jupiter.api.Assertions.assertNull(AsyncCompletionScope.reserveCompletion());
    }

    @Test
    void ownershipForwardsReservedSideEffectsWithoutWaitingForThem() {
        var observed = new java.util.ArrayList<CompletableFuture<?>>();
        var owned = new CompletableFuture<Void>();
        var completion = new java.util.concurrent.atomic.AtomicReference<AsyncCompletionScope.Completion>();
        AsyncCompletionScope.observe(observed::add, () -> {
            assertSame(owned, AsyncCompletionScope.takeOwnership(() -> {
                completion.set(AsyncCompletionScope.reserveCompletion());
                AsyncCompletionScope.observeFuture(owned);
                return owned;
            }));
            return null;
        });
        org.junit.jupiter.api.Assertions.assertEquals(1, observed.size());
        assertFalse(observed.getFirst().isDone());
        var failure = new IllegalStateException("publication failed");
        completion.get().complete(failure);
        assertSame(failure, assertThrows(java.util.concurrent.CompletionException.class,
                                        () -> observed.getFirst().join()).getCause());
        assertFalse(owned.isDone());
    }

    @Test
    void lifecycleObservationDoesNotPretendToAwaitOrRunCompletionCallbacks() {
        var observed = new java.util.ArrayList<CompletableFuture<?>>();
        var pending = new CompletableFuture<Void>();
        var callback = new AtomicBoolean();
        AsyncCompletionScope.observe(observed::add, () -> {
            assertFalse(AsyncCompletionScope.isActive());
            assertTrue(AsyncCompletionScope.isObserved());
            AsyncCompletionScope.register(pending, () -> callback.set(true));
            return null;
        });
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(pending), observed);
        assertFalse(callback.get());
        assertFalse(pending.isDone());
        assertFalse(AsyncCompletionScope.isObserved());
    }

    @Test
    void ownershipKeepsRetryableAttemptsOutOfObservationWhileRetainingOtherWork() {
        var observed = new java.util.ArrayList<CompletableFuture<?>>();
        var sideEffect = new CompletableFuture<Void>();
        AsyncCompletionScope.observe(observed::add, () -> {
            AsyncCompletionScope.takeOwnership(() -> {
                assertFalse(AsyncCompletionScope.isActive());
                AsyncCompletionScope.register(sideEffect);
                return AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalStateException()));
            });
            return null;
        });
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(sideEffect), observed);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void ownershipRetainsLifecycleObservationWithoutAddingBatchWaits(boolean waitingParent) {
        var observed = new java.util.ArrayList<CompletableFuture<?>>();
        var pending = new CompletableFuture<Void>();
        var owned = CompletableFuture.failedFuture(new IllegalStateException("retryable"));
        Runnable operation = () -> AsyncCompletionScope.takeOwnership(() -> {
            assertTrue(AsyncCompletionScope.isObserved());
            org.junit.jupiter.api.Assertions.assertEquals(waitingParent, AsyncCompletionScope.isActive());
            AsyncCompletionScope.observeFuture(pending);
            AsyncCompletionScope.observeFuture(owned);
            return owned;
        });
        AsyncCompletionScope.observe(observed::add, () -> {
            if (waitingParent) {
                AsyncCompletionScope.runAndAwait(operation);
            } else {
                operation.run();
            }
            return null;
        });
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(pending), observed);
        assertFalse(pending.isDone(), "Lifecycle observation must not add an ordinary batch wait");
    }

    @Test
    void ownedWaitRemainsInterruptible() {
        try {
            Thread.currentThread().interrupt();
            var failure = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> AsyncCompletionScope.await(CompletableFuture::new));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void runAndAwaitStartsAllRegisteredFuturesBeforeWaiting() throws Exception {
        CountDownLatch callbacksStarted = new CountDownLatch(2);
        CompletableFuture<Void> first = new CompletableFuture<>();
        CompletableFuture<Void> second = new CompletableFuture<>();

        CompletableFuture<Void> scope = CompletableFuture.runAsync(() -> AsyncCompletionScope.runAndAwait(() -> {
            AsyncCompletionScope.register(first);
            callbacksStarted.countDown();
            AsyncCompletionScope.register(second);
            callbacksStarted.countDown();
        }));

        assertTrue(callbacksStarted.await(1, TimeUnit.SECONDS));
        assertFalse(scope.isDone());

        first.complete(null);
        assertFalse(scope.isDone());

        second.complete(null);
        assertDoesNotThrow(() -> scope.get(1, TimeUnit.SECONDS));
        assertTrue(scope.isDone());
    }

    @Test
    void afterCompletionCallbackRunsAfterRegisteredFuturesComplete() throws Exception {
        CompletableFuture<Void> future = new CompletableFuture<>();
        AtomicBoolean callbackRan = new AtomicBoolean();

        CompletableFuture<Void> scope = CompletableFuture.runAsync(() -> AsyncCompletionScope.runAndAwait(
                () -> AsyncCompletionScope.register(future, () -> {
                    assertTrue(future.isDone());
                    callbackRan.set(true);
                })));

        assertFalse(callbackRan.get());
        future.complete(null);

        assertDoesNotThrow(() -> scope.get(1, TimeUnit.SECONDS));
        assertTrue(callbackRan.get());
    }

    @Test
    void afterCompletionCallbackRunsBeforeAsyncFailureIsRethrown() {
        CompletableFuture<Void> future = new CompletableFuture<>();
        AtomicBoolean callbackRan = new AtomicBoolean();
        RuntimeException failure = new RuntimeException("failed");

        CompletableFuture<Void> scope = CompletableFuture.runAsync(() -> AsyncCompletionScope.runAndAwait(
                () -> AsyncCompletionScope.register(future, () -> callbackRan.set(true))));

        future.completeExceptionally(failure);

        assertThrows(ExecutionException.class, () -> scope.get(1, TimeUnit.SECONDS));
        assertTrue(callbackRan.get());
    }
    @Test
    void awaitsRegistrationsMadeByAnOutstandingWorker() throws Exception {
        CompletableFuture<Void> invocation = new CompletableFuture<>();
        CompletableFuture<Void> publication = new CompletableFuture<>();
        AtomicReference<Runnable> worker = new AtomicReference<>();
        try (var task = new io.fluxzero.common.TestTask(() -> AsyncCompletionScope.runAndAwait(() -> {
            AsyncCompletionScope.register(invocation);
            worker.set(AsyncCompletionScope.captureContext(() -> {
                AsyncCompletionScope.register(publication);
                invocation.complete(null);
                return null;
            })::get);
        }), () -> {
            invocation.complete(null);
            publication.complete(null);
        })) {
            task.awaitBlockedIn(AsyncCompletionScope.class, "await", java.time.Duration.ofSeconds(1));
            worker.get().run();
            task.awaitBlockedIn(AsyncCompletionScope.class, "await", java.time.Duration.ofSeconds(1));
            publication.complete(null);
            task.awaitCompletion(java.time.Duration.ofSeconds(1));
        }
    }

    @Test
    void normalScopePreservesTaskFailureWhileCommitScopePrioritizesCompletionFailure() {
        RuntimeException taskFailure = new RuntimeException("task failed");
        RuntimeException deliveryFailure = new RuntimeException("delivery failed");
        Runnable task = () -> {
            AsyncCompletionScope.register(CompletableFuture.failedFuture(deliveryFailure));
            throw taskFailure;
        };
        assertSame(taskFailure, assertThrows(RuntimeException.class, () -> AsyncCompletionScope.runAndAwait(task)));
        CompletionException failure = assertThrows(CompletionException.class,
                () -> AsyncCompletionScope.runAndAwaitBeforeCommit(task));
        assertSame(deliveryFailure, failure.getCause().getCause());
        assertSame(taskFailure, failure.getSuppressed()[0]);
    }

    @Test
    void synchronouslyOwnedAttemptsCanRecoverWithoutPoisoningTheBatch() {
        AsyncCompletionScope.runAndAwaitBeforeCommit(() -> {
            assertThrows(CompletionException.class, () -> AsyncCompletionScope.await(() ->
                    AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalStateException("retry")))));
            AsyncCompletionScope.await(() -> AsyncCompletionScope.register(CompletableFuture.completedFuture(null)));
            org.junit.jupiter.api.Assertions.assertTrue(AsyncCompletionScope.isActive());
        });
        org.junit.jupiter.api.Assertions.assertFalse(AsyncCompletionScope.isActive());
    }

}
