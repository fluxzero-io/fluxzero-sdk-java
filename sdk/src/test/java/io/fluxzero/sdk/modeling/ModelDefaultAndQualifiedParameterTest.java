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
import io.fluxzero.sdk.tracking.handling.Association;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Among several parameters of one Model type, one may keep the default identity (the payload property named after
 * the Model's ID) while the others are qualified with {@code @Association}.
 */
class ModelDefaultAndQualifiedParameterTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    static final OrderId A = new OrderId("a"), B = new OrderId("b");
    TestFixture fixture;

    TestFixture fixture(boolean async) {
        fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new Create(A, "A"), new Create(B, "B"));
        calls.clear();
        return fixture;
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    @Test
    void duplicateQualifiersAreRejected() {
        assertInvalid(new CopyDuplicate(A, B), "At most one may rely on the default identity");
    }

    void assertInvalid(Object command, String message) {
        fixture(false);
        Throwable failure = assertThrows(Throwable.class, () -> fixture.getFluxzero().apply(
                fz -> Fluxzero.sendCommandAndWait(command)));
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) { messages.append(cause.getMessage()); }
        assertTrue(messages.toString().contains(message), messages::toString);
        assertEquals(List.of(), calls);
    }

    static class OrderId extends Id<Order> {
        OrderId(String id) { super(id); }
    }
    @Model(searchable = false)
    record Order(@EntityId OrderId orderId, String note) {}
    record Create(OrderId orderId, String note) { @Apply Order apply() { return new Order(orderId, note); } }

    record CopyDuplicate(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(@Association("fromOrderId") Order order, @Association("fromOrderId") Order from) {
            calls.add("apply");
            return order;
        }
    }
}
