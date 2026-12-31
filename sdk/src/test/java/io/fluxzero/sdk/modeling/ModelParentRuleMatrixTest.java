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
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rules that {@link Parent} can declare: a parent that is required, a maximum number of children and a parent that
 * cannot be deleted while it has children. The rules look at the result of a whole commit, however that is made.
 * <p>
 * To cover another change, rule or route, add it to the enum: all combinations with it are then made.
 */
class ModelParentRuleMatrixTest {

    enum Stored { EVENTS, DOCUMENTS }

    /** The rule of the child, and what refuses it. */
    enum Rule {
        REQUIRED, REQUIRED_NOT_OWNED, AT_MOST_ONE, PREVENTS_DELETION;

        /** Returns why the change from one state to another is refused, or "accepted". Computed without Fluxzero. */
        String check(Map<String, String> before, Map<String, String> after, String id) {
            for (Map.Entry<String, String> entry : after.entrySet()) {
                String parent = entry.getValue();
                // Only a child that is new, or that has another parent than before, is checked. So is a parent that is deleted.
                boolean changed = !before.containsKey(entry.getKey()) || !before.get(entry.getKey()).equals(parent);
                if (entry.getKey().startsWith(id + "-box")) { continue; }
                boolean lost = before.containsKey(parent) && !after.containsKey(parent);
                String refused = switch (this) {
                    case REQUIRED, REQUIRED_NOT_OWNED -> changed && parent.equals("none") ? ModelErrors.parentRequired(Box.class).getMessage()
                            : lost && !changed ? "blocked" : changed && !after.containsKey(parent) ? ModelErrors.parentNotFound(Box.class).getMessage() : null;
                    case AT_MOST_ONE -> changed && !parent.equals("none") && children(parent, after) > 1 && children(parent, after) > children(parent, before)
                            ? "max" : null;
                    case PREVENTS_DELETION -> lost && !changed ? "blocked" : null;
                };
                if (refused != null) { return refused; }
            }
            return "accepted";
        }

        /** A child is deleted with its parent, unless its parent does not own it. */
        void deleteWithParents(Map<String, String> before, Map<String, String> after) {
            if (this == REQUIRED || this == AT_MOST_ONE) {
                after.entrySet().removeIf(child -> before.containsKey(child.getValue()) && !after.containsKey(child.getValue())
                                                   && child.getValue().equals(before.get(child.getKey())));
            }
        }

        private static long children(String parent, Map<String, String> state) {
            return state.values().stream().filter(parent::equals).count();
        }
    }

    /** First the commits that prepare it, and then the one that is checked. */
    enum Change {
        CREATE_WITH_PARENT("box1", "item1:box1"),
        CREATE_WITHOUT_PARENT("box1", "item1:none"),
        CREATE_WITH_UNKNOWN_PARENT("box1", "item1:unknown"),
        CREATE_TOGETHER("box2", "box1 item1:box1"),
        CREATE_CHILD_FIRST("box2", "item1:box1 box1"),
        CREATE_SECOND_CHILD("box1|item1:box1", "item2:box1"),
        CREATE_TWO_CHILDREN("box1", "item1:box1 item2:box1"),
        REPLACE_CHILD("box1|item1:box1", "-item1 item2:box1"),
        ADD_BEFORE_REMOVING("box1|item1:box1", "item2:box1 -item1"),
        MOVE_TO_EMPTY_PARENT("box1|box2|item1:box1", "item1:box2"),
        MOVE_TO_PARENT_WITH_CHILD("box1|box2|item1:box1|item2:box2", "item1:box2"),
        SWAP("box1|box2|item1:box1|item2:box2", "item1:box2 item2:box1"),
        REMOVE_PARENT("box1|item1:box1", "item1:none"),
        CHANGE_CHILD("box1|item1:box1", "item1:box1"),
        DELETE_CHILD("box1|item1:box1", "-item1"),
        DELETE_PARENT_WITHOUT_CHILD("box1", "-box1"),
        DELETE_PARENT("box1|item1:box1", "-box1"),
        DELETE_PARENT_AND_CHILD("box1|item1:box1", "-box1 -item1"),
        DELETE_CHILD_AND_PARENT("box1|item1:box1", "-item1 -box1"),
        DELETE_PARENT_AND_MOVE_CHILD("box1|box2|item1:box1", "-box1 item1:box2"),
        MOVE_CHILD_AND_DELETE_PARENT("box1|box2|item1:box1", "item1:box2 -box1"),
        DELETE_AND_CREATE_PARENT("box1|item1:box1", "-box1 box1");

        final List<String> before;
        final String checked;

        Change(String before, String checked) {
            this.before = List.of(before.split("\\|"));
            this.checked = checked;
        }
    }

    enum Route {
        BY_UPDATES, THROUGH_GRAPHS, STAGED;

        void apply(Stored stored, Rule rule, String id, String changes) {
            List<Step> steps = Stream.of(changes.split(" ")).map(change -> Step.parse(id, change)).toList();
            switch (this) {
                case BY_UPDATES -> Fluxzero.assertAndApply(new All(steps.stream().map(step -> step.update(stored, rule)).toList()));
                case THROUGH_GRAPHS -> Fluxzero.assertAndApply(new AllThroughGraphs(stored, rule, steps));
                case STAGED -> {
                    Graph<?> graph = Fluxzero.loadModel(id + "-staged", Box.class).stageChanges();
                    graph.assertAndApply(new All(steps.stream().map(step -> step.update(stored, rule)).toList())).commit();
                }
            }
        }
    }

    record Step(String modelId, String parentId, boolean delete) {
        static Step parse(String id, String text) {
            boolean delete = text.startsWith("-");
            String[] parts = (delete ? text.substring(1) : text).split(":");
            return new Step(id + "-" + parts[0], parts.length == 1 ? "" : parts[1].equals("none") ? "none" : id + "-" + parts[1], delete);
        }

        boolean isBox() { return modelId.contains("-box"); }

        String parent() { return parentId.equals("none") ? null : parentId; }

        Object update(Stored stored, Rule rule) {
            return isBox() ? delete ? new DeleteBox(modelId) : new PutBox(modelId) : UPDATES.get(stored + "-" + rule + (delete ? "-delete" : "")).apply(this);
        }

        Class<?> type(Stored stored, Rule rule) { return isBox() ? Box.class : TYPES.get(stored + "-" + rule); }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Stored.values()).flatMap(stored -> Stream.of(false, true).map(async -> Arguments.of(stored, async)));
    }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void everyRouteFollowsTheRules(Stored stored, boolean async) {
        List<String> differences = new ArrayList<>();
        Object[] types = Stream.concat(Stream.of(Box.class), TYPES.values().stream()).toArray();
        (async ? TestFixture.createAsync(types) : TestFixture.create(types)).whenExecuting(fc -> {
            Map<String, Boolean> exists = new TreeMap<>();
            Map<String, Class<?>> models = new TreeMap<>();
            for (Rule rule : Rule.values()) {
                for (Route route : Route.values()) {
                    for (Change change : Change.values()) {
                        String id = rule + "-" + route + "-" + change;
                        Map<String, String> state = Map.of();
                        List<String> commits = Stream.concat(change.before.stream(), Stream.of(change.checked)).toList();
                        for (String commit : commits) {
                            Map<String, String> next = new TreeMap<>(state);
                            for (String text : commit.split(" ")) {
                                Step step = Step.parse(id, text);
                                models.put(step.modelId(), step.type(stored, rule));
                                if (step.delete()) { next.remove(step.modelId()); } else { next.put(step.modelId(), step.parentId()); }
                            }
                            rule.deleteWithParents(state, next);
                            String wanted = rule.check(state, next, id);
                            if (wanted.equals("max")) { wanted = ModelErrors.maxChildrenExceeded(Box.class, TYPES.get(stored + "-" + rule)).getMessage(); }
                            if (wanted.equals("blocked")) { wanted = ModelErrors.parentDeletionBlocked(Box.class, TYPES.get(stored + "-" + rule)).getMessage(); }
                            String actual = attempt(() -> (commit.equals(change.checked) ? route : Route.BY_UPDATES).apply(stored, rule, id, commit));
                            if (!wanted.equals(actual)) { differences.add(id + " " + commit + ": expected " + wanted + " but was " + actual); }
                            if (wanted.equals("accepted")) { state = next; }
                        }
                        Map<String, String> last = state;
                        models.keySet().stream().filter(model -> model.startsWith(id + "-")).forEach(model -> exists.put(model, last.containsKey(model)));
                    }
                }
            }
            compare("cached", exists, models, differences);
            fc.cache().clear();
            compare("rebuilt", exists, models, differences);
        }).expectNoErrors();
        assertEquals("", String.join("\n", differences));
    }

    /**
     * A newer version of an application allows fewer children than there are. Its classes have the same stored names, as
     * it adds the prefix to them.
     */
    @Test
    void aParentWithTooManyChildrenMayHaveFewerButNotMore() {
        LocalClient storage = LocalClient.newInstance(null);
        try (Fluxzero older = application(storage, "")) {
            older.execute(fc -> List.of(new PutOldRow("a"), new PutOldRow("b"), new PutOldSeat("s1", "a"),
                                        new PutOldSeat("s2", "a"), new PutOldSeat("s3", "a")).forEach(Fluxzero::assertAndApply));
        }
        try (Fluxzero newer = application(storage, "new-")) {
            newer.execute(fc -> {
                assertEquals("accepted", attempt(() -> Fluxzero.assertAndApply(new PutSeat("s1", "a"))));
                String refusal = attempt(() -> Fluxzero.assertAndApply(new PutSeat("s4", "a")));
                assertTrue(refusal.startsWith("Cannot add another seat to this "), refusal);
                assertEquals("accepted", attempt(() -> Fluxzero.assertAndApply(new PutSeat("s1", "b"))));
                assertEquals("accepted", attempt(() -> Fluxzero.assertAndApply(new PutSeat("s2", null))));
                assertEquals(1, Fluxzero.loadModel("a", Row.class).children(Seat.class).size());
            });
        }
    }

    private static Fluxzero application(LocalClient storage, String modelNamePrefix) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(properties -> new SimplePropertySource(
                        Map.of("fluxzero.model.namePrefix", modelNamePrefix)).andThen(properties)).build(storage);
    }

    @Model(name = "new-row") record OldRow(@EntityId String rowId) {}
    @Model(name = "new-seat") record OldSeat(@EntityId String seatId, @Parent(OldRow.class) String rowId) {}
    record PutOldRow(String rowId) { @Apply OldRow apply() { return new OldRow(rowId); } }
    record PutOldSeat(String seatId, String rowId) {
        @Apply OldSeat apply() { return new OldSeat(seatId, rowId); }
    }
    @Model(name = "row") record Row(@EntityId String rowId) {
        @Apply static Row apply(PutOldRow update) { return new Row(update.rowId()); }
    }
    @Model(name = "seat") record Seat(@EntityId String seatId, @Parent(value = Row.class, maxChildren = 1) String rowId) {
        @Apply static Seat apply(PutOldSeat update, @Nullable Seat seat) { return new Seat(update.seatId(), update.rowId()); }
    }
    record PutSeat(String seatId, String rowId) { @Apply Seat apply(@Nullable Seat seat) { return new Seat(seatId, rowId); } }

    private static void compare(String moment, Map<String, Boolean> exists, Map<String, Class<?>> models, List<String> differences) {
        exists.forEach((id, wanted) -> {
            boolean actual = Fluxzero.loadModel(id, models.get(id)).isPresent();
            if (wanted != actual) { differences.add(id + " " + moment + ": expected " + wanted + " but was " + actual); }
        });
    }

    private static String attempt(Runnable action) {
        try {
            action.run();
            return "accepted";
        } catch (IllegalCommandException e) {
            return e.getMessage();
        } catch (Throwable e) {
            return e.toString();
        }
    }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    record AllThroughGraphs(Stored stored, Rule rule, List<Step> steps) {
        @InterceptApply List<Graph<?>> all() { return steps.stream().<Graph<?>>map(step -> change(step, step.type(stored, rule))).toList(); }

        @SuppressWarnings("unchecked")
        private <T> Graph<T> change(Step step, Class<T> type) {
            Graph<T> graph = Fluxzero.loadModel(step.modelId(), type);
            return step.delete() ? graph.delete() : graph.update(old -> (T) (step.isBox() ? new Box(step.modelId())
                    : MODELS.get(stored + "-" + rule).apply(step.modelId(), step.parent())));
        }
    }

    @Model record Box(@EntityId String boxId) {}
    record PutBox(String boxId) { @Apply Box apply(@Nullable Box box) { return new Box(boxId); } }
    record DeleteBox(String boxId) { @Apply Box apply(Box box) { return null; } }

    static final Map<String, Class<?>> TYPES = new TreeMap<>();
    static final Map<String, Function<Step, Object>> UPDATES = new TreeMap<>();
    static final Map<String, BiFunction<String, String, Object>> MODELS = new TreeMap<>();

    static {
        TYPES.put("EVENTS-REQUIRED", Required.class);
        MODELS.put("EVENTS-REQUIRED", Required::new);
        UPDATES.put("EVENTS-REQUIRED", step -> new PutRequired(step.modelId(), step.parent()));
        UPDATES.put("EVENTS-REQUIRED-delete", step -> new DeleteRequired(step.modelId()));
        TYPES.put("EVENTS-REQUIRED_NOT_OWNED", Kept.class);
        MODELS.put("EVENTS-REQUIRED_NOT_OWNED", Kept::new);
        UPDATES.put("EVENTS-REQUIRED_NOT_OWNED", step -> new PutKept(step.modelId(), step.parent()));
        UPDATES.put("EVENTS-REQUIRED_NOT_OWNED-delete", step -> new DeleteKept(step.modelId()));
        TYPES.put("EVENTS-AT_MOST_ONE", Single.class);
        MODELS.put("EVENTS-AT_MOST_ONE", Single::new);
        UPDATES.put("EVENTS-AT_MOST_ONE", step -> new PutSingle(step.modelId(), step.parent()));
        UPDATES.put("EVENTS-AT_MOST_ONE-delete", step -> new DeleteSingle(step.modelId()));
        TYPES.put("EVENTS-PREVENTS_DELETION", Blocking.class);
        MODELS.put("EVENTS-PREVENTS_DELETION", Blocking::new);
        UPDATES.put("EVENTS-PREVENTS_DELETION", step -> new PutBlocking(step.modelId(), step.parent()));
        UPDATES.put("EVENTS-PREVENTS_DELETION-delete", step -> new DeleteBlocking(step.modelId()));
        TYPES.put("DOCUMENTS-REQUIRED", RequiredDocument.class);
        MODELS.put("DOCUMENTS-REQUIRED", RequiredDocument::new);
        UPDATES.put("DOCUMENTS-REQUIRED", step -> new PutRequiredDocument(step.modelId(), step.parent()));
        UPDATES.put("DOCUMENTS-REQUIRED-delete", step -> new DeleteRequiredDocument(step.modelId()));
        TYPES.put("DOCUMENTS-REQUIRED_NOT_OWNED", KeptDocument.class);
        MODELS.put("DOCUMENTS-REQUIRED_NOT_OWNED", KeptDocument::new);
        UPDATES.put("DOCUMENTS-REQUIRED_NOT_OWNED", step -> new PutKeptDocument(step.modelId(), step.parent()));
        UPDATES.put("DOCUMENTS-REQUIRED_NOT_OWNED-delete", step -> new DeleteKeptDocument(step.modelId()));
        TYPES.put("DOCUMENTS-AT_MOST_ONE", SingleDocument.class);
        MODELS.put("DOCUMENTS-AT_MOST_ONE", SingleDocument::new);
        UPDATES.put("DOCUMENTS-AT_MOST_ONE", step -> new PutSingleDocument(step.modelId(), step.parent()));
        UPDATES.put("DOCUMENTS-AT_MOST_ONE-delete", step -> new DeleteSingleDocument(step.modelId()));
        TYPES.put("DOCUMENTS-PREVENTS_DELETION", BlockingDocument.class);
        MODELS.put("DOCUMENTS-PREVENTS_DELETION", BlockingDocument::new);
        UPDATES.put("DOCUMENTS-PREVENTS_DELETION", step -> new PutBlockingDocument(step.modelId(), step.parent()));
        UPDATES.put("DOCUMENTS-PREVENTS_DELETION-delete", step -> new DeleteBlockingDocument(step.modelId()));
    }

    @Model record Required(@EntityId String itemId, @Parent(value = Box.class, required = true) String boxId) {}
    record PutRequired(String itemId, String boxId) { @Apply Required apply(@Nullable Required item) { return new Required(itemId, boxId); } }
    record DeleteRequired(String itemId) { @Apply Required apply(Required item) { return null; } }

    @Model record Single(@EntityId String itemId, @Parent(value = Box.class, maxChildren = 1) String boxId) {}
    record PutSingle(String itemId, String boxId) { @Apply Single apply(@Nullable Single item) { return new Single(itemId, boxId); } }
    record DeleteSingle(String itemId) { @Apply Single apply(Single item) { return null; } }

    @Model record Blocking(@EntityId String itemId, @Parent(value = Box.class, preventParentDeletion = true) String boxId) {}
    record PutBlocking(String itemId, String boxId) { @Apply Blocking apply(@Nullable Blocking item) { return new Blocking(itemId, boxId); } }
    record DeleteBlocking(String itemId) { @Apply Blocking apply(Blocking item) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record RequiredDocument(@EntityId String itemId, @Parent(value = Box.class, required = true) String boxId) {}
    record PutRequiredDocument(String itemId, String boxId) { @Apply RequiredDocument apply(@Nullable RequiredDocument item) { return new RequiredDocument(itemId, boxId); } }
    record DeleteRequiredDocument(String itemId) { @Apply RequiredDocument apply(RequiredDocument item) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record SingleDocument(@EntityId String itemId, @Parent(value = Box.class, maxChildren = 1) String boxId) {}
    record PutSingleDocument(String itemId, String boxId) { @Apply SingleDocument apply(@Nullable SingleDocument item) { return new SingleDocument(itemId, boxId); } }
    record DeleteSingleDocument(String itemId) { @Apply SingleDocument apply(SingleDocument item) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record BlockingDocument(@EntityId String itemId, @Parent(value = Box.class, preventParentDeletion = true) String boxId) {}
    record PutBlockingDocument(String itemId, String boxId) { @Apply BlockingDocument apply(@Nullable BlockingDocument item) { return new BlockingDocument(itemId, boxId); } }
    record DeleteBlockingDocument(String itemId) { @Apply BlockingDocument apply(BlockingDocument item) { return null; } }

    @Model record Kept(@EntityId String itemId, @Parent(value = Box.class, required = true, deleteOnParentDeletion = false) String boxId) {}
    record PutKept(String itemId, String boxId) { @Apply Kept apply(@Nullable Kept item) { return new Kept(itemId, boxId); } }
    record DeleteKept(String itemId) { @Apply Kept apply(Kept item) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record KeptDocument(@EntityId String itemId, @Parent(value = Box.class, required = true, deleteOnParentDeletion = false) String boxId) {}
    record PutKeptDocument(String itemId, String boxId) { @Apply KeptDocument apply(@Nullable KeptDocument item) { return new KeptDocument(itemId, boxId); } }
    record DeleteKeptDocument(String itemId) { @Apply KeptDocument apply(KeptDocument item) { return null; } }
}
