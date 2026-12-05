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

package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.common.Registration;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.casting.CastInspector;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.persisting.keyvalue.KeyValueStore;
import io.fluxzero.sdk.persisting.repository.AggregateRepository;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.publishing.CommandGateway;
import io.fluxzero.sdk.publishing.ErrorGateway;
import io.fluxzero.sdk.publishing.EventGateway;
import io.fluxzero.sdk.publishing.MetricsGateway;
import io.fluxzero.sdk.publishing.QueryGateway;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.scheduling.MessageScheduler;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.web.WebResponseMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;

/**
 * Spring configuration class for automatically wiring and initializing common Fluxzero components in a Spring
 * application context.
 * <p>
 * This configuration simplifies the integration of Fluxzero by:
 * <ul>
 *     <li>Registering {@code @Handle...} annotated beans as handlers after the context is refreshed</li>
 *     <li>Auto-detecting and registering upcasters and downcasters with the {@link Serializer}</li>
 *     <li>Providing default implementations for core interfaces like {@link CommandGateway}, {@link Serializer}, and {@link MessageScheduler}</li>
 * </ul>
 * <p>
 * Note that Fluxzero does not require Spring, and this class is entirely optional.
 * It exists purely to reduce boilerplate in Spring-based applications.
 *
 * <p>The simplest way to enable this configuration in a Spring Boot application, is by annotating your main application
 * class with:
 * <pre>{@code
 * @SpringBootApplication
 * @Import(FluxzeroSpringConfig.class)
 * }</pre>
 *
 * @see Fluxzero
 * @see FluxzeroBuilder
 */
@Configuration
@Slf4j
public class FluxzeroSpringConfig implements BeanPostProcessor, DisposableBean {

    /**
     * Registers the {@link TrackSelfPostProcessor}, which supports payload classes that track and handle their own
     * type within the application's component-scan scope.
     *
     * @see io.fluxzero.sdk.tracking.TrackSelf
     */
    @Bean
    public static TrackSelfPostProcessor trackSelfPostProcessor() {
        return new TrackSelfPostProcessor();
    }

    /**
     * Registers the {@link ModelHandlerPostProcessor}, which discovers independent models and their self-applying
     * command types within the application's component-scan scope.
     */
    @Bean
    public static ModelHandlerPostProcessor modelHandlerPostProcessor() {
        return new ModelHandlerPostProcessor();
    }

    /**
     * Registers the {@link StatefulPostProcessor}, enabling discovery of stateful handler types within the
     * application's component-scan scope.
     *
     * @see io.fluxzero.sdk.tracking.handling.Stateful
     */
    @Bean
    public static StatefulPostProcessor statefulPostProcessor() {
        return new StatefulPostProcessor();
    }

    /**
     * Registers the {@link SocketEndpointPostProcessor}, used for WebSocket endpoint types within the application's
     * component-scan scope.
     *
     * @see io.fluxzero.sdk.web.SocketEndpoint
     */
    @Bean
    public static SocketEndpointPostProcessor socketEndpointPostProcessor() {
        return new SocketEndpointPostProcessor();
    }

    private final ApplicationContext context;
    private final Set<Object> springBeans = new CopyOnWriteArraySet<>();
    private final AtomicReference<Registration> handlerRegistration = new AtomicReference<>();
    private final AtomicReference<Fluxzero> managedFluxzero = new AtomicReference<>();

    /**
     * Stores a reference to the Spring context and prepares for handler detection.
     */
    @Autowired
    protected FluxzeroSpringConfig(ApplicationContext context) {
        this.context = context;
    }

    /**
     * Captures beans post-initialization to inspect later for handler registration. Prototype beans are handled
     * specially.
     */
    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (ifClass(bean) == null) {
            springBeans.add(bean);
        }
        return bean;
    }

    /**
     * Registers all discovered Spring beans as Fluxzero handlers once the application context is refreshed. Also
     * installs a default uncaught exception handler and starts the application context if needed.
     */
    @EventListener
    public void handle(ContextRefreshedEvent event) {
        Fluxzero fluxzero = context.getBean(Fluxzero.class);
        Optional<SpringHandlerRegistry> handlerRegistry = getBean(SpringHandlerRegistry.class);
        if (handlerRegistry.isPresent() && managedFluxzero.get() instanceof DefaultFluxzero defaultFluxzero
            && defaultFluxzero.shutdownCoordinator() != null) {
            throw new IllegalStateException("A custom SpringHandlerRegistry does not expose bounded shutdown completion");
        }
        List<Object> potentialHandlers = springBeans.stream()
                .map(bean -> bean instanceof FluxzeroPrototype prototype ? prototype.getType() : bean).toList();
        handlerRegistration.updateAndGet(r -> r == null ?
                handlerRegistry.map(hr -> hr.registerHandlers(potentialHandlers))
                        .orElseGet(() -> fluxzero.registerHandlers(potentialHandlers)) : r);
        if (Thread.getDefaultUncaughtExceptionHandler() == null) {
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> log.error("Uncaught exception", e));
        }
        if (event.getApplicationContext() instanceof GenericApplicationContext) {
            ((GenericApplicationContext) event.getApplicationContext()).start();
        }
    }

    /**
     * Stops handler tracking as soon as the owning application context starts closing, while Fluxzero and the
     * Spring-managed handlers are still available.
     */
    @Bean
    ApplicationListener<ContextClosedEvent> fluxzeroShutdownListener() {
        return new ApplicationListener<>() {
            @Override
            public void onApplicationEvent(ContextClosedEvent event) {
                handle(event);
            }

            @Override
            public boolean supportsAsyncExecution() {
                // Both drain and ordinary handler teardown must precede bean destruction on the closing thread.
                return !(managedFluxzero.get() instanceof DefaultFluxzero);
            }
        };
    }

    public void handle(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) {
            if (managedFluxzero.get() instanceof DefaultFluxzero defaultFluxzero) {
                if (defaultFluxzero.shutdownCoordinator() != null) {
                    defaultFluxzero.prepareShutdown().toCompletableFuture().join();
                } else {
                    var registration = handlerRegistration.getAndSet(null);
                    defaultFluxzero.prepareHandlerTeardown(registration == null ? Registration.noOp() : registration);
                }
            } else {
                cancelHandlerRegistration();
            }
        }
    }

    /**
     * Optionally provides a default {@link Serializer} implementation based on Jackson, automatically detecting and
     * registering upcasters and downcasters from Spring-managed beans.
     * <p>
     * This method is only invoked if no other {@link Serializer} bean is defined.
     * <p>
     * If a custom serializer is provided by the application, upcasters and downcasters must be registered explicitly.
     *
     * @return a {@link Serializer} configured with discovered casting logic
     */
    @Bean
    @ConditionalOnMissingBean
    public Serializer serializer() {
        List<Object> upcasters = new ArrayList<>();
        for (String beanName : context.getBeanDefinitionNames()) {
            Optional.ofNullable(context.getType(beanName)).filter(CastInspector::hasCasterMethods)
                    .ifPresent(t -> upcasters.add(context.getAutowireCapableBeanFactory().getBean(beanName)));
        }
        return new JacksonSerializer(upcasters);
    }

    /**
     * Provides a default {@link FluxzeroBuilder}, configured using Spring-provided components such as
     * {@link UserProvider}, {@link Cache}, and {@link WebResponseMapper}. Automatically uses application properties via
     * {@link SpringPropertySource}.
     */
    @Bean
    @ConditionalOnMissingBean
    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    public FluxzeroBuilder fluxzeroBuilder(
            Serializer serializer, Optional<UserProvider> userProvider, Optional<Cache> cache,
            Optional<WebResponseMapper> webResponseMapper, Environment environment) {
        FluxzeroBuilder builder = DefaultFluxzero.builder().disableShutdownHook()
                .replaceSerializer(serializer).replaceSnapshotSerializer(serializer).makeApplicationInstance(true);
        userProvider.ifPresent(builder::registerUserProvider);
        cache.ifPresent(builder::replaceCache);
        webResponseMapper.ifPresent(builder::replaceWebResponseMapper);
        builder.addPropertySource(new SpringPropertySource(environment));
        builder.addParameterResolver(new SpringBeanParameterResolver(context));
        return builder;
    }

    /**
     * Constructs the {@link Fluxzero} instance if no Fluxzero bean exists, preferring a user-provided
     * {@link Client} or falling back to either a {@link WebSocketClient} or {@link LocalClient} depending on presence
     * of configuration properties.
     */
    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean
    public Fluxzero fluxzero(FluxzeroBuilder builder, List<FluxzeroCustomizer> customizers) {
        return getBean(Fluxzero.class).orElseGet(() -> {
            Client client = getBean(Client.class).orElseGet(() -> getBean(WebSocketClient.ClientConfig.class)
                    .<Client>map(WebSocketClient::newInstance)
                    .orElseGet(() -> {
                        PropertySource propertySource = builder.propertySource();
                        if (Stream.of("fluxzero.base-url", "FLUXZERO_BASE_URL", "flux.base-url", "FLUX_BASE_URL")
                                        .anyMatch(name -> propertySource.get(name) != null) &&
                                Stream.of("fluxzero.application.name", "FLUXZERO_APPLICATION_NAME",
                                        "flux.application.name", "FLUX_APPLICATION_NAME")
                                        .anyMatch(name -> propertySource.get(name) != null)) {
                            var config = WebSocketClient.ClientConfig.fromProperties(propertySource);
                            log.info("Using connected Fluxzero client (application name: {}, service url: {})",
                                     config.getName(), config.getRuntimeBaseUrl());
                            return WebSocketClient.newInstance(config);
                        }
                        log.info("Using in-memory Fluxzero client");
                        return LocalClient.newInstance();
                    }));

            FluxzeroCustomizer customizer = customizers.stream()
                    .reduce((first, second) -> b -> second.customize(first.customize(b)))
                    .orElse(b -> b);

            // The Spring context owns this instance, including builders supplied or replaced by the application.
            Fluxzero result = customizer.customize(builder).disableShutdownHook().build(client);
            managedFluxzero.set(result);
            return result;
        });
    }

    /**
     * Stops Spring-managed handlers before closing the Fluxzero instance created by this configuration. The
     * configuration is a {@link BeanPostProcessor} and is therefore instantiated before regular application beans;
     * Spring destroys it after those beans. This keeps Fluxzero available while their destruction callbacks run.
     */
    @Override
    public void destroy() {
        try {
            cancelHandlerRegistration();
        } finally {
            Optional.ofNullable(managedFluxzero.getAndSet(null)).ifPresent(Fluxzero::close);
        }
    }

    private void cancelHandlerRegistration() {
        Optional.ofNullable(handlerRegistration.getAndSet(null)).ifPresent(Registration::cancel);
    }

    /**
     * Exposes this Fluxzero instance's aggregate repository as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public AggregateRepository aggregateRepository(Fluxzero fluxzero) {
        return fluxzero.aggregateRepository();
    }

    /**
     * Exposes this Fluxzero instance's message scheduler as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public MessageScheduler scheduler(Fluxzero fluxzero) {
        return fluxzero.messageScheduler();
    }

    /**
     * Exposes this Fluxzero instance's command gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public CommandGateway commandGateway(Fluxzero fluxzero) {
        return fluxzero.commandGateway();
    }

    /**
     * Exposes this Fluxzero instance's event gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public EventGateway eventGateway(Fluxzero fluxzero) {
        return fluxzero.eventGateway();
    }

    /**
     * Exposes this Fluxzero instance's query gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public QueryGateway queryGateway(Fluxzero fluxzero) {
        return fluxzero.queryGateway();
    }

    /**
     * Exposes this Fluxzero instance's error gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public ErrorGateway errorGateway(Fluxzero fluxzero) {
        return fluxzero.errorGateway();
    }

    /**
     * Exposes this Fluxzero instance's metrics gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public MetricsGateway metricsGateway(Fluxzero fluxzero) {
        return fluxzero.metricsGateway();
    }

    /**
     * Exposes this Fluxzero instance's result gateway as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public ResultGateway resultGateway(Fluxzero fluxzero) {
        return fluxzero.resultGateway();
    }

    /**
     * Exposes this Fluxzero instance's key-value store as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public KeyValueStore keyValueStore(Fluxzero fluxzero) {
        return fluxzero.keyValueStore();
    }

    /**
     * Exposes this Fluxzero instance's document store as a Spring bean when no overriding bean exists.
     */
    @Bean
    @ConditionalOnMissingBean
    public DocumentStore documentStore(Fluxzero fluxzero) {
        return fluxzero.documentStore();
    }

    protected <T> Optional<T> getBean(Class<T> type) {
        return context.getBeansOfType(type).values().stream().findFirst();
    }
}
