/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository.Commit;
import io.fluxzero.sdk.publishing.dataprotection.DataProtectionInterceptor;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.Invocation;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;

/** Short-lived ownership of the original automatic command, independent of speculative Model attempts. */
@Slf4j
final class ProtectedCommand implements Commit.SubmissionObserver {
    private final String messageId;
    private final KeyValueClient store;
    private final Set<String> unused;
    private final CompletableFuture<Void> position;
    private CompletableFuture<?> commits;
    private int unanswered;
    private int attempt;
    private int evaluated;

    // Wrap only the automatic handler. The outer boundary also observes validation and authorization
    // failures before the Model pipeline starts, and registers the position barrier before async handoff.
    static Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() { return delegate.getConsumerFilter(); }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                HandlerInvoker invoker = delegate.getInvokerOrNull(message);
                if (invoker == null) { return null; }
                ProtectedCommand command = prepare(message);
                if (command == null) { return invoker; }
                return new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                    @Override
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        int attempt = command.begin();
                        message.putContext(ProtectedCommand.class, command);
                        var handled = Invocation.handlingCompletion(message);
                        Object result;
                        try {
                            result = delegate.invoke(combiner);
                        } catch (Throwable failure) {
                            command.finish(attempt, message, failure, handled);
                            throw failure;
                        }
                        command.finish(attempt, message, result, handled);
                        return result;
                    }
                };
            }
        };
    }

    private static ProtectedCommand prepare(DeserializingMessage message) {
        Long index = message.getIndex();
        Tracker tracker = index == null ? null : Tracker.current.get();
        if (index != null && (tracker == null || tracker.getMessageType() != MessageType.COMMAND
                              || tracker.getConfiguration().storePositionManually())) {
            // The SDK cannot establish a durable input boundary for manually acknowledged consumption.
            return null;
        }
        // An upcaster may replace or drop references. Only the original input owns releasable keys.
        var original = tracker == null ? null : tracker.originalMessage(index, message.getMessageId());
        if (tracker != null && original == null) { return null; }
        if (original == null ? !message.containsMetadata(DataProtectionInterceptor.METADATA_KEY)
                : !original.metadataContainsKey(DataProtectionInterceptor.METADATA_KEY)) { return null; }
        var metadata = original == null ? message.getMetadata() : original.getMetadata();
        List<String> keys = DataProtectionInterceptor.managedKeys(metadata);
        String namespace = metadata.get(DataProtectionInterceptor.NAMESPACE_METADATA_KEY);
        if (keys.isEmpty() || namespace == null || message.isSplitCommand()
            || !DataProtectionInterceptor.releasesAutomaticCommand(message)) { return null; }
        var client = Fluxzero.get().client();
        var owner = client.forNamespace(namespace.isEmpty() ? null : namespace);
        var writer = client.forNamespace(ClientUtils.getConsumerNamespace(message));
        // A legacy Model writer may already have accepted these keys without registering any links.
        // On redelivery, even an apparent no-op cannot safely release them.
        var events = writer.getEventStoreClient();
        if (!events.sameProtectedNamespace(ClientUtils.protectedNamespace(owner), ClientUtils.protectedNamespace(writer))
            || !events.supportsProtectedValueErasure() || !owner.getKeyValueClient().supportsProtectedValueErasure()) {
            return null;
        }
        var position = new CompletableFuture<Void>();
        if (tracker == null) {
            position.complete(null);
        } else {
            tracker.afterPositionStored(index, () -> position.complete(null));
        }
        String originalOwner = metadata.get(DataProtectionInterceptor.OWNER_METADATA_KEY);
        return new ProtectedCommand(originalOwner == null ? message.getMessageId() : originalOwner,
                                    owner.getKeyValueClient(), keys, position);
    }

    private ProtectedCommand(String messageId, KeyValueClient store, java.util.Collection<String> keys, CompletableFuture<Void> position) {
        this.messageId = messageId;
        this.store = store;
        unused = new HashSet<>(keys);
        this.position = position;
    }

    private synchronized int begin() {
        return ++attempt;
    }

    // Every handler retry and every Model conflict retry shares this ownership record.
    @Override
    public synchronized void submitting() {
        unanswered++;
    }

    @Override
    public synchronized void confirmed(CommitModels submitted, CommitModelsResult result) {
        if (result.isAccepted() && !result.isDuplicate()) {
            // A foreign Model cannot register a link in this store. Still retain its reused input.
            for (var step : submitted.getSubsteps()) {
                unused.removeAll(DataProtectionInterceptor.managedKeys(step.getEvent()));
                if (unused.isEmpty()) { break; }
            }
        }
        unanswered--;
    }

    synchronized void evaluating() {
        evaluated = attempt;
    }

    synchronized void observeCommit(CompletableFuture<Object> completion) {
        commits = commits == null || commits.isDone() ? completion : CompletableFuture.allOf(commits, completion);
    }

    private void finish(int number, DeserializingMessage message, Object result, CompletableFuture<Void> handled) {
        CompletionStage<?> outer = result instanceof CompletionStage<?> stage
                ? stage : CompletableFuture.completedFuture(result);
        var returned = outer.handle((value, error) -> error != null || value instanceof Throwable);
        returned.thenCombine(handled, (failed, ignored) -> failed)
                .thenCombine(position, (failed, ignored) -> failed)
                .thenAccept(failed -> {
                    CompletableFuture<?> work;
                    synchronized (this) {
                        // A skipped invocation has neither a Model evaluation nor a rejection.
                        if (attempt != number || !failed && evaluated != number) { return; }
                        work = commits;
                    }
                    var publication = Invocation.resultPublicationBarrier(message);
                    var settled = work == null ? publication : CompletableFuture.allOf(work, publication);
                    settled.whenComplete((ignored, failure) -> release(number));
                });
    }

    private void release(int number) {
        List<String> keys;
        synchronized (this) {
            // A failed evaluation is final once handled. A failed submission may have reached the store.
            if (attempt != number || unanswered != 0 || unused.isEmpty()) { return; }
            keys = List.copyOf(unused);
        }
        try {
            // Late recovery can finish on the very worker that must process the release acknowledgement.
            AsyncCompletionScope.takeOwnership(() -> store.releaseProtectedValues(messageId, keys))
                    .whenComplete((ignored, failure) -> {
                        if (failure != null) { logReleaseFailure(failure); }
                    });
        } catch (RuntimeException e) {
            logReleaseFailure(e);
        }
    }

    private static void logReleaseFailure(Throwable failure) {
        // The input has finished. Never repeat business processing because cleanup failed.
        log.warn("Could not release unused protected command values ({})", failure.getClass().getSimpleName());
    }
}
