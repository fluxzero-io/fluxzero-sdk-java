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
import io.fluxzero.common.api.search.constraints.MatchConstraint;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.Change;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.Expected;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.Made;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.Node;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.State;
import io.fluxzero.sdk.modeling.ModelGraphMatrixTest.Step;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.search.Search;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Searching finds the same Models and Graphs as loading does, after every change of {@link ModelGraphMatrixTest}. It
 * makes no difference how the Models are stored, or whether their Graph is stored as well.
 * <p>
 * To cover another question or another way to store, add it to the enum: all combinations with it are then made.
 */
class ModelSearchMatrixTest {

    /** Only the region declares that it can be searched. Everything below it then can be searched too. */
    enum Stored {
        LIVE(List.of(LiveRegion.class, LiveShop.class, LiveItem.class, LiveNote.class),
             List.of(PutLiveRegion::new, PutLiveShop::new, PutLiveItem::new, PutLiveNote::new),
             List.of(DeleteLiveRegion::new, DeleteLiveShop::new, DeleteLiveItem::new, DeleteLiveNote::new)),
        LIVE_DOCUMENTS(List.of(LiveDocumentRegion.class, LiveDocumentShop.class, LiveDocumentItem.class, LiveDocumentNote.class),
             List.of(PutLiveDocumentRegion::new, PutLiveDocumentShop::new, PutLiveDocumentItem::new, PutLiveDocumentNote::new),
             List.of(DeleteLiveDocumentRegion::new, DeleteLiveDocumentShop::new, DeleteLiveDocumentItem::new, DeleteLiveDocumentNote::new)),
        STORED(List.of(StoredRegion.class, StoredShop.class, StoredItem.class, StoredNote.class),
             List.of(PutStoredRegion::new, PutStoredShop::new, PutStoredItem::new, PutStoredNote::new),
             List.of(DeleteStoredRegion::new, DeleteStoredShop::new, DeleteStoredItem::new, DeleteStoredNote::new)),
        STORED_DOCUMENTS(List.of(StoredDocumentRegion.class, StoredDocumentShop.class, StoredDocumentItem.class, StoredDocumentNote.class),
             List.of(PutStoredDocumentRegion::new, PutStoredDocumentShop::new, PutStoredDocumentItem::new, PutStoredDocumentNote::new),
             List.of(DeleteStoredDocumentRegion::new, DeleteStoredDocumentShop::new, DeleteStoredDocumentItem::new, DeleteStoredDocumentNote::new)),
        STORED_ASYNC(List.of(AsyncRegion.class, AsyncShop.class, AsyncItem.class, AsyncNote.class),
             List.of(PutAsyncRegion::new, PutAsyncShop::new, PutAsyncItem::new, PutAsyncNote::new),
             List.of(DeleteAsyncRegion::new, DeleteAsyncShop::new, DeleteAsyncItem::new, DeleteAsyncNote::new));

        final List<Class<? extends Node>> types;
        final List<PutFactory> puts;
        final List<Function<String, Object>> deletes;

        Stored(List<Class<? extends Node>> types, List<PutFactory> puts, List<Function<String, Object>> deletes) {
            this.types = types;
            this.puts = puts;
            this.deletes = deletes;
        }

        Object update(Step step) {
            return step instanceof ModelGraphMatrixTest.Put put ? puts.get(step.level()).create(put.nodeId(), put.parentId(), put.number())
                    : deletes.get(step.level()).apply(step.nodeId());
        }
    }

    interface PutFactory { Object create(String nodeId, String parentId, int number); }

    /** What is asked about all Models of one type. The level is 0 for a region, 1 for a shop, 2 for an item and 3 for a note. */
    enum Question {
        MODELS {
            @Override List<String> ask(Stored stored, int level) { return texts(Fluxzero.search(stored.types.get(level)).fetchAll()); }
            @Override List<String> expect(State state, int level) { return expected(state, level, node -> true); }
        },
        COUNT {
            @Override List<String> ask(Stored stored, int level) { return List.of(Fluxzero.search(stored.types.get(level)).count() + ""); }
            @Override List<String> expect(State state, int level) { return List.of(expected(state, level, node -> true).size() + ""); }
        },
        ONE_BY_ONE {
            @Override List<String> ask(Stored stored, int level) {
                return texts(IntStream.range(0, 9).boxed().flatMap(
                        i -> Fluxzero.search(stored.types.get(level)).sortBy("nodeId").skip(i).fetch(1).stream()).toList());
            }
            @Override List<String> expect(State state, int level) { return expected(state, level, node -> true); }
        },
        NUMBER_TWO {
            @Override List<String> ask(Stored stored, int level) { return texts(Fluxzero.search(stored.types.get(level)).match(2, "number").fetchAll()); }
            @Override List<String> expect(State state, int level) { return expected(state, level, node -> node.number() == 2); }
        },
        GRAPHS {
            @Override List<String> ask(Stored stored, int level) { return trees(Fluxzero.searchGraph(stored.types.get(level))); }
            @Override List<String> expect(State state, int level) { return expectedTrees(state, level, node -> true); }
        },
        COMPOSED_GRAPHS {
            @Override List<String> ask(Stored stored, int level) { return trees(Fluxzero.searchGraph(stored.types.get(level), true)); }
            @Override List<String> expect(State state, int level) { return expectedTrees(state, level, node -> true); }
        },
        GRAPHS_WITH_NUMBER_TWO {
            @Override List<String> ask(Stored stored, int level) { return trees(Fluxzero.searchGraph(stored.types.get(level)).match(2, "number")); }
            @Override List<String> expect(State state, int level) { return expectedTrees(state, level, node -> node.number() == 2); }
        },
        CHILDREN_OF_EACH_PARENT {
            @Override List<String> ask(Stored stored, int level) {
                return level == 0 ? List.of() : texts(IDS.stream().flatMap(id -> Fluxzero.search(stored.types.get(level))
                        .whereParent(id, stored.types.get(parent(level))).fetchAll().stream()).toList());
            }
            @Override List<String> expect(State state, int level) { return expected(state, level, node -> state.links().get(node.nodeId()) != null); }
        },
        IN_REGION_NORTH {
            @Override List<String> ask(Stored stored, int level) {
                return level == 0 ? List.of() : texts(Fluxzero.search(stored.types.get(level)).whereAncestor("north", stored.types.getFirst()).fetchAll());
            }
            @Override List<String> expect(State state, int level) { return expected(state, level, node -> level > 0 && isIn(state, node, "north")); }
        },
        IN_REGION_WITH_NUMBER_TWO {
            @Override List<String> ask(Stored stored, int level) {
                return level == 0 ? List.of() : texts(Fluxzero.search(stored.types.get(level)).whereAncestor(
                        stored.types.getFirst(), MatchConstraint.match(2, "number")).fetchAll());
            }
            @Override List<String> expect(State state, int level) {
                return expected(state, level, node -> level > 0 && Stream.of("north", "south").anyMatch(
                        id -> state.nodes().containsKey(id) && state.nodes().get(id).number() == 2 && isIn(state, node, id)));
            }
        },
        REGIONS_THAT_CONTAIN_NUMBER_TWO {
            @Override List<String> ask(Stored stored, int level) {
                return level == 0 ? List.of() : trees(Fluxzero.searchGraph(stored.types.getFirst()).whereDescendant(
                        stored.types.get(level), MatchConstraint.match(2, "number")));
            }
            @Override List<String> expect(State state, int level) {
                return level == 0 ? List.of() : expectedTrees(state, 0, region -> state.nodes().values().stream().anyMatch(
                        node -> level(node) == level && node.number() == 2 && isIn(state, node, region.nodeId())));
            }
        },
        SELECTED_PATHS {
            @Override List<String> ask(Stored stored, int level) { return regions(stored, graph -> tree(graph.selectPaths("shops/notes"))); }
            @Override List<String> expect(State state, int level) { return expectedRegions(state, node -> level(node) != 2); }
        },
        FILTERED_NODES {
            @Override List<String> ask(Stored stored, int level) {
                return regions(stored, graph -> tree(graph.filterNodes(node -> !(node.get() instanceof Node item) || item.number() != 2 || node.isRoot())));
            }
            @Override List<String> expect(State state, int level) { return expectedRegions(state, node -> level(node) == 0 || node.number() != 2); }
        },
        FILTERED_BRANCHES {
            @Override List<String> ask(Stored stored, int level) {
                return regions(stored, graph -> tree(graph.filterBranches(node -> node.get() instanceof Node item && item.number() == 2)));
            }
            @Override List<String> expect(State state, int level) {
                return expectedRegions(state, node -> inBranchWithNumberTwo(state, node) || leadsToNumberTwo(state, node));
            }
        },
        ON_PATH {
            @Override List<String> ask(Stored stored, int level) {
                return regions(stored, graph -> texts(graph.descendants(PATHS.get(level)).stream().map(Graph::get).map(Node.class::cast).toList()) + "");
            }
            @Override List<String> expect(State state, int level) {
                return state.nodes().values().stream().filter(node -> level(node) == 0).map(region -> expected(
                        state, level, node -> level > 0 && isIn(state, node, region.nodeId())) + "").sorted().toList();
            }
        };

        /** The path of each level in the Graph of a region. */
        private static final List<String> PATHS = List.of("nothing", "shops", "shops/items", "shops/notes");

        /** Describes the Graph of each region, both when it is searched and when it is loaded. */
        private static List<String> regions(Stored stored, Function<Graph<?>, String> describe) {
            List<String> found = Fluxzero.searchGraph(stored.types.getFirst()).fetchAll().stream().map(describe).sorted().toList();
            List<String> loaded = Stream.of("north", "south").map(id -> Fluxzero.loadModel(id, stored.types.getFirst()))
                    .filter(Graph::isPresent).map(describe).sorted().toList();
            return found.equals(loaded) ? found : List.of("searched " + found, "loaded " + loaded);
        }

        private static List<String> expectedRegions(State state, Predicate<Node> included) {
            return state.nodes().values().stream().filter(node -> level(node) == 0)
                    .map(node -> included.test(node) ? tree(state, node, included) : "nothing").sorted().toList();
        }

        /** A matching region includes everything below it. */
        private static boolean inBranchWithNumberTwo(State state, Node node) {
            return node.number() == 2 || state.parent(node.nodeId()).anyMatch(parent -> inBranchWithNumberTwo(state, parent));
        }

        private static boolean leadsToNumberTwo(State state, Node node) {
            return node.number() == 2 || state.children(node.nodeId()).anyMatch(child -> leadsToNumberTwo(state, child));
        }

        abstract List<String> ask(Stored stored, int level);

        abstract List<String> expect(State state, int level);
    }

    private static final List<String> IDS = List.of("north", "south", "shop", "other", "unknown", "item", "second", "note", "loose", "orphan");

    private static int parent(int level) { return level == 3 ? 1 : level - 1; }

    private static int level(Node node) { return ModelGraphMatrixTest.Stored.EVENTS.types.indexOf(node.getClass()); }

    /** The first parent has to exist, as nothing is related to a Model that is not there. */
    private static boolean isIn(State state, Node node, String region) {
        return state.parent(node.nodeId()).anyMatch(parent -> parent.nodeId().equals(region) || isIn(state, parent, region));
    }

    private static List<String> expected(State state, int level, Predicate<Node> filter) {
        return state.nodes().values().stream().filter(node -> level(node) == level).filter(filter).map(ModelSearchMatrixTest::text).sorted().toList();
    }

    private static List<String> expectedTrees(State state, int level, Predicate<Node> filter) {
        return state.nodes().values().stream().filter(node -> level(node) == level).filter(filter).map(node -> tree(state, node)).sorted().toList();
    }

    private static String tree(State state, Node node) { return tree(state, node, ignored -> true); }

    private static String tree(State state, Node node, Predicate<Node> included) {
        return text(node) + state.children(node.nodeId()).filter(included).map(child -> tree(state, child, included)).sorted().toList();
    }

    private static List<String> texts(List<? extends Node> nodes) { return nodes.stream().map(ModelSearchMatrixTest::text).sorted().toList(); }

    private static <T extends Node> List<String> trees(Search<Graph<T>> search) {
        return search.fetchAll().stream().map(ModelSearchMatrixTest::tree).sorted().toList();
    }

    private static String tree(Graph<?> graph) {
        return graph.isEmpty() ? "nothing" : text((Node) graph.get()) + graph.children().stream().filter(Graph::isPresent).map(ModelSearchMatrixTest::tree).sorted().toList();
    }

    private static String text(Node node) { return "%s in %s: %s".formatted(node.nodeId(), node.parentId(), node.number()); }

    static Stream<Arguments> settings() {
        return Stream.of(Stored.values()).flatMap(stored -> Stream.of(false, true).map(async -> Arguments.of(stored, async)));
    }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void everyQuestionFindsTheSameModels(Stored stored, boolean async) {
        Object[] types = stored.types.toArray();
        Given<?> fixture = async ? TestFixture.createAsync(types) : TestFixture.create(types);
        Expected expected = new Expected(ModelGraphMatrixTest.Stored.EVENTS);
        List<String> differences = new ArrayList<>();
        for (Change change : Change.values()) {
            expected.apply(change, Made.BY_UPDATES);
            fixture = fixture.whenCommand(new UpdateAll(change.steps.stream().map(stored::update).toList())).expectNoErrors()
                    .expectThat(fc -> compare(change + "", stored, expected.current(), differences)).andThen();
        }
        assertEquals("", String.join("\n", differences));
    }

    /** Models that are indexed again, or that are erased completely, are found as before or not at all. */
    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void indexingAgainAndErasingFindTheSameModels(Stored stored, boolean async) {
        Object[] types = stored.types.toArray();
        List<String> differences = new ArrayList<>();
        List<Change> changes = List.of(Change.CREATE_REGION, Change.CREATE_SHOP, Change.CREATE_ITEM, Change.CREATE_NOTE, Change.CREATE_OTHER_SHOP);
        Expected expected = new Expected(ModelGraphMatrixTest.Stored.EVENTS);
        changes.forEach(change -> expected.apply(change, Made.BY_UPDATES));
        (async ? TestFixture.createAsync(types) : TestFixture.create(types))
                .givenCommands(changes.stream().map(change -> new UpdateAll(change.steps.stream().map(stored::update).toList())).toArray())
                .whenExecuting(fc -> {
                    for (Node node : expected.current().nodes().values()) {
                        Fluxzero.loadModel(node.nodeId(), stored.types.get(level(node))).reindex();
                    }
                    compare("indexed again", stored, expected.current(), differences);
                    State erased = expected.current().copy();
                    fc.modelRepository().deleteModel("item", ModelDeletionCascade.NONE).join();
                    erased.delete("item");
                    compare("item erased", stored, erased, differences);
                    fc.modelRepository().deleteModel(fc.modelRepository().planDeletion("shop", ModelDeletionCascade.DESCENDANTS)).join();
                    List.of("shop", "note").forEach(erased::delete);
                    compare("erased", stored, erased, differences);
                    fc.cache().clear();
                    compare("erased and rebuilt", stored, erased, differences);
                }).expectNoErrors();
        assertEquals("", String.join("\n", differences));
    }

    private static void compare(String moment, Stored stored, State state, List<String> differences) {
        for (Question question : Question.values()) {
            for (int level = 0; level < stored.types.size(); level++) {
                List<String> wanted = question.expect(state, level);
                Object actual;
                try {
                    actual = question.ask(stored, level);
                } catch (Throwable e) {
                    actual = e.toString().lines().findFirst().orElse("");
                }
                if (!wanted.equals(actual)) {
                    differences.add("%s %s %s: expected %s but was %s".formatted(moment, question, stored.types.get(level).getSimpleName(), wanted, actual));
                }
            }
        }
        state.nodes().forEach((id, node) -> {
            Node actual = Fluxzero.loadModel(id, stored.types.get(level(node))).get();
            if (actual == null || !text(node).equals(text(actual))) { differences.add(moment + " load: expected " + text(node) + " but was " + actual); }
        });
    }

    record UpdateAll(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> intercept() { return updates; } }

    @Model(searchable = true) record LiveRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    record PutLiveRegion(String nodeId, String parentId, int number) { @Apply LiveRegion apply(@Nullable LiveRegion node) { return new LiveRegion(nodeId, parentId, number); } }
    record DeleteLiveRegion(String nodeId) { @Apply LiveRegion apply(LiveRegion node) { return null; } }

    @Model record LiveShop(@EntityId String nodeId, @Parent(value = LiveRegion.class, pathInParent = "shops") String parentId, int number) implements Node {}
    record PutLiveShop(String nodeId, String parentId, int number) { @Apply LiveShop apply(@Nullable LiveShop node) { return new LiveShop(nodeId, parentId, number); } }
    record DeleteLiveShop(String nodeId) { @Apply LiveShop apply(LiveShop node) { return null; } }

    @Model record LiveItem(@EntityId String nodeId, @Parent(value = LiveShop.class, pathInParent = "items") String parentId, int number) implements Node {}
    record PutLiveItem(String nodeId, String parentId, int number) { @Apply LiveItem apply(@Nullable LiveItem node) { return new LiveItem(nodeId, parentId, number); } }
    record DeleteLiveItem(String nodeId) { @Apply LiveItem apply(LiveItem node) { return null; } }

    @Model record LiveNote(@EntityId String nodeId, @Parent(value = LiveShop.class, pathInParent = "notes", deleteOnParentDeletion = false) String parentId, int number) implements Node {}
    record PutLiveNote(String nodeId, String parentId, int number) { @Apply LiveNote apply(@Nullable LiveNote node) { return new LiveNote(nodeId, parentId, number); } }
    record DeleteLiveNote(String nodeId) { @Apply LiveNote apply(LiveNote node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT, searchable = true) record LiveDocumentRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    record PutLiveDocumentRegion(String nodeId, String parentId, int number) { @Apply LiveDocumentRegion apply(@Nullable LiveDocumentRegion node) { return new LiveDocumentRegion(nodeId, parentId, number); } }
    record DeleteLiveDocumentRegion(String nodeId) { @Apply LiveDocumentRegion apply(LiveDocumentRegion node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record LiveDocumentShop(@EntityId String nodeId, @Parent(value = LiveDocumentRegion.class, pathInParent = "shops") String parentId, int number) implements Node {}
    record PutLiveDocumentShop(String nodeId, String parentId, int number) { @Apply LiveDocumentShop apply(@Nullable LiveDocumentShop node) { return new LiveDocumentShop(nodeId, parentId, number); } }
    record DeleteLiveDocumentShop(String nodeId) { @Apply LiveDocumentShop apply(LiveDocumentShop node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record LiveDocumentItem(@EntityId String nodeId, @Parent(value = LiveDocumentShop.class, pathInParent = "items") String parentId, int number) implements Node {}
    record PutLiveDocumentItem(String nodeId, String parentId, int number) { @Apply LiveDocumentItem apply(@Nullable LiveDocumentItem node) { return new LiveDocumentItem(nodeId, parentId, number); } }
    record DeleteLiveDocumentItem(String nodeId) { @Apply LiveDocumentItem apply(LiveDocumentItem node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record LiveDocumentNote(@EntityId String nodeId, @Parent(value = LiveDocumentShop.class, pathInParent = "notes", deleteOnParentDeletion = false) String parentId, int number) implements Node {}
    record PutLiveDocumentNote(String nodeId, String parentId, int number) { @Apply LiveDocumentNote apply(@Nullable LiveDocumentNote node) { return new LiveDocumentNote(nodeId, parentId, number); } }
    record DeleteLiveDocumentNote(String nodeId) { @Apply LiveDocumentNote apply(LiveDocumentNote node) { return null; } }

    @Model(searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT)) record StoredRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    record PutStoredRegion(String nodeId, String parentId, int number) { @Apply StoredRegion apply(@Nullable StoredRegion node) { return new StoredRegion(nodeId, parentId, number); } }
    record DeleteStoredRegion(String nodeId) { @Apply StoredRegion apply(StoredRegion node) { return null; } }

    @Model record StoredShop(@EntityId String nodeId, @Parent(value = StoredRegion.class, pathInParent = "shops") String parentId, int number) implements Node {}
    record PutStoredShop(String nodeId, String parentId, int number) { @Apply StoredShop apply(@Nullable StoredShop node) { return new StoredShop(nodeId, parentId, number); } }
    record DeleteStoredShop(String nodeId) { @Apply StoredShop apply(StoredShop node) { return null; } }

    @Model record StoredItem(@EntityId String nodeId, @Parent(value = StoredShop.class, pathInParent = "items") String parentId, int number) implements Node {}
    record PutStoredItem(String nodeId, String parentId, int number) { @Apply StoredItem apply(@Nullable StoredItem node) { return new StoredItem(nodeId, parentId, number); } }
    record DeleteStoredItem(String nodeId) { @Apply StoredItem apply(StoredItem node) { return null; } }

    @Model record StoredNote(@EntityId String nodeId, @Parent(value = StoredShop.class, pathInParent = "notes", deleteOnParentDeletion = false) String parentId, int number) implements Node {}
    record PutStoredNote(String nodeId, String parentId, int number) { @Apply StoredNote apply(@Nullable StoredNote node) { return new StoredNote(nodeId, parentId, number); } }
    record DeleteStoredNote(String nodeId) { @Apply StoredNote apply(StoredNote node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT, searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.AWAIT)) record StoredDocumentRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    record PutStoredDocumentRegion(String nodeId, String parentId, int number) { @Apply StoredDocumentRegion apply(@Nullable StoredDocumentRegion node) { return new StoredDocumentRegion(nodeId, parentId, number); } }
    record DeleteStoredDocumentRegion(String nodeId) { @Apply StoredDocumentRegion apply(StoredDocumentRegion node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record StoredDocumentShop(@EntityId String nodeId, @Parent(value = StoredDocumentRegion.class, pathInParent = "shops") String parentId, int number) implements Node {}
    record PutStoredDocumentShop(String nodeId, String parentId, int number) { @Apply StoredDocumentShop apply(@Nullable StoredDocumentShop node) { return new StoredDocumentShop(nodeId, parentId, number); } }
    record DeleteStoredDocumentShop(String nodeId) { @Apply StoredDocumentShop apply(StoredDocumentShop node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record StoredDocumentItem(@EntityId String nodeId, @Parent(value = StoredDocumentShop.class, pathInParent = "items") String parentId, int number) implements Node {}
    record PutStoredDocumentItem(String nodeId, String parentId, int number) { @Apply StoredDocumentItem apply(@Nullable StoredDocumentItem node) { return new StoredDocumentItem(nodeId, parentId, number); } }
    record DeleteStoredDocumentItem(String nodeId) { @Apply StoredDocumentItem apply(StoredDocumentItem node) { return null; } }

    @Model(persistence = ModelPersistence.DOCUMENT) record StoredDocumentNote(@EntityId String nodeId, @Parent(value = StoredDocumentShop.class, pathInParent = "notes", deleteOnParentDeletion = false) String parentId, int number) implements Node {}
    record PutStoredDocumentNote(String nodeId, String parentId, int number) { @Apply StoredDocumentNote apply(@Nullable StoredDocumentNote node) { return new StoredDocumentNote(nodeId, parentId, number); } }
    record DeleteStoredDocumentNote(String nodeId) { @Apply StoredDocumentNote apply(StoredDocumentNote node) { return null; } }

    @Model(searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.ASYNC)) record AsyncRegion(@EntityId String nodeId, String parentId, int number) implements Node {}
    record PutAsyncRegion(String nodeId, String parentId, int number) { @Apply AsyncRegion apply(@Nullable AsyncRegion node) { return new AsyncRegion(nodeId, parentId, number); } }
    record DeleteAsyncRegion(String nodeId) { @Apply AsyncRegion apply(AsyncRegion node) { return null; } }

    @Model record AsyncShop(@EntityId String nodeId, @Parent(value = AsyncRegion.class, pathInParent = "shops") String parentId, int number) implements Node {}
    record PutAsyncShop(String nodeId, String parentId, int number) { @Apply AsyncShop apply(@Nullable AsyncShop node) { return new AsyncShop(nodeId, parentId, number); } }
    record DeleteAsyncShop(String nodeId) { @Apply AsyncShop apply(AsyncShop node) { return null; } }

    @Model record AsyncItem(@EntityId String nodeId, @Parent(value = AsyncShop.class, pathInParent = "items") String parentId, int number) implements Node {}
    record PutAsyncItem(String nodeId, String parentId, int number) { @Apply AsyncItem apply(@Nullable AsyncItem node) { return new AsyncItem(nodeId, parentId, number); } }
    record DeleteAsyncItem(String nodeId) { @Apply AsyncItem apply(AsyncItem node) { return null; } }

    @Model record AsyncNote(@EntityId String nodeId, @Parent(value = AsyncShop.class, pathInParent = "notes", deleteOnParentDeletion = false) String parentId, int number) implements Node {}
    record PutAsyncNote(String nodeId, String parentId, int number) { @Apply AsyncNote apply(@Nullable AsyncNote node) { return new AsyncNote(nodeId, parentId, number); } }
    record DeleteAsyncNote(String nodeId) { @Apply AsyncNote apply(AsyncNote node) { return null; } }
}
