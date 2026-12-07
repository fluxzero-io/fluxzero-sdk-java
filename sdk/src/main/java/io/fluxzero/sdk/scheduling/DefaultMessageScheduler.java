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

package io.fluxzero.sdk.scheduling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.ShutdownCoordinator;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.With;
import lombok.experimental.Delegate;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.SCHEDULE;
import static io.fluxzero.sdk.common.ClientUtils.isApplicationNamespace;
import static io.fluxzero.sdk.common.ClientUtils.setConsumerNamespace;
import static io.fluxzero.sdk.tracking.IndexUtils.indexFromTimestamp;

/**
 * Default implementation of the {@link MessageScheduler} interface.
 * <p>
 * This implementation uses a {@link SchedulingClient} to schedule and cancel scheduled messages. When a schedule has a
 * matching local handler, a {@link TaskScheduler} task wakes up at the deadline and invokes the local handler in-process.
 */
@lombok.extern.slf4j.Slf4j
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class DefaultMessageScheduler extends AbstractNamespaced<MessageScheduler>
        implements MessageScheduler, HasLocalHandlers {

    public DefaultMessageScheduler(Client client, Serializer serializer, DispatchInterceptor dispatchInterceptor,
                                   DispatchInterceptor deferredCommandDispatchInterceptor,
                                   UnaryOperator<DeserializingMessage> parentDataRestoration,
                                   TaskScheduler taskScheduler, HandlerRegistry localHandlerRegistry) {
        this(client, Guarantee.STORED, serializer, dispatchInterceptor, deferredCommandDispatchInterceptor,
             parentDataRestoration, taskScheduler, localHandlerRegistry);
    }

    /** Creates a scheduler with an explicit default delivery guarantee for its transport operations. */
    public DefaultMessageScheduler(Client client, Guarantee defaultGuarantee, Serializer serializer,
                                   DispatchInterceptor dispatchInterceptor,
                                   DispatchInterceptor deferredCommandDispatchInterceptor,
                                   UnaryOperator<DeserializingMessage> parentDataRestoration,
                                   TaskScheduler taskScheduler, HandlerRegistry localHandlerRegistry) {
        this(client, defaultGuarantee, null, serializer, dispatchInterceptor, deferredCommandDispatchInterceptor,
             parentDataRestoration, taskScheduler, localHandlerRegistry);
    }

    @With
    private final Client client;
    private Guarantee defaultGuarantee = Guarantee.STORED;
    private ShutdownCoordinator shutdownCoordinator;
    private final Serializer serializer;
    private final DispatchInterceptor dispatchInterceptor;
    private final DispatchInterceptor deferredCommandDispatchInterceptor;
    /** Restores selected protected parent fields for an ownership-only read view; never for dispatch. */
    private final UnaryOperator<DeserializingMessage> parentDataRestoration;
    private final TaskScheduler taskScheduler;
    @Delegate
    private final HandlerRegistry localHandlerRegistry;
    private final ConcurrentMap<String, LocalScheduleTask> localScheduleTasks = new ConcurrentHashMap<>();
    private final java.util.Map<String, DeadlineSlot> deadlineSlots = new java.util.HashMap<>();
    private final ConcurrentMap<String, DeliveryLock> localDeliveryLocks = new ConcurrentHashMap<>();
    private final ThreadLocal<Boolean> localHandlerRegistration = ThreadLocal.withInitial(() -> false);

    @Getter(lazy = true)
    private final SchedulingClient schedulingClient = client.getSchedulingClient();

    @Override
    protected MessageScheduler createForNamespace(String namespace) {
        return withClient(client.forNamespace(namespace));
    }

    @Override
    public CompletableFuture<Void> schedule(Schedule message, boolean ifAbsent, Guarantee guarantee) {
        return schedule(message, ifAbsent, guarantee, null);
    }

    private CompletableFuture<Void> schedule(Schedule message, boolean ifAbsent, Guarantee guarantee,
                                              ParentSelection commandParents) {
        Guarantee resolvedGuarantee = resolveGuarantee(guarantee);
        if (Entity.isLoading()) {
            return CompletableFuture.completedFuture(null);
        }
        Object originalPayload = message.getPayload();
        message = (Schedule) dispatchInterceptor.interceptDispatch(message, SCHEDULE, null, client.namespace());
        if (message == null) {
            return CompletableFuture.completedFuture(null);
        }
        SerializedMessage initial = message.serialize(serializer);
        var initialData = initial.getData();
        SerializedMessage serializedMessage = dispatchInterceptor.modifySerializedMessage(
                initial, message, SCHEDULE, null);
        if (serializedMessage == null) {
            return CompletableFuture.completedFuture(null);
        }
        dispatchInterceptor.monitorDispatch(message, SCHEDULE, null, client.namespace(), false);
        Fluxzero fluxzero = Fluxzero.getOptionally().orElse(null);
        Schedule scheduledMessage = message;
        Schedule ownershipMessage = message.withMetadata(serializedMessage.getMetadata());
        if (!Objects.equals(initialData, serializedMessage.getData())
            && !serializedMessage.getMetadata().containsKey(ScheduleParents.METADATA_KEY)
            && (commandParents != null && commandParents.declared()
                || message.getMetadata().containsKey(ScheduleParents.BINDINGS_KEY)
                || ScheduleParents.hasOwningDeclarations(message))) {
            var decoded = serializer.deserializeMessages(Stream.of(serializedMessage), SCHEDULE).limit(2).toList();
            if (decoded.size() != 1) {
                throw new IllegalStateException("Schedule ownership requires exactly one decoded payload");
            }
            ownershipMessage = ownershipMessage.withPayload(decoded.getFirst().getPayload());
        }
        boolean unchangedCommand = ownershipMessage.getPayload() == originalPayload
                || ownershipMessage.getPayload() instanceof ScheduledCommand next && originalPayload instanceof ScheduledCommand prior
                   && Objects.equals(next.getCommand(), prior.getCommand());
        var parents = commandParents != null && unchangedCommand
                      && !serializedMessage.getMetadata().containsKey(ScheduleParents.METADATA_KEY)
                ? commandParents.ids() : resolveParents(ownershipMessage,
                        commandParents != null && commandParents.declared()
                        || ownershipMessage.getMetadata().containsKey(ScheduleParents.BINDINGS_KEY));
        var serializedSchedule = new SerializedSchedule(message.getScheduleId(),
                                                        message.getDeadline().toEpochMilli(), serializedMessage, ifAbsent);
        CompletableFuture<Void> completion = AsyncCompletionScope.takeOwnership(() -> {
            if (parents.isEmpty()) {
                return getSchedulingClient().schedule(resolvedGuarantee, serializedSchedule);
            }
            return getSchedulingClient().bindScheduleParents(parents)
                    .thenCompose(ThreadLocalContext.capture().wrap(bindings -> {
                        var bound = serializedMessage.withMetadata(
                                ScheduleParents.bind(serializedMessage.getMetadata(), client.namespace(), bindings));
                        return AsyncCompletionScope.takeOwnership(() -> getSchedulingClient().scheduleBoundToParents(
                                resolvedGuarantee, bindings,
                                new SerializedSchedule(serializedSchedule.getScheduleId(), serializedSchedule.getTimestamp(),
                                                       bound, ifAbsent)));
                    }));
        });
        return AsyncCompletionScope.register(completion.whenComplete(ThreadLocalContext.capture().wrap((ignored, error) -> {
            if (error == null) {
                scheduleLocalDelivery(scheduledMessage, ifAbsent, fluxzero);
            }
        })));
    }

    private java.util.List<String> resolveParents(Schedule message, boolean previouslyOwnedCommand) {
        if (!message.getMetadata().containsKey(ScheduleParents.METADATA_KEY)
            && previouslyOwnedCommand && message.getPayload() instanceof ScheduledCommand command) {
            var decoded = serializer.deserializeMessages(Stream.of(command.getCommand()), COMMAND).limit(2).toList();
            if (decoded.size() != 1) {
                throw new IllegalStateException("Scheduled command ownership requires exactly one decoded command");
            }
            return ScheduleParents.resolve(decoded.getFirst().toMessage(), COMMAND, serializer, parentDataRestoration);
        }
        return ScheduleParents.resolve(message, SCHEDULE, serializer, parentDataRestoration);
    }

    private record ParentSelection(java.util.List<String> ids, boolean declared) {}

    @Override
    public java.util.function.Consumer<io.fluxzero.common.api.modeling.CommitModelsResult> registerDeadlineCommit(
            java.util.List<io.fluxzero.common.api.modeling.ModelDeadlineUpdate> updates) {
        java.util.Map<String, LocalScheduleTask> replacements = new java.util.LinkedHashMap<>();
        updates.stream().map(io.fluxzero.common.api.modeling.ModelDeadlineUpdate::previousScheduleId)
                .filter(Objects::nonNull).forEach(id -> replacements.put(id, null));
        Fluxzero fluxzero = Fluxzero.get();
        // Decode the prepared wire envelope before submission; no second dispatch pass and no postcommit RPC.
        for (var update : updates) {
            var serialized = update.schedule();
            if (serialized != null) {
                Schedule schedule = deserializeSchedule(serialized).orElseThrow(() ->
                        new IllegalStateException("Deadline schedule did not deserialize to a message"));
                replacements.put(serialized.getScheduleId(), shouldScheduleLocalDelivery(schedule)
                        ? new LocalScheduleTask(schedule, fluxzero) : null);
            }
        }
        synchronized (deadlineSlots) {
            replacements.keySet().forEach(id -> deadlineSlots.computeIfAbsent(id, ignored -> new DeadlineSlot()).pending++);
        }
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        return result -> {
            if (!completed.compareAndSet(false, true)) { return; }
            java.util.List<LocalScheduleTask> activate = new java.util.ArrayList<>();
            synchronized (deadlineSlots) {
                boolean accepted = result != null && result.isAccepted() && !result.isDuplicate();
                long index = accepted ? result.getUpdates().stream()
                        .mapToLong(io.fluxzero.common.api.modeling.ModelUpdate::getStateIndex).max().orElse(-1L) : -1L;
                replacements.forEach((id, task) -> {
                    DeadlineSlot slot = deadlineSlots.get(id);
                    if (accepted && index > slot.stateIndex) {
                        slot.stateIndex = index;
                        if (slot.task != null) {
                            try { slot.task.cancel(); }
                            catch (RuntimeException e) { log.warn("Could not cancel superseded local Model deadline timer", e); }
                        }
                        slot.task = task;
                        if (task != null) { activate.add(task); }
                    }
                    slot.pending--;
                    discardDeadlineSlot(id, slot);
                });
            }
            activate.forEach(this::armDeadlineTask);
        };
    }

    private void armDeadlineTask(LocalScheduleTask task) {
        try {
            // No inline handling while Model admission is held; the ordinary firing check remains in place.
            task.registration = taskScheduler.schedule(task.schedule.getDeadline(), task::run);
            synchronized (deadlineSlots) {
                DeadlineSlot slot = deadlineSlots.get(task.schedule.getScheduleId());
                if (slot == null || slot.task != task) { task.cancel(); }
            }
        } catch (RuntimeException e) {
            removeDeadlineTask(task);
            log.warn("Could not register local Model deadline delivery; durable scheduler delivery remains active", e);
        }
    }

    private static class DeadlineSlot {
        int pending;
        long stateIndex = -1L;
        LocalScheduleTask task;
    }

    private void discardDeadlineSlot(String id, DeadlineSlot slot) {
        if (slot.pending == 0 && slot.task == null) { deadlineSlots.remove(id); }
    }

    private boolean removeDeadlineTask(LocalScheduleTask task) {
        synchronized (deadlineSlots) {
            String id = task.schedule.getScheduleId();
            DeadlineSlot slot = deadlineSlots.get(id);
            if (slot == null || slot.task != task) { return false; }
            slot.task = null;
            discardDeadlineSlot(id, slot);
            return true;
        }
    }

    @Override
    public SerializedSchedule prepareDeadline(Schedule schedule, boolean command) {
        Schedule prepared = schedule;
        if (command) {
            Message intercepted = deferredCommandDispatchInterceptor.interceptDispatch(
                    schedule, COMMAND, null, client.namespace());
            if (intercepted == null) { throw new IllegalStateException("Deadline command was suppressed by dispatch"); }
            SerializedMessage serialized = deferredCommandDispatchInterceptor.modifySerializedMessage(
                    intercepted.serialize(serializer), intercepted, COMMAND, null);
            if (serialized == null) { throw new IllegalStateException("Deadline command was suppressed by serialization"); }
            prepared = schedule.withPayload(new ScheduledCommand(serialized))
                    .addMetadata("$commandType", schedule.getPayloadClass().getName());
        }
        Message intercepted = dispatchInterceptor.interceptDispatch(prepared, SCHEDULE, null, client.namespace());
        if (intercepted == null) { throw new IllegalStateException("Deadline schedule was suppressed by dispatch"); }
        SerializedMessage serialized = dispatchInterceptor.modifySerializedMessage(
                intercepted.serialize(serializer), intercepted, SCHEDULE, null);
        if (serialized == null) { throw new IllegalStateException("Deadline schedule was suppressed by serialization"); }
        serialized.setMessageId(schedule.getMessageId());
        return new SerializedSchedule(schedule.getScheduleId(), schedule.getDeadline().toEpochMilli(), serialized, false);
    }

    @Override
    public CompletableFuture<Void> scheduleCommand(Schedule schedule, boolean ifAbsent, Guarantee guarantee) {
        if (Entity.isLoading()) {
            return CompletableFuture.completedFuture(null);
        }
        var commandMessage = schedule.withMessageId(Fluxzero.currentIdentityProvider().nextTechnicalId());
        var intercepted = deferredCommandDispatchInterceptor.interceptDispatch(
                commandMessage, COMMAND, null, client.namespace());
        if (intercepted == null) {
            return CompletableFuture.completedFuture(null);
        }
        commandMessage = commandMessage.withPayload(intercepted.getPayload()).withMetadata(intercepted.getMetadata());
        SerializedMessage initialCommand = commandMessage.serialize(serializer);
        var initialCommandData = initialCommand.getData();
        SerializedMessage serializedCommand = deferredCommandDispatchInterceptor.modifySerializedMessage(
                initialCommand, commandMessage, COMMAND, null);
        if (serializedCommand == null) {
            return CompletableFuture.completedFuture(null);
        }
        Message ownershipCommand = commandMessage.withMetadata(serializedCommand.getMetadata());
        if (!Objects.equals(initialCommandData, serializedCommand.getData())
            && !serializedCommand.getMetadata().containsKey(ScheduleParents.METADATA_KEY)
            && ScheduleParents.hasOwningDeclarations(commandMessage)) {
            var decoded = serializer.deserializeMessages(Stream.of(serializedCommand), COMMAND).limit(2).toList();
            if (decoded.size() != 1) {
                throw new IllegalStateException("Scheduled command ownership requires exactly one decoded command");
            }
            ownershipCommand = decoded.getFirst().toMessage();
        }
        var parents = ScheduleParents.resolve(ownershipCommand,
                                              COMMAND, serializer, parentDataRestoration);
        var wrapped = schedule.withPayload(new ScheduledCommand(serializedCommand))
                .addMetadata("$commandType", schedule.getPayloadClass().getName());
        wrapped = wrapped.withMetadata(wrapped.getMetadata().without(ScheduleParents.METADATA_KEY)
                                               .without(ScheduleParents.BINDINGS_KEY).without(ScheduleParents.NAMESPACE_KEY));
        for (String key : java.util.List.of(ScheduleParents.METADATA_KEY,
                                           ScheduleParents.BINDINGS_KEY, ScheduleParents.NAMESPACE_KEY)) {
            if (serializedCommand.getMetadata().containsKey(key)) {
                wrapped = wrapped.addMetadata(key, serializedCommand.getMetadata().get(key));
            }
        }
        return schedule(wrapped, ifAbsent, guarantee,
                        new ParentSelection(parents, ScheduleParents.hasOwningDeclarations(ownershipCommand)));
    }

    @Override
    public void cancelSchedule(@NonNull Object scheduleId) {
        AsyncCompletionScope.register(cancelSchedule(scheduleId, defaultGuarantee));
    }

    // Framework cancellation retains the historical SENT acknowledgement boundary.
    void cancelScheduleAndWait(Object scheduleId) {
        cancelScheduleAndWait(scheduleId, Guarantee.SENT);
    }

    private void cancelScheduleAndWait(Object scheduleId, Guarantee guarantee) {
        try {
            AsyncCompletionScope.await(() -> cancelSchedule(scheduleId, guarantee));
        } catch (Exception e) {
            throw new SchedulerException(String.format("Failed to cancel schedule with id %s", scheduleId), e);
        }
    }

    private CompletableFuture<Void> cancelSchedule(Object scheduleId, Guarantee guarantee) {
        try {
            if (Entity.isLoading()) {
                return CompletableFuture.completedFuture(null);
            }
            cancelLocalDelivery(scheduleId.toString());
            return getSchedulingClient().cancelSchedule(scheduleId.toString(), guarantee);
        } catch (Exception e) {
            throw new SchedulerException(String.format("Failed to cancel schedule with id %s", scheduleId), e);
        }
    }

    @Override
    public Optional<Schedule> getSchedule(@NonNull Object scheduleId) {
        return Optional.ofNullable(getSchedulingClient().getSchedule(scheduleId.toString()))
                .flatMap(this::deserializeSchedule);
    }

    private Optional<Schedule> deserializeSchedule(SerializedSchedule schedule) {
        return serializer.deserializeMessages(Stream.of(schedule.getMessage()), SCHEDULE).findFirst()
                .map(DeserializingMessage::toMessage).map(message -> new Schedule(message.getPayload(),
                        message.getMetadata(), message.getMessageId(), message.getTimestamp(), schedule.getScheduleId(),
                        Instant.ofEpochMilli(schedule.getTimestamp())));
    }

    /**
     * Dispatches the schedule to local handlers and waits for an available handling result; handler failures
     * propagate to the caller.
     */
    @SneakyThrows
    public void handleLocally(Schedule schedule) {
        var result = localHandlerRegistry.handle(deserializingMessage(schedule));
        if (result.isPresent()) {
            result.get().get();
        }
    }

    @Override
    public Registration registerHandler(Object target) {
        return registerLocalHandler(() -> HasLocalHandlers.super.registerHandler(target));
    }

    @Override
    public Registration registerHandler(Object target, HandlerFilter handlerFilter) {
        return registerLocalHandler(() -> localHandlerRegistry.registerHandler(target, handlerFilter));
    }

    protected void scheduleLocalDelivery(Schedule schedule, boolean ifAbsent, Fluxzero fluxzero) {
        if (!shouldScheduleLocalDelivery(schedule)) {
            return;
        }
        Optional<Schedule> storedSchedule = getSchedule(schedule.getScheduleId());
        if (ifAbsent && storedSchedule.filter(s -> sameScheduledMessage(s, schedule)).isEmpty()) {
            return;
        }
        Schedule localSchedule = storedSchedule.orElse(schedule);
        LocalScheduleTask task = new LocalScheduleTask(localSchedule, fluxzero);
        LocalScheduleTask previous = localScheduleTasks.put(schedule.getScheduleId(), task);
        if (previous != null) {
            previous.cancel();
        }
        try {
            task.registration = taskScheduler.schedule(localSchedule.getDeadline(), task::run);
            if (localScheduleTasks.get(schedule.getScheduleId()) != task) {
                task.cancel();
            }
            if (!localHandlerRegistration.get()) {
                runIfExpired(task, localSchedule);
            }
        } catch (RuntimeException | Error e) {
            localScheduleTasks.remove(schedule.getScheduleId(), task);
            throw e;
        }
    }

    protected void runIfExpired(LocalScheduleTask task, Schedule schedule) {
        if (!schedule.getDeadline().isAfter(taskScheduler.clock().instant())) {
            try {
                task.run();
            } finally {
                task.cancel();
            }
        }
    }

    protected Registration registerLocalHandler(Supplier<Registration> registration) {
        Boolean previous = localHandlerRegistration.get();
        localHandlerRegistration.set(true);
        boolean registered = false;
        try {
            Registration result = registration.get();
            registered = true;
            return result;
        } finally {
            localHandlerRegistration.set(previous);
            if (registered && !previous) {
                taskScheduler.executeExpiredTasks();
            }
        }
    }

    protected boolean shouldScheduleLocalDelivery(Schedule schedule) {
        return localHandlerRegistration.get()
               || localHandlerRegistry.hasLocalHandlers()
               || localHandlerRegistry.canHandle(deserializingMessage(schedule));
    }

    protected void cancelLocalDelivery(String scheduleId) {
        Optional.ofNullable(localScheduleTasks.remove(scheduleId)).ifPresent(LocalScheduleTask::cancel);
        synchronized (deadlineSlots) {
            DeadlineSlot slot = deadlineSlots.get(scheduleId);
            if (slot != null && slot.task != null) {
                slot.task.cancel();
                slot.task = null;
                discardDeadlineSlot(scheduleId, slot);
            }
        }
    }

    protected void handleLocalSchedule(LocalScheduleTask task) {
        Fluxzero fluxzero = Optional.ofNullable(task.fluxzero).or(() -> Fluxzero.getOptionally()).orElse(null);
        Runnable localHandling = () -> {
            // A delayed ordinary schedule callback may have picked up this same committed deadline envelope.
            // Serialize only the read/cancel preflight for that ID; user code runs outside the lock.
            Schedule selected = withLocalDeliveryLock(task.schedule.getScheduleId(), () -> {
                String id = task.schedule.getScheduleId();
                boolean managed;
                boolean overlappingDeadline;
                synchronized (deadlineSlots) {
                    DeadlineSlot slot = deadlineSlots.get(id);
                    managed = slot != null && slot.task == task;
                    overlappingDeadline = slot != null;
                }
                if (!localScheduleTasks.remove(id, task) && !managed) { return null; }
                Schedule current;
                try {
                    current = getSchedule(id).filter(value -> managed
                            ? sameScheduledMessage(value, task.schedule) : sameSchedule(value, task.schedule)).orElse(null);
                } catch (RuntimeException | Error failure) {
                    if (managed) { removeDeadlineTask(task); }
                    throw failure;
                }
                if (managed && current != null && !current.getDeadline().equals(task.schedule.getDeadline())
                        && current.getDeadline().isAfter(taskScheduler.clock().instant())) {
                    // JDBC clamps overdue writes to its storage clock. Learn that adjustment only at delivery,
                    // and retain the same ordering slot while waiting for the concrete stored time.
                    synchronized (deadlineSlots) {
                        DeadlineSlot slot = deadlineSlots.get(id);
                        if (slot == null || slot.task != task) { return null; }
                        task.schedule = current;
                    }
                    armDeadlineTask(task);
                    return null;
                }
                if (managed && !removeDeadlineTask(task)) { return null; }
                if (current == null || !localHandlerRegistry.canHandle(deserializingMessage(current))) { return null; }
                try {
                    getSchedulingClient().cancelSchedule(id, managed || overlappingDeadline ? Guarantee.STORED : Guarantee.NONE).get();
                    return current;
                } catch (Exception e) {
                    throw new SchedulerException("Failed to handle local schedule with id " + id, e);
                }
            });
            if (selected != null) {
                try { handleLocally(selected); }
                catch (Exception e) {
                    throw new SchedulerException("Failed to handle local schedule with id " + selected.getScheduleId(), e);
                }
            }
        };
        if (shutdownCoordinator == null) {
            if (fluxzero == null) {
                localHandling.run();
            } else {
                fluxzero.execute(fc -> localHandling.run());
            }
        } else {
            shutdownCoordinator.handleScheduled(fluxzero == null ? localHandling
                    : () -> fluxzero.execute(fc -> localHandling.run()));
        }
    }

    private static class DeliveryLock { int users; }

    private <T> T withLocalDeliveryLock(String id, Supplier<T> action) {
        DeliveryLock lock = localDeliveryLocks.compute(id, (ignored, current) -> {
            DeliveryLock result = current == null ? new DeliveryLock() : current;
            result.users++;
            return result;
        });
        try {
            synchronized (lock) { return action.get(); }
        } finally {
            localDeliveryLocks.compute(id, (ignored, current) -> --current.users == 0 ? null : current);
        }
    }

    protected DeserializingMessage deserializingMessage(Schedule schedule) {
        var serializedMessage = schedule.serialize(serializer);
        serializedMessage.setIndex(indexFromTimestamp(schedule.getDeadline()));
        return setConsumerNamespace(new DeserializingMessage(
                serializedMessage, type -> serializer.convert(schedule.getPayload(), type), SCHEDULE, null, serializer),
                isApplicationNamespace(client) ? null : client.namespace());
    }

    protected boolean sameSchedule(Schedule left, Schedule right) {
        return sameScheduledMessage(left, right)
               && Objects.equals(left.getDeadline(), right.getDeadline());
    }

    protected boolean sameScheduledMessage(Schedule left, Schedule right) {
        return Objects.equals(left.getScheduleId(), right.getScheduleId())
               && Objects.equals(left.getMessageId(), right.getMessageId());
    }

    protected class LocalScheduleTask {
        private volatile Schedule schedule;
        private final Fluxzero fluxzero;
        private volatile Registration registration = Registration.noOp();

        protected LocalScheduleTask(Schedule schedule, Fluxzero fluxzero) {
            this.schedule = schedule;
            this.fluxzero = fluxzero;
        }

        protected void run() {
            handleLocalSchedule(this);
        }

        protected void cancel() {
            registration.cancel();
        }
    }

    /** Configures the concrete application delivery default before first use; namespace copies inherit it. */
    public DefaultMessageScheduler withDefaultGuarantee(Guarantee guarantee) {
        if (java.util.Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        return this;
    }

    /** Configures the owning application's opt-in admission before local schedule cancellation. */
    public DefaultMessageScheduler withShutdownCoordinator(
            ShutdownCoordinator shutdown) {
        this.shutdownCoordinator = shutdown;
        return this;
    }

    private Guarantee resolveGuarantee(Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
    }
}
