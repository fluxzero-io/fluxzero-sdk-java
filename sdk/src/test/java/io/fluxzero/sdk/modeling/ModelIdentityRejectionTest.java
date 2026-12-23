/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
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

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writing a Model under a blank ID, or under an ID that another Model type already uses, is refused with a functional
 * error. Blank {@link Id} values that are only stored as references stay valid and readable.
 */
class ModelIdentityRejectionTest {

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingAModelUnderABlankIdIsInvalidInput(boolean async) {
        fixture(async).whenCommand(new CreateOrder(new OrderId(" "), null))
                .expectExceptionalResult(ModelErrors.blankId()).expectNoEvents();
        fixture(async).whenCommand(new CreateOrder(new OrderId(""), null))
                .expectExceptionalResult(ValidationException.class).expectNoEvents();
    }

    @Test
    void aBlankPlainIdIsInvalidInput() {
        // Only without serialization: a blank String property is read back as null from a serialized message.
        fixture(false).whenCommand(new CreateNote(" ")).expectExceptionalResult(ModelErrors.blankId())
                .expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anEmptyIdReferenceIsStoredAndReplayed(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("o"), new OrderId("")))
                .whenCommand(new TouchOrder(new OrderId("o"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new OrderId("o")).get())
                .expectResult(new Order(new OrderId("o"), new OrderId(""), 1));
    }

    @Test
    void idConstructorsStillAcceptBlankValuesSoStoredDataStaysReadable() {
        assertEquals(" ", new OrderId(" ").getFunctionalId());
        assertEquals("", new OrderId("").getFunctionalId());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingALegacyAggregateUnderABlankIdIsInvalidInput(boolean async) {
        fixture(async).whenApplying(fz -> Fluxzero.loadAggregate(new LegacyId(" "))
                        .apply(new CreateLegacy(new LegacyId(" "))))
                .expectExceptionalResult(ModelErrors.blankId()).expectNoEvents()
                .expectThat(fz -> assertNull(Fluxzero.loadAggregate(new LegacyId(" ")).get()));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aLegacyAggregateUnderAnOrdinaryIdIsUnaffected(boolean async) {
        fixture(async).whenApplying(fz -> Fluxzero.loadAggregate(new LegacyId("l"))
                        .apply(new CreateLegacy(new LegacyId("l"))).get())
                .expectResult(new Legacy(new LegacyId("l")));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingUnderAnIdOfAnotherModelTypeIsRefusedWithAWarmCache(boolean async) {
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateShipment(new ShipmentId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingUnderAnIdOfAnotherModelTypeIsRefusedAfterAColdStart(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null));
        fixture.getFluxzero().cache().clear();
        fixture.whenCommand(new CreateShipment(new ShipmentId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        // The stored Model is untouched and the refusal repeats.
        fixture.whenCommand(new CreateShipment(new ShipmentId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order"));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new OrderId("x1")).get())
                .expectResult(new Order(new OrderId("x1"), null, 0));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingADocumentModelUnderAnIdOfAnEventSourcedModelIsRefused(boolean async) {
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateLedger(new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingADocumentModelUnderAnIdOfAnotherModelTypeIsRefusedAfterAColdStart(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null));
        fixture.getFluxzero().cache().clear();
        fixture.whenCommand(new CreateLedger(new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        // The stored Model is untouched and the refusal repeats.
        fixture.whenCommand(new CreateLedger(new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order"));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new OrderId("x1")).get())
                .expectResult(new Order(new OrderId("x1"), null, 0));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingADocumentModelUnderAnIdOfAnotherDocumentModelIsRefused(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateLedger(new LedgerId("x1")))
                .whenCommand(new CreateBook(new BookId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Ledger")).expectNoEvents();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LedgerId("x1")).get())
                .expectResult(new Ledger(new LedgerId("x1"), 0));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creatingAnEventSourcedModelUnderAnIdOfADocumentModelIsRefused(boolean async) {
        fixture(async).givenCommands(new CreateLedger(new LedgerId("x1")))
                .whenCommand(new CreateShipment(new ShipmentId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Ledger")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void updatingADocumentModelUnderAnIdOfAnotherModelTypeIsRefused(boolean async) {
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new TouchLedger(new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture(async).givenCommands(new CreateLedger(new LedgerId("x1")))
                .whenCommand(new TouchBook(new BookId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Ledger")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDeletedModelKeepsItsIdFromOtherModelTypes(boolean async) {
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null), new RemoveOrder(new OrderId("x1")))
                .whenCommand(new CreateLedger(new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null), new RemoveOrder(new OrderId("x1")))
                .whenCommand(new CreateShipment(new ShipmentId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture(async).givenCommands(new CreateLedger(new LedgerId("x1")), new RemoveLedger(new LedgerId("x1")))
                .whenCommand(new CreateBook(new BookId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Ledger")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAliasOfAnotherModelDoesNotOccupyTheId(boolean async) {
        fixture(async).givenCommands(new CreateTagged(new TaggedId("t1"), "k"))
                .whenCommand(new TouchLedger(new LedgerId("k"))).expectExceptionalResult(ModelErrors.notFound());
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateTagged(new TaggedId("t1"), "k"))
                .whenCommand(new CreateLedger(new LedgerId("k"))).expectSuccessfulResult().expectNoErrors();
        fixture.whenCommand(new TouchLedger(new LedgerId("k"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LedgerId("k")).get())
                .expectResult(new Ledger(new LedgerId("k"), 1));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new TaggedId("t1")).get())
                .expectResult(new Tagged(new TaggedId("t1"), "k"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRejectionUnderAnAliasOfAnotherModelIsDecidedOnce(boolean async) {
        RefuseLedger.calls.set(0);
        fixture(async).givenCommands(new CreateTagged(new TaggedId("t1"), "k"))
                .whenCommand(new RefuseLedger(new LedgerId("k")))
                .expectExceptionalResult(RefuseLedger.REFUSED).expectNoEvents()
                .expectThat(fz -> assertEquals(1, RefuseLedger.calls.get()));
        // An absent ID is decided once as well.
        RefuseLedger.calls.set(0);
        fixture(async).whenCommand(new RefuseLedger(new LedgerId("free")))
                .expectExceptionalResult(RefuseLedger.REFUSED).expectNoEvents()
                .expectThat(fz -> assertEquals(1, RefuseLedger.calls.get()));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anEventSourcedModelUnderAnAliasOfAnotherModelIsUnaffected(boolean async) {
        fixture(async).givenCommands(new CreateTagged(new TaggedId("t1"), "k"))
                .whenCommand(new CreateShipment(new ShipmentId("k"))).expectSuccessfulResult().expectNoErrors();
    }

    @Test
    void aCreationInTheBatchThatGaveAnotherModelTheAliasIsUnaffected() {
        // Inside a message batch the creation reads its target from the store, where the ID resolves through the
        // alias that an earlier message of the batch gave to a Model of another type.
        try (Fluxzero app = application(LocalClient.newInstance(), Map.of())) {
            app.apply(fz -> {
                var messages = Stream.of("first", "second").map(value -> {
                    var message = new DeserializingMessage(new Message(value), MessageType.COMMAND, fz.serializer());
                    message.getSerializedObject().setSegment(17);
                    return message;
                }).toList();
                DeserializingMessage.forEachInBatch(messages, message -> {
                    if (DeserializingMessage.getMessageBatchIndex() == 0) {
                        fz.executeModelCommit(Message.asMessage(new CreateTagged(new TaggedId("t1"), "k"))).join();
                    } else {
                        fz.executeModelCommit(Message.asMessage(new CreateShipment(new ShipmentId("k")))).join();
                    }
                });
                return null;
            });
            assertEquals(new Shipment(new ShipmentId("k")),
                         app.apply(fz -> Fluxzero.loadModel(new ShipmentId("k")).get()));
            assertEquals(new Tagged(new TaggedId("t1"), "k"),
                         app.apply(fz -> Fluxzero.loadModel(new TaggedId("t1")).get()));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aCommandWithSeveralTargetsIsRefusedAsAWhole(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateLedgerAndBook(new LedgerId("x1"), new BookId("b1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new BookId("b1")).get()).expectNoResult();
        fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateShipmentAndLedger(new ShipmentId("s1"), new LedgerId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new ShipmentId("s1")).get()).expectNoResult();
        // The same commands succeed when no target collides.
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateLedgerAndBook(new LedgerId("x2"), new BookId("b1")))
                .expectSuccessfulResult().expectNoErrors();
        fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateShipmentAndLedger(new ShipmentId("s1"), new LedgerId("x2")))
                .expectSuccessfulResult().expectNoErrors();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new ShipmentId("s1")).get())
                .expectResult(new Shipment(new ShipmentId("s1")));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LedgerId("x2")).get())
                .expectResult(new Ledger(new LedgerId("x2"), 0));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aStoredTypeThatIsUnknownHereIsNamedByItsStoredName(boolean tracked) {
        var client = LocalClient.newInstance();
        // Another application stores its Models under a name prefix, so this one cannot resolve the stored type.
        try (Fluxzero other = application(client, Map.of(ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, "other-"))) {
            other.apply(fz -> fz.executeModelCommit(Message.asMessage(new CreateOrder(new OrderId("x1"), null))).join());
            if (tracked) {
                TestFixture.createAsync(DefaultFluxzero.builder(), client)
                        .whenCommand(new CreateLedger(new LedgerId("x1")))
                        .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "other-Order")).expectNoEvents();
            } else {
                try (Fluxzero local = application(client, Map.of())) {
                    var failure = assertThrows(CompletionException.class, () -> local.apply(fz -> fz.executeModelCommit(
                            Message.asMessage(new CreateLedger(new LedgerId("x1")))).join()));
                    assertEquals(ModelErrors.idUsedByOtherModel("x1", "other-Order").getMessage(),
                                 assertInstanceOf(IllegalCommandException.class, failure.getCause()).getMessage());
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aPolymorphicDocumentModelUnderAnIdOfAnotherModelTypeIsRefused(boolean async) {
        // Both the concrete type and its declared supertype are unrelated to the stored Order.
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new OpenSavings(new AccountId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new Deposit(new AccountId("x1")))
                .expectExceptionalResult(ModelErrors.idUsedByOtherModel("x1", "Order")).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDocumentModelUnderItsOwnIdIsUnaffected(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new CreateOrder(new OrderId("x1"), null), new CreateLedger(new LedgerId("x2")))
                .whenCommand(new TouchLedger(new LedgerId("x2"))).expectSuccessfulResult().expectNoErrors();
        fixture.getFluxzero().cache().clear();
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LedgerId("x2")).get())
                .expectResult(new Ledger(new LedgerId("x2"), 1));
        fixture.whenCommand(new TouchLedger(new LedgerId("x3"))).expectExceptionalResult(ModelErrors.notFound());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aPrefixKeepsEqualFunctionalIdsApart(boolean async) {
        fixture(async).givenCommands(new CreateOrder(new OrderId("x1"), null))
                .whenCommand(new CreateParcel(new ParcelId("x1"))).expectSuccessfulResult().expectNoErrors();
    }

    @Test
    void messagesNameTheStoredModel() {
        assertEquals("ID 'x1' is already used by an order.", ModelErrors.idUsedByOtherModel("x1", "Order").getMessage());
        assertEquals("ID 'x1' is already used by a plain order.",
                     ModelErrors.idUsedByOtherModel("x1", "PlainOrder").getMessage());
        assertEquals("ID 'x1' is already in use.", ModelErrors.idUsedByOtherModel("x1", null).getMessage());
        assertThrows(ValidationException.class, () -> { throw ModelErrors.blankId(); });
    }

    private static Fluxzero application(LocalClient client, Map<String, String> properties) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(properties)).build(client);
    }

    @ParameterizedTest @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aLoadUnderThePrimaryIdOfAnotherModelTypeNamesItsOwner(boolean async, boolean cold) {
        TestFixture fixture = fixture(async).givenCommands(
                new CreateTagged(new TaggedId("t1"), "k"), new CreateShipment(new ShipmentId("k")),
                new CreateLedger(new LedgerId("d")));
        // The primary ID shadows the equal alias of the Tagged.
        expectLoadFailure(fixture, cold, "k", Tagged.class,
                "ID 'k' is the primary ID of Model type Shipment and cannot be loaded as Tagged. A primary ID takes "
                + "precedence over an equal alias: load the Tagged by its own ID, or keep the primary IDs and "
                + "aliases in disjoint namespaces, for example with an ID prefix.");
        expectLoadFailure(fixture, cold, "k", Order.class,
                "ID 'k' is the primary ID of Model type Shipment and cannot be loaded as Order.");
        expectLoadFailure(fixture, cold, "d", Order.class,
                "ID 'd' is the primary ID of Model type Ledger and cannot be loaded as Order.");
        // Both owners and the shadowed Model stay loadable by their own IDs.
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenApplying(fz -> Fluxzero.loadModel(new ShipmentId("k")).get())
                .expectResult(new Shipment(new ShipmentId("k")));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new TaggedId("t1")).get())
                .expectResult(new Tagged(new TaggedId("t1"), "k"));
        fixture.whenApplying(fz -> Fluxzero.loadModel(new LedgerId("d")).get())
                .expectResult(new Ledger(new LedgerId("d"), 0));
    }

    private static void expectLoadFailure(TestFixture fixture, boolean cold, String id, Class<?> type, String message) {
        if (cold) { fixture.getFluxzero().cache().clear(); }
        fixture.whenApplying(fz -> {
            try {
                return "loaded " + Fluxzero.loadModel(id, type).get();
            } catch (EventSourcingException failure) {
                return failure.getMessage();
            }
        }).expectResult(message);
    }

    static TestFixture fixture(boolean async) { return async ? TestFixture.createAsync() : TestFixture.create(); }

    static class OrderId extends Id<Order> { OrderId(String id) { super(id); } }
    static class ShipmentId extends Id<Shipment> { ShipmentId(String id) { super(id); } }
    static class ParcelId extends Id<Parcel> { ParcelId(String id) { super(id, "parcel-"); } }
    static class LegacyId extends Id<Legacy> { LegacyId(String id) { super(id); } }
    @Model(searchable = false) record Order(@EntityId OrderId orderId, OrderId replaces, int touches) {}
    @Model(searchable = false) record Shipment(@EntityId ShipmentId shipmentId) {}
    static class LedgerId extends Id<Ledger> { LedgerId(String id) { super(id); } }
    static class BookId extends Id<Book> { BookId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record Ledger(@EntityId LedgerId ledgerId, int touches) {}
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT) record Book(@EntityId BookId bookId) {}
    @Model(searchable = false) record Parcel(@EntityId ParcelId parcelId) {}
    @Model(searchable = false) record Note(@EntityId String noteId) {}
    @SuppressWarnings("removal")
    @Aggregate(searchable = false) record Legacy(@EntityId LegacyId legacyId) {}
    record CreateOrder(OrderId orderId, OrderId replaces) {
        @Apply Order apply() { return new Order(orderId, replaces, 0); }
    }
    record TouchOrder(OrderId orderId) {
        @Apply Order apply(Order order) { return new Order(orderId, order.replaces(), order.touches() + 1); }
    }
    record CreateShipment(ShipmentId shipmentId) { @Apply Shipment apply() { return new Shipment(shipmentId); } }
    record CreateParcel(ParcelId parcelId) { @Apply Parcel apply() { return new Parcel(parcelId); } }
    record CreateLedger(LedgerId ledgerId) { @Apply Ledger apply() { return new Ledger(ledgerId, 0); } }
    record TouchLedger(LedgerId ledgerId) {
        @Apply Ledger apply(Ledger ledger) { return new Ledger(ledgerId, ledger.touches() + 1); }
    }
    record RefuseLedger(LedgerId ledgerId) {
        static final AtomicInteger calls = new AtomicInteger();
        static final IllegalCommandException REFUSED = new IllegalCommandException("refused");

        @Apply Ledger apply(@Nullable Ledger ledger) {
            calls.incrementAndGet();
            throw REFUSED;
        }
    }
    record CreateBook(BookId bookId) { @Apply Book apply() { return new Book(bookId); } }
    record TouchBook(BookId bookId) { @Apply Book apply(Book book) { return book; } }
    record RemoveOrder(OrderId orderId) { @Apply Order apply(Order order) { return null; } }
    record RemoveLedger(LedgerId ledgerId) { @Apply Ledger apply(Ledger ledger) { return null; } }
    static class TaggedId extends Id<Tagged> { TaggedId(String id) { super(id); } }
    @Model(searchable = false) record Tagged(@EntityId TaggedId taggedId, @Alias String tag) {}
    record CreateTagged(TaggedId taggedId, String tag) { @Apply Tagged apply() { return new Tagged(taggedId, tag); } }
    record CreateLedgerAndBook(LedgerId ledgerId, BookId bookId) {
        @Apply Ledger ledger() { return new Ledger(ledgerId, 0); }
        @Apply Book book() { return new Book(bookId); }
    }
    record CreateShipmentAndLedger(ShipmentId shipmentId, LedgerId ledgerId) {
        @Apply Shipment shipment() { return new Shipment(shipmentId); }
        @Apply Ledger ledger() { return new Ledger(ledgerId, 0); }
    }
    static class AccountId extends Id<Account> { AccountId(String id) { super(id); } }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    interface Account { @EntityId AccountId accountId(); int deposits(); }
    @Model(searchable = false, persistence = ModelPersistence.DOCUMENT)
    record Savings(@EntityId AccountId accountId, int deposits) implements Account {}
    record OpenSavings(AccountId accountId) { @Apply Savings apply() { return new Savings(accountId, 0); } }
    record Deposit(AccountId accountId) {
        @Apply Account apply(Account account) { return new Savings(accountId, account.deposits() + 1); }
    }
    record CreateNote(String noteId) { @Apply Note apply() { return new Note(noteId); } }
    record CreateLegacy(LegacyId legacyId) { @Apply Legacy apply() { return new Legacy(legacyId); } }
}
