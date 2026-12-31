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

import io.fluxzero.common.api.modeling.ModelGraphPathOverride;
import io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDocumentMutation;
import io.fluxzero.common.api.modeling.ModelGraphEdge;
import io.fluxzero.common.api.modeling.ModelRelationship;
import io.fluxzero.common.api.search.ModelGraphComposition;
import io.fluxzero.common.reflection.DefaultMemberInvoker;
import io.fluxzero.common.reflection.GenericTypeResolver;
import io.fluxzero.common.reflection.MemberInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.web.ApiDoc;
import jakarta.annotation.Nullable;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static io.fluxzero.common.reflection.ReflectionUtils.getGenericPropertyType;
import static io.fluxzero.common.reflection.ReflectionUtils.getPropertyName;
import static io.fluxzero.common.reflection.ReflectionUtils.getPropertyType;

/**
 * Cached structural metadata for an entity, persisted root, or type containing model handlers.
 * <p>
 * Instances are owned by {@link ReflectionUtils.TypeMetadata}; callers must use {@link #of(Class)} instead of
 * constructing or caching this metadata independently.
 */
public final class EntityMetadata {
    private final Class<?> type;
    private final Model model;
    private final String localModelName;
    private final Aggregate aggregate;
    private final RootConfiguration rootConfiguration;
    private final Property entityId;
    private final String entityIdPrefix;
    private final String entityIdPostfix;
    private final boolean parentScopedEntityId;
    private final List<AliasProperty> aliasProperties;
    private final List<ParentReference> parentReferences;
    private final List<ParentReference> constrainedParentReferences;
    private final List<HandlerMethod> handlerMethods;
    private final List<DeadlinePlan.Declaration> deadlines;
    private final List<Property> assertionFields;
    private final int revision;
    private volatile Boolean selfReferentialMember;
    private volatile Boolean searchable;

    /**
     * Returns the centrally cached entity metadata for a Java type.
     */
    public static EntityMetadata of(Class<?> type) {
        return ReflectionUtils.getTypeMetadata(type)
                .specializedMetadata(EntityMetadata.class, EntityMetadata::new);
    }

    /**
     * Returns and validates the centrally cached metadata, including all statically typed parent relations reachable
     * from this type, and that each {@link Member} of a Model can be updated without changing the Model itself.
     * <p>
     * Same-type recursive relations and relations using untyped IDs are checked for concrete ID cycles when their
     * relationship deltas are committed.
     */
    public static EntityMetadata validate(Class<?> type) {
        EntityMetadata result = of(type);
        ReflectionUtils.getTypeMetadata(type)
                .specializedMetadata(
                        TypeValidation.class,
                        ignored -> {
                            result.validateParentGraph();
                            if (result.isModel()) { EmbeddedModelPlan.requireWithers(type); }
                            return TypeValidation.INSTANCE;
                        });
        return result;
    }

    /**
     * Returns whether a model handler can structurally consume the supplied payload type.
     */
    public static boolean acceptsPayload(
            HandlerMethod handler, Class<?> payloadType) {
        boolean unmatchedDomainParameter = false;
        for (Parameter parameter : handler.executable().getParameters()) {
            if (handler.modelParameters().stream()
                    .anyMatch(model -> model.parameter().equals(parameter))) {
                continue;
            }
            Class<?> type = parameter.getType();
            if (type.isAssignableFrom(payloadType)) {
                return true;
            }
            if (!type.equals(Instant.class)
                && !type.equals(io.fluxzero.common.api.Metadata.class)
                && !type.equals(Message.class)
                && !type.equals(DeserializingMessage.class)) {
                unmatchedDomainParameter = true;
            }
        }
        return !unmatchedDomainParameter;
    }

    /** Returns the given concrete Model type and each of its supertypes that is a Model type as well. */
    static List<Class<?>> modelTypes(Class<?> type) {
        LinkedHashSet<Class<?>> types = new LinkedHashSet<>();
        types.add(type);
        for (Class<?> parent = type.getSuperclass(); parent != null; parent = parent.getSuperclass()) { types.add(parent); }
        types.addAll(ReflectionUtils.getAllInterfaces(type));
        return types.stream().filter(candidate -> candidate == type || of(candidate).isModel()).toList();
    }

    /** Returns the given type and, if it is sealed, each of its subtypes, supertypes first. */
    static Set<Class<?>> permittedTypes(Class<?> type) {
        Set<Class<?>> result = new LinkedHashSet<>(List.of(type));
        if (type.isSealed()) {
            for (Class<?> subtype : type.getPermittedSubclasses()) { result.addAll(permittedTypes(subtype)); }
        }
        return result;
    }

    /**
     * Returns the widest type of the Model that the given type is or belongs to, such as the sealed interface of its
     * records. A supertype without an ID of its own is not a type of the same Model.
     */
    static Class<?> widestModelType(Class<?> type) {
        EntityMetadata metadata = of(type);
        Class<?> result = metadata.widestModelType;
        if (result == null) {
            result = type;
            for (Class<?> candidate : modelTypes(type)) {
                if (candidate.isAssignableFrom(result) && of(candidate).entityIdName() != null) { result = candidate; }
            }
            metadata.widestModelType = result;
        }
        return result;
    }

    /** Returns the narrowest type of which both are a subtype. They must have the same {@link #widestModelType}. */
    static Class<?> commonModelType(Class<?> left, Class<?> right) {
        if (left.isAssignableFrom(right)) { return left; }
        Class<?> result = widestModelType(left);
        for (Class<?> candidate : modelTypes(left)) {
            if (candidate.isAssignableFrom(right) && result.isAssignableFrom(candidate)) { result = candidate; }
        }
        return result;
    }

    /** Returns whether two declared model types can describe the same runtime value. */
    public static boolean compatibleTypes(Class<?> left, Class<?> right) {
        return left.isAssignableFrom(right) || right.isAssignableFrom(left);
    }

    /**
     * Returns the root annotation settings without requiring the type to form a complete entity model.
     * Structural annotation discovery is served by the central {@link ReflectionUtils.TypeMetadata} cache.
     */
    static Optional<RootConfiguration> rootConfiguration(Class<?> type) {
        ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(type);
        return Optional.ofNullable(rootConfiguration(
                type, metadata.typeAnnotation(Model.class),
                metadata.typeAnnotation(Aggregate.class)));
    }

    private volatile Class<?> widestModelType;

    private EntityMetadata(Class<?> type) {
        this.type = type;
        ReflectionUtils.TypeMetadata typeMetadata = ReflectionUtils.getTypeMetadata(type);
        this.model = typeMetadata.typeAnnotation(Model.class);
        this.deadlines = DeadlinePlan.inspect(type);
        Model declaredModel = type.getDeclaredAnnotation(Model.class);
        this.localModelName = model == null ? null : validateModelName(
                type, declaredModel == null ? "" : declaredModel.name());
        this.aggregate = typeMetadata.typeAnnotation(Aggregate.class);
        this.revision = ClientUtils.getRevisionNumberForType(type);
        this.rootConfiguration = rootConfiguration(type, model, aggregate);
        if (model != null) {
            validateGraphProjection(model);
        }

        List<? extends AccessibleObject> entityIds = typeMetadata.annotatedProperties(EntityId.class);
        if (model != null && entityIds.size() != 1) {
            throw invalid("%s must declare exactly one @EntityId property, but found %d"
                                  .formatted(type.getName(), entityIds.size()));
        }
        AccessibleObject entityIdMember = entityIds.isEmpty() ? null : entityIds.getFirst();
        this.entityId = entityIdMember == null ? null : property(entityIdMember);
        EntityId entityIdAnnotation = entityIdMember == null ? null
                : ReflectionUtils.getAnnotationAs(entityIdMember, EntityId.class, EntityId.class).orElseThrow();
        this.entityIdPrefix = entityIdAnnotation == null ? "" : entityIdAnnotation.prefix();
        this.entityIdPostfix = entityIdAnnotation == null ? "" : entityIdAnnotation.postfix();
        this.parentScopedEntityId = entityIdAnnotation != null && entityIdAnnotation.parentScoped();
        if (model != null) {
            validateScalarId(entityId, "@EntityId");
        }

        this.aliasProperties = typeMetadata.annotatedProperties(Alias.class).stream()
                .map(member -> {
                    Alias annotation = ReflectionUtils.getAnnotationAs(
                                    member, Alias.class, Alias.class)
                            .orElseThrow();
                    return new AliasProperty(
                            property(member), annotation.prefix(), annotation.postfix());
                })
                .toList();

        this.parentReferences = inspectParentReferences(typeMetadata);
        this.constrainedParentReferences = parentReferences.stream().filter(ParentReference::constrained).toList();
        if (aggregate != null && !parentReferences.isEmpty()) {
            throw invalid("@Parent is not supported on @Aggregate types: %s".formatted(type.getName()));
        }
        if (parentScopedEntityId) {
            if (model == null) {
                throw invalid("@EntityId(parentScoped = true) is only supported on @Model types, but was found on %s"
                                      .formatted(type.getName()));
            }
            if (parentReferences.isEmpty()) {
                throw invalid("@EntityId(parentScoped = true) on %s requires at least one @Parent"
                                      .formatted(type.getName()));
            }
            if (parentReferences.stream().anyMatch(reference -> reference.parentModelTypes().isEmpty())) {
                throw invalid("Every @Parent on parent-scoped model %s must declare or infer its parent model type"
                                      .formatted(type.getName()));
            }
        }
        this.assertionFields = typeMetadata.annotatedProperties(AssertLegal.class).stream()
                .filter(Field.class::isInstance)
                .map(EntityMetadata::property).toList();
        this.handlerMethods = inspectHandlerMethods(typeMetadata);
    }

    private static RootConfiguration rootConfiguration(
            Class<?> type, Model model, Aggregate aggregate) {
        if (model != null && aggregate != null) {
            throw invalid("%s cannot be annotated with both @Model and @Aggregate".formatted(type.getName()));
        }
        if (model != null) {
            Set<ModelPersistence> persistence = validateModelPersistence(type, model);
            return RootConfiguration.model(model, persistence);
        }
        return aggregate == null ? null : RootConfiguration.aggregate(aggregate);
    }

    /**
     * Returns the class described by this entity metadata.
     */
    public Class<?> type() {
        return type;
    }

    /**
     * Returns whether the type carries Model configuration.
     */
    public boolean isModel() {
        return model != null;
    }

    /** Returns the prefix-independent durable name of this concrete Model type. */
    public String localModelName() {
        if (localModelName == null) {
            throw new IllegalStateException(type.getName() + " is not annotated with @Model");
        }
        return localModelName;
    }

    /** Returns this type's serializer revision. */
    public int revision() {
        return revision;
    }

    /**
     * Returns aggregate-neutral persistence settings for an explicitly annotated root.
     */
    public Optional<RootConfiguration> rootConfiguration() {
        return Optional.ofNullable(rootConfiguration);
    }

    /**
     * Returns the entity identifier property, if one was discovered.
     */
    public Optional<Property> entityId() {
        return Optional.ofNullable(entityId);
    }

    /**
     * Returns the exact repository identity for a functional identifier of this type.
     * <p>
     * When the entity property is an {@link Id} subtype, a String input is interpreted as that ID's functional value,
     * so the ID's own repository prefix is applied before the outer {@link EntityId} affixes.
     */
    public String repositoryId(Object functionalId) {
        if (parentScopedEntityId) {
            throw new IllegalArgumentException(
                    "%s has a parent-scoped @EntityId; supply its parent identity or resolve it from a Graph"
                            .formatted(type.getName()));
        }
        return unscopedRepositoryId(functionalId);
    }

    private String unscopedRepositoryId(Object functionalId) {
        Objects.requireNonNull(functionalId, "Entity ID must not be null");
        String nested = nestedRepositoryId(functionalId);
        if (nested == null) {
            throw new IllegalArgumentException("Entity ID returned a null repository value for " + type.getName());
        }
        if (entityIdPrefix.isEmpty() && entityIdPostfix.isEmpty()) {
            return nested;
        }
        if (entityIdPrefix.isEmpty()) {
            return nested + entityIdPostfix;
        }
        if (entityIdPostfix.isEmpty()) {
            return entityIdPrefix + nested;
        }
        return entityIdPrefix + nested + entityIdPostfix;
    }

    /** Returns the exact repository identity read from this type's {@link EntityId} property. */
    public String repositoryIdOf(Object value) {
        if (entityId == null) {
            throw new IllegalStateException(type.getName() + " does not declare an @EntityId property");
        }
        Object id = entityId.read(Objects.requireNonNull(value, "Entity value must not be null"));
        return parentScopedEntityId
                ? scopedRepositoryId(id, parentValues(value))
                : unscopedRepositoryId(id);
    }

    /** Returns whether this model's persisted identity is scoped by a parent relationship. */
    public boolean parentScopedEntityId() {
        return parentScopedEntityId;
    }

    /** Returns the functional value held by this type's {@link EntityId} property. */
    public Object functionalIdOf(Object value) {
        if (entityId == null) {
            throw new IllegalStateException(type.getName() + " does not declare an @EntityId property");
        }
        return entityId.read(Objects.requireNonNull(value, "Entity value must not be null"));
    }

    /** Returns whether a non-null model value carries the supplied exact repository identity. */
    public boolean identifies(String repositoryId, Object value) {
        if (value == null) {
            return true;
        }
        Object functionalId = functionalIdOf(value);
        return functionalId != null
               && Objects.equals(repositoryId, repositoryId(functionalId, value));
    }

    /**
     * Resolves a parent-scoped primary identity from a functional child ID and explicit parent.
     */
    public String repositoryId(Object functionalId, Object parentId, Class<?> parentType) {
        if (!parentScopedEntityId) {
            return unscopedRepositoryId(functionalId);
        }
        Objects.requireNonNull(parentId, "Parent ID must not be null");
        List<ParentValue> matches = parentReferences.stream()
                .filter(reference -> parentType == null
                        || reference.supports(parentType))
                .map(reference -> new ParentValue(
                        reference, parentId,
                        parentType == null ? reference.parentModelType(parentId) : parentType))
                .toList();
        if (matches.size() != 1) {
            throw new IllegalArgumentException(
                    "Expected exactly one @Parent on %s for parent type %s, but found %d"
                            .formatted(type.getName(), parentType == null ? "<unspecified>" : parentType.getName(),
                                       matches.size()));
        }
        return scopedRepositoryId(functionalId, matches);
    }

    /**
     * Returns the repository identity for a known functional ID, reading parent scope from the supplied source only
     * when this model explicitly opted into parent-scoped identity.
     */
    public String repositoryId(Object functionalId, Object source) {
        return parentScopedEntityId
                ? scopedRepositoryId(functionalId, parentValues(source))
                : repositoryId(functionalId);
    }

    private List<ParentValue> parentValues(Object source) {
        List<ParentValue> result = new ArrayList<>();
        for (ParentReference reference : parentReferences) {
            Object value = type.isInstance(source)
                    ? reference.read(source)
                    : ReflectionUtils.readProperty(reference.property().name(), source).orElse(null);
            for (Object id : reference.ids(value)) {
                result.add(new ParentValue(reference, id, reference.parentModelType(id)));
            }
        }
        List<ParentValue> candidates = List.copyOf(result);
        return candidates.size() < 2 ? candidates : candidates.stream()
                .filter(candidate -> candidates.stream().noneMatch(other -> other != candidate
                        && candidate.parentModelType() != null
                        && other.parentModelType() != null
                        && isAncestor(candidate.parentModelType(),
                                      other.parentModelType(), new LinkedHashSet<>())))
                .toList();
    }

    private static boolean isAncestor(
            Class<?> candidateAncestor, Class<?> descendant,
            Set<Class<?>> visited) {
        if (!visited.add(descendant)) {
            return false;
        }
        for (ParentReference parent : EntityMetadata.of(descendant).parentReferences()) {
            for (Class<?> parentType : parent.parentModelTypes()) {
                if (candidateAncestor.equals(parentType)
                    || isAncestor(candidateAncestor, parentType, visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    private String scopedRepositoryId(Object functionalId, List<ParentValue> parents) {
        if (parents.size() != 1) {
            throw new IllegalArgumentException(
                    "Parent-scoped model %s requires exactly one non-null @Parent, but found %d"
                            .formatted(type.getName(), parents.size()));
        }
        ParentValue parent = parents.getFirst();
        String parentType = ModelNames.name(Objects.requireNonNull(
                parent.parentModelType(), "Parent model type must be known for scoped identity"));
        String parentId = parent.reference().repositoryId(parent.value());
        String childId = unscopedRepositoryId(functionalId);
        return "@%d:%s:%d:%s:%s".formatted(
                parentType.length(), parentType, parentId.length(), parentId, childId);
    }

    private record ParentValue(ParentReference reference, Object value, Class<?> parentModelType) {
    }

    private String nestedRepositoryId(Object functionalId) {
        if (entityId == null || !Id.class.isAssignableFrom(entityId.type())
            || entityId.type().isInstance(functionalId) || Modifier.isAbstract(entityId.type().getModifiers())) {
            return functionalId.toString();
        }
        String value = functionalId instanceof Id<?> id ? id.getFunctionalId() : functionalId.toString();
        try {
            return ReflectionUtils.getTypeMetadata(entityId.type())
                    .invoker(entityId.type().getDeclaredConstructor(String.class), true)
                    .invoke(null, value).toString();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "@EntityId type %s must declare a single String constructor to support functional String lookup"
                            .formatted(entityId.type().getName()), e);
        }
    }

    /**
     * Whether this model declares at least one independently persisted alias.
     */
    public boolean hasAliases() {
        return !aliasProperties.isEmpty();
    }

    /**
     * Returns the complete aliases declared by the supplied model value, or {@code null} when its type does not
     * participate in independent-model alias persistence.
     */
    public List<String> aliases(Object value) {
        if (aliasProperties.isEmpty()) {
            return null;
        }
        if (value == null) {
            return List.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (AliasProperty alias : aliasProperties) {
            Object candidate = alias.property().read(value);
            if (candidate instanceof Collection<?> collection) {
                collection.stream().filter(Objects::nonNull)
                        .map(item -> alias.value(item.toString()))
                        .forEach(result::add);
            } else if (candidate != null) {
                result.add(alias.value(candidate.toString()));
            }
        }
        return List.copyOf(result);
    }

    String entityIdName() {
        return entityId == null ? null : entityId.name();
    }

    /**
     * Returns the discovered parent-reference descriptors for this type.
     */
    public List<ParentReference> parentReferences() {
        return parentReferences;
    }

    /** Returns parent declarations that enable one or more SDK validation shorthands. */
    List<ParentReference> constrainedParentReferences() {
        return constrainedParentReferences;
    }

    /**
     * Whether a Model with one of these values has the same parents as with the other one. Only if not, a commit stores
     * the parents of the new value.
     */
    public static boolean sameParents(Object before, Object after) {
        if (before == null || after == null) { return before == after; }
        List<ParentReference> references = of(before.getClass()).parentReferences;
        if (before.getClass() != after.getClass() && !references.equals(of(after.getClass()).parentReferences)) {
            return false;
        }
        for (ParentReference reference : references) {
            Iterator<?> previous = reference.readIds(before).iterator(), next = reference.readIds(after).iterator();
            while (previous.hasNext() && next.hasNext()) {
                Object first = previous.next(), second = next.next();
                if (!Objects.equals(reference.repositoryId(first), reference.repositoryId(second))
                    || !Objects.equals(reference.parentModelType(first), reference.parentModelType(second))) {
                    return false;
                }
            }
            if (previous.hasNext() || next.hasNext()) { return false; }
        }
        return true;
    }

    /**
     * Resolves and deduplicates the outgoing parent relationships of one model value.
     *
     * <p>This is the only runtime extraction of {@link Parent} values. Graph views, batch overlays, cascade
     * selection and repository commits consume this immutable result instead of independently reading structural
     * metadata.</p>
     */
    public List<ParentRelationship> parentRelationships(
            String modelId, Object value) {
        if (value == null || parentReferences.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<RelationshipKey, ParentRelationship> result =
                new LinkedHashMap<>();
        Set<RelationshipKey> deletionProtected = new LinkedHashSet<>();
        for (ParentReference reference : parentReferences) {
            for (Object parentId : reference.readIds(value)) {
                String repositoryId = Objects.requireNonNull(
                        reference.repositoryId(parentId),
                        () -> "@Parent " + reference.property().name() + " returned a null ID string");
                if (Objects.equals(modelId, repositoryId)) {
                    throw ModelErrors.ownAncestor(value.getClass());
                }
                Class<?> parentType = reference.parentModelType(parentId);
                ParentRelationship relationship = new ParentRelationship(
                        repositoryId, parentType,
                        reference.pathInParent().isEmpty() ? null : reference.pathInParent(),
                        reference.deleteOnParentDeletion(),
                        !reference.propagateSearch());
                RelationshipKey key = new RelationshipKey(
                        repositoryId, parentType, relationship.pathInParent());
                if (reference.preventParentDeletion()) {
                    deletionProtected.add(key);
                }
                result.merge(
                        key, relationship,
                        (existing, duplicate) -> new ParentRelationship(
                                existing.parentId(), existing.parentType(), existing.pathInParent(),
                                existing.deleteOnParentDeletion() || duplicate.deleteOnParentDeletion(),
                                existing.searchExcluded() || duplicate.searchExcluded()));
            }
        }
        deletionProtected.forEach(key -> result.computeIfPresent(key, (ignored, relationship) ->
                new ParentRelationship(
                        relationship.parentId(), relationship.parentType(), relationship.pathInParent(),
                        false, relationship.searchExcluded())));
        return List.copyOf(result.values());
    }

    /**
     * Whether this model is placed in an automatically composed graph through at least one explicit parent path.
     * <p>
     * Graph participation is independent from {@link Model#persistence()}: a Model can supply an internal current
     * document for composition without exposing a direct document through its own collection.
     */
    public boolean participatesInGraphComposition() {
        return parentReferences.stream()
                .anyMatch(ParentReference::automaticallyComposed);
    }

    /** Whether this Model independently needs an indexed internal current document for Graph operations. */
    public boolean maintainsGraphComponentDocument() {
        return isSearchable();
    }

    /**
     * The failure for searching this Model while it has no search document, naming the two ways to make it
     * searchable.
     */
    public IllegalArgumentException notSearchable() {
        return new IllegalArgumentException(
                ("%s is not searchable. Set @Model(searchable = true) on it, or compose it into a searchable parent "
                 + "with @Parent(pathInParent = \"...\"). A non-searchable Model can be loaded by its ID or through a "
                 + "parent Graph.").formatted(type.getName()));
    }

    /** Whether an explicit request on this type or a composed ancestor includes this node type in search. */
    public boolean isSearchable() {
        Boolean result = searchable;
        if (result == null) {
            searchable = result = model != null && (model.searchable() || searchableAncestor(new LinkedHashSet<>()));
        }
        return result;
    }

    private boolean searchableAncestor(Set<Class<?>> visited) {
        if (!visited.add(type)) {
            return false;
        }
        return parentReferences.stream().filter(ParentReference::propagatesSearch)
                .flatMap(reference -> reference.parentModelTypes().stream())
                .map(EntityMetadata::of)
                .anyMatch(parent -> parent.model != null
                        && (parent.model.searchable() && parent.model.searchSettings().includeDescendants()
                            || parent.searchableAncestor(visited)));
    }

    /** Scope of a Graph query rooted here, independent of the root's inherited activation. */
    public ModelGraphComposition graphComposition() {
        return ModelGraphComposition.builder()
                .includeDescendants(model.searchSettings().includeDescendants()).build();
    }

    /** Returns this Model's canonical current-document collection, if maintained. */
    public Optional<String> modelDocumentCollection() {
        return modelDocumentCollection(ApplicationProperties.getProperty(
                ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    /** Returns this Model's canonical collection using an application-scoped name prefix. */
    public Optional<String> modelDocumentCollection(String modelNamePrefix) {
        return modelSourceDocumentCollection(modelNamePrefix);
    }

    /** Internal state and indexed node search share one canonical document; search never changes load authority. */
    public Optional<String> modelSourceDocumentCollection(String modelNamePrefix) {
        return model != null && (rootConfiguration.directDocument() || isSearchable())
                ? Optional.of(configuredModelDocumentCollection(modelNamePrefix)) : Optional.empty();
    }

    /**
     * Returns the collection queried for a current document, including the historical empty-document fallback for a
     * non-event-sourced Model that does not materialize one itself.
     */
    public String modelDocumentReadCollection() {
        return modelDocumentReadCollection(ApplicationProperties.getProperty(
                ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    /** Returns the read collection using an already application-scoped name prefix. */
    public String modelDocumentReadCollection(String modelNamePrefix) {
        return modelDocumentCollection(modelNamePrefix)
                .orElseGet(() -> configuredModelDocumentCollection(modelNamePrefix));
    }

    /** Returns the canonical Model source collection, shared with node search when enabled. */
    public String configuredModelDocumentCollection(String modelNamePrefix) {
        return rootConfiguration.collection().isEmpty()
                ? ModelDocumentMutation.privateModelDocumentCollection(ModelNames.name(type, modelNamePrefix))
                : rootConfiguration.resolvedCollection(type, modelNamePrefix);
    }

    /** Returns this root's application-resolved materialized graph definition, if enabled. */
    public Optional<ModelGraphProjectionConfiguration> graphProjectionConfiguration() {
        return graphProjectionConfiguration(
                List.of(type), ApplicationProperties.getProperty(
                        ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    /**
     * Returns this root's durable graph definition including every known model schema that can be placed below it.
     */
    public Optional<ModelGraphProjectionConfiguration> graphProjectionConfiguration(
            Collection<Class<?>> knownModelTypes) {
        return graphProjectionConfiguration(
                knownModelTypes, ApplicationProperties.getProperty(
                        ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
    }

    /** Returns the durable Graph definition using an already application-scoped Model-name prefix. */
    public Optional<ModelGraphProjectionConfiguration> graphProjectionConfiguration(
            Collection<Class<?>> knownModelTypes, String modelNamePrefix) {
        return model == null || model.graphProjection().mode() == GraphProjectionMode.NONE
                ? Optional.empty() : graphSearchConfiguration(knownModelTypes, modelNamePrefix);
    }

    /** Shared composition definition for both live and stored Graph search. */
    public Optional<ModelGraphProjectionConfiguration> graphSearchConfiguration(
            Collection<Class<?>> knownModelTypes, String modelNamePrefix) {
        if (!isSearchable()) {
            return Optional.empty();
        }
        GraphProjection projection = model.graphProjection();
        String rootCollection = modelSourceDocumentCollection(modelNamePrefix).orElseThrow(
                () -> new IllegalStateException(
                        "Graph projection root %s has no current-document collection"
                                .formatted(type.getName())));
        String graphCollectionBase = rootConfiguration.resolvedCollection(type, modelNamePrefix);
        String collection = projection.collection().isEmpty()
                ? graphCollectionBase + "-graphs"
                : ApplicationProperties.substituteProperties(projection.collection());
        if (rootCollection.equals(collection) || rootConfiguration.directDocument()
                && configuredModelDocumentCollection(modelNamePrefix).equals(collection)) {
            throw new IllegalStateException(
                    "Graph projection collection on %s must differ from its internal source and direct document collection"
                            .formatted(type.getName()));
        }
        return Optional.of(new ModelGraphProjectionConfiguration(
                ModelNames.name(type, modelNamePrefix), rootCollection, collection,
                graphComposition(),
                graphModelRevisions(knownModelTypes, modelNamePrefix),
                Arrays.stream(projection.pathOverrides())
                        .map(override -> new ModelGraphPathOverride(
                                override.path(), override.projectionPath()))
                        .toList(), projection.mode() != GraphProjectionMode.NONE));
    }

    /** Rejects a Graph scope whose declared child contract cannot maintain the required search source on every writer. */
    public void validateSearchScope(Collection<Class<?>> knownModelTypes) {
        graphModelRevisions(knownModelTypes, "");
    }

    private List<ModelGraphProjectionConfiguration.ModelRevision>
            graphModelRevisions(Collection<Class<?>> knownModelTypes, String modelNamePrefix) {
        Objects.requireNonNull(knownModelTypes, "Known model types");
        LinkedHashSet<Class<?>> reachable = new LinkedHashSet<>();
        reachable.add(type);
        List<Class<?>> candidates = java.util.stream.Stream.concat(
                        knownModelTypes.stream(), java.util.stream.Stream.of(type))
                .filter(Objects::nonNull)
                .filter(candidate -> EntityMetadata.of(candidate).isModel())
                .distinct()
                .sorted(java.util.Comparator.comparing(Class::getName))
                .toList();
        boolean changed;
        do {
            changed = false;
            for (Class<?> candidate : model.searchSettings().includeDescendants() ? candidates : List.<Class<?>>of()) {
                if (reachable.contains(candidate)) {
                    continue;
                }
                boolean participates = EntityMetadata.of(candidate).parentReferences().stream()
                        .filter(ParentReference::propagatesSearch)
                        .flatMap(reference -> reference.parentModelTypes().stream())
                        .anyMatch(parent -> reachable.stream()
                                .anyMatch(reachableType ->
                                        compatibleTypes(parent, reachableType)));
                if (participates) {
                    reachable.add(candidate);
                    changed = true;
                }
            }
        } while (changed);
        return reachable.stream()
                .sorted(java.util.Comparator.comparing(Class::getName))
                .map(modelType -> {
                    EntityMetadata metadata = EntityMetadata.of(modelType);
                    if (!metadata.isSearchable()) {
                        throw new IllegalStateException("Searchable Graph %s includes %s without a shared searchable contract; "
                                .formatted(type.getName(), modelType.getName())
                                + "enable searchable on the declared parent contract or on the child type");
                    }
                    return new ModelGraphProjectionConfiguration.ModelRevision(
                            ModelNames.name(modelType, modelNamePrefix), metadata.revision());
                })
                .toList();
    }

    /**
     * Whether a Model of this type can have an ancestor of the given type, reached through the given path in that
     * ancestor unless it is null. This follows from the declared parents. A type that leaves its parents to its
     * subtypes can have any ancestor.
     */
    public static boolean mayHaveAncestor(Class<?> type, Class<?> ancestorType, @Nullable String path) {
        return mayHaveAncestor(type, ancestorType, path, new java.util.HashSet<>());
    }

    private static boolean mayHaveAncestor(Class<?> type, Class<?> ancestorType, String path, Set<Class<?>> visited) {
        if (!visited.add(type)) { return false; }
        return java.lang.reflect.Modifier.isAbstract(type.getModifiers()) || Object.class.equals(type)
               || of(type).parentReferences().stream().anyMatch(reference -> reference.parentModelTypes().isEmpty()
                || reference.parentModelTypes().stream().anyMatch(parent ->
                        (path == null || path.equals(reference.pathInParent())) && compatibleTypes(parent, ancestorType)
                        || mayHaveAncestor(parent, ancestorType, path, visited)));
    }

    /** Returns every materialized projection root reachable through this model's typed parent relationships. */
    public static List<GraphProjectionRoot> graphProjectionRoots(Class<?> modelType) {
        validate(modelType);
        return ReflectionUtils.getTypeMetadata(modelType)
                .specializedMetadata(GraphProjectionRoots.class, GraphProjectionRoots::new)
                .values();
    }

    /**
     * Includes registered concrete alternatives of polymorphic parent contracts, recursively through their ancestors.
     * The result is a conservative type set; the Runtime selects actual affected roots from the changed Model IDs.
     */
    public static List<GraphProjectionRoot> graphProjectionRoots(Class<?> modelType, Collection<Class<?>> knownModelTypes) {
        return graphProjectionRoots(modelType, () -> knownModelTypes);
    }

    /** Avoids fetching or copying the application catalog for the usual final, statically declared parent types. */
    public static List<GraphProjectionRoot> graphProjectionRoots(
            Class<?> modelType, java.util.function.Supplier<? extends Collection<Class<?>>> knownModelTypes) {
        validate(modelType);
        GraphProjectionRoots structural = ReflectionUtils.getTypeMetadata(modelType)
                .specializedMetadata(GraphProjectionRoots.class, GraphProjectionRoots::new);
        return structural.polymorphic() ? GraphProjectionRoots.inspect(
                modelType, new LinkedHashSet<>(), false, knownModelTypes.get()) : structural.values();
    }

    /**
     * Returns the discovered entity handler methods and their kinds.
     */
    public List<HandlerMethod> handlerMethods() {
        return handlerMethods;
    }

    List<Property> assertionFields() {
        return assertionFields;
    }

    boolean hasSelfReferentialMember() {
        Boolean result = selfReferentialMember;
        if (result == null) {
            result = ReflectionUtils.getTypeMetadata(type).annotatedProperties(Member.class).stream()
                    .anyMatch(location -> type.equals(ReflectionUtils.getCollectionElementType(location)
                            .orElse(ReflectionUtils.getPropertyType(location))));
            selfReferentialMember = result;
        }
        return result;
    }

    /**
     * Inspects one arbitrary handler parameter for a model value or {@code Graph<Model>} dependency.
     * <p>
     * This method is not limited to model-aware apply methods and can also be used by regular message-handler
     * parameter resolvers.
     */
    static Optional<ModelParameter> inspectModelParameter(Parameter parameter) {
        ParameterType parameterType = modelParameterType(parameter).orElse(null);
        if (parameterType == null) {
            return Optional.empty();
        }
        Association association = ReflectionUtils.getAnnotation(parameter, Association.class).orElse(null);
        String associationProperty = null;
        if (association != null && association.value().length > 1) {
            throw invalid("Model parameter %s in %s may declare at most one @Association property"
                                  .formatted(parameter, parameter.getDeclaringExecutable().toGenericString()));
        }
        if (association != null && association.value().length == 1) {
            associationProperty = association.value()[0];
            if (associationProperty.isBlank() || !associationProperty.equals(associationProperty.trim())) {
                throw invalid("Model parameter %s in %s has an invalid blank or padded @Association property"
                                      .formatted(parameter, parameter.getDeclaringExecutable().toGenericString()));
            }
        }
        if (parameterType.collectionWrapped() && associationProperty == null) {
            throw invalid("Collection model parameter %s in %s requires @Association(\"payloadProperty\") "
                                  .formatted(parameter, parameter.getDeclaringExecutable().toGenericString())
                          + "to select its ordered ID collection.");
        }
        return Optional.of(new ModelParameter(
                parameter, parameterType.modelType(), parameterType.graphWrapped(),
                parameterType.collectionWrapped(),
                associationProperty,
                association != null
                && association.excludeMetadata()));
    }

    /** Whether a handler asks for a Model, or the Graph of one, with this parameter. */
    public static boolean isModelParameter(Parameter parameter) {
        return modelParameters(parameter.getDeclaringExecutable()).parameters().containsKey(parameter);
    }

    static ExecutableParameters modelParameters(Executable executable) {
        return ReflectionUtils.getTypeMetadata(executable.getDeclaringClass())
                .specializedMetadata(ExecutableParameterCache.class, ExecutableParameterCache::new)
                .get(executable);
    }

    /**
     * Returns only the discovered methods classified as apply handlers.
     */
    List<DeadlinePlan.Declaration> deadlines() { return deadlines; }

    public List<HandlerMethod> applyMethods() {
        return handlerMethods.stream().filter(method -> method.kind() == HandlerKind.APPLY).toList();
    }

    /**
     * Returns cached parent declarations for a schedule payload without treating that payload as a Model.
     * Composition settings do not add schedules to Graphs. Identity conversion uses the same contract as Models.
     */
    public static List<ParentReference> scheduleParentReferences(Class<?> payloadType) {
        return ReflectionUtils.getTypeMetadata(payloadType)
                .specializedMetadata(ScheduleParentReferences.class,
                                     type -> new ScheduleParentReferences(inspectParentReferences(
                                             ReflectionUtils.getTypeMetadata(type))))
                .references();
    }

    private record ScheduleParentReferences(List<ParentReference> references) {}

    private static List<ParentReference> inspectParentReferences(ReflectionUtils.TypeMetadata typeMetadata) {
        Class<?> type = typeMetadata.type();
        LinkedHashMap<String, ParentProperty> properties = new LinkedHashMap<>();
        for (AccessibleObject candidate : parentCandidates(typeMetadata)) {
            Parent annotation = parentAnnotation(typeMetadata, candidate);
            if (annotation != null) {
                String propertyName = getPropertyName(candidate);
                ParentProperty previous = properties.putIfAbsent(
                        propertyName, new ParentProperty(property(candidate), annotation));
                if (previous != null && !previous.annotation().equals(annotation)) {
                    throw invalid("Conflicting @Parent declarations on property %s.%s"
                                          .formatted(type.getName(), propertyName));
                }
            }
        }

        List<ParentReference> result = new ArrayList<>();
        for (ParentProperty parentProperty : properties.values()) {
            Type idType = parentIdType(parentProperty.property());
            Class<?> idClass = Collection.class.isAssignableFrom(parentProperty.property().type())
                    ? concreteType(idType) : parentProperty.property().type();
            Parent annotation = parentProperty.annotation();
            String pathInParent = validatePathInParent(
                    type, parentProperty.property(), annotation.pathInParent());
            Class<?> inferredType = inferIdTarget(
                    idClass, idType).orElse(null);
            Class<?> explicitType = void.class.equals(annotation.value()) ? null : annotation.value();
            List<Class<?>> explicitTypes = List.of(annotation.types());
            if (explicitType != null && !explicitTypes.isEmpty()) {
                throw invalid("@Parent %s.%s may declare either value or types, but not both"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            LinkedHashSet<Class<?>> parentTypes = new LinkedHashSet<>(explicitTypes);
            if (parentTypes.size() != explicitTypes.size()) {
                throw invalid("@Parent %s.%s declares duplicate parent model types"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            if (parentTypes.remove(void.class)) {
                throw invalid("@Parent %s.%s types must not contain void"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            if (explicitType != null) {
                parentTypes.add(explicitType);
            } else if (parentTypes.isEmpty() && inferredType != null) {
                parentTypes.add(inferredType);
            }
            if (inferredType != null && !parentTypes.isEmpty() && !parentTypes.contains(inferredType)) {
                throw invalid("@Parent %s.%s explicitly refers to %s but its ID type refers to %s"
                                      .formatted(type.getName(), parentProperty.property().name(),
                                                 parentTypes.stream().map(Class::getName).toList(),
                                                 inferredType.getName()));
            }
            for (Class<?> parentModelType : parentTypes) {
                if (isModelType(parentModelType)) {
                    continue;
                }
                throw invalid("@Parent %s.%s refers to %s, which is not annotated with @Model"
                                      .formatted(type.getName(), parentProperty.property().name(),
                                                 parentModelType.getName()));
            }
            if (parentTypes.size() > 1 && !Id.class.isAssignableFrom(idClass)) {
                throw invalid("Polymorphic @Parent %s.%s requires an Id property so its runtime parent type is unambiguous"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            if (!pathInParent.isEmpty() && parentTypes.isEmpty()) {
                throw invalid("@Parent.pathInParent '%s' on %s.%s requires a typed Id<T> or an explicit parent model type"
                                      .formatted(pathInParent, type.getName(), parentProperty.property().name()));
            }
            if (annotation.maxChildren() < -1) {
                throw invalid("@Parent.maxChildren must be at least -1 on %s.%s"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            if ((annotation.maxChildren() >= 0 || annotation.required() || annotation.preventParentDeletion())
                && parentTypes.isEmpty()) {
                throw invalid("@Parent constraints on %s.%s require a typed Id<T> or an explicit parent model type"
                                      .formatted(type.getName(), parentProperty.property().name()));
            }
            result.add(new ParentReference(
                    parentProperty.property(), idClass, pathInParent, List.copyOf(parentTypes), annotation.apiDoc(),
                    annotation.deleteOnParentDeletion(), annotation.propagateSearch(), annotation.validateAncestors(),
                    annotation.maxChildren(), annotation.required(), annotation.preventParentDeletion()));
        }
        return List.copyOf(result);
    }

    private static Parent parentAnnotation(
            ReflectionUtils.TypeMetadata typeMetadata, AccessibleObject candidate) {
        return switch (candidate) {
            case Field field -> (Parent) typeMetadata.fieldAnnotation(field, Parent.class).orElse(null);
            case Executable executable ->
                    (Parent) typeMetadata.methodAnnotation(executable, Parent.class).orElse(null);
            default -> null;
        };
    }

    private static String validatePathInParent(Class<?> type, Property property, String pathInParent) {
        if (pathInParent.isEmpty()) {
            return pathInParent;
        }
        if (pathInParent.isBlank() || !pathInParent.equals(pathInParent.trim())) {
            throw invalid("@Parent.pathInParent on %s.%s must not be blank or have surrounding whitespace"
                                  .formatted(type.getName(), property.name()));
        }
        if (pathInParent.startsWith("/") || pathInParent.endsWith("/") || pathInParent.contains("//")) {
            throw invalid("@Parent.pathInParent '%s' on %s.%s must be a relative path without empty segments"
                                  .formatted(pathInParent, type.getName(), property.name()));
        }
        for (String segment : pathInParent.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw invalid("@Parent.pathInParent '%s' on %s.%s must not contain '.' or '..' segments"
                                      .formatted(pathInParent, type.getName(), property.name()));
            }
            if (io.fluxzero.common.SearchUtils
                    .isInteger(segment)) {
                throw invalid("@Parent.pathInParent '%s' on %s.%s must not contain numeric segments because graph children are list-valued"
                                      .formatted(pathInParent, type.getName(), property.name()));
            }
        }
        if (io.fluxzero.common.search.JacksonInverter
                .isMetadataPath(pathInParent)) {
            throw invalid("@Parent.pathInParent '%s' on %s.%s must not use the reserved document metadata path"
                                  .formatted(pathInParent, type.getName(), property.name()));
        }
        return pathInParent;
    }

    private void validateGraphProjection(Model annotation) {
        GraphProjection projection =
                annotation.graphProjection();
        if (annotation.graphProjection().mode() == GraphProjectionMode.NONE) {
            return;
        }
        if (!projection.collection().isEmpty()
            && (projection.collection().isBlank()
                || !projection.collection().equals(
                projection.collection().trim()))) {
            throw invalid("Graph projection collection on %s must not be blank or have surrounding whitespace"
                                  .formatted(type.getName()));
        }
        LinkedHashSet<String> paths =
                new LinkedHashSet<>();
        LinkedHashSet<String> projectionPaths =
                new LinkedHashSet<>();
        for (GraphPathOverride override :
                projection.pathOverrides()) {
            validateProjectionPath(
                    override.path(),
                    "canonical override path");
            validateProjectionPath(
                    override.projectionPath(),
                    "projection override path");
            if (!paths.add(override.path())) {
                throw invalid("Duplicate graph projection path override '%s' on %s"
                                      .formatted(override.path(), type.getName()));
            }
            if (!projectionPaths.add(
                    override.projectionPath())) {
                throw invalid("Multiple graph projection paths on %s project to '%s'"
                                      .formatted(type.getName(), override.projectionPath()));
            }
        }
    }

    private static Set<ModelPersistence> validateModelPersistence(Class<?> type, Model annotation) {
        ModelPersistence[] configured = annotation.persistence();
        if (configured.length == 0) {
            throw invalid("@Model.persistence on %s must contain at least one representation"
                                  .formatted(type.getName()));
        }
        Set<ModelPersistence> persistence = new LinkedHashSet<>(Arrays.asList(configured));
        if (persistence.size() != configured.length) {
            throw invalid("@Model.persistence on %s must not contain duplicate representations"
                                  .formatted(type.getName()));
        }
        boolean eventSourced = persistence.contains(ModelPersistence.EVENT_SOURCED);
        boolean storesDocument = persistence.contains(ModelPersistence.DOCUMENT);
        String retention = annotation.searchSettings().retention();
        if (!retention.isEmpty() && !retention.contains("$")) {
            try {
                parseRetention(retention);
            } catch (IllegalArgumentException e) {
                throw invalid("Invalid @SearchSettings.retention on %s. %s".formatted(type.getName(), e.getMessage()));
            }
        }
        if (!eventSourced) {
            if (!List.of("", "-").contains(retention)) {
                throw invalid(("@SearchSettings.retention on %s requires event-sourced persistence. If it was set "
                               + "before, first disable it in a separate deployment and reindex the Models "
                               + "without a document")
                                      .formatted(type.getName()));
            }
            if (annotation.ignoreUnknownEvents()) {
                throw invalid("@Model.ignoreUnknownEvents on %s requires event-sourced persistence"
                                      .formatted(type.getName()));
            }
            if (annotation.snapshotPeriod() != 0) {
                throw invalid("@Model.snapshotPeriod on %s requires event-sourced persistence"
                                      .formatted(type.getName()));
            }
            if (annotation.maxSnapshotCount() != 1) {
                throw invalid("@Model.maxSnapshotCount on %s requires event-sourced persistence"
                                      .formatted(type.getName()));
            }
            if (annotation.checkpointPeriod() != 100) {
                throw invalid("@Model.checkpointPeriod on %s requires event-sourced persistence"
                                      .formatted(type.getName()));
            }
        }
        return Set.copyOf(persistence);
    }

    private static String validateModelName(Class<?> type, String configured) {
        if (configured.isEmpty()) {
            String inferred = type.getSimpleName();
            if (!inferred.isEmpty()) {
                return inferred;
            }
            throw invalid("@Model.name must be set on a Model type without a simple class name: %s"
                                  .formatted(type.getName()));
        }
        if (configured.isBlank() || !configured.equals(configured.trim())) {
            throw invalid("@Model.name on %s must not be blank or have surrounding whitespace"
                                  .formatted(type.getName()));
        }
        return configured;
    }

    private void validateProjectionPath(
            String path, String description) {
        if (path.isEmpty() || path.isBlank()
            || !path.equals(path.trim())
            || path.startsWith("/")
            || path.endsWith("/")
            || path.contains("//")) {
            throw invalid("Graph projection %s '%s' on %s must be a non-empty relative path"
                                  .formatted(description, path, type.getName()));
        }
        for (String segment : path.split("/")) {
            if (".".equals(segment)
                || "..".equals(segment)
                || io.fluxzero.common.SearchUtils
                        .isInteger(segment)) {
                throw invalid("Graph projection %s '%s' on %s contains a reserved path segment"
                                      .formatted(description, path, type.getName()));
            }
        }
        if (io.fluxzero.common.search.JacksonInverter
                .isMetadataPath(path)) {
            throw invalid("Graph projection %s '%s' on %s uses the reserved document metadata path"
                                  .formatted(description, path, type.getName()));
        }
    }

    private static List<AccessibleObject> parentCandidates(ReflectionUtils.TypeMetadata typeMetadata) {
        List<AccessibleObject> result = new ArrayList<>(typeMetadata.fields());
        result.addAll(typeMetadata.methods().stream()
                              .filter(method -> method.getParameterCount() == 0)
                              .filter(method -> !void.class.equals(method.getReturnType()))
                              .toList());
        return result;
    }

    private List<HandlerMethod> inspectHandlerMethods(ReflectionUtils.TypeMetadata typeMetadata) {
        List<HandlerMethod> result = new ArrayList<>();
        addHandlers(result, typeMetadata.annotatedExecutables(Apply.class), HandlerKind.APPLY);
        addHandlers(result, typeMetadata.annotatedExecutables(AssertLegal.class), HandlerKind.ASSERT_LEGAL);
        addHandlers(result, typeMetadata.annotatedExecutables(InterceptApply.class), HandlerKind.INTERCEPT_APPLY);
        return List.copyOf(result);
    }

    private void addHandlers(List<HandlerMethod> result, List<Executable> methods, HandlerKind kind) {
        for (Executable executable : methods) {
            List<ModelParameter> parameters = List.copyOf(modelParameters(executable).values());
            ApplyResult applyResult = kind == HandlerKind.APPLY
                    ? inspectApplyResult(executable) : ApplyResult.NONE;
            List<Class<?>> emittedPayloadTypes =
                    kind == HandlerKind.INTERCEPT_APPLY
                            ? inspectInterceptOutputs(executable) : List.of();
            Class<?> receiverModelType = model != null && executable instanceof Method method
                                         && !Modifier.isStatic(method.getModifiers()) ? type : null;
            if (kind == HandlerKind.APPLY && isVoid(executable) && (model != null || !parameters.isEmpty())) {
                throw invalid("Invalid @Apply method %s: void is not supported for @Model targets. "
                                      .formatted(executable.toGenericString())
                              + "Return the resulting model, or return null to delete it.");
            }
            validateParameterAmbiguity(executable, parameters);
            result.add(new HandlerMethod(
                    executable, kind, model != null, receiverModelType,
                    applyResult.targetModelTypes(),
                    applyResult.collection(), applyResult.dynamic(),
                    parameters, emittedPayloadTypes));
        }
    }

    private ApplyResult inspectApplyResult(Executable executable) {
        if (executable instanceof Constructor<?> constructor) {
            Class<?> resultType = constructor.getDeclaringClass();
            return isModelType(resultType)
                    ? new ApplyResult(List.of(resultType), false, false)
                    : ApplyResult.NONE;
        }
        if (!(executable instanceof Method method)) {
            return ApplyResult.NONE;
        }
        Type result = GenericTypeResolver.resolve(
                method.getGenericReturnType(), type,
                method.getDeclaringClass());
        Class<?> resultType = ReflectionUtils.rawClass(result);
        if (Collection.class.isAssignableFrom(resultType)) {
            List<Type> arguments = ReflectionUtils.getTypeArguments(result);
            if (arguments.size() != 1) {
                return ApplyResult.NONE;
            }
            Class<?> elementType = concreteType(arguments.getFirst());
            if (isModelType(elementType)) {
                return new ApplyResult(
                        List.of(elementType), true, false);
            }
            if (Graph.class.isAssignableFrom(elementType)) {
                return graphApplyResult(arguments.getFirst());
            }
            return Object.class.equals(elementType)
                    ? new ApplyResult(List.of(), true, true)
                    : ApplyResult.NONE;
        }
        if (isModelType(resultType)) {
            return new ApplyResult(
                    List.of(resultType), false, false);
        }
        if (model != null && !Object.class.equals(resultType) && resultType.isAssignableFrom(type)) {
            // A Model that is updated by a method it shares with other types, which returns the shared type.
            return new ApplyResult(List.of(type), false, false);
        }
        if (Graph.class.isAssignableFrom(resultType)) {
            return graphApplyResult(result);
        }
        return Object.class.equals(resultType)
                ? new ApplyResult(List.of(), false, true)
                : ApplyResult.NONE;
    }

    /**
     * A Graph names the Models it changes itself, exactly like the elements of a collection. One returned Graph
     * therefore follows the collection path.
     */
    private static ApplyResult graphApplyResult(Type graphType) {
        Type graph = graphType instanceof WildcardType wildcard ? wildcard.getUpperBounds()[0] : graphType;
        List<Type> arguments = ReflectionUtils.getTypeArguments(graph);
        Class<?> modelType = arguments.isEmpty() ? Object.class : concreteType(arguments.getFirst());
        if (isModelType(modelType)) {
            return new ApplyResult(List.of(modelType), true, false);
        }
        return Object.class.equals(modelType) ? new ApplyResult(List.of(), true, true) : ApplyResult.NONE;
    }

    /** Whether the type can only wrap or enumerate entities. Other types may be entities of a legacy aggregate. */
    private static boolean isResultContainer(Class<?> type) {
        return type.isArray() || type.isPrimitive() && !void.class.equals(type)
               || Entity.class.isAssignableFrom(type) || Graph.class.isAssignableFrom(type)
               || Collection.class.isAssignableFrom(type)
               || !Object.class.equals(type) && type.getName().startsWith("java.");
    }

    private static boolean namesModel(Type type, int depth) {
        if (depth > 8) {
            return false;
        }
        Class<?> raw = ReflectionUtils.rawClass(type);
        if (raw.isArray()) {
            return namesModel(type instanceof java.lang.reflect.GenericArrayType array
                                      ? array.getGenericComponentType() : raw.getComponentType(), depth + 1);
        }
        return isModelType(raw) || Graph.class.isAssignableFrom(raw)
               || type instanceof WildcardType wildcard && Arrays.stream(wildcard.getLowerBounds())
                       .anyMatch(bound -> namesModel(bound, depth + 1))
               || ReflectionUtils.getTypeArguments(type).stream()
                       .anyMatch(argument -> namesModel(argument, depth + 1));
    }

    private static List<Class<?>> inspectInterceptOutputs(
            Executable executable) {
        if (!(executable instanceof Method method)) {
            return List.of();
        }
        LinkedHashSet<Class<?>> result = new LinkedHashSet<>();
        collectOutputTypes(method.getGenericReturnType(), result, new LinkedHashSet<>());
        return List.copyOf(result);
    }

    private static void collectOutputTypes(
            Type type,
            Set<Class<?>> result,
            Set<Type> visited) {
        if (type == null || !visited.add(type)) {
            return;
        }
        if (type instanceof WildcardType wildcard) {
            for (Type bound : wildcard.getLowerBounds()) {
                collectOutputTypes(bound, result, visited);
            }
            for (Type bound : wildcard.getUpperBounds()) {
                collectOutputTypes(bound, result, visited);
            }
            return;
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            collectOutputTypes(array.getGenericComponentType(), result, visited);
            return;
        }
        if (type instanceof ParameterizedType parameterized) {
            Class<?> rawType = ReflectionUtils.rawClass(parameterized);
            if (Collection.class.isAssignableFrom(rawType)
                || Optional.class.isAssignableFrom(rawType)
                || java.util.stream.Stream.class.isAssignableFrom(rawType)) {
                for (Type argument : parameterized.getActualTypeArguments()) {
                    collectOutputTypes(argument, result, visited);
                }
                return;
            }
            if (!Object.class.equals(rawType)) {
                result.add(rawType);
            }
            return;
        }
        if (type instanceof Class<?> outputType) {
            if (outputType.isArray()) {
                collectOutputTypes(
                        outputType.getComponentType(), result, visited);
            } else if (!Object.class.equals(outputType)
                       && !void.class.equals(outputType)) {
                result.add(outputType);
            }
        }
    }

    record ExecutableParameters(
            Executable executable,
            Map<Parameter, ModelParameter> parameters) {
        private static ExecutableParameters inspect(Executable executable) {
            LinkedHashMap<Parameter, ModelParameter> parameters = new LinkedHashMap<>();
            for (Parameter parameter : executable.getParameters()) {
                inspectModelParameter(parameter).ifPresent(value -> parameters.put(parameter, value));
            }
            return new ExecutableParameters(executable, Collections.unmodifiableMap(parameters));
        }

        Collection<ModelParameter> values() {
            return parameters.values();
        }

        boolean hasModels() {
            return !parameters.isEmpty();
        }
    }

    private static final class ExecutableParameterCache {
        private final Map<Executable, ExecutableParameters> values = new ConcurrentHashMap<>();

        @SuppressWarnings("unused")
        private ExecutableParameterCache(Class<?> ignored) {
        }

        private ExecutableParameters get(Executable executable) {
            return values.computeIfAbsent(executable, ExecutableParameters::inspect);
        }
    }

    private static void validateParameterAmbiguity(Executable executable, List<ModelParameter> parameters) {
        Map<Class<?>, List<ModelParameter>> byType = new LinkedHashMap<>();
        parameters.forEach(parameter -> byType.computeIfAbsent(parameter.modelType(), ignored -> new ArrayList<>())
                .add(parameter));
        for (Map.Entry<Class<?>, List<ModelParameter>> entry : byType.entrySet()) {
            List<ModelParameter> sameType = entry.getValue();
            if (sameType.size() < 2) {
                continue;
            }
            // One parameter may keep the default identity; every other one needs its own qualifier. Whether the
            // default identity exists and differs from those qualifiers depends on the payload and is checked there.
            Set<String> qualifiers = new LinkedHashSet<>();
            boolean valid = sameType.stream().filter(parameter -> parameter.associationProperty() == null).count() <= 1
                    && sameType.stream().filter(parameter -> parameter.associationProperty() != null)
                            .allMatch(parameter -> qualifiers.add(parameter.associationProperty()));
            if (!valid) {
                throw invalid("Handler %s has multiple %s model parameters. At most one may rely on the default "
                                      .formatted(executable.toGenericString(), entry.getKey().getName())
                              + "identity; qualify every other one with a unique "
                              + "@Association(\"payloadProperty\") value.");
            }
        }
    }

    private void validateParentGraph() {
        if (model == null) {
            return;
        }
        validateParentGraph(type, new HashMap<>(), new ArrayList<>());
    }

    private static void validateParentGraph(Class<?> current, Map<Class<?>, VisitState> visited, List<Class<?>> path) {
        VisitState state = visited.get(current);
        if (state == VisitState.VISITED) {
            return;
        }
        if (state == VisitState.VISITING) {
            int start = path.indexOf(current);
            List<Class<?>> cycle = new ArrayList<>(path.subList(start, path.size()));
            cycle.add(current);
            throw invalid("Model parent cycle detected: " + cycle.stream().map(Class::getName)
                    .reduce((left, right) -> left + " -> " + right).orElse(""));
        }
        visited.put(current, VisitState.VISITING);
        path.add(current);
        for (ParentReference reference : of(current).parentReferences) {
            for (Class<?> parentType : reference.parentModelTypes()) {
                if (current.equals(parentType)) {
                    continue;
                }
                validateParentGraph(parentType, visited, path);
            }
        }
        path.removeLast();
        visited.put(current, VisitState.VISITED);
    }

    private static Optional<ParameterType> modelParameterType(Parameter parameter) {
        if (isModelType(parameter.getType())) {
            return Optional.of(new ParameterType(parameter.getType(), false, false));
        }
        if (List.class.equals(parameter.getType()) || Collection.class.equals(parameter.getType())) {
            List<Type> collectionArguments = ReflectionUtils.getTypeArguments(parameter.getParameterizedType());
            if (collectionArguments.size() != 1
                || !(collectionArguments.getFirst() instanceof ParameterizedType elementType)
                || !Graph.class.isAssignableFrom(ReflectionUtils.rawClass(elementType.getRawType()))) {
                return Optional.empty();
            }
            List<Type> graphArguments = ReflectionUtils.getTypeArguments(elementType);
            if (graphArguments.size() != 1) {
                return Optional.empty();
            }
            Class<?> modelType = concreteType(graphArguments.getFirst());
            return isModelType(modelType)
                    ? Optional.of(new ParameterType(modelType, true, true))
                    : Optional.empty();
        }
        boolean entity = Entity.class.isAssignableFrom(parameter.getType());
        boolean graph = Graph.class.isAssignableFrom(parameter.getType());
        if (!entity && !graph) {
            return Optional.empty();
        }
        List<Type> arguments = ReflectionUtils.getTypeArguments(parameter.getParameterizedType());
        if (arguments.size() != 1) {
            return Optional.empty();
        }
        Class<?> entityType = concreteType(arguments.getFirst());
        if (!isModelType(entityType)) {
            return Optional.empty();
        }
        if (entity) {
            throw invalid("Parameter %s in %s cannot be an Entity, because %s is a Model. Use %s or Graph<%s> instead."
                                  .formatted(parameter, parameter.getDeclaringExecutable().toGenericString(),
                                             entityType.getName(), entityType.getSimpleName(), entityType.getSimpleName()));
        }
        return Optional.of(new ParameterType(entityType, true, false));
    }

    private static Class<?> concreteType(Type type) {
        if (type instanceof WildcardType wildcard) {
            if (wildcard.getLowerBounds().length > 0) {
                return ReflectionUtils.rawClass(wildcard.getLowerBounds()[0]);
            }
            if (wildcard.getUpperBounds().length > 0) {
                return ReflectionUtils.rawClass(wildcard.getUpperBounds()[0]);
            }
        }
        return ReflectionUtils.rawClass(type);
    }

    static Optional<Class<?>> inferIdTarget(Class<?> propertyType, Type genericPropertyType) {
        if (!Id.class.isAssignableFrom(propertyType)) {
            return Optional.empty();
        }
        Type idType = genericPropertyType;
        if (!(idType instanceof ParameterizedType)
            || !Id.class.isAssignableFrom(ReflectionUtils.rawClass(idType))) {
            idType = ReflectionUtils.getGenericType(propertyType, Id.class);
        }
        List<Type> arguments = ReflectionUtils.getTypeArguments(idType);
        if (arguments.size() != 1) {
            return Optional.empty();
        }
        Class<?> target = concreteType(arguments.getFirst());
        return Object.class.equals(target) ? Optional.empty() : Optional.of(target);
    }

    private static boolean isModelType(Class<?> type) {
        return type != null && ReflectionUtils.getTypeMetadata(type).typeAnnotation(Model.class) != null;
    }

    private static boolean isVoid(Executable executable) {
        return executable instanceof Method method && void.class.equals(method.getReturnType());
    }

    private static Property property(AccessibleObject member) {
        return new Property(
                getPropertyName(member),
                member,
                getPropertyType(member),
                getGenericPropertyType(member),
                DefaultMemberInvoker.asInvoker((java.lang.reflect.Member) member));
    }

    private static Type parentIdType(Property property) {
        if (!Collection.class.isAssignableFrom(property.type())) {
            validateScalarId(property, "@Parent");
            return property.genericType();
        }
        Type collectionType = ReflectionUtils.getGenericType(property.genericType(), Collection.class);
        List<Type> arguments = ReflectionUtils.getTypeArguments(collectionType);
        Type element = arguments.size() == 1 ? arguments.getFirst() : Object.class;
        if (element instanceof WildcardType wildcard && wildcard.getLowerBounds().length == 0) {
            element = wildcard.getUpperBounds()[0];
        }
        Class<?> elementClass = ReflectionUtils.rawClass(element);
        if (elementClass == Object.class || element instanceof java.lang.reflect.TypeVariable<?>
            || element instanceof WildcardType || elementClass.isArray()
            || Collection.class.isAssignableFrom(elementClass) || Map.class.isAssignableFrom(elementClass)) {
            throw invalid("@Parent collection property %s requires a concrete scalar element type"
                                  .formatted(property.name()));
        }
        return element;
    }

    private static void validateScalarId(Property property, String annotation) {
        if (property == null) {
            return;
        }
        Class<?> propertyType = property.type();
        if (propertyType.isArray() || Collection.class.isAssignableFrom(propertyType)
            || Map.class.isAssignableFrom(propertyType)) {
            throw invalid("%s property %s.%s must contain one scalar ID, but has type %s"
                                  .formatted(annotation,
                                             ((java.lang.reflect.Member) property.member()).getDeclaringClass().getName(),
                                             property.name(),
                                             propertyType.getTypeName()));
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException(message);
    }

    /**
     * Cached property metadata with a compiled reader.
     */
    public record Property(
            String name, AccessibleObject member, Class<?> type, Type genericType, MemberInvoker reader) {
        /**
         * Reads this property from the supplied target using its prepared invoker.
         */
        public Object read(Object target) {
            return reader.invoke(target);
        }
    }

    List<AliasProperty> aliasProperties() { return aliasProperties; }

    record AliasProperty(Property property, String prefix, String postfix) {
        String value(String value) {
            return prefix + value + postfix;
        }
    }

    /**
     * One outgoing parent relationship declared by a child model.
     *
     * @param idType          scalar ID type, or the resolved collection element type
     * @param pathInParent    optional parent-relative automatic composition path
     * @param parentModelTypes inferred or explicitly declared possible parent model types; empty for an untyped ID
     * @param apiDoc          optional documentation for the list-valued automatic composition path
     * @param propagateSearch whether ancestor search composition may traverse this edge
     * @param validateAncestors whether cascading assertions may traverse this parent route
     * @param deleteOnParentDeletion whether deletion of this parent owns the child lifecycle
     * @param maxChildren maximum children of this Model type and path, or -1 for unlimited
     * @param required whether at least one existing parent is required
     * @param preventParentDeletion whether surviving children block logical parent deletion
     */
    public record ParentReference(
            Property property,
            Class<?> idType,
            String pathInParent,
            List<Class<?>> parentModelTypes,
            ApiDoc apiDoc,
            boolean deleteOnParentDeletion,
            boolean propagateSearch, boolean validateAncestors,
            int maxChildren, boolean required, boolean preventParentDeletion) {
        public ParentReference {
            parentModelTypes = List.copyOf(parentModelTypes);
        }

        /**
         * Reads the parent-reference value from the supplied target.
         */
        public Object read(Object target) {
            return property.read(target);
        }

        /** Reads distinct scalar parent IDs; a null property or empty collection has no parents. */
        public Collection<?> readIds(Object target) {
            return ids(read(target));
        }

        Collection<?> ids(Object value) {
            if (value == null) {
                return List.of();
            }
            if (!Collection.class.isAssignableFrom(property.type())) {
                return List.of(value);
            }
            Collection<?> values = (Collection<?>) value;
            for (Object id : values) {
                if (id == null || !idType.isInstance(id) || id.getClass().isArray()
                    || id instanceof Collection<?> || id instanceof Map<?, ?>) {
                    throw new IllegalArgumentException("@Parent collection " + property.name()
                                                               + " must contain non-null scalar IDs");
                }
            }
            return values instanceof Set<?> ? values : new LinkedHashSet<>(values);
        }

        /** Returns the statically unique parent type, or {@code null} for untyped and polymorphic references. */
        public Class<?> parentModelType() {
            return parentModelTypes.size() == 1 ? parentModelTypes.getFirst() : null;
        }

        /** Returns whether this reference can point to the supplied parent model type. */
        public boolean supports(Class<?> parentType) {
            return parentModelTypes.stream().anyMatch(candidate -> candidate.equals(parentType));
        }

        /**
         * Resolves the concrete parent model type for one runtime parent ID.
         */
        public Class<?> parentModelType(Object parentId) {
            if (parentModelTypes.size() < 2) {
                return parentModelType();
            }
            if (!(parentId instanceof Id<?> id)) {
                throw new IllegalArgumentException(
                        "Polymorphic @Parent %s requires a typed Id value, but found %s"
                                .formatted(property.name(), parentId == null ? "null" : parentId.getClass().getName()));
            }
            Class<?> runtimeType = id.getType();
            List<Class<?>> exact = parentModelTypes.stream().filter(runtimeType::equals).toList();
            if (exact.size() == 1) {
                return exact.getFirst();
            }
            List<Class<?>> compatible = parentModelTypes.stream()
                    .filter(candidate -> candidate.isAssignableFrom(runtimeType)
                            || runtimeType.isAssignableFrom(candidate))
                    .toList();
            if (compatible.size() == 1) {
                return compatible.getFirst();
            }
            throw new IllegalArgumentException(
                    "Typed parent ID %s refers to %s, which does not select exactly one of %s"
                            .formatted(parentId, runtimeType.getName(),
                                       parentModelTypes.stream().map(Class::getName).toList()));
        }

        /** Returns the parent's exact persisted identity for a functional parent ID value. */
        public String repositoryId(Object parentId) {
            Class<?> parentModelType = parentModelType(parentId);
            return parentModelType == null
                    ? Objects.requireNonNull(parentId, "Parent ID must not be null").toString()
                    : EntityMetadata.of(parentModelType).repositoryId(parentId);
        }

        /**
         * Returns whether a non-empty path in the parent enables automatic Graph composition for this reference.
         */
        public boolean automaticallyComposed() {
            return !pathInParent.isEmpty();
        }

        /** Whether this edge participates in search composition and inherited search activation. */
        public boolean propagatesSearch() {
            return propagateSearch && automaticallyComposed();
        }

        /** Whether this reference declares any SDK-provided relationship check. */
        public boolean constrained() {
            return maxChildren >= 0 || required || preventParentDeletion;
        }
    }

    /** One resolved outgoing relationship, shared by Graph, batch, replay and commit consumers. */
    public record ParentRelationship(
            String parentId,
            Class<?> parentType,
            String pathInParent,
            boolean deleteOnParentDeletion,
            boolean searchExcluded) {

        /** Converts this structural relationship to its commit-wire value. */
        public ModelRelationship asCommitRelationship() {
            return asCommitRelationship(ApplicationProperties.getProperty(
                    ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
        }

        /** Converts this relationship using an already application-scoped Model-name prefix. */
        public ModelRelationship asCommitRelationship(String modelNamePrefix) {
            return ModelRelationship.builder()
                    .parentId(parentId)
                    .parentType(parentType == null ? null : ModelNames.name(parentType, modelNamePrefix))
                    .path(pathInParent)
                    .deleteOnParentDeletion(deleteOnParentDeletion)
                    .searchExcluded(searchExcluded)
                    .build();
        }

        /** Converts this structural relationship to one transient Graph edge. */
        public ModelGraphEdge asGraphEdge(String childId) {
            return asGraphEdge(childId, ApplicationProperties.getProperty(
                    ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
        }

        /** Converts this relationship using an already application-scoped Model-name prefix. */
        public ModelGraphEdge asGraphEdge(String childId, String modelNamePrefix) {
            return new ModelGraphEdge(
                    childId, parentId,
                    parentType == null ? null : ModelNames.name(parentType, modelNamePrefix),
                    pathInParent, -1L, null, deleteOnParentDeletion);
        }
    }

    private record RelationshipKey(
            String parentId, Class<?> parentType, String path) {
    }

    /**
     * Model-aware handler descriptor.
     *
     * @param executable        annotated handler method or constructor
     * @param kind              model-aware handler annotation kind
     * @param modelHandler      whether the handler is declared by a {@link Model}
     * @param receiverModelType model type of a non-static handler receiver, or {@code null}
     * @param targetModelTypes  model types targeted by an apply return value
     * @param collectionApplyResult whether the result names its own targets: an ordered collection of models or
     *                              Graphs, or one Graph
     * @param dynamicApplyResult whether returned model types require runtime validation
     * @param modelParameters   injected model value or {@link Entity} dependencies
     * @param emittedPayloadTypes statically known payload types emitted by an interceptor
     */
    public record HandlerMethod(
            Executable executable,
            HandlerKind kind,
            boolean modelHandler,
            Class<?> receiverModelType,
            List<Class<?>> targetModelTypes,
            boolean collectionApplyResult,
            boolean dynamicApplyResult,
            List<ModelParameter> modelParameters,
            List<Class<?>> emittedPayloadTypes) {
        public HandlerMethod {
            targetModelTypes = List.copyOf(targetModelTypes);
            modelParameters = List.copyOf(modelParameters);
            emittedPayloadTypes = List.copyOf(emittedPayloadTypes);
        }

        /** Whether this handler has a statically or dynamically typed model return value. */
        public boolean hasApplyResult() {
            return !targetModelTypes.isEmpty()
                   || dynamicApplyResult;
        }

        /**
         * Whether this apply declares one Graph or a collection of Graphs as its result. Such an apply reads
         * relationships, also when it loads its Graph itself instead of receiving it as a parameter.
         */
        boolean returnsGraphs() {
            return kind == HandlerKind.APPLY && collectionApplyResult && executable instanceof Method method
                   && (Graph.class.isAssignableFrom(method.getReturnType())
                       || ReflectionUtils.getTypeArguments(method.getGenericReturnType()).stream()
                               .anyMatch(type -> Graph.class.isAssignableFrom(concreteType(type))));
        }

        /**
         * Whether this apply clearly concerns independent models but returns them in a shape that cannot be applied,
         * such as a {@code Stream} or {@code Optional}. A new update is refused if it has no other apply. Stored
         * history is not: the method never took part in it.
         */
        public boolean unsupportedApplyResult() {
            return kind == HandlerKind.APPLY && !hasApplyResult() && executable instanceof Method method
                   && (namesModel(method.getGenericReturnType(), 0)
                       || (modelHandler || !modelParameters.isEmpty()) && isResultContainer(method.getReturnType()));
        }
    }

    private record ApplyResult(
            List<Class<?>> targetModelTypes,
            boolean collection,
            boolean dynamic) {
        private static final ApplyResult NONE =
                new ApplyResult(List.of(), false, false);

        private ApplyResult {
            targetModelTypes = List.copyOf(targetModelTypes);
        }
    }

    /** A centrally cached structural graph-projection root consumed by repository commits. */
    public record GraphProjectionRoot(
            Class<?> modelType,
            GraphProjection projection) {
    }

    private record GraphProjectionRoots(List<GraphProjectionRoot> values, boolean polymorphic) {
        private GraphProjectionRoots(Class<?> modelType) {
            this(inspect(modelType, new LinkedHashSet<>(), false, List.of()),
                    hasPolymorphicParent(modelType, new LinkedHashSet<>()));
        }

        private static boolean hasPolymorphicParent(Class<?> modelType, Set<Class<?>> visited) {
            if (!visited.add(modelType)) { return false; }
            return of(modelType).parentReferences.stream().filter(ParentReference::propagatesSearch)
                    .flatMap(reference -> reference.parentModelTypes().stream())
                    .anyMatch(parent -> !java.lang.reflect.Modifier.isFinal(parent.getModifiers())
                            || hasPolymorphicParent(parent, visited));
        }

        private static List<GraphProjectionRoot> inspect(
                Class<?> modelType, Set<Class<?>> visited, boolean ancestor, Collection<Class<?>> knownModelTypes) {
            if (!visited.add(modelType)) {
                return List.of();
            }
            EntityMetadata metadata = of(modelType);
            List<GraphProjectionRoot> result = new ArrayList<>();
            if (metadata.model != null && metadata.isSearchable()
                && metadata.model.graphProjection().mode() != GraphProjectionMode.NONE
                && (!ancestor || metadata.model.searchSettings().includeDescendants())) {
                result.add(new GraphProjectionRoot(
                        modelType, metadata.model.graphProjection()));
            }
            metadata.parentReferences.stream()
                    .filter(ParentReference::propagatesSearch)
                    .flatMap(reference -> reference.parentModelTypes().stream())
                    .forEach(parent -> {
                        result.addAll(inspect(parent, visited, true, knownModelTypes));
                        if (!java.lang.reflect.Modifier.isFinal(parent.getModifiers())) {
                            knownModelTypes.stream().filter(candidate -> candidate != parent && parent.isAssignableFrom(candidate))
                                    .filter(candidate -> of(candidate).isModel())
                                    .forEach(candidate -> result.addAll(inspect(candidate, visited, true, knownModelTypes)));
                        }
                    });
            return List.copyOf(result);
        }
    }

    /**
     * A model value, {@code Graph<Model>} or ordered graph collection parameter needed by a
     * handler.
     *
     * @param associationProperty explicit payload/metadata property qualifier, or {@code null} for automatic matching
     * @param associationExcludeMetadata whether the explicit qualifier must ignore message metadata
     */
    public record ModelParameter(
            Parameter parameter, Class<?> modelType, boolean graphWrapped,
            boolean collectionWrapped,
            String associationProperty,
            boolean associationExcludeMetadata) {
    }

    public enum HandlerKind {
        APPLY,
        ASSERT_LEGAL,
        INTERCEPT_APPLY
    }

    /**
     * Parses a declared retention time, returning {@code null} if it disables retention.
     */
    public static Duration parseRetention(String value) {
        if (value.equals("-")) {
            return null;
        }
        try {
            Duration result = Duration.parse(value);
            if (result.getSeconds() >= 1) {
                return result;
            }
        } catch (DateTimeParseException ignored) {
            // reported below
        }
        throw new IllegalArgumentException(
                "Search retention should be an ISO-8601 duration of at least one second, in days or smaller units, "
                + "or \"-\": " + value);
    }

    /**
     * Aggregate-neutral persistence settings of an explicitly annotated root.
     */
    public record RootConfiguration(
            RootKind kind,
            ModelConflictPolicy conflictPolicy,
            AutomaticModelHandling automaticHandling,
            boolean eventSourced,
            boolean ignoreUnknownEvents,
            int snapshotPeriod,
            int maxSnapshotCount,
            boolean cached,
            int cachingDepth,
            int checkpointPeriod,
            CommitPolicy commitPolicy,
            EventPublication eventPublication,
            EventPublicationStrategy publicationStrategy,
            boolean directDocument,
            boolean publicDocument,
            boolean materializeGraph,
            GraphProjection graphProjection,
            String collection,
            String timestampPath,
            String endPath,
            String retention) {

        String resolvedCollection(Class<?> type) {
            return resolvedCollection(type, ApplicationProperties.getProperty(
                    ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, ""));
        }

        String resolvedCollection(Class<?> type, String modelNamePrefix) {
            return Optional.of(collection)
                    .filter(value -> !value.isEmpty())
                    .map(ApplicationProperties::substituteProperties)
                    .orElseGet(() -> kind == RootKind.MODEL
                            ? ModelNames.name(type, modelNamePrefix) : type.getSimpleName());
        }

        static RootConfiguration model(
                Model annotation,
                Set<ModelPersistence> persistence) {
            boolean eventSourced = persistence.contains(
                    ModelPersistence.EVENT_SOURCED);
            boolean storesDocument = persistence.contains(
                    ModelPersistence.DOCUMENT);
            return new RootConfiguration(
                    RootKind.MODEL, annotation.conflictPolicy(), annotation.automaticHandling(),
                    eventSourced, annotation.ignoreUnknownEvents(),
                    annotation.snapshotPeriod(), annotation.maxSnapshotCount(), annotation.cached(),
                    annotation.cachingDepth(), annotation.checkpointPeriod(), annotation.commitPolicy(),
                    annotation.eventPublication(), annotation.publicationStrategy(),
                    storesDocument, annotation.searchable(),
                    annotation.graphProjection().mode() != GraphProjectionMode.NONE, annotation.graphProjection(),
                    annotation.searchSettings().collection(), annotation.searchSettings().timestampPath(),
                    annotation.searchSettings().endPath(), annotation.searchSettings().retention());
        }

        static RootConfiguration aggregate(Aggregate annotation) {
            return new RootConfiguration(
                    RootKind.AGGREGATE, ModelConflictPolicy.DEFAULT, AutomaticModelHandling.DEFAULT,
                    annotation.eventSourced(), annotation.ignoreUnknownEvents(),
                    annotation.snapshotPeriod(), annotation.maxSnapshotCount(), annotation.cached(),
                    annotation.cachingDepth(), annotation.checkpointPeriod(), annotation.commitPolicy(),
                    annotation.eventPublication(), annotation.publicationStrategy(),
                    annotation.searchable(), annotation.searchable(), false, null,
                    annotation.collection(), annotation.timestampPath(),
                    annotation.endPath(), "");
        }

        /** Resolves root and handler-level transition settings without retaining either annotation shape. */
        public TransitionSettings transitionSettings(Apply apply) {
            return transitionSettings(
                    apply == null ? EventPublication.DEFAULT : apply.eventPublication(),
                    apply == null ? EventPublicationStrategy.DEFAULT : apply.publicationStrategy(),
                    apply == null ? ModelConflictPolicy.DEFAULT : apply.conflictPolicy());
        }

        TransitionSettings transitionSettings(
                EventPublication publicationOverride,
                EventPublicationStrategy strategyOverride,
                ModelConflictPolicy conflictOverride) {
            EventPublication publication = publicationOverride == EventPublication.DEFAULT
                    ? eventPublication : publicationOverride;
            if (publication == EventPublication.DEFAULT) {
                publication = kind == RootKind.MODEL ? EventPublication.IF_MODIFIED : EventPublication.ALWAYS;
            }
            EventPublicationStrategy strategy = strategyOverride == EventPublicationStrategy.DEFAULT
                    ? publicationStrategy : strategyOverride;
            EventPublicationStrategy eventStrategy = strategy;
            if (strategy == EventPublicationStrategy.DEFAULT) {
                strategy = EventPublicationStrategy.STORE_AND_PUBLISH;
            }
            ModelConflictPolicy conflict = conflictOverride == ModelConflictPolicy.DEFAULT
                    ? conflictPolicy : conflictOverride;
            return new TransitionSettings(this, publication, eventStrategy, strategy, conflict);
        }

        RootConfiguration withTransitionDefaults(
                boolean eventSourced,
                EventPublication eventPublication,
                EventPublicationStrategy publicationStrategy) {
            return new RootConfiguration(
                    kind, conflictPolicy, automaticHandling, eventSourced, ignoreUnknownEvents,
                    snapshotPeriod, maxSnapshotCount, cached, cachingDepth, checkpointPeriod, commitPolicy,
                    eventPublication, publicationStrategy, directDocument, publicDocument, materializeGraph,
                    graphProjection, collection, timestampPath, endPath, retention);
        }

        /** Resolves the shared periodic snapshot policy for this persisted root. */
        public SnapshotSettings snapshotSettings(boolean documentFallback) {
            return new SnapshotSettings(documentFallback ? 1 : snapshotPeriod,
                    kind == RootKind.MODEL && maxSnapshotCount < 0 ? maxSnapshotCount : Math.max(1, maxSnapshotCount));
        }
    }

    /** Shared immutable snapshot trigger and retention settings for Aggregate and Model roots. */
    public record SnapshotSettings(int period, int maxCount) {

        /**
         * Returns whether periodic snapshots are enabled by a positive period.
         */
        public boolean enabled() {
            return period > 0;
        }

        /**
         * Returns whether the stored events cross a snapshot period boundary; disabled snapshots and batches with
         * no stored events return false.
         */
        public boolean due(long sequenceNumber, int storedEventCount) {
            return enabled() && storedEventCount > 0
                   && periodIndex(sequenceNumber) > periodIndex(sequenceNumber - storedEventCount);
        }

        private long periodIndex(long sequenceNumber) {
            return (sequenceNumber + 1L) / period;
        }
    }

    /** Shared resolved policy for one Aggregate or Model transition. */
    public record TransitionSettings(
            RootConfiguration root,
            EventPublication publication,
            EventPublicationStrategy eventStrategy,
            EventPublicationStrategy strategy,
            ModelConflictPolicy conflict) {

        /**
         * Returns whether the publication settings require treating the transition as modified, excluding
         * publish-only transitions.
         */
        public boolean forceModified() {
            return publication == EventPublication.ALWAYS
                   && strategy != EventPublicationStrategy.PUBLISH_ONLY;
        }

        /**
         * Resolves activity, event storage, publication, and state-update effects from the transition settings,
         * modification flag, cascade status, and publish-only state policy.
         */
        public TransitionDecision decide(
                boolean modified, boolean cascadedDeletion,
                boolean publishOnlyUpdatesState) {
            if (cascadedDeletion) {
                return new TransitionDecision(true, root.eventSourced(), false, true);
            }
            if (publication == EventPublication.IF_MODIFIED && !modified) {
                return TransitionDecision.INACTIVE;
            }
            if (publication == EventPublication.NEVER) {
                boolean updateState = root.kind() == RootKind.AGGREGATE || modified;
                return new TransitionDecision(updateState, false, false, updateState);
            }
            return switch (strategy) {
                case STORE_AND_PUBLISH -> new TransitionDecision(true, true, true, true);
                case STORE_ONLY -> new TransitionDecision(true, true, false, true);
                case PUBLISH_ONLY -> new TransitionDecision(
                        true, false, true, modified && publishOnlyUpdatesState);
                case DEFAULT -> throw new IllegalStateException("Unresolved root publication strategy");
            };
        }
    }

    /** Storage-neutral effects of one resolved transition. */
    public record TransitionDecision(
            boolean active, boolean storeEvent,
            boolean publishEvent, boolean updateState) {
        private static final TransitionDecision INACTIVE =
                new TransitionDecision(false, false, false, false);
    }

    public enum RootKind {
        MODEL,
        AGGREGATE
    }

    private record ParentProperty(Property property, Parent annotation) {
    }

    private record ParameterType(
            Class<?> modelType, boolean graphWrapped, boolean collectionWrapped) {
    }

    private static final class TypeValidation {
        private static final TypeValidation INSTANCE =
                new TypeValidation();

        private TypeValidation() {
        }
    }

    private enum VisitState {
        VISITING,
        VISITED
    }
}
