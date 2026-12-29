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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Commands with the same routing key that arrive in one batch are handled in order: each sees the changes of the ones
 * before it. That holds for every commit policy, also if a consumer handles its messages on workers.
 */
class ModelHandlingOrderTest {

    static Stream<Arguments> policiesAndModes() {
        return Stream.of(ModelCommitPolicy.values()).filter(policy -> policy != ModelCommitPolicy.DEFAULT)
                .flatMap(policy -> Stream.of(ConsumerHandlingMode.SYNC, ConsumerHandlingMode.ASYNC)
                        .map(mode -> Arguments.of(policy, mode)));
    }

    private static TestFixture fixture(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        return fixture(policy, mode, true);
    }

    private static TestFixture fixture(ModelCommitPolicy policy, ConsumerHandlingMode mode, boolean awaitOutgoingWrites) {
        return TestFixture.createAsync(DefaultFluxzero.builder().configureDefaultConsumer(MessageType.COMMAND,
                        consumer -> consumer.toBuilder().handlingMode(mode).awaitOutgoingWrites(awaitOutgoingWrites).build()),
                                       new RemoteStorage())
                .withProperty(ModelCommitPolicy.PROPERTY, policy.name())
                .withProperty(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                              ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE)
                .registerHandlers(new LogHandler(), Append.class, Register.class, AddPart.class, Limit.class,
                                  Create.class, Extend.class, Remove.class, RemovePart.class, Put.class,
                                  AppendToWhole.class, Open.class, RegisterWithPart.class, AddParts.class,
                                  AppendAfter.class, MovePart.class, AppendToEmail.class, CopyLines.class);
    }

    /** Answers a commit after a moment, as a Runtime does, so that later commands are handled before that. */
    private static class RemoteStorage extends LocalClient {
        RemoteStorage() { super(null); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            return (EventStoreClient) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{EventStoreClient.class}, (proxy, method, arguments) -> {
                        if (arguments != null && arguments[0] instanceof CommitModels commit) {
                            return CompletableFuture.supplyAsync(() -> storage.commitModels(commit), LATER)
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

    private static final Executor LATER = CompletableFuture.delayedExecutor(2, TimeUnit.MILLISECONDS);

    /** Sends all commands at once, so that they arrive in one batch, and returns their results. */
    private static List<Object> sendTogether(Object... commands) {
        List<CompletableFuture<Object>> results = Fluxzero.sendCommands(commands);
        // Nothing answers a command that has no handler.
        return IntStream.range(0, commands.length).filter(i -> !(commands[i] instanceof WithoutHandler))
                .mapToObj(i -> results.get(i).join()).toList();
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void automaticAndOrdinaryHandlersSeeEachOthersChanges(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenApplying(fc -> sendTogether(
                        new Append("log", "a"), new AppendInHandler("log", "b"), new Append("log", "c"),
                        new WithoutHandler("log"), new AppendInHandler("log", "d"), new GetLines("log"),
                        new Append("log", "e")).get(4))
                .expectResult(List.of("a", "b", "c", "d"))
                .expectThat(fc -> assertEquals(List.of("a", "b", "c", "d", "e"),
                                               Fluxzero.loadModel("log", Log.class).get().lines()));
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void anAliasCanBeHandedOver(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenExecuting(fc -> sendTogether(IntStream.range(0, 10).boxed().flatMap(i -> Stream.of(
                        new Register("tenant", "account" + i, "shared"),
                        new Register("tenant", "account" + i, "released" + i))).toArray()))
                .expectNoErrors()
                .expectThat(fc -> IntStream.range(0, 10).forEach(i -> assertEquals(
                        "released" + i, Fluxzero.loadModel("account" + i, Account.class).get().email())));
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void aGraphContainsTheChildrenOfEarlierCommands(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).givenCommands(new Append("log", "a"))
                .whenApplying(fc -> {
                    sendTogether(new AddPart("log", "p1"), new AddPart("log", "p2"), new Limit("log"));
                    return Fluxzero.loadModel("log", Log.class).get().lines();
                })
                .expectResult(List.of("a", "2 parts"));
    }

    /** Not one of these updates accepts the state before the previous one. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void everyUpdateSeesThePreviousOne(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenExecuting(fc -> sendTogether(IntStream.range(0, 20).mapToObj(i -> "log" + i).flatMap(id -> Stream.of(
                        new Create(id), new Extend(id, "a"), new Remove(id), new Create(id), new Extend(id, "b"))).toArray()))
                .expectNoErrors()
                .expectThat(fc -> IntStream.range(0, 20).forEach(i -> assertEquals(
                        List.of("b"), Fluxzero.loadModel("log" + i, Log.class).get().lines())));
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void updatesOfAParentAndItsChildrenKeepTheirOrder(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).givenCommands(new Create("log"), new AddPart("log", "p1"))
                .whenApplying(fc -> {
                    sendTogether(new Limit("log"), new AddPart("log", "p2"), new Limit("log"), new RemovePart("log", "p1"),
                                 new Limit("log"));
                    List<String> lines = Fluxzero.loadModel("log", Log.class).get().lines();
                    sendTogether(new Remove("log"), new Create("log"), new AddPart("log", "p3"));
                    assertEquals(1, Fluxzero.loadModel("log", Log.class).children(Part.class).size());
                    return lines;
                })
                .expectResult(List.of("1 parts", "2 parts", "1 parts"));
    }

    /** A deletion takes the children along that are stored at that moment, not those of later messages. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aDeletionLeavesTheChildrenOfLaterCommands(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenExecuting(fc -> sendTogether(IntStream.range(0, 20).mapToObj(i -> "log" + i).flatMap(id -> Stream.of(
                        new Create(id), new Extend(id, "a"), new AddPart(id, id + "old"), new Remove(id),
                        new AddPart(id, id + "new"))).toArray()))
                .expectNoErrors()
                .expectThat(fc -> IntStream.range(0, 20).forEach(i -> {
                    assertFalse(Fluxzero.loadModel("log" + i + "old", Part.class).isPresent());
                    assertTrue(Fluxzero.loadModel("log" + i + "new", Part.class).isPresent());
                }));
    }

    /** It is only certain that a command is refused once the commands before it are stored. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aRefusedCommandDoesNotSeeLaterCommands(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "log" + i).map(id -> outcomes(
                        new Create(id), new AppendToWhole(id, id + "part", "a"), new AddPart(id, id + "part"))).distinct().toList())
                .expectResult(List.of(List.of(true, false, true)));
    }

    /** Storage refuses the first command, so that the second one changes another Model than it seemed to do at first. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void anUpdateFollowsOneThatTurnsOutToChangeItsModel(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .givenCommands(new Create("other"), new Register("key", "a1", "taken"))
                .givenCommands(IntStream.range(0, 10).mapToObj(i -> "log" + i).flatMap(id -> Stream.of(
                        new Create(id), new AddPart(id, id + "part"))).toArray())
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "log" + i).map(id -> {
                    assertEquals(List.of(false, true, true), outcomes(
                            new RegisterWithPart(id, id + "account", "taken", id + "part", "other"),
                            new AppendToWhole(id, id + "part", "a"), new Extend(id, "b")));
                    return Fluxzero.loadModel(id, Log.class).get().lines();
                }).distinct().toList())
                .expectResult(List.of(List.of("a", "b")));
    }

    /** Storage refuses the first command, so that the second one is accepted after all, and with it the third one. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aCommandIsNotRefusedBeforeEarlierOnesAreDecided(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .givenCommands(new Register("key", "a1", "taken"))
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "log" + i).map(id -> outcomes(
                        new Register(id, id + "account", "taken"), new Open(id, id + "account", id + "free"),
                        new Extend(id, "a"))).distinct().toList())
                .expectResult(List.of(List.of(false, true, true)));
    }

    /** Commands that each add children to the same parent are not evaluated again, or stored one after another. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void addingChildrenToOneParentIsIndependent(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        AddParts.evaluated.set(0);
        fixture(policy, mode).givenCommands(new Create("log"))
                .whenExecuting(fc -> sendTogether(IntStream.range(0, 20).mapToObj(
                        i -> new AddParts("key" + i, "log")).toArray()))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(20, AddParts.evaluated.get()))
                .expectThat(fc -> assertEquals(40, Fluxzero.loadModel("log", Log.class).children(Part.class).size()));
    }

    /** The first handler waits for a command of the next batch, and the second one for the result of the first. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aConsumerThatSendsCommandsToItselfDoesNotHang(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode, false).givenCommands(new Append("log", "x"))
                .whenExecuting(fc -> sendTogether(new Forward("log", "a"), new GetLines("log"), new Append("log", "b")))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(3, Fluxzero.loadModel("log", Log.class).get().lines().size()));
    }

    /** The second command reads everything as of one moment, which can be before the first one is stored. */
    @ParameterizedTest @EnumSource(ConsumerHandlingMode.class)
    void aRuleSeesAnEarlierCommandThatIsStoredWhileItReads(ConsumerHandlingMode mode) {
        AppendAfter.stored = new CompletableFuture<>();
        fixture(ModelCommitPolicy.ASYNC_AFTER_HANDLER_AWAIT_AFTER_BATCH, mode)
                .givenCommands(new Create("log"), new Create("other"))
                .registerHandlers(new Object() {
                    @HandleEvent
                    void handle(Append event) { AppendAfter.stored.complete(null); }
                })
                .whenExecuting(fc -> sendTogether(new Append("other", "a"), new AppendAfter("log", "b")))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(List.of("b"), Fluxzero.loadModel("log", Log.class).get().lines()));
    }

    /** A document has no earlier versions, so the one that the deletion read is gone once the first command is stored. */
    @ParameterizedTest @EnumSource(ConsumerHandlingMode.class)
    void aDocumentCanBeDeletedRightAfterItIsChanged(ConsumerHandlingMode mode) {
        AppendAfter.stored = new CompletableFuture<>();
        fixture(ModelCommitPolicy.ASYNC_AFTER_HANDLER_AWAIT_AFTER_BATCH, mode)
                .registerHandlers(Write.class, DeleteAfter.class, new Object() {
                    @HandleEvent
                    void handle(Write event) {
                        if (event.text().equals("b")) { AppendAfter.stored.complete(null); }
                    }
                })
                .givenCommands(new Write("note", "a"))
                .whenExecuting(fc -> sendTogether(new Write("note", "b"), new DeleteAfter("note")))
                .expectNoErrors()
                .expectThat(fc -> assertFalse(Fluxzero.loadModel("note", Note.class).isPresent()));
    }

    /** As above, but the document is found by its alias. */
    @ParameterizedTest @EnumSource(ConsumerHandlingMode.class)
    void aDocumentCanBeReadRightAfterItIsChanged(ConsumerHandlingMode mode) {
        AppendAfter.stored = new CompletableFuture<>();
        fixture(ModelCommitPolicy.ASYNC_AFTER_HANDLER_AWAIT_AFTER_BATCH, mode)
                .registerHandlers(Write.class, WritePage.class, Quote.class, new Object() {
                    @HandleEvent
                    void handle(WritePage event) {
                        if (event.text().equals("b")) { AppendAfter.stored.complete(null); }
                    }
                })
                .givenCommands(new Write("note", "none"), new WritePage("page", "title", "a"))
                .whenExecuting(fc -> sendTogether(new WritePage("page", "title", "b"), new Quote("note", "title")))
                .expectNoErrors()
                .expectThat(fc -> assertEquals("b", Fluxzero.loadModel("note", Note.class).get().text()));
    }

    /** Whether anything else is stored yet makes no difference. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aHandlerChangesTheGraphOfAPendingModel(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenApplying(fc -> Stream.of("first", "second").flatMap(id -> Stream.of(
                        sendTogether(new Create(id), new ExtendGraph(id, "a"), new GetLines(id)).get(2),
                        sendTogether(new Create(id + "removed"), new RemoveGraph(id + "removed"), new Exists(id + "removed")).get(2)))
                        .toList())
                .expectResult(List.of(List.of("a"), false, List.of("a"), false))
                .expectThat(fc -> {
                    assertEquals(List.of("a"), Fluxzero.loadCurrentGraph("first", Log.class).get().lines());
                    assertTrue(Fluxzero.loadCurrentGraph("firstremoved", Log.class).isEmpty());
                    assertTrue(Fluxzero.loadCurrentGraph("secondremoved", Log.class).isEmpty());
                });
    }

    /** The function already reads one of the parts, which must not hide what the other earlier command added. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aStagedGraphContainsTheChildrenOfEarlierCommands(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).givenCommands(new Append("log", "a"), new Append("other", "b"), new AddPart("other", "p1"))
                .whenApplying(fc -> sendTogether(new MovePart("log", "p1"), new AddPart("log", "p2"), new RemoveParts("log", "p1")).get(2))
                .expectResult(List.of("p1", "p2"))
                .expectThat(fc -> {
                    Graph<Log> log = Fluxzero.loadCurrentGraph("log", Log.class);
                    assertEquals(List.of("a", "part of log"), log.get().lines());
                    assertEquals(List.of(), log.childModels(Part.class));
                });
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void thePreviousValueOfAPendingChangeIsKnown(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).givenCommands(new Append("log", "a"))
                .whenApplying(fc -> {
                    List<Object> results = sendTogether(new GetPreviousLines("log"), new Append("log", "b"), new GetPreviousLines("log"),
                                                        new Append("log", "c"), new GetPreviousLines("log"));
                    return List.of(results.get(0), results.get(2), results.get(4));
                })
                .expectResult(List.of(List.of("none"), List.of("a"), List.of("a", "b")));
    }

    @ParameterizedTest @MethodSource("policiesAndModes")
    void aDeletedParentHasTheChildrenThatFollow(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).givenCommands(new Create("log"), new Create("other"), new AddPart("other", "moved"))
                .whenApplying(fc -> sendTogether(new Remove("log"), new AddPart("log", "p1"), new CountParts("log"),
                                                 new MovePart("log", "moved"), new CountParts("log")))
                .expectResult(result -> result.get(2).equals(1) && result.get(4).equals(2))
                .expectThat(fc -> assertEquals(2, Fluxzero.loadCurrentGraph("log", Log.class).children(Part.class).size()));
    }

    /** Storage refuses the first command, so that the second one has another result than it seemed to have at first. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aQueryShowsWhatIsStored(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .givenCommands(new Register("key", "a1", "taken"), new Register("key", "a2", "free"))
                .whenApplying(fc -> {
                    List<CompletableFuture<Object>> results = Fluxzero.sendCommands(
                            new Register("key", "a2", "taken"), new AppendToEmail("key", "a2", "x"), new GetEmail("key", "a2"));
                    return results.stream().map(result -> result.handle((r, e) -> e == null).join()).toList().equals(
                            List.of(false, true, true)) ? results.get(2).join() : "unexpected";
                })
                .expectResult("freex")
                .expectThat(fc -> assertEquals("freex", Fluxzero.loadCurrentGraph("a2", Account.class).get().email()));
    }

    /** At first, the second command seems to be refused. Once storage has refused the first one, it is not. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aHandlerSeesACommandThatTurnsOutToBeAccepted(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors().registerHandlers(AppendUnless.class)
                .givenCommands(new Register("key", "a1", "taken"), new Register("key", "a2", "free"), new Create("log"))
                .whenApplying(fc -> {
                    List<CompletableFuture<Object>> results = Fluxzero.sendCommands(
                            new Register("log", "a2", "taken"), new AppendUnless("log", "a2", "taken"), new GetLines("log"));
                    assertEquals(List.of(false, true, true), results.stream().map(result -> result.handle((r, e) -> e == null).join()).toList());
                    return results.getLast().join();
                })
                .expectResult(List.of("x"));
    }

    /** An earlier command read what a later handler changes. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aHandlerDoesNotOvertakeACommandThatReadsWhatItChanges(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "log" + i).map(id -> {
                    sendTogether(new Create(id), new Create(id + "copy"));
                    sendTogether(new CopyLines(id, id + "copy"), new AppendInHandler(id, "a"));
                    return Fluxzero.loadModel(id + "copy", Log.class).get().lines();
                }).distinct().toList())
                .expectResult(List.of(List.of("0 lines")));
    }

    /** The parent has its own commit policy, which stores its changes right after their handler. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aCommandDoesNotOvertakeOneWithAnotherCommitPolicy(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).registerHandlers(PutHub.class, PutSpoke.class, CopyHub.class)
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "hub" + i).map(id -> {
                    sendTogether(new PutHub(id, 1), new PutSpoke(id + "spoke", id));
                    sendTogether(new CopyHub(id, id + "spoke"), new PutHub(id, 100));
                    return Fluxzero.loadModel(id + "spoke", Spoke.class).get().number();
                }).distinct().toList())
                .expectResult(List.of(1));
    }

    /** The rule of the parent refuses the second command, whatever the third one does to it. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aRuleOfAParentDoesNotSeeLaterCommands(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors().registerHandlers(PutGuard.class, PutGuarded.class, OpenAll.class)
                .whenApplying(fc -> IntStream.range(0, 10).mapToObj(i -> "guard" + i).map(id -> {
                    sendTogether(new PutGuard(id, true), new PutGuarded(id, id + "child", 1));
                    List<Boolean> outcomes = outcomes(new PutGuard(id, false), new PutGuarded(id, id + "child", 2),
                                                      new OpenAll(id));
                    return List.of(outcomes, Fluxzero.loadModel(id + "child", Guarded.class).get().number());
                }).distinct().toList())
                .expectResult(List.of(List.of(List.of(true, false, true), 11)));
    }

    /** It handles the event before the next command of the batch, and must not wait for the command it belongs to. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aLocalEventHandlerReadsAndChangesTheModel(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).registerHandlers(new Object() {
                    @LocalHandler
                    @HandleEvent
                    void handle(Append event) {
                        if (event.line().length() == 1) {
                            List<String> lines = Fluxzero.loadModel(event.logId(), Log.class).get().lines();
                            Fluxzero.assertAndApply(new Append(event.logId(), "after " + lines.getLast()));
                        }
                    }
                }).givenCommands(new Create("log"))
                .whenApplying(fc -> sendTogether(new Append("log", "a"), new Append("log", "b"), new GetLines("log")).getLast())
                .expectResult(List.of("a", "after a", "b", "after b"));
    }

    private static List<Boolean> outcomes(Object... commands) {
        return Fluxzero.sendCommands(commands).stream().map(result -> result.handle((r, e) -> e == null).join()).toList();
    }

    /** What a query reads is not stored yet. It only fails with a command if it shows a change of that command. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aRefusedCommandDoesNotAffectQueriesOfOtherModels(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .givenCommands(new Create("log"), new Create("other"), new AddPart("log", "p1"), new AddPart("other", "p2"),
                               new Register("log", "a1", "taken"))
                .whenApplying(fc -> {
                    // Storage refuses the second command, because of its alias.
                    List<CompletableFuture<Object>> results = Fluxzero.sendCommands(
                            new Append("log", "a"), new RegisterWithPart("log", "a2", "taken", "p3", "other"),
                            new CountParts("log"), new CountPartsInWhole("log"), new CountLogs("log", "p1"));
                    return results.stream().map(result -> result.handle((r, e) -> e == null ? r : "refused").join()).toList();
                })
                .expectResult(result -> result.subList(1, 5).equals(List.of("refused", 1, 1, 1)));
    }

    /** The ID of a Model is only read when it is the turn of its command, so that the error handler decides. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aCommandWithoutAnIdDoesNotAffectOthers(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode).ignoringErrors()
                .whenApplying(fc -> {
                    List<CompletableFuture<Object>> results = Fluxzero.sendCommands(
                            new Put("a", "a"), new Put(null, "b"), new Put("c", "c"));
                    return results.stream().map(result -> result.handle((r, e) -> e == null).join()).toList();
                })
                .expectResult(List.of(true, false, true))
                .expectThat(fc -> assertEquals(List.of(true, true), Stream.of("a", "c").map(
                        id -> Fluxzero.loadModel(id, Item.class).isPresent()).toList()));
    }

    /** The command that the first handler sends arrives in the next batch. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aCommandDoesNotWaitForALaterResultOfAnEarlierHandler(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        fixture(policy, mode)
                .whenExecuting(fc -> sendTogether(new Forward("log", "b"), new Append("log", "a")))
                .expectNoErrors()
                .expectThat(fc -> assertEquals(List.of("a", "b"), Fluxzero.loadModel("log", Log.class).get().lines()));
    }

    @ParameterizedTest @EnumSource(names = {"SYNC_AFTER_HANDLER", "ASYNC_AFTER_HANDLER", "ASYNC_AFTER_HANDLER_AWAIT_AFTER_BATCH"})
    void aSlowHandlerOnlyDelaysItsOwnRoutingKey(ModelCommitPolicy policy) {
        fixture(policy, ConsumerHandlingMode.ASYNC)
                .whenExecuting(fc -> {
                    CountDownLatch released = new CountDownLatch(1);
                    fc.registerHandlers(new Object() {
                        @HandleCommand
                        void handle(WithoutHandler command) throws InterruptedException { released.await(); }
                    });
                    List<CompletableFuture<Object>> results = Fluxzero.sendCommands(
                            new WithoutHandler("a"), new Append("a", "1"), new Append("b", "1"), new Append("c", "1"));
                    results.get(2).join();
                    results.get(3).join();
                    assertFalse(results.get(1).isDone());
                    released.countDown();
                    results.forEach(CompletableFuture::join);
                })
                .expectNoErrors();
    }

    /** Later batches are handled while an upload is not complete yet, so its handler cannot be waited for. */
    @ParameterizedTest @MethodSource("policiesAndModes")
    void aCommandDoesNotWaitForTheRestOfAnUpload(ModelCommitPolicy policy, ConsumerHandlingMode mode) {
        CompletableFuture<byte[]> uploaded = new CompletableFuture<>();
        CompletableFuture<String> stored = new CompletableFuture<>();
        fixture(policy, mode).registerHandlers(new Object() {
                    @HandleCommand
                    void handle(InputStream upload) throws IOException { uploaded.complete(upload.readAllBytes()); }

                    @HandleEvent
                    void handle(Append event) { stored.complete(event.logId()); }
                })
                .whenExecuting(fc -> {
                    SerializedMessage command = new SerializedMessage(
                            fc.serializer().serialize(new Append("log", "a")), Metadata.empty(), "append",
                            System.currentTimeMillis());
                    command.setSegment(0);
                    fc.client().getGatewayClient(MessageType.COMMAND).append(Guarantee.STORED, chunk(0, false), command).join();
                    assertEquals("log", stored.join());
                    assertFalse(uploaded.isDone());
                    fc.client().getGatewayClient(MessageType.COMMAND).append(Guarantee.STORED, chunk(1, true)).join();
                    assertEquals(2, uploaded.join().length);
                })
                .expectNoErrors();
    }

    private static SerializedMessage chunk(int index, boolean last) {
        SerializedMessage result = new SerializedMessage(
                new Data<>(new byte[]{1}, byte[].class.getName(), 0, "application/octet-stream"),
                Metadata.of(HasMetadata.FIRST_CHUNK, index == 0, HasMetadata.FINAL_CHUNK, last, HasMetadata.CHUNK_INDEX, index),
                "upload", System.currentTimeMillis());
        result.setSegment(0);
        return result;
    }

    @Model
    record Item(@EntityId String itemId) {}

    @Model
    record Log(@EntityId String logId, List<String> lines) {
        Log with(String line) {
            List<String> result = new ArrayList<>(lines);
            result.add(line);
            return new Log(logId, List.copyOf(result));
        }
    }

    @Model
    record Part(@EntityId String partId, @Parent(Log.class) String logId) {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Note(@EntityId String noteId, String text) {}

    record Write(@RoutingKey String noteId, String text) {
        @Apply
        Note apply(@Nullable Note note) { return new Note(noteId, text); }
    }

    @Model(persistence = ModelPersistence.DOCUMENT, cached = false)
    record Page(@EntityId String pageId, @Alias String title, String text) {}

    record WritePage(String pageId, @RoutingKey String title, String text) {
        @Apply
        Page apply(@Nullable Page page) { return new Page(pageId, title, text); }
    }

    record AppendUnless(@RoutingKey String logId, String accountId, String email) {
        @AssertLegal
        void check(Account account) { if (email.equals(account.email())) { throw new IllegalCommandException("Email is " + email); } }

        @Apply
        Log apply(Log log) { return log.with("x"); }
    }

    record Quote(String noteId, @RoutingKey String title) {
        @Apply
        Note apply(Note note) {
            AppendAfter.stored.join();
            return new Note(noteId, Fluxzero.loadModel(title, Page.class).get().text());
        }
    }

    /** Deletes a note once an earlier change of it is stored. */
    record DeleteAfter(@RoutingKey String noteId) {
        @AssertLegal
        void check(Note note) { AppendAfter.stored.join(); }

        @Apply
        Note apply(Note note) { return null; }
    }

    @Model
    record Account(@EntityId String accountId, @Alias String email) {}

    record Append(@RoutingKey String logId, String line) {
        @Apply
        Log apply(@Nullable Log log) { return (log == null ? new Log(logId, List.of()) : log).with(line); }
    }

    record AddPart(@RoutingKey String logId, String partId) {
        @Apply
        Part apply() { return new Part(partId, logId); }
    }

    /** Records how many parts the log has when this is applied. */
    record Limit(@RoutingKey String logId) {
        @Apply
        Log apply(Graph<Log> log) { return log.get().with(log.children(Part.class).size() + " parts"); }
    }

    /** Removes all parts of a log, and notes in it of which log the given part was. */
    record RemoveParts(@RoutingKey String logId, String partId) {}

    record RemovePart(@RoutingKey String logId, String partId) {
        @Apply
        Part apply(Part part) { return null; }
    }

    record Create(@RoutingKey String logId) {
        @Apply
        Log apply() { return new Log(logId, List.of()); }
    }

    record Extend(@RoutingKey String logId, String line) {
        @Apply
        Log apply(Log log) { return log.with(line); }
    }

    record Remove(@RoutingKey String logId) {
        @Apply
        Log apply(Log log) { return null; }
    }

    record Put(String itemId, @RoutingKey String key) {
        @Apply
        Item apply(@Nullable Item item) { return new Item(itemId); }
    }

    record Register(@RoutingKey String tenantId, String accountId, String email) {
        @Apply
        Account apply(@Nullable Account account) { return new Account(accountId, email); }
    }

    /** Creates an account and a part of another log. */
    record RegisterWithPart(@RoutingKey String key, String accountId, String email, String partId, String logId) {
        @Apply
        Account account() { return new Account(accountId, email); }

        @Apply
        Part part(@Nullable Part part) { return new Part(partId, logId); }
    }

    /** Appends a line to the log that has the part. */
    record AppendToWhole(@RoutingKey String key, String partId, String line) {
        @Apply
        Log apply(Part part, Log log) { return log.with(line); }
    }

    record MovePart(@RoutingKey String logId, String partId) {
        @Apply
        Part apply(Part part) { return new Part(partId, logId); }
    }

    record AppendToEmail(@RoutingKey String key, String accountId, String text) {
        @Apply
        Account apply(Account account) { return new Account(accountId, account.email() + text); }
    }

    /** Records how many lines another log has. */
    record CopyLines(@RoutingKey String key, String logId) {
        @Apply
        Log apply(Log log) { return log.with(Fluxzero.loadModel(key, Log.class).get().lines().size() + " lines"); }
    }

    @Model(commitPolicy = ModelCommitPolicy.SYNC_AFTER_HANDLER)
    record Hub(@EntityId String hubId, int number) {}

    @Model
    record Spoke(@EntityId String spokeId, @Parent(Hub.class) String hubId, int number) {}

    record PutHub(@RoutingKey String hubId, int number) {
        @Apply
        Hub apply(@Nullable Hub hub) { return new Hub(hubId, number); }
    }

    record PutSpoke(String spokeId, @RoutingKey String hubId) {
        @Apply
        Spoke apply() { return new Spoke(spokeId, hubId, 0); }
    }

    record CopyHub(@RoutingKey String key, String spokeId) {
        @Apply
        Spoke apply(Graph<Spoke> spoke) { return new Spoke(spokeId, key, spoke.parentModel(Hub.class).orElseThrow().number()); }
    }

    @Model
    record Guard(@EntityId String guardId, boolean open) {
        @AssertLegal(cascade = true)
        void check(PutGuarded update) {
            if (!open) { throw new IllegalCommandException("Closed"); }
        }
    }

    @Model
    record Guarded(@EntityId String guardedId, @Parent(Guard.class) String guardId, int number) {}

    record PutGuard(@RoutingKey String guardId, boolean open) {
        @Apply
        Guard apply(@Nullable Guard guard) { return new Guard(guardId, open); }
    }

    record PutGuarded(@RoutingKey String guardId, String guardedId, int number) {
        @Apply
        Guarded apply(@Nullable Guarded guarded) { return new Guarded(guardedId, guardId, number); }
    }

    record OpenAll(@RoutingKey String guardId) {
        @Apply
        List<Object> apply(Graph<Guard> guard) {
            return Stream.<Object>concat(Stream.of(new Guard(guardId, true)), guard.childModels(Guarded.class).stream()
                    .map(g -> new Guarded(g.guardedId(), guardId, g.number() + 10))).toList();
        }
    }

    /** Creates an account that does not exist yet, and a log. */
    record Open(@RoutingKey String logId, String accountId, String email) {
        @AssertLegal
        void check(@Nullable Account account) {
            if (account != null) { throw new IllegalCommandException("Account exists"); }
        }

        @Apply
        Account account() { return new Account(accountId, email); }

        @Apply
        Log log() { return new Log(logId, List.of()); }
    }

    /** Appends a line if another log has one, once that is stored. */
    record AppendAfter(String logId, String line) {
        static CompletableFuture<Void> stored;

        @AssertLegal
        void check(Log log) {
            stored.join();
            if (Fluxzero.loadModel("other", Log.class).get().lines().isEmpty()) { throw new IllegalCommandException("Too early"); }
        }

        @Apply
        Log apply(Log log) { return log.with(line); }

        @RoutingKey
        String key() { return "other"; }
    }

    record AddParts(@RoutingKey String key, String logId) {
        static final AtomicInteger evaluated = new AtomicInteger();

        @InterceptApply
        List<AddPart> parts() {
            evaluated.incrementAndGet();
            return List.of(new AddPart(logId, key + "a"), new AddPart(logId, key + "b"));
        }
    }

    record CountParts(@RoutingKey String logId) {}

    record CountPartsInWhole(@RoutingKey String logId) {}

    record CountLogs(@RoutingKey String key, String partId) {}

    record AppendInHandler(@RoutingKey String logId, String line) {}

    record ExtendGraph(@RoutingKey String logId, String line) {}

    record RemoveGraph(@RoutingKey String logId) {}

    record Exists(@RoutingKey String logId) {}

    record GetPreviousLines(@RoutingKey String logId) {}

    record GetEmail(@RoutingKey String key, String accountId) {}

    record Forward(@RoutingKey String logId, String line) {}

    record WithoutHandler(@RoutingKey String logId) {}

    record GetLines(@RoutingKey String logId) {}

    static class LogHandler {
        @HandleCommand
        List<String> handle(RemoveParts command) {
            Graph<Log> log = Fluxzero.loadModel(command.logId(), Log.class).stageChanges();
            log.update(value -> value.with("part of " + Fluxzero.loadModel(command.partId(), Part.class).get().logId()));
            List<Graph<Part>> parts = log.children(Part.class);
            parts.forEach(Graph::delete);
            log.commit();
            return parts.stream().map(part -> part.id().toString()).sorted().toList();
        }

        @HandleCommand
        void handle(AppendInHandler command) {
            Fluxzero.assertAndApply(new Append(command.logId(), command.line()));
        }

        @HandleCommand
        void handle(ExtendGraph command) {
            Fluxzero.loadModel(command.logId(), Log.class).update(log -> log.with(command.line()));
        }

        @HandleCommand
        void handle(RemoveGraph command) { Fluxzero.loadModel(command.logId(), Log.class).delete(); }

        @HandleCommand
        boolean handle(Exists query) { return Fluxzero.loadModel(query.logId(), Log.class).isPresent(); }

        @HandleCommand
        List<String> handle(GetPreviousLines query) {
            Graph<Log> previous = Fluxzero.loadModel(query.logId(), Log.class).previous();
            return previous == null ? List.of("none") : previous.get().lines();
        }

        @HandleCommand
        String handle(GetEmail query) { return Fluxzero.loadModel(query.accountId(), Account.class).get().email(); }

        @HandleCommand
        CompletableFuture<Object> handle(Forward command) {
            return Fluxzero.sendCommand(new Append(command.logId(), command.line()));
        }

        @HandleCommand
        int handle(CountParts query) {
            return Fluxzero.loadModel(query.logId(), Log.class).children(Part.class).size();
        }

        @HandleCommand
        int handle(CountPartsInWhole query) {
            return (int) Fluxzero.loadModel(query.logId(), Log.class).stream().filter(g -> g.get() instanceof Part).count();
        }

        @HandleCommand
        int handle(CountLogs query) {
            assertTrue(Fluxzero.loadModel(query.partId(), Part.class).ancestor(Log.class).isPresent());
            return Fluxzero.loadModel(query.partId(), Part.class).parents().size();
        }

        @HandleCommand
        List<String> handle(GetLines command) { return Fluxzero.loadModel(command.logId(), Log.class).get().lines(); }
    }
}
