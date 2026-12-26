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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelGraphResult;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.repository.ModelReadException;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** An ancestor selected through another Model of the update must be selected again when a Model is rebuilt. */
class AncestorSelectionReplayTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachEventSelectsTheAncestorOfItsOwnMoment(boolean async) {
        TestFixture fixture = (async ? TestFixture.createAsync() : TestFixture.create()).givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateCustomer("bea", "Bea"), new SetOrder("order", "anna"),
                new CreateReport("report", null),
                new CheckOrder("report", "order"), new SetOrder("order", "bea"), new CheckOrder("report", "order"),
                new SetOrder("order", null), new CheckOrder("report", "order"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "initial,Anna,Bea,none");
    }

    @Test
    void ancestorIsRetainedOnlyIfReplayCannotFindIt() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new CreateReport("own", "anna"),
                new CheckOrder("own", null), new CheckOrder("own", "order"),
                new CreateReport("report", null), new CheckOrder("report", "order"));

        assertEquals(List.of("null", "null", "null"), retained(fixture, "own"));
        assertEquals(List.of("null", "{\"$alias:ancestor:Customer::Report\":\"anna\"}"), retained(fixture, "report"));
        assertRebuilt(fixture, "own", Report.class, Report::text, "initial,Anna,Anna");
    }

    @Test
    void ancestorNamedByTheUpdateIsNotRetained() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateReceipt("receipt", "order"), new RenameBuyer("order", "Carla"));

        assertEquals(List.of("null"), retained(fixture, "receipt"));
        assertEquals(List.of("null", "null"), retained(fixture, "anna"));
        assertRebuilt(fixture, "receipt", Receipt.class, Receipt::text, "Anna");
    }

    @Test
    void updatedModelsOfOneTypeShareTheRetainedAncestor() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateReport("first", null), new CreateReport("second", null),
                new CheckReports(List.of("first", "second"), "order"));

        assertEquals("{\"$alias:ancestor:Customer::Report\":\"anna\"}", retained(fixture, "first").getLast());
        assertRebuilt(fixture, "first", Report.class, Report::text, "Anna");
        assertRebuilt(fixture, "second", Report.class, Report::text, "Anna");
    }

    @Test
    void modelAppliesReceiveWhatThePayloadMadeOfTheAncestor() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateFolder(new FolderId("folder"), new Line("line", new OrderId("order"), "initial")),
                new CreateReport("own", "anna"), new CreateReport("report", null),
                new ChangeBuyer("own", "order", "Bea"), new ChangeBuyer("report", "order", "Carla"),
                new ChangeBuyer("report", "order", "Dora"),
                new DescribeLine(new FolderId("folder"), "line", "anna", "Eve"));

        assertRebuilt(fixture, "own", Report.class, Report::text, "initial,Anna,Bea");
        assertRebuilt(fixture, "report", Report.class, Report::text, "initial,Bea,Carla,Carla,Dora");
        assertRebuilt(fixture, "folder", Folder.class, folder -> folder.lines().getFirst().text(), "Eve");
        assertRebuilt(fixture.givenCommands(new ChangeBuyer("report", "order", null)), "report", Report.class,
                      Report::text, "initial,Bea,Carla,Carla,Dora,Eve,none");
    }

    @Test
    void modelAppliesReceiveAModelCreatedByThePayload() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateReport("report", null), new CreateBuyer("report", "bea", "Bea"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "Bea");
    }

    @Test
    void graphOfAnAncestorThatThePayloadDeletesIsReceived() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new CreateReport("report", null),
                new DeleteBuyer("report", "order"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "anna=none");
    }

    @Test
    void modelAppliesReceiveADocumentChangedByThePayload() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateReport("report", null), new SetNote("report", "note", "first"),
                new SetNote("report", "note", "second"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "initial,first,first+second");
    }

    @Test
    void modelAppliesReceiveAModelOutsideTheExplicitTargetUnchanged() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateReport("report", null))
                .given(fc -> Fluxzero.loadGraph("report", Report.class)
                        .assertAndApply(new CreateBuyer("report", "anna", "Bea")));

        assertRebuilt(fixture, "report", Report.class, Report::text, "Anna");
    }

    @Test
    void modelsWithMembersThatReceiveEachOtherAreRebuilt() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new OpenAccounts("sender", "receiver", 100), new Transfer("sender", "receiver", "entry", 5),
                new Transfer("sender", "receiver", "entry", 7));

        assertRebuilt(fixture, "sender", Sender.class, sender -> sender.balance() + sender.entries().toString(),
                      "88[Entry[entryId=entry, text=88/12]]");
        assertRebuilt(fixture, "receiver", Receiver.class, receiver -> receiver.balance() + receiver.entries().toString(),
                      "12[Entry[entryId=entry, text=88/12]]");
    }

    @Test
    void modelAppliesReceiveAnAncestorThatThePayloadFindsByItsPath() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateReport("report", "anna"),
                new RenameOwner("report", "Bea"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "Bea");
    }

    @Test
    void modelIsRebuiltIfThePayloadNamesNoOtherModel() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateReport("report", "anna"))
                .given(fc -> Fluxzero.loadGraph("report", Report.class)
                        .assertAndApply(new RenameCustomer("report", null, "Bea")));

        assertRebuilt(fixture, "report", Report.class, Report::text, "Anna");
    }

    @Test
    void ancestorIsRetainedForAnApplyThatIsSkippedForLackOfIt() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new CreateReport("report", null),
                new DropBuyer("report", "order"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "initial");
    }

    @Test
    void membersDoNotReceiveWhatTheModelItselfMakesOfACollectionResult() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateFolder(new FolderId("folder"), new Line("line", null, "initial")),
                new CreateLabels(new FolderId("folder"), "line", "label"));

        assertRebuilt(fixture, "label", Label.class, Label::text, "label!");
        assertRebuilt(fixture, "folder", Folder.class, folder -> folder.lines().getFirst().text(), "label");
    }

    @Test
    void ancestorIsRetainedForAModelCreatedAsItsSupertype() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new CreateLetter("letter", "order"));

        assertRebuilt(fixture, "letter", Letter.class, Letter::text, "Anna");
        assertRebuilt(fixture, "letter", Document.class, Document::text, "Anna");
    }

    @Test
    void modelIsRebuiltIfTheOtherModelThatItReceivesCannotBe() {
        TestFixture fixture = TestFixture.create(new WithoutRetainedSelections()).givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateTicket("ticket", "code", null), new CreateReport("report", null),
                new ChangeTicket("report", "ticket", "order"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "ticket");
        fixture.whenApplying(fc -> Fluxzero.loadModel("ticket", Ticket.class).get())
                .expectExceptionalResult(ModelReadException.class);
    }

    @Test
    void failedReadForTheOtherModelIsReported() {
        TestFixture fixture = TestFixture.create().spy().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateTicket("ticket", "code", null),
                new CreateReport("report", null), new LookUpBuyer("report", "ticket", "anna"));

        fixture.whenApplying(fc -> {
            fc.cache().clear();
            doAnswer(call -> {
                if (call.getArgument(0).toString().contains("anna")) {
                    throw new CompletionException(new ExecutionException(new IOException()));
                }
                return call.callRealMethod();
            }).when(fc.client().getEventStoreClient()).getModelEvents(any());
            return Fluxzero.loadModel("report", Report.class).get();
        }).expectExceptionalResult(ModelReadException.class);
    }

    @Test
    void firstEventIsRebuiltIfItsAliasSelectedNothing() {
        TestFixture fixture = TestFixture.create().givenCommands(new DescribeFirst("report", "code"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "none,none");
    }

    @Test
    void ancestorIsSelectedNextToAModelSelectedByAlias() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateCustomer("bea", "Bea"),
                new CreateTicket("ticket", "code", "bea"),
                new CreateReport("own", "anna"), new DescribeTicket("own", "code"),
                new CreateReport("report", null), new DescribeTicket("report", "code"));

        assertRebuilt(fixture, "own", Report.class, Report::text, "ticket,Anna");
        assertRebuilt(fixture, "report", Report.class, Report::text, "ticket,none");
    }

    @Test
    void ancestorIsSelectedAgainIfReplayFindsSeveral() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCategory("root", null), new CreateCategory("child", "root"),
                new CreateItem("item", "child"), new CheckCategory("item", "child"));

        assertRebuilt(fixture, "item", Item.class, Item::text, "root");
    }

    @Test
    void ancestorChangedThroughItsGraphIsSelectedAgain() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new RenameThroughGraph("order", "Carla"));

        assertRebuilt(fixture, "anna", Customer.class, Customer::name, "Carla");
    }

    @Test
    void ancestorOfASubtypeIsLoadedAsItsStoredType() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateGoldMember("gold"), new CreateInvoice("invoice", "gold"), new CreateReport("report", null),
                new CheckInvoice("report", "invoice"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "GoldMember");
    }

    @Test
    void eachModelKeepsTheSelectionOfItsOwnApply() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new SetOrder("unpaid", null),
                new CreateReport("report", null),
                new CreateFolder(new FolderId("folder"), new Line("line", new OrderId("order"), "initial")),
                new TouchFolder(new FolderId("folder"), "line", "report", "unpaid"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "none");
        assertRebuilt(fixture, "folder", Folder.class, folder -> folder.lines().getFirst().text(), "Anna");
    }

    @Test
    void updateIsAcceptedIfASkippedApplyHasAnAmbiguousAncestor() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateCustomer("bea", "Bea"),
                new CreateTicket("ticket", "code", null), new CreateReport("report", null),
                new CloseTicket("report", "ticket", "anna", "bea"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "closed");
    }

    @Test
    void updateIsAcceptedIfThePayloadUsesTheNameOfAParentForSomethingElse() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateContract("contract", "order", List.of(new Signer("anna"))));

        assertRebuilt(fixture, "contract", Agreement.class, Agreement::text, "Anna");
    }

    @Test
    void eventThatRetainedOnlyAnAliasStaysReadable() {
        TestFixture fixture = TestFixture.create(new WithoutRetainedAncestors()).givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"),
                new CreateTicket("ticket", "code", null), new CreateReport("report", null),
                new DropBuyerByCode("report", "order", "code"));

        assertRebuilt(fixture, "report", Report.class, Report::text, "ticket");
    }

    @Test
    void modelsThatReceiveEachOtherAreRebuiltWithoutARequestPerReceivedModel() {
        int events = 20;
        TestFixture teams = TestFixture.create().spy().givenCommands(new CreateTeams("home", "away"))
                .givenCommands(IntStream.range(0, events).mapToObj(i -> new Score("home", "away")).toArray());
        TestFixture accounts = TestFixture.create().spy().givenCommands(new OpenAccounts("sender", "receiver", 100))
                .givenCommands(IntStream.range(0, events)
                                       .mapToObj(i -> new Transfer("sender", "receiver", "entry", 1)).toArray());

        assertRequests(teams, "home", Home.class, events + 5);
        assertRequests(accounts, "sender", Sender.class, events + 5);
    }

    @Test
    void modelIsRebuiltWithoutARequestPerEventThatDidNotChangeTheReceivedModel() {
        TestFixture fixture = TestFixture.create().spy().givenCommands(new CreateTeams("home", "away"))
                .given(fc -> IntStream.range(0, 20).forEach(i -> Fluxzero.loadGraph("home", Home.class)
                        .assertAndApply(new Score("home", "away"))));

        assertRequests(fixture, "home", Home.class, 8);
    }

    @Test
    void modelIsRebuiltWithoutARequestPerEventIfTheReceivedModelHasSeveralPagesOfEvents() {
        TestFixture fixture = TestFixture.create().spy().givenCommands(
                new CreateCustomer("anna", "Anna"), new SetOrder("order", "anna"), new CreateReport("report", null))
                .givenCommands(IntStream.range(0, 300).mapToObj(i -> i % 10 == 0
                        ? new ChangeBuyer("report", "order", "Bea" + i) : new Rename("anna", "Anna" + i)).toArray());

        assertRequests(fixture, "report", Report.class, 10);
    }

    @Test
    void eventThatRetainedAnAliasStaysReadableIfTheTypeOfAnAncestorWasRemoved() {
        TestFixture fixture = TestFixture.create().spy().givenCommands(
                new CreateCategory("removed", null), new CreateTicket("ticket", "code", null),
                new CreateItem("item", "removed"), new DescribeItem("item", "code"));

        fixture.whenApplying(fc -> {
            fc.cache().clear();
            doAnswer(call -> JsonUtils.fromJson(JsonUtils.asJson(call.callRealMethod()).replaceAll(
                    "\"[^\"]*Category\"", "\"app.Removed\""), GetModelGraphResult.class))
                    .when(fc.client().getEventStoreClient()).getModelGraph(any());
            return Fluxzero.loadModel("item", Item.class).get().text();
        }).expectResult("ticket,none");
    }

    @Test
    void modelIsRebuiltIfAnotherApplyCannotReadThePayload() {
        TestFixture fixture = TestFixture.create().givenCommands(
                new CreateCustomer("anna", "Anna"), new CreateReport("report", "anna"));
        fixture.given(fc -> Fluxzero.loadGraph("report", Report.class).assertAndApply(
                new RenameByCode("report", null)));

        assertRebuilt(fixture, "report", Report.class, Report::text, "Anna");
    }

    @Test
    void ancestorThatWasNotSelectedIsNotSelectedByReplay() {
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

    /** A rebuild may check the first and last event separately, but not each event. */
    private static <T> void assertRequests(TestFixture fixture, String modelId, Class<T> type, int limit) {
        T live = fixture.getFluxzero().apply(fc -> Fluxzero.loadModel(modelId, type).get());
        fixture.whenApplying(fc -> {
            fc.cache().clear();
            List<String> all = new CopyOnWriteArrayList<>(), heads = new CopyOnWriteArrayList<>();
            doAnswer(call -> {
                GetModelEvents request = call.getArgument(0);
                String description = request.getRequests() + " " + request.getBoundary();
                all.add(description);
                if (request.getRequests().stream().allMatch(model -> model.getMaxSize() == 0)) {
                    heads.add(description);
                }
                return call.callRealMethod();
            }).when(fc.client().getEventStoreClient()).getModelEvents(any());
            T rebuilt = Fluxzero.loadModel(modelId, type).get();
            assertEquals(heads.stream().distinct().toList(), heads);
            assertTrue(heads.size() <= 3, () -> "Requests for heads: " + heads);
            assertTrue(all.size() <= limit, () -> all.size() + " requests: " + all);
            return rebuilt;
        }).expectResult(live);
    }

    private static List<String> retained(TestFixture fixture, String modelId) {
        return fixture.getFluxzero().eventStore().getEvents(modelId).map(event ->
                String.valueOf(event.getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS))).toList();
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
    private record Receipt(@EntityId String receiptId, @Parent(Order.class) String orderId, String text) {}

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
    private sealed interface Document {
        @EntityId
        String letterId();

        String text();
    }

    @Model(searchable = false)
    private sealed interface Archived {
        @EntityId
        String letterId();
    }

    @Model(searchable = false)
    private record Letter(@EntityId String letterId, String text) implements Archived, Document {}

    @Model(persistence = ModelPersistence.DOCUMENT)
    private interface Agreement {
        @EntityId
        String contractId();

        String text();
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    private record Contract(@EntityId String contractId, @Parent(Customer.class) List<String> signers,
                            String text) implements Agreement {}

    private record Signer(String customerId) {}

    @Model(searchable = false)
    private record Category(@EntityId String categoryId, @Parent(Category.class) String parent) {}

    @Model(searchable = false)
    private record Item(@EntityId String itemId, @Parent(Category.class) String category, String text) {}

    @Model(searchable = false)
    private record Invoice(@EntityId String invoiceId,
                           @Parent(value = GoldMember.class, pathInParent = "invoices") String payer) {}

    @Model(searchable = false)
    private record Folder(@EntityId FolderId folderId, @Member List<Line> lines) {}

    @Model(searchable = false)
    private static class LoyaltyMember {
        @EntityId
        private final String memberId;

        @ConstructorProperties("memberId")
        LoyaltyMember(String memberId) {
            this.memberId = memberId;
        }

        public String getMemberId() {
            return memberId;
        }
    }

    @Model(searchable = false)
    private static class GoldMember extends LoyaltyMember {
        @ConstructorProperties("memberId")
        GoldMember(String memberId) {
            super(memberId);
        }
    }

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

    private record CreateTicket(String ticketId, String code, String buyer) {
        @Apply
        Ticket apply() {
            return new Ticket(ticketId, code, buyer);
        }
    }

    private record CreateCategory(String categoryId, String parent) {
        @Apply
        Category apply() {
            return new Category(categoryId, parent);
        }
    }

    private record CreateItem(String itemId, String category) {
        @Apply
        Item apply() {
            return new Item(itemId, category, "initial");
        }
    }

    private record CreateGoldMember(String memberId) {
        @Apply
        GoldMember apply() {
            return new GoldMember(memberId);
        }
    }

    private record CreateInvoice(String invoiceId, String payer) {
        @Apply
        Invoice apply() {
            return new Invoice(invoiceId, payer);
        }
    }

    private record CreateFolder(FolderId folderId, Line line) {
        @Apply
        Folder apply() {
            return new Folder(folderId, List.of(line));
        }
    }

    private record CheckOrder(String reportId, String orderId) {
        @AssertLegal
        void check(@Nullable Order order) {
        }

        @Apply
        Report apply(Report report, @Nullable Customer customer) {
            return new Report(reportId, report.buyer(), report.text() + "," + name(customer));
        }
    }

    private record DescribeTicket(String reportId, String code) {
        @Apply
        Report apply(Report report, @Association("code") Ticket ticket, @Nullable Customer customer) {
            return new Report(reportId, report.buyer(), ticket.ticketId() + "," + name(customer));
        }
    }

    private record CreateTeams(String homeId, String awayId) {
        @Apply
        Home home() {
            return new Home(homeId, 1);
        }

        @Apply
        Away away() {
            return new Away(awayId, 1);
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

    private record DescribeItem(String itemId, String code) {
        @Apply
        Item apply(Item item, @Association("code") Ticket ticket, @Nullable Customer customer) {
            return new Item(itemId, item.category(), ticket.ticketId() + "," + name(customer));
        }
    }

    private record CheckCategory(String itemId, String checkedCategory) {
        @AssertLegal
        void check(@Association("checkedCategory") Category category) {
        }

        @Apply
        Item apply(Item item, Category category) {
            return new Item(itemId, item.category(), category.categoryId());
        }
    }

    private record CheckReports(List<String> reportIds, String orderId) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        List<Report> apply(@Association("reportIds") List<Graph<Report>> reports, Customer customer) {
            return reports.stream().map(Graph::get).map(report ->
                    new Report(report.reportId(), report.buyer(), customer.name())).toList();
        }
    }

    private record CreateReceipt(String receiptId, String orderId) {
        @Apply
        Receipt apply(Customer customer) {
            return new Receipt(receiptId, orderId, customer.name());
        }
    }

    private record DescribeFirst(String reportId, String code) {
        @Apply
        Report apply(@Nullable @Association("code") Ticket ticket, @Nullable Customer customer) {
            return new Report(reportId, null, (ticket == null ? "none" : ticket.ticketId()) + "," + name(customer));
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

    private record Rename(String customerId, String name) {
        @Apply
        Customer apply(Customer customer) {
            return new Customer(customerId, name);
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

    private record CreateContract(String contractId, String orderId, List<Signer> signers) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Agreement apply(Customer customer) {
            return new Contract(contractId, signers.stream().map(Signer::customerId).toList(), customer.name());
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

    private record CreateLetter(String letterId, String orderId) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Document apply(@Nullable Customer customer) {
            return new Letter(letterId, name(customer));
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

    /** Makes events look like those of an SDK that did not retain ancestors. */
    private static class WithoutRetainedAncestors {
        @Upcast(type = "io.fluxzero.sdk.modeling.AncestorSelectionReplayTest$DropBuyerByCode", revision = 0)
        Metadata upcast(Metadata metadata) {
            String retained = metadata.get(ModelEventMetadata.ALIAS_BINDINGS);
            if (retained == null) { return metadata; }
            Map<String, String> selections = JsonUtils.fromJson(retained, types ->
                    types.constructMapType(HashMap.class, String.class, String.class));
            selections.keySet().removeIf(key -> key.startsWith("$alias:ancestor:"));
            return metadata.with(ModelEventMetadata.ALIAS_BINDINGS, JsonUtils.asJson(selections));
        }
    }

    private static class WithoutRetainedSelections {
        @Upcast(type = "io.fluxzero.sdk.modeling.AncestorSelectionReplayTest$ChangeTicket", revision = 0)
        Metadata upcast(Metadata metadata) {
            return metadata.without(ModelEventMetadata.ALIAS_BINDINGS);
        }
    }

    private record RenameBuyer(String orderId, String name) {
        @AssertLegal
        void check(Order order) {
        }

        @Apply
        Customer apply(Customer customer) {
            return new Customer(customer.customerId(), name);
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

    private record OpenAccounts(String senderId, String receiverId, int balance) {
        @Apply
        Sender sender() {
            return new Sender(senderId, balance, List.of(new Entry("entry", "")));
        }

        @Apply
        Receiver receiver() {
            return new Receiver(receiverId, 0, List.of(new Entry("entry", "")));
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

    private record CheckInvoice(String reportId, String invoiceId) {
        @AssertLegal
        void check(Invoice invoice) {
        }

        @Apply
        Report apply(Report report, @Association("invoices") LoyaltyMember member) {
            return new Report(reportId, report.buyer(), member.getClass().getSimpleName());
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
