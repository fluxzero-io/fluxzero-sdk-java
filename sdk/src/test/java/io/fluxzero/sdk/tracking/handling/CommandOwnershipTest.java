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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.common.handling.MethodInvocationValidator;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.modeling.EntityParameterResolver;
import io.fluxzero.sdk.modeling.HandlerRepository;
import io.fluxzero.sdk.modeling.Member;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import io.fluxzero.sdk.tracking.handling.authentication.SenderIdParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doReturn;

class CommandOwnershipTest {
    private static final HandlerFilter ALL = (type, method) -> true;
    private static final List<ParameterResolver<? super DeserializingMessage>> DEFAULT_RESOLVERS = List.of(
            new MessageParameterResolver(), new MetadataParameterResolver(), new TimestampParameterResolver(),
            new PayloadParameterResolver(), new EntityParameterResolver());

    @Test
    void statefulRegistrationReservesCommandsWithoutLookingForInstances() {
        HandlerRepository repository = mock(HandlerRepository.class);
        AtomicInteger repositoryRequests = new AtomicInteger();
        var factory = factory(DEFAULT_RESOLVERS, type -> {
            repositoryRequests.incrementAndGet();
            return repository;
        });
        var owner = factory.prepareCommandOwnership(StatefulOwner.class, ALL);

        for (int i = 0; i < 10; i++) {
            assertTrue(owner.test(message(new Command())));
            assertFalse(owner.test(message(new OtherCommand())));
        }
        assertEquals(0, repositoryRequests.get());
        verifyNoInteractions(repository);
    }

    @Test
    void doesNotLoadModelsResolveContextInstantiateHandlersOrRunDecorators() {
        AtomicInteger decorators = new AtomicInteger();
        AtomicInteger validators = new AtomicInteger();
        var factory = new DefaultHandlerFactory(MessageType.COMMAND, handler -> {
            decorators.incrementAndGet();
            return handler;
        }, DEFAULT_RESOLVERS, (message, target, method, arguments) -> validators.incrementAndGet(),
                type -> { throw new AssertionError("repository requested"); }, null, false, null);

        var owner = factory.prepareCommandOwnership(ContextOwner.class, ALL);

        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
        assertEquals(0, decorators.get());
        assertEquals(0, validators.get());
    }

    @Test
    void moreSpecificPassiveDeclarationDoesNotReserveBroadActiveCommand() {
        var owner = ownership(new PassiveSpecific());
        assertFalse(owner.test(message(new Command())));
        assertTrue(owner.test(message(new OtherCommand())));
    }

    @Test
    void moreSpecificActiveDeclarationReservesBroadPassiveCommand() {
        var owner = ownership(new ActiveSpecific());
        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
    }

    @Test
    void disabledMethodsAndRegistrationFilterDoNotReserveCommands() {
        assertFalse(ownership(new DisabledOwner()).test(message(new Command())));
        assertFalse(factory().prepareCommandOwnership(new ActiveSpecific(), (type, method) -> false)
                            .test(message(new Command())));
    }

    @Test
    void allowedClassesRestrictsContextOnlyHandlers() {
        var owner = ownership(new AllowedOwner());
        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
    }

    @Test
    void nestedStatefulMemberDeclarationsNeedNoMemberInstances() {
        var owner = ownership(StatefulMembers.class);
        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
    }

    @Test
    void trackedLocalAndSelfHandlingBoundariesArePreserved() {
        var factory = factory();
        var filter = new TrackedHandlerFilter(MessageType.COMMAND);
        assertFalse(factory.prepareCommandOwnership(new LocalOwner(), filter).test(message(new Command())));
        assertFalse(factory.prepareCommandOwnership(SelfCommand.class, filter).test(message(new SelfCommand())));
        assertTrue(factory.prepareCommandOwnership(TrackedCommand.class, filter).test(message(new TrackedCommand())));
        assertFalse(factory.prepareCommandOwnership(TrackedCommand.class, filter).test(message(new Command())));
    }

    @Test
    void localDispatchRestrictionRemainsEffective() {
        var filter = new LocalDispatchFilter(ALL, (message, method, annotation, target) -> false);
        var owner = factory().prepareCommandOwnership(new ActiveSpecific(), filter);
        var command = message(new Command());
        assertTrue(owner.test(command));
        assertFalse(LocalDispatchFilter.inDispatch(command, false, () -> owner.test(command)));
        assertTrue(owner.test(command));
    }

    @Test
    void selfTrackingSpecializationKeepsItsOwnRegistration() {
        var factory = factory();
        factory.setRegisteredHandlerTypePredicate(type -> type == TrackedSpecialization.class);
        var owner = factory.prepareCommandOwnership(TrackedCommand.class, ALL);
        assertTrue(owner.test(message(new TrackedCommand())));
        assertFalse(owner.test(message(new TrackedSpecialization())));
    }

    @Test
    void classWithoutConstructorDoesNotClaimUninstantiableInstanceMethod() {
        assertFalse(ownership(NoDefaultConstructor.class).test(message(new Command())));
    }

    @Test
    void statefulCreationDeclarationReservesCommandWithoutCallingConstructor() {
        assertTrue(ownership(StatefulCreation.class).test(message(new Command())));
        assertFalse(ownership(StatefulCreation.class).test(message(new OtherCommand())));
    }

    @Test
    void staticDeclarationKeepsTheExistingTargetEligibility() {
        assertFalse(ownership(new StaticOwner("id")).test(message(new Command())));
        assertTrue(ownership(StaticOwner.class).test(message(new Command())));
        assertTrue(ownership(StatefulStaticOwner.class).test(message(new Command())));
        assertFalse(ownership(StatefulStaticOwner.class).test(message(new OtherCommand())));
    }

    @Test
    void contextOnlyAndNoArgumentDeclarationsRemainBroad() {
        assertTrue(ownership(new ContextOnlyOwner()).test(message(new Command())));
        assertTrue(ownership(new ContextOnlyOwner()).test(message(new OtherCommand())));
        assertTrue(ownership(new NoArgumentOwner()).test(message(new Command())));
        assertTrue(ownership(new NoArgumentOwner()).test(message(new OtherCommand())));
    }

    @Test
    void chunkedPayloadCanBeOwnedByAnInputStreamHandlerWithoutReadingIt() {
        var chunked = mock(ChunkedDeserializingMessage.class);
        doReturn(Command.class).when(chunked).getPayloadClass();
        var owner = ownership(new StreamOwner());
        assertTrue(owner.test(chunked));
        assertFalse(owner.test(message(new Command())));
        verify(chunked, never()).getPayload();
    }

    @Test
    void opaqueCustomResolverRetainsOrdinarySelectionInsteadOfGuessingOwnership() {
        var resolver = new OpaqueResolver();
        var factory = factory(List.of(resolver, new PayloadParameterResolver()), type -> null);
        assertNull(factory.prepareCommandOwnership(new ActiveSpecific(), ALL));
        assertEquals(0, resolver.resolutions.get());
    }

    @Test
    void allowedClassesGivesOpaqueResolverAnExplicitCommandBoundary() {
        var resolver = new OpaqueResolver();
        var factory = factory(List.of(resolver, new PayloadParameterResolver()), type -> null);
        var owner = factory.prepareCommandOwnership(new AllowedOwner(), ALL);
        assertNotNull(owner);
        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
        assertEquals(0, resolver.resolutions.get());
    }

    @Test
    void customContextResolverWithSeparatePayloadBoundaryDoesNotRunDuringOwnership() {
        var resolver = new OpaqueResolver() {
            @Override
            public boolean mayApply(Parameter parameter, Annotation annotation, Class<?> targetClass) {
                return parameter.getType() == Dependency.class;
            }
        };
        var factory = factory(List.of(resolver, new PayloadParameterResolver()), type -> null);
        var owner = factory.prepareCommandOwnership(new CustomContextOwner(), ALL);
        assertTrue(owner.test(message(new Command())));
        assertFalse(owner.test(message(new OtherCommand())));
        assertEquals(0, resolver.resolutions.get());
    }

    @Test
    void runtimeMessageFiltersDoNotParticipateInDeclarationOwnership() {
        var factory = factory(List.of(new FailingRuntimeFilter(), new PayloadParameterResolver()), type -> null);
        assertTrue(factory.prepareCommandOwnership(StatefulOwner.class, ALL).test(message(new Command())));
    }

    @Test
    void customFactoryRemainsOpaqueAndFallbackWithoutHandleCommandOwnsNothing() {
        var custom = new DefaultHandlerFactory(MessageType.COMMAND, HandlerDecorator.noOp, DEFAULT_RESOLVERS,
                MethodInvocationValidator.noOp(), type -> null, null, false, null) {};
        assertNull(custom.prepareCommandOwnership(StatefulOwner.class, ALL));
        assertFalse(ownership(new Object()).test(message(new Command())));
    }

    @Test
    void nonCommandFactoryDoesNotAllocateAnOwnershipEntry() {
        var factory = new DefaultHandlerFactory(MessageType.EVENT, HandlerDecorator.noOp, DEFAULT_RESOLVERS,
                MethodInvocationValidator.noOp(), type -> null, null, false, null);
        assertNull(factory.prepareCommandOwnership(StatefulOwner.class, ALL));
    }

    @Test
    void contextFirstOrderingMatchesOrdinarySelectionInBothPolarities() {
        assertSelectionParity(new ContextFirstActive(), new PlainCommand());
        assertSelectionParity(new ContextFirstPassive(), new PlainCommand());
    }

    @Test
    void allowedClassesOrderingMatchesOrdinaryPayloadPriorityInBothPolarities() {
        assertSelectionParity(new AllowedSpecificActive(), new SpecificCommand());
        assertSelectionParity(new AllowedSpecificPassive(), new SpecificCommand());
    }

    @Test
    void customRankingRemainsOpaqueEvenWithAnExplicitPayloadBoundary() {
        ParameterResolver<DeserializingMessage> resolver = new ParameterResolver<>() {
            public boolean mayApply(Parameter p, Annotation a, Class<?> type) { return p.getType() == Dependency.class; }
            public boolean determinesSpecificity() { return true; }
            public int specificityPriority() { return -200; }
            public Function<DeserializingMessage, Object> resolve(Parameter p, Annotation a) {
                return p.getType() == Dependency.class ? ignored -> new Dependency() : null;
            }
        };
        var factory = factory(List.of(resolver, new PayloadParameterResolver()), type -> null);
        var target = new CustomRankingOwner();
        var message = message(new SpecificCommand());
        assertTrue(factory.createHandler(target, ALL, List.of()).orElseThrow().getInvokerOrNull(message).isPassive());
        assertNull(factory.prepareCommandOwnership(target, ALL));
        var inverse = new CustomRankingInverse();
        assertFalse(factory.createHandler(inverse, ALL, List.of()).orElseThrow().getInvokerOrNull(message).isPassive());
        assertNull(factory.prepareCommandOwnership(inverse, ALL));
    }

    @Test
    void noArgumentAllowedClassesKeepsOrdinaryPayloadPriorityInBothPolarities() {
        assertSelectionParity(new NoArgumentSpecificPassive(), new SpecificCommand());
        assertSelectionParity(new NoArgumentSpecificActive(), new SpecificCommand());
    }

    static class NoArgumentSpecificPassive {
        @HandleCommand(passive = true, allowedClasses = SpecificCommand.class) void observer() {}
        @HandleCommand void owner(BaseCommand payload) {}
    }
    static class NoArgumentSpecificActive {
        @HandleCommand(allowedClasses = SpecificCommand.class) void owner() {}
        @HandleCommand(passive = true) void observer(BaseCommand payload) {}
    }

    @Test
    void impossiblePayloadSkipsCentralSelectionButEveryDeclaredPayloadRemainsEligible() {
        AtomicInteger selections = new AtomicInteger();
        var owner = countedOwnership(new TwoPayloadOwner(), DEFAULT_RESOLVERS, selections);
        assertFalse(owner.test(message("unrelated")));
        assertEquals(0, selections.get(), "Non-matching payload must not allocate a central invocation plan");
        assertTrue(owner.test(message(new Command())));
        assertTrue(owner.test(message(new OtherCommand())));
        assertTrue(selections.get() > 0);
    }

    @Test
    void admissionDoesNotExcludeContextOpaqueOrNoArgumentDeclarations() {
        for (Object target : List.of(new ContextOnlyOwner(), new NoArgumentOwner(), new ModelContextOnlyOwner())) {
            AtomicInteger selections = new AtomicInteger();
            assertTrue(countedOwnership(target, DEFAULT_RESOLVERS, selections).test(message(new OtherCommand())));
            assertTrue(selections.get() > 0);
        }
        AtomicInteger selections = new AtomicInteger();
        var opaque = new OpaqueResolver();
        assertTrue(countedOwnership(new AllowedOwner(), List.of(opaque, new PayloadParameterResolver()), selections)
                           .test(message(new Command())));
        assertTrue(selections.get() > 0);
        assertEquals(0, opaque.resolutions.get());
    }

    @Test
    void senderIdAlternativeCanSupplyAFirstParameterForItsSelfPayload() {
        var users = mock(UserProvider.class);
        var factory = factory(List.of(new SenderIdParameterResolver(users), new PayloadParameterResolver()), type -> null);
        assertTrue(factory.prepareCommandOwnership(SenderSelfPayload.class, ALL)
                           .test(message(new SenderSelfPayload())));
        verifyNoInteractions(users);
    }

    private static Predicate<DeserializingMessage> countedOwnership(
            Object target, List<ParameterResolver<? super DeserializingMessage>> resolvers, AtomicInteger selections) {
        var config = HandlerConfiguration.<DeserializingMessage>builder().methodAnnotation(HandleCommand.class)
                .messageFilter(new PayloadFilter().and((message, method, annotation, type) -> {
                    selections.incrementAndGet();
                    return true;
                })).build();
        return CommandOwnership.prepare(target, config, resolvers);
    }

    static class TwoPayloadOwner {
        @HandleCommand void first(Command payload) {}
        @HandleCommand void second(OtherCommand payload) {}
    }
    static class ModelContextOnlyOwner {
        @HandleCommand void handle(RelatedModel model) {}
    }
    @SenderId record SenderToken(String value) {}
    @TrackSelf static class SenderSelfPayload {
        @HandleCommand void handle(SenderToken sender) {}
    }

    private static void assertSelectionParity(Object target, Object payload) {
        var factory = factory();
        var message = message(payload);
        var ordinary = factory.createHandler(target, ALL, List.of()).orElseThrow().getInvokerOrNull(message);
        assertNotNull(ordinary);
        var owner = factory.prepareCommandOwnership(target, ALL);
        assertNotNull(owner);
        assertEquals(!ordinary.isPassive(), owner.test(message), ordinary.getMethod().toString());
    }

    static class PlainCommand {}
    static class BaseCommand {}
    static class SpecificCommand extends BaseCommand {}
    static class ContextFirstActive {
        @HandleCommand void active(Metadata metadata, Object payload) {}
        @HandleCommand(passive = true) void passive(PlainCommand payload) {}
    }
    static class ContextFirstPassive {
        @HandleCommand(passive = true) void passive(Metadata metadata, Object payload) {}
        @HandleCommand void active(PlainCommand payload) {}
    }
    static class AllowedSpecificActive {
        @HandleCommand(allowedClasses = SpecificCommand.class) void active(Metadata metadata) {}
        @HandleCommand(passive = true) void passive(BaseCommand payload) {}
    }
    static class AllowedSpecificPassive {
        @HandleCommand(passive = true, allowedClasses = SpecificCommand.class) void passive(Metadata metadata) {}
        @HandleCommand void active(BaseCommand payload) {}
    }
    static class CustomRankingOwner {
        @HandleCommand(passive = true) void passive(BaseCommand payload, Dependency dependency) {}
        @HandleCommand void active(SpecificCommand payload) {}
    }

    static class CustomRankingInverse {
        @HandleCommand void active(BaseCommand payload, Dependency dependency) {}
        @HandleCommand(passive = true) void passive(SpecificCommand payload) {}
    }

    private static Predicate<DeserializingMessage> ownership(Object target) {
        return factory().prepareCommandOwnership(target, ALL);
    }

    private static DefaultHandlerFactory factory() {
        return factory(DEFAULT_RESOLVERS, type -> { throw new AssertionError("repository requested"); });
    }

    private static DefaultHandlerFactory factory(List<ParameterResolver<? super DeserializingMessage>> resolvers,
                                                 Function<Class<?>, HandlerRepository> repositories) {
        return new DefaultHandlerFactory(MessageType.COMMAND, HandlerDecorator.noOp, resolvers,
                MethodInvocationValidator.noOp(), repositories, null, false, null);
    }

    private static DeserializingMessage message(Object payload) {
        return new DeserializingMessage(new Message(payload), MessageType.COMMAND, null);
    }

    record Command() {}
    record OtherCommand() {}
    record Dependency() {}

    @Model
    record RelatedModel() {}

    @Stateful
    static class StatefulOwner {
        @HandleCommand void handle(Command command) { throw new AssertionError("invoked"); }
    }

    static class ContextOwner {
        ContextOwner() { throw new AssertionError("instantiated"); }
        @HandleCommand void handle(Command command, Metadata metadata, Instant timestamp, RelatedModel related) {}
    }

    static class PassiveSpecific {
        @HandleCommand(passive = true) void handle(Command command) {}
        @HandleCommand void handle(Object command) {}
    }

    static class ActiveSpecific {
        @HandleCommand void handle(Command command) {}
        @HandleCommand(passive = true) void handle(Object command) {}
    }

    static class DisabledOwner {
        @HandleCommand(disabled = true) void handle(Command command) {}
    }

    static class AllowedOwner {
        @HandleCommand(allowedClasses = Command.class) void handle(DeserializingMessage message) {}
    }

    @Stateful
    static class StatefulMembers {
        @Member List<StatefulChild> children;
    }

    static class StatefulChild {
        @Member StatefulMembers backReference;
        @HandleCommand void handle(Command command, StatefulMembers root) {}
    }

    static class LocalOwner {
        @LocalHandler @HandleCommand void handle(Command command) {}
    }

    static class SelfCommand {
        @HandleCommand void handle() {}
    }

    @TrackSelf
    static class TrackedCommand {
        @HandleCommand void handle() {}
    }

    @TrackSelf
    static class TrackedSpecialization extends TrackedCommand {}

    static class NoDefaultConstructor {
        NoDefaultConstructor(String id) {}
        @HandleCommand void handle(Command command) {}
    }

    @Stateful
    static class StatefulCreation {
        @HandleCommand public StatefulCreation(Command command) { throw new AssertionError("instantiated"); }
    }

    static class CustomContextOwner {
        @HandleCommand void handle(Command command, Dependency dependency) {}
    }

    static class StaticOwner {
        StaticOwner(String id) {}
        @HandleCommand static void handle(Command command) {}
    }

    @Stateful
    static class StatefulStaticOwner {
        @HandleCommand static void handle(Command command) {}
    }

    static class ContextOnlyOwner {
        @HandleCommand void handle(Metadata metadata) {}
    }

    static class NoArgumentOwner {
        @HandleCommand void handle() {}
    }

    static class StreamOwner {
        @HandleCommand void handle(InputStream input) {}
    }

    static class OpaqueResolver implements ParameterResolver<DeserializingMessage> {
        final AtomicInteger resolutions = new AtomicInteger();

        @Override
        public Function<DeserializingMessage, Object> resolve(Parameter parameter, Annotation annotation) {
            resolutions.incrementAndGet();
            throw new AssertionError("resolver consulted");
        }

        @Override
        public Function<DeserializingMessage, Object> prepare(Parameter parameter, Annotation annotation) {
            throw new AssertionError("resolver prepared");
        }

        @Override
        public boolean matches(Parameter parameter, Annotation annotation, DeserializingMessage message) {
            throw new AssertionError("resolver matched");
        }
    }

    static class FailingRuntimeFilter extends OpaqueResolver implements MessageFilter<DeserializingMessage> {
        @Override
        public boolean mayApply(Executable method, Class<?> targetClass) {
            return false;
        }

        @Override
        public boolean test(DeserializingMessage message, Executable method,
                            Class<? extends Annotation> annotation, Class<?> targetClass) {
            throw new AssertionError("runtime filter consulted");
        }
    }
}
