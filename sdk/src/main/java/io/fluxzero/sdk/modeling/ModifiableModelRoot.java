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

package io.fluxzero.sdk.modeling;


import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.scheduling.DeadlineInfo;

import java.util.Collection;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The entity that {@link Fluxzero#loadModel(Object, Class)} hands to application code: a handle on an independently
 * stored {@link Model} whose writes are stored.
 * <p>
 * {@link #apply(Message)}, {@link #update(UnaryOperator)} and {@link #assertAndApply(Object)} behave exactly like the
 * same call on the Model's {@link Graph}: each is its own durable Model commit that has completed when the call
 * returns, after which this handle shows the stored Model. {@link #commit()} has nothing left to do. Members,
 * and the parent and root reached from a member, write through this handle as well. In an event or notification
 * handler the handle keeps showing the Model as of the handled event, although the write is stored.
 * {@link #immutable()} returns the wrapped revision, whose writes only compute a new revision in memory; that is the
 * entity the Model pipeline itself works with.
 * <p>
 * Inside a running Model commit attempt or replay the handle does not start a commit of its own and behaves like the
 * immutable revision.
 *
 * @param <T> model value type
 * @see ModifiableAggregateRoot
 */
public class ModifiableModelRoot<T> extends DelegatingEntity<T> implements ModelRoot<T> {

    /** Wraps a loaded Model revision, unless it already is a writing handle. */
    public static <T> Entity<T> of(Entity<T> revision) {
        return revision == null || revision instanceof ModifiableModelRoot<?> ? revision
                : new ModifiableModelRoot<>(revision);
    }

    private ModifiableModelRoot(Entity<T> delegate) {
        super(delegate);
    }

    private boolean writesThrough() {
        if (CommitAttempt.insideEvaluation() || Fluxzero.getOptionally().isEmpty()) {
            return false;
        }
        if (id() == null || type() == null || !EntityMetadata.of(type()).isModel()) {
            throw new IllegalStateException(
                    "Cannot write to Model %s: its type is unknown. Load it with its Model type.".formatted(id()));
        }
        return true;
    }

    private Graph<T> graph() {
        return Fluxzero.loadGraph(id().toString(), type(), false);
    }

    private Entity<T> stored() {
        delegate = Fluxzero.loadModel(id().toString(), type(), false).immutable();
        return this;
    }

    @Override
    public Entity<T> apply(Message eventMessage) {
        if (!writesThrough()) {
            return delegate.apply(eventMessage);
        }
        Fluxzero.apply(graph(), eventMessage);
        return stored();
    }

    @Override
    public Entity<T> update(UnaryOperator<T> function) {
        if (!writesThrough()) {
            return delegate.update(function);
        }
        graph().update(function);
        return stored();
    }

    @Override
    public Entity<T> assertAndApply(Object payloadOrMessage) {
        if (!writesThrough()) {
            return delegate.assertAndApply(payloadOrMessage);
        }
        Fluxzero.assertAndApply(graph(), payloadOrMessage);
        return stored();
    }

    @Override
    public <E extends Exception> Entity<T> assertLegal(Object update) throws E {
        delegate.assertLegal(update);
        return this;
    }

    @Override
    public Entity<T> commit() {
        return this;
    }

    @Override
    public Entity<T> immutable() {
        return delegate;
    }

    @Override
    public Collection<? extends Entity<?>> entities() {
        return delegate.entities().stream().map(member -> new Member<>(member, this)).toList();
    }

    @Override
    public Map<String, DeadlineInfo> deadlines() {
        return delegate instanceof ModelRoot<T> root ? root.deadlines() : Map.of();
    }

    @Override
    public long stateIndex() {
        return delegate instanceof ModelRoot<T> root ? root.stateIndex() : -1L;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ModifiableModelRoot<?> handle ? delegate.equals(handle.delegate)
                : delegate.equals(other);
    }

    @Override
    public int hashCode() {
        return delegate.hashCode();
    }

    /** A member of a loaded Model. Its writes go through the owning Model and are stored with it. */
    private static final class Member<M> extends DelegatingEntity<M> {
        private final ModifiableModelRoot<?> root;

        private Member(Entity<M> delegate, ModifiableModelRoot<?> root) {
            super(delegate);
            this.root = root;
        }

        @SuppressWarnings("unchecked")
        private Entity<M> stored() {
            return (Entity<M>) root.getEntity(id()).orElse(null);
        }

        @Override
        public Entity<M> apply(Message eventMessage) {
            if (!root.writesThrough()) {
                return delegate.apply(eventMessage);
            }
            root.apply(eventMessage);
            return stored();
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        @Override
        public Entity<M> update(UnaryOperator<M> function) {
            if (!root.writesThrough()) {
                return delegate.update(function);
            }
            Object memberId = id();
            ((Entity) root).update(current -> {
                // Recompute against the root value the commit evaluates, so a retry after a conflict keeps other
                // changes to the Model.
                Entity<?> fresh = ((Entity<?>) ((Entity) root.delegate).update(ignored -> current))
                        .getEntity(memberId)
                        .orElseThrow(() -> new IllegalStateException(
                                "Member %s no longer exists in Model %s".formatted(memberId, root.id())));
                return (fresh.getClass() == ImmutableEntity.class
                        ? ((ImmutableEntity) fresh).updateRoot(function)
                        : ((Entity) fresh).update(function).root()).get();
            });
            return stored();
        }

        @Override
        public Entity<M> assertAndApply(Object payloadOrMessage) {
            if (!root.writesThrough()) {
                return delegate.assertAndApply(payloadOrMessage);
            }
            root.assertAndApply(payloadOrMessage);
            return stored();
        }

        @Override
        public <E extends Exception> Entity<M> assertLegal(Object update) throws E {
            delegate.assertLegal(update);
            return this;
        }

        @Override
        public Entity<M> commit() {
            return this;
        }

        @Override
        public Entity<M> immutable() {
            return delegate;
        }

        @Override
        public Entity<?> parent() {
            Entity<?> parent = delegate.parent();
            return parent == null || parent.parent() == null ? root : new Member<>(parent, root);
        }

        @Override
        public Collection<? extends Entity<?>> entities() {
            return delegate.entities().stream().map(member -> new Member<>(member, root)).toList();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Member<?> member ? delegate.equals(member.delegate) : delegate.equals(other);
        }

        @Override
        public int hashCode() {
            return delegate.hashCode();
        }
    }
}
