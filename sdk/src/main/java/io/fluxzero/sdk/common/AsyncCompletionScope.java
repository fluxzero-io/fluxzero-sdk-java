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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Thread-local scope for asynchronous work started from completion callbacks.
 * <p>
 * Completion callbacks sometimes need to start asynchronous side effects, such as aggregate commits, without blocking
 * each callback immediately. This scope lets those callbacks register their futures and waits for all registered work
 * after the callback group has finished running.
 * <p>
 * The scope is intentionally thread-local. Work registered from other threads is only included when that thread is
 * executing inside the same logical scope.
 */
public final class AsyncCompletionScope {

    private static final ThreadLocal<ScopeStack> scopes = ThreadLocalContext.create();

    private AsyncCompletionScope() {
    }

    /**
     * Runs the supplied task inside a new completion scope and waits for all futures registered in that scope.
     * <p>
     * If both the task and asynchronous completion fail, the asynchronous failure is added as a suppressed exception
     * to the task failure.
     *
     * @param task the task that may register asynchronous completion work
     */
    public static void runAndAwait(Runnable task) {
        runAndAwait(task, false);
    }

    /**
     * Runs a task and awaits its asynchronous work before committing progress.
     * <p>
     * Unlike {@link #runAndAwait(Runnable)}, a completion failure takes precedence over a task failure. In particular,
     * a task that intentionally stops partway through a batch must not authorize a partial position commit when
     * asynchronous work for earlier messages has failed. The task failure is retained as a suppressed exception.
     *
     * @param task task whose registered asynchronous work must complete successfully before progress is committed
     */
    public static void runAndAwaitBeforeCommit(Runnable task) {
        runAndAwait(task, true);
    }

    private static void runAndAwait(Runnable task, boolean beforeCommit) {
        ScopeStack previous = scopes.get();
        Scope scope = previous == null ? new Scope() : previous.scope().nested();
        scopes.set(new ScopeStack(scope, previous, contextBinding(previous)));
        Throwable taskFailure = null;
        try {
            task.run();
        } catch (Throwable e) {
            taskFailure = e;
        } finally {
            if (previous == null) {
                scopes.remove();
            } else {
                scopes.set(previous);
            }
        }
        Throwable waitFailure = scope.await();
        if (beforeCommit && taskFailure != null && waitFailure != null) {
            CompletionException failure = new CompletionException("Asynchronous batch completion failed", waitFailure);
            failure.addSuppressed(taskFailure);
            throw failure;
        }
        if (taskFailure != null) {
            if (waitFailure != null && waitFailure != taskFailure) {
                taskFailure.addSuppressed(waitFailure);
            }
            throwUnchecked(taskFailure);
        }
        if (waitFailure != null) {
            throwUnchecked(waitFailure);
        }
    }

    /**
     * Registers a future with the current completion scope.
     * <p>
     * When no scope is active, the future is returned unchanged and no waiting behavior is added. This makes callers
     * free to register futures unconditionally while preserving the normal behavior outside handler or batch
     * completion.
     *
     * @param future future to await at the end of the active scope; {@code null} is treated as already completed
     * @param <T>    result type of the future
     * @return the supplied future, or a completed future when {@code future} is {@code null}
     */
    public static <T> CompletableFuture<T> register(CompletableFuture<T> future) {
        return register(future, null);
    }

    /**
     * Registers a future with the current completion scope and runs a callback after scoped futures have completed.
     * <p>
     * The callback runs on the thread that owns the completion scope, after all registered futures have completed and
     * before any asynchronous failure is rethrown from {@link #runAndAwait(Runnable)}. This is useful for cleaning up
     * thread-local state that must remain visible until asynchronous completion work has finished.
     * <p>
     * When no scope is active, the future is returned unchanged and the callback is not invoked.
     *
     * @param future          future to await at the end of the active scope; {@code null} is treated as already
     *                        completed
     * @param afterCompletion callback to run after scoped futures have completed; may be {@code null}
     * @param <T>             result type of the future
     * @return the supplied future, or a completed future when {@code future} is {@code null}
     */
    public static <T> CompletableFuture<T> register(CompletableFuture<T> future, Runnable afterCompletion) {
        CompletableFuture<T> completion = future == null ? CompletableFuture.completedFuture(null) : future;
        ScopeStack stack = scopes.get();
        if (stack != null) {
            stack.scope().add(completion, afterCompletion);
        }
        return completion;
    }

    /**
     * Starts and synchronously awaits an operation whose completion is owned by the caller. Nested transport attempts
     * are not independently added to the surrounding scope: a caller may catch the failure and retry the operation.
     * Other registered side effects remain attached to the batch. Waiting is interruptible; interruption preserves
     * the thread interrupt flag and is reported as a {@link CompletionException}.
     *
     * @param operation operation whose complete lifecycle is represented by its returned future
     * @param <T> result type
     * @return the completed result
     */
    public static <T> T await(Supplier<CompletableFuture<T>> operation) {
        try {
            return takeOwnership(operation).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompletionException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new CompletionException(e.getCause());
        }
    }

    /**
     * Starts an operation whose returned future will be awaited or registered by its caller. Only that exact future
     * is removed from automatic batch registration. Other work started by local handlers, interceptors or captured
     * worker contexts remains attached to the enclosing scope.
     *
     * @param operation operation whose returned completion is owned by the caller
     * @param <T> completion result type
     * @return the operation's future, which the caller must await or register
     */
    public static <T> CompletableFuture<T> takeOwnership(Supplier<CompletableFuture<T>> operation) {
        ScopeStack previous = scopes.get();
        if (previous == null) {
            return operation.get();
        }
        Scope child = previous.scope().isObserved()
                ? new OwnershipScope(previous.scope().waitsForCompletion()) : new Scope();
        scopes.set(new ScopeStack(child, previous, contextBinding(previous)));
        CompletableFuture<T> owned = null;
        try {
            return owned = operation.get();
        } finally {
            scopes.set(previous);
            child.forwardTo(previous.scope(), owned);
        }
    }

    /**
     * Returns whether the current thread is executing inside an async completion scope.
     *
     * @return {@code true} when futures registered by this thread will be awaited by a surrounding scope
     */
    public static boolean isActive() {
        ScopeStack stack = scopes.get();
        return stack != null && stack.scope().waitsForCompletion();
    }

    /** Whether lifecycle observation is present, independently of synchronous batch waiting. */
    public static boolean isObserved() {
        ScopeStack stack = scopes.get();
        return stack != null && stack.scope().isObserved();
    }

    /** Whether registered futures are owned by a completion scope or observed by the application lifecycle. */
    public static boolean isPresent() {
        return scopes.get() != null;
    }

    /** Checks lifecycle observers on the current logical scope stack, including enclosing application scopes. */
    public static boolean isObservedBy(Predicate<Consumer<CompletableFuture<?>>> predicate) {
        for (ScopeStack stack = scopes.get(); stack != null; stack = stack.parent()) {
            if (stack.scope().matchesObserver(predicate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a lifecycle observer from the executing request context. Scope-only {@link #captureContext(Supplier)}
     * reentry changes completion observation but preserves this binding; a full request-context snapshot carries both.
     * Internal SDK infrastructure.
     */
    public static <T> T findContextObserver(Class<T> type) {
        CompletionObserver observer = contextBinding(scopes.get());
        return type.isInstance(observer) ? type.cast(observer) : null;
    }

    private static CompletionObserver contextBinding(ScopeStack stack) {
        return stack == null ? null : stack.contextBinding();
    }

    /**
     * Observes registered work without adding a batch wait or changing an existing completion scope.
     * Used by application shutdown to retain the lifecycle of accepted asynchronous work.
     * The observer is captured by the ordinary SDK context propagation.
     */
    public static <T> T observe(Consumer<CompletableFuture<?>> observer, Supplier<T> task) {
        return observe(observer, task, contextBinding(scopes.get()));
    }

    /**
     * Observes work and installs its lifecycle execution binding in the existing scope stack. Internal SDK
     * infrastructure: ordinary observers and scope-only captures must preserve their caller's binding.
     */
    public static <T> T observeContext(CompletionObserver observer, Supplier<T> task) {
        return observe(observer, task, observer);
    }

    private static <T> T observe(Consumer<CompletableFuture<?>> observer, Supplier<T> task,
                                 CompletionObserver contextBinding) {
        ScopeStack previous = scopes.get();
        scopes.set(new ScopeStack(new ObservationScope(observer, previous == null ? null : previous.scope()),
                                  previous, contextBinding));
        try {
            return task.get();
        } finally {
            scopes.set(previous);
        }
    }

    /**
     * Captures the current completion scope and returns a supplier that re-enters it when executed.
     * <p>
     * This is intended for framework-managed worker threads that still belong to the same logical handler or batch
     * processing operation. If no scope is active, the original supplier is returned unchanged.
     *
     * @param supplier supplier to execute with the captured scope
     * @param <T>      result type
     * @return a context-aware supplier
     */
    public static <T> Supplier<T> captureContext(Supplier<T> supplier) {
        ScopeStack captured = scopes.get();
        return captured == null ? supplier : () -> runWithScope(captured, supplier);
    }

    /** Observes a completion without adding it to a batch's configured wait policy. */
    public static void observeFuture(CompletableFuture<?> future) {
        ScopeStack stack = scopes.get();
        if (stack != null) {
            stack.scope().observe(future);
        }
    }

    /**
     * Reserves lifecycle completion for an operation that already owns a completion callback. This does not add a
     * synchronous batch wait. Each non-null reservation must be completed exactly once by that callback.
     * Internal SDK infrastructure; callers with an existing future should use {@link #observeFuture} instead.
     */
    public static Completion reserveCompletion() {
        ScopeStack stack = scopes.get();
        return stack == null ? null : stack.scope().reserveCompletion();
    }

    /** Completion callback for one lifecycle reservation; a null failure denotes successful publication. */
    public interface Completion {
        void complete(Throwable failure);
    }

    /** Internal observer that can reuse its existing accounting instead of allocating a future for each operation. */
    public interface CompletionObserver extends Consumer<CompletableFuture<?>> {
        Completion reserveCompletion();
    }

    private static <T> T runWithScope(ScopeStack captured, Supplier<T> supplier) {
        ScopeStack previous = scopes.get();
        CompletionObserver binding = contextBinding(previous);
        scopes.set(captured.contextBinding() == binding ? captured
                : new ScopeStack(captured.scope(), captured.parent(), binding));
        try {
            return supplier.get();
        } finally {
            if (previous == null) {
                scopes.remove();
            } else {
                scopes.set(previous);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwUnchecked(Throwable error) throws E {
        throw (E) error;
    }

    private static class Scope {
        private final List<RegisteredCompletion> completions;

        private Scope forwardingTarget;
        private CompletableFuture<?> ownedCompletion;

        Scope() {
            this(true);
        }

        Scope(boolean collect) {
            completions = collect ? new ArrayList<>() : null;
        }

        Scope nested() {
            return new Scope();
        }

        void observe(CompletableFuture<?> future) {
        }

        Completion reserveCompletion() {
            if (!isObserved()) { return null; }
            CompletableFuture<Void> completion = new CompletableFuture<>();
            observe(completion);
            return failure -> {
                if (failure == null) { completion.complete(null); }
                else { completion.completeExceptionally(failure); }
            };
        }

        boolean waitsForCompletion() { return true; }

        boolean isObserved() { return false; }

        boolean matchesObserver(Predicate<Consumer<CompletableFuture<?>>> predicate) { return false; }

        synchronized void forwardTo(Scope target, CompletableFuture<?> owned) {
            forwardingTarget = target;
            ownedCompletion = owned;
            for (RegisteredCompletion completion : completions) {
                forward(completion.future(), completion.afterCompletion());
            }
            completions.clear();
        }

        private void forward(CompletableFuture<?> future, Runnable afterCompletion) {
            if (future != ownedCompletion) {
                forwardingTarget.add(future, afterCompletion);
            } else if (afterCompletion != null) {
                forwardingTarget.add(CompletableFuture.completedFuture(null), afterCompletion);
            }
        }

        synchronized void add(CompletableFuture<?> future, Runnable afterCompletion) {
            if (forwardingTarget != null) {
                forward(future, afterCompletion);
                return;
            }
            if (afterCompletion == null && (future.isDone() && !future.isCompletedExceptionally()
                    || !completions.isEmpty() && completions.getLast().future() == future)) {
                return;
            }
            completions.add(new RegisteredCompletion(future, afterCompletion));
        }

        Throwable await() {
            List<Runnable> callbacks = null;
            Throwable waitFailure = null;
            while (true) {
                List<RegisteredCompletion> snapshot;
                synchronized (this) {
                    if (completions.isEmpty()) {
                        break;
                    }
                    snapshot = List.copyOf(completions);
                    completions.clear();
                }
                for (RegisteredCompletion completion : snapshot) {
                    if (completion.afterCompletion() != null) {
                        if (callbacks == null) {
                            callbacks = new ArrayList<>();
                        }
                        callbacks.add(completion.afterCompletion());
                    }
                }
                try {
                    CompletableFuture.allOf(snapshot.stream()
                                                    .map(RegisteredCompletion::future)
                                                    .toArray(CompletableFuture[]::new)).join();
                } catch (Throwable e) {
                    if (waitFailure == null) {
                        waitFailure = e;
                    } else if (waitFailure != e) {
                        waitFailure.addSuppressed(e);
                    }
                }
                // Framework workers may register publications before completing their registered invocation future.
                // Drain those additions too, rather than committing after only the first snapshot has completed.
            }
            Throwable callbackFailure = runCompletionCallbacks(callbacks);
            if (waitFailure != null) {
                if (callbackFailure != null && callbackFailure != waitFailure) {
                    waitFailure.addSuppressed(callbackFailure);
                }
                return waitFailure;
            }
            return callbackFailure;
        }

        private Throwable runCompletionCallbacks(List<Runnable> callbacks) {
            Throwable failure = null;
            if (callbacks == null) {
                return null;
            }
            for (Runnable callback : callbacks) {
                try {
                    callback.run();
                } catch (Throwable e) {
                    if (failure == null) {
                        failure = e;
                    } else if (failure != e) {
                        failure.addSuppressed(e);
                    }
                }
            }
            return failure;
        }
    }

    private static final class ObservationScope extends Scope {
        private final Consumer<CompletableFuture<?>> observer;
        private final Scope delegate;

        private ObservationScope(Consumer<CompletableFuture<?>> observer, Scope delegate) {
            super(false);
            this.observer = observer;
            this.delegate = delegate;
        }

        @Override
        synchronized void add(CompletableFuture<?> future, Runnable afterCompletion) {
            observer.accept(future);
            if (delegate != null) {
                delegate.add(future, afterCompletion);
            }
        }

        @Override
        Scope nested() {
            return new ObservedScope(observer);
        }

        @Override
        void observe(CompletableFuture<?> future) { observer.accept(future); }

        @Override
        Completion reserveCompletion() {
            return observer instanceof CompletionObserver direct ? direct.reserveCompletion() : super.reserveCompletion();
        }

        @Override
        boolean waitsForCompletion() { return delegate != null && delegate.waitsForCompletion(); }

        @Override
        boolean isObserved() { return true; }

        @Override
        boolean matchesObserver(Predicate<Consumer<CompletableFuture<?>>> predicate) {
            return predicate.test(observer);
        }
    }

    private static final class ObservedScope extends Scope {
        private final Consumer<CompletableFuture<?>> observer;

        private ObservedScope(Consumer<CompletableFuture<?>> observer) {
            this.observer = observer;
        }

        @Override
        synchronized void add(CompletableFuture<?> future, Runnable afterCompletion) {
            observer.accept(future);
            super.add(future, afterCompletion);
        }

        @Override
        Scope nested() {
            return new ObservedScope(observer);
        }

        @Override
        void observe(CompletableFuture<?> future) { observer.accept(future); }

        @Override
        Completion reserveCompletion() {
            return observer instanceof CompletionObserver direct ? direct.reserveCompletion() : super.reserveCompletion();
        }

        @Override
        boolean isObserved() { return true; }

        @Override
        boolean matchesObserver(Predicate<Consumer<CompletableFuture<?>>> predicate) {
            return predicate.test(observer);
        }
    }

    private static final class OwnershipScope extends Scope {
        private final boolean waiting;
        private List<CompletableFuture<?>> observations;
        private Scope target;
        private CompletableFuture<?> owned;

        private OwnershipScope(boolean waiting) {
            this.waiting = waiting;
        }

        @Override
        synchronized void observe(CompletableFuture<?> future) {
            if (target != null) {
                if (future != owned) { target.observe(future); }
            } else {
                if (observations == null) { observations = new ArrayList<>(); }
                observations.add(future);
            }
        }

        @Override
        synchronized void forwardTo(Scope target, CompletableFuture<?> owned) {
            this.target = target;
            this.owned = owned;
            super.forwardTo(target, owned);
            if (observations != null) {
                observations.forEach(this::observe);
                observations = null;
            }
        }

        @Override
        Scope nested() { return new ObservedScope(this::observe); }

        @Override
        boolean waitsForCompletion() { return waiting; }

        @Override
        boolean isObserved() { return true; }
    }

    private record RegisteredCompletion(CompletableFuture<?> future, Runnable afterCompletion) {
    }

    // Keep execution ownership separate from observation, without another participating thread local or object.
    private record ScopeStack(Scope scope, ScopeStack parent, CompletionObserver contextBinding) {
    }
}
