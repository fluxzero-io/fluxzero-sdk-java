/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManualGraphReplayTest {
    private static final ThreadLocal<Set<String>> replaying = ThreadLocal.withInitial(HashSet::new);

    private static FluxzeroBuilder appBuilder() {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook();
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "untyped", "current", "literal", "current-literal", "refresh", "options", "model", "untyped-model", "batch-model"})
    void manualReadOfDynamicWriteTargetReplaysItsPreviousValue(String route) {
        verifyColdRead(new ManualIncrement("counter", route));
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "untyped", "current", "literal", "current-literal", "refresh", "options", "model", "untyped-model", "batch-model"})
    void laterSubstepSeesEarlierWritesFromTheSameCommit(String route) {
        try (Fluxzero app = appBuilder()
                .build(LocalClient.newInstance())) {
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new IncrementTwice(route))).join());
            app.cache().clear();
            assertEquals(3, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
            assertNull(app.apply(fc -> CommitAttempt.currentReplayContext(fc.modelRepository())));
        }
    }

    record IncrementTwice(String route) {
        @InterceptApply List<ManualIncrement> split() {
            return List.of(new ManualIncrement("counter", route), new ManualIncrement("counter", route));
        }
    }

    @Test
    void publishedEventHandlersRetainPostEventState() {
        List<Integer> values = new CopyOnWriteArrayList<>();
        Object handler = new Object() {
            @HandleEvent void changed(ManualIncrement event) {
                values.add(Fluxzero.loadGraph(event.selectedId(), Counter.class).get().value());
                values.add(Fluxzero.loadModel(event.selectedId(), Counter.class).get().value());
            }
        };
        TestFixture.create(handler).givenCommands(new CreateCounter("counter"))
                .whenCommand(new ManualIncrement("counter", "typed"))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(2, 2), values));
    }

    @Test
    void injectedReadOfDynamicWriteTargetReplaysItsPreviousValue() {
        verifyColdRead(new InjectedIncrement("counter"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "model", "untyped-model", "batch-model"})
    void manualReadOfSiblingChangedBySameEventUsesPreviousValue(String route) {
        try (Fluxzero app = appBuilder()
                .build(LocalClient.newInstance())) {
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new IncrementAndObserve("counter", "receipt", route))).join());
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());
            app.cache().clear();
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"first-step", "model", "untyped-model", "batch-model"})
    void replayUsesRecordedInputForAnEventOriginallyAppliedWithAnUntrackedRead(String route) throws Exception {
        var client = new WithoutOutcomesClient();
        try (Fluxzero writer = appBuilder().build(client)) {
            writer.apply(fc -> fc.executeModelCommit(new Message(new CreateCounter("legacy-source"))).join());
            var enteringApply = new CompletableFuture<Void>();
            var updated = new CompletableFuture<Void>();
            try {
                ObserveLegacyInput.beforeRead = () -> {
                    enteringApply.complete(null);
                    updated.join();
                };
                var observe = new ObserveLegacyInput("legacy-receipt", "legacy-source", route);
                Object command = route.equals("first-step") ? observe : new StageAndObserveLegacyInput(observe);
                var commit = CompletableFuture.runAsync(() -> writer.apply(fc ->
                        fc.executeModelCommit(new Message(command)).join()));
                enteringApply.get(5, TimeUnit.SECONDS);
                writer.apply(fc -> fc.executeModelCommit(new Message(new InjectedIncrement("legacy-source"))).join());
                updated.complete(null);
                commit.get(5, TimeUnit.SECONDS);
                assertEquals(2, writer.apply(fc -> Fluxzero.loadModel("legacy-receipt", Receipt.class).get().observed()).intValue());
                try (Fluxzero reader = appBuilder().build(client)) {
                    ((DefaultModelRepository) reader.modelRepository()).modelName(Counter.class);
                    assertEquals(1, reader.apply(fc -> Fluxzero.loadModel("legacy-receipt", Receipt.class).get().observed()).intValue());
                }
            } finally {
                updated.complete(null);
                ObserveLegacyInput.beforeRead = null;
            }
        }
    }

    record StageAndObserveLegacyInput(ObserveLegacyInput observe) {
        @InterceptApply List<Object> split() {
            return List.of(new CreateCounter("legacy-staged"), observe);
        }
    }

    record ObserveLegacyInput(String receiptId, String sourceId, String route) {
        private static volatile Runnable beforeRead;

        @Apply Receipt apply() {
            Runnable barrier = beforeRead;
            if (barrier != null && !Entity.isLoading()) {
                barrier.run();
                // Reproduce the untracked current read performed by the old SDK.
                return new Receipt(receiptId, Fluxzero.get().modelRepository().loadCurrent(sourceId, Counter.class)
                        .get().value());
            }
            var source = route.equals("batch-model")
                    ? Fluxzero.get().modelRepository().loadAll(List.of(sourceId, "legacy-staged"), Counter.class).getFirst().get()
                    : loadCounter(sourceId, route);
            return new Receipt(receiptId, source.value());
        }
    }

    @Test
    void modelPhaseRetainsThePayloadPhaseOverlay() {
        TestFixture.create(Counter.class).givenCommands(new CreateCounter("counter"))
                .whenCommand(new PhaseIncrement("counter"))
                .expectSuccessfulResult().expectNoErrors().expectThat(fc -> {
                    assertEquals(3, Fluxzero.loadModel("counter", Counter.class).get().value());
                    fc.cache().clear();
                    assertEquals(3, Fluxzero.loadModel("counter", Counter.class).get().value());
                });
    }

    record PhaseIncrement(String counterId) {
        @Apply Counter apply(Counter before) { return new Counter(counterId, before.value() + 1); }
    }

    @Test
    void explicitHistoricalReadsDoNotInheritTheReplayInputOverlay() {
        try (Fluxzero app = appBuilder()
                .build(LocalClient.newInstance())) {
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            long original = app.apply(fc -> {
                Graph<Counter> graph = Fluxzero.loadGraph("counter", Counter.class);
                graph.get();
                return graph.stateIndex();
            });
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new InjectedIncrement("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new HistoricalIncrement("counter", original))).join());
            assertEquals(11, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
            app.cache().clear();
            assertEquals(11, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
        }
    }

    record HistoricalIncrement(String counterId, long stateIndex) {
        @Apply List<Counter> apply(Counter current) {
            Counter before = Fluxzero.loadGraph(counterId, Counter.class).atStateIndex(stateIndex).get();
            return List.of(new Counter(before.counterId(), before.value() + 10));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "literal", "untyped"})
    void replayPreservesAliasAndAffixSelection(String route) {
        try (Fluxzero app = appBuilder()
                .build(LocalClient.newInstance())) {
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateAliased("owner"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new IncrementAliased(route))).join());
            app.cache().clear();
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("owner", AliasedCounter.class).get().value()).intValue());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "model,moved", "graph,moved", "untyped,moved",
            "model,removed", "graph,assigned", "model,staged",
            "literal,moved", "untyped-graph,moved", "identity,moved", "present,removed", "unused,moved", "repeat,moved", "children,moved"
    })
    void replayResolvesAliasAtApplyInput(String route, String change) {
        try (Fluxzero app = appBuilder().build(LocalClient.newInstance())) {
            run(app, new SetAlias("a", change.equals("assigned") ? null : "selected", 1));
            run(app, new SetAlias("b", null, 2));
            if (route.equals("children")) { run(app, new PutAliasChild("child", "a")); }
            var observe = new ObserveAliasValue("receipt", route);
            run(app, change.equals("staged") ? new SetAndObserveAlias(observe) : observe);
            int expected = switch (change) {
                case "assigned" -> -1;
                case "staged" -> 3;
                default -> 1;
            };
            assertEquals(expected, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());

            var stored = app.client().getEventStoreClient().getModelEvents(new io.fluxzero.common.api.modeling.GetModelEvents(
                    List.of(new io.fluxzero.common.api.modeling.ModelEventStreamRequest("receipt", -1, 10)),
                    io.fluxzero.common.api.modeling.ModelReadBoundary.current(), 0));
            String bindings = stored.getPayloads().getFirst().getEvent().getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
            if (route.equals("unused")) { assertNull(bindings); } else { assertTrue(bindings.contains("$alias")); }
            run(app, new SetAlias("a", null, 1));
            if (!change.equals("removed")) {
                run(app, new SetAlias("b", "selected", 2));
            }
            app.cache().clear();
            assertEquals(expected, app.apply(fc -> Fluxzero.loadModel("receipt", Receipt.class).get().observed()).intValue());
        }
    }

    private static void run(Fluxzero app, Object command) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(command)).join());
    }

    @Test
    void firstAliasReadInModelPhaseRetainsItsBinding() {
        try (Fluxzero app = appBuilder().build(LocalClient.newInstance())) {
            run(app, new SetAlias("a", "selected", 1));
            run(app, new SetAlias("b", null, 2));
            run(app, new ObserveInModelPhase("receipt"));
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", ModelPhaseReceipt.class).get().observed()).intValue());
            run(app, new SetAlias("a", null, 1));
            run(app, new SetAlias("b", "selected", 2));
            app.cache().clear();
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("receipt", ModelPhaseReceipt.class).get().observed()).intValue());
        }
    }

    @Model(searchable = false)
    record ModelPhaseReceipt(@EntityId String receiptId, int observed) {
        @Apply ModelPhaseReceipt after(ObserveInModelPhase event) {
            return new ModelPhaseReceipt(receiptId, Fluxzero.loadGraph("selected", AliasedCounter.class).get().value());
        }
    }

    record ObserveInModelPhase(String receiptId) {
        @Apply ModelPhaseReceipt apply() { return new ModelPhaseReceipt(receiptId, 0); }
    }

    @Test
    void eachSubstepRetainsItsOwnAliasSelection() {
        try (Fluxzero app = appBuilder().build(LocalClient.newInstance())) {
            run(app, new SetAlias("a", "selected", 1));
            run(app, new SetAlias("b", null, 2));
            run(app, new ObserveAcrossAliasMove());
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("first", Receipt.class).get().observed()).intValue());
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("second", Receipt.class).get().observed()).intValue());
            run(app, new SetAlias("b", null, 2));
            run(app, new SetAlias("a", "selected", 3));
            app.cache().clear();
            assertEquals(1, app.apply(fc -> Fluxzero.loadModel("first", Receipt.class).get().observed()).intValue());
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("second", Receipt.class).get().observed()).intValue());
        }
    }

    record ObserveAcrossAliasMove() {
        @InterceptApply List<Object> split() {
            return List.of(new ObserveAliasValue("first", "graph"), new SetAlias("a", null, 1),
                    new SetAlias("b", "selected", 2), new ObserveAliasValue("second", "graph"));
        }
    }

    record SeedLookupDependency(String receiptId) {
        @Apply Receipt apply() { return new Receipt(receiptId, 7); }
    }

    @Model(searchable = false)
    record AliasChild(@EntityId String childId,
                      @Parent(value = AliasedCounter.class, pathInParent = "children") String parent) {}

    record PutAliasChild(String childId, String parent) {
        @Apply AliasChild apply() { return new AliasChild(childId, parent); }
    }

    record SetAlias(String id, String alias, int value) {
        @Apply AliasedCounter apply(@jakarta.annotation.Nullable AliasedCounter before) {
            return new AliasedCounter(id, alias, value);
        }
    }

    record ObserveAliasValue(String receiptId, String route) {
        @Apply Receipt apply() {
            if (route.equals("unused")) {
                Fluxzero.loadGraph("selected", AliasedCounter.class);
                return new Receipt(receiptId, 1);
            }
            if (route.equals("children")) {
                return new Receipt(receiptId, Fluxzero.loadGraph("selected", AliasedCounter.class).children().size());
            }
            if (route.equals("present")) {
                return new Receipt(receiptId, Fluxzero.loadGraph("selected", AliasedCounter.class).isPresent() ? 1 : -1);
            }
            if (route.equals("identity")) {
                return new Receipt(receiptId, Fluxzero.loadGraph("selected", AliasedCounter.class).id().equals("counter-a") ? 1 : 2);
            }
            AliasedCounter selected = switch (route) {
                case "graph" -> Fluxzero.loadGraph("selected", AliasedCounter.class).get();
                case "literal" -> Fluxzero.loadGraph("selected", AliasedCounter.class, false).get();
                case "untyped" -> (AliasedCounter) Fluxzero.loadModel("selected").get();
                case "untyped-graph" -> (AliasedCounter) Fluxzero.loadGraph((Object) "selected").get();
                case "repeat" -> {
                    var first = Fluxzero.loadGraph("selected", AliasedCounter.class).get();
                    var second = Fluxzero.loadModel("selected", AliasedCounter.class).get();
                    assertEquals(first, second);
                    yield second;
                }
                default -> Fluxzero.loadModel("selected", AliasedCounter.class).get();
            };
            return new Receipt(receiptId, selected == null ? -1 : selected.value());
        }
    }

    record SetAndObserveAlias(ObserveAliasValue observe) {
        @InterceptApply List<Object> split() {
            return List.of(new SetAlias("a", "selected", 3), observe);
        }
    }

    @Model(searchable = false)
    record AliasedCounter(@EntityId(prefix = "counter-") String id, @Alias String alias, int value) {
    }
    record CreateAliased(String id) {
        @Apply AliasedCounter apply() { return new AliasedCounter(id, "selected", 1); }
    }
    record IncrementAliased(String route) {
        @Apply List<AliasedCounter> apply() {
            AliasedCounter before = switch (route) {
                case "literal" -> Fluxzero.loadGraph("counter-owner", AliasedCounter.class, false).get();
                case "untyped" -> (AliasedCounter) Fluxzero.loadGraph((Object) "selected").get();
                default -> Fluxzero.loadGraph("selected", AliasedCounter.class).get();
            };
            return List.of(new AliasedCounter(before.id(), before.alias(), before.value() + 1));
        }
    }

    @Test
    void freshApplicationReadsRetainedCommitsWithoutReseeding() {
        LocalClient client = LocalClient.newInstance();
        try (Fluxzero writer = appBuilder().build(client)) {
            writer.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            writer.apply(fc -> fc.executeModelCommit(Message.asMessage(new ManualIncrement("counter", "typed"))).join());
            try (Fluxzero reader = appBuilder().build(client)) {
                assertEquals(2, reader.apply(fc -> Fluxzero.loadGraph("counter", Counter.class).get().value()).intValue());
                assertNull(reader.apply(fc -> CommitAttempt.currentReplayContext(fc.modelRepository())));
            }
        }
    }

    @Test
    void foreignNamespaceDoesNotBorrowReplayContext() {
        LocalClient client = LocalClient.newInstance();
        try (Fluxzero app = appBuilder().build(client);
             Fluxzero other = appBuilder()
                     .build(client.forNamespace("other"))) {
            other.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CheckForeign("counter"))).join());
            app.cache().clear();
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
        }
    }

    record CheckForeign(String selectedId) {
        @Apply List<Counter> apply() {
            var other = Fluxzero.get().modelRepository().forNamespace("other");
            assertNull(CommitAttempt.currentReplayContext(other));
            assertEquals(1, Graphs.lazyCurrent(selectedId, Counter.class, other).get().value());
            Counter before = Fluxzero.loadGraph(selectedId, Counter.class).get();
            return List.of(new Counter(before.counterId(), before.value() + 1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed", "options"})
    void replayDoesNotBorrowPendingValuesFromTheAmbientBatch(String route) {
        TestFixture.create().givenCommands(new CreateCounter("counter"),
                        new IncrementAndObserve("counter", "receipt", route))
                .whenExecuting(fc -> {
                    fc.cache().clear();
                    var messages = List.of("stage", "read").stream()
                            .map(value -> new DeserializingMessage(new Message(value), MessageType.QUERY, fc.serializer()))
                            .toList();
                    DeserializingMessage.forEachInBatch(messages, current -> {
                        if (DeserializingMessage.getMessageBatchIndex() == 0) {
                            ModelBatchScope.stageOwned(((DefaultModelRepository) fc.modelRepository()).modelDefinitionCompiler(),
                                    null, CommitAttempt.fromChanges(-1L, List.of("counter"), Map.of("counter", Counter.class),
                                            current, List.of(Change.applied("counter", Counter.class, 1L, null,
                                                    new Counter("counter", 2), new Counter("counter", 99), null, null, false))));
                        } else {
                            assertEquals(99, Fluxzero.loadGraph("counter", Counter.class).get().value());
                            assertEquals(1, Fluxzero.loadModel("receipt", Receipt.class).get().observed());
                            assertNull(CommitAttempt.currentReplayContext(fc.modelRepository()));
                        }
                    });
                }).expectNoErrors();
    }

    @Model(searchable = false)
    record Receipt(@EntityId String receiptId, int observed) {}

    record IncrementAndObserve(String counterId, String receiptId, String route) {
        @Apply Counter increment(Counter before) { return new Counter(counterId, before.value() + 1); }
        @Apply Receipt observe() {
            Counter observed = switch (route) {
                case "model", "untyped-model", "batch-model" -> loadCounter(counterId, route);
                case "options" -> Fluxzero.get().modelRepository().loadGraph(counterId, Counter.class, Graph.Options.DEFAULT).get();
                default -> Fluxzero.loadGraph(counterId, Counter.class).get();
            };
            return new Receipt(receiptId, observed.value());
        }
    }

    private void verifyColdRead(Object increment) {
        try (Fluxzero app = appBuilder()
                .build(LocalClient.newInstance())) {
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(new CreateCounter("counter"))).join());
            app.apply(fc -> fc.executeModelCommit(Message.asMessage(increment)).join());
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
            app.cache().clear();
            assertEquals(2, app.apply(fc -> Fluxzero.loadModel("counter", Counter.class).get().value()).intValue());
        }
    }

    @Model(searchable = false)
    record Counter(@EntityId String counterId, int value) {
        @Apply Counter after(PhaseIncrement event) {
            Counter staged = Fluxzero.loadGraph(counterId, Counter.class).get();
            return new Counter(counterId, staged.value() + 1);
        }
    }

    private static Counter loadCounter(String id, String route) {
        return switch (route) {
            case "untyped-model" -> (Counter) Fluxzero.loadModel((Object) id).get();
            case "batch-model" -> Fluxzero.get().modelRepository().loadAll(List.of(id), Counter.class).getFirst().get();
            default -> Fluxzero.loadModel(id, Counter.class).get();
        };
    }

    record CreateCounter(String counterId) {
        @Apply Counter apply() { return new Counter(counterId, 1); }
    }

    record ManualIncrement(String selectedId, String route) {
        @Apply List<Counter> apply() {
            var message = DeserializingMessage.getCurrent();
            String key = message.getMessageId() + ":" + message.getMetadata().get(ModelEventMetadata.SUBSTEP);
            Set<String> active = replaying.get();
            // Earlier substeps may legitimately reconstruct here; only re-entry of this exact event is a cycle.
            if (!active.add(key)) { throw new AssertionError("Replay recursively re-entered the same transition"); }
            try {
                assertTrue(CommitAttempt.currentReplayContext(Fluxzero.get().modelRepository()) == null
                        || Entity.isLoading());
                Counter before = switch (route) {
                    case "untyped" -> (Counter) Fluxzero.loadGraph((Object) selectedId).get();
                    case "current" -> Fluxzero.loadCurrentGraph(selectedId, Counter.class).get();
                    case "literal" -> Fluxzero.loadGraph(selectedId, Counter.class, false).get();
                    case "current-literal" -> Fluxzero.loadCurrentGraph(selectedId, Counter.class, false).get();
                    case "refresh" -> Fluxzero.loadGraph(selectedId, Counter.class).current().get();
                    case "options" -> Fluxzero.get().modelRepository().loadGraph(selectedId, Counter.class, Graph.Options.DEFAULT).get();
                    case "model", "untyped-model", "batch-model" -> loadCounter(selectedId, route);
                    default -> Fluxzero.loadGraph(selectedId, Counter.class).get();
                };
                return List.of(new Counter(before.counterId(), before.value() + 1));
            } finally {
                active.remove(key);
                if (active.isEmpty()) { replaying.remove(); }
            }
        }
    }

    record InjectedIncrement(String counterId) {
        @Apply List<Counter> apply(Counter before) {
            return List.of(new Counter(before.counterId(), before.value() + 1));
        }
    }
}
