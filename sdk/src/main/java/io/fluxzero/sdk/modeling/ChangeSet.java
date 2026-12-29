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

import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import lombok.With;

import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The changes that are collected through the views of one {@link Graph#stageChanges()} call, until one of these views
 * commits them together.
 * <p>
 * Every action is evaluated when it is added, on the values that the actions before it gave, but nothing is stored. The
 * commit evaluates all actions again, in order, as one update that consists of several parts. It first does so at the
 * state that the views show, so that a later change of what they show is a conflict.
 */
final class ChangeSet {

    /**
     * What was collected so far. A new state replaces it as a whole, so views can read without a lock.
     *
     * @param values   the changed Models by ID; {@link #firstRevision} gives what each was before its first change
     * @param boundary the state at which the actions were evaluated, or null if there are none
     */
    record State(List<Action> actions, Map<String, Entity<?>> values, Long boundary) {
        static final State EMPTY = new State(List.of(), Map.of(), null);

        State with(Map<String, Entity<?>> changed) {
            Map<String, Entity<?>> values = new LinkedHashMap<>(this.values);
            values.putAll(changed);
            return new State(actions, Collections.unmodifiableMap(values), boundary);
        }

        /** This state after an action that was evaluated at the given boundary. */
        private State with(Action action, Preview preview) {
            List<Action> actions = new ArrayList<>(this.actions);
            actions.add(action.withResult(preview, !values.containsKey(action.modelId())));
            return new State(Collections.unmodifiableList(actions), values, boundary).with(preview.changed)
                    .shownAt(preview.stateIndex);
        }

        /** A view can show a later state than the views that were used before, but never an earlier one afterwards. */
        private State shownAt(long stateIndex) {
            return stateIndex < 0L || boundary != null && boundary >= stateIndex ? this
                    : new State(actions, values, stateIndex);
        }
    }

    /**
     * One update of, or check on, one Model.
     *
     * @param message  the update to apply or check; for a direct change only its identity and metadata matter
     * @param rules    whether the constraints and assertions of the update apply
     * @param mutation the direct change, or null for an update that has {@code @Apply} methods
     * @param shown    the direct change with the result that the views show
     * @param check    whether to only check the update
     */
    @With
    record Action(Message message, String modelId, Class<?> modelType, boolean rules, GraphMutation mutation,
                  GraphMutation shown, boolean check) {
        static Action update(Message update, String modelId, Class<?> modelType, boolean rules, boolean check) {
            return new Action(update, modelId, modelType, rules, null, null, check);
        }

        static Action change(Message message, GraphMutation mutation) {
            return new Action(message, mutation.modelId(), mutation.modelType(), true, mutation, mutation, false);
        }

        /**
         * Keeps the result of a direct change, because the application can have used it already. If its function read
         * something else, the commit runs it again, so that it notices when what was read has changed.
         */
        private Action withResult(Preview preview, boolean first) {
            Entity<?> result = preview.changed.get(modelId);
            if (mutation == null || result == null) { return this; }
            Entity<?> before = result instanceof ImmutableModelRoot<?> root ? root.replaced() : null;
            GraphMutation change = first && (before == null || before.isEmpty()) ? mutation.creating() : mutation;
            return withMutation(change).withShown(preview.readsOthers ? change
                    : change.withResult(before == null ? null : before.get(), result.get()));
        }
    }

    /**
     * The payload of the message that lets the Model pipeline check or commit actions. It is never stored.
     *
     * @param revision the revision of the Model that the caller saw of an action that did not run yet, or null
     */
    record Evaluation(List<Action> actions, Long boundary, Map<String, Entity<?>> values, Preview preview, Long revision) {
    }

    /** The payload of the message that lets the Model pipeline {@link #compute} an update. It is never stored. */
    record Computation(Message update, String modelId, Class<?> modelType, Map<String, Entity<?>> values,
                       Preview result) {
    }

    /** The actions of an {@link Evaluation}, as the Model pipeline handles them. */
    record Steps(Evaluation evaluation, List<DeserializingMessage> messages, @With boolean current) {

        /** The state to read at, or null for the current one. */
        Long boundary() {
            // Nothing verifies the reads of a commit without changes, so these have to be current.
            return current || evaluation.preview() == null && evaluation.actions().stream().allMatch(Action::check)
                    ? null : evaluation.boundary();
        }

        GraphMutation mutation(int index, boolean retry) {
            Action action = evaluation.actions().get(index);
            // At another state, the function can also read other values of Models that it loads.
            return retry || current ? action.mutation() : action.shown();
        }

        /** Whether the action is only checked. A new check is evaluated as the update that it checks. */
        boolean check(int index) { return evaluation.preview() == null && evaluation.actions().get(index).check(); }

        /** Whether this evaluated an added action of which the result depends on other Models. */
        boolean showsReads() { return evaluation.preview() != null && evaluation.preview().readsOthers; }

        /** Whether this evaluates a new check, which has to end as a commit of only that update would. */
        boolean newCheck() { return evaluation.preview() != null && evaluation.actions().getFirst().check(); }
    }

    /** The values that Models get from an added action, the state at which it was evaluated and what else it read. */
    static final class Preview {
        private Map<String, Entity<?>> changed = Map.of();
        private long stateIndex = -1L;
        private boolean readsOthers;

        void evaluated(CommitAttempt attempt, boolean check) {
            stateIndex = attempt.readStateIndex();
            if (!check) { changed = attempt.changedEntities(); }
            readsOthers = attempt.readsOtherThan(changed.keySet());
        }
    }

    private static final ThreadLocal<ChangeSet> evaluated = new ThreadLocal<>();

    private volatile State state = State.EMPTY;
    private CompletableFuture<Void> completion;

    State state() { return state; }

    /** Runs a function that was passed to an update of these changes. */
    <R> R evaluate(Supplier<R> function) {
        ChangeSet previous = evaluated.get();
        evaluated.set(this);
        try {
            return function.get();
        } finally {
            evaluated.set(previous);
        }
    }

    /** Whether this thread runs a function of these changes, which can read the views on them. */
    boolean evaluating() { return evaluated.get() == this; }

    /**
     * Adds all actions, or none if one of them is refused.
     *
     * @param stateIndex the state that the view shows on which they are called, or a negative value if it has none yet
     */
    void add(List<Action> additions, long stateIndex) {
        requireOutsideEvaluation();
        State before = state;
        requireOpen(before);
        State after = before.shownAt(stateIndex);
        for (Action addition : additions) {
            Preview preview = new Preview();
            // No lock is held here: a function of the application may read these views on another thread.
            await(Fluxzero.get().executeModelAssertions(addition.message().withPayload(new Evaluation(
                    List.of(addition), after.boundary, after.values, preview, null))));
            after = after.with(addition, preview);
        }
        synchronized (this) {
            requireOpen(before);
            state = after;
        }
    }

    /**
     * Commits a change of the Model of a Graph. The function first runs in that commit, on the current value. If there
     * was no such Model when the Graph was loaded, it only creates the Model.
     */
    static void commitDirectly(Graph<?> graph, UnaryOperator<Entity<?>> function) {
        requireOutsideEvaluation();
        boolean absent = graph.get() == null;
        Message message = ModelCommitHandlerRegistry.modelMessage(graph);
        AtomicBoolean ran = new AtomicBoolean();
        GraphMutation change = new GraphMutation(graph.id().toString(), graph.type(), null, null, absent, null, current -> {
            if (absent && current.isPresent()) { throw conflict(message.getMessageId(), current); }
            return ran.getAndSet(true) ? function.apply(current)
                    : CommitAttempt.firstRun(() -> function.apply(current));
        });
        await(Fluxzero.get().executeModelCommit(message.withPayload(new Evaluation(
                List.of(Action.change(message, change)), null, Map.of(), null, graph.revisionStateIndex()))));
    }

    /** The refusal of a change because its Model was changed since the caller loaded it. */
    static ModelCommitConflictException conflict(String commitId, Entity<?> current) {
        return new ModelCommitConflictException(CommitModelsResult.conflict(
                -1L, commitId, List.of(new ModelCommitConflict(
                        current.id().toString(), ((ModelRoot<?>) current.root()).stateIndex(), -1L)), false));
    }

    /** The stored revision to which changes in memory led. */
    static Entity<?> firstRevision(Entity<?> entity) {
        Entity<?> result = entity;
        while (result instanceof ImmutableModelRoot<?> root && root.replaced() != null) { result = root.replaced(); }
        return result;
    }

    private synchronized void requireOpen(State expected) {
        if (completion != null) {
            throw new IllegalStateException(
                    "These staged changes were already committed. Continue with the Graph that commit() returned.");
        }
        if (state != expected) {
            throw new ConcurrentModificationException("Changes cannot be staged by several threads at the same time");
        }
    }

    /** Commits everything that was added at once. Every further call has the outcome of the first one. */
    void commit() {
        requireOutsideEvaluation();
        CompletableFuture<Void> result;
        State submitted = null;
        synchronized (this) {
            if (completion == null) {
                if (state.actions.isEmpty()) { return; }
                completion = new CompletableFuture<>();
                submitted = state;
            }
            result = completion;
        }
        if (submitted != null) {
            try {
                Fluxzero.get().executeModelCommit(ModelCommitHandlerRegistry.modelMessage(
                        new Evaluation(submitted.actions, submitted.boundary, Map.of(), null, null))).whenComplete((ignored, failure) -> {
                            if (failure == null) { result.complete(null); }
                            else { result.completeExceptionally(ObjectUtils.unwrapException(failure)); }
                        });
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }
        await(result);
    }

    /**
     * Computes what an update makes of a Model without storing it, as a commit would. In a rule or interceptor that is
     * a part of the active evaluation, elsewhere it is an evaluation of its own. The interceptors of the update do not
     * run: they can store something, or compute this very update.
     *
     * @param values the Models that were changed in memory before, by ID
     * @return the Models that the update changes, or null if only the {@code @Apply} method itself can be run
     */
    static Map<String, Entity<?>> compute(Message update, String modelId, Class<?> modelType,
                                          Map<String, Entity<?>> values) {
        Fluxzero fluxzero = Fluxzero.getOptionally().orElse(null);
        // A rebuild, and an aggregate that is rebuilt by its applies, cannot repeat what other Models were at the time.
        if (fluxzero == null || Entity.isLoading() || Entity.isApplying() || !EntityMetadata.of(modelType).isModel()
            || !(fluxzero.modelRepository() instanceof DefaultModelRepository)
            || Graph.isApplying() && !fluxzero.client().getEventStoreClient().supportsModelEventEffects()) { return null; }
        Computation computation = new Computation(update, modelId, modelType, values, new Preview());
        await(fluxzero.executeModelAssertions(update.withPayload(computation)));
        return computation.result().changed;
    }

    /** Whether this runs in the body of an {@code @Apply}, or while a Model or aggregate is rebuilt. */
    static boolean insideApply() {
        return Entity.isLoading() || Entity.isApplying() || Graph.isApplying();
    }

    static void requireOutsideEvaluation() {
        if (CommitAttempt.insideEvaluation()) {
            throw new IllegalStateException(
                    "Changes cannot be staged while a Model is being changed, checked or rebuilt. Let an "
                    + "@InterceptApply method return the updates that belong together instead.");
        }
    }

    static void await(CompletableFuture<Void> operation) {
        try {
            operation.join();
        } catch (CompletionException e) {
            ObjectUtils.forceThrow(ObjectUtils.unwrapException(e));
        }
    }
}
