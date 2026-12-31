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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What an update gives when another application changes a Model between the moment that the update reads it and the
 * moment that the update is stored. This combines everything that an update can read, and where it does that, with every
 * change by the other application and every {@link ModelConflictPolicy}.
 * <p>
 * To cover another read, place or change, add it to the enum: all combinations with it are then made.
 */
class ModelConflictMatrixTest {

    /** Whether the account is only stored as events or only as document. */
    enum Kind { EVENTS, DOCUMENTS }

    /** What the update reads: 1 at first, also if there is no such Model, and 5 after the change of the other application. */
    enum Read {
        VALUE, PARENT, CHILDREN, ALIAS, MISSING, MISSING_PARENT, MISSING_ANCESTOR;

        int read(String id) {
            return switch (this) {
                case VALUE, MISSING -> value(Fluxzero.loadModel(id + "-source", Source.class));
                case PARENT -> value(Fluxzero.loadModel(id + "-child", Child.class).ancestor(Source.class).orElseThrow());
                case MISSING_PARENT -> Fluxzero.loadModel(id + "-child", Child.class).parent(Source.class).map(Read::value).orElse(1);
                case MISSING_ANCESTOR -> Fluxzero.loadModel(id + "-child", Child.class).ancestor(Source.class).map(Read::value).orElse(1);
                case CHILDREN -> Fluxzero.loadModel(id + "-source", Source.class).children(Child.class).size();
                case ALIAS -> value(Fluxzero.loadModel(id + "-alias", Source.class));
            };
        }

        private static int value(Graph<Source> source) { return source.isEmpty() ? 1 : source.get().value(); }

        List<Object> prepare(String id) {
            return switch (this) {
                case VALUE -> List.of(new PutSource(id + "-source", null, 1));
                case PARENT, CHILDREN -> List.of(new PutSource(id + "-source", null, 1), new PutChild(id + "-child", id + "-source"));
                case ALIAS -> List.of(new PutSource(id + "-source", id + "-alias", 1), new PutSource(id + "-next", null, 5));
                case MISSING -> List.of();
                case MISSING_PARENT, MISSING_ANCESTOR -> List.of(new PutChild(id + "-child", id + "-source"));
            };
        }

        List<Object> change(String id) {
            return switch (this) {
                case VALUE, PARENT, MISSING, MISSING_PARENT, MISSING_ANCESTOR -> List.of(new PutSource(id + "-source", null, 5));
                case CHILDREN -> Stream.of(1, 2, 3, 4).<Object>map(i -> new PutChild(id + "-child" + i, id + "-source")).toList();
                case ALIAS -> List.of(new PutSource(id + "-source", null, 1), new PutSource(id + "-next", id + "-alias", 5));
            };
        }
    }

    /**
     * Where the update reads that. A rule refuses 5, or refuses whatever it reads. An interceptor, an {@code @Apply} and
     * a function that is given to {@link Graph#update} add what they read.
     */
    enum Place { RULE, REFUSING_RULE, INTERCEPTOR, APPLY, FUNCTION }

    /** What the other application changes meanwhile. */
    enum Meanwhile {
        NOTHING, UNRELATED, WHAT_IS_READ, THE_MODEL_ITSELF, DELETES_THE_MODEL;

        List<Object> updates(Kind kind, Read read, String id) {
            return switch (this) {
                case NOTHING -> List.of();
                case UNRELATED -> List.of(new PutSource(id + "-unrelated", null, 7));
                case WHAT_IS_READ -> read.change(id);
                case THE_MODEL_ITSELF -> List.of(add(kind, id, 100));
                case DELETES_THE_MODEL -> List.of(kind == Kind.EVENTS ? new DeleteAccount(id) : new DeleteDocument(id));
            };
        }
    }

    static Stream<Arguments> settings() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(
                ModelConflictPolicy.RETRY, ModelConflictPolicy.ACCEPT, ModelConflictPolicy.FAIL).map(p -> Arguments.of(kind, p)));
    }

    /** What the other application does as soon as the update has read. */
    static final ThreadLocal<Runnable> meanwhile = new ThreadLocal<>();

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("settings")
    void theUpdateIsMadeAsIfNothingHappenedMeanwhile(Kind kind, ModelConflictPolicy policy) {
        LocalClient client = LocalClient.newInstance(null);
        List<String> differences = new ArrayList<>();
        Map<String, Object> expected = new TreeMap<>();
        try (Fluxzero app = app(client, policy); Fluxzero other = app(client, ModelConflictPolicy.RETRY)) {
            for (boolean exists : new boolean[]{true, false}) {
                for (Place place : Place.values()) {
                    for (Read read : Read.values()) {
                        for (Meanwhile change : Meanwhile.values()) {
                            if (!exists && change == Meanwhile.DELETES_THE_MODEL) { continue; }
                            String id = String.join("-", exists ? "existing" : "new", "" + place, "" + read, "" + change);
                            app.execute(fc -> {
                                if (exists) { Fluxzero.assertAndApply(add(kind, id, 10)); }
                                read.prepare(id).forEach(Fluxzero::assertAndApply);
                            });
                            meanwhile.set(() -> other.execute(
                                    fc -> change.updates(kind, read, id).forEach(Fluxzero::assertAndApply)));
                            Reading update = kind == Kind.EVENTS
                                    ? new AddWhatIsRead(id, place, read) : new AddWhatIsReadToDocument(id, place, read);
                            String outcome = attempt(app, place == Place.FUNCTION ? update::addByFunction : () -> Fluxzero.assertAndApply(update));
                            meanwhile.remove();
                            String wanted = outcome(policy, exists, place, change);
                            if (!wanted.equals(outcome)) { differences.add(id + ": expected " + wanted + " but was " + outcome); }
                            expected.put(id, amount(policy, wanted, exists, place, change));
                        }
                    }
                }
            }
            // What was read does not matter any more once the update is made.
            app.execute(fc -> List.copyOf(expected.keySet()).forEach(id -> {
                Fluxzero.assertAndApply(new PutSource(id + "-source", null, 1000));
                Fluxzero.assertAndApply(new PutSource(id + "-next", null, 1000));
            }));
            compare("in the same application", app, kind, expected, differences);
            compare("in the other application", other, kind, expected, differences);
            try (Fluxzero rebuilt = app(client, policy)) { compare("rebuilt", rebuilt, kind, expected, differences); }
        }
        assertEquals("", String.join("\n", differences));
    }

    /** The cache only follows the storage, so it can still give the state from before the last commit. */
    @Test
    void whatTheSameApplicationChangedJustBeforeIsNoConflict() {
        List<String> outcomes = new ArrayList<>();
        try (Fluxzero app = app(LocalClient.newInstance(null), ModelConflictPolicy.FAIL)) {
            for (Place place : List.of(Place.RULE, Place.INTERCEPTOR, Place.APPLY, Place.FUNCTION)) {
                for (int i = 0; i < 20; i++) {
                    String id = place + "-" + i;
                    AddWhatIsRead update = new AddWhatIsRead(id, place, Read.VALUE);
                    app.execute(fc -> Fluxzero.assertAndApply(new Add(id, 10)));
                    outcomes.add(attempt(app, () -> {
                        Fluxzero.assertAndApply(new PutSource(id + "-source", null, 1));
                        if (place == Place.FUNCTION) { update.addByFunction(); } else { Fluxzero.assertAndApply(update); }
                    }));
                }
            }
            for (int i = 0; i < 40; i++) {
                String id = "parent-" + i;
                Object update = i % 2 == 0 ? new CountParts(id) : new DeleteAccount(id);
                app.execute(fc -> Fluxzero.assertAndApply(new Add(id, 10)));
                outcomes.add(attempt(app, () -> {
                    Fluxzero.assertAndApply(new PutPart(id + "-part", id));
                    Fluxzero.assertAndApply(update);
                }));
            }
        }
        assertEquals(Collections.nCopies(120, "accepted"), outcomes);
    }

    private static String outcome(ModelConflictPolicy policy, boolean exists, Place place, Meanwhile change) {
        if (place == Place.REFUSING_RULE) { return "refused"; }
        boolean conflict = change != Meanwhile.NOTHING && change != Meanwhile.UNRELATED;
        // A function that creates a Model never replaces the one of another application.
        if (place == Place.FUNCTION && !exists && change == Meanwhile.THE_MODEL_ITSELF) { return "conflict"; }
        return switch (policy) {
            case FAIL -> conflict ? "conflict" : "accepted";
            // The decision remains as it was. A Model that both applications create is not merged.
            case ACCEPT -> change == Meanwhile.THE_MODEL_ITSELF && !exists ? "conflict" : "accepted";
            default -> place == Place.RULE && change == Meanwhile.WHAT_IS_READ ? "too much" : "accepted";
        };
    }

    private static Integer amount(ModelConflictPolicy policy, String outcome, boolean exists, Place place, Meanwhile change) {
        Integer current = change == Meanwhile.DELETES_THE_MODEL ? null : exists ? (Integer) 10 : null;
        if (change == Meanwhile.THE_MODEL_ITSELF) { current = (current == null ? 0 : current) + 100; }
        if (!outcome.equals("accepted")) { return current; }
        boolean seesChange = change == Meanwhile.WHAT_IS_READ && (policy == ModelConflictPolicy.RETRY || place == Place.APPLY || place == Place.FUNCTION);
        return (current == null ? 0 : current) + (place == Place.RULE ? 1 : seesChange ? 5 : 1);
    }

    private static String attempt(Fluxzero app, Runnable update) {
        try {
            app.execute(fc -> update.run());
            return "accepted";
        } catch (IllegalCommandException e) {
            return e.getMessage();
        } catch (ModelCommitConflictException e) {
            return "conflict";
        } catch (Throwable e) {
            return e.toString();
        }
    }

    private static void compare(String moment, Fluxzero app, Kind kind, Map<String, Object> expected, List<String> differences) {
        app.execute(fc -> expected.forEach((id, amount) -> {
            Object actual;
            try {
                // The cache follows changes by the other application with a delay.
                Amount account = kind == Kind.EVENTS ? Fluxzero.loadCurrentGraph(id, Account.class).get()
                        : Fluxzero.loadCurrentGraph(id, AccountDocument.class).get();
                actual = account == null ? null : account.amount();
            } catch (Throwable e) {
                actual = e;
            }
            if (!Objects.equals(amount, actual)) {
                differences.add("%s: expected %s but was %s %s".formatted(id, amount, actual, moment));
            }
        }));
    }

    private static Fluxzero app(LocalClient client, ModelConflictPolicy policy) {
        Fluxzero result = DefaultFluxzero.builder().makeApplicationInstance(false).disableKeepalive().disableShutdownHook()
                .configureModelConflictHandling(policy, DefaultModelConflictResolver.INSTANCE, 5).build(client);
        result.registerHandlers(Account.class, AccountDocument.class, Source.class, Child.class, Part.class);
        return result;
    }

    private static Object add(Kind kind, String id, int amount) { return kind == Kind.EVENTS ? new Add(id, amount) : new AddToDocument(id, amount); }

    interface Amount { int amount(); }

    @Model record Account(@EntityId String accountId, int amount) implements Amount {}
    @Model(persistence = ModelPersistence.DOCUMENT) record AccountDocument(@EntityId String documentId, int amount) implements Amount {}
    @Model record Source(@EntityId String sourceId, @Alias String alias, int value) {}
    @Model record Child(@EntityId String childId, @Parent(Source.class) String sourceId) {}

    @Model record Part(@EntityId String partId, @Parent(value = Account.class, deleteOnParentDeletion = true) String accountId) {}

    record PutSource(String sourceId, String alias, int value) {
        @Apply Source apply(@Nullable Source source) { return new Source(sourceId, alias, value); }
    }
    record PutChild(String childId, String sourceId) {
        @Apply Child apply(@Nullable Child child) { return new Child(childId, sourceId); }
    }
    record Add(String accountId, int amount) {
        @Apply Account apply(@Nullable Account account) { return new Account(accountId, amount + (account == null ? 0 : account.amount())); }
    }
    record PutPart(String partId, String accountId) { @Apply Part apply() { return new Part(partId, accountId); } }
    record CountParts(String accountId) {
        @Apply Account apply(Graph<Account> account) { return new Account(accountId, account.children(Part.class).size()); }
    }
    record AddToDocument(String documentId, int amount) {
        @Apply AccountDocument apply(@Nullable AccountDocument account) {
            return new AccountDocument(documentId, amount + (account == null ? 0 : account.amount()));
        }
    }
    record DeleteAccount(String accountId) { @Apply Account apply(Account account) { return null; } }
    record DeleteDocument(String documentId) { @Apply AccountDocument apply(AccountDocument account) { return null; } }

    /** Reads in one place, after which the other application makes its changes. */
    interface Reading {
        String id();
        Place place();
        Read read();

        default int readHere() {
            int result = read().read(id());
            Runnable action = meanwhile.get();
            if (action != null) {
                meanwhile.remove();
                // Another application does not share the thread of this one, on which its commits would belong to this update.
                CompletableFuture.runAsync(action).join();
            }
            return result;
        }

        @AssertLegal default void check() {
            if (place() == Place.RULE && readHere() == 5) { throw new IllegalCommandException("too much"); }
            if (place() == Place.REFUSING_RULE && readHere() > 0) { throw new IllegalCommandException("refused"); }
        }

        void addByFunction();
    }

    record AddWhatIsRead(String accountId, Place place, Read read) implements Reading {
        public String id() { return accountId; }
        public void addByFunction() {
            Fluxzero.loadModel(accountId, Account.class).update(
                    account -> new Account(accountId, (account == null ? 0 : account.amount()) + readHere()));
        }
        @InterceptApply Object intercept() { return place == Place.INTERCEPTOR ? new Add(accountId, readHere()) : this; }
        @Apply Account apply(@Nullable Account account) {
            return new Account(accountId, (account == null ? 0 : account.amount()) + (place == Place.APPLY ? readHere() : 1));
        }
    }

    record AddWhatIsReadToDocument(String documentId, Place place, Read read) implements Reading {
        public String id() { return documentId; }
        public void addByFunction() {
            Fluxzero.loadModel(documentId, AccountDocument.class).update(
                    account -> new AccountDocument(documentId, (account == null ? 0 : account.amount()) + readHere()));
        }
        @InterceptApply Object intercept() { return place == Place.INTERCEPTOR ? new AddToDocument(documentId, readHere()) : this; }
        @Apply AccountDocument apply(@Nullable AccountDocument account) {
            return new AccountDocument(documentId, (account == null ? 0 : account.amount()) + (place == Place.APPLY ? readHere() : 1));
        }
    }
}
