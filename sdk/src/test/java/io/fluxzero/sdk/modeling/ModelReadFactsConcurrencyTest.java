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
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelReconstruction;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.ModelGraphResolver;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

@Timeout(15)
class ModelReadFactsConcurrencyTest {
    @Test
    void standaloneAssertionAwaitsItsProvisionalProducerWithoutJoiningTheNextCommit() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client)) {
            run(app, new PutCounter("counter", 2));
            CheckCounter.invocations.set(0);
            CompletableFuture<?>[] producer = new CompletableFuture<?>[1];
            app.apply(fc -> {
                DeserializingMessage.forEachInBatch(List.of(message(app, "producer"), message(app, "follower")), current -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        client.pauseNextCommit.set(true);
                        producer[0] = fc.executeModelCommit(Message.asMessage(new AddCounter("counter", 4)));
                        assertFalse(client.pauseNextCommit.get(), "The producer must reach the transport gate");
                        assertFalse(producer[0].isDone());
                        return;
                    }
                    try {
                        CompletableFuture<Void> assertion = fc.executeModelAssertions(
                                Message.asMessage(new CheckCounter("counter", 5)));
                        assertEquals(1, CheckCounter.invocations.get(), "The provisional value must be rejected first");
                        assertFalse(assertion.isDone(), "The assertion must await its provisional producer");

                        // This independent write makes the original producer illegal on its storage retry.
                        run(other, new AddCounter("counter", 3));
                        client.release.complete(null);
                        RuntimeException rejected = assertThrows(RuntimeException.class, () -> producer[0].join());
                        assertInstanceOf(IllegalCommandException.class,
                                io.fluxzero.common.ObjectUtils.unwrapException(rejected));
                        assertion.join();
                        assertEquals(2, CheckCounter.invocations.get(), "The durable value must pass reevaluation");

                        Fluxzero.assertAndApply(new PutReceipt("receipt", 1));
                        assertFalse(client.commits.getLast().getReadModelIds().contains("counter"),
                                "A standalone assertion is not part of a later commit");
                        assertEquals(2, CheckCounter.invocations.get(), "A later commit does not repeat the assertion");
                    } finally {
                        client.release.complete(null);
                    }
                });
                return null;
            });
            assertEquals(5, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().value()).intValue());
        } finally {
            client.release.complete(null);
        }
    }

    @Test
    void joinedWorkerGraphReadRefreshesItsOwningMessageUnit() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client)) {
            run(app, new PutCounter("counter", 2));
            run(app, new PutLeaf("leaf", "counter", 3));
            app.apply(fc -> message(app, "handler").apply(current -> {
                assertEquals(3, Fluxzero.loadModel("leaf", Leaf.class).get().value());
                run(other, new PutLeaf("leaf", "counter", 5));

                Fluxzero.assertAndApply(new AddLeafOnWorker("counter"));
                assertEquals(7, Fluxzero.loadModel("counter", Counter.class).get().value(),
                        "The action must consume the coherently loaded child on its joined worker");
                assertEquals(5, retainedLeaf(client, "leaf"),
                        "The worker's authoritative read must refresh the owning handler's earlier fact");
                return null;
            }));
        }
    }

    @Test
    void joinedBulkReadKeepsTheChildrenBatchedAndRefreshesEveryDurableValue() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client)) {
            run(app, new PutCounter("counter", 2));
            for (int i = 1; i <= 3; i++) { run(app, new PutLeaf("leaf-" + i, "counter", i)); }
            app.apply(fc -> message(app, "handler").apply(current -> {
                for (int i = 1; i <= 3; i++) {
                    assertEquals(i, Fluxzero.loadModel("leaf-" + i, Leaf.class).get().value());
                    run(other, new PutLeaf("leaf-" + i, "counter", i + 10));
                }
                client.valueReads.clear();
                Fluxzero.assertAndApply(new AddLeavesOnWorker("counter"));
                List<List<String>> leafReads = client.valueReads.stream()
                        .filter(ids -> ids.stream().anyMatch(id -> id.startsWith("leaf-"))).toList();
                assertEquals(1, leafReads.size(), "All child histories must remain in one batched value read");
                assertEquals(Set.of("leaf-1", "leaf-2", "leaf-3"), Set.copyOf(leafReads.getFirst()));
                assertEquals(38, Fluxzero.loadModel("counter", Counter.class).get().value());
                for (int i = 1; i <= 3; i++) {
                    assertEquals(i + 10, retainedLeaf(client, "leaf-" + i),
                            "Every consumed durable child must refresh its existing unit fact");
                }
                return null;
            }));
        }
    }

    @Test
    void escapedPhysicalReadCannotRefreshTheUnitAfterItsActionEnds() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client);
             ExecutorService worker = Executors.newSingleThreadExecutor()) {
            run(app, new PutCounter("counter", 2));
            run(app, new PutLeaf("leaf", "counter", 3));
            EscapedLeafRead.worker = worker;
            EscapedLeafRead.entered = new CompletableFuture<>();
            CompletableFuture<Void> releaseRead = new CompletableFuture<>();
            AtomicBoolean pause = new AtomicBoolean(true);
            try {
                app.apply(fc -> message(app, "handler").apply(current -> {
                    assertEquals(3, Fluxzero.loadModel("leaf", Leaf.class).get().value());
                    run(other, new PutLeaf("leaf", "counter", 5));
                    client.beforeValueRead = ids -> {
                        if (ids.contains("leaf") && pause.compareAndSet(true, false)) {
                            EscapedLeafRead.entered.complete(null);
                            await(releaseRead);
                        }
                    };
                    try {
                        Fluxzero.assertAndApply(new EscapedLeafRead("counter"));
                        assertFalse(EscapedLeafRead.pending.isDone(), "The action must finish before the physical read");
                        assertFalse(client.commits.getLast().getReadModelIds().contains("leaf"));
                        releaseRead.complete(null);
                        assertEquals(5, await(EscapedLeafRead.pending).intValue());
                        assertEquals(3, retainedLeaf(client, "leaf"),
                                "An escaped physical read must not publish into its completed action's unit");
                        assertFalse(client.commits.getLast().getReadModelIds().contains("leaf"),
                                "Completing escaped work cannot extend an already submitted readset");
                        return null;
                    } finally {
                        releaseRead.complete(null);
                    }
                }));
            } finally {
                releaseRead.complete(null);
                client.beforeValueRead = ignored -> {};
                // Drain the worker before clearing the references used by its action.
                try { await(CompletableFuture.runAsync(() -> {}, worker)); }
                finally {
                    EscapedLeafRead.worker = null;
                    EscapedLeafRead.entered = null;
                    EscapedLeafRead.pending = null;
                }
            }
        }
    }

    @Test
    void failedPhysicalReadRestoresTheScopeBeforeReusingItsWorker() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client);
             ExecutorService worker = Executors.newSingleThreadExecutor()) {
            run(app, new PutCounter("counter", 2));
            run(app, new PutLeaf("failing-leaf", "counter", 3));
            run(app, new PutLeaf("independent-leaf", "counter", 4));
            ReadAfterWorkerFailure.worker = worker;
            ReadAfterWorkerFailure.repository = (ModelGraphResolver) app.modelRepository();
            ReadAfterWorkerFailure.failure = new IllegalStateException("Controlled child read failure");
            AtomicBoolean fail = new AtomicBoolean(true);
            try {
                app.apply(fc -> message(app, "handler").apply(current -> {
                    assertEquals(4, Fluxzero.loadModel("independent-leaf", Leaf.class).get().value());
                    run(other, new PutLeaf("independent-leaf", "counter", 6));
                    client.beforeValueRead = ids -> {
                        if (ids.contains("failing-leaf") && fail.compareAndSet(true, false)) {
                            throw ReadAfterWorkerFailure.failure;
                        }
                    };
                    Fluxzero.assertAndApply(new ReadAfterWorkerFailure("counter"));
                    assertFalse(fail.get(), "The physical child read must reach the injected failure");
                    assertEquals(4, retainedLeaf(client, "independent-leaf"),
                            "A later unscoped load on the same worker must not inherit the failed Graph read's unit");
                    return null;
                }));
            } finally {
                client.beforeValueRead = ignored -> {};
                try { await(CompletableFuture.runAsync(() -> {}, worker)); }
                finally {
                    ReadAfterWorkerFailure.worker = null;
                    ReadAfterWorkerFailure.repository = null;
                    ReadAfterWorkerFailure.failure = null;
                }
            }
        }
    }

    @Test
    void unreadGraphFromAnEarlierAttemptCannotJoinTheActiveRetryUnit() {
        RecordingClient client = new RecordingClient();
        try (Fluxzero app = application(client); Fluxzero other = application(client)) {
            run(app, new PutCounter("counter", 2));
            run(app, new PutLeaf("leaf", "counter", 3));
            ReadOldGeneration.invocations.set(0);
            AtomicInteger physicalReads = new AtomicInteger();
            try {
                app.apply(fc -> message(app, "handler").apply(current -> {
                    assertEquals(3, Fluxzero.loadModel("leaf", Leaf.class).get().value());
                    run(other, new PutLeaf("leaf", "counter", 5));
                    client.beforeValueRead = ids -> {
                        if (ids.contains("leaf")) {
                            assertEquals(2, ReadOldGeneration.invocations.get(),
                                    "The old Graph must remain unread until the retry is active");
                            assertNull(DeserializingMessage.getCurrent());
                            physicalReads.incrementAndGet();
                        }
                    };
                    Fluxzero.assertAndApply(new ReadOldGeneration("counter"));
                    assertEquals(2, ReadOldGeneration.invocations.get());
                    assertTrue(physicalReads.get() > 0, "The old view must actually load its durable child on the worker");
                    client.beforeValueRead = ignored -> {};
                    assertEquals(3, retainedLeaf(client, "leaf"),
                            "An old-generation Graph cannot refresh the active retry's handler unit");
                    assertFalse(client.commits.getLast().getReadModelIds().contains("leaf"),
                            "The old-generation value is not a dependency of the retry");
                    return null;
                }));
            } finally {
                client.beforeValueRead = ignored -> {};
                ReadOldGeneration.previous = null;
                ReadOldGeneration.invocations.set(0);
            }
        }
    }

    /** The leaf that the next action of this handler starts from. A handler read would load the current one instead. */
    private static int retainedLeaf(RecordingClient client, String leafId) {
        ObserveLeaf.firstObserved = null;
        ObserveLeaf.reads = client.reads;
        int reads = client.reads.get();
        Fluxzero.assertAndApply(new ObserveLeaf(leafId));
        assertEquals(reads, ObserveLeaf.readsBefore, "The action must take the leaf from the handler's read unit");
        return ObserveLeaf.firstObserved;
    }

    private static <T> T await(CompletableFuture<T> future) {
        return future.orTimeout(5, TimeUnit.SECONDS).join();
    }

    private static Fluxzero application(LocalClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    private static DeserializingMessage message(Fluxzero app, Object payload) {
        return new DeserializingMessage(Message.asMessage(payload), MessageType.COMMAND, app.serializer());
    }

    private static void run(Fluxzero app, Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

    @Model(searchable = false, cached = false)
    record Counter(@EntityId String counterId, int value) {}

    @Model(searchable = false, cached = false)
    record Receipt(@EntityId String receiptId, int value) {}

    @Model(searchable = false, cached = false)
    record Leaf(@EntityId String leafId,
                @Parent(value = Counter.class, pathInParent = "leaves") String counterId, int value) {}

    record PutCounter(String counterId, int value) {
        @Apply Counter apply(@jakarta.annotation.Nullable Counter previous) { return new Counter(counterId, value); }
    }

    record PutReceipt(String receiptId, int value) {
        @Apply Receipt apply(@jakarta.annotation.Nullable Receipt previous) { return new Receipt(receiptId, value); }
    }

    record PutLeaf(String leafId, String counterId, int value) {
        @Apply Leaf apply(@jakarta.annotation.Nullable Leaf previous) { return new Leaf(leafId, counterId, value); }
    }

    record AddCounter(String counterId, int quantity) {
        @AssertLegal void check(Counter counter) {
            if (counter.value() + quantity > 6) { throw new IllegalCommandException("Capacity exceeded"); }
        }
        @Apply Counter apply(Counter counter) { return new Counter(counterId, counter.value() + quantity); }
    }

    record CheckCounter(String counterId, int maximum) {
        static final AtomicInteger invocations = new AtomicInteger();
        @AssertLegal void check(Counter counter) {
            invocations.incrementAndGet();
            if (counter.value() > maximum) { throw new IllegalCommandException("Counter exceeds the maximum"); }
        }
    }

    record ObserveLeaf(String leafId) {
        static volatile Integer firstObserved;
        static volatile int readsBefore;
        static volatile AtomicInteger reads;

        /** An action that writes nothing verifies its inputs afterwards and can run again: keep what it started from. */
        @AssertLegal void check(Leaf leaf) {
            if (firstObserved == null) {
                firstObserved = leaf.value();
                readsBefore = reads.get();
            }
        }
    }

    record AddLeafOnWorker(String counterId) {
        @Apply Counter apply(Graph<Counter> counter) {
            counter.stateIndex();
            int addition = CompletableFuture.supplyAsync(() -> {
                assertNull(DeserializingMessage.getCurrent(), "The joined worker must not inherit the handler's thread locals");
                return counter.children(Leaf.class).getFirst().get().value();
            }).join();
            return new Counter(counterId, counter.get().value() + addition);
        }
    }

    record AddLeavesOnWorker(String counterId) {
        @Apply Counter apply(Graph<Counter> counter) {
            counter.stateIndex();
            int addition = CompletableFuture.supplyAsync(() -> counter.childModels(Leaf.class).stream()
                    .mapToInt(Leaf::value).sum()).join();
            return new Counter(counterId, counter.get().value() + addition);
        }
    }

    record EscapedLeafRead(String counterId) {
        static ExecutorService worker;
        static CompletableFuture<Void> entered;
        static CompletableFuture<Integer> pending;

        @Apply Counter apply(Graph<Counter> counter) {
            counter.stateIndex();
            Graph<Leaf> leaf = counter.children(Leaf.class).getFirst();
            pending = CompletableFuture.supplyAsync(() -> leaf.get().value(), worker);
            await(entered);
            return new Counter(counterId, counter.get().value() + 1);
        }
    }

    record ReadAfterWorkerFailure(String counterId) {
        static ExecutorService worker;
        static ModelGraphResolver repository;
        static RuntimeException failure;

        @Apply Counter apply(Graph<Counter> counter) {
            counter.stateIndex();
            Graph<Leaf> leaf = counter.children(Leaf.class).stream()
                    .filter(child -> child.id().equals("failing-leaf")).findFirst().orElseThrow();
            RuntimeException rejected = assertThrows(RuntimeException.class,
                    () -> await(CompletableFuture.supplyAsync(leaf::get, worker)));
            assertSame(failure, io.fluxzero.common.ObjectUtils.unwrapException(rejected));
            int independent = await(CompletableFuture.supplyAsync(() -> {
                assertNull(DeserializingMessage.getCurrent());
                return ((Leaf) repository.loadCurrentGraphValue("independent-leaf", Leaf.class).entity().get()).value();
            }, worker));
            assertEquals(6, independent, "The reused worker must complete a fresh, independent physical load");
            return new Counter(counterId, counter.get().value() + 1);
        }
    }

    record ReadOldGeneration(String counterId) {
        static final AtomicInteger invocations = new AtomicInteger();
        static Graph<Leaf> previous;

        @Apply Counter apply(Counter counter) {
            // A plain Model input permits fact preparation; injecting Graph would select coherence up front.
            Graph<Counter> graph = Fluxzero.loadGraph(counterId, Counter.class);
            if (invocations.incrementAndGet() == 1) {
                previous = graph.children(Leaf.class).getFirst();
                graph.stateIndex();
                throw new AssertionError("Observing the boundary must force a coherent retry");
            }
            graph.stateIndex();
            assertEquals(5, await(CompletableFuture.supplyAsync(() -> previous.get().value())).intValue());
            return new Counter(counterId, counter.value() + 1);
        }
    }

    private static final class RecordingClient extends LocalClient {
        final List<CommitModels> commits = new CopyOnWriteArrayList<>();
        final AtomicInteger reads = new AtomicInteger();
        final List<List<String>> valueReads = new CopyOnWriteArrayList<>();
        volatile Consumer<List<String>> beforeValueRead = ignored -> {};
        final AtomicBoolean pauseNextCommit = new AtomicBoolean();
        final CompletableFuture<Void> release = new CompletableFuture<>();

        RecordingClient() { super(Duration.ofMinutes(10)); }

        @Override protected EventStoreClient createEventStoreClient() {
            EventStoreClient source = super.createEventStoreClient();
            EventStoreClient result = spy(source);
            doAnswer(invocation -> {
                reads.incrementAndGet();
                GetModelEvents request = invocation.getArgument(0);
                List<String> ids = request.getRequests().stream().filter(stream -> stream.getMaxSize() > 0)
                        .map(stream -> stream.getModelId()).toList();
                if (!ids.isEmpty()) { observeValues(ids); }
                return source.getModelEvents(request);
            })
                    .when(result).getModelEvents(any());
            doAnswer(invocation -> {
                reads.incrementAndGet();
                GetModelReconstruction request = invocation.getArgument(0);
                if (request.getMaxSize() > 0) { observeValues(List.of(request.getModelId())); }
                return source.getModelReconstruction(request);
            })
                    .when(result).getModelReconstruction(any());
            doAnswer(invocation -> { reads.incrementAndGet(); return source.getModelGraph(invocation.getArgument(0)); })
                    .when(result).getModelGraph(any());
            doAnswer(invocation -> {
                CommitModels commit = invocation.getArgument(0);
                commits.add(commit);
                return pauseNextCommit.compareAndSet(true, false)
                        ? release.thenCompose(ignored -> source.commitModels(commit)) : source.commitModels(commit);
            }).when(result).commitModels(any());
            return result;
        }

        private void observeValues(List<String> ids) {
            valueReads.add(ids);
            beforeValueRead.accept(ids);
        }
    }
}
