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

import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

class InterceptedInputTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theReplacementIsStoredAndTheInputIsOnlyPublished(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new RegisterCard("w", "4111-1111"))
                .expectOnlyEvents(new CardRegistered("w", "1111", 1), new RegisterCard("w", "4111-1111"))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of(OpenWallet.class, CardRegistered.class), storedTypes(fc, "w"));
                    assertEquals(new Wallet("w", List.of("1111")), reload(fc, "w"));
                    assertEquals(List.of(new RegisterCard("w", "4111-1111"), new CardRegistered("w", "1111", 1)),
                                 recorder.events);
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theInputOfACreatingReplacementIsPublished(boolean async) {
        OpeningRecorder recorder = new OpeningRecorder();
        fixture(async, Wallet.class, recorder)
                .whenCommand(new RequestWallet("w"))
                .expectOnlyEvents(new RequestWallet("w"), new OpenWallet("w"))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of(new RequestWallet("w"), new OpenWallet("w")), recorder.events);
                    assertEquals(List.of(OpenWallet.class), storedTypes(fc, "w"));
                    assertEquals(new Wallet("w", List.of()), reload(fc, "w"));
                })
                .andThen().whenCommand(new RegisterCard("w", "4111-1111"))
                .expectOnlyEvents(new RegisterCard("w", "4111-1111"), new CardRegistered("w", "1111", 1))
                .expectThat(fc -> assertEquals(new Wallet("w", List.of("1111")), reload(fc, "w")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theInputOfADeletingReplacementIsPublished(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new RequestClosure("w"))
                .expectOnlyEvents(new RequestClosure("w"), new WalletClosed("w"))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of(new RequestClosure("w"), new WalletClosed("w")), recorder.events);
                    assertEquals(List.of(OpenWallet.class, WalletClosed.class), storedTypes(fc, "w"));
                    assertNull(reload(fc, "w"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainingContinuesAcrossCommitsAndReplay(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"), new RegisterCard("w", "4111-2222"))
                .whenCommand(new RegisterCard("w", "4111-3333"))
                .expectOnlyEvents(new CardRegistered("w", "3333", 2), new RegisterCard("w", "4111-3333"))
                .expectThat(fc -> {
                    assertEquals(List.of(OpenWallet.class, CardRegistered.class, CardRegistered.class),
                                 storedTypes(fc, "w"));
                    assertEquals(new Wallet("w", List.of("2222", "3333")), reload(fc, "w"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nothingIsRetainedWhenTheReplacementLeavesTheModelUnchanged(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new RenameWallet("w"))
                .expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nothingIsRetainedWhenTheInterceptorSuppressesTheInput(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new MaybeRegister("w", "suppress"))
                .expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRetainingInterceptorMayNotReturnItsInput(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new MaybeRegister("w", "keep"))
                .expectExceptionalResult(failure(async, "returned its input"))
                .expectNoEvents()
                .andThen().whenCommand(new MaybeRegister("w", "both"))
                .expectExceptionalResult(failure(async, "returned its input"))
                .expectNoEvents()
                .expectThat(fc -> assertEquals(new Wallet("w", List.of()), reload(fc, "w")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theInputIsPublishedOnceAfterSeveralReplacements(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new RegisterTwice("w"))
                .expectOnlyEvents(new CardRegistered("w", "0001", 1), new CardRegistered("w", "0002", 2),
                                  new RegisterTwice("w"))
                .expectThat(fc -> {
                    assertEquals(List.of(new RegisterTwice("w"), new CardRegistered("w", "0001", 1),
                                         new CardRegistered("w", "0002", 2)), recorder.events);
                    assertEquals(List.of(OpenWallet.class, CardRegistered.class, CardRegistered.class),
                                 storedTypes(fc, "w"));
                    assertEquals(new Wallet("w", List.of("0001", "0002")), reload(fc, "w"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterceptorOnTheModelCanRetainTheInput(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new AddByModel("w", "5555"))
                .expectOnlyEvents(new CardRegistered("w", "5555", 1), new AddByModel("w", "5555"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChainOfRetainingInterceptorsPublishesEveryInput(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new ScanCard("w", "4111-7777"))
                .expectOnlyEvents(new CardRegistered("w", "7777", 1), new RegisterCard("w", "4111-7777"),
                                  new ScanCard("w", "4111-7777"))
                .expectThat(fc -> {
                    assertEquals(List.of(new ScanCard("w", "4111-7777"), new RegisterCard("w", "4111-7777"),
                                         new CardRegistered("w", "7777", 1)), recorder.events);
                    assertEquals(List.of(OpenWallet.class, CardRegistered.class), storedTypes(fc, "w"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExplicitPipelineCallRetainsTheInput(boolean async) {
        fixture(async, Wallet.class, new ExplicitHandler())
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new RegisterExplicitly("w", "4111-6666"))
                .expectOnlyEvents(new CardRegistered("w", "6666", 1), new RegisterCard("w", "4111-6666"))
                .expectResult("registered");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStagedGraphChangeReplacesTheInput(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new TagWallet("w", "gold", false))
                .expectOnlyEvents(new TagWallet("w", "gold", false))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of(new TagWallet("w", "gold", false)), recorder.events);
                    assertEquals(new Wallet("w", List.of("gold")), reload(fc, "w"));
                })
                .andThen().whenCommand(new TagWallet("w", "blue", true))
                .expectOnlyEvents(new TagWallet("w", "blue", true), new CardRegistered("w", "blue", 2))
                .expectThat(fc -> {
                    assertEquals(List.of(new TagWallet("w", "gold", false), new TagWallet("w", "blue", true),
                                         new CardRegistered("w", "blue", 2)), recorder.events);
                    assertEquals(new Wallet("w", List.of("gold", "blue-tag", "blue")), reload(fc, "w"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theRetainedInputIsPublishedWithoutItsProtectedValue(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new ProtectedCard("w", "4111-9999"))
                .expectThat(fc -> {
                    var published = fc.client().getTrackingClient(io.fluxzero.common.MessageType.EVENT)
                            .readFromIndex(0, 100).stream()
                            .filter(event -> ProtectedCard.class.getName().equals(event.getData().getType()))
                            .toList();
                    assertEquals(1, published.size());
                    assertFalse(new String(published.getFirst().getData().getValue()).contains("4111-9999"));
                    assertTrue(published.getFirst().getMetadata().containsKey("$protectedData"));
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theRetainedInputAndItsReplacementAreCorrelatedWithTheHandledCommand(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new ProtectedCard("w", "4111-9999"))
                .expectThat(fc -> {
                    var events = fc.client().getTrackingClient(io.fluxzero.common.MessageType.EVENT)
                            .readFromIndex(0, 100);
                    var last = events.subList(events.size() - 2, events.size());
                    assertEquals(ProtectedCard.class.getName(), last.getFirst().getData().getType());
                    last.forEach(event -> {
                        assertEquals(ProtectedCard.class.getName(), event.getMetadata().get("$trigger"));
                        assertEquals("COMMAND", event.getMetadata().get("$triggerType"));
                    });
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStreamOfOneReplacementIsAccepted(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new StreamCard("w", "8888"))
                .expectOnlyEvents(new CardRegistered("w", "8888", 1), new StreamCard("w", "8888"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlersOfTheRetainedInputReceiveItsProtectedValue(boolean async) {
        Recorder recorder = new Recorder();
        fixture(async, Wallet.class, recorder)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new ProtectedCard("w", "4111-9999"))
                .expectEvents(new CardRegistered("w", "9999", 1))
                .expectThat(fc -> assertEquals(
                        List.of(new ProtectedCard("w", "4111-9999"), new CardRegistered("w", "9999", 1)),
                        recorder.events));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLegacyAggregateRejectsARetainedInput(boolean async) {
        fixture(async, new LegacyHandler())
                .whenCommand(new LegacyCommand("a"))
                .expectExceptionalResult(failure(async, "supported for @Model types only"))
                .expectNoEvents();
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    /** The asynchronous fixture reports a handler's technical failure as a TechnicalException. */
    private static ThrowingPredicate<Throwable> failure(boolean async, String message) {
        return e -> async ? e instanceof TechnicalException
                : e instanceof IllegalStateException && e.getMessage().contains(message);
    }

    private static List<Class<?>> storedTypes(Fluxzero fc, String id) {
        return fc.eventStore().getEvents(id).<Class<?>>map(event -> event.getPayloadClass()).toList();
    }

    private static Wallet reload(Fluxzero fc, String id) {
        ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(id));
        return Fluxzero.loadModel(id, Wallet.class).get();
    }

    record OpenWallet(String id) {}

    record RequestWallet(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        OpenWallet toEvent() { return new OpenWallet(id); }
    }

    record RegisterCard(String id, String cardNumber) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        CardRegistered toEvent(Wallet wallet, Message message) {
            return new CardRegistered(id, cardNumber.substring(cardNumber.length() - 4), wallet.cards().size() + 1);
        }
    }

    record ScanCard(String id, String cardNumber) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        RegisterCard toCommand() { return new RegisterCard(id, cardNumber); }
    }

    record StreamCard(String id, String lastFour) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        java.util.stream.Stream<CardRegistered> toEvent(Wallet wallet) {
            return java.util.stream.Stream.of(new CardRegistered(id, lastFour, wallet.cards().size() + 1));
        }
    }

    record ProtectedCard(String id, @io.fluxzero.sdk.publishing.dataprotection.ProtectData String cardNumber) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        CardRegistered toEvent(Wallet wallet) {
            return new CardRegistered(id, cardNumber.substring(cardNumber.length() - 4), wallet.cards().size() + 1);
        }
    }

    record TagWallet(String id, String tag, boolean alsoRegister) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        Object intercept(Graph<Wallet> wallet) {
            Graph<Wallet> tagged = wallet.update(w -> {
                List<String> cards = new java.util.ArrayList<>(w.cards());
                cards.add(alsoRegister ? tag + "-tag" : tag);
                return new Wallet(w.id(), List.copyOf(cards));
            });
            return alsoRegister ? List.of(tagged, new CardRegistered(id, tag, 2)) : tagged;
        }
    }

    record CardRegistered(String id, String lastFour, int position) {}

    record RequestClosure(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        WalletClosed toEvent() { return new WalletClosed(id); }
    }

    record WalletClosed(String id) {}

    record RenameWallet(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        WalletRenamed toEvent() { return new WalletRenamed(id); }
    }

    record WalletRenamed(String id) {}

    record MaybeRegister(String id, String mode) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        Object intercept() {
            return switch (mode) {
                case "suppress" -> null;
                case "both" -> List.of(new CardRegistered(id, "0000", 1), this);
                default -> this;
            };
        }
    }

    record RegisterTwice(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        List<CardRegistered> toEvents() {
            return List.of(new CardRegistered(id, "0001", 1), new CardRegistered(id, "0002", 2));
        }
    }

    record AddByModel(String id, String lastFour) {}

    @Model(searchable = false)
    record Wallet(@EntityId String id, List<String> cards) {
        @Apply static Wallet open(OpenWallet event) { return new Wallet(event.id(), List.of()); }

        @Apply Wallet apply(CardRegistered event) {
            List<String> updated = new java.util.ArrayList<>(cards);
            updated.add(event.lastFour());
            return new Wallet(id, List.copyOf(updated));
        }

        @Apply Wallet apply(WalletRenamed event) { return this; }

        @Apply Wallet apply(WalletClosed event) { return null; }

        @Apply Wallet apply(MaybeRegister event) { return new Wallet(id, List.of("kept")); }

        @InterceptApply(input = InterceptedInput.PUBLISH)
        CardRegistered intercept(AddByModel update) {
            return new CardRegistered(id, update.lastFour(), cards.size() + 1);
        }
    }

    record RegisterExplicitly(String walletId, String cardNumber) {}

    static class ExplicitHandler {
        @io.fluxzero.sdk.tracking.handling.HandleCommand
        String handle(RegisterExplicitly command) {
            Fluxzero.assertAndApply(new RegisterCard(command.walletId(), command.cardNumber()));
            return "registered";
        }
    }

    static class OpeningRecorder {
        final List<Object> events = new CopyOnWriteArrayList<>();

        @HandleEvent void handle(RequestWallet event) { events.add(event); }
        @HandleEvent void handle(OpenWallet event) { events.add(event); }
    }

    static class Recorder {
        final List<Object> events = new CopyOnWriteArrayList<>();

        @HandleEvent void handle(CardRegistered event) { events.add(event); }
        @HandleEvent void handle(RegisterCard event) { events.add(event); }
        @HandleEvent void handle(ScanCard event) { events.add(event); }
        @HandleEvent void handle(RegisterTwice event) { events.add(event); }
        @HandleEvent void handle(TagWallet event) { events.add(event); }
        @HandleEvent void handle(RequestClosure event) { events.add(event); }
        @HandleEvent void handle(WalletClosed event) { events.add(event); }
        @HandleEvent void handle(ProtectedCard event) { events.add(event); }
    }

    record LegacyCommand(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        LegacyEvent toEvent() { return new LegacyEvent(id); }
    }

    record LegacyEvent(String id) {}

    @Aggregate
    record LegacyAggregate(String id) {
        @Apply static LegacyAggregate create(LegacyEvent event) { return new LegacyAggregate(event.id()); }
    }

    static class LegacyHandler {
        @io.fluxzero.sdk.tracking.handling.HandleCommand
        void handle(LegacyCommand command) {
            Fluxzero.loadAggregate(command.id(), LegacyAggregate.class).apply(command);
        }
    }
}
