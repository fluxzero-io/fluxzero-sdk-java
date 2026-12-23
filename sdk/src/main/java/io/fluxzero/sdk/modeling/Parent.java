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

import io.fluxzero.sdk.web.ApiDoc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a Model, registers a directed Graph relationship whose property contains one parent ID or a collection of parent IDs.
 * <p>
 * Choose which relationships belong in the Graph first, then choose each relationship's deletion policy.
 * A plain typed {@link Id} without this annotation stores a reference but registers no Graph edge.
 * This annotation defaults to cascade deletion; {@code @Parent(deleteOnParentDeletion = false)} expresses a
 * normal non-owning Graph relation. For example, a LineItem can have an owning {@code @Parent OrderId orderId}
 * and a non-owning {@code @Parent(deleteOnParentDeletion = false) ProductId productId}: deleting the order
 * deletes the line, whereas deleting the product does not.
 * <p>
 * On a scheduled message or command payload, this also declares schedule ownership: deletion of any referenced,
 * already committed Model asynchronously cancels the schedule. Applicable {@code @Apply} returns of {@code null},
 * cascaded deletion and hard erasure all invalidate ownership. Null references and
 * {@code deleteOnParentDeletion = false} do not own the schedule. The schedule is not a Model or Graph node;
 * {@code pathInParent} and {@code apiDoc} do not compose it. Already delivered work cannot be recalled.
 * The Model-only {@link #maxChildren()}, {@link #required()} and {@link #preventParentDeletion()} shorthands do not
 * apply to schedule or command payload declarations.
 * Explicit {@link io.fluxzero.sdk.scheduling.Schedule#withParents(Object...)} selections override these declarations.
 * <p>
 * Both sides remain independent model and persistence boundaries. Use a parent relationship when the child has its own
 * creation, update history, retention, or deletion lifecycle but belongs in the parent's domain graph. Being rendered
 * below the parent, or being deleted with it by default, does not turn the child into an embedded {@link Member}.
 * A child identifier that is meaningful only below this parent can use {@link EntityId#parentScoped()}.
 * <p>
 * A parent reference is stored independently from both model values so changing this property can attach, detach, or
 * move the child without loading or rewriting either parent. A {@code null} value means that the property currently has no
 * parent. Non-null values use their {@link Object#toString()} representation as the referenced model identity.
 * <p>
 * A {@link java.util.Collection} (including List and Set) registers one edge per distinct parent ID, using the
 * same path and policies for each edge. A null or empty collection has no parents; null elements, raw collections,
 * nested collections, arrays and maps are not supported. The collection element type supplies the ID type.
 * Collection order does not define Graph child ordering. Field and getter declarations behave identically.
 * Deleting any owning parent still deletes the child; use {@code deleteOnParentDeletion = false} for shared,
 * independently retained children. Parent-scoped identity still requires one unambiguous parent scope.
 * <p>
 * The parent model type is inferred when the property is an {@link Id}{@code <T>}. For a {@link String} or another
 * untyped ID, {@link #value()} may name the parent model explicitly. An explicit type is required only for features
 * that need parent model metadata, including automatic graph-document composition.
 * A typed parent may target the declaring model type itself, for example to represent folders within folders.
 * Concrete relationship cycles are rejected atomically when the relationship change is committed.
 * <p>
 * {@link #pathInParent()} is an optional path relative to the parent document. Supplying it opts this edge into
 * automatic virtual-document stitching and CQRS graph placement. Omitting it leaves relationship navigation and graph
 * bundles available without silently deriving a durable document path from a Java class name. The path names a
 * list-valued collection: the runtime appends deterministic numeric child positions, so numeric path segments are not
 * allowed.
 * Graph placement is independent from persistence and search activation. This path alone creates no document.
 * Enable {@link Model#searchable()} on the child or on an ancestor whose searchable scope includes this composed edge.
 * Indexed canonical nodes then support both direct and relationship queries, including
 * {@code search(Child.class).whereParent(parentId)}, without requiring {@code DOCUMENT} persistence.
 * An ancestor-ID filter needs no searchable parent; a parent-content predicate requires an indexed parent node.
 * Identity-based Graph navigation needs neither search documents nor an explicit composition path.
 * {@link #apiDoc()} optionally describes the list-valued property created at that path when the graph is used as a
 * documented web response. It has no effect unless {@link #pathInParent()} is set.
 * <p>
 * By default the relationship also owns the child's lifecycle: deleting the referenced parent deletes this model and
 * its likewise owned descendants in the same atomic model commit. Set {@link #deleteOnParentDeletion()} to
 * {@code false} for a non-owning relation, including shared or independently retained children.
 * Disabling cascade alone does not block deletion of the referenced parent; use
 * {@link #preventParentDeletion()} for the equivalent SDK-provided domain check.
 * It also does not permit concrete Graph cycles. This lifecycle rule does not require a graph path and
 * moving a child by changing its parent ID does not count as parent deletion.
 * Sole-Graph event/notification handlers for a cascaded child observe its empty current value and historical
 * before-state through the original published event, just as for a direct logical deletion. Reading that before-state
 * requires stored history; DOCUMENT-only persistence does not retain previous document versions.
 * <h2>Errors of the constraint shorthands</h2>
 * {@link #required()}, {@link #maxChildren()} and {@link #preventParentDeletion()} refuse the whole mutation with an
 * {@link io.fluxzero.sdk.tracking.handling.IllegalCommandException} from {@link ModelErrors}; nothing is committed.
 * <ul>
 *     <li>{@code required}, no parent referenced: {@link ModelErrors#parentRequired(Class)}</li>
 *     <li>{@code required}, a referenced parent does not exist: {@link ModelErrors#parentNotFound(Class)}</li>
 *     <li>{@code maxChildren}: {@link ModelErrors#maxChildrenExceeded(Class, Class)}</li>
 *     <li>{@code preventParentDeletion}: {@link ModelErrors#parentDeletionBlocked(Class, Class)}</li>
 * </ul>
 * The arguments are the parent Model type and, where present, the child Model type; they only shape the message.
 * Each call creates a new exception, unlike the shared {@link ModelErrors#NOT_FOUND_EXCEPTION} instance, so compare
 * by type and message rather than by identity. A {@code TestFixture} compares an expected exception by value:
 * <pre>{@code
 * fixture.whenCommand(new AddLineItem(lineItemId, unknownOrderId))
 *         .expectExceptionalResult(ModelErrors.parentNotFound(Order.class));
 * }</pre>
 * <p>
 * Declaring metadata does not load a parent on child reads. Mutations load parents only when otherwise needed,
 * including applicable {@link AssertLegal#cascade() cascading assertions}.
 * A one-to-one companion model may annotate the same property with {@link EntityId}; entity-ID affixes affect only
 * the companion's repository identity and do not alter the parent reference value.
 *
 * @see Model
 * @see Member
 * @see EntityId
 */
@Documented
@Target({ElementType.FIELD, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Parent {

    /**
     * Whether cascading assertions on this parent and its ancestors apply to this child and its descendants.
     * False stops only this route; other parent routes and the child's own assertions remain active.
     * This is local SDK policy, independent of deletion/search policies; annotation changes need no stored rewrite.
     */
    boolean validateAncestors() default true;

    /**
     * Explicit parent model type for an untyped ID. Must match the inferred {@link Id} target when both are present.
     */
    Class<?> value() default void.class;

    /**
     * Explicit possible parent model types for a polymorphic {@link Id} property.
     * <p>
     * At runtime the concrete {@link Id} subtype selects exactly one of these model types through its declared type.
     * This keeps graph validation, API documentation, cascade deletion and cycle detection statically knowable while
     * allowing one domain property such as {@code Id<?> nominee} to refer to different model types. This attribute and
     * {@link #value()} are mutually exclusive.
     * The standard serializer preserves polymorphic IDs as an object with {@code name} (logical Model name) and
     * {@code id} (functional ID). Each allowed Model must declare its concrete ID class as {@link EntityId}.
     * This allowlist is also enforced when reading the discriminator; unknown or ambiguous names are rejected.
     */
    Class<?>[] types() default {};

    /**
     * Optional slash-separated, non-reserved collection path relative to the parent document.
     */
    String pathInParent() default "";

    /**
     * Whether searchability may propagate from the referenced parent through this relationship.
     * <p>
     * This setting does not make either Model searchable by itself. {@link Model#searchable()} starts a searchable
     * scope; this setting controls whether that scope may propagate across this relationship.
     * <p>
     * Search propagation only applies when this relationship participates in search composition through a non-empty
     * {@link #pathInParent()}. This setting does not create a composition path. A pathless parent relationship remains
     * available for ordinary Graph navigation and relationship predicates, but does not inherit search activation.
     * <p>
     * When {@code true} (the default), a searchable parent can make this child and its composed descendants effectively
     * searchable even when the child's own {@link Model#searchable()} value is {@code false}. When {@code false}, the
     * complete branch is excluded from ancestor search Graphs and Graph-document notifications, in every projection
     * mode, and inherited searchability stops at this edge.
     * <p>
     * The child may still activate its own searchable scope, or inherit searchability through another included parent
     * relationship. Ordinary Graph navigation, response composition, persistence, loading by identity, deletion policy
     * and schedule ownership remain independent.
     * <p>
     * This policy is persisted with the relationship. Existing relationships retain their previous policy until
     * explicitly rewritten; an annotation change or an ordinary value-only update does not rewrite them.
     * Rebuild existing stored Graph projections after migrating the relationships.
     */
    boolean propagateSearch() default true;

    /**
     * Optional API documentation for the list-valued graph property at {@link #pathInParent()}.
     * <p>
     * The child item schema is inferred from the model that declares this parent reference. Nested path segments are
     * represented as objects, while the final path segment is represented as an array of child models. Structural
     * {@link ApiDoc} hints such as {@link ApiDoc#type()}, {@link ApiDoc#format()}, and {@link ApiDoc#implementation()}
     * cannot override that inferred array and child type. Use {@link ApiDoc#exclude()} to keep this relationship out
     * of every documented graph while retaining it in the runtime model graph.
     */
    ApiDoc apiDoc() default @ApiDoc;

    /**
     * Whether this model is deleted when the referenced parent is logically deleted.
     * <p>
     * The default expresses parent-owned child lifecycle. Set this to {@code false} for a non-owning Graph relation
     * or a model which must remain independently addressable after this parent disappears. The policy is per edge:
     * another owning parent may still cascade deletion to the same child. This setting does not prevent parent
     * deletion or relax Graph cycle checks.
     * <p>
     * The policy applies to logical deletion only. A hard deletion planned with
     * {@link io.fluxzero.common.api.modeling.ModelDeletionCascade#DESCENDANTS} follows every parent relationship and
     * therefore also erases a child that has this set to {@code false}. Inspect the plan, and detach the child or
     * delete exact models with {@link io.fluxzero.common.api.modeling.ModelDeletionCascade#NONE} when it must remain.
     */
    boolean deleteOnParentDeletion() default true;

    /**
     * On a Model relationship, maximum distinct children of this logical Model type and composition path for one
     * parent.
     * Pathless relationships of the same child Model type share a limit. Different child types or paths do not.
     * {@code -1} means unlimited; zero disallows increasing the child count. Values below {@code -1} are invalid.
     * <p>
     * This is an SDK shorthand for a Graph-based domain check. The consumed relationship collection participates in
     * normal Model conflict detection, so concurrent additions or moves trigger the configured conflict/retry flow.
     * Existing overcapacity may remain while the final count does not grow.
     * <p>
     * A mutation that would grow the count beyond the limit is refused with
     * {@link ModelErrors#maxChildrenExceeded(Class, Class)} for the parent and child Model types.
     */
    int maxChildren() default -1;

    /**
     * On a Model relationship, requires at least one referenced parent and requires every referenced parent to exist
     * in the final mutation state. A parent and child may be created together. For collection-valued parent
     * properties, an empty collection is treated like an absent reference.
     * <p>
     * This is an SDK shorthand for reading and checking the referenced Models in the same mutation. Those reads use
     * the existing Model conflict contract; no separate Runtime constraint is installed.
     * <p>
     * A mutation that leaves the reference absent is refused with {@link ModelErrors#parentRequired(Class)}; one that
     * references a parent that does not exist with {@link ModelErrors#parentNotFound(Class)}. Both take the parent
     * Model type.
     */
    boolean required() default false;

    /**
     * On a Model relationship, rejects logical deletion of a referenced parent while this relationship survives the
     * final mutation state. This takes precedence over {@link #deleteOnParentDeletion()}: the SDK does not cascade this
     * edge. Explicitly deleting the child in the same mutation permits parent deletion; detaching does too when the
     * final reference still satisfies {@link #required()}. Administrative hard erasure is outside this domain check.
     * <p>
     * The refused deletion fails with {@link ModelErrors#parentDeletionBlocked(Class, Class)} for the parent and child
     * Model types.
     */
    boolean preventParentDeletion() default false;
}
