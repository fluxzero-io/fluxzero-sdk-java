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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.DefaultTracking;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Stateful;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Commands that add, change or remove a {@link Member} of a {@link Model} are handled automatically in the same way
 * by the synchronous and the asynchronous fixture, whether or not the owner is registered as a handler.
 */
class ModelMemberCommandTest {

    private static TestFixture fixture(boolean async, boolean registered, Class<?> owner) {
        Object[] handlers = registered ? new Object[]{owner} : new Object[0];
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void applyDeclaredOnTheCommandAddsChangesAndRemovesAMember(boolean async, boolean registered) {
        TabId tab = new TabId("tab");
        fixture(async, registered, Tab.class)
                .givenCommands(new OpenTab(tab))
                .whenCommand(new AddTabLine(tab, "line", 5))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new AddTabLine(tab, "line", 5))
                .expectThat(fc -> assertEquals(List.of(new TabLine("line", 5)), lines(tab)))
                .andThen()
                .whenCommand(new ChangeTabLine(tab, "line", 9))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new ChangeTabLine(tab, "line", 9))
                .expectThat(fc -> assertEquals(List.of(new TabLine("line", 9)), lines(tab)))
                .andThen()
                .whenCommand(new RemoveTabLine(tab, "line"))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new RemoveTabLine(tab, "line"))
                .expectThat(fc -> assertEquals(List.of(), lines(tab)));
    }

    /**
     * The command itself declares nothing here, so asynchronous handling needs the owner registered, as it does for
     * a command that only a method of the Model names.
     */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,true"})
    void applyDeclaredOnTheMemberChangesAndRemovesIt(boolean async, boolean registered) {
        BillId bill = new BillId("bill");
        fixture(async, registered, Bill.class)
                .givenCommands(new OpenBill(bill), new AddBillLine(bill, "line", 5))
                .whenCommand(new ChangeBillLine(bill, "line", 9))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new ChangeBillLine(bill, "line", 9))
                .expectThat(fc -> assertEquals(List.of(new BillLine("line", 9)),
                                               Fluxzero.loadModel(bill).get().lines()))
                .andThen()
                .whenCommand(new RemoveBillLine(bill, "line"))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new RemoveBillLine(bill, "line"))
                .expectThat(fc -> assertEquals(List.of(), Fluxzero.loadModel(bill).get().lines()));
    }

    /** An untyped owner ID does not name the owner, so the registered Model is the owner in both fixtures. */
    @ParameterizedTest
    @CsvSource({"false", "true"})
    void applyDeclaredOnTheCommandFindsARegisteredOwnerByUntypedId(boolean async) {
        fixture(async, true, Cart.class)
                .givenCommands(new OpenCart("cart"))
                .whenCommand(new AddCartLine("cart", "line", 5))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new AddCartLine("cart", "line", 5))
                .expectThat(fc -> assertEquals(List.of(new CartLine("line", 5)),
                                               Fluxzero.loadModel("cart", Cart.class).get().lines()))
                .andThen()
                .whenCommand(new ChangeCartLine("cart", "line", 9))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(new CartLine("line", 9)),
                                               Fluxzero.loadModel("cart", Cart.class).get().lines()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEmptyExplicitOwnerReservesMemberCommandsUntilCancellation(boolean tracked) {
        try (Fluxzero app = DefaultFluxzero.builder()
                .disableKeepalive().disableShutdownHook()
                .build(LocalClient.newInstance())) {
            app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
            app.execute(fc -> {
                TabId tab = new TabId("owned-tab");
                Fluxzero.assertAndApply(new OpenTab(tab));
                Registration owner = tracked
                        ? ((DefaultTracking) fc.tracking(MessageType.COMMAND))
                                .observeConsumers(fc, List.of(LineOwner.class),
                                        (configuration, handlers) -> Registration.noOp())
                        : fc.commandGateway().registerHandler(LineOwner.class,
                                HandlerFilter.ALWAYS_HANDLE);
                try {
                    fc.commandGateway().sendAndForget(Guarantee.STORED,
                            new AddTabLine(tab, "reserved", 5)).join();
                    assertEquals(List.of(), lines(tab), "Registration reserves the command even without an instance");
                    assertEquals(1, fc.client().getTrackingClient(MessageType.COMMAND)
                            .readFromIndex(0, 100).size(), "An unhandled owned command remains externally visible");
                } finally {
                    owner.cancel();
                }
                fc.commandGateway().sendAndForget(Guarantee.STORED,
                        new AddTabLine(tab, "released", 9)).join();
                assertEquals(List.of(new TabLine("released", 9)), lines(tab));
                assertEquals(1, fc.client().getTrackingClient(MessageType.COMMAND)
                        .readFromIndex(0, 100).size(), "Automatic member handling resumes after cancellation");
            });
        }
    }

    @Stateful
    record LineOwner(@EntityId @Association TabId tabId) {
        @HandleCommand void handle(AddTabLine command) {}
    }

    private static List<TabLine> lines(TabId tab) {
        return Fluxzero.loadModel(tab).get().lines();
    }

    static class TabId extends Id<Tab> {
        TabId(String id) { super(id); }
    }

    @Model(searchable = false)
    record Tab(@EntityId TabId tabId, @Member List<TabLine> lines) {}

    record TabLine(@EntityId String lineId, int amount) {}

    record OpenTab(TabId tabId) {
        @Apply Tab apply() { return new Tab(tabId, List.of()); }
    }

    record AddTabLine(TabId tabId, String lineId, int amount) {
        @Apply TabLine apply() { return new TabLine(lineId, amount); }
    }

    record ChangeTabLine(TabId tabId, String lineId, int amount) {
        @Apply TabLine apply(TabLine line) { return new TabLine(lineId, amount); }
    }

    record RemoveTabLine(TabId tabId, String lineId) {
        @Apply TabLine apply(TabLine line) { return null; }
    }

    @Model(searchable = false)
    record Cart(@EntityId String cartId, @Member List<CartLine> lines) {}

    record CartLine(@EntityId String lineId, int amount) {}

    record OpenCart(String cartId) {
        @Apply Cart apply() { return new Cart(cartId, List.of()); }
    }

    record AddCartLine(String cartId, String lineId, int amount) {
        @Apply CartLine apply() { return new CartLine(lineId, amount); }
    }

    record ChangeCartLine(String cartId, String lineId, int amount) {
        @Apply CartLine apply(CartLine line) { return new CartLine(lineId, amount); }
    }

    static class BillId extends Id<Bill> {
        BillId(String id) { super(id); }
    }

    @Model(searchable = false)
    record Bill(@EntityId BillId billId, @Member List<BillLine> lines) {}

    record BillLine(@EntityId String lineId, int amount) {
        @Apply BillLine apply(ChangeBillLine command) { return new BillLine(lineId, command.amount()); }
        @Apply BillLine apply(RemoveBillLine command) { return null; }
    }

    record OpenBill(BillId billId) {
        @Apply Bill apply() { return new Bill(billId, List.of()); }
    }

    record AddBillLine(BillId billId, String lineId, int amount) {
        @Apply BillLine apply() { return new BillLine(lineId, amount); }
    }

    record ChangeBillLine(BillId billId, String lineId, int amount) {}

    record RemoveBillLine(BillId billId, String lineId) {}
}
