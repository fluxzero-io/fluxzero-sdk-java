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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Several updates in one action see each other's changes, in their order. If they are one commit, all of them are stored
 * or none. Otherwise a refused update leaves what was stored before it.
 * <p>
 * To cover another series of updates or another route, add it to the enum: all combinations with it are then made.
 */
class ModelActionMatrixTest {

    /** One update of the accounts "a", "b" and "c", which exist, or "d", which does not. */
    interface Update {
        /** Changes the expected numbers, or returns false if the update must be refused. */
        boolean change(Accounts accounts);

        /** Returns the same update for the accounts of one combination. */
        Object of(String id);
    }

    enum Series {
        ONE(new Add("a", 1)),
        SAME_ACCOUNT(new Add("a", 1), new Multiply("a", 3), new Add("a", 2)),
        TWO_ACCOUNTS(new Add("a", 1), new Add("b", 2)),
        IN_TURN(new Add("a", 1), new Add("b", 2), new Multiply("a", 3), new Multiply("b", 4)),
        READ_AFTER_CHANGE(new Add("a", 1), new AddOther("b", "a")),
        CHANGE_AFTER_READ(new AddOther("b", "a"), new Add("a", 1)),
        READ_EACH_OTHER(new AddOther("b", "a"), new AddOther("a", "b"), new AddOther("b", "a")),
        TWO_AT_ONCE(new Transfer("a", "b", 5), new Transfer("b", "a", 2), new Transfer("a", "c", 1)),
        CREATE_AND_CHANGE(new Create("d", 1), new Add("d", 2), new AddOther("a", "d")),
        CREATE_AND_DELETE(new Create("d", 1), new Add("d", 2), new Delete("d")),
        DELETE_AND_CREATE(new Delete("a"), new Create("a", 7), new Add("a", 1)),
        CHANGE_NOTHING(new Add("a", 1), new Add("a", 0), new Add("b", 2)),
        CHECK_AFTER_CHANGE(new Add("a", 1), new CheckNumber("a", 11), new Add("a", 1)),
        CHECK_BEFORE_CHANGE(new Add("b", 1), new CheckNumber("a", 11), new Add("a", 1)),
        REFUSED_FIRST(new Refuse("a"), new Add("a", 1)),
        REFUSED_BETWEEN(new Add("a", 1), new Refuse("a"), new Add("b", 1)),
        REFUSED_LAST(new Add("a", 1), new Add("b", 1), new Refuse("c")),
        CREATE_EXISTING(new Add("a", 1), new Create("b", 1)),
        CREATE_TWICE(new Create("d", 1), new Create("d", 2)),
        CHANGE_MISSING(new Add("a", 1), new Add("d", 1)),
        CHANGE_DELETED(new Delete("a"), new Add("a", 1));

        final List<Update> updates;

        Series(Update... updates) { this.updates = List.of(updates); }
    }

    enum Route {
        SEPARATE(false) {
            @Override void apply(String id, List<Object> updates) { updates.forEach(Fluxzero::assertAndApply); }
        },
        COMMANDS(false) {
            @Override void apply(String id, List<Object> updates) { updates.forEach(Fluxzero::sendCommandAndWait); }
        },
        IN_A_HANDLER(false) {
            @Override void apply(String id, List<Object> updates) { Fluxzero.sendCommandAndWait(new ApplyEach(id, updates)); }
        },
        ASYNC_IN_TURN(false) {
            @Override void apply(String id, List<Object> updates) { updates.forEach(update -> Fluxzero.assertAndApplyAsync(update).join()); }
        },
        INTERCEPTED(true) {
            @Override void apply(String id, List<Object> updates) { Fluxzero.assertAndApply(new All(updates)); }
        },
        INTERCEPTED_COMMAND(true) {
            @Override void apply(String id, List<Object> updates) { Fluxzero.sendCommandAndWait(new All(updates)); }
        },
        INTERCEPTED_IN_LEVELS(true) {
            @Override void apply(String id, List<Object> updates) {
                Fluxzero.assertAndApply(new Parts(List.of(new All(updates.subList(0, 1)), new All(updates.subList(1, updates.size())))));
            }
        },
        THROUGH_GRAPH(true) {
            @Override void apply(String id, List<Object> updates) { Fluxzero.loadModel(id + "a", Account.class).assertAndApply(new All(updates)); }
        },
        STAGED_TOGETHER(true) {
            @Override void apply(String id, List<Object> updates) {
                Fluxzero.loadModel(id + "a", Account.class).stageChanges().assertAndApply(new All(updates)).commit();
            }
        },
        STAGED_IN_TURN(true) {
            @Override void apply(String id, List<Object> updates) {
                Graph<Account> graph = Fluxzero.loadModel(id + "a", Account.class).stageChanges();
                for (Object update : updates) { graph = graph.assertAndApply(new All(List.of(update))); }
                graph.commit();
            }
        };

        final boolean together;

        Route(boolean together) { this.together = together; }

        abstract void apply(String id, List<Object> updates);
    }

    /** All numbers that each account has had since its last creation, computed without Fluxzero. An absent account has none. */
    record Accounts(Map<String, List<Integer>> numbers) {
        static Accounts initial() {
            Map<String, List<Integer>> numbers = new LinkedHashMap<>();
            Stream.of("a", "b", "c", "d").forEach(id -> numbers.put(id, id.equals("d") ? List.of() : List.of(10)));
            return new Accounts(numbers);
        }

        Accounts copy() { return new Accounts(new LinkedHashMap<>(numbers)); }

        boolean exists(String id) { return !numbers.get(id).isEmpty(); }

        int get(String id) { return numbers.get(id).getLast(); }

        boolean set(String id, int number) {
            if (!exists(id)) { return false; }
            if (get(id) != number) { numbers.put(id, Stream.concat(numbers.get(id).stream(), Stream.of(number)).toList()); }
            return true;
        }
    }

    static Stream<Arguments> settings() { return Stream.of(false, true).map(Arguments::of); }

    @ParameterizedTest(name = "async={0}")
    @MethodSource("settings")
    void everyRouteGivesTheSameAccounts(boolean async) {
        Object[] handlers = {Account.class, ApplyEach.class};
        List<String> differences = new ArrayList<>();
        Map<String, Accounts> expected = new LinkedHashMap<>();
        (async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers)).whenExecuting(fc -> {
            for (Series series : Series.values()) {
                for (Route route : Route.values()) {
                    String id = series + "-" + route + "-";
                    Fluxzero.assertAndApply(new All(Stream.of("a", "b", "c").<Object>map(name -> new Create(id + name, 10)).toList()));
                    Accounts before = Accounts.initial(), after = before.copy();
                    boolean refused = false;
                    for (Update update : series.updates) {
                        Accounts next = after.copy();
                        if (!update.change(next)) {
                            refused = true;
                            break;
                        }
                        after = next;
                    }
                    expected.put(id, refused && route.together ? before : after);
                    String actual = "accepted";
                    try {
                        route.apply(id, series.updates.stream().map(update -> update.of(id)).toList());
                    } catch (Throwable e) {
                        actual = causeOf(e) instanceof IllegalCommandException ? "refused" : e.toString().lines().findFirst().orElse("");
                    }
                    String wanted = refused ? "refused" : "accepted";
                    if (!wanted.equals(actual)) { differences.add(id + ": expected " + wanted + " but was " + actual); }
                }
            }
        }).expectThat(fc -> {
            compare("cached", expected, differences);
            fc.cache().clear();
            compare("rebuilt", expected, differences);
        });
        assertEquals("", String.join("\n", differences));
    }

    private static Throwable causeOf(Throwable e) { return e instanceof CompletionException ? e.getCause() : e; }

    private static void compare(String moment, Map<String, Accounts> expected, List<String> differences) {
        expected.forEach((id, accounts) -> accounts.numbers().forEach((name, wanted) -> {
            Object actual;
            try {
                Graph<Account> graph = Fluxzero.loadModel(id + name, Account.class);
                List<Integer> found = new ArrayList<>();
                for (Graph<Account> current = graph; current != null && current.isPresent(); current = current.previous()) {
                    found.addFirst(current.get().number());
                }
                actual = found;
            } catch (Throwable e) {
                actual = e.toString().lines().findFirst().orElse("");
            }
            if (!wanted.equals(actual)) { differences.add("%s%s %s: expected %s but was %s".formatted(id, name, moment, wanted, actual)); }
        }));
    }

    @Model record Account(@EntityId String accountId, int number) {}

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    /** An interceptor is not called again for a result of its own type, so another level needs another type. */
    record Parts(List<All> parts) { @InterceptApply List<All> all() { return parts; } }

    record ApplyEach(String applyId, @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) {
        @HandleCommand void handle() { updates.forEach(Fluxzero::assertAndApply); }
    }

    record Create(String accountId, int number) implements Update {
        @Override public boolean change(Accounts accounts) {
            if (accounts.exists(accountId)) { return false; }
            accounts.numbers().put(accountId, List.of(number));
            return true;
        }
        @Override public Object of(String id) { return new Create(id + accountId, number); }
        @Apply Account apply() { return new Account(accountId, number); }
    }

    record Add(String accountId, int number) implements Update {
        @Override public boolean change(Accounts accounts) { return accounts.exists(accountId) && accounts.set(accountId, accounts.get(accountId) + number); }
        @Override public Object of(String id) { return new Add(id + accountId, number); }
        @Apply Account apply(Account account) { return new Account(accountId, account.number() + number); }
    }

    record Multiply(String accountId, int number) implements Update {
        @Override public boolean change(Accounts accounts) { return accounts.set(accountId, accounts.get(accountId) * number); }
        @Override public Object of(String id) { return new Multiply(id + accountId, number); }
        @Apply Account apply(Account account) { return new Account(accountId, account.number() * number); }
    }

    record AddOther(String accountId, String otherId) implements Update {
        @Override public boolean change(Accounts accounts) { return accounts.set(accountId, accounts.get(accountId) + accounts.get(otherId)); }
        @Override public Object of(String id) { return new AddOther(id + accountId, id + otherId); }
        @Apply Account apply(Account account) {
            return new Account(accountId, account.number() + Fluxzero.loadModel(otherId, Account.class).get().number());
        }
    }

    record Transfer(String fromId, String toId, int number) implements Update {
        @Override public boolean change(Accounts accounts) {
            return accounts.set(fromId, accounts.get(fromId) - number) && accounts.set(toId, accounts.get(toId) + number);
        }
        @Override public Object of(String id) { return new Transfer(id + fromId, id + toId, number); }
        @Apply List<Account> apply(@Association("fromId") Account from, @Association("toId") Account to) {
            return List.of(new Account(fromId, from.number() - number), new Account(toId, to.number() + number));
        }
    }

    record Delete(String accountId) implements Update {
        @Override public boolean change(Accounts accounts) {
            accounts.numbers().put(accountId, List.of());
            return true;
        }
        @Override public Object of(String id) { return new Delete(id + accountId); }
        @Apply Account apply(Account account) { return null; }
    }

    record Refuse(String accountId) implements Update {
        @Override public boolean change(Accounts accounts) { return false; }
        @Override public Object of(String id) { return new Refuse(id + accountId); }
        @AssertLegal void check() { throw new IllegalCommandException("Refused"); }
        @Apply Account apply(Account account) { return new Account(accountId, 0); }
    }

    /** Refused unless the account has the number. It changes the account "c" so that there is something to store. */
    record CheckNumber(String checkedId, int number, String accountId) implements Update {
        CheckNumber(String checkedId, int number) { this(checkedId, number, "c"); }
        @Override public boolean change(Accounts accounts) { return accounts.get(checkedId) == number && accounts.set(accountId, accounts.get(accountId) + 1); }
        @Override public Object of(String id) { return new CheckNumber(id + checkedId, number, id + accountId); }
        @AssertLegal void check(@Association("checkedId") Account checked) {
            if (checked.number() != number) { throw new IllegalCommandException("Unexpected number"); }
        }
        @Apply Account apply(Account account) { return new Account(accountId, account.number() + 1); }
    }
}
