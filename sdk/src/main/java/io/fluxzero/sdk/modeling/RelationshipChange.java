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

/**
 * What changes in memory did to the stored relationships of one Model. A relationship is stored when a Model gets other
 * parents, and ends when its parent is deleted. It is therefore not always what the value of the child says: a child
 * that outlives its parent keeps the ID, also if a later commit creates the parent again. A deletion has no effect on the
 * children if the same commit creates the Model again.
 *
 * @param parents    whether the Model was created, deleted or got other parents, so that its value tells its parents
 * @param children   whether an earlier commit deleted the Model, which ended the stored relationships of its children
 * @param deletedNow whether the current commit deleted the Model, and has not created it again
 */
record RelationshipChange(boolean parents, boolean children, boolean deletedNow) {
    /** Storage knows the relationships of this Model. */
    static final RelationshipChange NONE = new RelationshipChange(false, false, false);
    /** Storage does not know this Model yet. */
    static final RelationshipChange CREATED = new RelationshipChange(true, false, false);

    /** What changes in memory did to the relationships of the Model with this value. */
    static RelationshipChange of(Entity<?> entity) {
        return entity == null ? NONE : entity instanceof ImmutableModelRoot<?> root ? root.relationshipChange() : CREATED;
    }

    /** Whether this Model was deleted in memory. A Model that never existed was not. */
    static boolean deleted(Entity<?> entity) { return entity != null && entity.isEmpty() && of(entity).endsChildren(); }

    /** Whether the stored relationships of the children of this Model have ended. */
    boolean endsChildren() { return children || deletedNow; }

    /** This change, followed by one of the value of the Model in the same commit. */
    RelationshipChange then(Object before, Object after) {
        return then(before != null, after, parents || EntityMetadata.sameParents(before, after));
    }

    /** This change, followed by another change of the same commit. */
    RelationshipChange then(Change change) {
        return change.after() == null ? then(change.existedBefore(), null, false) : then(change.before(), change.after());
    }

    /** This change after its commit. What a later commit creates is another Model for the children. */
    RelationshipChange committed() { return deletedNow ? new RelationshipChange(parents, true, false) : this; }

    private RelationshipChange then(boolean existed, Object after, boolean sameParents) {
        return after == null ? existed ? new RelationshipChange(true, children, true) : this
                : (parents || sameParents) && !deletedNow ? this : new RelationshipChange(true, children, false);
    }
}
