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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What happens to a Model that does not exist, exists or was deleted, when it is created, changed, left unchanged or
 * deleted: which value it has, which earlier values, what is refused and which events are published. This is the same
 * for every way to make the update, and depends only on how the Model is stored and published.
 * <p>
 * To cover another kind of Model, update, state or route, add it to the enum: all combinations with it are then made.
 */
class ModelLifecycleMatrixTest {

    enum Kind {
        EVENTS(Events.class),
        DOCUMENTS(Documents.class),
        BOTH(Both.class),
        SNAPSHOTS(Snapshots.class),
        NOT_CACHED(NotCached.class),
        ALWAYS(Always.class),
        STORE_ONLY(StoreOnly.class),
        UNSTORABLE(Unstorable.class),
        UNPUBLISHED(Unpublished.class),
        PUBLISHED_DOCUMENTS(PublishedDocuments.class),
        SILENT_DOCUMENTS(SilentDocuments.class);

        final Class<? extends Thing> type;

        Kind(Class<? extends Thing> type) { this.type = type; }

        /** Whether a change can be read back. An event-sourced Model needs its events for that. */
        boolean canChange() { return this != UNSTORABLE && this != UNPUBLISHED; }

        boolean keepsHistory() { return !name().contains("DOCUMENTS"); }

        boolean publishes(boolean changed) {
            return this != STORE_ONLY && this != UNPUBLISHED && this != SILENT_DOCUMENTS && (changed || this == ALWAYS);
        }
    }

    enum Update {
        CREATE, PUT, CHANGE, KEEP, DELETE, FORBIDDEN;

        Object payload(String id) {
            return switch (this) {
                case CREATE -> new Create(id);
                case PUT -> new Put(id);
                case CHANGE -> new Change(id);
                case KEEP -> new Keep(id);
                case DELETE -> new Delete(id);
                case FORBIDDEN -> new Forbidden(id);
            };
        }
    }

    /** What happened to the Model before. */
    enum Before {
        NOTHING, CREATED(Update.CREATE), CHANGED(Update.CREATE, Update.CHANGE), DELETED(Update.CREATE, Update.DELETE),
        CREATED_AGAIN(Update.CREATE, Update.DELETE, Update.CREATE);

        final List<Update> updates;

        Before(Update... updates) { this.updates = Arrays.asList(updates); }
    }

    enum Route {
        DIRECT, COMMAND, GRAPH, STAGED, ADDED;

        void apply(Class<? extends Thing> type, String id, Object update) {
            switch (this) {
                case DIRECT -> Fluxzero.assertAndApply(update);
                case COMMAND -> Fluxzero.sendCommandAndWait(update);
                case GRAPH -> Fluxzero.loadModel(id, type).assertAndApply(update);
                case STAGED -> Fluxzero.loadModel(id, type).stageChanges().assertAndApply(update).commit();
                case ADDED -> Fluxzero.assertAndApply(new Added(id, List.of(update)));
            }
        }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(false, true).map(async -> Arguments.of(kind, async)));
    }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void everyRouteHasTheSameOutcome(Kind kind, boolean async) {
        Map<String, List<String>> published = new ConcurrentHashMap<>();
        Object handler = new Object() {
            @HandleEvent void on(Action event) {
                published.computeIfAbsent(event.thingId(), id -> new CopyOnWriteArrayList<>()).add(event.toString());
            }
        };
        TestFixture fixture = async ? TestFixture.createAsync(kind.type, handler) : TestFixture.create(kind.type, handler);
        Expected expected = new Expected(kind);
        fixture.whenExecuting(fc -> {
            for (Route route : Route.values()) {
                for (Before before : Before.values()) {
                    for (Update update : Update.values()) {
                        String id = (route + "-" + before + "-" + update).toLowerCase();
                        before.updates.forEach(earlier -> expected.apply(Route.DIRECT, earlier, id));
                        expected.apply(route, update, id);
                        expected.check("cached", id);
                    }
                }
            }
            fc.cache().clear();
            expected.histories.keySet().forEach(id -> expected.check("rebuilt", id));
        }).expectThat(fc -> expected.published.forEach((id, events) -> expected.compare(
                "published", id, events, published.getOrDefault(id, List.of()))));
        assertEquals("", String.join("\n", expected.differences));
    }

    /** What must happen, computed without Fluxzero. */
    static class Expected {
        final Kind kind;
        /** The values of each Model, newest first. A value is null when the Model was deleted. */
        final Map<String, List<Integer>> histories = new LinkedHashMap<>();
        final Map<String, List<String>> published = new LinkedHashMap<>();
        final List<String> differences = new ArrayList<>();

        Expected(Kind kind) { this.kind = kind; }

        void apply(Route route, Update update, String id) {
            List<Integer> history = histories.computeIfAbsent(id, i -> new ArrayList<>());
            List<String> events = published.computeIfAbsent(id, i -> new ArrayList<>());
            Integer current = history.isEmpty() ? null : history.getFirst();
            Object payload = update.payload(id);
            String wanted = outcome(update, current);
            // That the Model cannot be stored is a mistake in its declaration, and not something that a rule forbids.
            compare("assertLegal " + update, id, wanted.equals("cannot be stored") ? "accepted" : wanted,
                    attempt(() -> Fluxzero.assertLegal(payload)));
            compare(route + " " + update, id, wanted, attempt(() -> route.apply(kind.type, id, payload)));
            if (wanted.equals("accepted")) {
                Integer next = next(update, current);
                boolean changed = !Objects.equals(current, next);
                if (changed || kind == Kind.ALWAYS) { history.addFirst(next); }
                if (kind.publishes(changed)) { events.add(payload.toString()); }
            }
        }

        private Integer next(Update update, Integer current) {
            return switch (update) {
                case CREATE -> 1;
                case PUT -> 7;
                case CHANGE -> current + 1;
                case DELETE -> null;
                case KEEP, FORBIDDEN -> current;
            };
        }

        private String outcome(Update update, Integer current) {
            String refused = switch (update) {
                case FORBIDDEN -> "forbidden";
                case CREATE -> current == null ? null : "Already exists.";
                case PUT -> null;
                case CHANGE, KEEP, DELETE -> current == null ? Entity.NOT_FOUND_EXCEPTION.getMessage() : null;
            };
            return refused != null ? refused
                    : kind.canChange() || Objects.equals(next(update, current), current) ? "accepted" : "cannot be stored";
        }

        private static String attempt(Runnable action) {
            try {
                action.run();
                return "accepted";
            } catch (IllegalCommandException e) {
                return e.getMessage();
            } catch (TechnicalException e) {
                // The sender of a command is not told about a mistake in the application.
                return "cannot be stored";
            } catch (Throwable e) {
                return e.toString().contains("cannot change through") ? "cannot be stored" : e.toString();
            }
        }

        void check(String moment, String id) {
            List<Integer> history = histories.get(id);
            try {
                Graph<? extends Thing> graph = Fluxzero.loadModel(id, kind.type);
                compare(moment, id, history.isEmpty() ? null : history.getFirst(), number(graph.get()));
                if (kind.keepsHistory()) {
                    List<Integer> actual = new ArrayList<>();
                    graph.revisions().forEach(revision -> actual.add(number(revision.get())));
                    compare(moment + " history", id, history, actual);
                }
            } catch (Throwable e) {
                compare(moment, id, history, e);
            }
        }

        private static Integer number(Thing thing) { return thing == null ? null : thing.number(); }

        void compare(String moment, String id, Object wanted, Object actual) {
            if (!Objects.equals(wanted, actual)) {
                differences.add("%s %s: expected %s but was %s".formatted(id, moment, wanted, actual));
            }
        }
    }

    interface Thing {
        String thingId();
        int number();
    }

    interface Action { String thingId(); }
    record Create(String thingId) implements Action {}
    record Put(String thingId) implements Action {}
    record Change(String thingId) implements Action {}
    record Keep(String thingId) implements Action {}
    record Delete(String thingId) implements Action {}
    record Forbidden(String thingId) implements Action {
        @AssertLegal void check() { throw new IllegalCommandException("forbidden"); }
    }
    record Added(String thingId, List<Object> updates) {
        @InterceptApply List<Object> add() { return updates; }
    }

    @Model
    record Events(@EntityId String thingId, int number) implements Thing {
        @Apply Events change(Change update) { return new Events(thingId, number + 1); }
        @Apply Events keep(Keep update) { return new Events(thingId, number); }
        @Apply Events delete(Delete update) { return null; }
        @Apply static Events create(Create update) { return new Events(update.thingId(), 1); }
        @Apply static Events put(Put update, @Nullable Events current) { return new Events(update.thingId(), 7); }
        @Apply static Events apply(Forbidden update, @Nullable Events current) { return new Events(update.thingId(), 9); }
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Documents(@EntityId String thingId, int number) implements Thing {
        @Apply Documents change(Change update) { return new Documents(thingId, number + 1); }
        @Apply Documents keep(Keep update) { return new Documents(thingId, number); }
        @Apply Documents delete(Delete update) { return null; }
        @Apply static Documents create(Create update) { return new Documents(update.thingId(), 1); }
        @Apply static Documents put(Put update, @Nullable Documents current) { return new Documents(update.thingId(), 7); }
        @Apply static Documents apply(Forbidden update, @Nullable Documents current) { return new Documents(update.thingId(), 9); }
    }

    @Model(persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    record Both(@EntityId String thingId, int number) implements Thing {
        @Apply Both change(Change update) { return new Both(thingId, number + 1); }
        @Apply Both keep(Keep update) { return new Both(thingId, number); }
        @Apply Both delete(Delete update) { return null; }
        @Apply static Both create(Create update) { return new Both(update.thingId(), 1); }
        @Apply static Both put(Put update, @Nullable Both current) { return new Both(update.thingId(), 7); }
        @Apply static Both apply(Forbidden update, @Nullable Both current) { return new Both(update.thingId(), 9); }
    }

    @Model(snapshotPeriod = 2)
    record Snapshots(@EntityId String thingId, int number) implements Thing {
        @Apply Snapshots change(Change update) { return new Snapshots(thingId, number + 1); }
        @Apply Snapshots keep(Keep update) { return new Snapshots(thingId, number); }
        @Apply Snapshots delete(Delete update) { return null; }
        @Apply static Snapshots create(Create update) { return new Snapshots(update.thingId(), 1); }
        @Apply static Snapshots put(Put update, @Nullable Snapshots current) { return new Snapshots(update.thingId(), 7); }
        @Apply static Snapshots apply(Forbidden update, @Nullable Snapshots current) { return new Snapshots(update.thingId(), 9); }
    }

    @Model(cached = false)
    record NotCached(@EntityId String thingId, int number) implements Thing {
        @Apply NotCached change(Change update) { return new NotCached(thingId, number + 1); }
        @Apply NotCached keep(Keep update) { return new NotCached(thingId, number); }
        @Apply NotCached delete(Delete update) { return null; }
        @Apply static NotCached create(Create update) { return new NotCached(update.thingId(), 1); }
        @Apply static NotCached put(Put update, @Nullable NotCached current) { return new NotCached(update.thingId(), 7); }
        @Apply static NotCached apply(Forbidden update, @Nullable NotCached current) { return new NotCached(update.thingId(), 9); }
    }

    @Model(eventPublication = EventPublication.ALWAYS)
    record Always(@EntityId String thingId, int number) implements Thing {
        @Apply Always change(Change update) { return new Always(thingId, number + 1); }
        @Apply Always keep(Keep update) { return new Always(thingId, number); }
        @Apply Always delete(Delete update) { return null; }
        @Apply static Always create(Create update) { return new Always(update.thingId(), 1); }
        @Apply static Always put(Put update, @Nullable Always current) { return new Always(update.thingId(), 7); }
        @Apply static Always apply(Forbidden update, @Nullable Always current) { return new Always(update.thingId(), 9); }
    }

    @Model(publicationStrategy = EventPublicationStrategy.STORE_ONLY)
    record StoreOnly(@EntityId String thingId, int number) implements Thing {
        @Apply StoreOnly change(Change update) { return new StoreOnly(thingId, number + 1); }
        @Apply StoreOnly keep(Keep update) { return new StoreOnly(thingId, number); }
        @Apply StoreOnly delete(Delete update) { return null; }
        @Apply static StoreOnly create(Create update) { return new StoreOnly(update.thingId(), 1); }
        @Apply static StoreOnly put(Put update, @Nullable StoreOnly current) { return new StoreOnly(update.thingId(), 7); }
        @Apply static StoreOnly apply(Forbidden update, @Nullable StoreOnly current) { return new StoreOnly(update.thingId(), 9); }
    }

    @Model(publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record Unstorable(@EntityId String thingId, int number) implements Thing {
        @Apply Unstorable change(Change update) { return new Unstorable(thingId, number + 1); }
        @Apply Unstorable keep(Keep update) { return new Unstorable(thingId, number); }
        @Apply Unstorable delete(Delete update) { return null; }
        @Apply static Unstorable create(Create update) { return new Unstorable(update.thingId(), 1); }
        @Apply static Unstorable put(Put update, @Nullable Unstorable current) { return new Unstorable(update.thingId(), 7); }
        @Apply static Unstorable apply(Forbidden update, @Nullable Unstorable current) { return new Unstorable(update.thingId(), 9); }
    }

    @Model(eventPublication = EventPublication.NEVER)
    record Unpublished(@EntityId String thingId, int number) implements Thing {
        @Apply Unpublished change(Change update) { return new Unpublished(thingId, number + 1); }
        @Apply Unpublished keep(Keep update) { return new Unpublished(thingId, number); }
        @Apply Unpublished delete(Delete update) { return null; }
        @Apply static Unpublished create(Create update) { return new Unpublished(update.thingId(), 1); }
        @Apply static Unpublished put(Put update, @Nullable Unpublished current) { return new Unpublished(update.thingId(), 7); }
        @Apply static Unpublished apply(Forbidden update, @Nullable Unpublished current) { return new Unpublished(update.thingId(), 9); }
    }

    @Model(persistence = ModelPersistence.DOCUMENT, publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record PublishedDocuments(@EntityId String thingId, int number) implements Thing {
        @Apply PublishedDocuments change(Change update) { return new PublishedDocuments(thingId, number + 1); }
        @Apply PublishedDocuments keep(Keep update) { return new PublishedDocuments(thingId, number); }
        @Apply PublishedDocuments delete(Delete update) { return null; }
        @Apply static PublishedDocuments create(Create update) { return new PublishedDocuments(update.thingId(), 1); }
        @Apply static PublishedDocuments put(Put update, @Nullable PublishedDocuments current) { return new PublishedDocuments(update.thingId(), 7); }
        @Apply static PublishedDocuments apply(Forbidden update, @Nullable PublishedDocuments current) { return new PublishedDocuments(update.thingId(), 9); }
    }

    @Model(persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
    record SilentDocuments(@EntityId String thingId, int number) implements Thing {
        @Apply SilentDocuments change(Change update) { return new SilentDocuments(thingId, number + 1); }
        @Apply SilentDocuments keep(Keep update) { return new SilentDocuments(thingId, number); }
        @Apply SilentDocuments delete(Delete update) { return null; }
        @Apply static SilentDocuments create(Create update) { return new SilentDocuments(update.thingId(), 1); }
        @Apply static SilentDocuments put(Put update, @Nullable SilentDocuments current) { return new SilentDocuments(update.thingId(), 7); }
        @Apply static SilentDocuments apply(Forbidden update, @Nullable SilentDocuments current) { return new SilentDocuments(update.thingId(), 9); }
    }
}
