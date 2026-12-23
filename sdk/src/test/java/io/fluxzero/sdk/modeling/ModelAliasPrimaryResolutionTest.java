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
 */
package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsByIdentity;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class ModelAliasPrimaryResolutionTest {

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,false,true", "false,true,false", "false,true,true",
                "true,false,false", "true,false,true", "true,true,false", "true,true,true"})
    void anotherTypesAliasDoesNotRequireTheOwnersHistory(
            boolean documentOwner, boolean aliasTargets, boolean batched) {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ApplicationProperties.MODEL_ALIAS_TARGETS_PROPERTY, Boolean.toString(aliasTargets))))
                .build(LocalClient.newInstance())) {
            app.apply(fz -> {
                Object createOwner = documentOwner
                        ? new CreateDocumentOwner(new DocumentOwnerId("owner"), "free")
                        : new CreateEventOwner(new EventOwnerId("owner"), "free");
                var createTarget = new CreateTarget(new TargetId("free"));
                if (!batched) {
                    fz.executeModelCommit(Message.asMessage(createOwner)).join();
                    fz.executeModelCommit(Message.asMessage(createTarget)).join();
                    return null;
                }
                var messages = Stream.of("first", "second").map(value -> {
                    var message = new DeserializingMessage(new Message(value), MessageType.COMMAND, fz.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    Object command = DeserializingMessage.getMessageBatchIndex() == 0 ? createOwner : createTarget;
                    fz.executeModelCommit(Message.asMessage(command)).join();
                });
                return null;
            });
            assertEquals(new Target(new TargetId("free")),
                         app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            app.cache().clear();
            assertEquals(new Target(new TargetId("free")),
                         app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            if (documentOwner) {
                assertEquals(new DocumentOwner(new DocumentOwnerId("owner"), "free"),
                             app.apply(fz -> Fluxzero.loadModel(new DocumentOwnerId("owner")).get()));
            } else {
                assertEquals(new EventOwner(new EventOwnerId("owner"), "free"),
                             app.apply(fz -> Fluxzero.loadModel(new EventOwnerId("owner")).get()));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anAbstractReadDoesNotChangeTheAbsentWriteTarget(boolean abstractRead, boolean aliasTargets) {
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ApplicationProperties.MODEL_ALIAS_TARGETS_PROPERTY, Boolean.toString(aliasTargets))))
                .build(LocalClient.newInstance())) {
            app.apply(fz -> {
                fz.executeModelCommit(new Message(new CreateEventOwner(new EventOwnerId("owner"), "free"))).join();
                fz.executeModelCommit(new Message(new CreatePlan(new PlanId("plan")))).join();
                return null;
            });
            app.cache().clear();
            app.apply(fz -> {
                Object command = abstractRead
                        ? new CreateUsingAbstractPlan(new TargetId("free"), new PlanId("plan"))
                        : new CreateUsingConcretePlan(new TargetId("free"), new PlanId("plan"));
                return fz.executeModelCommit(new Message(command)).join();
            });
            assertEquals(new Target(new TargetId("free")),
                         app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            app.cache().clear();
            assertEquals(new Target(new TargetId("free")),
                         app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            assertEquals(new EventOwner(new EventOwnerId("owner"), "free"),
                         app.apply(fz -> Fluxzero.loadModel(new EventOwnerId("owner")).get()));
            assertEquals(new StoredPlan(new PlanId("plan")),
                         app.apply(fz -> Fluxzero.loadModel(new PlanId("plan")).get()));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anAliasableDocumentWriteKeepsItsOwnIdentityWhenAbsent(boolean documentOwner, boolean batched) {
        var client = LocalClient.newInstance();
        try (Fluxzero app = application(client); Fluxzero peer = application(client)) {
            Object createOwner = documentOwner
                    ? new CreateDocumentOwner(new DocumentOwnerId("owner"), "free")
                    : new CreateEventOwner(new EventOwnerId("owner"), "free");
            Runnable first = () -> commit(app, createOwner);
            Runnable second = () -> commit(peer, new CreateDocumentTarget(new DocumentTargetId("free"), "target"));
            if (batched) { batch(peer, first, second); }
            else { first.run(); second.run(); }
            peer.cache().clear();
            assertEquals(new DocumentTarget(new DocumentTargetId("free"), "target"),
                         peer.apply(fz -> Fluxzero.loadModel(new DocumentTargetId("free")).get()));
            if (documentOwner) {
                assertEquals(new DocumentOwner(new DocumentOwnerId("owner"), "free"),
                             peer.apply(fz -> Fluxzero.loadModel(new DocumentOwnerId("owner")).get()));
            } else {
                assertEquals(new EventOwner(new EventOwnerId("owner"), "free"),
                             peer.apply(fz -> Fluxzero.loadModel(new EventOwnerId("owner")).get()));
            }
        }
    }

    @Test
    void anAbsentWriteDoesNotFetchRemainingPagesOfTheAliasOwner() {
        var client = new ObservedClient();
        try (Fluxzero app = application(client)) {
            batch(app, () -> {
                commit(app, new CreateEventOwner(new EventOwnerId("owner"), "free"));
                for (int i = 0; i < 6; i++) {
                    commit(app, new RenameOwner(new EventOwnerId("owner"), i % 2 == 0 ? "temporary" : "free"));
                }
            }, () -> {
                client.limitPages = true;
                commit(app, new CreateTarget(new TargetId("free")));
                client.limitPages = false;
            });
            assertEquals(1, client.reads.size(), "The foreign stream must stop after its first bounded page");
            assertEquals(List.of("free"), client.reads.getFirst().getRequests().stream()
                    .map(ModelEventStreamRequest::getModelId).toList());
            assertEquals(List.of(1), client.memberships);
            app.cache().clear();
            assertEquals(new Target(new TargetId("free")),
                         app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            assertEquals(new EventOwner(new EventOwnerId("owner"), "free"),
                         app.apply(fz -> Fluxzero.loadModel(new EventOwnerId("owner")).get()));
        }
    }

    @Test
    void skippingAnAliasStreamStillLoadsEveryPageOfAnotherDependency() {
        var client = new ObservedClient();
        try (Fluxzero app = application(client)) {
            batch(app, () -> {
                commit(app, new CreateEventOwner(new EventOwnerId("owner"), "free"));
                for (int i = 0; i < 6; i++) {
                    commit(app, new RenameOwner(new EventOwnerId("owner"), i % 2 == 0 ? "temporary" : "free"));
                }
                for (int i = 0; i < 7; i++) {
                    commit(app, new PutPagedPlan(new PagedPlanId("paged-plan"), i));
                }
            }, () -> {
                app.cache().clear();
                client.limitPages = true;
                commit(app, new CreateReceipt(new ReceiptId("free"), new PagedPlanId("paged-plan")));
                client.limitPages = false;
            });
            assertEquals(1L, client.reads.stream().flatMap(read -> read.getRequests().stream())
                    .filter(stream -> stream.getModelId().equals("free")).count());
            assertTrue(client.reads.stream().flatMap(read -> read.getRequests().stream())
                    .filter(stream -> stream.getModelId().equals("paged-plan")).count() > 1L);
            assertEquals(8, client.memberships.stream().mapToInt(Integer::intValue).sum(),
                         "One foreign membership and all seven actual dependency memberships are transferred");
            assertEquals(new Receipt(new ReceiptId("free"), 6),
                         app.apply(fz -> Fluxzero.loadModel(new ReceiptId("free")).get()));
            app.cache().clear();
            assertEquals(new Receipt(new ReceiptId("free"), 6),
                         app.apply(fz -> Fluxzero.loadModel(new ReceiptId("free")).get()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPrimaryIdentityStillOccupiesTheIdWhenPresentOrDeleted(boolean deleted) {
        try (Fluxzero app = application(LocalClient.newInstance())) {
            commit(app, new CreateEventOwner(new EventOwnerId("free"), "another-alias"));
            if (deleted) { commit(app, new DeleteOwner(new EventOwnerId("free"))); }
            app.cache().clear();
            var failure = assertThrows(CompletionException.class,
                    () -> commit(app, new CreateTarget(new TargetId("free"))));
            assertEquals(ModelErrors.idUsedByOtherModel("free", "EventOwner").getMessage(),
                         assertInstanceOf(IllegalCommandException.class, failure.getCause()).getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentWriteValidatesThePrimaryIdentityRatherThanItsForeignAlias(boolean createPrimary) {
        var client = new ObservedClient();
        try (Fluxzero app = application(client); Fluxzero peer = application(client)) {
            var raced = new AtomicBoolean();
            batch(app, () -> commit(app, new CreateEventOwner(new EventOwnerId("owner"), "free")), () -> {
                client.beforeCommit = request -> {
                    if (raced.compareAndSet(false, true)) {
                        assertTrue(request.getReadModelIds().contains("free"));
                        assertTrue(request.getReadAliasIds().isEmpty());
                        Object concurrentChange = createPrimary
                                ? new CreateDocumentOwner(new DocumentOwnerId("free"), "other")
                                : new RenameOwner(new EventOwnerId("owner"), "moved");
                        // This represents another application, outside the pending writer's ordered batch.
                        ThreadLocalContext.Snapshot.empty().run(() -> peer.apply(fz ->
                                fz.executeModelCommit(new Message(concurrentChange))
                                        .orTimeout(5, TimeUnit.SECONDS).join()));
                    }
                };
                if (createPrimary) {
                    var failure = assertThrows(CompletionException.class,
                            () -> commit(app, new CreateTargetFail(new TargetId("free"))));
                    assertInstanceOf(ModelCommitConflictException.class, failure.getCause());
                } else {
                    commit(app, new CreateTargetFail(new TargetId("free")));
                }
            });
            assertTrue(raced.get());
            app.cache().clear();
            if (createPrimary) {
                assertEquals(new DocumentOwner(new DocumentOwnerId("free"), "other"),
                             app.apply(fz -> Fluxzero.loadModel(new DocumentOwnerId("free")).get()));
            } else {
                assertEquals(new Target(new TargetId("free")),
                             app.apply(fz -> Fluxzero.loadModel(new TargetId("free")).get()));
            }
        }
    }

    private static Fluxzero application(LocalClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of(
                        ApplicationProperties.MODEL_ALIAS_TARGETS_PROPERTY, "false"))).build(client);
    }

    private static void commit(Fluxzero app, Object command) {
        app.apply(fz -> fz.executeModelCommit(new Message(command)).join());
    }

    private static void batch(Fluxzero app, Runnable first, Runnable second) {
        app.apply(fz -> {
            var messages = Stream.of("first", "second").map(value -> {
                var message = new DeserializingMessage(new Message(value), MessageType.COMMAND, fz.serializer());
                message.getSerializedObject().setSegment(17);
                return message;
            }).toList();
            DeserializingMessage.forEachInBatch(messages, message -> {
                if (DeserializingMessage.getMessageBatchIndex() == 0) { first.run(); }
                else { second.run(); }
            });
            return null;
        });
    }

    private static final class ObservedClient extends LocalClient {
        final List<GetModelEvents> reads = new CopyOnWriteArrayList<>();
        final List<Integer> memberships = new CopyOnWriteArrayList<>();
        volatile boolean limitPages;
        Consumer<CommitModels> beforeCommit = ignored -> {};

        ObservedClient() { super(null); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            EventStoreClient observed = mock(EventStoreClient.class, delegatesTo(storage));
            doAnswer(invocation -> {
                GetModelEvents request = invocation.getArgument(0);
                boolean limited = limitPages && request.getRequests().stream()
                        .anyMatch(stream -> stream.getModelId().equals("free")
                                            || stream.getModelId().equals("paged-plan"));
                if (limited) {
                    var streams = request.getRequests().stream().map(stream -> new ModelEventStreamRequest(
                            stream.getModelId(), stream.getLastSequenceNumber(), Math.min(1, stream.getMaxSize()),
                            stream.isIncludeDocumentVersion())).toList();
                    request = request instanceof GetModelEventsByIdentity explicit
                            ? new GetModelEventsByIdentity(streams, request.getBoundary(), request.getMaxBytes(),
                                                          explicit.getSelection())
                            : new GetModelEvents(streams, request.getBoundary(), request.getMaxBytes());
                }
                var result = storage.getModelEvents(request);
                if (limited) {
                    reads.add(request);
                    memberships.add(result.getStreams().stream().mapToInt(stream -> stream.getMemberships().size()).sum());
                }
                return result;
            }).when(observed).getModelEvents(any());
            doAnswer(invocation -> {
                CommitModels request = invocation.getArgument(0);
                beforeCommit.accept(request);
                return storage.commitModels(request);
            }).when(observed).commitModels(any());
            return observed;
        }
    }

    static class EventOwnerId extends Id<EventOwner> { EventOwnerId(String id) { super(id); } }
    static class DocumentOwnerId extends Id<DocumentOwner> { DocumentOwnerId(String id) { super(id); } }
    static class DocumentTargetId extends Id<DocumentTarget> { DocumentTargetId(String id) { super(id); } }
    static class TargetId extends Id<Target> { TargetId(String id) { super(id); } }
    static class PlanId extends Id<Plan> { PlanId(String id) { super(id); } }
    static class PagedPlanId extends Id<PagedPlan> { PagedPlanId(String id) { super(id); } }
    static class ReceiptId extends Id<Receipt> { ReceiptId(String id) { super(id); } }

    @Model(searchable = false)
    record PagedPlan(@EntityId PagedPlanId pagedPlanId, int number) {}

    @Model(searchable = false)
    record Receipt(@EntityId ReceiptId receiptId, int number) {}

    @Model(searchable = false)
    interface Plan { @EntityId PlanId planId(); }

    @Model(searchable = false)
    record StoredPlan(@EntityId PlanId planId) implements Plan {}

    @Model(searchable = false)
    record EventOwner(@EntityId EventOwnerId eventOwnerId, @Alias String alias) {}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
    record DocumentOwner(@EntityId DocumentOwnerId documentOwnerId, @Alias String alias) {}

    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
    record DocumentTarget(@EntityId DocumentTargetId documentTargetId, @Alias String alias) {}

    @Model(searchable = false)
    record Target(@EntityId TargetId targetId) {}

    record CreateEventOwner(EventOwnerId eventOwnerId, String alias) {
        @Apply EventOwner apply() { return new EventOwner(eventOwnerId, alias); }
    }

    record CreateDocumentOwner(DocumentOwnerId documentOwnerId, String alias) {
        @Apply DocumentOwner apply() { return new DocumentOwner(documentOwnerId, alias); }
    }

    record CreateDocumentTarget(DocumentTargetId documentTargetId, String alias) {
        @Apply DocumentTarget apply() { return new DocumentTarget(documentTargetId, alias); }
    }

    record CreateTarget(TargetId targetId) {
        @Apply Target apply() { return new Target(targetId); }
    }

    record PutPagedPlan(PagedPlanId pagedPlanId, int number) {
        @Apply PagedPlan apply(@Nullable PagedPlan before) { return new PagedPlan(pagedPlanId, number); }
    }

    record CreateReceipt(ReceiptId receiptId, PagedPlanId pagedPlanId) {
        @Apply Receipt apply(PagedPlan plan) { return new Receipt(receiptId, plan.number()); }
    }

    record CreateTargetFail(TargetId targetId) {
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL) Target apply() { return new Target(targetId); }
    }

    record RenameOwner(EventOwnerId eventOwnerId, String alias) {
        @Apply EventOwner apply(EventOwner before) { return new EventOwner(eventOwnerId, alias); }
    }

    record DeleteOwner(EventOwnerId eventOwnerId) {
        @Apply EventOwner apply(EventOwner before) { return null; }
    }

    record CreatePlan(PlanId planId) {
        @Apply StoredPlan apply() { return new StoredPlan(planId); }
    }

    record CreateUsingAbstractPlan(TargetId targetId, PlanId planId) {
        @Apply Target apply(Plan plan) { return new Target(targetId); }
    }

    record CreateUsingConcretePlan(TargetId targetId, PlanId planId) {
        @Apply Target apply(StoredPlan plan) { return new Target(targetId); }
    }
}
