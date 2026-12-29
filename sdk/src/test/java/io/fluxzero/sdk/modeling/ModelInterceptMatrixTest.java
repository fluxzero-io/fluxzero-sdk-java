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
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An interceptor has the same effect wherever it is declared, whatever form its result has and however the update is made.
 * <p>
 * To cover another place, result or route, add it to the enum: all combinations with it are then made.
 */
class ModelInterceptMatrixTest {

    /** Where the interceptor is declared. */
    enum Place {
        PAYLOAD(ChangeSelf::new), PAYLOAD_INTERFACE(ChangeInherited::new), MODEL(ChangeByModel::new),
        MODEL_INTERFACE(ChangeByModelInterface::new), MEMBER(ChangeByMember::new);

        final BiFunction<String, Result, Object> update;

        Place(BiFunction<String, Result, Object> update) { this.update = update; }
    }

    /** What the interceptor returns. The update itself adds 1 to the item, and the other update adds 10. */
    enum Result {
        UNCHANGED(1, "Change") { @Override Object of(Object update, String id) { return update; } },
        OTHER_UPDATE(10, "AddTen") { @Override Object of(Object update, String id) { return new AddTen(id); } },
        NOTHING(0) { @Override Object of(Object update, String id) { return null; } },
        PRESENT_OPTIONAL(10, "AddTen") { @Override Object of(Object update, String id) { return Optional.of(new AddTen(id)); } },
        EMPTY_OPTIONAL(0) { @Override Object of(Object update, String id) { return Optional.empty(); } },
        LIST(11, "Change", "AddTen") { @Override Object of(Object update, String id) { return List.of(update, new AddTen(id)); } },
        STREAM(21, "AddTen", "Change", "AddTen") {
            @Override Object of(Object update, String id) { return Stream.of(new AddTen(id), update, new AddTen(id)); }
        },
        EMPTY_LIST(0) { @Override Object of(Object update, String id) { return List.of(); } },
        GRAPH(100, "Change") { @Override Object of(Object update, String id) { return add(id, 100); } },
        UPDATE_AND_GRAPH_OF_OTHER(1, "Change") {
            @Override Object of(Object update, String id) { return List.of(update, add(id + "-other", 100)); }
            @Override int other() { return 100; }
        },
        GRAPHS(100, "Change") {
            @Override Object of(Object update, String id) { return List.of(add(id, 100), add(id + "-other", 200)); }
            @Override int other() { return 200; }
        },
        TRANSFORMED_AGAIN(10, "AddTen") { @Override Object of(Object update, String id) { return new Replaced(id); } },
        FAILURE(0) { @Override Object of(Object update, String id) { throw new IllegalArgumentException("Failed"); } };

        final int added;
        final List<String> events;

        Result(int added, String... events) {
            this.added = added;
            this.events = List.of(events);
        }

        abstract Object of(Object update, String id);

        /** What is added to the other item. */
        int other() { return 0; }

        private static Graph<Item> add(String id, int number) { return Fluxzero.loadModel(id, Item.class).update(item -> item.plus(number)); }
    }

    enum Route {
        DIRECT, COMMAND, GRAPH, STAGED, ADDED, ONLY_CHECKED, ONLY_CHECKED_ON_GRAPH;

        void apply(String id, Object update) {
            switch (this) {
                case DIRECT -> Fluxzero.assertAndApply(update);
                case COMMAND -> Fluxzero.sendCommandAndWait(update);
                case GRAPH -> Fluxzero.loadModel(id, Item.class).assertAndApply(update);
                case STAGED -> Fluxzero.loadModel(id, Item.class).stageChanges().assertAndApply(update).commit();
                case ADDED -> Fluxzero.assertAndApply(new Added(List.of(update)));
                case ONLY_CHECKED -> Fluxzero.assertLegal(update);
                case ONLY_CHECKED_ON_GRAPH -> Fluxzero.loadModel(id, Item.class).assertLegal(update);
            }
        }

        boolean stores() { return !name().startsWith("ONLY"); }
    }

    static Stream<Arguments> settings() { return Stream.of(false, true).map(Arguments::of); }

    /** The names of the published events, for each item. */
    static final Map<String, List<String>> published = new ConcurrentHashMap<>();

    @ParameterizedTest(name = "async={0}")
    @MethodSource("settings")
    void everyResultHasTheSameEffect(boolean async) {
        published.clear();
        Map<String, Integer> expected = new LinkedHashMap<>();
        Map<String, List<String>> expectedEvents = new LinkedHashMap<>();
        List<String> differences = new ArrayList<>();
        Object[] handlers = {Item.class, new EventHandler()};
        (async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers)).whenExecuting(fc -> {
            for (Place place : Place.values()) {
                for (Result result : Result.values()) {
                    for (Route route : Route.values()) {
                        String id = place + "-" + result + "-" + route;
                        Fluxzero.assertAndApply(new Create(id));
                        Fluxzero.assertAndApply(new Create(id + "-other"));
                        expected.put(id, route.stores() ? result.added : 0);
                        expected.put(id + "-other", route.stores() ? result.other() : 0);
                        expectedEvents.put(id, route.stores() ? result.events : List.of());
                        String wanted = result == Result.FAILURE ? "failed" : "accepted", actual = "accepted";
                        try {
                            route.apply(id, place.update.apply(id, result));
                        } catch (Throwable e) {
                            actual = "Failed".equals(e.getMessage()) || route == Route.COMMAND ? "failed" : e.toString().lines().findFirst().orElse("");
                        }
                        if (!wanted.equals(actual)) { differences.add(id + ": expected " + wanted + " but was " + actual); }
                    }
                }
            }
        }).expectThat(fc -> {
            compare("cached", expected, differences);
            fc.cache().clear();
            compare("rebuilt", expected, differences);
            expectedEvents.forEach((id, wanted) -> {
                List<String> actual = published.getOrDefault(id, List.of());
                if (!wanted.equals(actual)) { differences.add("%s events: expected %s but was %s".formatted(id, wanted, actual)); }
            });
        });
        assertEquals("", String.join("\n", differences));
    }

    /** The event is published, also if the Graph that the interceptor returns has the same value as before. */
    @ParameterizedTest(name = "async={0}")
    @MethodSource("settings")
    void anEventWithoutAChangeCanBeHandled(boolean async) {
        Object[] handlers = {Setting.class, new SettingHandler()};
        (async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers))
                .givenCommands(new PutSetting("setting", 1))
                .whenCommand(new SetAgain("setting", 1)).expectEvents(new Handled(1))
                .andThen().whenCommand(new SetAgain("setting", 2)).expectEvents(new Handled(2));
    }

    @Model(persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.ALWAYS,
            publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY) record Setting(@EntityId String settingId, int number) {}
    record PutSetting(String settingId, int number) { @Apply Setting apply() { return new Setting(settingId, number); } }
    record SetAgain(String settingId, int number) {
        @InterceptApply Graph<Setting> intercept(Graph<Setting> setting) { return setting.update(s -> new Setting(settingId, number)); }
    }
    record Handled(int number) {}
    static class SettingHandler {
        @HandleEvent void on(SetAgain event) {
            Fluxzero.publishEvent(new Handled(Fluxzero.loadModel(event.settingId(), Setting.class).get().number()));
        }
    }

    private static void compare(String moment, Map<String, Integer> expected, List<String> differences) {
        expected.forEach((id, wanted) -> {
            Object actual;
            try {
                actual = Fluxzero.loadModel(id, Item.class).get().number();
            } catch (Throwable e) {
                actual = e.toString().lines().findFirst().orElse("");
            }
            if (!wanted.equals(actual)) { differences.add("%s %s: expected %s but was %s".formatted(id, moment, wanted, actual)); }
        });
    }

    static class EventHandler {
        @HandleEvent void on(Change event) { add(event.itemId(), "Change"); }
        @HandleEvent void on(AddTen event) { add(event.itemId(), "AddTen"); }
        private static void add(String id, String name) { published.computeIfAbsent(id, key -> new CopyOnWriteArrayList<>()).add(name); }
    }

    /** An update that adds 1, unless its interceptor returns something else. */
    interface Change {
        String itemId();
        Result result();
        default Object intercepted() { return result().of(this, itemId()); }
    }

    interface InterceptedChange extends Change { @InterceptApply default Object intercept() { return intercepted(); } }

    interface Thing {
        @InterceptApply default Object intercept(ChangeByModelInterface update) { return update.intercepted(); }
    }

    @Model record Item(@EntityId String itemId, int number, @Member Part part) implements Thing {
        Item plus(int added) { return new Item(itemId, number + added, part); }
        @InterceptApply Object intercept(ChangeByModel update) { return update.intercepted(); }
    }

    record Part(@EntityId String partId) { @InterceptApply Object intercept(ChangeByMember update) { return update.intercepted(); } }

    record Create(String itemId) { @Apply Item apply() { return new Item(itemId, 0, new Part(itemId + "-part")); } }

    record Added(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    record AddTen(String itemId) { @Apply Item apply(Item item) { return item.plus(10); } }

    record Replaced(String itemId) { @InterceptApply AddTen intercept() { return new AddTen(itemId); } }

    record ChangeSelf(String itemId, Result result) implements Change {
        @InterceptApply Object intercept() { return intercepted(); }
        @Apply Item apply(Item item) { return item.plus(1); }
    }

    record ChangeInherited(String itemId, Result result) implements InterceptedChange { @Apply Item apply(Item item) { return item.plus(1); } }

    record ChangeByModel(String itemId, Result result) implements Change { @Apply Item apply(Item item) { return item.plus(1); } }

    record ChangeByModelInterface(String itemId, Result result) implements Change { @Apply Item apply(Item item) { return item.plus(1); } }

    record ChangeByMember(String itemId, String partId, Result result) implements Change {
        ChangeByMember(String itemId, Result result) { this(itemId, itemId + "-part", result); }
        @Apply Item apply(Item item) { return item.plus(1); }
    }
}
