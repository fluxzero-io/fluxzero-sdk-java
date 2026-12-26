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

import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.sdk.modeling.ModelCommitPolicy.ASYNC_AFTER_BATCH;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

/** The Graph that {@code loadModel} returns: its value comes from the cache and relationships are read on demand. */
class LoadModelTest {

    @ParameterizedTest @CsvSource({"false,event", "true,event", "false,document", "true,document"})
    void relationshipsAreReadOnceAndOnlyWhenRequested(boolean async, String storage) {
        Parents parents = Parents.valueOf(storage);
        fixture(async).givenCommands(parents.create("parent", "first"), parents.addChild("child"))
                .givenCommands(parents.addChild("other")).spy().whenExecuting(fc -> {
                    Fluxzero.loadModel("parent", parents.type).get();
                    EventStoreClient client = fc.client().getEventStoreClient();
                    clearInvocations(client);
                    Graph<?> parent = Fluxzero.loadModel("parent", parents.type);
                    assertEquals("first", parents.name(parent));
                    if (parents == Parents.event) { assertEquals(0, reads(client)); }
                    clearInvocations(client);
                    assertEquals(List.of("child", "other"), childIds(parent));
                    assertEquals(List.of("child", "other"), childIds(parent));
                    assertEquals(1, reads(client));
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest @CsvSource({"false,event", "true,event", "false,document", "true,document"})
    void aValueKeepsTheRelationshipsThatItHadWhenItWasReplaced(boolean async, String storage) {
        Parents parents = Parents.valueOf(storage);
        fixture(async).givenCommands(parents.create("parent", "first"), parents.addChild("child"))
                .whenExecuting(fc -> {
                    Graph<?> parent = Fluxzero.loadModel("parent", parents.type);
                    Graph<?> all = Fluxzero.loadModels(List.of("parent"), parents.type).getFirst();
                    Graph<?> unchanged = Fluxzero.loadModel("parent", parents.type);
                    Fluxzero.sendCommandAndWait(parents.addChild("other"));
                    assertEquals(List.of("child", "other"), childIds(unchanged));

                    Fluxzero.sendCommandAndWait(parents.create("parent", "second"));
                    for (Graph<?> before : List.of(parent, all)) {
                        assertEquals("first", parents.name(before));
                        assertEquals(List.of("child"), childIds(before));
                    }
                    Fluxzero.sendCommandAndWait(parents.addChild("third"));
                    assertEquals(List.of("child", "other"), childIds(unchanged));
                    Graph<?> after = Fluxzero.loadModel("parent", parents.type);
                    assertEquals("second", parents.name(after));
                    assertEquals(List.of("child", "other", "third"), childIds(after));
                }).expectSuccessfulResult().expectNoErrors();
    }

    /** The cache does not know yet that the child was added after the state of the parent that it holds. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aReplacedValueKeepsTheRelationshipsThatThisApplicationStoredBefore(boolean async) throws Exception {
        TestFixture fixture = fixture(async).spy();
        CountDownLatch polling = new CountDownLatch(1);
        doAnswer(invocation -> {
            TrackModelUpdates request = invocation.getArgument(0);
            if (request.getMaxWaitMillis() == 0) { return invocation.callRealMethod(); }
            polling.countDown();
            return new CompletableFuture<TrackModelUpdatesResult>();
        }).when(fixture.getFluxzero().client().getEventStoreClient()).trackModelUpdates(any());
        fixture.givenCommands(new PutEventParent("parent", "first"));
        assertTrue(polling.await(5, SECONDS));
        fixture.givenCommands(new PutEventParent("parent", "second")).whenExecuting(fc -> {
            Fluxzero.sendCommandAndWait(Parents.event.addChild("child"));
            Graph<?> parent = Fluxzero.loadModel("parent", EventParent.class);
            Fluxzero.sendCommandAndWait(new PutEventParent("parent", "third"));
            assertEquals(List.of("child"), childIds(parent));
            assertEquals("second", Parents.event.name(parent));
        }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest @CsvSource({"false,event", "true,event", "false,document", "true,document"})
    void aMissingModelHasNoRelationshipsOfALaterModel(boolean async, String storage) {
        Parents parents = Parents.valueOf(storage);
        fixture(async).whenExecuting(fc -> {
            Graph<?> missing = Fluxzero.loadModel("parent", parents.type);
            assertNull(missing.get());
            Fluxzero.sendCommandAndWait(parents.create("parent", "first"));
            Fluxzero.sendCommandAndWait(parents.addChild("child"));
            Fluxzero.sendCommandAndWait(parents.create("parent", "second"));
            assertEquals(List.of(), childIds(missing));
        }).expectSuccessfulResult().expectNoErrors();
    }

    /** Commands of one tracked batch, whose updates are stored after the last of them. */
    @ParameterizedTest @CsvSource({"event", "document"})
    void aValueKeepsItsRelationshipsWhileUpdatesOfItsMessageBatchArePending(Parents parents) {
        TestFixture.create().givenCommands(parents.create("parent", "stored"), parents.addChild("stored"))
                .whenExecuting(fc -> {
                    List<Graph<?>> loaded = new ArrayList<>();
                    DeserializingMessage.forEachInBatch(IntStream.range(0, 3).mapToObj(
                            i -> new DeserializingMessage(new Message(i), COMMAND, fc.serializer())).toList(), message -> {
                        int i = message.getPayload();
                        loaded.add(Fluxzero.loadModel("parent", parents.type));
                        fc.executeModelCommit(new Message(parents.create("parent", "batch-" + i)));
                        fc.executeModelCommit(new Message(parents.addChild("batch-" + i)));
                        if (i == 2) {
                            // The batch may store the first updates early. An addition that then was still pending
                            // when the value was loaded is not certain, but a later one is never there.
                            for (int j = 0; j < 3; j++) {
                                List<String> children = childIds(loaded.get(j));
                                assertTrue(children.contains("stored"));
                                assertFalse(IntStream.range(j, 3).anyMatch(later -> children.contains("batch-" + later)),
                                            () -> children.toString());
                            }
                        }
                    });
                    assertEquals(List.of("stored", "batch-0", "batch-1"), loaded.stream().map(parents::name).toList());
                }).expectSuccessfulResult().expectNoErrors();
    }

    static TestFixture fixture(boolean async) { return async ? TestFixture.createAsync() : TestFixture.create(); }

    static List<String> childIds(Graph<?> parent) {
        return parent.children(Child.class).stream().map(child -> child.id().toString()).sorted().toList();
    }

    static long reads(EventStoreClient client) {
        return mockingDetails(client).getInvocations().stream()
                .filter(call -> call.getMethod().getName().startsWith("getModel")).count();
    }

    enum Parents {
        event(EventParent.class), document(DocumentParent.class);

        final Class<?> type;

        Parents(Class<?> type) { this.type = type; }

        Object create(String id, String name) {
            return this == event ? new PutEventParent(id, name) : new PutDocumentParent(id, name);
        }

        Object addChild(String childId) {
            return this == event ? new AddChild(childId, "parent", null) : new AddChild(childId, null, "parent");
        }

        String name(Graph<?> graph) {
            return graph.get() instanceof EventParent parent ? parent.name() : ((DocumentParent) graph.get()).name();
        }
    }

    @Model(commitPolicy = ASYNC_AFTER_BATCH)
    record EventParent(@EntityId String parentId, String name) {}
    @Model(persistence = ModelPersistence.DOCUMENT, commitPolicy = ASYNC_AFTER_BATCH)
    record DocumentParent(@EntityId String parentId, String name) {}
    @Model(commitPolicy = ASYNC_AFTER_BATCH)
    record Child(@EntityId String childId, @Parent(EventParent.class) @Nullable String eventParentId,
                        @Parent(DocumentParent.class) @Nullable String documentParentId) {}

    record PutEventParent(String parentId, String name) {
        @Apply EventParent apply(@Nullable EventParent current) { return new EventParent(parentId, name); }
    }

    record PutDocumentParent(String parentId, String name) {
        @Apply DocumentParent apply(@Nullable DocumentParent current) { return new DocumentParent(parentId, name); }
    }

    record AddChild(String childId, @Nullable String eventParentId, @Nullable String documentParentId) {
        @Apply Child apply() { return new Child(childId, eventParentId, documentParentId); }
    }
}
