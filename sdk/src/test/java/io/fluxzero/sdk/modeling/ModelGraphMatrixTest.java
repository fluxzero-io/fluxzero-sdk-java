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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every place in which a Graph is available shows the same Models, with the same parents, children and history. This
 * changes a tree of Models in every way, and then compares every Graph of it with a plain list of what was changed.
 * <p>
 * To cover another kind of Model, change or place, add it to the enum: all combinations with it are then made.
 */
class ModelGraphMatrixTest {

    /** How the Models are stored. A Model that is only a document has no history of values. */
    enum Stored {
        EVENTS(List.of(Region.class, Shop.class, Item.class, Note.class),
            List.of(SeeRegion.class, SeeShop.class, SeeItem.class, SeeNote.class),
            List.of(PutRegion::new, PutShop::new, PutItem::new, PutNote::new),
            List.of(DeleteRegion::new, DeleteShop::new, DeleteItem::new, DeleteNote::new)),
        DOCUMENTS(List.of(RegionDocument.class, ShopDocument.class, ItemDocument.class, NoteDocument.class),
            List.of(SeeRegionDocument.class, SeeShopDocument.class, SeeItemDocument.class, SeeNoteDocument.class),
            List.of(PutRegionDocument::new, PutShopDocument::new, PutItemDocument::new, PutNoteDocument::new),
            List.of(DeleteRegionDocument::new, DeleteShopDocument::new, DeleteItemDocument::new, DeleteNoteDocument::new)),
        EVENTS_AND_DOCUMENTS(List.of(SearchableRegion.class, SearchableShop.class, SearchableItem.class, SearchableNote.class),
            List.of(SeeSearchableRegion.class, SeeSearchableShop.class, SeeSearchableItem.class, SeeSearchableNote.class),
            List.of(PutSearchableRegion::new, PutSearchableShop::new, PutSearchableItem::new, PutSearchableNote::new),
            List.of(DeleteSearchableRegion::new, DeleteSearchableShop::new, DeleteSearchableItem::new, DeleteSearchableNote::new));

        final List<Class<? extends Node>> types;
        final List<Class<? extends See>> questions;

        final List<Function<Node, Object>> puts;
        final List<Function<String, Object>> deletes;

        Stored(List<Class<? extends Node>> types, List<Class<? extends See>> questions,
               List<Function<Node, Object>> puts, List<Function<String, Object>> deletes) {
            this.types = types;
            this.questions = questions;
            this.puts = puts;
            this.deletes = deletes;
        }
    }

    /** The commands, one after another. Each is a commit, and all Models are compared after each of them. */
    enum Change {
        CREATE_REGION(new Put(0, "north", null, 1)),
        CREATE_SHOP(new Put(1, "shop", "north", 1)),
        CREATE_ITEM(new Put(2, "item", "shop", 1)),
        CREATE_SECOND_ITEM(new Put(2, "second", "shop", 1)),
        CREATE_NOTE(new Put(3, "note", "shop", 1)),
        CHANGE_REGION(new Put(0, "north", null, 2)),
        CHANGE_SHOP(new Put(1, "shop", "north", 2)),
        CHANGE_ITEM(new Put(2, "item", "shop", 2)),
        CHANGE_NOTHING(new Put(2, "item", "shop", 2)),
        CREATE_OTHER_SHOP(new Put(0, "south", null, 1), new Put(1, "other", "south", 1)),
        MOVE_ITEM(new Put(2, "item", "other", 2)),
        MOVE_AND_CHANGE_SHOP(new Put(1, "other", "north", 3)),
        DELETE_ITEM(new Delete(2, "second")),
        CREATE_ITEM_AGAIN(new Put(2, "second", "shop", 5)),
        CREATE_WITHOUT_PARENT(new Put(2, "loose", null, 1)),
        CREATE_WITH_UNKNOWN_PARENT(new Put(2, "orphan", "unknown", 1)),
        CREATE_THE_UNKNOWN_PARENT(new Put(1, "unknown", "south", 1)),
        DELETE_SHOP_WITH_ITEMS(new Delete(1, "shop")),
        CHANGE_NOTE_WITHOUT_ITS_PARENT(new Put(3, "note", "shop", 2)),
        CREATE_SHOP_AGAIN(new Put(1, "shop", "south", 6)),
        CHANGE_NOTE_WITH_THE_SAME_PARENT(new Put(3, "note", "shop", 3)),
        REMOVE_PARENT_OF_NOTE(new Put(3, "note", null, 3)),
        GIVE_NOTE_A_PARENT_AGAIN(new Put(3, "note", "shop", 3)),
        CHANGE_PARENT_AND_CHILD(new Put(1, "other", "south", 7), new Put(2, "item", "other", 7)),
        DELETE_REGION_WITH_EVERYTHING(new Delete(0, "south")),
        DELETE_LAST_REGION(new Delete(0, "north"));

        final List<Step> steps;

        Change(Step... steps) { this.steps = List.of(steps); }
    }

    /** Where the Graph is used. */
    enum Place {
        LOADED, LOADED_TOGETHER, STAGED, HANDLER_PARAMETER, RULE_PARAMETER, APPLY_PARAMETER, CHILD_OF_PARENT, REBUILT, REBUILT_RULE_PARAMETER;

        /** Describes the Model with this ID, as the Graph shows it here. */
        String describe(Node node, State state) {
            Class<? extends Node> type = node.getClass();
            String id = node.nodeId();
            return switch (this) {
                case LOADED, REBUILT -> Description.of(Fluxzero.loadModel(id, type));
                case LOADED_TOGETHER -> Fluxzero.loadModels(List.of(id, "nothing"), type).stream()
                        .filter(graph -> graph.id().toString().equals(id)).map(Description::of).findFirst().orElse("missing");
                case STAGED -> Description.of(Fluxzero.loadModel(id, type).stageChanges());
                case HANDLER_PARAMETER -> Fluxzero.queryAndWait(See.create(type, id, null));
                case RULE_PARAMETER, REBUILT_RULE_PARAMETER -> {
                    if (this == REBUILT_RULE_PARAMETER) { Fluxzero.get().cache().clear(); }
                    List<String> seen = new ArrayList<>();
                    Fluxzero.assertLegal(See.create(type, id, seen));
                    yield String.join(" and ", seen);
                }
                case APPLY_PARAMETER -> {
                    Fluxzero.assertAndApply(See.create(type, id, null));
                    yield type.getSimpleName().endsWith("Document")
                            ? Fluxzero.loadModel("report-" + id, ReportDocument.class).get().text()
                            : Fluxzero.loadModel("report-" + id, Report.class).get().text();
                }
                case CHILD_OF_PARENT -> state.parent(id).findFirst().map(parent ->
                        Fluxzero.loadModel(parent.nodeId(), parent.getClass()).children().stream()
                                .filter(child -> child.id().toString().equals(id)).map(Description::of).collect(joining(" and ")))
                        .orElseGet(() -> Description.of(Fluxzero.loadModel(id, type)));
            };
        }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Stored.values()).flatMap(stored -> Stream.of(false, true).flatMap(
                async -> Stream.of(Made.values()).map(made -> Arguments.of(stored, async, made))));
    }

    @ParameterizedTest(name = "{0}, async={1}, {2}")
    @MethodSource("settings")
    void everyPlaceShowsTheSameGraph(Stored stored, boolean async, Made made) {
        Object[] handlers = Stream.concat(Stream.concat(stored.types.stream(), stored.questions.stream()),
                                          Stream.of(Report.class, ReportDocument.class)).toArray();
        Given<?> fixture = async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
        Expected expected = new Expected(stored);
        for (Change change : Change.values()) {
            expected.apply(change, made);
            fixture = fixture.whenCommand(made.command(stored, change)).expectNoErrors()
                    .expectThat(fc -> expected.compare(change)).andThen();
        }
        assertEquals("", String.join("\n", expected.differences));
    }

    /** How the Models below a Model are found, or those above it. */
    enum Navigation {
        CHILDREN, CHILDREN_BY_TYPE, NAMED_CHILDREN, DESCENDANTS_BY_TYPE, NAMED_DESCENDANTS, STREAM, FIND, PARENTS, ANCESTORS,
        PARENTS_OF_DESCENDANTS;

        /** The IDs and numbers of all Models that are found. */
        List<String> find(Graph<?> graph, Stored stored, Set<String> ids) {
            Stream<Graph<?>> found = switch (this) {
                case CHILDREN -> each(graph, Graph::children);
                case CHILDREN_BY_TYPE -> each(graph, current -> current.children(Node.class));
                case NAMED_CHILDREN -> each(graph, current -> stored.types.stream()
                        .flatMap(type -> current.namedChildren(type.getSimpleName()).stream()).toList());
                case DESCENDANTS_BY_TYPE -> graph.descendants(Node.class).stream().map(child -> child);
                case NAMED_DESCENDANTS -> stored.types.stream().flatMap(type -> graph.namedDescendants(type.getSimpleName()).stream());
                case STREAM -> graph.stream().skip(1);
                case FIND -> ids.stream().filter(id -> !id.equals(graph.id().toString())).flatMap(id -> graph.find((Object) id).stream());
                case PARENTS -> each(graph, Graph::parents);
                case PARENTS_OF_DESCENDANTS -> graph.stream().skip(1).flatMap(node -> node.parents().stream());
                case ANCESTORS -> stored.types.stream().filter(type -> !type.equals(graph.type()))
                        .flatMap(type -> graph.ancestor(type).stream());
            };
            return found.map(Graph::get).map(Node.class::cast).filter(Objects::nonNull).map(Description::shortText).sorted().toList();
        }

        private static Stream<Graph<?>> each(Graph<?> graph, Function<Graph<?>, List<? extends Graph<?>>> next) {
            return next.apply(graph).stream().flatMap(found -> Stream.concat(Stream.of(found), each(found, next)));
        }

        List<String> expected(String id, State state) {
            if (this == PARENTS_OF_DESCENDANTS) {
                return each(id, state::children).flatMap(node -> state.parent(node.nodeId())).map(Description::shortText).sorted().toList();
            }
            Function<String, Stream<Node>> next = this == PARENTS || this == ANCESTORS ? state::parent : state::children;
            return each(id, next).map(Description::shortText).sorted().toList();
        }

        private static Stream<Node> each(String id, Function<String, Stream<Node>> next) {
            return next.apply(id).flatMap(node -> Stream.concat(Stream.of(node), each(node.nodeId(), next)));
        }
    }

    /** Every way to find other Models gives the same ones, now and in each earlier state. */
    @ParameterizedTest(name = "{0}, async={1}, {2}")
    @MethodSource("settings")
    void everyNavigationFindsTheSameModels(Stored stored, boolean async, Made made) {
        Object[] types = stored.types.toArray();
        Given<?> fixture = async ? TestFixture.createAsync(types) : TestFixture.create(types);
        Expected expected = new Expected(stored);
        Map<Long, State> history = new LinkedHashMap<>();
        Map<Long, Map<Node, Graph<?>>> kept = new LinkedHashMap<>();
        for (Change change : Change.values()) {
            expected.apply(change, made);
            fixture = fixture.whenCommand(made.command(stored, change)).expectNoErrors().expectThat(fc -> {
                Map<Node, Graph<?>> complete = new LinkedHashMap<>();
                expected.compareNavigation(change + " complete", expected.current(), node -> complete.computeIfAbsent(
                        node, n -> fc.modelRepository().loadGraph(n.nodeId(), n.getClass(), Graph.Options.DEFAULT)));
                Map<Node, Graph<?>> unused = new LinkedHashMap<>();
                complete.keySet().forEach(node -> unused.put(
                        node, fc.modelRepository().loadGraph(node.nodeId(), node.getClass(), Graph.Options.DEFAULT)));
                long stateIndex = Fluxzero.loadCurrentGraph("north", stored.types.getFirst()).stateIndex();
                kept.put(stateIndex, unused);
                history.put(stateIndex, expected.current());
                expected.compareNavigation(change + "", expected.current(), node -> Fluxzero.loadModel(node.nodeId(), node.getClass()));
                expected.compareNavigation(change + " staged", expected.current(),
                                           node -> Fluxzero.loadModel(node.nodeId(), node.getClass()).stageChanges());
                fc.cache().clear();
                expected.compareNavigation(change + " rebuilt", expected.current(),
                                           node -> Fluxzero.loadModel(node.nodeId(), node.getClass()));
            }).andThen();
        }
        fixture.whenNothingHappens().expectThat(fc -> history.forEach((index, state) -> {
            String moment = "at index of commit " + List.copyOf(history.keySet()).indexOf(index);
            expected.compareNavigation(moment + " kept", kept.get(index).keySet(), state, kept.get(index)::get);
            expected.compareNavigation(moment, state, node -> Fluxzero.loadModel(node.nodeId(), node.getClass()).atStateIndex(index));
            expected.compareNavigation(moment + " whole", state, node -> Fluxzero.loadGraphAt(new NodeId<>(node), index));
        }));
        assertEquals("", String.join("\n", expected.differences));
    }

    /** What the handlers received. */
    static final List<String> received = new CopyOnWriteArrayList<>();

    /** A handler of a Graph is called once for each event that changes something in it, with the Graph before and after. */
    @ParameterizedTest(name = "{0}, async={1}, {2}")
    @MethodSource("settings")
    void everyChangeReachesTheHandlersOfItsGraphs(Stored stored, boolean async, Made made) {
        Object[] handlers = Stream.concat(stored.types.stream(), Stream.of(new ChangeHandler())).toArray();
        Given<?> fixture = async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
        Expected expected = new Expected(stored);
        for (Change change : Change.values()) {
            List<List<State>> events = expected.apply(change, made);
            received.clear();
            fixture = fixture.whenCommand(made.command(stored, change)).expectNoErrors().expectThat(fc -> {
                List<String> wanted = events.stream().flatMap(event -> expected.handled(event.getFirst(), event.getLast())).sorted().toList();
                List<String> actual = received.stream().sorted().toList();
                if (!wanted.equals(actual)) {
                    expected.differences.add("%s HANDLERS all:\n   expected %s\n   but was  %s".formatted(change, wanted, actual));
                }
            }).andThen();
        }
        assertEquals("", String.join("\n", expected.differences));
    }

    private static boolean changes(String id, State before, State after) {
        return !Objects.equals(before.nodes.get(id), after.nodes.get(id))
               || Stream.of(before, after).flatMap(state -> state.children(id)).anyMatch(child -> changes(child.nodeId(), before, after));
    }

    static class ChangeHandler {
        @HandleEvent void onRegion(Graph<Region> graph) { receive(graph); }
        @HandleEvent void onShop(Graph<Shop> graph) { receive(graph); }
        @HandleEvent void onItem(Graph<Item> graph) { receive(graph); }
        @HandleEvent void onNote(Graph<Note> graph) { receive(graph); }
        @HandleEvent void onRegionDocument(Graph<RegionDocument> graph) { receive(graph); }
        @HandleEvent void onShopDocument(Graph<ShopDocument> graph) { receive(graph); }
        @HandleEvent void onItemDocument(Graph<ItemDocument> graph) { receive(graph); }
        @HandleEvent void onNoteDocument(Graph<NoteDocument> graph) { receive(graph); }
        @HandleEvent void onSearchableRegion(Graph<SearchableRegion> graph) { receive(graph); }
        @HandleEvent void onSearchableShop(Graph<SearchableShop> graph) { receive(graph); }
        @HandleEvent void onSearchableItem(Graph<SearchableItem> graph) { receive(graph); }
        @HandleEvent void onSearchableNote(Graph<SearchableNote> graph) { receive(graph); }

        private static void receive(Graph<?> graph) { received.add(tree(graph.previous()) + " -> " + tree(graph)); }

        private static String tree(Graph<?> graph) {
            return graph == null ? "nothing[]" : Description.shortText((Node) graph.get())
                                                 + graph.children().stream().map(ChangeHandler::tree).sorted().toList();
        }
    }

    /** What the Models must be after each change, computed without Fluxzero. */
    static class Expected {
        final Stored stored;
        /** The Models after each step. All changes of an event are one step. What is deleted with them is the next one. */
        final List<State> states = new ArrayList<>(List.of(new State(Map.of(), Map.of())));
        /** Every Model that is mentioned, with its last value. */
        final Map<String, Node> known = new LinkedHashMap<>();
        final List<String> differences = new ArrayList<>();

        Expected(Stored stored) {
            this.stored = stored;
            // This is a parent before it exists.
            known.put("unknown", new Put(1, "unknown", null, 0).node(stored));
        }

        State current() { return states.getLast(); }

        /** Returns the states before and after each event. Changes through Graphs have one event together. */
        List<List<State>> apply(Change change, Made made) {
            List<List<State>> result = new ArrayList<>();
            for (List<Step> steps : made == Made.THROUGH_GRAPHS ? List.of(change.steps) : change.steps.stream().map(List::of).toList()) {
                State before = current();
                apply(steps);
                result.add(List.of(before, current()));
            }
            return result;
        }

        private void apply(List<Step> steps) {
            State next = current().copy();
            steps.forEach(step -> {
                if (step instanceof Put put) { next.put(put.node(stored)); } else { next.delete(step.nodeId()); }
            });
            Set<String> owned = new LinkedHashSet<>();
            steps.stream().filter(Delete.class::isInstance).forEach(step -> addOwned(step.nodeId(), owned));
            next.unlinkFromMissing(current());
            add(next);
            State cascaded = next.copy();
            owned.forEach(cascaded::delete);
            cascaded.unlinkFromMissing(next);
            add(cascaded);
        }

        private void addOwned(String parentId, Set<String> owned) {
            current().children(parentId).filter(Node::owned).filter(child -> owned.add(child.nodeId()))
                    .forEach(child -> addOwned(child.nodeId(), owned));
        }

        private void add(State next) {
            if (!next.nodes.equals(current().nodes)) {
                states.add(next);
                known.putAll(next.nodes);
            }
        }

        void compare(Change change) {
            for (Place place : Place.values()) {
                if (place == Place.REBUILT) { Fluxzero.get().cache().clear(); }
                for (Node node : known.values()) {
                    if (place == Place.CHILD_OF_PARENT && !current().nodes.containsKey(node.nodeId())) { continue; }
                    String actual;
                    try {
                        actual = place.describe(node, current());
                    } catch (Throwable e) {
                        actual = e.toString().lines().findFirst().orElse("");
                    }
                    String wanted = describe(node.nodeId());
                    if (!wanted.equals(actual)) {
                        differences.add("%s %s %s:\n   expected %s\n   but was  %s".formatted(change, place, node.nodeId(), wanted, actual));
                    }
                }
            }
        }

        /** What the handlers get for one event: the Graph of each Model in which something changed, before and after. */
        Stream<String> handled(State before, State after) {
            return known.keySet().stream().filter(id -> before.nodes.containsKey(id) || after.nodes.containsKey(id))
                    .filter(id -> changes(id, before, after))
                    .map(id -> (before.nodes.containsKey(id) ? before.tree(id) : "nothing[]") + " -> " + after.tree(id));
        }

        void compareNavigation(String moment, State state, Function<Node, Graph<?>> load) {
            compareNavigation(moment, known.values(), state, load);
        }

        void compareNavigation(String moment, Collection<Node> nodes, State state, Function<Node, Graph<?>> load) {
            for (Node node : nodes) {
                for (Navigation navigation : Navigation.values()) {
                    List<String> wanted = navigation.expected(node.nodeId(), state);
                    Object actual;
                    try {
                        actual = navigation.find(load.apply(node), stored, known.keySet());
                    } catch (Throwable e) {
                        actual = e.toString().lines().findFirst().orElse("");
                    }
                    if (!wanted.equals(actual)) {
                        differences.add("%s %s %s: expected %s but was %s".formatted(moment, navigation, node.nodeId(), wanted, actual));
                    }
                }
            }
        }

        private String describe(String id) {
            int last = states.size() - 1;
            StringBuilder result = new StringBuilder(Description.now(id, states.get(last)));
            // Each earlier value is seen among the other Models as they were just before it was replaced.
            for (int i = last; i > 0; i--) {
                Node after = states.get(i).nodes.get(id), before = states.get(i - 1).nodes.get(id);
                if (Objects.equals(before, after)) { continue; }
                if (states.subList(0, i).stream().noneMatch(state -> state.nodes.containsKey(id))) { break; }
                result.append(" < ").append(Description.now(id, states.get(i - 1)));
            }
            return result.toString();
        }
    }

    /**
     * The Models at one moment, and the parent that each of them is linked to. A link ends when the parent is deleted.
     * It does not return when that parent is created again, but only when the child gets a parent again.
     */
    record State(Map<String, Node> nodes, Map<String, String> links) {
        State copy() { return new State(new LinkedHashMap<>(nodes), new LinkedHashMap<>(links)); }

        void put(Node node) {
            Node before = nodes.put(node.nodeId(), node);
            if (before == null || !Objects.equals(before.parentId(), node.parentId())) { links.put(node.nodeId(), node.parentId()); }
        }

        void delete(String id) {
            nodes.remove(id);
            links.remove(id);
        }

        void unlinkFromMissing(State before) {
            links.values().removeIf(parent -> parent == null || before.nodes.containsKey(parent) && !nodes.containsKey(parent));
        }

        Stream<Node> parent(String id) { return Stream.ofNullable(links.get(id)).map(nodes::get).filter(Objects::nonNull); }

        String tree(String id) {
            return Description.shortText(nodes.get(id)) + children(id).map(child -> tree(child.nodeId())).sorted().toList();
        }

        Stream<Node> children(String id) { return nodes.values().stream().filter(node -> id.equals(links.get(node.nodeId()))); }
    }

    /** Text with everything that a Graph shows about a Model. */
    static class Description {

        static String of(Graph<?> graph) {
            return graph.isEmpty() && graph.revisions().findAny().isEmpty() ? now(graph)
                    : graph.revisions().map(Description::now).collect(joining(" < "));
        }

        private static String now(Graph<?> graph) {
            return text((Node) graph.get(),
                        graph.parents().stream().map(parent -> (Node) parent.get()).filter(Objects::nonNull),
                        graph.children().stream().map(child -> (Node) child.get()));
        }

        static String now(String id, State state) {
            return text(state.nodes.get(id), state.parent(id), state.children(id));
        }

        private static String text(Node node, Stream<Node> parents, Stream<Node> children) {
            return "%s in %s with %s".formatted(node, parents.map(Description::shortText).sorted().toList(),
                                                children.map(Description::shortText).sorted().toList());
        }

        private static String shortText(Node node) { return node == null ? "nothing" : node.nodeId() + "=" + node.number(); }
    }

    static class NodeId<T extends Node> extends Id<T> {
        @SuppressWarnings("unchecked")
        NodeId(T node) { super(node.nodeId(), (Class<T>) node.getClass()); }
    }

    interface Node {
        String nodeId();
        String parentId();
        int number();

        /** Whether this is deleted with its parent. */
        default boolean owned() { return !getClass().getSimpleName().contains("Note"); }
    }

    @Model
    record Region(@EntityId String nodeId, String parentId, int number) implements Node {}
    @Model
    record Shop(@EntityId String nodeId, @Parent(Region.class) String parentId, int number) implements Node {}
    @Model
    record Item(@EntityId String nodeId, @Parent(Shop.class) String parentId, int number) implements Node {}
    @Model
    record Note(@EntityId String nodeId, @Parent(value = Shop.class, deleteOnParentDeletion = false) String parentId, int number) implements Node {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record RegionDocument(@EntityId String nodeId, String parentId, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT)
    record ShopDocument(@EntityId String nodeId, @Parent(RegionDocument.class) String parentId, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT)
    record ItemDocument(@EntityId String nodeId, @Parent(ShopDocument.class) String parentId, int number) implements Node {}
    @Model(persistence = ModelPersistence.DOCUMENT)
    record NoteDocument(@EntityId String nodeId, @Parent(value = ShopDocument.class, deleteOnParentDeletion = false) String parentId, int number) implements Node {}

    @Model(searchable = true)
    record SearchableRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    @Model(searchable = true)
    record SearchableShop(@EntityId String nodeId, @Parent(SearchableRegion.class) String parentId, int number) implements Node {}
    @Model(searchable = true)
    record SearchableItem(@EntityId String nodeId, @Parent(SearchableShop.class) String parentId, int number) implements Node {}
    @Model(searchable = true)
    record SearchableNote(@EntityId String nodeId, @Parent(value = SearchableShop.class, deleteOnParentDeletion = false) String parentId, int number) implements Node {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    sealed interface Step {
        int level();
        String nodeId();
    }

    record Put(int level, String nodeId, String parentId, int number) implements Step {
        Node node(Stored stored) {
            return switch (stored) {
                case EVENTS -> level == 0 ? new Region(nodeId, parentId, number) : level == 1 ? new Shop(nodeId, parentId, number)
                        : level == 2 ? new Item(nodeId, parentId, number) : new Note(nodeId, parentId, number);
                case DOCUMENTS -> level == 0 ? new RegionDocument(nodeId, parentId, number) : level == 1 ? new ShopDocument(nodeId, parentId, number)
                        : level == 2 ? new ItemDocument(nodeId, parentId, number) : new NoteDocument(nodeId, parentId, number);
                case EVENTS_AND_DOCUMENTS -> level == 0 ? new SearchableRegion(nodeId, parentId, number) : level == 1 ? new SearchableShop(nodeId, parentId, number)
                        : level == 2 ? new SearchableItem(nodeId, parentId, number) : new SearchableNote(nodeId, parentId, number);
            };
        }
    }

    record Delete(int level, String nodeId) implements Step {}

    /** How the changes are made, in one commit. */
    enum Made {
        THROUGH_GRAPHS, BY_UPDATES;

        Object command(Stored stored, Change change) {
            return this == THROUGH_GRAPHS ? new PutAll(stored, change.steps) : new UpdateAll(change.steps.stream().map(
                    step -> step instanceof Put put ? stored.puts.get(step.level()).apply(put.node(stored)) : stored.deletes.get(step.level()).apply(step.nodeId())).toList());
        }
    }

    record UpdateAll(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) {
        @InterceptApply List<Object> intercept() { return updates; }
    }

    record PutRegion(String nodeId, String parentId, int number) {
        PutRegion(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply Region apply(@Nullable Region node) { return new Region(nodeId, parentId, number); }
    }
    record PutShop(String nodeId, String parentId, int number) {
        PutShop(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply Shop apply(@Nullable Shop node) { return new Shop(nodeId, parentId, number); }
    }
    record PutItem(String nodeId, String parentId, int number) {
        PutItem(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply Item apply(@Nullable Item node) { return new Item(nodeId, parentId, number); }
    }
    record PutNote(String nodeId, String parentId, int number) {
        PutNote(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply Note apply(@Nullable Note node) { return new Note(nodeId, parentId, number); }
    }
    record PutRegionDocument(String nodeId, String parentId, int number) {
        PutRegionDocument(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply RegionDocument apply(@Nullable RegionDocument node) { return new RegionDocument(nodeId, parentId, number); }
    }
    record PutShopDocument(String nodeId, String parentId, int number) {
        PutShopDocument(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply ShopDocument apply(@Nullable ShopDocument node) { return new ShopDocument(nodeId, parentId, number); }
    }
    record PutItemDocument(String nodeId, String parentId, int number) {
        PutItemDocument(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply ItemDocument apply(@Nullable ItemDocument node) { return new ItemDocument(nodeId, parentId, number); }
    }
    record PutNoteDocument(String nodeId, String parentId, int number) {
        PutNoteDocument(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply NoteDocument apply(@Nullable NoteDocument node) { return new NoteDocument(nodeId, parentId, number); }
    }
    record PutSearchableRegion(String nodeId, String parentId, int number) {
        PutSearchableRegion(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply SearchableRegion apply(@Nullable SearchableRegion node) { return new SearchableRegion(nodeId, parentId, number); }
    }
    record PutSearchableShop(String nodeId, String parentId, int number) {
        PutSearchableShop(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply SearchableShop apply(@Nullable SearchableShop node) { return new SearchableShop(nodeId, parentId, number); }
    }
    record PutSearchableItem(String nodeId, String parentId, int number) {
        PutSearchableItem(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply SearchableItem apply(@Nullable SearchableItem node) { return new SearchableItem(nodeId, parentId, number); }
    }
    record PutSearchableNote(String nodeId, String parentId, int number) {
        PutSearchableNote(Node node) { this(node.nodeId(), node.parentId(), node.number()); }
        @Apply SearchableNote apply(@Nullable SearchableNote node) { return new SearchableNote(nodeId, parentId, number); }
    }
    record DeleteRegion(String nodeId) { @Apply Region apply(Region node) { return null; } }
    record DeleteShop(String nodeId) { @Apply Shop apply(Shop node) { return null; } }
    record DeleteItem(String nodeId) { @Apply Item apply(Item node) { return null; } }
    record DeleteNote(String nodeId) { @Apply Note apply(Note node) { return null; } }
    record DeleteRegionDocument(String nodeId) { @Apply RegionDocument apply(RegionDocument node) { return null; } }
    record DeleteShopDocument(String nodeId) { @Apply ShopDocument apply(ShopDocument node) { return null; } }
    record DeleteItemDocument(String nodeId) { @Apply ItemDocument apply(ItemDocument node) { return null; } }
    record DeleteNoteDocument(String nodeId) { @Apply NoteDocument apply(NoteDocument node) { return null; } }
    record DeleteSearchableRegion(String nodeId) { @Apply SearchableRegion apply(SearchableRegion node) { return null; } }
    record DeleteSearchableShop(String nodeId) { @Apply SearchableShop apply(SearchableShop node) { return null; } }
    record DeleteSearchableItem(String nodeId) { @Apply SearchableItem apply(SearchableItem node) { return null; } }
    record DeleteSearchableNote(String nodeId) { @Apply SearchableNote apply(SearchableNote node) { return null; } }

    record PutAll(Stored stored, List<Step> steps) {
        @InterceptApply List<Graph<?>> intercept() {
            return steps.stream().<Graph<?>>map(step -> change(step, stored.types.get(step.level()))).toList();
        }

        @SuppressWarnings("unchecked")
        private <T extends Node> Graph<T> change(Step step, Class<T> type) {
            Graph<T> graph = Fluxzero.loadModel(step.nodeId(), type);
            return step instanceof Put put ? graph.update(ignored -> (T) put.node(stored)) : graph.delete();
        }
    }

    /** Keeps what the {@code @Apply} was given. */
    @Model record Report(@EntityId String reportId, String text) {}

    /** The same for a DOCUMENT Model: an event-sourced Model may not depend on a value of which no history is kept. */
    @Model(persistence = ModelPersistence.DOCUMENT) record ReportDocument(@EntityId String reportId, String text) {}

    /** Asks for the Graph of a Model as parameter of a handler, a rule and an {@code @Apply}. */
    interface See extends Request<String> {
        String nodeId();
        String reportId();
        List<String> seen();

        default String text(Graph<? extends Node> node) { return Description.of(node); }

        default void remember(Graph<? extends Node> node) { if (seen() != null) { seen().add(text(node)); } }

        default Report report(Graph<? extends Node> node) { return new Report(reportId(), text(node)); }

        default ReportDocument reportDocument(Graph<? extends Node> node) { return new ReportDocument(reportId(), text(node)); }

        static See create(Class<? extends Node> type, String id, List<String> seen) {
            return switch (type.getSimpleName()) {
                case "Region" -> new SeeRegion(id, "report-" + id, seen);
                case "Shop" -> new SeeShop(id, "report-" + id, seen);
                case "Item" -> new SeeItem(id, "report-" + id, seen);
                case "Note" -> new SeeNote(id, "report-" + id, seen);
                case "RegionDocument" -> new SeeRegionDocument(id, "report-" + id, seen);
                case "ShopDocument" -> new SeeShopDocument(id, "report-" + id, seen);
                case "ItemDocument" -> new SeeItemDocument(id, "report-" + id, seen);
                case "NoteDocument" -> new SeeNoteDocument(id, "report-" + id, seen);
                case "SearchableRegion" -> new SeeSearchableRegion(id, "report-" + id, seen);
                case "SearchableShop" -> new SeeSearchableShop(id, "report-" + id, seen);
                case "SearchableItem" -> new SeeSearchableItem(id, "report-" + id, seen);
                default -> new SeeSearchableNote(id, "report-" + id, seen);
            };
        }
    }

    record SeeRegion(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<Region> node) { return text(node); }
        @AssertLegal void check(Graph<Region> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<Region> node) { return report(node); }
    }

    record SeeShop(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<Shop> node) { return text(node); }
        @AssertLegal void check(Graph<Shop> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<Shop> node) { return report(node); }
    }

    record SeeItem(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<Item> node) { return text(node); }
        @AssertLegal void check(Graph<Item> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<Item> node) { return report(node); }
    }

    record SeeNote(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<Note> node) { return text(node); }
        @AssertLegal void check(Graph<Note> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<Note> node) { return report(node); }
    }

    record SeeRegionDocument(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<RegionDocument> node) { return text(node); }
        @AssertLegal void check(Graph<RegionDocument> node) { remember(node); }
        @Apply ReportDocument apply(@Nullable ReportDocument report, Graph<RegionDocument> node) { return reportDocument(node); }
    }

    record SeeShopDocument(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<ShopDocument> node) { return text(node); }
        @AssertLegal void check(Graph<ShopDocument> node) { remember(node); }
        @Apply ReportDocument apply(@Nullable ReportDocument report, Graph<ShopDocument> node) { return reportDocument(node); }
    }

    record SeeItemDocument(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<ItemDocument> node) { return text(node); }
        @AssertLegal void check(Graph<ItemDocument> node) { remember(node); }
        @Apply ReportDocument apply(@Nullable ReportDocument report, Graph<ItemDocument> node) { return reportDocument(node); }
    }

    record SeeNoteDocument(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<NoteDocument> node) { return text(node); }
        @AssertLegal void check(Graph<NoteDocument> node) { remember(node); }
        @Apply ReportDocument apply(@Nullable ReportDocument report, Graph<NoteDocument> node) { return reportDocument(node); }
    }

    record SeeSearchableRegion(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<SearchableRegion> node) { return text(node); }
        @AssertLegal void check(Graph<SearchableRegion> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<SearchableRegion> node) { return report(node); }
    }

    record SeeSearchableShop(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<SearchableShop> node) { return text(node); }
        @AssertLegal void check(Graph<SearchableShop> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<SearchableShop> node) { return report(node); }
    }

    record SeeSearchableItem(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<SearchableItem> node) { return text(node); }
        @AssertLegal void check(Graph<SearchableItem> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<SearchableItem> node) { return report(node); }
    }

    record SeeSearchableNote(String nodeId, String reportId, List<String> seen) implements See {
        @HandleQuery String handle(Graph<SearchableNote> node) { return text(node); }
        @AssertLegal void check(Graph<SearchableNote> node) { remember(node); }
        @Apply Report apply(@Nullable Report report, Graph<SearchableNote> node) { return report(node); }
    }
}
