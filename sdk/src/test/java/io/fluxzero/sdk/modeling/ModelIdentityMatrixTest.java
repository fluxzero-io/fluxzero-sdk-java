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
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every way to find a Model gives the same one, for every form that an ID can have. Next to their ID the Models have a
 * label, which is an {@link Alias}. It always finds the Model that has it now, also when it had another one before.
 * <p>
 * To cover another form, change or way to find a Model, add it to the enum: all combinations with it are then made.
 */
class ModelIdentityMatrixTest {

    /** A Model with a key, that lives in a house. */
    interface Thing {
        String keyText();
        String houseId();
        String label();
        int number();

        default String text() { return "%s in %s, %s, %s".formatted(keyText(), houseId(), label(), number()); }
    }

    /** How the ID of a Model is formed. */
    enum Kind {
        TEXT(Text.class, (key, house, label, number) -> new PutText(key, house, label, number), place -> new DeleteText(place.key),
             place -> new SeeText(place.key), place -> new CheckText(place.key)),
        TYPED(Typed.class, (key, house, label, number) -> new PutTyped(new TypedId(key), house, label, number), place -> new DeleteTyped(new TypedId(place.key)),
             place -> new SeeTyped(new TypedId(place.key)), place -> new CheckTyped(new TypedId(place.key))),
        PREFIXED(Prefixed.class, (key, house, label, number) -> new PutPrefixed(new PrefixedId(key), house, label, number), place -> new DeletePrefixed(new PrefixedId(place.key)),
             place -> new SeePrefixed(new PrefixedId(place.key)), place -> new CheckPrefixed(new PrefixedId(place.key))),
        AFFIXED(Affixed.class, (key, house, label, number) -> new PutAffixed(key, house, label, number), place -> new DeleteAffixed(place.key),
             place -> new SeeAffixed(place.key), place -> new CheckAffixed(place.key)),
        SCOPED(Scoped.class, (key, house, label, number) -> new PutScoped(key, house, label, number), place -> new DeleteScoped(place.key, place.house),
             place -> new SeeScoped(place.key, place.house), place -> new CheckScoped(place.key, place.house)),
        COMPANION(Companion.class, (key, house, label, number) -> new PutCompanion(house, label, number), place -> new DeleteCompanion(place.house),
             place -> new SeeCompanion(place.house), place -> new CheckCompanion(place.house)),
        TEXT_DOCUMENT(TextDocument.class, (key, house, label, number) -> new PutTextDocument(key, house, label, number), place -> new DeleteTextDocument(place.key),
             place -> new SeeTextDocument(place.key), place -> new CheckTextDocument(place.key)),
        TYPED_DOCUMENT(TypedDocument.class, (key, house, label, number) -> new PutTypedDocument(new TypedDocumentId(key), house, label, number), place -> new DeleteTypedDocument(new TypedDocumentId(place.key)),
             place -> new SeeTypedDocument(new TypedDocumentId(place.key)), place -> new CheckTypedDocument(new TypedDocumentId(place.key))),
        PREFIXED_DOCUMENT(PrefixedDocument.class, (key, house, label, number) -> new PutPrefixedDocument(new PrefixedDocumentId(key), house, label, number), place -> new DeletePrefixedDocument(new PrefixedDocumentId(place.key)),
             place -> new SeePrefixedDocument(new PrefixedDocumentId(place.key)), place -> new CheckPrefixedDocument(new PrefixedDocumentId(place.key))),
        AFFIXED_DOCUMENT(AffixedDocument.class, (key, house, label, number) -> new PutAffixedDocument(key, house, label, number), place -> new DeleteAffixedDocument(place.key),
             place -> new SeeAffixedDocument(place.key), place -> new CheckAffixedDocument(place.key)),
        SCOPED_DOCUMENT(ScopedDocument.class, (key, house, label, number) -> new PutScopedDocument(key, house, label, number), place -> new DeleteScopedDocument(place.key, place.house),
             place -> new SeeScopedDocument(place.key, place.house), place -> new CheckScopedDocument(place.key, place.house)),
        COMPANION_DOCUMENT(CompanionDocument.class, (key, house, label, number) -> new PutCompanionDocument(house, label, number), place -> new DeleteCompanionDocument(place.house),
             place -> new SeeCompanionDocument(place.house), place -> new CheckCompanionDocument(place.house));

        final Class<? extends Thing> type;
        final PutFactory put;
        final Function<Place, Object> delete, see, check;

        Kind(Class<? extends Thing> type, PutFactory put, Function<Place, Object> delete, Function<Place, Object> see,
             Function<Place, Object> check) {
            this.type = type;
            this.put = put;
            this.delete = delete;
            this.see = see;
            this.check = check;
        }

        boolean isScoped() { return name().startsWith("SCOPED"); }

        boolean isCompanion() { return name().startsWith("COMPANION"); }

        /** What tells Models of this kind apart. */
        String identity(Place place) {
            return isScoped() ? place.house + "/" + place.key : isCompanion() ? place.house : place.key;
        }

        /** The ID that a load method gets. */
        Object id(String key) {
            return switch (this) {
                case TYPED -> new TypedId(key);
                case PREFIXED -> new PrefixedId(key);
                case TYPED_DOCUMENT -> new TypedDocumentId(key);
                case PREFIXED_DOCUMENT -> new PrefixedDocumentId(key);
                default -> key;
            };
        }

        /** A key says nothing without the parent that is part of the ID, so a label must then be given as it is stored. */
        Object byLabel(String label) { return Fluxzero.loadModel("tag-" + label, type, !isScoped()).get(); }

        Graph<? extends Thing> load(Place place) {
            return isScoped() ? Fluxzero.loadGraph(place.house, House.class, place.key, type)
                    : Fluxzero.loadModel(isCompanion() ? place.house : id(place.key), type);
        }
    }

    interface PutFactory { Object create(String key, String houseId, String label, int number); }

    record Place(String house, String key) {}

    /** How a Model is found. */
    enum Way {
        BY_KEY {
            @Override Object find(Kind kind, Place place, Thing expected) { return kind.load(place).get(); }
        },
        BY_WHOLE_ID {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return Fluxzero.loadModel(kind.load(place).id(), kind.type, false).get();
            }
        },
        TOGETHER {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return Fluxzero.loadModels(List.of(kind.load(place).id()), kind.type, false).getFirst().get();
            }
        },
        CURRENT {
            @Override Object find(Kind kind, Place place, Thing expected) { return kind.load(place).current().get(); }
        },
        BY_LABEL {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return expected == null || expected.label() == null ? expected
                        : kind.byLabel(expected.label());
            }
        },
        CHILD_OF_HOUSE {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return Stream.of("h1", "h2").flatMap(house -> Fluxzero.loadModel(house, House.class).childModels(kind.type).stream())
                        .filter(thing -> kind.identity(new Place(thing.houseId(), thing.keyText())).equals(kind.identity(place)))
                        .reduce((a, b) -> { throw new IllegalStateException("Found twice"); }).orElse(null);
            }
        },
        FOUND_IN_HOUSE {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return Fluxzero.loadModel(expected == null ? place.house : expected.houseId(), House.class)
                        .find(kind.isCompanion() ? place.house : kind.id(place.key), kind.type).map(Graph::get).orElse(null);
            }
        },
        FOUND_IN_HOUSE_BY_LABEL {
            @Override Object find(Kind kind, Place place, Thing expected) {
                return expected == null || expected.label() == null ? expected : Fluxzero.loadModel(expected.houseId(), House.class)
                        .find("tag-" + expected.label(), kind.type).map(Graph::get).orElse(null);
            }
        },
        HANDLER_PARAMETER {
            @Override Object find(Kind kind, Place place, Thing expected) { return Fluxzero.queryAndWait(kind.see.apply(place)); }
        },
        RULE_PARAMETER {
            @Override Object find(Kind kind, Place place, Thing expected) {
                try {
                    Fluxzero.assertLegal(kind.check.apply(place));
                    return "not checked";
                } catch (IllegalCommandException e) {
                    return e.getMessage();
                }
            }
        };

        /** Returns the Model or a text that describes it. */
        abstract Object find(Kind kind, Place place, Thing expected);
    }

    record Entry(String place, String label, int number) {
        Place at() { return new Place("h" + place.charAt(1), place.substring(2)); }
    }

    /** Changes of one commit. The place "h1x" is key x in house h1. The number 0 deletes. */
    enum Change {
        CREATE(new Entry("h1x", "red", 1)),
        CREATE_OTHER(new Entry("h2y", "blue", 1)),
        CHANGE(new Entry("h1x", "red", 2)),
        CHANGE_LABEL(new Entry("h1x", "green", 3)),
        TAKE_RELEASED_LABEL(new Entry("h2y", "red", 2)),
        CHANGE_LABEL_AND_TAKE_IT_IN_ONE_COMMIT(new Entry("h2y", "pink", 3), new Entry("h1x", "red", 4)),
        REMOVE_LABEL(new Entry("h1x", null, 5)),
        GIVE_LABEL_AGAIN(new Entry("h1x", "green", 6)),
        MOVE(new Entry("h2x", "white", 7)),
        DELETE(new Entry("h2y", null, 0)),
        TAKE_LABEL_OF_DELETED(new Entry("h2x", "pink", 8)),
        CREATE_AGAIN(new Entry("h2y", "blue", 9)),
        CHANGE_AGAIN(new Entry("h2y", "black", 10)),
        DELETE_AND_TAKE_LABEL_IN_ONE_COMMIT(new Entry("h2y", null, 0), new Entry("h2x", "black", 11));

        final List<Entry> entries;

        Change(Entry... entries) { this.entries = List.of(entries); }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(false, true).map(async -> Arguments.of(kind, async)));
    }

    @ParameterizedTest(name = "{0}, async={1}")
    @MethodSource("settings")
    void everyWayFindsTheSameModel(Kind kind, boolean async) {
        Object[] types = Stream.concat(Stream.of(House.class, kind.see.apply(new Place("", "")).getClass()), Stream.of(kind.type)).toArray();
        Given<?> fixture = (async ? TestFixture.createAsync(types) : TestFixture.create(types))
                .givenCommands(new CreateHouse("h1"), new CreateHouse("h2"));
        List<String> differences = new ArrayList<>();
        Map<String, Expected> state = new LinkedHashMap<>();
        Set<String> labels = new LinkedHashSet<>();
        for (Change change : Change.values()) {
            List<Object> updates = new ArrayList<>();
            for (Entry entry : change.entries) {
                Place place = entry.at();
                state.put(kind.identity(place), entry.number() == 0 ? new Expected(place, null)
                        : new Expected(place, new Wanted(kind.isCompanion() ? place.house : place.key, place.house, entry.label(), entry.number())));
                updates.add(entry.number() == 0 ? kind.delete.apply(place)
                                    : kind.put.create(place.key, place.house, entry.label(), entry.number()));
                if (entry.label() != null) { labels.add(entry.label()); }
            }
            fixture = fixture.whenCommand(new All(updates)).expectNoErrors().expectThat(fc -> {
                compare(kind, change + "", state, labels, differences);
                fc.cache().clear();
                compare(kind, change + " rebuilt", state, labels, differences);
            }).andThen();
        }
        assertEquals("", String.join("\n", differences));
    }

    record Expected(Place place, Wanted value) {}

    record Wanted(String keyText, String houseId, String label, int number) implements Thing {}

    private static void compare(Kind kind, String moment, Map<String, Expected> state, Set<String> labels, List<String> differences) {
        state.values().forEach(expected -> {
            for (Way way : Way.values()) {
                check(differences, moment + " " + way + " " + expected.place, seen(expected.value),
                      () -> way.find(kind, expected.place, expected.value));
            }
        });
        labels.stream().filter(label -> state.values().stream().noneMatch(e -> e.value != null && label.equals(e.value.label())))
                .forEach(label -> check(differences, moment + " unused label " + label, "nothing",
                                        () -> kind.byLabel(label)));
    }

    private static void check(List<String> differences, String description, String wanted, Callable<Object> action) {
        String actual;
        try {
            Object found = action.call();
            actual = found instanceof String text ? text : found == null ? "nothing" : ((Thing) found).text();
        } catch (Throwable e) {
            actual = e.toString().lines().findFirst().orElse("");
        }
        if (!wanted.equals(actual)) { differences.add("%s: expected %s but was %s".formatted(description, wanted, actual)); }
    }

    private static String seen(Thing thing) { return thing == null ? "nothing" : thing.text(); }

    private static void refuse(Thing thing) { throw new IllegalCommandException(seen(thing)); }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    @Model record House(@EntityId String houseId) {}
    record CreateHouse(String houseId) { @Apply House apply() { return new House(houseId); } }

    @Model record Text(@EntityId String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutText(String key, String houseId, String label, int number) { @Apply Text apply(@Nullable Text thing) { return new Text(key, houseId, label, number); } }
    record DeleteText(String key) { @Apply Text apply(Text thing) { return null; } }
    record SeeText(String key) { @HandleQuery Object see(@Nullable Text thing) { return seen(thing); } }
    record CheckText(String key) { @AssertLegal void check(@Nullable Text thing) { refuse(thing); } }

    @Model record Typed(@EntityId TypedId key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key.getId(); }
    }
    record PutTyped(TypedId key, String houseId, String label, int number) { @Apply Typed apply(@Nullable Typed thing) { return new Typed(key, houseId, label, number); } }
    record DeleteTyped(TypedId key) { @Apply Typed apply(Typed thing) { return null; } }
    record SeeTyped(TypedId key) { @HandleQuery Object see(@Nullable Typed thing) { return seen(thing); } }
    record CheckTyped(TypedId key) { @AssertLegal void check(@Nullable Typed thing) { refuse(thing); } }
    static class TypedId extends Id<Typed> { public TypedId(String id) { super(id); } }

    @Model record Prefixed(@EntityId PrefixedId key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key.getId(); }
    }
    record PutPrefixed(PrefixedId key, String houseId, String label, int number) { @Apply Prefixed apply(@Nullable Prefixed thing) { return new Prefixed(key, houseId, label, number); } }
    record DeletePrefixed(PrefixedId key) { @Apply Prefixed apply(Prefixed thing) { return null; } }
    record SeePrefixed(PrefixedId key) { @HandleQuery Object see(@Nullable Prefixed thing) { return seen(thing); } }
    record CheckPrefixed(PrefixedId key) { @AssertLegal void check(@Nullable Prefixed thing) { refuse(thing); } }
    static class PrefixedId extends Id<Prefixed> { public PrefixedId(String id) { super(id, "p-"); } }

    @Model record Affixed(@EntityId(prefix = "a-", postfix = "-z") String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutAffixed(String key, String houseId, String label, int number) { @Apply Affixed apply(@Nullable Affixed thing) { return new Affixed(key, houseId, label, number); } }
    record DeleteAffixed(String key) { @Apply Affixed apply(Affixed thing) { return null; } }
    record SeeAffixed(String key) { @HandleQuery Object see(@Nullable Affixed thing) { return seen(thing); } }
    record CheckAffixed(String key) { @AssertLegal void check(@Nullable Affixed thing) { refuse(thing); } }

    @Model record Scoped(@EntityId(parentScoped = true) String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutScoped(String key, String houseId, String label, int number) { @Apply Scoped apply(@Nullable Scoped thing) { return new Scoped(key, houseId, label, number); } }
    record DeleteScoped(String key, String houseId) { @Apply Scoped apply(Scoped thing) { return null; } }
    record SeeScoped(String key, String houseId) { @HandleQuery Object see(@Nullable Scoped thing) { return seen(thing); } }
    record CheckScoped(String key, String houseId) { @AssertLegal void check(@Nullable Scoped thing) { refuse(thing); } }

    @Model record Companion(@EntityId(prefix = "companion-") @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return houseId; }
    }
    record PutCompanion(String houseId, String label, int number) { @Apply Companion apply(@Nullable Companion thing) { return new Companion(houseId, label, number); } }
    record DeleteCompanion(String houseId) { @Apply Companion apply(Companion thing) { return null; } }
    record SeeCompanion(String houseId) { @HandleQuery Object see(@Nullable Companion thing) { return seen(thing); } }
    record CheckCompanion(String houseId) { @AssertLegal void check(@Nullable Companion thing) { refuse(thing); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record TextDocument(@EntityId String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutTextDocument(String key, String houseId, String label, int number) { @Apply TextDocument apply(@Nullable TextDocument thing) { return new TextDocument(key, houseId, label, number); } }
    record DeleteTextDocument(String key) { @Apply TextDocument apply(TextDocument thing) { return null; } }
    record SeeTextDocument(String key) { @HandleQuery Object see(@Nullable TextDocument thing) { return seen(thing); } }
    record CheckTextDocument(String key) { @AssertLegal void check(@Nullable TextDocument thing) { refuse(thing); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record TypedDocument(@EntityId TypedDocumentId key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key.getId(); }
    }
    record PutTypedDocument(TypedDocumentId key, String houseId, String label, int number) { @Apply TypedDocument apply(@Nullable TypedDocument thing) { return new TypedDocument(key, houseId, label, number); } }
    record DeleteTypedDocument(TypedDocumentId key) { @Apply TypedDocument apply(TypedDocument thing) { return null; } }
    record SeeTypedDocument(TypedDocumentId key) { @HandleQuery Object see(@Nullable TypedDocument thing) { return seen(thing); } }
    record CheckTypedDocument(TypedDocumentId key) { @AssertLegal void check(@Nullable TypedDocument thing) { refuse(thing); } }
    static class TypedDocumentId extends Id<TypedDocument> { public TypedDocumentId(String id) { super(id); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record PrefixedDocument(@EntityId PrefixedDocumentId key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key.getId(); }
    }
    record PutPrefixedDocument(PrefixedDocumentId key, String houseId, String label, int number) { @Apply PrefixedDocument apply(@Nullable PrefixedDocument thing) { return new PrefixedDocument(key, houseId, label, number); } }
    record DeletePrefixedDocument(PrefixedDocumentId key) { @Apply PrefixedDocument apply(PrefixedDocument thing) { return null; } }
    record SeePrefixedDocument(PrefixedDocumentId key) { @HandleQuery Object see(@Nullable PrefixedDocument thing) { return seen(thing); } }
    record CheckPrefixedDocument(PrefixedDocumentId key) { @AssertLegal void check(@Nullable PrefixedDocument thing) { refuse(thing); } }
    static class PrefixedDocumentId extends Id<PrefixedDocument> { public PrefixedDocumentId(String id) { super(id, "p-"); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record AffixedDocument(@EntityId(prefix = "a-", postfix = "-z") String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutAffixedDocument(String key, String houseId, String label, int number) { @Apply AffixedDocument apply(@Nullable AffixedDocument thing) { return new AffixedDocument(key, houseId, label, number); } }
    record DeleteAffixedDocument(String key) { @Apply AffixedDocument apply(AffixedDocument thing) { return null; } }
    record SeeAffixedDocument(String key) { @HandleQuery Object see(@Nullable AffixedDocument thing) { return seen(thing); } }
    record CheckAffixedDocument(String key) { @AssertLegal void check(@Nullable AffixedDocument thing) { refuse(thing); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record ScopedDocument(@EntityId(parentScoped = true) String key, @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return key; }
    }
    record PutScopedDocument(String key, String houseId, String label, int number) { @Apply ScopedDocument apply(@Nullable ScopedDocument thing) { return new ScopedDocument(key, houseId, label, number); } }
    record DeleteScopedDocument(String key, String houseId) { @Apply ScopedDocument apply(ScopedDocument thing) { return null; } }
    record SeeScopedDocument(String key, String houseId) { @HandleQuery Object see(@Nullable ScopedDocument thing) { return seen(thing); } }
    record CheckScopedDocument(String key, String houseId) { @AssertLegal void check(@Nullable ScopedDocument thing) { refuse(thing); } }

    @Model(persistence = ModelPersistence.DOCUMENT) record CompanionDocument(@EntityId(prefix = "companion-") @Parent(House.class) String houseId, @Alias(prefix = "tag-") String label, int number) implements Thing {
        @Override public String keyText() { return houseId; }
    }
    record PutCompanionDocument(String houseId, String label, int number) { @Apply CompanionDocument apply(@Nullable CompanionDocument thing) { return new CompanionDocument(houseId, label, number); } }
    record DeleteCompanionDocument(String houseId) { @Apply CompanionDocument apply(CompanionDocument thing) { return null; } }
    record SeeCompanionDocument(String houseId) { @HandleQuery Object see(@Nullable CompanionDocument thing) { return seen(thing); } }
    record CheckCompanionDocument(String houseId) { @AssertLegal void check(@Nullable CompanionDocument thing) { refuse(thing); } }
}
