/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.Size;
import lombok.With;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Everything that is changed through a Graph of {@code stageChanges()}, and through the Graphs reached from it, is
 * visible in all of these Graphs and stored by one commit only. Afterwards the rebuilt Models equal what was shown.
 */
class StageChangesTest {

    private static void changeAndCommit(boolean document) {
        Graph<? extends Order> order = document ? stagedChanges(DocOrder.class) : stagedChanges(EsOrder.class);
        change(order, document);
        assertEquals(2, events(), "nothing is stored before the commit");
        assertEquals("new", document ? load(DocOrder.class).name() : load(EsOrder.class).name());
        assertEquals("new+applied+updated+checked", order.commit().get().name());
    }

    @SuppressWarnings("unchecked")
    private static void change(Graph<? extends Order> order, boolean document) {
        Graph<Line> line = order.children(Line.class).getFirst();
        order.apply(document ? new AppendDoc("order", "+applied") : new AppendEs("order", "+applied"));
        line.apply(new ChangeQuantity("line", 2));
        if (document) {
            ((Graph<DocOrder>) order).update(o -> new DocOrder(o.orderId(), o.name() + "+updated"));
        } else {
            ((Graph<EsOrder>) order).update(o -> new EsOrder(o.orderId(), o.name() + "+updated"));
        }
        line.update(l -> l.withQuantity(l.quantity() + 1));
        order.assertAndApply(document ? new AppendDoc("order", "+checked") : new AppendEs("order", "+checked"));
        assertEquals("new+applied+updated+checked", order.get().name());
        assertEquals(3, line.get().quantity());
        assertEquals(3, order.children(Line.class).getFirst().get().quantity(), "a new view of the same line");
        assertEquals("new+applied+updated+checked", ((Order) line.parent().orElseThrow().get()).name());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theChangesAreOneRequestWithTheirOwnEvents(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"), new CreateLine("line", "order", 1))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = stagedChanges(EsOrder.class);
                    order.apply(new AppendEs("order", "a"), Metadata.of("key", "value"));
                    order.children(Line.class).getFirst().apply(new ChangeQuantity("line", 7));
                    order.apply(new AppendEs("order", "b"));
                    order.commit();
                })
                .expectSuccessfulResult()
                .expectOnlyEvents(new AppendEs("order", "a"), new ChangeQuantity("line", 7), new AppendEs("order", "b"))
                .<Message>expectEvent(event -> "value".equals(event.getMetadata().get("key")))
                .expectThat(fc -> {
                    Graph<EsOrder> order = Fluxzero.loadModel("order", EsOrder.class);
                    Graph<Line> line = Fluxzero.loadModel("line", Line.class);
                    // Parts of one commit have adjacent states; the first part is older than the part of the line.
                    assertEquals(order.revisionStateIndex(), line.revisionStateIndex() + 1);
                });
    }

    /** The first change can be evaluated on a cached value, which says nothing about the children there are by then. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelThatWasCreatedAfterTheFirstChangeCanBeChanged(boolean loadGraph) {
        fixture(false).givenCommands(new CreateEs("order"))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = (loadGraph ? Fluxzero.loadGraph("order", EsOrder.class)
                            : Fluxzero.loadModel("order", EsOrder.class)).stageChanges();
                    order.apply(new AppendEs("order", "a"));
                    Fluxzero.assertAndApply(new CreateLine("line", "order", 1));
                    order.children(Line.class).getFirst().apply(new ChangeQuantity("line", 2));
                    order.commit();
                })
                .expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals("newa", rebuilt(EsOrder.class, "order").name());
                    assertEquals(2, rebuilt(Line.class, "line").quantity());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteAndAnUpdateThatIsStillPendingAreBothStored(boolean staged) {
        Object handler = new Object() {
            @HandleCommand
            void handle(AddToTotal command) {
                CompletableFuture<Void> pending = Fluxzero.assertAndApplyAsync(new Add("total", command.number()));
                Graph<Total> total = Fluxzero.loadModel("total", Total.class);
                if (staged) {
                    total.stageChanges().apply(new Add("total", command.number())).update(
                            value -> new Total("total", value.number() + 100)).commit();
                } else {
                    total.apply(new Add("total", command.number()));
                }
                pending.join();
            }
        };
        TestFixture.createAsync(handler, Total.class).givenCommands(new Add("total", 0))
                .whenCommand(new AddToTotal(5))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(staged ? 110 : 10, rebuilt(Total.class, "total").number()));
    }

    @Model
    record Total(@EntityId String totalId, int number) {}

    record Add(String totalId, int number) {
        @Apply Total apply(@Nullable Total total) {
            return new Total(totalId, total == null ? number : total.number() + number);
        }
    }

    record AddToTotal(int number) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedChangeLeavesTheEarlierOnes(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = stagedChanges(EsOrder.class).apply(new AppendEs("order", "a"));
                    assertThrows(IllegalCommandException.class, () -> order.assertAndApply(new AppendEs("order", "!")));
                    assertThrows(Exception.class, () -> order.assertAndApply(new AppendEs("order", "far too long")));
                    assertThrows(IllegalCommandException.class, () -> order.apply(new CreateEs("order")));
                    assertThrows(IllegalStateException.class, () -> order.update(o -> { throw new IllegalStateException(); }));
                    assertThrows(IllegalCommandException.class,
                                 () -> order.apply(new AppendEs("order", "lost"), new CreateEs("order")));
                    assertEquals("newa", order.get().name());
                    assertEquals("newab", order.apply(new AppendEs("order", "b")).commit().get().name());
                })
                .expectSuccessfulResult()
                .expectOnlyEvents(new AppendEs("order", "a"), new AppendEs("order", "b"))
                .expectThat(fc -> assertEquals("newab", rebuilt(EsOrder.class, "order").name()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStagedCheckStoresNothing(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"))
                .whenExecuting(fc -> {
                    assertEquals("new", stagedChanges(EsOrder.class).assertLegal(new AppendEs("order", "a")).commit().get().name());
                    stagedChanges(EsOrder.class).apply(new AppendEs("order", "b"))
                            .assertLegal(new AppendIfNamed("order", "newb", "c")).commit();
                })
                .expectSuccessfulResult()
                .expectOnlyEvents(new AppendEs("order", "b"))
                .expectThat(fc -> assertEquals("newb", rebuilt(EsOrder.class, "order").name()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAliasThatIsFreeByNowCanBeUsed(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"), new CreateLabel("first", "order", "a"),
                                     new CreateLabel("second", "order", "b"))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = stagedChanges(EsOrder.class);
                    order.find("first", Label.class).orElseThrow().apply(new RenameLabel("first", "changed"));
                    order.find("second", Label.class).orElseThrow().apply(new CodeLabel("second", "free"));
                    Fluxzero.assertAndApply(new CodeLabel("first", "c"));
                    order.find("second", Label.class).orElseThrow().apply(new CodeLabel("second", "a"));
                    order.commit();
                })
                .expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals(new Label("first", "order", "c", "changed"), rebuilt(Label.class, "first"));
                    assertEquals(new Label("second", "order", "a", "new"), rebuilt(Label.class, "second"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSetIsCommittedOnce(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"), new CreateLine("line", "order", 1))
                .whenExecuting(fc -> {
                    stagedChanges(EsOrder.class).commit();
                    assertEquals(2, events());

                    Graph<EsOrder> order = stagedChanges(EsOrder.class);
                    assertTrue(order.stageChanges() == order);
                    Graph<Line> line = order.children(Line.class).getFirst();
                    line.apply(new ChangeQuantity("line", 2));
                    CompletableFuture.allOf(
                            CompletableFuture.runAsync(() -> fc.execute(f -> order.commit())),
                            CompletableFuture.runAsync(() -> fc.execute(f -> line.commit()))).join();
                    assertEquals(2, line.commit().get().quantity());
                    assertThrows(IllegalStateException.class, () -> order.apply(new AppendEs("order", "late")));
                    // The returned Graph stores directly again.
                    line.commit().apply(new ChangeQuantity("line", 3));
                    assertEquals(2, line.get().quantity());

                    Graph<EsOrder> refused = stagedChanges(EsOrder.class).apply(new AppendEs("order", "a"));
                    refused.assertLegal(new AppendIfNamed("order", "newa", ""));
                    Fluxzero.assertAndApply(new AppendEs("order", "|"));
                    assertThrows(IllegalCommandException.class, refused::commit);
                    assertThrows(IllegalCommandException.class, refused::commit);
                })
                .expectSuccessfulResult()
                .expectOnlyEvents(new ChangeQuantity("line", 2), new ChangeQuantity("line", 3), new AppendEs("order", "|"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void viewsOfAStagedGraphStageToo(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"), new CreateLine("line", "order", 1),
                                     new CreateLine("line2", "order", 10))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = stagedChanges(EsOrder.class);
                    order.filterBranches(graph -> graph.id().equals("line")).selectPaths("lines")
                            .children(Line.class).forEach(line -> line.apply(new ChangeQuantity("line", 2)));
                    order.stream().filter(graph -> graph.type() == Line.class).map(graph -> (Graph<?>) graph)
                            .forEach(graph -> raise(graph));
                    assertEquals("lines", order.find("line2", Line.class).orElseThrow().relationshipPath());
                    assertEquals(List.of(3, 11), order.childModels(Line.class).stream().map(Line::quantity).sorted().toList());
                    assertEquals(2, events());
                    order.commit();
                })
                .expectSuccessfulResult()
                .expectThat(fc -> {
                    assertEquals(3, rebuilt(Line.class, "line").quantity());
                    assertEquals(11, rebuilt(Line.class, "line2").quantity());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSeparatelyLoadedGraphAndAnotherWayToStoreAreNotPartOfIt(boolean async) {
        fixture(async).givenCommands(new CreateEs("order"), new RenameTwice("order"))
                .whenExecuting(fc -> {
                    Graph<EsOrder> order = stagedChanges(EsOrder.class).apply(new AppendEs("order", "a"));
                    assertEquals("new12", load(EsOrder.class).name());
                    assertEquals("new12", order.current().get().name());
                    assertFalse(order.current().apply(new AppendEs("order", "b")).get().name().contains("a"));
                    assertThrows(IllegalStateException.class, () -> Fluxzero.assertAndApply(order));
                    assertThrows(IllegalStateException.class,
                                 () -> Fluxzero.assertAndApply(order, new AppendEs("order", "b")));
                    assertThrows(UnsupportedOperationException.class, () -> order.compareAndSet(order.get()));
                    assertThrows(UnsupportedOperationException.class, () -> order.updateAndGet(Graph::delete));
                    assertThrows(UnsupportedOperationException.class, () -> order.getAndUpdate(Graph::delete));
                    assertThrows(IllegalStateException.class,
                                 () -> Fluxzero.loadModel("order", EsOrder.class).previous().stageChanges());
                    assertThrows(IllegalStateException.class,
                                 () -> Fluxzero.assertAndApply(new StageInInterceptor("order")));
                    assertEquals("new12", order.previous().get().name());
                    assertEquals("new12a", order.get().name());
                })
                .expectSuccessfulResult().expectNoEvents();
    }

    @SuppressWarnings("unchecked")
    private static void raise(Graph<?> graph) {
        ((Graph<Line>) graph).update(line -> line.withQuantity(line.quantity() + 1));
    }

    private static <T extends Order> Graph<T> stagedChanges(Class<T> type) {
        return Fluxzero.loadModel("order", type).stageChanges();
    }

    private static <T extends Order> T load(Class<T> type) { return Fluxzero.loadModel("order", type).get(); }

    /** The number of events that are stored for the order and its line. */
    private static int events() {
        var store = Fluxzero.get().eventStore();
        return (int) (store.getEvents("order").count() + store.getEvents("line").count());
    }

    private static <T> T rebuilt(Class<T> type, String id) {
        ((DefaultModelRepository) Fluxzero.get().modelRepository()).invalidateModels(List.of(id));
        return Fluxzero.loadModel(id, type).get();
    }

    private static TestFixture fixture(boolean async) {
        Object handler = new Object() {
            @HandleCommand
            void handle(Run run) { changeAndCommit(run.document()); }
        };
        return async ? TestFixture.createAsync(handler, EsOrder.class, DocOrder.class, Line.class, Label.class)
                : TestFixture.create(handler, EsOrder.class, DocOrder.class, Line.class, Label.class);
    }

    record Run(boolean document) {}

    interface Order {
        String name();
    }

    @Model
    record EsOrder(@EntityId String orderId, String name) implements Order {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record DocOrder(@EntityId String orderId, String name) implements Order {}

    @Model
    record Line(@EntityId String lineId,
                @Parent(value = EsOrder.class, pathInParent = "lines") String orderId,
                @Parent(value = DocOrder.class, pathInParent = "lines") String docOrderId,
                @With int quantity) {}

    @Model
    record Label(@EntityId String labelId, @Parent(EsOrder.class) String orderId, @Alias @With String code,
                 @With String text) {}

    record CreateLabel(String labelId, String orderId, String code) {
        @Apply Label apply() { return new Label(labelId, orderId, code, "new"); }
    }

    record CodeLabel(String labelId, String code) {
        @Apply Label apply(Label label) { return label.withCode(code); }
    }

    record RenameLabel(String labelId, String text) {
        @Apply Label apply(Label label) { return label.withText(text); }
    }

    record CreateEs(String orderId) {
        @Apply EsOrder apply() { return new EsOrder(orderId, "new"); }
    }

    record CreateLine(String lineId, String orderId, int quantity, boolean document) {
        CreateLine(String lineId, String orderId, int quantity) { this(lineId, orderId, quantity, false); }

        @Apply Line apply() {
            return new Line(lineId, document ? null : orderId, document ? orderId : null, quantity);
        }
    }

    record AppendEs(String orderId, @Size(max = 10) String text) {
        @AssertLegal void allowed() {
            if (text.equals("!")) { throw new IllegalCommandException("not allowed"); }
        }

        @Apply EsOrder apply(EsOrder order) { return new EsOrder(orderId, order.name() + text); }
    }

    record AppendDoc(String orderId, String text) {
        @Apply DocOrder apply(DocOrder order) { return new DocOrder(orderId, order.name() + text); }
    }

    record AppendIfNamed(String orderId, String expected, String text) {
        @AssertLegal void named(EsOrder order) {
            if (!order.name().equals(expected)) { throw new IllegalCommandException("other name"); }
        }

        @Apply EsOrder apply(EsOrder order) { return new EsOrder(orderId, order.name() + text); }
    }

    record ChangeQuantity(String lineId, int quantity) {
        @Apply Line apply(Line line) { return line.withQuantity(quantity); }
    }

    record RenameTwice(String orderId) {
        @InterceptApply List<AppendEs> split() { return List.of(new AppendEs(orderId, "1"), new AppendEs(orderId, "2")); }
    }
    record StageInInterceptor(String orderId) {
        @InterceptApply Object intercept(Graph<EsOrder> order) { return order.stageChanges(); }
    }
}
