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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * While one message is handled, a repeated {@code loadCurrentGraph} of the same Model returns the Graph that was
 * resolved first, until this instance changes a Model or its tracker has observed a newer change.
 */
class CurrentGraphSharingTest {
    private final CountingClient client = new CountingClient();
    private final AtomicReference<Callable<?>> scenario = new AtomicReference<>();
    private Fluxzero app;
    private Fluxzero otherInstance;

    @BeforeEach
    void start() throws Exception {
        app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableTrackingMetrics()
                .build(client);
        otherInstance = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableTrackingMetrics()
                .build(client.uncounted());
        app.registerHandlers(new Handler());
        commit(app, new CreateItem("a", 1));
        commit(app, new CreateItem("b", 10));
        commit(otherInstance, new IncrementItem("b"));
        client.awaitTrackersAtHead();
        // This instance refreshes "b" in the background after the other instance changed it; a load waits for that.
        assertEquals(new Item("b", 11), app.apply(fc -> Fluxzero.loadModel("b", Item.class).get()));
        client.reads.set(0);
    }

    @AfterEach
    void tearDown() {
        if (otherInstance != null) { otherInstance.close(); }
        if (app != null) { app.close(); }
    }

    @Test
    void repeatedLoadInOneMessageReturnsTheSameGraph() {
        inMessage(() -> {
            Graph<Item> first = Fluxzero.loadCurrentGraph("a", Item.class);
            assertEquals(new Item("a", 1), first.get());
            assertSame(first, Fluxzero.loadCurrentGraph("a", Item.class));
            assertSame(first, Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
        assertEquals(1, client.reads.get(), "Only the first load pins a storage boundary");
    }

    @Test
    void currentViewOfAGraphIsAlwaysResolvedAgain() {
        inMessage(() -> {
            Graph<Item> first = Fluxzero.loadCurrentGraph("a", Item.class);
            Graph<Item> again = first.current();
            assertNotSame(first, again);
            assertEquals(new Item("a", 1), again.get());
            assertSame(first, Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
        assertEquals(2, client.reads.get());
    }

    @Test
    void everyModelAndIdentifierModeHasItsOwnGraph() {
        inMessage(() -> {
            Graph<Item> a = Fluxzero.loadCurrentGraph("a", Item.class);
            Graph<Item> b = Fluxzero.loadCurrentGraph("b", Item.class);
            assertEquals(new Item("a", 1), a.get());
            assertEquals(new Item("b", 11), b.get());
            assertNotSame(a, Fluxzero.loadCurrentGraph("a", Item.class, false));
            assertSame(a, Fluxzero.loadCurrentGraph("a", Item.class));
            assertSame(b, Fluxzero.loadCurrentGraph("b", Item.class));
            return null;
        });
    }

    @Test
    void ownCommitIsVisibleToTheNextLoad() {
        inMessage(() -> {
            Graph<Item> before = Fluxzero.loadCurrentGraph("a", Item.class);
            assertEquals(new Item("a", 1), before.get());
            Fluxzero.assertAndApply(new IncrementItem("a"));
            assertEquals(new Item("a", 2), Fluxzero.loadCurrentGraph("a", Item.class).get());
            assertEquals(new Item("a", 1), before.get(), "A Graph that was handed out never advances");
            return null;
        });
    }

    @Test
    void commitOfThisInstanceOutsideTheMessageIsVisibleToTheNextLoad() {
        inMessage(() -> {
            assertEquals(new Item("a", 1), Fluxzero.loadCurrentGraph("a", Item.class).get());
            // What a nested command amounts to when this instance handles it on another thread.
            CompletableFuture.runAsync(() -> commit(app, new IncrementItem("a"))).join();
            assertEquals(new Item("a", 2), Fluxzero.loadCurrentGraph("a", Item.class).get());
            return null;
        });
    }

    @Test
    void ownDeletionIsVisibleToTheNextLoad() {
        inMessage(() -> {
            assertEquals(new Item("a", 1), Fluxzero.loadCurrentGraph("a", Item.class).get());
            Fluxzero.get().modelRepository().deleteModel("a", ModelDeletionCascade.NONE).join();
            assertNull(Fluxzero.loadCurrentGraph("a", Item.class).get());
            return null;
        });
    }

    @Test
    void changeObservedFromAnotherInstanceIsVisibleToTheNextLoad() {
        inMessage(() -> {
            Graph<Item> before = Fluxzero.loadCurrentGraph("a", Item.class);
            assertEquals(new Item("a", 1), before.get());
            commit(otherInstance, new IncrementItem("a"));
            client.awaitTrackersAtHead();
            Graph<Item> after = Fluxzero.loadCurrentGraph("a", Item.class);
            assertEquals(new Item("a", 2), after.get());
            assertSame(after, Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
    }

    @Test
    void rejectedCommitEndsTheSharingBeforeTheTrackerObservesTheChange() {
        inMessage(() -> {
            Graph<Item> observed = Fluxzero.loadCurrentGraph("a", Item.class);
            assertEquals(new Item("a", 1), observed.get());
            client.holdTracking();
            try {
                commit(otherInstance, new IncrementItem("a"));
                assertSame(observed, Fluxzero.loadCurrentGraph("a", Item.class),
                           "Nothing has told this instance about the change yet");
                assertFalse(observed.compareAndSet(new Item("a", 5)));
                assertEquals(new Item("a", 2), Fluxzero.loadCurrentGraph("a", Item.class).get());
            } finally {
                client.releaseTracking();
            }
            return null;
        });
    }

    @Test
    void changeOfAnotherModelAlsoEndsTheSharing() {
        inMessage(() -> {
            Graph<Item> before = Fluxzero.loadCurrentGraph("a", Item.class);
            commit(otherInstance, new IncrementItem("b"));
            client.awaitTrackersAtHead();
            // The tracker reports that something changed, not what a Graph of "a" would have shown of it.
            assertNotSame(before, Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
    }

    @Test
    void messagesDoNotShareTheirGraphs() {
        AtomicReference<Graph<Item>> first = new AtomicReference<>();
        inMessage(() -> {
            first.set(Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
        inMessage(() -> {
            assertNotSame(first.get(), Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
        assertEquals(2, client.reads.get());
    }

    @Test
    void loadsOutsideAMessageAreNotShared() {
        app.apply(fc -> {
            Graph<Item> first = Fluxzero.loadCurrentGraph("a", Item.class);
            assertNotSame(first, Fluxzero.loadCurrentGraph("a", Item.class));
            return null;
        });
        assertEquals(2, client.reads.get());
    }

    @ParameterizedTest
    @CsvSource({"0,false,false,true", "0,true,false,true", "1,false,false,true", "1,true,false,true",
                "0,false,true,true", "0,true,true,true", "1,false,true,true", "1,true,true,true",
                "0,false,true,false", "0,true,true,false", "1,false,true,false", "1,true,true,false"})
    void graphInjectionStartsAnIndependentMutationAtStorageCurrentState(
            int initial, boolean retry, boolean graph, boolean precedingCurrentRead)
            throws Exception {
        prepareReservation(initial);
        client.holdTracking();
        try {
            commit(otherInstance, new IncrementItem("stock"));
            inMessage(() -> {
                if (precedingCurrentRead) {
                    assertEquals(initial + 1, Fluxzero.loadCurrentGraph("stock", Item.class).get().value());
                }
                Probe probe = new Probe();
                client.probe = probe;
                client.commits.set(0);
                try {
                    if (!graph && initial == 0) {
                        assertInstanceOf(IllegalCommandException.class,
                                         rootCause(assertThrows(RuntimeException.class,
                                                 () -> Fluxzero.assertAndApply(resume(retry, false)))));
                        assertEquals(List.of(0), probe.observed);
                        assertEquals(0, client.commits.get(), "An assertion rejection does not reach conflict handling");
                    } else if (!graph && !retry) {
                        assertInstanceOf(ModelCommitConflictException.class,
                                         rootCause(assertThrows(RuntimeException.class,
                                                 () -> Fluxzero.assertAndApply(resume(false, false)))));
                        assertEquals(List.of(1), probe.observed);
                        assertEquals(1, client.commits.get());
                    } else {
                        Fluxzero.assertAndApply(resume(retry, graph));
                        assertEquals(graph ? List.of(initial + 1) : List.of(1, 2), probe.observed);
                        assertEquals(graph ? 1 : 2, client.commits.get());
                        assertTrue(Fluxzero.loadModel("reservation", Reservation.class).get().resumed());
                    }
                } finally { client.probe = null; }
                return null;
            });
        } finally { client.releaseTracking(); }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void graphInjectionKeepsTheAttemptPinnedAndHonorsConflictsAfterTheAssertionRead(
            boolean retry, boolean expanded) throws Exception {
        prepareReservation(0);
        client.holdTracking();
        try {
            commit(otherInstance, new IncrementItem("stock"));
            inMessage(() -> {
                assertEquals(1, Fluxzero.loadCurrentGraph("stock", Item.class).get().value());
                Probe probe = new Probe();
                probe.afterRead = () -> commit(otherInstance, new IncrementItem("stock"));
                client.probe = probe;
                client.commits.set(0);
                try {
                    if (retry) {
                        Fluxzero.assertAndApply(expanded ? new ResumeExpanded("reservation", true) : resume(true, true));
                        assertEquals(expanded ? List.of(1, 1, 2, 2) : List.of(1, 2), probe.observed);
                        assertEquals(2, client.commits.get());
                        assertTrue(Fluxzero.loadModel("reservation", Reservation.class).get().resumed());
                    } else {
                        assertInstanceOf(ModelCommitConflictException.class,
                                         rootCause(assertThrows(RuntimeException.class,
                                                 () -> Fluxzero.assertAndApply(expanded ? new ResumeExpanded("reservation", false) : resume(false, true)))));
                        assertEquals(expanded ? List.of(1, 1) : List.of(1), probe.observed);
                        assertEquals(1, client.commits.get());
                        assertFalse(Fluxzero.loadCurrentGraph("reservation", Reservation.class).get().resumed());
                    }
                } finally { client.probe = null; }
                return null;
            });
        } finally { client.releaseTracking(); }
    }

    private void prepareReservation(int initial) throws Exception {
        commit(app, new CreateItem("stock", initial));
        commit(app, new CreateReservation("reservation", "stock"));
        client.awaitTrackersAtHead();
        assertFalse(app.apply(fc -> Fluxzero.loadModel("reservation", Reservation.class).get().resumed()).booleanValue());
    }

    private static Object resume(boolean retry, boolean graph) {
        return graph ? retry ? new ResumeGraphRetry("reservation") : new ResumeGraphFail("reservation")
                : retry ? new ResumePlainRetry("reservation") : new ResumePlainFail("reservation");
    }

    private static Throwable rootCause(Throwable failure) {
        while (failure.getCause() != null) { failure = failure.getCause(); }
        return failure;
    }

    private static class Probe {
        final List<Integer> observed = new ArrayList<>();
        Runnable afterRead;
    }

    private static void requireStock(Reservation reservation, Long boundary) {
        Graph<Item> stock = Fluxzero.loadCurrentGraph(reservation.sku(), Item.class);
        int available = stock.get().value();
        Probe probe = ((CountingClient) Fluxzero.get().client()).probe;
        probe.observed.add(available);
        if (boundary != null) { assertEquals(boundary.longValue(), stock.stateIndex()); }
        Runnable race = probe.afterRead;
        probe.afterRead = null;
        if (race != null) { race.run(); }
        Graph<Item> again = Fluxzero.loadCurrentGraph(reservation.sku(), Item.class);
        assertEquals(stock.stateIndex(), again.stateIndex());
        assertEquals(available, again.get().value(), "Current cannot advance an already pinned attempt");
        if (available == 0) { throw new IllegalCommandException("Out of stock"); }
    }

    @Model(searchable = false)
    record Reservation(@EntityId String reservationId, String sku, boolean resumed) {
        Reservation resume() { return new Reservation(reservationId, sku, true); }
    }
    record CreateReservation(String reservationId, String sku) {
        @Apply Reservation apply() { return new Reservation(reservationId, sku, false); }
    }
    record ResumeExpanded(String reservationId, boolean retry) {
        @InterceptApply List<?> expand() {
            return List.of(new ReadBeforeResume(reservationId), resume(retry, true));
        }
    }
    record ReadBeforeResume(String reservationId) {
        @AssertLegal void check(Reservation reservation) { requireStock(reservation, null); }
        @Apply Reservation apply(Reservation reservation) { return reservation; }
    }
    record ResumeGraphFail(String reservationId) {
        @AssertLegal void check(Graph<Reservation> reservation) {
            requireStock(reservation.get(), reservation.stateIndex());
        }
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL) Reservation apply(Reservation reservation) {
            return reservation.resume();
        }
    }
    record ResumeGraphRetry(String reservationId) {
        @AssertLegal void check(Graph<Reservation> reservation) {
            requireStock(reservation.get(), reservation.stateIndex());
        }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply(Reservation reservation) {
            return reservation.resume();
        }
    }
    record ResumePlainFail(String reservationId) {
        @AssertLegal void check(Reservation reservation) { requireStock(reservation, null); }
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL) Reservation apply(Reservation reservation) {
            return reservation.resume();
        }
    }
    record ResumePlainRetry(String reservationId) {
        @AssertLegal void check(Reservation reservation) { requireStock(reservation, null); }
        @Apply(conflictPolicy = ModelConflictPolicy.RETRY) Reservation apply(Reservation reservation) {
            return reservation.resume();
        }
    }

    /** Runs the scenario while this instance handles a command and rethrows what it threw. */
    private void inMessage(Callable<?> action) {
        scenario.set(action);
        app.commandGateway().sendAndWait(new Run());
    }

    private static void commit(Fluxzero application, Object command) {
        application.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    class Handler {
        @HandleCommand
        Object handle(Run run) throws Exception {
            return scenario.get().call();
        }
    }

    record Run() {}

    @Model(searchable = false, name = "CurrentGraphSharingItem")
    record Item(@EntityId String itemId, int value) {}

    record CreateItem(String itemId, int value) {
        @Apply Item apply() { return new Item(itemId, value); }
    }

    record IncrementItem(String itemId) {
        @Apply Item apply(Item item) { return new Item(itemId, item.value() + 1); }
    }

    /** Counts the reads of the instance under test; the other instance uses the same store uncounted. */
    private static final class CountingClient extends LocalClient {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();
        volatile Probe probe;
        private final List<Long> trackingPositions;
        private final AtomicReference<CompletableFuture<Void>> trackingGate =
                new AtomicReference<>(CompletableFuture.completedFuture(null));
        private final CountingClient counted;
        private EventStoreClient storage;

        CountingClient() {
            super(null);
            counted = null;
            trackingPositions = new ArrayList<>();
        }

        private CountingClient(CountingClient counted) {
            super(null);
            this.counted = counted;
            trackingPositions = counted.trackingPositions;
        }

        CountingClient uncounted() {
            return new CountingClient(this);
        }

        /** Withholds the Model updates of the counted instance, including a request that is already waiting. */
        void holdTracking() {
            trackingGate.set(new CompletableFuture<>());
        }

        void releaseTracking() {
            trackingGate.get().complete(null);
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
                            // Preserve the coherent-boundary peer contract. Per-fact peers and their boundary
                            // fallback are covered separately in ModelReadFactsTest.
                            case "supportsModelReadFacts" -> { return false; }
                            case "commitModels" -> { if (counted == null) { commits.incrementAndGet(); } }
                            case "getModelEvents", "getModelGraph" -> {
                                if (counted == null) {
                                    reads.incrementAndGet();
                                }
                            }
                            case "trackModelUpdates" -> {
                                if (((TrackModelUpdates) arguments[0]).getMaxWaitMillis() > 0) {
                                    synchronized (trackingPositions) {
                                        trackingPositions.add(((TrackModelUpdates) arguments[0]).getLastStateIndex());
                                        trackingPositions.notifyAll();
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
                            Object result = method.invoke(storage, arguments);
                            if (counted == null && method.getName().equals("trackModelUpdates")) {
                                return ((CompletableFuture<?>) result).thenCompose(
                                        updates -> trackingGate.get().thenApply(released -> updates));
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        /** Returns once both instances have requested the updates after the current state boundary. */
        void awaitTrackersAtHead() throws Exception {
            long boundary = storage.trackModelUpdates(new TrackModelUpdates(-1L, 1, 0L))
                    .get(5, TimeUnit.SECONDS).getCurrentStateIndex();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            synchronized (trackingPositions) {
                while (trackingPositions.stream().filter(position -> position >= boundary).count() < 2) {
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    assertTrue(remaining > 0, "The Model cache trackers did not reach state boundary " + boundary);
                    trackingPositions.wait(remaining);
                }
            }
        }
    }
}
