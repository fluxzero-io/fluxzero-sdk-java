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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.HandlerRegistry;
import io.fluxzero.sdk.tracking.handling.LocalDispatchFilter;
import io.fluxzero.sdk.tracking.handling.validation.Validator;

import java.lang.reflect.Parameter;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Registration and dispatch facade for independent-model handlers.
 *
 * <p>This type registers models and delegates application-bound definition lookup to {@link MutationPlan}. It owns no
 * evaluation, commit, retry, batching or completion state; every invocation delegates to the single
 * {@link ModelPipeline} lifecycle.</p>
 */
public final class ModelCommitHandlerRegistry implements HandlerRegistry, HandlerFactory, AutoCloseable {
    /** Framework target of the automatic local command handler; its effective consumer target is the payload class. */
    public static Class<?> automaticHandlerTarget() {
        return ModelPipeline.class;
    }

    private final DefaultModelRepository repository;
    private final MutationPlan.Catalog definitions;
    private final ModelPipeline pipeline;
    private final Handler<DeserializingMessage> decoratedHandler;
    private final HandlerDecorator handlerDecorator;
    private final DispatchInterceptor commandDispatchInterceptor;
    private volatile boolean localHandlingEnabled;
    private volatile boolean restrictedLocalHandlingEnabled;
    private Predicate<DeserializingMessage> commandOwnership = ignored -> false;

    /**
     * Adds a registration-based ownership check for automatic local command handling. Explicit Model operations
     * remain available to the owning handler. Configure before exposing the registry to dispatch.
     */
    public ModelCommitHandlerRegistry withCommandOwnership(Predicate<DeserializingMessage> ownership) {
        commandOwnership = commandOwnership.or(Objects.requireNonNull(ownership, "ownership"));
        return this;
    }

    /**
     * Checks the constraints of every update that application code asserts or applies explicitly. Without this, or
     * with {@code null}, explicit updates are not validated. Configure before exposing the registry to dispatch.
     */
    public ModelCommitHandlerRegistry withPayloadValidation(Validator validator) {
        pipeline.payloadValidator(validator);
        return this;
    }

    /**
     * Captures the current context for explicit updates that are asserted and applied on another thread. The update
     * that is being handled stays known as validated there.
     */
    public static ThreadLocalContext.Snapshot captureUpdateContext() {
        return ModelPipeline.captureUpdateContext();
    }

    /**
     * Creates the automatic model registration facade and its single execution pipeline.
     * The command dispatch interceptor finalizes deferred external-only side effects when a durable Model handler
     * is actually selected; ordinary local handlers keep their dispatch-local state.
     */
    public ModelCommitHandlerRegistry(
            DefaultModelRepository repository,
            EventStoreClient eventStoreClient,
            Serializer serializer,
            Serializer snapshotSerializer,
            DocumentSerializer documentSerializer,
            DispatchInterceptor commandDispatchInterceptor,
            DispatchInterceptor eventDispatchInterceptor,
            String source,
            List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
            HandlerDecorator handlerDecorator,
            ModelConflictPolicy conflictPolicy,
            ModelConflictResolver conflictResolver,
            int maxConflictRetries,
            AutomaticModelHandling automaticHandling,
            GraphProjectionCompletion graphProjectionCompletion) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.handlerDecorator = Objects.requireNonNull(handlerDecorator, "handlerDecorator");
        this.commandDispatchInterceptor = Objects.requireNonNull(commandDispatchInterceptor, "commandDispatchInterceptor");
        MutationPlan.Compiler shared = repository.modelDefinitionCompiler();
        MutationPlan.Compiler compiler = shared == null ? new MutationPlan.Compiler(parameterResolvers) : shared;
        this.definitions = new MutationPlan.Catalog(compiler, automaticHandling);
        this.pipeline = new ModelPipeline(
                repository, eventStoreClient, serializer, snapshotSerializer,
                documentSerializer, eventDispatchInterceptor, source,
                conflictPolicy, conflictResolver, maxConflictRetries,
                graphProjectionCompletion, compiler, definitions::get, definitions::learn,
                () -> localHandlingEnabled, definitions::contextualDeadlineTypes,
                definitions::knownModelTypes, definitions::knownModelTypeCount);
        this.decoratedHandler = automaticHandler(handlerDecorator, null);
    }

    /** Returns the repository shared by automatic handling and public model loads. */
    public DefaultModelRepository repository() {
        return repository;
    }

    /** Returns the canonical target of a statically unambiguous single-Model apply, or {@code null}. */
    public String routingTarget(Message message) {
        return definitions.get(message.getPayloadClass()).targets().routingTarget(message);
    }

    /** Returns the model types registered as handlers in this application. */
    public List<Class<?>> registeredModelTypes() {
        return definitions.registeredModelTypes();
    }

    /** Returns registered or structurally referenced concrete model types. */
    public List<Class<?>> knownModelTypes() {
        return definitions.knownModelTypes();
    }

    /** Registers Model definitions for migration without enabling command tracking or Graph projections. */
    public Registration registerMigrationTypes(
            Collection<Class<?>> modelTypes) {
        List<Class<?>> validated = List.copyOf(new LinkedHashSet<>(
                Objects.requireNonNull(modelTypes, "Model types")));
        validated.forEach(type -> {
            if (!EntityMetadata.of(type).isModel()) {
                throw new IllegalArgumentException(
                        type.getName() + " is not a Model root");
            }
            repository.modelName(type);
        });
        validated.forEach(definitions::register);
        return () -> validated.forEach(definitions::unregister);
    }

    /** Executes one explicit update through the model pipeline. */
    public CompletableFuture<Void> assertAndApply(Message update) {
        return pipeline.assertAndApply(update);
    }

    /** Executes one explicit update against the selected persisted model. */
    public CompletableFuture<Void> assertAndApply(Message update, String modelId, Class<?> modelType) {
        return pipeline.assertAndApply(update, modelId, modelType);
    }

    /** Executes one explicit update against the selected persisted model without the rules that could refuse it. */
    public CompletableFuture<Void> apply(Message update, String modelId, Class<?> modelType) {
        return pipeline.apply(update, modelId, modelType);
    }

    /** Executes independent explicit updates with shared transport batching. */
    public CompletableFuture<Void> assertAndApplyAll(List<Message> updates) {
        return pipeline.assertAndApplyAll(updates);
    }

    /** Checks whether an update would be accepted, except for its after-handler assertions, without committing. */
    public CompletableFuture<Void> assertLegal(Message update) {
        return pipeline.assertLegal(update);
    }

    /** Checks whether an update of the given Graph would be accepted, including the changes made in that Graph. */
    public CompletableFuture<Void> assertLegal(Message update, Graph<?> target) {
        return pipeline.assertLegal(update, target);
    }

    /** Creates the message of an explicit update; a payload gets the metadata and time of the handled message. */
    public static Message modelMessage(Object update) {
        if (update instanceof HasMessage) {
            return Message.asMessage(update);
        }
        DeserializingMessage current = DeserializingMessage.getCurrent();
        return current == null ? Message.asMessage(update)
                : new Message(update, current.getMetadata(), null, current.getTimestamp());
    }

    /** Replays one already accepted event without command assertions or interception. */
    public CompletableFuture<Void> applyStoredEvent(Message event) {
        return pipeline.applyStoredEvent(event);
    }

    /**
     * Applies one existing globally published event without republishing it. Call from the matching event
     * tracker batch or supply the original message ID and metadata outside event tracking. The SDK needs
     * the original protected keys and their namespace to link them to the new Models.
     */
    public CompletableFuture<Void> migratePublishedEvent(
            Message event, long eventIndex) {
        return pipeline.migratePublishedEvent(event, eventIndex);
    }

    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message) {
        return handle(message, true);
    }

    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message, boolean allowExternalPublication) {
        if (!(allowExternalPublication ? localHandlingEnabled : restrictedLocalHandlingEnabled)
            || message.getMessageType() == MessageType.COMMAND
               && definitions.get(message.getPayloadClass()).automatic() && commandOwnership.test(message)) {
            return Optional.empty();
        }
        HandlerInvoker invoker = decoratedHandler.getInvokerOrNull(message);
        if (invoker == null) {
            return Optional.empty();
        }
        try {
            Message command = message.toMessage();
            try {
                // Durable Model events may outlive this dispatch. Preserve the eager restoration/commit boundary.
                commandDispatchInterceptor.beforeExternalDispatch(command, message.getMessageType(), message.getTopic());
            } finally {
                commandDispatchInterceptor.completeLocalDispatch(command);
            }
            Object result = invoker.invoke();
            if (result instanceof CompletableFuture<?> future) {
                return Optional.of(future.thenApply(value -> value));
            }
            return Optional.of(CompletableFuture.completedFuture(result));
        } catch (Throwable failure) {
            return Optional.of(CompletableFuture.failedFuture(failure));
        }
    }

    @Override
    public boolean canHandle(DeserializingMessage message) {
        return localHandlingEnabled
               && message.getMessageType() == MessageType.COMMAND
               && definitions.get(message.getPayloadClass()).automatic()
               && !commandOwnership.test(message);
    }

    ModelCommitPolicy commitPolicyFor(Class<?> payloadType) {
        return definitions.get(payloadType).commitPolicy();
    }

    ModelPipeline pipeline() {
        return pipeline;
    }

    @Override
    public Registration registerHandler(Object target, HandlerFilter handlerFilter) {
        Class<?> targetType = ReflectionUtils.asClass(target);
        if (!EntityMetadata.of(targetType).isModel()) {
            return Registration.noOp();
        }
        repository.modelName(targetType);
        definitions.register(targetType);
        EntityMetadata.graphProjectionRoots(targetType)
                .forEach(root -> repository.registerGraphProjection(
                        root.modelType(), false));
        return () -> definitions.unregister(targetType);
    }

    @Override
    public List<?> trackingTargets(Object target, HandlerFilter handlerFilter) {
        Class<?> targetType = ReflectionUtils.asClass(target);
        if (!EntityMetadata.of(targetType).isModel()) {
            return List.of(target);
        }
        List<Class<?>> payloadTypes = trackedPayloadTypes(targetType, handlerFilter);
        return payloadTypes.isEmpty() ? List.of(target) : payloadTypes;
    }

    /**
     * Returns the payload types that registering the given Model as a handler starts tracking: the payloads its own
     * and its members' {@code @Apply} and {@code @InterceptApply} methods name. Registering one of these payload types
     * as well would track it twice.
     */
    public static List<Class<?>> trackedPayloadTypes(Class<?> modelType, HandlerFilter handlerFilter) {
        if (!EntityMetadata.of(modelType).isModel()) {
            return List.of();
        }
        // The records of a sealed interface are known, and have methods of their own.
        return List.copyOf(EntityMetadata.permittedTypes(modelType).stream().flatMap(type -> Stream.concat(
                        EntityMetadata.of(type).handlerMethods().stream(), EmbeddedModelPlan.methods(type).stream()))
                .filter(handler -> handler.kind() != EntityMetadata.HandlerKind.ASSERT_LEGAL)
                .filter(handler -> handlerFilter.test(
                        handler.executable().getDeclaringClass(), handler.executable()))
                .flatMap(handler -> commandPayloadTypes(handler).stream())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)));
    }

    /**
     * Returns whether the given payload type declares an {@code @Apply} method that creates, changes or removes a
     * {@link Member} of a Model which the payload addresses with a typed ID. Registering such a payload type as a
     * handler tracks its commands, like a payload whose {@code @Apply} returns a Model. A payload that addresses the
     * owner with an untyped ID does not name its owner; see {@link #declaresMemberApply(Class, Collection)}.
     */
    public static boolean declaresMemberApply(Class<?> payloadType) {
        return EmbeddedModelPlan.declaresMemberApply(payloadType);
    }

    /**
     * Returns whether the given payload type declares an {@code @Apply} method that creates, changes or removes a
     * {@link Member} of one of the given Models. This recognizes a payload that addresses its owner with an untyped
     * ID, for which the Models that an application registers as handlers are the possible owners.
     */
    public static boolean declaresMemberApply(Class<?> payloadType, Collection<Class<?>> modelTypes) {
        return EmbeddedModelPlan.declaresMemberApply(payloadType, modelTypes);
    }

    private static List<Class<?>> commandPayloadTypes(EntityMetadata.HandlerMethod handler) {
        return Stream.of(handler.executable().getParameters())
                .filter(parameter -> handler.modelParameters().stream()
                        .noneMatch(model -> model.parameter().equals(parameter)))
                .map(Parameter::getType)
                .filter(type -> !isFrameworkParameter(type))
                .toList();
    }

    @Override
    public Optional<Handler<DeserializingMessage>> createHandler(
            Object target,
            HandlerFilter handlerFilter,
            List<HandlerInterceptor> extraInterceptors) {
        Class<?> targetType = ReflectionUtils.asClass(target);
        if (EntityMetadata.of(targetType).isModel()) {
            return Optional.empty();
        }
        MutationPlan definition = definitions.get(targetType);
        boolean selected = definition.automatic() && definition.reducer().methods().stream()
                .anyMatch(handler -> handlerFilter.test(
                        handler.executable().getDeclaringClass(), handler.executable()));
        if (!selected) {
            return Optional.empty();
        }
        HandlerDecorator decorator = Stream.concat(extraInterceptors.stream(), Stream.of(handlerDecorator))
                .reduce(HandlerDecorator::andThen).orElseThrow();
        return Optional.of(automaticHandler(decorator, targetType));
    }

    private Handler<DeserializingMessage> automaticHandler(HandlerDecorator decorator, Class<?> type) {
        Handler<DeserializingMessage> handler = decorator.wrap(pipeline.handler(type));
        return repository.managesProtectedValues() ? ProtectedCommand.wrap(handler) : handler;
    }

    @Override
    public boolean hasLocalHandlers() {
        return localHandlingEnabled;
    }

    @Override
    public boolean canSkipLocalHandling(MessageType messageType, Class<?> payloadType) {
        return !localHandlingEnabled;
    }

    @Override
    public boolean supportsDeferredExternalization() {
        return true;
    }

    @Override
    public void setSelfHandlerFilter(HandlerFilter selfHandlerFilter) {
        localHandlingEnabled = (selfHandlerFilter instanceof LocalDispatchFilter split
                ? split.ordinary() : selfHandlerFilter) == HandlerFilter.ALWAYS_HANDLE;
        restrictedLocalHandlingEnabled = !(selfHandlerFilter instanceof LocalDispatchFilter) && localHandlingEnabled;
    }

    private static boolean isFrameworkParameter(Class<?> type) {
        return type.equals(Instant.class)
               || type.equals(io.fluxzero.common.api.Metadata.class)
               || type.equals(Message.class)
               || type.equals(DeserializingMessage.class);
    }

    @Override
    public void close() {
        pipeline.close();
    }
}
