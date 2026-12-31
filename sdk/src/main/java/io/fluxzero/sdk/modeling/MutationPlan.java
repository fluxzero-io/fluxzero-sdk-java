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

import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.PreparedParameterResolver;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.MemberInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.web.WebPayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.TimestampParameterResolver;
import io.fluxzero.sdk.tracking.handling.TriggerParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.SenderIdParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserParameterResolver;

import java.lang.annotation.Annotation;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.handling.HandlerInspector.inspect;
import static io.fluxzero.common.reflection.ReflectionUtils.getGenericPropertyType;
import static io.fluxzero.common.reflection.ReflectionUtils.getPropertyName;
import static io.fluxzero.common.reflection.ReflectionUtils.getPropertyType;
import static java.util.stream.Collectors.toSet;

/**
 * Registered and compiled knowledge for one reachable model mutation payload.
 */
public final class MutationPlan {
    private final Set<Class<?>> modelTypes;
    private final ModelReducer reducer;
    private final TargetPlan targets;
    private final ModelCommitPolicy commitPolicy;
    private final boolean commit;
    private final boolean automatic;

    private MutationPlan(
            ModelReducer reducer,
            TargetPlan targets,
            ModelCommitPolicy commitPolicy,
            boolean commit,
            boolean automatic, Set<Class<?>> modelTypes) {
        this.modelTypes = Set.copyOf(modelTypes);
        this.reducer = Objects.requireNonNull(reducer, "reducer");
        this.targets = Objects.requireNonNull(targets, "targets");
        this.commitPolicy = Objects.requireNonNull(commitPolicy, "commitPolicy");
        this.commit = commit;
        this.automatic = automatic;
    }

    /**
     * Returns the compiled target-resolution plan for this mutation.
     */
    public TargetPlan targets() {
        return targets;
    }

    ModelReducer reducer() {
        return reducer;
    }

    ModelCommitPolicy commitPolicy() {
        return commitPolicy;
    }

    boolean commit() {
        return commit;
    }

    boolean automatic() {
        return automatic;
    }

    /**
     * Returns whether the reducer has no applicable mutation handlers.
     */
    public boolean empty() {
        return reducer.empty();
    }

    /**
     * Returns whether the reducer supports its direct mutation path.
     */
    public boolean direct() {
        return reducer.direct();
    }

    /**
     * The types that the Model of a target can have according to this plan. Which one is stored is only known once the
     * Model is found.
     */
    List<Class<?>> typesOf(Class<?> targetType) {
        if (Modifier.isFinal(targetType.getModifiers())) { return List.of(targetType); }
        return Stream.concat(Stream.of(targetType), modelTypes.stream().filter(
                type -> type != targetType && targetType.isAssignableFrom(type))).toList();
    }

    /** Whether replay can discover dependencies on concrete embedded subtypes during execution. */
    public boolean requiresReplayDependencies() {
        return reducer.requiresMemberDependencies();
    }

    /** Compiles immutable definition data with application-specific parameter resolvers. */
    public static final class Compiler {
        private final List<ParameterResolver<? super DeserializingMessage>> parameterResolvers;
        private final ConcurrentHashMap<ReplayKey, MutationPlan> replayPlans = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<ReplayKey, ReplayProof> replayProofs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<MemberKey, Boolean> repeatableMembers = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<?>, AssertionPlan> assertionPlans = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<ElementKey, ElementPlan> elementPlans = new ConcurrentHashMap<>();
        // Matchers capture this application's parameter resolvers, unlike central class metadata.
        private final ConcurrentHashMap<Executable, HandlerMatcher<Object, DeserializingMessage>> memberSelectors =
                new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Class<?>, List<CompiledHandler>> memberInterceptors = new ConcurrentHashMap<>();

        // Application-bound matchers capture parameter resolvers; structural metadata stays in EntityMetadata.
        private final ConcurrentHashMap<Class<?>, CascadePlan> cascadePlans = new ConcurrentHashMap<>();

        CascadePlan cascadePlan(Class<?> type) {
            return cascadePlans.computeIfAbsent(type, this::compileCascadePlan);
        }

        private boolean hasCascade(Class<?> type, Set<Class<?>> visiting) {
            if (!visiting.add(type)) { return false; }
            EntityMetadata metadata = EntityMetadata.of(type);
            if (metadata.handlerMethods().stream().anyMatch(MutationPlan::cascades)) { return true; }
            for (EntityMetadata.ParentReference reference : metadata.parentReferences()) {
                if (reference.validateAncestors()) {
                    for (Class<?> parent : reference.parentModelTypes()) {
                        if (hasCascade(parent, visiting)) { return true; }
                    }
                }
            }
            return false;
        }

        private CascadePlan compileCascadePlan(Class<?> type) {
            if (!hasCascade(type, new LinkedHashSet<>())) { return CascadePlan.EMPTY; }
            EntityMetadata metadata = EntityMetadata.of(type);
            List<Assertion> own = compileHandlers(metadata.handlerMethods().stream()
                    .filter(MutationPlan::cascades).toList()).all().stream()
                    .map(handler -> new Assertion(handler, null, assertionPriority(handler.method()),
                            handler.method().executable().toGenericString(), compileCompatibilityMatcher(handler.method())))
                    .sorted(java.util.Comparator.comparingInt(Assertion::priority).reversed()
                            .thenComparing(Assertion::signature)).toList();
            List<CascadeParent> parents = new ArrayList<>();
            for (EntityMetadata.ParentReference reference : metadata.parentReferences()) {
                if (!reference.validateAncestors()) { continue; }
                for (Class<?> parent : reference.parentModelTypes()) {
                    if (hasCascade(parent, new LinkedHashSet<>())) { parents.add(new CascadeParent(reference, parent)); }
                }
            }
            return new CascadePlan(own, List.copyOf(parents), this);
        }

        private final boolean assertCurrentDefault;
        private final boolean aliasTargets;

        /** Whether this application uses property-aware Model identity selection. */
        public boolean aliasTargets() { return aliasTargets; }

        public Compiler(List<ParameterResolver<? super DeserializingMessage>> parameterResolvers) {
            this(parameterResolvers, ApplicationProperties.assertCurrent());
        }

        /** Creates application-bound plans with the already resolved interceptor validation default. */
        public Compiler(List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                        boolean assertCurrentDefault) {
            this(parameterResolvers, assertCurrentDefault, false);
        }

        /** Creates application-bound plans with resolved validation and identity-selection defaults. */
        public Compiler(List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                        boolean assertCurrentDefault, boolean aliasTargets) {
            this.assertCurrentDefault = assertCurrentDefault;
            this.aliasTargets = aliasTargets;
            List<ParameterResolver<? super DeserializingMessage>> resolvers =
                    new ArrayList<>(parameterResolvers.size() + 1);
            if (parameterResolvers.stream().noneMatch(EntityParameterResolver.class::isInstance)) {
                @SuppressWarnings("unchecked")
                ParameterResolver<? super DeserializingMessage> modelResolver =
                        (ParameterResolver<? super DeserializingMessage>) (ParameterResolver<?>)
                                new EntityParameterResolver();
                resolvers.add(modelResolver);
            }
            resolvers.addAll(parameterResolvers);
            this.parameterResolvers = List.copyOf(resolvers);
        }

        boolean assertCurrent(InterceptApply annotation) {
            return annotation != null && annotation.assertCurrent().enabled(assertCurrentDefault);
        }

        HandlerPlan compileHandlers(Collection<EntityMetadata.HandlerMethod> selectedHandlers) {
            return compileHandlers(selectedHandlers, null);
        }

        /** @param entityTypes the types of the Models and members that take part, or {@code null} if not all are known */
        HandlerPlan compileHandlers(Collection<EntityMetadata.HandlerMethod> selectedHandlers,
                                    Collection<Class<?>> entityTypes) {
            @SuppressWarnings("unchecked")
            List<EntityMetadata.HandlerMethod> handlers = selectedHandlers instanceof List<?> list
                    ? (List<EntityMetadata.HandlerMethod>) list : List.copyOf(selectedHandlers);
            return new HandlerPlan(handlers, this, entityTypes);
        }

        ModelReducer compileReducer(
                Collection<EntityMetadata.HandlerMethod> selectedHandlers,
                Class<?> payloadType) {
            return compileReducer(selectedHandlers, payloadType, referencedModelTypes(payloadType));
        }

        private ModelReducer compileReducer(
                Collection<EntityMetadata.HandlerMethod> selectedHandlers, Class<?> payloadType,
                Collection<Class<?>> assertionModels) {
            return compileReducer(selectedHandlers, payloadType, assertionModels, List.of());
        }

        private ModelReducer compileReducer(
                Collection<EntityMetadata.HandlerMethod> selectedHandlers, Class<?> payloadType,
                Collection<Class<?>> assertionModels, List<EmbeddedModelPlan> embedded) {
            @SuppressWarnings("unchecked")
            List<EntityMetadata.HandlerMethod> handlers = selectedHandlers instanceof List<?> list
                    ? (List<EntityMetadata.HandlerMethod>) list : List.copyOf(selectedHandlers);
            List<AssertionField> fields = new ArrayList<>();
            EntityMetadata.of(payloadType).assertionFields().forEach(field ->
                    fields.add(new AssertionField(field, null)));
            LinkedHashSet<Class<?>> modelTypes = new LinkedHashSet<>(assertionModels);
            handlers.forEach(handler -> {
                if (handler.receiverModelType() != null) {
                    modelTypes.add(handler.receiverModelType());
                }
                modelTypes.addAll(handler.targetModelTypes());
                handler.modelParameters().forEach(parameter -> modelTypes.add(parameter.modelType()));
            });
            modelTypes.forEach(type -> EntityMetadata.of(type).assertionFields().forEach(field ->
                    fields.add(new AssertionField(field, type))));
            // The results can have methods of their own, which can use other Models.
            boolean elements = handlers.stream().anyMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY
                    && handler.receiverModelType() == null && (handler.collectionApplyResult() || handler.dynamicApplyResult()
                    || handler.targetModelTypes().stream().anyMatch(type -> !Modifier.isFinal(type.getModifiers())
                                                                            || !elementPlan(type, payloadType).empty())));
            DirectSingleTargetApply direct = !elements && embedded.isEmpty() && handlers.size() == 1 && fields.isEmpty()
                    ? directSingleTargetApply(handlers.getFirst(), payloadType) : null;
            Set<Class<?>> entityTypes = new LinkedHashSet<>(modelTypes);
            embedded.forEach(plan -> entityTypes.addAll(EmbeddedModelPlan.possibleTypes(plan.rootType())));
            return new ModelReducer(compileHandlers(handlers, entityTypes), direct, fields, this, embedded, elements);
        }

        AssertionPlan assertions(Class<?> type) {
            return assertionPlans.computeIfAbsent(type, key -> {
                EntityMetadata metadata = EntityMetadata.of(key);
                HandlerPlan methods = compileHandlers(metadata.handlerMethods().stream()
                        .filter(handler -> handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL).toList());
                List<AssertionField> fields = metadata.assertionFields().stream()
                        .map(field -> new AssertionField(field, null)).toList();
                return new AssertionPlan(
                        prepareAssertions(MutationPlan.assertions(methods.all(), fields, false)),
                        prepareAssertions(MutationPlan.assertions(methods.all(), fields, true)));
            });
        }

        /**
         * Returns the methods a Model contributes for one of its own instances that a payload-side apply returned
         * without the payload identifying it, as with collection results and a Model that was reached as a parent.
         */
        ElementPlan elementPlan(Class<?> type, Class<?> payloadType) {
            return elementPlans.computeIfAbsent(new ElementKey(type, payloadType), key -> {
                EntityMetadata metadata = EntityMetadata.of(key.type());
                if (!metadata.isModel()) {
                    return ElementPlan.EMPTY;
                }
                List<EntityMetadata.HandlerMethod> own = metadata.handlerMethods().stream()
                        .filter(handler -> handler.receiverModelType() != null && !cascades(handler))
                        .filter(handler -> EntityMetadata.acceptsPayload(handler, key.payloadType())).toList();
                List<CompiledHandler> rules = compileHandlers(own.stream()
                        .filter(handler -> handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL).toList()).all();
                List<AssertionField> fields = metadata.assertionFields().stream()
                        .map(field -> new AssertionField(field, null)).toList();
                List<CompiledHandler> applies = compileHandlers(own.stream()
                        .filter(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY
                                           && handler.hasApplyResult()).toList()).all();
                return applies.isEmpty() && rules.isEmpty() && fields.isEmpty() ? ElementPlan.EMPTY : new ElementPlan(
                        applies, new AssertionPlan(
                                prepareAssertions(MutationPlan.assertions(rules, fields, false)),
                                prepareAssertions(MutationPlan.assertions(rules, fields, true))));
            });
        }

        private record ElementKey(Class<?> type, Class<?> payloadType) {
        }

        private List<Assertion> prepareAssertions(List<Assertion> assertions) {
            return assertions.stream().map(assertion -> {
                if (assertion.handler() == null || assertion.handler().method().modelParameters().isEmpty()) {
                    return assertion;
                }
                // Select against the application's non-Model resolvers before loading late Model dependencies.
                return new Assertion(assertion.handler(), assertion.field(), assertion.priority(), assertion.signature(),
                                     compileCompatibilityMatcher(assertion.handler().method()));
            }).toList();
        }

        private HandlerMatcher<Object, DeserializingMessage> compileMatcher(
                EntityMetadata.HandlerMethod handler, Collection<Class<?>> entityTypes) {
            UnusableHandler unusable = unusable(handler, entityTypes);
            return unusable == null ? compileMatcher(handler, parameterResolvers) : unusable;
        }

        /** Returns why the method can never be called, or {@code null} if that is possible for some update. */
        UnusableHandler unusable(EntityMetadata.HandlerMethod handler, Collection<Class<?>> entityTypes) {
            Executable executable = handler.executable();
            Set<Parameter> models = EntityMetadata.modelParameters(executable).parameters().keySet();
            // Without the types that take part, the method can also belong to a value in the update or in a Model.
            boolean ofUpdate = !handler.modelHandler() && entityTypes != null && entityTypes.stream().noneMatch(
                    type -> executable.getDeclaringClass().isAssignableFrom(type));
            // Only the update itself can be the value of these parameters, so it needs to have all of these types.
            List<Class<?>> updateTypes = new ArrayList<>();
            if (ofUpdate) { updateTypes.add(executable.getDeclaringClass()); }
            for (Parameter parameter : executable.getParameters()) {
                Class<?> type = parameter.getType();
                if (models.contains(parameter) || supplies(parameter, handler, entityTypes)) { continue; }
                if (updateTypes.stream().anyMatch(other -> !canBeBoth(type, other))) {
                    return new UnusableHandler(handler, parameter, List.copyOf(updateTypes),
                                               compileMatcher(handler, parameterResolvers));
                }
                updateTypes.add(type);
            }
            return null;
        }

        /** Whether the parameter can have another value than the update. */
        private boolean supplies(Parameter parameter, EntityMetadata.HandlerMethod handler,
                                 Collection<Class<?>> entityTypes) {
            Class<?> type = parameter.getType();
            // A method of the update can also be for a legacy aggregate, of which the types are not known here.
            boolean unknownEntities = entityTypes == null || entityTypes.contains(Object.class) || !handler.modelHandler();
            if (Entity.class.isAssignableFrom(type) || unknownEntities && canBeEntity(type) || entityTypes != null
                    && entityTypes.stream().anyMatch(entity -> entity != Object.class && canBeBoth(entity, type))) {
                return true;
            }
            Executable executable = parameter.getDeclaringExecutable();
            Annotation annotation = ReflectionUtils.getAnnotation(executable, annotationType(handler.kind())).orElse(null);
            return parameterResolvers.stream()
                    .filter(resolver -> resolver.getClass() != EntityParameterResolver.class
                                        && resolver.getClass() != PayloadParameterResolver.class
                                        && resolver.getClass() != WebPayloadParameterResolver.class)
                    .anyMatch(resolver -> resolver.mayApply(executable, executable.getDeclaringClass())
                                          && resolver.mayApply(parameter, annotation, executable.getDeclaringClass())
                                          && (resolves(resolver, parameter, annotation)
                                              || resolver instanceof PreparedParameterResolver<?>));
        }

        /** Whether the resolver knows this parameter. One that says itself what it matches can fail for others. */
        private static boolean resolves(ParameterResolver<? super DeserializingMessage> resolver, Parameter parameter,
                                        Annotation annotation) {
            try {
                return resolver.resolve(parameter, annotation) != null;
            } catch (RuntimeException unknownParameter) {
                return false;
            }
        }

        private static boolean canBeEntity(Class<?> type) {
            return !type.isPrimitive() && !type.isArray() && !type.getName().startsWith("java.");
        }

        private static boolean canBeBoth(Class<?> left, Class<?> right) {
            return EntityMetadata.compatibleTypes(left, right)
                   || left.isInterface() && !Modifier.isFinal(right.getModifiers())
                   || right.isInterface() && !Modifier.isFinal(left.getModifiers());
        }

        private HandlerMatcher<Object, DeserializingMessage> compileCompatibilityMatcher(
                EntityMetadata.HandlerMethod handler) {
            var models = EntityMetadata.modelParameters(handler.executable()).parameters();
            List<ParameterResolver<? super DeserializingMessage>> resolvers = new ArrayList<>();
            resolvers.add((parameter, annotation) -> models.containsKey(parameter) ? message -> null : null);
            resolvers.addAll(parameterResolvers);
            return compileMatcher(handler, resolvers);
        }

        boolean selectsMember(EntityMetadata.HandlerMethod method, DeserializingMessage message) {
            return memberSelectors.computeIfAbsent(method.executable(), ignored -> compileCompatibilityMatcher(method))
                    .canHandle(message);
        }

        List<CompiledHandler> memberInterceptors(Class<?> type) {
            return memberInterceptors.computeIfAbsent(type, key -> compileHandlers(EntityMetadata.of(key)
                    .handlerMethods().stream().filter(method -> method.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY)
                    .toList()).all());
        }

        private HandlerMatcher<Object, DeserializingMessage> compileMatcher(
                EntityMetadata.HandlerMethod handler,
                List<ParameterResolver<? super DeserializingMessage>> resolvers) {
            return inspect(
                    handler.executable().getDeclaringClass(), List.of(handler.executable()), resolvers,
                    HandlerConfiguration.<DeserializingMessage>builder()
                            .methodAnnotation(annotationType(handler.kind()))
                            .messageFilter(new io.fluxzero.sdk.tracking.handling.PayloadFilter())
                            .build());
        }

        private static Class<? extends java.lang.annotation.Annotation> annotationType(
                EntityMetadata.HandlerKind kind) {
            return switch (kind) {
                case APPLY -> Apply.class;
                case ASSERT_LEGAL -> AssertLegal.class;
                case INTERCEPT_APPLY -> InterceptApply.class;
            };
        }

        /**
         * Returns the cached replay plan for the supplied payload and Model types, compiling it on first use.
         */
        public MutationPlan compileReplay(Class<?> payloadType, Class<?> modelType) {
            return replayPlans.computeIfAbsent(
                    new ReplayKey(payloadType, modelType), this::compileReplay);
        }

        private MutationPlan compileReplay(ReplayKey key) {
            LinkedHashSet<EntityMetadata.HandlerMethod> selected = new LinkedHashSet<>();
            EntityMetadata.of(key.payloadType()).applyMethods().stream()
                    .filter(handler -> handler.dynamicApplyResult()
                                       || handler.targetModelTypes().stream()
                                               .anyMatch(target -> EntityMetadata.compatibleTypes(
                                                       target, key.modelType())))
                    .forEach(selected::add);
            EntityMetadata.of(key.modelType()).applyMethods().stream()
                    .filter(handler -> EntityMetadata.acceptsPayload(handler, key.payloadType()))
                    .forEach(selected::add);
            List<EntityMetadata.HandlerMethod> handlers = List.copyOf(selected);
            List<EmbeddedModelPlan> embedded = EmbeddedModelPlan.compileReplay(key.payloadType(), key.modelType());
            DirectSingleTargetApply direct = embedded.isEmpty() && handlers.size() == 1
                    && handlers.getFirst().targetModelTypes().size() == 1
                    && EntityMetadata.compatibleTypes(
                            handlers.getFirst().targetModelTypes().getFirst(), key.modelType())
                    ? directSingleTargetApply(handlers.getFirst(), key.payloadType()) : null;
            return new MutationPlan(
                    new ModelReducer(compileHandlers(handlers), direct, List.of(), this, embedded, false),
                    compile(key.payloadType(), handlers, List.of(), embedded, true),
                    ModelCommitPolicy.SYNC_AFTER_HANDLER, !handlers.isEmpty() || !embedded.isEmpty(), false, Set.of());
        }

        private record ReplayKey(Class<?> payloadType, Class<?> modelType) {
        }

        /** Whether replay gives the applies that made this change through a Graph the same Models. */
        boolean replaySelects(DeserializingMessage message, MutationPlan plan, ModelPipeline.ExplicitModelTarget graphTarget,
                              Change change, Map<String, String> aliasBindings) {
            Class<?> type = change.after() == null ? change.beforeType() : change.after().getClass();
            MutationPlan replay = compileReplay(message.getPayloadClass(), type);
            if (replay.empty() || replay.direct()) { return true; }
            // The applies of a member select their Models by the IDs in the update, unless the Graph replaced them.
            AssertionScope scope = new AssertionScope(message, null);
            List<String> replaced = plan.targets().replacedByGraph(graphTarget);
            List<ResolvedModel> models = new ArrayList<>();
            List<ResolvedModel> unqualified = new ArrayList<>();
            for (EntityMetadata.ModelParameter parameter : replay.reducer().embedded().stream()
                    .flatMap(member -> member.methods().stream())
                    .flatMap(method -> method.modelParameters().stream()).toList()) {
                DirectReferences replayed = directReferences(message, parameter);
                if (!replayed.present()) { continue; }
                if (!replayed.equals(scope.references(parameter, replaced))) { return false; }
                (parameter.collectionWrapped() ? replayed.modelIds() : Stream.ofNullable(replayed.modelId()).toList())
                        .forEach(id -> models.add(new ResolvedModel(id, parameter.modelType(), Access.READ_ONLY, List.of(
                                Objects.requireNonNullElse(parameter.associationProperty(),
                                                           EntityMetadata.of(parameter.modelType()).entityIdName())))));
            }
            Resolution selected = plan.targets().resolve(message, graphTarget, true);
            // Models that were selected by an alias, with the owner that is stored with the event.
            Map<EntityMetadata.ModelParameter, DirectReferences> aliases = new HashMap<>();
            selected.aliasTargets().forEach(alias -> aliases.put(alias.parameter(), DirectReferences.scalar(aliasBindings.get(
                    alias.modelType().getName() + ":" + alias.values().getFirst().property().property().name()))));
            DeserializingMessage stored = aliasBindings.isEmpty() ? message : message.withMetadata(
                    message.getMetadata().with(ModelEventMetadata.ALIAS_BINDINGS,
                                               JsonUtils.asJson(aliasBindings)));
            try {
                Resolution replayed = replay.targets().resolveReplay(
                        stored, new ResolvedModel(change.modelId(), type, Access.READ_WRITE, List.of()));
                models.addAll(replayed.models());
                Stream.concat(replay.reducer().embedded().stream().map(EmbeddedModelPlan::rootType),
                              replay.reducer().handlerMethods().stream()
                                      .map(EntityMetadata.HandlerMethod::receiverModelType).filter(Objects::nonNull))
                        .forEach(receiver -> unqualified.add(
                                new ResolvedModel(change.modelId(), receiver, Access.READ_WRITE, List.of())));
                replayed.references().forEach((parameter, reference) -> {
                    if (parameter.associationProperty() == null && reference.modelId() != null) {
                        unqualified.add(new ResolvedModel(
                                reference.modelId(), parameter.modelType(), Access.READ_ONLY, List.of()));
                    }
                });
                return selected.ancestorDependencies().containsAll(replayed.ancestorDependencies())
                       && replayed.references().entrySet().stream().allMatch(entry -> entry.getValue().equals(
                               selected.references().getOrDefault(entry.getKey(), aliases.getOrDefault(entry.getKey(),
                                       // Without a property for it, the Graph selected this Model.
                                       DirectReferences.scalar(graphTarget.modelId())))))
                       // Without an association, replay uses the Model that the ID property names, or else the only one.
                       && unqualified.stream().allMatch(expected -> {
                           String id = EntityMetadata.of(expected.modelType()).entityIdName();
                           List<ResolvedModel> possible = models.stream().filter(model ->
                                   EntityMetadata.compatibleTypes(expected.modelType(), model.modelType())).toList();
                           List<ResolvedModel> named = possible.stream()
                                   .filter(model -> model.sourceProperties().contains(id)).toList();
                           return (named.isEmpty() ? possible : named).stream().map(ResolvedModel::modelId).distinct()
                                   .toList().equals(List.of(expected.modelId()));
                       });
            } catch (RuntimeException unresolvable) {
                return false;
            }
        }

        /** Returns what replaying the payload on a Model of this concrete type is certain to repeat. */
        ReplayProof replayProof(Class<?> payloadType, Class<?> modelType) {
            return replayProofs.computeIfAbsent(new ReplayKey(payloadType, modelType), this::compileReplayProof);
        }

        private ReplayProof compileReplayProof(ReplayKey key) {
            Executable apply = null;
            boolean bound = true, revisionVisible = false;
            Map<Class<?>, MutationPlan> replays = new LinkedHashMap<>();
            // A Model can also be loaded, and then replayed, as one of its supertypes.
            for (Class<?> type : EntityMetadata.modelTypes(key.modelType())) {
                MutationPlan replay = compileReplay(key.payloadType(), type);
                List<EntityMetadata.HandlerMethod> handlers = replay.reducer.handlerMethods();
                List<EmbeddedModelPlan> embedded = replay.reducer.embedded();
                boolean memberApplies = embedded.stream().anyMatch(plan -> !plan.methods().isEmpty());
                if (handlers.isEmpty() ? embedded.size() != 1 : handlers.size() != 1 || memberApplies
                        || !repeatable(handlers.getFirst(), key.payloadType())) {
                    return ReplayProof.NONE;
                }
                Executable selected = handlers.isEmpty() ? null : handlers.getFirst().executable();
                if (!replays.isEmpty() && !Objects.equals(apply, selected)) { return ReplayProof.NONE; }
                apply = selected;
                revisionVisible |= selected == null ? embedded.getFirst().methods().stream()
                                .flatMap(method -> Arrays.stream(method.executable().getParameterTypes()))
                                .anyMatch(input -> Entity.class.isAssignableFrom(input) || Graph.class.isAssignableFrom(input))
                        : handlers.getFirst().modelParameters().stream()
                                .anyMatch(EntityMetadata.ModelParameter::graphWrapped);
                bound &= replay.direct() || replay.targets.replaysOnly(type);
                replays.put(type, replay);
            }
            return new ReplayProof(apply, bound, revisionVisible, Collections.unmodifiableMap(replays));
        }

        private boolean repeatable(EntityMetadata.HandlerMethod handler, Class<?> payloadType) {
            Set<Parameter> models = EntityMetadata.modelParameters(handler.executable()).parameters().keySet();
            return Arrays.stream(handler.executable().getParameters()).allMatch(
                    parameter -> models.contains(parameter) || fromMessage(parameter, payloadType));
        }

        /**
         * Whether replay takes the parameter from the stored event as well. The metadata, also of a complete message,
         * has more entries by then, and what an application's own resolver supplies is unknown. A user that does not
         * come from the message is noted when it is supplied.
         */
        private boolean fromMessage(Parameter parameter, Class<?> payloadType) {
            Class<?> type = parameter.getType();
            return type.isAssignableFrom(payloadType) && type != Object.class && !HasMessage.class.isAssignableFrom(type)
                   || (type == Instant.class || type == Clock.class || User.class.isAssignableFrom(type))
                      && suppliedBySdk(parameter)
                   || parameterResolvers.stream().anyMatch(resolver -> resolver instanceof SenderIdParameterResolver
                                                                       && resolver.isContextParameter(parameter));
        }

        /** Whether no resolver of the application, which come before those of the SDK, supplies this parameter. */
        private boolean suppliedBySdk(Parameter parameter) {
            Annotation apply = parameter.getDeclaringExecutable().getAnnotation(Apply.class);
            for (ParameterResolver<? super DeserializingMessage> resolver : parameterResolvers) {
                Class<?> type = resolver.getClass();
                if (type == UserParameterResolver.class || type == TriggerParameterResolver.class
                    || type == TimestampParameterResolver.class) { return true; }
                if (type != EntityParameterResolver.class
                    && resolver.mayApply(parameter, apply, parameter.getDeclaringExecutable().getDeclaringClass())
                    && resolves(resolver, parameter, apply)) { return false; }
            }
            return true;
        }

        /** Whether replay supplies the same parameters to an apply of a {@code @Member} of the given Model type. */
        boolean repeatableMember(Executable executable, Class<?> payloadType, Class<?> rootType) {
            return repeatableMembers.computeIfAbsent(new MemberKey(executable, payloadType, rootType), key ->
                    Arrays.stream(executable.getParameters()).allMatch(parameter -> fromMessage(parameter, payloadType)
                            || Entity.class.isAssignableFrom(parameter.getType())
                            || Graph.class.isAssignableFrom(parameter.getType())
                            || EmbeddedModelPlan.entityTypes(rootType).stream().anyMatch(
                                    type -> EntityMetadata.compatibleTypes(type, parameter.getType()))));
        }

        private record MemberKey(Executable executable, Class<?> payloadType, Class<?> rootType) {
        }

    }

    public record DirectSingleTargetApply(MemberInvoker invoker, boolean receiver) {
    }

    /**
     * What replaying one payload type on one concrete Model type is certain to repeat.
     *
     * @param apply           the only apply that replay runs, or null if replay only runs the applies of members
     * @param bound           whether every value that replay injects is the replayed Model, whatever the payload holds
     * @param revisionVisible whether the apply can see the revision of its Model and not only its value
     * @param replays         the replay plan for each type that the Model can be loaded as
     */
    record ReplayProof(Executable apply, boolean bound, boolean revisionVisible,
                       Map<Class<?>, MutationPlan> replays) {
        private static final ReplayProof NONE = new ReplayProof(null, false, false, Map.of());

        /** Whether replay runs exactly this apply; null stands for the applies of the Model's members. */
        boolean repeats(Executable apply) {
            return !replays.isEmpty() && Objects.equals(apply, this.apply);
        }

        /** Whether replay of this message selects no other Model than the given one. */
        boolean selectsOnly(DeserializingMessage message, String modelId) {
            try {
                for (Map.Entry<Class<?>, MutationPlan> replay : replays.entrySet()) {
                    Resolution resolution = replay.getValue().targets.resolveReplay(
                            message, new ResolvedModel(modelId, replay.getKey(), Access.READ_WRITE, List.of()));
                    if (resolution.models().size() != 1 || !resolution.models().getFirst().modelId().equals(modelId)
                        || resolution.hasAncestorDependencies() || !resolution.aliasTargets().isEmpty()) {
                        return false;
                    }
                }
                return true;
            } catch (RuntimeException unresolvable) {
                // Replay would fail in the same way, so it needs the outcome.
                return false;
            }
        }
    }


    static DirectSingleTargetApply directSingleTargetApply(
            EntityMetadata.HandlerMethod handler,
            Class<?> payloadType) {
        if (handler.kind() != EntityMetadata.HandlerKind.APPLY
            || handler.targetModelTypes().size() != 1
            || handler.collectionApplyResult()
            || handler.dynamicApplyResult()
            || !handler.modelParameters().isEmpty()
            || handler.executable().getParameterCount() != 1) {
            return null;
        }
        Executable executable = handler.executable();
        java.lang.reflect.Parameter parameter = executable.getParameters()[0];
        if (parameter.getAnnotations().length != 0
            || !parameter.getType().isAssignableFrom(payloadType)) {
            return null;
        }
        boolean receiver = !(executable instanceof Constructor<?>)
                           && !Modifier.isStatic(executable.getModifiers());
        if (receiver && handler.receiverModelType() == null) {
            return null;
        }
        return new DirectSingleTargetApply(
                ReflectionUtils.getTypeMetadata(executable.getDeclaringClass()).invoker(executable, true),
                receiver);
    }

    static record HandlerPlan(
            List<CompiledHandler> all,
            HandlerPhase payload,
            HandlerPhase model) {
        static final HandlerPlan EMPTY = new HandlerPlan(
                List.of(), HandlerPhase.EMPTY, HandlerPhase.EMPTY);

        private HandlerPlan(List<EntityMetadata.HandlerMethod> handlers, Compiler compiler,
                            Collection<Class<?>> entityTypes) {
            this(handlers.stream().map(handler -> {
                validateApplyResult(handler);
                return new CompiledHandler(
                        handler, compiler.compileMatcher(handler, entityTypes),
                        EffectOverrides.of(handler.executable()),
                        handler.kind() == EntityMetadata.HandlerKind.APPLY
                                ? compiler.compileCompatibilityMatcher(handler) : null,
                        ApplyCompatibility.of(handler));
            }).toList());
        }

        private HandlerPlan(List<CompiledHandler> handlers) {
            this(List.copyOf(handlers),
                 new HandlerPhase(handlers.stream()
                                          .filter(handler -> !handler.method().modelHandler()).toList()),
                 new HandlerPhase(handlers.stream()
                                          .filter(handler -> handler.method().modelHandler()).toList()));
        }

        List<EntityMetadata.HandlerMethod> methods() {
            return all.stream().map(CompiledHandler::method).toList();
        }

        CompiledHandler singleApply() {
            return payload.applies().isEmpty()
                    ? model.applies().getFirst() : payload.applies().getFirst();
        }
    }

    /**
     * A method that no update can call, as nothing supplies one of its parameters. An update that such a method was
     * written for is refused, as it would otherwise be accepted without its rule or change.
     *
     * @param updateTypes the types that the update already has to have, which the parameter does not fit
     */
    record UnusableHandler(EntityMetadata.HandlerMethod method, Parameter parameter, List<Class<?>> updateTypes,
                           HandlerMatcher<Object, DeserializingMessage> matcher)
            implements HandlerMatcher<Object, DeserializingMessage> {
        private static final io.fluxzero.sdk.tracking.handling.PayloadFilter FILTER =
                new io.fluxzero.sdk.tracking.handling.PayloadFilter();

        @Override
        public boolean canHandle(DeserializingMessage message) {
            if (matcher.canHandle(message)) { return true; }
            Class<?> payloadType = message.getPayloadClass();
            // Stored events were accepted without this method.
            if (!Entity.isLoading() && updateTypes.stream().allMatch(type -> type.isAssignableFrom(payloadType))
                && FILTER.test(message, method.executable(), Compiler.annotationType(method.kind()),
                               method.executable().getDeclaringClass())) {
                throw new IllegalStateException(
                        "Invalid @%s method %s: nothing can supply its parameter of type %s".formatted(
                                Compiler.annotationType(method.kind()).getSimpleName(),
                                method.executable().toGenericString(), parameter.getType().getName()));
            }
            return false;
        }

        @Override
        public Stream<Executable> matchingMethods(DeserializingMessage message) {
            return canHandle(message) ? matcher.matchingMethods(message) : Stream.empty();
        }

        @Override
        public Optional<HandlerInvoker> getInvoker(Object target, DeserializingMessage message) {
            return canHandle(message) ? matcher.getInvoker(target, message) : Optional.empty();
        }
    }

    static record HandlerPhase(
            List<CompiledHandler> beforeAssertions,
            List<CompiledHandler> afterAssertions,
            List<CompiledHandler> applies,
            List<CompiledHandler> interceptors) {
        private static final HandlerPhase EMPTY = new HandlerPhase(
                List.of(), List.of(), List.of(), List.of());

        private HandlerPhase(List<CompiledHandler> handlers) {
            this(select(handlers, EntityMetadata.HandlerKind.ASSERT_LEGAL, false),
                 select(handlers, EntityMetadata.HandlerKind.ASSERT_LEGAL, true),
                 select(handlers, EntityMetadata.HandlerKind.APPLY, null),
                 select(handlers, EntityMetadata.HandlerKind.INTERCEPT_APPLY, null));
        }

        private static List<CompiledHandler> select(
                List<CompiledHandler> handlers,
                EntityMetadata.HandlerKind kind,
                Boolean afterHandler) {
            List<CompiledHandler> result = handlers.stream()
                    .filter(handler -> handler.method().kind() == kind)
                    .filter(handler -> afterHandler == null
                            || assertAfterHandler(handler.method()) == afterHandler)
                    .collect(java.util.stream.Collectors.toList());
            result.sort((left, right) -> kind == EntityMetadata.HandlerKind.ASSERT_LEGAL
                    ? compareAssertions(left.method(), right.method())
                    : compareHandlers(left.method(), right.method()));
            return List.copyOf(result);
        }
    }

    record CompiledHandler(
            EntityMetadata.HandlerMethod method,
            HandlerMatcher<Object, DeserializingMessage> matcher,
            EffectOverrides effect,
            HandlerMatcher<Object, DeserializingMessage> compatibilityMatcher,
            ApplyCompatibility compatibility) {
    }

    record ApplyCompatibility(Class<?> factoryType, List<EntityMetadata.ModelParameter> required, boolean check) {
        static ApplyCompatibility of(EntityMetadata.HandlerMethod handler) {
            if (handler.kind() != EntityMetadata.HandlerKind.APPLY) {
                return null;
            }
            Class<?> factoryType = handler.receiverModelType() == null && !handler.collectionApplyResult()
                                   && !handler.dynamicApplyResult() && handler.targetModelTypes().size() == 1
                    ? handler.targetModelTypes().getFirst() : null;
            if (factoryType != null) {
                Class<?> target = factoryType;
                if (handler.modelParameters().stream().anyMatch(p -> EntityMetadata.compatibleTypes(p.modelType(), target))) {
                    factoryType = null;
                }
            }
            return new ApplyCompatibility(factoryType, handler.modelParameters().stream()
                    .filter(p -> !p.graphWrapped() && !p.collectionWrapped()
                                 && !ReflectionUtils.isNullable(p.parameter())).toList(),
                    !ReflectionUtils.getAnnotation(handler.executable(), Apply.class).orElseThrow()
                            .disableCompatibilityCheck());
        }
    }

    /** Returns the type of the Model without which an {@code @Apply}, or a handler of the Model itself, does not run. */
    private static Class<?> subject(EntityMetadata.HandlerMethod handler, List<Slot> named) {
        if (handler.receiverModelType() != null || handler.kind() != EntityMetadata.HandlerKind.APPLY) {
            return handler.receiverModelType();
        }
        return ApplyCompatibility.of(handler).required().stream()
                .filter(parameter -> named.stream().anyMatch(slot -> slot.parameter == parameter))
                .map(EntityMetadata.ModelParameter::modelType)
                .filter(type -> handler.targetModelTypes().stream().anyMatch(
                        target -> EntityMetadata.compatibleTypes(type, target))).findFirst().orElse(null);
    }

    record AssertionField(EntityMetadata.Property property, Class<?> receiverModelType) {
    }

    static boolean cascades(EntityMetadata.HandlerMethod handler) {
        return handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL && handler.receiverModelType() != null
                && ReflectionUtils.<AssertLegal>getMethodAnnotation(handler.executable(), AssertLegal.class)
                .map(AssertLegal::cascade).orElse(false);
    }

    record CascadeParent(EntityMetadata.ParentReference reference, Class<?> type) {}

    record CascadePlan(List<Assertion> assertions, List<CascadeParent> parents, Compiler compiler) {
        static final CascadePlan EMPTY = new CascadePlan(List.of(), List.of(), null);
        boolean empty() { return assertions.isEmpty() && parents.isEmpty(); }
        boolean matches(DeserializingMessage message, boolean ancestors) {
            return !empty() && matches(message, ancestors, new LinkedHashSet<>());
        }
        private boolean matches(DeserializingMessage message, boolean ancestors, Set<Class<?>> visited) {
            for (Assertion assertion : assertions) {
                if (assertion.selector().canHandle(message)) { return true; }
            }
            if (ancestors) {
                for (CascadeParent parent : parents) {
                    if (visited.add(parent.type())
                        && compiler.cascadePlan(parent.type()).matches(message, true, visited)) { return true; }
                }
            }
            return false;
        }
    }

    record AssertionPlan(List<Assertion> before, List<Assertion> after) {
    }

    /** A Model's own applies and assertions for an instance bound from an apply result instead of the payload. */
    record ElementPlan(List<CompiledHandler> applies, AssertionPlan assertions) {
        static final ElementPlan EMPTY = new ElementPlan(List.of(), new AssertionPlan(List.of(), List.of()));

        boolean empty() {
            return this == EMPTY;
        }
    }

    record Assertion(CompiledHandler handler, AssertionField field, int priority, String signature,
                     HandlerMatcher<Object, DeserializingMessage> selector) {
    }

    static List<Assertion> assertions(
            List<CompiledHandler> handlers, List<AssertionField> fields, boolean after) {
        List<Assertion> result = new ArrayList<>();
        handlers.stream().filter(handler -> handler.method().kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL
                                            && assertAfterHandler(handler.method()) == after)
                .forEach(handler -> result.add(new Assertion(handler, null, assertionPriority(handler.method()),
                                                            handler.method().executable().toGenericString(), null)));
        fields.forEach(field -> {
            AssertLegal annotation = ReflectionUtils.getAnnotationAs(
                    field.property().member(), AssertLegal.class, AssertLegal.class).orElseThrow();
            // Fields delegate to a validation object in both phases; its methods choose their own timing.
            result.add(new Assertion(null, field, annotation.priority(), field.property().member().toString(), null));
        });
        result.sort(java.util.Comparator.comparingInt(Assertion::priority).reversed()
                            .thenComparing(Assertion::signature));
        return List.copyOf(result);
    }

    record EffectOverrides(
            EventPublication publication,
            EventPublicationStrategy strategy,
            ModelConflictPolicy conflict,
            GraphProjectionCompletion graphProjectionCompletion, AncestorValidation ancestorValidation) {
        private static final EffectOverrides NONE = new EffectOverrides(
                EventPublication.DEFAULT, EventPublicationStrategy.DEFAULT,
                ModelConflictPolicy.DEFAULT, GraphProjectionCompletion.DEFAULT, AncestorValidation.DEFAULT);

        static EffectOverrides of(Executable handler) {
            Apply apply = handler == null ? null : handler.getAnnotation(Apply.class);
            return apply == null ? NONE : new EffectOverrides(
                    apply.eventPublication(), apply.publicationStrategy(),
                    apply.conflictPolicy(), apply.graphProjectionCompletion(), apply.ancestorValidation());
        }

        EffectOverrides then(EffectOverrides override) {
            return new EffectOverrides(
                    override.publication != EventPublication.DEFAULT
                            ? override.publication : publication,
                    override.strategy != EventPublicationStrategy.DEFAULT
                            ? override.strategy : strategy,
                    override.conflict != ModelConflictPolicy.DEFAULT
                            ? override.conflict : conflict,
                    override.graphProjectionCompletion != GraphProjectionCompletion.DEFAULT
                            ? override.graphProjectionCompletion : graphProjectionCompletion,
                    override.ancestorValidation != AncestorValidation.DEFAULT
                            ? override.ancestorValidation : ancestorValidation);
        }
    }

    private static void validateApplyResult(EntityMetadata.HandlerMethod handler) {
        if (handler.hasApplyResult() && !handler.dynamicApplyResult()
            && handler.targetModelTypes().size() != 1) {
            throw new IllegalStateException(
                    "Apply %s targets more than one model type".formatted(handler.executable()));
        }
    }

    /**
     * Returns an apply that makes the update unusable for Models because it can only return an unsupported result, or
     * {@code null} if there is none or if another apply handles the update.
     */
    static EntityMetadata.HandlerMethod unsupportedApply(Collection<EntityMetadata.HandlerMethod> handlers) {
        EntityMetadata.HandlerMethod result = null;
        for (EntityMetadata.HandlerMethod handler : handlers) {
            if (handler.kind() != EntityMetadata.HandlerKind.APPLY) {
                continue;
            }
            if (!handler.unsupportedApplyResult()) {
                return null;
            }
            result = result == null ? handler : result;
        }
        return result;
    }

    static List<?> applyResults(EntityMetadata.HandlerMethod handler, Object result) {
        if (!handler.collectionApplyResult() || result instanceof Graph<?>) {
            return Collections.singletonList(result);
        }
        if (result == null) {
            throw new IllegalStateException(
                    "Apply %s returned null instead of a model collection or Graph; use Graph.delete() for deletion"
                            .formatted(handler.executable().toGenericString()));
        }
        if (!(result instanceof Collection<?> values)) {
            throw new IllegalStateException(
                    "Apply %s returned %s instead of a model collection"
                            .formatted(handler.executable().toGenericString(), result.getClass().getName()));
        }
        List<Object> snapshot = new ArrayList<>(values.size());
        int index = 0;
        for (Object value : values) {
            if (value == null) {
                throw new IllegalStateException(
                        "Apply %s returned a null model at collection index %d; return Graphs and use Graph.delete() for deletion"
                                .formatted(handler.executable().toGenericString(), index));
            }
            snapshot.add(value);
            index++;
        }
        return snapshot;
    }

    /** Returns the changes staged on a returned Graph. A Graph without any contributes nothing. */
    static List<GraphMutation> applyResults(EntityMetadata.HandlerMethod handler, Graph<?> result, int resultIndex) {
        String position = handler.collectionApplyResult() ? " at index " + resultIndex : "";
        if (!(result instanceof GraphView<?>)) {
            throw new IllegalStateException("Apply %s returned %s%s, which is not a Graph loaded by Fluxzero".formatted(
                    handler.executable().toGenericString(), result.getClass().getName(), position));
        }
        if (Graphs.isApplyResult(result)) {
            throw new IllegalStateException(
                    "Apply %s returned the result of Graph.apply%s; use Graph.update() or Graph.delete()"
                            .formatted(handler.executable().toGenericString(), position));
        }
        List<GraphMutation> changes = Graphs.stagedChanges(result);
        for (GraphMutation change : changes) {
            if (!EntityMetadata.of(change.modelType()).isModel()) {
                throw new IllegalStateException(
                        "Apply %s returned a Graph%s that changes %s, which is not annotated with @Model".formatted(
                                handler.executable().toGenericString(), position, change.modelType().getName()));
            }
            Class<?> changedType = change.preview() == null ? change.modelType() : change.preview().getClass();
            // Reconstruction finds an apply on the update or on the changed Model, and through its declared types.
            // A change outside these could not be replayed.
            if (handler.modelHandler() && !handler.executable().getDeclaringClass().isAssignableFrom(changedType)) {
                throw new IllegalStateException(
                        "Apply %s of a Model returned a Graph%s that changes %s; declare the @Apply on the update instead"
                                .formatted(handler.executable().toGenericString(), position, changedType.getName()));
            }
            if (!handler.dynamicApplyResult() && !handler.targetModelTypes().getFirst().isAssignableFrom(changedType)) {
                throw new IllegalStateException(
                        "Apply %s returned a Graph%s that changes %s instead of %s; declare Graph<?> to change several types"
                                .formatted(handler.executable().toGenericString(), position,
                                           change.modelType().getName(),
                                           handler.targetModelTypes().getFirst().getName()));
            }
        }
        return changes;
    }

    static Class<?> applyTargetType(
            EntityMetadata.HandlerMethod handler,
            Object result,
            int resultIndex) {
        if (!handler.dynamicApplyResult()) {
            Class<?> targetType = handler.targetModelTypes().getFirst();
            if (result != null && !targetType.isInstance(result)) {
                throw new IllegalStateException(
                        "Apply %s returned %s instead of %s%s".formatted(
                                handler.executable().toGenericString(), result.getClass().getName(),
                                targetType.getName(),
                                handler.collectionApplyResult() ? " at collection index " + resultIndex : ""));
            }
            return targetType;
        }
        if (result == null) {
            throw new IllegalStateException(
                    "Apply %s returned null for a dynamically typed model result"
                            .formatted(handler.executable().toGenericString()));
        }
        EntityMetadata metadata = EntityMetadata.validate(result.getClass());
        if (!metadata.isModel()) {
            throw new IllegalStateException(
                    "Apply %s returned %s%s, which is not annotated with @Model".formatted(
                            handler.executable().toGenericString(), result.getClass().getName(),
                            handler.collectionApplyResult() ? " at collection index " + resultIndex : ""));
        }
        return result.getClass();
    }

    private static int compareHandlers(
            EntityMetadata.HandlerMethod left, EntityMetadata.HandlerMethod right) {
        return left.executable().toGenericString().compareTo(right.executable().toGenericString());
    }

    private static int compareAssertions(
            EntityMetadata.HandlerMethod left, EntityMetadata.HandlerMethod right) {
        int priority = Integer.compare(assertionPriority(right), assertionPriority(left));
        return priority == 0 ? compareHandlers(left, right) : priority;
    }

    private static int assertionPriority(EntityMetadata.HandlerMethod handler) {
        return ReflectionUtils.<AssertLegal>getMethodAnnotation(handler.executable(), AssertLegal.class)
                .map(AssertLegal::priority).orElse(AssertLegal.DEFAULT_PRIORITY);
    }

    static boolean assertAfterHandler(EntityMetadata.HandlerMethod handler) {
        return ReflectionUtils.<AssertLegal>getMethodAnnotation(handler.executable(), AssertLegal.class)
                .map(AssertLegal::afterHandler).orElse(false);
    }

    static Resolution bind(
            DeserializingMessage message,
            EntityMetadata.ExecutableParameters plan) {
        return bind(message, plan, null, Set.of());
    }

    static Resolution bind(DeserializingMessage message, EntityMetadata.ExecutableParameters plan,
                           AssertionScope scope, Collection<String> graphProperties) {
        Map<String, ResolvedModel> targets = new LinkedHashMap<>();
        Set<AncestorDependency> ancestors = new LinkedHashSet<>();
        LinkedHashMap<EntityMetadata.ModelParameter, DirectReferences> references = new LinkedHashMap<>();
        for (EntityMetadata.ModelParameter parameter : plan.values()) {
            DirectReferences direct = scope == null ? directReferences(message, parameter)
                    : scope.references(parameter, graphProperties);
            references.put(parameter, direct);
            if (parameter.collectionWrapped()) {
                if (direct.present()) {
                    direct.modelIds().forEach(id -> merge(targets, new ResolvedModel(
                            id, parameter.modelType(), Access.READ_ONLY,
                            List.of(parameter.associationProperty()))));
                }
            } else if (!direct.present()) {
                ancestors.add(new AncestorDependency(
                        parameter.modelType(), parameter.associationProperty(),
                        plan.executable().toGenericString(),
                        // A handler of a message decides for itself what it does without the ancestor.
                        scope != null && !ReflectionUtils.isNullable(parameter.parameter()), Access.READ_ONLY,
                        ReflectionUtils.getMethodAnnotation(plan.executable(), AssertLegal.class).isPresent(), null));
            } else if (direct.modelId() != null) {
                String source = parameter.associationProperty() == null
                        ? EntityMetadata.of(parameter.modelType()).entityIdName()
                        : parameter.associationProperty();
                // A handler of an event only matches if the Model has the type that it asks for, so any type is loaded.
                boolean anyType = scope == null && EntityParameterResolver.canSkip(message.getMessageType());
                merge(targets, new ResolvedModel(
                        direct.modelId(), anyType ? EntityMetadata.widestModelType(parameter.modelType()) : parameter.modelType(),
                        Access.READ_ONLY, List.of(source)));
            }
        }
        if (!ancestors.isEmpty()) {
            (scope == null ? resolveReferencedModels(message.getPayload()) : scope.ancestorRoots(plan, graphProperties))
                    .forEach(target -> merge(targets, target));
        }
        return new Resolution(
                List.copyOf(targets.values()), List.of(), List.copyOf(ancestors), references);
    }

    /** @param graphProperties the payload properties of an update through a Graph that refer to the Model of that Graph */
    static Resolution bind(DeserializingMessage message, EntityMetadata.ExecutableParameters parameters,
                           AssertionScope scope, CommitAttempt context, Collection<String> graphProperties) {
        Resolution bound = bind(message, parameters, scope, graphProperties);
        boolean scopedAncestors = scope.hasNestedAncestorRoots(parameters);
        LinkedHashMap<String, ResolvedModel> targets = new LinkedHashMap<>();
        if (!scopedAncestors) {
            context.targets().stream().filter(target -> parameters.values().stream().noneMatch(parameter ->
                    EntityMetadata.compatibleTypes(parameter.modelType(), target.modelType())
                    && (parameter.associationProperty() == null
                        || target.sourceProperties().contains(parameter.associationProperty()))
                    && bound.references().get(parameter).present()))
                    .forEach(target -> merge(targets, target));
        }
        bound.models().forEach(target -> merge(targets, target));
        return new Resolution(List.copyOf(targets.values()), List.of(), bound.ancestorDependencies().stream()
                .filter(dependency -> scopedAncestors
                        || context.resolve(dependency.modelType(), dependency.association()) == null)
                .toList(), bound.references());
    }

    /** Nested validators select references per parameter, without replacing the original invocation payload. */
    record AssertionScope(DeserializingMessage message, AssertionScope parent) {
        DirectReferences references(EntityMetadata.ModelParameter parameter, Collection<String> graphProperties) {
            for (AssertionScope scope = this; scope != null; scope = scope.parent) {
                if (scope.parent == null && !parameter.collectionWrapped() && (parameter.associationProperty() == null
                        || graphProperties.contains(parameter.associationProperty()))) {
                    // The update itself is applied to the Model of the Graph, whatever ID it has.
                    var graphTarget = ModelPipeline.ExplicitModelTarget.of(scope.message);
                    if (graphTarget != null && graphTarget.selects(parameter.modelType())) {
                        return DirectReferences.scalar(graphTarget.modelId());
                    }
                }
                ResolvedModel changed = scope.changedModel();
                if (changed != null && !parameter.collectionWrapped()
                    && EntityMetadata.compatibleTypes(parameter.modelType(), changed.modelType())
                    && (parameter.associationProperty() == null || parameter.associationProperty().equals(
                            EntityMetadata.of(changed.modelType()).entityIdName()))) {
                    return DirectReferences.scalar(changed.modelId());
                }
                DirectReferences result = directReferences(scope.message, parameter);
                if (result.present()) {
                    return result;
                }
            }
            return DirectReferences.missing();
        }

        List<ResolvedModel> ancestorRoots(EntityMetadata.ExecutableParameters plan, Collection<String> graphProperties) {
            for (AssertionScope scope = this; scope != null; scope = scope.parent) {
                if (scope.ownsReferences(plan)) {
                    // A declared null reference must not fall back to a different outer ancestor.
                    ResolvedModel changed = scope.changedModel();
                    return changed != null ? List.of(changed) : resolveReferencedModels(
                            scope.message.getPayload(), scope.parent != null ? null
                                    : ModelPipeline.ExplicitModelTarget.of(scope.message), graphProperties);
                }
            }
            return List.of();
        }

        boolean hasNestedAncestorRoots(EntityMetadata.ExecutableParameters plan) {
            for (AssertionScope scope = this; scope.parent != null; scope = scope.parent) {
                if (scope.ownsReferences(plan)) {
                    return true;
                }
            }
            return false;
        }

        /** The Model of a Graph that was changed directly: that Graph is the payload, and has no property that names it. */
        private ResolvedModel changedModel() {
            return parent == null && message.getPayload() instanceof Graph<?> graph && graph.id() != null ? new ResolvedModel(
                    graph.id().toString(), Graphs.modelType(graph), Access.READ_ONLY, List.of()) : null;
        }

        private boolean ownsReferences(EntityMetadata.ExecutableParameters plan) {
            if (changedModel() != null || !referencedModelTypes(message.getPayloadClass()).isEmpty()) {
                return true;
            }
            Object value = payload(message.getPayload());
            if (value == null) {
                return false;
            }
            Payload properties = Payload.of(value.getClass());
            return plan.values().stream().anyMatch(parameter -> parameter.collectionWrapped()
                    ? properties.collection(parameter.modelType(), parameter.associationProperty()) != null
                    : properties.direct(parameter.modelType(), parameter.associationProperty()) != null);
        }
    }

    /** Application-bound definitions invalidated together when model registration changes. */
    static final class Catalog {
        private final Compiler compiler;
        private final AutomaticModelHandling automaticHandling;
        private final CopyOnWriteArrayList<Class<?>> registeredModelTypes = new CopyOnWriteArrayList<>();
        private final CopyOnWriteArrayList<Class<?>> knownModelTypes = new CopyOnWriteArrayList<>();
        private final ConcurrentHashMap<Class<?>, MutationPlan> definitions = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<ExplicitDefinition, MutationPlan> explicitDefinitions = new ConcurrentHashMap<>();
        private volatile CachedDefinition recentDefinition;
        private volatile boolean indexedModelTypesDiscovered;

        Catalog(
                Compiler compiler,
                AutomaticModelHandling automaticHandling) {
            this.compiler = Objects.requireNonNull(compiler, "compiler");
            this.automaticHandling = Objects.requireNonNull(automaticHandling, "automaticHandling");
        }

        List<Class<?>> registeredModelTypes() {
            return List.copyOf(registeredModelTypes);
        }

        List<Class<?>> knownModelTypes() {
            discoverIndexedModelTypes();
            return List.copyOf(knownModelTypes);
        }

        int knownModelTypeCount() {
            discoverIndexedModelTypes();
            return knownModelTypes.size();
        }

        private volatile DeadlineTypes deadlineTypes = new DeadlineTypes(-1, List.of());

        /** Application registration snapshot; structural declarations remain owned by EntityMetadata. */
        List<Class<?>> contextualDeadlineTypes() {
            discoverIndexedModelTypes();
            DeadlineTypes current = deadlineTypes;
            int size = knownModelTypes.size();
            if (current.size() != size) {
                current = new DeadlineTypes(size, knownModelTypes.stream()
                        .filter(t -> EntityMetadata.of(t).deadlines().stream().anyMatch(DeadlinePlan.Declaration::contextual))
                        .toList());
                deadlineTypes = current;
            }
            return current.types();
        }

        private record DeadlineTypes(int size, List<Class<?>> types) {}

        void register(Class<?> modelType) {
            registeredModelTypes.addIfAbsent(modelType);
            knownModelTypes.addIfAbsent(modelType);
            clear();
        }

        /** Adds subtypes that were found in storage. They take part in what is evaluated from then on. */
        void learn(Collection<Class<?>> modelTypes) {
            knownModelTypes.addAllAbsent(modelTypes);
            clear();
        }

        void unregister(Class<?> modelType) {
            registeredModelTypes.remove(modelType);
            clear();
        }

        MutationPlan get(Class<?> payloadType) {
            CachedDefinition recent = recentDefinition;
            if (recent != null && recent.payloadType() == payloadType) {
                return recent.definition();
            }
            MutationPlan result = definitions.computeIfAbsent(payloadType, this::compileDefinition);
            recentDefinition = new CachedDefinition(payloadType, result);
            return result;
        }

        MutationPlan get(Class<?> payloadType, Class<?> explicitType) {
            // The selected Model takes part with its own methods, also when the application did not register it.
            return explicitType == null || !EmbeddedModelPlan.hasMembers(explicitType)
                    && Modifier.isFinal(explicitType.getModifiers()) && EntityMetadata.widestModelType(explicitType) == explicitType
                    && (registeredModelTypes.contains(explicitType) && payload(payloadType).unambiguousIdentity(explicitType) != null
                        || EntityMetadata.of(explicitType).handlerMethods().isEmpty())
                    ? get(payloadType) : explicitDefinitions.computeIfAbsent(
                    new ExplicitDefinition(payloadType, explicitType), key -> compileDefinition(key.payload(), key.root()));
        }

        private record ExplicitDefinition(Class<?> payload, Class<?> root) {}

        private MutationPlan compileDefinition(Class<?> payloadType) {
            return compileDefinition(payloadType, null);
        }

        private MutationPlan compileDefinition(Class<?> payloadType, Class<?> explicitType) {
            List<EntityMetadata.HandlerMethod> handlers = inspectHandlers(payloadType, explicitType);
            List<EntityMetadata.HandlerMethod> applies = handlers.stream()
                    .filter(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY).toList();
            applies.stream().flatMap(handler -> handler.targetModelTypes().stream())
                    .forEach(knownModelTypes::addIfAbsent);
            PlanTraits traits = inspectPlanTraits(payloadType, new LinkedHashSet<>(), explicitType);
            LinkedHashSet<Class<?>> assertionModels = new LinkedHashSet<>();
            referencedModelTypes(payloadType).forEach(type -> assertionModels.addAll(typesOf(type, List.of())));
            registeredModelTypes.stream().filter(type -> !EntityMetadata.of(type).assertionFields().isEmpty())
                    .forEach(assertionModels::add);
            LinkedHashSet<Class<?>> roots = new LinkedHashSet<>(referencedModelTypes(payloadType));
            handlers.forEach(handler -> roots.addAll(handler.targetModelTypes()));
            if (explicitType != null) { roots.add(explicitType); }
            List.copyOf(roots).forEach(root -> roots.addAll(typesOf(root, roots)));
            Set<Class<?>> addressedRoots = Set.copyOf(roots);
            Set<Class<?>> writableRoots = new LinkedHashSet<>(addressedRoots);
            writableRoots.removeIf(root -> !Objects.equals(root, explicitType)
                    && handlers.stream().noneMatch(handler -> handler.targetModelTypes().contains(root))
                    && handlers.stream().anyMatch(handler -> handler.modelParameters().stream()
                            .anyMatch(parameter -> parameter.modelType() == root)));
            registeredModelTypes.stream().filter(type -> !sharesIdentity(payloadType, type, explicitType))
                    .forEach(type -> roots.addAll(typesOf(type, roots)));
            List<EmbeddedModelPlan> embedded = EmbeddedModelPlan.compile(payloadType, roots, addressedRoots, writableRoots);
            boolean writes = embedded.stream().anyMatch(EmbeddedModelPlan::writes);
            LinkedHashSet<ModelCommitPolicy> policies = new LinkedHashSet<>(traits.policies());
            embedded.stream().filter(EmbeddedModelPlan::writes).map(EmbeddedModelPlan::rootType)
                    .map(EntityMetadata::of).map(EntityMetadata::rootConfiguration).flatMap(Optional::stream)
                    .map(EntityMetadata.RootConfiguration::commitPolicy).map(ModelCommitPolicy.class::cast)
                    .map(ModelCommitPolicy::resolve).forEach(policies::add);
            Set<Class<?>> modelTypes = new LinkedHashSet<>(roots);
            handlers.stream().flatMap(handler -> handler.modelParameters().stream()).forEach(
                    parameter -> modelTypes.addAll(typesOf(parameter.modelType(), roots)));
            return new MutationPlan(
                    compiler.compileReducer(handlers, payloadType, assertionModels, embedded),
                    compile(payloadType, handlers, assertionModels, embedded, compiler.aliasTargets),
                    ModelCommitPolicy.merge(policies),
                    traits.commit() || writes, (traits.commit() || embedded.stream()
                            .anyMatch(plan -> plan.methods().stream()
                                    .anyMatch(method -> method.kind() != EntityMetadata.HandlerKind.ASSERT_LEGAL)))
                            && traits.automatic()
                    && embedded.stream().filter(EmbeddedModelPlan::writes).allMatch(plan -> {
                        AutomaticModelHandling rootPolicy = EntityMetadata.of(plan.rootType()).rootConfiguration()
                                .orElseThrow().automaticHandling();
                        List<EntityMetadata.HandlerMethod> memberApplies = plan.methods().stream()
                                .filter(m -> m.kind() == EntityMetadata.HandlerKind.APPLY).toList();
                        if (memberApplies.isEmpty()) {
                            return (rootPolicy == AutomaticModelHandling.DEFAULT ? automaticHandling : rootPolicy)
                                   != AutomaticModelHandling.DISABLED;
                        }
                        return memberApplies.stream()
                                .allMatch(method -> {
                                    AutomaticModelHandling value = ReflectionUtils.getAnnotation(method.executable(), Apply.class)
                                            .orElseThrow().automaticHandling();
                                    if (value == AutomaticModelHandling.DEFAULT) { value = rootPolicy; }
                                    return (value == AutomaticModelHandling.DEFAULT ? automaticHandling : value)
                                           != AutomaticModelHandling.DISABLED;
                                });
                    }), modelTypes);
        }

        private List<EntityMetadata.HandlerMethod> inspectHandlers(Class<?> payloadType) {
            return inspectHandlers(payloadType, null);
        }

        /** Whether a member update has one ID for Models of both types. It then belongs to a Model of the explicit type. */
        private boolean sharesIdentity(Class<?> payloadType, Class<?> type, Class<?> explicitType) {
            if (explicitType == null || type == explicitType) { return false; }
            Payload payload = payload(payloadType);
            Property identity = payload.unambiguousIdentity(type);
            return identity != null && identity.equals(payload.unambiguousIdentity(explicitType));
        }

        /**
         * The known types of the Model that the given type is or belongs to, supertypes first: its widest type, the
         * permitted subtypes of a sealed type, and the registered and given ones.
         */
        private List<Class<?>> typesOf(Class<?> type, Collection<Class<?>> known) {
            Class<?> widest = EntityMetadata.widestModelType(type);
            if (Modifier.isFinal(widest.getModifiers())) { return List.of(widest); }
            Set<Class<?>> result = EntityMetadata.permittedTypes(widest);
            // The subtypes of a type that is not sealed are found through the index of all Models.
            boolean open = result.stream().anyMatch(candidate -> !candidate.isSealed()
                                                                 && !Modifier.isFinal(candidate.getModifiers()));
            Stream.of(List.of(type), open ? knownModelTypes() : List.<Class<?>>of(), registeredModelTypes, known)
                    .flatMap(Collection::stream)
                    .filter(widest::isAssignableFrom).forEach(result::add);
            return result.stream().sorted(Comparator.comparingInt(
                    candidate -> EntityMetadata.modelTypes(candidate).size())).toList();
        }

        /** Whether invoking a method on a supertype already invokes the method that the subtype inherits or overrides. */
        private static boolean includes(EntityMetadata.HandlerMethod selected, EntityMetadata.HandlerMethod other) {
            if (selected.kind() != other.kind() || selected.receiverModelType() == null || other.receiverModelType() == null
                || !selected.receiverModelType().isAssignableFrom(other.receiverModelType())) { return false; }
            Executable method = selected.executable(), override = other.executable();
            return method.equals(override) || !Modifier.isPrivate(method.getModifiers())
                    && method.getName().equals(override.getName())
                    && (Arrays.equals(method.getParameterTypes(), override.getParameterTypes())
                        || Arrays.stream(override.getDeclaringClass().getDeclaredMethods()).anyMatch(bridge ->
                            bridge.isBridge() && bridge.getName().equals(method.getName())
                            && Arrays.equals(bridge.getParameterTypes(), method.getParameterTypes())));
        }

        /** Whether the method is written for this update, instead of for every update of its Model. */
        private static boolean namesPayload(EntityMetadata.HandlerMethod handler, Class<?> payloadType) {
            return Arrays.stream(handler.executable().getParameterTypes())
                    .anyMatch(type -> type != Object.class && type.isAssignableFrom(payloadType));
        }

        private Payload payload(Class<?> payloadType) {
            Payload payload = Payload.of(payloadType);
            return compiler.aliasTargets ? payload.aliasAware.get() : payload;
        }

        private List<EntityMetadata.HandlerMethod> inspectHandlers(Class<?> payloadType, Class<?> explicitType) {
            LinkedHashSet<EntityMetadata.HandlerMethod> result =
                    new LinkedHashSet<>(EntityMetadata.of(payloadType).handlerMethods());
            LinkedHashSet<Class<?>> known = new LinkedHashSet<>(referencedModelTypes(payloadType));
            known.addAll(registeredModelTypes);
            if (explicitType != null) { known.add(explicitType); }
            // Which subtype is stored is only known once the Model is found, so all types of a Model take part.
            LinkedHashSet<Class<?>> receiverTypes = new LinkedHashSet<>();
            known.forEach(type -> receiverTypes.addAll(typesOf(type, known)));
            Set<Class<?>> rejected = new HashSet<>();
            Class<?> selectedType = explicitType == null ? null : EntityMetadata.widestModelType(explicitType);
            // A plain ID identifies its Model exactly as a typed Id does once a selected handler names that Model
            // as its apply target or as an injected parameter. Such a Model then takes part with all of its own
            // handler methods, whether or not it is registered as a handler, so that live handling and replay see
            // the same methods in every application. Models the payload cannot identify directly (collection
            // results, targets bound only through an association or an ancestor) keep their existing plan.
            Payload payload = payload(payloadType);
            ArrayDeque<EntityMetadata.HandlerMethod> unscanned = new ArrayDeque<>(result);
            ArrayDeque<Class<?>> pending = new ArrayDeque<>(receiverTypes);
            while (true) {
                while (!pending.isEmpty()) {
                    Class<?> receiverType = pending.poll();
                    EntityMetadata.of(receiverType).handlerMethods().stream()
                            .filter(handler -> !cascades(handler))
                            .filter(handler -> EntityMetadata.acceptsPayload(handler, payloadType))
                            .filter(handler -> result.stream().noneMatch(other -> includes(other, handler)))
                            .filter(handler -> EntityMetadata.widestModelType(receiverType) == selectedType || payload.identity(receiverType) != null
                                               || namesPayload(handler, payloadType)
                                                  && (handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                                                      || !payload.changes(receiverType)))
                            .filter(result::add).forEach(unscanned::add);
                }
                EntityMetadata.HandlerMethod handler = unscanned.poll();
                if (handler == null) {
                    break;
                }
                List<Class<?>> named = new ArrayList<>();
                if (handler.kind() == EntityMetadata.HandlerKind.APPLY && !handler.collectionApplyResult()) {
                    named.addAll(handler.targetModelTypes());
                }
                handler.modelParameters().stream().filter(parameter -> !parameter.collectionWrapped())
                        .map(EntityMetadata.ModelParameter::modelType).forEach(named::add);
                for (Class<?> type : named) {
                    if (!receiverTypes.contains(type) && !rejected.contains(type)) {
                        if (EntityMetadata.of(type).isModel() && payload.identity(type) != null) {
                            typesOf(type, known).stream().filter(receiverTypes::add).forEach(pending::add);
                        } else {
                            rejected.add(type);
                        }
                    }
                }
            }
            return List.copyOf(result);
        }

        private PlanTraits inspectPlanTraits(Class<?> payloadType, Set<Class<?>> visiting) {
            return inspectPlanTraits(payloadType, visiting, null);
        }

        private PlanTraits inspectPlanTraits(Class<?> payloadType, Set<Class<?>> visiting, Class<?> explicitType) {
            if (!visiting.add(payloadType)) {
                return PlanTraits.NEUTRAL;
            }
            try {
                boolean commit = false;
                boolean automatic = true;
                LinkedHashSet<ModelCommitPolicy> policies = new LinkedHashSet<>();
                List<EntityMetadata.HandlerMethod> handlers = inspectHandlers(payloadType, explicitType);
                // An unsupported result still claims the update, so that handling it reports the mistake.
                EntityMetadata.HandlerMethod unsupported = unsupportedApply(handlers);
                commit |= unsupported != null && automaticHandlingEnabled(unsupported);
                for (EntityMetadata.HandlerMethod handler : handlers) {
                    if (handler.kind() == EntityMetadata.HandlerKind.APPLY) {
                        commit |= handler.hasApplyResult();
                        if (handler.hasApplyResult()) {
                            automatic &= automaticHandlingEnabled(handler);
                        }
                        if (handler.dynamicApplyResult()) {
                            policies.add(ModelCommitPolicy.SYNC_AFTER_HANDLER);
                        }
                        handler.targetModelTypes().stream()
                                .map(EntityMetadata::of)
                                .map(EntityMetadata::rootConfiguration).flatMap(Optional::stream)
                                .filter(configuration -> configuration.kind()
                                                         == EntityMetadata.RootKind.MODEL)
                                .map(EntityMetadata.RootConfiguration::commitPolicy)
                                .map(ModelCommitPolicy.class::cast).map(ModelCommitPolicy::resolve)
                                .forEach(policies::add);
                    } else if (handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY) {
                        commit |= handler.emittedPayloadTypes().isEmpty();
                        for (Class<?> emitted : handler.emittedPayloadTypes()) {
                            if (Graph.class.isAssignableFrom(emitted)) {
                                commit = true;
                                automatic &= automaticHandlingEnabled(handler);
                                policies.add(ModelCommitPolicy.SYNC_AFTER_HANDLER);
                                continue;
                            }
                            PlanTraits nested = inspectPlanTraits(emitted, visiting);
                            commit |= nested.commit();
                            automatic &= nested.automatic();
                            policies.addAll(nested.policies());
                        }
                    }
                }
                return new PlanTraits(commit, automatic, policies);
            } finally {
                visiting.remove(payloadType);
            }
        }

        private boolean automaticHandlingEnabled(EntityMetadata.HandlerMethod handler) {
            Apply apply = handler.executable().getAnnotation(Apply.class);
            AutomaticModelHandling policy =
                    apply == null ? AutomaticModelHandling.DEFAULT : apply.automaticHandling();
            if (policy == AutomaticModelHandling.DEFAULT) {
                policy = handler.targetModelTypes().stream()
                        .map(EntityMetadata::of)
                        .map(EntityMetadata::rootConfiguration).flatMap(Optional::stream)
                        .filter(configuration -> configuration.kind()
                                                 == EntityMetadata.RootKind.MODEL)
                        .map(EntityMetadata.RootConfiguration::automaticHandling)
                        .filter(value -> value != AutomaticModelHandling.DEFAULT)
                        .findFirst().orElse(AutomaticModelHandling.DEFAULT);
            }
            return (policy == AutomaticModelHandling.DEFAULT ? automaticHandling : policy)
                   != AutomaticModelHandling.DISABLED;
        }

        private void discoverIndexedModelTypes() {
            if (indexedModelTypesDiscovered) {
                return;
            }
            synchronized (knownModelTypes) {
                if (indexedModelTypesDiscovered) {
                    return;
                }
                knownModelTypes.addAllAbsent(ModelTypes.discover());
                indexedModelTypesDiscovered = true;
            }
        }

        private void clear() {
            definitions.clear();
            explicitDefinitions.clear();
            recentDefinition = null;
        }
    }

    private record CachedDefinition(Class<?> payloadType, MutationPlan definition) {
    }

    private record PlanTraits(boolean commit, boolean automatic, Set<ModelCommitPolicy> policies) {
        private static final PlanTraits NEUTRAL = new PlanTraits(false, true, Set.of());

        private PlanTraits {
            policies = Set.copyOf(policies);
        }
    }

    /** Compiles and validates a target plan without an explicit target override. */
    public static TargetPlan plan(
            Class<?> payloadType,
            Collection<EntityMetadata.HandlerMethod> handlers) {
        return compile(payloadType, handlers).validate(false, null);
    }

    /** Compiles one target accessor plan for a payload and its selected handlers. */
    public static TargetPlan compile(
            Class<?> payloadType,
            Collection<EntityMetadata.HandlerMethod> handlers) {
        return compile(payloadType, handlers, referencedModelTypes(payloadType));
    }

    private static TargetPlan compile(
            Class<?> payloadType, Collection<EntityMetadata.HandlerMethod> handlers,
            Collection<Class<?>> assertionModels) {
        return compile(payloadType, handlers, assertionModels, List.of());
    }

    private static TargetPlan compile(
            Class<?> payloadType, Collection<EntityMetadata.HandlerMethod> handlers,
            Collection<Class<?>> assertionModels, List<EmbeddedModelPlan> embedded) {
        return compile(payloadType, handlers, assertionModels, embedded, false);
    }

    private static TargetPlan compile(
            Class<?> payloadType, Collection<EntityMetadata.HandlerMethod> handlers,
            Collection<Class<?>> assertionModels, List<EmbeddedModelPlan> embedded, boolean aliasTargets) {
        Payload ordinary = Payload.of(Objects.requireNonNull(payloadType, "payloadType"));
        Payload payload = aliasTargets ? ordinary.aliasAware.get() : ordinary;
        List<Slot> slots = new ArrayList<>();
        List<Deferred> deferred = new ArrayList<>();
        Set<PlannedAncestor> ancestors = new LinkedHashSet<>();
        Set<EntityMetadata.HandlerMethod> handlerMethods = new LinkedHashSet<>();
        Objects.requireNonNull(handlers, "handlerMethods").forEach(handler -> {
            compile(payload, handler, slots, deferred, ancestors);
            handlerMethods.add(handler);
        });
        embedded.forEach(plan -> slots.add(new Slot(plan.rootType(),
                payload.required(plan.rootType(), "@Member owner"), false,
                plan.writes() ? Access.READ_WRITE : Access.READ_ONLY, null, true, plan.writes(), null)));
        embedded.stream().flatMap(plan -> plan.methods().stream()).filter(method -> !method.modelParameters().isEmpty())
                .distinct().forEach(method -> {
                    compile(payload, method, slots, deferred, ancestors);
                    handlerMethods.add(method);
                });
        if (!assertionModels.isEmpty()) {
            assertionModels.stream()
                    .filter(type -> !EntityMetadata.of(type).assertionFields().isEmpty())
                    .filter(type -> slots.stream().noneMatch(slot -> slot.modelType == type))
                    .forEach(type -> slots.add(new Slot(type, payload.required(type, "@AssertLegal fields"),
                                                       false, Access.READ_ONLY, null, true, false, null)));
        }
        joinTypes(slots);
        List<EntityMetadata.HandlerMethod> immutableHandlers = List.copyOf(handlers);
        return new TargetPlan(
                payload, null, List.copyOf(slots), List.copyOf(deferred), List.copyOf(ancestors),
                List.copyOf(handlerMethods),
                ancestors.isEmpty() ? null : memoize(() -> ancestorSelectionRoots(payload, immutableHandlers, slots, ancestors)));
    }

    /**
     * Gives the types with the same ID that are types of one Model a type in common. That is the type that has all
     * applies, as a Model of another type cannot be changed. Rules and interceptors only run for the types that have them.
     */
    private static void joinTypes(List<Slot> slots) {
        for (Slot slot : slots) {
            if (!slot.updates() && !(slot.receiver && !slot.replacesType())) { continue; }
            Class<?> widest = EntityMetadata.widestModelType(slot.requestedType);
            if (widest == slot.requestedType && Modifier.isFinal(widest.getModifiers())) { continue; }
            slot.join(slots.stream().filter(other -> other.updates()
                                                     && other.property.equals(slot.property)
                                                     && EntityMetadata.widestModelType(other.requestedType) == widest)
                              .<Class<?>>map(other -> other.requestedType)
                              .reduce(EntityMetadata::commonModelType).orElse(widest));
        }
    }

    private static List<Slot> ancestorSelectionRoots(
            Payload payload, Collection<EntityMetadata.HandlerMethod> handlers,
            List<Slot> slots, Set<PlannedAncestor> ancestors) {
        // Replay executes only the handlers for its own stream, but ancestor selection still starts
        // at the original payload's directly addressed models. These readers never authorize writes
        // or execute another handler, and absent optional roots do not become required payload IDs.
        List<Slot> roots = new ArrayList<>();
        for (EntityMetadata.HandlerMethod handler : EntityMetadata.of(payload.type).handlerMethods()) {
            if (!handlers.contains(handler)) {
                compile(payload, handler, roots, new ArrayList<>(), new LinkedHashSet<>());
            }
        }
        payload.properties.values().forEach(property -> property.modelType()
                .filter(type -> EntityMetadata.of(type).isModel())
                .filter(type -> ancestors.stream().noneMatch(ancestor ->
                        EntityMetadata.compatibleTypes(type, ancestor.dependency().modelType())))
                .ifPresent(type -> roots.add(
                        new Slot(type, property, false, Access.READ_ONLY, null, false, true, null))));
        if (ancestors.stream().noneMatch(ancestor -> ancestor.dependency().access().writes())) {
            // An ancestor is that of a Model which the handlers name. Only if none of these can have it, another
            // Model in the payload leads to it.
            List<AncestorDependency> unrelated = ancestors.stream().map(PlannedAncestor::dependency)
                    .filter(ancestor -> slots.stream().noneMatch(slot -> mayHave(slot, ancestor))).toList();
            roots.removeIf(root -> unrelated.stream().noneMatch(ancestor -> mayHave(root, ancestor)));
        }
        List<Slot> unique = new ArrayList<>();
        for (Slot root : roots) {
            if (!root.property.missing()
                && slots.stream().noneMatch(slot -> sameReader(slot, root))
                && unique.stream().noneMatch(slot -> sameReader(slot, root))) {
                unique.add(root);
            }
        }
        return List.copyOf(unique);
    }

    private static boolean mayHave(Slot root, AncestorDependency ancestor) {
        return EntityMetadata.mayHaveAncestor(root.modelType, ancestor.modelType(), ancestor.association());
    }

    private static boolean sameReader(Slot left, Slot right) {
        return left.modelType.equals(right.modelType) && left.property.equals(right.property)
               && left.collection == right.collection;
    }

    private static void compile(
            Payload payload,
            EntityMetadata.HandlerMethod handler,
            List<Slot> slots,
            List<Deferred> deferred,
            Set<PlannedAncestor> ancestors) {
        String signature = HandlerSignatures.of(handler.executable());
        boolean apply = handler.kind() == EntityMetadata.HandlerKind.APPLY;
        List<Slot> local = new ArrayList<>();
        List<AncestorDependency> localAncestors = new ArrayList<>();
        if (handler.receiverModelType() != null) {
            local.add(new Slot(
                    handler.receiverModelType(), payload.required(handler.receiverModelType(), signature),
                    false, Access.READ_ONLY, handler, true, apply, null));
        }
        for (EntityMetadata.ModelParameter parameter : handler.modelParameters()) {
            Property property = parameter.collectionWrapped()
                    ? payload.collection(parameter.modelType(), parameter.associationProperty())
                    : payload.direct(parameter.modelType(), parameter.associationProperty());
            if (parameter.associationProperty() == null && !parameter.collectionWrapped()) {
                List<String> qualified = handler.modelParameters().stream()
                        .filter(other -> other != parameter && other.modelType().equals(parameter.modelType()))
                        .map(EntityMetadata.ModelParameter::associationProperty).toList();
                // Next to qualified parameters of its type, the unqualified one is selected by the property named
                // after the Model's ID; a typed-ID or alias match could not be told apart from its siblings.
                if (!qualified.isEmpty()) {
                    Property own = payload.exact(parameter.modelType());
                    if (own == null || qualified.contains(own.name())) {
                        throw new IllegalStateException(
                                "Payload %s has no property '%s' of its own for the unqualified %s parameter of %s. "
                                        .formatted(payload.type.getName(),
                                                   EntityMetadata.of(parameter.modelType()).entityIdName(),
                                                   parameter.modelType().getName(), signature)
                                + "Qualify it with @Association(\"payloadProperty\").");
                    }
                }
            }
            if (property != null) {
                local.add(new Slot(
                        parameter.modelType(), property, parameter.collectionWrapped(),
                        Access.READ_ONLY, handler, false, apply, parameter));
            } else if (parameter.collectionWrapped()) {
                local.add(new Slot(
                        parameter.modelType(), Property.missing(
                                "Payload %s has no model ID collection property '%s' required by %s".formatted(
                                payload.type.getName(), parameter.associationProperty(), signature)),
                        true, Access.READ_ONLY, handler, false, apply, parameter));
            } else {
                localAncestors.add(new AncestorDependency(
                        parameter.modelType(), parameter.associationProperty(), signature,
                        !ReflectionUtils.isNullable(parameter.parameter()), Access.READ_ONLY,
                        handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL, null));
            }
        }
        if (!localAncestors.isEmpty()) {
            Class<?> subject = subject(handler, local);
            localAncestors.replaceAll(dependency -> dependency.of(subject));
        }
        if (handler.kind() == EntityMetadata.HandlerKind.APPLY) {
            if (handler.dynamicApplyResult()) {
                local.forEach(Slot::write);
            }
            handler.targetModelTypes().forEach(type ->
                    writeSlot(payload, handler, type, local, localAncestors, deferred, signature));
        }
        localAncestors.forEach(dependency -> ancestors.add(new PlannedAncestor(dependency, handler)));
        slots.addAll(local);
    }

    private static void writeSlot(
            Payload payload,
            EntityMetadata.HandlerMethod handler,
            Class<?> type,
            List<Slot> slots,
            List<AncestorDependency> ancestors,
            List<Deferred> deferred, String signature) {
        List<Slot> candidates = slots.stream().filter(slot -> slot.modelType.equals(type)).toList();
        // A method that a Model inherits can return the supertype.
        Slot receiver = candidates.isEmpty() ? null : slots.stream()
                .filter(slot -> slot.receiver && type.isAssignableFrom(slot.modelType)).findFirst().orElse(null);
        if (receiver != null || candidates.size() == 1) {
            (receiver == null ? candidates.getFirst() : receiver).write();
        } else if (candidates.isEmpty()) {
            if (!handler.collectionApplyResult()) {
                Property direct = payload.direct(type, null);
                if (direct == null && ancestors.stream().anyMatch(dependency -> dependency.modelType().equals(type))) {
                    // Use the injected ancestor only when no direct return-target identity was supplied.
                    ancestors.replaceAll(dependency -> dependency.modelType().equals(type)
                            ? dependency.write() : dependency);
                } else {
                    slots.add(new Slot(
                            type, direct == null ? payload.required(type, signature) : direct, false,
                            Access.WRITE_ONLY, handler, false, true, null));
                }
            }
        } else {
            Property exact = payload.exact(type);
            Slot exactSlot = exact == null ? null : candidates.stream()
                    .filter(slot -> slot.property.name.equals(exact.name)).findFirst().orElse(null);
            if (exactSlot != null) {
                exactSlot.write();
            } else if (exact != null) {
                slots.add(new Slot(type, exact, false, Access.WRITE_ONLY, handler, false, true, null));
            } else {
                deferred.add(new Deferred(type, candidates, handler, DeferredWriteTarget.writeKey(handler, signature)));
            }
        }
    }

    /** Returns independent model types referenced by typed ID properties. */
    public static List<Class<?>> referencedModelTypes(Class<?> payloadType) {
        LinkedHashSet<Class<?>> result = new LinkedHashSet<>();
        Payload.of(payloadType).properties.values().forEach(property -> property.modelType()
                .filter(type -> EntityMetadata.of(type).isModel()).ifPresent(result::add));
        return List.copyOf(result);
    }

    static DirectReferences directReferences(
            HasMessage message,
            EntityMetadata.ModelParameter parameter) {
        String association = parameter.associationProperty();
        if (metadataContains(message, parameter)) {
            Object value = message.getMetadata().get(association);
            if (!parameter.collectionWrapped()) {
                return DirectReferences.scalar(value == null ? null : value.toString());
            }
            if (value == null) {
                return DirectReferences.collection(List.of());
            }
            if (!(value instanceof Collection<?> collection)) {
                throw new IllegalArgumentException(
                        "Metadata property '%s' must contain a model ID collection, but found %s".formatted(
                                association, value.getClass().getName()));
            }
            List<String> result = new ArrayList<>(collection.size());
            collection.forEach(id -> {
                if (id == null) {
                    throw new IllegalArgumentException(
                            "Metadata property '%s' contains a null model ID".formatted(association));
                }
                result.add(id.toString());
            });
            return DirectReferences.collection(result);
        }
        Object directPayload = payload(message.getPayload());
        Property property = directPayload == null ? null : parameter.collectionWrapped()
                ? Payload.of(directPayload.getClass()).collection(parameter.modelType(), association)
                : Payload.of(directPayload.getClass()).direct(parameter.modelType(), association);
        if (property == null) {
            return DirectReferences.missing();
        }
        Object value = property.read(directPayload);
        return parameter.collectionWrapped()
                ? DirectReferences.collection(ids(
                        value, parameter.modelType(), property.name(), null, directPayload))
                : DirectReferences.scalar(value == null ? null : repositoryId(
                        value, parameter.modelType(), property.name(), null, directPayload));
    }

    private static boolean metadataContains(
            HasMessage message,
            EntityMetadata.ModelParameter parameter) {
        return parameter.associationProperty() != null && !parameter.associationExcludeMetadata()
               && message.getMetadata() != null
               && message.getMetadata().containsKey(parameter.associationProperty());
    }

    static List<ResolvedModel> resolveReferencedModels(Object input) {
        return resolveReferencedModels(input, null, List.of());
    }

    /** The given Graph replaces the IDs of the {@code graphProperties}. */
    private static List<ResolvedModel> resolveReferencedModels(
            Object input, ModelPipeline.ExplicitModelTarget graphTarget, Collection<String> graphProperties) {
        Object payload = payload(input);
        if (payload == null) {
            return List.of();
        }
        Map<String, ResolvedModel> result = new LinkedHashMap<>();
        Payload.of(payload.getClass()).properties.values().forEach(property -> property.modelType()
                .filter(type -> EntityMetadata.of(type).isModel()).ifPresent(type -> {
                    Object id = property.read(payload);
                    if (id != null) {
                        merge(result, new ResolvedModel(
                                graphTarget != null && graphTarget.selects(type) && graphProperties.contains(property.name())
                                        ? graphTarget.modelId() : repositoryId(id, type, property.name(), null, payload),
                                type, Access.READ_ONLY, List.of(property.name())));
                    }
                }));
        return List.copyOf(result.values());
    }

    /**
     * The source of the Model that a Graph selects explicitly. It is the Model for receivers and for parameters without
     * an association, whatever the names of the associations to other Models are. It cannot be the name of a property.
     */
    static final String GRAPH_TARGET = "<graph>";

    /** Merges access to one identity and rejects incompatible global-ID claims. */
    public static void merge(Map<String, ResolvedModel> targets, ResolvedModel addition) {
        targets.merge(addition.modelId(), addition, ResolvedModel::merge);
    }

    /**
     * What a Graph selects in an update that is made through it.
     *
     * @param slots     the slots that receive the Model of the Graph, whichever ID the update has for them
     * @param sources   the names under which handlers can ask for that Model
     * @param writes    whether an apply changes one of these slots
     * @param binds     whether the Model takes part in the update
     * @param bindsApply whether it takes part in the applies alone
     */
    private record GraphSelection(Class<?> type, Set<Slot> slots, List<String> sources, boolean writes, boolean binds,
                                  boolean bindsApply) {}

    /** Precompiled target-ID readers for one payload type. */
    public static final class TargetPlan {
        private final Payload payload;
        private final Class<?> payloadType;
        private final GraphSelection graph;
        private final ConcurrentHashMap<Class<?>, TargetPlan> graphPlans = new ConcurrentHashMap<>();
        private final List<Slot> slots;
        private final List<Deferred> deferred;
        private final List<PlannedAncestor> ancestors;
        private final boolean sharedAncestorDependencies;
        private final List<EntityMetadata.HandlerMethod> handlerMethods;
        private final Supplier<List<Slot>> ancestorRoots;
        private final Slot routingTarget;
        private volatile ReplayBinding replayBinding;

        private TargetPlan(
                Payload payload,
                GraphSelection graph,
                List<Slot> slots,
                List<Deferred> deferred,
                List<PlannedAncestor> ancestors,
                List<EntityMetadata.HandlerMethod> handlerMethods,
                Supplier<List<Slot>> ancestorRoots) {
            this.payload = payload;
            this.payloadType = payload.type;
            this.graph = graph;
            this.slots = slots;
            this.deferred = deferred;
            this.ancestors = ancestors;
            sharedAncestorDependencies = ancestors.size() > 1
                    && ancestors.stream().map(PlannedAncestor::dependency).distinct().count() < ancestors.size();
            this.handlerMethods = handlerMethods;
            this.ancestorRoots = ancestorRoots;
            List<EntityMetadata.HandlerMethod> applies = handlerMethods.stream()
                    .filter(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY).toList();
            List<Slot> writes = slots.stream().filter(slot -> slot.access.writes()).toList();
            routingTarget = applies.size() == 1 && !applies.getFirst().collectionApplyResult()
                            && !applies.getFirst().dynamicApplyResult() && deferred.isEmpty()
                            && writes.size() == 1 && !writes.getFirst().collection
                            && !writes.getFirst().property.missing()
                            && handlerMethods.stream().noneMatch(
                                    handler -> handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY)
                    ? writes.getFirst() : null;
        }

        /** Returns a statically unambiguous single-apply target without loading or applying any model. */
        public String routingTarget(HasMessage input) {
            if (routingTarget == null || !routingTarget.property.aliases().isEmpty()) {
                return null;
            }
            DirectReferences direct = routingTarget.parameter == null ? DirectReferences.missing()
                    : directReferences(input, routingTarget.parameter);
            if (direct.present()) {
                return direct.modelId();
            }
            Object payload = checkedPayload(input);
            Object raw = routingTarget.property.read(payload);
            return raw == null ? null : repositoryId(raw, routingTarget, payload);
        }

        boolean isDirectSingleTarget() {
            return slots.size() == 1 && slots.getFirst().property.aliases().isEmpty() && !slots.getFirst().collection
                   && !slots.getFirst().nullableReference()
                   && (slots.getFirst().parameter != null || !slots.getFirst().property.missing())
                   && deferred.isEmpty() && ancestors.isEmpty();
        }

        ResolvedModel resolveSingle(Object input) {
            Object payload = checkedPayload(input);
            Slot slot = slots.getFirst();
            List<String> ids = resolveIds(input, payload, slot);
            // An assertion parameter with a null ID has no target; the caller falls back to the general path.
            if (!ids.isEmpty() && ids.getFirst().isBlank()) { throw ModelErrors.blankId(); }
            return ids.isEmpty() ? null : new ResolvedModel(
                    ids.getFirst(), slot.modelType, slot.access, List.of(slot.property.name()));
        }

        /**
         * Resolves mutation targets from the input using the default resolution mode without an explicit message
         * context.
         */
        public Resolution resolve(Object input) {
            return resolve(input, null, false);
        }

        /**
         * Resolves replay inputs, binding a unique write ancestor to the authoritative stream identity.
         * Multiple same-type dependencies still require historical relationship selection.
         */
        public Resolution resolveReplay(Object input, ResolvedModel replayTarget) {
            return resolve(input, null, false, Objects.requireNonNull(replayTarget));
        }

        /** Resolves the targets of an update that is made through a Graph, or of any other update if that is null. */
        Resolution resolve(Object input, ModelPipeline.ExplicitModelTarget graphTarget, boolean appliesOnly) {
            TargetPlan plan = graphTarget == null ? this
                    : graphPlans.computeIfAbsent(graphTarget.modelType(), this::compileForGraph);
            return plan.resolve(input, graphTarget, appliesOnly, null);
        }

        /** The payload properties of which a Graph of the given type replaces the IDs. */
        List<String> replacedByGraph(ModelPipeline.ExplicitModelTarget graphTarget) {
            return graphTarget == null ? List.of()
                    : graphPlans.computeIfAbsent(graphTarget.modelType(), this::compileForGraph).graph.sources();
        }

        private Resolution resolve(Object input, ModelPipeline.ExplicitModelTarget graphTarget, boolean appliesOnly,
                                   ResolvedModel replayTarget) {
            // Apply ancestors can have been selected through a root injected only by an assertion.
            // Rebase must reload those selection roots without executing the assertion again.
            boolean applyOnlyTargets = appliesOnly && ancestors.stream().noneMatch(PlannedAncestor::apply);
            validate(applyOnlyTargets, replayTarget);
            Object payload = checkedPayload(input);
            Map<String, ResolvedModel> result = new LinkedHashMap<>();
            List<AliasTarget> aliasTargets = List.of();
            Map<EntityMetadata.ModelParameter, DirectReferences> references = new LinkedHashMap<>();
            Map<Slot, List<String>> slotIds = deferred.isEmpty() ? Map.of() : new IdentityHashMap<>();
            Property replayBinding = replayTarget == null ? null : replayBinding(replayTarget);
            // The Models of the type of the Graph that the applies change by the IDs in the update.
            Set<String> changedByUpdate = graph == null ? null : new LinkedHashSet<>();
            for (Slot slot : slots) {
                boolean ofReplayTarget = replayTarget != null
                                         && slot.requestedType.isAssignableFrom(replayTarget.modelType());
                if (ofReplayTarget && slot.receiver && slot.property.missing()) {
                    merge(result, new ResolvedModel(replayTarget.modelId(), replayTarget.modelType(), slot.access, List.of()));
                    continue;
                }
                if (slot.handler == null && !slot.apply && slot.property.missing()
                    || applyOnlyTargets && !slot.apply) {
                    continue;
                }
                if (selectedByGraph(slot)) {
                    // Also if the update has no ID for it.
                    if (slot.parameter != null) {
                        references.put(slot.parameter, DirectReferences.scalar(graphTarget.modelId()));
                    }
                    continue;
                }
                if (ofReplayTarget && !slot.property.aliases().isEmpty()) {
                    merge(result, new ResolvedModel(replayTarget.modelId(), replayTarget.modelType(), slot.access,
                                                   List.of(slot.property.name())));
                    if (slot.parameter != null) {
                        references.put(slot.parameter, DirectReferences.scalar(replayTarget.modelId()));
                    }
                    if (!deferred.isEmpty()) { slotIds.put(slot, List.of(replayTarget.modelId())); }
                    continue;
                }
                if (!slot.property.aliases().isEmpty() && replayTarget != null) {
                    if (!(input instanceof HasMessage message)) {
                        throw new IllegalStateException("Alias replay dependencies require persisted canonical bindings");
                    }
                    String encoded = message.getMetadata().get(
                            ModelEventMetadata.ALIAS_BINDINGS);
                    Map<String, String> bindings = encoded == null ? Map.of()
                            : io.fluxzero.common.serialization.JsonUtils.fromJson(encoded,
                                    factory -> factory.constructMapType(Map.class, String.class, String.class));
                    Set<String> owners = new LinkedHashSet<>();
                    for (AliasInput selector : slot.property.aliases()) {
                        if (selector.values(payload).isEmpty()) { continue; }
                        String owner = bindings.get(slot.modelType.getName() + ":" + selector.property().name());
                        if (owner == null) { throw new IllegalStateException("Missing canonical alias replay binding for "
                                + slot.modelType.getName() + "." + selector.property().name()); }
                        owners.add(owner);
                    }
                    if (owners.size() != 1) { throw new IllegalStateException("Inconsistent canonical alias replay bindings"); }
                    String owner = owners.iterator().next();
                    if (!owner.isEmpty()) {
                        merge(result, new ResolvedModel(owner, slot.modelType, slot.access, List.of(slot.property.name())));
                    }
                    if (slot.parameter != null) {
                        references.put(slot.parameter, DirectReferences.scalar(owner.isEmpty() ? null : owner));
                    }
                    if (!deferred.isEmpty()) { slotIds.put(slot, owner.isEmpty() ? List.of() : List.of(owner)); }
                    continue;
                }
                if (!slot.property.aliases().isEmpty()) {
                    List<AliasValue> values = slot.property.aliases().stream()
                            .flatMap(alias -> alias.values(payload).stream()).toList();
                    if (values.isEmpty()) { throw new IllegalArgumentException(
                            "At least one non-empty alias selector is required for " + slot.modelType.getName()); }
                    if (aliasTargets.isEmpty()) { aliasTargets = new ArrayList<>(); }
                    aliasTargets.add(new AliasTarget(slot.modelType, slot.access, List.copyOf(values),
                                                     slot.parameter, slot.signature));
                    if (!deferred.isEmpty()) { slotIds.put(slot, List.of()); }
                    continue;
                }
                List<String> ids = ofReplayTarget && slot.property.equals(replayBinding)
                        ? List.of(replayTarget.modelId()) : resolveIds(input, payload, slot);
                if (slot.parameter != null) {
                    DirectReferences resolved = slot.collection
                            ? DirectReferences.collection(ids)
                            : DirectReferences.scalar(ids.isEmpty() ? null : ids.getFirst());
                    references.put(slot.parameter, resolved);
                }
                if (!deferred.isEmpty()) {
                    slotIds.put(slot, ids);
                }
                if (graph != null && slot.apply && slot.access.writes()
                    && EntityMetadata.compatibleTypes(slot.modelType, graph.type())) {
                    changedByUpdate.addAll(ids);
                }
                ids.forEach(id -> merge(result, new ResolvedModel(
                        id, ofReplayTarget && id.equals(replayTarget.modelId())
                                ? replayTarget.modelType() : slot.modelType,
                        slot.access, List.of(slot.property.name()))));
            }
            List<DeferredWriteTarget> unresolved = new ArrayList<>();
            for (Deferred target : deferred) {
                Set<String> candidates = new LinkedHashSet<>();
                target.candidates.forEach(slot -> candidates.addAll(slotIds.get(slot)));
                if (graph != null && EntityMetadata.compatibleTypes(target.modelType, graph.type())) {
                    changedByUpdate.addAll(candidates);
                    // The Graph selects the only result.
                    if (!target.handler.collectionApplyResult()) { continue; }
                }
                if (candidates.size() == 1) {
                    merge(result, new ResolvedModel(
                            candidates.iterator().next(), target.modelType, Access.WRITE_ONLY, List.of()));
                } else {
                    unresolved.add(new DeferredWriteTarget(
                            target.modelType, List.copyOf(candidates), target.writeKey));
                }
            }
            if (graph != null) {
                if (!graph.writes() && !changedByUpdate.isEmpty() && !changedByUpdate.contains(graphTarget.modelId())) {
                    throw graphTarget.unchanged(payloadType, changedByUpdate);
                }
                if (appliesOnly ? graph.bindsApply() : graph.binds()) {
                    merge(result, new ResolvedModel(
                            graphTarget.modelId(), graph.type(), Access.READ_WRITE, graph.sources()));
                }
            }
            List<AncestorDependency> unresolvedAncestors = ancestors.isEmpty() ? List.of() : ancestors.stream()
                    .filter(ancestor -> !appliesOnly || ancestor.apply())
                    .filter(ancestor -> !bindMetadataReference(input, ancestor, result, references))
                    .map(PlannedAncestor::dependency).toList();
            if (sharedAncestorDependencies && unresolvedAncestors.size() > 1) {
                // Different receivers can resolve to the same stored parent after metadata binding.
                unresolvedAncestors = List.copyOf(new LinkedHashSet<>(unresolvedAncestors));
            }
            if (replayTarget != null && ancestorRoots != null) {
                List<AncestorDependency> matching = unresolvedAncestors.stream()
                        .filter(dependency -> EntityMetadata.compatibleTypes(
                                dependency.modelType(), replayTarget.modelType())).toList();
                if (matching.size() == 1 && matching.getFirst().access().writes()) {
                    AncestorDependency dependency = matching.getFirst();
                    merge(result, new ResolvedModel(
                            replayTarget.modelId(), replayTarget.modelType(), Access.READ_WRITE,
                            List.of(dependency.association() == null
                                    ? EntityMetadata.of(dependency.modelType()).entityIdName()
                                    : dependency.association())));
                    unresolvedAncestors = unresolvedAncestors.stream().filter(d -> d != dependency).toList();
                }
            }
            if (ancestorRoots != null && !unresolvedAncestors.isEmpty()) {
                for (Slot root : ancestorRoots.get()) {
                    Object raw = root.property.read(payload);
                    if (raw != null) {
                        List<String> ids = root.collection
                                ? ids(raw, root.modelType, root.property.name(), root.signature, payload)
                                : List.of(repositoryId(raw, root, payload));
                        for (String id : ids) {
                            merge(result, new ResolvedModel(
                                    id, root.modelType, Access.READ_ONLY, List.of(root.property.name())));
                        }
                    }
                }
            }
            if (!ancestors.isEmpty()) {
                addProspectiveParents(payload, result);
            }
            if (replayTarget != null && (handlerMethods.stream()
                    .anyMatch(handler -> handler.dynamicApplyResult() || handler.collectionApplyResult())
                    || slots.stream().anyMatch(slot -> slot.handler == null && slot.apply
                    && EntityMetadata.compatibleTypes(slot.modelType, replayTarget.modelType())))) {
                // Dynamic targets need not appear in the payload. Their stream supplies the authoritative
                // before-value during replay, including earlier writes in this same commit.
                merge(result, new ResolvedModel(replayTarget.modelId(), replayTarget.modelType(), Access.READ_WRITE, List.of()));
            }
            if (replayTarget == null) {
                // A blank ID can never be stored; refuse it as invalid input before any Model is read.
                for (ResolvedModel model : result.values()) {
                    if (model.modelId().isBlank()) { throw ModelErrors.blankId(); }
                }
            }
            return new Resolution(
                    List.copyOf(result.values()), unresolved,
                    unresolvedAncestors,
                    references, aliasTargets, false);
        }

        /** Whether replay binds everything it injects to the replayed Model, without reading the payload. */
        private boolean replaysOnly(Class<?> modelType) {
            if (!deferred.isEmpty() || !ancestors.isEmpty()) { return false; }
            Property binding = computeReplayBinding(modelType);
            return slots.stream().allMatch(slot -> slot.property.aliases().isEmpty()
                    && slot.requestedType.isAssignableFrom(modelType)
                    && (slot.property.missing() ? slot.receiver : slot.property.equals(binding)));
        }

        /** Compiles what is left of this plan when the update is made through a Graph of the given type. */
        private TargetPlan compileForGraph(Class<?> type) {
            List<Slot> accepted = slots.stream().filter(slot -> slot.handler == null
                    ? EntityMetadata.compatibleTypes(slot.modelType, type)
                    : acceptsExplicitTarget(slot.handler, type)).toList();
            Set<Property> properties = graphProperties(type);
            Set<Slot> selected = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Slot> ofType = accepted.stream()
                    .filter(slot -> EntityMetadata.compatibleTypes(slot.modelType, type)).toList();
            ofType.stream().filter(slot -> !slot.collection && (!slot.associated() || properties.contains(slot.property)))
                    .forEach(selected::add);
            // An association that selects its own Model keeps its name.
            Set<String> otherSources = ofType.stream().filter(slot -> slot.associated() && !selected.contains(slot))
                    .map(slot -> slot.property.name()).collect(toSet());
            List<String> sources = new ArrayList<>(ofType.stream()
                    .filter(slot -> selected.contains(slot) && !slot.receiver)
                    .map(slot -> slot.property.name()).filter(Objects::nonNull)
                    .filter(name -> !otherSources.contains(name)).distinct().toList());
            sources.add(GRAPH_TARGET);
            boolean bindsHandler = handlerMethods.stream().anyMatch(handler -> bindsExplicitTarget(handler, type));
            GraphSelection selection = new GraphSelection(
                    type, selected, List.copyOf(sources),
                    selected.stream().anyMatch(slot -> slot.apply && slot.access.writes()),
                    bindsHandler || ofType.stream().anyMatch(slot -> slot.handler == null),
                    bindsHandler || ofType.stream().anyMatch(slot -> slot.handler == null && slot.apply));
            return new TargetPlan(
                    payload, selection, accepted,
                    deferred.stream().filter(target -> acceptsExplicitTarget(target.handler, type)
                            && (!EntityMetadata.compatibleTypes(target.modelType, type)
                                || target.candidates.stream().noneMatch(selected::contains))).toList(),
                    ancestors.stream().filter(ancestor -> acceptsExplicitTarget(ancestor.handler, type)
                            && (!EntityMetadata.compatibleTypes(ancestor.dependency.modelType(), type)
                                || ancestor.dependency.association() != null
                                   && !ancestor.dependency.access().writes())).toList(),
                    handlerMethods, ancestorRoots);
        }

        /**
         * The payload properties that refer to the Model that a Graph selects, so that the Graph replaces their IDs. An
         * association to a property without the name of that ID selects its own Model, also if that has the same type.
         * But if the only Model that the applies change is selected by an association, the Graph selects that one.
         */
        private Set<Property> graphProperties(Class<?> type) {
            Set<Property> own = new LinkedHashSet<>();
            Set<Property> changed = new LinkedHashSet<>();
            boolean changesOwn = false, changesMember = false;
            for (Slot slot : slots) {
                if (slot.collection || !EntityMetadata.compatibleTypes(slot.modelType, type)) { continue; }
                if (!slot.associated()) {
                    // The own ID may have been inferred from an association that is meant for another Model.
                    if (Objects.equals(slot.property.name(), EntityMetadata.of(slot.modelType).entityIdName())) {
                        own.add(slot.property);
                    }
                    changesOwn |= slot.handler != null && slot.access.writes();
                    changesMember |= slot.handler == null && slot.access.writes();
                } else if (slot.access.writes()) {
                    changed.add(slot.property);
                }
            }
            return changesOwn || changesMember && changed.isEmpty() ? own : changed.size() == 1 ? changed : Set.of();
        }

        private boolean selectedByGraph(Slot slot) { return graph != null && graph.slots().contains(slot); }

        /**
         * The Models of the given type that this update names by itself, by ID or alias: those that it changes or, if
         * it has no apply for that type, the Model whose ID it has.
         */
        Set<String> named(Object payload, Class<?> modelType) {
            Set<String> result = new LinkedHashSet<>();
            for (Slot slot : slots) {
                if (slot.access.writes() && !slot.collection && !slot.property.missing()
                    && EntityMetadata.compatibleTypes(slot.modelType, modelType)) {
                    addNamed(result, slot.property, slot.modelType, payload);
                }
            }
            if (result.isEmpty()) {
                Property identity = this.payload.unambiguousIdentity(modelType);
                if (identity != null) { addNamed(result, identity, modelType, payload); }
            }
            return result;
        }

        private static void addNamed(Set<String> result, Property property, Class<?> modelType, Object payload) {
            property.aliases().forEach(alias -> alias.values(payload).forEach(value -> result.add(value.lookup())));
            Object id = property.aliases().isEmpty() ? property.read(payload) : null;
            if (id != null) { result.add(repositoryId(id, modelType, property.name(), null, payload)); }
        }

        private Property replayBinding(ResolvedModel target) {
            ReplayBinding cached = replayBinding;
            if (cached != null && cached.modelType() == target.modelType()) {
                return cached.property();
            }
            Property property = computeReplayBinding(target.modelType());
            replayBinding = new ReplayBinding(target.modelType(), property);
            return property;
        }

        private Property computeReplayBinding(Class<?> modelType) {
            // A single stream-bound reference may have been selected through Graph.assertAndApply.
            // Do not collapse distinct same-type readers or collections onto that write target.
            if (handlerMethods.stream().anyMatch(
                    handler -> handler.dynamicApplyResult() || handler.collectionApplyResult())) {
                return null;
            }
            List<Slot> matching = slots.stream()
                    .filter(slot -> EntityMetadata.compatibleTypes(slot.requestedType, modelType)).toList();
            if (matching.isEmpty() || matching.stream().noneMatch(slot -> slot.access.writes())
                || matching.stream().anyMatch(slot -> slot.collection || slot.property.missing()
                        || !slot.requestedType.isAssignableFrom(modelType))
                || matching.stream().map(slot -> slot.property).distinct().count() != 1
                || ancestors.stream().anyMatch(ancestor -> EntityMetadata.compatibleTypes(
                        ancestor.dependency().modelType(), modelType))) {
                return null;
            }
            return matching.getFirst().property;
        }

        private record ReplayBinding(Class<?> modelType, Property property) {
        }

        private boolean bindMetadataReference(Object input, PlannedAncestor ancestor,
                                               Map<String, ResolvedModel> models,
                                               Map<EntityMetadata.ModelParameter, DirectReferences> references) {
            AncestorDependency dependency = ancestor.dependency;
            if (!(input instanceof HasMessage message) || dependency.association() == null) { return false; }
            for (EntityMetadata.ModelParameter parameter : ancestor.handler.modelParameters()) {
                if (parameter.modelType() != dependency.modelType()
                    || !Objects.equals(parameter.associationProperty(), dependency.association())
                    || !metadataContains(message, parameter)) { continue; }
                DirectReferences direct = directReferences(message, parameter);
                references.put(parameter, direct);
                if (direct.modelId() == null) {
                    if (dependency.required()) {
                        throw new IllegalStateException("Metadata Model ID '%s' is null".formatted(dependency.association()));
                    }
                } else {
                    merge(models, new ResolvedModel(direct.modelId(), dependency.modelType(), dependency.access(),
                                                     List.of(dependency.association())));
                }
                return true;
            }
            return false;
        }

        /** Adds the parents that the payload names. The ID name of the Graph's type keeps selecting the Graph's Model. */
        private void addProspectiveParents(
                Object payload,
                Map<String, ResolvedModel> result) {
            Payload payloadMetadata = Payload.of(payloadType);
            List<ResolvedModel> writeTargets = result.values().stream()
                    .filter(target -> target.access().writes()).toList();
            for (ResolvedModel target : writeTargets) {
                for (EntityMetadata.ParentReference parent :
                        EntityMetadata.of(target.modelType()).parentReferences()) {
                    Property payloadProperty = payloadMetadata.properties.get(
                            parent.property().name());
                    if (payloadProperty == null) {
                        continue;
                    }
                    for (Object parentId : parent.ids(payloadProperty.read(payload))) {
                        Class<?> parentType = parent.parentModelType(parentId);
                        if (parentType == null) {
                            continue;
                        }
                        LinkedHashSet<String> sources = new LinkedHashSet<>();
                        sources.add(payloadProperty.name());
                        if (graph == null || !EntityMetadata.compatibleTypes(parentType, graph.type())) {
                            sources.add(EntityMetadata.of(parentType).entityIdName());
                        }
                        if (!parent.pathInParent().isEmpty()) {
                            sources.add(parent.pathInParent());
                        }
                        merge(result, new ResolvedModel(
                                parent.repositoryId(parentId), parentType,
                                Access.READ_ONLY,
                                sources.stream().filter(Objects::nonNull).toList()));
                    }
                }
            }
        }

        private List<String> resolveIds(Object input, Object payload, Slot slot) {
            DirectReferences direct = slot.parameter == null || !(input instanceof HasMessage message)
                    ? DirectReferences.missing() : directReferences(message, slot.parameter);
            if (direct.present()) {
                if (!slot.collection && direct.modelId() == null) {
                    if (slot.optionalReference()) {
                        return List.of();
                    }
                    throw nullId(slot, input, payload);
                }
                return slot.collection ? direct.modelIds() : List.of(direct.modelId());
            }
            Object raw = slot.property.read(payload);
            if (raw == null && !slot.collection) {
                if (slot.optionalReference()) {
                    return List.of();
                }
                throw nullId(slot, input, payload);
            }
            return slot.collection
                    ? ids(raw, slot.modelType, slot.property.name(), slot.signature, payload)
                    : List.of(repositoryId(raw, slot, payload));
        }

        private Object checkedPayload(Object input) {
            Object value = payload(input);
            if (value == null || !payloadType.isInstance(value)) {
                throw new IllegalArgumentException("Expected payload of type %s but got %s".formatted(
                        payloadType.getName(), value == null ? "null" : value.getClass().getName()));
            }
            return value;
        }

        private TargetPlan validate(boolean appliesOnly, ResolvedModel replayTarget) {
            slots.stream().filter(slot -> !appliesOnly || slot.apply)
                    .filter(slot -> replayTarget == null || !slot.receiver
                            || !slot.requestedType.isAssignableFrom(replayTarget.modelType()))
                    // Field-only targets without an ID are optional until an explicit Graph target binds them.
                    .filter(slot -> slot.handler != null || slot.apply)
                    .filter(slot -> !selectedByGraph(slot))
                    .map(slot -> slot.property).filter(Property::missing).findFirst().ifPresent(property -> {
                        throw new IllegalStateException(property.error);
                    });
            return this;
        }

    }

    record DirectReferences(boolean present, String modelId, List<String> modelIds) {
        DirectReferences {
            modelIds = List.copyOf(modelIds);
        }

        static DirectReferences missing() {
            return new DirectReferences(false, null, List.of());
        }

        private static DirectReferences scalar(String modelId) {
            return new DirectReferences(true, modelId, List.of());
        }

        private static DirectReferences collection(List<String> modelIds) {
            return new DirectReferences(true, null, modelIds);
        }
    }

    /** One direct model load required by the selected handlers. */
    public record ResolvedModel(
            String modelId,
            Class<?> modelType,
            Access access,
            List<String> sourceProperties) {
        public ResolvedModel {
            Objects.requireNonNull(modelId, "modelId");
            Objects.requireNonNull(modelType, "modelType");
            Objects.requireNonNull(access, "access");
            sourceProperties = List.copyOf(sourceProperties);
        }

        private ResolvedModel merge(ResolvedModel other) {
            if (!EntityMetadata.compatibleTypes(modelType, other.modelType)) {
                throw new IllegalStateException(
                        "Model ID '%s' is requested as incompatible types %s and %s".formatted(
                                modelId, modelType.getName(), other.modelType.getName()));
            }
            Set<String> sources = new LinkedHashSet<>(sourceProperties);
            sources.addAll(other.sourceProperties);
            return new ResolvedModel(
                    modelId, modelType.isAssignableFrom(other.modelType) ? other.modelType : modelType,
                    access.merge(other.access), List.copyOf(sources));
        }
    }

    /**
     * Dependency and its planned access, resolved through temporal parent relations.
     *
     * @param subject the type of the Model without which the handler does not run, or {@code null} if that is unknown.
     *                If it is missing, that is reported instead of its unknown ancestors.
     */
    public record AncestorDependency(
            Class<?> modelType, String association, String handler, boolean required, Access access,
            boolean assertion, Class<?> subject) {
        /** Creates a required read-only ancestor dependency for navigation or handler injection. */
        public AncestorDependency(Class<?> modelType, String association, String handler) {
            this(modelType, association, handler, true, Access.READ_ONLY, false, null);
        }

        public AncestorDependency {
            Objects.requireNonNull(modelType, "modelType");
            Objects.requireNonNull(handler, "handler");
            Objects.requireNonNull(access, "access");
        }

        private AncestorDependency of(Class<?> subject) {
            // A handler of the ancestor itself does not depend on another Model.
            return subject == null || EntityMetadata.compatibleTypes(modelType, subject) ? this
                    : new AncestorDependency(modelType, association, handler, required, access, assertion, subject);
        }

        private AncestorDependency write() {
            return new AncestorDependency(modelType, association, handler, required, Access.READ_WRITE, assertion, subject);
        }
    }

    /** Resolved direct targets, deferred writes and ancestor dependencies. */
    public record Resolution(
            List<ResolvedModel> models,
            List<DeferredWriteTarget> deferredWrites,
            List<AncestorDependency> ancestorDependencies,
            Map<EntityMetadata.ModelParameter, DirectReferences> references,
            List<AliasTarget> aliasTargets, boolean primaryOnly) {
        public Resolution(List<ResolvedModel> models, List<DeferredWriteTarget> deferredWrites,
                          List<AncestorDependency> ancestorDependencies,
                          Map<EntityMetadata.ModelParameter, DirectReferences> references) {
            this(models, deferredWrites, ancestorDependencies, references, List.of(), false);
        }

        public Resolution(List<ResolvedModel> models, List<DeferredWriteTarget> deferredWrites) {
            this(models, deferredWrites, List.of(), Map.of());
        }

        public Resolution(
                List<ResolvedModel> models,
                List<DeferredWriteTarget> deferredWrites,
                List<AncestorDependency> ancestorDependencies) {
            this(models, deferredWrites, ancestorDependencies, Map.of());
        }

        public Resolution {
            models = List.copyOf(models);
            aliasTargets = List.copyOf(aliasTargets);
            deferredWrites = List.copyOf(deferredWrites);
            ancestorDependencies = List.copyOf(ancestorDependencies);
            references = Collections.unmodifiableMap(new LinkedHashMap<>(references));
        }

        /**
         * Returns whether this resolution still contains ancestor dependencies.
         */
        public boolean hasAncestorDependencies() {
            return !ancestorDependencies.isEmpty();
        }

        public Resolution withPrimaryOnly() {
            return primaryOnly ? this : new Resolution(models, deferredWrites, ancestorDependencies, references,
                                                       aliasTargets, true);
        }

        Resolution with(ResolvedModel added) {
            List<ResolvedModel> all = new ArrayList<>(models);
            all.add(added);
            return new Resolution(all, deferredWrites, ancestorDependencies, references, aliasTargets, primaryOnly);
        }

        boolean canLoadContext() {
            return !models.isEmpty() || references.entrySet().stream()
                    .anyMatch(entry -> entry.getKey().collectionWrapped() && entry.getValue().present());
        }

        /**
         * Returns a resolution with the supplied Models, retaining deferred writes and references while clearing
         * ancestor dependencies.
         */
        public Resolution withResolvedModels(List<ResolvedModel> resolvedModels) {
            return new Resolution(resolvedModels, deferredWrites, List.of(), references, aliasTargets, primaryOnly);
        }
    }

    /**
     * Runtime-selected write target among already loaded candidates.
     * SDK-generated handler descriptors qualify the method signature with its registration.
     * Resolutions built with an unqualified method signature retain the original matching behavior.
     */
    public record DeferredWriteTarget(
            Class<?> modelType,
            List<String> candidateModelIds,
            String handler) {
        public DeferredWriteTarget {
            candidateModelIds = List.copyOf(candidateModelIds);
        }

        boolean permits(EntityMetadata.HandlerMethod source) {
            String signature = HandlerSignatures.of(source.executable());
            // Callers constructing their own Resolution may supply an unqualified signature.
            return handler.equals(signature) || handler.equals(writeKey(source, signature));
        }

        private static String writeKey(EntityMetadata.HandlerMethod source, String signature) {
            Class<?> receiver = source.receiverModelType();
            if (receiver == null) {
                return (source.modelHandler() ? "static model::" : "payload::") + signature;
            }
            String modelName = EntityMetadata.of(receiver).localModelName();
            return "model " + receiver.getName() + " " + modelName + "::" + signature;
        }
    }

    private static final class HandlerSignatures {
        private final Map<Executable, String> signatures = new ConcurrentHashMap<>();

        static String of(Executable method) {
            return ReflectionUtils.getTypeMetadata(method.getDeclaringClass())
                    .specializedMetadata(HandlerSignatures.class, ignored -> new HandlerSignatures())
                    .signatures.computeIfAbsent(method, Executable::toGenericString);
        }
    }

    /** Required state access for one resolved model. */
    public enum Access {
        READ_ONLY, WRITE_ONLY, READ_WRITE;

        /**
         * Returns whether this access mode includes reads.
         */
        public boolean reads() {
            return this != WRITE_ONLY;
        }

        /**
         * Returns whether this access mode includes writes.
         */
        public boolean writes() {
            return this != READ_ONLY;
        }

        private Access merge(Access other) {
            return this == other ? this : READ_WRITE;
        }
    }

    private static final class Slot {
        private final Class<?> requestedType;
        private Class<?> modelType;
        private EntityMetadata metadata;
        private final Property property;
        private final boolean collection;
        private final EntityMetadata.HandlerMethod handler;
        private final String signature;
        private final boolean receiver;
        private final boolean apply;
        private final EntityMetadata.ModelParameter parameter;
        private Access access;

        private Slot(
                Class<?> requestedType,
                Property property,
                boolean collection,
                Access access,
                EntityMetadata.HandlerMethod handler,
                boolean receiver,
                boolean apply,
                EntityMetadata.ModelParameter parameter) {
            this.requestedType = requestedType;
            this.property = property;
            this.collection = collection;
            join(requestedType);
            this.access = access;
            this.handler = handler;
            this.signature = handler == null ? null : HandlerSignatures.of(handler.executable());
            this.receiver = receiver;
            this.apply = apply;
            this.parameter = parameter;
        }

        /** Selects a Model of the given type, or of the type that the ID itself has. */
        private void join(Class<?> type) {
            modelType = collection || property.missing() ? type : property.modelType().filter(type::isAssignableFrom)
                    .filter(idType -> EntityMetadata.of(idType).isModel()).orElse(type);
            metadata = EntityMetadata.of(modelType);
        }

        /** Whether an apply gets the current Model and returns its next value. */
        private boolean updates() { return apply && access == Access.READ_WRITE; }

        /** Whether this Model has an apply that only returns another type of the same Model, which is never valid. */
        private boolean replacesType() {
            return apply && !access.writes() && handler != null && handler.targetModelTypes().stream().anyMatch(type ->
                    EntityMetadata.widestModelType(type) == EntityMetadata.widestModelType(requestedType)
                    && !type.isAssignableFrom(requestedType));
        }

        private boolean associated() { return parameter != null && parameter.associationProperty() != null; }

        private void write() {
            access = access == Access.READ_ONLY ? Access.READ_WRITE : access;
        }

        /**
         * Whether a null ID is a valid absence. A nullable parameter receives {@code null}; an assertion that requires
         * the Model is skipped, as it is when the referenced Model does not exist.
         */
        private boolean optionalReference() {
            return nullableReference() || !access.writes() && parameter != null && handler != null
                                          && handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL;
        }

        /** Whether the parameter itself is nullable, so that the Model may be absent as well as its ID. */
        private boolean nullableReference() {
            return !access.writes() && parameter != null && ReflectionUtils.isNullable(parameter.parameter());
        }
    }

    private record Deferred(Class<?> modelType, List<Slot> candidates, EntityMetadata.HandlerMethod handler,
                            String writeKey) {
        private Deferred {
            candidates = List.copyOf(candidates);
        }
    }

    private record PlannedAncestor(AncestorDependency dependency, EntityMetadata.HandlerMethod handler) {
        private boolean apply() {
            return handler.kind() == EntityMetadata.HandlerKind.APPLY;
        }
    }

    private record AliasInput(EntityMetadata.AliasProperty alias, Property property) {
        private List<AliasValue> values(Object payload) {
            Object raw = property.read(payload);
            Collection<?> candidates = raw instanceof Collection<?> collection ? collection
                    : raw == null ? List.of() : List.of(raw);
            return candidates.stream().filter(Objects::nonNull).map(Object::toString)
                    .filter(value -> !value.isBlank()).map(value -> new AliasValue(alias, value)).toList();
        }
    }

    record AliasValue(EntityMetadata.AliasProperty property, String value) {
        String lookup() { return property.value(value); }
        boolean matches(Object model) {
            Object actual = property.property().read(model);
            return actual instanceof Collection<?> values
                    ? values.stream().anyMatch(value -> value != null && value.toString().equals(this.value))
                    : actual != null && actual.toString().equals(value);
        }
    }

    record AliasTarget(Class<?> modelType, Access access, List<AliasValue> values,
                       EntityMetadata.ModelParameter parameter, String handler) {
    }

    private record Property(
            String name,
            Class<?> type,
            Type genericType,
            Function<Object, Object> reader,
            String error, List<AliasInput> aliases) {
        private Property(String name, Class<?> type, Type genericType, Function<Object, Object> reader, String error) {
            this(name, type, genericType, reader, error, List.of());
        }
        private static Property missing(String error) {
            return new Property(null, null, null, null, error);
        }

        private boolean missing() {
            return error != null;
        }

        private Optional<Class<?>> modelType() {
            return missing() ? Optional.empty() : EntityMetadata.inferIdTarget(type, genericType);
        }

        private Object read(Object target) {
            if (missing()) { throw new IllegalStateException(error); }
            return reader.apply(target);
        }
    }

    private static final class Payload {
        private final Class<?> type;
        private final boolean aliasTargets;
        private final Supplier<Payload> aliasAware;
        private final ReflectionUtils.TypeMetadata metadata;
        private final Map<String, Property> properties;
        private final ConcurrentHashMap<String, Property> nestedProperties = new ConcurrentHashMap<>();

        private static Payload of(Class<?> type) {
            return ReflectionUtils.getTypeMetadata(type).specializedMetadata(Payload.class, Payload::new);
        }

        private Payload(Class<?> type) { this(type, false); }

        private Payload(Class<?> type, boolean aliasTargets) {
            this.type = type;
            this.aliasTargets = aliasTargets;
            this.aliasAware = aliasTargets ? () -> this : memoize(() -> new Payload(type, true));
            metadata = ReflectionUtils.getTypeMetadata(type);
            Map<String, AccessibleObject> members = new LinkedHashMap<>();
            metadata.fields().stream().filter(field -> !field.isSynthetic())
                    .filter(field -> !Modifier.isStatic(field.getModifiers()))
                    .forEach(field -> members.putIfAbsent(field.getName(), field));
            metadata.methods().stream().filter(method -> !method.isSynthetic() && !method.isBridge())
                    .filter(method -> !ReflectionUtils.isKotlinDataClassComponent(method))
                    .filter(method -> !Object.class.equals(method.getDeclaringClass()))
                    .filter(method -> !Modifier.isStatic(method.getModifiers())
                                      && method.getParameterCount() == 0
                                      && !void.class.equals(method.getReturnType())
                                      && !method.getName().equals("getClass"))
                    .forEach(method -> members.putIfAbsent(getPropertyName(method), method));
            Map<String, Property> result = new LinkedHashMap<>();
            members.forEach((name, member) -> result.put(name, new Property(
                    name, getPropertyType(member), getGenericPropertyType(member),
                    target -> metadata.getter(name).apply(target), null)));
            properties = Collections.unmodifiableMap(result);
        }

        /**
         * Returns the property that identifies the Model's own instance: its direct identity, or otherwise the single
         * association through which this payload's own handlers address that Model.
         */
        private Property identity(Class<?> modelType) {
            Property result = direct(modelType, null);
            if (result != null) {
                return result;
            }
            Set<String> associations = new LinkedHashSet<>();
            for (EntityMetadata.HandlerMethod handler : EntityMetadata.of(type).handlerMethods()) {
                for (EntityMetadata.ModelParameter parameter : handler.modelParameters()) {
                    if (!parameter.collectionWrapped() && parameter.associationProperty() != null
                        && parameter.modelType().equals(modelType)) {
                        associations.add(parameter.associationProperty());
                    }
                }
            }
            return associations.size() == 1 ? direct(modelType, associations.iterator().next()) : null;
        }

        /** Whether an apply of this payload can change the Model, which then runs its own methods on the result. */
        private boolean changes(Class<?> modelType) {
            return EntityMetadata.of(type).applyMethods().stream().anyMatch(
                    handler -> handler.dynamicApplyResult() || handler.targetModelTypes().contains(modelType));
        }

        private Property unambiguousIdentity(Class<?> modelType) {
            try {
                Property result = identity(modelType);
                return result == null || result.missing() ? null : result;
            } catch (IllegalStateException ambiguous) {
                return null;
            }
        }

        private Property required(Class<?> modelType, String handler) {
            Property result = identity(modelType);
            if (result != null) {
                return result;
            }
            String id = EntityMetadata.validate(modelType).entityIdName();
            return Property.missing(
                    "Payload %s has no property named '%s' and no uniquely typed Id<%s> for model %s. ".formatted(
                            type.getName(), id, modelType.getSimpleName(), modelType.getName())
                    + "Add the direct target ID or qualify the model parameter with "
                    + "@Association(\"payloadProperty\"). Required by " + handler);
        }

        private Property direct(Class<?> modelType, String association) {
            EntityMetadata model = validated(modelType);
            if (association != null) {
                return scalar(property(association));
            }
            Property exact = properties.get(model.entityIdName());
            if (exact != null) {
                return scalar(exact);
            }
            List<Property> typed = properties.values().stream()
                    .filter(property -> property.modelType().filter(modelType::equals).isPresent()).toList();
            if (typed.size() == 1) { return typed.getFirst(); }
            if (typed.isEmpty()) {
                if (!aliasTargets) { return null; }
                List<AliasInput> aliases = model.aliasProperties().stream()
                        .filter(alias -> properties.containsKey(alias.property().name()))
                        .map(alias -> new AliasInput(alias, properties.get(alias.property().name()))).toList();
                return aliases.isEmpty() ? null : new Property(aliases.getFirst().property().name(),
                        String.class, String.class, null, null, aliases);
            }
            throw new IllegalStateException(
                    "Payload %s has ambiguous Id<%s> properties %s for model %s. ".formatted(
                            type.getName(), modelType.getSimpleName(),
                            typed.stream().map(Property::name).toList(), modelType.getName())
                    + "Qualify the model parameter with @Association(\"payloadProperty\").");
        }

        private Property exact(Class<?> modelType) {
            Property result = properties.get(validated(modelType).entityIdName());
            return scalar(result);
        }

        private Property collection(Class<?> modelType, String association) {
            validated(modelType);
            Property result = association == null ? null : properties.get(association);
            if (result != null && !Collection.class.isAssignableFrom(result.type)) {
                throw new IllegalStateException(
                        "Payload property %s.%s must contain an ordered model ID collection, but has type %s".formatted(
                                type.getName(), association, result.type.getTypeName()));
            }
            return result;
        }

        private Property property(String name) {
            Property result = properties.get(name);
            if (result != null || name.indexOf('/') < 0 && name.indexOf('.') < 0) {
                return result;
            }
            return nestedProperties.computeIfAbsent(name, path -> {
                ReflectionUtils.TypeMetadata.PropertyPathMetadata pathMetadata = metadata.propertyPath(path);
                Class<?> leafType = pathMetadata.exists() ? pathMetadata.getLeafType() : null;
                return leafType == null ? null : new Property(
                        path, leafType, leafType, metadata.getter(path), null);
            });
        }

        private Property scalar(Property property) {
            if (property != null && (property.type.isArray()
                    || Collection.class.isAssignableFrom(property.type)
                    || Map.class.isAssignableFrom(property.type))) {
                throw new IllegalStateException(
                        "Payload property %s.%s must contain one direct model ID, but has type %s".formatted(
                                type.getName(), property.name, property.type.getTypeName()));
            }
            return property;
        }

        private static EntityMetadata validated(Class<?> type) {
            EntityMetadata result = EntityMetadata.validate(type);
            if (!result.isModel()) {
                throw new IllegalStateException(
                        "Handler dependency %s is not annotated with @Model".formatted(type.getName()));
            }
            return result;
        }
    }

    private static Object payload(Object input) {
        return input instanceof HasMessage message ? message.getPayload() : input;
    }

    static boolean acceptsExplicitTarget(
            EntityMetadata.HandlerMethod handler,
            Class<?> explicitType) {
        // Payload assertions constrain the command, not the types they read. Model-owned
        // assertions (including static ones) retain their existing target filtering.
        if (handler.kind() == EntityMetadata.HandlerKind.ASSERT_LEGAL && !handler.modelHandler()) {
            return true;
        }
        if (handler.kind() == EntityMetadata.HandlerKind.APPLY
            && !handler.targetModelTypes().isEmpty()) {
            return handler.targetModelTypes().stream()
                    .anyMatch(type -> EntityMetadata.compatibleTypes(type, explicitType));
        }
        if (handler.receiverModelType() != null) {
            return EntityMetadata.compatibleTypes(handler.receiverModelType(), explicitType);
        }
        return handler.modelParameters().isEmpty()
               || handler.modelParameters().stream()
                       .anyMatch(parameter -> EntityMetadata.compatibleTypes(parameter.modelType(), explicitType))
               || handler.kind() == EntityMetadata.HandlerKind.APPLY
                  && EmbeddedModelPlan.appliesToMember(handler, explicitType);
    }

    private static boolean bindsExplicitTarget(
            EntityMetadata.HandlerMethod handler,
            Class<?> explicitType) {
        if (!acceptsExplicitTarget(handler, explicitType)) {
            return false;
        }
        return handler.dynamicApplyResult()
               || handler.receiverModelType() != null
                  && EntityMetadata.compatibleTypes(handler.receiverModelType(), explicitType)
               || handler.modelParameters().stream().anyMatch(parameter ->
                       EntityMetadata.compatibleTypes(parameter.modelType(), explicitType))
               || handler.targetModelTypes().stream().anyMatch(type ->
                       EntityMetadata.compatibleTypes(type, explicitType));
    }

    /**
     * A required Model reference is null. A request that carries the payload itself can be corrected by its sender
     * and is refused functionally; an event or an explicitly applied payload indicates a programming error.
     */
    private static RuntimeException nullId(Slot slot, Object input, Object payload) {
        if (input instanceof DeserializingMessage message && message.getMessageType().isRequest()
            && message.getPayload() == payload) {
            return ModelErrors.missingId(slot.modelType);
        }
        return new IllegalArgumentException(
                "Payload property '%s' resolved to null for %s model required by %s".formatted(
                        slot.property.name(), slot.modelType.getName(), slot.signature));
    }

    private static String repositoryId(Object id, Slot slot, Object source) {
        try {
            return slot.metadata.parentScopedEntityId()
                    ? slot.metadata.repositoryId(id, source) : slot.metadata.repositoryId(id);
        } catch (RuntimeException e) {
            throw invalidId(slot.property.name(), slot.modelType, slot.signature, e);
        }
    }

    private static String repositoryId(
            Object id,
            Class<?> modelType,
            String property,
            String handler,
            Object source) {
        try {
            EntityMetadata metadata = EntityMetadata.of(modelType);
            return metadata.parentScopedEntityId()
                    ? metadata.repositoryId(id, source) : metadata.repositoryId(id);
        } catch (RuntimeException e) {
            throw invalidId(property, modelType, handler, e);
        }
    }

    private static IllegalArgumentException invalidId(
            String property,
            Class<?> modelType,
            String handler,
            RuntimeException cause) {
        return new IllegalArgumentException(
                "Payload property '%s' has an invalid ID for %s model%s".formatted(
                        property, modelType.getName(), handler == null ? "" : " required by " + handler), cause);
    }

    private static List<String> ids(
            Object raw,
            Class<?> modelType,
            String property,
            String handler,
            Object source) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof Collection<?> collection)) {
            throw new IllegalArgumentException(
                    "Payload property '%s' required by %s must contain a model ID collection".formatted(
                            property, handler));
        }
        List<String> result = new ArrayList<>(collection.size());
        int index = 0;
        for (Object id : collection) {
            if (id == null) {
                throw new IllegalArgumentException(
                        "Payload property '%s' required by %s contains a null model ID at index %d".formatted(
                                property, handler, index));
            }
            result.add(repositoryId(id, modelType, property, handler, source));
            index++;
        }
        return List.copyOf(result);
    }
}
