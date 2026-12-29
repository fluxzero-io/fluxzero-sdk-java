/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An update or call that cannot be right is refused with an error that tells why, and changes nothing. */
class ModelRefusalTest {
    private static final Map<String, Object> UPDATES = new LinkedHashMap<>();
    private static final Map<String, Consumer<Graph<Box>>> CALLS = new LinkedHashMap<>();
    private static final Map<String, String> MESSAGES = new LinkedHashMap<>();

    static {
        update("deletes one of two Models of a type", new DeleteOneOfTwo("a", "b"), "delete target is ambiguous");
        update("adds null", new AddNull("new"), "emitted a null element");
        update("has two interceptors", new TwoInterceptors("new"), "Multiple payload @InterceptApply methods");
        update("keeps replacing itself", new Ping("new"), "@InterceptApply");
        update("nests validators too deeply", new Nested("new", 300), "256");
        update("moves a Model out of the scope of its parent", new MoveDoor("front", "a", "b"), "Door");
        update("takes one alias twice", new All(List.of(new PutTag("t1", "same"), new PutTag("t2", "same"))), "same");
        update("has no parents", new PutInMany("new", List.of()), "A box is required.");
        update("has null as parents", new PutInMany("new", null), "A box is required.");
        update("has a missing parent", new PutInMany("new", List.of("a", "none")), "The box does not exist.");
        update("has a null parent", new PutInMany("new", Arrays.asList("a", null)), "non-null");
        update("reads a document of which the history has a gap", new CountNotes("new", "note"), "stored history is incomplete");

        call("an absolute path", box -> box.selectPaths("/x"), "Graph paths must be");
        call("an empty path", box -> box.selectPaths(""), "Graph paths must be");
        call("ambiguous context", box -> box.withContext("x", 5).context(Object.class), "multiple values");
        call("a staged replacement", box -> box.stageChanges().compareAndSet(new Box("a", 9)), "");
        call("a deletion without a plan", box -> Fluxzero.get().modelRepository()
                .deleteModel("a", ModelDeletionCascade.DESCENDANTS).join(), "confirmed plan");
    }

    private static void update(String name, Object update, String message) {
        UPDATES.put(name, update);
        MESSAGES.put(name, message);
    }

    private static void call(String name, Consumer<Graph<Box>> call, String message) {
        CALLS.put(name, call);
        MESSAGES.put(name, message);
    }

    static Stream<Arguments> updates() {
        return Stream.of(false, true).flatMap(async -> UPDATES.keySet().stream().map(name -> Arguments.of(name, async)));
    }

    static Stream<String> calls() { return CALLS.keySet().stream(); }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("updates")
    void aWrongUpdateIsRefused(String name, boolean async) {
        fixture(async).whenCommand(new Change(UPDATES.get(name)))
                .<Throwable>expectExceptionalResult(error -> explains(error, MESSAGES.get(name)))
                .expectNoEvents()
                .expectThat(fc -> {
                    assertUnchanged();
                    fc.cache().clear();
                    assertUnchanged();
                });
    }

    @ParameterizedTest
    @MethodSource("calls")
    void aWrongCallIsRefused(String name) {
        fixture(false).whenExecuting(fc -> CALLS.get(name).accept(Fluxzero.loadModel("a", Box.class)))
                .<Throwable>expectExceptionalResult(error -> explains(error, MESSAGES.get(name)))
                .expectThat(fc -> assertUnchanged());
    }

    @Test
    void twoModelsCannotHaveOneName() {
        TestFixture.create().whenCommand(new PutNamesakes("one", "two"))
                .<Throwable>expectExceptionalResult(error -> explains(error, "is used by both"))
                .expectNoEvents();
    }

    @Test
    void anUnknownCommitPolicyIsRefused() {
        TestFixture.create().withProperty(ModelCommitPolicy.PROPERTY, "sometimes").whenCommand(new PutBox("a"))
                .<Throwable>expectExceptionalResult(error -> explains(error, ModelCommitPolicy.PROPERTY));
    }

    private static TestFixture fixture(boolean async) {
        return (async ? TestFixture.createAsync(new ChangeHandler()) : TestFixture.create(new ChangeHandler()))
                .givenCommands(new Change(new PutBox("a")), new Change(new PutBox("b")),
                               new Change(new PutDoor("front", "a")), new Change(new PutBox("removed")),
                               new Change(new PutNote("note", "removed")), new Change(new CountNotes("count", "note")),
                               new Change(new DeleteBox("removed")));
    }

    private static void assertUnchanged() {
        assertEquals(1, Fluxzero.loadModel("a", Box.class).get().number());
        assertEquals(1, Fluxzero.loadModel("b", Box.class).get().number());
        assertEquals(1, Fluxzero.loadModel("a", Box.class).children(Door.class).size());
        assertEquals(0, Fluxzero.loadModel("b", Box.class).children(Door.class).size());
        assertTrue(Fluxzero.loadModel("new", Box.class).isEmpty());
        assertTrue(Fluxzero.loadModel("new", InMany.class).isEmpty());
        assertTrue(Fluxzero.loadModel("t1", Tag.class).isEmpty());
        assertTrue(Fluxzero.loadModel("t2", Tag.class).isEmpty());
    }

    private static boolean explains(Throwable error, String message) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (String.valueOf(e.getMessage()).contains(message)) { return true; }
        }
        return false;
    }

    record Change(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) Object update) {}

    static class ChangeHandler {
        @HandleCommand
        void handle(Change change) { Fluxzero.assertAndApply(change.update()); }
    }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) {
        @InterceptApply List<Object> all() { return updates; }
    }

    @Model record Box(@EntityId String boxId, int number) {}
    record PutBox(String boxId) { @Apply Box apply() { return new Box(boxId, 1); } }

    record DeleteBox(String boxId) { @Apply Box apply(Box box) { return null; } }

    /** Is deleted along with its box, and no event of its own tells that. */
    @Model(persistence = ModelPersistence.DOCUMENT) record Note(@EntityId String noteId, @Parent(Box.class) String boxId) {}
    record PutNote(String noteId, String boxId) { @Apply Note apply() { return new Note(noteId, boxId); } }
    record CountNotes(String boxId, String noteId) {
        @Apply Box apply(@Nullable Note note) { return new Box(boxId, note == null ? 0 : 1); }
    }

    record DeleteOneOfTwo(String first, String second) {
        @Apply Box apply(@Association("first") Box first, @Association("second") Box second) { return null; }
    }

    record AddNull(String boxId) {
        @InterceptApply List<Object> intercept() { return Arrays.asList(new PutBox(boxId), null); }
    }

    record TwoInterceptors(String boxId) {
        @InterceptApply Object first() { return this; }
        @InterceptApply Object second(@Nullable Box box) { return this; }
        @Apply Box apply() { return new Box(boxId, 1); }
    }

    record Ping(String boxId) { @InterceptApply Object intercept() { return new Pong(boxId); } }
    record Pong(String boxId) { @InterceptApply Object intercept() { return new Ping(boxId); } }

    record Nested(String boxId, int depth) {
        @AssertLegal Object check() { return depth == 0 ? null : new Nested(boxId, depth - 1); }
        @Apply Box apply() { return new Box(boxId, 1); }
    }

    @Model(name = "Shared") record Original(@EntityId String originalId) {}
    record PutOriginal(String originalId) { @Apply Original apply() { return new Original(originalId); } }
    @Model(name = "Shared") record Namesake(@EntityId String namesakeId) {}
    record PutNamesake(String namesakeId) { @Apply Namesake apply() { return new Namesake(namesakeId); } }
    record PutNamesakes(String first, String second) {
        @InterceptApply List<Object> both() { return List.of(new PutOriginal(first), new PutNamesake(second)); }
    }

    @Model record Door(@EntityId(parentScoped = true) String key, @Parent(Box.class) String boxId) {}
    record PutDoor(String key, String boxId) { @Apply Door apply() { return new Door(key, boxId); } }
    record MoveDoor(String key, String boxId, String to) { @Apply Door apply(Door door) { return new Door(key, to); } }

    @Model record Tag(@EntityId String tagId, @Alias String code) {}
    record PutTag(String tagId, String code) { @Apply Tag apply() { return new Tag(tagId, code); } }

    @Model record InMany(@EntityId String itemId, @Parent(value = Box.class, required = true) List<String> boxIds) {}
    record PutInMany(String itemId, List<String> boxIds) { @Apply InMany apply() { return new InMany(itemId, boxIds); } }
}
