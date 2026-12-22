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

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ModelReadFactsTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void independentReadsUseNegotiatedProtocol(boolean supported) {
        RecordingClient client = new RecordingClient(supported);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Fluxzero.loadModel("left", Left.class).get();
                run(app, new PutRight("right", 4));
                client.commits.clear();
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                return null;
            });
            CommitModels commit = client.commits.getFirst();
            assertEquals(supported, commit.hasReadStateIndices());
            assertEquals(6L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
            app.cache().clear();
            assertEquals(6L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void explicitBoundaryForcesCoherentEvaluationEvenWhenApplicationCatchesTheSignal() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            run(app, new ObserveBoundary("left", "right"));
            assertFalse(client.commits.getFirst().hasReadStateIndices());
            long observed = app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value());
            assertTrue(observed >= 0L);
            app.cache().clear();
            assertEquals(observed, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void externalPublicationFallbackReevaluatesAssertionsWithoutConsumingConflictBudget() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                     .configureModelConflictHandling(io.fluxzero.common.api.modeling.ModelConflictPolicy.FAIL,
                             ModelConflictResolver.retryIfAllowed(), 0).build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Fluxzero.loadModel("left", Left.class).get();
                run(app, new PutRight("right", 4));
                client.commits.clear();
                client.coherentFallback = true;
                AddPair.assertions.set(0);
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                return null;
            });
            assertEquals(2, client.commits.size());
            assertTrue(client.commits.getFirst().hasReadStateIndices());
            assertFalse(client.commits.getLast().hasReadStateIndices());
            assertEquals(client.commits.getFirst().getCommitId(), client.commits.getLast().getCommitId());
            assertEquals(2, AddPair.assertions.get());
        }
    }

    @Test
    void explicitActionsShareReadsAndRetainTheFirstAcceptedWrite() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                int afterFirst = client.reads.get();
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                assertEquals(afterFirst, client.reads.get(), "The second action reuses both facts, including the first write");
                return null;
            }));
            assertEquals(2, client.commits.size());
            assertEquals(8L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void staleUnitRejectionIsRecheckedWithoutRepeatingAnEarlierCommit() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            RequireRight.assertions.set(0);
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                run(other, new PutRight("right", 5));
                Fluxzero.assertAndApply(new RequireRight("left", "right"));
                assertEquals(5, Fluxzero.loadModel("right", Right.class).get().value());
                int reads = client.reads.get();
                Fluxzero.assertAndApply(new RequireRight("left", "right"));
                assertEquals(reads, client.reads.get(), "Successful retry refreshes read-only unit facts too");
                return null;
            }));
            assertEquals(3, RequireRight.assertions.get());
            assertEquals(4, client.commits.size(), "Only the three actions and the external write commit");
            assertEquals(15L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dynamicGraphRetryRefreshesTheReadOnlyUnitFact(boolean identityFirst) {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            RequireDynamicRight.assertions.set(0);
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                run(other, new PutRight("right", 5));
                Fluxzero.assertAndApply(new RequireDynamicRight("left", "right", identityFirst));
                assertEquals(5, Fluxzero.loadModel("right", Right.class).get().value());
                int reads = client.reads.get();
                Fluxzero.assertAndApply(new RequireDynamicRight("left", "right", identityFirst));
                assertEquals(reads, client.reads.get(), "Successful retry refreshes read-only unit facts too");
                return null;
            }));
            assertEquals(3, RequireDynamicRight.assertions.get());
            assertEquals(4, client.commits.size(), "Only the three actions and the external write commit");
            assertEquals(15L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void handlerReadsAreReusedButUnrelatedHandlerReadsAreNotValidated() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            run(app, new PutRight("unrelated", 7));
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                assertEquals(2, Fluxzero.loadModel("left", Left.class).get().value());
                assertEquals(7, Fluxzero.loadModel("unrelated", Right.class).get().value());
                run(other, new PutRight("unrelated", 9));
                client.commits.clear();
                int before = client.reads.get();
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                assertEquals(1, client.reads.get() - before, "Only the unread Right requires storage");
                assertEquals(1, client.commits.size());
                assertFalse(client.commits.getFirst().getReadModelIds().contains("unrelated"));
                return null;
            }));
        }
    }

    @Test
    void standaloneAssertionIsValidatedByTheNextCommitWithoutRepeatingItWhenUnchanged() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            CheckRight.assertions.set(0);
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                Fluxzero.assertLegal(new CheckRight("right", 3));
                Fluxzero.assertAndApply(new PutLeft("left", 4));
                assertTrue(client.commits.getLast().getReadModelIds().contains("right"));
                Fluxzero.assertAndApply(new PutLeft("left", 5));
                assertFalse(client.commits.getLast().getReadModelIds().contains("right"), "Consumed assertion is not retained forever");
                return null;
            }));
            assertEquals(1, CheckRight.assertions.get());
        }
    }

    @Test
    void staleStandaloneAssertionIsRepeatedOnConflictWithoutRepeatingTheHandler() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            CheckRight.assertions.set(0);
            AtomicInteger handlers = new AtomicInteger();
            assertThrows(RuntimeException.class, () -> app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                handlers.incrementAndGet();
                Fluxzero.assertLegal(new CheckRight("right", 3));
                run(other, new PutRight("right", 5));
                Fluxzero.assertAndApply(new PutLeft("left", 4));
                return null;
            })));
            assertEquals(1, handlers.get());
            assertEquals(2, CheckRight.assertions.get());
            assertEquals(2L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void standaloneRejectionDoesNotValidateStaleFacts() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutRight("right", 5));
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                assertEquals(5, Fluxzero.loadModel("right", Right.class).get().value());
                run(other, new PutRight("right", 3));
                int before = client.reads.get();
                assertThrows(RuntimeException.class, () -> Fluxzero.assertLegal(new CheckRight("right", 3)));
                assertEquals(before, client.reads.get(), "Standalone rejection has no prevalidation");
                return null;
            }));
        }
    }

    @Test
    void graphReadsInTheHandlerFeedTheNextActionWithoutBeingLoadedAgain() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                    Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer()).apply(message -> {
                assertEquals(2, Fluxzero.loadCurrentGraph("left", Left.class).get().value());
                assertEquals(3, Fluxzero.loadCurrentGraph("right", Right.class).get().value());
                int before = client.reads.get();
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                assertEquals(before, client.reads.get());
                return null;
            }));
        }
    }

    @Test
    void anOlderGraphConsumedLastCannotBorrowTheNewerViewsBoundary() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            ReadOldLast.between.set(() -> run(other, new PutLeft("left", 7)));
            client.commits.clear();
            run(app, new ReadOldLast("left", "right"));
            assertEquals(14L, app.apply(fc -> Fluxzero.loadModel("right", Right.class).get().value()).longValue());
            app.cache().clear();
            assertEquals(14L, app.apply(fc -> Fluxzero.loadModel("right", Right.class).get().value()).longValue());
        } finally { ReadOldLast.between.set(null); }
    }

    record ReadOldLast(String leftId, String rightId) {
        static final java.util.concurrent.atomic.AtomicReference<Runnable> between = new java.util.concurrent.atomic.AtomicReference<>();
        @Apply Right apply(Right right) {
            Graph<Left> old = Fluxzero.loadCurrentGraph(leftId, Left.class);
            old.children();
            Runnable race = between.getAndSet(null);
            if (race != null) { race.run(); }
            ((io.fluxzero.sdk.persisting.repository.DefaultModelRepository) Fluxzero.get().modelRepository()).endCurrentGraphSharing();
            long latest = Fluxzero.loadCurrentGraph(leftId, Left.class).get().value();
            return new Right(rightId, latest + old.get().value());
        }
    }

    @Test
    void aNoOpDoesNotConsumeAnUncommittedStandaloneAssertion() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Fluxzero.assertLegal(new CheckRight("right", 3));
                int commits = client.commits.size();
                Fluxzero.assertAndApply(new PutLeft("left", 2));
                assertEquals(commits, client.commits.size());
                run(other, new PutRight("right", 5));
                assertThrows(RuntimeException.class, () -> Fluxzero.assertAndApply(new PutLeft("left", 4)));
                return null;
            });
            assertEquals(2L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void completionOnAnotherThreadUpdatesTheOwningMessageUnit() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                assertEquals(2, Fluxzero.loadModel("left", Left.class).get().value());
                client.deferCompletion = true;
                var pending = Fluxzero.assertAndApplyAsync(new AddPair("left", "right"));
                Runnable completion;
                try { completion = client.completions.poll(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                assertNotNull(completion, "The asynchronous action must reach commit submission");
                CompletableFuture.runAsync(completion, executor).join();
                pending.join();
                client.deferCompletion = false;
                assertEquals(5, Fluxzero.loadModel("left", Left.class).get().value());
                int reads = client.reads.get();
                Fluxzero.assertAndApply(new AddPair("left", "right"));
                assertEquals(reads, client.reads.get());
                assertEquals(8, Fluxzero.loadModel("left", Left.class).get().value());
                return null;
            });
        }
    }

    @Test
    void reversedAsyncCompletionsCannotRestoreAnOlderAcceptedValue() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            inMessage(app, () -> {
                assertEquals(2, Fluxzero.loadModel("left", Left.class).get().value());
                client.deferCompletion = true;
                var first = Fluxzero.assertAndApplyAsync(new PutLeft("left", 5));
                Runnable firstCompletion;
                try { firstCompletion = client.completions.poll(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                assertNotNull(firstCompletion);
                client.deferCompletion = false;
                Fluxzero.assertAndApplyAsync(new PutLeft("left", 8))
                        .orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
                assertEquals(8, Fluxzero.loadModel("left", Left.class).get().value());
                firstCompletion.run();
                first.join();
                assertEquals(8, Fluxzero.loadModel("left", Left.class).get().value());
                return null;
            });
        }
    }

    private static <T> T inMessage(Fluxzero app, java.util.function.Supplier<T> action) {
        return app.apply(fc -> new io.fluxzero.sdk.common.serialization.DeserializingMessage(
                Message.asMessage("handler"), io.fluxzero.common.MessageType.COMMAND, fc.serializer())
                .apply(message -> action.get()));
    }

    record CheckRight(String rightId, long maximum) {
        static final AtomicInteger assertions = new AtomicInteger();
        @AssertLegal void check(Right right) {
            assertions.incrementAndGet();
            if (right.value() > maximum) { throw new io.fluxzero.sdk.tracking.handling.IllegalCommandException("Too large"); }
        }
    }

    @Test
    void runtimeRetryRetainsTheFinalDynamicReadInsteadOfTheRejectedAttempt() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                assertEquals(3, Fluxzero.loadModel("right", Right.class).get().value());
                client.beforeCommit = request -> {
                    client.beforeCommit = ignored -> {};
                    run(other, new PutRight("right", 5));
                };
                Fluxzero.assertAndApply(new DynamicAdd("left", "right"));
                assertEquals(5, Fluxzero.loadModel("right", Right.class).get().value());
                int reads = client.reads.get();
                Fluxzero.assertAndApply(new DynamicAdd("left", "right"));
                assertEquals(reads, client.reads.get());
                return null;
            });
            assertEquals(12L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    record DynamicAdd(String leftId, String rightId) {
        @Apply Left apply(Left left) {
            Graph<Right> right = Fluxzero.loadGraph(rightId, Right.class);
            if (right.isEmpty()) { throw new IllegalStateException("Missing right"); }
            return new Left(leftId, left.value() + right.get().value());
        }
    }

    @Test
    void selectedChildReadRefreshesTheUnitAfterCoherentPreparation() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero other = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutFactChild("child", "left", 3));
            inMessage(app, () -> {
                assertEquals(3, Fluxzero.loadModel("child", FactChild.class).get().value());
                run(other, new PutFactChild("child", "left", 5));
                Fluxzero.assertAndApply(new AddSelectedChild("left"));
                assertEquals(5, Fluxzero.loadModel("child", FactChild.class).get().value());
                return null;
            });
            assertEquals(7L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Model(searchable = false, cached = false)
    record FactChild(@EntityId String childId, @Parent(value = Left.class, pathInParent = "children") String leftId,
                     long value) {}
    record PutFactChild(String childId, String leftId, long value) {
        @Apply FactChild apply(@jakarta.annotation.Nullable FactChild before) { return new FactChild(childId, leftId, value); }
    }
    record AddSelectedChild(String leftId) {
        @Apply Left apply(Graph<Left> left) {
            left.stateIndex(); // Deliberately request a coherent input before selecting one child's value.
            return new Left(leftId, left.get().value() + left.children(FactChild.class).getFirst().get().value());
        }
    }

    @Test
    void aSettledBatchOverlayNeverBecomesADurableUnitFact() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Entity<Right> before = Fluxzero.loadModel("right", Right.class);
                var resolution = new MutationPlan.Resolution(List.of(new MutationPlan.ResolvedModel(
                        "right", Right.class, MutationPlan.Access.READ_ONLY, List.of("rightId"))), List.of());
                long boundary = ((ModelRoot<?>) before).stateIndex();
                CommitAttempt loaded = CommitAttempt.create(boundary, resolution, java.util.Map.of("right", before))
                        .withValues(java.util.Map.of("right", new Right("right", 99)));
                // No live batch remains: provenance must survive independently of producer completion.
                var repository = (io.fluxzero.sdk.persisting.repository.DefaultModelRepository) app.modelRepository();
                repository.retainFreshCurrentReads(loaded, java.util.Set.of());
                assertEquals(3, Fluxzero.loadModel("right", Right.class).get().value());
                return null;
            });
        }
    }

    private static void run(Fluxzero app, Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

    @Model(searchable = false, cached = false) record Left(@EntityId String leftId, long value) {}
    @Model(searchable = false, cached = false) record Right(@EntityId String rightId, long value) {}
    record PutLeft(String leftId, long value) { @Apply Left apply(@jakarta.annotation.Nullable Left previous) { return new Left(leftId, value); } }
    record PutRight(String rightId, long value) { @Apply Right apply(@jakarta.annotation.Nullable Right previous) { return new Right(rightId, value); } }
    record AddPair(String leftId, String rightId) {
        static final AtomicInteger assertions = new AtomicInteger();
        @AssertLegal void check(Left left, Right right) { assertions.incrementAndGet(); }
        @Apply Left apply(Left left, Right right) { return new Left(leftId, left.value() + right.value()); }
    }
    record RequireDynamicRight(String leftId, String rightId, boolean identityFirst) {
        static final AtomicInteger assertions = new AtomicInteger();
        @AssertLegal void check() {
            assertions.incrementAndGet();
            if (read().value() < 5) {
                throw new IllegalStateException("Right is not ready");
            }
        }
        @Apply Left apply(Left left) {
            return new Left(leftId, left.value() + read().value());
        }
        private Right read() {
            Graph<Right> graph = Fluxzero.loadGraph(rightId, Right.class);
            if (identityFirst) { assertTrue(graph.isPresent()); }
            return graph.get();
        }
    }

    record RequireRight(String leftId, String rightId) {
        static final AtomicInteger assertions = new AtomicInteger();
        @AssertLegal void check(Right right) {
            assertions.incrementAndGet();
            if (right.value() < 5) { throw new IllegalStateException("Right is not ready"); }
        }
        @Apply Left apply(Left left, Right right) { return new Left(leftId, left.value() + right.value()); }
    }
    record ObserveBoundary(String leftId, String rightId) {
        @Apply Left apply(Left left) {
            long boundary;
            try { boundary = Fluxzero.loadGraph(rightId, Right.class).stateIndex(); }
            catch (RuntimeException ignored) { boundary = -1L; }
            return new Left(leftId, boundary);
        }
    }

    static final class RecordingClient extends LocalClient {
        final boolean supported;
        final List<CommitModels> commits = new ArrayList<>();
        java.util.function.Consumer<CommitModels> beforeCommit = ignored -> {};
        boolean coherentFallback;
        boolean deferCompletion;
        final java.util.concurrent.BlockingQueue<Runnable> completions = new java.util.concurrent.LinkedBlockingQueue<>();
        final AtomicInteger reads = new AtomicInteger();
        RecordingClient(boolean supported) { super(java.time.Duration.ofMinutes(10)); this.supported = supported; }
        @Override protected EventStoreClient createEventStoreClient() {
            EventStoreClient source = super.createEventStoreClient();
            EventStoreClient result = spy(source);
            doReturn(supported).when(result).supportsModelReadFacts();
            doAnswer(invocation -> { reads.incrementAndGet(); return source.getModelEvents(invocation.getArgument(0)); })
                    .when(result).getModelEvents(any());
            doAnswer(invocation -> { reads.incrementAndGet(); return source.getModelReconstruction(invocation.getArgument(0)); })
                    .when(result).getModelReconstruction(any());
            doAnswer(invocation -> { reads.incrementAndGet(); return source.getModelGraph(invocation.getArgument(0)); })
                    .when(result).getModelGraph(any());
            doAnswer(invocation -> {
                CommitModels commit = invocation.getArgument(0);
                commits.add(commit);
                beforeCommit.accept(commit);
                if (coherentFallback && commit.hasReadStateIndices()) {
                    long boundary = source.getModelEvents(new GetModelEvents(List.of(), ModelReadBoundary.current(), 0)).getStateIndex();
                    return CompletableFuture.completedFuture(CommitModelsResult.rebase(
                            commit.getRequestId(), commit.getCommitId(), List.of(), boundary));
                }
                CompletableFuture<CommitModelsResult> stored = source.commitModels(commit);
                if (deferCompletion) {
                    CompletableFuture<CommitModelsResult> deferred = new CompletableFuture<>();
                    completions.add(() -> stored.whenComplete((value, error) -> {
                        if (error == null) { deferred.complete(value); } else { deferred.completeExceptionally(error); }
                    }));
                    return deferred;
                }
                return stored;
            }).when(result).commitModels(any());
            return result;
        }
    }
}
