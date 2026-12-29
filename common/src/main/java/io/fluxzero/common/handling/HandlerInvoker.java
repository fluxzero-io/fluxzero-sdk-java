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

package io.fluxzero.common.handling;

import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.Registration;
import io.fluxzero.common.ThrowingRunnable;
import lombok.AllArgsConstructor;
import lombok.SneakyThrows;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.asCallable;

/**
 * Represents an invocable handler method.
 * <p>
 * A {@code HandlerInvoker} is typically resolved by a {@link Handler} for a specific message, and is responsible for
 * invoking the actual handler method, including any surrounding interceptors or decorators.
 * </p>
 *
 * @see Handler
 */
public interface HandlerInvoker extends HandlerDescriptor {

    /**
     * Rebinds the remaining handler chain to a replacement message from an interceptor. Invokers that made
     * request-specific choices can preserve them across a thread handoff and reject an incompatible replacement.
     * The default uses the ordinary matcher. A null result means the replacement cannot be handled.
     */
    default HandlerInvoker rebind(Object replacement, Supplier<HandlerInvoker> matcher) {
        return matcher.get();
    }

    /**
     * Whether asynchronous invocations in one tracked batch must retain the generic message-segment order.
     *
     * <p>The default is {@code true}. Framework invokers may return {@code false} only when they own a stricter
     * ordering mechanism based on the actual state read and written by the invocation.</p>
     */
    default boolean requiresBatchSegmentOrder() {
        return true;
    }

    /**
     * Registers framework lifecycle state on the dispatching thread before this invocation moves to an asynchronous
     * worker. The returned cleanup runs after invocation or when the worker handoff fails, and must leave lifecycle
     * state that was consumed by the invocation untouched. Cleanup must not throw. The default returns {@code null}
     * when no preparation is required. Preparation does not alter invocation-result or result-publication completion;
     * an invoker must express those through its result and the owning publication mechanism.
     */
    default Registration prepareAsyncInvocation() {
        return null;
    }

    /**
     * A preparation of an invocation that takes its turn in the segment without waiting for results. Like on the thread
     * of the tracker, it starts once the handlers of earlier messages have returned, not when their asynchronous results
     * are complete. Later messages can be handled before the result of this invocation is complete, because they see what
     * it is going to store.
     */
    interface PreparedInvocation extends Registration {
        /** Completes, normally or not, once later messages can see the changes of this invocation. */
        java.util.concurrent.CompletionStage<?> visible();

        /** Loads what this invocation needs while it has to wait for its turn. Must not throw or change anything. */
        void loadAhead();
    }

    /** Returns the original invoker beneath any standard delegating invokers. */
    static HandlerInvoker unwrap(HandlerInvoker invoker) {
        while (invoker instanceof DelegatingHandlerInvoker wrapper) {
            invoker = wrapper.delegate;
        }
        return invoker;
    }

    /**
     * Returns a no-op invoker that performs no action and returns {@code null}.
     */
    static HandlerInvoker noOp() {
        return SimpleInvoker.noOpInvoker;
    }

    /**
     * Returns a no-op invoker associated with a handler method. This is useful for synthetic framework invocations that
     * should still expose the user handler's metadata to decorators and interceptors.
     */
    static HandlerInvoker noOp(Class<?> targetClass, Executable method) {
        return new SimpleInvoker(() -> null, targetClass, method);
    }

    /**
     * Wraps a {@link ThrowingRunnable} in a {@code HandlerInvoker}.
     *
     * @param task the task to run
     * @return a {@code HandlerInvoker} that runs the given task
     */
    static HandlerInvoker run(ThrowingRunnable task) {
        return new SimpleInvoker(asCallable(task));
    }

    /**
     * Wraps a {@link Callable} in a {@code HandlerInvoker}.
     *
     * @param task the task to call
     * @return a {@code HandlerInvoker} that invokes the given callable
     */
    static HandlerInvoker call(Callable<?> task) {
        return new SimpleInvoker(task);
    }

    /**
     * Joins a list of invokers into a single composite invoker. The result of each invocation is combined using the
     * provided combiner function.
     *
     * @param invokers a list of invokers to join
     * @return an optional containing the combined invoker, or empty if the list is empty
     */
    static Optional<HandlerInvoker> join(List<? extends HandlerInvoker> invokers) {
        if (invokers.isEmpty()) {
            return Optional.empty();
        }
        if (invokers.size() == 1) {
            return Optional.of(invokers.getFirst());
        }
        return Optional.of(new DelegatingHandlerInvoker(invokers.getFirst()) {
            @Override
            public Object invoke(BiFunction<Object, Object, Object> combiner) {
                Object result = delegate.invoke();
                for (int i = 1; i < invokers.size(); i++) {
                    result = combiner.apply(result, invokers.get(i).invoke());
                }
                return result;
            }
        });
    }

    /**
     * Composes this invoker with another to be invoked in a {@code finally} block. The second invoker will always run,
     * even if the first one fails.
     *
     * @param other the invoker to run after this one
     * @return a combined invoker with finalization behavior
     */
    default HandlerInvoker andFinally(HandlerInvoker other) {
        return new DelegatingHandlerInvoker(this) {
            @Override
            public Object invoke(BiFunction<Object, Object, Object> combiner) {
                try {
                    return delegate.invoke();
                } finally {
                    other.invoke();
                }
            }
        };
    }

    /**
     * The target class that contains the handler method.
     *
     * @return the declaring class of the handler
     */
    Class<?> getTargetClass();

    /**
     * Parameters supplied by context resolvers for this invocation, or null when roles were not captured.
     * Capturing roles never resolves a parameter again or evaluates its value for classification.
     */
    default Set<Parameter> getContextParameters() {
        return null;
    }

    /**
     * The {@link Executable} representing the handler method (can be a static or instance {@link Method} or
     * {@link Constructor}).
     *
     * @return the executable method
     */
    Executable getMethod();

    /**
     * Retrieves a specific annotation from the handler method, if present.
     *
     * @param <A> the annotation type
     * @return the annotation instance, or {@code null} if not found
     */
    <A extends Annotation> A getMethodAnnotation();

    /**
     * Indicates whether the handler method has a return value.
     * <p>
     * This is based on the method's signature: if it returns {@code void}, this returns {@code false};
     * otherwise, it returns {@code true}.
     * </p>
     *
     * @return {@code true} if the method returns a value; {@code false} if it is {@code void}
     */
    boolean expectResult();

    /**
     * Indicates whether this handler operates in passive mode (i.e., results will not be published).
     *
     * @return {@code true} if passive; otherwise {@code false}
     */
    boolean isPassive();

    /**
     * Whether this invoker can silently skip after selection, possibly during asynchronous completion.
     * Callers that publish a result must recheck {@link #wasSkipped()} after the result completes in that case.
     */
    default boolean maySkip() {
        return false;
    }

    /**
     * Whether a deferred invocation has yet to decide if it will be skipped. Local mirroring must wait for that
     * decision, but may proceed immediately once authorization has allowed the handler to start.
     */
    default boolean isSkipPending() {
        return false;
    }

    /**
     * Runs a callback when the pending skip decision is available, including a silent refusal. The callback may run
     * on the completing thread; callers own context propagation. Ordinary invokers invoke it immediately.
     */
    default void onSkipDecision(Runnable callback) {
        callback.run();
    }

    /**
     * Indicates whether this invocation was deliberately skipped after handler selection.
     *
     * @return {@code true} if the underlying handler method was not invoked
     */
    default boolean wasSkipped() {
        return false;
    }

    /**
     * Invokes the handler using the default result-combining strategy (returns the first result).
     *
     * @return the result of the handler invocation
     */
    default Object invoke() {
        return invoke((firstResult, secondResult) -> firstResult);
    }

    /**
     * Invokes the handler and combines results using the given combiner function. Used when aggregating results from
     * multiple invokers (e.g. {@link #join(List)}).
     *
     * @param resultCombiner function to combine multiple results
     * @return the combined result
     */
    Object invoke(BiFunction<Object, Object, Object> resultCombiner);

    /**
     * A {@code HandlerInvoker} that delegates all behavior to another instance. This is commonly used to wrap or extend
     * behavior without altering core logic.
     */
    @AllArgsConstructor
    abstract class DelegatingHandlerInvoker implements HandlerInvoker {
        protected final HandlerInvoker delegate;

        @Override
        public HandlerInvoker rebind(Object replacement, Supplier<HandlerInvoker> matcher) {
            return delegate.rebind(replacement, matcher);
        }

        @Override
        public Set<Parameter> getContextParameters() {
            return delegate.getContextParameters();
        }

        @Override
        public boolean requiresBatchSegmentOrder() {
            return delegate.requiresBatchSegmentOrder();
        }

        @Override
        public Registration prepareAsyncInvocation() {
            return delegate.prepareAsyncInvocation();
        }

        @Override
        public Class<?> getTargetClass() {
            return delegate.getTargetClass();
        }

        @Override
        public Executable getMethod() {
            return delegate.getMethod();
        }

        @Override
        public <A extends Annotation> A getMethodAnnotation() {
            return delegate.getMethodAnnotation();
        }

        @Override
        public boolean expectResult() {
            return delegate.expectResult();
        }

        @Override
        public boolean isPassive() {
            return delegate.isPassive();
        }

        @Override
        public boolean maySkip() {
            return delegate.maySkip();
        }

        @Override
        public boolean isSkipPending() {
            return delegate.isSkipPending();
        }

        @Override
        public void onSkipDecision(Runnable callback) {
            delegate.onSkipDecision(callback);
        }

        @Override
        public boolean wasSkipped() {
            return delegate.wasSkipped();
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /**
     * A simple invoker backed by a {@link Callable}, typically used for test utilities or framework-internal logic.
     * It may optionally expose handler metadata without invoking that handler.
     */
    final class SimpleInvoker implements HandlerInvoker {
        private static final Executable method = ObjectUtils.call(() -> SimpleInvoker.class.getMethod("invoke"));

        private static final SimpleInvoker noOpInvoker = new SimpleInvoker(() -> null);

        private final Callable<?> callable;
        private final Class<?> targetClass;
        private final Executable executable;

        private SimpleInvoker(Callable<?> callable) {
            this(callable, SimpleInvoker.class, method);
        }

        private SimpleInvoker(Callable<?> callable, Class<?> targetClass, Executable executable) {
            this.callable = callable;
            this.targetClass = targetClass;
            this.executable = executable;
        }

        @Override
        public Class<?> getTargetClass() {
            return targetClass;
        }

        @Override
        public Executable getMethod() {
            return executable;
        }

        @Override
        public <A extends Annotation> A getMethodAnnotation() {
            return null;
        }

        @Override
        public boolean expectResult() {
            return false;
        }

        @Override
        public boolean isPassive() {
            return false;
        }

        @Override
        @SneakyThrows
        public Object invoke(BiFunction<Object, Object, Object> combiner) {
            return callable.call();
        }
    }
}
