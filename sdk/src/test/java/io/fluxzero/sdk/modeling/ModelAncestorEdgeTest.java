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

import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelGraph;
import io.fluxzero.common.api.modeling.TrackModelUpdates;
import io.fluxzero.common.caching.CacheEviction;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Namespaced;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import lombok.experimental.Delegate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins which ancestor an indirect Model parameter receives: the one selected by the stored relationship, across
 * consecutive commands on the same child while the child, its parent or the relationship itself changes. The
 * relationships here do not delete the child with its parent, so a child outlives the parent it still refers to.
 * <p>
 * A change made by another instance is asserted once this instance has examined that update, which is the boundary
 * through which its cached Models are current.
 */
class ModelAncestorEdgeTest {
    private final CountingClient client = new CountingClient();
    private Fluxzero app;
    private Fluxzero otherInstance;

    @BeforeEach
    void setUp() {
        app = application(client);
        otherInstance = application(client.new Peer());
        commit(new CreateRoot("root"));
        commit(new CreateRoot("other"));
        commit(new CreateChild("c1", "root"));
        // The second instance learns the Model contracts and starts tracking before it changes anything.
        otherInstance.apply(fc -> Fluxzero.loadModel("c1", Child.class).get());
        otherInstance.apply(fc -> Fluxzero.loadModel("root", Root.class).get());
    }

    @AfterEach
    void tearDown() {
        otherInstance.close();
        app.close();
    }

    private Fluxzero application(Client client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableTrackingMetrics()
                .disableScheduledCommandHandler().build(client);
    }

    @Test
    void consecutiveCommandsObserveTheCurrentParent() {
        commit(new RefreshChild("c1"));
        assertEquals(1, child().observed());
        commit(new RefreshChild("c1"));
        assertEquals(1, child().observed());
        commit(new IncrementRoot("root"));
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
        commit(new IncrementRoot("root"));
        commit(new IncrementRoot("root"));
        commit(new RefreshChild("c1"));
        assertEquals(4, child().observed());
    }

    @Test
    void movedChildObservesItsNewParent() {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("other"));
        commit(new MoveChild("c1", "other"));
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
        commit(new MoveChild("c1", "root"));
        commit(new RefreshChild("c1"));
        assertEquals(1, child().observed());
    }

    @Test
    void deletedParentIsNoLongerAnAncestor() {
        commit(new RefreshChild("c1"));
        commit(new DeleteRoot("root"));
        assertNoAncestor(() -> commit(new RefreshChild("c1")));
        assertEquals("root", child().rootId());
    }

    @Test
    void recreatedParentDoesNotRestoreTheRelationship() {
        commit(new RefreshChild("c1"));
        commit(new DeleteRoot("root"));
        commit(new CreateRoot("root"));
        assertNoAncestor(() -> commit(new RefreshChild("c1")));
        assertNoAncestor(() -> commit(new RefreshChild("c1")));
    }

    @Test
    void assertionObservesTheCurrentParent() {
        commit(new RefreshChild("c1"));
        app.execute(fc -> Fluxzero.assertLegal(new GuardedRefresh("c1")));
        commit(new NegateRoot("root"));
        Throwable failure = assertThrows(
                Throwable.class, () -> app.execute(fc -> Fluxzero.assertLegal(new GuardedRefresh("c1"))));
        assertTrue(hasCause(failure, "negative"), () -> "Unexpected failure: " + failure);
    }

    @Test
    void knownRelationshipsAreNotReadAgainWhileTheyRemainUnchanged() throws Exception {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        client.primary.currentGraphRequests.set(0);
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
        assertEquals(0, client.primary.currentGraphRequests.get(), "Unchanged relationships must not be read again");

        commit(new MoveChild("c1", "other"));
        client.awaitTrackersAtHead();
        client.primary.currentGraphRequests.set(0);
        commit(new RefreshChild("c1"));
        assertEquals(1, child().observed());
        assertEquals(1, client.primary.currentGraphRequests.get(), "Changed relationships must be read again");
    }

    @Test
    void firstAncestorCommandTakesResidentValuesFromTheRelationshipRead() throws Exception {
        client.primary.currentGraphRequests.set(0);
        client.primary.eventRequests.set(0);
        commit(new RefreshChild("c1"));
        assertEquals(1, child().observed());
        assertEquals(1, client.primary.currentGraphRequests.get());
        client.awaitTrackersAtHead();
        assertEquals(1, otherInstance.apply(fc -> Fluxzero.loadModel("c1", Child.class).get()).observed());
        assertEquals(0, client.primary.eventRequests.get(),
                     "The relationship read already proves that the resident values are current");
    }

    @Test
    void firstAncestorCommandReadsAParentChangedByAnotherInstance() {
        commit(otherInstance, new IncrementRoot("root"));
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
    }

    @Test
    void firstAncestorCommandReadsAChildMovedByAnotherInstance() {
        commit(otherInstance, new IncrementRoot("other"));
        commit(otherInstance, new MoveChild("c1", "other"));
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
        assertEquals("other", child().rootId());
    }

    @Test
    void parentChangedByAnotherInstanceIsObserved() throws Exception {
        commit(new RefreshChild("c1"));
        commit(otherInstance, new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
    }

    @Test
    void childMovedByAnotherInstanceObservesItsNewParent() throws Exception {
        commit(new RefreshChild("c1"));
        commit(otherInstance, new IncrementRoot("other"));
        commit(otherInstance, new MoveChild("c1", "other"));
        client.awaitTrackersAtHead();
        commit(new RefreshChild("c1"));
        assertEquals(2, child().observed());
    }

    @Test
    void parentRecreatedByAnotherInstanceDoesNotRestoreTheRelationship() throws Exception {
        commit(new RefreshChild("c1"));
        commit(otherInstance, new DeleteRoot("root"));
        commit(otherInstance, new CreateRoot("root"));
        client.awaitTrackersAtHead();
        assertNoAncestor(() -> commit(new RefreshChild("c1")));
        assertNoAncestor(() -> commit(new RefreshChild("c1")));
    }

    @Test
    void changedLinkBetweenTargetAndAncestorDoesNotRejectTheCommit() {
        seedLeaf();
        client.beforeNextCommit.set(() -> commit(otherInstance, new TouchChild("c1")));
        client.commits.set(0);
        commit(new RefreshLeaf("leaf"));
        assertEquals(2, leaf().observed());
        assertEquals(2, client.commits.get(), "Only the two accepted commits may reach the store");
    }

    @Test
    void changedAncestorValueRejectsTheCommit() throws Exception {
        seedLeaf();
        // The intervening increment must see the seeded root so only the leaf commit has to retry.
        client.awaitTrackersAtHead();
        client.beforeNextCommit.set(() -> commit(otherInstance, new IncrementRoot("root")));
        client.commits.set(0);
        commit(new RefreshLeaf("leaf"));
        assertEquals(3, leaf().observed());
        assertEquals(3, client.commits.get(), "The commit that read the previous value must be attempted again");
    }

    @Test
    void deletedLinkBetweenTargetAndAncestorRejectsTheCommit() {
        seedLeaf();
        client.beforeNextCommit.set(() -> commit(otherInstance, new DeleteChild("c1")));
        assertNoAncestor(() -> commit(new RefreshLeaf("leaf")));
        assertEquals(1, leaf().observed());
    }

    @Test
    void graphNavigationDoesNotReadKnownRelationshipsAgain() throws Exception {
        commit(new RefreshChild("c1"));
        client.awaitTrackersAtHead();
        client.primary.navigationRequests.set(0);
        assertEquals(1, graphAncestorValue());
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        assertEquals(2, graphAncestorValue());
        assertEquals(0, client.primary.navigationRequests.get(), "Unchanged relationships must not be read again");

        commit(new MoveChild("c1", "other"));
        client.awaitTrackersAtHead();
        assertEquals(1, graphAncestorValue());
        assertEquals(1, client.primary.navigationRequests.get(), "Changed relationships must be read again");
    }

    @Test
    void countsGraphNavigationSeparatelyForEachInstance() throws Exception {
        client.awaitTrackersAtHead();
        client.primary.navigationRequests.set(0);
        client.peer.navigationRequests.set(0);

        assertEquals(1, graphAncestorValue(otherInstance, "c1", Child.class));
        assertEquals(1, client.peer.navigationRequests.get());
        assertEquals(0, client.primary.navigationRequests.get(), "The other instance navigates independently");

        assertEquals(1, graphAncestorValue());
        assertEquals(1, client.primary.navigationRequests.get());
        assertEquals(1, client.peer.navigationRequests.get());
    }

    @Test
    void graphNavigationRetainsTheRelationshipsItRead() throws Exception {
        client.awaitTrackersAtHead();
        client.primary.navigationRequests.set(0);
        assertEquals(1, graphAncestorValue());
        assertEquals(1, client.primary.navigationRequests.get());
        client.primary.valueRequests.set(0);
        assertEquals(1, graphAncestorValue());
        assertEquals(1, client.primary.navigationRequests.get(), "Unchanged relationships must not be read again");
        assertEquals(1, app.apply(fc -> Fluxzero.loadModel("root", Root.class).get()).value());
        assertEquals(0, client.primary.valueRequests.get(), "A parent value read through a Graph must remain cached");
    }

    @Test
    void graphNavigationObservesADeletedParent() throws Exception {
        assertEquals(1, graphAncestorValue());
        commit(new DeleteRoot("root"));
        assertEquals(null, graphAncestorValue());
        client.awaitTrackersAtHead();
        assertEquals(null, graphAncestorValue());
        commit(new CreateRoot("root"));
        client.awaitTrackersAtHead();
        assertEquals(null, graphAncestorValue());
    }

    @Test
    void graphNavigationObservesAnotherInstanceWithoutWaitingForTracking() {
        commit(new RefreshChild("c1"));
        assertEquals(1, graphAncestorValue());
        commit(otherInstance, new IncrementRoot("root"));
        assertEquals(2, graphAncestorValue());
        commit(otherInstance, new IncrementRoot("other"));
        commit(otherInstance, new IncrementRoot("other"));
        commit(otherInstance, new MoveChild("c1", "other"));
        assertEquals(3, graphAncestorValue());
        commit(otherInstance, new DeleteRoot("other"));
        assertEquals(null, graphAncestorValue());
    }

    @Test
    void graphNavigationSpansEveryLevelOfKnownRelationships() throws Exception {
        seedLeaf();
        client.awaitTrackersAtHead();
        client.primary.navigationRequests.set(0);
        assertEquals(2, graphAncestorValue(app, "leaf", Leaf.class));
        assertEquals(0, client.primary.navigationRequests.get(), "Unchanged relationships must not be read again");
        commit(new MoveChild("c1", "other"));
        client.awaitTrackersAtHead();
        assertEquals(1, graphAncestorValue(app, "leaf", Leaf.class));
    }

    @Test
    void graphParameterObservesTheCurrentParent() throws Exception {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        client.primary.navigationRequests.set(0);
        commit(new GraphRefresh("c1"));
        assertEquals(2, child().observed());
        // Let the other instance replay GraphRefresh before checking the command's own navigation count.
        client.awaitTrackersAtHead();
        assertEquals(2, otherInstance.apply(fc -> Fluxzero.loadModel("c1", Child.class).get()).observed());
        assertEquals(0, client.primary.navigationRequests.get(), "Unchanged relationships must not be read again");

        commit(new MoveChild("c1", "other"));
        commit(new GraphRefresh("c1"));
        assertEquals(1, child().observed());
        commit(otherInstance, new IncrementRoot("other"));
        commit(new GraphRefresh("c1"));
        assertEquals(2, child().observed(), "A Graph parameter observes storage without waiting for tracking");
    }

    @Test
    void graphParameterValueChangedBeforeTheCommitIsEvaluatedAgain() throws Exception {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        client.beforeNextCommit.set(() -> commit(otherInstance, new IncrementRoot("root")));
        client.commits.set(0);
        commit(new GraphRefresh("c1"));
        assertEquals(3, child().observed());
        assertEquals(3, client.commits.get(), "The commit that read the previous value must be attempted again");
    }

    @Test
    void graphParameterChildMovedBeforeTheCommitObservesItsNewParent() throws Exception {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        client.beforeNextCommit.set(() -> commit(otherInstance, new MoveChild("c1", "other")));
        commit(new GraphRefresh("c1"));
        assertEquals("other", child().rootId());
        assertEquals(1, child().observed());
    }

    @Test
    void graphParameterParentDeletedBeforeTheCommitRejectsIt() throws Exception {
        commit(new RefreshChild("c1"));
        commit(new IncrementRoot("root"));
        client.awaitTrackersAtHead();
        client.beforeNextCommit.set(() -> commit(otherInstance, new DeleteRoot("root")));
        assertThrows(Throwable.class, () -> commit(new GraphRefresh("c1")));
        assertEquals(1, child().observed());
    }

    @Test
    void graphParameterAssertionWithoutCommitObservesStorage() {
        commit(new RefreshChild("c1"));
        app.execute(fc -> Fluxzero.assertLegal(new GraphGuard("c1")));
        commit(otherInstance, new NegateRoot("root"));
        Throwable failure = assertThrows(
                Throwable.class, () -> app.execute(fc -> Fluxzero.assertLegal(new GraphGuard("c1"))));
        assertTrue(hasCause(failure, "negative"), () -> "Unexpected failure: " + failure);
    }

    private Integer graphAncestorValue() {
        return graphAncestorValue(app, "c1", Child.class);
    }

    @Nested
    class Replay {
        private final Observations reads = client.peer;

        /** Only an event without an outcome makes a rebuild read other Models. */
        @BeforeEach
        void storeNoOutcomes() { client.outcomes = false; }

        @Test
        void replayObservesTheParentAsEachEventObservedIt() throws Exception {
            for (int i = 0; i < 5; i++) {
                commit(new IncrementRoot("root"));
                commit(new AppendParentValue("c1"));
            }
            assertEquals(23456, child().observed());
            assertEquals(child(), replayed("c1", Child.class));
            assertEquals(3, reads.valueRequests.get(),
                         "A parent that is needed again must be read once for the remaining events");
            assertEquals(1, reads.replayGraphRequests.get(),
                         "The relationships at every remaining read boundary must be read once");
        }

        @Test
        void replayAgainstAStoreWithoutRelationshipPeriodsReadsEachBoundary() throws Exception {
            client.ignoreRelationshipPeriods = true;
            for (int i = 0; i < 5; i++) {
                commit(new IncrementRoot("root"));
                commit(new AppendParentValue("c1"));
            }
            commit(new MoveChild("c1", "other"));
            commit(new AppendParentValue("c1"));
            assertEquals(234561, child().observed());
            assertEquals(child(), replayed("c1", Child.class));
            assertEquals(6, reads.replayGraphRequests.get(), "Each read boundary must be read once");
            assertEquals(child(), replayed("c1", Child.class));
            assertEquals(6, reads.replayGraphRequests.get(), "A period must not be requested again");
        }

        @Test
        void replayObservesACachedParentAsEachEventObservedIt() throws Exception {
            for (int i = 0; i < 5; i++) {
                commit(new IncrementRoot("root"));
                commit(new AppendParentValue("c1"));
            }
            commit(new IncrementRoot("root"));
            // Only the parent is cached, at a later state than any of the child's events observed.
            assertEquals(7, replayed("root", Root.class).value());
            reads.valueRequests.set(0);
            assertEquals(child(), otherInstance.apply(fc -> Fluxzero.loadModel("c1", Child.class).get()));
            assertEquals(2, reads.valueRequests.get(), "A cached parent must be read on from its first known view");
        }

        @Test
        void replayObservesEachParentOfAMovedChild() throws Exception {
            commit(new IncrementRoot("other"));
            commit(new IncrementRoot("other"));
            commit(new AppendParentValue("c1"));
            commit(new MoveChild("c1", "other"));
            commit(new AppendParentValue("c1"));
            commit(new IncrementRoot("root"));
            commit(new IncrementRoot("other"));
            commit(new AppendParentValue("c1"));
            commit(new MoveChild("c1", "root"));
            commit(new AppendParentValue("c1"));
            commit(new IncrementRoot("root"));
            commit(new AppendParentValue("c1"));
            assertEquals(13423, child().observed());
            assertEquals(child(), replayed("c1", Child.class));
        }

        @Test
        void replayObservesAParentThatWasLaterDeleted() throws Exception {
            for (int i = 0; i < 3; i++) {
                commit(new IncrementRoot("root"));
                commit(new AppendParentValue("c1"));
            }
            commit(new DeleteRoot("root"));
            commit(new TouchChild("c1"));
            assertEquals(235, child().observed());
            assertEquals(child(), replayed("c1", Child.class));
        }

        @Test
        void replayObservesAParentChangedBetweenUnrelatedEvents() throws Exception {
            commit(new AppendParentValue("c1"));
            commit(new TouchChild("c1"));
            commit(new IncrementRoot("root"));
            commit(new TouchChild("c1"));
            commit(new AppendParentValue("c1"));
            commit(new IncrementRoot("root"));
            commit(new IncrementRoot("root"));
            commit(new AppendParentValue("c1"));
            assertEquals(324, child().observed());
            assertEquals(child(), replayed("c1", Child.class));
        }

        @Test
        void replayObservesAGrandparentAsEachEventObservedIt() throws Exception {
            commit(new CreateLeaf("leaf", "c1"));
            for (int i = 0; i < 3; i++) {
                commit(new IncrementRoot("root"));
                commit(new TouchChild("c1"));
                commit(new AppendGrandparentValue("leaf"));
            }
            assertEquals(234, leaf().observed());
            assertEquals(leaf(), replayed("leaf", Leaf.class));
        }

        @Test
        void replayReadsAParentThatIsNeededOnceOnlyThroughThatEvent() throws Exception {
            commit(new AppendParentValue("c1"));
            for (int i = 0; i < 3; i++) {
                commit(new IncrementRoot("root"));
                commit(new TouchChild("c1"));
            }
            assertEquals(child(), replayed("c1", Child.class));
            assertEquals(2, reads.valueRequests.get(), "A parent that is needed once must not be read ahead");
        }

        @Test
        void replayDoesNotReadAParentBeyondTheEventsThatNeedItWhenThatFails() throws Exception {
            commit(new AppendParentValue("c1"));
            commit(new AppendParentValue("c1"));
            commit(new FragileRootChange("root"));
            commit(new TouchChild("c1"));
            commit(new TouchChild("c1"));
            Child expected = child();
            emptyOtherInstanceCache();
            FragileRootChange.replayFails = true;
            try {
                assertEquals(expected, otherInstance.apply(fc -> Fluxzero.loadModel("c1", Child.class).get()),
                             "A later parent event that no replayed event needs must not fail the child");
            } finally {
                FragileRootChange.replayFails = false;
            }
        }

        @Test
        void childValuesAreReadTogetherOnceMoreThanOneIsAskedFor() throws Exception {
            for (int i = 2; i <= 8; i++) {
                commit(new CreateChild("c" + i, "root"));
            }
            List<Child> expected = app.apply(fc -> Fluxzero.loadCurrentGraph("root", Root.class)
                    .children(Child.class).stream().map(Graph::get).toList());
            assertEquals(8, expected.size());
            emptyOtherInstanceCache();
            assertEquals(expected, otherInstance.apply(fc -> Fluxzero.loadCurrentGraph("root", Root.class)
                    .children(Child.class).stream().map(Graph::get).toList()));
            assertEquals(4, reads.valueRequests.get(), "1, 2, 4 and then 1 children must be read together");
        }

        @Test
        void oneChildValueIsReadAlone() throws Exception {
            for (int i = 2; i <= 8; i++) {
                commit(new CreateChild("c" + i, "root"));
            }
            emptyOtherInstanceCache();
            List<Graph<Child>> children = otherInstance.apply(
                    fc -> Fluxzero.loadCurrentGraph("root", Root.class).children(Child.class));
            reads.valueRequests.set(0);
            otherInstance.apply(fc -> children.getFirst().get());
            assertEquals(1, reads.valueRequests.get());
            // A value that was read along with another one is not read again.
            otherInstance.apply(fc -> children.get(1).get());
            assertEquals(2, reads.valueRequests.get());
            otherInstance.apply(fc -> children.get(2).get());
            assertEquals(2, reads.valueRequests.get());
        }

        @Test
        void childThatCannotBeReplayedOnlyFailsItsOwnRead() throws Exception {
            commit(new CreateChild("c2", "root"));
            commit(new CreateFragileChild("fragile", "root"));
            commit(new CreateChild("c3", "root"));
            emptyOtherInstanceCache();
            FragileChild.replayFails = true;
            try {
                otherInstance.execute(fc -> {
                    Graph<Root> root = Fluxzero.loadCurrentGraph("root", Root.class);
                    assertEquals(List.of("c1", "c2", "c3"), root.children(Child.class).stream()
                            .map(child -> child.get().childId()).toList());
                    assertThrows(RuntimeException.class,
                                 () -> root.children(FragileChild.class).getFirst().get());
                });
            } finally {
                FragileChild.replayFails = false;
            }
        }

        private void emptyOtherInstanceCache() throws Exception {
            client.awaitTrackersAtHead();
            // Tracking schedules refreshes asynchronously. Join the refreshes of both entries loaded in setUp
            // before clearing them, so an outstanding batch cannot overlap the measured cold replay.
            otherInstance.execute(fc -> {
                Fluxzero.loadModel("root", Root.class).get();
                Fluxzero.loadModel("c1", Child.class).get();
            });
            var cleared = new CompletableFuture<Void>();
            var registration = otherInstance.cache().registerEvictionListener(event -> {
                if (event.getId() == null && event.getReason() == CacheEviction.Reason.manual) {
                    cleared.complete(null);
                }
            });
            try {
                otherInstance.cache().clear();
                cleared.get(5, TimeUnit.SECONDS);
            } finally {
                registration.cancel();
            }
            reads.valueRequests.set(0);
            reads.replayGraphRequests.set(0);
        }

        /** Replays all stored events for the Model in the other instance with an empty cache. */
        private <T> T replayed(String modelId, Class<T> modelType) throws Exception {
            emptyOtherInstanceCache();
            return otherInstance.apply(fc -> Fluxzero.loadModel(modelId, modelType).get());
        }
    }

    private static Integer graphAncestorValue(Fluxzero instance, String modelId, Class<?> modelType) {
        return instance.apply(fc -> Fluxzero.loadCurrentGraph(modelId, modelType).ancestor(Root.class)
                .map(root -> root.get().value()).orElse(null));
    }

    /** Leaves {@code leaf -> c1 -> root} known to both instances, with a root value the leaf has not observed. */
    private void seedLeaf() {
        commit(new CreateLeaf("leaf", "c1"));
        commit(new RefreshLeaf("leaf"));
        commit(new IncrementRoot("root"));
        otherInstance.apply(fc -> Fluxzero.loadModel("leaf", Leaf.class).get());
    }

    private Leaf leaf() {
        return app.apply(fc -> Fluxzero.loadModel("leaf", Leaf.class).get());
    }

    private static void assertNoAncestor(Runnable task) {
        Throwable failure = assertThrows(Throwable.class, task::run);
        assertTrue(hasCause(failure, "No reachable ancestor"), () -> "Unexpected failure: " + failure);
    }

    private static boolean hasCause(Throwable failure, String message) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(message)) {
                return true;
            }
        }
        return false;
    }

    private Child child() {
        return app.apply(fc -> Fluxzero.loadModel("c1", Child.class).get());
    }

    private void commit(Object command) {
        commit(app, command);
    }

    private static void commit(Fluxzero application, Object command) {
        application.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    /** Reads and tracker progress observed at one instance's event store client. */
    private static final class Observations {
        final AtomicInteger currentGraphRequests = new AtomicInteger();
        final AtomicInteger navigationRequests = new AtomicInteger();
        /** Event reads that return a Model value, as opposed to the reads that only pin a state boundary. */
        final AtomicInteger valueRequests = new AtomicInteger();
        /** Every event read, including the ones that only prove that a resident value is current. */
        final AtomicInteger eventRequests = new AtomicInteger();
        /** Relationship reads at the read boundary of a stored event that is being replayed. */
        final AtomicInteger replayGraphRequests = new AtomicInteger();
        long trackingPosition = -1L;
    }

    private static final class CountingClient extends LocalClient {
        final Observations primary = new Observations();
        final Observations peer = new Observations();
        /** Answers as a store that does not know relationship periods: with the relationships at the boundary. */
        volatile boolean ignoreRelationshipPeriods;
        /** Whether events keep the outcome of their applies, unlike those of an older SDK or Runtime. */
        volatile boolean outcomes = true;
        final AtomicInteger commits = new AtomicInteger();
        /** Runs once, after the next commit was prepared and before it reaches the store. */
        final AtomicReference<Runnable> beforeNextCommit = new AtomicReference<>();
        private final Object trackingMonitor = new Object();
        private EventStoreClient storage;

        CountingClient() {
            super(null);
        }

        @Override
        protected EventStoreClient createEventStoreClient() {
            storage = super.createEventStoreClient();
            return observedStore(primary);
        }

        // A refresh can delegate its reads to a batcher. Attribute calls at the client boundary, before
        // either instance reaches the shared store, regardless of the thread that executes a read.
        private final class Peer implements Client {
            @Delegate(excludes = Namespaced.class)
            private final Client delegate = CountingClient.this;
            private final EventStoreClient events = observedStore(peer);

            @Override
            public Client forNamespace(String namespace) {
                Client target = delegate.forNamespace(namespace);
                return target == delegate ? this : target;
            }

            @Override
            public EventStoreClient getEventStoreClient() {
                return events;
            }
        }

        private EventStoreClient observedStore(Observations observations) {
            return (EventStoreClient) Proxy.newProxyInstance(
                    EventStoreClient.class.getClassLoader(), new Class<?>[]{EventStoreClient.class},
                    (proxy, method, arguments) -> {
                        // The cache tracker refreshes changed entries on its own thread, at any moment. Those
                        // reads belong to no reconstruction that a test measures.
                        boolean refresh = Thread.currentThread().getName().startsWith("fluxzero-model-cache-refresh");
                        if (method.getName().equals("getModelGraph")
                            && ((GetModelGraph) arguments[0]).getMaxDepth() < 0) {
                            // Only Graph navigation traverses without a depth limit, at its pinned boundary.
                            if (!refresh) {
                                observations.navigationRequests.incrementAndGet();
                            }
                        } else if (method.getName().equals("getModelGraph")
                            && !((GetModelGraph) arguments[0]).getBoundary().historical()) {
                            // Replaying a stored event resolves its ancestors at that event's own boundary.
                            observations.currentGraphRequests.incrementAndGet();
                        } else if (method.getName().equals("getModelGraph")) {
                            if (!refresh) {
                                observations.replayGraphRequests.incrementAndGet();
                            }
                            if (ignoreRelationshipPeriods) {
                                arguments[0] = ((GetModelGraph) arguments[0]).withSinceStateIndex(null);
                            }
                        }
                        if (method.getName().equals("getModelEvents")) {
                            observations.eventRequests.incrementAndGet();
                            if (!refresh && ((GetModelEvents) arguments[0]).getRequests().stream()
                                    .anyMatch(request -> request.getMaxSize() != 0)) {
                                observations.valueRequests.incrementAndGet();
                            }
                        } else if (method.getName().equals("trackModelUpdates")
                                   && ((TrackModelUpdates) arguments[0]).getMaxWaitMillis() > 0) {
                            synchronized (trackingMonitor) {
                                observations.trackingPosition = ((TrackModelUpdates) arguments[0]).getLastStateIndex();
                                trackingMonitor.notifyAll();
                            }
                        }
                        if (method.getName().equals("commitModels")) {
                            commits.incrementAndGet();
                            if (!outcomes) { arguments[0] = ((CommitModels) arguments[0]).withoutOutcomes(); }
                            Runnable intervening = beforeNextCommit.getAndSet(null);
                            if (intervening != null) {
                                intervening.run();
                            }
                        }
                        try {
                            return method.invoke(storage, arguments);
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
            synchronized (trackingMonitor) {
                while (primary.trackingPosition < boundary || peer.trackingPosition < boundary) {
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    assertTrue(remaining > 0, "The Model cache trackers did not reach state boundary " + boundary);
                    trackingMonitor.wait(remaining);
                }
            }
        }
    }

    @Model(searchable = false, name = "AncestorEdgeRoot")
    record Root(@EntityId String rootId, int value) {}

    @Model(searchable = false, name = "AncestorEdgeChild")
    record Child(@EntityId String childId,
                 @Parent(value = Root.class, pathInParent = "children", deleteOnParentDeletion = false) String rootId,
                 int observed) {}

    record CreateRoot(String rootId) {
        @Apply Root apply() { return new Root(rootId, 1); }
    }

    record IncrementRoot(String rootId) {
        @Apply Root apply(Root root) { return new Root(rootId, root.value() + 1); }
    }

    record NegateRoot(String rootId) {
        @Apply Root apply(Root root) { return new Root(rootId, -root.value()); }
    }

    record DeleteRoot(String rootId) {
        @Apply Root apply(Root root) { return null; }
    }

    record CreateChild(String childId, String rootId) {
        @Apply Child apply() { return new Child(childId, rootId, 0); }
    }

    record MoveChild(String childId, String rootId) {
        @Apply Child apply(Child child) { return new Child(childId, rootId, child.observed()); }
    }

    @Model(searchable = false, name = "AncestorEdgeLeaf")
    record Leaf(@EntityId String leafId,
                @Parent(value = Child.class, pathInParent = "leaves", deleteOnParentDeletion = false) String childId,
                int observed) {}

    record CreateLeaf(String leafId, String childId) {
        @Apply Leaf apply() { return new Leaf(leafId, childId, 0); }
    }

    record RefreshLeaf(String leafId) {
        @Apply Leaf apply(Leaf leaf, Root root) { return new Leaf(leafId, leaf.childId(), root.value()); }
    }

    record TouchChild(String childId) {
        @Apply Child apply(Child child) { return new Child(childId, child.rootId(), child.observed() + 1); }
    }

    record DeleteChild(String childId) {
        @Apply Child apply(Child child) { return null; }
    }

    record RefreshChild(String childId) {
        @Apply Child apply(Child child, Root root) { return new Child(childId, child.rootId(), root.value()); }
    }

    @Model(searchable = false, name = "AncestorEdgeFragileChild")
    record FragileChild(@EntityId String childId,
                        @Parent(value = Root.class, pathInParent = "children", deleteOnParentDeletion = false)
                        String rootId) {
        static volatile boolean replayFails;
    }

    record CreateFragileChild(String childId, String rootId) {
        @Apply FragileChild apply() {
            if (FragileChild.replayFails) {
                throw new IllegalStateException("This child cannot be replayed");
            }
            return new FragileChild(childId, rootId);
        }
    }

    record FragileRootChange(String rootId) {
        static volatile boolean replayFails;

        @Apply Root apply(Root root) {
            if (replayFails) {
                throw new IllegalStateException("This parent event cannot be replayed");
            }
            return new Root(rootId, root.value() + 1);
        }
    }

    record AppendParentValue(String childId) {
        @Apply Child apply(Child child, Root root) {
            return new Child(childId, child.rootId(), child.observed() * 10 + root.value());
        }
    }

    record AppendGrandparentValue(String leafId) {
        @Apply Leaf apply(Leaf leaf, Root root) {
            return new Leaf(leafId, leaf.childId(), leaf.observed() * 10 + root.value());
        }
    }

    record GraphRefresh(String childId) {
        @Apply Child apply(Graph<Child> graph) {
            return new Child(childId, graph.get().rootId(), graph.ancestor(Root.class).orElseThrow().get().value());
        }
    }

    record GraphGuard(String childId) {
        @AssertLegal void check(Graph<Child> graph) {
            if (graph.ancestor(Root.class).orElseThrow().get().value() < 0) {
                throw new IllegalStateException("negative");
            }
        }
    }

    record GuardedRefresh(String childId) {
        @AssertLegal void check(Child child, Root root) {
            if (root.value() < 0) {
                throw new IllegalStateException("negative");
            }
        }
    }
}
