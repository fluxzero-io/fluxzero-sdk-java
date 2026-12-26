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
import io.fluxzero.common.api.modeling.GetModelEvents;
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
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.annotation.Nullable;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An event keeps the value that it gave a Model if rebuilding that Model from the event alone might give another value.
 * All other events are stored as before.
 */
class ModelOutcomeTest {

    static Stream<Object> updatesOfTheirOwnModel() {
        return Stream.of(new Rename("a", "own"), new Annotate("a"), new Touch("a"), new TouchGraph("a"),
                         new TouchEntity("a"), new RenameLine("a", "l1"), new Remove("a"));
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
        return Stream.of(new AddRate("a", "eur"), new LoadRate("a"), new LoadRateGraph("a"), new TryMissing("a"), new TryUpdate("a"),
                         new SearchRates("a"), new CompareWithPrevious("a"), new CompareWithPreviousEntity("a"),
                         new DescribeMessage("a"), new UseResolver("a"), new AddParent("a"), new CountSiblings("a"),
                         new RenameTwice("a"), new RenameLineByRate("a", "l1"), new UseOwnInstant("a"),
                         new Read("a", Source.TIME), new Read("a", Source.CLOCK), new Read("a", Source.ID),
                         new Read("a", Source.TECHNICAL_ID), new Read("a", Source.SCHEDULE),
                         new Read("a", Source.KEY_VALUE), new Read("a", Source.EVENTS),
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

    /** Taking such a value would make the Model unreadable or change it. */
    @Test
    void aModelThatIsNotTheSameAfterSerializationIsRebuiltAsBefore() {
        TestFixture fixture = fixture(false).givenCommands(new CreateHidden("h", "eur"), new CreatePartial("p", "eur"), new CreateBean("bean", "eur", "x"),
                                                               new CreateShared("s", "eur"));
        for (Map.Entry<String, Class<?>> model : Map.<String, Class<?>>of(
                "h", Hidden.class, "p", Partial.class, "bean", Bean.class, "s", Shared.class).entrySet()) {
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

    private static TestFixture fixture(boolean async) {
        var builder = DefaultFluxzero.builder().addParameterResolver((parameter, annotation) ->
                parameter.getType() == Resolved.class ? message -> new Resolved("resolved")
                        : parameter.isAnnotationPresent(BusinessDate.class) ? message -> Instant.EPOCH : null);
        TestFixture result = async ? TestFixture.createAsync(builder) : TestFixture.create(builder);
        return result.registerHandlers(Group.class, Rate.class, Price.class).givenCommands(new CreateGroup("g", "group"), new SetRate("eur", 3), new SetRate("usd", 2),
                                    new CreatePrice("a", "g"), new CreatePrice("b", "g"));
    }

    private static ModelEventMembership last(TestFixture fixture, String modelId) {
        return fixture.getFluxzero().client().getEventStoreClient().getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest(modelId, -1L, 100)), ModelReadBoundary.current(), 0L))
                .getStreams().getFirst().getMemberships().getLast();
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

    record TouchEntity(String priceId) {
        @Apply Price apply(Entity<Price> price) { return price.get().with(price.get().amount(), "entity"); }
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

    record CompareWithPreviousEntity(String priceId) {
        @Apply Price apply(Entity<Price> price) {
            return price.get().with(1, String.valueOf(price.previous().get().note()));
        }
    }

    record DescribeMessage(String priceId) {
        @Apply Price apply(Price price, Message message) { return price.with(1, message.getMessageId()); }
    }

    record UseResolver(String priceId) {
        @Apply Price apply(Price price, Resolved resolved) { return price.with(1, resolved.text()); }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface BusinessDate {}

    record UseOwnInstant(String priceId) {
        @Apply Price apply(Price price, @BusinessDate Instant date) { return price.with(1, date.toString()); }
    }

    enum Source { TIME, CLOCK, ID, TECHNICAL_ID, SCHEDULE, KEY_VALUE, EVENTS }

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

    /** Holds one instance twice, of which only the second loses its currency. */
    @Model(searchable = false)
    record Shared(@EntityId String sharedId, Money total, @JsonIgnoreProperties("currency") Money shown) {}

    record CreateShared(String sharedId, String rateId) {
        @Apply Shared apply(Rate rate) {
            Money money = new Money(rate.value(), "EUR");
            return new Shared(sharedId, money, money);
        }
    }

    @Model(searchable = false)
    record LibraryValues(@EntityId String valuesId, TimeZone zone, Metadata metadata) {}

    record CreateLibraryValues(String valuesId, String rateId) {
        @Apply LibraryValues apply(Rate rate, Metadata metadata) {
            return new LibraryValues(valuesId, TimeZone.getTimeZone("Europe/Amsterdam"), metadata);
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
    }

    record CreateBean(String beanId, String rateId, String hidden) {
        @Apply Bean apply(Rate rate) {
            return new Bean(beanId, new byte[]{(byte) rate.value()},
                            new LinkedHashSet<>(List.of("zeta", "beta", "alpha", "q", "w")), hidden);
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
