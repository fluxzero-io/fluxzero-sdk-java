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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins which ancestor an indirect Model parameter receives: the one selected by the stored relationship, across
 * consecutive commands on the same child while the child, its parent or the relationship itself changes.
 */
class ModelAncestorEdgeTest {
    private Fluxzero app;

    @BeforeEach
    void setUp() {
        app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableTrackingMetrics()
                .build(LocalClient.newInstance());
        commit(new CreateRoot("root"));
        commit(new CreateRoot("other"));
        commit(new CreateChild("c1", "root"));
    }

    @AfterEach
    void tearDown() {
        app.close();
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
        app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    @Model(searchable = false, name = "AncestorEdgeRoot")
    record Root(@EntityId String rootId, int value) {}

    @Model(searchable = false, name = "AncestorEdgeChild")
    record Child(@EntityId String childId, @Parent(value = Root.class, pathInParent = "children") String rootId,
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

    record RefreshChild(String childId) {
        @Apply Child apply(Child child, Root root) { return new Child(childId, child.rootId(), root.value()); }
    }

    record GuardedRefresh(String childId) {
        @AssertLegal void check(Child child, Root root) {
            if (root.value() < 0) {
                throw new IllegalStateException("negative");
            }
        }
    }
}
