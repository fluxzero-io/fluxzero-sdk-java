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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code @Apply} runs again when its Model is rebuilt. A legality check or explicit update that it makes belongs to
 * the moment its update was accepted, so a rebuild neither repeats the check nor commits the update again.
 */
@Timeout(60)
class ModelReplayNestedUpdateTest {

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
}
