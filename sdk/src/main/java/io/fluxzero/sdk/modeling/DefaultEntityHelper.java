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

import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.handling.validation.ValidationUtils;
import lombok.Value;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static io.fluxzero.common.ObjectUtils.asStream;
import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.handling.HandlerInspector.inspect;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedPropertyValue;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedPropertyValues;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotation;
import static io.fluxzero.common.reflection.ReflectionUtils.readProperty;
import static java.util.stream.Collectors.joining;

/**
 * The {@code DefaultEntityHelper} provides the default implementation of the {@link EntityHelper} interface.
 * <p>
 * It is responsible for orchestrating the behavior of domain model entities with respect to: - Intercepting messages
 * using {@code @InterceptApply} handlers - Applying updates or events via {@code @Apply} handlers - Validating updates
 * and asserting legal state transitions using {@code @AssertLegal} handlers
 * <p>
 * This helper is heavily used during message handling and event sourcing to delegate message processing and validation
 * logic to methods annotated on the entity class or its nested members.
 * <p>
 * The class supports efficient handler resolution through memoized lookups, enabling fast, repeatable application of
 * complex domain behaviors.
 */
public class DefaultEntityHelper implements EntityHelper {

    /**
     * Default aggregate annotation used when no explicit @Aggregate is found.
     */
    private static final Aggregate defaultAggregateAnnotation = DefaultAggregate.class.getAnnotation(Aggregate.class);

    /**
     * Default aggregate annotation used when the entity type is unknown. This is used to avoid caching (empty)
     * aggregates of type Object.
     */
    private static final Aggregate unknownAggregateAnnotation = UnknownAggregate.class.getAnnotation(Aggregate.class);

    /**
     * Returns the cached or default @Aggregate annotation for a given type.
     */
    public static Aggregate getRootAnnotation(Class<?> type) {
        return Object.class.equals(type) ? unknownAggregateAnnotation : Optional.<Aggregate>ofNullable(
                ReflectionUtils.getTypeAnnotation(type, Aggregate.class)).orElse(defaultAggregateAnnotation);
    }

    /**
     * Requires a persistent aggregate root type to declare or inherit {@link Aggregate}. An annotation on an enclosing
     * class does not mark a nested type. Plain members and side-effect-free entity wrappers need no such marker.
     *
     * @throws IllegalArgumentException if the type has no aggregate marker
     */
    public static void requireAggregateType(Class<?> type) {
        if (ReflectionUtils.getTypeMetadata(type).typeAnnotation(Aggregate.class) == null) {
            throw new IllegalArgumentException("Aggregate root type %s must declare or inherit @Aggregate."
                                                       .formatted(type.getName()));
        }
    }

    /**
     * Validates a persistent aggregate root once its type is known. Only an empty, untyped root may temporarily use
     * {@link Object}; its first non-null value must have an aggregate marker.
     *
     * @throws IllegalArgumentException if the root's known type has no aggregate marker
     */
    public static void requireAggregateRoot(Entity<?> root) {
        Class<?> type = root.type();
        if (!Object.class.equals(type) || root.isPresent()) {
            requireAggregateType(type);
        }
    }

    /**
     * Returns the shared persistence configuration for a model or aggregate root.
     * <p>
     * Unannotated side-effect-free values retain the default configuration. An unknown {@link Object} root keeps the
     * historical non-caching default used while an aggregate type is still being inferred from its first event.
     */
    public static EntityMetadata.RootConfiguration getRootConfiguration(Class<?> type) {
        return EntityMetadata.of(type).rootConfiguration().orElseGet(
                () -> EntityMetadata.RootConfiguration.aggregate(getRootAnnotation(type)));
    }

    /** Returns the legacy Aggregate defaults even when an Aggregate fallback load is attempted for a Model type. */
    public static EntityMetadata.RootConfiguration getAggregateRootConfiguration(Class<?> type) {
        return EntityMetadata.RootConfiguration.aggregate(getRootAnnotation(type));
    }

    private final Function<Class<?>, HandlerMatcher<Object, HasMessage>> interceptMatchers;
    private final BiFunction<Class<?>, Boolean, HandlerMatcher<Object, DeserializingMessage>> applyMatchers;
    private final Function<Class<?>, HandlerMatcher<Object, MessageWithEntity>> assertLegalMatchers;
    // Preserve the established override point when a custom helper owns legality checks.
    private final boolean customLegalityCheck = getClass() != DefaultEntityHelper.class
            && ReflectionUtils.getAllMethods(getClass()).stream().anyMatch(method ->
                    method.getDeclaringClass() != DefaultEntityHelper.class && method.getName().equals("assertLegal")
                    && Arrays.equals(method.getParameterTypes(), new Class<?>[]{Object.class, Entity.class}));
    private final boolean disablePayloadValidation;
    private final boolean assertCurrentDefault;
    private final ThreadLocal<InterceptionAssertions> interceptionAssertions = new ThreadLocal<>();

    /** Whether a rule or interceptor runs on this thread, which computes on a Graph instead of storing its changes. */
    private static final ThreadLocal<Boolean> evaluating = new ThreadLocal<>();

    static boolean isEvaluating() { return evaluating.get() != null; }

    private static <R> R evaluate(Supplier<R> invocation) {
        if (evaluating.get() != null) { return invocation.get(); }
        evaluating.set(Boolean.TRUE);
        try {
            return invocation.get();
        } finally {
            evaluating.remove();
        }
    }

    /** Also evaluates the elements of a lazy stream, one by one, but not what is done with them. */
    private static Stream<?> evaluateEach(Supplier<?> invocation) {
        Object result = evaluate(invocation);
        if (!(result instanceof Stream<?> stream)) { return asStream(result); }
        Iterator<?> elements = evaluate(stream::iterator);
        return StreamSupport.stream(new Spliterators.AbstractSpliterator<Object>(Long.MAX_VALUE, Spliterator.ORDERED) {
            @Override
            public boolean tryAdvance(Consumer<? super Object> action) {
                if (!evaluate(elements::hasNext)) { return false; }
                action.accept(evaluate(elements::next));
                return true;
            }
        }, false).onClose(stream::close);
    }

    private static final class InterceptionAssertions {
        private java.util.IdentityHashMap<Object, Boolean> checked;
        private Object next;
        InterceptionAssertions(Object input) { next = input; }
        boolean enter(Object input) {
            if (next != input) { return false; }
            next = null;
            return true;
        }
        boolean take(Object value) { return checked != null && checked.remove(value) != null; }
        void retain(Object value) {
            if (checked == null) { checked = new java.util.IdentityHashMap<>(); }
            checked.put(value, true);
        }
    }

    @Override
    public void interceptForValidation(Object value, Entity<?> entity,
                                       java.util.function.BiConsumer<Object, Boolean> consumer) {
        InterceptionAssertions previous = interceptionAssertions.get();
        InterceptionAssertions current = new InterceptionAssertions(value);
        interceptionAssertions.set(current);
        try {
            intercept(value, entity).forEach(update -> consumer.accept(update, current.take(update)));
        } finally {
            if (previous == null) { interceptionAssertions.remove(); }
            else { interceptionAssertions.set(previous); }
        }
    }

    /**
     * Creates a new helper using the given parameter resolvers and configuration.
     *
     * @param parameterResolvers       Resolvers used to inject values into annotated handler methods
     * @param disablePayloadValidation If true, disables bean validation of payloads
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public DefaultEntityHelper(List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                               boolean disablePayloadValidation) {
        this(parameterResolvers, disablePayloadValidation,
             ApplicationProperties.assertCurrent());
    }

    /** Creates a helper with an application-resolved interceptor validation default. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public DefaultEntityHelper(List<ParameterResolver<? super DeserializingMessage>> parameterResolvers,
                               boolean disablePayloadValidation, boolean assertCurrentDefault) {
        this.assertCurrentDefault = assertCurrentDefault;
        this.interceptMatchers = memoize(type -> inspect(
                type, executables(type, EntityMetadata.HandlerKind.INTERCEPT_APPLY), (List) parameterResolvers,
                HandlerConfiguration.builder().methodAnnotation(InterceptApply.class).build()));
        this.applyMatchers = memoize((type, checkCompatibility) -> {
            var entityParameterResolver = new EntityParameterResolver(checkCompatibility);
            List resolvers = parameterResolvers.stream().map(r -> r instanceof EntityParameterResolver ? entityParameterResolver : r).toList();
            return inspect(
                    type, executables(type, EntityMetadata.HandlerKind.APPLY), resolvers,
                    applyHandlerConfiguration(checkCompatibility, entityParameterResolver));
        });
        this.assertLegalMatchers = memoize(type -> inspect(
                type, executables(type, EntityMetadata.HandlerKind.ASSERT_LEGAL), (List) parameterResolvers,
                assertLegalHandlerConfiguration()));
        this.disablePayloadValidation = disablePayloadValidation;
    }

    private static List<Executable> executables(Class<?> type, EntityMetadata.HandlerKind kind) {
        return EntityMetadata.of(type).handlerMethods().stream()
                .filter(handler -> handler.kind() == kind)
                .map(EntityMetadata.HandlerMethod::executable)
                .toList();
    }

    /**
     * Validates model apply methods discovered on the given type.
     * <p>
     * This method is intended for model registration and handler discovery. A void apply declared by a model, or a
     * void apply with a model parameter, cannot identify the independently stored target state and is therefore
     * rejected. Aggregate-only handler types retain their existing mutable-entity behavior.
     *
     * @param type model or apply-handler type to validate
     * @throws IllegalStateException if the type contains a void apply targeting a model
     */
    public static void validateModelApplyMethods(Class<?> type) {
        EntityMetadata.validate(type);
    }

    private static HandlerConfiguration<MessageWithEntity> assertLegalHandlerConfiguration() {
        return HandlerConfiguration.<MessageWithEntity>builder().methodAnnotation(AssertLegal.class)
                .invokeMultipleMethods(true)
                .samePriorityMethodComparator(DefaultEntityHelper::compareAssertLegalMethods)
                .messageFilter((message, executable, handlerAnnotation, targetClass) ->
                        getAnnotation(executable, AssertLegal.class)
                                .map(assertLegal -> assertLegal.afterHandler() == message.isAfterHandler())
                                .orElse(false))
                .build();
    }

    private static int compareAssertLegalMethods(Executable left, Executable right) {
        int result = left.getName().compareTo(right.getName());
        if (result != 0) {
            return result;
        }
        result = parameterTypeNames(left).compareTo(parameterTypeNames(right));
        if (result != 0) {
            return result;
        }
        result = left.getDeclaringClass().getName().compareTo(right.getDeclaringClass().getName());
        if (result != 0) {
            return result;
        }
        return left.toGenericString().compareTo(right.toGenericString());
    }

    private static String parameterTypeNames(Executable executable) {
        return Arrays.stream(executable.getParameterTypes()).map(Class::getName).collect(joining(","));
    }

    protected static HandlerConfiguration<DeserializingMessageWithEntity> applyHandlerConfiguration(
            boolean checkCompatibility, EntityParameterResolver entityParameterResolver) {
        return HandlerConfiguration.<DeserializingMessageWithEntity>builder().methodAnnotation(Apply.class)
                .messageFilter((hi, executable, handlerAnnotation, targetClass) -> {
                    if (executable instanceof Method m && targetClass.isAssignableFrom(hi.getPayloadClass())) {
                        var entity = hi.getEntity();
                        var entityType = entity.type();

                        //return type should match entity
                        Class<?> returnType = m.getReturnType();
                        if (!entityType.isAssignableFrom(returnType) && !returnType.isAssignableFrom(entityType)
                            && !returnType.equals(void.class)) {
                            return false;
                        }

                        if (entity.isPresent() && explicitlyTargetsOtherEntity(hi.getPayload(), entity)) {
                            return false;
                        }

                        //@Apply methods without matching entity parameters should be ignored if the entity is present
                        return !checkCompatibility || entity.isEmpty() || Arrays.stream(m.getParameters())
                                .anyMatch(p -> entityParameterResolver.matches(p, entity)
                                               || receivesGraph(p, m, entityType) && ModelPreview.message(hi) != null);
                    }
                    return true;
                }).build();
    }

    /** Not for a dynamic result: that could be a Graph, which only a commit can turn into the values of its Models. */
    private static boolean receivesGraph(Parameter parameter, Method method, Class<?> modelType) {
        if (method.getReturnType() == Object.class) { return false; }
        EntityMetadata.ModelParameter model = Graph.class.isAssignableFrom(parameter.getType())
                ? EntityMetadata.modelParameters(method).parameters().get(parameter) : null;
        return model != null && ModelPreview.selectsRoot(model, modelType);
    }

    private static boolean explicitlyTargetsOtherEntity(Object payload, Entity<?> entity) {
        Object entityId = entity.id();
        if (payload == null || entityId == null || !hasSelfReferentialMember(entity.type())) {
            return false;
        }
        Object routingKey = getAnnotatedPropertyValue(payload, io.fluxzero.sdk.publishing.routing.RoutingKey.class)
                .orElse(null);
        if (routingKey != null) {
            if (entityId.equals(routingKey) || entity.aliases().stream().anyMatch(routingKey::equals)) {
                return false;
            }
            return true;
        }
        String idProperty = entity.idProperty();
        if (idProperty == null) {
            return false;
        }
        return readProperty(idProperty, payload).filter(candidate -> !entityId.equals(candidate)).isPresent();
    }

    private static boolean hasSelfReferentialMember(Class<?> entityType) {
        return entityType != null && EntityMetadata.of(entityType).hasSelfReferentialMember();
    }

    /**
     * Intercepts the given value using {@code @InterceptApply} methods defined on the entity. Interceptors may
     * transform or replace the original message.
     */
    @Override
    public Stream<?> intercept(Object value, Entity<?> entity) {
        Object payload = Optional.ofNullable(DeserializingMessage.getCurrent())
                .map(DeserializingMessage::getMetadata)
                .<Object>map(currentMetadata -> {
                    if (value instanceof HasMessage) {
                        Message result = Message.asMessage(value);
                        return result.withMetadata(currentMetadata.with(result.getMetadata()));
                    }
                    return new Message(value, currentMetadata);
                }).orElse(value);
        MessageWithEntity m = new MessageWithEntity(payload, entity);
        InterceptionAssertions active = interceptionAssertions.get();
        InterceptionAssertions checks = active != null && active.enter(value) ? active : null;
        boolean previouslyAsserted = checks != null && checks.take(value);
        return getInterceptInvoker(m)
                .map(i -> {
                    InterceptApply interceptApply = i.getMethodAnnotation();
                    if (interceptApply != null && interceptApply.input().retained()) {
                        throw new IllegalStateException(
                                "@InterceptApply(input = %s) on %s is supported for @Model types only; %s is not a Model"
                                        .formatted(interceptApply.input(), i.getMethod().toGenericString(),
                                                   entity.root().type().getName()));
                    }
                    InterceptApply annotation = checks == null ? null : interceptApply;
                    boolean assertCurrent = checks != null && annotation != null
                                            && annotation.assertCurrent().enabled(assertCurrentDefault);
                    if (assertCurrent && !previouslyAsserted) { assertLegal(m, entity); }
                    boolean[] retained = assertCurrent || previouslyAsserted ? new boolean[1] : null;
                    return evaluateEach(i::invoke).flatMap(v -> {
                        boolean retainCurrent = retained != null && !retained[0];
                        if (retained != null) { retained[0] = true; }
                        Message message = v instanceof HasMessage hm
                                ? hm.toMessage() : Message.asMessage(v).withTimestamp(m.getTimestamp());
                        message = message.withMetadata(m.getMetadata().with(message.getMetadata()));
                        if (retainCurrent
                            && (!(v instanceof HasMessage) || v == value)
                            && message.getPayload() == m.getPayload() && message.getMetadata().equals(m.getMetadata())) {
                            checks.retain(message);
                        }
                        if (message.getPayloadClass().equals(m.getPayloadClass())) {
                            return Stream.of(message);
                        }
                        if (checks != null) { checks.next = message; }
                        return intercept(message, entity);
                    });
                }).orElseGet(() -> {
                    if (previouslyAsserted) { checks.retain(value); }
                    return Stream.of(value);
                });
    }

    /**
     * Recursively resolves the best-matching interceptor method, including nested members.
     */
    protected Optional<HandlerInvoker> getInterceptInvoker(MessageWithEntity m) {
        return interceptMatchers.apply(m.getPayloadClass()).getInvoker(m.getPayload(), m)
                .or(() -> {
                    for (Entity<?> child : m.getEntity().possibleTargets(m.getPayload())) {
                        var childInvoker = getInterceptInvoker(m.withEntity(child));
                        if (childInvoker.isPresent()) {
                            return childInvoker;
                        }
                    }
                    return Optional.empty();
                });
    }

    /**
     * Finds a handler method annotated with {@code @Apply} and wraps it to preserve apply context flags.
     */
    @Override
    public Optional<HandlerInvoker> applyInvoker(DeserializingMessage event, Entity<?> entity, boolean searchChildren,
                                                 boolean checkCompatibility) {
        var message = new DeserializingMessageWithEntity(event, entity);
        Class<?> entityType = entity.type();
        Optional<HandlerInvoker> result =
                applyMatchers.apply(entityType, checkCompatibility).getInvoker(entity.get(), message)
                        .or(() -> applyMatchers.apply(message.getPayloadClass(), checkCompatibility)
                                .getInvoker(message.getPayload(), message))
                        .map(i -> new HandlerInvoker.DelegatingHandlerInvoker(i) {
                            @Override
                            public Object invoke(BiFunction<Object, Object, Object> combiner) {
                                return message.apply(m -> {
                                    boolean wasApplying = Entity.isApplying();
                                    try {
                                        Entity.applying.set(true);
                                        Object result = entity.root() instanceof ModelRoot
                                                ? ModelApplyPublicationGuard.run(delegate.getMethod(), delegate::invoke)
                                                : delegate.invoke();
                                        if (result == null && !delegate.expectResult()) {
                                            return entity.get(); //Annotated method returned void - apparently the entity is mutable
                                        }
                                        return result;
                                    } finally {
                                        Entity.applying.set(wasApplying);
                                    }
                                });
                            }
                        });
        if (result.isEmpty() && searchChildren) {
            for (Entity<?> e : entity.possibleTargets(event.getPayload())) {
                result = applyInvoker(event, e, true, checkCompatibility);
                if (result.isPresent()) {
                    return result;
                }
            }
        }
        return result;
    }

    /**
     * Performs a validation check using {@code @AssertLegal} handlers for the provided payload. This method is called
     * both before and after the handler completes, depending on the annotation's settings.
     */
    @Override
    public <E extends Exception> void assertLegal(Object value, Entity<?> entity) throws E {
        assertLegal(value, entity, false);
        AggregateUpdateScope.validate(() -> assertLegal(value, entity, true));
    }

    @Override
    public <E extends Exception> void assertLegalForApply(Object value, ModifiableAggregateRoot<?> root) throws E {
        if (customLegalityCheck) {
            EntityHelper.super.assertLegalForApply(value, root);
            return;
        }
        assertLegal(value, root.getDelegate(), false);
        AggregateUpdateScope.validate(() -> assertLegal(value, root.getDelegate(), true));
    }

    private void assertLegal(Object value, Entity<?> entity, boolean afterHandler) {
        if (value == null) {
            return;
        }

        //value needs to be valid
        if (!disablePayloadValidation && !afterHandler) {
            ValidationUtils.assertValid(value instanceof HasMessage hasMessage ? hasMessage.getPayload() : value);
        }

        //check recursive on value and entity
        assertLegalRecursive(value, entity, afterHandler,
                             value instanceof HasMessage hasMessage ? hasMessage.getPayload() : value);
    }

    /**
     * Performs recursive validation for the value and any nested properties or child entities.
     */
    private void assertLegalRecursive(Object value, Entity<?> entity, boolean afterHandler, Object payload) {
        assertLegalValue(payload.getClass(), payload, value, entity, afterHandler);
        assertLegalValue(entity.type(), entity.get(), value, entity, afterHandler);
        entity.possibleTargets(payload).forEach(e -> assertLegalRecursive(value, e, afterHandler, payload));
    }

    /**
     * Resolves and invokes @AssertLegal handlers for the given target.
     */
    private void assertLegalValue(Class<?> targetType, Object target, Object value, Entity<?> entity,
                                  boolean afterHandler) {
        if (value == null) {
            return;
        }
        MessageWithEntity message = new MessageWithEntity(value, entity, afterHandler);
        Collection<Object> properties = getAnnotatedPropertyValues(target, AssertLegal.class);
        // Snapshot field delegates before invoking application code. Most checks have no delegates.
        Collection<Object> delegates = properties.isEmpty() ? null : new HashSet<>(properties);
        HandlerInvoker invoker = assertLegalMatchers.apply(targetType).getInvokerOrNull(target, message);
        if (invoker != null) {
            Object result = evaluate(() -> invoker.invoke((first, second) -> Stream.concat(
                    first instanceof Collection<?> c ? c.stream() : Stream.of(first),
                    second instanceof Collection<?> c ? c.stream() : Stream.of(second)).toList()));
            if (delegates == null) {
                if (result == null) {
                    return;
                }
                delegates = new HashSet<>(properties);
            }
            if (result instanceof Collection<?> collection) {
                delegates.addAll(collection);
            } else {
                delegates.add(result);
            }
        }
        if (delegates != null) {
            for (Object delegate : delegates) {
                if (delegate != null) {
                    assertLegalValue(delegate.getClass(), delegate, value, entity, afterHandler);
                }
            }
        }
    }

    /**
     * Returns an exception if the value is illegal for the current entity, or {@code Optional.empty()} if legal.
     */
    @Override
    @SuppressWarnings("unchecked")
    public <E extends Exception> Optional<E> checkLegality(Object value, Entity<?> entity) {
        try {
            assertLegal(value, entity);
            return Optional.empty();
        } catch (Exception e) {
            return Optional.of((E) e);
        }
    }

    /**
     * Convenience method that returns {@code true} if {@link #checkLegality} yields no error.
     */
    @Override
    public boolean isLegal(Object value, Entity<?> entity) {
        return checkLegality(value, entity).isEmpty();
    }

    /**
     * Fallback default annotation for when an entity type lacks an explicit @Aggregate declaration.
     */
    @Aggregate
    static class DefaultAggregate {
    }

    /**
     * Annotation for an (empty) entity of type Object (type unknown).
     */
    @Aggregate(cached = false)
    static class UnknownAggregate {
    }

    /**
     * Wraps a message and its corresponding entity for use in interception or handler invocation.
     */
    @Value
    protected static class MessageWithEntity implements HasMessage, HasEntity {
        Entity<?> entity;
        Object payload;
        boolean afterHandler;

        public MessageWithEntity(Object payload, Entity<?> entity) {
            this(payload, entity, false);
        }

        public MessageWithEntity(Object payload, Entity<?> entity, boolean afterHandler) {
            this.payload = payload;
            this.entity = entity;
            this.afterHandler = afterHandler;
        }

        /**
         * Returns a copy with the supplied associated entity, preserving the payload and after-handler flag.
         */
        public MessageWithEntity withEntity(Entity<?> entity) {
            return new MessageWithEntity(payload, entity, afterHandler);
        }

        @Override
        public Metadata getMetadata() {
            return payload instanceof HasMetadata ? ((HasMetadata) payload).getMetadata() : Metadata.empty();
        }

        @Override
        public Message toMessage() {
            return Message.asMessage(payload);
        }

        @SuppressWarnings("unchecked")
        @Override
        public <R> R getPayload() {
            return payload instanceof HasMessage ? ((HasMessage) payload).getPayload() : (R) payload;
        }
    }

    /**
     * Decorates a {@link DeserializingMessage} with an associated entity.
     */
    @Value
    protected static class DeserializingMessageWithEntity extends DeserializingMessage implements HasEntity {
        Entity<?> entity;

        public DeserializingMessageWithEntity(DeserializingMessage message, Entity<?> entity) {
            super(message);
            this.entity = entity;
        }
    }

}
