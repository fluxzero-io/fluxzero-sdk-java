/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;

import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace;

/**
 * The state that Model parameters see when an update is applied to the value of a loaded Model in memory, outside a
 * commit.
 * <p>
 * The loaded Model supplies its own value, also when it was changed in memory before. Other Models have the value that
 * the same Graph gave them, or else the one that the active operation reads. Without an active operation that is the
 * stored state.
 * <p>
 * This does not cover what the body of an {@code @Apply} does in memory. Its result has to be the same when the Model
 * is rebuilt from its events, where such reads are neither retained with the event nor safe from loading the Model that
 * is being rebuilt.
 */
final class ModelPreview {
    private static final ThreadLocal<ModelPreview> current = new ThreadLocal<>();
    /** The Graph on which the next operation on an Entity runs. */
    private static final ThreadLocal<Changes> graph = new ThreadLocal<>();

    private final boolean enabled;
    /** The Graph on which this operation runs, or null for an operation on an Entity. */
    private final Changes changes;

    private ModelPreview(Changes changes) {
        this.changes = changes;
        enabled = !insideApply();
    }

    /** Whether this runs in the body of an {@code @Apply}, or while a Model or aggregate is rebuilt. */
    private static boolean insideApply() {
        return Entity.isLoading() || Entity.isApplying() || CommitAttempt.insideApply();
    }

    /** Lets the operation on a Model of this Graph see the other changes that were made in it. */
    static <R> R withGraph(ModelRepository repository, Map<String, Entity<?>> localValues, Supplier<R> operation) {
        return with(graph, new Changes(repository, localValues), operation);
    }

    /** Applies the message to a loaded Model. */
    static <T> Entity<T> apply(DeserializingMessage message, Function<DeserializingMessage, Entity<T>> operation) {
        ModelPreview preview = new ModelPreview(graph.get());
        // A message that is being handled may not bind the state of its own evaluation here.
        DeserializingMessage applied = preview.enabled && message.getContext(CommitAttempt.class).isPresent()
                ? new PreviewMessage(message) : message;
        return preview.run(() -> operation.apply(applied));
    }

    /** What the operation itself loads and changes is not part of the Graph on which it runs. */
    private <R> R run(Supplier<R> operation) {
        return with(current, this, () -> changes == null ? operation.get() : with(graph, null, operation));
    }

    private static <S, R> R with(ThreadLocal<S> scope, S value, Supplier<R> operation) {
        S previous = scope.get();
        if (value == null) { scope.remove(); } else { scope.set(value); }
        try {
            return operation.get();
        } finally {
            if (previous == null) { scope.remove(); } else { scope.set(previous); }
        }
    }

    /** The message whose Model parameters are bound to the loaded Model of this input, or null for other input. */
    static DeserializingMessage message(Object input) {
        return input instanceof DeserializingMessage message && applies(message)
               && input instanceof HasEntity target && isModel(target.getEntity()) ? message : null;
    }

    private static boolean applies(DeserializingMessage message) {
        ModelPreview preview = current.get();
        return preview != null && preview.enabled && message.getContext(CommitAttempt.class).isEmpty();
    }

    private static boolean isModel(Entity<?> entity) {
        return entity.root() instanceof ModelRoot<?> root && root.id() != null && root.type() != null
               && EntityMetadata.of(root.type()).isModel();
    }

    /** The state for the Model parameters of one method, given the {@link #message(Object)} of its input. */
    static CommitAttempt context(DeserializingMessage message, Entity<?> entity,
                                 EntityMetadata.ExecutableParameters parameters) {
        Entity<?> root = entity.root();
        ModelPreview preview = current.get();
        Contexts known = message.getContext(Contexts.class)
                .filter(contexts -> contexts.root == root && contexts.preview == preview).orElse(null);
        if (known == null) { message.putContext(Contexts.class, known = new Contexts(root, preview)); }
        CommitAttempt result = known.values.get(parameters);
        if (result == null) {
            known.values.put(parameters, result = load(message, root, preview.changes, parameters));
        }
        return result;
    }

    /** The repository of the loaded Model, as far as the operation tells. */
    static ModelRepository repository(DeserializingMessage message) {
        return repository(message, current.get().changes);
    }

    private static ModelRepository repository(DeserializingMessage message, Changes changes) {
        return changes != null && changes.repository != null ? changes.repository
                : Fluxzero.getOptionally().map(fluxzero -> fluxzero.modelRepository().forNamespace(
                        getConsumerNamespace(message))).orElse(null);
    }

    /** For an apply in memory, throws if the method requires another Model than the loaded one that does not exist. */
    static void requireOtherModels(DeserializingMessage message, Entity<?> entity, Executable method) {
        if (!isModel(entity) || !applies(message)) { return; }
        EntityMetadata.ExecutableParameters parameters = EntityMetadata.modelParameters(method);
        CommitAttempt context = context(message, entity, parameters);
        for (EntityMetadata.ModelParameter parameter : parameters.values()) {
            if (selectsRoot(parameter, entity.root().type()) || parameter.collectionWrapped()
                || parameter.entityWrapped() || parameter.graphWrapped()
                || ReflectionUtils.isNullable(parameter.parameter())) { continue; }
            MutationPlan.DirectReferences references = context.references(parameter);
            if (references != null && references.present() && references.modelId() == null) {
                throw ModelErrors.missingId(parameter.modelType());
            }
            Entity<?> model = context.resolve(parameter.modelType(), parameter.associationProperty());
            if (model == null || model.isEmpty()) { throw ModelErrors.notFound(); }
        }
    }

    private static CommitAttempt load(DeserializingMessage message, Entity<?> root, Changes graph,
                                      EntityMetadata.ExecutableParameters parameters) {
        String id = root.id().toString();
        Map<String, Entity<?>> changed = new LinkedHashMap<>(graph == null ? Map.of() : graph.localValues);
        changed.put(id, root);

        ModelRepository repository = repository(message, graph);
        MutationPlan.Resolution resolution = resolution(message, root, parameters, target ->
                !changed.containsKey(target.modelId()) && isAlias(target, root, repository));
        releasedAliases(resolution, changed, repository);
        CommitAttempt active = repository == null ? null : CommitAttempt.currentReadContext(repository);
        boolean graphs = parameters.values().stream().anyMatch(EntityMetadata.ModelParameter::graphWrapped);
        boolean complete = !resolution.hasAncestorDependencies()
                && resolution.models().stream().allMatch(target -> changed.containsKey(target.modelId()));
        if (active != null) {
            if (graphs || !complete) { active.ensureReadBoundary(); }
            Map<String, Entity<?>> visible = new LinkedHashMap<>(active.graphEntities());
            visible.putAll(changed);
            CommitAttempt context = complete ? create(active.readStateIndex(), resolution, changed)
                    : active.readResolver().resolveModels(resolution, active.readStateIndex(), values(visible));
            context = context.withEntities(visible);
            context.previewed(changed.keySet());
            context.joinReads(active);
            return context;
        }
        // The repository chooses the boundary at which a Graph is read.
        if (repository == null || complete && !graphs) {
            return create(((ModelRoot<?>) root).stateIndex(), resolution, changed);
        }
        CommitAttempt loaded = repository instanceof DefaultModelRepository standard
                               && resolution.hasAncestorDependencies()
                               && !(changed.size() == 1 && hasStoredParents(root, standard))
                ? standard.loadContext(resolution, values(changed))
                // The Models of a Graph can be newer than what the cache knows, as after a commit of this thread.
                : graphs && repository instanceof DefaultModelRepository standard
                ? standard.loadCurrentContext(resolution, Map.of(), true) : repository.loadContext(resolution);
        return loaded.withEntities(changed);
    }

    /** Whether this selects the loaded Model by an alias. The ID of another Model has precedence. */
    private static boolean isAlias(MutationPlan.ResolvedModel target, Entity<?> root, ModelRepository repository) {
        String reference = target.modelId();
        return root.aliases().stream().anyMatch(alias -> alias != null && alias.toString().equals(reference))
               && (repository == null || root.id().toString().equals(
                       String.valueOf(repository.load(reference, target.modelType()).id())));
    }

    /** An alias that a stored Model no longer has after the changes in memory does not select any Model. */
    private static void releasedAliases(MutationPlan.Resolution resolution, Map<String, Entity<?>> changed,
                                        ModelRepository repository) {
        if (repository == null) { return; }
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            String reference = target.modelId();
            EntityMetadata metadata = EntityMetadata.of(target.modelType());
            if (changed.containsKey(reference) || !metadata.hasAliases()) { continue; }
            Entity<?> owner = changed.get(String.valueOf(repository.load(reference, target.modelType()).id()));
            if (owner != null && owner.aliases().stream().noneMatch(
                    alias -> alias != null && alias.toString().equals(reference))) {
                changed.put(reference, ImmutableModelRoot.initial(
                        reference, target.modelType(), metadata.entityIdName(), null));
            }
        }
    }

    private static CommitAttempt create(long stateIndex, MutationPlan.Resolution resolution,
                                        Map<String, Entity<?>> changed) {
        Map<String, Entity<?>> models = new LinkedHashMap<>();
        resolution.models().forEach(target -> models.put(target.modelId(), changed.get(target.modelId())));
        return CommitAttempt.create(stateIndex, resolution, models);
    }

    private static Map<String, Object> values(Map<String, Entity<?>> entities) {
        Map<String, Object> result = new LinkedHashMap<>();
        entities.forEach((id, entity) -> result.put(id, entity.get()));
        return result;
    }

    /** The ancestors can then be read as those of the stored Model, for which the cache may know them. */
    private static boolean hasStoredParents(Entity<?> root, DefaultModelRepository repository) {
        Class<?> type = root.type();
        EntityMetadata metadata = EntityMetadata.of(type);
        if (!metadata.rootConfiguration().orElseThrow().cached()) { return false; }
        String id = root.id().toString();
        Entity<?> stored = repository.load(id, type);
        return stored == root || root.isPresent() && stored.isPresent() && stored.type() == type
               && metadata.parentRelationships(id, stored.get()).equals(metadata.parentRelationships(id, root.get()));
    }

    /** As in a commit through a Graph, the loaded Model is the target, whichever ID the update has for its type. */
    private static MutationPlan.Resolution resolution(
            DeserializingMessage message, Entity<?> root, EntityMetadata.ExecutableParameters parameters,
            Predicate<MutationPlan.ResolvedModel> isAlias) {
        String id = root.id().toString();
        MutationPlan.Resolution bound = MutationPlan.bind(message, parameters);
        Class<?> type = root.type();
        String idProperty = EntityMetadata.of(type).entityIdName();
        Map<EntityMetadata.ModelParameter, MutationPlan.DirectReferences> references =
                new LinkedHashMap<>(bound.references());
        parameters.values().stream().filter(parameter -> selectsRoot(parameter, type)).forEach(
                parameter -> references.put(parameter, new MutationPlan.DirectReferences(true, id, List.of())));
        Map<String, MutationPlan.ResolvedModel> targets = new LinkedHashMap<>();
        List<String> rootProperties = new ArrayList<>(List.of(idProperty));
        for (MutationPlan.ResolvedModel target : bound.models()) {
            List<String> properties = target.sourceProperties();
            if (EntityMetadata.compatibleTypes(type, target.modelType())) {
                // Another property can select the loaded Model as well, or the Model that has the ID of the update.
                properties = properties.stream().filter(property -> !property.equals(idProperty)).toList();
                // As in a commit, a collection may not select it by an alias.
                boolean selected = target.modelId().equals(id) || references.values().stream().noneMatch(
                        reference -> reference.modelIds().contains(target.modelId())) && isAlias.test(target);
                if (selected) { rootProperties.addAll(properties); }
                if (selected || properties.isEmpty()) { continue; }
            }
            targets.put(target.modelId(), new MutationPlan.ResolvedModel(
                    target.modelId(), target.modelType(), target.access(), properties));
        }
        targets.put(id, new MutationPlan.ResolvedModel(id, type, MutationPlan.Access.READ_ONLY, rootProperties));
        return new MutationPlan.Resolution(List.copyOf(targets.values()), List.of(),
                bound.ancestorDependencies().stream().filter(dependency -> dependency.association() != null
                        || !EntityMetadata.compatibleTypes(type, dependency.modelType())).toList(), references);
    }

    /** Whether a parameter receives the Model itself, instead of another one of the same type. */
    static boolean selectsRoot(EntityMetadata.ModelParameter parameter, Class<?> rootType) {
        return parameter.associationProperty() == null && !parameter.collectionWrapped()
               && EntityMetadata.compatibleTypes(parameter.modelType(), rootType);
    }

    /** The changes that were made in a Graph before an operation on it. */
    private record Changes(ModelRepository repository, Map<String, Entity<?>> localValues) {}

    /** What one operation loaded for one message. The filter and the invocation of a method share it. */
    private static final class Contexts {
        private final Entity<?> root;
        private final ModelPreview preview;
        private final Map<EntityMetadata.ExecutableParameters, CommitAttempt> values = new ConcurrentHashMap<>();

        private Contexts(Entity<?> root, ModelPreview preview) {
            this.root = root;
            this.preview = preview;
        }
    }

    private static final class PreviewMessage extends DeserializingMessage {
        private PreviewMessage(DeserializingMessage message) {
            super(message);
            withoutContext(CommitAttempt.class);
        }
    }
}
