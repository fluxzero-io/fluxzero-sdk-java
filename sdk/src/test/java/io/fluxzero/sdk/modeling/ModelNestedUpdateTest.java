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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.validation.constraints.Positive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An update that an {@code @Apply} starts belongs to the commit of its own update: both are stored or neither is, and a
 * check stores nothing. The {@code @Apply} runs again when its Model is rebuilt. A legality check or
 * explicit update that it makes belongs to the moment its update was accepted, so a rebuild repeats neither.
 */
@Timeout(60)
class ModelNestedUpdateTest {
    private final List<TestFixture> fixtures = new ArrayList<>();

    @AfterEach
    void close() {
        fixtures.forEach(fixture -> fixture.getFluxzero().close());
    }

    /** Every way to start an update that is evaluated differently before it reaches the commit. */
    @ParameterizedTest
    @CsvSource({"UPDATE,false", "UPDATE,true", "ASYNC,false", "ALL,false", "GRAPH_UPDATE,false", "GRAPH,false"})
    void aTransferChangesBothAccountsWithTheirOwnEvents(Start start, boolean async) {
        Transfer transfer = new Transfer("a", "b", 10, start);
        var then = fixture(async).whenCommand(transfer).expectSuccessfulResult().expectNoErrors();
        if (start != Start.GRAPH) { then.expectOnlyEvents(transfer, new Deposit("b", 10)); }
        then.expectThat(fc -> {
            assertStored(90, 110);
            assertEquals(2, fc.eventStore().getEvents("a").count());
            assertEquals(2, fc.eventStore().getEvents("b").count());
        });
    }

    /** The nested update is checked against the values that the Graph changed in memory, too. */
    @Test
    void aCheckOfAGraphChecksTheNestedUpdateAndStoresNothing() {
        fixture(false).givenCommands(new Open("closed"), new Close("closed")).whenExecuting(fc -> {
            Graph<Account> account = Fluxzero.loadGraph("a", Account.class);
            account.assertLegal(new Transfer("a", "b", 10, Start.UPDATE));
            account.assertLegal(new Transfer("a", "a", 10, Start.UPDATE));
            assertThrows(IllegalCommandException.class,
                         () -> account.assertLegal(new Transfer("a", "closed", 10, Start.UPDATE)));
            assertThrows(IllegalCommandException.class,
                         () -> account.stageChanges().apply(new Close("a")).assertLegal(new Transfer("a", "a", 10, Start.UPDATE)));
        }).expectNoErrors().expectNoEvents().expectThat(fc -> assertStored(100, 100));
    }

    @ParameterizedTest
    @EnumSource(Ignore.class)
    void ignoringTheFailureOfANestedUpdateStillRefusesBoth(Ignore ignore) {
        IgnoringTransfer transfer = new IgnoringTransfer("a", "b", -1, ignore);
        fixture(false).whenCommand(transfer).expectExceptionalResult(ValidationException.class).expectNoEvents()
                .andThen().whenExecuting(fc -> Fluxzero.assertLegal(transfer))
                .expectExceptionalResult(ValidationException.class);
    }

    /** What a rule stores is a commit of its own, so repeating an update without a conflict would store it twice. */
    @Test
    void aRuleThatStoresSomethingRunsOnce() {
        LocalClient client = accounts();
        commit(client, new Open("audit"));
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                Fluxzero.loadModel("a", Account.class).get();
                Fluxzero.assertAndApply(new AuditedDeposit("a", "b", "audit"));
            });
        }
        assertBalances(client, 100, 110);
        assertEquals(101, balance(client, "audit"));
    }

    @Test
    void atomicGraphUpdatesFailOnAnotherThreadOfARebuild() {
        try (Fluxzero app = app(accounts())) {
            app.apply(fc -> {
                Graph<Account> account = Fluxzero.loadCurrentGraph("a", Account.class);
                Object token = ImmutableRoot.enterReplay(null);
                try {
                    // A captured context reaches other threads, unlike Entity.isLoading().
                    assertThrows(IllegalStateException.class, () -> account.updateAndGet(
                            graph -> graph.update(value -> new Account("a", 0, false))));
                } finally {
                    ImmutableRoot.exitReplay(token);
                }
                assertEquals(100, Fluxzero.loadModel("a", Account.class).get().balance());
                return null;
            });
        }
    }

    /** A rebuild must not read the Model that it is rebuilding. */
    @Test
    void aModelCanBeRebuiltAfterItsApplyUsedTheResultOfANestedUpdate() {
        fixture(false).givenCommands(new DepositAndRead("a"))
                .whenExecuting(fc -> {
                    Account live = Fluxzero.loadModel("a", Account.class).get();
                    fc.cache().clear();
                    assertEquals(live, Fluxzero.loadModel("a", Account.class).get());
                }).expectSuccessfulResult().expectNoErrors();
    }

    private TestFixture fixture(boolean async) {
        TestFixture result = async ? TestFixture.createAsync() : TestFixture.create();
        fixtures.add(result);
        return result.givenCommands(new Open("a"), new Open("b"));
    }

    /** Rebuilds both accounts, twice because the first rebuild must not have changed anything. */
    private static void assertStored(int a, int b) {
        for (int i = 0; i < 2; i++) {
            Fluxzero.get().cache().clear();
            assertEquals(List.of(a, b), List.of(Fluxzero.loadModel("a", Account.class).get().balance(),
                                                Fluxzero.loadModel("b", Account.class).get().balance()));
        }
    }

    private static LocalClient accounts() {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new Open("a"), new Open("b"));
        return client;
    }

    /** Every call uses a new application on the same storage, so it starts without cached Models. */
    private static Fluxzero app(LocalClient client) {
        return DefaultFluxzero.builder().makeApplicationInstance(false).disableKeepalive().disableShutdownHook()
                .build(client);
    }

    private static void commit(LocalClient client, Object... updates) {
        try (Fluxzero app = app(client)) {
            for (Object update : updates) {
                app.apply(fc -> { Fluxzero.assertAndApply(update); return null; });
            }
        }
    }

    private static void assertBalances(LocalClient client, int a, int b) {
        assertEquals(List.of(a, b), List.of(balance(client, "a"), balance(client, "b")));
    }

    private static int balance(LocalClient client, String accountId) {
        try (Fluxzero app = app(client)) {
            return app.apply(fc -> Fluxzero.loadModel(accountId, Account.class).get().balance());
        }
    }

    @Model(searchable = false)
    record Account(@EntityId String accountId, int balance, boolean closed) {
        Account add(int amount) {
            return new Account(accountId, balance + amount, closed);
        }
    }

    record Open(String accountId) {
        @Apply
        Account apply() {
            return new Account(accountId, 100, false);
        }
    }

    record Close(String accountId) {
        @Apply
        Account apply(Account account) {
            return new Account(accountId, account.balance(), true);
        }
    }

    enum Ignore { ALL, CAUGHT }

    record IgnoringTransfer(String accountId, String toId, int amount, Ignore ignore) {
        @Apply
        Account apply(Account account) {
            Deposit deposit = new Deposit(toId, amount);
            switch (ignore) {
                case ALL -> Fluxzero.assertAndApplyAllAsync(List.of(new Deposit(toId, 1), deposit));
                case CAUGHT -> {
                    try {
                        Fluxzero.assertAndApply(deposit);
                    } catch (ValidationException ignored) {
                    }
                }
            }
            return account.add(1);
        }
    }

    enum Start {
        UPDATE, AFTER_READ, AFTER_CHECK, AFTER_GRAPH_CHECK, ASYNC, ALL, GRAPH_UPDATE, GRAPH;

        void deposit(String accountId, int amount) {
            Deposit deposit = new Deposit(accountId, amount);
            switch (this) {
                case UPDATE -> Fluxzero.assertAndApply(deposit);
                case AFTER_READ -> {
                    Fluxzero.loadModel(accountId, Account.class).get();
                    Fluxzero.assertAndApply(deposit);
                }
                case AFTER_CHECK -> {
                    Fluxzero.assertLegal(deposit);
                    Fluxzero.assertAndApply(deposit);
                }
                case AFTER_GRAPH_CHECK -> {
                    Fluxzero.loadGraph(accountId, Account.class).assertLegal(deposit);
                    Fluxzero.assertAndApply(deposit);
                }
                case ASYNC -> Fluxzero.assertAndApplyAsync(deposit).join();
                case ALL -> Fluxzero.assertAndApplyAllAsync(List.of(deposit)).join();
                case GRAPH_UPDATE -> Fluxzero.loadGraph(accountId, Account.class).assertAndApply(deposit);
                case GRAPH -> Fluxzero.loadGraph(accountId, Account.class).update(account -> {
                    if (account.closed()) { throw new IllegalCommandException("Closed"); }
                    return account.add(amount);
                }).commit();
            }
        }
    }

    record Deposit(String accountId, @Positive int amount) {
        @AssertLegal
        void isOpen(Account account) {
            if (account.closed()) {
                throw new IllegalCommandException("Closed");
            }
        }

        @Apply
        Account apply(Account account) {
            return account.add(amount);
        }
    }

    record Transfer(String accountId, String toId, int amount, Start start) {
        @AssertLegal(afterHandler = true)
        void isCovered(Account account) {
            if (account.balance() < 0) {
                throw new IllegalCommandException("Not covered");
            }
        }

        @Apply
        Account apply(Account account) {
            start.deposit(toId, amount);
            return account.add(-amount);
        }
    }

    record AuditedDeposit(String accountId, String toId, String auditId) {
        @AssertLegal
        void audit(Account account) {
            Fluxzero.assertAndApply(new Deposit(auditId, 1));
        }

        @Apply
        Account apply(Account account) {
            Fluxzero.assertAndApply(new Deposit(toId, 10));
            return account;
        }
    }

    record DepositAndRead(String accountId) {
        @Apply
        Account apply(Account account) {
            return account.add(Fluxzero.loadGraph(accountId, Account.class)
                                       .assertAndApply(new Deposit(accountId, 5)).get().balance());
        }
    }
}
