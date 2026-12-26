/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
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
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Every accepted update must leave Models that can be read, with the value that they had when the update was applied.
 * The sequences are random but fixed by their seed. They mix updates that use one Model with updates in which Models
 * receive, select, load and change each other, also while another application changes the same Models.
 */
@Timeout(60)
class ModelRebuildTest {

    private static final int SEQUENCES = 20, UPDATES = 6;
    private static final ThreadLocal<Runnable> interference = new ThreadLocal<>();

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"RETRY", "ACCEPT"})
    void modelsThatLoadAndChangeEachOther(ModelConflictPolicy policy) {
        compare(policy, List.of(new NewGroup("g0"), new NewGroup("g1"),
                                new NewAccount("a0", "g0"), new NewAccount("a1", "g1"), new NewAccount("a2", "g0"),
                                new NewShape("s0", "g0", false), new NewShape("s1", "g1", true),
                                new NewShape("s2", "g0", false)), random -> related(random, 0),
                Map.of("g0", Group.class, "g1", Group.class, "a0", Account.class, "a1", Account.class,
                       "a2", Account.class, "s0", Shape.class, "s1", Shape.class, "s2", Shape.class));
    }

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"RETRY", "ACCEPT"})
    void modelsThatAreChangedByThePayloadThemselvesAndTheirMembers(ModelConflictPolicy policy) {
        compare(policy, List.of(new PutOwner("o0", 1), new PutOwner("o1", 2), new PutTag("t0", "k0", "o0"),
                                new PutTag("t1", "k1", "o1"), new PutLeft("l0", null, 1), new PutLeft("l1", "o0", 2),
                                new PutRight("r0", 1), new PutRight("r1", 2)), ModelRebuildTest::composed,
                Map.of("o0", Owner.class, "o1", Owner.class, "l0", Left.class, "l1", Left.class,
                       "r0", Right.class, "r1", Right.class));
    }

    /** Compares what the writing application has with what other applications read from the stored events. */
    private static void compare(ModelConflictPolicy policy, List<Object> setup,
                                Function<Random, Object> updates, Map<String, Class<?>> models) {
        for (int seed = 0; seed < SEQUENCES; seed++) {
            Random random = new Random(seed);
            LocalClient client = LocalClient.newInstance(null);
            List<String> history = new ArrayList<>();
            List<String> ids = models.keySet().stream().sorted().toList();
            try (Fluxzero writer = app(client, policy); Fluxzero other = app(client, policy);
                 Fluxzero reader = app(client, policy)) {
                setup.forEach(update -> writer.execute(fc -> Fluxzero.assertAndApply(update)));
                for (int i = 0; i < UPDATES; i++) {
                    Object update = updates.apply(random);
                    String selected = random.nextInt(3) == 0 ? ids.get(random.nextInt(ids.size())) : null;
                    Object concurrent = random.nextInt(3) == 0 ? updates.apply(random) : null;
                    if (concurrent != null) {
                        interference.set(() -> attempt(other, null, null, concurrent, history, "  meanwhile "));
                    }
                    attempt(random.nextInt(4) == 0 ? other : writer, selected,
                            selected == null ? null : models.get(selected), update, history, "");
                    interference.remove();
                    if (random.nextInt(3) == 0) {
                        state(reader, ids, models);
                    }
                }
                Map<String, Object> live = state(writer, ids, models);
                String message = policy + ", seed " + seed + "\n" + String.join("\n", history);
                live.forEach((id, value) -> assertFalse(value instanceof Throwable,
                                                        () -> id + ": " + value + "\n" + message));
                assertEquals(live, state(other, ids, models), message);
                assertEquals(live, state(reader, ids, models), message);
                try (Fluxzero rebuilt = app(client, policy)) {
                    assertEquals(live, state(rebuilt, ids.reversed(), models), message);
                }
            }
        }
    }

    private static void attempt(Fluxzero app, @Nullable String selected, @Nullable Class<?> type, Object update,
                                List<String> history, String prefix) {
        String description = prefix + update + (selected == null ? "" : " on " + selected);
        try {
            app.execute(fc -> {
                if (selected == null) {
                    Fluxzero.assertAndApply(update);
                } else {
                    Fluxzero.loadGraph(selected, type).assertAndApply(update);
                }
            });
            history.add(description);
        } catch (RuntimeException e) {
            history.add(description + " refused: " + e);
        }
    }

    private static Map<String, Object> state(Fluxzero app, List<String> ids, Map<String, Class<?>> models) {
        Map<String, Object> result = new TreeMap<>();
        ids.forEach(id -> result.put(id, app.<Object>apply(fc -> {
            try {
                // The cache follows changes by the other application with a delay.
                return Optional.ofNullable((Object) Fluxzero.loadCurrentGraph(id, models.get(id)).get());
            } catch (RuntimeException e) {
                return e;
            }
        })));
        return result;
    }

    private static Fluxzero app(LocalClient client, ModelConflictPolicy policy) {
        Fluxzero result = DefaultFluxzero.builder().makeApplicationInstance(false).disableKeepalive()
                .disableShutdownHook()
                .configureModelConflictHandling(policy, DefaultModelConflictResolver.INSTANCE, 20).build(client);
        result.registerHandlers(Group.class, Account.class, Shape.class, Circle.class, Square.class,
                                Owner.class, Tag.class, Left.class, Right.class);
        return result;
    }

    /** Lets another application change Models between the first read of an apply and its commit. */
    private static void interfere() {
        Runnable action = interference.get();
        if (action != null && !Entity.isLoading()) {
            interference.remove();
            CompletableFuture.runAsync(action).join();
        }
    }

    private static int bounded(int value) {
        return Math.floorMod(value, 9973);
    }

    private static List<Object> list(Random random, int size, IntFunction<Object> element) {
        return IntStream.range(0, size).mapToObj(element).toList();
    }

    // Models that load, receive and change each other

    private static Object related(Random random, int depth) {
        String group = "g" + random.nextInt(2), account = "a" + random.nextInt(3), shape = "s" + random.nextInt(3);
        int n = random.nextInt(5);
        return switch (random.nextInt(depth > 1 ? 13 : 17)) {
            case 0 -> new ChangeChildren(group, n);
            case 1 -> new ChangeLoaded(n);
            case 2 -> new ChangeOwned(group, account, n);
            case 3 -> new ChangeShapes(group, n);
            case 4 -> new Bump(account, n);
            case 5 -> new ChangeSiblings(shape, n);
            case 6 -> new Move(account, group);
            case 7 -> new Exchange(group, account, shape);
            case 8 -> new ChangeAll(n);
            case 9 -> new AddOther(account, "a" + random.nextInt(3));
            case 10 -> new AddPrevious(account);
            case 11 -> new Delete(account);
            case 12 -> new NewAccount(account, group);
            case 13, 14 -> new Nest(group, list(random, 2, i -> related(random, depth + 1)), random.nextBoolean());
            default -> new Split(List.of(new Bump(account, 1), related(random, depth + 1), new ChangeLoaded(n),
                                         related(random, depth + 1)));
        };
    }

    private static List<Object> changeChildren(Graph<Group> group, int n) {
        int sum = group.childModels(Account.class).stream().mapToInt(Account::value).sum()
                  + group.childModels(Shape.class).stream().mapToInt(Shape::value).sum();
        interfere();
        List<Object> result = new ArrayList<>();
        group.childModels(Account.class).forEach(a -> result.add(a.with(a.value() + sum + n)));
        group.childModels(Shape.class).forEach(s -> result.add(s.with(s.value() + 2 * sum + n)));
        return result;
    }

    @Model(searchable = false)
    record Group(@EntityId String groupId, int value) {
        @Apply
        List<Object> change(ChangeOwned update, Graph<Group> self) {
            List<Object> result = changeChildren(self, update.n());
            result.add(new Group(groupId, bounded(value + 1)));
            return result;
        }
    }

    @Model(searchable = false)
    record Account(@EntityId String accountId, @Parent(Group.class) String groupId, int value) {
        Account with(int value) {
            return new Account(accountId, groupId, bounded(value));
        }

        @Apply
        Account change(ChangeOwned update) {
            return with(value + 500);
        }

        @Apply
        Account change(Exchange update) {
            return with(value + 700);
        }
    }

    @Model(searchable = false)
    sealed interface Shape permits Circle, Square {
        @EntityId String shapeId();

        @Parent(Group.class) String groupId();

        int value();

        Shape with(int value);
    }

    @Model(searchable = false)
    record Circle(@EntityId String shapeId, @Parent(Group.class) String groupId, int value) implements Shape {
        @Override
        public Shape with(int value) {
            return new Circle(shapeId, groupId, bounded(value));
        }

        @Apply
        List<Shape> change(ChangeSiblings update) {
            return Fluxzero.loadGraph(groupId, Group.class).childModels(Shape.class).stream()
                    .map(shape -> shape.with(shape.value() + value + update.n())).toList();
        }
    }

    @Model(searchable = false, snapshotPeriod = 2)
    record Square(@EntityId String shapeId, @Parent(Group.class) String groupId, int value) implements Shape {
        @Override
        public Shape with(int value) {
            return new Square(shapeId, groupId, bounded(value));
        }
    }

    record NewGroup(String groupId) {
        @Apply
        Group apply() {
            return new Group(groupId, 1);
        }
    }

    record NewAccount(String accountId, String groupId) {
        @Apply
        Account apply(@Nullable Account current) {
            return current == null ? new Account(accountId, groupId, 1) : current;
        }
    }

    record NewShape(String shapeId, String groupId, boolean square) {
        @Apply
        Shape apply() {
            return square ? new Square(shapeId, groupId, 1) : new Circle(shapeId, groupId, 1);
        }
    }

    record Bump(String accountId, int n) {
        @Apply
        Account apply(Account account) {
            interfere();
            return account.with(account.value() + n);
        }
    }

    record AddOther(String accountId, String otherId) {
        @Apply
        Account apply(Account account, @Association("otherId") Account other) {
            interfere();
            return account.with(account.value() * 3 + other.value());
        }
    }

    record AddPrevious(String accountId) {
        @Apply
        Account apply(Graph<Account> account) {
            Graph<Account> previous = account.previous();
            Account before = previous == null ? null : previous.get();
            return account.get().with(account.get().value() * 2 + (before == null ? 7 : before.value()));
        }
    }

    record Delete(String accountId) {
        @Apply
        Account apply(Account account) {
            return null;
        }
    }

    record Move(String accountId, String to) {
        @Apply
        Account apply(Account account) {
            return new Account(account.accountId(), to, account.value());
        }
    }

    record ChangeChildren(String groupId, int n) {
        @Apply
        List<Object> apply(Graph<Group> group) {
            return changeChildren(group, n);
        }
    }

    record ChangeLoaded(int n) {
        @Apply
        List<Object> apply() {
            List<Account> accounts = IntStream.range(0, 3).mapToObj(i -> (Account) Fluxzero.loadModel(
                    "a" + i, Account.class).get()).filter(Objects::nonNull).toList();
            List<Shape> shapes = IntStream.range(0, 3).mapToObj(i -> (Shape) Fluxzero.loadModel(
                    "s" + i, Shape.class).get()).filter(Objects::nonNull).toList();
            int accountSum = accounts.stream().mapToInt(Account::value).sum();
            int shapeSum = shapes.stream().mapToInt(Shape::value).sum();
            interfere();
            List<Object> result = new ArrayList<>();
            accounts.forEach(a -> result.add(a.with(a.value() * 2 + shapeSum + n)));
            shapes.forEach(s -> result.add(s.with(s.value() * 3 + accountSum + n)));
            return result;
        }
    }

    record ChangeOwned(String groupId, String accountId, int n) {
    }

    record ChangeShapes(String groupId, int n) {
        @Apply
        List<Shape> apply(Graph<Group> group) {
            return group.childModels(Shape.class).stream()
                    .map(shape -> shape.with(shape.value() + group.get().value() + n)).toList();
        }
    }

    record ChangeSiblings(String shapeId, int n) {
    }

    record Exchange(String groupId, String accountId, String shapeId) {
        @Apply
        List<Object> apply(Group group, Account account, Shape shape) {
            return List.of(new Group(groupId, bounded(group.value() + account.value())),
                           account.with(account.value() + shape.value()), shape.with(shape.value() + group.value()));
        }
    }

    record ChangeAll(int n) {
        @Apply
        List<Object> apply(Graph<Group> group) {
            List<Object> result = changeChildren(group, n);
            result.add(new Group(group.get().groupId(), bounded(group.get().value() + n)));
            return result;
        }
    }

    record Nest(String groupId, List<Object> nested, boolean onGraph) {
        @Apply
        Group apply(Group group) {
            nested.forEach(update -> {
                if (onGraph && !(update instanceof Bump)) {
                    Fluxzero.loadGraph(groupId, Group.class).assertAndApply(update);
                } else {
                    Fluxzero.assertAndApply(update);
                }
            });
            return new Group(groupId, bounded(group.value() + 1));
        }
    }

    record Split(List<Object> updates) {
        @InterceptApply
        List<Object> split() {
            interfere();
            return updates;
        }
    }

    // Models that the payload, the Model and its members change in one update

    private static Object composed(Random random) {
        return random.nextInt(4) == 0 ? new Split(list(random, 2 + random.nextInt(2), i -> single(random)))
                : single(random);
    }

    private static Object single(Random random) {
        String own = String.valueOf(random.nextInt(2)), other = String.valueOf(random.nextInt(2));
        int n = random.nextInt(64);
        return switch (random.nextInt(14)) {
            case 0 -> new PutOwner("o" + own, n);
            case 1 -> new PutTag("t" + own, "k" + random.nextInt(3), random.nextInt(3) == 0 ? null : "o" + other);
            case 2 -> new PutLeft("l" + own, random.nextInt(3) == 0 ? null : "o" + other, n);
            case 3 -> new PutRight("r" + own, n);
            case 4 -> random.nextBoolean() ? new RemoveLeft("l" + own) : new RemoveOwner("o" + own);
            case 5, 6, 7 -> new ChangeByTag("l" + own, "r" + other, "k" + random.nextInt(4), n);
            case 8, 9, 10 -> new ChangeWithOwner("l" + own, "r" + other, "m" + other, n);
            default -> new ChangeBoth("l" + own, "r" + other, "m" + other,
                                      random.nextInt(3) == 0 ? null : "t" + other, n);
        };
    }

    private static int hash(Object... values) {
        int result = 17;
        for (Object value : values) {
            result = bounded(result * 31 + (value == null ? 3 : value.toString().hashCode()));
        }
        return result;
    }

    @Model(searchable = false)
    record Owner(@EntityId String ownerId, int value) {
    }

    @Model(searchable = false)
    record Tag(@EntityId String tagId, @Alias String code,
               @Parent(value = Owner.class, pathInParent = "tags", deleteOnParentDeletion = false) String tagOwner) {
    }

    @Model(searchable = false)
    record Left(@EntityId String leftId,
                @Parent(value = Owner.class, pathInParent = "lefts", deleteOnParentDeletion = false) String leftOwner,
                int value, @Member List<Line> lines) {
        Left with(int value) {
            return new Left(leftId, leftOwner, bounded(value), lines);
        }

        @Apply
        Left apply(ChangeBoth update, @Nullable Right right, @Nullable Owner owner) {
            return with(hash(value, right, owner));
        }

        @Apply
        Left apply(ChangeWithOwner update, @Nullable Right right, @Nullable Owner owner) {
            return with(hash(value, right, owner));
        }

        @Apply
        Left apply(ChangeByTag update, @Nullable Right right, @Association("code") @Nullable Tag tag,
                   @Nullable Owner owner) {
            return with(hash(value, right, tag, owner));
        }
    }

    @Model(searchable = false)
    record Right(@EntityId String rightId, int value, @Member List<Line> lines) {
        Right with(int value) {
            return new Right(rightId, bounded(value), lines);
        }

        @Apply
        Right apply(ChangeBoth update, @Nullable Left left) {
            return with(hash(value, left));
        }

        @Apply
        Right apply(ChangeWithOwner update, @Nullable Left left) {
            return with(hash(value, left));
        }

        @Apply
        Right apply(ChangeByTag update, @Nullable Left left) {
            return update.n() % 2 == 0 ? this : with(hash(value, left));
        }
    }

    record Line(@EntityId String lineId, int value) {
        @Apply
        Line apply(ChangeBoth update, @Nullable Left left, @Nullable Right right) {
            return new Line(lineId, hash(value, left, right));
        }

        @Apply
        Line apply(ChangeWithOwner update, @Nullable Left left, @Nullable Right right) {
            return new Line(lineId, hash(value, left, right));
        }
    }

    private static List<Line> lines() {
        return List.of(new Line("m0", 1), new Line("m1", 2));
    }

    record PutOwner(String ownerId, int n) {
        @Apply
        Owner apply(@Nullable Owner current) {
            return new Owner(ownerId, n);
        }
    }

    record PutTag(String tagId, String code, String tagOwner) {
        @Apply
        Tag apply(@Nullable Tag current) {
            return new Tag(tagId, code, tagOwner);
        }
    }

    record PutLeft(String leftId, String leftOwner, int n) {
        @Apply
        Left apply(@Nullable Left current) {
            return new Left(leftId, leftOwner, n, lines());
        }
    }

    record PutRight(String rightId, int n) {
        @Apply
        Right apply(@Nullable Right current) {
            return new Right(rightId, n, lines());
        }
    }

    record RemoveLeft(String leftId) {
        @Apply
        Left apply(Left current) {
            return null;
        }
    }

    record RemoveOwner(String ownerId) {
        @Apply
        Owner apply(Owner current) {
            return null;
        }
    }

    record ChangeBoth(String leftId, String rightId, String lineId, String tagId, int n) {
        @AssertLegal
        void check(@Nullable Tag tag) {
        }

        @Apply
        Left apply(Left left) {
            interfere();
            return n % 4 == 0 ? left : n % 16 == 1 ? null : left.with(left.value() + n);
        }

        @Apply
        Right apply(Right right) {
            return n % 3 == 0 ? right : n % 13 == 1 ? null : right.with(right.value() + n);
        }
    }

    record ChangeWithOwner(String leftId, String rightId, String lineId, int n) {
        @Apply
        Left apply(Left left) {
            interfere();
            return n % 4 == 0 ? left : left.with(left.value() + n);
        }

        @Apply
        Right apply(Right right) {
            return n % 3 == 0 ? right : right.with(right.value() + n);
        }

        @Apply
        Owner apply(Owner owner) {
            return n % 2 == 0 ? owner : new Owner(owner.ownerId(), bounded(owner.value() + 1));
        }
    }

    record ChangeByTag(String leftId, String rightId, String code, int n) {
        @Apply
        Left apply(Left left) {
            return n % 3 == 0 ? left : left.with(left.value() + 1);
        }

        @Apply
        Right apply(Right right, @Nullable Left left) {
            interfere();
            return n % 3 == 1 ? right : right.with(hash(right.value(), left));
        }
    }
}
