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

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Messages that arrive in one batch have the same results as messages that each arrive once the previous one is stored:
 * for every sequence of three steps that change or read a parent and its child, in every way that an application can.
 */
class ModelBatchMatrixTest {
    private static final Map<String, Function<String, Object>> STEPS = new LinkedHashMap<>();

    static {
        STEPS.put("CREATE", CreateBox::new);
        STEPS.put("ADD", AddToBox::new);
        STEPS.put("CLOSE", CloseBox::new);
        STEPS.put("DELETE", DeleteBox::new);
        STEPS.put("TAKE_ALIAS", TakeName::new);
        STEPS.put("COUNT_PARTS", CountParts::new);
        STEPS.put("PUT_PART", PutPart::new);
        STEPS.put("MOVE_PART", MovePart::new);
        STEPS.put("DELETE_PART", DeletePart::new);
        STEPS.put("COPY_TO_PART", CopyToPart::new);
        STEPS.put("CHANGE_BOTH", ChangeBoth::new);
        STEPS.put("HANDLER_ADD", id -> new InHandler(id, "add"));
        STEPS.put("HANDLER_UPDATE_GRAPH", id -> new InHandler(id, "update"));
        STEPS.put("HANDLER_DELETE_GRAPH", id -> new InHandler(id, "delete"));
        STEPS.put("HANDLER_STAGE", id -> new InHandler(id, "stage"));
        STEPS.put("READ", id -> new InHandler(id, "read"));
    }

    private record Scenario(String id, List<String> steps) {
        /** The sum of the places of the steps, so that every pair of steps occurs with every last digit. */
        int number() {
            List<String> names = List.copyOf(STEPS.keySet());
            return steps.stream().mapToInt(names::indexOf).sum();
        }
    }

    /**
     * Every combination of a policy and a mode gets its own part of the sequences, in which all pairs of successive steps
     * occur. With 1 instead of 10, each of them gets all sequences.
     */
    private static final int PARTS = 10;
    private static final List<Scenario> SCENARIOS = scenarios();

    private static List<Scenario> scenarios() {
        List<Scenario> result = new ArrayList<>();
        STEPS.keySet().forEach(first -> STEPS.keySet().forEach(second -> STEPS.keySet().forEach(third ->
                result.add(new Scenario("s" + result.size(), List.of(first, second, third))))));
        return result;
    }

    static Stream<Arguments> settings() {
        return Stream.of(ModelCommitPolicy.values()).filter(policy -> policy != ModelCommitPolicy.DEFAULT).flatMap(
                policy -> Stream.of(ConsumerHandlingMode.SYNC, ConsumerHandlingMode.ASYNC).map(mode -> Arguments.of(policy, mode)));
    }

    @ParameterizedTest
    @MethodSource("settings")
    void aBatchHasTheSameResultsAsSeparateMessages(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        int part = (2 * policy.ordinal() + mode.ordinal()) % PARTS;
        List<Scenario> scenarios = SCENARIOS.stream().filter(scenario -> scenario.number() % PARTS == part).toList();
        List<List<Object>> oneByOne = run(scenarios, ModelCommitPolicy.SYNC_AFTER_HANDLER, ConsumerHandlingMode.SYNC, false);
        List<List<Object>> together = run(scenarios, policy, mode, true);
        List<String> differences = new ArrayList<>();
        for (int i = 0; i < scenarios.size(); i++) {
            if (!oneByOne.get(i).equals(together.get(i))) {
                differences.add(scenarios.get(i).steps() + "\n  one by one: " + oneByOne.get(i) + "\n  together:   " + together.get(i));
            }
        }
        assertEquals("", String.join("\n", differences.subList(0, Math.min(20, differences.size()))),
                     differences.size() + " of " + scenarios.size() + " scenarios differ");
    }

    /** Returns the results of the steps of every scenario, followed by what is stored in the end. */
    private static List<List<Object>> run(List<Scenario> scenarios, ModelCommitPolicy policy, ConsumerHandlingMode mode, boolean together) {
        List<List<Object>> results = new ArrayList<>();
        TestFixture.createAsync(DefaultFluxzero.builder().configureDefaultConsumer(
                        MessageType.COMMAND, consumer -> consumer.toBuilder().handlingMode(mode).build()), new RemoteStorage())
                .ignoringErrors()
                .withProperty(ModelCommitPolicy.PROPERTY, policy.name())
                .withProperty(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                              ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE)
                .registerHandlers(new Handler(), CreateBox.class, AddToBox.class, CloseBox.class, DeleteBox.class, TakeName.class,
                                  CountParts.class, PutPart.class, MovePart.class, DeletePart.class, CopyToPart.class, ChangeBoth.class)
                .whenExecuting(fc -> {
                    send(List.of(new CreateBox("taken"), new CreateBox("other"))).forEach(CompletableFuture::join);
                    send(List.of(new TakeName("taken"))).forEach(CompletableFuture::join);
                    send(scenarios.stream().<Object>map(s -> new CreateBox(s.id())).toList()).forEach(CompletableFuture::join);
                    send(scenarios.stream().<Object>map(s -> new PutPart(s.id())).toList()).forEach(CompletableFuture::join);
                    List<CompletableFuture<Object>> outcomes = new ArrayList<>();
                    if (together) {
                        outcomes.addAll(send(scenarios.stream().flatMap(s -> s.steps().stream().map(
                                step -> STEPS.get(step).apply(s.id()))).toList()));
                    } else {
                        List<List<CompletableFuture<Object>>> rounds = Stream.of(0, 1, 2).map(round -> {
                            List<CompletableFuture<Object>> sent = send(scenarios.stream().map(
                                    s -> STEPS.get(s.steps().get(round)).apply(s.id())).toList());
                            sent.forEach(CompletableFuture::join);
                            return sent;
                        }).toList();
                        for (int i = 0; i < scenarios.size(); i++) {
                            for (List<CompletableFuture<Object>> round : rounds) { outcomes.add(round.get(i)); }
                        }
                    }
                    for (int i = 0; i < scenarios.size(); i++) {
                        String id = scenarios.get(i).id();
                        List<Object> result = new ArrayList<>();
                        outcomes.subList(3 * i, 3 * i + 3).forEach(outcome -> result.add(outcome.join()));
                        result.add(describe(Fluxzero.loadCurrentGraph(id, Box.class)));
                        result.add(String.valueOf(Fluxzero.loadCurrentGraph(id + "part", Part.class).get()));
                        results.add(result);
                    }
                })
                .expectSuccessfulResult();
        return results;
    }

    private static List<CompletableFuture<Object>> send(List<Object> commands) {
        return Fluxzero.sendCommands(commands.toArray()).stream().map(result -> result.handle(
                (value, error) -> error == null ? value == null ? "done" : value : describe(error))).toList();
    }

    private static Object describe(Throwable error) {
        Throwable cause = error.getCause() == null ? error : error.getCause();
        return cause instanceof IllegalCommandException ? cause.getMessage() : cause.getClass().getSimpleName();
    }

    private static String describe(Graph<Box> box) {
        Graph<Box> previous = box.previous();
        return box.get() + ", previously " + (previous == null ? null : previous.get()) + ", with "
               + box.childModels(Part.class);
    }

    /** Answers a commit later, as a Runtime does, so that later messages are handled before that. */
    private static class RemoteStorage extends LocalClient {
        RemoteStorage() { super(null); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (arguments != null && arguments[0] instanceof CommitModels commit) {
                            return CompletableFuture.supplyAsync(() -> storage.commitModels(commit))
                                    .thenCompose(Function.identity());
                        }
                        try {
                            return method.invoke(storage, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Model record Box(@EntityId String boxId, int number, @Alias String name) {
        Box with(int number) { return new Box(boxId, number, name); }

        @AssertLegal(cascade = true)
        void check(PartChange change) { if (number < 0) { throw new IllegalCommandException("Box is closed"); } }
    }

    @Model record Part(@EntityId String partId, @Parent(Box.class) String boxId, int number) {}

    interface PartChange {}

    record CreateBox(@RoutingKey String boxId) { @Apply Box apply() { return new Box(boxId, 1, null); } }
    record AddToBox(@RoutingKey String boxId) { @Apply Box apply(@Nullable Box box) { return box == null ? new Box(boxId, 100, null) : box.with(box.number() + 10); } }
    record CloseBox(@RoutingKey String boxId) { @Apply Box apply(Box box) { return box.with(-1); } }
    record DeleteBox(@RoutingKey String boxId) { @Apply Box apply(Box box) { return null; } }
    /** Is refused by storage, as another box has the name. */
    record TakeName(@RoutingKey String boxId) { @Apply Box apply(Box box) { return new Box(boxId, box.number() + 1, "taken-name"); } }
    record CountParts(@RoutingKey String boxId) {
        @AssertLegal void check(@Nullable Box box) { if (box == null) { throw new IllegalCommandException("Box is missing"); } }
        @Apply Box apply(Graph<Box> box) { return box.get().with(1000 + box.children(Part.class).size()); }
    }

    record PutPart(@RoutingKey String boxId) implements PartChange {
        @Apply Part apply(@Nullable Part part) { return new Part(partId(), boxId, part == null ? 1 : part.number() + 1); }
        public String partId() { return boxId + "part"; }
    }
    record MovePart(@RoutingKey String boxId) {
        @Apply Part apply(Part part) { return new Part(partId(), "other", part.number()); }
        public String partId() { return boxId + "part"; }
    }
    record DeletePart(@RoutingKey String boxId) {
        @Apply Part apply(Part part) { return null; }
        public String partId() { return boxId + "part"; }
    }
    record CopyToPart(@RoutingKey String boxId) {
        @Apply Part apply(Graph<Part> part) { return new Part(partId(), boxId, part.parentModel(Box.class).map(Box::number).orElse(-5)); }
        public String partId() { return boxId + "part"; }
    }
    record ChangeBoth(@RoutingKey String boxId) {
        @Apply Box apply(Box box) { return box.with(box.number() + 2); }
        @Apply Part apply(Part part) { return new Part(partId(), part.boxId(), part.number() + 2); }
        public String partId() { return boxId + "part"; }
    }

    record InHandler(@RoutingKey String boxId, String action) {}

    static class Handler {
        @HandleCommand
        Object handle(InHandler command) {
            Graph<Box> box = Fluxzero.loadModel(command.boxId(), Box.class);
            switch (command.action()) {
                case "add" -> Fluxzero.assertAndApply(new AddToBox(command.boxId()));
                case "update" -> box.update(b -> b == null ? null : b.with(b.number() + 20));
                case "delete" -> box.delete();
                case "stage" -> box.stageChanges().assertAndApply(new AddToBox(command.boxId())).assertAndApply(new AddToBox(command.boxId())).commit();
                default -> { return describe(box); }
            }
            return "done";
        }
    }
}
