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
import org.junit.jupiter.params.ParameterizedTest;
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

    record CreateTargetFail(TargetId targetId) {
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL) Target apply() { return new Target(targetId); }
    }

    record RenameOwner(EventOwnerId eventOwnerId, String alias) {
        @Apply EventOwner apply(EventOwner before) { return new EventOwner(eventOwnerId, alias); }
    }
}
