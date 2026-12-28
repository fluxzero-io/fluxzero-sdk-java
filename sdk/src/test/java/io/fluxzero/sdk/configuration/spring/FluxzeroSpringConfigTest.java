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

package io.fluxzero.sdk.configuration.spring;

import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.MessageParameterResolver;
import io.fluxzero.sdk.tracking.handling.Stateful;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.web.SocketEndpoint;
import lombok.NonNull;
import lombok.Value;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.stereotype.Component;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = FluxzeroSpringConfigTest.Config.class)
@TestPropertySource(properties = {
        "existingProperty=test", "emptyProperty=",
        "fluxzero.serialization.typeAliases=legacy.spring.*=current.spring.*"
})
@Slf4j
public class FluxzeroSpringConfigTest {
    @Test
    void dottedSpringSettingsSelectConnectedClientFromBuilderSource() {
        var context = mock(org.springframework.context.ApplicationContext.class);
        var environment = new org.springframework.core.env.StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("connection", Map.of(
                "fluxzero.base-url", "ws://localhost:8080", "fluxzero.application.name", "spring-app",
                "fluxzero.namespace", "spring-namespace")));
        var builder = mock(FluxzeroBuilder.class);
        when(builder.propertySource()).thenReturn(new SpringPropertySource(environment));
        var result = mock(Fluxzero.class);
        var selected = new java.util.concurrent.atomic.AtomicReference<Client>();
        when(builder.build(any(Client.class))).thenAnswer(invocation -> {
            selected.set(invocation.getArgument(0));
            return result;
        });
        var configuration = new FluxzeroSpringConfig(context);
        try {
            assertEquals(result, configuration.fluxzero(builder, List.of()));
            assertTrue(selected.get() instanceof io.fluxzero.sdk.configuration.client.WebSocketClient);
            assertEquals("spring-app", selected.get().name());
            assertEquals("spring-namespace", selected.get().namespace());
        } finally {
            if (selected.get() != null) {
                selected.get().shutDown();
            }
            configuration.destroy();
        }
    }

    private static final User mockUser = mock(User.class);
    private static final UserProvider mockUserProvider = mock(UserProvider.class);
    private static final List<String> shutdownOrder = new CopyOnWriteArrayList<>();

    static {
        when(mockUserProvider.fromMessage(any(DeserializingMessage.class))).thenReturn(mockUser);
    }

    @Autowired
    private Fluxzero fluxzero;

    @Autowired
    ListableBeanFactory beanFactory;

    @Test
    void testHandleCommand() {
        String result = fluxzero.commandGateway().sendAndWait("command");
        assertEquals("upcasted result", result);
    }

    @Test
    void testHandleAggregateCommand() {
        Object result = fluxzero.commandGateway().sendAndWait(new AggregateCommand());
        assertNull(result);
    }

    @Test
    void testUserProviderInjected() {
        assertEquals(mockUser, fluxzero.queryGateway().sendAndWait(new GetUser()));
    }

    @Test
    void testCacheReplaced() {
        assertTrue(fluxzero.cache() instanceof CustomCache);
    }

    @Test
    void testConditionalPropertyMissing() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ConditionalPropertyMissing.class));
    }

    @Test
    void testConditionalPropertyEmpty() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ConditionalPropertyEmpty.class));
    }

    @Test
    void testConditionalPropertyPresent() {
        assertNotNull(beanFactory.getBean(ConditionalPropertyPresent.class));
    }

    @Test
    void testConditionalOnMissingPropertyMissing() {
        assertNotNull(beanFactory.getBean(ConditionalOnMissingProperty_PropertyMissing.class));
    }

    @Test
    void testConditionalOnMissingPropertyPresent() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ConditionalOnMissingProperty_PropertyPresent.class));
    }

    @Test
    void testConditionalComponentMissing() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ConditionalBeanMissing.class));
    }

    @Test
    void testConditionalComponentPresent() {
        assertNotNull(beanFactory.getBean(ConditionalBeanPresent.class));
    }

    @Test
    void testPropertySetUsingCustomizer() {
        assertEquals("firstCustomizerValue", fluxzero.apply(fc -> ApplicationProperties.getProperty("bar")));
        assertEquals("secondCustomizerValue", fluxzero.apply(fc -> ApplicationProperties.getProperty("foo")));
    }

    @Test
    void typeAliasesCanBeConfiguredThroughSpringEnvironment() {
        assertEquals("current.spring.Type", fluxzero.serializer().upcastType("legacy.spring.Type"));
    }

    @Test
    void testConfigurationExposesAssembledParameterResolvers() {
        assertTrue(fluxzero.configuration().parameterResolvers().stream()
                           .anyMatch(SpringBeanParameterResolver.class::isInstance));
        assertTrue(fluxzero.configuration().parameterResolvers().stream()
                           .anyMatch(UserParameterResolver.class::isInstance));
        assertTrue(fluxzero.configuration().parameterResolvers().stream()
                           .anyMatch(MessageParameterResolver.class::isInstance));
    }

    @Test
    void statefulTypesAreRegisteredWithoutExposingSpringBeans() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ScannedStatefulHandler.class));
        assertRegisteredAsPrototype(ScannedStatefulHandler.class);
    }

    @Test
    void trackSelfTypesAreRegisteredWithoutExposingSpringBeans() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ScannedSelfTrackedPayload.class));
        assertRegisteredAsPrototype(ScannedSelfTrackedPayload.class);
    }

    @Test
    void commandsThatApplyToAMemberAreDiscoveredAndHandled() {
        assertRegisteredAsPrototype(ScannedOwner.class);
        assertRegisteredAsPrototype(AddScannedPart.class);
        assertRegisteredAsPrototype(ChangeScannedPart.class);
        assertNotRegisteredAsPrototype(ScannedPart.class);
        assertNotRegisteredAsPrototype(RemoveScannedPart.class);

        ScannedOwnerId owner = new ScannedOwnerId("scanned-owner");
        assertNull(fluxzero.commandGateway().sendAndWait(new CreateScannedOwner(owner)));
        assertNull(fluxzero.commandGateway().sendAndWait(new AddScannedPart(owner, "part", "added")));
        assertEquals(List.of(new ScannedPart("part", "added")),
                     fluxzero.modelRepository().load(owner, ScannedOwner.class).get().parts());
        assertNull(fluxzero.commandGateway().sendAndWait(new ChangeScannedPart(owner, "part", "changed")));
        assertEquals(List.of(new ScannedPart("part", "changed")),
                     fluxzero.modelRepository().load(owner, ScannedOwner.class).get().parts());
        assertNull(fluxzero.commandGateway().sendAndWait(new RemoveScannedPart(owner, "part")));
        assertEquals(List.of(), fluxzero.modelRepository().load(owner, ScannedOwner.class).get().parts());
    }

    @Test
    void commandsThatApplyToAMemberFindTheScannedOwnerByUntypedId() {
        assertRegisteredAsPrototype(AddScannedItem.class);
        assertNotRegisteredAsPrototype(ScannedItem.class);

        assertNull(fluxzero.commandGateway().sendAndWait(new CreateScannedBasket("scanned-basket")));
        assertNull(fluxzero.commandGateway().sendAndWait(new AddScannedItem("scanned-basket", "item", "added")));
        assertEquals(List.of(new ScannedItem("item", "added")),
                     fluxzero.modelRepository().load("scanned-basket", ScannedBasket.class).get().items());
    }

    /** The scan of the commands comes first, so it finds none of the types that hold the member. */
    @Test
    void theOwnerOfAMemberCanBeFoundByAnotherScan() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("separateScans", Map.of("separateScans", "true")));
            context.register(SeparateScansConfig.class);
            context.refresh();
            var types = context.getBeansOfType(FluxzeroPrototype.class).values().stream()
                    .map(FluxzeroPrototype::getType).toList();
            assertTrue(types.contains(AddScannedItem.class));
            assertFalse(types.contains(AddSharedMember.class), "The aggregate can be the owner too");
        }
    }

    /** During a migration to a Model, such a command can still be meant for the aggregate in another application. */
    @Test
    void commandsThatApplyToAMemberOfAnAggregateAreNotDiscoveredByUntypedId() {
        assertRegisteredAsPrototype(ScannedSuccessor.class);
        assertNotRegisteredAsPrototype(AddSharedMember.class);
    }

    @Test
    void modelHandlersAreDiscoveredAsAsynchronousPrototypes() {
        assertRegisteredAsPrototype(ScannedModel.class);
        assertRegisteredAsPrototype(ScannedModelCommand.class);
        assertRegisteredAsPrototype(SuppressedScannedModelCommand.class);
        assertRegisteredAsPrototype(DynamicScannedModelCommand.class);
        assertThrows(NoSuchBeanDefinitionException.class,
                     () -> beanFactory.getBean(ScannedModelCommand.class));
        assertThrows(NoSuchBeanDefinitionException.class,
                     () -> beanFactory.getBean(SuppressedScannedModelCommand.class));

        assertNull(fluxzero.commandGateway().sendAndWait(
                new ScannedModelCommand("scanned")));
        assertEquals(
                new ScannedModel("scanned", "created"),
                fluxzero.modelRepository()
                        .load("scanned", ScannedModel.class)
                        .get());

        assertNull(fluxzero.commandGateway().sendAndWait(
                new SuppressedScannedModelCommand("suppressed")));
        assertTrue(fluxzero.modelRepository()
                .load("suppressed", ScannedModel.class)
                .isEmpty());

        assertNull(fluxzero.commandGateway().sendAndWait(
                new DynamicScannedModelCommand("dynamic-scanned")));
        assertEquals(
                new ScannedModel("dynamic-scanned", "created"),
                fluxzero.modelRepository()
                        .load("dynamic-scanned", ScannedModel.class)
                        .get());
    }

    @Test
    void commandsReturningSeveralModelsOrGraphsAreDiscovered() {
        assertRegisteredAsPrototype(ScannedModelsCommand.class);
        assertRegisteredAsPrototype(ScannedGraphsCommand.class);
        assertRegisteredAsPrototype(ScannedGraphCommand.class);
        assertRegisteredAsPrototype(ScannedUnsupportedCommand.class);
        assertNotRegisteredAsPrototype(ScannedLegacyListCommand.class);

        fluxzero.commandGateway().sendAndWait(new ScannedModelsCommand("graph-one", "graph-two"));
        fluxzero.commandGateway().sendAndWait(new ScannedGraphsCommand("graph-one"));
        fluxzero.commandGateway().sendAndWait(new ScannedGraphCommand("graph-two"));
        assertTrue(fluxzero.modelRepository().load("graph-one", ScannedModel.class).isEmpty());
        assertTrue(fluxzero.modelRepository().load("graph-two", ScannedModel.class).isEmpty());
        for (Object command : List.of(new ScannedUnsupportedCommand("graph-one"),
                                      new ScannedIterableCommand("graph-one"), new ScannedEntityCommand("graph-one"),
                                      new ScannedTextCommand("graph-one"), new ScannedPrimitiveCommand("graph-one"))) {
            Exception failure = assertThrows(Exception.class, () -> fluxzero.commandGateway().sendAndWait(command));
            assertFalse(failure instanceof io.fluxzero.sdk.publishing.TimeoutException,
                        () -> command + ": " + failure);
        }
    }

    @Test
    void trackSelfInterfaceImplementationsAreRegisteredAndHandled() {
        assertThrows(NoSuchBeanDefinitionException.class,
                     () -> beanFactory.getBean(ScannedSelfTrackedImplementation.class));
        assertRegisteredAsPrototype(ScannedSelfTrackedImplementation.class);
        assertEquals("ScannedSelfTrackedImplementation:test", fluxzero.commandGateway().sendAndWait(
                new ScannedSelfTrackedImplementation("test")));
    }

    @Test
    void socketEndpointsAreRegisteredWithoutExposingSpringBeans() {
        assertThrows(NoSuchBeanDefinitionException.class, () -> beanFactory.getBean(ScannedSocketEndpoint.class));
        assertRegisteredAsPrototype(ScannedSocketEndpoint.class);
    }

    @Test
    void statefulConditionalOnPropertyIsRespected() {
        assertRegisteredAsPrototype(ConditionalStatefulPresent.class);
        assertNotRegisteredAsPrototype(ConditionalStatefulMissing.class);
    }

    @Test
    void trackSelfConditionalOnMissingPropertyIsRespected() {
        assertRegisteredAsPrototype(ConditionalSelfTrackedMissingProperty.class);
        assertNotRegisteredAsPrototype(ConditionalSelfTrackedExistingProperty.class);
    }

    @Test
    void trackSelfInterfaceConditionsAreRespectedByImplementations() {
        assertNotRegisteredAsPrototype(ConditionalSelfTrackedInterfaceImplementation.class);
    }

    @Test
    void socketEndpointConditionalOnPropertyIsRespected() {
        assertRegisteredAsPrototype(ConditionalSocketEndpointPresent.class);
        assertNotRegisteredAsPrototype(ConditionalSocketEndpointMissing.class);
    }

    @Test
    void explicitStatefulIncludeFilterDoesNotInstantiateHandlerBean() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("testProperties", Map.of("explicitStatefulScan", "true")));
            context.register(ExplicitStatefulScanConfig.class);
            assertDoesNotThrow(context::refresh);
            assertThrows(NoSuchBeanDefinitionException.class, () -> context.getBean(ExplicitlyIncludedStatefulHandler.class));
            assertTrue(context.getBeansOfType(FluxzeroPrototype.class).values().stream()
                               .anyMatch(prototype -> prototype.getType().equals(ExplicitlyIncludedStatefulHandler.class)));
        }
    }

    @Test
    void closesFluxzeroAndRemovesHandlersBeforeDestroyingSpringBeans() {
        shutdownOrder.clear();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("lifecycleTest", Map.of("lifecycleTest", "true")));
            context.register(LifecycleConfig.class);
            context.refresh();
        }
        assertEquals(List.of("fluxzero", "registration", "bean"), shutdownOrder);
    }

    private void assertRegisteredAsPrototype(Class<?> type) {
        assertTrue(beanFactory.getBeansOfType(FluxzeroPrototype.class).values().stream()
                           .anyMatch(prototype -> prototype.getType().equals(type)),
                    () -> "Expected " + type.getName() + " to be registered as FluxzeroPrototype");
    }

    private void assertNotRegisteredAsPrototype(Class<?> type) {
        assertTrue(beanFactory.getBeansOfType(FluxzeroPrototype.class).values().stream()
                           .noneMatch(prototype -> prototype.getType().equals(type)),
                    () -> "Expected " + type.getName() + " not to be registered as FluxzeroPrototype");
    }

    @Component
    public static class SomeHandler {
        @HandleCommand
        public Object handleCommand(String command, User user) {
            requireNonNull(user, "User is null");
            return "result";
        }

        @HandleCommand
        void handle(AggregateCommand command, @Autowired UserProvider userProvider) {
            assertNotNull(userProvider, "User provider should have been injected");
            Fluxzero.loadAggregate("whatever", Object.class).assertAndApply(command);
        }
    }

    @Component @LocalHandler
    public static class SomeLocalHandler {
        @HandleQuery
        public User handle(GetUser query) {
            return User.getCurrent();
        }
    }

    @Component
    public static class StringUpcaster {
        @Upcast(type = "java.lang.String", revision = 0)
        @Upcast(type = "java.lang.String", revision = 1)
        public TextNode upcastResult(TextNode node, @NonNull SerializedMessage message) {
            return TextNode.valueOf(switch (node.asText()) {
                case "result" -> "intermediate result";
                case "intermediate result" -> "upcasted result";
                default -> node.asText();
            });
        }
    }

    @Stateful
    public static class ScannedStatefulHandler {
    }

    @TrackSelf
    public static class ScannedSelfTrackedPayload {
    }

    @TrackSelf
    @Consumer(name = "ScannedSelfTrackedInterface")
    public interface ScannedSelfTrackedInterface {
    }

    @Value
    @Component
    @Consumer(name = "ScannedSelfTrackedImplementation")
    public static class ScannedSelfTrackedImplementation implements ScannedSelfTrackedInterface {
        String input;

        @HandleCommand
        String handleSelf() {
            return Tracker.current().orElseThrow().getName() + ":" + input;
        }
    }

    @SocketEndpoint
    public static class ScannedSocketEndpoint {
    }

    @Stateful
    @ConditionalOnProperty("existingProperty")
    public static class ConditionalStatefulPresent {
    }

    @Stateful
    @ConditionalOnProperty("missingProperty")
    public static class ConditionalStatefulMissing {
    }

    @TrackSelf
    @ConditionalOnMissingProperty("missingProperty")
    public static class ConditionalSelfTrackedMissingProperty {
    }

    @TrackSelf
    @ConditionalOnMissingProperty("existingProperty")
    public static class ConditionalSelfTrackedExistingProperty {
    }

    @TrackSelf
    @ConditionalOnProperty("missingProperty")
    public interface ConditionalSelfTrackedInterface {
    }

    @Value
    public static class ConditionalSelfTrackedInterfaceImplementation implements ConditionalSelfTrackedInterface {
        String input;

        @HandleCommand
        String handleSelf() {
            return input;
        }
    }

    @SocketEndpoint
    @ConditionalOnProperty("existingProperty")
    public static class ConditionalSocketEndpointPresent {
    }

    @SocketEndpoint
    @ConditionalOnProperty("missingProperty")
    public static class ConditionalSocketEndpointMissing {
    }

    @Value
    @Stateful
    public static class ExplicitlyIncludedStatefulHandler {
        MissingDependency dependency;
    }

    static class MissingDependency {
    }

    static class TrackerShutdownProbe implements AutoCloseable {
        @Override
        public void close() {
            shutdownOrder.add("bean");
        }
    }

    @Configuration
    @ConditionalOnProperty("lifecycleTest")
    @Import(FluxzeroSpringConfig.class)
    static class LifecycleConfig {
        @Bean
        TrackerShutdownProbe trackerShutdownProbe() {
            return new TrackerShutdownProbe();
        }

        @Bean
        Client client() {
            return mock(Client.class);
        }

        @Bean
        @Primary
        FluxzeroBuilder lifecycleBuilder(TrackerShutdownProbe trackerShutdownProbe) {
            Fluxzero fluxzero = mock(Fluxzero.class);
            when(fluxzero.registerHandlers(anyList())).thenReturn(() -> shutdownOrder.add("registration"));
            doAnswer(invocation -> {
                shutdownOrder.add("fluxzero");
                return null;
            }).when(fluxzero).close();
            FluxzeroBuilder builder = mock(FluxzeroBuilder.class);
            when(builder.build(any(Client.class))).thenReturn(fluxzero);
            return builder;
        }
    }

    @Configuration
    @Import(FluxzeroSpringConfig.class)
    @ComponentScan
    public static class Config {

        @Autowired
        void configure(FluxzeroBuilder builder) {
            builder.makeApplicationInstance(false);
        }

        @Bean
        @ConditionalOnMissingBean(UserProvider.class)
        public UserProvider userProvider() {
            return mockUserProvider;
        }

        @Bean
        FluxzeroCustomizer firstCustomizer() {
            return builder -> builder.replacePropertySource(existing -> new SimplePropertySource(
                    Map.of("foo", "firstCustomizerVale", "bar", "firstCustomizerValue")).andThen(existing));
        }

        @Bean
        FluxzeroCustomizer secondCustomizer() {
            return builder -> builder.replacePropertySource(existing -> new SimplePropertySource(
                    Map.of("foo", "secondCustomizerValue")).andThen(existing));
        }
    }

    @Configuration
    @ConditionalOnProperty("explicitStatefulScan")
    @Import(FluxzeroSpringConfig.class)
    @ComponentScan(basePackageClasses = FluxzeroSpringConfigTest.class,
                   useDefaultFilters = false,
                   includeFilters = @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = Stateful.class))
    static class ExplicitStatefulScanConfig {
        @Autowired
        void configure(FluxzeroBuilder builder) {
            builder.makeApplicationInstance(false);
        }

        @Bean
        @ConditionalOnMissingBean(UserProvider.class)
        public UserProvider userProvider() {
            return mockUserProvider;
        }
    }

    @Configuration
    @ConditionalOnProperty("separateScans")
    @Import(FluxzeroSpringConfig.class)
    @ComponentScan(resourcePattern = "FluxzeroSpringConfigTest$Add*.class")
    @ComponentScan(resourcePattern = "FluxzeroSpringConfigTest$Scanned*.class")
    static class SeparateScansConfig {
        @Autowired
        void configure(FluxzeroBuilder builder) {
            builder.makeApplicationInstance(false);
        }

        @Bean
        @ConditionalOnMissingBean(UserProvider.class)
        public UserProvider userProvider() {
            return mockUserProvider;
        }
    }

    @Component
    @ConditionalOnMissingBean
    private static class CustomCache implements Cache {
        @Delegate
        private final Cache delegate = new DefaultCache();

        @Override
        public Cache rebuild() {
            return new CustomCache();
        }
    }

    @Value
    static class GetUser {
    }

    @io.fluxzero.sdk.modeling.Aggregate
    record CommandAggregate() {}

    @Value
    static class AggregateCommand {
        @Apply
        Object apply(User user) {
            if (user == null) {
                throw new IllegalCommandException("User is null");
            }
            return new CommandAggregate();
        }
    }

    @Model(searchable = false)
    record ScannedModel(
            @EntityId String id,
            String value) {
    }

    @Component
    record ScannedModelCommand(String id) {
        @Apply
        ScannedModel apply() {
            return new ScannedModel(id, "created");
        }
    }

    record ScannedModelsCommand(String first, String second) {
        @Apply
        List<ScannedModel> apply() {
            return List.of(new ScannedModel(first, "created"), new ScannedModel(second, "created"));
        }
    }

    record ScannedGraphsCommand(String id) {
        @Apply
        List<Graph<ScannedModel>> apply(Graph<ScannedModel> model) {
            return List.of(model.delete());
        }
    }

    record ScannedGraphCommand(String id) {
        @Apply
        Graph<ScannedModel> apply(Graph<ScannedModel> model) {
            return model.delete();
        }
    }

    record ScannedUnsupportedCommand(String id) {
        @Apply
        Optional<ScannedModel> apply(ScannedModel model) {
            return Optional.empty();
        }
    }

    record ScannedIterableCommand(String id) {
        @Apply
        Iterable<Graph<ScannedModel>> apply(Graph<ScannedModel> model) {
            return List.of(model.delete());
        }
    }

    record ScannedEntityCommand(String id) {
        @Apply
        Entity<ScannedModel> apply(Entity<ScannedModel> model) {
            return model;
        }
    }

    record ScannedTextCommand(String id) {
        @Apply
        String apply(Graph<ScannedModel> model) {
            return "text";
        }
    }

    record ScannedPrimitiveCommand(String id) {
        @Apply
        boolean apply(Graph<ScannedModel> model) {
            return true;
        }
    }

    record ScannedLegacyListCommand(String id) {
        @Apply
        List<String> apply(List<String> current) {
            return current;
        }
    }

    static class ScannedOwnerId extends io.fluxzero.sdk.modeling.Id<ScannedOwner> {
        ScannedOwnerId(String id) {
            super(id);
        }
    }

    @Model(searchable = false)
    record ScannedOwner(@EntityId ScannedOwnerId ownerId,
                        @io.fluxzero.sdk.modeling.Member List<ScannedPart> parts) {
    }

    record ScannedPart(@EntityId String partId, String value) {
        @Apply
        ScannedPart apply(RemoveScannedPart command) {
            return null;
        }
    }

    record CreateScannedOwner(ScannedOwnerId ownerId) {
        @Apply
        ScannedOwner apply() {
            return new ScannedOwner(ownerId, List.of());
        }
    }

    record AddScannedPart(ScannedOwnerId ownerId, String partId, String value) {
        @Apply
        ScannedPart apply() {
            return new ScannedPart(partId, value);
        }
    }

    record ChangeScannedPart(ScannedOwnerId ownerId, String partId, String value) {
        @Apply
        ScannedPart apply(ScannedPart part) {
            return new ScannedPart(partId, value);
        }
    }

    record RemoveScannedPart(ScannedOwnerId ownerId, String partId) {
    }

    @Model(searchable = false)
    record ScannedBasket(@EntityId String basketId, @io.fluxzero.sdk.modeling.Member List<ScannedItem> items) {
    }

    record SharedMember(@EntityId String memberId) {
    }

    @Aggregate
    record ScannedPredecessor(@EntityId String projectId,
                              @io.fluxzero.sdk.modeling.Member List<SharedMember> members) {
    }

    @Model(searchable = false)
    record ScannedSuccessor(@EntityId String projectId,
                            @io.fluxzero.sdk.modeling.Member List<SharedMember> members) {
    }

    record AddSharedMember(String projectId, String memberId) {
        @Apply
        SharedMember apply() {
            return new SharedMember(memberId);
        }
    }

    record ScannedItem(@EntityId String itemId, String value) {
    }

    record CreateScannedBasket(String basketId) {
        @Apply
        ScannedBasket apply() {
            return new ScannedBasket(basketId, List.of());
        }
    }

    record AddScannedItem(String basketId, String itemId, String value) {
        @Apply
        ScannedItem apply() {
            return new ScannedItem(itemId, value);
        }
    }

    @Component
    record SuppressedScannedModelCommand(String id) {
        @InterceptApply
        ScannedModelCommand suppress() {
            return null;
        }
    }

    @Component
    record DynamicScannedModelCommand(String id) {
        @InterceptApply
        List<?> expand() {
            return List.of(new ScannedModelCommand(id));
        }
    }

    @Value
    @ConditionalOnProperty("missingProperty")
    @Component
    public static class ConditionalPropertyMissing {
    }

    @Value
    @ConditionalOnMissingProperty("missingProperty")
    @Component
    public static class ConditionalOnMissingProperty_PropertyMissing {
    }

    @Value
    @ConditionalOnMissingProperty("existingProperty")
    @Component
    public static class ConditionalOnMissingProperty_PropertyPresent {
    }

    @Value
    @ConditionalOnProperty("emptyProperty")
    @Component
    public static class ConditionalPropertyEmpty {
    }

    @Value
    @ConditionalOnProperty("existingProperty")
    @Component
    public static class ConditionalPropertyPresent {
    }

    @Value
    @ConditionalOnBean(ConditionalPropertyPresent.class)
    @Component
    public static class ConditionalBeanPresent {
    }

    @Value
    @ConditionalOnBean(ConditionalPropertyMissing.class)
    @Component
    public static class ConditionalBeanMissing {
    }

}
