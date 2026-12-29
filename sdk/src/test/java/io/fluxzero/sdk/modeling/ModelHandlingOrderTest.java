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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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
        return TestFixture.createAsync(DefaultFluxzero.builder().configureDefaultConsumer(MessageType.COMMAND,
                        consumer -> consumer.toBuilder().handlingMode(mode).build()))
                .withProperty(ModelCommitPolicy.PROPERTY, policy.name())
                .withProperty(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                              ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE)
                .registerHandlers(new LogHandler(), Append.class, Register.class, AddPart.class, Limit.class,
                                  Create.class, Extend.class, Remove.class, RemovePart.class, Put.class);
    }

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
        Part part() { return new Part(partId, logId); }
    }

    record CountParts(@RoutingKey String logId) {}

    record CountPartsInWhole(@RoutingKey String logId) {}

    record CountLogs(@RoutingKey String key, String partId) {}

    record AppendInHandler(@RoutingKey String logId, String line) {}

    record Forward(@RoutingKey String logId, String line) {}

    record WithoutHandler(@RoutingKey String logId) {}

    record GetLines(@RoutingKey String logId) {}

    static class LogHandler {
        @HandleCommand
        void handle(AppendInHandler command) {
            Fluxzero.assertAndApply(new Append(command.logId(), command.line()));
        }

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
