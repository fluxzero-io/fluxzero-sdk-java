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

package io.fluxzero.sdk.persisting.eventsourcing;

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.modeling.AggregateEventRouting;
import io.fluxzero.sdk.modeling.AncestorValidation;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublication;
import io.fluxzero.sdk.modeling.EventPublicationStrategy;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.Model;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Indicates that a method or constructor applies an update to an entity, or creates or deletes an entity.
 * <p>
 * An {@code @Apply} method defines how a specific update modifies an entity. This update is typically the payload of a
 * command or other message expressing intent. Once validated and applied, the update may be published and/or stored as
 * an event, depending on the publication configuration.
 * <p>
 * {@code @Apply} can be placed:
 * <ul>
 *     <li>On a method inside the <strong>update class</strong> (e.g. {@code UpdateProduct#apply(Product)}),
 *         which receives the current state of the entity and returns the updated version</li>
 *     <li>On a method or static factory in the <strong>entity class</strong> itself
 *         (e.g. {@code Product#update(UpdateProduct)}), which describes how the entity processes a given update</li>
 *     <li>On a <strong>constructor</strong> or static method of the entity, if the update creates a new instance</li>
 * </ul>
 * <p>
 * For deletions, returning {@code null} signals that the entity should be removed. The applied event is still stored
 * and/or published according to the configured publication settings.
 * <p>
 * For independently stored {@link Model models}, the return value identifies the target model and its resulting state.
 * An apply may also return an ordered {@link java.util.Collection} of models; every value then joins the same atomic
 * model commit. A typed collection is validated against its declared element type. {@code Collection<Object>} is
 * supported when heterogeneous model types are useful and validates every returned value as a model at runtime.
 * Collection elements must be non-null and each persisted model identity may occur only once. Use
 * values read through an injected Graph to retain their expected revisions when promoting dynamic reads to writes;
 * previously unseen returned identities remain create-if-absent, not blind upserts. Later substeps see earlier
 * dynamic writes in the same atomic commit. A {@code void} apply is invalid for a model, as are other wrappers of
 * models such as {@code Stream}, {@code Optional} and arrays: an update with only such an apply is refused. Legacy
 * mutable entities inside aggregates may continue to use {@code void}, although immutable return values are strongly
 * preferred.
 * <p>
 * An apply may also return a changed {@link io.fluxzero.sdk.modeling.Graph}, or a collection of them. A Graph returned
 * by {@link io.fluxzero.sdk.modeling.Graph#delete()} deletes its model, which is how one apply deletes several models;
 * one returned by {@link io.fluxzero.sdk.modeling.Graph#update(java.util.function.UnaryOperator)} stores the new value.
 * A Graph that was not changed contributes nothing. The changes join the same commit, under the one applied event, and
 * use the revision that was read. The Graph must come from this evaluation, normally through an injected Graph, and
 * cannot be the result of {@code Graph.apply}. Declare {@code Collection<Graph<?>>} to change several model types and
 * {@code Collection<Object>} to mix models and Graphs. Inject the Graph if the declared result does not name
 * {@code Graph}, because a Graph that such an apply loads itself may start from a cached model and miss recent
 * relationship changes. To change another model than its own, declare such an apply on the update rather than on a
 * model. With a Runtime that does not keep the results of an apply, every application that rebuilds these models needs
 * an SDK version that supports Graph results.
 * <p>
 * When an update has applicable applies on both its payload type and an independently stored model, payload applies
 * run first. Model applies then receive the complete intermediate state produced by all payload applies, including a
 * model that the payload has just created. The two phases produce one atomic transition per model identity. Static
 * model applies remain supported as factories or stateless transformations; an independent static factory is a
 * fallback when the payload phase did not already produce its target. Explicit per-apply settings compose field by
 * field,
 * with an explicit model-side value overriding an explicit payload-side value and {@code DEFAULT} inheriting the
 * earlier value. Aggregates retain their existing entity-first, payload-fallback selection contract.
 * <p>
 * When the entity is part of a larger aggregate, Fluxzero automatically routes the update to the correct entity
 * instance using matching identifier fields, typically annotated with {@link EntityId}.
 * <p>
 * {@code @Apply} methods are also used during event sourcing to reconstruct an entity's state from past updates. The
 * exception is an apply that used more than the update and the previous value of its own
 * {@link io.fluxzero.sdk.modeling.Model Model}, such as another Model or the current time. Its result is stored with the
 * event, and reconstruction uses that result.
 * Keep them free of side effects. For a {@link io.fluxzero.sdk.modeling.Model Model} this is enforced for
 * application publications. Publishing a message from a model's {@code @Apply} method, live or during
 * reconstruction, throws an {@link IllegalStateException} with error code {@code FZ-SDK-0011}. Handle the applied
 * event in an event handler instead, or use a {@link io.fluxzero.sdk.scheduling.Deadline @Deadline} for delayed
 * work. Legacy aggregates are not affected.
 * <p>
 * Method parameters are injected automatically. Supported parameters include:
 * <ul>
 *     <li>The current entity instance (for non-static apply methods)</li>
 *     <li>Any parent, grandparent, or other ancestor entity in the aggregate hierarchy</li>
 *     <li>Any independently stored model loaded for the current model commit, either as its value or as
 *         {@link io.fluxzero.sdk.modeling.Graph}{@code <T>}</li>
 *     <li>The update object itself</li>
 *     <li>The full {@link io.fluxzero.sdk.common.Message} or its {@link io.fluxzero.common.api.Metadata}</li>
 *     <li>Other context such as the {@link io.fluxzero.sdk.tracking.handling.authentication.User} performing the update</li>
 * </ul>
 * Injected models are read inputs. Only models returned by an apply are targeted by that apply.
 * A singular Model-returning apply may use an injected parent or further ancestor as its write target when no
 * direct write-target ID is supplied. The existing
 * {@link io.fluxzero.sdk.modeling.Parent @Parent} relation supplies that identity at the pinned pre-apply boundary,
 * including when another apply deletes the child in the same atomic commit. An explicit direct write ID retains
 * precedence; ambiguous ancestors must be qualified with
 * {@link io.fluxzero.sdk.tracking.handling.Association @Association}.
 * Among several injected parameters of one Model type, one may stay unqualified when the payload has a property
 * named after that Model's ID; the others are qualified with {@code @Association}.
 *
 * <p>
 * Note that empty entities (where the value of the entity is {@code null}) are not injected unless the parameter
 * is annotated with {@code @Nullable}.
 * Any annotation whose simple name is {@code Nullable} is honoured; {@code jakarta.annotation.Nullable} is available
 * through the SDK's own dependencies. A Kotlin nullable parameter type ({@code T?}) counts as well when
 * {@code kotlin-reflect} is on the classpath.
 * A nullable read-only Model parameter also permits a null identifying property; write identities remain required.
 * A factory returning a non-null value without accepting current state requires absence. Incompatible creation or
 * a required missing current Model rejects a new action with the existing already-exists/not-found functional error.
 * Accept nullable current state for an explicit upsert. {@link #disableCompatibilityCheck()} suppresses incompatibility
 * rejection; it does not make a create-only factory overwrite an existing Model. Historical replay is not rejected
 * merely because a factory event was already accepted under earlier rules.
 *
 * <h2>Examples</h2>
 *
 * <h3>1. Creating a new entity from an @Apply method inside the update class</h3>
 * <pre>{@code
 * @Apply
 * Issue create() {
 *     return Issue.builder()
 *                 .issueId(issueId)
 *                 .count(1)
 *                 .status(IssueStatus.OPEN)
 *                 .details(issueDetails)
 *                 .firstSeen(lastSeen)
 *                 .lastSeen(lastSeen)
 *                 .build();
 * }
 * }</pre>
 *
 * <h3>2. Updating an entity with a new state</h3>
 * <pre>{@code
 * @Apply
 * Product apply(Product product) {
 *     return product.toBuilder().details(details).build();
 * }
 * }</pre>
 *
 * <h3>3. Deleting an entity</h3>
 * <pre>{@code
 * @Apply
 * Product apply(Product product) {
 *     return null;
 * }
 * }</pre>
 *
 * <h3>4. Deleting several models</h3>
 * <pre>{@code
 * @Apply
 * List<Graph<Shipment>> apply(Graph<Order> order) {
 *     return order.children(Shipment.class).stream().map(Graph::delete).toList();
 * }
 * }</pre>
 *
 * <h3>5. Defining apply methods inside the entity class</h3>
 * <pre>{@code
 * @Apply
 * static Product create(CreateProduct update) {
 *     return Product.builder()
 *                   .productId(update.getProductId())
 *                   .details(update.getDetails())
 *                   .build();
 * }
 *
 * @Apply
 * Product update(UpdateProduct update) {
 *     return this.toBuilder().details(update.getDetails()).build();
 * }
 *
 * @Apply
 * Product delete(DeleteProduct update) {
 *     return null;
 * }
 * }</pre>
 *
 * <h4>Routing example with aggregates and nested entities</h4>
 * <pre>{@code
 * @Aggregate
 * class ProductCategory {
 *     String categoryId;
 *
 *     @Member
 *     List<Product> products;
 * }
 * }</pre>
 * Updates targeting `Product` will automatically be routed based on `@EntityId` inside `Product`.
 *
 * @see io.fluxzero.sdk.modeling.Aggregate
 * @see Model
 * @see AggregateEventRouting
 * @see EntityId
 * @see io.fluxzero.sdk.modeling.Member
 * @see EventPublication
 * @see EventPublicationStrategy
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
public @interface Apply {

    /**
     * Overrides inherited cascading Model assertions for this mutation. This never suppresses payload/local
     * assertions or stored relationship constraints. DEFAULT inherits an earlier Apply setting.
     */
    AncestorValidation ancestorValidation() default AncestorValidation.DEFAULT;


    /**
     * Overrides conflict handling for the model produced by this apply.
     */
    ModelConflictPolicy conflictPolicy() default ModelConflictPolicy.DEFAULT;

    /**
     * Overrides whether this apply participates in automatic model command handling.
     */
    AutomaticModelHandling automaticHandling() default AutomaticModelHandling.DEFAULT;

    /**
     * Overrides command-result completion for graph projections affected by this apply.
     */
    GraphProjectionCompletion graphProjectionCompletion()
            default GraphProjectionCompletion.DEFAULT;

    /**
     * Controls whether the update should result in a published update, depending on whether the entity was actually
     * modified.
     * <p>
     * This overrides the default from the enclosing aggregate, if set.
     *
     * @return update publication behavior
     */
    EventPublication eventPublication() default EventPublication.DEFAULT;

    /**
     * Controls how the applied update is stored and/or published, and whether publish-only updates advance aggregate
     * state for the owning aggregate type. An explicit strategy replaces the strategy of the enclosing Model or
     * aggregate. {@link #eventPublication()} still decides first whether the update takes effect at all: with
     * {@link EventPublication#IF_MODIFIED IF_MODIFIED}, the default, an update that leaves the entity unchanged is
     * neither stored nor published, whatever the strategy. A publish-only apply cannot change an event-sourced
     * {@link Model}; Fluxzero rejects such a transition before commit because its stored stream could not reconstruct
     * the new state. To publish a publish-only notification that leaves the Model unchanged, combine
     * {@link EventPublicationStrategy#PUBLISH_ONLY PUBLISH_ONLY} with
     * {@link EventPublication#ALWAYS eventPublication = ALWAYS}. Changes to document-loaded models remain supported.
     *
     * @return strategy for persisting and/or publishing the applied update
     */
    EventPublicationStrategy publicationStrategy() default EventPublicationStrategy.DEFAULT;

    /**
     * Controls how an update event published by this apply method is assigned to a message segment.
     * <p>
     * This setting applies to aggregates and defaults to the enclosing aggregate configuration. Events produced by
     * independent {@link Model Models} use ordinary message routing; annotate their payload with
     * {@link io.fluxzero.sdk.publishing.routing.RoutingKey @RoutingKey} when related events should share a segment.
     *
     * @return routing behavior for the applied update event
     */
    AggregateEventRouting eventRouting() default AggregateEventRouting.DEFAULT;

    /**
     * Disables apply-compatibility checking for this method.
     * <p>
     * Unless property {@code fluxzero.assert.legal.apply-compatibility} is explicitly set to {@code false}, Fluxzero
     * verifies that at least one {@code @Apply} method is compatible with the current entity state.
     * <p>
     * Setting this flag to {@code true} exempts this method from that check.
     */
    boolean disableCompatibilityCheck() default false;
}
