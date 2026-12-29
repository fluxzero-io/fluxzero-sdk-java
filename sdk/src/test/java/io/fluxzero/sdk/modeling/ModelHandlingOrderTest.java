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
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
                .registerHandlers(new LogHandler(), Append.class, Register.class, AddPart.class, Limit.class);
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

    record Register(@RoutingKey String tenantId, String accountId, String email) {
        @Apply
        Account apply(@Nullable Account account) { return new Account(accountId, email); }
    }

    record AppendInHandler(@RoutingKey String logId, String line) {}

    record WithoutHandler(@RoutingKey String logId) {}

    record GetLines(@RoutingKey String logId) {}

    static class LogHandler {
        @HandleCommand
        void handle(AppendInHandler command) {
            Fluxzero.assertAndApply(new Append(command.logId(), command.line()));
        }

        @HandleCommand
        List<String> handle(GetLines command) { return Fluxzero.loadModel(command.logId(), Log.class).get().lines(); }
    }
}
