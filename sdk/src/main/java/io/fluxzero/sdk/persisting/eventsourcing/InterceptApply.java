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

import io.fluxzero.sdk.modeling.AssertLegal;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Collection;

/**
 * Indicates that a method should intercept and potentially transform an update before it is applied to an entity.
 * <p>
 * This annotation is typically used to:
 * <ul>
 *     <li>Suppress updates that should be ignored</li>
 *     <li>Rewrite or correct invalid updates</li>
 *     <li>Split a single update into multiple updates</li>
 * </ul>
 * <p>
 * Unless current-input checks are enabled, interceptors are invoked <strong>before</strong> any {@link Apply @Apply} or {@link AssertLegal @AssertLegal}
 * methods. If multiple interceptors match, they are invoked recursively until the result stabilizes.
 * For independently stored models, an interceptor declared on the payload runs before an applicable interceptor
 * declared on the model. The model interceptor receives the payload interceptor's actual output. A replacement with
 * a different payload type starts the same payload-then-model selection for that new type.
 *
 * <p>
 * Interceptors can return:
 * <ul>
 *     <li>The original update (no change)</li>
 *     <li>{@code null} or {@code void} to suppress the update</li>
 *     <li>An {@link java.util.Optional}, {@link Collection}, or {@link java.util.stream.Stream} to emit zero or more updates</li>
 *     <li>A staged {@link io.fluxzero.sdk.modeling.Graph} returned by
 *         {@link io.fluxzero.sdk.modeling.Graph#update(java.util.function.UnaryOperator)} or
 *         {@link io.fluxzero.sdk.modeling.Graph#delete()} to change that independently stored model in the same
 *         commit</li>
 *     <li>A different object to replace the update</li>
 * </ul>
 *
 * <h2>Mapping a command to its stored event</h2>
 * An interceptor on a command can look up or compute what the command does not carry and return the event to store.
 * Set {@link #input()} to {@link InterceptedInput#PUBLISH} to publish the command as well, without storing it:
 * <pre>{@code
 * record RegisterCard(WalletId walletId, String cardNumber) {
 *     @InterceptApply(input = InterceptedInput.PUBLISH)
 *     CardRegistered toEvent(Wallet wallet) {
 *         return new CardRegistered(walletId, lastFour(cardNumber));
 *     }
 * }
 * }</pre>
 *
 * <h2>Interaction with legality assertions</h2>
 * With current-input checks disabled, interception fully determines the effective update sequence before {@link AssertLegal @AssertLegal} and
 * {@link Apply @Apply} are considered:
 * <ul>
 *     <li>A retained update runs its matching immediate assertions before it is applied.</li>
 *     <li>A suppressed update runs neither its assertions nor its apply methods.</li>
 *     <li>A replacement runs assertions for the replacement, not for the original update.</li>
 *     <li>Expanded updates are asserted and applied in encounter order. Each update's immediate assertions see the
 *         state produced by earlier updates.</li>
 * </ul>
 * Assertions configured with {@code @AssertLegal(afterHandler = true)} remain deferred until handler completion. If
 * an invariant must survive replacement, enable {@link #assertCurrent()}: the current input's immediate assertions
 * run before interception and its after-handler assertions see final state. Suppressed inputs are checked too.
 * Every replacement keeps its own normal assertions; a bare unchanged input is not checked twice.
 * Model reads participate in atomic conflict checks; RETRY reevaluates and guarded ACCEPT becomes FAIL.
 * DEFAULT follows {@code fluxzero.interceptApply.assertCurrent} ({@code FLUXZERO_INTERCEPT_APPLY_ASSERT_CURRENT}),
 * enabled from defaults version {@code 2026.10.04}. Explicit method overrides take precedence.
 *
 * <p>
 * Method parameters are automatically injected and may include:
 * <ul>
 *     <li>The current entity (if it exists)</li>
 *     <li>Any parent or ancestor entity in the aggregate</li>
 *     <li>Any independently stored {@link io.fluxzero.sdk.modeling.Model @Model} loaded for the current model commit,
 *         either as its value or as a lazy {@link io.fluxzero.sdk.modeling.Graph}{@code <T>}</li>
 *     <li>The update object (if defined on the entity side)</li>
 *     <li>Context like {@link io.fluxzero.common.api.Metadata}, {@link io.fluxzero.sdk.common.Message}, or
 *         {@link io.fluxzero.sdk.tracking.handling.authentication.User}</li>
 * </ul>
 * Injected models are read inputs unless one of the emitted updates later targets and returns them from an
 * {@link Apply @Apply}.
 *
 * <p>
 * Note that empty entities (where the value is {@code null}) are not injected unless the parameter is annotated with
 * {@code @Nullable}.
 * Any annotation whose simple name is {@code Nullable} is honoured; {@code jakarta.annotation.Nullable} is available
 * through the SDK's own dependencies. A Kotlin nullable parameter type ({@code T?}) counts as well when
 * {@code kotlin-reflect} is on the classpath.
 *
 * <h2>Examples</h2>
 *
 * <h3>1. Rewrite a duplicate create into an update (inside the update class)</h3>
 * <pre>{@code
 * @InterceptApply
 * UpdateProject resolveDuplicateCreate(Project project) {
 *     // If this method is invoked, the Project already exists
 *     return new UpdateProject(projectId, details);
 * }
 * }</pre>
 *
 * <h3>2. Suppress a no-op update</h3>
 * <pre>{@code
 * @InterceptApply
 * Object ignoreNoChange(Product product) {
 *     if (product.getDetails().equals(details)) {
 *         return null; // suppress update
 *     }
 *     return this;
 * }
 * }</pre>
 *
 * <p><strong>Note:</strong> You typically do <em>not</em> need to implement this kind of check manually if the
 * enclosing {@link io.fluxzero.sdk.modeling.Aggregate @Aggregate} or specific
 * {@link Apply @Apply} method is configured with
 * {@link io.fluxzero.sdk.modeling.EventPublication#IF_MODIFIED IF_MODIFIED}.
 * That configuration ensures that no event is stored or published if the entity is not modified.
 *
 * <h3>3. Expand a bulk update into individual operations</h3>
 * <pre>{@code
 * @InterceptApply
 * List<CreateTask> explodeBulkCreate() {
 *     return tasks;
 * }
 * }</pre>
 *
 * <h3>4. Change graph models in the same commit</h3>
 * <pre>{@code
 * @InterceptApply
 * List<?> move(Graph<Order> order) {
 *     Graph<OrderLine> line = order.find(lineId, OrderLine.class)
 *             .orElseThrow();
 *     return List.of(this, line.update(value -> value.withOrderId(targetOrderId)));
 * }
 * }</pre>
 * The original domain update remains the stored event shared by every changed model. Direct graph updates are replayed
 * against a fresh pinned state after an accepted conflict, so their update function must be deterministic and free of
 * external side effects. Return ordinary domain updates when their {@link Apply @Apply} publication configuration
 * should govern the transition; returning a graph produced by {@code apply(...)} is deliberately unsupported.
 *
 * <h3>5. Recursive interception</h3>
 * <p>
 * If the result of one {@code @InterceptApply} method is a new update object, Fluxzero will look for matching
 * interceptors for the new value as well — continuing recursively until no further changes occur.
 *
 * @see Apply
 * @see AssertLegal
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface InterceptApply {
    /**
     * Validates the selected interceptor's current input within the same commit attempt, before interception.
     * Immediate assertions see the current state; after-handler assertions retain this input and see final state.
     * A suppressed input is still checked. An unchanged input is checked once per scope and phase.
     * Only operations with legality checks enabled use this option; replay and unchecked apply remain unchanged.
     * DEFAULT uses {@code fluxzero.interceptApply.assertCurrent}, enabled from defaults version {@code 2026.10.04}.
     */
    AssertCurrent assertCurrent() default AssertCurrent.DEFAULT;

    /**
     * Whether the input is also published once this method has replaced it. By default the replaced input is
     * discarded. With {@link InterceptedInput#PUBLISH} the replacements are stored and published as usual and the
     * input is published as an event of its own in the same commit, without an {@link Apply @Apply} method of its
     * own. Such a method returns only the replacements, never its input. See {@link InterceptedInput} for the rules.
     */
    InterceptedInput input() default InterceptedInput.DEFAULT;

}
