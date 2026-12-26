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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.modeling.ChangeSet.Action;
import io.fluxzero.sdk.scheduling.DeadlineInfo;
import lombok.experimental.Delegate;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * A view on a Model whose changes, and those of all views reached from it, are collected in one {@link ChangeSet}. It
 * always shows the changes that were collected so far, whichever of these views made them.
 */
final class StagedGraph<T> implements Graph<T> {

    private record Shown<T>(GraphView<T> view, ChangeSet.State state) {}

    private final ChangeSet changes;
    /** The path at which this view was reached; a view of changed values has no placement of its own. */
    private final String path;
    private volatile Shown<T> shown;

    StagedGraph(ChangeSet changes, GraphView<T> view) { this(changes, new Shown<>(view, changes.state())); }

    private StagedGraph(ChangeSet changes, Shown<T> shown) {
        this.changes = changes;
        this.shown = shown;
        this.path = shown.view().relationshipPath();
    }

    /** What is read from the current view as it is. */
    private interface Values {
        boolean isStrict();
        Object id();
        String modelName();
        Collection<?> aliases();
        long stateIndex();
        long revisionStateIndex();
        String lastEventId();
        Long lastEventIndex();
        long sequenceNumber();
        Map<String, DeadlineInfo> deadlines();
        Instant timestamp();
        boolean isRoot();
        List<String> childPaths();
    }

    /** The Model with the changes that were made until now. */
    @Delegate(types = Values.class)
    GraphView<T> view() { return shown().view(); }

    private Shown<T> shown() {
        Shown<T> current = shown;
        ChangeSet.State state = changes.state();
        if (current.state() != state) {
            shown = current = new Shown<>(current.view().withChanges(state), state);
        }
        return current;
    }

    private <R> Graph<R> staged(Function<GraphView<T>, Graph<R>> navigation) {
        Shown<T> current = shown();
        return staged(navigation.apply(current.view()), current.state());
    }

    private <R> Graph<R> staged(Graph<R> graph, ChangeSet.State state) {
        return new StagedGraph<>(changes, new Shown<>(Graphs.adapt(graph), state));
    }

    @SuppressWarnings("unchecked")
    private <G extends Graph<?>> Optional<G> optional(Function<GraphView<T>, Optional<G>> navigation) {
        Shown<T> current = shown();
        return navigation.apply(current.view()).map(graph -> (G) staged((Graph<?>) graph, current.state()));
    }

    @SuppressWarnings("unchecked")
    private <G extends Graph<?>> List<G> all(Function<GraphView<T>, List<G>> navigation) {
        Shown<T> current = shown();
        return navigation.apply(current.view()).stream().map(graph -> (G) staged((Graph<?>) graph, current.state())).toList();
    }

    private Graph<T> add(List<Action> actions) {
        changes.add(actions, view().stateIndex());
        return this;
    }

    private Action action(Object update, Metadata metadata, boolean rules, boolean check) {
        Message message = ModelCommitHandlerRegistry.modelMessage(update);
        return Action.update(metadata == null ? message : message.withMetadata(message.getMetadata().with(metadata)),
                             id().toString(), type(), rules, check);
    }

    private List<Action> actions(Collection<?> updates, boolean rules) {
        return updates.stream().map(update -> action(update, null, rules, false)).toList();
    }

    @Override
    public Graph<T> stageChanges() { return this; }

    @Override
    public Graph<T> apply(Object update) { return add(List.of(action(update, null, false, false))); }

    @Override
    public Graph<T> apply(Object update, Metadata metadata) {
        return add(List.of(action(update, metadata, false, false)));
    }

    @Override
    public Graph<T> apply(DeserializingMessage update) { return apply((Object) update); }

    @Override
    public Graph<T> apply(Message update) { return apply((Object) update); }

    @Override
    public Graph<T> apply(Object... updates) { return add(actions(List.of(updates), false)); }

    @Override
    public Graph<T> apply(Collection<?> updates) { return add(actions(updates, false)); }

    @Override
    public Graph<T> assertAndApply(Object update) { return add(List.of(action(update, null, true, false))); }

    @Override
    public Graph<T> assertAndApply(Object update, Metadata metadata) {
        return add(List.of(action(update, metadata, true, false)));
    }

    @Override
    public Graph<T> assertAndApply(Collection<?> updates) { return add(actions(updates, true)); }

    @Override
    public <E extends Exception> Graph<T> assertLegal(Object update) {
        return add(List.of(action(update, null, true, true)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Graph<T> update(UnaryOperator<T> update) {
        Objects.requireNonNull(update, "update");
        GraphView<T> view = view();
        return add(List.of(Action.change(ModelCommitHandlerRegistry.modelMessage(view), new GraphMutation(
                view.id().toString(), view.type(), null, null, false, null,
                entity -> ((Entity<T>) entity).update(update)))));
    }

    @Override
    public Graph<T> commit() {
        GraphView<T> view = view();
        changes.commit();
        return view.stored(view.id().toString(), view.type());
    }

    @Override
    public boolean compareAndSet(T replacement) { throw independentWrite(); }

    @Override
    public Graph<T> updateAndGet(UnaryOperator<Graph<T>> update, int maxRetries) { throw independentWrite(); }

    @Override
    public Graph<T> getAndUpdate(UnaryOperator<Graph<T>> update, int maxRetries) { throw independentWrite(); }

    private static UnsupportedOperationException independentWrite() {
        return new UnsupportedOperationException(
                "This operation stores a change of its own, which cannot be part of staged changes. Call it on a Graph "
                + "without staged changes, or use update().");
    }

    @Override
    public void reindex() { view().reindex(); }

    @Override
    public Graph<T> current() { return view().current().stageChanges(); }

    @Override
    public Graph<T> previous() { return view().previous(); }

    @Override
    public Graph<T> atStateIndex(long stateIndex) { return view().atStateIndex(stateIndex); }

    @Override
    public Optional<Graph<T>> playBackToEvent(Long eventIndex, String eventId) {
        return view().playBackToEvent(eventIndex, eventId);
    }

    @Override
    public Optional<Graph<T>> playBackToCondition(Predicate<Graph<T>> condition) {
        return view().playBackToCondition(condition);
    }

    @Override
    public String relationshipPath() {
        String current = view().relationshipPath();
        return current == null ? path : current;
    }

    @Override
    public T get() {
        return view().get();
    }

    @Override
    public <C> Optional<C> context(Class<C> contextType) {
        return view().context(contextType);
    }

    @Override
    public Class<T> type() {
        return view().type();
    }

    @Override
    public Optional<Class<T>> knownType() {
        return view().knownType();
    }

    @Override
    public Graph<T> withContext(Object... values) {
        return staged(v -> v.withContext(values));
    }

    @Override
    public Graph<T> strict(boolean strict) {
        return staged(v -> v.strict(strict));
    }

    @Override
    public Graph<T> selectPaths(String... paths) {
        return staged(v -> v.selectPaths(paths));
    }

    @Override
    public Graph<T> selectPaths(Collection<String> paths) {
        return staged(v -> v.selectPaths(paths));
    }

    @Override
    public Graph<T> filterNodes(Predicate<? super Graph<?>> predicate) {
        return staged(v -> v.filterNodes(predicate));
    }

    @Override
    public Graph<T> filterBranches(Predicate<? super Graph<?>> predicate) {
        return staged(v -> v.filterBranches(predicate));
    }

    @Override
    public Graph<?> root() {
        return staged(v -> v.root());
    }

    @Override
    public Optional<Graph<?>> parent() {
        return optional(v -> v.parent());
    }

    @Override
    public List<Graph<?>> parents() {
        return all(v -> v.parents());
    }

    @Override
    public <P> Optional<Graph<P>> parent(Class<P> parentType) {
        return optional(v -> v.parent(parentType));
    }

    @Override
    public <A> Optional<Graph<A>> ancestor(Class<A> ancestorType) {
        return optional(v -> v.ancestor(ancestorType));
    }

    @Override
    public List<Graph<?>> children() {
        return all(v -> v.children());
    }

    @Override
    public List<Graph<?>> children(String path, String modelName, boolean knownOnly) {
        return all(v -> v.children(path, modelName, knownOnly));
    }

    @Override
    public List<Graph<?>> namedChildren(String modelName, boolean knownOnly) {
        return all(v -> v.namedChildren(modelName, knownOnly));
    }

    @Override
    public <C> List<Graph<C>> children(Class<C> childType) {
        return all(v -> v.children(childType));
    }

    @Override
    public <C> List<Graph<C>> children(String path, Class<C> childType) {
        return all(v -> v.children(path, childType));
    }

    @Override
    public List<Graph<?>> descendants(String path, String modelName, boolean knownOnly) {
        return all(v -> v.descendants(path, modelName, knownOnly));
    }

    @Override
    public <D> List<Graph<D>> descendants(Class<D> descendantType) {
        return all(v -> v.descendants(descendantType));
    }

    @Override
    public <D> List<Graph<D>> descendants(String path, Class<D> descendantType) {
        return all(v -> v.descendants(path, descendantType));
    }

    @Override
    public Optional<Graph<?>> find(Object idOrAlias) {
        return optional(v -> v.find(idOrAlias));
    }

    @Override
    public <M> Optional<Graph<M>> find(Object idOrAlias, Class<M> modelType, GraphLookupPolicy lookupPolicy) {
        return optional(v -> v.find(idOrAlias, modelType, lookupPolicy));
    }
}
