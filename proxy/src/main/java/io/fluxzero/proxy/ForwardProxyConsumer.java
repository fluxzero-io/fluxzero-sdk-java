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

package io.fluxzero.proxy;

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.HttpOrigin;
import io.fluxzero.common.MemoizingSupplier;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.correlation.DefaultCorrelationDataProvider;
import io.fluxzero.sdk.tracking.BatchProcessingException;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.client.DefaultTracker;
import io.fluxzero.sdk.tracking.metrics.HandleMessageEvent;
import io.fluxzero.sdk.tracking.metrics.ProcessBatchEvent;
import io.fluxzero.sdk.web.RedirectPolicy;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getBooleanProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getIntegerProperty;
import static io.fluxzero.sdk.configuration.ApplicationProperties.getLongProperty;
import static io.fluxzero.sdk.web.WebRequest.getHeaders;
import static java.time.temporal.ChronoUnit.NANOS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.Optional.ofNullable;

@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class ForwardProxyConsumer implements Consumer<List<SerializedMessage>> {
    static final String METRICS_ENABLED_PROPERTY = "FLUXZERO_PROXY_METRICS_ENABLED";
    static final String MAX_CONCURRENT_REQUESTS_PROPERTY = "FLUXZERO_PROXY_FORWARD_MAX_CONCURRENT_REQUESTS";
    static final String MAX_OUTSTANDING_REQUESTS_PROPERTY = "FLUXZERO_PROXY_FORWARD_MAX_OUTSTANDING_REQUESTS";
    static final String BATCH_COMPLETION_GRACE_MILLIS_PROPERTY =
            "FLUXZERO_PROXY_FORWARD_BATCH_COMPLETION_GRACE_MILLIS";
    static final String MAX_CONCURRENT_PER_ORIGIN_PROPERTY = "fluxzero.proxy.forward.maxConcurrentPerOrigin";
    static final String HONOR_RETRY_AFTER = "fluxzero.proxy.forward.honorRetryAfter";
    static final String MAX_RETRY_WAIT_MILLIS = "fluxzero.proxy.forward.maxRetryWaitMillis";
    static final String MAX_CONCURRENT_RETRY_WAITS = "fluxzero.proxy.forward.maxConcurrentRetryWaits";
    static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 8;
    static final int DEFAULT_MAX_OUTSTANDING_REQUESTS = 1024;
    private static final long RESPONSE_HANDOFF_TIMEOUT_MILLIS = 500;
    static final Duration DEFAULT_BATCH_COMPLETION_GRACE = Duration.ofMillis(250);

    private static final ExecutorService forwardWorkerPool =
            newWorkerPool("forward-proxy-", DEFAULT_MAX_CONCURRENT_REQUESTS);
    private static final Executor forwardContinuationExecutor = task ->
            forwardWorkerPool.execute(ThreadLocalContext.capture().wrap(task));
    private static final RedirectClients sharedHttpClients = new RedirectClients(
            newHttpClient(HttpClient.Redirect.NORMAL), () -> newHttpClient(HttpClient.Redirect.NEVER));
    protected static final WebRequestSettings defaultSettings = WebRequestSettings.builder().build();
    protected static final Serializer serializer = new ProxySerializer();
    protected static final Serializer metricsSerializer = new JacksonSerializer();

    private static final Duration MAX_TIMEOUT = Duration.ofMinutes(10);
    private static final int MAX_REDIRECTS = 5;

    protected final Map<String, Registration> runningConsumers = new ConcurrentHashMap<>();

    private final Client client;
    private final String consumerName;
    private final Long minIndex;
    @Getter(value = AccessLevel.PROTECTED)
    private final boolean mainConsumer;
    private final boolean publishMetrics;
    private final RedirectClients httpClients;
    private final Dispatch dispatch;

    protected ForwardProxyConsumer(Client client, String consumerName, Long minIndex, boolean mainConsumer,
                                   boolean publishMetrics) {
        this(client, consumerName, minIndex, mainConsumer, publishMetrics, sharedHttpClients,
             new Dispatch(new AtomicBoolean(), DEFAULT_MAX_CONCURRENT_REQUESTS, DEFAULT_MAX_OUTSTANDING_REQUESTS,
                          DEFAULT_BATCH_COMPLETION_GRACE));
    }

    ForwardProxyConsumer(Client client, String consumerName, Long minIndex, boolean mainConsumer,
                         boolean publishMetrics, HttpClient httpClient, AtomicBoolean forceStopping) {
        this(client, consumerName, minIndex, mainConsumer, publishMetrics, httpClient, forceStopping,
             DEFAULT_MAX_CONCURRENT_REQUESTS);
    }

    ForwardProxyConsumer(Client client, String consumerName, Long minIndex, boolean mainConsumer,
                         boolean publishMetrics, HttpClient httpClient, AtomicBoolean forceStopping, int capacity) {
        this(client, consumerName, minIndex, mainConsumer, publishMetrics, httpClient,
             new Dispatch(forceStopping, capacity, DEFAULT_MAX_OUTSTANDING_REQUESTS, DEFAULT_BATCH_COMPLETION_GRACE));
    }

    ForwardProxyConsumer(Client client, String consumerName, Long minIndex, boolean mainConsumer,
                         boolean publishMetrics, HttpClient httpClient, Dispatch dispatch) {
        this(client, consumerName, minIndex, mainConsumer, publishMetrics, RedirectClients.single(httpClient), dispatch);
    }

    // All named consumers share the scheduler, retry budget and shutdown boundary of the main consumer.
    static final class Dispatch {
        private final SegmentSerialScheduler<ScheduledRequest> scheduler;
        private final AtomicBoolean forceStopping;
        private final Set<CompletableFuture<Void>> directResponses = ConcurrentHashMap.newKeySet();
        private final Duration batchCompletionGrace;
        private final Function<Duration, CompletableFuture<Void>> retryDelay;
        private final RetryLimits retryLimits;
        private volatile boolean stopping;

        Dispatch(AtomicBoolean forceStopping, int capacity, int outstanding, Duration grace) {
            this(forceStopping, capacity, outstanding, grace, configuredMaxConcurrentPerOrigin(),
                 ForwardProxyConsumer::delay, configuredRetryLimits(capacity));
        }

        Dispatch(AtomicBoolean forceStopping, int capacity, int outstanding, Duration grace, int perOrigin,
                 Function<Duration, CompletableFuture<Void>> retryDelay, RetryLimits retryLimits) {
            this.forceStopping = forceStopping;
            this.scheduler = new SegmentSerialScheduler<>(requirePositiveMaxConcurrentRequests(capacity),
                                                          requireValidMaxOutstandingRequests(outstanding, capacity),
                                                          perOrigin);
            this.batchCompletionGrace = requireNonNegativeBatchCompletionGrace(grace);
            this.retryDelay = Objects.requireNonNull(retryDelay);
            this.retryLimits = retryLimits;
        }

        boolean isStopping() {
            return stopping || forceStopping.get();
        }
    }

    /**
     * Starts managed forwarding with the supplied client and returns a registration for stopping its lifecycle.
     */
    public static Registration start(Client client) {
        return startManaged(client);
    }

    static Lifecycle startManaged(Client client) {
        RedirectClients httpClients = new RedirectClients(
                newHttpClient(HttpClient.Redirect.NORMAL), () -> newHttpClient(HttpClient.Redirect.NEVER));
        try {
            int maxConcurrentRequests = configuredMaxConcurrentRequests();
            var consumer = new ForwardProxyConsumer(
                    client, defaultSettings.getConsumer(),
                    IndexUtils.indexFromTimestamp(Fluxzero.currentTime().minusSeconds(2)), true,
                    getBooleanProperty("fluxzero.proxy.metrics-enabled", true, METRICS_ENABLED_PROPERTY), httpClients,
                    new Dispatch(new AtomicBoolean(), maxConcurrentRequests,
                                 configuredMaxOutstandingRequests(maxConcurrentRequests),
                                 configuredBatchCompletionGrace()));
            consumer.runningConsumers.computeIfAbsent(defaultSettings.getConsumer(), c -> consumer.start());
            return new Lifecycle(consumer);
        } catch (RuntimeException | Error e) {
            httpClients.shutdownNow();
            throw e;
        }
    }

    private static HttpClient newHttpClient(HttpClient.Redirect redirectPolicy) {
        return HttpClient.newBuilder()
                .executor(forwardWorkerPool).followRedirects(redirectPolicy)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    static RetryLimits configuredRetryLimits(int capacity) {
        return new RetryLimits(getBooleanProperty(HONOR_RETRY_AFTER, false),
                               Duration.ofMillis(getLongProperty(MAX_RETRY_WAIT_MILLIS, 30_000L)),
                               getIntegerProperty(MAX_CONCURRENT_RETRY_WAITS, Math.max(1, capacity / 2)));
    }

    // One non-blocking admission budget for all consumer names sharing this proxy's scheduler.
    record RetryLimits(boolean enabled, Duration maxWait, Semaphore permits) {
        RetryLimits(boolean enabled, Duration maxWait, int maxWaiting) {
            this(enabled, maxWait, new Semaphore(maxWaiting));
            if (maxWait.isNegative() || maxWaiting < 0) {
                throw new IllegalArgumentException(MAX_RETRY_WAIT_MILLIS + " and " + MAX_CONCURRENT_RETRY_WAITS
                                                   + " must be >= 0");
            }
        }

        boolean tryAcquire(Duration delay, Duration waited) {
            return delay.compareTo(maxWait.minus(waited)) <= 0 && permits.tryAcquire();
        }
    }

    static int configuredMaxConcurrentPerOrigin() {
        int value = getIntegerProperty(MAX_CONCURRENT_PER_ORIGIN_PROPERTY, 0);
        if (value < 0) {
            throw new IllegalArgumentException(MAX_CONCURRENT_PER_ORIGIN_PROPERTY + " must be >= 0");
        }
        return value;
    }

    static int configuredMaxConcurrentRequests() {
        return requirePositiveMaxConcurrentRequests(getIntegerProperty(
                "fluxzero.proxy.forward.max-concurrent-requests", DEFAULT_MAX_CONCURRENT_REQUESTS,
                MAX_CONCURRENT_REQUESTS_PROPERTY));
    }

    static int configuredMaxOutstandingRequests() {
        return configuredMaxOutstandingRequests(configuredMaxConcurrentRequests());
    }

    private static int configuredMaxOutstandingRequests(int maxConcurrentRequests) {
        return requireValidMaxOutstandingRequests(
                getIntegerProperty("fluxzero.proxy.forward.max-outstanding-requests", DEFAULT_MAX_OUTSTANDING_REQUESTS,
                        MAX_OUTSTANDING_REQUESTS_PROPERTY),
                maxConcurrentRequests);
    }

    static Duration configuredBatchCompletionGrace() {
        return requireNonNegativeBatchCompletionGrace(Duration.ofMillis(getLongProperty(
                "fluxzero.proxy.forward.batch-completion-grace-millis", DEFAULT_BATCH_COMPLETION_GRACE.toMillis(),
                BATCH_COMPLETION_GRACE_MILLIS_PROPERTY)));
    }

    private static int requirePositiveMaxConcurrentRequests(int value) {
        if (value < 1) {
            throw new IllegalArgumentException(MAX_CONCURRENT_REQUESTS_PROPERTY + " must be >= 1");
        }
        return value;
    }

    private static int requireValidMaxOutstandingRequests(int value, int maxConcurrentRequests) {
        if (value < maxConcurrentRequests) {
            throw new IllegalArgumentException(
                    MAX_OUTSTANDING_REQUESTS_PROPERTY + " must be >= " + MAX_CONCURRENT_REQUESTS_PROPERTY);
        }
        return value;
    }

    private static Duration requireNonNegativeBatchCompletionGrace(Duration value) {
        Objects.requireNonNull(value);
        if (value.isNegative()) {
            throw new IllegalArgumentException(BATCH_COMPLETION_GRACE_MILLIS_PROPERTY + " must be >= 0");
        }
        return value;
    }

    protected Registration start() {
        log.info(isMainConsumer() ? "Starting consumer {}" : "Starting consumer {} at {}", consumerName, minIndex);
        return DefaultTracker.start(this, MessageType.WEBREQUEST, consumerConfiguration(), client);
    }

    ConsumerConfiguration consumerConfiguration() {
        return ConsumerConfiguration.builder().name(consumerName).minIndex(minIndex).threads(1).build();
    }

    @Override
    public void accept(List<SerializedMessage> serializedMessages) {
        Instant start = Instant.now();
        List<CompletableFuture<Void>> activeBatch = new ArrayList<>(serializedMessages.size());
        BatchProcessingException stoppingFailure = null;
        try {
            for (SerializedMessage s : serializedMessages) {
                if (dispatch.isStopping()) {
                    stoppingFailure = stoppedBeforeStart(s);
                    break;
                }
                try {
                    var settings = getSettings(s);
                    if (consumerName.equals(settings.getConsumer())) {
                        URI uri = URI.create(WebRequest.getUrl(s.getMetadata()));
                        if (uri.isAbsolute()) {
                            activeBatch.add(scheduleRequest(new ScheduledRequest(s, uri, settings, null)));
                        }
                    } else if (isMainConsumer()) {
                        startConsumer(settings.getConsumer(), s);
                    }
                } catch (BatchProcessingException e) {
                    stoppingFailure = e;
                    break;
                } catch (Throwable e) {
                    log.error("Failed to handle external request {}. Continuing..", s.getMessageId(), e);
                    try {
                        activeBatch.add(scheduleRequest(new ScheduledRequest(s, null, null, e)));
                    } catch (BatchProcessingException stoppingException) {
                        stoppingFailure = stoppingException;
                        break;
                    } catch (Throwable e2) {
                        e2.addSuppressed(e);
                        log.error("Failed to send error response. Continuing..", e2);
                    }
                }
            }
            awaitBestEffort(activeBatch);
            if (stoppingFailure != null) {
                throw stoppingFailure;
            }
        } finally {
            publishProcessBatchMetrics(start);
        }
    }

    private CompletableFuture<Void> scheduleRequest(ScheduledRequest scheduledRequest) {
        SerializedMessage request = scheduledRequest.request;
        synchronized (dispatch) {
            if (dispatch.isStopping()) {
                throw stoppedBeforeStart(request);
            }
        }
        try {
            if (!dispatch.scheduler.schedule(scheduledRequest,
                                             dispatch.retryLimits.enabled() ? ScheduledRequest::successorQueued : null)) {
                BatchProcessingException failure = stoppedBeforeStart(request);
                scheduledRequest.fail(failure);
                throw failure;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            scheduledRequest.fail(e);
            throw new BatchProcessingException(
                    "Forward proxy interrupted before the request could start", e, request.getIndex());
        }
        return scheduledRequest.completion();
    }

    private void startConsumer(String name, SerializedMessage request) {
        synchronized (dispatch) {
            if (dispatch.isStopping()) {
                throw stoppedBeforeStart(request);
            }
            runningConsumers.computeIfAbsent(name, c -> new ForwardProxyConsumer(
                    client, c, request.getIndex(), false, publishMetrics, httpClients, dispatch).start());
        }
    }

    private BatchProcessingException stoppedBeforeStart(SerializedMessage request) {
        return new BatchProcessingException(
                "Forward proxy stopped before the remaining request could start", request.getIndex());
    }

    private void awaitBestEffort(List<CompletableFuture<Void>> futures) {
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).handle((ignored, error) -> null)
                    .completeOnTimeout(null, dispatch.batchCompletionGrace.toNanos(), NANOSECONDS).join();
        }
    }

    private static Instant deadline(SerializedMessage request, WebRequestSettings settings) {
        return IndexUtils.timestampFromIndex(request.getIndex())
                .plus(ofNullable(settings.getTimeout()).orElse(MAX_TIMEOUT));
    }

    protected void handle(SerializedMessage request, URI uri, WebRequestSettings settings) {
        handleAsync(request, uri, settings, new CancellableResponseFuture(null)).join();
    }

    private CompletableFuture<Void> handleAsync(SerializedMessage request, URI uri, WebRequestSettings settings,
                                                 CancellableResponseFuture execution) {
        ScheduledRequest scheduledRequest = execution.request;
        Instant start = execution.startedAt;
        Map<String, String> correlationData = scheduledRequest == null
                ? captureCorrelationData(request) : scheduledRequest.correlationData;
        Instant deadline = scheduledRequest == null ? deadline(request, settings) : scheduledRequest.deadline;
        if (execution.isCancelled()) {
            return CompletableFuture.completedFuture(null);
        }
        if (deadline.isBefore(start)) {
            execution.complete(WebResponse.builder().status(504).payload("Timeout in forward proxy".getBytes())
                                       .build());
        } else if (settings.getMaxRetries() > 0) {
            executeRequestWithRetries(request, uri, settings, deadline, execution)
                    .whenComplete((response, error) -> complete(execution, response, error));
        } else {
            try {
                executeRequestAsync(asHttpRequest(request, uri, dispatch.scheduler.originLimited()
                        ? settings.toBuilder().timeout(Duration.between(start, deadline)).build() : settings),
                                    effectiveRedirectPolicy(settings), deadline,
                                    execution)
                        .whenComplete((response, error) -> complete(execution, response, error));
            } catch (Throwable e) {
                execution.complete(asWebResponse(e));
            }
        }
        return execution.handle((response, error) -> {
            WebResponse result = response;
            if (error != null) {
                Throwable failure = unwrap(error);
                if (scheduledRequest == null || !scheduledRequest.isHandingOff()) {
                    log.error("Failed to handle external request. Returning error.. ", failure);
                }
                result = asWebResponse(failure);
            }
            return result;
        }).thenCompose(result -> {
            if (scheduledRequest != null && !scheduledRequest.beginResponsePublication()) {
                return CompletableFuture.completedFuture(null);
            }
            publishHandleMessageMetrics(request, false, start, correlationData);
            return scheduledRequest == null ? sendDirectResponse(result, request, correlationData)
                                            : storeResponse(result, request, correlationData);
        }).handle((ignored, error) -> {
            if (error != null && !dispatch.forceStopping.get()) {
                log.error("Failed to publish response for external request {}. Continuing..",
                          request.getMessageId(), unwrap(error));
            }
            return null;
        });
    }

    protected HttpRequest asHttpRequest(SerializedMessage request, URI uri, WebRequestSettings settings) {
        var builder = HttpRequest.newBuilder()
                .version(HttpClient.Version.valueOf(settings.getHttpVersion().name()))
                .timeout(settings.getTimeout());
        getHeaders(request.getMetadata()).forEach((name, values) -> values.forEach(v -> builder.header(name, v)));
        builder.uri(uri).method(WebRequest.getMethod(request.getMetadata()), getBodyPublisher(request));
        return builder.build();
    }

    protected WebRequestSettings getSettings(SerializedMessage request) {
        return Optional.ofNullable(request.getMetadata().get("settings", WebRequestSettings.class))
                .orElse(defaultSettings);
    }

    protected WebResponse executeRequest(HttpRequest httpRequest) {
        CancellableResponseFuture requestFuture = new CancellableResponseFuture(null);
        executeRequestAsync(httpRequest, requestFuture)
                .whenComplete((response, error) -> complete(requestFuture, response, error));
        return requestFuture.join();
    }

    private CompletableFuture<WebResponse> executeRequestAsync(HttpRequest httpRequest,
                                                               CancellableResponseFuture requestFuture) {
        Instant deadline = Instant.now().plus(httpRequest.timeout().orElse(MAX_TIMEOUT));
        return executeRequestAsync(httpRequest, RedirectPolicy.ALLOW, deadline, requestFuture);
    }

    private CompletableFuture<WebResponse> executeRequestAsync(
            HttpRequest httpRequest, RedirectPolicy redirectPolicy, Instant deadline,
            CancellableResponseFuture requestFuture) {
        return executeHttpAttempt(httpRequest, redirectPolicy, deadline, requestFuture).thenApply(outcome -> {
            if (outcome.failure() == null) {
                return asWebResponse(outcome.response());
            }
            Throwable failure = outcome.failure();
            if (!(failure instanceof CancellationException && requestFuture.isCancelled())) {
                log.error("Failed to handle external request. Returning error.. ", failure);
            }
            return asWebResponse(failure);
        });
    }

    private CompletableFuture<WebResponse> executeRequestWithRetries(
            SerializedMessage request, URI uri, WebRequestSettings settings, Instant deadline,
            CancellableResponseFuture requestFuture) {
        return executeRequestWithRetries(
                request, uri, settings,
                settings.retriesFor(WebRequest.getMethod(request.getMetadata()), getHeaders(request.getMetadata())),
                deadline, requestFuture);
    }

    private CompletableFuture<WebResponse> executeRequestWithRetries(
            SerializedMessage request, URI uri, WebRequestSettings settings, int retriesRemaining, Instant deadline,
            CancellableResponseFuture requestFuture) {
        if (requestFuture.isCancelled()) {
            return CompletableFuture.failedFuture(new CancellationException());
        }
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            return CompletableFuture.completedFuture(
                    asWebResponse(new java.net.http.HttpTimeoutException("Timeout in forward proxy")));
        }

        HttpRequest httpRequest;
        try {
            httpRequest = asHttpRequest(request, uri, settings.toBuilder().timeout(remaining).build());
        } catch (Throwable e) {
            return CompletableFuture.completedFuture(asWebResponse(e));
        }

        return executeHttpAttempt(httpRequest, effectiveRedirectPolicy(settings), deadline, requestFuture)
                .thenCompose(outcome -> {
            if (outcome.failure() == null) {
                WebResponse mappedResponse = asWebResponse(outcome.response());
                if (retriesRemaining > 0
                        && settings.getRetryableStatusCodes().contains(outcome.response().statusCode())) {
                    return retry(request, uri, settings, retriesRemaining, deadline,
                                 mappedResponse, true, requestFuture);
                }
                return CompletableFuture.completedFuture(mappedResponse);
            }
            Throwable failure = outcome.failure();
            WebResponse mappedFailure = asWebResponse(failure);
            if (retriesRemaining > 0 && failure instanceof IOException && Instant.now().isBefore(deadline)) {
                return retry(request, uri, settings, retriesRemaining, deadline,
                             mappedFailure, false, requestFuture);
            }
            if (!(failure instanceof CancellationException && requestFuture.isCancelled())) {
                log.error("Failed to handle external request after retries. Returning error.. ", failure);
            }
            return CompletableFuture.completedFuture(mappedFailure);
        });
    }

    private RedirectPolicy effectiveRedirectPolicy(WebRequestSettings settings) {
        return settings.getRedirectPolicy() == RedirectPolicy.DEFAULT
                ? RedirectPolicy.ALLOW : settings.getRedirectPolicy();
    }

    private CompletableFuture<HttpOutcome> executeHttpAttempt(
            HttpRequest request, RedirectPolicy redirectPolicy, Instant deadline,
            CancellableResponseFuture requestFuture) {
        return redirectPolicy == RedirectPolicy.SAME_ORIGIN
                ? followSameOrigin(request, request.uri(), deadline, requestFuture, 0)
                : sendOnce(httpClients.client(redirectPolicy), request, requestFuture);
    }

    private CompletableFuture<HttpOutcome> followSameOrigin(
            HttpRequest request, URI origin, Instant deadline, CancellableResponseFuture requestFuture,
            int redirects) {
        return sendOnce(httpClients.client(RedirectPolicy.NEVER), request, requestFuture)
                .thenCompose(outcome -> {
            if (outcome.response() == null || !hasRedirectLocation(outcome.response())) {
                return CompletableFuture.completedFuture(outcome);
            }
            Optional<URI> target = redirectTarget(outcome.response(), request.uri());
            if (target.isEmpty() || redirects >= MAX_REDIRECTS || !sameOrigin(origin, target.get())) {
                return CompletableFuture.completedFuture(outcome);
            }
            if (requestFuture.isCancelled()) {
                return CompletableFuture.completedFuture(new HttpOutcome(null, new CancellationException()));
            }
            Duration remaining = Duration.between(Instant.now(), deadline);
            if (remaining.isNegative() || remaining.isZero()) {
                return CompletableFuture.completedFuture(new HttpOutcome(
                        null, new java.net.http.HttpTimeoutException("Timeout in forward proxy")));
            }
            HttpRequest redirected;
            try {
                redirected = redirectedRequest(request, target.get(), outcome.response().statusCode(), remaining);
            } catch (Throwable e) {
                return CompletableFuture.completedFuture(new HttpOutcome(null, e));
            }
            return followSameOrigin(redirected, origin, deadline, requestFuture, redirects + 1);
        });
    }

    private CompletableFuture<HttpOutcome> sendOnce(
            HttpClient client, HttpRequest request, CancellableResponseFuture requestFuture) {
        CompletableFuture<HttpResponse<byte[]>> attempt;
        try {
            attempt = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (Throwable e) {
            return CompletableFuture.completedFuture(new HttpOutcome(null, e));
        }
        requestFuture.track(attempt);
        return attempt.isDone()
                ? attempt.handle((response, error) -> new HttpOutcome(
                        response, error == null ? null : unwrap(error)))
                : attempt.handleAsync((response, error) -> new HttpOutcome(
                        response, error == null ? null : unwrap(error)), forwardContinuationExecutor);
    }

    private HttpRequest redirectedRequest(HttpRequest request, URI target, int status, Duration timeout) {
        boolean switchToGet = status == 303 && !"HEAD".equalsIgnoreCase(request.method())
                              || (status == 301 || status == 302) && "POST".equalsIgnoreCase(request.method());
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .version(request.version().orElse(HttpClient.Version.HTTP_2)).timeout(timeout);
        request.headers().map().forEach(
                (name, values) -> values.forEach(value -> builder.header(name, value)));
        if (switchToGet) {
            return builder.GET().build();
        }
        return builder.method(
                request.method(), request.bodyPublisher().orElseGet(HttpRequest.BodyPublishers::noBody)).build();
    }

    private boolean hasRedirectLocation(HttpResponse<?> response) {
        return isRedirect(response.statusCode()) && response.headers().firstValue("Location").isPresent();
    }

    private Optional<URI> redirectTarget(HttpResponse<?> response, URI source) {
        try {
            URI target = source.resolve(response.headers().firstValue("Location").orElseThrow());
            return isHttpUri(target) ? Optional.of(target) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private boolean isHttpUri(URI uri) {
        return uri.isAbsolute() && uri.getHost() != null
               && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
    }

    private boolean sameOrigin(URI first, URI second) {
        return first.getScheme() != null && second.getScheme() != null
               && first.getHost() != null && second.getHost() != null
               && first.getScheme().equalsIgnoreCase(second.getScheme())
               && first.getHost().equalsIgnoreCase(second.getHost())
               && effectivePort(first) == effectivePort(second);
    }

    private int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return switch (uri.getScheme().toLowerCase(Locale.ROOT)) {
            case "http" -> 80;
            case "https" -> 443;
            default -> -1;
        };
    }

    private CompletableFuture<WebResponse> retry(
            SerializedMessage request, URI uri, WebRequestSettings settings, int retriesRemaining, Instant deadline,
            WebResponse exhaustedResult, boolean httpResponse, CancellableResponseFuture requestFuture) {
        RetryLimits limits = dispatch.retryLimits;
        Duration delay = limits.enabled() && httpResponse
                ? settings.nextHttpRetryDelay(exhaustedResult) : settings.nextRetryDelay();
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (delay.compareTo(remaining) >= 0) {
            return CompletableFuture.completedFuture(exhaustedResult);
        }
        Function<Void, CompletableFuture<WebResponse>> resume = ignored -> Instant.now().isBefore(deadline)
                ? executeRequestWithRetries(request, uri, settings, retriesRemaining - 1, deadline, requestFuture)
                : CompletableFuture.completedFuture(exhaustedResult);
        if (!limits.enabled() || delay.isZero()) {
            var timer = dispatch.retryDelay.apply(delay);
            requestFuture.track(timer);
            return timer.isDone() ? timer.thenCompose(resume) : timer.thenComposeAsync(resume, forwardWorkerPool);
        }
        if (!limits.tryAcquire(delay, requestFuture.waited)) {
            return CompletableFuture.completedFuture(exhaustedResult);
        }
        // Cancelling a wait on the tracker must never run HTTP or response publication on it.
        return waitForRetry(delay, httpResponse ? exhaustedResult : null, requestFuture)
                .thenComposeAsync(retry -> retry ? resume.apply(null) : CompletableFuture.completedFuture(exhaustedResult),
                                  forwardWorkerPool);
    }

    private CompletableFuture<Boolean> waitForRetry(Duration delay, WebResponse response,
                                                   CancellableResponseFuture execution) {
        long start = System.nanoTime();
        ScheduledRequest request = execution.request;
        RetryWait wait = response == null || request == null ? null : new RetryWait(response, Instant.now().plus(delay));
        if (wait != null && !request.updateWait(wait)) {
            dispatch.retryLimits.permits().release();
            return CompletableFuture.completedFuture(false);
        }
        CompletableFuture<Void> timer;
        try {
            timer = dispatch.retryDelay.apply(delay);
            execution.track(timer);
        } catch (RuntimeException e) {
            log.warn("Failed to schedule forward retry. Returning the last result", e);
            timer = CompletableFuture.failedFuture(e);
        }
        if (wait != null) {
            wait.timer = timer;
            // A successor may already have queued before the response or during timer registration.
            if (dispatch.scheduler.hasSuccessor(request, wait::blocks)) {
                timer.cancel(false);
            }
        }
        return timer.handle((ignored, error) -> {
            dispatch.retryLimits.permits().release();
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            execution.waited = execution.waited.plus(elapsed.compareTo(delay) > 0 ? elapsed : delay);
            if (error != null || dispatch.forceStopping.get()) {
                return false;
            }
            if (wait == null) {
                return true;
            }
            // Clear the saved response only if forced handoff has not claimed it.
            return request.updateWait(null);
        });
    }

    static CompletableFuture<Void> delay(Duration duration) {
        if (duration.isZero()) {
            return CompletableFuture.completedFuture(null);
        }
        // Cancelling this future also removes its scheduled timeout.
        return new CompletableFuture<Void>().completeOnTimeout(null, duration.toNanos(), NANOSECONDS);
    }

    private static void complete(CancellableResponseFuture target, WebResponse response, Throwable error) {
        if (error == null) {
            target.complete(response);
        } else {
            target.completeExceptionally(error);
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable result = error;
        while (result instanceof CompletionException && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    protected void sendResponse(WebResponse response, SerializedMessage request) {
        sendDirectResponse(response, request, captureCorrelationData(request));
    }

    private Map<String, String> captureCorrelationData(SerializedMessage request) {
        return DefaultCorrelationDataProvider.INSTANCE.getCorrelationData(client, request, MessageType.WEBREQUEST);
    }

    private CompletableFuture<Void> storeResponse(WebResponse response, SerializedMessage request,
                                                  Map<String, String> correlationData) {
        Metadata responseMetadata = response.getMetadata().addIfAbsent(correlationData);
        // Keep the body encoded until the request gateway handles Content-Encoding.
        SerializedMessage serializedResponse = response.serialize(serializer);
        serializedResponse.setMetadata(responseMetadata);
        serializedResponse.setData(serializedResponse.getData().withFormat("application/octet-stream"));

        serializedResponse.setRequestId(request.getRequestId());
        serializedResponse.setTarget(request.getSource());
        return client.getGatewayClient(MessageType.WEBRESPONSE).append(Guarantee.STORED, serializedResponse);
    }

    // Only direct calls need separate tracking. Scheduled requests stay queued until storage completes.
    private CompletableFuture<Void> sendDirectResponse(WebResponse response, SerializedMessage request,
                                                       Map<String, String> correlationData) {
        CompletableFuture<Void> publication = storeResponse(response, request, correlationData);
        dispatch.directResponses.add(publication);
        publication.whenComplete((ignored, error) -> {
            dispatch.directResponses.remove(publication);
            if (error != null && !dispatch.forceStopping.get()) {
                log.warn("Failed to store forwarded response for request {}", request.getRequestId(), error);
            }
        });
        return publication;
    }

    void awaitPendingResponses() {
        CompletableFuture<?>[] snapshot = dispatch.directResponses.toArray(CompletableFuture[]::new);
        if (snapshot.length > 0) {
            CompletableFuture.allOf(snapshot).join();
        }
    }

    void awaitActiveRequests() {
        for (var tasks = dispatch.scheduler.outstanding(); !tasks.isEmpty(); tasks = dispatch.scheduler.outstanding()) {
            CompletableFuture.allOf(tasks.stream().map(ScheduledRequest::completion)
                                          .toArray(CompletableFuture[]::new)).join();
        }
    }

    private void stopAccepting() {
        synchronized (dispatch) {
            dispatch.stopping = true;
        }
    }

    void forceActiveRequests() {
        List<ScheduledRequest> claimed;
        synchronized (dispatch) {
            dispatch.stopping = true;
            dispatch.forceStopping.set(true);
            dispatch.scheduler.stopDispatching();
            claimed = dispatch.scheduler.outstanding().stream().filter(ScheduledRequest::beginHandoff)
                    .sorted(Comparator.comparingLong(r -> ofNullable(r.request.getIndex()).orElse(Long.MAX_VALUE)))
                    .toList();
        }
        claimed.forEach(ScheduledRequest::cancelExecution);
        try {
            // An interrupted shutdown closes the client as soon as force() returns.
            if (Thread.currentThread().isInterrupted() || claimed.stream().noneMatch(r -> r.waiting != null)) {
                requeue(claimed);
                return;
            }
            var publications = claimed.stream().filter(r -> r.waiting != null)
                    .map(ScheduledRequest::returnWaitingResponse).toArray(CompletableFuture[]::new);
            // Keep failed publications in their original position in the handoff batch.
            CompletableFuture.allOf(publications).whenCompleteAsync((ignored, error) -> requeue(
                    claimed.stream().filter(r -> r.state.get() == RequestState.HANDING_OFF).toList()),
                    forwardContinuationExecutor);
        } finally {
            httpClients.shutdownNow();
        }
    }

    private void requeue(List<ScheduledRequest> unfinished) {
        if (unfinished.isEmpty()) {
            return;
        }
        SerializedMessage[] batch = unfinished.stream().map(ScheduledRequest::copyForRequeue)
                .toArray(SerializedMessage[]::new);
        CompletableFuture<Void> handoff;
        try {
            handoff = client.getGatewayClient(MessageType.WEBREQUEST).append(Guarantee.STORED, batch);
        } catch (Throwable e) {
            unfinished.forEach(request -> request.fail(e));
            log.error("Failed to return {} unfinished forward requests to the WebRequest log", batch.length, e);
            return;
        }
        handoff.whenComplete((ignored, error) -> {
            if (error == null) {
                unfinished.forEach(ScheduledRequest::completeHandoff);
            } else {
                unfinished.forEach(request -> request.fail(error));
                log.error("Failed to return {} unfinished forward requests to the WebRequest log", batch.length, error);
            }
        });
    }

    protected WebResponse asWebResponse(HttpResponse<byte[]> response) {
        WebResponse.Builder builder = WebResponse.builder();
        response.headers().map().forEach((name, values) -> values.forEach(v -> builder.header(name, v)));
        return builder.status(response.statusCode()).payload(response.body()).build();
    }

    protected WebResponse asWebResponse(Throwable e) {
        return WebResponse.builder().status(502).payload(
                ofNullable(e.getMessage()).orElse("Exception while handling request in proxy")
                        .getBytes()).build();
    }

    protected HttpRequest.BodyPublisher getBodyPublisher(SerializedMessage request) {
        String type = request.getData().getType();
        if (type == null || Void.class.getName().equals(type)) {
            return HttpRequest.BodyPublishers.noBody();
        }
        byte[] body = request.getData().getValue();
        if (body.length == 0) {
            return HttpRequest.BodyPublishers.noBody();
        }
        // Preserve demand-driven buffering: ofByteArray copies the entire body on each subscription.
        return HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)), body.length);
    }

    protected void publishHandleMessageMetrics(SerializedMessage request, boolean exceptionalResult, Instant start) {
        publishHandleMessageMetrics(request, exceptionalResult, start,
                                    DefaultCorrelationDataProvider.INSTANCE.getCorrelationData(
                                            client, request, MessageType.WEBREQUEST));
    }

    private void publishHandleMessageMetrics(SerializedMessage request, boolean exceptionalResult, Instant start,
                                             Map<String, String> correlationData) {
        if (!publishMetrics) {
            return;
        }
        try {
            var metadata = Metadata.of(correlationData);
            var metricsMessage = new Message(new HandleMessageEvent(
                    consumerName, ForwardProxyConsumer.class.getSimpleName(),
                    request.getIndex(), MessageType.WEBREQUEST, null, formatType(request), exceptionalResult,
                    start.until(Instant.now(), NANOS), true), metadata);
            var metricsGateway = client.getGatewayClient(MessageType.METRICS);
            metricsGateway.append(Guarantee.NONE, metricsMessage.serialize(metricsSerializer));
        } catch (Throwable e) {
            log.error("Failed to publish HandleMessage metrics", e);
        }
    }

    protected String formatType(SerializedMessage request) {
        try {
            return WebRequest.getMethod(request.getMetadata());
        } catch (Exception ignored) {
            return WebRequest.class.getSimpleName();
        }
    }

    protected void publishProcessBatchMetrics(Instant start) {
        if (!publishMetrics) {
            return;
        }
        try {
            var metadata = Metadata.of(DefaultCorrelationDataProvider.INSTANCE.getCorrelationData(
                    client, null, null));
            var tracker = Tracker.current().orElseThrow();
            var metricsMessage = new Message(new ProcessBatchEvent(
                    consumerName, tracker.getTrackerId(), MessageType.WEBREQUEST, null,
                    tracker.getMessageBatch().getSegment(),
                    tracker.getMessageBatch().getLastIndex(), tracker.getMessageBatch().getSize(),
                    start.until(Instant.now(), NANOS)), metadata);
            var metricsGateway = client.getGatewayClient(MessageType.METRICS);
            metricsGateway.append(Guarantee.NONE, metricsMessage.serialize(metricsSerializer));
        } catch (Throwable e) {
            log.error("Failed to publish HandleMessage metrics", e);
        }
    }

    private final class ScheduledRequest implements SegmentSerialScheduler.Task {
        private final SerializedMessage request;
        private final URI uri;
        private final WebRequestSettings settings;
        private final Throwable initialFailure;
        private final int segment;
        private final HttpOrigin origin;
        // A queued request may start on its predecessor's completion thread, after the tracker context has gone.
        private final Map<String, String> correlationData;
        private final AtomicReference<RequestState> state = new AtomicReference<>(RequestState.QUEUED);
        private final Instant deadline;
        private CancellableResponseFuture execution;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private volatile RetryWait waiting;

        private ScheduledRequest(SerializedMessage request, URI uri, WebRequestSettings settings, Throwable failure) {
            this.request = request;
            this.uri = uri;
            this.settings = settings;
            this.initialFailure = failure;
            this.origin = uri != null && dispatch.scheduler.originLimited() ? HttpOrigin.of(uri) : null;
            this.deadline = settings == null ? null : deadline(request, settings);
            this.segment = requestSegment(request);
            this.correlationData = captureCorrelationData(request);
        }

        private int requestSegment(SerializedMessage request) {
            return ofNullable(request.getSegment()).orElseGet(() -> ConsistentHashing.computeSegment(
                    Objects.toString(request.getMessageId(), Objects.toString(request.getIndex(), "unsegmented"))));
        }

        @Override
        public Object origin() {
            return origin;
        }

        @Override
        public int segment() {
            return segment;
        }

        @Override
        public CompletableFuture<Void> completion() {
            return completion;
        }

        @Override
        public void start() {
            if (initialFailure != null) {
                publishInitialFailure();
                return;
            }
            // Publish the cancellation handle before shutdown can claim an active request.
            execution = new CancellableResponseFuture(this);
            if (state.compareAndSet(RequestState.QUEUED, RequestState.HTTP_ACTIVE)) {
                handleAsync(request, uri, settings, execution).whenComplete((ignored, error) -> finishNormally(error));
            }
        }

        private void publishInitialFailure() {
            if (!state.compareAndSet(RequestState.QUEUED, RequestState.RESPONSE_PUBLISHING)) {
                return;
            }
            try {
                storeResponse(asWebResponse(initialFailure), request, correlationData)
                        .whenComplete((ignored, error) -> finishNormally(error));
            } catch (Throwable e) {
                finishNormally(e);
            }
        }

        @Override
        public void fail(Throwable error) {
            RequestState previous = state.getAndSet(RequestState.DONE);
            if (previous != RequestState.DONE && previous != RequestState.HANDED_OFF) {
                if (!dispatch.forceStopping.get()) {
                    log.error("Failed to schedule forward request {}", request.getMessageId(), unwrap(error));
                }
                completion.complete(null);
            }
        }

        private boolean beginResponsePublication() {
            return state.compareAndSet(RequestState.HTTP_ACTIVE, RequestState.RESPONSE_PUBLISHING);
        }

        private void finishNormally(Throwable error) {
            if (state.compareAndSet(RequestState.RESPONSE_PUBLISHING, RequestState.DONE)) {
                if (error != null && !dispatch.forceStopping.get()) {
                    log.error("Failed to complete forward request {}", request.getMessageId(), unwrap(error));
                }
                completion.complete(null);
            }
        }

        // A timer and forced handoff must agree on who owns the last response.
        private synchronized boolean updateWait(RetryWait wait) {
            if (state.get() != RequestState.HTTP_ACTIVE) {
                return false;
            }
            waiting = wait;
            return true;
        }

        private void successorQueued(ScheduledRequest next) {
            RetryWait wait = waiting;
            if (wait != null && wait.timer != null && wait.blocks(next)) {
                wait.timer.cancel(false);
            }
        }

        private synchronized boolean beginHandoff() {
            return state.compareAndSet(RequestState.QUEUED, RequestState.HANDING_OFF)
                   || state.compareAndSet(RequestState.HTTP_ACTIVE, RequestState.HANDING_OFF);
        }

        private boolean isHandingOff() {
            RequestState current = state.get();
            return current == RequestState.HANDING_OFF || current == RequestState.HANDED_OFF;
        }

        private void cancelExecution() {
            if (execution != null) {
                execution.cancel(true);
            }
        }

        private CompletableFuture<Void> returnWaitingResponse() {
            // Bound both submission and acknowledgement. Leave half the forced shutdown grace for handoff.
            return CompletableFuture.completedFuture(null)
                    .thenComposeAsync(ignored -> storeResponse(waiting.response, request, correlationData),
                                      forwardContinuationExecutor)
                    .orTimeout(RESPONSE_HANDOFF_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    .handle((ignored, error) -> {
                        if (error == null) {
                            completeHandoff();
                            if (publishMetrics) {
                                forwardContinuationExecutor.execute(() ->
                                        publishHandleMessageMetrics(request, false, execution.startedAt, correlationData));
                            }
                        } else {
                            // A blocked log appender must not stall the timeout thread or delay redelivery.
                            forwardWorkerPool.execute(() -> log.warn(
                                    "Failed to store response during shutdown. Requeuing {}",
                                    request.getRequestId(), error));
                        }
                        return null;
                    });
        }

        private void completeHandoff() {
            if (state.compareAndSet(RequestState.HANDING_OFF, RequestState.HANDED_OFF)) {
                completion.complete(null);
            }
        }

        private SerializedMessage copyForRequeue() {
            return new SerializedMessage(
                    request.getData(), request.getMetadata(), request.getSegment(), null, request.getSource(),
                    request.getTarget(), request.getRequestId(), request.getTimestamp(), request.getMessageId(),
                    request.getOriginalRevision(), request.getRoute());
        }
    }

    // A request with a saved response stays HTTP_ACTIVE while waiting for a retry. Normal publication claims
    // RESPONSE_PUBLISHING. A forced stop can claim only QUEUED or HTTP_ACTIVE requests for HANDING_OFF,
    // then tries to store any saved response before requeuing unfinished requests in index order.
    private enum RequestState {
        QUEUED, HTTP_ACTIVE, RESPONSE_PUBLISHING, HANDING_OFF, HANDED_OFF, DONE
    }

    @RequiredArgsConstructor
    private static final class RetryWait {
        private final WebResponse response;
        private final Instant retryAt;
        private volatile CompletableFuture<Void> timer;

        private boolean blocks(ScheduledRequest next) {
            return next.deadline != null && !next.deadline.isAfter(retryAt) && next.deadline.isAfter(Instant.now());
        }
    }

    private record HttpOutcome(HttpResponse<byte[]> response, Throwable failure) {
    }

    @RequiredArgsConstructor
    private static final class CancellableResponseFuture extends CompletableFuture<WebResponse> {
        private volatile CompletableFuture<?> activeOperation;
        private final ScheduledRequest request;
        private final Instant startedAt = Instant.now();
        private Duration waited = Duration.ZERO;

        private void track(CompletableFuture<?> operation) {
            activeOperation = operation;
            if (isCancelled()) {
                operation.cancel(true);
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (!super.cancel(mayInterruptIfRunning)) {
                return false;
            }
            CompletableFuture<?> operation = activeOperation;
            if (operation != null) {
                operation.cancel(mayInterruptIfRunning);
            }
            return true;
        }
    }

    static final class Lifecycle implements Registration {
        private final ForwardProxyConsumer consumer;
        private final AtomicBoolean cancelled = new AtomicBoolean();

        private Lifecycle(ForwardProxyConsumer consumer) {
            this.consumer = consumer;
        }

        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                consumer.stopAccepting();
                try {
                    while (!consumer.runningConsumers.isEmpty()) {
                        var snapshot = List.copyOf(consumer.runningConsumers.entrySet());
                        snapshot.forEach(entry -> entry.getValue().cancel());
                        snapshot.forEach(entry -> consumer.runningConsumers.remove(entry.getKey(), entry.getValue()));
                    }
                    consumer.awaitActiveRequests();
                    consumer.awaitPendingResponses();
                } finally {
                    consumer.httpClients.close();
                }
            }
        }

        boolean isRunning() {
            return !cancelled.get() && consumer.runningConsumers.get(consumer.consumerName)
                    instanceof DefaultTracker.TrackerRegistration workers && workers.isRunning();
        }

        void force() {
            consumer.forceActiveRequests();
        }
    }

    private static final class RedirectClients implements AutoCloseable {
        private final HttpClient redirecting;
        private final MemoizingSupplier<HttpClient> nonRedirecting;

        private RedirectClients(HttpClient redirecting, Supplier<HttpClient> nonRedirecting) {
            this.redirecting = Objects.requireNonNull(redirecting);
            this.nonRedirecting = memoize(() -> Objects.requireNonNull(nonRedirecting.get()));
        }

        private static RedirectClients single(HttpClient httpClient) {
            return new RedirectClients(httpClient, () -> httpClient);
        }

        private HttpClient client(RedirectPolicy policy) {
            return policy == RedirectPolicy.ALLOW ? redirecting : nonRedirecting.get();
        }

        private void shutdownNow() {
            try {
                redirecting.shutdownNow();
            } finally {
                if (nonRedirecting.isCached()) {
                    HttpClient client = nonRedirecting.get();
                    if (client != redirecting) {
                        client.shutdownNow();
                    }
                }
            }
        }

        @Override
        public void close() {
            try {
                redirecting.close();
            } finally {
                if (nonRedirecting.isCached()) {
                    HttpClient client = nonRedirecting.get();
                    if (client != redirecting) {
                        client.close();
                    }
                }
            }
        }
    }
}
