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

import org.slf4j.LoggerFactory;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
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
import jakarta.annotation.Nullable;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.SneakyThrows;
import lombok.ToString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static io.fluxzero.common.MessageType.COMMAND;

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
        return Stream.of(new AddRate("a", "eur"), new LoadRate("a"), new LoadRateGraph("a"), new TryMissing("a"), new TryOtherType("a"), new TryUpdate("a"), new TryApply("a"),
                         new SearchRates("a"), new CompareWithPrevious("a"),
                         new DescribeMessage("a"), new ReadMetadata("a"), new UseResolver("a"), new AddParent("a"), new CountSiblings("a"),
                         new RenameTwice("a"), new RenameLineByRate("a", "l1"), new TimeLine("a", "l1"), new UseOwnInstant("a"),
                         new Read("a", Source.TIME), new Read("a", Source.CLOCK), new Read("a", Source.ID),
                         new Read("a", Source.TECHNICAL_ID), new Read("a", Source.SCHEDULE),
                         new Read("a", Source.KEY_VALUE), new Read("a", Source.EVENTS), new Read("a", Source.LAST_EVENT_ID),
                         new Read("a", Source.PROPERTY),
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

    @Model(searchable = false) record Cart(@EntityId String cartId, int version, @Member List<CartLine> lines) {}
    @Model(searchable = false) record Stock(@EntityId String stockId, int count) {}
    record CartLine(@EntityId String lineId, int version, int count) {
        @Apply CartLine apply(Restock update, Cart cart, Stock stock) {
            return new CartLine(lineId, cart.version(), stock.count());
        }
    }
    record Restock(String cartId, String stockId, String lineId) {
        @Apply Cart cart(Cart cart) { return new Cart(cartId, cart.version() + 1, cart.lines()); }
        @Apply Stock stock(Stock stock) { return new Stock(stockId, stock.count() + 10); }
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

    /** Also if a later update that is applied again builds on it. */
    @Test
    void anOutcomeIsUpcasted() {
        LocalClient client = LocalClient.newInstance(null);
        JacksonSerializer serializer = new JacksonSerializer();
        serializer.registerCasters(new Object() {
            @Upcast(type = "io.fluxzero.sdk.modeling.ModelOutcomeTest$Rate", revision = 0)
            ObjectNode upcast(ObjectNode rate) { return rate.put("value", rate.get("value").asInt() * 100); }
        });
        try (Fluxzero before = DefaultFluxzero.builder().disableShutdownHook().build(client);
             Fluxzero after = DefaultFluxzero.builder().disableShutdownHook().replaceSerializer(serializer).build(client)) {
            before.execute(fc -> {
                Fluxzero.assertAndApply(new SetRate("eur", 3));
                Fluxzero.assertAndApply(new CopyRate("usd", "eur"));
                Fluxzero.assertAndApply(new RaiseRate("usd"));
            });
            assertEquals(new Rate("usd", 301), after.<Rate>apply(fc -> Fluxzero.loadModel("usd", Rate.class).get()));
        }
    }

    record CopyRate(String rateId, String source) {
        @Apply Rate apply() { return new Rate(rateId, Fluxzero.loadModel(source, Rate.class).get().value()); }
    }

    record RaiseRate(String rateId) {
        @Apply Rate apply(Rate rate) { return new Rate(rateId, rate.value() + 1); }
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
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultModelRepository.class);
        warnings.start();
        logger.addAppender(warnings);
        try {
            fixture.givenCommands(command).whenCommand(command).expectSuccessfulResult().expectNoEvents();
        } finally { logger.detachAppender(warnings); }
        assertEquals(1, warnings.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("was committed before with other changes")).count());
        assertEquals(List.of(new SetRate("eur", 4)), handled);
        assertEquals(4, load(fixture, "eur", Rate.class).value());
        assertRebuilt(fixture, "new");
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

    record RemoveRate(String rateId) { @Apply Rate apply(Rate rate) { return null; } }

    record CreatePrice(String priceId, String groupId) {
        @Apply Price apply() { return new Price(priceId, groupId, 1, "new", List.of(new Line("l1", "line"))); }
    }

    record Rename(String priceId, String note) {
        @Apply Price apply(Price price) { return price.with(price.amount(), note); }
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

    /** The group has the ID of a rate that does not exist, so reading it fails. */
    record TryOtherType(String priceId) {
        @Apply Price apply(Price price) {
            try {
                return price.with(Fluxzero.loadModel("g", Rate.class).get().value(), "found");
            } catch (RuntimeException e) {
                return price.with(price.amount(), "failed");
            }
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

    enum Source { TIME, CLOCK, ID, TECHNICAL_ID, SCHEDULE, KEY_VALUE, EVENTS, LAST_EVENT_ID, PROPERTY }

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
                case PROPERTY -> ApplicationProperties.getProperty("price.source", "missing");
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
    record RaiseRateForNewPrice(String rateId, String priceId) {
        @InterceptApply List<?> split(Rate rate, @Nullable Price price) {
            SetRate raise = new SetRate(rateId, rate.value() + 1);
            return price == null ? List.of(raise, new CreatePrice(priceId, "g")) : List.of(raise);
        }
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
