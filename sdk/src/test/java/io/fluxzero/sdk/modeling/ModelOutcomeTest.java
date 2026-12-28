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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.annotation.Nullable;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.SneakyThrows;
import lombok.ToString;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.COMMAND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * An event keeps the value that it gave a Model if rebuilding that Model from the event alone might give another value.
 * All other events are stored as before.
 */
class ModelOutcomeTest {

    static Stream<Object> updatesOfTheirOwnModel() {
        return Stream.of(new Rename("a", "own"), new Annotate("a"), new Touch("a"), new TouchGraph("a"),
                         new RenameLine("a", "l1"), new Remove("a"));
    }

    @ParameterizedTest
    @MethodSource("updatesOfTheirOwnModel")
    void anUpdateThatOnlyUsesItsOwnModelIsStoredAsBefore(Object update) {
        for (boolean async : List.of(false, true)) {
            TestFixture fixture = fixture(async);
            fixture.givenCommands(update);
            assertNull(last(fixture, "a").getOutcome());
            assertRebuilt(fixture, "a");
        }
    }

    static Stream<Object> updatesThatUseMore() {
        return Stream.of(new AddRate("a", "eur"), new LoadRate("a"), new LoadRateGraph("a"), new TryMissing("a"), new TryUpdate("a"), new TryApply("a"),
                         new SearchRates("a"), new CompareWithPrevious("a"),
                         new DescribeMessage("a"), new ReadMetadata("a"), new UseResolver("a"), new AddParent("a"), new CountSiblings("a"),
                         new RenameTwice("a"), new RenameLineByRate("a", "l1"), new TimeLine("a", "l1"), new UseOwnInstant("a"),
                         new Read("a", Source.TIME), new Read("a", Source.CLOCK), new Read("a", Source.ID),
                         new Read("a", Source.TECHNICAL_ID), new Read("a", Source.SCHEDULE),
                         new Read("a", Source.KEY_VALUE), new Read("a", Source.EVENTS), new Read("a", Source.LAST_EVENT_ID),
                         new ReadLaterRevision("a", false));
    }

    @ParameterizedTest
    @MethodSource("updatesThatUseMore")
    void anUpdateThatUsesMoreKeepsItsOutcome(Object update) {
        for (boolean async : List.of(false, true)) {
            TestFixture fixture = fixture(async);
            fixture.givenCommands(new Rename("a", "before"), update);
            ModelEventMembership membership = last(fixture, "a");
            assertEquals(Price.class.getName(), membership.getOutcome().getValue().getType());
            Metadata metadata = fixture.getFluxzero().eventStore().getEvents("a").toList().getLast().getMetadata();
            assertEquals(List.of(), metadata.entrySet().stream()
                    .filter(entry -> entry.getValue().contains("\"note\"")).toList());
            Object live = load(fixture, "a", Price.class);
            fixture.givenCommands(new SetRate("eur", 99), new RemoveRate("usd"));
            assertRebuilt(fixture, "a");
            assertEquals(live, load(fixture, "a", Price.class));
        }
    }

    /** A Model that does not exist yet has the current time. */
    @Test
    void aCreationThatUsesTheTimeOfItsGraphKeepsItsOutcome() {
        TestFixture fixture = fixture(false);
        fixture.givenCommands(new CreateAtTime("new"));
        assertNotNull(last(fixture, "new").getOutcome());
    }

    @Test
    void onlyAMemberUpdateThatSeesTheRevisionKeepsItsOutcomeAfterAnotherUpdateInItsCommit() {
        TestFixture fixture = fixture(false).givenCommands(new AddLines("a", 3, false), new AddLines("a", 2, true));
        assertEquals(List.of(false, false, false, false, false, true),
                     memberships(fixture, "a").stream().map(membership -> membership.getOutcome() != null).toList());
        assertRebuilt(fixture, "a");
    }

    /** The payload of an update is applied before the members, also if an earlier update changed the same Models. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberSeesWhatTheUpdateMadeOfOtherModels(boolean async) {
        TestFixture fixture = (async ? TestFixture.createAsync() : TestFixture.create())
                .registerHandlers(Cart.class, Stock.class).givenCommands(new OpenCart("c", "s"), new RestockTwice("c", "s", "l"));
        assertEquals(new Cart("c", 2, List.of(new CartLine("l", 2, 20))), load(fixture, "c", Cart.class));
        fixture.getFluxzero().cache().clear();
        assertEquals(new Cart("c", 2, List.of(new CartLine("l", 2, 20))), load(fixture, "c", Cart.class));
    }

    /** The same for a Model that only the Graph of another one shows. */
    @Test
    void aMemberSeesWhatTheUpdateMadeOfAModelInAGraph() {
        TestFixture fixture = TestFixture.create(Report.class)
                .givenCommands(new OpenDepot("d", "crate", "r"), new RefillTwice("r"));
        assertEquals(List.of(new Total("t", new DepotId("d"), 2)), load(fixture, "r", Report.class).totals());
        fixture.getFluxzero().cache().clear();
        assertEquals(List.of(new Total("t", new DepotId("d"), 2)), load(fixture, "r", Report.class).totals());
    }

    /**
     * A redelivered command is evaluated again, on a value that already contains its change. The cache can evict that
     * value before the repeated commit is answered.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRedeliveredCommandIsNotPartOfALaterOutcomeTwice(boolean async) {
        TestFixture fixture = fixture(async);
        Message command = new Message(new Raise("a"));
        fixture.givenCommands(command, command, new AddRate("a", "eur"));
        assertEquals(1 + 1 + 3, load(fixture, "a", Price.class).amount());
        assertRebuilt(fixture, "a");
    }

    /** The first delivery created the price, so that the second one makes one change instead of two. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRedeliveredCommandThatWouldNowMakeOtherChangesSucceedsWithoutThem(boolean async) {
        TestFixture fixture = fixture(async);
        Message command = new Message(new RaiseRateForNewPrice("eur", "new"));
        List<Object> handled = new ArrayList<>();
        fixture.registerHandlers(new Object() {
            @LocalHandler @HandleEvent void handle(SetRate event) { handled.add(event); }
        });
        fixture.givenCommands(command).whenCommand(command).expectSuccessfulResult().expectNoEvents();
        assertEquals(List.of(new SetRate("eur", 4)), handled);
        assertEquals(4, load(fixture, "eur", Rate.class).value());
        assertRebuilt(fixture, "new");
    }

    /** The Runtime only looks for the first commit if the SDK says that there can be one. */
    @Test
    void aRedeliveredCommandIsRecognized() {
        RecordingClient client = new RecordingClient();
        Object[] commands = {new AddToSnapshot("s"), new AddToDocument("d"), new TakeSeat()};
        TestFixture.createAsync(DefaultFluxzero.builder(), client, AddToSnapshot.class, AddToDocument.class, TakeSeat.class)
                .givenCommands(commands).givenElapsedTime(Duration.ofSeconds(1))
                .given(fc -> {
                    fc.cache().clear();
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("s", "d", "seat0"));
                }).givenCommands(commands).whenExecuting(fc -> {
                    assertEquals(Collections.nCopies(6, false), client.possibleDuplicates(6));
                    try (Fluxzero restarted = DefaultFluxzero.builder().makeApplicationInstance(false).disableShutdownHook()
                            .addConsumerConfiguration(ConsumerConfiguration.builder().name("restarted").minIndex(0L).build(), COMMAND)
                            .build(client)) {
                        restarted.registerHandlers(AddToSnapshot.class, AddToDocument.class, TakeSeat.class);
                        assertEquals(Collections.nCopies(6, true), client.possibleDuplicates(6));
                    }
                }).expectNoErrors();
    }

    /** Another application handled the command as well, which this one notices only when its commit is refused. */
    @Test
    void aRedeliveredCommandIsRecognizedAfterAConflict() {
        RecordingClient client = new RecordingClient();
        TestFixture.createAsync(DefaultFluxzero.builder(), client, AddToAccepting.class).givenCommands(new AddToAccepting("a"))
                .givenElapsedTime(Duration.ofSeconds(1)).given(fc -> client.duplicateNext = true)
                .whenCommand(new AddToAccepting("a")).expectNoErrors()
                .expectThat(fc -> assertEquals(List.of(false, false, true), client.possibleDuplicates(3)));
    }

    private static class RecordingClient extends LocalClient {
        final BlockingQueue<Boolean> possibleDuplicates = new LinkedBlockingQueue<>();
        boolean duplicateNext;

        RecordingClient() { super(Duration.ofMinutes(2)); }

        @Override
        protected EventStoreClient createEventStoreClient() {
            EventStoreClient storage = super.createEventStoreClient();
            EventStoreClient result = mock(EventStoreClient.class, delegatesTo(storage));
            doAnswer(call -> {
                CommitModels commit = call.getArgument(0);
                possibleDuplicates.add(commit.isPossibleDuplicate());
                if (duplicateNext) {
                    duplicateNext = false;
                    var step = commit.getSubsteps().getFirst();
                    var event = new SerializedMessage(step.getEvent().getData(), step.getEvent().getMetadata(), "other", 0L);
                    storage.commitModels(new CommitModels("other", commit.getReadStateIndex(), commit.getReadModelIds(),
                            List.of(step.toBuilder().event(event).build()), commit.getConflictPolicy(), commit.getGuarantee(), false)).join();
                }
                return storage.commitModels(commit);
            }).when(result).commitModels(any());
            return result;
        }

        @SneakyThrows
        List<Boolean> possibleDuplicates(int count) {
            List<Boolean> result = new ArrayList<>();
            for (int i = 0; i < count; i++) { result.add(possibleDuplicates.poll(5, TimeUnit.SECONDS)); }
            return result;
        }
    }

    @Model(searchable = false, conflictPolicy = ModelConflictPolicy.ACCEPT) record Accepting(@EntityId String id, int count) {}
    record AddToAccepting(String id) {
        @Apply Accepting apply(@Nullable Accepting model) { return new Accepting(id, model == null ? 1 : model.count() + 1); }
    }
    @Model(searchable = false, snapshotPeriod = 1) record Snapshotted(@EntityId String id, int count) {}
    @Model(persistence = ModelPersistence.DOCUMENT) record Documented(@EntityId String id, int count) {}
    @Model(searchable = false) record Seat(@EntityId String seatId) {}
    /** Takes the first free seat, so the next one when it is handled again. */
    record TakeSeat() {
        @InterceptApply Object first() {
            return IntStream.range(0, 9).mapToObj(i -> "seat" + i).filter(id -> Fluxzero.loadModel(id, Seat.class).isEmpty())
                    .findFirst().map(TakeThisSeat::new).orElseThrow();
        }
    }
    record TakeThisSeat(String seatId) { @Apply Seat apply() { return new Seat(seatId); } }
    record AddToSnapshot(String id) {
        @Apply Snapshotted apply(@Nullable Snapshotted model) { return new Snapshotted(id, model == null ? 1 : model.count() + 1); }
    }
    record AddToDocument(String id) {
        @Apply Documented apply(@Nullable Documented model) { return new Documented(id, model == null ? 1 : model.count() + 1); }
    }

    @Model(searchable = false) record Cart(@EntityId String cartId, int version, @Member List<CartLine> lines) {}
    @Model(searchable = false) record Stock(@EntityId String stockId, int count) {}
    record CartLine(@EntityId String lineId, int version, int count) {
        @Apply CartLine apply(Restock update, Cart cart, Stock stock) {
            return new CartLine(lineId, cart.version(), stock.count());
        }
    }
    record OpenCart(String cartId, String stockId) {
        @Apply Cart cart() { return new Cart(cartId, 0, List.of(new CartLine("l", 0, 0))); }
        @Apply Stock stock() { return new Stock(stockId, 0); }
    }
    record RestockTwice(String cartId, String stockId, String lineId) {
        @InterceptApply List<Restock> intercept() {
            return List.of(new Restock(cartId, stockId, lineId), new Restock(cartId, stockId, lineId));
        }
    }
    record Restock(String cartId, String stockId, String lineId) {
        @Apply Cart cart(Cart cart) { return new Cart(cartId, cart.version() + 1, cart.lines()); }
        @Apply Stock stock(Stock stock) { return new Stock(stockId, stock.count() + 10); }
    }

    @Model(searchable = false) record Depot(@EntityId String depotId) {}
    @Model(searchable = false) record Crate(@EntityId String crateId, @Parent(Depot.class) String depotId, int count) {}
    @Model(searchable = false) record Report(@EntityId String reportId, @Member List<Total> totals) {}
    static class DepotId extends Id<Depot> { DepotId(String id) { super(id); } }
    record Total(@EntityId String totalId, DepotId depotId, int count) {
        @Apply Total apply(Refill update, Graph<Depot> depot) {
            return new Total(totalId, depotId, depot.children(Crate.class).stream().mapToInt(crate -> crate.get().count()).sum());
        }
    }
    record OpenDepot(String depotId, String crateId, String reportId) {
        @Apply Depot depot() { return new Depot(depotId); }
        @Apply Crate crate() { return new Crate(crateId, depotId, 0); }
        @Apply Report report() { return new Report(reportId, List.of(new Total("t", new DepotId(depotId), 0))); }
    }
    record RefillTwice(String reportId) {
        @InterceptApply List<Refill> intercept() {
            return List.of(new Refill("crate", reportId, "t"), new Refill("crate", reportId, "t"));
        }
    }
    record Refill(String crateId, String reportId, String totalId) {
        @Apply Crate apply(Crate crate) { return new Crate(crateId, crate.depotId(), crate.count() + 1); }
    }

    @Test
    void aModelThatIsDeletedOnTheBasisOfAnotherModelStaysDeleted() {
        TestFixture fixture = fixture(false).givenCommands(new RemoveIfRated("a"));
        assertNull(last(fixture, "a").getOutcome().getValue());
        fixture.givenCommands(new SetRate("eur", 0));
        assertRebuilt(fixture, "a");
        assertNull(load(fixture, "a", Price.class));
    }

    @Test
    void laterUpdatesContinueFromAnOutcome() {
        TestFixture fixture = fixture(false).givenCommands(
                new AddRate("a", "eur"), new Rename("a", "x"), new AddRate("a", "eur"), new Rename("a", "y"));
        assertRebuilt(fixture, "a");
        assertEquals(new Price("a", "g", 1 + 2 * 3, "y", List.of(new Line("l1", "line"))),
                     load(fixture, "a", Price.class));
    }

    @Test
    void anOutcomeIsUpcastLikeAnyOtherStoredValue() {
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero writer = DefaultFluxzero.builder().disableShutdownHook().build(client);
             Fluxzero later = DefaultFluxzero.builder().disableShutdownHook()
                     .replaceSerializer(new JacksonSerializer(List.of(new QuoteUpcaster()))).build(client)) {
            writer.execute(fc -> {
                Fluxzero.assertAndApply(new SetRate("eur", 3));
                Fluxzero.assertAndApply(new CreateQuote("quote", "eur"));
            });
            assertEquals(new Quote("quote", 3, "upcast"),
                         later.<Quote>apply(fc -> Fluxzero.loadModel("quote", Quote.class).get()));
        }
    }

    /** Reading JSON from outside turns blank text into null, for example. That would change what the Model held. */
    @Test
    void anOutcomeIsReadBackUnchanged() {
        TestFixture fixture = fixture(false).givenCommands(new CreateNotes("n", "eur"));
        Notes live = load(fixture, "n", Notes.class);
        assertEquals("  ", live.text());
        assertNotNull(last(fixture, "n").getOutcome());
        fixture.getFluxzero().cache().clear();
        assertEquals(live, load(fixture, "n", Notes.class));
        fixture.givenCommands(new Append("n", "x")).getFluxzero().cache().clear();
        assertEquals("  x", load(fixture, "n", Notes.class).text());
    }

    /** Only the logical name identifies a Model, so its class can move. */
    @Test
    void anOutcomeIsReadAfterItsClassMoved() {
        LocalClient client = LocalClient.newInstance(null);
        try (Fluxzero before = DefaultFluxzero.builder().disableShutdownHook().build(client);
             Fluxzero after = DefaultFluxzero.builder().disableShutdownHook().build(client);
             Fluxzero removed = DefaultFluxzero.builder().disableShutdownHook().replaceSerializer(new JacksonSerializer() {
                 @Override
                 protected boolean isKnownType(String type) {
                     return !type.equals(Before.Label.class.getName()) && super.isKnownType(type);
                 }
             }).build(client)) {
            before.execute(fc -> {
                Fluxzero.assertAndApply(new SetRate("eur", 3));
                Fluxzero.loadModel("label", Before.Label.class).assertAndApply(new Print("label", "eur"));
            });
            for (Fluxzero reader : List.of(after, removed)) {
                assertEquals(new After.Label("label", 3), reader.<After.Label>apply(
                        fc -> Fluxzero.loadModel("label", After.Label.class).get()));
            }
        }
    }

    /** Taking such a value would make the Model unreadable or change it. */
    @Test
    void aModelThatIsNotTheSameAfterSerializationIsRebuiltAsBefore() {
        TestFixture fixture = fixture(false).givenCommands(
                new CreateHidden("h", "eur"), new CreatePartial("p", "eur"), new CreateBean("bean", "eur", "x"),
                new CreateShared("s", "eur"), new CreateListed("l", "eur"), new CreateHolder("holder", "eur"));
        for (Map.Entry<String, Class<?>> model : Map.<String, Class<?>>of(
                "h", Hidden.class, "p", Partial.class, "bean", Bean.class, "s", Shared.class,
                "l", Listed.class, "holder", Holder.class).entrySet()) {
            assertNull(last(fixture, model.getKey()).getOutcome());
            Object live = load(fixture, model.getKey(), model.getValue());
            fixture.getFluxzero().cache().clear();
            assertEquals(live.toString(), load(fixture, model.getKey(), model.getValue()).toString());
        }
    }

    @Test
    void aModelWithoutEqualsKeepsItsOutcome() {
        TestFixture fixture = fixture(false).givenCommands(new CreateBean("bean", "eur", null));
        assertNotNull(last(fixture, "bean").getOutcome());
        String live = load(fixture, "bean", Bean.class).toString();
        fixture.getFluxzero().cache().clear();
        assertEquals(live, load(fixture, "bean", Bean.class).toString());
    }

    /** Also if their fields differ, or cannot be read. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelKeepsItsOutcomeIfItsValuesAreEqual(boolean async) {
        TestFixture fixture = fixture(async).givenCommands(new CreateLibraryValues("l", "eur"));
        assertNotNull(last(fixture, "l").getOutcome());
        LibraryValues live = load(fixture, "l", LibraryValues.class);
        fixture.getFluxzero().cache().clear();
        assertEquals(live, load(fixture, "l", LibraryValues.class));
    }

    /** The event only has the ID of its sender, so a rebuild would find the user as that user is by then. */
    @Test
    void anOutcomeKeepsASenderThatWasFoundByItsId() {
        Map<String, String> roles = new ConcurrentHashMap<>(Map.of("u", "trainee"));
        TestFixture fixture = TestFixture.create(DefaultFluxzero.builder().registerUserProvider(new Employees(roles)))
                .withProperty(AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY, true).registerHandlers(Price.class)
                .givenCommands(new CreatePrice("a", "g"))
                .givenCommandsByUser(new Employee("u", "trainee"), new Claim("a"));
        roles.put("u", "manager");
        fixture.getFluxzero().cache().clear();
        assertEquals("trainee", load(fixture, "a", Price.class).note());
    }

    @Test
    void aModelThatCannotBeSerializedIsStillStored() {
        TestFixture fixture = fixture(false);
        fixture.givenCommands(new CreateOpaque("o", "eur"));
        assertNull(last(fixture, "o").getOutcome());
        assertEquals(3, load(fixture, "o", Opaque.class).rate().get());
        fixture.getFluxzero().cache().clear();
        assertEquals(3, load(fixture, "o", Opaque.class).rate().get());
    }

    @ParameterizedTest
    @ValueSource(classes = {Counter.class, CounterDocument.class})
    void thePreviousRevisionInACommitIsTheOneBeforeTheLastChange(Class<?> type) {
        for (boolean async : List.of(false, true)) {
            TestFixture fixture = (async ? TestFixture.createAsync() : TestFixture.create())
                    .registerHandlers(Counter.class, CounterDocument.class);
            boolean document = type == CounterDocument.class;
            fixture.givenCommands(new CountTo("c", 0, 0, document), new CountTo("c", 1, 3, document))
                    .whenCommand(new CountTo("c", 4, 5, document)).expectSuccessfulResult();
            Object live = load(fixture, "c", type);
            // An apply receives the Model as it was before the update. Only the last document of a commit is kept.
            assertEquals(document ? new CounterDocument("c", 5, List.of(-1, -1, 0, 1, -1, 3))
                                 : new Counter("c", 5, List.of(-1, -1, 0, 1, 2, 3)), live);
            fixture.getFluxzero().cache().clear();
            assertEquals(live, load(fixture, "c", type));
        }
    }

    /** The update before it reached the Model through the Graph of its parent, not by its own ID. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void thePreviousRevisionInACommitCanBeChangedThroughAParent(boolean async) {
        TestFixture fixture = fixture(async);
        fixture.givenCommands(new RaiseGroup("g", "a"));
        Price live = load(fixture, "a", Price.class);
        assertEquals("previous 1", live.note());
        assertEquals(3, live.amount());
        fixture.getFluxzero().cache().clear();
        assertEquals(live, load(fixture, "a", Price.class));
    }

    private static TestFixture fixture(boolean async) {
        var builder = DefaultFluxzero.builder().addParameterResolver((parameter, annotation) ->
                parameter.getType() == Resolved.class ? message -> new Resolved("resolved")
                        : parameter.isAnnotationPresent(BusinessDate.class) ? message -> Instant.EPOCH : null);
        TestFixture result = async ? TestFixture.createAsync(builder) : TestFixture.create(builder);
        return result.registerHandlers(Group.class, Rate.class, Price.class).givenCommands(new CreateGroup("g", "group"), new SetRate("eur", 3), new SetRate("usd", 2),
                                    new CreatePrice("a", "g"), new CreatePrice("b", "g"));
    }

    private static ModelEventMembership last(TestFixture fixture, String modelId) {
        return memberships(fixture, modelId).getLast();
    }

    private static List<ModelEventMembership> memberships(TestFixture fixture, String modelId) {
        return fixture.getFluxzero().client().getEventStoreClient().getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest(modelId, -1L, 100)), ModelReadBoundary.current(), 0L))
                .getStreams().getFirst().getMemberships();
    }

    private static void assertRebuilt(TestFixture fixture, String id) {
        Object live = load(fixture, id, Price.class);
        fixture.getFluxzero().cache().clear();
        assertEquals(live, load(fixture, id, Price.class));
    }

    private static <T> T load(TestFixture fixture, String id, Class<T> type) {
        return fixture.getFluxzero().apply(fc -> Fluxzero.loadModel(id, type).get());
    }

    record Resolved(String text) {}

    @Model(searchable = false)
    record Group(@EntityId String groupId, String name) {}

    @Model
    record Rate(@EntityId String rateId, int value) {}

    @Model(searchable = false)
    record Price(@EntityId String priceId, @Parent(Group.class) String groupId, int amount, String note,
                 @Member List<Line> lines) {
        Price with(int amount, String note) { return new Price(priceId, groupId, amount, note, lines); }

        @Apply Price apply(RenameTwice update) { return with(amount + 1, note + "!"); }
    }

    record Line(@EntityId String lineId, String text) {
        @Apply Line apply(RenameLine update) { return new Line(lineId, text + "."); }

        @Apply Line apply(RenameLineByRate update) {
            return new Line(lineId, text + Fluxzero.loadModel("eur", Rate.class).get().value());
        }
    }

    record CreateGroup(String groupId, String name) { @Apply Group apply() { return new Group(groupId, name); } }

    record SetRate(String rateId, int value) { @Apply Rate apply(@Nullable Rate rate) { return new Rate(rateId, value); } }

    record RaiseRateForNewPrice(String rateId, String priceId) {
        @InterceptApply List<?> split(Rate rate, @Nullable Price price) {
            SetRate raise = new SetRate(rateId, rate.value() + 1);
            return price == null ? List.of(raise, new CreatePrice(priceId, "g")) : List.of(raise);
        }
    }

    record RemoveRate(String rateId) { @Apply Rate apply(Rate rate) { return null; } }

    record CreatePrice(String priceId, String groupId) {
        @Apply Price apply() { return new Price(priceId, groupId, 1, "new", List.of(new Line("l1", "line"))); }
    }

    record Rename(String priceId, String note) {
        @Apply Price apply(Price price) { return price.with(price.amount(), note); }
    }

    record Raise(String priceId) {
        @Apply Price apply(Price price) {
            if (price.amount() > 1) { Fluxzero.get().cache().clear(); }
            return price.with(price.amount() + 1, price.note());
        }
    }

    record Remove(String priceId) { @Apply Price apply(Price price) { return null; } }

    record Annotate(String priceId) {
        @Apply Price apply(Price price, Instant time, Clock clock) {
            return price.with(price.amount(), "" + time + clock.instant());
        }
    }

    record Touch(String priceId) {
        @Apply Price apply(@Nullable Price price) { return price == null ? null : price.with(price.amount(), "touched"); }
    }

    record TouchGraph(String priceId) {
        @Apply Price apply(Graph<Price> price) { return price.get().with(price.get().amount(), "graph"); }
    }

    record RenameLine(String priceId, String lineId) {}

    record RenameLineByRate(String priceId, String lineId) {}

    record AddRate(String priceId, String rateId) {
        @Apply Price apply(Price price, Rate rate) { return price.with(price.amount() + rate.value(), "rate"); }
    }

    record LoadRate(String priceId) {
        @Apply Price apply(Price price) { return price.with(Fluxzero.loadModel("eur", Rate.class).get().value(), "load"); }
    }

    record LoadRateGraph(String priceId) {
        @Apply Price apply(Price price) { return price.with(Fluxzero.loadGraph("eur", Rate.class).get().value(), "graph"); }
    }

    record TryMissing(String priceId) {
        @Apply Price apply(Price price) {
            return price.with(1, "" + (Fluxzero.loadModel("missing", Rate.class).get() == null));
        }
    }

    record TryUpdate(String priceId) {
        @Apply Price apply(Price price) {
            try {
                Fluxzero.assertLegal(new Refused());
                return price.with(price.amount(), "accepted");
            } catch (IllegalCommandException e) {
                return price.with(price.amount(), e.getMessage());
            }
        }
    }

    record TryApply(String priceId) {
        @Apply Price apply(Graph<Price> price) {
            try {
                return price.apply(new RefusedApply(priceId)).get();
            } catch (IllegalCommandException e) {
                return price.get().with(price.get().amount(), e.getMessage());
            }
        }
    }

    record TimeLine(String priceId, String lineId) {
        @Apply Line apply(Entity<Line> line) { return line.apply(new TimeOfLine(lineId)).get(); }
    }

    record TimeOfLine(String lineId) {
        @Apply Line apply(Line line, Instant time) { return new Line(lineId, time.toString()); }
    }

    record RefusedApply(String priceId) {
        @Apply Price apply(Price price) { throw new IllegalCommandException("refused"); }
    }

    record Refused() { @AssertLegal void check() { throw new IllegalCommandException("refused"); } }

    record SearchRates(String priceId) {
        @Apply Price apply(Price price) {
            return price.with((int) Fluxzero.search(Rate.class).fetchAll().size(), "search");
        }
    }

    record CompareWithPrevious(String priceId) {
        @Apply Price apply(Graph<Price> price) {
            return price.get().with(1, String.valueOf(price.previous().get().note()));
        }
    }

    record RaiseGroup(String groupId, String priceId) {
        @InterceptApply List<?> intercept() { return List.of(new RaisePrices(groupId), new KeepPrevious(priceId)); }
    }

    record RaisePrices(String groupId) {
        @Apply List<Price> apply(Graph<Group> group) {
            return group.childModels(Price.class).stream().map(price -> price.with(3, "raised")).toList();
        }
    }

    record KeepPrevious(String priceId) {
        @Apply Price apply(Graph<Price> price) {
            return price.get().with(3, "previous " + price.previousValue(Price::amount));
        }
    }

    record DescribeMessage(String priceId) {
        @Apply Price apply(Price price, Message message) { return price.with(1, message.getMessageId()); }
    }

    /** The stored event has more metadata than the update had. */
    record ReadMetadata(String priceId) {
        @Apply Price apply(Price price, Metadata metadata) {
            return price.with(1, String.valueOf(metadata.get("$modelCommitId")));
        }
    }

    record AddLines(String priceId, int number, boolean seeRevision) {
        @InterceptApply List<Object> intercept() {
            return IntStream.range(0, number).<Object>mapToObj(i -> seeRevision
                    ? new AddNumberedLine(priceId, "n" + i) : new AddLine(priceId, "l" + number + i)).toList();
        }
    }

    record AddLine(String priceId, String lineId) { @Apply Line apply() { return new Line(lineId, "added"); } }

    record AddNumberedLine(String priceId, String lineId) {
        @Apply Line apply(Graph<Price> price) { return new Line(lineId, "after " + price.sequenceNumber()); }
    }

    record UseResolver(String priceId) {
        @Apply Price apply(Price price, Resolved resolved) { return price.with(1, resolved.text()); }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface BusinessDate {}

    record UseOwnInstant(String priceId) {
        @Apply Price apply(Price price, @BusinessDate Instant date) { return price.with(1, date.toString()); }
    }

    enum Source { TIME, CLOCK, ID, TECHNICAL_ID, SCHEDULE, KEY_VALUE, EVENTS, LAST_EVENT_ID }

    record Read(String priceId, Source source) {
        @Apply Price apply(Price price) {
            return price.with(1, "read " + switch (source) {
                case TIME -> Fluxzero.currentTime();
                case CLOCK -> Fluxzero.currentClock().millis();
                case ID -> Fluxzero.generateId();
                case TECHNICAL_ID -> Fluxzero.currentIdentityProvider().nextTechnicalId();
                case SCHEDULE -> Fluxzero.get().messageScheduler().getSchedule("missing");
                case KEY_VALUE -> Fluxzero.get().keyValueStore().<String>get("missing");
                case EVENTS -> Fluxzero.get().eventStore().getEvents(priceId).count();
                case LAST_EVENT_ID -> Fluxzero.loadGraph(priceId, Price.class).lastEventId();
            });
        }
    }

    /** The second update sees the same revision as the first while it is accepted, but not while the Model is rebuilt. */
    record ReadLaterRevision(String priceId, boolean split) {
        @InterceptApply Object intercept() {
            return split ? this : List.of(new ReadLaterRevision(priceId, true), new ReadLaterRevision(priceId, true));
        }

        @Apply Price apply(Price price) {
            return price.with(1, price.note() + " " + Fluxzero.loadGraph(priceId, Price.class).sequenceNumber());
        }
    }

    record CreateAtTime(String groupId) {
        @Apply Group apply(@Nullable Graph<Group> group) { return new Group(groupId, group.timestamp().toString()); }
    }

    record AddParent(String priceId) {
        @Apply Price apply(Graph<Price> price) {
            return price.get().with(1, price.parent(Group.class).orElseThrow().get().name());
        }
    }

    record CountSiblings(String priceId) {
        @Apply Price apply(Price price, Group group) {
            return price.with(Fluxzero.loadGraph(group.groupId(), Group.class).children(Price.class).size(), "count");
        }
    }

    record RenameTwice(String priceId) {
        @Apply Price apply(Price price) { return price.with(price.amount(), "twice"); }
    }

    record RemoveIfRated(String priceId) {
        @Apply Price apply(Price price) {
            return Fluxzero.loadModel("eur", Rate.class).get().value() > 0 ? null : price;
        }
    }

    @Model(searchable = false)
    record Counter(@EntityId String counterId, int count, List<Integer> previous) {
        @AssertLegal(afterHandler = true)
        static void check(Count update, Graph<Counter> counter) {
            checkPrevious(update.to(), counter.get().count(), counter.previousValue(Counter::count));
        }
    }

    @Model(persistence = ModelPersistence.DOCUMENT)
    record CounterDocument(@EntityId String counterId, int count, List<Integer> previous) {
        @AssertLegal(afterHandler = true)
        static void check(CountDocument update, Graph<CounterDocument> counter) {
            Integer previous = counter.previousValue(CounterDocument::count);
            checkPrevious(update.to(), counter.get().count(), previous);
        }
    }

    /** Every change of the commit is checked against its final state. */
    static void checkPrevious(int to, int count, @Nullable Integer previous) {
        if (count < to || previous == null ? count > 0 : previous != count - 1) {
            throw new IllegalCommandException("Count " + count + " after " + previous);
        }
    }

    record CountTo(String counterId, int from, int to, boolean document) {
        @InterceptApply
        List<Object> intercept() {
            // An update that changes nothing makes no revision.
            return IntStream.rangeClosed(from, to).boxed().<Object>flatMap(i -> document
                    ? Stream.of(new CountDocument(counterId, i), new KeepCountDocument(counterId))
                    : Stream.of(new Count(counterId, i), new KeepCount(counterId))).toList();
        }
    }

    record KeepCount(String counterId) { @Apply Counter apply(Counter counter) { return counter; } }

    record KeepCountDocument(String counterId) {
        @Apply CounterDocument apply(CounterDocument counter) { return counter; }
    }

    record Count(String counterId, int to) {
        @Apply Counter apply(@Nullable Graph<Counter> counter) {
            return new Counter(counterId, to, with(counter.get() == null ? List.of() : counter.get().previous(),
                                                   counter.previousValue(Counter::count)));
        }
    }

    record CountDocument(String counterId, int to) {
        @Apply CounterDocument apply(@Nullable Graph<CounterDocument> counter) {
            return new CounterDocument(counterId, to, with(
                    counter.get() == null ? List.of() : counter.get().previous(),
                    counter.previousValue(CounterDocument::count)));
        }
    }

    static List<Integer> with(List<Integer> counts, @Nullable Integer previous) {
        return Stream.concat(counts.stream(), Stream.of(previous == null ? -1 : previous)).toList();
    }

    @Model(searchable = false)
    record Quote(@EntityId String quoteId, int rate, String source) {}

    record CreateQuote(String quoteId, String rateId) {
        @Apply Quote apply(Rate rate) { return new Quote(quoteId, rate.value(), "live"); }
    }

    static class QuoteUpcaster {
        @Upcast(type = "io.fluxzero.sdk.modeling.ModelOutcomeTest$Quote", revision = 0)
        ObjectNode upcast(ObjectNode value) { return value.put("source", "upcast"); }
    }

    @Model(searchable = false)
    record Notes(@EntityId String notesId, int rate, String text, List<String> tags, ZonedDateTime time) {}

    record CreateNotes(String notesId, String rateId) {
        @Apply Notes apply(Rate rate) {
            return new Notes(notesId, rate.value(), "  ", null,
                             ZonedDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneId.of("Europe/Amsterdam")));
        }
    }

    record Append(String notesId, String text) {
        @Apply Notes apply(Notes notes) {
            return new Notes(notesId, notes.rate(), notes.text().concat(text), notes.tags(), notes.time());
        }
    }

    record Print(String labelId, String rateId) {}

    static class Before {
        @Model(searchable = false)
        record Label(@EntityId String labelId, int rate) {
            @Apply static Label print(Print update, Rate rate) { return new Label(update.labelId(), rate.value()); }
        }
    }

    static class After {
        @Model(searchable = false)
        record Label(@EntityId String labelId, int rate) {
            @Apply static Label print(Print update, Rate rate) { return new Label(update.labelId(), -1); }
        }
    }

    @Model(searchable = false)
    record Hidden(@JsonIgnore @EntityId String hiddenId, int rate) {}

    record CreateHidden(String hiddenId, String rateId) {
        @Apply Hidden apply(Rate rate) { return new Hidden(hiddenId, rate.value()); }
    }

    @Model(searchable = false)
    record Partial(@EntityId String partialId, @JsonIgnore String rate) {
        /** Does not see that the rate is lost. */
        @Override public boolean equals(Object other) {
            return other instanceof Partial partial && partial.partialId().equals(partialId);
        }

        @Override public int hashCode() { return partialId.hashCode(); }
    }

    record CreatePartial(String partialId, String rateId) {
        @Apply Partial apply(Rate rate) { return new Partial(partialId, "" + rate.value()); }
    }

    record Money(int amount, String currency) {}

    /** The getter of the field that is not written looks like one of Lombok that computes its value. */
    @Model(searchable = false)
    @Getter
    @NoArgsConstructor
    @ToString
    static class Holder {
        @EntityId String holderId;
        @JsonIgnore final AtomicReference<String> status = new AtomicReference<>();
        @JsonIgnore String getStatus() { return status.get(); }
    }

    record CreateHolder(String holderId, String rateId) {
        @Apply Holder apply(Rate rate) {
            Holder result = new Holder();
            result.holderId = holderId;
            result.status.set("rate " + rate.value());
            return result;
        }
    }

    /** Holds one instance twice, of which only the second loses its currency. */
    @Model(searchable = false)
    record Shared(@EntityId String sharedId, Money total, @JsonIgnoreProperties("currency") Money shown) {}

    /** Is serialized as its elements only. */
    static class Amounts extends ArrayList<Integer> {
        private String currency;
        @Override public String toString() { return super.toString() + currency; }
    }

    @Model(searchable = false)
    record Listed(@EntityId String listedId, Amounts amounts) {}

    record CreateListed(String listedId, String rateId) {
        @Apply Listed apply(Rate rate) {
            Amounts amounts = new Amounts();
            amounts.add(rate.value());
            amounts.currency = rateId;
            return new Listed(listedId, amounts);
        }
    }

    record CreateShared(String sharedId, String rateId) {
        @Apply Shared apply(Rate rate) {
            Money money = new Money(rate.value(), "EUR");
            return new Shared(sharedId, money, money);
        }
    }

    @Model(searchable = false)
    record LibraryValues(@EntityId String valuesId, TimeZone zone, Metadata metadata, Hashed hashed) {}
    /** Keeps its hash code in a field. */
    @Value @EqualsAndHashCode(cacheStrategy = EqualsAndHashCode.CacheStrategy.LAZY) static class Hashed { int rate; }

    record CreateLibraryValues(String valuesId, String rateId) {
        @Apply LibraryValues apply(Rate rate, Metadata metadata) {
            Hashed hashed = new Hashed(rate.value());
            assertNotEquals(0, hashed.hashCode());
            return new LibraryValues(valuesId, TimeZone.getTimeZone("Europe/Amsterdam"), metadata, hashed);
        }
    }

    @Model(searchable = false)
    @Getter
    @AllArgsConstructor
    @NoArgsConstructor
    @ToString
    static class Bean {
        @EntityId String beanId;
        byte[] rates;
        Set<String> names;
        @JsonIgnore String hidden;
        AtomicInteger uses;
        @Getter(lazy = true) private final int count = rates.length;
    }

    record CreateBean(String beanId, String rateId, String hidden) {
        @Apply Bean apply(Rate rate) {
            Bean result = new Bean(beanId, new byte[]{(byte) rate.value()},
                                   new LinkedHashSet<>(List.of("zeta", "beta", "alpha", "q", "w")), hidden, new AtomicInteger(1));
            assertEquals(1, result.getCount());
            return result;
        }
    }

    record Employee(String id, String role) implements User {
        @Override public String getName() { return id; }
        @Override public boolean hasRole(String role) { return this.role.equals(role); }
    }

    static class Employees extends AbstractUserProvider implements ResolvesUsersById {
        private final Map<String, String> roles;
        Employees(Map<String, String> roles) {
            super(Employee.class);
            this.roles = roles;
        }
        @Override public User getUserById(Object id) { return new Employee(id.toString(), roles.get(id.toString())); }
        @Override public User getSystemUser() { return new Employee("system", "system"); }
    }

    record Claim(String priceId) {
        @Apply Price apply(Price price, Employee sender) { return price.with(1, sender.role()); }
    }

    interface Supplier { int get(); }

    @Model(searchable = false)
    record Opaque(@EntityId String opaqueId, Supplier rate) {}

    record CreateOpaque(String opaqueId, String rateId) {
        @Apply Opaque apply(Rate rate) {
            int value = rate.value();
            return new Opaque(opaqueId, () -> value);
        }
    }
}
