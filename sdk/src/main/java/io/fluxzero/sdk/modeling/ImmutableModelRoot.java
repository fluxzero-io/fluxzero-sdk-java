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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.experimental.NonFinal;
import lombok.experimental.SuperBuilder;
import lombok.extern.jackson.Jacksonized;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Immutable entity wrapper for one independently stored model revision.
 * <p>
 * Model sequence numbers are local to the model stream. {@link #stateIndex()} is the namespace-wide state boundary at
 * which this revision became current; it is deliberately distinct from the global event-log index exposed through
 * {@link #lastEventIndex()}.
 * <p>
 * Applications change a model through its {@link Graph}. This revision can only be read.
 *
 * @param <T> model value type
 */
@Value
@NonFinal
@SuperBuilder(toBuilder = true)
@Accessors(fluent = true)
@Jacksonized
@ToString(callSuper = true)
@EqualsAndHashCode(callSuper = true, onlyExplicitlyIncluded = true)
public class ImmutableModelRoot<T> extends ImmutableRoot<T>
        implements ModelRoot<T> {
    @JsonProperty
    @Builder.Default
    @EqualsAndHashCode.Include
    long stateIndex = -1L;

    @JsonProperty
    @Builder.Default
    @EqualsAndHashCode.Include
    java.util.Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> deadlines = java.util.Map.of();

    /** What changes in memory did to the relationships that are stored for this Model. */
    @JsonIgnore
    @Builder.Default
    @ToString.Exclude
    @Getter(AccessLevel.PACKAGE)
    transient RelationshipChange relationshipChange = RelationshipChange.NONE;

    /** This revision, whose value was changed in memory and which had these changes of relationships before. */
    ImmutableModelRoot<T> withRelationshipChange(RelationshipChange change) {
        return change.equals(relationshipChange) ? this : toBuilder().relationshipChange(change).build();
    }

    /** This revision, to which a change in memory of the other one led. */
    ImmutableModelRoot<T> changedFrom(Entity<?> before) {
        return withRelationshipChange(RelationshipChange.of(before).then(before.get(), get()));
    }

    /** Returns this revision with its immutable SDK-owned deadline metadata. */
    public ImmutableModelRoot<T> withDeadlines(java.util.Map<String, io.fluxzero.sdk.scheduling.DeadlineInfo> value) {
        return deadlines.equals(value) ? this : toBuilder().deadlines(java.util.Map.copyOf(value)).build();
    }

    private ImmutableModelRoot(
            Object id,
            Class<T> type,
            String idProperty,
            T value,
            EntityHelper entityHelper,
            io.fluxzero.sdk.common.serialization.Serializer serializer,
            String lastEventId,
            Long lastEventIndex,
            Instant timestamp,
            long sequenceNumber,
            long stateIndex,
            Entity<T> previous) {
        super(id, type, idProperty, value, entityHelper, serializer,
              lastEventId, lastEventIndex, timestamp, sequenceNumber, previous);
        this.stateIndex = stateIndex;
        this.deadlines = java.util.Map.of();
        this.relationshipChange = stateIndex < 0L && value != null ? RelationshipChange.CREATED : RelationshipChange.NONE;
    }

    private ImmutableModelRoot(
            ImmutableModelRoot<T> source,
            String lastEventId,
            Long lastEventIndex,
            long sequenceNumber,
            Entity<T> previous) {
        super(source, lastEventId, lastEventIndex, sequenceNumber, previous);
        this.stateIndex = source.stateIndex;
        this.deadlines = source.deadlines;
        this.relationshipChange = source.relationshipChange;
    }

    /** Creates a new uncommitted model root with the current timestamp. */
    public static <T> ImmutableModelRoot<T> initial(
            Object id, Class<T> type, String idProperty, T value,
            EntityHelper entityHelper,
            io.fluxzero.sdk.common.serialization.Serializer serializer) {
        return revision(
                id, type, idProperty, value, entityHelper, serializer,
                null, null, ApplyReads.now(), -1L, -1L, null);
    }

    /** Creates a lightweight new or staged model root without runtime collaborators. */
    public static <T> ImmutableModelRoot<T> initial(
            Object id, Class<T> type, String idProperty, T value) {
        return initial(id, type, idProperty, value, null, null);
    }

    /** Creates a lightweight staged model root with its known sequence number. */
    public static <T> ImmutableModelRoot<T> staged(
            Object id, Class<T> type, String idProperty, T value, long sequenceNumber) {
        return revision(
                id, type, idProperty, value, null, null,
                null, null, ApplyReads.now(), sequenceNumber, -1L, null);
    }

    /** Creates a model root from one authoritative stored revision. */
    public static <T> ImmutableModelRoot<T> revision(
            Object id, Class<T> type, String idProperty, T value,
            EntityHelper entityHelper,
            io.fluxzero.sdk.common.serialization.Serializer serializer,
            String lastEventId, Long lastEventIndex, Instant timestamp,
            long sequenceNumber, long stateIndex, Entity<T> previous) {
        return new ImmutableModelRoot<>(
                id, type, idProperty, value, entityHelper, serializer,
                lastEventId, lastEventIndex, timestamp,
                sequenceNumber, stateIndex, previous);
    }

    /** Creates the revision to which the deletion of a Model leads, without loading the stored revision that it replaces. */
    static Entity<?> deletion(String id, Class<?> type, ModelHeadState head, Supplier<? extends Entity<?>> stored) {
        return new Deletion<>(id, type, head, stored);
    }

    private static final class Deletion<T> extends ImmutableModelRoot<T> {
        private final Supplier<? extends Entity<?>> stored;

        private Deletion(String id, Class<T> type, ModelHeadState head, Supplier<? extends Entity<?>> stored) {
            super(id, type, EntityMetadata.of(type).entityIdName(), null, null, null, null, null, ApplyReads.now(),
                  head.getSequenceNumber(), head.getStateIndex(), null);
            this.stored = stored;
        }

        @Override
        RelationshipChange relationshipChange() { return RelationshipChange.NONE.then(this, null); }

        @Override
        public Entity<T> previous() {
            ApplyReads.noteOther();
            return replaced();
        }

        @Override
        @SuppressWarnings("unchecked")
        Entity<T> replaced() { return (Entity<T>) stored.get(); }
    }

    @Override
    public Entity<T> apply(DeserializingMessage message) { throw changedThroughGraph(); }

    @Override
    public Entity<T> commit() { throw changedThroughGraph(); }

    private RuntimeException changedThroughGraph() {
        return new UnsupportedOperationException(
                "%s '%s' is a Model, which is changed through its Graph. Load it with Fluxzero.loadModel()."
                        .formatted(type().getSimpleName(), id()));
    }

    /**
     * Computes what storing the update would make of this revision.
     *
     * @param others the values that other Models got in memory before, by ID
     */
    @SuppressWarnings("unchecked")
    Entity<T> compute(Message update, Map<String, Entity<?>> others) {
        // An @Apply can catch a refusal, which a rebuild does not repeat.
        ApplyReads.noteOther();
        if (id() != null && type() != null) {
            Map<String, Entity<?>> values = new LinkedHashMap<>(others);
            values.put(id().toString(), this);
            Map<String, Entity<?>> changed = ChangeSet.compute(update, id().toString(), type(), values);
            if (changed != null) { return (Entity<T>) changed.getOrDefault(id().toString(), this); }
        }
        Entity<T> applied = super.apply(new DeserializingMessage(update, MessageType.EVENT, null, serializer()));
        return applied == this ? this : ((ImmutableModelRoot<T>) applied).withPrevious(this).changedFrom(this);
    }

    @Override
    public Entity<T> withEventIndex(Long index, String messageId) {
        return new ImmutableModelRoot<>(
                this, messageId, index,
                sequenceNumber(), previous());
    }

    @Override
    public Entity<T> withSequenceNumber(long sequenceNumber) {
        return new ImmutableModelRoot<>(
                this, lastEventId(), lastEventIndex(),
                sequenceNumber, previous());
    }

    @Override
    public Entity<T> previous() {
        ApplyReads.noteOther();
        return super.previous();
    }

    /** Returns the revision that an earlier change of a commit that is not stored yet replaced by this one, if any. */
    Entity<T> replaced() {
        return super.previous() instanceof ModelRoot<T> preceding && preceding.stateIndex() == stateIndex
                ? super.previous() : null;
    }

    /**
     * Returns this revision with the supplied in-memory predecessor.
     */
    @Override
    public ImmutableModelRoot<T> withPrevious(Entity<T> previous) {
        return new ImmutableModelRoot<>(
                this, lastEventId(), lastEventIndex(),
                sequenceNumber(), previous);
    }
}
