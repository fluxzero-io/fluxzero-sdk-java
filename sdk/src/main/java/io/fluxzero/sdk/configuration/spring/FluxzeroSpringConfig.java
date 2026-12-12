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

import io.fluxzero.common.MessageType;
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
import io.fluxzero.sdk.tracking.Tracking;
import io.fluxzero.sdk.tracking.TrackingException;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.newWorkerPool;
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
     * Registers the post-processor that discovers {@link io.fluxzero.sdk.scheduling.Periodic} payload classes that
     * handle their own schedules.
     *
     * @see PeriodicPostProcessor
     */
    @Bean
    public static PeriodicPostProcessor periodicPostProcessor() {
        return new PeriodicPostProcessor();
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
        List<Object> potentialHandlers = PeriodicPostProcessor.withSelfHandlingPeriodicTypes(
                springBeans.stream().filter(bean -> !(bean instanceof PeriodicPostProcessor.SelfHandlingPeriodicType))
                        .map(bean -> bean instanceof FluxzeroPrototype prototype ? prototype.getType() : bean).toList(),
                springBeans, fluxzero.propertySource());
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
     * Shuts Fluxzero down as soon as the owning application context starts closing, before Spring destroys any
     * bean.
     * <p>
     * For the Fluxzero instance created by this configuration, shutdown proceeds in this order:
     * <ol>
     *   <li>Tracking is closed. That stops message intake and waits, within the existing bounded grace periods
     *   of {@link Tracking#close()}, for accepted work to finish. Local handlers and the beans they depend on are
     *   still available, so follow-up requests of that work are handled as usual. This also stops handlers that
     *   the application registered on this instance itself, for example with
     *   {@link Fluxzero#registerHandlers(Object...)}.</li>
     *   <li>The instance is closed with {@link Fluxzero#close()}: tasks registered with
     *   {@link Fluxzero#beforeShutdown(Runnable)} run first and can still publish and reach local handlers, after
     *   which the gateways and the {@link Client} are closed.</li>
     *   <li>The Spring-managed handlers are removed.</li>
     * </ol>
     * Only afterwards Spring stops its lifecycle components, such as scheduled tasks and an embedded web server,
     * and destroys the beans. From then on the instance rejects requests and dispatched messages instead of
     * sending them to Fluxzero Runtime: work that outlived the grace periods fails explicitly, and so does a bean
     * that publishes from a destruction callback. Register cleanup that needs Fluxzero with
     * {@link Fluxzero#beforeShutdown(Runnable)} instead of in a destruction callback.
     * <p>
     * An externally provided Fluxzero instance is owned by the application: only the handler registration is
     * cancelled, and the owner decides when tracking and the instance close.
     */
    public void handle(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) {
            shutDown();
        }
    }

    /**
     * Delivers the context-closed event to {@link #handle(ContextClosedEvent)} on the thread that closes the
     * context. Fluxzero must be shut down before Spring starts destroying beans, so this listener opts out of
     * asynchronous delivery by an application event multicaster that has a task executor.
     */
    @Bean
    ApplicationListener<ContextClosedEvent> fluxzeroContextClosedListener() {
        return new ApplicationListener<>() {
            @Override
            public void onApplicationEvent(ContextClosedEvent event) {
                handle(event);
            }

            @Override
            public boolean supportsAsyncExecution() {
                return false;
            }
        };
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
     * <p>
     * The Spring context owns the lifecycle of this instance: it is closed when the context starts closing, before
     * Spring destroys any bean; see {@link #handle(ContextClosedEvent)}. The instance
     * therefore never registers its own JVM shutdown hook, also when the application supplies the
     * {@link FluxzeroBuilder} or a {@link FluxzeroCustomizer} replaces it. A separate hook would close Fluxzero
     * concurrently with the context when the JVM exits. Applications that do not use Spring Boot are responsible
     * for closing the context on JVM exit, for example with {@code registerShutdownHook()}.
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

            FluxzeroBuilder customized = customizer.customize(builder);
            // The Spring context owns this instance, whichever builder the application supplied.
            customized.disableShutdownHook();
            Fluxzero result = customized.build(client);
            managedFluxzero.set(result);
            return result;
        });
    }

    /**
     * Shuts Fluxzero down if the context-closed event did not already do so, for example when bean creation
     * failed before the context was refreshed.
     */
    @Override
    public void destroy() {
        shutDown();
    }

    private void shutDown() {
        Registration registration = handlerRegistration.getAndSet(null);
        Fluxzero fluxzero = managedFluxzero.getAndSet(null);
        try {
            if (fluxzero != null) {
                try {
                    closeTracking(fluxzero);
                } finally {
                    fluxzero.close();
                }
            }
        } finally {
            if (registration != null) {
                registration.cancel();
            }
        }
    }

    /**
     * Closes tracking of all message types concurrently on the same kind of worker pool as a regular Fluxzero
     * shutdown, so the grace periods of the message types overlap instead of adding up.
     */
    private static void closeTracking(Fluxzero fluxzero) {
        List<Callable<Void>> tasks = new ArrayList<>();
        for (MessageType messageType : MessageType.values()) {
            Tracking tracking;
            try {
                tracking = fluxzero.tracking(messageType);
            } catch (TrackingException e) {
                continue; // This Fluxzero instance does not track the message type.
            }
            if (tracking != null) {
                tasks.add(() -> {
                    try {
                        tracking.close();
                    } catch (Throwable e) {
                        log.error("Failed to close {} tracking before closing Fluxzero", messageType, e);
                    }
                    return null;
                });
            }
        }
        if (tasks.isEmpty()) {
            return;
        }
        ExecutorService shutdownPool = newWorkerPool("fluxzero-shutdown-pool", tasks.size());
        try {
            shutdownPool.invokeAll(tasks);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            shutdownPool.shutdownNow();
        }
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
