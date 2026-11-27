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

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.Substitutable;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.registry.ConsumerBlueprint;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import lombok.Builder.Default;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NonNull;
import lombok.Singular;
import lombok.Value;
import lombok.experimental.Accessors;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static io.fluxzero.common.reflection.ReflectionUtils.asInstance;

/**
 * Configuration class that defines how a message consumer behaves during message tracking and handler invocation.
 * <p>
 * {@code ConsumerConfiguration} is used to fine-tune the behavior of message consumers beyond what is possible with the
 * {@link Consumer} annotation. It supports handler filtering, tracking concurrency, custom interceptors, and more.
 *
 * <p><strong>Usage:</strong> Consumers can be declared programmatically using this configuration object, generated
 * automatically from {@code @Consumer} annotations on handler classes or packages, or derived from the default
 * consumer template for handlers without an explicit consumer.
 *
 * @see Consumer
 * @see io.fluxzero.sdk.configuration.FluxzeroBuilder#addConsumerConfiguration
 */
@Value
@lombok.Builder(builderClassName = "Builder", toBuilder = true)
public class ConsumerConfiguration implements Substitutable<ConsumerConfiguration> {
    /** Enables conservative server filtering. Environment: {@code FLUXZERO_TRACKING_CONSUMER_FILTERING}. */
    public static final String CONSUMER_FILTERING_PROPERTY = "fluxzero.tracking.consumerFiltering";
    /** Default ISO-8601 read wait, e.g. {@code PT15M}. Environment: {@code FLUXZERO_TRACKING_MAX_WAIT_DURATION}. */
    public static final String MAX_WAIT_DURATION_PROPERTY = "fluxzero.tracking.maxWaitDuration";

    /** Programmatic override for server filtering; null inherits the application property (enabled by default on supporting peers). */
    @Default
    Boolean consumerFiltering = null;
    /** Effective lifecycle metadata, supplied automatically when tracking registered handlers. */
    @Default
    @EqualsAndHashCode.Exclude
    ConsumerBlueprint consumerBlueprint = null;
    /** Internal compatibility scan boundary, separate from the idle read wait. */
    @Default
    Long maxScanLookBack = null;

    /**
     * Chooses how unconfigured tracking handlers are assigned to default consumers.
     * <p>
     * Supported values are {@link #PER_PACKAGE_CONSUMER_MODE}, {@link #PER_HANDLER_CONSUMER_MODE} and
     * {@link #DEFAULT_APP_CONSUMER_MODE}. When absent, Fluxzero derives the default from
     * {@link ApplicationProperties#DEFAULTS_VERSION_PROPERTY}.
     */
    public static final String UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY =
            "fluxzero.tracking.unconfiguredHandlerConsumerMode";

    /**
     * Creates an isolated default consumer per unconfigured handler class.
     */
    public static final String PER_HANDLER_CONSUMER_MODE = "perHandler";

    /**
     * Creates one isolated default consumer per exact package containing unconfigured handler classes.
     */
    public static final String PER_PACKAGE_CONSUMER_MODE = "perPackage";

    /**
     * Assigns unconfigured handlers to the shared default application consumer for their message type.
     */
    public static final String DEFAULT_APP_CONSUMER_MODE = "defaultAppConsumer";

    /**
     * Configures the default complete serialized message byte limit per tracking fetch. Consumers can override this
     * default with the {@code Builder} method {@code maxFetchBytes(long)} or {@link Consumer#maxFetchBytes()}.
     */
    public static final String MAX_FETCH_BYTES_PROPERTY = "fluxzero.tracking.maxFetchBytes";

    /**
     * App-wide default handler execution mode used when a consumer and its message-type default consumer both use
     * {@link ConsumerHandlingMode#DEFAULT}.
     */
    public static final String DEFAULT_HANDLING_MODE_PROPERTY = "fluxzero.tracking.defaultHandlingMode";

    /**
     * Prefix for message-type specific default handler execution mode properties.
     * <p>
     * For example, {@code fluxzero.tracking.defaultHandlingMode.webrequest = async} changes only web request default
     * consumers while {@link #DEFAULT_HANDLING_MODE_PROPERTY} still applies app-wide.
     */
    public static final String DEFAULT_HANDLING_MODE_BY_MESSAGE_TYPE_PROPERTY_PREFIX =
            DEFAULT_HANDLING_MODE_PROPERTY + ".";

    /**
     * Default complete serialized message byte limit per tracking fetch.
     */
    public static final long DEFAULT_MAX_FETCH_BYTES = 100L * 1024L * 1024L;

    /**
     * Sentinel value for consumers that inherit the configured default max fetch byte limit. This value is resolved
     * before read requests are sent.
     */
    public static final long USE_DEFAULT_MAX_FETCH_BYTES = -1L;

    /**
     * Returns the property key for a message-type specific default handler execution mode.
     *
     * @param messageType message type to configure
     * @return property key using the lowercase message type name
     */
    public static String defaultHandlingModeProperty(MessageType messageType) {
        return DEFAULT_HANDLING_MODE_BY_MESSAGE_TYPE_PROPERTY_PREFIX
               + messageType.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Unique name for the consumer. Used for tracking and identifying its state.
     */
    @NonNull
    String name;

    /**
     * Optional predicate that determines whether a given handler is included in this consumer.
     * <p>
     * This is especially useful when combining multiple handler classes or packages and you want to restrict
     * consumption to a subset.
     */
    @NonNull
    @Default
    @EqualsAndHashCode.Exclude
    Predicate<Object> handlerFilter = o -> true;

    /**
     * Defines how tracked processing errors are handled. Start with the default {@link LoggingErrorHandler}, which
     * logs and continues without retry. Configure retries only for safely repeatable effects that require recovery.
     * <strong>Warning:</strong> {@link ThrowingErrorHandler} can stop the affected tracker until explicit restart;
     * it does not automatically retry or resume. See {@link ErrorHandler} for policy selection.
     */
    @NonNull
    @Default
    @EqualsAndHashCode.Exclude
    ErrorHandler errorHandler = new LoggingErrorHandler();

    //tracking config

    /**
     * Number of concurrent threads to process messages.
     */
    @Default
    int threads = 1;

    /**
     * Optional class name pattern to filter message types. When provided, only messages whose payload matches the type
     * name pattern will be processed.
     */
    @Default
    String typeFilter = null;

    /**
     * Maximum number of messages to fetch per poll from the message log.
     */
    @Default
    int maxFetchSize = 1024;

    /**
     * Maximum complete serialized message bytes to fetch per poll from the message log.
     * <p>
     * The default {@link #USE_DEFAULT_MAX_FETCH_BYTES} inherits {@link #MAX_FETCH_BYTES_PROPERTY} when configured,
     * otherwise {@link #DEFAULT_MAX_FETCH_BYTES}. A value of {@code 0} disables this limit. If a single message is
     * larger than this limit, it may still be returned alone so tracking can make progress.
     */
    @Default
    long maxFetchBytes = USE_DEFAULT_MAX_FETCH_BYTES;

    /**
     * Effective byte limit used for read requests.
     */
    @Getter(lazy = true)
    @Accessors(fluent = true)
    @EqualsAndHashCode.Exclude
    long effectiveMaxFetchBytes = requireNonNegativeMaxFetchBytes(
            maxFetchBytes == USE_DEFAULT_MAX_FETCH_BYTES
                    ? ApplicationProperties.getLongProperty(MAX_FETCH_BYTES_PROPERTY, DEFAULT_MAX_FETCH_BYTES)
                    : maxFetchBytes);

    /**
     * Internal document-tracking option enabled automatically for consumers containing typed model-graph handlers.
     * Ordinary document consumers leave this disabled.
     */
    @Default
    boolean includeDocumentTombstones = false;

    /**
     * Maximum wait time for polling new messages. Use {@link Duration#ZERO} to return immediately when no messages or
     * segment claim are available.
     */
    @Default
    Duration maxWaitDuration = null;

    /** Returns the explicit/resolved wait, or the fifteen-minute default before application resolution. */
    public Duration getMaxWaitDuration() {
        return maxWaitDuration == null ? Duration.ofMinutes(15) : maxWaitDuration;
    }

    /** Keeps the inherited idle wait independent of scanning, including direct low-level client reads. */
    public Long getMaxScanLookBack() {
        return maxScanLookBack == null && maxWaitDuration == null ? Long.valueOf(60_000L) : maxScanLookBack;
    }

    /** Resolves tracking defaults from the owning application's property source. Explicit builder values win. */
    public ConsumerConfiguration resolveTrackingDefaults(PropertySource source) {
        Builder result = toBuilder();
        if (consumerFiltering == null) {
            String configured = source.get(CONSUMER_FILTERING_PROPERTY);
            result.consumerFiltering(configured != null ? Boolean.parseBoolean(configured.trim())
                    : true);
        }
        if (maxWaitDuration == null) {
            String configured = source.get(MAX_WAIT_DURATION_PROPERTY);
            Duration duration = configured != null ? Duration.parse(configured.trim())
                    : Duration.ofMinutes(15);
            if (duration.isNegative()) {
                throw new IllegalArgumentException(MAX_WAIT_DURATION_PROPERTY + " must not be negative");
            }
            result.maxWaitDuration(duration);
            if (duration.compareTo(Duration.ofSeconds(60)) > 0) {
                result.maxScanLookBack(60_000L);
            }
        }
        return result.build();
    }

    /**
     * Overrides graph-projection result completion for model commits handled by this consumer.
     */
    @Default
    @NonNull
    GraphProjectionCompletion graphProjectionCompletion =
            GraphProjectionCompletion.DEFAULT;

    /**
     * Interceptors that are invoked before and after a batch of messages is processed.
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order}. When a
     * tracker is started with a {@link io.fluxzero.sdk.Fluxzero} instance, the ordered consumer interceptors wrap the
     * globally configured batch interceptors for that message type.
     * Unknown interceptors keep server-side consumer selection unrestricted. Use
     * {@link BatchInterceptor#describeConsumerFilter(io.fluxzero.common.api.tracking.ConsumerFilter)} to describe
     * required inputs, or {@link BatchInterceptor#preservingConsumerFilter(BatchInterceptor)} for observers that only
     * need messages accepted by the downstream handlers.
     */
    @Singular
    List<BatchInterceptor> batchInterceptors;

    /**
     * Interceptors that wrap handler execution for additional behavior (e.g. logging, metrics, authorization).
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order}. Global
     * handler interceptors configured via {@code FluxzeroBuilder} keep their existing position in the chain; consumer
     * interceptors are only sorted relative to other interceptors in the same consumer configuration.
     */
    @Singular
    List<HandlerInterceptor> handlerInterceptors;

    /**
     * Default response when a handler in this consumer receives a message whose protected data is no longer available.
     * Individual handler annotations may override this setting.
     */
    @Default
    @NonNull
    MissingProtectedDataPolicy onMissingProtectedData = MissingProtectedDataPolicy.DEFAULT;

    /**
     * Dispatch interceptors that become active while this consumer is processing a batch.
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order} and are
     * applied through {@link io.fluxzero.sdk.publishing.AdhocDispatchInterceptor}. They therefore affect dispatches
     * performed by this consumer without changing the global dispatch chain. If ad hoc dispatch interceptors are
     * disabled globally, these consumer-scoped dispatch interceptors are inactive.
     */
    @Singular
    List<DispatchInterceptor> dispatchInterceptors;

    /**
     * If true, only messages that target the current application will be processed. This allows isolating handlers to
     * specific applications.
     */
    @Default
    @Accessors(fluent = true)
    boolean filterMessageTarget = false;

    /**
     * If true, the consumer will ignore the segment assigned to it and process all messages regardless of partitioning.
     * Useful for global handlers such as notifications or singletons.
     */
    @Default
    @Accessors(fluent = true)
    boolean ignoreSegment = false;

    /**
     * If true, forces a single tracker to be created for this consumer regardless of segment count.
     */
    @Default
    @Accessors(fluent = true)
    boolean singleTracker = false;

    /**
     * Keeps this dedicated continuation consumer available while accepted application work drains. It must not
     * also serve new business intake. Has no effect unless application shutdown has an explicit budget.
     */
    @Default
    @Accessors(fluent = true)
    boolean shutdownContinuation = false;

    /**
     * If true, the consumer's position in the log will be controlled by the client (not automatically). Allows handling
     * messages manually or out of order.
     */
    @Default
    @Accessors(fluent = true)
    boolean clientControlledIndex = false;

    /**
     * Whether this consumer is taking manual control over storing its position in the log.
     * <p>
     * When {@code true}, the consumer is responsible for explicitly storing its position after processing one or more
     * message batches. This allows for greater control — for example, when handling long-running workflows that span
     * multiple batches, or when committing position should be deferred until post-processing is complete.
     * <p>
     * When {@code false} (the default), the position is automatically updated after each message batch is processed,
     * ensuring progress is recorded and avoiding reprocessing on restart.
     * <p>
     * Note: Even with manual position tracking enabled, the consumer will continue to receive "new" messages as long as
     * the tracking process remains active. However, its persisted position will not be updated unless explicitly
     * stored.
     */
    @Default
    @Accessors(fluent = true)
    boolean storePositionManually = false;

    /**
     * If true, asynchronous handler results are awaited before the consumer completes the current batch.
     * <p>
     * When false, asynchronous results are still published when they complete, but the consumer can store its position
     * and fetch the next batch without waiting for those futures. This is the historical default and is useful for
     * high-throughput request handlers where each request has its own response correlation and batch-level ordering is
     * not needed.
     */
    @Default
    @Accessors(fluent = true)
    boolean awaitAsyncResults = false;

    /**
     * If true, futures returned by outgoing writes (including publication, indexing, and scheduling) started during
     * this consumer's batch processing are awaited before the consumer stores its position.
     * <p>
     * This lets handlers use {@code sendAndForget(..., Guarantee.STORED)} without explicitly joining the returned
     * future just to ensure the dispatch has reached its guarantee before the tracker commits progress. Disable this
     * for consumers that intentionally let outgoing commands complete independently from batch commits.
     * Worker invocations are awaited so outgoing commands started by their handler bodies are included. This does not
     * await a returned asynchronous result when {@link #awaitAsyncResults()} is disabled; work started later by that
     * result is outside this batch's completion boundary. Incomplete streaming bodies also remain asynchronous so
     * later batches can deliver their remaining chunks.
     * <p>
     * Failures while awaiting are handled by this consumer's error handler like other batch processing failures.
     */
    @Default
    @Accessors(fluent = true)
    boolean awaitOutgoingWrites = true;

    /**
     * Controls whether handlers assigned to this consumer execute in the tracker thread or on a worker thread.
     * <p>
     * {@link ConsumerHandlingMode#DEFAULT} inherits the message-type default consumer's resolved mode. If that is also
     * default, Fluxzero falls back to {@link #defaultHandlingModeProperty(MessageType)},
     * {@link #DEFAULT_HANDLING_MODE_PROPERTY}, and versioned SDK defaults.
     */
    @Default
    @NonNull
    ConsumerHandlingMode handlingMode = ConsumerHandlingMode.DEFAULT;

    /**
     * Optional inclusive minimum index to start processing messages from.
     */
    Long minIndex;

    /**
     * Optional exclusive upper limit for message index (messages with this index or higher will be skipped).
     */
    Long maxIndexExclusive;

    /**
     * Whether this consumer remains exclusive for shared handlers before {@link #getMinIndex()}.
     * <p>
     * Intended primarily for consumer split scenarios. Set this to {@code false} on the new consumer when it should
     * only become exclusively responsible from {@code minIndex} onward, while another consumer continues to handle
     * older messages.
     */
    @Default
    boolean exclusiveBeforeMinIndex = true;

    /**
     * Whether this consumer remains exclusive for shared handlers from {@link #getMaxIndexExclusive()} onward.
     * <p>
     * Intended primarily for consumer merge or handover scenarios. Set this to {@code false} on the retiring consumer
     * when another consumer should take over once {@code maxIndexExclusive} has been reached.
     */
    @Default
    boolean exclusiveAfterMaxIndex = true;

    /**
     * If true (default), ensures this consumer is exclusive — no other consumers with the same name will run
     * concurrently.
     */
    @Default
    @Accessors(fluent = true)
    boolean exclusive = true;

    /**
     * If true, the consumer will passively listen to messages without marking them as consumed. Useful for debug,
     * logging, or metrics purposes.
     */
    @Default
    @Accessors(fluent = true)
    boolean passive = false;

    /**
     * Factory for generating a tracker ID for this consumer. The default implementation appends a random UUID to the
     * client ID.
     */
    @Default
    @EqualsAndHashCode.Exclude
    Function<Client, String> trackerIdFactory = client -> String.format("%s_%s", client.id(), UUID.randomUUID());

    /**
     * Optional Runtime processing timeout after which a tracker can lose its segment reservation. A null value
     * disables this processing-age purge. Application shutdown does not renew this timeout: already elapsed
     * processing time and the remaining drain budget must fit if ownership is to be retained until explicit release.
     * Expiration can permit another tracker to process the segment while the old application's work still runs.
     */
    @Default
    Duration purgeDelay = null;

    /**
     * Regulates the flow of messages to the consumer to prevent overload. Defaults to {@link NoOpFlowRegulator}, which
     * performs no throttling.
     */
    @Default
    FlowRegulator flowRegulator = NoOpFlowRegulator.getInstance();

    /**
     * Specifies the namespace under which the consumer tracks messages.
     * <p>
     * If set to {@code null}, the namespace configured for the client application is used.
     *
     * @see Client#forNamespace(String)
     */
    @Default
    String namespace = null;

    @Override
    public ConsumerConfiguration substituteProperties() {
        return toBuilder()
                .name(ApplicationProperties.substituteProperties(name))
                .namespace(ApplicationProperties.substituteProperties(namespace))
                .typeFilter(ApplicationProperties.substituteProperties(typeFilter))
                .build();
    }

    private static long requireNonNegativeMaxFetchBytes(long value) {
        if (value < 0L) {
            throw new IllegalArgumentException(
                    "`maxFetchBytes` must be greater than or equal to 0 after resolving `%s`, but found `%s`."
                            .formatted(MAX_FETCH_BYTES_PROPERTY, value));
        }
        return value;
    }

    /**
     * Returns a copy with consumer-specific interceptors ordered by {@link io.fluxzero.sdk.common.Order}.
     */
    public ConsumerConfiguration ordered() {
        return toBuilder()
                .clearBatchInterceptors()
                .batchInterceptors(batchInterceptors.stream()
                                           .sorted(Comparator.comparingInt(ClientUtils::orderOf))
                                           .collect(Collectors.toList()))
                .clearHandlerInterceptors()
                .handlerInterceptors(handlerInterceptors.stream()
                                             .sorted(Comparator.comparingInt(ClientUtils::orderOf))
                                             .collect(Collectors.toList()))
                .clearDispatchInterceptors()
                .dispatchInterceptors(dispatchInterceptors.stream()
                                             .sorted(Comparator.comparingInt(ClientUtils::orderOf))
                                             .collect(Collectors.toList()))
                .build();
    }

    /**
     * Returns whether exclusivity is enabled only within part of the configured index range.
     */
    public boolean conditionallyExclusive() {
        return exclusive && ((minIndex != null && !exclusiveBeforeMinIndex)
                             || (maxIndexExclusive != null && !exclusiveAfterMaxIndex));
    }

    /**
     * Returns the exclusivity priority at an index: -1 for non-exclusive, 0 for exclusive outside a configured
     * boundary, 1 for unbounded exclusivity, and 2 within a bounded exclusive range. A null index uses the
     * configuration's conditional-exclusivity status.
     */
    public int exclusivityPriority(Long index) {
        if (!exclusive) {
            return -1;
        }
        if (index == null) {
            return conditionallyExclusive() ? 2 : 1;
        }
        if (minIndex != null && index < minIndex) {
            return exclusiveBeforeMinIndex ? 0 : -1;
        }
        if (maxIndexExclusive != null && index >= maxIndexExclusive) {
            return exclusiveAfterMaxIndex ? 0 : -1;
        }
        return minIndex != null || maxIndexExclusive != null ? 2 : 1;
    }

    /* ---------- Utilities for deriving configuration from annotations ---------- */

    /**
     * Returns a stream of {@code ConsumerConfiguration}s by inspecting the given handler classes and their packages.
     * Includes both class-level and package-level {@code @Consumer} annotations.
     */
    public static Stream<ConsumerConfiguration> configurations(Collection<Class<?>> handlerClasses) {
        return Stream.concat(handlerClasses.stream().flatMap(ConsumerConfiguration::classConfigurations),
                             handlerClasses.stream().map(Class::getPackage).distinct().flatMap(
                                             p -> ReflectionUtils.getPackageAndParentPackages(p).stream()).distinct()
                                     .sorted(Comparator.comparing(Package::getName).reversed()).flatMap(
                                             ConsumerConfiguration::packageConfigurations));
    }

    private static Stream<ConsumerConfiguration> classConfigurations(Class<?> type) {
        return Optional.ofNullable(ReflectionUtils.<Consumer>getTypeAnnotation(type, Consumer.class))
                .map(c -> getConfiguration(c, h -> asClass(h).equals(type))).stream();
    }

    private static Stream<ConsumerConfiguration> packageConfigurations(Package p) {
        return ReflectionUtils.getPackageAnnotation(p, Consumer.class)
                .map(c -> getConfiguration(
                        c, h -> {
                            Class<?> type = asClass(h);
                            return type.getPackage().equals(p)
                                   || type.getPackage().getName().startsWith(p.getName() + ".");
                        })).stream();
    }

    private static ConsumerConfiguration getConfiguration(Consumer consumer, Predicate<Object> handlerFilter) {
        return ConsumerConfiguration.builder()
                .name(consumer.name())
                .handlerFilter(handlerFilter)
                .errorHandler(asInstance(consumer.errorHandler()))
                .flowRegulator(asInstance(consumer.flowRegulator()))
                .threads(consumer.threads())
                .maxFetchSize(consumer.maxFetchSize())
                .maxFetchBytes(consumer.maxFetchBytes())
                .maxWaitDuration(consumer.maxWaitDuration() == -1L ? null
                        : Duration.of(consumer.maxWaitDuration(), consumer.durationUnit()))
                .graphProjectionCompletion(
                        consumer.graphProjectionCompletion())
                .batchInterceptors(Arrays.stream(consumer.batchInterceptors()).map(
                        ReflectionUtils::<BatchInterceptor>asInstance).collect(Collectors.toList()))
                .handlerInterceptors(Arrays.stream(consumer.handlerInterceptors()).map(
                        ReflectionUtils::<HandlerInterceptor>asInstance).collect(Collectors.toList()))
                .onMissingProtectedData(consumer.onMissingProtectedData())
                .dispatchInterceptors(Arrays.stream(consumer.dispatchInterceptors()).map(
                        ReflectionUtils::<DispatchInterceptor>asInstance).collect(Collectors.toList()))
                .filterMessageTarget(consumer.filterMessageTarget())
                .ignoreSegment(consumer.ignoreSegment())
                .clientControlledIndex(consumer.clientControlledIndex())
                .storePositionManually(consumer.storePositionManually())
                .awaitAsyncResults(consumer.awaitAsyncResults())
                .awaitOutgoingWrites(consumer.awaitOutgoingWrites())
                .handlingMode(consumer.handlingMode())
                .singleTracker(consumer.singleTracker())
                .shutdownContinuation(consumer.shutdownContinuation())
                .minIndex(consumer.minIndex() < 0 ? null : consumer.minIndex())
                .maxIndexExclusive(consumer.maxIndexExclusive() < 0 ? null : consumer.maxIndexExclusive())
                .exclusiveBeforeMinIndex(consumer.exclusiveBeforeMinIndex())
                .exclusiveAfterMaxIndex(consumer.exclusiveAfterMaxIndex())
                .exclusive(consumer.exclusive())
                .passive(consumer.passive())
                .typeFilter(consumer.typeFilter().isBlank() ? null : consumer.typeFilter())
                .namespace(consumer.namespace().isBlank() ? null : consumer.namespace())
                .build().ordered();
    }
}
