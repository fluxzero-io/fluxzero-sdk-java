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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;

/**
 * A rebuilt Model has the value that it had when an {@code @Apply} received an ancestor, also if that ancestor was
 * selected through another Model of the update and has changed since.
 */
class AncestorSelectionReplayTest {

    @Test
    void membersDoNotReceiveWhatTheModelItselfMakesOfACollectionResult() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateFolder(new FolderId("folder"), new Line("line", null, "initial")),
                new CreateLabels(new FolderId("folder"), "line", "label"));

        assertRebuilt(fixture, "label", Label.class, Label::text, "label!");
        assertRebuilt(fixture, "folder", Folder.class, folder -> folder.lines().getFirst().text(), "label");
    }

    @Test
    void ancestorChangedThroughItsGraphIsRebuilt() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new RenameThroughGraph("order", "Carla"));

        assertRebuilt(fixture, "anna", Customer.class, Customer::name, "Carla");
    }

    @Test
    void modelIsRebuiltIfItsUpdateSelectedNoAncestor() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateReport("report", "anna"),
                new CheckBuyer("report", "anna"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "none");
    }

    private static <T> void assertRebuilt(
            TestFixture fixture, String modelId, Class<T> type, Function<T, String> value, String expected) {
        fixture.whenApplying(fc -> {
            String live = value.apply(Fluxzero.loadModel(modelId, type).get());
            fc.cache().clear();
            return List.of(live, value.apply(Fluxzero.loadModel(modelId, type).get()));
        }).expectResult(List.of(expected, expected));
    }

    private static String name(Customer customer) {
        return customer == null ? "none" : customer.name();
    }

    @Model(searchable = false)
    private record Customer(@EntityId String customerId, String name) {}

    @Model(searchable = false)
    private record Order(@EntityId String orderId, @Parent(Customer.class) String buyer) {}

    @Model(searchable = false)
    private record Report(@EntityId String reportId,
                          @Parent(value = Customer.class, pathInParent = "reports") String buyer, String text) {
        @Apply
        Report apply(RenameCustomer update, @Association("reports") Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(DropBuyer update, Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(DropBuyerByCode update, Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(RenameByCode update, @Association("reports") Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(CloseTicket update, Ticket ticket, @Nullable Customer customer) {
            return new Report(reportId, buyer, ticket.code());
        }

        @Apply
        Report apply(RenameOwner update, Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(ChangeTicket update, Ticket ticket) {
            return new Report(reportId, buyer, ticket.ticketId());
        }

        @Apply
        Report apply(LookUpBuyer update, Ticket ticket) {
            return new Report(reportId, buyer, ticket.code());
        }

        @Apply
        Report apply(ChangeBuyer update, @Nullable Customer customer) {
            return new Report(reportId, buyer, text + "," + AncestorSelectionReplayTest.name(customer));
        }

        @Apply
        Report apply(CreateBuyer update, @Association("customerId") Customer customer) {
            return new Report(reportId, buyer, customer.name());
        }

        @Apply
        Report apply(DeleteBuyer update, Graph<Customer> customer) {
            return new Report(reportId, buyer, customer.id() + "=" + AncestorSelectionReplayTest.name(customer.get()));
        }

        @Apply
        Report apply(SetNote update, Note note) {
            return new Report(reportId, buyer, text + "," + note.text());
        }
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    private record Note(@EntityId String noteId, String text) {}

    @Model(searchable = false)
    private record Sender(@EntityId String senderId, int balance, @Member List<Entry> entries) {}

    @Model(searchable = false)
    private record Receiver(@EntityId String receiverId, int balance, @Member List<Entry> entries) {}

    private record Entry(@EntityId String entryId, String text) {
        @Apply
        Entry apply(Transfer update, Sender sender, Receiver receiver) {
            return new Entry(entryId, sender.balance() + "/" + receiver.balance());
        }
    }

    @Model(searchable = false)
    private record Home(@EntityId String homeId, int points) {
        @Apply
        Home apply(Score update, Away away) {
            return new Home(homeId, points + away.points());
        }
    }

    @Model(searchable = false)
    private record Away(@EntityId String awayId, int points) {
        @Apply
        Away apply(Score update, Home home) {
            return new Away(awayId, points + home.points());
        }
    }

    @Model(searchable = false)
    private record Ticket(@EntityId String ticketId, @Alias String code, @Parent(Customer.class) String buyer) {}

    @Model(searchable = false)
    private record Label(@EntityId String labelId, String text) {
        @Apply
        Label apply(CreateLabels update) {
            return new Label(labelId, text + "!");
        }
    }

    @Model(searchable = false)
    private record Folder(@EntityId FolderId folderId, @Member List<Line> lines) {}

    private static class OrderId extends Id<Order> {
        OrderId(String id) {
            super(id);
        }
    }

    private static class FolderId extends Id<Folder> {
        FolderId(String id) {
            super(id);
        }
    }

    private record Line(@EntityId String lineId, OrderId orderId, String text) {
        @Apply
        Line apply(TouchFolder update, @Nullable Customer customer) {
            return new Line(lineId, orderId, name(customer));
        }

        @Apply
        Line apply(CreateLabels update, Label label) {
            return new Line(lineId, orderId, label.text());
        }

        @Apply
        Line apply(DescribeLine update, @Association("customerId") Customer customer) {
            return new Line(lineId, orderId, customer.name());
        }
    }

    private record CreateCustomer(String customerId, String name) {
        @Apply
        Customer apply() {
            return new Customer(customerId, name);
        }
    }

    private record SetOrder(String orderId, String buyer) {
        @Apply
        Order apply(@Nullable Order order) {
            return new Order(orderId, buyer);
        }
    }

    private record CreateReport(String reportId, String buyer) {
        @Apply
        Report apply() {
            return new Report(reportId, buyer, "initial");
        }
    }

    private record CreateFolder(FolderId folderId, Line line) {
        @Apply
        Folder apply() {
            return new Folder(folderId, List.of(line));
        }
    }

    private record Score(String homeId, String awayId) {
        @Apply
        Home apply(Home home) {
            return new Home(homeId, home.points() + 1);
        }

        @Apply
        Away apply(Away away) {
            return new Away(awayId, away.points() + 1);
        }
    }

    private record RenameCustomer(String reportId, String customerId, String name) {
        @Apply
        Customer apply(Customer customer) {
            return new Customer(customerId, name);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record DropBuyer(String reportId, String orderId) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Customer apply(Customer customer) {
            return null;
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record DropBuyerByCode(String reportId, String orderId, String code) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Customer apply(Customer customer) {
            return null;
        }

        @Apply
        Report apply(Report report, @Association("code") Ticket ticket) {
            return new Report(reportId, report.buyer(), ticket.ticketId());
        }
    }

    private record RenameByCode(String reportId, String code) {
        public String customerId() {
            return code.substring(1);
        }

        @Apply
        Customer apply(Customer customer) {
            return new Customer(customerId(), "renamed");
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record CloseTicket(String reportId, String ticketId, String from, String to) {
        @AssertLegal
        void check(@Association("from") Customer from, @Association("to") Customer to) {
        }

        @Apply
        Ticket apply(Ticket ticket) {
            return null;
        }

        @Apply
        Report apply(Report report) {
            return new Report(reportId, report.buyer(), "closed");
        }
    }

    private record CheckBuyer(String reportId, String customerId) {
        @AssertLegal
        void check(Customer customer) {
        }

        @Apply
        Report apply(Report report, @Nullable @Association("reports") Customer buyer) {
            return new Report(reportId, report.buyer(), name(buyer));
        }
    }

    private record RenameOwner(String reportId, String name) {
        @Apply
        Customer apply(@Association("reports") Customer customer) {
            return new Customer(customer.customerId(), name);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record CreateLabels(FolderId folderId, String lineId, String labelId) {
        @Apply
        List<Label> apply() {
            return List.of(new Label(labelId, labelId));
        }
    }

    private record ChangeTicket(String reportId, String ticketId, String orderId) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Ticket apply(Ticket ticket, Customer customer) {
            return new Ticket(ticketId, customer.name(), null);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record LookUpBuyer(String reportId, String ticketId, String customer) {
        @Apply
        Ticket apply(Ticket ticket) {
            return new Ticket(ticketId, Fluxzero.loadModel(customer, Customer.class).get().name(), null);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record DescribeLine(FolderId folderId, String lineId, String customerId, String name) {
        @Apply
        Customer apply(Customer customer) {
            return new Customer(customerId, name);
        }
    }

    /** Changes the Customer before the Report applies the update itself. */
    private record ChangeBuyer(String reportId, String orderId, String name) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Customer apply(Customer customer) {
            return name == null ? null : new Customer(customer.customerId(), name);
        }

        @Apply
        Report apply(Report report, Customer customer) {
            return new Report(reportId, report.buyer(), report.text() + "," + customer.name());
        }
    }

    private record Transfer(String senderId, String receiverId, String entryId, int amount) {
        @Apply
        Sender apply(Sender sender) {
            return new Sender(senderId, sender.balance() - amount, sender.entries());
        }

        @Apply
        Receiver apply(Receiver receiver) {
            return new Receiver(receiverId, receiver.balance() + amount, receiver.entries());
        }
    }

    private record DeleteBuyer(String reportId, String orderId) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Customer apply(Customer customer) {
            return null;
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record SetNote(String reportId, String noteId, String text) {
        @Apply
        Note apply() {
            return new Note(noteId, text);
        }

        @Apply
        Note apply(Note note) {
            return new Note(noteId, note.text() + "+" + text);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record CreateBuyer(String reportId, String customerId, String name) {
        @Apply
        Customer apply() {
            return new Customer(customerId, name);
        }

        @Apply
        Report apply(Report report) {
            return report;
        }
    }

    private record RenameThroughGraph(String orderId, String name) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Graph<Customer> apply(Graph<Customer> customer) {
            return customer.update(value -> new Customer(value.customerId(), name));
        }
    }

    private record TouchFolder(FolderId folderId, String lineId, String reportId, String checkedOrder) {
        @AssertLegal
        void check(@Association("checkedOrder") Order order) {
        }

        @Apply
        Report apply(Report report, @Nullable Customer customer) {
            return new Report(reportId, report.buyer(), name(customer));
        }
    }
}
