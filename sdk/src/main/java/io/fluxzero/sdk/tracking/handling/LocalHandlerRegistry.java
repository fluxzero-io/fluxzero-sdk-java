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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMethodApplicability;
import io.fluxzero.common.handling.HandlerMethodPlan;
import io.fluxzero.common.handling.HandlerMethodPreparation;
import io.fluxzero.common.handling.HandlerMethodPlanner;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.internal.AutomaticMetrics;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.TrackSelf;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedMethods;
import static io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace;
import static io.fluxzero.sdk.common.ClientUtils.getLocalHandlerAnnotation;
import static io.fluxzero.sdk.common.ClientUtils.runInLocalHandlerNamespace;
import static java.util.Collections.emptyList;

/**
 * In-memory implementation of {@link HandlerRegistry} that manages and dispatches local message handlers — i.e.,
 * handlers that are invoked directly in the publishing thread without involving the Fluxzero Runtime.
 * <p>
 * The {@code LocalHandlerRegistry} only registers and invokes handlers that meet the criteria for local handling. These
 * include:
 * <ul>
 *     <li>Methods explicitly annotated with {@link LocalHandler}</li>
 *     <li>Handlers defined inside a message payload class (e.g., query or command) <b>not</b> annotated with {@link TrackSelf}</li>
 * </ul>
 * <p>
 * This mechanism is useful for bypassing asynchronous tracking and Fluxzero Runtime involvement when
 * immediate, in-process execution is preferred — such as for fast local queries, synchronous command handlers,
 * or test scenarios.
 *
 * <h2>Self-Handlers</h2>
 * <p>
 * If a message's payload type defines a handler method (e.g., {@code @HandleQuery}) and is not marked
 * with {@link TrackSelf}, then that handler is considered a "self-handler" and is treated as local. These handlers are
 * lazily constructed by the {@link HandlerFactory} and automatically included during message dispatch.
 *
 * <h2>Fallback to Fluxzero Runtime</h2>
 * If no local handlers are found for a given message, it will not be processed in the publishing thread. Instead:
 * <ul>
 *     <li>The message will be published to the Fluxzero Runtime using the appropriate gateway</li>
 *     <li>It will be logged so that remote trackers or consumers can handle it asynchronously</li>
 * </ul>
 * <p>
 * This ensures consistent delivery semantics while giving applications control over what is handled locally.
 *
 * <h2>Thread Safety</h2>
 * Registered handlers are stored in a {@link java.util.concurrent.CopyOnWriteArrayList}, making the registry
 * safe for concurrent usage and dynamic handler registration.
 *
 * @see LocalHandler
 * @see TrackSelf
 * @see HandlerRegistry
 * @see HasLocalHandlers
 * @see HandlerFactory
 */
@RequiredArgsConstructor
@Slf4j
public class LocalHandlerRegistry implements HandlerRegistry {
    private static final int maxPlanCacheSize = 256;
    @Getter
    private final HandlerFactory handlerFactory;
    private final DispatchInterceptor dispatchInterceptor;
    @Getter
    private final List<Handler<DeserializingMessage>> localHandlers = new CopyOnWriteArrayList<>();
    private final List<Class<?>> registeredClassHandlers = new CopyOnWriteArrayList<>();
    // Types of handler instances that stand in for tracked handlers, as in a synchronous TestFixture
    private final List<Class<?>> standInHandlerTypes = new CopyOnWriteArrayList<>();
    private final List<CommandOwner> commandOwners = new CopyOnWriteArrayList<>();
    private volatile boolean trackingStandIns;

    @Getter
    @NonNull
    private HandlerFilter selfHandlerFilter = (t, m) -> !ClientUtils.isSelfTracking(t, m);
    private final AtomicLong handlerVersion = new AtomicLong();
    private final ConcurrentHashMap<Object, PreparedLocalPlan> preparedPlans = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, RawPlanCache> rawPlans = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, ScheduleHandling> scheduleHandling = new ConcurrentHashMap<>();
    private volatile CachedPlan lastPreparedPlan;
    private volatile RawPlanCache rawPlanCache;

    private volatile Function<Class<?>, Optional<Handler<DeserializingMessage>>> selfHandlers
            = selfHandlers(selfHandlerFilter);

    private Function<Class<?>, Optional<Handler<DeserializingMessage>>> selfHandlers(HandlerFilter filter) {
        return memoize(payloadType -> getHandlerFactory().createHandler(payloadType, filter, List.of()));
    }

    @Override
    public boolean hasLocalHandlers() {
        return !localHandlers.isEmpty();
    }

    @Override
    public boolean canSkipLocalHandling(MessageType messageType, Class<?> payloadType) {
        if (!localHandlers.isEmpty()) {
            return false;
        }
        return (!messageType.isRequest() && messageType != MessageType.SCHEDULE)
               || selfHandlers.apply(payloadType).isEmpty();
    }

    @Override
    public boolean supportsDeferredExternalization() {
        return true;
    }

    @SuppressWarnings("unchecked")
    @Override
    public Registration registerHandler(Object target, HandlerFilter handlerFilter) {
        if (handlerFactory instanceof DefaultHandlerFactory defaultHandlerFactory) {
            defaultHandlerFactory.setRegisteredHandlerTypePredicate(registeredClassHandlers::contains);
        }
        if (target instanceof Handler<?>) {
            localHandlers.add((Handler<DeserializingMessage>) target);
            invalidatePlans();
            return () -> {
                localHandlers.remove(target);
                invalidatePlans();
            };
        }
        if (handlerFilter instanceof LocalDispatchFilter) {
            trackingStandIns = true;
        }
        Optional<Handler<DeserializingMessage>> handler = handlerFactory.createHandler(
                target, handlerFilter, emptyList());
        Predicate<DeserializingMessage> declaration = handler.isPresent()
                && handlerFactory instanceof DefaultHandlerFactory factory
                ? factory.prepareCommandOwnership(target, handlerFilter) : null;
        CommandOwner owner = declaration == null ? null
                : new CommandOwner(declaration, handlerFilter instanceof LocalDispatchFilter);
        /*
            A stand-in instance of a payload class handles that payload as its own local self-handler, so the payload's
            self-handler is not added a second time.
         */
        Class<?> standInType = handlerFilter instanceof LocalDispatchFilter && !(target instanceof Class<?>)
                ? target.getClass() : null;
        handler.ifPresent(h -> {
            localHandlers.add(h);
            if (owner != null) { commandOwners.add(owner); }
            if (target instanceof Class<?> targetClass) {
                registeredClassHandlers.add(targetClass);
            }
            if (standInType != null) {
                standInHandlerTypes.add(standInType);
            }
            invalidatePlans();
        });
        Registration cancellation = () -> handler.ifPresent(h -> {
            localHandlers.remove(h);
            if (owner != null) { commandOwners.remove(owner); }
            if (target instanceof Class<?> targetClass) {
                registeredClassHandlers.remove(targetClass);
            }
            if (standInType != null) {
                standInHandlerTypes.remove(standInType);
            }
            invalidatePlans();
        });
        if (owner == null) {
            return cancellation;
        }
        AtomicBoolean cancelled = new AtomicBoolean();
        return () -> {
            if (cancelled.compareAndSet(false, true)) { cancellation.cancel(); }
        };
    }

    /**
     * Whether a registered non-passive local declaration owns this command, independently of stateful instances.
     * Simulated tracked handlers are owned by their effective tracking namespace, not by this local registry.
     */
    public boolean ownsCommand(DeserializingMessage message) {
        if (message.getMessageType() != MessageType.COMMAND) { return false; }
        for (CommandOwner owner : commandOwners) {
            boolean owns = owner.trackingStandIn
                    ? LocalDispatchFilter.inDispatch(message, false, () -> owner.declaration.test(message))
                    : owner.declaration.test(message);
            if (owns) { return true; }
        }
        return false;
    }

    private record CommandOwner(Predicate<DeserializingMessage> declaration, boolean trackingStandIn) {}

    /**
     * Replaces the filter for payloads that handle themselves and invalidates cached handler plans.
     */
    public void setSelfHandlerFilter(@NonNull HandlerFilter selfHandlerFilter) {
        this.selfHandlerFilter = selfHandlerFilter;
        if (selfHandlerFilter instanceof LocalDispatchFilter) {
            trackingStandIns = true;
        }
        selfHandlers = selfHandlers(selfHandlerFilter);
        invalidatePlans();
    }

    private void invalidatePlans() {
        handlerVersion.incrementAndGet();
        preparedPlans.clear();
        rawPlans.clear();
        scheduleHandling.clear();
        lastPreparedPlan = null;
        rawPlanCache = null;
    }

    @Override
    public LocalHandlerResult handleResult(DeserializingMessage message) {
        return handleResult(message, true);
    }

    @Override
    public LocalHandlerResult handleResult(DeserializingMessage message, boolean allowExternalPublication) {
        return LocalDispatchFilter.inDispatch(message, allowExternalPublication,
                () -> runInLocalHandlerNamespace(message, () -> handleResultInConsumerNamespace(
                        new MessageHandlerInput(message), allowExternalPublication)));
    }

    @Override
    public LocalHandlerResult handleResult(LocalHandlerInput input) {
        DeserializingMessage message = input.getMessageIfAvailable();
        return message == null
                ? runInLocalHandlerNamespace(() -> handleResultInConsumerNamespace(input, true))
                : runInLocalHandlerNamespace(message, () -> handleResultInConsumerNamespace(input, true));
    }

    private LocalHandlerResult handleResultInConsumerNamespace(
            LocalHandlerInput input, boolean allowExternalPublication) {
        Class<?> payloadClass = payloadClass(input.getPayload());
        long version = handlerVersion.get();
        PreparedLocalPlan rawPlan = input.getMessageIfAvailable() == null
                ? getRawPlan(payloadClass, version) : null;
        PreparedLocalPlan prepared = rawPlan != null ? rawPlan
                : getPreparedPlan(input, getLocalHandlers(input.getMessageType(), payloadClass), version,
                                  payloadClass);
        if (prepared == PreparedLocalPlan.unsupported) {
            return handle(input.getMessage(), allowExternalPublication).map(LocalHandlerResult::asynchronous)
                    .orElseGet(LocalHandlerResult::notHandled);
        }
        if (prepared == PreparedLocalPlan.noMatch) {
            return LocalHandlerResult.notHandled();
        }
        try {
            if (!prepared.method().isApplicable(input)) {
                return handle(input.getMessage(), allowExternalPublication).map(LocalHandlerResult::asynchronous)
                        .orElseGet(LocalHandlerResult::notHandled);
            }
            Object result = input.invoke(prepared.method());
            if (input instanceof LocalExecution execution && execution.wasSkipped()) {
                return LocalHandlerResult.notHandled();
            }
            if (result instanceof Optional<?> optional) {
                result = optional.orElse(null);
            }
            return result instanceof CompletableFuture<?> future
                    ? LocalHandlerResult.asynchronous(future) : LocalHandlerResult.completed(result);
        } catch (Throwable e) {
            return LocalHandlerResult.failed(e);
        }
    }

    @Override
    public boolean handleLocal(LocalExecution execution) {
        Class<?> payloadClass = payloadClass(execution.getPayload());
        long version = handlerVersion.get();
        PreparedLocalPlan rawPlan = execution.getMessageIfAvailable() == null
                ? getRawPlan(payloadClass, version) : null;
        PreparedLocalPlan prepared = rawPlan != null ? rawPlan
                : getPreparedPlan(execution, getLocalHandlers(execution.getMessageType(), payloadClass), version,
                                  payloadClass);
        if (prepared == PreparedLocalPlan.unsupported || prepared == PreparedLocalPlan.noMatch) {
            return false;
        }
        try {
            if (!prepared.method().isApplicable(execution)) {
                return false;
            }
            Object result = execution.invoke(prepared.method());
            if (execution.wasSkipped()) {
                return false;
            }
            if (result instanceof Optional<?> optional) {
                result = optional.orElse(null);
            }
            if (result instanceof CompletableFuture<?> future) {
                execution.completeAsync(future);
            } else {
                execution.complete(result);
            }
        } catch (Throwable e) {
            execution.completeExceptionally(e);
        }
        return true;
    }

    private static Class<?> payloadClass(Object payload) {
        return payload == null ? Void.class : payload.getClass();
    }

    private PreparedLocalPlan getRawPlan(Class<?> payloadClass, long version) {
        RawPlanCache cached = rawPlanCache;
        if (cached != null && cached.version() == version && cached.payloadClass() == payloadClass) {
            return cached.plan();
        }
        cached = rawPlans.get(payloadClass);
        if (cached != null && cached.version() == version) {
            rawPlanCache = cached;
            return cached.plan();
        }
        return null;
    }

    private PreparedLocalPlan getPreparedPlan(
            LocalHandlerInput input, List<Handler<DeserializingMessage>> handlers, long version,
            Class<?> payloadClass) {
        Object key = new PlanVersion(version);
        List<HandlerMethodPreparation<DeserializingMessage>> preparations =
                new java.util.ArrayList<>(handlers.size());
        boolean payloadClassKey = input.getMessageIfAvailable() == null;
        for (Handler<DeserializingMessage> handler : handlers) {
            HandlerMethodPlanner<DeserializingMessage> planner = handler.getHandlerMethodPlanner();
            if (planner == null) {
                return PreparedLocalPlan.unsupported;
            }
            HandlerMethodApplicability<DeserializingMessage> applicability = planner.prepareApplicability(input);
            if (!applicability.isCacheable()) {
                return PreparedLocalPlan.unsupported;
            }
            key = new CombinedPlanKey(key, applicability.cacheKey());
            preparations.add(applicability.preparation());
            payloadClassKey &= applicability.payloadClassKey();
        }
        CachedPlan cached = lastPreparedPlan;
        if (cached != null && cached.key().equals(key)) {
            if (payloadClassKey) {
                cacheRawPlan(version, payloadClass, cached.plan());
            }
            return cached.plan();
        }
        PreparedLocalPlan result = preparedPlans.get(key);
        if (result == null) {
            result = prepareLocalPlan(preparations);
            if (preparedPlans.size() < maxPlanCacheSize) {
                PreparedLocalPlan existing = preparedPlans.putIfAbsent(key, result);
                if (existing != null) {
                    result = existing;
                }
            }
        }
        lastPreparedPlan = new CachedPlan(key, result);
        if (payloadClassKey) {
            cacheRawPlan(version, payloadClass, result);
        }
        return result;
    }

    private void cacheRawPlan(long version, Class<?> payloadClass, PreparedLocalPlan plan) {
        RawPlanCache cached = new RawPlanCache(version, payloadClass, plan);
        rawPlanCache = cached;
        if (rawPlans.size() < maxPlanCacheSize || rawPlans.containsKey(payloadClass)) {
            rawPlans.compute(payloadClass, (ignored, existing) ->
                    existing == null || existing.version() <= version ? cached : existing);
        }
    }

    private PreparedLocalPlan prepareLocalPlan(
            List<HandlerMethodPreparation<DeserializingMessage>> preparations) {
        HandlerMethodPlan<DeserializingMessage> selected = null;
        for (HandlerMethodPreparation<DeserializingMessage> preparation : preparations) {
            if (preparation.isUnsupported()) {
                return PreparedLocalPlan.unsupported;
            }
            if (preparation.isPrepared()) {
                HandlerMethodPlan<DeserializingMessage> candidate = preparation.plan();
                if (selected != null || candidate.isPassive() || (candidate instanceof CompositeLocalPlan local
                        ? local.anyMatch(this::logMessage) : logMessage(candidate))) {
                    return PreparedLocalPlan.unsupported;
                }
                selected = candidate;
            }
        }
        return selected == null ? PreparedLocalPlan.noMatch : new PreparedLocalPlan(selected);
    }

    @SuppressWarnings("unchecked")
    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message) {
        return handle(message, true);
    }

    @SuppressWarnings("unchecked")
    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message,
                                                      boolean allowExternalPublication) {
        return LocalDispatchFilter.inDispatch(message, allowExternalPublication,
                () -> runInLocalHandlerNamespace(
                        message, () -> handleInConsumerNamespace(message, allowExternalPublication)));
    }

    /**
     * Marks an event that its store has already appended to the event log before local handlers receive it, so a
     * {@link LocalHandler#logMessage() logging} local handler does not append it again.
     *
     * @param message the stored event
     * @return the same message
     */
    public static DeserializingMessage markStored(DeserializingMessage message) {
        return message.putContext(StoredMessage.class, StoredMessage.INSTANCE);
    }

    private enum StoredMessage { INSTANCE }

    private Optional<CompletableFuture<Object>> handleInConsumerNamespace(
            DeserializingMessage message, boolean allowExternalPublication) {
        List<Handler<DeserializingMessage>> localHandlers = getLocalHandlers(message);
        if (localHandlers.isEmpty()) {
            return Optional.empty();
        }
        boolean mayLogMessage = allowExternalPublication && message.getContext(StoredMessage.class).isEmpty();
        return message.apply(m -> {
            LocalRun run = new LocalRun(m, mayLogMessage);
            if (allowExternalPublication && trackingStandIns) {
                /*
                    A synchronous test fixture registers tracked handlers here as stand-ins. Like in production,
                    they only get the message when it would be published: when no local handler handled it, or
                    when a local handler logs it.
                 */
                List<HandlerInvoker> standIns = run.invokeLocalHandlers(localHandlers);
                if (!standIns.isEmpty() && (!run.handled || run.logMessage)) {
                    run.afterLocalHandling = run.handled;
                    standIns.forEach(run::process);
                }
                Optional<CompletableFuture<Object>> result = run.finish();
                CompletableFuture<Boolean> deferredPublication = standIns.isEmpty() || !run.handled || run.logMessage
                        ? null : getLocalPublication(m);
                if (deferredPublication != null) {
                    // A local handler decides later whether it logs the message; the stand-ins follow that decision.
                    Runnable deliver = m.captureContext().wrap(() -> {
                        run.afterLocalHandling = true;
                        standIns.forEach(run::process);
                    });
                    deferredPublication.thenAccept(published -> {
                        if (published) {
                            deliver.run();
                        }
                    });
                }
                return result;
            }
            run.invoke(localHandlers);
            return run.finish();
        });
    }

    private static final ScopedValue<DeserializingMessage> deferredLookup = ScopedValue.newInstance();

    /**
     * Whether this match may have to wait for an earlier local responder.
     * @hidden
     */
    public static boolean mayDefer(DeserializingMessage message) {
        return deferredLookup.isBound() && deferredLookup.get() == message;
    }

    private final class LocalRun {
        private final DeserializingMessage m;
        private final boolean mayLogMessage;
        private final boolean request;
        private boolean handled;
        private boolean logMessage;
        private Fluxzero fluxzero;
        private CompletableFuture<Object> future = new CompletableFuture<>();
        private List<DeferredCompletion> deferredCompletions;
        private boolean afterLocalHandling;
        private List<HandlerInvoker> waiting;

        private LocalRun(DeserializingMessage m, boolean mayLogMessage) {
            this.m = m;
            this.mayLogMessage = mayLogMessage;
            this.request = m.getMessageType().isRequest();
        }

        private Optional<HandlerInvoker> match(Handler<DeserializingMessage> handler) {
            return waiting == null ? handler.getInvoker(m)
                    : ScopedValue.where(deferredLookup, m).call(() -> handler.getInvoker(m));
        }

        private void invoke(List<Handler<DeserializingMessage>> handlers) {
            for (Handler<DeserializingMessage> handler : handlers) {
                var invoker = match(handler);
                if (invoker.isPresent()) {
                    process(invoker.get());
                }
            }
        }

        /*
            Invokes the local handlers and returns the matching invokers of tracking stand-ins.
         */
        private List<HandlerInvoker> invokeLocalHandlers(List<Handler<DeserializingMessage>> handlers) {
            List<HandlerInvoker> standIns = new ArrayList<>();
            for (Handler<DeserializingMessage> handler : handlers) {
                match(handler).ifPresent(invoker -> {
                    if (ClientUtils.isLocalHandler(invoker, m)) {
                        process(invoker);
                    } else {
                        standIns.add(invoker);
                    }
                });
            }
            return standIns;
        }

        @SuppressWarnings("unchecked")
        private void process(HandlerInvoker invoker) {
            if (afterLocalHandling) {
                invokeAfterLocalHandling(invoker);
                return;
            }
            boolean passive = invoker.isPassive();
            if (handled && waiting != null && !passive) {
                // Keep the original match, including any lookup failure. Never retry selection.
                waiting.add(invoker);
                return;
            }
            if (!handled || !request || passive) {
                boolean invokerLogsMessage = logMessage(invoker);
                if (invokerLogsMessage && !logMessage && mayLogMessage) {
                    fluxzero = Fluxzero.getOptionally().orElse(null);
                    if (fluxzero != null) {
                        dispatchInterceptor.beforeExternalDispatch(
                                m.toMessage(), m.getMessageType(), m.getTopic());
                    }
                }
                boolean skipped = false;
                boolean deferredLog = false;
                try {
                    Object result = Invocation.performInvocation(invoker, invoker::invoke);
                    if (result instanceof Optional<?> optional) {
                        result = optional.orElse(null);
                    }
                    // A silent skip is final only after any asynchronous interceptor has also
                    // finished successfully. A failure must reach the caller before trying another handler.
                    boolean reported = invoker.wasSkipped();
                    var asynchronous = result instanceof CompletableFuture<?> stage && (reported || invoker.maySkip())
                            ? stage.toCompletableFuture() : null;
                    skipped = reported && (asynchronous == null
                            || asynchronous.isDone() && !asynchronous.isCompletedExceptionally());
                    if (skipped) {
                        return;
                    }
                    if (asynchronous != null) {
                        CompletableFuture<Object> response = responseFuture(asynchronous);
                        if (deferredCompletions == null) {
                            deferredCompletions = new ArrayList<>();
                        }
                        deferredLog = reported || invoker.isSkipPending() || invoker.wasSkipped();
                        if (request && !passive && deferredLog) {
                            waiting = new ArrayList<>();
                        }
                        deferredCompletions.add(new DeferredCompletion(asynchronous, response, invoker,
                                                                        invokerLogsMessage && deferredLog));
                        result = response;
                    }
                    if (!passive && !future.isDone()) {
                        if (result instanceof CompletableFuture<?>) {
                            future = ((CompletableFuture<Object>) result);
                        } else {
                            future.complete(result);
                        }
                    }
                } catch (Throwable e) {
                    if (passive) {
                        log.error("Passive handler {} failed to handle a {}", invoker, m.getPayloadClass(),
                                  e);
                    } else {
                        future.completeExceptionally(e);
                    }
                } finally {
                    if (!passive && !skipped) {
                        handled = true;
                    }
                    logMessage = logMessage || invokerLogsMessage && !deferredLog && !invoker.wasSkipped();
                }
            }
        }

        /*
            Tracking stand-ins of a synchronous test fixture that get a message a local handler already handled and
            logged. As tracked handlers, they cannot change the result of local handling.
         */
        private void invokeAfterLocalHandling(HandlerInvoker invoker) {
            try {
                Object result = Invocation.performInvocation(invoker, invoker::invoke);
                if (result instanceof CompletableFuture<?> asynchronous) {
                    asynchronous.whenComplete((ignored, e) -> {
                        if (e != null) {
                            log.error("Handler {} failed to handle a {}", invoker, m.getPayloadClass(), e);
                        }
                    });
                }
            } catch (Throwable e) {
                log.error("Handler {} failed to handle a {}", invoker, m.getPayloadClass(), e);
            }
        }

        private Optional<CompletableFuture<Object>> finish() {
            if (handled && logMessage && mayLogMessage) {
                var publisher = fluxzero == null ? Fluxzero.getOptionally().orElse(null) : fluxzero;
                recordPublication(m, logMessage(m, publisher) ? PUBLISHED : NOT_PUBLISHED);
            }
            if (deferredCompletions != null) {
                DeferredPublication publication = null;
                if (handled && mayLogMessage && !logMessage
                    && (hasWaitingHandlers() || deferredCompletions.stream().anyMatch(DeferredCompletion::logMessage))) {
                    publication = new DeferredPublication(m);
                }
                completeDeferred(publication);
                if (publication != null) {
                    publication.release();
                }
            }
            return handled ? Optional.of(future) : Optional.empty();
        }

        private boolean hasWaitingHandlers() {
            return waiting != null && !waiting.isEmpty();
        }

        private void completeDeferred(DeferredPublication publication) {
            var context = m.captureContext();
            for (var completion : deferredCompletions) {
                boolean resume = hasWaitingHandlers() && completion.response() == future;
                boolean mirror = publication != null && completion.logMessage();
                Runnable decided = publication != null && (mirror || resume) ? publication.retain() : () -> {};
                if (mirror) {
                    completion.invoker().onSkipDecision(context.wrap(() -> {
                        if (!completion.invoker().wasSkipped()) {
                            try {
                                publication.publish();
                            } catch (Throwable e) {
                                completion.response().completeExceptionally(e);
                            } finally {
                                decided.run();
                            }
                        } else if (!resume) {
                            decided.run();
                        }
                    }));
                }
                completion.source().whenComplete(context.wrap((result, error) -> {
                    var response = completion.response();
                    try {
                        if (error != null) {
                            response.completeExceptionally(error);
                        } else if (!completion.invoker().wasSkipped()) {
                            response.complete(result);
                        } else if (resume && !response.isDone()) {
                            var next = new LocalRun(m, publication != null);
                            m.runInNewBatch(() -> waiting.forEach(next::process));
                            next.forward(response, publication);
                        }
                    } catch (Throwable e) {
                        response.completeExceptionally(e);
                    } finally {
                        decided.run();
                    }
                }));
            }
        }

        private void forward(CompletableFuture<Object> response, DeferredPublication publication) {
            if (handled) {
                if (logMessage && publication != null) {
                    publication.publish();
                }
                if (deferredCompletions != null) {
                    completeDeferred(publication);
                }
                response.whenComplete((v, e) -> {
                    if (response.isCancelled()) {
                        future.cancel(true);
                    }
                });
                future.whenComplete((v, e) -> {
                    if (e == null) {
                        response.complete(v);
                    } else {
                        response.completeExceptionally(e);
                    }
                });
            }
        }
    }

    /** Passive handlers and successive responders share a single publication decision. */
    private final class DeferredPublication {
        private final DeserializingMessage message;
        private final Fluxzero publishingFluxzero = Fluxzero.getOptionally().orElse(null);
        private final AtomicBoolean mirrored = new AtomicBoolean();
        private final AtomicInteger pending = new AtomicInteger(1);
        private final CompletableFuture<Boolean> outcome = new CompletableFuture<>();
        private volatile boolean published;

        DeferredPublication(DeserializingMessage message) {
            this.message = message;
            recordPublication(message, outcome);
        }

        void publish() {
            if (mirrored.compareAndSet(false, true)) {
                published = logMessage(message, publishingFluxzero);
            }
        }

        Runnable retain() {
            pending.incrementAndGet();
            AtomicBoolean done = new AtomicBoolean();
            return () -> {
                if (done.compareAndSet(false, true)) {
                    release();
                }
            };
        }

        void release() {
            if (pending.decrementAndGet() == 0) {
                outcome.complete(published);
            }
        }
    }

    private CompletableFuture<Object> responseFuture(CompletableFuture<?> source) {
        return new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    source.cancel(mayInterruptIfRunning);
                }
                return cancelled;
            }
        };
    }

    private boolean logMessage(DeserializingMessage message, Fluxzero fluxzero) {
        if (fluxzero != null) {
            dispatchInterceptor.beforeExternalDispatch(message.toMessage(), message.getMessageType(), message.getTopic());
            SerializedMessage serialized = dispatchInterceptor.modifySerializedMessage(
                    message.getSerializedObject(), message.toMessage(), message.getMessageType(), message.getTopic());
            if (serialized != null && message.getMessageType() == MessageType.SCHEDULE) {
                /*
                    Schedules cannot be appended to the schedule log. A schedule that is due, stored under an ID of its
                    own, is published to that log by the Fluxzero Runtime right away. The ID keeps this copy apart from
                    the schedule itself, which a periodic handler may already have scheduled again. The copy is marked
                    as a record, so that a handler that receives it does not schedule a periodic payload once more.
                 */
                fluxzero.client().forNamespace(getConsumerNamespace(message)).getSchedulingClient().schedule(
                        Guarantee.NONE, new SerializedSchedule(
                                "%s@%s".formatted(message.getMessageId(), fluxzero.identityProvider().nextTechnicalId()),
                                IndexUtils.millisFromIndex(message.getIndex()),
                                serialized.withMetadata(serialized.getMetadata().with(
                                        Schedule.loggedLocallyMetadataKey, "true")), false));
                return true;
            }
            if (serialized != null) {
                var origin = AutomaticMetrics.localOrigin(message);
                if (origin != null && !origin.allowsLocalAppend(fluxzero)) {
                    return false;
                }
                var gateway = fluxzero.client().forNamespace(getConsumerNamespace(message))
                        .getGatewayClient(message.getMessageType(), message.getTopic());
                if (origin != null) {
                    return origin.append(gateway, Guarantee.NONE, serialized) != null;
                }
                gateway.append(Guarantee.NONE, serialized);
                return true;
            }
        }
        return false;
    }

    private static final CompletableFuture<Boolean> PUBLISHED = CompletableFuture.completedFuture(true);
    private static final CompletableFuture<Boolean> NOT_PUBLISHED = CompletableFuture.completedFuture(false);

    private record LocalPublication(CompletableFuture<Boolean> outcome) {
    }

    /**
     * Returns whether a {@link LocalHandler#logMessage() logging} local handler publishes the given message.
     * <p>
     * The result is {@code null} when no local handler handled the message with logging, and an incomplete future when
     * a handler defers that decision, for example until an asynchronous authorization check has completed.
     *
     * @param message the message offered to local handlers
     * @return the publication outcome, or {@code null}
     */
    public static CompletableFuture<Boolean> getLocalPublication(DeserializingMessage message) {
        return message.getContext(LocalPublication.class).map(LocalPublication::outcome).orElse(null);
    }

    /*
        Several registries may handle the same message, for instance in different consumer namespaces; the message is
        published when any of them logs it.
     */
    private static void recordPublication(DeserializingMessage message, CompletableFuture<Boolean> outcome) {
        CompletableFuture<Boolean> previous = getLocalPublication(message);
        message.putContext(LocalPublication.class, new LocalPublication(
                previous == null ? outcome : previous.thenCombine(outcome, Boolean::logicalOr)));
    }

    @Override
    public boolean canHandle(DeserializingMessage message) {
        return message.apply(m -> getLocalHandlers(m).stream().anyMatch(handler -> handler.getInvoker(m).isPresent()));
    }

    /**
     * Returns the full list of handlers that should be used to process the given message.
     * <p>
     * This may include a self-handler if the message is a request or schedule type.
     */
    protected List<Handler<DeserializingMessage>> getLocalHandlers(DeserializingMessage message) {
        if (!message.getMessageType().isRequest() && message.getMessageType() != MessageType.SCHEDULE) {
            return localHandlers;
        }
        return getLocalHandlers(message.getMessageType(), message.getPayloadClass());
    }

    private List<Handler<DeserializingMessage>> getLocalHandlers(MessageType messageType, Class<?> payloadClass) {
        if (!messageType.isRequest() && messageType != MessageType.SCHEDULE) {
            return localHandlers;
        }
        return selfHandlers.apply(payloadClass)
                .filter(ignored -> registeredClassHandlers.stream()
                        .noneMatch(handlerClass -> handlerClass.isAssignableFrom(payloadClass)))
                .filter(ignored -> standInHandlerTypes.isEmpty() || !standInHandlerTypes.contains(payloadClass))
                .map(h -> Stream.concat(localHandlers.stream(), Stream.of(h)).toList()).orElse(localHandlers);
    }

    /**
     * Describes how the local handlers of a message treat it.
     */
    public enum LocalHandling {
        /** No local handler handles the message. */
        NONE,
        /** Local handlers handle the message and keep it within this application. */
        LOCAL_ONLY,
        /** Local handlers handle the message and at least one of them {@link LocalHandler#logMessage() logs} it. */
        LOGGED
    }

    /**
     * Returns how local handlers would treat a schedule with the given payload type. The answer is derived from the
     * handler methods that may accept the payload, without resolving their parameters, so it neither loads state nor
     * depends on it: a local handler that turns out not to handle a schedule when it is due is still counted. Handlers
     * that stand in for tracked handlers, as in a synchronous TestFixture, are not local handlers.
     *
     * @param payloadType the payload type of the schedule
     * @return whether local handlers may handle such a schedule, and whether one of them logs it
     */
    public LocalHandling getScheduleHandling(Class<?> payloadType) {
        long version = handlerVersion.get();
        ScheduleHandling cached = scheduleHandling.get(payloadType);
        if (cached != null && cached.version() == version) {
            return cached.handling();
        }
        LocalHandling result = LocalHandling.NONE;
        for (Handler<DeserializingMessage> handler : getLocalHandlers(MessageType.SCHEDULE, payloadType)) {
            Class<?> target = handler.getTargetClass();
            if (target == null) {
                continue;
            }
            for (Method method : getAnnotatedMethods(target, HandleSchedule.class)) {
                if (!mayAcceptSchedule(method, payloadType)) {
                    continue;
                }
                // the same rule as ClientUtils.isLocalHandler, for a schedule of the given type
                Optional<LocalHandler> annotation = getLocalHandlerAnnotation(target, method);
                if (annotation.isEmpty() && !(target.equals(payloadType) && !ClientUtils.isSelfTracking(target, method))) {
                    continue;
                }
                if (annotation.map(LocalHandler::logMessage).orElse(false)) {
                    result = LocalHandling.LOGGED;
                    break;
                }
                result = LocalHandling.LOCAL_ONLY;
            }
            if (result == LocalHandling.LOGGED) {
                break;
            }
        }
        if (scheduleHandling.size() < maxPlanCacheSize) {
            scheduleHandling.put(payloadType, new ScheduleHandling(version, result));
        }
        return result;
    }

    private record ScheduleHandling(long version, LocalHandling handling) {}

    private static boolean mayAcceptSchedule(Method method, Class<?> payloadType) {
        HandleSchedule annotation = method.getAnnotation(HandleSchedule.class);
        if (annotation != null && annotation.allowedClasses().length > 0
            && Arrays.stream(annotation.allowedClasses()).noneMatch(c -> c.isAssignableFrom(payloadType))) {
            return false;
        }
        return method.getParameterCount() == 0 || method.getParameterTypes()[0].isAssignableFrom(payloadType);
    }

    /**
     * Determines whether a handler allows its message to be sent to the Fluxzero Runtime.
     */
    protected boolean logMessage(HandlerDescriptor invoker) {
        return getLocalHandlerAnnotation(invoker.getTargetClass(), invoker.getMethod())
                .map(LocalHandler::logMessage).orElse(false);
    }

    private record MessageHandlerInput(DeserializingMessage message) implements LocalHandlerInput {
        @Override
        public Object getPayload() {
            return message.getPayload();
        }

        @Override
        public DeserializingMessage getMessage() {
            return message;
        }

        @Override
        public MessageType getMessageType() {
            return message.getMessageType();
        }

        @Override
        public io.fluxzero.sdk.tracking.handling.authentication.User getUser(
                io.fluxzero.sdk.tracking.handling.authentication.UserProvider provider) {
            throw new UnsupportedOperationException("No dispatch user was captured");
        }

        @Override
        public boolean hasResolvedUser() {
            return false;
        }

        @Override
        public io.fluxzero.common.api.Metadata getMetadata() {
            return message.getMetadata();
        }

        @Override
        public boolean containsMetadata(String key) {
            return message.getMetadata().containsKey(key);
        }

        @Override
        public Long getIndex() {
            return message.getIndex();
        }

        @Override
        public Object invoke(HandlerMethodPlan<DeserializingMessage> plan) {
            return message.apply(m -> Invocation.performInvocation(plan, () -> plan.invoke(this)));
        }
    }

    private record DeferredCompletion(CompletableFuture<?> source, CompletableFuture<Object> response,
                                      HandlerInvoker invoker, boolean logMessage) {
    }

    private record PreparedLocalPlan(HandlerMethodPlan<DeserializingMessage> method) {
        private static final PreparedLocalPlan unsupported = new PreparedLocalPlan(null);
        private static final PreparedLocalPlan noMatch = new PreparedLocalPlan(null);
    }

    private record CachedPlan(Object key, PreparedLocalPlan plan) {
    }

    private record PlanVersion(long value) {
    }

    private record CombinedPlanKey(Object parent, Object handler) {
    }

    private record RawPlanCache(long version, Class<?> payloadClass, PreparedLocalPlan plan) {
    }
}
