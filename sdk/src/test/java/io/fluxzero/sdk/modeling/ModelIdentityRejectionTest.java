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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Writing a Model under a blank ID is refused with a functional error. Blank {@link Id} values that are only stored as references stay valid and readable.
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

    static TestFixture fixture(boolean async) { return async ? TestFixture.createAsync() : TestFixture.create(); }

    static class OrderId extends Id<Order> { OrderId(String id) { super(id); } }
    static class LegacyId extends Id<Legacy> { LegacyId(String id) { super(id); } }
    @Model(searchable = false) record Order(@EntityId OrderId orderId, OrderId replaces, int touches) {}
    @Model(searchable = false) record Note(@EntityId String noteId) {}
    @SuppressWarnings("removal")
    @Aggregate(searchable = false) record Legacy(@EntityId LegacyId legacyId) {}
    record CreateOrder(OrderId orderId, OrderId replaces) {
        @Apply Order apply() { return new Order(orderId, replaces, 0); }
    }
    record TouchOrder(OrderId orderId) {
        @Apply Order apply(Order order) { return new Order(orderId, order.replaces(), order.touches() + 1); }
    }
    record CreateNote(String noteId) { @Apply Note apply() { return new Note(noteId); } }
    record CreateLegacy(LegacyId legacyId) { @Apply Legacy apply() { return new Legacy(legacyId); } }
}
