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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelIdentityContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parentScopedIdentitiesHaveIndependentHistoriesAndDeletion(boolean async) {
        var left = new FolderId("left");
        var right = new FolderId("right");
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateFolder(left), new CreateFolder(right),
                              new CreateEntry("entry", left, "old"))
                .whenExecuting(fc -> {
                    var oldGraph = Fluxzero.loadGraph(left, Folder.class, "entry", Entry.class);
                    String oldId = oldGraph.id().toString();
                    oldGraph.delete().commit();
                    Fluxzero.assertAndApply(new CreateEntry("entry", right, "moved"));
                    var newGraph = Fluxzero.loadGraph(right, Folder.class, "entry", Entry.class);
                    String newId = newGraph.id().toString();
                    assertNotEquals(oldId, newId);
                    assertEquals("entry", newGraph.get().entryId());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(oldId, newId));
                    assertNull(Fluxzero.loadGraph(left, Folder.class, "entry", Entry.class).get());
                    assertEquals(new Entry("entry", right, "moved"),
                                 Fluxzero.loadGraph(right, Folder.class, "entry", Entry.class).get());
                    assertTrue(fc.eventStore().getEvents(oldId).count() >= 1);
                    assertEquals(1, fc.eventStore().getEvents(newId).count());
                    Fluxzero.loadGraph(left).delete().commit();
                    assertNotNull(Fluxzero.loadGraph(right, Folder.class, "entry", Entry.class).get());
                    Fluxzero.loadGraph(right).delete().commit();
                    assertNull(Fluxzero.loadGraph(right, Folder.class, "entry", Entry.class).get());
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphOnlySelectsItsOwnModelAmongModelsOfOneType(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20), new CreateAccount("c", 300))
                .whenExecuting(fc -> {
                    Fluxzero.loadGraph("a", Account.class).assertAndApply(new Collect("a", "b", List.of("b", "c")));
                    assertEquals(341, balance("a"));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a"));
                    assertEquals(341, balance("a"));

                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    for (Object refused : List.of(
                            new Collect("a", "a", List.of("b")), new Collect("a", "b", List.of("b", "a")),
                            new Collect("a", "missing", List.of()), new RequireBalance("b", 341))) {
                        assertThrows(IllegalCommandException.class, () -> graph.assertLegal(refused));
                        assertThrows(IllegalCommandException.class, () -> graph.assertAndApply(refused));
                    }
                    graph.assertAndApply(new RequireBalance("b", 20));
                    assertEquals(341, balance("a"));
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphSelectsTheOnlyModelThatAnUpdateAppliesTo(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20))
                .whenExecuting(fc -> {
                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    graph.assertAndApply(new Deposit("b", 5));
                    graph.assertAndApply(new DepositFrom("b", "b", 10));
                    graph.assertAndApply(new DepositTo("a", "b", 100));
                    assertEquals(116, balance("a"));
                    Fluxzero.loadGraph("b", Account.class).assertAndApply(new DepositFor("a", "b", 0));
                    assertEquals(List.of(116, 20), List.of(balance("a"), balance("b")));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a", "b"));
                    assertEquals(List.of(116, 20), List.of(balance("a"), balance("b")));
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateOfSeveralModelsOfOneTypeHasToSelectTheModelOfTheGraph(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20), new CreateAccount("c", 300))
                .whenExecuting(fc -> {
                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    for (Object other : List.of(new Reset(List.of("b", "c")), new Swap("b", "c"))) {
                        assertThrows(IllegalArgumentException.class, () -> graph.assertLegal(other));
                        assertThrows(IllegalArgumentException.class, () -> graph.assertAndApply(other));
                    }
                    graph.assertAndApply(new Swap("b", "a"));
                    assertEquals(List.of(20, 1, 300), List.of(balance("a"), balance("b"), balance("c")));
                    graph.assertAndApply(new Reset(List.of("c", "a")));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a", "b", "c"));
                    assertEquals(List.of(0, 1, 0), List.of(balance("a"), balance("b"), balance("c")));
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphReplacesTheIdOfAnUpdateThatAlsoRefersToOtherModels(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20),
                              new CreateNode("root", null), new CreateNode("node", null))
                .whenExecuting(fc -> {
                    Fluxzero.loadGraph("a", Account.class).assertAndApply(new DepositAndLog("log", "other", "b", 5));
                    Fluxzero.loadGraph("a", HasBalance.class).assertAndApply(new Deposit("other", 5));
                    Fluxzero.loadGraph("a", Account.class).assertAndApply(
                            new RequirePayer("other", 5), Metadata.of("accountId", "b"));
                    Fluxzero.loadGraph("node", Node.class).assertAndApply(new MoveNode("other", "root"));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a", "node"));
                    assertEquals(16, balance("a"));
                    assertEquals(new Node("node", "root"), Fluxzero.loadModel("node", Node.class).get());
                    Fluxzero.loadGraph("node", Node.class).assertAndApply(new MoveInFolder("other", null));
                    Fluxzero.loadGraph("node", Node.class).assertAndApply(new MoveInFolder("other", "root"));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("node"));
                    assertEquals(new Node("node", "root"), Fluxzero.loadModel("node", Node.class).get());
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRuleThatARuleReturnsReceivesTheModelOfTheGraph(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20))
                .whenExecuting(fc -> {
                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    for (String id : java.util.Arrays.asList("b", "a", null)) {
                        for (boolean after : List.of(false, true)) {
                            graph.assertAndApply(new WithReturnedRules(id, 1, "b", 20, after));
                            assertThrows(IllegalCommandException.class, () -> graph.assertAndApply(
                                    new WithReturnedRules(id, 20, "b", 20, after)));
                            // An ID of the returned rule itself still selects another Model.
                            assertThrows(IllegalCommandException.class, () -> graph.assertAndApply(
                                    new WithReturnedRules(id, 1, "b", 1, after)));
                        }
                    }
                }).expectSuccessfulResult().expectNoErrors();
    }

    record WithReturnedRules(String accountId, int own, String otherId, int other, boolean atEnd) {
        @AssertLegal Object before() { return atEnd ? null : rules(); }
        @AssertLegal(afterHandler = true) Object after() { return atEnd ? rules() : null; }
        List<Object> rules() { return List.of(new HasBalanceOf(own), new OtherHasBalanceOf(otherId, other)); }
        @Apply Account apply(Account account) { return account; }
    }
    record HasBalanceOf(int balance) {
        @AssertLegal void check(Account account) { requireBalance(account, balance); }
        @AssertLegal(afterHandler = true) void checkAfter(Account account) { requireBalance(account, balance); }
        static void requireBalance(Account account, int balance) {
            if (account.balance() != balance) { throw new IllegalCommandException("Unexpected balance"); }
        }
    }
    record OtherHasBalanceOf(String accountId, int balance) {
        @AssertLegal void check(Account account) { HasBalanceOf.requireBalance(account, balance); }
        @AssertLegal(afterHandler = true) void checkAfter(Account account) {
            HasBalanceOf.requireBalance(account, balance);
        }
    }

    /** An association to another Model can have the name of the ID of the Graph's Model, in the update or its metadata. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aParameterWithoutAssociationIsTheModelOfTheGraph(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateAccount("a", 1), new CreateAccount("payer", 20), new CreateAccount("full", 100))
                .whenExecuting(fc -> {
                    Metadata payer = Metadata.of("accountId", "payer");
                    for (Object update : List.of(new Receive("full"), new ReceiveInFolder("full", null))) {
                        Graph<Account> full = Fluxzero.loadGraph("full", Account.class);
                        assertThrows(IllegalCommandException.class, () -> full.assertAndApply(update, payer));
                    }
                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    assertThrows(IllegalCommandException.class, () -> graph.assertAndApply(
                            new Receive("a"), Metadata.of("accountId", "a")));
                    graph.assertAndApply(new Receive("a"), payer);
                    graph.assertAndApply(new ReceiveInFolder("a", null), payer);
                    graph.assertAndApply(new ReceiveFrom("payer", "a"));
                    assertThrows(IllegalCommandException.class,
                                 () -> graph.assertAndApply(new ReceiveFrom("a", "a")));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a", "full"));
                    assertEquals(List.of(4, 100), List.of(balance("a"), balance("full")));
                }).expectSuccessfulResult().expectNoErrors();
    }

    /** The event keeps the outcome, so the update does not need an ID that a rebuild could use. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphUpdateWithoutAnOwnIdRemainsReadable(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.registerHandlers(Account.class)
                .givenCommands(new CreateAccount("a", 1), new CreateAccount("b", 20), new CreateAccount("c", 300))
                .whenExecuting(fc -> {
                    Graph<Account> graph = Fluxzero.loadGraph("a", Account.class);
                    graph.assertAndApply(new Merge("b"));
                    graph.assertAndApply(new MergeAll(List.of("b", "c")));
                    graph.assertAndApply(new MergeFromMetadata(), Metadata.of("from", "b"));
                    graph.assertAndApply(new Collect("b", "c", List.of()));
                    graph.assertAndApply(new DoubleAll(null, List.of("b")));
                    graph.assertAndApply(new DoubleAsList());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("a", "b", "c"));
                    assertEquals(List.of(4 * (1 + 20 + 320 + 20 + 300), 40, 300),
                                 List.of(balance("a"), balance("b"), balance("c")));
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAssociationToAnotherModelIsNotTheModelOfTheGraph(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.registerHandlers(Person.class)
                .givenCommands(new CreatePerson(new PersonId("a")), new CreatePerson(new PersonId("b")))
                .whenExecuting(fc -> {
                    Graph<Person> graph = Fluxzero.loadGraph(new PersonId("a"));
                    for (Object own : List.of(new AddFriend(new PersonId("a")), new AddFriendByName("a"),
                                              new AddFriendOnModel(new PersonId("a")))) {
                        assertThrows(IllegalCommandException.class, () -> graph.assertAndApply(own));
                    }
                    graph.assertAndApply(new AddFriend(new PersonId("b")));
                    graph.assertAndApply(new AddFriendByName("b"));
                    graph.assertAndApply(new AddFriendOnModel(new PersonId("b")));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("person-a", "person-b"));
                    assertEquals("person-b,b,person-b,", Fluxzero.loadModel(new PersonId("a")).get().friends());
                    assertEquals("", Fluxzero.loadModel(new PersonId("b")).get().friends());
                }).expectSuccessfulResult().expectNoErrors();
    }

    static int balance(String id) { return Fluxzero.loadModel(id, Account.class).get().balance(); }

    @Model(searchable = false) interface HasBalance { @EntityId String accountId(); }
    @Model(searchable = false) record Account(@EntityId String accountId, int balance) implements HasBalance {
        @Apply Account merge(Merge update, @Association("from") Account other) { return plus(other.balance()); }
        @Apply Account merge(MergeAll update, @Association("from") List<Graph<Account>> others) {
            return plus(others.stream().mapToInt(other -> other.get().balance()).sum());
        }
        @Apply Account merge(MergeFromMetadata update, @Association("from") Account other) { return plus(other.balance()); }
        Account plus(int amount) { return new Account(accountId, balance + amount); }
    }
    record Merge(String from) {}
    record MergeAll(List<String> from) {}
    record MergeFromMetadata() {}
    record DoubleAll(String accountId, List<String> all) {
        @Apply Account apply(Account account) { return account.plus(account.balance()); }
        @Apply List<Account> apply(@Association("all") List<Graph<Account>> accounts) {
            return accounts.stream().map(Graph::get).map(account -> account.plus(account.balance())).toList();
        }
    }
    record DoubleAsList() {
        @Apply List<Account> apply(Account account) { return List.of(account.plus(account.balance())); }
    }
    static final class PersonId extends Id<Person> { PersonId(String value) { super(value, "person-"); } }
    @Model(searchable = false) record Person(@EntityId PersonId personId, String friends) {
        @AssertLegal void check(AddFriendOnModel update, @Association("friendId") Person friend) { checkNotFirst(friend); }
        @Apply Person add(AddFriendOnModel update, @Association("friendId") Person friend) {
            return befriend(friend.personId().toString());
        }
        static void checkNotFirst(Person friend) {
            if (friend.personId().toString().equals("person-a")) { throw new IllegalCommandException("Own friend"); }
        }
        Person befriend(String friendId) { return new Person(personId, friends + friendId + ","); }
    }
    record CreatePerson(PersonId personId) { @Apply Person create() { return new Person(personId, ""); } }
    record AddFriendOnModel(PersonId friendId) {}
    record AddFriend(PersonId friendId) {
        @AssertLegal void check(@Association("friendId") Person friend) { Person.checkNotFirst(friend); }
        @Apply Person apply(Person me) { return me.befriend(friendId.toString()); }
    }
    record AddFriendByName(String friendId) {
        @AssertLegal void check(@Association("friendId") Person friend) { Person.checkNotFirst(friend); }
        @Apply Person apply(Person me) { return me.befriend(friendId); }
    }
    @Model(searchable = false) record Log(@EntityId String logId, int balance) {}
    @Model(searchable = false) record Node(@EntityId String nodeId, @Parent(Node.class) String parentId) {
        @AssertLegal void check(MoveNode update) {
            if (nodeId.equals(update.parentId())) { throw new IllegalCommandException("Own parent"); }
        }
    }
    record CreateNode(String nodeId, String parentId) {
        @Apply Node create() { return new Node(nodeId, parentId); }
    }
    record MoveNode(String target, String parentId) {
        @Apply Node apply(@Association("target") Node node, @Nullable Folder folder) {
            return new Node(node.nodeId(), parentId);
        }
    }
    record MoveInFolder(String nodeId, String parentId) {
        @Apply Node apply(Node node, @Nullable @Association("parentId") Node parent, @Nullable Folder folder) {
            return new Node(node.nodeId(), parentId);
        }
    }
    record DepositAndLog(String logId, String target, String logged, int amount) {
        @Apply Account apply(@Association("target") Account account) {
            return new Deposit(target, amount).apply(account);
        }
        @Apply Log log(@Association("logged") Account account) { return new Log(logId, account.balance()); }
    }
    record RequirePayer(String target, int amount) {
        @AssertLegal void check(@Association("accountId") Account payer) {
            if (payer.balance() < 20) { throw new IllegalCommandException("Balance is " + payer.balance()); }
        }
        @Apply Account apply(@Association("target") Account account) {
            return new Deposit(target, amount).apply(account);
        }
    }
    static void checkNotFull(Account account) {
        if (account.balance() >= 100) { throw new IllegalCommandException("Account is full"); }
    }
    static void checkPayer(Account payer) {
        if (payer.balance() < 20) { throw new IllegalCommandException("Balance is " + payer.balance()); }
    }
    record Receive(String target) {
        @AssertLegal void check(Account account) { checkNotFull(account); }
        @AssertLegal void checkOther(@Association("accountId") Account payer) { checkPayer(payer); }
        @Apply Account apply(@Association("target") Account account) { return new Deposit(target, 1).apply(account); }
    }
    record ReceiveInFolder(String target, FolderId folderId) {
        @AssertLegal void check(Account account) { checkNotFull(account); }
        @AssertLegal void checkOther(@Association("accountId") Account payer) { checkPayer(payer); }
        @Apply Account apply(@Association("target") Account account, @Nullable Folder folder) {
            return new Deposit(target, 1).apply(account);
        }
    }
    record ReceiveFrom(String accountId, String target) {
        @AssertLegal void check(Account account) { checkNotFull(account); }
        @AssertLegal void checkOther(@Association("accountId") Account payer) { checkPayer(payer); }
        @Apply Account apply(@Association("target") Account account) { return new Deposit(target, 1).apply(account); }
    }
    record CreateAccount(String accountId, int balance) {
        @Apply Account create() { return new Account(accountId, balance); }
    }
    record Deposit(String target, int amount) {
        @Apply Account apply(@Association("target") Account account) {
            return new Account(account.accountId(), account.balance() + amount);
        }
    }
    record DepositFrom(String target, String source, int amount) {
        @AssertLegal void check(@Association("source") Account source) {
            if (source.balance() < amount) { throw new IllegalCommandException("Balance is " + source.balance()); }
        }
        @Apply Account apply(@Association("target") Account account) {
            return new Deposit(target, amount).apply(account);
        }
    }
    record DepositFor(String accountId, String target, int amount) {
        @AssertLegal void check(@Association("accountId") Account payer) {
            if (!payer.accountId().equals(accountId)) { throw new IllegalCommandException("Other payer"); }
        }
        @Apply Account apply(@Association("target") Account account) {
            return new Deposit(target, amount).apply(account);
        }
    }
    record Swap(String left, String right) {
        @Apply List<Account> apply(@Association("left") Account left, @Association("right") Account right) {
            return List.of(new Account(left.accountId(), right.balance()),
                           new Account(right.accountId(), left.balance()));
        }
    }
    record Reset(List<String> ids) {
        @Apply List<Account> apply(@Association("ids") List<Graph<Account>> accounts) {
            return accounts.stream().map(account -> new Account(account.get().accountId(), 0)).toList();
        }
    }
    record DepositTo(String accountId, String target, int amount) {
        @AssertLegal void check(Account account) {}
        @Apply Account apply(@Association("target") Account account) {
            return new Deposit(target, amount).apply(account);
        }
    }
    record Collect(String accountId, String first, List<String> others) {
        @AssertLegal void check(Account account, @Association("first") Account first) {
            if (first.accountId().equals(account.accountId())) { throw new IllegalCommandException("Same account"); }
        }
        @AssertLegal void check(@Association("others") List<Graph<Account>> others) {
            if (others.stream().anyMatch(other -> other.id().equals(accountId))) {
                throw new IllegalCommandException("Same account");
            }
        }
        @Apply Account apply(Account account, @Association("first") Account first,
                             @Association("others") List<Graph<Account>> others) {
            return account.plus(first.balance() + others.stream().mapToInt(other -> other.get().balance()).sum());
        }
    }
    record RequireBalance(String other, int balance) {
        @AssertLegal void check(@Association("other") Account account) {
            if (account.balance() != balance) { throw new IllegalCommandException("Balance is " + account.balance()); }
        }
    }

    static final class FolderId extends Id<Folder> { FolderId(String value) { super(value); } }
    @Model(searchable = false) record Folder(@EntityId FolderId folderId) {}
    @Model(searchable = false) record Entry(@EntityId(parentScoped = true) String entryId,
                        @Parent(pathInParent = "entries") FolderId folderId, String value) {}
    record CreateFolder(FolderId folderId) {
        @Apply Folder create() { return new Folder(folderId); }
    }
    record CreateEntry(String entryId, FolderId folderId, String value) {
        @Apply Entry create() { return new Entry(entryId, folderId, value); }
    }
}
