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
package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.CONCURRENT)
class CurrentGraphBoundaryTest {

    @Test
    void staleFunctionalRejectionIsNotRefreshedOrRetried() throws Exception {
        var client = new DelayedTrackingClient();
        try (Fluxzero reader = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero writer = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            try {
                var repository = (DefaultModelRepository) reader.modelRepository();
                assertTrue(repository.cacheTrackingReadiness().get(5, TimeUnit.SECONDS));
                commit(reader, new CreateRoot("root"));
                repository.load("root", FreshnessRoot.class);
                commit(writer, new UpdateRoot("root"));
                client.eventQueries.clear();
                Throwable failure = assertThrows(Exception.class, () -> commit(reader, new RequireUpdatedRoot("root")));
                while (failure.getCause() != null) { failure = failure.getCause(); }
                assertInstanceOf(io.fluxzero.sdk.tracking.handling.IllegalCommandException.class, failure);
                assertTrue(client.eventQueries.isEmpty(), "An early rejection must not trigger storage verification");
            } finally { client.releaseUpdates.complete(null); }
        }
    }

    record RequireUpdatedRoot(String rootId) {
        @AssertLegal void check(FreshnessRoot root) {
            if (root.version() < 2) { throw new io.fluxzero.sdk.tracking.handling.IllegalCommandException("Old root"); }
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) FreshnessRoot apply(FreshnessRoot root) { return root; }
    }

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"ACCEPT", "FAIL", "RETRY"})
    void nextCommandObservesAnotherApplicationsCommitDuringTheReceivedBatch(
            ModelConflictPolicy policy) throws Exception {
        var client = new DelayedTrackingClient();
        try (Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .configureModelConflictHandling(policy,
                        io.fluxzero.sdk.modeling.ModelConflictResolver.retryIfAllowed(), 3).build(client);
             Fluxzero writer = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client)) {
            try {
                assertTrue(((DefaultModelRepository) app.modelRepository()).cacheTrackingReadiness()
                                   .get(5, TimeUnit.SECONDS));
                commit(app, new CreateRoot("root"));
                var serializer = new JacksonSerializer();
                List<DeserializingMessage> received = List.of(
                        new ObserveRoot("root", 1, List.of()),
                        new ObserveRoot("root", 1, List.of("child")))
                        .stream().map(payload -> new DeserializingMessage(
                                new Message(payload), MessageType.COMMAND, serializer)).toList();
                app.apply(fc -> {
                    DeserializingMessage.forEachInBatch(received, message -> {
                        if (DeserializingMessage.getMessageBatchIndex() == 1) {
                            // This writer belongs to another repository, not this command's pending overlay.
                            CompletableFuture.runAsync(() -> commit(writer, new UpsertChild("child", "root")),
                                    task -> Thread.ofVirtual().name("external-model-writer").start(task))
                                    .orTimeout(5, TimeUnit.SECONDS).join();
                        }
                        fc.executeModelCommit(new Message(message.getPayload())).join();
                    });
                    return null;
                });
            } finally {
                client.releaseUpdates.complete(null);
            }
        }
    }

    @Test
    void backgroundReplayUsesItsOwnerEvenWhenFirstLoadedByAnotherApplication() throws Exception {
        var client = LocalClient.newInstance();
        try (Fluxzero owner = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero writer = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             Fluxzero foreign = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(LocalClient.newInstance())) {
            commit(writer, new CreateRoot("root"));
            var repository = (DefaultModelRepository) owner.modelRepository();
            var replayApplication = new CompletableFuture<Fluxzero>();
            repository.configureReplayRestoration(message -> {
                if (Thread.currentThread().getName().startsWith("fluxzero-model-cache-refresh-")) {
                    replayApplication.complete(Fluxzero.get());
                }
                return message;
            });
            foreign.apply(fc -> repository.load("root", FreshnessRoot.class));
            assertTrue(repository.cacheTrackingReadiness().get(5, TimeUnit.SECONDS));
            foreign.apply(fc -> repository.load("root", FreshnessRoot.class));
            commit(writer, new UpdateRoot("root"));
            assertSame(owner, replayApplication.get(5, TimeUnit.SECONDS));
            assertEquals(new FreshnessRoot("root", 2), repository.load("root", FreshnessRoot.class).get());
        }
    }

    @Test
    void eventWithoutModelCommitKeepsItsFirstGraphBoundaryDuringAncestorLookup() {
        var parents = new CopyOnWriteArrayList<Object>();
        var handler = new Object() {
            @HandleEvent
            void inspect(InspectChild event, DeserializingMessage message) {
                assertNotNull(message.getIndex());
                var child = Fluxzero.loadGraph(event.childId(), FreshnessChild.class);
                assertEquals("first", child.get().rootId());

                // Commit outside the handler's event context, between the value and relationship reads.
                var app = Fluxzero.get();
                CompletableFuture.runAsync(() -> commit(app, new UpsertChild(event.childId(), "second")))
                        .orTimeout(5, TimeUnit.SECONDS).join();
                parents.add(child.ancestor(FreshnessRoot.class).orElseThrow().id());
            }
        };
        TestFixture.createAsync(handler)
                .givenCommands(new CreateRoot("first"), new CreateRoot("second"), new UpsertChild("child", "first"))
                .whenEvent(new InspectChild("child"))
                .expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of("first"), parents);
                    assertEquals("second", Fluxzero.loadCurrentGraph("child", FreshnessChild.class).get().rootId());
                });
    }

    record InspectChild(String childId) {}

    private static void commit(Fluxzero app, Object command) {
        app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    private static class DelayedTrackingClient extends LocalClient {
        final CompletableFuture<Void> releaseUpdates = new CompletableFuture<>();
        final List<GetModelEvents> eventQueries = new CopyOnWriteArrayList<>();

        DelayedTrackingClient() {
            super(null);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient delegate = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(EventStoreClient.class.getClassLoader(),
                    new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("trackModelUpdates")) {
                            TrackModelUpdates request = (TrackModelUpdates) arguments[0];
                            if (request.getMaxWaitMillis() > 0) {
                                return releaseUpdates.thenCompose(ignored -> delegate.trackModelUpdates(request));
                            }
                        }
                        if (method.getName().equals("getModelEvents")) {
                            eventQueries.add((GetModelEvents) arguments[0]);
                        }
                        try {
                            return method.invoke(delegate, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Model(searchable = false, name = "freshness-root")
    record FreshnessRoot(@EntityId String rootId, int version) {}

    @Model(searchable = false, name = "freshness-child")
    record FreshnessChild(@EntityId String childId,
                          @Parent(value = FreshnessRoot.class, pathInParent = "children") String rootId) {}

    record CreateRoot(String rootId) {
        @Apply FreshnessRoot apply() { return new FreshnessRoot(rootId, 1); }
    }

    record UpdateRoot(String rootId) {
        @Apply FreshnessRoot apply(FreshnessRoot root) { return new FreshnessRoot(rootId, root.version() + 1); }
    }

    record ObserveRoot(String rootId, int version, List<Object> expectedChildren) {
        @AssertLegal void check(Graph<FreshnessRoot> root) {
            assertEquals(version, root.get().version());
            assertEquals(expectedChildren, root.children(FreshnessChild.class).stream().map(Graph::id).toList());
        }
        @Apply FreshnessRoot apply(FreshnessRoot root) { return root; }
    }

    record UpsertChild(String childId, String rootId) {
        @Apply FreshnessChild apply(@jakarta.annotation.Nullable FreshnessChild existing) { return new FreshnessChild(childId, rootId); }
    }
}
