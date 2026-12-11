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
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void unqualifiedParameterFollowsTheIdNamedPropertyInEveryHandlerKind(boolean async) {
        fixture(async).whenCommand(new CopyNote(A, B)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("intercept:A<B", "rule:A<B", "apply:A<B"), calls);
        fixture.getFluxzero().cache().clear();
        // The ID-named property stays the write target, live and after replay.
        assertEquals("B", Fluxzero.loadModel("a", Order.class).get().note());
        assertEquals("B", Fluxzero.loadModel("b", Order.class).get().note());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void parameterOrderDoesNotAffectTheSelection(boolean async) {
        fixture(async).whenCommand(new CopyNoteReversed(B, A)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("apply:B<A"), calls);
        assertEquals("A", Fluxzero.loadGraph("b", Order.class).get().note());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void fullyQualifiedParametersWorkAsBefore(boolean async) {
        fixture(async).whenCommand(new CopyQualified(A, B)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("apply:A<B"), calls);
        assertEquals("B", Fluxzero.loadGraph("a", Order.class).get().note());
    }

    @Test
    void twoUnqualifiedParametersAreRejected() {
        assertInvalid(new CopyTwoPlain(A, B), "At most one may rely on the default identity");
    }

    @Test
    void duplicateQualifiersAreRejected() {
        assertInvalid(new CopyDuplicate(A, B), "At most one may rely on the default identity");
    }

    @Test
    void unqualifiedParameterSharingItsPropertyWithAQualifiedOneIsRejected() {
        assertInvalid(new CopySame(A, B), "has no property 'orderId' of its own");
    }

    @Test
    void unqualifiedParameterWithoutAnIdNamedPropertyIsRejected() {
        assertInvalid(new CopyKey(A, "b"), "has no property 'orderId' of its own");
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

    record CopyNote(OrderId orderId, OrderId fromOrderId) {
        @AssertLegal void rule(Order order, @Association("fromOrderId") Order from) {
            calls.add("rule:" + order.note() + "<" + from.note());
        }
        @InterceptApply Object intercept(Order order, @Association("fromOrderId") Order from) {
            calls.add("intercept:" + order.note() + "<" + from.note());
            return this;
        }
        @Apply Order apply(Order order, @Association("fromOrderId") Order from) {
            calls.add("apply:" + order.note() + "<" + from.note());
            return new Order(orderId, from.note());
        }
    }
    record CopyNoteReversed(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(@Association("fromOrderId") Order from, Order order) {
            calls.add("apply:" + order.note() + "<" + from.note());
            return new Order(orderId, from.note());
        }
    }
    record CopyQualified(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(@Association("orderId") Order order, @Association("fromOrderId") Order from) {
            calls.add("apply:" + order.note() + "<" + from.note());
            return new Order(orderId, from.note());
        }
    }
    record CopyTwoPlain(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(Order order, Order from) { calls.add("apply"); return order; }
    }
    record CopyDuplicate(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(@Association("fromOrderId") Order order, @Association("fromOrderId") Order from) {
            calls.add("apply");
            return order;
        }
    }
    record CopySame(OrderId orderId, OrderId fromOrderId) {
        @Apply Order apply(Order order, @Association("orderId") Order from) { calls.add("apply"); return order; }
    }
    record CopyKey(OrderId key, String from) {
        @Apply Order apply(Order order, @Association("from") Order source) { calls.add("apply"); return order; }
    }
}
