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

package io.fluxzero.sdk.test;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.LazyInputStream;
import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.DirectExecutorService;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.Registration;
import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.ThrowingFunction;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.SerializedObject;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.IdentityProvider;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingObject;
import io.fluxzero.sdk.common.serialization.UnknownTypeStrategy;
import io.fluxzero.sdk.common.serialization.casting.CastInspector;
import io.fluxzero.sdk.common.serialization.casting.Downcast;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.configuration.spring.ConditionalOnMissingProperty;
import io.fluxzero.sdk.configuration.spring.ConditionalOnProperty;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.ModelCommitHandlerRegistry;
import io.fluxzero.sdk.persisting.search.DefaultDocumentStore;
import io.fluxzero.sdk.persisting.search.Search;
import io.fluxzero.sdk.publishing.DefaultEventGateway;
import io.fluxzero.sdk.publishing.DefaultMetricsGateway;
import io.fluxzero.sdk.publishing.DefaultRequestHandler;
import io.fluxzero.sdk.publishing.AdhocDispatchInterceptor;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.DropProtectedData;
import io.fluxzero.sdk.scheduling.DefaultMessageScheduler;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.scheduling.SchedulingInterceptor;
import io.fluxzero.sdk.scheduling.ScheduledCommand;
import io.fluxzero.sdk.scheduling.client.LocalSchedulingClient;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.BatchInterceptor;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.DefaultTracking;
import io.fluxzero.sdk.tracking.TrackingException;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleMessage;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.LocalDispatchFilter;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import io.fluxzero.sdk.web.WebUtils;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.net.HttpCookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.CUSTOM;
import static io.fluxzero.common.MessageType.DOCUMENT;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.NOTIFICATION;
import static io.fluxzero.common.MessageType.SCHEDULE;
import static io.fluxzero.common.ObjectUtils.run;
import static io.fluxzero.common.api.Data.JSON_FORMAT;
import static io.fluxzero.common.reflection.ReflectionUtils.getCallerClass;
import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;
import static io.fluxzero.sdk.common.ClientUtils.getLocalHandlerAnnotation;
import static io.fluxzero.sdk.common.Message.asMessage;
import static io.fluxzero.sdk.web.HttpRequestMethod.isWebsocket;
import static java.util.Collections.emptyList;
import static java.util.Optional.ofNullable;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static java.util.stream.Stream.empty;

/**
 * A test harness for simulating and verifying message-driven behavior using the Fluxzero framework.
 * <p>
 * A {@code TestFixture} enables writing tests in the Given-When-Then format. It allows simulating messages, time
 * travel, and verifying resulting effects such as commands, events, errors, web requests, and system state.
 * <p>
 * The fixture operates in one of two modes:
 * <ul>
 *   <li>{@link #create(Object...)} — synchronous mode: handlers execute on the calling thread; tracked handlers retain their consumer payload/route selection and the handler and dispatch interceptors of their consumer, but not its batch interceptors, as there are no batches. As in production, they only get a message that a local handler handled when it is published, i.e. logged by the local handler</li>
 *   <li>{@link #createAsync(Object...)} — asynchronous mode: messages are dispatched and consumed across threads, closely simulating production runtime behavior</li>
 * </ul>
 * Changing the mode, enabling spies or selecting the production provider replays setup and given actions
 * in a new local fixture. Handler factories run once per fixture. Objects supplied directly, including handler
 * instances, beans, custom providers and serializers, retain their identity. Use a factory when a handler keeps
 * mutable state. Fixtures never install themselves as the global application. Finish a handler before switching
 * fixtures. A client belongs to a single fixture. Create separate fixtures with fresh clients for remote tests.
 * <p>
 * In async mode, handlers behave as they would in real deployments. This means:
 * <ul>
 *   <li>Tracked messages are processed via trackers</li>
 *   <li>Non-local handlers are scheduled and dispatched asynchronously</li>
 *   <li>Handlers annotated with {@code @LocalHandler} still execute locally (on the calling thread)</li>
 * </ul>
 * With local scheduling, consumer waiting follows accepted stored schedules, not rejected or ignored scheduling
 * attempts. Dispatch assertions still observe attempts; use active-schedule assertions to verify stored work.
 * A running schedule batch remains pending until it finishes, even if its handler reschedules or cancels the schedule.
 * <p>
 * Outbound web requests always use the fixture's in-memory request route, even when their
 * {@link io.fluxzero.sdk.web.WebRequestSettings} select native HTTP execution. This keeps registered mock endpoints
 * active. Native redirect policies are ignored rather than simulated. Configured retry counts and retryable response
 * statuses still apply, without waiting for the configured retry delay between fixture attempts.
 * <p>
 * A handler of an absolute URL with any scheme, such as {@code https://...} for a stub of an external service,
 * receives the body as that service would: the serialized payload without its Java type, so requirements declared on the
 * application's request type do not apply to it. Like an endpoint behind the proxy, it gets a JSON tree for an
 * {@code application/json} content type and bytes otherwise; typed body parameters are read from the JSON. Web request
 * expectations still compare the payload the application published.
 * <p>
 * Absolute HTTP(S) requests do not inherit an internal sender. The provider can still authenticate HTTP
 * credentials. Use {@link WebRequest#addUser(User)} to supply a sender explicitly. Relative routes and
 * WebSocket requests retain their usual sender handling.
 *
 * <p>
 * Handlers may be registered by class or by instance. In general:
 * <ul>
 *   <li>Stateless singleton handlers may be registered either by instance or class</li>
 *   <li>Handlers annotated with {@code @Stateful}, {@code @TrackSelf}, {@code @Model}, or {@code @SocketEndpoint}
 *       must be registered by <strong>class</strong> only</li>
 * </ul>
 *
 * <p>
 * JSON files may be used in any {@code givenXyz(...)} or {@code whenXyz(...)} methods. Any string argument ending in
 * {@code ".json"}, {@code ".ndjson"}, or {@code ".jsonl"} will be resolved as a resource, loaded and deserialized
 * using {@link JsonUtils}. Untyped root arrays and NDJSON resources supplied to a multi-value {@code givenXyz(...)}
 * method are expanded in source order.
 * <br> Each JSON object must include an {@code @class} declaration to indicate the object type to deserialize.
 * Registered exact and package type aliases are applied to this value before deserialization. Aliases may be
 * configured on the fixture using {@link #registerTypeAlias(String, String)} or
 * {@link #registerPackageAlias(String, String)}, or on the {@link FluxzeroBuilder} used to create it.
 * <br> JSON resources may also {@code @extends} another file to support inheritance and override behavior.
 * <p>
 * To test upcasting from an older payload revision without declaring a full {@link Data} wrapper, add an
 * {@code @revision} property. The {@code @class} value is then used as the serialized data type, {@code @revision}
 * becomes its revision, and both properties are removed from the payload before it enters the upcaster chain:
 * <pre>{@code
 * {
 *   "@class": "com.example.UserCreated",
 *   "@revision": 0,
 *   "name": "Alice"
 * }
 * }</pre>
 * A property named {@code revision} has no special meaning and remains part of the payload.
 *
 * <h2>Example 1: Issue a command and expect a result and event</h2>
 *
 * <pre>{@code
 * TestFixture fixture = TestFixture.create(new UserHandler());
 *
 * fixture.givenCommands("input/create-user.json")
 *        .whenCommand("input/update-user.json")
 *        .expectResult("expected/update-user-response.json")
 *        .expectEvents(UpdateUser.class);
 * }</pre>
 *
 * <h2>Example 2: Using predicates and class-based matchers</h2>
 *
 * <pre>{@code
 * fixture.whenCommand(new DeleteUser("userId-123"))
 *        .expectResult(r -> r instanceof SuccessResponse)
 *        .expectEvent(DeleteUser.class);
 * }</pre>
 *
 * <h2>Example 3: Asserting no side effects occurred</h2>
 *
 * <pre>{@code
 * fixture.whenCommand("input/no-op-command.json")
 *        .expectNoEvents()
 *        .expectNoResult()
 *        .expectNoErrors();
 * }</pre>
 *
 * <h2>Continuing to the next phase</h2>
 *
 * <pre>{@code
 * fixture.whenCommand("input/command-a.json")
 *        .expectResult("expected/result-a.json")
 *        .andThen()
 *        .whenCommand("input/command-b.json")
 *        .expectResult("expected/result-b.json");
 * }</pre>
 *
 * @see Given
 * @see When
 * @see Then
 * @see #create(Object...)
 * @see #createAsync(Object...)
 * @see JsonUtils
 */
@Slf4j
@Getter(AccessLevel.PACKAGE)
public class TestFixture implements Given<TestFixture>, When {
    private static Function<Fluxzero, List<?>> fixedHandlers(Object[] handlers) {
        var targets = List.of(handlers);
        return fc -> targets;
    }

    /**
     * Creates a synchronous {@code TestFixture} with the given handlers.
     * <p>
     * In synchronous mode, all messages are dispatched and handled in the same thread. Handlers are automatically
     * registered as local handlers.
     *
     * @param handlers one or more handler instances or handler classes to register
     * @return a new {@code TestFixture} instance
     */
    public static TestFixture create(Object... handlers) {
        return create(fixedHandlers(handlers));
    }

    /**
     * Creates a synchronous {@code TestFixture} using a custom {@link FluxzeroBuilder} and handlers.
     *
     * @param fluxzeroBuilder a builder for configuring the test Fluxzero instance
     * @param handlers        one or more handler instances or classes
     * @return a new {@code TestFixture}
     */
    public static TestFixture create(FluxzeroBuilder fluxzeroBuilder, Object... handlers) {
        return create(fluxzeroBuilder, fixedHandlers(handlers));
    }

    /**
     * Creates a synchronous {@code TestFixture} using a factory function to produce handlers after the {@link Fluxzero}
     * is built.
     *
     * @param handlersFactory a function that takes a {@link Fluxzero} and returns a list of handler instances
     * @return a new {@code TestFixture}
     */
    public static TestFixture create(Function<Fluxzero, List<?>> handlersFactory) {
        return new TestFixture(DefaultFluxzero::builder, handlersFactory, null,
                               true, false, false, null);
    }

    /**
     * Creates a synchronous {@code TestFixture} using a custom {@link FluxzeroBuilder} and a handler factory.
     *
     * @param fluxzeroBuilder a builder for configuring the Fluxzero instance
     * @param handlersFactory a function that takes a {@link Fluxzero} and returns a list of handler instances
     * @return a new {@code TestFixture}
     */
    public static TestFixture create(FluxzeroBuilder fluxzeroBuilder,
                                     Function<Fluxzero, List<?>> handlersFactory) {
        return new TestFixture(fluxzeroBuilder, handlersFactory, null, true);
    }

    /**
     * Creates an asynchronous {@code TestFixture} with the given handlers.
     * <p>
     * In async mode, messages are dispatched to handlers in separate threads unless they are marked with
     * {@code @LocalHandler}.
     *
     * @param handlers one or more handler instances or classes
     * @return a new {@code TestFixture}
     */
    public static TestFixture createAsync(Object... handlers) {
        return createAsync(fixedHandlers(handlers));
    }

    /**
     * Creates an asynchronous {@code TestFixture} using a custom {@link FluxzeroBuilder} and handlers.
     *
     * @param fluxzeroBuilder a builder for configuring the Fluxzero instance
     * @param handlers        one or more handler instances or classes
     * @return a new {@code TestFixture}
     */
    public static TestFixture createAsync(FluxzeroBuilder fluxzeroBuilder, Object... handlers) {
        return createAsync(fluxzeroBuilder, fixedHandlers(handlers));
    }

    /**
     * Creates an asynchronous {@code TestFixture} using a factory function to produce handlers after the
     * {@link Fluxzero} is built.
     *
     * @param handlersFactory a function that takes a {@link Fluxzero} and returns a list of handler instances
     * @return a new {@code TestFixture}
     */
    public static TestFixture createAsync(Function<Fluxzero, List<?>> handlersFactory) {
        return new TestFixture(DefaultFluxzero::builder, handlersFactory, null,
                               false, false, false, null);
    }

    /**
     * Creates an asynchronous {@code TestFixture} using a custom {@link FluxzeroBuilder} and a factory function to
     * produce handlers after the {@link Fluxzero} is built.
     *
     * @param fluxzeroBuilder a builder for configuring the Fluxzero instance
     * @param handlersFactory a function that takes a {@link Fluxzero} and returns a list of handler instances
     * @return a new {@code TestFixture}
     */
    public static TestFixture createAsync(FluxzeroBuilder fluxzeroBuilder,
                                          Function<Fluxzero, List<?>> handlersFactory) {
        return new TestFixture(fluxzeroBuilder, handlersFactory, null, false);
    }

    /**
     * Creates an asynchronous {@code TestFixture} using a custom {@link FluxzeroBuilder}, a handler factory, and a
     * preconfigured {@link Client}.
     * <p>
     * This variant allows more control over the test environment—for example, injecting a customized local or remote
     * client implementation. The fixture owns and closes this client. Use a fresh client for each fixture.
     * Only local clients can be copied automatically. For a remote fixture, create a separate fixture with
     * an independent client and namespace. If a custom builder rejects the client before taking ownership,
     * the fixture removes its monitors and leaves the supplied client open.
     *
     * @param fluxzeroBuilder builder for configuring the Fluxzero instance
     * @param client          the client to use in the test fixture
     * @param handlers        one or more handler instances or classes
     * @return a new {@code TestFixture}
     */
    public static TestFixture createAsync(FluxzeroBuilder fluxzeroBuilder, Client client,
                                          Object... handlers) {
        return new TestFixture(fluxzeroBuilder, fixedHandlers(handlers), client, false);
    }

    /**
     * Whether expectations compare published messages with their {@link ProtectData} values restored, as a handler
     * receives them (default {@code true}). Set it to {@code false}, with {@link #withProperty(String, Object)} or in
     * the test properties, to compare the messages as they are stored: with protected values removed.
     */
    public static final String RESTORE_PROTECTED_DATA_PROPERTY = "fluxzero.test.restoreProtectedData";

    /**
     * Whether a handler class that comes from test sources and has no consumer configuration of its own gets a default
     * consumer apart from the handlers of the application. The name of that consumer starts with {@code test_}. A stub
     * for an external service, or another helper handler in a test, can then share a package with the handler that
     * waits for it without the two blocking each other.
     * <p>
     * A class counts as a test class when it is loaded from a directory of compiled test classes: Maven's
     * {@code test-classes}, a Gradle source set whose name contains {@code test} such as {@code classes/java/test}, or
     * an IDE's {@code out/test} or {@code bin/test}. A class from a jar never counts. A handler with a
     * {@link io.fluxzero.sdk.tracking.Consumer} annotation or a matching {@link ConsumerConfiguration} keeps that
     * consumer.
     * <p>
     * Defaults to {@code true} from {@code fluxzero.defaults.version} {@code 2026.12.22}. Environment variable:
     * {@code FLUXZERO_TEST_ISOLATE_TEST_HANDLERS}. Set it with {@link FluxzeroBuilder#replacePropertySource} or in the
     * test properties: it is read when the fixture is created.
     */
    public static final String ISOLATE_TEST_HANDLERS_PROPERTY = "fluxzero.test.isolateTestHandlers";
    private static final LocalDate ISOLATE_TEST_HANDLERS_DEFAULTS_VERSION = LocalDate.of(2026, 12, 22);
    private static final String TEST_CONSUMER_PREFIX = "test_";
    /**
     * Replaces, for fixtures created on this thread, the rule that decides whether a handler class comes from test
     * sources. Only for the SDK's own tests, where every class is a test class.
     */
    static final ThreadLocal<Predicate<Class<?>>> testSourceOverride = new ThreadLocal<>();
    public static Duration defaultResultTimeout = Duration.ofSeconds(2L);
    private static final String SDK_PACKAGE = Fluxzero.class.getPackageName() + ".";
    private static final String HANDLING_FRAME_CLASS = GivenWhenThenInterceptor.class.getName();
    public static Duration defaultConsumerTimeout = Duration.ofSeconds(5L);
    private static final LocalDate PER_HANDLER_DEFAULTS_VERSION = LocalDate.of(2026, 5, 20);
    private static final LocalDate PER_PACKAGE_DEFAULTS_VERSION = LocalDate.of(2026, 7, 27);

    @Getter
    private final Fluxzero fluxzero;
    private final Supplier<FluxzeroBuilder> builderFactory;
    private final GivenWhenThenInterceptor interceptor;
    private Duration resultTimeout = defaultResultTimeout;
    private Duration consumerTimeout = defaultConsumerTimeout;
    private boolean warnOnPendingConsumers = true;
    private boolean ignoreErrorsInGiven;
    private boolean skipScheduleDeadlines;
    private final boolean synchronous;
    private final boolean spying;
    private final boolean productionUserProvider;
    private Registration registration = Registration.noOp();

    private final Map<ActiveConsumer, PendingConsumer> consumers = new ConcurrentHashMap<>();
    private final Map<HandlerConsumerKey, Set<ConsumerIdentity>> handlerConsumers = new ConcurrentHashMap<>();
    private final Map<HandlerConsumerKey, Set<ConsumerConfiguration>> handlerConsumerConfigurations =
            new ConcurrentHashMap<>();
    private final Set<String> requestDispatches = ConcurrentHashMap.newKeySet();
    private final Set<String> splitMessageIds = ConcurrentHashMap.newKeySet();
    private final Map<String, SplitResult> splitResults = new ConcurrentHashMap<>();
    // the position of the first result of a split event that was committed, under the ID that all results share
    private final Map<String, Integer> sharedIdParts = new ConcurrentHashMap<>();
    private final List<SplitSchedule> splitSchedules = new CopyOnWriteArrayList<>();
    private final ThreadLocal<SplitSource> splitSource = new ThreadLocal<>();
    private volatile Function<Class<?>, String> unconfiguredConsumerPrefix;
    private final Map<String, Object> unprotectedPayloads = new ConcurrentHashMap<>();
    private final Set<String> droppedProtectedData = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Deque<ActiveHandler>> activeHandlers = ThreadLocal.withInitial(ArrayDeque::new);
    private final ThreadLocal<Deque<Handling>> asyncHandlings = new ThreadLocal<>();
    private final Map<String, List<Handling>> asyncRequestWaiters = new ConcurrentHashMap<>();
    private final List<Handler<DeserializingMessage>> asyncHandlers = new CopyOnWriteArrayList<>();
    private final Queue<Object> unassignedAsyncHandlers = new ConcurrentLinkedQueue<>();
    private final Map<String, ByteArrayOutputStream> streamedWebResponses = new ConcurrentHashMap<>();
    private final Set<String> streamedWebResponsesSeen = ConcurrentHashMap.newKeySet();

    private FixtureResult fixtureResult = new FixtureResult();
    private MessageType tracedMessageType;
    private String tracedMessageTopic;
    private WebFailure webFailure;

    private record WebFailure(Throwable error, DeserializingMessage request) {}

    private final SynchronousConsumers synchronousConsumers;
    private final ThreadLocal<Boolean> describingSynchronousConsumers = new ThreadLocal<>();
    private final ThreadLocal<Object> synchronousRegistrationTarget = new ThreadLocal<>();

    private final BeanParameterResolver beanParameterResolver = new BeanParameterResolver();
    private final PropertySource basePropertySource;
    private final AtomicBoolean cleaningUp = new AtomicBoolean();
    private final Map<String, String> testProperties = new HashMap<>();
    private final List<HttpCookie> cookies = new ArrayList<>();
    private final Map<String, List<String>> headers = WebUtils.emptyHeaderMap();
    private final String observationTestId;

    private final List<ThrowingConsumer<TestFixture>> modifiers = new CopyOnWriteArrayList<>();
    private final Map<Class<?>, CompletableFuture<Void>> automaticHandlerRegistrations = new ConcurrentHashMap<>();
    private final Map<Class<?>, CompletableFuture<Void>> modelTrackedPayloadTypes = new ConcurrentHashMap<>();

    /**
     * Closes all fixtures associated with the current execution thread.
     */
    public static void shutDownActiveFixtures() {
        TestFixtureLifecycle.shutDownActiveFixtures();
    }

    protected TestFixture(FluxzeroBuilder fluxzeroBuilder,
                          Function<Fluxzero, List<?>> handlerFactory, Client client, boolean synchronous) {
        this(builderFactory(fluxzeroBuilder), handlerFactory, client, synchronous, false, false, null);
    }

    private static Supplier<FluxzeroBuilder> builderFactory(FluxzeroBuilder builder) {
        if (builder instanceof DefaultFluxzero.Builder standard) {
            return standard.snapshot();
        }
        // A custom builder without a snapshot contract can only be used once.
        return () -> {
            TestFixtureLifecycle.claim(builder, "custom builder");
            return builder;
        };
    }

    protected TestFixture(TestFixture currentFixture, boolean synchronous, boolean spying,
                          boolean productionUserProvider) {
        this(currentFixture.builderFactory, null, null, synchronous, spying,
             productionUserProvider, currentFixture);
    }

    private static Client copyClient(TestFixture source) {
        Client client = source.fluxzero.client().unwrap();
        if (client.forNamespace(null) instanceof LocalClient local) {
            return LocalClient.newInstance(local.getMessageExpiration(), local.getInitialPositionLag())
                    .forNamespace(client.namespace());
        }
        throw new IllegalStateException("Cannot isolate a copy of this client. Create a fixture with a fresh client "
                                        + "and an independent namespace.");
    }

    private TestFixture(Supplier<FluxzeroBuilder> builderFactory, Function<Fluxzero, List<?>> handlerFactory,
                        Client suppliedClient, boolean synchronous, boolean spying, boolean productionUserProvider,
                        TestFixture source) {
        FixtureFluxzero.checkNotHandling();
        Client client = suppliedClient != null ? suppliedClient
                : source == null ? LocalClient.newInstance(null) : copyClient(source);
        TestFixtureLifecycle.claim(client.unwrap(), "client");
        this.builderFactory = builderFactory;
        this.observationTestId = source == null
                ? TestFixtureObservationRecorder.currentTestId() : source.observationTestId;
        this.synchronous = synchronous;
        this.spying = spying;
        this.productionUserProvider = productionUserProvider;
        if (source != null) {
            this.testProperties.putAll(source.testProperties);
        }
        FluxzeroBuilder fluxzeroBuilder = ThreadLocalContext.Snapshot.empty().supply(builderFactory::get);
        this.basePropertySource = fluxzeroBuilder.propertySource();
        UserProvider provider = productionUserProvider ? UserProvider.defaultUserProvider
                : ofNullable(fluxzeroBuilder.userProvider()).or(() -> ofNullable(UserProvider.defaultUserProvider))
                        .map(TestUserProvider::new).orElse(null);
        this.synchronousConsumers = new SynchronousConsumers(provider);
        fluxzeroBuilder.registerUserProvider(provider);
        if (synchronous) {
            fluxzeroBuilder.disableScheduledCommandHandler();
        }
        fluxzeroBuilder.replacePropertySource(ignored -> fixturePropertySource());
        this.interceptor = new GivenWhenThenInterceptor(this);
        var dispatchInterceptor = new LowPriorityDispatchInterceptor(interceptor);
        client = trackRemoteDocumentUpdates(client);
        var monitors = monitorClientDispatch(client, dispatchInterceptor);
        Clock fixtureClock = Clock.fixed(Instant.now().truncatedTo(ChronoUnit.MILLIS), ZoneId.systemDefault());
        var configured = fluxzeroBuilder.makeApplicationInstance(false)
                .disableShutdownHook()
                .disableApplicationLifecycleMetrics()
                .addParameterResolver(beanParameterResolver)
                .addDispatchInterceptor(dispatchInterceptor)
                .addDispatchInterceptor(new FixtureDispatchInterceptor(this))
                .addDispatchInterceptor(new ExternalHttpSenderInterceptor(provider), MessageType.WEBREQUEST)
                .addDispatchInterceptor(new SenderlessRequestInterceptor(provider))
                .replaceIdentityProvider(p -> p == IdentityProvider.defaultIdentityProvider
                        ? PredictableIdentityProvider.defaultPredictableIdentityProvider() : p)
                .replaceTaskScheduler(clock -> {
                    if (clock instanceof DelegatingClock delegatingClock) {
                        delegatingClock.setDelegate(fixtureClock);
                    }
                    return new InMemoryTaskScheduler(
                            "FluxzeroTaskScheduler", clock, DirectExecutorService.newInstance(), false) {
                        @Override
                        public Registration schedule(long deadline, ThrowingRunnable task) {
                            return super.schedule(deadline, () -> {
                                try {
                                    task.run();
                                } finally {
                                    handleOtherScheduleResults(false);
                                }
                            });
                        }
                    };
                })
                .addBatchInterceptor(new HighPriorityBatchInterceptor(interceptor))
                .addHandlerInterceptor(new HighPriorityHandlerInterceptor(interceptor));
        Client fixtureClient = spying ? new SpyingClient(client) : client;
        Fluxzero built;
        try {
            built = ThreadLocalContext.Snapshot.empty().supply(() -> configured.build(fixtureClient));
        } catch (RuntimeException | Error failure) {
            try {
                if (suppliedClient == null) {
                    client.shutDown();
                } else {
                    monitors.cancel();
                }
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        this.fluxzero = new FixtureFluxzero(spying ? new SpyingFluxzero(built) : built);
        TestFixtureLifecycle.register(this);
        isolateTestHandlers();
        if (synchronous) {
            localHandlerRegistries(fluxzero).forEach(r -> r.setSelfHandlerFilter(synchronousSelfHandlerFilter()));
        }
        if (source == null) {
            withClock(fixtureClock);
            modifyFixture(fixture -> fixture.registerInitialHandlers(handlerFactory));
        } else {
            source.modifiers.forEach(this::modifyFixture);
        }
        Fluxzero.instance.set(this.fluxzero);
    }

    private void registerInitialHandlers(Function<Fluxzero, List<?>> handlerFactory) {
        List<Object> handlers = new ArrayList<>();
        if (synchronous) {
            handlers.add(new Object() {
                @HandleSchedule
                void handle(ScheduledCommand schedule) {
                    SerializedMessage command = schedule.getCommand();
                    command.setTimestamp(Fluxzero.currentTime().toEpochMilli());
                    List<Message> results = registerSplit(
                            fluxzero.serializer().deserializeMessages(Stream.of(command), MessageType.COMMAND)
                                    .map(DeserializingMessage::toMessage).toList());
                    for (int i = 0; i < results.size(); i++) {
                        Fluxzero.sendAndForgetCommand(results.size() == 1 ? results.get(i) : results.get(i).addMetadata(
                                DeserializingMessage.SPLIT_PART_METADATA_KEY, i));
                    }
                }
            });
        }
        handlers.addAll(handlerFactory.apply(fluxzero));
        doRegisterHandlers(handlers);
    }

    /*
        Modifications
     */

    private Registration monitorClientDispatch(Client client, LowPriorityDispatchInterceptor dispatchInterceptor) {
        if (!(client.getSchedulingClient() instanceof LocalSchedulingClient local)) {
            return client.monitorDispatch(dispatchInterceptor::interceptClientDispatch);
        }
        // A supplied client may have created its scheduling gateway before the fixture registered monitors.
        var dispatch = client.monitorDispatch(dispatchInterceptor::interceptClientDispatch,
                                              Arrays.stream(MessageType.values()).filter(t -> t != SCHEDULE)
                                                      .toArray(MessageType[]::new));
        var schedules = local.registerMonitor(messages -> dispatchInterceptor.interceptClientDispatch(
                SCHEDULE, null, client.namespace(), messages));
        return dispatch.merge(client.beforeShutdown(schedules::cancel)).merge(schedules);
    }

    private Client trackRemoteDocumentUpdates(Client client) {
        return client.unwrap() instanceof LocalClient ? client : new DocumentTrackingClient(client, interceptor);
    }

    void closeAfterTest() {
        cleaningUp.set(true);
        getFluxzero().execute(fc -> fc.close(true));
    }

    private PropertySource fixturePropertySource() {
        return new FixturePropertySource(testProperties, basePropertySource, cleaningUp);
    }

    private record FixturePropertySource(Map<String, String> properties, PropertySource base, AtomicBoolean cleaningUp)
            implements ApplicationProperties.FixtureSource {
        @Override
        public PropertySource withBase(PropertySource base) {
            return new FixturePropertySource(properties, base, cleaningUp);
        }

        @Override
        public String get(String name) {
            return ofNullable(properties.get(name)).or(() -> ofNullable(base.get(name)))
                    .orElse(cleaningUp.get() && DefaultRequestHandler.SHUTDOWN_TIMEOUT_PROPERTY.equals(name)
                                    ? "0"
                                    // A test may run without an encryption key; only an explicit property requires one.
                                    : ApplicationProperties.REQUIRE_ENCRYPTION_KEY_PROPERTY.equals(name)
                                    ? "false" : null);
        }
    }

    private void recordObservation(TestFixtureObservation observation) {
        TestFixtureObservationRecorder.record(observationTestId, observation);
    }

    /**
     * Sets the maximum time to wait for a response to a request in the {@code given} and {@code when} phase.
     * <p>
     * Relevant only in asynchronous mode. Defaults to 2 seconds.
     */
    public TestFixture resultTimeout(Duration resultTimeout) {
        return modifyFixture(fixture -> fixture.resultTimeout = resultTimeout);
    }

    /**
     * Sets the maximum time to wait for message consumers to finish processing during {@code given} and {@code when}.
     * <p>
     * Relevant only in asynchronous mode. Defaults to 5 seconds.
     */
    public TestFixture consumerTimeout(Duration consumerTimeout) {
        return modifyFixture(fixture -> fixture.consumerTimeout = consumerTimeout);
    }

    /**
     * Disables the warning that is logged when {@code given}/{@code when} times out while consumers are still pending.
     * <p>
     * Useful for tests that intentionally verify paused or stalled consumers.
     */
    public TestFixture suppressPendingConsumerWarning() {
        return modifyFixture(fixture -> fixture.warnOnPendingConsumers = false);
    }

    /**
     * Returns an asynchronous version of this fixture with the same state.
     */
    public TestFixture async() {
        return synchronous ? new TestFixture(this, false, spying, productionUserProvider) : this;
    }

    /**
     * Returns a synchronous version of this fixture with the same state.
     */
    public TestFixture sync() {
        return !synchronous ? new TestFixture(this, true, spying, productionUserProvider) : this;
    }

    /**
     * Returns a new test fixture with Mockito spies on all major Fluxzero components.
     * <p>
     * Handlers use the same spies exposed by {@link #getFluxzero()}, including in asynchronous fixtures.
     * Useful for verifying internal interactions, e.g. gateway or repository usage.
     */
    public TestFixture spy() {
        return spying ? this : new TestFixture(this, synchronous, true, productionUserProvider);
    }

    /**
     * Retrieves the result of the <strong>previous</strong> when-phase and casts it to the expected type. If no
     * previous result is available, {@code null} is returned.
     * <p>
     * If the previous result is a {@link Message}, the result payload will be returned.
     */
    @SuppressWarnings("unchecked")
    public <T> T previousResult() {
        FixtureResult previousResult = fixtureResult.getPreviousResult();
        return previousResult == null ? null :
                previousResult.getResult() instanceof HasMessage hm ? hm.getPayload() : (T) previousResult.getResult();
    }

    /**
     * Retrieves the result of the <strong>previous</strong> when-phase and casts it to the given type. If no previous
     * result is available, {@code null} is returned.
     * <p>
     * If the previous result is a {@link Message} but the requested type is not, the result payload will be returned.
     */
    public <T> T previousResult(Class<T> resultType) {
        FixtureResult previousResult = fixtureResult.getPreviousResult();
        if (previousResult == null) {
            return null;
        }
        if (previousResult.getResult() instanceof HasMessage hm && !Message.class.isAssignableFrom(resultType)) {
            return resultType.cast(hm.getPayload());
        }
        return resultType.cast(previousResult.getResult());
    }

    /**
     * Configures the test fixture to use the production default {@link UserProvider} instead of the test one.
     * <p>
     * By default, test fixtures use a {@link TestUserProvider}, which ensures an active user is always present (falling
     * back to the system user if no authenticated user is set).
     * <p>
     * Calling this method disables that fallback behavior and restores the actual default user provider used in
     * production (i.e., {@link UserProvider#defaultUserProvider}).
     *
     * <p>This is useful when every message of a test should be handled as in production. To send a single message
     * without a sender, pass a {@code null} user to a {@code ...ByUser} method instead; that needs no production
     * user provider.
     *
     * @return a new test fixture instance with the production user provider active
     */
    public TestFixture withProductionUserProvider() {
        return productionUserProvider ? this : new TestFixture(this, synchronous, spying, true);
    }

    /**
     * Registers one or more message handlers with the fixture.
     * <p>
     * Additional handlers may be registered after tracking has started. When extending an existing consumer, keep
     * its configuration identical; registration is not a live consumer-reconfiguration API. Late registration does
     * not rewind that consumer's position to deliver already consumed messages to the new handler.
     * Concurrent automatic discovery waits for registration to finish before dispatching that type. If registration
     * fails after installing some handlers, automatic discovery retains the failure rather than retrying partial work.
     * <p>
     * Absolute HTTP stubs use normal consumer selection, just like application endpoints. Give a blocking external
     * stub its own test consumer when it represents a separate service; the URL alone does not separate consumers.
     */
    public TestFixture registerHandlers(List<?> handlers) {
        var targets = List.copyOf(handlers);
        return modifyFixture(fixture -> fixture.doRegisterHandlers(targets));
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private void doRegisterHandlers(List<?> handlers) {
        Fluxzero fc = getFluxzero();
        if (handlers.isEmpty()) {
            return;
        }
        warnIfDuplicateHandlers(handlers);
        registerCastersOf(handlers);
        if (!synchronous) {
            unassignedAsyncHandlers.addAll(handlers);
            registerAsyncHandlers(handlers);
            return;
        }
        var scheduleAssignments = rememberConsumerAssignments(handlers);
        HandlerFilter handlerFilter = new LocalDispatchFilter(HandlerFilter.ALWAYS_HANDLE,
                (message, method, annotation, type) -> ClientUtils.getLocalHandlerAnnotation(type, method).isPresent()
                        || type.isAssignableFrom(message.getPayloadClass())
                           && !ClientUtils.isSelfTracking(message.getPayloadClass(), method));
        var localRegistration = fc.apply(f -> {
            Registration local = handlers.stream().map(h -> withSynchronousRegistrationTarget(h, () -> {
                Object target = synchronousHandler(h);
                return Stream.concat(nonScheduleLocalHandlerRegistries(f)
                                             .map(r -> r.registerHandler(target, handlerFilter)),
                                     ClientUtils.getTopics(CUSTOM, h).stream()
                                             .map(topic -> f.customGateway(topic)
                                                     .registerHandler(target, handlerFilter)))
                        .reduce(Registration::merge).orElse(Registration.noOp());
            })).reduce(Registration::merge).orElse(Registration.noOp());
            Registration schedules = scheduleLocalHandlerRegistry(f)
                    .map(s -> handlers.stream().map(h -> withSynchronousRegistrationTarget(h,
                                                           () -> s.registerHandler(synchronousHandler(h), handlerFilter)))
                            .reduce(Registration::merge).orElse(Registration.noOp()))
                    .orElse(Registration.noOp());
            registration = registration.merge(observeSynchronousConsumers(handlers));
            SchedulingInterceptor schedulingInterceptor = new SchedulingInterceptor();
            scheduleAssignments.forEach((configuration, targets) -> targets.forEach(target ->
                    schedulingInterceptor.initializePeriodicSchedules(target, configuration.getNamespace())));
            return local.merge(schedules);
        });
        registration = registration.merge(localRegistration);
    }

    @SuppressWarnings("unchecked")
    private Object synchronousHandler(Object target) {
        return target instanceof Handler<?> handler
                ? synchronousConsumers.wrap(target, (Handler<DeserializingMessage>) handler) : target;
    }

    private <T> T withSynchronousRegistrationTarget(Object target, java.util.function.Supplier<T> registration) {
        Object previous = synchronousRegistrationTarget.get();
        synchronousRegistrationTarget.set(target);
        try {
            return registration.get();
        } finally {
            if (previous == null) {
                synchronousRegistrationTarget.remove();
            } else {
                synchronousRegistrationTarget.set(previous);
            }
        }
    }

    private Registration observeSynchronousConsumers(List<?> handlers) {
        Registration result = Registration.noOp();
        describingSynchronousConsumers.set(true);
        try {
            for (MessageType type : MessageType.values()) {
                if (fluxzero.tracking(type) instanceof DefaultTracking tracking) {
                    result = result.merge(tracking.observeConsumers(fluxzero, handlers, (configuration, prepared) ->
                            synchronousConsumers.observe(fluxzero, type, configuration, prepared)));
                }
            }
            return result;
        } finally {
            describingSynchronousConsumers.remove();
        }
    }

    private static HandlerFilter synchronousSelfHandlerFilter() {
        return new LocalDispatchFilter(HandlerFilter.ALWAYS_HANDLE,
                (message, method, annotation, type) -> !ClientUtils.isSelfTracking(type, method));

    }

    private void warnIfDuplicateHandlers(List<?> handlers) {
        Map<Class<?>, Object> uniqueHandlers = new HashMap<>();
        Set<Class<?>> duplicateHandlerTypes = new HashSet<>();
        for (Object handler : handlers) {
            Class<?> handlerType = handlerType(handler);
            if (uniqueHandlers.putIfAbsent(handlerType, handler) != null) {
                duplicateHandlerTypes.add(handlerType);
            }
        }
        duplicateHandlerTypes.forEach(handlerType -> log.warn(
                "Handler of type {} is registered more than once. Please make sure this is intentional.",
                handlerType));
    }

    /**
     * Registers the {@link Upcast} and {@link Downcast} methods of the given handlers, as Spring does for its beans.
     * A class is only used when it can be instantiated without arguments; registering the same caster again has no
     * effect.
     */
    private void registerCastersOf(List<?> handlers) {
        Object[] casters = handlers.stream()
                .filter(handler -> !(handler instanceof Handler<?>))
                .filter(handler -> !(ifClass(handler) instanceof Class<?> type)
                                   || ReflectionUtils.getDefaultConstructor(type).isPresent())
                .filter(handler -> CastInspector.hasCasterMethods(handlerType(handler)))
                .toArray();
        if (casters.length > 0) {
            getFluxzero().serializer().registerCasters(casters);
        }
    }

    private void isolateTestHandlers() {
        PropertySource propertySource = fluxzero.propertySource();
        String configured = propertySource.get(ISOLATE_TEST_HANDLERS_PROPERTY);
        boolean enabled = configured != null ? Boolean.parseBoolean(configured.trim())
                : defaultsVersionAtLeast(propertySource, ISOLATE_TEST_HANDLERS_DEFAULTS_VERSION);
        if (!enabled) {
            return;
        }
        Predicate<Class<?>> override = testSourceOverride.get();
        Predicate<Class<?>> testSource = override != null ? override : TestFixture::isTestSource;
        Map<Class<?>, String> prefixes = new ConcurrentHashMap<>();
        unconfiguredConsumerPrefix = handlerType -> prefixes.computeIfAbsent(
                handlerType, type -> testSource.test(type) ? TEST_CONSUMER_PREFIX : "");
        for (MessageType type : MessageType.values()) {
            if (fluxzero.tracking(type) instanceof DefaultTracking tracking) {
                tracking.setUnconfiguredConsumerPrefix(unconfiguredConsumerPrefix);
            }
        }
    }

    /**
     * Whether the class is loaded from a directory of compiled test classes. See
     * {@link #ISOLATE_TEST_HANDLERS_PROPERTY} for the directories that count.
     */
    static boolean isTestSource(Class<?> type) {
        try {
            var codeSource = type.getProtectionDomain().getCodeSource();
            return codeSource != null && codeSource.getLocation() != null
                   && isTestOutput(codeSource.getLocation().getProtocol(), codeSource.getLocation().getPath());
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean isTestOutput(String protocol, String path) {
        if (!"file".equals(protocol) || path == null || !path.endsWith("/")) {
            return false; // a jar, or a class that is not loaded from a directory
        }
        String[] segments = path.split("/");
        if (segments.length == 0) {
            return false;
        }
        String last = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        return last.contains("test") || segments.length > 1 && segments[segments.length - 2].equals("test");
    }

    private String unconfiguredConsumerPrefix(Object handler) {
        Class<?> handlerType = unconfiguredConsumerPrefix == null ? null : ReflectionUtils.asClass(handler);
        return handlerType == null ? "" : unconfiguredConsumerPrefix.apply(handlerType);
    }

    private Class<?> handlerType(Object handler) {
        return ifClass(handler) instanceof Class<?> handlerClass ? handlerClass : handler instanceof Handler<?> h
                ? h.getTargetClass() : handler.getClass();
    }

    private Map<ConsumerConfiguration, List<Object>> rememberConsumerAssignments(List<?> handlers) {
        var mode = unconfiguredHandlerConsumerMode(fluxzero.propertySource());
        Map<ConsumerConfiguration, List<Object>> schedules = Map.of();
        for (MessageType messageType : MessageType.values()) {
            var assignments = assignHandlersToConsumers(messageType, handlers, mode);
            if (messageType == MessageType.SCHEDULE) {
                schedules = assignments;
            }
            assignments.forEach((configuration, assignedHandlers) -> assignedHandlers.forEach(handler -> {
                Class<?> handlerType = handlerType(handler);
                handlerConsumerConfigurations.computeIfAbsent(new HandlerConsumerKey(handlerType, messageType),
                                                              ignored -> ConcurrentHashMap.newKeySet())
                        .add(configuration);
                trackingTopics(messageType, handlerType).forEach(topic -> handlerConsumers
                        .computeIfAbsent(new HandlerConsumerKey(handlerType, messageType),
                                         ignored -> ConcurrentHashMap.newKeySet())
                        .add(new ConsumerIdentity(configuration.getName(), configuration.getNamespace(),
                                                  messageType, topic, configuration.getThreads())));
            }));
        }
        return schedules;
    }

    private Set<String> trackingTopics(MessageType messageType, Class<?> handlerType) {
        Set<String> topics = ClientUtils.getTopics(messageType, List.of(handlerType));
        if (!topics.isEmpty()) {
            return topics;
        }
        return switch (messageType) {
            case DOCUMENT, CUSTOM -> Set.of();
            default -> Collections.singleton(null);
        };
    }

    private Map<ConsumerConfiguration, List<Object>> assignHandlersToConsumers(
            MessageType messageType, List<?> handlers, UnconfiguredHandlerConsumerMode mode) {
        List<ConsumerConfiguration> explicitConfigurations = explicitConfigurations(messageType, handlers).toList();
        if (mode == UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER) {
            return assignHandlersToConsumers(
                    handlers, Stream.concat(explicitConfigurations.stream(),
                                            sharedDefaultConsumerConfiguration(messageType, handlers)));
        }
        List<Object> fallbackHandlers = fallbackHandlers(handlers, explicitConfigurations);
        return assignHandlersToConsumers(
                handlers, Stream.concat(explicitConfigurations.stream(),
                                        defaultConsumerConfigurations(messageType, fallbackHandlers, mode)));
    }

    private Stream<ConsumerConfiguration> explicitConfigurations(MessageType messageType, List<?> handlers) {
        return Stream.concat(
                ConsumerConfiguration.configurations(
                        handlers.stream().map(ReflectionUtils::asClass).collect(toList())),
                fluxzero.configuration().customConsumerConfigurations()
                        .getOrDefault(messageType, List.of()).stream());
    }

    private Map<ConsumerConfiguration, List<Object>> assignHandlersToConsumers(
            List<?> handlers, Stream<ConsumerConfiguration> configurations) {
        var unassignedHandlers = new ArrayList<Object>(handlers);
        var result = normalizeConfigurations(configurations, handlers).stream().map(config -> {
            var matches = unassignedHandlers.stream().filter(h -> config.getHandlerFilter().test(h)).toList();
            if (config.exclusive() && !config.conditionallyExclusive()) {
                unassignedHandlers.removeAll(matches);
            }
            return Map.entry(config, matches);
        }).collect(toMap(Entry::getKey, Entry::getValue));
        return result;
    }

    private UnconfiguredHandlerConsumerMode unconfiguredHandlerConsumerMode(PropertySource propertySource) {
        String configuredMode = propertySource.get(
                ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY);
        if (configuredMode != null) {
            return parseUnconfiguredHandlerConsumerMode(configuredMode);
        }
        if (defaultsVersionAtLeast(propertySource, PER_PACKAGE_DEFAULTS_VERSION)) {
            return UnconfiguredHandlerConsumerMode.PER_PACKAGE;
        }
        return defaultsVersionUsesPerHandlerConsumers(propertySource)
                ? UnconfiguredHandlerConsumerMode.PER_HANDLER
                : UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
    }

    private UnconfiguredHandlerConsumerMode parseUnconfiguredHandlerConsumerMode(String mode) {
        String normalized = mode.trim();
        if (ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.PER_HANDLER;
        }
        if (ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.PER_PACKAGE;
        }
        if (ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE.equalsIgnoreCase(normalized)) {
            return UnconfiguredHandlerConsumerMode.DEFAULT_APP_CONSUMER;
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Invalid unconfigured handler consumer mode",
                "Property `%s` must be `%s`, `%s` or `%s`, but found `%s`.".formatted(
                        ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                        ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE,
                        ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE,
                        ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE, mode),
                "Set a supported mode, or remove the property to derive the default from `%s`.".formatted(
                        ApplicationProperties.DEFAULTS_VERSION_PROPERTY),
                null, mode));
    }

    private boolean defaultsVersionUsesPerHandlerConsumers(PropertySource propertySource) {
        return defaultsVersionAtLeast(propertySource, PER_HANDLER_DEFAULTS_VERSION);
    }

    private boolean defaultsVersionAtLeast(
            PropertySource propertySource, LocalDate version) {
        try {
            return ApplicationProperties.defaultsVersionAtLeast(propertySource, version);
        } catch (IllegalArgumentException e) {
            throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                    "Invalid Fluxzero defaults version",
                    e.getMessage(),
                    "Set a date like `2026.05.20`, or remove the property to use compatibility defaults.",
                    null, propertySource.get(ApplicationProperties.DEFAULTS_VERSION_PROPERTY)), e);
        }
    }

    private List<Object> fallbackHandlers(List<?> handlers, Collection<ConsumerConfiguration> configurations) {
        var fallbackHandlers = new ArrayList<Object>(handlers);
        normalizeConfigurations(configurations.stream(), handlers).forEach(config -> {
            var matches = fallbackHandlers.stream().filter(h -> config.getHandlerFilter().test(h)).toList();
            if (config.exclusive() && !config.conditionallyExclusive()) {
                fallbackHandlers.removeAll(matches);
            }
        });
        return fallbackHandlers;
    }

    private Stream<ConsumerConfiguration> sharedDefaultConsumerConfiguration(MessageType messageType,
                                                                             List<?> handlers) {
        ConsumerConfiguration configuration = fluxzero.configuration().defaultConsumerConfigurations().get(messageType);
        if (configuration == null) {
            return Stream.empty();
        }
        List<String> prefixes = handlers.stream().map(this::unconfiguredConsumerPrefix)
                .filter(prefix -> !prefix.isEmpty()).distinct().toList();
        ConsumerConfiguration shared = configuration.toBuilder()
                .name(defaultApplicationConsumerName(fluxzero.client().name(), configuration.getName())).build();
        if (prefixes.isEmpty()) {
            return Stream.of(shared);
        }
        return Stream.concat(
                Stream.of(shared.toBuilder().handlerFilter(shared.getHandlerFilter().and(
                        handler -> unconfiguredConsumerPrefix(handler).isEmpty())).build()),
                prefixes.stream().map(prefix -> shared.toBuilder()
                        .name(defaultApplicationConsumerName(fluxzero.client().name(),
                                                             prefix + configuration.getName()))
                        .handlerFilter(shared.getHandlerFilter().and(
                                handler -> unconfiguredConsumerPrefix(handler).equals(prefix)))
                        .build()));
    }

    private Stream<ConsumerConfiguration> defaultConsumerConfigurations(
            MessageType messageType,
            List<Object> handlers,
            UnconfiguredHandlerConsumerMode mode) {
        if (handlers.isEmpty()) {
            return Stream.empty();
        }
        ConsumerConfiguration template = fluxzero.configuration().defaultConsumerConfigurations().get(messageType);
        if (template == null) {
            return Stream.empty();
        }
        if (mode == UnconfiguredHandlerConsumerMode.PER_PACKAGE) {
            return defaultPackageConsumerConfigurations(
                    fluxzero.client().name(), template, handlers);
        }
        List<Class<?>> handlerTypes = handlers.stream().map(ReflectionUtils::asClass).distinct().collect(toList());
        Map<String, Integer> simpleNameCounts = new HashMap<>();
        handlerTypes.stream().map(TestFixture::consumerSimpleName)
                .forEach(name -> simpleNameCounts.merge(name, 1, Integer::sum));
        return handlerTypes.stream().map(handlerType -> defaultConsumerConfiguration(
                fluxzero.client().name(), template, handlerType,
                simpleNameCounts.get(consumerSimpleName(handlerType)) > 1,
                unconfiguredConsumerPrefix(handlerType)));
    }

    private Stream<ConsumerConfiguration> defaultPackageConsumerConfigurations(
            String applicationName,
            ConsumerConfiguration template,
            List<Object> handlers) {
        record PackageConsumer(String prefix, String packageName) {
        }
        return handlers.stream()
                .filter(handler -> ReflectionUtils.asClass(handler) != null)
                .map(handler -> new PackageConsumer(unconfiguredConsumerPrefix(handler),
                                                    ReflectionUtils.asClass(handler).getPackageName()))
                .distinct()
                .map(consumer -> {
                    Predicate<Object> handlerFilter = handler -> {
                        Class<?> handlerType = ReflectionUtils.asClass(handler);
                        return handlerType != null
                               && handlerType.getPackageName().equals(consumer.packageName())
                               && unconfiguredConsumerPrefix(handler).equals(consumer.prefix());
                    };
                    String packageKey = consumer.packageName().isBlank()
                            ? "default" : consumer.packageName().replace('.', '_');
                    return template.toBuilder()
                            .name(defaultApplicationConsumerName(
                                    applicationName, consumer.prefix() + "package_" + packageKey))
                            .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                            .build();
                });
    }

    private List<ConsumerConfiguration> normalizeConfigurations(Stream<ConsumerConfiguration> configurations,
                                                               List<?> handlers) {
        return configurations
                .sorted(Comparator.comparing(ConsumerConfiguration::exclusive))
                .map(ConsumerConfiguration::ordered)
                .map(ConsumerConfiguration::substituteProperties)
                .collect(toMap(ConsumerConfiguration::getName, Function.identity(),
                               (a, b) -> mergeConfigurations(a, b, handlers), LinkedHashMap::new))
                .values().stream().toList();
    }

    private static ConsumerConfiguration mergeConfigurations(ConsumerConfiguration a, ConsumerConfiguration b,
                                                            List<?> handlers) {
        if (a.equals(b)) {
            return a.toBuilder().handlerFilter(a.getHandlerFilter().or(b.getHandlerFilter())).build();
        }
        throw new TrackingException(FluxzeroErrors.trackingConfigurationInvalid(
                "Consumer name is configured more than once",
                ("Fluxzero found multiple different consumer configurations named `%s`. "
                 + "Handler types in this registration: %s.").formatted(a.getName(), handlers.stream()
                        .map(ReflectionUtils::asClass).map(Class::getName).distinct().toList()),
                "Use unique consumer names, or make the repeated @Consumer configurations identical so "
                + "Fluxzero can merge their handler filters.",
                null, a.getName()));
    }

    private static ConsumerConfiguration defaultConsumerConfiguration(
            String applicationName, ConsumerConfiguration template, Class<?> handlerType, boolean includePackageName,
            String prefix) {
        Predicate<Object> handlerFilter = h -> ReflectionUtils.asClass(h).equals(handlerType);
        return template.toBuilder()
                .name(defaultConsumerName(applicationName, handlerType, includePackageName, prefix))
                .handlerFilter(template.getHandlerFilter().and(handlerFilter))
                .build();
    }

    private static String defaultApplicationConsumerName(String applicationName, String consumerName) {
        return applicationName == null || applicationName.isBlank() ? consumerName
                : "%s_%s".formatted(applicationName, consumerName);
    }

    private static String defaultConsumerName(String applicationName, Class<?> handlerType,
                                              boolean includePackageName, String prefix) {
        String handlerName = includePackageName ? handlerType.getName() : consumerSimpleName(handlerType);
        String sanitizedHandlerName = handlerName.replace('.', '_').replace('$', '_');
        return defaultApplicationConsumerName(applicationName, prefix + sanitizedHandlerName);
    }

    private static String consumerSimpleName(Class<?> handlerType) {
        String simpleName = handlerType.getSimpleName();
        return simpleName == null || simpleName.isBlank() ? handlerType.getName() : simpleName;
    }

    private enum UnconfiguredHandlerConsumerMode {
        DEFAULT_APP_CONSUMER,
        PER_PACKAGE,
        PER_HANDLER
    }

    protected Stream<HasLocalHandlers> localHandlerRegistries(Fluxzero fluxzero) {
        return ObjectUtils.concat(
                nonScheduleLocalHandlerRegistries(fluxzero),
                scheduleLocalHandlerRegistry(fluxzero).stream());
    }

    protected Stream<HasLocalHandlers> nonScheduleLocalHandlerRegistries(Fluxzero fluxzero) {
        return ObjectUtils.concat(
                Stream.of(
                        fluxzero.commandGateway(),
                        fluxzero.queryGateway(),
                        fluxzero.eventGateway(),
                        fluxzero.eventStore(),
                        fluxzero.errorGateway(),
                        fluxzero.webRequestGateway(),
                        fluxzero.metricsGateway()),
                fluxzero.documentStore() instanceof DefaultDocumentStore s ? Stream.of(s) : Stream.empty());
    }

    protected Optional<HasLocalHandlers> scheduleLocalHandlerRegistry(Fluxzero fluxzero) {
        return fluxzero.messageScheduler() instanceof DefaultMessageScheduler s ? Optional.of(s) : Optional.empty();
    }

    /**
     * Register additional handlers with the test fixture.
     * <p>
     * See {@link #registerHandlers(List)} for late registration and HTTP-stub consumer configuration.
     */
    public TestFixture registerHandlers(Object... handlers) {
        return registerHandlers(Arrays.asList(handlers));
    }

    /**
     * Registers {@link Upcast}/{@link Downcast} handlers for the test fixture's serializer. Objects passed as handlers
     * to {@code create(...)} or {@link #registerHandlers(List)} have their caster methods registered automatically; use
     * this method for casters that are not handlers.
     */
    public TestFixture registerCasters(Object... casterCandidates) {
        return modifyFixture(fixture -> fixture.getFluxzero().serializer().registerCasters(casterCandidates));
    }

    /**
     * Registers an exact alias for serialized type names, including {@code @class} values in JSON fixture resources.
     */
    public TestFixture registerTypeAlias(String oldType, String newType) {
        return modifyFixture(fixture -> fixture.getFluxzero().serializer().registerTypeAlias(oldType, newType));
    }

    /**
     * Registers an alias for a legacy package and all its subpackages, including {@code @class} values in JSON fixture
     * resources.
     */
    public TestFixture registerPackageAlias(String oldPackage, String newPackage) {
        return modifyFixture(
                fixture -> fixture.getFluxzero().serializer().registerPackageAlias(oldPackage, newPackage));
    }

    @Override
    public TestFixture withClock(Clock clock) {
        return modifyFixture(fixture -> fixture.setClock(clock));
    }

    @Override
    public TestFixture atFixedTime(Instant time) {
        return withClock(Clock.fixed(time, ZoneId.systemDefault()));
    }

    @Override
    public TestFixture withProperty(String name, Object value) {
        return modifyFixture(
                fixture -> fixture.testProperties.compute(name, (k, v) -> value == null ? null : value.toString()));
    }

    @Override
    public TestFixture withBean(Object bean) {
        return modifyFixture(fixture -> fixture.beanParameterResolver.registerBean(bean));
    }

    @Override
    public TestFixture ignoringErrors() {
        return modifyFixture(fixture -> fixture.ignoreErrorsInGiven = true);
    }

    @Override
    public TestFixture advanceTimeIncrementally(boolean enabled) {
        return modifyFixture(fixture -> fixture.skipScheduleDeadlines = !enabled);
    }

    protected TestFixture modifyFixture(ThrowingConsumer<TestFixture> modifier) {
        modifiers.add(modifier);
        return fluxzero.apply(fc -> {
            modifier.accept(this);
            return this;
        });
    }

    /*
        given
     */

    @Override
    public TestFixture givenCommands(Object... commands) {
        return givenRequests(MessageType.COMMAND, commands, (fixture, command) ->
                fixture.getFluxzero().commandGateway().send(command));
    }

    @Override
    public TestFixture givenCommandsByUser(Object user, Object... commands) {
        return givenRequests(MessageType.COMMAND, commands, (fixture, command) ->
                fixture.getFluxzero().commandGateway().send(fixture.addUser(fixture.getUser(user), command)));
    }

    @Override
    public TestFixture givenCustom(String topic, Object... requests) {
        return givenRequests(CUSTOM, requests, (fixture, request) ->
                fixture.getFluxzero().customGateway(topic).send(request));
    }

    @Override
    public TestFixture givenCustomByUser(Object user, String topic, Object... requests) {
        return givenRequests(CUSTOM, requests, (fixture, request) ->
                fixture.getFluxzero().customGateway(topic).send(fixture.addUser(fixture.getUser(user), request)));
    }

    private TestFixture givenRequests(MessageType messageType, Object[] requests,
                                      BiFunction<TestFixture, Message, CompletableFuture<?>> send) {
        return givenMessages(requests, (fixture, results) -> fixture.getAnswer(
                messageType, results, true, result -> send.apply(fixture, result)));
    }

    private TestFixture givenMessages(Object[] inputs, BiConsumer<TestFixture, List<Message>> dispatch) {
        Class<?> callerClass = getCallerClass();
        for (Object input : inputs) {
            givenModification(fixture -> fixture.deserializeInputs(true, false, callerClass, input)
                    .filter(results -> !results.isEmpty()).forEach(results -> dispatch.accept(fixture, results)));
        }
        return this;
    }

    @Override
    public TestFixture givenAppliedEvents(Id<?> aggregateId, Object... events) {
        return givenAppliedEvents(aggregateId.toString(), aggregateId.getType(), events);
    }

    @Override
    public TestFixture givenAppliedEvents(String aggregateId, Class<?> aggregateClass, Object... events) {
        Class<?> callerClass = getCallerClass();
        return givenModificationWithTrace(describeFixtureAction("applied events to", aggregateClass),
                                          fixture -> fixture.deserializeAndApply(
                                                  aggregateId, aggregateClass, fixture.getFluxzero(), true, callerClass,
                                                  events));
    }

    @Override
    public TestFixture givenModelEvents(String modelId, Class<?> modelClass, Object... events) {
        Class<?> callerClass = getCallerClass();
        return givenModificationWithTrace(describeFixtureAction("event-sourced model", modelClass),
                                          fixture -> fixture.deserializeAndApply(
                                                  modelId, modelClass, fixture.getFluxzero(), true, callerClass,
                                                  events));
    }

    @Override
    public TestFixture givenEvents(Object... events) {
        Class<?> callerClass = getCallerClass();
        for (Object event : events) {
            givenModification(fixture -> fixture.deserializeInputs(true, true, callerClass, event)
                    .forEach(fixture::publishGivenEvents));
        }
        return this;
    }

    private void publishGivenEvents(List<Message> results) {
        applyModelEvents(
                getFluxzero(), results, event -> hasDirectModelApply(event.getPayloadClass()),
                event -> getDispatchResult(getFluxzero().executeStoredModelEvent(event)),
                event -> getFluxzero().eventGateway().publish(event));
    }

    @Override
    public TestFixture givenMetrics(Object... metrics) {
        return givenMessages(metrics, (fixture, results) -> fixture.dispatchEach(
                MessageType.METRICS, results, metric -> fixture.getFluxzero().metricsGateway().publish(metric)));
    }

    @Override
    public TestFixture givenDocument(Object document) {
        Class<?> callerClass = getCallerClass();
        return givenModification(
                fixture -> fixture.getFluxzero().documentStore().index(fixture.parseObject(document, callerClass))
                        .get());
    }

    @Override
    public TestFixture givenDocument(Object document, Object collection) {
        return givenDocument(document, getFluxzero().identityProvider().nextTechnicalId(), collection);
    }

    @Override
    public TestFixture givenDocument(Object document, Object id, Object collection) {
        return givenDocument(document, id, collection, null);
    }

    @Override
    public TestFixture givenDocument(Object document, Object id, Object collection, Instant timestamp) {
        return givenDocument(document, id, collection, timestamp, timestamp);
    }

    @Override
    public TestFixture givenDocument(Object document, Object id, Object collection, Instant timestamp, Instant end) {
        Class<?> callerClass = getCallerClass();
        return givenModification(fixture -> fixture.getFluxzero().documentStore()
                .index(fixture.parseObject(document, callerClass), id, collection, timestamp, end).get());
    }

    @Override
    public TestFixture givenDocuments(Object collection, Object firstDocument, Object... otherDocuments) {
        Class<?> callerClass = getCallerClass();
        for (Object document : Stream.concat(Stream.of(firstDocument), Arrays.stream(otherDocuments)).toList()) {
            givenModification(fixture -> fixture.getFluxzero().documentStore()
                    .index(fixture.<Object>parseObject(document, callerClass), collection).get());
        }
        return this;
    }

    @Override
    public TestFixture givenStateful(Object stateful) {
        return givenDocument(stateful);
    }

    @Override
    public TestFixture givenSchedules(Schedule... schedules) {
        Class<?> callerClass = getCallerClass();
        return givenModification(fixture -> {
            for (Schedule schedule : Arrays.stream(schedules).filter(Objects::nonNull).toList()) {
                fixture.schedule(schedule, fixture.deserializeInput(true, callerClass, schedule), callerClass,
                                 s -> fixture.fluxzero.messageScheduler().schedule(s, false, Guarantee.STORED).get());
            }
        });
    }

    @Override
    public TestFixture givenScheduledCommands(Schedule... commands) {
        Class<?> callerClass = getCallerClass();
        return givenModification(fixture -> {
            for (Schedule command : Arrays.stream(commands).filter(Objects::nonNull).toList()) {
                List<Schedule> results = fixture.deserializeInput(true, callerClass, command);
                if (results.isEmpty()) {
                    fixture.cancelReplaced(command);
                } else {
                    Schedule first = results.size() == 1 ? results.getFirst() : withOwnParents(results.getFirst());
                    fixture.withSplitSource(
                            MessageType.COMMAND, command, results, callerClass,
                            () -> fixture.fluxzero.messageScheduler().scheduleCommand(
                                    first, false, Guarantee.STORED).get());
                }
            }
        });
    }

    @Override
    public TestFixture givenExpiredSchedules(Object... schedules) {
        TestFixture self = this;
        var classes = Arrays.stream(schedules).filter(ReflectionUtils::isClass).map(ReflectionUtils::asClass).collect(
                toSet());
        for (Class<?> c : classes) {
            if (getFluxzero().client().getSchedulingClient() instanceof LocalSchedulingClient) {
                var match = getFutureSchedules()
                        .stream().filter(s -> c.isAssignableFrom(s.getPayloadClass()))
                        .min(Comparator.comparing(Schedule::getDeadline))
                        .orElseThrow(() -> new IllegalStateException("No future schedule of type " + c + " found"));
                self = self.givenTimeAdvancedTo(match.getDeadline());
            }
        }
        List<Schedule> mappedSchedules = Arrays.stream(schedules)
                .filter(Predicate.not(ReflectionUtils::isClass))
                .map(p -> p instanceof Schedule s ? s :
                new Schedule(p, getFluxzero().identityProvider().nextTechnicalId(),
                             getCurrentTime().truncatedTo(ChronoUnit.MILLIS))).toList();
        self = self.givenSchedules(mappedSchedules.toArray(Schedule[]::new));
        var lastDeadline = mappedSchedules.stream().map(Schedule::getDeadline).max(Comparator.naturalOrder()).orElseGet(
                self::getCurrentTime);
        return self.getCurrentTime().isBefore(lastDeadline) ? givenTimeAdvancedTo(lastDeadline) : self;
    }

    @Override
    public TestFixture withCookie(HttpCookie cookie) {
        return addCookie(cookie);
    }

    @Override
    public TestFixture withoutCookies(String... names) {
        if (names.length == 0) {
            cookies.clear();
        } else {
            var namesToRemove = Arrays.asList(names);
            cookies.removeIf(cookie -> namesToRemove.contains(cookie.getName()));
        }
        return this;
    }

    @Override
    public TestFixture withHeader(String headerName, String... headerValues) {
        if (headerValues.length == 0 || (headerValues.length == 1 && headerValues[0] == null)) {
            headers.remove(headerName);
            return this;
        }
        headers.put(headerName, Arrays.asList(headerValues.clone()));
        return this;
    }

    @Override
    public TestFixture givenTimeAdvancedTo(Instant instant) {
        return givenModification(fixture -> fixture.advanceTimeTo(instant));
    }

    @Override
    public TestFixture givenElapsedTime(Duration duration) {
        return givenModification(fixture -> fixture.advanceTimeBy(duration));
    }

    @Override
    public TestFixture givenWebRequest(WebRequest webRequest) {
        Class<?> callerClass = getCallerClass();
        return givenModification(fixture -> fixture.executeWebRequest(
                fixture.deserializeInput(true, callerClass, webRequest), true));
    }

    @Override
    public TestFixture givenWebRequestByUser(Object user, WebRequest webRequest) {
        Class<?> callerClass = getCallerClass();
        return givenModification(fixture -> fixture.executeWebRequest(
                fixture.<WebRequest>deserializeInput(true, callerClass, webRequest).stream()
                        .map(request -> fixture.addUser(fixture.getUser(user), request)).toList(), true));
    }

    @Override
    public TestFixture givenPost(String path, Object payload) {
        return givenWebRequest(fluxzero.apply(fc -> WebRequest.post(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenPostByUser(Object user, String path, Object payload) {
        return givenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.post(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenPut(String path, Object payload) {
        return givenWebRequest(fluxzero.apply(fc -> WebRequest.put(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenPutByUser(Object user, String path, Object payload) {
        return givenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.put(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenPatch(String path, Object payload) {
        return givenWebRequest(fluxzero.apply(fc -> WebRequest.patch(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenPatchByUser(Object user, String path, Object payload) {
        return givenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.patch(path).payload(payload).build()));
    }

    @Override
    public TestFixture givenDelete(String path) {
        return givenWebRequest(fluxzero.apply(fc -> WebRequest.delete(path).build()));
    }

    @Override
    public TestFixture givenDeleteByUser(Object user, String path) {
        return givenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.delete(path).build()));
    }

    @Override
    public TestFixture givenGet(String path) {
        return givenWebRequest(fluxzero.apply(fc -> WebRequest.get(path).build()));
    }

    @Override
    public TestFixture givenGetByUser(Object user, String path) {
        return givenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.get(path).build()));
    }

    @Override
    public TestFixture given(ThrowingConsumer<Fluxzero> condition) {
        return givenModificationWithTrace("custom task", fixture -> condition.accept(fixture.getFluxzero()));
    }

    protected TestFixture givenModification(ThrowingConsumer<TestFixture> modifier) {
        try {
            fixtureResult.getTrace().startPhase("given");
            return modifyFixture(fixture -> {
                modifier.accept(fixture);
                fixture.waitForConsumers();
            });
        } catch (Throwable e) {
            if (ignoreErrorsInGiven) {
                log.info("Ignoring error in given:", e);
                return this;
            }
            throw new IllegalStateException(enrichFailureMessage("Failed to execute given", e), e);
        }
    }

    private TestFixture givenModificationWithTrace(String description, ThrowingConsumer<TestFixture> modifier) {
        return givenModification(fixture -> fixture.executeGivenAction(description, modifier));
    }

    private void executeGivenAction(String description, ThrowingConsumer<TestFixture> modifier) throws Exception {
        FixtureTrace.ActionScope traceScope = fixtureResult.getTrace().beginAction(description);
        Throwable error = null;
        try {
            modifier.accept(this);
        } catch (RuntimeException | Error e) {
            error = e;
            throw e;
        } catch (Exception e) {
            error = e;
            throw e;
        } finally {
            traceScope.close(null, error);
        }
    }

    /*
        when
     */

    @Override
    public Then<Object> whenCommand(Object command) {
        return whenRequest(MessageType.COMMAND, traceAll(command, MessageType.COMMAND, null),
                           (fc, message) -> fc.commandGateway().send(message));
    }

    @Override
    public Then<Object> whenCommandByUser(Object user, Object command) {
        return whenRequest(MessageType.COMMAND, traceAll(command, MessageType.COMMAND, null),
                           (fc, message) -> fc.commandGateway().send(addUser(getUser(user), message)));
    }

    @Override
    public Then<Object> whenQuery(Object query) {
        return whenRequest(MessageType.QUERY, traceAll(query, MessageType.QUERY, null),
                           (fc, message) -> fc.queryGateway().send(message));
    }

    @Override
    public Then<Object> whenQueryByUser(Object user, Object query) {
        return whenRequest(MessageType.QUERY, traceAll(query, MessageType.QUERY, null),
                           (fc, message) -> fc.queryGateway().send(addUser(getUser(user), message)));
    }

    @Override
    public Then<Object> whenCustom(String topic, Object request) {
        return whenRequest(CUSTOM, traceAll(request, CUSTOM, topic),
                           (fc, message) -> fc.customGateway(topic).send(message));
    }

    @Override
    public Then<Object> whenCustomByUser(Object user, String topic, Object request) {
        return whenRequest(CUSTOM, traceAll(request, CUSTOM, topic),
                           (fc, message) -> fc.customGateway(topic).send(addUser(getUser(user), message)));
    }

    private Then<Object> whenRequest(MessageType messageType, List<Message> results,
                                     BiFunction<Fluxzero, Message, CompletableFuture<?>> send) {
        return executeWhen(fc -> hasNoPayload(results) ? null
                : getAnswer(messageType, results, false, message -> send.apply(fc, message)));
    }

    @Override
    public Then<?> whenEvent(Object event) {
        List<Message> results = traceAll(event, EVENT, null);
        return hasNoPayload(results) ? whenNothingHappens()
                : executeWhen(fc -> {
                    try {
                        for (int i = 0; i < results.size(); i++) {
                            beginSplitResult(EVENT, results, i, i);
                            fc.eventGateway().publish(results.get(i), Guarantee.STORED).get();
                        }
                    } finally {
                        endSplitResults(results);
                    }
                    return null;
                });
    }

    @Override
    public Then<?> whenMetric(Object metric) {
        List<Message> results = traceAll(metric, MessageType.METRICS, null);
        return hasNoPayload(results) ? whenNothingHappens()
                : executeWhen(fc -> {
                    dispatchEach(MessageType.METRICS, results, message -> ((DefaultMetricsGateway) fc.metricsGateway())
                            .sendAndForget(message, Guarantee.STORED).get());
                    return null;
                });
    }

    @Override
    public Then<?> whenEventsAreApplied(String aggregateId, Class<?> aggregateClass, Object... events) {
        Class<?> callerClass = getCallerClass();
        return executeWhenWithTrace(describeFixtureAction("applying events to", aggregateClass),
                                    fc -> {
                                        deserializeAndApply(aggregateId, aggregateClass, fc, false, callerClass, events);
                                        return null;
                                    });
    }

    @Override
    public Then<?> whenModelEventsAreApplied(String modelId, Class<?> modelClass, Object... events) {
        Class<?> callerClass = getCallerClass();
        return executeWhenWithTrace(describeFixtureAction("applying events to model", modelClass),
                                    fc -> {
                                        deserializeAndApply(modelId, modelClass, fc, false, callerClass, events);
                                        return null;
                                    });
    }

    @Override
    public <R> Then<List<R>> whenSearching(Object collection, UnaryOperator<Search> searchQuery) {
        return executeWhenWithTrace(describeFixtureAction("searching", collection),
                                    fc -> searchQuery.apply(fc.documentStore().search(collection)).fetchAll());
    }

    @Override
    public Then<Object> whenWebRequest(WebRequest request) {
        return doWhenWebRequest(traceAll(request, MessageType.WEBREQUEST, null));
    }

    @Override
    public Then<Object> whenWebRequestByUser(Object user, WebRequest request) {
        List<WebRequest> results = traceAll(request, MessageType.WEBREQUEST, null);
        User sender = getUser(user);
        return doWhenWebRequest(results.stream().map(result -> addUser(sender, result)).toList());
    }

    @Override
    public Then<Object> whenPost(String path, Object payload) {
        return whenWebRequest(fluxzero.apply(fc -> WebRequest.post(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenPostByUser(Object user, String path, Object payload) {
        return whenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.post(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenPut(String path, Object payload) {
        return whenWebRequest(fluxzero.apply(fc -> WebRequest.put(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenPutByUser(Object user, String path, Object payload) {
        return whenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.put(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenPatch(String path, Object payload) {
        return whenWebRequest(fluxzero.apply(fc -> WebRequest.patch(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenPatchByUser(Object user, String path, Object payload) {
        return whenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.patch(path).payload(payload).build()));
    }

    @Override
    public Then<Object> whenDelete(String path) {
        return whenWebRequest(fluxzero.apply(fc -> WebRequest.delete(path).build()));
    }

    @Override
    public Then<Object> whenDeleteByUser(Object user, String path) {
        return whenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.delete(path).build()));
    }

    @Override
    public Then<Object> whenGet(String path) {
        return whenWebRequest(fluxzero.apply(fc -> WebRequest.get(path).build()));
    }

    @Override
    public Then<Object> whenGetByUser(Object user, String path) {
        return whenWebRequestByUser(user, fluxzero.apply(fc -> WebRequest.get(path).build()));
    }

    private Then<Object> doWhenWebRequest(List<WebRequest> results) {
        WebRequest message = results.getFirst();
        return executeWhen(fc -> {
            try {
                var response = executeWebRequest(results, false);
                if (response != null && synchronous
                    && (response.getPayload() != null || !isWebsocket(message.getMethod()))) {
                    registerWebResponse(response);
                }
                return response;
            } catch (Throwable e) {
                try {
                    if (synchronous && !isWebsocket(message.getMethod())) {
                        var mapper = fluxzero.configuration().webResponseMapper();
                        registerWebResponse(webFailure != null && webFailure.error() == e
                                ? webFailure.request().captureContext().supply(() -> mapper.map(e)) : mapper.map(e));
                    }
                } catch (Throwable ignored) {
                }
                throw e;
            } finally {
                webFailure = null;
            }
        });
    }

    @Override
    public Then<?> whenScheduleExpires(Object schedule) {
        if (ReflectionUtils.ifClass(schedule) instanceof Class<?> c) {
            if (getFluxzero().client().getSchedulingClient() instanceof LocalSchedulingClient) {
                var match = getFutureSchedules()
                        .stream().filter(s -> c.isAssignableFrom(s.getPayloadClass()))
                        .min(Comparator.comparing(Schedule::getDeadline))
                        .orElseThrow(() -> new IllegalStateException("No future schedule of type " + c + " found"));
                return whenTimeAdvancesTo(match.getDeadline());
            }
        }
        Class<?> callerClass = getCallerClass();
        List<Message> results = traceAll(schedule, SCHEDULE, null);
        return executeWhen(fc -> {
            if (results.getFirst() instanceof Schedule s) {
                schedule(schedule, results.stream().map(result -> (Schedule) result).toList(), callerClass,
                         result -> fc.messageScheduler().schedule(result));
                if (s.getDeadline().isAfter(getCurrentTime())) {
                    advanceTimeTo(s.getDeadline());
                }
            } else {
                Instant deadline = getCurrentTime().truncatedTo(ChronoUnit.MILLIS);
                String scheduleId = results.getFirst().toString();
                schedule(schedule, results.stream().map(result -> new Schedule(
                                 result.getPayload(), result.getMetadata(), result.getMessageId(),
                                 result.getTimestamp(), scheduleId, deadline)).toList(), callerClass,
                         result -> fc.messageScheduler().schedule(result));
            }
            return null;
        });
    }

    @Override
    @SneakyThrows
    public Then<?> whenTimeElapses(Duration duration) {
        return executeWhen(fc -> {
            advanceTimeBy(duration);
            return null;
        });
    }

    @Override
    public <R> Then<R> whenUpcasting(Object value) {
        Class<?> callerClass = getCallerClass();
        return executeWhenWithTrace("upcasting", fc -> upcast(value, callerClass));
    }

    @Override
    @SneakyThrows
    public Then<?> whenTimeAdvancesTo(Instant instant) {
        return executeWhen(fc -> {
            advanceTimeTo(instant);
            return null;
        });
    }

    @Override
    public Then<?> whenExecuting(ThrowingConsumer<Fluxzero> action) {
        return executeWhenWithTrace("custom task", fc -> {
            action.accept(fc);
            return null;
        });
    }

    @Override
    public <R> Then<R> whenApplying(ThrowingFunction<Fluxzero, R> action) {
        return executeWhenWithTrace("applying", action);
    }

    @Override
    public Then<?> whenNothingHappens() {
        return executeWhenWithTrace("nothing happens", fc -> null);
    }

    private <R> Then<R> executeWhen(ThrowingFunction<Fluxzero, R> action) {
        return executeWhen(null, action);
    }

    private <R> Then<R> executeWhenWithTrace(String description, ThrowingFunction<Fluxzero, R> action) {
        return executeWhen(description, action);
    }

    private <R> Then<R> executeWhen(String description, ThrowingFunction<Fluxzero, R> action) {
        return fluxzero.apply(fc -> {
            fixtureResult.getTrace().startPhase("when");
            fixtureResult.setWhenPhaseStarted(true);
            waitForConsumers();
            resetMocks();
            fixtureResult.setCollectingResults(true);
            FixtureTrace.ActionScope traceScope = description == null
                    ? null : fixtureResult.getTrace().beginAction(description);
            Object result = null;
            Throwable error = null;
            try {
                result = action.apply(fc);
                if (result instanceof CompletableFuture<?> future) {
                    result = getDispatchResult(future);
                }
            } catch (Throwable e) {
                error = e;
                registerError(e);
                result = e;
            } finally {
                if (traceScope != null) {
                    traceScope.close(result, error);
                }
            }
            fixtureResult.setResult(result);
            waitForConsumers();
            return new ResultValidator<>(this);
        });
    }

    /*
        helper
     */

    protected WebResponse executeWebRequest(WebRequest request) {
        return addCookies(getDispatchResult(getFluxzero().webRequestGateway().send(withFixtureHeaders(request))));
    }

    private WebResponse executeWebRequest(List<WebRequest> results, boolean awaitAll) {
        return results.isEmpty() ? null : results.size() == 1 ? executeWebRequest(results.getFirst())
                : addCookies(getAnswer(MessageType.WEBREQUEST, results, awaitAll,
                                       request -> getFluxzero().webRequestGateway().send(withFixtureHeaders(request))));
    }

    private WebResponse addCookies(WebResponse response) {
        response.getCookies().forEach(this::addCookie);
        return response;
    }

    private WebRequest withFixtureHeaders(WebRequest request) {
        if (isWebsocket(request.getMethod()) && !request.getMetadata().containsKey("sessionId")) {
            request = request.addMetadata("sessionId", "testSession");
        }
        if (!headers.isEmpty()) {
            request = request.toBuilder().headers(headers).build();
        }
        if (!cookies.isEmpty()) {
            var builder = request.toBuilder();
            for (HttpCookie cookie : cookies) {
                if (request.getCookie(cookie.getName()).isEmpty()) {
                    builder.cookie(cookie);
                }
            }
            request = builder.build();
        }
        return request;
    }

    protected TestFixture addCookie(HttpCookie cookie) {
        cookies.remove(cookie);
        if (!cookie.hasExpired()) {
            cookies.add((HttpCookie) cookie.clone());
        }
        return this;
    }

    protected User getUser(Object userOrId) {
        if (userOrId == null) {
            return null;
        }
        User result = userOrId instanceof User user ? user
                : fluxzero.apply(fc -> fc.userProvider().getUserById(userOrId));
        if (result == null) {
            throw new UnauthorizedException("User %s could not be provided".formatted(userOrId));
        }
        return result;
    }

    private void deserializeAndApply(String entityId, Class<?> entityClass, Fluxzero fc, boolean allowDropped,
                                     Class<?> callerClass, Object... events) {
        List<List<Message>> results = deserializeInputs(allowDropped, true, callerClass, events).toList();
        if (EntityMetadata.of(entityClass).isModel()) {
            results.forEach(split -> applyModelEvents(
                    fc, split, event -> true, event -> applyEvents(entityId, entityClass, fc, List.of(event)),
                    event -> {}));
        } else {
            applyEvents(entityId, entityClass, fc, results.stream().flatMap(List::stream).toList());
        }
    }

    /**
     * Applies the results of one upcast event to the Models of the application, each followed by the given action.
     * <p>
     * Every result of a split has the message ID of its source, but a Model commit is identified by the ID of its event.
     * Once a result is committed under the shared ID, the next ones get an ID of their own, as they would otherwise be
     * taken for a repetition. If the whole event is a repetition, no result is committed and all keep the shared ID.
     * A handler that applies a result as well uses the ID under which it is committed here.
     */
    private void applyModelEvents(Fluxzero fc, List<Message> results, Predicate<Message> applicable,
                                  Consumer<Message> apply, Consumer<Message> afterwards) {
        boolean sharedIdUsed = false;
        for (int i = 0; i < results.size(); i++) {
            Message result = results.get(i);
            String messageId = result.getMessageId();
            boolean shared = results.size() > 1 && messageId.equals(results.getFirst().getMessageId());
            if (shared) {
                waitForConsumers(); // so that a handler of the previous result does not see the Model after this one
                splitResults.remove(messageId);
            }
            if (applicable.test(result)) {
                if (!shared) {
                    apply.accept(result);
                } else if (sharedIdUsed) {
                    apply.accept(result.withMessageId(messageId + "$split-" + i));
                } else {
                    long stateIndex = modelUpdatesSince(fc, -1L, 1).getCurrentStateIndex();
                    apply.accept(result);
                    sharedIdUsed = modelUpdatesSince(fc, stateIndex, 1024).getUpdates().stream()
                            .anyMatch(update -> messageId.equals(update.getCommitId()));
                    if (sharedIdUsed) {
                        sharedIdParts.put(messageId, i);
                    }
                }
            }
            markSplitResult(EVENT, results, i, i);
            afterwards.accept(result);
        }
        endSplitResults(results);
    }

    private static TrackModelUpdatesResult modelUpdatesSince(Fluxzero fc, long stateIndex, int maxSize) {
        return fc.client().getEventStoreClient()
                .trackModelUpdates(new TrackModelUpdates(stateIndex, maxSize, 0L)).join();
    }

    protected void applyEvents(String aggregateId, Class<?> aggregateClass, Fluxzero fc, List<Message> events) {
        if (EntityMetadata.of(aggregateClass).isModel()) {
            events.stream().map(e -> e.withMetadata(e.getMetadata().with(
                            Entity.AGGREGATE_ID_METADATA_KEY, aggregateId,
                            Entity.AGGREGATE_TYPE_METADATA_KEY, aggregateClass.getName())))
                    .forEach(e -> getDispatchResult(fc.executeStoredModelEvent(e)));
            return;
        }
        fc.aggregateRepository().load(aggregateId, aggregateClass).apply(events.stream().map(
                        e -> e.withMetadata(e.getMetadata().with(
                                Entity.AGGREGATE_ID_METADATA_KEY, aggregateId,
                                Entity.AGGREGATE_TYPE_METADATA_KEY, aggregateClass.getName())))
                                                                                 .toList());
    }

    protected List<Schedule> getFutureSchedules() {
        List<Schedule> stored = getFluxzero().client().getSchedulingClient() instanceof LocalSchedulingClient local ?
                local.getFutureSchedules(getFluxzero().serializer()) : emptyList();
        if (!(getFluxzero().messageScheduler() instanceof DefaultMessageScheduler scheduler)
            || scheduler.getInMemorySchedules().isEmpty()) {
            return stored;
        }
        // schedules that local handlers keep within the application are not stored
        Instant now = getCurrentTime();
        return Stream.concat(stored.stream(), scheduler.getInMemorySchedules().stream()
                        .filter(schedule -> schedule.getDeadline().isAfter(now)))
                .sorted(Comparator.comparing(Schedule::getDeadline)).toList();
    }

    protected SerializedSchedule getSchedule(String scheduleId) {
        return getFluxzero().client().getSchedulingClient() instanceof LocalSchedulingClient local ?
                local.getSchedule(scheduleId) : null;
    }

    protected void waitForConsumers() {
        if (synchronous) {
            return;
        }
        synchronized (consumers) {
            if (!checkConsumers()) {
                try {
                    consumers.wait(consumerTimeout.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!checkConsumers() && warnOnPendingConsumers) {
                log.warn("Some consumers in the test fixture did not finish processing all messages. "
                         + "This may cause your test to fail. Waiting consumers: {}",
                         consumers.entrySet().stream()
                                 .filter(e -> !e.getValue().isEmpty())
                                 .map(e -> e.getKey() + " : " + e.getValue().messages()
                                         .map(m -> m.getPayload() == null
                                                 ? "Void" : m.getPayload().getClass().getSimpleName()).collect(
                                                 Collectors.joining(", "))).collect(toList()));
            }
        }
    }

    protected TestFixture reset() {
        resetMocks();
        var previousResult = fixtureResult;
        fixtureResult = new FixtureResult();
        tracedMessageType = null;
        tracedMessageTopic = null;
        fixtureResult.setPreviousResult(previousResult);
        return this;
    }

    ImmutableFixtureResult getFixtureResult() {
        return ImmutableFixtureResult.from(fixtureResult);
    }

    void registerWebParameter(String name, String value) {
        fixtureResult.getKnownWebParams().put(name, value);
    }

    protected void resetMocks() {
        if (spying) {
            ((SpyingClient) fluxzero.client()).resetMocks();
            ((SpyingFluxzero) ((FixtureFluxzero) fluxzero).delegate()).resetMocks();
        }
    }

    protected void advanceTimeBy(Duration duration) {
        advanceTimeTo(getCurrentTime().plus(duration));
    }

    protected void advanceTimeTo(Instant instant) {
        try (FixtureTrace.TraceScope ignored = fixtureResult.getTrace().beginTimeShift(describeTimeShift(instant))) {
            setClock(Clock.fixed(instant, ZoneId.systemDefault()));
        }
    }

    private String describeTimeShift(Instant instant) {
        Duration duration = Duration.between(getCurrentTime(), instant);
        return duration.isNegative() ? formatDuration(duration.negated()) + " moved back"
                : formatDuration(duration) + " elapsed";
    }

    private static String formatDuration(Duration duration) {
        if (duration.isZero()) {
            return "0ms";
        }
        long millis = duration.toMillis();
        if (millis == 0L) {
            return "<1ms";
        }
        long days = millis / Duration.ofDays(1).toMillis();
        millis %= Duration.ofDays(1).toMillis();
        long hours = millis / Duration.ofHours(1).toMillis();
        millis %= Duration.ofHours(1).toMillis();
        long minutes = millis / Duration.ofMinutes(1).toMillis();
        millis %= Duration.ofMinutes(1).toMillis();
        long seconds = millis / Duration.ofSeconds(1).toMillis();
        millis %= Duration.ofSeconds(1).toMillis();
        List<String> parts = new ArrayList<>();
        if (days > 0) {
            parts.add(days + "d");
        }
        if (hours > 0) {
            parts.add(hours + "h");
        }
        if (minutes > 0) {
            parts.add(minutes + "m");
        }
        if (seconds > 0) {
            parts.add(seconds + "s");
        }
        if (millis > 0) {
            parts.add(millis + "ms");
        }
        return String.join(" ", parts);
    }

    private static String describeFixtureAction(String action, Object target) {
        return target == null ? action : action + " " + describeFixtureActionTarget(target);
    }

    private static String describeFixtureActionTarget(Object target) {
        if (target instanceof Class<?> type) {
            return simpleTypeName(type);
        }
        return String.valueOf(target);
    }

    private static String simpleTypeName(Class<?> type) {
        if (type == null) {
            return "Unknown";
        }
        if (type.isArray()) {
            return simpleTypeName(type.getComponentType()) + "[]";
        }
        String simpleName = type.getSimpleName();
        return simpleName.isBlank() ? type.getName() : simpleName;
    }

    private static String describeHandlerMethod(Executable executable) {
        String parameters = Arrays.stream(executable.getParameterTypes())
                .map(TestFixture::simpleTypeName)
                .collect(Collectors.joining(", "));
        if (executable instanceof Method method) {
            return "%s(%s)".formatted(method.getName(), parameters);
        }
        return "%s(%s)".formatted(simpleTypeName(executable.getDeclaringClass()), parameters);
    }

    protected void setClock(Clock clock) {
        SchedulingClient schedulingClient = getFluxzero().client().getSchedulingClient();
        if (schedulingClient instanceof LocalSchedulingClient) {
            if (!skipScheduleDeadlines) {
                var target = clock.instant();
                Instant previousDeadline = null;
                Instant nextDeadline = getNextTaskDeadline(target);
                while (nextDeadline != null && !Objects.equals(previousDeadline, nextDeadline)) {
                    Clock nextClock = Clock.fixed(nextDeadline, ZoneId.systemDefault());
                    withClockAndSplitSchedules(nextClock);
                    previousDeadline = nextDeadline;
                    nextDeadline = getNextTaskDeadline(target);
                }
            }
            withClockAndSplitSchedules(clock);
        } else {
            withClockAndSplitSchedules(clock);
            log.warn("Could not update clock of scheduling client. Timing tests may not work.");
        }
    }

    /**
     * When time advances in a single jump, a schedule that was due before the target time is handled as if it were
     * due at the target time. A test clock only makes a schedule late by jumping over its deadline, and handlers that
     * plan their next run from the deadline would otherwise plan it in the past and run again within the same jump.
     */
    private DeserializingMessage atJumpTime(DeserializingMessage message) {
        if (!skipScheduleDeadlines || message.getMessageType() != MessageType.SCHEDULE) {
            return message;
        }
        Long index = message.getIndex();
        Instant now = getCurrentTime();
        if (index == null || !IndexUtils.timestampFromIndex(index).isBefore(now)
            || !(message.toMessage() instanceof Schedule schedule)) {
            return message;
        }
        return message.withMessage(new Schedule(schedule.getPayload(), schedule.getMetadata(), schedule.getMessageId(),
                                                schedule.getTimestamp(), schedule.getScheduleId(),
                                                now.truncatedTo(ChronoUnit.MILLIS)));
    }

    private Instant getNextTaskDeadline(Instant target) {
        if (getFluxzero().taskScheduler() instanceof InMemoryTaskScheduler scheduler) {
            return scheduler.getScheduledDeadlines().stream().filter(deadline -> !deadline.isAfter(target)).findFirst()
                    .orElse(null);
        }
        return getFutureSchedules().stream().map(Schedule::getDeadline).filter(deadline -> !deadline.isAfter(target))
                .findFirst().orElse(null);
    }

    /**
     * Returns the given captured messages as a handler receives them: with the values of {@link ProtectData}
     * properties put back. A message whose values a {@link DropProtectedData} handler dropped keeps its stored form, in
     * which those values are absent. With {@link #RESTORE_PROTECTED_DATA_PROPERTY} set to false every message is
     * returned as it was stored.
     */
    @SuppressWarnings("unchecked")
    <M extends Message> List<M> withProtectedData(List<M> messages) {
        if (messages.stream().noneMatch(this::hasRestorableData) || !restoreProtectedData()) {
            return messages;
        }
        return messages.stream().map(message -> !hasRestorableData(message) ? message
                : (M) message.withPayload(unprotectedPayloads.get(protectedDataKey(message)))).toList();
    }

    Map<String, List<Message>> withProtectedData(Map<String, List<Message>> customMessages) {
        if (customMessages.values().stream().flatMap(List::stream).noneMatch(this::hasRestorableData)
            || !restoreProtectedData()) {
            return customMessages;
        }
        Map<String, List<Message>> result = new HashMap<>();
        customMessages.forEach((topic, messages) -> result.put(topic, withProtectedData(messages)));
        return result;
    }

    private boolean hasRestorableData(Message message) {
        return hasProtectedData(message) && unprotectedPayloads.containsKey(protectedDataKey(message))
               && !droppedProtectedData.contains(protectedDataKey(message));
    }

    /** The results of a split scheduled command are sent with the same message ID, but have their own values. */
    private static String protectedDataKey(HasMessage message) {
        String part = message.getMetadata().get(DeserializingMessage.SPLIT_PART_METADATA_KEY);
        return part == null ? message.getMessageId() : message.getMessageId() + "/" + part;
    }

    private static boolean hasProtectedData(Message message) {
        return message.getMetadata().containsKey(DataProtectionInterceptor.METADATA_KEY);
    }

    /** Remembers a payload before its protected values are removed for dispatch. */
    private void rememberUnprotectedPayload(Message message) {
        Object payload = message.getPayload();
        if (payload != null && !hasProtectedData(message)
            && !ReflectionUtils.getAnnotatedProperties(payload.getClass(), ProtectData.class).isEmpty()) {
            unprotectedPayloads.put(protectedDataKey(message), payload);
        }
    }

    /**
     * Remembers the payload of a Model event, which inherits the protected-data metadata of the update it applies and
     * therefore cannot be told apart from a message whose values are already protected.
     */
    private void rememberModelEventPayload(String messageId, Object payload) {
        if (payload != null
            && !ReflectionUtils.getAnnotatedProperties(payload.getClass(), ProtectData.class).isEmpty()) {
            unprotectedPayloads.put(messageId, payload);
        }
    }

    private boolean restoreProtectedData() {
        String configured = fluxzero.propertySource().get(RESTORE_PROTECTED_DATA_PROPERTY);
        return configured == null || Boolean.parseBoolean(configured.trim());
    }

    protected void registerCommand(Message command) {
        fixtureResult.getCommands().add(command);
    }

    protected void registerQuery(Message query) {
        fixtureResult.getQueries().add(query);
    }

    protected void registerMetric(Message metric) {
        fixtureResult.getMetrics().add(metric);
    }

    protected void registerCustom(String topic, Message message) {
        fixtureResult.getCustomMessages().computeIfAbsent(topic, t -> new CopyOnWriteArrayList<>()).add(message);
    }

    protected void registerEvent(Message event) {
        fixtureResult.getEvents().add(event);
    }

    protected void registerWebRequest(Message request) {
        fixtureResult.getWebRequests().add(request);
    }

    protected void registerWebResponse(WebResponse response) {
        if (response.getMetadata().contains("function", "ack")) {
            return;
        }
        ByteArrayOutputStream body = streamedWebResponses.get(response.getMessageId());
        if (body == null) {
            fixtureResult.getWebResponses().add(response);
        } else if (streamedWebResponsesSeen.add(response.getMessageId())) {
            /*
                Publishing a streamed response reads and closes its stream. Let the test read the published body
                instead, once, as it reads the stream of a response that was not published.
             */
            fixtureResult.getWebResponses().add(response.withPayload(new LazyInputStream(() -> {
                synchronized (body) {
                    return new ByteArrayInputStream(body.toByteArray());
                }
            })));
        }
    }

    private void captureStreamedWebResponse(SerializedMessage chunk, Message response) {
        if (response.getPayload() instanceof InputStream && chunk.getData().getValue() != null) {
            ByteArrayOutputStream body = streamedWebResponses.computeIfAbsent(
                    response.getMessageId(), ignored -> new ByteArrayOutputStream());
            synchronized (body) {
                body.writeBytes(chunk.getData().getValue());
            }
        }
    }

    protected void registerSchedule(Schedule schedule) {
        fixtureResult.getSchedules().add(schedule);
    }

    protected void registerError(Throwable e) {
        fixtureResult.getErrors().addIfAbsent(e);
    }

    private ActiveHandler activeHandler(DeserializingMessage message, HandlerInvoker invoker) {
        return new ActiveHandler(
                message.getMessageId(),
                message.getPayloadClass(),
                invoker.getTargetClass(), invoker.getMethod(), invoker.isPassive(),
                message.getMessageType(), message.getTopic(), trackedConsumers(message, invoker));
    }

    private Set<ConsumerIdentity> trackedConsumers(DeserializingMessage message, HandlerInvoker invoker) {
        if (handledLocallyWithoutTracking(message, invoker)) {
            return Set.of();
        }
        return possibleConsumers(invoker.getTargetClass(), message.getMessageType()).stream()
                .filter(consumer -> Objects.equals(consumer.getTopic(), message.getTopic()))
                .collect(toSet());
    }

    private boolean handledLocallyWithoutTracking(DeserializingMessage message, HandlerInvoker invoker) {
        if (getLocalHandlerAnnotation(invoker.getTargetClass(), invoker.getMethod())
                .filter(LocalHandler::value)
                .isPresent()) {
            return true;
        }
        return invoker.getTargetClass().isAssignableFrom(message.getPayloadClass())
               && !ClientUtils.isSelfTracking(invoker.getTargetClass());
    }

    private Set<ConsumerIdentity> possibleConsumers(Class<?> handlerType, MessageType messageType) {
        HandlerConsumerKey key = new HandlerConsumerKey(handlerType, messageType);
        Set<ConsumerIdentity> result = handlerConsumers.get(key);
        if ((result == null || result.isEmpty()) && ClientUtils.isSelfTracking(handlerType)) {
            rememberConsumerAssignments(List.of(handlerType));
            result = handlerConsumers.get(key);
        }
        return result == null ? Set.of() : result;
    }

    private void assertNoSynchronousConsumerDeadlock(ActiveHandler nestedHandler) {
        if (!synchronous || !nestedHandler.getMessageType().isRequest()
            || !requestDispatches.contains(nestedHandler.getMessageId()) || nestedHandler.isPassive()
            || nestedHandler.getConsumers().isEmpty()) {
            return;
        }
        for (ActiveHandler waitingHandler : activeHandlers.get()) {
            List<ConsumerIdentity> sharedConsumers = nestedHandler.getConsumers().stream()
                    .filter(waitingHandler.getConsumers()::contains)
                    .toList();
            if (!sharedConsumers.isEmpty()) {
                throw consumerDeadlock("Synchronous TestFixture detected a production deadlock risk.",
                                       waitingHandler, nestedHandler, sharedConsumers);
            }
        }
    }

    private static IllegalStateException consumerDeadlock(String summary, ActiveHandler waitingHandler,
                                                          ActiveHandler nestedHandler,
                                                          List<ConsumerIdentity> sharedConsumers) {
        return new ConsumerDeadlockException("""
                %s

                `%s` is handling `%s` and sends `%s` while waiting for a result.
                `%s` handles that request, but both handlers may be assigned to the same consumer: %s.

                In production a consumer processes one message at a time, so the second handler cannot run \
                while the first handler is waiting.
                Put these handlers on separate consumers, or configure this TestFixture with the same \
                ConsumerConfiguration as production.""".formatted(
                summary, waitingHandler.describe(), waitingHandler.messageDescription(),
                nestedHandler.messageDescription(), nestedHandler.describe(), sharedConsumers));
    }

    private Deque<Handling> beginAsyncHandling(DeserializingMessage message, HandlerInvoker invoker) {
        Deque<Handling> handlings = asyncHandlings.get();
        if (handlings == null) {
            asyncHandlings.set(handlings = new ArrayDeque<>());
        }
        handlings.push(new Handling(message, invoker));
        return handlings;
    }

    /**
     * Reports a handler that waits for a request which only its own consumer can handle. The asynchronous fixture runs
     * real consumers, so the wait would otherwise last until the request times out. The check runs on the handler's
     * thread when it sends the request, and only for a send that blocks until the result arrives.
     * <p>
     * A handler that waits for this handler's own result is waiting as well, although it runs on another thread. The
     * fixture therefore remembers per blocking request which handlers wait for it, and includes them when the handler
     * of that request sends a blocking request in turn. For such a handler on another thread only a consumer with a
     * single thread counts: with more threads the consumer can still handle the request.
     */
    private void assertNoAsynchronousConsumerDeadlock(Message request, MessageType messageType, String topic) {
        Deque<Handling> currentHandlings = synchronous ? null : asyncHandlings.get();
        if (currentHandlings == null || currentHandlings.isEmpty() || !messageType.isRequest()
            || !senderWaitsForResult()) {
            return;
        }
        List<Handling> waitingHandlings = new ArrayList<>(currentHandlings);
        for (Handling handling : currentHandlings) {
            waitingHandlings.addAll(asyncRequestWaiters.getOrDefault(handling.message().getMessageId(), List.of()));
        }
        asyncRequestWaiters.put(request.getMessageId(), waitingHandlings);
        for (Object handler; (handler = unassignedAsyncHandlers.poll()) != null; ) {
            rememberConsumerAssignments(List.of(handler));
        }
        DeserializingMessage message = new DeserializingMessage(request, messageType, topic, fluxzero.serializer());
        for (Handler<DeserializingMessage> handler : asyncHandlers) {
            ActiveHandler nestedHandler;
            try {
                nestedHandler = handler.getInvoker(message)
                        .filter(invoker -> handles(invoker, messageType))
                        .map(invoker -> activeHandler(message, invoker)).orElse(null);
            } catch (RuntimeException ignored) {
                continue; // a handler that cannot be resolved here is not evidence of a deadlock
            }
            if (nestedHandler == null || nestedHandler.isPassive() || nestedHandler.getConsumers().isEmpty()) {
                continue;
            }
            for (int i = 0; i < waitingHandlings.size(); i++) {
                Handling waiting = waitingHandlings.get(i);
                boolean otherThread = i >= currentHandlings.size();
                ActiveHandler waitingHandler = activeHandler(waiting.message(), waiting.invoker());
                List<ConsumerIdentity> sharedConsumers = nestedHandler.getConsumers().stream()
                        .filter(waitingHandler.getConsumers()::contains)
                        .filter(consumer -> !otherThread || consumer.getThreads() <= 1)
                        .toList();
                if (!sharedConsumers.isEmpty()) {
                    throw consumerDeadlock("TestFixture detected a consumer deadlock.",
                                           waitingHandler, nestedHandler, sharedConsumers);
                }
            }
        }
    }

    /**
     * A handler answers for any message with a matching payload, whatever the message type it was created for.
     */
    private static boolean handles(HandlerInvoker invoker, MessageType messageType) {
        List<Annotation> annotations = ReflectionUtils.getMethodAnnotations(invoker.getMethod(), HandleMessage.class);
        return annotations.isEmpty() || annotations.stream()
                .map(annotation -> annotation instanceof HandleMessage handleMessage ? handleMessage
                        : annotation.annotationType().getAnnotation(HandleMessage.class))
                .anyMatch(handleMessage -> handleMessage == null || handleMessage.value() == messageType);
    }

    /**
     * Whether the request being dispatched on this thread is sent with a blocking {@code sendAndWait} method. Only the
     * frames of the current handler invocation count: an outer handler that waits says nothing about this send.
     */
    private static boolean senderWaitsForResult() {
        return StackWalker.getInstance().walk(frames -> frames
                .takeWhile(frame -> !(frame.getClassName().equals(HANDLING_FRAME_CLASS)
                                      && frame.getMethodName().contains("interceptHandling")))
                .anyMatch(frame -> frame.getMethodName().startsWith("sendAndWait")
                                   && frame.getClassName().startsWith(SDK_PACKAGE)));
    }

    private record Handling(DeserializingMessage message, HandlerInvoker invoker) {
    }

    private static class ConsumerDeadlockException extends IllegalStateException {
        ConsumerDeadlockException(String message) {
            super(message);
        }
    }

    @SneakyThrows
    @SuppressWarnings("unchecked")
    protected <R> R getDispatchResult(CompletableFuture<?> dispatchResult) {
        try {
            if (synchronous) {
                return (R) dispatchResult.get(0, MILLISECONDS);
            }
            R result = (R) dispatchResult.get(resultTimeout.toMillis(), MILLISECONDS);
            throwConsumerDeadlock();
            return result;
        } catch (ExecutionException e) {
            throwConsumerDeadlock();
            if (e.getCause() instanceof TimeoutException timeout) {
                throw enrichTimeout(timeout);
            }
            throw e.getCause();
        } catch (TimeoutException e) {
            throwConsumerDeadlock();
            throw enrichTimeout(new TimeoutException(
                    "Test fixture did not receive a dispatch result in time. "
                    + "Perhaps some messages did not have handlers?"));
        }
    }

    /**
     * In the asynchronous fixture the result of a failed handler travels back as a generic technical error, or as an
     * error response for a web request, which would hide why the handler failed. Report the deadlock itself instead.
     */
    private void throwConsumerDeadlock() {
        for (Throwable error : fixtureResult.getErrors()) {
            if (error instanceof ConsumerDeadlockException deadlock) {
                throw deadlock;
            }
        }
    }

    private TimeoutException enrichTimeout(TimeoutException timeout) {
        TimeoutException result = new TimeoutException(fixtureResult.getTrace().timeoutMessage(
                ofNullable(timeout.getMessage()).orElse("Test fixture timed out while waiting for a dispatch result")));
        result.initCause(timeout);
        return result;
    }

    private String enrichFailureMessage(String message, Throwable cause) {
        String causeMessage = cause.getMessage();
        String enriched = causeMessage == null || causeMessage.isBlank() ? message : message + ": " + causeMessage;
        return fixtureResult.getTrace().appendTo(enriched);
    }

    String renderTrace() {
        String body = renderTraceBody(fixtureResult);
        return body.isBlank() ? "" : "Test trace:" + System.lineSeparator()
                                    + System.lineSeparator() + body + System.lineSeparator();
    }

    private String renderTraceBody(FixtureResult result) {
        List<String> traces = new ArrayList<>();
        collectTraceBodies(result, traces);
        return String.join(System.lineSeparator() + "and then ", traces);
    }

    private void collectTraceBodies(FixtureResult result, List<String> traces) {
        if (result == null) {
            return;
        }
        collectTraceBodies(result.getPreviousResult(), traces);
        String trace = result.getTrace().renderBody();
        if (!trace.isBlank()) {
            traces.add(trace);
        }
    }

    void showTraceMessageType(MessageType messageType) {
        fixtureResult.getTrace().show(messageType);
    }

    void recordMissedTraceMessages(MessageType messageType, String topic, Collection<?> expectedMessages) {
        fixtureResult.getTrace().recordMissed(messageType, topic, expectedMessages);
    }

    void recordUnexpectedTraceMessages(MessageType messageType, String topic, Collection<?> unexpectedMessages) {
        fixtureResult.getTrace().recordUnexpected(messageType, topic, unexpectedMessages);
    }

    protected Stream<Message> asMessages(Class<?> callerClass, Object... messages) {
        return Arrays.stream(messages).flatMap(c -> {
            if (c == null) {
                return empty();
            }
            if (c instanceof Collection<?>) {
                return ((Collection<?>) c).stream();
            }
            if (c.getClass().isArray()) {
                return Arrays.stream((Object[]) c);
            }
            return Stream.of(c);
        }).flatMap(c -> {
            Object parsed = parseObject(c, callerClass);
            return parsed == null ? empty()
                    : parsed instanceof Collection<?> ? ((Collection<?>) parsed).stream()
                            .map(element -> parseObject(element, callerClass)).filter(Objects::nonNull)
                    : parsed.getClass().isArray() ? Arrays.stream((Object[]) parsed)
                            .map(element -> parseObject(element, callerClass)).filter(Objects::nonNull)
                    : Stream.of(parsed);
        }).map(Message::asMessage);
    }

    protected Stream<Message> asEventMessages(Class<?> callerClass, Object... events) {
        return deserializeInputs(true, true, callerClass, events).flatMap(List::stream);
    }

    /**
     * Returns the messages of each given input: several if an upcaster splits it and none if an upcaster drops it. The
     * elements of a serialized collection are messages of their own, which are optionally all created at once.
     */
    private Stream<List<Message>> deserializeInputs(boolean allowDropped, boolean createAtOnce, Class<?> callerClass,
                                                    Object... inputs) {
        return deserializeInputs(allowDropped, createAtOnce, callerClass, createAtOnce ? Integer.MAX_VALUE : 2, inputs);
    }

    /**
     * @param maxDepth how many levels of collections contain separate messages. A deeper collection is a single payload.
     */
    private Stream<List<Message>> deserializeInputs(boolean allowDropped, boolean createAtOnce, Class<?> callerClass,
                                                    int maxDepth, Object... inputs) {
        return Arrays.stream(inputs).flatMap(input -> {
            Object message = loadJsonResource(input, callerClass);
            if (message instanceof Collection<?> || message instanceof Object[]) {
                if (maxDepth == 0) {
                    return Stream.of(List.of(asMessage(message)));
                }
                Object[] elements = message instanceof Collection<?> collection
                        ? collection.toArray() : (Object[]) message;
                int elementDepth = createAtOnce ? maxDepth : message == input ? maxDepth - 1 : 0;
                return deserializeInputs(allowDropped, createAtOnce, callerClass, elementDepth, elements);
            }
            if (message instanceof SerializedObject<?> serialized) {
                List<?> results = deserializeAll(serialized, allowDropped);
                if (maxDepth == 0 && results.size() == 1) {
                    return Stream.ofNullable(results.getFirst()).map(Message::asMessage).map(List::of);
                }
                Stream<Message> messages = results.stream().flatMap(
                        result -> result instanceof Collection<?> collection ? parseElements(collection, callerClass)
                                : result instanceof Object[] array ? parseElements(Arrays.asList(array), callerClass)
                                : Stream.ofNullable(result)).map(Message::asMessage);
                return results.size() > 1 || createAtOnce ? Stream.of(registerSplit(messages.toList()))
                        : messages.map(List::of);
            }
            if (message instanceof Message envelope && !(envelope instanceof WebRequest)) {
                Object payload = loadJsonResource(envelope.getPayload(), callerClass);
                if (payload instanceof SerializedObject<?> serialized && !(serialized instanceof SerializedMessage)) {
                    return Stream.of(registerSplit(
                            withPayloads(envelope, deserializeAll(serialized, allowDropped))));
                }
                if (payload != envelope.getPayload()) {
                    return Stream.of(List.of(envelope.withPayload(payload)));
                }
            }
            return (message == input ? asMessages(callerClass, message)
                    : Stream.ofNullable(message).map(Message::asMessage)).map(List::of);
        });
    }

    /**
     * Returns the message of a single input, several with the same message ID if an upcaster splits it, or none if an
     * upcaster drops it. A resource with an array is a single payload here.
     */
    @SuppressWarnings("unchecked")
    private <M extends Message> List<M> deserializeInput(boolean allowDropped, Class<?> callerClass, Object object) {
        return fluxzero.apply(fc -> {
            Object input = object instanceof WebRequest request ? withKnownPathParameters(request) : object;
            if (isJsonBody(input)) {
                return List.of((M) asMessage(parseObject(input, callerClass)));
            }
            Message envelope = input instanceof Message message ? message : null;
            Object source = envelope == null ? input : envelope.getPayload();
            Object payload = loadJsonResource(source, callerClass);
            if (payload instanceof SerializedObject<?> serialized
                && (envelope == null || envelope instanceof Schedule || !(serialized instanceof SerializedMessage))) {
                List<?> results = deserializeAll(serialized, allowDropped);
                if (results.isEmpty()) {
                    return List.of();
                }
                if (serialized instanceof SerializedMessage) {
                    return (List<M>) registerSplit(results.stream().map(Message.class::cast).map(
                            message -> !(envelope instanceof Schedule schedule) ? message
                                    : schedule.withPayload(message.getPayload())
                                            .withMessageId(message.getMessageId())
                                            .addMetadata(message.getMetadata())).toList());
                }
                return (List<M>) registerSplit(withPayloads(
                        envelope == null ? asMessage(results.getFirst()) : envelope, results));
            }
            return List.of((M) (payload == source ? asMessage(parseObject(input, callerClass))
                    : envelope == null ? asMessage(payload) : envelope.withPayload(payload)));
        });
    }

    /** Returns a message for each of the given payloads. If there are several, they share the ID of the template. */
    private static List<Message> withPayloads(Message template, List<?> payloads) {
        return payloads.stream().map(payload -> {
            Message result = template.withPayload(payload);
            return payloads.size() == 1 ? result : result.withMessageId(template.getMessageId());
        }).toList();
    }

    /**
     * Registers the results of a message that an upcaster split, as they share its message ID.
     */
    private <M extends Message> List<M> registerSplit(List<M> results) {
        if (results.size() > 1) {
            results.forEach(result -> splitMessageIds.add(result.getMessageId()));
        }
        return results;
    }

    /**
     * Marks the next result of a split message as the one that is dispatched. In an application, a handler knows the
     * position of a result from the log. Here, handlers get it from this mark, as results are dispatched separately.
     */
    private void markSplitResult(MessageType messageType, List<? extends Message> results, int index, int part) {
        if (part > 0 || results.size() > 1) {
            String messageId = results.get(index).getMessageId();
            boolean shared = messageId.equals(results.getFirst().getMessageId());
            boolean committedAsShared = messageType == EVENT && Objects.equals(sharedIdParts.get(messageId), part);
            splitResults.put(messageId, new SplitResult(messageType, shared && !committedAsShared ? part : 0));
        }
    }

    /** Waits until the previous result of a split message is handled and marks the next one. */
    private void beginSplitResult(MessageType messageType, List<? extends Message> results, int index, int part) {
        if (results.size() > 1) {
            waitForConsumers();
        }
        markSplitResult(messageType, results, index, part);
    }

    private void endSplitResults(List<? extends Message> results) {
        if (results.stream().anyMatch(result -> splitResults.containsKey(result.getMessageId()))) {
            waitForConsumers();
            results.forEach(result -> splitResults.remove(result.getMessageId()));
        }
    }

    /** Gives a handled message its position if it is a result of a split message that this fixture dispatched. */
    private void registerSplitHandling(DeserializingMessage message) {
        if (message.getMessageType() == SCHEDULE) {
            splitSchedules.stream().filter(split -> split.matches(message.getMessageId(), message.getMetadata()))
                    .forEach(split -> split.handled = true);
        }
        SplitResult result = splitResults.isEmpty() ? null : splitResults.get(message.getMessageId());
        if (result != null && (result.messageType == message.getMessageType()
                               || result.messageType == EVENT && message.getMessageType() == NOTIFICATION)) {
            result.handled = true;
            message.setSplitPart(result.part);
        }
    }

    @RequiredArgsConstructor
    private static class SplitResult {
        private final MessageType messageType;
        private final int part;
        private volatile boolean handled;
    }

    private <M extends Message> void dispatchEach(MessageType messageType, List<M> results,
                                                  ThrowingConsumer<M> dispatch) {
        dispatchEach(messageType, results, 0, dispatch);
    }

    /**
     * Dispatches the results of one message, one at a time, like messages that are given separately. If one fails, the
     * others are still dispatched, as in an application.
     */
    @SneakyThrows
    @SuppressWarnings("unchecked")
    private <M extends Message> void dispatchEach(MessageType messageType, List<M> results, int firstPart,
                                                  ThrowingConsumer<M> dispatch) {
        Throwable failure = null;
        for (int i = 0; i < results.size(); i++) {
            beginSplitResult(messageType, results, i, firstPart + i);
            try {
                M result = results.get(i);
                // A Schedule that is sent as another type of message is not scheduled, so it must be awaited like others
                dispatch.accept(results.size() > 1 && messageType != SCHEDULE && result instanceof Schedule s
                                        ? (M) new Message(s.getPayload(), s.getMetadata(), s.getMessageId(),
                                                          s.getTimestamp()) : result);
            } catch (Throwable e) {
                failure = failure == null ? e : failure;
            }
        }
        endSplitResults(results);
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Sends the results of one request, one at a time, and returns the first answer. In an application, every result of
     * a split request has the request ID of its source. So its sender gets one answer too, while a result that nobody
     * answers goes unnoticed.
     *
     * @param awaitAll whether to fail if any result fails, instead of only the first that is answered
     */
    @SneakyThrows
    @SuppressWarnings("unchecked")
    private <M extends Message, R> R getAnswer(MessageType messageType, List<M> results, boolean awaitAll,
                                               Function<M, CompletableFuture<?>> send) {
        if (results.size() == 1) {
            return getDispatchResult(send.apply(results.getFirst()));
        }
        Map<CompletableFuture<?>, SplitResult> answers = new LinkedHashMap<>();
        dispatchEach(messageType, results, result -> {
            SplitResult splitResult = splitResults.get(result.getMessageId());
            CompletableFuture<?> answer;
            try {
                answer = send.apply(result);
            } catch (Throwable e) {
                answer = CompletableFuture.failedFuture(e);
            }
            answers.put(answer, splitResult);
        });
        List<Object> values = new ArrayList<>();
        for (Map.Entry<CompletableFuture<?>, SplitResult> entry : answers.entrySet()) {
            CompletableFuture<?> answer = entry.getKey();
            if ((entry.getValue().handled || answer.isDone()) && (values.isEmpty() || awaitAll)) {
                try {
                    values.add(getDispatchResult(answer));
                } catch (Throwable e) {
                    if (answer.isDone() || !(e instanceof TimeoutException)) {
                        throw e;
                    }
                }
            }
        }
        return values.isEmpty()
                ? getDispatchResult(CompletableFuture.anyOf(answers.keySet().toArray(CompletableFuture[]::new)))
                : (R) values.getFirst();
    }

    /**
     * Schedules one message, given as all results of the given input. A message that an upcaster splits is a single
     * schedule until it is due. So it is stored in its old form, and only split by the consumer that handles it.
     * Handlers that do not read from the log, like all of the synchronous fixture, only get the first result. The
     * others are handled right after it, unless the schedule is cancelled or replaced before it is handled.
     */
    @SneakyThrows
    private void schedule(Object input, List<Schedule> results, Class<?> callerClass,
                          ThrowingConsumer<Schedule> schedule) {
        if (results.isEmpty()) {
            cancelReplaced(input);
            return;
        }
        Schedule first = results.size() == 1 ? results.getFirst() : withOwnParents(results.getFirst());
        Throwable failure = null;
        try {
            withSplitSource(SCHEDULE, input, results, callerClass, () -> schedule.accept(first));
        } catch (Throwable e) {
            failure = e;
        }
        if (!synchronous) {
            splitSchedules.removeIf(split -> split.logged);
        }
        try {
            handleOtherScheduleResults(true);
        } catch (Throwable e) {
            failure = failure == null ? e : failure;
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** A schedule that an upcaster drops still replaces an earlier one with the same ID when it is stored. */
    private void cancelReplaced(Object dropped) {
        if (dropped instanceof Schedule schedule) {
            getFluxzero().messageScheduler().cancelSchedule(schedule.getScheduleId());
        }
    }

    /**
     * Selects the parents that the payload declares. The scheduler cannot find them itself once the schedule has its
     * old data, as it does not know which of the results to look at.
     */
    private static Schedule withOwnParents(Schedule schedule) {
        List<Object> parents = EntityMetadata.scheduleParentReferences(schedule.getPayloadClass()).stream()
                .filter(EntityMetadata.ParentReference::deleteOnParentDeletion)
                .flatMap(reference -> reference.readIds(schedule.getPayload()).stream()
                        .map(id -> (Object) reference.repositoryId(id))).toList();
        return parents.isEmpty() || schedule.getMetadata().containsKey("$scheduleParents")
                ? schedule : schedule.withParents(parents.toArray());
    }

    /**
     * Runs an action that dispatches the first result of the given input. If there are more, the message is stored with
     * the old data of the input instead. Dispatch interceptors may still change its ID or deadline, so a split schedule
     * is registered as it is stored.
     */
    @SneakyThrows
    private void withSplitSource(MessageType messageType, Object input, List<?> results, Class<?> callerClass,
                                 ThrowingRunnable action) {
        Object source = results.size() == 1
                ? null : loadJsonResource(input instanceof Message m ? m.getPayload() : input, callerClass);
        splitSource.set(new SplitSource(
                messageType, source == null ? null : withBytes((SerializedObject<?>) source).data()));
        try {
            action.run();
        } finally {
            splitSource.remove();
        }
    }

    private SerializedMessage restoreSplitSource(SerializedMessage message, Message original, MessageType messageType) {
        SplitSource source = splitSource.get();
        if (source == null || source.messageType != messageType) {
            return message;
        }
        splitSource.remove();
        // The old data still has its protected values
        SerializedMessage result = source.data == null ? message : message.withData(source.data).withMetadata(
                message.getMetadata().without(DataProtectionInterceptor.METADATA_KEY));
        if (messageType == SCHEDULE) {
            Schedule schedule = (Schedule) original;
            splitSchedules.removeIf(replaced -> replaced.schedule.getScheduleId().equals(schedule.getScheduleId()));
            if (source.data != null) {
                splitSchedules.add(new SplitSchedule(schedule, result));
            }
        }
        return result;
    }

    private void withClockAndSplitSchedules(Clock clock) {
        forgetReplacedSchedules();
        getFluxzero().withClock(clock);
        try {
            handleOtherScheduleResults(true);
        } catch (Throwable e) {
            log.error("Failed to handle a schedule", e); // like the task scheduler does for other schedules
        }
    }

    /**
     * Handles the other results of each split schedule whose first result has just been handled.
     *
     * @param handleDue whether to include each schedule that is due although no handler wanted its first result
     */
    @SneakyThrows
    private void handleOtherScheduleResults(boolean handleDue) {
        forgetReplacedSchedules();
        for (SplitSchedule split : splitSchedules) {
            Schedule first = split.schedule;
            boolean due = handleDue && !first.getDeadline().isAfter(getCurrentTime());
            if (!split.handled && !due || !splitSchedules.remove(split)) {
                continue;
            }
            if (split.handled || getStoredSchedule(split).filter(split::isStoredAs).isPresent()) {
                waitForConsumers();
                List<Schedule> others = getFluxzero().serializer()
                        .deserializeMessages(Stream.of(split.source), SCHEDULE).skip(1)
                        .map(DeserializingMessage::toMessage).map(result -> new Schedule(
                                result.getPayload(), result.getMetadata(), result.getMessageId(),
                                result.getTimestamp(), first.getScheduleId(), first.getDeadline())).toList();
                dispatchEach(SCHEDULE, others, 1, schedule ->
                        ((DefaultMessageScheduler) getFluxzero().messageScheduler()).handleLocally(schedule));
            }
        }
    }

    /** Forgets split schedules that a handler or a scheduled command has replaced by another one with the same ID. */
    private void forgetReplacedSchedules() {
        splitSchedules.removeIf(split -> !split.handled && getStoredSchedule(split)
                .filter(current -> !split.isStoredAs(current)).isPresent());
    }

    /** Returns the schedule as it is stored, or as the scheduler keeps it in memory for a local handler. */
    private Optional<Object> getStoredSchedule(SplitSchedule split) {
        String scheduleId = split.schedule.getScheduleId();
        return ((DefaultMessageScheduler) getFluxzero().messageScheduler()).getInMemorySchedules().stream()
                .filter(schedule -> schedule.getScheduleId().equals(scheduleId)).<Object>map(schedule -> schedule)
                .findFirst().or(() -> Optional.ofNullable(
                        getFluxzero().client().getSchedulingClient().getSchedule(scheduleId)));
    }

    /** The message that is being dispatched, with its old data if it is the first result of a split. */
    private record SplitSource(MessageType messageType, Data<byte[]> data) {
    }

    @RequiredArgsConstructor
    private static class SplitSchedule {
        private final Schedule schedule;
        private final SerializedMessage source;
        private volatile boolean logged;
        private volatile boolean handled;

        /** The same message may be scheduled more than once, so its ID alone is not enough. */
        private boolean matches(String messageId, Metadata metadata) {
            return source.getMessageId().equals(messageId)
                   && Objects.equals(source.getMetadata().get(Schedule.scheduleIdMetadataKey),
                                     metadata.get(Schedule.scheduleIdMetadataKey));
        }

        /** A schedule in memory has the first result, a stored one has the old data. A replacement has neither. */
        private boolean isStoredAs(Object current) {
            return current instanceof SerializedSchedule serialized
                    ? serialized.getMessage().getMessageId().equals(source.getMessageId())
                      && serialized.getMessage().getData().equals(source.getData())
                    : current.equals(schedule.withMetadata(source.getMetadata()));
        }
    }

    private static boolean hasNoPayload(List<Message> results) {
        return results.stream().allMatch(result -> result.getPayload() == null);
    }

    private Stream<Object> parseElements(Collection<?> elements, Class<?> callerClass) {
        return elements.stream().map(element -> parseObject(element, callerClass)).filter(Objects::nonNull);
    }

    @SuppressWarnings("unchecked")
    private <T> T upcast(Object value, Class<?> callerClass) {
        Object source = loadJsonResource(value, callerClass);
        if (!(source instanceof SerializedObject<?> serialized)) {
            return source == value ? parseObject(source, callerClass) : (T) source;
        }
        List<?> results = deserializeAll(serialized, false);
        return (T) (results.size() == 1 ? results.getFirst()
                : results.stream().map(result -> result instanceof Message m ? m.getPayload() : result).toList());
    }

    /**
     * Upcasts and deserializes the given object to all its results: messages for a serialized message, else payloads.
     */
    @SuppressWarnings("unchecked")
    private List<?> deserializeAll(SerializedObject<?> serialized, boolean allowDropped) {
        var serializer = fluxzero.serializer();
        List<?> results;
        if (serialized instanceof SerializedMessage source) {
            results = serializer.deserializeMessages(Stream.of(source), EVENT).map(DeserializingMessage::toMessage)
                    .map(message -> synchronous ? synchronousConsumers.remember(source, message) : message).toList();
        } else {
            results = serializer.deserialize(Stream.of(withBytes(serialized)), UnknownTypeStrategy.FAIL)
                    .map(DeserializingObject::getPayload).toList();
        }
        if (results.isEmpty() && !allowDropped) {
            throw new DeserializationException("An upcaster dropped the %s with revision %s".formatted(
                    serialized.getType(), serialized.getRevision()));
        }
        return results;
    }

    @SuppressWarnings("unchecked")
    private SerializedObject<byte[]> withBytes(SerializedObject<?> serialized) {
        return serialized.data().getValue() instanceof byte[]
                ? (SerializedObject<byte[]>) serialized : fluxzero.serializer().normalize(serialized);
    }

    /**
     * Returns the messages of the input of the when phase: several with the same message ID if an upcaster splits it.
     */
    private <M extends Message> List<M> traceAll(Object object, MessageType messageType, String topic) {
        List<M> results = deserializeInput(false, getCallerClass(), object);
        traceMessages(results, messageType, topic);
        return results;
    }

    @SuppressWarnings("unchecked")
    protected <M extends Message> M trace(Object object) {
        return trace(object, null, null);
    }

    @SuppressWarnings("unchecked")
    protected <M extends Message> M trace(Object object, MessageType messageType, String topic) {
        Class<?> callerClass = getCallerClass();
        M result = (M) fluxzero.apply(fc -> asMessage(parseObject(object, callerClass)));
        traceMessages(List.of(result), messageType, topic);
        return result;
    }

    /**
     * Marks the given messages, which share a message ID, as the input of the when phase.
     */
    private void traceMessages(List<? extends Message> messages, MessageType messageType, String topic) {
        if (!synchronous) {
            messages.forEach(this::registerAutomaticHandler);
        }
        fixtureResult.setTracedMessage(messages.getFirst());
        tracedMessageType = messageType;
        tracedMessageTopic = topic;
    }

    protected void registerAutomaticHandler(Message message) {
        if (message == null || message.getPayload() == null) {
            return;
        }
        Class<?> payloadClass = message.getPayloadClass();
        var registered = automaticHandlerRegistrations.get(payloadClass);
        if (registered != null && registered.isDone() && !registered.isCompletedExceptionally()) {
            // Discovery is already complete; repeated member commands need not rescan all registered Models.
            return;
        }
        boolean automaticHandler = ClientUtils.isSelfTracking(payloadClass)
                                   || hasAutomaticModelHandler(payloadClass)
                                   || appliesToMemberOfRegisteredModel(payloadClass);
        if (automaticHandler && matchesTrackSelfConditions(payloadClass)) {
            var existing = automaticRegistration(payloadClass);
            if (existing != null && existing.isDone()) {
                existing.join();
                return;
            }
            synchronized (automaticHandlerRegistrations) {
                existing = automaticRegistration(payloadClass);
                if (existing == null) {
                    registerAsyncHandlers(List.of(payloadClass));
                } else if (existing.isDone()) {
                    existing.join();
                }
                // An incomplete registration under this reentrant lock belongs to this thread's initializer.
            }
        }
    }

    /**
     * Returns the registration that already tracks the given payload class: its own, or that of a Model whose method
     * names a supertype of it. The latter only stands in for a payload without handlers of its own to install.
     */
    private CompletableFuture<Void> automaticRegistration(Class<?> payloadClass) {
        var existing = automaticHandlerRegistrations.get(payloadClass);
        if (existing != null || modelTrackedPayloadTypes.isEmpty() || ClientUtils.isSelfTracking(payloadClass)) {
            return existing;
        }
        for (Map.Entry<Class<?>, CompletableFuture<Void>> entry : modelTrackedPayloadTypes.entrySet()) {
            if (entry.getKey().isAssignableFrom(payloadClass)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private void registerAsyncHandlers(List<?> handlers) {
        synchronized (automaticHandlerRegistrations) {
            var completion = new CompletableFuture<Void>();
            // A registered Model already tracks the payloads its own methods name, including their subtypes;
            // discovering such a payload at dispatch must not install a second handler for it.
            handlers.stream().map(this::handlerType).forEach(type -> {
                automaticHandlerRegistrations.putIfAbsent(type, completion);
                ModelCommitHandlerRegistry.trackedPayloadTypes(type, HandlerFilter.ALWAYS_HANDLE).forEach(tracked -> {
                    automaticHandlerRegistrations.putIfAbsent(tracked, completion);
                    modelTrackedPayloadTypes.putIfAbsent(tracked, completion);
                });
            });
            try {
                registration = registration.merge(synchronous ? observeSynchronousConsumers(handlers)
                                                             : fluxzero.registerHandlers(handlers));
                completion.complete(null);
            } catch (RuntimeException | Error e) {
                // Registration may already have installed some handlers. Do not retry and install duplicates.
                completion.completeExceptionally(e);
                throw e;
            }
        }
    }

    private static boolean hasDirectModelApply(Class<?> payloadClass) {
        return EntityMetadata.of(payloadClass).handlerMethods().stream()
                .anyMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.APPLY
                                     && !handler.targetModelTypes().isEmpty());
    }

    /**
     * A command that returns a member and addresses its owner with an untyped ID is handled when that owner is
     * registered, as in an application and in the synchronous fixture.
     */
    private boolean appliesToMemberOfRegisteredModel(Class<?> payloadClass) {
        if (EntityMetadata.of(payloadClass).applyMethods().isEmpty()) {
            return false;
        }
        List<Class<?>> models = automaticHandlerRegistrations.keySet().stream()
                .filter(type -> EntityMetadata.of(type).isModel()).toList();
        return ModelCommitHandlerRegistry.declaresMemberApply(payloadClass, models);
    }

    static boolean hasAutomaticModelHandler(Class<?> payloadClass) {
        return EntityMetadata.of(payloadClass).handlerMethods().stream()
                .anyMatch(handler -> handler.kind() == EntityMetadata.HandlerKind.INTERCEPT_APPLY
                                     || handler.kind() == EntityMetadata.HandlerKind.APPLY
                                        && (handler.hasApplyResult() || handler.unsupportedApplyResult()))
               || ModelCommitHandlerRegistry.declaresMemberApply(payloadClass);
    }

    private boolean matchesTrackSelfConditions(Class<?> payloadClass) {
        ConditionalOnProperty conditionalOnProperty =
                ReflectionUtils.getTypeAnnotation(payloadClass, ConditionalOnProperty.class);
        if (conditionalOnProperty != null) {
            String value = fluxzero.propertySource().get(conditionalOnProperty.value());
            if (value == null || !value.matches(conditionalOnProperty.pattern())) {
                return false;
            }
        }
        ConditionalOnMissingProperty conditionalOnMissingProperty =
                ReflectionUtils.getTypeAnnotation(payloadClass, ConditionalOnMissingProperty.class);
        if (conditionalOnMissingProperty != null) {
            String value = fluxzero.propertySource().get(conditionalOnMissingProperty.value());
            return value == null || value.isEmpty();
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    protected <M extends Message> M addUser(User user, M value) {
        Class<?> callerClass = getCallerClass();
        return (M) fluxzero.apply(fc -> asMessage(parseObject(value, callerClass)).addUser(user));
    }

    @SuppressWarnings("unchecked")
    protected <T> T parseObject(Object object, Class<?> callerClass) {
        if (object instanceof WebRequest request) {
            object = withKnownPathParameters(request);
        }
        if (isJsonBody(object)) {
            WebRequest message = (WebRequest) object;
            return (T) message.toBuilder().payload(JsonUtils.fromFile(callerClass, message.getPayload(), JsonNode.class))
                    .clearHeader("Content-Type").contentType(JSON_FORMAT).build();
        }
        if (object instanceof Message message) {
            return (T) message.withPayload(parseObject(message.getPayload(), callerClass));
        }
        object = loadJsonResource(object, callerClass);
        if (object instanceof SerializedMessage s) {
            Message message = fluxzero.serializer().deserializeMessage(s, EVENT).toMessage();
            object = synchronous ? synchronousConsumers.remember(s, message) : message;
        } else if (object instanceof SerializedObject<?> s) {
            object = fluxzero.serializer().deserialize(withBytes(s));
        }
        return (T) object;
    }

    private static boolean isJsonBody(Object object) {
        return object instanceof WebRequest request
               && request.getPayload() instanceof String payload && payload.endsWith(".json");
    }

    private WebRequest withKnownPathParameters(WebRequest request) {
        if (!WebUtils.hasPathParameter(request.getPath())) {
            return request;
        }
        String replacementUrl = request.getPath();
        var webParams = fixtureResult.getKnownWebParams();
        for (Map.Entry<String, String> entry : webParams.entrySet()) {
            replacementUrl = WebUtils.replacePathParameter(replacementUrl, entry.getKey(), entry.getValue());
        }
        var remaining = WebUtils.extractPathParameters(replacementUrl);
        if (remaining.size() > 1) {
            throw new IllegalStateException("Multiple path parameters are unknown: %s ".formatted(remaining));
        }
        if (remaining.size() == 1) {
            String value = lastResultValue().map(Object::toString).orElseThrow(
                    () -> new IllegalStateException(
                            "Path parameters is unknown: %s ".formatted(remaining.getFirst())));
            replacementUrl = WebUtils.replacePathParameter(replacementUrl, remaining.getFirst(), value);
            webParams.put(remaining.getFirst(), value);
        }
        return request.toBuilder().url(replacementUrl).build();
    }

    private Object loadJsonResource(Object object, Class<?> callerClass) {
        return object instanceof String resource && isJsonResource(resource)
                ? JsonUtils.fromFileWithTypeMapper(callerClass, resource, fluxzero.serializer()::resolveTypeName)
                : object;
    }

    private static boolean isJsonResource(String value) {
        return value.endsWith(".json") || value.endsWith(".ndjson") || value.endsWith(".jsonl");
    }

    protected Optional<Object> lastResultValue() {
        if (fixtureResult.getPreviousResult() != null && fixtureResult.getPreviousResult()
                .getResult() instanceof Object v) {
            var value = v instanceof WebResponse r ? r.getPayload() instanceof Object rv ? rv : null : v;
            return ofNullable(value);
        }
        return Optional.empty();
    }

    /*
        The record of a schedule that a logging local handler handled is published right away, under an ID of its
        own. It is awaited like any published message, not like a schedule that may still be cancelled or replaced.
     */
    private static boolean isLoggedLocally(Schedule schedule) {
        return schedule.getMetadata().containsKey(Schedule.loggedLocallyMetadataKey);
    }

    protected boolean checkConsumers() {
        if (synchronous) {
            return true;
        }
        synchronized (consumers) {
            //either all consumer messages have been processed (aka removed), or they're schedules firing in the future
            if (consumers.values().stream().allMatch(c -> c.runningScheduleBatches == 0 && c.messages().allMatch(
                    m -> {
                        if (m instanceof Schedule s && !isLoggedLocally(s)) {
                            //ensure schedule isn't canceled or expired
                            var currentSchedule = getSchedule(s.getScheduleId());
                            return currentSchedule == null || Instant.ofEpochMilli(currentSchedule.getTimestamp())
                                    .isAfter(getCurrentTime());
                        }
                        return false;
                    }))) {
                consumers.notifyAll();
                return true;
            }
        }
        return false;
    }

    @AllArgsConstructor
    protected static class GivenWhenThenInterceptor {
        private final TestFixture testFixture;

        private final List<Schedule> publishedSchedules = new CopyOnWriteArrayList<>();
        private final Map<ScheduleInputKey, SerializedMessage> scheduleInputs = new ConcurrentHashMap<>();

        private record ScheduleInputKey(String namespace, String scheduleId) {}
        /*
            Counts for each message how often the SDK reported its dispatch minus how often the client reported that it
            was stored. The results of a message that is split by an upcaster share an ID, so each of them counts. Any
            other message with the same ID is the same message, for example a request that is retried, and counts once.
         */
        private final Map<InterceptedMessage, Integer> unstoredDispatches = new ConcurrentHashMap<>();
        /*
            A message that local handling kept local is never published, so no consumer will handle it. Stop waiting
            for it rather than until the consumer timeout.
         */
        private void completeLocalDispatch(Message message, boolean published) {
            if (published || testFixture.synchronous || message == null) {
                return;
            }
            synchronized (testFixture.consumers) {
                testFixture.consumers.values().forEach(consumer -> consumer.removeMessage(message.getMessageId()));
                testFixture.checkConsumers();
            }
        }

        /**
         * Updates the count of the given message and returns the previous one: positive if the SDK was ahead, negative if
         * the client was.
         */
        private int countDispatch(InterceptedMessage key, int change) {
            AtomicInteger previous = new AtomicInteger();
            unstoredDispatches.compute(key, (k, count) -> {
                previous.set(count == null ? 0 : count);
                int updated = previous.get() + change;
                return updated == 0 ? null : isSplitResult(key.messageId()) ? updated : Integer.signum(updated);
            });
            return previous.get();
        }

        private boolean isSplitResult(String messageId) {
            return testFixture.splitMessageIds.contains(messageId);
        }

        protected void interceptClientDispatch(MessageType messageType, String topic,
                                               String namespace, List<SerializedMessage> messages) {
            for (SerializedMessage serializedMessage : messages) {
                InterceptedMessage key = new InterceptedMessage(
                        messageType, topic, serializedMessage.getMessageId());
                try {
                    if (messageType == SCHEDULE) {
                        testFixture.splitSchedules.stream()
                                .filter(split -> split.matches(serializedMessage.getMessageId(),
                                                               serializedMessage.getMetadata()))
                                .forEach(split -> split.logged = true);
                        String scheduleId = serializedMessage.getMetadata().get(Schedule.scheduleIdMetadataKey);
                        if (scheduleId != null) {
                            scheduleInputs.put(new ScheduleInputKey(namespace, scheduleId), serializedMessage);
                        }
                    }
                    if (messageType == DOCUMENT) {
                        testFixture.fluxzero.serializer().deserializeMessages(Stream.of(serializedMessage), DOCUMENT)
                                .forEach(message -> monitorDispatch(
                                        new PendingDocument(message.toMessage(), serializedMessage),
                                        DOCUMENT, topic, namespace, false,
                                        serializedMessage.getSegment(), serializedMessage.getIndex()));
                        continue;
                    }
                    List<DeserializingMessage> results = null;
                    if (tracksStoredSchedules(messageType, namespace)) {
                        results = deserializeAll(serializedMessage, messageType);
                        // Local schedule monitors report only accepted writes, unlike SDK dispatch attempts.
                        // A rejected lifetime or ignored ifAbsent must not replace accepted pending work.
                        results.forEach(result -> registerPendingMessage(
                                result.toMessage(), messageType, topic, namespace,
                                serializedMessage.getSegment(), serializedMessage.getIndex()));
                        recordStoredPosition(messageType, topic, namespace, serializedMessage);
                    }
                    int previousCount = countDispatch(key, -1);
                    if (previousCount > 0) {
                        if (results == null) {
                            recordStoredPosition(messageType, topic, namespace, serializedMessage);
                        }
                        continue;
                    }
                    if (previousCount < 0 && !isSplitResult(key.messageId())) {
                        continue;
                    }
                    try {
                        if (results == null) {
                            results = deserializeAll(serializedMessage, messageType);
                        }
                        results.forEach(result -> monitorStoredDispatch(result, messageType, topic, namespace));
                    } catch (Exception e) {
                        countDispatch(key, 1);
                        throw e;
                    }
                    recordStoredPosition(messageType, topic, namespace, serializedMessage);
                } catch (Exception ignored) {
                    log.warn("Failed to intercept a published message. This may cause your test to fail.");
                }
            }
        }

        private List<DeserializingMessage> deserializeAll(SerializedMessage message, MessageType messageType) {
            return testFixture.fluxzero.serializer().deserializeMessages(Stream.of(message), messageType).toList();
        }

        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return message;
        }

        public void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                    boolean request) {
            monitorDispatch(message, messageType, topic, namespace, request, false);
        }

        public void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                    boolean request, boolean localOnly) {
            if (messageType == DOCUMENT) {
                monitorDispatch(message, messageType, topic, namespace, request, null, null, localOnly);
                return;
            }
            InterceptedMessage key = new InterceptedMessage(messageType, topic, message.getMessageId());
            int previousCount = countDispatch(key, 1);
            if (previousCount < 0 || previousCount > 0 && !isSplitResult(key.messageId())) {
                return; // already monitored
            }
            monitorDispatch(message, messageType, topic, namespace, request, null, null, localOnly);
        }

        private void monitorStoredDispatch(DeserializingMessage message, MessageType messageType, String topic,
                                           String namespace) {
            SerializedMessage serializedMessage = message.getSerializedObject();
            monitorDispatch(message.toMessage(), messageType, topic, namespace, false,
                            serializedMessage.getSegment(), serializedMessage.getIndex());
        }

        private void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                     boolean request, Integer segment, Long index) {
            monitorDispatch(message, messageType, topic, namespace, request, segment, index, false);
        }

        private void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                     boolean request, Integer segment, Long index, boolean localOnly) {
            if (request && !localOnly) {
                testFixture.assertNoAsynchronousConsumerDeadlock(message, messageType, topic);
            }
            testFixture.fixtureResult.getTrace().monitorDispatch(message, messageType, topic, namespace);
            testFixture.recordObservation(TestFixtureObservation.dispatch(message, messageType, topic, namespace));
            if (!localOnly) {
                testFixture.registerAutomaticHandler(message);
            }
            if (request && testFixture.synchronous
                && (testFixture.activeHandlers.get().isEmpty() || senderWaitsForResult())) {
                // a handler that sends a request and returns its future does not occupy its consumer
                testFixture.requestDispatches.add(message.getMessageId());
            }

            if (!localOnly && !tracksStoredSchedules(messageType, namespace)) {
                registerPendingMessage(message, messageType, topic, namespace, segment, index);
            }

            if (captureMessage(message, messageType, topic)) {
                switch (messageType) {
                    case COMMAND -> testFixture.registerCommand(message);
                    case QUERY -> testFixture.registerQuery(message);
                    case EVENT -> testFixture.registerEvent(message);
                    case SCHEDULE -> testFixture.registerSchedule((Schedule) message);
                    case WEBREQUEST -> testFixture.registerWebRequest(message);
                    case WEBRESPONSE -> testFixture.registerWebResponse((WebResponse) message);
                    case METRICS -> testFixture.registerMetric(message);
                    case CUSTOM -> testFixture.registerCustom(topic, message);
                }
            }
        }

        private boolean tracksStoredSchedules(MessageType messageType, String namespace) {
            return messageType == SCHEDULE
                   && Objects.equals(namespace, testFixture.fluxzero.client().namespace())
                   && testFixture.fluxzero.client().getSchedulingClient() instanceof LocalSchedulingClient;
        }

        private void registerPendingMessage(Message message, MessageType messageType, String topic, String namespace,
                                            Integer segment, Long index) {
            if (messageType == SCHEDULE) {
                addMessage(publishedSchedules, (Schedule) message);
            }

            synchronized (testFixture.consumers) {
                testFixture.consumers.entrySet().stream()
                        .filter(t -> {
                            var consumer = t.getKey();
                            String consumerNamespace = effectiveNamespace(consumer.getConfiguration());
                            return (

                                    //message type and topic match
                                    ((consumer.getMessageType() == messageType
                                      && Objects.equals(consumer.getTopic(), topic))
                                     || (consumer.getMessageType() == NOTIFICATION && messageType == EVENT))

                                    //type filter matches
                                    && ofNullable(consumer.getConfiguration().getTypeFilter())
                                            .map(f -> message.getPayload().getClass().getName().matches(f))
                                            .orElse(true)

                                    //namespace matches
                                    && Objects.equals(consumerNamespace, namespace)

                            );
                        }).forEach(e -> e.getValue().add(message, segment, index));
            }
        }

        public void monitorDocumentDispatch(SerializedDocument document) {
            try {
                SerializedMessage message = new SerializedMessage(
                        document.getDocument(), Metadata.of("$start", document.getTimestamp(), "$end",
                                                            document.getEnd()),
                        document.getId(), document.getTimestamp());
                monitorDispatch(new PendingDocument(
                                        testFixture.fluxzero.serializer().deserializeMessage(message, DOCUMENT).toMessage(),
                                        document),
                                DOCUMENT, document.getCollection(), testFixture.fluxzero.client().namespace(), false);
            } catch (Exception e) {
                log.warn("Failed to monitor an indexed document. This may cause your test to fail.", e);
            }
        }

        public void cancelDocumentDispatch(List<SerializedDocument> documents) {
            Set<SerializedDocument> cancelled = Collections.newSetFromMap(new IdentityHashMap<>());
            cancelled.addAll(documents);
            synchronized (testFixture.consumers) {
                testFixture.consumers.forEach((consumer, pending) -> {
                    if (consumer.getMessageType() == DOCUMENT) {
                        pending.removeIf(message -> message instanceof PendingDocument document
                                                    && cancelled.contains(document.document));
                    }
                });
                testFixture.checkConsumers();
            }
        }

        protected Boolean captureMessage(Message message, MessageType messageType, String topic) {
            return testFixture.fixtureResult.isCollectingResults()
                   && ofNullable(testFixture.fixtureResult.getTracedMessage())
                           .map(t -> !Objects.equals(t.getMessageId(), message.getMessageId())
                                     || testFixture.tracedMessageType != null
                                        && (messageType != testFixture.tracedMessageType
                                            || !Objects.equals(topic, testFixture.tracedMessageTopic)))
                           .orElse(true);
        }

        protected <T extends Message> void addMessage(List<T> messages, T message) {
            if (message instanceof Schedule) {
                messages.removeIf(m -> m instanceof Schedule && ((Schedule) m).getScheduleId()
                        .equals(((Schedule) message).getScheduleId()));
            }
            messages.add(message);
        }

        public Consumer<MessageBatch> intercept(Consumer<MessageBatch> consumer, Tracker tracker) {
            var key = new ActiveConsumer(tracker.getConfiguration(), tracker.getMessageType(), tracker.getTopic());
            PendingConsumer pending;
            synchronized (testFixture.consumers) {
                pending = testFixture.consumers.computeIfAbsent(key,
                        c -> new PendingConsumer((c.getMessageType() == SCHEDULE
                                ? publishedSchedules : Collections.<Message>emptyList()).stream().filter(
                                        m -> ofNullable(c.getConfiguration().getTypeFilter())
                                                .map(f -> m.getPayload().getClass()
                                                        .getName().matches(f)).orElse(true))
                                        .filter(m -> {
                                            var blueprint = c.getConfiguration().getConsumerBlueprint();
                                            var original = scheduleInputs.get(new ScheduleInputKey(
                                                    effectiveNamespace(c.getConfiguration()), ((Schedule) m).getScheduleId()));
                                            return blueprint == null || original == null
                                                   || !Objects.equals(original.getMessageId(), m.getMessageId())
                                                   || blueprint.mayHandle(original);
                                        }).toList()));
                if (tracker.getMessageType() == SCHEDULE) {
                    pending.registerScheduleWorker(tracker);
                    return batch -> processScheduleBatch(consumer, key, pending, batch);
                }
            }
            return b -> {
                Map<PendingConsumer, Set<Message>> completedDocuments = key.getMessageType() == DOCUMENT
                        ? new IdentityHashMap<>() : Collections.emptyMap();
                if (key.getMessageType() == DOCUMENT) {
                    synchronized (testFixture.consumers) {
                        testFixture.consumers.forEach((c, candidate) -> {
                            if (c.getMessageType() == DOCUMENT && Objects.equals(c.getTopic(), key.getTopic())
                                && Objects.equals(effectiveNamespace(c.getConfiguration()),
                                                  effectiveNamespace(key.getConfiguration()))) {
                                List<SerializedMessage> completed = candidate == pending ? b.getMessages()
                                        : b.getMessages().stream().filter(m -> isOutsideBounds(
                                                c.getConfiguration(), m.getIndex())).toList();
                                completedDocuments.put(candidate, completedDocuments(candidate.messages().toList(), completed));
                            }
                        });
                    }
                }
                consumer.accept(b);
                synchronized (testFixture.consumers) {
                    if (key.getMessageType() == DOCUMENT) {
                        completedDocuments.forEach((candidate, completed) -> {
                            if (candidate == pending) {
                                candidate.completeDocuments(b, completed);
                            } else {
                                candidate.removeIf(completed::contains);
                            }
                        });
                        testFixture.checkConsumers();
                        return;
                    }
                    completeBatch(key, pending, b);
                    testFixture.checkConsumers();
                }
            };
        }

        private void processScheduleBatch(Consumer<MessageBatch> consumer, ActiveConsumer key,
                                          PendingConsumer pending, MessageBatch batch) {
            synchronized (testFixture.consumers) {
                pending.runningScheduleBatches++;
            }
            boolean completed = false;
            try {
                consumer.accept(batch);
                completed = true;
            } finally {
                synchronized (testFixture.consumers) {
                    pending.runningScheduleBatches--;
                    if (pending.isScheduleConsumerStopped()) {
                        testFixture.consumers.remove(key, pending);
                    }
                    if (completed) {
                        completeBatch(key, pending, batch);
                    }
                    testFixture.checkConsumers();
                }
            }
        }

        private void completeBatch(ActiveConsumer key, PendingConsumer pending, MessageBatch batch) {
            batch.getMessages().forEach(m -> testFixture.consumers.entrySet().stream()
                    .filter(e -> e.getKey().getMessageType() == key.getMessageType()
                                 && Objects.equals(e.getKey().getTopic(), key.getTopic())
                                 && isOutsideBounds(e.getKey().getConfiguration(), m.getIndex()))
                    .forEach(e -> e.getValue().removeMessage(m.getMessageId(), m.getIndex())));
            pending.complete(batch);
        }

        private void recordStoredPosition(MessageType messageType, String topic, String namespace,
                                          SerializedMessage message) {
            synchronized (testFixture.consumers) {
                boolean excluded = false;
                for (var entry : testFixture.consumers.entrySet()) {
                    if ((entry.getKey().getMessageType() != messageType
                         && !(entry.getKey().getMessageType() == NOTIFICATION && messageType == EVENT))
                        || !Objects.equals(entry.getKey().getTopic(), topic)
                        || !Objects.equals(effectiveNamespace(entry.getKey().getConfiguration()), namespace)) {
                        continue;
                    }
                    var blueprint = entry.getKey().getConfiguration().getConsumerBlueprint();
                    if (blueprint != null && !blueprint.mayHandle(message)) {
                        // A filtered read may stay open: no batch acknowledgement will arrive for this input.
                        entry.getValue().removeMessage(message.getMessageId(), message.getIndex());
                        excluded = true;
                    } else {
                        entry.getValue().recordStoredPosition(
                                message.getMessageId(), message.getSegment(), message.getIndex());
                    }
                }
                if (excluded) {
                    testFixture.checkConsumers();
                }
            }
        }

        private String effectiveNamespace(ConsumerConfiguration configuration) {
            return ofNullable(configuration.getNamespace())
                    .orElseGet(() -> testFixture.getFluxzero().client().namespace());
        }

        private Set<Message> completedDocuments(List<Message> pending, List<SerializedMessage> batch) {
            Set<Message> result = Collections.newSetFromMap(new IdentityHashMap<>());
            Map<String, List<PendingDocument>> byId = new HashMap<>();
            pending.forEach(message -> {
                if (message instanceof PendingDocument document) {
                    byId.computeIfAbsent(message.getMessageId(), ignored -> new ArrayList<>()).add(document);
                }
            });
            for (SerializedMessage processed : batch) {
                List<Message> revisions = new ArrayList<>();
                for (PendingDocument document : byId.getOrDefault(processed.getMessageId(), List.of())) {
                    if (document.stored != null && document.stored.getIndex() != null
                        && processed.getIndex() != null) {
                        if (document.stored.getIndex() <= processed.getIndex()) {
                            result.add(document);
                        }
                    } else {
                        revisions.add(document);
                        if (Objects.equals(document.document == null ? document.stored.getData()
                                                   : document.document.getDocument(), processed.getData())
                            && Objects.equals(document.getMetadata().get("$start"),
                                              processed.getMetadata().get("$start"))
                            && Objects.equals(document.getMetadata().get("$end"),
                                              processed.getMetadata().get("$end"))) {
                            // Document streams may coalesce older revisions. Only claim revisions visible before
                            // handling starts, through the revision actually returned in this batch.
                            result.addAll(revisions);
                        }
                    }
                }
            }
            return result;
        }

        private boolean isOutsideBounds(ConsumerConfiguration configuration, Long index) {
            return index != null && ((configuration.getMinIndex() != null && index < configuration.getMinIndex())
                                     || (configuration.getMaxIndexExclusive() != null
                                         && index >= configuration.getMaxIndexExclusive()));
        }

        public Function<DeserializingMessage, Object> interceptHandling(
                Function<DeserializingMessage, Object> function, HandlerInvoker invoker) {
            return received -> testFixture.fluxzero.apply(ignored -> {
                DeserializingMessage m = testFixture.atJumpTime(received);
                testFixture.registerSplitHandling(m);
                ActiveHandler activeHandler = testFixture.synchronous ? testFixture.activeHandler(m, invoker) : null;
                Deque<ActiveHandler> activeHandlers = null;
                Deque<Handling> asyncHandlings = testFixture.synchronous ? null : testFixture.beginAsyncHandling(m, invoker);
                if (activeHandler != null) {
                    testFixture.assertNoSynchronousConsumerDeadlock(activeHandler);
                    activeHandlers = testFixture.activeHandlers.get();
                    activeHandlers.push(activeHandler);
                }
                try {
                    if (m.containsMetadata(DataProtectionInterceptor.METADATA_KEY)) {
                        m.putContext(DataProtectionInterceptor.DropObserver.class,
                                     id -> testFixture.droppedProtectedData.add(protectedDataKey(m)));
                    }
                    testFixture.recordObservation(TestFixtureObservation.handling(m, invoker));
                    var traceScope = testFixture.fixtureResult.getTrace().beginHandling(m, invoker);
                    Object result = null;
                    Throwable error = null;
                    try {
                        result = TestUserProvider.whileHandling(testFixture.fluxzero.userProvider(), m,
                                                               () -> function.apply(m));
                        return result;
                    } catch (Throwable e) {
                        error = e;
                        if (testFixture.synchronous && testFixture.tracedMessageType == MessageType.WEBREQUEST
                            && m.getMessageType() == MessageType.WEBREQUEST) {
                            testFixture.webFailure = new WebFailure(e, m);
                        }
                        if (!CommitAttempt.isRepeated(e)) { testFixture.registerError(e); }
                        throw e;
                    } finally {
                        traceScope.close(result, error);
                        if (error == null) {
                            // A Model change may still be rejected when it is committed, after the handler returned
                            var deferred = Invocation.deferredResult();
                            (deferred == null ? Invocation.resultPublicationBarrier(m) : deferred).whenComplete(
                                    (outcome, failure) -> traceScope.failAfterwards(failure));
                        }
                        if (
                                m.getMessageType().isRequest()
                                && Tracker.current().map(Tracker::getMessageBatch)
                                        .map(batch -> batch.getMessages().stream()
                                                .noneMatch(bm -> bm.getMessageId().equals(m.getMessageId())))
                                        .orElse(true)
                                && getLocalHandlerAnnotation(
                                        invoker.getTargetClass(), invoker.getMethod())
                                        .map(l -> !l.logMessage()).orElse(true)
                        ) {
                            synchronized (testFixture.consumers) {
                                testFixture.consumers.entrySet().stream()
                                        .filter(t -> t.getKey().getMessageType() == m.getMessageType())
                                        .forEach(e -> e.getValue().removeMessage(m.getMessageId()));
                            }
                            testFixture.checkConsumers();
                        }
                    }
                } finally {
                    if (asyncHandlings != null) {
                        asyncHandlings.pop();
                        if (asyncHandlings.isEmpty()) {
                            testFixture.asyncHandlings.remove();
                        }
                    }
                    if (activeHandlers != null) {
                        activeHandlers.pop();
                        if (activeHandlers.isEmpty()) {
                            testFixture.activeHandlers.remove();
                        }
                    }
                }
            });
        }

        public void shutdown(Tracker tracker) {
            synchronized (testFixture.consumers) {
                var key = new ActiveConsumer(tracker.getConfiguration(), tracker.getMessageType(), tracker.getTopic());
                if (tracker.getMessageType() == SCHEDULE) {
                    var pending = testFixture.consumers.get(key);
                    if (pending == null || !pending.scheduleWorkers.remove(tracker) || !pending.isScheduleConsumerStopped()) {
                        return;
                    }
                }
                testFixture.consumers.remove(key);
            }
            testFixture.checkConsumers();
        }

        private record InterceptedMessage(MessageType messageType, String topic, String messageId) {
        }
    }

    private static final class PendingDocument extends Message {
        private final SerializedDocument document;
        private final SerializedMessage stored;

        private PendingDocument(Message message, SerializedDocument document) {
            super(message.getPayload(), message.getMetadata(), message.getMessageId(), message.getTimestamp());
            this.document = document;
            this.stored = null;
        }

        private PendingDocument(Message message, SerializedMessage stored) {
            super(message.getPayload(), message.getMetadata(), message.getMessageId(), message.getTimestamp());
            this.document = null;
            this.stored = stored;
        }
    }

    /** Mark external HTTP requests anonymous before authentication can attach an implicit sender. */
    @Order(Order.HIGHEST_PRECEDENCE)
    private record ExternalHttpSenderInterceptor(UserProvider provider) implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            var metadata = message.getMetadata();
            if (!ExternalWebRequests.isHttpUrl(metadata.get(WebRequest.urlKey))
                || isWebsocket(metadata.get(WebRequest.methodKey))) {
                return message;
            }
            if (provider == null || provider.containsUser(metadata)) {
                return message;
            }
            // An absent sender would still allow fallback to the calling thread's active user.
            var anonymous = provider.addToMetadata(metadata, null);
            if (!provider.containsUser(anonymous)
                && (provider.getActiveUser() != null || provider.getSystemUser() != null)) {
                throw new IllegalStateException("The UserProvider must support anonymous external HTTP requests");
            }
            return anonymous == metadata ? message : message.withMetadata(anonymous);
        }
    }

    /** Checks ownership and captures the original payload before the built-in chain removes protected values. */
    @Order(Order.HIGHEST_PRECEDENCE)
    private record FixtureDispatchInterceptor(TestFixture testFixture) implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            FixtureFluxzero.checkDispatch(testFixture.fluxzero);
            testFixture.rememberUnprotectedPayload(message);
            return message;
        }

        /**
         * Remembers the payload of a Model event under the ID it is stored with, which it only gets when the commit
         * serializes it. The applied update holds the protected values; a payload that an interceptor replaced is
         * still serialized with them at this point.
         */
        @Override
        public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                         MessageType messageType, String topic) {
            if (messageType == MessageType.WEBRESPONSE && serialized != null && message != null) {
                testFixture.captureStreamedWebResponse(serialized, message);
            }
            return serialized;
        }

        @Override
        public SerializedMessage modifySerializedMessage(SerializedMessage serialized, DeserializingMessage source,
                                                         MessageType messageType, String topic, String namespace) {
            if (messageType == MessageType.EVENT && source != null) {
                Object payload = serialized.getData() == source.getSerializedObject().getData()
                        ? source.getPayload() : testFixture.fluxzero.serializer().deserialize(serialized.getData());
                testFixture.rememberModelEventPayload(serialized.getMessageId(), payload);
            }
            return DispatchInterceptor.super.modifySerializedMessage(
                    serialized, source, messageType, topic, namespace);
        }
    }

    /**
     * Sends a message without a sender when it is sent while handling a web request that was explicitly sent without
     * a sender, such as {@code whenPostByUser(null, ...)}, as happens outside a test. Without this, the
     * {@link TestUserProvider} would let the handler of that message see the system user.
     * <p>
     * It runs after the built-in interceptor that adds the sender, and leaves a message that has a sender alone.
     */
    private record SenderlessRequestInterceptor(UserProvider userProvider) implements DispatchInterceptor {
        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            DeserializingMessage current = DeserializingMessage.getCurrent();
            if (current == null || current.getMessageType() != MessageType.WEBREQUEST) {
                return message;
            }
            switch (messageType) {
                case COMMAND, QUERY, CUSTOM, SCHEDULE, WEBREQUEST -> {
                }
                default -> {
                    return message;
                }
            }
            if (userProvider instanceof TestUserProvider && userProvider.getActiveUser() == null
                && !userProvider.containsUser(message.getMetadata())) {
                return message.withMetadata(userProvider.addToMetadata(message.getMetadata(), null));
            }
            return message;
        }
    }

    @Order(Order.LOWEST_PRECEDENCE)
    private static final class LowPriorityDispatchInterceptor implements DispatchInterceptor {
        private final GivenWhenThenInterceptor delegate;

        private LowPriorityDispatchInterceptor(GivenWhenThenInterceptor delegate) {
            this.delegate = delegate;
        }

        private void interceptClientDispatch(MessageType messageType, String topic, String namespace,
                                             List<SerializedMessage> messages) {
            delegate.interceptClientDispatch(messageType, topic, namespace, messages);
        }

        @Override
        public Message interceptDispatch(Message message, MessageType messageType, String topic) {
            return delegate.interceptDispatch(message, messageType, topic);
        }

        @Override
        public SerializedMessage modifySerializedMessage(SerializedMessage serializedMessage, Message message,
                                                         MessageType messageType, String topic) {
            return delegate.testFixture.restoreSplitSource(serializedMessage, message, messageType);
        }

        @Override
        public void monitorDispatch(Message message, MessageType messageType, String topic, String namespace,
                                    boolean request) {
            delegate.monitorDispatch(message, messageType, topic, namespace, request);
        }
        @Override
        public void monitorLocalOnlyDispatch(Message message, MessageType messageType, String topic, String namespace,
                                             boolean request) {
            delegate.monitorDispatch(message, messageType, topic, namespace, request, true);
        }

        @Override
        public void completeLocalDispatch(Message message, boolean published) {
            delegate.completeLocalDispatch(message, published);
        }

    }

    @Order(Order.HIGHEST_PRECEDENCE)
    private static final class HighPriorityBatchInterceptor implements BatchInterceptor {
        private final GivenWhenThenInterceptor delegate;

        private HighPriorityBatchInterceptor(GivenWhenThenInterceptor delegate) {
            this.delegate = delegate;
        }

        @Override
        public io.fluxzero.common.api.tracking.ConsumerFilter describeConsumerFilter(
                io.fluxzero.common.api.tracking.ConsumerFilter downstream) {
            return downstream;
        }

        @Override
        public Consumer<MessageBatch> intercept(Consumer<MessageBatch> consumer, Tracker tracker) {
            return delegate.intercept(consumer, tracker);
        }

        @Override
        public void shutdown(Tracker tracker) {
            delegate.shutdown(tracker);
        }
    }

    @Order(Order.HIGHEST_PRECEDENCE)
    private static final class HighPriorityHandlerInterceptor implements HandlerInterceptor {
        private final GivenWhenThenInterceptor delegate;

        private HighPriorityHandlerInterceptor(GivenWhenThenInterceptor delegate) {
            this.delegate = delegate;
        }

        @Override
        public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
            // Inside the fixture's own interception, outside every application interceptor
            handler = ExternalWebRequests.deliverAsSent(handler);
            Handler<DeserializingMessage> intercepted = HandlerInterceptor.super.wrap(handler);
            TestFixture fixture = delegate.testFixture;
            if (!fixture.synchronous) {
                fixture.asyncHandlers.add(handler);
                return intercepted;
            }
            if (Boolean.TRUE.equals(fixture.describingSynchronousConsumers.get())) {
                return new Handler.DelegatingHandler<>(intercepted) {
                    @Override
                    public io.fluxzero.common.api.tracking.ConsumerFilter getConsumerFilter() {
                        return delegate.getConsumerFilter();
                    }

                    @Override
                    public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                        return Optional.empty();
                    }
                };
            }
            Object target = fixture.synchronousRegistrationTarget.get();
            return fixture.synchronousConsumers.wrap(target == null ? handler.getTargetClass() : target, intercepted);
        }

        @Override
        public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> function,
                                                                        HandlerInvoker invoker) {
            TestFixture fixture = delegate.testFixture;
            return delegate.interceptHandling(
                    fixture.synchronous ? fixture.withConsumerInterceptors(function, invoker) : function, invoker);
        }
    }

    /**
     * Applies the handler and dispatch interceptors of the consumer a handler belongs to when the synchronous fixture
     * invokes it, as a tracker does in production. The consumer's dispatch interceptors replace the ad hoc dispatch
     * interceptors of the caller, because in production the handler runs on its own tracker rather than inside the
     * handler that published its input. Batch interceptors are not applied: synchronous handling has no batches.
     * Local handlers, including self-handled requests, run as part of their caller and keep its interceptors. A handler
     * assigned to several consumers runs once here and gets no consumer interceptors.
     */
    private Function<DeserializingMessage, Object> withConsumerInterceptors(
            Function<DeserializingMessage, Object> next, HandlerInvoker invoker) {
        if (ClientUtils.getLocalHandlerAnnotation(invoker).isPresent()) {
            return next;
        }
        return message -> {
            if (invoker.getTargetClass().isAssignableFrom(message.getPayloadClass())
                && !ClientUtils.isSelfTracking(message.getPayloadClass(), invoker.getMethod())) {
                return next.apply(message);
            }
            MessageType type = invoker.getMethodAnnotation() instanceof HandleNotification
                    ? MessageType.NOTIFICATION : message.getMessageType();
            Set<ConsumerConfiguration> configurations = handlerConsumerConfigurations.get(
                    new HandlerConsumerKey(invoker.getTargetClass(), type));
            ConsumerConfiguration configuration = configurations != null && configurations.size() == 1
                    ? configurations.iterator().next() : null;
            Function<DeserializingMessage, Object> handling = next;
            Map<MessageType, DispatchInterceptor> dispatchInterceptors = Map.of();
            if (configuration != null) {
                List<HandlerInterceptor> handlerInterceptors = configuration.getHandlerInterceptors();
                for (int i = handlerInterceptors.size() - 1; i >= 0; i--) {
                    handling = handlerInterceptors.get(i).interceptHandling(handling, invoker);
                }
                DispatchInterceptor dispatchInterceptor = configuration.getDispatchInterceptors().stream()
                        .reduce(DispatchInterceptor::andThen).orElse(null);
                if (dispatchInterceptor != null) {
                    Map<MessageType, DispatchInterceptor> all = new java.util.EnumMap<>(MessageType.class);
                    Arrays.stream(MessageType.values()).forEach(t -> all.put(t, dispatchInterceptor));
                    dispatchInterceptors = all;
                }
            }
            Function<DeserializingMessage, Object> intercepted = handling;
            if (configuration != null && configuration.passive()
                && message.containsMetadata(DataProtectionInterceptor.METADATA_KEY)) {
                // A synchronous tracking stand-in has no current Tracker. Scope the consumer to this handler.
                var previous = message.getContext(ConsumerConfiguration.class);
                message.putContext(ConsumerConfiguration.class, configuration);
                try {
                    return AdhocDispatchInterceptor.runWithAdhocInterceptors(
                            () -> intercepted.apply(message), dispatchInterceptors);
                } finally {
                    message.withoutContext(ConsumerConfiguration.class);
                    previous.ifPresent(value -> message.putContext(ConsumerConfiguration.class, value));
                }
            }
            return AdhocDispatchInterceptor.runWithAdhocInterceptors(
                    () -> intercepted.apply(message), dispatchInterceptors);
        };
    }

    @Value
    protected static class HandlerConsumerKey {
        Class<?> handlerType;
        MessageType messageType;
    }

    @Value
    protected static class ConsumerIdentity {
        String name;
        String namespace;
        MessageType messageType;
        String topic;
        int threads;

        @Override
        public String toString() {
            List<String> parts = new ArrayList<>();
            parts.add("name=" + name);
            parts.add("messageType=" + messageType);
            if (topic != null) {
                parts.add("topic=" + topic);
            }
            if (namespace != null) {
                parts.add("namespace=" + namespace);
            }
            return "{" + String.join(", ", parts) + "}";
        }
    }

    @Value
    protected static class ActiveHandler {
        String messageId;
        Class<?> payloadType;
        Class<?> handlerType;
        Executable method;
        boolean passive;
        MessageType messageType;
        String topic;
        Set<ConsumerIdentity> consumers;

        String describe() {
            return "%s#%s".formatted(simpleTypeName(handlerType), describeHandlerMethod(method));
        }

        String messageDescription() {
            return "%s %s".formatted(messageType, simpleTypeName(payloadType));
        }
    }

    protected static class PendingConsumer {
        private final List<PendingMessage> messages = new ArrayList<>();
        private Position completedPosition = Position.newPosition();
        private Set<Tracker> scheduleWorkers;
        private int runningScheduleBatches;

        PendingConsumer(Collection<? extends Message> initialMessages) {
            initialMessages.forEach(message -> add(message, null, null));
        }

        // Each worker shares the consumer's pending messages and may stop independently.
        private void registerScheduleWorker(Tracker tracker) {
            if (scheduleWorkers == null) {
                scheduleWorkers = Collections.newSetFromMap(new IdentityHashMap<>(1));
            }
            scheduleWorkers.add(tracker);
        }

        private boolean isScheduleConsumerStopped() {
            return runningScheduleBatches == 0 && scheduleWorkers.isEmpty();
        }

        boolean isEmpty() {
            return runningScheduleBatches == 0 && messages.isEmpty();
        }

        Stream<Message> messages() {
            return messages.stream().map(PendingMessage::message);
        }

        void add(Message message, Integer segment, Long index) {
            if (isCompleted(segment, index)) {
                return;
            }
            if (message instanceof Schedule schedule && !isLoggedLocally(schedule)) {
                messages.removeIf(pending -> pending.message() instanceof Schedule existing
                                                     && !isLoggedLocally(existing)
                                                     && existing.getScheduleId().equals(schedule.getScheduleId()));
            }
            messages.add(new PendingMessage(message, segment, index));
        }

        void recordStoredPosition(String messageId, Integer segment, Long index) {
            if (segment == null || index == null) {
                return;
            }
            if (isCompleted(segment, index)) {
                removeMessage(messageId, index);
                return;
            }
            int position = indexOf(messageId, index);
            if (position >= 0) {
                messages.set(position, new PendingMessage(messages.get(position).message(), segment, index));
            }
        }

        void complete(MessageBatch batch) {
            if (batch.getLastIndex() != null) {
                completedPosition = completedPosition.merge(new Position(batch.getSegment(), batch.getLastIndex()));
            }
            if (messages.isEmpty()) {
                return;
            }
            // Messages may share an ID, like the results of a message that is split by an upcaster. So also match by index
            // or, if the index of a pending message is still unknown, let each handled message complete just one of them.
            Map<String, Set<Long>> handled = new HashMap<>();
            batch.getMessages().forEach(message -> handled.computeIfAbsent(
                    message.getMessageId(), id -> new HashSet<>()).add(message.getIndex()));
            // The results of a stored message that is only split when it is read share their index too.
            Map<String, Set<Long>> matched = new HashMap<>();
            messages.removeIf(pending -> {
                String messageId = pending.message().getMessageId();
                if (pending.index() != null && handled.getOrDefault(messageId, Set.of()).contains(pending.index())) {
                    matched.computeIfAbsent(messageId, id -> new HashSet<>()).add(pending.index());
                    return true;
                }
                return isCompleted(pending.segment(), pending.index());
            });
            matched.forEach((messageId, indices) -> handled.get(messageId).removeAll(indices));
            messages.removeIf(pending -> {
                Set<Long> indices = handled.get(pending.message().getMessageId());
                return pending.index() == null && indices != null && !indices.isEmpty()
                       && indices.remove(indices.iterator().next());
            });
        }

        void completeDocuments(MessageBatch batch, Set<Message> completed) {
            if (batch.getLastIndex() != null) {
                completedPosition = completedPosition.merge(new Position(batch.getSegment(), batch.getLastIndex()));
            }
            messages.removeIf(pending -> completed.contains(pending.message())
                                         || isCompleted(pending.segment(), pending.index()));
        }

        void removeMessage(String messageId) {
            messages.removeIf(pending -> Objects.equals(messageId, pending.message().getMessageId()));
        }

        /**
         * Removes only the message that was stored at the given index, as others may have the same ID.
         */
        void removeMessage(String messageId, Long index) {
            if (messages.removeIf(pending -> pending.index() != null && pending.index().equals(index)
                                             && Objects.equals(messageId, pending.message().getMessageId()))) {
                return;
            }
            int position = indexOf(messageId, index);
            if (position >= 0) {
                messages.remove(position);
            }
        }

        /**
         * Returns the message with the given index or, if there is none, the first with the ID and an unknown index.
         */
        private int indexOf(String messageId, Long index) {
            int unpositioned = -1;
            for (int i = 0; i < messages.size(); i++) {
                PendingMessage pending = messages.get(i);
                if (Objects.equals(messageId, pending.message().getMessageId())) {
                    if (pending.index() == null) {
                        unpositioned = unpositioned < 0 ? i : unpositioned;
                    } else if (pending.index().equals(index)) {
                        return i;
                    }
                }
            }
            return unpositioned;
        }

        void removeIf(Predicate<? super Message> predicate) {
            messages.removeIf(pending -> predicate.test(pending.message()));
        }

        private boolean isCompleted(Integer segment, Long index) {
            return segment != null && index != null && !completedPosition.isNewIndex(segment, index);
        }

        private record PendingMessage(Message message, Integer segment, Long index) {
        }
    }

    @Value
    protected static class ActiveConsumer {
        ConsumerConfiguration configuration;
        MessageType messageType;
        String topic;

        @Override
        public String toString() {
            return topic == null ? "{name=%s, messageType=%s}".formatted(configuration.getName(), messageType) :
                    "{name=%s, messageType=%s, topic=%s}".formatted(configuration.getName(), messageType, topic);
        }
    }
}
