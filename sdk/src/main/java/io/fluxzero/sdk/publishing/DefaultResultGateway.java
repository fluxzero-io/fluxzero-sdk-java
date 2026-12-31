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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.Backlog;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.internal.BinaryWire;
import io.fluxzero.common.jfr.FluxzeroJfr;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.publishing.client.WebsocketGatewayClient;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.With;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static io.fluxzero.common.MessageType.RESULT;
import static io.fluxzero.common.ObjectUtils.cpuExecutor;
import static io.fluxzero.common.ObjectUtils.cpuParallelism;
import static io.fluxzero.common.ObjectUtils.newWorkerPool;
import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;

/**
 * Default implementation of the {@link ResultGateway} interface for sending response messages.
 * <p>
 * This class is responsible for handling responses to commands, queries, dispatching the result message to the
 * specified target using a {@link GatewayClient}.
 * <p>
 * The dispatch process utilizes the {@link DispatchInterceptor} and {@link ResponseMapper} to modify or monitor
 * messages before they are sent.
 *
 * @see ResultGateway
 */
@AllArgsConstructor
public class DefaultResultGateway extends AbstractNamespaced<ResultGateway> implements ResultGateway, AutoCloseable {

    private static final int PARALLEL_SERIALIZATION_THRESHOLD = Math.max(
            2, Integer.getInteger("fluxzero.parallelResultSerializationThreshold", 256));
    private static final int RESULT_BATCH_SIZE = Math.max(
            1, Integer.getInteger("fluxzero.resultBatchSize", 16_384));
    private static final long RESULT_BATCH_COLLECTION_NANOS = Math.max(
            0L, Long.getLong("fluxzero.resultBatchCollectionNanos", 1_000_000L));
    public DefaultResultGateway(Client client, Serializer serializer, DispatchInterceptor dispatchInterceptor, ResponseMapper responseMapper) {
        this.client = client;
        this.serializer = serializer;
        this.dispatchInterceptor = dispatchInterceptor;
        this.responseMapper = responseMapper;
    }

    @With
    private final Client client;
    private Guarantee defaultGuarantee = Guarantee.STORED;
    private final Serializer serializer;
    private final DispatchInterceptor dispatchInterceptor;
    private final ResponseMapper responseMapper;
    private final AtomicLong responseQueueDepth = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<CompletableFuture<Void>> recoveries = ConcurrentHashMap.newKeySet();
    @Getter(lazy = true, value = lombok.AccessLevel.PRIVATE)
    private final ExecutorService recoveryExecutor = newWorkerPool("result-recovery", 4);
    @Getter(lazy = true)
    private final GatewayClient gatewayClient = client.getGatewayClient(RESULT);
    @Getter(lazy = true)
    private final Backlog<PreparedResponse> responseBacklog = Backlog.forAsyncConsumer(
            this::publishBatch,
            RESULT_BATCH_SIZE,
            response -> 1L,
            RESULT_BATCH_SIZE,
            1,
            Duration.ofNanos(RESULT_BATCH_COLLECTION_NANOS));

    @Override
    protected ResultGateway createForNamespace(String namespace) {
        return withClient(client.forNamespace(namespace));
    }

    @Override
    public CompletableFuture<Void> respond(Object payload, Metadata metadata, String target, Integer requestId,
                                           Guarantee guarantee) {
        CommitAttempt.beforeEffect();
        try {
            SerializedMessage serializedMessage = interceptDispatch(payload, metadata);
            if (serializedMessage == null) {
                return CompletableFuture.completedFuture(null);
            }
            serializedMessage.setTarget(target);
            serializedMessage.setRequestId(requestId);
            return AsyncCompletionScope.register(getGatewayClient().append(resolveGuarantee(guarantee), serializedMessage));
        } catch (Exception e) {
            String responseDescription = Objects.toString(payload != null && ifClass(payload) == null
                    ? payload.getClass() : payload);
            throw new GatewayException(FluxzeroErrors.responseDispatchFailed(
                    responseDescription, target, requestId, e), e);
        }
    }

    /**
     * Enqueues an automatically published handler response for ordered, context-preserving batch serialization.
     *
     * <p>The originating handler context is captured before the response is enqueued. Mapping, interception and
     * serialization then run with that context active on the result workers, allowing the complete response pipeline
     * to overlap with subsequent tracking work. Monitoring and appending remain ordered. The returned future completes
     * when the resulting transport append completes.</p>
     */
    public CompletableFuture<Void> respondBatched(Object response, String target, Integer requestId) {
        return respondBatched(response, target, requestId, null);
    }

    /**
     * Enqueues an automatically published handler response and delegates asynchronous preparation failures to the
     * originating consumer's error handler.
     */
    public CompletableFuture<Void> respondBatched(Object response, String target, Integer requestId,
                                                   ResultPreparationErrorHandler errorHandler) {
        return enqueueBatched(response, target, requestId, errorHandler, true);
    }

    /**
     * Enqueues an automatically published handler response without allocating an individual completion future outside an active batch completion scope.
     *
     * <p>The ordered result backlog still waits for the actual transport append before publishing its next batch.
     * This method is intended for consumers that explicitly do not await asynchronous result publication.</p>
     */
    public void respondBatchedAndForget(Object response, String target, Integer requestId,
                                        ResultPreparationErrorHandler errorHandler) {
        enqueueBatched(response, target, requestId, errorHandler, false);
    }

    private CompletableFuture<Void> enqueueBatched(Object response, String target, Integer requestId,
                                                   ResultPreparationErrorHandler errorHandler,
                                                   boolean trackCompletion) {
        trackCompletion |= AsyncCompletionScope.isActive();
        ThreadLocalContext.Snapshot context = ThreadLocalContext.capture();
        BatchResponse batchResponse = BatchResponse.of(response, target, requestId);
        if (!(getGatewayClient() instanceof WebsocketGatewayClient)) {
            CompletableFuture<Void> result = respond(
                    batchResponse.payload(), batchResponse.metadata(), target, requestId, Guarantee.DEFAULT);
            return trackCompletion ? result : null;
        }
        PreparedResponse prepared = new PreparedResponse(
                batchResponse.payload(), batchResponse.metadata(), target, requestId, context,
                CompositeDispatchInterceptor.requiresMonitoring(dispatchInterceptor, RESULT), errorHandler,
                trackCompletion ? AsyncCompletionScope.register(new CompletableFuture<>()) : null,
                FluxzeroJfr.batchEnabled() ? System.nanoTime() : 0L);
        try {
            enqueue(prepared);
        } catch (RuntimeException | Error failure) {
            complete(prepared, failure);
            throw failure;
        }
        return prepared.dispatched();
    }

    private CompletableFuture<Void> publishBatch(List<PreparedResponse> responses) {
        int size = responses.size();
        long queueDepth = responseQueueDepth.addAndGet(-size);
        FluxzeroJfr.Batch event = resultBatchEvent(responses, queueDepth);
        long preparationStarted = event == null ? 0L : System.nanoTime();
        boolean hasMonitoring = false;
        for (int index = 0; index < size; index++) {
            if (responses.get(index).monitor()) {
                hasMonitoring = true;
                break;
            }
        }
        Message[] messages = hasMonitoring ? new Message[size] : null;
        SerializedMessage[] serialized = new SerializedMessage[size];
        Throwable[] failures = new Throwable[size];
        if (size < PARALLEL_SERIALIZATION_THRESHOLD) {
            prepareRange(responses, messages, serialized, failures, 0, size);
        } else {
            int taskCount = Math.min(size, Math.max(2, (cpuParallelism() - 1) * 4));
            AtomicInteger nextTask = new AtomicInteger();
            Runnable prepare = () -> {
                for (int taskIndex; (taskIndex = nextTask.getAndIncrement()) < taskCount;) {
                    int start = (int) ((long) size * taskIndex / taskCount);
                    int end = (int) ((long) size * (taskIndex + 1) / taskCount);
                    prepareRange(responses, messages, serialized, failures, start, end);
                }
            };
            // Preserve the backlog worker's CPU contribution and let workers claim additional ranges as needed.
            List<CompletableFuture<Void>> workers = new ArrayList<>();
            for (int worker = 1; worker < Math.min(taskCount, cpuParallelism()); worker++) {
                workers.add(CompletableFuture.runAsync(prepare, cpuExecutor()));
            }
            prepare.run();
            workers.forEach(CompletableFuture::join);
        }

        PreparedResponse[] published = new PreparedResponse[size];
        int publishedSize = 0;
        ThreadLocalContext.Snapshot workerContext = hasMonitoring ? ThreadLocalContext.capture() : null;
        ThreadLocalContext.Activation activation = hasMonitoring ? ThreadLocalContext.openActivation() : null;
        try {
            for (int index = 0; index < size; index++) {
                PreparedResponse response = responses.get(index);
                if (failures[index] != null) {
                    if (activation != null) {
                        activation.use(workerContext);
                    }
                    handlePreparationFailure(response, failures[index]);
                    continue;
                }
                if (serialized[index] == null) {
                    if (activation != null) {
                        activation.use(workerContext);
                    }
                    complete(response, null);
                    continue;
                }
                if (response.monitor()) {
                    try {
                        activation.use(response.context());
                        dispatchInterceptor.monitorDispatch(
                                messages[index], RESULT, null, client.namespace(), false);
                    } catch (Throwable e) {
                        activation.use(workerContext);
                        handlePreparationFailure(response, e);
                        continue;
                    }
                }
                serialized[publishedSize] = serialized[index];
                published[publishedSize++] = response;
            }
        } finally {
            if (activation != null) {
                activation.close();
            }
        }
        if (publishedSize == 0) {
            if (event != null) {
                event.preparationNanos = System.nanoTime() - preparationStarted;
            }
            FluxzeroJfr.finish(event, null);
            return CompletableFuture.completedFuture(null);
        }

        SerializedMessage[] appendBatch = publishedSize == serialized.length
                ? serialized : Arrays.copyOf(serialized, publishedSize);
        PreparedResponse[] appendedResponses = publishedSize == published.length
                ? published : Arrays.copyOf(published, publishedSize);
        long appendStarted = 0L;
        if (event != null) {
            event.outputItemCount = publishedSize;
            event.preparationNanos = System.nanoTime() - preparationStarted;
            long bytes = 0L;
            for (SerializedMessage message : appendBatch) {
                bytes += message.getBytes();
            }
            event.bytes = bytes;
            appendStarted = System.nanoTime();
        }
        CompletableFuture<Void> result;
        try {
            result = getGatewayClient().append(defaultGuarantee, appendBatch);
        } catch (Throwable e) {
            result = CompletableFuture.failedFuture(e);
        }
        boolean hasTrackedCompletions = false;
        for (PreparedResponse response : appendedResponses) {
            if (response.dispatched() != null) {
                hasTrackedCompletions = true;
                break;
            }
        }
        if (hasTrackedCompletions) {
            result.whenComplete((ignored, failure) -> {
                for (PreparedResponse response : appendedResponses) {
                    complete(response, failure);
                }
            });
        }
        if (event != null) {
            long publicationStarted = appendStarted;
            result.whenComplete((ignored, failure) -> {
                event.publicationNanos = System.nanoTime() - publicationStarted;
                FluxzeroJfr.finish(event, failure);
            });
        }
        return result;
    }

    private void enqueue(PreparedResponse response) {
        if (closed.get()) {
            throw new IllegalStateException("Result gateway has closed");
        }
        responseQueueDepth.incrementAndGet();
        try {
            getResponseBacklog().addUntracked(response);
        } catch (RuntimeException | Error failure) {
            responseQueueDepth.decrementAndGet();
            throw failure;
        }
    }

    private static FluxzeroJfr.Batch resultBatchEvent(
            List<PreparedResponse> responses, long queueDepth) {
        if (!FluxzeroJfr.batchEnabled()) {
            return null;
        }
        long now = System.nanoTime();
        long enqueued = responses.getFirst().enqueuedNanos();
        FluxzeroJfr.Batch event = FluxzeroJfr.startBatch(
                "sdk.result-gateway", "publish", RESULT.name(), responses.size(), 0L,
                Math.max(0L, queueDepth), 0L);
        event.queueWaitNanos = enqueued == 0L ? 0L : Math.max(0L, now - enqueued);
        return event;
    }

    private void prepareRange(List<PreparedResponse> responses, Message[] messages, SerializedMessage[] serialized,
                              Throwable[] failures, int start, int end) {
        try (ThreadLocalContext.Activation activation = ThreadLocalContext.openActivation()) {
            for (int index = start; index < end; index++) {
                PreparedResponse response = responses.get(index);
                try {
                    activation.use(response.context());
                    Message message = dispatchInterceptor.interceptDispatch(
                            responseMapper.map(response.payload(), response.metadata()),
                            RESULT, null, client.namespace());
                    if (message == null) {
                        continue;
                    }
                    SerializedMessage result = dispatchInterceptor.modifySerializedMessage(
                            message.serialize(serializer), message, RESULT, null);
                    if (result == null) {
                        continue;
                    }
                    result.setTarget(response.target());
                    result.setRequestId(response.requestId());
                    if (response.monitor()) {
                        messages[index] = message;
                    }
                    serialized[index] = BinaryWire.prepareEnvelope(result);
                } catch (Throwable e) {
                    failures[index] = e;
                }
            }
        }
    }

    private void handlePreparationFailure(PreparedResponse response, Throwable failure) {
        if (response.errorHandler() == null) {
            complete(response, failure);
            return;
        }
        CompletableFuture<Void> completion = new CompletableFuture<>();
        completion.whenComplete((ignored, recoveryFailure) -> {
            recoveries.remove(completion);
            complete(response, recoveryFailure);
        });
        synchronized (this) {
            if (closed.get()) {
                completion.completeExceptionally(new IllegalStateException("Result gateway has closed"));
                return;
            }
            recoveries.add(completion);
            try {
                // Built-in retry handlers wait for their retry future. The retry is published by the response
                // backlog, so recovery must run on independently owned workers and leave that backlog free to drain.
                getRecoveryExecutor().execute(() -> recoverResponse(response, failure, completion));
            } catch (RuntimeException schedulingFailure) {
                completion.completeExceptionally(schedulingFailure);
            }
        }
    }

    private void recoverResponse(PreparedResponse response, Throwable failure, CompletableFuture<Void> completion) {
        if (completion.isDone()) {
            return;
        }
        try {
            CompletionStage<Void> recovery = response.context().supply(() -> response.errorHandler().handle(
                    failure, () -> enqueueRetry(response)));
            if (recovery == null) {
                completion.complete(null);
            } else {
                recovery.whenComplete((ignored, recoveryFailure) -> {
                    if (recoveryFailure == null) {
                        completion.complete(null);
                    } else {
                        completion.completeExceptionally(recoveryFailure);
                    }
                });
            }
        } catch (Throwable e) {
            completion.completeExceptionally(e);
        }
    }

    private static void complete(PreparedResponse response, Throwable failure) {
        CompletableFuture<Void> completion = response.dispatched();
        if (completion == null) {
            return;
        }
        if (failure == null) {
            completion.complete(null);
        } else {
            completion.completeExceptionally(failure);
        }
    }

    private CompletableFuture<Void> enqueueRetry(PreparedResponse response) {
        PreparedResponse retry = new PreparedResponse(
                response.payload(), response.metadata(), response.target(), response.requestId(), response.context(),
                response.monitor(), null, new CompletableFuture<>(),
                FluxzeroJfr.batchEnabled() ? System.nanoTime() : 0L);
        enqueue(retry);
        return retry.dispatched();
    }

    protected SerializedMessage interceptDispatch(Object payload, Metadata metadata) {
        Message message = dispatchInterceptor.interceptDispatch(
                responseMapper.map(payload, metadata), RESULT, null, client.namespace());
        SerializedMessage serializedMessage = message == null ? null
                : dispatchInterceptor.modifySerializedMessage(message.serialize(serializer), message, RESULT, null);
        if (serializedMessage != null) {
            dispatchInterceptor.monitorDispatch(message, RESULT, null, client.namespace(), false);
        }
        return serializedMessage;
    }

    private record BatchResponse(Object payload, Metadata metadata, String target, Integer requestId) {

        private static BatchResponse of(Object response, String target, Integer requestId) {
            return response instanceof Message message
                    ? new BatchResponse(message.getPayload(), message.getMetadata(), target, requestId)
                    : new BatchResponse(response, Metadata.empty(), target, requestId);
        }
    }

    private record PreparedResponse(Object payload, Metadata metadata, String target, Integer requestId,
                                    ThreadLocalContext.Snapshot context, boolean monitor,
                                    ResultPreparationErrorHandler errorHandler, CompletableFuture<Void> dispatched,
                                    long enqueuedNanos) {
    }

    /** Handles an asynchronous result-preparation failure and may retry the supplied publication. */
    @FunctionalInterface
    public interface ResultPreparationErrorHandler {
        /**
         * Handles a result-preparation failure with access to a retry operation; the returned stage represents
         * completion of the selected recovery action.
         */
        CompletionStage<Void> handle(Throwable failure, Supplier<CompletableFuture<Void>> retry);
    }

    @Override
    public void close() {
        List<CompletableFuture<Void>> pendingRecoveries;
        synchronized (this) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            pendingRecoveries = List.copyOf(recoveries);
        }
        getRecoveryExecutor().shutdownNow();
        pendingRecoveries.forEach(recovery -> recovery.completeExceptionally(
                new IllegalStateException("Result gateway has closed")));
        super.close();
        getResponseBacklog().shutDown();
    }

    /** Configures the concrete application delivery default before first use; namespace copies inherit it. */
    public DefaultResultGateway withDefaultGuarantee(Guarantee guarantee) {
        if (java.util.Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        return this;
    }

    private Guarantee resolveGuarantee(Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
    }
}
