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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code assertAndApply} on the result of {@link Fluxzero#loadModel} stores the update, like
 * {@link Graph#assertAndApply(Object)} does.
 */
class ModelEntityWriteTest {

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync() : TestFixture.create();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assertAndApplyOnALoadedModelStoresTheUpdate(boolean async) {
        fixture(async).givenCommands(new OpenAccount("account"))
                .whenExecuting(fc -> {
                    Entity<Account> result = Fluxzero.loadModel("account", Account.class)
                            .assertAndApply(new Rename("account", "renamed"));
                    assertEquals(new Account("account", "renamed", List.of()), result.get());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new Rename("account", "renamed"))
                .expectThat(fc -> {
                    assertEquals("renamed", Fluxzero.loadModel("account", Account.class).get().name());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("account"));
                    assertEquals("renamed", Fluxzero.loadModel("account", Account.class).get().name());
                    assertEquals(2, fc.eventStore().getEvents("account").count());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assertAndApplyOnAMissingModelCreatesIt(boolean async) {
        fixture(async)
                .whenExecuting(fc -> {
                    Entity<Account> result = Fluxzero.loadModel("account", Account.class)
                            .assertAndApply(new OpenAccount("account"));
                    assertEquals(new Account("account", "new", List.of()), result.get());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new OpenAccount("account"))
                .expectThat(fc -> assertEquals(new Account("account", "new", List.of()),
                                               Fluxzero.loadModel("account", Account.class).get()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUpdateStoresNothing(boolean async) {
        fixture(async).givenCommands(new OpenAccount("account"))
                .whenExecuting(fc -> {
                    assertThrows(IllegalCommandException.class,
                                 () -> Fluxzero.loadModel("account", Account.class)
                                         .assertAndApply(new Rename("account", "forbidden")));
                    assertEquals("new", Fluxzero.loadModel("account", Account.class).get().name());
                    assertEquals(1, fc.eventStore().getEvents("account").count());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void severalUpdatesAndAMemberAreStoredInOrder(boolean async) {
        fixture(async).givenCommands(new OpenAccount("account"))
                .whenExecuting(fc -> {
                    Entity<Account> result = Fluxzero.loadModel("account", Account.class)
                            .assertAndApply(new Rename("account", "first"), new AddCard("account", "card"));
                    assertEquals(new Account("account", "first", List.of(new Card("card"))), result.get());
                })
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new Rename("account", "first"), new AddCard("account", "card"))
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("account"));
                    assertEquals(new Account("account", "first", List.of(new Card("card"))),
                                 Fluxzero.loadModel("account", Account.class).get());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applyWithoutAssertingStaysInMemory(boolean async) {
        fixture(async).givenCommands(new OpenAccount("account"))
                .whenExecuting(fc -> {
                    Entity<Account> result = Fluxzero.loadModel("account", Account.class)
                            .apply(new Rename("account", "in-memory"));
                    assertEquals("in-memory", result.get().name());
                    assertEquals("new", Fluxzero.loadModel("account", Account.class).get().name());
                })
                .expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @Model(searchable = false)
    record Account(@EntityId String accountId, String name, @Member List<Card> cards) {}

    record Card(@EntityId String cardId) {}

    record OpenAccount(String accountId) {
        @Apply Account apply() { return new Account(accountId, "new", List.of()); }
    }

    record Rename(String accountId, String name) {
        @AssertLegal void allowed() {
            if (name.equals("forbidden")) { throw new IllegalCommandException("forbidden name"); }
        }
        @Apply Account apply(Account account) { return new Account(accountId, name, account.cards()); }
    }

    record AddCard(String accountId, String cardId) {
        @Apply Card apply() { return new Card(cardId); }
    }
}
