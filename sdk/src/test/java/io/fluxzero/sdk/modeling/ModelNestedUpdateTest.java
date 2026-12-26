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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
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
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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

    @ParameterizedTest
    @CsvSource({"UPDATE,false", "UPDATE,true", "ASYNC,false", "ALL,false", "GRAPH_UPDATE,false", "GRAPH,false"})
    void aRefusedNestedUpdateRefusesTheWholeTransfer(Start start, boolean async) {
        fixture(async).givenCommands(new Close("b")).whenCommand(new Transfer("a", "b", 10, start))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents()
                .expectThat(fc -> assertStored(100, 100));
    }

    /** The rule of the transfer runs after its apply has started the deposit. */
    @ParameterizedTest
    @CsvSource({"UPDATE,false", "UPDATE,true", "ASYNC,false", "ALL,false", "GRAPH_UPDATE,false", "GRAPH,false"})
    void aRefusedTransferStoresNoNestedUpdate(Start start, boolean async) {
        fixture(async).whenCommand(new Transfer("a", "b", 1000, start))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents()
                .expectThat(fc -> assertStored(100, 100));
    }

    @ParameterizedTest
    @EnumSource(value = Start.class, names = {"UPDATE", "ASYNC", "ALL", "GRAPH_UPDATE", "GRAPH"})
    void aCheckChecksTheNestedUpdateAndStoresNothing(Start start) {
        fixture(false).whenExecuting(fc -> Fluxzero.assertLegal(new Transfer("a", "b", 10, start)))
                .expectNoErrors().expectNoEvents().expectThat(fc -> assertStored(100, 100))
                .andThen().givenCommands(new Close("b"))
                .whenExecuting(fc -> Fluxzero.assertLegal(new Transfer("a", "b", 10, start)))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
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

    @Test
    void aCheckInsideAnApplyStoresNothingEither() {
        CheckedDeposit deposit = new CheckedDeposit("a", 5, new Transfer("a", "b", 10, Start.UPDATE));
        fixture(false).whenCommand(deposit).expectOnlyEvents(deposit).expectThat(fc -> assertStored(105, 100))
                .andThen().givenCommands(new Close("b")).whenCommand(deposit)
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
    }

    @Test
    void aNestedUpdateOfTheSameModelFollowsItsApply() {
        Transfer transfer = new Transfer("a", "a", 10, Start.UPDATE);
        fixture(false).whenCommand(transfer).expectOnlyEvents(transfer, new Deposit("a", 10))
                .expectThat(fc -> assertStored(100, 100));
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

    @Test
    void nestedUpdatesKeepTheirOrderAndMayStartOthers() {
        Chain chain = new Chain("a", List.of("x", "y"), "b");
        fixture(false).whenCommand(chain)
                .expectOnlyEvents(new Open("x"), new Open("y"), new Transfer("y", "b", 1, Start.UPDATE),
                                  new Deposit("y", 1), new Deposit("b", 1))
                .expectThat(fc -> assertStored(100, 101));
    }

    @Test
    void anUnendingChainIsRefused() {
        fixture(false).whenCommand(new Endless("a")).expectExceptionalResult(IllegalStateException.class)
                .expectNoEvents();
    }

    @ParameterizedTest
    @EnumSource(Ignore.class)
    void ignoringTheFailureOfANestedUpdateStillRefusesBoth(Ignore ignore) {
        IgnoringTransfer transfer = new IgnoringTransfer("a", "b", -1, ignore);
        fixture(false).whenCommand(transfer).expectExceptionalResult(ValidationException.class).expectNoEvents()
                .andThen().whenExecuting(fc -> Fluxzero.assertLegal(transfer))
                .expectExceptionalResult(ValidationException.class);
    }

    /** The function of the Graph runs again because an earlier step already changed its Model. */
    @Test
    void repeatingAGraphFunctionDoesNotRepeatItsUpdate() {
        fixture(false).whenExecuting(fc -> Fluxzero.assertLegal(new DepositAndUpdate("a", "b")))
                .expectNoErrors().expectNoEvents()
                .andThen().whenCommand(new DepositAndUpdate("a", "b")).expectNoErrors().expectThat(fc -> {
                    assertStored(106, 107);
                    assertEquals(3, fc.eventStore().getEvents("a").count());
                    assertEquals(2, fc.eventStore().getEvents("b").count());
                });
    }

    /** A rule or interceptor can record why it refuses, so what it starts is a commit of its own. */
    @ParameterizedTest
    @ValueSource(classes = {RefusingRule.class, RefusingInterceptor.class})
    void anUpdateThatARuleStartsRemainsWhenItRefuses(Class<?> type) {
        fixture(false).whenCommand(type == RefusingRule.class ? new RefusingRule("a") : new RefusingInterceptor("a"))
                .expectExceptionalResult(IllegalCommandException.class).expectOnlyEvents(new Deposit("b", 1))
                .expectThat(fc -> assertStored(100, 101));
    }

    @Test
    void rebasingAGraphFunctionDoesNotRepeatItsUpdate() {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new OpenLedger("a"), new OpenLedger("b"));
        AtomicInteger attempts = new AtomicInteger();
        Interfere.action.set(() -> {
            if (attempts.incrementAndGet() == 1) { commit(client, new MoveLedger("a", null, -50)); }
        });
        try {
            commit(client, new UpdateLedger("a", "b"));
        } finally {
            Interfere.action.set(null);
        }
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                assertEquals(151, Fluxzero.loadModel("a", Ledger.class).get().balance());
                assertEquals(107, Fluxzero.loadModel("b", Ledger.class).get().balance());
            });
        }
        assertEquals(2, events(client, "b"));
    }

    @ParameterizedTest
    @EnumSource(value = Start.class, names = {"UPDATE", "AFTER_READ", "AFTER_CHECK", "AFTER_GRAPH_CHECK"})
    void stateThatAnotherApplicationChangedIsReadCurrently(Start start) {
        LocalClient client = accounts();
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                Fluxzero.loadModel("a", Account.class).get();
                Fluxzero.loadModel("b", Account.class).get();
            });
            commit(client, new Deposit("b", 50), new Open("c"));
            app.execute(fc -> {
                Fluxzero.assertAndApply(new Transfer("a", "b", 10, start));
                Fluxzero.assertAndApply(new Transfer("a", "c", 10, start));
            });
        }
        assertBalances(client, 80, 160);
        assertEquals(110, balance(client, "c"));
    }

    /** The transfer may start from the cache, but its nested update must read and check the current state. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConflictRepeatsTheWholeTransferOnce(boolean cached) {
        LocalClient client = accounts();
        AtomicInteger attempts = new AtomicInteger();
        Interfere.action.set(() -> {
            if (attempts.incrementAndGet() == 1) { commit(client, new Deposit("b", 50)); }
        });
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                if (cached) { Fluxzero.loadModel("a", Account.class).get(); }
                Fluxzero.assertAndApply(new Interfere("a", "b", 10));
            });
        } finally {
            Interfere.action.set(null);
        }
        assertEquals(2, attempts.get());
        assertBalances(client, 90, 160);
        assertEquals(3, events(client, "b"));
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

    /** The boundary at which the first Model is read depends on its storage, the outcome of a conflict on its policy. */
    @ParameterizedTest
    @ValueSource(classes = {Wallet.class, Ledger.class, Strict.class})
    void everyKindOfModelReadsTheNestedTargetCurrently(Class<? extends Holding> type) {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, open(type, "a"), open(type, "b"));
        try (Fluxzero app = app(client)) {
            app.execute(fc -> { Fluxzero.loadModel("a", type).get(); Fluxzero.loadModel("b", type).get(); });
            commit(client, move(type, "b", null, -50));
            app.execute(fc -> Fluxzero.assertAndApply(move(type, "a", "b", 10)));
            commit(client, move(type, "b", null, -40));
            app.execute(fc -> Fluxzero.assertAndApply(move(type, "a", "b", 10)));
        }
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                assertEquals(80, Fluxzero.loadModel("a", type).get().balance());
                assertEquals(210, Fluxzero.loadModel("b", type).get().balance());
            });
        }
    }

    @Test
    void acceptingAConflictDoesNotRepeatTheNestedUpdate() {
        LocalClient client = LocalClient.newInstance(null);
        commit(client, new OpenLedger("a"), new OpenLedger("b"));
        AtomicInteger attempts = new AtomicInteger();
        Interfere.action.set(() -> {
            if (attempts.incrementAndGet() == 1) { commit(client, new MoveLedger("b", null, -50)); }
        });
        try {
            commit(client, new MoveLedger("a", "b", 10));
        } finally {
            Interfere.action.set(null);
        }
        try (Fluxzero app = app(client)) {
            app.execute(fc -> {
                assertEquals(90, Fluxzero.loadModel("a", Ledger.class).get().balance());
                assertEquals(160, Fluxzero.loadModel("b", Ledger.class).get().balance());
            });
        }
        assertEquals(3, events(client, "b"));
    }

    @Test
    void aStoredTransferAppliesOnlyItsOwnChange() {
        LocalClient client = accounts();
        try (Fluxzero app = app(client)) {
            app.apply(fc -> fc.executeStoredModelEvent(io.fluxzero.sdk.common.Message.asMessage(
                    new Transfer("a", "b", 10, Start.UPDATE))).join());
        }
        assertBalances(client, 90, 100);
    }

    @ParameterizedTest
    @EnumSource(value = Nested.class, names = {"NONE", "CHECK_RULE", "CHECK_APPLY"})
    void aModelWhoseApplyChecksThatSameModelRemainsReadable(Nested nested) {
        LocalClient client = accounts();
        commit(client, new Withdraw("a", 10, "a", nested), new Withdraw("a", 20, "a", nested));
        assertEquals(70, balance(client, "a"));
        try (Fluxzero reader = app(client)) {
            int previous = reader.apply(fc -> Fluxzero.loadGraph("a", Account.class).previous().get().balance());
            assertEquals(90, previous);
        }
        // Loading the Model for its next update rebuilds it as well.
        commit(client, new Withdraw("a", 30, "a", nested));
        assertEquals(40, balance(client, "a"));
    }

    @ParameterizedTest
    @EnumSource(value = Nested.class, names = {"CHECK_RULE", "CHECK_APPLY"})
    void laterChangesOfACheckedModelDoNotRefuseAStoredEvent(Nested nested) {
        LocalClient client = accounts();
        commit(client, new Withdraw("a", 10, "b", nested), new Close("b"));
        assertEquals(90, balance(client, "a"));
    }

    @ParameterizedTest
    @EnumSource(value = Nested.class, names = {"CHECK_RULE", "CHECK_APPLY"})
    void theCheckStillRefusesALiveUpdate(Nested nested) {
        LocalClient client = accounts();
        commit(client, new Close("a"), new Close("b"));
        for (String checked : List.of("a", "b")) {
            assertThrows(IllegalCommandException.class,
                         () -> commit(client, new Withdraw("a", 10, checked, nested)));
        }
        assertEquals(100, balance(client, "a"));
        assertEquals(2, events(client, "a"));
    }

    @ParameterizedTest
    @EnumSource(value = Nested.class, names = {"UPDATE", "UPDATE_ASYNC", "UPDATE_ALL"})
    void readingAModelDoesNotRepeatTheUpdatesOfItsApply(Nested nested) {
        LocalClient client = accounts();
        commit(client, new Withdraw("a", 10, "b", nested));
        for (int i = 0; i < 2; i++) {
            assertEquals(90, balance(client, "a"));
            assertEquals(101, balance(client, "b"));
            assertEquals(2, events(client, "b"));
        }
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

    @ParameterizedTest
    @EnumSource(value = Nested.class, names = {"UPDATE_GRAPH_ON_REBUILD", "UPDATE_LEGACY_ON_REBUILD"})
    void readingAModelDoesNotUpdateASelectedModel(Nested nested) {
        LocalClient client = accounts();
        commit(client, new Withdraw("a", 10, "b", nested));
        assertEquals(90, balance(client, "a"));
        assertEquals(100, balance(client, "b"));
        assertEquals(1, events(client, "b"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aHandledCommandCanBeRebuilt(boolean async) {
        Withdraw command = new Withdraw("a", 10, "a", Nested.CHECK_APPLY);
        TestFixture fixture = async ? TestFixture.createAsync() : TestFixture.create();
        try {
            fixture.givenCommands(new Open("a")).whenCommand(command)
                    .expectSuccessfulResult().expectNoErrors().expectOnlyEvents(command)
                    .expectThat(fc -> {
                        fc.cache().clear();
                        assertEquals(90, Fluxzero.loadModel("a", Account.class).get().balance());
                        // The rebuild ended, so checks and updates work as usual again.
                        Fluxzero.assertAndApply(new Close("a"));
                        assertThrows(IllegalCommandException.class, () -> Fluxzero.assertLegal(new Credit("a")));
                    });
        } finally {
            fixture.getFluxzero().close();
        }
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

    private static long events(LocalClient client, String accountId) {
        try (Fluxzero app = app(client)) {
            return app.apply(fc -> fc.eventStore().getEvents(accountId).count());
        }
    }

    enum Nested {
        NONE, CHECK_RULE, CHECK_APPLY, UPDATE, UPDATE_ASYNC, UPDATE_ALL, UPDATE_GRAPH_ON_REBUILD, UPDATE_LEGACY_ON_REBUILD;

        void run(String accountId) {
            switch (this) {
                case NONE -> { }
                case CHECK_RULE -> Fluxzero.assertLegal(new RequireOpen(accountId));
                case CHECK_APPLY -> Fluxzero.assertLegal(new Credit(accountId));
                case UPDATE -> Fluxzero.assertAndApply(new Credit(accountId));
                case UPDATE_ASYNC -> Fluxzero.assertAndApplyAsync(new Credit(accountId)).join();
                case UPDATE_ALL -> Fluxzero.assertAndApplyAllAsync(List.of(new Credit(accountId))).join();
                case UPDATE_GRAPH_ON_REBUILD -> {
                    if (Graph.isLoading()) {
                        Fluxzero.loadGraph(accountId, Account.class).assertAndApply(new Credit(accountId));
                    }
                }
                case UPDATE_LEGACY_ON_REBUILD -> {
                    if (Graph.isLoading()) {
                        Fluxzero.loadAggregate(accountId, Account.class).assertAndApply(new Credit(accountId));
                    }
                }
            }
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

    record RequireOpen(String accountId) {
        @AssertLegal
        void isOpen(Account account) {
            if (account.closed()) {
                throw new IllegalCommandException("Closed");
            }
        }
    }

    record Credit(String accountId) {
        @AssertLegal
        void isOpen(Account account) {
            if (account.closed()) {
                throw new IllegalCommandException("Closed");
            }
        }

        @Apply
        Account apply(Account account) {
            return new Account(accountId, account.balance() + 1, account.closed());
        }
    }

    record Withdraw(String accountId, int amount, String nestedId, Nested nested) {
        @Apply
        Account apply(Account account) {
            nested.run(nestedId);
            return new Account(accountId, account.balance() - amount, account.closed());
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

    record DepositAndRead(String accountId) {
        @Apply
        Account apply(Account account) {
            return account.add(Fluxzero.loadGraph(accountId, Account.class)
                                       .assertAndApply(new Deposit(accountId, 5)).get().balance());
        }
    }

    record DepositAndUpdate(String accountId, String toId) {
        @Apply
        Account apply(Account account) {
            Fluxzero.assertAndApply(new Deposit(accountId, 5));
            Fluxzero.loadGraph(accountId, Account.class).update(value -> {
                Fluxzero.assertAndApply(new Deposit(toId, 7));
                return value.add(1);
            }).commit();
            return account;
        }
    }

    record UpdateLedger(String id, String toId) {
        @InterceptApply
        Graph<Ledger> intercept(Graph<Ledger> ledger) {
            Graph<Ledger> result = ledger.update(value -> {
                Fluxzero.assertAndApply(new MoveLedger(toId, null, -7));
                return new Ledger(id, value.balance() + 1);
            });
            Runnable interference = Interfere.action.get();
            if (interference != null) { interference.run(); }
            return result;
        }
    }

    interface Holding {
        int balance();
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    record Wallet(@EntityId String id, int balance) implements Holding {
    }

    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.ACCEPT)
    record Ledger(@EntityId String id, int balance) implements Holding {
    }

    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.FAIL)
    record Strict(@EntityId String id, int balance) implements Holding {
    }

    private static Object open(Class<?> type, String id) {
        return type == Wallet.class ? new OpenWallet(id) : type == Ledger.class ? new OpenLedger(id) : new OpenStrict(id);
    }

    private static Object move(Class<?> type, String id, String toId, int amount) {
        return type == Wallet.class ? new MoveWallet(id, toId, amount)
                : type == Ledger.class ? new MoveLedger(id, toId, amount) : new MoveStrict(id, toId, amount);
    }

    record OpenWallet(String id) {
        @Apply
        Wallet apply() {
            return new Wallet(id, 100);
        }
    }

    record OpenLedger(String id) {
        @Apply
        Ledger apply() {
            return new Ledger(id, 100);
        }
    }

    record OpenStrict(String id) {
        @Apply
        Strict apply() {
            return new Strict(id, 100);
        }
    }

    record MoveWallet(String id, String toId, int amount) {
        @Apply
        Wallet apply(Wallet wallet) {
            if (toId != null) { Fluxzero.assertAndApply(new MoveWallet(toId, null, -amount)); }
            return new Wallet(id, wallet.balance() - amount);
        }
    }

    record MoveLedger(String id, String toId, int amount) {
        @Apply
        Ledger apply(Ledger ledger) {
            if (toId != null) {
                Runnable interference = Interfere.action.get();
                if (interference != null) { interference.run(); }
                Fluxzero.assertAndApply(new MoveLedger(toId, null, -amount));
            }
            return new Ledger(id, ledger.balance() - amount);
        }
    }

    record MoveStrict(String id, String toId, int amount) {
        @Apply
        Strict apply(Strict strict) {
            if (toId != null) { Fluxzero.assertAndApply(new MoveStrict(toId, null, -amount)); }
            return new Strict(id, strict.balance() - amount);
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

    record CheckedDeposit(String accountId, int amount, Transfer checked) {
        @Apply
        Account apply(Account account) {
            Fluxzero.assertLegal(checked);
            return account.add(amount);
        }
    }

    record Interfere(String accountId, String toId, int amount) {
        static final AtomicReference<Runnable> action = new AtomicReference<>();

        @Apply
        Account apply(Account account) {
            Runnable interference = action.get();
            if (interference != null && !Graph.isLoading()) { interference.run(); }
            Fluxzero.loadModel(toId, Account.class).get();
            Fluxzero.assertAndApply(new Deposit(toId, amount));
            return account.add(-amount);
        }
    }

    record Chain(String accountId, List<String> opened, String last) {
        @Apply
        Account apply(Account account) {
            opened.forEach(id -> Fluxzero.assertAndApply(new Open(id)));
            Fluxzero.assertAndApply(new Transfer(opened.getLast(), last, 1, Start.UPDATE));
            Fluxzero.assertAndApply(new Deposit(opened.getLast(), 1));
            return account;
        }
    }

    record Endless(String accountId) {
        @Apply
        Account apply(Account account) {
            Fluxzero.assertAndApply(this);
            return account.add(1);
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

    record RefusingRule(String accountId) {
        @AssertLegal
        void refuse(Account account) {
            Fluxzero.assertAndApply(new Deposit("b", 1));
            throw new IllegalCommandException("Refused");
        }

        @Apply
        Account apply(Account account) {
            return account;
        }
    }

    record RefusingInterceptor(String accountId) {
        @InterceptApply
        Object refuse(Account account) {
            Fluxzero.assertAndApply(new Deposit("b", 1));
            throw new IllegalCommandException("Refused");
        }

        @Apply
        Account apply(Account account) {
            return account;
        }
    }
}
