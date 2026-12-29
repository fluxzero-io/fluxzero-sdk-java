/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.fluxzero.sdk.persisting.repository.ModelCacheTestSupport.awaitCacheTrackedToHead;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Applies on a loaded Model that stay in memory: they see the changes that were made to it before. Every apply appends
 * a digit, so that the number of a Box tells which applies took part and in which order.
 */
class GraphComputationTest {
    /** What the command that is handled does in memory; the test and all handlers run in one process. */
    static volatile Runnable action;
    static final AtomicInteger runs = new AtomicInteger();

    TestFixture fixture;

    void fixture(boolean async) {
        fixture = async ? TestFixture.createAsync(DefaultFluxzero.builder()) : TestFixture.create();
        fixture.givenCommands(new AddBox("box", 1), new AddBox("other", 2), new AddTag("tag", "box", 7));
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    /** Outside a commit, and in each part of a command that reads the Box only in memory. */
    void everywhere(boolean async, Runnable preview) {
        fixture(async);
        fixture.whenExecuting(fc -> preview.run()).expectSuccessfulResult().expectNoEvents();
        action = preview;
        for (Object command : List.of(new InRule("tag"), new InInterceptor("tag"),
                                      new InAfterHandlerRule("tag"), new InRuleOfBox("box"))) {
            execute(command);
        }
        assertEquals(1, stored("box"));
    }

    int stored(String boxId) {
        return fixture.getFluxzero().apply(fc -> {
            fc.cache().clear();
            return Fluxzero.loadModel(boxId, Box.class).get().number();
        });
    }

    /** Outside a commit, a Graph only computes the changes that are staged in it. */
    static <T> Graph<T> inMemory(Graph<T> graph) {
        return CommitAttempt.insideEvaluation() ? graph : graph.stageChanges();
    }
    /** An update function or rule, but not a separate change, can apply an update of which the body does so too. */
    static boolean outsideCommit() { return !CommitAttempt.insideEvaluation(); }
    static Graph<Box> graph(String id) { return inMemory(Fluxzero.loadGraph(id, Box.class)); }
    static Graph<Tag> tag() { return inMemory(Fluxzero.loadGraph("tag", Tag.class)); }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAliasSelectsTheLoadedModelUnlessItIsTheIdOfAnotherModel(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create())
                .givenCommands(new AddNamed("other", "alias", 3), new AddNamed("named", "other", 1),
                               new AddNamed("third", "name", 5), new AddNumbered("numbered", 7),
                               new AddNamed("fourth", "numbered", 1))
                .whenExecuting(fc -> {
                    assertEquals(523, inMemory(Fluxzero.loadModel("third", Named.class))
                            .apply(new AppendByName("name", 2)).apply(new AppendByName("name", 3)).get().number());
                    Graph<Named> named = past(Fluxzero.loadModel("named", Named.class));
                    assertEquals(13, named.apply(new AppendNamed("named", "other")).get().number());
                    assertEquals(13, named.apply(new AppendAllNamed("named", List.of("other"))).get().number());
                    assertEquals(17, inMemory(Fluxzero.loadModel("fourth", Named.class))
                            .apply(new AppendAny("fourth", "numbered")).get().number());
                    assertEquals(55, inMemory(Fluxzero.loadModel("third", Named.class))
                            .apply(new AppendAllNamed("third", List.of("name"))).get().number());
                }).expectSuccessfulResult().expectNoErrors();
    }

    /** Whether the Models are registered decides how their own handlers are found. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aGraphOfASupertypeRunsTheHandlersOfItsModel(boolean registered) {
        Runnable changes = () -> {
            assertEquals(new Circle("circle", 11), inMemory(Fluxzero.loadGraph("circle", Shape.class))
                    .apply(new Grow("circle")).get());
            assertEquals(new Circle("new", 11), inMemory(Fluxzero.loadGraph("new", Shape.class))
                    .apply(new AddCircle("new", 1)).apply(new Grow("new")).get());
            assertEquals(new Circle("new", 11), inMemory(Fluxzero.loadGraph("new", Shape.class))
                    .update(shape -> new Circle("new", 1)).apply(new Grow("new")).get());
        };
        fixture = registered ? TestFixture.create(Shape.class, Circle.class, Square.class) : TestFixture.create();
        fixture.givenCommands(new AddBox("box", 1), new AddTag("tag", "box", 7), new AddCircle("circle", 1))
                .whenExecuting(fc -> {
                    changes.run();
                    Fluxzero.loadGraph("circle", Shape.class).assertAndApply(new Grow("circle"));
                    Fluxzero.loadGraph("circle", Shape.class).apply(new Grow("circle"));
                    Fluxzero.loadGraph("applied", Shape.class).stageChanges()
                            .apply(new AddCircle("applied", 1)).apply(new Grow("applied")).commit();
                    Fluxzero.loadGraph("updated", Shape.class).stageChanges()
                            .update(shape -> new Circle("updated", 1)).apply(new Grow("updated")).commit();
                    fc.cache().clear();
                    assertEquals(List.of(21, 11, 11), Stream.of("circle", "applied", "updated")
                            .map(id -> ((Circle) Fluxzero.loadModel(id, Shape.class).get()).radius()).toList());
                }).expectSuccessfulResult();
        action = () -> {
            assertEquals(new Circle("circle", 31), Fluxzero.loadGraph("circle", Shape.class).apply(new Grow("circle")).get());
            assertEquals(new Circle("new", 11), Fluxzero.loadGraph("new", Shape.class)
                    .apply(new AddCircle("new", 1)).apply(new Grow("new")).get());
        };
        execute(new InRule("tag"));
        execute(new InInterceptor("tag"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aCheckOnAGraphCanUseItsParent(boolean async) {
        everywhere(async, () -> tag().assertLegal(new RequireBox(1)));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theValueBeforeAnUpdateIsThePreviousOne(boolean async) {
        everywhere(async, () -> {
            assertEquals(1, graph("box").update(box -> new Box("box", 2)).previous().get().number());
            assertEquals(12, graph("box").apply(new Append("box", 2)).update(box -> new Box("box", 5))
                    .previous().get().number());
        });
    }

    /** An interceptor can store something, so it only runs for an update that is stored. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void computingAnUpdateDoesNotRunItsInterceptors(boolean async) {
        everywhere(async, () -> {
            Graph<Box> loaded = Fluxzero.loadGraph("box", Box.class);
            assertEquals(12, past(loaded).apply(new AppendIntercepted("box", 2)).get().number());
            if (!outsideCommit()) { assertEquals(12, loaded.apply(new AppendIntercepted("box", 2)).get().number()); }
        });
        assertEquals(2, stored("other"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anUpdateOfAnEarlierStateSeesTheChangesThatWereMadeInIt(boolean async) {
        everywhere(async, () -> {
            Graph<Tag> tag = past(Fluxzero.loadGraph("tag", Tag.class)).parent(Box.class).orElseThrow()
                    .update(box -> new Box("box", 9)).children(Tag.class).getFirst();
            for (Object update : List.of(new AppendOther("tag", "box", 2), new AppendParent("tag", 2),
                                         new AppendThroughGraph("tag", 2))) {
                assertEquals(972, tag.apply(update).get().number(), update::toString);
            }
        });
    }

    /** The state that the Graph shows, as one that is asked for: changes of it are never stored. */
    private static <T> Graph<T> past(Graph<T> graph) {
        graph.get();
        return graph.atStateIndex(graph.stateIndex());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAliasThatWasRemovedInMemorySelectsNothing(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create())
                .givenCommands(new AddNamed("third", "name", 5), new AddNamed("fourth", "other", 6))
                .whenExecuting(fc -> {
                    Graph<Named> third = past(Fluxzero.loadGraph("third", Named.class));
                    assertRefused(ModelErrors.notFound().getMessage(),
                                  () -> third.delete().apply(new AppendByName("name", 2)));
                    // As in a commit, the Graph selects the Model that the update changes.
                    assertEquals(52, third.update(named -> new Named("third", "renamed", 5))
                            .apply(new AppendByName("name", 2)).get().number());
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyCannotGiveAModelAValueOfAnotherType(boolean async) {
        everywhere(async, () -> {
            // As in a commit, a dynamic result can be another Model.
            assertEquals(1, graph("box").apply(new ReplaceByTag("box")).get().number());
            assertEquals(1, past(Fluxzero.loadGraph("box", Box.class)).apply(new ReplaceByTag("box")).get().number());
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anUpdateOfAMemberSeesTheModelWithTheUpdatesBeforeIt(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create()).givenCommands(new AddRack("rack", 10))
                .whenExecuting(fc -> {
                    Graph<Rack> rack = past(Fluxzero.loadModel("rack", Rack.class));
                    Graph<Rack> filled = checkAndApply(rack, new Fill("shelf", 4), new Fill("shelf", 6));
                    assertEquals(new Rack("rack", 10, List.of(new Shelf("shelf", 10), new Shelf("empty", 0))), filled.get());
                    assertThrows(IllegalCommandException.class, () -> checkAndApply(filled, new Fill("shelf", 1)));
                    assertThrows(IllegalCommandException.class,
                                 () -> checkAndApply(rack, new Fill("shelf", 6), new Fill("shelf", 6)));
                    assertEquals(new Rack("rack", 10, List.of(new Shelf("empty", 0))),
                                 filled.apply(new RemoveShelf("shelf")).get());
                    assertEquals(new Shelf("shelf", 5), rack.update(value -> new Rack("rack", 5, value.shelves()))
                            .apply(new FillUp("shelf")).get().shelves().getFirst());
                }).expectSuccessfulResult().expectNoErrors();
    }

    private static <T> Graph<T> checkAndApply(Graph<T> graph, Object... updates) {
        for (Object update : updates) { graph = graph.assertLegal(update).apply(update); }
        return graph;
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDeadlineSeesChangesInMemory(boolean async) {
        deadlineNumbers = null;
        (async ? TestFixture.createAsync() : TestFixture.create()).givenCommands(new AddBox("box", 1))
                .whenCommand(new AddAlarm("alarm", "box", 5)).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(512, 134), deadlineNumbers));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void everyApplySeesTheChangesBeforeIt(boolean async) {
        List<BiFunction<String, Integer, Object>> updates = List.of(
                Append::new, AppendNullable::new, AppendToGraph::new, AppendOnModel::new,
                AppendByTarget::new);
        everywhere(async, () -> updates.forEach(update -> {
            Object two = update.apply("box", 2), three = update.apply("box", 3);
            String name = two.getClass().getSimpleName();
            assertEquals(123, graph("box").apply(two).apply(three).get().number(), name);
            assertEquals(123, graph("box").apply(two, three).get().number(), name);
            assertEquals(123, graph("box").apply(two, Metadata.of("a", "b")).apply(three, Metadata.of("a", "b"))
                    .get().number(), name);
            assertEquals(123, past(Fluxzero.loadGraph("box", Box.class)).apply(two).apply(three).get().number(), name);
            assertEquals(52, graph("box").update(box -> new Box("box", 5)).apply(two).get().number(), name);
            assertEquals(172, graph("box").apply(two).update(box -> new Box("box", box.number() + 5)).apply(two)
                    .get().number(), name);
            assertEquals(72, graph("new").apply(new AddBox("new", 7)).apply(update.apply("new", 2)).get().number(), name);
        }));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplySeesThatTheModelWasDeletedOrCreatedInMemory(boolean async) {
        everywhere(async, () -> {
            for (Supplier<Graph<Box>> deleted : List.<Supplier<Graph<Box>>>of(
                    () -> graph("box").delete(), () -> graph("box").apply(new RemoveBox("box")))) {
                assertRefused(ModelErrors.notFound().getMessage(), () -> deleted.get().apply(new Append("box", 2)));
                assertEquals(92, deleted.get().apply(new AppendNullable("box", 2)).get().number());
                assertEquals(6, deleted.get().apply(new AddBox("box", 6)).get().number());
            }
            assertRefused(ModelErrors.notFound().getMessage(), () -> graph("missing").apply(new Append("missing", 2)));
            assertRefused(Entity.ALREADY_EXISTS_EXCEPTION.getMessage(), () -> graph("box").apply(new AddBox("box", 2)));
            assertRefused(ModelErrors.notFound().getMessage(),
                          () -> tag().apply(new AppendOther("tag", "missing", 2)));
            assertThrows(ValidationException.class, () -> tag().apply(new AppendOther("tag", null, 2)));
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplySeesOtherModelsAsTheyAreInTheGraph(boolean async) {
        everywhere(async, () -> {
            assertEquals(1823, tag().apply(new AppendParent("tag", 2)).apply(new AppendParent("tag", 3)).get().number());
            assertEquals(272, tag().update(tag -> new Tag("tag", "other", 7)).apply(new AppendParent("tag", 2))
                    .get().number());
            assertEquals(272, tag().apply(new AppendOther("tag", "other", 2)).get().number());
            for (Object update : List.of(new AppendParent("tag", 2), new AppendThroughGraph("tag", 2),
                                         new AppendThroughGraphAndOther("tag", "other", 2))) {
                Graph<Tag> child = graph("box").apply(new Append("box", 2)).children(Tag.class).getFirst();
                assertEquals(1272, child.apply(update).get().number(), update::toString);
            }
            // An association can also select the Model itself.
            assertEquals(new Box("box", 14), graph("box").update(box -> new Box("box", 12))
                    .apply(new Merge("box", "other")).get());
            assertEquals(new Box("box", 10), graph("box").update(box -> new Box("box", 5)).apply(new Merge("box", "box")).get());
            assertEquals(new Box("other", 3), graph("other").apply(new Merge("box", "box")).get());
            // Also in a Graph that the method itself loads and changes, as in a commit of these changes.
            assertEquals(1272, graph("box").apply(new Append("box", 2)).children(Tag.class).getFirst()
                    .apply(new AppendToLoaded("tag", 2)).get().number());
            // The Model of the Graph is changed, whichever ID the update has, so the result must keep its ID.
            assertThrows(IllegalStateException.class, () -> graph("other").apply(new Append("box", 2)));
            // Neither is what an update function loads and changes, unless the changes are stored together.
            assertEquals(new Box("box", outsideCommit() ? 572 : 172), graph("box").update(box -> new Box("box", 5)).update(box -> new Box(
                    "box", tag().apply(new AppendParent("tag", 2)).get().number())).get());
        });
    }

    /** Rules and interceptors that try an update see what storing it would give, and nothing of it is stored. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anUpdateIsComputedAsACommitWould(boolean async) {
        everywhere(async, () -> {
            assertEquals(1231, graph("box").apply(new Append("box", 2)).apply(new AppendTwice("box", 3)).get().number());
            assertEquals(123, graph("box").apply(new Append("box", 2)).apply(new AppendInList("box", 3)).get().number());
            assertEquals(1201, graph("box").apply(new Append("box", 2)).apply(new AppendPrevious("box")).get().number());
            assertEquals(12, graph("box").apply(new AppendAndStart("box", 2, "other")).get().number());
            assertEquals(4, graph("box").delete().apply(new RestoreOnModel("box", 4)).get().number());
        });
        assertEquals(2, stored("other"));
    }

    /** An interceptor can look at the result of the update that it intercepts. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anInterceptorCanComputeItsOwnUpdate(boolean async) {
        fixture(async);
        fixture.whenCommand(new AppendComputed("box", 2)).expectSuccessfulResult();
        assertEquals(1212, stored("box"));
    }

    /** The body of an apply can compute an update that reads other Models. A rebuild has to end with the same state. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyThatAppliesInMemoryRebuildsToTheSameState(boolean async) {
        for (var entry : Map.of(new AppendToLoaded("tag", 2), 172, new NumberFromMemory("tag", "box", 2), 124,
                                new NumberFromMerge("tag", "box", "other"), 3).entrySet()) {
            Object update = entry.getKey();
            fixture(async);
            fixture.givenCommands(update);
            Tag expected = fixture.getFluxzero().apply(fc -> tag().get());
            assertEquals(entry.getValue(), expected.number(), update::toString);
            fixture.givenCommands(new Append("box", 9), new Append("other", 9));
            assertEquals(expected, fixture.getFluxzero().apply(fc -> {
                fc.cache().clear();
                return tag().get();
            }), update::toString);
            fixture.getFluxzero().close();
        }
    }

    /** A Runtime that cannot keep the result rebuilds the Model with this method, which then cannot read the Box. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyDoesNotComputeWhatAnOlderRuntimeCannotKeep(boolean async) {
        fixture(async);
        fixture.spy().whenExecuting(fc -> {
            doReturn(false).when(fc.client().getEventStoreClient()).supportsModelEventEffects();
            Fluxzero.assertAndApply(new AppendToLoaded("tag", 2));
            assertEquals(7, Fluxzero.loadModel("tag", Tag.class).get().number());
        }).expectSuccessfulResult();
    }

    /** An aggregate is rebuilt by the same applies, so what these do with a Model in memory may not differ either. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAggregateThatAppliesInMemoryRebuildsToTheSameState(boolean async) {
        fixture(async);
        fixture.whenExecuting(fc -> {
            Object update = new CountInMemory("counter");
            Counter live = Fluxzero.loadAggregate("counter", Counter.class).assertAndApply(update).get();
            fc.cache().clear();
            assertEquals(live, Fluxzero.loadAggregate("counter", Counter.class).get());
        }).expectSuccessfulResult();
    }

    /** Applying to the member of an aggregate in memory only gives the new member; the aggregate may not accept it. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleCanTryAnUpdateOfAnAggregateMemberThatItsOwnerDoesNotAccept(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create()).whenExecuting(fc -> {
            Fluxzero.loadAggregate("limited", Limited.class).assertAndApply(new CreateLimited("limited"));
            Fluxzero.loadAggregate("limited", Limited.class).assertAndApply(new TryAmount("amount", 20));
        }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aCheckedUpdateCanChangeAModelThatWasChangedInTheGraph(boolean async) {
        everywhere(async, () -> {
            Graph<Tag> tag = graph("box").update(box -> new Box("box", 5)).children(Tag.class).getFirst();
            tag.assertLegal(new AppendToParentGraph("tag", 2));
            assertEquals(5, tag.parent(Box.class).orElseThrow().get().number());
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void whatWasTriedInMemoryIsNotTakenForTheStoredValue(boolean async) {
        List<Consumer<Graph<Box>>> previews = List.of(
                box -> box.apply(new Append("box", 2)).get(), box -> box.update(value -> new Box("box", 12)).get(),
                box -> box.apply(new AppendToGraph("box", 5)).apply(new AppendToGraph("box", 2)).get());
        for (Consumer<Graph<Box>> preview : previews) {
            for (Object command : List.of(new ReplaceAfterRule("box", 12), new ReplaceInApply("box", 12))) {
                if (command instanceof ReplaceInApply && preview == previews.getLast()) { continue; }
                fixture(async);
                action = () -> preview.accept(graph("box"));
                execute(command);
                assertEquals(12, stored("box"));
                fixture.getFluxzero().close();
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAfterHandlerRuleCanTryAnUpdateOnAModelThatAnotherPartChanged(boolean async) {
        fixture(async);
        action = () -> {
            assertEquals(152, graph("box").apply(new Append("box", 2)).get().number());
            for (Object update : List.of(new AppendParent("tag", 2), new AppendThroughGraph("tag", 2),
                                         new AppendThroughGraphAndOther("tag", "other", 2))) {
                assertEquals(1572, tag().apply(update).get().number(), update::toString);
            }
            assertEquals(152, Fluxzero.loadModels(List.of("box", "other"), Box.class).getFirst()
                    .apply(new Append("box", 2)).get().number());
        };
        execute(new CheckAndAppend("tag", "box", 5));
        assertEquals(15, stored("box"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cachedModelsAreNotReadAgain(boolean async) {
        fixture(async);
        fixture.spy().whenExecuting(fc -> {
            awaitCacheTrackedToHead(fc);
            Graph<Tag> tag = past(Fluxzero.loadGraph("tag", Tag.class)).apply(new AppendParent("tag", 2));
            EventStoreClient storage = fc.client().getEventStoreClient();
            clearInvocations(storage);
            tag.apply(new AppendParent("tag", 3)).apply(new AppendParent("tag", 4));
            verify(storage, never()).getModelEvents(any());
            verify(storage, never()).getModelGraph(any());
        }).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aModelThatWasReadInMemoryKeepsItsRevision(boolean async) {
        fixture(async);
        action = () -> tag().apply(new AppendThroughGraphAndOther("tag", "other", 2)).get();
        execute(new AppendAndReplace("box", 7, 12));
        assertEquals(12, stored("box"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aGraphOfAnotherNamespaceCannotBeChanged(boolean async) {
        fixture(async);
        Supplier<Graph<Tag>> red = () -> Graphs.lazy(
                "tag", Tag.class, Fluxzero.get().modelRepository().forNamespace("red"));
        action = () -> {
            Graph<Tag> changed = red.get().update(value -> new Tag("tag", "box", 4));
            assertThrows(UnsupportedOperationException.class, () -> changed.apply(new AppendOther("tag", "box", 2)));
        };
        execute(new CheckAndAppend("tag", "box", 5));
        fixture.whenExecuting(fc -> {
            Graph<Tag> tag = red.get();
            // The application stores its Models in its own namespace.
            assertThrows(UnsupportedOperationException.class, tag::stageChanges);
            assertThrows(UnsupportedOperationException.class, () -> tag.update(value -> new Tag("tag", "box", 4)));
            assertThrows(UnsupportedOperationException.class, () -> tag.apply(new AddTag("tag", "box", 4)));
            assertThrows(UnsupportedOperationException.class, () -> tag.assertAndApply(new AddTag("tag", "box", 4)));
        }).expectSuccessfulResult();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theHandledMessageCanBeAppliedInMemory(boolean async) {
        fixture(async);
        action = () -> {};
        execute(new AppendHandled("box", 2));
        assertEquals(12, stored("box"));
    }

    static void assertRefused(String message, org.junit.jupiter.api.function.Executable update) {
        assertEquals(message, assertThrows(IllegalCommandException.class, update).getMessage());
    }

    @Model(searchable = false)
    record Box(@EntityId String boxId, int number) {
        @Apply Box apply(AppendOnModel update) { return append(update.digit()); }
        @Apply Box apply(AppendTwice update) { return append(1); }
        @Apply static Box apply(RestoreOnModel update) { return new Box(update.boxId(), update.number()); }
        Box append(int digit) { return new Box(boxId, number * 10 + digit); }
    }

    @Model(searchable = false)
    record Tag(@EntityId String tagId, @Parent(Box.class) String boxId, int number) {
        Tag append(Box box, int digit) { return new Tag(tagId, boxId, number * 10 + box.number() * 100 + digit); }
    }

    @Aggregate
    record Counter(@EntityId String counterId, int number) {}

    @Aggregate
    record Limited(@EntityId String limitedId, @Member List<Amount> amounts) {
        Limited { require(amounts.stream().allMatch(amount -> amount.value() <= 10)); }
    }

    record Amount(@EntityId String amountId, int value) {
        @AssertLegal void check(TryAmount update, Entity<Amount> amount) {
            require(amount.apply(new AddAmount(amountId, update.value())).get().value() == value + update.value());
        }
    }

    record CreateLimited(String limitedId) {
        @Apply Limited apply() { return new Limited(limitedId, List.of(new Amount("amount", 1))); }
    }

    record AddAmount(String amountId, int value) {
        @Apply Amount apply(Amount amount) { return new Amount(amountId, amount.value() + value); }
    }

    record TryAmount(String amountId, int value) { @Apply Amount apply(Amount amount) { return amount; } }

    record CountInMemory(String counterId) {
        @Apply Counter apply() {
            graph("box").assertLegal(new RequireNumber("box", 1));
            return new Counter(counterId, graph("box").apply(new Append("box", 2)).apply(new Append("box", 3)).get()
                    .number());
        }
    }

    @Model(searchable = false)
    record Rack(@EntityId String rackId, int capacity, @Member List<Shelf> shelves) {
        @AssertLegal void check(Fill update) {
            if (shelves.stream().mapToInt(Shelf::used).sum() + update.amount() > capacity) {
                throw new IllegalCommandException("Full");
            }
        }
    }

    record Shelf(@EntityId String shelfId, int used) {}

    record AddRack(String rackId, int capacity) {
        @Apply Rack apply() { return new Rack(rackId, capacity, List.of(new Shelf("shelf", 0), new Shelf("empty", 0))); }
    }
    record Fill(String shelfId, int amount) {
        @Apply Shelf apply(Shelf shelf) { return new Shelf(shelfId, shelf.used() + amount); }
    }
    record FillUp(String shelfId) {
        @Apply Shelf apply(Shelf shelf, Rack rack) { return new Shelf(shelfId, rack.capacity()); }
    }
    record RemoveShelf(String shelfId) { @Apply Shelf apply(Shelf shelf) { return null; } }

    record ReplaceByTag(String boxId) { @Apply Object apply(Box box) { return new Tag("tag", boxId, 1); } }

    record AddBox(String boxId, int number) { @Apply Box apply() { return new Box(boxId, number); } }
    record AddTag(String tagId, String boxId, int number) {
        @Apply Tag apply() { return new Tag(tagId, boxId, number); }
    }
    record RemoveBox(String boxId) { @Apply Box apply(Box box) { return null; } }

    record Append(String boxId, int digit) {
        @Apply Box apply(Box box) { return new Box(boxId, box.append(digit).number()); }
    }
    record AppendIntercepted(String boxId, int digit) {
        @InterceptApply Object intercept() {
            Fluxzero.assertAndApply(new SetNumber("other", 0));
            return new SetNumber(boxId, 0);
        }
        @Apply Box apply(Box box) { return box.append(digit); }
    }
    record AppendNullable(String boxId, int digit) {
        @Apply Box apply(@Nullable Box box) { return (box == null ? new Box(boxId, 9) : box).append(digit); }
    }
    record AppendToGraph(String boxId, int digit) {
        @Apply Box apply(Graph<Box> box) { return box.get().append(digit); }
    }
    record AppendOnModel(String boxId, int digit) {}
    record RestoreOnModel(String boxId, int number) {}
    record AppendTwice(String boxId, int digit) { @Apply Box apply(Box box) { return box.append(digit); } }
    record AppendInList(String boxId, int digit) { @Apply List<Box> apply(Box box) { return List.of(box.append(digit)); } }
    record AppendPrevious(String boxId) {
        @Apply Box apply(Graph<Box> box) {
            return new Box(boxId, box.get().number() * 100 + box.previous().get().number());
        }
    }
    record AppendAndStart(String boxId, int digit, String other) {
        @Apply Box apply(Box box) {
            Fluxzero.assertAndApply(new Append(other, digit));
            return box.append(digit);
        }
    }
    record SetNumber(String boxId, int number) { @Apply Box apply(Box box) { return new Box(boxId, number); } }
    record AppendComputed(String boxId, int digit) {
        @InterceptApply Object intercept() {
            return new SetNumber(boxId, 1200 + graph(boxId).apply(this).get().number());
        }
        @Apply Box apply(Box box) { return box.append(digit); }
    }
    record AppendByTarget(String target, int digit) {
        @Apply Box apply(@Association("target") Box box) { return box.append(digit); }
    }
    record AppendHandled(String boxId, int digit) {
        @AssertLegal void check(DeserializingMessage message) {
            assertEquals(52, graph(boxId).update(box -> new Box(boxId, 5)).apply(message).get().number());
            runAction();
        }
        @Apply Box apply(Box box) { return box.append(digit); }
    }
    record Merge(String boxId, String from) {
        @Apply Box apply(Box box, @Nullable @Association("from") Box from) {
            return new Box(box.boxId(), box.number() + from.number());
        }
    }
    record AppendToLoaded(String tagId, int digit) {
        @Apply Tag apply(Tag tag) {
            return Fluxzero.loadModel(tagId, Tag.class).apply(new AppendParent(tagId, digit)).get();
        }
    }
    record AppendParent(String tagId, int digit) {
        @Apply Tag apply(Tag tag, Box parent) { return tag.append(parent, digit); }
    }
    record AppendOther(String tagId, String boxId, int digit) {
        @Apply Tag apply(Tag tag, @Association("boxId") Box other) { return tag.append(other, digit); }
    }

    record NumberFromMemory(String tagId, String boxId, int digit) {
        @Apply Tag apply(Tag tag) {
            Graph<Box> box = graph(boxId).apply(new Append(boxId, digit)).apply(new Append(boxId, 4));
            return new Tag(tagId, tag.boxId(), box.get().number());
        }
    }
    record NumberFromMerge(String tagId, String boxId, String from) {
        @Apply Tag apply(Tag tag) {
            return new Tag(tagId, tag.boxId(), graph(boxId).apply(new Merge(boxId, from)).get().number());
        }
    }
    record AppendThroughGraph(String tagId, int digit) {
        @Apply Tag apply(Graph<Tag> tag) { return tag.get().append(tag.parent(Box.class).orElseThrow().get(), digit); }
    }
    record AppendToParentGraph(String tagId, int digit) {
        @Apply Object apply(Graph<Tag> tag) {
            Graph<Box> box = tag.parent(Box.class).orElseThrow().update(value -> value.append(digit));
            box.get();
            return box;
        }
    }
    record AppendThroughGraphAndOther(String tagId, String other, int digit) {
        @Apply Tag apply(Graph<Tag> tag, @Association("other") Box box) {
            return tag.get().append(tag.parent(Box.class).orElseThrow().get(), digit);
        }
    }

    record RequireNumber(String boxId, int number) {
        @AssertLegal void check(Box box) { require(box.number() == number); }
    }
    static void runAction() {
        action.run();
        runs.incrementAndGet();
    }

    /** Fails if the command did not get to what it has to do in memory. */
    void execute(Object command) {
        runs.set(0);
        fixture.whenCommand(command).expectSuccessfulResult();
        assertTrue(runs.get() > 0, () -> command + " did not run the action");
    }

    static void require(boolean condition) {
        if (!condition) { throw new IllegalCommandException("Refused"); }
    }

    record InRule(String tagId) {
        @AssertLegal void check() { runAction(); }
        @Apply Tag apply(Tag tag) { return tag; }
    }
    record InRuleOfBox(String boxId) {
        @AssertLegal void check(Box box) { runAction(); }
        @Apply Box apply(Box box) { return box; }
    }
    record InAfterHandlerRule(String tagId) {
        @Apply Tag apply(Tag tag) { return tag; }
        @AssertLegal(afterHandler = true) void check() { runAction(); }
    }
    record InInterceptor(String tagId) {
        @InterceptApply Object intercept() {
            runAction();
            return this;
        }
        @Apply Tag apply(Tag tag) { return tag; }
    }
    record RequireBox(int number) {
        @AssertLegal void check(Box box) { require(box.number() == number); }
    }
    @Model(searchable = false)
    sealed interface Shape permits Circle, Square { @EntityId String shapeId(); }
    @Model(searchable = false)
    record Circle(@EntityId String shapeId, int radius) implements Shape {
        @Apply Circle grow(Grow update) { return new Circle(shapeId, radius + 10); }
    }
    @Model(searchable = false)
    record Square(@EntityId String shapeId, int side) implements Shape {
        @Apply Square grow(Grow update) { return new Square(shapeId, side + 20); }
    }
    record Grow(String shapeId) {}
    record AddCircle(String shapeId, int radius) {
        @Apply Circle apply() { return new Circle(shapeId, radius); }
    }
    record CheckAndAppend(String tagId, String boxId, int digit) {
        @InterceptApply List<?> split() { return List.of(new InAfterHandlerRule(tagId), new Append(boxId, digit)); }
    }
    record AppendAndReplace(String boxId, int digit, int number) {
        @InterceptApply List<?> split() {
            return List.of(new Append(boxId, digit), new ReplaceAfterRule(boxId, number));
        }
    }
    record ReplaceAfterRule(String id, int number) {
        @AssertLegal void check() { runAction(); }
        @Apply List<Box> apply() { return List.of(new Box(id, number)); }
    }
    record ReplaceInApply(String id, int number) {
        @Apply List<Box> apply() {
            if (!Entity.isLoading()) { runAction(); }
            return List.of(new Box(id, number));
        }
    }

    static volatile List<Integer> deadlineNumbers;

    @Model(searchable = false)
    record Alarm(@EntityId String alarmId, @Parent(Box.class) String boxId, int number) {
        @Deadline Schedule ring(Graph<Alarm> alarm) {
            deadlineNumbers = List.of(
                    alarm.apply(new AppendToAlarm(alarmId, 1)).apply(new AppendToAlarm(alarmId, 2)).get().number(),
                    graph("box").apply(new Append("box", 3)).apply(new Append("box", 4)).get().number());
            return null;
        }
    }
    record AddAlarm(String alarmId, String boxId, int number) {
        @Apply Alarm apply() { return new Alarm(alarmId, boxId, number); }
    }
    record AppendToAlarm(String alarmId, int digit) {
        @Apply Alarm apply(Alarm alarm) {
            return new Alarm(alarmId, alarm.boxId(), alarm.number() * 10 + digit);
        }
    }

    @Model(searchable = false)
    record Named(@EntityId String namedId, @Alias String name, int number) implements HasNumber {}
    @Model(searchable = false)
    interface HasNumber { @EntityId String namedId(); int number(); }
    @Model(searchable = false)
    record Numbered(@EntityId String namedId, int number) implements HasNumber {}
    record AddNumbered(String namedId, int number) {
        @Apply Numbered apply() { return new Numbered(namedId, number); }
    }
    record AppendAny(String namedId, String from) {
        @Apply Named apply(Named named, @Association("from") HasNumber from) {
            return new Named(namedId, named.name(), named.number() * 10 + from.number());
        }
    }
    record AddNamed(String namedId, String name, int number) {
        @Apply Named apply() { return new Named(namedId, name, number); }
    }
    record AppendNamed(String namedId, String from) {
        @Apply Named apply(Named named, @Association("from") Named from) {
            return new Named(namedId, named.name(), named.number() * 10 + from.number());
        }
    }
    record AppendAllNamed(String namedId, List<String> from) {
        @Apply Named apply(Named named, @Association("from") List<Graph<Named>> from) {
            return new Named(namedId, named.name(), named.number() * 10
                                                    + from.stream().mapToInt(g -> g.get().number()).sum());
        }
    }
    record AppendByName(String reference, int digit) {
        @Apply Named apply(@Association("reference") Named named) {
            return new Named(named.namedId(), named.name(), named.number() * 10 + digit);
        }
    }
}
