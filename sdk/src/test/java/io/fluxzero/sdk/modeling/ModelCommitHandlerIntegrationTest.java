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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.FilterContent;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.common.MessageType.COMMAND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ModelCommitHandlerIntegrationTest {

    @Test
    @Timeout(10)
    void synchronousFixtureCompletesModelConflictRetryBeforeCheckingResults() {
        Thread caller = Thread.currentThread();
        AtomicInteger conflicts = new AtomicInteger();
        TestFixture fixture = TestFixture.create(DefaultFluxzero.builder().configureModelConflictHandling(
                io.fluxzero.common.api.modeling.ModelConflictPolicy.DEFAULT, context -> {
                    assertSame(caller, Thread.currentThread(), "synchronous fixture must not race retry completion");
                    conflicts.incrementAndGet();
                    return ModelConflictResolver.retryIfAllowed().resolve(context);
                }, 3));
        fixture.givenCommands(new CreateAncestorCustomer("customer-before", "before"),
                              new CreateAncestorCustomer("customer-after", "after"),
                              new SetAncestorOrder("selection-order", "customer-before"),
                              new CreateAncestorReport("selection-report"));
        UpdateAncestorReport.assertions.set(0);
        UpdateAncestorReport.applies.set(0);
        UpdateAncestorReport.beforeApply.set(() -> {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                executor.submit(() -> fixture.getFluxzero().apply(fluxzero -> {
                    Fluxzero.assertAndApply(new SetAncestorOrder("selection-order", "customer-after"));
                    return null;
                })).get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            fixture.whenCommand(new UpdateAncestorReport("selection-report", "selection-order"))
                    .expectSuccessfulResult()
                    .expectNoErrors()
                    .expectThat(fluxzero -> {
                        assertEquals(1, conflicts.get());
                        assertEquals(2, UpdateAncestorReport.assertions.get());
                        assertEquals(2, UpdateAncestorReport.applies.get());
                        assertEquals("after", fluxzero.modelRepository()
                                .load("selection-report", AncestorReport.class).get().customerName());
                        fluxzero.cache().clear();
                        assertEquals("after", fluxzero.modelRepository()
                                .load("selection-report", AncestorReport.class).get().customerName());
                    });
        } finally {
            UpdateAncestorReport.beforeApply.set(null);
        }
    }

    @Test
    @Timeout(10)
    void acceptRebasesWhenAnAssertionLoadedRootChangesItsApplyAncestor() {
        for (boolean initiallyMissing : List.of(false, true)) {
            TestFixture fixture = TestFixture.create(DefaultFluxzero.builder().configureModelConflictHandling(
                    io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT,
                    ModelConflictResolver.retryIfAllowed(), 3));
            fixture.givenCommands(new CreateAncestorCustomer("customer-before", "before"),
                                  new CreateAncestorCustomer("customer-after", "after"),
                                  new SetAncestorOrder("selection-order", initiallyMissing ? null : "customer-before"),
                                  new CreateAncestorReport("selection-report"));
            UpdateAncestorReport.assertions.set(0);
            UpdateAncestorReport.applies.set(0);
            UpdateAncestorReport.beforeApply.set(() -> CompletableFuture.runAsync(() ->
                    fixture.getFluxzero().apply(fluxzero -> {
                        Fluxzero.assertAndApply(new SetAncestorOrder("selection-order", "customer-after"));
                        return null;
                    })).join());
            try {
                fixture.whenCommand(new UpdateAncestorReport("selection-report", "selection-order"))
                        .expectThat(fluxzero -> {
                            assertTrue(UpdateAncestorReport.applies.get() > 0,
                                       "Apply must be selected; initiallyMissing=" + initiallyMissing);
                            assertEquals("after", fluxzero.modelRepository()
                                    .load("selection-report", AncestorReport.class).get().customerName());
                            assertEquals(1, UpdateAncestorReport.assertions.get(), "ACCEPT must not rerun assertions");
                            assertEquals(2, UpdateAncestorReport.applies.get(), "Reparenting must reapply at the new boundary");
                        });
            } finally {
                UpdateAncestorReport.beforeApply.set(null);
            }
        }
    }

    @Model(searchable = false)
    private record AncestorCustomer(@EntityId String customerId, String name) {
    }

    private record CreateAncestorCustomer(String customerId, String name) {
        @Apply
        AncestorCustomer apply() {
            return new AncestorCustomer(customerId, name);
        }
    }

    @Model(searchable = false)
    private record AncestorOrder(@EntityId String orderId, @Parent(AncestorCustomer.class) String customerId) {
    }

    private record SetAncestorOrder(String orderId, String customerId) {
        @Apply
        AncestorOrder apply(@Nullable AncestorOrder existing) {
            return new AncestorOrder(orderId, customerId);
        }
    }

    @Model(searchable = false)
    private record AncestorReport(@EntityId String reportId, String customerName) {
    }

    private record CreateAncestorReport(String reportId) {
        @Apply
        AncestorReport apply() {
            return new AncestorReport(reportId, "initial");
        }
    }

    private record UpdateAncestorReport(String reportId, String orderId) {
        private static final AtomicReference<Runnable> beforeApply = new AtomicReference<>();
        private static final AtomicInteger assertions = new AtomicInteger();
        private static final AtomicInteger applies = new AtomicInteger();

        @AssertLegal
        void check(AncestorOrder order) {
            assertions.incrementAndGet();
            Runnable concurrentWrite = beforeApply.getAndSet(null);
            if (concurrentWrite != null) {
                concurrentWrite.run();
            }
        }

        @Apply
        AncestorReport apply(AncestorReport report, @Nullable AncestorCustomer customer) {
            applies.incrementAndGet();
            return new AncestorReport(reportId, customer == null ? "missing" : customer.name());
        }
    }

    @Test
    void absentGraphCreationCannotOverwriteAConcurrentCreate() {
        AccountId id = new AccountId("concurrent-graph-create");
        TestFixture.create()
                .givenCommands(new CreateAccount(new AccountId("unrelated"), 1))
                .whenExecuting(ignored -> {
                    Graph<Account> staged = Fluxzero.loadGraph(id).stageChanges()
                            .update(value -> new Account(id, value == null ? 1 : value.balance() + 1));
                    Fluxzero.sendCommandAndWait(new CreateAccount(id, 41));
                    staged.commit();
                })
                .expectExceptionalResult(ModelErrors.ALREADY_EXISTS_EXCEPTION)
                .expectThat(fluxzero -> {
                    fluxzero.cache().clear();
                    assertEquals(41, Fluxzero.loadModel(id).get().balance());
                });
    }

    @Test
    void returningAnEmptyGraphAfterAnotherCommitPreservesTheAbsentHead() {
        TestFixture.create()
                .givenCommands(new CreateAccount(new AccountId("unrelated"), 1))
                .whenCommand(new ReturnEmptyGraph(new AccountId("absent")))
                .expectSuccessfulResult()
                .expectNoErrors()
                .expectThat(ignored -> assertNull(Fluxzero.loadModel(new AccountId("absent")).get()));
    }

    @Test
    void existingGraphUpdateReevaluatesAfterAConcurrentUpdate() {
        AccountId id = new AccountId("concurrent-graph-update");
        TestFixture.create()
                .givenCommands(new CreateAccount(id, 10), new CreateAccount(new AccountId("unrelated"), 1))
                .whenExecuting(ignored -> {
                    Graph<Account> staged = Fluxzero.loadModel(id).stageChanges()
                            .update(value -> new Account(id, value.balance() + 1));
                    Fluxzero.sendCommandAndWait(new ApplyTargetedCredit(id, 30));
                    staged.commit();
                })
                .expectSuccessfulResult()
                .expectNoErrors()
                .expectThat(fluxzero -> {
                    fluxzero.cache().clear();
                    assertEquals(41, Fluxzero.loadModel(id).get().balance());
                });
    }

    @Test
    void explainsGraphApplyInsideAnInterceptor() {
        AccountId id = new AccountId("credit");
        TestFixture.create(Account.class)
                .givenCommands(new CreateAccount(id, 10))
                .whenExecuting(ignored -> Fluxzero.loadGraph(id).assertAndApply(new ApplyCreditInsideInterceptor(id)))
                .expectNoEvents()
                .expectThat(fc -> assertEquals(10, fc.modelRepository().load(id).get().balance()))
                .verifyExceptionalResult(error -> assertTrue(
                        error.toString().contains("Graph.apply") && error.toString().contains("@InterceptApply"),
                        error::toString));
    }

    @ParameterizedTest
    @EnumSource(AppliedGraphResult.class)
    void anAppliedDeletionCannotBeReturnedAsAStagedGraphDeletion(AppliedGraphResult result) {
        AccountId id = new AccountId("deletion");
        TestFixture.create(Account.class)
                .givenCommands(new CreateAccount(id, 10))
                .whenExecuting(ignored -> Fluxzero.loadGraph(id).assertAndApply(new ReturnAppliedDeletion(id, result)))
                .expectNoEvents()
                .expectThat(fc -> {
                    assertEquals(1L, fc.eventStore().getEvents(id.toString()).count());
                    fc.cache().clear();
                    assertEquals(10, fc.modelRepository().load(id).get().balance());
                })
                .verifyExceptionalResult(error -> assertTrue(error.getMessage().contains("return the update payload"),
                                                            error::toString));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graphEnvelopeContextRetainsCompleteMoves(boolean async) {
        FamilyRootId firstRootId = new FamilyRootId("context-first");
        FamilyRootId secondRootId = new FamilyRootId("context-second");
        FamilyChildId childId = new FamilyChildId("context-child");
        List<List<Graph<FamilyRoot>>> observations = java.util.stream.IntStream.range(0, 12)
                .mapToObj(ignored -> (List<Graph<FamilyRoot>>) new CopyOnWriteArrayList<Graph<FamilyRoot>>())
                .toList();
        TestFixture fixture = TestFixture.create();
        if (async) {
            fixture = fixture.async();
        }
        fixture.registerHandlers(
                        new Object() {
                            @HandleEvent
                            void onEvent(Graph<FamilyRoot> graph, DeserializingMessage message, Metadata metadata) {
                                recordGraphContext(observations.get(0), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(Graph<FamilyRoot> graph, DeserializingMessage message, Metadata metadata) {
                                recordGraphContext(observations.get(6), graph, message.toMessage(), metadata);
                            }
                        },
                        new Object() {
                            @HandleEvent
                            void onEvent(DeserializingMessage message, Graph<FamilyRoot> graph, Metadata metadata) {
                                recordGraphContext(observations.get(1), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(DeserializingMessage message, Graph<FamilyRoot> graph, Metadata metadata) {
                                recordGraphContext(observations.get(7), graph, message.toMessage(), metadata);
                            }
                        },
                        new Object() {
                            @HandleEvent
                            void onEvent(DeserializingMessage message, Metadata metadata, Graph<FamilyRoot> graph) {
                                recordGraphContext(observations.get(2), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(DeserializingMessage message, Metadata metadata, Graph<FamilyRoot> graph) {
                                recordGraphContext(observations.get(8), graph, message.toMessage(), metadata);
                            }
                        },
                        new Object() {
                            @HandleEvent
                            void onEvent(Graph<FamilyRoot> graph, Metadata metadata, DeserializingMessage message) {
                                recordGraphContext(observations.get(3), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(Graph<FamilyRoot> graph, Metadata metadata, DeserializingMessage message) {
                                recordGraphContext(observations.get(9), graph, message.toMessage(), metadata);
                            }
                        },
                        new Object() {
                            @HandleEvent
                            void onEvent(Metadata metadata, Graph<FamilyRoot> graph, DeserializingMessage message) {
                                recordGraphContext(observations.get(4), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(Metadata metadata, Graph<FamilyRoot> graph, DeserializingMessage message) {
                                recordGraphContext(observations.get(10), graph, message.toMessage(), metadata);
                            }
                        },
                        new Object() {
                            @HandleEvent
                            void onEvent(Metadata metadata, DeserializingMessage message, Graph<FamilyRoot> graph) {
                                recordGraphContext(observations.get(5), graph, message.toMessage(), metadata);
                            }

                            @HandleNotification
                            void onNotification(Metadata metadata, DeserializingMessage message, Graph<FamilyRoot> graph) {
                                recordGraphContext(observations.get(11), graph, message.toMessage(), metadata);
                            }
                        })
                .givenCommands(new CreateFamilyRoot(firstRootId, "first"),
                               new CreateFamilyRoot(secondRootId, "second"),
                               new CreateFamilyChild(childId, firstRootId, "child"))
                .whenCommand(new Message(new MoveFamilyChild(childId, secondRootId),
                                         Metadata.of("context", "context-token")))
                .expectNoErrors()
                .expectThat(ignored -> observations.forEach(graphs -> {
                    assertMovedChildGraphs(graphs, firstRootId, secondRootId, childId);
                }));
    }

    private static void recordGraphContext(List<Graph<FamilyRoot>> observations, Graph<FamilyRoot> graph,
                                           Message message, Metadata metadata) {
        if (message.getPayload() instanceof MoveFamilyChild) {
            assertEquals(message.getMetadata(), metadata);
            assertEquals("context-token", metadata.get("context"));
            observations.add(graph);
        }
    }

    private static void assertMovedChildGraphs(
            List<Graph<FamilyRoot>> graphs,
            FamilyRootId firstRootId,
            FamilyRootId secondRootId,
            FamilyChildId childId) {
        assertEquals(2, graphs.size());
        Graph<FamilyRoot> first = graphs.stream()
                .filter(graph -> firstRootId.equals(
                        graph.get().familyRootId()))
                .findFirst().orElseThrow();
        Graph<FamilyRoot> second = graphs.stream()
                .filter(graph -> secondRootId.equals(
                        graph.get().familyRootId()))
                .findFirst().orElseThrow();

        assertTrue(first.childModels("children", FamilyChild.class).isEmpty());
        assertEquals(
                List.of(childId),
                first.previous().childModels("children", FamilyChild.class)
                        .stream().map(FamilyChild::familyChildId).toList());
        assertEquals(
                List.of(childId),
                second.childModels("children", FamilyChild.class)
                        .stream().map(FamilyChild::familyChildId).toList());
        assertTrue(second.previous()
                           .childModels("children", FamilyChild.class)
                           .isEmpty());
    }

    @Test
    void trackedEventHandlerInjectsAffectedModelValueAndGraph() {
        AtomicReference<List<Object>> handled =
                new AtomicReference<>();
        AccountId accountId =
                new AccountId("event-parameter");

        TestFixture.createAsync(
                        new AffectedModelEventHandler(handled))
                .whenCommand(
                        new CreateAccount(accountId, 42))
                .expectTrue(fluxzero -> {
                    List<Object> expected = List.of(
                            new Account(accountId, 42),
                            new Account(accountId, 42));
                    long deadline = System.nanoTime()
                                    + Duration.ofSeconds(5)
                                            .toNanos();
                    while (!expected.equals(handled.get())
                           && System.nanoTime() < deadline) {
                        Thread.sleep(10L);
                    }
                    return expected.equals(handled.get());
                });
    }

    @Test
    void collectionApplyCreatesModelsAndRejectsAnExistingIdentity() {
        AccountId first = new AccountId("created-first");
        AccountId second = new AccountId("created-second");
        /*
         * Conflict resolution deliberately completes asynchronously. Use the production-like fixture so this test
         * waits for that completion instead of relying on a common-pool task winning a zero-timeout race.
         */
        TestFixture fixture = TestFixture.createAsync();

        fixture.whenApplying(ignored ->
                        Fluxzero.assertAndApplyAsync(new CreateAccounts(
                                List.of(first, second), 5)))
                .expectTrue(fluxzero ->
                                    new Account(first, 5).equals(
                                            fluxzero.modelRepository()
                                                    .load(first).get()))
                .expectTrue(fluxzero ->
                                    new Account(second, 5).equals(
                                            fluxzero.modelRepository()
                                                    .load(second).get()))
                .andThen()
                .whenApplying(ignored ->
                        Fluxzero.assertAndApplyAsync(new CreateAccounts(
                                List.of(new AccountId("third"), second), 9)))
                .expectExceptionalResult(
                        ModelCommitConflictException.class)
                .expectTrue(fluxzero ->
                                    fluxzero.modelRepository()
                                            .load(new AccountId("third"))
                                            .isEmpty())
                .expectTrue(fluxzero ->
                                    new Account(second, 5).equals(
                                            fluxzero.modelRepository()
                                                    .load(second).get()));
    }

    @Test
    void directAssertAndApplyWithoutApplyValidatesAndReturns() {
        AccountId accountId = new AccountId("assert-and-apply-validation-only");
        TestFixture.create()
                .givenCommands(new CreateAccount(accountId, 29))
                .whenApplying(fluxzero -> {
                    List<String> observations =
                            new java.util.ArrayList<>();
                    Fluxzero.assertAndApply(
                            new ValidateOnlyAccount(
                                    accountId, 29,
                                    observations),
                            Metadata.of(
                                    "validation", "direct"));
                    return new ValidationResult(
                            observations,
                            fluxzero.modelRepository()
                                    .load(accountId).get(),
                            fluxzero.eventStore()
                                    .getEvents(accountId)
                                    .count());
                })
                .expectResult(new ValidationResult(
                        List.of(
                                "intercept-29",
                                "assert-29-direct"),
                        new Account(accountId, 29),
                        1L));
    }

    @Test
    void childCreationMayAssertAnAncestorThroughCollectionParents() {
        TestFixture.create().givenCommands(new CreateStringGrandparent("grandparent"),
                        new CreateStringParent("first", "grandparent"),
                        new CreateStringParent("second", "grandparent"))
                .whenCommand(new CreateStringMultiChild("child", List.of("first", "second")))
                .expectSuccessfulResult().expectNoErrors()
                .expectTrue(fc -> Fluxzero.loadGraph("child", StringMultiChild.class).parents().size() == 2);
    }
    @Model(searchable = false)
    private record StringMultiChild(@EntityId String childId, @Parent(StringParent.class) List<String> parentIds) {}
    private record CreateStringMultiChild(String childId, List<String> parentIds) {
        @AssertLegal void assertGrandparent(StringGrandparent grandparent) {
            assertEquals("grandparent", grandparent.grandparentId());
        }
        @Apply StringMultiChild apply() { return new StringMultiChild(childId, parentIds); }
    }

    @Test
    void localClientAwaitsAndMaterializesGraphProjectionWithNonSearchableChild() {
        ProjectionRootId rootId =
                new ProjectionRootId("ancestor");
        ProjectionChildId childId =
                new ProjectionChildId("payload");

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .givenCommands(
                        new CreateProjectionRoot(
                                rootId))
                .whenCommand(
                        new CreateProjectionChild(
                                childId, rootId))
                .expectTrue(fluxzero -> {
                    var status =
                            fluxzero.modelRepository()
                                    .graphProjectionStatus(
                                            ProjectionRoot.class);
                    return status.getCollection()
                                   .equals(
                                           "projectionRoots")
                           && status
                                      .getSourceStateIndex()
                              > 0L
                           && !status.isRebuilding()
                           && status
                                      .getProcessedStateIndex()
                              >= status
                                      .getSourceStateIndex();
                })
                .expectTrue(fluxzero -> {
                    var projected =
                            fluxzero.documentStore()
                                    .search(
                                            "projectionRoots")
                                    .fetchAll(
                                            io.fluxzero.common.api.search
                                                    .SerializedDocument.class);
                    assertEquals(
                            1, projected.size());
                    assertEquals(
                            "payload",
                            projected.getFirst()
                                    .deserializeDocument()
                                    .getEntryAtPath(
                                            "projectedChildren/0/projectionChildId")
                                    .orElseThrow()
                                    .getValue());
                    return true;
                })
                .expectTrue(fluxzero ->
                                    fluxzero.documentStore()
                                            .search(
                                                    ProjectionChild.class)
                                            .fetchAll()
                                            .size() == 1)
                .expectTrue(fluxzero ->
                                    {
                                        List<Graph<ProjectionRoot>> stored =
                                                Fluxzero.searchGraph(
                                                                ProjectionRoot.class)
                                                        .fetch(1);
                                        List<Graph<ProjectionRoot>> live =
                                                Fluxzero.searchGraph(
                                                                ProjectionRoot.class,
                                                                true)
                                                        .fetch(1);
                                        return "payload"
                                                       .equals(
                                                               stored.getFirst()
                                                                       .childModels(
                                                                               "projectedChildren",
                                                                               ProjectionChild.class)
                                                                       .getFirst()
                                                                       .projectionChildId()
                                                                       .getId())
                                               && "payload".equals(
                                                       live.getFirst()
                                                               .childModels(
                                                                       "projectedChildren",
                                                                       ProjectionChild.class)
                                                               .getFirst()
                                                               .projectionChildId()
                                                               .getId());
                                    });
    }

    @Test
    @Timeout(5)
    void materializedGraphHandlerCanSynchronouslyCommitAnAffectedChild() {
        ProjectionRootId rootId = new ProjectionRootId("nested-handler");
        ProjectionChildId childId = new ProjectionChildId("nested-handler");
        AtomicBoolean created = new AtomicBoolean();

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .registerHandlers(new Object() {
                    @HandleDocument
                    void handle(Graph<ProjectionRoot> graph) {
                        if (graph.isEmpty()
                            || !graph.childModels(
                                        "projectedChildren",
                                        ProjectionChild.class)
                                    .isEmpty()
                            || !created.compareAndSet(false, true)) {
                            return;
                        }
                        Fluxzero.sendCommandAndWait(
                                new CreateProjectionChild(
                                        childId, rootId));
                    }
                })
                .whenCommand(new CreateProjectionRoot(rootId))
                .expectThat(ignored -> assertEquals(
                        childId,
                        Fluxzero.loadGraph(rootId)
                                .childModels(
                                        "children",
                                        ProjectionChild.class)
                                .getFirst()
                                .projectionChildId()));
    }

    @Test
    @Timeout(5)
    void directModelDocumentHandlerCanSynchronouslyCommitAnAffectedChild() {
        ProjectionRootId rootId = new ProjectionRootId("nested-direct-handler");
        ProjectionChildId childId = new ProjectionChildId("nested-direct-handler");
        AtomicBoolean created = new AtomicBoolean();

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .registerHandlers(new Object() {
                    @HandleDocument(documentClass = ProjectionRoot.class)
                    void handle(ProjectionRoot root) {
                        if (created.compareAndSet(false, true)) {
                            Fluxzero.sendCommandAndWait(
                                    new CreateProjectionChild(
                                            childId,
                                            root.projectionRootId()));
                        }
                    }
                })
                .whenCommand(new CreateProjectionRoot(rootId))
                .expectThat(ignored -> assertEquals(
                        childId,
                        Fluxzero.loadGraph(rootId)
                                .childModels(
                                        "children",
                                        ProjectionChild.class)
                                .getFirst()
                                .projectionChildId()));
    }

    @Test
    void handleDocumentReceivesTypedGraphTombstoneWithCompletePreviousGraph() {
        ProjectionRootId rootId = new ProjectionRootId("deleted-root");
        ProjectionChildId childId = new ProjectionChildId("deleted-child");
        AtomicReference<Graph<ProjectionRoot>> deletion = new AtomicReference<>();

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .registerHandlers(new Object() {
                    @HandleDocument
                    void handle(Graph<ProjectionRoot> graph) {
                        if (graph.isEmpty()) {
                            deletion.set(graph);
                        }
                    }

                    @HandleDocument("projectionRoots")
                    void handleOrdinaryDocument(DeserializingMessage message) {
                        assertFalse(message.getMetadata().containsKey(
                                io.fluxzero.common.search.ModelGraphDocumentManifest
                                        .TOMBSTONE_METADATA_KEY));
                    }
                })
                .givenCommands(
                        new CreateProjectionRoot(rootId),
                        new CreateProjectionChild(childId, rootId))
                .whenCommand(new DeleteProjectionRoot(rootId))
                .expectNoErrors()
                .expectThat(ignored -> {
                    Graph<ProjectionRoot> tombstone = deletion.get();
                    assertTrue(tombstone.isEmpty());
                    assertEquals(rootId.toString(), tombstone.id());
                    assertEquals(ProjectionRoot.class, tombstone.type());
                    Graph<ProjectionRoot> previous = tombstone.previous();
                    assertTrue(tombstone.stateIndex() > previous.stateIndex());
                    assertEquals(rootId, previous.get().projectionRootId());
                    assertEquals(childId, previous.childModels(
                            "projectedChildren", ProjectionChild.class)
                            .getFirst().projectionChildId());
                });
    }

    @Test
    void typedMaterializedGraphSerializesDeclaredEmptyChildPaths() {
        ProjectionRootId populatedRoot =
                new ProjectionRootId("populated");
        ProjectionRootId emptyRoot =
                new ProjectionRootId("empty");

        TestFixture.create(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .givenCommands(
                        new CreateProjectionRoot(populatedRoot),
                        new CreateProjectionChild(
                                new ProjectionChildId("known"),
                                populatedRoot))
                .whenCommand(new CreateProjectionRoot(emptyRoot))
                .expectThat(fluxzero -> {
                    Graph<ProjectionRoot> graph =
                            Fluxzero.searchGraph(ProjectionRoot.class)
                                    .stream()
                                    .filter(candidate -> emptyRoot.equals(
                                            candidate.get().projectionRootId()))
                                    .findFirst().orElseThrow();
                    Graph<ProjectionRoot> filtered =
                            fluxzero.serializer().filterContent(graph, null);
                    ObjectNode document = fluxzero.serializer()
                            .convert(filtered, ObjectNode.class);
                    assertEquals(emptyRoot, graph.get().projectionRootId());
                    assertTrue(graph.childModels(
                            "projectedChildren",
                            ProjectionChild.class).isEmpty());
                    assertEquals(List.of("projectedChildren"),
                                 graph.childPaths());
                    assertTrue(document.path("projectedChildren").isArray(),
                               document::toPrettyString);
                    assertTrue(document.path("projectedChildren").isEmpty(),
                               document::toPrettyString);
                });
    }

    @Test
    void asyncFixtureCanExplicitlyAwaitGraphProjectionCompletion() {
        ProjectionRootId rootId =
                new ProjectionRootId(
                        "async-await");
        ProjectionChildId childId =
                new ProjectionChildId(
                        "async-await");

        TestFixture.createAsync(
                        DefaultFluxzero.builder()
                                .configureGraphProjectionCompletion(
                                        GraphProjectionCompletion.AWAIT))
                .spy()
                .givenCommands(
                        new CreateProjectionRoot(
                                rootId))
                .whenCommand(
                        new CreateProjectionChild(
                                childId, rootId))
                .expectThat(fluxzero ->
                                    verify(
                                            fluxzero.client()
                                                    .getEventStoreClient(),
                                            times(1))
                                            .awaitModelGraphProjection(
                                                    any()))
                .expectTrue(fluxzero ->
                                    projectionContainsChild(
                                            fluxzero,
                                            childId));
    }

    private static boolean projectionContainsChild(
            Fluxzero fluxzero,
            ProjectionChildId childId) {
        return childId.getId()
                .equals(
                        fluxzero.documentStore()
                                .search(
                                        "projectionRoots")
                                .fetch(
                                        1,
                                        io.fluxzero.common.api.search
                                                .SerializedDocument.class)
                                .getFirst()
                                .deserializeDocument()
                                .getEntryAtPath(
                                        "projectedChildren/0/projectionChildId")
                                .orElseThrow()
                                .getValue());
    }

    @Test
    void currentGraphReflectsPendingChildMoveAndKeepsHistoricalGraphStable() {
        FamilyRootId firstRootId = new FamilyRootId("batch-graph-first");
        FamilyRootId secondRootId = new FamilyRootId("batch-graph-second");
        FamilyChildId firstChildId = new FamilyChildId("batch-graph-first");
        FamilyChildId secondChildId = new FamilyChildId("batch-graph-second");
        FamilyGrandchildId grandchildId = new FamilyGrandchildId("batch-graph");
        FamilyChild before = new FamilyChild(
                firstChildId, firstRootId, "moving");
        FamilyChild after = new FamilyChild(
                firstChildId, secondRootId, "moving");

        TestFixture.create()
                .givenCommands(
                        new CreateFamilyRoot(firstRootId, "first"),
                        new CreateFamilyRoot(secondRootId, "second"),
                        new CreateFamilyChild(firstChildId, firstRootId, "moving"),
                        new CreateFamilyChild(secondChildId, secondRootId, "existing"),
                        new CreateFamilyGrandchild(
                                grandchildId, firstChildId, firstChildId))
                .whenApplying(fluxzero -> {
                    Graph<FamilyRoot> durable =
                            fluxzero.modelRepository().loadGraph(firstRootId);
                    DeserializingMessage moveMessage =
                            new DeserializingMessage(
                                    new Message("move"), COMMAND,
                                    fluxzero.serializer());
                    DeserializingMessage readMessage =
                            new DeserializingMessage(
                                    new Message("read"), COMMAND,
                                    fluxzero.serializer());
                    DeserializingMessage.forEachInBatch(
                            List.of(moveMessage, readMessage), current -> {
                                if (DeserializingMessage.getMessageBatchIndex() == 0) {
                                    ModelBatchScope.stageOwned(
                                            ((io.fluxzero.sdk.persisting.repository.DefaultModelRepository)
                                                    fluxzero.modelRepository()).modelDefinitionCompiler(), null,
                                            CommitAttempt.fromChanges(
                                                    durable.stateIndex(),
                                                    List.of(firstChildId.toString()),
                                                    java.util.Map.of(
                                                            firstChildId.toString(),
                                                            FamilyChild.class),
                                                    current,
                                                    List.of(Change.applied(
                                                                    firstChildId.toString(),
                                                                    FamilyChild.class,
                                                                    0L, before, after, null,
                                                                    null, false))));
                                    return;
                                }

                                assertEquals(
                                        after,
                                        fluxzero.modelRepository()
                                                .load(firstChildId).get());
                                Graph<FamilyRoot> oldGraph =
                                        fluxzero.modelRepository()
                                                .loadGraph(firstRootId);
                                Graph<FamilyRoot> newGraph =
                                        fluxzero.modelRepository()
                                                .loadGraph(secondRootId);
                                Graph<FamilyRoot> historical =
                                        fluxzero.modelRepository().loadGraphAt(
                                                firstRootId,
                                                durable.stateIndex());
                                Graph<FamilyRoot> pinnedWithBatch =
                                        ((io.fluxzero.sdk.persisting.repository.DefaultModelRepository)
                                                fluxzero.modelRepository())
                                                .loadGraphAtIncludingMessageBatch(
                                                        secondRootId.toString(),
                                                        FamilyRoot.class,
                                                        durable.stateIndex(),
                                                        Graph.Options.DEFAULT);

                                assertEquals(
                                        List.of(),
                                        oldGraph.children("children", FamilyChild.class));
                                assertEquals(
                                        List.of("existing", "moving"),
                                        newGraph.children("children", FamilyChild.class)
                                                .stream()
                                                .map(Graph::get)
                                                .map(FamilyChild::name)
                                                .sorted()
                                                .toList());
                                Graph<FamilyChild> moved =
                                        newGraph.children("children", FamilyChild.class)
                                                .stream()
                                                .filter(node -> node.id()
                                                        .equals(firstChildId.toString()))
                                                .findFirst().orElseThrow();
                                assertEquals(
                                        grandchildId.toString(),
                                        moved.children("primaryGrandchildren", FamilyGrandchild.class)
                                                .getFirst().id());
                                assertEquals(
                                        firstChildId.toString(),
                                        historical.children("children", FamilyChild.class)
                                                .getFirst().id());
                                assertEquals(
                                        List.of("existing", "moving"),
                                        pinnedWithBatch.children("children", FamilyChild.class)
                                                .stream()
                                                .map(Graph::get)
                                                .map(FamilyChild::name)
                                                .sorted()
                                                .toList());
                            });
                    return null;
                })
                .expectNoErrors();
    }

    @Test
    void currentGraphCanBeComposedEntirelyFromNewPendingModels() {
        FamilyRootId rootId = new FamilyRootId("batch-new-root");
        FamilyChildId childId = new FamilyChildId("batch-new-child");
        FamilyRoot root = new FamilyRoot(rootId, "new-root");
        FamilyChild child = new FamilyChild(childId, rootId, "new-child");

        TestFixture.create()
                .whenApplying(fluxzero -> {
                    DeserializingMessage.forEachInBatch(
                            List.of(
                                    new DeserializingMessage(
                                            new Message("create"), COMMAND,
                                            fluxzero.serializer()),
                                    new DeserializingMessage(
                                            new Message("read"), COMMAND,
                                            fluxzero.serializer())),
                            current -> {
                                if (DeserializingMessage.getMessageBatchIndex() == 0) {
                                    ModelBatchScope.stageOwned(
                                            ((io.fluxzero.sdk.persisting.repository.DefaultModelRepository)
                                                    fluxzero.modelRepository()).modelDefinitionCompiler(), null,
                                            CommitAttempt.fromChanges(
                                                    -1L,
                                                    List.of(
                                                            rootId.toString(),
                                                            childId.toString()),
                                                    java.util.Map.of(
                                                            rootId.toString(), FamilyRoot.class,
                                                            childId.toString(), FamilyChild.class),
                                                    current,
                                                    List.of(
                                                                    Change.applied(
                                                                            rootId.toString(),
                                                                            FamilyRoot.class,
                                                                            -1L, null, root, null,
                                                                            null, false),
                                                                    Change.applied(
                                                                            childId.toString(),
                                                                            FamilyChild.class,
                                                                            -1L, null, child, null,
                                                                            null, false))));
                                    return;
                                }
                                Graph<FamilyRoot> graph =
                                        fluxzero.modelRepository().loadGraph(rootId);
                                assertEquals(root, graph.get());
                                assertEquals(
                                        child,
                                        graph.children("children", FamilyChild.class)
                                                .getFirst().get());
                            });
                    return null;
                })
                .expectNoErrors();
    }

    @Test
    void historicalDependencyLoadRejectsExplicitNonStoredGap() {
        TestFixture fixture = TestFixture.create();
        PrivateInventoryId inventoryId = new PrivateInventoryId("1");
        PrivateOrderId orderId = new PrivateOrderId("1");

        fixture.givenCommands(new CreatePrivateInventory(inventoryId, 5))
                .whenCommand(new CreatePrivateOrder(orderId, inventoryId))
                .expectExceptionalResult(
                        EventSourcingException.class)
                .expectTrue(fluxzero ->
                                    fluxzero.modelRepository()
                                            .load(orderId)
                                            .isEmpty());
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record Account(@EntityId AccountId accountId, int balance) {
        @Apply
        Account apply(ClearAccount ignored) {
            return null;
        }

        @Apply
        Account apply(SetExplicitValue command) {
            return new Account(accountId, balance + command.amount());
        }
    }

    private static final class AccountId extends Id<Account> {
        private AccountId(String id) {
            super(id, "account-");
        }
    }

    private record CreateAccount(AccountId accountId, int balance) {
        @Apply
        Account apply() {
            return new Account(accountId, balance);
        }
    }

    @Model(searchable = false)
    private record ExplicitAlternative(
            @EntityId ExplicitAlternativeId alternativeId,
            int value) {
        @AssertLegal
        void assertNotSelected(SetExplicitValue command) {
            throw new AssertionError("Assertion for an unselected model type was invoked");
        }

        @AssertLegal
        static void staticAssertionNotSelected(SetExplicitValue command, Graph<ExplicitAlternative> alternative) {
            throw new AssertionError("Static assertion for an unselected model type was invoked");
        }

        @InterceptApply
        SetExplicitValue interceptNotSelected(SetExplicitValue command) {
            throw new AssertionError("Interceptor for an unselected model type was invoked");
        }

        @Apply
        ExplicitAlternative apply(SetExplicitValue command) {
            return new ExplicitAlternative(alternativeId, value + command.amount());
        }
    }

    private static final class ExplicitAlternativeId extends Id<ExplicitAlternative> {
        private ExplicitAlternativeId(String id) {
            super(id, "alternative-");
        }
    }

    private record SetExplicitValue(int amount) {
    }

    private record CreateAccounts(
            List<AccountId> accountIds,
            int balance) {
        @Apply
        List<Account> apply() {
            return accountIds.stream()
                    .map(accountId -> new Account(
                            accountId, balance))
                    .toList();
        }
    }

    @Model(searchable = false)
    private record CollectionPeer(
            @EntityId CollectionPeerId id,
            String value) {
    }

    private static final class CollectionPeerId
            extends Id<CollectionPeer> {
        private CollectionPeerId(String id) {
            super(id, "collection-peer-");
        }
    }

    private record ApplyCreditInsideInterceptor(AccountId accountId) {
        @InterceptApply
        Graph<Account> intercept(Graph<Account> account) {
            return account.apply(new ApplyTargetedCredit(accountId, 1));
        }
    }

    private enum AppliedGraphResult { DIRECT, FILTERED, UPDATED, COMMITTED, UPDATED_COMMITTED, EXPLICIT_COMMIT }

    private record ReturnAppliedDeletion(AccountId accountId, AppliedGraphResult result) {
        @InterceptApply
        Graph<Account> intercept(Graph<Account> account) {
            Graph<Account> preview = account.apply(new ClearAccount());
            return switch (result) {
                case DIRECT -> preview;
                case FILTERED -> preview.filterBranches(branch -> true);
                case UPDATED -> preview.update(value -> value);
                case COMMITTED -> preview.commit();
                case UPDATED_COMMITTED -> preview.update(value -> value).commit();
                case EXPLICIT_COMMIT -> {
                    Fluxzero.assertAndApply(preview.update(value -> value));
                    yield preview;
                }
            };
        }
    }

    private record ClearAccount() {}

    private record ApplyTargetedCredit(AccountId accountId, int amount) {
        @Apply
        Account apply(Account account) {
            return new Account(account.accountId(), account.balance() + amount);
        }
    }

    private record ValidateOnlyAccount(
            AccountId accountId,
            int expectedBalance,
            List<String> observations) {
        @InterceptApply
        ValidateOnlyAccount intercept(Account account) {
            observations.add(
                    "intercept-" + account.balance());
            return this;
        }

        @AssertLegal
        void assertBalance(
                Account account,
                Metadata metadata) {
            observations.add(
                    "assert-" + account.balance()
                    + "-" + metadata.get(
                            "validation"));
            if (account.balance() != expectedBalance) {
                throw new IllegalStateException(
                        "Unexpected balance");
            }
        }

        @AssertLegal(afterHandler = true)
        void afterHandlerMustNotRun() {
            observations.add("after");
        }
    }

    private record ValidationResult(
            List<String> observations,
            Account account,
            long eventCount) {
        private ValidationResult {
            observations = List.copyOf(
                    observations);
        }
    }

    private record ReturnEmptyGraph(AccountId accountId) {
        @InterceptApply
        Graph<Account> apply(Graph<Account> account) {
            return account;
        }
    }

    private record AffectedModelEventHandler(
            AtomicReference<List<Object>> handled) {
        @HandleEvent
        void on(
                CreateAccount event,
                Account account,
                Graph<Account> graph) {
            handled.set(List.of(account, graph.get()));
        }
    }

    @Model(searchable = false)
    private record ReceiverAccount(
            @EntityId ReceiverAccountId receiverAccountId, String name) {
        @Apply
        ReceiverAccount rename(RenameReceiverAccount command) {
            return new ReceiverAccount(receiverAccountId, command.name());
        }
    }

    private static final class ReceiverAccountId extends Id<ReceiverAccount> {
        private ReceiverAccountId(String id) {
            super(id, "receiver-account-");
        }
    }

    private record RenameReceiverAccount(
            ReceiverAccountId receiverAccountId, String name) {
    }

    @Model(searchable = false, cached = false)
    private record IntegratedPhasedModel(
            @EntityId IntegratedPhasedModelId integratedPhasedModelId,
            String value) {
        @Apply
        IntegratedPhasedModel finish(
                CreateIntegratedPhasedModel command) {
            return new IntegratedPhasedModel(
                    integratedPhasedModelId, value + "-model");
        }
    }

    private static class IntegratedPhasedModelId
            extends Id<IntegratedPhasedModel> {
        private IntegratedPhasedModelId(String id) {
            super(id, "integrated-phased-");
        }
    }

    private record CreateIntegratedPhasedModel(
            IntegratedPhasedModelId integratedPhasedModelId) {
        @Apply
        IntegratedPhasedModel create() {
            return new IntegratedPhasedModel(
                    integratedPhasedModelId, "payload");
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    private record Inventory(
            @EntityId InventoryId inventoryId, int available) {
    }

    private static final class InventoryId extends Id<Inventory> {
        private InventoryId(String id) {
            super(id, "inventory-");
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    private record FixedDocument(
            @EntityId FixedDocumentId id, int value) {
        private FixedDocument(int value) {
            this(new FixedDocumentId(), value);
        }
    }

    private static final class FixedDocumentId extends Id<FixedDocument> {
        private FixedDocumentId() {
            super("fixed-document");
        }

        @SuppressWarnings("unused")
        private FixedDocumentId(String ignored) {
            this();
        }
    }

    @Model(searchable = false, cached = false)
    private record Order(
            @EntityId OrderId orderId, int observedInventory) {
    }

    private static final class OrderId extends Id<Order> {
        private OrderId(String id) {
            super(id, "order-");
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
    private record PrivateInventory(
            @EntityId PrivateInventoryId inventoryId, int available) {
    }

    private static final class PrivateInventoryId
            extends Id<PrivateInventory> {
        private PrivateInventoryId(String id) {
            super(id, "private-inventory-");
        }
    }

    private record CreatePrivateInventory(
            PrivateInventoryId inventoryId, int available) {
        @Apply
        PrivateInventory apply() {
            return new PrivateInventory(inventoryId, available);
        }
    }

    @Model(searchable = false, cached = false)
    private record PrivateOrder(
            @EntityId PrivateOrderId orderId, int observedInventory) {
    }

    private static final class PrivateOrderId extends Id<PrivateOrder> {
        private PrivateOrderId(String id) {
            super(id, "private-order-");
        }
    }

    private record CreatePrivateOrder(
            PrivateOrderId orderId,
            PrivateInventoryId inventoryId) {
        @Apply
        PrivateOrder apply(PrivateInventory inventory) {
            return new PrivateOrder(orderId, inventory.available());
        }
    }

    private static final AtomicInteger receiverInvocations =
            new AtomicInteger();

    @Model(searchable = false)
    private record FirstCounter(
            @EntityId FirstCounterId firstCounterId, int value) {
        @Apply
        FirstCounter increment(IncrementBoth command) {
            if (!Entity.isLoading()) {
                receiverInvocations.incrementAndGet();
            }
            return new FirstCounter(firstCounterId, value + 1);
        }
    }

    private static final class FirstCounterId extends Id<FirstCounter> {
        private FirstCounterId(String id) {
            super(id, "first-counter-");
        }
    }

    @Model(searchable = false)
    private record SecondCounter(
            @EntityId SecondCounterId secondCounterId, int value) {
        @Apply
        SecondCounter increment(IncrementBoth command) {
            if (!Entity.isLoading()) {
                receiverInvocations.incrementAndGet();
            }
            return new SecondCounter(secondCounterId, value + 1);
        }
    }

    private static final class SecondCounterId extends Id<SecondCounter> {
        private SecondCounterId(String id) {
            super(id, "second-counter-");
        }
    }

    private record IncrementBoth(
            FirstCounterId firstCounterId,
            SecondCounterId secondCounterId) {
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record FamilyRoot(
            @EntityId FamilyRootId familyRootId,
            String name) {
    }

    private static final class FamilyRootId
            extends Id<FamilyRoot> {
        private FamilyRootId(String id) {
            super(id, "family-root-");
        }
    }

    private record CreateFamilyRoot(
            FamilyRootId familyRootId, String name) {
        @Apply
        FamilyRoot apply() {
            return new FamilyRoot(familyRootId, name);
        }
    }

    private record MoveFamilyChild(
            FamilyChildId familyChildId,
            FamilyRootId familyRootId) {
        @Apply
        FamilyChild apply(FamilyChild current) {
            return new FamilyChild(
                    current.familyChildId(), familyRootId,
                    current.name());
        }
    }

    @Model(searchable = false)
    private record StringGrandparent(@EntityId String grandparentId) {
    }

    private record CreateStringGrandparent(String grandparentId) {
        @Apply
        StringGrandparent apply() {
            return new StringGrandparent(grandparentId);
        }
    }

    @Model(searchable = false)
    private record StringParent(
            @EntityId String parentId,
            @Parent(value = StringGrandparent.class, pathInParent = "parents") String grandparentId) {
    }

    private record CreateStringParent(String parentId, String grandparentId) {
        @Apply
        StringParent apply() {
            return new StringParent(parentId, grandparentId);
        }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record AffixedRoot(
            @EntityId(prefix = "move-", postfix = "-state") AffixedRootId affixedRootId) {
    }

    private static final class AffixedRootId extends Id<AffixedRoot> {
        private AffixedRootId(String id) {
            super(id, "root-");
        }
    }

    @Model(searchable = false)
    private record OuterAffixedRoot(
            @EntityId(prefix = "outer-") OuterAffixedRootId id,
            @Alias String alias) {
    }

    private static final class OuterAffixedRootId extends Id<OuterAffixedRoot> {
        private OuterAffixedRootId(String id) {
            super(id);
        }
    }

    @Model(searchable = false)
    private record AffixedChild(
            @EntityId(prefix = "nested-") AffixedChildId affixedChildId,
            @Parent(pathInParent = "children") AffixedRootId affixedRootId) {
    }

    private static final class AffixedChildId extends Id<AffixedChild> {
        private AffixedChildId(String id) {
            super(id, "child-");
        }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record FamilyChild(
            @EntityId FamilyChildId familyChildId,
            @Parent(pathInParent = "children")
            FamilyRootId familyRootId,
            String name) {
    }

    private static final class FamilyChildId
            extends Id<FamilyChild> {
        private FamilyChildId(String id) {
            super(id, "family-child-");
        }
    }

    private record CreateFamilyChild(
            FamilyChildId familyChildId,
            FamilyRootId familyRootId,
            String name) {
        @Apply
        FamilyChild apply() {
            return new FamilyChild(
                    familyChildId, familyRootId, name);
        }
    }

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    private record DocumentFamilyChild(
            @EntityId DocumentFamilyChildId documentFamilyChildId,
            @Parent(pathInParent = "documentChildren")
            FamilyRootId familyRootId,
            String name) {
    }

    private static final class DocumentFamilyChildId
            extends Id<DocumentFamilyChild> {
        private DocumentFamilyChildId(String id) {
            super(id, "document-family-child-");
        }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, cached = false)
    private record FamilyGrandchild(
            @EntityId FamilyGrandchildId familyGrandchildId,
            @Parent(pathInParent = "primaryGrandchildren")
            FamilyChildId primaryId,
            @Parent(pathInParent = "secondaryGrandchildren")
            FamilyChildId secondaryId,
            String observations) {
    }

    private static final class FamilyGrandchildId
            extends Id<FamilyGrandchild> {
        private FamilyGrandchildId(String id) {
            super(id, "family-grandchild-");
        }
    }

    private record CreateFamilyGrandchild(
            FamilyGrandchildId familyGrandchildId,
            FamilyChildId primaryId,
            FamilyChildId secondaryId) {
        @Apply
        FamilyGrandchild apply() {
            return new FamilyGrandchild(
                    familyGrandchildId, primaryId,
                    secondaryId, "");
        }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT}, graphProjection = @GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC,
                    collection = "projectionRoots",
                    pathOverrides = @GraphPathOverride(
                            path = "children",
                            projectionPath = "projectedChildren")))
    private record ProjectionRoot(
            @EntityId ProjectionRootId projectionRootId) {
    }

    private static final class ProjectionRootId
            extends Id<ProjectionRoot> {
        private ProjectionRootId(String id) {
            super(id, "projection-root-");
        }
    }

    private record CreateProjectionRoot(
            ProjectionRootId projectionRootId) {
        @Apply
        ProjectionRoot apply() {
            return new ProjectionRoot(
                    projectionRootId);
        }
    }

    private record DeleteProjectionRoot(
            ProjectionRootId projectionRootId) {
        @Apply
        ProjectionRoot apply(ProjectionRoot current) {
            return null;
        }
    }

    @Model(searchable = false)
    private record ProjectionChild(
            @EntityId ProjectionChildId projectionChildId,
            @Parent(pathInParent = "children")
            ProjectionRootId projectionRootId) {

        @FilterContent
        ProjectionChild filter(
                Graph<ProjectionChild> child,
                Graph<ProjectionRoot> root) {
            return child.get() == this
                   && projectionRootId.equals(
                           root.get().projectionRootId())
                    ? this : null;
        }
    }

    private static final class ProjectionChildId
            extends Id<ProjectionChild> {
        private ProjectionChildId(String id) {
            super(id, "projection-child-");
        }
    }

    private record CreateProjectionChild(
            ProjectionChildId projectionChildId,
            ProjectionRootId projectionRootId) {
        @Apply
        ProjectionChild apply() {
            return new ProjectionChild(
                    projectionChildId,
                    projectionRootId);
        }
    }
}
