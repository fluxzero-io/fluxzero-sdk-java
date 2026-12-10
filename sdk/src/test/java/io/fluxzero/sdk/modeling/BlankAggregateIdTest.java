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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** An aggregate cannot be created under a blank ID, while blank {@link Id} values remain constructible. */
class BlankAggregateIdTest {

    @Test
    void creatingAnAggregateUnderABlankIdIsInvalidInput() {
        TestFixture.create().whenApplying(fz -> Fluxzero.loadAggregate(new LegacyId(" "))
                        .apply(new CreateLegacy(new LegacyId(" "))))
                .expectExceptionalResult(ValidationException.class).expectNoEvents()
                .expectThat(fz -> assertNull(Fluxzero.loadAggregate(new LegacyId(" ")).get()));
    }

    @Test
    void anAggregateUnderAnOrdinaryIdIsUnaffected() {
        TestFixture.create().whenApplying(fz -> Fluxzero.loadAggregate(new LegacyId("l"))
                        .apply(new CreateLegacy(new LegacyId("l"))).get())
                .expectResult(new Legacy(new LegacyId("l")));
    }

    @Test
    void idConstructorsStillAcceptBlankValuesSoStoredDataStaysReadable() {
        assertEquals(" ", new LegacyId(" ").getFunctionalId());
        assertEquals("", new LegacyId("").getFunctionalId());
    }

    static class LegacyId extends Id<Legacy> { LegacyId(String id) { super(id); } }
    @Aggregate(searchable = false) record Legacy(@EntityId LegacyId legacyId) {}
    record CreateLegacy(LegacyId legacyId) { @Apply Legacy apply() { return new Legacy(legacyId); } }
}
