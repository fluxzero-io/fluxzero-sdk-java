/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A command that can only create its Model is evaluated without reading that Model. Every outcome must equal the
 * outcome a command gives that reads the Model first; only the requests differ.
 */
class ModelCreateWithoutReadTest {
    private final CountingClient client = new CountingClient();
    private Fluxzero app;
    private Fluxzero otherInstance;

    /** Starts two instances that both observe the store, so neither needs a read to know a recent state. */
    private void start() throws Exception {
        app = application(client);
        otherInstance = application(client.uncounted());
        // A tracker starting after the other instance's first commit can refresh the seed after reset().
        // Establish both cursors on the empty store before either instance writes.
        assertNull(item(app, "seed"));
        assertNull(item(otherInstance, "other-seed"));
        client.awaitTrackersAtHead();
        commit(app, new CreateItem("seed", 1));
        commit(otherInstance, new CreateItem("other-seed", 1));
        commit(app, new CreateGroup("group"));
        otherInstance.apply(fc -> Fluxzero.loadModel("group", Group.class).get());
        client.awaitTrackersAtHead();
        client.reset();
    }

    @AfterEach
    void tearDown() {
        if (otherInstance != null) { otherInstance.close(); }
        if (app != null) { app.close(); }
    }

    private static Fluxzero application(CountingClient client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableTrackingMetrics()
                .build(client);
    }

    @Test
    void newModelIsCreatedWithoutReadingIt() throws Exception {
        start();
        commit(app, new CreateItem("new", 7));
        assertEquals(0, client.reads.get(), "A command that can only create must not read its Model");
        assertEquals(1, client.commits.get());
        assertEquals(new Item("new", 7), item(app, "new"));
        assertEquals(new Item("new", 7), item(otherInstance, "new"));
    }

    @Test
    void createOverStateWithoutStoredEventsIsReported() throws Exception {
        start();
        try (Fluxzero earlierVersion = application(client.uncounted())) {
            commit(earlierVersion, new CreateDocumentItem("converted", 1));
            // Closing the writer first can leave its last recorded tracker position behind this commit.
            client.awaitTrackersAtHead();
        }
        client.reset();

        RuntimeException failure = assertThrows(RuntimeException.class,
                                                () -> commit(app, new CreateItem("converted", 2)));
        Throwable cause = failure;
        while (!(cause instanceof EventSourcingException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertInstanceOf(EventSourcingException.class, cause);
        assertTrue(cause.getMessage().contains("'converted'")
                   && cause.getMessage().contains("without stored events"), cause.getMessage());
    }

    @Test
    void createdChildJoinsItsParent() throws Exception {
        start();
        commit(app, new CreateMember("m1", "group"));
        assertEquals(0, client.reads.get(), "A plain parent reference needs no read to be created");
        commit(app, new CreateMember("m2", "group"));
        assertEquals(List.of("m1", "m2"), otherInstance.apply(fc -> Fluxzero.loadCurrentGraph("group", Group.class)
                .children(Member.class).stream().map(member -> member.get().memberId()).sorted().toList()));
    }

    @Test
    void factoryThatReturnsNullDeletesTheExistingModel() throws Exception {
        start();
        commit(otherInstance, new CreateItem("removed", 1));
        commit(app, new PutOrRemoveItem("removed", true));
        assertNull(item(app, "removed"));
        client.awaitTrackersAtHead();
        assertNull(item(otherInstance, "removed"));

        commit(app, new PutOrRemoveItem("never-there", true));
        assertNull(item(app, "never-there"));
    }

    /** Whether the Model really does not exist is settled before a rule stores something, which then happens once. */
    @Test
    void aRuleStoresNothingBeforeItIsKnownThatTheModelExists() throws Exception {
        start();
        commit(app, new CreateItem("count", 0));
        commit(otherInstance, new CreateItem("taken", 1));
        client.awaitTrackersAtHead();
        assertThrows(RuntimeException.class, () -> commit(app, new CreateCountedItem("taken", "count")));
        assertEquals(new Item("count", 1), item(app, "count"));
        commit(app, new CreateCountedItem("free", "count"));
        assertEquals(new Item("count", 2), item(app, "count"));
    }

    private static Item item(Fluxzero application, String itemId) {
        return application.apply(fc -> Fluxzero.loadModel(itemId, Item.class).get());
    }

    private static void commit(Fluxzero application, Object command) {
        application.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    /**
     * Counts the reads and commits that the instance under test sends to the in-memory store. The other instance
     * uses that store through {@link #uncounted()}: it refreshes its own cache in the background whenever the
     * instance under test commits, and those reads say nothing about the command being measured.
     */
    private static final class CountingClient extends LocalClient {
        /** Every read of events or relationships. */
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();
        /** Runs once, after the next commit was prepared and before it reaches the store. */
        final AtomicReference<Runnable> beforeNextCommit = new AtomicReference<>();
        /** Per instance, the state boundary after which its tracker last asked for updates. */
        private final Map<CountingClient, Long> trackingPositions;
        private final CountingClient counted;
        private EventStoreClient storage;

        CountingClient() {
            super(null);
            counted = null;
            trackingPositions = new HashMap<>();
        }

        private CountingClient(CountingClient counted) {
            super(null);
            this.counted = counted;
            trackingPositions = counted.trackingPositions;
        }

        /** A client for another instance on the same store whose requests are not counted. */
        CountingClient uncounted() {
            return new CountingClient(this);
        }

        void reset() {
            reads.set(0);
            commits.set(0);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            if (counted == null) {
                storage = super.createEventStoreClient();
            } else {
                counted.getEventStoreClient();
                storage = counted.storage;
            }
            return (EventStoreClient) Proxy.newProxyInstance(
                    EventStoreClient.class.getClassLoader(), new Class<?>[]{EventStoreClient.class},
                    (proxy, method, arguments) -> {
                        switch (method.getName()) {
                            case "getModelEvents", "getModelGraph" -> {
                                if (counted == null) {
                                    reads.incrementAndGet();
                                }
                            }
                            case "trackModelUpdates" -> {
                                if (((TrackModelUpdates) arguments[0]).getMaxWaitMillis() > 0) {
                                    synchronized (trackingPositions) {
                                        trackingPositions.put(this, ((TrackModelUpdates) arguments[0]).getLastStateIndex());
                                        trackingPositions.notifyAll();
                                    }
                                }
                            }
                            case "commitModels" -> {
                                if (counted == null) {
                                    commits.incrementAndGet();
                                    Runnable intervening = beforeNextCommit.getAndSet(null);
                                    if (intervening != null) {
                                        intervening.run();
                                    }
                                }
                            }
                            case "close" -> {
                                if (counted != null) {
                                    // The store belongs to the counted client, which closes it.
                                    return null;
                                }
                            }
                            default -> {
                            }
                        }
                        try {
                            return method.invoke(storage, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        /**
         * Returns once the tracker of every started instance has requested the updates after the current state
         * boundary. A tracker only asks from a boundary after it has applied every update through it.
         */
        void awaitTrackersAtHead() throws Exception {
            long boundary = storage.trackModelUpdates(new TrackModelUpdates(-1L, 1, 0L))
                    .get(5, TimeUnit.SECONDS).getCurrentStateIndex();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            synchronized (trackingPositions) {
                while (trackingPositions.size() < 2
                       || trackingPositions.values().stream().anyMatch(position -> position < boundary)) {
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    assertTrue(remaining > 0, "The Model cache trackers did not reach state boundary " + boundary);
                    trackingPositions.wait(remaining);
                }
            }
        }
    }

    @Model(searchable = false, name = "CreateWithoutReadItem")
    record Item(@EntityId String itemId, int value) {}

    /** The same stored type as {@link Item} before it became event-sourced. */
    @Model(searchable = false, name = "CreateWithoutReadItem", persistence = ModelPersistence.DOCUMENT)
    record DocumentItem(@EntityId String itemId, int value) {}

    record CreateDocumentItem(String itemId, int value) {
        @Apply(publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
        DocumentItem apply() { return new DocumentItem(itemId, value); }
    }

    @Model(searchable = false, name = "CreateWithoutReadGroup")
    record Group(@EntityId String groupId) {}

    @Model(searchable = false, name = "CreateWithoutReadMember")
    record Member(@EntityId String memberId, @Parent(value = Group.class, pathInParent = "members") String groupId) {}

    record CreateItem(String itemId, int value) {
        @Apply Item apply() { return new Item(itemId, value); }
    }

    record RaiseItem(String itemId) {
        @Apply Item apply(Item item) { return new Item(itemId, item.value() + 1); }
    }

    record CreateCountedItem(String itemId, String countId) {
        @AssertLegal void check() {
            Fluxzero.assertAndApply(new RaiseItem(countId));
            Fluxzero.loadModel("absent", Item.class).get();
        }
        @Apply Item create() { return new Item(itemId, 1); }
    }

    record CreateGroup(String groupId) {
        @Apply Group apply() { return new Group(groupId); }
    }

    record CreateMember(String memberId, String groupId) {
        @Apply Member apply() { return new Member(memberId, groupId); }
    }

    record PutOrRemoveItem(String itemId, boolean remove) {
        @Apply Item apply() { return remove ? null : new Item(itemId, 0); }
    }
}
