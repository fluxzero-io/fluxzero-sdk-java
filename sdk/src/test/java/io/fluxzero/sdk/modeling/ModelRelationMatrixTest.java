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
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Relations are the same from both sides and in every earlier state, for all forms in which a Model can declare its
 * parents. The parents are folders, which can be in another folder themselves, and drawers.
 * <p>
 * To cover another form or change, add it to the enum: all combinations with it are then made.
 */
class ModelRelationMatrixTest {

    /** How a document declares the places that it is in. */
    enum Form {
        COLLECTION(Collected.class, (id, parents) -> new PutCollected(id, parents), DeleteCollected::new, 2),
        NOT_OWNED_COLLECTION(Linked.class, (id, parents) -> new PutLinked(id, parents), DeleteLinked::new, 2),
        TWO_PROPERTIES(Twice.class, (id, parents) -> new PutTwice(id, at(parents, 0), at(parents, 1)), DeleteTwice::new, 2),
        SEVERAL_TYPES(Either.class, (id, parents) -> new PutEither(id, parents.isEmpty() ? null : typedId(parents.getFirst())), DeleteEither::new, 1),
        SUPERTYPE(InPlace.class, (id, parents) -> new PutInPlace(id, at(parents, 0)), DeleteInPlace::new, 1),
        COLLECTION_OF_SEVERAL_TYPES(EveryPlace.class, (id, parents) -> new PutEveryPlace(id, parents.stream().map(ModelRelationMatrixTest::typedId).toList()), DeleteEveryPlace::new, 2);

        final Class<?> type;
        final BiFunction<String, List<String>, Object> put;
        final Function<String, Object> delete;
        final int most;

        Form(Class<?> type, BiFunction<String, List<String>, Object> put, Function<String, Object> delete, int most) {
            this.type = type;
            this.put = put;
            this.delete = delete;
            this.most = most;
        }

        boolean drawers() { return this == SEVERAL_TYPES || this == SUPERTYPE || this == COLLECTION_OF_SEVERAL_TYPES; }
    }

    /** "x:a,b" puts x in the places a and b, and "-x" deletes x. The first letter is the type: a folder, drawer or document. */
    enum Change {
        CREATE_FOLDERS("f1: f2:f1 f3:"),
        CREATE_DOCUMENT("doc:f2"),
        ADD_TO_SECOND_PLACE("doc:f2,f3"),
        MOVE_TO_DRAWER("d1: doc:d1"),
        MOVE_TO_FOLDER("doc:f3"),
        REMOVE_FROM_ALL("doc:"),
        IN_PARENT_AND_CHILD_FOLDER("doc:f1,f2"),
        MOVE_FOLDER("f2:f3"),
        FOLDER_IN_ITSELF("f1:f1"),
        FOLDER_IN_ITS_DESCENDANT("f3:f2"),
        SWAP_FOLDERS("f2: f3:f2"),
        DELETE_ONE_PLACE("-f1"),
        CREATE_AGAIN_IN_REMAINING("doc:f3"),
        CREATE_PLACE_AGAIN("f1:f3"),
        DELETE_ALL_PLACES("-f2");

        final String steps;

        Change(String steps) { this.steps = steps; }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Form.values()).flatMap(form -> Stream.of(false, true).map(async -> Arguments.of(form, async)));
    }

    /** For each Model that exists, the places that it is in, computed without Fluxzero. */
    private static Map<String, Set<String>> apply(Form form, Map<String, Set<String>> before, String steps) {
        Map<String, Set<String>> after = new TreeMap<>(before);
        for (String step : steps.split(" ")) {
            if (step.startsWith("-")) {
                delete(form, step.substring(1), after);
            } else {
                String id = step.split(":")[0];
                Set<String> places = new LinkedHashSet<>(places(form, step));
                after.put(id, places);
            }
        }
        return after;
    }

    private static void delete(Form form, String id, Map<String, Set<String>> state) {
        state.remove(id);
        for (String child : List.copyOf(state.keySet())) {
            if (!state.containsKey(child) || !state.get(child).contains(id)) { continue; }
            if (form == Form.NOT_OWNED_COLLECTION && child.equals("doc")) {
                Set<String> places = new LinkedHashSet<>(state.get(child));
                places.remove(id);
                state.put(child, places);
            } else {
                delete(form, child, state);
            }
        }
    }

    private static List<String> places(Form form, String step) {
        String[] parts = step.split(":");
        return parts.length == 1 ? List.of() : Stream.of(parts[1].split(",")).limit(parts[0].equals("doc") ? form.most : 1).toList();
    }

    private static boolean hasCycle(Map<String, Set<String>> state) {
        return state.keySet().stream().anyMatch(id -> above(state, id, new LinkedHashSet<>()).contains(id));
    }

    private static Set<String> above(Map<String, Set<String>> state, String id, Set<String> found) {
        state.getOrDefault(id, Set.of()).forEach(parent -> { if (found.add(parent)) { above(state, parent, found); } });
        return found;
    }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void relationsAreTheSameFromBothSides(Form form, boolean async) {
        Object[] types = {Folder.class, Drawer.class, form.type};
        List<String> differences = new ArrayList<>();
        (async ? TestFixture.createAsync(types) : TestFixture.create(types)).whenExecuting(fc -> {
            Map<String, Set<String>> state = new TreeMap<>();
            Map<Long, Map<String, Set<String>>> history = new LinkedHashMap<>();
            for (Change change : Change.values()) {
                if (change == Change.MOVE_TO_DRAWER && !form.drawers()) { continue; }
                Map<String, Set<String>> next = apply(form, state, change.steps);
                boolean refused = hasCycle(next);
                List<Object> updates = Stream.of(change.steps.split(" ")).map(step -> update(form, step)).toList();
                String actual = "accepted";
                try {
                    Fluxzero.assertAndApply(new All(updates));
                } catch (Throwable e) {
                    actual = e.getMessage();
                }
                if (refused ? !actual.equals("A folder cannot be placed below itself.") : !actual.equals("accepted")) {
                    differences.add(change + ": expected " + (refused ? "a refused cycle" : "accepted") + " but was " + actual);
                }
                if (!refused) { state = next; }
                compare(change + "", form, state, graph -> graph, differences);
                fc.cache().clear();
                compare(change + " rebuilt", form, state, graph -> graph, differences);
                history.put(Fluxzero.loadCurrentGraph("f3", Folder.class).stateIndex(), state);
            }
            history.forEach((index, earlier) -> compare("commit " + List.copyOf(history.keySet()).indexOf(index), form, earlier,
                                                        graph -> graph.atStateIndex(index), differences));
        }).expectNoErrors();
        assertEquals("", String.join("\n", differences));
    }

    enum Commits {
        SEPARATE(0) { @Override void make(List<Object> updates) { updates.forEach(Fluxzero::assertAndApply); } },
        ONE(1) { @Override void make(List<Object> updates) { Fluxzero.assertAndApply(new All(updates)); } },
        STAGED(1) {
            @Override void make(List<Object> updates) {
                Graph<Team> team = Fluxzero.loadModel("team", Team.class).stageChanges();
                for (Object update : updates) { team = team.assertAndApply(update); }
                team.commit();
            }
        },
        SAME_GRAPH(0) {
            @Override void make(List<Object> updates) {
                Graph<Team> team = Fluxzero.loadModel("team", Team.class);
                for (Object update : updates) { team = team.assertAndApply(update); }
            }
        };

        /** The players that the team still has if it was deleted and created again. */
        final int players;

        Commits(int players) { this.players = players; }

        abstract void make(List<Object> updates);
    }

    static Stream<Arguments> commits() {
        return Stream.of(Commits.values()).flatMap(commits -> Stream.of(false, true).map(async -> Arguments.of(commits, async)));
    }

    /**
     * Deletion of a parent ends its relations with children that outlive it. It does not if one commit also creates the
     * parent again. What an update sees in that commit is what is stored.
     */
    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("commits")
    void aParentThatIsDeletedAndCreatedAgainKeepsItsChildrenInOneCommit(Commits commits, boolean async) {
        Object[] types = {Team.class, Player.class};
        (async ? TestFixture.createAsync(types) : TestFixture.create(types)).whenExecuting(fc -> {
            Fluxzero.assertAndApply(new PutTeam("team"));
            Fluxzero.assertAndApply(new PutPlayer("player", "team"));
            commits.make(List.of(new DeleteTeam("team"), new PutTeam("team"), new CountPlayers("team")));
            if (commits == Commits.ONE) {
                commits.make(List.of(new DeleteTeam("team"), new FindTeam("player"), new PutTeam("team"),
                                     new FindTeam("player"), new CountPlayers("team")));
            }
            for (int i = 0; i < 2; i++) {
                Graph<Team> team = Fluxzero.loadModel("team", Team.class);
                assertEquals(new Team("team", commits.players), team.get());
                assertEquals(commits.players, team.children(Player.class).size());
                Graph<Player> player = Fluxzero.loadModel("player", Player.class);
                assertEquals(commits.players, player.parents().size());
                assertEquals(commits == Commits.ONE ? "-+" : "", player.get().found());
                fc.cache().clear();
            }
        }).expectSuccessfulResult();
    }

    @Model record Team(@EntityId String teamId, int players) {}
    @Model record Player(@EntityId String playerId, @Parent(value = Team.class, deleteOnParentDeletion = false) String teamId, String found) {}
    record PutTeam(String teamId) { @Apply Team apply(@Nullable Team team) { return new Team(teamId, -1); } }
    record DeleteTeam(String teamId) { @Apply Team apply(Team team) { return null; } }
    record PutPlayer(String playerId, String teamId) { @Apply Player apply() { return new Player(playerId, teamId, ""); } }
    record CountPlayers(String teamId) { @Apply Team apply(Graph<Team> team) { return new Team(teamId, team.children(Player.class).size()); } }
    record FindTeam(String playerId) {
        @Apply Player apply(Player player, @Nullable Team team) {
            return new Player(playerId, player.teamId(), player.found() + (team == null ? "-" : "+"));
        }
    }

    private static Object update(Form form, String step) {
        String id = step.startsWith("-") ? step.substring(1) : step.split(":")[0];
        boolean delete = step.startsWith("-");
        return switch (id.charAt(0)) {
            case 'f' -> delete ? new DeleteFolder(new FolderId(id))
                    : new PutFolder(new FolderId(id), places(form, step).stream().findFirst().map(FolderId::new).orElse(null));
            case 'd' -> id.equals("doc") ? delete ? form.delete.apply(id) : form.put.apply(id, places(form, step)) : new PutDrawer(new DrawerId(id));
            default -> throw new IllegalArgumentException(step);
        };
    }

    private static void compare(String moment, Form form, Map<String, Set<String>> state, Function<Graph<?>, Graph<?>> view, List<String> differences) {
        for (String id : List.of("f1", "f2", "f3", "d1", "doc")) {
            Class<?> type = id.equals("doc") ? form.type : id.startsWith("f") ? Folder.class : Drawer.class;
            if (type == Drawer.class && !form.drawers()) { continue; }
            Map<String, List<String>> expected = new LinkedHashMap<>(), actual = new LinkedHashMap<>();
            expected.put("exists", List.of(state.containsKey(id) + ""));
            expected.put("parents", state.getOrDefault(id, Set.of()).stream().sorted().toList());
            expected.put("children", state.keySet().stream().filter(child -> state.get(child).contains(id)).toList());
            expected.put("descendants", state.keySet().stream().filter(child -> above(state, child, new LinkedHashSet<>()).contains(id)).toList());
            expected.put("ancestors", above(state, id, new LinkedHashSet<>()).stream().filter(state::containsKey).sorted().toList());
            List<String> folders = state.getOrDefault(id, Set.of()).stream().filter(parent -> parent.startsWith("f")).sorted().toList();
            expected.put("folder", folders.size() > 1 ? List.of("refused") : folders);
            try {
                Graph<?> graph = view.apply(Fluxzero.loadModel(id, type));
                actual.put("exists", List.of(graph.isPresent() + ""));
                actual.put("parents", ids(graph.parents()));
                actual.put("children", ids(graph.children()));
                actual.put("descendants", ids(graph.stream().skip(1).toList()));
                actual.put("ancestors", ids(ancestors(graph).toList()));
                actual.put("folder", folder(graph));
            } catch (Throwable e) {
                actual.put("error", List.of(e.toString().lines().findFirst().orElse("")));
            }
            if (!expected.equals(actual)) { differences.add("%s %s: expected %s but was %s".formatted(moment, id, expected, actual)); }
        }
    }

    /** The only folder that a Model is in: that question has no answer if there are more. */
    private static List<String> folder(Graph<?> graph) {
        try {
            return graph.parent(Folder.class).map(folder -> List.of(folder.id().toString())).orElse(List.of());
        } catch (IllegalStateException e) {
            return List.of("refused");
        }
    }

    private static Stream<Graph<?>> ancestors(Graph<?> graph) {
        return graph.parents().stream().flatMap(parent -> Stream.concat(Stream.of(parent), ancestors(parent)));
    }

    /** A Model in two places is found once for each of them. */
    private static List<String> ids(List<? extends Graph<?>> graphs) {
        return graphs.stream().filter(Graph::isPresent).map(graph -> graph.id().toString()).distinct().sorted().toList();
    }

    private static String at(List<String> places, int index) { return index < places.size() ? places.get(index) : null; }

    /** With several types of parents the ID has to tell which type it is. */
    private static Id<?> typedId(String id) { return id.startsWith("f") ? new FolderId(id) : new DrawerId(id); }

    static class FolderId extends Id<Folder> { public FolderId(String id) { super(id); } }
    static class DrawerId extends Id<Drawer> { public DrawerId(String id) { super(id); } }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    @Model interface Place { @EntityId Id<? extends Place> placeId(); }

    @Model record Folder(@EntityId FolderId placeId, @Parent FolderId folderId) implements Place {}
    record PutFolder(FolderId placeId, FolderId folderId) { @Apply Folder apply(@Nullable Folder folder) { return new Folder(placeId, folderId); } }
    record DeleteFolder(FolderId placeId) { @Apply Folder apply(Folder folder) { return null; } }

    @Model record Drawer(@EntityId DrawerId placeId) implements Place {}
    record PutDrawer(DrawerId placeId) { @Apply Drawer apply(@Nullable Drawer drawer) { return new Drawer(placeId); } }

    @Model record Collected(@EntityId String docId, @Parent(Folder.class) List<String> placeIds) {}
    record PutCollected(String docId, List<String> placeIds) { @Apply Collected apply(@Nullable Collected doc) { return new Collected(docId, placeIds); } }
    record DeleteCollected(String docId) { @Apply Collected apply(Collected doc) { return null; } }

    @Model record Linked(@EntityId String docId, @Parent(value = Folder.class, deleteOnParentDeletion = false) List<String> placeIds) {}
    record PutLinked(String docId, List<String> placeIds) { @Apply Linked apply(@Nullable Linked doc) { return new Linked(docId, placeIds); } }
    record DeleteLinked(String docId) { @Apply Linked apply(Linked doc) { return null; } }

    @Model record Twice(@EntityId String docId, @Parent(value = Folder.class, pathInParent = "first") String firstId, @Parent(value = Folder.class, pathInParent = "second") String secondId) {}
    record PutTwice(String docId, String firstId, String secondId) { @Apply Twice apply(@Nullable Twice doc) { return new Twice(docId, firstId, secondId); } }
    record DeleteTwice(String docId) { @Apply Twice apply(Twice doc) { return null; } }

    @Model record Either(@EntityId String docId, @Parent(types = {Folder.class, Drawer.class}) Id<?> placeId) {}
    record PutEither(String docId, @Parent(types = {Folder.class, Drawer.class}) Id<?> placeId) { @Apply Either apply(@Nullable Either doc) { return new Either(docId, placeId); } }
    record DeleteEither(String docId) { @Apply Either apply(Either doc) { return null; } }

    @Model record InPlace(@EntityId String docId, @Parent(Place.class) String placeId) {}
    record PutInPlace(String docId, String placeId) { @Apply InPlace apply(@Nullable InPlace doc) { return new InPlace(docId, placeId); } }
    record DeleteInPlace(String docId) { @Apply InPlace apply(InPlace doc) { return null; } }

    @Model record EveryPlace(@EntityId String docId, @Parent(types = {Folder.class, Drawer.class}) List<? extends Id<?>> placeIds) {}
    record PutEveryPlace(String docId, @Parent(types = {Folder.class, Drawer.class}) List<? extends Id<?>> placeIds) { @Apply EveryPlace apply(@Nullable EveryPlace doc) { return new EveryPlace(docId, placeIds); } }
    record DeleteEveryPlace(String docId) { @Apply EveryPlace apply(EveryPlace doc) { return null; } }
}
