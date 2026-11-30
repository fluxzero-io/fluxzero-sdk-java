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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.IdentityProvider;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.modeling.ModelConflictResolver;
import io.fluxzero.sdk.persisting.search.DocumentSerializer;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.ErrorGateway;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandlerDecorator;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.tracking.handling.validation.Validator;
import io.fluxzero.sdk.tracking.metrics.host.HostMetricsConfiguration;
import io.fluxzero.sdk.web.LocalServerConfig;
import io.fluxzero.sdk.web.WebResponseMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Builder interface for constructing a {@link Fluxzero} instance.
 * <p>
 * This interface exposes advanced configuration hooks for customizing message handling, dispatch behavior,
 * serialization, user resolution, correlation tracking, and many other aspects of a Fluxzero client. It is primarily
 * used via {@link io.fluxzero.sdk.configuration.DefaultFluxzero} but can be extended or wrapped for deeper
 * integrations.
 */
public interface FluxzeroBuilder extends FluxzeroConfiguration {

    /**
     * Property containing comma-, semicolon-, or newline-separated type aliases in {@code source=target} form.
     * Package aliases use a trailing {@code .*} on both sides.
     * The conventional environment-variable name is {@code FLUXZERO_SERIALIZATION_TYPE_ALIASES}.
     */
    String TYPE_ALIASES_PROPERTY = "fluxzero.serialization.typeAliases";

    /**
     * Update the default consumer configuration for the specified message type.
     * <p>
     * When unconfigured handlers use {@link ConsumerConfiguration#PER_HANDLER_CONSUMER_MODE} or
     * {@link ConsumerConfiguration#PER_PACKAGE_CONSUMER_MODE}, this configuration is used as the template for the
     * generated consumers.
     */
    FluxzeroBuilder configureDefaultConsumer(MessageType messageType,
                                             UnaryOperator<ConsumerConfiguration> updateFunction);

    /**
     * Configures the app-wide default handler execution mode for consumers whose own mode and message-type default
     * consumer mode are both {@link ConsumerHandlingMode#DEFAULT}.
     * <p>
     * Message-type defaults configured through {@link #configureDefaultConsumerHandlingMode(ConsumerHandlingMode,
     * MessageType...)} or {@link #configureDefaultConsumer(MessageType, UnaryOperator)} take precedence over this
     * app-wide default.
     */
    default FluxzeroBuilder configureDefaultConsumerHandlingMode(ConsumerHandlingMode handlingMode) {
        return configureDefaultConsumerHandlingMode(handlingMode, new MessageType[0]);
    }

    /**
     * Configures the default handler execution mode for specific message types, or the whole app when no message types
     * are supplied.
     * <p>
     * Explicit {@link io.fluxzero.sdk.tracking.Consumer @Consumer} and custom {@link ConsumerConfiguration} handling
     * modes still take precedence over these defaults.
     */
    default FluxzeroBuilder configureDefaultConsumerHandlingMode(
            ConsumerHandlingMode handlingMode, MessageType... messageTypes) {
        for (MessageType messageType : messageTypes == null || messageTypes.length == 0
                ? MessageType.values() : messageTypes) {
            configureDefaultConsumer(
                    messageType, c -> c.toBuilder().handlingMode(handlingMode).build());
        }
        return this;
    }

    /**
     * Adds a specific consumer configuration for one or more message types.
     */
    FluxzeroBuilder addConsumerConfiguration(ConsumerConfiguration consumerConfiguration,
                                             MessageType... messageTypes);

    /**
     * Registers a {@link BatchInterceptor} that applies to the given message types.
     * <p>
     * You can use {@link io.fluxzero.sdk.common.Order @Order} on the interceptor class to influence
     * ordering. Lower values have higher priority. Interceptors with a negative order value run before Fluxzero's
     * built-in batch interceptors, while zero, positive, or missing values run after them. Interceptors registered via
     * Java's {@link java.util.ServiceLoader} are also picked up automatically and participate in the same ordering.
     */
    FluxzeroBuilder addBatchInterceptor(BatchInterceptor interceptor, MessageType... forTypes);

    /**
     * Adds a {@link DispatchInterceptor} that modifies or monitors message dispatch.
     * <p>
     * You can use {@link io.fluxzero.sdk.common.Order @Order} on the interceptor class to influence
     * ordering. Lower values have higher priority. Interceptors with a negative order value run in the high-priority
     * slot, while zero, positive, or missing values run in the regular slot. Interceptors registered via Java's
     * {@link java.util.ServiceLoader} are also picked up automatically and participate in the same ordering.
     */
    FluxzeroBuilder addDispatchInterceptor(DispatchInterceptor interceptor, MessageType... forTypes);

    /**
     * Adds a {@link HandlerInterceptor} for given message types.
     * <p>
     * You can use {@link io.fluxzero.sdk.common.Order @Order} on the interceptor class to influence
     * ordering. Lower values have higher priority. Interceptors with a negative order value run in the high-priority
     * slot, while zero, positive, or missing values run in the regular slot. Interceptors registered via Java's
     * {@link java.util.ServiceLoader} are also picked up automatically and participate in the same ordering.
     */
    default FluxzeroBuilder addHandlerInterceptor(HandlerInterceptor interceptor, MessageType... forTypes) {
        return addHandlerDecorator(interceptor, forTypes);
    }

    /**
     * Adds a {@link HandlerDecorator} for the given message types.
     * <p>
     * You can use {@link io.fluxzero.sdk.common.Order @Order} on the decorator class to influence
     * ordering. Lower values have higher priority. Decorators with a negative order value run in the high-priority
     * slot, while zero, positive, or missing values run in the regular slot. Decorators registered via Java's
     * {@link java.util.ServiceLoader} are not discovered automatically; automatic service loading applies to
     * interceptor interfaces.
     */
    FluxzeroBuilder addHandlerDecorator(HandlerDecorator decorator, MessageType... forTypes);

    /**
     * Replaces the default routing interceptor used for message dispatch.
     */
    FluxzeroBuilder replaceMessageRoutingInterceptor(DispatchInterceptor messageRoutingInterceptor);

    /**
     * Replaces the default cache implementation.
     */
    FluxzeroBuilder replaceCache(Cache cache);

    /**
     * Configures a dedicated cache for a specific aggregate type.
     */
    FluxzeroBuilder withAggregateCache(Class<?> aggregateType, Cache cache);

    /**
     * Configures the cache used by independently stored models.
     * <p>
     * This overrides the shared cache for model state only; aggregate and relationship caches are unaffected.
     * Model entries are isolated by repository family and namespace, even when the supplied cache is shared between
     * applications. A shared delegate must still support its applications' existing cache shutdown lifecycle.
     */
    default FluxzeroBuilder withModelCache(Cache cache) {
        throw new UnsupportedOperationException(
                "Independent model caching is not supported by this builder");
    }

    /**
     * Replaces the internal relationships cache with a new implementation.
     */
    FluxzeroBuilder replaceRelationshipsCache(UnaryOperator<Cache> replaceFunction);

    /**
     * Configures the optional policy used when an independent-model commit was evaluated against an older model state.
     * <p>
     * {@link ModelConflictPolicy#ACCEPT} preserves the original event and internally rebases stale apply state
     * without rerunning assertions or interceptors. Scoped
     * {@link io.fluxzero.sdk.modeling.Model @Model} and {@link io.fluxzero.sdk.persisting.eventsourcing.Apply @Apply}
     * settings may override this policy. Rejecting policies roll back the complete runtime action before invoking
     * {@code resolver}. A resolver-requested retry performs a fresh pinned model load and is bounded by
     * {@code maxRetries}. If this method is not called, properties {@code fluxzero.model.conflictPolicy} and
     * {@code fluxzero.model.maxConflictRetries} are consulted. The policy defaults to {@code RETRY} with three retries,
     * for both updates and creations, independently of the defaults version. Factory compatibility still rejects an
     * occupied target after retry; nullable existing-Model applies are a separate upsert choice. The conventional
     * environment variables are {@code FLUXZERO_MODEL_CONFLICT_POLICY} and {@code FLUXZERO_MODEL_MAX_CONFLICT_RETRIES}.
     *
     * @param policy conflict policy sent with model commits
     * @param resolver client-side decision after a rolled-back conflict
     * @param maxRetries maximum number of complete action reevaluations
     * @return this builder
     */
    default FluxzeroBuilder configureModelConflictHandling(
            ModelConflictPolicy policy, ModelConflictResolver resolver, int maxRetries) {
        throw new UnsupportedOperationException(
                "Independent model conflict handling is not supported by this builder");
    }

    /**
     * Configures whether model applies are exposed as automatic command handlers by default.
     * Scoped {@code @Model} and {@code @Apply} settings take precedence. If this method is not called,
     * {@code fluxzero.model.automaticHandling} is consulted before falling back to {@link AutomaticModelHandling#ENABLED}.
     */
    default FluxzeroBuilder configureAutomaticModelHandling(
            AutomaticModelHandling handling) {
        throw new UnsupportedOperationException(
                "Automatic model handling configuration is not supported by this builder");
    }

    /**
     * Configures the application default for materialized graph-projection result completion.
     * Properties fall back through {@code fluxzero.model.graphProjectionCompletion}, then
     * {@link GraphProjectionCompletion#ASYNC}.
     */
    default FluxzeroBuilder configureGraphProjectionCompletion(
            GraphProjectionCompletion completion) {
        throw new UnsupportedOperationException(
                "Graph projection completion configuration is not supported by this builder");
    }

    /**
     * Forwards incoming {@link io.fluxzero.common.MessageType#WEBREQUEST} messages to a locally running HTTP server on
     * the specified port.
     * <p>
     * This allows applications to handle web requests using their own HTTP server rather than Fluxzero’s message-based
     * {@code @HandleWeb} infrastructure.
     * <p>
     * <strong>Note:</strong> This feature pushes requests to the local server and bypasses Fluxzero's pull-based
     * dispatch model. Its use is discouraged unless integration with an existing HTTP stack is required.
     *
     * @param port the port on which the local HTTP server is listening
     * @return this builder instance
     * @see #forwardWebRequestsToLocalServer(LocalServerConfig, UnaryOperator)
     * @see io.fluxzero.sdk.web.ForwardingWebConsumer
     */
    default FluxzeroBuilder forwardWebRequestsToLocalServer(int port) {
        return forwardWebRequestsToLocalServer(LocalServerConfig.builder().port(port).build(),
                                               UnaryOperator.identity());
    }

    /**
     * Configures forwarding of {@link io.fluxzero.common.MessageType#WEBREQUEST} messages to a local HTTP server using
     * the specified {@link LocalServerConfig} and custom consumer configuration.
     * <p>
     * This mechanism is useful for advanced integration scenarios but bypasses Fluxzero's pull-based message tracking.
     * Prefer native {@code @HandleWeb} handlers when possible.
     *
     * @param localServerConfig    configuration for the local server (e.g., port, error behavior)
     * @param consumerConfigurator function to customize the underlying
     *                             {@link io.fluxzero.sdk.tracking.ConsumerConfiguration}
     * @return this builder instance
     * @see io.fluxzero.sdk.web.ForwardingWebConsumer
     */
    FluxzeroBuilder forwardWebRequestsToLocalServer(LocalServerConfig localServerConfig,
                                                    UnaryOperator<ConsumerConfiguration> consumerConfigurator);

    /**
     * Replaces the default response mapper used for generic result mapping.
     */
    FluxzeroBuilder replaceDefaultResponseMapper(ResponseMapper responseMapper);

    /**
     * Replaces the {@link WebResponseMapper} used for handling web responses.
     */
    FluxzeroBuilder replaceWebResponseMapper(WebResponseMapper webResponseMapper);

    /**
     * Replaces the default {@link TaskScheduler} implementation.
     * Configure a replacement before building or requesting the default scheduler to avoid creating unused resources.
     * The built Fluxzero instance shuts down the selected scheduler when it closes.
     */
    FluxzeroBuilder replaceTaskScheduler(Function<Clock, TaskScheduler> function);

    /**
     * Replaces the validator used for payload validation, web parameter validation, and {@code ValidationUtils}
     * convenience methods executed in this Fluxzero instance's context.
     *
     * @param replaceFunction function that receives the current validator and returns the replacement
     * @return this builder instance
     */
    default FluxzeroBuilder replaceValidator(UnaryOperator<Validator> replaceFunction) {
        throw new UnsupportedOperationException("This FluxzeroBuilder does not support replacing validators");
    }

    /**
     * Replaces the identity provider used to generate message and entity identifiers.
     */
    FluxzeroBuilder replaceIdentityProvider(UnaryOperator<IdentityProvider> replaceFunction);

    /**
     * Registers a {@link ParameterResolver} to support injection of method arguments in handlers.
     */
    FluxzeroBuilder addParameterResolver(ParameterResolver<? super DeserializingMessage> parameterResolver);

    /**
     * Replaces the default serializer used for events, commands, snapshots, and documents.
     */
    FluxzeroBuilder replaceSerializer(Serializer serializer);

    /**
     * Adds an exact alias from a legacy serialized type name to its current type name.
     * <p>
     * Multiple aliases may be added. Programmatic aliases take precedence over aliases for the same source configured
     * through {@link #TYPE_ALIASES_PROPERTY}.
     */
    default FluxzeroBuilder addTypeAlias(String oldType, String newType) {
        serializer().registerTypeAlias(oldType, newType);
        return this;
    }

    /** Adds multiple exact aliases from legacy serialized type names to their current type names. */
    default FluxzeroBuilder addTypeAliases(Map<String, String> aliases) {
        aliases.forEach(this::addTypeAlias);
        return this;
    }

    /**
     * Adds an alias from a legacy package and all its subpackages to a current package.
     * <p>
     * Package names are supplied without a trailing wildcard. When aliases overlap, the longest matching package
     * prefix wins; an exact type alias always takes precedence.
     */
    default FluxzeroBuilder addPackageAlias(String oldPackage, String newPackage) {
        serializer().registerPackageAlias(oldPackage, newPackage);
        return this;
    }

    /** Adds multiple package-prefix aliases. */
    default FluxzeroBuilder addPackageAliases(Map<String, String> aliases) {
        aliases.forEach(this::addPackageAlias);
        return this;
    }

    /**
     * Replaces the {@link CorrelationDataProvider} used to attach correlation data to messages.
     */
    FluxzeroBuilder replaceCorrelationDataProvider(UnaryOperator<CorrelationDataProvider> correlationDataProvider);

    /**
     * Overrides the serializer used specifically for snapshot serialization.
     */
    FluxzeroBuilder replaceSnapshotSerializer(Serializer serializer);

    /**
     * Replaces the document serializer for search indexing.
     */
    FluxzeroBuilder replaceDocumentSerializer(DocumentSerializer documentSerializer);

    /**
     * Registers a user provider used for resolving and authenticating {@link User} instances.
     */
    FluxzeroBuilder registerUserProvider(UserProvider userProvider);

    /**
     * Adds a {@link PropertySource} to the configuration chain.
     */
    default FluxzeroBuilder addPropertySource(PropertySource propertySource) {
        return replacePropertySource(existing -> existing.andThen(propertySource));
    }

    /**
     * Replaces the existing property source.
     */
    FluxzeroBuilder replacePropertySource(UnaryOperator<PropertySource> replacer);

    /**
     * Disables automatic error reporting (e.g., via {@link ErrorGateway}).
     */
    FluxzeroBuilder disableErrorReporting();

    /**
     * Prevents registration of a shutdown hook.
     */
    FluxzeroBuilder disableShutdownHook();

    /**
     * Sets one drain budget for close, the JVM hook and managed Spring instances. Overrides the ISO-8601 property
     * {@code fluxzero.shutdown.timeout} ({@code FLUXZERO_SHUTDOWN_TIMEOUT}). Zero requests immediate forced cleanup.
     * With neither setting, {@link Fluxzero#close()} uses the existing stop waits. Late matches for retired active local handlers fail.
     */
    default FluxzeroBuilder shutdownTimeout(Duration timeout) {
        throw new UnsupportedOperationException("Bounded shutdown is not supported by this builder");
    }

    /** Optional application shutdown budget. Environment: {@code FLUXZERO_SHUTDOWN_TIMEOUT}. */
    String SHUTDOWN_TIMEOUT_PROPERTY = "fluxzero.shutdown.timeout";

    /**
     * Disables automatic message correlation.
     */
    FluxzeroBuilder disableMessageCorrelation();

    /**
     * Disables payload validation.
     */
    FluxzeroBuilder disablePayloadValidation();

    /**
     * Disables validation of injected web parameters (e.g. {@code @PathParam}, {@code @QueryParam}).
     */
    FluxzeroBuilder disableWebParameterValidation();

    /**
     * Disables security filtering based on {@code @FilterContent}.
     */
    FluxzeroBuilder disableDataProtection();

    /**
     * Configures the application-wide response when referenced protected data is no longer available. Handler and
     * consumer settings take precedence. If not configured, Fluxzero uses the
     * {@value MissingProtectedDataPolicy#PROPERTY} property and finally defaults to
     * {@link MissingProtectedDataPolicy#HANDLE}.
     *
     * @param policy concrete application-wide policy; {@link MissingProtectedDataPolicy#DEFAULT} restores property
     *               and SDK-default resolution
     */
    FluxzeroBuilder onMissingProtectedData(MissingProtectedDataPolicy policy);

    /**
     * Disables automatic caching of aggregates.
     */
    FluxzeroBuilder disableAutomaticAggregateCaching();

    /**
     * Disables shared caching and cache tracking for independently stored models.
     */
    default FluxzeroBuilder disableAutomaticModelCaching() {
        throw new UnsupportedOperationException(
                "Independent model caching is not supported by this builder");
    }

    /**
     * Prevents installation of the default scheduled command handler.
     */
    FluxzeroBuilder disableScheduledCommandHandler();

    /**
     * Helper method that disables all processes that contain automatic trackers. Useful for low-level applications
     * that want to run as lean as possible.
     * <p>
     * E.g., this disables the scheduled command handler and automatic entity caching.
     */
    default FluxzeroBuilder disableAutomaticTracking() {
        return disableAutomaticAggregateCaching()
                .disableScheduledCommandHandler();
    }

    /**
     * Disables tracking of processing metrics.
     */
    FluxzeroBuilder disableTrackingMetrics();

    /**
     * Disables metrics related to cache eviction.
     */
    FluxzeroBuilder disableCacheEvictionMetrics();

    /**
     * Disables automatic application lifecycle metrics.
     * <p>
     * By default, a fully constructed Fluxzero application asynchronously publishes a startup metric that confirms it
     * can reach a Fluxzero Runtime metrics endpoint. A matching stopping metric is attempted during controlled
     * shutdown. Test fixtures disable these infrastructure metrics automatically.
     */
    default FluxzeroBuilder disableApplicationLifecycleMetrics() {
        return this;
    }

    /**
     * Disables compression for web responses.
     */
    FluxzeroBuilder disableWebResponseCompression();

    /**
     * Disables support for dynamically injected dispatch interceptors.
     */
    FluxzeroBuilder disableAdhocDispatchInterceptor();

    /**
     * Sets the maximum publication-chain depth.
     * <p>
     * The default is {@code 100}. A new external dispatch or scheduled branch starts at depth {@code 0}; messages
     * published while handling another message use the current depth plus one. Set this to a negative value to disable
     * the guard.
     */
    FluxzeroBuilder setMaxPublicationDepth(int maxDepth);

    /**
     * Marks the built instance as the global (application-level) {@link Fluxzero}.
     */
    FluxzeroBuilder makeApplicationInstance(boolean makeApplicationInstance);

    /**
     * Disables Fluxzero’s built-in keepalive mechanism.
     * <p>
     * By default, a Fluxzero instance keeps the JVM running after it is built by maintaining a single non-daemon
     * thread. Calling this method disables that behavior, allowing the application to terminate normally once the main
     * thread finishes.
     */
    FluxzeroBuilder disableKeepalive();

    /**
     * Enables host metrics collection with default configuration.
     * <p>
     * Host metrics include JVM memory, GC, threads, CPU usage, file descriptors, and more.
     * Metrics are collected periodically (default: every 30 seconds) and published via
     * {@link io.fluxzero.sdk.publishing.MetricsGateway}.
     *
     * @return this builder instance
     * @see HostMetricsConfiguration
     */
    default FluxzeroBuilder enableHostMetrics() {
        return enableHostMetrics(UnaryOperator.identity());
    }

    /**
     * Enables host metrics collection with a configuration customizer.
     * <p>
     * Example usage:
     * <pre>{@code
     * builder.enableHostMetrics(config -> config
     *     .collectionInterval(Duration.ofSeconds(60))
     *     .applicationName("my-app")
     *     .collectDisk(true));
     * }</pre>
     *
     * @param configurer a function to customize the configuration builder
     * @return this builder instance
     * @see HostMetricsConfiguration
     */
    default FluxzeroBuilder enableHostMetrics(UnaryOperator<HostMetricsConfiguration.HostMetricsConfigurationBuilder> configurer) {
        return enableHostMetrics(configurer.apply(HostMetricsConfiguration.builder()).build());
    }

    /**
     * Enables host metrics collection with a custom configuration.
     *
     * @param configuration the host metrics configuration
     * @return this builder instance
     * @see HostMetricsConfiguration
     */
    FluxzeroBuilder enableHostMetrics(HostMetricsConfiguration configuration);

    /**
     * Builds the Fluxzero instance using the provided low-level {@link Client}.
     */
    Fluxzero build(Client client);
}
