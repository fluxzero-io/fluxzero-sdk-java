/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.modeling.GetModelChange;
import io.fluxzero.common.api.modeling.GetModelChangeResult;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.ModelRelationshipRead;
import io.fluxzero.common.api.modeling.ModelUpdate;
import io.fluxzero.common.api.modeling.ModelUpdateKind;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.modeling.ModelRelationshipQueries;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.ModelCommitBatchingClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository.Commit;
import io.fluxzero.sdk.persisting.repository.ModelAncestorResolver;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor.DiscardedEventValues;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import io.fluxzero.sdk.tracking.handling.validation.Validator;
import lombok.With;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The single lifecycle owner for independent-model evaluation and commits.
 *
 * <p>Every automatic, explicit, graph, collection and retry request enters this pipeline. Payload-specific behavior is
 * supplied by immutable {@link MutationPlan model definitions}; batch-local ordering is delegated exclusively to
 * {@link ModelBatchScope}; and the repository owns wire preparation and authoritative commit completion.</p>
 */
@Slf4j
final class ModelPipeline {
    static final Executor ASYNC_EXECUTOR = io.fluxzero.common.ObjectUtils.newWorkerExecutor("fluxzero-model-async-");
    private static final CompletableFuture<Void> COMPLETED_VOID =
            CompletableFuture.completedFuture(null);
    /** With more commits since its boundary, a failed evaluation runs again without knowing what they changed. */
    private static final int MISSED_COMMITS_MAX_SIZE = 256;
    /** The message types whose payload the application validates before it invokes a handler. */
    private static final Set<MessageType> VALIDATED_BEFORE_HANDLING =
            Set.of(MessageType.COMMAND, MessageType.QUERY, MessageType.CUSTOM);
    /** The validated payload of the local invocation that started an asynchronous update. */
    private static final ThreadLocal<Object> startedWithPayload = ThreadLocalContext.create();

    private final DefaultModelRepository repository;
    private final EventStoreClient eventStoreClient;
    private final DeadlinePlan deadlines;
    private final ParentConstraintPlan parentConstraints;
    private final Commit repositoryCommit;
    private final ModelConflictPolicy conflictPolicy;
    private final ModelConflictResolver conflictResolver;
    private final int maxConflictRetries;
    private final ModelBatchScope.BatchLifecycle batchLifecycle;
    private final boolean awaitAfterHandlerCommitsBeforeResults;
    private final Serializer serializer;
    private final MutationPlan.Compiler compiler;
    private final BiFunction<Class<?>, Class<?>, MutationPlan> definitions;
    private final Consumer<Collection<Class<?>>> subtypes;
    private final java.util.function.BooleanSupplier localHandlingEnabled;
    private final ModelCommitAdmission commitAdmission = new ModelCommitAdmission();
    private volatile Validator payloadValidator;

    ModelPipeline(
            DefaultModelRepository repository,
            EventStoreClient eventStoreClient,
            Serializer serializer,
            Serializer snapshotSerializer,
            DocumentSerializer documentSerializer,
            DispatchInterceptor eventDispatchInterceptor,
            String source,
            ModelConflictPolicy conflictPolicy,
            ModelConflictResolver conflictResolver,
            int maxConflictRetries,
            GraphProjectionCompletion graphProjectionCompletion,
            MutationPlan.Compiler compiler,
            BiFunction<Class<?>, Class<?>, MutationPlan> definitions,
            Consumer<Collection<Class<?>>> subtypes,
            java.util.function.BooleanSupplier localHandlingEnabled,
            Supplier<List<Class<?>>> contextualDeadlineTypes,
            Supplier<List<Class<?>>> knownModelTypes,
            java.util.function.IntSupplier knownModelTypeCount) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.deadlines = new DeadlinePlan(repository, serializer, contextualDeadlineTypes);
        this.parentConstraints = new ParentConstraintPlan(repository, knownModelTypes, knownModelTypeCount);
        this.serializer = Objects.requireNonNull(serializer, "serializer");
        this.eventStoreClient = Objects.requireNonNull(eventStoreClient, "eventStoreClient");
        this.conflictPolicy = ModelConflictPolicy.resolve(conflictPolicy);
        this.conflictResolver = Objects.requireNonNull(conflictResolver, "conflictResolver");
        if (maxConflictRetries < 0) {
            throw new IllegalArgumentException("Maximum model conflict retries must not be negative");
        }
        this.maxConflictRetries = maxConflictRetries;
        this.compiler = Objects.requireNonNull(compiler, "compiler");
        this.definitions = Objects.requireNonNull(definitions, "definitions");
        this.subtypes = Objects.requireNonNull(subtypes, "subtypes");
        this.localHandlingEnabled = Objects.requireNonNull(localHandlingEnabled, "localHandlingEnabled");
        this.awaitAfterHandlerCommitsBeforeResults =
                io.fluxzero.sdk.configuration.ApplicationProperties.getBooleanProperty(
                        ModelCommitPolicy.AWAIT_AFTER_HANDLER_COMMITS_BEFORE_RESULTS_PROPERTY, true);
        this.repositoryCommit = repository.new Commit(
                eventStoreClient, serializer, documentSerializer,
                eventDispatchInterceptor, source, snapshotSerializer,
                graphProjectionCompletion);
        this.batchLifecycle = new ModelBatchScope.BatchLifecycle(
                repositoryCommit::beginReadyBatch, repositoryCommit::beginBatch);
    }

    Handler<DeserializingMessage> handler(Class<?> trackingTarget) {
        return new CommitHandler(trackingTarget);
    }

    private boolean canAutomaticallyHandle(DeserializingMessage message) {
        return message.getMessageType() == MessageType.COMMAND
               && definitionFor(message.getPayloadClass()).automatic();
    }

    private ModelCommitPolicy commitPolicyFor(Class<?> payloadType) {
        return definitionFor(payloadType).commitPolicy();
    }

    private boolean hasModelApplies(Class<?> payloadType) {
        return definitionFor(payloadType).commit();
    }

    private MutationPlan definitionFor(Class<?> payloadType) {
        return definitions.apply(payloadType, null);
    }

    private MutationPlan definitionFor(DeserializingMessage message) {
        return definitions.apply(message.getPayloadClass(), message.getContext(ExplicitModelTarget.class)
                .map(ExplicitModelTarget::modelType).orElse(null));
    }

    public CompletableFuture<Void> assertAndApply(Message update) {
        if (ImmutableRoot.isReplayingModel()) { return COMPLETED_VOID; }
        requireNoAtomicCallback();
        requireReplayableGraph(update);
        CompletableFuture<Void> joined = joinActiveEvaluation(update, null, true);
        if (joined != null) { return joined; }
        if (isStored(update)) { return COMPLETED_VOID; }
        // The mutation may read a newer state than a current Graph that was shared earlier in this message.
        repository.endCurrentGraphSharing();
        if (update.getPayload() instanceof AtomicGraphUpdate<?> operation) {
            return atomicGraphUpdate(operation, update);
        }
        if (update.getPayload() instanceof ChangeSet.Evaluation changes) {
            return assertAndApply(stagedChanges(update, changes), null, -1);
        }
        return assertAndApply(update, null, -1);
    }

    /** Whether this is a Graph of which every change was already stored when it was made. */
    private static boolean isStored(Message update) {
        return update.getPayload() instanceof GraphView<?> graph && graph.stored();
    }

    /** Prepares an update for its evaluation; without a target it selects its own Models. */
    private DeserializingMessage message(Message update, ExplicitModelTarget target, boolean rules) {
        DeserializingMessage result = Commit.EventCause.mark(
                new DeserializingMessage(update, MessageType.COMMAND, serializer));
        if (target != null) { result.putContext(ExplicitModelTarget.class, target); }
        return rules ? result
                : result.putContext(ModelReducer.WithoutRules.class, ModelReducer.WithoutRules.INSTANCE);
    }

    /** Prepares the changes that were staged in a Graph, which are checked or committed together. */
    private DeserializingMessage stagedChanges(Message source, ChangeSet.Evaluation changes) {
        List<DeserializingMessage> messages = new ArrayList<>(changes.actions().size());
        for (ChangeSet.Action action : changes.actions()) {
            messages.add(message(action.message(), action.mutation() != null ? null
                    : new ExplicitModelTarget(action.modelId(), action.modelType()), action.rules()));
        }
        DeserializingMessage result = Commit.EventCause.mark(new DeserializingMessage(source, MessageType.COMMAND, serializer))
                .putContext(ChangeSet.Steps.class, new ChangeSet.Steps(changes, messages, false));
        return changes.values().isEmpty() ? result
                : result.putContext(LocalValues.class, new LocalValues(changes.values()));
    }

    /**
     * Adds an update that an {@code @Apply} method starts to the evaluation that runs it. As a separate commit it would
     * stay when the evaluated update is refused, be repeated when that is retried, conflict with what that read, and be
     * stored by a check.
     *
     * @return null if the update is not started by an {@code @Apply} method, and is a commit of its own
     */
    private CompletableFuture<Void> joinActiveEvaluation(Message update, ExplicitModelTarget target, boolean rules) {
        CommitAttempt.NestedUpdates updates = CommitAttempt.nestedUpdates(repository);
        if (updates == null) { return null; }
        if (updates.purpose() == CommitAttempt.NestedUpdates.Purpose.REPLAY) { return COMPLETED_VOID; }
        try {
            if (rules) { assertValid(update); }
            DeserializingMessage message = message(update, target, rules);
            // An apply that a rule runs after the substeps of a check cannot add one: it is checked right away.
            if (!updates.add(message)) {
                ModelReducer.assertWithin(message, CommitAttempt.currentReadContext(repository));
            }
            return COMPLETED_VOID;
        } catch (Throwable failure) {
            if (!updates.refuse(failure)) { throw failure; }
            return CompletableFuture.failedFuture(failure);
        }
    }

    private void requireReplayableGraph(Message update) {
        Graphs.requireNotStaged(update.getPayload());
        if (update.getPayload() instanceof Graph<?> graph && Graphs.isApplyResult(graph)
            && CommitAttempt.currentReadContext(repository) != null) {
            throw new IllegalStateException(
                    "@InterceptApply cannot commit the result of Graph.apply; return the update payload instead.");
        }
    }

    private <T> CompletableFuture<Void> atomicGraphUpdate(AtomicGraphUpdate<T> operation, Message update) {
        DeserializingMessage message = message(update, null, true);
        try {
            if (!repository.sharesReadContext(operation.repository)) {
                throw new UnsupportedOperationException(
                        "Atomic Graph updates require the application's configured Model namespace; "
                        + "a consumer namespace override is not supported");
            }
            CommitLoader loader = new CommitLoader(null);
            loader.durableOnly = true;
            loader.requiresStorageBoundary = true;
            CommitAttempt context = loader.resolveGraph(operation.modelId, operation.modelType, null, Map.of()).context();
            CommitAttempt evaluation;
            try {
                evaluation = validateCascadingAssertions(expandCascadeDeletes(operation.evaluate(context, loader, message), message));
            } catch (Exception failure) {
                Exception translated = repository.preparationFailure(
                        message.getMessageId(), context.readStateIndex(), failure);
                if (translated != failure && translated instanceof ModelCommitConflictException conflict) {
                    operation.preparationConflict = conflict;
                }
                throw translated;
            }
            var prepared = new java.util.concurrent.atomic.AtomicReference<>(repositoryCommit.prepare(
                    message.getMessageId(), evaluation, ModelConflictPolicy.FAIL));
            var captured = ThreadLocalContext.capture();
            return repositoryCommit.trackLocalCommit(evaluation, message, false,
                    () -> commitAtomicPrepared(evaluation, prepared, captured, null)).thenAccept(result -> {
                CommitModelsResult committed = result.orElseThrow(() ->
                        new IllegalStateException("An atomic Graph update must submit a checked revision"));
                if (!committed.isAccepted()) {
                    repository.invalidateModels(evaluation.readModelIds());
                    operation.rejected = new ModelCommitConflictException(committed);
                    throw operation.rejected;
                }
                operation.after = repository.committedGraph(
                        prepared.get(), committed, operation.modelId, operation.previous);
            });
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private CompletableFuture<Optional<CommitModelsResult>> commitAtomicPrepared(
            CommitAttempt evaluation, java.util.concurrent.atomic.AtomicReference<Commit.Outcome> prepared,
            ThreadLocalContext.Snapshot context, DiscardedEventValues previous) {
        Commit.Outcome attempt = prepared.get();
        if (previous != null) { previous.submitting(attempt.commit()); }
        return repositoryCommit.commitPrepared(attempt, null, -1).thenCompose(result -> {
            if (result.isEmpty()) { return CompletableFuture.completedFuture(result); }
            var discarded = discardedValues(previous, evaluation, attempt, result.get());
            var completion = result.get().getDeadlineReevaluationTime() == null
                    ? CompletableFuture.completedFuture(result) : invoke(context, () -> {
                evaluation.reevaluateDeadlines(result.get().getDeadlineReevaluationTime());
                prepared.set(repositoryCommit.prepareDeadlineReevaluation(
                        prepared.get().commit().getCommitId(), prepared.get(), evaluation));
                return commitAtomicPrepared(evaluation, prepared, context, discarded);
            }, "Atomic deadline reevaluation returned null", !localHandlingEnabled.getAsBoolean());
            return previous == null && discarded != null ? discarded.finish(completion) : completion;
        });
    }

    private void requireNoAtomicCallback() {
        CommitAttempt.requireNoAtomicCallback(repository);
    }

    /** Executes an update against one explicitly selected persisted model. */
    public CompletableFuture<Void> assertAndApply(
            Message update, String modelId, Class<?> modelType) {
        return commit(update, modelId, modelType, true);
    }

    /**
     * Executes an update against one explicitly selected persisted model without the rules that could refuse it: its
     * assertions, those of Models, and the constraints of its payload. Everything else is as in
     * {@link #assertAndApply(Message, String, Class)}.
     */
    public CompletableFuture<Void> apply(Message update, String modelId, Class<?> modelType) {
        return commit(update, modelId, modelType, false);
    }

    private CompletableFuture<Void> commit(Message update, String modelId, Class<?> modelType, boolean rules) {
        if (ImmutableRoot.isReplayingModel()) { return COMPLETED_VOID; }
        requireNoAtomicCallback();
        requireReplayableGraph(update);
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(modelType, "modelType");
        ExplicitModelTarget target = new ExplicitModelTarget(modelId, modelType);
        CompletableFuture<Void> joined = joinActiveEvaluation(update, target, rules);
        if (joined != null) { return joined; }
        if (rules) {
            try {
                assertValid(update);
            } catch (Throwable failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
        return assertAndApply(message(update, target, rules), null, -1);
    }

    /**
     * Executes independent updates concurrently and batches only the transport of commits that become ready together.
     * Each update keeps its own commit, conflict handling, and durability completion.
     */
    public CompletableFuture<Void> assertAndApplyAll(List<Message> updates) {
        if (ImmutableRoot.isReplayingModel()) { return COMPLETED_VOID; }
        requireNoAtomicCallback();
        Objects.requireNonNull(updates, "updates");
        List<Message> messages = updates.stream()
                .map(update -> Objects.requireNonNull(update, "update"))
                .filter(update -> !isStored(update)).toList();
        messages.forEach(this::requireReplayableGraph);
        if (messages.isEmpty()) {
            return COMPLETED_VOID;
        }
        if (CommitAttempt.ownsNestedUpdates(repository)) {
            return CompletableFuture.allOf(messages.stream().map(update -> joinActiveEvaluation(update, null, true))
                                                   .toArray(CompletableFuture[]::new));
        }
        CommitAttempt.beforeEffect();
        ModelCommitBatchingClient.ModelCommitBatch transportBatch =
                repositoryCommit.beginReadyBatch();
        ThreadLocalContext.Snapshot context = ThreadLocalContext.capture();
        List<CompletableFuture<CompletableFuture<Void>>> starts =
                new ArrayList<>(messages.size());
        for (int index = 0; index < messages.size(); index++) {
            Message update = messages.get(index);
            int slot = index;
            starts.add(CompletableFuture.supplyAsync(
                    context.wrap(() -> assertAndApply(
                            update, transportBatch, slot)),
                    task -> Thread.ofVirtual()
                            .name("Fluxzero-model-commit").start(task)));
        }
        return CompletableFuture.allOf(starts.toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
            if (transportBatch != null) {
                transportBatch.flush();
            }
            return CompletableFuture.allOf(starts.stream()
                    .map(CompletableFuture::join)
                    .toArray(CompletableFuture[]::new));
        });
    }

    private CompletableFuture<Void> assertAndApply(
            Message update,
            ModelCommitBatchingClient.ModelCommitBatch transportBatch,
            int transportSlot) {
        try {
            assertValid(update);
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
        return assertAndApply(message(update, null, true), transportBatch, transportSlot);
    }

    private CompletableFuture<Void> assertAndApply(
            DeserializingMessage message,
            ModelCommitBatchingClient.ModelCommitBatch transportBatch,
            int transportSlot) {
        try {
            return execute(
                    new ExecutionRequest(message, transportBatch, transportSlot, Mode.LIVE), null)
                    .thenApply(ignored -> null);
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Checks the constraints of an update that application code hands to the pipeline. A handled request was validated
     * before its handler ran, so applying that same payload does not validate it again. Stored events and Graph
     * operations are not requests and are never validated here.
     */
    private void assertValid(Message update) {
        Validator validator = payloadValidator;
        Object payload = update.getPayload();
        if (validator == null || payload == null || payload instanceof Graph<?> || Entity.isLoading()) {
            return;
        }
        if (payload != validatedPayload() && payload != startedWithPayload.get()) {
            ValidationUtils.assertValid(payload, validator);
        }
    }

    /** The payload of the request that this thread is handling, or null. */
    private static Object validatedPayload() {
        DeserializingMessage handled = DeserializingMessage.getCurrent();
        return handled != null && VALIDATED_BEFORE_HANDLING.contains(handled.getMessageType())
               && handled.isDeserialized() ? handled.getPayload() : null;
    }

    /**
     * Captures the context for updates that continue on another thread. A payload-first local invocation is confined
     * to its own thread, so the payload it validated is passed on separately.
     */
    static ThreadLocalContext.Snapshot captureUpdateContext() {
        // The other thread does not know the evaluation that starts these updates.
        CommitAttempt.beforeEffect();
        Object payload = DeserializingMessage.hasThreadLocalContext() ? null : validatedPayload();
        Object previous = startedWithPayload.get();
        if (payload == null || payload == previous) { return ThreadLocalContext.capture(); }
        startedWithPayload.set(payload);
        try {
            return ThreadLocalContext.capture();
        } finally {
            if (previous == null) { startedWithPayload.remove(); } else { startedWithPayload.set(previous); }
        }
    }

    /** Enables constraint checks for explicit updates; without a validator the application disabled them. */
    void payloadValidator(Validator validator) { payloadValidator = validator; }

    /**
     * Checks whether the update would be accepted, without committing model changes: constraints, apply interceptors,
     * immediate model assertions, the state its applies require and the constraints on parents. Applies only compute
     * their result in memory. Assertions that run after the handler are excluded.
     * Regular command handlers and command handler decorators are deliberately bypassed.
     * <p>
     * While a Model is rebuilt this checks nothing, and an explicit update commits nothing. Its stored event was
     * accepted before, and what its apply updated then is stored already. Checking again would read later state, or
     * rebuild the same Model without end; committing again would let a read change stored state.
     *
     * @param update model assertion message
     * @return completion of the validation-only evaluation
     */
    public CompletableFuture<Void> assertLegal(Message update) {
        return assertLegal(update, null);
    }

    /**
     * Checks an update of one explicitly selected Model, as {@link #assertAndApply(Message, String, Class)} would
     * execute it. Values that the Graph changed in memory take the place of the stored ones.
     */
    public CompletableFuture<Void> assertLegal(Message update, Graph<?> target) {
        if (ImmutableRoot.isReplayingModel()) { return COMPLETED_VOID; }
        // An @Apply can catch a refusal, but the check does not run again when the Model is rebuilt.
        ApplyReads.noteOther();
        try {
            if (update.getPayload() instanceof ChangeSet.Evaluation changes) {
                changes.actions().stream().filter(action -> action.rules() && action.mutation() == null)
                        .forEach(action -> assertValid(action.message()));
                return execute(new ExecutionRequest(stagedChanges(update, changes), null, -1, Mode.ASSERT), null)
                        .thenApply(ignored -> null);
            }
            if (update.getPayload() instanceof ChangeSet.Computation computation) {
                computation.result().evaluated(compute(computation), false);
                return COMPLETED_VOID;
            }
            assertValid(Objects.requireNonNull(update, "update"));
            DeserializingMessage message =
                    new DeserializingMessage(update, MessageType.COMMAND, serializer);
            if (target != null) {
                message = message.putContext(ExplicitModelTarget.class, new ExplicitModelTarget(
                        target.id().toString(), Graphs.modelType(target)));
                Map<String, Entity<?>> values = Graphs.localValues(target);
                if (!values.isEmpty()) { message = message.putContext(LocalValues.class, new LocalValues(values)); }
            }
            CommitAttempt parent = CommitAttempt.currentReadContext(repository);
            if (parent != null) {
                ModelReducer.assertWithin(message, parent);
                return COMPLETED_VOID;
            }
            return execute(new ExecutionRequest(message, null, -1, Mode.ASSERT), null)
                    .thenApply(ignored -> null);
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private CommitAttempt compute(ChangeSet.Computation computation) {
        DeserializingMessage message = message(
                computation.update(), new ExplicitModelTarget(computation.modelId(), computation.modelType()), false)
                .putContext(LocalValues.class, new LocalValues(computation.values()));
        CommitAttempt parent = CommitAttempt.currentReadContext(repository);
        return parent != null ? ModelReducer.computeWithin(message, parent)
                : evaluateInitial(new ExecutionRequest(message, null, -1, Mode.COMPUTE), new CommitAttempt(), false, false);
    }

    /**
     * Applies an already accepted event without re-running command assertions or apply interceptors.
     */
    public CompletableFuture<Void> applyStoredEvent(Message event) {
        if (ImmutableRoot.isReplayingModel()) { return COMPLETED_VOID; }
        try {
            requireNoAtomicCallback();
            Objects.requireNonNull(event, "event");
            CommitAttempt.NestedUpdates updates = CommitAttempt.nestedUpdates(repository);
            if (updates != null && updates.purpose() != CommitAttempt.NestedUpdates.Purpose.COMMIT) {
                return COMPLETED_VOID; // A check or replay stores nothing.
            }
            DeserializingMessage message = new DeserializingMessage(event, MessageType.EVENT, serializer);
            message.copySplitPart(DeserializingMessage.getCurrent());
            return execute(new ExecutionRequest(message, null, -1, Mode.REPLAY), null)
                    .thenApply(ignored -> null);
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /** Applies one existing global event through the replay phase and retains its durable event index. */
    public CompletableFuture<Void> migratePublishedEvent(
            Message event, long eventIndex) {
        try {
            requireNoAtomicCallback();
            Objects.requireNonNull(event, "event");
            if (eventIndex < 0L) {
                throw new IllegalArgumentException(
                        "Published event index must not be negative");
            }
            io.fluxzero.common.api.SerializedMessage serialized = event.serialize(serializer);
            serialized.setIndex(eventIndex);
            DeserializingMessage message = serializer.deserializeMessage(
                    serialized, MessageType.EVENT);
            message.putContext(MigrationCascade.class, new MigrationCascade(eventStoreClient.supportsModelEventEffects()));
            return execute(new ExecutionRequest(message, null, -1, Mode.MIGRATE), null)
                    .thenApply(ignored -> null);
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private CompletableFuture<Object> execute(
            ExecutionRequest request,
            ModelCommitPolicy policy) {
        return execute(request, policy, null, null);
    }

    private CompletableFuture<Object> execute(
            ExecutionRequest request,
            ModelCommitPolicy policy,
            ModelBatchScope.CommitCoordination preparedEntry,
            ProtectedCommand protection) {
        CommitAttempt.beforeEffect();
        ModelBatchScope.CommitCoordination entry = preparedEntry == null
                ? ModelBatchScope.register(this, request.message(), policy, batchLifecycle)
                : preparedEntry;
        CommitAttempt attempt = entry.attempt();
        ThreadLocalContext.Snapshot context = request.message().captureContext();
        boolean asynchronousReevaluation = !localHandlingEnabled.getAsBoolean();
        Throwable refusal = null;
        try {
            CommitAttempt initial = context.supply(() -> ModelBatchScope.evaluateFirst(
                    entry, repeated -> followingReplacements(entry, request, attempt, () -> evaluateInitial(
                            request, attempt, repeated, entry.batched()))));
            if (initial != attempt) {
                throw new IllegalStateException("Model evaluation replaced its commit attempt");
            }
        } catch (Throwable failure) {
            if (request.mode() == Mode.MIGRATE && migratedBefore(request.message(), failure)) {
                return CompletableFuture.completedFuture(null);
            }
            if (!entry.provisional() || !entry.canReevaluate(failure)) {
                entry.fail(preparationFailure(request, attempt, failure));
                return attempt.completion();
            }
            // Validation against a pending predecessor is provisional too. Never stage partial
            // changes; the dependent path below reevaluates once those predecessors settle.
            refusal = failure;
        }
        Throwable provisionalRefusal = refusal;
        try {
            entry.repositoryOwner = repository.modelDefinitionCompiler();
            entry.order(attempt.accesses());
            if (refusal == null) {
                warnEmptyExplicitApply(request, attempt);
                ModelBatchScope.stage(ModelBatchScope.namespace(request.message()), entry);
            }
            entry.initialize();
            var execution = entry.submit(dependent -> {
                CompletableFuture<CommitAttempt> ready = dependent
                        ? entry.afterDependencies(
                                () -> context.supply(() -> ModelBatchScope.evaluate(
                                        entry, () -> followingReplacements(entry, request, attempt, () -> evaluate(
                                                request, attempt, true, entry.batched())))),
                                // A rule can wait for something that the completing thread still has to announce.
                                asynchronousReevaluation)
                        : provisionalRefusal == null ? CompletableFuture.completedFuture(attempt)
                        : CompletableFuture.failedFuture(provisionalRefusal);
                return ready.thenCompose(context.wrap(evaluation -> {
                    if (dependent) { entry.reevaluated(evaluation.accesses()); }
                    if (request.mode().skipEmpty && evaluation.transitions().isEmpty()) {
                        return CompletableFuture.completedFuture(null);
                    }
                    ModelCommitBatchingClient.ModelCommitBatch batch =
                            entry.transport;
                    return ModelBatchScope.store(entry, () -> executeEvaluation(
                            entry, request.message(), evaluation,
                            batch == null ? request.transport() : batch,
                            batch == null ? request.transportSlot() : entry.slot,
                            request.mode() == Mode.MIGRATE,
                            request.mode() == Mode.REPLAY || request.mode() == Mode.MIGRATE));
                })).exceptionallyCompose(failure -> CompletableFuture.failedFuture(
                        preparationFailure(request, attempt, failure)));
            });
            // An interceptor can cancel Fluxzero.commit() or the deferred handler result mid-retry.
            // Neither cancels the actual execution, which can still submit and reuse the input.
            if (protection != null) { protection.observeCommit(execution); }
        } catch (Throwable failure) {
            entry.fail(failure);
        }
        return attempt.completion();
    }

    /**
     * Whether this event was stored before, for all types of Models that it changes. When a migration reads it again,
     * later events can have changed its Models, so that it can no longer be applied.
     */
    private boolean migratedBefore(DeserializingMessage event, Throwable failure) {
        if (!(failure instanceof Exception)) { return false; }
        try {
            GetModelChangeResult stored = eventStoreClient.getModelChange(new GetModelChange(event.getMessageId(), 0));
            if (!event.getIndex().equals(stored.getEventIndex())) { return false; }
            List<Class<?>> types = stored.getTargets().stream().<Class<?>>flatMap(target -> repository.knownModelType(
                    target.getModelType(), target.getModelId()).stream()).toList();
            if (!definitionFor(event).reducer().changesOnly(types)) {
                log.warn("Event {} was migrated before, but only for {}. It can no longer be applied, so other Models that "
                         + "it can change may be missing.", event.getMessageId(), types);
                return false;
            }
        } catch (Exception unknownCommit) {
            return false;
        }
        log.info("Event {} was migrated before and is skipped, because it can no longer be applied: {}",
                 event.getMessageId(), failure.getMessage());
        return true;
    }

    /** Lets a commit that lost a document wait for the earlier commit of its batch that replaced it, if there is one. */
    private CommitAttempt followingReplacements(ModelBatchScope.CommitCoordination entry, ExecutionRequest request,
                                                CommitAttempt attempt, Supplier<CommitAttempt> evaluation) {
        try {
            return evaluation.get();
        } catch (RuntimeException failure) {
            if (preparationFailure(request, attempt, failure) instanceof ModelCommitConflictException conflict
                && conflict.getReadConflict() != null) {
                entry.followReplacementOf(conflict.getReadConflict().modelId());
            }
            throw failure;
        }
    }

    /** Reports the loss of a document or another change of what this update read as a conflict, once that is final. */
    private Throwable preparationFailure(ExecutionRequest request, CommitAttempt attempt, Throwable failure) {
        if (io.fluxzero.common.ObjectUtils.unwrapException(failure) instanceof CommitAttempt.ReadBoundaryConflict conflict) {
            // An evaluation that caused this commit would take the internal signal for its own.
            return new ModelCommitConflictException(CommitModelsResult.conflict(
                    -1L, request.message().getMessageId(), List.of(conflict.conflict()), false));
        }
        if (!(failure instanceof Exception exception) || !repository.readMoved(failure)) { return failure; }
        CommitAttempt initial = attempt.readResolver() instanceof CommitLoader loader ? loader.first : null;
        return repository.preparationFailure(request.message().getMessageId(),
                                             initial == null ? -1L : initial.readStateIndex(), exception);
    }

    private CommitAttempt evaluateInitial(ExecutionRequest request, CommitAttempt attempt, boolean repeated, boolean batched) {
        CommitAttempt original = request.message().getContext(CommitAttempt.class).orElse(null);
        try {
            CommitAttempt result = evaluate(request, attempt, repeated, batched);
            // No more mutation reads can join after evaluation/cascade expansion. A begin-state context retained
            // by an extension must not initiate a new verification after this attempt's own write has committed.
            result.finishReadBoundary();
            return result;
        } catch (Throwable failure) {
            CommitAttempt.ReadBoundaryConflict conflict = failure instanceof CommitAttempt.ReadBoundaryConflict read
                    ? read : attempt.readBoundaryConflict();
            if (conflict == null && failure instanceof io.fluxzero.sdk.tracking.handling.IllegalCommandException) {
                // A document that its own type does not hold may belong to another Model type. Reject on what the
                // namespace holds for the ID, as a command that is prepared eagerly does.
                conflict = attempt.verifyRejectedAbsence();
            }
            if (conflict == null) { throw failure; }
            // Only the built-in RETRY path may speculate. The failed attempt has not been staged or submitted.
            if (conflictResolver != DefaultModelConflictResolver.INSTANCE || maxConflictRetries == 0) { throw conflict; }
            repository.invalidateModels(List.of(conflict.conflict().getModelId()));
            repository.rememberConflicts(List.of(conflict.conflict().getModelId()));
            restoreContext(request.message(), original);
            request.message().putContext(EagerReadBoundary.class, EagerReadBoundary.INSTANCE);
            try {
                CommitAttempt result = evaluate(request, attempt, true, batched);
                result.preparationRetries(1);
                return result;
            } finally {
                request.message().withoutContext(EagerReadBoundary.class);
            }
        }
    }

    private enum EagerReadBoundary {
        INSTANCE,
        /** Also reads the initial state at the current boundary of the storage, although the cache holds it. */
        STORAGE;

        private static boolean storage(DeserializingMessage message) {
            return message.getContext(EagerReadBoundary.class).filter(STORAGE::equals).isPresent();
        }
    }

    @lombok.SneakyThrows
    private CommitAttempt evaluate(ExecutionRequest request, CommitAttempt attempt, boolean retry, boolean batched) {
        DeserializingMessage message = request.message();
        CommitAttempt original = message.getContext(CommitAttempt.class).orElse(null);
        EagerReadBoundary requested = message.getContext(EagerReadBoundary.class).orElse(null);
        Throwable refusal = null;
        long latestLocalCommit = repository.latestLocalCommit();
        try {
            CommitAttempt result = evaluateAhead(request, attempt, retry, batched);
            if (missesLocalCommit(request, result, latestLocalCommit)) {
                restoreContext(message, original);
                ModelBatchScope.restartEvaluation();
                CommitLoader loader = new CommitLoader(latestLocalCommit);
                loader.provisionalBoundary = latestLocalCommit;
                result = evaluateWith(loader, attempt, message);
            }
            boolean conflicts = switch (request.mode()) {
                // A changed Graph holds the value to store, so that a later state cannot make it change more.
                case LIVE, AUTOMATIC -> message.getPayload() instanceof Graph<?> || !changesNothing(result);
                case COMPUTE -> false;
                // A staged change is shown before its commit can conflict.
                case ASSERT -> message.getContext(ChangeSet.Steps.class).filter(ChangeSet.Steps::showsReads).isEmpty();
                default -> true;
            };
            if (staleState(attempt) == null
                && (requested == EagerReadBoundary.STORAGE || conflicts || missedCommit(result, null) == null)) { return result; }
        } catch (Throwable failure) {
            // A rule can have caught or wrapped the signal of a stale state itself.
            if (staleState(attempt) == null && (requested == EagerReadBoundary.STORAGE
                                                || missedCommit(attempt, failure) == null)) { throw failure; }
            refusal = preparationFailure(request, attempt, failure);
        }
        // Nothing was staged or submitted: let the current state decide whether the update is refused or changes nothing.
        restoreContext(message, original);
        message.putContext(EagerReadBoundary.class, EagerReadBoundary.STORAGE);
        ModelBatchScope.restartEvaluation();
        try {
            return evaluateOnce(request, attempt, true, batched);
        } catch (CommitAttempt.StaleGraph changed) {
            // The change was made on an earlier value of its Model, so what was decided for that value stands.
            throw refusal == null || refusal instanceof CommitAttempt.StaleState ? changed : refusal;
        } finally {
            if (requested == null) { message.withoutContext(EagerReadBoundary.class); }
            else { message.putContext(EagerReadBoundary.class, requested); }
        }
    }

    /** Evaluates the update on the state that was loaded ahead or, if that turns out to have changed, on the current one. */
    private CommitAttempt evaluateAhead(ExecutionRequest request, CommitAttempt attempt, boolean retry, boolean batched) {
        // A retry does not use what was loaded ahead.
        if (retry || request.ahead() == null) { return evaluateOnce(request, attempt, retry, batched); }
        CommitAttempt original = request.message().getContext(CommitAttempt.class).orElse(null);
        try {
            CommitAttempt result = evaluateOnce(request, attempt, false, batched);
            if (result.conflictPolicy(conflictPolicy) != ModelConflictPolicy.RETRY) {
                // Any other policy decides on the state at this moment, not on an older one.
                if (result.readResolver() instanceof CommitLoader loader
                    && (loader.loadedAhead || loader.aliasLoadedAhead)) { loader.confirmState(); }
            }
            if (staleState(attempt) == null) { return result; }
        } catch (Throwable failure) {
            if (staleState(attempt) == null) { throw failure; }
        }
        restoreContext(request.message(), original);
        ModelBatchScope.restartEvaluation();
        return evaluateOnce(request.withAhead(null), attempt, false, batched);
    }

    /** The boundary to repeat an evaluation at that turned out to use a stale state, or else {@code null}. */
    private static Long staleState(CommitAttempt attempt) {
        return attempt.readResolver() instanceof CommitLoader loader ? loader.currentBoundary : null;
    }

    /**
     * Whether a conflict would be final, while the cache served a state from before the last commit by this application.
     * What was read there can have been changed by that commit, also the children of a Model, which is no conflict.
     */
    private boolean missesLocalCommit(ExecutionRequest request, CommitAttempt result, long latestLocalCommit) {
        if (request.mode() != Mode.LIVE && request.mode() != Mode.AUTOMATIC
            || !(result.readResolver() instanceof CommitLoader loader) || loader.provisionalBoundary == null
            || loader.provisionalBoundary >= latestLocalCommit
            || readsOnlyInitialState(result, loader) && !result.selectedModelsBeyond(loader.initial)
               && result.cascadeRootIds().isEmpty()) { return false; }
        ModelConflictPolicy policy = result.conflictPolicy(conflictPolicy);
        return policy == ModelConflictPolicy.FAIL || policy == ModelConflictPolicy.RETRY && maxConflictRetries == 0;
    }

    /** Whether the cache or storage gave everything that was read in one go. */
    private static boolean readsOnlyInitialState(CommitAttempt attempt, CommitLoader loader) {
        CommitAttempt initial = loader.initial;
        return initial != null && Stream.concat(loader.commitEntities.keySet().stream(), attempt.graphReadIds().stream())
                .allMatch(id -> initial.target(id) != null
                                || initial.ancestorReads() != null && initial.ancestorReads().modelTypes().containsKey(id));
    }

    private static boolean changesNothing(CommitAttempt result) {
        return result.transitions().stream().noneMatch(change -> change.storeEvent() || change.publishEvent()
                                                                 || change.updateState() || change.deadlines() != null);
    }

    private static void restoreContext(DeserializingMessage message, CommitAttempt original) {
        if (original == null) { message.withoutContext(CommitAttempt.class); }
        else { original.attachTo(message); }
    }

    /**
     * Returns the current state index when an evaluation may have failed, or without a failure may have changed nothing,
     * only because it could not see a commit that had already completed. Returns {@code null} when its outcome stands.
     * <p>
     * Rules and applies read further Models at the boundary of the initial state. When that came from the cache or
     * from an earlier conflict, a Model that was just committed can be missing there. An accepted update conflicts in
     * that case and is evaluated again, but other outcomes never reach that check. One that depends on the initial
     * state only makes no request, unless a nested check failed on it. Any other makes this one, also if the cache
     * served all its further reads.
     */
    private Long missedCommit(CommitAttempt attempt, Throwable failure) {
        if (failure instanceof CommitAttempt.StaleState) { return null; }
        boolean nested = attempt.nestedCheckFailed();
        // A document has no earlier versions, so its loss is terminal if the storage gave the boundary to read at. A
        // boundary of the cache or of an earlier conflict can be older than the update itself; this checks that below.
        boolean lostDocument = failure != null && io.fluxzero.common.ObjectUtils.unwrapException(failure) instanceof ModelCommitConflictException conflict
                               && conflict.getReadConflict() != null;
        if (failure != null && !lostDocument && !ModelBatchScope.canReevaluate(failure)) { return null; }
        // Only the initial state can be stale here: its boundary is verified before any other Model is read.
        if (attempt.defersBoundary()) { return nested ? attempt.changedInitialState() : null; }
        if (!(attempt.readResolver() instanceof CommitLoader loader) || loader.provisionalBoundary == null) {
            return null;
        }
        CommitAttempt initial = loader.initial;
        Set<String> reads = new LinkedHashSet<>(loader.commitEntities.keySet());
        reads.addAll(attempt.graphReadIds());
        // A Model that already moved past the boundary fails before its read is recorded.
        boolean selected = lostDocument || failure instanceof CommitAttempt.ReadBoundaryConflict || attempt.readMoved()
                           || failure != null && repository.readMoved(failure)
                           || loader.aliasLoadedAhead || attempt.selectedModelsBeyond(loader.loadedAhead ? null : initial);
        if (!loader.boundaryOfView && !loader.loadedAhead && !selected && !nested
            && readsOnlyInitialState(attempt, loader)) { return null; }
        TrackModelUpdatesResult missed;
        try {
            missed = eventStoreClient.trackModelUpdates(new TrackModelUpdates(
                    loader.provisionalBoundary, MISSED_COMMITS_MAX_SIZE, 0L)).join();
        } catch (RuntimeException unavailable) {
            // The failure itself stands when the storage cannot tell what was committed.
            return null;
        }
        List<ModelUpdate> updates = missed.getUpdates();
        boolean changed = !updates.isEmpty() && (selected || missed.getLastStateIndex() < missed.getCurrentStateIndex()
                || updates.stream().anyMatch(update -> update.getKind() == ModelUpdateKind.HARD_DELETE
                        || update.getTargets().stream().anyMatch(target -> reads.contains(target.getModelId()))));
        return changed ? missed.getCurrentStateIndex() : null;
    }

    private CommitAttempt evaluateOnce(
            ExecutionRequest request,
            CommitAttempt attempt,
            boolean retry,
            boolean batched) {
        ChangeSet.Steps steps = request.message().getContext(ChangeSet.Steps.class).orElse(null);
        if (steps != null) {
            // Every further evaluation is needed because the state that the views show has been succeeded.
            if (retry && !steps.current()) {
                request.message().putContext(ChangeSet.Steps.class, steps = steps.withCurrent(true));
            }
            ChangeSet.Evaluation changes = steps.evaluation();
            CommitLoader loader = new CommitLoader(steps.boundary());
            loader.provisionalBoundary = loader.pinnedStateIndex;
            boolean firstRun = changes.revision() != null;
            loader.boundaryOfView = !firstRun;
            // Without a preview or boundary, nothing repeats this on a later state.
            loader.requiresStorageBoundary = firstRun ? steps.current() : changes.preview() == null || changes.boundary() != null;
            if (request.mode() != Mode.ASSERT) { return evaluateWith(loader, attempt, request.message()); }
            boolean check = steps.newCheck();
            loader.assertionsOnly = check;
            return ModelReducer.assertLegal(attempt, request.message(), loader, evaluation -> {
                changes.preview().evaluated(evaluation, check);
                return check ? expandCascadeDeletes(evaluation, request.message(), false) : evaluation;
            });
        }
        return switch (request.mode()) {
            case ASSERT -> {
                CommitLoader loader = new CommitLoader(null);
                loader.assertionsOnly = true;
                yield ModelReducer.assertLegal(attempt, request.message(), loader,
                                               evaluation -> expandCascadeDeletes(evaluation, request.message(), false));
            }
            case COMPUTE -> {
                CommitLoader loader = new CommitLoader(null);
                loader.assertionsOnly = true;
                yield ModelReducer.compute(attempt, request.message(), loader, null);
            }
            case REPLAY -> ModelReducer.reapply(
                    attempt, List.of(request.message()), new CommitLoader(null, true, false));
            // Published history contains the parent event, not the internal cascade substeps. Rebuild those
            // substeps from the migrated relationships without rerunning command constraints or deadlines.
            case MIGRATE -> expandMigrationDeletes(request.message(), ModelReducer.reapply(
                    attempt, List.of(request.message()), new CommitLoader(null, true, true)));
            case LIVE, AUTOMATIC -> {
                boolean direct = request.mode() == Mode.AUTOMATIC
                        ? !retry || batched
                        : DeserializingMessage.getMessageBatchIndex() < 0;
                // Only the first evaluation may speculate: its caller repairs a refuted assumption.
                yield direct ? evaluate(attempt, request.message(), !retry, retry ? null : request.ahead())
                        : evaluate(attempt, request.message(), null, null);
            }
        };
    }

    /** With {@link ModelConflictPolicy#FAIL}, a Graph can only be changed as long as its Model is what the Graph shows. */
    private void requireRevision(DeserializingMessage message, ChangeSet.Evaluation changes, CommitAttempt result) {
        if (result.conflictPolicy(conflictPolicy) != ModelConflictPolicy.FAIL) { return; }
        String modelId = changes.actions().getFirst().modelId();
        Entity<?> current = ((CommitLoader) result.readResolver()).first.entity(modelId);
        if (((ModelRoot<?>) current.root()).stateIndex() != changes.revision()) { throw ChangeSet.conflict(message.getMessageId(), current); }
    }

    private void warnEmptyExplicitApply(
            ExecutionRequest request,
            CommitAttempt evaluation) {
        if (request.mode().warnMissingApply && !(request.message().getPayload() instanceof ChangeSet.Evaluation)
            && !hasModelApplies(request.message().getPayloadClass())
            && evaluation.transitions().isEmpty()
            && !evaluation.steps().isEmpty()) {
            log.warn(
                    "Fluxzero.assertAndApply({}) ran model interceptors and assertions, but this application has no "
                    + "locally reachable model @Apply handler. No model changes were committed.",
                    request.message().getPayloadClass().getName());
        }
    }

    private record ExecutionRequest(
            DeserializingMessage message,
            ModelCommitBatchingClient.ModelCommitBatch transport,
            int transportSlot,
            Mode mode,
            @With LoadedAhead ahead) {
        private ExecutionRequest(DeserializingMessage message, ModelCommitBatchingClient.ModelCommitBatch transport,
                                 int transportSlot, Mode mode) {
            this(message, transport, transportSlot, mode, null);
        }

        private ExecutionRequest {
            // A check uses the clock of a commit, so that both reach the same answer for an older message.
            if (mode != Mode.REPLAY && mode != Mode.MIGRATE
                && message.getMessageType() != io.fluxzero.common.MessageType.EVENT) {
                message = Commit.EventCreationTime.now().forEvaluation(message);
            }
        }
    }

    private enum Mode {
        LIVE(true, true), ASSERT(true, false), COMPUTE(true, false), REPLAY(false, false),
        MIGRATE(false, false), AUTOMATIC(false, false);

        private final boolean skipEmpty;
        private final boolean warnMissingApply;

        Mode(boolean skipEmpty, boolean warnMissingApply) {
            this.skipEmpty = skipEmpty;
            this.warnMissingApply = warnMissingApply;
        }
    }

    record Retry(
            ModelConflictResolver resolver,
            int maxAttempts,
            RetryEvaluator evaluator) {
        static Retry accepting(RetryEvaluator evaluator) {
            return new Retry(
                    null, 10,
                    Objects.requireNonNull(evaluator));
        }

        static Retry conflicts(
                ModelConflictResolver resolver,
                int maxAttempts,
                RetryEvaluator evaluator) {
            if (maxAttempts < 0) {
                throw new IllegalArgumentException(
                        "Maximum model conflict retries must not be negative");
            }
            return new Retry(
                    Objects.requireNonNull(resolver),
                    maxAttempts,
                    Objects.requireNonNull(evaluator));
        }

        boolean accepting() {
            return resolver == null;
        }
    }

    @FunctionalInterface
    interface RetryEvaluator {
        CompletableFuture<CommitAttempt> reevaluate(
                CommitModelsResult result,
                CommitAttempt current);
    }

    private CompletableFuture<Object> executeEvaluation(
            ModelBatchScope.CommitCoordination entry,
            DeserializingMessage message,
            CommitAttempt evaluation,
            ModelCommitBatchingClient.ModelCommitBatch transportBatch,
            int transportSlot,
            boolean migration,
            boolean existingEvent) {
        ModelConflictPolicy effectiveConflictPolicy =
                requireReplay(evaluation).conflictPolicy(conflictPolicy);
        Retry retry = effectiveConflictPolicy == ModelConflictPolicy.ACCEPT
                ? Retry.accepting((result, current) -> {
                    try {
                        CommitAttempt rebased = rebase(
                                entry, message, current, result.getRebaseStateIndex(), migration);
                        if (!rebased.createsSameModelsAs(current)) {
                            // Another application created the same Model, which the original decision did not know.
                            throw new ModelCommitConflictException(result);
                        }
                        return CompletableFuture.completedFuture(requireReplay(rebased));
                    } catch (Throwable failure) {
                        return CompletableFuture.failedFuture(failure);
                    }
                })
                : Retry.conflicts(
                        conflictResolver, maxConflictRetries,
                        (conflict, current) -> reload(entry, message, current, conflict, migration, existingEvent)
                                .thenApply(this::requireReplay));
        ModelCommitAdmission.Session admissionSession =
                effectiveConflictPolicy == ModelConflictPolicy.ACCEPT
                        ? commitAdmission.open() : null;
        CompletableFuture<Optional<CommitModelsResult>> committed;
        try {
            committed = Objects.requireNonNull(
                    repositoryCommit.trackLocalCommit(
                            evaluation,
                            message,
                            migration,
                            () -> commit(
                                    repositoryCommit, commitId(message), evaluation,
                                    effectiveConflictPolicy, retry,
                                    migration, existingEvent, transportBatch, transportSlot,
                                    !localHandlingEnabled.getAsBoolean(),
                                    admissionSession,
                                    ModelBatchScope.namespace(message),
                                    protectedCommand(message))
                                    .thenApply(result -> requireCommitOfTarget(message, evaluation, result)),
                            () -> commitAdmission.release(admissionSession)),
                    "Tracked model commit returned null");
        } catch (Throwable failure) {
            commitAdmission.release(admissionSession);
            committed = CompletableFuture.failedFuture(failure);
        }
        Runnable changed = ModelBatchScope.changes(evaluation);
        return committed.handle((commitResult, failure) -> {
            changed.run();
            return finishEvaluation(evaluation, effectiveConflictPolicy, failure);
        });
    }

    /**
     * Refuses an update through a Graph if this Runtime does not keep the resulting values, and replaying the event
     * would not select the Models that the Graph selected. It would be stored, but could not be read back.
     */
    private CommitAttempt requireReplay(CommitAttempt evaluation) {
        for (CommitAttempt.Step step : evaluation.steps()) {
            DeserializingMessage message = step.message();
            ExplicitModelTarget target = ExplicitModelTarget.of(message);
            if (target == null || step.changes().stream().noneMatch(Change::storeOutcome)
                || eventStoreClient.supportsModelEventEffects()) { continue; }
            for (Change change : step.changes()) {
                if (change.storeOutcome() && change.configuration().eventSourced()
                    && !compiler.replaySelects(message, definitionFor(message), target, change, step.aliasBindings())) {
                    throw new UnsupportedOperationException(
                            "%s cannot be applied to %s '%s' through its Graph with this Runtime: the update itself does not identify the Models that it uses. Upgrade the Runtime, or add their IDs to the update."
                                    .formatted(message.getPayloadClass().getName(), target.modelType().getSimpleName(),
                                               target.modelId()));
                }
            }
        }
        return evaluation;
    }

    /**
     * A message is committed once, so that handling it again repeats nothing. If it was committed for another Model
     * before, its change of the Model that a Graph selects is not stored, which may not look like a success.
     */
    private static Optional<CommitModelsResult> requireCommitOfTarget(
            DeserializingMessage message, CommitAttempt evaluation, Optional<CommitModelsResult> result) {
        if (result.isEmpty() || !result.get().isAccepted() || !result.get().isDuplicate()) { return result; }
        ExplicitModelTarget target = ExplicitModelTarget.of(message);
        if (target != null
            && evaluation.transitions().stream().anyMatch(change -> change.modelId().equals(target.modelId()))
            && result.get().getUpdates().stream().flatMap(update -> update.getTargets().stream())
                    .noneMatch(stored -> stored.getModelId().equals(target.modelId()))) {
            throw new IllegalStateException(
                    "Message %s cannot be applied to %s '%s', because it was already applied to another Model. Apply its payload instead, or a new Message for each Model."
                            .formatted(message.getMessageId(), target.modelType().getSimpleName(), target.modelId()));
        }
        return result;
    }

    /**
     * Returns the ID that identifies the commit of an update, also when its message is delivered again: the ID of that
     * message. If an upcaster split the handled message, all results have that ID while each has a commit of its own.
     */
    static String commitId(DeserializingMessage update) {
        DeserializingMessage handled = update.getContext(Commit.EventCause.class)
                .map(Commit.EventCause::message).orElse(update);
        return Objects.equals(update.getMessageId(), handled.getMessageId())
                ? handled.getPartId() : update.getMessageId();
    }

    static CompletableFuture<Optional<CommitModelsResult>> commit(
            Commit repositoryCommit,
            String commitId,
            CommitAttempt evaluation,
            ModelConflictPolicy conflictPolicy,
            Retry retry,
            ModelCommitBatchingClient.ModelCommitBatch batch,
            int batchSlot,
            boolean asynchronousReevaluation) {
        return commit(
                repositoryCommit, commitId, evaluation, conflictPolicy,
                retry, false, false, batch, batchSlot,
                asynchronousReevaluation, null, null, null);
    }

    private static CompletableFuture<Optional<CommitModelsResult>> commit(
            Commit repositoryCommit,
            String commitId,
            CommitAttempt evaluation,
            ModelConflictPolicy conflictPolicy,
            Retry retry,
            boolean migration,
            boolean existingEvent,
            ModelCommitBatchingClient.ModelCommitBatch batch,
            int batchSlot,
            boolean asynchronousReevaluation,
            ModelCommitAdmission.Session admissionSession,
            String namespace, ProtectedCommand protection) {
        Objects.requireNonNull(retry, "retry");
        Commit.Outcome original = repositoryCommit.prepare(
                commitId, evaluation, conflictPolicy, migration, existingEvent);
        return commit(
                repositoryCommit, commitId, evaluation, conflictPolicy,
                original, original, retry,
                ThreadLocalContext.capture(), evaluation.preparationRetries(), batch, batchSlot,
                asynchronousReevaluation, admissionSession, namespace, protection, null);
    }

    private static CompletableFuture<Optional<CommitModelsResult>> commit(
            Commit repositoryCommit,
            String commitId,
            CommitAttempt evaluation,
            ModelConflictPolicy conflictPolicy,
            Commit.Outcome original,
            Commit.Outcome prepared,
            Retry retry,
            ThreadLocalContext.Snapshot context,
            int attempts,
            ModelCommitBatchingClient.ModelCommitBatch batch,
            int batchSlot,
            boolean asynchronousReevaluation,
            ModelCommitAdmission.Session admissionSession,
            String namespace, ProtectedCommand protection, DiscardedEventValues previous) {
        if (previous != null) { previous.submitting(prepared.commit()); }
        CompletableFuture<Optional<CommitModelsResult>> submission = admissionSession == null
                ? repositoryCommit.commitPrepared(prepared, batch, batchSlot, protection)
                : admissionSession.submit(
                        () -> admissionScope(namespace, evaluation, prepared),
                        batch, batchSlot,
                        (effectiveBatch, effectiveSlot) -> context.supply(() -> repositoryCommit.commitPrepared(
                                prepared, effectiveBatch, effectiveSlot, protection)));
        return submission
                .thenCompose(optional -> {
                    if (optional.isEmpty()) {
                        return CompletableFuture.completedFuture(optional);
                    }
                    CommitModelsResult result = optional.get();
                    if (result.isAccepted() && !result.isDuplicate()) {
                        return CompletableFuture.completedFuture(optional);
                    }
                    var discarded = discardedValues(previous, evaluation, prepared, result);
                    var completion = result.isAccepted() ? CompletableFuture.completedFuture(optional)
                            : retryCommit(repositoryCommit, commitId, evaluation, conflictPolicy, original, prepared,
                                          retry, context, attempts, asynchronousReevaluation, admissionSession,
                                          namespace, protection, discarded, result);
                    return previous == null && discarded != null ? discarded.finish(completion) : completion;
                });
    }

    private static DiscardedEventValues discardedValues(DiscardedEventValues previous, CommitAttempt evaluation,
                                                         Commit.Outcome prepared, CommitModelsResult result) {
        if (result.isAccepted() && !result.isDuplicate()) { return previous; }
        if (previous == null && prepared.commit().getProtectedValueKeys().isEmpty()) { return null; }
        var discarded = previous == null ? new DiscardedEventValues() : previous;
        discarded.collect(evaluation.steps().stream().map(CommitAttempt.Step::message), prepared.commit());
        return discarded;
    }

    private static CompletableFuture<Optional<CommitModelsResult>> retryCommit(
            Commit repositoryCommit, String commitId, CommitAttempt evaluation, ModelConflictPolicy conflictPolicy,
            Commit.Outcome original, Commit.Outcome prepared, Retry retry, ThreadLocalContext.Snapshot context,
            int attempts, boolean asynchronousReevaluation, ModelCommitAdmission.Session admissionSession,
            String namespace, ProtectedCommand protection, DiscardedEventValues discarded,
            CommitModelsResult result) {
        if (result.getDeadlineReevaluationTime() != null) {
            return invoke(context, () -> {
                evaluation.reevaluateDeadlines(result.getDeadlineReevaluationTime());
                Commit.Outcome recalculated = repositoryCommit.prepareDeadlineReevaluation(
                        commitId, prepared, evaluation);
                return commit(repositoryCommit, commitId, evaluation, conflictPolicy,
                        original, recalculated, retry, context, attempts, null, -1,
                        asynchronousReevaluation, admissionSession, namespace, protection, discarded);
            }, "Deadline reevaluation returned null", asynchronousReevaluation);
        }
        if (retry.accepting()) {
            if (!result.isRebaseRequired()) {
                return CompletableFuture.failedFuture(new ModelCommitConflictException(result));
            }
            if (attempts >= retry.maxAttempts()) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "Model commit '%s' remained stale after %d apply-only rebases"
                                .formatted(commitId, retry.maxAttempts())));
            }
        }
        return retryDecision(result, attempts, retry, context, asynchronousReevaluation)
                .thenCompose(ignored -> invoke(
                        context,
                        () -> retry.evaluator().reevaluate(
                                result, evaluation),
                        "Model commit reevaluation returned null",
                        asynchronousReevaluation))
                .thenCompose(context.wrap(next -> {
                    if (retry.accepting()
                        && !validRebaseBoundary(
                                evaluation, result.getRebaseStateIndex(),
                                next.readStateIndex())) {
                        return CompletableFuture.failedFuture(new IllegalStateException(
                                "Model commit '%s' rebase loaded state index %d instead of requested %d"
                                        .formatted(
                                                commitId, next.readStateIndex(),
                                                result.getRebaseStateIndex())));
                    }
                    Commit.Outcome nextPrepared =
                            retry.accepting()
                            && !original.hasCascadedDeletion()
                            && evaluation.cascadeRootIds().isEmpty()
                                    ? repositoryCommit.prepareRebased(commitId, original, next)
                                    : repositoryCommit.prepareRetry(
                                            commitId, original, next, conflictPolicy);
                    return commit(
                            repositoryCommit, commitId, next, conflictPolicy,
                            original, nextPrepared, retry,
                            context, attempts + 1, null, -1,
                            asynchronousReevaluation,
                            admissionSession, namespace, protection, discarded);
                }));
    }

    private static ModelCommitAdmission.Scope admissionScope(
            String namespace,
            CommitAttempt evaluation,
            Commit.Outcome prepared) {
        ModelCommitAdmission.Scope.Builder accesses = ModelCommitAdmission.Scope.builder();
        evaluation.readModelIds(ModelConflictPolicy.ACCEPT).forEach(modelId -> accesses.add(
                new ModelCommitAdmission.Key(namespace, modelId, false), false));
        if (prepared.commit() != null) {
            prepared.commit().getSubsteps().forEach(step -> step.getTargets().forEach(target -> {
                accesses.add(new ModelCommitAdmission.Key(namespace, target.getModelId(), false), true);
                if (target.isDelete() || target.isCascadeDelete()) {
                    accesses.add(new ModelCommitAdmission.Key(namespace, target.getModelId(), true), true);
                }
            }));
        }
        prepared.changes().forEach(change -> {
            if (change.metadata().parentReferences().isEmpty()) {
                return;
            }
            if (!EntityMetadata.sameParents(change.before(), change.after())) {
                markRelationshipWrites(accesses, namespace, change, change.before());
                markRelationshipWrites(accesses, namespace, change, change.after());
            }
        });
        evaluation.cascadeRootIds().forEach(modelId -> accesses.add(
                new ModelCommitAdmission.Key(namespace, modelId, true), true));
        return accesses.build();
    }

    private static void markRelationshipWrites(
            ModelCommitAdmission.Scope.Builder accesses, String namespace, Change change, Object value) {
        change.metadata().parentRelationships(change.modelId(), value).forEach(relationship -> {
            accesses.add(new ModelCommitAdmission.Key(namespace, relationship.parentId(), false), true);
            accesses.add(new ModelCommitAdmission.Key(namespace, relationship.parentId(), true), true);
        });
    }

    void close() {
        commitAdmission.close();
    }

    private static boolean validRebaseBoundary(
            CommitAttempt evaluation,
            long requestedStateIndex,
            long loadedStateIndex) {
        return loadedStateIndex == requestedStateIndex
               || loadedStateIndex > requestedStateIndex
                  && readsDocumentModel(evaluation);
    }

    private static boolean readsDocumentModel(
            CommitAttempt evaluation) {
        return evaluation.readModelTypes().values().stream()
                .anyMatch(modelType -> EntityMetadata.validate(modelType).rootConfiguration()
                        // An absent untyped alias contributes a read without a known Model type.
                        .map(configuration -> !configuration.eventSourced()).orElse(false));
    }

    private static <T> CompletableFuture<T> invoke(
            ThreadLocalContext.Snapshot context,
            Supplier<CompletableFuture<T>> operation,
            String nullMessage,
            boolean asynchronous) {
        if (asynchronous) {
            return invokeAsync(context, operation, nullMessage);
        }
        try {
            return context.supply(() ->
                    Objects.requireNonNull(operation.get(), nullMessage));
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static CompletableFuture<Void> retryDecision(
            CommitModelsResult result,
            int attempts,
            Retry retry,
            ThreadLocalContext.Snapshot context,
            boolean asynchronous) {
        if (retry.accepting()) {
            return COMPLETED_VOID;
        }
        // Use the same execution mode as reevaluation: a local synchronous commit must not return
        // before its retry decision, while transport callbacks must keep user code off their thread.
        return invoke(context, () -> {
            ModelConflictResolver.Resolution resolution = Objects.requireNonNull(
                    retry.resolver().resolve(new ModelConflictResolver.Context(result, attempts, retry.maxAttempts())),
                    "Model conflict resolver returned null");
            return resolution == ModelConflictResolver.Resolution.RETRY
                   && result.isRetryAllowed()
                   && attempts < retry.maxAttempts()
                    ? COMPLETED_VOID
                    : CompletableFuture.failedFuture(new ModelCommitConflictException(result));
        }, "Model conflict decision returned null", asynchronous);
    }

    private static <T> CompletableFuture<T> invokeAsync(
            ThreadLocalContext.Snapshot context,
            Supplier<CompletableFuture<T>> operation,
            String nullMessage) {
        return CompletableFuture.supplyAsync(context.wrap(() ->
                        Objects.requireNonNull(operation.get(), nullMessage)), ASYNC_EXECUTOR)
                .thenCompose(Function.identity());
    }

    private Object finishEvaluation(
            CommitAttempt evaluation,
            ModelConflictPolicy effectiveConflictPolicy,
            Throwable failure) {
        if (failure == null) {
            return null;
        }
        if (effectiveConflictPolicy
            != ModelConflictPolicy.ACCEPT) {
            repository.invalidateModels(
                    evaluation.readModelIds());
        }
        if (failure
            instanceof java.util.concurrent.CompletionException completion
            && completion.getCause() != null) {
            throw completion;
        }
        throw new java.util.concurrent.CompletionException(
                failure);
    }

    private CompletableFuture<CommitAttempt> reload(
            ModelBatchScope.CommitCoordination entry,
            DeserializingMessage message,
            CommitAttempt staleEvaluation,
            CommitModelsResult conflict,
            boolean migration,
            boolean existingEvent) {
        repository.invalidateModels(
                staleEvaluation.readModelIds());
        repository.rememberConflicts(conflict.getConflicts().stream()
                .map(io.fluxzero.common.api.modeling.ModelCommitConflict::getModelId).toList());
        long retryStateIndex =
                retryStateIndex(
                        staleEvaluation,
                        conflict);
        if (existingEvent) {
            // An accepted event remains apply-only after a conflict: live assertions and interceptors
            // must not introduce new decisions, and migrations must retain their source visibility.
            return reevaluate(entry, message, () -> {
                CommitAttempt reapplied = ModelReducer.reapply(
                        new CommitAttempt(), List.of(message), new CommitLoader(
                                retryStateIndex, true, migration, readsDocumentModel(staleEvaluation)));
                // The conflict can reveal descendants that the first evaluation did not see.
                return migration ? expandMigrationDeletes(message, reapplied) : reapplied;
            });
        }
        boolean readsDocument = readsDocumentModel(staleEvaluation);
        return reevaluate(entry, message, () -> {
            CommitAttempt original = message.getContext(CommitAttempt.class).orElse(null);
            CommitAttempt attempt = new CommitAttempt();
            // The conflict only tells when the conflicting Models changed; others can have changed since.
            Long current;
            try {
                CommitAttempt result = retry(attempt, message, retryStateIndex, true, readsDocument, conflict);
                current = staleState(attempt);
                if (current == null && changesNothing(result)) { current = missedCommit(result, null); }
                if (current == null) { return result; }
            } catch (Throwable failure) {
                current = staleState(attempt);
                if (current == null) { current = missedCommit(attempt, failure); }
                if (current == null) { throw failure; }
            }
            restoreContext(message, original);
            return retry(attempt, message, current, false, readsDocument, conflict);
        });
    }

    private CommitAttempt retry(CommitAttempt attempt, DeserializingMessage message, long stateIndex, boolean provisional,
                                boolean readsDocument, CommitModelsResult conflict) {
        CommitLoader loader = new CommitLoader(stateIndex, false, false, readsDocument);
        if (provisional) { loader.provisionalBoundary = stateIndex; }
        return validateCascadingAssertions(expandCascadeDeletes(
                ModelReducer.retry(attempt, message, loader, conflict), message));
    }

    private static long retryStateIndex(
            CommitAttempt evaluation,
            CommitModelsResult conflict) {
        long result = evaluation.readStateIndex();
        for (var current : conflict.getConflicts()) {
            result = Math.max(
                    result,
                    Math.max(
                            current.getCurrentStateIndex(),
                            current.getCurrentRelationStateIndex()));
        }
        return result;
    }

    private CommitAttempt evaluate(
            CommitAttempt attempt,
            DeserializingMessage initialMessage,
            boolean mayAssumeAbsent,
            LoadedAhead ahead) {
        PrefetchSlot cached = ExplicitModelTarget.of(initialMessage) != null
                ? null : prefetch(initialMessage);
        if (cached != null) {
            if (repository.supplyCurrentModel(
                    cached.target.modelId(), cached.target.modelType(), cached)) {
                return evaluate(attempt, initialMessage, cached, null);
            }
        }
        PrefetchSlot absent = mayAssumeAbsent ? assumeAbsent(initialMessage) : null;
        CommitAttempt evaluation = evaluate(attempt, initialMessage, absent, absent == null ? ahead : null);
        if (absent != null && evaluation.transitions().stream().noneMatch(
                change -> change.active() && change.after() != null && change.before() == null
                          && change.modelId().equals(absent.target.modelId()))) {
            // Only a commit that creates the Model asserts its absence. Any other outcome, such as a factory that
            // returned null, could differ for a Model that exists: verify the assumption against storage.
            absent.assumedAbsent.ensureReadBoundary();
        }
        return evaluation;
    }

    /**
     * A command that can only create its Model needs no previous value. Assume the Model is absent instead of reading
     * it: the commit asserts the absence, and a Model that does exist returns the ordinary conflict and reload.
     */
    private PrefetchSlot assumeAbsent(DeserializingMessage message) {
        MutationPlan.ResolvedModel target = createdModel(message);
        CommitAttempt absent = target == null ? null : repository.assumeAbsentContext(target);
        return absent == null ? null : new PrefetchSlot(target, absent);
    }

    /** The Model of a command that can only create it, or {@code null} if its commit does not assert the absence. */
    private MutationPlan.ResolvedModel createdModel(DeserializingMessage message) {
        if (conflictPolicy != ModelConflictPolicy.RETRY || maxConflictRetries == 0
            || conflictResolver != DefaultModelConflictResolver.INSTANCE
            || ExplicitModelTarget.of(message) != null
            || message.getContext(EagerReadBoundary.class).isPresent()) {
            return null;
        }
        MutationPlan definition = definitionFor(message.getPayloadClass());
        if (!definition.targets().isDirectSingleTarget() || !definition.reducer().createsWithoutState()) {
            return null;
        }
        MutationPlan.ResolvedModel target = definition.targets().resolveSingle(message);
        EntityMetadata metadata = EntityMetadata.validate(target.modelType());
        var configuration = metadata.rootConfiguration().orElseThrow();
        if (!target.access().writes() || !configuration.eventSourced() || metadata.hasAliases()
            // A subtype could declare aliases or parent constraints that the declared type does not show.
            || !Modifier.isFinal(target.modelType().getModifiers())
            || parentConstraints.requiresStorageBoundary(target.modelType())
            || definition.reducer().requiresCascadeStorageBoundary(message, target.modelType(), false)
            || configuration.conflictPolicy() != ModelConflictPolicy.DEFAULT
               && configuration.conflictPolicy() != ModelConflictPolicy.RETRY) {
            return null;
        }
        return target;
    }

    private CommitAttempt evaluate(
            CommitAttempt attempt,
            DeserializingMessage initialMessage,
            PrefetchSlot prefetched,
            LoadedAhead ahead) {
        CommitLoader loader = new CommitLoader(null, false, false, false, initialMessage, prefetched);
        loader.ahead = ahead;
        return evaluateWith(loader, attempt, initialMessage);
    }

    private CommitAttempt evaluateWith(CommitLoader loader, CommitAttempt attempt, DeserializingMessage message) {
        CommitAttempt result = validateCascadingAssertions(expandCascadeDeletes(
                ModelReducer.apply(attempt, List.of(message), loader), message));
        message.getContext(ChangeSet.Steps.class).map(ChangeSet.Steps::evaluation)
                .filter(changes -> changes.revision() != null).ifPresent(changes -> requireRevision(message, changes, result));
        return result;
    }

    private CommitAttempt validateCascadingAssertions(CommitAttempt evaluation) {
        ModelReducer.assertResults(evaluation, compiler);
        return evaluation;
    }

    private CommitAttempt rebase(
            ModelBatchScope.CommitCoordination entry,
            DeserializingMessage message,
            CommitAttempt evaluation,
            long stateIndex,
            boolean migration) {
        List<CommitAttempt.Step> steps = evaluation.steps();
        // ACCEPT reapplies at the runtime's requested boundary while holding its admission session.
        // Keep this existing apply-only path free of waits on speculative producers.
        return ModelBatchScope.reapply(entry,
                () -> {
                    CommitAttempt reapplied = ModelReducer.reapplySteps(
                            new CommitAttempt(),
                            steps.stream()
                                    .filter(step -> !(step.message().getPayload()
                                            instanceof CascadedModelDeletion))
                                    .toList(),
                            new CommitLoader(
                                    stateIndex, true, migration,
                                    readsDocumentModel(evaluation)));
                    return migration ? expandMigrationDeletes(message, reapplied) : expandCascadeDeletes(reapplied, message);
                });
    }

    private CompletableFuture<CommitAttempt> reevaluate(
            ModelBatchScope.CommitCoordination entry, DeserializingMessage message, Supplier<CommitAttempt> action) {
        ThreadLocalContext.Snapshot context = message.captureContext();
        Supplier<CommitAttempt> evaluation = () -> context.supply(() -> ModelBatchScope.evaluate(entry, action));
        try {
            return entry.afterDependencies(evaluation, !localHandlingEnabled.getAsBoolean());
        } catch (Throwable failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Adds internal, non-published delete substeps grouped by the ordinary change that caused each cascade.
     * The ordinary evaluation path only pays the single final-value scan below; graph reconstruction is exclusive to
     * actual logical deletions.
     */
    private CommitAttempt expandCascadeDeletes(
            CommitAttempt evaluation, DeserializingMessage message) {
        return expandCascadeDeletes(evaluation, message, true);
    }

    @lombok.SneakyThrows
    private CommitAttempt expandCascadeDeletes(
            CommitAttempt evaluation, DeserializingMessage message, boolean schedule) {
        try {
            return parentConstraints.evaluate(deadlines.evaluate(expandCascadeDeletes(evaluation), message, schedule));
        } catch (Exception failure) {
            throw repository.preparationFailure(commitId(message), evaluation.readStateIndex(), failure);
        }
    }

    private record MigrationCascade(boolean enabled) {}

    private final AtomicBoolean warnedAboutMigrationCascade = new AtomicBoolean();

    private CommitAttempt expandMigrationDeletes(DeserializingMessage message, CommitAttempt evaluation) {
        if (message.getContext(MigrationCascade.class).orElseThrow().enabled()) {
            return expandCascadeDeletes(evaluation);
        }
        if (evaluation.transitions().stream().anyMatch(change -> change.after() == null)
            && !warnedAboutMigrationCascade.getAndSet(true)) {
            log.warn("The connected Runtime does not support cascading deletions while published events are migrated. "
                     + "Children of a Model that is deleted by a migrated event are kept, also if their @Parent has "
                     + "deleteOnParentDeletion = true. Upgrade the Runtime and rebuild the target to delete them.");
        }
        return evaluation;
    }

    private CommitAttempt expandCascadeDeletes(
            CommitAttempt evaluation) {
        LinkedHashMap<String, Change> latestTransitions =
                new LinkedHashMap<>();
        LinkedHashSet<String> explicitlyDeleted = new LinkedHashSet<>();
        for (CommitAttempt.Step step : evaluation.steps()) {
            for (Change transition : step.changes()) {
                latestTransitions.put(transition.modelId(), transition);
                if (transition.existedBefore() && transition.after() == null) {
                    explicitlyDeleted.add(transition.modelId());
                }
            }
        }
        explicitlyDeleted.removeIf(modelId -> latestTransitions.get(modelId).after() != null);
        if (explicitlyDeleted.isEmpty()) {
            return evaluation;
        }
        evaluation.ensureReadBoundary();
        ModelReadBoundary boundary = ModelReadBoundary.state(
                evaluation.readStateIndex(), !evaluation.readsDurableStateOnly());
        ModelBatchScope.Snapshot snapshot = repository.graphStagedValues(boundary).withValues(evaluation.localValues());
        Map<String, ModelGraphResolver.ModelNode> models = new LinkedHashMap<>();
        Map<String, Entity<?>> constrainedValues = new LinkedHashMap<>();
        Map<String, List<ModelGraphEdge>> storedChildren = new LinkedHashMap<>();
        LinkedHashSet<ModelGraphEdge> edges = new LinkedHashSet<>();
        Map<String, List<ModelGraphEdge>> finalChildren = new LinkedHashMap<>();
        latestTransitions.values().forEach(change -> {
            repository.modelName(change.modelType());
            if (change.after() != null) {
                EntityMetadata.validate(change.modelType()).parentRelationships(change.modelId(), change.after()).stream()
                        .filter(parent -> parent.deleteOnParentDeletion())
                        .map(parent -> parent.asGraphEdge(change.modelId()))
                        .forEach(edge -> finalChildren.computeIfAbsent(edge.getParentId(), ignored -> new ArrayList<>())
                                .add(edge));
            }
        });
        Set<String> cascaded = new LinkedHashSet<>(ModelRelationshipQueries.descendants(explicitlyDeleted, frontier -> {
            List<String> missing = frontier.stream().filter(parent -> !storedChildren.containsKey(parent)).toList();
            if (!missing.isEmpty()) {
                // Keep the first frontier narrow; only known cascade children need recursive metadata.
                ModelGraphResolver.Relations relations = snapshot.read(() -> storedChildren.isEmpty()
                        ? repository.loadGraphRelations(missing, ModelRelationshipRead.Direction.CHILDREN,
                                                        boundary, snapshot.values(), false)
                        : repository.loadCascadeRelations(missing, boundary, snapshot.values()),
                        ModelGraphResolver.Relations::changed);
                models.putAll(relations.models());
                relations.completeCollections().forEach(parent -> storedChildren.put(parent, new ArrayList<>()));
                relations.edges().stream().filter(edge -> relations.completeCollections().contains(edge.getParentId()))
                        .forEach(edge -> storedChildren.get(edge.getParentId()).add(edge));
            }
            List<ModelGraphEdge> children = new ArrayList<>();
            frontier.stream().flatMap(parent -> storedChildren.getOrDefault(parent, List.of()).stream())
                    .filter(ModelGraphEdge::isDeleteOnParentDeletion)
                    .filter(edge -> !latestTransitions.containsKey(edge.getChildId()))
                    .filter(edge -> {
                        ModelGraphResolver.ModelNode model = models.get(edge.getChildId());
                        if (model.knownType() == null
                            || EntityMetadata.of(model.knownType()).constrainedParentReferences().isEmpty()) {
                            return true;
                        }
                        // SDK-local protection can be newer than the stored owning policy. Validate the current
                        // declaration before deleting the child, otherwise the later parent check would see no survivor.
                        Entity<?> child = constrainedValues.computeIfAbsent(model.id(), ignored -> model.entity().get());
                        return EntityMetadata.of(child.type()).parentRelationships(model.id(), child.get()).stream()
                                .anyMatch(parent -> parent.deleteOnParentDeletion()
                                        && parent.parentId().equals(edge.getParentId()));
                    }).forEach(children::add);
            frontier.forEach(parent -> children.addAll(finalChildren.getOrDefault(parent, List.of())));
            edges.addAll(children);
            return children.stream().map(ModelGraphEdge::getChildId).toList();
        }));
        Map<String, Class<?>> types = new LinkedHashMap<>();
        explicitlyDeleted.forEach(id -> types.put(id, latestTransitions.get(id).modelType()));
        cascaded.forEach(id -> {
            Change change = latestTransitions.get(id);
            ModelGraphResolver.ModelNode model = models.get(id);
            types.put(id, change != null ? change.modelType()
                    : model.knownType() != null ? model.knownType() : model.entity().get().type());
        });
        // Verify the pinned values, including explicitly deleted DOCUMENT roots, before applying batch/final values.
        // A lost document version remains a terminal preparation conflict, even when no child is cascaded.
        if (cascaded.isEmpty()) {
            repository.loadGraphValues(types, boundary, Map.of(), false);
            // The Runtime must still detect children attached after this read boundary.
            evaluation.cascadeRoots(explicitlyDeleted);
            return evaluation;
        }

        Map<String, ModelGraphResolver.Revision> revisions = repository.loadGraphRevisions(types, boundary);

        List<Change> transitions = cascaded.stream()
                .map(id -> {
                    ModelGraphResolver.Revision stored = revisions.get(id);
                    Entity<?> staged = snapshot.values().get(id);
                    Change change = latestTransitions.get(id);
                    boolean overlaid = change != null || staged != null;
                    Object overlay = change != null ? change.after() : staged == null ? null : staged.get();
                    long sequence = stored.head() == null ? -1L : stored.head().getSequenceNumber();
                    if (overlaid) {
                        return Change.applied(id, types.get(id), sequence, overlay, null, null, null, true);
                    }
                    return Change.cascaded(id, types.get(id), sequence,
                            stored.head() != null && !stored.head().isDeleted(), () -> stored.entity().get().get());
                })
                .toList();
        List<CommitAttempt.Step> steps =
                new ArrayList<>(evaluation.steps());
        Map<String, Integer> causes = new LinkedHashMap<>();
        for (int index = 0; index < steps.size(); index++) {
            for (Change change : steps.get(index).changes()) {
                if (explicitlyDeleted.contains(change.modelId()) && change.after() == null) {
                    causes.put(change.modelId(), index);
                }
            }
        }
        Map<String, List<String>> children = new LinkedHashMap<>();
        edges.stream().filter(ModelGraphEdge::isDeleteOnParentDeletion)
                .forEach(edge -> children.computeIfAbsent(edge.getParentId(), ignored -> new ArrayList<>())
                .add(edge.getChildId()));
        // The last owning deletion wins. Visit later causes first so a shared subtree is claimed
        // once instead of repeatedly relabelling it for every longer path through a DAG.
        for (String root : explicitlyDeleted.stream().sorted(java.util.Comparator.comparingInt(causes::get).reversed()).toList()) {
            java.util.ArrayDeque<String> frontier = new java.util.ArrayDeque<>(List.of(root));
            while (!frontier.isEmpty()) {
                String parent = frontier.removeFirst();
                int cause = causes.get(parent);
                for (String child : children.getOrDefault(parent, List.of())) {
                    if (cascaded.contains(child) && !causes.containsKey(child)) {
                        causes.put(child, cause);
                        frontier.addLast(child);
                    }
                }
            }
        }
        Map<Integer, List<Change>> groups = new java.util.TreeMap<>();
        Map<Integer, List<String>> rootsByCause = new LinkedHashMap<>();
        explicitlyDeleted.forEach(id -> rootsByCause.computeIfAbsent(causes.get(id), ignored -> new ArrayList<>()).add(id));
        transitions.forEach(change -> groups.computeIfAbsent(
                Objects.requireNonNull(causes.get(change.modelId()), "Cascade cause"), ignored -> new ArrayList<>()).add(change));
        groups.forEach((cause, changes) -> {
            DeserializingMessage source = evaluation.steps().get(cause).message();
            List<String> roots = List.copyOf(rootsByCause.get(cause));
            DeserializingMessage cascadeMessage = source.withMessage(new Message(
                    new CascadedModelDeletion(roots), source.getMetadata(), null, source.getTimestamp()));
            steps.add(new CommitAttempt.Step(cascadeMessage, List.copyOf(changes), cause));
            evaluation.stageDeletions(changes, change -> {
                Entity<?> pending = snapshot.values().get(change.modelId());
                ModelGraphResolver.Revision stored = revisions.get(change.modelId());
                return pending != null || stored.head() == null ? CommitAttempt.revised(pending, change)
                        : ImmutableModelRoot.deletion(change.modelId(), change.modelType(), stored.head(), stored.entity());
            });
        });
        LinkedHashSet<String> readModelIds =
                new LinkedHashSet<>(evaluation.readModelIds());
        LinkedHashSet<String> applyReadModelIds =
                new LinkedHashSet<>(evaluation.readModelIds(ModelConflictPolicy.ACCEPT));
        Map<String, Class<?>> readModelTypes =
                new LinkedHashMap<>(evaluation.readModelTypes());
        transitions.forEach(transition -> {
            readModelIds.add(transition.modelId());
            applyReadModelIds.add(transition.modelId());
            readModelTypes.putIfAbsent(
                    transition.modelId(), transition.modelType());
        });
        evaluation.evaluated(
                evaluation.readStateIndex(), readModelIds, applyReadModelIds,
                readModelTypes, steps);
        evaluation.cascadeRoots(explicitlyDeleted);
        return evaluation;
    }

    /**
     * The Model that a Graph selects, instead of the Models of that type that the update itself names. Without an ID the
     * update selects its own Models, while the type of the Graph counts as registered.
     */
    record ExplicitModelTarget(String modelId, Class<?> modelType, Set<String> replaced) {
        ExplicitModelTarget(String modelId, Class<?> modelType) { this(modelId, modelType, Set.of()); }

        /** Returns the target of an update that was made through a Graph, or null. */
        static ExplicitModelTarget of(DeserializingMessage message) {
            return message.getContext(ExplicitModelTarget.class).filter(target -> target.modelId != null).orElse(null);
        }

        /** Whether the update was made through a Graph of which the Model cannot have the given type. */
        static boolean excludes(DeserializingMessage message, Class<?> type) {
            ExplicitModelTarget target = of(message);
            return target != null && !target.selects(type);
        }

        boolean selects(Class<?> type) { return EntityMetadata.compatibleTypes(type, modelType); }

        IllegalArgumentException unchanged(Class<?> update, Object changed) {
            return new IllegalArgumentException("%s cannot be applied to %s '%s': it changes %s instead".formatted(
                    update.getName(), modelType.getSimpleName(), modelId, changed));
        }
    }

    /** The Models by ID that a checked Graph changed in memory. */
    record LocalValues(Map<String, Entity<?>> values) {
    }

    enum AutomaticExecution { INSTANCE }

    private final class CommitLoader implements ModelReducer.SubstepResolver {
        @Override
        public DefaultModelRepository repository() { return repository; }
        @Override public MutationPlan.Compiler compiler() { return compiler; }

        @Override
        public void releaseTarget(DeserializingMessage added, DeserializingMessage source) {
            ExplicitModelTarget target = ExplicitModelTarget.of(added);
            if (target == null) { return; }
            // The message that it was made of keeps its target.
            added.withoutContext(ExplicitModelTarget.class);
            Class<?> type = target.modelType();
            MutationPlan definition = definitions.apply(added.getPayloadClass(), type);
            if (definition.reducer().onlyChangesOthersThan(type)) { return; }
            // The Graph selects its Model instead of the one that the update names, also in what is made of that update.
            Set<String> replaced = new LinkedHashSet<>(target.replaced());
            if (replaced.isEmpty()) {
                replaced.addAll(definitions.apply(source.getPayloadClass(), type).targets().named(source.getPayload(), type));
                replaced.add(target.modelId());
            }
            boolean sameModel = replaced.containsAll(definition.targets().named(added.getPayload(), type));
            added.putContext(ExplicitModelTarget.class,
                             new ExplicitModelTarget(sameModel ? target.modelId() : null, type, replaced));
        }

        @Override
        public DeserializingMessage interceptEvent(DeserializingMessage update) {
            return applyOnly || migration || update.getMessageType() == MessageType.EVENT
                    ? update : repositoryCommit.interceptEvent(update);
        }

        private Long pinnedStateIndex;
        private final boolean applyOnly;
        private final boolean migration;
        private final boolean advanceIncompleteDocumentBoundary;
        private final DeserializingMessage directMessage;
        private final PrefetchSlot prefetched;
        private boolean requiresStorageBoundary;
        /** The boundary of this evaluation when it can precede commits that had already completed. */
        private Long provisionalBoundary;
        /** What this loader read first, at the boundary of all its further reads. */
        private CommitAttempt first;
        /** Set once the provisional boundary turned out not to be the current one. */
        private volatile Long currentBoundary;
        /** Whether the cache supplied the provisional boundary, instead of an earlier conflict. */
        private boolean cachedBoundary;
        private Supplier<? extends RuntimeException> incompleteHistory;
        /** Whether the provisional boundary is that of a Graph, at which even the initial state can be stale. */
        private boolean boundaryOfView;
        /** The first context at the provisional boundary. */
        private CommitAttempt initial;
        private boolean assertionsOnly;
        private boolean durableOnly;
        private boolean permitsDeferredBoundary;
        private CommitAttempt deferredContext;
        /** What was loaded while the message waited for its turn, to use or, before that, to fill. */
        private LoadedAhead ahead;
        private boolean loadingAhead;
        /** Whether the initial state was loaded before the handlers of earlier messages had returned. */
        private boolean loadedAhead;
        private boolean aliasLoadedAhead;
        private final Map<String, Entity<?>> commitEntities = new LinkedHashMap<>();
        private Map<String, String> aliasResolutions = Map.of();
        private final Map<AncestorPlanKey, AncestorPlan> ancestorPlans =
                new LinkedHashMap<>();

        private record AncestorPlan(List<MutationPlan.ResolvedModel> targets,
                                    ModelAncestorResolver.AncestorReads reads) {
        }

        @Override
        public long nestedBoundary(long readStateIndex) {
            if (deferredContext != null) {
                deferredContext.ensureReadBoundary();
                return deferredContext.readStateIndex();
            }
            if (cachedBoundary) { requireCurrentState(); }
            return readStateIndex;
        }

        @Override
        public void confirmState() {
            // Later reads would establish this boundary, and repeat the evaluation if the initial state is not current.
            if (deferredContext != null) { deferredContext.ensureReadBoundary(); }
            if (provisionalBoundary == null && currentBoundary == null) { return; }
            requireCurrentState();
            // From here on, the state is as good as one that was loaded just now.
            loadedAhead = aliasLoadedAhead = cachedBoundary = false;
            provisionalBoundary = null;
        }

        private void requireCurrentState() {
            if (currentBoundary == null) {
                try {
                    TrackModelUpdatesResult missed = eventStoreClient.trackModelUpdates(
                            new TrackModelUpdates(provisionalBoundary, 1, 0L)).join();
                    if (missed.getUpdates().isEmpty() && missed.getLastStateIndex() >= missed.getCurrentStateIndex()) { return; }
                    currentBoundary = missed.getCurrentStateIndex();
                } catch (RuntimeException unavailable) {
                    currentBoundary = provisionalBoundary;
                }
            }
            throw new CommitAttempt.StaleState();
        }

        private CommitLoader(Long pinnedStateIndex) {
            this(pinnedStateIndex, false, false, false, null, null);
        }

        private CommitLoader(
                Long pinnedStateIndex,
                boolean applyOnly,
                boolean migration) {
            this(pinnedStateIndex, applyOnly, migration, false, null, null);
        }

        private CommitLoader(
                Long pinnedStateIndex,
                boolean applyOnly,
                boolean migration,
                boolean advanceIncompleteDocumentBoundary) {
            this(
                    pinnedStateIndex, applyOnly, migration,
                    advanceIncompleteDocumentBoundary, null, null);
        }

        private CommitLoader(
                Long pinnedStateIndex,
                boolean applyOnly,
                boolean migration,
                boolean advanceIncompleteDocumentBoundary,
                DeserializingMessage directMessage,
                PrefetchSlot prefetched) {
            this.pinnedStateIndex = pinnedStateIndex;
            this.applyOnly = applyOnly;
            this.migration = migration;
            this.advanceIncompleteDocumentBoundary =
                    advanceIncompleteDocumentBoundary;
            this.directMessage = directMessage;
            this.prefetched = prefetched;
        }

        @Override
        public ModelReducer.ResolvedSubstep resolve(
                DeserializingMessage substep,
                Long requestedStateIndex,
                Map<String, Entity<?>> staged) {
            ModelReducer.ResolvedSubstep resolved = resolveOnce(substep, requestedStateIndex, staged);
            // The methods of a subtype that was not known take part as well.
            return learnedSubtypes(substep, resolved)
                    ? resolveOnce(substep, resolved.context().readStateIndex(), staged) : resolved;
        }

        /** Whether a Model was found with a type that the evaluation of this update did not know yet. */
        private boolean learnedSubtypes(DeserializingMessage message, ModelReducer.ResolvedSubstep resolved) {
            List<Class<?>> found = null;
            for (MutationPlan.ResolvedModel target : resolved.context().targets()) {
                if (Modifier.isFinal(target.modelType().getModifiers())) { continue; }
                Entity<?> entity = resolved.context().entity(target.modelId());
                Object value = entity == null ? null : entity.get();
                if (value != null && !definitionFor(message).typesOf(target.modelType()).contains(value.getClass())) {
                    if (found == null) { found = new ArrayList<>(); }
                    found.add(value.getClass());
                }
            }
            if (found != null) { subtypes.accept(found); }
            return found != null;
        }

        private ModelReducer.ResolvedSubstep resolveOnce(
                DeserializingMessage substep,
                Long requestedStateIndex,
                Map<String, Entity<?>> staged) {
            Long boundary = requestedStateIndex == null ? pinnedStateIndex : requestedStateIndex;
            if (pinnedStateIndex != null && !pinnedStateIndex.equals(boundary)) {
                throw new IllegalStateException(
                        "Pinned model evaluation moved from state index %d to %d"
                                .formatted(pinnedStateIndex, boundary));
            }
            MutationPlan definition = definitionFor(substep);
            requiresStorageBoundary |= definition.reducer().requiresStorageBoundary()
                    || EagerReadBoundary.storage(substep);
            permitsDeferredBoundary = substep == directMessage && definition.reducer().permitsDeferredBoundary()
                    && substep.getContext(EagerReadBoundary.class).isEmpty();
            if (substep == directMessage && prefetched != null && prefetched.assumedAbsent != null
                && requestedStateIndex == null && staged.isEmpty()) {
                MutationPlan.ResolvedModel target = prefetched.target;
                deferredContext = prefetched.assumedAbsent;
                commitEntities.put(target.modelId(), deferredContext.entity(target.modelId()));
                return new ModelReducer.ResolvedSubstep(deferredContext, definition.reducer());
            }
            if (substep == directMessage
                && prefetched != null
                && prefetched.entity != null
                && requestedStateIndex == null
                && staged.isEmpty()) {
                MutationPlan.ResolvedModel target = prefetched.target;
                CommitAttempt context = CommitAttempt.createSingle(
                        prefetched.stateIndex, target.modelId(), target.modelType(), target.access(),
                        target.sourceProperties(), prefetched.entity);
                if (DeserializingMessage.getMessageBatchIndex() >= 0) {
                    context = repository.overlayPendingContext(context, prefetched.started);
                }
                if (prefetched.deferBoundary) {
                    context.withDeferredBoundary(() -> repository.verifyCurrentModelBoundary(
                            target.modelId(), prefetched.modelStateIndex));
                    deferredContext = context;
                } else {
                    provisional(context);
                }
                commitEntities.put(target.modelId(), context.entity(target.modelId()));
                return new ModelReducer.ResolvedSubstep(context, definition.reducer());
            }
            ExplicitModelTarget explicitTarget = ExplicitModelTarget.of(substep);
            MutationPlan.Resolution resolution = definition.targets().resolve(substep, explicitTarget, applyOnly);
            if (assertionsOnly) { resolution = withCheckedModel(resolution, substep, explicitTarget); }
            if (boundary == null && !applyOnly && !requiresStorageBoundary) {
                for (MutationPlan.ResolvedModel target : resolution.models()) {
                    if ((assertionsOnly || target.access().writes())
                        && requiresStorageBoundary(definition, substep, target.modelType(), assertionsOnly)) {
                        // A child cache cursor does not prove that a later-read ancestor is still current.
                        // Standalone assertions have no commit conflict check to repair a stale successful result.
                        requiresStorageBoundary = true;
                        break;
                    }
                }
            }
            if (boundary == null && !applyOnly && !requiresStorageBoundary) {
                for (MutationPlan.DeferredWriteTarget target : resolution.deferredWrites()) {
                    if (requiresStorageBoundary(definition, substep, target.modelType(), assertionsOnly)) {
                        // Result-bound writes can have only read-only inputs until Apply selects the actual target.
                        requiresStorageBoundary = true;
                        break;
                    }
                }
            }
            return new ModelReducer.ResolvedSubstep(
                    resolveIdentities(resolution, boundary, staged), definition.reducer());
        }

        /** A check on a Graph concerns its Model for cascading rules and parents, also if its own rules do not use it. */
        private MutationPlan.Resolution withCheckedModel(
                MutationPlan.Resolution resolution, DeserializingMessage message, ExplicitModelTarget checked) {
            return checked == null || resolution.models().stream().anyMatch(m -> m.modelId().equals(checked.modelId()))
                   || resolution.ancestorDependencies().isEmpty()
                      && definitionFor(message).typesOf(checked.modelType()).stream().noneMatch(
                              type -> compiler.cascadePlan(type).matches(message, true)) ? resolution
                    : resolution.with(new MutationPlan.ResolvedModel(
                            checked.modelId(), checked.modelType(), MutationPlan.Access.READ_ONLY, List.of()));
        }

        @Override
        public ModelReducer.ResolvedSubstep resolveAssertion(
                DeserializingMessage message, CommitAttempt context, Map<String, Entity<?>> values) {
            ModelReducer.ResolvedSubstep resolved = resolveAssertionOnce(message, context, values);
            return learnedSubtypes(message, resolved) ? resolveAssertionOnce(message, context, values) : resolved;
        }

        private ModelReducer.ResolvedSubstep resolveAssertionOnce(
                DeserializingMessage message, CommitAttempt context, Map<String, Entity<?>> values) {
            MutationPlan definition = definitionFor(message);
            if (definition.reducer().requiresStorageBoundary()) { context.ensureReadBoundary(); }
            ExplicitModelTarget explicit = ExplicitModelTarget.of(message);
            MutationPlan.Resolution resolution = withCheckedModel(
                    definition.targets().resolve(message, explicit, false), message, explicit);
            return new ModelReducer.ResolvedSubstep(
                    resolveIdentities(resolution, context.readStateIndex(), values), definition.reducer());
        }

        @Override
        public CommitAttempt resolveAssertion(
                DeserializingMessage message, MutationPlan.AssertionScope scope,
                EntityMetadata.ExecutableParameters parameters,
                CommitAttempt context, Map<String, Entity<?>> staged) {
            MutationPlan.Resolution resolution = MutationPlan.bind(
                    message, parameters, scope, context, graphProperties(message));
            Map<String, Entity<?>> values = new LinkedHashMap<>(staged);
            values.putAll(context.entities());
            return resolve(resolution, context.readStateIndex(), values);
        }

        private List<String> graphProperties(DeserializingMessage message) {
            ExplicitModelTarget explicit = ExplicitModelTarget.of(message);
            return explicit == null ? List.of() : definitionFor(message).targets().replacedByGraph(explicit);
        }

        private CommitAttempt resolveIdentities(MutationPlan.Resolution resolution, Long boundary,
                                                Map<String, Entity<?>> staged) {
            try {
                return resolveSelected(resolution, boundary, staged);
            } catch (Throwable failure) {
                ModelBatchScope.failedLookup(Stream.concat(
                        resolution.models().stream().map(MutationPlan.ResolvedModel::modelId),
                        resolution.aliasTargets().stream().flatMap(target -> target.values().stream())
                                .map(MutationPlan.AliasValue::lookup)).toList());
                throw failure;
            }
        }

        private CommitAttempt resolveSelected(MutationPlan.Resolution resolution, Long boundary,
                                              Map<String, Entity<?>> staged) {
            if (resolution.aliasTargets().isEmpty()) { return resolve(resolution, boundary, staged); }
            List<String> lookups = resolution.aliasTargets().stream().flatMap(target -> target.values().stream())
                    .map(MutationPlan.AliasValue::lookup).distinct().toList();
            var response = aliasOwners(lookups);
            if (response.getStreams().size() != lookups.size()) {
                throw new EventSourcingException("Explicit alias lookup returned an unexpected stream count");
            }
            long selectedBoundary = boundary == null ? response.getStateIndex() : boundary;
            Map<String, String> owners = new LinkedHashMap<>();
            List<io.fluxzero.common.api.modeling.ModelAliasObservation> observations = new ArrayList<>();
            for (int i = 0; i < lookups.size(); i++) {
                var stream = response.getStreams().get(i);
                if (!lookups.get(i).equals(stream.getModelId())) {
                    throw new EventSourcingException("Explicit alias lookup returned an unexpected identity");
                }
                var head = stream.getHead();
                if (head != null && head.getStateIndex() > selectedBoundary) {
                    CommitAttempt.noteMovedRead();
                    throw new CommitAttempt.ReadBoundaryConflict(lookups.get(i), response.getStateIndex());
                }
                String owner = head == null ? null : head.getModelId();
                owners.put(lookups.get(i), owner);
                observations.add(new io.fluxzero.common.api.modeling.ModelAliasObservation(lookups.get(i), owner));
            }
            Map<String, MutationPlan.ResolvedModel> targets = new LinkedHashMap<>();
            resolution.models().forEach(target -> MutationPlan.merge(targets, target));
            Map<EntityMetadata.ModelParameter, MutationPlan.DirectReferences> references =
                    new LinkedHashMap<>(resolution.references());
            List<ModelAliasSelection> selections = new ArrayList<>();
            ModelBatchScope.Snapshot pending = !overlaysPending() ? ModelBatchScope.Snapshot.EMPTY
                    : repository.graphStagedValues(io.fluxzero.common.api.modeling.ModelReadBoundary.current());
            Map<String, Entity<?>> visible = new LinkedHashMap<>(pending.values());
            visible.putAll(staged);
            for (MutationPlan.AliasTarget target : resolution.aliasTargets()) {
                Set<String> selectedOwners = new LinkedHashSet<>();
                boolean missing = false;
                List<MutationPlan.AliasValue> found = new ArrayList<>();
                for (MutationPlan.AliasValue selector : target.values()) {
                    String owner = owners.get(selector.lookup());
                    if (owner != null && visible.containsKey(owner)) {
                        pending.overlayExactIdentity(owner, target.modelType());
                        Object value = visible.get(owner).get();
                        if (value == null || !EntityMetadata.of(value.getClass()).aliases(value)
                                .contains(selector.lookup())) { owner = null; }
                    }
                    for (var entry : visible.entrySet()) {
                        Object value = entry.getValue().get();
                        if (value != null && target.modelType().isInstance(value)
                            && EntityMetadata.of(value.getClass()).aliases(value).contains(selector.lookup())) {
                            // Storage may still refuse the pending update that uses this alias.
                            pending.overlayExactIdentity(entry.getKey(), target.modelType());
                            if (owner != null && !owner.equals(entry.getKey())) {
                                throw new IllegalStateException("Alias '" + selector.lookup() + "' has multiple owners");
                            }
                            owner = entry.getKey();
                        }
                    }
                    if (owner == null) { missing = true; }
                    else { selectedOwners.add(owner); found.add(selector); }
                }
                if (selectedOwners.size() > 1) {
                    throw new IllegalStateException("Alias selectors for " + target.modelType().getName()
                            + " address different Models: " + selectedOwners);
                }
                String owner = selectedOwners.isEmpty() ? null : selectedOwners.iterator().next();
                if (owner != null) {
                    MutationPlan.merge(targets, new MutationPlan.ResolvedModel(owner, target.modelType(), target.access(),
                            target.values().stream().map(value -> value.property().property().name()).distinct().toList()));
                }
                if (target.parameter() != null) {
                    references.put(target.parameter(), new MutationPlan.DirectReferences(true, owner, List.of()));
                }
                selections.add(new ModelAliasSelection(target, owner, missing, List.copyOf(found)));
            }
            var selected = new MutationPlan.Resolution(List.copyOf(targets.values()), resolution.deferredWrites(),
                    resolution.ancestorDependencies(), references).withPrimaryOnly();
            CommitAttempt loaded = resolve(selected, selectedBoundary, staged);
            for (ModelAliasSelection selection : selections) {
                if (selection.owner() == null) { continue; }
                Object value = visible.getOrDefault(selection.owner(), loaded.entity(selection.owner())).get();
                for (var selector : selection.foundSelectors()) {
                    if (value == null || !selector.matches(value)) {
                        throw new IllegalStateException("Alias '" + selector.lookup()
                                + "' belongs to a different property than '" + selector.property().property().name() + "'");
                    }
                }
            }
            return loaded.withIdentitySelections(selections, observations);
        }

        private GetModelEventsResult aliasOwners(List<String> lookups) {
            if (!loadingAhead && ahead != null && first == null && lookups.equals(ahead.lookups)) {
                aliasLoadedAhead = true;
                provisionalBoundary = ahead.owners.getStateIndex();
                ModelBatchScope.readsSince(ahead.started);
                return ahead.owners;
            }
            GetModelEventsResult result = eventStoreClient.getModelEvents(
                    new io.fluxzero.common.api.modeling.GetModelEventsByIdentity(
                    lookups.stream().map(id -> new io.fluxzero.common.api.modeling.ModelEventStreamRequest(id, -1L, 0))
                            .toList(), io.fluxzero.common.api.modeling.ModelReadBoundary.current(), 0,
                    io.fluxzero.common.api.modeling.GetModelEventsByIdentity.Selection.ALIAS));
            if (loadingAhead && first == null) {
                ahead.lookups = lookups;
                ahead.owners = result;
            }
            return result;
        }

        /** Whether changes by earlier messages of the batch are shown, which later messages can still wait for. */
        private boolean overlaysPending() { return !durableOnly && !loadingAhead; }

        private CommitAttempt resolve(
                MutationPlan.Resolution resolution, Long boundary, Map<String, Entity<?>> staged) {
            if (compiler.aliasTargets()) { resolution = resolution.withPrimaryOnly(); }
            if (deferredContext != null) {
                if (resolution.hasAncestorDependencies() || resolution.models().stream()
                        .anyMatch(target -> !commitEntities.containsKey(target.modelId()))) {
                    deferredContext.ensureReadBoundary();
                }
                boundary = deferredContext.readStateIndex();
            }
            AncestorPlanKey planKey = resolution.hasAncestorDependencies()
                    ? ancestorPlanKey(resolution, staged) : null;
            AncestorPlan ancestorPlan = ancestorPlans.get(planKey);
            List<MutationPlan.ResolvedModel> effectiveTargets = planKey == null
                    ? canonicalTargets(resolution.models()) : ancestorPlan == null ? null : ancestorPlan.targets();
            List<MutationPlan.ResolvedModel> missing = effectiveTargets == null ? List.of()
                    : effectiveTargets.stream()
                            .filter(target -> !commitEntities.containsKey(target.modelId()))
                            .toList();
            long stateIndex = boundary == null ? -1L : boundary;
            if (effectiveTargets == null) {
                CommitAttempt loaded = load(resolution, boundary, staged);
                stateIndex = loaded.readStateIndex();
                effectiveTargets = targets(loaded);
                ancestorPlan = new AncestorPlan(effectiveTargets, loaded.ancestorReads());
                ancestorPlans.put(planKey, ancestorPlan);
            } else if (boundary == null
                       || !missing.isEmpty()) {
                MutationPlan.Resolution loadResolution =
                        boundary == null
                                ? planKey == null ? resolution
                                        : resolution.withResolvedModels(effectiveTargets)
                                : new MutationPlan.Resolution(missing, List.of());
                if (resolution.primaryOnly()) { loadResolution = loadResolution.withPrimaryOnly(); }
                stateIndex = load(loadResolution, boundary, staged).readStateIndex();
                effectiveTargets = canonicalTargets(effectiveTargets);
            }
            MutationPlan.Resolution effectiveResolution = planKey == null && effectiveTargets == resolution.models()
                    ? resolution : resolution.withResolvedModels(effectiveTargets);
            LinkedHashMap<String, Entity<?>> selected = new LinkedHashMap<>();
            effectiveTargets.forEach(target -> selected.put(
                    target.modelId(), Objects.requireNonNull(
                            commitEntities.get(target.modelId()),
                            "Missing commit-scoped model " + target.modelId())));
            return CommitAttempt.create(stateIndex, effectiveResolution, selected)
                    .shareBoundary(deferredContext).incompleteHistory(incompleteHistory)
                    .withAncestorReads(ancestorPlan == null ? null : ancestorPlan.reads())
                    .withAliasResolutions(aliasResolutionsFor(resolution.models()));
        }

        private Map<String, String> aliasResolutionsFor(List<MutationPlan.ResolvedModel> targets) {
            if (aliasResolutions.isEmpty()) { return Map.of(); }
            Map<String, String> selected = new LinkedHashMap<>();
            for (MutationPlan.ResolvedModel target : targets) {
                String owner = aliasResolutions.get(target.modelId());
                if (owner != null) { selected.put(target.modelId(), owner); }
            }
            return selected;
        }

        private List<MutationPlan.ResolvedModel> canonicalTargets(List<MutationPlan.ResolvedModel> targets) {
            if (aliasResolutions.isEmpty()) { return targets; }
            Map<String, MutationPlan.ResolvedModel> result = new LinkedHashMap<>();
            for (MutationPlan.ResolvedModel target : targets) {
                String resolved = aliasResolutions.get(target.modelId());
                if (resolved != null && !resolved.equals(target.modelId())) {
                    if (target.access().writes()) {
                        throw new EventSourcingException("Writable model target '%s' resolved through alias to '%s'"
                                .formatted(target.modelId(), resolved));
                    }
                    target = new MutationPlan.ResolvedModel(
                            resolved, target.modelType(), target.access(), target.sourceProperties());
                }
                MutationPlan.merge(result, target);
            }
            return List.copyOf(result.values());
        }

        @Override
        public CommitAttempt resolveValidation(String id, Class<?> type, long boundary, Map<String, Entity<?>> values) {
            return resolve(new MutationPlan.Resolution(List.of(new MutationPlan.ResolvedModel(
                    id, type, MutationPlan.Access.READ_ONLY, List.of())), List.of()), boundary, values);
        }

        @Override
        public void prefetch(
                List<DeserializingMessage> messages,
                long readStateIndex,
                Map<String, Entity<?>> staged) {
            LinkedHashMap<String, MutationPlan.ResolvedModel> targets =
                    new LinkedHashMap<>();
            for (DeserializingMessage message : messages) {
                if (ExplicitModelTarget.of(message) != null) {
                    continue;
                }
                MutationPlan.Resolution resolution = definitionFor(message).targets().resolve(message, null, applyOnly);
                if (resolution.hasAncestorDependencies() || !resolution.aliasTargets().isEmpty()) {
                    continue;
                }
                resolution.models().stream()
                        .filter(target -> !commitEntities.containsKey(target.modelId()))
                        .forEach(target -> MutationPlan.merge(targets, target));
            }
            if (!targets.isEmpty()) {
                load(new MutationPlan.Resolution(
                                List.copyOf(targets.values()), List.of()),
                     readStateIndex, staged);
            }
        }

        @Override
        public ModelReducer.ResolvedSubstep resolveGraph(
                String modelId,
                Class<?> modelType,
                Long requestedStateIndex,
                Map<String, Entity<?>> staged) {
            Objects.requireNonNull(modelId, "modelId");
            Objects.requireNonNull(modelType, "modelType");
            MutationPlan.Resolution resolution =
                    new MutationPlan.Resolution(
                            List.of(new MutationPlan.ResolvedModel(
                                    modelId, modelType,
                                    MutationPlan.Access.READ_WRITE,
                                    List.of())),
                            List.of());
            Long boundary = requestedStateIndex == null ? pinnedStateIndex : requestedStateIndex;
            if (first == null && pinnedStateIndex == null && boundary != null
                && directMessage != null && directMessage.getPayload() instanceof Graph<?>) {
                if (EagerReadBoundary.storage(directMessage)) {
                    // The change itself still requires the revision from which it was computed.
                    boundary = null;
                    requiresStorageBoundary = true;
                } else {
                    provisionalBoundary = boundary;
                }
            }
            CommitAttempt loaded = load(resolution, boundary, staged);
            return new ModelReducer.ResolvedSubstep(
                    loaded, ModelReducer.EMPTY);
        }

        private CommitAttempt load(
                MutationPlan.Resolution resolution,
                Long boundary,
                Map<String, Entity<?>> staged) {
            if (compiler.aliasTargets()) { resolution = resolution.withPrimaryOnly(); }
            if (durableOnly) {
                // Callbacks can discover typed assertion dependencies that were not in their initial target plan.
                // Register those explicit types before a document head needs the local logical-name catalog.
                resolution.models().forEach(target -> repository.modelName(target.modelType()));
                resolution.ancestorDependencies().forEach(target -> repository.modelName(target.modelType()));
            }
            // A simple document write needs only its own revision. Acquire namespace proof lazily when it
            // discovers another dependency; complex preparation retains the eager coherent snapshot.
            boolean documentOnly = boundary == null && !requiresStorageBoundary && !migration
                    && !resolution.hasAncestorDependencies() && !resolution.models().isEmpty()
                    && resolution.models().stream().noneMatch(
                    target -> EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow().eventSourced());
            boolean deferred = documentOnly && permitsDeferredBoundary && !applyOnly && staged.isEmpty()
                    && DeserializingMessage.getMessageBatchIndex() < 0 && resolution.models().size() == 1
                    && conflictPolicy == ModelConflictPolicy.RETRY && maxConflictRetries > 0
                    && conflictResolver == DefaultModelConflictResolver.INSTANCE
                    && resolution.models().stream().allMatch(target -> {
                        EntityMetadata metadata = EntityMetadata.validate(target.modelType());
                        ModelConflictPolicy policy = metadata.rootConfiguration().orElseThrow().conflictPolicy();
                        return target.access().writes() && java.lang.reflect.Modifier.isFinal(target.modelType().getModifiers())
                               && !metadata.hasAliases() && metadata.parentReferences().isEmpty()
                               && (policy == ModelConflictPolicy.DEFAULT || policy == ModelConflictPolicy.RETRY);
                    });
            CommitAttempt loaded = loadedAhead(resolution, boundary, staged);
            if (loaded == null) {
                loaded = deferred ? repository.loadDeferredDocumentContext(resolution)
                    : boundary == null && (requiresStorageBoundary || documentOnly) && !migration
                    ? repository.loadCurrentContext(resolution, staged, overlaysPending())
                    : advanceIncompleteDocumentBoundary
                    ? repository.loadRebaseContext(
                            resolution, boundary, staged, true, migration)
                    : migration
                            ? repository.loadContext(
                                    resolution, boundary, staged, true, true)
                            : repository.loadContext(
                                    resolution, boundary, staged, overlaysPending());
                // The cache only gets better while the message waits, but it does not hold a document next to other Models.
                if (loadingAhead && first == null && (!loaded.cachedBoundary() || resolution.models().stream().map(
                        target -> EntityMetadata.validate(target.modelType()).rootConfiguration().orElseThrow()
                                .eventSourced()).distinct().count() > 1)) { ahead.loaded(resolution, loaded); }
            }
            if (first == null) { first = loaded; }
            if (incompleteHistory == null) { incompleteHistory = loaded.incompleteHistory(); }
            if (durableOnly) { loaded.durableReadsOnly(); }
            if (deferred) { deferredContext = loaded; }
            if (boundary == null && loaded.cachedBoundary()) { provisional(loaded); }
            // A retry pins the provisional boundary before it loads anything.
            else if (provisionalBoundary != null && initial == null) { initial = loaded; }
            if (boundary != null && loaded.readStateIndex() != boundary) {
                if (!advanceIncompleteDocumentBoundary
                    || loaded.readStateIndex() < boundary) {
                    throw new IllegalStateException(
                            "Model commit requested state index %d but loaded %d"
                                    .formatted(boundary, loaded.readStateIndex()));
                }
                pinnedStateIndex = loaded.readStateIndex();
            }
            for (String modelId : loaded.modelIds()) {
                commitEntities.put(modelId, loaded.entity(modelId));
            }
            if (!loaded.aliasResolutions().isEmpty()) {
                Map<String, String> combined = new LinkedHashMap<>(aliasResolutions);
                combined.putAll(loaded.aliasResolutions());
                aliasResolutions = Map.copyOf(combined);
            }
            return loaded;
        }

        /** Uses the initial state that was loaded ahead, unless a change by this batch is missing in it. */
        private CommitAttempt loadedAhead(
                MutationPlan.Resolution resolution, Long boundary, Map<String, Entity<?>> staged) {
            if (loadingAhead || ahead == null || first != null || !resolution.equals(ahead.resolution)
                || !staged.isEmpty() || boundary != null && boundary != ahead.context.readStateIndex()) { return null; }
            Set<String> reads = new LinkedHashSet<>(ahead.context.modelIds());
            if (ahead.context.ancestorReads() != null) { reads.addAll(ahead.context.ancestorReads().parentCollections()); }
            if (ModelBatchScope.changedSince(reads, ahead.started)) { return null; }
            ModelBatchScope.readsSince(ahead.started);
            if (resolution.hasAncestorDependencies()) {
                var pending = repository.graphStagedValues(io.fluxzero.common.api.modeling.ModelReadBoundary.current());
                if (!pending.values(resolution).isEmpty() || pending.values().keySet().stream().anyMatch(reads::contains)) {
                    return null;
                }
            }
            CommitAttempt loaded = repository.overlayPendingContext(ahead.context, ahead.started);
            loadedAhead = true;
            provisional(loaded);
            return loaded;
        }

        private void provisional(CommitAttempt context) {
            initial = context;
            cachedBoundary = true;
            provisionalBoundary = context.readStateIndex();
        }

        private static List<MutationPlan.ResolvedModel> targets(
                CommitAttempt context) {
            return context.targets();
        }
    }

    private final class CommitHandler
            implements Handler<DeserializingMessage> {
        private final Class<?> trackingTarget;

        private CommitHandler(Class<?> trackingTarget) {
            this.trackingTarget = trackingTarget;
        }

        /** Describes the same mandatory payload boundary used by this automatic command matcher. */
        @Override
        public ConsumerFilter getConsumerFilter() {
            if (trackingTarget == null || trackingTarget.isArray()
                || !Modifier.isFinal(trackingTarget.getModifiers())) {
                return null;
            }
            return ConsumerFilter.select(null, 0L, ConsumerFilter.VERSION, null,
                    List.of(new ConsumerFilter.PayloadType(trackingTarget.getName(), null),
                            new ConsumerFilter.PayloadType(trackingTarget.getName() + "<", null, true)),
                    null, List.of());
        }

        @Override
        public Class<?> getTargetClass() {
            return trackingTarget == null
                    ? ModelPipeline.class : trackingTarget;
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
            return Optional.ofNullable(getInvokerOrNull(message));
        }

        @Override
        public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
            boolean selected = trackingTarget == null
                    || trackingTarget.isAssignableFrom(
                               message.getPayloadClass());
            if (!selected || !canAutomaticallyHandle(message)) {
                return null;
            }
            ModelCommitPolicy commitPolicy =
                    commitPolicyFor(message.getPayloadClass());
            return new HandlerInvoker.DelegatingHandlerInvoker(
                    HandlerInvoker.noOp()) {
                private ModelBatchScope.CommitCoordination preparedEntry;
                private volatile LoadedAhead ahead;

                @Override
                public PreparedInvocation prepareAsyncInvocation() {
                    if (!ModelBatchScope.coordinates(commitPolicy)) {
                        // The commit finishes with its handler.
                        CompletableFuture<Void> finished = new CompletableFuture<>();
                        return new Turn(finished, () -> finished.complete(null), () -> ahead = loadAhead(message));
                    }
                    preparedEntry = ModelBatchScope.register(
                            ModelPipeline.this, message, commitPolicy, batchLifecycle);
                    return new Turn(preparedEntry.initialized, preparedEntry, () -> ahead = loadAhead(message));
                }

                @Override
                public Object invoke(
                        java.util.function.BiFunction<Object, Object, Object> resultCombiner) {
                    ModelBatchScope.CommitCoordination entry = preparedEntry;
                    LoadedAhead loaded = ahead;
                    preparedEntry = null;
                    ahead = null;
                    return executeAutomatic(message, commitPolicy, entry, loaded);
                }
            };
        }
    }

    private record Turn(CompletableFuture<Void> visible, Registration commit, Runnable load)
            implements HandlerInvoker.PreparedInvocation {
        @Override
        public void loadAhead() { load.run(); }

        @Override
        public void cancel() { commit.cancel(); }
    }

    /**
     * Loads the initial state of a command that waits for its turn, so that commands are only evaluated one after
     * another. Returns {@code null} if its evaluation will not have to load it.
     */
    private LoadedAhead loadAhead(DeserializingMessage message) {
        try {
            PrefetchSlot cached = prefetch(message);
            if (cached != null && repository.supplyCurrentModel(
                    cached.target.modelId(), cached.target.modelType(), cached)) { return null; }
            if (conflictPolicy != ModelConflictPolicy.RETRY || maxConflictRetries == 0
                || conflictResolver != DefaultModelConflictResolver.INSTANCE) {
                // Only the cache, which is kept up to date, can hold a state until the evaluation.
                if (cached != null) {
                    repository.loadContext(new MutationPlan.Resolution(List.of(cached.target), List.of()), null, Map.of(), false);
                }
                return null;
            }
            MutationPlan.ResolvedModel created = createdModel(message);
            if (created != null && repository.mayAssumeAbsent(created.modelId())) { return null; }
            CommitLoader loader = new CommitLoader(null, false, false, false, message, null);
            loader.loadingAhead = true;
            loader.ahead = new LoadedAhead(ModelBatchScope.startReading());
            loader.resolve(message, null, Map.of());
            return loader.ahead;
        } catch (Throwable ignored) {
            // The evaluation fails in the same way, and reports it.
            return null;
        }
    }

    /**
     * The durable initial state of a command, read while handlers of earlier messages could still change it. It is
     * only provisional, like a state from the cache: storage refuses a commit that is based on an older state, and
     * another outcome only stands if no commit was missed.
     */
    private static final class LoadedAhead {
        private final long started;
        private List<String> lookups;
        private GetModelEventsResult owners;
        private MutationPlan.Resolution resolution;
        private CommitAttempt context;

        private LoadedAhead(long started) { this.started = started; }

        private void loaded(MutationPlan.Resolution resolution, CommitAttempt context) {
            this.resolution = resolution;
            this.context = context;
        }
    }

    private ProtectedCommand protectedCommand(DeserializingMessage message) {
        return repository.managesProtectedValues()
                ? message.getContext(ProtectedCommand.class).orElse(null) : null;
    }

    private Object executeAutomatic(
            DeserializingMessage message,
            ModelCommitPolicy commitPolicy,
            ModelBatchScope.CommitCoordination preparedEntry,
            LoadedAhead ahead) {
        message.putContext(AutomaticExecution.class, AutomaticExecution.INSTANCE);
        ExecutionRequest request = new ExecutionRequest(
                message, null, -1, Mode.AUTOMATIC, ahead);
        ModelBatchScope.CommitCoordination entry = preparedEntry == null
                ? ModelBatchScope.register(this, message, commitPolicy, batchLifecycle) : preparedEntry;
        if (commitPolicy.awaitAfterBatch() && awaitAfterHandlerCommitsBeforeResults) {
            entry.handledCompletion = Invocation.observeDeferredResult(entry.attempt().completion(), entry::commitCurrent);
        }
        ProtectedCommand protection = protectedCommand(message);
        if (protection != null) { protection.evaluating(); }
        CompletableFuture<Object> completion = execute(request, commitPolicy, entry, protection);
        if (commitPolicy.awaitAfterBatch()) {
            if (awaitAfterHandlerCommitsBeforeResults && entry.handledCompletion == null) {
                Invocation.awaitBeforeResultPublication(message, completion);
            }
            return null;
        }
        /*
         * One automatic model handler produces one atomic commit. There are therefore no independent roots inside this
         * handler to run concurrently; both handler-completion policies must finish this commit before the handler
         * completion phase can finish.
         */
        return completion.join();
    }

    private boolean requiresStorageBoundary(MutationPlan definition, DeserializingMessage message, Class<?> targetType,
                                            boolean assertOnly) {
        for (Class<?> type : definition.typesOf(targetType)) {
            if (parentConstraints.requiresStorageBoundary(type)
                || definition.reducer().requiresCascadeStorageBoundary(message, type, assertOnly)) { return true; }
        }
        return false;
    }

    private PrefetchSlot prefetch(DeserializingMessage message) {
        if (EagerReadBoundary.storage(message)) { return null; }
        MutationPlan definition = definitionFor(message.getPayloadClass());
        MutationPlan.TargetPlan targets = definition.targets();
        if (!targets.isDirectSingleTarget() || definition.reducer().requiresStorageBoundary()) {
            return null;
        }
        MutationPlan.ResolvedModel target = targets.resolveSingle(message);
        if (target == null) { return null; }
        if (target.access().writes() && definition.typesOf(target.modelType()).stream().anyMatch(
                type -> definition.reducer().requiresCascadeStorageBoundary(message, type, false))) { return null; }
        EntityMetadata metadata = EntityMetadata.validate(target.modelType());
        var configuration = metadata.rootConfiguration().orElseThrow();
        boolean deferBoundary = target.access().writes() && definition.typesOf(target.modelType()).stream()
                .anyMatch(parentConstraints::requiresStorageBoundary);
        if (deferBoundary && (!metadata.constrainedParentReferences().isEmpty()
                             || !Modifier.isFinal(target.modelType().getModifiers()) || metadata.hasAliases()
                             || !definition.reducer().permitsDeferredBoundary()
                             || DeserializingMessage.getMessageBatchIndex() >= 0
                             || message.getContext(EagerReadBoundary.class).isPresent()
                             || conflictPolicy != ModelConflictPolicy.RETRY || maxConflictRetries == 0
                             || conflictResolver != DefaultModelConflictResolver.INSTANCE
                             || configuration.conflictPolicy() != ModelConflictPolicy.DEFAULT
                                && configuration.conflictPolicy() != ModelConflictPolicy.RETRY)) { return null; }
        // A cached document alone cannot establish the initial namespace boundary for later manual Graph reads.
        return configuration.eventSourced() ? new PrefetchSlot(target, deferBoundary) : null;
    }

    private static final class PrefetchSlot
            implements DefaultModelRepository.CurrentModelSink {
        private final MutationPlan.ResolvedModel target;
        private final boolean deferBoundary;
        private final CommitAttempt assumedAbsent;
        private final long started = ModelBatchScope.moment();
        private Entity<?> entity;
        private long stateIndex;
        private long modelStateIndex;

        private PrefetchSlot(MutationPlan.ResolvedModel target, boolean deferBoundary) {
            this.target = target;
            this.deferBoundary = deferBoundary;
            this.assumedAbsent = null;
        }

        private PrefetchSlot(MutationPlan.ResolvedModel target, CommitAttempt assumedAbsent) {
            this.target = target;
            this.deferBoundary = false;
            this.assumedAbsent = assumedAbsent;
        }

        @Override
        public void accept(
                Entity<?> entity,
                long validThrough,
                long modelStateIndex) {
            this.entity = entity;
            this.stateIndex = validThrough;
            this.modelStateIndex = modelStateIndex;
        }
    }

    private static AncestorPlanKey ancestorPlanKey(
            MutationPlan.Resolution resolution,
            Map<String, Entity<?>> staged) {
        List<StagedRelationships> relationships = new ArrayList<>(staged.size());
        staged.forEach((modelId, entity) -> {
            Object value = entity.get();
            List<EntityMetadata.ParentRelationship> parents = value == null ? List.of()
                    : EntityMetadata.validate(value.getClass())
                            .parentRelationships(modelId, value);
            relationships.add(new StagedRelationships(modelId, RelationshipChange.of(entity), parents));
        });
        return new AncestorPlanKey(resolution, List.copyOf(relationships));
    }

    private record AncestorPlanKey(
            MutationPlan.Resolution resolution,
            List<StagedRelationships> stagedRelationships) {
    }

    private record StagedRelationships(
            String modelId,
            RelationshipChange change,
            List<EntityMetadata.ParentRelationship> parents) {
    }
}
