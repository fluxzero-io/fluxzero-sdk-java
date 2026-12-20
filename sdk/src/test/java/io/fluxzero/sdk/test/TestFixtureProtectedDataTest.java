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

package io.fluxzero.sdk.test;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import jakarta.annotation.Nullable;
import io.fluxzero.sdk.publishing.dataprotection.DropProtectedData;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.sdk.test.TestFixture.RESTORE_PROTECTED_DATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TestFixtureProtectedDataTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expectationsSeeProtectedValuesAsAHandlerDoes(boolean async) {
        CardHandler handler = new CardHandler();
        fixture(async, handler)
                .whenCommand(new AddCard("wallet", "4111"))
                .expectEvents(new CardAdded("wallet", "4111"))
                .expectNoEventsLike(new CardAdded("wallet", null))
                .expectCommands(new CheckCard("wallet", "4111"))
                .expectNewSchedules(new ExpireCard("wallet", "4111"))
                .expectCustom("cards", new CardAdded("wallet", "4111"));
        assertEquals("4111", handler.seen.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelEventIsComparedAsAHandlerSeesIt(boolean async) {
        ModelCardHandler handler = new ModelCardHandler();
        fixture(async, handler)
                .whenCommand(new StoreCard("wallet", "4111"))
                .expectEvents(new StoreCard("wallet", "4111"))
                .expectNoEventsLike(new StoreCard("wallet", null));
        assertEquals("4111", handler.seen.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInputPublishedByAnApplyInterceptorIsComparedAsAHandlerSeesIt(boolean async) {
        fixture(async, new ModelCardHandler())
                .whenCommand(new ScanCard("wallet", "4111"))
                .expectEvents(new StoreCard("wallet", "4111"), new ScanCard("wallet", "4111"))
                .expectNoEventsLike(new StoreCard("wallet", null))
                .expectNoEventsLike(new ScanCard("wallet", null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExplicitlyAppliedModelUpdateIsComparedAsAHandlerSeesIt(boolean async) {
        fixture(async, new ModelCardHandler())
                .givenCommands(new StoreCard("wallet", "4111"))
                .whenApplying(fc -> Fluxzero.loadGraph("wallet", Wallet.class)
                        .assertAndApply(new StoreCard("wallet", "5500")))
                .expectEvents(new StoreCard("wallet", "5500"))
                .expectNoEventsLike(new StoreCard("wallet", null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStoredFormOfAModelEventIsComparedWhenRestoringIsSwitchedOff(boolean async) {
        fixture(async, new ModelCardHandler()).withProperty(RESTORE_PROTECTED_DATA_PROPERTY, "false")
                .whenCommand(new ScanCard("wallet", "4111"))
                .expectEvents(new StoreCard("wallet", null), new ScanCard("wallet", null))
                .expectNoEventsLike(new StoreCard("wallet", "4111"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDroppedModelEventValueIsNoLongerVisible(boolean async) {
        fixture(async, new DroppingModelCardHandler())
                .whenCommand(new StoreCard("wallet", "4111"))
                .expectEvents(new StoreCard("wallet", null))
                .expectNoEventsLike(new StoreCard("wallet", "4111"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDroppedValueIsNoLongerVisible(boolean async) {
        fixture(async, new CardHandler(), new DroppingHandler())
                .whenCommand(new AddCard("wallet", "4111"))
                .expectEvents(new CardAdded("wallet", null))
                .expectNoEventsLike(new CardAdded("wallet", "4111"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStoredFormIsComparedWhenRestoringIsSwitchedOff(boolean async) {
        fixture(async, new CardHandler()).withProperty(RESTORE_PROTECTED_DATA_PROPERTY, "false")
                .whenCommand(new AddCard("wallet", "4111"))
                .expectEvents(new CardAdded("wallet", null))
                .expectCommands(new CheckCard("wallet", null))
                .expectNoEventsLike(new CardAdded("wallet", "4111"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void messagesWithoutProtectedValuesAreUnchanged(boolean async) {
        fixture(async, new CardHandler())
                .whenCommand(new AddCard("wallet", null))
                .expectEvents(new CardAdded("wallet", null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLocallyHandledCommandIsComparedAsItsHandlerSawIt(boolean async) {
        fixture(async, new LocalOuterHandler(), new LocalCardHandler())
                .whenCommand(new StartLocal("wallet", "4111"))
                .expectCommands(new CheckCard("wallet", "4111"))
                .expectResult("4111");
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void passiveConsumerIgnoresCommandDrop(boolean async) {
        var handler = new PassiveCards();
        fixture(async, new ForwardCards(), handler)
                .whenCommand(new AddCard("wallet", "4111"))
                .expectCommands(new VerifyCard("4111"));
        assertEquals("4111", handler.seen.get());
    }

    @DropProtectedData record VerifyCard(@ProtectData String cardNumber) {}

    static class ForwardCards {
        @HandleCommand void handle(AddCard command) {
            Fluxzero.sendAndForgetCommand(new VerifyCard(command.cardNumber()));
        }
    }

    @Consumer(name = "passiveCards", passive = true)
    static class PassiveCards {
        final AtomicReference<String> seen = new AtomicReference<>();

        @HandleCommand void handle(VerifyCard command) {
            seen.set(command.cardNumber());
        }
    }

    record AddCard(String walletId, @ProtectData String cardNumber) {
    }

    record CardAdded(String walletId, @ProtectData String cardNumber) {
    }

    record CheckCard(String walletId, @ProtectData String cardNumber) {
    }

    @Model(searchable = false)
    record Wallet(@EntityId String walletId, int cards) {
    }

    record StoreCard(String walletId, @ProtectData String cardNumber) {
        @Apply
        Wallet apply(@Nullable Wallet wallet) {
            return new Wallet(walletId, wallet == null ? 1 : wallet.cards() + 1);
        }
    }

    record ScanCard(String walletId, @ProtectData String cardNumber) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        StoreCard toStore() {
            return new StoreCard(walletId, cardNumber);
        }
    }

    static class ModelCardHandler {
        final AtomicReference<String> seen = new AtomicReference<>();

        @HandleEvent
        void handle(StoreCard event) {
            seen.set(event.cardNumber());
        }
    }

    static class DroppingModelCardHandler {
        @HandleEvent
        @DropProtectedData
        void handle(StoreCard event) {
        }
    }

    record ExpireCard(String walletId, @ProtectData String cardNumber) {
    }

    record StartLocal(String walletId, String cardNumber) {
    }

    static class CardHandler {
        final AtomicReference<String> seen = new AtomicReference<>();

        @HandleCommand
        void handle(AddCard command) {
            if (command.cardNumber() == null) {
                Fluxzero.publishEvent(new CardAdded(command.walletId(), null));
                return;
            }
            Fluxzero.publishEvent(new CardAdded(command.walletId(), command.cardNumber()));
            Fluxzero.sendAndForgetCommand(new CheckCard(command.walletId(), command.cardNumber()));
            Fluxzero.schedule(new Schedule(new ExpireCard(command.walletId(), command.cardNumber()), "expire",
                                           Fluxzero.currentTime().plusSeconds(3600)));
            Fluxzero.get().customGateway("cards").sendAndForget(
                    new CardAdded(command.walletId(), command.cardNumber()));
        }

        @HandleEvent
        void handle(CardAdded event) {
            seen.set(event.cardNumber());
        }

        @HandleCommand
        void handle(CheckCard command) {
        }
    }

    static class DroppingHandler {
        @HandleEvent
        @DropProtectedData
        void handle(CardAdded event) {
        }
    }

    static class LocalOuterHandler {
        @HandleCommand
        String handle(StartLocal command) {
            return Fluxzero.sendCommandAndWait(new CheckCard(command.walletId(), command.cardNumber()));
        }
    }

    @LocalHandler
    static class LocalCardHandler {
        @HandleCommand
        String handle(CheckCard command) {
            return command.cardNumber();
        }
    }
}
