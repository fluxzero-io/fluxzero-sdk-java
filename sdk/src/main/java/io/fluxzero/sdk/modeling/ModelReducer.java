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

import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.modeling.CommitAttempt.NestedUpdates;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.asStream;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getBooleanProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.mapProperty;
import static io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor.preserveRestoredDataContext;

/**
 * Sole executor for the immutable handler and target knowledge in {@link MutationPlan}.
 * <p>
 * Interceptor outputs form ordered substeps under one pinned read boundary. Within a substep, payload handlers first
 * produce one immutable intermediate state and model handlers then consume that complete state. Handlers within either
 * phase never observe partial sibling results; only the composed final state becomes visible to later substeps. This
 * class owns handler invocation, result validation, ordering and staged Graph changes for live handling, retry, rebase
 * and reconstruction.
 */
public final class ModelReducer {
    private static final int MAX_SUBSTEPS = 10_000;

    static final ModelReducer EMPTY = new ModelReducer(MutationPlan.HandlerPlan.EMPTY, null);
    private static final Object NO_INTERCEPTION = new Object();

    private final MutationPlan.HandlerPlan handlers;
    private final MutationPlan.DirectSingleTargetApply directApply;
    private final MutationPlan.CompiledHandler directHandler;
    private final boolean directWithoutCascade;
    private final boolean afterAssertions;
    private final MutationPlan.Compiler compiler;
    private final List<MutationPlan.Assertion> beforePayloadAssertions, beforeModelAssertions;
    private final List<MutationPlan.Assertion> afterPayloadAssertions, afterModelAssertions;
    private final List<OrderedAssertion> beforeOrdered, afterOrdered;
    private final boolean recursiveAssertions;
    private final boolean requiresStorageBoundary;
    private final boolean permitsDeferredBoundary;
    private final boolean createsWithoutState;
    private volatile boolean startsUpdates;
    private final List<EmbeddedModelPlan> embedded;
    private final boolean dynamicMembers;
    private final boolean memberDependencies;
    private final boolean elementDependencies;
    private final Map<Class<?>, List<MutationPlan.CompiledHandler>> memberInterceptors;
    private final List<Class<?>> boundReceiverTypes;
    private final EntityMetadata.HandlerMethod unsupportedApply;
    private final List<MutationPlan.UnusableHandler> unusableMemberApplies;

    ModelReducer(
            MutationPlan.HandlerPlan handlers,
            MutationPlan.DirectSingleTargetApply directApply) {
        this(handlers, directApply, List.of(), null);
    }

    ModelReducer(
            MutationPlan.HandlerPlan handlers,
            MutationPlan.DirectSingleTargetApply directApply,
            List<MutationPlan.AssertionField> fields,
            MutationPlan.Compiler compiler) {
        this(handlers, directApply, fields, compiler, List.of(), false);
    }

    ModelReducer(
            MutationPlan.HandlerPlan handlers,
            MutationPlan.DirectSingleTargetApply directApply,
            List<MutationPlan.AssertionField> fields,
            MutationPlan.Compiler compiler, List<EmbeddedModelPlan> embedded, boolean elementDependencies) {
        this.embedded = embedded;
        this.elementDependencies = elementDependencies;
        this.dynamicMembers = embedded.stream().anyMatch(EmbeddedModelPlan::dynamic);
        this.memberDependencies = embedded.stream().anyMatch(EmbeddedModelPlan::lateDependencies);
        Map<Class<?>, List<MutationPlan.CompiledHandler>> memberInterceptors = new LinkedHashMap<>();
        List<MutationPlan.UnusableHandler> unusableMemberApplies = new ArrayList<>();
        for (EmbeddedModelPlan plan : embedded) {
            List<EntityMetadata.HandlerMethod> methods = plan.methods().stream()
                    .filter(method -> method.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY).toList();
            if (!methods.isEmpty()) { memberInterceptors.put(plan.rootType(), compiler.compileHandlers(
                    methods, EmbeddedModelPlan.possibleTypes(plan.rootType())).all()); }
            plan.methods().stream().filter(method -> method.kind() == EntityMetadata.HandlerKind.APPLY)
                    .map(method -> compiler.unusable(method, EmbeddedModelPlan.possibleTypes(plan.rootType())))
                    .filter(Objects::nonNull).forEach(unusableMemberApplies::add);
        }
        this.unusableMemberApplies = List.copyOf(unusableMemberApplies);
        this.memberInterceptors = Map.copyOf(memberInterceptors);
        this.handlers = Objects.requireNonNull(handlers, "handlers");
        this.boundReceiverTypes = handlers.all().stream()
                .<Class<?>>map(handler -> handler.method().receiverModelType())
                .filter(Objects::nonNull).distinct().toList();
        this.unsupportedApply = embedded.stream().anyMatch(EmbeddedModelPlan::writes)
                ? null : MutationPlan.unsupportedApply(handlers.methods());
        this.directApply = directApply;
        this.directHandler = directApply == null ? null : handlers.singleApply();
        this.compiler = compiler;
        this.directWithoutCascade = directApply != null && (compiler == null
                || directHandler.method().targetModelTypes().stream().allMatch(type -> compiler.cascadePlan(type).empty()));
        List<MutationPlan.AssertionField> payloadFields = fields.stream()
                .filter(field -> field.receiverModelType() == null).toList();
        List<MutationPlan.AssertionField> modelFields = fields.stream()
                .filter(field -> field.receiverModelType() != null).toList();
        this.beforePayloadAssertions = MutationPlan.assertions(handlers.payload().beforeAssertions(), payloadFields, false);
        this.beforeModelAssertions = MutationPlan.assertions(handlers.model().beforeAssertions(), modelFields, false);
        this.afterPayloadAssertions = MutationPlan.assertions(handlers.payload().afterAssertions(), payloadFields, true);
        this.afterModelAssertions = MutationPlan.assertions(handlers.model().afterAssertions(), modelFields, true);
        this.beforeOrdered = OrderedAssertion.merge(beforePayloadAssertions, beforeModelAssertions);
        this.afterOrdered = OrderedAssertion.merge(afterPayloadAssertions, afterModelAssertions);
        this.afterAssertions = !embedded.isEmpty() || !afterPayloadAssertions.isEmpty() || !afterModelAssertions.isEmpty();
        this.recursiveAssertions = embedded.stream().anyMatch(EmbeddedModelPlan::requiresStorageBoundary)
                || !fields.isEmpty() || handlers.all().stream().anyMatch(handler ->
                handler.method().kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL
                && handler.method().executable() instanceof Method method && method.getReturnType() != void.class);
        // Nested validation and interceptor replacements can introduce Graph dependencies only at execution time.
        this.requiresStorageBoundary = embedded.stream().anyMatch(EmbeddedModelPlan::requiresStorageBoundary)
                || recursiveAssertions || handlers.all().stream().anyMatch(handler ->
                handler.method().kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                || handler.method().returnsGraphs()
                || handler.method().modelParameters().stream().anyMatch(EntityMetadata.ModelParameter::graphWrapped));
        this.permitsDeferredBoundary = embedded.isEmpty() && !requiresStorageBoundary
                && handlers.all().stream().allMatch(handler -> {
                    var policy = handler.effect().conflict();
                    return !handler.method().collectionApplyResult() && !handler.method().dynamicApplyResult()
                           && (policy == io.fluxzero.common.api.modeling.ModelConflictPolicy.DEFAULT
                               || policy == io.fluxzero.common.api.modeling.ModelConflictPolicy.RETRY);
                });
        // No handler can observe a previous value: every apply is a factory and nothing receives a Model.
        this.createsWithoutState = permitsDeferredBoundary && fields.isEmpty()
                && handlers.all().stream().anyMatch(
                        handler -> handler.method().kind() == EntityMetadata.HandlerKind.APPLY)
                && handlers.all().stream().allMatch(handler -> handler.method().receiverModelType() == null
                        && handler.method().modelParameters().isEmpty()
                        && (handler.method().kind() != EntityMetadata.HandlerKind.APPLY
                            || handler.compatibility().factoryType() != null));
    }

    /** Whether evaluation of this payload cannot depend on a previous value of the Model it creates. */
    boolean createsWithoutState() {
        return createsWithoutState && !startsUpdates;
    }

    boolean empty() {
        return embedded.isEmpty() && handlers.all().isEmpty() && beforePayloadAssertions.isEmpty() && beforeModelAssertions.isEmpty()
               && !afterAssertions;
    }

    List<EntityMetadata.HandlerMethod> handlerMethods() { return handlers.methods(); }

    List<EmbeddedModelPlan> embedded() { return embedded; }

    boolean requiresMemberDependencies() { return memberDependencies; }

    boolean direct() {
        return directWithoutCascade;
    }

    boolean requiresStorageBoundary() {
        return requiresStorageBoundary || startsUpdates;
    }

    /** Remembers that a handler of this payload starts other updates, so that later evaluations read current state. */
    private void startsUpdates() {
        startsUpdates = true;
    }

    boolean requiresCascadeStorageBoundary(DeserializingMessage message, Class<?> modelType, boolean assertOnly) {
        if (compiler == null || directWithoutCascade) { return false; }
        MutationPlan.CascadePlan plan = compiler.cascadePlan(modelType);
        if (plan.empty()) { return false; }
        // Only a single statically resolved apply proves that no later composition can re-enable ancestors.
        boolean ancestors = assertOnly || directHandler == null
                || directHandler.effect().ancestorValidation() != AncestorValidation.DISABLED;
        return plan.matches(message, ancestors);
    }

    boolean permitsDeferredBoundary() {
        return permitsDeferredBoundary && !startsUpdates;
    }

    List<EntityMetadata.HandlerMethod> methods() {
        return embedded.isEmpty() ? handlers.methods() : java.util.stream.Stream.concat(handlers.methods().stream(),
                embedded.stream().flatMap(plan -> plan.methods().stream())).toList();
    }

    Object intercept(
            DeserializingMessage message,
            CommitAttempt context,
            InterceptionPhase phase, DependencyLoader loader, Runnable assertCurrent, boolean previouslyAsserted) {
        HandlerInvoker applicable = null;
        List<MutationPlan.CompiledHandler> interceptors = switch (phase) {
            case PAYLOAD -> handlers.payload().interceptors();
            case MODEL -> handlers.model().interceptors();
            case NONE -> List.of();
        };
        for (int i = 0; i < interceptors.size(); i++) {
            HandlerInvoker candidate = invoker(
                    interceptors.get(i), message, context);
            if (candidate == null) {
                continue;
            }
            if (applicable != null) {
                throw new IllegalStateException(
                        "Multiple %s @InterceptApply methods were selected for %s: %s and %s"
                                .formatted(
                                        phase.name().toLowerCase(),
                                        message.getPayloadClass().getName(),
                                        applicable.getMethod().toGenericString(),
                                        candidate.getMethod().toGenericString()));
            }
            applicable = candidate;
        }
        if (applicable == null && phase == InterceptionPhase.MODEL && (!memberInterceptors.isEmpty() || dynamicMembers)) {
            for (EmbeddedModelPlan plan : embedded) {
                if (ModelPipeline.ExplicitModelTarget.excludes(message, plan.rootType())) { continue; }
                Entity<?> root = context.resolve(plan.rootType(), null);
                if (root == null || root.isEmpty() || !concerns(plan, root)) { continue; }
                HandlerInvoker candidate = memberInterceptor(root, message,
                        memberInterceptors.getOrDefault(plan.rootType(), List.of()), plan.lateDependencies(), context, loader, 0);
                if (candidate != null) {
                    if (applicable != null) {
                        throw new IllegalStateException("Multiple Model owners selected @Member @InterceptApply methods for "
                                                        + message.getPayloadClass().getName());
                    }
                    applicable = candidate;
                }
            }
        }
        if (applicable == null) {
            return NO_INTERCEPTION;
        }
        HandlerInvoker selected = applicable;
        boolean checked = previouslyAsserted;
        if (assertCurrent != null && compiler != null && compiler.assertCurrent(selected.getMethodAnnotation())) {
            assertCurrent.run();
            checked = true;
        }
        Object output = message.apply(ignored -> CommitAttempt.withGraphReads(context, selected::invoke));
        InterceptApply annotation = selected.getMethodAnnotation();
        return new Interception(output, checked, annotation != null && annotation.input().retained()
                ? new RetainedInput(selected.getMethod(), annotation.input().resolve(), -1, null) : null);
    }

    /** Whether this is the plan for the members of the stored type, instead of for another type of the same Model. */
    private boolean concerns(EmbeddedModelPlan plan, Entity<?> root) {
        if (embedded.size() == 1 || root.isEmpty()) { return true; }
        Object value = root.get();
        return plan.rootType().isInstance(value) && embedded.stream().noneMatch(other -> other != plan
                && plan.rootType().isAssignableFrom(other.rootType()) && other.rootType().isInstance(value));
    }

    private HandlerInvoker memberInterceptor(Entity<?> owner, DeserializingMessage message,
                                              List<MutationPlan.CompiledHandler> interceptors, boolean dynamic,
                                              CommitAttempt context, DependencyLoader loader, int depth) {
        if (depth >= 256) { throw new IllegalStateException("Model member nesting exceeds 256 levels"); }
        for (Entity<?> member : owner.possibleTargets(message.getPayload())) {
            var memberMessage = new EmbeddedModelPlan.MemberMessage(message, member);
            List<MutationPlan.CompiledHandler> candidates = !dynamic ? interceptors : compiler.memberInterceptors(member.type());
            CommitAttempt loaded = dynamic && !candidates.isEmpty()
                    ? memberContext(member, memberMessage, context, EntityMetadata.HandlerKind.INTERCEPT_APPLY, loader, null)
                    : context;
            loaded.attachTo(memberMessage);
            for (MutationPlan.CompiledHandler interceptor : candidates) {
                if (!interceptor.method().executable().getDeclaringClass().isAssignableFrom(member.type())) { continue; }
                HandlerInvoker invoker = interceptor.matcher().getInvokerOrNull(member.get(), memberMessage);
                if (invoker != null) {
                    return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                        @Override public Object invoke(java.util.function.BiFunction<Object, Object, Object> combiner) {
                            return memberMessage.apply(ignored -> CommitAttempt.withGraphReads(loaded, invoker::invoke));
                        }
                    };
                }
            }
            if (member.isPresent()) {
                HandlerInvoker nested = memberInterceptor(member, message, interceptors, dynamic, context, loader, depth + 1);
                if (nested != null) { return nested; }
            }
        }
        return null;
    }

    boolean intercepted(Object result) {
        return result != NO_INTERCEPTION;
    }

    Object interceptionOutput(Object result) {
        return ((Interception) result).output();
    }

    private record Interception(Object output, boolean asserted, RetainedInput retainedInput) {}

    /**
     * The input of an interceptor that asked to retain it. {@code slot} is the step reserved for its publication,
     * ahead of its replacements; {@code anchors} limits the Models it is published against when they are already known.
     */
    private record RetainedInput(Executable interceptor, InterceptedInput option, int slot, List<String> anchors) {
        private static RetainedInput of(CommitAttempt.Step step) {
            if (step.changes().isEmpty() || step.changes().getFirst().handler() == null) { return null; }
            Executable handler = step.changes().getFirst().handler();
            InterceptApply annotation = handler.getAnnotation(InterceptApply.class);
            return annotation == null || !annotation.input().retained() ? null
                    : new RetainedInput(handler, annotation.input().resolve(), -1,
                            step.changes().stream().map(Change::modelId).toList());
        }

        /** Reserves the next step, so the input precedes its replacements without moving any later step. */
        private RetainedInput reserve(DeserializingMessage input, List<CommitAttempt.Step> steps) {
            steps.add(new CommitAttempt.Step(input, List.of()));
            return new RetainedInput(interceptor, option, steps.size() - 1, anchors);
        }

        /** Whether the given outputs replace the input; the input itself may not be among them. */
        private boolean replaces(DeserializingMessage source, List<?> outputs) {
            for (Object output : outputs) {
                if (output != null && source.getPayloadClass().equals(output instanceof HasMessage message
                        ? message.toMessage().getPayloadClass() : output.getClass())) {
                    throw new IllegalStateException(
                            "@InterceptApply(input = %s) %s returned its input or another %s. It publishes its input itself, so it must return the updates that replace the input, or nothing."
                                    .formatted(option, interceptor.toGenericString(),
                                               source.getPayloadClass().getSimpleName()));
                }
            }
            return !outputs.isEmpty();
        }

        /**
         * Publishes the input in its reserved step, against the state that every Model its replacements changed had
         * before them. Without an effective replacement the reserved step stays empty and nothing is published.
         */
        private void publish(DeserializingMessage input, List<CommitAttempt.Step> steps) {
            Map<String, Change> first = new LinkedHashMap<>();
            for (CommitAttempt.Step step : steps.subList(slot + 1, steps.size())) {
                for (Change change : step.changes()) {
                    if (change.active() && !change.deadlineOnly()
                        && (anchors == null || anchors.contains(change.modelId()))) {
                        first.putIfAbsent(change.modelId(), change);
                    }
                }
            }
            if (first.isEmpty()) { return; }
            steps.set(slot, new CommitAttempt.Step(input, first.values().stream().map(change -> Change.applied(
                    change.modelId(), change.modelType(), change.beforeSequenceNumber(),
                    change.before(), change.before(), interceptor, null, false,
                    new MutationPlan.EffectOverrides(EventPublication.ALWAYS, EventPublicationStrategy.PUBLISH_ONLY,
                            change.conflictPolicy(),
                            GraphProjectionCompletion.DEFAULT, AncestorValidation.DEFAULT))).toList()));
        }
    }

    List<Change> apply(
            DeserializingMessage message,
            CommitAttempt beginState,
            boolean applyHandlers,
            boolean assertions) {
        return apply(message, beginState, applyHandlers, assertions, null, null);
    }

    private List<Change> apply(
            DeserializingMessage message,
            CommitAttempt beginState,
            boolean applyHandlers,
            boolean assertions,
            Set<String> applyReads,
            DependencyLoader assertionLoader) {
        return apply(message, beginState, applyHandlers, assertions, applyReads, assertionLoader, false, null);
    }

    private List<Change> apply(DeserializingMessage message, CommitAttempt beginState, boolean applyHandlers,
                               boolean assertions, Set<String> applyReads, DependencyLoader assertionLoader,
                               boolean currentAsserted, SubstepRules rules) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(beginState, "beginState");
        if (directApply != null && applyHandlers) {
            MutationPlan.CompiledHandler compiledHandler = directHandler;
            EntityMetadata.HandlerMethod handler = compiledHandler.method();
            Object receiver = directApply.receiver()
                    ? invocationTarget(handler, message, beginState) : null;
            if (receiver == MissingTarget.INSTANCE) {
                if (assertions) {
                    IncompatibleApply mismatch = incompatibleState(compiledHandler, message, beginState);
                    if (mismatch != null) { mismatch.reject(); }
                }
                return List.of();
            }
            Set<String> previousReads = beginState.collectReads(applyReads);
            ApplyReads reads = newReads();
            Object result;
            try {
                result = message.apply(ignored -> CommitAttempt.withGraphReads(beginState,
                        () -> ApplyReads.note(reads, beginState.graphReadOwner(),
                                () -> ModelApplyPublicationGuard.run(handler.executable(),
                                        () -> directApply.invoker().invoke(receiver, (Object) message.getPayload())))));
            } finally {
                beginState.collectReads(previousReads);
            }
            IncompatibleApply mismatch = factoryConflict(compiledHandler, beginState, result);
            if (mismatch != null) {
                if (assertions) { mismatch.reject(); }
                return List.of();
            }
            return finishApply(
                    message, beginState,
                    List.of(withOutcome(directTransition(
                            compiledHandler, result, 0, beginState), reads, message, beginState)),
                    assertions && !currentAsserted, assertionLoader, rules);
        }
        beginState.attachTo(message);
        try {
            // Keep the unused loader out of the ordinary path's captured arguments.
            return assertionLoader == null ? message.apply(ignored -> applyInContext(
                    message, beginState, applyHandlers, assertions, applyReads, null, currentAsserted, rules))
                    : message.apply(ignored -> applyInContext(
                    message, beginState, applyHandlers, assertions, applyReads, assertionLoader, currentAsserted, rules));
        } finally {
            beginState.attachTo(message);
        }
    }

    private List<Change> applyInContext(
            DeserializingMessage message,
            CommitAttempt beginState,
            boolean applyHandlers,
            boolean assertions,
            Set<String> applyReads,
            DependencyLoader assertionLoader, boolean currentAsserted, SubstepRules rules) {
        if (assertions && !currentAsserted) {
            assertAll(beforeOrdered, message, beginState, false, assertionLoader, rules == null ? null : rules.cascades());
            assertEmbedded(message, beginState, false, assertionLoader);
        }
        if (!applyHandlers) {
            return List.of();
        }
        // Without assertions this evaluates an update that was accepted before, which is never refused afterwards.
        if (assertions && unsupportedApply != null) {
            throw new IllegalStateException(
                    ("Invalid @Apply method %s: this return type is not supported for @Model targets. Return a "
                     + "model, a Graph changed with update() or delete(), or a Collection of these.")
                            .formatted(unsupportedApply.executable().toGenericString()));
        }

        List<IncompatibleApply> mismatches = new ArrayList<>();
        Map<String, AppliedValue> payloadValues = applyPhase(
                handlers.payload().applies(), message, beginState, null, applyReads, mismatches);
        if (!embedded.isEmpty()) {
            Map<String, AppliedValue> embeddedValues = applyEmbedded(message,
                    payloadValues == null ? beginState : withValues(beginState, payloadValues), beginState, applyReads,
                    assertionLoader);
            payloadValues = compose(payloadValues, embeddedValues);
        }
        Map<String, MutationPlan.ElementPlan> elements = compiler != null && payloadValues != null
                ? elementPlans(payloadValues, message) : Map.of();
        boolean elementRules = !elements.isEmpty() && assertions && !WithoutRules.appliesTo(message);
        if (!elements.isEmpty()) {
            if (elementRules) {
                assertElements(elements, modelId -> value(resultTarget(beginState, modelId)),
                               message, beginState, false, assertionLoader);
            }
            payloadValues = applyElements(elements, payloadValues, message, beginState, applyReads, assertionLoader);
        }
        Map<String, AppliedValue> modelValues = null;
        if (!handlers.model().applies().isEmpty()) {
            CommitAttempt modelState = payloadValues == null
                    ? beginState : withValues(beginState, payloadValues);
            modelValues = applyPhase(
                    handlers.model().applies(), message, modelState, payloadValues, applyReads, mismatches);
        }
        if (assertions) {
            for (IncompatibleApply mismatch : mismatches) {
                if ((payloadValues == null || !payloadValues.containsKey(mismatch.modelId()))
                    && (modelValues == null || !modelValues.containsKey(mismatch.modelId()))) {
                    mismatch.reject();
                }
            }
        }
        if (payloadValues == null && modelValues == null) {
            beginState.validateAliasResults(List.of());
            return List.of();
        }
        Map<String, AppliedValue> finalValues;
        if (payloadValues == null) {
            finalValues = modelValues;
        } else if (modelValues == null) {
            finalValues = payloadValues;
        } else {
            LinkedHashMap<String, AppliedValue> composed =
                    new LinkedHashMap<>(payloadValues);
            modelValues.forEach((modelId, value) ->
                    composed.merge(modelId, value, AppliedValue::then));
            finalValues = composed;
        }
        List<Change> transitions = finalValues.values().stream()
                .map(value -> withOutcome(transition(value, value.handler() == null
                        ? beginState.entity(value.modelId())
                        : resultTarget(value.handler().method(), beginState, value.modelId())),
                        value.reads(), message, beginState))
                .toList();
        return finishApply(message, beginState, transitions, assertions && !currentAsserted, assertionLoader, rules,
                           elementRules ? elements : Map.of());
    }

    /** Selects the results whose own Model methods the plan could not bind to a payload identity. */
    private Map<String, MutationPlan.ElementPlan> elementPlans(
            Map<String, AppliedValue> values, DeserializingMessage message) {
        Map<String, MutationPlan.ElementPlan> result = null;
        for (AppliedValue applied : values.values()) {
            if (applied.handler() == null) { continue; }
            // A Model deleted through its Graph keeps the rules it declares for this update.
            Class<?> type = applied.value() == null ? applied.modelType() : applied.value().getClass();
            if (boundReceiverTypes.stream().anyMatch(bound -> EntityMetadata.compatibleTypes(bound, type))) {
                continue;
            }
            MutationPlan.ElementPlan plan = compiler.elementPlan(type, message.getPayloadClass());
            if (plan.empty()) {
                continue;
            }
            if (result == null) {
                result = new LinkedHashMap<>();
            }
            if (!ModelPipeline.ExplicitModelTarget.excludes(message, type)) {
                result.put(applied.modelId(), plan);
            }
        }
        return result == null ? Map.of() : result;
    }

    private Map<String, AppliedValue> applyElements(
            Map<String, MutationPlan.ElementPlan> elements, Map<String, AppliedValue> values,
            DeserializingMessage message, CommitAttempt beginState, Set<String> applyReads, DependencyLoader loader) {
        if (elements.values().stream().allMatch(plan -> plan.applies().isEmpty())) {
            return values;
        }
        LinkedHashMap<String, AppliedValue> result = new LinkedHashMap<>(values);
        elements.forEach((modelId, plan) -> {
            for (MutationPlan.CompiledHandler handler : plan.applies()) {
                AppliedValue current = result.get(modelId);
                if (current.value() == null) {
                    break;
                }
                CommitAttempt context = withValues(beginState, result);
                if (!handler.method().modelParameters().isEmpty()) {
                    // Reconstruction binds such an apply through its own replay plan; history stays readable.
                    if (Entity.isLoading()) {
                        continue;
                    }
                    context = loader.load(message, new MutationPlan.AssertionScope(message, null),
                                          EntityMetadata.modelParameters(handler.method().executable()), context)
                            .withAliasSelections(context);
                }
                Set<String> previous = context.collectReads(applyReads);
                Object value;
                try {
                    context.attachTo(message);
                    HandlerInvoker invoker = handler.matcher().getInvokerOrNull(current.value(), message);
                    if (invoker == null) {
                        continue;
                    }
                    value = CommitAttempt.withGraphReads(context, () -> ModelApplyPublicationGuard.run(
                            invoker.getMethod(), invoker::invoke));
                } finally {
                    context.collectReads(previous);
                    beginState.attachTo(message);
                }
                if (value != null && !modelId.equals(resultModelId(handler.method(), current.modelType(), value))) {
                    throw new IllegalStateException(
                            "Apply %s returned a different Model than '%s'"
                                    .formatted(handler.method().executable().toGenericString(), modelId));
                }
                // The originating apply stays the write's handler: it decides how the target was resolved.
                result.put(modelId, new AppliedValue(modelId, current.modelType(), value, current.handler(),
                                                     current.effect().then(handler.effect()), null));
            }
        });
        return result;
    }

    void assertElements(
            Map<String, MutationPlan.ElementPlan> elements, java.util.function.Function<String, Object> values,
            DeserializingMessage message, CommitAttempt context, boolean after, DependencyLoader assertionLoader) {
        if (elements.isEmpty()) {
            return;
        }
        try {
            CommitAttempt.withGraphReads(context, () -> {
                MutationPlan.AssertionScope scope = new MutationPlan.AssertionScope(message, null);
                elements.forEach((modelId, plan) -> {
                    Object value = values.apply(modelId);
                    if (value != null && !(after ? plan.assertions().after() : plan.assertions().before()).isEmpty()) {
                        assertTypedResult(value, plan.assertions(), message, context, after, new IdentityHashMap<>(), 0,
                                          assertionLoader, scope);
                    }
                });
                return null;
            });
        } finally {
            context.attachTo(message);
        }
    }

    private static Map<String, AppliedValue> compose(Map<String, AppliedValue> first, Map<String, AppliedValue> second) {
        if (first == null) { return second; }
        if (second == null) { return first; }
        Map<String, AppliedValue> result = new LinkedHashMap<>(first);
        second.forEach((id, value) -> result.merge(id, value, AppliedValue::then));
        return result;
    }

    private Map<String, AppliedValue> applyEmbedded(DeserializingMessage message, CommitAttempt context, CommitAttempt before,
                                                   Set<String> applyReads, DependencyLoader loader) {
        if (embedded.isEmpty()) { return null; }
        unusableMemberApplies.forEach(method -> method.canHandle(message));
        Map<String, AppliedValue> result = new LinkedHashMap<>();
        Set<String> previous = context.collectReads(applyReads);
        try {
            return CommitAttempt.withGraphReads(context, () -> {
                for (EmbeddedModelPlan plan : embedded) {
                    if (!plan.writes() || ModelPipeline.ExplicitModelTarget.excludes(message, plan.rootType())) {
                        continue;
                    }
                    Entity<?> root = context.resolve(plan.rootType(), null);
                    if (root == null || !concerns(plan, root)) { continue; }
                    if (root.isEmpty()) {
                        Entity<?> original = before.entity(root.id().toString());
                        if (original != null && original.isPresent()) { continue; } // Payload deleted the root.
                        if (!Entity.isLoading()) { throw ModelErrors.notFound(); }
                        continue;
                    }
                    List<HandlerInvoker> invoked = new ArrayList<>();
                    List<IncompatibleApply> mismatches = new ArrayList<>();
                    ApplyReads reads = newReads();
                    boolean automatic = plan.dynamic() && message.getContext(ModelPipeline.AutomaticExecution.class).isPresent();
                    ImmutableEntity<?> after = ApplyReads.note(reads, context.graphReadOwner(), () -> !plan.lateDependencies()
                            ? ((ImmutableEntity<?>) root).applyMembers(message, invoked::add)
                            : ((ImmutableEntity<?>) root).applyMembers(message, invoker -> {
                        if (automatic && io.fluxzero.common.reflection.ReflectionUtils
                                .getAnnotation(invoker.getMethod(), Apply.class)
                                .map(apply -> apply.automaticHandling() == AutomaticModelHandling.DISABLED).orElse(false)) {
                            throw new IllegalStateException("Embedded @Apply requires explicit handling: " + invoker.getMethod());
                        }
                        invoked.add(invoker);
                    },
                            (member, operation) -> {
                                CommitAttempt loaded = memberContext(member, message, context,
                                        EntityMetadata.HandlerKind.APPLY, loader, mismatches);
                                Set<String> prior = loaded.collectReads(applyReads);
                                try {
                                    loaded.attachTo(message);
                                    return CommitAttempt.withGraphReads(loaded, operation);
                                } finally {
                                    loaded.collectReads(prior);
                                    context.attachTo(message);
                                }
                            }));
                    if (invoked.isEmpty()) {
                        if (!Entity.isLoading()) { mismatches.forEach(IncompatibleApply::reject); }
                        continue;
                    }
                    MutationPlan.EffectOverrides effects = MutationPlan.EffectOverrides.of(null);
                    boolean repeatable = true;
                    for (HandlerInvoker invoker : invoked) {
                        effects = effects.then(MutationPlan.EffectOverrides.of(invoker.getMethod()));
                        repeatable &= compiler.repeatableMember(
                                invoker.getMethod(), message.getPayloadClass(), plan.rootType());
                    }
                    result.put(root.id().toString(), new AppliedValue(root.id().toString(), root.type(),
                            after.get(), null, effects, repeatable ? reads : null));
                }
                return result.isEmpty() ? null : result;
            });
        } finally { context.collectReads(previous); }
    }

    private CommitAttempt memberContext(Entity<?> member, DeserializingMessage message, CommitAttempt context,
                                         EntityMetadata.HandlerKind kind, DependencyLoader loader,
                                         List<IncompatibleApply> mismatches) {
        CommitAttempt result = context;
        MutationPlan.AssertionScope scope = new MutationPlan.AssertionScope(message, null);
        if (member.isPresent()) {
            scope = new MutationPlan.AssertionScope(message.withPayload(member.get()), scope);
        }
        for (EntityMetadata.HandlerMethod method : EntityMetadata.of(member.type()).handlerMethods()) {
            if (method.kind() != kind || method.modelParameters().isEmpty()
                || !compiler.selectsMember(method, new EmbeddedModelPlan.MemberMessage(message, member))) { continue; }
            if (loader == null) {
                throw new IllegalStateException("No dependency loader for embedded handler " + method.executable());
            }
            ApplyReads.noteOther();
            result = loader.load(message, scope, EntityMetadata.modelParameters(method.executable()), result)
                    .withAliasSelections(context);
            if (mismatches != null) {
                MutationPlan.ApplyCompatibility compatibility = MutationPlan.ApplyCompatibility.of(method);
                Entity<?> missing = missingModel(compatibility, result);
                if (missing != null) {
                    mismatches.add(new IncompatibleApply(missing.id().toString(), false, compatibility.check()));
                }
            }
        }
        return result;
    }

    private Map<String, AppliedValue> applyPhase(
            List<MutationPlan.CompiledHandler> applies,
            DeserializingMessage message,
            CommitAttempt context,
            Map<String, AppliedValue> previousPhase,
            Set<String> applyReads,
            List<IncompatibleApply> mismatches) {
        Set<String> previous = context.collectReads(applyReads);
        try {
            return CommitAttempt.withGraphReads(context, () -> applyPhase(applies, message, context, previousPhase, mismatches));
        } finally {
            context.collectReads(previous);
        }
    }

    private Map<String, AppliedValue> applyPhase(
            List<MutationPlan.CompiledHandler> applies,
            DeserializingMessage message,
            CommitAttempt context,
            Map<String, AppliedValue> previousPhase,
            List<IncompatibleApply> mismatches) {
        LinkedHashMap<String, AppliedValue> results = null;
        for (MutationPlan.CompiledHandler compiledHandler : applies) {
            EntityMetadata.HandlerMethod handler = compiledHandler.method();
            if (!handler.hasApplyResult()) {
                continue;
            }
            if (skipIndependentModelWriter(handler, context, previousPhase)) {
                continue;
            }
            // An indirect parameter is selected through the loaded context roots. Reparenting a
            // root can change that selection even when the selected ancestor itself did not change.
            // Include these roots before matching so a currently missing ancestor is protected too.
            for (EntityMetadata.ModelParameter parameter : handler.modelParameters()) {
                if (context.references(parameter) == null) {
                    context.entities();
                    context.recordAncestorReads(true);
                    break;
                }
            }
            HandlerInvoker invoker = invoker(
                    compiledHandler, message, context);
            if (invoker == null) {
                IncompatibleApply mismatch = incompatibleState(compiledHandler, message, context);
                if (mismatch != null) { mismatches.add(mismatch); }
                continue;
            }
            ApplyReads reads = newReads();
            Object result = ApplyReads.note(reads, context.graphReadOwner(),
                    () -> ModelApplyPublicationGuard.run(invoker.getMethod(), invoker::invoke));
            IncompatibleApply mismatch = factoryConflict(compiledHandler, context, result);
            if (mismatch != null) {
                mismatches.add(mismatch);
                continue;
            }
            List<?> values = MutationPlan.applyResults(handler, result);
            Set<GraphMutation> graphChanges = null;
            for (int resultIndex = 0; resultIndex < values.size(); resultIndex++) {
                if (values.get(resultIndex) instanceof Graph<?> graph) {
                    if (graphChanges == null) {
                        graphChanges = Collections.newSetFromMap(new IdentityHashMap<>());
                    }
                    for (GraphMutation returned : MutationPlan.applyResults(handler, graph, resultIndex)) {
                        for (GraphMutation change : returned.remaining(graphChanges).toList()) {
                            results = addApplyResult(results, graphResult(compiledHandler, change, context, reads));
                        }
                    }
                    continue;
                }
                results = addApplyResult(
                        results, applyResult(compiledHandler, values.get(resultIndex), resultIndex, context, reads));
            }
        }
        return results;
    }

    private static IncompatibleApply incompatibleState(MutationPlan.CompiledHandler compiled,
                                                      DeserializingMessage message, CommitAttempt context) {
        EntityMetadata.HandlerMethod handler = compiled.method();
        ModelPipeline.ExplicitModelTarget explicit = ModelPipeline.ExplicitModelTarget.of(message);
        if (explicit != null && isForOtherType(handler, explicit.modelType())) {
            return compiled.compatibilityMatcher().canHandle(message)
                    ? new IncompatibleApply(explicit.modelId(), true, true, explicit.modelType()) : null;
        }
        if (explicit != null && !MutationPlan.acceptsExplicitTarget(handler, explicit.modelType())) { return null; }
        MutationPlan.ApplyCompatibility compatibility = compiled.compatibility();
        Entity<?> incompatible = handler.receiverModelType() == null ? null
                : unsuitable(context.resolve(handler.receiverModelType(), null), handler.receiverModelType());
        for (EntityMetadata.ModelParameter parameter : handler.modelParameters()) {
            if (incompatible != null) { break; }
            if (parameter.collectionWrapped()) { continue; }
            Entity<?> target = unsuitable(
                    context.resolve(parameter.modelType(), parameter.associationProperty()), parameter.modelType());
            if (target != null && (target.isPresent() || compatibility.required().contains(parameter))) { incompatible = target; }
        }
        if (incompatible == null || !compiled.compatibilityMatcher().canHandle(message)) {
            return null;
        }
        return incompatible.isEmpty() ? new IncompatibleApply(incompatible.id().toString(), false, compatibility.check())
                : new IncompatibleApply(incompatible.id().toString(), true, true, incompatible.get().getClass());
    }

    /** Returns the Model if it does not exist, or has another type than this one. */
    private static Entity<?> unsuitable(Entity<?> target, Class<?> type) {
        return target == null || type.isInstance(target.get()) ? null : target;
    }

    /** Whether the apply gets or returns only other types of this Model than the given one, such as another record. */
    private static boolean isForOtherType(EntityMetadata.HandlerMethod apply, Class<?> modelType) {
        Class<?> widest = EntityMetadata.widestModelType(modelType);
        Stream<Class<?>> inputs = Stream.concat(Stream.ofNullable(apply.receiverModelType()),
                                                apply.modelParameters().stream().map(EntityMetadata.ModelParameter::modelType));
        return Stream.of(inputs, apply.targetModelTypes().stream()).anyMatch(types -> {
            List<Class<?>> sameModel = types.<Class<?>>map(type -> type)
                    .filter(type -> EntityMetadata.widestModelType(type) == widest).toList();
            return !sameModel.isEmpty() && sameModel.stream().noneMatch(type -> EntityMetadata.compatibleTypes(type, modelType));
        });
    }

    /** Returns the first Model that an apply needs and that does not exist. */
    private static Entity<?> missingModel(MutationPlan.ApplyCompatibility compatibility, CommitAttempt context) {
        for (EntityMetadata.ModelParameter parameter : compatibility.required()) {
            Entity<?> target = context.resolve(parameter.modelType(), parameter.associationProperty());
            if (target != null && target.isEmpty()) { return target; }
        }
        return null;
    }

    private static IncompatibleApply factoryConflict(MutationPlan.CompiledHandler handler,
                                                     CommitAttempt context, Object result) {
        Class<?> type = handler.compatibility().factoryType();
        // Null is an explicit deletion, not a creation. Persisted events keep their replay logic;
        // compatibility protects new decisions, not already accepted historical transitions.
        if (type == null || result == null || Entity.isLoading()) {
            return null;
        }
        Entity<?> target = context.resolve(type, null);
        return target != null && target.isPresent()
                ? new IncompatibleApply(target.id().toString(), true, handler.compatibility().check()) : null;
    }

    /** An apply that did not fit the stored state. {@code otherType} is set if that is of a type without the apply. */
    private record IncompatibleApply(String modelId, boolean exists, boolean check, Class<?> otherType) {
        IncompatibleApply(String modelId, boolean exists, boolean check) { this(modelId, exists, check, null); }

        void reject() {
            if (otherType != null) { throw ModelErrors.idUsedByOtherModel(modelId, otherType.getSimpleName()); }
            if (check && getBooleanProperty("fluxzero.assert.apply-compatibility", true)) {
                throw mapProperty("fluxzero.assert.apply-compatibility.exception." + (exists ? "already-exists" : "not-found"),
                                  message -> exists ? new IllegalCommandException(message)
                                          : ModelErrors.notFound(message),
                                  () -> exists ? Entity.ALREADY_EXISTS_EXCEPTION : ModelErrors.notFound());
            }
        }
    }

    private static boolean skipIndependentModelWriter(
            EntityMetadata.HandlerMethod handler,
            CommitAttempt context,
            Map<String, AppliedValue> previousPhase) {
        if (previousPhase == null
            || !handler.modelHandler()
            || handler.receiverModelType() != null
            || !handler.modelParameters().isEmpty()
            || handler.collectionApplyResult()
            || handler.dynamicApplyResult()
            || handler.targetModelTypes().size() != 1) {
            return false;
        }
        Class<?> targetType = handler.targetModelTypes().getFirst();
        return previousPhase.values().stream().anyMatch(previous ->
                EntityMetadata.compatibleTypes(targetType, previous.modelType())
                && context.mayWrite(
                        previous.modelId(), targetType, handler));
    }

    private static Object value(Entity<?> entity) { return entity == null ? null : entity.get(); }

    private static CommitAttempt withValues(
            CommitAttempt context,
            Map<String, AppliedValue> values) {
        if (values.isEmpty()) {
            return context;
        }
        LinkedHashMap<String, Object> staged = new LinkedHashMap<>(values.size());
        values.forEach((modelId, value) -> staged.put(modelId, value.value()));
        return context.withValues(staged);
    }

    private List<Change> finishApply(
            DeserializingMessage message, CommitAttempt beginState, List<Change> transitions,
            boolean assertions, DependencyLoader assertionLoader, SubstepRules rules) {
        return finishApply(message, beginState, transitions, assertions, assertionLoader, rules, Map.of());
    }

    private List<Change> finishApply(
            DeserializingMessage message, CommitAttempt beginState, List<Change> transitions,
            boolean assertions, DependencyLoader assertionLoader, SubstepRules rules,
            Map<String, MutationPlan.ElementPlan> elements) {
        beginState.validateAliasResults(transitions);
        boolean planned = assertions && afterAssertions;
        if (!elements.isEmpty() && elements.values().stream().allMatch(plan -> plan.assertions().after().isEmpty())) {
            elements = Map.of();
        }
        if (planned || !elements.isEmpty()) {
            if (rules != null) {
                rules.attempt().retainAfterAssertion(
                        new DeferredAssertion(rules.step(), message, this, planned, elements));
                return transitions;
            }
            Map<String, Entity<?>> revisions = new LinkedHashMap<>();
            transitions.forEach(change -> revisions.put(
                    change.modelId(), CommitAttempt.revised(beginState.visible(change.modelId()), change)));
            CommitAttempt resultingState = beginState.withEntities(revisions);
            if (planned) {
                assertAfterHandler(message, resultingState, assertionLoader, null);
            }
            assertElements(elements, id -> value(revisions.get(id)), message, resultingState, true, assertionLoader);
        }
        return transitions;
    }

    /** Runs this update's after-handler rules, with the given cascading rules ordered among them. */
    private void assertAfterHandler(DeserializingMessage message, CommitAttempt context, DependencyLoader loader,
                                    CascadeQueue cascades) {
        assertAll(afterOrdered, message, context, true, loader, cascades);
        assertEmbedded(message, context, true, loader);
    }

    private void assertEmbedded(DeserializingMessage message, CommitAttempt context,
                                boolean after, DependencyLoader loader) {
        if (embedded.isEmpty()) { return; }
        CommitAttempt.withGraphReads(context, () -> {
            IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
            for (EmbeddedModelPlan plan : embedded) {
                Entity<?> root = context.resolve(plan.rootType(), null);
                if (root != null && root.isPresent() && concerns(plan, root)) {
                    assertMembers(root, message, context, after, loader, visited, 0);
                }
            }
            return null;
        });
    }

    private void assertMembers(Entity<?> owner, DeserializingMessage message, CommitAttempt context,
                               boolean after, DependencyLoader loader, IdentityHashMap<Object, Boolean> visited, int depth) {
        if (depth >= 256) { throw new IllegalStateException("Model member nesting exceeds 256 levels"); }
        for (Entity<?> member : owner.possibleTargets(message.getPayload())) {
            var memberMessage = new EmbeddedModelPlan.MemberMessage(message, member);
            memberMessage.apply(ignored -> {
                for (MutationPlan.Assertion assertion : after ? afterPayloadAssertions : beforePayloadAssertions) {
                    if (assertion.handler() == null) { continue; }
                    // Ordinary payload assertions have already run. Only resolve checks that need this member context.
                    if (assertion.handler().matcher().getInvokerOrNull(message.getPayload(), message) != null) { continue; }
                    HandlerInvoker invoker = assertion.handler().matcher().getInvokerOrNull(message.getPayload(), memberMessage);
                    if (invoker != null) {
                        Object result = invoker.invoke();
                        assertResult(result, memberMessage, context, after, visited, 0, loader,
                                new MutationPlan.AssertionScope(message, null));
                    }
                }
                var scope = new MutationPlan.AssertionScope(message, null);
                if (member.isEmpty()) {
                    assertTypedResult(null, member.type(), memberMessage, context, after, visited, 0, loader, scope);
                } else {
                    assertResult(member.get(), memberMessage, context, after, visited, 0, loader, scope);
                }
                return null;
            });
            if (member.isPresent()) { assertMembers(member, message, context, after, loader, visited, depth + 1); }
        }
    }

    /** One ordinary assertion with the group whose visited identities it shares. */
    private record OrderedAssertion(MutationPlan.Assertion assertion, boolean model) {
        /**
         * Orders both groups by priority. At equal priority payload assertions keep preceding Model assertions and
         * each group keeps its own order, so plans without cross-group priorities run exactly as two passes did.
         */
        static List<OrderedAssertion> merge(List<MutationPlan.Assertion> payload, List<MutationPlan.Assertion> model) {
            List<OrderedAssertion> result = new ArrayList<>(payload.size() + model.size());
            payload.forEach(assertion -> result.add(new OrderedAssertion(assertion, false)));
            model.forEach(assertion -> result.add(new OrderedAssertion(assertion, true)));
            result.sort(java.util.Comparator.comparingInt(
                    (OrderedAssertion ordered) -> ordered.assertion().priority()).reversed());
            return List.copyOf(result);
        }
    }

    private void assertAll(
            List<OrderedAssertion> assertions,
            DeserializingMessage message,
            CommitAttempt context,
            boolean after,
            DependencyLoader assertionLoader, CascadeQueue cascades) {
        if (!assertions.isEmpty()) {
            CommitAttempt.withGraphReads(context, () -> {
                assertAllInContext(assertions, message, context, after, assertionLoader, cascades);
                return null;
            });
        }
        if (cascades != null) { cascades.runAll(); }
    }

    /** The priority of the first ordinary immediate rule; every cascading rule precedes an update without one. */
    private int firstImmediatePriority(boolean currentAsserted) {
        return currentAsserted || beforeOrdered.isEmpty()
                ? Integer.MIN_VALUE : beforeOrdered.getFirst().assertion().priority();
    }

    private boolean applies() {
        return !handlers.payload().applies().isEmpty() || !handlers.model().applies().isEmpty()
               || embedded.stream().anyMatch(EmbeddedModelPlan::writes);
    }

    private void assertAllInContext(
            List<OrderedAssertion> assertions, DeserializingMessage message, CommitAttempt context,
            boolean after, DependencyLoader assertionLoader, CascadeQueue cascades) {
        // Each object identity is visited once per group, as when the groups ran as separate passes.
        IdentityHashMap<Object, Boolean> payloadVisited = null, modelVisited = null;
        for (int i = 0; i < assertions.size(); i++) {
            boolean model = assertions.get(i).model();
            MutationPlan.Assertion assertion = assertions.get(i).assertion();
            if (cascades != null) { cascades.runFrom(assertion.priority()); }
            Object result;
            Object receiver;
            if (assertion.handler() != null) {
                HandlerInvoker invoker = invoker(assertion.handler(), message, context);
                if (invoker == null) {
                    continue;
                }
                result = invoker.invoke();
                receiver = result == null ? null : invocationTarget(assertion.handler().method(), message, context);
            } else {
                MutationPlan.AssertionField field = assertion.field();
                if (field.receiverModelType() != null
                    && ModelPipeline.ExplicitModelTarget.excludes(message, field.receiverModelType())) {
                    continue;
                }
                Entity<?> entity = field.receiverModelType() == null ? null : context.resolve(field.receiverModelType(), null);
                receiver = field.receiverModelType() == null ? message.getPayload()
                        : entity == null || !field.receiverModelType().isInstance(entity.get()) ? null : entity.get();
                result = receiver == null ? null : field.property().read(receiver);
            }
            if (result != null) {
                IdentityHashMap<Object, Boolean> visited = model ? modelVisited : payloadVisited;
                if (visited == null) {
                    visited = new IdentityHashMap<>();
                    if (model) { modelVisited = visited; } else { payloadVisited = visited; }
                }
                visited.put(receiver, Boolean.TRUE);
                assertResult(result, message, context, after, visited, 0, assertionLoader,
                             new MutationPlan.AssertionScope(message, null));
            }
        }
    }

    private void assertResult(Object value, DeserializingMessage message, CommitAttempt context, boolean after,
                              IdentityHashMap<Object, Boolean> visited, int depth, DependencyLoader assertionLoader,
                              MutationPlan.AssertionScope parentScope) {
        if (value == null || visited.put(value, Boolean.TRUE) != null) {
            return;
        }
        if (depth >= 256) {
            throw new IllegalStateException("Model assertion nesting exceeds 256 levels");
        }
        if (value instanceof Collection<?> collection) {
            for (Object element : collection) {
                assertResult(element, message, context, after, visited, depth + 1, assertionLoader, parentScope);
            }
            return;
        }
        assertTypedResult(value, value.getClass(), message, context, after, visited, depth, assertionLoader, parentScope);
    }

    private void assertTypedResult(Object value, Class<?> type, DeserializingMessage message, CommitAttempt context,
                                   boolean after, IdentityHashMap<Object, Boolean> visited, int depth,
                                   DependencyLoader assertionLoader, MutationPlan.AssertionScope parentScope) {
        assertTypedResult(value, compiler.assertions(type), message, context, after, visited, depth, assertionLoader,
                          parentScope);
    }

    private void assertTypedResult(Object value, MutationPlan.AssertionPlan plan, DeserializingMessage message,
                                   CommitAttempt context, boolean after, IdentityHashMap<Object, Boolean> visited,
                                   int depth, DependencyLoader assertionLoader,
                                   MutationPlan.AssertionScope parentScope) {
        MutationPlan.AssertionScope scope = value == null ? parentScope
                : new MutationPlan.AssertionScope(message.withPayload(value), parentScope);
        for (MutationPlan.Assertion assertion : after ? plan.after() : plan.before()) {
            Object result;
            CommitAttempt assertionContext = context;
            try {
                if (assertion.handler() != null) {
                    context.attachTo(message);
                    if (assertion.selector() != null && !assertion.selector().canHandle(message)) {
                        continue;
                    }
                    if (assertionLoader != null && !assertion.handler().method().modelParameters().isEmpty()) {
                        assertionContext = assertionLoader.load(message, scope,
                                EntityMetadata.modelParameters(assertion.handler().method().executable()), context);
                    }
                    assertionContext.attachTo(message);
                    HandlerInvoker invoker = assertion.handler().matcher().getInvokerOrNull(value, message);
                    if (invoker == null) {
                        continue;
                    }
                    result = CommitAttempt.withGraphReads(assertionContext, invoker::invoke);
                } else {
                    context.attachTo(message);
                    result = value == null ? null : assertion.field().property().read(value);
                }
                CommitAttempt resultContext = assertionContext;
                Object assertionResult = result;
                CommitAttempt.withGraphReads(resultContext, () -> {
                    assertResult(assertionResult, message, resultContext, after, visited, depth + 1, assertionLoader, scope);
                    return null;
                });
            } finally {
                context.attachTo(message);
            }
        }
    }

    Object replay(
            DeserializingMessage event,
            CommitAttempt context,
            String targetModelId) {
        return replay(event, context, targetModelId, null);
    }

    private Object replay(DeserializingMessage event, CommitAttempt context,
                          String targetModelId, DependencyLoader loader) {
        Objects.requireNonNull(targetModelId, "targetModelId");
        List<Change> transitions = apply(
                event, context, true, false, null, loader);
        Change selected = null;
        for (Change transition : transitions) {
            if (!targetModelId.equals(transition.modelId())) {
                continue;
            }
            if (selected != null) {
                throw new IllegalStateException(
                        "Stored model event produced more than one transition for " + targetModelId);
            }
            selected = transition;
        }
        if (selected == null) {
            Entity<?> target = context.entity(targetModelId);
            if (dynamicMembers && handlers.payload().applies().isEmpty() && handlers.model().applies().isEmpty()
                && target != null && EntityMetadata.of(target.type()).rootConfiguration().orElseThrow()
                        .ignoreUnknownEvents()) {
                return target.get();
            }
            throw new IllegalStateException(
                    "Stored model event produced no transition for " + targetModelId);
        }
        return selected.after();
    }

    private static HandlerInvoker invoker(
            MutationPlan.CompiledHandler compiledHandler,
            DeserializingMessage message,
            CommitAttempt context) {
        context.attachTo(message);
        EntityMetadata.HandlerMethod handler = compiledHandler.method();
        ModelPipeline.ExplicitModelTarget explicitTarget = ModelPipeline.ExplicitModelTarget.of(message);
        if (explicitTarget != null && !MutationPlan.acceptsExplicitTarget(
                handler, explicitTarget.modelType())) {
            return null;
        }
        Object target = invocationTarget(handler, message, context);
        return target == MissingTarget.INSTANCE
                ? null : compiledHandler.matcher().getInvokerOrNull(target, message);
    }

    /** Refuses an update that was made through a Graph, but only changes Models of other types than that Graph has. */
    private void requireChangesOfTarget(DeserializingMessage message) {
        ModelPipeline.ExplicitModelTarget target = ModelPipeline.ExplicitModelTarget.of(message);
        if (target == null || !onlyChangesOthersThan(target.modelType(), EmbeddedModelPlan::applies)) { return; }
        String changed = applyMethods().stream().flatMap(apply -> apply.targetModelTypes().stream()).map(Class::getSimpleName)
                .distinct().collect(java.util.stream.Collectors.joining(", "));
        throw target.unchanged(message.getPayloadClass(), changed.isEmpty() ? "other Models" : changed);
    }

    /** Whether the update, or one that it is replaced by, changes Models, but none of the given type. */
    boolean onlyChangesOthersThan(Class<?> modelType) {
        return onlyChangesOthersThan(modelType, EmbeddedModelPlan::writes);
    }

    private boolean onlyChangesOthersThan(Class<?> modelType, Predicate<EmbeddedModelPlan> changesMember) {
        return !applyMethods().isEmpty()
               && applyMethods().stream().noneMatch(apply -> MutationPlan.acceptsExplicitTarget(apply, modelType))
               && embedded.stream().noneMatch(plan -> changesMember.test(plan)
                       && EntityMetadata.compatibleTypes(plan.rootType(), modelType));
    }

    /** Whether every Model that the update can change has one of the given types. */
    boolean changesOnly(Collection<Class<?>> modelTypes) {
        return Stream.concat(applyMethods().stream().flatMap(apply -> apply.targetModelTypes().stream()),
                             embedded.stream().filter(EmbeddedModelPlan::writes).map(EmbeddedModelPlan::rootType))
                       .allMatch(type -> modelTypes.stream().anyMatch(known -> EntityMetadata.compatibleTypes(type, known)))
               && applyMethods().stream().noneMatch(EntityMetadata.HandlerMethod::dynamicApplyResult);
    }

    private List<EntityMetadata.HandlerMethod> applyMethods() {
        return handlers.methods().stream().filter(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY).toList();
    }

    private static Object invocationTarget(
            EntityMetadata.HandlerMethod handler,
            DeserializingMessage message,
            CommitAttempt context) {
        Executable executable = handler.executable();
        if (executable instanceof Constructor<?> || Modifier.isStatic(executable.getModifiers())) {
            return null;
        }
        if (handler.receiverModelType() != null) {
            Entity<?> receiver = context.resolve(handler.receiverModelType(), null);
            Object value = receiver == null ? null : receiver.get();
            // A Model of another subtype does not have this method.
            return handler.receiverModelType().isInstance(value) ? value : MissingTarget.INSTANCE;
        }
        Object payload = message.getPayload();
        if (executable.getDeclaringClass().isInstance(payload)) {
            return payload;
        }
        throw new IllegalStateException(
                "Non-static model handler %s must be declared on the payload or a model receiver"
                        .formatted(executable.toGenericString()));
    }

    private static String resolveWriteTarget(
            EntityMetadata.HandlerMethod handler,
            Class<?> targetType,
            Object result,
            CommitAttempt context) {
        if (result != null) {
            return resultModelId(handler, targetType, result);
        }
        Entity<?> receiver = handler.receiverModelType() == null
                ? null : context.resolve(handler.receiverModelType(), null);
        if (receiver != null && targetType.isAssignableFrom(handler.receiverModelType())) {
            return receiver.id().toString();
        }
        List<EntityMetadata.ModelParameter> candidates = handler.modelParameters().stream()
                .filter(parameter -> targetType.equals(parameter.modelType())).toList();
        if (candidates.size() == 1) {
            Entity<?> entity = context.resolve(
                    targetType, candidates.getFirst().associationProperty());
            return entity == null ? null : entity.id().toString();
        }
        Entity<?> direct = candidates.isEmpty() ? context.resolve(targetType, null) : null;
        if (direct != null) {
            return direct.id().toString();
        }
        throw new IllegalStateException(
                "Apply %s returned null but its %s delete target is ambiguous"
                        .formatted(handler.executable().toGenericString(), targetType.getName()));
    }

    private static String resultModelId(
            EntityMetadata.HandlerMethod handler,
            Class<?> targetType,
            Object result) {
        if (!targetType.isInstance(result)) {
            throw new IllegalStateException(
                    "Apply %s returned %s instead of %s"
                            .formatted(
                                    handler.executable().toGenericString(),
                                    result.getClass().getName(),
                                    targetType.getName()));
        }
        EntityMetadata metadata = EntityMetadata.of(result.getClass());
        Object id = metadata.entityId().orElseThrow().read(result);
        if (id == null) {
            throw new IllegalStateException(
                    "Apply %s returned a model with a null ID"
                            .formatted(handler.executable().toGenericString()));
        }
        return metadata.parentScopedEntityId()
                ? metadata.repositoryId(id, result) : metadata.repositoryId(id);
    }

    private static LinkedHashMap<String, AppliedValue> addApplyResult(
            LinkedHashMap<String, AppliedValue> results,
            AppliedValue applied) {
        if (results == null) {
            results = new LinkedHashMap<>();
        }
        AppliedValue previous = results.putIfAbsent(
                applied.modelId(), applied);
        if (previous != null) {
            throw new IllegalStateException(
                    "Model '%s' is written by both %s and %s in one substep"
                            .formatted(
                                    applied.modelId(),
                                    previous.handler().method().executable().toGenericString(),
                                    applied.handler().method().executable().toGenericString()));
        }
        return results;
    }

    /** Resolves one change of a returned Graph to the state it produces, against the revision that was read. */
    private static AppliedValue graphResult(
            MutationPlan.CompiledHandler compiledHandler, GraphMutation change, CommitAttempt beginState,
            ApplyReads reads) {
        EntityMetadata.HandlerMethod handler = compiledHandler.method();
        String modelId = change.modelId();
        Entity<?> target = resultTarget(handler, beginState, modelId);
        // Reconstruction accepts what was committed: it replays one Model, while the apply returns all of them.
        if (!Entity.isLoading()) {
            boolean read = target != null && (beginState.known(modelId)
                                              || beginState.mayWrite(modelId, change.modelType(), handler));
            if (!read || change.expectedStateIndex() != null && change.expectedStateIndex()
                                                               != targetStateIndex(target, beginState.readStateIndex())) {
                throw new IllegalStateException(
                        "Apply %s returned a changed Graph of model '%s' that it did not read through an injected Graph"
                                .formatted(handler.executable().toGenericString(), modelId));
            }
            if (change.preview() != null
                && !modelId.equals(resultModelId(handler, change.modelType(), change.preview()))) {
                throw new IllegalStateException(
                        "Apply %s returned a Graph that changes the ID of model '%s'"
                                .formatted(handler.executable().toGenericString(), modelId));
            }
        }
        return new AppliedValue(modelId, target == null ? change.modelType() : target.type(), change.preview(),
                                compiledHandler, compiledHandler.effect(), reads);
    }

    private static AppliedValue applyResult(
            MutationPlan.CompiledHandler compiledHandler,
            Object value,
            int resultIndex,
            CommitAttempt beginState,
            ApplyReads reads) {
        EntityMetadata.HandlerMethod handler = compiledHandler.method();
        String targetId = validatedTargetId(
                compiledHandler, value, resultIndex, beginState);
        Entity<?> target = resultTarget(handler, beginState, targetId);
        Class<?> resolvedTargetType = target == null
                ? value.getClass() : target.type();
        return new AppliedValue(
                targetId, resolvedTargetType, value,
                compiledHandler, compiledHandler.effect(), reads);
    }

    private static Change directTransition(
            MutationPlan.CompiledHandler compiledHandler,
            Object value,
            int resultIndex,
            CommitAttempt beginState) {
        String targetId = validatedTargetId(
                compiledHandler, value, resultIndex, beginState);
        Entity<?> target = beginState.entity(targetId);
        Class<?> resolvedTargetType = target == null
                ? value.getClass() : beginState.target(targetId).modelType();
        return transition(
                compiledHandler, targetId, resolvedTargetType,
                target, value, compiledHandler.effect());
    }

    private static String validatedTargetId(
            MutationPlan.CompiledHandler compiledHandler,
            Object value,
            int resultIndex,
            CommitAttempt beginState) {
        EntityMetadata.HandlerMethod handler = compiledHandler.method();
        Class<?> targetType = MutationPlan.applyTargetType(handler, value, resultIndex);
        String targetId = resolveWriteTarget(handler, targetType, value, beginState);
        Entity<?> target = resultTarget(handler, beginState, targetId);
        // A nullable read retains an empty entity, including its absence/tombstone revision.
        // Returning a new value may create it without discarding that conflict boundary.
        boolean aliasCreation = !Entity.isLoading() && beginState.aliasCreation(targetType, value, targetId);
        boolean creation = aliasCreation || value != null && (handler.collectionApplyResult() || handler.dynamicApplyResult())
                           && (target == null || target.isEmpty());
        boolean graphWrite = (handler.collectionApplyResult() || handler.dynamicApplyResult())
                             && target != null && beginState.known(targetId);
        if (!creation && !graphWrite && (target == null || !beginState.mayWrite(
                targetId, targetType, handler))) {
            throw new IllegalStateException(
                    "Apply %s returned model '%s', which is not a resolved write target%s"
                            .formatted(handler.executable().toGenericString(), targetId,
                                       handler.collectionApplyResult() || handler.dynamicApplyResult() ? ""
                                               : ". An update cannot give a Model another ID."));
        }
        return targetId;
    }

    private static Entity<?> resultTarget(EntityMetadata.HandlerMethod handler, CommitAttempt context, String modelId) {
        Entity<?> target = context.entity(modelId);
        return target == null && (handler.collectionApplyResult() || handler.dynamicApplyResult()
                                  || context.isAliasCreationTarget(modelId))
                ? context.visible(modelId) : target;
    }

    private static Entity<?> resultTarget(CommitAttempt context, String modelId) {
        Entity<?> target = context.entity(modelId);
        return target == null ? context.visible(modelId) : target;
    }

    private static Change transition(
            AppliedValue applied,
            Entity<?> target) {
        if (applied.handler() == null) {
            return Change.applied(applied.modelId(), applied.modelType(),
                    target instanceof ModelRoot<?> root ? root.sequenceNumber() : -1L,
                    target == null ? null : target.get(),
                    applied.value(), null, null, false, applied.effect());
        }
        return transition(
                applied.handler(), applied.modelId(), applied.modelType(),
                target, applied.value(), applied.effect());
    }

    private static Change transition(
            MutationPlan.CompiledHandler compiledHandler,
            String targetId,
            Class<?> resolvedTargetType,
            Entity<?> target,
            Object value,
            MutationPlan.EffectOverrides effect) {
        EntityMetadata.HandlerMethod handler = compiledHandler.method();
        if (value != null && !resolvedTargetType.isInstance(value)) {
            throw new IllegalStateException(
                    "Apply %s returned %s instead of the resolved target type %s"
                            .formatted(
                                    handler.executable().toGenericString(),
                                    value.getClass().getName(),
                                    resolvedTargetType.getName()));
        }
        Object current = target == null ? null : target.get();
        Class<?> effectiveTargetType = current != null ? current.getClass()
                : value != null ? value.getClass() : resolvedTargetType;
        return Change.applied(
                targetId, effectiveTargetType,
                target instanceof ModelRoot<?> modelRoot
                        ? modelRoot.sequenceNumber() : -1L,
                current, value, handler.executable(), null, false,
                effect);
    }

    private static ApplyReads newReads() {
        return Entity.isLoading() ? null : new ApplyReads();
    }

    /**
     * Stores the resulting value with the event unless a rebuild is certain to produce it again: one apply wrote this
     * Model, it read nothing but the message and the previous value of this Model, and replaying the event selects that
     * same apply for that same Model. Whatever cannot be proven here is stored.
     */
    private Change withOutcome(Change change, ApplyReads reads, DeserializingMessage message, CommitAttempt beginState) {
        if (Entity.isLoading() || !change.active() || !change.storeEvent()) { return change; }
        if (reads != null && reads.only(change.modelId()) && compiler != null
            && repeatedByReplay(change, reads, message, beginState, change.after())
            && (change.before() == null || change.after() != null
                    && change.before().getClass() == change.after().getClass()
                || repeatedByReplay(change, reads, message, beginState, change.before()))) { return change; }
        beginState.requireCompleteHistory(change);
        return change.withStoredOutcome();
    }

    private boolean repeatedByReplay(Change change, ApplyReads reads, DeserializingMessage message,
                                     CommitAttempt beginState, Object value) {
        if (value == null) { return true; }
        MutationPlan.ReplayProof proof = compiler.replayProof(message.getPayloadClass(), value.getClass());
        return proof.repeats(change.handler())
               && !((proof.revisionVisible() || reads.revision()) && beginState.pendingRevision(change.modelId()))
               && (proof.bound() || ModelPipeline.ExplicitModelTarget.of(message) == null
                                    && proof.selectsOnly(message, change.modelId()));
    }

    /** One result of the applies; {@code reads} is null if their combined effect must be stored as an outcome. */
    private record AppliedValue(
            String modelId,
            Class<?> modelType,
            Object value,
            MutationPlan.CompiledHandler handler,
            MutationPlan.EffectOverrides effect,
            ApplyReads reads) {

        private AppliedValue then(AppliedValue addition) {
            if (!EntityMetadata.compatibleTypes(modelType, addition.modelType)) {
                throw new IllegalStateException(
                        "Model '%s' is written as incompatible types %s and %s in one substep"
                                .formatted(modelId, modelType.getName(), addition.modelType.getName()));
            }
            return new AppliedValue(
                    modelId,
                    modelType.isAssignableFrom(addition.modelType)
                            ? addition.modelType : modelType,
                    addition.value, addition.handler,
                    effect.then(addition.effect), null);
        }
    }

    private enum MissingTarget {
        INSTANCE
    }


    static CommitAttempt apply(
            CommitAttempt attempt,
            List<DeserializingMessage> messages,
            SubstepResolver resolver) {
        return execute(attempt, messages, resolver, Mode.APPLY);
    }

    /** The changes that were staged in a Graph, in the order in which they were made. */
    private static Deque<PendingSubstep> substeps(DeserializingMessage source, ChangeSet.Steps steps, boolean retry) {
        Deque<PendingSubstep> result = new ArrayDeque<>();
        for (int i = 0; i < steps.messages().size(); i++) {
            DeserializingMessage step = steps.messages().get(i);
            GraphMutation mutation = steps.mutation(i, retry);
            boolean check = steps.check(i);
            result.add(new PendingSubstep(
                    atCreationTime(source, step), mutation,
                    mutation == null && !check ? InterceptionPhase.PAYLOAD : InterceptionPhase.NONE,
                    false, null, check));
        }
        return result;
    }

    /** Gives an update that follows from the source the event creation time of the source, if it has one. */
    private static DeserializingMessage atCreationTime(DeserializingMessage source, DeserializingMessage update) {
        return source.getContext(DefaultModelRepository.Commit.EventCreationTime.class)
                .map(creationTime -> creationTime.forEvaluation(update)).orElse(update);
    }

    /** Marks an update that is applied without the rules that could refuse it, as {@link Graph#apply(Object)} does. */
    enum WithoutRules {
        INSTANCE;

        private static boolean appliesTo(DeserializingMessage message) {
            return message.getContext(WithoutRules.class).isPresent();
        }
    }

    static CommitAttempt retry(CommitAttempt attempt, DeserializingMessage message, SubstepResolver resolver,
                               CommitModelsResult conflict) {
        ChangeSet.Steps steps = message.getContext(ChangeSet.Steps.class).orElse(null);
        if (steps != null) {
            return evaluate(attempt, substeps(message, steps, true), resolver, message, Mode.APPLY, null);
        }
        if (!(message.getPayload() instanceof Graph<?> graph)) {
            return apply(attempt, List.of(message), resolver);
        }
        // Only original staged payloads predate the retry. Interceptor-produced Graphs are
        // recreated by normal evaluation and must retain their newly evaluated boundary.
        Deque<PendingSubstep> pending = new ArrayDeque<>();
        stagedChanges(graph).forEach(change -> pending.addLast(new PendingSubstep(
                message, change.forRetry(conflict), InterceptionPhase.NONE)));
        return evaluate(attempt, pending, resolver, message, Mode.APPLY, null);
    }

    static CommitAttempt assertLegal(
            CommitAttempt attempt,
            DeserializingMessage message,
            SubstepResolver resolver) {
        return assertLegal(attempt, message, resolver, java.util.function.UnaryOperator.identity());
    }

    /**
     * Decides whether the update would be accepted, without its after-handler rules. Applies compute their result in
     * memory: existence, later parts of a split update and the parents of a new Model are known only from there.
     * The attempt that is returned holds no changes.
     *
     * @param expansion adds the consequences that a commit of these changes has, such as cascaded deletions
     */
    static CommitAttempt assertLegal(CommitAttempt attempt, DeserializingMessage message, SubstepResolver resolver,
                                     java.util.function.UnaryOperator<CommitAttempt> expansion) {
        return attempt.withNestedUpdates(new NestedUpdates(NestedUpdates.Purpose.CHECK, false), () -> finishAssertions(
                expansion.apply(execute(attempt, List.of(message), resolver, Mode.ASSERT)), resolver));
    }

    private static CommitAttempt finishAssertions(CommitAttempt attempt, SubstepResolver resolver) {
        if (resolver.compiler() != null) { assertCascades(attempt, resolver.compiler()); }
        Map<String, Class<?>> reads = new LinkedHashMap<>();
        for (ReadScopeAssertion check : attempt.readScopeAssertions()) {
            cascadeBefore(attempt, check.step(), check.message(), check.context(), check.reducer(), resolver,
                          check.staged(), new LinkedHashSet<>(), reads, true).runAll();
        }
        attempt.discardChanges(reads);
        return attempt;
    }

    /** Runs an explicit read-only helper inside the active mutation, without creating a second attempt. */
    static void assertWithin(DeserializingMessage message, CommitAttempt parent) {
        within(parent, (attempt, resolver) -> finishAssertions(
                execute(attempt, List.of(message), resolver, Mode.ASSERT, parent), resolver));
    }

    /** Computes an update inside the active mutation without storing it, as a part of a commit would. */
    static CommitAttempt computeWithin(DeserializingMessage message, CommitAttempt parent) {
        return within(parent, (attempt, resolver) -> compute(attempt, message, resolver, parent));
    }

    /** Computes an update without storing it, as a part of the evaluation of the parent if there is one. */
    static CommitAttempt compute(CommitAttempt attempt, DeserializingMessage message, SubstepResolver resolver,
                                 CommitAttempt parent) {
        return evaluate(attempt, new ArrayDeque<>(List.of(new PendingSubstep(message, null, InterceptionPhase.NONE))),
                        resolver, message, Mode.ASSERT, parent);
    }

    private static CommitAttempt within(
            CommitAttempt parent, java.util.function.BiFunction<CommitAttempt, SubstepResolver, CommitAttempt> evaluation) {
        SubstepResolver resolver = parent.readResolver();
        SubstepResolver assertions = new SubstepResolver() {
            @Override public ModelRepository repository() { return resolver.repository(); }
            @Override public MutationPlan.Compiler compiler() { return resolver.compiler(); }
            @Override public void releaseTarget(DeserializingMessage added, DeserializingMessage source) {
                resolver.releaseTarget(added, source);
            }
            @Override public DeserializingMessage interceptEvent(DeserializingMessage update) {
                return resolver.interceptEvent(update);
            }
            @Override public CommitAttempt resolveValidation(String id, Class<?> type, long boundary,
                                                             Map<String, Entity<?>> values) {
                return resolver.resolveValidation(id, type, boundary, values);
            }
            @Override public ResolvedSubstep resolve(DeserializingMessage source, Long boundary,
                                                     Map<String, Entity<?>> values) {
                return resolver.resolveAssertion(source, parent, values);
            }
            @Override public CommitAttempt resolveAssertion(
                    DeserializingMessage source, MutationPlan.AssertionScope scope,
                    EntityMetadata.ExecutableParameters parameters, CommitAttempt context, Map<String, Entity<?>> values) {
                return resolver.resolveAssertion(source, scope, parameters, context, values);
            }
        };
        CommitAttempt attempt = new CommitAttempt();
        CommitAttempt.NestedCheck check = attempt.nestedCheck(parent);
        try {
            return parent.withNestedUpdates(new NestedUpdates(NestedUpdates.Purpose.CHECK, false),
                                            () -> evaluation.apply(attempt, assertions));
        } catch (Throwable failure) {
            parent.failNestedCheck();
            throw failure;
        } finally {
            check.restore();
        }
    }

    static CommitAttempt reapply(
            CommitAttempt attempt,
            List<DeserializingMessage> messages,
            SubstepResolver resolver) {
        return execute(attempt, messages, resolver, Mode.REAPPLY);
    }

    static CommitAttempt reapplySteps(
            CommitAttempt attempt,
            List<CommitAttempt.Step> steps,
            SubstepResolver resolver) {
        Objects.requireNonNull(steps, "steps");
        Deque<PendingSubstep> pending = new ArrayDeque<>(steps.size());
        for (CommitAttempt.Step step : steps) {
            Objects.requireNonNull(step, "step");
            List<Change> changes = step.changes();
            RetainedInput retained = RetainedInput.of(step);
            if (retained != null) {
                pending.add(new PendingSubstep(step.message(), retained));
                continue;
            }
            if (!step.directMutation()) {
                pending.add(new PendingSubstep(
                        step.message(), null, InterceptionPhase.NONE));
            }
            changes.stream().filter(Change::directMutation).filter(c -> !c.deadlineOnly()).forEach(change ->
                    pending.add(new PendingSubstep(
                            step.message(), change.forRebase(), InterceptionPhase.NONE)));
        }
        if (pending.isEmpty()) {
            throw new IllegalArgumentException(
                    "A model rebase requires at least one effective step");
        }
        return evaluate(attempt, pending, resolver, null, Mode.REAPPLY, null);
    }

    /** Executes every mutation form through one ordered substep pipeline. */
    private static CommitAttempt execute(
            CommitAttempt attempt,
            List<DeserializingMessage> messages,
            SubstepResolver resolver,
            Mode mode) {
        return execute(attempt, messages, resolver, mode, null);
    }

    private static CommitAttempt execute(CommitAttempt attempt, List<DeserializingMessage> messages,
                                          SubstepResolver resolver, Mode mode, CommitAttempt parent) {
        Objects.requireNonNull(messages, "messages");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("A model execution requires at least one message");
        }
        Deque<PendingSubstep> pending = new ArrayDeque<>(messages.size());
        for (DeserializingMessage message : messages) {
            Objects.requireNonNull(message, "message");
            ChangeSet.Steps steps = message.getContext(ChangeSet.Steps.class).orElse(null);
            if (steps != null) {
                pending.addAll(substeps(message, steps, false));
            } else if (mode.stageGraphPayloads && message.getPayload() instanceof Graph<?> graph) {
                enqueueOutput(
                        message, graph, pending, false, InterceptionPhase.NONE, false, null);
            } else {
                pending.add(new PendingSubstep(
                        message, null, mode.interceptionPhase));
            }
        }
        return evaluate(
                attempt, pending, resolver,
                mode == Mode.REAPPLY ? null : messages.getFirst(), mode, parent);
    }

    private static CommitAttempt evaluate(
            CommitAttempt attempt,
            Deque<PendingSubstep> pending,
            SubstepResolver resolver,
            DeserializingMessage initialMessage,
            Mode mode, CommitAttempt parent) {
        NestedUpdates nested = new NestedUpdates(
                mode == Mode.APPLY ? NestedUpdates.Purpose.COMMIT : mode == Mode.ASSERT ? NestedUpdates.Purpose.CHECK
                        : NestedUpdates.Purpose.REPLAY, mode != Mode.REAPPLY);
        return (parent == null ? attempt : parent).withNestedUpdates(
                nested, () -> evaluate(attempt, pending, resolver, initialMessage, mode, parent, nested));
    }

    private static CommitAttempt evaluate(
            CommitAttempt attempt,
            Deque<PendingSubstep> pending,
            SubstepResolver resolver,
            DeserializingMessage initialMessage,
            Mode mode, CommitAttempt parent, NestedUpdates nested) {
        Objects.requireNonNull(resolver, "resolver");
        attempt.resetGraphReads();
        attempt.readResolver(resolver);
        attempt.cascadeParent(parent);
        CommitAttempt originalContext = initialMessage == null ? null
                : initialMessage.getContext(CommitAttempt.class).orElse(null);
        CommitAttempt commitBeginContext = null;
        Collection<String> resolvedReadIds = null;
        ResolvedSubstep prepared = null;
        // The outcome of the direct path below, if the update turned out to start other updates.
        CommitAttempt.Step evaluated = null;
        // A change that is staged is evaluated without a commit, but not to check it.
        boolean changes = mode == Mode.APPLY || initialMessage != null && (WithoutRules.appliesTo(initialMessage)
                || initialMessage.getContext(ChangeSet.Steps.class).filter(steps -> !steps.newCheck()).isPresent());

        try {
            if (pending.size() == 1 && initialMessage != null
                && mode == Mode.APPLY) {
                PendingSubstep current = pending.getFirst();
                if (current.interceptionPhase() != InterceptionPhase.NONE
                    && current.stagedChange() == null) {
                    prepared = Objects.requireNonNull(
                            resolver.resolve(current.message(), null, Map.of()),
                            "Substep resolver returned null");
                    if (prepared.reducer().direct()
                        && prepared.context().targets().size() == 1) {
                        MutationPlan.ResolvedModel target =
                                prepared.context().targets().getFirst();
                        if (target.access().writes()
                            && prepared.context().entity(target.modelId()) != null) {
                            commitBeginContext = prepared.context();
                            prepared.context().bindGraphReads(attempt);
                            DeserializingMessage applied = resolver.interceptEvent(current.message());
                            if (applied != null) { prepared.reducer().requireChangesOfTarget(applied); }
                            List<Change> transitions = applied == null ? List.of() : prepared.reducer().apply(
                                    applied, prepared.context(), true, true, new LinkedHashSet<>(), null);
                            CommitAttempt.Step step = new CommitAttempt.Step(
                                    applied == null ? current.message() : applied, transitions, -1,
                                    prepared.context().aliasReplayBindings());
                            if (nested.isEmpty()) {
                                attempt.stage(prepared.context(), transitions, false);
                                attempt.evaluated(
                                        prepared.context().readStateIndex(),
                                        List.of(target.modelId()),
                                        Map.of(target.modelId(), target.modelType()), List.of(step));
                                return attempt;
                            }
                            evaluated = step;
                        }
                    }
                }
            }

            Map<String, Entity<?>> staged = attempt.staged();
            if (parent != null) { staged.putAll(parent.graphEntities()); }
            if (mode == Mode.ASSERT) {
                Map<String, Entity<?>> local = initialMessage.getContext(ModelPipeline.LocalValues.class)
                        .map(ModelPipeline.LocalValues::values).orElse(Map.of());
                staged.putAll(local);
                if (parent != null && !local.isEmpty()) { attempt.nestedCheck().overlay(local.keySet()); }
                attempt.localValues(local, parent);
            }
            LinkedHashSet<String> readModelIds = new LinkedHashSet<>();
            resolvedReadIds = readModelIds;
            LinkedHashSet<String> applyReadModelIds = new LinkedHashSet<>();
            Map<String, Class<?>> readModelTypes =
                    new LinkedHashMap<>();
            List<CommitAttempt.Step> steps = new ArrayList<>();
            List<PendingSubstep> rebasedInputs = null;
            long readStateIndex = -1L;
            boolean stateIndexPinned = false;
            int processed = 0;
            PendingSubstep current = null;
            ModelReducer currentPlan = null;
            substeps:
            while (true) {
                if (current != null && !nested.isEmpty()) {
                    if (parent == null) {
                        currentPlan.startsUpdates();
                        readStateIndex = resolver.nestedBoundary(readStateIndex, attempt.startedCommits());
                    } else {
                        parent.ensureReadBoundary();
                        readStateIndex = parent.readStateIndex();
                    }
                    enqueueNested(current.message(), nested.take(), pending);
                }
                if (pending.isEmpty()) { break; }
                if (++processed > MAX_SUBSTEPS) {
                    throw new IllegalStateException(
                            ("Model commit exceeded %d substeps. Check that the updates which @InterceptApply methods "
                             + "return and @Apply methods start do not keep adding others.").formatted(MAX_SUBSTEPS));
                }
                current = pending.removeFirst();
                DeserializingMessage currentMessage = current.message();
                boolean rulesApply = mode.assertions && !WithoutRules.appliesTo(currentMessage);
                boolean currentAsserted = current.asserted() || !rulesApply;
                if (current.retainedInput() != null) {
                    if (current.retainedInput().slot() >= 0) {
                        current.retainedInput().publish(current.message(), steps);
                    } else {
                        // A rebase replays the steps in order: reserve the step and fill it once the rest is known.
                        (rebasedInputs == null ? rebasedInputs = new ArrayList<>() : rebasedInputs).add(
                                new PendingSubstep(current.message(), current.retainedInput().reserve(current.message(), steps)));
                    }
                    continue;
                }
                GraphMutation graphMutation = current.stagedChange();
                ResolvedSubstep resolved = prepared == null
                        ? Objects.requireNonNull(
                        graphMutation == null
                                ? resolver.resolve(
                                        current.message(),
                                        stateIndexPinned ? readStateIndex : null,
                                        staged)
                                : resolver.resolveGraph(
                                        graphMutation.modelId(),
                                        graphMutation.modelType(),
                                        stateIndexPinned
                                                ? Long.valueOf(readStateIndex)
                                                : graphMutation.readStateIndex(),
                                        staged),
                        "Substep resolver returned null")
                        : prepared;
                prepared = null;
                currentPlan = resolved.reducer();
                if (!stateIndexPinned) {
                    readStateIndex = resolved.context().readStateIndex();
                    stateIndexPinned = true;
                    commitBeginContext = resolved.context();
                } else if (resolved.context().readStateIndex() != readStateIndex) {
                    throw new IllegalStateException(
                            "Substep loaded at state index %d while commit is pinned at %d"
                                    .formatted(resolved.context().readStateIndex(), readStateIndex));
                }
                if (parent == null) { resolved.context().bindGraphReads(attempt); }
                else { resolved.context().joinReads(parent); }
                CommitAttempt context = attempt.withStaged(resolved.context(), staged);
                resolved.context().targets().forEach(target -> {
                    readModelIds.add(target.modelId());
                    readModelTypes.putIfAbsent(
                            target.modelId(), target.modelType());
                });
                if (current.check()) {
                    attempt.protectAssertionReads();
                    CommitAttempt.withGraphReads(context, () -> {
                        assertWithin(currentMessage, context);
                        return null;
                    });
                    continue;
                }
                if (graphMutation != null) {
                    if (rulesApply) {
                        substepRules(attempt, steps.size(), current.message(), context, resolved.reducer(), resolver,
                                staged, readModelIds, readModelTypes, !changes).cascades().runAll();
                    }
                    Change change = evaluateGraphMutation(
                            graphMutation,
                            context, readStateIndex,
                            staged.containsKey(
                                    graphMutation.modelId()), applyReadModelIds);
                    applyReadModelIds.add(change.modelId());
                    if (parent != null) { attempt.nestedCheck().stage(context, List.of(change)); }
                    Change earlier = null;
                    if (rulesApply && resolver.compiler() != null
                        && !resolver.compiler().cascadePlan(change.modelType()).empty()) {
                        // Each guarded Graph mutation retains its own logical before-state and assertion identity.
                        steps.add(new CommitAttempt.Step(current.message(), List.of(change)));
                    } else {
                        earlier = mergeDirectMutation(steps, current.message(), change);
                    }
                    attempt.stage(context, List.of(earlier == null ? change : earlier.then(change)),
                                  earlier != null && earlier.revises());
                    continue;
                }
                DependencyLoader assertionLoader = resolved.reducer().memberDependencies || resolved.reducer().elementDependencies
                                                   || mode.assertions && resolved.reducer().recursiveAssertions
                        ? (message, guard, parameters, assertionContext) -> {
                            CommitAttempt loaded = resolver.resolveAssertion(
                                    message, guard, parameters, assertionContext, staged);
                            if (parent == null) { loaded.bindGraphReads(attempt); }
                            else { loaded.joinReads(parent); }
                            if (loaded.readStateIndex() != assertionContext.readStateIndex()) {
                                throw new IllegalStateException("Nested handler changed the pinned model read boundary");
                            }
                            Map<String, Entity<?>> visible = new LinkedHashMap<>(staged);
                            visible.putAll(assertionContext.graphEntities());
                            loaded = attempt.withStaged(loaded, visible);
                            loaded.targets().forEach(target -> {
                                readModelIds.add(target.modelId());
                                readModelTypes.putIfAbsent(target.modelId(), target.modelType());
                            });
                            return loaded;
                        } : null;
                InterceptionPhase interceptionPhase =
                        current.interceptionPhase();
                while (interceptionPhase != InterceptionPhase.NONE) {
                    ModelReducer currentReducer = resolved.reducer();
                    Runnable checkCurrent = currentAsserted ? null : () -> {
                        attempt.protectAssertionReads(); // Retain all assertion reads; guarded ACCEPT must fail on conflict.
                        currentReducer.apply(currentMessage, context, false, true, null, assertionLoader);
                        if (mode != Mode.ASSERT && currentReducer.afterAssertions) {
                            attempt.retainCurrentAssertion(new DeferredAssertion(currentMessage, currentReducer));
                        }
                    };
                    Object interception = currentReducer.intercept(
                            current.message(), context, interceptionPhase, assertionLoader, checkCurrent, current.asserted());
                    if (resolved.reducer().intercepted(interception)) {
                        DeserializingMessage source = current.message();
                        Object emitted = resolved.reducer().interceptionOutput(interception);
                        RetainedInput retained = ((Interception) interception).retainedInput();
                        if (retained != null) {
                            // Materialized once: the output may be a Stream.
                            List<?> outputs = asStream(emitted).toList();
                            emitted = outputs;
                            if (retained.replaces(source, outputs)) {
                                // The step precedes the replacements; it is filled once their changes are known.
                                pending.addFirst(new PendingSubstep(source, retained.reserve(source, steps)));
                            }
                        }
                        Object output = emitted;
                        InterceptionPhase completedPhase = interceptionPhase;
                        CommitAttempt.withGraphReads(context, () -> {
                            enqueueOutputs(source, output, pending, completedPhase, ((Interception) interception).asserted(), resolver);
                            return null;
                        });
                        resolver.prefetch(
                                pending.stream()
                                        .filter(substep -> substep.stagedChange() == null
                                                           && substep.retainedInput() == null)
                                        .map(PendingSubstep::message)
                                        .toList(),
                                readStateIndex, staged);
                        continue substeps;
                    }
                    interceptionPhase = interceptionPhase.next();
                }

                // Event dispatch interception decides what is applied: nothing, the update, or its replacement.
                // A check follows that decision; a validation object without applies is never an event.
                DeserializingMessage applied = evaluated != null ? evaluated.message()
                        : mode == Mode.APPLY || mode == Mode.ASSERT && resolved.reducer().applies()
                        ? resolver.interceptEvent(current.message()) : current.message();
                if (applied == null) {
                    steps.add(new CommitAttempt.Step(current.message(), List.of(), -1, context.aliasReplayBindings()));
                    continue;
                }
                resolved.reducer().requireChangesOfTarget(applied);
                SubstepRules rules = null;
                if (rulesApply) {
                    rules = substepRules(attempt, steps.size(), applied, context, resolved.reducer(), resolver,
                            staged, readModelIds, readModelTypes, !changes);
                    // Rules that precede every ordinary rule run before the update itself is entered.
                    rules.cascades().runFrom(resolved.reducer().firstImmediatePriority(current.asserted()));
                }
                List<Change> transitions = evaluated != null ? evaluated.changes() : resolved.reducer().apply(
                        applied, context, true, mode.assertions,
                        applyReadModelIds, assertionLoader, currentAsserted, rules);
                evaluated = null;
                if (parent != null) { attempt.nestedCheck().stage(context, transitions); }
                readStateIndex = context.readStateIndex();
                attempt.stage(context, transitions, false);
                for (Change transition : transitions) {
                    applyReadModelIds.add(transition.modelId());
                    if (!readModelTypes.containsKey(transition.modelId())) {
                        readModelIds.add(transition.modelId());
                        readModelTypes.putIfAbsent(
                                transition.modelId(),
                                transition.modelType());
                    }
                }
                steps.add(new CommitAttempt.Step(applied, transitions, -1, context.aliasReplayBindings()));
            }
            if (rebasedInputs != null) {
                for (PendingSubstep input : rebasedInputs) { input.retainedInput().publish(input.message(), steps); }
            }
            attempt.checkReadBoundary();
            attempt.evaluated(
                    readStateIndex, readModelIds, applyReadModelIds, readModelTypes,
                    steps);
            return attempt;
        } catch (Throwable failure) {
            attempt.retainFailedPreparationReads(resolvedReadIds != null ? resolvedReadIds
                    : commitBeginContext == null ? List.of() : commitBeginContext.modelIds());
            throw failure;
        } finally {
            CommitAttempt restore =
                    originalContext == null ? commitBeginContext : originalContext;
            if (restore != null && initialMessage != null) {
                restore.attachTo(initialMessage);
            }
        }
    }

    private static Change evaluateGraphMutation(
            GraphMutation change,
            CommitAttempt context,
            long readStateIndex,
            boolean alreadyStaged,
            Set<String> applyReads) {
        String modelId = change.modelId();
        Class<?> modelType = change.modelType();
        long targetStateIndex = targetStateIndex(
                context.entity(change.modelId()), readStateIndex);
        if (change.expectedStateIndex() != null
            && change.expectedStateIndex() != targetStateIndex) {
            throw new CommitAttempt.StaleGraph(
                    "Staged graph '%s' was loaded at model state index %d while the commit resolved model state index %d"
                            .formatted(modelId, change.expectedStateIndex(), targetStateIndex));
        }
        Entity<?> target = context.entity(modelId);
        if (target == null || !context.mayWrite(modelId, modelType, null)) {
            throw new IllegalStateException(
                    "Staged graph '%s' of type %s is not a resolved write target"
                            .formatted(modelId, modelType.getName()));
        }
        Object after;
        Set<String> previousReads = context.collectReads(applyReads);
        try {
            after = change.expectedStateIndex() == null || alreadyStaged
                    ? CommitAttempt.<Object>repeat(context, () -> change.replay().apply(target).get())
                    : change.preview();
        } finally {
            context.collectReads(previousReads);
        }
        if (!EntityMetadata.of(modelType).identifies(modelId, after)) {
            throw new IllegalStateException("A change of %s '%s' cannot give it another ID: '%s'".formatted(
                    modelType.getSimpleName(), modelId, EntityMetadata.of(modelType).functionalIdOf(after)));
        }
        return Change.resolve(change, target, after);
    }

    private static long targetStateIndex(
            Entity<?> target,
            long fallback) {
        return target instanceof ModelRoot<?> root
                ? root.stateIndex() : fallback;
    }

    /** Returns the earlier change of the same Model that this change became part of, or null if there is none. */
    private static Change mergeDirectMutation(
            List<CommitAttempt.Step> steps,
            DeserializingMessage message,
            Change addition) {
        String eventMessageId = message.getMessageId();
        for (int i = steps.size() - 1; i >= 0; i--) {
            CommitAttempt.Step step = steps.get(i);
            DeserializingMessage existing = step.message();
            if (!Objects.equals(
                    existing.getMessageId(), eventMessageId)
                || step.changes().isEmpty()
                || !step.directMutation()) {
                // An event of the same Model in between keeps its place.
                if (step.changes().stream().anyMatch(change -> change.modelId().equals(addition.modelId()))) { break; }
                continue;
            }
            LinkedHashMap<String, Change> transitions =
                    new LinkedHashMap<>();
            step.changes().forEach(
                    transition -> transitions.merge(
                            transition.modelId(), transition, Change::then));
            Change earlier = transitions.get(addition.modelId());
            transitions.merge(addition.modelId(), addition, Change::then);
            steps.set(i, new CommitAttempt.Step(
                    existing, List.copyOf(transitions.values()), step.cascadeCause(), step.aliasBindings()));
            return earlier;
        }
        steps.add(new CommitAttempt.Step(message, List.of(addition)));
        return null;
    }

    private static DeserializingMessage emittedMessage(
            DeserializingMessage source, Object output,
            boolean preserveSourceIdentity) {
        if (output instanceof DeserializingMessage message) {
            preserveRestoredDataContext(source, message);
            DeserializingMessage emitted = message.withMetadata(source.getMetadata().with(message.getMetadata()));
            return WithoutRules.appliesTo(source)
                    ? emitted.putContext(WithoutRules.class, WithoutRules.INSTANCE) : emitted;
        }
        if (output instanceof HasMessage hasMessage) {
            Message emitted = hasMessage.toMessage();
            return source.withMessage(emitted.withMetadata(
                            source.getMetadata().with(emitted.getMetadata())))
                    .withoutContext(ModelPipeline.ExplicitModelTarget.class);
        }
        if (preserveSourceIdentity) {
            return source.withPayload(output);
        }
        return source.withMessage(new Message(
                output, source.getMetadata(), null,
                source.getTimestamp()));
    }

    private static void enqueueOutputs(
            DeserializingMessage source,
            Object output,
            Deque<PendingSubstep> pending,
            InterceptionPhase completedPhase, boolean asserted, SubstepResolver resolver) {
        List<?> outputs = asStream(output).toList();
        List<PendingSubstep> substeps = new ArrayList<>();
        Set<GraphMutation> graphChanges = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < outputs.size(); i++) {
            Object value = outputs.get(i);
            Deque<PendingSubstep> added = new ArrayDeque<>();
            enqueueOutput(
                    source, value, added,
                    i == 0 && value != null
                    && value.getClass().equals(source.getPayloadClass()),
                    completedPhase, asserted && i == 0, resolver);
            for (PendingSubstep substep : added) {
                if (substep.stagedChange() == null) {
                    substeps.add(substep);
                } else {
                    substep.stagedChange().remaining(graphChanges).forEach(change -> substeps.add(
                            new PendingSubstep(substep.message(), change, substep.interceptionPhase())));
                }
            }
        }
        substeps.reversed().forEach(pending::addFirst);
    }

    /** Lets updates that a handler of the source started follow it, before anything that was already pending. */
    private static void enqueueNested(
            DeserializingMessage source, List<DeserializingMessage> updates, Deque<PendingSubstep> pending) {
        for (DeserializingMessage update : updates.reversed()) {
            DeserializingMessage message = atCreationTime(source, update);
            if (message.getPayload() instanceof Graph<?> graph) {
                enqueueOutput(message, graph, pending, false, InterceptionPhase.NONE, false, null);
            } else {
                pending.addFirst(new PendingSubstep(message, null, InterceptionPhase.PAYLOAD));
            }
        }
    }

    private static void enqueueOutput(
            DeserializingMessage source,
            Object output,
            Deque<PendingSubstep> pending,
            boolean preserveSourceIdentity,
            InterceptionPhase completedPhase, boolean asserted, SubstepResolver resolver) {
        Graphs.requireNotStaged(output);
        if (output == null) {
            throw new IllegalStateException(
                    "@InterceptApply emitted a null element; return null directly to suppress the update");
        }
        if (output instanceof Graph<?> graph) {
            if (completedPhase != InterceptionPhase.NONE && Graphs.isApplyResult(graph)) {
                throw new IllegalStateException(
                        "@InterceptApply cannot return the result of Graph.apply; return the update payload instead.");
            }
            List<GraphMutation> changes = stagedChanges(graph);
            for (int index = changes.size() - 1; index >= 0; index--) {
                pending.addFirst(new PendingSubstep(
                        source, changes.get(index), InterceptionPhase.NONE));
            }
            return;
        }
        DeserializingMessage emitted = atCreationTime(source, emittedMessage(source, output, preserveSourceIdentity));
        boolean changedType =
                !emitted.getPayloadClass().equals(source.getPayloadClass());
        if (emitted.getPayload() != source.getPayload()) { resolver.releaseTarget(emitted, source); }
        InterceptionPhase nextPhase = changedType
                ? InterceptionPhase.PAYLOAD : completedPhase.next();
        boolean retained = asserted && (!(output instanceof HasMessage) || output == source)
                           && emitted.getPayload() == source.getPayload()
                           && emitted.getMetadata().equals(source.getMetadata())
                           && emitted.getContext(ModelPipeline.ExplicitModelTarget.class)
                                   .equals(source.getContext(ModelPipeline.ExplicitModelTarget.class));
        pending.addFirst(new PendingSubstep(emitted, null, nextPhase, retained, null, false));
    }

    /** The rules of one effective update: where its after-handler rules go, and its cascading rules in order. */
    private record SubstepRules(CommitAttempt attempt, int step, CascadeQueue cascades) {}

    /** A validation-only check of the scopes an update merely reads, evaluated after everything a commit checks. */
    record ReadScopeAssertion(int step, DeserializingMessage message, CommitAttempt context, ModelReducer reducer,
                              Map<String, Entity<?>> staged) {}

    private static SubstepRules substepRules(
            CommitAttempt attempt, int step, DeserializingMessage message, CommitAttempt context, ModelReducer reducer,
            SubstepResolver resolver, Map<String, Entity<?>> staged, Set<String> readIds,
            Map<String, Class<?>> readTypes, boolean check) {
        // A validation object without applies has no writes to order by: its cascading rules keep running first.
        boolean readScopes = check && reducer != EMPTY && !reducer.applies();
        if (check && !readScopes) {
            attempt.retainReadScopeAssertion(new ReadScopeAssertion(
                    step, message, context, reducer, new LinkedHashMap<>(staged)));
        }
        return new SubstepRules(attempt, step, cascadeBefore(
                attempt, step, message, context, reducer, resolver, staged, readIds, readTypes, readScopes));
    }

    /** Collects the immediate cascading rules that are known before the apply; the caller decides when they run. */
    private static CascadeQueue cascadeBefore(
            CommitAttempt attempt, int step, DeserializingMessage message, CommitAttempt context, ModelReducer reducer,
            SubstepResolver resolver, Map<String, Entity<?>> staged, Set<String> readIds,
            Map<String, Class<?>> readTypes, boolean assertOnly) {
        MutationPlan.Compiler compiler = resolver.compiler();
        if (compiler == null) { return CascadeQueue.EMPTY; }
        CascadeChecks checks = null;
        List<CascadeCall> calls = null;
        for (MutationPlan.ResolvedModel target : context.targets()) {
            if (!assertOnly && !target.access().writes()) { continue; }
            Class<?> type = context.storedType(target);
            MutationPlan.CascadePlan plan = compiler.cascadePlan(type);
            if (plan.empty()) { continue; }
            boolean ancestors = assertOnly || reducer.canValidateAncestorsBeforeApply(type);
            if (!plan.matches(message, ancestors)) { continue; }
            attempt.protectAssertionReads();
            if (checks == null) {
                context.ensureReadBoundary();
                checks = new CascadeChecks(attempt, compiler, resolver, context.readStateIndex());
                checks.staged.putAll(staged);
                checks.staged.putAll(context.entities());
                calls = new ArrayList<>();
            }
            Map<String, CascadeOwner> owners = new LinkedHashMap<>();
            Entity<?> value = context.entity(target.modelId());
            checks.collect(target.modelId(), type, value == null ? null : value.get(), plan,
                    message, ancestors, owners, new LinkedHashSet<>(), 0);
            for (CascadeOwner owner : owners.values()) {
                for (MutationPlan.Assertion assertion : owner.plan().assertions()) {
                    if (!MutationPlan.assertAfterHandler(assertion.handler().method())
                        && assertion.selector().canHandle(message)) {
                        calls.add(new CascadeCall(step, owner.id(), owner.type(), assertion, message));
                    }
                }
            }
        }
        return checks == null ? CascadeQueue.EMPTY
                : new CascadeQueue(checks, calls, checks.staged, false, readIds, readTypes);
    }

    /**
     * Cascading rules of one update in one phase, by priority. They run interleaved with the ordinary rules of that
     * update; at equal priority they go first and keep the order in which their owners were found.
     */
    private static final class CascadeQueue {
        private static final CascadeQueue EMPTY =
                new CascadeQueue(null, List.of(), Map.of(), false, Set.of(), Map.of());

        private final CascadeChecks checks;
        private final List<CascadeCall> calls;
        private final Map<String, Entity<?>> state;
        private final boolean after;
        private final Set<String> readIds;
        private final Map<String, Class<?>> readTypes;
        private int next;

        private CascadeQueue(CascadeChecks checks, List<CascadeCall> calls, Map<String, Entity<?>> state, boolean after,
                             Set<String> readIds, Map<String, Class<?>> readTypes) {
            this.checks = checks;
            this.calls = CascadeCall.byPriority(calls);
            this.state = state;
            this.after = after;
            this.readIds = readIds;
            this.readTypes = readTypes;
        }

        /** Runs the pending rules that an ordinary rule of the given priority must not precede. */
        private void runFrom(int priority) {
            if (checks == null) { return; }
            while (next < calls.size() && calls.get(next).assertion().priority() >= priority) {
                checks.invoke(calls.get(next++), state, after);
            }
            readIds.addAll(checks.reads.keySet());
            readTypes.putAll(checks.reads);
        }

        private void runAll() { runFrom(Integer.MIN_VALUE); }
    }

    private boolean canValidateAncestorsBeforeApply(Class<?> modelType) {
        // Result-bound targets and payload/Model composition decide only after apply whether an exemption is effective.
        // Defer inherited checks for these candidates; the journal validates their actual policy and before-state.
        // In particular, never infer a result's identity with the null-result (deletion) resolver.
        for (MutationPlan.CompiledHandler handler : handlers.all()) {
            if (handler.method().kind() == EntityMetadata.HandlerKind.APPLY
                && handler.effect().ancestorValidation() == AncestorValidation.DISABLED
                && (handler.method().dynamicApplyResult()
                    || handler.method().targetModelTypes().stream().anyMatch(
                            type -> EntityMetadata.compatibleTypes(type, modelType)))) { return false; }
        }
        return true;
    }

    private static DeserializingMessage cascadeValidationMessage(CommitAttempt attempt, CommitAttempt.Step step) {
        return step.cascadeCause() < 0 ? step.message() : attempt.steps().get(step.cascadeCause()).message();
    }

    record DeferredAssertion(int step, DeserializingMessage message, ModelReducer reducer, boolean planned,
                             Map<String, MutationPlan.ElementPlan> elements) {
        DeferredAssertion(DeserializingMessage message, ModelReducer reducer) {
            this(-1, message, reducer, true, Map.of());
        }
    }

    /**
     * Runs the rules that are known only once the applies returned: cascading rules of result-bound targets against
     * their logical before-state, then every after-handler rule against the complete final state.
     */
    static void assertResults(CommitAttempt attempt, MutationPlan.Compiler compiler) {
        try {
            assertAfter(attempt, assertCascades(attempt, compiler));
        } catch (Throwable failure) {
            attempt.retainFailedPreparationReads(attempt.readModelIds());
            throw failure;
        }
    }

    private static void assertAfter(CommitAttempt attempt, CascadeChecks cascades) {
        if (cascades == null && attempt.afterAssertions().isEmpty() && attempt.currentAssertions().isEmpty()) { return; }
        Map<String, Entity<?>> placements = placements(attempt);
        Map<String, Class<?>> reads = new LinkedHashMap<>(attempt.readModelTypes());
        // Effective outputs keep their encounter order; retained inputs retain their existing final phase.
        Map<Integer, CascadeQueue> queues = cascades == null ? Map.of() : cascades.deferred(reads);
        Map<Integer, List<DeferredAssertion>> updates = new java.util.TreeMap<>();
        queues.keySet().forEach(step -> updates.put(step, List.of()));
        attempt.afterAssertions().forEach(check -> updates.merge(check.step(), List.of(check), (first, second) ->
                java.util.stream.Stream.concat(first.stream(), second.stream()).toList()));
        updates.forEach((step, checks) -> {
            CascadeQueue queue = queues.get(step);
            checks.forEach(check -> assertAfter(attempt, check, placements, reads, queue));
            if (queue != null) { queue.runAll(); }
        });
        attempt.currentAssertions().forEach(check -> assertAfter(attempt, check, placements, reads, null));
        attempt.evaluated(attempt.readStateIndex(), reads.keySet(),
                attempt.readModelIds(io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT), reads, attempt.steps());
        attempt.checkReadBoundary();
    }

    /** The final state, in which a deleted Model keeps its last value: that value still tells which parents it had. */
    private static Map<String, Entity<?>> placements(CommitAttempt attempt) {
        if (attempt.staged().values().stream().noneMatch(Entity::isEmpty)) { return attempt.staged(); }
        Map<String, Entity<?>> result = new LinkedHashMap<>(attempt.staged());
        attempt.steps().forEach(step -> step.changes().forEach(change -> {
            // A Model that is deleted along with its parent stays deleted: no rule reaches a parent through it.
            if (!change.cascadedDeletion()) {
                result.computeIfPresent(change.modelId(), (id, entity) -> entity instanceof ImmutableModelRoot<?> root
                        && root.isEmpty() && root.replaced() != null ? root.replaced() : entity);
            }
        }));
        return result;
    }

    private static void assertAfter(CommitAttempt attempt, DeferredAssertion check,
                                    Map<String, Entity<?>> placements, Map<String, Class<?>> reads,
                                    CascadeQueue cascades) {
        SubstepResolver resolver = attempt.readResolver();
        DeserializingMessage message = check.message();
        CommitAttempt previous = message.getContext(CommitAttempt.class).orElse(null);
        try {
            CommitAttempt resolved = resolver.resolve(message, attempt.readStateIndex(), placements).context();
            // Bind first: a deleted Model that the message does not identify is only known from its Graph read.
            attempt.bindCascadeReads(resolved);
            CommitAttempt context = attempt.withStaged(resolved, attempt.staged());
            context.targets().forEach(target -> reads.putIfAbsent(target.modelId(), target.modelType()));
            DependencyLoader loader = (source, scope, parameters, current) -> {
                // Only the selection of a parent uses the last value of a deleted Model.
                CommitAttempt placed = placements == attempt.staged() ? current : current.withEntities(placements);
                CommitAttempt resolvedRule = resolver.resolveAssertion(source, scope, parameters, placed, placements);
                attempt.bindCascadeReads(resolvedRule);
                CommitAttempt loaded = attempt.withStaged(resolvedRule, attempt.staged());
                loaded.targets().forEach(target -> reads.putIfAbsent(target.modelId(), target.modelType()));
                return loaded;
            };
            context.attachTo(message);
            message.apply(ignored -> {
                if (check.planned()) {
                    check.reducer().assertAfterHandler(message, context, loader, cascades);
                }
                if (cascades != null) { cascades.runAll(); }
                check.reducer().assertElements(check.elements(), id -> value(attempt.staged().get(id)), message, context, true, loader);
                return null;
            });
        } finally {
            if (previous == null) { message.withoutContext(CommitAttempt.class); }
            else { previous.attachTo(message); }
        }
    }

    /**
     * Validates opted-in Model rules against each logical before-state. Returns the checks that hold the matching
     * after-handler rules, or {@code null} when there are none.
     */
    private static CascadeChecks assertCascades(CommitAttempt attempt, MutationPlan.Compiler compiler) {
        boolean relevant = false;
        for (CommitAttempt.Step step : attempt.steps()) {
            if (WithoutRules.appliesTo(cascadeValidationMessage(attempt, step))) { continue; }
            for (Change change : step.changes()) {
                if (change.updateState() && !change.deadlineOnly()
                    && compiler.cascadePlan(change.modelType()).matches(cascadeValidationMessage(attempt, step),
                        change.ancestorValidation() != AncestorValidation.DISABLED)) {
                    relevant = true;
                    break;
                }
            }
            if (relevant) { break; }
        }
        if (!relevant) { return null; }
        attempt.protectAssertionReads();
        attempt.ensureReadBoundary();
        CascadeChecks checks = new CascadeChecks(attempt, compiler);
        checks.run();
        return checks.deferred.isEmpty() ? null : checks;
    }

    /** Per-attempt state only; immutable matcher/route knowledge remains in MutationPlan. */
    private static final class CascadeChecks {
        private final CommitAttempt attempt;
        private final long boundary;
        private final MutationPlan.Compiler compiler;
        private final SubstepResolver resolver;
        private final ModelReducer reducer;
        private final Map<String, Class<?>> reads;
        /** What the rules see: the state before each step, one after the other. */
        private final Map<String, Entity<?>> staged;
        private final List<CascadeCall> deferred = new ArrayList<>();

        private CascadeChecks(CommitAttempt attempt, MutationPlan.Compiler compiler) {
            this(attempt, compiler, attempt.readResolver(), attempt.readStateIndex());
        }

        private CascadeChecks(CommitAttempt attempt, MutationPlan.Compiler compiler, SubstepResolver resolver, long boundary) {
            this.attempt = attempt;
            this.boundary = boundary;
            this.compiler = compiler;
            this.resolver = resolver;
            this.reducer = new ModelReducer(MutationPlan.HandlerPlan.EMPTY, null, List.of(), compiler);
            this.reads = new LinkedHashMap<>(attempt.readModelTypes());
            this.staged = attempt.initialState();
        }

        private void run() {
            Map<Integer, List<Change>> cascaded = new LinkedHashMap<>();
            for (CommitAttempt.Step step : attempt.steps()) {
                if (step.cascadeCause() >= 0) {
                    cascaded.computeIfAbsent(step.cascadeCause(), ignored -> new ArrayList<>()).addAll(step.changes());
                }
            }
            int stepIndex = 0;
            for (CommitAttempt.Step step : attempt.steps()) {
                if (step.cascadeCause() >= 0 || WithoutRules.appliesTo(step.message())) {
                    complete(step);
                    stepIndex++;
                    continue;
                }
                List<Change> changes = step.changes();
                if (cascaded.containsKey(stepIndex)) {
                    changes = new ArrayList<>(changes);
                    changes.addAll(cascaded.get(stepIndex));
                }
                Map<String, CascadeOwner> owners = new LinkedHashMap<>();
                for (Change change : changes) {
                    // Retaining derived deadline metadata does not introduce another business mutation.
                    if (!change.updateState() || change.deadlineOnly()) { continue; }
                    MutationPlan.CascadePlan plan = compiler.cascadePlan(change.modelType());
                    boolean ancestors = change.ancestorValidation() != AncestorValidation.DISABLED;
                    if (!plan.matches(step.message(), ancestors)) { continue; }
                    collect(change.modelId(), change.modelType(), change.before(), plan, step.message(), ancestors,
                            owners, new LinkedHashSet<>(), 0);
                    // Creation/reparenting may introduce another guarded route even though the old value was absent.
                    collect(change.modelId(), change.modelType(), change.after(), plan, step.message(), ancestors,
                            owners, new LinkedHashSet<>(), 0);
                }
                List<CascadeCall> immediate = new ArrayList<>();
                for (CascadeOwner owner : owners.values()) {
                    for (MutationPlan.Assertion assertion : owner.plan().assertions()) {
                        if (!assertion.selector().canHandle(step.message())) { continue; }
                        CascadeCall call = new CascadeCall(stepIndex, owner.id(), owner.type(), assertion, step.message());
                        (MutationPlan.assertAfterHandler(assertion.handler().method()) ? deferred : immediate).add(call);
                    }
                }
                CascadeCall.byPriority(immediate).forEach(call -> invoke(call, staged, false));
                complete(step);
                stepIndex++;
            }
            attempt.evaluated(attempt.readStateIndex(), reads.keySet(),
                    attempt.readModelIds(io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT), reads, attempt.steps());
            attempt.checkReadBoundary();
        }

        private void complete(CommitAttempt.Step step) {
            for (Change change : step.changes()) {
                staged.compute(change.modelId(), (id, before) -> CommitAttempt.revised(before, change));
            }
        }

        /** The after-handler rules by update, evaluated against the final state. */
        private Map<Integer, CascadeQueue> deferred(Map<String, Class<?>> readTypes) {
            Map<Integer, List<CascadeCall>> calls = new LinkedHashMap<>();
            deferred.forEach(call -> calls.computeIfAbsent(call.step(), ignored -> new ArrayList<>()).add(call));
            Map<Integer, CascadeQueue> result = new LinkedHashMap<>();
            calls.forEach((step, selected) -> result.put(step, new CascadeQueue(
                    this, selected, attempt.staged(), true, new LinkedHashSet<>(), readTypes)));
            return result;
        }

        private void collect(String id, Class<?> type, Object routeValue, MutationPlan.CascadePlan plan,
                             DeserializingMessage message, boolean ancestors, Map<String, CascadeOwner> owners,
                             Set<String> visited, int depth) {
            if (!visited.add(id) || plan.empty()) { return; }
            if (depth >= 256) { throw new IllegalStateException("Cascading assertion ancestry exceeds 256 levels"); }
            if (!plan.assertions().isEmpty()) { owners.putIfAbsent(id, new CascadeOwner(id, type, plan)); }
            if (!ancestors || routeValue == null) { return; }
            for (MutationPlan.CascadeParent parent : plan.parents()) {
                MutationPlan.CascadePlan parentPlan = compiler.cascadePlan(parent.type());
                if (!parentPlan.matches(message, true)) { continue; }
                for (Object parentId : parent.reference().readIds(routeValue)) {
                    if (!parent.type().equals(parent.reference().parentModelType(parentId))) { continue; }
                    String key = parentId.toString();
                    if (visited.contains(key)) { continue; }
                    CommitAttempt context = load(key, parent.type(), staged);
                    Entity<?> entity = context.entity(key);
                    collect(key, parent.type(), entity == null ? null : entity.get(), parentPlan, message, true,
                            owners, visited, depth + 1);
                }
            }
        }

        private CommitAttempt load(String id, Class<?> type, Map<String, Entity<?>> state) {
            CommitAttempt loaded = resolver.resolveValidation(id, type, boundary, state);
            attempt.protectAssertionReads();
            return bind(loaded, state);
        }

        private CommitAttempt bind(CommitAttempt loaded, Map<String, Entity<?>> state) {
            attempt.bindCascadeReads(loaded);
            loaded.targets().forEach(target -> reads.putIfAbsent(target.modelId(), target.modelType()));
            return attempt.withStaged(loaded, state);
        }

        private void invoke(CascadeCall call, Map<String, Entity<?>> state, boolean after) {
            CommitAttempt previous = call.message().getContext(CommitAttempt.class).orElse(null);
            CommitAttempt context = load(call.id(), call.type(), state);
            Entity<?> owner = context.entity(call.id());
            if (owner == null || owner.isEmpty()) { return; }
            if (!after && !attempt.markCascadeInvocation(call.step(), call.id(),
                    call.assertion().handler().method().executable())) { return; }
            var scope = new MutationPlan.AssertionScope(call.message().withPayload(owner.get()),
                    new MutationPlan.AssertionScope(call.message(), null));
            DependencyLoader loader = (message, nestedScope, parameters, current) -> bind(
                    resolver.resolveAssertion(message, nestedScope, parameters, current, state), state);
            try {
                if (!call.assertion().handler().method().modelParameters().isEmpty()) {
                    context = loader.load(call.message(), scope,
                            EntityMetadata.modelParameters(call.assertion().handler().method().executable()), context);
                }
                context.attachTo(call.message());
                HandlerInvoker invoker = call.assertion().handler().matcher().getInvokerOrNull(owner.get(), call.message());
                if (invoker == null) { return; }
                attempt.protectAssertionReads();
                CommitAttempt selected = context;
                call.message().apply(ignored -> CommitAttempt.withGraphReads(selected, () -> {
                    Object result = invoker.invoke();
                    IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
                    visited.put(owner.get(), Boolean.TRUE);
                    reducer.assertResult(result, call.message(), selected, after, visited, 0, loader, scope);
                    return null;
                }));
            } finally {
                if (previous == null) { call.message().withoutContext(CommitAttempt.class); }
                else { previous.attachTo(call.message()); }
            }
        }
    }

    private record CascadeOwner(String id, Class<?> type, MutationPlan.CascadePlan plan) {}
    private record CascadeCall(int step, String id, Class<?> type, MutationPlan.Assertion assertion,
                               DeserializingMessage message) {
        /** Highest priority first; calls with the same priority keep the order in which their owners were found. */
        private static List<CascadeCall> byPriority(List<CascadeCall> calls) {
            return calls.size() < 2 ? calls : calls.stream().sorted(java.util.Comparator.comparingInt(
                    (CascadeCall call) -> call.assertion().priority()).reversed()).toList();
        }
    }
    record CascadeInvocation(String id, Executable method) {}

    private static List<GraphMutation> stagedChanges(Graph<?> graph) {
        Objects.requireNonNull(graph, "graph");
        List<GraphMutation> staged = Graphs.stagedChanges(graph);
        if (!staged.isEmpty()) {
            return staged;
        }
        if (graph.get() != null) {
            throw new IllegalStateException(
                    "Graph has no staged changes; use update() or delete() to stage a change");
        }
        String modelId = Objects.requireNonNull(
                graph.id(), "A staged graph deletion must have a model ID").toString();
        Class<?> modelType = Objects.requireNonNull(
                graph.type(), "A staged graph deletion must have a model type");
        if (!EntityMetadata.of(modelType).isModel()) {
            throw new IllegalStateException(
                    "Staged graph deletion target %s is not an independent @Model"
                            .formatted(modelType.getName()));
        }
        return List.of(new GraphMutation(
                modelId, modelType, graph.revisionStateIndex(), graph.stateIndex(), true, null,
                current -> current.update(ignored -> null)));
    }

    @FunctionalInterface
    private interface DependencyLoader {
        CommitAttempt load(DeserializingMessage message, MutationPlan.AssertionScope scope,
                           EntityMetadata.ExecutableParameters parameters,
                           CommitAttempt context);
    }

    @FunctionalInterface
    interface SubstepResolver {
        /**
         * Passes an update that is about to be applied through event dispatch interception. Returns the update to
         * apply, which may carry a replaced payload, or {@code null} when an interceptor suppressed it.
         */
        default DeserializingMessage interceptEvent(DeserializingMessage update) { return update; }

        default ModelRepository repository() { return null; }
        default MutationPlan.Compiler compiler() { return null; }

        /**
         * Lets an update that an interceptor made of the update of one Model select its own Models, if it does not
         * change a Model of that type, or names another one than that update does.
         */
        default void releaseTarget(DeserializingMessage added, DeserializingMessage source) {}

        /**
         * Returns the boundary at which updates that an apply started can be evaluated. Fails if other Models may have
         * changed after the current boundary, unless a rule already started commits that a repetition would store again.
         * Their reads are then checked for conflicts when the update is committed, like all others.
         */
        default long nestedBoundary(long readStateIndex, boolean startedCommits) { return readStateIndex; }

        default CommitAttempt resolveValidation(String id, Class<?> type, long boundary, Map<String, Entity<?>> values) {
            throw new UnsupportedOperationException("Cascading validation requires Model reads");
        }

        ResolvedSubstep resolve(
                DeserializingMessage message,
                Long readStateIndex,
                Map<String, Entity<?>> staged);

        default ResolvedSubstep resolveAssertion(DeserializingMessage message, CommitAttempt context,
                                                 Map<String, Entity<?>> staged) {
            return resolve(message, context.readStateIndex(), staged);
        }

        default CommitAttempt resolveAssertion(
                DeserializingMessage message, MutationPlan.AssertionScope scope,
                EntityMetadata.ExecutableParameters parameters,
                CommitAttempt context, Map<String, Entity<?>> staged) {
            return context;
        }

        default ResolvedSubstep resolveGraph(
                String modelId,
                Class<?> modelType,
                Long readStateIndex,
                Map<String, Entity<?>> staged) {
            throw new IllegalStateException(
                    "Staged Graph results are not supported by this model commit resolver");
        }

        default void prefetch(
                List<DeserializingMessage> messages,
                long readStateIndex,
                Map<String, Entity<?>> staged) {
        }

    }

    record ResolvedSubstep(
            CommitAttempt context,
            ModelReducer reducer) {
        ResolvedSubstep {
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(reducer, "reducer");
        }
    }

    /**
     * Replays the event for one target Model through the compiled plan's reducer using the supplied attempt
     * context, returning the reconstructed value.
     */
    public static Object replay(
            MutationPlan plan,
            DeserializingMessage event,
            CommitAttempt context,
            String targetModelId) {
        return plan.reducer().replay(event, context, targetModelId);
    }

    /** Replays with late-bound embedded dependencies at the stored event's historical boundary. */
    public static Object replay(
            MutationPlan plan, DeserializingMessage event, CommitAttempt context, String targetModelId,
            java.util.function.BiFunction<MutationPlan.Resolution, CommitAttempt, CommitAttempt> dependencies) {
        return plan.reducer().replay(event, context, targetModelId,
                (message, scope, parameters, current) -> dependencies.apply(
                        MutationPlan.bind(message, parameters, scope, current, List.of()), current));
    }

    private record PendingSubstep(
            DeserializingMessage message,
            GraphMutation stagedChange,
            InterceptionPhase interceptionPhase, boolean asserted, RetainedInput retainedInput, boolean check) {
        private PendingSubstep(DeserializingMessage message, GraphMutation stagedChange, InterceptionPhase phase) {
            this(message, stagedChange, phase, false, null, false);
        }

        private PendingSubstep(DeserializingMessage message, RetainedInput retainedInput) {
            this(message, null, InterceptionPhase.NONE, false, retainedInput, false);
        }
    }

    private enum InterceptionPhase {
        PAYLOAD,
        MODEL,
        NONE;

        private InterceptionPhase next() {
            return this == PAYLOAD ? MODEL : NONE;
        }
    }

    private enum Mode {
        APPLY(InterceptionPhase.PAYLOAD, true, true),
        ASSERT(InterceptionPhase.PAYLOAD, true, true),
        REAPPLY(InterceptionPhase.NONE, false, false);

        private final InterceptionPhase interceptionPhase;
        private final boolean stageGraphPayloads;
        private final boolean assertions;

        Mode(
                InterceptionPhase interceptionPhase,
                boolean stageGraphPayloads,
                boolean assertions) {
            this.interceptionPhase = interceptionPhase;
            this.stageGraphPayloads = stageGraphPayloads;
            this.assertions = assertions;
        }
    }

}
