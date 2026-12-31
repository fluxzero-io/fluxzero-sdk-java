/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A rule sees all Models as they are before its update, or with {@code afterHandler} as they will be stored. It does not
 * matter where the rule is declared, how the change is made, or how the rule reaches a Model.
 * <p>
 * Every Model here has both rules, and each of them looks at all Models: by ID, by alias, as parent and as child. To
 * cover another change or way to make it, add it to the enum.
 */
class ModelRuleViewMatrixTest {

    enum Stored { EVENTS, DOCUMENTS }

    /** The commits, one after another. */
    enum Change {
        CREATE_TOPS(put("top-a", 1), put("top-b", 1)),
        CREATE_MIDDLES(put("middle-m", 1, "top-a"), put("middle-n", 1, "top-b")),
        CREATE_LEAF_WITH_TWO_PARENTS(put("leaf-x", 1, "middle-m", "middle-n")),
        CREATE_LEAF(put("leaf-y", 1, "middle-m")),
        CHANGE_TOP(put("top-a", 2)),
        CHANGE_MIDDLE(put("middle-m", 2, "top-a")),
        CHANGE_LEAF(put("leaf-x", 2, "middle-m", "middle-n")),
        MOVE_MIDDLE_WITH_ITS_LEAVES(put("middle-m", 2, "top-b")),
        MOVE_BACK_AND_CHANGE(put("middle-m", 3, "top-a")),
        MOVE_LEAF(put("leaf-y", 2, "middle-n")),
        CREATE_AND_CHANGE(put("leaf-z", 1, "middle-m"), put("leaf-z", 2, "middle-m")),
        CREATE_A_TREE(put("top-c", 1), put("middle-o", 1, "top-c"), put("leaf-w", 1, "middle-o")),
        CHANGE_LEAF_AND_ITS_OTHER_PARENT(put("middle-n", 4, "top-b"), put("leaf-x", 4, "middle-m", "middle-n")),
        MOVE_ALIAS(put("middle-m", 5, "top-a").code("free"), put("middle-n", 5, "top-b").code("middle-m-code")),
        CHANGE_BY_MOVED_ALIAS(put("middle-n", 6, "top-b").code("middle-m-code")),
        REMOVE_ONE_PARENT(put("leaf-x", 5, "middle-n")),
        ADD_A_PARENT(put("leaf-x", 6, "middle-n", "middle-o")),
        MOVE_AND_DELETE_THE_OLD_PARENT(put("middle-m", 7, "top-b").code("free"), delete("top-a")),
        DELETE_LEAF(delete("leaf-y")),
        DELETE_AND_CREATE_AGAIN(delete("leaf-z"), put("leaf-z", 9, "middle-n")),
        DELETE_MIDDLE_WITH_ITS_LEAVES(delete("middle-o")),
        DELETE_TOP_WITH_EVERYTHING(delete("top-b"));

        final List<Step> steps;

        Change(Step... steps) { this.steps = List.of(steps); }
    }

    /** How the changes of a commit are made. */
    enum Route {
        UPDATES {
            @Override void make(Stored stored, List<Step> steps) {
                Fluxzero.assertAndApply(new All(steps.stream().map(step -> step.update(stored)).toList()));
            }
        },
        UPDATES_ON_GRAPHS {
            @Override void make(Stored stored, List<Step> steps) {
                if (steps.size() > 1) { UPDATES.make(stored, steps); return; }
                Fluxzero.loadGraph(steps.getFirst().id(), type(stored, steps.getFirst().id())).assertAndApply(steps.getFirst().update(stored));
            }
        },
        RETURNED_GRAPHS {
            @Override void make(Stored stored, List<Step> steps) {
                // A Model is returned once, with its last value.
                Map<String, Step> last = new java.util.LinkedHashMap<>();
                steps.forEach(step -> { last.remove(step.id()); last.put(step.id(), step); });
                Fluxzero.assertAndApply(new AllAsGraphs(stored, List.copyOf(last.values())));
            }
        };

        abstract void make(Stored stored, List<Step> steps);
    }

    static Stream<Arguments> settings() {
        return Stream.of(Stored.values()).flatMap(stored -> Stream.of(Route.values()).flatMap(
                route -> Stream.of(false, true).map(async -> Arguments.of(stored, route, async))));
    }

    /** What each rule saw, as the text of all Models. */
    private static final List<Seen> seen = new CopyOnWriteArrayList<>();
    private static volatile Stored current;

    record Seen(String rule, String id, String models) {}

    @ParameterizedTest(name = "{0}, {1}, async={2}")
    @MethodSource("settings")
    void everyRuleSeesTheSameModels(Stored stored, Route route, boolean async) {
        Object[] types = Stream.of("top", "middle", "leaf").map(id -> type(stored, id)).toArray();
        Given<?> fixture = async ? TestFixture.createAsync(types) : TestFixture.create(types);
        List<String> differences = new ArrayList<>();
        State[] state = {new State()};
        current = stored;
        for (Change change : Change.values()) {
            State before = state[0];
            List<String> allowedBefore = new ArrayList<>();
            State after = before;
            Set<String> changed = new TreeSet<>();
            for (Step step : change.steps) {
                allowedBefore.add(after.text());
                after = after.with(step);
                changed.add(step.id());
            }
            State last = after;
            state[0] = after;
            fixture = fixture.whenExecuting(fc -> {
                seen.clear();
                route.make(stored, change.steps);
                List<Seen> rules = List.copyOf(seen);
                rules.forEach(rule -> {
                    if (rule.rule().equals("before") ? !allowedBefore.contains(rule.models()) : !last.text().equals(rule.models())) {
                        differences.add("%s, rule %s of %s:\n   expected %s\n   but was  %s".formatted(
                                change, rule.rule(), rule.id(), rule.rule().equals("before") ? String.join("\n         or ", allowedBefore) : last.text(), rule.models()));
                    }
                });
                // The rules of a changed Model and of all Models above it.
                Set<String> expected = new TreeSet<>();
                changed.stream().filter(last.nodes::containsKey).forEach(id -> last.above(id, expected));
                Set<String> actual = new TreeSet<>(rules.stream().filter(rule -> rule.rule().equals("after")).map(Seen::id).toList());
                if (!actual.containsAll(expected)) { differences.add("%s: expected rules of %s but only had %s".formatted(change, expected, actual)); }
                if (!text(true).equals(last.text())) { differences.add("%s stored:\n   expected %s\n   but was  %s".formatted(change, last.text(), text(true))); }
            }).expectNoErrors().andThen();
        }
        assertEquals("", String.join("\n", differences));
    }

    private static final List<String> IDS = List.of("top-a", "top-b", "top-c", "middle-m", "middle-n", "middle-o", "leaf-w", "leaf-x", "leaf-y", "leaf-z");

    private static Class<? extends Node> type(Stored stored, String id) {
        boolean events = stored == Stored.EVENTS;
        return id.startsWith("top") ? events ? Top.class : TopDocument.class
                : id.startsWith("middle") ? events ? Middle.class : MiddleDocument.class : events ? Leaf.class : LeafDocument.class;
    }

    /** All Models as they are seen here. An untyped Graph has to show the same. */
    private static String text(boolean outside) {
        Map<String, String> result = new TreeMap<>();
        for (String id : IDS) {
            Graph<? extends Node> graph = Fluxzero.loadGraph(id, type(current, id));
            if (graph.isEmpty()) { continue; }
            String typed = text(graph), code = graph.get().code(), found = Fluxzero.loadGraph(code, type(current, id)).id().toString();
            result.put(id, typed + (found.equals(id) ? "" : " but its alias leads to " + found));
            String untyped = text(Fluxzero.loadGraph(id));
            if (!untyped.equals(typed)) { result.put(id, typed + " but untyped " + untyped); }
        }
        return result.values().toString();
    }

    private static String text(Graph<?> graph) {
        return name(graph) + " in " + graph.parents().stream().map(parent -> name(parent) + names(parent.children()) + names(parent.parents())).sorted().toList()
               + " with " + tree(graph);
    }

    private static List<?> tree(Graph<?> graph) {
        return graph.children().stream().map(child -> name(child) + names(child.parents()) + tree(child)).sorted().toList();
    }

    private static List<String> names(List<? extends Graph<?>> graphs) {
        return graphs.stream().map(ModelRuleViewMatrixTest::name).sorted().toList();
    }

    private static String name(Graph<?> graph) { return graph.get() instanceof Node node ? node.id() + "=" + node.number() : "nothing"; }

    /** The Models at one moment, computed without Fluxzero. */
    record State(Map<String, Put> nodes) {
        State() { this(Map.of()); }

        State with(Step step) {
            Map<String, Put> next = new TreeMap<>(nodes);
            if (step instanceof Put put) { next.put(put.id(), put); } else { delete(step.id(), next); }
            return new State(next);
        }

        private static void delete(String id, Map<String, Put> nodes) {
            nodes.remove(id);
            List.copyOf(nodes.values()).stream().filter(node -> node.parentIds().contains(id)).forEach(node -> delete(node.id(), nodes));
        }

        void above(String id, Set<String> found) {
            if (nodes.containsKey(id) && found.add(id)) { nodes.get(id).parentIds().forEach(parent -> above(parent, found)); }
        }

        List<String> children(String id) {
            return nodes.values().stream().filter(node -> node.parentIds().contains(id)).map(Put::id).sorted().toList();
        }

        String text() {
            return nodes.keySet().stream().map(id -> name(id) + " in " + nodes.get(id).parentIds().stream().map(
                    parent -> name(parent) + names(children(parent)) + names(nodes.get(parent).parentIds())).sorted().toList()
                                                     + " with " + tree(id)).toList().toString();
        }

        private List<String> tree(String id) {
            return children(id).stream().map(child -> name(child) + names(nodes.get(child).parentIds()) + tree(child)).sorted().toList();
        }

        private List<String> names(List<String> ids) { return ids.stream().map(this::name).sorted().toList(); }

        private String name(String id) { return id + "=" + nodes.get(id).number(); }
    }

    sealed interface Step {
        String id();
        Object update(Stored stored);
    }

    private static Put put(String id, int number, String... parentIds) { return new Put(id, List.of(parentIds), id + "-code", number); }

    private static Delete delete(String id) { return new Delete(id); }

    record Put(String id, List<String> parentIds, String code, int number) implements Step {
        Put code(String code) { return new Put(id, parentIds, code, number); }

        @Override public Object update(Stored stored) {
            boolean events = stored == Stored.EVENTS;
            String parentId = parentIds.isEmpty() ? null : parentIds.getFirst();
            return id.startsWith("top") ? events ? new PutTop(id, code, number) : new PutTopDocument(id, code, number)
                    : id.startsWith("middle") ? events ? new PutMiddle(id, parentId, code, number) : new PutMiddleDocument(id, parentId, code, number)
                    : events ? new PutLeaf(id, parentIds, code, number) : new PutLeafDocument(id, parentIds, code, number);
        }

        Node node(Stored stored) {
            boolean events = stored == Stored.EVENTS;
            String parentId = parentIds.isEmpty() ? null : parentIds.getFirst();
            return id.startsWith("top") ? events ? new Top(id, code, number) : new TopDocument(id, code, number)
                    : id.startsWith("middle") ? events ? new Middle(id, parentId, code, number) : new MiddleDocument(id, parentId, code, number)
                    : events ? new Leaf(id, parentIds, code, number) : new LeafDocument(id, parentIds, code, number);
        }
    }

    record Delete(String id) implements Step {
        @Override public Object update(Stored stored) {
            boolean events = stored == Stored.EVENTS;
            return id.startsWith("top") ? events ? new DeleteTop(id) : new DeleteTopDocument(id)
                    : id.startsWith("middle") ? events ? new DeleteMiddle(id) : new DeleteMiddleDocument(id)
                    : events ? new DeleteLeaf(id) : new DeleteLeafDocument(id);
        }
    }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    record AllAsGraphs(Stored stored, List<Step> steps) {
        @InterceptApply List<Graph<?>> all() {
            return steps.stream().<Graph<?>>map(step -> change(step, type(stored, step.id()))).toList();
        }

        @SuppressWarnings("unchecked")
        private <T extends Node> Graph<T> change(Step step, Class<T> type) {
            Graph<T> graph = Fluxzero.loadGraph(step.id(), type);
            return step instanceof Put put ? graph.update(ignored -> (T) put.node(stored)) : graph.delete();
        }
    }

    interface Node {
        String id();
        String code();
        int number();

        @AssertLegal(cascade = true) default void before() { seen.add(new Seen("before", id(), text(false))); }
        @AssertLegal(cascade = true, afterHandler = true) default void after() { seen.add(new Seen("after", id(), text(false))); }
    }

    @Model record Top(@EntityId String id, @Alias String code, int number) implements Node {}
    @Model record Middle(@EntityId String id, @Parent(Top.class) String parentId, @Alias String code, int number) implements Node {}
    @Model record Leaf(@EntityId String id, @Parent(Middle.class) List<String> parentIds, @Alias String code, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT) record TopDocument(@EntityId String id, @Alias String code, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT) record MiddleDocument(@EntityId String id, @Parent(TopDocument.class) String parentId, @Alias String code, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT) record LeafDocument(@EntityId String id, @Parent(MiddleDocument.class) List<String> parentIds, @Alias String code, int number) implements Node {}

    record PutTop(String id, String code, int number) { @Apply Top apply(@Nullable Top top) { return new Top(id, code, number); } }
    record PutMiddle(String id, String parentId, String code, int number) { @Apply Middle apply(@Nullable Middle middle) { return new Middle(id, parentId, code, number); } }
    record PutLeaf(String id, List<String> parentIds, String code, int number) { @Apply Leaf apply(@Nullable Leaf leaf) { return new Leaf(id, parentIds, code, number); } }
    record PutTopDocument(String id, String code, int number) { @Apply TopDocument apply(@Nullable TopDocument top) { return new TopDocument(id, code, number); } }
    record PutMiddleDocument(String id, String parentId, String code, int number) { @Apply MiddleDocument apply(@Nullable MiddleDocument middle) { return new MiddleDocument(id, parentId, code, number); } }
    record PutLeafDocument(String id, List<String> parentIds, String code, int number) { @Apply LeafDocument apply(@Nullable LeafDocument leaf) { return new LeafDocument(id, parentIds, code, number); } }
    record DeleteTop(String id) { @Apply Top apply(Top top) { return null; } }
    record DeleteMiddle(String id) { @Apply Middle apply(Middle middle) { return null; } }
    record DeleteLeaf(String id) { @Apply Leaf apply(Leaf leaf) { return null; } }
    record DeleteTopDocument(String id) { @Apply TopDocument apply(TopDocument top) { return null; } }
    record DeleteMiddleDocument(String id) { @Apply MiddleDocument apply(MiddleDocument middle) { return null; } }
    record DeleteLeafDocument(String id) { @Apply LeafDocument apply(LeafDocument leaf) { return null; } }
}
