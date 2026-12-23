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
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.ModelReadFactsTest.Left;
import io.fluxzero.sdk.modeling.ModelReadFactsTest.PutLeft;
import io.fluxzero.sdk.modeling.ModelReadFactsTest.PutRight;
import io.fluxzero.sdk.modeling.ModelReadFactsTest.RecordingClient;
import io.fluxzero.sdk.modeling.ModelReadFactsTest.Right;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class ModelReadFactsEntryPointTest {

    @Test
    void graphTargetCommitRefreshesTheHandlersReadUnit() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client)) {
            run(app, new PutLeft("left", 2));
            client.commits.clear();
            inMessage(app, () -> {
                assertEquals(2, Fluxzero.loadModel("left", Left.class).get().value());
                Graph<Left> updated = Fluxzero.loadGraph("left", Left.class)
                        .assertAndApply(new PutLeft("left", 5));
                assertEquals(5, updated.get().value());
                int readsAfterCommit = client.reads.get();
                Fluxzero.assertAndApply(new AddLeft("left", 3));
                assertEquals(readsAfterCommit, client.reads.get(), "The next action starts from the accepted state");
                assertEquals(8, Fluxzero.loadModel("left", Left.class).get().value());
            });
            assertEquals(2, client.commits.size());
            app.cache().clear();
            assertEquals(8L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void graphTargetCommitValidatesAndConsumesTheStandaloneAssertion() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            CheckRight.assertions.set(0);
            inMessage(app, () -> {
                Fluxzero.assertLegal(new CheckRight("right", 3));
                Fluxzero.loadGraph("left", Left.class).assertAndApply(new PutLeft("left", 4));
                assertTrue(client.commits.getLast().getReadModelIds().contains("right"));
                Fluxzero.assertAndApply(new PutLeft("left", 5));
                assertFalse(client.commits.getLast().getReadModelIds().contains("right"),
                            "The successful target commit consumes the pending assertion");
            });
            assertEquals(1, CheckRight.assertions.get(), "An unchanged assertion is not executed again");
            assertEquals(2, client.commits.size());
        }
    }

    @Test
    void graphTargetCommitCannotIgnoreAChangedStandaloneAssertion() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client); Fluxzero other = app(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            CheckRight.assertions.set(0);
            AtomicInteger handlers = new AtomicInteger();
            assertThrows(RuntimeException.class, () -> inMessage(app, () -> {
                handlers.incrementAndGet();
                Fluxzero.assertLegal(new CheckRight("right", 3));
                run(other, new PutRight("right", 5));
                Fluxzero.loadGraph("left", Left.class).assertAndApply(new PutLeft("left", 4));
            }));
            assertEquals(1, handlers.get());
            assertEquals(2, CheckRight.assertions.get());
            app.cache().clear();
            assertEquals(2L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void atomicReplacementCannotIgnoreAChangedStandaloneAssertion(boolean compareAndSet) {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client); Fluxzero other = app(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Graph<Left> target = Fluxzero.loadGraph("left", Left.class);
                assertEquals(2, target.get().value());
                Fluxzero.assertLegal(new CheckRight("right", 3));
                run(other, new PutRight("right", 5));
                boolean accepted;
                try {
                    if (compareAndSet) {
                        accepted = target.compareAndSet(new Left("left", 4));
                    } else {
                        target.updateAndGet(graph -> graph.update(before -> new Left("left", 4)));
                        accepted = true;
                    }
                } catch (IllegalCommandException | ModelCommitConflictException rejected) {
                    accepted = false;
                }
                assertFalse(accepted, "An explicitly executed assertion protects the next atomic replacement too");
            });
            app.cache().clear();
            assertEquals(2L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedAtomicReplacementValidatesAndConsumesTheStandaloneAssertion(boolean compareAndSet) {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            client.commits.clear();
            CheckRight.assertions.set(0);
            inMessage(app, () -> {
                Fluxzero.assertLegal(new CheckRight("right", 3));
                Graph<Left> target = Fluxzero.loadGraph("left", Left.class);
                if (compareAndSet) {
                    assertTrue(target.compareAndSet(new Left("left", 4)));
                } else {
                    assertEquals(4, target.updateAndGet(graph -> graph.update(before -> new Left("left", 4)))
                            .get().value());
                }
                assertTrue(client.commits.getLast().getReadModelIds().contains("right"));
                assertEquals(2, CheckRight.assertions.get(), "Atomic preparation rechecks at its fresh durable boundary");
                Fluxzero.assertAndApply(new PutLeft("left", 5));
                assertFalse(client.commits.getLast().getReadModelIds().contains("right"),
                            "Only the accepted atomic replacement consumes the pending assertion");
            });
            assertEquals(2, CheckRight.assertions.get());
            assertEquals(2, client.commits.size());
            app.cache().clear();
            assertEquals(5L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void failedAtomicComparisonRetainsTheStandaloneAssertionForTheNextCommit() {
        RecordingClient client = new RecordingClient(true);
        try (Fluxzero app = app(client); Fluxzero other = app(client)) {
            run(app, new PutLeft("left", 2));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                Graph<Left> stale = Fluxzero.loadGraph("left", Left.class);
                assertEquals(2, stale.get().value());
                Fluxzero.assertLegal(new CheckRight("right", 3));
                run(other, new PutLeft("left", 3));
                assertFalse(stale.compareAndSet(new Left("left", 4)));
                run(other, new PutRight("right", 5));
                assertThrows(IllegalCommandException.class, () -> Fluxzero.assertAndApply(new PutLeft("left", 6)));
            });
            app.cache().clear();
            assertEquals(3L, app.apply(fc -> Fluxzero.loadModel("left", Left.class).get().value()).longValue());
        }
    }

    @Test
    void deadlineCutoffReevaluationPreservesIndependentReadIndices() {
        DeadlineClient client = new DeadlineClient();
        Instant start = Instant.parse("2050-01-01T00:00:00Z");
        Clock clock = Clock.fixed(start, ZoneOffset.UTC);
        client.setClock(clock);
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .configureModelConflictHandling(ModelConflictPolicy.FAIL, ModelConflictResolver.retryIfAllowed(), 0)
                .build(client); Fluxzero other = app(client)) {
            app.withClock(clock);
            other.withClock(clock);
            Instant oldDeadline = start.plusSeconds(3600);
            Instant newDeadline = oldDeadline.plusSeconds(3600);
            run(app, new PutDeadlineLeft("left", 2, oldDeadline));
            run(app, new PutRight("right", 3));
            inMessage(app, () -> {
                assertEquals(2, Fluxzero.loadModel("left", DeadlineLeft.class).get().value());
                run(other, new PutRight("right", 4));
                client.commits.clear();
                client.forceDeadlineReevaluation = true;
                Fluxzero.assertAndApply(new AddPairAndRenew("left", "right", newDeadline));
                assertEquals(6, Fluxzero.loadModel("left", DeadlineLeft.class).get().value());
            });
            assertEquals(2, client.commits.size(), "Deadline reevaluation does not consume a conflict retry");
            CommitModels first = client.commits.getFirst(), second = client.commits.getLast();
            assertTrue(first.hasReadStateIndices());
            assertTrue(first.getReadModelStateIndices().stream().distinct().count() > 1);
            assertEquals(first.getReadModelIds(), second.getReadModelIds());
            assertEquals(first.getReadModelStateIndices(), second.getReadModelStateIndices());
            assertEquals(first.getReadRelationshipStateIndices(), second.getReadRelationshipStateIndices());
            assertEquals(first.getCommitId(), second.getCommitId());
            assertEquals(oldDeadline.toEpochMilli(), first.getDeadlineUpdates().getFirst().previousDeadline());
            assertTrue(second.getDeadlineUpdates().isEmpty(), "Expired work is not replaced after the cutoff");
            assertEquals(6L, app.apply(fc -> Fluxzero.loadModel("left", DeadlineLeft.class).get().value()).longValue());
            app.cache().clear();
            assertEquals(6L, app.apply(fc -> Fluxzero.loadModel("left", DeadlineLeft.class).get().value()).longValue());
            assertEquals(newDeadline, app.apply(fc -> Fluxzero.loadModel("left", DeadlineLeft.class).get().due()));
        }
    }

    private static Fluxzero app(LocalClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    private static void run(Fluxzero app, Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

    private static void inMessage(Fluxzero app, Runnable action) {
        app.apply(fc -> new DeserializingMessage(Message.asMessage("handler"), MessageType.COMMAND, fc.serializer())
                .apply(message -> { action.run(); return null; }));
    }

    record AddLeft(String leftId, long quantity) {
        @Apply Left apply(Left before) { return new Left(leftId, before.value() + quantity); }
    }

    record CheckRight(String rightId, long maximum) {
        static final AtomicInteger assertions = new AtomicInteger();

        @AssertLegal void check(Right right) {
            assertions.incrementAndGet();
            if (right.value() > maximum) { throw new IllegalCommandException("Too large"); }
        }
    }

    @Model(searchable = false, cached = false)
    record DeadlineLeft(@EntityId String leftId, long value, Instant due) {
        @Deadline Schedule expiry() { return new Schedule("expire", due); }
    }

    record PutDeadlineLeft(String leftId, long value, Instant due) {
        @Apply DeadlineLeft apply(@jakarta.annotation.Nullable DeadlineLeft before) {
            return new DeadlineLeft(leftId, value, due);
        }
    }

    record AddPairAndRenew(String leftId, String rightId, Instant due) {
        @Apply DeadlineLeft apply(DeadlineLeft left, Right right) {
            return new DeadlineLeft(leftId, left.value() + right.value(), due);
        }
    }

    private static final class DeadlineClient extends LocalClient {
        final List<CommitModels> commits = new ArrayList<>();
        boolean forceDeadlineReevaluation;

        DeadlineClient() { super(Duration.ofMinutes(10)); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient source = super.createEventStoreClient();
            EventStoreClient result = spy(source);
            doReturn(true).when(result).supportsModelReadFacts();
            doAnswer(invocation -> {
                CommitModels commit = invocation.getArgument(0);
                commits.add(commit);
                if (forceDeadlineReevaluation) {
                    forceDeadlineReevaluation = false;
                    assertTrue(commit.hasReadStateIndices());
                    assertEquals(1, commit.getDeadlineUpdates().size());
                    Long cutoff = commit.getDeadlineUpdates().getFirst().previousDeadline();
                    assertNotNull(cutoff);
                    return CompletableFuture.completedFuture(CommitModelsResult.reevaluateDeadlines(
                            commit.getRequestId(), commit.getCommitId(), cutoff));
                }
                return source.commitModels(commit);
            }).when(result).commitModels(any());
            return result;
        }
    }
}
