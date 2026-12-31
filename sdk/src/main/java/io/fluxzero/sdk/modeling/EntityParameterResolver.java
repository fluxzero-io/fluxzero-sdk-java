/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.handling.PreparedParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.AggregateRepository;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleMessage;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.fluxzero.common.reflection.ReflectionUtils.isNullable;
import static io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace;

/**
 * Resolves handler method parameters that reference an {@link Entity} or the entity's value.
 *
 * <p>This resolver supports parameters of either {@code Entity<T>} or the entity's actual type {@code T}.
 * It will traverse the hierarchy of parent-child relationships between entities (if any) to find the closest match.
 *
 * <p>Resolution logic supports both {@link HasEntity} and {@link HasMessage} sources:
 * <ul>
 *   <li>If the input implements {@link HasEntity}, the existing entity is used.</li>
 *   <li>If the input implements {@link HasMessage}, the resolver attempts to extract the aggregate type and ID. Event
 *   and notification inputs load from their consumer namespace; other handler types use the application repository.
 *   Implicit value parameters must carry {@link Aggregate}, including through an interface or superclass. Explicit
 *   {@code Entity<T>} parameters and entity-context injection do not require that marker.</li>
 * </ul>
 * A {@link Model} is injected as its value or as a {@link Graph}, and never as an {@link Entity}.
 *
 * <p>The entity is only resolved if:
 * <ul>
 *   <li>The parameter type is assignable from the resolved entity type (or the {@code Entity<T>} type).</li>
 *   <li>Or, the entity has a parent matching the required parameter type.</li>
 * </ul>
 *
 * <p>This resolver determines handler method specificity and can thus be used in disambiguation when multiple
 * handler methods are present in the same target class.
 */
@AllArgsConstructor
@Slf4j
public class EntityParameterResolver implements PreparedParameterResolver<Object> {

    private final boolean checkCompatibility;
    private static final Object NO_ENTITY = new Object();

    public EntityParameterResolver() {
        this(true);
    }

    /**
     * Marker for handler-selection contexts where an {@link Entity} parameter should only be matched from message
     * metadata. Actual entity loading is deferred until an invoker is created for a concrete handler instance.
     */
    public interface DeferredMessageEntityResolution {
    }

    /** Whether this argument uses explicit Model references rather than legacy aggregate metadata. */
    public boolean isModelParameter(Parameter parameter) {
        return EntityMetadata.modelParameters(parameter.getDeclaringExecutable()).parameters().containsKey(parameter);
    }

    @Override
    public boolean mayApply(Executable method, Class<?> targetClass) {
        EntityMetadata.ExecutableParameters plan = EntityMetadata.modelParameters(method);
        if (plan.hasModels()) {
            return ReflectionUtils.getMethodAnnotation(method, HandleMessage.class).isPresent()
                   || EntityMetadata.of(method.getDeclaringClass()).handlerMethods().stream()
                           .anyMatch(handler -> handler.executable().equals(method));
        }
        return ReflectionUtils.getMethodAnnotation(method, HandleMessage.class)
                .map(EntityParameterResolver::supportsMessageEntityInjection)
                .orElse(true);
    }

    @Override
    public boolean mayApply(Parameter parameter, Annotation methodAnnotation, Class<?> targetClass) {
        return getClass() != EntityParameterResolver.class || isModelParameter(parameter)
               // A method can handle several message types. Use the actual annotation being described:
               // ordinary value parameters cannot be injected from any message's aggregate metadata.
               || methodAnnotation == null || methodAnnotation.annotationType().getAnnotation(HandleMessage.class) == null
               || isLegacyMessageParameter(parameter);
    }

    private static boolean isLegacyMessageParameter(Parameter parameter) {
        return Entity.class.isAssignableFrom(parameter.getType())
               // Nested payload classes do not inherit the enclosing aggregate's injection role.
               || ReflectionUtils.getTypeMetadata(parameter.getType()).typeAnnotation(Aggregate.class) != null;
    }

    private static boolean supportsMessageEntityInjection(Annotation methodAnnotation) {
        if (methodAnnotation == null || methodAnnotation.annotationType().getAnnotation(HandleMessage.class) == null) {
            return true;
        }
        return methodAnnotation instanceof HandleEvent || methodAnnotation instanceof HandleNotification;
    }

    /**
     * Provides a {@link Supplier} that returns the matching entity or its value for the given parameter. Will
     * recursively traverse parent entities if needed.
     *
     * @param parameter        the parameter for which a value must be injected
     * @param methodAnnotation the annotation on the handler method
     * @return a function that supplies the resolved value
     */
    @Override
    public Function<Object, Object> resolve(Parameter parameter, Annotation methodAnnotation) {
        EntityMetadata.ExecutableParameters plan = EntityMetadata.modelParameters(parameter.getDeclaringExecutable());
        EntityMetadata.ModelParameter model = plan.parameters().get(parameter);
        if (model != null) {
            return input -> modelArgument(parameter, model, input, plan);
        }
        return m -> resolve(parameter, getMatchingEntity(m, parameter)).get();
    }

    /**
     * Determines whether the parameter can be resolved from the given input. The match succeeds if a suitable entity or
     * value can be found in the message or entity context.
     *
     * @param parameter        the method parameter
     * @param methodAnnotation the annotation on the handler method
     * @param input            the handler input (e.g., {@link DeserializingMessage} or {@link HasEntity})
     * @return true if the parameter can be resolved from the input, false otherwise
     */
    @Override
    public boolean matches(Parameter parameter, Annotation methodAnnotation, Object input) {
        EntityMetadata.ExecutableParameters plan = EntityMetadata.modelParameters(parameter.getDeclaringExecutable());
        EntityMetadata.ModelParameter model = plan.parameters().get(parameter);
        if (model != null) {
            return canResolveModel(parameter, model, input, plan);
        }
        if (input instanceof DeferredMessageEntityResolution && input instanceof HasMessage message) {
            return canMatchFromMessageMetadata(parameter, message);
        }
        return matches(parameter, getMatchingEntity(input, parameter));
    }

    @Override
    public Function<Object, Object> resolveIfPossible(Parameter parameter, Annotation methodAnnotation, Object input) {
        EntityMetadata.ExecutableParameters plan = EntityMetadata.modelParameters(parameter.getDeclaringExecutable());
        EntityMetadata.ModelParameter model = plan.parameters().get(parameter);
        if (model != null) {
            return canResolveModel(parameter, model, input, plan)
                    ? invocation -> modelArgument(parameter, model, invocation, plan) : null;
        }
        if (input instanceof DeferredMessageEntityResolution && input instanceof HasMessage message) {
            if (canMatchFromMessageMetadata(parameter, message)) {
                return ignored -> null;
            }
            return null;
        }
        Entity<?> entity = getMatchingEntity(input, parameter);
        if (!matches(parameter, entity)) {
            return null;
        }
        Supplier<?> supplier = resolve(parameter, entity);
        return ignored -> supplier.get();
    }

    private static boolean canResolveModel(
            Parameter parameter, EntityMetadata.ModelParameter model, Object input,
            EntityMetadata.ExecutableParameters plan) {
        if (model.graphWrapped() && GraphChangeHandlerDecorator.excludedFromPayloadSelection(parameter)) {
            return false;
        }
        if (GraphChangeHandlerDecorator.resolvingGraphChange()) {
            return GraphChangeHandlerDecorator.suppliesGraph(parameter);
        }
        if (GraphChangeHandlerDecorator.suppliesGraph(parameter)) {
            return true;
        }
        MutationPlan.DirectReferences references = modelReferences(input, model, plan);
        if (model.collectionWrapped()) {
            if (!references.present()) {
                return false;
            }
            Optional<CommitAttempt> context = modelContext(input);
            return references.modelIds().isEmpty()
                   || context.map(value -> references.modelIds().stream()
                                   .allMatch(id -> value.resolveRead(id) != null))
                           .orElseGet(() -> input instanceof DeserializingMessage message
                                           && resolvedModelBinding(message, plan).isPresent());
        }
        if (references.present() && references.modelId() == null) {
            // A request without the ID is answered with a functional error when the argument is resolved.
            return isNullable(parameter) || requestWithoutModelContext(input);
        }
        Optional<CommitAttempt> context = modelContext(input);
        if (context.isEmpty()) {
            if (!(input instanceof DeserializingMessage message)) {
                return false;
            }
            Optional<ModelBinding> binding = resolvedModelBinding(message, plan);
            if (binding.isEmpty()) {
                return false;
            }
            if (dependsOnModel(parameter, model, message, references)) {
                // The handler would load this context anyway.
                try {
                    return binding.get().suits(parameter, model, message, references, plan);
                } catch (RuntimeException unreadable) {
                    // This handler fails with that when it is invoked, while other handlers still get the message.
                    return true;
                }
            }
            return true;
        }
        return suits(parameter, model, context.get().resolve(model.modelType(), model.associationProperty()));
    }

    /** A message or update with methods for several types of a Model uses those for the type that is stored. */
    private static boolean suits(Parameter parameter, EntityMetadata.ModelParameter model, Entity<?> entity) {
        return entity == null || entity.isEmpty() ? isNullable(parameter) || entity != null && model.graphWrapped()
                : model.modelType().isInstance(entity.get());
    }

    /** Whether another type of the same Model can be stored, such as another record of a sealed interface. */
    private static boolean oneOfSeveralTypes(EntityMetadata.ModelParameter model) {
        return EntityMetadata.widestModelType(model.modelType()) != model.modelType();
    }

    private static boolean requestWithoutModelContext(Object input) {
        return input instanceof DeserializingMessage message && message.getMessageType().isRequest()
               && modelContext(input).isEmpty();
    }

    /** Whether a message has already happened, so that it cannot be refused by a handler of which the Model is unsuitable. */
    static boolean canSkip(MessageType type) {
        return type == MessageType.EVENT || type == MessageType.NOTIFICATION || type == MessageType.SCHEDULE;
    }

    /**
     * Whether the Model of an event, notification or schedule handler has to be loaded while matching. The handler is
     * skipped if a non-null Model is absent, or if the Model has
     * another type. The Graph of a Model that does not exist is empty, but without an ancestor there is no Graph. The
     * check needs the handled message as the current message so the load uses its read boundary.
     */
    private static boolean dependsOnModel(
            Parameter parameter, EntityMetadata.ModelParameter model, DeserializingMessage message,
            MutationPlan.DirectReferences references) {
        return canSkip(message.getMessageType())
               && (references.present() && oneOfSeveralTypes(model)
                   || !(model.graphWrapped() && references.present()) && !isNullable(parameter))
               && DeserializingMessage.getCurrent() == message && !Entity.isLoading();
    }

    @SuppressWarnings("unchecked")
    private static Object modelArgument(
            Parameter parameter, EntityMetadata.ModelParameter model, Object input,
            EntityMetadata.ExecutableParameters plan) {
        if (GraphChangeHandlerDecorator.suppliesGraph(parameter)) {
            return GraphChangeHandlerDecorator.suppliedGraph(parameter);
        }
        MutationPlan.DirectReferences references = modelReferences(input, model, plan);
        if (model.collectionWrapped()) {
            return modelCollection(parameter, model, input, plan, references);
        }
        if (references.present() && references.modelId() == null) {
            if (isNullable(parameter)) {
                return null;
            }
            if (requestWithoutModelContext(input)) {
                throw ModelErrors.missingId(model.modelType());
            }
        }
        ModelGraphResolver fallback = documentFallbackResolver(input, plan);
        if (fallback != null && input instanceof DeserializingMessage message) {
            ModelBinding binding = modelBinding(message, plan);
            Graph<?> graph = binding.graph(parameter, model, references, fallback, modelRepository(input));
            if (graph != null) {
                if (model.graphWrapped()) { return graph; }
                // Ordinary Model parameters keep strict values, without materializing unrelated Graph targets.
                Entity<?> entity = binding.strictEntity(graph, fallback);
                if (entity.isPresent() || isNullable(parameter)) { return entity.get(); }
                throw missingModel(input, new IllegalStateException(
                        "Model parameter %s resolved to a missing or deleted model".formatted(parameter)));
            }
        }
        CommitAttempt context = modelContext(input).orElseGet(() ->
                input instanceof DeserializingMessage message ? modelContext(message, plan) : null);
        Entity<?> entity = context == null ? null
                : context.resolve(model.modelType(), model.associationProperty());
        if (entity != null && entity.isPresent() && !model.modelType().isInstance(entity.get())) { entity = null; }
        if (model.graphWrapped() && entity != null) {
            if (entity.isEmpty() && asksForSubtype(entity.type(), model)) {
                entity = ((Entity<Object>) entity).withType((Class<Object>) model.modelType());
            }
            return Graphs.lazy(entity, context, modelRepository(input));
        }
        if (entity == null || !entity.isPresent()) {
            if (isNullable(parameter)) {
                return null;
            }
            throw missingModel(input, new IllegalStateException(
                    "Model parameter %s in %s resolved to a missing or deleted %s model".formatted(
                            parameter, parameter.getDeclaringExecutable().toGenericString(),
                            model.modelType().getName())));
        }
        return entity.get();
    }

    /**
     * Whether only the parameter tells which type of the hierarchy is meant. An event handler gets a Model of any type, so
     * that one that does not exist is found as the type that the whole hierarchy has in common.
     */
    private static boolean asksForSubtype(Class<?> found, EntityMetadata.ModelParameter model) {
        return found != model.modelType() && found.isAssignableFrom(model.modelType());
    }

    /**
     * A request that addresses a Model that does not exist is answered with the functional Not found error, as an
     * update of that Model would be. Other messages have no sender to answer and keep the technical failure.
     */
    private static RuntimeException missingModel(Object input, IllegalStateException technicalFailure) {
        DeserializingMessage message = currentMessage(input);
        return message != null && message.getMessageType().isRequest()
                ? ModelErrors.notFound() : technicalFailure;
    }

    private static List<Graph<?>> modelCollection(
            Parameter parameter, EntityMetadata.ModelParameter model, Object input,
            EntityMetadata.ExecutableParameters plan, MutationPlan.DirectReferences references) {
        if (!references.present()) {
            throw new IllegalStateException(
                    "Graph collection parameter %s in %s has no payload property '%s'".formatted(
                            parameter, parameter.getDeclaringExecutable().toGenericString(),
                            model.associationProperty()));
        }
        if (references.modelIds().isEmpty()) {
            return List.of();
        }
        ModelGraphResolver fallback = documentFallbackResolver(input, plan);
        if (fallback != null && input instanceof DeserializingMessage message) {
            ModelBinding binding = modelBinding(message, plan);
            Map<String, Graph<?>> graphs = binding.graphs(fallback, modelRepository(input));
            if (graphs.keySet().containsAll(references.modelIds())) {
                return references.modelIds().stream().map(graphs::get).toList();
            }
        }
        CommitAttempt context = modelContext(input).orElseGet(() ->
                input instanceof DeserializingMessage message ? modelContext(message, plan) : null);
        if (context == null) {
            throw new IllegalStateException(
                    "No coherent model context is available for graph collection parameter " + parameter);
        }
        ModelRepository repository = modelRepository(input);
        List<Graph<?>> result = new ArrayList<>(references.modelIds().size());
        for (String modelId : references.modelIds()) {
            Entity<?> entity = context.resolveRead(modelId);
            if (entity == null) {
                throw new IllegalStateException(
                        "Model context does not contain '%s' required by graph collection parameter %s"
                                .formatted(modelId, parameter));
            }
            result.add(Graphs.lazy(entity, context, repository));
        }
        return List.copyOf(result);
    }

    private static ModelGraphResolver documentFallbackResolver(Object input, EntityMetadata.ExecutableParameters plan) {
        if (plan.values().stream().noneMatch(model -> model.graphWrapped() && Graphs.documentOnly(model.modelType()))
            || modelContext(input).isPresent() || Entity.isLoading()
            || !(input instanceof DeserializingMessage message)
            || message.getMessageType() != MessageType.EVENT && message.getMessageType() != MessageType.NOTIFICATION) {
            return null;
        }
        ModelRepository repository = modelRepository(input);
        return repository instanceof ModelGraphResolver resolver && resolver.documentFallbackEnabled()
               && CommitAttempt.currentReadContext(repository) == null ? resolver : null;
    }

    private static MutationPlan.DirectReferences modelReferences(
            Object input, EntityMetadata.ModelParameter parameter, EntityMetadata.ExecutableParameters plan) {
        Optional<CommitAttempt> context = modelContext(input);
        if (context.isPresent()) {
            MutationPlan.DirectReferences references = context.get().references(parameter);
            if (references != null) {
                return references;
            }
        }
        DeserializingMessage message = currentMessage(input);
        return message == null ? MutationPlan.DirectReferences.missing()
                : modelBinding(message, plan).resolution.references().getOrDefault(
                        parameter, MutationPlan.DirectReferences.missing());
    }

    private static Optional<CommitAttempt> modelContext(Object input) {
        if (input instanceof DeserializingMessage message) {
            Optional<CommitAttempt> direct = message.getContext(CommitAttempt.class);
            if (direct.isPresent()) {
                return direct;
            }
        }
        return DeserializingMessage.getOptionally()
                .flatMap(message -> message.getContext(CommitAttempt.class));
    }

    private static CommitAttempt modelContext(
            DeserializingMessage message, EntityMetadata.ExecutableParameters plan) {
        var binding = resolvedModelBinding(message, plan);
        if (binding.isEmpty() && message instanceof HasEntity && Entity.isApplying()) {
            throw new NoSuchElementException("No Model context for " + plan.executable().toGenericString()
                    + ". When composing updates in @InterceptApply, return the update payload"
                    + " instead of calling Graph.apply.");
        }
        return binding.orElseThrow().context(message);
    }

    private static Optional<ModelBinding> resolvedModelBinding(
            DeserializingMessage message, EntityMetadata.ExecutableParameters plan) {
        ModelBinding binding = modelBinding(message, plan);
        return binding.resolution.canLoadContext() ? Optional.of(binding) : Optional.empty();
    }

    private static ModelBinding modelBinding(
            DeserializingMessage message, EntityMetadata.ExecutableParameters plan) {
        return modelResolutionCache(message).bindings.computeIfAbsent(
                plan.executable(), ignored -> new ModelBinding(MutationPlan.bind(message, plan)));
    }

    private static ModelResolutionCache modelResolutionCache(DeserializingMessage message) {
        return message.computeContextIfAbsent(ModelResolutionCache.class, ignored -> new ModelResolutionCache());
    }

    private static ModelRepository currentModelRepository(DeserializingMessage message) {
        return Fluxzero.get().modelRepository().forNamespace(getConsumerNamespace(message));
    }

    private static DeserializingMessage currentMessage(Object input) {
        return input instanceof DeserializingMessage message
                ? message : DeserializingMessage.getOptionally().orElse(null);
    }

    private static ModelRepository modelRepository(Object input) {
        DeserializingMessage message = currentMessage(input);
        return message == null ? Fluxzero.get().modelRepository() : currentModelRepository(message);
    }

    private static final class ModelBinding {
        private final MutationPlan.Resolution resolution;
        private volatile CommitAttempt context;
        private Set<Parameter> skipped;
        private Map<String, ModelGraphResolver.Identity> identities;
        private Map<String, Graph<?>> graphs;

        private synchronized Map<String, Graph<?>> graphs(ModelGraphResolver resolver, ModelRepository repository) {
            if (graphs == null) {
                Map<String, Class<?>> types = new LinkedHashMap<>();
                resolution.models().forEach(model -> types.put(model.modelId(), model.modelType()));
                identities = resolver.resolveBoundGraphIdentities(types);
                graphs = new LinkedHashMap<>();
                identities.forEach((requested, identity) -> {
                    Class<?> type = identity.entity() instanceof ModelGraphResolver.HeadValue head
                            ? head.type() : types.get(requested);
                    graphs.put(requested, graph(identity, type, repository));
                });
            }
            return graphs;
        }

        private static Graph<?> graph(ModelGraphResolver.Identity identity, Class<?> type, ModelRepository repository) {
            return GraphState.identity(identity.modelId(), identity.modelId(), true, type, repository)
                    .retainIdentity(identity).valueHistory(identity.historical()).root();
        }

        private Graph<?> graph(Parameter parameter, EntityMetadata.ModelParameter model,
                               MutationPlan.DirectReferences references, ModelGraphResolver resolver,
                               ModelRepository repository) {
            Map<String, Graph<?>> bound = graphs(resolver, repository);
            if (references.present()) {
                Graph<?> graph = bound.get(references.modelId());
                return graph != null && asksForSubtype(graph.type(), model)
                        ? graph(identities.get(references.modelId()), model.modelType(), repository) : graph;
            }
            Map<String, Graph<?>> ancestors = new LinkedHashMap<>();
            bound.values().forEach(source -> source.ancestor(model.modelType())
                    .ifPresent(parent -> ancestors.put(parent.id().toString(), parent)));
            if (ancestors.size() > 1) {
                throw new IllegalStateException("Multiple ancestors match model parameter " + parameter);
            }
            return ancestors.isEmpty() ? null : ancestors.values().iterator().next();
        }

        private Entity<?> strictEntity(Graph<?> graph, ModelGraphResolver resolver) {
            String id = graph.id().toString();
            ModelGraphResolver.Identity identity = identities.values().stream()
                    .filter(value -> id.equals(value.modelId())).findFirst().orElseGet(() ->
                            resolver.resolveBoundGraphIdentities(Map.of(id, graph.type())).get(id));
            return identity.entity().get();
        }

        /** Whether there is a Model of the right type for this parameter, or a Graph of it. */
        private boolean suits(Parameter parameter, EntityMetadata.ModelParameter model, DeserializingMessage message,
                              MutationPlan.DirectReferences references, EntityMetadata.ExecutableParameters plan) {
            ModelGraphResolver fallback = documentFallbackResolver(message, plan);
            Graph<?> graph = fallback == null ? null
                    : graph(parameter, model, references, fallback, modelRepository(message));
            if (graph != null && model.graphWrapped() && !(references.present() && oneOfSeveralTypes(model))) { return true; }
            // The Model with the given ID is found by that ID, as it can have another type.
            Entity<?> entity = graph != null ? strictEntity(graph, fallback)
                    : references.present() ? context(message).resolveRead(references.modelId())
                    : context(message).resolve(model.modelType(), model.associationProperty());
            if (EntityParameterResolver.suits(parameter, model, entity)) { return true; }
            if ((entity == null || entity.isEmpty()) && firstSkip(parameter) && log.isInfoEnabled()) {
                // INFO on purpose: WARN and above are forwarded to the error log, and an absent Model is often
                // an expected reason not to react.
                log.info("Skipped {} for {} {}: {}{} does not exist. Declare the parameter @Nullable to "
                         + "handle the message without it.",
                         parameter.getDeclaringExecutable().toGenericString(),
                         message.getMessageType().name().toLowerCase(), message.getPayloadClass().getSimpleName(),
                         model.modelType().getSimpleName(),
                         references.present() ? " '" + references.modelId() + "'" : "");
            }
            return false;
        }

        /** Whether this is the first time the handled message skips the handler for this parameter. */
        private synchronized boolean firstSkip(Parameter parameter) {
            if (skipped == null) {
                skipped = new HashSet<>(2);
            }
            return skipped.add(parameter);
        }

        private ModelBinding(MutationPlan.Resolution resolution) {
            this.resolution = resolution;
        }

        private CommitAttempt context(DeserializingMessage message) {
            CommitAttempt result = context;
            if (result == null) {
                synchronized (this) {
                    result = context;
                    if (result == null) {
                        context = result = currentModelRepository(message)
                                .loadContext(resolution);
                    }
                }
            }
            return result;
        }
    }

    private static final class ModelResolutionCache {
        private final Map<Executable, ModelBinding> bindings = new ConcurrentHashMap<>();
    }

    /**
     * Attempts to retrieve an {@link Entity} instance matching the given method parameter.
     * <p>
     * The search is performed on:
     * <ul>
     *   <li>{@link HasEntity} input types (directly returning the contained entity)</li>
     *   <li>{@link HasMessage} input types (by extracting aggregate metadata and loading the entity)</li>
     * </ul>
     *
     * @param input     the message or entity context
     * @param parameter the method parameter being resolved
     * @return the matching {@link Entity} or {@code null} if not resolvable
     */
    protected Entity<?> getMatchingEntity(Object input, Parameter parameter) {
        if (input instanceof HasEntity) {
            return ((HasEntity) input).getEntity();
        } else if (input instanceof HasMessage message) {
            if (!isLegacyMessageParameter(parameter)) {
                return null;
            }
            var type = Entity.getAggregateType(message);
            String aggregateId = Entity.getAggregateId(message);
            if (aggregateId != null) {
                if (!isCompatibleAggregateParameter(parameter, type)) {
                    return null;
                }
                Entity<?> entity = loadAggregate(input, aggregateId, type);
                return entity != null && isAssignable(parameter, entity)
                       && (entity.isPresent() || entity.sequenceNumber() > -1L) ? entity : null;
            }
            if (type != null && (Entity.class.isAssignableFrom(parameter.getType())
                                 || parameter.getType().isAssignableFrom(type))) {
                return message.computeRoutingKey()
                        .map(possibleEntityId -> loadEntity(input, possibleEntityId))
                        .filter(e -> isAssignable(parameter, e))
                        .filter(e -> e.isPresent() || e.sequenceNumber() > -1L)
                        .orElse(null);
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    Entity<?> loadAggregate(String aggregateId, Class<?> aggregateType) {
        return playbackToHandledMessage(currentRepository().load(aggregateId, (Class) aggregateType));
    }

    private Entity<?> loadAggregate(Object input, String aggregateId, Class<?> aggregateType) {
        return cachedEntity(input, new EntityCacheKey("aggregate", aggregateId, aggregateType),
                            () -> Fluxzero.getOptionally()
                                    .map(fc -> loadAggregate(aggregateId, aggregateType)).orElse(null));
    }

    private Entity<?> loadEntity(Object input, String entityId) {
        return cachedEntity(input, new EntityCacheKey("entity", entityId, null),
                            () -> Fluxzero.getOptionally()
                                    .map(fc -> loadEntity(entityId)).orElse(null));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private Entity<?> loadEntity(String entityId) {
        AggregateRepository repository = currentRepository();
        Entity<?> aggregate = playbackToHandledMessage(repository.loadFor(entityId, Object.class));
        return aggregate.getEntity(entityId).orElseGet(
                () -> playbackToHandledMessage(repository.load(entityId, (Class) Object.class)));
    }

    private AggregateRepository currentRepository() {
        AggregateRepository repository = Fluxzero.get().aggregateRepository();
        DeserializingMessage current = DeserializingMessage.getCurrent();
        return current != null && (current.getMessageType() == MessageType.EVENT
                                   || current.getMessageType() == MessageType.NOTIFICATION)
                ? repository.forNamespace(getConsumerNamespace(current)) : repository;
    }

    private static <T> Entity<T> playbackToHandledMessage(Entity<T> entity) {
        DeserializingMessage message = DeserializingMessage.getCurrent();
        if (message != null && (message.getMessageType() == MessageType.EVENT
                                || message.getMessageType() == MessageType.NOTIFICATION)
            && !Entity.isApplying()
            && entity.id().toString().equals(Entity.getAggregateId(message))
            && entity.rootConfiguration().eventSourced()
            && entity.sequenceNumber() >= 0L) {
            return entity.playBackToEvent(message.getIndex(), message.getMessageId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Could not load entity %s of type %s for event %s. Entity (%s) started at event %s"
                                    .formatted(entity.id(), entity.type().getSimpleName(), message.getIndex(),
                                               entity, entity.lastEventIndex())));
        }
        return entity;
    }

    private Entity<?> cachedEntity(Object input, EntityCacheKey key, Supplier<Entity<?>> loader) {
        if (input instanceof DeserializingMessage message && DeserializingMessage.getCurrent() == message) {
            return message.computeContextIfAbsent(EntityResolutionCache.class, ignored -> new EntityResolutionCache())
                    .get(key, loader);
        }
        return loader.get();
    }

    private boolean canMatchFromMessageMetadata(Parameter parameter, HasMessage message) {
        if (getClass() == EntityParameterResolver.class && !isLegacyMessageParameter(parameter)) {
            return false;
        }
        Class<?> aggregateType = Entity.getAggregateType(message);
        String aggregateId = Entity.getAggregateId(message);
        if (aggregateId != null) {
            return isCompatibleAggregateParameter(parameter, aggregateType);
        }
        return aggregateType != null && (Entity.class.isAssignableFrom(parameter.getType())
                                         || parameter.getType().isAssignableFrom(aggregateType))
               && message.computeRoutingKey().isPresent();
    }

    private boolean isCompatibleAggregateParameter(Parameter parameter, Class<?> aggregateType) {
        if (aggregateType == null) {
            return false;
        }
        Class<?> parameterType = getEntityParameterType(parameter);
        return parameterType.isAssignableFrom(aggregateType);
    }

    /**
     * Returns {@code true} if the entity or any of its parents match the expected parameter type, respecting nullable
     * flags on parameters.
     */
    protected boolean matches(Parameter parameter, Entity<?> entity) {
        if (entity == null) {
            return false;
        }
        if (isAssignable(parameter, entity)) {
            return true;
        }
        return matches(parameter, entity.parent());
    }

    /**
     * Returns a {@link Supplier} that returns the entity if the entity or any of its parents match the expected
     * parameter type.
     */
    protected Supplier<?> resolve(Parameter parameter, Entity<?> entity) {
        if (entity == null) {
            return () -> null;
        }
        if (isAssignable(parameter, entity)) {
            return Entity.class.isAssignableFrom(parameter.getType()) ? () -> entity : entity::get;
        }
        return resolve(parameter, entity.parent());
    }

    private boolean isAssignable(Parameter parameter, Entity<?> entity) {
        Class<?> eType = entity.type();
        Class<?> pType = getEntityParameterType(parameter);
        return entity.get() == null
                ? (!checkCompatibility || isNullable(parameter) || Entity.class.isAssignableFrom(parameter.getType()))
                  && (pType.isAssignableFrom(eType) || eType.isAssignableFrom(pType))
                : pType.isAssignableFrom(eType);
    }

    private Class<?> getEntityParameterType(Parameter parameter) {
        if (Entity.class.equals(parameter.getType())) {
            Type parameterizedType = parameter.getParameterizedType();
            if (parameterizedType instanceof ParameterizedType) {
                Type[] actualTypeArguments = ((ParameterizedType) parameterizedType).getActualTypeArguments();
                if (actualTypeArguments.length == 1) {
                    Type actualType = actualTypeArguments[0];
                    if (actualType instanceof Class<?>) {
                        return (Class<?>) actualType;
                    } else if (actualType instanceof WildcardType) {
                        Type[] lowerBounds = ((WildcardType) actualType).getLowerBounds();
                        if (lowerBounds.length == 0) {
                            return Object.class;
                        } else {
                            Type lowerBound = lowerBounds[0];
                            if (lowerBound instanceof Class<?>) {
                                return (Class<?>) lowerBound;
                            } else if (lowerBound instanceof ParameterizedType) {
                                lowerBound = ((ParameterizedType) lowerBound).getRawType();
                                if (lowerBound instanceof Class<?>) {
                                    return (Class<?>) lowerBound;
                                }
                            }
                        }
                    }
                }
            }
            return Object.class;
        }
        return parameter.getType();
    }

    /**
     * Indicates that this resolver contributes to disambiguating handler methods when multiple handlers are present in
     * the same target class.
     *
     * <p>This is useful when more than one method matches a message, and the framework must
     * decide which method is more specific. If this returns {@code true}, the resolver's presence and compatibility
     * with the parameter may influence which handler is selected.
     *
     * @return true, signaling that this resolver helps determine method specificity
     */
    @Override
    public boolean determinesSpecificity() {
        return true;
    }

    private record EntityCacheKey(String source, String id, Class<?> type) {
    }

    private static class EntityResolutionCache {
        private final Map<EntityCacheKey, Object> entities = new ConcurrentHashMap<>();

        Entity<?> get(EntityCacheKey key, Supplier<Entity<?>> loader) {
            Object result = entities.computeIfAbsent(key, ignored -> {
                Entity<?> entity = loader.get();
                return entity == null ? NO_ENTITY : entity;
            });
            return result == NO_ENTITY ? null : (Entity<?>) result;
        }
    }
}
