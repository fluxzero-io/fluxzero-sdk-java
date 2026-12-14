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
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.GraphProjectionCompletion;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.temporal.ChronoUnit;

import static java.time.temporal.ChronoUnit.SECONDS;

/**
 * Declares a {@code Consumer} within a Fluxzero application.
 * <p>
 * A consumer represents an isolated group of handlers that independently track and process messages from one or more
 * message logs. It can be applied at the class or package level to group handlers together. Handlers that do not
 * explicitly declare a {@code Consumer} are assigned according to the application's configuration, as defined via
 * {@link FluxzeroBuilder#addConsumerConfiguration(ConsumerConfiguration, MessageType...)} )}. If no specific
 * configuration is provided, the default assignment is selected by
 * {@link ConsumerConfiguration#UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY} or by the active Fluxzero defaults version.
 * </p>
 *
 * <p>
 * For self-tracking type hierarchies, a consumer declared on a concrete or otherwise more specific handler type takes
 * precedence over a consumer inherited from a {@link TrackSelf}-annotated interface or base class.
 * </p>
 *
 * <p>
 * A consumer consists of one or more <em>trackers</em>—individual threads or processes that fetch and process message
 * segments. Each tracker is responsible for a disjoint segment of the message log, allowing for parallel consumption.
 * By default, messages are sharded into 128 segments; a consumer with {@code threads = 2} will assign 64 segments to
 * each tracker.
 * </p>
 *
 * <p>
 * This annotation offers fine-grained control over message processing characteristics including concurrency, batching,
 * backpressure, result publication, and handler exclusivity.
 * </p>
 *
 * <h2>Terminology</h2>
 * <ul>
 *   <li><strong>Consumer</strong>: Named group of handlers with isolated message tracking state.</li>
 *   <li><strong>Tracker</strong>: A processing thread assigned to a specific segment of the message log.</li>
 *   <li><strong>Handler</strong>: Method annotated with {@code @HandleEvent}, {@code @HandleCommand}, etc., which processes messages.</li>
 * </ul>
 *
 * <h2>Example:</h2>
 * <pre>{@code
 * @Consumer(name = "audit", threads = 3, passive = true)
 * class AuditHandler {
 *     @HandleCommand
 *     void on(AuthenticateUser command) {
 *         // log for auditing; result will not be published due to passive = true
 *     }
 * }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.PACKAGE})
@Inherited
@Documented
public @interface Consumer {

    /**
     * The unique name of the consumer. Required. This isolates its tracking tokens from other consumers.
     */
    String name();

    /**
     * The number of tracker threads to allocate for this consumer. Each thread processes a unique segment of the
     * message log. Default is {@code 1}.
     */
    int threads() default 1;

    /**
     * Maximum number of messages to fetch in a batch. Default is {@code 1024}.
     */
    int maxFetchSize() default 1024;

    /**
     * Maximum complete serialized message bytes to fetch in a batch.
     * <p>
     * The default {@link ConsumerConfiguration#USE_DEFAULT_MAX_FETCH_BYTES} inherits
     * {@link ConsumerConfiguration#MAX_FETCH_BYTES_PROPERTY} when configured, otherwise
     * {@link ConsumerConfiguration#DEFAULT_MAX_FETCH_BYTES}. A value of {@code 0} disables this limit.
     */
    long maxFetchBytes() default ConsumerConfiguration.USE_DEFAULT_MAX_FETCH_BYTES;

    /**
     * Maximum time to wait before fetching a new batch, when none are available. See {@link #durationUnit()} for the
     * time unit. The default {@code -1} inherits the application tracking default: fifteen minutes on supporting
     * peers, with a sixty-second fallback on older Runtime connections. Explicit values override that default.
     */
    long maxWaitDuration() default -1;

    /**
     * Overrides graph-projection result completion for model commits handled by this consumer.
     */
    GraphProjectionCompletion graphProjectionCompletion()
            default GraphProjectionCompletion.DEFAULT;

    /**
     * Unit for {@link #maxWaitDuration()}. Default is {@link ChronoUnit#SECONDS}.
     */
    ChronoUnit durationUnit() default SECONDS;

    /**
     * Interceptors applied to individual handler method invocations.
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order}. Global
     * handler interceptors configured via {@link FluxzeroBuilder} keep their existing position in the chain; consumer
     * interceptors are only sorted relative to other interceptors declared on the same consumer.
     */
    Class<? extends HandlerInterceptor>[] handlerInterceptors() default {};

    /**
     * Default response when a handler in this consumer receives a message whose protected data is no longer available.
     * Individual handler annotations may override this setting.
     */
    MissingProtectedDataPolicy onMissingProtectedData() default MissingProtectedDataPolicy.DEFAULT;

    /**
     * Interceptors applied at the batch level across all messages in a poll cycle.
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order}. Their
     * relative position with respect to globally registered batch interceptors is preserved: consumer-specific negative
     * orders run before global built-ins for that consumer, while zero, positive, or missing values run after them.
     */
    Class<? extends BatchInterceptor>[] batchInterceptors() default {};

    /**
     * Dispatch interceptors that become active while this consumer is processing a batch or handler.
     * <p>
     * These interceptors are ordered within the consumer using {@link io.fluxzero.sdk.common.Order @Order} and are
     * applied through {@link io.fluxzero.sdk.publishing.AdhocDispatchInterceptor}. They therefore affect dispatches
     * performed by this consumer without changing the global dispatch chain. If ad hoc dispatch interceptors are
     * disabled globally, these consumer-scoped dispatch interceptors are inactive. Globally service-loaded dispatch
     * interceptors remain part of the normal global dispatch chain.
     */
    Class<? extends DispatchInterceptor>[] dispatchInterceptors() default {};

    /**
     * Error handler invoked when a message processing error occurs. Default is {@link LoggingErrorHandler} which logs
     * errors and allows processing to continue without retry. Start with this default; select a retry policy only
     * when the effects can safely repeat and recovery requires it. <strong>Warning:</strong>
     * {@link ThrowingErrorHandler} can stop the affected tracker until explicit restart, even for functional errors;
     * it does not retry or automatically resume. See {@link ErrorHandler} for the policy trade-offs.
     */
    Class<? extends ErrorHandler> errorHandler() default LoggingErrorHandler.class;

    /**
     * Regulates message flow and backpressure behavior. Default is {@link NoOpFlowRegulator}.
     */
    Class<? extends FlowRegulator> flowRegulator() default NoOpFlowRegulator.class;

    /**
     * If {@code true}, only messages explicitly targeted at this application instance will be processed. Typically used
     * for tracking of {@code Result} or {@code WebResponse} messages. If {@code true}, this consumer will only receive
     * results targeted for this application instance.
     */
    boolean filterMessageTarget() default false;

    /**
     * If {@code true}, this consumer will bypass the default segment-based sharding applied by the Fluxzero Runtime and
     * attempt to process all message segments.
     * <p>
     * By default, Fluxzero shards messages across consumers using a routing key present in the message payload, or the
     * message ID if no routing key is specified. However, some handlers may require a custom sharding strategy— for
     * instance, sharding based on a different property in the payload.
     * </p>
     *
     * <p>
     * Setting {@code ignoreSegment = true} allows such handlers to override Fluxzero's internal routing and apply their
     * own logic. A common pattern is to use the {@code @RoutingKey} annotation on a handler method to specify a custom
     * property:
     * </p>
     *
     * <pre>{@code
     * @HandleEvent
     * @RoutingKey("organisationId")
     * void handle(CreateUser event) {
     *     // process based on organisationId instead of the default routing key
     * }
     * }</pre>
     */
    boolean ignoreSegment() default false;

    /**
     * If {@code true}, designates a single tracker within this consumer as the "main" tracker, responsible for
     * processing all messages across all segments.
     * <p>
     * Although multiple tracker threads may be configured (via {@link #threads()}), only one tracker will be assigned
     * all segments. Other trackers will remain idle and receive no segment assignments.
     * </p>
     *
     * <p>
     * This setting is useful when:
     * <ul>
     *   <li>Messages must be processed strictly in global index order by a single process.</li>
     *   <li>No suitable routing key exists for meaningful partitioning.</li>
     *   <li>Handler logic requires a holistic or stateful view of all messages across the log.</li>
     * </ul>
     *
     * <p>
     * In contrast to regular segmented consumers, this mode disables concurrent processing
     * across trackers but ensures strict ordering.
     * </p>
     */
    boolean singleTracker() default false;

    /**
     * If {@code true}, the consumer will not rely on Fluxzero's internal tracking index. Instead, the application
     * itself is responsible for determining which messages to process.
     * <p>
     * This is typically used in combination with {@link #ignoreSegment()} set to {@code true} to ensure that all
     * application instances receive every message—rather than a sharded subset.
     * </p>
     *
     * <p>
     * This mode is useful for scenarios where message delivery must be broadcast to all instances. For example, a
     * WebSocket endpoint that pushes updates to connected clients may need to observe the full message stream, ensuring
     * that each client sees every relevant update.
     * </p>
     *
     * <p>
     * When {@code false} (the default), Fluxzero tracks message indices and distributes segments to consumer trackers
     * for balanced parallel processing.
     * </p>
     */
    boolean clientControlledIndex() default false;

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
    boolean storePositionManually() default false;

    /**
     * If {@code true}, asynchronous handler results must complete before the consumer finishes the current batch.
     * <p>
     * The default is {@code false}, matching the historical fire-and-forget behavior: asynchronous results are
     * published when they complete, while the tracker can continue with the next batch.
     */
    boolean awaitAsyncResults() default false;

    /**
     * If {@code true}, futures returned by outgoing writes (including publication, indexing, and scheduling) started during
     * this consumer's batch processing must complete before the consumer stores its position.
     * <p>
     * The default is {@code true}, so {@code sendAndForget(..., Guarantee.STORED)} can provide its delivery guarantee
     * before tracker progress is committed without each handler explicitly waiting on the returned future.
     * Worker invocations are awaited so publications started by their handler bodies are included. This does not
     * await a returned asynchronous result when {@link #awaitAsyncResults()} is disabled; work started later by that
     * result is outside this batch's completion boundary. Incomplete streaming bodies also remain asynchronous so
     * later batches can deliver their remaining chunks.
     * <p>
     * Failures while awaiting are handled by this consumer's error handler like other batch processing failures.
     */
    boolean awaitOutgoingWrites() default true;

    /**
     * Controls whether handlers assigned to this consumer are invoked in the tracker thread or offloaded to a worker
     * thread.
     * <p>
     * {@link ConsumerHandlingMode#DEFAULT} inherits the message-type default consumer, app-wide default, or versioned
     * SDK defaults. Existing applications without a defaults version continue to resolve to synchronous handling.
     */
    ConsumerHandlingMode handlingMode() default ConsumerHandlingMode.DEFAULT;

    /**
     * Determines whether handlers assigned to this consumer are excluded from other consumers.
     * <p>
     * If {@code true} (default), a handler will only be active in this consumer. If {@code false}, the same handler may
     * be active in multiple consumers simultaneously. This enables advanced scenarios such as parallel replays
     * alongside live processing.
     * </p>
     */
    boolean exclusive() default true;

    /**
     * Indicates that this consumer should process messages without publishing result messages.
     * <p>
     * When {@code true}, return values from request handlers (e.g., {@code @HandleCommand}, {@code @HandleQuery},
     * {@code @HandleWebRequest}) are ignored and not appended to the result log. This is useful for secondary consumers
     * that perform side-effects or projections without impacting the result flow.
     */
    boolean passive() default false;

    /**
     * Optional minimum message index from which this consumer should begin processing.
     * <p>
     * If set to a non-negative value, only messages at or above this index will be processed. If negative (the
     * default), the consumer will start processing from the current end of the message log – i.e., it will only receive
     * new messages from this point forward.
     * </p>
     * <p>
     * The in-memory message log of a local client, which the asynchronous {@code TestFixture} uses, differs in its
     * default: a new consumer there starts at the beginning of the log, so that a test does not depend on when its
     * handlers are registered. A non-negative value is honored there as well, which makes it possible to test with
     * a minimum index.
     * </p>
     */
    long minIndex() default -1L;

    /**
     * Optional exclusive upper bound for message processing. Messages at or above this index will not be processed.
     * Ignored if negative.
     */
    long maxIndexExclusive() default -1L;

    /**
     * Whether this consumer should remain exclusive for shared handlers before {@link #minIndex()} is reached.
     * <p>
     * Set to {@code false} to allow another consumer to handle the same shared handler before this consumer's minimum
     * index takes effect.
     * <p>
     * This is mainly useful during a consumer split, where a new consumer should take over from a specific index
     * onward, while an existing consumer remains responsible for older messages. In that scenario, the new consumer
     * typically sets {@link #minIndex()} and {@code exclusiveBeforeMinIndex = false}.
     * <p>
     * In regular single-consumer setups this should usually remain {@code true}.
     */
    boolean exclusiveBeforeMinIndex() default true;

    /**
     * Whether this consumer should remain exclusive for shared handlers from {@link #maxIndexExclusive()} onward.
     * <p>
     * Set to {@code false} to allow another consumer to take over shared handler invocation once this consumer's
     * exclusive upper bound has been reached.
     * <p>
     * This is mainly useful during a consumer merge or handover, where an existing consumer should keep handling
     * messages only up to a certain point, after which another consumer takes over. In that scenario, the retiring
     * consumer typically sets {@link #maxIndexExclusive()} and {@code exclusiveAfterMaxIndex = false}.
     * <p>
     * In regular single-consumer setups this should usually remain {@code true}.
     */
    boolean exclusiveAfterMaxIndex() default true;

    /**
     * Optional regular expression used to filter message payload types on the Fluxzero Runtime.
     * <p>
     * When specified, this filter is applied server-side to restrict the messages delivered to the consumer based on
     * the fully qualified type name of the payload.
     * </p>
     *
     * <p>
     * If left empty (the default), all message types are delivered to the client, and filtering is performed locally by
     * the handlers. This is typically the preferred approach, as it avoids tightly coupling consumer configuration to
     * type naming and allows for greater flexibility.
     * </p>
     *
     * <p>
     * Example: {@code typeFilter = ".*\\.CreateUser$|.*\\.UpdateUser$"} matches any {@code CreateUser} or
     * {@code UpdateUser} message types, regardless of package. This is useful for selectively tracking a set of message
     * types without tying the filter to specific namespaces.
     * </p>
     */
    String typeFilter() default "";

    /**
     * Specifies the namespace under which the consumer tracks messages.
     * <p>
     * If left empty, the namespace configured for the client application is used.
     *
     * @return The namespace under which the consumer tracks messages, or an empty string if the default client
     * namespace should be used.
     *
     * @see Client#forNamespace(String)
     */
    String namespace() default "";
}
