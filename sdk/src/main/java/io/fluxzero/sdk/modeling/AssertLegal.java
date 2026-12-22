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

package io.fluxzero.sdk.modeling;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to mark methods or fields that assert whether a command or query is legal, given the current state of an
 * aggregate.
 * <p>
 * Can be used in two ways:
 * <ul>
 *     <li>On methods inside a command or query class to perform legality checks directly</li>
 *     <li>On properties of a command or query class to delegate legality checks to the annotated property’s class</li>
 * </ul>
 *
 * <h2>Method-based usage</h2>
 * Annotated methods are invoked after the aggregate and its entities are loaded using
 * {@link io.fluxzero.sdk.modeling.Entity#assertLegal} or {@link io.fluxzero.sdk.modeling.Entity#assertAndApply}.
 * <p>
 * Parameters are injected automatically and may include:
 * <ul>
 *     <li>The command or query object itself</li>
 *     <li>Any matching entity from the aggregate tree (including parent or grandparent entities)</li>
 *     <li>Any independently stored {@link Model @Model} loaded for the current model commit, either as its value or
 *         as {@link Graph}{@code <T>} or {@link Entity}{@code <T>}</li>
 *     <li>Other framework-specific types like {@link io.fluxzero.sdk.common.Message} or {@link io.fluxzero.sdk.tracking.handling.authentication.User}</li>
 * </ul>
 * Commit-scoped models injected into an assertion are read-only inputs; injection alone does not target or store them.
 * <p>
 * Note that empty entities (i.e., those with {@code null} values) are not injected unless the parameter is annotated with {@code @Nullable}.
 * Any annotation whose simple name is {@code Nullable} is honoured; {@code jakarta.annotation.Nullable} is available
 * through the SDK's own dependencies. A Kotlin nullable parameter type ({@code T?}) counts as well when
 * {@code kotlin-reflect} is on the classpath.
 * A Model reference whose identifying payload property is {@code null} behaves like a missing Model: an assertion
 * that requires the Model is skipped, and one with a {@code @Nullable} parameter runs with {@code null}. Validate the
 * payload property itself when the reference is mandatory.
 * The same holds for an unqualified ancestor parameter when the Model it is reached from does not exist: the
 * assertion is skipped, so the apply reports the missing Model. An ancestor type that an existing Model cannot reach,
 * or an explicit {@code @Association} that matches nothing, remains an error.
 *
 * <h3>Example: Validate entity does not exist yet</h3>
 * <pre>{@code
 * @AssertLegal
 * void assertNew(Issue issue) {
 *     throw new IllegalCommandException("Issue already exists");
 * }
 * }</pre>
 *
 * <h3>Example: Validate entity does exist</h3>
 * <pre>{@code
 * @AssertLegal
 * void assertExists(@Nullable Issue issue) {
 *     if (issue == null) {
 *         throw new IllegalCommandException("Issue not found");
 *     }
 * }
 * }</pre>
 *
 * <h2>Starting snapshot for Model mutations</h2>
 * For a new, independent Model mutation with no already selected read boundary, a declared {@code Graph<T>}
 * parameter on a selected assertion establishes a storage-current starting snapshot before assertions run.
 * This also covers synchronous Models discovered dynamically by the assertion through
 * {@link io.fluxzero.sdk.Fluxzero#loadCurrentGraph(Object, Class)} on the same repository and namespace.
 * An explicit current read earlier in the handler is not required and is not reused as the mutation's boundary.
 * <p>Once an attempt has a boundary, Graph injection and current-read shortcuts retain it and its staged state;
 * they do not refresh midway through evaluation. Historical reads and event-sourced replay keep their own
 * boundaries. A plain Model value parameter may use a coherent cached starting snapshot. An assertion rejection
 * is not a commit conflict and is not retried just because fresher state could have allowed the update.
 * Changes to relevant dependencies after a successful assertion remain subject to the commit conflict policy: FAIL rejects,
 * and RETRY reevaluates the complete attempt at a fresh boundary.</p>
 *
 * <h2>Property-based usage</h2>
 * When placed on a field of a command or query payload (e.g., {@code @AssertLegal UserDetails details}),
 * the framework will look for {@code @AssertLegal} methods or fields within that field’s value.
 * <p>
 * This enables modular legality checks colocated with the data they validate.
 *
 * <h3>Example</h3>
 * <pre>{@code
 * public class UpdateUser {
 *     UserId userId;
 *
 *     @AssertLegal
 *     UserDetails details; // triggers @AssertLegal methods inside UserDetails
 * }
 * }</pre>
 *
 * <h2>Return value inspection</h2>
 * If an {@code @AssertLegal} method returns a non-null object, Fluxzero will also inspect that return value for further
 * {@code @AssertLegal} methods or properties. This allows for deep, composable validation logic.
 * <p>For independent {@link Model Models}, return values (including collection elements) are traversed in the
 * returning method's phase. Nested methods keep the original payload, metadata, user and application parameter
 * resolvers; injected Models are loaded at the same pinned read boundary and participate in conflict validation.
 * Model references are selected per parameter from the nearest validator declaring them, then enclosing validators,
 * then the triggering payload. Explicit nulls and empty collections do not fall back. Association metadata retains
 * its usual precedence for that parameter, without replacing unrelated selections. Ancestors follow the selected
 * references. This selection does not replace the original payload supplied to payload parameters.
 * Null values are ignored. Each object identity is visited once within a payload or Model assertion phase, so shared
 * references and cycles do not execute its checks repeatedly. Nesting beyond 256 levels is rejected.</p>
 * <p>Annotated Model fields, including record components, delegate in both phases; methods on their values select
 * their own {@link #afterHandler()} timing. A method is invoked only in its declared phase, even when it is a no-arg
 * accessor. To share one validation object between before and after checks, expose it through an annotated field
 * rather than relying on a before-method being invoked again after apply. {@link io.fluxzero.sdk.Fluxzero#assertLegal(Object)}
 * performs only immediate checks. Rebase under ACCEPT and event replay do not rerun assertions.</p>
 *
 * <h2>Interaction with intercepted updates</h2>
 * {@link io.fluxzero.sdk.persisting.eventsourcing.InterceptApply @InterceptApply} resolves the effective update or
 * updates first when current-input checks are disabled. Assertions then run for a retained update, do not run for a suppressed update, and run only for
 * the replacement when the original update is replaced. Expanded updates are processed in encounter order: each
 * update's immediate assertions run before its apply methods and see state produced by earlier updates. Assertions
 * configured with {@link #afterHandler()} remain deferred until handler completion. For Models, every ordinary,
 * nested, retained-input and cascading after-handler check sees the complete final state of the atomic Model
 * operation, including later split outputs and automatic child deletions. Each check retains its own payload,
 * metadata and user context. A failure rejects the entire operation before commit; this does not combine separate
 * commands or commits into one transaction.
 *
 * <p>{@code @InterceptApply(assertCurrent = AssertCurrent.ENABLED)} retains checks for that interceptor's input.
 * Immediate checks run before interception within the commit attempt; retained after-handler checks use final state.
 * This applies even to suppressed input. DEFAULT enables this from defaults version {@code 2026.10.04}, unless
 * {@code fluxzero.interceptApply.assertCurrent} overrides it. Explicit annotation settings win.</p>
 *
 * <h2>Ordering</h2>
 * Cascading rules prevalidate resolved scopes before ordinary assertions; result-dependent routes are checked
 * after the pure apply returns, against the logical before-state. Multiple ordinary legality methods may be invoked.
 * For independently stored models, ordinary assertions declared on the payload and on the model are ordered together
 * by {@link #priority()}, with higher values taking precedence, so a high-priority model assertion runs before a
 * default-priority payload assertion. At equal priority, payload assertions run before model assertions; within
 * each of those groups methods are invoked in deterministic order by method name and signature. Without explicit
 * priorities all payload assertions therefore precede all model assertions. Immediate assertions see the state
 * before apply; deferred assertions use the same order against the fully composed state. Priority does not move an
 * assertion across the immediate and deferred phases, nor relative to cascading rules.
 * <p>A Model's own assertion methods run for a payload that identifies the Model, through a property named after
 * the Model's {@link EntityId}, a typed {@link Id}, or the single association property through which the payload's
 * own handlers inject it, when a selected handler names the Model as its single
 * {@link io.fluxzero.sdk.persisting.eventsourcing.Apply @Apply} result or as an injected parameter. This holds
 * whether or not the Model class is registered as a handler, and equally for the Model's own {@code @Apply} and
 * {@code @InterceptApply} methods. Model-declared methods do not run for a Model the payload addresses through
 * several associations or reaches only through an ancestor.</p>
 *
 * <p>A Model returned by a collection or dynamically typed {@code @Apply} is known only once that apply has
 * returned. Its own assertion methods then run per returned instance and before the commit: ordinary rules against
 * the previous value when the Model already existed, {@link #afterHandler()} rules against the result.</p>
 *
 * <h2>Execution timing</h2>
 * By default, checks run immediately during handler execution. You can defer them until after the handler completes
 * using {@link #afterHandler()}. For an Aggregate, deferred checks see the final state of the handler and
 * run before its automatic Aggregate commits. A direct {@link Entity#assertAndApply(Object)} call outside
 * a handler supplies the same boundary for its updates.
 *
 * @see io.fluxzero.sdk.modeling.Entity#assertLegal
 */
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface AssertLegal {
    int HIGHEST_PRIORITY = Integer.MAX_VALUE, LOWEST_PRIORITY = Integer.MIN_VALUE, DEFAULT_PRIORITY = 0;

    /**
     * Determines the order of assertions if there are multiple annotated methods (or fields on independent Models).
     * A method with higher priority will be
     * invoked before methods with a lower priority, whether it is declared on the payload or on the Model. Use
     * {@link #HIGHEST_PRIORITY} to ensure that the check is performed first. At equal priority payload assertions
     * precede Model assertions; within each, order is deterministic by method name and signature.
     */
    int priority() default DEFAULT_PRIORITY;

    /**
     * Also validates mutations of known descendants through enabled {@link Parent} relationships.
     * The declaring Model's own mutations remain subject to this assertion. Defaults to false.
     * Only Model methods opt into cascading; ordinary aggregate assertions retain their existing semantics.
     * All known enabled routes participate, including old and new routes when reparenting. Shared ancestors run
     * once per effective update/phase. Immediate rules see the logical before-state; after-handler rules see final state.
     * Result-bound routes are checked once the pure apply returns. Normal payload and context injection is retained.
     * <p>This is SDK-side validation; unavailable classes and missing parent values stop traversal, and replay does not
     * execute assertions. Deploy the rule to every writer. Read ancestors participate in atomic conflict validation:
     * RETRY reevaluates; configured ACCEPT becomes FAIL for guarded attempts. No new Runtime protocol is required.</p>
     * @see Parent#validateAncestors()
     * @see io.fluxzero.sdk.persisting.eventsourcing.Apply#ancestorValidation()
     */
    boolean cascade() default false;

    /** Restricts independent-Model assertion methods to assignable payload classes/interfaces; empty means unrestricted. */
    Class<?>[] allowedClasses() default {};

    /**
     * Determines if the legality check should be performed immediately (the default), or when the current handler is
     * done, i.e.: after @Apply and just before the aggregate updates are committed.
     * For independent Models, this selects method timing; annotated fields delegate to their values in both phases.
     */
    boolean afterHandler() default false;
}
