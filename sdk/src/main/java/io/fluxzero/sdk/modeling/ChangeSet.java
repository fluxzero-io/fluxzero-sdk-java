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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import lombok.With;

import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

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
     * @param boundary the state at which the actions were evaluated, or null if there are none
     */
    record State(List<Action> actions, Map<String, Entity<?>> values, Map<String, Entity<?>> loaded, Long boundary) {
        private static final State EMPTY = new State(List.of(), Map.of(), Map.of(), null);

        State with(Map<String, Entity<?>> changed) {
            Map<String, Entity<?>> values = new LinkedHashMap<>(this.values), loaded = new LinkedHashMap<>(this.loaded);
            changed.forEach((id, entity) -> {
                values.put(id, entity);
                if (!loaded.containsKey(id)) { loaded.put(id, firstRevision(entity)); }
            });
            return new State(actions, Collections.unmodifiableMap(values), Collections.unmodifiableMap(loaded), boundary);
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

        /** Keeps the result of a direct change, because the application can have used it already. */
        private Action withResult(Entity<?> result, boolean first) {
            if (mutation == null || result == null) { return this; }
            Entity<?> before = result instanceof ImmutableModelRoot<?> root ? root.replaced() : null;
            GraphMutation change = first && (before == null || before.isEmpty()) ? mutation.creating() : mutation;
            return withMutation(change).withShown(
                    change.withResult(before == null ? null : before.get(), result.get()));
        }
    }

    /** The payload of the message that lets the Model pipeline check or commit actions. It is never stored. */
    record Evaluation(List<Action> actions, Long boundary, Map<String, Entity<?>> values, Preview preview) {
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

        /** Whether this evaluates a new check, which has to end as a commit of only that update would. */
        boolean newCheck() { return evaluation.preview() != null && evaluation.actions().getFirst().check(); }
    }

    /** The values that Models get from an added action, and the state at which it was evaluated. */
    static final class Preview {
        private Map<String, Entity<?>> changed = Map.of();
        private long stateIndex = -1L;

        void evaluated(CommitAttempt attempt, boolean check) {
            stateIndex = attempt.readStateIndex();
            if (!check) { changed = attempt.changedEntities(); }
        }
    }

    private volatile State state = State.EMPTY;
    private CompletableFuture<Void> completion;

    State state() { return state; }

    /**
     * Adds all actions, or none if one of them is refused.
     *
     * @param stateIndex the state that the view shows on which they are called, or a negative value if it has none yet
     */
    void add(List<Action> additions, long stateIndex) {
        requireOutsideEvaluation();
        State before = state;
        requireOpen(before);
        List<Action> actions = new ArrayList<>(before.actions);
        Map<String, Entity<?>> values = new LinkedHashMap<>(before.values);
        Map<String, Entity<?>> loaded = new LinkedHashMap<>(before.loaded);
        // A view can show a later state than the views that were used before, but never an earlier one afterwards.
        Long boundary = later(before.boundary, stateIndex);
        for (Action addition : additions) {
            Preview preview = new Preview();
            // No lock is held here: a function of the application may read these views on another thread.
            await(Fluxzero.get().executeModelAssertions(addition.message().withPayload(new Evaluation(
                    List.of(addition), boundary, Collections.unmodifiableMap(values), preview))));
            actions.add(addition.withResult(preview.changed.get(addition.modelId()),
                                            !values.containsKey(addition.modelId())));
            boundary = later(boundary, preview.stateIndex);
            preview.changed.forEach((id, entity) -> {
                values.put(id, entity);
                loaded.putIfAbsent(id, firstRevision(entity));
            });
        }
        synchronized (this) {
            requireOpen(before);
            state = new State(Collections.unmodifiableList(actions), Collections.unmodifiableMap(values),
                              Collections.unmodifiableMap(loaded), boundary);
        }
    }

    private static Long later(Long boundary, long stateIndex) {
        return stateIndex < 0L || boundary != null && boundary >= stateIndex ? boundary : (Long) stateIndex;
    }

    /** The stored revision to which changes in memory led. */
    private static Entity<?> firstRevision(Entity<?> entity) {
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
                        new Evaluation(submitted.actions, submitted.boundary, Map.of(), null))).whenComplete((ignored, failure) -> {
                            if (failure == null) { result.complete(null); }
                            else { result.completeExceptionally(ObjectUtils.unwrapException(failure)); }
                        });
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }
        await(result);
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
