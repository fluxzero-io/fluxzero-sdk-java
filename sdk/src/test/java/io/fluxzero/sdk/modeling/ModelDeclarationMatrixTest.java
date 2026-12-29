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

import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code @Apply} and a rule can be declared in several places: on the update, on the Model, on their interfaces, on
 * a parent and on a member. They work in every place, for every way to make the update, and a check in advance gives the
 * same answer as the update itself.
 * <p>
 * To cover another place or route, add it to the enum: all combinations with it are then made.
 */
class ModelDeclarationMatrixTest {

    /** Where the {@code @Apply} is declared. Each adds one to the number of the box. */
    enum Applied {
        ON_UPDATE(OnUpdate::new), ON_UPDATE_INTERFACE(OnUpdateInterface::new), ON_MODEL(OnModel::new),
        ON_MODEL_STATIC(OnModelStatic::new), ON_INTERFACE(OnInterface::new), ON_INTERFACE_AS_OBJECT(OnInterfaceAsObject::new),
        ON_GENERIC_INTERFACE(OnGenericInterface::new), ON_MEMBER((id, rule) -> new OnMember(id, id + "-part", rule)),
        ON_UPDATE_OF_MEMBER((id, rule) -> new OnUpdateOfMember(id, id + "-part", rule));

        final BiFunction<String, Rule, Update> update;

        Applied(BiFunction<String, Rule, Update> update) { this.update = update; }
    }

    /** Where the rule is declared. Each refuses to make the number higher than 2. */
    enum Rule {
        NONE, ON_UPDATE, ON_UPDATE_AFTERWARDS, ON_UPDATE_WITH_GRAPH, ON_MODEL, ON_MODEL_AFTERWARDS, ON_INTERFACE, ON_PARENT, ON_MEMBER;

        void check(Update update, int number) {
            if (update.rule() == this && number >= (name().endsWith("AFTERWARDS") ? 3 : 2)) {
                throw new IllegalCommandException("full");
            }
        }
    }

    enum Route {
        DIRECT, COMMAND, GRAPH, STAGED, ADDED;

        void apply(String id, Update update) {
            switch (this) {
                case DIRECT, COMMAND -> Fluxzero.assertAndApply(update);
                case GRAPH -> Fluxzero.loadModel(id, Box.class).assertAndApply(update);
                case STAGED -> Fluxzero.loadModel(id, Box.class).stageChanges().assertAndApply(update).commit();
                case ADDED -> Fluxzero.assertAndApply(new Added(id, List.<Object>of(update)));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateWorksWhereverItIsDeclared(boolean async) {
        List<String> differences = new ArrayList<>();
        Object[] types = {Box.class, Store.class};
        Given<?> fixture = async ? TestFixture.createAsync(types) : TestFixture.create(types);
        for (Applied applied : Applied.values()) {
            for (Route route : Route.values()) {
                for (Rule rule : Rule.values()) {
                    if (rule == Rule.ON_MEMBER && !applied.name().endsWith("MEMBER")) { continue; }
                    String id = applied + "-" + route + "-" + rule;
                    Update update = applied.update.apply(id, rule);
                    int before = differences.size();
                    fixture = fixture.whenExecuting(fc -> Fluxzero.assertAndApply(new Create(id, "store"))).andThen();
                    fixture = make(fixture, route, id, update, "accepted", 2, differences);
                    // What does not work at all is reported once.
                    if (differences.size() > before) { break; }
                    fixture = make(fixture, route, id, update, rule == Rule.NONE ? "accepted" : "full",
                                   rule == Rule.NONE ? 3 : 2, differences);
                }
            }
        }
        assertEquals("", String.join("\n", differences));
    }

    /** A method that can never be called, as nothing can provide its parameter. */
    enum Unusable {
        RULE(RuleOfNobody::new), RULE_AFTERWARDS(LaterRuleOfNobody::new), INTERCEPTOR(InterceptorOfNobody::new), APPLY(ApplyOfNobody::new),
        RULE_OF_MODEL(ForRuleOfModel::new), RULE_OF_MODEL_WITH_SERVICE(ForServiceOfModel::new), APPLY_OF_MODEL(ForApplyOfModel::new);

        final Function<String, Object> update;

        Unusable(Function<String, Object> update) { this.update = update; }
    }

    /** It is refused with the name of the method, as an update that skips it would be accepted without its rule or change. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMethodThatCanNeverBeCalledRefusesTheUpdate(boolean async) {
        List<String> differences = new ArrayList<>();
        Object[] types = {Shelf.class};
        (async ? TestFixture.createAsync(types) : TestFixture.create(types)).whenExecuting(fc -> {
            for (Unusable unusable : Unusable.values()) {
                String id = unusable.name();
                Object update = unusable.update.apply(id);
                Fluxzero.assertAndApply(new PutShelf(id));
                Map<String, Runnable> routes = new LinkedHashMap<>();
                routes.put("assertLegal", () -> Fluxzero.assertLegal(update));
                routes.put("direct", () -> Fluxzero.assertAndApply(update));
                routes.put("command", () -> Fluxzero.sendCommandAndWait(update));
                routes.put("Graph", () -> Fluxzero.loadModel(id, Shelf.class).assertAndApply(update));
                routes.put("staged", () -> Fluxzero.loadModel(id, Shelf.class).stageChanges().assertAndApply(update).commit());
                routes.forEach((route, action) -> {
                    if (unusable == Unusable.RULE_AFTERWARDS && route.equals("assertLegal")) { return; }
                    String actual;
                    try {
                        action.run();
                        actual = "accepted";
                    } catch (Throwable e) {
                        actual = e.toString();
                    }
                    boolean named = actual.contains("unusable") || route.equals("command") && !actual.equals("accepted");
                    if (!named) { differences.add(id + " " + route + ": expected an error about the method but was " + actual); }
                });
                compare(id + " number", 1, Fluxzero.loadModel(id, Shelf.class).get().number(), differences);
            }
        }).expectThat(fc -> {});
        assertEquals("", String.join("\n", differences));
    }

    @Model record Shelf(@EntityId String shelfId, int number) {
        @AssertLegal void unusable(ForRuleOfModel update, StringBuilder unknown) { throw new IllegalStateException(); }
        @AssertLegal void unusable(ForServiceOfModel update, Service unknown) { throw new IllegalStateException(); }
        @Apply Shelf unusable(ForApplyOfModel update, StringBuilder unknown) { throw new IllegalStateException(); }
    }
    interface Service {}
    record PutShelf(String shelfId) { @Apply Shelf apply() { return new Shelf(shelfId, 1); } }
    record RuleOfNobody(String shelfId) {
        @AssertLegal void unusable(StringBuilder unknown) { throw new IllegalStateException(); }
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, 2); }
    }
    record LaterRuleOfNobody(String shelfId) {
        @AssertLegal(afterHandler = true) void unusable(StringBuilder unknown) { throw new IllegalStateException(); }
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, 2); }
    }
    record InterceptorOfNobody(String shelfId) {
        @InterceptApply Object unusable(StringBuilder unknown) { throw new IllegalStateException(); }
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, 2); }
    }
    record ApplyOfNobody(String shelfId) { @Apply Shelf unusable(Shelf shelf, StringBuilder unknown) { throw new IllegalStateException(); } }
    record ForRuleOfModel(String shelfId) { @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, 2); } }
    record ForServiceOfModel(String shelfId) { @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, 2); } }
    record ForApplyOfModel(String shelfId) {}

    /** A method that is called, or that is for something else than this Model. */
    enum Usable {
        /** The resolver only knows its own parameters, and fails for others. */
        WITH_OWN_PARAMETER("full", WithOwnParameter::new), RULE_FOR_MEMBER_OF_MEMBER("full", ForMemberOfMember::new),
        RULE_FOR_OTHER_CLASS("accepted", ForOtherClass::new), RULE_FOR_AGGREGATE("accepted", ForAggregate::new),
        RULE_FOR_PART_OF_AGGREGATE("accepted", ForPartOfAggregate::new);

        final String refused;
        final BiFunction<String, Boolean, Object> update;

        Usable(String refused, BiFunction<String, Boolean, Object> update) {
            this.refused = refused;
            this.update = update;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMethodWithAParameterThatCanBeSuppliedNeverMakesTheUpdateUnusable(boolean async) {
        List<String> differences = new ArrayList<>();
        var builder = DefaultFluxzero.builder().addParameterResolver(new LimitResolver());
        Object[] types = {Cabinet.class};
        (async ? TestFixture.createAsync(builder, types) : TestFixture.create(builder, types)).whenExecuting(fc -> {
            for (Usable usable : Usable.values()) {
                for (boolean refuse : List.of(false, true)) {
                    Map<String, Consumer<Object>> routes = new LinkedHashMap<>();
                    String id = usable + "-" + refuse;
                    routes.put("assertLegal", Fluxzero::assertLegal);
                    routes.put("direct", Fluxzero::assertAndApply);
                    routes.put("command", Fluxzero::sendCommandAndWait);
                    routes.put("Graph", update -> Fluxzero.loadModel(id, Cabinet.class).assertAndApply(update));
                    Fluxzero.assertAndApply(new PutCabinet(id));
                    routes.forEach((route, action) -> compare(id + " " + route, refuse ? usable.refused : "accepted", attempt(() -> {
                        action.accept(usable.update.apply(id, refuse));
                        return null;
                    }), differences));
                    int expected = refuse && !usable.refused.equals("accepted") ? 1 : 4;
                    compare(id + " number", expected, Fluxzero.loadModel(id, Cabinet.class).get().number(), differences);
                }
            }
            // The legacy aggregate has the state that the rules are for.
            for (Usable usable : List.of(Usable.RULE_FOR_AGGREGATE, Usable.RULE_FOR_PART_OF_AGGREGATE)) {
                String id = "aggregate-" + usable;
                compare(id, "accepted", attempt(() -> Fluxzero.loadAggregate(id, Archive.class)
                        .assertAndApply(usable.update.apply(id, true))), differences);
                compare(id + " again", "full", attempt(() -> Fluxzero.loadAggregate(id, Archive.class)
                        .assertAndApply(usable.update.apply(id, true))), differences);
            }
        }).expectSuccessfulResult();
        assertEquals("", String.join("\n", differences));
    }

    @Retention(RetentionPolicy.RUNTIME) @interface Limit { int value(); }

    static class LimitResolver implements ParameterResolver<Object> {
        @Override public Function<Object, Object> resolve(Parameter parameter, Annotation annotation) {
            int limit = parameter.getAnnotation(Limit.class).value();
            return message -> limit;
        }
        @Override public boolean matches(Parameter parameter, Annotation annotation, Object message) {
            return parameter.isAnnotationPresent(Limit.class);
        }
    }

    interface Content { @EntityId String contentId(); }
    @Model record Cabinet(@EntityId String cabinetId, int number, @Member List<Content> contents) {
        Cabinet next() { return new Cabinet(cabinetId, number + 1, contents); }
    }
    record Drawer(String contentId, @Member List<Sheet> sheets) implements Content {}
    record Sheet(@EntityId String sheetId) {}
    @Aggregate record Archive(@EntityId String cabinetId, @Member Label label) {}
    record Label(String text) {}

    record PutCabinet(String cabinetId) {
        @Apply Cabinet apply() { return new Cabinet(cabinetId, 1, List.of(new Drawer("drawer", List.of(new Sheet("sheet"))))); }
    }
    record WithOwnParameter(String cabinetId, boolean refuse) {
        @AssertLegal void check(@Limit(5) Integer limit) { refuseIf(refuse && limit == 5); }
        @Apply Cabinet apply(Cabinet cabinet) { return cabinet.next(); }
    }
    record ForMemberOfMember(String cabinetId, String contentId, String sheetId, boolean refuse) {
        ForMemberOfMember(String cabinetId, boolean refuse) { this(cabinetId, "drawer", "sheet", refuse); }
        @AssertLegal void check(Sheet sheet) { refuseIf(refuse); }
        @Apply Cabinet apply(Cabinet cabinet) { return cabinet.next(); }
    }
    record ForOtherClass(String cabinetId, boolean refuse) {
        @AssertLegal(allowedClasses = PutCabinet.class) void check(StringBuilder unknown) { refuseIf(refuse); }
        @Apply Cabinet apply(Cabinet cabinet) { return cabinet.next(); }
    }
    record ForAggregate(String cabinetId, boolean refuse) {
        @AssertLegal void check(Archive archive) { refuseIf(refuse); }
        @Apply Archive archive() { return new Archive(cabinetId, new Label("label")); }
        @Apply Cabinet apply(Cabinet cabinet) { return cabinet.next(); }
    }
    record ForPartOfAggregate(String cabinetId, boolean refuse) {
        @AssertLegal void check(Label label) { refuseIf(refuse); }
        @Apply Archive archive() { return new Archive(cabinetId, new Label("label")); }
        @Apply Cabinet apply(Cabinet cabinet) { return cabinet.next(); }
    }

    private static void refuseIf(boolean refuse) { if (refuse) { throw new IllegalCommandException("full"); } }

    private static Given<?> make(Given<?> fixture, Route route, String id, Update update, String outcome, int number,
                                 List<String> differences) {
        Then<?> made = fixture.whenExecuting(fc -> {
            // Only the update itself has a result that these rules can check.
            String legal = update.rule().name().endsWith("AFTERWARDS") ? "accepted" : outcome;
            compare(id + " assertLegal", legal, attempt(() -> { Fluxzero.assertLegal(update); return null; }), differences);
            compare(id + " Graph.assertLegal", legal,
                    attempt(() -> { Fluxzero.loadModel(id, Box.class).assertLegal(update); return null; }), differences);
            if (route != Route.COMMAND) {
                compare(id, outcome, attempt(() -> { route.apply(id, update); return null; }), differences);
            }
        });
        if (route == Route.COMMAND) {
            made = made.andThen().whenCommand(update);
            compare(id, outcome, attempt(made::getResult), differences);
        }
        return made.expectThat(fc -> {
            compare(id + " cached", number, Fluxzero.loadModel(id, Box.class).get().total(), differences);
            fc.cache().clear();
            compare(id + " rebuilt", number, Fluxzero.loadModel(id, Box.class).get().total(), differences);
        }).andThen();
    }

    private static String attempt(Supplier<Object> action) {
        Object result;
        try {
            result = action.get();
        } catch (Throwable e) {
            result = e;
        }
        return result instanceof IllegalCommandException e ? e.getMessage() : result instanceof Throwable ? result.toString() : "accepted";
    }

    private static void compare(String moment, Object expected, Object actual, List<String> differences) {
        if (!expected.equals(actual)) { differences.add("%s: expected %s but was %s".formatted(moment, expected, actual)); }
    }

    @Model record Store(@EntityId String storeId) {
        @AssertLegal(cascade = true) void check(Update update, Box box) { Rule.ON_PARENT.check(update, box.total()); }
    }

    interface Numbered<T> {
        String boxId();
        String storeId();
        int number();
        Part part();
        T with(int number);

        default int total() { return number() + part().number(); }

        @AssertLegal default void checkInInterface(Update update) { Rule.ON_INTERFACE.check(update, total()); }
        @Apply default Numbered<T> apply(OnInterface update) { return (Numbered<T>) with(number() + 1); }
        @Apply default Object apply(OnInterfaceAsObject update) { return with(number() + 1); }
        @Apply default T apply(OnGenericInterface update) { return with(number() + 1); }
    }

    @Model record Box(@EntityId String boxId, @Parent(Store.class) String storeId, int number, @Member Part part) implements Numbered<Box> {
        public Box with(int number) { return new Box(boxId, storeId, number, part); }

        @AssertLegal void check(Update update) { Rule.ON_MODEL.check(update, total()); }
        @AssertLegal(afterHandler = true) void checkAfterwards(Update update) { Rule.ON_MODEL_AFTERWARDS.check(update, total()); }
        @Apply Box apply(OnModel update) { return with(number + 1); }
        @Apply static Box apply(OnModelStatic update, Box box) { return box.with(box.number + 1); }
    }

    record Part(@EntityId String partId, int number) {
        @AssertLegal void check(Update update) { Rule.ON_MEMBER.check(update, number + 1); }
        @Apply Part apply(OnMember update) { return new Part(partId, number + 1); }
    }

    interface Update {
        String boxId();
        Rule rule();

        @AssertLegal default void check(Box box) { Rule.ON_UPDATE.check(this, box.total()); }
        @AssertLegal default void checkGraph(Graph<Box> box) { Rule.ON_UPDATE_WITH_GRAPH.check(this, box.get().total()); }
        @AssertLegal(afterHandler = true) default void checkAfterwards(Box box) { Rule.ON_UPDATE_AFTERWARDS.check(this, box.total()); }
    }

    interface AppliedInInterface extends Update {
        @Apply default Box apply(Box box) { return box.with(box.number() + 1); }
    }

    record OnUpdate(String boxId, Rule rule) implements Update {
        @Apply Box apply(Box box) { return box.with(box.number() + 1); }
    }
    record OnUpdateInterface(String boxId, Rule rule) implements AppliedInInterface {}
    record OnModel(String boxId, Rule rule) implements Update {}
    record OnModelStatic(String boxId, Rule rule) implements Update {}
    record OnInterface(String boxId, Rule rule) implements Update {}
    record OnInterfaceAsObject(String boxId, Rule rule) implements Update {}
    record OnGenericInterface(String boxId, Rule rule) implements Update {}
    record OnMember(String boxId, String partId, Rule rule) implements Update {}
    record OnUpdateOfMember(String boxId, String partId, Rule rule) implements Update {
        @Apply Part apply(Part part) { return new Part(partId, part.number() + 1); }
    }

    record Create(String boxId, String storeId) {
        @Apply Box box() { return new Box(boxId, storeId, 1, new Part(boxId + "-part", 0)); }
        @Apply Store store(@Nullable Store store) { return new Store(storeId); }
    }

    record Added(String boxId, List<Object> updates) { @InterceptApply List<Object> add() { return updates; } }
}
